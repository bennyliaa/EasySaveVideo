package com.easysavevideo.app.ui

import java.io.File
import org.junit.Assert.*
import org.junit.Test

/**
 * V7 B3 (manager): body copy names the app through ui_app_name (无忧录视频 / EasySaveVideo), so one screen
 * never shows two brand names. zh resources may spell "EasySaveVideo" only in licence/copyright context or as
 * the Latin line of the brand lockup; "ESV" is never a display name.
 */
class BrandNameScanTest {
    private val app = listOf(File("src"), File("app/src")).first { it.isDirectory }
    private val string = Regex("<string name=\"([^\"]+)\"[^>]*>(.*?)</string>", RegexOption.DOT_MATCHES_ALL)
    private val lockupOrLegal = setOf("discovery_visual_brand_latin")

    private fun strings(set: String, folder: String) = File(app, "$set/res/$folder").listFiles { f -> f.extension == "xml" }.orEmpty()
        .flatMap { file -> string.findAll(file.readText()).map { Triple(file.name, it.groupValues[1], it.groupValues[2]) }.toList() }

    @Test fun chineseResourcesNameTheAppOnlyThroughUiAppName() {
        val found = listOf("main", "debug").flatMap { strings(it, "values-zh-rCN") }.filter { (file, key, text) ->
            text.contains("EasySaveVideo") && key !in lockupOrLegal &&
                !(file.contains("licen") || file.contains("notice") || text.contains("版权") || text.contains("许可"))
        }.map { "${it.first}:${it.second}" }
        assertTrue(found.joinToString(), found.isEmpty())
        assertEquals("无忧录视频", strings("main", "values-zh-rCN").single { it.second == "ui_app_name" }.third)
    }

    @Test fun neitherLanguageUsesTheEsvAbbreviationAsDisplayName() {
        val esv = Regex("(^|[^A-Za-z-])ESV([^A-Za-z-]|$)")
        val found = listOf("values", "values-zh-rCN").flatMap { folder -> listOf("main", "debug").flatMap { strings(it, folder) } }
            .filter { (_, _, text) -> esv.containsMatchIn(text) }.map { "${it.first}:${it.second}" }
        assertTrue(found.joinToString(), found.isEmpty())
    }

    @Test fun chineseAppNamePlaceholdersAreNotPaddedWithLatinSpaces() {
        // "相关 无忧录视频 窗口" was seen on emulator-5556 after the Latin name was replaced.
        val keys = setOf("private_record_disclosure", "private_record_legacy_recents", "rec_v4_consent_1", "rec_v4_mic", "browser_js_untrusted")
        val zh = strings("main", "values-zh-rCN").filter { it.second in keys }
        assertEquals(keys, zh.map { it.second }.toSet())
        zh.forEach { (_, key, text) ->
            assertTrue(key, text.contains("%1\$s")); assertFalse(key, text.contains(" %1\$s") || text.contains("%1\$s "))
        }
    }

    @Test fun appNamePlaceholderCopyIsRenderedWithUiAppName() {
        val kotlin = File(app, "main/kotlin/com/easysavevideo/app")
        for ((path, key) in listOf("ui/BrowserJsDialog.kt" to "browser_js_untrusted", "recording/RecordingScreen.kt" to "rec_v4_mic",
            "recording/RecordingScreen.kt" to "private_record_disclosure", "ui/RecordingSessionControls.kt" to "private_record_legacy_recents")) {
            assertTrue("$path $key", File(kotlin, path).readText().contains("stringResource(R.string.$key, stringResource(R.string.ui_app_name))"))
        }
    }
}
