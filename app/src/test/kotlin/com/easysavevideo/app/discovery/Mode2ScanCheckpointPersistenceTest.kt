package com.easysavevideo.app.discovery

import com.easysavevideo.verification.local.BoundedSiteVideoCrawler
import com.sun.net.httpserver.HttpServer
import org.junit.Assert.*
import org.junit.Test
import java.net.InetSocketAddress
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class Mode2ScanCheckpointPersistenceTest {
    @Test
    fun checkpointPersistsAcrossRestartAutoResumesAndClearsSelectivelyOrAll() {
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

        val backing = InMemoryStringBacking()
        val blacklistStore = SiteBlacklistStore.inMemoryForTest()
        val siteUrl = "http://127.0.0.1:$port/"

        try {
            // Session 1: scan 8 pages and stop mid-site with a durable checkpoint.
            val exec1 = Executors.newSingleThreadExecutor()
            val c1 = Mode2SiteDiscoveryController(
                blacklistStore = blacklistStore,
                crawler = BoundedSiteVideoCrawler(allowLoopbackForDebug = true),
                dispatchToMain = { it() },
                executor = exec1,
                ownsCrawler = true,
                checkpointStore = Mode2ScanCheckpointStore(backing),
            )
            try {
                c1.updateCrawlBudget(maxPages = 8, maxMainSitePages = 8, roundTimeoutSeconds = 20)
                c1.updatePageSize(6)
                assertTrue(c1.startSiteCrawl(siteUrl))
                exec1.submit {}.get(10, TimeUnit.SECONDS)

                assertFalse(c1.state.searching)
                assertEquals(7, c1.state.items.size)
                assertTrue(c1.state.canContinueScan)
                assertTrue(c1.state.hasCurrentCheckpoint)
                assertEquals(1, c1.state.savedCheckpointCount)
                assertEquals(1, c1.state.scanRound)
            } finally {
                c1.close()
                exec1.shutdownNow()
            }

            // Session 2 (simulated app restart): restored state + auto-resume on same URL.
            val exec2 = Executors.newSingleThreadExecutor()
            val c2 = Mode2SiteDiscoveryController(
                blacklistStore = blacklistStore,
                crawler = BoundedSiteVideoCrawler(allowLoopbackForDebug = true),
                dispatchToMain = { it() },
                executor = exec2,
                ownsCrawler = true,
                checkpointStore = Mode2ScanCheckpointStore(backing),
            )
            try {
                assertEquals(siteUrl, c2.state.restoredEntryUrl)
                assertEquals(7, c2.state.items.size)
                assertTrue(c2.state.hasCurrentCheckpoint)
                assertTrue(c2.state.canContinueScan)
                assertEquals(1, c2.state.savedCheckpointCount)

                // Re-submitting the same site without keyword auto-resumes from checkpoint.
                c2.updateCrawlBudget(maxPages = 8, maxMainSitePages = 8, roundTimeoutSeconds = 20)
                assertTrue(c2.startSiteCrawl(siteUrl))
                exec2.submit {}.get(10, TimeUnit.SECONDS)

                assertEquals(14, c2.state.items.size)
                assertFalse(c2.state.canContinueScan)
                assertEquals(2, c2.state.scanRound)

                // Searching a keyword without an address is rejected cleanly.
                assertFalse(c2.searchKeyword("Clip", ""))
                assertEquals(Mode2StatusKind.MISSING_SITE_URL, c2.state.statusMessageKey)

                // Searching a keyword on the same site maintains an independent checkpoint.
                c2.updateCrawlBudget(maxPages = 8, maxMainSitePages = 8, roundTimeoutSeconds = 20)
                assertTrue(c2.searchKeyword("Clip", siteUrl))
                exec2.submit {}.get(10, TimeUnit.SECONDS)

                assertTrue(c2.state.hasCurrentCheckpoint)
                assertEquals(2, c2.state.savedCheckpointCount)

                // Clear current (site, keyword) checkpoint only; no-keyword checkpoint remains.
                assertTrue(c2.clearCurrentScanRecord())
                assertFalse(c2.state.hasCurrentCheckpoint)
                assertTrue(c2.state.items.isEmpty())
                assertEquals(1, c2.state.savedCheckpointCount)

                // Clear all scan checkpoints globally.
                c2.clearAllScanRecords()
                assertEquals(0, c2.state.savedCheckpointCount)
                assertFalse(c2.state.hasCurrentCheckpoint)
            } finally {
                c2.close()
                exec2.shutdownNow()
            }

            // Session 3: clean slate after clearing all checkpoints.
            val exec3 = Executors.newSingleThreadExecutor()
            val c3 = Mode2SiteDiscoveryController(
                blacklistStore = blacklistStore,
                crawler = BoundedSiteVideoCrawler(allowLoopbackForDebug = true),
                dispatchToMain = { it() },
                executor = exec3,
                ownsCrawler = true,
                checkpointStore = Mode2ScanCheckpointStore(backing),
            )
            try {
                assertNull(c3.state.restoredEntryUrl)
                assertTrue(c3.state.items.isEmpty())
                assertEquals(0, c3.state.savedCheckpointCount)
            } finally {
                c3.close()
                exec3.shutdownNow()
            }
        } finally {
            server.stop(0)
        }
    }
}
