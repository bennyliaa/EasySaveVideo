package com.easysavevideo.app.ui.shell

import com.easysavevideo.app.R
import com.easysavevideo.app.entitlements.FeatureEntitlementExplanation
import com.easysavevideo.app.entitlements.PlannedEntitlementModule
import com.easysavevideo.app.licenses.BUNDLED_NOTICE_ASSETS
import com.easysavevideo.app.recording.RecordingStartBlocker
import com.easysavevideo.app.recording.recordingStartBlockers
import com.easysavevideo.core.domain.FeatureGate
import com.easysavevideo.core.model.EntitlementSourceState
import com.easysavevideo.core.model.Feature
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.*
import org.junit.Test

/** V6 (PPT 21–24) settings grouping, entitlement honesty, notices and recording start reasons. */
class SettingsV6ContractTest {
    private val main = listOf(File("src/main"), File("app/src/main")).first { it.isDirectory }
    private fun source(path: String) = File(main, "kotlin/com/easysavevideo/app/$path").readText()

    @Test fun groupsFollowThePptOrderWithBrowserAfterDiscoveryAndCoverEveryCategoryOnce() {
        assertEquals(listOf(SettingsGroup.DISCOVERY, SettingsGroup.BROWSER, SettingsGroup.SAVE, SettingsGroup.RECORD_EDIT,
            SettingsGroup.PRIVATE_SPACE, SettingsGroup.PRIVACY, SettingsGroup.ENTITLEMENTS, SettingsGroup.APPEARANCE,
            SettingsGroup.ABOUT), SettingsGroup.entries)
        val placed = SettingsGroup.entries.flatMap { it.categories }
        assertEquals(SettingsCategory.entries.toSet(), placed.toSet())
        assertEquals(placed.size, placed.toSet().size)
        assertEquals(SettingsGroup.entries.size, SettingsGroup.entries.map { settingsGroupTitle(it) }.toSet().size)
        assertEquals(SettingsGroup.entries.size, SettingsGroup.entries.map { settingsGroupSubtitle(it) }.toSet().size)
        // Phone: list first, then one group; tablet: a group is always shown, Back exits.
        assertNull(settingsGroupPresentation(null, false).active)
        assertEquals(SettingsGroup.DISCOVERY, settingsGroupPresentation(null, true).active)
        val phone = settingsGroupPresentation(SettingsGroup.ABOUT.key, false)
        assertEquals(SettingsBackAction.CATEGORIES, settingsGroupBackAction(false, phone))
        assertEquals(SettingsBackAction.EXIT, settingsGroupBackAction(false, settingsGroupPresentation(SettingsGroup.ABOUT.key, true)))
        assertEquals(SettingsBackAction.CLOSE_NOTICES, settingsGroupBackAction(true, phone))
        val screen = source("ui/shell/EsvSettingsScreen.kt")
        assertTrue(screen.contains("if(group==SettingsGroup.PRIVATE_SPACE) privacy(PrivacySection.PRIVATE_SPACE)"))
        assertTrue(screen.contains("SettingsCategory.PRIVACY -> privacy(PrivacySection.DATA)"))
        val activity = source("MainActivity.kt").substringAfter("privacy = { section ->").substringBefore("onSources = ::openProviderManagement")
        assertTrue(activity.indexOf("if (section == com.easysavevideo.app.ui.shell.PrivacySection.DATA) {") <
            activity.indexOf("VaultAutoLockSettingsDetail("))
    }

    @Test fun releaseCardsCanOnlySayUnknownOrUnavailableAndDebugResultsAreMarked() {
        for (status in FeatureEntitlementExplanation.entries) for (state in listOf(null) + EntitlementSourceState.entries) {
            val release = entitlementCardStatus(status, simulated = false, source = state)
            assertTrue("$status/$state", release == R.string.set6_status_unknown || release == R.string.set6_status_unavailable)
            val debug = entitlementCardStatus(status, simulated = true, source = state)
            assertTrue("$status/$state", debug in setOf(R.string.set6_status_sim_satisfied, R.string.set6_status_sim_not, R.string.set6_status_sim_unknown))
        }
        assertEquals(R.string.set6_status_unavailable, entitlementCardStatus(FeatureEntitlementExplanation.SATISFIED, false, EntitlementSourceState.UNAVAILABLE))
        for (locale in listOf("values", "values-zh-rCN")) {
            val copy = resources(locale)
            for (key in listOf("set6_status_sim_satisfied", "set6_status_sim_not", "set6_status_sim_unknown"))
                assertTrue("$locale/$key", copy.getValue(key).startsWith("Debug "))
            for (key in listOf("set6_status_unknown", "set6_status_unavailable"))
                assertFalse("$locale/$key", copy.getValue(key).contains("Debug"))
        }
        // The page passes the real build flag; only Debug can simulate.
        assertTrue(source("MainActivity.kt").contains("EntitlementSettingsDetail(generation, BuildConfig.DEBUG"))
    }

