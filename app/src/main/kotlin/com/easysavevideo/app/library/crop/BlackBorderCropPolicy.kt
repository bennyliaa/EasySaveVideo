package com.easysavevideo.app.library.crop

import com.easysavevideo.library.LibraryLimits
import com.easysavevideo.library.LibraryNames
import java.util.Locale
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

internal data class ContentRect(
    val left: Int,
    val top: Int,
    val rightExclusive: Int,
    val bottomExclusive: Int,
) {
    val width: Int get() = rightExclusive - left
    val height: Int get() = bottomExclusive - top
    val area: Long get() = width.toLong().coerceAtLeast(0L) * height.toLong().coerceAtLeast(0L)
}

internal data class BlackBorderCropBox(
    val left: Int,
    val top: Int,
    val rightExclusive: Int,
    val bottomExclusive: Int,
    val sourceWidth: Int,
    val sourceHeight: Int,
) {
    val cropWidth: Int get() = rightExclusive - left
    val cropHeight: Int get() = bottomExclusive - top

    val removedHorizontalPx: Int get() = sourceWidth - cropWidth
    val removedVerticalPx: Int get() = sourceHeight - cropHeight

    val hasMeaningfulCrop: Boolean
        get() = cropWidth in MIN_CROP_DIMENSION..sourceWidth &&
            cropHeight in MIN_CROP_DIMENSION..sourceHeight &&
            cropWidth % 2 == 0 &&
            cropHeight % 2 == 0 &&
            (removedHorizontalPx >= MIN_REMOVED_AXIS_PX || removedVerticalPx >= MIN_REMOVED_AXIS_PX)

    /** Media3 Crop effect expects NDC [left, right, bottom, top] with bottom-up Y. */
    fun toNdc(): FloatArray {
        require(sourceWidth > 0 && sourceHeight > 0 && left in 0 until rightExclusive && rightExclusive <= sourceWidth)
        require(top in 0 until bottomExclusive && bottomExclusive <= sourceHeight)
        return floatArrayOf(
            2f * left / sourceWidth - 1f,
            2f * rightExclusive / sourceWidth - 1f,
            1f - 2f * bottomExclusive / sourceHeight,
            1f - 2f * top / sourceHeight,
        )
    }

    companion object {
        const val MIN_CROP_DIMENSION = 16
        const val MIN_REMOVED_AXIS_PX = 8
    }
}

internal enum class BackupNamingKind {
    /** Pure black-border removal: reserves `bak1` (collisions append ` (2)`, ` (3)` so `bak2+` stay reserved for VIDEO_CROP). */
    BLACK_BORDER,

    /** Visual spatial/segment crop & stitch: starts at `bak2` and increments `bak3`, `bak4`, `bak5`, ... */
    VIDEO_CROP,
}

internal object BlackBorderCropPolicy {
    // H.264 / YUV420 screen-recording black bars commonly sit in RGB 0..18 due to limited-range quantization.
    private const val BLACK_CHANNEL_THRESHOLD = 22
    private const val BLACK_SUM_THRESHOLD = 50
    private const val BRIGHT_RUN_CHANNEL_THRESHOLD = 38
    private const val MIN_ACTIVE_FRACTION = 0.025f
    private const val SEAM_MAX_AVG_LUMA = 28
    private const val SEAM_NEXT_MIN_AVG_LUMA = 42
    private const val SNAP_TO_FULL_EDGE_PX = 6

    val SAMPLE_FRACTIONS = doubleArrayOf(0.08, 0.18, 0.28, 0.38, 0.50, 0.62, 0.72, 0.82, 0.92)

    fun sampleTimestampsUs(durationUs: Long): LongArray {
        if (durationUs <= 0L) return longArrayOf(0L)
        if (durationUs < 600_000L) return longArrayOf(durationUs / 2L)
        return SAMPLE_FRACTIONS.map { frac ->
            (durationUs * frac).toLong().coerceIn(0L, (durationUs - 1_000L).coerceAtLeast(0L))
        }.distinct().toLongArray()
    }

