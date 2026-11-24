package com.easysavevideo.app.save

import com.easysavevideo.core.model.TaskMethod
import com.easysavevideo.library.MediaItem
import com.easysavevideo.save.MediaCommitReceipt
import com.easysavevideo.save.SaveRecord
import java.util.Locale
import kotlin.math.roundToInt
import kotlin.math.roundToLong

internal val PLAYER_SPEED_OPTIONS = listOf(0.5f, 0.75f, 1.0f, 1.25f, 1.5f, 2.0f)

internal enum class PlayerAspectMode {
    FIT,
    FILL,
    WIDE_16_9;

    fun next(): PlayerAspectMode = entries[(ordinal + 1) % entries.size]
}

internal enum class DoubleTapZone { REWIND, TOGGLE_PLAY, FORWARD }

enum class PlaybackSourceKind { DIRECT_DOWNLOAD, STREAM_DOWNLOAD, RECORDING, LIBRARY }

internal data class VideoFrameSize(val width: Float, val height: Float)

internal data class VideoViewportLayout(
    val clipWidth: Float,
    val clipHeight: Float,
    val contentWidth: Float,
    val contentHeight: Float,
)

data class PlaybackMediaInfo(
    val title: String? = null,
    val sourceKind: PlaybackSourceKind = PlaybackSourceKind.LIBRARY,
    val sizeBytes: Long? = null,
    val durationMillis: Long? = null,
    val width: Int? = null,
    val height: Int? = null,
    val audioTrackCount: Int? = null,
    val createdAtMillis: Long? = null,
    val playlistIndex: Int = 0,
    val playlistCount: Int = 1,
)

/** Overflow-safe seek bounds, formatting, aspect math, and gesture helpers for video playback. */
internal object PreviewSeekPolicy {
    fun target(positionMillis: Int, durationMillis: Int, deltaMillis: Int): Long =
        (positionMillis.toLong().coerceAtLeast(0) + deltaMillis.toLong())
            .coerceIn(0L, durationMillis.toLong().coerceAtLeast(0))

    fun clamp(positionMillis: Long, durationMillis: Long): Long {
        val safeDuration = durationMillis.coerceAtLeast(0L)
        return positionMillis.coerceIn(0L, safeDuration)
    }

    fun fraction(positionMillis: Long, durationMillis: Long): Float {
        if (durationMillis <= 0L) return 0f
        return (clamp(positionMillis, durationMillis).toDouble() / durationMillis.toDouble())
            .toFloat()
            .coerceIn(0f, 1f)
    }

    fun fromFraction(fraction: Float, durationMillis: Long): Long {
        if (durationMillis <= 0L) return 0L
        val clamped = fraction.takeIf { it.isFinite() }?.coerceIn(0f, 1f) ?: 0f
        return (clamped.toDouble() * durationMillis.toDouble()).roundToLong().coerceIn(0L, durationMillis)
    }

    fun formatTimestamp(millis: Long): String {
        val totalSeconds = (millis.coerceAtLeast(0L)) / 1_000L
        val seconds = totalSeconds % 60L
        val minutes = (totalSeconds / 60L) % 60L
        val hours = totalSeconds / 3_600L
        return if (hours > 0L) {
            String.format(Locale.US, "%d:%02d:%02d", hours, minutes, seconds)
        } else {
            String.format(Locale.US, "%02d:%02d", minutes, seconds)
        }
    }

    fun formatSpeedMultiplier(speed: Float): String {
        val normalized = (speed.takeIf { it.isFinite() } ?: 1.0f).coerceIn(0.25f, 4.0f)
        val hundredths = (normalized * 100f).roundToInt()
        val label = if (hundredths % 10 == 0) {
            String.format(Locale.US, "%.1f", hundredths / 100f)
        } else {
            String.format(Locale.US, "%.2f", hundredths / 100f)
        }
        return "$label\u00D7"
    }

    fun computeVideoFrameSize(
        containerW: Float,
        containerH: Float,
        videoRatio: Float,
        mode: PlayerAspectMode,
    ): VideoFrameSize = computeVideoViewportLayout(containerW, containerH, videoRatio, mode).let {
        VideoFrameSize(it.contentWidth, it.contentHeight)
    }

