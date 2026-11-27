package com.easysavevideo.app.library.crop

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.media3.common.C
import androidx.media3.common.Effect
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.effect.Crop
import androidx.media3.effect.Presentation
import androidx.media3.transformer.Composition
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
import com.easysavevideo.app.R
import com.easysavevideo.app.diagnostics.SensitiveLogSanitizer
import com.easysavevideo.app.save.storage.AndroidSaveStorage
import com.easysavevideo.core.model.BlackBorderCropSaveMode
import com.easysavevideo.library.MediaReadRef
import java.io.File
import java.io.FileOutputStream
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

data class VideoCropTrimSessionState(
    val sessionToken: String,
    val sourceRef: MediaReadRef,
    val displayName: String,
    val loading: Boolean = true,
    val loadFailed: Boolean = false,
    val stagedPreviewPath: String? = null,
    val initialPoster: Bitmap? = null,
    val displayWidth: Int = 0,
    val displayHeight: Int = 0,
    val durationMs: Long = 0L,
    val hasAudio: Boolean = false,
    val cropRect: CropNormalizedRect = CropNormalizedRect.FULL,
    val aspectPreset: CropAspectPreset = CropAspectPreset.FULL,
    val segments: List<TrimSegmentSpec> = emptyList(),
    val selectedSegmentIndex: Int = 0,
    val nextSegmentId: Long = 2L,
    /** Checked by default per product spec: automatically remove outer black bars during stitch/crop. */
    val autoRemoveBlackBorders: Boolean = true,
    val exporting: Boolean = false,
    val exportProgressPercent: Int = -1,
    val errorNotice: String? = null,
) {
    val activeCropRect: CropNormalizedRect
        get() = segments.getOrNull(selectedSegmentIndex)?.cropRect ?: cropRect

    val activeAspectPreset: CropAspectPreset
        get() = segments.getOrNull(selectedSegmentIndex)?.aspectPreset ?: aspectPreset
}

