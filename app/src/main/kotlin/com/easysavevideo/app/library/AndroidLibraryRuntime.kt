package com.easysavevideo.app.library

import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.easysavevideo.library.*
import com.easysavevideo.app.ui.RuntimeMessageCopy
import com.easysavevideo.app.ui.RuntimeMessageText
import com.easysavevideo.app.library.destination.DirectoryPickerLifecycle
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** Immutable UI snapshots contain catalog identities, never storage paths or file descriptors. */
data class LibraryViewState(
    val query: LibraryQuery = LibraryQuery(pageSize = 50),
    val folder: LibraryFolder? = null,
    val folders: List<LibraryFolder> = emptyList(),
    val folderPage: Int = 0,
    val items: List<MediaItem> = emptyList(),
    val nextCursor: LibraryCursor? = null,
    val totalItemCount: Int? = null,
    val catalogVersion: Long = 0L,
    val loading: Boolean = false,
    val ready: Boolean = false,
    val foreground: Boolean = false,
    val busy: Boolean = false,
    val selected: LibrarySelection? = null,
    val editor: LibraryNameEditor? = null,
    val move: LibraryMoveSelection? = null,
    val batchMoveResults: List<BatchMoveItemResult> = emptyList(),
    val batchMoveNames: List<String> = emptyList(),
    val deletion: LibraryDeleteSelection? = null,
    /** V5 multi-select delete: the exact confirmed page snapshot, then one result per item. */
    val batchDeletion: LibraryBatchDeleteSelection? = null,
    val batchDeleteResults: List<BatchDeleteItemResult> = emptyList(),
    val batchDeleteNames: List<String> = emptyList(),
    val pendingDeletes: Set<String> = emptySet(),
    val pendingDeleteCount: Int = 0,
    val notice: String? = null,
)

sealed interface LibrarySelection {
    val id: String
    val revision: Long
    val name: String
    data class Media(val item: MediaItem) : LibrarySelection {
        override val id get() = item.itemId
        override val revision get() = item.revision
        override val name get() = item.displayName
    }
    data class Folder(val folder: LibraryFolder) : LibrarySelection {
        override val id get() = folder.folderId
        override val revision get() = folder.revision
        override val name get() = folder.displayName
    }
}

data class LibraryNameEditor(val target: LibrarySelection?, val parentId: String?, val name: String)
data class LibraryMoveSelection(val target: LibrarySelection, val originFolderId: String?, val batchRefs: List<MediaReadRef> = emptyList())
data class LibraryBatchDeleteSelection(val refs: List<MediaReadRef>, val names: List<String>) {
    override fun toString() = "LibraryBatchDeleteSelection(count=${refs.size})"
}
data class LibraryDeleteSelection(val target: LibrarySelection) {
    /** Identity and exact revision are part of consent, including the representation generation. */
    fun matches(selection: LibrarySelection?): Boolean = target == selection
}

/**
 * One bounded lane owns all repository calls. A new query removes its queued predecessor; an
 * already-running bounded repository read may finish, but only its exact UI generation can publish.
 * Accepted writes are not interrupted during durable mutation. Leaving/disposing clears consent,
 * prevents new work, and closes the lane orderly without closing the injected shared storage owner.
 */
