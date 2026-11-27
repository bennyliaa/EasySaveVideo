package com.easysavevideo.app.library.export

import com.easysavevideo.app.diagnostics.InitializationDiagnostic

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.easysavevideo.app.library.share.LibraryShareOwner
import com.easysavevideo.app.library.share.SharePolicy
import com.easysavevideo.app.library.share.ShareFailure
import com.easysavevideo.app.library.share.ShareError
import com.easysavevideo.app.save.storage.AndroidSaveStorage
import com.easysavevideo.library.MediaReadRef
import com.easysavevideo.library.MediaItem
import com.easysavevideo.library.MediaLifecycle
import com.easysavevideo.app.library.share.*
import com.easysavevideo.app.library.destination.AndroidFolderPickerHost
import com.easysavevideo.app.library.destination.AndroidFolderGrantRegistry
import com.easysavevideo.app.library.destination.FolderSelectionGate
import com.easysavevideo.app.library.destination.DirectoryPickerLifecycle
import com.easysavevideo.app.library.AndroidLibraryRuntime
import com.easysavevideo.app.library.LibraryBatchSelection
import com.easysavevideo.app.library.LibraryPickerPageReturn
import com.easysavevideo.library.export.*
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import com.easysavevideo.app.ui.RuntimeMessageCopy
import com.easysavevideo.app.ui.RuntimeMessageText

data class UnverifiedExportView(
    val operationId: String,
    val source: MediaReadRef,
    val label: String,
    val canAttemptCleanup: Boolean,
    val status: String,
) {
    override fun toString() = "UnverifiedExportView([redacted])"
}

/** UI snapshots expose no URI, private locator, stream or provider capability. */
enum class DirectoryExportNotice { PICKING, CONFIRM, COPYING, COMPLETED, STOPPED, STALE, UNAVAILABLE, UNCERTAIN, INTERRUPTED }
data class ExportViewState(
    val busy: Boolean = false,
    val canCancel: Boolean = false,
    val notice: String? = null,
    val recoverable: Long = 0,
    val recoveryCheck: ExportRecoveryCheckState = ExportRecoveryCheckState(),
    val canCleanupUnverified: Boolean = false,
    val unverifiedOperationId: String? = null,
    val unverified: List<UnverifiedExportView> = emptyList(),
    val unverifiedCount: Long = 0,
    val unverifiedPage: Long = 0,
    val unverifiedPages: Long = 0,
    val batchResults: List<BatchTransferItem> = emptyList(),
    val batchNames: List<String> = emptyList(),
    val batchCleanupPending: Boolean = false,
    val directoryNotice:DirectoryExportNotice? = null,
    val directoryConfirmation:DirectoryBatchConfirmation? = null,
    val initializationDiagnostic:InitializationDiagnostic? = null,
)

