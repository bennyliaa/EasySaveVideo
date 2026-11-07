package com.easysavevideo.app.library

import com.easysavevideo.library.*
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

enum class BatchDeleteStatus { DELETED, DELETE_PENDING, STALE, UNAVAILABLE, FAILED_UNCONFIRMED, CANCELLED_BEFORE_START }

data class BatchDeleteItemResult(val ref: MediaReadRef, val status: BatchDeleteStatus) {
    override fun toString() = "BatchDeleteItemResult(status=$status)"
}

/**
 * One explicit confirmation of an exact current-page snapshot, executed once through the existing
 * single-item confirmed delete port. Each item is its own durable CAS request; a later item never
 * substitutes a nearby one, and an exception after the write is reported as unconfirmed, never as
 * unchanged or deleted. DELETE_PENDING stays pending until the existing cleanup poll confirms it.
 */
internal class LibraryBatchDelete(refs: List<MediaReadRef>) {
    val references: List<MediaReadRef> = refs.toList()
    private val executed = AtomicBoolean(false)
    private val operationIds = references.map { UUID.randomUUID().toString() }

    init {
        require(references.size in 1..LibraryLimits.MAX_PAGE_SIZE)
        require(references.map { it.itemId }.distinct().size == references.size)
    }

    fun execute(repository: LibraryRepository, cancelled: () -> Boolean): List<BatchDeleteItemResult> {
        check(executed.compareAndSet(false, true)) { "Batch already consumed" }
        return references.mapIndexed { index, ref ->
            val status = if (cancelled()) BatchDeleteStatus.CANCELLED_BEFORE_START else {
                try {
                    val current = repository.item(ref.itemId)
                    when {
                        current == null || current.lifecycle != MediaLifecycle.READY -> BatchDeleteStatus.UNAVAILABLE
                        current.readRef() != ref -> BatchDeleteStatus.STALE
                        cancelled() -> BatchDeleteStatus.CANCELLED_BEFORE_START
                        else -> when (repository.requestDelete(ConfirmedDeleteRequest(ref, operationIds[index], confirmed = true))) {
                            DeleteOutcome.DELETED -> BatchDeleteStatus.DELETED
                            DeleteOutcome.DELETE_PENDING -> BatchDeleteStatus.DELETE_PENDING
                        }
                    }
                } catch (failure: LibraryFailure) {
                    when (failure.code) {
                        LibraryError.STALE_REVISION -> BatchDeleteStatus.STALE
                        LibraryError.NOT_FOUND -> BatchDeleteStatus.UNAVAILABLE
                        else -> BatchDeleteStatus.FAILED_UNCONFIRMED
                    }
                } catch (_: Exception) { BatchDeleteStatus.FAILED_UNCONFIRMED }
            }
            BatchDeleteItemResult(ref, status)
        }
    }

    override fun toString() = "LibraryBatchDelete(count=${references.size})"
}
