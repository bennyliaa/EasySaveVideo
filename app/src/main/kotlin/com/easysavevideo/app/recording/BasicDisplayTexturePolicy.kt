package com.easysavevideo.app.recording

import kotlin.math.abs

internal data class BasicDisplayViewport(
    val x: Int,
    val y: Int,
    val width: Int,
    val height: Int,
    val quarterTurnsCcw: Int,
)

/**
 * Maps any display rotation / bounds onto the fixed recording encoder canvas so full-screen capture
 * fills the physical screen canvas without shrinking rotated frames into a letterboxed strip.
 */
internal object BasicDisplayTexturePolicy {
    fun clampSourceSize(source: BasicCaptureSize, maxTextureSize: Int): BasicCaptureSize {
        val limit = maxTextureSize.coerceAtLeast(256)
        val maxEdge = maxOf(source.width, source.height)
        if (maxEdge <= limit) return source
        val scale = limit.toDouble() / maxEdge.toDouble()
        val clampedWidth = (source.width * scale).toInt().coerceAtLeast(2).let { it - (it and 1) }.coerceAtLeast(2)
        val clampedHeight = (source.height * scale).toInt().coerceAtLeast(2).let { it - (it and 1) }.coerceAtLeast(2)
        return BasicCaptureSize(clampedWidth, clampedHeight, source.densityDpi)
    }

    fun resolveViewport(
        canvasWidth: Int,
        canvasHeight: Int,
        sourceWidth: Int,
        sourceHeight: Int,
        initialRotation: Int,
        currentRotation: Int,
    ): BasicDisplayViewport {
        require(canvasWidth > 0 && canvasHeight > 0 && sourceWidth > 0 && sourceHeight > 0)
        val rawDelta = ((currentRotation - initialRotation) % 4 + 4) % 4
        val orientationSwapped = canvasWidth != canvasHeight &&
            sourceWidth != sourceHeight &&
            (canvasWidth > canvasHeight) != (sourceWidth > sourceHeight)
        val quarterTurnsCcw = if (orientationSwapped) {
            if (rawDelta == 1 || rawDelta == 3) rawDelta else 1
        } else {
            if (rawDelta == 2) 2 else 0
        }
        val effectiveWidth = if (quarterTurnsCcw == 1 || quarterTurnsCcw == 3) sourceHeight else sourceWidth
        val effectiveHeight = if (quarterTurnsCcw == 1 || quarterTurnsCcw == 3) sourceWidth else sourceHeight
        val lhs = effectiveWidth.toLong() * canvasHeight.toLong()
        val rhs = effectiveHeight.toLong() * canvasWidth.toLong()
        val tolerance = maxOf(canvasWidth, canvasHeight).toLong() * maxOf(effectiveWidth, effectiveHeight).toLong() / 256L
        return when {
            abs(lhs - rhs) <= maxOf(tolerance, 1L) -> BasicDisplayViewport(
                x = 0,
                y = 0,
                width = canvasWidth,
                height = canvasHeight,
                quarterTurnsCcw = quarterTurnsCcw,
            )
            lhs > rhs -> {
                val fittedHeight = ((canvasWidth.toLong() * effectiveHeight + effectiveWidth / 2) / effectiveWidth)
                    .toInt()
                    .coerceIn(1, canvasHeight)
                BasicDisplayViewport(
                    x = 0,
                    y = (canvasHeight - fittedHeight) / 2,
                    width = canvasWidth,
                    height = fittedHeight,
                    quarterTurnsCcw = quarterTurnsCcw,
                )
            }
            else -> {
                val fittedWidth = ((canvasHeight.toLong() * effectiveWidth + effectiveHeight / 2) / effectiveHeight)
                    .toInt()
                    .coerceIn(1, canvasWidth)
                BasicDisplayViewport(
                    x = (canvasWidth - fittedWidth) / 2,
                    y = 0,
                    width = fittedWidth,
                    height = canvasHeight,
                    quarterTurnsCcw = quarterTurnsCcw,
                )
            }
        }
    }

    /**
     * Pre-transform OES coordinates for triangle-strip vertices
     * `[-1,-1], [1,-1], [-1,1], [1,1]` (bottom-left, bottom-right, top-left, top-right).
     */
    fun uvCornersForQuarterTurns(quarterTurnsCcw: Int): FloatArray = when (((quarterTurnsCcw % 4) + 4) % 4) {
        0 -> floatArrayOf(
            0f, 0f,
            1f, 0f,
            0f, 1f,
            1f, 1f,
        )
        1 -> floatArrayOf(
            1f, 0f,
            1f, 1f,
            0f, 0f,
            0f, 1f,
        )
        2 -> floatArrayOf(
            1f, 1f,
            0f, 1f,
            1f, 0f,
            0f, 0f,
        )
        else -> floatArrayOf(
            0f, 1f,
            0f, 0f,
            1f, 1f,
            1f, 0f,
        )
    }
}
