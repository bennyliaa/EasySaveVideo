package com.easysavevideo.app.discovery

import android.content.Context
import com.easysavevideo.app.R
import com.easysavevideo.app.discovery.thumbnail.AndroidDiscoveryThumbnails
import com.easysavevideo.app.discovery.thumbnail.GenericDiscoveryThumbnailReader
import com.easysavevideo.app.discovery.thumbnail.GenericThumbnailPolicy
import com.easysavevideo.commons.CommonsIdentity
import com.easysavevideo.discovery.VerificationOriginPolicy
import com.easysavevideo.discovery.VideoSearchProvider
import com.easysavevideo.discovery.VideoSearchResult
import com.easysavevideo.discovery.thumbnail.DiscoveryThumbnailBinding
import com.easysavevideo.discovery.thumbnail.DiscoveryThumbnailCapability
import com.easysavevideo.providers.general.BingVideoSearchProvider
import java.net.URI
import java.util.Locale

enum class OpenSourceCopy(val resource: Int, val fallback: String) {
    BING_VIDEO_LABEL(
        R.string.open_source_bing_video_label,
        "General Web Video Search",
    ),
    BING_VIDEO_SAFE_SEARCH(
        R.string.open_source_bing_safe_search,
        "%1\$s: native safe-search filtering supported; when enabled, adult-flagged items are excluded.",
    ),
    CAPABILITY_DURATION(
        R.string.open_source_capability_duration,
        "Duration is source-reported and may be unknown. Duration limits and the unknown-duration switch filter locally without rewriting the query.",
    ),
    CAPABILITY_METADATA(
        R.string.open_source_capability_metadata,
        "Titles, authors, publication dates, and thumbnails are source-reported metadata. Open each page to check playback and permissions.",
    ),
}

fun interface OpenSourceCopyText {
    fun get(key: OpenSourceCopy, vararg args: Any?): String

    companion object {
        val DEFAULT = OpenSourceCopyText { key, args -> String.format(Locale.ROOT, key.fallback, *args) }
    }
}

/**
 * Registers zero-configuration general public web video search (Bing Videos) with a
 * SharedPreferences toggle and anonymous public thumbnail capability wiring.
 * Site-specific open repositories (Wikimedia Commons, PeerTube, Internet Archive) are excluded.
 */
object OpenVideoProvidersRegistration {
    const val PREFS_NAME = "discovery_sources"
    const val KEY_BING_VIDEO_ENABLED = "bing_video_enabled"
    const val KEY_BING_BASE_URL = "bing_video_base_url"

    private val lock = Any()
    private var cachedBing: Triple<String, Boolean, BingVideoSearchProvider>? = null
    @Volatile private var excludedUrlsProvider: () -> Set<String> = { emptySet() }

    internal fun bindExcludedPageUrls(excludedPageUrls: () -> Set<String>) {
        excludedUrlsProvider = excludedPageUrls
    }

    fun isBingVideoEnabled(context: Context): Boolean = readBoolean(context, KEY_BING_VIDEO_ENABLED, true)

    fun setBingVideoEnabled(context: Context, enabled: Boolean): Boolean =
        writeBoolean(context, KEY_BING_VIDEO_ENABLED, enabled)

    fun bingBaseUrl(context: Context): String {
        val stored = try {
            context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getString(KEY_BING_BASE_URL, null)
        } catch (_: Exception) {
            null
        }
        return stored?.let(::validatePublicBaseUrl) ?: BingVideoSearchProvider.DEFAULT_BASE_URL
    }

    fun validatePublicBaseUrl(raw: String): String? {
        val trimmed = raw.trim().trimEnd('/')
        if (trimmed.length !in 1..2048 || !GenericThumbnailPolicy.isWellFormedUnicode(trimmed)) return null
        if (trimmed.any { it.isWhitespace() || it.isISOControl() || it == '\\' }) return null
        val uri = try { URI(trimmed) } catch (_: Exception) { return null }
        if (uri.scheme != "https" || uri.isOpaque || uri.rawUserInfo != null ||
            uri.rawQuery != null || uri.rawFragment != null || uri.port != -1) return null
        if (!GenericThumbnailPolicy.hasSafePath(uri)) return null
        if (VerificationOriginPolicy.origin(trimmed) == null) return null
        return trimmed
    }

    fun providers(context: Context): List<VideoSearchProvider> {
        val app = context.applicationContext
        return providersForConfig(
            bingVideoEnabled = isBingVideoEnabled(app),
            bingBaseUrl = bingBaseUrl(app),
            blacklistedDomains = { SiteBlacklistStore.readBlockedDomains(app) },
            cacheWithBlacklist = true,
        )
    }

    internal fun providersForConfig(
        bingVideoEnabled: Boolean = true,
        bingBaseUrl: String = BingVideoSearchProvider.DEFAULT_BASE_URL,
        blacklistedDomains: () -> Set<String> = { emptySet() },
        cacheWithBlacklist: Boolean = false,
    ): List<VideoSearchProvider> = buildList {
        if (bingVideoEnabled) {
            val safeBaseUrl = validatePublicBaseUrl(bingBaseUrl) ?: BingVideoSearchProvider.DEFAULT_BASE_URL
            runCatching { bingProvider(safeBaseUrl, blacklistedDomains, cacheWithBlacklist) }.getOrNull()?.let(::add)
        }
    }

    internal fun thumbnailCapability(
        context: Context,
        binding: DiscoveryThumbnailBinding,
        result: VideoSearchResult,
        current: () -> Boolean,
    ): DiscoveryThumbnailCapability? {
        val url = result.thumbnailUrl?.let(GenericDiscoveryThumbnailReader::validatePublicHttpsUrl) ?: return null
        if (binding != DiscoveryThumbnailBinding.of(binding.session, binding.pageRevision, result) || !current()) {
            return null
        }
        if (result.sourceNamespace == CommonsIdentity.PROVIDER_ID || CommonsIdentity.PROVIDER_ID in result.provenance) {
            return null
        }
        if (result.sourceNamespace == "local-demo" || "local-demo" in result.provenance) {
            return null
        }
        if (result.provenance.isEmpty()) return null
        if (VerificationOriginPolicy.origin(result.canonicalPageUrl) == null) return null
        val app = context.applicationContext
        return DiscoveryThumbnailCapability.fromCommonsRegistration(binding, current) { cancellation ->
            AndroidDiscoveryThumbnails.readPublic(app, url, cancellation)
        }
    }

    private fun bingProvider(
        baseUrl: String,
        blacklistedDomains: () -> Set<String>,
        cacheWithBlacklist: Boolean,
    ): BingVideoSearchProvider = synchronized(lock) {
        val existing = cachedBing
        if (existing != null && existing.first == baseUrl && existing.second == cacheWithBlacklist) {
            existing.third
        } else {
            BingVideoSearchProvider(
                baseUrl = baseUrl,
                blacklistedDomains = blacklistedDomains,
                excludedPageUrls = { excludedUrlsProvider() },
            ).also { created ->
                cachedBing = Triple(baseUrl, cacheWithBlacklist, created)
            }
        }
    }

    private fun readBoolean(context: Context, key: String, defaultValue: Boolean): Boolean = try {
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getBoolean(key, defaultValue)
    } catch (_: Exception) {
        defaultValue
    }

    private fun writeBoolean(context: Context, key: String, value: Boolean): Boolean = try {
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putBoolean(key, value).commit()
    } catch (_: Exception) {
        false
    }
}
