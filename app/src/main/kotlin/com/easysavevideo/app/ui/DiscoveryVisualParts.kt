package com.easysavevideo.app.ui

import androidx.compose.foundation.background
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Settings
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.easysavevideo.app.R
import com.easysavevideo.app.theme.*

/**
 * Pager slots for already materialized pages only (PPT 7: an unknown total never shows a fake last page).
 * `null` is a gap. The first and last loaded pages stay reachable; the window follows the current page.
 */
internal fun discoveryPageWindow(current: Int, materialized: Int, slots: Int = 5): List<Int?> {
    if (materialized <= 0) return emptyList()
    val last = materialized - 1
    val page = current.coerceIn(0, last)
    val width = slots.coerceAtLeast(3)
    if (materialized <= width) return (0..last).toList()
    val inner = (width - 2).coerceAtLeast(1)
    var start = (page - inner / 2).coerceIn(1, (last - inner).coerceAtLeast(1))
    val end = (start + inner - 1).coerceAtMost(last - 1)
    start = (end - inner + 1).coerceAtLeast(1)
    return buildList {
        add(0)
        if (start > 1) add(null)
        addAll(start..end)
        if (end < last - 1) add(null)
        add(last)
    }
}

/** Brand header of the new-tab page (PPT 6). Wave mark plus localized name; no concept-art banner. */
@Composable
internal fun DiscoveryBrandHeader(modifier: Modifier = Modifier) {
    val v = LocalEsvVisuals.current
    Row(modifier.fillMaxWidth().padding(vertical = v.spacingSmall), horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically) {
        EsvBrandMark(v.iconSize * 2)
        Spacer(Modifier.width(v.spacingSmall))
        Column {
            val name = stringResource(R.string.ui_app_name)
            val latin = stringResource(R.string.discovery_visual_brand_latin)
            EsvText(name, style = v.titleTextStyle)
            // The Latin brand line is a subtitle only where the localized name differs (zh-CN).
            if (latin != name) EsvText(latin, style = v.captionTextStyle, color = v.colors.accent)
        }
    }
}

@Composable
internal fun DiscoveryGlyph(icon: ImageVector, modifier: Modifier = Modifier, tint: androidx.compose.ui.graphics.Color = LocalEsvVisuals.current.colors.muted) {
    Icon(icon, contentDescription = null, modifier.size(LocalEsvVisuals.current.iconSize), tint = tint)
}

/** History, bookmarks and Incognito open existing browser surfaces; nothing is pre-authorized here. */
@Composable
internal fun DiscoveryQuickEntries(enabled: Boolean, onHistory: () -> Unit, onBookmarks: () -> Unit, onIncognito: () -> Unit) {
    val v = LocalEsvVisuals.current
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(v.spacingSmall)) {
        listOf(Triple(EsvGlyphs.history, R.string.ui_history, onHistory), Triple(EsvGlyphs.bookmark, R.string.ui_bookmarks, onBookmarks),
            Triple(EsvGlyphs.incognito, R.string.ui_incognito, onIncognito)).forEach { (icon, label, action) ->
            Column(Modifier.weight(1f).heightIn(min = 72.dp)
                .background(v.colors.surface, RoundedCornerShape(v.cardCorner))
                .border(v.borderWidth, v.colors.border, RoundedCornerShape(v.cardCorner))
                .clickable(enabled = enabled, role = Role.Button, onClick = action)
                .padding(v.spacingSmall), horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(v.spacingExtraSmall, Alignment.CenterVertically)) {
                DiscoveryGlyph(icon, tint = v.colors.text)
                EsvText(stringResource(label), style = v.captionTextStyle)
            }
        }
    }
}

/** Session-only list (PPT 6). Clearing it never touches Seen History, saved media or browser history. */
@Composable
internal fun DiscoveryRecentSearches(queries: List<String>, enabled: Boolean, onPick: (String) -> Unit, onClear: () -> Unit) {
    val v = LocalEsvVisuals.current
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(v.spacingExtraSmall)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            EsvText(stringResource(R.string.discovery_visual_recent_title), style = v.sectionTextStyle, modifier = Modifier.weight(1f))
            if (queries.isNotEmpty()) TextButton(onClick = onClear, enabled = enabled, modifier = Modifier.heightIn(min = 48.dp)) {
                Icon(EsvGlyphs.clear, contentDescription = null, Modifier.size(v.iconSize), tint = v.colors.accent)
                Text(stringResource(R.string.discovery_visual_recent_clear), modifier = Modifier.padding(start = v.spacingExtraSmall))
            }
        }
        if (queries.isEmpty()) EsvText(stringResource(R.string.discovery_visual_recent_empty), style = v.captionTextStyle, color = v.colors.muted)
        queries.forEach { query ->
            val label = stringResource(R.string.discovery_visual_recent_pick, query)
            Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable(enabled = enabled, onClickLabel = label, role = Role.Button) { onPick(query) }
                .padding(horizontal = v.spacingSmall), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(v.spacingSmall)) {
                DiscoveryGlyph(EsvGlyphs.search)
                EsvText(query, modifier = Modifier.weight(1f), maxLines = 1)
                DiscoveryGlyph(EsvGlyphs.chevron)
            }
        }
    }
}

