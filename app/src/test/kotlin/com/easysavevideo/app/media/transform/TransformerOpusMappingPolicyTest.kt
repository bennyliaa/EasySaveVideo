package com.easysavevideo.app.media.transform

import androidx.media3.common.C
import androidx.media3.common.MimeTypes
import com.easysavevideo.app.save.conversion.WebmTrackTransport
import com.easysavevideo.app.save.conversion.WebmTransportFacts
import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** B2 Commit 2 unit tests: CodecDelay + pre_skip cross-check and PCM tail framing boundaries. */
@androidx.annotation.OptIn(markerClass = [androidx.media3.common.util.UnstableApi::class])
class TransformerOpusMappingPolicyTest {
    private fun opusHead(channels: Int, preSkip: Int): ByteArray =
        ByteBuffer.allocate(19).order(ByteOrder.LITTLE_ENDIAN)
            .put("OpusHead".toByteArray(Charsets.US_ASCII))
            .put(1.toByte())
            .put(channels.toByte())
            .putShort(preSkip.toShort())
            .putInt(48_000)
            .putShort(0.toShort())
            .put(0.toByte())
            .array()

    private fun nativeLong(value: Long): ByteArray =
        ByteBuffer.allocate(8).order(ByteOrder.nativeOrder()).putLong(value).array()

    private fun facts(
        channels: Int,
        preSkip: Int,
        codecDelayNs: Long,
        seekPrerollNs: Long = 80_000_000L,
    ): WebmTransportFacts {
        val video = WebmTrackTransport(
            trackNumber = 1, trackType = C.TRACK_TYPE_VIDEO, mimeType = MimeTypes.VIDEO_VP8,
            width = 320, height = 240, sampleRate = -1, channelCount = -1,
            initializationData = emptyList(), sourceSampleCallbacks = 60,
            firstSourceTimestampUs = 0, lastSourceTimestampUs = 1_966_667,
            supplementalBytes = 0, declaredDefaultDurationNs = 33_333_333L,
        )
        val audio = WebmTrackTransport(
            trackNumber = 2, trackType = C.TRACK_TYPE_AUDIO, mimeType = MimeTypes.AUDIO_OPUS,
            width = -1, height = -1, sampleRate = 48_000, channelCount = channels,
            initializationData = listOf(opusHead(channels, preSkip), nativeLong(codecDelayNs), nativeLong(seekPrerollNs)),
            sourceSampleCallbacks = 100, firstSourceTimestampUs = 0, lastSourceTimestampUs = 1_980_000,
            supplementalBytes = 12, declaredDefaultDurationNs = null,
        )
        return WebmTransportFacts(
            inputExtent = 4096, declaredContainerDurationUs = 2_000_000, tracks = listOf(video, audio),
            maximumPhysicalMasterDepth = 3, outstandingMastersAtEof = 0, actualUnknownEndCallbacks = 0,
            checkedHeaders = 10, delegatedPayloads = 160, demuxerDurationUs = 2_000_000, timecodeScaleNs = 1_000_000,
        )
    }

    @Test fun consistentCodecDelayAndPreSkipAcceptsMonoAndStereoWithVerifiedMapping() {
        for (channels in listOf(1, 2)) {
            val spec = TransformerOpusSourceSpec.fromTransport(facts(channels, preSkip = 312, codecDelayNs = 6_500_000L))
            assertEquals(channels, spec.channels)
            assertEquals(312L, spec.headFrames)
            assertEquals(6_500L, spec.codecDelayUs)
            assertEquals(80_000L, spec.seekPrerollUs)
            assertEquals(TransformerOpusHeadMapping.VERIFIED_CODEC_DELAY_ONCE_ZERO_PCM_ORIGIN, spec.headMapping)
        }
    }

    @Test fun mismatchedCodecDelayAndPreSkipRejectsClosed() {
        val err1 = assertThrows(TransformerFailure::class.java) {
            TransformerOpusSourceSpec.fromTransport(facts(channels = 2, preSkip = 0, codecDelayNs = 6_500_000L))
        }
        assertEquals(TransformerError.UNSUPPORTED_PROFILE, err1.code)

        val err2 = assertThrows(TransformerFailure::class.java) {
            TransformerOpusSourceSpec.fromTransport(facts(channels = 2, preSkip = 312, codecDelayNs = 0L))
        }
        assertEquals(TransformerError.UNSUPPORTED_PROFILE, err2.code)
    }

    @Test fun absentCodecDelayAndZeroPreSkipAcceptsZeroDeclaredDelay() {
        val spec = TransformerOpusSourceSpec.fromTransport(facts(channels = 2, preSkip = 0, codecDelayNs = 0L))
        assertEquals(0L, spec.headFrames)
        assertEquals(0L, spec.codecDelayUs)
        assertEquals(TransformerOpusHeadMapping.VERIFIED_CODEC_DELAY_ONCE_ZERO_PCM_ORIGIN, spec.headMapping)
    }

    @Test fun invalidOrExcessiveCodecDelayRejectsClosed() {
        for (badNs in listOf(-1L, 1_000L, MAX_OPUS_BOUNDARY_NS + 1)) {
            val failure = assertThrows(TransformerFailure::class.java) {
                TransformerOpusSourceSpec.fromTransport(facts(channels = 2, preSkip = 0, codecDelayNs = badNs))
            }
            assertEquals(TransformerError.UNSUPPORTED_PROFILE, failure.code)
        }
    }

