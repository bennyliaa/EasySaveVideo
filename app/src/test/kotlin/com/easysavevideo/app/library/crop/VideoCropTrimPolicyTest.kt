package com.easysavevideo.app.library.crop

import com.easysavevideo.library.MediaReadRef
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class VideoCropTrimPolicyTest {
    private val appRoot = listOf(File("."), File("app")).first { File(it, "src/main/kotlin").isDirectory }

    @Test
    fun defaultSessionEnablesAutoRemoveBlackBordersAndStartsFullFrame() {
        val state = VideoCropTrimSessionState(
            sessionToken = "t1",
            sourceRef = MediaReadRef("item-1", 1L, 1L),
            displayName = "Demo",
        )
        assertTrue(state.autoRemoveBlackBorders)
        assertEquals(CropNormalizedRect.FULL, state.cropRect)
        assertEquals(CropAspectPreset.FULL, state.aspectPreset)
    }

    @Test
    fun aspectPresetsAndEightHandleDragsRespectBoundsAndAspectRatios() {
        // Portrait 864x1920 video -> 16:9 centered box should have width=864, height=486
        val rect16x9 = VideoCropTrimPolicy.presetCropRect(CropAspectPreset.RATIO_16_9, 864, 1920)
        val px16x9 = VideoCropTrimPolicy.toPixelCropBox(rect16x9, 864, 1920)
        assertEquals(864, px16x9.cropWidth)
        assertEquals(486, px16x9.cropHeight)

        // Move downward stays within [0, 1] without changing crop dimensions
        val moved = VideoCropTrimPolicy.dragCropRect(
            rect = rect16x9,
            handle = CropDragHandle.MOVE,
            dxNorm = 0.0,
            dyNorm = 0.20,
            displayWidth = 864,
            displayHeight = 1920,
        )
        val pxMoved = VideoCropTrimPolicy.toPixelCropBox(moved, 864, 1920)
        assertEquals(864, pxMoved.cropWidth)
        assertTrue(kotlin.math.abs(pxMoved.cropHeight - 486) <= 2)
        assertTrue(pxMoved.top > px16x9.top)

        // Corner drag with locked 1:1 ratio preserves square pixel aspect
        val sq = VideoCropTrimPolicy.presetCropRect(CropAspectPreset.RATIO_1_1, 864, 1920)
        val sqShrunk = VideoCropTrimPolicy.dragCropRect(
            rect = sq,
            handle = CropDragHandle.BOTTOM_RIGHT,
            dxNorm = -0.25,
            dyNorm = -0.25,
            displayWidth = 864,
            displayHeight = 1920,
            lockedAspectRatio = 1.0,
        )
        val sqPx = VideoCropTrimPolicy.toPixelCropBox(sqShrunk, 864, 1920)
        assertTrue(kotlin.math.abs(sqPx.cropWidth - sqPx.cropHeight) <= 2)

        // Narrow crop box (width = 0.45) with large touch tolerance (tolX = 0.28) still preserves center MOVE zone!
        val narrow = CropNormalizedRect(0.0, 0.25, 0.45, 0.75)
        assertEquals(CropDragHandle.MOVE, VideoCropTrimPolicy.hitTestCropHandle(narrow, 0.225, 0.50, 0.28, 0.12))
        assertEquals(CropDragHandle.RIGHT, VideoCropTrimPolicy.hitTestCropHandle(narrow, 0.45, 0.50, 0.28, 0.12))
    }

    @Test
    fun multiSegmentSplitAddReorderDeleteAndSamplingStayInsideKeptIntervals() {
        val initial = VideoCropTrimPolicy.initialSegments(10_000L)
        assertTrue(VideoCropTrimPolicy.isFullUntrimmedSingleSegment(initial, 10_000L))

        val trimmedOne = listOf(VideoCropTrimPolicy.updateSegmentBounds(initial.single(), 1_000L, 4_000L, 10_000L))
        assertFalse(VideoCropTrimPolicy.isFullUntrimmedSingleSegment(trimmedOne, 10_000L))

        val (twoSegs, selIdx) = VideoCropTrimPolicy.splitSegmentAt(trimmedOne, 0, 2_500L, 2L, 10_000L)
        assertEquals(2, twoSegs.size)
        assertEquals(1, selIdx)
        assertEquals(1_000L to 2_500L, twoSegs[0].startMs to twoSegs[0].endMs)
        assertEquals(2_500L to 4_000L, twoSegs[1].startMs to twoSegs[1].endMs)

        val (threeSegs, addedIdx) = VideoCropTrimPolicy.addSegment(twoSegs, 3L, 10_000L)
        assertEquals(3, threeSegs.size)
        assertEquals(2, addedIdx)
        assertEquals(4_000L to 10_000L, threeSegs[2].startMs to threeSegs[2].endMs)

        // Remove middle segment -> [1000..2500] and [4000..10000]
        val (keptTwo, _) = VideoCropTrimPolicy.removeSegment(threeSegs, 1)
        assertEquals(2, keptTwo.size)

        // Sampled timestamps for auto black-border detection must all fall inside kept segments (never in 2500..4000!)
        val samplesUs = VideoCropTrimPolicy.sampleTimestampsInSegmentsUs(keptTwo, maxSamples = 10)
        assertTrue(samplesUs.isNotEmpty())
        for (tsUs in samplesUs) {
            val ms = tsUs / 1_000L
            assertTrue("Unexpected timestamp $ms ms outside kept segments", ms in 1_000L..2_500L || ms in 4_000L..10_000L)
        }
    }

    @Test
    fun eachSegmentRetainsIndependentCropRectWhileInheritingFromActiveTemplate() {
        val leftCrop = CropNormalizedRect(0.14, 0.12, 0.58, 1.0)
        val rightCrop = CropNormalizedRect(0.50, 0.12, 0.94, 1.0)
        val seg1 = TrimSegmentSpec(
            id = 1L,
            startMs = 5_900L,
            endMs = 8_200L,
            cropRect = leftCrop,
            aspectPreset = CropAspectPreset.FREE,
        )
        val (withSeg2, idx2) = VideoCropTrimPolicy.addSegment(listOf(seg1), nextId = 2L, totalDurationMs = 20_459L, templateIndex = 0)
        assertEquals(1, idx2)
        // Newly added segment starts by inheriting segment 1's crop
        assertEquals(leftCrop, withSeg2[1].cropRect)

        // Moving segment 2's crop to the right must NOT overwrite segment 1's left crop
        val updatedSeg2 = withSeg2[1].copy(startMs = 17_700L, endMs = 20_459L, cropRect = rightCrop)
        val finalSegments = listOf(withSeg2[0], updatedSeg2)
        val box1 = VideoCropTrimPolicy.toPixelCropBox(finalSegments[0].cropRect, 864, 656)
        val box2 = VideoCropTrimPolicy.toPixelCropBox(finalSegments[1].cropRect, 864, 656)
        assertTrue("Segment 1 must crop left half", box1.left in 110..130 && box1.rightExclusive in 490..510)
        assertTrue("Segment 2 must crop right half", box2.left in 420..440 && box2.rightExclusive in 800..820)

        val (canvasW, canvasH) = VideoCropTrimPolicy.resolveSequenceCanvasSize(listOf(box1, box2))
        assertEquals(maxOf(box1.cropWidth, box2.cropWidth) and -2, canvasW)
        assertEquals(maxOf(box1.cropHeight, box2.cropHeight) and -2, canvasH)
    }

    @Test
    fun autoBlackBorderIntersectionStaysStrictlyWithinManualCropBox() {
        val manual = BlackBorderCropBox(
            left = 60,
            top = 200,
            rightExclusive = 800,
            bottomExclusive = 1700,
            sourceWidth = 864,
            sourceHeight = 1920,
        )
        // Suppose inside the 740x1500 manual crop region, top 180px and bottom 180px are black bars
        val inner = BlackBorderCropBox(
            left = 0,
            top = 180,
            rightExclusive = 740,
            bottomExclusive = 1320,
            sourceWidth = 740,
            sourceHeight = 1500,
        )
        val combined = VideoCropTrimPolicy.intersectAutoBlackBorderCrop(manual, inner)
        assertEquals(60, combined.left)
        assertEquals(800, combined.rightExclusive)
        assertEquals(380, combined.top)
        assertEquals(1520, combined.bottomExclusive)
    }

    @Test
    fun selectionBarPlacesCropRightOfTrimBarsRemovesShareAndRetiresAdvancedRecording() {
        val parts = File(appRoot, "src/main/kotlin/com/easysavevideo/app/library/LibraryV5Parts.kt").readText()
        val barSection = parts.substringAfter("internal fun LibrarySelectionBar(").substringBefore("private fun LibraryBarAction(")
        val trimIdx = barSection.indexOf("R.string.lib_action_trim_black_borders")
        val cropIdx = barSection.indexOf("R.string.lib_action_crop_video")
        val moveIdx = barSection.indexOf("R.string.lib5_action_move")
        assertTrue("Trim Bars button must exist", trimIdx > 0)
        assertTrue("Crop button must appear immediately to the right of Trim Bars", cropIdx > trimIdx && cropIdx < moveIdx)
        assertTrue("Crop button must require single selection (count == 1)", barSection.contains("interactive && count == 1 && cropVideoEnabled"))
        assertFalse("Share button must be removed from LibrarySelectionBar", barSection.contains("R.string.lib5_action_share"))

        val main = File(appRoot, "src/main/kotlin/com/easysavevideo/app/MainActivity.kt").readText()
        val recordSection = main.substringAfter("else if (route == EsvDestination.RECORD) RecordingScreen(")
            .substringBefore("else if (route == EsvDestination.TASKS)")
        assertTrue(recordSection.contains("initialSelectionMode = RecordingSelectionMode.BASIC"))
        assertTrue(recordSection.contains("onSelectionModeChange = { recordingSelectionMode = RecordingSelectionMode.BASIC }"))
        val recScreen = File(appRoot, "src/main/kotlin/com/easysavevideo/app/recording/RecordingScreen.kt").readText()
        assertTrue(recScreen.contains("val advancedModesAvailable = false"))
    }
}
