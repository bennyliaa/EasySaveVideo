package com.easysavevideo.app.save

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import com.easysavevideo.save.SaveError
import java.io.File
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.UUID

internal data class PartialSalvagedVideo(
    val file: File,
    val sizeBytes: Long,
    val sha256: String,
    val durationMillis: Long,
    val width: Int?,
    val height: Int?,
)

/**
 * Salvages playable video+audio portions from mid-download failures (partial HLS segments or
 * faststart/fragmented Direct MP4 prefixes) using private file descriptors only. Never leaves
 * temporary files or leaked native instances behind on failure.
 */
internal object PartialFailedVideoSalvager {
    val SALVAGEABLE_FAILURE_ERRORS: Set<SaveError> = setOf(
        SaveError.NETWORK_TIMEOUT,
        SaveError.NETWORK_UNAVAILABLE,
        SaveError.WIFI_REQUIRED,
        SaveError.HTTP_FAILURE,
        SaveError.HTTP_NOT_FOUND,
        SaveError.HTTP_REJECTED,
        SaveError.INCOMPLETE_TRANSFER,
        SaveError.RATE_LIMITED,
        SaveError.RETRY_EXHAUSTED,
        SaveError.DEADLINE_EXCEEDED,
        SaveError.EXPIRED_RESOURCE,
        SaveError.RESOURCE_CHANGED,
        SaveError.BYTE_LIMIT_EXCEEDED,
        SaveError.AUTHENTICATION_REQUIRED,
        SaveError.INVALID_RANGE,
        SaveError.TLS_REJECTED,
        SaveError.UNKNOWN_TECHNICAL_ERROR,
    )

    fun salvagePlayableMp4(
        sourceFile: File,
        workDir: File,
        alreadyRemuxed: Boolean,
    ): PartialSalvagedVideo? {
        if (!sourceFile.isFile || sourceFile.length() <= 0L) return null
        if (alreadyRemuxed) {
            return inspectPlayableMp4(sourceFile)
        }
        val remuxed = File(workDir, "${UUID.randomUUID()}.salvage.mp4")
        val maxPtsDeltaUs = try {
            remuxTruncatedContainerToMp4(sourceFile, remuxed)
        } catch (_: Exception) {
            -1L
        }
        if (maxPtsDeltaUs < 0L || !remuxed.isFile || remuxed.length() <= 0L) {
            runCatching { remuxed.delete() }
            return null
        }
        val probed = inspectPlayableMp4(remuxed, fallbackDurationUs = maxPtsDeltaUs)
        if (probed == null) {
            runCatching { remuxed.delete() }
        }
        return probed
    }

