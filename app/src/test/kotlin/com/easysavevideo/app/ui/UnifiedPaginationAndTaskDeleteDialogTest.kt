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
        assertFalse(siteModePanel.contains("R.string.discovery_site_mode_challenge_blacklist"))
        assertTrue(siteModePanel.contains("R.string.discovery_site_mode_status_challenge_partial"))

        val discoveryScreen = File(appDir, "src/main/kotlin/com/easysavevideo/app/ui/DiscoveryScreen.kt").readText()
        assertTrue(discoveryScreen.contains("EsvPaginationBar("))
        assertFalse(discoveryScreen.contains("lastAutoRestoredMode2Url"))
        assertTrue(discoveryScreen.contains("hasSavedRecordForInput"))
        assertTrue(discoveryScreen.contains("clearCurrentScanRecord(renderedAddress, draft.query)"))
        assertTrue(discoveryScreen.contains("ESV_PAGER_PAGE_SIZE_CHOICES"))
        assertTrue(discoveryScreen.contains("onOpenChallengeInBrowser"))

        val mode2Controller = File(appDir, "src/main/kotlin/com/easysavevideo/app/discovery/Mode2SiteDiscoveryController.kt").readText()
        assertTrue(mode2Controller.contains("fun clearRestoredEntryUrl()"))
        assertTrue(mode2Controller.contains("resumeFromCheckpoint: Boolean = true"))
        assertTrue(mode2Controller.contains("fun hasSavedCheckpointFor("))

        val browserScreen = File(appDir, "src/main/kotlin/com/easysavevideo/app/ui/BrowserScreen.kt").readText()
        assertTrue(browserScreen.contains("AnimatedVisibility("))
        assertTrue(browserScreen.contains("visible = fullscreenControlsVisible"))
        assertTrue(browserScreen.contains("onFullscreenTap = handleFullscreenVideoTap"))
        assertTrue(browserScreen.contains("FullscreenControlsOverlayPolicy.AUTO_HIDE_DELAY_MS"))
        assertTrue(browserScreen.contains("onFullscreenSave: () -> Unit = onSave"))
        assertTrue(browserScreen.contains("onNavigateBack: (() -> Unit)? = null"))
        val fullscreenOverlay = browserScreen.substringAfter("visible = fullscreenControlsVisible")
        val exitIdx = fullscreenOverlay.indexOf("R.string.flow_browserscreen_22")
        val saveIdx = fullscreenOverlay.indexOf("R.string.browser_v2_save_video")
        val rotateIdx = fullscreenOverlay.indexOf("R.string.player_rotate_landscape")
        assertTrue("Expected fullscreen Exit button on far left before Save and Rotate", exitIdx > 0 && saveIdx > exitIdx && rotateIdx > saveIdx)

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

    @Test
    fun nineRequestsUiAndRuntimeContractsPresent() {
        val librarySrc = File(appDir, "src/main/kotlin/com/easysavevideo/app/library/LibraryScreen.kt").readText()
        assertTrue(librarySrc.contains("runtime.takeItemReadRef(media)?.let(onPreview)"))
        assertTrue(librarySrc.contains("libraryDate(media, LocalConfiguration.current.locales[0])"))
        assertFalse(librarySrc.contains("val savedTime = dateLabel(media)"))

        val playerSrc = File(appDir, "src/main/kotlin/com/easysavevideo/app/save/MediaPlayerScreen.kt").readText()
        assertTrue(playerSrc.contains("R.string.player_loop_mode_loop"))
        assertTrue(playerSrc.contains("R.string.player_loop_mode_single"))

        val browserSrc = File(appDir, "src/main/kotlin/com/easysavevideo/app/ui/BrowserScreen.kt").readText()
        assertTrue(browserSrc.contains("R.string.player_loop_mode_loop"))
        assertTrue(browserSrc.contains("R.string.player_loop_mode_single"))
        assertTrue(browserSrc.contains("onFullscreenDoubleTap"))

        val gestureSrc = File(appDir, "src/main/kotlin/com/easysavevideo/app/ui/FullscreenVideoGestureLayout.kt").readText()
        assertTrue(gestureSrc.contains("onFullscreenDoubleTap"))

        val mainSrc = File(appDir, "src/main/kotlin/com/easysavevideo/app/MainActivity.kt").readText()
        assertTrue(mainSrc.contains("saves.completionToast"))
        assertTrue(mainSrc.contains("AppLogAndCacheSettingsSection"))

        val geckoSrc = File(appDir, "src/main/kotlin/com/easysavevideo/app/browser/gecko/GeckoRuntimeOwner.kt").readText()
        assertTrue(geckoSrc.contains(".debugLogging(false)"))
    }

    @Test
    fun fiveBugsFullscreenIsolationNoticeResetAndBackHistoryContractsPresent() {
        val gestureSrc = File(appDir, "src/main/kotlin/com/easysavevideo/app/ui/FullscreenVideoGestureLayout.kt").readText()
        val intercept = gestureSrc.substringAfter("override fun onInterceptTouchEvent(").substringBefore("override fun onTouchEvent(")
        assertTrue(intercept.contains("return fullscreenActive && targetView != null"))
        assertTrue(gestureSrc.contains("MotionEvent.ACTION_DOWN ->"))
        assertTrue(gestureSrc.contains("MotionEvent.ACTION_POINTER_UP ->"))

        val contentJs = File(appDir, "src/main/assets/esv-gecko-bridge/content.js").readText()
        assertTrue(contentJs.contains("function applyFullscreenControlSuppression(hide)"))
        assertTrue(contentJs.contains("document.addEventListener('fullscreenchange'"))
        assertTrue(contentJs.contains("msg.cmd === 'setFullscreenControlsHidden'"))
        assertTrue(contentJs.contains("v.controls = false"))

        val bridgeSrc = File(appDir, "src/main/kotlin/com/easysavevideo/app/browser/gecko/GeckoPageBridge.kt").readText()
        assertTrue(bridgeSrc.contains("fun setFullscreenControlsHidden("))
        assertTrue(bridgeSrc.contains("\"fullscreenControlsResult\""))

        val browserScreen = File(appDir, "src/main/kotlin/com/easysavevideo/app/ui/BrowserScreen.kt").readText()
        assertTrue(browserScreen.contains("val canGoBackInTab = browser.selectedCanGoBack() && browser.selectedView() != null"))
        assertTrue(browserScreen.contains("val noticePageKey ="))
        assertTrue(browserScreen.contains("onDismissSaveNotice()"))
        assertTrue(browserScreen.contains("val bottomBarInteraction = remember { MutableInteractionSource() }"))

        val mainSrc = File(appDir, "src/main/kotlin/com/easysavevideo/app/MainActivity.kt").readText()
        assertTrue(mainSrc.contains("saves.dismissNotice(); browser.dismissNotice()"))
    }

    @Test
    fun fourRefinementsScrubBarEarlyBackBlacklistScopeAndTopSaveToastsContractsPresent() {
        val browserScreen = File(appDir, "src/main/kotlin/com/easysavevideo/app/ui/BrowserScreen.kt").readText()
        assertTrue(browserScreen.contains("FullscreenVideoScrubBar("))
        assertTrue(browserScreen.contains("activeColor = visuals.colors.accent"))
        assertTrue(browserScreen.contains("val thumbRadius = (if (dragging) 7.dp else 5.dp).toPx()"))
        assertFalse(browserScreen.contains("Slider("))
        assertFalse(browserScreen.contains("activeFullscreenSaveToast"))

        val mainSrc = File(appDir, "src/main/kotlin/com/easysavevideo/app/MainActivity.kt").readText()
        val toastSection = mainSrc.substringAfter("val globalCompletionToast = saves.completionToast")
            .substringBefore("LaunchedEffect(browser.state.selectedTab")
        assertTrue(toastSection.contains("val globalFullscreenSaveToast = saves.fullscreenSaveToast"))
        assertTrue(toastSection.contains("GlobalSaveToastPill("))
        assertTrue(toastSection.contains("Alignment.TopCenter"))
        assertEquals(2, Regex("delay\\(3_000L\\)").findAll(toastSection).count())
        assertFalse(toastSection.contains("delay(2_000L)"))

        val hostSrc = File(appDir, "src/main/kotlin/com/easysavevideo/app/browser/SystemBrowserHost.kt").readText()
        assertTrue(hostSrc.contains("inTabBackStack"))
        assertTrue(hostSrc.contains("private fun nativeGeckoCanGoBack("))
        assertTrue(hostSrc.contains("private fun captureOriginUrlForInTabNavigation("))
        assertTrue(hostSrc.contains("private fun pushInTabBackOrigin("))
        assertTrue(hostSrc.contains("private fun navigateBackToUncommittedOrigin("))
        assertTrue(hostSrc.contains("backCapabilityRevision"))

        val mode2Controller = File(appDir, "src/main/kotlin/com/easysavevideo/app/discovery/Mode2SiteDiscoveryController.kt").readText()
        assertFalse(mode2Controller.contains("SiteBlacklistPolicy.isBlocked("))
        assertTrue(mode2Controller.contains("blockedDomains = { emptySet() }"))

        val manifestJson = File(appDir, "src/main/assets/esv-gecko-bridge/manifest.json").readText()
        assertTrue(manifestJson.contains("\"all_frames\": true"))

        val contentJs = File(appDir, "src/main/assets/esv-gecko-bridge/content.js").readText()
        assertTrue(contentJs.contains("data-esv-fs-root"))
        assertTrue(contentJs.contains("data-esv-fs-keep"))
        assertTrue(contentJs.contains("IS_TOP_FRAME"))
        assertTrue(contentJs.contains("MutationObserver"))

        val backgroundJs = File(appDir, "src/main/assets/esv-gecko-bridge/background.js").readText()
        assertTrue(backgroundJs.contains("forwardFsCmd"))
        assertTrue(backgroundJs.contains("esvSubframeFsCmd"))
    }

    @Test
    fun searchPagerNoRatioUnifiedSaveSubscriptionAndListBackContracts() {
        val discoveryScreen = File(appDir, "src/main/kotlin/com/easysavevideo/app/ui/DiscoveryScreen.kt").readText()
        val siteModePanel = File(appDir, "src/main/kotlin/com/easysavevideo/app/ui/DiscoverySiteModePanel.kt").readText()
        assertTrue(discoveryScreen.contains("showPageRatio = false"))
        assertTrue(siteModePanel.contains("showPageRatio = false"))

        val settingsScreen = File(appDir, "src/main/kotlin/com/easysavevideo/app/ui/shell/EsvSettingsScreen.kt").readText()
        assertFalse(settingsScreen.contains("ReadOnlySaveMethodsSection("))

        val zhSet6 = readStrings("values-zh-rCN", "settings_v6.xml")
        assertEquals("订阅", zhSet6["set6_group_entitlements"])
        val zhEnt = readStrings("values-zh-rCN", "settings_entitlements.xml")
        assertEquals("订阅", zhEnt["entitlements_title"])

        val enSub = readStrings("values", "subscription_trial.xml")
        val zhSub = readStrings("values-zh-rCN", "subscription_trial.xml")
        assertEquals(enSub.keys, zhSub.keys)
        assertTrue(enSub.values.all { it.isNotBlank() })
        assertTrue(zhSub.values.all { it.isNotBlank() })

        assertEquals(7, com.easysavevideo.app.entitlements.SubscriptionTrialManager.FREE_TRIAL_DAYS)
        assertEquals(7, com.easysavevideo.app.entitlements.SubscriptionTrialManager.remainingTrialDays(1_000L, 1_500L))
        assertEquals(0, com.easysavevideo.app.entitlements.SubscriptionTrialManager.remainingTrialDays(1_000L, 1_000L + 7L * 24L * 3600_000L))

        val browserScreen = File(appDir, "src/main/kotlin/com/easysavevideo/app/ui/BrowserScreen.kt").readText()
        assertTrue(browserScreen.contains("SubscriptionPurchaseDialog("))
        assertTrue(browserScreen.contains("visuallyDisabled = !saveSubscribed"))

        val hostSrc = File(appDir, "src/main/kotlin/com/easysavevideo/app/browser/SystemBrowserHost.kt").readText()
        assertTrue(hostSrc.contains("private fun hasRecentUserInteraction("))
        assertTrue(hostSrc.contains("userNavigatedInSession"))

        // Mode 1 URL-only browser contract: entering only a URL without a search keyword enables direct browser opening.
        assertTrue(discoveryScreen.contains("val mode1BrowseOnlyReady = !siteSearchMode && draft.query.isBlank() &&"))
        assertTrue(discoveryScreen.contains("R.string.disc_v8_open_webpage_btn"))
        assertTrue(discoveryScreen.contains("if (draft.query.isBlank() && renderedAddress.isNotBlank())"))
        val enV8 = readStrings("values", "discovery_v8.xml")
        val zhV8 = readStrings("values-zh-rCN", "discovery_v8.xml")
        assertEquals(enV8.keys, zhV8.keys)
        assertEquals("打开网页", zhV8["disc_v8_open_webpage_btn"])

        // Browsing history clear also purges active ordinary browser tabs, back stacks, persisted checkpoints, and drafts.
        val historyRuntimeSrc = File(appDir, "src/main/kotlin/com/easysavevideo/app/browser/history/AndroidHistoryRuntime.kt").readText()
        assertTrue(historyRuntimeSrc.contains("sealed interface HistoryPurgeEvent"))
        assertTrue(historyRuntimeSrc.contains("fun addPurgeListener("))
        assertTrue(hostSrc.contains("internal fun clearOrdinaryBrowsingSession()"))
        assertTrue(hostSrc.contains("internal fun purgeRemovedOrdinaryHistoryAddress("))
        assertTrue(discoveryScreen.contains("HistoryPurgeEvent.ClearedAll"))
    }
}
