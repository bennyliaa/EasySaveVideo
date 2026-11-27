package com.easysavevideo.app.browser

import com.easysavevideo.app.browser.history.BrowserHistoryItem
import com.easysavevideo.app.browser.history.HistoryCodec
import com.easysavevideo.app.browser.history.HistoryController
import com.easysavevideo.app.browser.history.HistoryNavigationGate
import com.easysavevideo.app.browser.history.HistoryPolicy
import com.easysavevideo.app.browser.history.HistoryRecordingAdapter
import com.easysavevideo.app.browser.history.HistoryRetentionPolicy
import com.easysavevideo.app.browser.history.HistoryStorage
import com.easysavevideo.core.domain.BrowserSessionController
import com.easysavevideo.core.model.BrowserLoadState
import com.easysavevideo.core.model.BrowserSettings
import com.easysavevideo.core.model.CancellationSource
import com.easysavevideo.core.model.OperationContext
import com.easysavevideo.core.model.PageAddress
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.*
import org.junit.Test

/** Pure host helpers, state transitions, and source/resource contracts for challenge navigation compatibility. */
class SystemBrowserChallengeNavigationTest {
    private val appMain = listOf(File("src/main"), File("app/src/main")).first { it.isDirectory }
    private fun source(relative: String) = File(appMain, "kotlin/com/easysavevideo/app/$relative").readText()

    @Test
    fun challengeSubresourceMatcherDetectsVerificationDomainsAndRejectsMainFrameOrLookalikes() {
        val allowed = listOf(
            "https://challenges.cloudflare.com/turnstile/v0/api.js",
            "https://challenges.cloudflare.com/cdn-cgi/challenge-platform/h/b/turnstile/if/ov2/av0/rcv0/0/widget",
            "https://sub.challenges.cloudflare.com/embed",
            "https://CHALLENGES.CLOUDFLARE.COM:443/turnstile/v0/api.js?onload=cb",
            "https://hcaptcha.com/1/api.js",
            "https://js.hcaptcha.com/1/api.js?hl=en",
            "https://newassets.hcaptcha.com/captcha/v1/static/hcaptcha.html",
            "https://www.recaptcha.net/recaptcha/api.js",
            "https://www.google.com/recaptcha/api.js",
            "https://www.google.com/recaptcha/api2/anchor?ar=1",
            "https://www.google.com/recaptcha",
        )
        for (url in allowed) {
            assertTrue("Expected subresource match for $url", isThirdPartyChallengeSubresource(url, isMainFrame = false))
            assertFalse("Main-frame request must not match $url", isThirdPartyChallengeSubresource(url, isMainFrame = true))
        }

        val rejected = listOf(
            null,
            "",
            "   ",
            "https://www.google.com/search?q=video",
            "https://www.google.com/",
            "https://www.google.com/recaptcha_other",
            "https://evilchallenges.cloudflare.com/api.js",
            "https://fakehcaptcha.com/1/api.js",
            "https://recaptcha.net/other",
            "https://challenges.cloudflare.com@evil.example/api.js",
            "javascript:alert(1)",
            "file:///data/user/0/challenge.html",
            "data:text/html,<script></script>",
        )
        for (url in rejected) {
            assertFalse("Expected rejection for $url", isThirdPartyChallengeSubresource(url, isMainFrame = false))
        }
    }

