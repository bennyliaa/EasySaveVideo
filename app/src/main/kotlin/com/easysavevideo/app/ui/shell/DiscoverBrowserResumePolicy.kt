package com.easysavevideo.app.ui.shell

/**
 * Tracks whether tapping the Discover root tab should resume the currently opened webpage tab.
 * Leaving an active webpage to another root tab arms resumption; tapping Discover while already
 * viewing the webpage, navigating directly to Discover, or closing tabs clears it.
 */
internal class DiscoverBrowserResumeState {
    var resumeBrowserOnDiscoverTab: Boolean = false
        private set

    fun resolve(
        current: EsvDestination,
        requested: EsvDestination,
        hasLoadedBrowserTab: Boolean,
    ): EsvDestination {
        if (!hasLoadedBrowserTab) {
            resumeBrowserOnDiscoverTab = false
            return requested
        }
        if (current == EsvDestination.BROWSER && requested in EsvDestination.roots && requested != EsvDestination.DISCOVER) {
            resumeBrowserOnDiscoverTab = true
            return requested
        }
        if (requested == EsvDestination.DISCOVER) {
            if (current == EsvDestination.BROWSER || current == EsvDestination.DISCOVER) {
                resumeBrowserOnDiscoverTab = false
                return EsvDestination.DISCOVER
            }
            if (resumeBrowserOnDiscoverTab) {
                return EsvDestination.BROWSER
            }
            resumeBrowserOnDiscoverTab = false
            return EsvDestination.DISCOVER
        }
        if (current == EsvDestination.DISCOVER && requested == EsvDestination.BROWSER) {
            resumeBrowserOnDiscoverTab = false
        }
        return requested
    }

    fun clearOnBackFromBrowser(current: EsvDestination) {
        if (current == EsvDestination.BROWSER) {
            resumeBrowserOnDiscoverTab = false
        }
    }

    fun reset() {
        resumeBrowserOnDiscoverTab = false
    }
}
