package com.easysavevideo.app.discovery

import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.easysavevideo.app.storage.SearxngConfigurationRead
import com.easysavevideo.app.storage.SearxngConfigurationStore
import com.easysavevideo.app.storage.SearxngConfigurationWrite
import com.easysavevideo.app.storage.readableConfiguration
import com.easysavevideo.searxng.SearxngResultFormat
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

enum class SearxngConfigurationAction { ADD, EDIT, DELETE, RESET }

/** UI claims cannot move between controller instances, actions, slots, reloads, or committed generations. */
class SearxngConfigurationClaim internal constructor(internal val owner: Any, internal val epoch: Long,
    val generation: String, val slotId: String?, val kind: SearxngConfigurationAction) {
    override fun toString() = "SearxngConfigurationClaim([redacted])"
}

enum class SearxngConfigurationStatus { NOT_LOADED, MISSING, READY, MALFORMED, UNAVAILABLE, CLOSED }

data class SearxngConfigurationState(
    val status: SearxngConfigurationStatus = SearxngConfigurationStatus.NOT_LOADED,
    val config: SearxngSourceConfiguration? = null,
    val busy: Boolean = false,
    /** A string resource id rendered in the UI language. */
    val notice: Int? = null,
) {
    val loaded: Boolean get() = status != SearxngConfigurationStatus.NOT_LOADED
    val unavailable: Boolean get() = status in setOf(SearxngConfigurationStatus.MALFORMED,
        SearxngConfigurationStatus.UNAVAILABLE, SearxngConfigurationStatus.CLOSED)
    val editable: Boolean get() = config != null && loaded && !unavailable && !busy
    override fun toString() = "SearxngConfigurationState([redacted])"
}

/**
 * Construct on main, then call reload(). Construction performs no filesystem access. Public
 * controls/publication use main; storage and onCommitted use the serialized I/O executor.
 * Callbacks only fence/invalidate discovery. None may submit or reissue a query.
 * Tests can inject queued executors and publication without Android's Looper.
 */
