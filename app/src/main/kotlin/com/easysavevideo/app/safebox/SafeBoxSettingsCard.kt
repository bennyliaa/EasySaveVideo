package com.easysavevideo.app.safebox

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Switch
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.easysavevideo.app.R
import com.easysavevideo.app.theme.EsvText
import com.easysavevideo.app.theme.LocalEsvVisuals
import com.easysavevideo.app.theme.esvCardBorderColor
import com.easysavevideo.app.theme.esvCompactBodyStyle
import com.easysavevideo.app.ui.shell.SettingsEdit
import com.easysavevideo.core.model.SafeBoxSettings

private val PRESET_HOURS = listOf(1, 2, 4, 8, 12, 24)

@Composable
fun SafeBoxSettingsCard(
    settings: SafeBoxSettings,
    enabled: Boolean,
    onChange: (SettingsEdit) -> Unit,
) {
    val v = LocalEsvVisuals.current
    var draftHours by remember(settings.autoLockHours) { mutableStateOf(settings.autoLockHours.toString()) }
    LaunchedEffect(settings.autoLockHours) {
        draftHours = settings.autoLockHours.toString()
    }

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(v.spacingSmall),
    ) {
        EsvText(
            text = stringResource(R.string.sbox_settings_heading),
            style = v.sectionTextStyle,
        )

        EsvText(
            text = stringResource(R.string.sbox_settings_autolock_title),
            style = esvCompactBodyStyle().copy(fontWeight = FontWeight.SemiBold),
        )
        EsvText(
            text = stringResource(R.string.sbox_settings_autolock_desc),
            style = v.captionTextStyle,
            color = v.colors.muted,
        )

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            PRESET_HOURS.forEach { preset ->
                val selected = settings.autoLockHours == preset
                val shape = RoundedCornerShape(v.corner)
                val label = if (preset == 1) {
                    stringResource(R.string.sbox_settings_hours_default)
                } else {
                    stringResource(R.string.sbox_settings_hours_option, preset)
                }
                Box(
                    modifier = Modifier
                        .heightIn(min = 38.dp)
                        .clip(shape)
                        .background(
                            if (selected) v.colors.accent else v.colors.surface,
                            shape,
                        )
                        .border(v.borderWidth, esvCardBorderColor(selected), shape)
                        .clickable(enabled = enabled, role = Role.RadioButton) {
                            onChange(SettingsEdit.SafeBoxAutoLockHours(preset))
                        }
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    EsvText(
                        text = label,
                        style = v.captionTextStyle.copy(fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium),
                        color = if (selected) v.colors.onAccent else v.colors.text,
                    )
                }
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val stepShape = RoundedCornerShape(v.corner)
            Box(
                modifier = Modifier
                    .heightIn(min = 42.dp)
                    .clip(stepShape)
                    .background(v.colors.surface, stepShape)
                    .border(v.borderWidth, esvCardBorderColor(), stepShape)
                    .clickable(enabled = enabled && settings.autoLockHours > SafeBoxPolicy.MIN_AUTO_LOCK_HOURS) {
                        val next = (settings.autoLockHours - 1).coerceAtLeast(SafeBoxPolicy.MIN_AUTO_LOCK_HOURS)
                        onChange(SettingsEdit.SafeBoxAutoLockHours(next))
                    }
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                contentAlignment = Alignment.Center,
            ) {
                EsvText(
                    text = stringResource(R.string.sbox_settings_hours_minus),
                    style = v.captionTextStyle.copy(fontWeight = FontWeight.SemiBold),
                    color = if (enabled && settings.autoLockHours > SafeBoxPolicy.MIN_AUTO_LOCK_HOURS) v.colors.text else v.colors.muted,
                )
            }

            Box(
                modifier = Modifier
                    .width(84.dp)
                    .heightIn(min = 42.dp)
                    .background(v.colors.bg, stepShape)
                    .border(v.borderWidth, esvCardBorderColor(true), stepShape)
                    .padding(horizontal = 10.dp, vertical = 8.dp),
                contentAlignment = Alignment.Center,
            ) {
                BasicTextField(
                    value = draftHours,
                    onValueChange = { raw ->
                        if (!enabled) return@BasicTextField
                        val digits = raw.filter { it.isDigit() }.take(3)
                        draftHours = digits
                        val parsed = digits.toIntOrNull()
                        if (parsed != null && parsed in SafeBoxPolicy.MIN_AUTO_LOCK_HOURS..SafeBoxPolicy.MAX_AUTO_LOCK_HOURS) {
                            onChange(SettingsEdit.SafeBoxAutoLockHours(parsed))
                        }
                    },
                    enabled = enabled,
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    textStyle = esvCompactBodyStyle().copy(
                        color = v.colors.text,
                        fontWeight = FontWeight.Bold,
                        textAlign = TextAlign.Center,
                    ),
                    cursorBrush = SolidColor(v.colors.accent),
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            Box(
                modifier = Modifier
                    .heightIn(min = 42.dp)
                    .clip(stepShape)
                    .background(v.colors.surface, stepShape)
                    .border(v.borderWidth, esvCardBorderColor(), stepShape)
                    .clickable(enabled = enabled && settings.autoLockHours < SafeBoxPolicy.MAX_AUTO_LOCK_HOURS) {
                        val next = (settings.autoLockHours + 1).coerceAtMost(SafeBoxPolicy.MAX_AUTO_LOCK_HOURS)
                        onChange(SettingsEdit.SafeBoxAutoLockHours(next))
                    }
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                contentAlignment = Alignment.Center,
            ) {
                EsvText(
                    text = stringResource(R.string.sbox_settings_hours_plus),
                    style = v.captionTextStyle.copy(fontWeight = FontWeight.SemiBold),
                    color = if (enabled && settings.autoLockHours < SafeBoxPolicy.MAX_AUTO_LOCK_HOURS) v.colors.text else v.colors.muted,
                )
            }
        }

        EsvText(
            text = stringResource(R.string.sbox_settings_hours_current, settings.autoLockHours),
            style = v.captionTextStyle,
            color = v.colors.accent,
        )

        HorizontalDivider(color = v.colors.border.copy(alpha = 0.18f))

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .toggleable(
                    value = settings.lockOnBackground,
                    enabled = enabled,
                    role = Role.Switch,
                    onValueChange = { onChange(SettingsEdit.SafeBoxLockOnBackground(it)) },
                ),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(v.spacingSmall),
        ) {
            EsvText(
                text = stringResource(R.string.sbox_settings_bg_lock_title),
                style = esvCompactBodyStyle().copy(fontWeight = FontWeight.SemiBold),
                modifier = Modifier.weight(1f),
            )
            Switch(
                checked = settings.lockOnBackground,
                onCheckedChange = null,
                enabled = enabled,
            )
        }
        EsvText(
            text = stringResource(R.string.sbox_settings_bg_lock_desc),
            style = v.captionTextStyle,
            color = v.colors.muted,
        )
    }
}
