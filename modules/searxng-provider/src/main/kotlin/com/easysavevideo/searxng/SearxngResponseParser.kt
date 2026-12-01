package com.easysavevideo.searxng

import com.easysavevideo.discovery.CandidateUrl
import com.easysavevideo.discovery.DownloadedPageUrlNormalizer
import com.easysavevideo.discovery.QueryRelevanceMatcher
import com.easysavevideo.discovery.SiteBlacklistPolicy
import com.easysavevideo.discovery.SourceReportedCandidateMetadata
import java.math.BigDecimal
import java.math.RoundingMode
import java.net.URI
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.Locale

internal data class SearxngParsedBatch(
    val candidates: List<CandidateUrl>,
    val rawRowCount: Int,
)

/** The category is an engine hint, not video evidence. Every returned item stays unverified. */
internal object SearxngResponseParser {
    private const val MAX_RAW_ROWS = 500
    private const val MAX_ENGINES = 32
    private const val MAX_DURATION_MS = 365L * 86_400_000L

    fun parse(bytes: ByteArray, maxCandidates: Int, check: () -> Unit): List<CandidateUrl> =
        parseBatch(bytes, maxCandidates, requireHttpsUrl = false, emptySet(), emptySet(), null, check).candidates

    internal fun parseBatch(
        bytes: ByteArray,
        maxCandidates: Int,
        requireHttpsUrl: Boolean,
        blockedDomains: Set<String>,
        excludedUrls: Set<String>,
        requireQueryInTitle: String?,
        check: () -> Unit,
    ): SearxngParsedBatch {
        val root = StrictJson.read(bytes, check).objectValue()
        val rows = (root["results"] as? Json.Arr)?.values ?: invalidResponse()
        if (rows.size > maxOf(maxCandidates, MAX_RAW_ROWS)) throw SearxngFailure(SearxngError.TOO_MANY_CANDIDATES)
        val found = linkedMapOf<String, CandidateUrl>()
        for (row in rows) {
            check()
            if (found.size >= maxCandidates) break
            val fields = row.objectValue()
            val rawUrl = fields["url"]?.stringOrNull() ?: continue
            val url = if (requireHttpsUrl) {
                val upgraded = when {
                    rawUrl.startsWith("//") -> "https:$rawUrl"
                    rawUrl.startsWith("http://", ignoreCase = true) -> "https://${rawUrl.substring(7)}"
                    else -> rawUrl
                }
                SearxngUrlPolicy.httpsCandidate(upgraded)
            } else {
                SearxngUrlPolicy.candidate(rawUrl)
            } ?: continue
            if (blockedDomains.isNotEmpty() && SiteBlacklistPolicy.isBlocked(url, blockedDomains)) continue
            if (excludedUrls.isNotEmpty() && DownloadedPageUrlNormalizer.matches(url, excludedUrls)) continue
            val title = text(fields["title"], 512, check)
            if (requireQueryInTitle != null && !QueryRelevanceMatcher.titleContainsQuery(title, requireQueryInTitle)) continue
            val description = text(fields["content"], 2048, check)
            val thumbnailUrl = parseThumbnailUrl(fields["thumbnail"], fields["img_src"])
            val durationMs = parseLengthMs(fields["length"])
            val publishedAtEpochMillis = parsePublishedAtMillis(fields["publishedDate"])
            val engines = parseEngines(fields["engines"], fields["engine"])
            found.putIfAbsent(
                url,
                CandidateUrl(
                    pageUrl = url,
                    sourceReported = SourceReportedCandidateMetadata(
                        title = title,
                        sourceName = if (requireHttpsUrl) URI(url).host.removePrefix("www.").ifEmpty { URI(url).host } else URI(url).host,
                        description = description,
                        reportedDurationMs = durationMs,
                        reportedPublishedAtEpochMillis = publishedAtEpochMillis,
                        reportedThumbnailUrl = thumbnailUrl,
                        reportedEngines = engines,
                    ),
                ),
            )
        }
        check()
        return SearxngParsedBatch(found.values.toList(), rows.size)
    }

    private fun parseThumbnailUrl(thumbnail: Json?, imgSrc: Json?): String? =
        listOf(thumbnail, imgSrc).firstNotNullOfOrNull { field ->
            (field as? Json.Str)?.value?.trim()?.takeIf { it.isNotEmpty() }?.let { raw ->
                val normalized = if (raw.startsWith("//")) "https:$raw" else raw
                SearxngUrlPolicy.httpsCandidate(normalized)
            }
        }

