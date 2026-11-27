package com.easysavevideo.app.library.crop

import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

enum class CropAspectPreset(val aspectRatio: Double?) {
    FULL(null),
    FREE(null),
    RATIO_16_9(16.0 / 9.0),
    RATIO_9_16(9.0 / 16.0),
    RATIO_4_3(4.0 / 3.0),
    RATIO_1_1(1.0),
}

enum class CropDragHandle {
    MOVE,
    LEFT,
    TOP,
    RIGHT,
    BOTTOM,
    TOP_LEFT,
    TOP_RIGHT,
    BOTTOM_LEFT,
    BOTTOM_RIGHT,
    ;

    val isEdgeOnly: Boolean
        get() = this == LEFT || this == TOP || this == RIGHT || this == BOTTOM
}

data class CropNormalizedRect(
    val left: Double,
    val top: Double,
    val right: Double,
    val bottom: Double,
) {
    init {
        require(left in 0.0..1.0 && top in 0.0..1.0 && right in 0.0..1.0 && bottom in 0.0..1.0)
        require(right > left && bottom > top)
    }

    val width: Double get() = right - left
    val height: Double get() = bottom - top
    val isFull: Boolean get() = left <= 0.002 && top <= 0.002 && right >= 0.998 && bottom >= 0.998

    companion object {
        val FULL = CropNormalizedRect(0.0, 0.0, 1.0, 1.0)
    }
}

data class CropViewport(
    val left: Float,
    val top: Float,
    val width: Float,
    val height: Float,
)

data class TrimSegmentSpec(
    val id: Long,
    val startMs: Long,
    val endMs: Long,
    val cropRect: CropNormalizedRect = CropNormalizedRect.FULL,
    val aspectPreset: CropAspectPreset = CropAspectPreset.FULL,
) {
    val durationMs: Long get() = (endMs - startMs).coerceAtLeast(0L)
}

internal object VideoCropTrimPolicy {
    const val MIN_SEGMENT_DURATION_MS = 300L
    const val MAX_SEGMENTS = 16

    fun fitVideoViewport(
        canvasWidth: Float,
        canvasHeight: Float,
        displayWidth: Int,
        displayHeight: Int,
    ): CropViewport {
        if (canvasWidth <= 1f || canvasHeight <= 1f || displayWidth <= 0 || displayHeight <= 0) {
            return CropViewport(0f, 0f, max(1f, canvasWidth), max(1f, canvasHeight))
        }
        val scale = min(canvasWidth / displayWidth.toFloat(), canvasHeight / displayHeight.toFloat())
        val fittedW = (displayWidth * scale).coerceAtLeast(1f)
        val fittedH = (displayHeight * scale).coerceAtLeast(1f)
        val left = ((canvasWidth - fittedW) * 0.5f).coerceAtLeast(0f)
        val top = ((canvasHeight - fittedH) * 0.5f).coerceAtLeast(0f)
        return CropViewport(left = left, top = top, width = fittedW, height = fittedH)
    }

    fun hitTestCropHandle(
        rect: CropNormalizedRect,
        xNorm: Double,
        yNorm: Double,
        tolX: Double,
        tolY: Double,
    ): CropDragHandle? {
        val inTolX = min(tolX, rect.width * 0.25)
        val inTolY = min(tolY, rect.height * 0.25)
        val nearL = xNorm in (rect.left - tolX)..(rect.left + inTolX)
        val nearR = xNorm in (rect.right - inTolX)..(rect.right + tolX)
        val nearT = yNorm in (rect.top - tolY)..(rect.top + inTolY)
        val nearB = yNorm in (rect.bottom - inTolY)..(rect.bottom + tolY)
        val withinX = xNorm in (rect.left - tolX)..(rect.right + tolX)
        val withinY = yNorm in (rect.top - tolY)..(rect.bottom + tolY)

        return when {
            nearL && nearT -> CropDragHandle.TOP_LEFT
            nearR && nearT -> CropDragHandle.TOP_RIGHT
            nearL && nearB -> CropDragHandle.BOTTOM_LEFT
            nearR && nearB -> CropDragHandle.BOTTOM_RIGHT
            nearL && withinY -> CropDragHandle.LEFT
            nearR && withinY -> CropDragHandle.RIGHT
            nearT && withinX -> CropDragHandle.TOP
            nearB && withinX -> CropDragHandle.BOTTOM
            xNorm in rect.left..rect.right && yNorm in rect.top..rect.bottom -> CropDragHandle.MOVE
            else -> null
        }
    }

