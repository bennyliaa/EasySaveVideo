package com.easysavevideo.app.recording

import com.easysavevideo.app.R
import com.easysavevideo.core.model.TaskState
import com.easysavevideo.recording.RecordingState
import java.io.File
import org.junit.Assert.*
import org.junit.Test

/** V4.2 device findings as source and pure-function contracts; device behavior is verified on emulator-5556. */
class RecordingV42ContractTest {
    private fun source(path: String) = File("src/main/kotlin/com/easysavevideo/app/$path").readText()

    @Test fun startButtonCallsBeginWithCurrentCompositionValues() {
        val screen = source("recording/RecordingScreen.kt")
        assertTrue(screen.contains("onClick = { audioChoice?.let { begin(it) } }"))
        assertFalse(screen.contains("let(::begin)"))
    }

    @Test fun finishedCaptureReportsTheOwningTaskOutcome() {
        assertEquals(R.string.rec_v42_saved_title, recordingSessionOutcomeTitle(RecordingState.CAPTURE_FINISHED, TaskState.SUCCEEDED))
        assertEquals(R.string.rec_v42_failed_title, recordingSessionOutcomeTitle(RecordingState.CAPTURE_FINISHED, TaskState.FAILED))
        assertEquals(R.string.final_recording_state_label_12, recordingSessionOutcomeTitle(RecordingState.CAPTURE_FINISHED, TaskState.CANCELLED))
        // No task outcome yet (or a live capture): the capture state remains the truthful label.
        assertNull(recordingSessionOutcomeTitle(RecordingState.CAPTURE_FINISHED, null))
        assertNull(recordingSessionOutcomeTitle(RecordingState.RECORDING, TaskState.SUCCEEDED))
        assertNull(recordingSessionOutcomeCaption(null))
        assertEquals(R.string.rec_v42_saved_caption, recordingSessionOutcomeCaption(TaskState.SUCCEEDED))
        val activity = source("MainActivity.kt")
        assertTrue(activity.contains("sessionTaskState = saves.recordingSnapshot?.request?.requestId?.let { id -> saves.records.firstOrNull { it.task.taskId == id }?.task?.state }"))
        for (path in listOf("src/main/res/values/recording_v4.xml", "src/main/res/values-zh-rCN/recording_v4.xml"))
            for (name in listOf("rec_v42_saved_title", "rec_v42_saved_caption", "rec_v42_failed_title", "rec_v42_failed_caption", "rec_v42_cancelled_caption"))
                assertTrue("$path $name", File(path).readText().contains("name=\"$name\""))
    }

    @Test fun tabletEditorHeaderHasRoomForItsExplanation() {
        val editor = source("editor/ui/EditorScreen.kt")
        assertTrue(editor.contains("LazyColumn(Modifier.fillMaxWidth().heightIn(max = availableHeight * 0.5f)"))
    }
}
