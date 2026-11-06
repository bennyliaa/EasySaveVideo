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

    @Test fun aStalledLoopCatchesUpOnlyWithinTheBoundThenFails() {
        val cadence = RegionFrameCadence(30)
        val start = 1_000_000_000L
        assertEquals(start, cadence.due(start, start)); cadence.presented()
        try { cadence.due(start + RegionFrameCadence.MAX_LAG_NS + 50_000_000L, start); fail() }
        catch (failure: RecordingFailure) { assertEquals(RecordingError.TIMESTAMP_INVALID, failure.code) }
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
        // Admission is re-checked before and after every presented tick.
        assertEquals(3, Regex("stillAllowed\\(transform\\)").findAll(pump).count())
        val session = File("src/main/kotlin/com/easysavevideo/app/recording/AndroidRecordingSession.kt").readText()
        assertTrue(session.contains("requireNotNull(regionGl).beginSegmentCadence()"))
        assertTrue(session.contains("val contentNotBeforeNs = maxOf(sourceConfirmedAtNs.get(), firstRecordingFrameUs * 1000)"))
    }
}