    fun presetCropRect(
        preset: CropAspectPreset,
        displayWidth: Int,
        displayHeight: Int,
        current: CropNormalizedRect = CropNormalizedRect.FULL,
    ): CropNormalizedRect {
        if (preset == CropAspectPreset.FULL) return CropNormalizedRect.FULL
        if (preset == CropAspectPreset.FREE) return current
        val ratio = preset.aspectRatio ?: return current
        val safeW = displayWidth.coerceAtLeast(BlackBorderCropBox.MIN_CROP_DIMENSION).toDouble()
        val safeH = displayHeight.coerceAtLeast(BlackBorderCropBox.MIN_CROP_DIMENSION).toDouble()
        val sourceRatio = safeW / safeH
        return if (sourceRatio >= ratio) {
            // Video is wider than target ratio: full height, centered width.
            val normW = ((safeH * ratio) / safeW).coerceIn(minNormSpan(displayWidth), 1.0)
            val margin = (1.0 - normW) * 0.5
            CropNormalizedRect(margin, 0.0, (margin + normW).coerceAtMost(1.0), 1.0)
        } else {
            // Video is taller than target ratio: full width, centered height.
            val normH = ((safeW / ratio) / safeH).coerceIn(minNormSpan(displayHeight), 1.0)
            val margin = (1.0 - normH) * 0.5
            CropNormalizedRect(0.0, margin, 1.0, (margin + normH).coerceAtMost(1.0))
        }
    }

    fun dragCropRect(
        rect: CropNormalizedRect,
        handle: CropDragHandle,
        dxNorm: Double,
        dyNorm: Double,
        displayWidth: Int,
        displayHeight: Int,
        lockedAspectRatio: Double? = null,
    ): CropNormalizedRect {
        val minW = minNormSpan(displayWidth)
        val minH = minNormSpan(displayHeight)
        if (handle == CropDragHandle.MOVE) {
            val w = rect.width
            val h = rect.height
            val nextL = (rect.left + dxNorm).coerceIn(0.0, (1.0 - w).coerceAtLeast(0.0))
            val nextT = (rect.top + dyNorm).coerceIn(0.0, (1.0 - h).coerceAtLeast(0.0))
            return CropNormalizedRect(nextL, nextT, (nextL + w).coerceAtMost(1.0), (nextT + h).coerceAtMost(1.0))
        }

        // Corner drag with locked pixel aspect ratio: `(normW * displayW) / (normH * displayH) == lockedAspectRatio`
        // => `normW / normH == lockedAspectRatio * displayH / displayW`.
        val normAspect = lockedAspectRatio?.takeIf { !handle.isEdgeOnly && displayWidth > 0 && displayHeight > 0 }
            ?.let { it * displayHeight.toDouble() / displayWidth.toDouble() }

        if (normAspect != null && normAspect > 0.0) {
            val anchorX = if (handle == CropDragHandle.TOP_LEFT || handle == CropDragHandle.BOTTOM_LEFT) rect.right else rect.left
            val anchorY = if (handle == CropDragHandle.TOP_LEFT || handle == CropDragHandle.TOP_RIGHT) rect.bottom else rect.top
            val signX = if (handle == CropDragHandle.TOP_LEFT || handle == CropDragHandle.BOTTOM_LEFT) -1.0 else 1.0
            val signY = if (handle == CropDragHandle.TOP_LEFT || handle == CropDragHandle.TOP_RIGHT) -1.0 else 1.0

            val maxAvailW = if (signX < 0) anchorX else (1.0 - anchorX)
            val maxAvailH = if (signY < 0) anchorY else (1.0 - anchorY)
            val maxAllowedW = min(maxAvailW, maxAvailH * normAspect)
            val minAllowedW = max(minW, minH * normAspect)
            if (maxAllowedW >= minAllowedW && minAllowedW > 0.0) {
                val rawTargetW = rect.width + signX * dxNorm
                val rawTargetH = rect.height + signY * dyNorm
                val proposedW = if (abs(dxNorm) >= abs(dyNorm * normAspect)) rawTargetW else rawTargetH * normAspect
                val clampedW = proposedW.coerceIn(minAllowedW, maxAllowedW)
                val clampedH = (clampedW / normAspect).coerceIn(minH, maxAvailH)
                val l = if (signX < 0) (anchorX - clampedW).coerceAtLeast(0.0) else anchorX
                val r = if (signX < 0) anchorX else (anchorX + clampedW).coerceAtMost(1.0)
                val t = if (signY < 0) (anchorY - clampedH).coerceAtLeast(0.0) else anchorY
                val b = if (signY < 0) anchorY else (anchorY + clampedH).coerceAtMost(1.0)
                if (r - l >= minW * 0.95 && b - t >= minH * 0.95) {
                    return CropNormalizedRect(l, t, r, b)
                }
            }
        }

        var l = rect.left
        var t = rect.top
        var r = rect.right
        var b = rect.bottom
        when (handle) {
            CropDragHandle.LEFT -> l = (l + dxNorm).coerceIn(0.0, r - minW)
            CropDragHandle.RIGHT -> r = (r + dxNorm).coerceIn(l + minW, 1.0)
            CropDragHandle.TOP -> t = (t + dyNorm).coerceIn(0.0, b - minH)
            CropDragHandle.BOTTOM -> b = (b + dyNorm).coerceIn(t + minH, 1.0)
            CropDragHandle.TOP_LEFT -> {
                l = (l + dxNorm).coerceIn(0.0, r - minW)
                t = (t + dyNorm).coerceIn(0.0, b - minH)
            }
            CropDragHandle.TOP_RIGHT -> {
                r = (r + dxNorm).coerceIn(l + minW, 1.0)
                t = (t + dyNorm).coerceIn(0.0, b - minH)
            }
            CropDragHandle.BOTTOM_LEFT -> {
                l = (l + dxNorm).coerceIn(0.0, r - minW)
                b = (b + dyNorm).coerceIn(t + minH, 1.0)
            }
            CropDragHandle.BOTTOM_RIGHT -> {
                r = (r + dxNorm).coerceIn(l + minW, 1.0)
                b = (b + dyNorm).coerceIn(t + minH, 1.0)
            }
            CropDragHandle.MOVE -> Unit
        }
        return CropNormalizedRect(l, t, r, b)
    }

