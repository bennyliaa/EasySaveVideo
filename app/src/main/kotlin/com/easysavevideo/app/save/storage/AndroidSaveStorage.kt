package com.easysavevideo.app.save.storage

import com.easysavevideo.app.diagnostics.InitializationProbe
import com.easysavevideo.discovery.DownloadedPageUrlNormalizer

import android.content.ContentValues
import android.content.Context
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import android.database.sqlite.SQLiteFullException
import android.database.sqlite.SQLiteOpenHelper
import android.system.Os
import android.system.OsConstants
import com.easysavevideo.app.editor.storage.EditSchema
import com.easysavevideo.app.editor.engine.EditorOwnedInput
import com.easysavevideo.app.recording.segments.AndroidRecordedSegmentStorage
import com.easysavevideo.app.recording.segments.RecordedSegmentSchema
import com.easysavevideo.library.EditInputRef
import com.easysavevideo.library.RecordedSegmentReadRef
import com.easysavevideo.app.editor.storage.AndroidEditStorage
import com.easysavevideo.app.library.destination.AndroidFolderGrantJournal
import com.easysavevideo.app.library.destination.FolderDestinationSchema
import com.easysavevideo.app.library.destination.AndroidOrdinaryDestinationJournal
import com.easysavevideo.app.library.destination.OrdinaryDestinationSchema
import com.easysavevideo.app.library.export.AndroidExportJournal
import com.easysavevideo.app.library.export.ExportSchema
import com.easysavevideo.app.library.export.DirectoryBatchSchema
import com.easysavevideo.app.library.export.AndroidDirectoryBatchJournal
import com.easysavevideo.app.library.storage.AndroidLibraryRepository
import com.easysavevideo.app.library.storage.LibrarySchema
import com.easysavevideo.app.library.storage.OrdinaryMediaFiles
import com.easysavevideo.app.library.storage.StorageOwnerRelease
import com.easysavevideo.library.LibraryFailure
import com.easysavevideo.library.LibraryRepository
import com.easysavevideo.library.MediaReadRef
import com.easysavevideo.core.model.TaskMethod
import com.easysavevideo.core.model.OperationContext
import com.easysavevideo.core.model.TaskState
import com.easysavevideo.save.*
import com.easysavevideo.app.save.normalization.MovRemuxEvidence
import com.easysavevideo.app.save.normalization.MovRemuxEngine
import com.easysavevideo.app.save.AndroidDirectExecutionBridge
import com.easysavevideo.app.save.DirectNormalizedOutputOwner
import com.easysavevideo.app.save.SaveTitleSanitizer
import com.easysavevideo.core.model.EpochClock
import com.easysavevideo.app.storage.OwnedFileInputStream
import com.easysavevideo.app.storage.OwnedFileOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption

/**
 * Private Android storage. Nothing here uses public MediaStore, M2 databases, external names or backups.
 * One instance is owned by the app composition root and closed only after active Save work has stopped.
 */
class AndroidSaveStorage @JvmOverloads constructor(context: Context, initializationStage: (SaveStorageInitializationStage) -> Unit = {}) : ControlledDirectJournal, PrivateMediaStore, AutoCloseable {
    private val initialization = SaveStorageInitializationProbe(initializationStage)
    private val applicationContext = context.applicationContext
    private val directTransformer by lazy { com.easysavevideo.app.media.transform.TransformerEngine(applicationContext) }
    // Canonical base: in the app process /data/user/0 resolves to /data/data, and the editor and segment
    // directories compare canonical paths against this exact root, never the context's alias.
    private val directory = initialization.at(SaveStorageInitializationStage.STORAGE_DIRECTORY) { File(context.applicationContext.noBackupFilesDir.canonicalFile, "save_m3_v1") }
    @Volatile internal var partialFailedSalvager: ((source: File, workDir: File, alreadyRemuxed: Boolean) -> com.easysavevideo.app.save.PartialSalvagedVideo?)? = null
    private val helper: Database
    private val catalog: Catalog
    private val protocol: PrivateCommitProtocol
    private val libraryStorage: AndroidLibraryRepository
    /** The catalog shares this storage owner's database, lock and directory lifetime. */
    val library: LibraryRepository get() = libraryStorage
    internal val exportJournal: AndroidExportJournal by lazy { AndroidExportJournal({ helper.writableDatabase }, fileLock, { closed }, libraryStorage::requireOrdinaryAdmission) }
    internal val directoryExportBatches: AndroidDirectoryBatchJournal by lazy { AndroidDirectoryBatchJournal({ helper.writableDatabase }, fileLock, { closed }) }
    internal val folderGrants: AndroidFolderGrantJournal by lazy { AndroidFolderGrantJournal({ helper.writableDatabase }, fileLock, { closed }) }
    internal val destinations: AndroidOrdinaryDestinationJournal by lazy { AndroidOrdinaryDestinationJournal({ helper.writableDatabase }, fileLock, { closed }) }
    private var vaultSource: AndroidVaultLibrarySource? = null
    private var vaultSourceStore: com.easysavevideo.app.vault.VaultStorePort? = null
    internal fun vaultMediaSource(store: com.easysavevideo.app.vault.VaultStorePort,
        retirePresentation: (MediaReadRef, () -> Unit) -> Unit): com.easysavevideo.app.vault.VaultMediaSourcePort = synchronized(fileLock) {
        vaultSource?.also { require(vaultSourceStore === store) } ?: AndroidVaultLibrarySource(libraryStorage, store,
            open = { authority -> fileCall { LibraryMediaInput(openAuthority(authority), authority.sizeBytes, authority.sha256) } },
            retireUi = retirePresentation,
            retireShares = { ref -> com.easysavevideo.app.library.share.LibraryShareOwner.get(applicationContext).revokeSourceExact(ref) })
            .also { vaultSource = it; vaultSourceStore = store }
    }
    private var segmentStorage: AndroidRecordedSegmentStorage? = null
    internal val recordedSegments: AndroidRecordedSegmentStorage get() = synchronized(fileLock) {
        segmentStorage ?: AndroidRecordedSegmentStorage({ helper.writableDatabase }, fileLock, directory, { closed }, AndroidFileOps::syncDirectory)
            .also { segmentStorage = it }
    }
    private fun openEditSource(ref: EditInputRef): EditorOwnedInput = when (ref) {
        is MediaReadRef -> openLibraryMedia(ref).let { EditorOwnedInput(it.stream, it.sizeBytes, it.sha256, it::close) }
        is RecordedSegmentReadRef -> recordedSegments.openSource(ref)
    }
    private fun retainEditSource(ref: EditInputRef): AutoCloseable = when (ref) {
        is MediaReadRef -> retainNativeMediaReader(ref)
        is RecordedSegmentReadRef -> recordedSegments.retainSource(ref)
    }
    private var editorStorage: AndroidEditStorage? = null
    internal val edits: AndroidEditStorage get() = initializeEditStorage(InitializationProbe())
    internal fun initializeEditStorage(initialization:InitializationProbe):AndroidEditStorage = synchronized(fileLock) {
        editorStorage ?: AndroidEditStorage({ helper.writableDatabase }, fileLock, directory, { closed }, libraryStorage,
            ::openEditSource, ::retainEditSource, AndroidFileOps::syncDirectory, AndroidFileOps::promoteNoReplace,
            destinations::bindVerifiedPublication, initialization)
            .also { editorStorage = it }
    }
    private val openWriters = mutableSetOf<String>()
    private val nativeWriters = mutableSetOf<String>()
    private var openReaders = 0
    @Volatile private var normalizationFilesOwner: NormalizationAttemptOwner? = null
    @Volatile private var canonicalReadOwner: AdoptedCanonicalOutputOwner? = null
    private var canonicalReadBindings: AdoptedVerificationBindings? = null
    // Sole monitor for Save, Library and Editor. Never nest this under an instance monitor.
    private val fileLock = Any()
    private val normalizationReservations = NormalizationIoReservations(fileLock)
    private val ownerLease: PrivateDirectoryLease
    private val startupRawRecords: Map<String, SaveRecord>
    @Volatile private var controlledStorage: AndroidControlledDirectStorage? = null
    private var controlledGate: DirectLocalProcessingGate? = null
    private var controlledBridge: AndroidDirectExecutionBridge? = null
    private var normalizedCommitter: NormalizedCommitProtocol? = null
    @Volatile private var closed = false
    init {
        initialization.at(SaveStorageInitializationStage.STORAGE_DIRECTORY) {
        if (Files.isSymbolicLink(directory.toPath()) || (!directory.isDirectory && !directory.mkdirs()))
            throw SaveFailure(SaveError.STORAGE_FAILURE)
        }
        initialization.at(SaveStorageInitializationStage.STORAGE_OWNER_FENCE) { synchronized(failedOwnerLock) {
            if (failedStorageOwner != null) throw SaveFailure(SaveError.RESOURCE_RELEASE_UNCONFIRMED)
        }
        }
        ownerLease = initialization.at(SaveStorageInitializationStage.STORAGE_LEASE) { PrivateDirectoryLease(directory) }
        val firstProcessLifetime = synchronized(failedOwnerLock) { seenDirectoryLifetimes.add(directory.absolutePath) }
        var initializingHelper: Database? = null
        try {
            helper = initialization.at(SaveStorageInitializationStage.STORAGE_HELPER) { Database(context.applicationContext, File(directory, "save_m3_v1.db")).also { initializingHelper = it } }
            catalog = initialization.at(SaveStorageInitializationStage.STORAGE_PROTOCOL) { Catalog() }
            protocol = initialization.at(SaveStorageInitializationStage.STORAGE_PROTOCOL) { PrivateCommitProtocol(directory, catalog, AndroidFileOps) }
            libraryStorage = initialization.at(SaveStorageInitializationStage.STORAGE_LIBRARY) { AndroidLibraryRepository({ initialization.at(SaveStorageInitializationStage.STORAGE_DATABASE) { helper.writableDatabase } }, fileLock,
                OrdinaryMediaFiles(File(directory, "media"), AndroidFileOps::syncDirectory), { closed }) }
            // Bounded, durable-only recovery. Failed unlink remains a visible pending operation.
            initialization.at(SaveStorageInitializationStage.STORAGE_PENDING_DELETES) { libraryStorage.processPendingDeletes(100) }
            // Snapshot BEFORE Coordinator recovery/Resume can alter control revisions or phases.
            // Reopening a directory in the same process never constitutes a process restart.
            startupRawRecords = initialization.at(SaveStorageInitializationStage.STORAGE_SNAPSHOT) { if (firstProcessLifetime) synchronized(fileLock) {
                records("state NOT IN ('SUCCEEDED','FAILED','CANCELLED')", 1000)
                    .filter { it.transfer != null && it.artifact != null }
                    .associateBy { it.task.taskId }
            } else emptyMap() }
            initialization.complete()
        } catch (failure: Exception) {
            releaseStorageOwner(initializingHelper)
            throw failure
        }
    }
    private companion object {
        val failedOwnerLock = Any()
        val seenDirectoryLifetimes = mutableSetOf<String>()
        var failedStorageOwner: Pair<AutoCloseable?, AutoCloseable>? = null
    }
    override fun findByIdempotencyKey(key: String): SaveRecord? = dbCall {
        queryRecord("idempotency_key=?", arrayOf(key))
    }
    override fun read(taskId: String): SaveRecord? = dbCall { queryRecord("task_id=?", arrayOf(taskId)) }
    override fun insert(record: SaveRecord, maxEntries: Int): SaveRecord = dbCall {
        require(maxEntries in 1..1000)
        // New technical DTOs cannot establish owned conversion/normalization authority.
        if (!NormalizationDurableMutationPolicy.permitsInsert(record)) throw SaveFailure(SaveError.RECOVERY_REQUIRED)
        transaction { db ->
            queryRecord("idempotency_key=?", arrayOf(record.request.idempotencyKey))?.let { return@transaction it }
            // Terminal provenance and idempotency rows do not consume active-work capacity.
            val count = db.rawQuery("SELECT COUNT(*) FROM save_tasks WHERE state NOT IN ('SUCCEEDED','FAILED','CANCELLED')", null).use { it.moveToFirst(); it.getLong(0) }
            if (count >= maxEntries) throw SaveFailure(SaveError.JOURNAL_UNAVAILABLE)
            db.insertOrThrow("save_tasks", null, recordValues(record))
            db.insertWithOnConflict(
                "save_task_created_at",
                null,
                ContentValues().apply {
                    put("task_id", record.task.taskId)
                    put("created_at", System.currentTimeMillis())
                },
                SQLiteDatabase.CONFLICT_IGNORE,
            )
            record
        }
    }
    override fun compareAndSet(expectedRevision: Long, next: SaveRecord): Boolean = dbCall {
        transaction { db ->
            val prior = queryRecord("task_id=?", arrayOf(next.task.taskId)) ?: return@transaction false
            if (prior.task.revision != expectedRevision || prior.task.state.isTerminal ||
                next.task.revision != expectedRevision + 1 || next.commitId != prior.commitId ||
                next.request != prior.request) return@transaction false
            val normalizedPresence = inspectNormalizationPresence(prior.task.taskId, prior.artifact, prior.commitId)
            val liveNormalizationOwner = prior.artifact?.let { normalizationReservations.hasReservation(it.artifactId) } == true
            val durableWorkspace = if (normalizedPresence == DirectWorkspacePresence.PRESENT) prior.artifact?.let {
                (normalizationLedger.lookup(NormalizationOwner(prior.task.taskId, it.artifactId, prior.commitId)) as? NormalizationLookup.Present)?.row
            } else null
            if (!NormalizationDurableMutationPolicy.permitsGeneric(prior, next, normalizedPresence,
                    liveNormalizationOwner, durableWorkspace)) return@transaction false
            val readOwnedArtifact = listOfNotNull(prior.artifact?.artifactId, next.artifact?.artifactId)
                .firstOrNull { canonicalReadOwner?.hasReservation(it) == true }
            if (readOwnedArtifact != null && !AdoptedCanonicalMutationPolicy.permitsStopOnly(prior, next))
                return@transaction false
            if (next.task.state == TaskState.SUCCEEDED) {
                val receipt = next.receipt ?: return@transaction false
                val row = catalog.findOwned(next.commitId) ?: return@transaction false
                if (row.taskId != next.task.taskId || row.state != OwnedState.INDEXED || row.receipt() != receipt ||
                    row.artifact != next.artifact || row.evidence != next.verification || catalog.indexed(next.commitId) != receipt)
                    return@transaction false
                val updated = db.update("save_media", ContentValues().apply { put("visible", 1) },
                    "commit_id=? AND media_id=? AND visible=0", arrayOf(receipt.commitId, receipt.mediaId))
                if (updated != 1) return@transaction false
                LibrarySchema.requireVerifiedPublication(db, next)
                LibrarySchema.publish(db, next, System.currentTimeMillis(), imported = false)
                destinations.bindVerifiedPublication(db, next.task.taskId, MediaReadRef(receipt.mediaId, 1, 1))
            }
            val changed = db.update("save_tasks", recordValues(next), "task_id=? AND revision=?",
                arrayOf(next.task.taskId, expectedRevision.toString()))
            if (changed != 1) throw SaveFailure(SaveError.JOURNAL_UNAVAILABLE) // Roll back provisional publication too.
            // Revocation never closes or retires a native reader. If transaction completion later
            // becomes unknown, retaining a revoked reader is conservative; no evidence may publish.
            readOwnedArtifact?.let { canonicalReadOwner?.revoke(it) }
            true
        }
    }
    /** Bounded SQL-only lookup includes orphan rows when artifact is absent. */
    internal fun inspectNormalizationPresence(taskId: String, artifact: StagingArtifact?, commitId: String): DirectWorkspacePresence =
        try { dbCall {
            val rows = helper.readableDatabase.rawQuery(
                "SELECT task_id,artifact_id,commit_id FROM save_normalization_workspace WHERE task_id=? OR commit_id=? OR artifact_id=? LIMIT 2",
                arrayOf(taskId, commitId, artifact?.artifactId ?: "")).use { c -> buildList {
                    while (c.moveToNext()) add(Triple(c.getString(0), c.getString(1), c.getString(2)))
                } }
            if (rows.isEmpty()) DirectWorkspacePresence.ABSENT
            else if (rows.size != 1 || artifact == null || rows.single() != Triple(taskId, artifact.artifactId, commitId))
                DirectWorkspacePresence.UNREADABLE
            else when (normalizationLedger.lookup(NormalizationOwner(taskId, artifact.artifactId, commitId))) {
                is NormalizationLookup.Present -> DirectWorkspacePresence.PRESENT
                else -> DirectWorkspacePresence.UNREADABLE
            }
        } } catch (_: Exception) { DirectWorkspacePresence.UNREADABLE }

