package com.easysavevideo.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.easysavevideo.app.theme.EsvText
import com.easysavevideo.app.theme.LocalEsvVisuals
import com.easysavevideo.app.theme.esvCardBorderColor
import com.easysavevideo.app.theme.esvChipStyle
import com.easysavevideo.app.theme.esvCompactBodyStyle
import com.easysavevideo.app.theme.esvSubheadingStyle

/** Chooses card fill contrasting cleanly with the enclosing panel role (floating sheet vs inline sidebar). */
@Composable
internal fun discoveryOptionsCardContainer(presentation: DiscoveryFilterPanelPresentation): Color {
    val v = LocalEsvVisuals.current
    return when (presentation) {
        DiscoveryFilterPanelPresentation.FLOATING -> v.colors.surface
        DiscoveryFilterPanelPresentation.INLINE -> v.colors.bg
    }
}

/** Non-scoped centering container so enclosing BoxWithConstraints dimensions stay in scope. */
@Composable
internal fun DiscoveryOptionsDialogFrame(
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    Box(modifier = modifier, contentAlignment = Alignment.Center) {
        content()
    }
}

/** Grouped card container for Discover options sections using SkinKit tokens exclusively. */
@Composable
internal fun DiscoveryOptionsSectionCard(
    title: String,
    containerColor: Color,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
    trailing: (@Composable () -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val v = LocalEsvVisuals.current
    val shape = RoundedCornerShape(v.cardCorner)
    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(shape)
            .background(containerColor, shape)
            .border(v.borderWidth, esvCardBorderColor(), shape)
            .padding(v.spacingCompact),
        verticalArrangement = Arrangement.spacedBy(v.spacingSmall),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(v.spacingSmall),
        ) {
            if (icon != null) {
                Box(
                    modifier = Modifier
                        .size(28.dp)
                        .background(v.colors.accent.copy(alpha = 0.12f), CircleShape),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = icon,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                        tint = v.colors.accent,
                    )
                }
            }
            EsvText(
                text = title,
                style = esvSubheadingStyle().copy(fontWeight = FontWeight.SemiBold),
                maxLines = 2,
                modifier = Modifier.weight(1f),
            )
            trailing?.invoke()
        }
        content()
    }
}

/** Compact pill badge for draft status, active counts, and remote/local endpoint state. */
@Composable
internal fun DiscoveryOptionsBadge(
    text: String,
    modifier: Modifier = Modifier,
    highlighted: Boolean = false,
    error: Boolean = false,
) {
    val v = LocalEsvVisuals.current
    val shape = RoundedCornerShape(v.sheetCorner)
    val bgColor = when {
        error -> v.colors.error.copy(alpha = 0.12f)
        highlighted -> v.colors.accent.copy(alpha = 0.14f)
        else -> v.colors.elevated
    }
    val borderColor = when {
        error -> v.colors.error.copy(alpha = 0.38f)
        highlighted -> v.colors.accent.copy(alpha = 0.42f)
        else -> esvCardBorderColor()
    }
    val fgColor = when {
        error -> v.colors.error
        highlighted -> v.colors.accent
        else -> v.colors.muted
    }
    Box(
        modifier = modifier
            .background(bgColor, shape)
            .border(v.borderWidth, borderColor, shape)
            .padding(horizontal = v.spacingSmall, vertical = 3.dp),
        contentAlignment = Alignment.Center,
    ) {
        EsvText(
            text = text,
            style = esvChipStyle().copy(fontWeight = if (highlighted || error) FontWeight.SemiBold else FontWeight.Medium),
            color = fgColor,
            maxLines = 1,
        )
    }
}

/** Soft-tinted callout banner for notices, warnings, and validation errors. */
@Composable
internal fun DiscoveryOptionsNoticeBanner(
    modifier: Modifier = Modifier,
    error: Boolean = false,
    content: @Composable ColumnScope.() -> Unit,
) {
    val v = LocalEsvVisuals.current
    val shape = RoundedCornerShape(v.corner)
    val bgColor = if (error) v.colors.error.copy(alpha = 0.09f) else v.colors.accent.copy(alpha = 0.09f)
    val borderColor = if (error) v.colors.error.copy(alpha = 0.34f) else v.colors.accent.copy(alpha = 0.28f)
    val iconTint = if (error) v.colors.error else v.colors.accent
    Row(
        modifier = modifier
            .fillMaxWidth()
            .background(bgColor, shape)
            .border(v.borderWidth, borderColor, shape)
            .padding(v.spacingCompact),
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(v.spacingSmall),
    ) {
        Icon(
            imageVector = EsvGlyphs.info,
            contentDescription = null,
            modifier = Modifier
                .padding(top = 2.dp)
                .size(18.dp),
            tint = iconTint,
        )
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(v.spacingExtraSmall),
            content = content,
        )
    }
}