    fun toPixelCropBox(
        rect: CropNormalizedRect,
        displayWidth: Int,
        displayHeight: Int,
    ): BlackBorderCropBox {
        val evenW = (displayWidth and -2).coerceAtLeast(BlackBorderCropBox.MIN_CROP_DIMENSION)
        val evenH = (displayHeight and -2).coerceAtLeast(BlackBorderCropBox.MIN_CROP_DIMENSION)
        val minDim = BlackBorderCropBox.MIN_CROP_DIMENSION

        var left = ((rect.left * evenW).roundToInt() and -2).coerceIn(0, (evenW - minDim).coerceAtLeast(0))
        var top = ((rect.top * evenH).roundToInt() and -2).coerceIn(0, (evenH - minDim).coerceAtLeast(0))
        var right = ((rect.right * evenW).roundToInt() and -2).coerceIn(left + minDim, evenW)
        var bottom = ((rect.bottom * evenH).roundToInt() and -2).coerceIn(top + minDim, evenH)

        if (rect.left <= 0.002) left = 0
        if (rect.top <= 0.002) top = 0
        if (rect.right >= 0.998) right = evenW
        if (rect.bottom >= 0.998) bottom = evenH

        if (right - left < minDim) {
            left = (right - minDim).coerceAtLeast(0) and -2
            right = (left + minDim).coerceAtMost(evenW)
        }
        if (bottom - top < minDim) {
            top = (bottom - minDim).coerceAtLeast(0) and -2
            bottom = (top + minDim).coerceAtMost(evenH)
        }
        return BlackBorderCropBox(
            left = left,
            top = top,
            rightExclusive = right,
            bottomExclusive = bottom,
            sourceWidth = displayWidth.coerceAtLeast(evenW),
            sourceHeight = displayHeight.coerceAtLeast(evenH),
        )
    }

