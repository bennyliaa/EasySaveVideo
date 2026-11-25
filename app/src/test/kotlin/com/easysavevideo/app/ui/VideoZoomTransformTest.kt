package com.easysavevideo.app.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VideoZoomTransformTest {
    @Test
    fun pinchZoomClampsScaleAndBoundsPanInsideViewport() {
        val zoomed = VideoZoomTransform.applyPinchAndPan(
            current = VideoZoomTransformState(),
            zoomFactor = 2.0f,
            panX = 900f,
            panY = -900f,
            viewportWidth = 1000f,
            viewportHeight = 600f,
        )
        assertEquals(2.0f, zoomed.scale, 0.001f)
        assertEquals(500f, zoomed.translationX, 0.001f)
        assertEquals(-300f, zoomed.translationY, 0.001f)
        assertTrue(zoomed.isZoomed)
        assertEquals("2.0\u00D7", zoomed.formattedMultiplier())

        val capped = VideoZoomTransform.applyPinchAndPan(
            current = zoomed,
            zoomFactor = 3.0f,
            panX = 0f,
            panY = 0f,
            viewportWidth = 1000f,
            viewportHeight = 600f,
        )
        assertEquals(VideoZoomTransformState.MAX_SCALE, capped.scale, 0.001f)

        val reset = VideoZoomTransform.applyPinchAndPan(
            current = zoomed,
            zoomFactor = 0.25f,
            panX = 200f,
            panY = 200f,
            viewportWidth = 1000f,
            viewportHeight = 600f,
        )
        assertEquals(1.0f, reset.scale, 0.001f)
        assertEquals(0f, reset.translationX, 0.001f)
        assertEquals(0f, reset.translationY, 0.001f)
        assertFalse(reset.isZoomed)
    }

    @Test
    fun verticalZonesSplitHalvesWhenUnzoomedAndEdgesWhenZoomed() {
        assertEquals(FullscreenVerticalZone.LEFT_BRIGHTNESS, VideoZoomTransform.verticalGestureZone(400f, 1000f, zoomed = false))
        assertEquals(FullscreenVerticalZone.RIGHT_VOLUME, VideoZoomTransform.verticalGestureZone(600f, 1000f, zoomed = false))

        assertEquals(FullscreenVerticalZone.LEFT_BRIGHTNESS, VideoZoomTransform.verticalGestureZone(150f, 1000f, zoomed = true))
        assertEquals(FullscreenVerticalZone.NONE, VideoZoomTransform.verticalGestureZone(500f, 1000f, zoomed = true))
        assertEquals(FullscreenVerticalZone.RIGHT_VOLUME, VideoZoomTransform.verticalGestureZone(850f, 1000f, zoomed = true))
    }
}
