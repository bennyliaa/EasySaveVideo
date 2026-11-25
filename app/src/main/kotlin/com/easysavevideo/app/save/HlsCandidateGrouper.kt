package com.easysavevideo.app.save

import com.easysavevideo.app.browser.DocumentMediaCueStore
import com.easysavevideo.core.model.TaskMethod
import java.net.URI
import java.util.Locale

enum class HlsCandidateRole {
    MASTER,
    VARIANT,
    SINGLE,
}

internal data class HlsStreamMetadata(
    val role: HlsCandidateRole,
    val resolutionTag: String?,
    val inferredWidth: Int?,
    val inferredHeight: Int?,
    val bandwidthKbps: Int?,
    val groupKey: String,
)

data class HlsCandidateGroup(
    val groupKey: String,
    val primary: PageSaveCandidate,
    val variants: List<PageSaveCandidate>,
) {
    override fun toString() = "HlsCandidateGroup([redacted])"
}

/**
 * Pure in-memory HLS playlist clustering, segment filtering, Master prioritization, and
 * resolution/bitrate hint extraction. Never performs network I/O or alters remux policies.
 */
internal object HlsCandidateGrouper {
    private val RESOLUTION_WH_REGEX = Regex("(?:^|[^0-9])([1-9][0-9]{2,3})[xX]([1-9][0-9]{2,3})(?:$|[^0-9])")
    private val RESOLUTION_P_REGEX = Regex("(?:^|[^0-9])(2160|1440|1080|720|540|480|360|240|144)p(?:$|[^a-z0-9])")
    private val STEM_STANDARD_HEIGHT_REGEX = Regex("(?:^|[/_-])(2160|1440|1080|720|540|480|360|240)(?:p|[_-]|$)")
    private val FOUR_K_REGEX = Regex("(?:^|[^a-z0-9])4k(?:$|[^a-z0-9])")
    private val BITRATE_REGEX = Regex("(?:^|[/_?&=-])([1-9][0-9]{2,5})(?:k|kbps)(?:$|[/_&.-])")

    private val MASTER_STEMS = setOf("master", "playlist", "index", "manifest")
    private val VARIANT_TOKENS = setOf("chunklist", "variant", "fragmented", "sub", "low", "med", "medium", "high")

    fun isSegmentOrNonPlaylistUrl(rawUrl: String): Boolean {
        val uri = try { URI(rawUrl) } catch (_: Exception) { return true }
        val lowerPath = (uri.path ?: uri.rawPath).orEmpty().lowercase(Locale.ROOT)
        val lastSeg = lowerPath.substringAfterLast('/')
        val base = lastSeg.substringBefore(';').substringBefore(',')
        return base.endsWith(".ts") ||
            base.endsWith(".m4s") ||
            base.endsWith(".m4f") ||
            base.endsWith(".aac") ||
            base.endsWith(".vtt") ||
            base.endsWith(".srt") ||
            base.endsWith(".key") ||
            base.endsWith(".mpd") ||
            DocumentMediaCueStore.isRejectedAssetOrSegmentUrl(rawUrl)
    }

