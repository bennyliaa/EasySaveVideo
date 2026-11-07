package com.easysavevideo.app.ui

import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import com.easysavevideo.app.discovery.DiscoveryReadingAnchor
import com.easysavevideo.app.discovery.DiscoveryReadingAnchorPolicy
import com.easysavevideo.app.discovery.DiscoveryReadingPageKey
import com.easysavevideo.app.discovery.DiscoveryReadingRestorationClaim
import com.easysavevideo.discovery.SessionStamp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.collect

private val discoveryReadingAnchorSaver = Saver<DiscoveryReadingAnchor?, List<Any>>(
    save = { anchor -> anchor?.let(DiscoveryReadingAnchorPolicy::encode) ?: emptyList() },
    restore = DiscoveryReadingAnchorPolicy::decode,
)

/** UI restoration only: no page demand, history, search or background-work authority. */
@Composable
internal fun PreserveDiscoveryReadingAnchor(
    grid: LazyGridState,
    pageKey: DiscoveryReadingPageKey?,
    resultIds: List<String>,
    restoredFromStamp: SessionStamp?,
    visible: Boolean,
    currentPageKey: () -> DiscoveryReadingPageKey?,
    /** Full-span items rendered before the first result (the status area); anchors stay result-relative. */
    leadingItems: Int = 0,
) {
    require(leadingItems >= 0)
    var anchor by rememberSaveable(stateSaver = discoveryReadingAnchorSaver) {
        mutableStateOf<DiscoveryReadingAnchor?>(null)
    }
    val latestCurrentPageKey by rememberUpdatedState(currentPageKey)
    val latestVisible by rememberUpdatedState(visible)
    val claim = remember(pageKey, visible, resultIds, restoredFromStamp) {
        pageKey?.takeIf { visible }?.let(::DiscoveryReadingRestorationClaim)
    }
    DisposableEffect(claim) {
        onDispose { claim?.retire() }
    }
    LaunchedEffect(claim) {
        if (claim == null || pageKey == null) return@LaunchedEffect
        fun current() = latestVisible && claim.isCurrent(latestCurrentPageKey())
        if (!current()) return@LaunchedEffect
        val position = DiscoveryReadingAnchorPolicy.resolve(anchor, pageKey, resultIds, restoredFromStamp)
        // A same-page return restores its stable result, while genuinely new page/query keys reset.
        val target = discoveryGridRestoreTarget(position.index, position.scrollOffset, leadingItems)
        restoreDiscoveryReadingPosition { grid.scrollToItem(target.first, target.second) }
        if (!current()) return@LaunchedEffect
        snapshotFlow { grid.firstVisibleItemIndex to grid.firstVisibleItemScrollOffset }
            .collect { (index, offset) ->
                // A cancelled/retired restore or a newer controller page cannot overwrite the anchor.
                if (current()) {
                    val (resultIndex, resultOffset) = discoveryGridResultPosition(index, offset, leadingItems)
                    DiscoveryReadingAnchorPolicy.capture(pageKey, resultIds, resultIndex, resultOffset)?.let { anchor = it }
                }
            }
    }
}

/** Result position -> grid item. The top of the page (first result, no offset) restores to item 0, so leading
 * items such as the status area are visible again; any other position skips the leading items. */
internal fun discoveryGridRestoreTarget(resultIndex: Int, scrollOffset: Int, leadingItems: Int): Pair<Int, Int> =
    if (resultIndex == 0 && scrollOffset == 0) 0 to 0 else (resultIndex + leadingItems) to scrollOffset

/** Grid item -> result position. While a leading item is first visible, the reader is at the top of the results. */
internal fun discoveryGridResultPosition(gridIndex: Int, scrollOffset: Int, leadingItems: Int): Pair<Int, Int> =
    if (gridIndex < leadingItems) 0 to 0 else (gridIndex - leadingItems) to scrollOffset

/** A user drag can cancel only the inner scroll mutation; keep observing without fighting it.
 * Parent effect cancellation still propagates, so an obsolete page never starts capture. */
internal suspend fun restoreDiscoveryReadingPosition(restore: suspend () -> Unit) {
    try {
        restore()
    } catch (_: CancellationException) {
        currentCoroutineContext().ensureActive()
    }
}
