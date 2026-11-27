package com.easysavevideo.app.library.thumbnail

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import com.easysavevideo.library.MediaItem
import com.easysavevideo.library.MediaLifecycle
import com.easysavevideo.library.MediaReadRef
import com.easysavevideo.library.thumbnail.*
import java.io.FileInputStream
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * No Bitmap/ImageBitmap escapes this handle. Cache eviction and a late Compose draw synchronize
 * here: a closed handle draws nothing. Once submitted to Canvas, a bitmap is never explicitly
 * recycled: the platform renderer can still retain it after the Java draw call returns. Eviction
 * drops our reference. The cache byte limit bounds app-owned frames, not GC/native/GPU memory.
 */
class AndroidThumbnailFrame internal constructor(
    private var bitmap: Bitmap?,
    private val persistentInProcessCache: Boolean = false,
) : ThumbnailFrame {
    override val width: Int = requireNotNull(bitmap).width
    override val height: Int = requireNotNull(bitmap).height
    override val allocationBytes: Long = requireNotNull(bitmap).allocationByteCount.toLong()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private var submittedToCanvas = false

    @Synchronized internal fun peekBitmap(): Bitmap? = bitmap

    @Synchronized internal fun draw(canvas: Canvas, availableWidth: Float, availableHeight: Float, centerCrop: Boolean = false) {
        val current = bitmap ?: return
        val scale = if (centerCrop) maxOf(availableWidth / width, availableHeight / height)
        else minOf(availableWidth / width, availableHeight / height)
        val renderedWidth = width * scale; val renderedHeight = height * scale
        val left = (availableWidth - renderedWidth) / 2f; val top = (availableHeight - renderedHeight) / 2f
        submittedToCanvas = true
        if (centerCrop) canvas.save()
        if (centerCrop) canvas.clipRect(0f, 0f, availableWidth, availableHeight)
        canvas.drawBitmap(current, null, RectF(left, top, left + renderedWidth, top + renderedHeight), paint)
        if (centerCrop) canvas.restore()
    }

    @Synchronized override fun close() {
        if (persistentInProcessCache) return
        if (!submittedToCanvas) bitmap?.recycle()
        bitmap = null
    }

    @Synchronized internal fun evictFromProcessCache() {
        if (!submittedToCanvas) bitmap?.recycle()
        bitmap = null
    }
}

/**
 * Per-media-item isolated thumbnail scheduler with a byte-bounded process-lifetime LRU cache.
 * - Updating or completing one video's thumbnail mutates ONLY that item's [MutableState]; other
 *   cards neither recompose nor lose their queued/in-flight work.
 * - Adding a newly saved video updates [pageItems] incrementally without cancelling or resetting
 *   any existing item.
 * - Recently watched and newly saved items are promoted to the MRU head; exceeding [MAX_PROCESS_CACHE_BYTES]
 *   evicts the oldest unused entries. Process termination naturally resets to cold start.
 */
