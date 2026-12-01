package com.easysavevideo.app.ui

import com.easysavevideo.app.discovery.Mode2StatusKind
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.*
import org.junit.Test

/** Source, resource, and wiring contracts for Phase 2.5 blacklist management and Mode 2 site search UI. */
class DiscoveryBlacklistAndSiteModeContractTest {
    private val appRoot = listOf(File("src"), File("app/src")).first { it.isDirectory }.parentFile
    private fun mainSource(path: String) = File(appRoot, "src/main/kotlin/com/easysavevideo/app/$path").readText()

    private fun xmlStrings(locale: String, fileName: String): Map<String, String> {
        val factory = DocumentBuilderFactory.newInstance()
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
        val nodes = factory.newDocumentBuilder()
            .parse(File(appRoot, "src/main/res/$locale/$fileName"))
            .getElementsByTagName("string")
        return (0 until nodes.length).associate { i ->
            val node = nodes.item(i)
            node.attributes.getNamedItem("name").nodeValue to node.textContent
        }
    }

    @Test fun blacklistAndSiteModePairedResourcesMatchKeysPlaceholdersAndAreRegistered() {
        val build = File(appRoot, "build.gradle.kts").readText()
        val placeholders = Regex("%[0-9]+\\$[ds]")
        val sources = listOf(
            mainSource("ui/PendingCandidateCards.kt"),
            mainSource("ui/DiscoverySiteModePanel.kt"),
            mainSource("ui/DiscoveryScreen.kt"),
        ).joinToString("\n")
        for (fileName in listOf("discovery_blacklist.xml", "discovery_site_mode.xml")) {
            val en = xmlStrings("values", fileName)
            val zh = xmlStrings("values-zh-rCN", fileName)
            assertTrue(fileName, en.isNotEmpty())
            assertEquals(fileName, en.keys, zh.keys)
            assertTrue("Gradle missing $fileName", build.contains("\"$fileName\""))
            for (key in en.keys) {
                assertTrue(key, en.getValue(key).isNotBlank())
                assertTrue(key, zh.getValue(key).isNotBlank())
                assertEquals(
                    key,
                    placeholders.findAll(en.getValue(key)).map { it.value }.toList(),
                    placeholders.findAll(zh.getValue(key)).map { it.value }.toList(),
                )
                assertFalse(key, en.getValue(key).any { it in '\u4e00'..'\u9fff' })
                assertTrue("Unused resource R.string.$key", sources.contains("R.string.$key"))
            }
        }
        assertTrue(build.contains("\"src/main/kotlin/com/easysavevideo/app/ui/DiscoverySiteModePanel.kt\""))
    }

    @Test fun controllerBindsBlacklistPipelineCoordinatorImmediateRemovalAndMode2Lifecycle() {
        val controller = mainSource("discovery/AndroidDiscoveryController.kt")
        assertTrue(controller.contains("val blacklistStore = SiteBlacklistStore(appContext)"))
        assertTrue(controller.contains("val mode2SiteController = Mode2SiteDiscoveryController(appContext, blacklistStore)"))
        assertTrue(controller.contains("blacklistedDomains = { blacklistStore.blockedDomains }"))
        assertTrue(controller.contains("c.applyBlacklist(blacklistStore.blockedDomains)"))
        assertTrue(controller.contains("c.applyBlacklist(currentBlocked)"))
        assertFalse(controller.contains("mode2SiteController.removeBlacklisted("))
        assertTrue(controller.contains("!blacklistStore.isBlockedUrl(candidate.canonicalPageUrl)"))
        assertTrue(controller.contains("fun addBlacklistedDomain(urlOrHost: String): String?"))
        assertTrue(controller.contains("fun removeBlacklistedDomain(domain: String): Boolean"))
        assertTrue(controller.contains("fun clearBlacklistedDomains()"))
        assertTrue(controller.contains("mode2SiteController.pause()"))
        assertTrue(controller.contains("mode2SiteController.close()"))
    }

