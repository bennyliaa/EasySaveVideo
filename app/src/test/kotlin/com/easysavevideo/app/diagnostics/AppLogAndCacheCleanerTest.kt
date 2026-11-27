package com.easysavevideo.app.diagnostics

import java.io.File
import java.nio.file.Files
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppLogAndCacheCleanerTest {
    private val appDir = listOf(File("."), File("app")).first { File(it, "src/main/kotlin").isDirectory }
    private val repoRoot = appDir.parentFile ?: File("..")

    private fun readStrings(localeDir: String, fileName: String): Map<String, String> {
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder()
            .parse(File(appDir, "src/main/res/$localeDir/$fileName"))
        val nodes = doc.getElementsByTagName("string")
        val map = linkedMapOf<String, String>()
        for (i in 0 until nodes.length) {
            val el = nodes.item(i)
            val key = el.attributes.getNamedItem("name").nodeValue
            map[key] = el.textContent
        }
        return map
    }

    @Test
    fun sanitizerRedactsUrlsKeywordsPathsAndMediaFilenames() {
        val raw = "Failed saving url=https://secret.example.com/watch?v=99 keyword=privateSearch " +
            "from content://media/external/video/media/42 at /storage/emulated/0/Download/my_movie.mp4 " +
            "and clip_final.m3u8"
        val redacted = SensitiveLogSanitizer.redact(raw)

        assertFalse("HTTP URL leaked: $redacted", redacted.contains("secret.example.com"))
        assertFalse("Keyword leaked: $redacted", redacted.contains("privateSearch"))
        assertFalse("Content URI leaked: $redacted", redacted.contains("content://"))
        assertFalse("Storage path leaked: $redacted", redacted.contains("/storage/emulated"))
        assertFalse("Video filename leaked: $redacted", redacted.contains("my_movie.mp4"))
        assertFalse("HLS filename leaked: $redacted", redacted.contains("clip_final.m3u8"))
        assertTrue(redacted.contains("<redacted>"))
        assertTrue(redacted.contains("<uri>"))
        assertTrue(redacted.contains("<path>"))
        assertTrue(redacted.contains("<media>"))
    }

    @Test
    fun clearDirectoryContentsDeletesNestedFilesPreservingRootDirectories() {
        val rootA = Files.createTempDirectory("esv_cache_a_").toFile()
        val rootB = Files.createTempDirectory("esv_cache_b_").toFile()
        try {
            val f1 = File(rootA, "thumb.jpg").apply { writeBytes(ByteArray(120)) }
            val sub = File(rootA, "nested").apply { mkdirs() }
            val f2 = File(sub, "error.log").apply { writeBytes(ByteArray(45)) }
            val f3 = File(rootB, "cache.bin").apply { writeBytes(ByteArray(300)) }

            val (deleted, bytes) = clearDirectoryContents(listOf(rootA, rootB))

            assertTrue("Expected at least 4 deleted entries (3 files + nested dir), got $deleted", deleted >= 4)
            assertEquals(465L, bytes)
            assertFalse(f1.exists())
            assertFalse(f2.exists())
            assertFalse(sub.exists())
            assertFalse(f3.exists())
            assertTrue("Root directory A must remain", rootA.isDirectory)
            assertTrue("Root directory B must remain", rootB.isDirectory)
        } finally {
            rootA.deleteRecursively()
            rootB.deleteRecursively()
        }
    }

    @Test
    fun maintenanceStringResourcesMatchBetweenEnglishAndChinese() {
        val en = readStrings("values", "settings_app_maintenance.xml")
        val zh = readStrings("values-zh-rCN", "settings_app_maintenance.xml")
        assertTrue(en.isNotEmpty())
        assertEquals(en.keys, zh.keys)
        en.values.forEach { assertTrue(it.isNotBlank()) }
        zh.values.forEach { assertTrue(it.isNotBlank()) }
    }

    @Test
    fun allProductionAndroidLogCallsUseSensitiveLogSanitizerAndGeckoDebugLoggingDisabled() {
        val sourceRoots = buildList {
            add(File(appDir, "src/main/kotlin"))
            File(repoRoot, "modules").listFiles()?.forEach { mod ->
                val kt = File(mod, "src/main/kotlin")
                if (kt.isDirectory) add(kt)
            }
        }
        val unredacted = mutableListOf<String>()
        sourceRoots.forEach { root ->
            root.walkTopDown().filter { it.isFile && it.extension == "kt" }.forEach { file ->
                file.readLines().forEachIndexed { idx, line ->
                    if (line.contains("android.util.Log.") && !line.contains("SensitiveLogSanitizer.redact(")) {
                        unredacted += "${file.name}:${idx + 1}: $line"
                    }
                }
            }
        }
        assertTrue("Unredacted android.util.Log calls found: $unredacted", unredacted.isEmpty())

        val geckoOwner = File(appDir, "src/main/kotlin/com/easysavevideo/app/browser/gecko/GeckoRuntimeOwner.kt").readText()
        assertTrue(geckoOwner.contains(".consoleOutput(false)"))
        assertTrue(geckoOwner.contains(".debugLogging(false)"))
    }
}