/** One app-scoped runtime; never reconstruct picker/grant authority from Activity saved state. */
class AndroidExportRuntime internal constructor(context: Context, private val storage: AndroidSaveStorage,
    /** Display copy only; error codes and diagnostics are unchanged and copy is never logged. */
    private val text: RuntimeMessageText) : AutoCloseable {
    private val application = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val journal = storage.exportJournal
    @Volatile private var destinationStateObserver: (() -> Unit)? = null
    private val port = AndroidExportPort(application, storage, journal) { destinationStateObserver?.invoke() }
    private val coordinator = ExportCoordinator(journal, port)
    private val worker = lane("esv-library-export", 2)
    private val controls = lane("esv-export-control", 4)
    @Volatile private var cancelled = AtomicBoolean(false)
    @Volatile private var sharing = false
    @Volatile private var operationId: String? = null
    @Volatile private var closed = false
    @Volatile private var activeShareBatch: ShareBatch? = null
    @Volatile private var batchActive = false
    @Volatile private var directoryBatchId:String? = null
    private val directoryGate=FolderSelectionGate()
    private var directoryHost:AndroidFolderPickerHost? = null
    private class DirectorySelection(val ticket:FolderSelectionGate.Ticket,val items:List<MediaItem>,val current:()->Boolean) {
        val confirmation=DirectoryBatchConfirmation()
        var pageReturn:LibraryPickerPageReturn?=null
        var uri:android.net.Uri?=null;var flags=0;val lifecycle=DirectoryPickerLifecycle()
    }
    private var directorySelection:DirectorySelection?=null
    private var pendingSaf: ExportRequest? = null
    private var pendingPickerResult = false
    var state by mutableStateOf(ExportViewState()); private set
    private val recoveryChecks = ExportRecoveryCheckController(
        enqueue = { work -> worker.execute(work) },
        post = { update -> main.post(update) },
        isRuntimeCurrent = { !closed },
        stopInterrupted = {
            storage.directoryExportBatches.stopInterrupted().forEach(coordinator::cancel)
            storage.directoryExportBatches.interruptedCount() > 0
        },
        recoverPending = { coordinator.recoverPending() },
        releaseFinishedGrant = port::releaseFinishedGrant,
        readReviews = { readReviews() },
        onUpdate = { check, result, ownsBusy ->
            val reviewed = result?.let { state.withReviews(it.reviews) } ?: state
            state = reviewed.copy(recoveryCheck = check,
                busy = if (ownsBusy) check.status == ExportRecoveryStatus.CHECKING else reviewed.busy,
                canCancel = if (ownsBusy) false else reviewed.canCancel,
                directoryNotice = if (result?.interrupted == true) DirectoryExportNotice.INTERRUPTED else reviewed.directoryNotice)
        },
    )
    init {
        // Previous-process recipients held virtual proxy descriptors; reclaim private copies now.
        worker.execute {
            try { LibraryShareOwner.get(application) } catch (_: Exception) { /* Sharing stays unavailable; ordinary exports may proceed. */ }
        }
        recoveryChecks.start()
    }
    internal fun observeDestinationState(observer: () -> Unit) {
        check(destinationStateObserver == null)
        destinationStateObserver = observer
        observer() // Also covers startup invalidation before this observer was attached.
    }
    /** Stable ordinary-creation route. Only the durable destination owner calls this off-main.
     * Existing non-PREPARED records are observed, never replaced or blindly copied again. */
    internal fun copyForCreation(request: ExportRequest): ExportRecord {
        check(Looper.myLooper() != Looper.getMainLooper())
        require(request.destination.kind == ExportKind.MEDIA_STORE ||
            (request.destination.kind == ExportKind.SAF && storage.destinations.folderGrantForOperation(request.operationId) != null))
        val found = journal.get(request.operationId)
        if (found != null) {
            require(found.request == request)
            if (found.phase != ExportPhase.PREPARED) return found
        }
        val result = coordinator.run(request)
        port.releaseFinishedGrant(result)
        refreshReviews()
        return result
    }
    /** Cancels the same admitted extra copy, including before the router has created its row. */
    internal fun cancelForCreation(request: ExportRequest): ExportCancellation {
        check(Looper.myLooper() != Looper.getMainLooper())
        require(request.destination.kind == ExportKind.MEDIA_STORE ||
            (request.destination.kind == ExportKind.SAF && storage.destinations.folderGrantForOperation(request.operationId) != null))
        val record = journal.create(request)
        require(record.request == request)
        val result = coordinator.cancel(request.operationId)
        if (result == ExportCancellation.ACCEPTED) {
            try { worker.execute {
                try {
                    val recovered = coordinator.recover(request.operationId)
                    port.releaseFinishedGrant(recovered); refreshReviews()
                } catch (_: Exception) { main.post { if (!closed) state = state.copy(notice = text.get(RuntimeMessageCopy.EXPORT_CANCEL_CLEANUP)) } }
            } } catch (_: java.util.concurrent.RejectedExecutionException) {
                main.post { if (!closed) state = state.copy(notice = text.get(RuntimeMessageCopy.EXPORT_CANCEL_QUEUE_BUSY)) }
            }
        }
        return result
    }
    fun exportToMediaStore(ref: MediaReadRef) {
        requireMain(); if (!admit()) return
        val request = request(ref, ExportKind.MEDIA_STORE); operationId = request.operationId
        val cancelled = this.cancelled
        submit {
            journal.create(request)
            if (cancelled.get()) coordinator.cancel(request.operationId)
            val result = coordinator.run(request)
            finish(result)
        }
    }
    fun createDocument(ref: MediaReadRef, onLaunch: (Intent) -> Unit) {
        requireMain(); if (!admit()) return
        val request = request(ref, ExportKind.SAF); operationId = request.operationId
        val cancelled = this.cancelled
        pendingSaf = request
        submit {
            journal.create(request); journal.reserve(request)
            if (cancelled.get()) { cancelPicker(request); return@submit }
            val item = try { storage.library.item(ref.itemId) } catch (_: Exception) { null }
            val suggestedName = com.easysavevideo.app.save.SaveTitleSanitizer.sanitizeExportFileName(item?.displayName, "EasySaveVideo.mp4")
            // The system picker can create a document before returning its URI. Persist that
            // possible side effect before launch, so process-death recovery never infers absence.
            journal.get(request.operationId)?.let { journal.put(it.copy(phase = ExportPhase.CREATE_INTENT)) }
            main.post {
                if (closed || pendingSaf != request || cancelled.get()) {
                    cancelPrepared(request); return@post
                }
                pendingPickerResult = true
                state = state.copy(notice = text.get(RuntimeMessageCopy.EXPORT_CHOOSE_DOCUMENT))
                try {
                    onLaunch(Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE); type = "video/mp4"
                        putExtra(Intent.EXTRA_TITLE, suggestedName)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
                    })
                } catch (_: Exception) { pendingPickerResult = false; pendingSaf = null; cancelPrepared(request) }
            }
        }
    }
    fun onCreateDocumentResult(resultCode: Int, data: Intent?) {
        requireMain()
        val request = pendingSaf
        if (request == null || !pendingPickerResult) {
            // A provider may already have created a document before a lost/recreated callback.
            state = state.copy(notice = text.get(RuntimeMessageCopy.EXPORT_PICKER_UNMATCHED))
            return
        }
        pendingSaf = null; pendingPickerResult = false
        val uri = data?.data
        val cancelled = this.cancelled
        submit {
            if (resultCode != Activity.RESULT_OK || uri == null) {
                cancelPicker(request); return@submit
            }
            try {
                port.acceptSafResult(request, uri, data?.flags ?: 0)
            } catch (_: Exception) {
                journal.get(request.operationId)?.let { journal.put(it.copy(phase = ExportPhase.RECONCILIATION_REQUIRED, error = ExportError.RECOVERY_REQUIRED)) }
                refreshReviews()
                main.post { if (!closed) state = state.copy(busy = false, canCancel = false,
                    notice = text.get(RuntimeMessageCopy.EXPORT_NO_GRANT)) }
                return@submit
            }
            if (cancelled.get()) coordinator.cancel(request.operationId)
            finish(coordinator.run(request))
        }
    }
    fun share(ref: MediaReadRef, onChooser: (Intent) -> Unit) {
        requireMain(); if (!admit()) return
        val shareId = UUID.randomUUID().toString()
        operationId = shareId; sharing = true
        val cancelled = this.cancelled
        submit {
            val owner = LibraryShareOwner.get(application)
            val item = try { storage.library.item(ref.itemId) } catch (_: Exception) { null }
            val shareFileName = com.easysavevideo.app.save.SaveTitleSanitizer.sanitizeExportFileName(item?.displayName, "Shared video.mp4")
            val intent = owner.prepare(storage, ref, shareId, cancelled::get, text.get(RuntimeMessageCopy.SHARE_CHOOSER_TITLE), shareFileName)
            main.post {
                if (closed || cancelled.get()) {
                    submitControl { owner.revokeOperation(shareId) }
                    if (!closed) state = state.copy(busy = false, canCancel = false, notice = text.get(RuntimeMessageCopy.EXPORT_SHARE_CANCELLED))
                    return@post
                }
                try {
                    onChooser(intent)
                    state = state.copy(busy = false, canCancel = false,
                        notice = text.get(RuntimeMessageCopy.EXPORT_SHARE_OPENED, SharePolicy.MAX_OPENS))
                } catch (_: Exception) {
                    submitControl { owner.revokeOperation(shareId) }
                    state = state.copy(busy = false, canCancel = false, notice = text.get(RuntimeMessageCopy.EXPORT_SHARE_OPEN_FAILED))
                }
            }
        }
    }
    fun exportBatchToMediaStore(items: List<MediaItem>) {
        requireMain()
        val refs=batchReferences(items) ?: return
        val batch=BatchGalleryCopy(refs)
        if(!admit())return
        batchActive=true
        state=state.copy(batchNames=items.map { it.displayName })
        val cancellation=cancelled
        submit {
            val rows=batch.run(storage.library::item,cancellation::get) { request ->
                operationId=request.operationId
                journal.create(request)
                if(cancellation.get())coordinator.cancel(request.operationId)
                coordinator.run(request).also(port::releaseFinishedGrant)
            }
            try { refreshReviews() } catch (_: Exception) { }
            main.post { if(!closed)state=state.copy(busy=false,canCancel=false,batchResults=rows,
                notice=text.get(RuntimeMessageCopy.EXPORT_BATCH_RESULTS)) }
        }
    }

    fun shareBatch(items: List<MediaItem>, isCurrent: () -> Boolean, onChooser: (Intent) -> Unit) {
        requireMain()
        if(batchReferences(items)==null)return
        val batch=try { ShareBatch(items) } catch(_:IllegalArgumentException) {
            state=state.copy(notice=text.get(RuntimeMessageCopy.EXPORT_BATCH_SHARE_LIMIT))
            return
        }
        if(!admit())return
        sharing=true;batchActive=true;activeShareBatch=batch;operationId=batch.operationId
        state=state.copy(batchNames=items.map { it.displayName })
        submit {
            val owner=LibraryShareOwner.get(application)
            val namesByItemId = items.associate {
                it.itemId to com.easysavevideo.app.save.SaveTitleSanitizer.sanitizeExportFileName(it.displayName, "Shared video.mp4")
            }
            var prepared=batch.prepare(object:ShareBatchPort<android.net.Uri> {
                override fun current(id:String)=storage.library.item(id)
                override fun prepare(ref:MediaReadRef,operationId:String,cancelled:()->Boolean)=owner.prepareUri(
                    storage,
                    ref,
                    operationId,
                    cancelled,
                    namesByItemId[ref.itemId] ?: "Shared video.mp4",
                )
                override fun revoke(operationId:String)=owner.revokeOperation(operationId)
            })
            var expiresAt=0L
            val intent=try {
                if(prepared.payloads.size==batch.snapshot.size)owner.chooser(prepared.payloads, text.get(RuntimeMessageCopy.SHARE_CHOOSER_TITLE)).also {
                    expiresAt=owner.expiryOf(prepared.payloads)
                } else null
            } catch(_:Exception) {
                batch.cancel()
                val clean=owner.revokeOperation(batch.operationId)
                prepared=PreparedShareBatch(emptyList(),prepared.rows.map {
                    if(it.status==BatchTransferStatus.PREPARED)it.copy(status=BatchTransferStatus.AUTHORITY_REVOKED) else it
                },!clean)
                null
            }
            val ready=prepared
            main.post {
                // UI checks are memory/clock only. All owner locking, filesystem and Intent
                // preparation stays on the bounded worker/control lanes.
                val launch=batch.launch(ready,{!closed && !cancelled.get() && android.os.SystemClock.elapsedRealtime()<expiresAt && isCurrent()}) {
                    onChooser(requireNotNull(intent))
                }
                when(launch) {
                    ShareLaunchResult.LAUNCHED -> if(!closed)state=state.copy(busy=false,canCancel=false,
                        batchResults=ready.rows.map { it.copy(status=BatchTransferStatus.CHOOSER_OPENED) },
                        notice=text.get(RuntimeMessageCopy.EXPORT_BATCH_SHARE_OPENED))
                    ShareLaunchResult.REJECTED -> submitControl {
                        val clean=owner.revokeOperation(batch.operationId)
                        main.post { if(!closed && operationId==batch.operationId)state=state.copy(busy=false,canCancel=false,
                            batchCleanupPending=!clean,
                            batchResults=ready.rows.map { if(it.status==BatchTransferStatus.PREPARED)it.copy(status=BatchTransferStatus.AUTHORITY_REVOKED) else it },
                            notice=text.get(RuntimeMessageCopy.EXPORT_BATCH_SHARE_UNCONFIRMED)) }
                    }
                    ShareLaunchResult.ALREADY_LAUNCHED -> Unit
                }
            }
        }
    }

    /** Batch preparation/copy stops on background; an already opened chooser retains its TTL. */
    fun cancelBatchForBackground() {
        requireMain()
        // The intentional tree picker pauses this Activity. No copy occurs until an explicit
        // foreground confirmation after its result. All other batch backgrounding cancels.
        if(directorySelection?.lifecycle?.expectedPickerPause()==true)return
        if(batchActive && state.busy)cancel()
    }
    fun cancelBatchForLeavingLibrary() {requireMain();if(batchActive && state.busy)cancel()}
    internal fun attachBatchFolderPicker(host:AndroidFolderPickerHost) {
        requireMain()
        if(directoryHost!==host && directorySelection!=null)cancel()
        directoryHost=host
    }
    internal fun detachBatchFolderPicker(host:AndroidFolderPickerHost) {
        requireMain();if(directoryHost!==host)return
        if(directorySelection!=null)cancel()
        directoryHost=null
    }
    fun chooseBatchFolder(selection:LibraryBatchSelection,library:AndroidLibraryRuntime,isCurrent:()->Boolean) {
        val items=selection.items
        requireMain();if(batchReferences(items)==null || !isCurrent())return
        val host=directoryHost ?: run{state=state.copy(directoryNotice=DirectoryExportNotice.UNAVAILABLE);return}
        if(!admit())return
        val ticket=directoryGate.begin(host) ?: run{state=state.copy(busy=false,canCancel=false,directoryNotice=DirectoryExportNotice.UNAVAILABLE);return}
        val selected=DirectorySelection(ticket,items.toList(),isCurrent)
        directorySelection=selected;batchActive=true
        selected.pageReturn=library.beginPickerReturn(selection,selected.lifecycle,
            related={directoryHost===host && directorySelection===selected && !closed && !cancelled.get() && directoryGate.active(ticket)},
            onStale={if(directorySelection===selected) {cancel();state=state.copy(directoryNotice=DirectoryExportNotice.STALE)}})
        if(selected.pageReturn==null) {cancel();state=state.copy(directoryNotice=DirectoryExportNotice.STALE);return}
        state=state.copy(batchNames=items.map{it.displayName},directoryNotice=DirectoryExportNotice.PICKING)
        try {host.launch(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or Intent.FLAG_GRANT_PREFIX_URI_PERMISSION)
        }, current = { directoryHost === host && directorySelection === selected && !closed && !cancelled.get() && selected.current() },
            related = { directoryHost === host && directorySelection === selected && !closed && !cancelled.get() &&
                directoryGate.active(ticket) && selected.lifecycle.active() }, failed = {
            if(directorySelection===selected) { cancel();state=state.copy(directoryNotice=DirectoryExportNotice.UNAVAILABLE) }
        }) { result,data ->
            if(directorySelection!==selected || !directoryGate.receive(ticket) || closed || cancelled.get() || !selected.lifecycle.receive())return@launch
            if(result!=Activity.RESULT_OK || data?.data==null) {cancel();return@launch}
            selected.uri=data.data;selected.flags=data.flags
            state=state.copy(directoryConfirmation=selected.confirmation,directoryNotice=DirectoryExportNotice.CONFIRM)
        }}catch(_:Exception){cancel();state=state.copy(directoryNotice=DirectoryExportNotice.UNAVAILABLE)}
    }
    fun canConfirmBatchFolder(expected:DirectoryBatchConfirmation):Boolean {
        requireMain();val selection=directorySelection ?: return false
        return selection.confirmation===expected && selection.lifecycle.canConfirm(true) &&
            !closed && selection.uri!=null && !cancelled.get() && selection.current() && selection.pageReturn?.isCurrent()==true
    }
    fun confirmBatchFolderCopy(expected:DirectoryBatchConfirmation) {
        requireMain();val selection=directorySelection ?: return
        when(consumeDirectoryBatchConfirmation(expected,selection.confirmation,selection.lifecycle) {
            !closed && selection.uri!=null && !cancelled.get() && selection.current() && selection.pageReturn?.isCurrent()==true
        }) {
            DirectoryConfirmationDecision.IGNORED -> return
            DirectoryConfirmationDecision.STALE -> {cancel();state=state.copy(directoryNotice=DirectoryExportNotice.STALE);return}
            DirectoryConfirmationDecision.CONFIRMED -> Unit
        }
        selection.pageReturn?.close()
        val uri=requireNotNull(selection.uri);val cancellation=cancelled
        state=state.copy(directoryConfirmation=null,directoryNotice=DirectoryExportNotice.COPYING)
        submit {
            val registry=AndroidFolderGrantRegistry(application,storage){destinationStateObserver?.invoke()}
            var plan:DirectoryBatchPlan?=null
            try {
                val folder=registry.accept(uri,selection.flags){!closed && !cancellation.get() && selection.lifecycle.active() && directoryGate.active(selection.ticket)}
                if(cancellation.get())throw ExportFailure(ExportError.CANCELLED)
                val admitted=DirectoryBatchPlan.create(folder,selection.items.map{it.readRef()})
                plan=admitted;directoryBatchId=admitted.batchId
                val rows=DirectoryBatchCopy(admitted).run(storage.directoryExportBatches,storage.library::item,
                    targetAvailable={try{registry.requireTree(folder);true}catch(_:Exception){false}},cancelled=cancellation::get) { request ->
                    operationId=request.operationId
                    journal.create(request)
                    if(cancellation.get())coordinator.cancel(request.operationId)
                    coordinator.run(request).also(port::releaseFinishedGrant)
                }
                try{refreshReviews()}catch(_:Exception){}
                main.post {if(!closed && directorySelection===selection) {
                    directoryGate.cancel(selection.ticket);directorySelection=null;directoryBatchId=null
                    state=state.copy(busy=false,canCancel=false,batchResults=rows,directoryNotice=if(cancellation.get())DirectoryExportNotice.STOPPED else DirectoryExportNotice.COMPLETED)
                }}
            }catch(_:Exception) {
                plan?.let{try{storage.directoryExportBatches.stop(it.batchId)}catch(_:Exception){}}
                val rows=selection.items.map { item ->
                    val request=plan?.requests?.singleOrNull{it.source==item.readRef()}
                    val known=request?.let{try{storage.directoryExportBatches.outcome(it.operationId)}catch(_:Exception){null}}
                    val started=request?.let{try{storage.directoryExportBatches.started(it.operationId)}catch(_:Exception){null}}
                    val outcome=known ?: when {
                        plan==null || started==false -> if(cancellation.get())BatchTransferStatus.CANCELLED_BEFORE_START else BatchTransferStatus.NOT_STARTED
                        else -> BatchTransferStatus.FAILED_UNCONFIRMED
                    }
                    BatchTransferItem(item.readRef(),outcome)
                }
                main.post {if(!closed && directorySelection===selection) {
                    directoryGate.cancel(selection.ticket);directorySelection=null;directoryBatchId=null
                    state=state.copy(busy=false,canCancel=false,batchResults=rows,directoryNotice=DirectoryExportNotice.UNCERTAIN)
                }}
            }
        }
    }

    private fun batchReferences(items:List<MediaItem>):List<MediaReadRef>? {
        if(items.size !in 1..com.easysavevideo.library.LibraryLimits.MAX_PAGE_SIZE ||
            items.map { it.itemId }.distinct().size!=items.size || items.any { it.lifecycle!=MediaLifecycle.READY }) {
            state=state.copy(notice=text.get(RuntimeMessageCopy.EXPORT_BATCH_INVALID))
            return null
        }
        return items.map { it.readRef() }
    }
    fun cancel() {
        requireMain(); if (closed || !state.busy) return
        cancelled.set(true)
        activeShareBatch?.cancel()
        val selection=directorySelection
        if(selection!=null) {
            selection.pageReturn?.close()
            selection.lifecycle.cancel()
            directoryGate.cancel(selection.ticket)
            if(!selection.lifecycle.confirmedOnce) {
                directorySelection=null
                state=state.copy(busy=false,canCancel=false,directoryConfirmation=null,directoryNotice=DirectoryExportNotice.STOPPED)
                return
            }
        }
        state = state.copy(canCancel = false, notice = if (pendingPickerResult) text.get(RuntimeMessageCopy.EXPORT_CANCEL_CLOSE_PICKER) else text.get(RuntimeMessageCopy.EXPORT_CANCEL_WAITING))
        val id = operationId
        val share = sharing
        val directory=directoryBatchId
        submitControl {
            if(directory!=null)storage.directoryExportBatches.stop(directory)
            if (id != null) {
                if (share) LibraryShareOwner.get(application).revokeOperation(id) else coordinator.cancel(id)
            }
        }
    }
    fun retry() {
        requireMain(); if (!admit()) return
        state = state.copy(canCancel = false)
        recoveryChecks.start()
    }
    fun unverifiedPage(page: Long) {
        requireMain(); if (closed || state.busy || page < 0) return
        if (!admit()) return
        state = state.copy(canCancel = false)
        submit {
            refreshReviews(page)
            main.post { if (!closed) state = state.copy(busy = false, canCancel = false) }
        }
    }
    /** Exact-operation cleanup consent; changing pages/new exports never substitutes another row. */
    fun cleanupUnverified(expectedOperationId: String) {
        requireMain()
        val selected = state.unverified.singleOrNull { it.operationId == expectedOperationId }
        if (selected == null || !selected.canAttemptCleanup) {
            state = state.copy(notice = text.get(RuntimeMessageCopy.EXPORT_CLEANUP_MANUAL))
            return
        }
        if (!admit()) return
        operationId = expectedOperationId
        submit {
            val record = journal.get(expectedOperationId) ?: throw ExportFailure(ExportError.INVALID_STATE)
            require(record.request.source == selected.source && record.verification == ExportVerification.READBACK_UNSUPPORTED)
            val result = if (record.phase == ExportPhase.COPIED_UNVERIFIED || record.phase == ExportPhase.CLEANUP_PENDING)
                coordinator.cleanupUnverified(expectedOperationId)
            else { coordinator.cancel(expectedOperationId); coordinator.recover(expectedOperationId) }
            finish(result)
        }
    }
    fun revokeShares() {
        requireMain(); if (closed) return
        if(batchActive && sharing && state.busy) { cancelled.set(true);activeShareBatch?.cancel() }
        submitControl {
            val removed = LibraryShareOwner.get(application).revokeAll()
            main.post { if (!closed) state = state.copy(notice = if (removed) text.get(RuntimeMessageCopy.EXPORT_REVOKED) else text.get(RuntimeMessageCopy.EXPORT_REVOKE_PENDING)) }
        }
    }
    fun clearNotice() {
        requireMain()
        state = if (!state.busy && directorySelection == null) {
            state.copy(
                notice = null,
                initializationDiagnostic = null,
                directoryNotice = null,
                batchResults = emptyList(),
                batchNames = emptyList(),
            )
        } else {
            state.copy(notice = null, initializationDiagnostic = null)
        }
    }
    override fun close() {
        requireMain(); if (closed) return
        if (state.busy && !recoveryChecks.checking()) cancel()
        closed = true
        recoveryChecks.close()
        submitControl { LibraryShareOwner.get(application).revokeAll() }
        worker.shutdown(); controls.shutdown()
    }
    private fun admit(): Boolean {
        if (closed || state.busy || directorySelection!=null || recoveryChecks.checking()) return false
        cancelled = AtomicBoolean(false)
        sharing = false
        activeShareBatch=null;batchActive=false
        operationId=null // A new directory picker has no current file operation to cancel yet.
        directoryBatchId=null
        state = state.copy(busy = true, canCancel = true, notice = null,initializationDiagnostic=null,batchResults=emptyList(),batchNames=emptyList(),batchCleanupPending=false,directoryNotice=null,directoryConfirmation=null)
        return true
    }
    private fun request(ref: MediaReadRef, kind: ExportKind) = ExportRequest(UUID.randomUUID().toString(), ref, ExportDestination(kind, UUID.randomUUID().toString()))
    private fun cancelPrepared(request: ExportRequest) {
        pendingSaf = null
        submit { cancelPicker(request) }
    }
    private fun cancelPicker(request: ExportRequest) {
        coordinator.cancel(request.operationId)
        val record = journal.get(request.operationId) ?: return
        // No returned URI means no authority to clean an external document. Do not invent it.
        val result = record.copy(phase = ExportPhase.CANCELLED, error = ExportError.CANCELLED)
        journal.put(result); finish(result)
    }
    private fun finish(result: ExportRecord) {
        port.releaseFinishedGrant(result)
        refreshReviews()
        main.post { if (!closed) state = state.copy(busy = false, canCancel = false, notice = text.get(exportNoticeCopy(result))) }
    }
    private data class ReviewSnapshot(val views: List<UnverifiedExportView>, val total: Long,
        val unfinished: Long, val page: Long)

    private fun refreshReviews(page: Long = 0) {
        val reviews = readReviews(page)
        main.post { if (!closed) state = state.withReviews(reviews) }
    }
    /** Called only on bounded worker lanes; never opens the source or reconstructs a SAF grant. */
    private fun readReviews(page: Long = 0): ReviewSnapshot {
        val reviewed = journal.listUnverified(page)
        val counts = journal.counts()
        val views = reviewed.records.map { entry ->
            val record = entry.record
            val source = record.request.source
            val item = try { storage.library.item(source.itemId) } catch (_: Exception) { null }
            val label = if (item != null && item.lifecycle == com.easysavevideo.library.MediaLifecycle.READY)
                item.displayName else text.get(RuntimeMessageCopy.EXPORT_ITEM_LABEL, source.itemId.take(8))
            val supported = record.verification == ExportVerification.READBACK_UNSUPPORTED && port.hasLiveSafGrant(record.operationId)
            val destination = port.destinationLabel(record.operationId, text.get(RuntimeMessageCopy.EXPORT_PROVIDER_FALLBACK))
            UnverifiedExportView(record.operationId, source, text.get(RuntimeMessageCopy.EXPORT_RECORD_LABEL, label, destination, entry.order), supported,
                if (!port.hasLiveSafGrant(record.operationId)) text.get(RuntimeMessageCopy.EXPORT_GRANT_LOST)
                else if (record.verification == ExportVerification.READBACK_UNSUPPORTED) text.get(RuntimeMessageCopy.EXPORT_UNVERIFIED_COPY)
                else text.get(RuntimeMessageCopy.EXPORT_PENDING_CHECK))
        }
        return ReviewSnapshot(views, reviewed.total, counts.unfinished, reviewed.page)
    }
    private fun ExportViewState.withReviews(reviews: ReviewSnapshot) = copy(
        unverified = reviews.views, unverifiedCount = reviews.total, recoverable = reviews.unfinished,
        unverifiedPage = reviews.page,
        unverifiedPages = reviews.total / AndroidExportJournal.REVIEW_PAGE_SIZE + if (reviews.total % AndroidExportJournal.REVIEW_PAGE_SIZE == 0L) 0 else 1,
        canCleanupUnverified = reviews.views.any { it.canAttemptCleanup },
        unverifiedOperationId = reviews.views.firstOrNull { it.canAttemptCleanup }?.operationId,
    )
    private fun submit(block: () -> Unit) {
        try { worker.execute {
            try { block() } catch (failure: Exception) {
                val counts = try { journal.counts() } catch (_: Exception) { null }
                val reviewsAvailable = try { refreshReviews(); true } catch (_: Exception) { false }
                val notice = if (failure is ShareFailure) shareFailureText(failure.code, text)
                else if (failure is ExportFailure && failure.code == ExportError.CAPACITY) {
                    text.get(RuntimeMessageCopy.EXPORT_CAPACITY, ExportLimits.MAX_ACTIVE)
                } else text.get(RuntimeMessageCopy.EXPORT_UNCONFIRMED)
                main.post { if (!closed) {
                    directorySelection?.let{directoryGate.cancel(it.ticket)};directorySelection=null;directoryBatchId=null
                    pendingSaf = null; pendingPickerResult = false
                    state = state.copy(busy = false, canCancel = false,directoryConfirmation=null, initializationDiagnostic = (failure as? ShareFailure)?.diagnostic, recoverable = counts?.unfinished ?: state.recoverable, notice = notice)
                    if (exportRecoveryReviewUnavailable(counts != null, reviewsAvailable)) recoveryChecks.requireRecovery()
                } }
            }
        } } catch (_: java.util.concurrent.RejectedExecutionException) {
            directorySelection?.let{directoryGate.cancel(it.ticket)};directorySelection=null;directoryBatchId=null
            state = state.copy(busy = false, canCancel = false,directoryConfirmation=null, notice = text.get(RuntimeMessageCopy.EXPORT_QUEUE_FULL))
        }
    }
    private fun submitControl(block: () -> Unit) {
        try { controls.execute { try { block() } catch (_: Exception) { main.post { if (!closed) state = state.copy(notice = text.get(RuntimeMessageCopy.EXPORT_CONTROL_UNCONFIRMED)) } } } }
        catch (_: java.util.concurrent.RejectedExecutionException) { if (!closed) state = state.copy(notice = text.get(RuntimeMessageCopy.EXPORT_CONTROL_BUSY)) }
    }
    private fun requireMain() { check(Looper.myLooper() == Looper.getMainLooper()) }
    private fun lane(name: String, capacity: Int) = ThreadPoolExecutor(1, 1, 30, TimeUnit.SECONDS, ArrayBlockingQueue<Runnable>(capacity),
        { task -> Thread(task, name).apply { isDaemon = true } }, ThreadPoolExecutor.AbortPolicy())
}

