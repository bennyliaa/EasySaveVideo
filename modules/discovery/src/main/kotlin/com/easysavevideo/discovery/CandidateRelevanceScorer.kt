package com.easysavevideo.discovery

import java.net.URI
import java.util.Locale

data class CandidateScore(
    val preScore: Int,
    val bucket: Int,
    val cue: PendingCandidateCue,
)

/** Generic, domain-agnostic candidate scoring, triage, metadata fusion, and post-verification grounding. */
object CandidateRelevanceScorer {
    private const val RELEVANCE_BUCKET_WIDTH = 40
    private const val MAX_DURATION_MS = 365L * 86_400_000L

    private val POSITIVE_VIDEO_SEGMENTS = setOf(
        "watch", "video", "videos", "clip", "clips", "media", "embed", "player",
    )
    private val POSITIVE_MEDIA_EXTENSIONS = setOf(".mp4", ".m3u8", ".webm")
    private val NEGATIVE_PAGE_SEGMENTS = setOf(
        "search", "tag", "tags", "category", "categories", "user", "users",
        "author", "authors", "login", "signin", "sign-in", "log-in",
        "register", "signup", "about", "wiki", "help", "faq", "terms",
        "privacy", "contact", "profile",
    )
    private val NEGATIVE_ASSET_EXTENSIONS = setOf(
        ".pdf", ".jpg", ".jpeg", ".png", ".gif", ".webp", ".svg", ".doc", ".docx", ".zip",
    )
    private val COLLAPSE_LANDING_PATHS = setOf(
        "/home", "/home.html", "/home.htm", "/home.php",
        "/index", "/index.html", "/index.htm", "/index.php",
        "/default", "/default.html", "/main",
        "/login", "/signin", "/sign-in", "/log-in", "/auth",
        "/account/login", "/user/login",
        "/welcome", "/404", "/not-found", "/error",
    )
    private val VIDEO_QUERY_KEYS = setOf(
        "v", "id", "vid", "video", "clip", "watch", "p", "episode", "play",
    )
    private val GENERIC_PLACEHOLDER_TITLES = setOf(
        "video", "watch", "player", "video player", "embed", "embedded video",
        "untitled", "untitled video", "clip", "media", "index", "home",
        "loading", "loading...", "play", "stream", "live",
        "视频", "播放", "播放器", "无标题", "未知标题", "未知", "加载中", "首页",
    )

    fun scoreCandidate(candidate: CandidateUrl, query: String): CandidateScore =
        scoreMetadata(candidate.pageUrl, candidate.sourceReported, query)

    fun scoreMetadata(
        pageUrl: String,
        metadata: SourceReportedCandidateMetadata?,
        query: String,
    ): CandidateScore {
        val terms = if (query.isNotBlank()) QueryRelevanceMatcher.parseQueryTerms(query) else null
        val keywordScore = if (terms == null) 0 else {
            QueryRelevanceMatcher.scoreTitle(metadata?.title, terms) +
                QueryRelevanceMatcher.scoreDescription(metadata?.description, terms) +
                QueryRelevanceMatcher.scoreUrlSlug(pageUrl, terms)
        }
        val keywordMatched = terms != null &&
            QueryRelevanceMatcher.countKeywordHits(metadata?.title, metadata?.description, pageUrl, terms) > 0

        val hasDurationHint = metadata?.reportedDurationMs?.let { it in 1L..MAX_DURATION_MS } == true
        val hasThumbnailHint = metadata?.reportedThumbnailUrl?.let(::safeHttpsUrl) != null

        var videoLikelihood = 0
        if (hasDurationHint) videoLikelihood += 45
        if (hasThumbnailHint) videoLikelihood += 25

        val uri = safeUri(pageUrl)
        val path = uri?.rawPath.orEmpty().lowercase(Locale.ROOT)
        val rawQuery = uri?.rawQuery
        val segments = path.split('/').filter { it.isNotEmpty() }

        val hasDirectMediaExt = POSITIVE_MEDIA_EXTENSIONS.any { path.endsWith(it) }
        val hasVideoPathSegment = segments.any { it in POSITIVE_VIDEO_SEGMENTS }
        val hasVideoUrlHint = hasDirectMediaExt || hasVideoPathSegment

        if (hasDirectMediaExt) videoLikelihood += 75
        else if (hasVideoPathSegment) videoLikelihood += 55

        if (NEGATIVE_ASSET_EXTENSIONS.any { path.endsWith(it) }) videoLikelihood -= 140
        if (segments.any { it in NEGATIVE_PAGE_SEGMENTS }) videoLikelihood -= 120
        if (segments.isEmpty() && rawQuery.isNullOrBlank()) videoLikelihood -= 40

        val preScore = keywordScore + videoLikelihood
        val bucket = Math.floorDiv(preScore, RELEVANCE_BUCKET_WIDTH)
        val cue = PendingCandidateCue(
            keywordMatched = keywordMatched,
            hasDurationHint = hasDurationHint,
            hasThumbnailHint = hasThumbnailHint,
            hasVideoUrlHint = hasVideoUrlHint,
            relevanceScore = preScore,
        )
        return CandidateScore(preScore = preScore, bucket = bucket, cue = cue)
    }

