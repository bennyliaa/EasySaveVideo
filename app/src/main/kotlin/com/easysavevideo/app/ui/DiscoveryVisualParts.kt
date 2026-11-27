package com.easysavevideo.app.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.easysavevideo.app.R
import com.easysavevideo.app.theme.*

internal val ESV_PAGER_PAGE_SIZE_CHOICES = listOf(10, 20, 30)

internal fun compactPageWindow(current: Int, totalPages: Int, maxButtons: Int = 5): List<Int> {
    if (totalPages <= 0) return emptyList()
    val width = maxButtons.coerceAtLeast(1)
    if (totalPages <= width) return (0 until totalPages).toList()
    val clamped = current.coerceIn(0, totalPages - 1)
    val start = (clamped - width / 2).coerceIn(0, totalPages - width)
    return (start until start + width).toList()
}

internal fun chooseAdaptivePagerButtonCount(
    availableWidthDp: Float,
    fixedChromeWidthDp: Float,
    pageWidthsForCount: (Int) -> List<Float>,
    spacingDp: Float = 2f,
    totalPages: Int,
    maxButtons: Int = 5,
    safetyMarginDp: Float = 4f,
): Int {
    if (totalPages <= 0) return 0
    val upper = minOf(maxButtons.coerceAtLeast(1), totalPages)
    val budget = (availableWidthDp - safetyMarginDp).coerceAtLeast(0f)
    for (count in upper downTo 1) {
        val widths = pageWidthsForCount(count)
        // Outer Row has 6 fixed items (First, <, >, Last, [N]/Total, PerPage) plus widths.size page pills.
        val totalWidth = fixedChromeWidthDp + widths.sum() + (5 + widths.size) * spacingDp
        if (totalWidth <= budget) return count
    }
    return 1
}

internal fun parsePageJumpTarget(input: String, totalPages: Int): Int? {
    if (totalPages <= 0) return null
    val parsed = input.trim().toIntOrNull() ?: return null
    return parsed.coerceIn(1, totalPages) - 1
}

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
    Row(modifier.fillMaxWidth().padding(vertical = 1.dp), horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically) {
        EsvBrandMark(v.iconSize * 1.35f)
        Spacer(Modifier.width(v.spacingSmall))
        Column {
            val name = stringResource(R.string.ui_app_name)
            val latin = stringResource(R.string.discovery_visual_brand_latin)
            EsvText(name, style = v.sectionTextStyle)
            // The Latin brand line is a subtitle only where the localized name differs (zh-CN).
            if (latin != name) EsvText(latin, style = v.captionTextStyle, color = v.colors.accent)
        }
    }
}

@Composable
internal fun DiscoveryGlyph(icon: ImageVector, modifier: Modifier = Modifier, tint: androidx.compose.ui.graphics.Color = LocalEsvVisuals.current.colors.muted) {
    Icon(icon, contentDescription = null, modifier.size(LocalEsvVisuals.current.iconSize), tint = tint)
}

/** Scenic coastal wave and lighthouse hero banner on the new-tab page (PPT 6), drawn with SkinKit colors only. */
@Composable
internal fun DiscoveryHeroBanner(modifier: Modifier = Modifier) {
    val v = LocalEsvVisuals.current
    val shape = RoundedCornerShape(v.cardCorner)
    val skyBrush = Brush.verticalGradient(listOf(v.colors.surface, v.colors.accent.copy(alpha = 0.14f)))
    val waveOne = v.colors.accent.copy(alpha = 0.06f)
    val waveTwo = v.colors.accent.copy(alpha = 0.09f)
    val waveThree = v.colors.accent.copy(alpha = 0.12f)
    val waveFour = v.colors.accent.copy(alpha = 0.14f)
    val crestStroke = v.colors.surface.copy(alpha = 0.45f)
    val headlandColor = v.colors.border.copy(alpha = 0.22f)
    val towerColor = v.colors.border.copy(alpha = 0.36f)
    val beaconOuter = v.colors.accent.copy(alpha = 0.12f)
    val beaconCore = v.colors.accent.copy(alpha = 0.28f)
    Box(
        modifier
            .fillMaxWidth()
            .heightIn(min = 98.dp)
            .clip(shape)
            .background(skyBrush, shape)
            .border(v.borderWidth, esvCardBorderColor(), shape),
    ) {
        Canvas(Modifier.matchParentSize()) {
            val w = size.width
            val h = size.height
            // Distant coastal headland and lighthouse silhouette on the right half so left slogan breathes.
            val headland = Path().apply {
                moveTo(w * 0.54f, h)
                cubicTo(w * 0.62f, h * 0.64f, w * 0.76f, h * 0.52f, w * 0.90f, h * 0.58f)
                lineTo(w, h * 0.61f)
                lineTo(w, h)
                close()
            }
            drawPath(headland, color = headlandColor)

            val towerCenterX = w * 0.80f
            val towerBaseY = h * 0.57f
            val towerTopY = h * 0.27f
            val lanternTopY = h * 0.20f
            drawCircle(
                color = beaconOuter,
                radius = h * 0.16f,
                center = Offset(towerCenterX, lanternTopY + h * 0.03f),
            )
            drawCircle(
                color = beaconCore,
                radius = h * 0.06f,
                center = Offset(towerCenterX, lanternTopY + h * 0.03f),
            )
            val lighthouse = Path().apply {
                moveTo(towerCenterX - w * 0.022f, towerBaseY)
                lineTo(towerCenterX - w * 0.013f, towerTopY)
                lineTo(towerCenterX + w * 0.013f, towerTopY)
                lineTo(towerCenterX + w * 0.022f, towerBaseY)
                close()
                // Lantern cap
                moveTo(towerCenterX - w * 0.016f, towerTopY)
                lineTo(towerCenterX, lanternTopY)
                lineTo(towerCenterX + w * 0.016f, towerTopY)
                close()
            }
            drawPath(lighthouse, color = towerColor)

            fun drawWave(startY: Float, cp1X: Float, cp1Y: Float, cp2X: Float, cp2Y: Float, endY: Float, color: androidx.compose.ui.graphics.Color, crest: Boolean = false) {
                val fill = Path().apply {
                    moveTo(0f, startY)
                    cubicTo(cp1X, cp1Y, cp2X, cp2Y, w, endY)
                    lineTo(w, h)
                    lineTo(0f, h)
                    close()
                }
                drawPath(fill, color = color)
                if (crest) {
                    val line = Path().apply {
                        moveTo(0f, startY)
                        cubicTo(cp1X, cp1Y, cp2X, cp2Y, w, endY)
                    }
                    drawPath(line, color = crestStroke, style = Stroke(width = 1.5.dp.toPx()))
                }
            }

            drawWave(h * 0.58f, w * 0.26f, h * 0.44f, w * 0.56f, h * 0.70f, h * 0.48f, waveOne)
            drawWave(h * 0.68f, w * 0.30f, h * 0.78f, w * 0.64f, h * 0.50f, h * 0.60f, waveTwo, crest = true)
            drawWave(h * 0.78f, w * 0.34f, h * 0.66f, w * 0.68f, h * 0.86f, h * 0.70f, waveThree, crest = true)
            drawWave(h * 0.88f, w * 0.28f, h * 0.94f, w * 0.72f, h * 0.76f, h * 0.82f, waveFour)
        }
        EsvText(
            stringResource(R.string.discovery_visual_hero_slogan),
            style = v.sectionTextStyle,
            color = v.colors.text,
            modifier = Modifier
                .align(Alignment.CenterStart)
                .fillMaxWidth(0.62f)
                .padding(start = v.spacingMedium, top = v.spacingSmall, bottom = v.spacingSmall, end = v.spacingSmall),
        )
    }
}

