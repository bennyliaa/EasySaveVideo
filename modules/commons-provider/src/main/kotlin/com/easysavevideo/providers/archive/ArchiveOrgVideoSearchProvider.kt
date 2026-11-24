package com.easysavevideo.providers.archive

import com.easysavevideo.commons.Json
import com.easysavevideo.commons.StrictJson
import com.easysavevideo.commons.isWellFormedUnicode
import com.easysavevideo.commons.longOrNull
import com.easysavevideo.commons.objectValue
import com.easysavevideo.commons.stringOrNull
import com.easysavevideo.core.model.EpochClock
import com.easysavevideo.discovery.DiscoveryError
import com.easysavevideo.discovery.DiscoveryFailure
import com.easysavevideo.discovery.DiscoveryOperation
import com.easysavevideo.discovery.ProviderDescriptor
import com.easysavevideo.discovery.ProviderPage
import com.easysavevideo.discovery.ProviderProgressScope
import com.easysavevideo.discovery.RawVideoResult
import com.easysavevideo.discovery.SearchProfile
import com.easysavevideo.discovery.SearchRequest
import com.easysavevideo.discovery.ValidationLevel
import com.easysavevideo.discovery.VideoSearchProvider
import com.easysavevideo.providers.ProviderHttpTransport
import com.easysavevideo.providers.PublicProviderHttpClient
import okhttp3.OkHttpClient
import java.net.URI

/**
 * Open Internet Archive (archive.org) public moving-image metadata search provider.
 * Supports safeSearch via `-subject:(adult OR nsfw)` and returns STATIC_METADATA-level video records.
 */
