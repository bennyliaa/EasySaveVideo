package com.easysavevideo.app.ui

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Contract tests for the redesigned Discover Options UI helpers, resources, and SkinKit compliance. */
class DiscoveryOptionsUiContractTest {
    private val appRoot = listOf(File("src"), File("app/src")).first { it.isDirectory }
    private val buildFile = listOf(File("build.gradle.kts"), File("app/build.gradle.kts")).first { it.isFile }

    private fun resources(folder: String): Map<String, String> {
        val factory = DocumentBuilderFactory.newInstance()
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
        val nodes = factory.newDocumentBuilder()
            .parse(File(appRoot, "main/res/$folder/discovery_options.xml"))
            .getElementsByTagName("string")
        return (0 until nodes.length).associate { index ->
            nodes.item(index).let { it.attributes.getNamedItem("name").nodeValue to it.textContent }
        }
    }

    @Test fun pairedResourcesHaveMatchingKeysFormatArgumentsAndActiveReferences() {
        val en = resources("values")
        val zh = resources("values-zh-rCN")
        assertEquals(30, en.size)
        assertEquals(en.keys, zh.keys)
        val placeholders = Regex("%[0-9]+\\$[ds]")
        val sources = listOf(
            File(appRoot, "main/kotlin/com/easysavevideo/app/ui/DiscoveryScreen.kt").readText(),
            File(appRoot, "main/kotlin/com/easysavevideo/app/ui/VerificationServiceSettings.kt").readText(),
        ).joinToString("\n")
        for (key in en.keys) {
            assertTrue(key, en.getValue(key).isNotBlank())
            assertTrue(key, zh.getValue(key).isNotBlank())
            assertEquals(
                key,
                placeholders.findAll(en.getValue(key)).map { it.value }.toList(),
                placeholders.findAll(zh.getValue(key)).map { it.value }.toList(),
            )
            assertFalse(key, en.getValue(key).any { it in '\u4e00'..'\u9fff' })
            assertTrue("Missing reference to R.string.$key", sources.contains("R.string.$key"))
        }
    }

    @Test fun optionsUiComponentsPreserveTouchTargetsSemanticsAndSkinKitDiscipline() {
        val ui = File(appRoot, "main/kotlin/com/easysavevideo/app/ui/DiscoveryOptionsUi.kt").readText()
        val power = File(appRoot, "main/kotlin/com/easysavevideo/app/ui/DiscoveryPowerControls.kt").readText()
        for (text in listOf(ui, power)) {
            assertFalse("Hardcoded color found", Regex("""Color\(\s*0x""").containsMatchIn(text))
            assertFalse("Forbidden traversal override found", text.contains("traversalIndex") || text.contains("isTraversalGroup"))
            assertFalse("Hardcoded CJK literal found", Regex("\"[^\"\\n]*[\\u4e00-\\u9fff][^\"\\n]*\"").containsMatchIn(text))
        }
        assertTrue(ui.contains("heightIn(min = 48.dp)"))
        assertTrue(ui.contains("heightIn(min = 52.dp)"))
        assertTrue(ui.contains("heightIn(min = 56.dp)"))
        assertTrue(ui.contains("Role.Checkbox"))
        assertTrue(ui.contains("Role.Switch"))
        assertTrue(ui.contains("Role.RadioButton"))
        assertTrue(ui.contains("DiscoveryOptionsSourceChip"))
        assertTrue(ui.contains("DiscoveryOptionsSwitchRow"))
        assertTrue(ui.contains("DiscoveryOptionsSectionCard"))
        assertTrue(ui.contains("DiscoveryOptionsAdvancedToggle"))
    }

    @Test fun gradleRegistersDiscoveryOptionsResourcesAndKotlinSourcesAsContractInputs() {
        val buildText = buildFile.readText()
        for (entry in listOf(
            "\"discovery_options.xml\"",
            "\"src/main/kotlin/com/easysavevideo/app/ui/DiscoveryOptionsUi.kt\"",
            "\"src/main/kotlin/com/easysavevideo/app/ui/DiscoveryPowerControls.kt\"",
            "\"src/main/kotlin/com/easysavevideo/app/ui/DiscoveryScreen.kt\"",
            "\"src/main/kotlin/com/easysavevideo/app/ui/VerificationServiceSettings.kt\"",
        )) {
            assertTrue("Missing Gradle contract input: $entry", buildText.contains(entry))
        }
    }
}
