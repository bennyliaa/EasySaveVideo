package com.easysavevideo.app.library

import com.easysavevideo.app.editor.storage.editOutputNamePrefix
import com.easysavevideo.app.recording.recordingOutcomeIsFinal
import com.easysavevideo.app.recording.ui.RecordingSegmentsPhase
import com.easysavevideo.core.model.TaskState
import com.easysavevideo.library.*
import com.easysavevideo.library.edit.EditRequest
import com.easysavevideo.library.edit.EditSegment
import com.easysavevideo.recording.RecordingState
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.*
import org.junit.Test

/** V5 (PPT 18–20) library, export, vault-visual and V4 follow-up contracts. */
class LibraryV5ContractTest {
    private val root = listOf(File("src/main"), File("app/src/main")).first { it.isDirectory }
    private fun source(path: String) = File(root, "kotlin/com/easysavevideo/app/$path").readText()

    private class DeleteRepository : LibraryRepository {
        val media = linkedMapOf<String, MediaItem>()
        var deletes = 0
        var failWith: Exception? = null
        var outcome = DeleteOutcome.DELETED
        override fun item(itemId: String) = media[itemId]
        override fun requestDelete(request: ConfirmedDeleteRequest): DeleteOutcome {
            request.requireConfirmation(); deletes++
            failWith?.let { throw it }
            return outcome
        }
        override fun query(query: LibraryQuery): LibraryPage = throw UnsupportedOperationException()
        override fun folder(folderId: String): LibraryFolder? = throw UnsupportedOperationException()
        override fun folders(parentId: String?): List<LibraryFolder> = throw UnsupportedOperationException()
        override fun createFolder(displayName: String, parentId: String?, operationId: String): LibraryFolder = throw UnsupportedOperationException()
        override fun renameFolder(folderId: String, expectedRevision: Long, displayName: String, operationId: String): LibraryFolder = throw UnsupportedOperationException()
        override fun moveFolder(folderId: String, expectedRevision: Long, parentId: String?, operationId: String): LibraryFolder = throw UnsupportedOperationException()
        override fun deleteEmptyFolder(folderId: String, expectedRevision: Long, operationId: String) = throw UnsupportedOperationException()
        override fun renameItem(itemId: String, expectedRevision: Long, displayName: String, operationId: String): MediaItem = throw UnsupportedOperationException()
        override fun moveItem(itemId: String, expectedRevision: Long, folderId: String?, operationId: String): MediaItem = throw UnsupportedOperationException()
        override fun processPendingDeletes(limit: Int): PendingDeleteReport = throw UnsupportedOperationException()
    }
    private fun media(id: String, revision: Long = 1) = MediaItem(id, revision, 1, null, id, 1_000, MediaDateKind.SAVED, 1_024, 30_000, 640, 480)

    @Test fun batchDeleteReportsEachItemHonestlyAndRunsOnce() {
        val repo = DeleteRepository()
        val a = media("alpha"); val b = media("beta")
        repo.media[a.itemId] = a; repo.media[b.itemId] = b.copy(revision = 2)
        val batch = LibraryBatchDelete(listOf(a.readRef(), b.readRef(), media("gone").readRef()))
        val results = batch.execute(repo) { false }
        assertEquals(listOf(BatchDeleteStatus.DELETED, BatchDeleteStatus.STALE, BatchDeleteStatus.UNAVAILABLE), results.map { it.status })
        assertEquals("Only the exact current item is written", 1, repo.deletes)
        assertThrows(IllegalStateException::class.java) { batch.execute(repo) { false } }
    }

    @Test fun batchDeleteNeverReportsAThrownWriteAsDeletedAndStopsOnCancel() {
        val repo = DeleteRepository()
        val a = media("alpha"); val b = media("beta")
        repo.media[a.itemId] = a; repo.media[b.itemId] = b
        repo.failWith = IllegalStateException("io")
        assertEquals(BatchDeleteStatus.FAILED_UNCONFIRMED, LibraryBatchDelete(listOf(a.readRef())).execute(repo) { false }.single().status)
        repo.failWith = LibraryFailure(LibraryError.STALE_REVISION)
        assertEquals(BatchDeleteStatus.STALE, LibraryBatchDelete(listOf(a.readRef())).execute(repo) { false }.single().status)
        repo.failWith = null; repo.outcome = DeleteOutcome.DELETE_PENDING
        var calls = 0
        val results = LibraryBatchDelete(listOf(a.readRef(), b.readRef())).execute(repo) { calls++ >= 2 }
        assertEquals(listOf(BatchDeleteStatus.DELETE_PENDING, BatchDeleteStatus.CANCELLED_BEFORE_START), results.map { it.status })
        assertFalse(results.toString().contains("alpha"))
    }

