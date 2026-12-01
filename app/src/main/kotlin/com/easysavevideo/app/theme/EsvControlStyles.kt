package com.easysavevideo.app.theme

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextFieldColors
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.skinkit.contract.StateDomain
import dev.skinkit.contract.VisualState

/** Soft card border color, highlighted with the theme accent when selected. */
@Composable
fun esvCardBorderColor(selected: Boolean = false): Color {
    val colors = LocalEsvVisuals.current.colors
    return if (selected) colors.accent else colors.border.copy(alpha = 0.28f)
}

/** Shared SkinKit-backed colors for outlined text entry fields. */
@Composable
fun esvTextFieldColors(): TextFieldColors {
    val v = LocalEsvVisuals.current
    return OutlinedTextFieldDefaults.colors(
        focusedContainerColor = v.colors.surface,
        unfocusedContainerColor = v.colors.surface,
        disabledContainerColor = v.colors.elevated,
        focusedBorderColor = v.colors.accent,
        unfocusedBorderColor = v.colors.border.copy(alpha = 0.35f),
        disabledBorderColor = v.colors.border.copy(alpha = 0.20f),
        focusedTextColor = v.colors.text,
        unfocusedTextColor = v.colors.text,
        disabledTextColor = v.colors.muted,
        focusedLeadingIconColor = v.colors.accent,
        unfocusedLeadingIconColor = v.colors.muted,
        focusedPlaceholderColor = v.colors.muted,
        unfocusedPlaceholderColor = v.colors.muted,
        cursorColor = v.colors.accent,
    )
}

/** Compact body text style for dense phone cards and input fields. */
@Composable
fun esvCompactBodyStyle(): TextStyle {
    val v = LocalEsvVisuals.current
    return v.bodyTextStyle.copy(
        fontSize = v.bodyTextStyle.fontSize * 0.875f,
        lineHeight = v.bodyTextStyle.lineHeight * 0.84f,
    )
}

/** Compact button text style for single-line phone actions. */
@Composable
fun esvCompactButtonStyle(): TextStyle {
    val v = LocalEsvVisuals.current
    return v.buttonNormal.textStyle.copy(
        fontSize = v.buttonNormal.textStyle.fontSize * 0.875f,
        lineHeight = v.buttonNormal.textStyle.lineHeight * 0.84f,
    )
}

/** Compact chip and segmented-tab text style that keeps labels on one line at 360dp. */
@Composable
fun esvChipStyle(): TextStyle {
    val v = LocalEsvVisuals.current
    return v.bodyTextStyle.copy(
        fontSize = v.bodyTextStyle.fontSize * 0.8125f,
        lineHeight = v.bodyTextStyle.lineHeight * 0.75f,
        fontWeight = FontWeight.Medium,
    )
}

/** Subheading style sized between compact body and section titles for phone cards and sheets. */
@Composable
fun esvSubheadingStyle(): TextStyle {
    val v = LocalEsvVisuals.current
    return v.sectionTextStyle.copy(
        fontSize = v.sectionTextStyle.fontSize * 0.85f,
        lineHeight = v.sectionTextStyle.lineHeight * 0.85f,
    )
}

/** High-contrast translucent dark pill background for thumbnail duration overlays in light and dark modes. */
@Composable
fun esvDurationPillBg(): Color {
    val v = LocalEsvVisuals.current
    return if (v.colors.bg.luminance() < 0.5f) {
        v.colors.bg.copy(alpha = 0.82f)
    } else {
        v.colors.text.copy(alpha = 0.78f)
    }
}

/** High-contrast foreground color paired with [esvDurationPillBg]. */
@Composable
fun esvDurationPillFg(): Color {
    val v = LocalEsvVisuals.current
    return if (v.colors.bg.luminance() < 0.5f) v.colors.text else v.colors.surface
}

