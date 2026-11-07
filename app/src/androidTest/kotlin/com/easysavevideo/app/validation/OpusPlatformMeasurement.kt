package com.easysavevideo.app.validation

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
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
        var bestLag = 0; var best = Double.NEGATIVE_INFINITY
        var refEnergy = 0.0
        for (i in from until to) { val r = chirp(i, frames).toDouble(); refEnergy += r * r }
        for (lag in -maxLag..maxLag) {
            var sum = 0.0
            for (i in from until to) {
                val at = i + lag
                if (at in decoded.indices) sum += decoded[at].toDouble() * chirp(i, frames)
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

    fun generateStereo(dir: File, seconds: Int = 2): Pair<File, JSONObject> {
        val width = 320; val height = 240; val fps = 30; val channels = 2; val rate = 48_000
        val pcmFrames = seconds * rate
        val meta = JSONObject().put("width", width).put("height", height).put("fps", fps)
            .put("video_codec", "video/x-vnd.on2.vp8").put("video_bitrate", 500_000)
            .put("audio_codec", "audio/opus").put("audio_bitrate", 96_000).put("channels", channels)
            .put("sample_rate", rate).put("fed_pcm_frames", pcmFrames).put("duration_s", seconds)
            .put("signal", "linear chirp 200-2000 Hz, amplitude 8000, R = -L")
        val video = encodeVideo(width, height, fps, seconds * fps, meta)
        val audio = encodeAudio(channels, rate, pcmFrames, meta)
        val file = File(dir, "synthetic_stereo_${seconds}s.webm")
        val muxer = MediaMuxer(file.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_WEBM)
        try {
            val v = muxer.addTrack(video.first); val a = muxer.addTrack(audio.first)
            muxer.start()
            val samples = video.second.map { Triple(v, it.first, it.second) } + audio.second.map { Triple(a, it.first, it.second) }
            for ((track, info, bytes) in samples.sortedBy { it.second.presentationTimeUs }) {
                muxer.writeSampleData(track, ByteBuffer.wrap(bytes), info)
            }
            muxer.stop()
        } finally { muxer.release() }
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

    private fun encodeAudio(channels: Int, rate: Int, pcmFrames: Int, meta: JSONObject):
        Pair<MediaFormat, List<Pair<MediaCodec.BufferInfo, ByteArray>>> {
        val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_OPUS, rate, channels).apply {
            setInteger(MediaFormat.KEY_BIT_RATE, 96_000)
        }
        val name = MediaCodecList(MediaCodecList.REGULAR_CODECS).findEncoderForFormat(format) ?: error("NO_OPUS_ENCODER")
        meta.put("audio_encoder", name)
        val chunk = 960 // 20 ms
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
}