    @Test fun batchDeleteRejectsEmptyOversizedAndDuplicateSelections() {
        val a = media("alpha")
        assertThrows(IllegalArgumentException::class.java) { LibraryBatchDelete(emptyList()) }
        assertThrows(IllegalArgumentException::class.java) { LibraryBatchDelete(listOf(a.readRef(), a.readRef())) }
        assertThrows(IllegalArgumentException::class.java) {
            LibraryBatchDelete((0..LibraryLimits.MAX_PAGE_SIZE).map { media("item$it").readRef() })
        }
    }

    @Test fun recordedSegmentCompositionsAreNamedLikeRecordingsAndCatalogEditsStayEdits() {
        val recorded = EditRequest("op1", listOf(EditSegment(RecordedSegmentReadRef("session1", "segment1", 1, 0), 0, 2_000_000),
            EditSegment(RecordedSegmentReadRef("session1", "segment2", 1, 1), 0, 2_000_000)))
        assertEquals("Video", editOutputNamePrefix(recorded))
        val catalog = EditRequest("op2", listOf(EditSegment(MediaReadRef("alpha", 1, 1), 0, 2_000_000)))
        assertEquals("Edit", editOutputNamePrefix(catalog))
        val storage = source("editor/storage/AndroidEditStorage.kt")
        assertTrue(storage.contains("val name = uniqueName(db, row.mediaId, editOutputNamePrefix(row.request))"))
        // Same prefix as the Save publication of a basic recording.
        assertTrue(source("library/storage/LibrarySchema.kt").contains("\"Video \$mediaId\""))
    }

    @Test fun finishedRecordingKeepsItsOutcomeUntilTheUserStartsAgain() {
        assertTrue(recordingOutcomeIsFinal(RecordingSegmentsPhase.SUCCEEDED, null, null))
        for (phase in RecordingSegmentsPhase.entries.filter { it != RecordingSegmentsPhase.SUCCEEDED })
            assertFalse(phase.name, recordingOutcomeIsFinal(phase, null, TaskState.SUCCEEDED))
        for (task in listOf(TaskState.SUCCEEDED, TaskState.FAILED, TaskState.CANCELLED))
            assertTrue(task.name, recordingOutcomeIsFinal(null, RecordingState.CAPTURE_FINISHED, task))
        assertFalse("A capture is not final before its task outcome", recordingOutcomeIsFinal(null, RecordingState.CAPTURE_FINISHED, null))
        assertFalse(recordingOutcomeIsFinal(null, RecordingState.RECORDING, TaskState.SUCCEEDED))
        val screen = source("recording/RecordingScreen.kt")
        assertTrue(screen.contains("if (!active && !consent.requestInFlight && !showOutcomeFirst) {"))
        assertTrue(screen.contains("EsvButton(stringResource(R.string.rec_v5_new_recording), onClick = { outcomeAcknowledged = true }"))
    }

    @Test fun exportKeepsTheOriginalAndAlwaysGoesThroughAnExplicitConfirmation() {
        val screen = source("library/LibraryScreen.kt")
        // Detail rows only open the confirmation with a preselected destination; they never export directly.
        assertTrue(screen.contains("else runtime.takeSelectedReadRef(selection)?.let { onExport(it, destination) }"))
        assertFalse(screen.contains("exportToMediaStore")); assertFalse(screen.contains("createDocument")); assertFalse(screen.contains(".share("))
        val dialog = source("library/LibraryExportDialog.kt")
        assertTrue(dialog.contains("EsvButton(stringResource(R.string.lib5_export_confirm), { onChoose(destination) }"))
        assertTrue(dialog.contains("LibraryCopyNotice(stringResource(R.string.lib5_export_copy_note))"))
        val activity = source("MainActivity.kt")
        assertTrue(activity.contains("onExport = if (exports == null) null else { ref, preferred -> libraryExportReference = ref; libraryExportPreferred = preferred }"))
        assertTrue(activity.contains("preferred = libraryExportPreferred)"))
    }