    fun inspectHlsUrl(rawUrl: String, masterHint: Boolean = false): HlsStreamMetadata {
        val uri = try { URI(rawUrl) } catch (_: Exception) {
            return HlsStreamMetadata(
                role = if (masterHint) HlsCandidateRole.MASTER else HlsCandidateRole.SINGLE,
                resolutionTag = null,
                inferredWidth = null,
                inferredHeight = null,
                bandwidthKbps = null,
                groupKey = rawUrl,
            )
        }
        val host = uri.host.orEmpty().lowercase(Locale.ROOT).trimEnd('.')
        val portSuffix = if (uri.port > 0 && uri.port != 443) ":${uri.port}" else ""
        val lowerPath = (uri.path ?: uri.rawPath).orEmpty().lowercase(Locale.ROOT)
        val rawQuery = uri.rawQuery.orEmpty().lowercase(Locale.ROOT)
        val fileName = lowerPath.substringAfterLast('/').substringBefore(';').substringBefore(',')
        val fileStem = fileName.substringBeforeLast('.')
        val parentDir = if ('/' in lowerPath) lowerPath.substringBeforeLast('/') + "/" else "/"
        val groupKey = "https://$host$portSuffix$parentDir"

        val (width, height, resolutionTag) = extractResolution(fileStem, lowerPath, rawQuery)
        val bandwidthKbps = extractBandwidthKbps(lowerPath, rawQuery)

        val stemExplicitMaster = fileStem in MASTER_STEMS ||
            fileStem.startsWith("master_") ||
            fileStem.startsWith("master-") ||
            fileStem.startsWith("playlist_") ||
            fileStem.startsWith("playlist-") ||
            fileStem.startsWith("index_") ||
            fileStem.startsWith("index-") ||
            lowerPath.endsWith("/master") ||
            lowerPath.endsWith("/playlist")

        val hasVariantIndicator = resolutionTag != null ||
            bandwidthKbps != null ||
            VARIANT_TOKENS.any { token ->
                fileStem == token || fileStem.contains("_$token") || fileStem.contains("-$token") || fileStem.startsWith(token)
            }

        val role = when {
            (masterHint || stemExplicitMaster) && !hasVariantIndicator -> HlsCandidateRole.MASTER
            hasVariantIndicator -> HlsCandidateRole.VARIANT
            masterHint || stemExplicitMaster -> HlsCandidateRole.MASTER
            else -> HlsCandidateRole.SINGLE
        }

        return HlsStreamMetadata(
            role = role,
            resolutionTag = resolutionTag,
            inferredWidth = width,
            inferredHeight = height,
            bandwidthKbps = bandwidthKbps,
            groupKey = groupKey,
        )
    }

    internal fun normalizeEntries(
        entries: List<PageSaveDetector.CandidateEntry>,
        masterHintUrls: Set<String> = emptySet(),
    ): List<PageSaveDetector.CandidateEntry> {
        if (entries.isEmpty()) return emptyList()
        val filtered = entries.filterNot { entry ->
            entry.candidate.method == TaskMethod.STREAM && isSegmentOrNonPlaylistUrl(entry.candidate.url.value)
        }
        val streamIndicesByGroup = HashMap<String, MutableList<Int>>()
        val metas = arrayOfNulls<HlsStreamMetadata>(filtered.size)

        filtered.forEachIndexed { idx, entry ->
            val candidate = entry.candidate
            if (candidate.method == TaskMethod.STREAM && candidate.supported && !candidate.protected) {
                val meta = inspectHlsUrl(
                    candidate.url.value,
                    masterHint = (candidate.url.value in masterHintUrls) || candidate.hlsRole == HlsCandidateRole.MASTER,
                )
                metas[idx] = meta
                streamIndicesByGroup.getOrPut(meta.groupKey) { ArrayList(4) }.add(idx)
            }
        }

        val out = ArrayList<PageSaveDetector.CandidateEntry>(filtered.size)
        filtered.forEachIndexed { idx, entry ->
            val meta = metas[idx]
            if (meta == null) {
                out.add(entry)
                return@forEachIndexed
            }
            val groupIndices = streamIndicesByGroup[meta.groupKey].orEmpty()
            val groupHasMaster = groupIndices.any { metas[it]?.role == HlsCandidateRole.MASTER }
            val effectiveRole = when {
                meta.role == HlsCandidateRole.MASTER -> HlsCandidateRole.MASTER
                groupIndices.size > 1 && groupHasMaster -> HlsCandidateRole.VARIANT
                meta.role == HlsCandidateRole.VARIANT -> HlsCandidateRole.VARIANT
                else -> HlsCandidateRole.SINGLE
            }
            val c = entry.candidate
            val updatedWidth = if (effectiveRole == HlsCandidateRole.VARIANT && meta.inferredWidth != null) {
                meta.inferredWidth
            } else {
                c.width ?: meta.inferredWidth
            }
            val updatedHeight = if (effectiveRole == HlsCandidateRole.VARIANT && meta.inferredHeight != null) {
                meta.inferredHeight
            } else {
                c.height ?: meta.inferredHeight
            }
            val roleBoost = when (effectiveRole) {
                HlsCandidateRole.MASTER -> 100
                HlsCandidateRole.SINGLE -> 10
                HlsCandidateRole.VARIANT -> 0
            }
            out.add(
                entry.copy(
                    candidate = c.copy(
                        width = updatedWidth,
                        height = updatedHeight,
                        hlsRole = effectiveRole,
                        resolutionTag = c.resolutionTag ?: meta.resolutionTag,
                        bandwidthKbpsHint = c.bandwidthKbpsHint ?: meta.bandwidthKbps,
                    ),
                    priorityBoost = entry.priorityBoost + roleBoost,
                ),
            )
        }
        return out
    }

