package com.easysavevideo.app.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.easysavevideo.app.R
import com.easysavevideo.app.discovery.DiscoveryPresentationPolicy
import com.easysavevideo.app.discovery.Mode2ContentFilter
import com.easysavevideo.app.discovery.Mode2SiteState
import com.easysavevideo.app.discovery.Mode2StatusKind
import com.easysavevideo.app.discovery.SiteVideoItem
import com.easysavevideo.app.theme.EsvDestructiveButton
import com.easysavevideo.app.theme.EsvSecondaryButton
import com.easysavevideo.app.theme.EsvSegmentedTabs
import com.easysavevideo.app.theme.EsvText
import com.easysavevideo.app.theme.LocalEsvVisuals
import com.easysavevideo.app.theme.esvCardBorderColor
import com.easysavevideo.app.theme.esvChipStyle
import com.easysavevideo.app.theme.esvCompactBodyStyle
import com.easysavevideo.app.theme.esvDurationPillFg

/**
 * Pure UI panel for Mode 2 (site-scoped video discovery and friend-link streaming cards).
 * Performs no direct network or persistence I/O; renders snapshots from [Mode2SiteState].
 */
@OptIn(ExperimentalLayoutApi::class, ExperimentalFoundationApi::class)
@Composable
internal fun DiscoverySiteModePanel(
    state: Mode2SiteState,
    columns: Int,
    enabled: Boolean,
    onToggleFriendLinks: (Boolean) -> Unit,
    onSelectContentFilter: (Mode2ContentFilter) -> Unit,
    onStopScan: () -> Unit,
    onClearResults: () -> Unit,
    onClearScanRecord: () -> Unit = {},
    onOpenItem: (SiteVideoItem) -> Unit,
    onLongClickItem: (SiteVideoItem) -> Unit,
    thumbnailFor: (SiteVideoItem) -> ImageBitmap? = { null },
    hasInputsToClear: Boolean = false,
    onSelectPage: (Int) -> Unit = {},
    pageSizeChoices: List<Int> = ESV_PAGER_PAGE_SIZE_CHOICES,
    onSelectPageSize: ((Int) -> Unit)? = null,
    onContinueScan: () -> Unit = {},
    onOpenChallengeInBrowser: (String) -> Unit = {},
    onRetryChallengeScan: () -> Unit = {},
    onBlacklistChallengeHost: (String) -> Unit = {},
    gridState: LazyGridState = rememberLazyGridState(),
    modifier: Modifier = Modifier,
) {
    val v = LocalEsvVisuals.current
    val presentationCopy = discoveryPresentationCopy()
    val statusText = mode2StatusMessage(state)
    val isErrorStatus = state.statusMessageKey in MODE2_ERROR_STATUSES
    val showChallengeRecovery = !state.searching &&
        (state.statusMessageKey == Mode2StatusKind.CHALLENGE_BLOCKED || state.challengeUrl != null)
    val challengeHost = (state.challengeHost ?: state.errorHost ?: state.activeSiteHost.orEmpty()).trim()
    val challengeTargetUrl = state.challengeUrl
        ?: state.restoredEntryUrl
        ?: challengeHost.takeIf { it.isNotBlank() }?.let { "https://$it/" }
    val openLabel = stringResource(R.string.flow_discoveryscreen_16)
    val blacklistLabel = stringResource(R.string.discovery_blacklist_long_press_label)
    val filterDescription = stringResource(R.string.discovery_site_mode_filter_label)
    val visibleItems = state.visibleItems
    val pagedItems = state.pagedVisibleItems
    val continueLabel = if (state.remainingQueueCount > 0) {
        stringResource(R.string.discovery_site_mode_continue_scan_count, state.remainingQueueCount)
    } else {
        stringResource(R.string.discovery_site_mode_continue_scan)
    }
    val scrollResetKey = "${state.clampedPageIndex}:${state.contentFilter.name}"
    var lastScrollResetKey by rememberSaveable { mutableStateOf<String?>(null) }
    LaunchedEffect(scrollResetKey) {
        if (lastScrollResetKey != null && lastScrollResetKey != scrollResetKey) {
            gridState.scrollToItem(0)
        }
        lastScrollResetKey = scrollResetKey
    }

    LazyVerticalGrid(
        state = gridState,
        columns = GridCells.Fixed(columns),
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(bottom = v.spacingSmall),
        horizontalArrangement = Arrangement.spacedBy(v.spacingSmall),
        verticalArrangement = Arrangement.spacedBy(v.spacingSmall),
    ) {
        item(key = "mode2-controls", span = { GridItemSpan(maxLineSpan) }) {
            val panelShape = RoundedCornerShape(v.cardCorner)
            Column(
                Modifier.fillMaxWidth()
                    .background(v.colors.surface, panelShape)
                    .border(v.borderWidth, esvCardBorderColor(), panelShape)
                    .padding(horizontal = v.spacingCompact, vertical = v.spacingSmall),
                verticalArrangement = Arrangement.spacedBy(v.spacingExtraSmall),
            ) {
                DiscoveryOptionsSwitchRow(
                    title = stringResource(R.string.discovery_site_mode_friend_links_title),
                    subtitle = stringResource(R.string.discovery_site_mode_friend_links_desc),
                    icon = EsvGlyphs.link,
                    checked = state.crawlFriendLinks,
                    enabled = enabled,
                    onCheckedChange = onToggleFriendLinks,
                )
                EsvSegmentedTabs(
                    labels = listOf(
                        stringResource(R.string.discovery_site_mode_tab_direct, state.directSiteCount),
                        stringResource(R.string.discovery_site_mode_tab_friend_links, state.friendLinkCount),
                    ),
                    selectedIndex = if (state.contentFilter == Mode2ContentFilter.FRIEND_LINKS) 1 else 0,
                    onSelect = { index ->
                        onSelectContentFilter(
                            if (index == 1) Mode2ContentFilter.FRIEND_LINKS else Mode2ContentFilter.DIRECT_SITE,
                        )
                    },
                    enabled = enabled,
                    compact = true,
                    modifier = Modifier.semantics { contentDescription = filterDescription },
                )
                val showActionsRow = state.searching ||
                    state.hasCurrentCheckpoint ||
                    state.pagesScanned > 0 ||
                    state.items.isNotEmpty() ||
                    hasInputsToClear
                if (showActionsRow) {
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(v.spacingSmall, Alignment.End),
                    ) {
                        if (state.searching) {
                            EsvDestructiveButton(
                                stringResource(R.string.discovery_site_mode_stop),
                                onClick = onStopScan,
                                enabled = enabled,
                            )
                        } else {
                            if (state.hasCurrentCheckpoint || state.pagesScanned > 0) {
                                CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
                                    TextButton(
                                        onClick = onClearScanRecord,
                                        enabled = enabled,
                                        modifier = Modifier.defaultMinSize(minWidth = 1.dp, minHeight = 32.dp),
                                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp),
                                    ) {
                                        Text(
                                            stringResource(R.string.discovery_site_mode_clear_scan_record),
                                            style = esvChipStyle(),
                                            color = v.colors.error,
                                            maxLines = 1,
                                        )
                                    }
                                }
                            }
                            if (state.items.isNotEmpty() || state.pagesScanned > 0 || hasInputsToClear) {
                                CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
                                    TextButton(
                                        onClick = onClearResults,
                                        enabled = enabled,
                                        modifier = Modifier.defaultMinSize(minWidth = 1.dp, minHeight = 32.dp),
                                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                                    ) {
                                        Text(
                                            stringResource(R.string.discovery_site_mode_clear_results),
                                            style = esvChipStyle(),
                                            color = v.colors.accent,
                                            maxLines = 1,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
                if (state.canContinueScan && !state.searching) {
                    Mode2ContinueScanButton(
                        label = continueLabel,
                        onClick = onContinueScan,
                        enabled = enabled,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                if (state.searching || statusText != null || state.pagesScanned > 0) {
                    DiscoveryOptionsNoticeBanner(error = isErrorStatus) {
                        if (statusText != null) {
                            EsvText(
                                statusText,
                                style = v.captionTextStyle,
                                color = if (isErrorStatus) v.colors.error else v.colors.text,
                            )
                        }
                        if (state.searching && state.activeSiteHost != null) {
                            EsvText(
                                stringResource(
                                    R.string.discovery_site_mode_progress,
                                    state.activeSiteHost,
                                    state.pagesScanned,
                                    state.pageBudget,
                                ),
                                style = v.captionTextStyle,
                                color = v.colors.muted,
                            )
                        } else if (state.pagesScanned > 0) {
                            val idleProgressText = if (state.scanRound > 1) {
                                stringResource(
                                    R.string.discovery_site_mode_round_progress,
                                    state.scanRound,
                                    state.pagesScanned,
                                    state.items.size,
                                )
                            } else {
                                stringResource(
                                    R.string.discovery_site_mode_idle_progress,
                                    state.pagesScanned,
                                    state.pageBudget,
                                )
                            }
                            EsvText(
                                idleProgressText,
                                style = v.captionTextStyle,
                                color = v.colors.muted,
                            )
                        }
                        if (showChallengeRecovery && state.statusMessageKey == Mode2StatusKind.CHALLENGE_BLOCKED) {
                            Mode2ChallengeSolutionActions(
                                challengeHost = challengeHost,
                                challengeTargetUrl = challengeTargetUrl,
                                enabled = enabled,
                                onOpenInBrowser = onOpenChallengeInBrowser,
                                onRetryScan = onRetryChallengeScan,
                                onBlacklistHost = onBlacklistChallengeHost,
                            )
                        }
                    }
                }
                if (showChallengeRecovery && state.statusMessageKey != Mode2StatusKind.CHALLENGE_BLOCKED) {
                    DiscoveryOptionsNoticeBanner(error = true) {
                        EsvText(
                            stringResource(R.string.discovery_site_mode_status_challenge_partial, challengeHost),
                            style = v.captionTextStyle,
                            color = v.colors.error,
                        )
                        Mode2ChallengeSolutionActions(
                            challengeHost = challengeHost,
                            challengeTargetUrl = challengeTargetUrl,
                            enabled = enabled,
                            onOpenInBrowser = onOpenChallengeInBrowser,
                            onRetryScan = onRetryChallengeScan,
                            onBlacklistHost = onBlacklistChallengeHost,
                        )
                    }
                }
            }
        }

        if (visibleItems.isEmpty() && !state.searching) {
            item(key = "mode2-empty", span = { GridItemSpan(maxLineSpan) }) {
                val emptyShape = RoundedCornerShape(v.cardCorner)
                Column(
                    Modifier.fillMaxWidth()
                        .background(v.colors.surface, emptyShape)
                        .border(v.borderWidth, esvCardBorderColor(), emptyShape)
                        .padding(v.spacingMedium),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(v.spacingSmall),
                ) {
                    DiscoveryEmptyGraphic()
                    DiscoveryCenteredText(
                        stringResource(R.string.discovery_site_mode_empty_title),
                        v.sectionTextStyle,
                        v.colors.text,
                    )
                    DiscoveryCenteredText(
                        stringResource(
                            when {
                                state.items.isEmpty() -> R.string.discovery_site_mode_empty_hint
                                state.contentFilter == Mode2ContentFilter.FRIEND_LINKS -> R.string.discovery_site_mode_filter_empty_friend
                                else -> R.string.discovery_site_mode_filter_empty_direct
                            },
                        ),
                        v.captionTextStyle,
                        v.colors.muted,
                    )
                }
            }
        }

        items(pagedItems, key = { it.id }) { item ->
            val cardShape = RoundedCornerShape(v.cardCorner)
            val topShape = RoundedCornerShape(topStart = v.cardCorner, topEnd = v.cardCorner)
            val skyBrush = Brush.verticalGradient(listOf(v.colors.surface, v.colors.accent.copy(alpha = 0.14f)))
            val waveBack = v.colors.accent.copy(alpha = 0.08f)
            val waveFront = v.colors.accent.copy(alpha = 0.14f)
            Column(
                Modifier.fillMaxWidth()
                    .clip(cardShape)
                    .border(v.borderWidth, esvCardBorderColor(selected = item.keywordMatched), cardShape)
                    .background(v.colors.surface, cardShape)
                    .combinedClickable(
                        enabled = enabled,
                        onClickLabel = openLabel,
                        onLongClickLabel = blacklistLabel,
                        role = Role.Button,
                        onClick = { onOpenItem(item) },
                        onLongClick = { onLongClickItem(item) },
                    ),
            ) {
                Box(
                    Modifier.fillMaxWidth()
                        .aspectRatio(16f / 9f)
                        .clip(topShape)
                        .background(skyBrush, topShape),
                    contentAlignment = Alignment.Center,
                ) {
                    val thumbnail = thumbnailFor(item)
                    if (thumbnail != null) {
                        Image(
                            bitmap = thumbnail,
                            contentDescription = stringResource(R.string.discovery_thumbnail_image),
                            modifier = Modifier.fillMaxSize(),
                            contentScale = ContentScale.Crop,
                        )
                    } else {
                        Canvas(Modifier.matchParentSize()) {
                            val w = size.width
                            val h = size.height
                            val back = Path().apply {
                                moveTo(0f, h * 0.56f)
                                cubicTo(w * 0.30f, h * 0.38f, w * 0.64f, h * 0.72f, w, h * 0.48f)
                                lineTo(w, h)
                                lineTo(0f, h)
                                close()
                            }
                            drawPath(back, color = waveBack)
                            val front = Path().apply {
                                moveTo(0f, h * 0.74f)
                                cubicTo(w * 0.35f, h * 0.86f, w * 0.70f, h * 0.62f, w, h * 0.72f)
                                lineTo(w, h)
                                lineTo(0f, h)
                                close()
                            }
                            drawPath(front, color = waveFront)
                        }
                        Box(
                            Modifier.size(34.dp).background(v.colors.surface.copy(alpha = 0.84f), CircleShape),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                if (item.verified) EsvGlyphs.play else EsvGlyphs.link,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp),
                                tint = v.colors.accent,
                            )
                        }
                    }
                    Box(
                        Modifier.align(Alignment.TopStart)
                            .padding(6.dp)
                            .background(v.colors.surface.copy(alpha = 0.92f), RoundedCornerShape(v.sheetCorner))
                            .padding(horizontal = 6.dp, vertical = 2.dp),
                    ) {
                        EsvText(
                            stringResource(
                                if (item.verified) R.string.discovery_site_mode_badge_verified
                                else R.string.discovery_site_mode_badge_sniff_required,
                            ),
                            style = v.captionTextStyle,
                            color = if (item.verified) v.colors.text else v.colors.muted,
                            maxLines = 1,
                        )
                    }
                    DiscoveryDurationBadge(Modifier.align(Alignment.BottomEnd)) {
                        EsvText(
                            item.durationMs?.let { DiscoveryPresentationPolicy.durationText(it, presentationCopy) }
                                ?: stringResource(R.string.flow_duration_unknown),
                            style = v.captionTextStyle,
                            color = esvDurationPillFg(),
                            maxLines = 1,
                        )
                    }
                }
                Column(
                    Modifier.fillMaxWidth().padding(horizontal = v.spacingSmall, vertical = v.spacingSmall),
                    verticalArrangement = Arrangement.spacedBy(v.spacingExtraSmall),
                ) {
                    EsvText(item.host, style = v.captionTextStyle, color = v.colors.muted, maxLines = 1)
                    EsvText(
                        item.title ?: stringResource(R.string.flow_title_unknown),
                        style = esvCompactBodyStyle().copy(fontWeight = FontWeight.SemiBold),
                        maxLines = 2,
                    )
                    item.description?.takeIf { it.isNotBlank() }?.let { desc ->
                        EsvText(desc.take(180), style = v.captionTextStyle, color = v.colors.muted, maxLines = 2)
                    }
                    FlowRow(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(v.spacingExtraSmall),
                        verticalArrangement = Arrangement.spacedBy(v.spacingExtraSmall),
                    ) {
                        DiscoveryOptionsBadge(
                            text = if (item.fromFriendLink) {
                                stringResource(R.string.discovery_site_mode_badge_friend_link, item.originHost)
                            } else {
                                stringResource(R.string.discovery_site_mode_badge_direct_site)
                            },
                            highlighted = item.fromFriendLink,
                        )
                        if (item.keywordMatched) {
                            DiscoveryOptionsBadge(
                                text = stringResource(R.string.discovery_site_mode_badge_keyword_hit),
                                highlighted = true,
                            )
                        }
                    }
                    EsvText(
                        stringResource(R.string.discovery_site_mode_card_open_hint),
                        style = v.captionTextStyle,
                        color = v.colors.muted,
                        maxLines = 1,
                    )
                }
            }
        }
        if (state.totalPages > 0 || (state.canContinueScan && !state.searching)) {
            item(key = "mode2-pager", span = { GridItemSpan(maxLineSpan) }) {
                Column(
                    Modifier.fillMaxWidth().padding(top = v.spacingExtraSmall),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(v.spacingSmall),
                ) {
                    if (state.totalPages > 0) {
                        EsvPaginationBar(
                            currentPage = state.clampedPageIndex,
                            totalPages = state.totalPages,
                            pageSize = state.pageSize,
                            enabled = enabled && !state.searching,
                            onSelectPage = onSelectPage,
                            pageSizeChoices = pageSizeChoices,
                            onSelectPageSize = onSelectPageSize,
                            prevDescription = stringResource(R.string.flow_discoveryscreen_17),
                            nextDescription = stringResource(R.string.flow_discoveryscreen_19),
                            summaryDescription = stringResource(
                                R.string.discovery_site_mode_page_summary,
                                state.clampedPageIndex + 1,
                                state.totalPages,
                                visibleItems.size,
                            ),
                        )
                    }
                    if (state.canContinueScan && !state.searching) {
                        Mode2ContinueScanButton(
                            label = continueLabel,
                            onClick = onContinueScan,
                            enabled = enabled,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun Mode2ContinueScanButton(
    label: String,
    onClick: () -> Unit,
    enabled: Boolean,
    modifier: Modifier = Modifier,
) {
    val v = LocalEsvVisuals.current
    val visual = if (enabled) v.buttonNormal else v.buttonDisabled
    androidx.compose.material3.Button(
        onClick = onClick,
        enabled = enabled,
        shape = RoundedCornerShape(v.buttonCorner),
        elevation = null,
        colors = androidx.compose.material3.ButtonDefaults.buttonColors(
            containerColor = visual.background,
            contentColor = visual.foreground,
            disabledContainerColor = v.buttonDisabled.background,
            disabledContentColor = v.buttonDisabled.foreground,
        ),
        contentPadding = PaddingValues(horizontal = v.spacingMedium, vertical = 8.dp),
        modifier = modifier.heightIn(min = 38.dp),
    ) {
        androidx.compose.material3.Icon(
            EsvGlyphs.search,
            contentDescription = null,
            modifier = Modifier.size(16.dp),
            tint = visual.foreground,
        )
        androidx.compose.foundation.layout.Spacer(Modifier.size(width = v.spacingExtraSmall, height = 0.dp))
        Text(
            text = label,
            style = com.easysavevideo.app.theme.esvCompactButtonStyle().copy(color = visual.foreground),
            maxLines = 1,
            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Mode2ChallengeSolutionActions(
    challengeHost: String,
    challengeTargetUrl: String?,
    enabled: Boolean,
    onOpenInBrowser: (String) -> Unit,
    onRetryScan: () -> Unit,
    onBlacklistHost: (String) -> Unit,
) {
    val v = LocalEsvVisuals.current
    val visual = if (enabled) v.buttonNormal else v.buttonDisabled
    Column(
        Modifier.fillMaxWidth().padding(top = 2.dp),
        verticalArrangement = Arrangement.spacedBy(v.spacingExtraSmall),
    ) {
        EsvText(
            stringResource(R.string.discovery_site_mode_challenge_guide),
            style = v.captionTextStyle,
            color = v.colors.text,
        )
        if (!challengeTargetUrl.isNullOrBlank()) {
            androidx.compose.material3.Button(
                onClick = { onOpenInBrowser(challengeTargetUrl) },
                enabled = enabled,
                shape = RoundedCornerShape(v.buttonCorner),
                elevation = null,
                colors = androidx.compose.material3.ButtonDefaults.buttonColors(
                    containerColor = visual.background,
                    contentColor = visual.foreground,
                    disabledContainerColor = v.buttonDisabled.background,
                    disabledContentColor = v.buttonDisabled.foreground,
                ),
                contentPadding = PaddingValues(horizontal = v.spacingMedium, vertical = 6.dp),
                modifier = Modifier.fillMaxWidth().heightIn(min = 38.dp),
            ) {
                Icon(
                    EsvGlyphs.link,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp),
                    tint = visual.foreground,
                )
                androidx.compose.foundation.layout.Spacer(Modifier.size(width = v.spacingExtraSmall, height = 0.dp))
                Text(
                    text = stringResource(R.string.discovery_site_mode_challenge_open_browser),
                    style = com.easysavevideo.app.theme.esvCompactButtonStyle().copy(color = visual.foreground),
                    maxLines = 1,
                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                )
            }
        }
        FlowRow(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(v.spacingSmall),
            verticalArrangement = Arrangement.spacedBy(v.spacingExtraSmall),
        ) {
            CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
                androidx.compose.material3.OutlinedButton(
                    onClick = onRetryScan,
                    enabled = enabled,
                    shape = RoundedCornerShape(v.buttonCorner),
                    border = androidx.compose.foundation.BorderStroke(
                        v.borderWidth,
                        v.colors.border.copy(alpha = if (enabled) 0.40f else 0.22f),
                    ),
                    colors = androidx.compose.material3.ButtonDefaults.outlinedButtonColors(
                        containerColor = v.colors.surface,
                        contentColor = v.colors.text,
                        disabledContainerColor = v.colors.elevated,
                        disabledContentColor = v.colors.muted,
                    ),
                    contentPadding = PaddingValues(horizontal = v.spacingCompact, vertical = 4.dp),
                    modifier = Modifier.defaultMinSize(minWidth = 1.dp, minHeight = 34.dp),
                ) {
                    Text(
                        text = stringResource(R.string.discovery_site_mode_challenge_retry),
                        style = esvChipStyle(),
                        maxLines = 1,
                    )
                }
            }
            if (challengeHost.isNotBlank()) {
                CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
                    TextButton(
                        onClick = { onBlacklistHost(challengeHost) },
                        enabled = enabled,
                        modifier = Modifier.defaultMinSize(minWidth = 1.dp, minHeight = 34.dp),
                        contentPadding = PaddingValues(horizontal = v.spacingSmall, vertical = 4.dp),
                    ) {
                        Text(
                            text = stringResource(R.string.discovery_site_mode_challenge_blacklist),
                            style = esvChipStyle(),
                            color = if (enabled) v.colors.error else v.colors.muted,
                            maxLines = 1,
                        )
                    }
                }
            }
        }
    }
}

private val MODE2_ERROR_STATUSES = setOf(
    Mode2StatusKind.MISSING_SITE_URL,
    Mode2StatusKind.INVALID_URL,
    Mode2StatusKind.INVALID_KEYWORD,
    Mode2StatusKind.SITE_BLACKLISTED,
    Mode2StatusKind.ROBOTS_DENIED,
    Mode2StatusKind.CHALLENGE_BLOCKED,
    Mode2StatusKind.FAILED,
)

@Composable
private fun mode2StatusMessage(state: Mode2SiteState): String? = when (state.statusMessageKey) {
    null, Mode2StatusKind.IDLE -> null
    Mode2StatusKind.CRAWLING_SITE -> stringResource(R.string.discovery_site_mode_status_scanning)
    Mode2StatusKind.SEARCHING_SITE -> stringResource(R.string.discovery_site_mode_status_keyword_searching, state.activeKeyword)
    Mode2StatusKind.COMPLETED -> stringResource(R.string.discovery_site_mode_status_done, state.items.size)
    Mode2StatusKind.NO_MATCHES -> stringResource(R.string.discovery_site_mode_status_no_matches, state.activeKeyword)
    Mode2StatusKind.MISSING_SITE_URL -> stringResource(R.string.discovery_site_mode_status_no_sites)
    Mode2StatusKind.INVALID_URL -> stringResource(R.string.discovery_site_mode_status_invalid_url)
    Mode2StatusKind.INVALID_KEYWORD -> stringResource(R.string.discovery_site_mode_status_invalid_keyword)
    Mode2StatusKind.SITE_BLACKLISTED -> stringResource(
        R.string.discovery_site_mode_status_blacklisted,
        state.errorHost ?: state.activeSiteHost.orEmpty(),
    )
    Mode2StatusKind.ROBOTS_DENIED -> stringResource(
        R.string.discovery_site_mode_status_robots_denied,
        state.errorHost ?: state.activeSiteHost.orEmpty(),
    )
    Mode2StatusKind.CHALLENGE_BLOCKED -> stringResource(
        R.string.discovery_site_mode_status_challenge,
        state.errorHost ?: state.activeSiteHost.orEmpty(),
    )
    Mode2StatusKind.STOPPED -> stringResource(R.string.discovery_site_mode_status_stopped)
    Mode2StatusKind.FAILED -> stringResource(
        R.string.discovery_site_mode_status_network_error,
        state.errorHost ?: state.activeSiteHost.orEmpty(),
    )
}