    @Test
    fun interactiveChallengeHttpErrorSkipsFatalErrorOnlyForMitigatedChallengeHtml() {
        assertTrue(
            isInteractiveChallengeHttpError(
                403,
                "text/html",
                mapOf("CF-Mitigated" to "challenge", "Server" to "cloudflare"),
            )
        )
        assertTrue(
            isInteractiveChallengeHttpError(
                503,
                "application/xhtml+xml",
                mapOf("cf-mitigated" to "Challenge"),
            )
        )
        assertTrue(
            isInteractiveChallengeHttpError(
                403,
                null,
                mapOf("cf-mitigated" to "challenge"),
            )
        )
        assertFalse(isInteractiveChallengeHttpError(403, "text/html", emptyMap()))
        assertFalse(isInteractiveChallengeHttpError(403, "text/html", mapOf("cf-mitigated" to "block")))
        assertFalse(isInteractiveChallengeHttpError(404, "text/html", mapOf("cf-mitigated" to "challenge")))
        assertFalse(isInteractiveChallengeHttpError(500, "text/html", mapOf("cf-mitigated" to "challenge")))
        assertFalse(isInteractiveChallengeHttpError(403, "application/json", mapOf("cf-mitigated" to "challenge")))
    }

    @Test
    fun inPlaceChallengeNavigationAdvancesEpochAndPreservesPrivateHistorySemantics() {
        val gate = HistoryNavigationGate()
        val recorded = mutableListOf<BrowserHistoryItem>()
        val store = object : HistoryStorage {
            var items = emptyList<BrowserHistoryItem>()
            override fun load() = items
            override fun save(items: List<BrowserHistoryItem>) {
                this.items = HistoryCodec.decode(HistoryCodec.encode(items))
                recorded.clear()
                recorded.addAll(this.items)
            }
        }
        val queue = ArrayDeque<() -> Unit>()
        var time = 1_000L
        var nextId = 0
        val history = HistoryController(
            store,
            gate,
            HistoryRetentionPolicy(200, HistoryPolicy.THIRTY_DAYS_MILLIS),
            worker = { queue.addLast(it) },
            deliver = { queue.addLast(it) },
            newId = { "00000000-0000-0000-0000-${(++nextId).toString().padStart(12, '0')}" },
            now = { time },
            changed = {},
        )
        history.load()
        while (queue.isNotEmpty()) queue.removeFirst()()

        val ordinary = BrowserSessionController()
        val tab = ordinary.openTab("tab-1", "session-1")
        val view = Any()
        val recorder = HistoryRecordingAdapter(tab.context, view, gate, history::record)
        val doc = BrowserInspectionDocument()
        fun op(id: String) = OperationContext(id, time + 60_000, CancellationSource())

        // Initial load of challenge page.
        val initialUrl = "https://example.invalid/watch"
        val req1 = ordinary.beginNavigation(tab.context.tabId, PageAddress(initialUrl), op("op-1"))
        var admission = NavigationAdmission(initialUrl)
        recorder.controlledNavigationRequested()
        assertTrue(admission.onStarted(initialUrl))
        assertTrue(ordinary.acceptPageStarted(req1, PageAddress(initialUrl), ++time))
        recorder.started(req1, ordinary.state.selectedTab, tab.context, view, initialUrl, admission, true, true, true)
        assertTrue(admission.accepts(initialUrl))
        assertTrue(ordinary.acceptPageFinished(req1, PageAddress(initialUrl), false, false, ++time))
        recorder.finished(req1, ordinary.state.selectedTab, tab.context, view, initialUrl, initialUrl, admission, "Verify", true, true, true, time)
        doc.started(); doc.finished(initialUrl, initialUrl)

        // In-place Turnstile return navigation with ?__cf_chl_tk=... followed by HTTP 302 redirect to final content.
        val tokenUrl = "https://example.invalid/watch?__cf_chl_tk=verified_token"
        val contentUrl = "https://example.invalid/watch/content"
        doc.started()
        val req2 = ordinary.beginNavigation(tab.context.tabId, PageAddress(tokenUrl), op("op-2"))
        admission = NavigationAdmission(tokenUrl)
        recorder.controlledNavigationRequested()
        admission.allowRedirect(contentUrl)
        assertTrue(admission.onStarted(contentUrl))
        assertTrue(ordinary.acceptPageStarted(req2, PageAddress(contentUrl), ++time))
        recorder.started(req2, ordinary.state.selectedTab, tab.context, view, contentUrl, admission, true, true, true)
        assertTrue(ordinary.acceptPageFinished(req2, PageAddress(contentUrl), true, false, ++time))
        recorder.finished(req2, ordinary.state.selectedTab, tab.context, view, contentUrl, contentUrl, admission, "Watch", true, true, true, time)
        doc.finished(contentUrl, contentUrl)
        while (queue.isNotEmpty()) queue.removeFirst()()

        assertEquals(BrowserLoadState.READY, ordinary.state.selectedTab?.loadState)
        assertEquals(contentUrl, ordinary.state.selectedTab?.address?.value)
        assertEquals(req2.epoch, ordinary.state.selectedTab?.epoch)
        assertTrue(ordinary.state.selectedTab?.canGoBack == true)
        assertEquals(listOf(contentUrl, initialUrl), recorded.map { it.address })

        // Private mode: going back to index 0, then clicking a link in-place resets historyPosition to null.
        val privateNav = SystemBrowserHost.PrivateNavigation()
        privateNav.committed("https://example.invalid/one", null)
        privateNav.committed("https://example.invalid/two", null)
        val backTarget = privateNav.target(-1)!!
        assertEquals(0, backTarget.first)
        privateNav.committed(backTarget.second, backTarget.first)
        assertFalse(privateNav.canBack())
        assertTrue(privateNav.canForward())
        // In-place navigation clears historyPosition = null, so committing drops forward history and enables back.
        privateNav.committed("https://example.invalid/three?__cf_chl_tk=ok", null)
        assertTrue(privateNav.canBack())
        assertFalse(privateNav.canForward())
        assertEquals(listOf("https://example.invalid/one", "https://example.invalid/three?__cf_chl_tk=ok"), privateNav.addresses)
    }

