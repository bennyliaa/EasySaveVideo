package com.easysavevideo.app.discovery

import androidx.compose.ui.graphics.ImageBitmap
import com.easysavevideo.app.storage.DiscoveryCheckpointCodec
import com.easysavevideo.discovery.DiscoveryCheckpoint
import com.easysavevideo.discovery.DiscoveryLimits
import com.easysavevideo.discovery.InMemoryDiscoveryStore
import com.easysavevideo.discovery.PageSnapshot
import com.easysavevideo.discovery.PoolEntry
import com.easysavevideo.discovery.PoolState
import com.easysavevideo.discovery.ResultNormalizer
import com.easysavevideo.discovery.RawVideoResult
import com.easysavevideo.discovery.SearchProfile
import com.easysavevideo.discovery.SessionStamp
import com.easysavevideo.discovery.VideoDiscoveryCoordinator
import com.easysavevideo.discovery.ProviderRegistry
import com.easysavevideo.discovery.IsolatedProviderRuntime
import com.easysavevideo.discovery.ValidationPipeline
import com.easysavevideo.discovery.DiscoveryTimer
import com.easysavevideo.discovery.CancellationHandle
import com.easysavevideo.verification.local.BoundedSiteVideoCrawler
import com.sun.net.httpserver.HttpServer
import org.junit.Assert.*
import org.junit.Test
import java.lang.reflect.Proxy
import java.net.InetSocketAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class BlacklistAndMode2ControllerTest {
    @Test fun siteBlacklistStorePersistsNormalizesCapsAt500AndNotifiesListeners() {
        val backing = InMemoryStringBacking()
        val store = SiteBlacklistStore(backing)
        val events = mutableListOf<Set<String>>()
        val sub = store.addListener { events += it }

        assertEquals("vids.stary.pc.pl", store.addDomain("https://WWW.vids.stary.pc.pl/watch?v=1"))
        assertEquals("a.com", store.addDomain("www.a.com"))
        assertNull(store.addDomain("com"))
        assertTrue(store.isBlockedUrl("https://cdn.vids.stary.pc.pl/x"))
        assertFalse(store.isBlockedUrl("https://other.pc.pl/x"))
        assertTrue(store.isBlockedUrl("https://sub.a.com/x"))
        assertEquals(2, events.size)

        // Reload from persisted backing.
        val reloaded = SiteBlacklistStore(backing)
        assertEquals(setOf("vids.stary.pc.pl", "a.com"), reloaded.blockedDomains)

        assertTrue(reloaded.removeDomain("https://www.a.com/x"))
        assertEquals(setOf("vids.stary.pc.pl"), reloaded.blockedDomains)

        // Cap at 500 entries.
        val cappedStore = SiteBlacklistStore.inMemoryForTest()
        for (i in 1..500) {
            assertNotNull("Failed at $i", cappedStore.addDomain("site$i.example"))
        }
        assertEquals(500, cappedStore.blockedDomains.size)
        assertNull(cappedStore.addDomain("overflow.example"))
        assertEquals(500, cappedStore.blockedDomains.size)

        reloaded.clearAll()
        assertTrue(reloaded.blockedDomains.isEmpty())
        sub.close()
    }

    @Test fun hiddenSiteSourceStorePersistsCapsAt32FiltersBlacklistAndIsAbsentFromVisibleProviders() {
        val backing = InMemoryStringBacking()
        var now = 1000L
        val store = HiddenSiteSourceStore(backing) { ++now }

        val first = store.addOrTouchSite("https://www.alpha.example/watch/1")!!
        assertEquals("alpha.example", first.host)
        assertEquals("https://www.alpha.example/", first.siteRootUrl)

        store.addOrTouchSite("https://beta.example/")
        val reloaded = HiddenSiteSourceStore(backing) { ++now }
        assertEquals(listOf("beta.example", "alpha.example"), reloaded.sites().map { it.host })
        assertEquals(listOf("beta.example"), reloaded.sites(setOf("alpha.example")).map { it.host })
        assertTrue(reloaded.removeSite("beta.example"))
        assertEquals(listOf("alpha.example"), reloaded.sites().map { it.host })

        // Verify cap of 32 evicts least-recently-crawled.
        val capStore = HiddenSiteSourceStore.inMemoryForTest { ++now }
        for (i in 1..35) {
            capStore.addOrTouchSite("https://site$i.example/")
        }
        val listed = capStore.sites()
        assertEquals(32, listed.size)
        assertFalse(listed.any { it.host == "site1.example" })
        assertTrue(listed.any { it.host == "site35.example" })

        // Visible OpenVideoProvidersRegistration & BuildDiscovery never expose hidden site sources.
        val visibleIds = OpenVideoProvidersRegistration.providersForConfig().map { it.descriptor.id }
        assertFalse(visibleIds.any { "alpha" in it || "hidden" in it || "mode2" in it })
    }

    @Test fun mode2ControllerCrawlsStreamsSearchesKeywordsAndReactivelyDropsBlacklistedItems() {
        val mainServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val friendServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val mainPort = mainServer.address.port
        val friendPort = friendServer.address.port

        mainServer.createContext("/robots.txt") { ex ->
            ex.sendResponseHeaders(404, -1)
            ex.close()
        }
        mainServer.createContext("/") { ex ->
            val html = """
                <html><body>
                  <form action="/search" method="get">
                    <input type="search" name="q">
                  </form>
                  <a href="/watch/galaxy">Galaxy Tour</a>
                  <a href="/watch/cooking">Daily Cooking</a>
                  <div class="friendlink">
                    <h4>友情链接</h4>
                    <a href="http://localhost:$friendPort/">Friend Site</a>
                  </div>
                </body></html>
            """.trimIndent().toByteArray()
            ex.responseHeaders.add("Content-Type", "text/html; charset=utf-8")
            ex.sendResponseHeaders(200, html.size.toLong())
            ex.responseBody.use { it.write(html) }
        }
        mainServer.createContext("/watch/galaxy") { ex ->
            val html = "<html><head><title>Galaxy Tour 4K</title></head><body><video src='https://cdn.example.org/galaxy.mp4'></video></body></html>".toByteArray()
            ex.responseHeaders.add("Content-Type", "text/html; charset=utf-8")
            ex.sendResponseHeaders(200, html.size.toLong())
            ex.responseBody.use { it.write(html) }
        }
        mainServer.createContext("/watch/cooking") { ex ->
            val html = "<html><head><title>Daily Cooking</title></head><body><video src='https://cdn.example.org/cook.mp4'></video></body></html>".toByteArray()
            ex.responseHeaders.add("Content-Type", "text/html; charset=utf-8")
            ex.sendResponseHeaders(200, html.size.toLong())
            ex.responseBody.use { it.write(html) }
        }
        mainServer.createContext("/search") { ex ->
            val query = ex.requestURI.rawQuery.orEmpty()
            val html = if ("galaxy" in query || "nebula" in query) {
                "<html><body><a href='/watch/nebula'>Nebula Explorer</a></body></html>"
            } else {
                "<html><body><p>None</p></body></html>"
            }.toByteArray()
            ex.responseHeaders.add("Content-Type", "text/html; charset=utf-8")
            ex.sendResponseHeaders(200, html.size.toLong())
            ex.responseBody.use { it.write(html) }
        }
        mainServer.createContext("/watch/nebula") { ex ->
            val html = "<html><head><title>Nebula Explorer</title></head><body><video src='https://cdn.example.org/nebula.mp4'></video></body></html>".toByteArray()
            ex.responseHeaders.add("Content-Type", "text/html; charset=utf-8")
            ex.sendResponseHeaders(200, html.size.toLong())
            ex.responseBody.use { it.write(html) }
        }

        friendServer.createContext("/robots.txt") { ex ->
            ex.sendResponseHeaders(404, -1)
            ex.close()
        }
        friendServer.createContext("/") { ex ->
            val html = "<html><body><a href='/play/friend-galaxy'>Friend Galaxy JS</a></body></html>".toByteArray()
            ex.responseHeaders.add("Content-Type", "text/html; charset=utf-8")
            ex.sendResponseHeaders(200, html.size.toLong())
            ex.responseBody.use { it.write(html) }
        }
        friendServer.createContext("/play/friend-galaxy") { ex ->
            val html = """
                <html><head><title>Friend Galaxy JS</title><meta property="og:image" content="https://cdn.example.org/fg.jpg"></head>
                <body><div id="player" class="video-player"></div></body></html>
            """.trimIndent().toByteArray()
            ex.responseHeaders.add("Content-Type", "text/html; charset=utf-8")
            ex.sendResponseHeaders(200, html.size.toLong())
            ex.responseBody.use { it.write(html) }
        }

        mainServer.start()
        friendServer.start()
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
            // Invalid URL
            assertFalse(controller.startSiteCrawl("javascript:alert(1)"))
            assertEquals(Mode2StatusKind.INVALID_URL, controller.state.statusMessageKey)

            // Valid crawl (main + friend link)
            assertTrue(controller.startSiteCrawl("http://127.0.0.1:$mainPort/"))
            awaitState(controller) { !it.searching && it.statusMessageKey == Mode2StatusKind.COMPLETED }

            assertEquals(1, controller.state.hiddenSiteCount)
            assertEquals(3, controller.state.items.size)
            assertEquals(2, controller.state.directSiteCount)
            assertEquals(1, controller.state.friendLinkCount)
            assertEquals(Mode2ContentFilter.DIRECT_SITE, controller.state.contentFilter)
            assertTrue(controller.state.visibleItems.all { !it.fromFriendLink })
            assertEquals(2, controller.state.visibleItems.size)
            controller.setContentFilter(Mode2ContentFilter.FRIEND_LINKS)
            assertEquals(Mode2ContentFilter.FRIEND_LINKS, controller.state.contentFilter)
            assertEquals(1, controller.state.visibleItems.size)
            assertTrue(controller.state.visibleItems.all { it.fromFriendLink })
            controller.setContentFilter(Mode2ContentFilter.DIRECT_SITE)
            assertTrue(controller.state.items.any { it.pageUrl.endsWith("/watch/galaxy") && it.verified && !it.fromFriendLink })
            assertTrue(controller.state.items.any { it.pageUrl.endsWith("/play/friend-galaxy") && !it.verified && it.fromFriendLink })

            // Keyword search matching cached + form results, excluding unrelated cooking clip!
            assertTrue(controller.searchKeyword("nebula"))
            awaitState(controller) { !it.searching }
            assertEquals(listOf("Nebula Explorer"), controller.state.items.map { it.title })

            // Keyword search matching cached main + friend galaxy items
            assertTrue(controller.searchKeyword("galaxy"))
            awaitState(controller) { !it.searching }
            assertEquals(2, controller.state.items.size)
            assertTrue(controller.state.items.none { it.title == "Daily Cooking" })

            // Blacklisting localhost removes friend item immediately!
            blacklistStore.addDomain("localhost")
            assertEquals(1, controller.state.items.size)
            assertTrue(controller.state.items.all { it.host == "127.0.0.1" })

            // Blacklisting 127.0.0.1 stops and blocks crawl
            blacklistStore.addDomain("127.0.0.1")
            assertTrue(controller.state.items.isEmpty())
            assertFalse(controller.startSiteCrawl("http://127.0.0.1:$mainPort/"))
            assertEquals(Mode2StatusKind.SITE_BLACKLISTED, controller.state.statusMessageKey)

            controller.clearResults()
            assertEquals(Mode2StatusKind.IDLE, controller.state.statusMessageKey)
        } finally {
            controller.close()
            mainServer.stop(0)
            friendServer.stop(0)
        }
    }

    @Test fun applyBlacklistScrubbedPoolPassesDiscoveryCheckpointCodecValidation() {
        val store = InMemoryDiscoveryStore()
        val timer = object : DiscoveryTimer {
            override fun schedule(delayMillis: Long, action: () -> Unit): CancellationHandle = CancellationHandle {}
        }
        val rBad = ResultNormalizer.normalize(RawVideoResult("https://bad.example/1", true, title = "Bad"), "src")!!
        val rGood = ResultNormalizer.normalize(RawVideoResult("https://good.example/2", true, title = "Good"), "src")!!
        val stamp = SessionStamp("s-codec", 1)
        val initialPool = PoolState(
            entries = listOf(PoolEntry(rBad, 100L, 0L), PoolEntry(rGood, 101L, 1L)),
            pages = listOf(
                PageSnapshot(stamp, 0L, 0, listOf(rBad.resultId), 20),
                PageSnapshot(stamp, 0L, 1, listOf(rGood.resultId), 20),
            ),
            viewRevision = 0L,
            nextOrder = 2L,
        )
        store.transaction {
            putCheckpoint(DiscoveryCheckpoint(stamp, SearchProfile("p1", "clip"), initialPool))
        }
        var blocked = emptySet<String>()
        val runtime = IsolatedProviderRuntime(ValidationPipeline(blacklistedDomains = { blocked }), timer)
        val coordinator = VideoDiscoveryCoordinator(
            registry = ProviderRegistry(emptyList()),
            runtime = runtime,
            durableStore = store,
            timer = timer,
            blacklistedDomains = { blocked },
        )
        try {
            assertTrue(coordinator.restore("s-codec"))
            blocked = setOf("bad.example")
            coordinator.applyBlacklist(blocked)
            val updated = coordinator.currentCheckpoint()!!
            val encoded = DiscoveryCheckpointCodec.encode(updated)
            val decoded = DiscoveryCheckpointCodec.decode(encoded)
            assertEquals(1, decoded.pool.pages.size)
            assertEquals(0, decoded.pool.pages[0].pageIndex)
            assertEquals(listOf(rGood.resultId), decoded.pool.pages[0].orderedResultIds)
        } finally {
            coordinator.close()
            runtime.close()
        }
    }

    @Test fun mode2ThumbnailForDeduplicatesCachesRespectsBlacklistAndClears() {
        val blacklistStore = SiteBlacklistStore.inMemoryForTest()
        val hiddenStore = HiddenSiteSourceStore.inMemoryForTest()
        val crawler = BoundedSiteVideoCrawler(allowLoopbackForDebug = true)
        val executor = Executors.newSingleThreadExecutor()
        val thumbExecutor = Executors.newSingleThreadExecutor()
        val fakeBitmap = Proxy.newProxyInstance(
            ImageBitmap::class.java.classLoader,
            arrayOf(ImageBitmap::class.java),
        ) { _, method, _ ->
            when (method.name) {
                "getWidth" -> 160
                "getHeight" -> 90
                "getHasAlpha" -> false
                "toString" -> "FakeImageBitmap"
                "hashCode" -> 7
                "equals" -> false
                else -> null
            }
        } as ImageBitmap
        val fetchCount = AtomicInteger(0)
        val latch = CountDownLatch(1)
        val controller = Mode2SiteDiscoveryController(
            blacklistStore = blacklistStore,
            hiddenSourceStore = hiddenStore,
            crawler = crawler,
            dispatchToMain = { it() },
            executor = executor,
            ownsCrawler = true,
            thumbnailFetcher = { url, cancellation ->
                assertFalse(cancellation.isCancelled)
                assertEquals("https://cdn.example.org/thumb.jpg", url)
                fetchCount.incrementAndGet()
                fakeBitmap.also { latch.countDown() }
            },
            thumbnailExecutor = thumbExecutor,
            ownsThumbnailExecutor = true,
        )
        try {
            val allowedItem = SiteVideoItem(
                id = "item-1",
                pageUrl = "https://good.example/watch/1",
                title = "Good Clip",
                host = "good.example",
                originHost = "good.example",
                thumbnailUrl = "https://cdn.example.org/thumb.jpg",
                durationMs = 15_000L,
                description = null,
                verified = true,
                fromFriendLink = false,
                keywordMatched = false,
                relevanceScore = 10,
            )
            // First request schedules fetch and deduplicates concurrent repeat calls.
            assertNull(controller.thumbnailFor(allowedItem))
            assertNull(controller.thumbnailFor(allowedItem))
            assertTrue(latch.await(3, TimeUnit.SECONDS))
            val deadline = System.currentTimeMillis() + 3_000L
            while (controller.thumbnailFor(allowedItem) == null && System.currentTimeMillis() < deadline) {
                Thread.sleep(10)
            }
            assertSame(fakeBitmap, controller.thumbnailFor(allowedItem))
            assertEquals(1, fetchCount.get())

            // Blacklisted thumbnail URL is never fetched.
            blacklistStore.addDomain("badthumb.example")
            val blockedThumbItem = allowedItem.copy(
                id = "item-2",
                thumbnailUrl = "https://cdn.badthumb.example/secret.jpg",
            )
            assertNull(controller.thumbnailFor(blockedThumbItem))
            assertEquals(1, fetchCount.get())

            // Clearing results clears cached thumbnails too.
            controller.clearResults()
            assertNull(controller.thumbnailFor(allowedItem))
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
