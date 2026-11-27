package com.easysavevideo.app.ui

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.*
import org.junit.Test

/** Source/resource contracts only; these are not on-device rendering or WebView tests. */
class BrowserVideoPresenceContractTest {
    private val root = listOf(File("src/main"), File("app/src/main")).first { it.isDirectory }
    private fun source(path: String) = File(root, "kotlin/com/easysavevideo/app/$path").readText()
    @Test fun pairedLocalesSayEvidenceNotSaveCapability() {
        fun strings(locale: String): Map<String, String> {
            val factory = DocumentBuilderFactory.newInstance()
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
            val nodes = factory.newDocumentBuilder().parse(File(root, "res/$locale/video_presence.xml")).getElementsByTagName("string")
            return (0 until nodes.length).associate { nodes.item(it).attributes.getNamedItem("name").nodeValue to nodes.item(it).textContent }
        }
        val en = strings("values"); val zh = strings("values-zh-rCN")
        assertEquals(3, en.size); assertEquals(en.keys, zh.keys)
        assertTrue(en.getValue("video_presence_found").contains("element"))
        assertTrue(zh.getValue("video_presence_found").contains("元素"))
        assertTrue(en.getValue("video_presence_manual").contains("manually"))
    }
    @Test fun nativeExecutionAndCallbackBothRevalidateCurrentTarget() {
        val host = source("browser/SystemBrowserHost.kt")
        val evaluate = host.substringAfter("evaluate = { target, reply ->").substringBefore("changed =")
        assertEquals(2, Regex("syncVideoPresence\\(\\)").findAll(evaluate).count())
        assertEquals(2, Regex("target == videoPresenceTarget\\(\\)").findAll(evaluate).count())
        assertTrue(evaluate.contains("geckoOwner.bridge.checkVideoPresence(entry.geckoSession)"))
        val gate = host.substringAfter("private fun videoPresenceTarget()").substringBefore("private fun syncVideoPresence")
        listOf("!canAct()", "!foreground", "!videoPresenceUiVisible", "!browserSurfaceAllowed()", "!settings.javaScriptEnabled", "BrowserLoadState.READY",
            "entry.suppressed", "current(entry) == null", "entry.bookmarkAddress != entry.currentUrl", "tab.epoch",
            "interactionRevision", "entry.presenceNavigationRevision").forEach { assertTrue(it, gate.contains(it)) }
    }
    @Test fun appNavigationAndScreenDisposalRetireAutomaticWork() {
        val main = source("MainActivity.kt")
        assertEquals(2, Regex("setVideoPresenceUiVisible\\(false\\)").findAll(main).count())
        assertTrue(main.contains("interactiveJsDialogs = false"))
        assertTrue(main.contains("browserSurfaceAllowed = ::actualBrowserPresentation"))
        val actual = main.substringAfter("private fun actualBrowserPresentation()").substringBefore("private fun captureSourcesDrained")
        listOf("activeDestination == EsvDestination.BROWSER", "previewReceipt == null",
            "libraryPreviewReference == null", "saves.segmentRecording?.previewActive != true").forEach { assertTrue(it, actual.contains(it)) }
        val screen = source("ui/BrowserScreen.kt")
        assertTrue(screen.contains("onDispose { browser.setVideoPresenceUiVisible(false) }"))
        assertTrue(screen.contains("setVideoPresenceUiVisible(interactiveJsDialogs && !settingsOpen && !bookmarksOpen"))
        assertTrue(screen.contains("filePrompt == null && !saveScanning && saveRuntime?.selection == null"))
    }
    @Test fun pauseCloseDocumentHistoryAndSettingsAreWired() {
        val host = source("browser/SystemBrowserHost.kt")
        val pause = host.substringAfter("fun pause()").substringBefore("fun hideFullscreen")
        assertTrue(pause.contains("foreground = false"))
        assertTrue(pause.contains("jsDialogs.cancel()"))
        assertTrue(pause.contains("videoPresenceController.update(null)"))
        assertTrue(host.contains("private fun canAct(): Boolean = !closed && !closing"))
        val close = host.substringAfter("override fun close()")
        assertTrue(close.contains("closing = true"))
        assertTrue(close.contains("completeClose()"))
        assertTrue(close.contains("closed = true"))
        assertTrue(close.contains("jsDialogs.cancel()"))
        assertTrue(close.contains("videoPresenceController.close()"))
        assertTrue(host.contains("entry.jsDocument++; entry.presenceBudget = BrowserVideoPresenceBudget()"))
        assertTrue(host.substringAfter("override fun onLocationChange(").substringBefore("override fun onLoadError(").contains("syncVideoPresence()"))
        assertTrue(host.substringAfter("fun applySettings").substringBefore("fun clearCookies").contains("syncVideoPresence()"))
        assertTrue(host.substringAfter("private fun publish").substringBefore("private fun requireMain").contains("syncVideoPresence()"))
    }
    @Test fun manualFallbackNeverDependsOnPresenceAndRecordingOnlyNavigates() {
        val screen = source("ui/BrowserScreen.kt")
        val manual = screen.substringAfter("if (moreControls) Row").substringBefore("bookmarks?.let")
        assertTrue(manual.contains("R.string.video_presence_manual"))
        assertTrue(manual.contains("onClick = { if (rootActionAllowed()) onSave() }"))
        val admission = screen.substringAfter("fun rootActionAllowed(): Boolean =").substringBefore("fun privateModeActionAllowed")
        assertTrue(admission.contains("inputAllowed() && modalOwnerCurrent() &&"))
        assertTrue(admission.contains("canSubmitNewTabInput(newTabInputGeneration)"))
        assertFalse(admission.contains("BrowserVideoPresence"))
        assertFalse(manual.contains("BrowserVideoPresence.PRESENT"))
        assertFalse(screen.contains("R.string.video_presence_record"))
        assertTrue(screen.contains("R.string.fullscreen_record_button"))
        val main = source("MainActivity.kt")
        assertTrue(main.contains("onFullscreenStartRecording = { startFullscreenRecording(RecordingAudioChoice.INTERNAL) }"))
        val recording = main.substringAfter("private fun startFullscreenRecording(audioChoice: RecordingAudioChoice)")
        assertTrue(recording.contains("if (browser.isPrivateMode) {"))
        assertTrue(recording.contains("privateRecording.configure()"))
        assertFalse(recording.contains("inspectFromUserClick"))
        assertFalse(recording.contains("startPrivateRecording"))
        assertTrue(main.contains("onSave = { saves.inspectFromUserClick(browser) }"))
    }
    @Test fun backgroundNavigationCannotRetireForegroundEvidence() {
        val host = source("browser/SystemBrowserHost.kt")
        val gate = host.substringAfter("private fun videoPresenceTarget()").substringBefore("private fun syncVideoPresence")
        assertTrue(gate.contains("entry.presenceNavigationRevision")); assertFalse(gate.contains("bookmarkNavigationRevision"))
        assertTrue(host.substringAfter("override fun onPageStop(").substringBefore("override fun onSessionStateChange(").contains("entry.presenceNavigationRevision++"))
        assertTrue(host.substringAfter("override fun onLocationChange(").substringBefore("override fun onLoadError(").contains("entry.presenceNavigationRevision++"))
    }
    @Test fun lightweightScriptDoesNotReuseFullDetectorOrAccessMediaProperties() {
        val script = source("browser/BrowserVideoPresenceScript.kt").substringAfter("val SCRIPT =")
        listOf("PageSaveDetector", "currentSrc", ".src", "cookie", "location", "fetch(", "setTimeout(", "setInterval(", "MutationObserver", "addJavascriptInterface").forEach {
            assertFalse(it, script.contains(it))
        }
        assertTrue(script.contains("document.querySelector('video')"))
        assertTrue(script.contains("MAX_VISITED = 64"))
        assertTrue(script.contains("shadowRoot"))
        assertTrue(script.contains("contentDocument"))
        assertTrue(script.contains("try {"))
        assertTrue(script.contains("og:video"))
        assertTrue(script.contains("twitter:player"))
        assertTrue(script.contains("application/ld+json"))
        assertTrue(script.contains("32768"))
        assertTrue(script.contains("VideoObject"))
        val host = source("browser/SystemBrowserHost.kt")
        assertFalse(host.contains("inspectFromUserClick("))
    }
}