    /**
     * Maps an auto-detected black-border crop box ([innerDetectedBox], whose `sourceWidth`/`sourceHeight`
     * correspond to `manualBox.cropWidth` x `manualBox.cropHeight`) back into full display coordinates,
     * strictly bounded within [manualBox].
     */
    fun intersectAutoBlackBorderCrop(
        manualBox: BlackBorderCropBox,
        innerDetectedBox: BlackBorderCropBox?,
    ): BlackBorderCropBox {
        if (innerDetectedBox == null || !innerDetectedBox.hasMeaningfulCrop) return manualBox
        val mappedLeft = (manualBox.left + innerDetectedBox.left).coerceIn(manualBox.left, manualBox.rightExclusive - BlackBorderCropBox.MIN_CROP_DIMENSION)
        val mappedTop = (manualBox.top + innerDetectedBox.top).coerceIn(manualBox.top, manualBox.bottomExclusive - BlackBorderCropBox.MIN_CROP_DIMENSION)
        val mappedRight = (manualBox.left + innerDetectedBox.rightExclusive).coerceIn(mappedLeft + BlackBorderCropBox.MIN_CROP_DIMENSION, manualBox.rightExclusive)
        val mappedBottom = (manualBox.top + innerDetectedBox.bottomExclusive).coerceIn(mappedTop + BlackBorderCropBox.MIN_CROP_DIMENSION, manualBox.bottomExclusive)
        return BlackBorderCropBox(
            left = mappedLeft and -2,
            top = mappedTop and -2,
            rightExclusive = mappedRight and -2,
            bottomExclusive = mappedBottom and -2,
            sourceWidth = manualBox.sourceWidth,
            sourceHeight = manualBox.sourceHeight,
        )
    }

    fun initialSegments(durationMs: Long): List<TrimSegmentSpec> {
        val safeDur = durationMs.coerceAtLeast(1L)
        return listOf(TrimSegmentSpec(id = 1L, startMs = 0L, endMs = safeDur))
    }

    fun isFullUntrimmedSingleSegment(segments: List<TrimSegmentSpec>, durationMs: Long): Boolean {
        if (segments.size != 1) return false
        val s = segments.single()
        return s.startMs <= 50L && s.endMs >= (durationMs - 50L).coerceAtLeast(0L)
    }

    fun minSegmentDurationFor(totalDurationMs: Long): Long =
        min(MIN_SEGMENT_DURATION_MS, totalDurationMs.coerceAtLeast(1L))

    fun updateSegmentBounds(
        segment: TrimSegmentSpec,
        newStartMs: Long,
        newEndMs: Long,
        totalDurationMs: Long,
    ): TrimSegmentSpec {
        val safeTotal = totalDurationMs.coerceAtLeast(1L)
        val minDur = minSegmentDurationFor(safeTotal)
        var s = newStartMs.coerceIn(0L, (safeTotal - minDur).coerceAtLeast(0L))
        var e = newEndMs.coerceIn(minDur, safeTotal)
        if (e - s < minDur) {
            if (newStartMs != segment.startMs) {
                s = (e - minDur).coerceAtLeast(0L)
            } else {
                e = (s + minDur).coerceAtMost(safeTotal)
            }
        }
        return segment.copy(startMs = s, endMs = e)
    }

    fun splitSegmentAt(
        segments: List<TrimSegmentSpec>,
        index: Int,
        splitAtMs: Long?,
        nextId: Long,
        totalDurationMs: Long,
    ): Pair<List<TrimSegmentSpec>, Int> {
        if (segments.size >= MAX_SEGMENTS || index !in segments.indices) return segments to index
        val target = segments[index]
        val minDur = minSegmentDurationFor(totalDurationMs)
        if (target.durationMs < minDur * 2L) return segments to index
        val candidate = splitAtMs?.takeIf { it in (target.startMs + minDur)..(target.endMs - minDur) }
            ?: ((target.startMs + target.endMs) / 2L)
        val splitPt = candidate.coerceIn(target.startMs + minDur, target.endMs - minDur)
        val first = target.copy(endMs = splitPt)
        val second = TrimSegmentSpec(
            id = nextId,
            startMs = splitPt,
            endMs = target.endMs,
            cropRect = target.cropRect,
            aspectPreset = target.aspectPreset,
        )
        val out = segments.toMutableList().apply {
            set(index, first)
            add(index + 1, second)
        }
        return out.toList() to (index + 1)
    }

    fun addSegment(
        segments: List<TrimSegmentSpec>,
        nextId: Long,
        totalDurationMs: Long,
        templateIndex: Int = segments.lastIndex,
    ): Pair<List<TrimSegmentSpec>, Int> {
        if (segments.size >= MAX_SEGMENTS) return segments to segments.lastIndex.coerceAtLeast(0)
        val safeTotal = totalDurationMs.coerceAtLeast(1L)
        val minDur = minSegmentDurationFor(safeTotal)
        val template = segments.getOrNull(templateIndex) ?: segments.lastOrNull()
        val inheritedRect = template?.cropRect ?: CropNormalizedRect.FULL
        val inheritedPreset = template?.aspectPreset ?: CropAspectPreset.FULL
        val lastEnd = segments.lastOrNull()?.endMs ?: 0L
        val added = if (safeTotal - lastEnd >= minDur) {
            TrimSegmentSpec(
                id = nextId,
                startMs = lastEnd,
                endMs = safeTotal,
                cropRect = inheritedRect,
                aspectPreset = inheritedPreset,
            )
        } else {
            val halfStart = (safeTotal / 2L).coerceAtMost((safeTotal - minDur).coerceAtLeast(0L))
            TrimSegmentSpec(
                id = nextId,
                startMs = halfStart,
                endMs = safeTotal,
                cropRect = inheritedRect,
                aspectPreset = inheritedPreset,
            )
        }
        val out = segments + added
        return out to out.lastIndex
    }

