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
    val globe = glyph("esv_globe", circle(12f, 12f, 9f), "M3,12h18", "M12,3a14,14 0 0,1 0,18", "M12,3a14,14 0 0,0 0,18")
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
    // V5 library and vault glyphs (original outlines).
    val check = glyph("esv_check", "M5,12.5l4.5,4.5l9.5,-10", stroke = 2.4f)
    val share = glyph("esv_share", "M12,3.5v11", "M8,7.5l4,-4l4,4", "M6,11h-1v9h14v-9h-1")
    val moveTo = glyph("esv_move_to", "M3,7a1,1 0 0,1 1,-1h5l2,2h9a1,1 0 0,1 1,1v9a1,1 0 0,1 -1,1h-16a1,1 0 0,1 -1,-1z", "M9,13.5h6", "M12.5,11l2.5,2.5l-2.5,2.5")
    val lock = glyph("esv_lock", "M6,11h12a1,1 0 0,1 1,1v8a1,1 0 0,1 -1,1h-12a1,1 0 0,1 -1,-1v-8a1,1 0 0,1 1,-1z", "M8,11v-3a4,4 0 0,1 8,0v3", "M12,15v2")
    val fingerprint = glyph("esv_fingerprint", "M7,8.5a6,6 0 0,1 10,0", "M5.5,13a6.5,6.5 0 0,1 13,0v1", "M9,19.5a10,10 0 0,0 1.5,-6.5a1.5,1.5 0 0,1 3,0a13,13 0 0,1 -1,6", "M15.5,18.5a16,16 0 0,0 0.5,-4")
    val edit = glyph("esv_edit", "M4,20h4l10.5,-10.5l-4,-4l-10.5,10.5z", "M13,7l4,4")
    val play = glyph("esv_play", "M8.5,6v12l9.5,-6z")
    val image = glyph("esv_image", "M4,5h16a1,1 0 0,1 1,1v12a1,1 0 0,1 -1,1h-16a1,1 0 0,1 -1,-1v-12a1,1 0 0,1 1,-1z", "M3.5,16l5,-5l4,4l2.5,-2.5l5.5,5.5", circle(15.5f, 9f, 1.4f))
    val file = glyph("esv_file", "M6,3h8l4,4v13a1,1 0 0,1 -1,1h-11a1,1 0 0,1 -1,-1v-16a1,1 0 0,1 1,-1z", "M14,3v4h4")
    val grid = glyph("esv_grid", "M4,4h7v7h-7z", "M13,4h7v7h-7z", "M4,13h7v7h-7z", "M13,13h7v7h-7z")
    val list = glyph("esv_list", "M8,6h12", "M8,12h12", "M8,18h12", circle(4.5f, 6f, 0.5f), circle(4.5f, 12f, 0.5f), circle(4.5f, 18f, 0.5f))
    val select = glyph("esv_select", "M5,4h14a1,1 0 0,1 1,1v14a1,1 0 0,1 -1,1h-14a1,1 0 0,1 -1,-1v-14a1,1 0 0,1 1,-1z", "M8,12l3,3l5,-6")
    val trash = glyph("esv_trash", "M4,7h16", "M9,7v-2h6v2", "M6.5,7l1,13h9l1,-13", "M10,11v5", "M14,11v5")
    // V6 settings glyphs (original outlines).
    val shield = glyph("esv_shield", "M12,3l7,3v5c0,4.5 -3,8.5 -7,10c-4,-1.5 -7,-5.5 -7,-10v-5z", "M9,12l2,2l4,-4")
    val crown = glyph("esv_crown", "M4,18h16", "M4,16l-1,-9l5,4l4,-6l4,6l5,-4l-1,9z")
    val info = glyph("esv_info", circle(12f, 12f, 9f), "M12,11v6", "M12,7.5v0.5")
    val palette = glyph("esv_palette", "M12,3a9,9 0 1,0 0,18c1.5,0 2,-1 1.5,-2c-0.5,-1.2 0.3,-2 1.5,-2h2a4,4 0 0,0 4,-4c0,-5.5 -4,-10 -9,-10z",
        circle(7.5f, 11f, 0.6f), circle(10f, 7f, 0.6f), circle(15f, 7.5f, 0.6f))
    val tools = glyph("esv_tools", circle(12f, 12f, 3f), "M12,2.5v3", "M12,18.5v3", "M2.5,12h3", "M18.5,12h3",
        "M5.3,5.3l2.1,2.1", "M16.6,16.6l2.1,2.1", "M5.3,18.7l2.1,-2.1", "M16.6,7.4l2.1,-2.1")
    // Cinema media player glyphs (original outlines).
    val pause = glyph("esv_pause", "M8.5,6v12", "M15.5,6v12", stroke = 2.4f)
    val rewind10 = glyph("esv_rewind10", "M7,7.5H3.5V4", "M3.8,7.5a8.2,8.2 0 1,1 -0.6,6.5")
    val forward10 = glyph("esv_forward10", "M17,7.5h3.5V4", "M20.2,7.5a8.2,8.2 0 1,0 0.6,6.5")
    val skipPrevious = glyph("esv_skip_prev", "M6,6v12", "M18,6l-8,6l8,6z")
    val skipNext = glyph("esv_skip_next", "M18,6v12", "M6,6l8,6l-8,6z")
    val volumeOn = glyph("esv_volume_on", "M4,9.5h3.5l4.5,-4v13l-4.5,-4H4z", "M15.5,9a4.5,4.5 0 0,1 0,6", "M18,6.5a8,8 0 0,1 0,11")
    val volumeOff = glyph("esv_volume_off", "M4,9.5h3.5l4.5,-4v13l-4.5,-4H4z", "M15.5,9.5l5,5", "M20.5,9.5l-5,5")
    val brightness = glyph("esv_brightness", circle(12f, 12f, 4f), "M12,3v2", "M12,19v2", "M3,12h2", "M19,12h2",
        "M5.6,5.6l1.5,1.5", "M16.9,16.9l1.5,1.5", "M18.4,5.6l-1.5,1.5", "M7.1,16.9l-1.5,1.5")
    val repeat = glyph("esv_repeat", "M17,4l3,3l-3,3", "M4,11V9a2,2 0 0,1 2,-2h14", "M7,20l-3,-3l3,-3", "M20,13v2a2,2 0 0,1 -2,2H4")
    val playOnce = glyph("esv_play_once", "M4,12h12", "M12,8l4,4l-4,4", "M20,7v10")
    val repeatOne = glyph("esv_repeat_one", "M17,3.5l3,3l-3,3", "M4,10.5V8.5a2,2 0 0,1 2,-2h14", "M7,20.5l-3,-3l3,-3", "M20,13.5v2a2,2 0 0,1 -2,2H4", "M12.3,9.5v5", "M10.7,10.8l1.6,-1.3")
    val repeatList = glyph("esv_repeat_list", "M17,3.5l3,3l-3,3", "M4,10.5V8.5a2,2 0 0,1 2,-2h14", "M7,20.5l-3,-3l3,-3", "M20,13.5v2a2,2 0 0,1 -2,2H4", "M9.5,10.5h5", "M9.5,13.5h5")
    val fullscreenEnter = glyph("esv_fullscreen_enter", "M4,9V5h4", "M16,5h4v4", "M20,15v4h-4", "M8,19H4v-4")
    val fullscreenExit = glyph("esv_fullscreen_exit", "M8,5v4H4", "M16,5v4h4", "M16,19v-4h4", "M8,19v-4H4")
    val rotateLandscape = glyph("esv_rotate_landscape", "M4,7a1,1 0 0,1 1,-1h11a1,1 0 0,1 1,1v10a1,1 0 0,1 -1,1H5a1,1 0 0,1 -1,-1z",
        "M19.5,9v6", "M21,12l-1.5,3l-1.5,-3")
    val aspectFit = glyph("esv_aspect_fit", "M3,6a1,1 0 0,1 1,-1h16a1,1 0 0,1 1,1v12a1,1 0 0,1 -1,1H4a1,1 0 0,1 -1,-1z",
        "M8,9h8v6H8z")
    val speed = glyph("esv_speed", circle(12f, 13f, 7.5f), "M12,13l3.5,-3.5", "M9,3.5h6")
    val unlock = glyph("esv_unlock", "M6,11h12a1,1 0 0,1 1,1v8a1,1 0 0,1 -1,1h-12a1,1 0 0,1 -1,-1v-8a1,1 0 0,1 1,-1z",
        "M8,11V8a4,4 0 0,1 7.6,-1.6", "M12,15v2")
    val crop = glyph("esv_crop", "M6,2v14a2,2 0 0,0 2,2h14", "M2,6h14a2,2 0 0,1 2,2v14")
    val scissors = glyph("esv_scissors", circle(6f, 6f, 3f), circle(6f, 18f, 3f), "M20,4L8.12,15.88", "M14.47,14.48L20,20", "M8.12,8.12L12,12")
}

/** Decorative unless a caller supplies a label; always tinted with the snapshot accent. */
@Composable
internal fun EsvBrandMark(size: Dp, modifier: Modifier = Modifier, contentDescription: String? = null) {
    Icon(EsvGlyphs.brand, contentDescription, modifier.size(size), tint = LocalEsvVisuals.current.colors.accent)
}