class AndroidLibraryRuntime internal constructor(
    private val repository: LibraryRepository,
    private val ui: LibraryUiDispatcher,
    private val work: LibraryWorkLane,
    /** Notices are rendered from finite keys in the app language; no free-form copy lives here. */
    private val text: RuntimeMessageText,
    initialPageSize: Int = 50,
) : AutoCloseable {
    internal constructor(repository: LibraryRepository, text: RuntimeMessageText, initialPageSize: Int = 50) :
        this(repository, AndroidLibraryUiDispatcher(), BoundedLibraryWorkLane(), text, initialPageSize)

    var state by mutableStateOf(LibraryViewState(query = LibraryQuery(pageSize = initialPageSize.coerceIn(1, LibraryLimits.MAX_PAGE_SIZE)))); private set
    private var disposed = false
    private var generation = 0L
    private var queuedRead: Runnable? = null
    private var delayedSearch: Runnable? = null
    private var deletePoll: Runnable? = null
    private var batchMoveCancellation: AtomicBoolean? = null
    private var userIntentEpoch = 0L
    private var pickerPageReturn: LibraryPickerPageReturn? = null

    internal fun beginPickerReturn(selection: LibraryBatchSelection, lifecycle: DirectoryPickerLifecycle,
        related: () -> Boolean, onStale: () -> Unit): LibraryPickerPageReturn? {
        ui.requireCurrentThread()
        if (disposed || !batchSelectionIsCurrent(selection, state) || !lifecycle.expectedPickerPause() || !related()) return null
        pickerPageReturn?.let { retirePickerReturn(it, stale = true) }
        cancelDeletePoll()
        return LibraryPickerPageReturn(this, selection, userIntentEpoch, lifecycle, related, onStale)
            .also { pickerPageReturn = it }
    }

    private fun ownsPickerReturn(lease: LibraryPickerPageReturn): Boolean =
        !disposed && pickerPageReturn === lease && !lease.retired && lease.intentEpoch == userIntentEpoch &&
            lease.selection.query == state.query && lease.lifecycle.active() && !lease.lifecycle.confirmedOnce && lease.related()

    internal fun pickerReturnIsCurrent(lease: LibraryPickerPageReturn): Boolean {
        ui.requireCurrentThread()
        return ownsPickerReturn(lease) && lease.revalidated && batchSelectionIsCurrent(lease.selection, state)
    }

    internal fun retirePickerReturn(lease: LibraryPickerPageReturn, stale: Boolean = false) {
        ui.requireCurrentThread()
        if (pickerPageReturn !== lease) return
        pickerPageReturn = null
        lease.retired = true
        if (lease.refreshStarted && !lease.revalidated && state.loading) {
            invalidateRead()
            state = state.copy(loading = false, ready = false)
        }
        if (stale) lease.onStale()
        scheduleDeletePoll()
    }

    /** Explicit user intent is irreversible even if query/selection values later become equal. */
    private fun userIntent() {
        userIntentEpoch++
        pickerPageReturn?.let { retirePickerReturn(it, stale = true) }
    }

    fun setForeground(value: Boolean) {
        ui.requireCurrentThread()
        if (disposed) return
        val lease = pickerPageReturn?.takeIf { ownsPickerReturn(it) }
        if (lease == null) pickerPageReturn?.let { retirePickerReturn(it, stale = true) }
        val returnedResult = value && lease != null && lease.lifecycle.canConfirm(true) && !lease.refreshStarted
        if (state.foreground == value && !returnedResult) return
        if (state.foreground != value) {
            if (!value) batchMoveCancellation?.set(true)
            invalidateRead()
            state = state.copy(foreground = value, loading = false, selected = null, editor = null, deletion = null, batchDeletion = null, move = null)
        }
        if (!value) { cancelDeletePoll(); return }
        if (lease != null) {
            // A WAITING resume cannot spend the eventual matching-result allowance or reset its page.
            if (returnedResult) {
                lease.refreshStarted = true
                load(lease.selection.query, retryPending = true, returningPicker = lease)
            }
        } else if (!state.busy) {
            // Original UI01:38 preserves the root reading page, not transient command authority.
            // Revalidate this cursor through the repository; load still falls back on STALE_PAGE.
            load(state.query, retryPending = true)
        }
    }

    fun refresh(preserveSelection: Boolean = false) {
        ui.requireCurrentThread()
        if (!available() || state.busy) return
        userIntent()
        load(state.query.copy(cursor = null), retryPending = true, preserveSelection = preserveSelection)
    }

    fun search(text: String) {
        ui.requireCurrentThread()
        if (!available() || state.busy || state.move != null) return
        userIntent()
        invalidateRead()
        val bounded = boundedLibraryText(text, LibraryLimits.MAX_SEARCH_UTF8_BYTES)
        val query = try { state.query.copy(text = bounded, cursor = null) } catch (_: LibraryFailure) {
            state = state.copy(notice = this.text.get(RuntimeMessageCopy.LIBRARY_SEARCH_UNSUPPORTED), loading = false); return
        }
        state = state.copy(query = query, selected = null, deletion = null, editor = null, items = emptyList(), nextCursor = null, loading = true)
        val expected = generation
        val task = Runnable {
            delayedSearch = null
            if (!disposed && state.foreground && generation == expected) load(query)
        }
        delayedSearch = task
        ui.later(task, 250)
    }

    /** Only the rendered snapshot owns this explicit clear, including same-query new lifecycles. */
    fun clearSearch(expectedState: LibraryViewState) {
        ui.requireCurrentThread()
        if (!available() || state.busy || state.move != null || state !== expectedState || expectedState.query.text.isEmpty()) return
        search("")
    }

    fun sort(sort: LibrarySort) {
        ui.requireCurrentThread()
        if (!available() || state.busy || state.move != null) return
        userIntent()
        load(state.query.copy(sort = sort, cursor = null))
    }

    fun reverseSort() {
        ui.requireCurrentThread()
        if (!available() || state.busy || state.move != null) return
        userIntent()
        val direction = if (state.query.direction == SortDirection.ASCENDING) SortDirection.DESCENDING else SortDirection.ASCENDING
        load(state.query.copy(direction = direction, cursor = null))
    }

    fun setPageSize(pageSize: Int) {
        ui.requireCurrentThread()
        val bounded = pageSize.coerceIn(1, LibraryLimits.MAX_PAGE_SIZE)
        if (!available() || state.busy || state.loading || state.query.pageSize == bounded) return
        userIntent()
        load(state.query.copy(pageSize = bounded, cursor = null))
    }

    fun nextPage() {
        ui.requireCurrentThread()
        if (!available() || state.busy || state.loading) return
        state.nextCursor?.let { userIntent(); load(state.query.copy(cursor = it)) }
    }

    fun previousPage() {
        ui.requireCurrentThread()
        if (!available() || state.busy || state.loading) return
        val cursor = state.query.cursor ?: return
        userIntent()
        val previous = if (cursor.offset <= state.query.pageSize) null else cursor.copy(offset = cursor.offset - state.query.pageSize)
        load(state.query.copy(cursor = previous))
    }

    fun goToPage(pageIndex: Int) {
        ui.requireCurrentThread()
        if (!available() || state.busy || state.loading) return
        val size = state.query.pageSize.coerceAtLeast(1)
        val targetPage = pageIndex.coerceAtLeast(0)
        val currentPage = (state.query.cursor?.offset ?: 0) / size
        if (targetPage == currentPage) return
        val targetOffset = targetPage.toLong() * size.toLong()
        if (targetOffset > Int.MAX_VALUE) return
        userIntent()
        val version = state.nextCursor?.catalogVersion ?: state.query.cursor?.catalogVersion ?: state.catalogVersion
        val nextCursor = if (targetOffset == 0L) null else LibraryCursor(version, state.query.queryKey(), targetOffset.toInt())
        load(state.query.copy(cursor = nextCursor))
    }

    fun folderPage(page: Int) {
        ui.requireCurrentThread()
        if (!available() || state.busy) return
        userIntent()
        state = state.copy(folderPage = page.coerceIn(0, ((state.folders.size - 1).coerceAtLeast(0) / FOLDER_PAGE_SIZE)))
    }

    fun enterFolder(folderId: String?) {
        ui.requireCurrentThread()
        if (!available() || state.busy) return
        userIntent()
        load(state.query.copy(folderId = folderId, text = "", cursor = null))
    }

    fun up() { enterFolder(state.folder?.parentId) }

    fun select(item: MediaItem) {
        ui.requireCurrentThread()
        if (!available() || state.busy || state.loading || state.move != null || item.lifecycle != MediaLifecycle.READY) return
        if (state.items.none { it == item }) return
        userIntent()
        state = state.copy(selected = LibrarySelection.Media(item), editor = null, deletion = null)
    }

    fun select(folder: LibraryFolder) {
        ui.requireCurrentThread()
        if (!available() || state.busy || state.loading || state.move != null) return
        if (state.folders.none { it == folder }) return
        userIntent()
        state = state.copy(selected = LibrarySelection.Folder(folder), editor = null, deletion = null)
    }

    /** Consume only the exact current, foreground selection before handing its reference to a route. */
    fun takeSelectedReadRef(selection: LibrarySelection.Media): MediaReadRef? {
        ui.requireCurrentThread()
        if (!available() || state.busy || state.loading || !state.ready || state.selected != selection ||
            state.items.none { it == selection.item }) return null
        val ref = selection.item.readRef()
        userIntent()
        state = state.copy(selected = null, editor = null, deletion = null)
        return ref
    }

    /** Consume an exact ready media card reference directly for single-tap playback. */
    fun takeItemReadRef(item: MediaItem): MediaReadRef? {
        ui.requireCurrentThread()
        if (!available() || state.busy || state.loading || !state.ready || state.move != null ||
            item.lifecycle != MediaLifecycle.READY || state.items.none { it == item }) return null
        val ref = item.readRef()
        userIntent()
        state = state.copy(selected = null, editor = null, deletion = null)
        return ref
    }

    fun dismissSelection() {
        ui.requireCurrentThread()
        userIntent()
        state = state.copy(selected = null, editor = null, deletion = null)
    }

    fun createFolder() {
        ui.requireCurrentThread()
        if (!available() || state.busy || state.loading || state.move != null) return
        userIntent()
        state = state.copy(selected = null, editor = LibraryNameEditor(null, state.query.folderId, ""), deletion = null)
    }

    fun createFolderAtRoot() {
        ui.requireCurrentThread()
        if (!available() || state.busy || state.loading || state.move != null) return
        userIntent()
        state = state.copy(selected = null, editor = LibraryNameEditor(null, null, ""), deletion = null)
    }

    fun renameFolderDirect(folder: LibraryFolder) {
        ui.requireCurrentThread()
        if (!available() || state.busy || state.loading || state.move != null) return
        userIntent()
        val sel = LibrarySelection.Folder(folder)
        state = state.copy(selected = sel, editor = LibraryNameEditor(sel, folder.parentId, folder.displayName), deletion = null)
    }

    fun requestDeleteFolderDirect(folder: LibraryFolder) {
        ui.requireCurrentThread()
        if (!available() || state.busy || state.loading || state.move != null) return
        if (state.pendingDeletes.size >= LibraryLimits.MAX_DELETE_BATCH) {
            state = state.copy(notice = text.get(RuntimeMessageCopy.LIBRARY_DELETE_QUEUE_FULL))
            return
        }
        if (folder.itemCount != 0 || folder.childFolderCount != 0) {
            state = state.copy(notice = text.get(RuntimeMessageCopy.LIBRARY_FOLDER_HAS_CONTENT, folder.itemCount, folder.childFolderCount))
            return
        }
        userIntent()
        val sel = LibrarySelection.Folder(folder)
        state = state.copy(selected = sel, deletion = LibraryDeleteSelection(sel), editor = null)
    }

    fun rename() {
        ui.requireCurrentThread()
        if (!available() || state.busy) return
        val selected = currentActionSelection() ?: return
        state = state.copy(editor = LibraryNameEditor(selected, state.query.folderId, selected.name), deletion = null)
    }

    fun editName(name: String) {
        ui.requireCurrentThread()
        if (!available() || state.busy) return
        state.editor?.let { state = state.copy(editor = it.copy(name = boundedLibraryText(name, LibraryLimits.MAX_NAME_UTF8_BYTES))) }
    }

    fun cancelEditor() {
        ui.requireCurrentThread()
        if (state.busy) return
        state = state.copy(editor = null)
    }

    fun submitName() {
        ui.requireCurrentThread()
        if (!available() || state.busy) return
        val editor = state.editor ?: return
        libraryNameError(editor.name)?.let { state = state.copy(notice = text.get(it)); return }
        val validName = LibraryNames.validate(editor.name)
        val target = editor.target
        if (target != null && target != state.selected) { staleSelection(); return }
        val operationId = UUID.randomUUID().toString()
        mutate(text.get(RuntimeMessageCopy.LIBRARY_NAME_SAVED)) {
            when (target) {
                null -> repository.createFolder(validName, editor.parentId, operationId)
                is LibrarySelection.Media -> repository.renameItem(target.id, target.revision, validName, operationId)
                is LibrarySelection.Folder -> repository.renameFolder(target.id, target.revision, validName, operationId)
            }
            MutationResult()
        }
    }

    fun startMove() {
        ui.requireCurrentThread()
        if (!available() || state.busy) return
        val selected = currentActionSelection() ?: return
        state = state.copy(move = LibraryMoveSelection(selected, state.query.folderId), selected = null, editor = null, deletion = null)
        load(state.query.copy(folderId = null, text = "", cursor = null))
    }

    /** Admit only the exact current foreground page snapshot; never substitute nearby items. */
    fun startMoveBatch(refs: List<MediaReadRef>): Boolean {
        ui.requireCurrentThread()
        if (!available() || state.busy || state.loading || !state.ready || state.selected != null ||
            state.editor != null || state.deletion != null || state.move != null ||
            refs.size !in 1..LibraryLimits.MAX_PAGE_SIZE || refs.map { it.itemId }.distinct().size != refs.size) return false
        val snapshot = refs.toList()
        val items = snapshot.map { ref ->
            state.items.singleOrNull { it.itemId == ref.itemId }?.takeIf {
                it.lifecycle == MediaLifecycle.READY && it.readRef() == ref
            } ?: return false
        }
        userIntent()
        state = state.copy(move = LibraryMoveSelection(LibrarySelection.Media(items.first()), state.query.folderId, snapshot),
            batchMoveResults = emptyList(), batchMoveNames = items.map { it.displayName }, selected = null, editor = null, deletion = null)
        load(state.query.copy(folderId = null, text = "", cursor = null))
        return true
    }

    fun cancelMove() {
        ui.requireCurrentThread()
        batchMoveCancellation?.let { it.set(true); return }
        if (!available() || state.busy) return
        val move = state.move ?: return
        state = state.copy(move = null)
        enterFolder(move.originFolderId)
    }

    fun confirmMove() {
        ui.requireCurrentThread()
        if (!available() || state.busy || state.loading || !state.ready) return
        val move = state.move ?: return
        val destination = state.query.folderId
        if (move.batchRefs.isNotEmpty()) {
            confirmBatchMove(LibraryBatchMove(move.batchRefs, destination))
            return
        }
        if (move.target is LibrarySelection.Folder && move.target.id == destination) {
            state = state.copy(notice = text.get(RuntimeMessageCopy.LIBRARY_FOLDER_INTO_SELF))
            return
        }
        val operationId = UUID.randomUUID().toString()
        mutate(text.get(RuntimeMessageCopy.LIBRARY_MOVED)) {
            when (val target = move.target) {
                is LibrarySelection.Media -> repository.moveItem(target.id, target.revision, destination, operationId)
                is LibrarySelection.Folder -> repository.moveFolder(target.id, target.revision, destination, operationId)
            }
            MutationResult()
        }
    }

    private fun confirmBatchMove(batch: LibraryBatchMove) {
        invalidateRead(); cancelDeletePoll()
        val cancellation = AtomicBoolean(false)
        batchMoveCancellation = cancellation
        state = state.copy(busy = true, loading = false, notice = text.get(RuntimeMessageCopy.LIBRARY_BATCH_MOVING))
        val job = Runnable {
            val results = batch.execute(repository) { cancellation.get() }
            ui.post {
                if (disposed) return@post
                batchMoveCancellation = null
                state = state.copy(busy = false, move = null, batchMoveResults = results,
                    notice = libraryBatchMoveSummary(results, text))
                if (state.foreground) load(state.query.copy(cursor = null))
            }
        }
        if (!work.submit(job)) {
            batchMoveCancellation = null
            state = state.copy(busy = false, notice = text.get(libraryErrorCopy(LibraryError.BUSY)))
        }
    }

    fun requestDelete() {
        ui.requireCurrentThread()
        if (!available() || state.busy) return
        val selected = currentActionSelection() ?: return
        if (state.pendingDeletes.size >= LibraryLimits.MAX_DELETE_BATCH) {
            state = state.copy(notice = text.get(RuntimeMessageCopy.LIBRARY_DELETE_QUEUE_FULL))
            return
        }
        if (selected is LibrarySelection.Folder && (selected.folder.itemCount != 0 || selected.folder.childFolderCount != 0)) {
            state = state.copy(notice = text.get(RuntimeMessageCopy.LIBRARY_FOLDER_HAS_CONTENT, selected.folder.itemCount, selected.folder.childFolderCount))
            return
        }
        state = state.copy(deletion = LibraryDeleteSelection(selected), editor = null)
    }

    fun cancelDelete() {
        ui.requireCurrentThread()
        if (!state.busy) state = state.copy(deletion = null)
    }

    fun confirmDelete(confirmation: LibraryDeleteSelection) {
        ui.requireCurrentThread()
        if (!available() || state.busy) return
        if (state.deletion != confirmation || !confirmation.matches(state.selected)) { staleSelection(); return }
        val operationId = UUID.randomUUID().toString()
        val isMedia = confirmation.target is LibrarySelection.Media
        mutate(
            successText = if (isMedia) null else text.get(RuntimeMessageCopy.LIBRARY_DELETED),
            processingNotice = if (isMedia) null else text.get(RuntimeMessageCopy.LIBRARY_PROCESSING),
            suppressPendingNotice = isMedia,
        ) {
            when (val target = confirmation.target) {
                is LibrarySelection.Media -> {
                    val outcome = repository.requestDelete(ConfirmedDeleteRequest(target.item.readRef(), operationId, confirmed = true))
                    MutationResult(pendingDeleteId = target.id.takeIf { outcome == DeleteOutcome.DELETE_PENDING })
                }
                is LibrarySelection.Folder -> {
                    repository.deleteEmptyFolder(target.id, target.revision, operationId)
                    MutationResult(
                        redirectToParent = state.query.folderId == target.id,
                        parentFolderId = target.folder.parentId,
                    )
                }
            }
        }
    }

    /** Admit only the exact current foreground page snapshot for one explicit delete confirmation. */
    fun requestDeleteBatch(refs: List<MediaReadRef>): Boolean {
        ui.requireCurrentThread()
        if (!available() || state.busy || state.loading || !state.ready || state.selected != null ||
            state.editor != null || state.deletion != null || state.move != null || state.batchDeletion != null ||
            refs.size !in 1..LibraryLimits.MAX_PAGE_SIZE || refs.map { it.itemId }.distinct().size != refs.size) return false
        if (state.pendingDeletes.size + refs.size > LibraryLimits.MAX_DELETE_BATCH) {
            state = state.copy(notice = text.get(RuntimeMessageCopy.LIBRARY_DELETE_QUEUE_FULL))
            return false
        }
        val items = refs.map { ref ->
            state.items.singleOrNull { it.itemId == ref.itemId }?.takeIf {
                it.lifecycle == MediaLifecycle.READY && it.readRef() == ref
            } ?: return false
        }
        userIntent()
        state = state.copy(batchDeletion = LibraryBatchDeleteSelection(refs.toList(), items.map { it.displayName }),
            batchDeleteResults = emptyList(), batchDeleteNames = emptyList())
        return true
    }

    fun cancelDeleteBatch() {
        ui.requireCurrentThread()
        if (!state.busy) state = state.copy(batchDeletion = null)
    }

    fun confirmDeleteBatch(confirmation: LibraryBatchDeleteSelection) {
        ui.requireCurrentThread()
        if (!available() || state.busy || state.loading || !state.ready) return
        if (state.batchDeletion !== confirmation) return
        // Revalidate the exact snapshot against the current page before any write.
        if (confirmation.refs.any { ref -> state.items.none { it.lifecycle == MediaLifecycle.READY && it.readRef() == ref } }) {
            state = state.copy(batchDeletion = null); staleSelection(); return
        }
        val batch = LibraryBatchDelete(confirmation.refs)
        invalidateRead(); cancelDeletePoll()
        val cancellation = AtomicBoolean(false)
        batchMoveCancellation = cancellation
        state = state.copy(busy = true, loading = false, batchDeletion = null, notice = null)
        val job = Runnable {
            val results = batch.execute(repository) { cancellation.get() }
            ui.post {
                if (disposed) return@post
                batchMoveCancellation = null
                val pending = results.filter { it.status == BatchDeleteStatus.DELETE_PENDING }.map { it.ref.itemId }
                state = state.copy(busy = false, batchDeleteResults = results, batchDeleteNames = confirmation.names,
                    pendingDeletes = state.pendingDeletes + pending, pendingDeleteCount = state.pendingDeleteCount + pending.size)
                if (state.foreground) load(state.query.copy(cursor = null))
            }
        }
        if (!work.submit(job)) {
            batchMoveCancellation = null
            state = state.copy(busy = false, notice = text.get(libraryErrorCopy(LibraryError.BUSY)))
        }
    }

    fun dismissBatchDeleteResults() { ui.requireCurrentThread(); state = state.copy(batchDeleteResults = emptyList(), batchDeleteNames = emptyList()) }

    /** Dismiss also clears the finished batch-move per-item results shown with the summary. */
    fun dismissNotice() {
        ui.requireCurrentThread()
        state = if (state.move == null) state.copy(notice = null, batchMoveResults = emptyList(), batchMoveNames = emptyList())
            else state.copy(notice = null)
    }
    fun unavailableVault() { ui.requireCurrentThread(); state = state.copy(notice = text.get(RuntimeMessageCopy.LIBRARY_VAULT_UNAVAILABLE)) }
    fun unavailableExport() { ui.requireCurrentThread(); state = state.copy(notice = text.get(RuntimeMessageCopy.LIBRARY_EXPORT_UNAVAILABLE)) }

    private data class Loaded(val page: LibraryPage, val folder: LibraryFolder?, val folders: List<LibraryFolder>, val pending: Set<String>, val deleteReport: PendingDeleteReport?, val deleteUnknown: Boolean)
    private data class MutationResult(
        val pendingDeleteId: String? = null,
        val redirectToParent: Boolean = false,
        val parentFolderId: String? = null,
    )

    private fun load(query: LibraryQuery, retryPending: Boolean = false, preserveSelection: Boolean = false,
        returningPicker: LibraryPickerPageReturn? = null) {
        invalidateRead()
        if (!available()) return
        val token = generation
        val pending = state.pendingDeletes
        val sameQuery = query == state.query
        val sameFolder = query.folderId == state.query.folderId
        state = state.copy(query = query, loading = true, ready = sameQuery && state.ready, selected = state.selected.takeIf { preserveSelection && sameQuery }, editor = null, deletion = null, batchDeletion = null,
            items = if (sameQuery) state.items else emptyList(), nextCursor = if (sameQuery) state.nextCursor else null,
            folders = if (sameFolder) state.folders else emptyList(), folder = if (sameFolder) state.folder else null,
            folderPage = if (sameFolder) state.folderPage else 0)
        val job = Runnable {
            val loaded = try {
                val report = if (retryPending) repository.processPendingDeletes(LibraryLimits.MAX_DELETE_BATCH) else null
                val folder = query.folderId?.let { repository.folder(it) ?: throw LibraryFailure(LibraryError.NOT_FOUND) }
                val folders = repository.folders(query.folderId)
                if (folders.size > LibraryLimits.MAX_FOLDERS) throw LibraryFailure(LibraryError.RECOVERY_REQUIRED)
                var deleteUnknown = false
                val stillPending = pending.filterTo(linkedSetOf()) {
                    when (repository.item(it)?.lifecycle) {
                        MediaLifecycle.DELETED -> false
                        MediaLifecycle.DELETE_PENDING -> true
                        else -> { deleteUnknown = true; true }
                    }
                }
                Result.success(Loaded(repository.query(query), folder, folders.toList(), stillPending, report, deleteUnknown))
            } catch (failure: LibraryFailure) { Result.failure(failure) }
            catch (_: Exception) { Result.failure(LibraryFailure(LibraryError.STORAGE_FAILURE)) }
            ui.post {
                if (disposed || !state.foreground || generation != token ||
                    (returningPicker != null && !ownsPickerReturn(returningPicker))) return@post
                queuedRead = null
                loaded.fold(onSuccess = { result ->
                    state = state.copy(items = result.page.items.toList(), folders = result.folders,
                        folder = result.folder, nextCursor = result.page.nextCursor,
                        totalItemCount = result.page.totalCount, catalogVersion = result.page.catalogVersion,
                        loading = false, ready = true,
                        selected = libraryCurrentDetail(state.selected, result.page.items, result.folders) ?: state.selected,
                        folderPage = state.folderPage.coerceAtMost((result.folders.size - 1).coerceAtLeast(0) / FOLDER_PAGE_SIZE),
                        pendingDeletes = result.pending,
                        pendingDeleteCount = result.deleteReport?.pending?.coerceAtLeast(result.pending.size) ?: state.pendingDeleteCount.coerceAtLeast(result.pending.size),
                        notice = when {
                            result.deleteUnknown -> text.get(RuntimeMessageCopy.LIBRARY_DELETE_UNVERIFIABLE)
                            (result.deleteReport?.failed ?: 0) > 0 -> text.get(RuntimeMessageCopy.LIBRARY_DELETE_FAILED_PENDING)
                            else -> state.notice
                        })
                    pickerPageReturn?.let { lease ->
                        if (!ownsPickerReturn(lease) || !batchSelectionIsCurrent(lease.selection, state)) retirePickerReturn(lease, stale = true)
                        else if (lease === returningPicker) lease.revalidated = true
                    }
                    scheduleDeletePoll()
                }, onFailure = { throwable ->
                    val failure = throwable as LibraryFailure
                    state = state.copy(loading = false, ready = false, items = emptyList(), folders = emptyList(), nextCursor = null,
                        notice = text.get(libraryErrorCopy(failure.code)))
                    pickerPageReturn?.let { retirePickerReturn(it, stale = true) }
                    // The obsolete page is never appended or presented as a current snapshot.
                    if (failure.code == LibraryError.STALE_PAGE && query.cursor != null) load(query.copy(cursor = null))
                    else if (failure.code == LibraryError.NOT_FOUND && query.folderId != null) load(query.copy(folderId = null, cursor = null))
                    else scheduleDeletePoll()
                })
            }
        }
        queuedRead = job
        if (!work.submit(job)) {
            queuedRead = null
            state = state.copy(loading = false, ready = false, items = emptyList(), folders = emptyList(), nextCursor = null, notice = text.get(libraryErrorCopy(LibraryError.BUSY)))
            pickerPageReturn?.let { retirePickerReturn(it, stale = true) }
        }
    }

    private fun mutate(
        successText: String?,
        processingNotice: String? = text.get(RuntimeMessageCopy.LIBRARY_PROCESSING),
        suppressPendingNotice: Boolean = false,
        operation: () -> MutationResult,
    ) {
        invalidateRead()
        cancelDeletePoll()
        state = state.copy(busy = true, loading = false, editor = null, deletion = null, selected = null, notice = processingNotice)
        val job = Runnable {
            // Once accepted on the UI thread, a mutation finishes/reconciles its durable intent even
            // after backgrounding. It cannot be duplicated by a second tap or a recreated dialog.
            val result = try { Result.success(operation()) }
            catch (failure: LibraryFailure) { Result.failure(failure) }
            catch (_: Exception) { Result.failure(LibraryFailure(LibraryError.STORAGE_FAILURE)) }
            ui.post {
                if (disposed) return@post
                var nextQuery = state.query.copy(cursor = null)
                result.fold(onSuccess = { outcome ->
                    val pending = outcome.pendingDeleteId
                    if (outcome.redirectToParent) {
                        nextQuery = state.query.copy(folderId = outcome.parentFolderId, cursor = null)
                    }
                    state = state.copy(busy = false, move = null,
                        pendingDeletes = if (pending == null) state.pendingDeletes else state.pendingDeletes + pending,
                        pendingDeleteCount = if (pending == null) state.pendingDeleteCount else state.pendingDeleteCount + 1,
                        notice = if (pending == null) successText else if (suppressPendingNotice) null else text.get(RuntimeMessageCopy.LIBRARY_DELETE_PENDING_CLEANUP))
                }, onFailure = { throwable ->
                    state = state.copy(busy = false, move = null, notice = text.get(libraryErrorCopy((throwable as LibraryFailure).code)))
                })
                if (state.foreground) load(nextQuery)
            }
        }
        if (!work.submit(job)) state = state.copy(busy = false, notice = text.get(libraryErrorCopy(LibraryError.BUSY)))
    }

    private fun scheduleDeletePoll() {
        cancelDeletePoll()
        if (!available() || state.pendingDeleteCount == 0 || state.busy || pickerPageReturn?.revalidated == false) return
        val poll = Runnable {
            deletePoll = null
            if (available() && !state.busy && state.pendingDeleteCount > 0) {
                if (state.selected != null || state.editor != null || state.deletion != null || state.batchDeletion != null || state.move != null || state.loading) scheduleDeletePoll()
                else load(state.query, retryPending = true)
            }
        }
        deletePoll = poll
        ui.later(poll, 2_000)
    }

    private fun cancelDeletePoll() { deletePoll?.let(ui::remove); deletePoll = null }
    private fun currentActionSelection(): LibrarySelection? {
        if (!state.ready || state.loading) return null
        val selected = state.selected ?: return null
        if (libraryCurrentDetail(selected, state.items, state.folders) != selected) { staleSelection(); return null }
        return selected
    }
    private fun staleSelection() { state = state.copy(selected = null, editor = null, deletion = null, notice = text.get(RuntimeMessageCopy.LIBRARY_SELECTION_CHANGED)) }
    private fun available() = !disposed && state.foreground
    private fun invalidateRead() {
        generation++
        queuedRead?.let(work::remove); queuedRead = null
        delayedSearch?.let(ui::remove); delayedSearch = null
    }

    override fun close() {
        ui.requireCurrentThread()
        if (disposed) return
        pickerPageReturn?.let { retirePickerReturn(it, stale = true) }
        batchMoveCancellation?.set(true)
        disposed = true
        invalidateRead(); cancelDeletePoll()
        state = state.copy(foreground = false, loading = false, selected = null, editor = null, deletion = null, batchDeletion = null, move = null)
        work.close()
    }

    companion object { const val FOLDER_PAGE_SIZE = 50 }
}

