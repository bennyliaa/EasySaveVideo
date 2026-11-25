package com.easysavevideo.app.discovery

import com.easysavevideo.verification.local.BoundedSiteVideoCrawler
import com.sun.net.httpserver.HttpServer
import org.junit.Assert.*
import org.junit.Test
import java.net.InetSocketAddress
import java.util.concurrent.Executors

class Mode2PaginationAndFilterTest {
    @Test fun statePaginationAndContinueScanAndDownloadedFilterAndBudgetWorkEndToEnd() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val port = server.address.port

        server.createContext("/robots.txt") { ex ->
            ex.sendResponseHeaders(404, -1)
            ex.close()
        }
        server.createContext("/") { ex ->
            val links = (1..14).joinToString("") { "<a href=\"/watch/v$it\">Clip $it</a>" }
            val html = "<html><body>$links</body></html>".toByteArray()
            ex.responseHeaders.add("Content-Type", "text/html; charset=utf-8")
            ex.sendResponseHeaders(200, html.size.toLong())
            ex.responseBody.use { it.write(html) }
        }
        for (i in 1..14) {
            server.createContext("/watch/v$i") { ex ->
                val html = "<html><head><title>Clip $i</title></head><body><video src='https://cdn.example.org/$i.mp4'></video></body></html>".toByteArray()
                ex.responseHeaders.add("Content-Type", "text/html; charset=utf-8")
                ex.sendResponseHeaders(200, html.size.toLong())
                ex.responseBody.use { it.write(html) }
            }
        }
        server.start()

        val blacklistStore = SiteBlacklistStore.inMemoryForTest()
        val hiddenStore = HiddenSiteSourceStore.inMemoryForTest()
        val crawler = BoundedSiteVideoCrawler(allowLoopbackForDebug = true)
        val executor = Executors.newSingleThreadExecutor()
        val controller = Mode2SiteDiscoveryController(
            blacklistStore = blacklistStore,
            hiddenSourceStore = hiddenStore,
            crawler = crawler,
            dispatchToMain = { it() },
            executor = executor,
            ownsCrawler = true,
        )

        try {
            controller.updateCrawlBudget(maxPages = 8, maxMainSitePages = 8, roundTimeoutSeconds = 20)
            controller.updatePageSize(6)
            controller.updateDownloadedPageUrls(setOf("http://127.0.0.1:$port/watch/v1/"))
            assertEquals(8, controller.state.pageBudget)

            assertTrue(controller.startSiteCrawl("http://127.0.0.1:$port/"))
            awaitState(controller) { !it.searching && it.statusMessageKey == Mode2StatusKind.COMPLETED }

            // Round 1: 8 pages scanned (root + 7 clips), v1 filtered out -> 6 items = 1 page, frontier remains.
            assertEquals(6, controller.state.items.size)
            assertTrue(controller.state.items.none { it.pageUrl.endsWith("/watch/v1") })
            assertTrue(controller.state.canContinueScan)
            assertEquals(1, controller.state.totalPages)
            assertEquals(6, controller.state.pagedVisibleItems.size)

            // Continue scanning remaining frontier -> finds 7 more clips -> 13 total items across 3 pages.
            assertTrue(controller.continueScan())
            awaitState(controller) { !it.searching && it.pagesScanned == 15 }
            assertEquals(13, controller.state.items.size)
            assertEquals(3, controller.state.totalPages)
            assertFalse(controller.state.canContinueScan)

            // Navigate pages cleanly.
            controller.goToPage(2)
            assertEquals(2, controller.state.clampedPageIndex)
            assertEquals(1, controller.state.pagedVisibleItems.size)

            // Reactive download addition scrubs item and adjusts current page safely.
            val lastItemUrl = controller.state.pagedVisibleItems.single().pageUrl
            controller.updateDownloadedPageUrls(setOf("http://127.0.0.1:$port/watch/v1", lastItemUrl))
            assertEquals(12, controller.state.items.size)
            assertEquals(2, controller.state.totalPages)
            assertEquals(1, controller.state.clampedPageIndex)
        } finally {
            controller.close()
            server.stop(0)
        }
    }

    private fun awaitState(controller: Mode2SiteDiscoveryController, predicate: (Mode2SiteState) -> Boolean) {
        val deadline = System.currentTimeMillis() + 5_000L
        while (System.currentTimeMillis() < deadline) {
            if (predicate(controller.state)) return
            Thread.sleep(15)
        }
        fail("Timed out waiting for Mode2SiteState; last=${controller.state}")
    }
}
