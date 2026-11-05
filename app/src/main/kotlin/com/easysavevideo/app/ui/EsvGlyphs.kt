package com.easysavevideo.app.ui

import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.easysavevideo.app.theme.LocalEsvVisuals

/**
 * Original app-owned outline glyphs (no icon pack, no third-party artwork).
 * The stroke colour is only an alpha mask; every caller tints through Icon with a SkinKit colour.
 */
internal object EsvGlyphs {
    private fun glyph(name: String, vararg paths: String, stroke: Float = 2f, mirror: Boolean = false): ImageVector {
        val builder = ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f, autoMirror = mirror)
        for (data in paths) builder.addPath(addPathNodes(data), stroke = SolidColor(Color.Black),
            strokeLineWidth = stroke, strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round)
        return builder.build()
    }
    private fun circle(cx: Float, cy: Float, r: Float) =
        "M${cx - r},${cy}a$r,$r 0 1,0 ${2 * r},0a$r,$r 0 1,0 ${-2 * r},0"

    /** Candidate ESV wave mark (PPT 34): one brand mark, never the concept-art play triangle. */
    val brand = glyph("esv_brand", "M3,9.5c3,-4 6,-4 9,0s6,4 9,0", "M3,15.5c3,-4 6,-4 9,0s6,4 9,0", stroke = 2.6f)
    val discover = glyph("esv_discover", circle(12f, 12f, 9f), "M15.5,8.5l-2,5l-5,2l2,-5z")
    val tasks = glyph("esv_tasks", "M8,5h-1.5a1.5,1.5 0 0,0 -1.5,1.5v13a1.5,1.5 0 0,0 1.5,1.5h11a1.5,1.5 0 0,0 1.5,-1.5v-13a1.5,1.5 0 0,0 -1.5,-1.5h-1.5",
        "M9,3h6v4h-6z", "M9,12h6", "M9,16h4")
    val record = glyph("esv_record", "M4,7h10a1,1 0 0,1 1,1v8a1,1 0 0,1 -1,1h-10a1,1 0 0,1 -1,-1v-8a1,1 0 0,1 1,-1z", "M15,10.5l6,-3.5v10l-6,-3.5")
    val library = glyph("esv_library", "M3,7a1,1 0 0,1 1,-1h5l2,2h9a1,1 0 0,1 1,1v9a1,1 0 0,1 -1,1h-16a1,1 0 0,1 -1,-1z")
    val history = glyph("esv_history", circle(12f, 12f, 9f), "M12,7v5l3,2")
    val bookmark = glyph("esv_bookmark", "M12,3.5l2.6,5.3l5.9,0.9l-4.3,4.1l1,5.8l-5.2,-2.7l-5.2,2.7l1,-5.8l-4.3,-4.1l5.9,-0.9z")
    val incognito = glyph("esv_incognito", "M3,11h18", "M6,11l2,-6h8l2,6", circle(7.5f, 16f, 2.8f), circle(16.5f, 16f, 2.8f), "M10.3,16h3.4")
    val link = glyph("esv_link", "M10,14l4,-4", "M11,7l1.5,-1.5a3.5,3.5 0 0,1 5,5l-1.5,1.5", "M13,17l-1.5,1.5a3.5,3.5 0 0,1 -5,-5l1.5,-1.5")
    val chevron = glyph("esv_chevron", "M9,6l6,6l-6,6", mirror = true)
    val chevronStart = glyph("esv_chevron_start", "M15,6l-6,6l6,6", mirror = true)
    val more = glyph("esv_more", circle(12f, 5.5f, 0.6f), circle(12f, 12f, 0.6f), circle(12f, 18.5f, 0.6f), stroke = 2.6f)
    val reload = glyph("esv_reload", "M19,12a7,7 0 1,1 -2.05,-4.95", "M19,4.5v4h-4")
    val close = glyph("esv_close", "M6,6l12,12", "M18,6l-12,12")
    val download = glyph("esv_download", "M12,4v11", "M7.5,10.5l4.5,4.5l4.5,-4.5", "M5,19h14")
    val minus = glyph("esv_minus", "M6,12h12")
    val plus = glyph("esv_plus", "M6,12h12", "M12,6v12")
    val search = glyph("esv_search", circle(10.5f, 10.5f, 6.5f), "M15.5,15.5l5,5")
    val filter = glyph("esv_filter", "M4,5h16l-6,7.5v5.5l-4,2v-7.5z")
    val clear = glyph("esv_clear", "M4,7h16", "M9,7v-2h6v2", "M6.5,7l1,13h9l1,-13")
    val tools = glyph("esv_tools", circle(12f, 12f, 3f), "M12,2.5v3", "M12,18.5v3", "M2.5,12h3", "M18.5,12h3",
        "M5.3,5.3l2.1,2.1", "M16.6,16.6l2.1,2.1", "M5.3,18.7l2.1,-2.1", "M16.6,7.4l2.1,-2.1")
}

/** Decorative unless a caller supplies a label; always tinted with the snapshot accent. */
@Composable
internal fun EsvBrandMark(size: Dp, modifier: Modifier = Modifier, contentDescription: String? = null) {
    Icon(EsvGlyphs.brand, contentDescription, modifier.size(size), tint = LocalEsvVisuals.current.colors.accent)
}
