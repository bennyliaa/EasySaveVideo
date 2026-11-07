package com.easysavevideo.app.ui

import java.io.File
import org.junit.Assert.*
import org.junit.Test

/**
 * V7 B2: on API31/32 the in-app language is a composition override, and every Dialog/Popup window
 * re-provides the Activity's Context and Configuration. Found on emulator-5556: the library detail
 * dialog showed English while the screen behind it was Chinese. All windows must re-apply the language.
 */
class WindowLocaleScanTest {
    private val app = listOf(File("src"), File("app/src")).first { it.isDirectory }
    private fun sources() = listOf("main", "debug", "release").map { File(app, "$it/kotlin") }.filter { it.isDirectory }
        .flatMap { dir -> dir.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList() }
    private fun code(file: File) = file.readLines().withIndex().filter { (_, line) ->
        val trimmed = line.trimStart(); !(trimmed.startsWith("//") || trimmed.startsWith("*") || trimmed.startsWith("import "))
    }

    @Test fun everyDialogGoesThroughEsvDialog() {
        val raw = Regex("(^|[^A-Za-z.])(Dialog|AlertDialog|BasicAlertDialog|ModalBottomSheet|Popup)\\(")
        val found = sources().filter { it.name != "EsvLocaleHost.kt" }.flatMap { file ->
            code(file).filter { (_, line) -> raw.containsMatchIn(line) && !Regex("fun \\w*\\(").containsMatchIn(line) }
                .filterNot { (_, line) -> file.name == "BrowserScreen.kt" && line.contains("content = guardedContent)") }
                .map { "${file.name}:${it.index + 1}" }
        }
        assertTrue(found.joinToString(), found.isEmpty())
        // EsvAppDialog keeps its pinned raw/private branches; their shared content re-applies the language.
        val browser = File(app, "main/kotlin/com/easysavevideo/app/ui/BrowserScreen.kt").readText()
        assertTrue(browser.contains("CompositionLocalProvider(LocalPrivateInputAdmission provides admission) { EsvWindowLocale(content) }"))
    }

    @Test fun everyDropdownMenuReappliesTheLanguage() {
        val found = sources().flatMap { file ->
            code(file).filter { (_, line) -> Regex("(^|[^A-Za-z])DropdownMenu\\(").containsMatchIn(line) }.filter { (index, _) ->
                file.readLines().drop(index).take(3).none { it.contains("EsvWindowLocale {") }
            }.map { "${file.name}:${it.index + 1}" }
        }
        assertTrue(found.joinToString(), found.isEmpty())
    }

    @Test fun esvDialogReappliesTheCapturedLanguageInsideTheWindow() {
        val host = File(app, "main/kotlin/com/easysavevideo/app/ui/shell/EsvLocaleHost.kt").readText()
        assertTrue(host.contains("val language = LocalEsvAppLanguage.current"))
        assertTrue(host.contains("Dialog(onDismissRequest = onDismissRequest, properties = properties) { EsvLocaleHost(language, content) }"))
        assertTrue(host.contains("CompositionLocalProvider(LocalEsvAppLanguage provides language, LocalContext provides localized,"))
    }
}
