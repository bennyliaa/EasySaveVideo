package com.easysavevideo.app.discovery

import com.easysavevideo.app.R

sealed class DeclarativeProviderLine {
    data class Resource(val resId: Int) : DeclarativeProviderLine()
    data class TargetCounts(val resId: Int, val configured: Int, val active: Int) : DeclarativeProviderLine()
}

data class DeclarativeProviderPresentation(
    val titleRes: Int,
    val lines: List<DeclarativeProviderLine>,
    val noteRes: Int,
)

/** Pure finite mapping from host gate/root/target status to localized resource IDs. */
object DeclarativeProviderPresentationPolicy {
    fun present(status: DeclarativeProviderHostStatus): DeclarativeProviderPresentation {
        val gateLine = DeclarativeProviderLine.Resource(
            if (status.interpreterEnabled) R.string.declarative_provider_gate_open
            else R.string.declarative_provider_gate_closed,
        )
        val targetsLine = if (status.configuredTargetCount == 0 && status.activeTargetCount == 0) {
            DeclarativeProviderLine.Resource(R.string.declarative_provider_targets_none)
        } else {
            DeclarativeProviderLine.TargetCounts(
                resId = R.string.declarative_provider_targets_count,
                configured = status.configuredTargetCount,
                active = status.activeTargetCount,
            )
        }
        val rootsLine = DeclarativeProviderLine.Resource(
            when {
                status.packageRootsConfigured && status.policyRootsConfigured ->
                    R.string.declarative_provider_roots_configured
                status.packageRootsConfigured || status.policyRootsConfigured ->
                    R.string.declarative_provider_roots_partial
                else -> R.string.declarative_provider_roots_missing
            },
        )
        val endpointLine = DeclarativeProviderLine.Resource(
            if (status.updateEndpointConfigured) R.string.declarative_provider_endpoint_configured
            else R.string.declarative_provider_endpoint_missing,
        )
        return DeclarativeProviderPresentation(
            titleRes = R.string.declarative_provider_title,
            lines = listOf(gateLine, targetsLine, rootsLine, endpointLine),
            noteRes = R.string.declarative_provider_note,
        )
    }
}
