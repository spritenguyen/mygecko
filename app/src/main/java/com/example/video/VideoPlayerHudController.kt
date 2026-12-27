package com.example.video

import android.app.Activity
import android.content.Context
import android.content.pm.ActivityInfo
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.View
import android.view.WindowManager
import android.widget.SeekBar
import com.example.R
import com.example.databinding.ViewVideoPlayerHudBinding
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Controls the 100% self-authored Samsung Internet style Native Video Player HUD:
 * - Brightness & Volume drag gestures (zero sensitive permissions)
 * - Double-tap stacking -10s / +10s seek & horizontal scrub with live preview
 * - Long-press temporary 2.0x boost (auto-restores previous speed on release)
 * - Speed selector (0.5x - 3.0x), Aspect Ratio Fit/Fill/Stretch, Screen Lock, Rotation toggle
 * - 1-tap toggle to temporary Web Controls (for site-native quality/caption menus) & PiP trigger
 */
class VideoPlayerHudController(
    private val activity: Activity,
    private val binding: ViewVideoPlayerHudBinding,
    private val bridge: VideoAssistantBridge,
    private val onRequestExitFullscreen: () -> Unit,
    private val onRequestPip: () -> Unit
) {
    private val audioManager = activity.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val handler = Handler(Looper.getMainLooper())

    private var currentState = VideoPlaybackState()
    private var isOverlayActive = false
    private var isHudVisible = true
    private var isLocked = false
    private var isWebControlsMode = false
    private var isUserDraggingSeekBar = false

    private var dragStartBrightness = 0.5f
    private var dragStartVolume = 0
    private var maxMusicVolume = 15
    private var scrubStartTimeSec = 0.0
    private var rateBeforeBoost = 1.0f
    private var isBoostActive = false

    private var stackedSeekDeltaSec = 0
    private val clearStackedSeekRunnable = Runnable { stackedSeekDeltaSec = 0 }

    private val autoHideControlsRunnable = Runnable {
        if (isOverlayActive && currentState.isPlaying && !isUserDraggingSeekBar && !isLocked && !isWebControlsMode) {
            setHudVisible(false, animate = true)
        }
    }

    private val hideGesturePillRunnable = Runnable {
        binding.videoGestureHudPill.animate()
            .alpha(0f)
            .setDuration(180L)
            .withEndAction {
                binding.videoGestureHudPill.visibility = View.GONE
                binding.videoGestureHudPill.alpha = 1f
            }
            .start()
    }

    private val hideUnlockButtonRunnable = Runnable {
        binding.btnUnlockScreen.visibility = View.GONE
    }

    init {
        setupControls()
        setupGestures()
    }

    val isActive: Boolean
        get() = isOverlayActive

    val isScreenLocked: Boolean
        get() = isOverlayActive && isLocked

    fun show(state: VideoPlaybackState) {
        currentState = state
        isOverlayActive = true
        isLocked = false
        isWebControlsMode = false
        isBoostActive = false
        binding.videoGestureOverlay.isLocked = false
        binding.videoHudRoot.visibility = View.VISIBLE
        binding.videoGestureOverlay.visibility = View.VISIBLE
        binding.btnUnlockScreen.visibility = View.GONE
        binding.btnReturnNativeHud.visibility = View.GONE
        binding.tvVideoBoostBadge.visibility = View.GONE

        bridge.sendSetNativeControlsSuppressed(true)
        renderState(state)
        setHudVisible(true, animate = true)
    }

    fun hide(restoreWebControls: Boolean = true) {
        if (!isOverlayActive && binding.videoHudRoot.visibility == View.GONE) return
        isOverlayActive = false
        isLocked = false
        isWebControlsMode = false
        if (isBoostActive) {
            isBoostActive = false
            bridge.sendSetPlaybackRate(rateBeforeBoost)
        }
        cancelTimers()
        restoreWindowBrightness()
        if (restoreWebControls) {
            bridge.sendSetNativeControlsSuppressed(false)
        }
        binding.videoHudRoot.visibility = View.GONE
        binding.videoGestureHudPill.visibility = View.GONE
        binding.tvVideoBoostBadge.visibility = View.GONE
        binding.btnUnlockScreen.visibility = View.GONE
        binding.btnReturnNativeHud.visibility = View.GONE
    }

    fun setPipMode(inPip: Boolean) {
        if (inPip) {
            cancelTimers()
            binding.videoHudRoot.visibility = View.GONE
        } else if (isOverlayActive) {
            binding.videoHudRoot.visibility = View.VISIBLE
            if (!isWebControlsMode) {
                setHudVisible(true, animate = false)
            }
        }
    }

    fun onVideoStateUpdated(state: VideoPlaybackState) {
        currentState = state
        if (!isOverlayActive) return
        renderState(state)
    }

    private fun renderState(state: VideoPlaybackState) {
        binding.tvVideoTitle.text = state.title.ifBlank { activity.getString(R.string.app_name) }
        binding.btnVideoPlayPause.setImageResource(
            if (state.isPlaying) R.drawable.ic_pause else R.drawable.ic_play
        )
        binding.btnVideoMute.setImageResource(
            if (state.isMuted) R.drawable.ic_volume_off else R.drawable.ic_volume_up
        )
        binding.videoBufferingSpinner.visibility =
            if (state.isBuffering && !isWebControlsMode) View.VISIBLE else View.GONE

        val rateLabel = if (state.playbackRate == state.playbackRate.toInt().toFloat()) {
            "${state.playbackRate.toInt()}.0x"
        } else {
            "${state.playbackRate}x"
        }
        binding.btnVideoSpeed.text = rateLabel
        binding.btnVideoAspect.text = state.aspectMode.labelVi.substringBefore(" (")

        if (!isUserDraggingSeekBar) {
            binding.tvVideoCurrentTime.text = formatTime(state.currentTimeSec)
            if (state.hasValidDuration) {
                binding.tvVideoDuration.text = formatTime(state.durationSec)
                binding.seekBarVideo.isEnabled = true
                val progress = ((state.currentTimeSec / state.durationSec) * 1000.0)
                    .roundToInt()
                    .coerceIn(0, 1000)
                binding.seekBarVideo.progress = progress
            } else {
                binding.tvVideoDuration.text = "LIVE"
                binding.seekBarVideo.isEnabled = false
                binding.seekBarVideo.progress = 1000
            }
        }
    }

    private fun setupControls() {
        binding.btnVideoExitFullscreen.setOnClickListener {
            onRequestExitFullscreen()
        }

        binding.btnVideoPlayPause.setOnClickListener {
            bridge.sendTogglePlay()
            scheduleAutoHide()
        }

        binding.btnVideoRewind.setOnClickListener {
            bridge.sendSeekBy(-10.0)
            showBriefFeedbackPill(R.drawable.ic_replay_10, "-10s", showMeter = false)
            scheduleAutoHide()
        }

        binding.btnVideoForward.setOnClickListener {
            bridge.sendSeekBy(10.0)
            showBriefFeedbackPill(R.drawable.ic_forward_10, "+10s", showMeter = false)
            scheduleAutoHide()
        }

        binding.btnVideoPip.setOnClickListener {
            onRequestPip()
        }

        binding.btnVideoRotate.setOnClickListener {
            val isCurrentlyLandscape =
                activity.resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE
            activity.requestedOrientation = if (isCurrentlyLandscape) {
                ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
            } else {
                ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            }
            scheduleAutoHide()
        }

        binding.btnVideoWebControls.setOnClickListener {
            switchToWebControlsMode(true)
        }

        binding.btnReturnNativeHud.setOnClickListener {
            switchToWebControlsMode(false)
        }

        binding.btnVideoLock.setOnClickListener {
            setScreenLocked(true)
        }

        binding.btnUnlockScreen.setOnClickListener {
            setScreenLocked(false)
        }

        binding.btnVideoSpeed.setOnClickListener {
            showSpeedPickerDialog()
        }

        binding.btnVideoAspect.setOnClickListener {
            val nextMode = currentState.aspectMode.next()
            bridge.sendSetAspectMode(nextMode)
            showBriefFeedbackPill(R.drawable.ic_aspect_ratio, nextMode.labelVi, showMeter = false)
            scheduleAutoHide()
        }

        binding.btnVideoMute.setOnClickListener {
            bridge.sendToggleMute()
            scheduleAutoHide()
        }

        binding.seekBarVideo.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onStartTrackingTouch(seekBar: SeekBar?) {
                isUserDraggingSeekBar = true
                handler.removeCallbacks(autoHideControlsRunnable)
            }

            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser && currentState.hasValidDuration) {
                    val previewSec = (progress / 1000.0) * currentState.durationSec
                    binding.tvVideoCurrentTime.text = formatTime(previewSec)
                }
            }

            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                isUserDraggingSeekBar = false
                if (seekBar != null && currentState.hasValidDuration) {
                    val targetSec = (seekBar.progress / 1000.0) * currentState.durationSec
                    bridge.sendSeekTo(targetSec)
                }
                scheduleAutoHide()
            }
        })
    }

    private fun setupGestures() {
        binding.videoGestureOverlay.listener = object : VideoGestureOverlayView.Listener {
            override fun onSingleTap() {
                setHudVisible(!isHudVisible, animate = true)
            }

            override fun onLockedTap() {
                binding.btnUnlockScreen.visibility = View.VISIBLE
                handler.removeCallbacks(hideUnlockButtonRunnable)
                handler.postDelayed(hideUnlockButtonRunnable, 3000L)
            }

            override fun onDoubleTapLeft() {
                applyStackedDoubleTapSeek(-10)
            }

            override fun onDoubleTapCenter() {
                bridge.sendTogglePlay()
                val icon = if (currentState.isPlaying) R.drawable.ic_pause else R.drawable.ic_play
                val label = if (currentState.isPlaying) "Tạm dừng" else "Đang phát"
                showBriefFeedbackPill(icon, label, showMeter = false)
            }

            override fun onDoubleTapRight() {
                applyStackedDoubleTapSeek(10)
            }

            override fun onBrightnessDragStart() {
                dragStartBrightness = readCurrentBrightness()
            }

            override fun onBrightnessDrag(deltaFraction: Float) {
                val next = (dragStartBrightness + deltaFraction).coerceIn(0.02f, 1.0f)
                val attrs = activity.window.attributes
                attrs.screenBrightness = next
                activity.window.attributes = attrs
                val pct = (next * 100f).roundToInt().coerceIn(0, 100)
                showLiveGesturePill(R.drawable.ic_brightness, "$pct%", meterProgress = pct)
            }

            override fun onVolumeDragStart() {
                maxMusicVolume = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
                dragStartVolume = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
            }

            override fun onVolumeDrag(deltaFraction: Float) {
                val nextVol = (dragStartVolume + deltaFraction * maxMusicVolume)
                    .roundToInt()
                    .coerceIn(0, maxMusicVolume)
                audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, nextVol, 0)
                val pct = ((nextVol.toFloat() / maxMusicVolume) * 100f).roundToInt().coerceIn(0, 100)
                val icon = if (nextVol == 0) R.drawable.ic_volume_off else R.drawable.ic_volume_up
                showLiveGesturePill(icon, "$pct%", meterProgress = pct)
            }

            override fun onHorizontalScrubStart() {
                scrubStartTimeSec = currentState.currentTimeSec
                handler.removeCallbacks(autoHideControlsRunnable)
            }

            override fun onHorizontalScrub(deltaSeconds: Double) {
                val target = computeClampedSeekTarget(scrubStartTimeSec + deltaSeconds)
                val deltaInt = (target - scrubStartTimeSec).roundToInt()
                val sign = if (deltaInt >= 0) "+" else ""
                val text = if (currentState.hasValidDuration) {
                    "${formatTime(target)} / ${formatTime(currentState.durationSec)} ($sign${deltaInt}s)"
                } else {
                    "${formatTime(target)} ($sign${deltaInt}s)"
                }
                val icon = if (deltaInt >= 0) R.drawable.ic_forward_10 else R.drawable.ic_replay_10
                showLiveGesturePill(icon, text, meterProgress = null)
            }

            override fun onHorizontalScrubEnd(commitDeltaSeconds: Double) {
                val target = computeClampedSeekTarget(scrubStartTimeSec + commitDeltaSeconds)
                if (abs(target - scrubStartTimeSec) >= 0.5) {
                    bridge.sendSeekTo(target)
                }
                scheduleHideGesturePill()
                scheduleAutoHide()
            }

            override fun onLongPressBoostStart() {
                if (!currentState.isPlaying) return
                rateBeforeBoost = currentState.playbackRate
                isBoostActive = true
                bridge.sendSetPlaybackRate(2.0f)
                binding.tvVideoBoostBadge.visibility = View.VISIBLE
            }

            override fun onLongPressBoostEnd() {
                if (isBoostActive) {
                    isBoostActive = false
                    bridge.sendSetPlaybackRate(rateBeforeBoost)
                }
                binding.tvVideoBoostBadge.visibility = View.GONE
            }

            override fun onGestureDragFinished() {
                scheduleHideGesturePill()
            }
        }
    }

    private fun applyStackedDoubleTapSeek(stepSec: Int) {
        handler.removeCallbacks(clearStackedSeekRunnable)
        stackedSeekDeltaSec = if ((stackedSeekDeltaSec > 0 && stepSec < 0) || (stackedSeekDeltaSec < 0 && stepSec > 0)) {
            stepSec
        } else {
            stackedSeekDeltaSec + stepSec
        }
        bridge.sendSeekBy(stepSec.toDouble())
        val icon = if (stepSec < 0) R.drawable.ic_replay_10 else R.drawable.ic_forward_10
        val label = if (stackedSeekDeltaSec > 0) "+${stackedSeekDeltaSec}s" else "${stackedSeekDeltaSec}s"
        showBriefFeedbackPill(icon, label, showMeter = false)
        handler.postDelayed(clearStackedSeekRunnable, 750L)
    }

    private fun switchToWebControlsMode(useWebControls: Boolean) {
        isWebControlsMode = useWebControls
        if (useWebControls) {
            cancelTimers()
            bridge.sendSetNativeControlsSuppressed(false)
            binding.videoGestureOverlay.visibility = View.GONE
            binding.videoControlsGroup.visibility = View.GONE
            binding.videoBufferingSpinner.visibility = View.GONE
            binding.btnReturnNativeHud.visibility = View.VISIBLE
        } else {
            bridge.sendSetNativeControlsSuppressed(true)
            binding.btnReturnNativeHud.visibility = View.GONE
            binding.videoGestureOverlay.visibility = View.VISIBLE
            setHudVisible(true, animate = true)
        }
    }

    private fun setScreenLocked(locked: Boolean) {
        isLocked = locked
        binding.videoGestureOverlay.isLocked = locked
        if (locked) {
            handler.removeCallbacks(autoHideControlsRunnable)
            setHudVisible(false, animate = true)
            binding.btnUnlockScreen.visibility = View.VISIBLE
            handler.removeCallbacks(hideUnlockButtonRunnable)
            handler.postDelayed(hideUnlockButtonRunnable, 2500L)
            showBriefFeedbackPill(R.drawable.ic_lock, activity.getString(R.string.video_screen_locked), showMeter = false)
        } else {
            handler.removeCallbacks(hideUnlockButtonRunnable)
            binding.btnUnlockScreen.visibility = View.GONE
            setHudVisible(true, animate = true)
        }
    }

    private fun showSpeedPickerDialog() {
        handler.removeCallbacks(autoHideControlsRunnable)
        val rates = floatArrayOf(0.5f, 0.75f, 1.0f, 1.25f, 1.5f, 1.75f, 2.0f, 3.0f)
        val labels = rates.map { r ->
            if (r == 1.0f) "1.0x (Chuẩn)" else "${r}x"
        }.toTypedArray()
        val selectedIndex = rates.indexOfFirst { abs(it - currentState.playbackRate) < 0.05f }
            .coerceAtLeast(2)

        MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.video_speed_title)
            .setSingleChoiceItems(labels, selectedIndex) { dialog, which ->
                bridge.sendSetPlaybackRate(rates[which])
                showBriefFeedbackPill(R.drawable.ic_speed, "${rates[which]}x", showMeter = false)
                dialog.dismiss()
                scheduleAutoHide()
            }
            .setOnCancelListener { scheduleAutoHide() }
            .show()
    }

    private fun setHudVisible(visible: Boolean, animate: Boolean) {
        isHudVisible = visible
        handler.removeCallbacks(autoHideControlsRunnable)
        if (visible) {
            binding.videoControlsGroup.visibility = View.VISIBLE
            if (animate) {
                binding.videoControlsGroup.animate().alpha(1f).setDuration(160L).start()
            } else {
                binding.videoControlsGroup.alpha = 1f
            }
            scheduleAutoHide()
        } else {
            if (animate) {
                binding.videoControlsGroup.animate()
                    .alpha(0f)
                    .setDuration(180L)
                    .withEndAction {
                        if (!isHudVisible) binding.videoControlsGroup.visibility = View.GONE
                    }
                    .start()
            } else {
                binding.videoControlsGroup.alpha = 0f
                binding.videoControlsGroup.visibility = View.GONE
            }
        }
    }

    private fun scheduleAutoHide() {
        handler.removeCallbacks(autoHideControlsRunnable)
        if (isOverlayActive && currentState.isPlaying && !isUserDraggingSeekBar && !isLocked && !isWebControlsMode) {
            handler.postDelayed(autoHideControlsRunnable, AUTO_HIDE_DELAY_MS)
        }
    }

    private fun showLiveGesturePill(iconRes: Int, label: String, meterProgress: Int?) {
        handler.removeCallbacks(hideGesturePillRunnable)
        binding.videoGestureHudPill.animate().cancel()
        binding.videoGestureHudPill.alpha = 1f
        binding.videoGestureHudPill.visibility = View.VISIBLE
        binding.ivGestureIcon.setImageResource(iconRes)
        binding.tvGestureValue.text = label
        if (meterProgress != null) {
            binding.pbGestureMeter.visibility = View.VISIBLE
            binding.pbGestureMeter.progress = meterProgress
        } else {
            binding.pbGestureMeter.visibility = View.GONE
        }
    }

    private fun showBriefFeedbackPill(iconRes: Int, label: String, showMeter: Boolean) {
        showLiveGesturePill(iconRes, label, meterProgress = if (showMeter) 0 else null)
        scheduleHideGesturePill()
    }

    private fun scheduleHideGesturePill() {
        handler.removeCallbacks(hideGesturePillRunnable)
        handler.postDelayed(hideGesturePillRunnable, 750L)
    }

    private fun computeClampedSeekTarget(rawTarget: Double): Double {
        return if (currentState.hasValidDuration) {
            rawTarget.coerceIn(0.0, currentState.durationSec)
        } else {
            rawTarget.coerceAtLeast(0.0)
        }
    }

    private fun readCurrentBrightness(): Float {
        val current = activity.window.attributes.screenBrightness
        if (current in 0f..1f) return current
        val systemVal = runCatching {
            Settings.System.getInt(activity.contentResolver, Settings.System.SCREEN_BRIGHTNESS)
        }.getOrDefault(128)
        return (systemVal / 255f).coerceIn(0.05f, 1.0f)
    }

    private fun restoreWindowBrightness() {
        val attrs = activity.window.attributes
        if (attrs.screenBrightness != WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE) {
            attrs.screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
            activity.window.attributes = attrs
        }
    }

    private fun cancelTimers() {
        handler.removeCallbacks(autoHideControlsRunnable)
        handler.removeCallbacks(hideGesturePillRunnable)
        handler.removeCallbacks(hideUnlockButtonRunnable)
        handler.removeCallbacks(clearStackedSeekRunnable)
    }

    companion object {
        private const val AUTO_HIDE_DELAY_MS = 3500L

        fun formatTime(secondsDouble: Double): String {
            val totalSec = secondsDouble.toLong().coerceAtLeast(0L)
            val hours = totalSec / 3600
            val minutes = (totalSec % 3600) / 60
            val secs = totalSec % 60
            return if (hours > 0) {
                String.format("%d:%02d:%02d", hours, minutes, secs)
            } else {
                String.format("%02d:%02d", minutes, secs)
            }
        }
    }
}
