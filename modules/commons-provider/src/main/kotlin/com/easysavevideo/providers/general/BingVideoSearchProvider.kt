package com.easysavevideo.providers.general

import com.easysavevideo.commons.CommonsFailure
import com.easysavevideo.commons.Json
import com.easysavevideo.commons.StrictJson
import com.easysavevideo.commons.isWellFormedUnicode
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
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import java.net.URI
import java.util.Locale

/**
 * General public web video search provider backed by Bing Video search pages.
 * Enforces HTTPS public-IP validation, SafeSearch (`adlt=strict|off`), zero cookies/logging,
 * and parses structured card attributes cleanly without bypassing anti-bot gates.
 */
class BingVideoSearchProvider(
    baseUrl: String = DEFAULT_BASE_URL,
    client: OkHttpClient? = null,
    clock: EpochClock = EpochClock(System::currentTimeMillis),
    transportOverride: ProviderHttpTransport? = null,
) : VideoSearchProvider {
    private val http = PublicProviderHttpClient(baseUrl, client, clock, transportOverride)

    override val descriptor = ProviderDescriptor(
        id = PROVIDER_ID,
        version = VERSION,
        progressScope = ProviderProgressScope.SESSION,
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
        val first = parseCursor(request.progress?.cursor)
        val safeSearch = request.profile.filters.safeSearch
        val headers = requestHeaders(request.profile.locale)
        val asyncUri = buildAsyncUri(request.profile.query.trim(), first, safeSearch)
        val asyncPage = http.executeHtmlGet(
            uri = asyncUri,
            headers = headers,
            operation = operation,
            allowedRedirectHosts = ALLOWED_REDIRECT_HOSTS,
        ) { bytes, resolvedUri, check ->
            BingVideoResponseParser.parse(bytes, resolvedUri.toASCIIString(), first, safeSearch, check)
        }
        if (asyncPage.results.isNotEmpty() || first > 1 || request.progress != null) {
            return asyncPage
        }
        val searchUri = buildSearchUri(request.profile.query.trim(), first, safeSearch)
        return http.executeHtmlGet(
            uri = searchUri,
            headers = headers,
            operation = operation,
            allowedRedirectHosts = ALLOWED_REDIRECT_HOSTS,
        ) { bytes, resolvedUri, check ->
            BingVideoResponseParser.parse(bytes, resolvedUri.toASCIIString(), first, safeSearch, check)
        }
    }

    private fun parseCursor(cursor: String?): Int {
        if (cursor == null) return 1
        if (!cursor.startsWith(CURSOR_PREFIX)) throw DiscoveryFailure(DiscoveryError.INVALID_RESULT)
        val first = cursor.removePrefix(CURSOR_PREFIX).toIntOrNull()
        if (first == null || first !in 1..MAX_FIRST || (first - 1) % PAGE_COUNT != 0) {
            throw DiscoveryFailure(DiscoveryError.INVALID_RESULT)
        }
        return first
    }

    private fun buildAsyncUri(query: String, first: Int, safeSearch: Boolean): URI {
        val qs = encodeParams(
            listOf(
                "q" to query,
                "async" to "content",
                "first" to first.toString(),
                "count" to PAGE_COUNT.toString(),
                "adlt" to if (safeSearch) "strict" else "off",
            ),
        )
        return URI("${http.normalizedBaseUrl}/videos/asyncv2?$qs")
    }

    private fun buildSearchUri(query: String, first: Int, safeSearch: Boolean): URI {
        val qs = encodeParams(
            listOf(
                "q" to query,
                "first" to first.toString(),
                "adlt" to if (safeSearch) "strict" else "off",
            ),
        )
        return URI("${http.normalizedBaseUrl}/videos/search?$qs")
    }

    private fun encodeParams(params: List<Pair<String, String>>): String = params.joinToString("&") { (k, v) ->
        "${PublicProviderHttpClient.encodeQueryParam(k)}=${PublicProviderHttpClient.encodeQueryParam(v)}"
    }

    private fun requestHeaders(locale: String): Map<String, String> {
        val cleanLocale = locale.takeIf {
            it.length <= 32 && it.matches(Regex("[A-Za-z]{2,8}(-[A-Za-z0-9]{1,8})*"))
        }
        val acceptLang = if (cleanLocale.isNullOrBlank()) "zh-CN,zh;q=0.9,en;q=0.8" else "$cleanLocale,en;q=0.8"
        return mapOf(
            "User-Agent" to DESKTOP_USER_AGENT,
            "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
            "Accept-Encoding" to "gzip, identity",
            "Accept-Language" to acceptLang,
            "Connection" to "close",
        )
    }

    override fun toString(): String = "BingVideoSearchProvider([redacted])"

    companion object {
        const val DEFAULT_BASE_URL = "https://www.bing.com"
        const val PROVIDER_ID = "bing-videos"
        const val VERSION = "bing-videos-v1"
        const val PAGE_COUNT = 25
        const val MAX_FIRST = 226
        const val VALIDATION_CONFIDENCE = 85
        private const val CURSOR_PREFIX = "p:"
        private const val DESKTOP_USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
        private val ALLOWED_REDIRECT_HOSTS = setOf("www.bing.com", "cn.bing.com", "global.bing.com")
    }
}

internal object BingVideoResponseParser {
    private const val MAX_ITEMS = 60