    /**
     * Detects the non-black video image rectangle inside a single ARGB_8888 frame.
     * Returns null when the entire frame is essentially black (e.g., fade-in / fade-out).
     */
    fun detectFrameContentRect(pixels: IntArray, width: Int, height: Int): ContentRect? {
        if (width < 8 || height < 8 || pixels.size < width * height) return null

        val xEdgeGuard = if (width >= 40) width / 40 else 0
        val rowScanWidth = (width - xEdgeGuard * 2).coerceAtLeast(1)
        val rowActiveThreshold = max(3, (rowScanWidth * MIN_ACTIVE_FRACTION).toInt())
        val rowRunThreshold = max(4, rowScanWidth / 40)

        val activeRows = IntArray(height)
        var activeRowCount = 0
        for (y in 0 until height) {
            if (isRowContent(pixels, width, y, xEdgeGuard, width - xEdgeGuard, rowActiveThreshold, rowRunThreshold)) {
                activeRows[activeRowCount++] = y
            }
        }
        val yBounds = selectPrimarySpanBounds(activeRows, activeRowCount, height) ?: return null
        var top = yBounds.first
        var bottom = yBounds.second
        if (bottom < top || bottom - top + 1 < 6) return null

        // Trim 1px YUV ringing gray seam on top/bottom border when adjacent inner row jumps sharply.
        if (top > 0 && bottom - top >= 8 &&
            rowAvgMaxChannel(pixels, width, top) <= SEAM_MAX_AVG_LUMA &&
            rowAvgMaxChannel(pixels, width, top + 1) >= SEAM_NEXT_MIN_AVG_LUMA
        ) {
            top += 1
        }
        if (bottom < height - 1 && bottom - top >= 8 &&
            rowAvgMaxChannel(pixels, width, bottom) <= SEAM_MAX_AVG_LUMA &&
            rowAvgMaxChannel(pixels, width, bottom - 1) >= SEAM_NEXT_MIN_AVG_LUMA
        ) {
            bottom -= 1
        }

        val bandHeight = bottom - top + 1
        val yBandGuard = if (bandHeight >= 40) bandHeight / 40 else 0
        val colTop = top + yBandGuard
        val colBottom = (bottom - yBandGuard).coerceAtLeast(colTop)
        val colScanHeight = (colBottom - colTop + 1).coerceAtLeast(1)
        val colActiveThreshold = max(3, (colScanHeight * MIN_ACTIVE_FRACTION).toInt())
        val colRunThreshold = max(4, colScanHeight / 40)

        val activeCols = IntArray(width)
        var activeColCount = 0
        for (x in 0 until width) {
            if (isColContent(pixels, width, x, colTop, colBottom, colActiveThreshold, colRunThreshold)) {
                activeCols[activeColCount++] = x
            }
        }
        val xBounds = selectPrimarySpanBounds(activeCols, activeColCount, width) ?: return null
        var left = xBounds.first
        var right = xBounds.second
        if (right < left || right - left + 1 < 6) return null

        if (left > 0 && right - left >= 8 &&
            colAvgMaxChannel(pixels, width, left, top, bottom) <= SEAM_MAX_AVG_LUMA &&
            colAvgMaxChannel(pixels, width, left + 1, top, bottom) >= SEAM_NEXT_MIN_AVG_LUMA
        ) {
            left += 1
        }
        if (right < width - 1 && right - left >= 8 &&
            colAvgMaxChannel(pixels, width, right, top, bottom) <= SEAM_MAX_AVG_LUMA &&
            colAvgMaxChannel(pixels, width, right - 1, top, bottom) >= SEAM_NEXT_MIN_AVG_LUMA
        ) {
            right -= 1
        }

        return ContentRect(left = left, top = top, rightExclusive = right + 1, bottomExclusive = bottom + 1)
    }