    /**
     * Fallback remuxer for partially downloaded MPEG-TS HLS segments when strict timeline bounds reject
     * a truncated final segment. Returns true if a playable MP4 was written to [outputMp4].
     */
    fun remuxTsSegmentsToMp4(segmentFiles: List<File>, outputMp4: File): Boolean {
        val validFiles = segmentFiles.filter { it.isFile && it.length() > 0L }
        if (validFiles.isEmpty()) return false
        var muxer: MediaMuxer? = null
        var muxStarted = false
        var outVideoTrack = -1
        var outAudioTrack = -1
        var videoMime: String? = null
        var audioMime: String? = null
        var videoSamples = 0L
        var cumulativeOffsetUs = 0L
        val buffer = ByteBuffer.allocateDirect(512 * 1024)
        val info = MediaCodec.BufferInfo()
        try {
            muxer = MediaMuxer(outputMp4.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            for (segFile in validFiles) {
                val extractor = MediaExtractor()
                try {
                    FileInputStream(segFile).use { fis ->
                        extractor.setDataSource(fis.fd, 0L, segFile.length())
                    }
                    val srcVideoTrack = findTrack(extractor, "video/") ?: continue
                    val srcAudioTrack = findTrack(extractor, "audio/")
                    val vFormat = extractor.getTrackFormat(srcVideoTrack)
                    val aFormat = srcAudioTrack?.let { extractor.getTrackFormat(it) }
                    val vMime = vFormat.getString(MediaFormat.KEY_MIME) ?: continue
                    val aMime = aFormat?.getString(MediaFormat.KEY_MIME)
                    if (!muxStarted) {
                        videoMime = vMime
                        outVideoTrack = muxer.addTrack(vFormat)
                        if (srcAudioTrack != null && aFormat != null && aMime != null) {
                            audioMime = aMime
                            outAudioTrack = runCatching { muxer.addTrack(aFormat) }.getOrDefault(-1)
                        }
                        if (vFormat.containsKey(MediaFormat.KEY_ROTATION)) {
                            runCatching { muxer.setOrientationHint(vFormat.getInteger(MediaFormat.KEY_ROTATION)) }
                        }
                        muxer.start()
                        muxStarted = true
                    } else if (videoMime != vMime || (outAudioTrack >= 0 && aMime != null && audioMime != aMime)) {
                        // Ignore an incompatible trailing rendition mismatch rather than discarding earlier valid video.
                        break
                    }

                    extractor.selectTrack(srcVideoTrack)
                    if (srcAudioTrack != null && outAudioTrack >= 0) {
                        extractor.selectTrack(srcAudioTrack)
                    }

                    var segMinPtsUs = Long.MAX_VALUE
                    var segMaxPtsUs = Long.MIN_VALUE
                    var firstReadPts = true
                    var segBaseShiftUs = 0L
                    while (true) {
                        val srcTrack = extractor.sampleTrackIndex
                        if (srcTrack < 0) break
                        buffer.clear()
                        val sampleSize = extractor.readSampleData(buffer, 0)
                        if (sampleSize < 0) break
                        val rawPtsUs = extractor.sampleTime
                        if (rawPtsUs < 0L) {
                            if (!extractor.advance()) break
                            continue
                        }
                        if (firstReadPts) {
                            firstReadPts = false
                            // Normalize each segment's timestamp relative to our monotonic timeline when discontinuities happen.
                            segBaseShiftUs = if (rawPtsUs < cumulativeOffsetUs) cumulativeOffsetUs - rawPtsUs else 0L
                        }
                        val outPtsUs = (rawPtsUs + segBaseShiftUs).coerceAtLeast(0L)
                        val dstTrack = when (srcTrack) {
                            srcVideoTrack -> outVideoTrack
                            srcAudioTrack -> outAudioTrack
                            else -> -1
                        }
                        if (dstTrack >= 0 && sampleSize > 0) {
                            info.offset = 0
                            info.size = sampleSize
                            info.presentationTimeUs = outPtsUs
                            info.flags = extractor.sampleFlags
                            muxer.writeSampleData(dstTrack, buffer, info)
                            if (dstTrack == outVideoTrack) videoSamples++
                            if (outPtsUs < segMinPtsUs) segMinPtsUs = outPtsUs
                            if (outPtsUs > segMaxPtsUs) segMaxPtsUs = outPtsUs
                        }
                        if (!extractor.advance()) break
                    }
                    if (segMaxPtsUs >= segMinPtsUs) {
                        cumulativeOffsetUs = maxOf(cumulativeOffsetUs, segMaxPtsUs + 33_333L)
                    }
                } finally {
                    runCatching { extractor.release() }
                }
            }
            if (muxStarted) {
                runCatching { muxer.stop() }
            }
        } catch (_: Exception) {
            return false
        } finally {
            runCatching { muxer?.release() }
        }
        return muxStarted && videoSamples > 0L && outputMp4.isFile && outputMp4.length() > 0L
    }

    private fun remuxTruncatedContainerToMp4(sourceFile: File, outputMp4: File): Long {
        val extractor = MediaExtractor()
        var muxer: MediaMuxer? = null
        var muxStarted = false
        var videoSamples = 0L
        var minPtsUs = Long.MAX_VALUE
        var maxPtsUs = Long.MIN_VALUE
        try {
            FileInputStream(sourceFile).use { fis ->
                extractor.setDataSource(fis.fd, 0L, sourceFile.length())
            }
            val srcVideoTrack = findTrack(extractor, "video/") ?: return -1L
            val srcAudioTrack = findTrack(extractor, "audio/")
            val vFormat = extractor.getTrackFormat(srcVideoTrack)
            muxer = MediaMuxer(outputMp4.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            val dstVideoTrack = muxer.addTrack(vFormat)
            if (vFormat.containsKey(MediaFormat.KEY_ROTATION)) {
                runCatching { muxer.setOrientationHint(vFormat.getInteger(MediaFormat.KEY_ROTATION)) }
            }
            val dstAudioTrack = srcAudioTrack?.let { aIdx ->
                runCatching { muxer.addTrack(extractor.getTrackFormat(aIdx)) }.getOrDefault(-1)
            } ?: -1
            extractor.selectTrack(srcVideoTrack)
            if (srcAudioTrack != null && dstAudioTrack >= 0) {
                extractor.selectTrack(srcAudioTrack)
            }
            muxer.start()
            muxStarted = true

            val buffer = ByteBuffer.allocateDirect(512 * 1024)
            val info = MediaCodec.BufferInfo()
            while (true) {
                val track = extractor.sampleTrackIndex
                if (track < 0) break
                buffer.clear()
                val size = try {
                    extractor.readSampleData(buffer, 0)
                } catch (_: Exception) {
                    break
                }
                if (size < 0) break
                val ptsUs = extractor.sampleTime
                if (ptsUs < 0L) {
                    if (!extractor.advance()) break
                    continue
                }
                val dstTrack = when (track) {
                    srcVideoTrack -> dstVideoTrack
                    srcAudioTrack -> dstAudioTrack
                    else -> -1
                }
                if (dstTrack >= 0 && size > 0) {
                    info.offset = 0
                    info.size = size
                    info.presentationTimeUs = ptsUs
                    info.flags = extractor.sampleFlags
                    muxer.writeSampleData(dstTrack, buffer, info)
                    if (dstTrack == dstVideoTrack) {
                        videoSamples++
                        if (ptsUs < minPtsUs) minPtsUs = ptsUs
                        if (ptsUs > maxPtsUs) maxPtsUs = ptsUs
                    }
                }
                val advanced = try {
                    extractor.advance()
                } catch (_: Exception) {
                    false
                }
                if (!advanced) break
            }
            if (muxStarted) {
                runCatching { muxer.stop() }
            }
            if (videoSamples <= 0L) return -1L
            return if (maxPtsUs > minPtsUs) (maxPtsUs - minPtsUs) else 100_000L
        } catch (_: Exception) {
            if (muxStarted) {
                runCatching { muxer?.stop() }
            }
            return if (videoSamples > 0L && outputMp4.isFile && outputMp4.length() > 0L) {
                if (maxPtsUs > minPtsUs) (maxPtsUs - minPtsUs) else 100_000L
            } else -1L
        } finally {
            runCatching { muxer?.release() }
            runCatching { extractor.release() }
        }
    }

    private fun inspectPlayableMp4(file: File, fallbackDurationUs: Long = 0L): PartialSalvagedVideo? {
        if (!file.isFile || file.length() <= 0L) return null
        val retriever = MediaMetadataRetriever()
        var hasVideo = false
        var durationMs = 0L
        var width: Int? = null
        var height: Int? = null
        try {
            FileInputStream(file).use { fis ->
                retriever.setDataSource(fis.fd, 0L, file.length())
            }
            hasVideo = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO)
                ?.equals("yes", ignoreCase = true) == true
            val probedDuration = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            durationMs = if (probedDuration > 0L) probedDuration else (fallbackDurationUs / 1_000L)
            val w = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull()
            val h = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull()
            if (w != null && w > 0 && h != null && h > 0) {
                width = w
                height = h
            }
        } catch (_: Exception) {
            return null
        } finally {
            runCatching { retriever.release() }
        }
        if (!hasVideo || durationMs <= 0L) return null
        val sha = sha256Hex(file) ?: return null
        return PartialSalvagedVideo(
            file = file,
            sizeBytes = file.length(),
            sha256 = sha,
            durationMillis = durationMs,
            width = width,
            height = height,
        )
    }

    private fun findTrack(extractor: MediaExtractor, mimePrefix: String): Int? {
        for (i in 0 until extractor.trackCount) {
            val mime = extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME) ?: continue
            if (mime.startsWith(mimePrefix)) return i
        }
        return null
    }

    private fun sha256Hex(file: File): String? = try {
        val digest = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(16 * 1024)
        FileInputStream(file).use { input ->
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                digest.update(buf, 0, n)
            }
        }
        digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
    } catch (_: Exception) {
        null
    }
}
