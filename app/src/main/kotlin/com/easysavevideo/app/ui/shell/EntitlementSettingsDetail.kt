package com.easysavevideo.app.ui.shell

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.easysavevideo.app.R
import com.easysavevideo.app.entitlements.*
import com.easysavevideo.app.theme.*
import com.easysavevideo.app.ui.EsvGlyphs
import com.easysavevideo.core.model.*
import kotlinx.coroutines.delay

internal fun plannedModuleTitle(module: PlannedEntitlementModule): Int = when (module) {
    PlannedEntitlementModule.PROVIDER_PLUS -> R.string.entitlements_provider_plus
    PlannedEntitlementModule.SAVE_PRO -> R.string.entitlements_save_pro
    PlannedEntitlementModule.VIDEO_TOOLS_PRO -> R.string.entitlements_video_tools_pro
}
internal fun explainedFeatureTitle(feature: Feature): Int = when (feature) {
    Feature.PROVIDER_PLUS -> R.string.entitlements_feature_sources
    Feature.STREAM_SAVE -> R.string.entitlements_feature_stream
    Feature.RECORD_SAVE -> R.string.entitlements_feature_record
    Feature.SEGMENT_RECORDING -> R.string.entitlements_feature_segments
    Feature.REGION_RECORDING -> R.string.entitlements_feature_region
    Feature.VIDEO_CROP -> R.string.entitlements_feature_crop
    Feature.VIDEO_MERGE -> R.string.entitlements_feature_merge
    Feature.VIDEO_COMPRESS -> R.string.entitlements_feature_compress
    else -> error("Not a paid feature explanation")
}
internal fun explainedEntitlementStatus(status: FeatureEntitlementExplanation): Int = when (status) {
    FeatureEntitlementExplanation.SATISFIED -> R.string.entitlements_status_satisfied
    FeatureEntitlementExplanation.NOT_SATISFIED -> R.string.entitlements_status_not_satisfied
    FeatureEntitlementExplanation.UNKNOWN -> R.string.entitlements_status_unknown
}

/**
 * V6 card status. A non-simulated (release) build can only ever say "status unknown" or
 * "unavailable": it never claims a feature is unlocked. Debug simulation results always carry
 * a "Debug simulation" prefix so a screenshot cannot be read as a real grant.
 */
internal fun entitlementCardStatus(status: FeatureEntitlementExplanation, simulated: Boolean,
    source: EntitlementSourceState?): Int = when {
    !simulated -> if (source == EntitlementSourceState.UNAVAILABLE) R.string.set6_status_unavailable else R.string.set6_status_unknown
    status == FeatureEntitlementExplanation.SATISFIED -> R.string.set6_status_sim_satisfied
    status == FeatureEntitlementExplanation.NOT_SATISFIED -> R.string.set6_status_sim_not
    else -> R.string.set6_status_sim_unknown
}

internal fun plannedModuleIcon(module: PlannedEntitlementModule): ImageVector = when (module) {
    PlannedEntitlementModule.PROVIDER_PLUS -> EsvGlyphs.link
    PlannedEntitlementModule.SAVE_PRO -> EsvGlyphs.download
    PlannedEntitlementModule.VIDEO_TOOLS_PRO -> EsvGlyphs.tools
}

