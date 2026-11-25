package com.easysavevideo.app.save

import com.easysavevideo.app.browser.ObservedMediaCue
import com.easysavevideo.core.model.BrowserContextRef
import com.easysavevideo.core.model.TaskMethod
import java.io.File
import org.junit.Assert.*
import org.junit.Test

class SaveTitleAndTaskDeleteTest {
    private val context = BrowserContextRef("tab-1", "session-1")
    private val pageUrl = "https://media.example.invalid/watch/99"
    private val srcMain = listOf(File("src/main"), File("app/src/main")).first { it.isDirectory }

    private fun mainSource(relPath: String) = File(srcMain, "kotlin/com/easysavevideo/app/$relPath").readText()

    @Test fun sanitizerNormalizesIllegalCharactersExtensionAndUtf8Bounds() {
        assertNull(SaveTitleSanitizer.sanitizeDisplayTitle(null))
        assertNull(SaveTitleSanitizer.sanitizeDisplayTitle("   ...  "))
        assertEquals(
            "Sample Video Title",
            SaveTitleSanitizer.sanitizeDisplayTitle("  Sample: Video*Title?.mp4  "),
        )
        assertEquals(
            "\u6d4b\u8bd5 \u89c6\u9891 \u7b2c1\u96c6",
            SaveTitleSanitizer.sanitizeDisplayTitle("\u6d4b\u8bd5/\u89c6\u9891 \u7b2c1\u96c6.MP4"),
        )
        assertEquals(
            "Sample Video Title.mp4",
            SaveTitleSanitizer.formatTaskFileName("Sample/Video\\Title"),
        )
        assertEquals(
            "fallback.mp4",
            SaveTitleSanitizer.sanitizeExportFileName("///", "fallback.mp4"),
        )
        val longTitle = "\u89c6".repeat(90)
        val sanitized = SaveTitleSanitizer.sanitizeDisplayTitle(longTitle)!!
        assertTrue(sanitized.toByteArray(Charsets.UTF_8).size <= 180)
        val numbered = SaveTitleSanitizer.numberedTitle(longTitle, " (2)")!!
        assertTrue(numbered.endsWith(" (2)"))
        assertTrue(numbered.toByteArray(Charsets.UTF_8).size <= 255)
        val exported = SaveTitleSanitizer.sanitizeExportFileName(longTitle, "fallback.mp4")
        assertTrue(exported.endsWith(".mp4"))
        assertTrue(exported.toByteArray(Charsets.UTF_8).size <= 120)
    }

    @Test fun detectorExtractsDomJsonLdAndPageTitlesAndRedactsToString() {
        val payloadDomAndJsonLd = """
            {
              "page": "$pageUrl",
              "pageTitle": "Fallback Page Title",
              "items": [
                {
                  "url": "https://cdn.example.invalid/media/clip.mp4",
                  "type": "video/mp4",
                  "video": 1,
                  "width": 1280,
                  "height": 720,
                  "duration": 42.0,
                  "audio": true,
                  "protected": false,
                  "playing": true,
                  "readyState": 4,
                  "rectArea": 400000,
                  "inAdContainer": false,
                  "isBlob": false,
                  "title": "DOM Video / Title: Best Cut"
                }
              ],
              "jsonLd": [
                {
                  "contentUrl": "https://cdn.example.invalid/media/ld.mp4",
                  "embedUrl": "",
                  "encodingFormat": "video/mp4",
                  "duration": "PT1M5S",
                  "width": 1920,
                  "height": 1080,
                  "name": "JSON-LD Feature Title"
                }
              ],
              "unsupported": false
            }
        """.trimIndent()
        val found = PageSaveDetector.parseDetectionPayload(payloadDomAndJsonLd, context, 1L, pageUrl, { true })
        assertTrue(found is PageSaveDetection.Found)
        val selection = (found as PageSaveDetection.Found).selection
        assertEquals("JSON-LD Feature Title", selection.pageTitle)
        assertEquals("PageSaveSelection([redacted])", selection.toString())
        val byUrl = selection.candidates.associateBy { it.url.value }
        assertEquals("DOM Video Title Best Cut", byUrl.getValue("https://cdn.example.invalid/media/clip.mp4").title)
        assertEquals("JSON-LD Feature Title", byUrl.getValue("https://cdn.example.invalid/media/ld.mp4").title)
        selection.candidates.forEach { assertEquals("PageSaveCandidate([redacted])", it.toString()) }

        // Cue promoted via blob DOM player inherits DOM title and falls back to pageTitle.
        val payloadBlobCue = """
            {
              "page": "$pageUrl",
              "pageTitle": "Watch Page Title",
              "items": [
                {
                  "url": "blob:https://media.example.invalid/11112222",
                  "type": "",
                  "video": 1,
                  "width": 1920,
                  "height": 1080,
                  "duration": 90.0,
                  "audio": true,
                  "protected": false,
                  "playing": true,
                  "readyState": 4,
                  "rectArea": 400000,
                  "inAdContainer": false,
                  "isBlob": true,
                  "title": ""
                }
              ],
              "jsonLd": [],
              "unsupported": false
            }
        """.trimIndent()
        val cue = ObservedMediaCue(
            url = "https://cdn.example.invalid/hls/playlist.m3u8",
            method = TaskMethod.STREAM,
            mimeHint = "application/vnd.apple.mpegurl",
            observedAtMillis = 100L,
        )
        val blobDetected = PageSaveDetector.parseDetectionPayload(
            payloadBlobCue,
            context,
            1L,
            pageUrl,
            { true },
            observedCues = listOf(cue),
        ) as PageSaveDetection.Found
        assertEquals("Watch Page Title", blobDetected.selection.pageTitle)
        assertEquals("Watch Page Title", blobDetected.selection.candidates.single().title)
    }

