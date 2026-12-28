package com.example.video

import android.util.Log
import com.example.core.GeckoRuntimeProvider
import org.json.JSONObject
import org.mozilla.geckoview.GeckoResult
import org.mozilla.geckoview.GeckoSession
import org.mozilla.geckoview.WebExtension

/**
 * Lightweight controller for the built-in Video Assistant WebExtension bridge.
 * Keeps video_bridge.js bidirectional messaging intact without any custom userscript runtime overhead.
 */
class VideoAssistantController(
    private val runtimeProvider: GeckoRuntimeProvider,
    val bridge: VideoAssistantBridge
) {
    companion object {
        private const val TAG = "NdbVideoAssistant"
        const val BUILTIN_EXTENSION_ID = "userscripts@ndb.browser"
        const val BUILTIN_EXTENSION_URI = "resource://android/assets/extensions/ndb-userscript-engine/"
        const val NATIVE_APP_NAME = "ndbVideoAssistant"
    }

    @Volatile
    private var builtInExtension: WebExtension? = null

    @Volatile
    private var activePort: WebExtension.Port? = null

    var liveSessionsProvider: (() -> List<GeckoSession>)? = null

    init {
        bridge.commandSender = { msg ->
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
            if (payload.optString("action") == "videoState") {
                bridge.onVideoStateMessage(payload)
                return GeckoResult.fromValue(JSONObject().put("ok", true))
            }
            return GeckoResult.fromValue(JSONObject().put("ok", false))
        }

        override fun onConnect(port: WebExtension.Port) {
            activePort = port
            port.setDelegate(object : WebExtension.PortDelegate {
                override fun onPortMessage(message: Any, port: WebExtension.Port) {
                    val obj = message as? JSONObject ?: return
                    when (obj.optString("action")) {
                        "ping" -> runCatching { port.postMessage(JSONObject().put("action", "pong")) }
                        "videoState" -> bridge.onVideoStateMessage(obj)
                    }
                }

                override fun onDisconnect(port: WebExtension.Port) {
                    if (activePort === port) {
                        activePort = null
                    }
                }
            })
        }
    }

    fun initializeAsync() {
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
                    Log.e(TAG, "Failed to install built-in Video Assistant bridge", error)
                }
            )
    }

    fun attachToSession(session: GeckoSession) {
        val ext = builtInExtension ?: return
        if (!session.isOpen) return
        session.webExtensionController.setMessageDelegate(ext, messageDelegate, NATIVE_APP_NAME)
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

    private fun postToExtensionPort(message: JSONObject) {
        val port = activePort ?: return
        runCatching { port.postMessage(message) }
    }
}
