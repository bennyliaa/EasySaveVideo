package com.easysavevideo.app.save

import com.easysavevideo.app.browser.DocumentMediaCueStore
import com.easysavevideo.app.browser.ObservedMediaCue
import com.easysavevideo.core.model.TaskMethod
import java.net.URI
import java.util.Locale

data class PageDomVideoSnapshot(
    val url: String,
    val type: String = "",
    val videoIndex: Int = 1,
    val width: Int? = null,
    val height: Int? = null,
    val durationMillis: Long? = null,
    val expectedAudio: Boolean = false,
    val protected: Boolean = false,
    val playing: Boolean = false,
    val readyState: Int = 0,
    val rectArea: Long = 0L,
    val inAdContainer: Boolean = false,
    val isBlob: Boolean = false,
    val title: String? = null,
) {
    override fun toString() = "PageDomVideoSnapshot([redacted])"
}

data class PageJsonLdVideoItem(
    val contentUrl: String? = null,
    val embedUrl: String? = null,
    val encodingFormat: String? = null,
    val durationMillis: Long? = null,
    val width: Int? = null,
    val height: Int? = null,
    val name: String? = null,
) {
    override fun toString() = "PageJsonLdVideoItem([redacted])"
}

data class PageDetectionSnapshot(
    val pageUrl: String,
    val domItems: List<PageDomVideoSnapshot> = emptyList(),
    val jsonLdItems: List<PageJsonLdVideoItem> = emptyList(),
    val observedCues: List<ObservedMediaCue> = emptyList(),
) {
    override fun toString() = "PageDetectionSnapshot([redacted])"
}

data class PageAdaptedCandidate(
    val url: String,
    val mimeType: String? = null,
    val method: TaskMethod,
    val supported: Boolean,
    val videoIndex: Int = 1,
    val width: Int? = null,
    val height: Int? = null,
    val durationMillis: Long? = null,
    val expectedAudio: Boolean = false,
    val priorityBoost: Int = 0,
) {
    override fun toString() = "PageAdaptedCandidate([redacted])"
}

/** Pure local snapshot/JSON-LD/cue enrichment SPI. Never performs network I/O or bypasses DRM. */
interface PageSiteAdapter {
    val id: String
    fun supports(pageUrl: String): Boolean
    fun enrich(snapshot: PageDetectionSnapshot): List<PageAdaptedCandidate>
}

internal enum class MediaFormatKind { HLS_STREAM, DIRECT_MP4, UNSUPPORTED_CONTAINER }

internal fun classifyMediaFormat(url: String, mimeHint: String?, allowBlankExtension: Boolean): MediaFormatKind? {
    val uri = try { URI(url) } catch (_: Exception) { return null }
    val path = (uri.path ?: uri.rawPath).orEmpty().lowercase(Locale.ROOT)
    val mime = mimeHint.orEmpty().lowercase(Locale.ROOT).substringBefore(';').trim()
    val hlsMime = mime in setOf(
        "application/vnd.apple.mpegurl",
        "application/x-mpegurl",
        "audio/mpegurl",
        "audio/x-mpegurl",
    )
    if (hlsMime || path.endsWith(".m3u8")) return MediaFormatKind.HLS_STREAM
    if (path.endsWith(".mpd") || path.endsWith(".webm") || path.endsWith(".mov") ||
        mime in setOf("application/dash+xml", "video/webm", "video/quicktime")
    ) {
        return MediaFormatKind.UNSUPPORTED_CONTAINER
    }
    if (mime == "video/mp4" || mime == "application/mp4" || path.endsWith(".mp4")) {
        return MediaFormatKind.DIRECT_MP4
    }
    if (allowBlankExtension && mime.isBlank()) return MediaFormatKind.DIRECT_MP4
    return null
}

internal fun PageDetectionSnapshot.hasProtectedPrimaryVideo(): Boolean {
    if (domItems.isEmpty()) return false
    val nonAd = domItems.filterNot { it.inAdContainer }
    return if (nonAd.isNotEmpty()) nonAd.any { it.protected } else domItems.all { it.protected }
}

internal fun PageDetectionSnapshot.primaryNonAdVideo(): PageDomVideoSnapshot? =
    domItems
        .filterNot { it.inAdContainer }
        .maxWithOrNull(
            compareBy<PageDomVideoSnapshot>(
                { !it.protected },
                { it.playing },
                { !(it.rectArea in 1L until 400L) },
                { it.rectArea },
                { (it.width ?: 0).toLong() * (it.height ?: 0).toLong() },
                { it.readyState },
            ),
        )
        ?: domItems.firstOrNull()

