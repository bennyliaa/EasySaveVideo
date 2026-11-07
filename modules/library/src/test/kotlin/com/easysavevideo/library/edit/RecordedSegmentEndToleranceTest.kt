package com.easysavevideo.library.edit

import com.easysavevideo.library.MediaReadRef
import com.easysavevideo.library.RecordedSegmentReadRef
import org.junit.Assert.*
import org.junit.Test

/**
 * V5.1: a recorded segment's session end (last PTS + nominal 1/fps) may exceed the container's
 * declared duration (the muxer repeats the preceding interval and quantizes to its timescale).
 * Planning clamps only a small overshoot; a large one still fails explicitly.
 */
class RecordedSegmentEndToleranceTest {
    private fun recordedRequest(vararg ends: Long) = EditRequest("operation",
        ends.mapIndexed { index, end -> EditSegment(RecordedSegmentReadRef("session", "segment-$index", 1, index), 0, end) })

    /** Container facts as probed: [frames] CFR samples at [fps], declared duration [durationUs]. */
    private fun probed(segment: EditSegment, fps: Int, frames: Int, durationUs: Long) = EditFixtures.source().copy(
        ref = segment.source, durationUs = durationUs, frameRate = fps,
        frameTimeline = EditFrameTimeline(LongArray(frames) { it * 1_000_000L / fps }, durationUs))

    private fun plan(request: EditRequest, fps: Int, frames: Int, durationUs: Long) =
        EditPlanner.plan(request, request.segments.map { probed(it, fps, frames, durationUs) })

    private fun assertInvalid(block: () -> Unit) {
        try { block(); fail("expected INVALID_REQUEST") } catch (failure: EditFailure) { assertEquals(EditError.INVALID_REQUEST, failure.code) }
    }

    @Test fun anEndJustPastTheContainerDurationIsClampedAndKeepsEveryFrame() {
        // 24 fps, 48 frames, container says 2.000000 s; the session said 1 us more (alternating 41666/41667 us).
        for (end in listOf(2_000_001L, 2_000_976L, 2_041_000L, 2_041_667L)) {
            val plan = plan(recordedRequest(end, end), fps = 24, frames = 48, durationUs = 2_000_000L)
            plan.segments.forEach { segment ->
                assertEquals("end=$end", 2_000_000L, segment.executionEndUsExclusive)
                assertEquals("end=$end", 48, segment.frameCount)
                assertEquals("The request still binds idempotency", end, segment.segment.endUsExclusive)
            }
            assertEquals(96L, plan.expectation.videoFrameCount)
        }
    }

    @Test fun anEndFarPastTheContainerDurationStillFailsExplicitly() {
        // More than one frame interval (41,667 us at 24 fps) is not rounding: never clamp it.
        for (end in listOf(2_041_668L, 2_100_000L, 3_000_000L, 22_167_000L))
            assertInvalid { plan(recordedRequest(end), fps = 24, frames = 48, durationUs = 2_000_000L) }
    }

    @Test fun theToleranceIsOneFrameIntervalCappedAtFiftyMilliseconds() {
        assertEquals(41_667L, EditPlanner.recordedEndToleranceUs(24))
        assertEquals(33_334L, EditPlanner.recordedEndToleranceUs(30))
        assertEquals(EditLimits.MAX_RECORDED_END_OVERSHOOT_US, EditPlanner.recordedEndToleranceUs(15))
        // 15 fps: one interval is 66,667 us, but only 50 ms is ever admitted.
        plan(recordedRequest(2_050_000L), fps = 15, frames = 30, durationUs = 2_000_000L)
        assertInvalid { plan(recordedRequest(2_050_001L), fps = 15, frames = 30, durationUs = 2_000_000L) }
    }

    @Test fun catalogEditsKeepTheExactBound() {
        val catalog = EditRequest("operation", listOf(EditSegment(MediaReadRef("ordinary", 1, 1), 0, 2_000_001L)))
        assertInvalid { EditPlanner.plan(catalog, listOf(probed(catalog.segments.single(), 24, 48, 2_000_000L))) }
    }

    @Test fun anEndWithinTheContainerIsUnchanged() {
        val plan = plan(recordedRequest(1_500_000L), fps = 24, frames = 48, durationUs = 2_000_000L)
        assertTrue(plan.segments.single().executionEndUsExclusive <= 1_500_000L)
        assertEquals(1_500_000L, EditPlanner.plannedSegmentEndUs(recordedRequest(1_500_000L),
            recordedRequest(1_500_000L).segments.single(), probed(recordedRequest(1_500_000L).segments.single(), 24, 48, 2_000_000L)))
    }
}