internal fun exportNoticeCopy(record: ExportRecord): RuntimeMessageCopy = when (record.phase) {
    ExportPhase.SUCCEEDED -> if (record.request.destination.kind == ExportKind.MEDIA_STORE) RuntimeMessageCopy.EXPORT_DONE_GALLERY else RuntimeMessageCopy.EXPORT_DONE_DOCUMENT
    ExportPhase.COPIED_UNVERIFIED -> RuntimeMessageCopy.EXPORT_COPIED_UNVERIFIED
    ExportPhase.CANCELLED -> if (record.request.destination.kind == ExportKind.SAF && record.output == null)
        RuntimeMessageCopy.EXPORT_PICKER_CANCELLED else RuntimeMessageCopy.EXPORT_CANCELLED
    ExportPhase.FAILED -> RuntimeMessageCopy.EXPORT_FAILED
    ExportPhase.CLEANUP_PENDING -> RuntimeMessageCopy.EXPORT_CLEANUP_PENDING
    else -> RuntimeMessageCopy.EXPORT_NEEDS_RECOVERY
}

/** Only SHARE_COPY_CAPACITY takes an argument ([SharePolicy.MAX_COPIES]); see [shareFailureText]. */
internal fun shareFailureCopy(error: ShareError): RuntimeMessageCopy = when (error) {
    ShareError.INITIALIZATION_FAILED -> RuntimeMessageCopy.SHARE_INIT_FAILED
    ShareError.SOURCE_TOO_LARGE -> RuntimeMessageCopy.SHARE_TOO_LARGE
    ShareError.COPY_CAPACITY -> RuntimeMessageCopy.SHARE_COPY_CAPACITY
    ShareError.PROCESS_CAPACITY -> RuntimeMessageCopy.SHARE_PROCESS_CAPACITY
    ShareError.CLEANUP_PENDING -> RuntimeMessageCopy.SHARE_CLEANUP_PENDING
    ShareError.RELEASE_UNCONFIRMED -> RuntimeMessageCopy.SHARE_RELEASE_UNCONFIRMED
    ShareError.CANCELLED -> RuntimeMessageCopy.SHARE_CANCELLED
    ShareError.IO -> RuntimeMessageCopy.SHARE_IO
}

internal fun shareFailureText(error: ShareError, text: RuntimeMessageText): String =
    if (error == ShareError.COPY_CAPACITY) text.get(RuntimeMessageCopy.SHARE_COPY_CAPACITY, SharePolicy.MAX_COPIES) else text.get(shareFailureCopy(error))