class AndroidLibraryThumbnails(
    openPublishedMedia: (MediaReadRef) -> FileInputStream,
    retainNativeReader: (MediaReadRef) -> AutoCloseable,
) : AutoCloseable {
    internal data class ProcessCacheKey(val itemId: String, val representationGeneration: Long) {
        companion object {
            fun of(ref: MediaReadRef) = ProcessCacheKey(ref.itemId, ref.representationGeneration)
        }
    }

    private class PendingJob(
        val key: ProcessCacheKey,
        val reference: MediaReadRef,
        val createdAtMillis: Long,
        val cancelled: AtomicBoolean = AtomicBoolean(false),
    ) {
        var timeout: Runnable? = null
        val completed = AtomicBoolean(false)
    }

    private val limits = ThumbnailLimits()
    private val backend = AndroidThumbnailBackend(openPublishedMedia, retainNativeReader)
    private val main = Handler(Looper.getMainLooper())
    private var disposed = false
    private var enabled = false
    private var fenced = false

    private val pageItems = LinkedHashMap<ProcessCacheKey, MediaItem>()
    private val itemStates = HashMap<ProcessCacheKey, MutableState<ThumbnailState<AndroidThumbnailFrame>>>()
    private val queue = ArrayDeque<PendingJob>()
    private var activeJob: PendingJob? = null
    private var unconfirmedKey: ProcessCacheKey? = null
    private val retirementCallbacks = HashMap<ProcessCacheKey, MutableList<() -> Unit>>()

    init {
        requireMainThread()
        currentSession?.close()
        currentSession = this
        retainedSessions.add(this)
    }

    private fun requireMainThread() {
        check(Looper.myLooper() == Looper.getMainLooper())
    }

    private fun stateHolder(key: ProcessCacheKey, initial: ThumbnailState<AndroidThumbnailFrame>): MutableState<ThumbnailState<AndroidThumbnailFrame>> =
        itemStates.getOrPut(key) { mutableStateOf(initial) }

    private fun setItemState(key: ProcessCacheKey, next: ThumbnailState<AndroidThumbnailFrame>) {
        val holder = itemStates[key]
        if (holder != null) {
            if (holder.value != next) holder.value = next
        } else {
            itemStates[key] = mutableStateOf(next)
        }
    }

    fun updatePage(items: List<MediaItem>, enabled: Boolean) {
        requireMainThread()
        if (disposed) return
        val nextMap = LinkedHashMap<ProcessCacheKey, MediaItem>(items.size)
        for (item in items) {
            if (item.lifecycle == MediaLifecycle.READY) {
                val key = ProcessCacheKey.of(item.readRef())
                if (!isRetired(key)) nextMap[key] = item
            }
        }
        val wasEnabled = this.enabled
        this.enabled = enabled

        // Remove only items that actually left the page (do NOT cancel or reset surviving items).
        val removedKeys = pageItems.keys.filter { it !in nextMap }
        for (removedKey in removedKeys) {
            pageItems.remove(removedKey)
            queue.removeAll { it.key == removedKey }
            if (activeJob?.key == removedKey) {
                activeJob?.cancelled?.set(true)
            }
            if (getProcessCachedFrame(removedKey, touch = false) == null) {
                itemStates[removedKey]?.let { holder ->
                    val inactive = ThumbnailState.Unavailable(ThumbnailUnavailable.NOT_CURRENT)
                    if (holder.value != inactive) holder.value = inactive
                }
            }
        }

        // Insert or update current items incrementally without disturbing existing items.
        for ((key, item) in nextMap) {
            pageItems[key] = item
            val cached = getProcessCachedFrame(key, touch = false)
            if (cached != null) {
                setItemState(key, ThumbnailState.Ready(cached))
            } else if (!enabled) {
                // Pause only uncached pending items while disabled; never touch Ready items.
                queue.removeAll { it.key == key }
                if (activeJob?.key != key) {
                    itemStates[key]?.let { holder ->
                        if (holder.value !is ThumbnailState.Ready) {
                            val inactive = ThumbnailState.Unavailable(ThumbnailUnavailable.INACTIVE)
                            if (holder.value != inactive) holder.value = inactive
                        }
                    }
                }
            } else if (!wasEnabled) {
                // Transitioning from disabled -> enabled: allow uncached items to be requested cleanly.
                itemStates[key]?.let { holder ->
                    val cur = holder.value
                    if (cur is ThumbnailState.Unavailable && cur.reason == ThumbnailUnavailable.INACTIVE) {
                        holder.value = ThumbnailState.Waiting
                    }
                }
            }
        }

        if (!enabled) {
            queue.clear()
        } else {
            pump()
        }
    }

    fun request(item: MediaItem) {
        requireMainThread()
        if (disposed || item.lifecycle != MediaLifecycle.READY) return
        val ref = item.readRef()
        val key = ProcessCacheKey.of(ref)
        if (isRetired(key)) return
        getProcessCachedFrame(key, touch = true)?.let { cached ->
            setItemState(key, ThumbnailState.Ready(cached))
            return
        }
        if (!enabled || fenced || pageItems[key] != item) return
        if (activeJob?.key == key || queue.any { it.key == key }) return
        val existing = itemStates[key]?.value
        if (existing is ThumbnailState.Unavailable &&
            existing.reason in setOf(ThumbnailUnavailable.DECODE_FAILED, ThumbnailUnavailable.RELEASE_UNCONFIRMED)
        ) {
            return
        }
        if (queue.size >= MAX_PENDING_QUEUE) {
            setItemState(key, ThumbnailState.Unavailable(ThumbnailUnavailable.QUEUE_FULL))
            return
        }
        val job = PendingJob(key, ref, item.createdAtMillis)
        // Prioritize newly downloaded / most recent media items ahead of older ones in the pending queue.
        val insertIdx = queue.indexOfFirst { it.createdAtMillis < item.createdAtMillis }
        if (insertIdx >= 0) queue.add(insertIdx, job) else queue.addLast(job)
        setItemState(key, ThumbnailState.Waiting)
        pump()
    }

    fun cancel(item: MediaItem) {
        requireMainThread()
        if (disposed || item.lifecycle != MediaLifecycle.READY) return
        val key = ProcessCacheKey.of(item.readRef())
        if (getProcessCachedFrame(key, touch = false) != null) return
        val removed = queue.removeAll { it.key == key }
        if (removed) {
            itemStates[key]?.let { holder ->
                if (holder.value is ThumbnailState.Waiting) {
                    holder.value = ThumbnailState.Unavailable(ThumbnailUnavailable.INACTIVE)
                }
            }
        }
    }

    fun state(item: MediaItem): ThumbnailState<AndroidThumbnailFrame> {
        requireMainThread()
        if (disposed || item.lifecycle != MediaLifecycle.READY) {
            return ThumbnailState.Unavailable(ThumbnailUnavailable.INACTIVE)
        }
        val key = ProcessCacheKey.of(item.readRef())
        if (isRetired(key)) {
            return ThumbnailState.Unavailable(ThumbnailUnavailable.NOT_CURRENT)
        }
        val cached = getProcessCachedFrame(key, touch = false)
        if (cached != null) {
            val ready = ThumbnailState.Ready(cached)
            return stateHolder(key, ready).also { if (it.value != ready) it.value = ready }.value
        }
        val initial: ThumbnailState<AndroidThumbnailFrame> = when {
            fenced -> ThumbnailState.Unavailable(ThumbnailUnavailable.RELEASE_UNCONFIRMED)
            !enabled -> ThumbnailState.Unavailable(ThumbnailUnavailable.INACTIVE)
            pageItems[key] != item -> ThumbnailState.Unavailable(ThumbnailUnavailable.NOT_CURRENT)
            else -> ThumbnailState.Waiting
        }
        return stateHolder(key, initial).value
    }

    private fun pump() {
        if (disposed || !enabled || fenced || activeJob != null) return
        val job = queue.removeFirstOrNull() ?: return
        activeJob = job
        val timeout = Runnable {
            if (activeJob === job && !fenced) {
                job.cancelled.set(true)
                fenced = true
                queue.clear()
                OrdinaryMediaNativeResources.unconfirmed()
                setItemState(job.key, ThumbnailState.Unavailable(ThumbnailUnavailable.RELEASE_UNCONFIRMED))
            }
        }
        job.timeout = timeout
        main.postDelayed(timeout, limits.timeoutMillis)

        val submitted = backend.submit {
            val result = backend.decode(job.reference) { job.cancelled.get() }
            val releaseGate = backend.captureCompletionRelease()
            main.post {
                releaseGate()
                onJobFinished(job, result)
            }
        }
        if (!submitted) {
            main.removeCallbacks(timeout)
            activeJob = null
            setItemState(job.key, ThumbnailState.Unavailable(ThumbnailUnavailable.BUSY))
            pump()
        }
    }

    private fun onJobFinished(job: PendingJob, result: ThumbnailDecodeResult<AndroidThumbnailFrame>) {
        if (!job.completed.compareAndSet(false, true)) return
        job.timeout?.let(main::removeCallbacks)
        if (result == ThumbnailDecodeResult.ReleaseUnconfirmed) {
            unconfirmedKey = job.key
            if (!fenced) {
                fenced = true
                queue.clear()
                OrdinaryMediaNativeResources.unconfirmed()
            }
            setItemState(job.key, ThumbnailState.Unavailable(ThumbnailUnavailable.RELEASE_UNCONFIRMED))
        } else if (result is ThumbnailDecodeResult.Released) {
            val frame = result.frame
            if (!disposed && !isRetired(job.key) && frame != null) {
                setItemState(job.key, ThumbnailState.Ready(frame))
            } else if (!disposed) {
                setItemState(
                    job.key,
                    ThumbnailState.Unavailable(
                        if (job.cancelled.get()) ThumbnailUnavailable.INACTIVE else result.failure
                    ),
                )
            }
        }
        if (activeJob === job) activeJob = null
        acknowledgeRetirement(job.key)
        forgetReleasedSession()
        if (!disposed && enabled && !fenced) pump()
    }

    private fun retireExact(reference: MediaReadRef, onActuallyRetired: () -> Unit) {
        requireMainThread()
        val key = ProcessCacheKey.of(reference)
        pageItems.remove(key)
        queue.removeAll { it.key == key }
        itemStates[key]?.value = ThumbnailState.Unavailable(ThumbnailUnavailable.NOT_CURRENT)
        if (activeJob?.key == key) {
            activeJob?.cancelled?.set(true)
        }
        retirementCallbacks.getOrPut(key) { mutableListOf() }.add(onActuallyRetired)
        acknowledgeRetirement(key)
    }

    private fun acknowledgeRetirement(key: ProcessCacheKey) {
        val callbacks = retirementCallbacks[key] ?: return
        if (unconfirmedKey == key || activeJob?.key == key || queue.any { it.key == key }) return
        retirementCallbacks.remove(key)
        callbacks.forEach { it() }
    }

    private fun forgetReleasedSession() {
        if (disposed && activeJob == null && unconfirmedKey == null && retirementCallbacks.isEmpty()) {
            retainedSessions.remove(this)
        }
    }

    override fun close() {
        requireMainThread()
        if (disposed) return
        disposed = true
        enabled = false
        activeJob?.cancelled?.set(true)
        queue.clear()
        pageItems.clear()
        itemStates.clear()
        if (currentSession === this) currentSession = null
        forgetReleasedSession()
    }

    companion object {
        /**
         * 256 x 144 ARGB_8888 is ~144 KiB per landscape frame (~46 KiB portrait);
         * 200 thumbnails use ~18–28 MiB. Capping at 30 MiB holds ~210+ full-size thumbnails.
         */
        internal const val MAX_PROCESS_CACHE_BYTES = 30 * 1024 * 1024
        private const val MAX_PENDING_QUEUE = 64
        private const val MAX_RETIRED_TOMBSTONES = 512

        private val cacheLock = Any()
        private val retiredTombstones = LinkedHashSet<ProcessCacheKey>()
        private val processFrameCache = object : LruCache<ProcessCacheKey, AndroidThumbnailFrame>(MAX_PROCESS_CACHE_BYTES) {
            override fun sizeOf(key: ProcessCacheKey, value: AndroidThumbnailFrame): Int =
                value.allocationBytes.coerceIn(1L, Int.MAX_VALUE.toLong()).toInt()

            override fun entryRemoved(
                evicted: Boolean,
                key: ProcessCacheKey,
                oldValue: AndroidThumbnailFrame,
                newValue: AndroidThumbnailFrame?,
            ) {
                if (oldValue !== newValue) {
                    oldValue.evictFromProcessCache()
                }
            }
        }

        private var currentSession: AndroidLibraryThumbnails? = null
        private val retainedSessions = linkedSetOf<AndroidLibraryThumbnails>()

        internal fun isRetired(key: ProcessCacheKey): Boolean = synchronized(cacheLock) {
            key in retiredTombstones
        }

        internal fun getProcessCachedFrame(reference: MediaReadRef): AndroidThumbnailFrame? =
            getProcessCachedFrame(ProcessCacheKey.of(reference), touch = true)

        private fun getProcessCachedFrame(key: ProcessCacheKey, touch: Boolean): AndroidThumbnailFrame? = synchronized(cacheLock) {
            if (key in retiredTombstones) return null
            if (touch) processFrameCache.get(key) else processFrameCache.snapshot()[key]
        }

        /** Promotes a recently watched or newly downloaded video's thumbnail to the MRU head. */
        fun touchCached(reference: MediaReadRef) {
            synchronized(cacheLock) {
                val key = ProcessCacheKey.of(reference)
                if (key !in retiredTombstones) {
                    processFrameCache.get(key)
                }
            }
        }

        internal fun putProcessCachedBitmap(reference: MediaReadRef, bitmap: Bitmap): AndroidThumbnailFrame? = synchronized(cacheLock) {
            val key = ProcessCacheKey.of(reference)
            if (key in retiredTombstones) return null
            processFrameCache.get(key)?.let { existing ->
                if (existing.peekBitmap() !== bitmap) bitmap.recycle()
                return existing
            }
            AndroidThumbnailFrame(bitmap, persistentInProcessCache = true).also { persistent ->
                processFrameCache.put(key, persistent)
            }
        }

        private fun evictRetiredFromProcessCache(reference: MediaReadRef) = synchronized(cacheLock) {
            val key = ProcessCacheKey.of(reference)
            retiredTombstones.add(key)
            while (retiredTombstones.size > MAX_RETIRED_TOMBSTONES) {
                val eldest = retiredTombstones.first()
                retiredTombstones.remove(eldest)
            }
            processFrameCache.remove(key)
        }

        /** Includes disposed sessions whose native completion has not returned yet. */
        fun retireExactSource(reference: MediaReadRef, onActuallyRetired: () -> Unit) {
            check(Looper.myLooper() == Looper.getMainLooper())
            evictRetiredFromProcessCache(reference)
            val owners = retainedSessions.toList()
            if (owners.isEmpty()) { onActuallyRetired(); return }
            var remaining = owners.size
            owners.forEach { owner -> owner.retireExact(reference) {
                remaining--
                if (remaining == 0) onActuallyRetired()
            } }
        }
    }
}

