package com.easysavevideo.app.ui.shell

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.easysavevideo.app.R
import com.easysavevideo.app.theme.*
import com.easysavevideo.app.ui.EsvGlyphs
import com.easysavevideo.core.model.*

/**
 * V7 B4: discovery parameters as segmented and dropdown controls. Only presentation changes: every
 * control emits an existing-range SettingsEdit to the same owner, and keeps no preference draft.
 * The open/closed state of a menu is the only local state.
 */
internal val DISCOVERY_COLUMN_CHOICES = 1..6
internal val DISCOVERY_PAGE_SIZE_CHOICES = 1..100
/** The filter panel kept its ten-item steps (10..100); the current value stays listed if it is not a step. */
internal fun discoveryPanelPageSizeChoices(current: Int): List<Int> =
    ((10..100 step 10).toList() + current.takeIf { it in DISCOVERY_PAGE_SIZE_CHOICES }.let(::listOfNotNull)).distinct().sorted()

internal fun discoveryIntensityShortLabel(mode: DiscoveryMode): Int = when (mode) {
    DiscoveryMode.POWER_SAVING -> R.string.disc7_intensity_power
    DiscoveryMode.BALANCED -> R.string.disc7_intensity_balanced
    DiscoveryMode.AGGRESSIVE -> R.string.disc7_intensity_active
}

