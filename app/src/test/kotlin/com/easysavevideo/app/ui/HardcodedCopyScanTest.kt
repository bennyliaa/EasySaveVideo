package com.easysavevideo.app.ui

import java.io.File
import org.junit.Assert.*
import org.junit.Test

/**
 * V7 B1: display copy lives in paired resources. Files listed here are cleaned and must not gain a
 * CJK string literal again (comments are ignored). The list grows module by module.
 */
class HardcodedCopyScanTest {
    private val root = listOf(File("src/main/kotlin/com/easysavevideo/app"), File("app/src/main/kotlin/com/easysavevideo/app")).first { it.isDirectory }
    private val literal = Regex("\"[^\"\\n]*[\\u4e00-\\u9fff][^\"\\n]*\"")

    internal fun cjkLiterals(file: File): List<String> = file.readLines().withIndex().filter { (_, line) ->
        val code = line.trimStart()
        !(code.startsWith("//") || code.startsWith("*") || code.startsWith("/*")) && literal.containsMatchIn(line)
    }.map { "${file.name}:${it.index + 1}" }

    @Test fun cleanedModulesHaveNoCjkLiterals() {
        val cleaned = listOf(
            "library/export/AndroidExportRuntime.kt", "library/export/AndroidExportPort.kt", "library/share/LibraryShareOwner.kt",
            "library/LibraryScreen.kt", "library/LibraryV5Parts.kt", "library/LibraryExportDialog.kt", "library/LibraryExportStatus.kt",
            "library/AndroidLibraryRuntime.kt", "library/LibraryBatchDelete.kt",
            "recording/RecordingScreen.kt", "recording/AndroidSegmentRecordingRuntime.kt", "recording/RecordingConsentController.kt",
            "recording/ui/RecordingSegmentsCard.kt", "recording/ui/RecordingPresentation.kt", "recording/ui/RecordingPreviewPresentation.kt",
            "save/SaveTaskScreen.kt", "save/VerifiedMediaPreview.kt", "save/MediaTaskActivitySaveOutcome.kt",
            "editor/ui/EditorPresentation.kt", "editor/ui/EditorScreen.kt",
        )
        val found = cleaned.flatMap { cjkLiterals(File(root, it)) }
        assertTrue(found.joinToString(), found.isEmpty())
    }
}
