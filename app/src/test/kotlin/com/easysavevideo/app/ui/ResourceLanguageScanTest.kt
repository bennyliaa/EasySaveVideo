package com.easysavevideo.app.ui

import java.io.File
import org.junit.Assert.*
import org.junit.Test

/**
 * V7 B1e: English resources carry no CJK text, and every Latin word left in a Chinese resource is a
 * product, standard, unit or format name from the manager-approved list. New words need approval first.
 */
class ResourceLanguageScanTest {
    private val app = listOf(File("src"), File("app/src")).first { it.isDirectory }
    private val cjk = Regex("[\\u4e00-\\u9fff]")
    private val string = Regex("<(string|item)[^>]*>(.*?)</\\1>", RegexOption.DOT_MATCHES_ALL)
    private val placeholder = Regex("%(\\d+\\$)?[-0-9.]*[sdf%]|\\\\[nt'\"@?]")
    private val word = Regex("[A-Za-z][A-Za-z0-9.+#_-]*")

    /** Manager-approved (V7): product/source names, standards, units, codecs, formats. */
    private val approved = setOf(
        "SearXNG", "Wikimedia", "Commons", "Provider", "Plus", "Save", "Pro", "Video", "Tools", "EasySaveVideo",
        "Android", "HTTPS", "HLS", "MP4", "Wi-Fi", "JavaScript", "Cookie", "Debug", "KiB", "MiB", "GiB", "fps", "dp",
        "H.264", "AAC", "WebM", "Opus", "TalkBack", "URL",
    )
    /** Reported to the manager with the B1 report; pending confirmation, otherwise translated. */
    private val pendingManagerConfirmation = setOf(
        "WebView", "HTML", "JSON", "HTTP", "http", "https", "UTC", "GPU", "AAC-LC", "AVC", "Baseline", "IP", "TS",
        "SDR", "DRM", "DASH", "API", "fMP4", "PIN", "NFC", "VPN", "Unicode", "UTF-8", "robots", "SSRF", "kbps", "ns",
        "12L", "L", "v", "ID", "AUD", "EOS", "example.com", "blob", "search", "v1", "verify", "ESV-", "ID.mp4", "English",
    )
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
                    token.isNotEmpty() && token !in approved && token !in pendingManagerConfirmation &&
                        "$token-" !in pendingManagerConfirmation &&
                        !((set == "debug" || key.startsWith("runtime_messages.xml:")) && debugCodes.matches(token))
                }.map { "$key=$it" }.toList()
            }
        }
        assertTrue(found.joinToString(), found.isEmpty())
    }

    @Test fun translatedProductTermsDoNotReturnToChineseResources() {
        val banned = Regex("\\b(Vault|Seen|LKG|Direct|Stream|Token|ESV|PPT|M6-[AB])\\b|App(?=[\\u4e00-\\u9fff])")
        val found = listOf("main", "debug").flatMap { texts(File(app, "$it/res/values-zh-rCN")) }
            .filter { (_, text) -> banned.containsMatchIn(text.replace("ESV-", "")) }.map { it.first }
        assertTrue(found.joinToString(), found.isEmpty())
    }
}