/** Duration chip over the thumbnail's end-bottom corner; colours are snapshot roles only. */
@Composable
internal fun DiscoveryDurationBadge(modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    val v = LocalEsvVisuals.current
    Box(modifier.padding(v.spacingExtraSmall).background(v.colors.bg.copy(alpha = .86f), RoundedCornerShape(v.corner))
        .padding(horizontal = v.spacingExtraSmall)) {
        content()
    }
}

/** Numbered pager row; navigation itself is supplied by the screen's existing guarded calls. */
@Composable
internal fun DiscoveryPagerRow(pageIndex: Int, materializedPages: Int, enabled: Boolean,
    previous: @Composable () -> Unit, next: @Composable () -> Unit, slots: Int = 5, onPage: (Int) -> Unit) {
    val v = LocalEsvVisuals.current
    // One row; very long windows scroll sideways instead of wrapping under the navigation bar.
    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(v.spacingExtraSmall),
        verticalAlignment = Alignment.CenterVertically) {
        previous()
        discoveryPageWindow(pageIndex, materializedPages, slots).forEach { page ->
            if (page == null) EsvText("…", style = v.bodyTextStyle, color = v.colors.muted,
                modifier = Modifier.align(Alignment.CenterVertically))
            else {
                val current = page == pageIndex
                val label = stringResource(if (current) R.string.discovery_visual_page_current else R.string.discovery_visual_page_number, page + 1)
                if (current) Box(Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                    .background(v.colors.accent, RoundedCornerShape(v.buttonCorner))
                    .semantics { contentDescription = label; selected = true }, contentAlignment = Alignment.Center) {
                    EsvText("${page + 1}", color = v.colors.onAccent)
                } else OutlinedButton(onClick = { onPage(page) }, enabled = enabled,
                    shape = RoundedCornerShape(v.buttonCorner), contentPadding = PaddingValues(0.dp),
                    modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp).semantics { contentDescription = label }) {
                    Text("${page + 1}")
                }
            }
        }
        next()
    }
}

/** Filter chips under the phone search row (PPT 7); both open the existing options surface. */
@Composable
@OptIn(ExperimentalLayoutApi::class)
internal fun DiscoveryFilterChipRow(sourceSummary: String, policy: String, onOpen: () -> Unit, trailing: @Composable () -> Unit = {}) {
    val v = LocalEsvVisuals.current
    // Chips keep their full text (UI V1 acceptance) and wrap instead of scrolling sideways: in a sideways
    // scroll the trailing status toggle sat half off-screen ("状态详情" read as "状态"), and 2x font hid more (V7 B3).
    FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(v.spacingSmall),
        verticalArrangement = Arrangement.spacedBy(v.spacingExtraSmall)) {
        androidx.compose.material3.AssistChip(onClick = onOpen, modifier = Modifier.heightIn(min = 48.dp),
            label = { Text(stringResource(R.string.discovery_visual_source_chip, sourceSummary), maxLines = 1) },
            leadingIcon = { Icon(EsvGlyphs.filter, contentDescription = null, Modifier.size(v.iconSize)) })
        androidx.compose.material3.FilterChip(selected = true, onClick = onOpen, modifier = Modifier.heightIn(min = 48.dp),
            label = { Text(policy, maxLines = 1) },
            colors = androidx.compose.material3.FilterChipDefaults.filterChipColors(
                selectedContainerColor = v.colors.accent, selectedLabelColor = v.colors.onAccent))
        trailing()
    }
}

/** One radio row with standard selection semantics; the label is the whole 48dp target. */
@Composable
internal fun DiscoveryRadioRow(label: String, selected: Boolean, enabled: Boolean, onSelect: () -> Unit) {
    val v = LocalEsvVisuals.current
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
        .selectable(selected = selected, enabled = enabled, role = Role.RadioButton, onClick = onSelect),
        verticalAlignment = Alignment.CenterVertically) {
        RadioButton(selected = selected, onClick = null, enabled = enabled,
            colors = RadioButtonDefaults.colors(selectedColor = v.colors.accent, unselectedColor = v.colors.muted))
        Spacer(Modifier.width(v.spacingSmall))
        EsvText(label, style = v.bodyTextStyle)
    }
}

@Composable
internal fun DiscoveryRadioGroup(content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxWidth().selectableGroup(), content = content)
}

