package com.easysavevideo.app.ui.shell

import com.easysavevideo.core.model.AppSettings
import com.easysavevideo.core.model.DiscoverySettings
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.*
import org.junit.Test

class Mode2CrawlSettingsTest {
    private fun path(relative: String): Path = Path.of(relative).takeIf(Files::exists) ?: Path.of("app", relative)
    private fun read(relative: String) = String(Files.readAllBytes(path(relative)), Charsets.UTF_8)

    @Test fun mode2SettingsValidationBoundsAndClampingWorkCorrectly() {
        val defaults = DiscoverySettings()
        assertEquals(24, defaults.mode2MaxPages)
        assertEquals(16, defaults.mode2MaxMainSitePages)
        assertEquals(25, defaults.mode2RoundTimeoutSeconds)

        for (badPages in listOf(7, 101)) {
            assertThrows(IllegalArgumentException::class.java) { DiscoverySettings(mode2MaxPages = badPages) }
            assertThrows(IllegalArgumentException::class.java) { SettingsEdit.DiscoveryMode2MaxPagesSet(badPages) }
        }
        for (badMain in listOf(3, 81)) {
            assertThrows(IllegalArgumentException::class.java) { DiscoverySettings(mode2MaxMainSitePages = badMain) }
            assertThrows(IllegalArgumentException::class.java) { SettingsEdit.DiscoveryMode2MaxMainSitePagesSet(badMain) }
        }
        for (badTimeout in listOf(9, 121)) {
            assertThrows(IllegalArgumentException::class.java) { DiscoverySettings(mode2RoundTimeoutSeconds = badTimeout) }
            assertThrows(IllegalArgumentException::class.java) { SettingsEdit.DiscoveryMode2TimeoutSecondsSet(badTimeout) }
        }

        val initial = AppSettings(discovery = DiscoverySettings(mode2MaxPages = 32, mode2MaxMainSitePages = 24, mode2RoundTimeoutSeconds = 30))
        // Reducing maxPages clamps mode2MaxMainSitePages down automatically.
        val shrunk = SettingsEdit.DiscoveryMode2MaxPagesSet(12).applyTo(initial)
        assertEquals(12, shrunk.discovery.mode2MaxPages)
        assertEquals(12, shrunk.discovery.mode2MaxMainSitePages)
        // Trying to set main-site pages higher than maxPages clamps to maxPages.
        val clampedMain = SettingsEdit.DiscoveryMode2MaxMainSitePagesSet(20).applyTo(shrunk)
        assertEquals(12, clampedMain.discovery.mode2MaxMainSitePages)
        val timeoutUpdated = SettingsEdit.DiscoveryMode2TimeoutSecondsSet(60).applyTo(clampedMain)
        assertEquals(60, timeoutUpdated.discovery.mode2RoundTimeoutSeconds)
    }

    @Test fun choicesIncludeCurrentNonPresetAndRespectMaxPagesCap() {
        assertEquals(listOf(8, 12, 16, 20, 24, 32, 48, 64, 80, 100), mode2MaxPageChoices(20))
        assertEquals(listOf(4, 8, 12, 16), mode2MainSitePageChoices(16, maxPages = 16))
        assertEquals(listOf(4, 8, 10, 12), mode2MainSitePageChoices(10, maxPages = 12))
        assertEquals(listOf(10, 15, 20, 25, 30, 37, 45, 60, 90, 120), mode2TimeoutSecondChoices(37))
    }

    @Test fun persistenceWiringDetailSectionAndPairedResourcesAreRegistered() {
        val store = read("src/main/kotlin/com/easysavevideo/app/storage/AndroidStores.kt")
        for (key in listOf("discovery_mode2_max_pages", "discovery_mode2_max_main_pages", "discovery_mode2_timeout_sec")) {
            assertTrue("Store missing read/write for $key", Regex("\"$key\"").findAll(store).count() >= 2)
        }
        val detail = read("src/main/kotlin/com/easysavevideo/app/ui/shell/DiscoverySettingsDetail.kt")
        assertTrue(detail.contains("Mode2CrawlSettingsSection(settings, enabled, onEdit)"))

        val build = read("build.gradle.kts")
        assertTrue(build.contains("\"settings_mode2_crawl.xml\""))

        fun strings(locale: String): Map<String, String> {
            val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder()
                .parse(path("src/main/res/$locale/settings_mode2_crawl.xml").toFile())
            val nodes = doc.getElementsByTagName("string")
            return (0 until nodes.length).associate { i ->
                val n = nodes.item(i)
                n.attributes.getNamedItem("name").nodeValue to n.textContent
            }
        }
        val en = strings("values")
        val zh = strings("values-zh-rCN")
        assertEquals(en.keys, zh.keys)
        assertTrue(en.isNotEmpty())
        val format = Regex("%[0-9]+\\$[ds]")
        for (k in en.keys) {
            assertEquals(k, format.findAll(en.getValue(k)).map { it.value }.toList(), format.findAll(zh.getValue(k)).map { it.value }.toList())
            assertFalse(k, en.getValue(k).any { it in '\u4e00'..'\u9fff' })
        }
    }
}
