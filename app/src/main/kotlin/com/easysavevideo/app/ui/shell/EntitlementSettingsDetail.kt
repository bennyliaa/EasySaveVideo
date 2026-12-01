package com.easysavevideo.app.ui.shell

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Switch
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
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
    Feature.DIRECT_SAVE -> R.string.entitlements_feature_direct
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
@OptIn(ExperimentalLayoutApi::class)
@Composable internal fun EntitlementSettingsDetail(generation: Long, simulated: Boolean,
    canRead: () -> Boolean, readSnapshot: () -> EntitlementSnapshot) {
    val v = LocalEsvVisuals.current
    var refresh by remember(generation) { mutableIntStateOf(0) }
    var observed by remember(generation) { mutableStateOf<EntitlementExplanation?>(null) }
    val active = canRead()
    val context = LocalContext.current
    val devRev = SubscriptionTrialManager.stateRevision
    val devEnabled = SubscriptionTrialManager.devSubscriptionEnabled
    val remainingDays = remember(devRev) { SubscriptionTrialManager.remainingTrialDays() }
    LaunchedEffect(devRev) {
        if (active && canRead()) refresh++
    }
    LaunchedEffect(generation, active, refresh) {
        while (canRead()) {
            val next = readEntitlementExplanation(readSnapshot, System.currentTimeMillis(), simulated)
            if (!canRead()) break
            observed = next
            val wait = entitlementExplanationDelay(next.nextTimeBoundaryMillis, System.currentTimeMillis()) ?: break
            delay(wait)
        }
    }
    EntitlementCard {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(v.spacingSmall)) {
            Box(
                Modifier.size(34.dp).background(v.colors.accent.copy(alpha = 0.14f), CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                Icon(EsvGlyphs.crown, null, Modifier.size(18.dp), tint = v.colors.accent)
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                EsvText(stringResource(R.string.sub_unified_card_title), style = v.sectionTextStyle)
                val badgeText = if (devEnabled && simulated) {
                    stringResource(R.string.sub_trial_badge_active, remainingDays.coerceAtLeast(1))
                } else {
                    stringResource(R.string.sub_trial_badge_inactive)
                }
                EsvText(
                    badgeText,
                    style = esvChipStyle().copy(fontWeight = FontWeight.SemiBold),
                    color = if (devEnabled && simulated) v.colors.accent else v.colors.error,
                )
            }
        }
        EsvText(stringResource(R.string.sub_unified_card_modes), style = esvCompactBodyStyle())
        EsvText(stringResource(R.string.sub_trial_desc), style = v.captionTextStyle, color = v.colors.muted)
        if (simulated) {
            HorizontalDivider(color = v.colors.border.copy(alpha = 0.16f))
            Row(
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .toggleable(
                        value = devEnabled,
                        enabled = active,
                        role = Role.Switch,
                        onValueChange = { next ->
                            if (canRead()) {
                                SubscriptionTrialManager.setDevSubscription(context, next)
                                refresh++
                            }
                        },
                    ),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(v.spacingSmall),
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    EsvText(
                        stringResource(R.string.sub_dev_toggle_title),
                        style = esvCompactBodyStyle().copy(fontWeight = FontWeight.SemiBold),
                    )
                    EsvText(
                        stringResource(if (devEnabled) R.string.sub_dev_toggle_on_desc else R.string.sub_dev_toggle_off_desc),
                        style = v.captionTextStyle,
                        color = v.colors.muted,
                    )
                }
                Switch(checked = devEnabled, onCheckedChange = null, enabled = active)
            }
            EsvCompactPrimaryButton(
                text = stringResource(if (devEnabled) R.string.sub_dev_btn_turn_off else R.string.sub_dev_btn_turn_on),
                onClick = {
                    if (canRead()) {
                        SubscriptionTrialManager.setDevSubscription(context, !devEnabled)
                        refresh++
                    }
                },
                enabled = active,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
    EsvText(stringResource(R.string.set6_ent_sub), style = v.captionTextStyle, color = v.colors.muted)
    if (simulated) Unit
    // PPT 24: free foundation first.
    val freeItems = listOf(
        Triple(EsvGlyphs.discover, R.string.set6_free_browser, R.string.set6_free_browser_sub),
        Triple(EsvGlyphs.library, R.string.set6_free_library, R.string.set6_free_library_sub),
        Triple(EsvGlyphs.lock, R.string.set6_free_vault, R.string.set6_free_vault_sub),
    )
    EntitlementCard {
        EsvText(stringResource(R.string.entitlements_free_title), style = v.sectionTextStyle)
        EsvText(stringResource(R.string.entitlements_free_available), style = v.captionTextStyle, color = v.colors.muted)
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val stackGrid = maxWidth < 260.dp || LocalDensity.current.fontScale > 1.3f
            val compactTile = maxWidth < 520.dp
            if (stackGrid) {
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(v.spacingSmall)) {
                    freeItems.chunked(2).forEach { pair ->
                        Row(
                            Modifier.fillMaxWidth().height(IntrinsicSize.Max),
                            horizontalArrangement = Arrangement.spacedBy(v.spacingSmall)
                        ) {
                            pair.forEach { (icon, title, sub) ->
                                FreeFeatureTile(icon, title, sub, Modifier.weight(1f).fillMaxHeight(), compact = compactTile)
                            }
                        }
                    }
                }
            } else {
                Row(
                    Modifier.fillMaxWidth().height(IntrinsicSize.Max),
                    horizontalArrangement = Arrangement.spacedBy(if (compactTile) 4.dp else v.spacingSmall)
                ) {
                    freeItems.forEach { (icon, title, sub) ->
                        FreeFeatureTile(icon, title, sub, Modifier.weight(1f).fillMaxHeight(), compact = compactTile)
                    }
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
                Box(
                    Modifier.size(32.dp).background(v.colors.accent.copy(alpha = 0.12f), RoundedCornerShape(v.corner)),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(plannedModuleIcon(module), null, Modifier.size(18.dp), tint = v.colors.accent)
                }
                EsvText(
                    stringResource(plannedModuleTitle(module)),
                    style = esvSubheadingStyle(),
                    color = v.colors.accent,
                    maxLines = 2,
                    modifier = Modifier.weight(1f)
                )
            }
            module.features.forEachIndexed { index, feature ->
                if (index > 0) HorizontalDivider(color = v.colors.border.copy(alpha = 0.15f))
                val status = observation?.features?.firstOrNull { it.feature == feature }?.entitlement ?: FeatureEntitlementExplanation.UNKNOWN
                val statusText = stringResource(if (simulated) explainedEntitlementStatus(status) else entitlementCardStatus(status, false, observation?.sourceState))
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 40.dp).padding(vertical = v.spacingExtraSmall),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(v.spacingSmall)
                ) {
                    EsvText(stringResource(explainedFeatureTitle(feature)), style = esvCompactBodyStyle(), modifier = Modifier.weight(1f))
                    Box(
                        Modifier.widthIn(max = 168.dp)
                            .background(v.colors.elevated, RoundedCornerShape(v.sheetCorner))
                            .border(
                                v.borderWidth,
                                esvCardBorderColor(),
                                RoundedCornerShape(v.sheetCorner)
                            )
                            .padding(horizontal = v.spacingSmall, vertical = v.spacingExtraSmall)
                    ) {
                        EsvText(
                            statusText,
                            style = esvChipStyle(),
                            color = v.colors.muted,
                            maxLines = 2
                        )
                    }
                }
            }
            if (module == PlannedEntitlementModule.VIDEO_TOOLS_PRO)
                EsvText(stringResource(R.string.entitlements_recording_dependency), style = v.captionTextStyle, color = v.colors.muted)
        }
    }
    Column(
        Modifier.fillMaxWidth()
            .background(v.colors.elevated, RoundedCornerShape(v.cardCorner))
            .border(v.borderWidth, esvCardBorderColor(), RoundedCornerShape(v.cardCorner))
            .padding(v.spacingCompact),
        verticalArrangement = Arrangement.spacedBy(v.spacingSmall)
    ) {
        EsvText(stringResource(R.string.entitlements_store_unconfigured), style = v.captionTextStyle)
        EsvText(stringResource(R.string.set6_price_note), style = v.captionTextStyle, color = v.colors.muted)
    }
    // Restoring needs a configured store; this build has none, so the control is shown disabled with its reason.
    FlowRow(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(v.spacingSmall),
        verticalArrangement = Arrangement.spacedBy(v.spacingSmall),
        itemVerticalAlignment = Alignment.CenterVertically
    ) {
        EsvButton(stringResource(R.string.set6_restore), onClick = {}, enabled = false)
        Box(
            Modifier.background(v.colors.elevated, RoundedCornerShape(v.sheetCorner))
                .border(v.borderWidth, esvCardBorderColor(), RoundedCornerShape(v.sheetCorner))
                .padding(horizontal = v.spacingCompact, vertical = v.spacingSmall)
        ) {
            EsvText(stringResource(R.string.set6_bundle), style = esvChipStyle(), color = v.colors.muted)
        }
    }
    EsvText(stringResource(R.string.set6_restore_unavailable), style = v.captionTextStyle, color = v.colors.muted)
    EsvText(stringResource(R.string.entitlements_operation_scope), style = v.captionTextStyle, color = v.colors.muted)
    EsvText(stringResource(R.string.entitlements_readonly_scope), style = v.captionTextStyle, color = v.colors.muted)
    EsvSecondaryButton(stringResource(R.string.entitlements_read_again), onClick = {
        if (canRead()) refresh++
    }, enabled = active, modifier = Modifier.fillMaxWidth())
}