internal interface LibraryUiDispatcher {
    fun requireCurrentThread()
    fun post(block: () -> Unit)
    fun later(task: Runnable, delayMillis: Long)
    fun remove(task: Runnable)
}
private class AndroidLibraryUiDispatcher : LibraryUiDispatcher {
    private val main = Handler(Looper.getMainLooper())
    override fun requireCurrentThread() { check(Looper.myLooper() == Looper.getMainLooper()) }
    override fun post(block: () -> Unit) { main.post(block) }
    override fun later(task: Runnable, delayMillis: Long) { main.postDelayed(task, delayMillis) }
    override fun remove(task: Runnable) { main.removeCallbacks(task) }
}
internal interface LibraryWorkLane : AutoCloseable {
    fun submit(task: Runnable): Boolean
    fun remove(task: Runnable)
}
private class BoundedLibraryWorkLane : LibraryWorkLane {
    private val executor = ThreadPoolExecutor(1, 1, 30, TimeUnit.SECONDS, ArrayBlockingQueue(8),
        { task -> Thread(task, "esv-library").apply { isDaemon = true } }, ThreadPoolExecutor.AbortPolicy())
    override fun submit(task: Runnable): Boolean = try { executor.execute(task); true } catch (_: java.util.concurrent.RejectedExecutionException) { false }
    override fun remove(task: Runnable) { executor.remove(task) }
    override fun close() { executor.shutdown() }
}

