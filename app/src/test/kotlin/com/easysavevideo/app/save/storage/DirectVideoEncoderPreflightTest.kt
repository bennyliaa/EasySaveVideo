package com.easysavevideo.app.save.storage

import com.easysavevideo.app.media.transform.*
import org.junit.Assert.*
import org.junit.Test

/** B2 (a) H.264 encoder preflight unit tests; no native MediaCodec instantiation. */
class DirectVideoEncoderPreflightTest {
    private fun spec(width: Int, height: Int) = TransformerOutputSpec(
        width = width, height = height, frameRate = 30, durationUs = 100_000,
        durationToleranceUs = 35_000, audioPrimingToleranceUs = 0, expectedVideoFrames = 3,
        audio = null, maxBytes = 1024 * 1024, requiredFreeBytes = 1024 * 1024,
        videoBitrate = 256_000, audioBitrate = 0,
    )

    private fun installCapability(owner: NormalizationAttemptOwner, capability: DirectVideoEncoderCapability) {
        val field = NormalizationAttemptOwner::class.java.getDeclaredField("videoEncoderCapability").apply { isAccessible = true }
        field.set(owner, capability)
    }

    private fun expectPreflightReject(width: Int, height: Int, capability: DirectVideoEncoderCapability) {
        val opId = OwnedDirectTechnicalDiagnostics.begin()
        var ended = false
        try {
            val fx = OwnedTranscodeTestFixture()
            fx.f.context = fx.f.context.copy(operationId = opId)
            fx.run { h, _ ->
                installCapability(h.f.attempts, capability)
                val attempt = h.prepare()
                try {
                    val failure = assertThrows(TransformerFailure::class.java) {
                        h.f.attempts.checkDirectVideoEncoderCapability(attempt, spec(width, height))
                    }
                    assertEquals(TransformerError.UNSUPPORTED_PROFILE, failure.code)
                } finally {
                    attempt.close()
                }
                val snap = OwnedDirectTechnicalDiagnostics.end(opId).also { ended = true }
                assertTrue(snap.events.none { it.event == OwnedDirectTechnicalDiagnostics.Event.CODEC_CREATED })
                assertFalse(h.f.attempts.releaseUnconfirmed())
            }
        } finally {
            if (!ended) OwnedDirectTechnicalDiagnostics.end(opId)
        }
    }

    @Test fun supportedOutputPassesPreflightCheck() = OwnedTranscodeTestFixture().run { h, _ ->
        installCapability(h.f.attempts, DirectVideoEncoderCapability { it.width >= 128 && it.height >= 96 })
        val attempt = h.prepare()
        try {
            h.f.attempts.checkDirectVideoEncoderCapability(attempt, spec(320, 240))
        } finally {
            attempt.close()
        }
        assertFalse(h.f.attempts.releaseUnconfirmed())
    }

    @Test fun widthBelowMinimumRejectsAndReleasesReservations() {
        expectPreflightReject(64, 240, DirectVideoEncoderCapability { it.width >= 128 && it.height >= 96 })
    }

    @Test fun heightBelowMinimumRejectsAndReleasesReservations() {
        expectPreflightReject(128, 64, DirectVideoEncoderCapability { it.width >= 128 && it.height >= 96 })
    }

    @Test fun absentH264EncoderRejectsAndReleasesReservations() {
        expectPreflightReject(320, 240, DirectVideoEncoderCapability { false })
    }

    @Test fun capabilityQueryExceptionFailsClosedWithoutLeakingReservations() {
        assertFalse(AndroidDirectVideoEncoderCapability.supportsVideoOutput(spec(64, 64)))
        expectPreflightReject(320, 240, DirectVideoEncoderCapability { throw IllegalStateException("QUERY_FAILED") })
    }
}