    override fun compareAndSetProof(expectedRevision: Long, next: SaveRecord, completion: DirectProofCompletion): Boolean = dbCall {
        transaction { db ->
            val owned = completion as? NormalizationProofCompletion ?: return@transaction false
            owned.requireOwnedBy(normalizationOwner())
            val prior = queryRecord("task_id=?", arrayOf(next.task.taskId)) ?: return@transaction false
            if (prior != owned.expectedRecord || prior.task.revision != expectedRevision ||
                next != prior.copy(task = prior.task.copy(revision = expectedRevision + 1),
                    directNormalization = owned.proof, checkpoint = null)) return@transaction false
            db.update("save_tasks", recordValues(next), "task_id=? AND revision=?",
                arrayOf(next.task.taskId, expectedRevision.toString())) == 1
        }
    }
    /** Only the original registered conversion completion may install proof and retire RAW checkpoint. */
    override fun compareAndSetConversionProof(expectedRevision: Long, next: SaveRecord,
        completion: DirectConversionProofCompletion): Boolean = dbCall {
        transaction { db ->
            val owned = completion as? NormalizationConversionProofCompletion ?: return@transaction false
            owned.requireOwnedBy(normalizationOwner())
            val prior = queryRecord("task_id=?", arrayOf(next.task.taskId)) ?: return@transaction false
            if (expectedRevision == Long.MAX_VALUE || prior != owned.expectedRecord || prior.task.revision != expectedRevision ||
                prior.phase != SavePhase.NORMALIZING || prior.task.state != TaskState.RUNNING ||
                prior.hasDirectOutputProof() || prior.verification != null || prior.receipt != null ||
                next != prior.copy(task = prior.task.copy(revision = expectedRevision + 1),
                    directConversion = owned.proof, checkpoint = null)) return@transaction false
            db.update("save_tasks", recordValues(next), "task_id=? AND revision=?",
                arrayOf(next.task.taskId, expectedRevision.toString())) == 1
        }
    }
    override fun listUnfinished(limit: Int): List<SaveRecord> = dbCall {
        records("state NOT IN ('SUCCEEDED','FAILED','CANCELLED')", limit)
    }
    override fun listRecent(limit: Int): List<SaveRecord> = dbCall {
        records("task_id NOT IN (SELECT task_id FROM save_task_hidden)", limit)
    }

    internal fun hideTasks(taskIds: Collection<String>, nowMillis: Long = System.currentTimeMillis()): Int = dbCall {
        val ids = taskIds.asSequence()
            .map { it.trim() }
            .filter { it.length in 1..128 }
            .distinct()
            .toList()
        if (ids.isEmpty()) return@dbCall 0
        transaction { db ->
            var hidden = 0
            for (taskId in ids) {
                val record = queryRecord("task_id=?", arrayOf(taskId)) ?: continue
                if (!record.task.state.isTerminal) continue
                val inserted = db.insertWithOnConflict(
                    "save_task_hidden",
                    null,
                    ContentValues().apply {
                        put("task_id", taskId)
                        put("hidden_at", nowMillis)
                    },
                    SQLiteDatabase.CONFLICT_IGNORE,
                )
                if (inserted != -1L) hidden++
            }
            hidden
        }
    }

    internal fun saveTaskTitle(taskId: String, displayTitle: String) {
        val clean = SaveTitleSanitizer.sanitizeDisplayTitle(displayTitle) ?: return
        val cleanTaskId = taskId.trim()
        if (cleanTaskId.length !in 1..128) return
        dbCall {
            transaction { db ->
                val record = queryRecord("task_id=?", arrayOf(cleanTaskId))
                if (record != null && record.request.isPrivateNetwork) return@transaction
                db.insertWithOnConflict(
                    "save_task_metadata",
                    null,
                    ContentValues().apply {
                        put("task_id", cleanTaskId)
                        put("display_title", clean)
                    },
                    SQLiteDatabase.CONFLICT_REPLACE,
                )
            }
        }
    }

    internal fun saveTaskSourcePage(taskId: String, pageUrl: String) {
        val cleanUrl = DownloadedPageUrlNormalizer.normalize(pageUrl) ?: return
        val cleanTaskId = taskId.trim()
        if (cleanTaskId.length !in 1..128) return
        dbCall {
            transaction { db ->
                val record = queryRecord("task_id=?", arrayOf(cleanTaskId))
                if (record != null && record.request.isPrivateNetwork) return@transaction
                db.insertWithOnConflict(
                    "save_task_source_page",
                    null,
                    ContentValues().apply {
                        put("task_id", cleanTaskId)
                        put("page_url", cleanUrl)
                    },
                    SQLiteDatabase.CONFLICT_REPLACE,
                )
            }
        }
    }

    internal fun loadDownloadedPageUrls(): Set<String> = dbCall {
        val urls = LinkedHashSet<String>()
        helper.readableDatabase.rawQuery(
            """SELECT DISTINCT sp.page_url FROM save_task_source_page sp
               JOIN save_tasks t ON t.task_id=sp.task_id
               WHERE sp.task_id NOT IN (SELECT task_id FROM save_task_hidden)""",
            emptyArray(),
        ).use { c ->
            while (c.moveToNext()) {
                DownloadedPageUrlNormalizer.normalize(c.getString(0))?.let { urls += it }
            }
        }
        urls
    }

    internal fun readTaskSourceUrls(records: List<SaveRecord>): Map<String, String> = dbCall {
        if (records.isEmpty()) return@dbCall emptyMap()
        val db = helper.readableDatabase
        val taskIds = records.map { it.task.taskId }.distinct()
        val storedUrls = HashMap<String, String>(taskIds.size)
        for (chunk in taskIds.chunked(200)) {
            val placeholders = chunk.joinToString(",") { "?" }
            db.rawQuery(
                "SELECT task_id,page_url FROM save_task_source_page WHERE task_id IN ($placeholders)",
                chunk.toTypedArray(),
            ).use { c ->
                while (c.moveToNext()) {
                    c.getString(1)?.takeIf { it.isNotBlank() }?.let { storedUrls[c.getString(0)] = it }
                }
            }
        }
        val result = HashMap<String, String>(records.size)
        for (record in records) {
            val id = record.task.taskId
            val resolved = storedUrls[id] ?: if (!record.request.isPrivateNetwork) {
                record.request.networkResource?.url?.value
            } else {
                null
            }
            if (!resolved.isNullOrBlank()) {
                result[id] = resolved
            }
        }
        result
    }

    internal fun readTaskTimestamps(records: List<SaveRecord>): Map<String, Long> = dbCall {
        if (records.isEmpty()) return@dbCall emptyMap()
        val db = helper.readableDatabase
        val taskIds = records.map { it.task.taskId }.distinct()
        val createdMap = HashMap<String, Long>(taskIds.size)
        for (chunk in taskIds.chunked(200)) {
            val placeholders = chunk.joinToString(",") { "?" }
            db.rawQuery(
                "SELECT task_id,created_at FROM save_task_created_at WHERE task_id IN ($placeholders)",
                chunk.toTypedArray(),
            ).use { c ->
                while (c.moveToNext()) {
                    val ts = c.getLong(1)
                    if (ts > 0L) createdMap[c.getString(0)] = ts
                }
            }
            db.rawQuery(
                "SELECT failed_task_id,created_at FROM library_item_incomplete WHERE failed_task_id IN ($placeholders)",
                chunk.toTypedArray(),
            ).use { c ->
                while (c.moveToNext()) {
                    val id = c.getString(0) ?: continue
                    val ts = c.getLong(1)
                    if (ts > 0L && id !in createdMap) createdMap[id] = ts
                }
            }
        }
        val commitIds = records.map { it.commitId }.distinct()
        val commitTimestamps = HashMap<String, Long>(commitIds.size)
        for (chunk in commitIds.chunked(200)) {
            val placeholders = chunk.joinToString(",") { "?" }
            db.rawQuery(
                "SELECT origin_commit_id,created_at FROM library_item WHERE origin_commit_id IS NOT NULL AND origin_commit_id IN ($placeholders)",
                chunk.toTypedArray(),
            ).use { c ->
                while (c.moveToNext()) {
                    val cid = c.getString(0) ?: continue
                    val ts = c.getLong(1)
                    if (ts > 0L) commitTimestamps[cid] = ts
                }
            }
        }
        val result = HashMap<String, Long>(records.size)
        for (record in records) {
            val id = record.task.taskId
            val ts = createdMap[id]
                ?: commitTimestamps[record.commitId]
                ?: (record.deadlineEpochMillis - 15L * 60_000L).takeIf { it > 1_000_000_000_000L }
            if (ts != null && ts > 0L) {
                result[id] = ts
            }
        }
        result
    }

