package com.easysavevideo.discovery

import java.net.URI

/** Pending cards are deliberately a different type from a verified VideoSearchResult. */
data class PendingVideoCandidate(
    val candidateId: String,
    val canonicalPageUrl: String,
    val sourceReported: SourceReportedCandidateMetadata?,
    val provenance: Set<String>,
    val verification: VerificationSummary? = null,
    val verificationActive: Boolean = false,
    val reason: PendingCandidateReason? = null,
    val cue: PendingCandidateCue = PendingCandidateCue(),
) { override fun toString(): String = "PendingVideoCandidate([redacted])" }

object PendingCandidatePolicy {
    fun normalize(candidate: CandidateUrl, providerId: String, filters: SearchFilters): PendingVideoCandidate? =
        normalize(candidate, providerId, filters, "", null, null)

    fun normalize(
        candidate: CandidateUrl,
        providerId: String,
        filters: SearchFilters,
        query: String,
        reason: PendingCandidateReason? = null,
        verification: VerificationSummary? = null,
    ): PendingVideoCandidate? {
        requireId(providerId)
        // Unvalidated duration is unknown for actual video filtering, even if the source reports one.
        if (!filters.includeUnknownDuration || filters.sourceNamespaces.isNotEmpty() &&
            filters.sourceNamespaces.none { it.equals(providerId, ignoreCase = true) }) return null
        val url = ResultNormalizer.canonicalUrl(candidate.pageUrl) ?: return null
        if (url.length > 4096) return null
        val metadata = candidate.sourceReported?.let {
            if ((it.title?.length ?: 0) > 512 || (it.sourceName?.length ?: 0) > 128 ||
                (it.description?.length ?: 0) > 4096 ||
                listOfNotNull(it.title, it.sourceName, it.description).any { text -> !isWellFormedUnicode(text) } ||
                it.reportedDurationMs?.let { duration -> duration <= 0 } == true ||
                it.reportedPublishedAtEpochMillis?.let { date -> date < 0 } == true) return null
            val safeThumbnail = it.reportedThumbnailUrl?.let(::safeHttpsUrl)
            val safeEngines = it.reportedEngines
                .asSequence()
                .filter(::isWellFormedUnicode)
                .mapNotNull { engine -> clean(engine)?.takeIf { text -> text.length <= 64 } }
                .take(16)
                .toSet()
            it.copy(
                title = clean(it.title),
                sourceName = clean(it.sourceName),
                description = clean(it.description),
                reportedThumbnailUrl = safeThumbnail,
                reportedEngines = safeEngines,
            )
        }
        val cue = CandidateRelevanceScorer.scoreMetadata(url, metadata, query).cue
        return PendingVideoCandidate(
            candidateId = digest(framed("candidate-url-v1", url)),
            canonicalPageUrl = url,
            sourceReported = metadata,
            provenance = setOf(providerId),
            verification = verification,
            reason = reason,
            cue = cue,
        )
    }
    private fun safeHttpsUrl(value: String): String? {
        if (value.length > 4096 || !isWellFormedUnicode(value)) return null
        val canonical = ResultNormalizer.canonicalUrl(value) ?: return null
        val uri = try { URI(canonical) } catch (_: Exception) { return null }
        if (!uri.scheme.equals("https", ignoreCase = true)) return null
        return canonical.takeIf { it.length <= 4096 }
    }
    private fun clean(value: String?): String? = value?.filter {
        !it.isISOControl() && Character.getType(it) != Character.FORMAT.toInt()
    }?.trim()?.takeIf(String::isNotEmpty)
}

/** Ephemeral and bounded. It never writes Seen facts, verified pages, media, or persisted metadata. */
internal class PendingCandidatePool(private val capacity: Int) {
    private val values = linkedMapOf<String, PendingVideoCandidate>()
    init { require(capacity in 1..500) }
    val size: Int get() = values.size
    fun snapshot(): List<PendingVideoCandidate> = snapshot("")
    fun snapshot(query: String): List<PendingVideoCandidate> =
        CandidateRelevanceScorer.sortPending(
            values.values.map { it.copy(provenance = it.provenance.toSet()) },
            query,
        )
    fun add(candidates: List<PendingVideoCandidate>, confirmedUrls: Set<String>,
            confirmedIdentityAliases: Set<String> = emptySet()): Int {
        var added = 0
        // A merged confirmed result retains one page URL, but may retain several exact
        // URL identities. Suppress only exact url-v1 aliases, never source-reported IDs.
        fun confirmed(candidate: PendingVideoCandidate) = candidate.canonicalPageUrl in confirmedUrls ||
            digest(framed("url-v1", candidate.canonicalPageUrl)) in confirmedIdentityAliases
        values.entries.removeAll { confirmed(it.value) }
        for (candidate in candidates) {
            if (confirmed(candidate)) continue
            val old = values[candidate.candidateId]
            if (old != null) {
                // Keep the first report; merging a report never upgrades its evidence level.
                val mergedMeta = mergeReportedMetadata(old.sourceReported, candidate.sourceReported)
                values[candidate.candidateId] = old.copy(
                    sourceReported = mergedMeta,
                    provenance = (old.provenance + candidate.provenance).take(32).toSet(),
                    verification = candidate.verification ?: old.verification,
                    reason = candidate.reason ?: old.reason,
                    cue = CandidateRelevanceScorer.mergeCue(old.cue, candidate.cue),
                )
            } else if (values.size < capacity) {
                values[candidate.candidateId] = candidate.copy(provenance = candidate.provenance.toSet()); added++
            }
        }
        return added
    }
    private fun mergeReportedMetadata(
        old: SourceReportedCandidateMetadata?,
        incoming: SourceReportedCandidateMetadata?,
    ): SourceReportedCandidateMetadata? {
        if (old == null) return incoming
        if (incoming == null) return old
        return old.copy(
            reportedDurationMs = old.reportedDurationMs ?: incoming.reportedDurationMs,
            reportedThumbnailUrl = old.reportedThumbnailUrl ?: incoming.reportedThumbnailUrl,
            reportedEngines = (old.reportedEngines + incoming.reportedEngines).take(16).toSet(),
        )
    }
    fun mark(id: String, active: Boolean, summary: VerificationSummary? = null) {
        values[id]?.let {
            values[id] = it.copy(
                verificationActive = active,
                verification = summary ?: it.verification,
                reason = summary?.reason ?: it.reason,
            )
        }
    }
    fun removeProvider(id: String?) {
        if (id == null) { clear(); return }
        values.entries.removeAll { id in it.value.provenance }
    }
    fun clear() = values.clear()
}
