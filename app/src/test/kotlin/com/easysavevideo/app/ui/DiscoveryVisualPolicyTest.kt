package com.easysavevideo.app.ui

import org.junit.Assert.*
import org.junit.Test

/** Pure V1 visual policies (PPT 6/7). They do not claim rendering or device acceptance. */
class DiscoveryVisualPolicyTest {
    @Test fun pagerShowsOnlyMaterializedPagesAndNeverAFakeLastPage() {
        assertEquals(emptyList<Int?>(), discoveryPageWindow(0, 0))
        assertEquals(listOf<Int?>(0), discoveryPageWindow(0, 1))
        assertEquals(listOf<Int?>(0, 1, 2), discoveryPageWindow(2, 3))
        for (materialized in 1..40) for (current in 0 until materialized) for (slots in listOf(3, 5, 7)) {
            val window = discoveryPageWindow(current, materialized, slots)
            val pages = window.filterNotNull()
            assertTrue(pages.all { it in 0 until materialized })
            assertTrue("current page visible", current in pages)
            assertEquals(0, pages.first()); assertEquals(materialized - 1, pages.last())
            assertEquals(pages.sorted().distinct(), pages)
            assertTrue(window.size <= maxOf(slots, 3) + 2)
            assertFalse(window.zipWithNext().any { (a, b) -> a == null && b == null })
        }
    }
    @Test fun outOfRangeCurrentIsClampedWithoutInventingPages() {
        assertEquals(listOf<Int?>(0, 1), discoveryPageWindow(9, 2))
        assertEquals(listOf<Int?>(0, 1), discoveryPageWindow(-3, 2))
    }
    @Test fun recentQueriesAreTrimmedDeduplicatedBoundedAndClearable() {
        val recent = DiscoveryRecentQueries(limit = 3)
        recent.record("  ocean  "); recent.record(""); recent.record("   ")
        assertEquals(listOf("ocean"), recent.queries)
        recent.record("City"); recent.record("OCEAN")
        assertEquals(listOf("OCEAN", "City"), recent.queries)
        recent.record("a"); recent.record("b")
        assertEquals(listOf("b", "a", "OCEAN"), recent.queries)
        recent.clear()
        assertTrue(recent.queries.isEmpty())
    }
}