internal fun parseIsoOrNumericDurationMillis(raw: String?): Long? {
    val trimmed = raw?.trim()?.takeIf { it.length in 1..64 } ?: return null
    trimmed.toDoubleOrNull()?.let { seconds ->
        if (!seconds.isFinite() || seconds <= 0.0 || seconds > MAX_DURATION_SECONDS) return null
        return (seconds * 1000.0).toLong().takeIf { it > 0L }
    }
    if (!trimmed.startsWith("P", ignoreCase = true)) return null
    val upper = trimmed.uppercase(Locale.ROOT)
    var index = 1
    var inTime = false
    var totalSeconds = 0.0
    var seenUnit = false
    while (index < upper.length) {
        if (upper[index] == 'T') {
            if (inTime) return null
            inTime = true
            index++
            continue
        }
        val numStart = index
        var dotSeen = false
        while (index < upper.length && (upper[index] in '0'..'9' || (upper[index] == '.' && !dotSeen))) {
            if (upper[index] == '.') dotSeen = true
            index++
        }
        if (index == numStart || index >= upper.length) return null
        val value = upper.substring(numStart, index).toDoubleOrNull() ?: return null
        if (!value.isFinite() || value < 0.0) return null
        val unit = upper[index++]
        val multiplier = when {
            !inTime && unit == 'D' -> 86_400.0
            inTime && unit == 'H' -> 3_600.0
            inTime && unit == 'M' -> 60.0
            inTime && unit == 'S' -> 1.0
            else -> return null
        }
        seenUnit = true
        totalSeconds += value * multiplier
        if (!totalSeconds.isFinite() || totalSeconds > MAX_DURATION_SECONDS) return null
    }
    if (!seenUnit || totalSeconds <= 0.0) return null
    return (totalSeconds * 1000.0).toLong().takeIf { it > 0L }
}

private const val MAX_DURATION_SECONDS = 86_400.0 * 365.0

class JsonLdVideoSiteAdapter : PageSiteAdapter {
    override val id: String = "json_ld_video"

    override fun supports(pageUrl: String): Boolean =
        DocumentMediaCueStore.isPublicHttpsUrl(pageUrl) != null

    override fun enrich(snapshot: PageDetectionSnapshot): List<PageAdaptedCandidate> {
        if (snapshot.hasProtectedPrimaryVideo() || snapshot.jsonLdItems.isEmpty()) return emptyList()
        val primary = snapshot.primaryNonAdVideo()
        val out = ArrayList<PageAdaptedCandidate>(snapshot.jsonLdItems.size)
        val seen = HashSet<String>()
        for (item in snapshot.jsonLdItems) {
            val rawUrl = item.contentUrl?.substringBefore('#')?.takeIf { it.isNotEmpty() } ?: continue
            if (DocumentMediaCueStore.isPublicHttpsUrl(rawUrl) == null) continue
            val kind = classifyMediaFormat(rawUrl, item.encodingFormat, allowBlankExtension = false) ?: continue
            if (!seen.add(rawUrl)) continue
            out.add(
                PageAdaptedCandidate(
                    url = rawUrl,
                    mimeType = item.encodingFormat?.takeIf { it.isNotBlank() },
                    method = if (kind == MediaFormatKind.HLS_STREAM) TaskMethod.STREAM else TaskMethod.DIRECT,
                    supported = kind == MediaFormatKind.HLS_STREAM || kind == MediaFormatKind.DIRECT_MP4,
                    videoIndex = primary?.videoIndex ?: 1,
                    width = item.width ?: primary?.width,
                    height = item.height ?: primary?.height,
                    durationMillis = item.durationMillis ?: primary?.durationMillis,
                    expectedAudio = primary?.expectedAudio ?: false,
                    priorityBoost = if (kind == MediaFormatKind.UNSUPPORTED_CONTAINER) 0 else 5,
                ),
            )
        }
        return out
    }
}

class PeerTubeSiteAdapter : PageSiteAdapter {
    override val id: String = "peertube"

    override fun supports(pageUrl: String): Boolean {
        val uri = DocumentMediaCueStore.isPublicHttpsUrl(pageUrl) ?: return false
        val path = uri.path.orEmpty().lowercase(Locale.ROOT)
        return path.startsWith("/w/") && path.length > 3 ||
            path.startsWith("/videos/watch/") && path.length > 14 ||
            path.startsWith("/videos/embed/") && path.length > 14
    }

