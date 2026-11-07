package com.easysavevideo.app.editor.ui

import com.easysavevideo.app.R

import com.easysavevideo.library.MediaItem
import com.easysavevideo.library.MediaLifecycle
import com.easysavevideo.library.MediaReadRef
import com.easysavevideo.library.edit.EditCompression
import com.easysavevideo.library.edit.EditError
import com.easysavevideo.library.edit.EditFailure
import com.easysavevideo.library.edit.EditGeometry
import com.easysavevideo.library.edit.EditLimits
import com.easysavevideo.library.edit.EditRequest
import com.easysavevideo.library.edit.EditSegment
import com.easysavevideo.library.edit.NormalizedCrop
import java.util.Collections
import kotlin.math.abs

/** Catalog snapshot and exact read authority travel together; no path or mutable selection escapes. */
data class EditorSegment(
    val id: Long,
    val item: MediaItem,
    val startSeconds: String = "0",
    val endSeconds: String = item.durationMillis?.takeIf { it <= EditLimits.MAX_SOURCE_DURATION_US / 1_000 }
        ?.let { editorSeconds(it * 1_000) } ?: "",
    val crop: NormalizedCrop = NormalizedCrop.FULL,
) {
    init { require(id > 0); require(item.lifecycle == MediaLifecycle.READY) }
    val reference: MediaReadRef = item.readRef()
    override fun toString() = "EditorSegment(id=$id, [redacted])"
}

/** Defensive snapshot rather than a read-only view of a caller's mutable collection. */
class EditorDraft(
    segments: List<EditorSegment> = emptyList(),
    val compression: EditCompression = EditCompression.ORIGINAL_QUALITY,
    val selectedSegmentId: Long? = segments.firstOrNull()?.id,
    val nextSegmentId: Long = (segments.maxOfOrNull { it.id } ?: 0L) + 1L,
) {
    val segments: List<EditorSegment> = Collections.unmodifiableList(ArrayList(segments))
    init {
        require(segments.size <= EditLimits.MAX_SEGMENTS)
        require(segments.map { it.id }.distinct().size == segments.size)
        require(nextSegmentId > (segments.maxOfOrNull { it.id } ?: 0L))
        require(selectedSegmentId == null || segments.any { it.id == selectedSegmentId })
    }
    val selectedSegment: EditorSegment? get() = segments.firstOrNull { it.id == selectedSegmentId }
    fun copy(
        segments: List<EditorSegment> = this.segments,
        compression: EditCompression = this.compression,
        selectedSegmentId: Long? = this.selectedSegmentId,
        nextSegmentId: Long = this.nextSegmentId,
    ) = EditorDraft(segments, compression, selectedSegmentId, nextSegmentId)
    fun toEditRequest(operationId: String): EditRequest {
        if (editorDraftError(this) != null) throw EditFailure(EditError.INVALID_REQUEST)
        return EditRequest(operationId, segments.map {
            EditSegment(it.reference, requireNotNull(parseEditorSeconds(it.startSeconds)),
                requireNotNull(parseEditorSeconds(it.endSeconds)), it.crop)
        }, compression)
    }
    override fun toString() = "EditorDraft(segments=${segments.size}, compression=$compression, [redacted])"
}

/** Dimensions already transformed into display orientation by a verified source probe. */
data class EditorDisplayGeometry(val width: Int, val height: Int, val durationUs: Long) {
    init { require(width > 0 && height > 0 && durationUs > 0) }
}

/** Exact requested and frame-aligned processing ranges, retained for user comparison. */
data class EditorExecutionRange(
    val requestedStartUs: Long, val requestedEndUs: Long,
    val executionStartUs: Long, val executionEndUs: Long, val frameCount: Int,
) {
    init {
        require(requestedStartUs >= 0 && requestedEndUs > requestedStartUs)
        require(executionStartUs >= requestedStartUs && executionEndUs <= requestedEndUs && executionEndUs > executionStartUs)
        require(frameCount >= 3)
    }
    val durationUs: Long get() = executionEndUs - executionStartUs
}

enum class EditorPhase {
    IDLE, PROBING, PREPARING, PROCESSING, VERIFYING, PUBLISHING, CANCELLING,
    WAITING_NATIVE_RELEASE, BLOCKED, SUCCEEDED, FAILED, CANCELLED,
}

/** Presentation only; no cancellation, operation or navigation authority. */
enum class EditorStopFeedback { REQUESTED, CHECKING_RESULT, WAITING_FOR_RELEASE }