@Composable
private fun FreeFeatureTile(icon: ImageVector, titleRes: Int, subRes: Int, modifier: Modifier = Modifier, compact: Boolean = false) {
    val v = LocalEsvVisuals.current
    Column(
        modifier
            .background(v.colors.elevated, RoundedCornerShape(v.corner))
            .border(v.borderWidth, esvCardBorderColor(), RoundedCornerShape(v.corner))
            .padding(
                horizontal = if (compact) 2.dp else v.spacingSmall,
                vertical = if (compact) 8.dp else v.spacingCompact,
            ),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(v.spacingExtraSmall)
    ) {
        Box(
            Modifier.size(if (compact) 28.dp else 32.dp).background(v.colors.accent.copy(alpha = 0.12f), CircleShape),
            contentAlignment = Alignment.Center
        ) {
            Icon(icon, null, Modifier.size(if (compact) 16.dp else 18.dp), tint = v.colors.accent)
        }
        EsvText(
            stringResource(titleRes),
            style = if (compact) esvChipStyle().copy(
                fontSize = v.captionTextStyle.fontSize * 0.92f,
                fontWeight = FontWeight.SemiBold,
                textAlign = TextAlign.Center,
            ) else esvCompactBodyStyle().copy(fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center),
            maxLines = if (compact) 2 else 3
        )
        EsvText(
            stringResource(subRes),
            style = if (compact) v.captionTextStyle.copy(
                fontSize = v.captionTextStyle.fontSize * 0.85f,
                lineHeight = v.captionTextStyle.lineHeight * 0.85f,
                textAlign = TextAlign.Center,
            ) else v.captionTextStyle.copy(textAlign = TextAlign.Center),
            color = v.colors.muted,
            maxLines = if (compact) 2 else 3
        )
    }
}

@Composable
private fun EntitlementCard(content: @Composable ColumnScope.() -> Unit) {
    val v = LocalEsvVisuals.current
    Column(
        Modifier.fillMaxWidth()
            .background(v.colors.surface, RoundedCornerShape(v.cardCorner))
            .border(v.borderWidth, esvCardBorderColor(), RoundedCornerShape(v.cardCorner))
            .padding(v.spacingCompact),
        verticalArrangement = Arrangement.spacedBy(v.spacingSmall),
        content = content
    )
}