/** History, bookmarks and Incognito quick entries on the Discover page. */
@Composable
internal fun DiscoveryQuickEntries(
    enabled: Boolean,
    onHistory: () -> Unit,
    onBookmarks: () -> Unit,
    onIncognito: () -> Unit,
    incognitoActive: Boolean = false,
) {
    val v = LocalEsvVisuals.current
    val shape = RoundedCornerShape(v.cardCorner)
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(v.spacingSmall)) {
        val entries = listOf(
            Triple(EsvGlyphs.history, R.string.ui_history, onHistory),
            Triple(EsvGlyphs.bookmark, R.string.ui_bookmarks, onBookmarks),
            Triple(
                EsvGlyphs.incognito,
                if (incognitoActive) R.string.disc_v8_incognito_chip_on else R.string.ui_incognito,
                onIncognito,
            ),
        )
        entries.forEachIndexed { index, (icon, label, action) ->
            val highlighted = index == 2 && incognitoActive
            Column(Modifier.weight(1f).heightIn(min = 60.dp)
                .clip(shape)
                .background(if (highlighted) v.colors.accent.copy(alpha = 0.12f) else v.colors.surface, shape)
                .border(v.borderWidth, esvCardBorderColor(selected = highlighted), shape)
                .clickable(enabled = enabled, role = Role.Button, onClick = action)
                .padding(horizontal = v.spacingSmall, vertical = 6.dp), horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(v.spacingExtraSmall, Alignment.CenterVertically)) {
                Box(Modifier.size(34.dp).background(
                    if (highlighted) v.colors.accent else v.colors.accent.copy(alpha = 0.12f),
                    CircleShape,
                ), contentAlignment = Alignment.Center) {
                    DiscoveryGlyph(icon, tint = if (highlighted) v.colors.onAccent else v.colors.accent)
                }
                EsvText(
                    stringResource(label),
                    style = v.captionTextStyle.copy(fontWeight = if (highlighted) FontWeight.SemiBold else FontWeight.Normal),
                    color = if (highlighted) v.colors.accent else v.colors.text,
                )
            }
        }
    }
}

