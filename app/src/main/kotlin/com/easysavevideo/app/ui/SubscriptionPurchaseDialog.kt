package com.easysavevideo.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import com.easysavevideo.app.BuildConfig
import com.easysavevideo.app.R
import com.easysavevideo.app.entitlements.SubscriptionTrialManager
import com.easysavevideo.app.theme.EsvCompactPrimaryButton
import com.easysavevideo.app.theme.EsvSecondaryButton
import com.easysavevideo.app.theme.EsvText
import com.easysavevideo.app.theme.LocalEsvVisuals
import com.easysavevideo.app.theme.esvCardBorderColor
import com.easysavevideo.app.theme.esvChipStyle
import com.easysavevideo.app.theme.esvCompactBodyStyle

@Composable
internal fun SubscriptionPurchaseDialog(
    requestIdentity: Any,
    isRequestCurrent: () -> Boolean,
    onDismiss: () -> Unit,
    onOpenSubscriptionSettings: (() -> Unit)? = null,
) {
    val v = LocalEsvVisuals.current
    val context = LocalContext.current
    val admission = LocalPrivateInputAdmission.current
    val sheetShape = RoundedCornerShape(v.sheetCorner)
    val cardShape = RoundedCornerShape(v.cardCorner)

    EsvAppDialog(
        requestIdentity = requestIdentity,
        isRequestCurrent = isRequestCurrent,
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Column(
            modifier = Modifier
                .widthIn(max = 460.dp)
                .fillMaxWidth()
                .padding(horizontal = v.spacingMedium, vertical = v.spacingSmall)
                .background(v.colors.elevated, sheetShape)
                .border(v.borderWidth, esvCardBorderColor(), sheetShape)
                .padding(v.spacingLarge)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(v.spacingMedium),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(v.spacingSmall),
            ) {
                Box(
                    modifier = Modifier
                        .size(40.dp)
                        .background(v.colors.accent.copy(alpha = 0.14f), CircleShape),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = EsvGlyphs.crown,
                        contentDescription = null,
                        modifier = Modifier.size(22.dp),
                        tint = v.colors.accent,
                    )
                }
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    EsvText(
                        text = stringResource(R.string.sub_dialog_title),
                        style = v.titleTextStyle,
                    )
                    EsvText(
                        text = stringResource(R.string.sub_dialog_trial_banner),
                        style = esvChipStyle().copy(fontWeight = FontWeight.SemiBold),
                        color = v.colors.accent,
                    )
                }
            }

            EsvText(
                text = stringResource(R.string.sub_dialog_subtitle),
                style = esvCompactBodyStyle(),
                color = v.colors.text,
            )

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(v.colors.surface, cardShape)
                    .border(v.borderWidth, esvCardBorderColor(), cardShape)
                    .padding(v.spacingCompact),
                verticalArrangement = Arrangement.spacedBy(v.spacingSmall),
            ) {
                EsvText(stringResource(R.string.sub_dialog_mode_1), style = esvCompactBodyStyle())
                HorizontalDivider(color = v.colors.border.copy(alpha = 0.16f))
                EsvText(stringResource(R.string.sub_dialog_mode_2), style = esvCompactBodyStyle())
                HorizontalDivider(color = v.colors.border.copy(alpha = 0.16f))
                EsvText(stringResource(R.string.sub_dialog_mode_3), style = esvCompactBodyStyle())
            }

            EsvText(
                text = stringResource(R.string.sub_dialog_trial_note),
                style = v.captionTextStyle,
                color = v.colors.muted,
            )

            if (BuildConfig.DEBUG) {
                EsvCompactPrimaryButton(
                    text = stringResource(R.string.sub_dialog_dev_enable_now),
                    onClick = {
                        if (admission() && isRequestCurrent()) {
                            SubscriptionTrialManager.setDevSubscription(context, true)
                            onDismiss()
                        }
                    },
                    icon = EsvGlyphs.crown,
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            if (onOpenSubscriptionSettings != null) {
                EsvCompactPrimaryButton(
                    text = stringResource(R.string.sub_dialog_open_settings),
                    onClick = {
                        if (admission() && isRequestCurrent()) {
                            onDismiss()
                            onOpenSubscriptionSettings()
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            EsvSecondaryButton(
                text = stringResource(R.string.sub_dialog_close),
                onClick = { if (admission() && isRequestCurrent()) onDismiss() },
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}