    internal fun libraryItemIdsForTasks(taskIds: Collection<String>): List<String> = dbCall {
        val cleanIds = taskIds.asSequence()
            .map { it.trim() }
            .filter { it.length in 1..128 }
            .distinct()
            .toList()
        if (cleanIds.isEmpty()) return@dbCall emptyList()
        val db = helper.readableDatabase
        val itemIds = LinkedHashSet<String>()
        for (taskId in cleanIds) {
            db.rawQuery(
                """SELECT i.item_id FROM library_item i
                   JOIN save_tasks t ON t.commit_id=i.origin_commit_id
                   WHERE t.task_id=?""",
                arrayOf(taskId),
            ).use { c ->
                while (c.moveToNext()) {
                    c.getString(0)?.takeIf { it.isNotBlank() }?.let(itemIds::add)
                }
            }
            db.rawQuery(
                """SELECT m.media_id FROM save_media m
                   JOIN save_tasks t ON t.commit_id=m.commit_id
                   WHERE t.task_id=?""",
                arrayOf(taskId),
            ).use { c ->
                while (c.moveToNext()) {
                    c.getString(0)?.takeIf { it.isNotBlank() }?.let(itemIds::add)
                }
            }
            db.rawQuery(
                """SELECT inc.item_id FROM library_item_incomplete inc
                   WHERE inc.failed_task_id=?""",
                arrayOf(taskId),
            ).use { c ->
                while (c.moveToNext()) {
                    c.getString(0)?.takeIf { it.isNotBlank() }?.let(itemIds::add)
                }
            }
        }
        itemIds.toList()
    }

    internal fun readTaskDisplayNames(records: List<SaveRecord>): Map<String, String> = dbCall {
        if (records.isEmpty()) return@dbCall emptyMap()
        val db = helper.readableDatabase
        val taskIds = records.map { it.task.taskId }.distinct()
        val metadataTitles = HashMap<String, String>(taskIds.size)
        for (chunk in taskIds.chunked(200)) {
            val placeholders = chunk.joinToString(",") { "?" }
            db.rawQuery(
                "SELECT task_id,display_title FROM save_task_metadata WHERE task_id IN ($placeholders)",
                chunk.toTypedArray(),
            ).use { c ->
                while (c.moveToNext()) metadataTitles[c.getString(0)] = c.getString(1)
            }
        }
        val commitIds = records.asSequence()
            .filter { it.task.state == TaskState.SUCCEEDED }
            .map { it.commitId }
            .distinct()
            .toList()
        val libraryNames = HashMap<String, String>(commitIds.size)
        for (chunk in commitIds.chunked(200)) {
            val placeholders = chunk.joinToString(",") { "?" }
            db.rawQuery(
                "SELECT origin_commit_id,display_name FROM library_item WHERE lifecycle='READY' AND display_name IS NOT NULL AND origin_commit_id IN ($placeholders)",
                chunk.toTypedArray(),
            ).use { c ->
                while (c.moveToNext()) libraryNames[c.getString(0)] = c.getString(1)
            }
        }
        val out = LinkedHashMap<String, String>(records.size)
        for (record in records) {
            val taskId = record.task.taskId
            val chosen = (if (record.task.state == TaskState.SUCCEEDED) libraryNames[record.commitId] else null)
                ?: metadataTitles[taskId]
            val formatted = SaveTitleSanitizer.formatTaskFileName(chosen)
            if (formatted != null) out[taskId] = formatted
        }
        out
    }
    /** Only items whose task was atomically published SUCCEEDED are visible to the user's private library. */
    fun visibleMedia(limit: Int): List<MediaCommitReceipt> = dbCall {
        require(limit in 1..1000)
        helper.readableDatabase.rawQuery("""SELECT m.commit_id,m.artifact_id,m.media_id,m.size_bytes,m.sha256
            FROM save_media m JOIN save_tasks t ON t.commit_id=m.commit_id
            JOIN library_item i ON i.origin_commit_id=m.commit_id
            JOIN media_representation r ON r.representation_id=i.representation_id AND r.item_id=i.item_id AND r.generation=i.generation
            WHERE m.visible=1 AND t.state='SUCCEEDED' AND i.lifecycle='READY' AND i.privacy_class='ORDINARY'
            AND r.state='READY' AND r.kind='ORDINARY_FILE_V1'
            AND NOT EXISTS(SELECT 1 FROM library_vault_move vm WHERE vm.item_id=i.item_id AND vm.generation=i.generation AND vm.phase<>'CANCELLED') ORDER BY m.rowid DESC LIMIT ?""", arrayOf(limit.toString())).use { c ->
            buildList { while (c.moveToNext()) add(MediaCommitReceipt(c.getString(0), c.getString(1), c.getString(2), c.getLong(3), c.getString(4))) }
        }
    }
    override fun prepare(taskId: String, commitId: String, context: OperationContext): StagingArtifact = fileCall {
        ensureLegacyNormalizationCommit(commitId, taskId)
        protocol.prepare(taskId, commitId, context)
    }
    override fun commit(artifact: VerifiedArtifact, context: OperationContext): MediaCommitReceipt = fileCall {
        ensureLegacyNormalizationArtifact(artifact.artifact)
        ensureActiveCommit(artifact.artifact.commitId)
        ensureNoWriter(artifact.artifact)
        protocol.commit(artifact.artifact, artifact.evidence, context)
    }
    override fun inspectCommitted(commitId: String, context: OperationContext): CommitInspection? = fileCall {
        ensureLegacyNormalizationCommit(commitId)
        // A terminal Save is historic provenance. Never promote/reindex an obsolete staging file
        // after a logical lifecycle change, even if that old path happens to exist again.
        if (queryRecord("commit_id=?", arrayOf(commitId))?.task?.state?.isTerminal == true) return@fileCall null
        catalog.findOwned(commitId)?.let { ensureNoWriter(it.artifact) }
        protocol.inspectCommitted(commitId, context)
    }
    override fun cleanup(artifact: StagingArtifact, committed: Boolean) = fileCall {
        ensureLegacyNormalizationArtifact(artifact)
        ensureNoWriter(artifact)
        salvagePartialFailureBeforeCleanup(artifact, committed)
        protocol.cleanupStream(artifact)
        protocol.cleanup(artifact, committed)
    }
    fun streamDirectory(artifact: StagingArtifact): File = fileCall { ensureLegacyNormalizationArtifact(artifact); ensureNoWriter(artifact); protocol.streamDirectory(artifact) }
    fun cleanupStream(artifact: StagingArtifact) = fileCall { ensureLegacyNormalizationArtifact(artifact); ensureNoWriter(artifact); protocol.cleanupStream(artifact) }
    fun adoptStreamOutput(artifact: StagingArtifact, output: File, context: OperationContext) = fileCall {
        ensureLegacyNormalizationArtifact(artifact); ensureNoWriter(artifact); protocol.adoptStreamOutput(artifact, output, context)
    }
    internal fun stashPartialStreamOutput(artifact: StagingArtifact, source: File) = fileCall {
        ensureLegacyNormalizationArtifact(artifact)
        ensureNoWriter(artifact)
        if (!source.isFile || source.length() <= 0L) return@fileCall
        val stagingDir = File(directory, "staging")
        val dest = partialStashFile(artifact)
        if (dest.isFile && dest.length() >= source.length()) return@fileCall
        FileOutputStream(source, true).use { it.fd.sync() }
        AndroidFileOps.replaceOwnedStaging(source, dest)
        AndroidFileOps.syncDirectory(stagingDir)
    }
    private fun partialStashFile(artifact: StagingArtifact): File =
        File(File(directory, "staging"), "${artifact.artifactId}.partial.mp4")