/** No purchasing, restoration, grant changes, account details or externally fetched prices. */
@Composable internal fun EntitlementSettingsDetail(generation: Long, simulated: Boolean,
    canRead: () -> Boolean, readSnapshot: () -> EntitlementSnapshot) {
    val v = LocalEsvVisuals.current
    var refresh by remember(generation) { mutableIntStateOf(0) }
    var observed by remember(generation) { mutableStateOf<EntitlementExplanation?>(null) }
    val active = canRead()
    LaunchedEffect(generation, active, refresh) {
        while (canRead()) {
            val next = readEntitlementExplanation(readSnapshot, System.currentTimeMillis(), simulated)
            if (!canRead()) break
            observed = next
            val wait = entitlementExplanationDelay(next.nextTimeBoundaryMillis, System.currentTimeMillis()) ?: break
            delay(wait)
        }
    }
    EsvText(stringResource(R.string.set6_ent_sub), style = v.captionTextStyle, color = v.colors.muted)
    if (simulated) EsvText(stringResource(R.string.entitlements_debug_notice), style = v.captionTextStyle, color = v.colors.error)
    // PPT 24: free foundation first.
    EntitlementCard {
        EsvText(stringResource(R.string.entitlements_free_title), style = v.sectionTextStyle)
        EsvText(stringResource(R.string.entitlements_free_available), style = v.captionTextStyle, color = v.colors.muted)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(v.spacingSmall)) {
            for ((icon, title, sub) in listOf(
                Triple(EsvGlyphs.discover, R.string.set6_free_browser, R.string.set6_free_browser_sub),
                Triple(EsvGlyphs.download, R.string.set6_free_direct, R.string.set6_free_direct_sub),
                Triple(EsvGlyphs.library, R.string.set6_free_library, R.string.set6_free_library_sub),
                Triple(EsvGlyphs.lock, R.string.set6_free_vault, R.string.set6_free_vault_sub))) {
                Column(Modifier.weight(1f).background(v.colors.bg.copy(alpha = .55f), RoundedCornerShape(v.corner)).padding(v.spacingSmall),
                    horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(v.spacingExtraSmall)) {
                    Icon(icon, null, Modifier.size(v.iconSize), tint = v.colors.accent)
                    EsvText(stringResource(title), style = v.captionTextStyle, maxLines = 2)
                    EsvText(stringResource(sub), style = v.captionTextStyle, color = v.colors.muted, maxLines = 2)
                }
            }
        }
        EsvText(stringResource(R.string.entitlements_free_vault), style = v.captionTextStyle, color = v.colors.muted)
    }
    EsvText(stringResource(R.string.entitlements_planned_scope), style = v.captionTextStyle, color = v.colors.muted)
    val observation = observed.takeIf { active }
    if (observation == null) EsvText(stringResource(R.string.entitlements_reading), style = v.captionTextStyle)
    // Module contents follow the code's PlannedEntitlementModule / FeatureGate mapping, not the PPT wording.
    PlannedEntitlementModule.entries.forEach { module ->
        EntitlementCard {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(v.spacingSmall)) {
                Icon(plannedModuleIcon(module), null, Modifier.size(v.iconSize), tint = v.colors.accent)
                EsvText(stringResource(plannedModuleTitle(module)), style = v.sectionTextStyle, color = v.colors.accent)
            }
            module.features.forEach { feature ->
                val status = observation?.features?.firstOrNull { it.feature == feature }?.entitlement ?: FeatureEntitlementExplanation.UNKNOWN
                Row(Modifier.fillMaxWidth().heightIn(min = 40.dp), verticalAlignment = Alignment.CenterVertically) {
                    EsvText(stringResource(explainedFeatureTitle(feature)), style = v.bodyTextStyle, modifier = Modifier.weight(1f))
                    EsvText(stringResource(entitlementCardStatus(status, simulated, observation?.sourceState)),
                        style = v.captionTextStyle, color = if (simulated) v.colors.error else v.colors.muted)
                }
            }
            if (module == PlannedEntitlementModule.VIDEO_TOOLS_PRO)
                EsvText(stringResource(R.string.entitlements_recording_dependency), style = v.captionTextStyle, color = v.colors.muted)
        }
    }
    EsvText(stringResource(R.string.entitlements_store_unconfigured), style = v.captionTextStyle)
    EsvText(stringResource(R.string.set6_price_note), style = v.captionTextStyle, color = v.colors.muted)
    // Restoring needs a configured store; this build has none, so the control is shown disabled with its reason.
    Row(horizontalArrangement = Arrangement.spacedBy(v.spacingSmall), verticalAlignment = Alignment.CenterVertically) {
        EsvButton(stringResource(R.string.set6_restore), onClick = {}, enabled = false)
        EsvText(stringResource(R.string.set6_bundle), style = v.captionTextStyle, color = v.colors.muted)
    }
    EsvText(stringResource(R.string.set6_restore_unavailable), style = v.captionTextStyle, color = v.colors.muted)
    EsvText(stringResource(R.string.entitlements_operation_scope), style = v.captionTextStyle, color = v.colors.muted)
    EsvText(stringResource(R.string.entitlements_readonly_scope), style = v.captionTextStyle, color = v.colors.muted)
    EsvButton(stringResource(R.string.entitlements_read_again), onClick = {
        if (canRead()) refresh++
    }, enabled = active)
}

@Composable
private fun EntitlementCard(content: @Composable ColumnScope.() -> Unit) {
    val v = LocalEsvVisuals.current
    Column(Modifier.fillMaxWidth().background(v.colors.surface, RoundedCornerShape(v.cardCorner)).padding(v.spacingMedium),
        verticalArrangement = Arrangement.spacedBy(v.spacingSmall), content = content)
}