    @Test fun vaultLockPreviewExistsOnlyInDebugAndIsStatic() {
        assertTrue(com.easysavevideo.app.vault.AndroidVaultRuntimeEntry.ENABLED)
        val srcRoot = root.parentFile
        val debug = File(srcRoot, "debug/kotlin/com/easysavevideo/app/library/VaultLockedPreview.kt").readText()
        val release = File(srcRoot, "release/kotlin/com/easysavevideo/app/library/VaultLockedPreview.kt").readText()
        // Release: an empty stub, no visual, strings or entry anywhere in the release source set.
        assertTrue(release.contains("@Composable internal fun VaultLockedPreviewEntry() { }"))
        File(srcRoot, "release").walkTopDown().filter { it.isFile }.forEach { file ->
            val text = file.readText()
            for (marker in listOf("VaultLockedVisual", "developer_tools_vault", "lib5_vault")) assertFalse("${file.name}: $marker", text.contains(marker))
        }
        // Main: no visual and no vault preview strings; the only hook is the developer-tools stub call.
        File(root, "kotlin").walkTopDown().filter { it.isFile }.forEach { assertFalse(it.name, it.readText().contains("VaultLockedVisual")) }
        for (locale in listOf("values", "values-zh-rCN"))
            File(root, "res/$locale").listFiles().orEmpty().forEach { assertFalse(it.name, it.readText().contains("developer_tools_vault") || it.readText().contains("lib5_vault")) }
        val activity = source("MainActivity.kt")
        val tools = activity.substringAfter("evaluationControls = { com.easysavevideo.app.ui.DeveloperToolsEntry {").substringBefore("} },")
        assertTrue(tools.contains("com.easysavevideo.app.library.VaultLockedPreviewEntry()"))
        assertEquals(1, Regex("VaultLockedPreviewEntry\\(").findAll(activity).count())
        // Vault runtime is enabled and reachable via onOpenVault; unavailable fallback remains preserved.
        val screen = source("library/LibraryScreen.kt")
        assertTrue(screen.contains("EsvButton(stringResource(R.string.vault_runtime_open), onClick = onOpenVault, enabled = interactive)"))
        assertTrue(screen.contains(
            "EsvButton(stringResource(R.string.flow_libraryscreen_2), onClick = runtime::unavailableVault, enabled = false)"))
        // Debug visual: takes no input, reads no media, both unlock rows disabled, paired strings.
        val visual = debug.substringAfter("private fun VaultLockedVisual(").substringBefore("private fun LockedPlaceholderTile(")
        assertTrue(visual.startsWith("onBack: () -> Unit, modifier: Modifier = Modifier)"))
        assertTrue(debug.contains("internal fun VaultLockedPreviewEntry() {"))
        for (forbidden in listOf("MediaItem", "displayName", "LibraryThumbnail", "runtime", "Vault" + "Host", "Vault" + "Runtime", "state."))
            assertFalse(forbidden, debug.lines().filterNot { it.startsWith("import ") }.any { it.contains(forbidden) })
        assertEquals("Both unlock rows are disabled", 2, Regex("\\{\\}, enabled = false\\)").findAll(visual).count())
        val en = File(srcRoot, "debug/res/values/developer_tools.xml").readText()
        val zh = File(srcRoot, "debug/res/values-zh-rCN/developer_tools.xml").readText()
        assertTrue(en.contains(">The vault is not open yet and has no encryption protection.<"))
        assertTrue(zh.contains(">保险箱尚未开放，没有加密保护。<"))
        val keys = Regex("name=\"(developer_tools_vault[a-z_]*)\"")
        assertEquals(keys.findAll(en).map { it.groupValues[1] }.toList(), keys.findAll(zh).map { it.groupValues[1] }.toList())
    }

    @Test fun detailAndLibraryCopyComeFromPairedResourcesWithoutHardcodedChinese() {
        for (path in listOf("library/LibraryScreen.kt", "library/LibraryV5Parts.kt", "library/LibraryExportDialog.kt",
                "library/LibraryBatchDelete.kt", "library/AndroidLibraryRuntime.kt", "library/LibraryExportStatus.kt")) {
            val code = source(path).lines().filterNot { line -> line.trimStart().let { it.startsWith("//") || it.startsWith("*") || it.startsWith("/*") } }
            val literal = Regex("\"[^\"]*[\\u4e00-\\u9fff][^\"]*\"")
            assertTrue(path, code.none { literal.containsMatchIn(it) })
        }
        fun keys(folder: String): Map<String, String> {
            val factory = DocumentBuilderFactory.newInstance()
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
            val doc = factory.newDocumentBuilder().parse(File(root, "res/$folder/library_v5.xml"))
            val out = linkedMapOf<String, String>()
            for (tag in listOf("string", "plurals")) {
                val nodes = doc.getElementsByTagName(tag)
                for (i in 0 until nodes.length) out[tag + ":" + nodes.item(i).attributes.getNamedItem("name").nodeValue] = nodes.item(i).textContent
            }
            return out
        }
        val en = keys("values"); val zh = keys("values-zh-rCN")
        assertEquals(en.keys, zh.keys)
        val placeholder = Regex("%[0-9]+\\$[sd]")
        for (key in en.keys) {
            assertEquals(key, placeholder.findAll(en.getValue(key)).map { it.value }.toSet(), placeholder.findAll(zh.getValue(key)).map { it.value }.toSet())
            assertFalse(key, en.getValue(key).any { it in '一'..'鿿' })
        }
    }
}
