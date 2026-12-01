package com.easysavevideo.discovery

import com.easysavevideo.core.model.PageAddress
import java.net.URI
import java.util.Locale

/** Conservative identity: strip tracking params, normalize site aliases, retain video identity params. */
object ResultNormalizer {
    private val TRACKING_PARAMS = setOf("fbclid", "gclid", "spm", "vd_source", "si", "feature", "ref_src")
    private val YOUTUBE_HOSTS = setOf("youtube.com", "www.youtube.com", "m.youtube.com", "music.youtube.com", "youtube-nocookie.com")
    private val BILIBILI_HOSTS = setOf("bilibili.com", "www.bilibili.com", "m.bilibili.com")
    private val YOUTUBE_ID_REGEX = Regex("[A-Za-z0-9_-]{1,64}")
    private val BILIBILI_BV_REGEX = Regex("BV[A-Za-z0-9]{4,32}")
    private val MSN_VI_REGEX = Regex("vi-[A-Za-z0-9_-]{6,32}")
    private val UUID_REGEX = Regex("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}")
    private val PART_INDEX_REGEX = Regex("[0-9]{1,4}")

    private data class SiteAlias(val namespace: String, val videoId: String, val aliasUrls: Set<String>)

    fun canonicalUrl(value: String): String? = canonicalize(value, stripTracking = true)

    fun canonicalAssetUrl(value: String): String? = canonicalize(value, stripTracking = false)

    private fun canonicalize(value: String, stripTracking: Boolean): String? { return try {
        if (!isWellFormedUnicode(value)) return null
        PageAddress(value)
        val uri = URI(value)
        val scheme = uri.scheme.lowercase(Locale.ROOT)
        val host = uri.host?.lowercase(Locale.ROOT) ?: return null
        if (uri.rawUserInfo != null || host.isBlank()) return null
        val port = if ((scheme == "https" && uri.port == 443) || (scheme == "http" && uri.port == 80)) -1 else uri.port
        val path = uri.rawPath.orEmpty().ifEmpty { "/" }
        val query = if (stripTracking) stripTrackingParams(uri.rawQuery) else uri.rawQuery
        "$scheme://$host${if (port == -1) "" else ":$port"}$path" +
            (query?.let { "?$it" } ?: "") + (uri.rawFragment?.let { "#$it" } ?: "")
    } catch (_: IllegalArgumentException) { null } catch (_: java.net.URISyntaxException) { null } }

    fun normalize(raw: RawVideoResult, providerId: String, filters: SearchFilters = SearchFilters()): VideoSearchResult? {
        if (!raw.videoConfirmed) return null
        if (raw.validationConfidence !in 0..100) return null
        if (listOfNotNull(raw.title, raw.sourceName, raw.sourceNamespace, raw.sourceVideoId, raw.description).any { !isWellFormedUnicode(it) }) return null
        try { RightsCodec.validate(raw.rights) } catch (_: IllegalArgumentException) { return null }
        val url = canonicalUrl(raw.pageUrl) ?: return null
        if (raw.title?.length?.let { it > 512 } == true || raw.sourceName?.length?.let { it > 128 } == true ||
            raw.description?.length?.let { it > 4096 } == true || raw.sourceNamespace?.length?.let { it > 128 } == true ||
            raw.sourceVideoId?.length?.let { it > 512 } == true || raw.durationMs?.let { it < 0 } == true ||
            raw.publishedAtEpochMillis?.let { it < 0 } == true) return null
        val rawNamespace = raw.sourceNamespace?.trim()?.takeIf { it.isNotEmpty() }?.lowercase(Locale.ROOT)
        val rawVideoId = raw.sourceVideoId?.trim()?.takeIf { it.isNotEmpty() }
        val siteAlias = extractSiteAlias(url)
        val namespace = rawNamespace ?: siteAlias?.namespace
        val videoId = when {
            rawVideoId != null && (rawNamespace ?: siteAlias?.namespace) == "peertube" && UUID_REGEX.matches(rawVideoId) ->
                rawVideoId.lowercase(Locale.ROOT)
            rawVideoId != null -> rawVideoId
            else -> siteAlias?.videoId
        }
        if (filters.sourceNamespaces.isNotEmpty() && namespace !in filters.sourceNamespaces.map { it.lowercase(Locale.ROOT) }) return null
        val duration = raw.durationMs?.takeIf { it > 0 }
        if (duration == null && !filters.includeUnknownDuration) return null
        if (duration != null && (filters.minimumDurationMs?.let { duration < it } == true || filters.maximumDurationMs?.let { duration > it } == true)) return null
        if (clean(raw.sourceName) == null && URI(url).host.length > 128) return null
        val urlIdentity = digest(framed("url-v1", url))
        val sourceIdentity = if (namespace != null && videoId != null) digest(framed("source-v1", namespace, videoId)) else null
        val siteSourceIdentity = siteAlias?.let { digest(framed("source-v1", it.namespace, it.videoId)) }
        val identity = when {
            rawNamespace != null && rawVideoId != null -> sourceIdentity!!
            siteSourceIdentity != null -> siteSourceIdentity
            sourceIdentity != null -> sourceIdentity
            else -> urlIdentity
        }
        val aliases = linkedSetOf<String>().apply {
            add(identity)
            add(urlIdentity)
            sourceIdentity?.let(::add)
            siteSourceIdentity?.let(::add)
            siteAlias?.aliasUrls?.forEach { add(digest(framed("url-v1", it))) }
        }
        return VideoSearchResult(
            fingerprint = identity,
            canonicalPageUrl = url,
            title = clean(raw.title),
            sourceName = clean(raw.sourceName) ?: URI(url).host,
            sourceNamespace = namespace,
            sourceVideoId = videoId,
            thumbnailUrl = raw.thumbnailUrl?.let(::canonicalAssetUrl),
            durationMs = duration,
            description = clean(raw.description),
            publishedAtEpochMillis = raw.publishedAtEpochMillis,
            provenance = setOf(providerId),
            identityAliases = aliases.toSet(),
            rights = raw.rights.detached(),
            validationLevel = raw.validationLevel,
            validationConfidence = raw.validationConfidence,
        )
    }

