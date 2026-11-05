package com.easysavevideo.app.discovery.thumbnail

import com.easysavevideo.discovery.PageSnapshot
import com.easysavevideo.discovery.VideoSearchResult

/**
 * Pre-checks the inputs DiscoveryThumbnailSession.updatePage requires, so a page the session would
 * reject withdraws the viewport instead of throwing on the main thread. Revision 0 is the pool's
 * valid initial view revision (the first page of a fresh real search), not a demo-only value.
 */
internal object DiscoveryThumbnailViewportPolicy {
    const val MAX_RESULTS = 100
    fun acceptable(page: PageSnapshot, results: List<VideoSearchResult>): Boolean =
        page.revision >= 0 && results.size <= MAX_RESULTS &&
            results.map { it.resultId }.distinct().size == results.size
}