    fun parse(
        bytes: ByteArray,
        baseUrl: String,
        first: Int,
        safeSearch: Boolean,
        check: () -> Unit,
    ): ProviderPage {
        val html = bytes.toString(Charsets.UTF_8)
        check()
        val doc = Jsoup.parse(html, baseUrl)
        val seenUrls = LinkedHashSet<String>()
        val results = ArrayList<RawVideoResult>()

        val vrhmElements = doc.select("[vrhm]")
        for (el in vrhmElements) {
            check()
            if (results.size >= MAX_ITEMS) break
            parseCardJson(el, el.attr("vrhm"), safeSearch, check)?.let { item ->
                if (seenUrls.add(item.pageUrl)) results += item
            }
        }

        if (results.isEmpty()) {
            val mElements = doc.select("[m]")
            for (el in mElements) {
                check()
                if (results.size >= MAX_ITEMS) break
                parseCardJson(el, el.attr("m"), safeSearch, check)?.let { item ->
                    if (seenUrls.add(item.pageUrl)) results += item
                }
            }
        }

        val nextFirst = first + BingVideoSearchProvider.PAGE_COUNT
        val nextCursor = if (results.size >= 5 && nextFirst <= BingVideoSearchProvider.MAX_FIRST) {
            "p:$nextFirst"
        } else {
            null
        }
        return ProviderPage(
            results = results,
            nextCursor = nextCursor,
            exhausted = nextCursor == null,
            responseBytes = bytes.size.toLong(),
        )
    }

    private fun parseCardJson(
        element: Element,
        rawJson: String,
        safeSearch: Boolean,
        check: () -> Unit,
    ): RawVideoResult? {
        val trimmed = rawJson.trim()
        if (trimmed.isEmpty() || !trimmed.startsWith("{") || trimmed.length > 32_768) return null
        val fields = try {
            StrictJson.read(trimmed.toByteArray(Charsets.UTF_8), check).objectValue()
        } catch (_: CommonsFailure) {
            return null
        } catch (_: Exception) {
            return null
        }
        if (safeSearch && (fields["IsAdultThumb"] as? Json.Bool)?.value == true) return null

        val targetRaw = fields["murl"]?.stringOrNull() ?: fields["pgurl"]?.stringOrNull() ?: return null
        val pageUrl = PublicProviderHttpClient.sanitizePublicHttpsUrl(targetRaw) ?: return null
        if (isInternalBingHost(pageUrl)) return null

        val title = PublicProviderHttpClient.sanitizePlainText(
            fields["vt"]?.stringOrNull() ?: element.attr("aria-label").takeIf { it.isNotBlank() },
            256,
        )
        val durationMs = fields["du"]?.stringOrNull()?.let { PublicProviderHttpClient.parseDurationString(it) }
        val thumbnailUrl = resolveThumbnailUrl(fields, element)
        val sourceName = resolveHostLabel(pageUrl)
        val sourceVideoId = (fields["md5"]?.stringOrNull() ?: fields["mid"]?.stringOrNull())
            ?.trim()
            ?.takeIf { it.isNotEmpty() && it.length <= 256 && isWellFormedUnicode(it) }

        return RawVideoResult(
            pageUrl = pageUrl,
            videoConfirmed = true,
            title = title,
            sourceName = sourceName,
            sourceNamespace = BingVideoSearchProvider.PROVIDER_ID,
            sourceVideoId = sourceVideoId,
            thumbnailUrl = thumbnailUrl,
            durationMs = durationMs,
            validationLevel = ValidationLevel.STATIC_METADATA,
            validationConfidence = BingVideoSearchProvider.VALIDATION_CONFIDENCE,
        )
    }

    private fun resolveThumbnailUrl(fields: Map<String, Json>, element: Element): String? {
        PublicProviderHttpClient.sanitizePublicHttpsUrl(fields["smturl"]?.stringOrNull())?.let { return it }
        PublicProviderHttpClient.sanitizePublicHttpsUrl(fields["turl"]?.stringOrNull())?.let { return it }
        val thid = fields["thid"]?.stringOrNull()?.trim()
            ?.takeIf { it.isNotEmpty() && it.length <= 256 && it.none { c -> c.isWhitespace() || c.isISOControl() } && isWellFormedUnicode(it) }
        if (thid != null) {
            PublicProviderHttpClient.sanitizePublicHttpsUrl(
                "https://tse1.mm.bing.net/th?id=${PublicProviderHttpClient.encodeQueryParam(thid)}&pid=Api",
            )?.let { return it }
        }
        val img = element.selectFirst("img") ?: element.parent()?.selectFirst("img") ?: return null
        for (attr in listOf("data-src", "src")) {
            PublicProviderHttpClient.sanitizePublicHttpsUrl(img.attr(attr))?.let { return it }
        }
        return null
    }

    private fun resolveHostLabel(url: String): String? {
        val host = try { URI(url).host?.lowercase(Locale.ROOT) } catch (_: Exception) { null } ?: return null
        val normalized = host.removePrefix("www.")
        return PublicProviderHttpClient.sanitizePlainText(normalized, 128)
    }

    private fun isInternalBingHost(url: String): Boolean {
        val host = try { URI(url).host?.lowercase(Locale.ROOT) } catch (_: Exception) { null } ?: return true
        return host == "bing.com" || host.endsWith(".bing.com") || host == "bingj.com" || host.endsWith(".bingj.com")
    }
}
