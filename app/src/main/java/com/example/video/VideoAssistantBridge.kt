package com.example.video

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject

enum class VideoAspectMode(val key: String, val labelVi: String) {
    FIT("fit", "Vừa khung (Fit)"),
    FILL("fill", "Tràn viền (Fill)"),
    STRETCH("stretch", "Kéo giãn (Stretch)");

    fun next(): VideoAspectMode = when (this) {
        FIT -> FILL
        FILL -> STRETCH
        STRETCH -> FIT
    }

    companion object {
        fun fromKey(key: String?): VideoAspectMode =
            entries.firstOrNull { it.key == key } ?: FIT
    }
}

data class VideoPlaybackState(
    val hasActiveVideo: Boolean = false,
    val videoId: String = "",
    val isPlaying: Boolean = false,
    val isBuffering: Boolean = false,
    val currentTimeSec: Double = 0.0,
    val durationSec: Double = 0.0,
    val playbackRate: Float = 1.0f,
    val isMuted: Boolean = false,
    val videoWidth: Int = 16,
    val videoHeight: Int = 9,
    val aspectMode: VideoAspectMode = VideoAspectMode.FIT,
    val title: String = "",
    val pageUrl: String = "",
    val frameId: Int = 0,
    val isPageFullscreen: Boolean = false,
    val isCssFullscreenFallback: Boolean = false,
    val lastUpdatedMs: Long = 0L
) {
    val isVerticalVideo: Boolean
        get() = videoHeight > videoWidth && videoWidth > 0 && videoHeight > 0

    val hasValidDuration: Boolean
        get() = durationSec.isFinite() && durationSec > 0.0
}

/**
 * Coordinates real-time bidirectional state & commands between our Native Android Video Player HUD
 * and video_bridge.js running inside GeckoView (including cross-origin iframes).
 */
class VideoAssistantBridge {

    private val _state = MutableStateFlow(VideoPlaybackState())
    val state: StateFlow<VideoPlaybackState> = _state.asStateFlow()

    var commandSender: ((JSONObject) -> Unit)? = null
    var onCssFallbackFullscreenChanged: ((Boolean) -> Unit)? = null

    fun onVideoStateMessage(payload: JSONObject) {
        val active = payload.optBoolean("hasActiveVideo", false)
        if (!active) {
            val prev = _state.value
            // Only clear if the message came from the same frame/video or page navigated
            val msgFrameId = payload.optInt("frameId", prev.frameId)
            val msgVideoId = payload.optString("videoId")
            if (prev.hasActiveVideo && (msgVideoId.isEmpty() || msgVideoId == prev.videoId || msgFrameId == prev.frameId)) {
                val wasCssFs = prev.isCssFullscreenFallback
                _state.value = VideoPlaybackState()
                if (wasCssFs) {
                    onCssFallbackFullscreenChanged?.invoke(false)
                }
            }
            return
        }

        val prev = _state.value
        val nextCssFs = payload.optBoolean("isCssFullscreenFallback", false)
        val next = VideoPlaybackState(
            hasActiveVideo = true,
            videoId = payload.optString("videoId", prev.videoId),
            isPlaying = payload.optBoolean("isPlaying", false),
            isBuffering = payload.optBoolean("isBuffering", false),
            currentTimeSec = payload.optDouble("currentTime", 0.0).takeIf { it.isFinite() && it >= 0.0 } ?: 0.0,
            durationSec = payload.optDouble("duration", 0.0).takeIf { it.isFinite() && it >= 0.0 } ?: 0.0,
            playbackRate = payload.optDouble("playbackRate", 1.0).toFloat().coerceIn(0.25f, 4.0f),
            isMuted = payload.optBoolean("muted", false),
            videoWidth = payload.optInt("videoWidth", 16).coerceAtLeast(1),
            videoHeight = payload.optInt("videoHeight", 9).coerceAtLeast(1),
            aspectMode = VideoAspectMode.fromKey(payload.optString("aspectMode", prev.aspectMode.key)),
            title = payload.optString("title").ifBlank { prev.title },
            pageUrl = payload.optString("pageUrl").ifBlank { prev.pageUrl },
            frameId = payload.optInt("frameId", prev.frameId),
            isPageFullscreen = payload.optBoolean("isPageFullscreen", false),
            isCssFullscreenFallback = nextCssFs,
            lastUpdatedMs = System.currentTimeMillis()
        )
        _state.value = next

        if (prev.isCssFullscreenFallback != nextCssFs) {
            onCssFallbackFullscreenChanged?.invoke(nextCssFs)
        }
    }

    fun clearActiveVideo() {
        val wasCssFs = _state.value.isCssFullscreenFallback
        _state.value = VideoPlaybackState()
        if (wasCssFs) {
            onCssFallbackFullscreenChanged?.invoke(false)
        }
    }

    fun sendPlay() = dispatchVideoCommand("play")

    fun sendPause() = dispatchVideoCommand("pause")

    fun sendTogglePlay() = dispatchVideoCommand("togglePlay")

    fun sendSeekTo(seconds: Double) {
        val clamped = seconds.coerceAtLeast(0.0)
        _state.value = _state.value.copy(currentTimeSec = clamped)
        dispatchVideoCommand("seekTo", JSONObject().put("time", clamped))
    }

    fun sendSeekBy(deltaSeconds: Double) {
        val cur = _state.value
        val target = if (cur.hasValidDuration) {
            (cur.currentTimeSec + deltaSeconds).coerceIn(0.0, cur.durationSec)
        } else {
            (cur.currentTimeSec + deltaSeconds).coerceAtLeast(0.0)
        }
        _state.value = cur.copy(currentTimeSec = target)
        dispatchVideoCommand("seekBy", JSONObject().put("delta", deltaSeconds))
    }

    fun sendSetPlaybackRate(rate: Float) {
        val safeRate = rate.coerceIn(0.25f, 4.0f)
        _state.value = _state.value.copy(playbackRate = safeRate)
        dispatchVideoCommand("setPlaybackRate", JSONObject().put("rate", safeRate.toDouble()))
    }

    fun sendToggleMute() {
        val nextMuted = !_state.value.isMuted
        _state.value = _state.value.copy(isMuted = nextMuted)
        dispatchVideoCommand("setMuted", JSONObject().put("muted", nextMuted))
    }

    fun sendSetAspectMode(mode: VideoAspectMode) {
        _state.value = _state.value.copy(aspectMode = mode)
        dispatchVideoCommand("setAspectMode", JSONObject().put("mode", mode.key))
    }

    fun sendSetNativeControlsSuppressed(suppressed: Boolean) {
        dispatchVideoCommand("setNativeControlsSuppressed", JSONObject().put("suppressed", suppressed))
    }

    fun sendEnterFullscreen() {
        dispatchVideoCommand("enterFullscreen")
    }

    fun sendExitFullscreen() {
        dispatchVideoCommand("exitFullscreen")
    }

    private fun dispatchVideoCommand(cmd: String, extras: JSONObject? = null) {
        val cur = _state.value
        val msg = JSONObject()
            .put("action", "videoCommand")
            .put("command", cmd)
            .put("videoId", cur.videoId)
            .put("pageUrl", cur.pageUrl)
            .put("frameId", cur.frameId)
        if (extras != null) {
            val keys = extras.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                msg.put(k, extras.get(k))
            }
        }
        commandSender?.invoke(msg)
    }
}
