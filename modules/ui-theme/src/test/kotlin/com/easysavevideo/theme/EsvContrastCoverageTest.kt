package com.easysavevideo.theme

import dev.skinkit.contract.ColorMode
import dev.skinkit.contract.ColorValue
import dev.skinkit.contract.VisualConfiguration
import kotlin.math.pow
import org.junit.Assert.*
import org.junit.Test

/**
 * V7 B2: contrast beyond plain text. Borders and focus/selection indicators meet WCAG 1.4.11 (3:1),
 * and text drawn on the accent tints the app composes (alpha 0.10–0.14 under text; 0.18 only fills crop selections) stays at 4.5:1.
 */
class EsvContrastCoverageTest {
    private data class Rgb(val r: Double, val g: Double, val b: Double)
    private fun ColorValue.rgb() = Rgb(rgba.red, rgba.green, rgba.blue)
    private fun over(top: Rgb, alpha: Double, bottom: Rgb) =
        Rgb(top.r * alpha + bottom.r * (1 - alpha), top.g * alpha + bottom.g * (1 - alpha), top.b * alpha + bottom.b * (1 - alpha))
    private fun luminance(c: Rgb): Double {
        fun linear(v: Double) = if (v <= 0.04045) v / 12.92 else ((v + 0.055) / 1.055).pow(2.4)
        return 0.2126 * linear(c.r) + 0.7152 * linear(c.g) + 0.0722 * linear(c.b)
    }
    private fun contrast(a: Rgb, b: Rgb): Double {
        val x = luminance(a); val y = luminance(b)
        return (maxOf(x, y) + 0.05) / (minOf(x, y) + 0.05)
    }

    private fun frames() = ColorMode.entries.map { mode ->
        val theme = EsvTheme(); theme.provider.updateConfiguration(VisualConfiguration(mode)); mode to theme.readSnapshot()
    }

    @Test fun bordersAndAccentIndicatorsMeetNonTextContrastOnEverySurface() {
        for ((mode, frame) in frames()) {
            val surfaces = listOf(frame.colors.bg, frame.colors.surface, frame.colors.elevated).map { it.rgb() }
            for (surface in surfaces) {
                val border = contrast(frame.colors.border.rgb(), surface)
                assertTrue("$mode border $border", border >= 3.0)
                val accent = contrast(frame.colors.accent.rgb(), surface)
                assertTrue("$mode accent indicator $accent", accent >= 3.0)
            }
        }
    }

    @Test fun textOnComposedAccentTintsKeepsNormalTextContrast() {
        for ((mode, frame) in frames()) {
            val surfaces = listOf(frame.colors.bg, frame.colors.surface, frame.colors.elevated).map { it.rgb() }
            for (surface in surfaces) for (alpha in listOf(0.10, 0.12, 0.14, 0.18)) {
                val tint = over(frame.colors.accent.rgb(), alpha, surface)
                if (alpha <= 0.14) for ((name, ink) in listOf("text" to frame.colors.text, "muted" to frame.colors.muted)) {
                    val ratio = contrast(ink.rgb(), tint)
                    assertTrue("$mode $name on accent@$alpha: $ratio", ratio >= 4.5)
                }
                // Accent is used on tints only for icons and indicators (non-text, 3:1); accent text is not placed on tints.
                val icon = contrast(frame.colors.accent.rgb(), tint)
                assertTrue("$mode accent icon on accent@$alpha: $icon", icon >= 3.0)
            }
        }
    }

    @Test fun overlayChipsOnSurfacesKeepTextReadable() {
        // Duration and badge chips use bg at 0.55–0.86 over thumbnails; check the worst case over the app's own surfaces.
        for ((mode, frame) in frames()) {
            for (under in listOf(frame.colors.surface, frame.colors.elevated, frame.colors.accent).map { it.rgb() }) {
                for (alpha in listOf(0.55, 0.7, 0.8, 0.86)) {
                    val chip = over(frame.colors.bg.rgb(), alpha, under)
                    val ratio = contrast(frame.colors.text.rgb(), chip)
                    assertTrue("$mode text on bg@$alpha: $ratio", ratio >= 4.5)
                }
            }
        }
    }
}