@Composable
internal fun DiscoveryIncognitoChip(
    active: Boolean,
    enabled: Boolean,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val v = LocalEsvVisuals.current
    val chipShape = RoundedCornerShape(v.corner)
    val label = stringResource(if (active) R.string.disc_v8_incognito_chip_on else R.string.disc_v8_incognito_chip_off)
    Row(
        modifier = modifier
            .heightIn(min = 32.dp)
            .clip(chipShape)
            .background(if (active) v.colors.accent else v.colors.surface, chipShape)
            .border(v.borderWidth, if (active) v.colors.accent else esvCardBorderColor(), chipShape)
            .clickable(enabled = enabled, role = Role.Switch, onClick = onToggle)
            .semantics {
                contentDescription = label
                selected = active
            }
            .padding(horizontal = 8.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        Icon(
            imageVector = EsvGlyphs.incognito,
            contentDescription = null,
            modifier = Modifier.size(14.dp),
            tint = if (active) v.colors.onAccent else v.colors.accent,
        )
        Text(
            text = label,
            style = esvChipStyle().copy(
                color = if (active) v.colors.onAccent else v.colors.text,
                fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium,
            ),
            maxLines = 1,
        )
    }
}

@Composable
internal fun DiscoveryIncognitoBanner(
    onExit: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val v = LocalEsvVisuals.current
    val shape = RoundedCornerShape(v.corner)
    Row(
        modifier = modifier
            .fillMaxWidth()
            .background(v.colors.accent.copy(alpha = 0.10f), shape)
            .border(v.borderWidth, v.colors.accent.copy(alpha = 0.32f), shape)
            .padding(horizontal = v.spacingSmall, vertical = 3.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(v.spacingExtraSmall),
    ) {
        Icon(
            imageVector = EsvGlyphs.incognito,
            contentDescription = null,
            modifier = Modifier.size(15.dp),
            tint = v.colors.accent,
        )
        Text(
            text = stringResource(R.string.disc_v8_incognito_banner),
            style = v.captionTextStyle.copy(color = v.colors.text),
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        androidx.compose.runtime.CompositionLocalProvider(
            androidx.compose.material3.LocalMinimumInteractiveComponentSize provides androidx.compose.ui.unit.Dp.Unspecified,
        ) {
            TextButton(
                onClick = onExit,
                contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp),
                modifier = Modifier.defaultMinSize(minWidth = 1.dp, minHeight = 26.dp),
            ) {
                Text(
                    text = stringResource(R.string.disc_v8_incognito_exit),
                    style = esvChipStyle().copy(color = v.colors.accent, fontWeight = FontWeight.SemiBold),
                    maxLines = 1,
                )
            }
        }
    }
}

/** Session-only list (PPT 6). Clearing it never touches Seen History, saved media or browser history. */
@Composable
internal fun DiscoveryRecentSearches(queries: List<String>, enabled: Boolean, onPick: (String) -> Unit, onClear: () -> Unit) {
    if (queries.isEmpty()) return
    val v = LocalEsvVisuals.current
    val cardShape = RoundedCornerShape(v.cardCorner)
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            EsvText(stringResource(R.string.discovery_visual_recent_title), style = esvSubheadingStyle(), modifier = Modifier.weight(1f))
            TextButton(onClick = onClear, enabled = enabled, modifier = Modifier.heightIn(min = 48.dp)) {
                Icon(EsvGlyphs.clear, contentDescription = null, Modifier.size(18.dp), tint = v.colors.accent)
                Text(stringResource(R.string.discovery_visual_recent_clear), style = esvChipStyle(), modifier = Modifier.padding(start = v.spacingExtraSmall))
            }
        }
        Column(
            Modifier.fillMaxWidth()
                .clip(cardShape)
                .background(v.colors.surface, cardShape)
                .border(v.borderWidth, esvCardBorderColor(), cardShape)
                .padding(vertical = 2.dp),
        ) {
            queries.forEachIndexed { index, query ->
                if (index > 0) {
                    HorizontalDivider(
                        modifier = Modifier.padding(horizontal = v.spacingSmall),
                        color = v.colors.border.copy(alpha = 0.16f),
                    )
                }
                val label = stringResource(R.string.discovery_visual_recent_pick, query)
                Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable(enabled = enabled, onClickLabel = label, role = Role.Button) { onPick(query) }
                    .padding(horizontal = v.spacingMedium), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(v.spacingSmall)) {
                    DiscoveryGlyph(EsvGlyphs.search)
                    EsvText(query, modifier = Modifier.weight(1f), maxLines = 1)
                    DiscoveryGlyph(EsvGlyphs.chevron)
                }
            }
        }
    }
}

/** Duration chip over the thumbnail's end-bottom corner; colors follow [esvDurationPillBg] / [esvDurationPillFg]. */
@Composable
internal fun DiscoveryDurationBadge(modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    val v = LocalEsvVisuals.current
    Box(
        modifier
            .padding(v.spacingExtraSmall)
            .background(esvDurationPillBg(), RoundedCornerShape(v.corner))
            .padding(horizontal = v.spacingExtraSmall, vertical = 2.dp),
    ) {
        content()
    }
}

/** Numbered pager row; navigation itself is supplied by the screen's existing guarded calls. */
@Composable
internal fun DiscoveryPagerRow(pageIndex: Int, materializedPages: Int, enabled: Boolean,
    previous: @Composable () -> Unit, next: @Composable () -> Unit, slots: Int = 5, onPage: (Int) -> Unit) {
    val v = LocalEsvVisuals.current
    // One row; very long windows scroll sideways instead of wrapping under the navigation bar.
    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(2.dp),
        verticalAlignment = Alignment.CenterVertically) {
        previous()
        discoveryPageWindow(pageIndex, materializedPages, slots).forEach { page ->
            if (page == null) EsvText("…", style = v.bodyTextStyle, color = v.colors.muted,
                modifier = Modifier.align(Alignment.CenterVertically))
            else {
                val current = page == pageIndex
                val label = stringResource(if (current) R.string.discovery_visual_page_current else R.string.discovery_visual_page_number, page + 1)
                val pillShape = RoundedCornerShape(v.corner)
                if (current) Box(
                    Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                        .semantics { contentDescription = label; selected = true },
                    contentAlignment = Alignment.Center,
                ) {
                    Box(
                        Modifier.sizeIn(minWidth = 36.dp, minHeight = 36.dp)
                            .background(v.colors.accent, pillShape)
                            .padding(horizontal = v.spacingSmall),
                        contentAlignment = Alignment.Center,
                    ) {
                        EsvText("${page + 1}", style = esvCompactBodyStyle().copy(fontWeight = FontWeight.SemiBold), color = v.colors.onAccent)
                    }
                } else Box(
                    Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                        .clip(pillShape)
                        .clickable(enabled = enabled, role = Role.Button, onClick = { onPage(page) })
                        .semantics { contentDescription = label },
                    contentAlignment = Alignment.Center,
                ) {
                    Box(
                        Modifier.sizeIn(minWidth = 36.dp, minHeight = 36.dp)
                            .background(if (enabled) v.colors.surface else v.colors.elevated, pillShape)
                            .border(v.borderWidth, esvCardBorderColor(), pillShape)
                            .padding(horizontal = v.spacingSmall),
                        contentAlignment = Alignment.Center,
                    ) {
                        EsvText("${page + 1}", style = esvCompactBodyStyle(), color = if (enabled) v.colors.text else v.colors.muted)
                    }
                }
            }
        }
        next()
    }
}

