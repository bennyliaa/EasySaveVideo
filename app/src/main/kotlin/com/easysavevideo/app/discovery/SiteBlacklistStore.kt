package com.easysavevideo.app.discovery

import android.content.Context
import android.content.SharedPreferences
import com.easysavevideo.discovery.SiteBlacklistPolicy
import java.util.Collections
import java.util.concurrent.CopyOnWriteArrayList

internal interface StringPrefBacking {
    fun readString(key: String): String?
    fun writeString(key: String, value: String?): Boolean
}

internal class SharedPreferencesStringBacking(
    private val prefs: SharedPreferences,
) : StringPrefBacking {
    override fun readString(key: String): String? = try {
        prefs.getString(key, null)
    } catch (_: Exception) {
        null
    }

    override fun writeString(key: String, value: String?): Boolean = try {
        val editor = prefs.edit()
        if (value == null) editor.remove(key) else editor.putString(key, value)
        editor.commit()
    } catch (_: Exception) {
        false
    }
}

internal class InMemoryStringBacking : StringPrefBacking {
    private val map = HashMap<String, String>()

    @Synchronized
    override fun readString(key: String): String? = map[key]

    @Synchronized
    override fun writeString(key: String, value: String?): Boolean {
        if (value == null) map.remove(key) else map[key] = value
        return true
    }
}

/**
 * Thread-safe SharedPreferences-backed site blacklist store (max 500 normalized domains).
 */
class SiteBlacklistStore internal constructor(
    private val backing: StringPrefBacking,
) {
    constructor(context: Context) : this(
        SharedPreferencesStringBacking(
            (context.applicationContext ?: context).getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE),
        ),
    )

    private val lock = Any()
    private val listeners = CopyOnWriteArrayList<(Set<String>) -> Unit>()
    private val domains = LinkedHashSet<String>()

    init {
        loadFromBacking()
    }

    val blockedDomains: Set<String>
        get() = synchronized(lock) {
            Collections.unmodifiableSet(LinkedHashSet(domains))
        }

    fun addListener(listener: (Set<String>) -> Unit): AutoCloseable {
        listeners += listener
        return AutoCloseable { listeners.remove(listener) }
    }

    fun normalizeDomain(urlOrHost: String): String? = SiteBlacklistPolicy.normalizeHost(urlOrHost)

    fun addDomain(urlOrHost: String): String? {
        val normalized = normalizeDomain(urlOrHost) ?: return null
        val snapshot: Set<String>? = synchronized(lock) {
            if (normalized in domains) {
                return normalized
            }
            if (domains.size >= MAX_DOMAINS) {
                return null
            }
            domains.add(normalized)
            persistLocked()
            Collections.unmodifiableSet(LinkedHashSet(domains))
        }
        if (snapshot != null) notifyListeners(snapshot)
        return normalized
    }

    fun removeDomain(domain: String): Boolean {
        val normalized = normalizeDomain(domain) ?: domain.trim().lowercase()
        if (normalized.isEmpty()) return false
        val snapshot: Set<String>? = synchronized(lock) {
            val removed = domains.remove(normalized)
            if (!removed) return false
            persistLocked()
            Collections.unmodifiableSet(LinkedHashSet(domains))
        }
        if (snapshot != null) notifyListeners(snapshot)
        return true
    }

    fun clearAll() {
        val snapshot: Set<String>? = synchronized(lock) {
            if (domains.isEmpty()) {
                backing.writeString(KEY_DOMAINS, null)
                return
            }
            domains.clear()
            backing.writeString(KEY_DOMAINS, null)
            emptySet()
        }
        if (snapshot != null) notifyListeners(snapshot)
    }

    fun isBlockedUrl(url: String): Boolean = SiteBlacklistPolicy.isBlocked(url, blockedDomains)

    private fun loadFromBacking() {
        val raw = backing.readString(KEY_DOMAINS) ?: return
        synchronized(lock) {
            domains.clear()
            for (line in raw.split('\n')) {
                if (domains.size >= MAX_DOMAINS) break
                val normalized = SiteBlacklistPolicy.normalizeHost(line) ?: continue
                domains.add(normalized)
            }
        }
    }

    private fun persistLocked() {
        val serialized = if (domains.isEmpty()) null else domains.joinToString("\n")
        backing.writeString(KEY_DOMAINS, serialized)
    }

    private fun notifyListeners(snapshot: Set<String>) {
        for (listener in listeners) {
            try {
                listener(snapshot)
            } catch (_: Exception) {
            }
        }
    }

    companion object {
        const val MAX_DOMAINS: Int = SiteBlacklistPolicy.MAX_DOMAINS
        private const val PREFS_NAME = "esv_site_blacklist_v1"
        private const val KEY_DOMAINS = "domains"

        fun readBlockedDomains(context: Context): Set<String> {
            val raw = try {
                (context.applicationContext ?: context)
                    .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                    .getString(KEY_DOMAINS, null)
            } catch (_: Exception) {
                null
            } ?: return emptySet()
            val out = LinkedHashSet<String>()
            for (line in raw.split('\n')) {
                if (out.size >= MAX_DOMAINS) break
                val normalized = SiteBlacklistPolicy.normalizeHost(line) ?: continue
                out += normalized
            }
            return out
        }

        internal fun inMemoryForTest(): SiteBlacklistStore = SiteBlacklistStore(InMemoryStringBacking())
    }
}