class ArchiveOrgVideoSearchProvider(
    baseUrl: String = DEFAULT_BASE_URL,
    client: OkHttpClient? = null,
    private val clock: EpochClock = EpochClock(System::currentTimeMillis),
    transportOverride: ProviderHttpTransport? = null,
) : VideoSearchProvider {
    private val http = PublicProviderHttpClient(baseUrl, client, clock, transportOverride)
    private val searchEndpoint = "${http.normalizedBaseUrl}/advancedsearch.php"

    override val descriptor = ProviderDescriptor(
        id = PROVIDER_ID,
        version = VERSION,
        progressScope = ProviderProgressScope.DURABLE,
    )

    override fun refusal(profile: SearchProfile): DiscoveryError? = when {
        profile.query.isBlank() || profile.query.length > 512 ||
            profile.query.any { it.isISOControl() } || !isWellFormedUnicode(profile.query) -> DiscoveryError.INVALID_QUERY
        else -> null
    }

    override fun search(request: SearchRequest, operation: DiscoveryOperation): ProviderPage {
        refusal(request.profile)?.let { throw DiscoveryFailure(it) }
        if (request.profile.filters.sourceNamespaces.isNotEmpty() &&
            request.profile.filters.sourceNamespaces.none { it.equals(PROVIDER_ID, ignoreCase = true) }
        ) {
            return ProviderPage(exhausted = true)
        }
        if (request.progress?.exhausted == true) return ProviderPage(exhausted = true)
        val page = parsePage(request.progress?.cursor)
        val baseQ = "(${request.profile.query.trim()}) AND mediatype:movies"
        val q = if (request.profile.filters.safeSearch) "$baseQ AND -subject:(adult OR nsfw)" else baseQ
        val params = listOf(
            "q" to q,
            "output" to "json",
            "rows" to PAGE_ROWS.toString(),
            "page" to page.toString(),
            "fl[]" to "identifier",
            "fl[]" to "title",
            "fl[]" to "description",
            "fl[]" to "publicdate",
            "fl[]" to "runtime",
        )
        val queryString = params.joinToString("&") { (k, v) ->
            "${PublicProviderHttpClient.encodeQueryParam(k)}=${PublicProviderHttpClient.encodeQueryParam(v)}"
        }
        val uri = URI("$searchEndpoint?$queryString")
        return http.executeJsonGet(uri, operation) { bytes, check ->
            parseResponse(bytes, page, check)
        }
    }

    private fun parsePage(cursor: String?): Int {
        if (cursor == null) return 1
        val parsed = cursor.toIntOrNull()
        if (parsed == null || parsed < 1 || parsed > MAX_PAGE) {
            throw DiscoveryFailure(DiscoveryError.INVALID_RESULT)
        }
        return parsed
    }

    private fun parseResponse(bytes: ByteArray, page: Int, check: () -> Unit): ProviderPage {
        val root = try {
            StrictJson.read(bytes, check).objectValue()
        } catch (_: com.easysavevideo.commons.CommonsFailure) {
            throw DiscoveryFailure(DiscoveryError.INVALID_RESULT)
        }
        val responseObj = (root["response"] as? Json.Obj)?.fields
            ?: throw DiscoveryFailure(DiscoveryError.INVALID_RESULT)
        val docs = (responseObj["docs"] as? Json.Arr)?.values
            ?: throw DiscoveryFailure(DiscoveryError.INVALID_RESULT)
        if (docs.size > MAX_DOCS) throw DiscoveryFailure(DiscoveryError.INVALID_RESULT)
        val numFound = responseObj["numFound"]?.longOrNull()?.takeIf { it >= 0 }
        val start = responseObj["start"]?.longOrNull()?.takeIf { it >= 0 } ?: ((page - 1L) * PAGE_ROWS)

        val results = ArrayList<RawVideoResult>(docs.size)
        for (entry in docs) {
            check()
            val doc = (entry as? Json.Obj)?.fields ?: continue
            val identifier = doc["identifier"]?.stringOrNull()?.trim()
                ?.takeIf { it != "." && it != ".." && IDENTIFIER_REGEX.matches(it) }
                ?: continue
            val pageUrl = PublicProviderHttpClient.sanitizePublicHttpsUrl("${http.normalizedBaseUrl}/details/$identifier")
                ?: continue
            val thumbnailUrl = PublicProviderHttpClient.sanitizePublicHttpsUrl("${http.normalizedBaseUrl}/services/img/$identifier")
            val title = PublicProviderHttpClient.sanitizePlainText(scalarOrFirstString(doc["title"]), 512)
            val description = PublicProviderHttpClient.sanitizePlainText(scalarOrJoinedString(doc["description"]), 4096)
            val publishedAt = PublicProviderHttpClient.parseTimestampEpochMillis(scalarOrFirstString(doc["publicdate"]))
            val durationMs = PublicProviderHttpClient.parseDurationMillis(doc["runtime"])
            results += RawVideoResult(
                pageUrl = pageUrl,
                videoConfirmed = true,
                title = title,
                sourceName = SOURCE_NAME,
                sourceNamespace = PROVIDER_ID,
                sourceVideoId = identifier,
                thumbnailUrl = thumbnailUrl,
                durationMs = durationMs,
                description = description,
                publishedAtEpochMillis = publishedAt,
                validationLevel = ValidationLevel.STATIC_METADATA,
                validationConfidence = VALIDATION_CONFIDENCE,
            )
        }
        val exhausted = docs.isEmpty() || if (numFound != null) (start + PAGE_ROWS) >= numFound else docs.size < PAGE_ROWS
        val nextPage = page + 1
        val nextCursor = if (exhausted || nextPage > MAX_PAGE) null else nextPage.toString()
        return ProviderPage(
            results = results,
            nextCursor = nextCursor,
            exhausted = exhausted,
            responseBytes = bytes.size.toLong(),
        )
    }

    private fun scalarOrFirstString(node: Json?): String? = when (node) {
        is Json.Str -> node.value
        is Json.Arr -> node.values.firstNotNullOfOrNull { (it as? Json.Str)?.value }
        else -> null
    }

    private fun scalarOrJoinedString(node: Json?): String? = when (node) {
        is Json.Str -> node.value
        is Json.Arr -> node.values.mapNotNull { (it as? Json.Str)?.value }.joinToString(" ").takeIf { it.isNotEmpty() }
        else -> null
    }

    override fun toString(): String = "ArchiveOrgVideoSearchProvider([redacted])"

    companion object {
        const val DEFAULT_BASE_URL = "https://archive.org"
        const val PROVIDER_ID = "archive-org"
        const val SOURCE_NAME = "Internet Archive"
        const val VERSION = "1.0.0"
        const val PAGE_ROWS = 20
        const val VALIDATION_CONFIDENCE = 90
        private const val MAX_DOCS = 100
        private const val MAX_PAGE = 5_000
        private val IDENTIFIER_REGEX = Regex("[A-Za-z0-9._~-]{1,256}")
    }
}
