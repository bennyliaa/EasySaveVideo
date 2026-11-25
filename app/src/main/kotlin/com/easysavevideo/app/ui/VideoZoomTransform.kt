package com.easysavevideo.app.ui

import java.util.Locale
import kotlin.math.abs

internal data class VideoZoomTransformState(
    val scale: Float = 1f,
    val translationX: Float = 0f,
    val translationY: Float = 0f,
) {
    val isZoomed: Boolean get() = scale > ZOOM_ACTIVE_THRESHOLD

    fun formattedMultiplier(): String = String.format(Locale.US, "%.1f\u00D7", scale.coerceIn(MIN_SCALE, MAX_SCALE))

    companion object {
        const val MIN_SCALE = 1f
        const val MAX_SCALE = 3f
        const val ZOOM_ACTIVE_THRESHOLD = 1.02f
    }
}

internal enum class FullscreenVerticalZone { LEFT_BRIGHTNESS, RIGHT_VOLUME, NONE }

internal object VideoZoomTransform {
    fun clamp(
        scale: Float,
        translationX: Float,
        translationY: Float,
        viewportWidth: Float,
        viewportHeight: Float,
    ): VideoZoomTransformState {
        val safeScale = if (scale.isFinite()) {
            scale.coerceIn(VideoZoomTransformState.MIN_SCALE, VideoZoomTransformState.MAX_SCALE)
        } else {
            VideoZoomTransformState.MIN_SCALE
        }
        if (safeScale <= 1.01f || viewportWidth <= 0f || viewportHeight <= 0f) {
            return VideoZoomTransformState(scale = 1f, translationX = 0f, translationY = 0f)
        }
        val maxDx = (viewportWidth * (safeScale - 1f)) / 2f
        val maxDy = (viewportHeight * (safeScale - 1f)) / 2f
        val safeX = if (translationX.isFinite()) translationX.coerceIn(-maxDx, maxDx) else 0f
        val safeY = if (translationY.isFinite()) translationY.coerceIn(-maxDy, maxDy) else 0f
        return VideoZoomTransformState(scale = safeScale, translationX = safeX, translationY = safeY)
    }

    fun applyPinchAndPan(
        current: VideoZoomTransformState,
        zoomFactor: Float,
        panX: Float,
        panY: Float,
        viewportWidth: Float,
        viewportHeight: Float,
    ): VideoZoomTransformState {
        val safeFactor = if (zoomFactor.isFinite() && zoomFactor > 0f) zoomFactor else 1f
        val nextScale = current.scale * safeFactor
        return clamp(
            scale = nextScale,
            translationX = current.translationX + panX,
            translationY = current.translationY + panY,
            viewportWidth = viewportWidth,
            viewportHeight = viewportHeight,
        )
    }

    fun verticalGestureZone(
        downX: Float,
        viewportWidth: Float,
        zoomed: Boolean,
    ): FullscreenVerticalZone {
        if (viewportWidth <= 0f || !downX.isFinite()) return FullscreenVerticalZone.NONE
        val fraction = (downX / viewportWidth).coerceIn(0f, 1f)
        return if (!zoomed) {
            if (fraction < 0.5f) FullscreenVerticalZone.LEFT_BRIGHTNESS else FullscreenVerticalZone.RIGHT_VOLUME
        } else {
            when {
                fraction <= 0.25f -> FullscreenVerticalZone.LEFT_BRIGHTNESS
                fraction >= 0.75f -> FullscreenVerticalZone.RIGHT_VOLUME
                else -> FullscreenVerticalZone.NONE
            }
        }
    }

    fun isVerticalSwipe(dx: Float, dy: Float, touchSlop: Float): Boolean =
        abs(dy) > touchSlop && abs(dy) > abs(dx) * 1.25f
}
