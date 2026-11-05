package com.easysavevideo.app.editor.ui

import com.easysavevideo.library.MediaReadRef

/**
 * PPT 17 tablet editor: preview over the segment strip on the start side, inspector on the end side.
 * Expanded only when the preview column keeps >= 480dp and the inspector 360dp (both scaled with text).
 */
internal data class EditorPanelLayout(val expanded: Boolean, val inspectorWidthDp: Float)

internal fun editorPanelLayout(widthDp: Float, heightDp: Float, fontScale: Float, gapDp: Float): EditorPanelLayout {
    if (!widthDp.isFinite() || !heightDp.isFinite() || !fontScale.isFinite() || !gapDp.isFinite() ||
        widthDp <= 0 || heightDp <= 0 || fontScale <= 0 || gapDp < 0) return EditorPanelLayout(false, 0f)
    val scale = fontScale.coerceAtLeast(1f)
    val inspector = 360f * scale
    val expanded = widthDp >= inspector + 480f * scale + gapDp && heightDp >= 480f * scale
    return EditorPanelLayout(expanded, if (expanded) inspector else 0f)
}

/** Explicit request only, never a default selected item or provisional output. */
internal fun editorActivePreview(state: EditorViewState, requested: MediaReadRef?): MediaReadRef? {
    if (requested == null || !state.foreground || state.busy || state.phase == EditorPhase.BLOCKED) return null
    if (requested == editorPublishedReference(state)) return requested
    val selected = state.draft.selectedSegment ?: return null
    return requested.takeIf { it == selected.reference && it in state.displayGeometries }
}
