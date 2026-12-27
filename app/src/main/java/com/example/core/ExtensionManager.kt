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

sealed class UBlockStatus {
    data object Checking : UBlockStatus()
    data object NotInstalled : UBlockStatus()
    data object Installing : UBlockStatus()
    data class Installed(
        val version: String,
        val badgeText: String = "",
        val enabled: Boolean = true
    ) : UBlockStatus()

    data class Error(val message: String) : UBlockStatus()
}

data class ExtensionInstallPromptRequest(
    val extension: WebExtension,
    val permissions: List<String>,
    val origins: List<String>,
    val result: GeckoResult<WebExtension.PermissionPromptResponse>
)

/**
 * Manages uBlock Origin lifecycle via Mozilla GeckoView WebExtensionController:
 * - Detects installed uBlock0@raymondhill.net via list()
 * - Installs directly from official Mozilla AMO URL so filters & builds stay self-updating
 * - Security-hardened PromptDelegate: NEVER auto-approves unknown extensions;
 *   only auto-approves explicit user-triggered uBlock Origin install AFTER verifying ID + signature
 * - Retroactively attaches ActionDelegate & SessionTabDelegate to all open GeckoSessions once loaded
 * - Merges default BrowserAction + per-session BrowserAction (defaultAction.withOverride(sessionAction))
 * - Ensures setTabActive(activeSession, true) before triggering action.click() so uBlock popup binds to the current site
 */
