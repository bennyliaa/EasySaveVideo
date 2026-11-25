package com.easysavevideo.app.ui.shell

import com.easysavevideo.app.ui.shell.navigation.RootNavigation
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DiscoverBrowserResumePolicyTest {
    @Test
    fun returningFromTasksViaDiscoverTabStaysOnOpenedBrowserPage() {
        val state = DiscoverBrowserResumeState()

        assertEquals(EsvDestination.TASKS, state.resolve(EsvDestination.BROWSER, EsvDestination.TASKS, hasLoadedBrowserTab = true))
        assertTrue(state.resumeBrowserOnDiscoverTab)

        assertEquals(EsvDestination.BROWSER, state.resolve(EsvDestination.TASKS, EsvDestination.DISCOVER, hasLoadedBrowserTab = true))

        // Tapping Discover while already on Browser exits back to the Discover search page.
        assertEquals(EsvDestination.DISCOVER, state.resolve(EsvDestination.BROWSER, EsvDestination.DISCOVER, hasLoadedBrowserTab = true))
        assertFalse(state.resumeBrowserOnDiscoverTab)
    }

    @Test
    fun multiRootHopsPreserveResumeUntilClearedOrTabClosed() {
        val state = DiscoverBrowserResumeState()

        assertEquals(EsvDestination.TASKS, state.resolve(EsvDestination.BROWSER, EsvDestination.TASKS, hasLoadedBrowserTab = true))
        assertEquals(EsvDestination.LIBRARY, state.resolve(EsvDestination.TASKS, EsvDestination.LIBRARY, hasLoadedBrowserTab = true))
        assertEquals(EsvDestination.BROWSER, state.resolve(EsvDestination.LIBRARY, EsvDestination.DISCOVER, hasLoadedBrowserTab = true))

        // Closing all tabs disables resumption.
        assertEquals(EsvDestination.TASKS, state.resolve(EsvDestination.BROWSER, EsvDestination.TASKS, hasLoadedBrowserTab = true))
        assertEquals(EsvDestination.DISCOVER, state.resolve(EsvDestination.TASKS, EsvDestination.DISCOVER, hasLoadedBrowserTab = false))
        assertFalse(state.resumeBrowserOnDiscoverTab)
    }

    @Test
    fun backFromBrowserClearsResumeFlag() {
        val state = DiscoverBrowserResumeState()
        assertEquals(EsvDestination.TASKS, state.resolve(EsvDestination.BROWSER, EsvDestination.TASKS, hasLoadedBrowserTab = true))
        assertEquals(EsvDestination.BROWSER, state.resolve(EsvDestination.TASKS, EsvDestination.DISCOVER, hasLoadedBrowserTab = true))

        state.clearOnBackFromBrowser(EsvDestination.BROWSER)
        assertFalse(state.resumeBrowserOnDiscoverTab)
        assertEquals(EsvDestination.TASKS, state.resolve(EsvDestination.DISCOVER, EsvDestination.TASKS, hasLoadedBrowserTab = true))
        assertEquals(EsvDestination.DISCOVER, state.resolve(EsvDestination.TASKS, EsvDestination.DISCOVER, hasLoadedBrowserTab = true))
    }

    @Test
    fun intermediateDiscoverPopDuringRootNavigationDoesNotDisarmBrowserResume() {
        val state = DiscoverBrowserResumeState()
        val stack = mutableListOf(EsvDestination.DISCOVER.route, EsvDestination.BROWSER.route)
        val observedDestinations = mutableListOf<String>()
        var suppressingReset = false

        fun notifyChanged(route: String) {
            observedDestinations += route
            if (!suppressingReset && route == EsvDestination.DISCOVER.route) {
                state.reset()
            }
        }

        val destination = state.resolve(EsvDestination.BROWSER, EsvDestination.TASKS, hasLoadedBrowserTab = true)
        assertEquals(EsvDestination.TASKS, destination)
        assertTrue(state.resumeBrowserOnDiscoverTab)

        suppressingReset = destination != EsvDestination.DISCOVER
        try {
            val ok = RootNavigation.navigate(
                target = destination.route,
                current = { stack.lastOrNull() },
                pop = {
                    if (stack.size <= 1) false
                    else {
                        stack.removeAt(stack.lastIndex)
                        notifyChanged(stack.last())
                        true
                    }
                },
                navigateRoot = {
                    stack.add(destination.route)
                    notifyChanged(stack.last())
                },
            )
            assertTrue(ok)
        } finally {
            suppressingReset = false
        }

        // RootNavigation popped BROWSER -> DISCOVER -> TASKS, yet resumeBrowserOnDiscoverTab survived.
        assertEquals(listOf("discover", "tasks"), observedDestinations)
        assertTrue(state.resumeBrowserOnDiscoverTab)
        assertEquals(EsvDestination.BROWSER, state.resolve(EsvDestination.TASKS, EsvDestination.DISCOVER, hasLoadedBrowserTab = true))

        val srcMain = listOf(File("src/main"), File("app/src/main")).first { it.isDirectory }
        val mainActivity = File(srcMain, "kotlin/com/easysavevideo/app/MainActivity.kt").readText()
        assertTrue(mainActivity.contains("private var suppressingDiscoverResumeReset = false"))
        assertTrue(mainActivity.contains("if (!suppressingDiscoverResumeReset && nextDestination == EsvDestination.DISCOVER)"))
    }
}
