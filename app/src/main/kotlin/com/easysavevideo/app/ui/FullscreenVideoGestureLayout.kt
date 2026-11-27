package com.easysavevideo.app.ui

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt

internal enum class WebVideoGestureKind { BRIGHTNESS, VOLUME, ZOOM, PLAY, PAUSE }

internal data class WebVideoGestureFeedback(
    val kind: WebVideoGestureKind,
    val percent: Int = 0,
    val zoomScale: Float = 1f,
)

internal object FullscreenControlsOverlayPolicy {
    const val AUTO_HIDE_DELAY_MS: Long = 3_500L
    const val BOTTOM_CONTROL_BAR_START_FRACTION: Float = 0.78f

    /**
     * Mirrors HTML5 fullscreen video player control visibility on single tap:
     * - Hidden -> show controls (caller starts auto-hide timer).
     * - Visible + tap in bottom player control bar -> keep visible (caller resets auto-hide timer).
     * - Visible + tap in main video region -> hide controls immediately.
     */
    fun nextVisibilityOnTap(currentlyVisible: Boolean, yFraction: Float): Boolean {
        if (!currentlyVisible) return true
        return yFraction.coerceIn(0f, 1f) >= BOTTOM_CONTROL_BAR_START_FRACTION
    }
}

/**
 * Fullscreen gesture container wrapping GeckoView (which runs on BACKEND_TEXTURE_VIEW so View
 * scale/translation transforms work cleanly without surface punch-through artifacts).
 * When [fullscreenActive] is false, all events pass through untouched to normal webpage scrolling.
 */
internal class FullscreenVideoGestureLayout(context: Context) : FrameLayout(context) {
    private enum class GestureMode { IDLE, BRIGHTNESS, VOLUME, PAN, PINCH }

    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
    private val tapSlop = maxOf(touchSlop * 1.75f, 16f * context.resources.displayMetrics.density)
    private val doubleTapSlop = ViewConfiguration.get(context).scaledDoubleTapSlop.toFloat()
    private val doubleTapTimeoutMs = ViewConfiguration.getDoubleTapTimeout().toLong().coerceIn(180L, 230L)
    private val gestureHandler = Handler(Looper.getMainLooper())
    private val audioManager = context.applicationContext.getSystemService(AudioManager::class.java)
    private val hostActivity = context.findActivity()

    private var targetView: View? = null
    private var fullscreenActive = false
    private var zoomState = VideoZoomTransformState()

    private var gestureMode = GestureMode.IDLE
    private var activePointerId = MotionEvent.INVALID_POINTER_ID
    private var downX = 0f
    private var downY = 0f
    private var lastX = 0f
    private var lastY = 0f
    private var startBrightness = 0.5f
    private var startVolume = 0.5f
    private var initialWindowBrightness: Float? = null
    private var prevPinchDist = 0f
    private var prevCentroidX = 0f
    private var prevCentroidY = 0f
    private var tapCandidate = false
    private var tapDownX = 0f
    private var tapDownY = 0f
    private var tapDownTime = 0L
    private var lastTapUpTime = 0L
    private var lastTapUpX = 0f
    private var lastTapUpY = 0f
    private var pendingSingleTap: Runnable? = null
    private val tapTimeoutMs = maxOf(ViewConfiguration.getLongPressTimeout().toLong(), 650L)

    var onFeedback: ((WebVideoGestureFeedback?) -> Unit)? = null
    var onZoomChanged: ((Float) -> Unit)? = null
    var onFullscreenTap: ((Float) -> Unit)? = null
    var onFullscreenDoubleTap: (() -> Unit)? = null

    private fun cancelPendingSingleTap() {
        pendingSingleTap?.let(gestureHandler::removeCallbacks)
        pendingSingleTap = null
    }