    /**
     * Computes the temporal union of per-frame content rectangles (ignoring tiny dark-fade outliers),
     * maps to display resolution, and aligns coordinates to even-pixel H.264 boundaries.
     */
    fun resolveDisplayCropBox(
        frameRects: List<ContentRect>,
        sampleWidth: Int,
        sampleHeight: Int,
        displayWidth: Int,
        displayHeight: Int,
    ): BlackBorderCropBox? {
        if (sampleWidth <= 0 || sampleHeight <= 0 ||
            displayWidth < BlackBorderCropBox.MIN_CROP_DIMENSION ||
            displayHeight < BlackBorderCropBox.MIN_CROP_DIMENSION ||
            frameRects.isEmpty()
        ) {
            return null
        }
        val sampleArea = sampleWidth.toLong() * sampleHeight.toLong()
        val maxObservedArea = frameRects.maxOf { it.area }
        val significant = if (maxObservedArea >= sampleArea / 12L) {
            frameRects.filter { it.area >= max(sampleArea / 30L, maxObservedArea / 4L) }
        } else {
            frameRects
        }
        if (significant.isEmpty()) return null

        val uLeft = significant.minOf { it.left }.coerceIn(0, sampleWidth - 1)
        val uTop = significant.minOf { it.top }.coerceIn(0, sampleHeight - 1)
        val uRight = significant.maxOf { it.rightExclusive }.coerceIn(uLeft + 1, sampleWidth)
        val uBottom = significant.maxOf { it.bottomExclusive }.coerceIn(uTop + 1, sampleHeight)

        val scaleX = displayWidth.toDouble() / sampleWidth.toDouble()
        val scaleY = displayHeight.toDouble() / sampleHeight.toDouble()

        var dLeft = (uLeft * scaleX).roundToInt().coerceIn(0, displayWidth - 2)
        var dTop = (uTop * scaleY).roundToInt().coerceIn(0, displayHeight - 2)
        var dRight = (uRight * scaleX).roundToInt().coerceIn(dLeft + 2, displayWidth)
        var dBottom = (uBottom * scaleY).roundToInt().coerceIn(dTop + 2, displayHeight)

        val evenDisplayW = displayWidth and -2
        val evenDisplayH = displayHeight and -2
        if (evenDisplayW < BlackBorderCropBox.MIN_CROP_DIMENSION || evenDisplayH < BlackBorderCropBox.MIN_CROP_DIMENSION) {
            return null
        }

        // Snap tiny <6px margins back to full edge; otherwise snap inward to even coordinates so no black fringe leaks.
        dLeft = if (dLeft < SNAP_TO_FULL_EDGE_PX) 0 else ((dLeft + 1) and -2)
        dTop = if (dTop < SNAP_TO_FULL_EDGE_PX) 0 else ((dTop + 1) and -2)
        dRight = if (displayWidth - dRight < SNAP_TO_FULL_EDGE_PX) evenDisplayW else (dRight and -2)
        dBottom = if (displayHeight - dBottom < SNAP_TO_FULL_EDGE_PX) evenDisplayH else (dBottom and -2)

        if (dRight - dLeft < BlackBorderCropBox.MIN_CROP_DIMENSION) {
            val mid = ((dLeft + dRight) / 2) and -2
            dLeft = (mid - BlackBorderCropBox.MIN_CROP_DIMENSION / 2).coerceAtLeast(0) and -2
            dRight = min(evenDisplayW, dLeft + BlackBorderCropBox.MIN_CROP_DIMENSION)
            dLeft = (dRight - BlackBorderCropBox.MIN_CROP_DIMENSION).coerceAtLeast(0)
        }
        if (dBottom - dTop < BlackBorderCropBox.MIN_CROP_DIMENSION) {
            val mid = ((dTop + dBottom) / 2) and -2
            dTop = (mid - BlackBorderCropBox.MIN_CROP_DIMENSION / 2).coerceAtLeast(0) and -2
            dBottom = min(evenDisplayH, dTop + BlackBorderCropBox.MIN_CROP_DIMENSION)
            dTop = (dBottom - BlackBorderCropBox.MIN_CROP_DIMENSION).coerceAtLeast(0)
        }

        return BlackBorderCropBox(
            left = dLeft,
            top = dTop,
            rightExclusive = dRight,
            bottomExclusive = dBottom,
            sourceWidth = displayWidth,
            sourceHeight = displayHeight,
        )
    }

