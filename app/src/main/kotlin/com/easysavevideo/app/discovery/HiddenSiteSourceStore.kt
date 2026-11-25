package com.easysavevideo.app.discovery

import android.content.Context
import com.easysavevideo.discovery.SiteBlacklistPolicy
import java.net.URI
import java.util.Locale

data class HiddenSiteSource(
    val siteRootUrl: String,
    val host: String,
    val addedAtMillis: Long,
    val lastCrawledAtMillis: Long,
) {
    override fun toString(): String = "HiddenSiteSource([redacted])"
}

/**
 * Local persistent store of hidden site sources used by Mode 2 discovery and keyword search.
 * Intentionally isolated from user-visible provider management and discovery option lists.
 */
class HiddenSiteSourceStore internal constructor(
    private val backing: StringPrefBacking,
    private val nowMillis: () -> Long = System::currentTimeMillis,
) {
    constructor(context: Context) : this(
        SharedPreferencesStringBacking(
            (context.applicationContext ?: context).getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE),
        ),
    )

    private val lock = Any()
    private val entries = linkedMapOf<String, HiddenSiteSource>()

    init {
        loadFromBacking()
    }

    fun addOrTouchSite(url: String): HiddenSiteSource? {
        val rootUrl = normalizeSiteRootUrl(url) ?: return null
        val host = SiteBlacklistPolicy.normalizeHost(rootUrl) ?: return null
        val key = originDedupeKey(rootUrl, host)
        val now = nowMillis().coerceAtLeast(0L)
        synchronized(lock) {
            val existing = entries[key]
            val updated = if (existing != null) {
                existing.copy(siteRootUrl = rootUrl, host = host, lastCrawledAtMillis = now)
            } else {
                if (entries.size >= MAX_SITES) {
                    val oldestKey = entries.entries.minByOrNull { it.value.lastCrawledAtMillis }?.key
                    if (oldestKey != null) entries.remove(oldestKey)
                }
                HiddenSiteSource(
                    siteRootUrl = rootUrl,
                    host = host,
                    addedAtMillis = now,
                    lastCrawledAtMillis = now,
                )
            }
            entries[key] = updated
            persistLocked()
            return updated
        }
    }

    fun sites(blockedDomains: Set<String> = emptySet()): List<HiddenSiteSource> = synchronized(lock) {
        entries.values
            .filterNot {
                SiteBlacklistPolicy.isBlocked(it.siteRootUrl, blockedDomains) ||
                    SiteBlacklistPolicy.isBlocked(it.host, blockedDomains)
            }
            .sortedByDescending { it.lastCrawledAtMillis }
    }

    fun removeSite(host: String): Boolean {
        val normalized = SiteBlacklistPolicy.normalizeHost(host) ?: host.trim().lowercase(Locale.ROOT)
        if (normalized.isEmpty()) return false
        synchronized(lock) {
            val before = entries.size
            val iterator = entries.entries.iterator()
            while (iterator.hasNext()) {
                val entry = iterator.next().value
                if (entry.host == normalized || SiteBlacklistPolicy.isBlocked(entry.siteRootUrl, setOf(normalized))) {
                    iterator.remove()
                }
            }
            if (entries.size == before) return false
            persistLocked()
            return true
        }
    }

    fun clearAll() = synchronized(lock) {
        entries.clear()
        backing.writeString(KEY_SITES, null)
    }

    private fun loadFromBacking() {
        val raw = backing.readString(KEY_SITES) ?: return
        synchronized(lock) {
            entries.clear()
            for (line in raw.split('\n')) {
                if (entries.size >= MAX_SITES) break
                val parts = line.split('\t')
                if (parts.size != 4) continue
                val rootUrl = normalizeSiteRootUrl(parts[0]) ?: continue
                val host = SiteBlacklistPolicy.normalizeHost(parts[1]) ?: continue
                val added = parts[2].toLongOrNull()?.takeIf { it >= 0L } ?: continue
                val crawled = parts[3].toLongOrNull()?.takeIf { it >= 0L } ?: continue
                val key = originDedupeKey(rootUrl, host)
                entries[key] = HiddenSiteSource(rootUrl, host, added, crawled)
            }
        }
    }

    private fun persistLocked() {
        if (entries.isEmpty()) {
            backing.writeString(KEY_SITES, null)
            return
        }
        val serialized = entries.values.joinToString("\n") {
            "${it.siteRootUrl}\t${it.host}\t${it.addedAtMillis}\t${it.lastCrawledAtMillis}"
        }
        backing.writeString(KEY_SITES, serialized)
    }

    private fun normalizeSiteRootUrl(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed.length > 4096 || trimmed.any { it.isWhitespace() || it.isISOControl() || it == '\\' }) {
            return null
        }
        val candidate = if ("://" !in trimmed && ':' !in trimmed) "https://$trimmed" else trimmed
        val uri = try { URI(candidate) } catch (_: Exception) { return null }
        val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return null
        if (scheme != "http" && scheme != "https") return null
        if (uri.rawUserInfo != null) return null
        val host = uri.host?.lowercase(Locale.ROOT)?.trimEnd('.') ?: return null
        if (host.isEmpty() || SiteBlacklistPolicy.normalizeHost(host) == null) return null
        if (uri.port != -1 && uri.port !in 1..65535) return null
        val portPart = when {
            uri.port <= 0 -> ""
            scheme == "https" && uri.port == 443 -> ""
            scheme == "http" && uri.port == 80 -> ""
            else -> ":${uri.port}"
        }
        return "$scheme://$host$portPart/"
    }

    private fun originDedupeKey(rootUrl: String, normalizedHost: String): String {
        val uri = URI(rootUrl)
        val scheme = uri.scheme.lowercase(Locale.ROOT)
        val port = when {
            uri.port > 0 -> uri.port
            scheme == "https" -> 443
            else -> 80
        }
        return "$scheme://$normalizedHost:$port"
    }

    companion object {
        const val MAX_SITES: Int = 32
        private const val PREFS_NAME = "esv_hidden_site_sources_v1"
        private const val KEY_SITES = "sites"

        internal fun inMemoryForTest(nowMillis: () -> Long = System::currentTimeMillis): HiddenSiteSourceStore =
            HiddenSiteSourceStore(InMemoryStringBacking(), nowMillis)
    }
}
