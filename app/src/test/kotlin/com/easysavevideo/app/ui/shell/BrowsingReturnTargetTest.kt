package com.easysavevideo.app.ui.shell

import java.io.File
import org.junit.Assert.*
import org.junit.Test

/** V2 acceptance P1-1: "Back to browsing" must not fall back to Discover while a browser tab is open. */
class BrowsingReturnTargetTest {
    @Test fun openTabsReturnToTheBrowserOtherwiseDiscover() {
        assertEquals(EsvDestination.DISCOVER, browsingReturnTarget(0))
        assertEquals(EsvDestination.BROWSER, browsingReturnTarget(1))
        assertEquals(EsvDestination.BROWSER, browsingReturnTarget(12))
        assertEquals(EsvDestination.DISCOVER, browsingReturnTarget(-1))
    }
    @Test fun tasksBackNavigatesToTheBrowserInsteadOfPoppingToTheDiscoverRoot() {
        val root = listOf(File("src/main/kotlin"), File("app/src/main/kotlin")).first { it.isDirectory }
        val main = File(root, "com/easysavevideo/app/MainActivity.kt").readText()
        val tasks = main.substringAfter("onBrowser = { navigate(EsvDestination.BROWSER) },").substringBefore("onRecord = { navigate(EsvDestination.RECORD) }")
        assertTrue(tasks.contains("onBack = { if (browsingReturnTarget(browser.state.tabs.size) == EsvDestination.BROWSER) navigate(EsvDestination.BROWSER) else backTo() }"))
        // The destination saved across configuration changes is the active route itself, including the browser.
        assertTrue(main.contains("outState.putString(\"esv_destination\", activeDestination.route)"))
        assertTrue(main.contains("initialDestination = EsvDestination.fromRoute(savedInstanceState?.getString(\"esv_destination\"))"))
        assertEquals(EsvDestination.BROWSER, EsvDestination.fromRoute(EsvDestination.BROWSER.route))
    }
}