/** The runtime owns lifecycle, source probes, feature checks, native ownership, and publication. */
class EditorViewState(
    val draft: EditorDraft = EditorDraft(),
    availableItems: List<MediaItem> = emptyList(),
    val foreground: Boolean = true,
    val phase: EditorPhase = EditorPhase.IDLE,
    displayGeometries: Map<MediaReadRef, EditorDisplayGeometry> = emptyMap(),
    val notice: String? = null,
    val completedReference: MediaReadRef? = null,
    /** Increment once when the matching submit attempt ends admission, including rejection/cancel. */
    val submissionRevision: Long = 0,
    executionRanges: List<EditorExecutionRange> = emptyList(),
    val draftRestoration: EditorDraftRestoration = EditorDraftRestoration.NONE,
    /** Runtime-owned admission latch survives destination dialogs and composition recreation. */
    val submissionPending: Boolean = false,
    val stopFeedback: EditorStopFeedback? = null,
) {
    val availableItems: List<MediaItem> = Collections.unmodifiableList(ArrayList(availableItems.take(100)))
    val displayGeometries: Map<MediaReadRef, EditorDisplayGeometry> =
        Collections.unmodifiableMap(HashMap(displayGeometries))
    val executionRanges: List<EditorExecutionRange> = Collections.unmodifiableList(ArrayList(executionRanges.take(EditLimits.MAX_SEGMENTS)))
    val busy: Boolean get() = phase in setOf(EditorPhase.PROBING, EditorPhase.PREPARING, EditorPhase.PROCESSING,
        EditorPhase.VERIFYING, EditorPhase.PUBLISHING, EditorPhase.CANCELLING, EditorPhase.WAITING_NATIVE_RELEASE)
    val editable: Boolean get() = foreground && !busy && phase != EditorPhase.BLOCKED && !submissionPending
    fun copy(
        draft: EditorDraft = this.draft,
        availableItems: List<MediaItem> = this.availableItems,
        foreground: Boolean = this.foreground,
        phase: EditorPhase = this.phase,
        displayGeometries: Map<MediaReadRef, EditorDisplayGeometry> = this.displayGeometries,
        notice: String? = this.notice,
        completedReference: MediaReadRef? = this.completedReference,
        submissionRevision: Long = this.submissionRevision,
        executionRanges: List<EditorExecutionRange> = this.executionRanges,
        draftRestoration: EditorDraftRestoration = this.draftRestoration,
        submissionPending: Boolean = this.submissionPending,
        stopFeedback: EditorStopFeedback? = this.stopFeedback.takeIf { phase == this.phase },
    ) = EditorViewState(draft, availableItems, foreground, phase, displayGeometries, notice,
        completedReference, submissionRevision, executionRanges, draftRestoration, submissionPending, stopFeedback)
    override fun toString() = "EditorViewState(phase=$phase, [redacted])"
}

fun addEditorSegment(draft: EditorDraft, item: MediaItem): EditorDraft {
    if (draft.segments.size >= EditLimits.MAX_SEGMENTS || editorSourceError(item) != null) return draft
    val segment = EditorSegment(draft.nextSegmentId, item)
    return draft.copy(segments = draft.segments + segment, selectedSegmentId = segment.id,
        nextSegmentId = segment.id + 1)
}

fun removeEditorSegment(draft: EditorDraft, id: Long): EditorDraft {
    val index = draft.segments.indexOfFirst { it.id == id }
    if (index < 0) return draft
    val remaining = draft.segments.filterNot { it.id == id }
    val selected = if (draft.selectedSegmentId == id) remaining.getOrNull(index.coerceAtMost(remaining.lastIndex))?.id
        else draft.selectedSegmentId
    return draft.copy(segments = remaining, selectedSegmentId = selected)
}

fun moveEditorSegment(draft: EditorDraft, id: Long, direction: Int): EditorDraft {
    if (direction != -1 && direction != 1) return draft
    val from = draft.segments.indexOfFirst { it.id == id }
    val to = from + direction
    if (from < 0 || to !in draft.segments.indices) return draft
    val items = draft.segments.toMutableList()
    Collections.swap(items, from, to)
    return draft.copy(segments = items)
}

fun updateEditorSegment(draft: EditorDraft, id: Long, transform: (EditorSegment) -> EditorSegment): EditorDraft =
    draft.copy(segments = draft.segments.map { if (it.id == id) transform(it) else it })