/** Compact primary button backed by SkinKit button visuals with optional leading icon and 48dp touch target. */
@Composable
fun EsvCompactPrimaryButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    visuallyDisabled: Boolean = false,
    icon: ImageVector? = null,
    maxLines: Int = 1,
) {
    val v = LocalEsvVisuals.current
    val interactions = remember { MutableInteractionSource() }
    val pressed by interactions.collectIsPressedAsState()
    val focused by interactions.collectIsFocusedAsState()
    val activeStates = buildSet {
        if (!enabled || visuallyDisabled) add(VisualState.DISABLED)
        if (pressed) add(VisualState.PRESSED)
        if (focused) add(VisualState.FOCUSED)
    }
    val visual = when (StateDomain.BUTTON.resolve(activeStates)) {
        VisualState.DISABLED -> v.buttonDisabled
        VisualState.PRESSED -> v.buttonPressed
        VisualState.FOCUSED -> v.buttonFocused
        else -> v.buttonNormal
    }
    val textStyle = esvCompactButtonStyle()
    Button(
        onClick = onClick,
        enabled = enabled,
        interactionSource = interactions,
        shape = RoundedCornerShape(v.buttonCorner),
        elevation = null,
        colors = ButtonDefaults.buttonColors(
            containerColor = visual.background,
            contentColor = visual.foreground,
            disabledContainerColor = v.buttonDisabled.background,
            disabledContentColor = v.buttonDisabled.foreground,
        ),
        contentPadding = PaddingValues(horizontal = v.spacingMedium, vertical = v.spacingSmall),
        modifier = modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp),
    ) {
        if (icon != null) {
            Icon(icon, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(v.spacingExtraSmall))
        }
        Text(
            text = text,
            style = textStyle.copy(color = visual.foreground),
            textAlign = TextAlign.Center,
            maxLines = maxLines,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** Secondary outlined action button paired with [EsvButton] for visual hierarchy. */
@Composable
fun EsvSecondaryButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    maxLines: Int = 1,
    icon: ImageVector? = null,
) {
    val v = LocalEsvVisuals.current
    OutlinedButton(
        onClick = onClick,
        modifier = modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp),
        enabled = enabled,
        shape = RoundedCornerShape(v.buttonCorner),
        border = BorderStroke(v.borderWidth, v.colors.border.copy(alpha = if (enabled) 0.40f else 0.22f)),
        colors = ButtonDefaults.outlinedButtonColors(
            containerColor = v.colors.surface,
            contentColor = v.colors.text,
            disabledContainerColor = v.colors.elevated,
            disabledContentColor = v.colors.muted,
        ),
        contentPadding = PaddingValues(horizontal = v.spacingMedium, vertical = v.spacingSmall),
    ) {
        if (icon != null) {
            Icon(icon, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(v.spacingExtraSmall))
        }
        Text(
            text = text,
            style = esvCompactButtonStyle(),
            textAlign = TextAlign.Center,
            maxLines = maxLines,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** Outlined destructive action button with soft error tint and high-contrast label. */
@Composable
fun EsvDestructiveButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    maxLines: Int = 2,
    icon: ImageVector? = null,
) {
    val v = LocalEsvVisuals.current
    OutlinedButton(
        onClick = onClick,
        modifier = modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp),
        enabled = enabled,
        shape = RoundedCornerShape(v.buttonCorner),
        border = BorderStroke(v.borderWidth, v.colors.error.copy(alpha = if (enabled) 0.55f else 0.25f)),
        colors = ButtonDefaults.outlinedButtonColors(
            containerColor = v.colors.error.copy(alpha = 0.10f),
            contentColor = v.colors.error,
            disabledContainerColor = v.colors.elevated,
            disabledContentColor = v.colors.muted,
        ),
        contentPadding = PaddingValues(horizontal = v.spacingMedium, vertical = v.spacingSmall),
    ) {
        if (icon != null) {
            Icon(icon, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(v.spacingExtraSmall))
        }
        Text(
            text = text,
            style = esvCompactButtonStyle(),
            textAlign = TextAlign.Center,
            maxLines = maxLines,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * Unified compact inline action button (34dp default height) backed by SkinKit tokens.
 * Replaces bare TextButtons and per-screen ad-hoc chip buttons so inline toolbars,
 * scan controls, and compact dialog actions share one crisp geometry and border hierarchy.
 */
@Composable
fun EsvChipButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    accent: Boolean = false,
    destructive: Boolean = false,
    icon: ImageVector? = null,
    minHeight: Dp = 34.dp,
    maxLines: Int = 1,
) {
    val v = LocalEsvVisuals.current
    val shape = RoundedCornerShape(v.buttonCorner)
    val bgColor = when {
        !enabled && accent -> v.buttonDisabled.background
        !enabled -> v.colors.elevated
        destructive -> v.colors.error.copy(alpha = 0.10f)
        accent -> v.buttonNormal.background
        else -> v.colors.surface
    }
    val fgColor = when {
        !enabled && accent -> v.buttonDisabled.foreground
        !enabled -> v.colors.muted
        destructive -> v.colors.error
        accent -> v.buttonNormal.foreground
        else -> v.colors.text
    }
    val borderColor = when {
        !enabled -> v.colors.border.copy(alpha = 0.20f)
        destructive -> v.colors.error.copy(alpha = 0.50f)
        accent -> v.colors.accent
        else -> v.colors.border.copy(alpha = 0.36f)
    }
    CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
        Row(
            modifier = modifier
                .defaultMinSize(minWidth = 1.dp, minHeight = minHeight)
                .clip(shape)
                .background(bgColor, shape)
                .border(v.borderWidth, borderColor, shape)
                .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
                .padding(horizontal = v.spacingCompact, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterHorizontally),
        ) {
            if (icon != null) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    modifier = Modifier.size(15.dp),
                    tint = fgColor,
                )
            }
            Text(
                text = text,
                style = esvChipStyle().copy(
                    color = fgColor,
                    fontWeight = if (accent || destructive) FontWeight.SemiBold else FontWeight.Medium,
                ),
                textAlign = TextAlign.Center,
                maxLines = maxLines,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/**
 * Compact mini action pill (28dp min height) for sub-pagers and dense inline strip controls.
 */
@Composable
fun EsvMiniActionPill(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    destructive: Boolean = false,
) {
    val v = LocalEsvVisuals.current
    val shape = RoundedCornerShape(v.buttonCorner)
    val bgColor = when {
        !enabled -> v.colors.elevated.copy(alpha = 0.6f)
        destructive -> v.colors.error.copy(alpha = 0.10f)
        else -> v.colors.surface
    }
    val fgColor = when {
        !enabled -> v.colors.muted.copy(alpha = 0.55f)
        destructive -> v.colors.error
        else -> v.colors.text
    }
    val borderColor = when {
        !enabled -> v.colors.border.copy(alpha = 0.18f)
        destructive -> v.colors.error.copy(alpha = 0.45f)
        else -> esvCardBorderColor()
    }
    Box(
        modifier = modifier
            .heightIn(min = 28.dp)
            .clip(shape)
            .background(bgColor, shape)
            .border(v.borderWidth, borderColor, shape)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 4.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = text,
            style = v.captionTextStyle.copy(
                color = fgColor,
                fontWeight = FontWeight.Medium,
            ),
            textAlign = TextAlign.Center,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** Capsule-style segmented tab switcher backed by SkinKit tokens and 48dp tab targets (or compact header mode). */
@Composable
fun EsvSegmentedTabs(
    labels: List<String>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    compact: Boolean = false,
) {
    val v = LocalEsvVisuals.current
    val outerShape = RoundedCornerShape(v.buttonCorner)
    val innerShape = RoundedCornerShape((v.buttonCorner - v.spacingExtraSmall).coerceAtLeast(0.dp))
    Box(modifier.fillMaxWidth()) {
        Box(
            Modifier.matchParentSize()
                .padding(vertical = if (compact) 2.dp else v.spacingExtraSmall)
                .background(v.colors.elevated, outerShape)
        )
        Row(
            Modifier.fillMaxWidth()
                .padding(horizontal = v.spacingExtraSmall)
                .selectableGroup(),
            horizontalArrangement = Arrangement.spacedBy(v.spacingExtraSmall),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            labels.forEachIndexed { index, label ->
                val selected = index == selectedIndex
                val textColor = when {
                    !enabled && selected -> v.buttonDisabled.foreground
                    !enabled -> v.colors.muted
                    selected -> v.colors.onAccent
                    else -> v.colors.text
                }
                val bgModifier = if (selected) {
                    Modifier.background(if (enabled) v.colors.accent else v.buttonDisabled.background, innerShape)
                } else {
                    Modifier
                }
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .sizeIn(minWidth = 48.dp, minHeight = if (compact) 32.dp else 48.dp)
                        .selectable(
                            selected = selected,
                            enabled = enabled,
                            role = Role.Tab,
                            onClick = { onSelect(index) },
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = if (compact) 3.dp else 6.dp, horizontal = 2.dp)
                            .heightIn(min = if (compact) 30.dp else 36.dp)
                            .clip(innerShape)
                            .then(bgModifier)
                            .padding(horizontal = v.spacingSmall, vertical = if (compact) 3.dp else 6.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = label,
                            style = esvChipStyle().copy(
                                color = textColor,
                                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                            ),
                            textAlign = TextAlign.Center,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }
}