    private fun stripTrackingParams(rawQuery: String?): String? {
        if (rawQuery == null) return null
        if (rawQuery.isEmpty()) return ""
        val kept = rawQuery.split('&').filter { part ->
            if (part.isEmpty()) false else !isTrackingParam(part.substringBefore('='))
        }
        return if (kept.isEmpty()) null else kept.joinToString("&")
    }

    private fun isTrackingParam(rawName: String): Boolean {
        val key = rawName.lowercase(Locale.ROOT)
        return key.startsWith("utm_") || key in TRACKING_PARAMS
    }

    private fun extractSiteAlias(canonicalUrl: String): SiteAlias? {
        val uri = try { URI(canonicalUrl) } catch (_: Exception) { return null }
        val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return null
        if (scheme != "https" && scheme != "http") return null
        if (uri.port != -1) return null
        val host = uri.host?.lowercase(Locale.ROOT) ?: return null
        val path = uri.rawPath.orEmpty()
        return extractYouTubeAlias(host, path, uri.rawQuery)
            ?: extractBilibiliAlias(host, path, uri.rawQuery)
            ?: extractMsnVideoAlias(host, path)
            ?: extractPeerTubeAlias(scheme, host, path)
    }

    private fun extractMsnVideoAlias(host: String, path: String): SiteAlias? {
        if (host != "msn.com" && host != "www.msn.com") return null
        val tail = path.trimEnd('/').substringAfterLast('/')
        if (!MSN_VI_REGEX.matches(tail)) return null
        return SiteAlias(namespace = "msn", videoId = tail, aliasUrls = emptySet())
    }

    private fun extractYouTubeAlias(host: String, path: String, rawQuery: String?): SiteAlias? {
        val id = when {
            host == "youtu.be" -> singleSegmentAfter(path, "/")?.takeIf { YOUTUBE_ID_REGEX.matches(it) }
            host in YOUTUBE_HOSTS && (path == "/watch" || path == "/watch/") ->
                queryParam(rawQuery, "v")?.takeIf { YOUTUBE_ID_REGEX.matches(it) }
            host in YOUTUBE_HOSTS && path.startsWith("/embed/") ->
                singleSegmentAfter(path, "/embed/")?.takeIf { YOUTUBE_ID_REGEX.matches(it) }
            host in YOUTUBE_HOSTS && path.startsWith("/shorts/") ->
                singleSegmentAfter(path, "/shorts/")?.takeIf { YOUTUBE_ID_REGEX.matches(it) }
            else -> null
        } ?: return null
        return SiteAlias(
            namespace = "youtube",
            videoId = id,
            aliasUrls = setOf("https://www.youtube.com/watch?v=$id", "https://youtu.be/$id"),
        )
    }

    private fun extractBilibiliAlias(host: String, path: String, rawQuery: String?): SiteAlias? {
        if (host !in BILIBILI_HOSTS || !path.startsWith("/video/")) return null
        val bv = singleSegmentAfter(path, "/video/")?.takeIf { BILIBILI_BV_REGEX.matches(it) } ?: return null
        val part = queryParam(rawQuery, "p")?.takeIf { it != "1" && PART_INDEX_REGEX.matches(it) }
        val videoId = if (part == null) bv else "$bv?p=$part"
        val suffix = if (part == null) bv else "$bv?p=$part"
        return SiteAlias(
            namespace = "bilibili",
            videoId = videoId,
            aliasUrls = setOf("https://www.bilibili.com/video/$suffix", "https://m.bilibili.com/video/$suffix"),
        )
    }

    private fun extractPeerTubeAlias(scheme: String, host: String, path: String): SiteAlias? {
        val rawUuid = when {
            path.startsWith("/w/") -> singleSegmentAfter(path, "/w/")
            path.startsWith("/videos/watch/") -> singleSegmentAfter(path, "/videos/watch/")
            else -> null
        }?.takeIf { UUID_REGEX.matches(it) } ?: return null
        val uuid = rawUuid.lowercase(Locale.ROOT)
        val origin = "$scheme://$host"
        return SiteAlias(
            namespace = "peertube",
            videoId = uuid,
            aliasUrls = setOf("$origin/videos/watch/$uuid", "$origin/w/$uuid"),
        )
    }

    private fun singleSegmentAfter(path: String, prefix: String): String? {
        if (!path.startsWith(prefix)) return null
        val trimmed = path.removePrefix(prefix).trimEnd('/')
        return trimmed.takeIf { it.isNotEmpty() && '/' !in it }
    }

    private fun queryParam(rawQuery: String?, name: String): String? {
        if (rawQuery.isNullOrEmpty()) return null
        for (part in rawQuery.split('&')) {
            val eq = part.indexOf('=')
            if (eq > 0 && part.substring(0, eq) == name) {
                return part.substring(eq + 1).takeIf { it.isNotEmpty() }
            }
        }
        return null
    }

    private fun clean(value: String?): String? = value?.filter { it.code >= 32 || it == '\n' || it == '\t' }?.trim()?.takeIf { it.isNotEmpty() }
}
