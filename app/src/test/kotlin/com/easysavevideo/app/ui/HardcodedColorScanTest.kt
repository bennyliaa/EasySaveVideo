package com.easysavevideo.app.ui

import java.io.File
import org.junit.Assert.*
import org.junit.Test

/**
 * V7 B2: every app colour comes from the SkinKit snapshot (LocalEsvVisuals). Only the glyph builder's
 * path stroke is allowed a literal colour, because Icon re-tints the whole vector from the snapshot.
 */
class HardcodedColorScanTest {
    private val app = listOf(File("src"), File("app/src")).first { it.isDirectory }
    private val literal = Regex("""Color\(\s*0x|Color\(\s*\d|Color\.(Red|Green|Blue|Black|White|Gray|DarkGray|LightGray|Yellow|Cyan|Magenta)\b|android\.graphics\.Color\.|parseColor\(""")
    private val allowed = setOf("EsvGlyphs.kt")

    @Test fun appKotlinDrawsNoLiteralColours() {
        val files = listOf("main", "debug", "release").map { File(app, "$it/kotlin") }.filter { it.isDirectory }
            .flatMap { dir -> dir.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList() }
        assertTrue(files.size > 100)
        val found = files.filter { it.name !in allowed }.flatMap { file ->
            file.readLines().withIndex().filter { (_, line) ->
                val code = line.trimStart()
                !(code.startsWith("//") || code.startsWith("*")) && literal.containsMatchIn(line)
            }.map { "${file.name}:${it.index + 1}" }
        }
        assertTrue(found.joinToString(), found.isEmpty())
    }

    @Test fun resourcesDefineNoColourValues() {
        val found = listOf("main", "debug", "release").flatMap { set ->
            File(app, "$set/res").walkTopDown().filter { it.isFile && it.extension == "xml" && it.parentFile.name.startsWith("values") }
                .filter { it.readText().contains("<color ") }.map { "$set/${it.parentFile.name}/${it.name}" }.toList()
        }
        assertTrue(found.joinToString(), found.isEmpty())
    }
}