/** Unified compact single-row pagination bar: 首页 < 1 2 3 4 5 > 尾页  1/30  20/页 */
@Composable
internal fun EsvPaginationBar(
    currentPage: Int,
    totalPages: Int,
    pageSize: Int,
    enabled: Boolean,
    onSelectPage: (Int) -> Unit,
    modifier: Modifier = Modifier,
    onPrevious: () -> Unit = { onSelectPage(currentPage - 1) },
    onNext: () -> Unit = { onSelectPage(currentPage + 1) },
    prevEnabled: Boolean = enabled && currentPage > 0,
    nextEnabled: Boolean = enabled && totalPages > 1 && currentPage + 1 < totalPages,
    pageSizeChoices: List<Int> = ESV_PAGER_PAGE_SIZE_CHOICES,
    onSelectPageSize: ((Int) -> Unit)? = null,
    prevDescription: String? = null,
    nextDescription: String? = null,
    summaryDescription: String? = null,
) {
    val safeTotal = totalPages.coerceAtLeast(1)
    val clamped = currentPage.coerceIn(0, safeTotal - 1)
    val v = LocalEsvVisuals.current
    val pillShape = RoundedCornerShape(v.corner)
    val pagerTextStyle = esvChipStyle().copy(fontSize = 13.sp, lineHeight = 16.sp)
    val pagerSelectedStyle = pagerTextStyle.copy(fontWeight = FontWeight.SemiBold)
    val pagerMenuStyle = esvCompactBodyStyle()
    val controlHeightDp = 38
    val firstLastMinWidthDp = 30
    val navArrowMinWidthDp = 20
    val pageNumMinWidthDp = 22
    val perPageMinWidthDp = 36
    val navHPaddingDp = 3
    val labelHPaddingDp = 3
    val spacingDp = 2f
    val firstEnabled = enabled && clamped > 0
    val lastEnabled = enabled && safeTotal > 1 && clamped < safeTotal - 1
    val sizeMenuOpen = androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(false) }
    val pageInput = androidx.compose.runtime.remember {
        val text = (clamped + 1).toString()
        androidx.compose.runtime.mutableStateOf(
            androidx.compose.ui.text.input.TextFieldValue(text, androidx.compose.ui.text.TextRange(text.length)),
        )
    }
    val pageInputFocused = androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(false) }
    val focusManager = androidx.compose.ui.platform.LocalFocusManager.current
    val jumpDesc = stringResource(R.string.pager_jump_input_desc, safeTotal)
    val firstLabel = stringResource(R.string.pager_first)
    val lastLabel = stringResource(R.string.pager_last)
    val perPageLabel = stringResource(R.string.pager_per_page, pageSize)
    val totalSuffix = "/$safeTotal"
    val hasPageSizeMenu = onSelectPageSize != null && pageSizeChoices.isNotEmpty()
    val textMeasurer = androidx.compose.ui.text.rememberTextMeasurer()
    val density = androidx.compose.ui.platform.LocalDensity.current
    val digits = maxOf(pageInput.value.text.length, safeTotal.toString().length).coerceIn(1, 4)
    val inputWidthDp = ((8f + digits * 8f) * density.fontScale.coerceAtLeast(1f)).coerceAtLeast(22f)

    fun measureTextDp(text: String, style: androidx.compose.ui.text.TextStyle): Float {
        val widthPx = textMeasurer.measure(
            text = androidx.compose.ui.text.AnnotatedString(text),
            style = style,
            maxLines = 1,
            softWrap = false,
        ).size.width
        return with(density) { widthPx.toDp().value }
    }

    fun pillWidthDp(text: String, minWidthDp: Int, hPaddingDp: Int, style: androidx.compose.ui.text.TextStyle): Float =
        maxOf(minWidthDp.toFloat(), measureTextDp(text, style) + hPaddingDp * 2f)

    androidx.compose.runtime.LaunchedEffect(clamped, safeTotal) {
        if (!pageInputFocused.value) {
            val text = (clamped + 1).toString()
            pageInput.value = androidx.compose.ui.text.input.TextFieldValue(text, androidx.compose.ui.text.TextRange(text.length))
        }
    }

    androidx.compose.runtime.LaunchedEffect(pageInputFocused.value) {
        if (pageInputFocused.value) {
            val text = pageInput.value.text
            pageInput.value = pageInput.value.copy(selection = androidx.compose.ui.text.TextRange(0, text.length))
        }
    }

    fun submitPageJump(clearFocus: Boolean) {
        val target = parsePageJumpTarget(pageInput.value.text, safeTotal)
        if (target != null && enabled && safeTotal > 1 && target != clamped) {
            val text = (target + 1).toString()
            pageInput.value = androidx.compose.ui.text.input.TextFieldValue(text, androidx.compose.ui.text.TextRange(text.length))
            onSelectPage(target)
        } else {
            val text = (clamped + 1).toString()
            pageInput.value = androidx.compose.ui.text.input.TextFieldValue(text, androidx.compose.ui.text.TextRange(text.length))
        }
        if (clearFocus) focusManager.clearFocus()
    }

    BoxWithConstraints(
        modifier = modifier.fillMaxWidth(),
        contentAlignment = Alignment.Center,
    ) {
        val fixedChromeWidthDp =
            pillWidthDp(firstLabel, firstLastMinWidthDp, labelHPaddingDp, pagerTextStyle) +
                pillWidthDp("<", navArrowMinWidthDp, navHPaddingDp, pagerTextStyle) +
                pillWidthDp(">", navArrowMinWidthDp, navHPaddingDp, pagerTextStyle) +
                pillWidthDp(lastLabel, firstLastMinWidthDp, labelHPaddingDp, pagerTextStyle) +
                (inputWidthDp + 1f + measureTextDp(totalSuffix, pagerTextStyle) + 1f) +
                if (hasPageSizeMenu) {
                    pillWidthDp(perPageLabel, perPageMinWidthDp, labelHPaddingDp, pagerTextStyle)
                } else {
                    measureTextDp(perPageLabel, pagerTextStyle)
                }
        val visibleButtonCount = chooseAdaptivePagerButtonCount(
            availableWidthDp = maxWidth.value,
            fixedChromeWidthDp = fixedChromeWidthDp,
            pageWidthsForCount = { count ->
                compactPageWindow(clamped, safeTotal, maxButtons = count).map { page ->
                    val style = if (page == clamped) pagerSelectedStyle else pagerTextStyle
                    pillWidthDp("${page + 1}", pageNumMinWidthDp, navHPaddingDp, style)
                }
            },
            spacingDp = spacingDp,
            totalPages = safeTotal,
            maxButtons = 5,
            safetyMarginDp = 3f,
        )
        Row(
            modifier = Modifier.horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(spacingDp.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            PagerPillButton(
                text = firstLabel,
                enabled = firstEnabled,
                selected = false,
                contentDescriptionText = null,
                textStyle = pagerTextStyle,
                minWidthDp = firstLastMinWidthDp,
                minHeightDp = controlHeightDp,
                horizontalPaddingDp = labelHPaddingDp,
                onClick = { onSelectPage(0) },
            )
            PagerPillButton(
                text = "<",
                enabled = prevEnabled,
                selected = false,
                contentDescriptionText = prevDescription,
                textStyle = pagerTextStyle,
                minWidthDp = navArrowMinWidthDp,
                minHeightDp = controlHeightDp,
                horizontalPaddingDp = navHPaddingDp,
                onClick = onPrevious,
            )
            compactPageWindow(clamped, safeTotal, maxButtons = visibleButtonCount).forEach { page ->
                val current = page == clamped
                val pageCd = stringResource(
                    if (current) R.string.discovery_visual_page_current else R.string.discovery_visual_page_number,
                    page + 1,
                )
                PagerPillButton(
                    text = "${page + 1}",
                    enabled = enabled && !current,
                    selected = current,
                    contentDescriptionText = pageCd,
                    textStyle = pagerTextStyle,
                    minWidthDp = pageNumMinWidthDp,
                    minHeightDp = controlHeightDp,
                    horizontalPaddingDp = navHPaddingDp,
                    onClick = { onSelectPage(page) },
                )
            }
            PagerPillButton(
                text = ">",
                enabled = nextEnabled,
                selected = false,
                contentDescriptionText = nextDescription,
                textStyle = pagerTextStyle,
                minWidthDp = navArrowMinWidthDp,
                minHeightDp = controlHeightDp,
                horizontalPaddingDp = navHPaddingDp,
                onClick = onNext,
            )
            PagerPillButton(
                text = lastLabel,
                enabled = lastEnabled,
                selected = false,
                contentDescriptionText = null,
                textStyle = pagerTextStyle,
                minWidthDp = firstLastMinWidthDp,
                minHeightDp = controlHeightDp,
                horizontalPaddingDp = labelHPaddingDp,
                onClick = { onSelectPage(safeTotal - 1) },
            )
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(1.dp),
                modifier = if (summaryDescription != null) {
                    Modifier.semantics { contentDescription = summaryDescription }
                } else {
                    Modifier
                },
            ) {
                Box(
                    Modifier
                        .width(inputWidthDp.dp)
                        .height(controlHeightDp.dp)
                        .clip(pillShape)
                        .background(if (enabled) v.colors.surface else v.colors.elevated, pillShape)
                        .border(
                            v.borderWidth,
                            if (pageInputFocused.value) v.colors.accent else esvCardBorderColor(),
                            pillShape,
                        )
                        .padding(horizontal = 2.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    androidx.compose.foundation.text.BasicTextField(
                        value = pageInput.value,
                        onValueChange = { raw ->
                            val filtered = raw.text.filter { it.isDigit() }.take(5)
                            pageInput.value = raw.copy(
                                text = filtered,
                                selection = androidx.compose.ui.text.TextRange(
                                    raw.selection.start.coerceIn(0, filtered.length),
                                    raw.selection.end.coerceIn(0, filtered.length),
                                ),
                            )
                        },
                        enabled = enabled,
                        singleLine = true,
                        textStyle = pagerTextStyle.copy(
                            color = if (enabled) v.colors.text else v.colors.muted,
                            textAlign = TextAlign.Center,
                            fontWeight = FontWeight.Medium,
                        ),
                        cursorBrush = androidx.compose.ui.graphics.SolidColor(v.colors.accent),
                        keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
                            keyboardType = androidx.compose.ui.text.input.KeyboardType.Number,
                            imeAction = androidx.compose.ui.text.input.ImeAction.Go,
                        ),
                        keyboardActions = androidx.compose.foundation.text.KeyboardActions(
                            onGo = { submitPageJump(clearFocus = true) },
                            onDone = { submitPageJump(clearFocus = true) },
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .semantics { contentDescription = jumpDesc }
                            .onFocusChanged { state ->
                                val nowFocused = state.isFocused
                                if (nowFocused && !pageInputFocused.value) {
                                    pageInputFocused.value = true
                                    val t = pageInput.value.text
                                    pageInput.value = pageInput.value.copy(selection = androidx.compose.ui.text.TextRange(0, t.length))
                                } else if (pageInputFocused.value && !nowFocused) {
                                    pageInputFocused.value = false
                                    submitPageJump(clearFocus = false)
                                } else {
                                    pageInputFocused.value = nowFocused
                                }
                            },
                    )
                }
                Text(
                    text = totalSuffix,
                    style = pagerTextStyle.copy(color = v.colors.muted),
                    maxLines = 1,
                    softWrap = false,
                )
            }
            if (hasPageSizeMenu) {
                Box {
                    Box(
                        Modifier
                            .sizeIn(minWidth = perPageMinWidthDp.dp, minHeight = controlHeightDp.dp)
                            .clip(pillShape)
                            .background(if (enabled) v.colors.surface else v.colors.elevated, pillShape)
                            .border(v.borderWidth, esvCardBorderColor(), pillShape)
                            .clickable(enabled = enabled, role = Role.Button) { sizeMenuOpen.value = true }
                            .padding(horizontal = labelHPaddingDp.dp, vertical = 4.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = perPageLabel,
                            style = pagerTextStyle.copy(color = if (enabled) v.colors.text else v.colors.muted),
                            maxLines = 1,
                            softWrap = false,
                        )
                    }
                    androidx.compose.material3.DropdownMenu(
                        expanded = sizeMenuOpen.value && enabled, onDismissRequest = { sizeMenuOpen.value = false },
                        modifier = Modifier.background(v.colors.elevated)) { com.easysavevideo.app.ui.shell.EsvWindowLocale {
                            pageSizeChoices.distinct().forEach { choice ->
                                androidx.compose.material3.DropdownMenuItem(
                                    text = {
                                        Text(
                                            stringResource(R.string.pager_per_page, choice),
                                            style = pagerMenuStyle.copy(
                                                color = if (choice == pageSize) v.colors.accent else v.colors.text,
                                                fontWeight = if (choice == pageSize) FontWeight.SemiBold else FontWeight.Normal,
                                            ),
                                        )
                                    },
                                    onClick = {
                                        sizeMenuOpen.value = false
                                        if (choice != pageSize) onSelectPageSize?.invoke(choice)
                                    },
                                )
                            }
                        }
                    }
                }
            } else {
                Text(
                    text = perPageLabel,
                    style = pagerTextStyle.copy(color = v.colors.muted),
                    maxLines = 1,
                    softWrap = false,
                )
            }
        }
    }
}

