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
import androidx.media3.common.Effect
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.effect.Crop
import androidx.media3.effect.Presentation
import androidx.media3.transformer.Composition
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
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
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

data class BlackBorderCropItemTarget(
    val ref: MediaReadRef,
    val displayName: String,
)

data class BlackBorderCropUiState(
    val busy: Boolean = false,
    val currentIndex: Int = 0,
    val totalCount: Int = 0,
    val currentName: String = "",
    val notice: String? = null,
    val refreshGeneration: Int = 0,
    val pendingToast: String? = null,
)

@androidx.annotation.OptIn(markerClass = [androidx.media3.common.util.UnstableApi::class])
class AndroidBlackBorderCropRuntime(
    context: Context,
    private val storage: AndroidSaveStorage,
) : AutoCloseable {
    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "esv-black-border-crop").apply { isDaemon = true }
    }
    private val transformerThread = HandlerThread("esv-black-border-transformer").apply { start() }
    private val transformerHandler = Handler(transformerThread.looper)
    private val activeCancel = AtomicReference<AtomicBoolean?>(null)
    @Volatile private var closed = false

    var state by mutableStateOf(BlackBorderCropUiState())
        private set

    init {
        executor.execute {
            runCatching {
                storage.cropStagingDirectory().listFiles()?.forEach { it.delete() }
            }
        }
    }

    fun dismissNotice() {
        state = state.copy(notice = null)
    }

    fun consumeToast(): String? {
        val msg = state.pendingToast ?: return null
        state = state.copy(pendingToast = null)
        return msg
    }

    fun cancel() {
        activeCancel.get()?.set(true)
    }

    fun startBatch(
        targets: List<BlackBorderCropItemTarget>,
        saveMode: BlackBorderCropSaveMode,
        resourcesContext: Context = appContext,
    ): Boolean {
        if (closed || targets.isEmpty() || state.busy) return false
        val cancelFlag = AtomicBoolean(false)
        if (!activeCancel.compareAndSet(null, cancelFlag)) return false
        val snapshot = targets.toList()
        state = state.copy(
            busy = true,
            currentIndex = 1,
            totalCount = snapshot.size,
            currentName = snapshot.first().displayName,
            notice = null,
            pendingToast = null,
        )
        val localizedCtx = resourcesContext
        executor.execute {
            var trimmed = 0
            var skipped = 0
            var failed = 0
            try {
                snapshot.forEachIndexed { idx, target ->
                    if (cancelFlag.get() || closed) return@forEachIndexed
                    mainHandler.post {
                        if (!closed) {
                            state = state.copy(
                                busy = true,
                                currentIndex = idx + 1,
                                totalCount = snapshot.size,
                                currentName = target.displayName,
                            )
                        }
                    }
                    when (processSingle(target, saveMode, cancelFlag)) {
                        SingleOutcome.TRIMMED -> {
                            trimmed++
                            mainHandler.post {
                                if (!closed) {
                                    state = state.copy(refreshGeneration = state.refreshGeneration + 1)
                                }
                            }
                        }
                        SingleOutcome.NO_BLACK_BORDERS -> skipped++
                        SingleOutcome.CANCELLED -> Unit
                        SingleOutcome.FAILED -> failed++
                    }
                }
            } finally {
                activeCancel.compareAndSet(cancelFlag, null)
                val wasCancelled = cancelFlag.get()
                val summary = buildSummaryMessage(
                    ctx = localizedCtx,
                    targets = snapshot,
                    trimmed = trimmed,
                    skipped = skipped,
                    failed = failed,
                    cancelled = wasCancelled,
                )
                mainHandler.post {
                    if (!closed) {
                        state = state.copy(
                            busy = false,
                            currentIndex = 0,
                            totalCount = 0,
                            currentName = "",
                            notice = summary,
                            refreshGeneration = state.refreshGeneration + 1,
                            pendingToast = summary,
                        )
                    }
                }
            }
        }
        return true
    }

    private fun buildSummaryMessage(
        ctx: Context,
        targets: List<BlackBorderCropItemTarget>,
        trimmed: Int,
        skipped: Int,
        failed: Int,
        cancelled: Boolean,
    ): String {
        if (cancelled) {
            return ctx.getString(R.string.lib_crop_black_cancelled, trimmed)
        }
        if (targets.size == 1) {
            val name = targets.first().displayName
            return when {
                trimmed == 1 -> ctx.getString(R.string.lib_crop_black_done_single_ok, name)
                skipped == 1 -> ctx.getString(R.string.lib_crop_black_done_single_skip, name)
                else -> ctx.getString(R.string.lib_crop_black_done_single_fail, name)
            }
        }
        return ctx.getString(R.string.lib_crop_black_done_batch, trimmed, skipped, failed)
    }

    private enum class SingleOutcome { TRIMMED, NO_BLACK_BORDERS, CANCELLED, FAILED }

    private fun processSingle(
        target: BlackBorderCropItemTarget,
        saveMode: BlackBorderCropSaveMode,
        cancelFlag: AtomicBoolean,
    ): SingleOutcome {
        val stagingDir = runCatching { storage.cropStagingDirectory() }.getOrNull() ?: return SingleOutcome.FAILED
        val tempIn = File(stagingDir, "src-${UUID.randomUUID()}.mp4")
        val tempOut = File(stagingDir, "out-${UUID.randomUUID()}.mp4")
        try {
            if (cancelFlag.get()) return SingleOutcome.CANCELLED
            // Copy leased input to private staging and release the read lease immediately so commit never deadlocks.
            storage.openLibraryMedia(target.ref).use { mediaIn ->
                FileOutputStream(tempIn).use { fos ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        if (cancelFlag.get()) return SingleOutcome.CANCELLED
                        val n = mediaIn.stream.read(buf)
                        if (n <= 0) break
                        fos.write(buf, 0, n)
                    }
                    fos.fd.sync()
                }
            }

            if (cancelFlag.get()) return SingleOutcome.CANCELLED
            val detected = detectBlackBorders(tempIn, cancelFlag) ?: run {
                android.util.Log.w("ESVCrop", SensitiveLogSanitizer.redact("detectBlackBorders returned null"))
                return SingleOutcome.FAILED
            }
            if (cancelFlag.get()) return SingleOutcome.CANCELLED
            if (!detected.cropBox.hasMeaningfulCrop) {
                return SingleOutcome.NO_BLACK_BORDERS
            }

            val exported = runMedia3Crop(tempIn, tempOut, detected.cropBox, cancelFlag)
            if (cancelFlag.get()) return SingleOutcome.CANCELLED
            if (!exported) {
                android.util.Log.w("ESVCrop", SensitiveLogSanitizer.redact("runMedia3Crop returned false for ${detected.cropBox.cropWidth}x${detected.cropBox.cropHeight}"))
                return SingleOutcome.FAILED
            }

            val verified = verifyCroppedOutput(tempOut, detected.cropBox, detected.durationMillis) ?: run {
                android.util.Log.w("ESVCrop", SensitiveLogSanitizer.redact("verifyCroppedOutput returned null"))
                return SingleOutcome.FAILED
            }
            storage.commitCroppedLibraryVideo(
                sourceRef = target.ref,
                stagedFile = tempOut,
                saveMode = saveMode,
                outWidth = verified.width,
                outHeight = verified.height,
                outDurationMillis = verified.durationMillis,
            )
            return SingleOutcome.TRIMMED
        } catch (err: Throwable) {
            android.util.Log.w("ESVCrop", SensitiveLogSanitizer.redact("processSingle failed: ${err.javaClass.simpleName}"))
            return if (cancelFlag.get()) SingleOutcome.CANCELLED else SingleOutcome.FAILED
        } finally {
            runCatching { tempIn.delete() }
            runCatching { if (tempOut.exists()) tempOut.delete() }
        }
    }

    private data class DetectionInfo(
        val cropBox: BlackBorderCropBox,
        val durationMillis: Long,
    )

    private fun detectBlackBorders(sourceFile: File, cancelFlag: AtomicBoolean): DetectionInfo? {
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(sourceFile.absolutePath)
            val rawW = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: return null
            val rawH = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: return null
            val rot = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
            val durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()?.coerceAtLeast(1L) ?: 1_000L
            val displayW = if (rot % 180 == 0) rawW else rawH
            val displayH = if (rot % 180 == 0) rawH else rawW
            if (displayW < BlackBorderCropBox.MIN_CROP_DIMENSION || displayH < BlackBorderCropBox.MIN_CROP_DIMENSION) return null

            val maxDim = max(displayW, displayH)
            val scale = min(1.0, 720.0 / maxDim.toDouble())
            val sampleW = max(16, (displayW * scale).roundToInt())
            val sampleH = max(16, (displayH * scale).roundToInt())

            val durationUs = durationMs * 1_000L
            val timestamps = BlackBorderCropPolicy.sampleTimestampsUs(durationUs)
            val rects = ArrayList<ContentRect>(timestamps.size + 3)
            var actualSampleW = sampleW
            var actualSampleH = sampleH

            for (tsUs in timestamps) {
                if (cancelFlag.get()) return null
                val bmp = retriever.getScaledFrameAtTime(tsUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, sampleW, sampleH)
                    ?: continue
                try {
                    extractContentRectFromBitmap(bmp)?.let { (rect, dims) ->
                        actualSampleW = dims.first
                        actualSampleH = dims.second
                        rects.add(rect)
                    }
                } finally {
                    bmp.recycle()
                }
            }

            if (rects.size < 2 && durationUs >= 400_000L) {
                for (frac in doubleArrayOf(0.25, 0.50, 0.75)) {
                    if (cancelFlag.get()) return null
                    val tsUs = (durationUs * frac).toLong()
                    val bmp = retriever.getScaledFrameAtTime(tsUs, MediaMetadataRetriever.OPTION_CLOSEST, sampleW, sampleH)
                        ?: continue
                    try {
                        extractContentRectFromBitmap(bmp)?.let { (rect, dims) ->
                            actualSampleW = dims.first
                            actualSampleH = dims.second
                            rects.add(rect)
                        }
                    } finally {
                        bmp.recycle()
                    }
                }
            }

            if (rects.isEmpty()) {
                // Entire video is black — treat as no crop rather than failing.
                return DetectionInfo(
                    cropBox = BlackBorderCropBox(0, 0, displayW and -2, displayH and -2, displayW, displayH),
                    durationMillis = durationMs,
                )
            }

            var resolved = BlackBorderCropPolicy.resolveDisplayCropBox(
                frameRects = rects,
                sampleWidth = actualSampleW,
                sampleHeight = actualSampleH,
                displayWidth = displayW,
                displayHeight = displayH,
            ) ?: return null

            // Full-resolution midpoint check when <= 1080p class so scaling never clips 1-2px of real content.
            if (!cancelFlag.get() && displayW.toLong() * displayH.toLong() <= 1920L * 1920L) {
                val midBmp = retriever.getFrameAtTime(durationUs / 2L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                if (midBmp != null) {
                    try {
                        val fullResult = extractContentRectFromBitmap(midBmp)
                        if (fullResult != null && fullResult.second.first == displayW && fullResult.second.second == displayH) {
                            val fullBox = BlackBorderCropPolicy.resolveDisplayCropBox(
                                frameRects = listOf(fullResult.first),
                                sampleWidth = displayW,
                                sampleHeight = displayH,
                                displayWidth = displayW,
                                displayHeight = displayH,
                            )
                            if (fullBox != null) {
                                resolved = BlackBorderCropBox(
                                    left = min(resolved.left, fullBox.left),
                                    top = min(resolved.top, fullBox.top),
                                    rightExclusive = max(resolved.rightExclusive, fullBox.rightExclusive),
                                    bottomExclusive = max(resolved.bottomExclusive, fullBox.bottomExclusive),
                                    sourceWidth = displayW,
                                    sourceHeight = displayH,
                                )
                            }
                        }
                    } finally {
                        midBmp.recycle()
                    }
                }
            }

            return DetectionInfo(cropBox = resolved, durationMillis = durationMs)
        } finally {
            runCatching { retriever.release() }
        }
    }

    private fun extractContentRectFromBitmap(bitmap: Bitmap): Pair<ContentRect, Pair<Int, Int>>? {
        val soft = if (bitmap.config == Bitmap.Config.HARDWARE) {
            bitmap.copy(Bitmap.Config.ARGB_8888, false) ?: return null
        } else {
            bitmap
        }
        try {
            val w = soft.width
            val h = soft.height
            if (w < 8 || h < 8) return null
            val pixels = IntArray(w * h)
            soft.getPixels(pixels, 0, w, 0, 0, w, h)
            val rect = BlackBorderCropPolicy.detectFrameContentRect(pixels, w, h) ?: return null
            return rect to (w to h)
        } finally {
            if (soft !== bitmap) soft.recycle()
        }
    }

    private fun runMedia3Crop(
        inputFile: File,
        outputFile: File,
        cropBox: BlackBorderCropBox,
        cancelFlag: AtomicBoolean,
    ): Boolean {
        val done = CountDownLatch(1)
        val ok = AtomicBoolean(false)
        val transformerRef = AtomicReference<Transformer?>(null)
        val ndc = cropBox.toNdc()

        val posted = transformerHandler.post {
            if (cancelFlag.get()) {
                done.countDown()
                return@post
            }
            try {
                val effects = Effects(
                    emptyList(),
                    listOf<Effect>(
                        Crop(ndc[0], ndc[1], ndc[2], ndc[3]),
                        Presentation.createForWidthAndHeight(
                            cropBox.cropWidth,
                            cropBox.cropHeight,
                            Presentation.LAYOUT_SCALE_TO_FIT,
                        ),
                    ),
                )
                val edited = EditedMediaItem.Builder(MediaItem.fromUri(Uri.fromFile(inputFile)))
                    .setEffects(effects)
                    .build()
                val transformer = Transformer.Builder(appContext)
                    .setLooper(transformerThread.looper)
                    .setVideoMimeType(MimeTypes.VIDEO_H264)
                    .setPortraitEncodingEnabled(true)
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
                            android.util.Log.w("ESVCrop", SensitiveLogSanitizer.redact("Transformer error code=${exportException.errorCode}"))
                            ok.set(false)
                            done.countDown()
                        }
                    })
                    .build()
                transformerRef.set(transformer)
                transformer.start(edited, outputFile.absolutePath)
            } catch (_: Throwable) {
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
        }
        return ok.get()
    }

    private data class VerifiedCropOutput(
        val width: Int,
        val height: Int,
        val durationMillis: Long,
    )

    private fun verifyCroppedOutput(
        outputFile: File,
        expectedBox: BlackBorderCropBox,
        fallbackDurationMillis: Long,
    ): VerifiedCropOutput? {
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
            if (kotlin.math.abs(displayW - expectedBox.cropWidth) > 32 || kotlin.math.abs(displayH - expectedBox.cropHeight) > 32) {
                android.util.Log.w("ESVCrop", SensitiveLogSanitizer.redact("Dimension mismatch actual=${displayW}x${displayH} expected=${expectedBox.cropWidth}x${expectedBox.cropHeight}"))
                return null
            }
            val durationMs = if (maxDurationUs > 0L) {
                ((maxDurationUs + 999L) / 1_000L).coerceAtLeast(1L)
            } else {
                fallbackDurationMillis.coerceAtLeast(1L)
            }
            return VerifiedCropOutput(width = displayW, height = displayH, durationMillis = durationMs)
        } catch (_: Throwable) {
            return null
        } finally {
            runCatching { extractor.release() }
        }
    }

    override fun close() {
        closed = true
        cancel()
        executor.shutdownNow()
        transformerThread.quitSafely()
    }
}
