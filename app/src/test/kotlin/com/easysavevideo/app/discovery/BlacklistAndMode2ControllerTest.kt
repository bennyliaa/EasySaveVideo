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
import com.easysavevideo.verification.local.OpenWebEngineKind
import com.easysavevideo.verification.local.OpenWebEngineSpec
import com.easysavevideo.verification.local.OpenWebSmallSiteExplorer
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

    @Test fun visibleProvidersStayIsolatedFromMode2ArbitraryUrls() {
        val visibleIds = OpenVideoProvidersRegistration.providersForConfig().map { it.descriptor.id }
        assertFalse(visibleIds.any { "alpha" in it || "hidden" in it || "mode2" in it })
    }

    @Test fun mode2ControllerCrawlsStreamsSearchesKeywordsAndIgnoresSiteBlacklist() {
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
            val mainUrl = "http://127.0.0.1:$mainPort/"

            // Blank URL runs open-web small-site search cleanly (0 seeds when offline explorer stub is used).
            assertTrue(controller.searchKeyword("nebula", ""))
            awaitState(controller) { !it.searching }
            assertEquals(Mode2StatusKind.NO_MATCHES, controller.state.statusMessageKey)
            assertFalse(controller.searchKeyword("nebula", "javascript:alert(1)"))
            assertEquals(Mode2StatusKind.INVALID_URL, controller.state.statusMessageKey)

            // Keyword search works directly on an entered URL even before scanning the homepage.
            assertTrue(controller.searchKeyword("nebula", mainUrl))
            awaitState(controller) { !it.searching && it.items.isNotEmpty() }
            assertEquals(listOf("Nebula Explorer"), controller.state.items.map { it.title })

            // Invalid URL crawl
            assertFalse(controller.startSiteCrawl("javascript:alert(1)"))
            assertEquals(Mode2StatusKind.INVALID_URL, controller.state.statusMessageKey)

            // Valid crawl (main + friend link)
            assertTrue(controller.startSiteCrawl(mainUrl))
            awaitState(controller) { !it.searching && it.statusMessageKey == Mode2StatusKind.COMPLETED }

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

            // Keyword search matching cached main + friend galaxy items
            assertTrue(controller.searchKeyword("galaxy", mainUrl))
            awaitState(controller) { !it.searching }
            assertEquals(2, controller.state.items.size)
            assertTrue(controller.state.items.none { it.title == "Daily Cooking" })

            // Blacklist applies strictly to Provider search: Mode 2 keeps items and still crawls/searches blacklisted hosts.
            blacklistStore.addDomain("localhost")
            assertEquals(2, controller.state.items.size)
            assertTrue(controller.state.items.any { it.host == "127.0.0.1" })
            assertTrue(controller.state.items.any { it.host == "localhost" })

            blacklistStore.addDomain("127.0.0.1")
            assertEquals(2, controller.state.items.size)
            assertTrue(controller.startSiteCrawl(mainUrl, resumeFromCheckpoint = false))
            awaitState(controller) { !it.searching && it.statusMessageKey == Mode2StatusKind.COMPLETED }
            assertEquals(3, controller.state.items.size)

            assertTrue(controller.searchKeyword("galaxy", mainUrl))
            awaitState(controller) { !it.searching && it.statusMessageKey == Mode2StatusKind.COMPLETED }
            assertEquals(2, controller.state.items.size)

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

    @Test fun mode2ThumbnailForDeduplicatesCachesIgnoresBlacklistAndClears() {
        val blacklistStore = SiteBlacklistStore.inMemoryForTest()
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
        val latchSecond = CountDownLatch(1)
        val controller = Mode2SiteDiscoveryController(
            blacklistStore = blacklistStore,
            crawler = crawler,
            dispatchToMain = { it() },
            executor = executor,
            ownsCrawler = true,
            thumbnailFetcher = { url, cancellation ->
                assertFalse(cancellation.isCancelled)
                fetchCount.incrementAndGet()
                when (url) {
                    "https://cdn.example.org/thumb.jpg" -> fakeBitmap.also { latch.countDown() }
                    "https://cdn.badthumb.example/secret.jpg" -> fakeBitmap.also { latchSecond.countDown() }
                    else -> {
                        fail("Unexpected thumbnail URL: $url")
                        null
                    }
                }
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

            // Blacklisting a host does NOT block Mode 2 thumbnail fetch.
            blacklistStore.addDomain("badthumb.example")
            val secondItem = allowedItem.copy(
                id = "item-2",
                thumbnailUrl = "https://cdn.badthumb.example/secret.jpg",
            )
            assertNull(controller.thumbnailFor(secondItem))
            assertTrue(latchSecond.await(3, TimeUnit.SECONDS))
            val deadlineSecond = System.currentTimeMillis() + 3_000L
            while (controller.thumbnailFor(secondItem) == null && System.currentTimeMillis() < deadlineSecond) {
                Thread.sleep(10)
            }
            assertSame(fakeBitmap, controller.thumbnailFor(secondItem))
            assertEquals(2, fetchCount.get())

            // Clearing results clears cached thumbnails too.
            controller.clearResults()
            assertNull(controller.thumbnailFor(allowedItem))
        } finally {
            controller.close()
        }
    }

    @Test fun mode2BlankUrlSearchesOpenWebSmallSitesDeepProbesEpisodesObeysBlacklistAndLazyLoadsFriendLinks() {
        val searchServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val smallSiteServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val friendSiteServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val searchPort = searchServer.address.port
        val smallPort = smallSiteServer.address.port
        val friendPort = friendSiteServer.address.port

        searchServer.createContext("/serp") { ex ->
            val html = """
                <html><body>
                  <div class="res-list">
                    <h3>火影忍者疾风传 在线观看</h3>
                    <a href="http://127.0.0.1:$smallPort/voddetail/501.html">小站详情页</a>
                    <a href="http://localhost:$friendPort/baike/huoying">纯图文百科噪音</a>
                  </div>
                </body></html>
            """.trimIndent().toByteArray()
            ex.responseHeaders.add("Content-Type", "text/html; charset=utf-8")
            ex.sendResponseHeaders(200, html.size.toLong())
            ex.responseBody.use { it.write(html) }
        }

        smallSiteServer.createContext("/robots.txt") { ex ->
            ex.sendResponseHeaders(404, -1)
            ex.close()
        }
        smallSiteServer.createContext("/") { ex ->
            val extraLinks = (1..6).joinToString("") { i ->
                """<a href="/watch/movie-$i">独立小站电影 $i</a>"""
            }
            val html = """
                <html><body>
                  <video autoplay muted loop src="https://cdn.example.org/hero.mp4"></video>
                  <a href="/watch/midnight-diner">深夜食堂</a>
                  <a href="/articles/guide-noise">旅游攻略图文</a>
                  $extraLinks
                </body></html>
            """.trimIndent().toByteArray()
            ex.responseHeaders.add("Content-Type", "text/html; charset=utf-8")
            ex.sendResponseHeaders(200, html.size.toLong())
            ex.responseBody.use { it.write(html) }
        }
        smallSiteServer.createContext("/articles/guide-noise") { ex ->
            val html = """
                <html><head><title>火影忍者攻略【2026】旅游指南</title><meta property="og:type" content="article"></head>
                <body><article><p>${"攻略正文".repeat(160)}</p><video src="https://cdn.example.org/promo.mp4"></video></article></body></html>
            """.trimIndent().toByteArray()
            ex.responseHeaders.add("Content-Type", "text/html; charset=utf-8")
            ex.sendResponseHeaders(200, html.size.toLong())
            ex.responseBody.use { it.write(html) }
        }
        for (i in 1..6) {
            smallSiteServer.createContext("/watch/movie-$i") { ex ->
                val html = """
                    <html><head><title>独立小站电影 $i 正片</title></head>
                    <body><video src="https://cdn.example.org/m-$i.mp4"></video></body></html>
                """.trimIndent().toByteArray()
                ex.responseHeaders.add("Content-Type", "text/html; charset=utf-8")
                ex.sendResponseHeaders(200, html.size.toLong())
                ex.responseBody.use { it.write(html) }
            }
        }
        smallSiteServer.createContext("/voddetail/501.html") { ex ->
            val html = """
                <html>
                <head>
                  <title>火影忍者疾风传 - 在线观看</title>
                  <meta property="og:image" content="https://cdn.example.org/naruto-poster.jpg">
                </head>
                <body>
                  <div class="module-play-list">
                    <a href="/vodplay/501-1-1.html">第01集</a>
                  </div>
                  <div class="recommend">
                    <a href="/watch/midnight-diner">深夜食堂</a>
                  </div>
                  <div class="friendlink">
                    <h4>友情链接</h4>
                    <a href="http://localhost:$friendPort/">伙伴小站</a>
                  </div>
                </body></html>
            """.trimIndent().toByteArray()
            ex.responseHeaders.add("Content-Type", "text/html; charset=utf-8")
            ex.sendResponseHeaders(200, html.size.toLong())
            ex.responseBody.use { it.write(html) }
        }
        smallSiteServer.createContext("/vodplay/501-1-1.html") { ex ->
            val html = """
                <html><head><title>第01集</title></head>
                <body><video src="https://cdn.example.org/501-1.mp4"></video></body></html>
            """.trimIndent().toByteArray()
            ex.responseHeaders.add("Content-Type", "text/html; charset=utf-8")
            ex.sendResponseHeaders(200, html.size.toLong())
            ex.responseBody.use { it.write(html) }
        }
        smallSiteServer.createContext("/watch/midnight-diner") { ex ->
            val html = """
                <html><head><title>深夜食堂 第01集</title></head>
                <body><video src="https://cdn.example.org/diner.mp4"></video></body></html>
            """.trimIndent().toByteArray()
            ex.responseHeaders.add("Content-Type", "text/html; charset=utf-8")
            ex.sendResponseHeaders(200, html.size.toLong())
            ex.responseBody.use { it.write(html) }
        }

        friendSiteServer.createContext("/robots.txt") { ex ->
            ex.sendResponseHeaders(404, -1)
            ex.close()
        }
        friendSiteServer.createContext("/") { ex ->
            val html = """
                <html><body>
                  <a href="/voddetail/909.html">海贼王</a>
                </body></html>
            """.trimIndent().toByteArray()
            ex.responseHeaders.add("Content-Type", "text/html; charset=utf-8")
            ex.sendResponseHeaders(200, html.size.toLong())
            ex.responseBody.use { it.write(html) }
        }
        friendSiteServer.createContext("/voddetail/909.html") { ex ->
            val html = """
                <html><head><title>海贼王 全集</title></head>
                <body><div class="playlist"><a href="/vodplay/909-1-1.html">第01集</a></div></body></html>
            """.trimIndent().toByteArray()
            ex.responseHeaders.add("Content-Type", "text/html; charset=utf-8")
            ex.sendResponseHeaders(200, html.size.toLong())
            ex.responseBody.use { it.write(html) }
        }
        friendSiteServer.createContext("/vodplay/909-1-1.html") { ex ->
            val html = """
                <html><head><title>第01集</title></head>
                <body><video src="https://cdn.example.org/op-1.mp4"></video></body></html>
            """.trimIndent().toByteArray()
            ex.responseHeaders.add("Content-Type", "text/html; charset=utf-8")
            ex.sendResponseHeaders(200, html.size.toLong())
            ex.responseBody.use { it.write(html) }
        }

        searchServer.start()
        smallSiteServer.start()
        friendSiteServer.start()

        val blacklistStore = SiteBlacklistStore.inMemoryForTest()
        val explorer = OpenWebSmallSiteExplorer.forTestSpecs(allowLoopbackForDebug = true) { _, _, _ ->
            listOf(
                OpenWebEngineSpec(
                    engineId = "local-so",
                    kind = OpenWebEngineKind.SO_MOBILE_WEB,
                    url = "http://127.0.0.1:$searchPort/serp",
                ),
            )
        }
        val controller = Mode2SiteDiscoveryController(
            blacklistStore = blacklistStore,
            crawler = BoundedSiteVideoCrawler(allowLoopbackForDebug = true),
            dispatchToMain = { it() },
            executor = Executors.newSingleThreadExecutor(),
            ownsCrawler = true,
            openWebExplorer = explorer,
            ownsOpenWebExplorer = true,
        )
        try {
            controller.updatePageSize(6)
            assertTrue(controller.searchKeyword("火影", ""))
            awaitState(controller) { !it.searching && it.statusMessageKey == Mode2StatusKind.COMPLETED }

            // Direct tab gets the deep-probed episode playback URL; Friend Links already accumulated 1 full page (6 items).
            assertEquals(Mode2ContentFilter.DIRECT_SITE, controller.state.contentFilter)
            assertEquals(1, controller.state.directSiteCount)
            assertEquals(6, controller.state.friendLinkCount)
            val directItem = controller.state.visibleItems.single()
            assertTrue(directItem.pageUrl.endsWith("/vodplay/501-1-1.html"))
            assertTrue(directItem.title!!.contains("火影忍者疾风传"))
            assertEquals("https://cdn.example.org/naruto-poster.jpg", directItem.thumbnailUrl)

            // Switching to Friend Links immediately displays the full filtered page of 6 non-keyword videos (0 root/article noise).
            controller.setContentFilter(Mode2ContentFilter.FRIEND_LINKS)
            assertEquals(Mode2ContentFilter.FRIEND_LINKS, controller.state.contentFilter)
            assertEquals(6, controller.state.pagedVisibleItems.size)
            assertFalse(controller.state.visibleItems.any { it.pageUrl.endsWith("/") || "guide-noise" in it.pageUrl })
            assertTrue(controller.state.canContinueScan)

            // Tapping Continue Scan on Friend Links crawls the remaining video pages from related/partner sites into Page 2.
            assertTrue(controller.continueScan())
            awaitState(controller) { !it.searching && it.friendLinkCount >= 8 }
            val allFriendUrls = controller.state.visibleItems.map { it.pageUrl }
            assertTrue(allFriendUrls.any { it.endsWith("/watch/midnight-diner") })
            assertTrue(allFriendUrls.any { it.endsWith("/vodplay/909-1-1.html") })
            assertTrue(controller.state.visibleItems.any { it.title!!.contains("海贼王") })

            // In blank-URL open-web mode, adding a domain to SiteBlacklistStore scrubs blocked items, queued frontier, and checkpoints immediately.
            val friendCard = controller.state.visibleItems.first { it.host == "localhost" }
            val extractedRoot = com.easysavevideo.discovery.SiteBlacklistPolicy.extractRootDomain(friendCard.pageUrl)!!
            assertEquals("localhost", extractedRoot)
            blacklistStore.addDomain(extractedRoot)
            assertFalse(controller.state.items.any { it.host == "localhost" })
            assertTrue(controller.state.items.any { it.host == "127.0.0.1" })

            // Subsequent search (both resuming checkpoint and fresh search) strictly filters out blacklisted domains.
            assertTrue(controller.searchKeyword("火影", "", resumeFromCheckpoint = false))
            awaitState(controller) { !it.searching && it.statusMessageKey == Mode2StatusKind.COMPLETED }
            assertFalse(controller.state.items.any { it.host == "localhost" })
            assertTrue(controller.state.items.any { it.host == "127.0.0.1" })

            // Blacklisting the remaining domain wipes open-web items & saved checkpoint,
            // while keeping canContinueScan = true so the user can immediately tap "继续扫描更多" to discover replacement sites!
            controller.setContentFilter(Mode2ContentFilter.FRIEND_LINKS)
            blacklistStore.addDomain("127.0.0.1")
            assertTrue(controller.state.items.isEmpty())
            assertTrue(controller.state.canContinueScan)
            assertEquals(0, controller.state.remainingQueueCount)
            assertFalse(controller.hasSavedCheckpointFor("", "火影"))

            // Tapping Continue Scan after blacklisting runs a fresh blacklist-filtered wave; when 0 non-blocked sites exist, it finishes cleanly.
            assertTrue(controller.continueScan())
            awaitState(controller) { !it.searching }
            assertTrue(controller.state.items.isEmpty())
            assertFalse(controller.state.canContinueScan)
        } finally {
            controller.close()
            searchServer.stop(0)
            smallSiteServer.stop(0)
            friendSiteServer.stop(0)
        }
    }

    @Test fun mode2OpenWebContinuouslyPaginatesAcrossBlacklistedAndSparseWavesUntilFullPageReturned() {
        val searchServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val contentServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val searchPort = searchServer.address.port
        val contentPort = contentServer.address.port
        val queriedWaves = java.util.Collections.synchronizedList(mutableListOf<Int>())

        searchServer.createContext("/serp") { ex ->
            val rawQuery = ex.requestURI.rawQuery.orEmpty()
            val wave = rawQuery.substringAfter("wave=", "0").substringBefore('&').toIntOrNull() ?: 0
            queriedWaves += wave
            val html = when (wave) {
                // Wave 0: 100% dominated by blacklisted sites -> local filter leaves 0 seeds!
                0 -> """
                    <html><body><div class="res-list">
                      <h3>猕猴桃 热门合集</h3>
                      <a href="https://www.youtube.com/watch?v=blk1">猕猴桃 YouTube 1</a>
                      <a href="https://www.bilibili.com/video/BV1blk2">猕猴桃 B站 2</a>
                      <a href="https://www.facebook.com/watch/?v=333">猕猴桃 FB 3</a>
                    </div></body></html>
                """.trimIndent()
                // Wave 1: only 2 valid small-site videos (< pageSize 6) -> pipeline MUST NOT stop here!
                1 -> """
                    <html><body><div class="res-list">
                      <h3>猕猴桃 种植视频</h3>
                      <a href="http://127.0.0.1:$contentPort/video/kiwi-1.html">猕猴桃视频 第1期</a>
                      <a href="http://127.0.0.1:$contentPort/video/kiwi-2.html">猕猴桃视频 第2期</a>
                      <a href="https://www.youtube.com/watch?v=blk4">猕猴桃 YouTube 4</a>
                    </div></body></html>
                """.trimIndent()
                // Wave 2: 4 more valid small-site videos -> fills user's 6-item page target!
                2 -> """
                    <html><body><div class="res-list">
                      <h3>猕猴桃 采摘现场</h3>
                      <a href="http://127.0.0.1:$contentPort/video/kiwi-3.html">猕猴桃视频 第3期</a>
                      <a href="http://127.0.0.1:$contentPort/video/kiwi-4.html">猕猴桃视频 第4期</a>
                      <a href="http://127.0.0.1:$contentPort/video/kiwi-5.html">猕猴桃视频 第5期</a>
                      <a href="http://127.0.0.1:$contentPort/video/kiwi-6.html">猕猴桃视频 第6期</a>
                    </div></body></html>
                """.trimIndent()
                else -> "<html><body></body></html>"
            }.toByteArray(Charsets.UTF_8)
            ex.responseHeaders.add("Content-Type", "text/html; charset=utf-8")
            ex.sendResponseHeaders(200, html.size.toLong())
            ex.responseBody.use { it.write(html) }
        }

        contentServer.createContext("/robots.txt") { ex ->
            ex.sendResponseHeaders(404, -1)
            ex.close()
        }
        for (i in 1..6) {
            contentServer.createContext("/video/kiwi-$i.html") { ex ->
                val html = """
                    <html><head><title>猕猴桃果园实拍 第${i}期</title></head>
                    <body><video controls src="https://cdn.example.org/kiwi-$i.mp4"></video></body></html>
                """.trimIndent().toByteArray(Charsets.UTF_8)
                ex.responseHeaders.add("Content-Type", "text/html; charset=utf-8")
                ex.sendResponseHeaders(200, html.size.toLong())
                ex.responseBody.use { it.write(html) }
            }
        }

        searchServer.start()
        contentServer.start()

        val blacklistStore = SiteBlacklistStore.inMemoryForTest().apply {
            addDomain("youtube.com")
            addDomain("bilibili.com")
            addDomain("facebook.com")
        }
        val explorer = OpenWebSmallSiteExplorer.forTestWaveSpecs(allowLoopbackForDebug = true) { _, _, _, wave ->
            listOf(
                OpenWebEngineSpec(
                    engineId = "local-so-w$wave",
                    kind = OpenWebEngineKind.SO_MOBILE_WEB,
                    url = "http://127.0.0.1:$searchPort/serp?wave=$wave",
                ),
            )
        }
        val controller = Mode2SiteDiscoveryController(
            blacklistStore = blacklistStore,
            crawler = BoundedSiteVideoCrawler(allowLoopbackForDebug = true),
            dispatchToMain = { it() },
            executor = Executors.newSingleThreadExecutor(),
            ownsCrawler = true,
            openWebExplorer = explorer,
            ownsOpenWebExplorer = true,
        )
        try {
            controller.setCrawlFriendLinks(false)
            controller.updatePageSize(6)
            assertTrue(controller.searchKeyword("猕猴桃", ""))
            awaitState(controller) { !it.searching && it.statusMessageKey == Mode2StatusKind.COMPLETED }

            assertTrue("Must automatically advance past Wave 0 and Wave 1 into Wave 2", queriedWaves.containsAll(listOf(0, 1, 2)))
            assertEquals("Must fill the full user-requested page of 6 videos across waves", 6, controller.state.directSiteCount)
            assertEquals(6, controller.state.pagedVisibleItems.size)
            assertTrue(controller.state.items.none { "youtube" in it.host || "bilibili" in it.host || "facebook" in it.host })
        } finally {
            controller.close()
            searchServer.stop(0)
            contentServer.stop(0)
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