    @Test fun pcmTailEnforcesExactFrameBoundariesAndZeroTrimForMonoAndStereo() {
        for (channels in listOf(1, 2)) {
            val frameBytes = 2 * channels
            val tail = TransformerPcmTail(frameBytes)
            assertEquals(0, tail.frames)

            val full = ByteBuffer.allocate(MAX_OPUS_TAIL_FRAMES * frameBytes)
            tail.append(full, 0)
            assertEquals(MAX_OPUS_TAIL_FRAMES, tail.frames)

            // +1 frame past MAX_OPUS_TAIL_FRAMES must fail closed.
            val oneFrame = ByteBuffer.allocate(frameBytes)
            assertEquals(TransformerError.UNSUPPORTED_PROFILE,
                assertThrows(TransformerFailure::class.java) { tail.append(oneFrame, 0) }.code)

            // 0-frame trim is allowed.
            tail.removeTail(0)
            assertEquals(MAX_OPUS_TAIL_FRAMES, tail.frames)

            // Valid trim at exact tail count.
            tail.removeHead(MAX_OPUS_TAIL_FRAMES - 648)
            assertEquals(648, tail.frames)
            assertEquals(TransformerError.UNSUPPORTED_PROFILE,
                assertThrows(TransformerFailure::class.java) { tail.removeTail(649) }.code)
            tail.removeTail(648)
            assertEquals(0, tail.frames)
            assertEquals(TransformerError.UNSUPPORTED_PROFILE,
                assertThrows(TransformerFailure::class.java) { tail.removeHead(1) }.code)

            // Exact tail padding nanoseconds validation.
            assertEquals(648L, opusExactFrames(648L * 1_000_000_000L / 48_000L))
            assertEquals(0L, opusExactFrames(0L))
            assertEquals(TransformerError.UNSUPPORTED_PROFILE,
                assertThrows(TransformerFailure::class.java) { opusExactFrames(1L) }.code)
        }
    }

    @Test fun aacEncoderFlushPolicyOnlyAdmitsC2AndroidAacEncoderWithPositive48kAudio() {
        assertEquals(2_624, TransformerAacEncoderFlushPolicy.C2_EOS_DRAIN_FRAMES)
        for (channels in listOf(1, 2)) {
            assertEquals(
                2_624,
                TransformerAacEncoderFlushPolicy.eosDrainFrames(
                    TransformerAacEncoderFlushPolicy.C2_ANDROID_AAC_ENCODER,
                    48_000,
                    channels,
                    96_000L,
                ),
            )
        }
        assertEquals(0, TransformerAacEncoderFlushPolicy.eosDrainFrames("OMX.google.aac.encoder", 48_000, 2, 96_000L))
        assertEquals(0, TransformerAacEncoderFlushPolicy.eosDrainFrames("synthetic", 48_000, 2, 96_000L))
        assertEquals(0, TransformerAacEncoderFlushPolicy.eosDrainFrames(null, 48_000, 2, 96_000L))
        assertEquals(0, TransformerAacEncoderFlushPolicy.eosDrainFrames(TransformerAacEncoderFlushPolicy.C2_ANDROID_AAC_ENCODER, 44_100, 2, 96_000L))
        assertEquals(0, TransformerAacEncoderFlushPolicy.eosDrainFrames(TransformerAacEncoderFlushPolicy.C2_ANDROID_AAC_ENCODER, 48_000, 3, 96_000L))
        assertEquals(0, TransformerAacEncoderFlushPolicy.eosDrainFrames(TransformerAacEncoderFlushPolicy.C2_ANDROID_AAC_ENCODER, 48_000, 0, 96_000L))
        assertEquals(0, TransformerAacEncoderFlushPolicy.eosDrainFrames(TransformerAacEncoderFlushPolicy.C2_ANDROID_AAC_ENCODER, 48_000, 2, 0L))
    }

    @Test fun aacEncoderFlushBudgetGuaranteesZeroAudioLossWithinBoundaryAcrossAllFrameResidues() {
        val frameSamples = TransformerAacEncoderFlushPolicy.AAC_LC_FRAME_SAMPLES.toLong()
        val delay = TransformerAacEncoderFlushPolicy.AAC_LC_DELAY_FRAMES.toLong()
        val drain = TransformerAacEncoderFlushPolicy.C2_EOS_DRAIN_FRAMES.toLong()
        val sampleCounts = (0 until frameSamples.toInt()).map { 96_000L + it } + listOf(1L, MAX_OPUS_PCM_FRAMES)
        for (e in sampleCounts) {
            val totalFed = e + drain
            val floorPackets = totalFed / frameSamples
            val ceilPackets = (totalFed + frameSamples - 1L) / frameSamples
            for (packets in setOf(ceilPackets - 1L, floorPackets, ceilPackets)) {
                val presented = packets * frameSamples - delay
                assertTrue("e=$e packets=$packets presented=$presented", presented >= e)
                assertTrue("e=$e packets=$packets diff=${presented - e}", kotlin.math.abs(presented - e) <= 2_048L)
                assertTrue("e=$e packets=$packets max=$presented", presented in 1L..86_402_048L)
            }
        }
    }
}
