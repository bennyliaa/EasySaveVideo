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

            // Session 2 (simulated app restart): clean initial address/results (no auto-prefill),
            // while saved relay checkpoint remains on disk and auto-resumes when opening the site.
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
                assertNull(c2.state.restoredEntryUrl)
                assertTrue(c2.state.items.isEmpty())
                assertFalse(c2.state.hasCurrentCheckpoint)
                assertEquals(1, c2.state.savedCheckpointCount)
                assertTrue(c2.hasSavedCheckpointFor(siteUrl))

                // Opening the site via ">" after app restart auto-resumes from checkpoint into round 2.
                c2.updateCrawlBudget(maxPages = 8, maxMainSitePages = 8, roundTimeoutSeconds = 20)
                assertTrue(c2.startSiteCrawl(siteUrl))
                exec2.submit {}.get(10, TimeUnit.SECONDS)

                assertEquals(14, c2.state.items.size)
                assertFalse(c2.state.canContinueScan)
                assertEquals(2, c2.state.scanRound)
                assertTrue(c2.state.hasCurrentCheckpoint)

                // Clearing results wipes on-screen list only, leaving saved relay checkpoint intact.
                c2.clearResults()
                assertTrue(c2.state.items.isEmpty())
                assertEquals(1, c2.state.savedCheckpointCount)
                assertTrue(c2.hasSavedCheckpointFor(siteUrl))

                // Clear scan record by input URL deletes the saved checkpoint; next scan starts fresh from round 1.
                assertTrue(c2.clearCurrentScanRecord(siteUrl))
                assertEquals(0, c2.state.savedCheckpointCount)
                assertFalse(c2.hasSavedCheckpointFor(siteUrl))

                c2.updateCrawlBudget(maxPages = 4, maxMainSitePages = 4, roundTimeoutSeconds = 20)
                assertTrue(c2.startSiteCrawl(siteUrl))
                exec2.submit {}.get(10, TimeUnit.SECONDS)

                assertEquals(7, c2.state.items.size)
                assertTrue(c2.state.canContinueScan)
                assertEquals(1, c2.state.scanRound)
                assertEquals(1, c2.state.savedCheckpointCount)
            } finally {
                c2.close()
                exec2.shutdownNow()
            }

            // Session 2b (simulated app restart before clear button tap)
            val exec2b = Executors.newSingleThreadExecutor()
            val c2b = Mode2SiteDiscoveryController(
                blacklistStore = blacklistStore,
                crawler = BoundedSiteVideoCrawler(allowLoopbackForDebug = true),
                dispatchToMain = { it() },
                executor = exec2b,
                ownsCrawler = true,
                checkpointStore = Mode2ScanCheckpointStore(backing),
            )
            try {
                assertNull(c2b.state.restoredEntryUrl)
                assertTrue(c2b.hasSavedCheckpointFor(siteUrl))
                assertTrue(c2b.clearCurrentScanRecord(siteUrl))
                assertFalse(c2b.hasSavedCheckpointFor(siteUrl))
                assertEquals(0, c2b.state.savedCheckpointCount)

                c2b.updateCrawlBudget(maxPages = 8, maxMainSitePages = 8, roundTimeoutSeconds = 20)
                assertTrue(c2b.startSiteCrawl(siteUrl))
                exec2b.submit {}.get(10, TimeUnit.SECONDS)
                assertEquals(1, c2b.state.scanRound)
                assertEquals(1, c2b.state.savedCheckpointCount)

                // Searching a keyword without an address runs open-web small-site search cleanly (no seeds in offline stub).
                assertTrue(c2b.searchKeyword("Clip", ""))
                exec2b.submit {}.get(10, TimeUnit.SECONDS)
                assertEquals(Mode2StatusKind.NO_MATCHES, c2b.state.statusMessageKey)

                // Searching a keyword on the same site maintains an independent checkpoint.
                assertTrue(c2b.searchKeyword("Clip", siteUrl))
                exec2b.submit {}.get(10, TimeUnit.SECONDS)

                assertTrue(c2b.state.hasCurrentCheckpoint)
                assertEquals(2, c2b.state.savedCheckpointCount)

                // Clear current (site, keyword) checkpoint only; no-keyword checkpoint remains.
                assertTrue(c2b.clearCurrentScanRecord())
                assertFalse(c2b.state.hasCurrentCheckpoint)
                assertTrue(c2b.state.items.isEmpty())
                assertEquals(1, c2b.state.savedCheckpointCount)

                // Clear all scan checkpoints globally.
                c2b.clearAllScanRecords()
                assertEquals(0, c2b.state.savedCheckpointCount)
                assertFalse(c2b.state.hasCurrentCheckpoint)
            } finally {
                c2b.close()
                exec2b.shutdownNow()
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