    /** Deterministic pre-validation ordering: highest bucket/score first with bucket-local source diversity and FIFO ties. */
    fun orderForValidation(candidates: List<CandidateUrl>, query: String): List<CandidateUrl> {
        if (candidates.size <= 1) return candidates
        data class Entry(
            val candidate: CandidateUrl,
            val score: Int,
            val bucket: Int,
            val arrivalOrder: Int,
            val sourceKey: String?,
        )
        val remaining = candidates.mapIndexed { index, candidate ->
            val scored = scoreCandidate(candidate, query)
            val sourceKey = candidate.sourceReported?.reportedEngines?.firstOrNull()?.lowercase(Locale.ROOT)
                ?: safeUri(candidate.pageUrl)?.host?.lowercase(Locale.ROOT)
            Entry(candidate, scored.preScore, scored.bucket, index, sourceKey)
        }.sortedWith(
            compareByDescending<Entry> { it.bucket }
                .thenByDescending { it.score }
                .thenBy { it.arrivalOrder }
        ).toMutableList()

        val ordered = ArrayList<CandidateUrl>(remaining.size)
        var lastSourceKey: String? = null
        while (remaining.isNotEmpty()) {
            val topBucket = remaining.first().bucket
            val index = if (lastSourceKey == null) 0 else {
                var pick = 0
                for (i in remaining.indices) {
                    val item = remaining[i]
                    if (item.bucket != topBucket) break
                    if (item.sourceKey != lastSourceKey) {
                        pick = i
                        break
                    }
                }
                pick
            }
            val chosen = remaining.removeAt(index)
            ordered += chosen.candidate
            lastSourceKey = chosen.sourceKey
        }
        return ordered
    }

    /** Sorts pending candidates descending by relevance + video-page cues, demoting drift/collapse rejections. */
    fun sortPending(candidates: List<PendingVideoCandidate>, query: String): List<PendingVideoCandidate> {
        if (candidates.isEmpty()) return emptyList()
        data class Ranked(
            val candidate: PendingVideoCandidate,
            val tier: Int,
            val score: Int,
            val arrivalOrder: Int,
        )
        return candidates.mapIndexed { index, candidate ->
            val scored = scoreMetadata(candidate.canonicalPageUrl, candidate.sourceReported, query)
            val tier = when (candidate.reason) {
                PendingCandidateReason.ROOT_REDIRECT_COLLAPSE,
                PendingCandidateReason.KEYWORD_DRIFT_ZERO_HIT, -> 2
                PendingCandidateReason.VERIFICATION_FAILED -> 1
                else -> 0
            }
            val updated = candidate.copy(cue = scored.cue)
            Ranked(updated, tier, scored.preScore, index)
        }.sortedWith(
            compareBy<Ranked> { it.tier }
                .thenByDescending { it.score }
                .thenBy { it.arrivalOrder }
        ).map { it.candidate }
    }

    fun mergeCue(old: PendingCandidateCue, incoming: PendingCandidateCue): PendingCandidateCue = PendingCandidateCue(
        keywordMatched = old.keywordMatched || incoming.keywordMatched,
        hasDurationHint = old.hasDurationHint || incoming.hasDurationHint,
        hasThumbnailHint = old.hasThumbnailHint || incoming.hasThumbnailHint,
        hasVideoUrlHint = old.hasVideoUrlHint || incoming.hasVideoUrlHint,
        relevanceScore = maxOf(old.relevanceScore, incoming.relevanceScore),
    )

    /**
     * P2-TR-02: Backfills missing duration, thumbnail, publish time, or generic placeholder title from
     * validated sourceReported hints after local webpage verification has already confirmed video evidence.
     * Never upgrades videoConfirmed, validationLevel, or validationConfidence.
     */
    fun fuseValidatedMetadata(
        candidate: CandidateUrl,
        raw: RawVideoResult,
        summary: VerificationSummary?,
    ): RawVideoResult {
        if (!raw.videoConfirmed) return raw
        val isVerifiedPage = raw.validationLevel >= ValidationLevel.STATIC_METADATA ||
            summary?.outcome == EngineOutcome.PAGE_EVIDENCE
        if (!isVerifiedPage) return raw
        val reported = candidate.sourceReported ?: return raw

        val landedUrl = raw.resolvedPageUrl ?: raw.pageUrl
        val mergedTitle = if (raw.title.isNullOrBlank() || isGenericPlaceholderTitle(raw.title, landedUrl)) {
            cleanText(reported.title, 512) ?: raw.title
        } else raw.title
        val mergedThumbnail = if (raw.thumbnailUrl.isNullOrBlank()) {
            reported.reportedThumbnailUrl?.let(::safeHttpsUrl)
        } else raw.thumbnailUrl
        val mergedDuration = if (raw.durationMs == null || raw.durationMs <= 0L) {
            reported.reportedDurationMs?.takeIf { it in 1L..MAX_DURATION_MS }
        } else raw.durationMs
        val mergedPublishedAt = raw.publishedAtEpochMillis ?: reported.reportedPublishedAtEpochMillis?.takeIf { it >= 0L }

        return raw.copy(
            title = mergedTitle,
            thumbnailUrl = mergedThumbnail,
            durationMs = mergedDuration,
            publishedAtEpochMillis = mergedPublishedAt,
        )
    }

