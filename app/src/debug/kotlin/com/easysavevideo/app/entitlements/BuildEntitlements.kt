package com.easysavevideo.app.entitlements

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.*
import androidx.compose.ui.res.stringResource
import com.easysavevideo.app.R
import com.easysavevideo.app.theme.*
import com.easysavevideo.core.domain.FeatureGate
import com.easysavevideo.core.model.*
import com.easysavevideo.app.distribution.BuildDistribution

/** Entire implementation and controls are compiled only into the debug source set. */
class FakeEntitlementSource : EntitlementSource, StoreAdapter {
    private val mapping = ProductMapping(mapOf(
        "development.save" to setOf(EntitlementId.STREAM_SAVE, EntitlementId.RECORD_SAVE),
        "development.all" to EntitlementId.entries.toSet(),
    ))
    @Volatile private var current = EntitlementSnapshot(sourceState = EntitlementSourceState.UNKNOWN)
    fun select(preset: String) {
        val now = System.currentTimeMillis()
        val grants = when (preset) {
            "partial" -> mapping.entitlementsFor("development.save")
            "all", "revoked", "expired" -> mapping.entitlementsFor("development.all")
            else -> emptySet()
        }
        val state = when (preset) { "revoked" -> GrantState.REVOKED; "expired" -> GrantState.EXPIRED; else -> GrantState.ACTIVE }
        current = EntitlementSnapshot(current.revision + 1, grants.map { EntitlementGrant(it, state) }, now,
            sourceState = if (preset == "unknown") EntitlementSourceState.UNKNOWN else EntitlementSourceState.VALIDATED)
    }
    override fun snapshot() = current
    override fun refresh(operation: OperationContext): EntitlementSnapshot = if (operation.stopReason(System.currentTimeMillis()) == null) current else EntitlementSnapshot(sourceState = EntitlementSourceState.UNAVAILABLE)
    override fun restore(operation: OperationContext) = refresh(operation)
}
object BuildEntitlements {
    val distribution = BuildDistribution.configuration
    val store: StorePurchaseBoundary = distribution.store
    val source = FakeEntitlementSource().apply { select("all") }
    var stateRevision by mutableIntStateOf(0)
        private set

    fun applyDevSubscription(enabled: Boolean) {
        source.select(if (enabled) "all" else "free")
        stateRevision++
    }
}
@Composable fun DevelopmentEntitlementPanel(canAct: () -> Boolean = { true }) {
    val visuals = LocalEsvVisuals.current
    var selected by remember { mutableStateOf("all") }
    val snapshot = remember(selected) { BuildEntitlements.source.snapshot() }
    Column(verticalArrangement = Arrangement.spacedBy(visuals.spacingSmall)) {
        EsvText(stringResource(R.string.developer_tools_ent_title), style = visuals.titleTextStyle)
        EsvText(stringResource(R.string.developer_tools_ent_note), style = visuals.captionTextStyle)
        DEVELOPMENT_PRESETS.forEach { (preset, label) ->
            EsvButton(if (selected == preset) "✓ " + stringResource(label) else stringResource(label), onClick = { if (canAct()) { BuildEntitlements.source.select(preset); selected = preset } })
        }
        val gate = FeatureGate()
        val actual = PlatformCapabilities(setOf(Feature.BROWSER, Feature.DIRECT_SAVE, Feature.STREAM_SAVE, Feature.RECORD_SAVE, Feature.SEGMENT_RECORDING))
        EsvText(stringResource(R.string.developer_tools_ent_actual) + Feature.entries.joinToString("; ") { feature ->
            "$feature=${gate.evaluate(FeatureRequest(feature), snapshot, actual, BuildFeaturePolicy(), System.currentTimeMillis()).status}"
        }, style = visuals.captionTextStyle)
        EsvText(stringResource(R.string.developer_tools_ent_contract) + listOf(Feature.STREAM_SAVE, Feature.RECORD_SAVE, Feature.REGION_RECORDING, Feature.VIDEO_CROP).joinToString("; ") { feature ->
            "$feature=${gate.evaluate(FeatureRequest(feature), snapshot, PlatformCapabilities(Feature.entries.toSet()), BuildFeaturePolicy(), System.currentTimeMillis()).status}"
        }, style = visuals.captionTextStyle)
    }
}

/** Debug-only simulation presets: a stable id and its paired debug label resource. */
private val DEVELOPMENT_PRESETS = listOf(
    "free" to R.string.developer_tools_ent_free, "partial" to R.string.developer_tools_ent_partial,
    "all" to R.string.developer_tools_ent_all, "revoked" to R.string.developer_tools_ent_revoked,
    "expired" to R.string.developer_tools_ent_expired, "unknown" to R.string.developer_tools_ent_unknown)