    @Test
    fun onLoadRequestNavigatesInPlaceWithoutRecreatingGeckoSessionWhileLoadOwnedKeepsRecreateEntry() {
        val host = source("browser/SystemBrowserHost.kt")
        val onLoadRequest = host.substringAfter("override fun onLoadRequest(")
            .substringBefore("override fun onSubframeLoadRequest(")
        assertFalse("onLoadRequest must not schedule load(next)", onLoadRequest.contains("load(next)"))
        assertFalse("onLoadRequest must not destroy session via recreateEntry", onLoadRequest.contains("recreateEntry("))
        assertFalse("onLoadRequest must not return hardcoded DENY at tail", onLoadRequest.trimEnd().endsWith("return GeckoResult.deny()\n            }"))

        for (required in listOf(
            "if (entry.session != null && !prepareEntryNavigation(entry)) return GeckoResult.deny()",
            "invalidateDocumentAuthority(entry)",
            "val owner = entry.owner",
            "val next = owner.beginNavigation(entry.context.tabId, address, operation())",
            "entry.request = next",
            "entry.suppressed = false",
            "entry.admission = NavigationAdmission(address.value)",
            "entry.historyPosition = null",
            "mediaCueStore.clearTab(entry.context.tabId)",
            "entry.activeCueScope = cueScope",
            "entry.challengeScope = cueScope",
            "cancelTransientMediaProbes(entry.context)",
            "discoveryOrigins.invalidate(entry.context)",
            "if (isSelected(entry)) challengeThirdPartyCookieHint = false",
            "publish()",
            "return if (!entryLive(entry) || !owner.isCurrent(next)) GeckoResult.deny() else GeckoResult.allow()",
        )) {
            assertTrue("Missing in onLoadRequest: $required", onLoadRequest.contains(required))
        }
        assertTrue(
            "invalidateDocumentAuthority must run before setting entry.activeCueScope",
            onLoadRequest.indexOf("invalidateDocumentAuthority(entry)") < onLoadRequest.indexOf("entry.activeCueScope = cueScope")
        )
        assertTrue(
            "Private protection check must run before owner.beginNavigation",
            onLoadRequest.lastIndexOf("prepareEntryNavigation(entry)") < onLoadRequest.indexOf("owner.beginNavigation(")
        )

        val loadOwned = host.substringAfter("private fun loadOwned(").substringBefore("fun back():")
        assertTrue(loadOwned.contains("recreateEntry(request.context)"))
    }

