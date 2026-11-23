package com.easysavevideo.app.save.storage

import com.easysavevideo.app.BuildConfig
import com.easysavevideo.app.media.transform.TransformerSourceObservation
import java.util.Collections
import java.util.UUID

/** Debug-only bounded values. No product decision reads this slot; it grants no authority. */
internal object OwnedDirectTechnicalDiagnostics {
    enum class Stage { PREFLIGHT_STARTED, CANDIDATE_ADMITTED, SOURCE_EOS_OBSERVED,
        RESOURCES_RELEASED, SEALED, UNVERIFIED_MAPPING_REJECTED }
    /**
     * B2 release diagnostics (manager 2026-11-07): a separate bounded event channel, so the Stage set (and
     * every check over Stage.entries) is unchanged. Enum values, codec component names and exception
     * simple-class / error-code names only: never a message, path, URL or media content.
     */
    enum class Event {
        TRANSFORMER_SESSION_STARTED, TRANSFORMER_SESSION_ENDED, TRANSFORMER_FAILED,
        TRANSFORMER_NATIVE_ERROR, FIRST_ORIGINAL_FAILURE,
        TRANSFORMER_RELEASE_CONFIRMED, TRANSFORMER_RELEASE_UNCONFIRMED,
        WORKER_FINISH_RELEASED, WORKER_FINISH_NOT_RELEASED, WORKER_CLEANUP_FAILED,
        CODEC_CREATED, CODEC_CREATE_FAILED, CODEC_RELEASED, CODEC_RELEASE_FAILED, CODEC_BACKSTOP_RELEASE,
    }
    enum class CodecRole { AUDIO_DECODER, VIDEO_DECODER, AUDIO_ENCODER, VIDEO_ENCODER }
    enum class FailureCategory { INPUT, OUTPUT, CHECKPOINT }
    enum class ThreadRole { CALLER, WORKER, CONTROL, PLAYBACK, NATIVE, OTHER }
    data class EventRecord(val event: Event, val role: CodecRole? = null, val codecName: String? = null,
        val failure: String? = null, val detail: String? = null)
    const val MAX_EVENTS = 32
    data class Snapshot(val stages: List<Stage>, val observation: TransformerSourceObservation?,
        val events: List<EventRecord> = emptyList(), val droppedEvents: Int = 0)
    private class Capture(val operationId: String, var mask: Int = 0,
        var observation: TransformerSourceObservation? = null, val events: MutableList<EventRecord> = mutableListOf(),
        var droppedEvents: Int = 0)
    private val lock = Any()
    private var active: Capture? = null

    /** Bounded technical token: [A-Za-z0-9._:x-] only, at most 64 characters; anything else is dropped. */
    internal fun token(value: String?): String? = value?.takeIf { it.isNotEmpty() }?.take(64)
        ?.takeIf { text -> text.all { it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' || it in "._:x-" } }

    /** Simple class name plus a closed code name (TransformerFailure / SaveFailure / ExportException) when present. */
    @androidx.annotation.OptIn(markerClass = [androidx.media3.common.util.UnstableApi::class])
    internal fun failureName(failure: Throwable?): String? {
        if (failure == null) return null
        val code = when (failure) {
            is com.easysavevideo.app.media.transform.TransformerFailure -> failure.code.name
            is com.easysavevideo.save.SaveFailure -> failure.code.name
            is androidx.media3.transformer.ExportException -> failure.errorCodeName
            else -> null
        }
        return token(failure.javaClass.simpleName + (code?.let { ":$it" } ?: ""))
    }

    /** Event for this operation's capture only; a foreign or absent capture is ignored. */
    fun event(operationId: String, event: Event, role: CodecRole? = null, codecName: String? = null,
        failure: Throwable? = null, detail: String? = null) = append(operationId, event, role, codecName, failure, detail)

    /**
     * Event from a layer that has no operation identity (codec factory, shared session runner). It lands only
     * in the single active debug capture; with none active, or in release, it is a no-op.
     */
    fun activeEvent(event: Event, role: CodecRole? = null, codecName: String? = null,
        failure: Throwable? = null, detail: String? = null) = append(null, event, role, codecName, failure, detail)

    /** No callbacks, IO, native calls, owner locks or unbounded history; never throws to the caller. */
    private fun append(operationId: String?, event: Event, role: CodecRole?, codecName: String?,
        failure: Throwable?, detail: String?) {
        if (!BuildConfig.DEBUG) return
        try {
            val record = EventRecord(event, role, token(codecName), failureName(failure), token(detail))
            synchronized(lock) {
                val current = active ?: return
                if (operationId != null && current.operationId != operationId) return
                if (current.events.size < MAX_EVENTS) current.events += record else current.droppedEvents++
            }
        } catch (_: Throwable) {
            // Diagnostic loss may fail the test; it must never affect the run or its cleanup.
        }
    }

    /** Only the test caller can fail here. Keys are generated afresh, never caller-reused. */
    fun begin(): String = synchronized(lock) {
        check(BuildConfig.DEBUG && active == null)
        val key = "opus-${UUID.randomUUID()}"
        active = Capture(key)
        key
    }

    /** No callbacks, IO, native calls, owner locks, live objects or unbounded history. */
    fun record(operationId: String, stage: Stage, observation: TransformerSourceObservation? = null) {
        if (!BuildConfig.DEBUG) return
        try {
            synchronized(lock) {
                val current = active ?: return
                if (current.operationId != operationId) return
                val copied = observation?.let { TransformerSourceObservation(it.video.copy(), it.audio?.copy()) }
                if (copied != null) current.observation = copied
                current.mask = current.mask or (1 shl stage.ordinal)
            }
        } catch (_: Throwable) {
            // Diagnostic loss may fail the test; it must never affect the run or its cleanup.
        }
    }

    /** Snapshot and clear are one short critical section; late/foreign writes are ignored. */
    fun end(operationId: String): Snapshot = synchronized(lock) {
        check(BuildConfig.DEBUG)
        val current = requireNotNull(active)
        check(current.operationId == operationId)
        active = null
        Snapshot(Collections.unmodifiableList(Stage.entries.filter { current.mask and (1 shl it.ordinal) != 0 }),
            current.observation?.let { TransformerSourceObservation(it.video.copy(), it.audio?.copy()) },
            Collections.unmodifiableList(current.events.toList()), current.droppedEvents)
    }
}

internal typealias DirectDiagnosticFailureCategory = OwnedDirectTechnicalDiagnostics.FailureCategory
internal typealias DirectDiagnosticThreadRole = OwnedDirectTechnicalDiagnostics.ThreadRole
