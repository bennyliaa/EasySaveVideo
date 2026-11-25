package com.easysavevideo.app.ui

import org.junit.Assert.*
import org.junit.Test
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

class UnifiedPaginationAndTaskDeleteDialogTest {
    private val appDir = listOf(File("."), File("app")).first { File(it, "src/main/kotlin").isDirectory }

    private fun readStrings(localeDir: String, fileName: String): Map<String, String> {
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder()
            .parse(File(appDir, "src/main/res/$localeDir/$fileName"))
        val nodes = doc.getElementsByTagName("string")
        return (0 until nodes.length).associate { i ->
            val node = nodes.item(i)
            node.attributes.getNamedItem("name").nodeValue to node.textContent
        }
    }

    @Test
    fun compactPageWindowHandlesSmallLargeAndClampedRanges() {
        assertEquals(emptyList<Int>(), compactPageWindow(0, 0))
        assertEquals(listOf(0), compactPageWindow(0, 1))
        assertEquals(listOf(0, 1, 2), compactPageWindow(1, 3))
        assertEquals(listOf(0, 1, 2, 3, 4), compactPageWindow(0, 5))
        assertEquals(listOf(0, 1, 2, 3, 4), compactPageWindow(0, 30))
        assertEquals(listOf(0, 1, 2, 3, 4), compactPageWindow(2, 30))
        assertEquals(listOf(1, 2, 3, 4, 5), compactPageWindow(3, 30))
        assertEquals(listOf(12, 13, 14, 15, 16), compactPageWindow(14, 30))
        assertEquals(listOf(25, 26, 27, 28, 29), compactPageWindow(27, 30))
        assertEquals(listOf(25, 26, 27, 28, 29), compactPageWindow(29, 30))
        assertEquals(listOf(0, 1, 2, 3, 4), compactPageWindow(-5, 30))
        // Clamps when inputs exceed range
        assertEquals(listOf(25, 26, 27, 28, 29), compactPageWindow(99, 30))
        // Adaptive 4-page window (start = 11 - 4/2 = 9 -> pages 10..13 displayed as 9..12 zero-indexed)
        assertEquals(listOf(9, 10, 11, 12), compactPageWindow(11, 30, maxButtons = 4))
    }

    @Test
    fun chooseAdaptivePagerButtonCountStepsDownFrom5To4BeforeWrapping() {
        assertEquals(0, chooseAdaptivePagerButtonCount(360f, 180f, { emptyList() }, totalPages = 0))
        assertEquals(3, chooseAdaptivePagerButtonCount(360f, 180f, { c -> List(c) { 23f } }, totalPages = 3))

        // Width accommodates 5 single-digit buttons: 187 + 5*23 + 10*2 = 322 <= 336 - 4
        val fits5 = chooseAdaptivePagerButtonCount(
            availableWidthDp = 336f,
            fixedChromeWidthDp = 187f,
            pageWidthsForCount = { c -> List(c) { 23f } },
            spacingDp = 2f,
            totalPages = 8,
            maxButtons = 5,
            safetyMarginDp = 4f,
        )
        assertEquals(5, fits5)

        // Two-digit buttons + wider [11]/12 chrome exceed 332dp at 5 buttons -> steps cleanly down to 4 buttons.
        val stepsDownTo4 = chooseAdaptivePagerButtonCount(
            availableWidthDp = 336f,
            fixedChromeWidthDp = 198f,
            pageWidthsForCount = { c -> List(c) { 24f } },
            spacingDp = 2f,
            totalPages = 12,
            maxButtons = 5,
            safetyMarginDp = 4f,
        )
        assertEquals(4, stepsDownTo4)

        // Extreme font scale or narrow phone continues stepping down and clamps at 1 when totalPages > 0.
        assertEquals(
            1,
            chooseAdaptivePagerButtonCount(
                availableWidthDp = 180f,
                fixedChromeWidthDp = 200f,
                pageWidthsForCount = { c -> List(c) { 30f } },
                totalPages = 12,
            ),
        )
    }

    @Test
    fun pagerPageSizeChoicesAreRestrictedToThreeTiers() {
        assertEquals(listOf(10, 20, 30), ESV_PAGER_PAGE_SIZE_CHOICES)
    }

    @Test
    fun parsePageJumpTargetParsesClampsAndRejectsInvalidInputs() {
        assertNull(parsePageJumpTarget("", 30))
        assertNull(parsePageJumpTarget("   ", 30))
        assertNull(parsePageJumpTarget("abc", 30))
        assertNull(parsePageJumpTarget("1", 0))
        assertEquals(0, parsePageJumpTarget("0", 30))
        assertEquals(0, parsePageJumpTarget("1", 30))
        assertEquals(14, parsePageJumpTarget("15", 30))
        assertEquals(29, parsePageJumpTarget("30", 30))
        assertEquals(29, parsePageJumpTarget("999", 30))
    }

