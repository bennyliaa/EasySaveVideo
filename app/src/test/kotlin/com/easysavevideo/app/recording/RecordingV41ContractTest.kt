package com.easysavevideo.app.recording

import com.easysavevideo.recording.CaptureDescriptor
import com.easysavevideo.recording.RecordingAudioChoice
import java.io.File
import org.junit.Assert.*
import org.junit.Test

/** V4.1 device findings as source and owner contracts; device behavior is verified on emulator-5556. */
class RecordingV41ContractTest {
    private fun source(path: String) = File("src/main/kotlin/com/easysavevideo/app/$path").readText()

    @Test fun ordinaryBasicSessionIsNotAPrivatePresentationOwner() {
        val ordinary = ContinuousRecordingOwner(CaptureDescriptor("basic", 1, RecordingAudioChoice.NONE), Any())
        assertFalse(ordinary.privateCapture)
        assertTrue(ContinuousRecordingOwner(CaptureDescriptor("private", 1, RecordingAudioChoice.NONE), Any(), privateCapture = true).privateCapture)
        val bridge = source("recording/PrivateRecordingBridge.kt")
        assertTrue(bridge.contains("owner != null || (runtime.continuousRecordingSnapshot != null && runtime.continuousRecordingIsPrivate)"))
        val runtime = source("save/AndroidSaveRuntime.kt")
        assertTrue(runtime.contains("continuousRecordingOwner?.privateCapture == true"))
        // Pause and route departure still protect private browsing and every private bridge owner.
        val activity = source("MainActivity.kt")
        assertTrue(activity.contains("(!browser.isPrivateMode && !privateRecording.hasPresentationOwner)) return true"))
        assertTrue(activity.contains("(browser.isPrivateMode || privateRecording.hasPresentationOwner)"))
    }

    @Test fun continuousAuthorizationChangeCoversOnlyAReservedPrivateWindow() {
        val guard = source("browser/privacy/PrivateWindowGuard.kt")
        assertTrue(guard.contains("if (!sameAuthorization && privateContentReserved) attempt { onOwnedHierarchyChanged?.invoke() }"))
        assertTrue(guard.contains("if (hadAuthorization && privateContentReserved) attempt { onOwnedHierarchyChanged?.invoke() }"))
        assertFalse(guard.contains("if (!sameAuthorization) attempt { onOwnedHierarchyChanged"))
        assertFalse(guard.contains("if (hadAuthorization) attempt { onOwnedHierarchyChanged"))
    }

    @Test fun unchangedNotificationStatusIsNotReposted() {
        val show = source("recording/RecordingForegroundService.kt").substringAfter("internal fun showStatus").substringBefore("internal fun refreshNotificationText")
        val dedupe = show.indexOf("notificationDisplay.current(id)?.status == status) return")
        assertTrue(dedupe >= 0); assertTrue(dedupe < show.indexOf("notify(NOTIFICATION_ID"))
    }

    @Test fun liveRecordingThrottlesTheFullJournalPoll() {
        val refresh = source("save/AndroidSaveRuntime.kt").substringAfter("private fun refresh()").substringBefore("private fun publishRecords()")
        assertTrue(refresh.contains("currentRecordingId != null && pendingCommands.isEmpty() && now - lastRecordingPollMillis < 5_000) return"))
    }

    @Test fun recordingTaskStageIsNotNamedDownload() {
        val parts = source("save/TaskCenterParts.kt")
        assertTrue(parts.contains("TaskStage.TRANSFER -> if (record.request.method == TaskMethod.RECORD) R.string.task_v3_stage_record"))
        for (path in listOf("src/main/res/values/tasks_v3.xml", "src/main/res/values-zh-rCN/tasks_v3.xml"))
            assertTrue(path, File(path).readText().contains("name=\"task_v3_stage_record\""))
    }

    @Test fun ownedStorageRootsUseTheCanonicalNoBackupDirectory() {
        // In the app process /data/user/0 canonicalizes to /data/data; owned-directory checks compare canonically.
        assertTrue(source("save/storage/AndroidSaveStorage.kt").contains("File(context.applicationContext.noBackupFilesDir.canonicalFile, \"save_m3_v1\")"))
        assertTrue(source("library/share/LibraryShareOwner.kt").contains("File(context.noBackupFilesDir.canonicalFile, \"library_share_v1\")"))
    }
}
