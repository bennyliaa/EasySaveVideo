package com.easysavevideo.app.ui

import androidx.compose.ui.unit.dp
import com.easysavevideo.app.ui.shell.intensitySegmentMinWidth
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/** UI follow-ups after V7 (manager, 2026-11-07): new-tab wording, new-tab button spacing, intensity wrapping. */
class UiFollowUpFixesTest {
    private val app = listOf(File("src"), File("app/src")).first { it.isDirectory }
    private fun source(path: String) = File(app, "main/kotlin/com/easysavevideo/app/$path").readText()
    private fun strings(locale: String, file: String) = DocumentBuilderFactory.newInstance().newDocumentBuilder()
        .parse(File(app, "main/res/$locale/$file")).getElementsByTagName("string")
        .let { n -> (0 until n.length).associate { n.item(it).attributes.getNamedItem("name").nodeValue to n.item(it).textContent } }

    @Test fun newTabUsesOneResourceForTheTabTitleAndTheTabStripButton() {
        val browser = source("ui/BrowserScreen.kt")
        assertEquals(2, Regex("""R\.string\.flow_new_tab\b""").findAll(browser).count())
        assertFalse(browser.contains("R.string.flow_browserscreen_4)"))
        for (locale in listOf("values", "values-zh-rCN")) assertFalse(strings(locale, "flow_strings.xml").containsKey("flow_browserscreen_4"))
        assertEquals("新标签", strings("values-zh-rCN", "flow_states.xml").getValue("flow_new_tab"))
        // The plus sign is an icon, not part of the copy.
        assertTrue(browser.contains("Icon(EsvGlyphs.plus, contentDescription = null, Modifier.size(visuals.iconSize))"))
    }

    @Test fun wrappedNewTabModeButtonsKeepVerticalSkinKitSpacing() {
        val browser = source("ui/BrowserScreen.kt")
        val row = browser.substringBefore("NewTabInputMode.AUTO -> R.string.new_tab_auto").takeLast(1000)
        assertTrue(row.contains("FlowRow(horizontalArrangement = Arrangement.spacedBy(visuals.spacingSmall),"))
        assertTrue(row.contains("verticalArrangement = Arrangement.spacedBy(visuals.spacingSmall)"))
    }

    @Test fun intensitySegmentsFallBackToADropdownWhenOneLineLabelsCannotFit() {
        assertEquals(120.dp, intensitySegmentMinWidth(1f))
        assertEquals(120.dp, intensitySegmentMinWidth(0.85f))
        assertEquals(240.dp, intensitySegmentMinWidth(2f))
        // Tablet sidebar (~300dp) < 3 x 120dp -> dropdown; a 392dp phone at 1x keeps segments; 2x phone -> dropdown.
        assertTrue(300.dp < intensitySegmentMinWidth(1f) * 3)
        assertFalse(392.dp < intensitySegmentMinWidth(1f) * 3)
        assertTrue(392.dp < intensitySegmentMinWidth(2f) * 3)
        val controls = source("ui/shell/DiscoveryParameterControls.kt")
        val intensity = controls.substringAfter("internal fun DiscoveryIntensitySegmented(").substringBefore("internal fun intensitySegmentMinWidth")
        assertTrue(intensity.contains("val narrow = maxWidth < intensitySegmentMinWidth(fontScale) * modes.size"))
        assertTrue(intensity.contains("stringResource(R.string.disc7_intensity_change, current), onSelect)"))
        assertFalse(intensity.contains("maxLines"))
        assertFalse(intensity.contains("TextOverflow"))
        for (locale in listOf("values", "values-zh-rCN"))
            assertTrue(strings(locale, "discovery_controls_v7.xml").getValue("disc7_intensity_change").contains("%1\$s"))
    }
}