    internal fun parseLengthMs(value: Json?): Long? {
        if (value is Json.Num) {
            return try {
                val bd = BigDecimal(value.raw)
                if (bd.signum() <= 0) return null
                val millis = bd.multiply(BigDecimal(1000)).setScale(0, RoundingMode.HALF_UP).longValueExact()
                millis.takeIf { it in 1L..MAX_DURATION_MS }
            } catch (_: Exception) {
                null
            }
        }
        val seconds: Long = when (value) {
            is Json.Str -> {
                val raw = value.value.trim()
                if (raw.isEmpty() || raw.length > 32) return null
                if (':' in raw) {
                    val parts = raw.split(':')
                    if (parts.size !in 2..3) return null
                    if (parts.any { it.isEmpty() || it.any { c -> c !in '0'..'9' } }) return null
                    val s = parts.last().takeIf { it.length <= 2 }?.toLongOrNull()?.takeIf { it in 0..59 } ?: return null
                    if (parts.size == 2) {
                        val m = parts[0].takeIf { it.length <= 4 }?.toLongOrNull() ?: return null
                        if (m > MAX_DURATION_MS / 60_000L) return null
                        m * 60L + s
                    } else {
                        val h = parts[0].takeIf { it.length <= 3 }?.toLongOrNull() ?: return null
                        val m = parts[1].takeIf { it.length <= 2 }?.toLongOrNull()?.takeIf { it in 0..59 } ?: return null
                        if (h > MAX_DURATION_MS / 3_600_000L) return null
                        h * 3600L + m * 60L + s
                    }
                } else if ('.' in raw) {
                    return try {
                        val bd = BigDecimal(raw)
                        if (bd.signum() <= 0) return null
                        val millis = bd.multiply(BigDecimal(1000)).setScale(0, RoundingMode.HALF_UP).longValueExact()
                        millis.takeIf { it in 1L..MAX_DURATION_MS }
                    } catch (_: Exception) {
                        null
                    }
                } else {
                    if (raw.length > 10 || raw.any { it !in '0'..'9' }) return null
                    raw.toLongOrNull() ?: return null
                }
            }
            else -> return null
        }
        if (seconds <= 0L || seconds > MAX_DURATION_MS / 1000L) return null
        return seconds * 1000L
    }

    internal fun parsePublishedAtMillis(value: Json?): Long? {
        val raw = (value as? Json.Str)?.value?.trim() ?: return null
        if (raw.length !in 8..64 || !isWellFormedUnicode(raw) || raw.any { it.isISOControl() }) return null
        val instant = try {
            Instant.parse(raw)
        } catch (_: Exception) {
            try {
                OffsetDateTime.parse(raw).toInstant()
            } catch (_: Exception) {
                try {
                    val normalized = if (raw.length >= 19 && raw[10] == ' ') {
                        raw.substring(0, 10) + 'T' + raw.substring(11)
                    } else raw
                    LocalDateTime.parse(normalized).toInstant(ZoneOffset.UTC)
                } catch (_: Exception) {
                    try {
                        LocalDate.parse(raw).atStartOfDay(ZoneOffset.UTC).toInstant()
                    } catch (_: Exception) {
                        return null
                    }
                }
            }
        }
        return instant.toEpochMilli().takeIf { it >= 0L }
    }

    private fun parseEngines(enginesJson: Json?, engineJson: Json?): Set<String> {
        val result = linkedSetOf<String>()
        fun addEngine(raw: String?) {
            if (result.size >= MAX_ENGINES || raw == null) return
            if (!isWellFormedUnicode(raw) || raw.any { it.isISOControl() }) return
            val normalized = raw.trim().lowercase(Locale.ROOT)
            if (normalized.length in 1..64) result += normalized
        }
        if (enginesJson is Json.Arr) {
            for (item in enginesJson.values.take(MAX_ENGINES)) {
                addEngine((item as? Json.Str)?.value)
            }
        }
        if (engineJson is Json.Str) {
            addEngine(engineJson.value)
        }
        return result.toSet()
    }

    /** Plain text only. Drop markup and controls; never render/fetch supplied HTML or images. */
    private fun text(value: Json?, maximum: Int, check: () -> Unit): String? {
        val input = when (value) {
            null, Json.Nil -> return null
            is Json.Str -> value.value
            else -> invalidResponse()
        }
        val out = StringBuilder()
        var tag = false
        var whitespace = false
        for ((index, char) in input.withIndex()) {
            if (index % 256 == 0) check()
            when {
                char == '<' -> { tag = true; whitespace = true }
                char == '>' && tag -> tag = false
                tag -> Unit
                char.isWhitespace() || char.isISOControl() -> whitespace = true
                else -> {
                    if (whitespace && out.isNotEmpty()) out.append(' ')
                    whitespace = false
                    out.append(char)
                }
            }
            if (out.length >= maximum) break
        }
        return out.toString().take(maximum).dropLastWhile { it.isHighSurrogate() }.trim().takeIf { it.isNotEmpty() }
    }
}
