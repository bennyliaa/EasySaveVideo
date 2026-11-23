package com.easysavevideo.app.validation

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.Metadata
import androidx.media3.common.MimeTypes
import androidx.media3.container.OpusUtil
import androidx.media3.muxer.BufferInfo
import androidx.media3.muxer.Mp4Muxer
import androidx.media3.muxer.Muxer
import androidx.media3.muxer.SeekableMuxerOutput
import androidx.media3.transformer.Composition
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.transformer.EncoderSelector
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.TransformationRequest
import androidx.media3.transformer.Transformer
import com.easysavevideo.app.media.verification.AndroidAvcAacOutputInspection
import com.easysavevideo.app.media.verification.AvcAacAudioDecodeLedger
import com.easysavevideo.app.media.verification.AvcAacAudioProfile
import com.easysavevideo.app.media.verification.AvcAacEncodedSample
import com.easysavevideo.app.media.verification.AvcAacIndependentAudioExpectation
import com.easysavevideo.app.media.verification.AvcAacMp4Probe
import com.easysavevideo.app.media.verification.AvcAacNativeAudioMapping
import com.easysavevideo.app.media.verification.AvcAacNativeResources
import com.easysavevideo.app.media.verification.AvcAacOutputExpectation
import com.easysavevideo.app.media.verification.AvcAacSampleLedger
import com.easysavevideo.app.media.verification.AvcAacVerificationFailure
import com.easysavevideo.app.media.verification.BorrowedAvcAacRead
import com.easysavevideo.app.media.verification.requireIndependentAacMatches
import com.google.common.collect.ImmutableList
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.PI
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * B2 commit 1, measurement only (debug androidTest). Decodes the Opus track of an owned fixture with
 * the platform MediaExtractor + MediaCodec, independently of Media3, so the native pre-skip / end
 * trimming behaviour can be compared with the fixture's known PCM frames and reference PCM hash.
 * Also generates one owned synthetic VP8+Opus stereo WebM inside the app-private case directory.
 * No production class is changed and nothing here grants acceptance authority.
 */
internal object OpusPlatformMeasurement {
    private const val TIMEOUT_US = 10_000L