    @Test
    fun onPageStopPartitionsCookieCaptureByModeAndNeverRunsInOnLocationChange() {
        val host = source("browser/SystemBrowserHost.kt")
        assertFalse(host.contains("android.webkit.CookieManager"))
        val pageStop = host.substringAfter("override fun onPageStop(").substringBefore("override fun onSessionStateChange(")
        assertTrue(pageStop.contains("val isPrivate = entry.session != null"))
        assertTrue(pageStop.contains("geckoOwner.bridge.queryCookies(address.value, isPrivate)"))
        assertTrue(pageStop.contains("if (privSession != null && privSession.isLive())"))
        assertTrue(pageStop.contains("privateRuntime.recordCookie(privSession, address.value, cookieHeader)"))
        assertTrue(pageStop.contains("else if (privSession == null)"))
        assertTrue(pageStop.indexOf("if (privSession != null && privSession.isLive())") < pageStop.indexOf("entry.originCookies[origin] = cookieHeader"))

        val locationChange = host.substringAfter("override fun onLocationChange(").substringBefore("override fun onLoadError(")
        assertFalse(locationChange.contains("CookieManager"))
        assertFalse(locationChange.contains("queryCookies"))
    }

    @Test
    fun challengeHintIsReadOnlyScopedToOrdinarySelectedTabAndResetsAcrossTransitions() {
        val host = source("browser/SystemBrowserHost.kt")
        assertTrue(host.contains("var challengeThirdPartyCookieHint by mutableStateOf(false); private set"))
        assertFalse(host.contains("var challengeThirdPartyCookieHint by mutableStateOf(false)\n"))
        assertFalse(host.contains("challengeOutdatedWebViewMajor"))

        val netCue = host.substringAfter("private fun handleNetCue(")
            .substringBefore("private fun wireDelegates(")
        for (required in listOf(
            "if (closed || closing || privacyBlocked || !entryLive(entry)) return",
            "entry.session == null",
            "!thirdPartyCookiesEnabled",
            "(event.isChallengeSubresource || isThirdPartyChallengeSubresource(event.url, event.isMainFrame))",
            "!entry.suppressed && isSelected(entry)",
            "!settings.acceptThirdPartyCookies",
            "selectedTab.context == entry.context && selectedTab.epoch == challengeScope.epoch",
            "currentScope != null && currentScope.tabId == challengeScope.tabId",
            "challengeThirdPartyCookieHint = true",
        )) {
            assertTrue("Missing in handleNetCue: $required", netCue.contains(required))
        }

        for ((start, end) in listOf(
            "internal fun enterPrivateMode(): Boolean" to "internal fun returnToOrdinaryMode(): Boolean",
            "internal fun returnToOrdinaryMode(): Boolean" to "internal fun exitPrivateSession()",
            "internal fun exitPrivateSession()" to "private fun blockPrivateExposure(",
            "private fun blockPrivateExposure(" to "internal fun mutePrivateCaptureAudio(",
            "fun restore(" to "fun newTab(",
            "fun newTab(" to "fun selectTab(",
            "fun selectTab(" to "fun closeTab(",
            "fun closeTab(" to "fun navigate(",
            "private fun loadOwned(" to "fun back(): Boolean",
            "private fun moveHistory(" to "fun reload()",
            "fun applySettings(" to "private val cookieClearFeedback",
            "override fun onLoadRequest(" to "override fun onSubframeLoadRequest(",
            "override fun onPageStart(" to "override fun onProgressChange(",
            "private fun completeClose()" to "internal fun settleOrdinaryAddressRequest(",
        )) {
            val section = host.substringAfter(start).substringBefore(end)
            assertTrue("Expected challengeThirdPartyCookieHint = false in $start", section.contains("challengeThirdPartyCookieHint = false"))
        }
    }

