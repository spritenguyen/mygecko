package com.example.video

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import kotlin.math.abs

/**
 * 100% self-authored 120Hz video player gesture surface (Samsung Internet / MX Player style):
 * - Single tap: toggle HUD visibility
 * - Double tap left / right third: seek -10s / +10s (stackable on rapid taps)
 * - Double tap center third: play / pause
 * - Vertical drag on left half: adjust screen brightness
 * - Vertical drag on right half: adjust media volume
 * - Horizontal drag anywhere: smooth seek scrub with live delta preview
 * - Long press (>= 350ms): temporary 2.0x playback boost, restored automatically on finger lift
 */
class VideoGestureOverlayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    interface Listener {
        fun onSingleTap()
        fun onLockedTap()
        fun onDoubleTapLeft()
        fun onDoubleTapCenter()
        fun onDoubleTapRight()
        fun onBrightnessDragStart()
        fun onBrightnessDrag(deltaFraction: Float)
        fun onVolumeDragStart()
        fun onVolumeDrag(deltaFraction: Float)
        fun onHorizontalScrubStart()
        fun onHorizontalScrub(deltaSeconds: Double)
        fun onHorizontalScrubEnd(commitDeltaSeconds: Double)
        fun onLongPressBoostStart()
        fun onLongPressBoostEnd()
        fun onGestureDragFinished()
    }

    private enum class GestureMode {
        NONE,
        BRIGHTNESS,
        VOLUME,
        SEEK,
        LONG_PRESS_BOOST
    }

    var listener: Listener? = null
    var isLocked: Boolean = false

    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
    private val mainHandler = Handler(Looper.getMainLooper())

    private var downX = 0f
    private var downY = 0f
    private var mode = GestureMode.NONE
    private var pendingSeekDeltaSec = 0.0

    private var lastTapUpTime = 0L
    private var lastTapRegion = -1
    private var pendingSingleTapRunnable: Runnable? = null

    private val longPressRunnable = Runnable {
        if (mode == GestureMode.NONE && !isLocked) {
            mode = GestureMode.LONG_PRESS_BOOST
            cancelPendingSingleTap()
            listener?.onLongPressBoostStart()
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val w = width.coerceAtLeast(1).toFloat()
        val h = height.coerceAtLeast(1).toFloat()

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.x
                downY = event.y
                mode = GestureMode.NONE
                pendingSeekDeltaSec = 0.0
                if (!isLocked) {
                    mainHandler.removeCallbacks(longPressRunnable)
                    mainHandler.postDelayed(longPressRunnable, LONG_PRESS_DELAY_MS)
                }
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                if (isLocked) return true
                val dx = event.x - downX
                val dy = event.y - downY

                if (mode == GestureMode.NONE) {
                    if (abs(dx) > touchSlop || abs(dy) > touchSlop) {
                        mainHandler.removeCallbacks(longPressRunnable)
                        cancelPendingSingleTap()
                        if (abs(dx) > abs(dy) * 1.15f) {
                            mode = GestureMode.SEEK
                            listener?.onHorizontalScrubStart()
                        } else if (downX < w * 0.5f) {
                            mode = GestureMode.BRIGHTNESS
                            listener?.onBrightnessDragStart()
                        } else {
                            mode = GestureMode.VOLUME
                            listener?.onVolumeDragStart()
                        }
                    }
                }

                when (mode) {
                    GestureMode.BRIGHTNESS -> {
                        val deltaFraction = (-dy) / (h * 0.65f)
                        listener?.onBrightnessDrag(deltaFraction)
                    }
                    GestureMode.VOLUME -> {
                        val deltaFraction = (-dy) / (h * 0.65f)
                        listener?.onVolumeDrag(deltaFraction)
                    }
                    GestureMode.SEEK -> {
                        // Full screen width scrub corresponds to ~90 seconds for fine control
                        pendingSeekDeltaSec = (dx / w) * 90.0
                        listener?.onHorizontalScrub(pendingSeekDeltaSec)
                    }
                    GestureMode.LONG_PRESS_BOOST, GestureMode.NONE -> Unit
                }
                return true
            }

            MotionEvent.ACTION_UP -> {
                mainHandler.removeCallbacks(longPressRunnable)
                when (mode) {
                    GestureMode.LONG_PRESS_BOOST -> {
                        listener?.onLongPressBoostEnd()
                    }
                    GestureMode.SEEK -> {
                        listener?.onHorizontalScrubEnd(pendingSeekDeltaSec)
                    }
                    GestureMode.BRIGHTNESS, GestureMode.VOLUME -> {
                        listener?.onGestureDragFinished()
                    }
                    GestureMode.NONE -> {
                        handleTapUp(event.x, w)
                    }
                }
                mode = GestureMode.NONE
                return true
            }

            MotionEvent.ACTION_CANCEL -> {
                mainHandler.removeCallbacks(longPressRunnable)
                cancelPendingSingleTap()
                if (mode == GestureMode.LONG_PRESS_BOOST) {
                    listener?.onLongPressBoostEnd()
                } else if (mode == GestureMode.SEEK || mode == GestureMode.BRIGHTNESS || mode == GestureMode.VOLUME) {
                    listener?.onGestureDragFinished()
                }
                mode = GestureMode.NONE
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    private fun handleTapUp(x: Float, width: Float) {
        if (isLocked) {
            listener?.onLockedTap()
            return
        }

        val region = when {
            x < width * 0.33f -> 0
            x > width * 0.67f -> 2
            else -> 1
        }
        val now = System.currentTimeMillis()
        if (now - lastTapUpTime <= DOUBLE_TAP_WINDOW_MS && region == lastTapRegion) {
            cancelPendingSingleTap()
            lastTapUpTime = now
            when (region) {
                0 -> listener?.onDoubleTapLeft()
                1 -> listener?.onDoubleTapCenter()
                else -> listener?.onDoubleTapRight()
            }
        } else {
            lastTapUpTime = now
            lastTapRegion = region
            cancelPendingSingleTap()
            val runnable = Runnable {
                listener?.onSingleTap()
            }
            pendingSingleTapRunnable = runnable
            mainHandler.postDelayed(runnable, DOUBLE_TAP_WINDOW_MS)
        }
    }

    private fun cancelPendingSingleTap() {
        pendingSingleTapRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingSingleTapRunnable = null
    }

    override fun onDetachedFromWindow() {
        mainHandler.removeCallbacks(longPressRunnable)
        cancelPendingSingleTap()
        super.onDetachedFromWindow()
    }

    companion object {
        private const val DOUBLE_TAP_WINDOW_MS = 230L
        private const val LONG_PRESS_DELAY_MS = 350L
    }
}