class ExtensionManager(
    private val runtimeProvider: GeckoRuntimeProvider
) {
    companion object {
        const val UBLOCK_ID = "uBlock0@raymondhill.net"
        const val UBLOCK_AMO_URL =
            "https://addons.mozilla.org/firefox/downloads/latest/ublock-origin/latest.xpi"
        private const val POPUP_TIMEOUT_FALLBACK_MS = 700L
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val _status = MutableStateFlow<UBlockStatus>(UBlockStatus.Checking)
    val status: StateFlow<UBlockStatus> = _status.asStateFlow()

    @Volatile
    private var uBlockExtension: WebExtension? = null

    @Volatile
    private var defaultBrowserAction: WebExtension.Action? = null

    private val sessionBrowserActions = WeakHashMap<GeckoSession, WebExtension.Action>()

    @Volatile
    private var currentActiveSession: GeckoSession? = null

    @Volatile
    private var pendingUserUblockInstall: Boolean = false

    private var promptDelegateInstalled = false
    private var pendingPopupFallbackRunnable: Runnable? = null

    var liveSessionsProvider: (() -> List<GeckoSession>)? = null
    var onRequestInstallConfirmation: ((ExtensionInstallPromptRequest) -> Unit)? = null
    var onOpenExtensionPopup: ((GeckoSession) -> Unit)? = null
    var onOpenExtensionTab: ((String?) -> GeckoSession)? = null
    var onPopupFallbackNotice: ((String) -> Unit)? = null

    fun initializeAsync() {
        val runtime = runtimeProvider.getOrCreateRuntime()
        installPromptDelegateIfNeeded(runtime)

        _status.value = UBlockStatus.Checking
        runtime.webExtensionController.list().accept(
            { list ->
                val found = list?.firstOrNull { it.id == UBLOCK_ID }
                if (found != null) {
                    configureUBlockExtension(runtime, found)
                } else {
                    uBlockExtension = null
                    defaultBrowserAction = null
                    synchronized(sessionBrowserActions) { sessionBrowserActions.clear() }
                    _status.value = UBlockStatus.NotInstalled
                }
            },
            { err ->
                _status.value = UBlockStatus.Error(err?.localizedMessage ?: "Không kiểm tra được uBlock Origin")
            }
        )
    }

    /**
     * Triggered explicitly by the user (banner / Shield icon / Settings) to install uBlock Origin from AMO.
     */
    fun installUBlockOrigin() {
        val runtime = runtimeProvider.getOrCreateRuntime()
        installPromptDelegateIfNeeded(runtime)
        pendingUserUblockInstall = true
        _status.value = UBlockStatus.Installing

        runtime.webExtensionController.install(UBLOCK_AMO_URL).accept(
            { extension ->
                pendingUserUblockInstall = false
                if (extension != null) {
                    configureUBlockExtension(runtime, extension)
                } else {
                    _status.value = UBlockStatus.Error("Cài đặt uBlock Origin thất bại.")
                }
            },
            { error ->
                pendingUserUblockInstall = false
                _status.value = UBlockStatus.Error(
                    error?.localizedMessage ?: "Không thể tải uBlock Origin từ Mozilla AMO."
                )
            }
        )
    }

    /**
     * Checks and applies updates for uBlock Origin manually from Settings.
     */
    fun updateUBlockOrigin(onComplete: (Boolean, String) -> Unit) {
        val runtime = runtimeProvider.getOrCreateRuntime()
        val ext = uBlockExtension
        if (ext == null) {
            installUBlockOrigin()
            onComplete(false, "Đang cài đặt uBlock Origin...")
            return
        }

        runtime.webExtensionController.update(ext).accept(
            { updated ->
                if (updated != null) {
                    configureUBlockExtension(runtime, updated)
                    val ver = updated.metaData.version
                    onComplete(true, "Đã cập nhật uBlock Origin v$ver")
                } else {
                    onComplete(true, "uBlock Origin đang ở phiên bản mới nhất")
                }
            },
            { error ->
                onComplete(false, error?.localizedMessage ?: "Không thể kiểm tra cập nhật lúc này")
            }
        )
    }

    /**
     * Keeps ExtensionManager synchronized with the currently visible GeckoSession so
     * badgeText and browserAction.click() always target the active tab.
     */
    fun onActiveSessionChanged(session: GeckoSession?) {
        currentActiveSession = session
        if (session != null && session.isOpen) {
            attachToSession(session)
            runCatching {
                runtimeProvider.getOrCreateRuntime().webExtensionController.setTabActive(session, true)
            }
        }
        publishStatusForActiveSession()
    }

    /**
     * Opens the official uBlock Origin per-site toggle popup via its Browser Action,
     * or starts installation if not yet installed. Includes a safety fallback so tapping never fails silently.
     */
    fun triggerShieldAction(activeSession: GeckoSession? = currentActiveSession) {
        val ext = uBlockExtension
        if (ext == null) {
            installUBlockOrigin()
            return
        }

        val targetSession = activeSession ?: currentActiveSession
        if (targetSession != null && targetSession.isOpen) {
            currentActiveSession = targetSession
            attachToSession(targetSession)
            runCatching {
                runtimeProvider.getOrCreateRuntime().webExtensionController.setTabActive(targetSession, true)
            }
        }

        val action = resolveActionForSession(targetSession)
        if (action != null) {
            cancelPendingPopupFallback()
            val fallback = Runnable {
                pendingPopupFallbackRunnable = null
                if (!openUBlockPopupFallback(ext)) {
                    onPopupFallbackNotice?.invoke("Không thể mở popup uBlock trên trang nội bộ này")
                }
            }
            pendingPopupFallbackRunnable = fallback
            mainHandler.postDelayed(fallback, POPUP_TIMEOUT_FALLBACK_MS)
            runCatching { action.click() }.onFailure {
                cancelPendingPopupFallback()
                openUBlockDashboard()
            }
        } else {
            openUBlockDashboard()
        }
    }

    fun openUBlockDashboard(): Boolean {
        val ext = uBlockExtension ?: return false
        val optionsUrl = ext.metaData.optionsPageUrl
        if (!optionsUrl.isNullOrBlank()) {
            onOpenExtensionTab?.invoke(optionsUrl)
            return true
        }
        val baseUrl = ext.metaData.baseUrl
        if (!baseUrl.isNullOrBlank()) {
            onOpenExtensionTab?.invoke("${baseUrl.trimEnd('/')}/dashboard.html")
            return true
        }
        return false
    }

    fun attachToSession(session: GeckoSession) {
        val ext = uBlockExtension ?: return
        if (!session.isOpen) return
        session.webExtensionController.setActionDelegate(ext, createActionDelegate())
        session.webExtensionController.setTabDelegate(ext, createSessionTabDelegate())
    }

    private fun openUBlockPopupFallback(ext: WebExtension): Boolean {
        val baseUrl = ext.metaData.baseUrl
        if (!baseUrl.isNullOrBlank()) {
            val popupUrl = "${baseUrl.trimEnd('/')}/popup-fenix.html"
            val runtime = runtimeProvider.getOrCreateRuntime()
            val popupSession = GeckoSession()
            popupSession.open(runtime)
            popupSession.webExtensionController.setTabDelegate(ext, createSessionTabDelegate())
            onOpenExtensionPopup?.invoke(popupSession)
            popupSession.loadUri(popupUrl)
            return true
        }
        return openUBlockDashboard()
    }

    private fun cancelPendingPopupFallback() {
        pendingPopupFallbackRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingPopupFallbackRunnable = null
    }

    private fun resolveActionForSession(session: GeckoSession?): WebExtension.Action? {
        val base = defaultBrowserAction
        val perTab = if (session != null) {
            synchronized(sessionBrowserActions) { sessionBrowserActions[session] }
        } else {
            null
        }
        return when {
            base != null && perTab != null -> perTab.withDefault(base)
            perTab != null -> perTab
            else -> base
        }
    }

    private fun publishStatusForActiveSession() {
        val ext = uBlockExtension ?: return
        val resolved = resolveActionForSession(currentActiveSession)
        val current = _status.value
        val version = (current as? UBlockStatus.Installed)?.version ?: ext.metaData.version
        _status.value = UBlockStatus.Installed(
            version = version,
            badgeText = resolved?.badgeText.orEmpty(),
            enabled = resolved?.enabled ?: ext.metaData.enabled
        )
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

                if (isVerifiedUblock) {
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

    private fun configureUBlockExtension(runtime: GeckoRuntime, extension: WebExtension) {
        uBlockExtension = extension
        bindExtensionDelegatesAndSessions(runtime, extension)

        val controller = runtime.webExtensionController
        controller.setAllowedInPrivateBrowsing(extension, true).accept(
            { updatedExt ->
                val target = updatedExt ?: extension
                uBlockExtension = target
                controller.enable(target, WebExtensionController.EnableSource.USER).accept(
                    { enabledExt ->
                        val finalExt = enabledExt ?: target
                        uBlockExtension = finalExt
                        bindExtensionDelegatesAndSessions(runtime, finalExt)
                        publishStatusForActiveSession()
                    },
                    {
                        bindExtensionDelegatesAndSessions(runtime, target)
                        publishStatusForActiveSession()
                    }
                )
            },
            {
                bindExtensionDelegatesAndSessions(runtime, extension)
                publishStatusForActiveSession()
            }
        )
    }

    private fun bindExtensionDelegatesAndSessions(runtime: GeckoRuntime, extension: WebExtension) {
        extension.setActionDelegate(createActionDelegate())
        extension.tabDelegate = createExtensionTabDelegate()

        // Retroactively attach delegates to all sessions opened before uBlock finished initializing
        val liveSessions = liveSessionsProvider?.invoke().orEmpty()
        for (session in liveSessions) {
            if (session.isOpen) {
                session.webExtensionController.setActionDelegate(extension, createActionDelegate())
                session.webExtensionController.setTabDelegate(extension, createSessionTabDelegate())
            }
        }

        // Re-assert active tab so uBlock immediately recognizes the foreground tab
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
            if (extension.id != UBLOCK_ID) return
            if (session == null) {
                defaultBrowserAction = action
            } else {
                synchronized(sessionBrowserActions) {
                    sessionBrowserActions[session] = action
                }
            }
            publishStatusForActiveSession()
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
        cancelPendingPopupFallback()
        val runtime = runtimeProvider.getOrCreateRuntime()
        val popupSession = GeckoSession()
        popupSession.open(runtime)
        popupSession.webExtensionController.setTabDelegate(extension, createSessionTabDelegate())
        onOpenExtensionPopup?.invoke(popupSession)
        return GeckoResult.fromValue(popupSession)
    }

    private fun createExtensionTabDelegate(): WebExtension.TabDelegate = object : WebExtension.TabDelegate {
        override fun onNewTab(
            source: WebExtension,
            createDetails: WebExtension.CreateTabDetails
        ): GeckoResult<GeckoSession>? {
            val opener = onOpenExtensionTab ?: return null
            val session = opener.invoke(createDetails.url)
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
        }
}
