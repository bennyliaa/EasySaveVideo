package com.easysavevideo.app.discovery.thumbnail

import com.easysavevideo.app.storage.DiscoveryCheckpointCodec
import com.easysavevideo.core.model.RepeatPolicy
import com.easysavevideo.discovery.*
import com.easysavevideo.discovery.thumbnail.DiscoveryThumbnailBinding
import java.io.File
import org.junit.Assert.*
import org.junit.Test

/**
 * Regression for the UI V1 acceptance crash: real Commons results (fresh search, numbered pages and a
 * restored applied configuration) carry page revision 0, which the thumbnail viewport must accept.
 * JVM policy/codec evidence only; Android Looper, Compose and device rendering are not exercised here.
 */
class DiscoveryThumbnailViewportPolicyTest {
    private val stamp = SessionStamp("session", 1)
    private fun results(count: Int) = (1..count).map {
        ResultNormalizer.normalize(RawVideoResult("https://example.com/video/$it", true, "Title $it", "Example", "example", "$it",
            thumbnailUrl = "https://example.com/thumb/$it.jpg"), "source")!!
    }
    private fun pages(count: Int, pageSize: Int): Pair<PoolState, List<PageSnapshot>> {
        val pool = ResultPool()
        var state = pool.admit(PoolState(), results(count), 1).state
        val pages = mutableListOf<PageSnapshot>()
        var index = 0
        while (true) {
            val (next, page) = pool.materialize(state, stamp, index++, pageSize, RepeatPolicy.PREFER_NEW) { null }
            state = next
            pages += page ?: break
        }
        return state to pages
    }
    private fun resultsOf(state: PoolState, page: PageSnapshot) =
        page.orderedResultIds.map { id -> state.entries.first { it.result.resultId == id }.result }

    @Test fun freshRealSearchFirstPageHasRevisionZeroAndIsAcceptedWithBindings() {
        val (state, pages) = pages(5, 20)
        val first = pages.single()
        assertEquals(0L, first.revision)
        assertTrue(DiscoveryThumbnailViewportPolicy.acceptable(first, resultsOf(state, first)))
        resultsOf(state, first).forEach { DiscoveryThumbnailBinding.of(first.stamp, first.revision, it) }
    }

    @Test fun everyNumberedMaterializedPageIsAccepted() {
        val (state, pages) = pages(7, 2)
        assertEquals(4, pages.size)
        pages.forEach { page ->
            assertEquals(0L, page.revision)
            assertTrue(DiscoveryThumbnailViewportPolicy.acceptable(page, resultsOf(state, page)))
        }
        // A revised view (page size change / cleared history) keeps a valid positive revision.
        val revised = ResultPool().revise(state, stamp, 2, 3)
        val anchor = revised.pages.single()
        assertEquals(1L, anchor.revision)
        assertTrue(DiscoveryThumbnailViewportPolicy.acceptable(anchor, resultsOf(revised, anchor)))
    }

    @Test fun restoredAppliedConfigurationCheckpointKeepsAnAcceptedRevisionZeroPage() {
        val (state, _) = pages(3, 20)
        val checkpoint = DiscoveryCheckpoint(stamp, SearchProfile("profile", "ocean"), state)
        val restored = DiscoveryCheckpointCodec.decode(DiscoveryCheckpointCodec.encode(checkpoint))
        val page = restored.pool.pages.single()
        assertEquals(0L, page.revision)
        assertTrue(DiscoveryThumbnailViewportPolicy.acceptable(page, resultsOf(restored.pool, page)))
    }

    @Test fun inputsTheSessionWouldRejectAreWithdrawnInsteadOfThrown() {
        val (state, pages) = pages(3, 20)
        val page = pages.single(); val list = resultsOf(state, page)
        assertFalse(DiscoveryThumbnailViewportPolicy.acceptable(page.copy(revision = -1), list))
        assertFalse(DiscoveryThumbnailViewportPolicy.acceptable(page, list + list.first()))
        val many = results(101)
        assertFalse(DiscoveryThumbnailViewportPolicy.acceptable(page, many))
    }

    @Test fun controllerChecksThePolicyBeforeReachingTheThumbnailSession() {
        val root = listOf(File("src/main/kotlin"), File("app/src/main/kotlin")).first { it.isDirectory }
        val controller = File(root, "com/easysavevideo/app/discovery/AndroidDiscoveryController.kt").readText()
        val block = controller.substringAfter("internal fun updateThumbnailViewport(").substringBefore("internal fun clearThumbnailViewport")
        val guard = block.indexOf("if (!DiscoveryThumbnailViewportPolicy.acceptable(page, results)) { clearThumbnailViewport(); return }")
        assertTrue(guard >= 0)
        assertTrue(guard < block.indexOf("thumbnails.update("))
    }
}
