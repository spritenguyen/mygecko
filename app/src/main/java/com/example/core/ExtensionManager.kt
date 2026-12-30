package com.example.core

import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.mozilla.geckoview.AllowOrDeny
import org.mozilla.geckoview.GeckoResult
import org.mozilla.geckoview.GeckoRuntime
import org.mozilla.geckoview.GeckoSession
import org.mozilla.geckoview.WebExtension
import org.mozilla.geckoview.WebExtensionController
import java.util.WeakHashMap

sealed class ExtensionStatus {
    data object Checking : ExtensionStatus()
    data object NotInstalled : ExtensionStatus()
    data object Installing : ExtensionStatus()
    data class Installed(
        val version: String,
        val badgeText: String = "",
        val enabled: Boolean = true
    ) : ExtensionStatus()

    data class Error(val message: String) : ExtensionStatus()
}

typealias UBlockStatus = ExtensionStatus

data class ExtensionInstallPromptRequest(
    val extension: WebExtension,
    val permissions: List<String>,
    val origins: List<String>,
    val result: GeckoResult<WebExtension.PermissionPromptResponse>
)

data class ExtensionPopupRequest(
    val extensionId: String,
    val title: String,
    val session: GeckoSession
)

/**
 * Manages official Mozilla AMO WebExtensions via GeckoView WebExtensionController:
 * - uBlock Origin (uBlock0@raymondhill.net)
 * - Violentmonkey ({aecec67f-0d10-4fa7-b7c7-609a2db280cf})
 *
 * Security & lifecycle guarantees:
 * - PromptDelegate NEVER auto-approves unknown extensions; only auto-approves explicit user-triggered
 *   installs of uBlock Origin or Violentmonkey AFTER verifying official Extension ID + Mozilla signature.
 * - Retroactively attaches ActionDelegate & SessionTabDelegate to all open GeckoSessions once loaded.
 * - Merges default BrowserAction + per-session BrowserAction (perTab.withDefault(base)).
 * - Ensures setTabActive(activeSession, true) before triggering action.click() so extension popups
 *   always bind to the currently visible tab.
 */