internal fun libraryBatchMoveSummary(results: List<BatchMoveItemResult>, text: RuntimeMessageText): String {
    fun count(status: BatchMoveStatus) = results.count { it.status == status }
    return text.get(RuntimeMessageCopy.LIBRARY_BATCH_MOVE_SUMMARY, count(BatchMoveStatus.MOVED), count(BatchMoveStatus.ALREADY_AT_TARGET),
        count(BatchMoveStatus.STALE), count(BatchMoveStatus.UNAVAILABLE), count(BatchMoveStatus.FAILED_UNCONFIRMED),
        count(BatchMoveStatus.CANCELLED_BEFORE_START))
}

internal fun boundedLibraryText(value: String, maxUtf8Bytes: Int): String {
    require(maxUtf8Bytes >= 0)
    var end = 0
    var bytes = 0
    while (end < value.length) {
        val codePoint = value.codePointAt(end)
        val nextBytes = when { codePoint <= 0x7f -> 1; codePoint <= 0x7ff -> 2; codePoint <= 0xffff -> 3; else -> 4 }
        if (bytes + nextBytes > maxUtf8Bytes) break
        bytes += nextBytes
        end += Character.charCount(codePoint)
    }
    return value.substring(0, end)
}

/** Finite display key for an invalid name, or null when the name is acceptable. */
internal fun libraryNameError(value: String): RuntimeMessageCopy? = try {
    LibraryNames.validate(value); null
} catch (_: LibraryFailure) { RuntimeMessageCopy.LIBRARY_NAME_RULES }

