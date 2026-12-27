package com.example.core

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.mozilla.geckoview.AllowOrDeny
import org.mozilla.geckoview.GeckoResult
import org.mozilla.geckoview.GeckoRuntime
import org.mozilla.geckoview.GeckoSession
import org.mozilla.geckoview.WebExtension
import org.mozilla.geckoview.WebExtensionController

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
 * - Auto-enables Private Browsing support and USER enable state
 * - Connects ActionDelegate (popup dialog) and TabDelegate (opening uBlock Dashboard in a new tab)
 */
class ExtensionManager(
    private val runtimeProvider: GeckoRuntimeProvider
) {
    companion object {
        const val UBLOCK_ID = "uBlock0@raymondhill.net"
        const val UBLOCK_AMO_URL =
            "https://addons.mozilla.org/firefox/downloads/latest/ublock-origin/latest.xpi"
    }

    private val _status = MutableStateFlow<UBlockStatus>(UBlockStatus.Checking)
    val status: StateFlow<UBlockStatus> = _status.asStateFlow()

    @Volatile
    private var uBlockExtension: WebExtension? = null

    @Volatile
    private var activeBrowserAction: WebExtension.Action? = null

    @Volatile
    private var pendingUserUblockInstall: Boolean = false

    private var promptDelegateInstalled = false

    var onRequestInstallConfirmation: ((ExtensionInstallPromptRequest) -> Unit)? = null
    var onOpenExtensionPopup: ((GeckoSession) -> Unit)? = null
    var onOpenExtensionTab: ((String?) -> GeckoSession)? = null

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
                    activeBrowserAction = null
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
     * Opens the uBlock Origin popup UI via its Browser Action, or starts install if not yet installed.
     */
    fun triggerShieldAction() {
        val ext = uBlockExtension
        if (ext == null) {
            installUBlockOrigin()
            return
        }
        val action = activeBrowserAction
        if (action != null) {
            action.click()
        } else {
            // Fallback: open uBlock Dashboard directly if browser action is still initializing
            val optionsUrl = ext.metaData.optionsPageUrl
            if (!optionsUrl.isNullOrBlank()) {
                onOpenExtensionTab?.invoke(optionsUrl)
            }
        }
    }

    fun openUBlockDashboard(): Boolean {
        val ext = uBlockExtension ?: return false
        val optionsUrl = ext.metaData.optionsPageUrl
        if (!optionsUrl.isNullOrBlank()) {
            onOpenExtensionTab?.invoke(optionsUrl)
            return true
        }
        activeBrowserAction?.click()
        return activeBrowserAction != null
    }

    fun attachToSession(session: GeckoSession) {
        val ext = uBlockExtension ?: return
        session.webExtensionController.setActionDelegate(ext, createActionDelegate())
        session.webExtensionController.setTabDelegate(ext, createSessionTabDelegate())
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
        extension.setActionDelegate(createActionDelegate())
        extension.tabDelegate = createExtensionTabDelegate()

        val controller = runtime.webExtensionController
        controller.setAllowedInPrivateBrowsing(extension, true).accept(
            { updatedExt ->
                val target = updatedExt ?: extension
                uBlockExtension = target
                controller.enable(target, WebExtensionController.EnableSource.USER).accept(
                    { enabledExt ->
                        val finalExt = enabledExt ?: target
                        uBlockExtension = finalExt
                        finalExt.setActionDelegate(createActionDelegate())
                        finalExt.tabDelegate = createExtensionTabDelegate()
                        _status.value = UBlockStatus.Installed(
                            version = finalExt.metaData.version,
                            badgeText = activeBrowserAction?.badgeText.orEmpty(),
                            enabled = finalExt.metaData.enabled
                        )
                    },
                    {
                        _status.value = UBlockStatus.Installed(
                            version = target.metaData.version,
                            enabled = true
                        )
                    }
                )
            },
            {
                _status.value = UBlockStatus.Installed(
                    version = extension.metaData.version,
                    enabled = extension.metaData.enabled
                )
            }
        )
    }

    private fun createActionDelegate(): WebExtension.ActionDelegate = object : WebExtension.ActionDelegate {
        override fun onBrowserAction(
            extension: WebExtension,
            session: GeckoSession?,
            action: WebExtension.Action
        ) {
            if (extension.id != UBLOCK_ID) return
            activeBrowserAction = action
            val current = _status.value
            val version = (current as? UBlockStatus.Installed)?.version ?: extension.metaData.version
            _status.value = UBlockStatus.Installed(
                version = version,
                badgeText = action.badgeText.orEmpty(),
                enabled = action.enabled ?: true
            )
        }

        override fun onTogglePopup(
            extension: WebExtension,
            action: WebExtension.Action
        ): GeckoResult<GeckoSession> = openPopupSession()

        override fun onOpenPopup(
            extension: WebExtension,
            action: WebExtension.Action
        ): GeckoResult<GeckoSession> = openPopupSession()
    }

    private fun openPopupSession(): GeckoResult<GeckoSession> {
        val runtime = runtimeProvider.getOrCreateRuntime()
        val popupSession = GeckoSession()
        popupSession.open(runtime)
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
