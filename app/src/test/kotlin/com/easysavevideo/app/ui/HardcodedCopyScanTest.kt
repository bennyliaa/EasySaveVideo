package com.easysavevideo.app.ui

import com.easysavevideo.app.ResourceTextFixture
import com.easysavevideo.app.discovery.FilterCopy
import com.easysavevideo.app.discovery.ProviderCopy
import com.easysavevideo.app.recording.ui.RecordingRegionProblem
import java.io.File
import org.junit.Assert.*
import org.junit.Test

/**
 * V7 B1: display copy lives in paired resources. Every main, debug and release Kotlin file is scanned
 * for CJK string literals (comments are ignored). Only the listed compiled fallback tables, whose
 * entries must equal their zh resource, and the fixed demo query may hold Chinese text.
 */
class HardcodedCopyScanTest {
    private val app = listOf(File("src"), File("app/src")).first { it.isDirectory }
    private val literal = Regex("\"[^\"\\n]*[\\u4e00-\\u9fff][^\"\\n]*\"")
    private val allowed = mapOf(
        "ProviderCopy.kt" to "resource-equal fallback table",
        "FilterCopy.kt" to "resource-equal fallback table",
        "RecordingRegionResources.kt" to "resource-equal fallback table",
        "DiscoveryPresentationCopy.kt" to "non-UI defaults; Android caller supplies every resource field",
        "AndroidDiscoveryController.kt" to "fixed debug demo query, never displayed as copy",
    )

    internal fun cjkLiterals(file: File): List<String> = file.readLines().withIndex().filter { (_, line) ->
        val code = line.trimStart()
        !(code.startsWith("//") || code.startsWith("*") || code.startsWith("/*")) && literal.containsMatchIn(line)
    }.map { "${file.name}:${it.index + 1}" }

    @Test fun noKotlinSourceOutsideTheAllowlistHasCjkLiterals() {
        val sources = listOf("main", "debug", "release").map { File(app, "$it/kotlin") }.filter { it.isDirectory }
        assertTrue(sources.any { it.path.contains("main") })
        val files = sources.flatMap { dir -> dir.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList() }
        assertTrue(files.size > 100)
        val found = files.filter { it.name !in allowed }.flatMap(::cjkLiterals)
        assertTrue(found.joinToString(), found.isEmpty())
    }

    /** The XML fixture returns raw text; apply Android's string escapes before comparing. */
    private fun android(raw: String) = raw.replace("\\n", "\n").replace("\\'", "'").replace("\\\"", "\"")

    @Test fun allowlistedFallbackTablesEqualTheirChineseResources() {
        ProviderCopy.entries.forEach { assertEquals(it.name, android(ResourceTextFixture.text(it.resource)), it.chinese) }
        FilterCopy.entries.forEach { assertEquals(it.name, android(ResourceTextFixture.text(it.resource)), it.chinese) }
        RecordingRegionProblem.entries.forEach { assertEquals(it.name, android(ResourceTextFixture.text(it.resource)), it.chinese) }
    }
}
