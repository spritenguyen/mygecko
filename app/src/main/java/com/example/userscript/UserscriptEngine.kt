package com.example.userscript

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.util.Base64
import android.util.Log
import com.example.core.GeckoRuntimeProvider
import com.example.data.SettingsRepository
import com.example.data.db.UserscriptEntity
import com.example.video.VideoAssistantBridge
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import org.mozilla.geckoview.GeckoResult
import org.mozilla.geckoview.GeckoSession
import org.mozilla.geckoview.WebExtension
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.util.concurrent.ConcurrentHashMap

enum class ScriptRunStatus {
    MATCHED,
    RUNNING,
    ERROR
}

data class ActivePageScript(
    val scriptId: Long,
    val name: String,
    val version: String,
    val status: ScriptRunStatus = ScriptRunStatus.MATCHED,
    val world: String = "",
    val lastError: String = ""
)

data class ScriptLogEntry(
    val timestampMs: Long,
    val level: String, // "info", "log", "error"
    val world: String,
    val pageUrl: String,
    val message: String
)

data class UserscriptMenuCommand(
    val commandId: String,
    val scriptId: Long,
    val scriptName: String,
    val caption: String,
    val pageUrl: String,
    val frameId: Int
)

/**
 * 100% self-authored Native Userscript & Video Assistant Bridge for NDB Browser on GeckoView:
 * - Installs our bundled built-in WebExtension from assets/extensions/ndb-userscript-engine/
 * - Syncs Page-World CSP nonce rules to background.js so @grant none scripts run cleanly on strict-CSP sites
 * - Bridges zero-eval tabs.executeScript injection, GM_* APIs, and real runtime status/error logs
 * - Executes CORS-free GM_xmlhttpRequest via JDK HttpURLConnection on Dispatchers.IO
 * - Manages per-page verified script run status, bounded log ring buffers, GM menu commands, and Video Assistant commands
 */
