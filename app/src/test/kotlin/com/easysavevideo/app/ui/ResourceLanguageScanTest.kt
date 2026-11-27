package com.easysavevideo.app.ui

import java.io.File
import org.junit.Assert.*
import org.junit.Test

/**
 * V7 B1e/B1f: English resources carry no CJK text, and every Latin word left in a Chinese resource is a
 * product, standard, unit or format name from the manager-approved list. New words need approval first.
 */
class ResourceLanguageScanTest {
    private val app = listOf(File("src"), File("app/src")).first { it.isDirectory }
    private val cjk = Regex("[\\u4e00-\\u9fff]")
    private val string = Regex("<(string|item)[^>]*>(.*?)</\\1>", RegexOption.DOT_MATCHES_ALL)
    private val placeholder = Regex("%(\\d+\\$)?[-0-9.]*[sdf%]|\\\\[nt'\"@?]")
    private val word = Regex("[A-Za-z][A-Za-z0-9.+#_-]*")

    /** Manager-approved (V7 B1 and B1f): product/source names, standards, units, codecs, formats, fixed paths. */
    private val approved = setOf(
        "SearXNG", "Wikimedia", "Commons", "Provider", "Plus", "Save", "Pro", "Video", "Tools", "EasySaveVideo",
        "Android", "HTTPS", "HLS", "MP4", "Wi-Fi", "JavaScript", "Cookie", "Debug", "KiB", "MiB", "GiB", "fps", "dp",
        "H.264", "AAC", "WebM", "Opus", "TalkBack", "URL",
        "WebView", "HTML", "JSON", "HTTP", "http", "https", "UTF-8", "Unicode",
        "AAC-LC", "AVC", "Baseline", "TS", "SDR", "DASH", "fMP4", "AUD", "EOS", "kbps",
        "DRM", "API", "IP", "VPN", "GPU", "NFC", "PIN", "UTC", "L", // L: Android 12L
        "robots.txt", "example.com", "search", "v1", "verify", "ESV-", "ID.mp4", "blob", "English", "bak",
    )
    /** Allowed only on diagnostics or debug pages, never in ordinary UI copy. */
    private val diagnosticOnly = setOf("SSRF", "ns")
    /** Error codes kept verbatim in runtime messages (never changed) and debug-only diagnostic state codes. */
    private val debugCodes = Regex("[A-Z]+(_[A-Z]+)*")

    private fun texts(folder: File): List<Pair<String, String>> = folder.listFiles { f -> f.extension == "xml" }.orEmpty()
        .sortedBy { it.name }.flatMap { file ->
            string.findAll(file.readText().replace(Regex("<!--.*?-->", RegexOption.DOT_MATCHES_ALL), ""))
                .map { "${file.name}:${it.groupValues[0].substringBefore('>').substringAfter("name=\"").substringBefore('"')}" to it.groupValues[2] }
                .toList()
        }

    @Test fun englishResourcesHaveNoCjkExceptTheChineseLanguageName() {
        val found = listOf("main", "debug", "release").map { File(app, "$it/res/values") }.filter { it.isDirectory }
            .flatMap(::texts).filter { (key, text) -> cjk.containsMatchIn(text) && !key.endsWith(":ui_chinese") }.map { it.first }
        assertTrue(found.joinToString(), found.isEmpty())
    }

    @Test fun chineseResourcesUseOnlyApprovedLatinWords() {
        val folders = listOf("main", "debug").map { it to File(app, "$it/res/values-zh-rCN") }
        assertTrue(folders.all { it.second.isDirectory })
        val found = folders.flatMap { (set, folder) ->
            texts(folder).flatMap { (key, text) ->
                word.findAll(placeholder.replace(text, " ")).map { it.value.trimEnd('.', '-') }.filter { token ->
                    token.isNotEmpty() && token !in approved &&
                        "$token-" !in approved && !(token in diagnosticOnly && (set == "debug" || key.startsWith("diagnostics.xml:"))) &&
                        !((set == "debug" || key.startsWith("runtime_messages.xml:")) && debugCodes.matches(token))
                }.map { "$key=$it" }.toList()
            }
        }
        assertTrue(found.joinToString(), found.isEmpty())
    }

    @Test fun oneWordPerOptionAndNoInternalPagingJargon() {
        // V7 B5 (manager): the Balanced intensity is "均衡" everywhere; "materialized" paging jargon is not user copy.
        val zh = listOf("main", "debug").flatMap { texts(File(app, "$it/res/values-zh-rCN")) }
        assertTrue(zh.filter { it.second.contains("平衡") || it.second.contains("物化") }.joinToString { it.first }, zh.none { it.second.contains("平衡") || it.second.contains("物化") })
        assertTrue(zh.single { it.first == "discovery_copy.xml:discovery_copy_20" }.second.startsWith("均衡"))
        val en = texts(File(app, "main/res/values")).single { it.first == "settings_discovery.xml:settings_discovery_scope" }.second
        assertFalse(en.contains("materialized")); assertTrue(en.contains("already shown"))
    }

    @Test fun translatedProductTermsDoNotReturnToChineseResources() {
        val banned = Regex("\\b(Vault|Seen|LKG|Direct|Stream|Token|ESV|PPT|M6-[AB])\\b|App(?=[\\u4e00-\\u9fff])|(?<![A-Za-z])v%\\d|(?<![A-Za-z])ID(?![.A-Za-z])")
        val found = listOf("main", "debug").flatMap { texts(File(app, "$it/res/values-zh-rCN")) }
            .filter { (_, text) -> banned.containsMatchIn(text.replace("ESV-", "")) }.map { it.first }
        assertTrue(found.joinToString(), found.isEmpty())
    }
}