internal fun libraryErrorCopy(error: LibraryError): RuntimeMessageCopy = when (error) {
    LibraryError.INVALID_ID, LibraryError.INVALID_QUERY -> RuntimeMessageCopy.LIBRARY_ERROR_INVALID
    LibraryError.INVALID_NAME -> RuntimeMessageCopy.LIBRARY_ERROR_INVALID_NAME
    LibraryError.NOT_FOUND -> RuntimeMessageCopy.LIBRARY_ERROR_NOT_FOUND
    LibraryError.STALE_REVISION, LibraryError.STALE_PAGE -> RuntimeMessageCopy.LIBRARY_ERROR_STALE
    LibraryError.ALREADY_EXISTS -> RuntimeMessageCopy.LIBRARY_ERROR_EXISTS
    LibraryError.FOLDER_NOT_EMPTY -> RuntimeMessageCopy.LIBRARY_ERROR_FOLDER_NOT_EMPTY
    LibraryError.FOLDER_CYCLE -> RuntimeMessageCopy.LIBRARY_ERROR_FOLDER_CYCLE
    LibraryError.DEPTH_LIMIT -> RuntimeMessageCopy.LIBRARY_ERROR_DEPTH
    LibraryError.FOLDER_LIMIT -> RuntimeMessageCopy.LIBRARY_ERROR_FOLDER_LIMIT
    LibraryError.CONFIRMATION_REQUIRED -> RuntimeMessageCopy.LIBRARY_ERROR_CONFIRMATION
    LibraryError.BUSY -> RuntimeMessageCopy.LIBRARY_ERROR_BUSY
    LibraryError.STORAGE_FAILURE -> RuntimeMessageCopy.LIBRARY_ERROR_STORAGE
    LibraryError.RESOURCE_RELEASE_UNCONFIRMED -> RuntimeMessageCopy.LIBRARY_ERROR_RELEASE
    LibraryError.IDEMPOTENCY_CONFLICT -> RuntimeMessageCopy.LIBRARY_ERROR_IDEMPOTENCY
    LibraryError.RECOVERY_REQUIRED -> RuntimeMessageCopy.LIBRARY_ERROR_RECOVERY
}