    fun decodeOpus(file: File, knownFrames: Long = -1, capture: ShortArray? = null): JSONObject {
        val row = JSONObject()
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(file.path)
            val formats = (0 until extractor.trackCount).map { extractor.getTrackFormat(it) }
            row.put("track_mimes", JSONArray(formats.map { it.getString(MediaFormat.KEY_MIME) }))
            val audioIndex = formats.indexOfFirst { it.getString(MediaFormat.KEY_MIME) == MediaFormat.MIMETYPE_AUDIO_OPUS }
            check(audioIndex >= 0) { "NO_OPUS_TRACK" }
            val format = formats[audioIndex]
            val channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            row.put("channels", channels).put("sample_rate", format.getInteger(MediaFormat.KEY_SAMPLE_RATE))
            val csd = (0..2).map { if (format.containsKey("csd-$it")) format.getByteBuffer("csd-$it")!!.duplicate() else null }
            row.put("csd_sizes", JSONArray(csd.map { it?.remaining() ?: -1 }))
            csd[0]?.let { head ->
                if (head.remaining() >= 19) {
                    val bytes = ByteArray(head.remaining()).also { head.duplicate().get(it) }
                    row.put("opushead_pre_skip", (bytes[10].toInt() and 255) or ((bytes[11].toInt() and 255) shl 8))
                }
            }
            csd[1]?.takeIf { it.remaining() == 8 }?.let { row.put("csd1_codec_delay_ns", it.duplicate().order(ByteOrder.nativeOrder()).long) }
            csd[2]?.takeIf { it.remaining() == 8 }?.let { row.put("csd2_seek_preroll_ns", it.duplicate().order(ByteOrder.nativeOrder()).long) }
            extractor.selectTrack(audioIndex)
            val name = MediaCodecList(MediaCodecList.REGULAR_CODECS).findDecoderForFormat(format)
            row.put("decoder", name ?: "NONE")
            check(name != null) { "NO_PLATFORM_OPUS_DECODER" }
            val codec = MediaCodec.createByCodecName(name)
            val digest = MessageDigest.getInstance("SHA-256")
            // Hash of the first knownFrames PCM frames only: tells whether the head matches and only the tail differs.
            val prefix = MessageDigest.getInstance("SHA-256"); var prefixFrames = 0L
            var inputSamples = 0; var firstInputUs = Long.MIN_VALUE; var lastInputUs = Long.MIN_VALUE
            var outputFrames = 0L; var firstOutputUs = Long.MIN_VALUE; var lastOutputUs = Long.MIN_VALUE
            var lastOutputFrames = 0L; var pcmEncoding = 2
            try {
                codec.configure(format, null, null, 0)
                codec.start()
                val info = MediaCodec.BufferInfo()
                var inputDone = false; var outputDone = false
                while (!outputDone) {
                    if (!inputDone) {
                        val index = codec.dequeueInputBuffer(TIMEOUT_US)
                        if (index >= 0) {
                            val buffer = codec.getInputBuffer(index)!!
                            val size = extractor.readSampleData(buffer, 0)
                            if (size < 0) {
                                codec.queueInputBuffer(index, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM); inputDone = true
                            } else {
                                val time = extractor.sampleTime
                                if (firstInputUs == Long.MIN_VALUE) firstInputUs = time
                                lastInputUs = time; inputSamples++
                                codec.queueInputBuffer(index, 0, size, time, 0); extractor.advance()
                            }
                        }
                    }
                    val out = codec.dequeueOutputBuffer(info, TIMEOUT_US)
                    if (out == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        val changed = codec.outputFormat
                        if (changed.containsKey(MediaFormat.KEY_PCM_ENCODING)) pcmEncoding = changed.getInteger(MediaFormat.KEY_PCM_ENCODING)
                    } else if (out >= 0) {
                        if (info.size > 0) {
                            val bytes = ByteArray(info.size)
                            codec.getOutputBuffer(out)!!.apply { position(info.offset); limit(info.offset + info.size) }.get(bytes)
                            digest.update(bytes)
                            if (knownFrames > 0 && prefixFrames < knownFrames) {
                                val take = minOf(bytes.size.toLong() / (2L * channels), knownFrames - prefixFrames)
                                prefix.update(bytes, 0, (take * 2 * channels).toInt()); prefixFrames += take
                            }
                            val frames = info.size.toLong() / (2L * channels)
                            if (capture != null) {
                                val shorts = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                                for (k in 0 until frames.toInt()) {
                                    val at = outputFrames + k; if (at >= capture.size) break
                                    capture[at.toInt()] = shorts.get(k * channels)
                                }
                            }
                            if (firstOutputUs == Long.MIN_VALUE) firstOutputUs = info.presentationTimeUs
                            lastOutputUs = info.presentationTimeUs; lastOutputFrames = frames
                            outputFrames += frames
                        }
                        codec.releaseOutputBuffer(out, false)
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outputDone = true
                    }
                }
            } finally {
                try { codec.stop() } catch (_: Throwable) { }
                codec.release()
            }
            row.put("pcm_encoding", pcmEncoding).put("input_samples", inputSamples)
                .put("first_input_us", firstInputUs).put("last_input_us", lastInputUs)
                .put("output_frames", outputFrames).put("first_output_us", firstOutputUs)
                .put("last_output_us", lastOutputUs).put("last_output_frames", lastOutputFrames)
                .put("output_end_us", if (lastOutputUs == Long.MIN_VALUE) -1 else lastOutputUs + lastOutputFrames * 1_000_000L / 48_000)
                .put("pcm_sha256", digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) })
                .put("pcm_prefix_frames", prefixFrames)
                .put("pcm_prefix_sha256", prefix.digest().joinToString("") { "%02x".format(it.toInt() and 255) })
        } finally {
            extractor.release()
        }
        return row
    }

    /**
     * Owned synthetic sample: VP8 320x240 at 30 fps with a moving luma ramp, and stereo Opus at 48 kHz
     * (stereo linear chirp 200->2000 Hz over the whole duration, right channel inverted, PCM16; a chirp has a
     * single correlation peak, unlike a pure tone). Written with MediaMuxer(WEBM) into [dir] only.
     */
    /** Left-channel sample [index] of the owned chirp, total [frames] at 48 kHz. */
    fun chirp(index: Int, frames: Int): Short {
        val t = index.toDouble() / 48_000; val total = frames.toDouble() / 48_000
        val phase = 2 * PI * (200 * t + (2000 - 200) * t * t / (2 * total))
        return (sin(phase) * 8000).roundToInt().toShort()
    }

    /**
     * Head-offset evidence (manager option a): cross-correlate decoded channel 0 against the known chirp over
     * [0.1 s, 0.6 s) for lags in [-maxLag, maxLag]. Positive offset = decoded output is delayed (frames kept
     * before the true start); negative = frames missing from the head. Also reports the normalised peak.
     */
    fun chirpOffset(decoded: ShortArray, frames: Int, maxLag: Int = 2_000): JSONObject {
        val from = 4_800; val to = 28_800
        val ref = DoubleArray(to - from) { chirp(from + it, frames).toDouble() }
        var bestLag = 0; var best = Double.NEGATIVE_INFINITY
        var refEnergy = 0.0
        for (r in ref) refEnergy += r * r
        for (lag in -maxLag..maxLag) {
            var sum = 0.0
            for (i in from until to) {
                val at = i + lag
                if (at in decoded.indices) sum += decoded[at].toDouble() * ref[i - from]
            }
            if (sum > best) { best = sum; bestLag = lag }
        }
        var decEnergy = 0.0
        for (i in from until to) { val at = i + bestLag; if (at in decoded.indices) decEnergy += decoded[at].toDouble() * decoded[at] }
        val normalised = if (refEnergy > 0 && decEnergy > 0) best / kotlin.math.sqrt(refEnergy * decEnergy) else 0.0
        return JSONObject().put("offset_frames", bestLag).put("normalised_peak", normalised)
            .put("window_frames", JSONArray(listOf(from, to))).put("max_lag", maxLag)
    }

    /**
     * Manager 2026-11-07: the same owned sample with only the OpusHead pre_skip field (little-endian u16 at
     * OpusHead+10) rewritten. Every other byte is identical; exactly one "OpusHead" occurrence is required.
     * Also reports Matroska CodecDelay (0x56AA) / SeekPreRoll (0x56BB) presence before the first Cluster,
     * without changing them, because the platform extractor may derive csd-1/csd-2 from those elements.
     */
    fun withPreSkip(bytes: ByteArray, preSkip: Int): Pair<ByteArray, JSONObject> {
        require(preSkip in 0..65_535)
        val magic = "OpusHead".toByteArray(Charsets.US_ASCII)
        val hits = (0..bytes.size - magic.size).filter { at -> magic.indices.all { bytes[at + it] == magic[it] } }
        check(hits.size == 1) { "OPUSHEAD_NOT_UNIQUE" }
        val at = hits.single() + 10
        check(at + 1 < bytes.size)
        val original = (bytes[at].toInt() and 255) or ((bytes[at + 1].toInt() and 255) shl 8)
        val patched = bytes.copyOf()
        patched[at] = (preSkip and 255).toByte(); patched[at + 1] = ((preSkip shr 8) and 255).toByte()
        val cluster = (0..bytes.size - 4).firstOrNull { i -> bytes[i] == 0x1F.toByte() && bytes[i + 1] == 0x43.toByte() &&
            bytes[i + 2] == 0xB6.toByte() && bytes[i + 3] == 0x75.toByte() } ?: bytes.size
        fun count(a: Int, b: Int) = (0 until cluster - 1).count { bytes[it] == a.toByte() && bytes[it + 1] == b.toByte() }
        val changed = bytes.indices.count { bytes[it] != patched[it] }
        val meta = JSONObject().put("opushead_offset", hits.single()).put("pre_skip_before", original).put("pre_skip_after", preSkip)
            .put("bytes_changed", changed).put("codec_delay_id_count", count(0x56, 0xAA)).put("seek_preroll_id_count", count(0x56, 0xBB))
            .put("sha256", MessageDigest.getInstance("SHA-256").digest(patched).joinToString("") { "%02x".format(it.toInt() and 255) })
        return patched to meta
    }

    /**
     * Manager 2026-11-07 option A: the same owned sample with Matroska CodecDelay (0x56AA) and optionally
     * SeekPreRoll (0x56BB) inserted at the end of the Opus TrackEntry. This is NOT a two-byte edit: the new
     * elements are added and the TrackEntry, Tracks and Segment size fields are rewritten, and SeekHead
     * SeekPosition / Cues CueClusterPosition values after the insertion point move by the same delta.
     * Size and position fields keep their original widths; if a value no longer fits, this fails closed.
     */
    fun withCodecDelay(bytes: ByteArray, codecDelayNs: Long, seekPrerollNs: Long?): Pair<ByteArray, JSONObject> {
        val e = Ebml(bytes)
        val segment = e.children(0, bytes.size.toLong()).single { it.id == 0x18538067L }
        val segmentChildren = e.children(segment.dataStart, segment.dataEnd)
        val tracks = segmentChildren.single { it.id == 0x1654AE6BL }
        val opusEntry = e.children(tracks.dataStart, tracks.dataEnd).filter { it.id == 0xAEL }.single { entry ->
            e.children(entry.dataStart, entry.dataEnd).any { it.id == 0x86L && String(e.payload(it), Charsets.US_ASCII) == "A_OPUS" }
        }
        val entryFields = e.children(opusEntry.dataStart, opusEntry.dataEnd)
        check(entryFields.none { it.id == 0x56AAL || it.id == 0x56BBL }) { "DELAY_ELEMENT_ALREADY_PRESENT" }
        fun uintElement(id: Int, value: Long): ByteArray = byteArrayOf((id shr 8).toByte(), id.toByte(), 0x88.toByte()) +
            ByteArray(8) { ((value ushr (8 * (7 - it))) and 255).toByte() }
        val inserted = uintElement(0x56AA, codecDelayNs) + (seekPrerollNs?.let { uintElement(0x56BB, it) } ?: ByteArray(0))
        val delta = inserted.size.toLong()
        val at = opusEntry.dataEnd.toInt()
        val out = (bytes.copyOfRange(0, at) + inserted + bytes.copyOfRange(at, bytes.size))
        // Grow the three enclosing masters in place (their size fields lie before the insertion point).
        var sizesRewritten = 0
        for (master in listOf(opusEntry, tracks, segment)) {
            if (master.unknownSize) continue
            Ebml.writeVint(out, master.sizeAt, master.sizeWidth, master.size + delta); sizesRewritten++
        }
        // Segment-relative positions that point past the insertion point move by delta.
        val insertRel = at - segment.dataStart
        var positionsMoved = 0
        val after = Ebml(out)
        val newSegment = after.children(0, out.size.toLong()).single { it.id == 0x18538067L }
        for (child in after.children(newSegment.dataStart, newSegment.dataEnd)) {
            when (child.id) {
                0x114D9B74L -> for (seek in after.children(child.dataStart, child.dataEnd).filter { it.id == 0x4DBBL })
                    for (pos in after.children(seek.dataStart, seek.dataEnd).filter { it.id == 0x53ACL })
                        if (after.uint(pos) > insertRel) { after.setUint(out, pos, after.uint(pos) + delta); positionsMoved++ }
                0x1C53BB6BL -> for (point in after.children(child.dataStart, child.dataEnd).filter { it.id == 0xBBL })
                    for (track in after.children(point.dataStart, point.dataEnd).filter { it.id == 0xB7L })
                        for (pos in after.children(track.dataStart, track.dataEnd).filter { it.id == 0xF1L })
                            if (after.uint(pos) > insertRel) { after.setUint(out, pos, after.uint(pos) + delta); positionsMoved++ }
            }
        }
        val meta = JSONObject().put("change", "NOT_A_TWO_BYTE_EDIT: inserted elements + enclosing size fields + moved positions")
            .put("inserted_bytes", inserted.size).put("insert_offset", at).put("codec_delay_ns", codecDelayNs)
            .put("seek_preroll_ns", seekPrerollNs ?: JSONObject.NULL).put("size_fields_rewritten", sizesRewritten)
            .put("segment_unknown_size", segment.unknownSize).put("positions_moved", positionsMoved)
            .put("bytes_before", bytes.size).put("bytes_after", out.size)
            .put("sha256", MessageDigest.getInstance("SHA-256").digest(out).joinToString("") { "%02x".format(it.toInt() and 255) })
        return out to meta
    }

    /** Read-only query of platform AVC encoders and resolution capabilities; never creates a codec. */
    @androidx.annotation.OptIn(markerClass = [androidx.media3.common.util.UnstableApi::class])
    fun avcEncoderCapabilities(): JSONArray {
        val media3Order = try {
            EncoderSelector.DEFAULT.selectEncoderInfos(MimeTypes.VIDEO_H264).map { it.name }
        } catch (_: Throwable) {
            emptyList()
        }
        val out = JSONArray()
        for (info in MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos) {
            if (!info.isEncoder || info.supportedTypes.none { it.equals(MediaFormat.MIMETYPE_VIDEO_AVC, ignoreCase = true) }) continue
            val vc = try { info.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC)?.videoCapabilities } catch (_: Throwable) { null }
            val entry = JSONObject()
                .put("name", info.name)
                .put("is_software_only", info.isSoftwareOnly)
                .put("is_hardware_accelerated", info.isHardwareAccelerated)
                .put("media3_default_rank", media3Order.indexOf(info.name))
            if (vc != null) {
                entry.put("width_range", "${vc.supportedWidths.lower}..${vc.supportedWidths.upper}")
                    .put("height_range", "${vc.supportedHeights.lower}..${vc.supportedHeights.upper}")
                    .put("width_alignment", vc.widthAlignment)
                    .put("height_alignment", vc.heightAlignment)
                    .put("supports_64x64", vc.isSizeSupported(64, 64))
                    .put("supports_320x240", vc.isSizeSupported(320, 240))
                    .put("supports_640x360", vc.isSizeSupported(640, 360))
            }
            out.put(entry)
        }
        return out
    }

    /**
     * Prepare a spec-compliant pipeline-ready copy of the generated synthetic VP8+Opus WebM sample:
     * patches OpusHead pre_skip, inserts CodecDelay + SeekPreRoll on A_OPUS, sets VP8 DefaultDuration,
     * normalizes Info Duration, and converts the last Opus SimpleBlock to BlockGroup + DiscardPadding
     * so totalCodedFrames - preSkip - DiscardPadding == fedAudioFrames.
     */
    fun preparePipelineSample(
        bytes: ByteArray,
        fps: Int,
        durationSeconds: Int,
        fedAudioFrames: Long,
        codecDelayNs: Long = 6_500_000L,
        seekPrerollNs: Long = 80_000_000L,
        preSkip: Int = 312,
    ): Pair<ByteArray, JSONObject> {
        fun idBytes(id: Int): ByteArray = when {
            id > 0xFFFFFF -> byteArrayOf((id ushr 24).toByte(), (id ushr 16).toByte(), (id ushr 8).toByte(), id.toByte())
            id > 0xFFFF -> byteArrayOf((id ushr 16).toByte(), (id ushr 8).toByte(), id.toByte())
            id > 0xFF -> byteArrayOf((id ushr 8).toByte(), id.toByte())
            else -> byteArrayOf(id.toByte())
        }
        fun vintBytes(value: Long, minWidth: Int = 1): ByteArray {
            var width = minWidth
            while (width < 8 && value >= (1L shl (7 * width)) - 1) width++
            check(value < (1L shl (7 * width)) - 1) { "VINT_OVERFLOW" }
            return ByteArray(width).also { out ->
                for (i in 0 until width) out[i] = ((value ushr (8 * (width - 1 - i))) and 255).toByte()
                out[0] = (out[0].toInt() or (0x80 shr (width - 1))).toByte()
            }
        }
        fun ebmlEl(id: Int, payload: ByteArray) = idBytes(id) + vintBytes(payload.size.toLong()) + payload
        fun uintEl(id: Int, value: Long): ByteArray {
            val raw = ByteBuffer.allocate(8).putLong(value).array()
            val start = (0 until 7).firstOrNull { raw[it].toInt() != 0 } ?: 7
            val body = raw.copyOfRange(start, 8)
            return ebmlEl(id, body)
        }
        fun float64El(id: Int, value: Double): ByteArray =
            ebmlEl(id, ByteBuffer.allocate(8).putDouble(value).array())

        // Splice replacement inside an ordered chain of enclosing masters (outermost -> innermost),
        // updating vint sizes (widening if a master size grows past its vint capacity) and Segment offsets.
        fun spliceInSegment(data: ByteArray, at: Int, removeLen: Int, insert: ByteArray, chainIds: List<Long>): ByteArray {
            val e = Ebml(data)
            val seg = e.children(0, data.size.toLong()).single { it.id == 0x18538067L }
            val chain = mutableListOf<Ebml.El>()
            var parentFrom = 0L; var parentTo = data.size.toLong()
            for (targetId in chainIds) {
                val found = e.children(parentFrom, parentTo).first { it.id == targetId && at >= it.dataStart && at + removeLen <= it.dataEnd }
                chain += found; parentFrom = found.dataStart; parentTo = found.dataEnd
            }
            var cur = data.copyOfRange(0, at) + insert + data.copyOfRange(at + removeLen, data.size)
            var totalDelta = insert.size - removeLen
            val segDataStart = seg.dataStart
            val oldEditRel = at - segDataStart
            // Update masters from innermost to outermost.
            for (idx in chain.lastIndex downTo 0) {
                val m = chain[idx]
                if (m.unknownSize) continue
                val newSize = m.size + totalDelta
                val needed = vintBytes(newSize, m.sizeWidth)
                if (needed.size == m.sizeWidth) {
                    System.arraycopy(needed, 0, cur, m.sizeAt, needed.size)
                } else {
                    // Widen size vint in place and expand totalDelta for enclosing masters.
                    cur = cur.copyOfRange(0, m.sizeAt) + needed + cur.copyOfRange(m.sizeAt + m.sizeWidth, cur.size)
                    totalDelta += needed.size - m.sizeWidth
                }
            }
            // Update Segment-relative SeekHead / Cues offsets pointing past edit point.
            val after = Ebml(cur)
            val newSeg = after.children(0, cur.size.toLong()).single { it.id == 0x18538067L }
            val newSegStart = newSeg.dataStart
            for (child in after.children(newSeg.dataStart, newSeg.dataEnd)) {
                when (child.id) {
                    0x114D9B74L -> for (seek in after.children(child.dataStart, child.dataEnd).filter { it.id == 0x4DBBL })
                        for (pos in after.children(seek.dataStart, seek.dataEnd).filter { it.id == 0x53ACL })
                            if (after.uint(pos) > oldEditRel) after.setUint(cur, pos, after.uint(pos) + totalDelta)
                    0x1C53BB6BL -> for (pt in after.children(child.dataStart, child.dataEnd).filter { it.id == 0xBBL })
                        for (tr in after.children(pt.dataStart, pt.dataEnd).filter { it.id == 0xB7L })
                            for (pos in after.children(tr.dataStart, tr.dataEnd).filter { it.id == 0xF1L })
                                if (after.uint(pos) > oldEditRel) after.setUint(cur, pos, after.uint(pos) + totalDelta)
                }
            }
            check(newSegStart == segDataStart || !seg.unknownSize)
            return cur
        }

        // Step 1: Patch OpusHead pre_skip.
        var cur = withPreSkip(bytes, preSkip).first

        // Step 2: Ensure CodecDelay (0x56AA) and SeekPreRoll (0x56BB) on A_OPUS TrackEntry.
        run {
            val e = Ebml(cur)
            val seg = e.children(0, cur.size.toLong()).single { it.id == 0x18538067L }
            val tracks = e.children(seg.dataStart, seg.dataEnd).single { it.id == 0x1654AE6BL }
            val opusEntry = e.children(tracks.dataStart, tracks.dataEnd).filter { it.id == 0xAEL }.single { entry ->
                e.children(entry.dataStart, entry.dataEnd).any { it.id == 0x86L && String(e.payload(it), Charsets.US_ASCII) == "A_OPUS" }
            }
            val existing = e.children(opusEntry.dataStart, opusEntry.dataEnd)
            val extra = ByteArrayOutputStream().apply {
                if (existing.none { it.id == 0x56AAL }) write(uintEl(0x56AA, codecDelayNs))
                if (existing.none { it.id == 0x56BBL }) write(uintEl(0x56BB, seekPrerollNs))
            }.toByteArray()
            if (extra.isNotEmpty()) {
                cur = spliceInSegment(cur, opusEntry.dataEnd.toInt(), 0, extra, listOf(0x18538067L, 0x1654AE6BL, 0xAEL))
            }
        }

        // Step 3: Set VP8 DefaultDuration (0x23E383) = 1_000_000_000L / fps.
        val defaultDurationNs = 1_000_000_000L / fps
        run {
            val e = Ebml(cur)
            val seg = e.children(0, cur.size.toLong()).single { it.id == 0x18538067L }
            val tracks = e.children(seg.dataStart, seg.dataEnd).single { it.id == 0x1654AE6BL }
            val vp8Entry = e.children(tracks.dataStart, tracks.dataEnd).filter { it.id == 0xAEL }.single { entry ->
                e.children(entry.dataStart, entry.dataEnd).any { it.id == 0x86L && String(e.payload(it), Charsets.US_ASCII) == "V_VP8" }
            }
            val oldDefault = e.children(vp8Entry.dataStart, vp8Entry.dataEnd).firstOrNull { it.id == 0x23E383L }
            val replacement = uintEl(0x23E383, defaultDurationNs)
            val at = (oldDefault?.start ?: vp8Entry.dataEnd).toInt()
            val del = if (oldDefault != null) (oldDefault.dataEnd - oldDefault.start).toInt() else 0
            cur = spliceInSegment(cur, at, del, replacement, listOf(0x18538067L, 0x1654AE6BL, 0xAEL))
        }

        // Step 4: Ensure exact Info Duration (0x4489) matching durationSeconds.
        var timecodeScaleNs = 1_000_000L
        var infoDurationTicks = 0.0
        run {
            val e = Ebml(cur)
            val seg = e.children(0, cur.size.toLong()).single { it.id == 0x18538067L }
            val info = e.children(seg.dataStart, seg.dataEnd).single { it.id == 0x1549A966L }
            val infoChildren = e.children(info.dataStart, info.dataEnd)
            infoChildren.firstOrNull { it.id == 0x2AD7B1L }?.let { timecodeScaleNs = e.uint(it) }
            infoDurationTicks = durationSeconds.toDouble() * 1_000_000_000.0 / timecodeScaleNs
            val oldDur = infoChildren.firstOrNull { it.id == 0x4489L }
            if (oldDur != null && (oldDur.dataEnd - oldDur.dataStart).toInt() == 4) {
                val f32 = ByteBuffer.allocate(4).putFloat(infoDurationTicks.toFloat()).array()
                cur = cur.copyOf()
                System.arraycopy(f32, 0, cur, oldDur.dataStart.toInt(), 4)
            } else if (oldDur != null && (oldDur.dataEnd - oldDur.dataStart).toInt() == 8) {
                val f64 = ByteBuffer.allocate(8).putDouble(infoDurationTicks).array()
                cur = cur.copyOf()
                System.arraycopy(f64, 0, cur, oldDur.dataStart.toInt(), 8)
            } else {
                val replacement = float64El(0x4489, infoDurationTicks)
                val at = (oldDur?.start ?: info.dataEnd).toInt()
                val del = if (oldDur != null) (oldDur.dataEnd - oldDur.dataStart).toInt() + (oldDur.dataStart - oldDur.start).toInt() else 0
                cur = spliceInSegment(cur, at, del, replacement, listOf(0x18538067L, 0x1549A966L))
            }
        }

        // Step 5: Walk all Opus blocks in Clusters, count coded samples, and tag final block with DiscardPadding.
        var totalCodedFrames = 0L
        var discardPaddingFrames = 0L
        var discardPaddingNs = 0L
        run {
            val e = Ebml(cur)
            val seg = e.children(0, cur.size.toLong()).single { it.id == 0x18538067L }
            val tracks = e.children(seg.dataStart, seg.dataEnd).single { it.id == 0x1654AE6BL }
            val opusEntry = e.children(tracks.dataStart, tracks.dataEnd).filter { it.id == 0xAEL }.single { entry ->
                e.children(entry.dataStart, entry.dataEnd).any { it.id == 0x86L && String(e.payload(it), Charsets.US_ASCII) == "A_OPUS" }
            }
            val opusTrackNumber = e.uint(e.children(opusEntry.dataStart, opusEntry.dataEnd).single { it.id == 0xD7L })
            var lastOpusBlock: Ebml.El? = null
            var lastOpusPayload: ByteArray? = null
            for (cluster in e.children(seg.dataStart, seg.dataEnd).filter { it.id == 0x1F43B675L }) {
                for (child in e.children(cluster.dataStart, cluster.dataEnd)) {
                    val blockEl = when (child.id) {
                        0xA3L -> child
                        0xA0L -> e.children(child.dataStart, child.dataEnd).firstOrNull { it.id == 0xA1L }
                        else -> null
                    } ?: continue
                    val rawBlock = e.payload(blockEl)
                    val first = rawBlock[0].toInt() and 255
                    val trackWidth = Integer.numberOfLeadingZeros(first) - 23
                    var tr = (first and (0xFF shr trackWidth)).toLong()
                    for (k in 1 until trackWidth) tr = (tr shl 8) or (rawBlock[k].toLong() and 255)
                    if (tr != opusTrackNumber) continue
                    val hdrLen = trackWidth + 3
                    val flags = rawBlock[trackWidth + 2].toInt() and 255
                    check((flags and 0x06) == 0) { "UNEXPECTED_OPUS_LACING" }
                    val pktCount = OpusUtil.parsePacketAudioSampleCount(ByteBuffer.wrap(rawBlock.copyOfRange(hdrLen, rawBlock.size)))
                    check(pktCount > 0) { "BAD_OPUS_PACKET" }
                    totalCodedFrames += pktCount
                    if (child.id == 0xA3L) {
                        lastOpusBlock = blockEl
                        lastOpusPayload = rawBlock
                    }
                }
            }
            discardPaddingFrames = totalCodedFrames - preSkip - fedAudioFrames
            check(discardPaddingFrames in 0..5_760) { "UNEXPECTED_DISCARD_PADDING_$discardPaddingFrames" }
            if (discardPaddingFrames > 0) {
                check((discardPaddingFrames * 1_000_000_000L) % 48_000L == 0L) { "NON_INTEGER_NS_PADDING_$discardPaddingFrames" }
                discardPaddingNs = discardPaddingFrames * 1_000_000_000L / 48_000L
                val blockEl = checkNotNull(lastOpusBlock) { "NO_FINAL_OPUS_SIMPLE_BLOCK" }
                val rawBlock = checkNotNull(lastOpusPayload).copyOf()
                val trackWidth = Integer.numberOfLeadingZeros(rawBlock[0].toInt() and 255) - 23
                rawBlock[trackWidth + 2] = (rawBlock[trackWidth + 2].toInt() and 0x0E).toByte()
                val discardEl = ebmlEl(0x75A2, ByteBuffer.allocate(8).putLong(discardPaddingNs).array())
                val blockGroup = ebmlEl(0xA0, ebmlEl(0xA1, rawBlock) + discardEl)
                cur = spliceInSegment(
                    cur, blockEl.start.toInt(), (blockEl.dataEnd - blockEl.start).toInt(), blockGroup,
                    listOf(0x18538067L, 0x1F43B675L),
                )
            }
        }

        val meta = JSONObject()
            .put("default_duration_ns", defaultDurationNs)
            .put("info_duration_ticks", infoDurationTicks)
            .put("timecode_scale_ns", timecodeScaleNs)
            .put("codec_delay_ns", codecDelayNs)
            .put("seek_preroll_ns", seekPrerollNs)
            .put("pre_skip", preSkip)
            .put("total_coded_frames", totalCodedFrames)
            .put("discard_padding_frames", discardPaddingFrames)
            .put("discard_padding_ns", discardPaddingNs)
            .put("bytes_after", cur.size)
            .put("sha256", MessageDigest.getInstance("SHA-256").digest(cur).joinToString("") { "%02x".format(it.toInt() and 255) })
        return cur to meta
    }

    /** Minimal EBML walker over owned bytes: IDs, vint sizes, and children of a known extent. */
    private class Ebml(private val b: ByteArray) {
        class El(val id: Long, val start: Long, val sizeAt: Int, val sizeWidth: Int, val size: Long, val unknownSize: Boolean,
            val dataStart: Long, val dataEnd: Long)
        fun children(from: Long, to: Long): List<El> {
            val out = mutableListOf<El>(); var p = from
            while (p < to) {
                val start = p
                val idWidth = Integer.numberOfLeadingZeros(b[p.toInt()].toInt() and 255) - 23
                check(idWidth in 1..4) { "EBML_ID" }
                var id = 0L; repeat(idWidth) { id = (id shl 8) or (b[(p + it).toInt()].toLong() and 255) }
                p += idWidth
                val sizeAt = p.toInt()
                val first = b[sizeAt].toInt() and 255
                val width = Integer.numberOfLeadingZeros(first) - 23
                check(width in 1..8) { "EBML_SIZE" }
                var size = (first and (0xFF shr width)).toLong(); var allOnes = size == (0xFF shr width).toLong()
                for (k in 1 until width) { val v = b[sizeAt + k].toLong() and 255; size = (size shl 8) or v; if (v != 255L) allOnes = false }
                p += width
                val unknown = allOnes
                val end = if (unknown) to else p + size
                check(end <= to) { "EBML_EXTENT" }
                out += El(id, start, sizeAt, width, size, unknown, p, end)
                p = end
            }
            return out
        }
        fun payload(e: El) = b.copyOfRange(e.dataStart.toInt(), e.dataEnd.toInt())
        fun uint(e: El): Long { var v = 0L; for (i in e.dataStart until e.dataEnd) v = (v shl 8) or (b[i.toInt()].toLong() and 255); return v }
        fun setUint(target: ByteArray, e: El, value: Long) {
            val n = (e.dataEnd - e.dataStart).toInt()
            check(n in 1..8 && (n == 8 || value < (1L shl (8 * n)))) { "POSITION_WIDTH_OVERFLOW" }
            for (i in 0 until n) target[(e.dataStart + i).toInt()] = ((value ushr (8 * (n - 1 - i))) and 255).toByte()
        }
        companion object {
            fun writeVint(target: ByteArray, at: Int, width: Int, value: Long) {
                check(value < (1L shl (7 * width)) - 1) { "SIZE_WIDTH_OVERFLOW" }
                for (i in 0 until width) target[at + i] = ((value ushr (8 * (width - 1 - i))) and 255).toByte()
                target[at] = (target[at].toInt() or (0x80 shr (width - 1))).toByte()
            }
        }
    }

    fun generateStereo(
        dir: File,
        seconds: Int = 2,
        rebasedOut: File? = null,
    ): Pair<File, JSONObject> {
        val width = 320; val height = 240; val fps = 30; val channels = 2; val rate = 48_000
        val pcmFrames = seconds * rate
        val meta = JSONObject().put("width", width).put("height", height).put("fps", fps)
            .put("video_codec", "video/x-vnd.on2.vp8").put("video_bitrate", 500_000)
            .put("audio_codec", "audio/opus").put("audio_bitrate", 96_000).put("channels", channels)
            .put("sample_rate", rate).put("fed_pcm_frames", pcmFrames).put("duration_s", seconds)
            .put("signal", "linear chirp 200-2000 Hz, amplitude 8000, R = -L")
        val video = encodeVideo(width, height, fps, seconds * fps, meta)
        val audio = encodeAudio(channels, rate, pcmFrames, meta)
        fun writeWebm(outFile: File, videoDeltaUs: Long, audioDeltaUs: Long) {
            val muxer = MediaMuxer(outFile.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_WEBM)
            try {
                val v = muxer.addTrack(video.first); val a = muxer.addTrack(audio.first)
                muxer.start()
                fun copyInfo(src: MediaCodec.BufferInfo, deltaUs: Long) = MediaCodec.BufferInfo().apply {
                    set(src.offset, src.size, src.presentationTimeUs - deltaUs, src.flags)
                }
                val samples = video.second.map { Triple(v, copyInfo(it.first, videoDeltaUs), it.second) } +
                    audio.second.map { Triple(a, copyInfo(it.first, audioDeltaUs), it.second) }
                for ((track, info, bytes) in samples.sortedBy { it.second.presentationTimeUs }) {
                    muxer.writeSampleData(track, ByteBuffer.wrap(bytes), info)
                }
                muxer.stop()
            } finally { muxer.release() }
        }
        val file = File(dir, "synthetic_stereo_${seconds}s.webm")
        writeWebm(file, 0L, 0L)
        rebasedOut?.let { out ->
            val v0 = video.second.first().first.presentationTimeUs
            val a0 = audio.second.first().first.presentationTimeUs
            writeWebm(out, v0, a0)
        }
        val bytes = file.readBytes()
        meta.put("bytes", bytes.size).put("sha256", MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it.toInt() and 255) })
        return file to meta
    }

    private fun encodeVideo(width: Int, height: Int, fps: Int, frames: Int, meta: JSONObject):
        Pair<MediaFormat, List<Pair<MediaCodec.BufferInfo, ByteArray>>> {
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_VP8, width, height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
            setInteger(MediaFormat.KEY_BIT_RATE, 500_000); setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        }
        val name = MediaCodecList(MediaCodecList.REGULAR_CODECS).findEncoderForFormat(format) ?: error("NO_VP8_ENCODER")
        meta.put("video_encoder", name)
        return encode(name, format) { codec, index, frame ->
            if (frame >= frames) return@encode null
            val image = codec.getInputImage(index)!!
            for ((plane, value) in image.planes.zip(listOf(-1, 128, 128))) {
                val buffer = plane.buffer
                val rows = if (value < 0) height else height / 2; val cols = if (value < 0) width else width / 2
                for (y in 0 until rows) for (x in 0 until cols) {
                    buffer.put(y * plane.rowStride + x * plane.pixelStride,
                        (if (value < 0) ((x + frame * 4) % 220 + 16) else value).toByte())
                }
            }
            frame.toLong() * 1_000_000L / fps
        }
    }

    private fun encodeAudio(
        channels: Int,
        rate: Int,
        pcmFrames: Int,
        meta: JSONObject,
        mime: String = MediaFormat.MIMETYPE_AUDIO_OPUS,
        bitrate: Int = 96_000,
        chunk: Int = 960,
        aacProfile: Int? = null,
    ): Pair<MediaFormat, List<Pair<MediaCodec.BufferInfo, ByteArray>>> {
        val format = MediaFormat.createAudioFormat(mime, rate, channels).apply {
            setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
            aacProfile?.let { setInteger(MediaFormat.KEY_AAC_PROFILE, it) }
        }
        val name = MediaCodecList(MediaCodecList.REGULAR_CODECS).findEncoderForFormat(format) ?: error("NO_ENCODER_$mime")
        meta.put("audio_encoder", name)
        return encode(name, format) { codec, index, step ->
            val start = step * chunk
            if (start >= pcmFrames) return@encode null
            val count = minOf(chunk, pcmFrames - start)
            val buffer = codec.getInputBuffer(index)!!.order(ByteOrder.LITTLE_ENDIAN)
            buffer.clear()
            for (i in 0 until count) {
                val s = chirp(start + i, pcmFrames)
                buffer.putShort(s)
                if (channels == 2) buffer.putShort((-s).toShort())
            }
            -(count.toLong()) // negative marks "audio": size in frames, PTS from start
        }
    }

    /**
     * Generic synchronous encode loop. [fill] returns the PTS for video input, the negated frame count
     * for audio input (PTS derived from the running frame position), or null at end of input.
     */
    private fun encode(name: String, format: MediaFormat, fill: (MediaCodec, Int, Int) -> Long?):
        Pair<MediaFormat, List<Pair<MediaCodec.BufferInfo, ByteArray>>> {
        val codec = MediaCodec.createByCodecName(name)
        val out = mutableListOf<Pair<MediaCodec.BufferInfo, ByteArray>>()
        var outputFormat: MediaFormat? = null
        try {
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
            val info = MediaCodec.BufferInfo()
            var step = 0; var audioFrames = 0L; var inputDone = false; var outputDone = false
            val channels = if (format.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) format.getInteger(MediaFormat.KEY_CHANNEL_COUNT) else 0
            val rate = if (format.containsKey(MediaFormat.KEY_SAMPLE_RATE)) format.getInteger(MediaFormat.KEY_SAMPLE_RATE) else 0
            val videoInputBytes = if (format.containsKey(MediaFormat.KEY_WIDTH)) format.getInteger(MediaFormat.KEY_WIDTH) * format.getInteger(MediaFormat.KEY_HEIGHT) * 3 / 2 else 0
            while (!outputDone) {
                if (!inputDone) {
                    val index = codec.dequeueInputBuffer(TIMEOUT_US)
                    if (index >= 0) {
                        val result = fill(codec, index, step++)
                        if (result == null) {
                            codec.queueInputBuffer(index, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM); inputDone = true
                        } else if (result < 0) {
                            val frames = -result
                            codec.queueInputBuffer(index, 0, (frames * 2 * channels).toInt(), audioFrames * 1_000_000L / rate, 0)
                            audioFrames += frames
                        } else {
                            codec.queueInputBuffer(index, 0, videoInputBytes, result, 0)
                        }
                    }
                }
                val index = codec.dequeueOutputBuffer(info, TIMEOUT_US)
                if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) outputFormat = codec.outputFormat
                else if (index >= 0) {
                    if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                        val bytes = ByteArray(info.size)
                        codec.getOutputBuffer(index)!!.apply { position(info.offset); limit(info.offset + info.size) }.get(bytes)
                        out += MediaCodec.BufferInfo().apply { set(0, info.size, info.presentationTimeUs, info.flags) } to bytes
                    }
                    codec.releaseOutputBuffer(index, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outputDone = true
                }
            }
        } finally {
            try { codec.stop() } catch (_: Throwable) { }
            codec.release()
        }
        return (outputFormat ?: error("NO_OUTPUT_FORMAT")) to out
    }

    /** Standalone AAC-LC chirp MP4 generated with platform encoder + MediaMuxer (observation only). */
    fun generateAacOnlyMp4(dir: File, seconds: Int = 2): Pair<File, JSONObject> {
        val rate = 48_000; val channels = 2; val pcmFrames = seconds * rate
        val meta = JSONObject().put("audio_codec", MediaFormat.MIMETYPE_AUDIO_AAC)
            .put("audio_bitrate", 192_000).put("channels", channels)
            .put("sample_rate", rate).put("fed_pcm_frames", pcmFrames)
        val audio = encodeAudio(
            channels = channels,
            rate = rate,
            pcmFrames = pcmFrames,
            meta = meta,
            mime = MediaFormat.MIMETYPE_AUDIO_AAC,
            bitrate = 192_000,
            chunk = 1024,
            aacProfile = MediaCodecInfo.CodecProfileLevel.AACObjectLC,
        )
        val file = File(dir, "aac_chirp_${seconds}s.mp4")
        val muxer = MediaMuxer(file.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        try {
            val track = muxer.addTrack(audio.first)
            muxer.start()
            for ((info, payload) in audio.second) {
                muxer.writeSampleData(track, ByteBuffer.wrap(payload), info)
            }
            muxer.stop()
        } finally {
            muxer.release()
        }
        meta.put("bytes", file.length())
        return file to meta
    }

    /** Exact production-config Media3 Transformer + Mp4Muxer transcode of owned WebM -> AVC+AAC MP4. */
    @androidx.annotation.OptIn(markerClass = [androidx.media3.common.util.UnstableApi::class])
    fun transcodeWebmToAacMp4(context: Context, webmFile: File, outFile: File): JSONObject {
        val thread = HandlerThread("opus-meas-transformer").apply { start() }
        val handler = Handler(thread.looper)
        val done = CountDownLatch(1)
        val outcome = AtomicReference<JSONObject>()
        val muxerFactory = object : Muxer.Factory {
            override fun getSupportedSampleMimeTypes(trackType: Int): ImmutableList<String> = when (trackType) {
                C.TRACK_TYPE_VIDEO -> ImmutableList.of(MimeTypes.VIDEO_H264)
                C.TRACK_TYPE_AUDIO -> ImmutableList.of(MimeTypes.AUDIO_AAC)
                else -> ImmutableList.of()
            }
            override fun supportsWritingNegativeTimestampsInEditList(): Boolean = true
            override fun create(path: String): Muxer {
                val target = ChannelSeekableOutput(File(path))
                val mp4 = Mp4Muxer.Builder(target).setSampleBatchingEnabled(false)
                    .setAttemptStreamableOutputEnabled(false).build()
                return object : Muxer {
                    override fun addTrack(format: Format): Int = mp4.addTrack(format)
                    override fun writeSampleData(trackId: Int, byteBuffer: ByteBuffer, bufferInfo: BufferInfo) =
                        mp4.writeSampleData(trackId, byteBuffer, bufferInfo)
                    override fun addMetadataEntry(metadataEntry: Metadata.Entry) = Unit
                    override fun close() {
                        try { mp4.close() } finally { target.close() }
                    }
                }
            }
        }
        var transformer: Transformer? = null
        try {
            handler.post {
                try {
                    val instance = Transformer.Builder(context.applicationContext)
                        .setLooper(thread.looper)
                        .setMuxerFactory(muxerFactory)
                        .setVideoMimeType(MimeTypes.VIDEO_H264)
                        .setAudioMimeType(MimeTypes.AUDIO_AAC)
                        .setPortraitEncodingEnabled(true)
                        .setUsePlatformDiagnostics(false)
                        .experimentalSetTrimOptimizationEnabled(false)
                        .experimentalSetMp4EditListTrimEnabled(false)
                        .experimentalSetMaxFramesInEncoder(5)
                        .addListener(object : Transformer.Listener {
                            override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                                outcome.compareAndSet(null, JSONObject()
                                    .put("completed", true)
                                    .put("bytes", outFile.length())
                                    .put("video_encoder", exportResult.videoEncoderName ?: "NONE")
                                    .put("audio_encoder", exportResult.audioEncoderName ?: "NONE")
                                    .put("duration_ms", exportResult.durationMs))
                                done.countDown()
                            }
                            override fun onError(composition: Composition, exportResult: ExportResult, exportException: ExportException) {
                                outcome.compareAndSet(null, JSONObject()
                                    .put("completed", false)
                                    .put("error_code", exportException.errorCode))
                                done.countDown()
                            }
                            override fun onFallbackApplied(
                                composition: Composition,
                                originalTransformationRequest: TransformationRequest,
                                fallbackTransformationRequest: TransformationRequest,
                            ) {
                                outcome.compareAndSet(null, JSONObject()
                                    .put("completed", false)
                                    .put("fallback_applied", true))
                                done.countDown()
                            }
                        })
                        .build()
                    transformer = instance
                    val item = EditedMediaItem.Builder(MediaItem.fromUri(Uri.fromFile(webmFile))).build()
                    val sequence = EditedMediaItemSequence.Builder(setOf(C.TRACK_TYPE_VIDEO, C.TRACK_TYPE_AUDIO))
                        .addItem(item).build()
                    val composition = Composition.Builder(sequence).setTransmuxVideo(false).setTransmuxAudio(false).build()
                    instance.start(composition, outFile.path)
                } catch (failure: Throwable) {
                    outcome.compareAndSet(null, JSONObject()
                        .put("completed", false)
                        .put("start_failure", failure.javaClass.simpleName))
                    done.countDown()
                }
            }
            if (!done.await(60, TimeUnit.SECONDS)) {
                val cancelled = CountDownLatch(1)
                handler.post {
                    try { transformer?.cancel() } catch (_: Throwable) { }
                    cancelled.countDown()
                }
                cancelled.await(5, TimeUnit.SECONDS)
                return JSONObject().put("completed", false).put("timed_out", true)
            }
            return outcome.get() ?: JSONObject().put("completed", false).put("missing_outcome", true)
        } finally {
            thread.quitSafely()
            thread.join(2_000)
        }
    }

    private fun rawAacDecodeFormat(source: MediaFormat): MediaFormat = MediaFormat.createAudioFormat(
        MediaFormat.MIMETYPE_AUDIO_AAC,
        source.getInteger(MediaFormat.KEY_SAMPLE_RATE),
        source.getInteger(MediaFormat.KEY_CHANNEL_COUNT),
    ).apply {
        if (source.containsKey(MediaFormat.KEY_AAC_PROFILE)) {
            setInteger(MediaFormat.KEY_AAC_PROFILE, source.getInteger(MediaFormat.KEY_AAC_PROFILE))
        }
        source.getByteBuffer("csd-0")?.duplicate()?.let { src ->
            val copy = ByteBuffer.allocateDirect(src.remaining()).apply { put(src); flip() }
            setByteBuffer("csd-0", copy)
        }
    }

    private fun decodeAacStream(
        mp4File: File,
        audioIndex: Int,
        decodeFormat: MediaFormat,
        expectedFrames: Long,
        captureFrames: Int,
    ): JSONObject {
        val extractor = MediaExtractor()
        val capture = ShortArray(captureFrames)
        try {
            extractor.setDataSource(mp4File.path)
            extractor.selectTrack(audioIndex)
            val channels = decodeFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            val decoderName = MediaCodecList(MediaCodecList.REGULAR_CODECS).findDecoderForFormat(decodeFormat)
            check(decoderName != null) { "NO_AAC_DECODER" }
            val codec = MediaCodec.createByCodecName(decoderName)
            var inputSamples = 0
            val firstInputUs = JSONArray(); var lastInputUs = Long.MIN_VALUE
            var outputFrames = 0L; var firstBlockFrames = -1L
            val firstOutputUs = JSONArray(); var lastOutputUs = Long.MIN_VALUE
            var lastOutputFrames = 0L; var pcmEncoding = 2
            try {
                codec.configure(decodeFormat, null, null, 0)
                codec.start()
                val info = MediaCodec.BufferInfo()
                var inputDone = false; var outputDone = false
                while (!outputDone) {
                    if (!inputDone) {
                        val idx = codec.dequeueInputBuffer(TIMEOUT_US)
                        if (idx >= 0) {
                            val buf = codec.getInputBuffer(idx)!!
                            val size = extractor.readSampleData(buf, 0)
                            if (size < 0) {
                                codec.queueInputBuffer(idx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM); inputDone = true
                            } else {
                                val pts = extractor.sampleTime
                                if (firstInputUs.length() < 3) firstInputUs.put(pts)
                                lastInputUs = pts; inputSamples++
                                codec.queueInputBuffer(idx, 0, size, pts, 0); extractor.advance()
                            }
                        }
                    }
                    val outIdx = codec.dequeueOutputBuffer(info, TIMEOUT_US)
                    if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        val changed = codec.outputFormat
                        if (changed.containsKey(MediaFormat.KEY_PCM_ENCODING)) pcmEncoding = changed.getInteger(MediaFormat.KEY_PCM_ENCODING)
                    } else if (outIdx >= 0) {
                        if (info.size > 0) {
                            val bytes = ByteArray(info.size)
                            codec.getOutputBuffer(outIdx)!!.apply { position(info.offset); limit(info.offset + info.size) }.get(bytes)
                            val frames = info.size.toLong() / (2L * channels)
                            if (firstBlockFrames < 0) firstBlockFrames = frames
                            val shorts = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                            for (k in 0 until frames.toInt()) {
                                val at = outputFrames + k
                                if (at < capture.size) capture[at.toInt()] = shorts.get(k * channels)
                            }
                            if (firstOutputUs.length() < 3) firstOutputUs.put(info.presentationTimeUs)
                            lastOutputUs = info.presentationTimeUs; lastOutputFrames = frames
                            outputFrames += frames
                        }
                        codec.releaseOutputBuffer(outIdx, false)
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outputDone = true
                    }
                }
            } finally {
                try { codec.stop() } catch (_: Throwable) { }
                codec.release()
            }
            val measured = chirpOffset(capture, expectedFrames.toInt(), maxLag = 4_000)
            val offsetFrames = measured.getInt("offset_frames")
            return JSONObject().put("decoder", codecNameOrFallback(decoderName)).put("pcm_encoding", pcmEncoding)
                .put("input_samples", inputSamples).put("first_3_input_us", firstInputUs).put("last_input_us", lastInputUs)
                .put("output_frames", outputFrames).put("first_block_frames", firstBlockFrames)
                .put("first_3_output_us", firstOutputUs).put("last_output_us", lastOutputUs)
                .put("last_output_frames", lastOutputFrames).put("chirp", measured)
                .put("tail_excess_frames", outputFrames - offsetFrames - expectedFrames)
        } finally {
            extractor.release()
        }
    }

    private fun codecNameOrFallback(name: String?): String = name ?: "NONE"

    /** Measure real MP4 container atoms + MediaExtractor + MediaCodec AAC decode + Verification ledger dry-run. */
    fun measureAacMp4(
        mp4File: File,
        expectedFrames: Long,
        expectedWidth: Int = 320,
        expectedHeight: Int = 240,
        expectedFps: Int = 30,
        captureFrames: Int = 48_000,
    ): JSONObject {
        val out = JSONObject().put("bytes", mp4File.length())
        val container = inspectMp4Container(mp4File)
        out.put("container", container)
        val extractor = MediaExtractor()
        var hasVideo = false
        var hasAudio = false
        var audioIndex = -1
        lateinit var audioFormat: MediaFormat
        try {
            extractor.setDataSource(mp4File.path)
            val formats = (0 until extractor.trackCount).map { extractor.getTrackFormat(it) }
            out.put("track_mimes", JSONArray(formats.map { it.getString(MediaFormat.KEY_MIME) }))
            hasVideo = formats.any { it.getString(MediaFormat.KEY_MIME) == MediaFormat.MIMETYPE_VIDEO_AVC }
            audioIndex = formats.indexOfFirst { it.getString(MediaFormat.KEY_MIME) == MediaFormat.MIMETYPE_AUDIO_AAC }
            check(audioIndex >= 0) { "NO_AAC_TRACK" }
            hasAudio = true
            audioFormat = formats[audioIndex]
            val rate = audioFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            val channels = audioFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            val csdHex = audioFormat.getByteBuffer("csd-0")?.duplicate()?.let { buf ->
                ByteArray(buf.remaining()).also(buf::get).joinToString("") { "%02x".format(it.toInt() and 255) }
            } ?: "NONE"
            out.put("sample_rate", rate).put("channels", channels).put("csd0_hex", csdHex)
                .put("key_encoder_delay", if (audioFormat.containsKey(MediaFormat.KEY_ENCODER_DELAY)) audioFormat.getInteger(MediaFormat.KEY_ENCODER_DELAY) else -1)
                .put("key_encoder_padding", if (audioFormat.containsKey(MediaFormat.KEY_ENCODER_PADDING)) audioFormat.getInteger(MediaFormat.KEY_ENCODER_PADDING) else -1)
                .put("key_duration_us", if (audioFormat.containsKey(MediaFormat.KEY_DURATION)) audioFormat.getLong(MediaFormat.KEY_DURATION) else -1L)
        } finally {
            extractor.release()
        }
        val defaultDecode = decodeAacStream(mp4File, audioIndex, audioFormat, expectedFrames, captureFrames)
        for (key in defaultDecode.keys()) out.put(key, defaultDecode.get(key))
        if (audioFormat.containsKey(MediaFormat.KEY_ENCODER_DELAY) || audioFormat.containsKey(MediaFormat.KEY_ENCODER_PADDING)) {
            val rawDecode = decodeAacStream(mp4File, audioIndex, rawAacDecodeFormat(audioFormat), expectedFrames, captureFrames)
            out.put("raw_untrimmed", rawDecode)
        }
        if (hasVideo && hasAudio) {
            out.put("ledger_dry_run", dryRunAacVerificationLedger(mp4File, expectedFrames, expectedWidth, expectedHeight, expectedFps, stripEncoderDelay = false))
            out.put("ledger_dry_run_raw_untrimmed", dryRunAacVerificationLedger(mp4File, expectedFrames, expectedWidth, expectedHeight, expectedFps, stripEncoderDelay = true))
            out.put("production_inspection_dry_run", dryRunProductionInspection(mp4File, expectedFrames, expectedWidth, expectedHeight, expectedFps))
        } else {
            out.put("ledger_dry_run", JSONObject().put("skipped", "AUDIO_ONLY"))
        }
        return out
    }

    private fun buildAacExpectation(
        expectedFrames: Long,
        width: Int,
        height: Int,
        fps: Int,
    ): AvcAacOutputExpectation {
        val expectedDurationUs = expectedFrames * 1_000_000L / 48_000L
        return AvcAacOutputExpectation(
            durationUs = expectedDurationUs,
            width = width,
            height = height,
            frameRate = fps,
            audio = AvcAacAudioProfile.Aac(48_000, 2),
            durationToleranceUs = 1_000_000L / fps + 2_000L,
            audioPrimingToleranceUs = 42_667L,
            maxBytes = 64L * 1024 * 1024,
            videoFrameCount = expectedDurationUs * fps / 1_000_000L,
            independentAudio = AvcAacIndependentAudioExpectation(expectedFrames),
        )
    }

    private fun failedFrames(failure: Throwable): JSONArray = JSONArray(
        failure.stackTrace.take(5).map { "${it.className.substringAfterLast('.')}.${it.methodName}:${it.lineNumber}" },
    )

    private fun colorFormatSummary(format: MediaFormat): JSONObject {
        val summary = JSONObject()
            .put("color_transfer", if (format.containsKey(MediaFormat.KEY_COLOR_TRANSFER)) format.getInteger(MediaFormat.KEY_COLOR_TRANSFER) else -1)
            .put("color_standard", if (format.containsKey(MediaFormat.KEY_COLOR_STANDARD)) format.getInteger(MediaFormat.KEY_COLOR_STANDARD) else -1)
            .put("color_range", if (format.containsKey(MediaFormat.KEY_COLOR_RANGE)) format.getInteger(MediaFormat.KEY_COLOR_RANGE) else -1)
            .put("has_hdr_static_info", format.containsKey(MediaFormat.KEY_HDR_STATIC_INFO))
        val hdr = format.getByteBuffer(MediaFormat.KEY_HDR_STATIC_INFO)?.duplicate()
        summary.put("hdr_static_bytes", hdr?.remaining() ?: -1)
        if (hdr != null && hdr.remaining() > 0) {
            val len = minOf(hdr.remaining(), 32)
            val bytes = ByteArray(len).also(hdr::get)
            summary.put("hdr_static_hex", bytes.joinToString("") { "%02x".format(it.toInt() and 255) })
        }
        return summary
    }

    private fun probeVideoDecodedColor(mp4File: File): JSONObject {
        val out = JSONObject()
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            extractor.setDataSource(mp4File.path)
            val videoIndex = (0 until extractor.trackCount).firstOrNull {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME) == MediaFormat.MIMETYPE_VIDEO_AVC
            } ?: return out.put("error", "NO_AVC_TRACK")
            val encFormat = extractor.getTrackFormat(videoIndex)
            out.put("encoded", colorFormatSummary(encFormat).put("format_string", encFormat.toString()))
            extractor.selectTrack(videoIndex)
            val active = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC).also { codec = it }
            out.put("decoder_name", active.name)
            active.configure(encFormat, null, null, 0)
            active.start()
            val deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            val info = MediaCodec.BufferInfo()
            var inputDone = false
            var decodedFrames = 0
            var decodedFormat: MediaFormat? = null
            while (decodedFormat == null && decodedFrames < 10 && System.nanoTime() < deadlineNanos) {
                if (!inputDone) {
                    val inIdx = active.dequeueInputBuffer(TIMEOUT_US)
                    if (inIdx >= 0) {
                        val buf = active.getInputBuffer(inIdx)!!
                        val sz = extractor.readSampleData(buf, 0)
                        if (sz < 0) {
                            active.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            active.queueInputBuffer(inIdx, 0, sz, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }
                val outIdx = active.dequeueOutputBuffer(info, TIMEOUT_US)
                if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    decodedFormat = active.outputFormat
                } else if (outIdx >= 0) {
                    decodedFormat = active.getOutputFormat(outIdx)
                    if (info.size > 0) decodedFrames++
                    active.releaseOutputBuffer(outIdx, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
                }
            }
            if (decodedFormat != null) {
                out.put("decoded", colorFormatSummary(decodedFormat).put("format_string", decodedFormat.toString()))
            } else {
                out.put("decoded", "NOT_OBSERVED")
            }
        } catch (failure: Throwable) {
            out.put("probe_error", failure.javaClass.simpleName)
        } finally {
            try { codec?.stop() } catch (_: Throwable) { }
            try { codec?.release() } catch (_: Throwable) { }
            try { extractor.release() } catch (_: Throwable) { }
        }
        return out
    }

    private fun dryRunProductionInspection(
        mp4File: File,
        expectedFrames: Long,
        width: Int,
        height: Int,
        fps: Int,
    ): JSONObject {
        val result = JSONObject()
        val resources = AvcAacNativeResources()
        try {
            val expected = buildAacExpectation(expectedFrames, width, height, fps)
            val obs = RandomAccessFile(mp4File, "r").use { raf ->
                val read = BorrowedAvcAacRead(raf.fd, raf.channel, mp4File.length())
                try {
                    AndroidAvcAacOutputInspection.inspect(read, resources, expected) { }
                } finally {
                    resources.releaseAll()
                }
            }
            result.put("status", "OK")
                .put("duration_us", obs.durationUs)
                .put("video_samples", obs.videoSamples)
                .put("audio_samples", obs.audioSamples)
                .put("decoded_video_frames", obs.decodedVideoFrames)
                .put("decoded_audio_frames", obs.decodedAudioFrames)
                .put("max_video_dev_us", obs.maximumFixedVideoDeviationUs)
                .put("presented_audio_null", obs.presentedAudio == null)
                .put("native_release_confirmed", resources.nativeReleaseConfirmed)
        } catch (failure: AvcAacVerificationFailure) {
            result.put("status", "REJECTED")
                .put("verification_error", failure.code.name)
                .put("failed_frames", failedFrames(failure))
                .put("native_release_confirmed", resources.nativeReleaseConfirmed)
        } catch (failure: Throwable) {
            result.put("status", "ERROR")
                .put("exception", failure.javaClass.simpleName)
                .put("failed_frames", failedFrames(failure))
                .put("native_release_confirmed", resources.nativeReleaseConfirmed)
        }
        result.put("video_color_probe", probeVideoDecodedColor(mp4File))
        return result
    }

    private fun dryRunAacVerificationLedger(
        mp4File: File,
        expectedFrames: Long,
        width: Int,
        height: Int,
        fps: Int,
        stripEncoderDelay: Boolean = false,
    ): JSONObject {
        val result = JSONObject()
        try {
            val expected = buildAacExpectation(expectedFrames, width, height, fps)
            val tracks = RandomAccessFile(mp4File, "r").use { raf ->
                AvcAacMp4Probe.read(raf.channel, mp4File.length(), expected) { }
            }
            val sounTiming = tracks.single { it.kind == "soun" }
            val extractor = MediaExtractor()
            val decodeExtractor = MediaExtractor()
            var codec: MediaCodec? = null
            try {
                extractor.setDataSource(mp4File.path)
                val audioIdx = (0 until extractor.trackCount).first {
                    extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME) == MediaFormat.MIMETYPE_AUDIO_AAC
                }
                val format = extractor.getTrackFormat(audioIdx)
                extractor.selectTrack(audioIdx)
                val scanLedger = AvcAacSampleLedger(false, expected, sounTiming)
                val tmp = ByteBuffer.allocateDirect(1024 * 1024)
                while (extractor.sampleTrackIndex != -1) {
                    val sz = extractor.sampleSize
                    tmp.clear()
                    check(extractor.readSampleData(tmp, 0).toLong() == sz)
                    scanLedger.sample(extractor.sampleTime, sz, extractor.sampleFlags)
                    extractor.advance()
                }
                val scanned = scanLedger.finish()
                val pres = scanned.audioPresentation!!
                result.put("coordinates", pres.coordinates.name)
                    .put("start_frame", pres.startFrame).put("end_frame", pres.endFrame)
                    .put("presentation_duration_us", pres.durationUs)
                decodeExtractor.setDataSource(mp4File.path)
                decodeExtractor.selectTrack(audioIdx)
                val activeCodec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_AAC).also { codec = it }
                result.put("codec_name", activeCodec.name)
                activeCodec.configure(if (stripEncoderDelay) rawAacDecodeFormat(format) else format, null, null, 0)
                activeCodec.start()
                val decodeLedger = AvcAacAudioDecodeLedger(expected, scanned, AvcAacNativeAudioMapping.PCM_FOLLOWS_EXTRACTOR_WITH_VERIFIED_PRIMING)
                var queued = 0; var inputDone = false; val info = MediaCodec.BufferInfo()
                while (!decodeLedger.outputEos) {
                    if (!inputDone) {
                        val idx = activeCodec.dequeueInputBuffer(TIMEOUT_US)
                        if (idx >= 0) {
                            val buf = activeCodec.getInputBuffer(idx)!!
                            if (decodeExtractor.sampleTrackIndex == -1) {
                                activeCodec.queueInputBuffer(idx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                decodeLedger.inputEnd(); inputDone = true
                            } else {
                                val sz = decodeExtractor.sampleSize
                                val sample = AvcAacEncodedSample(decodeExtractor.sampleTime, sz.toInt(), decodeExtractor.sampleFlags)
                                buf.clear(); decodeExtractor.readSampleData(buf, 0)
                                activeCodec.queueInputBuffer(idx, 0, sz.toInt(), sample.ptsUs, 0)
                                decodeLedger.input(sample); queued++; decodeExtractor.advance()
                            }
                        }
                    }
                    val outIdx = activeCodec.dequeueOutputBuffer(info, TIMEOUT_US)
                    if (outIdx >= 0) {
                        val config = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                        val eos = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                        decodeLedger.output(info.presentationTimeUs, info.size, config, eos)
                        activeCodec.releaseOutputBuffer(outIdx, false)
                    }
                }
                val presented = decodeLedger.presentedAudio!!
                result.put("decoded_frames", decodeLedger.decodedFrames)
                    .put("presented_frames", presented.frames)
                    .put("presented_start_us", presented.startUs)
                    .put("presented_end_us", presented.endUs)
                requireIndependentAacMatches(expected.independentAudio!!, presented)
                result.put("status", "OK").put("matches_expected", true)
            } finally {
                try { codec?.stop() } catch (_: Throwable) { }
                try { codec?.release() } catch (_: Throwable) { }
                try { decodeExtractor.release() } catch (_: Throwable) { }
                extractor.release()
            }
        } catch (failure: AvcAacVerificationFailure) {
            result.put("status", "REJECTED").put("verification_error", failure.code.name)
                .put("failed_at", failure.stackTrace.firstOrNull()?.let { "${it.className.substringAfterLast('.')}:${it.lineNumber}" } ?: "UNKNOWN")
                .put("failed_frames", failedFrames(failure))
        } catch (failure: Throwable) {
            result.put("status", "ERROR").put("exception", failure.javaClass.simpleName)
                .put("failed_frames", failedFrames(failure))
        }
        return result
    }

    private fun inspectMp4Container(file: File): JSONObject {
        val out = JSONObject()
        val data = file.readBytes()
        fun u32(at: Int) = ((data[at].toLong() and 255) shl 24) or ((data[at + 1].toLong() and 255) shl 16) or
            ((data[at + 2].toLong() and 255) shl 8) or (data[at + 3].toLong() and 255)
        fun i32(at: Int) = u32(at).toInt()
        fun i64(at: Int) = (u32(at) shl 32) or u32(at + 4)
        fun boxes(from: Int, to: Int): List<Triple<String, Int, Int>> {
            val list = mutableListOf<Triple<String, Int, Int>>(); var at = from.toLong(); val end = to.toLong()
            while (at + 8L <= end) {
                val atInt = at.toInt()
                val shortSize = u32(atInt); val tag = String(data, atInt + 4, 4, Charsets.ISO_8859_1)
                val headerBytes = if (shortSize == 1L) 16L else 8L
                val length = when (shortSize) {
                    0L -> end - at
                    1L -> if (at + 16L <= end) i64(atInt + 8) else break
                    else -> shortSize
                }
                if (length < headerBytes || length > end - at) break
                val boxEnd = (at + length).toInt()
                list += Triple(tag, (at + headerBytes).toInt(), boxEnd); at += length
            }
            return list
        }
        val top = boxes(0, data.size)
        out.put("top_boxes", JSONArray(top.map { it.first }))
        val moov = top.firstOrNull { it.first == "moov" } ?: return out
        val moovKids = boxes(moov.second, moov.third)
        moovKids.firstOrNull { it.first == "mvhd" }?.let { m ->
            val v = data[m.second].toInt() and 255
            val scale = if (v == 0) u32(m.second + 12) else u32(m.second + 20)
            val dur = if (v == 0) u32(m.second + 16) else i64(m.second + 24)
            out.put("movie_timescale", scale).put("movie_duration_ticks", dur)
        }
        val traks = JSONArray()
        for (trak in moovKids.filter { it.first == "trak" }) {
            val tk = JSONObject(); val kids = boxes(trak.second, trak.third)
            kids.firstOrNull { it.first == "tkhd" }?.let { t ->
                val v = data[t.second].toInt() and 255
                tk.put("tkhd_duration_ticks", if (v == 0) u32(t.second + 20) else i64(t.second + 28))
            }
            val edits = JSONArray()
            kids.firstOrNull { it.first == "edts" }?.let { ed ->
                boxes(ed.second, ed.third).firstOrNull { it.first == "elst" }?.let { el ->
                    val v = data[el.second].toInt() and 255; val cnt = u32(el.second + 4).toInt()
                    val step = if (v == 0) 12 else 20
                    for (i in 0 until minOf(cnt, 4)) {
                        val p = el.second + 8 + i * step
                        val d = if (v == 0) u32(p) else i64(p)
                        val mt = if (v == 0) i32(p + 4).toLong() else i64(p + 8)
                        edits.put(JSONObject().put("duration_ticks", d).put("media_time_ticks", mt))
                    }
                }
            }
            tk.put("edits", edits)
            kids.firstOrNull { it.first == "mdia" }?.let { md ->
                val mk = boxes(md.second, md.third)
                mk.firstOrNull { it.first == "hdlr" }?.let { h ->
                    tk.put("kind", String(data, h.second + 8, 4, Charsets.ISO_8859_1))
                }
                mk.firstOrNull { it.first == "mdhd" }?.let { m ->
                    val v = data[m.second].toInt() and 255
                    tk.put("mdhd_timescale", if (v == 0) u32(m.second + 12) else u32(m.second + 20))
                    tk.put("mdhd_duration_ticks", if (v == 0) u32(m.second + 16) else i64(m.second + 24))
                }
                mk.firstOrNull { it.first == "minf" }?.let { mi ->
                    boxes(mi.second, mi.third).firstOrNull { it.first == "stbl" }?.let { st ->
                        val sk = boxes(st.second, st.third)
                        sk.firstOrNull { it.first == "stsz" }?.let { sz ->
                            tk.put("sample_count", u32(sz.second + 8))
                        }
                        sk.firstOrNull { it.first == "stts" }?.let { ts ->
                            val cnt = u32(ts.second + 4).toInt()
                            val entries = JSONArray()
                            for (i in 0 until minOf(cnt, 4)) {
                                val p = ts.second + 8 + i * 8
                                entries.put("${u32(p)}x${u32(p + 4)}")
                            }
                            tk.put("stts_entries", cnt).put("first_stts", entries)
                        }
                    }
                }
            }
            traks.put(tk)
        }
        return out.put("tracks", traks)
    }

    @androidx.annotation.OptIn(markerClass = [androidx.media3.common.util.UnstableApi::class])
    private class ChannelSeekableOutput(file: File) : SeekableMuxerOutput {
        private val raf = RandomAccessFile(file, "rw")
        private val ch = raf.channel
        override fun write(source: ByteBuffer): Int = ch.write(source)
        override fun getPosition(): Long = ch.position()
        override fun setPosition(position: Long) { ch.position(position) }
        override fun getSize(): Long = ch.size()
        override fun truncate(size: Long) { ch.truncate(size) }
        override fun isOpen(): Boolean = ch.isOpen
        override fun close() { raf.close() }
    }
}