    @Test fun storageSchemaV13AndPrivacyContractsArePreserved() {
        val storage = mainSource("save/storage/AndroidSaveStorage.kt")
        assertTrue(storage.contains("SQLiteOpenHelper(context, file.absolutePath, null, 13,"))
        assertTrue(storage.contains("if (oldVersion !in 1..12 || newVersion != 13)"))
        assertTrue(storage.contains("if (oldVersion in 2..9) LibrarySchema.createVaultMoveDisposition(db)"))
        assertTrue(storage.contains("CREATE TABLE IF NOT EXISTS save_task_hidden"))
        assertTrue(storage.contains("CREATE TABLE IF NOT EXISTS save_task_metadata"))
        assertTrue(storage.contains("CREATE TABLE IF NOT EXISTS save_task_source_page"))
        assertTrue(storage.contains("CREATE TABLE IF NOT EXISTS library_item_incomplete"))
        assertTrue(storage.contains("ALTER TABLE library_export_target ADD COLUMN file_name TEXT"))
        assertTrue(storage.contains("task_id NOT IN (SELECT task_id FROM save_task_hidden)"))
        assertTrue(storage.contains("if (!record.task.state.isTerminal) continue"))
        assertTrue(storage.contains("if (record != null && record.request.isPrivateNetwork) return@transaction"))

        val librarySchema = mainSource("library/storage/LibrarySchema.kt")
        assertTrue(librarySchema.contains("SELECT 1 FROM sqlite_master WHERE type='table' AND name='save_task_metadata' LIMIT 1"))
        assertTrue(librarySchema.contains("SaveTitleSanitizer.numberedTitle"))

        val runtime = mainSource("save/AndroidSaveRuntime.kt")
        assertTrue(runtime.contains("if (capturedSource.privateSource == null)"))
        assertTrue(runtime.contains("if (resource.privateSource == null)"))
        assertTrue(runtime.contains("!browser.isPrivateMode && result.selection.pageTitle == null"))
        assertTrue(runtime.contains("fun deleteTasks(taskIds: Collection<String>)"))
    }

    @Test fun taskUtilitiesMovedToTopAndDeleteUiPresent() {
        val screen = mainSource("save/SaveTaskScreen.kt")
        val utilityPos = screen.indexOf("item(key = \"esv:task-utilities\")")
        val tabsPos = screen.indexOf("item(key = \"esv:task-tabs\")")
        assertTrue(utilityPos in 0 until tabsPos)
        assertTrue(screen.contains("LocalMinimumInteractiveComponentSize provides Dp.Unspecified"))
        assertTrue(screen.contains("lineHeight = 14.sp"))
        assertTrue(screen.contains("runtime.deleteTasks(ids)"))
        assertTrue(screen.contains("runtime.taskDisplayNames[record.task.taskId]"))
    }
}
