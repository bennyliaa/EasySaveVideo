package com.easysavevideo.verification.local

/** Bounded LRU + TTL cache for per-origin /robots.txt decisions (RFC 9309). */
internal class LocalRobotsCache(
    private val maxOrigins: Int = MAX_ORIGINS,
    private val ttlMillis: Long = TTL_MILLIS,
) {
    sealed interface Entry {
        val expiresAtMillis: Long
        data class AllowAll(override val expiresAtMillis: Long) : Entry
        class Policy(val bytes: ByteArray, override val expiresAtMillis: Long) : Entry
    }

    private val lock = Any()
    private val entries = LinkedHashMap<String, Entry>(maxOrigins, 0.75f, true)

    fun get(origin: String, nowMillis: Long): Entry? = synchronized(lock) {
        pruneExpired(nowMillis)
        entries[origin]
    }

    fun putAllowAll(origin: String, nowMillis: Long) {
        put(origin, Entry.AllowAll(expiresAt(nowMillis)), nowMillis)
    }

    fun putPolicy(origin: String, bytes: ByteArray, nowMillis: Long) {
        put(origin, Entry.Policy(bytes.copyOf(), expiresAt(nowMillis)), nowMillis)
    }

    fun clear() = synchronized(lock) { entries.clear() }

    private fun put(origin: String, entry: Entry, nowMillis: Long) = synchronized(lock) {
        pruneExpired(nowMillis)
        if (origin !in entries && entries.size >= maxOrigins) {
            val eldest = entries.entries.iterator()
            if (eldest.hasNext()) {
                eldest.next()
                eldest.remove()
            }
        }
        entries[origin] = entry
    }

    private fun pruneExpired(nowMillis: Long) {
        val iterator = entries.entries.iterator()
        while (iterator.hasNext()) {
            if (nowMillis >= iterator.next().value.expiresAtMillis) {
                iterator.remove()
            }
        }
    }

    private fun expiresAt(nowMillis: Long): Long =
        if (nowMillis > Long.MAX_VALUE - ttlMillis) Long.MAX_VALUE else nowMillis + ttlMillis

    companion object {
        const val MAX_ORIGINS = 64
        const val TTL_MILLIS = 10L * 60L * 1000L
        val shared = LocalRobotsCache()
    }
}