    fun computeVideoViewportLayout(
        containerW: Float,
        containerH: Float,
        videoRatio: Float,
        mode: PlayerAspectMode,
    ): VideoViewportLayout {
        if (!containerW.isFinite() || !containerH.isFinite() || containerW <= 0f || containerH <= 0f) {
            return VideoViewportLayout(0f, 0f, 0f, 0f)
        }
        val safeVideoRatio = (videoRatio.takeIf { it.isFinite() } ?: (16f / 9f)).coerceIn(0.25f, 4f)
        return when (mode) {
            PlayerAspectMode.FIT -> {
                val fitted = fitAspect(containerW, containerH, safeVideoRatio)
                VideoViewportLayout(fitted.width, fitted.height, fitted.width, fitted.height)
            }
            PlayerAspectMode.FILL -> {
                val covered = coverAspect(containerW, containerH, safeVideoRatio)
                VideoViewportLayout(containerW, containerH, covered.width, covered.height)
            }
            PlayerAspectMode.WIDE_16_9 -> {
                val cinemaFrame = fitAspect(containerW, containerH, 16f / 9f)
                val covered = coverAspect(cinemaFrame.width, cinemaFrame.height, safeVideoRatio)
                VideoViewportLayout(cinemaFrame.width, cinemaFrame.height, covered.width, covered.height)
            }
        }
    }

    fun resolveDoubleTapZone(tapX: Float, width: Float): DoubleTapZone {
        if (!width.isFinite() || width <= 0f) return DoubleTapZone.TOGGLE_PLAY
        val fraction = (tapX / width).coerceIn(0f, 1f)
        return when {
            fraction < 0.35f -> DoubleTapZone.REWIND
            fraction > 0.65f -> DoubleTapZone.FORWARD
            else -> DoubleTapZone.TOGGLE_PLAY
        }
    }

    fun computeGestureSeekDeltaMillis(dragDxPx: Float, stageWidthPx: Float, durationMillis: Long): Long {
        if (!dragDxPx.isFinite() || !stageWidthPx.isFinite() || stageWidthPx <= 0f || durationMillis <= 0L) return 0L
        val spanMillis = minOf(durationMillis, 90_000L).coerceAtLeast(minOf(durationMillis, 10_000L))
        return ((dragDxPx / stageWidthPx) * spanMillis.toFloat()).roundToLong()
    }

    fun computeVerticalGestureLevel(startLevel: Float, dragDyPx: Float, stageHeightPx: Float): Float {
        val base = startLevel.takeIf { it.isFinite() }?.coerceIn(0f, 1f) ?: 0.5f
        if (!dragDyPx.isFinite() || !stageHeightPx.isFinite() || stageHeightPx <= 0f) return base
        val sensitivityDistance = stageHeightPx * 0.60f
        return (base - dragDyPx / sensitivityDistance).coerceIn(0f, 1f)
    }

    private fun fitAspect(maxW: Float, maxH: Float, targetRatio: Float): VideoFrameSize {
        val byHeightWidth = maxH * targetRatio
        return if (byHeightWidth <= maxW) {
            VideoFrameSize(byHeightWidth, maxH)
        } else {
            VideoFrameSize(maxW, maxW / targetRatio)
        }
    }

    private fun coverAspect(minW: Float, minH: Float, targetRatio: Float): VideoFrameSize {
        val byHeightWidth = minH * targetRatio
        return if (byHeightWidth >= minW) {
            VideoFrameSize(byHeightWidth, minH)
        } else {
            VideoFrameSize(minW, minW / targetRatio)
        }
    }
}

internal fun MediaItem.toPlaybackMediaInfo(
    playlistIndex: Int = 0,
    playlistCount: Int = 1,
): PlaybackMediaInfo = PlaybackMediaInfo(
    title = displayName,
    sourceKind = PlaybackSourceKind.LIBRARY,
    sizeBytes = sizeBytes,
    durationMillis = durationMillis,
    width = width,
    height = height,
    audioTrackCount = null,
    createdAtMillis = createdAtMillis,
    playlistIndex = playlistIndex.coerceAtLeast(0),
    playlistCount = playlistCount.coerceAtLeast(1),
)

internal fun SaveRecord?.toPlaybackMediaInfo(
    receipt: MediaCommitReceipt,
    libraryItem: MediaItem? = null,
): PlaybackMediaInfo {
    val verification = this?.verification
    val sourceKind = when (this?.request?.method) {
        TaskMethod.DIRECT -> PlaybackSourceKind.DIRECT_DOWNLOAD
        TaskMethod.STREAM -> PlaybackSourceKind.STREAM_DOWNLOAD
        TaskMethod.RECORD -> PlaybackSourceKind.RECORDING
        else -> PlaybackSourceKind.LIBRARY
    }
    return PlaybackMediaInfo(
        title = libraryItem?.displayName,
        sourceKind = sourceKind,
        sizeBytes = verification?.sizeBytes ?: libraryItem?.sizeBytes ?: receipt.sizeBytes,
        durationMillis = verification?.durationMillis ?: libraryItem?.durationMillis,
        width = verification?.width ?: libraryItem?.width,
        height = verification?.height ?: libraryItem?.height,
        audioTrackCount = verification?.audioTrackCount,
        createdAtMillis = libraryItem?.createdAtMillis,
        playlistIndex = 0,
        playlistCount = 1,
    )
}