    /**
     * Formats the backup name for the original item in KEEP_BACKUP mode:
     * - [BackupNamingKind.BLACK_BORDER]: `originalName + "bak1"` (collision: `bak1 (2)`, `bak1 (3)`...)
     * - [BackupNamingKind.VIDEO_CROP]: `originalName + "bak2"`, `"bak3"`, `"bak4"`... (`attempt + 2`)
     * Inserts the `bak...` suffix before `.mp4` when an `.mp4` extension is present.
     */
    fun backupDisplayName(
        originalName: String,
        attempt: Int = 0,
        kind: BackupNamingKind = BackupNamingKind.BLACK_BORDER,
    ): String {
        val clean = originalName.trim().ifEmpty { "video" }
        val hasMp4Suffix = clean.length > 4 && clean.endsWith(".mp4", ignoreCase = true)
        val stem = if (hasMp4Suffix) clean.dropLast(4) else clean
        val ext = if (hasMp4Suffix) clean.takeLast(4) else ""
        val suffix = when (kind) {
            BackupNamingKind.BLACK_BORDER ->
                if (attempt <= 0) "bak1$ext" else "bak1 (${attempt + 1})$ext"
            BackupNamingKind.VIDEO_CROP ->
                "bak${attempt.coerceAtLeast(0) + 2}$ext"
        }
        val suffixBytes = suffix.toByteArray(Charsets.UTF_8).size
        val maxStemBytes = (LibraryLimits.MAX_NAME_UTF8_BYTES - suffixBytes).coerceAtLeast(1)
        val boundedStem = trimUtf8Prefix(stem, maxStemBytes).trimEnd().ifEmpty { "v" }
        return LibraryNames.validate(boundedStem + suffix)
    }

    /**
     * Extracts `N` (>= 2) if [existingName] is a video-crop backup of [originalName] (`<stem>bak<N><ext>`).
     */
    fun extractVideoCropBakNumber(existingName: String, originalName: String): Int? {
        val cleanOrig = originalName.trim().ifEmpty { "video" }
        val origHasMp4 = cleanOrig.length > 4 && cleanOrig.endsWith(".mp4", ignoreCase = true)
        val origStem = (if (origHasMp4) cleanOrig.dropLast(4) else cleanOrig).trimEnd().ifEmpty { "v" }

        val cleanExisting = existingName.trim()
        val existHasMp4 = cleanExisting.length > 4 && cleanExisting.endsWith(".mp4", ignoreCase = true)
        if (origHasMp4 != existHasMp4) return null
        val existStem = if (existHasMp4) cleanExisting.dropLast(4) else cleanExisting
        if (!existStem.startsWith(origStem, ignoreCase = true)) return null
        val tail = existStem.substring(origStem.length)
        if (!tail.startsWith("bak", ignoreCase = true)) return null
        val numStr = tail.substring(3)
        if (numStr.isEmpty() || !numStr.all { it in '0'..'9' }) return null
        val parsed = numStr.toIntOrNull() ?: return null
        return parsed.takeIf { it >= 2 }
    }

    private fun trimUtf8Prefix(text: String, maxBytes: Int): String {
        if (text.toByteArray(Charsets.UTF_8).size <= maxBytes) return text
        val sb = StringBuilder()
        var used = 0
        var i = 0
        while (i < text.length) {
            val cp = Character.codePointAt(text, i)
            val chars = Character.charCount(cp)
            val piece = text.substring(i, i + chars)
            val pieceBytes = piece.toByteArray(Charsets.UTF_8).size
            if (used + pieceBytes > maxBytes) break
            sb.append(piece)
            used += pieceBytes
            i += chars
        }
        return sb.toString()
    }

    private fun isPixelNonBlack(argb: Int): Boolean {
        val r = (argb ushr 16) and 0xFF
        val g = (argb ushr 8) and 0xFF
        val b = argb and 0xFF
        val maxCh = max(r, max(g, b))
        return maxCh > BLACK_CHANNEL_THRESHOLD || (r + g + b) > BLACK_SUM_THRESHOLD
    }

    private fun pixelMaxChannel(argb: Int): Int {
        val r = (argb ushr 16) and 0xFF
        val g = (argb ushr 8) and 0xFF
        val b = argb and 0xFF
        return max(r, max(g, b))
    }