@Composable
private fun PagerPillButton(
    text: String,
    enabled: Boolean,
    selected: Boolean,
    contentDescriptionText: String?,
    textStyle: androidx.compose.ui.text.TextStyle,
    minWidthDp: Int = 24,
    minHeightDp: Int = 38,
    horizontalPaddingDp: Int = 4,
    onClick: () -> Unit,
) {
    val v = LocalEsvVisuals.current
    val pillShape = RoundedCornerShape(v.corner)
    val bgColor = when {
        selected -> v.colors.accent
        enabled -> v.colors.surface
        else -> v.colors.elevated
    }
    val borderColor = if (selected) v.colors.accent else esvCardBorderColor()
    val fgColor = when {
        selected -> v.colors.onAccent
        enabled -> v.colors.text
        else -> v.colors.muted
    }
    Box(
        modifier = Modifier
            .sizeIn(minWidth = minWidthDp.dp, minHeight = minHeightDp.dp)
            .clip(pillShape)
            .background(bgColor, pillShape)
            .border(v.borderWidth, borderColor, pillShape)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .then(
                if (contentDescriptionText != null) {
                    Modifier.semantics {
                        contentDescription = contentDescriptionText
                        if (selected) this.selected = true
                    }
                } else {
                    Modifier.semantics {
                        if (selected) this.selected = true
                    }
                },
            )
            .padding(horizontal = horizontalPaddingDp.dp, vertical = 4.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = text,
            style = textStyle.copy(
                color = fgColor,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            ),
            maxLines = 1,
            softWrap = false,
        )
    }
}

