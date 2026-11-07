package com.easysavevideo.app.ui

import com.easysavevideo.app.ui.shell.NAVIGATION_LABEL_MAX_SCALE
import java.io.File
import org.junit.Assert.*
import org.junit.Test

/** V7 B3 findings on emulator-5556 at font scale 1.3 and 2.0. */
class AccessibilityLayoutContractTest {
    private val app = listOf(File("src"), File("app/src")).first { it.isDirectory }
    private fun source(path: String) = File(app, "main/kotlin/com/easysavevideo/app/$path").readText()

    @Test fun navigationLabelsWrapWithoutTruncationAndCapTheirScaleInBarAndRail() {
        val shell = source("ui/shell/EsvAppShell.kt")
        assertEquals(2, Regex("label = \\{ EsvNavigationLabel\\(label\\) \\}").findAll(shell).count())
        assertFalse(shell.contains("softWrap = true) })"))
        assertTrue(shell.contains("textAlign = TextAlign.Center, softWrap = true)"))
        assertFalse(shell.contains("TextOverflow.Ellipsis"))
        assertEquals(1.5f, NAVIGATION_LABEL_MAX_SCALE, 0f)
    }

    @Test fun discoveryChipRowWrapsSoTheStatusToggleIsNeverHalfOffScreen() {
        val parts = source("ui/DiscoveryVisualParts.kt")
        val row = parts.substringAfter("internal fun DiscoveryFilterChipRow(").substringBefore("/** One radio row")
        assertTrue(row.contains("FlowRow(Modifier.fillMaxWidth()"))
        assertFalse(row.contains("horizontalScroll"))
        assertTrue(row.contains("trailing()"))
    }

    @Test fun readingOrderIsLeftToComposeGeometricTraversal() {
        // No page overrides traversal; Compose sorts nodes top-to-bottom for TalkBack (top bar, body, navigation).
        val overrides = File(app, "main/kotlin").walkTopDown().filter { it.isFile && it.extension == "kt" }
            .filter { f -> f.readText().let { it.contains("traversalIndex") || it.contains("isTraversalGroup") } }.map { it.name }.toList()
        assertTrue(overrides.joinToString(), overrides.isEmpty())
    }
}