    /**
     * Groups active row/column indices into contiguous spans (merging small internal dark shadow gaps)
     * and discards thin floating system-UI islands (e.g., OEM smart sidebar handles or gesture bars)
     * separated from the main video body by wide pure-black borders.
     */
    private fun selectPrimarySpanBounds(
        activeIndices: IntArray,
        count: Int,
        axisLength: Int,
    ): Pair<Int, Int>? {
        if (count <= 0) return null
        val mergeGap = max(4, axisLength / 45)
        val starts = IntArray(count)
        val ends = IntArray(count)
        var spanCount = 0
        for (i in 0 until count) {
            val idx = activeIndices[i]
            if (spanCount == 0 || idx - ends[spanCount - 1] > mergeGap) {
                starts[spanCount] = idx
                ends[spanCount] = idx
                spanCount++
            } else {
                ends[spanCount - 1] = idx
            }
        }
        if (spanCount == 1) return starts[0] to ends[0]

        var primaryIdx = 0
        var primaryLen = ends[0] - starts[0] + 1
        for (i in 1 until spanCount) {
            val len = ends[i] - starts[i] + 1
            if (len > primaryLen) {
                primaryLen = len
                primaryIdx = i
            }
        }

        val maxChromeThickness = max(14, axisLength / 18)
        val edgeZone = max(10, axisLength * 8 / 100)
        var keepMin = starts[primaryIdx]
        var keepMax = ends[primaryIdx]
        for (i in 0 until spanCount) {
            if (i == primaryIdx) continue
            val s = starts[i]
            val e = ends[i]
            val len = e - s + 1
            val nearOuterEdge = s <= edgeZone || e >= axisLength - 1 - edgeZone
            val isThinFloatingChrome = len <= maxChromeThickness || (nearOuterEdge && len * 5 < primaryLen)
            if (!isThinFloatingChrome) {
                if (s < keepMin) keepMin = s
                if (e > keepMax) keepMax = e
            }
        }
        return keepMin to keepMax
    }

    private fun isRowContent(
        pixels: IntArray,
        width: Int,
        y: Int,
        xStart: Int,
        xEndExclusive: Int,
        activeThreshold: Int,
        runThreshold: Int,
    ): Boolean {
        val offset = y * width
        var active = 0
        var brightRun = 0
        for (x in xStart until xEndExclusive) {
            val px = pixels[offset + x]
            if (isPixelNonBlack(px)) {
                active++
                if (active >= activeThreshold) return true
            }
            if (pixelMaxChannel(px) > BRIGHT_RUN_CHANNEL_THRESHOLD) {
                brightRun++
                if (brightRun >= runThreshold) return true
            } else {
                brightRun = 0
            }
        }
        return false
    }

    private fun isColContent(
        pixels: IntArray,
        width: Int,
        x: Int,
        top: Int,
        bottom: Int,
        activeThreshold: Int,
        runThreshold: Int,
    ): Boolean {
        var active = 0
        var brightRun = 0
        for (y in top..bottom) {
            val px = pixels[y * width + x]
            if (isPixelNonBlack(px)) {
                active++
                if (active >= activeThreshold) return true
            }
            if (pixelMaxChannel(px) > BRIGHT_RUN_CHANNEL_THRESHOLD) {
                brightRun++
                if (brightRun >= runThreshold) return true
            } else {
                brightRun = 0
            }
        }
        return false
    }

    private fun rowAvgMaxChannel(pixels: IntArray, width: Int, y: Int): Int {
        val offset = y * width
        var sum = 0L
        for (x in 0 until width) sum += pixelMaxChannel(pixels[offset + x])
        return (sum / width).toInt()
    }

    private fun colAvgMaxChannel(pixels: IntArray, width: Int, x: Int, top: Int, bottom: Int): Int {
        val count = (bottom - top + 1).coerceAtLeast(1)
        var sum = 0L
        for (y in top..bottom) sum += pixelMaxChannel(pixels[y * width + x])
        return (sum / count).toInt()
    }
}