/** Decimal seconds, up to microseconds. Scientific notation, negative values and overflow are rejected. */
fun parseEditorSeconds(text: String): Long? {
    if (!text.matches(Regex("[0-9]{1,4}(?:\\.[0-9]{1,6})?"))) return null
    val pieces = text.split('.')
    val seconds = pieces[0].toLongOrNull() ?: return null
    val micros = pieces.getOrNull(1)?.padEnd(6, '0')?.toLongOrNull() ?: 0
    val result = seconds * 1_000_000 + micros
    return result.takeIf { it <= EditLimits.MAX_SOURCE_DURATION_US }
}

fun editorSeconds(microseconds: Long): String {
    if (microseconds < 0) return ""
    val fraction = (microseconds % 1_000_000).toString().padStart(6, '0').trimEnd('0')
    return (microseconds / 1_000_000).toString() + if (fraction.isEmpty()) "" else ".$fraction"
}

/**
 * A finite validation message: a string resource, its arguments and an optional nested message
 * (for "Segment N: <reason>"). Rendered in the UI language by [editorMessageText]; no copy here.
 */
class EditorMessage(val resource: Int, val arguments: List<Any> = emptyList(), val inner: EditorMessage? = null) {
    override fun toString() = "EditorMessage([redacted])"
}

@androidx.compose.runtime.Composable
fun editorMessageText(message: EditorMessage): String {
    val arguments = message.arguments + listOfNotNull(message.inner?.let { editorMessageText(it) })
    return androidx.compose.ui.res.stringResource(message.resource, *arguments.toTypedArray())
}

fun editorSourceError(item: MediaItem): EditorMessage? {
    val durationMillis = item.durationMillis
    return when {
        item.lifecycle != MediaLifecycle.READY -> EditorMessage(R.string.edit7_src_unreadable)
        item.sizeBytes !in 1..EditLimits.MAX_SOURCE_BYTES -> EditorMessage(R.string.edit7_src_too_large)
        durationMillis != null && durationMillis > EditLimits.MAX_SOURCE_DURATION_US / 1_000 -> EditorMessage(R.string.edit7_src_too_long)
        durationMillis != null && durationMillis < EditLimits.MIN_SEGMENT_DURATION_US / 1_000 -> EditorMessage(R.string.edit7_src_too_short)
        else -> null
    }
}

fun editorSegmentError(segment: EditorSegment, geometry: EditorDisplayGeometry? = null): EditorMessage? {
    editorSourceError(segment.item)?.let { return it }
    val start = parseEditorSeconds(segment.startSeconds) ?: return EditorMessage(R.string.edit7_seg_start_invalid)
    val end = parseEditorSeconds(segment.endSeconds) ?: return EditorMessage(R.string.edit7_seg_end_invalid)
    if (end <= start || end - start < EditLimits.MIN_SEGMENT_DURATION_US) return EditorMessage(R.string.edit7_seg_order)
    val duration = geometry?.durationUs ?: segment.item.durationMillis?.let { it * 1_000 }
    if (duration != null && end > duration) return EditorMessage(R.string.edit7_seg_past_end, listOf(editorSeconds(duration)))
    if (geometry != null) editorCropError(segment.crop, geometry)?.let { return it }
    return null
}

fun editorCropError(crop: NormalizedCrop, geometry: EditorDisplayGeometry): EditorMessage? = try {
    EditGeometry.displayCrop(crop, geometry.width, geometry.height, 0)
    null
} catch (_: EditFailure) {
    EditorMessage(R.string.edit7_crop_invalid)
}

fun editorDraftError(draft: EditorDraft, geometries: Map<MediaReadRef, EditorDisplayGeometry> = emptyMap()): EditorMessage? {
    if (draft.segments.isEmpty()) return EditorMessage(R.string.edit7_draft_empty)
    draft.segments.forEachIndexed { index, segment ->
        editorSegmentError(segment, geometries[segment.reference])?.let { return EditorMessage(R.string.edit7_draft_segment, listOf(index + 1), it) }
    }
    if (draft.segments.sumOf { requireNotNull(parseEditorSeconds(it.endSeconds)) - requireNotNull(parseEditorSeconds(it.startSeconds)) }
        > EditLimits.MAX_OUTPUT_DURATION_US) return EditorMessage(R.string.edit7_draft_too_long)
    if (draft.segments.distinctBy { it.reference }.sumOf { it.item.sizeBytes } > EditLimits.MAX_TOTAL_SOURCE_BYTES)
        return EditorMessage(R.string.edit7_draft_too_big)
    return null
}

