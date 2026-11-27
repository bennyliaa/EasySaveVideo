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
        val crawler = BoundedSiteVideoCrawler(allowLoopbackForDebug = true)
        val executor = Executors.newSingleThreadExecutor()
        val controller = Mode2SiteDiscoveryController(
            blacklistStore = blacklistStore,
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

    @Test fun stopMidScanPreservesContinuationSoContinueScanResumesRelayRound() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val port = server.address.port

        server.createContext("/robots.txt") { ex ->
            ex.sendResponseHeaders(404, -1)
            ex.close()
        }
        server.createContext("/") { ex ->
            val links = (1..20).joinToString("") { "<a href=\"/video/BV100$it\">Relay Clip $it</a>" }
            val html = "<html><body>$links</body></html>".toByteArray()
            ex.responseHeaders.add("Content-Type", "text/html; charset=utf-8")
            ex.sendResponseHeaders(200, html.size.toLong())
            ex.responseBody.use { it.write(html) }
        }
        for (i in 1..20) {
            server.createContext("/video/BV100$i") { ex ->
                Thread.sleep(80L)
                val html = "<html><head><title>Relay Clip $i</title></head><body><video src='https://cdn.example.org/$i.mp4'></video></body></html>".toByteArray()
                ex.responseHeaders.add("Content-Type", "text/html; charset=utf-8")
                ex.sendResponseHeaders(200, html.size.toLong())
                ex.responseBody.use { it.write(html) }
            }
        }
        server.start()

        val blacklistStore = SiteBlacklistStore.inMemoryForTest()
        val crawler = BoundedSiteVideoCrawler(allowLoopbackForDebug = true)
        val executor = Executors.newSingleThreadExecutor()
        val controller = Mode2SiteDiscoveryController(
            blacklistStore = blacklistStore,
            crawler = crawler,
            dispatchToMain = { it() },
            executor = executor,
            ownsCrawler = true,
        )

        try {
            controller.updateCrawlBudget(maxPages = 24, maxMainSitePages = 16, roundTimeoutSeconds = 20)
            assertTrue(controller.startSiteCrawl("http://127.0.0.1:$port/"))
            awaitState(controller) { it.items.isNotEmpty() }

            controller.stop()
            awaitState(controller) { !it.searching && it.canContinueScan }
            assertEquals(Mode2StatusKind.STOPPED, controller.state.statusMessageKey)
            assertEquals(1, controller.state.scanRound)
            assertTrue(controller.state.remainingQueueCount > 0)
            val stoppedItemCount = controller.state.items.size
            assertTrue(stoppedItemCount in 1..19)

            assertTrue(controller.continueScan())
            awaitState(controller) { !it.searching && it.scanRound == 2 && it.statusMessageKey == Mode2StatusKind.COMPLETED }
            assertEquals(20, controller.state.items.size)
            assertFalse(controller.state.canContinueScan)
            assertEquals(0, controller.state.remainingQueueCount)
        } finally {
            controller.close()
            server.stop(0)
        }
    }

    @Test fun challengeBlockedOnEntryAndMidScanRetainsTargetUrlWithoutEmptyCheckpoint() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val port = server.address.port
        var serveChallenge = true

        server.createContext("/robots.txt") { ex ->
            ex.sendResponseHeaders(404, -1)
            ex.close()
        }
        server.createContext("/") { ex ->
            if (serveChallenge) {
                val body = "<html><head><title>Just a moment...</title></head><body>Verify you are human</body></html>".toByteArray()
                ex.responseHeaders.add("Content-Type", "text/html; charset=utf-8")
                ex.responseHeaders.add("cf-mitigated", "challenge")
                ex.sendResponseHeaders(403, body.size.toLong())
                ex.responseBody.use { it.write(body) }
            } else {
                val body = "<html><body><a href=\"/watch/v1\">OK Clip</a><a href=\"/watch/v2\">Blocked Clip</a></body></html>".toByteArray()
                ex.responseHeaders.add("Content-Type", "text/html; charset=utf-8")
                ex.sendResponseHeaders(200, body.size.toLong())
                ex.responseBody.use { it.write(body) }
            }
        }
        server.createContext("/watch/v1") { ex ->
            val html = "<html><head><title>OK Clip</title></head><body><video src='https://cdn.example.org/ok.mp4'></video></body></html>".toByteArray()
            ex.responseHeaders.add("Content-Type", "text/html; charset=utf-8")
            ex.sendResponseHeaders(200, html.size.toLong())
            ex.responseBody.use { it.write(html) }
        }
        server.createContext("/watch/v2") { ex ->
            val body = "<html><body>Challenge gate</body></html>".toByteArray()
            ex.responseHeaders.add("Content-Type", "text/html; charset=utf-8")
            ex.responseHeaders.add("cf-mitigated", "challenge")
            ex.sendResponseHeaders(403, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        server.start()

        val blacklistStore = SiteBlacklistStore.inMemoryForTest()
        val crawler = BoundedSiteVideoCrawler(allowLoopbackForDebug = true)
        val executor = Executors.newSingleThreadExecutor()
        val controller = Mode2SiteDiscoveryController(
            blacklistStore = blacklistStore,
            crawler = crawler,
            dispatchToMain = { it() },
            executor = executor,
            ownsCrawler = true,
            checkpointStore = Mode2ScanCheckpointStore.inMemoryForTest(),
        )

        try {
            val targetUrl = "http://127.0.0.1:$port/"
            assertTrue(controller.startSiteCrawl(targetUrl))
            awaitState(controller) { !it.searching && it.statusMessageKey == Mode2StatusKind.CHALLENGE_BLOCKED }
            assertEquals(targetUrl, controller.state.challengeUrl)
            assertEquals("127.0.0.1", controller.state.challengeHost)
            assertEquals(0, controller.state.savedCheckpointCount)

            // Mid-scan challenge retains partial video results while reporting the challenge target URL.
            serveChallenge = false
            assertTrue(controller.startSiteCrawl(targetUrl))
            awaitState(controller) { !it.searching && it.statusMessageKey == Mode2StatusKind.COMPLETED }
            assertEquals(1, controller.state.items.size)
            assertEquals("127.0.0.1", controller.state.challengeHost)
            assertEquals(targetUrl, controller.state.challengeUrl)

            controller.clearResults()
            assertNull(controller.state.challengeUrl)
            assertNull(controller.state.challengeHost)
        } finally {
            controller.close()
            server.stop(0)
        }
    }

    @Test fun clearRestoredEntryUrlPreventsReRestoringClearedUrlAcrossUiVisits() {
        val blacklistStore = SiteBlacklistStore.inMemoryForTest()
        val crawler = BoundedSiteVideoCrawler(allowLoopbackForDebug = true)
        val executor = Executors.newSingleThreadExecutor()
        val backing = InMemoryStringBacking()
        val store = Mode2ScanCheckpointStore(backing)
        store.put(
            Mode2ScanCheckpoint(
                key = "site|example.org/",
                entryUrl = "https://example.org/",
                siteHost = "example.org",
                keyword = "",
                crawlFriendLinks = true,
                scanRound = 1,
                pagesScanned = 4,
                pageBudget = 24,
                updatedAtMillis = 1234L,
                items = listOf(
                    SiteVideoItem(
                        id = "vid-1",
                        pageUrl = "https://example.org/watch/1",
                        title = "Demo",
                        host = "example.org",
                        originHost = "example.org",
                        thumbnailUrl = null,
                        durationMs = null,
                        description = null,
                        verified = true,
                        fromFriendLink = false,
                        keywordMatched = false,
                        relevanceScore = 20,
                    ),
                ),
                continuation = null,
            ),
        )
        val controller = Mode2SiteDiscoveryController(
            blacklistStore = blacklistStore,
            crawler = crawler,
            dispatchToMain = { it() },
            executor = executor,
            ownsCrawler = true,
            checkpointStore = store,
        )
        try {
            assertNull(controller.state.restoredEntryUrl)
            assertTrue(controller.state.items.isEmpty())
            assertEquals(1, controller.state.savedCheckpointCount)
            assertTrue(controller.hasSavedCheckpointFor("https://example.org/"))
            assertTrue(controller.clearCurrentScanRecord("https://example.org/"))
            assertFalse(controller.hasSavedCheckpointFor("https://example.org/"))
            assertEquals(0, controller.state.savedCheckpointCount)
        } finally {
            controller.close()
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