/** Interactive multi-select filter pill with a 48dp minimum touch target and wrap-safe label. */
@Composable
internal fun DiscoveryOptionsSourceChip(
    label: String,
    selected: Boolean,
    enabled: Boolean,
    contentDescription: String,
    showRemoveCue: Boolean = false,
    filledPrimary: Boolean = false,
    onClick: () -> Unit,
) {
    val v = LocalEsvVisuals.current
    val chipShape = RoundedCornerShape(v.sheetCorner)
    val interactionModifier = if (filledPrimary) {
        Modifier
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .semantics {
                this.contentDescription = contentDescription
                this.selected = selected
            }
    } else {
        Modifier
            .toggleable(value = selected, enabled = enabled, role = Role.Checkbox, onValueChange = { onClick() })
            .semantics { this.contentDescription = contentDescription }
    }
    val bgColor = when {
        !enabled && selected -> v.buttonDisabled.background
        !enabled -> v.colors.elevated
        selected && filledPrimary -> v.colors.accent
        selected -> v.colors.accent.copy(alpha = 0.14f)
        else -> v.colors.bg
    }
    val borderColor = when {
        !enabled -> v.colors.border.copy(alpha = 0.22f)
        selected -> v.colors.accent
        else -> esvCardBorderColor()
    }
    val textColor = when {
        !enabled && selected -> v.buttonDisabled.foreground
        !enabled -> v.colors.muted
        selected && filledPrimary -> v.colors.onAccent
        else -> v.colors.text
    }
    val iconColor = when {
        !enabled -> v.colors.muted
        selected && filledPrimary -> v.colors.onAccent
        else -> v.colors.accent
    }
    Box(
        modifier = Modifier
            .heightIn(min = 48.dp)
            .clip(chipShape)
            .then(interactionModifier),
        contentAlignment = Alignment.Center,
    ) {
        Row(
            modifier = Modifier
                .heightIn(min = 38.dp)
                .background(bgColor, chipShape)
                .border(v.borderWidth, borderColor, chipShape)
                .padding(horizontal = 10.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(v.spacingExtraSmall),
        ) {
            if (selected) {
                Icon(
                    imageVector = EsvGlyphs.check,
                    contentDescription = null,
                    modifier = Modifier.size(15.dp),
                    tint = iconColor,
                )
            }
            Text(
                text = label,
                style = esvChipStyle().copy(
                    color = textColor,
                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                ),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
            )
            if (selected && showRemoveCue && enabled) {
                Icon(
                    imageVector = EsvGlyphs.close,
                    contentDescription = null,
                    modifier = Modifier.size(13.dp),
                    tint = v.colors.muted,
                )
            }
        }
    }
}

/** Accessible full-width switch row with optional leading glyph and secondary description. */
@Composable
internal fun DiscoveryOptionsSwitchRow(
    title: String,
    checked: Boolean,
    enabled: Boolean,
    subtitle: String? = null,
    icon: ImageVector? = null,
    onCheckedChange: (Boolean) -> Unit,
) {
    val v = LocalEsvVisuals.current
    val shape = RoundedCornerShape(v.corner)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 52.dp)
            .clip(shape)
            .toggleable(
                value = checked,
                enabled = enabled,
                role = Role.Switch,
                onValueChange = onCheckedChange,
            )
            .padding(horizontal = 2.dp, vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(v.spacingSmall),
    ) {
        if (icon != null) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                modifier = Modifier.size(20.dp),
                tint = if (checked && enabled) v.colors.accent else v.colors.muted,
            )
        }
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            EsvText(
                text = title,
                style = esvCompactBodyStyle().copy(fontWeight = FontWeight.Medium),
                color = if (enabled) v.colors.text else v.colors.muted,
            )
            if (!subtitle.isNullOrBlank()) {
                EsvText(
                    text = subtitle,
                    style = v.captionTextStyle,
                    color = v.colors.muted,
                )
            }
        }
        Switch(
            checked = checked,
            onCheckedChange = null,
            enabled = enabled,
            colors = SwitchDefaults.colors(
                checkedThumbColor = v.colors.onAccent,
                checkedTrackColor = v.colors.accent,
                checkedBorderColor = v.colors.accent,
                uncheckedThumbColor = v.colors.muted,
                uncheckedTrackColor = v.colors.elevated,
                uncheckedBorderColor = v.colors.border.copy(alpha = 0.45f),
                disabledCheckedThumbColor = v.colors.muted,
                disabledCheckedTrackColor = v.colors.elevated,
                disabledUncheckedThumbColor = v.colors.muted.copy(alpha = 0.55f),
                disabledUncheckedTrackColor = v.colors.elevated.copy(alpha = 0.65f),
            ),
        )
    }
}

