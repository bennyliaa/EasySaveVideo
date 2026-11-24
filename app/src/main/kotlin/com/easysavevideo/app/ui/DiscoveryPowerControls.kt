package com.easysavevideo.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import com.easysavevideo.app.R
import com.easysavevideo.app.discovery.AndroidDiscoveryController
import com.easysavevideo.app.discovery.BuildDiscoveryPower
import com.easysavevideo.app.discovery.DiscoveryPowerPresentationPolicy
import com.easysavevideo.app.discovery.DiscoveryPowerText
import com.easysavevideo.app.discovery.DiscoveryUiState
import com.easysavevideo.app.discovery.OsObservationState
import com.easysavevideo.app.theme.EsvSecondaryButton
import com.easysavevideo.app.theme.EsvText
import com.easysavevideo.app.theme.LocalEsvVisuals
import com.easysavevideo.app.theme.esvSubheadingStyle

/** Shares SkinKit visuals. A Release build has no simulated inputs or controls. */
@Composable
fun DiscoveryPowerControls(state: DiscoveryUiState, controller: AndroidDiscoveryController) {
    val v = LocalEsvVisuals.current
    val configuration = LocalConfiguration.current
    val resources = LocalContext.current.createConfigurationContext(configuration).resources
    val text = DiscoveryPowerText { key, args -> resources.getString(key.resource, *args) }
    val lines = DiscoveryPowerPresentationPolicy.lines(
        state.status?.powerPolicy,
        state.status?.powerPolicyUpdatePending == true,
        state.powerScenarioId != null,
        state.osPower,
        text,
    )
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(v.spacingSmall)) {
        EsvText(stringResource(R.string.finite_power_heading), style = esvSubheadingStyle())
        if (lines.isNotEmpty()) {
            DiscoveryOptionsInfoBox {
                lines.forEach { EsvText(it, style = v.captionTextStyle, color = v.colors.muted) }
            }
        }
        EsvSecondaryButton(
            stringResource(R.string.finite_power_refresh),
            onClick = controller::refreshSystemSignals,
            enabled = state.ready && !state.storageUnavailable && state.osPower.state == OsObservationState.OBSERVING,
            modifier = Modifier.fillMaxWidth(),
        )
        if (BuildDiscoveryPower.scenarios.isNotEmpty()) {
            DiscoveryOptionsNoticeBanner(error = true) {
                EsvText(stringResource(R.string.finite_power_debug), style = v.captionTextStyle, color = v.colors.error)
            }
            Column(
                Modifier.fillMaxWidth().selectableGroup(),
                verticalArrangement = Arrangement.spacedBy(v.spacingExtraSmall),
            ) {
                BuildDiscoveryPower.scenarios.forEach { scenario ->
                    DiscoveryOptionsChoiceChip(
                        label = stringResource(powerScenarioLabelResource(scenario.id)),
                        selected = (state.powerScenarioId ?: "disconnected") == scenario.id,
                        enabled = state.ready && !state.storageUnavailable,
                        modifier = Modifier.fillMaxWidth(),
                        onClick = { controller.selectPowerScenario(scenario.id) },
                    )
                }
            }
        }
    }
}

internal fun powerScenarioLabelResource(id: String): Int = when (id) {
    "disconnected" -> R.string.finite_power_disconnected
    "normal" -> R.string.finite_power_normal
    "conserving" -> R.string.finite_power_conserving
    "unknown" -> R.string.finite_power_unknown
    "paused" -> R.string.finite_power_paused
    else -> R.string.finite_power_unavailable
}
