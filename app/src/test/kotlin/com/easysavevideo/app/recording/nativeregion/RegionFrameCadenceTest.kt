package com.easysavevideo.app.recording.nativeregion

import com.easysavevideo.recording.RecordingError
import com.easysavevideo.recording.RecordingFailure
import java.io.File
import org.junit.Assert.*
import org.junit.Test

class RegionFrameCadenceTest {
    private fun drain(cadence: RegionFrameCadence, nowNs: Long, firstTickNs: Long): List<Long> {
        val ticks = mutableListOf<Long>()
        while (true) { val tick = cadence.due(nowNs, firstTickNs) ?: break; ticks += tick; cadence.presented() }
        return ticks
    }

    @Test fun ticksAreConstantFrameRateFromTheFirstTickAndNeverInTheFuture() {
        val cadence = RegionFrameCadence(30)
        val start = 5_000_000_000L
        assertNull(cadence.due(start - 1, start))
        val ticks = drain(cadence, start + 1_000_000_000L, start)
        assertEquals(31, ticks.size) // 0 .. 1 s inclusive
        assertEquals(start, ticks.first())
        assertEquals(start + 1_000_000_000L, ticks.last())
        // Exact 1/30 s grid, rounded per tick: no cumulative drift, deltas within 1 ns.
        ticks.zipWithNext { a, b -> assertTrue(b - a in 33_333_333L..33_333_334L) }
        assertNull(cadence.due(start + 1_000_000_000L, start))
    }

    @Test fun aStaticScreenStillProducesEveryTick() {
        val cadence = RegionFrameCadence(30)
        val start = 1_000_000_000L
        // The caller re-presents the same latched pixels; the clock alone decides each tick.
        var presented = 0
        var now = start
        repeat(91) { now += 11_111_111L; presented += drain(cadence, now, start).size } // just past 1 s
        assertEquals(31, presented)
    }

    @Test fun aSustainedLagEndsAsDeviceTooSlowNotAGapOrBacklog() {
        val cadence = RegionFrameCadence(30)
        val start = 1_000_000_000L
        assertEquals(start, cadence.due(start, start)); cadence.presented()
        try { cadence.due(start + RegionFrameCadence.MAX_LAG_NS + 50_000_000L, start); fail() }
        catch (failure: RecordingFailure) { assertEquals(RecordingError.DEVICE_TOO_SLOW, failure.code) }
    }

    @Test fun eachSegmentStartsItsOwnGrid() {
        val cadence = RegionFrameCadence(30)
        drain(cadence, 2_000_000_000L, 1_000_000_000L)
        cadence.reset()
        val resumed = 9_000_000_000L
        assertEquals(resumed, cadence.due(resumed, resumed))
    }

    @Test fun captureEncodesOnlyAtCadenceTicksAndKeepsTheContentFloor() {
        val gl = File("src/main/kotlin/com/easysavevideo/app/recording/nativeregion/RegionGlCapture.kt").readText()
        val pump = gl.substringAfter("fun pump(").substringBefore("fun observeFrame(")
        assertTrue(pump.contains("if (lastTimestampNs <= 0 || lastTimestampNs < contentNotBeforeNs) return latched"))
        assertTrue(pump.contains("eglPresentationTimeANDROID(display, output, tickNs)"))
        assertFalse(pump.contains("eglPresentationTimeANDROID(display, output, lastTimestampNs)"))
        // Admission on every latch and immediately before every presented tick.
        assertEquals(2, Regex("stillAllowed\\(transform\\)").findAll(pump).count())
        assertTrue(pump.indexOf("if (!stillAllowed(transform)) { current(parking); return true }") <
            pump.indexOf("eglPresentationTimeANDROID(display, output, tickNs)"))
        val session = File("src/main/kotlin/com/easysavevideo/app/recording/AndroidRecordingSession.kt").readText()
        assertTrue(session.contains("requireNotNull(regionGl).beginSegmentCadence()"))
        assertTrue(session.contains("val contentNotBeforeNs = maxOf(sourceConfirmedAtNs.get(), firstRecordingFrameUs * 1000)"))
    }

    @Test fun catchUpTicksAreSpacedSoTheEncoderAcquiresEach() {
        assertEquals(2L, RegionFrameCadence.CATCH_UP_SPACING_MS)
        val pump = File("src/main/kotlin/com/easysavevideo/app/recording/nativeregion/RegionGlCapture.kt").readText()
            .substringAfter("fun pump(").substringBefore("fun observeFrame(")
        // Only a second or later tick in the same loop turn waits; the first tick is presented at once.
        val spacing = pump.indexOf("if (presented > 0) try { Thread.sleep(RegionFrameCadence.CATCH_UP_SPACING_MS) }")
        assertTrue(spacing >= 0)
        assertTrue(spacing < pump.indexOf("eglSwapBuffers(display, output)"))
        assertTrue(pump.contains("while (presented < RegionFrameCadence.MAX_TICKS_PER_PUMP)"))
    }

    @Test fun regionRecordingUsesTheSingleTwentyFourFpsConstant() {
        assertEquals(24, com.easysavevideo.recording.RegionCapturePolicy.REGION_FRAME_RATE)
        val runtime = File("src/main/kotlin/com/easysavevideo/app/recording/AndroidSegmentRecordingRuntime.kt").readText()
        assertTrue(runtime.contains("RecordingProfile(recipe.encodedWidth, recipe.encodedHeight, frameRate = RegionCapturePolicy.REGION_FRAME_RATE)"))
        // Basic recording keeps the 30 fps profile default.
        assertEquals(30, com.easysavevideo.recording.RecordingProfile().frameRate)
    }

    @Test fun deviceTooSlowHasItsOwnExplicitFailureText() {
        val resource = com.easysavevideo.app.recording.recordingErrorResource(RecordingError.DEVICE_TOO_SLOW)
        assertEquals(com.easysavevideo.app.R.string.runtime_message_recording_device_too_slow, resource)
        assertNotEquals(resource, com.easysavevideo.app.recording.recordingErrorResource(RecordingError.TIMESTAMP_INVALID))
        val runtime = File("src/main/kotlin/com/easysavevideo/app/recording/AndroidSegmentRecordingRuntime.kt").readText()
        val finish = runtime.substringAfter("private fun finishCapture(").substringBefore("private fun process(")
        assertTrue(finish.contains("(outcome as? RecordingOutcome.Failed)?.error == RecordingError.DEVICE_TOO_SLOW"))
        assertTrue(finish.contains("runtimeText.get(RuntimeMessageCopy.RECORDING_DEVICE_TOO_SLOW)"))
        assertEquals(3, finish.split("tooSlowText ?:").size - 1)
        for (path in listOf("src/main/res/values/runtime_messages.xml", "src/main/res/values-zh-rCN/runtime_messages.xml"))
            assertTrue(path, File(path).readText().contains("name=\"runtime_message_recording_device_too_slow\""))
    }

    @Test fun regionCadenceDisablesEncoderInjectedRepeatsButBasicKeepsThem() {
        val selector = File("src/main/kotlin/com/easysavevideo/app/recording/CodecProfileSelector.kt").readText()
        assertTrue(selector.contains("if (encoderRepeats) setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 100_000L)"))
        assertTrue(selector.contains("fun format(encoderRepeats: Boolean = true)"))
        val session = File("src/main/kotlin/com/easysavevideo/app/recording/AndroidRecordingSession.kt").readText()
        assertTrue(session.contains("video.format(encoderRepeats = descriptor.regionCaptureRecipe == null)"))
    }
}
