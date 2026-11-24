package com.easysavevideo.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Checkbox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.easysavevideo.app.R
import com.easysavevideo.app.discovery.VerificationConfigurationClaim
import com.easysavevideo.app.discovery.VerificationConfigurationController
import com.easysavevideo.app.discovery.VerificationConfigurationPolicy
import com.easysavevideo.app.theme.EsvCompactPrimaryButton
import com.easysavevideo.app.theme.EsvDestructiveButton
import com.easysavevideo.app.theme.EsvSecondaryButton
import com.easysavevideo.app.theme.EsvText
import com.easysavevideo.app.theme.LocalEsvVisuals
import com.easysavevideo.app.theme.esvCardBorderColor
import com.easysavevideo.app.theme.esvCompactBodyStyle
import com.easysavevideo.app.theme.esvSubheadingStyle
import com.easysavevideo.app.ui.shell.EsvDialog

@Composable
fun VerificationServiceSettings(controller: VerificationConfigurationController, modifier: Modifier = Modifier) {
    val v = LocalEsvVisuals.current
    val state = controller.state
    var localIds by remember(state.generation) { mutableStateOf(state.localSources.ids) }
    var localAcknowledged by remember(state.generation) { mutableStateOf(false) }
    var edit by remember(controller) { mutableStateOf<VerificationConfigurationClaim?>(null) }
    LaunchedEffect(state.generation) { if (edit?.let(controller::isCurrent) == false) edit = null }
    val remoteEnabled = state.endpoint != null
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(v.spacingSmall)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(v.spacingSmall),
        ) {
            EsvText(
                stringResource(R.string.verification_candidate_title),
                style = esvSubheadingStyle(),
                modifier = Modifier.weight(1f),
            )
            DiscoveryOptionsBadge(
                text = stringResource(
                    if (remoteEnabled) R.string.discovery_options_status_enabled
                    else R.string.discovery_options_status_disabled
                ),
                highlighted = remoteEnabled,
            )
        }
        DiscoveryOptionsInfoBox {
            EsvText(
                if (!remoteEnabled) stringResource(R.string.verification_candidate_remote_disabled)
                else stringResource(R.string.verification_candidate_remote_enabled),
                style = v.captionTextStyle,
                color = if (remoteEnabled) v.colors.text else v.colors.muted,
            )
            EsvText(stringResource(R.string.verification_candidate_bounded_search), style = v.captionTextStyle, color = v.colors.muted)
            EsvText(stringResource(R.string.verification_candidate_evidence_limits), style = v.captionTextStyle, color = v.colors.error)
            EsvText(stringResource(R.string.verification_candidate_catalog_status, state.localSources.status.toString()), style = v.captionTextStyle, color = v.colors.muted)
            EsvText(stringResource(R.string.verification_candidate_separate_policies), style = v.captionTextStyle, color = v.colors.muted)
            EsvText(stringResource(R.string.verification_candidate_catalog_policy), style = v.captionTextStyle, color = v.colors.muted)
            if (controller.availableLocalSourceIds.isEmpty()) {
                EsvText(stringResource(R.string.verification_candidate_empty_catalog), style = v.captionTextStyle, color = v.colors.muted)
            }
        }
        controller.availableLocalSourceIds.sorted().forEach { id ->
            VerificationCheckbox(stringResource(R.string.ver7_approved_source, id), id in localIds, !controller.busy) { checked ->
                localIds = if (checked) localIds + id else localIds - id
                localAcknowledged = false
            }
        }
        if (controller.availableLocalSourceIds.isNotEmpty()) {
            VerificationCheckbox(stringResource(R.string.ver7_consent_sources), localAcknowledged, !controller.busy) {
                localAcknowledged = it
            }
            EsvCompactPrimaryButton(
                stringResource(R.string.ver7_apply_sources),
                enabled = !controller.busy && localIds != state.localSources.ids && (localIds.isEmpty() || localAcknowledged),
                onClick = {
                    controller.configureLocalSources(controller.claim(), localIds, localAcknowledged)
                },
                modifier = Modifier.fillMaxWidth(),
            )
        }
        EsvSecondaryButton(
            stringResource(R.string.ver7_configure),
            onClick = { edit = controller.claim() },
            modifier = Modifier.fillMaxWidth(),
        )
        if (remoteEnabled) {
            EsvDestructiveButton(
                stringResource(R.string.ver7_disable),
                onClick = { controller.disable(controller.claim()) },
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
    edit?.let { claim -> VerificationEditor(controller, claim) { edit = null } }
}

@Composable
private fun VerificationEditor(
    controller: VerificationConfigurationController,
    claim: VerificationConfigurationClaim,
    dismiss: () -> Unit,
) {
    val v = LocalEsvVisuals.current
    var url by remember(claim) { mutableStateOf("") }
    var dynamic by remember(claim) { mutableStateOf(false) }
    var acknowledged by remember(claim) { mutableStateOf(false) }
    val current = controller.isCurrent(claim)
    val valid = VerificationConfigurationPolicy.endpoint(url) != null
    EsvDialog(onDismissRequest = dismiss) {
        Column(
            Modifier.fillMaxWidth().heightIn(max = 680.dp)
                .background(v.colors.elevated, RoundedCornerShape(v.sheetCorner))
                .border(v.borderWidth, esvCardBorderColor(), RoundedCornerShape(v.sheetCorner))
                .padding(v.spacingLarge).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(v.spacingSmall),
        ) {
            EsvText(stringResource(R.string.ver7_dialog_title), style = v.titleTextStyle)
            EsvText(stringResource(R.string.ver7_dialog_scope), style = v.captionTextStyle, color = v.colors.muted)
            val endpointLabel = stringResource(R.string.ver7_endpoint_label)
            BasicTextField(
                value = url,
                onValueChange = {
                    if (it.length <= 2048 && it.toByteArray(Charsets.UTF_8).size <= 2048) {
                        url = it
                        acknowledged = false
                    }
                },
                singleLine = true,
                enabled = current,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false),
                textStyle = esvCompactBodyStyle().copy(color = v.colors.text),
                cursorBrush = SolidColor(v.colors.accent),
                modifier = Modifier.fillMaxWidth()
                    .background(v.colors.surface, RoundedCornerShape(v.corner))
                    .border(v.borderWidth, esvCardBorderColor(), RoundedCornerShape(v.corner))
                    .padding(v.spacingMedium)
                    .semantics { contentDescription = endpointLabel },
            )
            EsvText(stringResource(R.string.ver7_dialog_disclosure), style = v.captionTextStyle, color = v.colors.muted)
            VerificationCheckbox(stringResource(R.string.ver7_allow_javascript), dynamic, current) {
                dynamic = it
                acknowledged = false
            }
            EsvText(stringResource(R.string.ver7_dynamic_note), style = v.captionTextStyle, color = v.colors.muted)
            VerificationCheckbox(stringResource(R.string.ver7_consent_send), acknowledged, current && valid) {
                acknowledged = it
            }
            if (url.isNotEmpty() && !valid) {
                EsvText(stringResource(R.string.ver7_invalid_endpoint), color = v.colors.error, style = v.captionTextStyle)
            }
            EsvCompactPrimaryButton(
                stringResource(R.string.ver7_enable),
                enabled = current && valid && acknowledged,
                onClick = { if (controller.enable(claim, url, dynamic, acknowledged)) dismiss() },
                modifier = Modifier.fillMaxWidth(),
            )
            EsvSecondaryButton(
                stringResource(R.string.ver7_cancel),
                onClick = dismiss,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

@Composable
private fun VerificationCheckbox(text: String, checked: Boolean, enabled: Boolean, change: (Boolean) -> Unit) {
    val v = LocalEsvVisuals.current
    Row(
        Modifier.fillMaxWidth().sizeIn(minHeight = 48.dp)
            .toggleable(checked, enabled = enabled, role = Role.Checkbox, onValueChange = change)
            .padding(horizontal = v.spacingExtraSmall, vertical = v.spacingSmall),
        horizontalArrangement = Arrangement.spacedBy(v.spacingSmall),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Checkbox(checked = checked, onCheckedChange = null, enabled = enabled)
        EsvText(text, style = esvCompactBodyStyle(), color = if (enabled) v.colors.text else v.colors.muted, modifier = Modifier.weight(1f))
    }
}