@Composable
private fun segmentColors(): SegmentedButtonColors {
    val v = LocalEsvVisuals.current
    return SegmentedButtonDefaults.colors(activeContainerColor = v.colors.accent, activeContentColor = v.colors.onAccent,
        activeBorderColor = v.colors.accent, inactiveContainerColor = v.colors.surface, inactiveContentColor = v.colors.text,
        inactiveBorderColor = v.colors.border, disabledActiveContainerColor = v.colors.elevated, disabledActiveContentColor = v.colors.muted,
        disabledInactiveContainerColor = v.colors.surface, disabledInactiveContentColor = v.colors.muted)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun DiscoveryColumnsSegmented(columns: Int, enabled: Boolean, onSelect: (Int) -> Unit) {
    val choices = DISCOVERY_COLUMN_CHOICES.toList()
    SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
        choices.forEachIndexed { index, value ->
            val description = pluralStringResource(R.plurals.disc7_columns_segment, value, value)
            SegmentedButton(selected = columns == value, onClick = { onSelect(value) }, enabled = enabled,
                shape = SegmentedButtonDefaults.itemShape(index, choices.size), colors = segmentColors(),
                icon = {}, modifier = Modifier.heightIn(min = 48.dp).semantics { contentDescription = description }) {
                Text("$value")
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun DiscoveryIntensitySegmented(mode: DiscoveryMode, enabled: Boolean, onSelect: (DiscoveryMode) -> Unit) {
    val v = LocalEsvVisuals.current
    val modes = DiscoveryMode.entries
    val fontScale = LocalDensity.current.fontScale
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        // A narrow container (tablet sidebar ~300dp, or large text) cannot fit three one-line segments: the
        // short label wrapped ("Save power"). Fall back to the same choices as a dropdown; never truncate.
        val narrow = maxWidth < intensitySegmentMinWidth(fontScale) * modes.size
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(v.spacingExtraSmall)) {
            if (narrow) {
                // The dropdown shows each full label itself, so no separate description line is repeated.
                val current = stringResource(discoveryIntensityLabel(mode))
                DiscoveryDropdown(mode, modes, enabled, { stringResource(discoveryIntensityLabel(it)) },
                    stringResource(R.string.disc7_intensity_change, current), onSelect)
            } else {
                SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                    modes.forEachIndexed { index, entry ->
                        val full = stringResource(discoveryIntensityLabel(entry))
                        SegmentedButton(selected = mode == entry, onClick = { onSelect(entry) }, enabled = enabled,
                            shape = SegmentedButtonDefaults.itemShape(index, modes.size), colors = segmentColors(),
                            icon = {}, modifier = Modifier.heightIn(min = 48.dp).semantics { contentDescription = full }) {
                            Text(stringResource(discoveryIntensityShortLabel(entry)), softWrap = true)
                        }
                    }
                }
                // The short segment names are paired with the full existing description of the selected mode.
                EsvText(stringResource(discoveryIntensityLabel(mode)), style = v.captionTextStyle, color = v.colors.muted)
            }
        }
    }
}

/** Width one intensity segment needs for a one-line short label; scales with the user's font size. */
internal fun intensitySegmentMinWidth(fontScale: Float): androidx.compose.ui.unit.Dp = 120.dp * fontScale.coerceAtLeast(1f)

/** A labelled anchor with a checked menu; the menu window re-applies the in-app language. */
@Composable
private fun <T> DiscoveryDropdown(current: T, choices: List<T>, enabled: Boolean, label: @Composable (T) -> String,
    anchorDescription: String, onSelect: (T) -> Unit) {
    val v = LocalEsvVisuals.current
    var open by remember { mutableStateOf(false) }
    Box {
        OutlinedButton(
            onClick = { open = true },
            enabled = enabled,
            shape = RoundedCornerShape(v.corner),
            border = BorderStroke(v.borderWidth, esvCardBorderColor()),
            colors = ButtonDefaults.outlinedButtonColors(
                containerColor = v.colors.bg,
                contentColor = v.colors.text,
                disabledContainerColor = v.colors.elevated,
                disabledContentColor = v.colors.muted,
            ),
            contentPadding = PaddingValues(horizontal = v.spacingCompact, vertical = v.spacingSmall),
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).semantics { contentDescription = anchorDescription },
        ) {
            Text(
                text = label(current),
                style = esvCompactBodyStyle(),
                color = if (enabled) v.colors.text else v.colors.muted,
                modifier = Modifier.weight(1f),
            )
            Icon(EsvGlyphs.chevron, contentDescription = null, Modifier.size(18.dp).rotate(90f), tint = v.colors.muted)
        }
        // Opens near the current value (two rows of context above it) instead of always at the first choice.
        val itemPx = with(LocalDensity.current) { 48.dp.roundToPx() }
        val menuScroll = remember(open, current) { ScrollState((choices.indexOf(current) - 2).coerceAtLeast(0) * itemPx) }
        DropdownMenu(expanded = open && enabled, onDismissRequest = { open = false }, scrollState = menuScroll,
            containerColor = v.colors.surface, modifier = Modifier.heightIn(max = 360.dp)) { EsvWindowLocale {
            choices.forEach { choice ->
                DropdownMenuItem(text = { Text(label(choice), style = esvCompactBodyStyle(), color = v.colors.text) },
                    onClick = { open = false; if (choice != current) onSelect(choice) },
                    leadingIcon = if (choice == current) { { Icon(EsvGlyphs.check, contentDescription = null, tint = v.colors.accent) } } else null,
                    modifier = Modifier.heightIn(min = 48.dp).semantics { selected = choice == current })
            }
        } }
    }
}

@Composable
internal fun DiscoveryPageSizeDropdown(pageSize: Int, choices: List<Int>, enabled: Boolean, onSelect: (Int) -> Unit) {
    DiscoveryDropdown(pageSize, choices, enabled, { stringResource(R.string.disc7_pagesize_value, it) },
        stringResource(R.string.disc7_pagesize_change, pageSize), onSelect)
}

@Composable
internal fun DiscoveryRepeatDropdown(policy: RepeatPolicy, enabled: Boolean, onSelect: (RepeatPolicy) -> Unit) {
    val current = stringResource(discoveryRepeatLabel(policy))
    DiscoveryDropdown(policy, RepeatPolicy.entries, enabled, { stringResource(discoveryRepeatLabel(it)) },
        stringResource(R.string.disc7_repeat_change, current), onSelect)
}