internal data class DiscoverySourceMenuChoice(
    val namespace: String,
    val label: String,
    val selected: Boolean,
)

/** Compact filter capsule bar under the phone search row (PPT 7); fits on one line at 360dp and wraps at 2x font. */
@Composable
@OptIn(ExperimentalLayoutApi::class)
internal fun DiscoveryFilterChipRow(
    sourceSummary: String,
    policy: String,
    onOpen: () -> Unit,
    sourceChoices: List<DiscoverySourceMenuChoice> = emptyList(),
    allSourcesSelected: Boolean = true,
    sourceMenuEnabled: Boolean = true,
    onSelectAllSources: (() -> Unit)? = null,
    onSelectSource: ((String) -> Unit)? = null,
    onManageSources: (() -> Unit)? = null,
    trailing: @Composable () -> Unit = {},
) {
    val v = LocalEsvVisuals.current
    val chipShape = RoundedCornerShape(v.sheetCorner)
    val chipStyle = esvChipStyle()
    val hasSourceDropdown = onSelectAllSources != null && onSelectSource != null
    val sourceMenuExpanded = androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(false) }
    FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(v.spacingExtraSmall),
        verticalArrangement = Arrangement.spacedBy(v.spacingExtraSmall), itemVerticalAlignment = Alignment.CenterVertically) {
        Box(modifier = Modifier.weight(1f, fill = false)) {
            Box(
                modifier = Modifier
                    .heightIn(min = 38.dp)
                    .clip(chipShape)
                    .clickable(
                        enabled = if (hasSourceDropdown) sourceMenuEnabled else true,
                        role = Role.Button,
                        onClick = {
                            if (hasSourceDropdown) {
                                sourceMenuExpanded.value = true
                            } else {
                                onOpen()
                            }
                        },
                    ),
                contentAlignment = Alignment.Center,
            ) {
                Row(
                    modifier = Modifier
                        .clip(chipShape)
                        .background(v.colors.elevated, chipShape)
                        .border(v.borderWidth, v.colors.border.copy(alpha = 0.28f), chipShape)
                        .padding(horizontal = v.spacingCompact, vertical = 5.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(v.spacingExtraSmall),
                ) {
                    Text(
                        text = stringResource(R.string.discovery_visual_source_chip, sourceSummary),
                        style = chipStyle.copy(color = v.colors.text, fontWeight = FontWeight.Medium),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    Icon(
                        EsvGlyphs.chevron,
                        contentDescription = null,
                        modifier = Modifier.size(14.dp).rotate(90f),
                        tint = v.colors.accent,
                    )
                }
            }
            if (hasSourceDropdown) {
                androidx.compose.material3.DropdownMenu(
                    expanded = sourceMenuExpanded.value && sourceMenuEnabled, onDismissRequest = { sourceMenuExpanded.value = false },
                    modifier = Modifier.background(v.colors.elevated)) { com.easysavevideo.app.ui.shell.EsvWindowLocale {
                        androidx.compose.material3.DropdownMenuItem(
                            leadingIcon = {
                                if (allSourcesSelected) {
                                    Icon(
                                        EsvGlyphs.check,
                                        contentDescription = null,
                                        modifier = Modifier.size(16.dp),
                                        tint = v.colors.accent,
                                    )
                                }
                            },
                            text = {
                                Text(
                                    stringResource(R.string.discovery_visual_source_all),
                                    style = esvCompactBodyStyle().copy(
                                        color = if (allSourcesSelected) v.colors.accent else v.colors.text,
                                        fontWeight = if (allSourcesSelected) FontWeight.SemiBold else FontWeight.Normal,
                                    ),
                                )
                            },
                            onClick = {
                                sourceMenuExpanded.value = false
                                onSelectAllSources?.invoke()
                            },
                        )
                        sourceChoices.forEach { choice ->
                            androidx.compose.material3.DropdownMenuItem(
                                leadingIcon = {
                                    if (choice.selected) {
                                        Icon(
                                            EsvGlyphs.check,
                                            contentDescription = null,
                                            modifier = Modifier.size(16.dp),
                                            tint = v.colors.accent,
                                        )
                                    }
                                },
                                text = {
                                    Text(
                                        choice.label,
                                        style = esvCompactBodyStyle().copy(
                                            color = if (choice.selected) v.colors.accent else v.colors.text,
                                            fontWeight = if (choice.selected) FontWeight.SemiBold else FontWeight.Normal,
                                        ),
                                    )
                                },
                                onClick = {
                                    sourceMenuExpanded.value = false
                                    onSelectSource?.invoke(choice.namespace)
                                },
                            )
                        }
                        if (onManageSources != null) {
                            HorizontalDivider(color = v.colors.border.copy(alpha = 0.16f))
                            androidx.compose.material3.DropdownMenuItem(
                                leadingIcon = {
                                    Icon(
                                        EsvGlyphs.tools,
                                        contentDescription = null,
                                        modifier = Modifier.size(16.dp),
                                        tint = v.colors.muted,
                                    )
                                },
                                text = {
                                    Text(
                                        stringResource(R.string.disc_v8_source_manage_menu),
                                        style = esvCompactBodyStyle().copy(color = v.colors.muted),
                                    )
                                },
                                onClick = {
                                    sourceMenuExpanded.value = false
                                    onManageSources()
                                },
                            )
                        }
                    }
                }
            }
        }
        Box(
            modifier = Modifier
                .heightIn(min = 38.dp)
                .clip(chipShape)
                .clickable(role = Role.Button, onClick = onOpen),
            contentAlignment = Alignment.Center,
        ) {
            Row(
                modifier = Modifier
                    .clip(chipShape)
                    .background(v.colors.accent, chipShape)
                    .padding(horizontal = v.spacingCompact, vertical = 5.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Icon(
                    EsvGlyphs.filter,
                    contentDescription = null,
                    modifier = Modifier.size(13.dp),
                    tint = v.colors.onAccent,
                )
                Text(
                    text = policy,
                    style = chipStyle.copy(color = v.colors.onAccent, fontWeight = FontWeight.SemiBold),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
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

/** Compact coastal wave + lighthouse empty-state illustration backed solely by SkinKit tokens (PPT 25). */
@Composable
internal fun DiscoveryEmptyGraphic(modifier: Modifier = Modifier) {
    val v = LocalEsvVisuals.current
    val halo = v.colors.accent.copy(alpha = 0.10f)
    val ridge = v.colors.border.copy(alpha = 0.22f)
    val tower = v.colors.border.copy(alpha = 0.34f)
    val waveBack = v.colors.accent.copy(alpha = 0.14f)
    val waveFront = v.colors.accent.copy(alpha = 0.24f)
    Canvas(modifier.size(width = 104.dp, height = 56.dp)) {
        val w = size.width
        val h = size.height
        val cx = w * 0.56f
        val cy = h * 0.36f
        drawCircle(color = halo, radius = h * 0.30f, center = Offset(cx, cy))
        val cliff = Path().apply {
            moveTo(w * 0.32f, h * 0.72f)
            cubicTo(w * 0.44f, h * 0.56f, w * 0.62f, h * 0.56f, w * 0.72f, h * 0.72f)
            lineTo(w * 0.72f, h)
            lineTo(w * 0.32f, h)
            close()
        }
        drawPath(cliff, color = ridge)
        val lighthouse = Path().apply {
            moveTo(cx - w * 0.03f, h * 0.62f)
            lineTo(cx - w * 0.018f, h * 0.32f)
            lineTo(cx + w * 0.018f, h * 0.32f)
            lineTo(cx + w * 0.03f, h * 0.62f)
            close()
        }
        drawPath(lighthouse, color = tower)
        val back = Path().apply {
            moveTo(w * 0.06f, h * 0.78f)
            cubicTo(w * 0.28f, h * 0.64f, w * 0.66f, h * 0.88f, w * 0.94f, h * 0.72f)
            lineTo(w * 0.94f, h)
            lineTo(w * 0.06f, h)
            close()
        }
        drawPath(back, color = waveBack)
        val front = Path().apply {
            moveTo(w * 0.06f, h * 0.88f)
            cubicTo(w * 0.36f, h * 0.98f, w * 0.68f, h * 0.78f, w * 0.94f, h * 0.88f)
        }
        drawPath(front, color = waveFront, style = Stroke(width = 2.dp.toPx()))
    }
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
            EsvCompactPrimaryButton(stringResource(R.string.discovery_visual_empty_change_source), onClick = onChangeSource, enabled = enabled, icon = EsvGlyphs.search)
            OutlinedButton(onClick = onAdjustFilters, enabled = enabled, shape = RoundedCornerShape(v.buttonCorner),
                border = BorderStroke(v.borderWidth, v.colors.border.copy(alpha = if (enabled) 0.40f else 0.22f)),
                colors = ButtonDefaults.outlinedButtonColors(
                    containerColor = v.colors.surface,
                    contentColor = v.colors.text,
                    disabledContainerColor = v.colors.elevated,
                    disabledContentColor = v.colors.muted,
                ),
                contentPadding = PaddingValues(horizontal = v.spacingCompact, vertical = v.spacingSmall),
                modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp)) {
                Icon(EsvGlyphs.filter, contentDescription = null, Modifier.size(18.dp))
                Text(stringResource(R.string.discovery_visual_empty_adjust_filters),
                    style = esvCompactButtonStyle(), maxLines = 1, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(start = v.spacingExtraSmall))
            }
            onApplyDraft?.let { EsvCompactPrimaryButton(stringResource(R.string.discovery_visual_apply_filters), onClick = it, enabled = enabled, maxLines = 2) }
            // Safe search blocks sources that cannot honour it; turning it off goes through the existing confirmation.
            onDisableSafeSearch?.let { EsvCompactPrimaryButton(stringResource(R.string.discovery_visual_empty_safe_search), onClick = it, enabled = enabled, maxLines = 2) }
        }
    }
}

/** PPT 25 tips, after the actions. */
@Composable
internal fun DiscoveryEmptyTips() {
    val v = LocalEsvVisuals.current
    val shape = RoundedCornerShape(v.cardCorner)
    Column(Modifier.fillMaxWidth()
        .background(v.colors.surface, shape)
        .border(v.borderWidth, esvCardBorderColor(), shape)
        .padding(horizontal = v.spacingCompact, vertical = v.spacingSmall),
        horizontalAlignment = Alignment.Start,
        verticalArrangement = Arrangement.spacedBy(2.dp)) {
        EsvText(stringResource(R.string.discovery_visual_empty_tips_title), style = esvSubheadingStyle(), color = v.colors.text)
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
    val validInputs = widthDp.isFinite() && widthDp > 0 && fontScale.isFinite() && fontScale > 0 && gapDp.isFinite() && gapDp >= 0
    val effectiveScale = if (!wide && validInputs && fontScale <= 1.30f) 1f else fontScale
    val narrow = discoveryResponsiveLayout(widthDp, effectiveScale, requestedColumns, gapDp).columns
    if (!wide || !validInputs) return narrow
    val scale = fontScale.takeIf { it.isFinite() && it > 0 }?.coerceAtLeast(1f) ?: 1f
    val fits = kotlin.math.floor((widthDp + gapDp) / (200f * scale + gapDp)).toInt().coerceIn(1, 6)
    return maxOf(narrow, fits)
}

/** The shell's Settings entry when this page hosts it (narrow pages); otherwise nothing. */
@Composable
internal fun DiscoverySettingsButton(showLabel: Boolean = false) {
    val entry = com.easysavevideo.app.ui.shell.LocalEsvPageSettingsEntry.current ?: return
    val label = stringResource(R.string.ui_settings)
    val visuals = LocalEsvVisuals.current
    if (!showLabel) {
        androidx.compose.runtime.CompositionLocalProvider(
            androidx.compose.material3.LocalMinimumInteractiveComponentSize provides androidx.compose.ui.unit.Dp.Unspecified,
        ) {
            androidx.compose.material3.IconButton(
                onClick = entry.open,
                enabled = entry.enabled,
                modifier = Modifier.size(32.dp),
            ) {
                Icon(Icons.Default.Settings, contentDescription = label, modifier = Modifier.size(18.dp), tint = visuals.colors.text)
            }
        }
    } else {
        Column(
            modifier = Modifier
                .sizeIn(minWidth = 40.dp, minHeight = 40.dp)
                .clip(RoundedCornerShape(visuals.corner))
                .clickable(enabled = entry.enabled, role = Role.Button, onClick = entry.open)
                .padding(horizontal = visuals.spacingExtraSmall, vertical = 2.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            Icon(Icons.Default.Settings, contentDescription = null, modifier = Modifier.size(20.dp), tint = visuals.colors.text)
            Text(
                text = label,
                style = visuals.captionTextStyle.copy(color = visuals.colors.muted),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}