class SearxngConfigurationController(
    private val store: SearxngConfigurationStore,
    private val onChangeStarting: () -> Unit = {},
    private val onCommitted: (SearxngSourceConfiguration) -> Unit = {},
    private val onChangeFinished: () -> Unit = {},
    private val onLoaded: (SearxngConfigurationState) -> Unit = {},
    private val io: Executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "esv-source-config").apply { isDaemon = true }
    },
    private val publish: ((() -> Unit) -> Unit) = defaultPublisher(),
) : AutoCloseable {
    private val owner = Any()
    private var epoch = 0L
    // UI ownership changes retire dialogs without cancelling an already accepted operation.
    private var claimEpoch = 0L
    private var closed = false
    var state by mutableStateOf(SearxngConfigurationState())
        private set

    @Synchronized fun beginAdd(): SearxngConfigurationClaim? =
        if (state.config?.let { it.slots.size < SearxngConfigurationPolicy.MAX_INSTANCES &&
            it.nextInstanceOrdinal < Long.MAX_VALUE } == true) claim(null, SearxngConfigurationAction.ADD) else null
    @Synchronized fun beginEdit(slotId: String): SearxngConfigurationClaim? =
        if (state.config?.slots?.any { it.id == slotId } == true) claim(slotId, SearxngConfigurationAction.EDIT) else null
    @Synchronized fun beginDelete(slotId: String): SearxngConfigurationClaim? =
        if (state.config?.slots?.any { it.id == slotId } == true) claim(slotId, SearxngConfigurationAction.DELETE) else null
    @Synchronized fun beginReset(): SearxngConfigurationClaim? = claim(null, SearxngConfigurationAction.RESET)
    private fun claim(slotId: String?, kind: SearxngConfigurationAction): SearxngConfigurationClaim? =
        if (closed || !state.editable) null else SearxngConfigurationClaim(owner, claimEpoch, state.config!!.generation, slotId, kind)
    @Synchronized fun isCurrent(claim: SearxngConfigurationClaim): Boolean = !closed && state.editable &&
        claim.owner === owner && claim.epoch == claimEpoch && claim.generation == state.config?.generation &&
        (claim.slotId == null || state.config?.slots?.any { it.id == claim.slotId } == true)

    /** Retire editor claims only. A queued write/read and its terminal publication still own epoch. */
    @Synchronized fun invalidateClaims() { claimEpoch++ }

    @Synchronized fun reload(): Boolean {
        if (closed || state.busy) return false
        val operation = ++epoch
        invalidateClaims()
        state = state.copy(busy = true, notice = null)
        return enqueue(operation, {
            val loaded = try { store.load() } catch (_: Exception) { SearxngConfigurationRead.Unavailable }
            publish {
                synchronized(this) {
                    if (closed || operation != epoch) return@synchronized
                    state = readState(loaded)
                    onLoaded(state)
                }
            }
        }, started = false)
    }

    @Synchronized fun add(claim: SearxngConfigurationClaim, searchUrl: String, enabled: Boolean = false,
        acknowledged: Boolean, format: SearxngResultFormat = SearxngResultFormat.JSON_VIDEOS): Boolean {
        if (!isCurrent(claim) || claim.kind != SearxngConfigurationAction.ADD || claim.slotId != null) return rejectStale()
        return apply(claim, SearxngConfigurationPolicy.add(state.config!!, searchUrl, enabled, acknowledged, format))
    }
    @Synchronized fun remove(claim: SearxngConfigurationClaim): Boolean {
        if (!isCurrent(claim) || claim.kind != SearxngConfigurationAction.DELETE || claim.slotId == null) return rejectStale()
        return apply(claim, SearxngConfigurationPolicy.remove(state.config!!, claim.slotId))
    }
    @Synchronized fun replace(claim: SearxngConfigurationClaim, searchUrl: String, enabled: Boolean,
        acknowledged: Boolean, format: SearxngResultFormat = state.config?.slots?.firstOrNull { it.id == claim.slotId }?.format
            ?: SearxngResultFormat.JSON_VIDEOS): Boolean {
        if (!isCurrent(claim) || claim.kind != SearxngConfigurationAction.EDIT || claim.slotId == null) return rejectStale()
        return apply(claim, SearxngConfigurationPolicy.replace(state.config!!, claim.slotId, searchUrl, enabled, acknowledged, format))
    }
    @Synchronized fun reset(claim: SearxngConfigurationClaim): Boolean {
        if (!isCurrent(claim) || claim.kind != SearxngConfigurationAction.RESET || claim.slotId != null) return rejectStale()
        return apply(claim, SearxngConfigurationPolicy.reset(state.config!!))
    }

    private fun rejectStale(): Boolean {
        if (!closed) state = state.copy(notice = com.easysavevideo.app.R.string.sx7_changed_reopen)
        return false
    }
    private fun apply(claim: SearxngConfigurationClaim, edit: SearxngConfigurationEdit): Boolean {
        when (edit) {
            SearxngConfigurationEdit.Unchanged -> { state = state.copy(notice = com.easysavevideo.app.R.string.sx7_unchanged); return false }
            is SearxngConfigurationEdit.Rejected -> { state = state.copy(notice = issueResource(edit.issue)); return false }
            is SearxngConfigurationEdit.Accepted -> {
                val operation = ++epoch
                invalidateClaims()
                state = state.copy(busy = true, notice = null)
                try { onChangeStarting() } catch (_: Exception) {
                    state = state.copy(busy = false, notice = com.easysavevideo.app.R.string.sx7_cannot_apply)
                    onChangeFinished(); return false
                }
                return enqueue(operation, {
                    val result = try { store.replace(claim.generation, edit.config) }
                    catch (_: Exception) { SearxngConfigurationWrite.Unavailable }
                    var synchronizedRuntime = true
                    if (result is SearxngConfigurationWrite.Committed) {
                        try { onCommitted(result.config) } catch (_: Exception) { synchronizedRuntime = false }
                    }
                    publish {
                        synchronized(this) {
                            if (closed || operation != epoch) return@synchronized
                            state = when {
                                !synchronizedRuntime -> SearxngConfigurationState(SearxngConfigurationStatus.UNAVAILABLE,
                                    notice = com.easysavevideo.app.R.string.sx7_saved_sync_failed)
                                result is SearxngConfigurationWrite.Committed -> SearxngConfigurationState(
                                    SearxngConfigurationStatus.READY, result.config, notice = com.easysavevideo.app.R.string.sx7_saved)
                                result is SearxngConfigurationWrite.Conflict -> SearxngConfigurationState(
                                    SearxngConfigurationStatus.UNAVAILABLE,
                                    notice = com.easysavevideo.app.R.string.sx7_changed_unverifiable)
                                else -> SearxngConfigurationState(SearxngConfigurationStatus.UNAVAILABLE,
                                    notice = com.easysavevideo.app.R.string.sx7_write_failed)
                            }
                            onChangeFinished()
                        }
                    }
                }, started = true)
            }
        }
    }

    private fun enqueue(operation: Long, work: () -> Unit, started: Boolean): Boolean = try {
        io.execute(work); true
    } catch (_: Exception) {
        if (!closed && operation == epoch) state = SearxngConfigurationState(SearxngConfigurationStatus.UNAVAILABLE,
            notice = com.easysavevideo.app.R.string.sx7_local_unavailable)
        if (started) onChangeFinished() else onLoaded(state)
        false
    }
    @Synchronized override fun close() {
        if (closed) return
        closed = true; epoch++; invalidateClaims()
        state = SearxngConfigurationState(SearxngConfigurationStatus.CLOSED)
        (io as? ExecutorService)?.shutdown()
    }

    companion object {
        private fun defaultPublisher(): ((() -> Unit) -> Unit) {
            val main = Handler(Looper.getMainLooper())
            return { action -> main.post(action); Unit }
        }
        private fun readState(value: SearxngConfigurationRead) = SearxngConfigurationState(
            when (value) {
                SearxngConfigurationRead.Missing -> SearxngConfigurationStatus.MISSING
                is SearxngConfigurationRead.Present -> SearxngConfigurationStatus.READY
                SearxngConfigurationRead.Malformed -> SearxngConfigurationStatus.MALFORMED
                SearxngConfigurationRead.Unavailable -> SearxngConfigurationStatus.UNAVAILABLE
            }, value.readableConfiguration())
        /** INSTANCE_LIMIT takes [SearxngConfigurationPolicy.MAX_INSTANCES]; see the composable searxngIssueText. */
        fun issueResource(issue: SearxngConfigurationIssue): Int = when (issue) {
            SearxngConfigurationIssue.INVALID_ENDPOINT -> com.easysavevideo.app.R.string.sx7_issue_endpoint
            SearxngConfigurationIssue.DUPLICATE_ORIGIN -> com.easysavevideo.app.R.string.sx7_issue_duplicate
            SearxngConfigurationIssue.ACKNOWLEDGEMENT_REQUIRED -> com.easysavevideo.app.R.string.sx7_issue_ack
            SearxngConfigurationIssue.REVISION_EXHAUSTED -> com.easysavevideo.app.R.string.sx7_issue_revision
            SearxngConfigurationIssue.UNKNOWN_SLOT -> com.easysavevideo.app.R.string.sx7_issue_unknown_slot
            SearxngConfigurationIssue.INSTANCE_LIMIT -> com.easysavevideo.app.R.string.sx7_issue_instance_limit
            SearxngConfigurationIssue.ID_EXHAUSTED -> com.easysavevideo.app.R.string.sx7_issue_id_exhausted
        }
    }
}

/** Renders a configuration issue in the UI language (the instance limit carries its maximum). */
@androidx.compose.runtime.Composable
internal fun searxngIssueText(issue: SearxngConfigurationIssue): String = androidx.compose.ui.res.stringResource(
    SearxngConfigurationController.issueResource(issue), SearxngConfigurationPolicy.MAX_INSTANCES)
