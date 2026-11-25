package com.easysavevideo.app.ui

import androidx.annotation.StringRes
import com.easysavevideo.app.R
import com.easysavevideo.discovery.PendingCandidateReason

/** Maps pending candidate holdback/rejection reasons to localized non-sensitive UI labels. */
@StringRes
internal fun pendingCandidateReasonLabel(reason: PendingCandidateReason): Int = when (reason) {
    PendingCandidateReason.UNVERIFIED_BUDGET_EXHAUSTED -> R.string.discovery_pending_reason_budget_exhausted
    PendingCandidateReason.NO_STATIC_EVIDENCE -> R.string.discovery_pending_reason_no_static_evidence
    PendingCandidateReason.ROOT_REDIRECT_COLLAPSE -> R.string.discovery_pending_reason_root_redirect_collapse
    PendingCandidateReason.KEYWORD_DRIFT_ZERO_HIT -> R.string.discovery_pending_reason_keyword_drift
    PendingCandidateReason.VERIFICATION_FAILED -> R.string.discovery_pending_reason_verification_failed
}

/** Highlights P2-DEC-03 drift and redirect-collapse rejections with the semantic warning/error tone. */
internal fun pendingCandidateReasonIsWarning(reason: PendingCandidateReason): Boolean = when (reason) {
    PendingCandidateReason.ROOT_REDIRECT_COLLAPSE,
    PendingCandidateReason.KEYWORD_DRIFT_ZERO_HIT -> true
    PendingCandidateReason.UNVERIFIED_BUDGET_EXHAUSTED,
    PendingCandidateReason.NO_STATIC_EVIDENCE,
    PendingCandidateReason.VERIFICATION_FAILED -> false
}

/** Normalizes positive reported millisecond duration into (hours, minutes, seconds) >= 1s for safe display. */
internal fun pendingReportedDurationParts(reportedDurationMs: Long?): Triple<Long, Long, Long>? {
    if (reportedDurationMs == null || reportedDurationMs <= 0L) return null
    val totalSeconds = (reportedDurationMs / 1000L).coerceAtLeast(1L)
    val hours = totalSeconds / 3600L
    val minutes = (totalSeconds % 3600L) / 60L
    val seconds = totalSeconds % 60L
    return Triple(hours, minutes, seconds)
}
