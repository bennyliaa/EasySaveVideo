package com.easysavevideo.providers.peertube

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
import java.util.Locale

/**
 * Open PeerTube / SepiaSearch public video metadata provider.
 * Supports safeSearch natively via `nsfw=false|both` and returns STATIC_METADATA-level video records.
 */
class PeerTubeVideoSearchProvider(
    baseUrl: String = DEFAULT_BASE_URL,
    client: OkHttpClient? = null,
    private val clock: EpochClock = EpochClock(System::currentTimeMillis),
    transportOverride: ProviderHttpTransport? = null,
) : VideoSearchProvider {
    private val http = PublicProviderHttpClient(baseUrl, client, clock, transportOverride)
    private val searchEndpoint = "${http.normalizedBaseUrl}/api/v1/search/videos"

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
        val offset = parseOffset(request.progress?.cursor)
        val nsfw = if (request.profile.filters.safeSearch) "false" else "both"
        val queryString = listOf(
            "search" to request.profile.query.trim(),
            "start" to offset.toString(),
            "count" to PAGE_COUNT.toString(),
            "nsfw" to nsfw,
        ).joinToString("&") { (k, v) ->
            "${PublicProviderHttpClient.encodeQueryParam(k)}=${PublicProviderHttpClient.encodeQueryParam(v)}"
        }
        val uri = URI("$searchEndpoint?$queryString")
        return http.executeJsonGet(uri, operation) { bytes, check ->
            parseResponse(bytes, offset, request.profile.filters.safeSearch, check)
        }
    }

    private fun parseOffset(cursor: String?): Int {
        if (cursor == null) return 0
        val parsed = cursor.toIntOrNull()
        if (parsed == null || parsed < 0 || parsed > MAX_OFFSET) {
            throw DiscoveryFailure(DiscoveryError.INVALID_RESULT)
        }
        return parsed
    }

    private fun parseResponse(
        bytes: ByteArray,
        offset: Int,
        safeSearch: Boolean,
        check: () -> Unit,
    ): ProviderPage {
        val root = try {
            StrictJson.read(bytes, check).objectValue()
        } catch (_: com.easysavevideo.commons.CommonsFailure) {
            throw DiscoveryFailure(DiscoveryError.INVALID_RESULT)
        }
        val data = (root["data"] as? Json.Arr)?.values
            ?: throw DiscoveryFailure(DiscoveryError.INVALID_RESULT)
        if (data.size > MAX_ITEMS) throw DiscoveryFailure(DiscoveryError.INVALID_RESULT)
        val total = root["total"]?.longOrNull()?.takeIf { it >= 0 }
        val results = ArrayList<RawVideoResult>(data.size)
        for (entry in data) {
            check()
            val item = (entry as? Json.Obj)?.fields ?: continue
            if (safeSearch && (item["nsfw"] as? Json.Bool)?.value == true) continue
            val pageUrl = PublicProviderHttpClient.sanitizePublicHttpsUrl(item["url"]?.stringOrNull()) ?: continue
            val uuid = item["uuid"]?.stringOrNull()?.trim()
                ?.takeIf { it.isNotEmpty() && it.length <= 512 && isWellFormedUnicode(it) }
                ?.lowercase(Locale.ROOT)
                ?: item["shortUUID"]?.stringOrNull()?.trim()
                    ?.takeIf { it.isNotEmpty() && it.length <= 512 && isWellFormedUnicode(it) }
            val title = PublicProviderHttpClient.sanitizePlainText(item["name"]?.stringOrNull(), 512)
            val sourceName = resolveSourceName(item, pageUrl)
            val thumbnailUrl = resolveThumbnailUrl(item, pageUrl)
            val durationMs = PublicProviderHttpClient.parseDurationMillis(item["duration"])
            val description = PublicProviderHttpClient.sanitizePlainText(
                item["description"]?.stringOrNull() ?: item["truncatedDescription"]?.stringOrNull(),
                4096,
            )
            val publishedAt = PublicProviderHttpClient.parseTimestampEpochMillis(
                item["publishedAt"]?.stringOrNull()
                    ?: item["originallyPublishedAt"]?.stringOrNull()
                    ?: item["createdAt"]?.stringOrNull(),
            )
            results += RawVideoResult(
                pageUrl = pageUrl,
                videoConfirmed = true,
                title = title,
                sourceName = sourceName,
                sourceNamespace = PROVIDER_ID,
                sourceVideoId = uuid,
                thumbnailUrl = thumbnailUrl,
                durationMs = durationMs,
                description = description,
                publishedAtEpochMillis = publishedAt,
                validationLevel = ValidationLevel.STATIC_METADATA,
                validationConfidence = VALIDATION_CONFIDENCE,
            )
        }
        val nextOffset = offset.toLong() + PAGE_COUNT
        val exhausted = data.isEmpty() || if (total != null) nextOffset >= total else data.size < PAGE_COUNT
        val nextCursor = if (exhausted || nextOffset > MAX_OFFSET) null else nextOffset.toString()
        return ProviderPage(
            results = results,
            nextCursor = nextCursor,
            exhausted = exhausted,
            responseBytes = bytes.size.toLong(),
        )
    }

    private fun resolveSourceName(item: Map<String, Json>, pageUrl: String): String? {
        val channel = (item["channel"] as? Json.Obj)?.fields
        val account = (item["account"] as? Json.Obj)?.fields
        val raw = channel?.get("displayName")?.stringOrNull()
            ?: channel?.get("name")?.stringOrNull()
            ?: account?.get("displayName")?.stringOrNull()
            ?: account?.get("name")?.stringOrNull()
            ?: channel?.get("host")?.stringOrNull()
            ?: account?.get("host")?.stringOrNull()
            ?: try { URI(pageUrl).host } catch (_: Exception) { null }
        return PublicProviderHttpClient.sanitizePlainText(raw, 128)
    }

    private fun resolveThumbnailUrl(item: Map<String, Json>, pageUrl: String): String? {
        val direct = item["thumbnailUrl"]?.stringOrNull()
        if (direct != null) return PublicProviderHttpClient.sanitizePublicHttpsUrl(direct)
        val path = item["thumbnailPath"]?.stringOrNull()?.takeIf { it.startsWith('/') && !it.startsWith("//") }
            ?: return null
        val host = try { URI(pageUrl).host } catch (_: Exception) { null } ?: return null
        return PublicProviderHttpClient.sanitizePublicHttpsUrl("https://$host$path")
    }

    override fun toString(): String = "PeerTubeVideoSearchProvider([redacted])"

    companion object {
        const val DEFAULT_BASE_URL = "https://sepiasearch.org"
        const val PROVIDER_ID = "peertube"
        const val VERSION = "1.0.0"
        const val PAGE_COUNT = 20
        const val VALIDATION_CONFIDENCE = 95
        private const val MAX_ITEMS = 100
        private const val MAX_OFFSET = 100_000
    }
}
