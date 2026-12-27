package com.example.userscript

import android.util.Base64
import com.example.data.db.UserscriptDao
import com.example.data.db.UserscriptEntity
import com.example.data.db.UserscriptResourceDao
import com.example.data.db.UserscriptResourceEntity
import com.example.data.db.UserscriptStorageDao
import com.example.data.db.UserscriptStorageEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL

data class MatchedUserscriptBundle(
    val script: UserscriptEntity,
    val storage: Map<String, String>,
    val requires: List<String>,
    val resourcesText: Map<String, String>,
    val resourcesDataUri: Map<String, String>
)

sealed class ScriptInstallResult {
    data class Installed(val script: UserscriptEntity, val isUpdate: Boolean) : ScriptInstallResult()
    data class Failure(val message: String) : ScriptInstallResult()
}

/**
 * Local Room-backed repository for Userscripts, GM key-value storage, and cached @require/@resource assets.
 * Uses standard JDK HttpURLConnection on Dispatchers.IO (zero extra network library bloat).
 */
class UserscriptRepository(
    private val scriptDao: UserscriptDao,
    private val storageDao: UserscriptStorageDao,
    private val resourceDao: UserscriptResourceDao
) {
    companion object {
        private const val MAX_SCRIPT_BYTES = 5 * 1024 * 1024 // 5 MB safety cap
        private const val MAX_RESOURCE_BYTES = 4 * 1024 * 1024 // 4 MB per @require/@resource
        private const val CONNECT_TIMEOUT_MS = 12_000
        private const val READ_TIMEOUT_MS = 18_000
    }

    val allScripts: Flow<List<UserscriptEntity>> = scriptDao.observeAll()

    suspend fun getAllOnce(): List<UserscriptEntity> = withContext(Dispatchers.IO) {
        scriptDao.getAllOnce()
    }

    suspend fun getById(id: Long): UserscriptEntity? = withContext(Dispatchers.IO) {
        scriptDao.getById(id)
    }

    suspend fun findExistingByIdentity(namespace: String, name: String): UserscriptEntity? =
        withContext(Dispatchers.IO) {
            scriptDao.getByIdentity(namespace, name)
        }

    suspend fun setEnabled(id: Long, enabled: Boolean) = withContext(Dispatchers.IO) {
        scriptDao.setEnabled(id, enabled)
    }

    suspend fun deleteScript(id: Long) = withContext(Dispatchers.IO) {
        scriptDao.deleteById(id)
    }

    suspend fun clearScriptStorage(scriptId: Long) = withContext(Dispatchers.IO) {
        storageDao.clearScriptStorage(scriptId)
    }

    suspend fun setStorageValue(scriptId: Long, key: String, valueJson: String) =
        withContext(Dispatchers.IO) {
            storageDao.upsert(
                UserscriptStorageEntity(
                    scriptId = scriptId,
                    storageKey = key,
                    valueJson = valueJson,
                    updatedAt = System.currentTimeMillis()
                )
            )
        }

    suspend fun deleteStorageValue(scriptId: Long, key: String) = withContext(Dispatchers.IO) {
        storageDao.deleteKey(scriptId, key)
    }

    suspend fun fetchRemoteScriptText(rawUrl: String): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val uri = URI(rawUrl.trim())
            val scheme = uri.scheme?.lowercase()
            require(scheme == "http" || scheme == "https") {
                "Chỉ hỗ trợ tải userscript qua giao thức HTTP/HTTPS"
            }
            val downloaded = downloadBytes(rawUrl.trim(), MAX_SCRIPT_BYTES)
            downloaded.bytes.toString(Charsets.UTF_8)
        }
    }

    /**
     * Installs a new script or updates an existing script (by editScriptId or namespace+name identity).
     * Also fetches and caches all declared @require and @resource dependencies locally.
     */
    suspend fun saveOrInstallScript(
        sourceCode: String,
        sourceUrl: String = "",
        fallbackName: String = "Untitled Userscript",
        editScriptId: Long? = null
    ): ScriptInstallResult = withContext(Dispatchers.IO) {
        if (sourceCode.isBlank()) {
            return@withContext ScriptInstallResult.Failure("Mã nguồn userscript không được để trống")
        }
        val meta = UserscriptParser.parse(sourceCode, fallbackName = fallbackName, sourceUrl = sourceUrl)
        val now = System.currentTimeMillis()

        val existing = when {
            editScriptId != null && editScriptId > 0L -> scriptDao.getById(editScriptId)
            else -> scriptDao.getByIdentity(meta.namespace, meta.name)
        }

        val entityToSave = UserscriptEntity(
            id = existing?.id ?: 0L,
            name = meta.name,
            namespace = meta.namespace,
            version = meta.version,
            author = meta.author,
            description = meta.description,
            sourceCode = sourceCode,
            matchesJson = UserscriptParser.listToJson(meta.matches),
            includesJson = UserscriptParser.listToJson(meta.includes),
            excludesJson = UserscriptParser.listToJson(meta.excludes),
            excludeMatchesJson = UserscriptParser.listToJson(meta.excludeMatches),
            grantsJson = UserscriptParser.listToJson(meta.grants),
            requiresJson = UserscriptParser.listToJson(meta.requires),
            resourcesJson = UserscriptParser.mapToJson(meta.resources),
            connectsJson = UserscriptParser.listToJson(meta.connects),
            runAt = meta.runAt,
            noFrames = meta.noFrames,
            iconUrl = meta.iconUrl,
            sourceUrl = sourceUrl.ifBlank { existing?.sourceUrl.orEmpty() },
            updateUrl = meta.updateUrl.ifBlank { existing?.updateUrl.orEmpty() },
            downloadUrl = meta.downloadUrl.ifBlank { existing?.downloadUrl.orEmpty() },
            enabled = existing?.enabled ?: true,
            installedAt = existing?.installedAt ?: now,
            updatedAt = now
        )

        val savedId = runCatching {
            if (existing != null) {
                scriptDao.update(entityToSave)
                existing.id
            } else {
                scriptDao.insert(entityToSave)
            }
        }.getOrElse { err ->
            return@withContext ScriptInstallResult.Failure(
                err.localizedMessage ?: "Không thể lưu userscript (có thể bị trùng tên và namespace)"
            )
        }

        // Fetch and cache @require and @resource dependencies cleanly
        refreshDependenciesForScript(savedId, meta)

        val savedEntity = scriptDao.getById(savedId) ?: entityToSave.copy(id = savedId)
        ScriptInstallResult.Installed(script = savedEntity, isUpdate = existing != null)
    }

    suspend fun checkAndUpdateScript(scriptId: Long): ScriptInstallResult = withContext(Dispatchers.IO) {
        val existing = scriptDao.getById(scriptId)
            ?: return@withContext ScriptInstallResult.Failure("Không tìm thấy userscript")
        val targetUrl = existing.downloadUrl.ifBlank {
            existing.updateUrl.ifBlank { existing.sourceUrl }
        }
        if (targetUrl.isBlank()) {
            return@withContext ScriptInstallResult.Failure("Script này không có URL cập nhật (@downloadURL / @updateURL)")
        }
        val fetched = fetchRemoteScriptText(targetUrl)
        val remoteCode = fetched.getOrElse {
            return@withContext ScriptInstallResult.Failure("Không thể tải bản cập nhật: ${it.localizedMessage}")
        }
        if (!UserscriptParser.hasMetadataHeader(remoteCode)) {
            return@withContext ScriptInstallResult.Failure("Tệp tải về không chứa tiêu đề // ==UserScript== hợp lệ")
        }
        saveOrInstallScript(
            sourceCode = remoteCode,
            sourceUrl = targetUrl,
            fallbackName = existing.name,
            editScriptId = existing.id
        )
    }

    suspend fun findMatchingBundles(url: String, isTopFrame: Boolean): List<MatchedUserscriptBundle> =
        withContext(Dispatchers.IO) {
            val enabledScripts = scriptDao.getAllEnabledOnce()
            val matched = enabledScripts.filter { UserscriptMatcher.matchesScript(it, url, isTopFrame) }
            if (matched.isEmpty()) return@withContext emptyList()

            val ids = matched.map { it.id }
            val storageByScript = storageDao.getAllForScripts(ids).groupBy { it.scriptId }
            val resourcesByScript = resourceDao.getAllForScripts(ids).groupBy { it.scriptId }

            matched.map { script ->
                val storageMap = storageByScript[script.id].orEmpty()
                    .associate { it.storageKey to it.valueJson }
                val resList = resourcesByScript[script.id].orEmpty()

                val declaredRequires = UserscriptParser.jsonToList(script.requiresJson)
                val cachedRequiresByName = resList
                    .filter { it.resourceType == "require" }
                    .associateBy { it.resourceName }
                val orderedRequires = declaredRequires.mapNotNull { reqUrl ->
                    cachedRequiresByName[reqUrl]?.textContent?.takeIf { it.isNotBlank() }
                }

                val resTextMap = linkedMapOf<String, String>()
                val resDataUriMap = linkedMapOf<String, String>()
                resList.filter { it.resourceType == "resource" }.forEach { res ->
                    resTextMap[res.resourceName] = res.textContent
                    resDataUriMap[res.resourceName] = res.dataUri
                }

                MatchedUserscriptBundle(
                    script = script,
                    storage = storageMap,
                    requires = orderedRequires,
                    resourcesText = resTextMap,
                    resourcesDataUri = resDataUriMap
                )
            }
        }

    private suspend fun refreshDependenciesForScript(scriptId: Long, meta: ParsedUserscriptMetadata) {
        resourceDao.deleteForScript(scriptId)
        val cached = mutableListOf<UserscriptResourceEntity>()
        val now = System.currentTimeMillis()

        for (reqUrl in meta.requires) {
            runCatching {
                val downloaded = downloadBytes(reqUrl, MAX_RESOURCE_BYTES)
                cached += UserscriptResourceEntity(
                    scriptId = scriptId,
                    resourceType = "require",
                    resourceName = reqUrl,
                    url = reqUrl,
                    mimeType = downloaded.mimeType.ifBlank { "application/javascript" },
                    textContent = downloaded.bytes.toString(Charsets.UTF_8),
                    dataUri = "",
                    fetchedAt = now
                )
            }
        }

        for ((resName, resUrl) in meta.resources) {
            runCatching {
                val downloaded = downloadBytes(resUrl, MAX_RESOURCE_BYTES)
                val mime = downloaded.mimeType.ifBlank { "text/plain" }
                val base64 = Base64.encodeToString(downloaded.bytes, Base64.NO_WRAP)
                val text = if (mime.startsWith("text/") || mime.contains("json") || mime.contains("xml") || mime.contains("javascript") || mime.contains("css")) {
                    downloaded.bytes.toString(Charsets.UTF_8)
                } else {
                    ""
                }
                cached += UserscriptResourceEntity(
                    scriptId = scriptId,
                    resourceType = "resource",
                    resourceName = resName,
                    url = resUrl,
                    mimeType = mime,
                    textContent = text,
                    dataUri = "data:$mime;base64,$base64",
                    fetchedAt = now
                )
            }
        }

        if (cached.isNotEmpty()) {
            resourceDao.upsertAll(cached)
        }
    }

    private data class DownloadedBytes(val bytes: ByteArray, val mimeType: String)

    private fun downloadBytes(rawUrl: String, maxBytes: Int): DownloadedBytes {
        val uri = URI(rawUrl)
        val scheme = uri.scheme?.lowercase()
        require(scheme == "http" || scheme == "https") { "Unsupported scheme: $scheme" }

        val conn = (URL(rawUrl).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "NDB-Browser/1.0 UserscriptEngine")
            setRequestProperty("Accept", "*/*")
        }
        try {
            val status = conn.responseCode
            if (status !in 200..299) {
                throw IllegalStateException("HTTP $status")
            }
            val mime = conn.contentType?.substringBefore(';')?.trim().orEmpty()
            val out = ByteArrayOutputStream()
            conn.inputStream.use { input ->
                val buffer = ByteArray(8192)
                var total = 0
                while (true) {
                    val read = input.read(buffer)
                    if (read <= 0) break
                    total += read
                    if (total > maxBytes) {
                        throw IllegalStateException("Tệp vượt quá giới hạn dung lượng cho phép")
                    }
                    out.write(buffer, 0, read)
                }
            }
            return DownloadedBytes(out.toByteArray(), mime)
        } finally {
            conn.disconnect()
        }
    }
}