class UserscriptEngine(
    private val context: Context,
    private val runtimeProvider: GeckoRuntimeProvider,
    val repository: UserscriptRepository,
    private val settingsRepository: SettingsRepository,
    val videoBridge: VideoAssistantBridge
) {
    companion object {
        private const val TAG = "NdbUserscriptEngine"
        const val BUILTIN_EXTENSION_ID = "userscripts@ndb.browser"
        const val BUILTIN_EXTENSION_URI = "resource://android/assets/extensions/ndb-userscript-engine/"
        const val NATIVE_APP_NAME = "ndbUserscripts"
        private const val MAX_XHR_RESPONSE_BYTES = 10 * 1024 * 1024 // 10 MB
        private const val MAX_LOGS_PER_SCRIPT = 60
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var builtInExtension: WebExtension? = null

    @Volatile
    private var activePort: WebExtension.Port? = null

    @Volatile
    private var userscriptsEnabled: Boolean = true

    @Volatile
    private var currentActiveUrl: String = ""

    @Volatile
    private var latestAllScripts: List<UserscriptEntity> = emptyList()

    private val _activePageScripts = MutableStateFlow<List<ActivePageScript>>(emptyList())
    val activePageScripts: StateFlow<List<ActivePageScript>> = _activePageScripts.asStateFlow()

    private val _latestStatusByScriptId = MutableStateFlow<Map<Long, ActivePageScript>>(emptyMap())
    val latestStatusByScriptId: StateFlow<Map<Long, ActivePageScript>> = _latestStatusByScriptId.asStateFlow()

    private val _menuCommands = MutableStateFlow<List<UserscriptMenuCommand>>(emptyList())
    val menuCommands: StateFlow<List<UserscriptMenuCommand>> = _menuCommands.asStateFlow()

    // Keyed by pageUrl -> list of menu commands / runtime script states on that page
    private val commandsByUrl = ConcurrentHashMap<String, MutableList<UserscriptMenuCommand>>()
    private val scriptsByUrl = ConcurrentHashMap<String, MutableList<ActivePageScript>>()
    private val logsByScriptId = ConcurrentHashMap<Long, ArrayDeque<ScriptLogEntry>>()

    var liveSessionsProvider: (() -> List<GeckoSession>)? = null
    var onOpenTab: ((url: String, active: Boolean) -> Unit)? = null
    var onShowNotification: ((title: String, text: String) -> Unit)? = null

    init {
        videoBridge.commandSender = { msg ->
            postToExtensionPort(msg)
        }
    }

    private val messageDelegate = object : WebExtension.MessageDelegate {
        override fun onMessage(
            nativeApp: String,
            message: Any,
            sender: WebExtension.MessageSender
        ): GeckoResult<Any>? {
            val payload = message as? JSONObject ?: return GeckoResult.fromValue(JSONObject())
            val action = payload.optString("action")
            if (action == "videoState") {
                videoBridge.onVideoStateMessage(payload)
                return GeckoResult.fromValue(JSONObject().put("ok", true))
            }

            val result = GeckoResult<Any>()

            scope.launch {
                try {
                    val response = handleNativeAction(action, payload)
                    result.complete(response)
                } catch (t: Throwable) {
                    Log.e(TAG, "Error handling action=$action", t)
                    result.complete(
                        JSONObject()
                            .put("ok", false)
                            .put("error", t.localizedMessage ?: "Internal userscript engine error")
                    )
                }
            }
            return result
        }

        override fun onConnect(port: WebExtension.Port) {
            activePort = port
            port.setDelegate(object : WebExtension.PortDelegate {
                override fun onPortMessage(message: Any, port: WebExtension.Port) {
                    val obj = message as? JSONObject ?: return
                    when (obj.optString("action")) {
                        "ping" -> runCatching { port.postMessage(JSONObject().put("action", "pong")) }
                        "videoState" -> videoBridge.onVideoStateMessage(obj)
                        "requestPageWorldRules" -> pushPageWorldRulesToExtension()
                    }
                }

                override fun onDisconnect(port: WebExtension.Port) {
                    if (activePort === port) {
                        activePort = null
                    }
                }
            })
            pushPageWorldRulesToExtension()
        }
    }

    fun postToExtensionPort(message: JSONObject) {
        val port = activePort ?: return
        runCatching { port.postMessage(message) }
    }

    fun initializeAsync() {
        scope.launch {
            settingsRepository.settingsFlow.collect { settings ->
                userscriptsEnabled = settings.userscriptsEnabled
                pushPageWorldRulesToExtension()
            }
        }
        scope.launch {
            repository.allScripts.collect { scripts ->
                latestAllScripts = scripts
                pushPageWorldRulesToExtension()
            }
        }

        val runtime = runtimeProvider.getOrCreateRuntime()
        val controller = runtime.webExtensionController
        controller
            .ensureBuiltIn(BUILTIN_EXTENSION_URI, BUILTIN_EXTENSION_ID)
            .accept(
                { extension ->
                    if (extension != null) {
                        bindExtensionAndSessions(extension)
                        controller.setAllowedInPrivateBrowsing(extension, true).accept(
                            { updatedExt ->
                                bindExtensionAndSessions(updatedExt ?: extension)
                            },
                            { _ -> }
                        )
                    }
                },
                { error ->
                    Log.e(TAG, "Failed to install built-in userscript engine", error)
                }
            )
    }

    private fun bindExtensionAndSessions(extension: WebExtension) {
        builtInExtension = extension
        extension.setMessageDelegate(messageDelegate, NATIVE_APP_NAME)
        liveSessionsProvider?.invoke().orEmpty().forEach { session ->
            if (session.isOpen) {
                session.webExtensionController.setMessageDelegate(extension, messageDelegate, NATIVE_APP_NAME)
            }
        }
    }

    fun attachToSession(session: GeckoSession) {
        val ext = builtInExtension ?: return
        if (!session.isOpen) return
        session.webExtensionController.setMessageDelegate(ext, messageDelegate, NATIVE_APP_NAME)
    }

    fun onActiveTabUrlChanged(url: String) {
        currentActiveUrl = url
        _activePageScripts.value = scriptsByUrl[url]?.let { list -> synchronized(list) { list.toList() } }.orEmpty()
        _menuCommands.value = commandsByUrl[url]?.let { list -> synchronized(list) { list.toList() } }.orEmpty()
    }

    fun clearPageStateForUrl(url: String) {
        scriptsByUrl.remove(url)
        commandsByUrl.remove(url)
        if (url == currentActiveUrl) {
            _activePageScripts.value = emptyList()
            _menuCommands.value = emptyList()
        }
    }

    fun getCurrentPageStatusForScript(scriptId: Long): ActivePageScript? {
        return _activePageScripts.value.firstOrNull { it.scriptId == scriptId }
            ?: _latestStatusByScriptId.value[scriptId]
    }

    fun getLogsForScript(scriptId: Long): List<ScriptLogEntry> {
        val deque = logsByScriptId[scriptId] ?: return emptyList()
        return synchronized(deque) { deque.toList().reversed() }
    }

    fun clearLogsForScript(scriptId: Long) {
        logsByScriptId.remove(scriptId)
    }

    fun invokeMenuCommand(command: UserscriptMenuCommand) {
        val port = activePort ?: return
        val msg = JSONObject()
            .put("action", "invokeMenuCommand")
            .put("commandId", command.commandId)
            .put("pageUrl", command.pageUrl)
            .put("frameId", command.frameId)
        runCatching { port.postMessage(msg) }
    }

    private fun pushPageWorldRulesToExtension() {
        val port = activePort ?: return
        val rulesArr = JSONArray()
        for (s in latestAllScripts) {
            if (!s.enabled) continue
            val grants = UserscriptParser.jsonToList(s.grantsJson)
            val isGrantNone = grants.isEmpty() || (grants.size == 1 && grants[0].equals("none", ignoreCase = true))
            val injectInto = UserscriptParser.parseInjectInto(s.sourceCode)
            val wantsPageWorld = when (injectInto) {
                "content" -> false
                "page" -> isGrantNone
                else -> isGrantNone
            }
            if (!wantsPageWorld) continue

            val ruleObj = JSONObject()
                .put("id", s.id)
                .put("noFrames", s.noFrames)
                .put("matches", JSONArray(UserscriptParser.jsonToList(s.matchesJson)))
                .put("includes", JSONArray(UserscriptParser.jsonToList(s.includesJson)))
                .put("excludes", JSONArray(UserscriptParser.jsonToList(s.excludesJson)))
                .put("excludeMatches", JSONArray(UserscriptParser.jsonToList(s.excludeMatchesJson)))
            rulesArr.put(ruleObj)
        }
        val payload = JSONObject()
            .put("action", "syncPageWorldRules")
            .put("enabled", userscriptsEnabled)
            .put("rules", rulesArr)
        runCatching { port.postMessage(payload) }
    }

    private suspend fun handleNativeAction(action: String, payload: JSONObject): JSONObject {
        return when (action) {
            "getMatchingScripts" -> handleGetMatchingScripts(payload)
            "scriptRunReport" -> handleScriptRunReport(payload)
            "scriptTrace" -> handleScriptTrace(payload)
            "scriptLog" -> handleScriptLog(payload)
            "gmSetValue" -> handleGmSetValue(payload)
            "gmDeleteValue" -> handleGmDeleteValue(payload)
            "gmXhr" -> handleGmXhr(payload)
            "gmOpenInTab" -> handleGmOpenInTab(payload)
            "gmSetClipboard" -> handleGmSetClipboard(payload)
            "gmNotification" -> handleGmNotification(payload)
            "gmRegisterMenuCommand" -> handleGmRegisterMenuCommand(payload)
            "gmUnregisterMenuCommand" -> handleGmUnregisterMenuCommand(payload)
            else -> JSONObject().put("ok", false).put("error", "Unknown action: $action")
        }
    }

    private suspend fun handleGetMatchingScripts(payload: JSONObject): JSONObject {
        val url = payload.optString("url")
        val isTopFrame = payload.optBoolean("isTopFrame", true)
        val isFreshLoad = payload.optBoolean("isFreshLoad", false)

        if (!userscriptsEnabled || url.isBlank()) {
            if (isTopFrame && url.isNotBlank()) {
                scriptsByUrl.remove(url)
                commandsByUrl.remove(url)
                if (url == currentActiveUrl) {
                    _activePageScripts.value = emptyList()
                    _menuCommands.value = emptyList()
                }
            }
            return JSONObject().put("ok", true).put("scripts", JSONArray())
        }

        val bundles = repository.findMatchingBundles(url, isTopFrame)

        if (isTopFrame) {
            val existingById = if (isFreshLoad) {
                emptyMap()
            } else {
                scriptsByUrl[url]?.let { list ->
                    synchronized(list) { list.associateBy { it.scriptId } }
                }.orEmpty()
            }
            val nextList = bundles.map { bundle ->
                val s = bundle.script
                existingById[s.id] ?: ActivePageScript(
                    scriptId = s.id,
                    name = s.name,
                    version = s.version,
                    status = ScriptRunStatus.MATCHED
                )
            }.toMutableList()
            scriptsByUrl[url] = nextList
            if (isFreshLoad || existingById.isEmpty()) {
                commandsByUrl.remove(url)
            }
            if (url == currentActiveUrl || currentActiveUrl.isBlank()) {
                _activePageScripts.value = nextList.toList()
                if (isFreshLoad || existingById.isEmpty()) {
                    _menuCommands.value = emptyList()
                }
            }

            if (bundles.isNotEmpty()) {
                val statusMap = _latestStatusByScriptId.value.toMutableMap()
                for (bundle in bundles) {
                    val s = bundle.script
                    val isNewlyMatched = isFreshLoad || existingById[s.id] == null
                    if (isNewlyMatched || !statusMap.containsKey(s.id)) {
                        statusMap[s.id] = ActivePageScript(
                            scriptId = s.id,
                            name = s.name,
                            version = s.version,
                            status = ScriptRunStatus.MATCHED
                        )
                    }
                    if (isNewlyMatched) {
                        val grantsList = UserscriptParser.jsonToList(s.grantsJson)
                        val isGrantNone = grantsList.isEmpty() ||
                            (grantsList.size == 1 && grantsList[0].equals("none", ignoreCase = true))
                        val injectInto = UserscriptParser.parseInjectInto(s.sourceCode)
                        val targetMode = if (injectInto != "content" && isGrantNone) "Page World" else "Content World"
                        appendLog(
                            scriptId = s.id,
                            entry = ScriptLogEntry(
                                timestampMs = System.currentTimeMillis(),
                                level = "stage",
                                world = "engine",
                                pageUrl = url,
                                message = "Đã khớp @match (run-at: ${s.runAt}, đích: $targetMode)"
                            )
                        )
                    }
                }
                _latestStatusByScriptId.value = statusMap
            }
        }

        val scriptsJson = JSONArray()
        for (bundle in bundles) {
            val s = bundle.script
            val storageObj = JSONObject()
            bundle.storage.forEach { (k, v) -> storageObj.put(k, v) }

            val requiresArr = JSONArray()
            bundle.requires.forEach { requiresArr.put(it) }

            val resTextObj = JSONObject()
            bundle.resourcesText.forEach { (k, v) -> resTextObj.put(k, v) }

            val resUriObj = JSONObject()
            bundle.resourcesDataUri.forEach { (k, v) -> resUriObj.put(k, v) }

            val grantsList = UserscriptParser.jsonToList(s.grantsJson)
            val isGrantNone = grantsList.isEmpty() ||
                (grantsList.size == 1 && grantsList[0].equals("none", ignoreCase = true))
            val injectInto = UserscriptParser.parseInjectInto(s.sourceCode)
            val grantsArr = JSONArray(if (grantsList.isEmpty()) listOf("none") else grantsList)

            val scriptObj = JSONObject()
                .put("id", s.id)
                .put("name", s.name)
                .put("namespace", s.namespace)
                .put("version", s.version)
                .put("author", s.author)
                .put("description", s.description)
                .put("runAt", s.runAt)
                .put("grants", grantsArr)
                .put("isGrantNone", isGrantNone)
                .put("injectInto", injectInto)
                .put("sourceCode", s.sourceCode)
                .put("storage", storageObj)
                .put("requires", requiresArr)
                .put("resourcesText", resTextObj)
                .put("resourcesDataUri", resUriObj)

            scriptsJson.put(scriptObj)
        }

        return JSONObject()
            .put("ok", true)
            .put("scripts", scriptsJson)
    }

    private fun handleScriptRunReport(payload: JSONObject): JSONObject {
        val scriptId = payload.optLong("scriptId", -1L)
        val scriptName = payload.optString("scriptName", "Userscript")
        val pageUrl = payload.optString("pageUrl")
        val world = payload.optString("world", "content")
        val statusStr = payload.optString("status", "running").lowercase()
        val errorMessage = payload.optString("errorMessage")

        if (scriptId <= 0L) return JSONObject().put("ok", true)

        val status = if (statusStr == "error") ScriptRunStatus.ERROR else ScriptRunStatus.RUNNING
        val version = latestAllScripts.firstOrNull { it.id == scriptId }?.version ?: "1.0.0"

        val updatedEntry = ActivePageScript(
            scriptId = scriptId,
            name = scriptName,
            version = version,
            status = status,
            world = world,
            lastError = errorMessage
        )

        if (pageUrl.isNotBlank()) {
            val list = scriptsByUrl.getOrPut(pageUrl) { mutableListOf() }
            synchronized(list) {
                val idx = list.indexOfFirst { it.scriptId == scriptId }
                if (idx >= 0) {
                    list[idx] = updatedEntry
                } else {
                    list.add(updatedEntry)
                }
            }
            if (pageUrl == currentActiveUrl || currentActiveUrl.isBlank()) {
                _activePageScripts.value = synchronized(list) { list.toList() }
            } else if (_activePageScripts.value.any { it.scriptId == scriptId }) {
                _activePageScripts.value = _activePageScripts.value.map { existing ->
                    if (existing.scriptId == scriptId) updatedEntry else existing
                }
            }
        }

        val statusMap = _latestStatusByScriptId.value.toMutableMap()
        statusMap[scriptId] = updatedEntry
        _latestStatusByScriptId.value = statusMap

        val logMsg = if (status == ScriptRunStatus.ERROR) {
            errorMessage.ifBlank { "Lỗi thực thi không xác định" }
        } else {
            "Đã chạy thành công (${formatWorldLabel(world)})"
        }
        appendLog(
            scriptId = scriptId,
            entry = ScriptLogEntry(
                timestampMs = System.currentTimeMillis(),
                level = if (status == ScriptRunStatus.ERROR) "error" else "info",
                world = world,
                pageUrl = pageUrl,
                message = logMsg
            )
        )
        return JSONObject().put("ok", true)
    }

    private fun handleScriptTrace(payload: JSONObject): JSONObject {
        val scriptId = payload.optLong("scriptId", -1L)
        val pageUrl = payload.optString("pageUrl")
        val level = payload.optString("level", "stage")
        val world = payload.optString("world", "engine")
        val message = payload.optString("message")
        if (scriptId > 0L && message.isNotBlank()) {
            appendLog(
                scriptId = scriptId,
                entry = ScriptLogEntry(
                    timestampMs = System.currentTimeMillis(),
                    level = level,
                    world = world,
                    pageUrl = pageUrl,
                    message = message
                )
            )
        }
        return JSONObject().put("ok", true)
    }

    private fun handleScriptLog(payload: JSONObject): JSONObject {
        val scriptId = payload.optLong("scriptId", -1L)
        val pageUrl = payload.optString("pageUrl")
        val level = payload.optString("level", "log")
        val message = payload.optString("message")
        if (scriptId > 0L && message.isNotBlank()) {
            appendLog(
                scriptId = scriptId,
                entry = ScriptLogEntry(
                    timestampMs = System.currentTimeMillis(),
                    level = level,
                    world = "gm",
                    pageUrl = pageUrl,
                    message = message
                )
            )
        }
        return JSONObject().put("ok", true)
    }

    private fun appendLog(scriptId: Long, entry: ScriptLogEntry) {
        val deque = logsByScriptId.getOrPut(scriptId) { ArrayDeque() }
        synchronized(deque) {
            deque.addLast(entry)
            while (deque.size > MAX_LOGS_PER_SCRIPT) {
                deque.removeFirst()
            }
        }
    }

    fun formatWorldLabel(world: String): String = when (world.lowercase()) {
        "page", "direct-page" -> "Page World"
        "content-fallback" -> "Content Fallback"
        "sandbox-fallback" -> "Content Sandbox"
        "content" -> "Content World"
        "engine" -> "Engine"
        else -> world.ifBlank { "Content World" }
    }

    private suspend fun handleGmSetValue(payload: JSONObject): JSONObject {
        val scriptId = payload.optLong("scriptId", -1L)
        val key = payload.optString("key")
        val valueJson = payload.optString("valueJson")
        if (scriptId > 0L && key.isNotEmpty()) {
            repository.setStorageValue(scriptId, key, valueJson)
        }
        return JSONObject().put("ok", true)
    }

    private suspend fun handleGmDeleteValue(payload: JSONObject): JSONObject {
        val scriptId = payload.optLong("scriptId", -1L)
        val key = payload.optString("key")
        if (scriptId > 0L && key.isNotEmpty()) {
            repository.deleteStorageValue(scriptId, key)
        }
        return JSONObject().put("ok", true)
    }

    private fun handleGmOpenInTab(payload: JSONObject): JSONObject {
        val url = payload.optString("url")
        val active = payload.optBoolean("active", true)
        val scheme = runCatching { URI(url).scheme?.lowercase() }.getOrNull()
        if (scheme == "http" || scheme == "https") {
            onOpenTab?.invoke(url, active)
            return JSONObject().put("ok", true)
        }
        return JSONObject().put("ok", false).put("error", "Blocked unsafe URL scheme")
    }

    private fun handleGmSetClipboard(payload: JSONObject): JSONObject {
        val text = payload.optString("text")
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        clipboard?.setPrimaryClip(ClipData.newPlainText("NDB Userscript", text))
        return JSONObject().put("ok", true)
    }

    private fun handleGmNotification(payload: JSONObject): JSONObject {
        val title = payload.optString("title").ifBlank { "Userscript" }
        val text = payload.optString("text")
        onShowNotification?.invoke(title, text)
        return JSONObject().put("ok", true)
    }

    private fun handleGmRegisterMenuCommand(payload: JSONObject): JSONObject {
        val commandId = payload.optString("commandId")
        val scriptId = payload.optLong("scriptId", -1L)
        val scriptName = payload.optString("scriptName")
        val caption = payload.optString("caption")
        val pageUrl = payload.optString("pageUrl")
        val frameId = payload.optInt("frameId", 0)

        if (commandId.isNotBlank() && caption.isNotBlank() && pageUrl.isNotBlank()) {
            val list = commandsByUrl.getOrPut(pageUrl) { mutableListOf() }
            synchronized(list) {
                list.removeAll { it.commandId == commandId }
                list.add(
                    UserscriptMenuCommand(
                        commandId = commandId,
                        scriptId = scriptId,
                        scriptName = scriptName,
                        caption = caption,
                        pageUrl = pageUrl,
                        frameId = frameId
                    )
                )
            }
            if (pageUrl == currentActiveUrl) {
                _menuCommands.value = synchronized(list) { list.toList() }
            }
        }
        return JSONObject().put("ok", true)
    }

    private fun handleGmUnregisterMenuCommand(payload: JSONObject): JSONObject {
        val commandId = payload.optString("commandId")
        val pageUrl = payload.optString("pageUrl")
        val list = commandsByUrl[pageUrl]
        if (list != null) {
            synchronized(list) {
                list.removeAll { it.commandId == commandId }
            }
            if (pageUrl == currentActiveUrl) {
                _menuCommands.value = synchronized(list) { list.toList() }
            }
        }
        return JSONObject().put("ok", true)
    }

    /**
     * Executes CORS-free GM_xmlhttpRequest / GM.xmlHttpRequest natively on Dispatchers.IO.
     * Strictly restricts requests to http/https schemes and enforces a safe max response cap.
     */
    private fun handleGmXhr(payload: JSONObject): JSONObject {
        val rawUrl = payload.optString("url")
        val uri = runCatching { URI(rawUrl) }.getOrNull()
        val scheme = uri?.scheme?.lowercase()
        if (scheme != "http" && scheme != "https") {
            return JSONObject()
                .put("ok", false)
                .put("errorType", "error")
                .put("error", "GM_xmlhttpRequest chỉ cho phép giao thức HTTP/HTTPS")
        }

        val method = payload.optString("method", "GET").uppercase()
            .takeIf { it in setOf("GET", "POST", "PUT", "DELETE", "PATCH", "HEAD", "OPTIONS") }
            ?: "GET"
        val timeoutMs = payload.optInt("timeout", 20_000).coerceIn(1_000, 60_000)
        val responseType = payload.optString("responseType", "text").lowercase()
        val headersObj = payload.optJSONObject("headers")
        val dataStr = if (payload.isNull("data")) null else payload.optString("data")
        val isDataBase64 = payload.optBoolean("isDataBase64", false)

        val conn = (URL(rawUrl).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = timeoutMs
            readTimeout = timeoutMs
            instanceFollowRedirects = true
            doInput = true
        }

        try {
            var hasUserAgent = false
            if (headersObj != null) {
                val keys = headersObj.keys()
                while (keys.hasNext()) {
                    val headerKey = keys.next()
                    val headerVal = headersObj.optString(headerKey)
                    if (headerKey.equals("User-Agent", ignoreCase = true)) {
                        hasUserAgent = true
                    }
                    conn.setRequestProperty(headerKey, headerVal)
                }
            }
            if (!hasUserAgent) {
                conn.setRequestProperty(
                    "User-Agent",
                    "Mozilla/5.0 (Android 15; Mobile; rv:162.0) Gecko/162.0 Firefox/162.0"
                )
            }

            if (dataStr != null && method != "GET" && method != "HEAD") {
                conn.doOutput = true
                val bodyBytes = if (isDataBase64) {
                    Base64.decode(dataStr, Base64.DEFAULT)
                } else {
                    dataStr.toByteArray(Charsets.UTF_8)
                }
                conn.outputStream.use { it.write(bodyBytes) }
            }

            val status = conn.responseCode
            val statusText = conn.responseMessage.orEmpty()
            val finalUrl = conn.url?.toString() ?: rawUrl

            val rawHeaders = buildString {
                conn.headerFields.forEach { (key, values) ->
                    if (key != null && values != null) {
                        values.forEach { v ->
                            append(key).append(": ").append(v).append("\r\n")
                        }
                    }
                }
            }

            val stream = if (status in 200..399) conn.inputStream else (conn.errorStream ?: conn.inputStream)
            val out = ByteArrayOutputStream()
            stream?.use { input ->
                val buffer = ByteArray(8192)
                var total = 0
                while (true) {
                    val read = input.read(buffer)
                    if (read <= 0) break
                    total += read
                    if (total > MAX_XHR_RESPONSE_BYTES) {
                        throw IllegalStateException("Phản hồi GM_xmlhttpRequest vượt quá 10MB")
                    }
                    out.write(buffer, 0, read)
                }
            }
            val bytes = out.toByteArray()
            val contentType = conn.contentType.orEmpty()

            val resp = JSONObject()
                .put("ok", true)
                .put("status", status)
                .put("statusText", statusText)
                .put("finalUrl", finalUrl)
                .put("responseHeaders", rawHeaders)
                .put("contentType", contentType)

            if (responseType == "arraybuffer" || responseType == "blob") {
                resp.put("responseBase64", Base64.encodeToString(bytes, Base64.NO_WRAP))
                resp.put("responseText", "")
            } else {
                resp.put("responseText", bytes.toString(Charsets.UTF_8))
                resp.put("responseBase64", "")
            }
            return resp
        } catch (timeoutEx: java.net.SocketTimeoutException) {
            return JSONObject()
                .put("ok", false)
                .put("errorType", "timeout")
                .put("error", timeoutEx.localizedMessage ?: "Request timed out")
        } catch (t: Throwable) {
            return JSONObject()
                .put("ok", false)
                .put("errorType", "error")
                .put("error", t.localizedMessage ?: "Network request failed")
        } finally {
            conn.disconnect()
        }
    }
}