/** Per-composition click latch. The runtime must also synchronously reject duplicate admission. */
internal class EditorSubmitGuard {
    private var submittedRevision: Long? = null
    fun isPending(revision: Long): Boolean = submittedRevision == revision
    fun trySubmit(revision: Long, enabled: Boolean): Boolean {
        if (!enabled || submittedRevision == revision) return false
        submittedRevision = revision
        return true
    }
}

enum class EditorCropHandle { MOVE, LEFT, TOP, RIGHT, BOTTOM, TOP_LEFT, TOP_RIGHT, BOTTOM_LEFT, BOTTOM_RIGHT }

/** Hit coordinates are normalized within the actual display-content rectangle, excluding letterbox bars. */
fun editorCropHit(crop: NormalizedCrop, x: Double, y: Double, slopX: Double, slopY: Double): EditorCropHandle? {
    if (!x.isFinite() || !y.isFinite() || x !in 0.0..1.0 || y !in 0.0..1.0 ||
        !slopX.isFinite() || !slopY.isFinite() || slopX <= 0.0 || slopY <= 0.0) return null
    val handles = listOf(
        Triple(EditorCropHandle.TOP_LEFT, crop.left, crop.top), Triple(EditorCropHandle.TOP_RIGHT, crop.right, crop.top),
        Triple(EditorCropHandle.BOTTOM_LEFT, crop.left, crop.bottom), Triple(EditorCropHandle.BOTTOM_RIGHT, crop.right, crop.bottom),
        Triple(EditorCropHandle.LEFT, crop.left, (crop.top + crop.bottom) / 2),
        Triple(EditorCropHandle.TOP, (crop.left + crop.right) / 2, crop.top),
        Triple(EditorCropHandle.RIGHT, crop.right, (crop.top + crop.bottom) / 2),
        Triple(EditorCropHandle.BOTTOM, (crop.left + crop.right) / 2, crop.bottom),
    )
    val close = handles.filter { abs(x - it.second) <= slopX && abs(y - it.third) <= slopY }
        .minByOrNull { val dx = (x - it.second) / slopX; val dy = (y - it.third) / slopY; dx * dx + dy * dy }
    if (close != null) return close.first
    return EditorCropHandle.MOVE.takeIf { x in crop.left..crop.right && y in crop.top..crop.bottom }
}

fun dragEditorCrop(crop: NormalizedCrop, handle: EditorCropHandle, dx: Double, dy: Double): NormalizedCrop {
    if (!dx.isFinite() || !dy.isFinite()) return crop
    val minimum = 0.02
    if (handle == EditorCropHandle.MOVE) {
        val x = dx.coerceIn(-crop.left, 1.0 - crop.right)
        val y = dy.coerceIn(-crop.top, 1.0 - crop.bottom)
        return NormalizedCrop((crop.left + x).coerceIn(0.0, 1.0), (crop.top + y).coerceIn(0.0, 1.0),
            (crop.right + x).coerceIn(0.0, 1.0), (crop.bottom + y).coerceIn(0.0, 1.0))
    }
    val left = if (handle in setOf(EditorCropHandle.LEFT, EditorCropHandle.TOP_LEFT, EditorCropHandle.BOTTOM_LEFT))
        (crop.left + dx).coerceIn(0.0, (crop.right - minimum).coerceAtLeast(0.0)) else crop.left
    val right = if (handle in setOf(EditorCropHandle.RIGHT, EditorCropHandle.TOP_RIGHT, EditorCropHandle.BOTTOM_RIGHT))
        (crop.right + dx).coerceIn((left + minimum).coerceAtMost(1.0), 1.0) else crop.right
    val top = if (handle in setOf(EditorCropHandle.TOP, EditorCropHandle.TOP_LEFT, EditorCropHandle.TOP_RIGHT))
        (crop.top + dy).coerceIn(0.0, (crop.bottom - minimum).coerceAtLeast(0.0)) else crop.top
    val bottom = if (handle in setOf(EditorCropHandle.BOTTOM, EditorCropHandle.BOTTOM_LEFT, EditorCropHandle.BOTTOM_RIGHT))
        (crop.bottom + dy).coerceIn((top + minimum).coerceAtMost(1.0), 1.0) else crop.bottom
    return NormalizedCrop(left, top, right, bottom)
}
