package com.easysavevideo.save

import com.easysavevideo.core.model.OperationContext
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Fixed permanent transport instances, pinned by execution-owner identity for the entire retry loop.
 * This is a binding owner, not an executor: callers transfer through the acquired concrete port.
 * Releasing a binding never replaces a transport or clears an observed uncertain resource release.
 */
class FixedDirectTransferPool(
    ports: List<DirectTransferPort>,
) : DirectTransferPort {
    constructor(first: DirectTransferPort, second: DirectTransferPort) : this(listOf(first, second))

    private val lock = Any()
    private val slots: List<DirectTransferPort> = ports.toList()
    private val owners = arrayOfNulls<Any>(slots.size)
    private val recoveryRequired = AtomicBoolean(false)

    init {
        require(slots.size in 2..5) { "2..5 transfer instances are required" }
        for (i in slots.indices) {
            for (j in i + 1 until slots.size) {
                require(slots[i] !== slots[j]) { "Distinct transfer instances are required" }
            }
        }
    }

    /** Existing owners retain their exact binding; a poisoned pool never creates a new binding. */
    fun acquire(owner: Any): DirectTransferPort? {
        // Delegate calls are deliberately outside the binding monitor.
        requiresProcessRecovery()
        return synchronized(lock) {
            val existing = owners.indexOfFirst { it === owner }
            when {
                existing >= 0 -> slots[existing]
                recoveryRequired.get() -> null
                else -> {
                    val free = owners.indexOfFirst { it == null }
                    if (free >= 0) slots[free].also { owners[free] = owner } else null
                }
            }
        }
    }

    /** Removes only this exact owner, at most once. Resource recovery remains independently latched. */
    fun release(owner: Any): Boolean {
        requiresProcessRecovery()
        return synchronized(lock) {
            val existing = owners.indexOfFirst { it === owner }
            if (existing >= 0) {
                owners[existing] = null
                true
            } else {
                false
            }
        }
    }

    override fun requiresProcessRecovery(): Boolean {
        // Do not short-circuit or consult only occupied slots: idle transports may still be draining.
        for (port in slots) observeRecovery(port)
        return recoveryRequired.get()
    }

    private fun observeRecovery(port: DirectTransferPort) {
        val unreleased = try { port.requiresProcessRecovery() }
        catch (_: Exception) { true }
        // Latch each observation immediately, before consulting the other port.
        if (unreleased) recoveryRequired.set(true)
    }

    override fun transfer(
        resource: SelectedMediaResource,
        artifact: StagingArtifact,
        checkpoint: DownloadCheckpoint?,
        context: OperationContext,
        limits: SaveLimits,
        progress: TransferProgress,
    ): TransferResult = throw SaveFailure(SaveError.BUSY)
}
