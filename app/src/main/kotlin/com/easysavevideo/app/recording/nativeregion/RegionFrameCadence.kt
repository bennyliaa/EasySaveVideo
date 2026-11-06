package com.easysavevideo.app.recording.nativeregion

import com.easysavevideo.recording.RecordingError
import com.easysavevideo.recording.RecordingFailure

/**
 * Fixed-cadence output clock for region capture. Each tick k of a segment is presented at exactly
 * start + k / frameRate, so the encoded track is constant frame rate. The caller draws the newest
 * latched source frame at each tick; a static screen repeats its unchanged pixels at the true tick
 * time instead of leaving a gap. Ticks are never in the future, and a stalled loop may only catch
 * up within [MAX_LAG_NS]; beyond that the session fails as DEVICE_TOO_SLOW, never a backlog or gap.
 */
internal class RegionFrameCadence(private val frameRate: Int) {
    init { require(frameRate in 15..60) }
    private var startNs: Long? = null
    private var index = 0L

    /** A new segment (or a pause) starts a new grid; ticks never span a segment boundary. */
    fun reset() { startNs = null; index = 0 }

    /** The presentation time owed at [nowNs], or null when the next tick is still in the future. */
    fun due(nowNs: Long, firstTickNs: Long): Long? {
        val start = startNs ?: run {
            if (firstTickNs <= 0 || firstTickNs > nowNs) return null
            startNs = firstTickNs; index = 0; firstTickNs
        }
        val pts = start + index * 1_000_000_000L / frameRate
        if (pts > nowNs) return null
        if (nowNs - pts > MAX_LAG_NS) throw RecordingFailure(RecordingError.DEVICE_TOO_SLOW)
        return pts
    }

    /** Called only after the tick returned by [due] was actually presented to the encoder. */
    fun presented() { index++ }

    companion object {
        const val MAX_LAG_NS = 1_000_000_000L
        /** Catch-up is bounded per loop turn so control and drain work keep running. */
        const val MAX_TICKS_PER_PUMP = 4
        /** Gap between catch-up presentations within one loop turn, so the encoder acquires each. */
        const val CATCH_UP_SPACING_MS = 2L
    }
}