    /**
     * P2-TR-03 / P2-DEC-03: Detects root/landing redirect collapse and zero-hit keyword drift on
     * verified webpage metadata against a non-empty valid query.
     */
    fun checkKeywordGrounding(
        candidate: CandidateUrl,
        raw: RawVideoResult,
        query: String,
    ): PendingCandidateReason? {
        val landedUrl = raw.resolvedPageUrl ?: raw.pageUrl
        if (isRootRedirectCollapse(candidate.pageUrl, landedUrl)) {
            return PendingCandidateReason.ROOT_REDIRECT_COLLAPSE
        }
        val terms = if (query.isNotBlank()) QueryRelevanceMatcher.parseQueryTerms(query) else null
        if (terms == null) return null

        val hasSubstantiveTitle = !raw.title.isNullOrBlank() && !isGenericPlaceholderTitle(raw.title, landedUrl)
        val hasSubstantivePageCheck = hasSubstantiveTitle || !raw.description.isNullOrBlank()
        if (!hasSubstantivePageCheck) return null

        val hits = QueryRelevanceMatcher.countKeywordHits(raw.title, raw.description, landedUrl, terms)
        return if (hits == 0) PendingCandidateReason.KEYWORD_DRIFT_ZERO_HIT else null
    }

    fun isRootRedirectCollapse(candidateUrl: String, landedUrl: String): Boolean {
        val candUri = safeUri(candidateUrl) ?: return false
        val landUri = safeUri(landedUrl) ?: return false
        val candPath = candUri.rawPath.orEmpty().lowercase(Locale.ROOT).trimEnd('/').ifEmpty { "/" }
        val landPath = landUri.rawPath.orEmpty().lowercase(Locale.ROOT).trimEnd('/').ifEmpty { "/" }
        if (candPath == "/" || candPath in COLLAPSE_LANDING_PATHS) return false
        if (landPath == "/") {
            return !hasVideoQueryParam(landUri.rawQuery)
        }
        return landPath != candPath && landPath in COLLAPSE_LANDING_PATHS
    }

    private fun hasVideoQueryParam(rawQuery: String?): Boolean {
        if (rawQuery.isNullOrBlank()) return false
        return rawQuery.split('&').any { part ->
            val key = part.substringBefore('=').lowercase(Locale.ROOT)
            val value = part.substringAfter('=', "")
            key in VIDEO_QUERY_KEYS && value.isNotEmpty()
        }
    }

    private fun isGenericPlaceholderTitle(title: String, pageUrl: String): Boolean {
        val norm = QueryRelevanceMatcher.normalizeText(title)
        if (norm.isEmpty() || norm in GENERIC_PLACEHOLDER_TITLES) return true
        val host = safeUri(pageUrl)?.host?.lowercase(Locale.ROOT)
        if (host != null && (norm == host || norm == host.removePrefix("www."))) return true
        return false
    }

    private fun safeUri(value: String): URI? = try {
        val canonical = ResultNormalizer.canonicalUrl(value) ?: value
        URI(canonical)
    } catch (_: Exception) {
        null
    }

    private fun safeHttpsUrl(value: String): String? {
        if (value.length > 4096 || !isWellFormedUnicode(value)) return null
        val canonical = ResultNormalizer.canonicalAssetUrl(value) ?: return null
        val uri = try { URI(canonical) } catch (_: Exception) { return null }
        if (!uri.scheme.equals("https", ignoreCase = true)) return null
        if (VerificationOriginPolicy.origin(canonical.substringBefore('#')) == null) return null
        return canonical.takeIf { it.length <= 4096 }
    }

    private fun cleanText(value: String?, maxLength: Int): String? {
        if (value == null || value.length > maxLength || !isWellFormedUnicode(value)) return null
        return value.filter { !it.isISOControl() && Character.getType(it) != Character.FORMAT.toInt() }
            .trim()
            .takeIf { it.isNotEmpty() && it.length <= maxLength }
    }
}
