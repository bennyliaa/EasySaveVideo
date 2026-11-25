package com.easysavevideo.app.browser

import com.easysavevideo.core.model.TaskMethod
import com.easysavevideo.save.network.HttpsRequestPolicy
import java.net.URI
import java.net.URLDecoder
import java.util.Locale

enum class CueConfidence {
    CONFIRMED_EXT,
    SEMANTIC_HINT,
    HEADER_HINT,
}

/** Ephemeral in-memory passive media request cue. Never persisted, logged, or re-fetched here. */
data class ObservedMediaCue(
    val url: String,
    val method: TaskMethod,
    val mimeHint: String? = null,
    val observedAtMillis: Long,
    val confidence: CueConfidence = CueConfidence.CONFIRMED_EXT,
    val referer: String? = null,
    val origin: String? = null,
    val isMainFrame: Boolean = true,
    val masterHint: Boolean = false,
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
        requestHeaders: Map<String, String>? = null,
        isMainFrame: Boolean = false,
        responseHeaders: Map<String, String>? = null,
    ): ObservedMediaCue? {
        if (tabId.isEmpty()) return null
        val classified = classifyCueDetailed(url, requestHeaders, isMainFrame, responseHeaders) ?: return null
        val referer = sanitizePublicHttpsReferer(headerValue(requestHeaders, "Referer"))
        val origin = sanitizePublicHttpsOrigin(headerValue(requestHeaders, "Origin"))
        val cue = ObservedMediaCue(
            url = url,
            method = classified.method,
            mimeHint = classified.mimeHint,
            observedAtMillis = observedAtMillis,
            confidence = classified.confidence,
            referer = referer,
            origin = origin,
            isMainFrame = isMainFrame,
            masterHint = classified.masterHint,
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
            return mergeOrInsertLocked(list, cue)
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
                mergeOrInsertLocked(target, cue)
            }
        }
    }

    private fun mergeOrInsertLocked(list: MutableList<ObservedMediaCue>, incoming: ObservedMediaCue): ObservedMediaCue? {
        val existingIdx = list.indexOfFirst { it.url == incoming.url }
        if (existingIdx >= 0) {
            val existing = list[existingIdx]
            val incomingHigher = incoming.confidence.ordinal < existing.confidence.ordinal ||
                (incoming.confidence == existing.confidence && existing.method == TaskMethod.DIRECT && incoming.method == TaskMethod.STREAM)
            val merged = existing.copy(
                method = if (incomingHigher) incoming.method else existing.method,
                mimeHint = if (incomingHigher) incoming.mimeHint ?: existing.mimeHint else existing.mimeHint ?: incoming.mimeHint,
                confidence = if (incomingHigher) incoming.confidence else existing.confidence,
                referer = existing.referer ?: incoming.referer,
                origin = existing.origin ?: incoming.origin,
                isMainFrame = existing.isMainFrame && incoming.isMainFrame,
                masterHint = existing.masterHint || incoming.masterHint,
            )
            if (merged != existing) {
                list[existingIdx] = merged
            }
            return merged
        }
        if (list.size < MAX_CUES_PER_DOCUMENT) {
            list.add(incoming)
            return incoming
        }
        if (incoming.confidence == CueConfidence.CONFIRMED_EXT || incoming.masterHint) {
            val evictIdx = list.indexOfFirst { it.confidence == CueConfidence.HEADER_HINT }
            if (evictIdx >= 0) {
                list.removeAt(evictIdx)
                list.add(incoming)
                return incoming
            }
        }
        return null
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

        private const val MAX_HEADER_URL_LENGTH = 2048

        private val REJECTED_EXTENSIONS = setOf(
            ".ts", ".m4s", ".m4f", ".aac", ".vtt", ".srt", ".key", ".mpd", ".m3u",
            ".js", ".mjs", ".css", ".html", ".htm", ".xhtml", ".json", ".xml",
            ".png", ".jpg", ".jpeg", ".gif", ".webp", ".svg", ".ico", ".bmp", ".avif",
            ".woff", ".woff2", ".ttf", ".otf", ".eot",
            ".pdf", ".zip", ".gz", ".tar", ".rar", ".7z",
            ".mp3", ".m4a", ".ogg", ".wav", ".flac", ".txt", ".wasm", ".map",
        )

        private val SEMANTIC_STREAM_SEGMENTS = setOf("hls", "manifest", "playlist")

        internal data class CueClassification(
            val method: TaskMethod,
            val mimeHint: String?,
            val confidence: CueConfidence,
            val masterHint: Boolean = false,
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

        internal fun sanitizePublicHttpsReferer(raw: String?): String? {
            if (raw == null || raw.any { it < ' ' || it == '\u007f' || it == '\\' }) return null
            val candidate = raw.trim()
            if (candidate.length !in 1..MAX_HEADER_URL_LENGTH) return null
            return if (isPublicHttpsUrl(candidate) != null) candidate else null
        }

        internal fun sanitizePublicHttpsOrigin(raw: String?): String? {
            if (raw == null || raw.any { it < ' ' || it == '\u007f' || it == '\\' }) return null
            val candidate = raw.trim()
            if (candidate.length !in 1..MAX_HEADER_URL_LENGTH) return null
            val uri = isPublicHttpsUrl(candidate) ?: return null
            if (!uri.rawPath.isNullOrEmpty() || uri.rawQuery != null) return null
            return candidate
        }

        internal fun isRejectedAssetOrSegmentUrl(rawUrl: String): Boolean {
            val uri = isPublicHttpsUrl(rawUrl) ?: return true
            val lowerPath = (uri.path ?: uri.rawPath).orEmpty().lowercase(Locale.ROOT)
            val lastSegment = lowerPath.substringAfterLast('/')
            val segmentBase = lastSegment.substringBefore(';').substringBefore(',')
            return isRejectedAssetOrSegmentPath(lowerPath, segmentBase) || isAdAnalyticsOrPixel(uri, lowerPath)
        }

        internal fun classifyCue(rawUrl: String): Pair<TaskMethod, String>? {
            val detailed = classifyCueDetailed(rawUrl, requestHeaders = null, isMainFrame = true) ?: return null
            if (detailed.confidence != CueConfidence.CONFIRMED_EXT) return null
            val mime = detailed.mimeHint ?: return null
            return detailed.method to mime
        }

        internal fun classifyCueDetailed(
            rawUrl: String,
            requestHeaders: Map<String, String>? = null,
            isMainFrame: Boolean = true,
            responseHeaders: Map<String, String>? = null,
        ): CueClassification? {
            val uri = isPublicHttpsUrl(rawUrl) ?: return null
            val lowerPath = (uri.path ?: uri.rawPath).orEmpty().lowercase(Locale.ROOT)
            if (isAdAnalyticsOrPixel(uri, lowerPath)) return null

            val lastSegment = lowerPath.substringAfterLast('/')
            val segmentBase = lastSegment.substringBefore(';').substringBefore(',')
            if (isRejectedAssetOrSegmentPath(lowerPath, segmentBase)) return null

            val masterHint = isMasterPathHint(lowerPath, segmentBase)

            val responseContentType = headerValue(responseHeaders, "Content-Type")
                ?.lowercase(Locale.ROOT)?.substringBefore(';')?.trim()
            if (responseContentType != null && responseContentType.isNotEmpty()) {
                val rejectedResponseType = responseContentType.startsWith("text/") ||
                    responseContentType.startsWith("image/") ||
                    responseContentType.startsWith("font/") ||
                    responseContentType.startsWith("audio/") ||
                    responseContentType == "video/mp2t" ||
                    responseContentType == "application/xhtml+xml" ||
                    responseContentType == "application/javascript" ||
                    responseContentType == "application/x-javascript" ||
                    responseContentType == "application/json" ||
                    responseContentType == "application/xml" ||
                    responseContentType == "application/pdf" ||
                    responseContentType == "application/dash+xml"
                if (rejectedResponseType) return null
            }

            // Tier A: confirmed media extension on the terminal path segment.
            val extToken = segmentBase.substringBefore('&')
            val confirmedExt = when {
                extToken.endsWith(".m3u8") -> CueClassification(TaskMethod.STREAM, "application/vnd.apple.mpegurl", CueConfidence.CONFIRMED_EXT, masterHint)
                extToken.endsWith(".mp4") -> CueClassification(TaskMethod.DIRECT, "video/mp4", CueConfidence.CONFIRMED_EXT, false)
                extToken.endsWith(".mov") -> CueClassification(TaskMethod.DIRECT, "video/quicktime", CueConfidence.CONFIRMED_EXT, false)
                extToken.endsWith(".webm") -> CueClassification(TaskMethod.DIRECT, "video/webm", CueConfidence.CONFIRMED_EXT, false)
                else -> null
            }
            if (confirmedExt != null) return confirmedExt

            // Response Content-Type promotion from real GeckoView webRequest headers.
            if (responseContentType != null && !isMainFrame) {
                when {
                    responseContentType == "application/vnd.apple.mpegurl" || responseContentType == "application/x-mpegurl" ->
                        return CueClassification(TaskMethod.STREAM, "application/vnd.apple.mpegurl", CueConfidence.CONFIRMED_EXT, masterHint)
                    responseContentType == "video/mp4" ->
                        return CueClassification(TaskMethod.DIRECT, "video/mp4", CueConfidence.CONFIRMED_EXT, false)
                    responseContentType == "video/quicktime" ->
                        return CueClassification(TaskMethod.DIRECT, "video/quicktime", CueConfidence.CONFIRMED_EXT, false)
                    responseContentType == "video/webm" ->
                        return CueClassification(TaskMethod.DIRECT, "video/webm", CueConfidence.CONFIRMED_EXT, false)
                    responseContentType.startsWith("video/") ->
                        return CueClassification(TaskMethod.DIRECT, responseContentType, CueConfidence.HEADER_HINT, false)
                }
            }

            val accept = headerValue(requestHeaders, "Accept")?.lowercase(Locale.ROOT)
            val hasExplicitVideoOrHlsAccept = accept != null && (
                accept.contains("video/") ||
                    accept.contains("application/vnd.apple.mpegurl") ||
                    accept.contains("application/x-mpegurl")
                )
            val nonVideoAccept = accept != null && !hasExplicitVideoOrHlsAccept && (
                accept.contains("text/html") ||
                    accept.contains("application/xhtml+xml") ||
                    accept.contains("text/css") ||
                    accept.contains("javascript") ||
                    accept.contains("image/") ||
                    accept.contains("font/") ||
                    accept.contains("audio/") ||
                    accept.contains("application/pdf") ||
                    accept.contains("application/json") ||
                    accept.contains("application/dash+xml")
                )
            if (nonVideoAccept) return null
            if (isMainFrame && requestHeaders != null && !hasExplicitVideoOrHlsAccept) {
                // Main-frame document requests without explicit media Accept are HTML navigations.
                return null
            }

            // Tier B: query parameter and semantic path hints.
            classifySemanticQuery(uri.rawQuery, masterHint)?.let { return it }

            val segments = lowerPath.split('/').filter { it.isNotEmpty() }
            if (segments.any { it in SEMANTIC_STREAM_SEGMENTS }) {
                return CueClassification(TaskMethod.STREAM, null, CueConfidence.SEMANTIC_HINT, masterHint)
            }
            if (lastSegment == "videoplayback" || "videoplayback" in segments) {
                return CueClassification(TaskMethod.DIRECT, null, CueConfidence.SEMANTIC_HINT, false)
            }

            // Tier C: request header hints (Accept media type or Range requests on non-root resources).
            if (requestHeaders != null) {
                val range = headerValue(requestHeaders, "Range")?.lowercase(Locale.ROOT)?.trim()
                val hasByteRange = range != null && range.startsWith("bytes=")
                val hlsAccept = accept != null && (
                    accept.contains("application/vnd.apple.mpegurl") ||
                        accept.contains("application/x-mpegurl")
                    )
                val videoAccept = accept != null && accept.contains("video/") && !accept.contains("video/mp2t")
                if (hlsAccept) {
                    return CueClassification(TaskMethod.STREAM, null, CueConfidence.HEADER_HINT, masterHint)
                }
                if (videoAccept) {
                    return CueClassification(TaskMethod.DIRECT, null, CueConfidence.HEADER_HINT, false)
                }
                if (hasByteRange && (lowerPath.length > 1 || !uri.rawQuery.isNullOrEmpty())) {
                    return CueClassification(TaskMethod.DIRECT, null, CueConfidence.HEADER_HINT, false)
                }
            }

            return null
        }

        private fun isRejectedAssetOrSegmentPath(lowerPath: String, segmentBase: String): Boolean {
            if (REJECTED_EXTENSIONS.any { segmentBase.endsWith(it) || lowerPath.endsWith(it) }) return true
            if (segmentBase.contains(".ts.") || segmentBase.contains(".m4s.")) return true
            return false
        }

        private fun isMasterPathHint(lowerPath: String, segmentBase: String): Boolean {
            val fileBase = segmentBase.substringBeforeLast('.')
            return fileBase == "master" || fileBase == "playlist" || fileBase == "index" ||
                fileBase.startsWith("master_") || fileBase.startsWith("master-") ||
                lowerPath.endsWith("/master") || lowerPath.endsWith("/playlist")
        }

        private fun classifySemanticQuery(rawQuery: String?, masterHint: Boolean): CueClassification? {
            if (rawQuery.isNullOrEmpty()) return null
            for (pair in rawQuery.split('&')) {
                val eq = pair.indexOf('=')
                if (eq <= 0) continue
                val key = decodeQueryComponent(pair.substring(0, eq)).lowercase(Locale.ROOT)
                val value = decodeQueryComponent(pair.substring(eq + 1)).lowercase(Locale.ROOT).substringBefore(';').trim()
                when (key) {
                    "format", "type", "ext" -> when (value) {
                        "hls", "m3u8" -> return CueClassification(TaskMethod.STREAM, "application/vnd.apple.mpegurl", CueConfidence.SEMANTIC_HINT, masterHint)
                        "mp4" -> return CueClassification(TaskMethod.DIRECT, "video/mp4", CueConfidence.SEMANTIC_HINT, false)
                    }
                    "mime", "mime_type", "content_type" -> when {
                        value.contains("mpegurl") -> return CueClassification(TaskMethod.STREAM, "application/vnd.apple.mpegurl", CueConfidence.SEMANTIC_HINT, masterHint)
                        value == "video/mp4" || value == "application/mp4" -> return CueClassification(TaskMethod.DIRECT, "video/mp4", CueConfidence.SEMANTIC_HINT, false)
                        value.startsWith("video/") && value != "video/mp2t" -> return CueClassification(TaskMethod.DIRECT, value, CueConfidence.SEMANTIC_HINT, false)
                    }
                }
            }
            return null
        }

        private fun decodeQueryComponent(raw: String): String =
            if ('%' !in raw && '+' !in raw) raw
            else try {
                URLDecoder.decode(raw, Charsets.UTF_8.name())
            } catch (_: Exception) {
                raw
            }

        private fun headerValue(headers: Map<String, String>?, name: String): String? {
            if (headers.isNullOrEmpty()) return null
            return headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value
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