private class AndroidThumbnailBackend(
    private val openPublishedMedia: (MediaReadRef) -> FileInputStream,
    private val retainNativeReader: (MediaReadRef) -> AutoCloseable,
) : ThumbnailDecoder<AndroidThumbnailFrame>, ThumbnailWorkLane {
    /** The process gate keeps every surviving Java/native/read authority strongly reachable. */
    private class NativeOwner {
        val resources = ThumbnailReadResources()
        val extraction = SharedThumbnailExtraction() // Separate frame owner survives later input/fence close failure.
    }

    override fun submit(task: Runnable): Boolean {
        check(Looper.myLooper() == Looper.getMainLooper())
        val owner = NativeOwner()
        // This MAIN-thread claim serializes with recording's main-thread check-and-admit step.
        if (!OrdinaryMediaNativeResources.claim(owner)) return false
        return try {
            SharedThumbnailNativeLane.execute {
                workerOwner.set(owner)
                try { task.run() }
                finally { workerOwner.remove() }
            }
            true
        } catch (_: RejectedExecutionException) {
            // No native work was submitted, so no decoder/descriptor can exist for this owner.
            OrdinaryMediaNativeResources.released(owner)
            false
        }
    }

    /** Keep admission through the main-thread handoff, bounding pending completed bitmaps too. */
    fun captureCompletionRelease(): () -> Unit {
        val owner = workerOwner.get()
        return { if (owner != null && owner.resources.released) OrdinaryMediaNativeResources.released(owner) }
    }

    override fun decode(reference: MediaReadRef, cancelled: () -> Boolean): ThumbnailDecodeResult<AndroidThumbnailFrame> {
        val owner = workerOwner.get() ?: return ThumbnailDecodeResult.ReleaseUnconfirmed
        AndroidLibraryThumbnails.getProcessCachedFrame(reference)?.let { cached ->
            val released = owner.resources.releaseConfirmed()
            if (!released) {
                OrdinaryMediaNativeResources.unconfirmed()
                return ThumbnailDecodeResult.ReleaseUnconfirmed
            }
            return if (cancelled()) ThumbnailDecodeResult.Released(null) else ThumbnailDecodeResult.Released(cached)
        }
        val extraction = owner.extraction
        var released = false
        try {
            if (!cancelled()) {
                owner.resources.catalogFence = retainNativeReader(reference)
                val input = if (!cancelled()) openPublishedMedia(reference).also { owner.resources.input = it } else null
                if (!cancelled() && input != null) {
                    owner.resources.nativeReader = extraction // Own before native construction.
                    extraction.decode(cancelled) { it.publishedInput(input) }
                }
            }
        } catch (_: Exception) {
            // Fixed unavailable state only; no media path, title, URI or exception text is logged.
        } finally {
            released = owner.resources.releaseConfirmed()
            if (!released) OrdinaryMediaNativeResources.unconfirmed()
        }
        if (!released) return ThumbnailDecodeResult.ReleaseUnconfirmed
        val frame = if (extraction.released) extraction.takeFrame() else null
        if (frame == null) return ThumbnailDecodeResult.Released(null)
        val extracted = frame as AndroidThumbnailFrame
        if (cancelled()) {
            extracted.close()
            return ThumbnailDecodeResult.Released(null)
        }
        val bitmap = extracted.peekBitmap()
        if (bitmap != null) {
            val persistent = AndroidLibraryThumbnails.putProcessCachedBitmap(reference, bitmap)
            if (persistent != null) return ThumbnailDecodeResult.Released(persistent)
        }
        extracted.close()
        return ThumbnailDecodeResult.Released(null)
    }

    private companion object {
        val workerOwner = ThreadLocal<NativeOwner>()
    }
}