    @Test
    fun newPaginationTaskDeleteAndCheckpointStringsArePaired() {
        for ((file, keys) in listOf(
            "discovery_visual.xml" to listOf("pager_first", "pager_last", "pager_per_page", "pager_jump_input_desc"),
            "tasks_v3.xml" to listOf("task_v3_delete_video_checkbox", "task_v3_delete_video_warning"),
            "discovery_site_mode.xml" to listOf("discovery_site_mode_clear_scan_record"),
            "settings_mode2_crawl.xml" to listOf(
                "settings_mode2_clear_records_title",
                "settings_mode2_clear_records_count",
                "settings_mode2_clear_records_button",
                "settings_mode2_clear_records_done",
            ),
        )) {
            val en = readStrings("values", file)
            val zh = readStrings("values-zh-rCN", file)
            for (key in keys) {
                assertTrue("Missing EN $key in $file", !en[key].isNullOrBlank())
                assertTrue("Missing ZH $key in $file", !zh[key].isNullOrBlank())
            }
        }
    }

    @Test
    fun unifiedPaginationTaskDeleteAndThreeLineLibraryWiringPresent() {
        val taskScreen = File(appDir, "src/main/kotlin/com/easysavevideo/app/save/SaveTaskScreen.kt").readText()
        assertTrue(taskScreen.contains("EsvPaginationBar("))
        assertTrue(taskScreen.contains("R.string.task_v3_delete_video_checkbox"))
        assertTrue(taskScreen.contains("R.string.task_v3_delete_video_warning"))
        assertTrue(taskScreen.contains("runtime.deleteTasks(ids, true)"))
        assertTrue(taskScreen.contains("runtime.deleteTasks(ids)"))

        val saveStorage = File(appDir, "src/main/kotlin/com/easysavevideo/app/save/storage/AndroidSaveStorage.kt").readText()
        assertTrue(saveStorage.contains("internal fun libraryItemIdsForTasks("))

        val siteModePanel = File(appDir, "src/main/kotlin/com/easysavevideo/app/ui/DiscoverySiteModePanel.kt").readText()
        assertTrue(siteModePanel.contains("EsvPaginationBar("))
        assertTrue(siteModePanel.contains("Mode2ContinueScanButton("))
        assertTrue(siteModePanel.contains("Mode2ChallengeSolutionActions("))
        assertTrue(siteModePanel.contains("ESV_PAGER_PAGE_SIZE_CHOICES"))
        assertTrue(siteModePanel.contains("R.string.discovery_site_mode_clear_scan_record"))
        assertTrue(siteModePanel.contains("R.string.discovery_site_mode_challenge_guide"))
        assertTrue(siteModePanel.contains("R.string.discovery_site_mode_challenge_open_browser"))
        assertTrue(siteModePanel.contains("R.string.discovery_site_mode_challenge_retry"))
        assertTrue(siteModePanel.contains("R.string.discovery_site_mode_challenge_blacklist"))
        assertTrue(siteModePanel.contains("R.string.discovery_site_mode_status_challenge_partial"))

        val discoveryScreen = File(appDir, "src/main/kotlin/com/easysavevideo/app/ui/DiscoveryScreen.kt").readText()
        assertTrue(discoveryScreen.contains("EsvPaginationBar("))
        assertTrue(discoveryScreen.contains("mode2State.restoredEntryUrl"))
        assertTrue(discoveryScreen.contains("controller.lastAutoRestoredMode2Url"))
        assertTrue(discoveryScreen.contains("ESV_PAGER_PAGE_SIZE_CHOICES"))
        assertTrue(discoveryScreen.contains("onOpenChallengeInBrowser"))

        val mode2Controller = File(appDir, "src/main/kotlin/com/easysavevideo/app/discovery/Mode2SiteDiscoveryController.kt").readText()
        assertTrue(mode2Controller.contains("fun clearRestoredEntryUrl()"))

        val browserScreen = File(appDir, "src/main/kotlin/com/easysavevideo/app/ui/BrowserScreen.kt").readText()
        assertTrue(browserScreen.contains("AnimatedVisibility("))
        assertTrue(browserScreen.contains("visible = fullscreenControlsVisible"))
        assertTrue(browserScreen.contains("onFullscreenTap = handleFullscreenVideoTap"))
        assertTrue(browserScreen.contains("FullscreenControlsOverlayPolicy.AUTO_HIDE_DELAY_MS"))
        assertTrue(browserScreen.contains("onFullscreenSave: () -> Unit = onSave"))
        assertTrue(browserScreen.contains("onNavigateBack: (() -> Unit)? = null"))
        val fullscreenOverlay = browserScreen.substringAfter("visible = fullscreenControlsVisible")
        val saveIdx = fullscreenOverlay.indexOf("R.string.browser_v2_save_video")
        val rotateIdx = fullscreenOverlay.indexOf("R.string.player_rotate_landscape")
        val exitIdx = fullscreenOverlay.indexOf("R.string.flow_browserscreen_22")
        assertTrue("Expected fullscreen Save button left of Rotate and Exit", saveIdx > 0 && rotateIdx > saveIdx && exitIdx > rotateIdx)

        val browserHost = File(appDir, "src/main/kotlin/com/easysavevideo/app/browser/SystemBrowserHost.kt").readText()
        assertTrue(browserHost.contains("history.remove(tab.context.tabId)"))
        assertTrue(browserHost.contains("fresh.backFloorMinIndex = 0"))
        assertTrue(browserHost.contains("override fun onPlay(session: GeckoSession, mediaSession: MediaSession)"))
        assertTrue(browserHost.contains("override fun onPause(session: GeckoSession, mediaSession: MediaSession)"))
        assertTrue(browserHost.contains("private fun syncHistoryCapabilities(entry: Entry)"))

        val mainActivity = File(appDir, "src/main/kotlin/com/easysavevideo/app/MainActivity.kt").readText()
        assertTrue(mainActivity.contains("browser.navigateFromList(url); navigate(EsvDestination.BROWSER)"))
        assertTrue(mainActivity.contains("onFullscreenSave = { saves.saveInBackgroundFromFullscreen(browser) }"))
        assertTrue(mainActivity.contains("onNavigateBack = { backTo(EsvDestination.DISCOVER) }"))

        val pendingCards = File(appDir, "src/main/kotlin/com/easysavevideo/app/ui/PendingCandidateCards.kt").readText()
        assertTrue(pendingCards.contains("LocalPendingCandidateGridState"))
        assertTrue(discoveryScreen.contains("LocalPendingCandidateGridState provides pendingGrid"))
        assertTrue(discoveryScreen.contains("gridState = mode2Grid"))

        val visualParts = File(appDir, "src/main/kotlin/com/easysavevideo/app/ui/DiscoveryVisualParts.kt").readText()
        assertTrue(visualParts.contains("BasicTextField("))
        assertTrue(visualParts.contains("parsePageJumpTarget("))
        assertTrue(visualParts.contains("BoxWithConstraints("))
        assertTrue(visualParts.contains("rememberTextMeasurer()"))
        assertTrue(visualParts.contains("chooseAdaptivePagerButtonCount("))
        assertTrue(visualParts.contains("softWrap = false"))

        val libraryScreen = File(appDir, "src/main/kotlin/com/easysavevideo/app/library/LibraryScreen.kt").readText()
        assertTrue(libraryScreen.contains("EsvPaginationBar("))
        assertTrue(libraryScreen.contains("ESV_PAGER_PAGE_SIZE_CHOICES"))
        assertTrue(libraryScreen.contains("resolutionLabel(media)"))

        val taskPagerScreen = File(appDir, "src/main/kotlin/com/easysavevideo/app/save/SaveTaskScreen.kt").readText()
        assertTrue(taskPagerScreen.contains("ESV_PAGER_PAGE_SIZE_CHOICES"))

        val libraryParts = File(appDir, "src/main/kotlin/com/easysavevideo/app/library/LibraryV5Parts.kt").readText()
        assertTrue(libraryParts.contains("sizeAndResolution: String"))
        assertTrue(libraryParts.contains("savedTime: String"))
    }

    @Test
    fun fullscreenControlsOverlayPolicyTogglesWithTapAndPreservesBottomBarClicks() {
        assertTrue(FullscreenControlsOverlayPolicy.nextVisibilityOnTap(currentlyVisible = false, yFraction = 0.4f))
        assertFalse(FullscreenControlsOverlayPolicy.nextVisibilityOnTap(currentlyVisible = true, yFraction = 0.4f))
        assertFalse(FullscreenControlsOverlayPolicy.nextVisibilityOnTap(currentlyVisible = true, yFraction = 0.1f))
        assertTrue(FullscreenControlsOverlayPolicy.nextVisibilityOnTap(currentlyVisible = true, yFraction = 0.85f))
        assertTrue(FullscreenControlsOverlayPolicy.nextVisibilityOnTap(currentlyVisible = true, yFraction = 1.0f))
        assertTrue(FullscreenControlsOverlayPolicy.AUTO_HIDE_DELAY_MS >= 3_000L)
    }
}