    override fun enrich(snapshot: PageDetectionSnapshot): List<PageAdaptedCandidate> {
        if (!supports(snapshot.pageUrl) || snapshot.hasProtectedPrimaryVideo()) return emptyList()
        val primary = snapshot.primaryNonAdVideo()
        val fallbackLd = snapshot.jsonLdItems.firstOrNull()
        val width = primary?.width ?: fallbackLd?.width
        val height = primary?.height ?: fallbackLd?.height
        val duration = primary?.durationMillis ?: fallbackLd?.durationMillis
        val audio = primary?.expectedAudio ?: false
        val videoIndex = primary?.videoIndex ?: 1

        val out = ArrayList<PageAdaptedCandidate>()
        val seen = HashSet<String>()

        fun consider(rawUrl: String, mimeHint: String?) {
            val clean = rawUrl.substringBefore('#')
            if (DocumentMediaCueStore.isPublicHttpsUrl(clean) == null) return
            val lower = clean.lowercase(Locale.ROOT)
            val isPeerTubeMedia = "/streaming-playlists/hls/" in lower ||
                "/static/webseed/" in lower ||
                "/download/videos/" in lower
            if (!isPeerTubeMedia) return
            val kind = classifyMediaFormat(clean, mimeHint, allowBlankExtension = false) ?: return
            if (!seen.add(clean)) return
            val boost = when {
                kind == MediaFormatKind.HLS_STREAM && lower.endsWith("/master.m3u8") -> 25
                kind == MediaFormatKind.HLS_STREAM -> 12
                kind == MediaFormatKind.DIRECT_MP4 -> 15
                else -> 0
            }
            out.add(
                PageAdaptedCandidate(
                    url = clean,
                    mimeType = mimeHint,
                    method = if (kind == MediaFormatKind.HLS_STREAM) TaskMethod.STREAM else TaskMethod.DIRECT,
                    supported = kind == MediaFormatKind.HLS_STREAM || kind == MediaFormatKind.DIRECT_MP4,
                    videoIndex = videoIndex,
                    width = width,
                    height = height,
                    durationMillis = duration,
                    expectedAudio = audio,
                    priorityBoost = boost,
                ),
            )
        }

        for (cue in snapshot.observedCues) consider(cue.url, cue.mimeHint)
        for (ld in snapshot.jsonLdItems) ld.contentUrl?.let { consider(it, ld.encodingFormat) }
        return out
    }
}

class ArchiveOrgSiteAdapter : PageSiteAdapter {
    override val id: String = "archive_org"

    override fun supports(pageUrl: String): Boolean {
        val uri = DocumentMediaCueStore.isPublicHttpsUrl(pageUrl) ?: return false
        val host = uri.host.orEmpty().lowercase(Locale.ROOT).trimEnd('.')
        val path = uri.path.orEmpty().lowercase(Locale.ROOT)
        val isArchiveHost = host == "archive.org" || host.endsWith(".archive.org")
        return isArchiveHost && (path.startsWith("/details/") || path.startsWith("/embed/"))
    }

    override fun enrich(snapshot: PageDetectionSnapshot): List<PageAdaptedCandidate> {
        if (!supports(snapshot.pageUrl) || snapshot.hasProtectedPrimaryVideo()) return emptyList()
        val primary = snapshot.primaryNonAdVideo()
        val fallbackLd = snapshot.jsonLdItems.firstOrNull()
        val width = primary?.width ?: fallbackLd?.width
        val height = primary?.height ?: fallbackLd?.height
        val duration = primary?.durationMillis ?: fallbackLd?.durationMillis
        val audio = primary?.expectedAudio ?: false
        val videoIndex = primary?.videoIndex ?: 1

        val out = ArrayList<PageAdaptedCandidate>()
        val seen = HashSet<String>()

        fun consider(rawUrl: String, mimeHint: String?) {
            val clean = rawUrl.substringBefore('#')
            val uri = DocumentMediaCueStore.isPublicHttpsUrl(clean) ?: return
            val host = uri.host.orEmpty().lowercase(Locale.ROOT).trimEnd('.')
            val path = uri.path.orEmpty().lowercase(Locale.ROOT)
            if (!(host == "archive.org" || host.endsWith(".archive.org")) || "/download/" !in path) return
            val kind = classifyMediaFormat(clean, mimeHint, allowBlankExtension = false) ?: return
            if (!seen.add(clean)) return
            val boost = when {
                kind == MediaFormatKind.DIRECT_MP4 && (path.endsWith("_512kb.mp4") || path.endsWith(".ia.mp4")) -> 5
                kind == MediaFormatKind.DIRECT_MP4 -> 25
                kind == MediaFormatKind.HLS_STREAM -> 15
                else -> 0
            }
            out.add(
                PageAdaptedCandidate(
                    url = clean,
                    mimeType = mimeHint,
                    method = if (kind == MediaFormatKind.HLS_STREAM) TaskMethod.STREAM else TaskMethod.DIRECT,
                    supported = kind == MediaFormatKind.HLS_STREAM || kind == MediaFormatKind.DIRECT_MP4,
                    videoIndex = videoIndex,
                    width = width,
                    height = height,
                    durationMillis = duration,
                    expectedAudio = audio,
                    priorityBoost = boost,
                ),
            )
        }

        for (cue in snapshot.observedCues) consider(cue.url, cue.mimeHint)
        for (ld in snapshot.jsonLdItems) ld.contentUrl?.let { consider(it, ld.encodingFormat) }
        return out
    }
}

object PageSiteAdapterRegistry {
    val defaults: List<PageSiteAdapter> = listOf(
        JsonLdVideoSiteAdapter(),
        PeerTubeSiteAdapter(),
        ArchiveOrgSiteAdapter(),
    )
}