    fun group(candidates: List<PageSaveCandidate>): List<HlsCandidateGroup> {
        val hlsCandidates = candidates.filter { it.method == TaskMethod.STREAM && !isSegmentOrNonPlaylistUrl(it.url.value) }
        if (hlsCandidates.isEmpty()) return emptyList()
        val byGroup = LinkedHashMap<String, MutableList<PageSaveCandidate>>()
        for (c in hlsCandidates) {
            val meta = inspectHlsUrl(c.url.value, masterHint = c.hlsRole == HlsCandidateRole.MASTER)
            byGroup.getOrPut(meta.groupKey) { ArrayList(4) }.add(c)
        }
        return byGroup.entries.map { (key, members) ->
            val ordered = members.sortedWith(
                compareByDescending<PageSaveCandidate> { it.hlsRole == HlsCandidateRole.MASTER }
                    .thenByDescending { (it.width ?: 0).toLong() * (it.height ?: 0).toLong() }
                    .thenByDescending { it.bandwidthKbpsHint ?: 0 },
            )
            HlsCandidateGroup(
                groupKey = key,
                primary = ordered.first(),
                variants = ordered.drop(1),
            )
        }
    }

    private fun extractResolution(fileStem: String, lowerPath: String, rawQuery: String): Triple<Int?, Int?, String?> {
        val combined = "$lowerPath?$rawQuery"
        RESOLUTION_WH_REGEX.find(fileStem)?.let { m ->
            val w = m.groupValues[1].toIntOrNull()
            val h = m.groupValues[2].toIntOrNull()
            if (w != null && h != null && w in 120..7680 && h in 90..4320) {
                return Triple(w, h, standardTagForHeight(h) ?: "${w}x${h}")
            }
        }
        RESOLUTION_P_REGEX.find(fileStem)?.let { m ->
            val h = m.groupValues[1].toIntOrNull()
            if (h != null) return dimensionsForHeight(h)
        }
        STEM_STANDARD_HEIGHT_REGEX.find(fileStem)?.let { m ->
            val h = m.groupValues[1].toIntOrNull()
            if (h != null) return dimensionsForHeight(h)
        }
        RESOLUTION_WH_REGEX.find(combined)?.let { m ->
            val w = m.groupValues[1].toIntOrNull()
            val h = m.groupValues[2].toIntOrNull()
            if (w != null && h != null && w in 120..7680 && h in 90..4320) {
                return Triple(w, h, standardTagForHeight(h) ?: "${w}x${h}")
            }
        }
        RESOLUTION_P_REGEX.find(combined)?.let { m ->
            val h = m.groupValues[1].toIntOrNull()
            if (h != null) return dimensionsForHeight(h)
        }
        if (FOUR_K_REGEX.containsMatchIn(fileStem)) {
            return dimensionsForHeight(2160)
        }
        return Triple(null, null, null)
    }

    private fun extractBandwidthKbps(lowerPath: String, rawQuery: String): Int? {
        val match = BITRATE_REGEX.find("$lowerPath?$rawQuery") ?: return null
        return match.groupValues[1].toIntOrNull()?.takeIf { it in 32..200_000 }
    }

    private fun standardTagForHeight(h: Int): String? = when (h) {
        2160, 1440, 1080, 720, 540, 480, 360, 240, 144 -> "${h}p"
        else -> null
    }

    private fun dimensionsForHeight(h: Int): Triple<Int?, Int?, String?> = when (h) {
        2160 -> Triple(3840, 2160, "2160p")
        1440 -> Triple(2560, 1440, "1440p")
        1080 -> Triple(1920, 1080, "1080p")
        720 -> Triple(1280, 720, "720p")
        540 -> Triple(960, 540, "540p")
        480 -> Triple(854, 480, "480p")
        360 -> Triple(640, 360, "360p")
        240 -> Triple(426, 240, "240p")
        144 -> Triple(256, 144, "144p")
        else -> Triple(null, null, null)
    }
}
