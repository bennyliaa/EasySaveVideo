package com.easysavevideo.app.recording

import android.view.Surface
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class BasicDisplayTexturePolicyTest {

    @Test
    fun portraitCanvasFillsEntireFrameWhenRotatedBetweenPortraitAndLandscape() {
        val portrait = BasicDisplayTexturePolicy.resolveViewport(
            canvasWidth = 864,
            canvasHeight = 1920,
            sourceWidth = 1080,
            sourceHeight = 2400,
            initialRotation = Surface.ROTATION_0,
            currentRotation = Surface.ROTATION_0,
        )
        assertEquals(BasicDisplayViewport(0, 0, 864, 1920, quarterTurnsCcw = 0), portrait)

        val landscapeCcw = BasicDisplayTexturePolicy.resolveViewport(
            canvasWidth = 864,
            canvasHeight = 1920,
            sourceWidth = 2400,
            sourceHeight = 1080,
            initialRotation = Surface.ROTATION_0,
            currentRotation = Surface.ROTATION_90,
        )
        assertEquals(BasicDisplayViewport(0, 0, 864, 1920, quarterTurnsCcw = 1), landscapeCcw)

        val landscapeCw = BasicDisplayTexturePolicy.resolveViewport(
            canvasWidth = 864,
            canvasHeight = 1920,
            sourceWidth = 2400,
            sourceHeight = 1080,
            initialRotation = Surface.ROTATION_0,
            currentRotation = Surface.ROTATION_270,
        )
        assertEquals(BasicDisplayViewport(0, 0, 864, 1920, quarterTurnsCcw = 3), landscapeCw)
    }

    @Test
    fun landscapeCanvasFillsEntireFrameWhenRotatedBackToPortrait() {
        val initialLandscape = BasicDisplayTexturePolicy.resolveViewport(
            canvasWidth = 1920,
            canvasHeight = 864,
            sourceWidth = 2400,
            sourceHeight = 1080,
            initialRotation = Surface.ROTATION_90,
            currentRotation = Surface.ROTATION_90,
        )
        assertEquals(BasicDisplayViewport(0, 0, 1920, 864, quarterTurnsCcw = 0), initialLandscape)

        val rotatedPortrait = BasicDisplayTexturePolicy.resolveViewport(
            canvasWidth = 1920,
            canvasHeight = 864,
            sourceWidth = 1080,
            sourceHeight = 2400,
            initialRotation = Surface.ROTATION_90,
            currentRotation = Surface.ROTATION_0,
        )
        assertEquals(BasicDisplayViewport(0, 0, 1920, 864, quarterTurnsCcw = 3), rotatedPortrait)
    }

    @Test
    fun uvCornersMapPhysicalEdgesWithoutMirroringAcrossAllQuarterTurns() {
        assertArrayEquals(
            floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f),
            BasicDisplayTexturePolicy.uvCornersForQuarterTurns(0),
            0.0001f,
        )
        // ROTATION_0 -> ROTATION_90: portrait top-right (+1,+1) maps to landscape top-left (0,1).
        assertArrayEquals(
            floatArrayOf(1f, 0f, 1f, 1f, 0f, 0f, 0f, 1f),
            BasicDisplayTexturePolicy.uvCornersForQuarterTurns(1),
            0.0001f,
        )
        assertArrayEquals(
            floatArrayOf(1f, 1f, 0f, 1f, 1f, 0f, 0f, 0f),
            BasicDisplayTexturePolicy.uvCornersForQuarterTurns(2),
            0.0001f,
        )
        // ROTATION_0 -> ROTATION_270: portrait bottom-left (-1,-1) maps to landscape top-left (0,1).
        assertArrayEquals(
            floatArrayOf(0f, 1f, 0f, 0f, 1f, 1f, 1f, 0f),
            BasicDisplayTexturePolicy.uvCornersForQuarterTurns(3),
            0.0001f,
        )
    }

    @Test
    fun clampSourceSizePreservesEvenDimensionsWithinMaxTextureSize() {
        assertEquals(
            BasicCaptureSize(2400, 1080, 420),
            BasicDisplayTexturePolicy.clampSourceSize(BasicCaptureSize(2400, 1080, 420), 4096),
        )
        val clamped = BasicDisplayTexturePolicy.clampSourceSize(BasicCaptureSize(4800, 2160, 420), 2048)
        assertEquals(2048, clamped.width)
        assertEquals(920, clamped.height)
        assertEquals(0, clamped.width % 2)
        assertEquals(0, clamped.height % 2)
    }
}
