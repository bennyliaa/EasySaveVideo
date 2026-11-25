package com.easysavevideo.verification.local

import com.sun.net.httpserver.HttpServer
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Timeout
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.net.InetSocketAddress
import java.nio.charset.Charset
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class SiteFriendLinkAndCrawlerTest {
    @Test fun friendLinkExtractorParsesChineseAndEnglishSectionsWhileExcludingNoiseAndBlacklist() {
        val html = """
            <!doctype html>
            <html><body>
              <section class="friend-links">
                <h3>友情链接 / Partner Sites</h3>
                <a href="https://partner-one.example/">Partner One</a>
                <a href="https://www.partner-two.example/videos">Partner Two</a>
                <a href="https://blocked-partner.example/">Blocked Partner</a>
                <a href="https://beian.miit.gov.cn/">ICP备案</a>
                <a href="https://x.com/share?url=1">Share</a>
                <a href="https://play.google.com/store/apps/details?id=1">Google Play</a>
                <a href="https://ads.doubleclick.net/click">Ad Link</a>
                <a href="https://sponsored.example/" rel="sponsored">Sponsored</a>
                <a href="https://mainsite.example/about">Same Site</a>
              </section>
              <footer>
                <a href="https://footer-blogroll.example/">Footer Blog</a>
                <a href="https://footer-privacy.example/privacy">Privacy Policy</a>
                <a href="https://facebook.com/page">Facebook</a>
              </footer>
            </body></html>
        """.trimIndent()

        val links = SiteFriendLinkExtractor.extract(
            html = html,
            basePageUrl = "https://www.mainsite.example/",
            blockedDomains = setOf("blocked-partner.example"),
        )
        assertEquals(
            listOf("partner-one.example", "partner-two.example", "footer-blogroll.example"),
            links.map { it.host },
        )
    }

    @Test fun loopbackHttpServerCrawlsMainStaticJsPagesAndFriendLinksWithBudgetAndStreaming() {
        val serverMain = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val serverFriend = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val mainPort = serverMain.address.port
        val friendPort = serverFriend.address.port

        val gbk = Charset.forName("GBK")
        serverMain.createContext("/robots.txt") { ex ->
            ex.sendResponseHeaders(404, -1)
            ex.close()
        }
        serverMain.createContext("/") { ex ->
            val html = """
                <html><head><meta charset="utf-8"><title>Main Video Hub</title></head>
                <body>
                  <a href="/watch/static-1">Space Launch HD</a>
                  <a href="/play/js-2">Deep Ocean Documentary</a>
                  <a href="/catalog/all">All Videos List</a>
                  <div class="friendlink">
                    <h4>合作站点</h4>
                    <a href="http://127.0.0.1:$friendPort/">Friend Video Hub</a>
                  </div>
                </body></html>
            """.trimIndent().toByteArray(Charsets.UTF_8)
            ex.responseHeaders.add("Content-Type", "text/html; charset=utf-8")
            ex.sendResponseHeaders(200, html.size.toLong())
            ex.responseBody.use { it.write(html) }
        }
        serverMain.createContext("/watch/static-1") { ex ->
            val html = """
                <html><head><meta charset="GBK"><title>太空发射高清视频</title></head>
                <body><main>
                  <video controls poster="https://cdn.example.org/space.jpg" src="https://cdn.example.org/space.mp4"></video>
                </main></body></html>
            """.trimIndent().toByteArray(gbk)
            ex.responseHeaders.add("Content-Type", "text/html")
            ex.sendResponseHeaders(200, html.size.toLong())
            ex.responseBody.use { it.write(html) }
        }
        serverMain.createContext("/play/js-2") { ex ->
            val html = """
                <html><head>
                  <title>Deep Ocean Documentary</title>
                  <meta property="og:title" content="Deep Ocean Documentary">
                  <meta property="og:image" content="https://cdn.example.org/ocean.jpg">
                </head><body>
                  <div id="dplayer" class="video-player"></div>
                  <script>/* runtime player mounts here */</script>
                </body></html>
            """.trimIndent().toByteArray(Charsets.UTF_8)
            ex.responseHeaders.add("Content-Type", "text/html; charset=utf-8")
            ex.sendResponseHeaders(200, html.size.toLong())
            ex.responseBody.use { it.write(html) }
        }
        serverMain.createContext("/catalog/all") { ex ->
            val links = (1..8).joinToString("") { "<a href=\"/watch/extra-$it\">Extra $it</a>" }
            val html = "<html><head><title>Catalog</title></head><body>$links</body></html>".toByteArray()
            ex.responseHeaders.add("Content-Type", "text/html; charset=utf-8")
            ex.sendResponseHeaders(200, html.size.toLong())
            ex.responseBody.use { it.write(html) }
        }

        serverFriend.createContext("/robots.txt") { ex ->
            val rb = "User-agent: *\nAllow: /\n".toByteArray()
            ex.responseHeaders.add("Content-Type", "text/plain; charset=utf-8")
            ex.sendResponseHeaders(200, rb.size.toLong())
            ex.responseBody.use { it.write(rb) }
        }
        serverFriend.createContext("/") { ex ->
            val html = """
                <html><head><title>Friend Hub</title></head>
                <body><a href="/video/friend-99">Friend Static Clip</a></body></html>
            """.trimIndent().toByteArray()
            ex.responseHeaders.add("Content-Type", "text/html; charset=utf-8")
            ex.sendResponseHeaders(200, html.size.toLong())
            ex.responseBody.use { it.write(html) }
        }
        serverFriend.createContext("/video/friend-99") { ex ->
            val html = """
                <html><head><title>Friend Static Clip</title></head>
                <body><main><video src="https://cdn.example.org/friend.mp4"></video></main></body></html>
            """.trimIndent().toByteArray()
            ex.responseHeaders.add("Content-Type", "text/html; charset=utf-8")
            ex.sendResponseHeaders(200, html.size.toLong())
            ex.responseBody.use { it.write(html) }
        }

        serverMain.start()
        serverFriend.start()
        try {
            BoundedSiteVideoCrawler(fixtureLoopbackOnly = true).use { crawler ->
                val streamed = CopyOnWriteArrayList<CrawledSiteVideo>()
                val progressEvents = CopyOnWriteArrayList<SiteCrawlProgress>()

                val summaryWithFriends = crawler.crawlSite(
                    entryUrl = "http://127.0.0.1:$mainPort/",
                    crawlFriendLinks = true,
                    blockedDomains = { emptySet() },
                    onProgress = { progressEvents += it },
                    onItemFound = { streamed += it },
                )

                assertEquals(SiteCrawlOutcome.COMPLETED, summaryWithFriends.outcome)
                assertTrue(progressEvents.isNotEmpty())
                assertTrue(streamed.size >= 3)

                val staticMain = summaryWithFriends.items.first { it.pageUrl.endsWith("/watch/static-1") }
                assertTrue(staticMain.verified)
                assertFalse(staticMain.fromFriendLink)
                assertEquals("太空发射高清视频", staticMain.title)

                val jsMain = summaryWithFriends.items.first { it.pageUrl.endsWith("/play/js-2") }
                assertFalse(jsMain.verified)
                assertFalse(jsMain.fromFriendLink)
                assertEquals("Deep Ocean Documentary", jsMain.title)

                val friendItem = summaryWithFriends.items.first { it.pageUrl.endsWith("/video/friend-99") }
                assertTrue(friendItem.verified)
                assertTrue(friendItem.fromFriendLink)

                // Directory/listing page itself must NOT be emitted as a video item.
                assertTrue(summaryWithFriends.items.none { it.pageUrl.endsWith("/catalog/all") })

                // When crawlFriendLinks = false, friend site is never visited.
                val summaryNoFriends = crawler.crawlSite(
                    entryUrl = "http://127.0.0.1:$mainPort/",
                    crawlFriendLinks = false,
                    blockedDomains = { emptySet() },
                )
                assertTrue(summaryNoFriends.items.none { it.fromFriendLink })
                assertTrue(summaryNoFriends.items.any { it.pageUrl.endsWith("/watch/static-1") })
            }
        } finally {
            serverMain.stop(0)
            serverFriend.stop(0)
        }
    }

    @Test fun crawlerEnforcesTotalAndPerFriendCapsRobotsChallengeAnd512KiBPrefixLimit() {
        val fetchedPaths = CopyOnWriteArrayList<String>()
        val oversizedHtml = buildString {
            append("<html><head><title>Large 700KiB Video</title>")
            append("<script type=\"application/ld+json\">{\"@type\":\"VideoObject\",\"name\":\"Large Video\",\"contentUrl\":\"https://cdn.example.org/large.mp4\"}</script>")
            append("</head><body>")
            repeat(15_000) { append("<p>padding content block for size check</p>") }
            append("</body></html>")
        }
        assertTrue(oversizedHtml.toByteArray().size > 600_000)

        val crawler = BoundedSiteVideoCrawler.withScriptedCalls(newCall = { req ->
            val host = req.url.host
            val path = req.url.encodedPath
            fetchedPaths += "$host$path"
            scriptedCall(req) {
                when {
                    host == "robots-deny.example" && path == "/robots.txt" -> textResponse(req, 200, "text/plain", "User-agent: *\nDisallow: /\n")
                    host == "challenge.example" && path == "/robots.txt" -> textResponse(req, 404, "text/plain", "")
                    host == "challenge.example" -> textResponse(req, 200, "text/html", "<html><head><title>Just a moment...</title></head><body><form id='challenge-form'>Verify you are human</form></body></html>")
                    path == "/robots.txt" -> textResponse(req, 404, "text/plain", "")
                    host == "huge.example" && path == "/" -> {
                        val sameLinks = (1..25).joinToString("") { "<a href=\"/watch/$it\">V$it</a>" }
                        val friendLinks = (1..6).joinToString("") { "<a href=\"https://f$it.example/\">F$it</a>" }
                        textResponse(
                            req,
                            200,
                            "text/html",
                            "<html><body>$sameLinks<div class='friendlink'>$friendLinks</div></body></html>",
                        )
                    }
                    host == "huge.example" && path == "/watch/1" -> textResponse(req, 200, "text/html", oversizedHtml)
                    host == "huge.example" && path.startsWith("/watch/") -> {
                        val id = path.removePrefix("/watch/")
                        textResponse(req, 200, "text/html", "<html><head><title>V$id</title></head><body><video src='https://cdn.example.org/$id.mp4'></video></body></html>")
                    }
                    host.startsWith("f") && path == "/" -> {
                        val links = (1..5).joinToString("") { "<a href=\"/watch/fp$it\">FP$it</a>" }
                        textResponse(req, 200, "text/html", "<html><body>$links</body></html>")
                    }
                    host.startsWith("f") && path.startsWith("/watch/") -> {
                        textResponse(req, 200, "text/html", "<html><head><title>$host Clip</title></head><body><video src='https://cdn.example.org/f.mp4'></video></body></html>")
                    }
                    else -> textResponse(req, 404, "text/html", "")
                }
            }
        })

        try {
            // 1. Robots deny stops immediately without touching /
            val robotsSummary = crawler.crawlSite("https://robots-deny.example/", true, { emptySet() })
            assertEquals(SiteCrawlOutcome.ROBOTS_DENIED, robotsSummary.outcome)
            assertFalse(fetchedPaths.contains("robots-deny.example/"))

            // 2. Standalone Cloudflare challenge stops immediately without bypass
            val challengeSummary = crawler.crawlSite("https://challenge.example/", true, { emptySet() })
            assertEquals(SiteCrawlOutcome.CHALLENGE_BLOCKED, challengeSummary.outcome)
            assertEquals("challenge.example", challengeSummary.challengeBlockedHost)

            // 3. Budget caps: maxPages <= 24, main <= 16, friend sites <= 4, per friend <= 3, >512KiB still parses head JSON-LD
            fetchedPaths.clear()
            val hugeSummary = crawler.crawlSite("https://huge.example/", true, { emptySet() })
            assertEquals(SiteCrawlOutcome.COMPLETED, hugeSummary.outcome)
            assertTrue("Expected <= 24 pages, got ${hugeSummary.pagesScanned}", hugeSummary.pagesScanned <= 24)
            val pageCalls = fetchedPaths.filterNot { it.endsWith("/robots.txt") }
            val mainPageCalls = pageCalls.count { it.startsWith("huge.example/") }
            val friendHostsUsed = pageCalls.map { it.substringBefore('/') }.filter { it != "huge.example" }.toSet()
            assertTrue("Main pages $mainPageCalls should be <= 16", mainPageCalls <= 16)
            assertTrue("Friend hosts ${friendHostsUsed.size} should be <= 4", friendHostsUsed.size <= 4)
            friendHostsUsed.forEach { fh ->
                val count = pageCalls.count { it.startsWith("$fh/") }
                assertTrue("Friend $fh pages $count should be <= 3", count <= 3)
            }
            assertTrue(hugeSummary.items.any { it.pageUrl == "https://huge.example/watch/1" && it.verified && it.title == "Large Video" })
        } finally {
            crawler.close()
        }
    }

    @Test fun keywordSearchSupportsHtmlFormAndNoFormLinkDiscoveryWhileFilteringZeroHits() {
        val requests = CopyOnWriteArrayList<String>()
        val crawler = BoundedSiteVideoCrawler.withScriptedCalls(newCall = { req ->
            requests += req.url.toString()
            val host = req.url.host
            val path = req.url.encodedPath
            val wd = req.url.queryParameter("wd")
            scriptedCall(req) {
                when {
                    path == "/robots.txt" -> textResponse(req, 404, "text/plain", "")
                    host == "withform.example" && path == "/" -> textResponse(
                        req,
                        200,
                        "text/html",
                        """
                        <html><body>
                          <form action="/search" method="get">
                            <input type="hidden" name="m" value="vod">
                            <input type="search" name="wd" placeholder="Search videos">
                          </form>
                          <form action="/login" method="post"><input type="password" name="pw"></form>
                          <a href="/watch/unrelated">Cooking Recipe</a>
                        </body></html>
                        """.trimIndent(),
                    )
                    host == "withform.example" && path == "/search" -> {
                        assertEquals("aurora", wd)
                        assertEquals("vod", req.url.queryParameter("m"))
                        textResponse(
                            req,
                            200,
                            "text/html",
                            """
                            <html><body>
                              <a href="/watch/aurora-hd">Northern Lights Aurora</a>
                              <a href="/watch/sidebar-ad">Unrelated Comedy Clip</a>
                            </body></html>
                            """.trimIndent(),
                        )
                    }
                    host == "withform.example" && path == "/watch/aurora-hd" -> textResponse(
                        req,
                        200,
                        "text/html",
                        "<html><head><title>Aurora Borealis 4K</title></head><body><video src='https://cdn.example.org/aurora.mp4'></video></body></html>",
                    )
                    host == "withform.example" && path == "/watch/sidebar-ad" -> textResponse(
                        req,
                        200,
                        "text/html",
                        "<html><head><title>Funny Cat Pranks</title></head><body><video src='https://cdn.example.org/cats.mp4'></video></body></html>",
                    )
                    host == "noform.example" && path == "/" -> textResponse(
                        req,
                        200,
                        "text/html",
                        """
                        <html><body>
                          <a href="/play/aurora-timelapse">Aurora Timelapse</a>
                          <a href="/watch/football">Football Highlights</a>
                        </body></html>
                        """.trimIndent(),
                    )
                    host == "noform.example" && path == "/play/aurora-timelapse" -> textResponse(
                        req,
                        200,
                        "text/html",
                        """
                        <html><head><title>Aurora Timelapse</title><meta property="og:image" content="https://cdn.example.org/a.jpg"></head>
                        <body><div id="player" class="video-player"></div></body></html>
                        """.trimIndent(),
                    )
                    else -> textResponse(req, 404, "text/html", "")
                }
            }
        })

        try {
            val summary = crawler.searchSitesWithKeyword(
                siteRootUrls = listOf(
                    "https://withform.example/",
                    "https://noform.example/",
                    "https://blacklisted.example/",
                ),
                keyword = "aurora",
                crawlFriendLinks = false,
                blockedDomains = { setOf("blacklisted.example") },
            )
            assertEquals(SiteCrawlOutcome.COMPLETED, summary.outcome)
            assertTrue(requests.any { it.contains("https://withform.example/search?") && it.contains("wd=aurora") })
            assertTrue(requests.none { "blacklisted.example" in it })
            assertEquals(
                setOf("https://withform.example/watch/aurora-hd", "https://noform.example/play/aurora-timelapse"),
                summary.items.map { it.pageUrl }.toSet(),
            )
            assertTrue(summary.items.all { it.keywordMatched && it.relevanceScore > 0 })
            assertTrue(summary.items.none { "sidebar-ad" in it.pageUrl || "unrelated" in it.pageUrl || "football" in it.pageUrl })
        } finally {
            crawler.close()
        }
    }

    @Test fun enhancedKeywordMatchingCoversSearchActionPostFallbackTagsImgAltAndEmbeddedTitles() {
        val requests = CopyOnWriteArrayList<String>()
        val crawler = BoundedSiteVideoCrawler.withScriptedCalls(newCall = { req ->
            requests += req.url.toString()
            val host = req.url.host
            val path = req.url.encodedPath
            scriptedCall(req) {
                when {
                    path == "/robots.txt" -> textResponse(req, 404, "text/plain", "")
                    host == "schema-hub.example" && path == "/" -> textResponse(
                        req,
                        200,
                        "text/html",
                        """
                        <html><head>
                          <script type="application/ld+json">
                            {"@context":"https://schema.org","potentialAction":{"@type":"SearchAction","target":"https://schema-hub.example/find?q={search_term_string}"}}
                          </script>
                          <script id="__NEXT_DATA__" type="application/json">
                            {"items":[{"url":"/videos/id-777","title":"Spider-Man Documentary HD"}]}
                          </script>
                        </head><body>
                          <a href="/videos/v100"><img src="/img/poster.jpg" alt="Spider-Man Making Of"></a>
                        </body></html>
                        """.trimIndent(),
                    )
                    host == "schema-hub.example" && path == "/find" -> textResponse(
                        req,
                        200,
                        "text/html",
                        """
                        <html><body>
                          <a href="/videos/ep-01">第01集</a>
                        </body></html>
                        """.trimIndent(),
                    )
                    host == "schema-hub.example" && path == "/videos/v100" -> textResponse(
                        req,
                        200,
                        "text/html",
                        "<html><head><title>Episode Stream</title></head><body><video src='https://cdn.example.org/v100.mp4'></video></body></html>",
                    )
                    host == "schema-hub.example" && path == "/videos/ep-01" -> textResponse(
                        req,
                        200,
                        "text/html",
                        """
                        <html><head>
                          <title>第01集 - 高清线路</title>
                          <meta name="keywords" content="Spider-Man, Behind The Scenes">
                        </head><body><script>var player_aaaa = {"url":"https://cdn.example.org/ep01.m3u8"};</script></body></html>
                        """.trimIndent(),
                    )
                    host == "schema-hub.example" && path == "/videos/id-777" -> textResponse(
                        req,
                        200,
                        "text/html",
                        "<html><head><title>Opaque Video</title></head><body><video src='https://cdn.example.org/777.mp4'></video></body></html>",
                    )
                    host == "post-vod.example" && path == "/" -> textResponse(
                        req,
                        200,
                        "text/html",
                        """
                        <html><body>
                          <form action="/vodsearch.html" method="post">
                            <input type="text" name="wd" placeholder="输入片名">
                          </form>
                        </body></html>
                        """.trimIndent(),
                    )
                    host == "post-vod.example" && path == "/vodsearch.html" && req.url.queryParameter("wd") == "spiderman" -> textResponse(
                        req,
                        200,
                        "text/html",
                        "<html><body><a href='/vodplay/555-1-1.html'>蜘蛛侠 / Spider-Man</a></body></html>",
                    )
                    host == "post-vod.example" && path == "/vodplay/555-1-1.html" -> textResponse(
                        req,
                        200,
                        "text/html",
                        """
                        <html><head><title>高清播放器</title><meta name="keywords" content="Spider-Man"></head>
                        <body><video src='https://cdn.example.org/555.mp4'></video></body></html>
                        """.trimIndent(),
                    )
                    else -> textResponse(req, 404, "text/html", "")
                }
            }
        })

        try {
            val summary = crawler.searchSitesWithKeyword(
                siteRootUrls = listOf("https://schema-hub.example/", "https://post-vod.example/"),
                keyword = "spiderman",
                crawlFriendLinks = false,
                blockedDomains = { emptySet() },
            )
            assertEquals(SiteCrawlOutcome.COMPLETED, summary.outcome)
            assertTrue(requests.any { "https://schema-hub.example/find?q=spiderman" in it })
            assertTrue(requests.any { "https://post-vod.example/vodsearch.html?wd=spiderman" in it })
            val urls = summary.items.map { it.pageUrl }.toSet()
            assertTrue("Expected /videos/v100 matched via img alt & compact spiderman", "https://schema-hub.example/videos/v100" in urls)
            assertTrue("Expected /videos/ep-01 matched via meta keywords & inline m3u8 player", "https://schema-hub.example/videos/ep-01" in urls)
            assertTrue("Expected /videos/id-777 matched via embedded script JSON title", "https://schema-hub.example/videos/id-777" in urls)
            assertTrue("Expected /vodplay/555-1-1.html matched via POST->GET fallback", "https://post-vod.example/vodplay/555-1-1.html" in urls)
        } finally {
            crawler.close()
        }
    }

    @Test fun crawlerExtractsFallbackThumbnailsFromAnchorJsonLdAndContentImagesWhileSkippingLogosAndSvg() {
        val crawler = BoundedSiteVideoCrawler.withScriptedCalls(newCall = { req ->
            val path = req.url.encodedPath
            scriptedCall(req) {
                when (path) {
                    "/robots.txt" -> textResponse(req, 404, "text/plain", "")
                    "/" -> textResponse(
                        req,
                        200,
                        "text/html",
                        """
                        <html><body>
                          <header><img src="/assets/logo.png"></header>
                          <a href="/play/card-thumb"><img data-src="https://cdn.example.org/thumbs/card.jpg">Card Thumb Clip</a>
                          <a href="/play/jsonld-thumb">JSONLD Clip</a>
                          <a href="/watch/body-img-thumb">Body Img Clip</a>
                        </body></html>
                        """.trimIndent(),
                    )
                    "/play/card-thumb" -> textResponse(
                        req,
                        200,
                        "text/html",
                        """
                        <html><head><title>Card Thumb Clip</title></head>
                        <body>
                          <header><img src="/img/site-logo.png"></header>
                          <div id="player" class="video-player"></div>
                        </body></html>
                        """.trimIndent(),
                    )
                    "/play/jsonld-thumb" -> textResponse(
                        req,
                        200,
                        "text/html",
                        """
                        <html><head>
                          <title>JSONLD Clip</title>
                          <script type="application/ld+json">{"@type":"VideoObject","name":"JSONLD Clip","thumbnailUrl":"https://cdn.example.org/thumbs/ld.webp"}</script>
                        </head><body><div class="dplayer"></div></body></html>
                        """.trimIndent(),
                    )
                    "/watch/body-img-thumb" -> textResponse(
                        req,
                        200,
                        "text/html",
                        """
                        <html><head><title>Body Img Clip</title></head>
                        <body>
                          <nav><img src="/img/nav-icon.png"></nav>
                          <main>
                            <img src="/assets/badge.svg">
                            <img width="16" height="16" src="/assets/tiny.png">
                            <img class="preview-poster" data-original="https://cdn.example.org/thumbs/poster.jpg">
                            <video src="https://cdn.example.org/video.mp4"></video>
                          </main>
                        </body></html>
                        """.trimIndent(),
                    )
                    else -> textResponse(req, 404, "text/html", "")
                }
            }
        })

        try {
            val summary = crawler.crawlSite("https://thumb-fallback.example/", crawlFriendLinks = false, blockedDomains = { emptySet() })
            assertEquals(SiteCrawlOutcome.COMPLETED, summary.outcome)
            val byPath = summary.items.associateBy { java.net.URI(it.pageUrl).path }
            assertEquals("https://cdn.example.org/thumbs/card.jpg", byPath["/play/card-thumb"]?.thumbnailUrl)
            assertEquals("https://cdn.example.org/thumbs/ld.webp", byPath["/play/jsonld-thumb"]?.thumbnailUrl)
            assertEquals("https://cdn.example.org/thumbs/poster.jpg", byPath["/watch/body-img-thumb"]?.thumbnailUrl)
        } finally {
            crawler.close()
        }
    }

    private fun textResponse(request: Request, code: Int, contentType: String, body: String): Response =
        Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message("OK")
            .header("Content-Type", contentType)
            .body(body.toResponseBody(contentType.toMediaType()))
            .build()

    private fun scriptedCall(request: Request, respond: () -> Response): Call = object : Call {
        private val cancelled = AtomicBoolean(false)
        private val executed = AtomicBoolean(false)
        override fun request(): Request = request
        override fun execute(): Response {
            if (cancelled.get()) throw IOException("CANCELLED")
            executed.set(true)
            return respond()
        }
        override fun enqueue(responseCallback: Callback) = error("unused")
        override fun cancel() { cancelled.set(true) }
        override fun isExecuted(): Boolean = executed.get()
        override fun isCanceled(): Boolean = cancelled.get()
        override fun timeout(): Timeout = Timeout.NONE
        override fun clone(): Call = scriptedCall(request, respond)
    }
}
