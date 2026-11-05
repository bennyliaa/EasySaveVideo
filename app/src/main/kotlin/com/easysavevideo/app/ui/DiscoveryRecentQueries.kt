package com.easysavevideo.app.ui

import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.snapshots.SnapshotStateList

/**
 * Process-memory list of explicitly submitted Discover queries (PPT 6 "recent local searches").
 * Never persisted, logged or sent anywhere; process death clears it. It is not Seen History.
 */
internal class DiscoveryRecentQueries(private val limit: Int = 8) {
    private val items: SnapshotStateList<String> = mutableStateListOf()
    val queries: List<String> get() = items

    fun record(query: String) {
        val value = query.trim()
        if (value.isEmpty()) return
        items.removeAll { it.equals(value, ignoreCase = true) }
        items.add(0, value)
        while (items.size > limit) items.removeAt(items.lastIndex)
    }
    fun clear() = items.clear()

    companion object { val session = DiscoveryRecentQueries() }
}