    @Test
    fun subframeUrlsAndGeckoPreferencesWorkForTurnstileIframes() {
        assertTrue(isAllowedSubframeUrl("about:blank"))
        assertTrue(isAllowedSubframeUrl("about:srcdoc"))
        assertTrue(isAllowedSubframeUrl("https://challenges.cloudflare.com/cdn-cgi/challenge-platform/h/b/turnstile/f/ov2/av0/rch"))
        assertTrue(isAllowedSubframeUrl("blob:https://www.24vids.com/7b2d1b28-0a9f-4e82-9e73-a1c2b3d4e5f6"))
        assertTrue(isAllowedSubframeUrl("blob:http://127.0.0.1:18081/worker"))

        assertFalse(isAllowedSubframeUrl(null))
        assertFalse(isAllowedSubframeUrl(""))
        assertFalse(isAllowedSubframeUrl("intent://scan/#Intent;end"))
        assertFalse(isAllowedSubframeUrl("file:///etc/hosts"))
        assertFalse(isAllowedSubframeUrl("content://com.android.providers.downloads/1"))
        assertFalse(isAllowedSubframeUrl("tel:10086"))
        assertFalse(isAllowedSubframeUrl("javascript:alert(1)"))
        assertFalse(isAllowedSubframeUrl("data:text/html,hi"))

        val host = source("browser/SystemBrowserHost.kt")
        val subframe = host.substringAfter("override fun onSubframeLoadRequest(")
            .substringBefore("override fun onNewSession(")
        assertTrue(subframe.contains("return if (isAllowedSubframeUrl(request.uri)) GeckoResult.allow() else GeckoResult.deny()"))

        val onLoadRequest = host.substringAfter("override fun onLoadRequest(")
            .substringBefore("override fun onSubframeLoadRequest(")
        assertTrue(onLoadRequest.contains("val address = BrowserInputPolicy.address(rawUrl)"))

        val prefs = host.substringAfter("private fun applyPreferences(entry: Entry)")
            .substringBefore("private fun saveHistory(")
        assertTrue(prefs.contains("allowJavascript = settings.javaScriptEnabled"))
        assertTrue(prefs.contains("suspendMediaWhenInactive = true"))
        assertTrue(prefs.contains("geckoOwner.applyThirdPartyCookies(settings.acceptThirdPartyCookies)"))
        assertTrue(prefs.contains("privateRuntime.configureCookies(session, entry.view, settings.acceptThirdPartyCookies)"))

        val screen = source("ui/BrowserScreen.kt")
        assertFalse(screen.contains("challengeOutdatedWebViewMajor"))
        assertFalse(screen.contains("browser_challenge_outdated_webview_hint"))
    }

    @Test
    fun browserScreenChallengeBannerAndResourcesFollowContractsAndDefaultSettingsUnchanged() {
        assertFalse(BrowserSettings().acceptThirdPartyCookies)

        val screen = source("ui/BrowserScreen.kt")
        assertTrue(
            screen.contains("if (!browser.isPrivateMode && !privateMode && browser.challengeThirdPartyCookieHint && !settings.browser.acceptThirdPartyCookies)")
        )
        assertTrue(screen.contains("R.string.browser_challenge_third_party_cookie_hint"))
        assertTrue(screen.contains("R.string.browser_challenge_enable_and_reload"))
        assertTrue(screen.contains("R.string.browser_challenge_dismiss"))
        assertTrue(screen.contains("onSettings(SettingsEdit.BrowserThirdPartyCookies(true))"))
        assertTrue(screen.contains("browser.reload()"))
        assertTrue(screen.contains("browser.dismissChallengeThirdPartyCookieHint()"))

        fun strings(locale: String): Map<String, String> {
            val factory = DocumentBuilderFactory.newInstance()
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
            val nodes = factory.newDocumentBuilder()
                .parse(File(appMain, "res/$locale/browser_challenge_cookies.xml"))
                .getElementsByTagName("string")
            return (0 until nodes.length).associate {
                nodes.item(it).attributes.getNamedItem("name").nodeValue to nodes.item(it).textContent
            }
        }
        val en = strings("values")
        val zh = strings("values-zh-rCN")
        assertEquals(
            setOf(
                "browser_challenge_third_party_cookie_hint",
                "browser_challenge_enable_and_reload",
                "browser_challenge_dismiss",
            ),
            en.keys,
        )
        assertEquals(en.keys, zh.keys)
        for (key in en.keys) {
            assertTrue(en.getValue(key).isNotBlank())
            assertTrue(zh.getValue(key).isNotBlank())
            assertNotEquals(en.getValue(key), zh.getValue(key))
        }
    }