    fun setTargetView(child: View) {
        if (targetView === child && child.parent === this) return
        removeAllViews()
        (child.parent as? ViewGroup)?.removeView(child)
        targetView = child
        addView(
            child,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT),
        )
        applyTransform(child, VideoZoomTransformState())
        zoomState = VideoZoomTransformState()
        onZoomChanged?.invoke(1f)
    }

    fun setFullscreenActive(active: Boolean) {
        if (fullscreenActive == active) return
        fullscreenActive = active
        cancelPendingSingleTap()
        lastTapUpTime = 0L
        gestureMode = GestureMode.IDLE
        tapCandidate = false
        activePointerId = MotionEvent.INVALID_POINTER_ID
        if (!active) {
            resetZoom()
            restoreWindowBrightness()
            onFeedback?.invoke(null)
        }
    }

    fun resetZoom() {
        val prevZoomed = zoomState.isZoomed
        zoomState = VideoZoomTransformState()
        targetView?.let { applyTransform(it, zoomState) }
        if (prevZoomed) {
            onFeedback?.invoke(WebVideoGestureFeedback(WebVideoGestureKind.ZOOM, zoomScale = 1f))
        }
        onZoomChanged?.invoke(1f)
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        cancelPendingSingleTap()
        lastTapUpTime = 0L
        gestureMode = GestureMode.IDLE
        tapCandidate = false
        restoreWindowBrightness()
        zoomState = VideoZoomTransformState()
        targetView?.let { applyTransform(it, zoomState) }
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (!fullscreenActive || targetView == null) {
            cancelPendingSingleTap()
            tapCandidate = false
            return super.dispatchTouchEvent(ev)
        }
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (ev.pointerCount == 1) {
                    gestureMode = GestureMode.IDLE
                    tapCandidate = true
                    tapDownX = ev.x
                    tapDownY = ev.y
                    tapDownTime = ev.eventTime
                } else {
                    cancelPendingSingleTap()
                    tapCandidate = false
                }
            }
            MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_CANCEL -> {
                cancelPendingSingleTap()
                tapCandidate = false
            }
            MotionEvent.ACTION_MOVE -> {
                if (tapCandidate && (
                    gestureMode != GestureMode.IDLE ||
                        hypot((ev.x - tapDownX).toDouble(), (ev.y - tapDownY).toDouble()) > tapSlop
                    )
                ) {
                    cancelPendingSingleTap()
                    tapCandidate = false
                }
            }
            MotionEvent.ACTION_UP -> {
                val fireTap = tapCandidate &&
                    gestureMode == GestureMode.IDLE &&
                    (ev.eventTime - tapDownTime) <= tapTimeoutMs
                val yFrac = (ev.y / height.toFloat().coerceAtLeast(1f)).coerceIn(0f, 1f)
                tapCandidate = false
                val handled = super.dispatchTouchEvent(ev)
                if (fireTap) {
                    val doubleTapHandler = onFullscreenDoubleTap
                    if (doubleTapHandler == null) {
                        onFullscreenTap?.invoke(yFrac)
                    } else {
                        val now = ev.eventTime
                        val isSecondTap = pendingSingleTap != null &&
                            (now - lastTapUpTime) <= doubleTapTimeoutMs &&
                            hypot((ev.x - lastTapUpX).toDouble(), (ev.y - lastTapUpY).toDouble()) <= doubleTapSlop
                        if (isSecondTap) {
                            cancelPendingSingleTap()
                            lastTapUpTime = 0L
                            doubleTapHandler()
                        } else {
                            cancelPendingSingleTap()
                            lastTapUpTime = now
                            lastTapUpX = ev.x
                            lastTapUpY = ev.y
                            val task = Runnable {
                                pendingSingleTap = null
                                if (fullscreenActive) {
                                    onFullscreenTap?.invoke(yFrac)
                                }
                            }
                            pendingSingleTap = task
                            gestureHandler.postDelayed(task, doubleTapTimeoutMs)
                        }
                    }
                }
                return handled
            }
        }
        return super.dispatchTouchEvent(ev)
    }

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        // Consume all touches over GeckoView during fullscreen so single-tap never toggles native/site play-pause.
        return fullscreenActive && targetView != null
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!fullscreenActive) return false
        val child = targetView ?: return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                gestureMode = GestureMode.IDLE
                activePointerId = event.getPointerId(0)
                downX = event.x
                downY = event.y
                lastX = event.x
                lastY = event.y
                startBrightness = currentWindowBrightness()
                startVolume = currentVolumeFraction()
                return true
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                if (event.pointerCount >= 2) {
                    beginPinch(event)
                }
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (event.pointerCount >= 2) {
                    if (gestureMode != GestureMode.PINCH) {
                        beginPinch(event)
                    } else {
                        updatePinch(event, child)
                    }
                    return true
                }
                if (gestureMode == GestureMode.PINCH) {
                    // One finger lifted during pinch; wait until all pointers lift before starting single-finger gestures.
                    return true
                }
                val index = event.findPointerIndex(activePointerId).takeIf { it >= 0 } ?: 0
                val x = event.getX(index)
                val y = event.getY(index)
                if (gestureMode == GestureMode.IDLE) {
                    val dx = x - downX
                    val dy = y - downY
                    val zone = VideoZoomTransform.verticalGestureZone(downX, width.toFloat(), zoomState.isZoomed)
                    if (zone != FullscreenVerticalZone.NONE && VideoZoomTransform.isVerticalSwipe(dx, dy, touchSlop)) {
                        gestureMode = if (zone == FullscreenVerticalZone.LEFT_BRIGHTNESS) {
                            GestureMode.BRIGHTNESS
                        } else {
                            GestureMode.VOLUME
                        }
                        lastX = x
                        lastY = y
                    } else if (zoomState.isZoomed && hypot(dx.toDouble(), dy.toDouble()) > touchSlop) {
                        gestureMode = GestureMode.PAN
                        lastX = x
                        lastY = y
                    } else {
                        return true
                    }
                }
                when (gestureMode) {
                    GestureMode.BRIGHTNESS -> {
                        val level = computeVerticalFraction(startBrightness, y - downY)
                        applyWindowBrightness(level)
                        val percent = (level * 100f).roundToInt().coerceIn(0, 100)
                        onFeedback?.invoke(WebVideoGestureFeedback(WebVideoGestureKind.BRIGHTNESS, percent = percent))
                    }
                    GestureMode.VOLUME -> {
                        val level = computeVerticalFraction(startVolume, y - downY)
                        applyVolumeFraction(level)
                        val percent = (level * 100f).roundToInt().coerceIn(0, 100)
                        onFeedback?.invoke(WebVideoGestureFeedback(WebVideoGestureKind.VOLUME, percent = percent))
                    }
                    GestureMode.PAN -> {
                        val panDx = x - lastX
                        val panDy = y - lastY
                        val next = VideoZoomTransform.applyPinchAndPan(
                            current = zoomState,
                            zoomFactor = 1f,
                            panX = panDx,
                            panY = panDy,
                            viewportWidth = width.toFloat(),
                            viewportHeight = height.toFloat(),
                        )
                        zoomState = next
                        applyTransform(child, next)
                    }
                    GestureMode.IDLE, GestureMode.PINCH -> Unit
                }
                lastX = x
                lastY = y
                return true
            }
            MotionEvent.ACTION_POINTER_UP -> {
                val upId = event.getPointerId(event.actionIndex)
                if (upId == activePointerId && event.pointerCount > 1) {
                    val nextIndex = if (event.actionIndex == 0) 1 else 0
                    activePointerId = event.getPointerId(nextIndex)
                    lastX = event.getX(nextIndex)
                    lastY = event.getY(nextIndex)
                }
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                gestureMode = GestureMode.IDLE
                activePointerId = MotionEvent.INVALID_POINTER_ID
                return true
            }
        }
        return true
    }

    private fun beginPinch(ev: MotionEvent) {
        gestureMode = GestureMode.PINCH
        if (ev.pointerCount < 2) return
        val x0 = ev.getX(0)
        val y0 = ev.getY(0)
        val x1 = ev.getX(1)
        val y1 = ev.getY(1)
        prevCentroidX = (x0 + x1) * 0.5f
        prevCentroidY = (y0 + y1) * 0.5f
        prevPinchDist = hypot((x1 - x0).toDouble(), (y1 - y0).toDouble()).toFloat()
    }

    private fun updatePinch(ev: MotionEvent, child: View) {
        if (ev.pointerCount < 2) return
        val x0 = ev.getX(0)
        val y0 = ev.getY(0)
        val x1 = ev.getX(1)
        val y1 = ev.getY(1)
        val cx = (x0 + x1) * 0.5f
        val cy = (y0 + y1) * 0.5f
        val dist = hypot((x1 - x0).toDouble(), (y1 - y0).toDouble()).toFloat()
        val factor = if (prevPinchDist > 12f && dist > 12f) dist / prevPinchDist else 1f
        val next = VideoZoomTransform.applyPinchAndPan(
            current = zoomState,
            zoomFactor = factor,
            panX = cx - prevCentroidX,
            panY = cy - prevCentroidY,
            viewportWidth = width.toFloat(),
            viewportHeight = height.toFloat(),
        )
        zoomState = next
        applyTransform(child, next)
        prevCentroidX = cx
        prevCentroidY = cy
        prevPinchDist = dist
        onZoomChanged?.invoke(next.scale)
        onFeedback?.invoke(WebVideoGestureFeedback(WebVideoGestureKind.ZOOM, zoomScale = next.scale))
    }

    private fun applyTransform(view: View, state: VideoZoomTransformState) {
        view.pivotX = view.width * 0.5f
        view.pivotY = view.height * 0.5f
        view.scaleX = state.scale
        view.scaleY = state.scale
        view.translationX = state.translationX
        view.translationY = state.translationY
    }

    private fun computeVerticalFraction(startFraction: Float, totalDy: Float): Float {
        val h = height.toFloat().coerceAtLeast(1f)
        val delta = -totalDy / (h * 0.65f)
        return (startFraction + delta).coerceIn(0f, 1f)
    }

    private fun currentWindowBrightness(): Float {
        val current = hostActivity?.window?.attributes?.screenBrightness ?: -1f
        return if (current in 0f..1f) current else 0.5f
    }

    private fun applyWindowBrightness(level: Float) {
        val window = hostActivity?.window ?: return
        val lp = window.attributes
        if (initialWindowBrightness == null) {
            initialWindowBrightness = lp.screenBrightness
        }
        lp.screenBrightness = level.coerceIn(0.02f, 1f)
        window.attributes = lp
    }

    private fun restoreWindowBrightness() {
        val saved = initialWindowBrightness ?: return
        initialWindowBrightness = null
        val window = hostActivity?.window ?: return
        val lp = window.attributes
        lp.screenBrightness = saved.takeIf { it < 0f || it in 0f..1f } ?: WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        window.attributes = lp
    }

    private fun currentVolumeFraction(): Float {
        val manager = audioManager ?: return 0.5f
        val max = manager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        val current = manager.getStreamVolume(AudioManager.STREAM_MUSIC)
        return (current.toFloat() / max.toFloat()).coerceIn(0f, 1f)
    }

    private fun applyVolumeFraction(level: Float) {
        val manager = audioManager ?: return
        val max = manager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        val target = (level.coerceIn(0f, 1f) * max.toFloat()).roundToInt().coerceIn(0, max)
        runCatching { manager.setStreamVolume(AudioManager.STREAM_MUSIC, target, 0) }
    }

    private companion object {
        tailrec fun Context.findActivity(): Activity? = when (this) {
            is Activity -> this
            is ContextWrapper -> baseContext.findActivity()
            else -> null
        }
    }
}
