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
import com.easysavevideo.providers.archive.ArchiveOrgVideoSearchProvider
import com.easysavevideo.providers.peertube.PeerTubeVideoSearchProvider
import java.net.URI
import java.util.Locale

enum class OpenSourceCopy(val resource: Int, val fallback: String) {
    PEERTUBE_SAFE_SEARCH(
        R.string.open_source_peertube_safe_search,
        "%1\$s: native safe-search filtering supported; when enabled, adult-flagged items are excluded.",
    ),
    ARCHIVE_SAFE_SEARCH(
        R.string.open_source_archive_safe_search,
        "%1\$s: native safe-search filtering supported; when enabled, adult subjects are excluded from the query.",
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
 * Registers zero-configuration open public video metadata sources (PeerTube/SepiaSearch and
 * Internet Archive) with SharedPreferences toggles and anonymous public thumbnail capability wiring.
 * Offline/disabled leaves Browser and SaveEngine 100% usable.
 */
object OpenVideoProvidersRegistration {
    const val PREFS_NAME = "discovery_sources"
    const val KEY_PEERTUBE_ENABLED = "peertube_enabled"
    const val KEY_ARCHIVE_ENABLED = "archive_enabled"
    const val KEY_PEERTUBE_BASE_URL = "peertube_base_url"
    const val PEERTUBE_LABEL = "PeerTube"

    private val lock = Any()
    private var cachedPeerTube: Pair<String, PeerTubeVideoSearchProvider>? = null
    private val cachedArchive: ArchiveOrgVideoSearchProvider by lazy { ArchiveOrgVideoSearchProvider() }

    fun isPeerTubeEnabled(context: Context): Boolean = readBoolean(context, KEY_PEERTUBE_ENABLED, true)

    fun setPeerTubeEnabled(context: Context, enabled: Boolean): Boolean =
        writeBoolean(context, KEY_PEERTUBE_ENABLED, enabled)

    fun isArchiveEnabled(context: Context): Boolean = readBoolean(context, KEY_ARCHIVE_ENABLED, true)

    fun setArchiveEnabled(context: Context, enabled: Boolean): Boolean =
        writeBoolean(context, KEY_ARCHIVE_ENABLED, enabled)

    fun peerTubeBaseUrl(context: Context): String {
        val stored = try {
            context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getString(KEY_PEERTUBE_BASE_URL, null)
        } catch (_: Exception) {
            null
        }
        return stored?.let(::validatePeerTubeBaseUrl) ?: PeerTubeVideoSearchProvider.DEFAULT_BASE_URL
    }

    fun setPeerTubeBaseUrl(context: Context, baseUrl: String?): Boolean {
        val editor = try {
            context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
        } catch (_: Exception) {
            return false
        }
        if (baseUrl.isNullOrBlank()) {
            return editor.remove(KEY_PEERTUBE_BASE_URL).commit()
        }
        val validated = validatePeerTubeBaseUrl(baseUrl) ?: return false
        return editor.putString(KEY_PEERTUBE_BASE_URL, validated).commit()
    }

    fun validatePeerTubeBaseUrl(raw: String): String? {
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
            peertubeEnabled = isPeerTubeEnabled(app),
            archiveEnabled = isArchiveEnabled(app),
            peertubeBaseUrl = peerTubeBaseUrl(app),
        )
    }

    internal fun providersForConfig(
        peertubeEnabled: Boolean = true,
        archiveEnabled: Boolean = true,
        peertubeBaseUrl: String = PeerTubeVideoSearchProvider.DEFAULT_BASE_URL,
    ): List<VideoSearchProvider> = buildList {
        if (peertubeEnabled) {
            val safeBaseUrl = validatePeerTubeBaseUrl(peertubeBaseUrl) ?: PeerTubeVideoSearchProvider.DEFAULT_BASE_URL
            runCatching { peerTubeProvider(safeBaseUrl) }.getOrNull()?.let(::add)
        }
        if (archiveEnabled) {
            runCatching { cachedArchive }.getOrNull()?.let(::add)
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

    private fun peerTubeProvider(baseUrl: String): PeerTubeVideoSearchProvider = synchronized(lock) {
        val existing = cachedPeerTube
        if (existing != null && existing.first == baseUrl) {
            existing.second
        } else {
            PeerTubeVideoSearchProvider(baseUrl).also { created ->
                cachedPeerTube = baseUrl to created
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
