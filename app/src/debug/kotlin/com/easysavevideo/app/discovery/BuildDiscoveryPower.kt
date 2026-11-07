package com.easysavevideo.app.discovery

import com.easysavevideo.discovery.*

/** Synthetic inputs are opt-in, process-local, and absent from the Release source set. */
object BuildDiscoveryPower {
    // Labels are shown from resources (powerScenarioLabelResource); the label field only carries the id.
    val scenarios = listOf(
        DiscoveryPowerScenario("disconnected", "disconnected"),
        DiscoveryPowerScenario("normal", "normal"),
        DiscoveryPowerScenario("conserving", "conserving"),
        DiscoveryPowerScenario("unknown", "unknown"),
        DiscoveryPowerScenario("paused", "paused"),
    )
    fun selection(id: String): DiscoveryPowerSelection? = when (id) {
        "disconnected" -> DiscoveryPowerSelection(null, DiscoveryPowerSignals())
        "normal" -> DiscoveryPowerSelection(id, DiscoveryPowerSignals(true, BatterySignal.NORMAL, ThermalSignal.NORMAL, NetworkSignal.UNMETERED))
        "conserving" -> DiscoveryPowerSelection(id, DiscoveryPowerSignals(true, BatterySignal.LOW, ThermalSignal.WARM, NetworkSignal.METERED))
        "unknown" -> DiscoveryPowerSelection(id, DiscoveryPowerSignals(enabled = true))
        "paused" -> DiscoveryPowerSelection(id, DiscoveryPowerSignals(true, BatterySignal.CRITICAL, ThermalSignal.SEVERE, NetworkSignal.OFFLINE))
        else -> null
    }
}
