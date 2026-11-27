package com.easysavevideo.app.save

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.os.Handler
import android.os.Looper
import android.view.Surface
import androidx.compose.runtime.Composable
import com.easysavevideo.app.library.thumbnail.OrdinaryMediaNativeResources
import com.easysavevideo.library.MediaReadRef
import com.easysavevideo.save.MediaCommitReceipt
import java.io.FileInputStream
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs

/** Shared exclusion with recording. A hung native close keeps its owner and descriptor alive. */
object VerifiedMediaPreviewResources {
    private val owner = AtomicReference<PublishedPreviewSession?>(null)
    @Volatile var requiresRestart: Boolean = false
        private set
    val isOccupied: Boolean get() = owner.get() != null
    internal fun claim(session: PublishedPreviewSession): Boolean {
        if (requiresRestart || !OrdinaryMediaNativeResources.claim(session)) return false
        if (owner.compareAndSet(null, session)) return true
        OrdinaryMediaNativeResources.released(session)
        return false
    }
    internal fun released(session: PublishedPreviewSession) {
        if (owner.compareAndSet(session, null)) OrdinaryMediaNativeResources.released(session)
    }
    internal fun unconfirmed() { requiresRestart = true; OrdinaryMediaNativeResources.unconfirmed() }
}

/** Opens only through the published-receipt storage API; no path, URL, staging, or provisional ID. */
@Composable
fun VerifiedMediaPreview(
    receipt: MediaCommitReceipt,
    isForeground: Boolean,
    openPublishedMedia: (MediaCommitReceipt) -> FileInputStream,
    onBack: () -> Unit,
    onReleaseUnconfirmed: () -> Unit,
    mediaInfo: PlaybackMediaInfo? = null,
) {
    CinemaVideoPlayerScreen(
        identity = receipt,
        isForeground = isForeground,
        openPublishedMedia = { openPublishedMedia(receipt) },
        onBack = onBack,
        onReleaseUnconfirmed = onReleaseUnconfirmed,
        mediaInfo = mediaInfo ?: PlaybackMediaInfo(
            sourceKind = PlaybackSourceKind.DIRECT_DOWNLOAD,
            sizeBytes = receipt.sizeBytes,
        ),
    )
}

/** An exact current catalog read capability. Never accepts caller-controlled paths or URIs. */
@Composable
fun LibraryMediaPreview(
    reference: MediaReadRef,
    isForeground: Boolean,
    openPublishedMedia: (MediaReadRef) -> FileInputStream,
    onBack: () -> Unit,
    onReleaseUnconfirmed: () -> Unit,
    mediaInfo: PlaybackMediaInfo? = null,
    onPrevious: (() -> Unit)? = null,
    onNext: (() -> Unit)? = null,
    onLoopToFirst: (() -> Unit)? = null,
    onShare: (() -> Unit)? = null,
    onExport: (() -> Unit)? = null,
    onEdit: (() -> Unit)? = null,
) {
    CinemaVideoPlayerScreen(
        identity = reference,
        isForeground = isForeground,
        openPublishedMedia = { openPublishedMedia(reference) },
        onBack = onBack,
        onReleaseUnconfirmed = onReleaseUnconfirmed,
        mediaInfo = mediaInfo ?: PlaybackMediaInfo(sourceKind = PlaybackSourceKind.LIBRARY),
        onPrevious = onPrevious,
        onNext = onNext,
        onLoopToFirst = onLoopToFirst,
        onShare = onShare,
        onExport = onExport,
        onEdit = onEdit,
    )
}

/** Caller must supply an explicit current published reference and retire this body when hidden. */
@Composable
fun InlineLibraryMediaPreview(
    reference: MediaReadRef,
    isForeground: Boolean,
    openPublishedMedia: (MediaReadRef) -> FileInputStream,
    onReleaseUnconfirmed: () -> Unit,
) {
    CompactInlineVideoPlayer(
        identity = reference,
        isForeground = isForeground,
        openPublishedMedia = { openPublishedMedia(reference) },
        onReleaseUnconfirmed = onReleaseUnconfirmed,
    )
}

internal enum class PreviewPlayback { OPENING, READY, PLAYING, PAUSED, ENDED, CLOSED, FAILED }

