package com.easysavevideo.app.save

import com.easysavevideo.library.MediaDateKind
import com.easysavevideo.library.MediaItem
import com.easysavevideo.library.MediaLifecycle
import com.easysavevideo.save.SaveError
import java.io.File
import org.junit.Assert.*
import org.junit.Test

class PartialFailedVideoPublicationTest {
    private val srcMain = listOf(File("src/main"), File("app/src/main")).first { it.isDirectory }
    private fun mainSource(relPath: String) = File(srcMain, "kotlin/com/easysavevideo/app/$relPath").readText()

    @Test fun salvageableFailureErrorsIncludeMidTransferFailuresAndExcludeCancelledProtectedAndStorageFull() {
        val allowed = PartialFailedVideoSalvager.SALVAGEABLE_FAILURE_ERRORS
        assertTrue(SaveError.NETWORK_TIMEOUT in allowed)
        assertTrue(SaveError.NETWORK_UNAVAILABLE in allowed)
        assertTrue(SaveError.INCOMPLETE_TRANSFER in allowed)
        assertTrue(SaveError.RETRY_EXHAUSTED in allowed)
        assertTrue(SaveError.HTTP_FAILURE in allowed)
        assertTrue(SaveError.DEADLINE_EXCEEDED in allowed)

        assertFalse(SaveError.CANCELLED in allowed)
        assertFalse(SaveError.PROTECTED_MEDIA in allowed)
        assertFalse(SaveError.STORAGE_FULL in allowed)
        assertFalse(SaveError.INVALID_REQUEST in allowed)
        assertFalse(SaveError.POLICY_BLOCKED in allowed)
    }

    @Test fun mediaItemIsIncompleteDefaultsToFalseAndCanFlagPartialItems() {
        val base = MediaItem(
            itemId = "item-1",
            revision = 1L,
            representationGeneration = 1L,
            folderId = null,
            displayName = "Clip",
            createdAtMillis = 1L,
            dateKind = MediaDateKind.SAVED,
            sizeBytes = 1024L,
            durationMillis = 5_000L,
            width = 1280,
            height = 720,
            lifecycle = MediaLifecycle.READY,
        )
        assertFalse(base.isIncomplete)
        assertTrue(base.copy(isIncomplete = true).isIncomplete)
    }

    @Test fun storageSchemaRepositoryRuntimeAndLibraryUiEnforcePartialFailureAndRedHighlightContracts() {
        val storage = mainSource("save/storage/AndroidSaveStorage.kt")
        assertTrue(storage.contains("if (record.task.state != TaskState.FAILED || record.request.isPrivateNetwork) return"))
        assertTrue(storage.contains("if (record.error !in com.easysavevideo.app.save.PartialFailedVideoSalvager.SALVAGEABLE_FAILURE_ERRORS) return"))
        assertTrue(storage.contains("LibrarySchema.publishPartialFailed("))
        assertTrue(storage.contains("if (oldVersion < 12) createLibraryIncompleteTable(db)"))

        val librarySchema = mainSource("library/storage/LibrarySchema.kt")
        assertTrue(librarySchema.contains("fun publishPartialFailed("))
        assertTrue(librarySchema.contains("SELECT 1 FROM library_item WHERE origin_commit_id=? LIMIT 1"))
        assertTrue(librarySchema.contains("db.insertOrThrow(\"library_item_incomplete\""))

        val repo = mainSource("library/storage/AndroidLibraryRepository.kt")
        assertTrue(repo.contains("SELECT item_id FROM library_item_incomplete WHERE item_id IN"))
        assertTrue(repo.contains("SELECT 1 FROM library_item_incomplete WHERE item_id=? LIMIT 1"))
        assertTrue(repo.contains("db.delete(\"library_item_incomplete\", \"item_id=?\", arrayOf(itemId))"))

        val hlsPort = mainSource("save/stream/AndroidHlsStreamPort.kt")
        assertTrue(hlsPort.contains("storage.partialFailedSalvager != null"))
        assertTrue(hlsPort.contains("tryStashPartialHls("))

        val runtime = mainSource("save/AndroidSaveRuntime.kt")
        assertTrue(runtime.contains("storage.partialFailedSalvager = PartialFailedVideoSalvager::salvagePlayableMp4"))

        val parts = mainSource("library/LibraryV5Parts.kt")
        val libScreen = mainSource("library/LibraryScreen.kt")
        assertTrue(parts.contains("color = if (incomplete) v.colors.error else v.colors.text"))
        assertTrue(parts.contains("R.string.lib5_incomplete_download"))
        assertTrue(libScreen.contains("R.string.lib5_incomplete_download_detail"))
        assertTrue(libScreen.contains("incomplete = media.isIncomplete"))
    }

    @Test fun mode1ClearResultsControllerAndScreenContractsArePresent() {
        val discoveryController = mainSource("discovery/AndroidDiscoveryController.kt")
        assertTrue(discoveryController.contains("fun clearSearchResults(): Boolean"))
        assertTrue(discoveryController.contains("c.start(SESSION, profile(\"\", currentFilters), allowSessionCandidateVerification = false)"))

        val discoveryScreen = mainSource("ui/DiscoveryScreen.kt")
        assertTrue(discoveryScreen.contains("controller.clearSearchResults()"))
        assertTrue(discoveryScreen.contains("R.string.discovery_clear_results"))
    }
}