    private fun salvagePartialFailureBeforeCleanup(artifact: StagingArtifact, committed: Boolean) {
        val stagingDir = File(directory, "staging")
        val partialStash = partialStashFile(artifact)
        var createdTemp: File? = null
        try {
            val salvager = partialFailedSalvager
            if (committed || salvager == null) return
            val record = queryRecord("commit_id=?", arrayOf(artifact.commitId)) ?: return
            if (record.task.state != TaskState.FAILED || record.request.isPrivateNetwork) return
            if (record.task.method !in setOf(TaskMethod.DIRECT, TaskMethod.STREAM)) return
            if (record.error !in com.easysavevideo.app.save.PartialFailedVideoSalvager.SALVAGEABLE_FAILURE_ERRORS) return
            val alreadyPublished = helper.readableDatabase.rawQuery(
                "SELECT 1 FROM library_item WHERE origin_commit_id=? LIMIT 1",
                arrayOf(record.commitId),
            ).use { it.moveToFirst() }
            if (alreadyPublished) return

            val candidate: File
            val alreadyRemuxed: Boolean
            if (partialStash.isFile && partialStash.length() > 0L) {
                candidate = partialStash
                alreadyRemuxed = true
            } else if (record.task.method == TaskMethod.DIRECT) {
                val staging = try { protocol.stagingFile(artifact) } catch (_: Exception) { null }
                if (staging == null || !staging.isFile || staging.length() <= 0L) return
                candidate = staging
                alreadyRemuxed = false
            } else {
                return
            }

            val salvaged = try {
                salvager(candidate, stagingDir, alreadyRemuxed)
            } catch (_: Exception) {
                null
            } ?: return
            if (salvaged.file != candidate) createdTemp = salvaged.file
            if (salvaged.sizeBytes <= 0L || salvaged.durationMillis <= 0L || !salvaged.file.isFile) return

            val mediaDir = File(directory, "media")
            val mediaId = java.util.UUID.randomUUID().toString()
            val dest = File(mediaDir, mediaId)
            FileOutputStream(salvaged.file, true).use { it.fd.sync() }
            AndroidFileOps.promoteNoReplace(salvaged.file, dest)
            AndroidFileOps.syncDirectory(mediaDir)
            try {
                val published = transaction { db ->
                    LibrarySchema.publishPartialFailed(
                        db = db,
                        record = record,
                        mediaId = mediaId,
                        sizeBytes = salvaged.sizeBytes,
                        sha256 = salvaged.sha256,
                        durationMillis = salvaged.durationMillis,
                        width = salvaged.width,
                        height = salvaged.height,
                        atMillis = System.currentTimeMillis(),
                    )
                }
                if (!published) {
                    dest.delete()
                    AndroidFileOps.syncDirectory(mediaDir)
                }
            } catch (failure: Exception) {
                if (dest.exists()) {
                    dest.delete()
                    AndroidFileOps.syncDirectory(mediaDir)
                }
                throw failure
            }
        } catch (_: Exception) {
            // Partial salvage must never mask or corrupt task cleanup state.
        } finally {
            createdTemp?.let { if (it.exists()) it.delete() }
            if (partialStash.exists()) partialStash.delete()
        }
    }
    /** Writable staging only. The path is generated locally and must match the durable ownership row. */
    /** Size-only network metadata; no path escapes into an untracked legacy reader. */
    fun stagingLength(artifact: StagingArtifact): Long = fileCall {
        ensureLegacyNormalizationArtifact(artifact)
        protocol.stagingFile(artifact).length()
    }
    fun stagingFile(artifact: StagingArtifact): File = fileCall { ensureLegacyNormalizationArtifact(artifact); protocol.stagingFile(artifact) }
    /** Read-only validator input, also allowing a previously promoted, still provisional commit on recovery. */
    fun verificationFile(artifact: StagingArtifact): File = fileCall { ensureLegacyNormalizationArtifact(artifact); ensureActiveCommit(artifact.commitId); ensureNoWriter(artifact); protocol.verificationFile(artifact) }
    /** Control-worker admission snapshot, including the existing journal reserve; creates no staging file. */
    fun availableBytesForSaveAdmission(): Long = fileCall { protocol.availableBytes() }
    fun availableBytes(artifact: StagingArtifact): Long = fileCall {
        ensureLegacyNormalizationArtifact(artifact)
        protocol.stagingFile(artifact); protocol.availableBytes()
    }
    fun openStaging(artifact: StagingArtifact, append: Boolean): FileOutputStream = fileCall {
        ensureLegacyNormalizationArtifact(artifact)
        ensureNoWriter(artifact)
        val file = if (append) protocol.stagingFile(artifact) else protocol.restartStaging(artifact)
        if (protocol.availableBytes() <= 0) throw SaveFailure(SaveError.STORAGE_FULL)
        val output = OwnedFileOutputStream(file, append, fileLock,
            onReleased = { openWriters.remove(artifact.artifactId); Unit },
            onUnconfirmed = { throw SaveFailure(SaveError.RESOURCE_RELEASE_UNCONFIRMED) })
        openWriters.add(artifact.artifactId)
        output
    }
    /**
     * MediaMuxer duplicates a supplied FD. Closing FileOutputStream alone does not prove native
     * writer release. Retain this fence before native construction and close it only after a
     * successful native release; a throwing/hung release deliberately blocks until process restart.
     */
    fun retainNativeWriter(artifact: StagingArtifact): AutoCloseable = fileCall {
        ensureLegacyNormalizationArtifact(artifact)
        protocol.stagingFile(artifact)
        if (artifact.artifactId !in openWriters || !nativeWriters.add(artifact.artifactId))
            throw SaveFailure(SaveError.BUSY)
        object : AutoCloseable {
            private var released = false
            override fun close() = synchronized(fileLock) {
                if (!released) { released = true; nativeWriters.remove(artifact.artifactId) }
                Unit
            }
        }
    }
    /**
     * An owned read-only descriptor for preview, with no path/URI input or exposure. The caller
     * holds it until its player is released. The catalog independently rechecks publication.
     */
    fun openPublishedMedia(receipt: MediaCommitReceipt): FileInputStream = fileCall {
        openCurrentRead(libraryStorage.resolveReceipt(receipt))
    }
    /** New callers must bind their selection to the exact current revision and representation. */
    fun openPublishedMedia(ref: MediaReadRef): FileInputStream = fileCall { openCurrentRead(ref) }
    /** Optional separately owned fence for a native reader that duplicates an input descriptor. */
    fun retainNativeMediaReader(ref: MediaReadRef): AutoCloseable = fileCall {
        libraryStorage.acquireRead(ref).lease
    }
    /** Exact current catalog authority and evidence, acquired together; never accepts a caller path. */
    fun openLibraryMedia(ref: MediaReadRef): LibraryMediaInput = fileCall {
        val authority = libraryStorage.acquireRead(ref)
        LibraryMediaInput(openAuthority(authority), authority.sizeBytes, authority.sha256)
    }
    class LibraryMediaInput internal constructor(val stream: FileInputStream, val sizeBytes: Long, val sha256: String) : AutoCloseable {
        override fun close() = stream.close()
        override fun toString() = "LibraryMediaInput([redacted])"
    }
    internal fun cropStagingDirectory(): File = fileCall {
        val dir = File(directory, "crop_staging")
        if (!dir.exists() && !dir.mkdirs()) throw SaveFailure(SaveError.STORAGE_FAILURE)
        dir
    }
    internal fun commitCroppedLibraryVideo(
        sourceRef: MediaReadRef,
        stagedFile: File,
        saveMode: com.easysavevideo.core.model.BlackBorderCropSaveMode,
        outWidth: Int,
        outHeight: Int,
        outDurationMillis: Long,
        backupKind: com.easysavevideo.app.library.crop.BackupNamingKind = com.easysavevideo.app.library.crop.BackupNamingKind.BLACK_BORDER,
    ): MediaReadRef {
        if (!stagedFile.isFile || stagedFile.length() <= 0L) throw SaveFailure(SaveError.STORAGE_FAILURE)
        val sizeBytes = stagedFile.length()
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        RandomAccessFile(stagedFile, "r").use { raf ->
            raf.fd.sync()
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = raf.read(buf)
                if (n <= 0) break
                digest.update(buf, 0, n)
            }
        }
        val sha256 = digest.digest().joinToString("") { "%02x".format(java.util.Locale.ROOT, it.toInt() and 0xFF) }
        val newMediaId = java.util.UUID.randomUUID().toString()
        val artifactId = java.util.UUID.randomUUID().toString()
        val operationId = "crop-" + java.util.UUID.randomUUID().toString()
        return fileCall {
            val mediaDir = File(directory, "media")
            if (!mediaDir.exists() && !mediaDir.mkdirs()) throw SaveFailure(SaveError.STORAGE_FAILURE)
            val destination = File(mediaDir, "$newMediaId.mp4")
            AndroidFileOps.promoteNoReplace(stagedFile, destination)
            AndroidFileOps.syncDirectory(mediaDir)
            try {
                libraryStorage.commitCroppedItem(
                    sourceRef = sourceRef,
                    spec = AndroidLibraryRepository.CroppedMediaSpec(
                        newMediaId = newMediaId,
                        artifactId = artifactId,
                        operationId = operationId,
                        sizeBytes = sizeBytes,
                        sha256 = sha256,
                        durationMillis = outDurationMillis,
                        width = outWidth,
                        height = outHeight,
                    ),
                    saveMode = saveMode,
                    backupKind = backupKind,
                )
            } catch (failure: Throwable) {
                runCatching {
                    destination.delete()
                    AndroidFileOps.syncDirectory(mediaDir)
                }
                throw failure
            }
        }
    }

    internal fun importVaultVideoToLibrary(
        stagedFile: File,
        desiredDisplayName: String,
        outWidth: Int,
        outHeight: Int,
        outDurationMillis: Long,
    ): MediaReadRef {
        if (!stagedFile.isFile || stagedFile.length() <= 0L) throw SaveFailure(SaveError.STORAGE_FAILURE)
        val sizeBytes = stagedFile.length()
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        RandomAccessFile(stagedFile, "r").use { raf ->
            raf.fd.sync()
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = raf.read(buf)
                if (n <= 0) break
                digest.update(buf, 0, n)
            }
        }
        val sha256 = digest.digest().joinToString("") { "%02x".format(java.util.Locale.ROOT, it.toInt() and 0xFF) }
        val newMediaId = java.util.UUID.randomUUID().toString()
        val artifactId = java.util.UUID.randomUUID().toString()
        val operationId = "sbox-" + java.util.UUID.randomUUID().toString()
        return fileCall {
            val mediaDir = File(directory, "media")
            if (!mediaDir.exists() && !mediaDir.mkdirs()) throw SaveFailure(SaveError.STORAGE_FAILURE)
            val destination = File(mediaDir, "$newMediaId.mp4")
            AndroidFileOps.promoteNoReplace(stagedFile, destination)
            AndroidFileOps.syncDirectory(mediaDir)
            try {
                libraryStorage.importVaultVideoItem(
                    desiredDisplayName = desiredDisplayName,
                    spec = AndroidLibraryRepository.CroppedMediaSpec(
                        newMediaId = newMediaId,
                        artifactId = artifactId,
                        operationId = operationId,
                        sizeBytes = sizeBytes,
                        sha256 = sha256,
                        durationMillis = outDurationMillis.coerceAtLeast(1L),
                        width = outWidth.coerceAtLeast(16),
                        height = outHeight.coerceAtLeast(16),
                    ),
                )
            } catch (failure: Throwable) {
                runCatching {
                    destination.delete()
                    AndroidFileOps.syncDirectory(mediaDir)
                }
                throw failure
            }
        }
    }
    private fun openCurrentRead(ref: MediaReadRef): FileInputStream = openAuthority(libraryStorage.acquireRead(ref))
    private fun openAuthority(authority: AndroidLibraryRepository.ReadAuthority): FileInputStream {
        try {
            val input = OwnedFileInputStream(authority.file, fileLock,
                onReleased = { openReaders--; authority.lease.close() },
                onUnconfirmed = { throw SaveFailure(SaveError.RESOURCE_RELEASE_UNCONFIRMED) })
            openReaders++
            return input
        } catch (failure: Exception) { authority.lease.close(); throw failure }
    }
    /** Drop only an uncheckpointed tail after transport has validated the resumed response identity. */
    fun truncateStaging(artifact: StagingArtifact, length: Long) = fileCall {
        ensureLegacyNormalizationArtifact(artifact)
        ensureNoWriter(artifact)
        val file = protocol.stagingFile(artifact)
        if (length <= 0 || length > file.length()) throw SaveFailure(SaveError.INVALID_RANGE)
        RandomAccessFile(file, "rw").use { it.setLength(length); it.fd.sync() }
    }
    fun syncStaging(artifact: StagingArtifact) = fileCall { ensureLegacyNormalizationArtifact(artifact); protocol.syncStaging(artifact) }
    override fun close() = synchronized(fileLock) {
        if (vaultSource?.observeMediaDrain() == com.easysavevideo.library.export.ExportRelease.UNCONFIRMED)
            throw SaveFailure(SaveError.RESOURCE_RELEASE_UNCONFIRMED)
        synchronized(failedOwnerLock) {
            if (failedStorageOwner?.second === ownerLease) throw SaveFailure(SaveError.RESOURCE_RELEASE_UNCONFIRMED)
        }
        if (normalizationReservations.resourcesUnreleased() || normalizationReservations.requiresProcessRecovery() || normalizationFilesOwner?.releaseUnconfirmed() == true || canonicalReadOwner?.requiresProcessRecovery() == true) throw SaveFailure(SaveError.RESOURCE_RELEASE_UNCONFIRMED)
        if (normalizationReservations.hasAnyReservations() || normalizationFilesOwner?.hasAnyLeases() == true || canonicalReadOwner?.hasAnyLeases() == true || openWriters.isNotEmpty() || nativeWriters.isNotEmpty() || openReaders != 0 || libraryStorage.hasActiveReaders() || editorStorage?.hasActiveOwners() == true || segmentStorage?.hasActiveOwners() == true) throw SaveFailure(SaveError.BUSY)
        if (!closed) {
            closed = true
            releaseStorageOwner(helper)
        }
    }
    private fun releaseStorageOwner(database: AutoCloseable?) {
        StorageOwnerRelease.close(database, ownerLease) { unconfirmedDatabase, unconfirmedOwner ->
            // One app-owned directory, one strongly retained failure fence. Never retry ownership
            // admission over a possibly live database/native directory lock in this process.
            synchronized(failedOwnerLock) { failedStorageOwner = unconfirmedDatabase to unconfirmedOwner }
        }
    }
    /** Durable fence, deliberately independent of any active descriptor/session registry. */
    private fun ensureLegacyNormalizationArtifact(artifact: StagingArtifact) {
        if (!NormalizationDurableMutationPolicy.permitsLegacyRecord(queryRecord("commit_id=?", arrayOf(artifact.commitId))))
            throw SaveFailure(SaveError.RECOVERY_REQUIRED)
        normalizationReservations.requireLegacyAvailable(artifactId = artifact.artifactId, commitId = artifact.commitId)
        NormalizationLegacyFence.requireAbsent {
            val owned = catalog.findOwned(artifact.commitId)
            if (owned != null) {
                if (owned.artifact != artifact) NormalizationLookup.Unreadable
                else normalizationLedger.lookup(NormalizationOwner(owned.taskId, artifact.artifactId, artifact.commitId))
            } else {
                // A damaged/missing parent must not turn a surviving child ledger into absence.
                helper.readableDatabase.rawQuery("SELECT 1 FROM save_normalization_workspace WHERE artifact_id=? OR commit_id=? LIMIT 1",
                    arrayOf(artifact.artifactId, artifact.commitId)).use {
                    if (it.moveToFirst()) NormalizationLookup.Unreadable else NormalizationLookup.Absent
                }
            }
        }
    }
    private fun ensureLegacyNormalizationCommit(commitId: String, taskId: String? = null) {
        if (!NormalizationDurableMutationPolicy.permitsLegacyRecord(queryRecord("commit_id=?", arrayOf(commitId))))
            throw SaveFailure(SaveError.RECOVERY_REQUIRED)
        normalizationReservations.requireLegacyAvailable(taskId = taskId, commitId = commitId)
        NormalizationLegacyFence.requireAbsent {
            val owned = catalog.findOwned(commitId)
            if (owned != null) {
                if (taskId != null && taskId != owned.taskId) NormalizationLookup.Unreadable
                else normalizationLedger.lookup(NormalizationOwner(owned.taskId, owned.artifact.artifactId, commitId))
            } else {
                helper.readableDatabase.rawQuery("SELECT 1 FROM save_normalization_workspace WHERE commit_id=? OR task_id=? LIMIT 1",
                    arrayOf(commitId, taskId ?: "")).use {
                    if (it.moveToFirst()) NormalizationLookup.Unreadable else NormalizationLookup.Absent
                }
            }
        }
    }
    private fun ensureActiveCommit(commitId: String) {
        if (queryRecord("commit_id=?", arrayOf(commitId))?.task?.state?.isTerminal == true)
            throw SaveFailure(SaveError.INVALID_REQUEST)
    }
    private fun ensureNoWriter(artifact: StagingArtifact) {
        ensureNoLegacyOrRemuxWriter(artifact)
        ensureNoCanonicalReader(artifact.artifactId)
    }
    /** A canonical acquisition checks other owners, never its own installed reservation. */
    private fun ensureNoLegacyOrRemuxWriter(artifact: StagingArtifact) {
        if (artifact.artifactId in openWriters || artifact.artifactId in nativeWriters || normalizationFilesOwner?.hasActiveSession(artifact.artifactId) == true)
            throw SaveFailure(SaveError.BUSY)
    }
    private fun ensureNoCanonicalAcquisitionConflict(artifact: StagingArtifact) {
        ensureNoLegacyOrRemuxWriter(artifact)
        if (normalizationFilesOwner?.releaseUnconfirmed() == true)
            throw SaveFailure(SaveError.RESOURCE_RELEASE_UNCONFIRMED)
        if (normalizationFilesOwner?.hasAnyLeases() == true || openReaders != 0 ||
            libraryStorage.hasActiveReaders() || editorStorage?.hasActiveOwners() == true ||
            segmentStorage?.hasActiveOwners() == true) throw SaveFailure(SaveError.BUSY)
    }
    private fun ensureNoCanonicalReader(artifactId: String) {
        if (canonicalReadOwner?.hasReservation(artifactId) == true) throw SaveFailure(SaveError.BUSY)
    }
    private fun queryRecord(selection: String, args: Array<String>): SaveRecord? {
        val rowId = helper.readableDatabase.query("save_tasks", arrayOf("rowid", "length(record)"),
            selection, args, null, null, null, "1").use { c ->
            if (!c.moveToFirst()) null else {
                if (c.getLong(1) !in 8..SaveRecordCodec.MAX_BYTES.toLong()) throw SaveFailure(SaveError.JOURNAL_UNAVAILABLE)
                c.getLong(0)
            }
        }
        return rowId?.let(::readRecordRow)
    }
    private fun readRecordRow(rowId: Long): SaveRecord = helper.readableDatabase.rawQuery("""SELECT record,task_id,
        idempotency_key,revision,state,commit_id FROM save_tasks WHERE rowid=? AND length(record) BETWEEN 8 AND 32768
        AND length(task_id) BETWEEN 1 AND 128 AND length(idempotency_key) BETWEEN 1 AND 128
        AND length(state) BETWEEN 1 AND 32 AND length(commit_id) BETWEEN 1 AND 128""", arrayOf(rowId.toString())).use { c ->
        if (!c.moveToFirst()) throw SaveFailure(SaveError.JOURNAL_UNAVAILABLE)
        decode(c.getBlob(0)).also { record ->
            if (record.task.taskId != c.getString(1) || record.request.idempotencyKey != c.getString(2) ||
                record.task.revision != c.getLong(3) || record.task.state.name != c.getString(4) || record.commitId != c.getString(5))
                throw SaveFailure(SaveError.JOURNAL_UNAVAILABLE)
        }
    }
    private fun records(selection: String?, limit: Int): List<SaveRecord> {
        require(limit in 1..1000)
        val rows = helper.readableDatabase.query("save_tasks", arrayOf("rowid", "length(record)"), selection, null,
            null, null, "rowid DESC", limit.toString()).use { c -> buildList {
                while (c.moveToNext()) {
                    if (c.getLong(1) !in 8..SaveRecordCodec.MAX_BYTES.toLong()) throw SaveFailure(SaveError.JOURNAL_UNAVAILABLE)
                    add(c.getLong(0))
                }
            } }
        return rows.map(::readRecordRow)
    }
    private fun decode(bytes: ByteArray): SaveRecord = try { SaveRecordCodec.decode(bytes) }
    catch (_: Exception) { throw SaveFailure(SaveError.JOURNAL_UNAVAILABLE) }
    private fun recordValues(record: SaveRecord) = ContentValues().apply {
        put("task_id", record.task.taskId); put("idempotency_key", record.request.idempotencyKey)
        put("revision", record.task.revision); put("state", record.task.state.name)
        put("commit_id", record.commitId); put("record", SaveRecordCodec.encode(record))
    }
    private inline fun <T> transaction(block: (SQLiteDatabase) -> T): T {
        val db = initialization.at(SaveStorageInitializationStage.STORAGE_DATABASE) { helper.writableDatabase }
        db.beginTransaction()
        try { val result = block(db); db.setTransactionSuccessful(); return result } finally { db.endTransaction() }
    }
    private inline fun <T> dbCall(block: () -> T): T = synchronized(fileLock) {
        if (closed) throw SaveFailure(SaveError.JOURNAL_UNAVAILABLE)
        try { block() }
        catch (failure: SaveFailure) { throw failure }
        catch (_: SQLiteFullException) { throw SaveFailure(SaveError.STORAGE_FULL) }
        catch (_: SQLiteException) { throw SaveFailure(SaveError.JOURNAL_UNAVAILABLE) }
        catch (_: IllegalArgumentException) { throw SaveFailure(SaveError.JOURNAL_UNAVAILABLE) }
    }
    private inline fun <T> fileCall(block: () -> T): T = synchronized(fileLock) { ioCall(block) }
    private inline fun <T> ioCall(block: () -> T): T = dbCall {
        try { block() }
        catch (failure: SaveFailure) { throw failure }
        catch (_: IOException) { throw SaveFailure(SaveError.STORAGE_FAILURE) }
        catch (failure: android.system.ErrnoException) { throw SaveFailure(if (failure.errno == OsConstants.ENOSPC) SaveError.STORAGE_FULL else SaveError.STORAGE_FAILURE) }
        catch (_: SecurityException) { throw SaveFailure(SaveError.STORAGE_FAILURE) }
    }
    private inner class Catalog : OwnedMediaCatalog {
        override fun findOwned(commitId: String): OwnedMedia? {
            val exists = helper.readableDatabase.rawQuery("""SELECT length(evidence),length(task_id),length(artifact_id),
                length(media_id),length(state) FROM save_owned WHERE commit_id=? LIMIT 1""", arrayOf(commitId)).use { c ->
                if (!c.moveToFirst()) false else {
                    if ((!c.isNull(0) && c.getLong(0) !in 1..4096) || (1..3).any { c.getLong(it) !in 1..128 } ||
                        c.getLong(4) !in 1..32) throw SaveFailure(SaveError.JOURNAL_UNAVAILABLE)
                    true
                }
            }
            if (!exists) return null
            return helper.readableDatabase.rawQuery("""SELECT task_id,artifact_id,media_id,state,evidence FROM save_owned
                WHERE commit_id=? AND (evidence IS NULL OR length(evidence) BETWEEN 1 AND 4096)
                AND length(task_id) BETWEEN 1 AND 128 AND length(artifact_id) BETWEEN 1 AND 128
                AND length(media_id) BETWEEN 1 AND 128 AND length(state) BETWEEN 1 AND 32 LIMIT 1""", arrayOf(commitId)).use { c ->
                if (!c.moveToFirst()) throw SaveFailure(SaveError.JOURNAL_UNAVAILABLE)
                OwnedMedia(c.getString(0), StagingArtifact(c.getString(1), commitId), c.getString(2), OwnedState.valueOf(c.getString(3)),
                    if (c.isNull(4)) null else SaveRecordCodec.evidence(c.getBlob(4)))
            }
        }
        override fun createOwned(row: OwnedMedia): OwnedMedia = transaction { db ->
            findOwned(row.artifact.commitId)?.let { return@transaction it }
            val task = queryRecord("task_id=?", arrayOf(row.taskId)) ?: throw SaveFailure(SaveError.COMMIT_MISMATCH)
            if (task.commitId != row.artifact.commitId || task.task.state.isTerminal) throw SaveFailure(SaveError.COMMIT_MISMATCH)
            db.insertOrThrow("save_owned", null, ContentValues().apply {
                put("commit_id", row.artifact.commitId); put("task_id", row.taskId); put("artifact_id", row.artifact.artifactId)
                put("media_id", row.mediaId); put("state", row.state.name)
            })
            row
        }
        override fun persistIntent(row: OwnedMedia, evidence: VerificationEvidence): OwnedMedia = transaction { db ->
            val task = queryRecord("task_id=?", arrayOf(row.taskId)) ?: throw SaveFailure(SaveError.COMMIT_MISMATCH)
            if (task.task.state != TaskState.RUNNING || task.phase != SavePhase.COMMITTING || task.artifact != row.artifact ||
                task.verification != evidence) throw SaveFailure(SaveError.COMMIT_MISMATCH)
            val current = findOwned(row.artifact.commitId) ?: throw SaveFailure(SaveError.COMMIT_MISMATCH)
            if (current.state != OwnedState.STAGING || current.artifact != row.artifact) throw SaveFailure(SaveError.COMMIT_MISMATCH)
            val updated = db.update("save_owned", ContentValues().apply {
                put("state", OwnedState.INTENT.name); put("evidence", SaveRecordCodec.evidenceBytes(evidence))
            }, "commit_id=? AND state='STAGING'", arrayOf(row.artifact.commitId))
            if (updated != 1) throw SaveFailure(SaveError.COMMIT_MISMATCH)
            current.copy(state = OwnedState.INTENT, evidence = evidence)
        }
        override fun indexProvisional(row: OwnedMedia) = transaction { db ->
            val task = queryRecord("task_id=?", arrayOf(row.taskId)) ?: throw SaveFailure(SaveError.COMMIT_MISMATCH)
            if (task.task.state.isTerminal) throw SaveFailure(SaveError.INVALID_REQUEST)
            val receipt = row.receipt()
            val existing = indexed(row.artifact.commitId)
            if (existing != null && existing != receipt) throw SaveFailure(SaveError.COMMIT_MISMATCH)
            if (existing == null) db.insertOrThrow("save_media", null, ContentValues().apply {
                put("commit_id", receipt.commitId); put("artifact_id", receipt.artifactId); put("media_id", receipt.mediaId)
                put("size_bytes", receipt.sizeBytes); put("sha256", receipt.sha256); put("visible", 0)
            })
            db.update("save_owned", ContentValues().apply { put("state", OwnedState.INDEXED.name) },
                "commit_id=? AND state IN ('INTENT','INDEXED')", arrayOf(row.artifact.commitId))
            Unit
        }
        override fun indexed(commitId: String): MediaCommitReceipt? = helper.readableDatabase.query("save_media",
            arrayOf("artifact_id", "media_id", "size_bytes", "sha256"), "commit_id=?", arrayOf(commitId), null, null, null, "1").use { c ->
            if (!c.moveToFirst()) null else MediaCommitReceipt(commitId, c.getString(0), c.getString(1), c.getLong(2), c.getString(3))
        }
        override fun published(commitId: String): MediaCommitReceipt? {
            val task = queryRecord("commit_id=?", arrayOf(commitId)) ?: return null
            val receipt = task.receipt ?: return null
            if (task.task.state != TaskState.SUCCEEDED || task.commitId != commitId) return null
            try { libraryStorage.resolveReceipt(receipt) } catch (_: LibraryFailure) { return null }
            val row = findOwned(commitId) ?: return null
            if (row.taskId != task.task.taskId || row.state != OwnedState.INDEXED || row.artifact != task.artifact ||
                row.evidence != task.verification || row.receipt() != receipt) return null
            return helper.readableDatabase.query("save_media",
                arrayOf("artifact_id", "media_id", "size_bytes", "sha256"), "commit_id=? AND visible=1",
                arrayOf(commitId), null, null, null, "1").use { c ->
                if (!c.moveToFirst()) null else MediaCommitReceipt(commitId, c.getString(0), c.getString(1),
                    c.getLong(2), c.getString(3)).takeIf { it == receipt }
            }
        }
        override fun discard(row: OwnedMedia) {
            helper.writableDatabase.update("save_owned", ContentValues().apply { put("state", OwnedState.DISCARDED.name) },
                "commit_id=? AND artifact_id=? AND state='STAGING'", arrayOf(row.artifact.commitId, row.artifact.artifactId))
        }
    }
    /** Typed API failures; no enclosing lock around long-lived descriptor operations. */
    private inline fun <T> normalizationCall(block: () -> T): T = try { block() }
        catch (failure: SaveFailure) { throw failure }
        catch (_: NormalizationRecovery) { throw SaveFailure(SaveError.RECOVERY_REQUIRED) }
        catch (_: IOException) { throw SaveFailure(SaveError.STORAGE_FAILURE) }
        catch (failure: android.system.ErrnoException) { throw SaveFailure(if (failure.errno == OsConstants.ENOSPC) SaveError.STORAGE_FULL else SaveError.STORAGE_FAILURE) }
        catch (_: SQLiteException) { throw SaveFailure(SaveError.RECOVERY_REQUIRED) }
        catch (_: IllegalArgumentException) { throw SaveFailure(SaveError.RECOVERY_REQUIRED) }
        catch (_: SecurityException) { throw SaveFailure(SaveError.STORAGE_FAILURE) }

    /** Storage-issued capability for the controlled Direct pipeline. Worker thread only. */
    private fun normalizationOwner(): NormalizationAttemptOwner = synchronized(fileLock) {
        if (closed) throw SaveFailure(SaveError.JOURNAL_UNAVAILABLE)
        normalizationFilesOwner ?: NormalizationAttemptOwner(
            ledger = normalizationLedger,
            files = AndroidNormalizationFiles(directory, AndroidFileOps, fileLock, protocol::availableBytes, { closed }, reservations = normalizationReservations),
            authority = ::normalizationAuthority,
            readSave = { queryRecord("task_id=?", arrayOf(it)) },
            ownerLock = fileLock,
            closed = { closed },
            ensureNoExistingHandles = { owner -> ensureNoRawHandleConflict(owner) },
            checkOperation = ::checkNormalizationOperation,
            ensureNoCanonicalReaders = { ensureNoCanonicalReader(it.artifactId) },
            requireTranscodeScope = { scope ->
                scope.requireIssuer(controlledBridge ?: throw NormalizationRecovery())
            },
            directEngine = directTransformer,
        ).also { normalizationFilesOwner = it }
    }
    /** Called by an owner that may already hold its exact shared reservation. */
    private fun ensureNoRawHandleConflict(owner: NormalizationOwner) {
        if (owner.artifactId in openWriters || owner.artifactId in nativeWriters || openReaders != 0 ||
            libraryStorage.hasActiveReaders() || editorStorage?.hasActiveOwners() == true ||
            segmentStorage?.hasActiveOwners() == true) throw SaveFailure(SaveError.BUSY)
        ensureNoCanonicalReader(owner.artifactId)
    }
    private fun checkNormalizationOperation(context: OperationContext) {
        if (Thread.currentThread().isInterrupted) throw SaveFailure(SaveError.CANCELLED)
        val error = when (context.stopReason(System.currentTimeMillis())) {
            com.easysavevideo.core.model.OperationStopReason.CANCELLED -> SaveError.CANCELLED
            com.easysavevideo.core.model.OperationStopReason.DEADLINE_EXCEEDED -> SaveError.DEADLINE_EXCEEDED
            com.easysavevideo.core.model.OperationStopReason.RETRY_EXHAUSTED -> SaveError.RETRY_EXHAUSTED
            null -> null
        }
        if (error != null) throw SaveFailure(error)
    }
    /** Only an exact execution-bound registry can authorize a canonical reader. */
    internal fun adoptedCanonicalOutputOwner(bindings: AdoptedVerificationBindings): AdoptedCanonicalOutputOwner = synchronized(fileLock) {
        if (closed) throw SaveFailure(SaveError.JOURNAL_UNAVAILABLE)
        canonicalReadOwner?.let {
            if (canonicalReadBindings !== bindings) throw SaveFailure(SaveError.RECOVERY_REQUIRED)
            return@synchronized it
        }
        AdoptedCanonicalOutputOwner(
            root = directory, bindings = bindings, ledger = normalizationLedger,
            readSave = { queryRecord("task_id=?", arrayOf(it)) },
            readCatalog = { catalog.findOwned(it) }, ownerLock = fileLock,
            closed = { closed }, ensureNoExistingHandles = ::ensureNoCanonicalAcquisitionConflict,
            checkOperation = ::checkNormalizationOperation,
        ).also { canonicalReadBindings = bindings; canonicalReadOwner = it }
    }
    internal data class ControlledComponents(val storage: AndroidControlledDirectStorage,
        val normalizedOwner: DirectNormalizedOutputOwner)
    /** Actual composition, created on the existing control worker. No new lane or executor. */
    internal fun controlledDirectComponents(gate: DirectLocalProcessingGate,
        bridge: AndroidDirectExecutionBridge, clock: EpochClock, limits: SaveLimits): ControlledComponents = synchronized(fileLock) {
        if (closed) throw SaveFailure(SaveError.JOURNAL_UNAVAILABLE)
        controlledStorage?.let {
            if (controlledGate !== gate || controlledBridge !== bridge) throw SaveFailure(SaveError.RECOVERY_REQUIRED)
            return@synchronized ControlledComponents(it, requireNotNull(canonicalReadOwner))
        }
        val bindings = AdoptedVerificationBindings(gate, executionBridge = bridge)
        val reader = adoptedCanonicalOutputOwner(bindings)
        val journal = AndroidNormalizedCommitJournal({ helper.writableDatabase }, fileLock, { closed },
            { db, next -> destinations.bindVerifiedPublication(db, next.task.taskId,
                MediaReadRef(requireNotNull(next.receipt).mediaId, 1, 1)) })
        val committer = NormalizedCommitProtocol(journal,
            AndroidNormalizedCommitFiles(directory, normalizationReservations, AndroidFileOps),
            normalizationReservations, fileLock, gate, { closed }, ::ensureNoRawHandleConflict,
            ::checkNormalizationOperation,
            { execution, record, permit, context ->
                if (record.task.taskId != execution.taskId || record.operationId != execution.operationId)
                    throw SaveFailure(SaveError.RECOVERY_REQUIRED)
                bridge.capture(execution, permit, context).use { it.requireLive(context) }
            }, limits.maxArtifactBytes)
        val adapter = AndroidControlledDirectStorage(
            readSave = { taskId -> dbCall { queryRecord("task_id=?", arrayOf(taskId)) } },
            readOwned = { commitId -> dbCall { catalog.findOwned(commitId) } },
            ledger = normalizationLedger, presence = ::inspectNormalizationPresence,
            ownerLock = fileLock, ensureNoHandles = ::ensureNoRawHandleConflict,
            startupRaw = { key -> startupRawRecords[key.taskId]?.takeIf {
                it.commitId == key.commitId && it.artifact?.artifactId == key.artifactId } },
            owner = normalizationOwner(), engine = MovRemuxEngine(clock), bridge = bridge,
            gate = gate, bindings = bindings, committer = committer, closed = { closed },
            terminalPage = ::terminalNormalizationCleanupPage)
        controlledGate = gate; controlledBridge = bridge; normalizedCommitter = committer; controlledStorage = adapter
        ControlledComponents(adapter, reader)
    }
    override fun compareAndSetVerification(expectedRevision: Long, next: SaveRecord,
        completion: DirectVerificationCompletion): Boolean = dbCall {
        transaction { db ->
            val fact = controlledStorage?.verificationCompletion(completion) ?: return@transaction false
            val prior = queryRecord("task_id=?", arrayOf(next.task.taskId)) ?: return@transaction false
            if (expectedRevision == Long.MAX_VALUE || prior.task.revision == Long.MAX_VALUE ||
                prior != fact.expectedRecord || prior.task.revision != expectedRevision ||
                next != prior.copy(task = prior.task.copy(revision = expectedRevision + 1),
                    verification = fact.evidence, phase = SavePhase.COMMITTING)) return@transaction false
            db.update("save_tasks", recordValues(next), "task_id=? AND revision=?",
                arrayOf(next.task.taskId, expectedRevision.toString())) == 1
        }
    }
    override fun compareAndSetNormalized(expectedRevision: Long, next: SaveRecord,
        publication: NormalizedPublicationHandle): Boolean = normalizationCall {
        normalizedCommitter?.publish(expectedRevision, next, publication) ?: false
    }

    internal fun prepareMovRemux(owner: NormalizationOwner, context: OperationContext, limits: SaveLimits): OwnedMovRemuxAttempt =
        normalizationCall { normalizationOwner().prepare(owner, context, limits) }
    internal fun finishMovRemux(attempt: OwnedMovRemuxAttempt, evidence: MovRemuxEvidence, context: OperationContext): DirectNormalizationProof =
        normalizationCall { normalizationOwner().finish(attempt, evidence, context) }
    internal fun inspectNormalization(owner: NormalizationOwner): NormalizationInspection =
        try { normalizationOwner().inspect(owner) } catch (_: Exception) { NormalizationInspection.Unreadable }
    internal fun recordNormalizationAdoptionIntent(key: NormalizationKey, proof: DirectNormalizationProof, context: OperationContext): NormalizationWorkspace =
        normalizationCall { normalizationOwner().recordAdoptionIntent(key, proof, context) }
    internal fun recordNormalizationAdoptionIntent(key: NormalizationKey, proof: DirectConversionProof, context: OperationContext): NormalizationWorkspace =
        normalizationCall { normalizationOwner().recordAdoptionIntent(key, proof, context) }
    internal fun adoptNormalization(key: NormalizationKey, context: OperationContext): NormalizationWorkspace = normalizationCall { normalizationOwner().adopt(key, context) }
    internal fun cleanupNormalization(key: NormalizationKey, expectedRevision: Long): NormalizationWorkspace = normalizationCall { normalizationOwner().cleanup(key, expectedRevision) }
    /** Memory-only: safe for a future admission hook, without touching storage/fileLock. */
    internal fun normalizationReleaseUnconfirmed(): Boolean =
        normalizationReservations.resourcesUnreleased() || normalizationReservations.requiresProcessRecovery() || normalizationFilesOwner?.releaseUnconfirmed() == true || canonicalReadOwner?.requiresProcessRecovery() == true ||
            controlledStorage?.requiresProcessRecovery() == true

    /** Independent file-lifecycle journal; terminal Save rows are deliberately not filtered out. */
    internal fun terminalNormalizationCleanupPage(after: Long, limit: Int): DirectTerminalCleanupPage =
        (normalizationLedger as NormalizationJournal).terminalPage(after, limit)

    internal val normalizationLedger: NormalizationLedger by lazy { NormalizationJournal() }
    internal fun normalizationAuthority(owner: NormalizationOwner): NormalizationAuthority = dbCall {
        val task = queryRecord("task_id=?", arrayOf(owner.taskId)) ?: throw NormalizationRecovery()
        val owned = catalog.findOwned(owner.commitId) ?: throw NormalizationRecovery()
        val artifact = StagingArtifact(owner.artifactId, owner.commitId)
        if (task.commitId != owner.commitId || task.artifact != artifact || owned.taskId != owner.taskId || owned.artifact != artifact ||
            task.request.method != com.easysavevideo.core.model.TaskMethod.DIRECT) throw NormalizationRecovery()
        val transfer = task.transfer ?: throw NormalizationRecovery()
        if (transfer.artifactId != owner.artifactId || transfer.bytesOnDisk !in 1..NORMALIZATION_MAX_BYTES ||
            (transfer.expectedTotalBytes != null && transfer.expectedTotalBytes != transfer.bytesOnDisk)) throw NormalizationRecovery()
        val proof = task.directNormalization
        val conversion = task.directConversion
        if (proof != null && conversion != null) throw NormalizationRecovery()
        if (proof != null && !proof.matchesSource(owner.taskId, task.request.networkSourceMetadata?.sourceIdentity ?: throw NormalizationRecovery(), artifact, transfer)) throw NormalizationRecovery()
        if (conversion != null) {
            val source = task.request.networkSourceMetadata ?: throw NormalizationRecovery()
            val row = (normalizationLedger.lookup(owner) as? NormalizationLookup.Present)?.row ?: throw NormalizationRecovery()
            val evidence = task.verification
            val terminal = task.task.state.isTerminal
            // Constructed proofs have known durable structure; only exact terminal cleanup may use history.
            if (task.task.method != TaskMethod.DIRECT || (!terminal && !conversion.isCurrentPolicy()) ||
                !conversion.matchesSource(owner.taskId, source.sourceIdentity, artifact, transfer) ||
                (source.expectedAudio && conversion.expectation.audio == null) || task.checkpoint != null ||
                row.key.owner != owner || row.key.normalizationId != conversion.normalizationId ||
                row.raw != NormalizationFingerprint(conversion.rawSizeBytes, conversion.rawSha256) ||
                row.output != NormalizationFingerprint(conversion.outputSizeBytes, conversion.outputSha256) ||
                row.proofSha256 != conversion.digest() || row.sourceTransferSha256 != sourceTransferFingerprint(transfer) ||
                row.failure != null) throw NormalizationRecovery()
            if (evidence != null && !evidence.isValidFor(artifact,
                    ArtifactOutputDescriptor.ConvertedDirect(transfer, conversion), source.expectedAudio)) throw NormalizationRecovery()
            val cleaned = row.lifecycle in setOf(NormalizationLifecycle.CLEANUP_PENDING, NormalizationLifecycle.CLEANED)
            if (cleaned) {
                if (!terminal || (task.task.state == TaskState.SUCCEEDED && row.disposition != NormalizationDisposition.CONTINUE) ||
                    (task.task.state != TaskState.SUCCEEDED && (row.disposition != NormalizationDisposition.DISCARD_ONLY ||
                        owned.state != OwnedState.DISCARDED))) throw NormalizationRecovery()
            } else if (row.disposition != NormalizationDisposition.CONTINUE || row.cleanup != null) throw NormalizationRecovery()
            if (!cleaned) when (row.lifecycle) {
                NormalizationLifecycle.OUTPUT_READY -> if (task.phase !in setOf(SavePhase.NORMALIZING, SavePhase.ADOPTING)) throw NormalizationRecovery()
                NormalizationLifecycle.ADOPT_INTENT -> if (task.phase != SavePhase.ADOPTING) throw NormalizationRecovery()
                NormalizationLifecycle.ADOPTED -> if (task.phase !in setOf(SavePhase.ADOPTING, SavePhase.VERIFYING,
                    SavePhase.COMMITTING, SavePhase.CLEANUP)) throw NormalizationRecovery()
                else -> throw NormalizationRecovery()
            }
            when (task.phase) {
                SavePhase.NORMALIZING, SavePhase.ADOPTING, SavePhase.VERIFYING -> if (evidence != null || task.receipt != null ||
                    owned.evidence != null || owned.state !in (if (cleaned) setOf(OwnedState.DISCARDED) else setOf(OwnedState.STAGING))) throw NormalizationRecovery()
                SavePhase.COMMITTING -> if (evidence == null || task.receipt != null ||
                    (owned.state == OwnedState.STAGING && owned.evidence != null) ||
                    (owned.state in setOf(OwnedState.INTENT, OwnedState.INDEXED) && owned.evidence != evidence) ||
                    (owned.state == OwnedState.DISCARDED && (!cleaned || (owned.evidence != null && owned.evidence != evidence)))) throw NormalizationRecovery()
                SavePhase.CLEANUP -> if (task.task.state != TaskState.SUCCEEDED || evidence == null ||
                    owned.state != OwnedState.INDEXED || owned.evidence != evidence || task.receipt != owned.receipt()) throw NormalizationRecovery()
                else -> throw NormalizationRecovery()
            }
            if (task.task.state != TaskState.SUCCEEDED) {
                val indexed = catalog.indexed(owner.commitId)
                if ((owned.state == OwnedState.INDEXED && indexed != owned.receipt()) ||
                    (owned.state != OwnedState.INDEXED && indexed != null)) throw NormalizationRecovery()
                val visible = helper.readableDatabase.rawQuery("SELECT visible FROM save_media WHERE commit_id=?", arrayOf(owner.commitId)).use {
                    it.moveToFirst() && it.getInt(0) != 0
                }
                val linked = helper.readableDatabase.rawQuery("""SELECT 1 FROM library_item WHERE origin_commit_id=? OR item_id=?
                    UNION ALL SELECT 1 FROM media_representation WHERE opaque_locator=? LIMIT 1""",
                    arrayOf(owner.commitId, owned.mediaId, owned.mediaId)).use { it.moveToFirst() }
                if (visible || linked) throw NormalizationRecovery()
            }
        }
        val state = when (task.task.state) {
            TaskState.SUCCEEDED -> NormalizationTaskState.SUCCEEDED
            TaskState.FAILED -> NormalizationTaskState.FAILED
            TaskState.CANCELLED -> NormalizationTaskState.CANCELLED
            else -> NormalizationTaskState.ACTIVE
        }
        // Historical publication is sufficient for temporary raw cleanup even if the user later
        // deletes the Library item. This never acquires a reader or recreates canonical media.
        val published = if (state == NormalizationTaskState.SUCCEEDED) {
            val receipt = task.receipt ?: throw NormalizationRecovery()
            if (owned.state != OwnedState.INDEXED || owned.receipt() != receipt || catalog.indexed(owner.commitId) != receipt || owned.evidence != task.verification) throw NormalizationRecovery()
            val visible = helper.readableDatabase.rawQuery("SELECT visible FROM save_media WHERE commit_id=? AND media_id=?", arrayOf(owner.commitId, receipt.mediaId)).use { it.moveToFirst() && it.getInt(0) == 1 }
            if (!visible) throw NormalizationRecovery()
            NormalizationFingerprint(receipt.sizeBytes, receipt.sha256)
        } else null
        NormalizationAuthority(owner, state, when {
            published != null -> NormalizationParentState.PUBLISHED
            owned.state == OwnedState.STAGING -> NormalizationParentState.STAGING
            owned.state == OwnedState.DISCARDED -> NormalizationParentState.DISCARDED
            else -> NormalizationParentState.COMMIT_PENDING
        }, sourceTransferFingerprint(transfer), proof?.digest() ?: conversion?.digest(), published)
    }
    private inner class NormalizationJournal : NormalizationLedger {
        override fun lookup(owner: NormalizationOwner): NormalizationLookup = try { dbCall {
            val live = normalizationSequences(owner, true)
            if (live.size > 1) return@dbCall NormalizationLookup.Unreadable
            val sequence = live.firstOrNull() ?: normalizationSequences(owner, false).firstOrNull()
                ?: return@dbCall NormalizationLookup.Absent
            val row = normalizationRow(sequence)
            if (row.key.owner != owner) NormalizationLookup.Unreadable else NormalizationLookup.Present(row)
        } } catch (_: Exception) { NormalizationLookup.Unreadable }
        override fun insert(row: NormalizationWorkspace): Boolean = dbCall { transaction { db ->
            require(row.revision == 1L && row.lifecycle == NormalizationLifecycle.RAW_COMPLETE && row.disposition == NormalizationDisposition.CONTINUE && row.output == null && row.cleanup == null)
            when (val found = lookup(row.key.owner)) {
                NormalizationLookup.Unreadable -> throw NormalizationRecovery()
                is NormalizationLookup.Present -> if (found.row.lifecycle != NormalizationLifecycle.CLEANED) return@transaction false
                NormalizationLookup.Absent -> Unit
            }
            requireNormalizationAuthority(row)
            db.insertOrThrow("save_normalization_workspace", null, normalizationValues(row))
            true
        } }
        override fun compareAndSet(expected: NormalizationWorkspace, next: NormalizationWorkspace): Boolean = dbCall { transaction { db ->
            expected.requireSuccessor(next)
            if ((lookup(expected.key.owner) as? NormalizationLookup.Present)?.row != expected) return@transaction false
            requireNormalizationAuthority(next)
            db.update("save_normalization_workspace", normalizationValues(next), "normalization_id=? AND revision=?",
                arrayOf(expected.key.normalizationId, expected.revision.toString())) == 1
        } }
        fun terminalPage(after: Long, limit: Int): DirectTerminalCleanupPage {
            require(after >= 0 && limit in 1..100)
            return try { dbCall {
                val keys = helper.readableDatabase.rawQuery("""SELECT sequence FROM save_normalization_workspace
                    INDEXED BY save_normalization_pending WHERE lifecycle!='CLEANED' AND sequence>? ORDER BY sequence LIMIT ?""",
                    arrayOf(after.toString(), (limit + 1).toString())).use { c -> buildList {
                    while (c.moveToNext()) add(c.getLong(0))
                } }
                val entries = keys.take(limit).map { sequence ->
                    val candidate = try {
                        val workspace = normalizationRow(sequence)
                        val save = queryRecord("task_id=?", arrayOf(workspace.key.owner.taskId))
                        save?.takeIf { record ->
                            record.task.state.isTerminal && record.request.method == TaskMethod.DIRECT &&
                                record.artifact?.artifactId == workspace.key.owner.artifactId &&
                                record.commitId == workspace.key.owner.commitId &&
                                record.transfer?.let { it.bytesOnDisk == workspace.raw.size &&
                                    sourceTransferFingerprint(it) == workspace.sourceTransferSha256 } == true
                        }
                    } catch (failure: android.database.SQLException) { throw failure }
                    catch (_: Exception) { null } // Advance this malformed key without granting cleanup.
                    DirectTerminalCleanupEntry(sequence, candidate)
                }
                DirectTerminalCleanupPage.Readable(entries, keys.size > limit)
            } } catch (_: Exception) { DirectTerminalCleanupPage.Unreadable }
        }

        override fun pending(after: Long, limit: Int): NormalizationPendingPage {
            require(after >= 0 && limit in 1..100)
            return try { dbCall {
                val rows = helper.readableDatabase.rawQuery("""SELECT sequence,length(record) FROM save_normalization_workspace
                    INDEXED BY save_normalization_pending WHERE lifecycle!='CLEANED' AND sequence>? ORDER BY sequence LIMIT ?""",
                    arrayOf(after.toString(), (limit + 1).toString())).use { c -> buildList {
                    while (c.moveToNext()) { if (c.getLong(1) !in 8..NormalizationWorkspaceCodec.MAX_BYTES.toLong()) throw NormalizationRecovery(); add(c.getLong(0)) }
                } }
                val entries = rows.take(limit).map { NormalizationPendingEntry(it, normalizationRow(it)) }
                NormalizationPendingPage.Readable(entries, if (rows.size > limit) entries.last().cursor else null)
            } } catch (_: Exception) { NormalizationPendingPage.Unreadable }
        }
        private fun requireNormalizationAuthority(row: NormalizationWorkspace) {
            val auth = normalizationAuthority(row.key.owner)
            val task = queryRecord("task_id=?", arrayOf(row.key.owner.taskId)) ?: throw NormalizationRecovery()
            if (auth.sourceTransferSha256 != row.sourceTransferSha256 || task.transfer?.bytesOnDisk != row.raw.size) throw NormalizationRecovery()
            if (auth.taskState in setOf(NormalizationTaskState.FAILED, NormalizationTaskState.CANCELLED) && row.disposition != NormalizationDisposition.DISCARD_ONLY) throw NormalizationRecovery()
            if (row.disposition == NormalizationDisposition.DISCARD_ONLY && auth.taskState !in setOf(NormalizationTaskState.FAILED, NormalizationTaskState.CANCELLED)) throw NormalizationRecovery()
            if (auth.taskState == NormalizationTaskState.SUCCEEDED && (row.disposition == NormalizationDisposition.DISCARD_ONLY || row.lifecycle !in setOf(NormalizationLifecycle.CLEANUP_PENDING, NormalizationLifecycle.CLEANED))) throw NormalizationRecovery()
            if (row.lifecycle in setOf(NormalizationLifecycle.ADOPT_INTENT, NormalizationLifecycle.ADOPTED)) {
                if (auth.proofSha256 != row.proofSha256) throw NormalizationRecovery()
                when (val output = task.selectedOutputDescriptor() ?: throw NormalizationRecovery()) {
                    is ArtifactOutputDescriptor.NormalizedDirect -> {
                        val proof = output.normalizationProof
                        if (proof.normalizationId != row.key.normalizationId || proof.rawSizeBytes != row.raw.size ||
                            proof.rawSha256 != row.raw.sha256 || row.output != NormalizationFingerprint(proof.outputSizeBytes, proof.outputSha256)) throw NormalizationRecovery()
                    }
                    is ArtifactOutputDescriptor.ConvertedDirect -> {
                        val proof = output.conversionProof
                        if ((!task.task.state.isTerminal && !proof.isCurrentPolicy()) ||
                            (task.request.networkSourceMetadata?.expectedAudio == true && proof.expectation.audio == null) ||
                            task.checkpoint != null ||
                            proof.normalizationId != row.key.normalizationId || proof.rawSizeBytes != row.raw.size ||
                            proof.rawSha256 != row.raw.sha256 || proof.sourceTransferSha256 != row.sourceTransferSha256 ||
                            row.output != NormalizationFingerprint(proof.outputSizeBytes, proof.outputSha256)) throw NormalizationRecovery()
                    }
                    is ArtifactOutputDescriptor.Transferred -> throw NormalizationRecovery()
                }
            }
        }
        private fun normalizationSequences(owner: NormalizationOwner, live: Boolean): List<Long> = helper.readableDatabase.rawQuery("""SELECT sequence,length(record)
            FROM save_normalization_workspace WHERE (artifact_id=? OR commit_id=? OR task_id=?) ${if (live) "AND lifecycle!='CLEANED'" else ""}
            ORDER BY sequence DESC LIMIT ${if (live) 2 else 1}""", arrayOf(owner.artifactId, owner.commitId, owner.taskId)).use { c -> buildList {
                while (c.moveToNext()) { if (c.getLong(1) !in 8..NormalizationWorkspaceCodec.MAX_BYTES.toLong()) throw NormalizationRecovery(); add(c.getLong(0)) }
            } }
        private fun normalizationRow(sequence: Long): NormalizationWorkspace = helper.readableDatabase.rawQuery("""SELECT record,normalization_id,task_id,artifact_id,commit_id,revision,lifecycle,disposition,raw_size,raw_sha,source_sha,output_size,output_sha,proof_sha
            FROM save_normalization_workspace WHERE sequence=? AND length(record) BETWEEN 8 AND 2048
            AND length(normalization_id)=36 AND length(task_id) BETWEEN 1 AND 128 AND length(artifact_id)=36 AND length(commit_id) BETWEEN 1 AND 128
            AND length(lifecycle) BETWEEN 1 AND 32 AND length(disposition) BETWEEN 1 AND 32
            AND length(raw_sha)=64 AND length(source_sha)=64 AND (output_sha IS NULL OR length(output_sha)=64) AND (proof_sha IS NULL OR length(proof_sha)=64)""", arrayOf(sequence.toString())).use { c ->
            if (!c.moveToFirst()) throw NormalizationRecovery()
            val row = NormalizationWorkspaceCodec.decode(c.getBlob(0))
            if (row.key.normalizationId != c.getString(1) || row.key.owner != NormalizationOwner(c.getString(2), c.getString(3), c.getString(4)) || row.revision != c.getLong(5) || row.lifecycle.name != c.getString(6) || row.disposition.name != c.getString(7) ||
                row.raw != NormalizationFingerprint(c.getLong(8), c.getString(9)) || row.sourceTransferSha256 != c.getString(10) ||
                row.output != (if (c.isNull(11)) null else NormalizationFingerprint(c.getLong(11), c.getString(12))) || row.proofSha256 != (if (c.isNull(13)) null else c.getString(13))) throw NormalizationRecovery()
            row
        }
        private fun normalizationValues(row: NormalizationWorkspace) = ContentValues().apply {
            put("normalization_id", row.key.normalizationId); put("task_id", row.key.owner.taskId); put("artifact_id", row.key.owner.artifactId); put("commit_id", row.key.owner.commitId)
            put("revision", row.revision); put("lifecycle", row.lifecycle.name); put("disposition", row.disposition.name)
            put("raw_size", row.raw.size); put("raw_sha", row.raw.sha256); put("source_sha", row.sourceTransferSha256)
            if (row.output == null) { putNull("output_size"); putNull("output_sha"); putNull("proof_sha") }
            else { put("output_size", row.output.size); put("output_sha", row.output.sha256); put("proof_sha", row.proofSha256) }
            put("record", NormalizationWorkspaceCodec.encode(row))
        }
    }
    private class Database(context: Context, private val file: File) : SQLiteOpenHelper(context, file.absolutePath, null, 13,
        DatabaseErrorHandler { throw SaveFailure(SaveError.JOURNAL_UNAVAILABLE) }) {
        override fun onConfigure(db: SQLiteDatabase) {
            // Legacy parent-table migration requires this before the version transaction.
            db.setForeignKeyConstraintsEnabled(db.version !in 1..3)
            db.rawQuery("PRAGMA journal_mode=DELETE", null).use { it.moveToFirst() }
            db.execSQL("PRAGMA synchronous=FULL")
        }
        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL("""CREATE TABLE save_tasks(task_id TEXT PRIMARY KEY NOT NULL,idempotency_key TEXT UNIQUE NOT NULL,
                revision INTEGER NOT NULL,state TEXT NOT NULL,commit_id TEXT UNIQUE NOT NULL,record BLOB NOT NULL)""")
            db.execSQL("""CREATE TABLE save_owned(commit_id TEXT PRIMARY KEY NOT NULL REFERENCES save_tasks(commit_id),
                task_id TEXT UNIQUE NOT NULL REFERENCES save_tasks(task_id),artifact_id TEXT UNIQUE NOT NULL,
                media_id TEXT UNIQUE NOT NULL,state TEXT NOT NULL,evidence BLOB)""")
            db.execSQL("""CREATE TABLE save_media(media_id TEXT PRIMARY KEY NOT NULL,commit_id TEXT UNIQUE NOT NULL REFERENCES save_owned(commit_id),
                artifact_id TEXT UNIQUE NOT NULL,size_bytes INTEGER NOT NULL CHECK(size_bytes>0),sha256 TEXT NOT NULL,
                visible INTEGER NOT NULL DEFAULT 0 CHECK(visible IN (0,1)))""")
            LibrarySchema.create(db)
            ExportSchema.create(db)
            RecordedSegmentSchema.create(db)
            EditSchema.create(db)
            EditSchema.migrateLibrary(db)
            OrdinaryDestinationSchema.create(db)
            FolderDestinationSchema.migrate(db)
            DirectoryBatchSchema.create(db)
            NormalizationWorkspaceSchema.create(db)
            createTaskUiTables(db)
            createLibraryIncompleteTable(db)
            createTaskSourcePageTable(db)
            createTaskTimestampTable(db)
        }
        override fun onOpen(db: SQLiteDatabase) {
            db.setForeignKeyConstraintsEnabled(true)
            db.rawQuery("PRAGMA foreign_keys", null).use { check(it.moveToFirst() && it.getInt(0) == 1) }
            EditSchema.requireForeignKeysValid(db)
            db.rawQuery("PRAGMA quick_check(1)", null).use { c ->
                if (!c.moveToFirst() || c.getString(0) != "ok") throw SaveFailure(SaveError.JOURNAL_UNAVAILABLE)
            }
            if (!db.isReadOnly) {
                createTaskTimestampTable(db)
            }
        }
        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
            if (oldVersion !in 1..12 || newVersion != 13) throw SaveFailure(SaveError.JOURNAL_UNAVAILABLE)
            // SQLiteOpenHelper rolls DDL, every backfilled row and user_version back together on failure.
            try {
                if (oldVersion == 1) {
                    LibrarySchema.create(db)
                    LibrarySchema.backfill(db, System.currentTimeMillis(), OrdinaryMediaFiles(File(file.parentFile, "media"), {}))
                }
                if (oldVersion < 3) ExportSchema.create(db)
                if (oldVersion < 5) RecordedSegmentSchema.create(db)
                if (oldVersion < 4) {
                    EditSchema.create(db)
                    EditSchema.migrateLibrary(db)
                } else if (oldVersion == 4) EditSchema.migrateRecordedSources(db)
                if (oldVersion < 6) OrdinaryDestinationSchema.create(db)
                if(oldVersion<7)FolderDestinationSchema.migrate(db)
                if (oldVersion < 8) DirectoryBatchSchema.create(db)
                if (oldVersion < 9) NormalizationWorkspaceSchema.create(db)
                if (oldVersion in 2..9) LibrarySchema.createVaultMoveDisposition(db)
                if (oldVersion in 3..10) {
                    db.execSQL("""ALTER TABLE library_export_target ADD COLUMN file_name TEXT
                        CHECK(file_name IS NULL OR length(CAST(file_name AS BLOB)) BETWEEN 1 AND 512)""")
                }
                if (oldVersion < 11) createTaskUiTables(db)
                if (oldVersion < 12) createLibraryIncompleteTable(db)
                if (oldVersion < 13) createTaskSourcePageTable(db)
                createTaskTimestampTable(db)
                EditSchema.requireForeignKeysValid(db)
            }
            catch (_: Exception) { throw SaveFailure(SaveError.JOURNAL_UNAVAILABLE) }
        }
        private fun createTaskUiTables(db: SQLiteDatabase) {
            db.execSQL("""CREATE TABLE IF NOT EXISTS save_task_hidden(
                task_id TEXT PRIMARY KEY NOT NULL REFERENCES save_tasks(task_id),
                hidden_at INTEGER NOT NULL)""")
            db.execSQL("""CREATE TABLE IF NOT EXISTS save_task_metadata(
                task_id TEXT PRIMARY KEY NOT NULL REFERENCES save_tasks(task_id),
                display_title TEXT NOT NULL CHECK(length(CAST(display_title AS BLOB)) BETWEEN 1 AND 512))""")
        }
        private fun createLibraryIncompleteTable(db: SQLiteDatabase) {
            db.execSQL("""CREATE TABLE IF NOT EXISTS library_item_incomplete(
                item_id TEXT PRIMARY KEY NOT NULL REFERENCES library_item(item_id),
                failed_task_id TEXT,
                created_at INTEGER NOT NULL)""")
        }
        private fun createTaskSourcePageTable(db: SQLiteDatabase) {
            db.execSQL("""CREATE TABLE IF NOT EXISTS save_task_source_page(
                task_id TEXT PRIMARY KEY NOT NULL REFERENCES save_tasks(task_id),
                page_url TEXT NOT NULL CHECK(length(CAST(page_url AS BLOB)) BETWEEN 1 AND 2048))""")
        }
        private fun createTaskTimestampTable(db: SQLiteDatabase) {
            db.execSQL("""CREATE TABLE IF NOT EXISTS save_task_created_at(
                task_id TEXT PRIMARY KEY NOT NULL REFERENCES save_tasks(task_id),
                created_at INTEGER NOT NULL)""")
        }
        override fun onDowngrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) { throw SaveFailure(SaveError.JOURNAL_UNAVAILABLE) }
    }
    private object AndroidFileOps : DurableFileOps {
        override fun syncDirectory(directory: File) {
            val fd = Os.open(directory.absolutePath, OsConstants.O_RDONLY or OsConstants.O_CLOEXEC, 0)
            try {
                if (!OsConstants.S_ISDIR(Os.fstat(fd).st_mode)) throw SaveFailure(SaveError.STORAGE_FAILURE)
                Os.fsync(fd)
            } finally { Os.close(fd) }
        }
        override fun promoteNoReplace(source: File, destination: File) {
            // The storage lifetime FileChannel lock excludes every cooperating process/instance.
            // Android private directories exclude other UIDs; generated names exclude server control.
            if (Files.exists(destination.toPath(), LinkOption.NOFOLLOW_LINKS)) throw SaveFailure(SaveError.COMMIT_MISMATCH)
            if (Os.stat(source.parentFile!!.absolutePath).st_dev != Os.stat(destination.parentFile!!.absolutePath).st_dev)
                throw SaveFailure(SaveError.STORAGE_FAILURE)
            Os.rename(source.absolutePath, destination.absolutePath)
        }
        override fun replaceOwnedStaging(source: File, destination: File) {
            Files.move(source.toPath(), destination.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        }
    }
}