    @Test fun discoveryScreenWiresLongPressBlacklistDialogManagementSectionAndMode2Routing() {
        val screen = mainSource("ui/DiscoveryScreen.kt")
        // Long press extracts the webpage's root domain across Provider results, candidates, and Mode 2 video cards.
        assertTrue(screen.contains("SiteBlacklistPolicy.extractRootDomain(urlOrHost)"))
        assertTrue(screen.contains("onLongClick = { requestBlacklistConfirmResult(result) }"))
        assertTrue(screen.contains("onLongClick = { candidate ->"))
        assertTrue(screen.contains("requestBlacklistConfirm(candidate.canonicalPageUrl, candidate.sourceReported?.title)"))
        assertTrue(screen.contains("onLongClickItem = { item ->"))
        assertTrue(screen.contains("requestBlacklistConfirm(item.pageUrl, item.title)"))
        assertFalse(screen.contains("onBlacklistChallengeHost"))
        val sitePanelCall = screen.substringAfter("DiscoverySiteModePanel(").substringBefore("gridState = mode2Grid")
        assertFalse(sitePanelCall.contains("blacklistStore.isBlockedUrl("))
        assertTrue(screen.contains("blacklistConfirm?.let { target -> EsvDialog("))
        assertTrue(screen.contains("controller.addBlacklistedDomain(target.domain)"))

        // Options management card for blacklist.
        assertTrue(screen.contains("R.string.discovery_blacklist_section_title"))
        assertTrue(screen.contains("controller.removeBlacklistedDomain(domain)"))
        assertTrue(screen.contains("controller.clearBlacklistedDomains()"))

        // Mode 1 vs Mode 2 switcher, address submission, and keyword search.
        assertTrue(screen.contains("controller.setSiteSearchMode(index == 1)"))
        assertTrue(screen.contains("controller.mode2SiteController.startSiteCrawl(renderedAddress)"))
        assertTrue(screen.contains("controller.mode2SiteController.searchKeyword(draft.query, renderedAddress)"))
        assertTrue(screen.contains("DiscoverySiteModePanel("))
    }

    @Test fun siteModePanelMapsEveryStatusKindUsesSkinKitTokensAndDisallowsArbitraryImageFetch() {
        val panel = mainSource("ui/DiscoverySiteModePanel.kt")
        for (kind in Mode2StatusKind.entries) {
            assertTrue("Missing Mode2StatusKind.${kind.name} handling", panel.contains("Mode2StatusKind.${kind.name}"))
        }
        assertTrue(panel.contains(".combinedClickable("))
        assertFalse(panel.contains(".clickable("))
        assertTrue(panel.contains("onClick = { onOpenItem(item) }"))
        assertTrue(panel.contains("onLongClickItem"))
        val itemsIdx = panel.indexOf("items(pagedItems, key = { it.id })")
        val continueBtnIdx = panel.indexOf("Mode2ContinueScanButton(")
        assertTrue(
            "Expected Mode2ContinueScanButton below items(pagedItems)",
            itemsIdx > 0 && continueBtnIdx > itemsIdx,
        )
        assertFalse(panel.contains("discovery_site_mode_challenge_blacklist"))
        assertFalse(panel.contains("SITE_BLACKLISTED"))
        assertTrue(panel.contains("RoundedCornerShape(v.cardCorner)"))
        assertFalse(panel.contains("AsyncImage("))
        assertFalse(Regex("""Color\(\s*0x""").containsMatchIn(panel))
        assertFalse(panel.any { it in '\u4e00'..'\u9fff' })
    }

    @Test fun mode2HeaderStaysFullAndLockedResourceFilesKeepExactKeyCounts() {
        assertEquals(DiscoveryHeaderMode.FULL, discoveryHeaderMode(320f, 240f, hasSubmittedQuery = false, newTab = false, userExpanded = false))
        val screen = mainSource("ui/DiscoveryScreen.kt")
        assertTrue(screen.contains("hasSubmittedQuery = state.profile.query.isNotBlank() && !siteSearchMode"))

        val lockedCounts = mapOf(
            "discovery_address.xml" to 5,
            "discovery_options.xml" to 30,
            "video_presence.xml" to 3,
            "browser_js_dialog.xml" to 10,
        )
        for ((fileName, expectedCount) in lockedCounts) {
            for (locale in listOf("values", "values-zh-rCN")) {
                assertEquals("$locale/$fileName", expectedCount, xmlStrings(locale, fileName).size)
            }
        }
    }
}