/** PPT 25 next steps. Each action reaches an existing destination; nothing retries or searches. */
@Composable
internal fun DiscoveryEmptyNextSteps(enabled: Boolean, onChangeSource: () -> Unit, onAdjustFilters: () -> Unit,
    onDisableSafeSearch: (() -> Unit)? = null, onApplyDraft: (() -> Unit)? = null) {
    val v = LocalEsvVisuals.current
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(v.spacingSmall)) {
        androidx.compose.foundation.layout.FlowRow(horizontalArrangement = Arrangement.spacedBy(v.spacingSmall, Alignment.CenterHorizontally),
            verticalArrangement = Arrangement.spacedBy(v.spacingSmall)) {
            // Safe search blocks sources that cannot honour it; turning it off goes through the existing confirmation.
            onDisableSafeSearch?.let { EsvButton(stringResource(R.string.discovery_visual_empty_safe_search), onClick = it, enabled = enabled) }
            onApplyDraft?.let { EsvButton(stringResource(R.string.discovery_visual_apply_filters), onClick = it, enabled = enabled) }
            EsvButton(stringResource(R.string.discovery_visual_empty_change_source), onClick = onChangeSource, enabled = enabled)
            OutlinedButton(onClick = onAdjustFilters, enabled = enabled, shape = RoundedCornerShape(v.buttonCorner),
                modifier = Modifier.heightIn(min = 48.dp)) {
                Icon(EsvGlyphs.filter, contentDescription = null, Modifier.size(v.iconSize))
                Text(stringResource(R.string.discovery_visual_empty_adjust_filters), modifier = Modifier.padding(start = v.spacingExtraSmall))
            }
        }
    }
}

/** PPT 25 tips, after the actions. */
@Composable
internal fun DiscoveryEmptyTips() {
    val v = LocalEsvVisuals.current
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(v.spacingExtraSmall)) {
        EsvText(stringResource(R.string.discovery_visual_empty_tips_title), style = v.sectionTextStyle, color = v.colors.muted)
        listOf(R.string.discovery_visual_empty_tip_source, R.string.discovery_visual_empty_tip_filters,
            R.string.discovery_visual_empty_tip_address).forEach {
            EsvText("• " + stringResource(it), style = v.captionTextStyle, color = v.colors.muted)
        }
    }
}

/** A titled card section for the tablet filter sidebar. */
@Composable
internal fun DiscoverySidebarSection(title: String, content: @Composable ColumnScope.() -> Unit) {
    val v = LocalEsvVisuals.current
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(v.spacingExtraSmall)) {
        EsvText(title, style = v.captionTextStyle, color = v.colors.muted)
        content()
    }
}

@Composable
internal fun DiscoveryCenteredText(text: String, style: androidx.compose.ui.text.TextStyle, color: androidx.compose.ui.graphics.Color) {
    Text(text, style = style.copy(color = color), textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth())
}

/** Bodies that mean "no (more) results here" and therefore offer the PPT 25 next steps. */
internal val DISCOVERY_EMPTY_RESULT_STATES = setOf(
    com.easysavevideo.app.discovery.DiscoveryBodyState.EXHAUSTED, com.easysavevideo.app.discovery.DiscoveryBodyState.NO_SOURCES,
    com.easysavevideo.app.discovery.DiscoveryBodyState.INVALID_QUERY, com.easysavevideo.app.discovery.DiscoveryBodyState.SOURCE_CONFIGURATION,
    com.easysavevideo.app.discovery.DiscoveryBodyState.UNSUPPORTED_FILTER, com.easysavevideo.app.discovery.DiscoveryBodyState.FAILED,
    com.easysavevideo.app.discovery.DiscoveryBodyState.IDLE)

/** Lazy-grid key of the trailing pager item; result keys are fingerprints and never take this form. */
internal const val DISCOVERY_PAGER_ITEM_KEY = "esv:discovery-pager"

/**
 * Wide windows (PPT 8) fill the available width with cards of at least 200dp (scaled with text) instead
 * of capping at the persisted column preference; narrow windows keep the preference. Layout only.
 */
internal fun discoveryGridColumns(widthDp: Float, fontScale: Float, requestedColumns: Int, gapDp: Float, wide: Boolean): Int {
    val narrow = discoveryResponsiveLayout(widthDp, fontScale, requestedColumns, gapDp).columns
    if (!wide || !widthDp.isFinite() || widthDp <= 0 || !gapDp.isFinite() || gapDp < 0) return narrow
    val scale = fontScale.takeIf { it.isFinite() && it > 0 }?.coerceAtLeast(1f) ?: 1f
    val fits = kotlin.math.floor((widthDp + gapDp) / (200f * scale + gapDp)).toInt().coerceIn(1, 6)
    return maxOf(narrow, fits)
}

/** The shell's Settings entry when this page hosts it (narrow Discover); otherwise nothing. */
@Composable
internal fun DiscoverySettingsButton() {
    val entry = com.easysavevideo.app.ui.shell.LocalEsvPageSettingsEntry.current ?: return
    androidx.compose.material3.IconButton(onClick = entry.open, enabled = entry.enabled, modifier = Modifier.heightIn(min = 48.dp)) {
        Icon(Icons.Default.Settings, contentDescription = stringResource(R.string.ui_settings),
            tint = LocalEsvVisuals.current.colors.text)
    }
}