@androidx.annotation.OptIn(markerClass = [androidx.media3.common.util.UnstableApi::class])
class AndroidVideoCropTrimRuntime(
    context: Context,
    private val storage: AndroidSaveStorage,
) : AutoCloseable {
    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "esv-video-crop-trim").apply { isDaemon = true }
    }
    private val transformerThread = HandlerThread("esv-video-crop-transformer").apply { start() }
    private val transformerHandler = Handler(transformerThread.looper)
    private val activeCancel = AtomicReference<AtomicBoolean?>(null)
    @Volatile private var closed = false

    var session by mutableStateOf<VideoCropTrimSessionState?>(null)
        private set

    var refreshGeneration by mutableStateOf(0)
        private set

    var pendingToast by mutableStateOf<String?>(null)
        private set

    fun consumeToast(): String? {
        val msg = pendingToast ?: return null
        pendingToast = null
        return msg
    }

    fun openSession(ref: MediaReadRef, displayName: String): Boolean {
        if (closed || session?.exporting == true) return false
        val previousPath = session?.stagedPreviewPath
        val token = UUID.randomUUID().toString()
        session = VideoCropTrimSessionState(
            sessionToken = token,
            sourceRef = ref,
            displayName = displayName,
            loading = true,
            autoRemoveBlackBorders = true,
        )
        executor.execute {
            previousPath?.let { runCatching { File(it).delete() } }
            val stagingDir = runCatching { storage.cropStagingDirectory() }.getOrNull()
            if (stagingDir == null) {
                postLoadFailed(token)
                return@execute
            }
            val tempPreview = File(stagingDir, "vcrop-preview-$token.mp4")
            try {
                storage.openLibraryMedia(ref).use { mediaIn ->
                    FileOutputStream(tempPreview).use { fos ->
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            if (closed) {
                                runCatching { tempPreview.delete() }
                                return@execute
                            }
                            val n = mediaIn.stream.read(buf)
                            if (n <= 0) break
                            fos.write(buf, 0, n)
                        }
                        fos.fd.sync()
                    }
                }
                val probed = probeStagedVideo(tempPreview)
                if (probed == null) {
                    runCatching { tempPreview.delete() }
                    postLoadFailed(token)
                    return@execute
                }
                mainHandler.post {
                    val cur = session
                    if (closed || cur == null || cur.sessionToken != token) {
                        executor.execute { runCatching { tempPreview.delete() } }
                        probed.poster?.recycle()
                        return@post
                    }
                    session = cur.copy(
                        loading = false,
                        loadFailed = false,
                        stagedPreviewPath = tempPreview.absolutePath,
                        initialPoster = probed.poster,
                        displayWidth = probed.displayWidth,
                        displayHeight = probed.displayHeight,
                        durationMs = probed.durationMs,
                        hasAudio = probed.hasAudio,
                        cropRect = CropNormalizedRect.FULL,
                        aspectPreset = CropAspectPreset.FULL,
                        segments = VideoCropTrimPolicy.initialSegments(probed.durationMs),
                        selectedSegmentIndex = 0,
                        nextSegmentId = 2L,
                        autoRemoveBlackBorders = true,
                        errorNotice = null,
                    )
                }
            } catch (err: Throwable) {
                android.util.Log.w("ESVVideoCrop", SensitiveLogSanitizer.redact("openSession failed: ${err.javaClass.simpleName}"))
                runCatching { tempPreview.delete() }
                postLoadFailed(token)
            }
        }
        return true
    }

    private fun postLoadFailed(token: String) {
        mainHandler.post {
            val cur = session
            if (!closed && cur != null && cur.sessionToken == token) {
                session = cur.copy(loading = false, loadFailed = true)
            }
        }
    }

    fun closeSession() {
        val cur = session ?: return
        if (cur.exporting) {
            cancelExport()
            return
        }
        val oldPath = cur.stagedPreviewPath
        session = null
        if (oldPath != null) {
            executor.execute { runCatching { File(oldPath).delete() } }
        }
    }

    fun cancelExport() {
        activeCancel.get()?.set(true)
    }

    fun dismissErrorNotice() {
        val cur = session ?: return
        session = cur.copy(errorNotice = null)
    }

    fun resetAll() {
        val cur = session ?: return
        if (cur.loading || cur.exporting || cur.durationMs <= 0L) return
        session = cur.copy(
            cropRect = CropNormalizedRect.FULL,
            aspectPreset = CropAspectPreset.FULL,
            segments = VideoCropTrimPolicy.initialSegments(cur.durationMs),
            selectedSegmentIndex = 0,
            nextSegmentId = 2L,
            autoRemoveBlackBorders = true,
            errorNotice = null,
        )
    }

    fun selectAspectPreset(preset: CropAspectPreset) {
        val cur = session ?: return
        if (cur.loading || cur.exporting || cur.displayWidth <= 0 || cur.displayHeight <= 0) return
        val currentRect = cur.activeCropRect
        val nextRect = VideoCropTrimPolicy.presetCropRect(
            preset = preset,
            displayWidth = cur.displayWidth,
            displayHeight = cur.displayHeight,
            current = currentRect,
        )
        val updatedSegments = if (cur.selectedSegmentIndex in cur.segments.indices) {
            cur.segments.toMutableList().apply {
                val seg = get(cur.selectedSegmentIndex)
                set(cur.selectedSegmentIndex, seg.copy(cropRect = nextRect, aspectPreset = preset))
            }
        } else {
            cur.segments
        }
        session = cur.copy(
            aspectPreset = preset,
            cropRect = nextRect,
            segments = updatedSegments,
            errorNotice = null,
        )
    }

    fun updateCropFromDrag(nextRect: CropNormalizedRect, switchToFree: Boolean) {
        val cur = session ?: return
        if (cur.loading || cur.exporting) return
        val activePreset = cur.activeAspectPreset
        val nextPreset = when {
            nextRect.isFull && activePreset == CropAspectPreset.FULL -> CropAspectPreset.FULL
            switchToFree -> CropAspectPreset.FREE
            activePreset == CropAspectPreset.FULL -> CropAspectPreset.FREE
            else -> activePreset
        }
        val updatedSegments = if (cur.selectedSegmentIndex in cur.segments.indices) {
            cur.segments.toMutableList().apply {
                val seg = get(cur.selectedSegmentIndex)
                set(cur.selectedSegmentIndex, seg.copy(cropRect = nextRect, aspectPreset = nextPreset))
            }
        } else {
            cur.segments
        }
        session = cur.copy(
            cropRect = nextRect,
            aspectPreset = nextPreset,
            segments = updatedSegments,
            errorNotice = null,
        )
    }

    fun syncCropToAllSegments() {
        val cur = session ?: return
        if (cur.loading || cur.exporting || cur.segments.size <= 1) return
        val rect = cur.activeCropRect
        val preset = cur.activeAspectPreset
        val updated = cur.segments.map { it.copy(cropRect = rect, aspectPreset = preset) }
        session = cur.copy(cropRect = rect, aspectPreset = preset, segments = updated, errorNotice = null)
    }

    fun setAutoRemoveBlackBorders(enabled: Boolean) {
        val cur = session ?: return
        if (cur.loading || cur.exporting) return
        session = cur.copy(autoRemoveBlackBorders = enabled, errorNotice = null)
    }

    fun selectSegment(index: Int) {
        val cur = session ?: return
        if (cur.loading || cur.exporting || index !in cur.segments.indices) return
        val seg = cur.segments[index]
        session = cur.copy(
            selectedSegmentIndex = index,
            cropRect = seg.cropRect,
            aspectPreset = seg.aspectPreset,
            errorNotice = null,
        )
    }

    fun updateActiveSegmentBounds(newStartMs: Long, newEndMs: Long) {
        val cur = session ?: return
        if (cur.loading || cur.exporting || cur.selectedSegmentIndex !in cur.segments.indices) return
        val idx = cur.selectedSegmentIndex
        val updated = VideoCropTrimPolicy.updateSegmentBounds(
            segment = cur.segments[idx],
            newStartMs = newStartMs,
            newEndMs = newEndMs,
            totalDurationMs = cur.durationMs,
        )
        val nextList = cur.segments.toMutableList().apply { set(idx, updated) }
        session = cur.copy(segments = nextList, errorNotice = null)
    }

    fun splitActiveSegment(splitAtMs: Long?) {
        val cur = session ?: return
        if (cur.loading || cur.exporting || cur.selectedSegmentIndex !in cur.segments.indices) return
        val (nextList, nextIdx) = VideoCropTrimPolicy.splitSegmentAt(
            segments = cur.segments,
            index = cur.selectedSegmentIndex,
            splitAtMs = splitAtMs,
            nextId = cur.nextSegmentId,
            totalDurationMs = cur.durationMs,
        )
        if (nextList.size != cur.segments.size) {
            val active = nextList[nextIdx]
            session = cur.copy(
                segments = nextList,
                selectedSegmentIndex = nextIdx,
                cropRect = active.cropRect,
                aspectPreset = active.aspectPreset,
                nextSegmentId = cur.nextSegmentId + 1L,
                errorNotice = null,
            )
        }
    }

    fun addNewSegment() {
        val cur = session ?: return
        if (cur.loading || cur.exporting) return
        val (nextList, nextIdx) = VideoCropTrimPolicy.addSegment(
            segments = cur.segments,
            nextId = cur.nextSegmentId,
            totalDurationMs = cur.durationMs,
            templateIndex = cur.selectedSegmentIndex,
        )
        if (nextList.size != cur.segments.size) {
            val active = nextList[nextIdx]
            session = cur.copy(
                segments = nextList,
                selectedSegmentIndex = nextIdx,
                cropRect = active.cropRect,
                aspectPreset = active.aspectPreset,
                nextSegmentId = cur.nextSegmentId + 1L,
                errorNotice = null,
            )
        }
    }

    fun moveActiveSegment(delta: Int) {
        val cur = session ?: return
        if (cur.loading || cur.exporting) return
        val (nextList, nextIdx) = VideoCropTrimPolicy.moveSegment(cur.segments, cur.selectedSegmentIndex, delta)
        val active = nextList.getOrNull(nextIdx)
        session = cur.copy(
            segments = nextList,
            selectedSegmentIndex = nextIdx,
            cropRect = active?.cropRect ?: cur.cropRect,
            aspectPreset = active?.aspectPreset ?: cur.aspectPreset,
            errorNotice = null,
        )
    }

    fun deleteActiveSegment() {
        val cur = session ?: return
        if (cur.loading || cur.exporting || cur.segments.size <= 1) return
        val (nextList, nextIdx) = VideoCropTrimPolicy.removeSegment(cur.segments, cur.selectedSegmentIndex)
        val active = nextList.getOrNull(nextIdx)
        session = cur.copy(
            segments = nextList,
            selectedSegmentIndex = nextIdx,
            cropRect = active?.cropRect ?: cur.cropRect,
            aspectPreset = active?.aspectPreset ?: cur.aspectPreset,
            errorNotice = null,
        )
    }

    fun submit(
        saveMode: BlackBorderCropSaveMode,
        resourcesContext: Context = appContext,
    ): Boolean {
        val cur = session ?: return false
        if (closed || cur.loading || cur.loadFailed || cur.exporting || cur.segments.isEmpty()) return false
        val previewPath = cur.stagedPreviewPath ?: return false
        val cancelFlag = AtomicBoolean(false)
        if (!activeCancel.compareAndSet(null, cancelFlag)) return false

        val token = cur.sessionToken
        val sourceRef = cur.sourceRef
        val displayName = cur.displayName
        val displayW = cur.displayWidth
        val displayH = cur.displayHeight
        val durationMs = cur.durationMs
        val hasAudio = cur.hasAudio
        val segments = cur.segments.toList()
        val autoDeborder = cur.autoRemoveBlackBorders
        val localizedCtx = resourcesContext

        session = cur.copy(exporting = true, exportProgressPercent = 0, errorNotice = null)

        executor.execute {
            val previewFile = File(previewPath)
            val stagingDir = previewFile.parentFile ?: runCatching { storage.cropStagingDirectory() }.getOrNull()
            val tempOut = stagingDir?.let { File(it, "vcrop-out-${UUID.randomUUID()}.mp4") }
            try {
                // Give UI composition one frame (~75ms) to release any preview ExoPlayer codec before Transformer starts.
                Thread.sleep(75L)
                if (cancelFlag.get() || closed || tempOut == null || !previewFile.isFile) {
                    finishExportErrorOrCancel(token, cancelFlag.get(), localizedCtx, displayName)
                    return@execute
                }

                val segmentFinalBoxes = ArrayList<BlackBorderCropBox>(segments.size)
                for (seg in segments) {
                    if (cancelFlag.get()) break
                    val manualBox = VideoCropTrimPolicy.toPixelCropBox(seg.cropRect, displayW, displayH)
                    val resolvedBox = if (autoDeborder) {
                        val innerDetected = detectBlackBordersInSubRegion(previewFile, manualBox, listOf(seg), cancelFlag)
                        VideoCropTrimPolicy.intersectAutoBlackBorderCrop(manualBox, innerDetected)
                    } else {
                        manualBox
                    }
                    segmentFinalBoxes.add(resolvedBox)
                }
                if (cancelFlag.get() || segmentFinalBoxes.size != segments.size) {
                    finishExportErrorOrCancel(token, true, localizedCtx, displayName)
                    return@execute
                }

                val segmentsChanged = !VideoCropTrimPolicy.isFullUntrimmedSingleSegment(segments, durationMs)
                val spatialChanged = segments.zip(segmentFinalBoxes).any { (seg, box) ->
                    box.hasMeaningfulCrop || !seg.cropRect.isFull
                }
                if (!spatialChanged && !segmentsChanged) {
                    val noopMsg = localizedCtx.getString(R.string.lib_vcrop_done_noop)
                    mainHandler.post {
                        val s = session
                        if (!closed && s != null && s.sessionToken == token) {
                            session = s.copy(exporting = false, exportProgressPercent = -1, errorNotice = noopMsg)
                        }
                    }
                    return@execute
                }

                val (canvasW, canvasH) = VideoCropTrimPolicy.resolveSequenceCanvasSize(segmentFinalBoxes)
                val exported = runMedia3CropAndStitch(
                    inputFile = previewFile,
                    outputFile = tempOut,
                    segments = segments,
                    segmentCropBoxes = segmentFinalBoxes,
                    canvasWidth = canvasW,
                    canvasHeight = canvasH,
                    fullSingleSegment = !segmentsChanged,
                    hasAudio = hasAudio,
                    cancelFlag = cancelFlag,
                    onProgress = { pct ->
                        mainHandler.post {
                            val s = session
                            if (!closed && s != null && s.sessionToken == token && s.exporting) {
                                session = s.copy(exportProgressPercent = pct)
                            }
                        }
                    },
                )
                if (cancelFlag.get()) {
                    finishExportErrorOrCancel(token, true, localizedCtx, displayName)
                    return@execute
                }
                if (!exported) {
                    finishExportErrorOrCancel(token, false, localizedCtx, displayName)
                    return@execute
                }

                val expectedDurationMs = segments.sumOf { it.durationMs }.coerceAtLeast(1L)
                val verified = verifyStitchedOutput(tempOut, canvasW, canvasH, expectedDurationMs)
                if (verified == null) {
                    finishExportErrorOrCancel(token, false, localizedCtx, displayName)
                    return@execute
                }

                storage.commitCroppedLibraryVideo(
                    sourceRef = sourceRef,
                    stagedFile = tempOut,
                    saveMode = saveMode,
                    outWidth = verified.width,
                    outHeight = verified.height,
                    outDurationMillis = verified.durationMillis,
                    backupKind = BackupNamingKind.VIDEO_CROP,
                )

                runCatching { previewFile.delete() }
                val doneMsg = localizedCtx.getString(R.string.lib_vcrop_done_ok, displayName)
                mainHandler.post {
                    if (!closed) {
                        if (session?.sessionToken == token) {
                            session = null
                        }
                        pendingToast = doneMsg
                        refreshGeneration += 1
                    }
                }
            } catch (err: Throwable) {
                android.util.Log.w("ESVVideoCrop", SensitiveLogSanitizer.redact("submit failed: ${err.javaClass.simpleName}"))
                finishExportErrorOrCancel(token, cancelFlag.get(), localizedCtx, displayName)
            } finally {
                activeCancel.compareAndSet(cancelFlag, null)
                runCatching { if (tempOut != null && tempOut.exists()) tempOut.delete() }
            }
        }
        return true
    }

    private fun finishExportErrorOrCancel(
        token: String,
        wasCancelled: Boolean,
        ctx: Context,
        displayName: String,
    ) {
        val msg = if (wasCancelled) {
            ctx.getString(R.string.lib_vcrop_done_cancelled)
        } else {
            ctx.getString(R.string.lib_vcrop_done_fail, displayName)
        }
        mainHandler.post {
            val s = session
            if (!closed && s != null && s.sessionToken == token) {
                session = s.copy(exporting = false, exportProgressPercent = -1, errorNotice = msg)
            }
        }
    }

    private data class ProbedVideoInfo(
        val displayWidth: Int,
        val displayHeight: Int,
        val durationMs: Long,
        val hasAudio: Boolean,
        val poster: Bitmap?,
    )

    private fun probeStagedVideo(file: File): ProbedVideoInfo? {
        var hasAudio = false
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(file.absolutePath)
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("audio/")) hasAudio = true
            }
        } catch (_: Throwable) {
            // Audio detection fallback handled below.
        } finally {
            runCatching { extractor.release() }
        }

        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(file.absolutePath)
            val rawW = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: return null
            val rawH = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: return null
            val rot = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
            val durMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()?.coerceAtLeast(100L) ?: 1_000L
            if (!hasAudio) {
                val hasAudMeta = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO)
                if (hasAudMeta.equals("yes", ignoreCase = true)) hasAudio = true
            }
            val displayW = if (rot % 180 == 0) rawW else rawH
            val displayH = if (rot % 180 == 0) rawH else rawW
            if (displayW < BlackBorderCropBox.MIN_CROP_DIMENSION || displayH < BlackBorderCropBox.MIN_CROP_DIMENSION) return null

            val maxDim = max(displayW, displayH)
            val scale = min(1.0, 960.0 / maxDim.toDouble())
            val posterW = max(32, (displayW * scale).roundToInt())
            val posterH = max(32, (displayH * scale).roundToInt())
            val rawPoster = retriever.getScaledFrameAtTime(0L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, posterW, posterH)
            val softPoster = if (rawPoster != null && rawPoster.config == Bitmap.Config.HARDWARE) {
                val copy = rawPoster.copy(Bitmap.Config.ARGB_8888, false)
                rawPoster.recycle()
                copy
            } else {
                rawPoster
            }
            return ProbedVideoInfo(
                displayWidth = displayW,
                displayHeight = displayH,
                durationMs = durMs,
                hasAudio = hasAudio,
                poster = softPoster,
            )
        } catch (_: Throwable) {
            return null
        } finally {
            runCatching { retriever.release() }
        }
    }

    private fun detectBlackBordersInSubRegion(
        sourceFile: File,
        manualBox: BlackBorderCropBox,
        segments: List<TrimSegmentSpec>,
        cancelFlag: AtomicBoolean,
    ): BlackBorderCropBox? {
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(sourceFile.absolutePath)
            val displayW = manualBox.sourceWidth
            val displayH = manualBox.sourceHeight
            val maxDim = max(displayW, displayH)
            val scale = min(1.0, 720.0 / maxDim.toDouble())
            val sampleW = max(16, (displayW * scale).roundToInt())
            val sampleH = max(16, (displayH * scale).roundToInt())

            val timestamps = VideoCropTrimPolicy.sampleTimestampsInSegmentsUs(segments, maxSamples = 8)
            val subRects = ArrayList<ContentRect>(timestamps.size)
            var subSampleW = 0
            var subSampleH = 0

            for (tsUs in timestamps) {
                if (cancelFlag.get()) return null
                val bmp = retriever.getScaledFrameAtTime(tsUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, sampleW, sampleH)
                    ?: continue
                try {
                    val soft = if (bmp.config == Bitmap.Config.HARDWARE) {
                        bmp.copy(Bitmap.Config.ARGB_8888, false) ?: continue
                    } else {
                        bmp
                    }
                    try {
                        val bw = soft.width
                        val bh = soft.height
                        if (bw < 16 || bh < 16) continue
                        val sx0 = ((manualBox.left.toDouble() / displayW.toDouble()) * bw).roundToInt().coerceIn(0, bw - 8)
                        val sy0 = ((manualBox.top.toDouble() / displayH.toDouble()) * bh).roundToInt().coerceIn(0, bh - 8)
                        val sx1 = ((manualBox.rightExclusive.toDouble() / displayW.toDouble()) * bw).roundToInt().coerceIn(sx0 + 8, bw)
                        val sy1 = ((manualBox.bottomExclusive.toDouble() / displayH.toDouble()) * bh).roundToInt().coerceIn(sy0 + 8, bh)
                        val sw = sx1 - sx0
                        val sh = sy1 - sy0
                        val pixels = IntArray(sw * sh)
                        soft.getPixels(pixels, 0, sw, sx0, sy0, sw, sh)
                        BlackBorderCropPolicy.detectFrameContentRect(pixels, sw, sh)?.let { rect ->
                            subSampleW = sw
                            subSampleH = sh
                            subRects.add(rect)
                        }
                    } finally {
                        if (soft !== bmp) soft.recycle()
                    }
                } finally {
                    bmp.recycle()
                }
            }

            if (subRects.isEmpty() || subSampleW < 8 || subSampleH < 8) return null
            return BlackBorderCropPolicy.resolveDisplayCropBox(
                frameRects = subRects,
                sampleWidth = subSampleW,
                sampleHeight = subSampleH,
                displayWidth = manualBox.cropWidth,
                displayHeight = manualBox.cropHeight,
            )
        } catch (_: Throwable) {
            return null
        } finally {
            runCatching { retriever.release() }
        }
    }

    private fun runMedia3CropAndStitch(
        inputFile: File,
        outputFile: File,
        segments: List<TrimSegmentSpec>,
        segmentCropBoxes: List<BlackBorderCropBox>,
        canvasWidth: Int,
        canvasHeight: Int,
        fullSingleSegment: Boolean,
        hasAudio: Boolean,
        cancelFlag: AtomicBoolean,
        onProgress: (Int) -> Unit,
    ): Boolean {
        val done = CountDownLatch(1)
        val ok = AtomicBoolean(false)
        val transformerRef = AtomicReference<Transformer?>(null)
        val lastPct = AtomicInteger(-1)

        val posted = transformerHandler.post {
            if (cancelFlag.get()) {
                done.countDown()
                return@post
            }
            try {
                val uri = Uri.fromFile(inputFile)
                val editedItems = segments.mapIndexed { idx, seg ->
                    val segBox = segmentCropBoxes[idx]
                    val ndc = segBox.toNdc()
                    val effects = Effects(
                        emptyList(),
                        listOf<Effect>(
                            Crop(ndc[0], ndc[1], ndc[2], ndc[3]),
                            Presentation.createForWidthAndHeight(
                                canvasWidth,
                                canvasHeight,
                                Presentation.LAYOUT_SCALE_TO_FIT,
                            ),
                        ),
                    )
                    val media = if (fullSingleSegment && segments.size == 1) {
                        MediaItem.fromUri(uri)
                    } else {
                        val clip = MediaItem.ClippingConfiguration.Builder()
                            .setStartPositionUs(seg.startMs.coerceAtLeast(0L) * 1_000L)
                            .setEndPositionUs(seg.endMs.coerceAtLeast(seg.startMs + 50L) * 1_000L)
                            .setStartsAtKeyFrame(false)
                            .build()
                        MediaItem.Builder()
                            .setUri(uri)
                            .setClippingConfiguration(clip)
                            .build()
                    }
                    EditedMediaItem.Builder(media)
                        .setEffects(effects)
                        .build()
                }

                val trackTypes = if (hasAudio) {
                    setOf(C.TRACK_TYPE_VIDEO, C.TRACK_TYPE_AUDIO)
                } else {
                    setOf(C.TRACK_TYPE_VIDEO)
                }
                val sequence = EditedMediaItemSequence.Builder(trackTypes)
                    .addItems(editedItems)
                    .build()
                val composition = Composition.Builder(sequence)
                    .setTransmuxVideo(false)
                    .setTransmuxAudio(false)
                    .build()

                val builder = Transformer.Builder(appContext)
                    .setLooper(transformerThread.looper)
                    .setVideoMimeType(MimeTypes.VIDEO_H264)
                    .setPortraitEncodingEnabled(true)
                    .experimentalSetTrimOptimizationEnabled(false)
                    .experimentalSetMp4EditListTrimEnabled(false)
                if (hasAudio) {
                    builder.setAudioMimeType(MimeTypes.AUDIO_AAC)
                }
                val transformer = builder
                    .addListener(object : Transformer.Listener {
                        override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                            ok.set(true)
                            done.countDown()
                        }

                        override fun onError(
                            composition: Composition,
                            exportResult: ExportResult,
                            exportException: ExportException,
                        ) {
                            android.util.Log.w("ESVVideoCrop", SensitiveLogSanitizer.redact("Transformer error code=${exportException.errorCode}"))
                            ok.set(false)
                            done.countDown()
                        }
                    })
                    .build()
                transformerRef.set(transformer)
                transformer.start(composition, outputFile.absolutePath)
            } catch (err: Throwable) {
                android.util.Log.w("ESVVideoCrop", SensitiveLogSanitizer.redact("Transformer start threw: ${err.javaClass.simpleName}"))
                ok.set(false)
                done.countDown()
            }
        }
        if (!posted) return false

        val deadlineMs = System.currentTimeMillis() + 30L * 60_000L
        while (!done.await(150L, TimeUnit.MILLISECONDS)) {
            if (cancelFlag.get() || closed || System.currentTimeMillis() > deadlineMs) {
                transformerHandler.post {
                    runCatching { transformerRef.get()?.cancel() }
                }
                done.await(5L, TimeUnit.SECONDS)
                return false
            }
            transformerHandler.post {
                val t = transformerRef.get() ?: return@post
                val holder = ProgressHolder()
                if (t.getProgress(holder) == Transformer.PROGRESS_STATE_AVAILABLE) {
                    val pct = holder.progress.coerceIn(0, 99)
                    if (pct != lastPct.getAndSet(pct)) {
                        onProgress(pct)
                    }
                }
            }
        }
        return ok.get()
    }

    private data class VerifiedStitchedOutput(
        val width: Int,
        val height: Int,
        val durationMillis: Long,
    )

    private fun verifyStitchedOutput(
        outputFile: File,
        expectedWidth: Int,
        expectedHeight: Int,
        fallbackDurationMillis: Long,
    ): VerifiedStitchedOutput? {
        if (!outputFile.isFile || outputFile.length() <= 0L) return null
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(outputFile.absolutePath)
            var foundAvc = false
            var displayW = 0
            var displayH = 0
            var maxDurationUs = 0L
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME).orEmpty()
                if (fmt.containsKey(MediaFormat.KEY_DURATION)) {
                    maxDurationUs = max(maxDurationUs, fmt.getLong(MediaFormat.KEY_DURATION))
                }
                if (mime == "video/avc") {
                    foundAvc = true
                    val w = if (fmt.containsKey(MediaFormat.KEY_WIDTH)) fmt.getInteger(MediaFormat.KEY_WIDTH) else 0
                    val h = if (fmt.containsKey(MediaFormat.KEY_HEIGHT)) fmt.getInteger(MediaFormat.KEY_HEIGHT) else 0
                    val rot = if (fmt.containsKey(MediaFormat.KEY_ROTATION)) fmt.getInteger(MediaFormat.KEY_ROTATION) else 0
                    displayW = if (rot % 180 == 0) w else h
                    displayH = if (rot % 180 == 0) h else w
                }
            }
            if (!foundAvc || displayW < BlackBorderCropBox.MIN_CROP_DIMENSION || displayH < BlackBorderCropBox.MIN_CROP_DIMENSION) return null
            if (abs(displayW - expectedWidth) > 32 || abs(displayH - expectedHeight) > 32) {
                android.util.Log.w("ESVVideoCrop", SensitiveLogSanitizer.redact("Dimension mismatch actual=${displayW}x${displayH} expected=${expectedWidth}x${expectedHeight}"))
                return null
            }
            val durationMs = if (maxDurationUs > 0L) {
                ((maxDurationUs + 999L) / 1_000L).coerceAtLeast(1L)
            } else {
                fallbackDurationMillis.coerceAtLeast(1L)
            }
            return VerifiedStitchedOutput(width = displayW, height = displayH, durationMillis = durationMs)
        } catch (_: Throwable) {
            return null
        } finally {
            runCatching { extractor.release() }
        }
    }

    override fun close() {
        closed = true
        cancelExport()
        val oldPath = session?.stagedPreviewPath
        session = null
        if (oldPath != null) {
            runCatching { File(oldPath).delete() }
        }
        executor.shutdownNow()
        transformerThread.quitSafely()
    }
}