    @Test
    fun mode1AbortedRedirectRecoveryLiveDeadlineProtectionAndBackHistoryIsolationContracts() {
        val host = source("browser/SystemBrowserHost.kt")
        assertTrue(host.contains("private fun recoverAbortedNavigationToCommittedDocument(entry: Entry): Boolean"))

        val onLoadRequest = host.substringAfter("override fun onLoadRequest(").substringBefore("override fun onSubframeLoadRequest(")
        assertTrue(onLoadRequest.contains("recoverAbortedNavigationToCommittedDocument(entry)"))
        assertTrue(onLoadRequest.contains("address.value.substringBefore('#') == existingUrl.substringBefore('#')"))
        assertTrue(onLoadRequest.contains("entry.pendingNavFromCommittedUrl = priorCommittedUrl"))

        val onExternal = host.substringAfter("override fun onExternalResponse(").substringBefore("override fun onCrash(")
        assertTrue(onExternal.contains("recoverAbortedNavigationToCommittedDocument(entry)"))

        val onPageStart = host.substringAfter("override fun onPageStart(").substringBefore("override fun onProgressChange(")
        assertTrue(onPageStart.contains("entry.admission?.allowRedirect(address.value)"))

        val onFullScreen = host.substringAfter("override fun onFullScreen(").substringBefore("override fun onExternalResponse(")
        assertTrue(onFullScreen.contains("setFullscreenControlsHidden(session, true)"))
        assertTrue(onFullScreen.contains("recoverAbortedNavigationToCommittedDocument(entry)"))

        val mediaSession = host.substringAfter("gs.mediaSessionDelegate = object : MediaSession.Delegate")
        assertTrue(mediaSession.contains("recoverAbortedNavigationToCommittedDocument(entry)"))

        val openOrdinary = host.substringAfter("internal fun openOrdinaryAddress(").substringBefore("/** A history row")
        assertTrue(openOrdinary.contains("history.remove(expectedContext.tabId)"))
        assertTrue(openOrdinary.contains("fresh.backFloorMinIndex = 0"))

        val openDiscovery = host.substringAfter("fun openDiscoveryResult(").substringBefore("fun captureSaveOrigin(")
        assertTrue(openDiscovery.contains("prepareListFloorForNextNavigation()"))
        assertTrue(openDiscovery.contains("navigate(result.canonicalPageUrl)"))

        assertTrue(host.contains("private fun handleLoadingLocationChange(entry: Entry, url: String)"))
        assertTrue(host.contains("private fun handleDocumentDomReady(entry: Entry, href: String)"))

        val onLocationLoading = host.substringAfter("override fun onLocationChange(").substringBefore("override fun onLoadError(")
        assertTrue(onLocationLoading.contains("if (tab?.loadState == BrowserLoadState.LOADING)"))
        assertTrue(onLocationLoading.contains("handleLoadingLocationChange(entry, url)"))

        val registerSession = host.substringAfter("geckoOwner.bridge.registerSession(").substringBefore("geckoSession.open(runtime)")
        assertTrue(registerSession.contains("override fun onDocumentDomReady(href: String)"))
        assertTrue(registerSession.contains("handleDocumentDomReady(entry, href)"))

        val timeoutBlock = host.substringAfter("private val timeout = object : Runnable").substringBefore("val expired = ordinaryController.expireOperations")
        assertTrue(timeoutBlock.contains("now < req.operation.deadlineEpochMillis"))
        assertTrue(timeoutBlock.contains("req.operation.deadlineEpochMillis - now <= 5_000L"))
        assertFalse(timeoutBlock.contains("req.operation.stopReason(now) != null"))

        val contentJs = File(appMain, "assets/esv-gecko-bridge/content.js").readText()
        assertTrue(contentJs.contains("type: 'domReady'"))

        val bridge = source("browser/gecko/GeckoPageBridge.kt")
        assertTrue(bridge.contains("\"domReady\" ->"))
        assertTrue(bridge.contains("onDocumentDomReady(href)"))
    }