    fun resolveSequenceCanvasSize(segmentBoxes: List<BlackBorderCropBox>): Pair<Int, Int> {
        if (segmentBoxes.isEmpty()) {
            return BlackBorderCropBox.MIN_CROP_DIMENSION to BlackBorderCropBox.MIN_CROP_DIMENSION
        }
        val maxW = (segmentBoxes.maxOf { it.cropWidth } and -2).coerceAtLeast(BlackBorderCropBox.MIN_CROP_DIMENSION)
        val maxH = (segmentBoxes.maxOf { it.cropHeight } and -2).coerceAtLeast(BlackBorderCropBox.MIN_CROP_DIMENSION)
        return maxW to maxH
    }

    fun moveSegment(
        segments: List<TrimSegmentSpec>,
        index: Int,
        delta: Int,
    ): Pair<List<TrimSegmentSpec>, Int> {
        val targetIdx = index + delta
        if (index !in segments.indices || targetIdx !in segments.indices) return segments to index
        val out = segments.toMutableList()
        val item = out.removeAt(index)
        out.add(targetIdx, item)
        return out.toList() to targetIdx
    }

    fun removeSegment(
        segments: List<TrimSegmentSpec>,
        index: Int,
    ): Pair<List<TrimSegmentSpec>, Int> {
        if (segments.size <= 1 || index !in segments.indices) return segments to index.coerceAtLeast(0)
        val out = segments.toMutableList().apply { removeAt(index) }
        val nextIdx = index.coerceAtMost(out.lastIndex)
        return out.toList() to nextIdx
    }

    /**
     * Generates up to [maxSamples] frame-sampling timestamps (in microseconds) distributed
     * strictly inside the kept [segments].
     */
    fun sampleTimestampsInSegmentsUs(
        segments: List<TrimSegmentSpec>,
        maxSamples: Int = 12,
    ): List<Long> {
        if (segments.isEmpty()) return listOf(0L)
        val totalMs = segments.sumOf { it.durationMs }.coerceAtLeast(1L)
        val count = maxSamples.coerceIn(3, 20)
        val fractions = (0 until count).map { i -> (i + 0.5) / count.toDouble() }
        val result = ArrayList<Long>(count)
        for (f in fractions) {
            var remainingMs = (totalMs * f).toLong().coerceIn(0L, totalMs - 1L)
            var chosenMs = segments.first().startMs
            for (seg in segments) {
                val dur = seg.durationMs
                if (dur <= 0L) continue
                if (remainingMs < dur) {
                    chosenMs = (seg.startMs + remainingMs).coerceIn(seg.startMs, seg.endMs)
                    break
                }
                remainingMs -= dur
                chosenMs = seg.endMs
            }
            val tsUs = chosenMs.coerceAtLeast(0L) * 1_000L
            if (result.isEmpty() || abs(result.last() - tsUs) >= 80_000L) {
                result.add(tsUs)
            }
        }
        return if (result.isEmpty()) listOf(segments.first().startMs * 1_000L) else result
    }

    fun formatMillisTenths(millis: Long): String {
        val clamped = millis.coerceAtLeast(0L)
        val totalTenths = clamped / 100L
        val tenths = totalTenths % 10L
        val totalSeconds = totalTenths / 10L
        val seconds = totalSeconds % 60L
        val minutes = (totalSeconds / 60L) % 60L
        val hours = totalSeconds / 3600L
        return if (hours > 0L) {
            String.format(Locale.ROOT, "%d:%02d:%02d.%d", hours, minutes, seconds, tenths)
        } else {
            String.format(Locale.ROOT, "%02d:%02d.%d", minutes, seconds, tenths)
        }
    }

    private fun minNormSpan(pixels: Int): Double {
        if (pixels <= BlackBorderCropBox.MIN_CROP_DIMENSION) return 1.0
        return (BlackBorderCropBox.MIN_CROP_DIMENSION.toDouble() / pixels.toDouble()).coerceIn(0.05, 1.0)
    }
}