class ExtensionManager(
    private val runtimeProvider: GeckoRuntimeProvider
) {
    companion object {
        const val UBLOCK_ID = "uBlock0@raymondhill.net"
        const val UBLOCK_AMO_URL =
            "https://addons.mozilla.org/firefox/downloads/latest/ublock-origin/latest.xpi"

        const val VIOLENTMONKEY_ID = "{aecec67f-0d10-4fa7-b7c7-609a2db280cf}"
        const val VIOLENTMONKEY_AMO_URL =
            "https://addons.mozilla.org/firefox/downloads/latest/violentmonkey/latest.xpi"

        private const val POPUP_TIMEOUT_FALLBACK_MS = 700L
    }

    private val mainHandler = Handler(Looper.getMainLooper())

    private val _status = MutableStateFlow<ExtensionStatus>(ExtensionStatus.Checking)
    val status: StateFlow<ExtensionStatus> = _status.asStateFlow()

    private val _violentmonkeyStatus = MutableStateFlow<ExtensionStatus>(ExtensionStatus.Checking)
    val violentmonkeyStatus: StateFlow<ExtensionStatus> = _violentmonkeyStatus.asStateFlow()

    @Volatile
    private var uBlockExtension: WebExtension? = null

    @Volatile
    private var violentmonkeyExtension: WebExtension? = null

    @Volatile
    private var uBlockDefaultAction: WebExtension.Action? = null

    @Volatile
    private var violentmonkeyDefaultAction: WebExtension.Action? = null

    private val uBlockSessionActions = WeakHashMap<GeckoSession, WebExtension.Action>()
    private val violentmonkeySessionActions = WeakHashMap<GeckoSession, WebExtension.Action>()

    @Volatile
    private var currentActiveSession: GeckoSession? = null

    @Volatile
    private var pendingUserUblockInstall: Boolean = false

    @Volatile
    private var pendingUserViolentmonkeyInstall: Boolean = false

    private var promptDelegateInstalled = false
    private var pendingUBlockPopupFallback: Runnable? = null
    private var pendingViolentmonkeyPopupFallback: Runnable? = null

    var liveSessionsProvider: (() -> List<GeckoSession>)? = null
    var onRequestInstallConfirmation: ((ExtensionInstallPromptRequest) -> Unit)? = null
    var onOpenExtensionPopup: ((ExtensionPopupRequest) -> Unit)? = null
    var onOpenExtensionTab: ((url: String?, active: Boolean, reuseIfOpen: Boolean) -> GeckoSession)? = null
    var onCloseExtensionTab: ((GeckoSession) -> Unit)? = null
    var onPopupFallbackNotice: ((String) -> Unit)? = null

    fun initializeAsync() {
        val runtime = runtimeProvider.getOrCreateRuntime()
        installPromptDelegateIfNeeded(runtime)

        _status.value = ExtensionStatus.Checking
        _violentmonkeyStatus.value = ExtensionStatus.Checking

        runtime.webExtensionController.list().accept(
            { list ->
                val foundUblock = list?.firstOrNull { it.id == UBLOCK_ID }
                if (foundUblock != null) {
                    configureManagedExtension(runtime, foundUblock)
                } else {
                    uBlockExtension = null
                    uBlockDefaultAction = null
                    synchronized(uBlockSessionActions) { uBlockSessionActions.clear() }
                    _status.value = ExtensionStatus.NotInstalled
                }

                val foundVm = list?.firstOrNull { it.id == VIOLENTMONKEY_ID }
                if (foundVm != null) {
                    configureManagedExtension(runtime, foundVm)
                } else {
                    violentmonkeyExtension = null
                    violentmonkeyDefaultAction = null
                    synchronized(violentmonkeySessionActions) { violentmonkeySessionActions.clear() }
                    _violentmonkeyStatus.value = ExtensionStatus.NotInstalled
                }
            },
            { err ->
                val msg = err?.localizedMessage ?: "Không kiểm tra được tiện ích mở rộng"
                _status.value = ExtensionStatus.Error(msg)
                _violentmonkeyStatus.value = ExtensionStatus.Error(msg)
            }
        )
    }

    // --- uBlock Origin API ---

    fun installUBlockOrigin() {
        val runtime = runtimeProvider.getOrCreateRuntime()
        installPromptDelegateIfNeeded(runtime)
        pendingUserUblockInstall = true
        _status.value = ExtensionStatus.Installing

        runtime.webExtensionController.install(UBLOCK_AMO_URL).accept(
            { extension ->
                pendingUserUblockInstall = false
                if (extension != null) {
                    configureManagedExtension(runtime, extension)
                } else {
                    _status.value = ExtensionStatus.Error("Cài đặt uBlock Origin thất bại.")
                }
            },
            { error ->
                pendingUserUblockInstall = false
                _status.value = ExtensionStatus.Error(
                    error?.localizedMessage ?: "Không thể tải uBlock Origin từ Mozilla AMO."
                )
            }
        )
    }

    fun updateUBlockOrigin(onComplete: (Boolean, String) -> Unit) {
        val runtime = runtimeProvider.getOrCreateRuntime()
        val ext = uBlockExtension
        if (ext == null) {
            installUBlockOrigin()
            onComplete(false, "Đang cài đặt uBlock Origin…")
            return
        }

        runtime.webExtensionController.update(ext).accept(
            { updated ->
                if (updated != null) {
                    configureManagedExtension(runtime, updated)
                    onComplete(true, "Đã cập nhật uBlock Origin v${updated.metaData.version}")
                } else {
                    onComplete(true, "uBlock Origin đang ở phiên bản mới nhất")
                }
            },
            { error ->
                onComplete(false, error?.localizedMessage ?: "Không thể kiểm tra cập nhật lúc này")
            }
        )
    }

    fun triggerShieldAction(activeSession: GeckoSession? = currentActiveSession) {
        val ext = uBlockExtension
        if (ext == null) {
            installUBlockOrigin()
            return
        }
        triggerExtensionPopup(ext, activeSession)
    }

    fun openUBlockDashboard(): Boolean {
        val ext = uBlockExtension ?: return false
        return openExtensionOptionsPage(ext, fallbackPath = "dashboard.html")
    }

    // --- Violentmonkey API ---

    fun installViolentmonkey() {
        val runtime = runtimeProvider.getOrCreateRuntime()
        installPromptDelegateIfNeeded(runtime)
        pendingUserViolentmonkeyInstall = true
        _violentmonkeyStatus.value = ExtensionStatus.Installing

        runtime.webExtensionController.install(VIOLENTMONKEY_AMO_URL).accept(
            { extension ->
                pendingUserViolentmonkeyInstall = false
                if (extension != null) {
                    configureManagedExtension(runtime, extension)
                } else {
                    _violentmonkeyStatus.value = ExtensionStatus.Error("Cài đặt Violentmonkey thất bại.")
                }
            },
            { error ->
                pendingUserViolentmonkeyInstall = false
                _violentmonkeyStatus.value = ExtensionStatus.Error(
                    error?.localizedMessage ?: "Không thể tải Violentmonkey từ Mozilla AMO."
                )
            }
        )
    }

    fun updateViolentmonkey(onComplete: (Boolean, String) -> Unit) {
        val runtime = runtimeProvider.getOrCreateRuntime()
        val ext = violentmonkeyExtension
        if (ext == null) {
            installViolentmonkey()
            onComplete(false, "Đang cài đặt Violentmonkey…")
            return
        }

        runtime.webExtensionController.update(ext).accept(
            { updated ->
                if (updated != null) {
                    configureManagedExtension(runtime, updated)
                    onComplete(true, "Đã cập nhật Violentmonkey v${updated.metaData.version}")
                } else {
                    onComplete(true, "Violentmonkey đang ở phiên bản mới nhất")
                }
            },
            { error ->
                onComplete(false, error?.localizedMessage ?: "Không thể kiểm tra cập nhật lúc này")
            }
        )
    }

    fun triggerViolentmonkeyAction(activeSession: GeckoSession? = currentActiveSession) {
        val ext = violentmonkeyExtension
        if (ext == null) {
            installViolentmonkey()
            return
        }
        triggerExtensionPopup(ext, activeSession)
    }

    fun openViolentmonkeyDashboard(): Boolean {
        val ext = violentmonkeyExtension ?: return false
        return openExtensionOptionsPage(ext, fallbackPath = "options/index.html")
    }

    fun openDashboardById(extensionId: String): Boolean = when (extensionId) {
        UBLOCK_ID -> openUBlockDashboard()
        VIOLENTMONKEY_ID -> openViolentmonkeyDashboard()
        else -> false
    }

    fun resolveExtensionDisplayName(url: String?): String {
        if (url.isNullOrBlank()) return "Tiện ích mở rộng"
        val vmBase = violentmonkeyExtension?.metaData?.baseUrl
        if (!vmBase.isNullOrBlank() && url.startsWith(vmBase)) {
            return "Violentmonkey"
        }
        val ublockBase = uBlockExtension?.metaData?.baseUrl
        if (!ublockBase.isNullOrBlank() && url.startsWith(ublockBase)) {
            return "uBlock Origin"
        }
        return "Tiện ích mở rộng"
    }

    // --- Session & Active Tab Synchronization ---

    fun onActiveSessionChanged(session: GeckoSession?) {
        currentActiveSession = session
        if (session != null && session.isOpen) {
            attachToSession(session)
            runCatching {
                runtimeProvider.getOrCreateRuntime().webExtensionController.setTabActive(session, true)
            }
        }
        publishStatusForExtension(UBLOCK_ID)
        publishStatusForExtension(VIOLENTMONKEY_ID)
    }

    fun attachToSession(session: GeckoSession) {
        if (!session.isOpen) return
        listOfNotNull(uBlockExtension, violentmonkeyExtension).forEach { ext ->
            session.webExtensionController.setActionDelegate(ext, createActionDelegate())
            session.webExtensionController.setTabDelegate(ext, createSessionTabDelegate())
        }
    }

    // --- Shared Extension Helpers ---

    private fun triggerExtensionPopup(ext: WebExtension, activeSession: GeckoSession?) {
        val targetSession = activeSession ?: currentActiveSession
        if (targetSession != null && targetSession.isOpen) {
            currentActiveSession = targetSession
            attachToSession(targetSession)
            runCatching {
                runtimeProvider.getOrCreateRuntime().webExtensionController.setTabActive(targetSession, true)
            }
        }

        val action = resolveActionForSession(ext.id, targetSession)
        if (action != null) {
            cancelPendingPopupFallback(ext.id)
            val fallback = Runnable {
                clearFallbackRef(ext.id)
                if (!openExtensionPopupFallback(ext)) {
                    onPopupFallbackNotice?.invoke(
                        "Không thể mở popup ${displayTitleFor(ext.id)} trên trang nội bộ này"
                    )
                }
            }
            setFallbackRef(ext.id, fallback)
            mainHandler.postDelayed(fallback, POPUP_TIMEOUT_FALLBACK_MS)
            runCatching { action.click() }.onFailure {
                cancelPendingPopupFallback(ext.id)
                openDashboardById(ext.id)
            }
        } else {
            if (!openExtensionPopupFallback(ext)) {
                openDashboardById(ext.id)
            }
        }
    }

    private fun openExtensionOptionsPage(ext: WebExtension, fallbackPath: String): Boolean {
        val resolvedUrl = resolveOptionsUrl(ext, fallbackPath) ?: return false
        onOpenExtensionTab?.invoke(resolvedUrl, true, true)
        return true
    }

    private fun resolveOptionsUrl(ext: WebExtension, fallbackPath: String): String? {
        val baseUrl = ext.metaData.baseUrl?.trimEnd('/')
        val rawOptions = ext.metaData.optionsPageUrl?.trim()
        return when {
            !rawOptions.isNullOrBlank() && rawOptions.startsWith("moz-extension://") -> rawOptions
            !rawOptions.isNullOrBlank() && !baseUrl.isNullOrBlank() ->
                "$baseUrl/${rawOptions.trimStart('/')}"
            !baseUrl.isNullOrBlank() -> "$baseUrl/$fallbackPath"
            else -> null
        }
    }

    private fun isExtensionDashboardUrl(url: String?): Boolean {
        if (url.isNullOrBlank() || !url.startsWith("moz-extension://")) return false
        val cleanUrl = url.substringBefore('#').substringBefore('?')
        val ublockDash = uBlockExtension?.let { resolveOptionsUrl(it, "dashboard.html") }
            ?.substringBefore('#')?.substringBefore('?')
        if (ublockDash != null && cleanUrl.equals(ublockDash, ignoreCase = true)) return true
        val vmDash = violentmonkeyExtension?.let { resolveOptionsUrl(it, "options/index.html") }
            ?.substringBefore('#')?.substringBefore('?')
        if (vmDash != null && cleanUrl.equals(vmDash, ignoreCase = true)) return true
        return false
    }

    private fun openExtensionPopupFallback(ext: WebExtension): Boolean {
        val baseUrl = ext.metaData.baseUrl
        if (!baseUrl.isNullOrBlank()) {
            val popupPath = when (ext.id) {
                UBLOCK_ID -> "popup-fenix.html"
                VIOLENTMONKEY_ID -> "popup/index.html"
                else -> return openDashboardById(ext.id)
            }
            val popupUrl = "${baseUrl.trimEnd('/')}/$popupPath"
            val runtime = runtimeProvider.getOrCreateRuntime()
            val popupSession = GeckoSession()
            popupSession.open(runtime)
            popupSession.webExtensionController.setTabDelegate(ext, createSessionTabDelegate())
            onOpenExtensionPopup?.invoke(
                ExtensionPopupRequest(
                    extensionId = ext.id,
                    title = displayTitleFor(ext.id),
                    session = popupSession
                )
            )
            popupSession.loadUri(popupUrl)
            return true
        }
        return openDashboardById(ext.id)
    }

    private fun setFallbackRef(extensionId: String, runnable: Runnable) {
        when (extensionId) {
            UBLOCK_ID -> pendingUBlockPopupFallback = runnable
            VIOLENTMONKEY_ID -> pendingViolentmonkeyPopupFallback = runnable
        }
    }

    private fun clearFallbackRef(extensionId: String) {
        when (extensionId) {
            UBLOCK_ID -> pendingUBlockPopupFallback = null
            VIOLENTMONKEY_ID -> pendingViolentmonkeyPopupFallback = null
        }
    }

    private fun cancelPendingPopupFallback(extensionId: String) {
        val ref = when (extensionId) {
            UBLOCK_ID -> pendingUBlockPopupFallback
            VIOLENTMONKEY_ID -> pendingViolentmonkeyPopupFallback
            else -> null
        }
        if (ref != null) {
            mainHandler.removeCallbacks(ref)
            clearFallbackRef(extensionId)
        }
    }

    private fun resolveActionForSession(extensionId: String, session: GeckoSession?): WebExtension.Action? {
        val base = when (extensionId) {
            UBLOCK_ID -> uBlockDefaultAction
            VIOLENTMONKEY_ID -> violentmonkeyDefaultAction
            else -> null
        }
        val map = when (extensionId) {
            UBLOCK_ID -> uBlockSessionActions
            VIOLENTMONKEY_ID -> violentmonkeySessionActions
            else -> return base
        }
        val perTab = if (session != null) {
            synchronized(map) { map[session] }
        } else {
            null
        }
        return when {
            base != null && perTab != null -> perTab.withDefault(base)
            perTab != null -> perTab
            else -> base
        }
    }

    private fun publishStatusForExtension(extensionId: String) {
        val ext = when (extensionId) {
            UBLOCK_ID -> uBlockExtension
            VIOLENTMONKEY_ID -> violentmonkeyExtension
            else -> null
        } ?: return

        val stateFlow = when (extensionId) {
            UBLOCK_ID -> _status
            VIOLENTMONKEY_ID -> _violentmonkeyStatus
            else -> return
        }

        val resolved = resolveActionForSession(extensionId, currentActiveSession)
        val current = stateFlow.value
        val version = (current as? ExtensionStatus.Installed)?.version ?: ext.metaData.version
        stateFlow.value = ExtensionStatus.Installed(
            version = version,
            badgeText = resolved?.badgeText.orEmpty(),
            enabled = resolved?.enabled ?: ext.metaData.enabled
        )
    }

    private fun displayTitleFor(extensionId: String): String = when (extensionId) {
        UBLOCK_ID -> "uBlock Origin"
        VIOLENTMONKEY_ID -> "Violentmonkey"
        else -> "Tiện ích mở rộng"
    }

    private fun installPromptDelegateIfNeeded(runtime: GeckoRuntime) {
        if (promptDelegateInstalled) return
        promptDelegateInstalled = true

        runtime.webExtensionController.promptDelegate = object : WebExtensionController.PromptDelegate {
            override fun onInstallPromptRequest(
                extension: WebExtension,
                permissions: Array<out String>,
                origins: Array<out String>,
                dataCollectionPermissions: Array<out String>
            ): GeckoResult<WebExtension.PermissionPromptResponse> {
                val isVerifiedUblock = pendingUserUblockInstall &&
                    extension.id == UBLOCK_ID &&
                    isSignedByMozilla(extension)

                val isVerifiedViolentmonkey = pendingUserViolentmonkeyInstall &&
                    extension.id == VIOLENTMONKEY_ID &&
                    isSignedByMozilla(extension)

                if (isVerifiedUblock || isVerifiedViolentmonkey) {
                    return GeckoResult.fromValue(
                        WebExtension.PermissionPromptResponse(
                            /* isPermissionsGranted = */ true,
                            /* isPrivateModeGranted = */ true,
                            /* isTechnicalAndInteractionDataGranted = */ false
                        )
                    )
                }

                // Security Hardening: NEVER silently approve any other extension!
                val promptResult = GeckoResult<WebExtension.PermissionPromptResponse>()
                val handler = onRequestInstallConfirmation
                if (handler != null) {
                    handler.invoke(
                        ExtensionInstallPromptRequest(
                            extension = extension,
                            permissions = permissions.toList(),
                            origins = origins.toList(),
                            result = promptResult
                        )
                    )
                } else {
                    promptResult.complete(
                        WebExtension.PermissionPromptResponse(false, false, false)
                    )
                }
                return promptResult
            }
        }
    }

    private fun isSignedByMozilla(extension: WebExtension): Boolean {
        val signedState = extension.metaData.signedState
        return signedState == WebExtension.SignedStateFlags.SIGNED ||
            signedState == WebExtension.SignedStateFlags.PRELIMINARY ||
            signedState == WebExtension.SignedStateFlags.SYSTEM ||
            signedState == WebExtension.SignedStateFlags.PRIVILEGED
    }

    private fun setManagedExtensionRef(extension: WebExtension) {
        when (extension.id) {
            UBLOCK_ID -> uBlockExtension = extension
            VIOLENTMONKEY_ID -> violentmonkeyExtension = extension
        }
    }

    private fun configureManagedExtension(runtime: GeckoRuntime, extension: WebExtension) {
        setManagedExtensionRef(extension)
        bindExtensionDelegatesAndSessions(runtime, extension)

        val controller = runtime.webExtensionController
        controller.setAllowedInPrivateBrowsing(extension, true).accept(
            { updatedExt ->
                val target = updatedExt ?: extension
                setManagedExtensionRef(target)
                controller.enable(target, WebExtensionController.EnableSource.USER).accept(
                    { enabledExt ->
                        val finalExt = enabledExt ?: target
                        setManagedExtensionRef(finalExt)
                        bindExtensionDelegatesAndSessions(runtime, finalExt)
                        publishStatusForExtension(finalExt.id)
                    },
                    {
                        bindExtensionDelegatesAndSessions(runtime, target)
                        publishStatusForExtension(target.id)
                    }
                )
            },
            {
                bindExtensionDelegatesAndSessions(runtime, extension)
                publishStatusForExtension(extension.id)
            }
        )
    }

    private fun bindExtensionDelegatesAndSessions(runtime: GeckoRuntime, extension: WebExtension) {
        extension.setActionDelegate(createActionDelegate())
        extension.tabDelegate = createExtensionTabDelegate()

        val liveSessions = liveSessionsProvider?.invoke().orEmpty()
        for (session in liveSessions) {
            if (session.isOpen) {
                session.webExtensionController.setActionDelegate(extension, createActionDelegate())
                session.webExtensionController.setTabDelegate(extension, createSessionTabDelegate())
            }
        }

        val active = currentActiveSession?.takeIf { it.isOpen } ?: liveSessions.firstOrNull()
        if (active != null && active.isOpen) {
            currentActiveSession = active
            active.webExtensionController.setActionDelegate(extension, createActionDelegate())
            active.webExtensionController.setTabDelegate(extension, createSessionTabDelegate())
            runCatching { runtime.webExtensionController.setTabActive(active, true) }
        }
    }

    private fun createActionDelegate(): WebExtension.ActionDelegate = object : WebExtension.ActionDelegate {
        override fun onBrowserAction(
            extension: WebExtension,
            session: GeckoSession?,
            action: WebExtension.Action
        ) {
            when (extension.id) {
                UBLOCK_ID -> {
                    if (session == null) {
                        uBlockDefaultAction = action
                    } else {
                        synchronized(uBlockSessionActions) { uBlockSessionActions[session] = action }
                    }
                    publishStatusForExtension(UBLOCK_ID)
                }
                VIOLENTMONKEY_ID -> {
                    if (session == null) {
                        violentmonkeyDefaultAction = action
                    } else {
                        synchronized(violentmonkeySessionActions) {
                            violentmonkeySessionActions[session] = action
                        }
                    }
                    publishStatusForExtension(VIOLENTMONKEY_ID)
                }
            }
        }

        override fun onTogglePopup(
            extension: WebExtension,
            action: WebExtension.Action
        ): GeckoResult<GeckoSession> = openPopupSession(extension)

        override fun onOpenPopup(
            extension: WebExtension,
            action: WebExtension.Action
        ): GeckoResult<GeckoSession> = openPopupSession(extension)
    }

    private fun openPopupSession(extension: WebExtension): GeckoResult<GeckoSession> {
        cancelPendingPopupFallback(extension.id)
        val runtime = runtimeProvider.getOrCreateRuntime()
        val popupSession = GeckoSession()
        popupSession.open(runtime)
        popupSession.webExtensionController.setTabDelegate(extension, createSessionTabDelegate())
        onOpenExtensionPopup?.invoke(
            ExtensionPopupRequest(
                extensionId = extension.id,
                title = displayTitleFor(extension.id),
                session = popupSession
            )
        )
        return GeckoResult.fromValue(popupSession)
    }

    private fun createExtensionTabDelegate(): WebExtension.TabDelegate = object : WebExtension.TabDelegate {
        override fun onNewTab(
            source: WebExtension,
            createDetails: WebExtension.CreateTabDetails
        ): GeckoResult<GeckoSession>? {
            val opener = onOpenExtensionTab ?: return null
            val active = createDetails.active != false
            val targetUrl = createDetails.url
            val reuseIfOpen = isExtensionDashboardUrl(targetUrl)
            val session = opener.invoke(targetUrl, active, reuseIfOpen)
            return GeckoResult.fromValue(session)
        }
    }

    private fun createSessionTabDelegate(): WebExtension.SessionTabDelegate =
        object : WebExtension.SessionTabDelegate {
            override fun onUpdateTab(
                extension: WebExtension,
                session: GeckoSession,
                details: WebExtension.UpdateTabDetails
            ): GeckoResult<AllowOrDeny> {
                return GeckoResult.fromValue(AllowOrDeny.ALLOW)
            }

            override fun onCloseTab(
                extension: WebExtension?,
                session: GeckoSession
            ): GeckoResult<AllowOrDeny> {
                onCloseExtensionTab?.invoke(session)
                return GeckoResult.fromValue(AllowOrDeny.ALLOW)
            }
        }
}
