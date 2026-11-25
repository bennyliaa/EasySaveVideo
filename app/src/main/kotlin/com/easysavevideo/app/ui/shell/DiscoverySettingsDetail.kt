package com.easysavevideo.app.ui.shell

import androidx.compose.foundation.layout.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import com.easysavevideo.app.R
import com.easysavevideo.app.theme.*
import com.easysavevideo.core.model.*

internal fun discoveryRepeatLabel(policy: RepeatPolicy): Int = when (policy) {
    RepeatPolicy.PREFER_NEW -> R.string.discovery_copy_74
    RepeatPolicy.HIDE_WATCHED -> R.string.discovery_copy_75
    RepeatPolicy.HIDE_SHOWN -> R.string.discovery_copy_76
    RepeatPolicy.SHOW_ALL -> R.string.discovery_copy_77
}
internal fun discoveryIntensityLabel(mode: DiscoveryMode): Int = when (mode) {
    DiscoveryMode.POWER_SAVING -> R.string.discovery_copy_19
    DiscoveryMode.BALANCED -> R.string.discovery_copy_20
    DiscoveryMode.AGGRESSIVE -> R.string.discovery_copy_21
}

/** The existing AppSettings owner remains authoritative; this page stores no preference draft. */
@Composable internal fun DiscoverySettingsDetail(
    settings: DiscoverySettings,
    enabled: Boolean,
    onEdit: (SettingsEdit) -> Unit,
    extraSection: @Composable () -> Unit = {},
) {
    val v = LocalEsvVisuals.current
    EsvText(stringResource(R.string.settings_discovery_scope), style = v.captionTextStyle)
    if (!enabled) EsvText(stringResource(R.string.settings_discovery_wait), style = v.captionTextStyle)
    // V7 B4: segmented and dropdown controls; the explicit edits keep the 1..6 and 1..100 ranges.
    EsvText(stringResource(R.string.settings_discovery_columns, settings.columns))
    DiscoveryColumnsSegmented(settings.columns, enabled) { onEdit(SettingsEdit.DiscoveryColumnsSet(it)) }
    EsvText(stringResource(R.string.settings_discovery_pagesize, settings.pageSize))
    DiscoveryPageSizeDropdown(settings.pageSize, DISCOVERY_PAGE_SIZE_CHOICES.toList(), enabled) { onEdit(SettingsEdit.DiscoveryPageSizeSet(it)) }
    EsvText(stringResource(R.string.settings_discovery_repeat), style = v.sectionTextStyle)
    DiscoveryRepeatDropdown(settings.repeatPolicy, enabled) { onEdit(SettingsEdit.DiscoveryRepeat(it)) }
    EsvText(stringResource(R.string.settings_discovery_intensity), style = v.sectionTextStyle)
    DiscoveryIntensitySegmented(settings.mode, enabled) { onEdit(SettingsEdit.DiscoveryIntensity(it)) }
    EsvText(stringResource(R.string.settings_discovery_intensity_scope), style = v.captionTextStyle)
    Mode2CrawlSettingsSection(settings, enabled, onEdit)
    extraSection()
    EsvButton(stringResource(R.string.settings_discovery_defaults), { onEdit(SettingsEdit.DiscoveryDefaults) },
        enabled = enabled && settings != DiscoverySettings())
    EsvText(stringResource(R.string.settings_discovery_defaults_scope), style = v.captionTextStyle)
}
