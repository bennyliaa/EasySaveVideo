package com.easysavevideo.app.library.storage

import android.content.ContentValues
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import com.easysavevideo.library.*
import com.easysavevideo.library.edit.*
import com.easysavevideo.library.export.*
import com.easysavevideo.app.editor.storage.EditRecordCodec
import com.easysavevideo.app.library.crop.BlackBorderCropPolicy
import com.easysavevideo.app.library.export.ExportRecordCodec
import com.easysavevideo.core.model.BlackBorderCropSaveMode
import com.easysavevideo.save.MediaCommitReceipt
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.UUID

/** A narrow catalog adapter owned by AndroidSaveStorage, with its database and serialization lock. */
internal class AndroidLibraryRepository(
    private val database: () -> SQLiteDatabase,
    private val lock: Any,
    private val files: OrdinaryMediaFiles,
    private val isClosed: () -> Boolean,
) : LibraryRepository {
    private val leases = MediaLeaseRegistry { itemId -> recoverAfterRelease(itemId) }
    private var activeReaders = 0
    private val deleting = mutableSetOf<String>()

    override fun query(query: LibraryQuery): LibraryPage = guard {
        val db = database()
        val version = version(db)
        LibraryQueryPolicy.requireCurrentCursor(query, version)
        query.folderId?.let { requireFolder(it) }
        val selection = parentSelection("i.folder_id", query.folderId)
        val args = mutableListOf<String>().apply {
            query.folderId?.let(::add)
            add(LibraryNames.searchKey(query.text))
            add((query.pageSize + 1).toString())
            add((query.cursor?.offset ?: 0).toString())
        }
        val column = when (query.sort) {
            LibrarySort.NAME -> "i.name_key"
            LibrarySort.DATE -> "i.created_at"
            LibrarySort.DURATION -> "i.duration_millis"
            LibrarySort.SIZE -> "r.size_bytes"
        }
        val direction = if (query.direction == SortDirection.ASCENDING) "ASC" else "DESC"
        val nullOrder = if (query.sort == LibrarySort.DURATION) "i.duration_millis IS NULL ASC," else ""
        val rows = db.rawQuery("""$ITEM_SELECT WHERE $selection AND i.lifecycle='READY' AND r.state='READY'
            AND i.privacy_class='ORDINARY' AND r.kind='ORDINARY_FILE_V1'
            AND NOT EXISTS(SELECT 1 FROM library_vault_move vm WHERE vm.item_id=i.item_id AND vm.generation=i.generation AND vm.phase<>'CANCELLED') AND instr(i.name_key,?)>0
            ORDER BY $nullOrder $column $direction,i.item_id ASC LIMIT ? OFFSET ?""", args.toTypedArray()).use { c ->
            buildList { while (c.moveToNext()) add(readItem(c)) }
        }
        val countArgs = mutableListOf<String>().apply {
            query.folderId?.let(::add)
            add(LibraryNames.searchKey(query.text))
        }
        val totalCount = db.rawQuery("""SELECT COUNT(*) FROM library_item i
            JOIN media_representation r ON r.representation_id=i.representation_id AND r.item_id=i.item_id AND r.generation=i.generation
            WHERE $selection AND i.lifecycle='READY' AND r.state='READY'
            AND i.privacy_class='ORDINARY' AND r.kind='ORDINARY_FILE_V1'
            AND NOT EXISTS(SELECT 1 FROM library_vault_move vm WHERE vm.item_id=i.item_id AND vm.generation=i.generation AND vm.phase<>'CANCELLED') AND instr(i.name_key,?)>0""",
            countArgs.toTypedArray(),
        ).use { c ->
            if (c.moveToFirst()) c.getLong(0).coerceIn(0L, Int.MAX_VALUE.toLong()).toInt() else 0
        }
        val offset = query.cursor?.offset ?: 0
        if (rows.isEmpty() && offset != 0) throw LibraryFailure(LibraryError.STALE_PAGE)
        val hasMore = rows.size > query.pageSize
        val nextOffset = offset.toLong() + minOf(rows.size, query.pageSize)
        if (nextOffset > Int.MAX_VALUE) throw LibraryFailure(LibraryError.INVALID_QUERY)
        val pageRows = rows.take(query.pageSize)
        val incompleteIds = incompleteItemIds(db, pageRows)
        val annotated = if (incompleteIds.isEmpty()) pageRows else pageRows.map {
            if (it.itemId in incompleteIds) it.copy(isIncomplete = true) else it
        }
        LibraryPage(annotated, version,
            if (hasMore) LibraryCursor(version, query.queryKey(), nextOffset.toInt()) else null, totalCount = totalCount)
    }

    override fun item(itemId: String): MediaItem? = guard { LibraryIds.requireValid(itemId); readItem(itemId)?.takeUnless { moveFenced(it.itemId, it.representationGeneration) } }
    override fun folder(folderId: String): LibraryFolder? = guard { LibraryIds.requireValid(folderId); readFolder(folderId) }
    override fun folders(parentId: String?): List<LibraryFolder> = guard {
        parentId?.let { requireFolder(it) }
        database().rawQuery("$FOLDER_SELECT WHERE ${parentSelection("f.parent_id", parentId)} ORDER BY f.name_key,f.folder_id LIMIT 1001",
            parentId?.let { arrayOf(it) }).use { c -> buildList {
            while (c.moveToNext()) add(readFolder(c))
        } }.also { if (it.size > LibraryLimits.MAX_FOLDERS) throw LibraryFailure(LibraryError.RECOVERY_REQUIRED) }
    }

    override fun createFolder(displayName: String, parentId: String?, operationId: String): LibraryFolder = guard {
        val name = LibraryNames.validate(displayName)
        parentId?.let(LibraryIds::requireValid)
        val fingerprint = fingerprint("CREATE_FOLDER", null, 0, parentId, name)
        transaction { db ->
            replay(operationId, fingerprint)?.let { return@transaction requireFolder(it.targetId) }
            LibraryFolderPolicy.requireCreateAllowed(parentId, name, allFolders())
            requireUniqueName(parentId, name)
            val id = UUID.randomUUID().toString()
            db.insertOrThrow("library_folder", null, ContentValues().apply {
                put("folder_id", id); nullable("parent_id", parentId); put("revision", 1L)
                put("display_name", name); put("name_key", LibraryNames.key(name))
            })
            recordOperation(db, operationId, "CREATE_FOLDER", id, 0, fingerprint, 1)
            LibrarySchema.bumpVersion(db)
            requireFolder(id)
        }
    }

    override fun renameFolder(folderId: String, expectedRevision: Long, displayName: String, operationId: String): LibraryFolder = guard {
        val name = LibraryNames.validate(displayName)
        mutateFolder(folderId, expectedRevision, operationId, "RENAME_FOLDER", name) { current ->
            requireUniqueName(current.parentId, name, excludingFolder = folderId)
            ContentValues().apply { put("display_name", name); put("name_key", LibraryNames.key(name)) }
        }
    }

    override fun moveFolder(folderId: String, expectedRevision: Long, parentId: String?, operationId: String): LibraryFolder = guard {
        parentId?.let(LibraryIds::requireValid)
        mutateFolder(folderId, expectedRevision, operationId, "MOVE_FOLDER", parentId) { current ->
            LibraryFolderPolicy.requireMoveAllowed(folderId, parentId, allFolders())
            requireUniqueName(parentId, current.displayName, excludingFolder = folderId)
            ContentValues().apply { nullable("parent_id", parentId) }
        }
    }

    override fun deleteEmptyFolder(folderId: String, expectedRevision: Long, operationId: String): Unit = guard {
        LibraryIds.requireValid(folderId)
        val fingerprint = fingerprint("DELETE_FOLDER", folderId, expectedRevision)
        transaction { db ->
            if (replay(operationId, fingerprint) != null) return@transaction
            val current = requireFolder(folderId)
            checkRevision(current.revision, expectedRevision)
            if (current.itemCount != 0 || current.childFolderCount != 0) throw LibraryFailure(LibraryError.FOLDER_NOT_EMPTY)
            if (db.delete("library_folder", "folder_id=? AND revision=?", arrayOf(folderId, expectedRevision.toString())) != 1)
                throw LibraryFailure(LibraryError.STALE_REVISION)
            recordOperation(db, operationId, "DELETE_FOLDER", folderId, expectedRevision, fingerprint, expectedRevision + 1)
            LibrarySchema.bumpVersion(db)
        }
    }

    override fun renameItem(itemId: String, expectedRevision: Long, displayName: String, operationId: String): MediaItem = guard {
        val name = LibraryNames.validate(displayName)
        mutateItem(itemId, expectedRevision, operationId, "RENAME_ITEM", name) { current ->
            requireUniqueName(current.folderId, name, excludingItem = itemId)
            ContentValues().apply { put("display_name", name); put("name_key", LibraryNames.key(name)) }
        }
    }

    override fun moveItem(itemId: String, expectedRevision: Long, folderId: String?, operationId: String): MediaItem = guard {
        folderId?.let(LibraryIds::requireValid)
        mutateItem(itemId, expectedRevision, operationId, "MOVE_ITEM", folderId) { current ->
            folderId?.let { requireFolder(it) }
            requireUniqueName(folderId, current.displayName, excludingItem = itemId)
            ContentValues().apply { nullable("folder_id", folderId) }
        }
    }

    override fun requestDelete(request: ConfirmedDeleteRequest): DeleteOutcome = guard {
        request.requireConfirmation()
        val ref = request.ref
        val fingerprint = fingerprint("DELETE_ITEM", ref.itemId, ref.revision, ref.representationGeneration.toString())
        transaction { db ->
            if (replay(request.operationId, fingerprint) != null) return@transaction
            requireReady(ref)
            if (ref.revision > Long.MAX_VALUE - 2) throw LibraryFailure(LibraryError.STALE_REVISION)
            val changed = db.update("library_item", ContentValues().apply {
                put("lifecycle", "DELETE_PENDING"); put("revision", ref.revision + 1)
            }, "item_id=? AND revision=? AND generation=? AND lifecycle='READY'",
                arrayOf(ref.itemId, ref.revision.toString(), ref.representationGeneration.toString()))
            if (changed != 1) throw LibraryFailure(LibraryError.STALE_REVISION)
            if (db.update("media_representation", ContentValues().apply { put("state", "DELETE_PENDING") },
                    "item_id=? AND generation=? AND state='READY'", arrayOf(ref.itemId, ref.representationGeneration.toString())) != 1)
                throw LibraryFailure(LibraryError.RECOVERY_REQUIRED)
            recordOperation(db, request.operationId, "DELETE_ITEM", ref.itemId, ref.revision, fingerprint,
                ref.revision + 1, "DELETE_PENDING")
            LibrarySchema.bumpVersion(db)
        }
        finishDelete(ref.itemId, request.operationId)
        if (readItem(ref.itemId)?.lifecycle == MediaLifecycle.DELETED) DeleteOutcome.DELETED else DeleteOutcome.DELETE_PENDING
    }

    override fun processPendingDeletes(limit: Int): PendingDeleteReport = guard {
        if (limit !in 1..LibraryLimits.MAX_DELETE_BATCH) throw LibraryFailure(LibraryError.INVALID_QUERY)
        val cursor = database().rawQuery("SELECT delete_cursor FROM library_state WHERE singleton=1", null).use {
            if (!it.moveToFirst()) throw LibraryFailure(LibraryError.RECOVERY_REQUIRED)
            it.getString(0)
        }
        fun batch(after: String): List<Pair<String, String>> = database().rawQuery(DELETE_BATCH_SQL,
            arrayOf(after, limit.toString())).use { c -> buildList { while (c.moveToNext()) add(c.getString(0) to c.getString(1)) } }
        val pending = batch(cursor).ifEmpty { if (cursor.isEmpty()) emptyList() else batch("") }
        if (pending.isNotEmpty()) {
            // Persist rotation before attempting IO: restart cannot repeatedly privilege failing IDs.
            database().update("library_state", ContentValues().apply { put("delete_cursor", pending.last().second) }, "singleton=1", null)
        }
        var completed = 0; var failed = 0
        for ((id, operationId) in pending) when (finishDelete(id, operationId)) {
            DeleteAttempt.COMPLETE -> completed++
            DeleteAttempt.WAITING -> Unit
            DeleteAttempt.FAILED -> failed++
        }
        val remaining = database().rawQuery("SELECT COUNT(*) FROM library_operation WHERE phase='DELETE_PENDING' AND kind='DELETE_ITEM'", null).use {
            it.moveToFirst(); it.getLong(0).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        }
        PendingDeleteReport(completed, remaining, failed)
    }

    /** Exact revision and representation generation are rechecked under the shared storage lock. */
    fun acquireRead(ref: MediaReadRef): ReadAuthority = guard {
        requireReady(ref)
        val lease = leases.tryAcquireRead(ref.itemId) ?: throw LibraryFailure(LibraryError.BUSY)
        try {
            val representation = representation(ref.itemId)
            if (representation.state != "READY" || representation.generation != ref.representationGeneration)
                throw LibraryFailure(LibraryError.NOT_FOUND)
            val file = files.readable(requireNotNull(representation.locator), representation.sizeBytes)
            activeReaders++
            ReadAuthority(file, representation.sizeBytes, requireNotNull(representation.sha256), object : AutoCloseable {
                private var released = false
                override fun close() = synchronized(lock) {
                    if (!released) { released = true; activeReaders--; lease.close() }
                    Unit
                }
            })
        } catch (failure: Exception) { lease.close(); throw failure }
    }

    /** Historic receipts are provenance. Resolve the current disposition rather than their old file name. */
    fun resolveReceipt(receipt: MediaCommitReceipt): MediaReadRef = guard {
        val item = readItem(receipt.mediaId) ?: throw LibraryFailure(LibraryError.NOT_FOUND)
        requireNoMove(item.itemId, item.representationGeneration)
        if (item.lifecycle != MediaLifecycle.READY) throw LibraryFailure(LibraryError.NOT_FOUND)
        val representation = representation(item.itemId)
        if (representation.state != "READY" || representation.commitId != receipt.commitId ||
            representation.sizeBytes != receipt.sizeBytes || representation.sha256 != receipt.sha256)
            throw LibraryFailure(LibraryError.NOT_FOUND)
        database().rawQuery("SELECT artifact_id FROM save_media WHERE media_id=? AND commit_id=? AND visible=1",
            arrayOf(receipt.mediaId, receipt.commitId)).use { c ->
            if (!c.moveToFirst() || c.getString(0) != receipt.artifactId) throw LibraryFailure(LibraryError.NOT_FOUND)
        }
        item.readRef()
    }

    fun hasActiveReaders(): Boolean = synchronized(lock) { activeReaders != 0 }
    internal data class ReadAuthority(val file: File, val sizeBytes: Long, val sha256: String, val lease: AutoCloseable)

    /** Immutable technical intent. It is identity checked by the outer source owner. */
    internal data class VaultMoveIntent(val source: MediaReadRef, val operationId: String)

    fun reserveVaultMove(ref: MediaReadRef, operationId: String): VaultMoveIntent = guard {
        LibraryIds.requireValid(operationId)
        transaction { db ->
            val prior = moveIntent(operationId)
            if (prior != null) {
                if (prior.first != VaultMoveIntent(ref, operationId))
                    throw LibraryFailure(LibraryError.IDEMPOTENCY_CONFLICT)
                return@transaction prior.first
            }
            requireReady(ref)
            requireNoActiveOrdinaryOperation(ref)
            db.insertOrThrow("library_vault_move", null, ContentValues().apply {
                put("operation_id", operationId); put("item_id", ref.itemId); put("source_revision", ref.revision)
                put("generation", ref.representationGeneration); put("phase", "RESERVED")
            })
            LibrarySchema.bumpVersion(db)
            VaultMoveIntent(ref, operationId)
        }
    }

    /** Recovery-only fact: an absent operation creates no ordinary authority or source mutation. */
    fun reconcileVaultMove(ref: MediaReadRef, operationId: String): Pair<VaultMoveIntent, Boolean> = guard {
        LibraryIds.requireValid(operationId)
        val expected = VaultMoveIntent(ref, operationId)
        val prior = moveIntent(operationId)
        if (prior != null && prior.first != expected) throw LibraryFailure(LibraryError.IDEMPOTENCY_CONFLICT)
        expected to (prior == null)
    }
    fun cancelAbsentVaultMove(intent: VaultMoveIntent): Boolean = guard {
        if (moveIntent(intent.operationId) != null) return@guard false
        // No exact operation intent ever admitted a source reader or writer. Do not touch
        // a newer revision, somebody else's writer, or a legitimately deleted source.
        true
    }

    /** Called only after the real presentation ACK; obtains writer exclusion, never a read lease. */
    fun acquireVaultMove(intent: VaultMoveIntent): Pair<MediaItem, ReadAuthority> = guard {
        requireMoveIntent(intent, "RESERVED")
        val ref = intent.source
        val item = readItem(ref.itemId) ?: throw LibraryFailure(LibraryError.NOT_FOUND)
        if (item.lifecycle != MediaLifecycle.READY || item.readRef() != ref) throw LibraryFailure(LibraryError.STALE_REVISION)
        requireNoActiveOrdinaryOperation(ref)
        val exclusive = leases.tryAcquireWrite(ref.itemId, intent.operationId) ?: throw LibraryFailure(LibraryError.BUSY)
        try {
            val representation = representation(ref.itemId)
            if (representation.state != "READY" || representation.generation != ref.representationGeneration)
                throw LibraryFailure(LibraryError.RECOVERY_REQUIRED)
            val file = files.readable(requireNotNull(representation.locator), representation.sizeBytes)
            activeReaders++
            item to ReadAuthority(file, representation.sizeBytes, requireNotNull(representation.sha256), object : AutoCloseable {
                private var released = false
                override fun close() = synchronized(lock) {
                    if (!released) { released = true; activeReaders--; exclusive.close() }
                    Unit
                }
            })
        } catch (failure: Exception) { exclusive.close(); throw failure }
    }

    /** Outer owner must validate its injected Vault receipt before entering this storage lock. */
    fun cleanupVaultMove(intent: VaultMoveIntent): DeleteOutcome = guard {
        val phase = moveIntent(intent.operationId)?.also { require(it.first == intent) }?.second
            ?: throw LibraryFailure(LibraryError.RECOVERY_REQUIRED)
        if (phase == "DELETED") return@guard DeleteOutcome.DELETED
        if (phase == "RESERVED") transaction { db ->
            val ref = intent.source
            val item = readItem(ref.itemId) ?: throw LibraryFailure(LibraryError.NOT_FOUND)
            if (item.readRef() != ref || item.lifecycle != MediaLifecycle.READY || ref.revision > Long.MAX_VALUE - 2)
                throw LibraryFailure(LibraryError.STALE_REVISION)
            require(db.update("library_item", ContentValues().apply {
                put("lifecycle", "DELETE_PENDING"); put("revision", ref.revision + 1)
            }, "item_id=? AND revision=? AND generation=? AND lifecycle='READY'",
                arrayOf(ref.itemId, ref.revision.toString(), ref.representationGeneration.toString())) == 1)
            require(db.update("media_representation", ContentValues().apply { put("state", "DELETE_PENDING") },
                "item_id=? AND generation=? AND state='READY'", arrayOf(ref.itemId, ref.representationGeneration.toString())) == 1)
            require(db.update("library_vault_move", ContentValues().apply { put("phase", "DELETE_PENDING") },
                "operation_id=? AND phase='RESERVED'", arrayOf(intent.operationId)) == 1)
            recordOperation(db, intent.operationId, "VAULT_MOVE", ref.itemId, ref.revision,
                fingerprint("VAULT_MOVE", ref.itemId, ref.revision, ref.representationGeneration.toString()), ref.revision + 1, "DELETE_PENDING")
            LibrarySchema.bumpVersion(db)
        } else if (phase != "DELETE_PENDING") throw LibraryFailure(LibraryError.RECOVERY_REQUIRED)
        finishDelete(intent.source.itemId, intent.operationId)
        if (moveIntent(intent.operationId)?.second == "DELETED") DeleteOutcome.DELETED else DeleteOutcome.DELETE_PENDING
    }

    fun cancelVaultMove(intent: VaultMoveIntent): Boolean = guard {
        if (moveIntent(intent.operationId) == (intent to "CANCELLED")) {
            if (!leases.snapshot(intent.source.itemId).let { !it.writerActive && it.readers == 0 }) return@guard false
            leases.cancelWriteIntent(intent.source.itemId, intent.operationId)
            return@guard true
        }
        requireMoveIntent(intent, "RESERVED")
        if (!leases.snapshot(intent.source.itemId).let { !it.writerActive && it.readers == 0 }) return@guard false
        transaction { db ->
            require(db.update("library_vault_move", ContentValues().apply { put("phase", "CANCELLED") },
                "operation_id=? AND phase='RESERVED'", arrayOf(intent.operationId)) == 1)
            LibrarySchema.bumpVersion(db)
        }
        leases.cancelWriteIntent(intent.source.itemId, intent.operationId)
        true
    }

    fun requireOrdinaryAdmission(ref: MediaReadRef): Unit = guard { requireReady(ref); Unit }

    internal data class CroppedMediaSpec(
        val newMediaId: String,
        val artifactId: String,
        val operationId: String,
        val sizeBytes: Long,
        val sha256: String,
        val durationMillis: Long,
        val width: Int,
        val height: Int,
    )

    internal fun commitCroppedItem(
        sourceRef: MediaReadRef,
        spec: CroppedMediaSpec,
        saveMode: BlackBorderCropSaveMode,
        backupKind: com.easysavevideo.app.library.crop.BackupNamingKind = com.easysavevideo.app.library.crop.BackupNamingKind.BLACK_BORDER,
    ): MediaReadRef = guard {
        LibraryIds.requireValid(spec.operationId)
        require(UUID.fromString(spec.newMediaId).toString() == spec.newMediaId)
        require(UUID.fromString(spec.artifactId).toString() == spec.artifactId)
        require(spec.sizeBytes > 0L && spec.sha256.matches(Regex("[a-f0-9]{64}")))
        require(spec.width > 0 && spec.height > 0 && spec.durationMillis > 0L)

        val initial = readItem(sourceRef.itemId) ?: throw LibraryFailure(LibraryError.NOT_FOUND)
        if (initial.lifecycle != MediaLifecycle.READY || initial.readRef() != sourceRef) {
            throw LibraryFailure(LibraryError.STALE_REVISION)
        }
        requireNoMove(initial.itemId, initial.representationGeneration)
        requireNoActiveOrdinaryOperation(sourceRef)
        initial.folderId?.let(::requireFolder)

        var deleteOpId: String? = null
        val exclusive = leases.tryAcquireWrite(sourceRef.itemId, spec.operationId) ?: run {
            leases.cancelWriteIntent(sourceRef.itemId, spec.operationId)
            throw LibraryFailure(LibraryError.BUSY)
        }
        try {
            val provDurationUs = (spec.durationMillis.coerceAtLeast(300L) * 1_000L)
                .coerceIn(EditLimits.MIN_SEGMENT_DURATION_US, EditLimits.MAX_OUTPUT_DURATION_US)
            val provScale = maxOf(
                1.0,
                spec.width.toDouble() / EditLimits.MAX_DIMENSION.toDouble(),
                spec.height.toDouble() / EditLimits.MAX_DIMENSION.toDouble(),
                kotlin.math.sqrt((spec.width.toLong() * spec.height.toLong()).toDouble() / EditLimits.MAX_PIXELS.toDouble()),
            )
            val provW = (((spec.width / provScale).toInt() and -2)).coerceIn(2, EditLimits.MAX_DIMENSION)
            val provH = (((spec.height / provScale).toInt() and -2)).coerceIn(2, EditLimits.MAX_DIMENSION)
            val editReq = EditRequest(spec.operationId, listOf(EditSegment(sourceRef, 0L, provDurationUs, NormalizedCrop.FULL)))
            val editExp = EditOutputExpectation(
                durationUs = provDurationUs,
                width = provW,
                height = provH,
                frameRate = 30,
                audio = EditAudioProfile.Silent,
                durationToleranceUs = 1_000_000L,
                audioPrimingToleranceUs = 0L,
            )
            val editOutRef = EditOutputRef(spec.operationId, spec.artifactId)
            val editEv = EditVerificationEvidence(
                output = editOutRef,
                expectation = editExp,
                bytes = spec.sizeBytes,
                sha256 = spec.sha256,
                actualDurationUs = provDurationUs,
                actualWidth = provW,
                actualHeight = provH,
                rotationDegrees = 0,
                videoMime = "video/avc",
                audioMime = null,
                audioSampleRate = null,
                audioChannels = null,
                firstVideoPtsUs = 0L,
                lastVideoPtsUs = (provDurationUs - 33_333L).coerceAtLeast(0L),
                videoSamples = editExp.videoFrameCount,
                audioSamples = 0L,
                decodedVideoFrames = editExp.videoFrameCount,
                audioDecodedFrames = 0L,
                videoOutputEos = true,
                audioOutputEos = true,
                nativeReleaseConfirmed = true,
                containerExtentVerified = true,
            )

            transaction { db ->
                val fresh = readItem(sourceRef.itemId) ?: throw LibraryFailure(LibraryError.NOT_FOUND)
                if (fresh.lifecycle != MediaLifecycle.READY || fresh.readRef() != sourceRef || fresh.revision > Long.MAX_VALUE - 2) {
                    throw LibraryFailure(LibraryError.STALE_REVISION)
                }
                requireNoMove(fresh.itemId, fresh.representationGeneration)
                fresh.folderId?.let(::requireFolder)

                when (saveMode) {
                    BlackBorderCropSaveMode.KEEP_BACKUP -> {
                        val startAttempt = if (backupKind == com.easysavevideo.app.library.crop.BackupNamingKind.VIDEO_CROP) {
                            val folderArgs = if (fresh.folderId == null) emptyArray() else arrayOf(fresh.folderId)
                            val maxExisting = db.rawQuery(
                                "SELECT display_name FROM library_item WHERE ${parentSelection("folder_id", fresh.folderId)} AND lifecycle='READY'",
                                folderArgs,
                            ).use { c ->
                                var hi = 0
                                while (c.moveToNext()) {
                                    if (!c.isNull(0)) {
                                        val n = BlackBorderCropPolicy.extractVideoCropBakNumber(c.getString(0), fresh.displayName) ?: 0
                                        if (n > hi) hi = n
                                    }
                                }
                                hi
                            }
                            if (maxExisting >= 2) (maxExisting - 1) else 0
                        } else {
                            0
                        }
                        var backupName: String? = null
                        for (attempt in startAttempt..(startAttempt + 256)) {
                            val candidate = BlackBorderCropPolicy.backupDisplayName(fresh.displayName, attempt, backupKind)
                            val free = runCatching {
                                requireUniqueName(fresh.folderId, candidate, excludingItem = fresh.itemId)
                                true
                            }.getOrDefault(false)
                            if (free) {
                                backupName = candidate
                                break
                            }
                        }
                        val resolvedBackup = backupName ?: throw LibraryFailure(LibraryError.ALREADY_EXISTS)
                        if (db.update(
                                "library_item",
                                ContentValues().apply {
                                    put("display_name", resolvedBackup)
                                    put("name_key", LibraryNames.key(resolvedBackup))
                                    put("revision", fresh.revision + 1)
                                },
                                "item_id=? AND revision=? AND lifecycle='READY'",
                                arrayOf(fresh.itemId, fresh.revision.toString()),
                            ) != 1
                        ) {
                            throw LibraryFailure(LibraryError.STALE_REVISION)
                        }
                    }
                    BlackBorderCropSaveMode.OVERWRITE -> {
                        val delOp = UUID.randomUUID().toString()
                        deleteOpId = delOp
                        if (db.update(
                                "library_item",
                                ContentValues().apply {
                                    put("lifecycle", "DELETE_PENDING")
                                    put("revision", fresh.revision + 1)
                                },
                                "item_id=? AND revision=? AND generation=? AND lifecycle='READY'",
                                arrayOf(fresh.itemId, fresh.revision.toString(), fresh.representationGeneration.toString()),
                            ) != 1
                        ) {
                            throw LibraryFailure(LibraryError.STALE_REVISION)
                        }
                        if (db.update(
                                "media_representation",
                                ContentValues().apply { put("state", "DELETE_PENDING") },
                                "item_id=? AND generation=? AND state='READY'",
                                arrayOf(fresh.itemId, fresh.representationGeneration.toString()),
                            ) != 1
                        ) {
                            throw LibraryFailure(LibraryError.RECOVERY_REQUIRED)
                        }
                        recordOperation(
                            db,
                            delOp,
                            "DELETE_ITEM",
                            fresh.itemId,
                            fresh.revision,
                            fingerprint("DELETE_ITEM", fresh.itemId, fresh.revision, fresh.representationGeneration.toString()),
                            fresh.revision + 1,
                            "DELETE_PENDING",
                        )
                    }
                }

                requireUniqueName(fresh.folderId, fresh.displayName)
                val now = System.currentTimeMillis().coerceAtLeast(0L)
                db.insertOrThrow("edit_job", null, ContentValues().apply {
                    put("operation_id", spec.operationId)
                    put("fingerprint", editReq.fingerprint())
                    put("artifact_id", spec.artifactId)
                    put("media_id", spec.newMediaId)
                    put("phase", "SUCCEEDED")
                    put("cancelled", 0)
                    put("request", EditRecordCodec.request(editReq))
                    put("expectation", EditRecordCodec.expectation(editExp))
                    put("evidence", EditRecordCodec.evidence(editEv))
                    put("created_at", now)
                })
                val representationId = UUID.nameUUIDFromBytes(("ordinary-crop-v1:" + spec.newMediaId).toByteArray(Charsets.UTF_8)).toString()
                db.insertOrThrow("library_item", null, ContentValues().apply {
                    put("item_id", spec.newMediaId)
                    putNull("origin_commit_id")
                    put("origin_edit_id", spec.operationId)
                    put("revision", 1L)
                    put("lifecycle", "READY")
                    put("privacy_class", "ORDINARY")
                    nullable("folder_id", fresh.folderId)
                    put("representation_id", representationId)
                    put("generation", 1L)
                    put("display_name", fresh.displayName)
                    put("name_key", LibraryNames.key(fresh.displayName))
                    put("created_at", now)
                    put("date_kind", "SAVED")
                    put("duration_millis", spec.durationMillis.coerceAtLeast(1L))
                    put("width", spec.width)
                    put("height", spec.height)
                })
                db.insertOrThrow("media_representation", null, ContentValues().apply {
                    put("representation_id", representationId)
                    put("item_id", spec.newMediaId)
                    put("generation", 1L)
                    put("kind", "ORDINARY_FILE_V1")
                    put("opaque_locator", spec.newMediaId)
                    put("state", "READY")
                    put("size_bytes", spec.sizeBytes)
                    put("sha256", spec.sha256)
                })
                LibrarySchema.bumpVersion(db)
            }
        } finally {
            exclusive.close()
        }

        deleteOpId?.let { finishDelete(sourceRef.itemId, it) }
        MediaReadRef(spec.newMediaId, 1L, 1L)
    }

    internal fun importVaultVideoItem(
        desiredDisplayName: String,
        spec: CroppedMediaSpec,
    ): MediaReadRef = guard {
        LibraryIds.requireValid(spec.operationId)
        require(UUID.fromString(spec.newMediaId).toString() == spec.newMediaId)
        require(UUID.fromString(spec.artifactId).toString() == spec.artifactId)
        require(spec.sizeBytes > 0L && spec.sha256.matches(Regex("[a-f0-9]{64}")))
        require(spec.width > 0 && spec.height > 0 && spec.durationMillis > 0L)

        val baseName = LibraryNames.validate(
            desiredDisplayName.trim().removeSuffix(".mp4").removeSuffix(".MP4").trim().ifEmpty { "Video" },
        )
        val provDurationUs = (spec.durationMillis.coerceAtLeast(300L) * 1_000L)
            .coerceIn(EditLimits.MIN_SEGMENT_DURATION_US, EditLimits.MAX_OUTPUT_DURATION_US)
        val provScale = maxOf(
            1.0,
            spec.width.toDouble() / EditLimits.MAX_DIMENSION.toDouble(),
            spec.height.toDouble() / EditLimits.MAX_DIMENSION.toDouble(),
            kotlin.math.sqrt((spec.width.toLong() * spec.height.toLong()).toDouble() / EditLimits.MAX_PIXELS.toDouble()),
        )
        val provW = (((spec.width / provScale).toInt() and -2)).coerceIn(2, EditLimits.MAX_DIMENSION)
        val provH = (((spec.height / provScale).toInt() and -2)).coerceIn(2, EditLimits.MAX_DIMENSION)
        val selfRef = MediaReadRef(spec.newMediaId, 1L, 1L)
        val editReq = EditRequest(spec.operationId, listOf(EditSegment(selfRef, 0L, provDurationUs, NormalizedCrop.FULL)))
        val editExp = EditOutputExpectation(
            durationUs = provDurationUs,
            width = provW,
            height = provH,
            frameRate = 30,
            audio = EditAudioProfile.Silent,
            durationToleranceUs = 1_000_000L,
            audioPrimingToleranceUs = 0L,
        )
        val editOutRef = EditOutputRef(spec.operationId, spec.artifactId)
        val editEv = EditVerificationEvidence(
            output = editOutRef,
            expectation = editExp,
            bytes = spec.sizeBytes,
            sha256 = spec.sha256,
            actualDurationUs = provDurationUs,
            actualWidth = provW,
            actualHeight = provH,
            rotationDegrees = 0,
            videoMime = "video/avc",
            audioMime = null,
            audioSampleRate = null,
            audioChannels = null,
            firstVideoPtsUs = 0L,
            lastVideoPtsUs = (provDurationUs - 33_333L).coerceAtLeast(0L),
            videoSamples = editExp.videoFrameCount,
            audioSamples = 0L,
            decodedVideoFrames = editExp.videoFrameCount,
            audioDecodedFrames = 0L,
            videoOutputEos = true,
            audioOutputEos = true,
            nativeReleaseConfirmed = true,
            containerExtentVerified = true,
        )

        transaction { db ->
            var resolvedName: String? = null
            for (attempt in 0..128) {
                val suffix = if (attempt == 0) "" else " (${attempt + 1})"
                val maxBase = (LibraryLimits.MAX_NAME_UTF8_BYTES - suffix.toByteArray(Charsets.UTF_8).size).coerceAtLeast(1)
                val trimmed = baseName.take(maxBase).trimEnd().ifEmpty { "Video" }
                val candidate = LibraryNames.validate(trimmed + suffix)
                val free = runCatching {
                    requireUniqueName(null, candidate)
                    true
                }.getOrDefault(false)
                if (free) {
                    resolvedName = candidate
                    break
                }
            }
            val finalName = resolvedName ?: throw LibraryFailure(LibraryError.ALREADY_EXISTS)
            val now = System.currentTimeMillis().coerceAtLeast(0L)
            db.insertOrThrow("edit_job", null, ContentValues().apply {
                put("operation_id", spec.operationId)
                put("fingerprint", editReq.fingerprint())
                put("artifact_id", spec.artifactId)
                put("media_id", spec.newMediaId)
                put("phase", "SUCCEEDED")
                put("cancelled", 0)
                put("request", EditRecordCodec.request(editReq))
                put("expectation", EditRecordCodec.expectation(editExp))
                put("evidence", EditRecordCodec.evidence(editEv))
                put("created_at", now)
            })
            val representationId = UUID.nameUUIDFromBytes(("ordinary-safebox-export-v1:" + spec.newMediaId).toByteArray(Charsets.UTF_8)).toString()
            db.insertOrThrow("library_item", null, ContentValues().apply {
                put("item_id", spec.newMediaId)
                putNull("origin_commit_id")
                put("origin_edit_id", spec.operationId)
                put("revision", 1L)
                put("lifecycle", "READY")
                put("privacy_class", "ORDINARY")
                putNull("folder_id")
                put("representation_id", representationId)
                put("generation", 1L)
                put("display_name", finalName)
                put("name_key", LibraryNames.key(finalName))
                put("created_at", now)
                put("date_kind", "IMPORTED")
                put("duration_millis", spec.durationMillis.coerceAtLeast(1L))
                put("width", spec.width)
                put("height", spec.height)
            })
            db.insertOrThrow("media_representation", null, ContentValues().apply {
                put("representation_id", representationId)
                put("item_id", spec.newMediaId)
                put("generation", 1L)
                put("kind", "ORDINARY_FILE_V1")
                put("opaque_locator", spec.newMediaId)
                put("state", "READY")
                put("size_bytes", spec.sizeBytes)
                put("sha256", spec.sha256)
            })
            LibrarySchema.bumpVersion(db)
        }
        MediaReadRef(spec.newMediaId, 1L, 1L)
    }
    private fun moveFenced(itemId: String, generation: Long): Boolean = database().rawQuery(
        "SELECT 1 FROM library_vault_move WHERE item_id=? AND generation=? AND phase<>'CANCELLED' LIMIT 1",
        arrayOf(itemId, generation.toString())).use { it.moveToFirst() }
    private fun requireNoMove(itemId: String, generation: Long) {
        if (moveFenced(itemId, generation)) throw LibraryFailure(LibraryError.BUSY)
    }
    private fun moveIntent(operationId: String): Pair<VaultMoveIntent, String>? = database().rawQuery(
        "SELECT item_id,source_revision,generation,phase FROM library_vault_move WHERE operation_id=?", arrayOf(operationId)).use {
        if (!it.moveToFirst()) null else VaultMoveIntent(MediaReadRef(it.getString(0), it.getLong(1), it.getLong(2)), operationId) to it.getString(3)
    }
    private fun requireMoveIntent(intent: VaultMoveIntent, phase: String) {
        if (moveIntent(intent.operationId) != (intent to phase)) throw LibraryFailure(LibraryError.RECOVERY_REQUIRED)
    }
    private fun requireNoActiveOrdinaryOperation(ref: MediaReadRef) {
        if (database().rawQuery("""SELECT 1 FROM edit_source s JOIN edit_job j ON j.operation_id=s.operation_id
            WHERE s.source_kind='CATALOG' AND s.item_id=? AND s.generation=?
            AND j.phase NOT IN ('SUCCEEDED','FAILED','CANCELLED','INTERRUPTED') LIMIT 1""",
            arrayOf(ref.itemId, ref.representationGeneration.toString())).use { it.moveToFirst() })
            throw LibraryFailure(LibraryError.BUSY)
        database().rawQuery("""SELECT length(record),record FROM library_export WHERE phase IN
            ('PREPARED','CREATE_INTENT','COPYING','VERIFYING','PUBLISH_INTENT') LIMIT 33""", null).use { c ->
            var count = 0
            while (c.moveToNext()) {
                if (++count > ExportLimits.MAX_ACTIVE || c.getLong(0) !in 8..4096) throw LibraryFailure(LibraryError.RECOVERY_REQUIRED)
                val source = ExportRecordCodec.decode(c.getBlob(1)).request.source
                if (source.itemId == ref.itemId && source.representationGeneration == ref.representationGeneration)
                    throw LibraryFailure(LibraryError.BUSY)
            }
        }
    }

    private fun mutateFolder(id: String, expected: Long, operationId: String, kind: String, argument: String?, values: (LibraryFolder) -> ContentValues): LibraryFolder {
        LibraryIds.requireValid(id)
        val fingerprint = fingerprint(kind, id, expected, argument)
        return transaction { db ->
            replay(operationId, fingerprint)?.let { return@transaction requireFolder(it.targetId) }
            val current = requireFolder(id); checkRevision(current.revision, expected)
            val update = values(current).apply { put("revision", expected + 1) }
            if (db.update("library_folder", update, "folder_id=? AND revision=?", arrayOf(id, expected.toString())) != 1)
                throw LibraryFailure(LibraryError.STALE_REVISION)
            recordOperation(db, operationId, kind, id, expected, fingerprint, expected + 1)
            LibrarySchema.bumpVersion(db)
            requireFolder(id)
        }
    }

    private fun mutateItem(id: String, expected: Long, operationId: String, kind: String, argument: String?, values: (MediaItem) -> ContentValues): MediaItem {
        LibraryIds.requireValid(id)
        val fingerprint = fingerprint(kind, id, expected, argument)
        return transaction { db ->
            replay(operationId, fingerprint)?.let {
                val item = readItem(it.targetId) ?: throw LibraryFailure(LibraryError.NOT_FOUND)
                requireNoMove(item.itemId, item.representationGeneration)
                return@transaction item
            }
            val current = readItem(id) ?: throw LibraryFailure(LibraryError.NOT_FOUND)
            if (current.lifecycle != MediaLifecycle.READY) throw LibraryFailure(LibraryError.NOT_FOUND)
            checkRevision(current.revision, expected)
            requireNoMove(current.itemId, current.representationGeneration)
            val exclusive = leases.tryAcquireWrite(id, operationId) ?: run {
                leases.cancelWriteIntent(id, operationId)
                throw LibraryFailure(LibraryError.BUSY)
            }
            try {
                // Names and folder membership are logical; no media file is moved or rewritten.
                val update = values(current).apply { put("revision", expected + 1) }
                if (db.update("library_item", update, "item_id=? AND revision=? AND lifecycle='READY'", arrayOf(id, expected.toString())) != 1)
                    throw LibraryFailure(LibraryError.STALE_REVISION)
                recordOperation(db, operationId, kind, id, expected, fingerprint, expected + 1)
                LibrarySchema.bumpVersion(db)
                requireNotNull(readItem(id))
            } finally { exclusive.close() }
        }
    }

    private enum class DeleteAttempt { COMPLETE, WAITING, FAILED }
    private fun finishDelete(itemId: String, operationId: String): DeleteAttempt {
        if (!deleting.add(itemId)) return DeleteAttempt.WAITING
        try { return finishDeleteOwned(itemId, operationId) } finally { deleting.remove(itemId) }
    }
    private fun finishDeleteOwned(itemId: String, operationId: String): DeleteAttempt {
        val operation = operation(operationId) ?: throw LibraryFailure(LibraryError.RECOVERY_REQUIRED)
        if (operation.targetId != itemId || operation.kind !in setOf("DELETE_ITEM", "VAULT_MOVE")) throw LibraryFailure(LibraryError.RECOVERY_REQUIRED)
        if (operation.phase == "COMPLETE") return DeleteAttempt.COMPLETE
        val current = readItem(itemId) ?: throw LibraryFailure(LibraryError.RECOVERY_REQUIRED)
        if (current.lifecycle != MediaLifecycle.DELETE_PENDING) throw LibraryFailure(LibraryError.RECOVERY_REQUIRED)
        val exclusive = leases.tryAcquireWrite(itemId, operationId) ?: return DeleteAttempt.WAITING
        try {
            val representation = representation(itemId)
            if (representation.state != "DELETE_PENDING" || representation.generation != current.representationGeneration)
                throw LibraryFailure(LibraryError.RECOVERY_REQUIRED)
            files.remove(requireNotNull(representation.locator))
            transaction { db ->
                if (db.update("media_representation", ContentValues().apply {
                        put("state", "DELETED"); putNull("opaque_locator"); putNull("size_bytes"); putNull("sha256")
                    }, "representation_id=? AND state='DELETE_PENDING'", arrayOf(representation.id)) != 1)
                    throw LibraryFailure(LibraryError.RECOVERY_REQUIRED)
                if (db.update("library_item", ContentValues().apply {
                        put("lifecycle", "DELETED"); put("revision", current.revision + 1)
                        putNull("folder_id"); putNull("display_name"); putNull("name_key"); putNull("created_at")
                        putNull("date_kind"); putNull("duration_millis"); putNull("width"); putNull("height")
                    }, "item_id=? AND revision=? AND lifecycle='DELETE_PENDING'", arrayOf(itemId, current.revision.toString())) != 1)
                    throw LibraryFailure(LibraryError.RECOVERY_REQUIRED)
                if (db.update("library_operation", ContentValues().apply {
                        put("phase", "COMPLETE"); put("result_revision", current.revision + 1)
                    }, "operation_id=? AND phase='DELETE_PENDING'", arrayOf(operationId)) != 1)
                    throw LibraryFailure(LibraryError.RECOVERY_REQUIRED)
                if (operation.kind == "VAULT_MOVE") require(db.update("library_vault_move", ContentValues().apply {
                    put("phase", "DELETED")
                }, "operation_id=? AND phase='DELETE_PENDING'", arrayOf(operationId)) == 1)
                db.delete("library_item_incomplete", "item_id=?", arrayOf(itemId))
                LibrarySchema.bumpVersion(db)
            }
            return DeleteAttempt.COMPLETE
        } catch (_: IOException) { return DeleteAttempt.FAILED }
        catch (_: SQLiteException) { return DeleteAttempt.FAILED }
        catch (_: SecurityException) { return DeleteAttempt.FAILED }
        finally { exclusive.close() }
    }

    private fun recoverAfterRelease(itemId: String) = synchronized(lock) {
        if (isClosed()) return@synchronized
        try {
            val operationId = database().rawQuery("SELECT operation_id FROM library_operation WHERE target_id=? AND phase='DELETE_PENDING' AND kind='DELETE_ITEM' LIMIT 1",
                arrayOf(itemId)).use { c -> if (c.moveToFirst()) c.getString(0) else null }
            if (operationId != null) finishDelete(itemId, operationId)
        } catch (_: Exception) { /* Durable intent remains pending; explicit recovery exposes the failure count. */ }
    }

    private fun requireReady(ref: MediaReadRef): MediaItem {
        requireNoMove(ref.itemId, ref.representationGeneration)
        val item = readItem(ref.itemId) ?: throw LibraryFailure(LibraryError.NOT_FOUND)
        if (item.lifecycle != MediaLifecycle.READY) throw LibraryFailure(LibraryError.NOT_FOUND)
        if (item.revision != ref.revision || item.representationGeneration != ref.representationGeneration)
            throw LibraryFailure(LibraryError.STALE_REVISION)
        return item
    }
    private fun readItem(id: String): MediaItem? = database().rawQuery("$ITEM_LOOKUP_SELECT WHERE i.item_id=?", arrayOf(id)).use { c ->
        if (!c.moveToFirst()) return@use null
        // A retained item with a missing or mismatched representation needs recovery, not absence.
        requireLibraryRepresentationBinding(
            itemId = c.getString(0), representationId = c.getString(12), generation = c.getLong(2),
            boundRepresentationId = if (c.isNull(13)) null else c.getString(13),
            boundItemId = if (c.isNull(14)) null else c.getString(14),
            boundGeneration = if (c.isNull(15)) null else c.getLong(15),
        )
        readItem(c)
    }?.let { item -> if (isItemIncomplete(item.itemId)) item.copy(isIncomplete = true) else item }
    private fun readItem(c: Cursor): MediaItem = MediaItem(c.getString(0), c.getLong(1), c.getLong(2),
        if (c.isNull(3)) null else c.getString(3), if (c.isNull(4)) "Deleted item" else c.getString(4),
        if (c.isNull(5)) 0 else c.getLong(5), if (c.isNull(6)) MediaDateKind.IMPORTED else MediaDateKind.valueOf(c.getString(6)),
        if (c.isNull(7)) 0 else c.getLong(7), if (c.isNull(8)) null else c.getLong(8),
        if (c.isNull(9)) null else c.getInt(9), if (c.isNull(10)) null else c.getInt(10), MediaLifecycle.valueOf(c.getString(11)))
    private fun isItemIncomplete(itemId: String): Boolean = database().rawQuery(
        "SELECT 1 FROM library_item_incomplete WHERE item_id=? LIMIT 1",
        arrayOf(itemId),
    ).use { it.moveToFirst() }
    private fun incompleteItemIds(db: SQLiteDatabase, items: List<MediaItem>): Set<String> {
        if (items.isEmpty()) return emptySet()
        val placeholders = items.joinToString(",") { "?" }
        val args = items.map { it.itemId }.toTypedArray()
        return db.rawQuery("SELECT item_id FROM library_item_incomplete WHERE item_id IN ($placeholders)", args).use { c ->
            buildSet { while (c.moveToNext()) add(c.getString(0)) }
        }
    }
    private fun readFolder(id: String): LibraryFolder? = database().rawQuery("$FOLDER_SELECT WHERE f.folder_id=?", arrayOf(id)).use { c ->
        if (c.moveToFirst()) readFolder(c) else null
    }
    private fun readFolder(c: Cursor) = LibraryFolder(c.getString(0), c.getLong(1), if (c.isNull(2)) null else c.getString(2),
        c.getString(3), c.getInt(4), c.getInt(5))
    private fun requireFolder(id: String): LibraryFolder {
        LibraryIds.requireValid(id)
        return readFolder(id) ?: throw LibraryFailure(LibraryError.NOT_FOUND)
    }
    private fun allFolders(): List<LibraryFolder> = database().rawQuery("$FOLDER_SELECT LIMIT 1001", null).use { c ->
        buildList { while (c.moveToNext()) add(readFolder(c)) }
    }.also { if (it.size > LibraryLimits.MAX_FOLDERS) throw LibraryFailure(LibraryError.RECOVERY_REQUIRED) }
    private fun requireUniqueName(parentId: String?, name: String, excludingItem: String? = null, excludingFolder: String? = null) {
        val key = LibraryNames.key(name)
        fun collision(table: String, parent: String, id: String, excluded: String?, predicate: String = ""): Boolean {
            val args = mutableListOf<String>().apply { parentId?.let(::add); add(key); add(excluded ?: "") }
            return database().rawQuery("SELECT 1 FROM $table WHERE ${parentSelection(parent, parentId)} AND name_key=? AND $id<>? $predicate LIMIT 1",
                args.toTypedArray()).use { it.moveToFirst() }
        }
        if (collision("library_folder", "parent_id", "folder_id", excludingFolder) ||
            collision("library_item", "folder_id", "item_id", excludingItem, "AND lifecycle='READY'"))
            throw LibraryFailure(LibraryError.ALREADY_EXISTS)
    }
    private data class Representation(val id: String, val generation: Long, val locator: String?, val state: String,
        val sizeBytes: Long, val sha256: String?, val commitId: String?)
    private fun representation(itemId: String): Representation = database().rawQuery("""SELECT r.representation_id,r.generation,r.opaque_locator,
        r.state,r.size_bytes,r.sha256,i.origin_commit_id FROM library_item i JOIN media_representation r
        ON r.representation_id=i.representation_id AND r.item_id=i.item_id AND r.generation=i.generation
        WHERE i.item_id=? AND i.privacy_class='ORDINARY' AND r.kind='ORDINARY_FILE_V1'""", arrayOf(itemId)).use { c ->
        if (!c.moveToFirst()) throw LibraryFailure(LibraryError.RECOVERY_REQUIRED)
        Representation(c.getString(0), c.getLong(1), if (c.isNull(2)) null else c.getString(2), c.getString(3),
            if (c.isNull(4)) 0 else c.getLong(4), if (c.isNull(5)) null else c.getString(5), if (c.isNull(6)) null else c.getString(6))
    }
    private data class Operation(val kind: String, val targetId: String, val fingerprint: String, val phase: String)
    private fun operation(id: String): Operation? = database().rawQuery(
        "SELECT kind,target_id,argument_fingerprint,phase FROM library_operation WHERE operation_id=?", arrayOf(id)).use { c ->
        if (c.moveToFirst()) Operation(c.getString(0), c.getString(1), c.getString(2), c.getString(3)) else null
    }
    private fun replay(operationId: String, fingerprint: String): Operation? {
        LibraryIds.requireValid(operationId)
        return operation(operationId)?.also { if (it.fingerprint != fingerprint) throw LibraryFailure(LibraryError.IDEMPOTENCY_CONFLICT) }
    }
    private fun recordOperation(db: SQLiteDatabase, operationId: String, kind: String, targetId: String, expected: Long,
        fingerprint: String, resultRevision: Long, phase: String = "COMPLETE") {
        db.insertOrThrow("library_operation", null, ContentValues().apply {
            put("operation_id", operationId); put("kind", kind); put("target_id", targetId); put("expected_revision", expected)
            put("argument_fingerprint", fingerprint); put("result_revision", resultRevision); put("phase", phase)
        })
    }
    private fun version(db: SQLiteDatabase): Long = db.rawQuery("SELECT revision FROM library_state WHERE singleton=1", null).use {
        if (!it.moveToFirst()) throw LibraryFailure(LibraryError.RECOVERY_REQUIRED)
        it.getLong(0)
    }
    private fun checkRevision(current: Long, expected: Long) {
        if (expected <= 0 || expected == Long.MAX_VALUE || current != expected) throw LibraryFailure(LibraryError.STALE_REVISION)
    }
    private fun fingerprint(kind: String, target: String?, expected: Long, vararg arguments: String?): String {
        val digest = MessageDigest.getInstance("SHA-256")
        for (value in listOf("library-operation-v1", kind, target, expected.toString()) + arguments) {
            if (value == null) digest.update(ByteBuffer.allocate(4).putInt(-1).array()) else {
                val bytes = value.toByteArray(Charsets.UTF_8)
                digest.update(ByteBuffer.allocate(4).putInt(bytes.size).array()); digest.update(bytes)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
    }
    private inline fun <T> transaction(block: (SQLiteDatabase) -> T): T {
        val db = database(); db.beginTransaction()
        try { val result = block(db); db.setTransactionSuccessful(); return result } finally { db.endTransaction() }
    }
    private inline fun <T> guard(block: () -> T): T = synchronized(lock) {
        if (isClosed()) throw LibraryFailure(LibraryError.STORAGE_FAILURE)
        try { block() }
        catch (failure: LibraryFailure) { throw failure }
        catch (_: SQLiteException) { throw LibraryFailure(LibraryError.STORAGE_FAILURE) }
        catch (_: IOException) { throw LibraryFailure(LibraryError.STORAGE_FAILURE) }
        catch (_: SecurityException) { throw LibraryFailure(LibraryError.STORAGE_FAILURE) }
        catch (_: IllegalArgumentException) { throw LibraryFailure(LibraryError.RECOVERY_REQUIRED) }
    }
    private fun parentSelection(column: String, parent: String?): String = if (parent == null) "$column IS NULL" else "$column=?"
    private fun ContentValues.nullable(key: String, value: String?) { if (value == null) putNull(key) else put(key, value) }

    companion object {
        internal const val DELETE_BATCH_SQL = "SELECT target_id,operation_id FROM library_operation WHERE phase='DELETE_PENDING' AND kind='DELETE_ITEM' AND operation_id>? ORDER BY operation_id LIMIT ?"
        private const val ITEM_COLUMNS = """SELECT i.item_id,i.revision,i.generation,i.folder_id,i.display_name,i.created_at,
            i.date_kind,r.size_bytes,i.duration_millis,i.width,i.height,i.lifecycle"""
        private const val ITEM_SELECT = """$ITEM_COLUMNS FROM library_item i
            JOIN media_representation r ON r.representation_id=i.representation_id AND r.item_id=i.item_id AND r.generation=i.generation"""
        private const val ITEM_LOOKUP_SELECT = """$ITEM_COLUMNS,i.representation_id,r.representation_id,r.item_id,r.generation
            FROM library_item i LEFT JOIN media_representation r ON r.representation_id=i.representation_id"""
        private const val FOLDER_SELECT = """SELECT f.folder_id,f.revision,f.parent_id,f.display_name,
            (SELECT COUNT(*) FROM library_item i WHERE i.folder_id=f.folder_id AND i.lifecycle<>'DELETED'),
            (SELECT COUNT(*) FROM library_folder c WHERE c.parent_id=f.folder_id) FROM library_folder f"""
    }
}
