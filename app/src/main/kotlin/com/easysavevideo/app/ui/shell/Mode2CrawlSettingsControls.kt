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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.easysavevideo.app.R
import com.easysavevideo.app.theme.*
import com.easysavevideo.app.ui.EsvGlyphs
import com.easysavevideo.core.model.DiscoverySettings

internal val MODE2_MAX_PAGES_PRESETS = listOf(8, 12, 16, 24, 32, 48, 64, 80, 100)
internal val MODE2_MAIN_SITE_PAGES_PRESETS = listOf(4, 8, 12, 16, 24, 32, 48, 64, 80)
internal val MODE2_TIMEOUT_SECONDS_PRESETS = listOf(10, 15, 20, 25, 30, 45, 60, 90, 120)

internal fun mode2MaxPageChoices(current: Int): List<Int> =
    (MODE2_MAX_PAGES_PRESETS + current.takeIf { it in 8..100 }.let(::listOfNotNull)).distinct().sorted()

internal fun mode2MainSitePageChoices(current: Int, maxPages: Int): List<Int> {
    val upper = maxPages.coerceIn(8, 100)
    return (MODE2_MAIN_SITE_PAGES_PRESETS + current.takeIf { it in 4..80 }.let(::listOfNotNull))
        .filter { it <= upper }
        .distinct()
        .sorted()
}

internal fun mode2TimeoutSecondChoices(current: Int): List<Int> =
    (MODE2_TIMEOUT_SECONDS_PRESETS + current.takeIf { it in 10..120 }.let(::listOfNotNull)).distinct().sorted()

/** Mode 2 bounded crawl settings section inside Settings -> Discovery. */
@Composable
internal fun Mode2CrawlSettingsSection(
    settings: DiscoverySettings,
    enabled: Boolean,
    onEdit: (SettingsEdit) -> Unit,
) {
    val v = LocalEsvVisuals.current
    HorizontalDivider(color = v.colors.border.copy(alpha = 0.18f))
    EsvText(stringResource(R.string.settings_mode2_section_title), style = v.sectionTextStyle)
    EsvText(stringResource(R.string.settings_mode2_section_note), style = v.captionTextStyle, color = v.colors.muted)

    EsvText(stringResource(R.string.settings_mode2_max_pages_label))
    Mode2BudgetDropdown(
        current = settings.mode2MaxPages,
        choices = mode2MaxPageChoices(settings.mode2MaxPages),
        enabled = enabled,
        label = { stringResource(R.string.settings_mode2_max_pages_value, it) },
        anchorDescription = stringResource(R.string.settings_mode2_max_pages_change, settings.mode2MaxPages),
        onSelect = { onEdit(SettingsEdit.DiscoveryMode2MaxPagesSet(it)) },
    )

    val effectiveMain = minOf(settings.mode2MaxMainSitePages, settings.mode2MaxPages)
    EsvText(stringResource(R.string.settings_mode2_main_pages_label))
    Mode2BudgetDropdown(
        current = effectiveMain,
        choices = mode2MainSitePageChoices(effectiveMain, settings.mode2MaxPages),
        enabled = enabled,
        label = { stringResource(R.string.settings_mode2_main_pages_value, it) },
        anchorDescription = stringResource(R.string.settings_mode2_main_pages_change, effectiveMain),
        onSelect = { onEdit(SettingsEdit.DiscoveryMode2MaxMainSitePagesSet(it)) },
    )

    EsvText(stringResource(R.string.settings_mode2_timeout_label))
    Mode2BudgetDropdown(
        current = settings.mode2RoundTimeoutSeconds,
        choices = mode2TimeoutSecondChoices(settings.mode2RoundTimeoutSeconds),
        enabled = enabled,
        label = { stringResource(R.string.settings_mode2_timeout_value, it) },
        anchorDescription = stringResource(R.string.settings_mode2_timeout_change, settings.mode2RoundTimeoutSeconds),
        onSelect = { onEdit(SettingsEdit.DiscoveryMode2TimeoutSecondsSet(it)) },
    )
}

/** One-tap button in Settings to clear all saved Mode 2 site scan checkpoints. */
@Composable
internal fun Mode2ClearAllScanRecordsSection(
    recordCount: Int,
    enabled: Boolean,
    onClearAll: () -> Unit,
) {
    val v = LocalEsvVisuals.current
    var clearedNotice by remember { mutableStateOf(false) }
    LaunchedEffect(recordCount) {
        if (recordCount > 0) clearedNotice = false
    }
    HorizontalDivider(color = v.colors.border.copy(alpha = 0.18f))
    EsvText(stringResource(R.string.settings_mode2_clear_records_title), style = v.sectionTextStyle)
    EsvText(
        stringResource(R.string.settings_mode2_clear_records_count, recordCount),
        style = v.captionTextStyle,
        color = v.colors.muted,
    )
    if (clearedNotice && recordCount == 0) {
        EsvText(
            stringResource(R.string.settings_mode2_clear_records_done),
            style = v.captionTextStyle,
            color = v.colors.accent,
        )
    }
    EsvDestructiveButton(
        text = stringResource(R.string.settings_mode2_clear_records_button),
        onClick = {
            onClearAll()
            clearedNotice = true
        },
        enabled = enabled && recordCount > 0,
        modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
private fun Mode2BudgetDropdown(
    current: Int,
    choices: List<Int>,
    enabled: Boolean,
    label: @Composable (Int) -> String,
    anchorDescription: String,
    onSelect: (Int) -> Unit,
) {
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
        val itemPx = with(LocalDensity.current) { 48.dp.roundToPx() }
        val menuScroll = remember(open, current) { ScrollState((choices.indexOf(current) - 2).coerceAtLeast(0) * itemPx) }
        DropdownMenu(expanded = open && enabled, onDismissRequest = { open = false }, scrollState = menuScroll,
            containerColor = v.colors.surface, modifier = Modifier.heightIn(max = 360.dp)) { EsvWindowLocale {
                choices.forEach { choice ->
                    DropdownMenuItem(
                        text = { Text(label(choice), style = esvCompactBodyStyle(), color = v.colors.text) },
                        onClick = { open = false; if (choice != current) onSelect(choice) },
                        leadingIcon = if (choice == current) {
                            { Icon(EsvGlyphs.check, contentDescription = null, tint = v.colors.accent) }
                        } else null,
                        modifier = Modifier.heightIn(min = 48.dp).semantics { selected = choice == current },
                    )
                }
        } }
    }
}