/** All platform calls run off the UI thread, with one bounded owner lane and no release timeout lie. */
internal class PublishedPreviewSession(
    private val openPublishedMedia: () -> FileInputStream,
    onState: (PreviewPlayback) -> Unit,
    onSize: (Int, Int) -> Unit,
    onReleaseUnconfirmed: () -> Unit,
    onProgress: (Long, Long) -> Unit = { _, _ -> },
    onSpeedChanged: (Float) -> Unit = {},
    private val autoPlayOnPrepared: Boolean = false,
    appContext: Context? = null,
) : AutoCloseable {
    private val main = Handler(Looper.getMainLooper())
    private val audioManager = appContext?.getSystemService(AudioManager::class.java)
    private val closing = AtomicBoolean(false)
    private val released = AtomicBoolean(false)
    private val started = AtomicBoolean(false)
    private val failureReported = AtomicBoolean(false)
    private val failed = AtomicBoolean(false)
    private val pendingPoll = AtomicBoolean(false)
    private val seekScheduled = AtomicBoolean(false)
    private val pendingSeekTarget = AtomicReference<Pair<Long, Boolean>?>(null)

    private var stateListener: ((PreviewPlayback) -> Unit)? = onState
    private var sizeListener: ((Int, Int) -> Unit)? = onSize
    private var releaseFailureListener: (() -> Unit)? = onReleaseUnconfirmed
    private var progressListener: ((Long, Long) -> Unit)? = onProgress
    private var speedListener: ((Float) -> Unit)? = onSpeedChanged

    private var stream: FileInputStream? = null
    private var attachedSurface: Surface? = null
    private var player: MediaPlayer? = null
    private var audioFocusRequest: AudioFocusRequest? = null
    private var prepared = false
    private var completed = false
    private var durationMillis = 0L
    private var desiredMuted = false
    private var desiredLooping = false
    private var desiredSpeed = 1.0f
    private var speedApplied = false

    private val claimed = VerifiedMediaPreviewResources.claim(this)
    private val lane = ThreadPoolExecutor(
        1, 1, 0L, TimeUnit.MILLISECONDS,
        ArrayBlockingQueue<Runnable>(32),
        { command -> Thread(command, "esv-published-preview").apply { isDaemon = true } },
        ThreadPoolExecutor.AbortPolicy(),
    )

    fun attachSurface(surface: Surface) {
        if (!claimed || closing.get()) {
            runCatching { surface.release() }
            emit(PreviewPlayback.FAILED)
            return
        }
        if (!started.compareAndSet(false, true)) {
            runCatching { surface.release() }
            return
        }
        attachedSurface = surface
        submit {
            try {
                val input = openPublishedMedia()
                stream = input
                if (closing.get()) return@submit
                val media = MediaPlayer()
                player = media
                media.setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                        .setAllowedCapturePolicy(AudioAttributes.ALLOW_CAPTURE_BY_NONE)
                        .build(),
                )
                media.setDataSource(input.fd, 0, input.channel.size())
                media.setSurface(surface)
                media.setOnPreparedListener { ready ->
                    submit {
                        if (!closing.get()) {
                            prepared = true
                            completed = false
                            val width = ready.videoWidth
                            val height = ready.videoHeight
                            val dur = ready.duration.toLong().coerceAtLeast(0L)
                            durationMillis = dur
                            applyVolumeLocked(ready)
                            runCatching { ready.isLooping = desiredLooping }
                            main.post {
                                sizeListener?.invoke(width, height)
                                progressListener?.invoke(0L, dur)
                            }
                            if (autoPlayOnPrepared) {
                                if (!desiredMuted) requestAudioFocusLocked()
                                try {
                                    ready.start()
                                    applySpeedIfModifiedLocked(ready)
                                    emit(PreviewPlayback.PLAYING)
                                } catch (_: Exception) {
                                    fail()
                                }
                            } else {
                                runCatching { ready.seekTo(0L, MediaPlayer.SEEK_CLOSEST_SYNC) }
                                emit(PreviewPlayback.READY)
                            }
                        }
                    }
                }
                media.setOnCompletionListener { finished ->
                    submit {
                        if (!closing.get()) {
                            val loopingNow = runCatching { finished.isLooping }.getOrDefault(false)
                            if (loopingNow) {
                                emitProgress(0L, durationMillis)
                            } else {
                                completed = true
                                abandonAudioFocusLocked()
                                emitProgress(durationMillis, durationMillis)
                                emit(PreviewPlayback.ENDED)
                            }
                        }
                    }
                }
                media.setOnErrorListener { _, _, _ -> fail(); true }
                media.prepareAsync()
            } catch (_: Exception) {
                fail()
            }
        }
    }

    fun play() = submit {
        if (prepared && !closing.get()) {
            try {
                val media = player ?: return@submit
                if (completed || (durationMillis > 0L && media.currentPosition.toLong() >= durationMillis - 150L)) {
                    runCatching { media.seekTo(0L, MediaPlayer.SEEK_CLOSEST_SYNC) }
                    emitProgress(0L, durationMillis)
                }
                completed = false
                if (!desiredMuted) requestAudioFocusLocked()
                media.start()
                applySpeedIfModifiedLocked(media)
                emit(PreviewPlayback.PLAYING)
            } catch (_: Exception) {
                fail()
            }
        }
    }

    fun pause() = submit {
        if (prepared && !closing.get()) {
            try {
                player?.pause()
                abandonAudioFocusLocked()
                val media = player
                if (media != null) {
                    val pos = runCatching { media.currentPosition.toLong() }.getOrDefault(0L)
                    emitProgress(pos, durationMillis)
                }
                emit(PreviewPlayback.PAUSED)
            } catch (_: Exception) {
                fail()
            }
        }
    }

    fun restart() = submit {
        if (prepared && !closing.get()) {
            try {
                val media = player ?: return@submit
                completed = false
                if (!desiredMuted) requestAudioFocusLocked()
                media.seekTo(0L, MediaPlayer.SEEK_CLOSEST_SYNC)
                media.start()
                applySpeedIfModifiedLocked(media)
                emitProgress(0L, durationMillis)
                emit(PreviewPlayback.PLAYING)
            } catch (_: Exception) {
                fail()
            }
        }
    }

    fun seekBy(deltaMillis: Int) = submit {
        if (prepared && !closing.get()) {
            try {
                player?.let { media ->
                    completed = false
                    val dur = media.duration.toLong().coerceAtLeast(0L)
                    durationMillis = dur
                    val target = PreviewSeekPolicy.target(media.currentPosition, media.duration, deltaMillis)
                    media.seekTo(target, MediaPlayer.SEEK_CLOSEST_SYNC)
                    emitProgress(target, dur)
                }
            } catch (_: Exception) {
                fail()
            }
        }
    }

    fun seekTo(targetMillis: Long, exact: Boolean = false) {
        if (closing.get()) return
        pendingSeekTarget.set(targetMillis.coerceAtLeast(0L) to exact)
        if (!seekScheduled.compareAndSet(false, true)) return
        submit {
            try {
                while (!closing.get()) {
                    val next = pendingSeekTarget.getAndSet(null) ?: break
                    val media = player
                    if (!prepared || media == null) break
                    completed = false
                    val dur = durationMillis.takeIf { it > 0L }
                        ?: runCatching { media.duration.toLong() }.getOrDefault(0L).coerceAtLeast(0L)
                    durationMillis = dur
                    val clamped = PreviewSeekPolicy.clamp(next.first, dur)
                    val mode = if (next.second) MediaPlayer.SEEK_CLOSEST else MediaPlayer.SEEK_CLOSEST_SYNC
                    runCatching { media.seekTo(clamped, mode) }
                        .onFailure { runCatching { media.seekTo(clamped.toInt()) } }
                    emitProgress(clamped, dur)
                }
            } finally {
                seekScheduled.set(false)
                val leftover = pendingSeekTarget.getAndSet(null)
                if (leftover != null && prepared && !closing.get()) {
                    seekTo(leftover.first, leftover.second)
                }
            }
        }
    }

    fun pollPosition() {
        if (!prepared || closing.get()) return
        if (!pendingPoll.compareAndSet(false, true)) return
        submit {
            try {
                if (prepared && !closing.get()) {
                    val media = player ?: return@submit
                    val pos = runCatching { media.currentPosition.toLong() }.getOrDefault(0L).coerceAtLeast(0L)
                    val dur = runCatching { media.duration.toLong() }.getOrDefault(-1L)
                    if (dur >= 0L) durationMillis = dur
                    emitProgress(pos, durationMillis)
                }
            } finally {
                pendingPoll.set(false)
            }
        }
    }

    fun setMuted(muted: Boolean) = submit {
        desiredMuted = muted
        if (closing.get()) return@submit
        val media = player
        if (prepared && media != null) {
            applyVolumeLocked(media)
            if (muted) abandonAudioFocusLocked()
            else if (runCatching { media.isPlaying }.getOrDefault(false)) requestAudioFocusLocked()
        }
    }

    fun setLooping(looping: Boolean) = submit {
        desiredLooping = looping
        if (closing.get()) return@submit
        if (prepared) runCatching { player?.isLooping = looping }
    }

    fun setSpeed(speed: Float) {
        val normalized = speed.coerceIn(0.5f, 2.0f)
        desiredSpeed = normalized
        main.post { speedListener?.invoke(normalized) }
        submit {
            val media = player
            if (prepared && media != null && !closing.get()) {
                // Calling setPlaybackParams while paused auto-resumes MediaPlayer on Android; defer until play().
                val playing = runCatching { media.isPlaying }.getOrDefault(false)
                if (playing) applySpeedIfModifiedLocked(media)
            }
        }
    }

    private fun applyVolumeLocked(media: MediaPlayer) {
        val vol = if (desiredMuted) 0f else 1f
        runCatching { media.setVolume(vol, vol) }
    }

    private fun applySpeedIfModifiedLocked(media: MediaPlayer) {
        if (!speedApplied && abs(desiredSpeed - 1.0f) < 0.01f) return
        try {
            val params = media.playbackParams
            params.speed = desiredSpeed
            media.playbackParams = params
            speedApplied = true
        } catch (_: Exception) {
            desiredSpeed = 1.0f
            speedApplied = false
            main.post { speedListener?.invoke(1.0f) }
        }
    }

    private fun requestAudioFocusLocked() {
        val manager = audioManager ?: return
        if (audioFocusRequest != null) return
        val attributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
            .build()
        val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            .setAudioAttributes(attributes)
            .setAcceptsDelayedFocusGain(false)
            .setOnAudioFocusChangeListener({ focusChange ->
                when (focusChange) {
                    AudioManager.AUDIOFOCUS_LOSS,
                    AudioManager.AUDIOFOCUS_LOSS_TRANSIENT,
                    -> pause()
                }
            }, main)
            .build()
        if (manager.requestAudioFocus(request) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
            audioFocusRequest = request
        }
    }

    private fun abandonAudioFocusLocked() {
        val request = audioFocusRequest ?: return
        audioFocusRequest = null
        runCatching { audioManager?.abandonAudioFocusRequest(request) }
    }

    private fun emitProgress(positionMs: Long, durationMs: Long) {
        val safeDur = durationMs.coerceAtLeast(0L)
        val safePos = PreviewSeekPolicy.clamp(positionMs, safeDur)
        main.post { progressListener?.invoke(safePos, safeDur) }
    }

    private fun fail() {
        failed.set(true)
        emit(PreviewPlayback.FAILED)
        close()
    }

    private fun emit(state: PreviewPlayback) {
        main.post { stateListener?.invoke(state) }
    }

    private fun submit(action: () -> Unit) {
        if (closing.get()) return
        try {
            lane.execute(action)
        } catch (_: RejectedExecutionException) {
            fail()
        }
    }

    override fun close() {
        if (!closing.compareAndSet(false, true)) return
        if (!failed.get()) emit(PreviewPlayback.CLOSED)
        // Close may sit behind a hung platform call. The timeout only reports ownership uncertainty.
        main.postDelayed({ if (!released.get()) reportUnconfirmed() }, 3_000L)
        lane.queue.clear() // Discard only queued playback commands; the active native call keeps ownership.
        try {
            lane.execute {
                try {
                    abandonAudioFocusLocked()
                    runCatching { player?.setSurface(null) }
                    player?.release() // Descriptor remains owned until this actually returns.
                    player = null
                    runCatching { attachedSurface?.release() }
                    attachedSurface = null
                    stream?.close()
                    stream = null
                    released.set(true)
                    if (claimed) VerifiedMediaPreviewResources.released(this)
                    main.post {
                        stateListener = null
                        sizeListener = null
                        releaseFailureListener = null
                        progressListener = null
                        speedListener = null
                    }
                } catch (_: Exception) {
                    reportUnconfirmed()
                } finally {
                    lane.shutdown()
                }
            }
        } catch (_: RejectedExecutionException) {
            reportUnconfirmed()
        }
    }

    private fun reportUnconfirmed() {
        if (released.get() || !failureReported.compareAndSet(false, true)) return
        if (claimed) VerifiedMediaPreviewResources.unconfirmed()
        main.post {
            releaseFailureListener?.invoke()
            stateListener = null
            sizeListener = null
            releaseFailureListener = null
            progressListener = null
            speedListener = null
        }
    }
}
