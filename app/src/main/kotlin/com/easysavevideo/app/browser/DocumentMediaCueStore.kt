package com.easysavevideo.app.browser

import com.easysavevideo.core.model.TaskMethod
import com.easysavevideo.save.network.HttpsRequestPolicy
import java.net.URI
import java.util.Locale

/** Ephemeral in-memory passive media request cue. Never persisted, logged, or re-fetched here. */
data class ObservedMediaCue(
    val url: String,
    val method: TaskMethod,
    val mimeHint: String? = null,
    val observedAtMillis: Long,
) {
    override fun toString() = "ObservedMediaCue([redacted])"
}

/**
 * Pure in-memory, bounded cue store keyed by `(tabId, epoch, documentRevision)`.
 * Thread-safe across Chromium resource-interception callbacks and the main thread.
 */
class DocumentMediaCueStore(
    private val nowMillis: () -> Long = System::currentTimeMillis,
) {
    private data class DocumentKey(
        val tabId: String,
        val epoch: Long,
        val documentRevision: Long,
    )

    private data class Promotion(
        val epoch: Long,
        val fromRevision: Long,
        val toRevision: Long,
    )

    private val lock = Any()
    private val entries = LinkedHashMap<DocumentKey, MutableList<ObservedMediaCue>>()
    private val privateTabs = HashSet<String>()
    private val promotions = HashMap<String, Promotion>()

    fun record(
        tabId: String,
        epoch: Long,
        documentRevision: Long,
        url: String,
        privateMode: Boolean = false,
        observedAtMillis: Long = nowMillis(),
    ): ObservedMediaCue? {
        if (tabId.isEmpty()) return null
        val classified = classifyCue(url) ?: return null
        val cue = ObservedMediaCue(
            url = url,
            method = classified.first,
            mimeHint = classified.second,
            observedAtMillis = observedAtMillis,
        )
        synchronized(lock) {
            val targetRevision = promotions[tabId]
                ?.takeIf { it.epoch == epoch && it.fromRevision == documentRevision }
                ?.toRevision
                ?: documentRevision
            val key = DocumentKey(tabId, epoch, targetRevision)
            val list = entries.getOrPut(key) {
                evictExcessKeysLocked()
                ArrayList(8)
            }
            if (privateMode) privateTabs.add(tabId)
            if (list.any { it.url == cue.url }) return cue
            if (list.size >= MAX_CUES_PER_DOCUMENT) return null
            list.add(cue)
            return cue
        }
    }

    fun cues(tabId: String, epoch: Long, documentRevision: Long): List<ObservedMediaCue> =
        synchronized(lock) {
            entries[DocumentKey(tabId, epoch, documentRevision)]?.toList() ?: emptyList()
        }

    /** Rebinds cues captured while a document was loading to its finished document revision. */
    fun promoteRevision(tabId: String, epoch: Long, fromRevision: Long, toRevision: Long) {
        if (fromRevision == toRevision) return
        synchronized(lock) {
            promotions[tabId] = Promotion(epoch, fromRevision, toRevision)
            val fromKey = DocumentKey(tabId, epoch, fromRevision)
            val loadingCues = entries.remove(fromKey) ?: return
            if (loadingCues.isEmpty()) return
            val toKey = DocumentKey(tabId, epoch, toRevision)
            val target = entries.getOrPut(toKey) { ArrayList(loadingCues.size) }
            for (cue in loadingCues) {
                if (target.size >= MAX_CUES_PER_DOCUMENT) break
                if (target.none { it.url == cue.url }) target.add(cue)
            }
        }
    }

    fun clearTab(tabId: String) {
        synchronized(lock) {
            val iter = entries.keys.iterator()
            while (iter.hasNext()) {
                if (iter.next().tabId == tabId) iter.remove()
            }
            privateTabs.remove(tabId)
            promotions.remove(tabId)
        }
    }

    fun clearPrivate() {
        synchronized(lock) {
            if (privateTabs.isEmpty()) return
            val iter = entries.keys.iterator()
            while (iter.hasNext()) {
                if (iter.next().tabId in privateTabs) iter.remove()
            }
            for (tabId in privateTabs) promotions.remove(tabId)
            privateTabs.clear()
        }
    }

    fun clearAll() {
        synchronized(lock) {
            entries.clear()
            privateTabs.clear()
            promotions.clear()
        }
    }

    private fun evictExcessKeysLocked() {
        while (entries.size >= MAX_DOCUMENT_BUCKETS) {
            val oldest = entries.keys.firstOrNull() ?: break
            entries.remove(oldest)
        }
    }

    companion object {
        const val MAX_CUES_PER_DOCUMENT = 32
        private const val MAX_DOCUMENT_BUCKETS = 64

        private val AD_HOST_SUFFIXES = setOf(
            "doubleclick.net",
            "googlesyndication.com",
            "googleadservices.com",
            "google-analytics.com",
            "googletagmanager.com",
            "adnxs.com",
            "adsrvr.org",
            "advertising.com",
            "taboola.com",
            "outbrain.com",
            "criteo.com",
            "pubmatic.com",
            "rubiconproject.com",
            "openx.net",
            "scorecardresearch.com",
            "quantserve.com",
            "moatads.com",
            "adsafeprotected.com",
            "doubleverify.com",
            "innovid.com",
            "imasdk.googleapis.com",
            "adservice.google.com",
            "spotxchange.com",
            "teads.tv",
            "branch.io",
            "adjust.com",
            "appsflyer.com",
            "mixpanel.com",
            "segment.io",
            "segment.com",
            "amplitude.com",
            "hotjar.com",
            "clarity.ms",
            "newrelic.com",
            "sentry.io",
            "bugsnag.com",
            "datadoghq.com",
            "facebook.net",
            "pixel.facebook.com",
            "analytics.tiktok.com",
            "px.ads.linkedin.com",
        )

        private val AD_HOST_LABELS = setOf(
            "ad", "ads", "adserver", "adservice", "adsystem", "adtech", "adclick",
            "analytics", "telemetry", "beacon", "beacons", "pixel", "pixels",
            "tracker", "tracking", "metrics",
        )

        private val AD_PATH_SEGMENTS = setOf(
            "ad", "ads", "adserver", "adtag", "adunit", "vast", "vmap", "vpaid",
            "preroll", "midroll", "postroll", "analytics", "telemetry", "pixel",
            "beacon", "tracker", "pagead", "doubleclick",
        )

        private val AD_QUERY_KEYS = setOf(
            "ad_type", "ad_tag", "adurl", "ad_url", "adsystem", "vast", "vpaid",
            "ad_id", "adid", "adbreak", "ad_break", "pixel", "beacon", "analytics",
            "tracking_id",
        )

        private val AD_QUERY_PAIRS = setOf(
            "is_ad=1", "is_ad=true", "ad=1", "ad=true", "type=ad",
            "type=vast", "type=preroll", "type=midroll", "type=postroll",
        )

        private val NON_PUBLIC_HOST_SUFFIXES = setOf(
            ".localdomain", ".lan", ".home", ".onion", ".arpa",
        )

        internal fun isPublicHttpsUri(uri: URI): Boolean {
            try {
                HttpsRequestPolicy.validate(uri)
            } catch (_: Exception) {
                return false
            }
            val host = uri.host?.lowercase(Locale.ROOT)?.trimEnd('.') ?: return false
            if (NON_PUBLIC_HOST_SUFFIXES.any { host.endsWith(it) }) return false
            if (host.split('.').any { it.startsWith("0x") && it.length > 2 }) return false
            return true
        }

        internal fun isPublicHttpsUrl(rawUrl: String): URI? {
            if (rawUrl.length !in 1..8192) return null
            if (!rawUrl.startsWith("https://", ignoreCase = true)) return null
            if (rawUrl.any { it <= ' ' || it == '\u007f' || it == '\\' }) return null
            val uri = try { URI(rawUrl) } catch (_: Exception) { return null }
            return uri.takeIf(::isPublicHttpsUri)
        }

        internal fun classifyCue(rawUrl: String): Pair<TaskMethod, String>? {
            val uri = isPublicHttpsUrl(rawUrl) ?: return null
            val path = (uri.path ?: uri.rawPath).orEmpty().lowercase(Locale.ROOT)
            val result = when {
                path.endsWith(".m3u8") -> TaskMethod.STREAM to "application/vnd.apple.mpegurl"
                path.endsWith(".mp4") -> TaskMethod.DIRECT to "video/mp4"
                path.endsWith(".mov") -> TaskMethod.DIRECT to "video/quicktime"
                path.endsWith(".webm") -> TaskMethod.DIRECT to "video/webm"
                else -> return null
            }
            if (isAdAnalyticsOrPixel(uri, path)) return null
            return result
        }

        private fun isAdAnalyticsOrPixel(uri: URI, lowerPath: String): Boolean {
            val host = uri.host.orEmpty().lowercase(Locale.ROOT).trimEnd('.')
            if (AD_HOST_SUFFIXES.any { host == it || host.endsWith(".$it") }) return true
            val labels = host.split('.')
            if (labels.any { label ->
                    label in AD_HOST_LABELS || label.startsWith("ad-") ||
                        label.startsWith("ads-") || label.startsWith("adx-") ||
                        label.startsWith("pixel-") || label.startsWith("track-")
                }) return true
            val segments = lowerPath.split('/')
            if (segments.any { it in AD_PATH_SEGMENTS }) return true
            val query = uri.rawQuery.orEmpty().lowercase(Locale.ROOT)
            if (query.isNotEmpty()) {
                for (pair in query.split('&')) {
                    if (pair in AD_QUERY_PAIRS) return true
                    val key = pair.substringBefore('=')
                    if (key in AD_QUERY_KEYS) return true
                }
            }
            return false
        }
    }
}