    @Test
    fun inTabBackStackAndEarlyLoadingBackContractsPresent() {
        val host = source("browser/SystemBrowserHost.kt")
        val entryClass = host.substringAfter("private class Entry(").substringBefore("private val entries =")
        assertTrue(entryClass.contains("inTabBackStack.isNotEmpty()"))

        val moveHistory = host.substringAfter("private fun moveHistory(").substringBefore("fun reload()")
        assertTrue(moveHistory.contains("!nativeGeckoCanGoBack(old)"))
        assertTrue(moveHistory.contains("navigateBackToUncommittedOrigin("))

        val onLoadRequest = host.substringAfter("override fun onLoadRequest(").substringBefore("override fun onSubframeLoadRequest(")
        assertTrue(onLoadRequest.contains("captureOriginUrlForInTabNavigation("))
        assertTrue(onLoadRequest.contains("pushInTabBackOrigin("))

        val onNewSession = host.substringAfter("override fun onNewSession(").substringBefore("override fun onLocationChange(")
        assertTrue(onNewSession.contains("captureOriginUrlForInTabNavigation("))
        assertTrue(onNewSession.contains("pushInTabBackOrigin("))

        val onPageStart = host.substringAfter("override fun onPageStart(").substringBefore("override fun onProgressChange(")
        assertTrue(onPageStart.contains("pushInTabBackOrigin("))

        val openOrdinary = host.substringAfter("internal fun openOrdinaryAddress(").substringBefore("fun openOrdinaryHistory(")
        assertTrue(openOrdinary.contains("inTabBackStack.clear()"))

        val reload = host.substringAfter("fun reload()").substringBefore("fun stopSelected()")
        assertTrue(reload.contains("preservedBackStack"))
        assertTrue(reload.contains("fresh.inTabBackStack.addAll(preservedBackStack)"))

        val captureOrigin = host.substringAfter("private fun captureOriginUrlForInTabNavigation(")
            .substringBefore("private fun pushInTabBackOrigin(")
        assertTrue(captureOrigin.contains("targetUrl: String"))
        assertTrue(captureOrigin.contains("it != targetUrl"))
        assertFalse(captureOrigin.contains("it != entry.currentUrl"))

        val onLocation = host.substringAfter("override fun onLocationChange(").substringBefore("override fun onLoadError(")
        assertTrue(onLocation.contains("pushInTabBackOrigin(entry, previousUrl, url)"))
        assertTrue(onLocation.contains("entry.awaitingListLanding = false"))

        val entryCanGoBack = entryClass.substringAfter("val canGoBack: Boolean")
        assertTrue(entryCanGoBack.contains("if (floor <= 0) return true"))
        assertTrue(host.substringAfter("private fun nativeGeckoCanGoBack(").substringBefore("private fun captureOriginUrlForInTabNavigation(").contains("if (floor <= 0) return true"))
    }
}