/** Single-choice selectable tile used for sort order and debug power presets. */
@Composable
internal fun DiscoveryOptionsChoiceChip(
    label: String,
    selected: Boolean,
    enabled: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val v = LocalEsvVisuals.current
    val shape = RoundedCornerShape(v.corner)
    val bgColor = when {
        !enabled -> v.colors.elevated.copy(alpha = 0.65f)
        selected -> v.colors.accent.copy(alpha = 0.14f)
        else -> v.colors.bg
    }
    val borderColor = when {
        !enabled -> v.colors.border.copy(alpha = 0.22f)
        selected -> v.colors.accent
        else -> esvCardBorderColor()
    }
    Row(
        modifier = modifier
            .heightIn(min = 48.dp)
            .clip(shape)
            .background(bgColor, shape)
            .border(v.borderWidth, borderColor, shape)
            .selectable(
                selected = selected,
                enabled = enabled,
                role = Role.RadioButton,
                onClick = onClick,
            )
            .padding(horizontal = 10.dp, vertical = v.spacingSmall),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (selected) {
            Icon(
                imageVector = EsvGlyphs.check,
                contentDescription = null,
                modifier = Modifier.size(16.dp),
                tint = if (enabled) v.colors.accent else v.colors.muted,
            )
        } else {
            Box(
                modifier = Modifier
                    .size(14.dp)
                    .border(
                        width = 1.5.dp,
                        color = if (enabled) v.colors.muted.copy(alpha = 0.65f) else v.colors.muted.copy(alpha = 0.35f),
                        shape = CircleShape,
                    ),
            )
        }
        EsvText(
            text = label,
            style = esvChipStyle().copy(fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium),
            color = if (enabled) v.colors.text else v.colors.muted,
            maxLines = 2,
            modifier = Modifier.weight(1f),
        )
    }
}

/** Expandable section header card that separates everyday filters from advanced system tools. */
@Composable
internal fun DiscoveryOptionsAdvancedToggle(
    expanded: Boolean,
    title: String,
    subtitle: String,
    containerColor: Color,
    onToggle: () -> Unit,
) {
    val v = LocalEsvVisuals.current
    val shape = RoundedCornerShape(v.cardCorner)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .clip(shape)
            .background(containerColor, shape)
            .border(v.borderWidth, esvCardBorderColor(selected = expanded), shape)
            .clickable(role = Role.Button, onClick = onToggle)
            .padding(v.spacingCompact),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(v.spacingSmall),
    ) {
        Box(
            modifier = Modifier
                .size(34.dp)
                .background(v.colors.accent.copy(alpha = 0.12f), CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = EsvGlyphs.tools,
                contentDescription = null,
                modifier = Modifier.size(18.dp),
                tint = v.colors.accent,
            )
        }
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            EsvText(
                text = title,
                style = esvSubheadingStyle().copy(fontWeight = FontWeight.SemiBold),
                maxLines = 2,
            )
            if (subtitle.isNotBlank()) {
                EsvText(
                    text = subtitle,
                    style = v.captionTextStyle,
                    color = v.colors.muted,
                    maxLines = 2,
                )
            }
        }
        Icon(
            imageVector = EsvGlyphs.chevron,
            contentDescription = null,
            modifier = Modifier
                .size(18.dp)
                .rotate(if (expanded) 270f else 90f),
            tint = if (expanded) v.colors.accent else v.colors.muted,
        )
    }
}

/** Compact expandable disclosure row inside a section card for secondary disclosures. */
@Composable
internal fun DiscoveryOptionsSubDisclosure(
    expanded: Boolean,
    label: String,
    onToggle: () -> Unit,
    content: @Composable ColumnScope.() -> Unit,
) {
    val v = LocalEsvVisuals.current
    val shape = RoundedCornerShape(v.corner)
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(v.spacingExtraSmall),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .clip(shape)
                .background(v.colors.elevated.copy(alpha = 0.55f), shape)
                .border(v.borderWidth, esvCardBorderColor(), shape)
                .clickable(role = Role.Button, onClick = onToggle)
                .padding(horizontal = v.spacingCompact, vertical = v.spacingSmall),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(v.spacingSmall),
        ) {
            EsvText(
                text = label,
                style = esvCompactBodyStyle().copy(fontWeight = FontWeight.Medium),
                color = v.colors.accent,
                modifier = Modifier.weight(1f),
            )
            Icon(
                imageVector = EsvGlyphs.chevron,
                contentDescription = null,
                modifier = Modifier
                    .size(16.dp)
                    .rotate(if (expanded) 270f else 90f),
                tint = v.colors.accent,
            )
        }
        if (expanded) {
            DiscoveryOptionsInfoBox(content = content)
        }
    }
}

/** Recessed structured container for policy explanations, statistics, and diagnostic details. */
@Composable
internal fun DiscoveryOptionsInfoBox(
    modifier: Modifier = Modifier,
    error: Boolean = false,
    content: @Composable ColumnScope.() -> Unit,
) {
    val v = LocalEsvVisuals.current
    val shape = RoundedCornerShape(v.corner)
    val bgColor = if (error) v.colors.error.copy(alpha = 0.08f) else v.colors.elevated.copy(alpha = 0.65f)
    val borderColor = if (error) v.colors.error.copy(alpha = 0.30f) else esvCardBorderColor()
    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(bgColor, shape)
            .border(v.borderWidth, borderColor, shape)
            .padding(v.spacingCompact),
        verticalArrangement = Arrangement.spacedBy(v.spacingExtraSmall),
        content = content,
    )
}