    @Test fun noPurchaseOrUpdateControlIsActionable() {
        val page = source("ui/shell/EntitlementSettingsDetail.kt")
        assertTrue(page.contains("EsvButton(stringResource(R.string.set6_restore), onClick = {}, enabled = false)"))
        for (bad in listOf("purchase(", "restore(", "priceLabel", "R.string.set6_status_sim_satisfied) }")) assertFalse(bad, page.contains(bad))
        val sources = source("ui/ProviderManagementScreen.kt")
        assertTrue(sources.contains("EsvButton(stringResource(R.string.set6_check_updates), onClick = {}, enabled = false)"))
        assertTrue(sources.contains("EsvButton(stringResource(R.string.set6_update_all), onClick = {}, enabled = false)"))
        // Release source set: no purchase SDK, fake source or unlock control.
        val release = File(main.parentFile, "release").walkTopDown().filter { it.isFile }.joinToString("\n") { it.readText() }
        for (bad in listOf("FakeEntitlementSource", "purchase(", "launchBillingFlow", "GrantState.ACTIVE")) assertFalse(bad, release.contains(bad))
    }

    @Test fun moduleContentsComeFromTheCodeMappingAndFreeFeaturesNeedNothing() {
        val gate = FeatureGate()
        for (feature in listOf(Feature.BROWSER, Feature.DIRECT_SAVE, Feature.MEDIA_LIBRARY, Feature.VAULT))
            assertTrue(feature.name, gate.requiredEntitlements(feature).isEmpty())
        PlannedEntitlementModule.entries.flatMap { it.features }.forEach { assertTrue(it.name, gate.requiredEntitlements(it).isNotEmpty()) }
        assertEquals(listOf(Feature.STREAM_SAVE, Feature.RECORD_SAVE), PlannedEntitlementModule.SAVE_PRO.features)
        assertEquals(listOf(Feature.SEGMENT_RECORDING, Feature.REGION_RECORDING, Feature.VIDEO_CROP, Feature.VIDEO_MERGE,
            Feature.VIDEO_COMPRESS), PlannedEntitlementModule.VIDEO_TOOLS_PRO.features)
        assertTrue(source("ui/shell/EntitlementSettingsDetail.kt").contains("PlannedEntitlementModule.entries.forEach { module ->"))
    }

    @Test fun theNoticesPageListsEveryBundledNoticeAsset() {
        val assets = File(main, "assets").listFiles().orEmpty().filter { it.extension == "txt" }.map { it.name }.toSet()
        assertEquals(assets, BUNDLED_NOTICE_ASSETS.toSet())
        assertEquals("third-party-notices.txt", BUNDLED_NOTICE_ASSETS.first())
        assertTrue(source("licenses/ThirdPartyNotices.kt").contains("BUNDLED_NOTICE_ASSETS.flatMap { asset ->"))
    }

    @Test fun recordingStartReasonsAreTheRealBlockersAndNeverRetainedGroups() {
        assertEquals(listOf(RecordingStartBlocker.CHOOSE_AUDIO), recordingStartBlockers(false, false, true, true, false))
        assertEquals(emptyList<RecordingStartBlocker>(), recordingStartBlockers(false, false, true, true, true))
        assertEquals(listOf(RecordingStartBlocker.NOT_READY, RecordingStartBlocker.CONFIRM_REGION, RecordingStartBlocker.CHOOSE_AUDIO),
            recordingStartBlockers(true, false, false, false, false))
        assertEquals(listOf(RecordingStartBlocker.CHOOSE_AUDIO), recordingStartBlockers(true, true, true, false, false))
        val screen = source("recording/RecordingScreen.kt")
        assertFalse(screen.substringAfter("fun recordingStartBlockers(").substringBefore("internal fun recordingStartBlockerResource").contains("retained"))
    }

    @Test fun v6CopyIsPairedAndEnglishHasNoChinese() {
        val en = resources("values"); val zh = resources("values-zh-rCN")
        assertEquals(en.keys, zh.keys)
        val placeholder = Regex("%[0-9]+\\$[sd]")
        for (key in en.keys) {
            assertEquals(key, placeholder.findAll(en.getValue(key)).map { it.value }.toList(), placeholder.findAll(zh.getValue(key)).map { it.value }.toList())
            assertFalse(key, en.getValue(key).any { it in '一'..'鿿' })
        }
    }

    private fun resources(locale: String): Map<String, String> {
        val factory = DocumentBuilderFactory.newInstance()
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
        val nodes = factory.newDocumentBuilder().parse(File(main, "res/$locale/settings_v6.xml")).getElementsByTagName("string")
        return (0 until nodes.length).associate { nodes.item(it).attributes.getNamedItem("name").nodeValue to nodes.item(it).textContent }
    }
}
