package com.easysavevideo.verification.local

import com.easysavevideo.core.model.EpochClock
import com.easysavevideo.core.model.OperationContext
import com.easysavevideo.discovery.*
import com.sun.net.httpserver.HttpServer
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Timeout
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.nio.charset.Charset
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.GZIPOutputStream

/**
 * Phase 2 Module 2 offline reproducible verification sample matrix (S05..S11, S16).
 */
class Phase2LocalVerificationSamplesTest {
    private val parser = LocalHtmlEvidenceParser()

    private fun operation(): DiscoveryOperation {
        val c = DiscoveryCancellation()
        return DiscoveryOperation(OperationContext("p2-samples", System.currentTimeMillis() + 10_000, c), c)
    }

    private fun loopbackRequest(
        url: String,
        cap: Long = 524_288L,
        dynamic: Boolean = false,
    ): EngineRequest = EngineRequest(
        requestId = "0123456789abcdef0123456789abcdef",
        generation = "p2-samples",
        candidate = CandidateUrl(url),
        deadlineMonotonicMillis = System.nanoTime() / 1_000_000 + 5_000,
        maxRequests = 2,
        maxBytes = cap,
        dynamicAllowed = dynamic,
        remoteConsent = false,
        network = EngineNetworkConstraints(
            allowedOrigins = setOf(url.substringBeforeLast('/')),
            requireTls = false,
            maxRedirects = 0,
        ),
    )

    private fun gzip(bytes: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        GZIPOutputStream(out).use { it.write(bytes) }
        return out.toByteArray()
    }

    private fun buildLargeSsrHtmlWithHeadJsonLd(targetBytes: Int): ByteArray {
        val head = """
            <!doctype html><html><head>
              <meta charset="utf-8">
              <title>SSR 1.2MiB Page</title>
              <script type="application/ld+json">
              {
                "@context": "https://schema.org",
                "@type": "VideoObject",
                "name": "SSR Head Video",
                "description": "Large SSR page video",
                "thumbnailUrl": "https://cdn.example.org/ssr/thumb.jpg",
                "duration": "PT2M15S",
                "contentUrl": "https://cdn.example.org/ssr/video.mp4"
              }
              </script>
            </head><body><main>
        """.trimIndent()
        val tail = "</main></body></html>"
        val block = "<div class=\"ssr-item\">hydration payload text block for ssr benchmark</div>\n"
        val sb = StringBuilder(targetBytes + 256)
        sb.append(head)
        while (sb.length + tail.length < targetBytes) {
            sb.append(block)
        }
        sb.append(tail)
        return sb.toString().toByteArray(Charsets.UTF_8)
    }

    private fun buildLargeSsrHtmlWithoutVideo(targetBytes: Int): ByteArray {
        val head = """
            <!doctype html><html><head><meta charset="utf-8"><title>Large No-Video SSR</title></head>
            <body><main><script>window.__APP_STATE__={"items":[]};</script>
        """.trimIndent()
        val tail = "</main></body></html>"
        val block = "<p>plain prose paragraph without any media object</p>\n"
        val sb = StringBuilder(targetBytes + 256)
        sb.append(head)
        while (sb.length + tail.length < targetBytes) {
            sb.append(block)
        }
        sb.append(tail)
        return sb.toString().toByteArray(Charsets.UTF_8)
    }

    private fun servePage(
        contentType: String,
        body: ByteArray,
        encoding: String? = null,
        extraHeaders: Map<String, String> = emptyMap(),
        renderer: LocalDynamicRenderer? = null,
        cap: Long = 524_288L,
        dynamic: Boolean = false,
    ): EngineResult {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/page") { ex ->
            ex.responseHeaders.add("Content-Type", contentType)
            if (encoding != null) ex.responseHeaders.add("Content-Encoding", encoding)
            extraHeaders.forEach { (k, v) -> ex.responseHeaders.add(k, v) }
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        server.start()
        try {
            val url = "http://127.0.0.1:${server.address.port}/page"
            LocalVerificationEngine(renderer = renderer, fixtureLoopbackOnly = true).use { engine ->
                return engine.verify(loopbackRequest(url, cap = cap, dynamic = dynamic), operation())
            }
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun s05LargeSsr1200KiBIdentityConfirmsWithoutDynamicRender() {
        val largeHtml = buildLargeSsrHtmlWithHeadJsonLd(1_258_291)
        assertTrue(largeHtml.size >= 1_200_000)
        val renderCalls = AtomicInteger()
        val spyRenderer = object : LocalDynamicRenderer {
            override fun isPhysicallyIdle() = true
            override fun render(html: ByteArray, request: EngineRequest, operation: DiscoveryOperation): ByteArray? {
                renderCalls.incrementAndGet()
                return "<main><video src='/dyn.mp4'></video></main>".toByteArray()
            }
        }
        val res = servePage("text/html; charset=utf-8", largeHtml, renderer = spyRenderer, dynamic = true)
        println("P2_SAMPLE id=S05_identity outcome=${res.outcome} evidence=${res.evidence} bytes=${res.bytesConsumed} renderCalls=${renderCalls.get()}")
        assertEquals(EngineOutcome.PAGE_EVIDENCE, res.outcome)
        assertEquals(EngineEvidence.HTML_VIDEO, res.evidence)
        assertEquals("SSR Head Video", res.raw?.title)
        assertEquals(135_000L, res.raw?.durationMs)
        assertEquals("https://cdn.example.org/ssr/thumb.jpg", res.raw?.thumbnailUrl)
        assertEquals(ValidationLevel.STATIC_METADATA, res.raw?.validationLevel)
        assertEquals(90, res.raw?.validationConfidence)
        assertEquals(524_288L, res.bytesConsumed)
        assertEquals(0, renderCalls.get())
    }

    @Test
    fun s05LargeSsr1200KiBGzipConfirmsWithoutDynamicRender() {
        val largeHtml = buildLargeSsrHtmlWithHeadJsonLd(1_258_291)
        val gzBytes = gzip(largeHtml)
        val renderCalls = AtomicInteger()
        val spyRenderer = object : LocalDynamicRenderer {
            override fun isPhysicallyIdle() = true
            override fun render(html: ByteArray, request: EngineRequest, operation: DiscoveryOperation): ByteArray? {
                renderCalls.incrementAndGet()
                return "<main><video src='/dyn.mp4'></video></main>".toByteArray()
            }
        }
        val res = servePage("text/html; charset=utf-8", gzBytes, encoding = "gzip", renderer = spyRenderer, dynamic = true)
        println("P2_SAMPLE id=S05_gzip outcome=${res.outcome} evidence=${res.evidence} gzWire=${gzBytes.size} bytes=${res.bytesConsumed} renderCalls=${renderCalls.get()}")
        assertEquals(EngineOutcome.PAGE_EVIDENCE, res.outcome)
        assertEquals(EngineEvidence.HTML_VIDEO, res.evidence)
        assertEquals("SSR Head Video", res.raw?.title)
        assertEquals(524_288L, res.bytesConsumed)
        assertEquals(0, renderCalls.get())
    }

    @Test
    fun s05TruncatedMissNeverInvokesDynamicRenderer() {
        val missHtml = buildLargeSsrHtmlWithoutVideo(1_258_291)
        val renderCalls = AtomicInteger()
        val spyRenderer = object : LocalDynamicRenderer {
            override fun isPhysicallyIdle() = true
            override fun render(html: ByteArray, request: EngineRequest, operation: DiscoveryOperation): ByteArray? {
                renderCalls.incrementAndGet()
                return "<main><video src='/dyn.mp4'></video></main>".toByteArray()
            }
        }
        val res = servePage("text/html; charset=utf-8", missHtml, renderer = spyRenderer, dynamic = true)
        println("P2_SAMPLE id=S05_truncated_miss outcome=${res.outcome} bytes=${res.bytesConsumed} renderCalls=${renderCalls.get()}")
        assertEquals(EngineOutcome.UNKNOWN, res.outcome)
        assertEquals(524_288L, res.bytesConsumed)
        assertEquals(0, renderCalls.get())
    }

    @Test
    fun s06Gb18030MetaChinesePageDecodes() {
        val gb18030Html = """
            <html><head><meta charset="gb18030"><title>中文高清视频演示</title></head>
            <body><main><video controls src="https://cdn.example.org/cn-18030.mp4"></video></main></body></html>
        """.trimIndent().toByteArray(Charset.forName("GB18030"))
        val res = servePage("text/html", gb18030Html)
        println("P2_SAMPLE id=S06_gb18030_meta outcome=${res.outcome} title=${res.raw?.title}")
        assertEquals(EngineOutcome.PAGE_EVIDENCE, res.outcome)
        assertEquals("中文高清视频演示", res.raw?.title)
    }

    @Test
    fun s06GbkHeaderChinesePageDecodes() {
        val gbkHtml = """
            <html><head><meta http-equiv="Content-Type" content="text/html; charset=gbk"><title>GBK教学录像</title></head>
            <body><main><video controls src="https://cdn.example.org/cn-gbk.mp4"></video></main></body></html>
        """.trimIndent().toByteArray(Charset.forName("GBK"))
        val res = servePage("text/html; charset=gbk", gbkHtml)
        println("P2_SAMPLE id=S06_gbk_header outcome=${res.outcome} title=${res.raw?.title}")
        assertEquals(EngineOutcome.PAGE_EVIDENCE, res.outcome)
        assertEquals("GBK教学录像", res.raw?.title)
    }

    @Test
    fun s06ApplicationXhtmlXmlSupported() {
        val xhtmlBytes = """
            <?xml version="1.0" encoding="UTF-8"?>
            <html xmlns="http://www.w3.org/1999/xhtml"><head><title>XHTML Video</title></head>
            <body><main><video controls="controls" src="https://cdn.example.org/xhtml.mp4"/></main></body></html>
        """.trimIndent().toByteArray(Charsets.UTF_8)
        val res = servePage("application/xhtml+xml; charset=utf-8", xhtmlBytes)
        println("P2_SAMPLE id=S06_xhtml outcome=${res.outcome} title=${res.raw?.title}")
        assertEquals(EngineOutcome.PAGE_EVIDENCE, res.outcome)
        assertEquals("XHTML Video", res.raw?.title)
    }

    @Test
    fun s06MalformedUtf8BytesToleratedWithReplace() {
        val prefix = "<html><head><title>容错编码页面</title></head><body><main><video controls src=\"https://cdn.example.org/tolerant.mp4\"></video></main><!-- ".toByteArray(Charsets.UTF_8)
        val badBytes = byteArrayOf(0xC3.toByte(), 0x28, 0xFF.toByte())
        val suffix = " --></body></html>".toByteArray(Charsets.UTF_8)
        val malformedHtml = prefix + badBytes + suffix
        val badRes = servePage("text/html; charset=utf-8", malformedHtml)
        val badParsed = parser.parse(malformedHtml, "https://fixture.example.org/malformed")
        println("P2_SAMPLE id=S06_malformed_utf8 engine=${badRes.outcome} parser=${badParsed != null}")
        assertEquals(EngineOutcome.PAGE_EVIDENCE, badRes.outcome)
        assertEquals("容错编码页面", badRes.raw?.title)
        assertNotNull(badParsed)
    }

    @Test
    fun s07ArticleEmbeddedVideoConfirmsWhileExclusionsRemainNull() {
        val articleHtml = """
            <html><head><title>Article Video</title></head>
            <body><article><h1>Tutorial</h1><p>Explanation</p><video src="https://cdn.example.org/article.mp4"></video></article></body></html>
        """.trimIndent()
        val parsed = parser.parse(articleHtml.toByteArray(), "https://fixture.example.org/article")
        println("P2_SAMPLE id=S07_article parsed=${parsed != null} level=${parsed?.raw?.validationLevel} conf=${parsed?.raw?.validationConfidence}")
        assertNotNull(parsed)
        assertEquals("https://cdn.example.org/article.mp4", parsed!!.sourceCandidate)
        assertEquals(ValidationLevel.STATIC_DOM, parsed.raw.validationLevel)
        assertEquals(80, parsed.raw.validationConfidence)

        assertNull(parser.parse("<footer><video controls src='https://cdn.example.org/f.mp4'></video></footer>".toByteArray(), "https://fixture.example.org/p"))
        assertNull(parser.parse("<nav><video controls src='https://cdn.example.org/n.mp4'></video></nav>".toByteArray(), "https://fixture.example.org/p"))
        assertNull(parser.parse("<article><video width='1' height='1' src='https://cdn.example.org/px.mp4'></video></article>".toByteArray(), "https://fixture.example.org/p"))
        assertNull(parser.parse("<article class='sponsored'><video controls src='https://cdn.example.org/ad.mp4'></video></article>".toByteArray(), "https://fixture.example.org/p"))
    }

    @Test
    fun s08SchemaOrgMicrodataVideoObject() {
        val microdataHtml = """
            <html><head><title>Microdata Page</title></head><body>
              <div itemscope itemtype="https://schema.org/VideoObject">
                <h2 itemprop="name">Microdata Documentary</h2>
                <meta itemprop="duration" content="PT5M10S" />
                <link itemprop="thumbnailUrl" href="https://cdn.example.org/micro-thumb.jpg" />
                <link itemprop="contentUrl" href="https://cdn.example.org/microdata.mp4" />
                <span itemprop="description">Microdata video description</span>
                <meta itemprop="uploadDate" content="2025-02-01T08:00:00Z" />
              </div>
            </body></html>
        """.trimIndent()
        val parsed = parser.parse(microdataHtml.toByteArray(), "https://fixture.example.org/micro")
        println("P2_SAMPLE id=S08_microdata parsed=${parsed != null} level=${parsed?.raw?.validationLevel} conf=${parsed?.raw?.validationConfidence}")
        assertNotNull(parsed)
        assertEquals("https://cdn.example.org/microdata.mp4", parsed!!.sourceCandidate)
        assertEquals("Microdata Documentary", parsed.raw.title)
        assertEquals(310_000L, parsed.raw.durationMs)
        assertEquals("https://cdn.example.org/micro-thumb.jpg", parsed.raw.thumbnailUrl)
        assertEquals("Microdata video description", parsed.raw.description)
        assertEquals(ValidationLevel.STATIC_METADATA, parsed.raw.validationLevel)
        assertEquals(82, parsed.raw.validationConfidence)
    }

    @Test
    fun s09NextDataInlineJsonExtractsStream() {
        val nextHtml = """
            <html><head><title>Next Video</title></head><body>
              <script id="__NEXT_DATA__" type="application/json">
                {"props":{"pageProps":{"video":{"title":"Next Clip","hlsUrl":"https://cdn.example.org/next/master.m3u8"}}}}
              </script>
            </body></html>
        """.trimIndent()
        val parsed = parser.parse(nextHtml.toByteArray(), "https://fixture.example.org/next")
        println("P2_SAMPLE id=S09_next_data parsed=${parsed != null} conf=${parsed?.raw?.validationConfidence}")
        assertNotNull(parsed)
        assertEquals("https://cdn.example.org/next/master.m3u8", parsed!!.sourceCandidate)
        assertEquals(ValidationLevel.STATIC_METADATA, parsed.raw.validationLevel)
        assertEquals(72, parsed.raw.validationConfidence)
    }

    @Test
    fun s09JwPlayerVideoJsAndDPlayerInlineConfigs() {
        val jwHtml = """<html><body><script>jwplayer("p").setup({sources:[{file:"https://cdn.example.org/jw/stream.m3u8",type:"application/x-mpegURL"}]});</script></body></html>"""
        val vjsHtml = """<html><body><script>videojs("v",{sources:[{src:"https://cdn.example.org/vjs/clip.mp4",type:"video/mp4"}]});</script></body></html>"""
        val dpHtml = """<html><body><script>new DPlayer({container:document.getElementById("dp"),video:{url:"https://cdn.example.org/dp/index.m3u8",type:"hls"}});</script></body></html>"""
        val jwParsed = parser.parse(jwHtml.toByteArray(), "https://fixture.example.org/jw")
        val vjsParsed = parser.parse(vjsHtml.toByteArray(), "https://fixture.example.org/vjs")
        val dpParsed = parser.parse(dpHtml.toByteArray(), "https://fixture.example.org/dp")
        println("P2_SAMPLE id=S09_players jw=${jwParsed != null} vjs=${vjsParsed != null} dp=${dpParsed != null}")
        assertEquals("https://cdn.example.org/jw/stream.m3u8", jwParsed?.sourceCandidate)
        assertEquals("https://cdn.example.org/vjs/clip.mp4", vjsParsed?.sourceCandidate)
        assertEquals("https://cdn.example.org/dp/index.m3u8", dpParsed?.sourceCandidate)
        assertEquals(72, jwParsed?.raw?.validationConfidence)
        assertEquals(72, vjsParsed?.raw?.validationConfidence)
        assertEquals(72, dpParsed?.raw?.validationConfidence)
    }

    @Test
    fun s10LazyDataAttributesConfirm() {
        val dataHlsHtml = """<html><body><main><video controls data-hls="https://cdn.example.org/lazy/playlist.m3u8"></video></main></body></html>"""
        val dataVideoUrlHtml = """<html><body><main><div class="player-box" data-video-url="https://cdn.example.org/lazy/clip.mp4"></div></main></body></html>"""
        val dataSrcHtml = """<html><body><main><video data-src="https://cdn.example.org/lazy/direct.mp4"></video></main></body></html>"""
        val p1 = parser.parse(dataHlsHtml.toByteArray(), "https://fixture.example.org/l1")
        val p2 = parser.parse(dataVideoUrlHtml.toByteArray(), "https://fixture.example.org/l2")
        val p3 = parser.parse(dataSrcHtml.toByteArray(), "https://fixture.example.org/l3")
        println("P2_SAMPLE id=S10_lazy dataHls=${p1 != null} dataVideoUrl=${p2 != null} dataSrc=${p3 != null}")
        assertEquals("https://cdn.example.org/lazy/playlist.m3u8", p1?.sourceCandidate)
        assertEquals("https://cdn.example.org/lazy/clip.mp4", p2?.sourceCandidate)
        assertEquals("https://cdn.example.org/lazy/direct.mp4", p3?.sourceCandidate)
        assertEquals(80, p1?.raw?.validationConfidence)
    }

    @Test
    fun s10OembedLinkAndVideoIframeConfirmWithConfidence75() {
        val oembedHtml = """
            <html><head><title>oEmbed Clip</title>
              <link rel="alternate" type="application/json+oembed" href="https://embed.example.org/oembed?url=https%3A%2F%2Ffixture.example.org%2Fv1">
            </head><body></body></html>
        """.trimIndent()
        val iframeHtml = """
            <html><head><title>Iframe Clip</title></head><body><main>
              <iframe src="https://player.example.org/embed/99" width="640" height="360" allowfullscreen></iframe>
            </main></body></html>
        """.trimIndent()
        val pOembed = parser.parse(oembedHtml.toByteArray(), "https://fixture.example.org/oembed")
        val pIframe = parser.parse(iframeHtml.toByteArray(), "https://fixture.example.org/iframe")
        println("P2_SAMPLE id=S10_embed oembed=${pOembed != null} iframe=${pIframe != null} conf=${pOembed?.raw?.validationConfidence}/${pIframe?.raw?.validationConfidence}")
        assertNotNull(pOembed)
        assertNotNull(pIframe)
        assertEquals("https://embed.example.org/oembed?url=https%3A%2F%2Ffixture.example.org%2Fv1", pOembed!!.sourceCandidate)
        assertEquals("https://player.example.org/embed/99", pIframe!!.sourceCandidate)
        assertEquals(ValidationLevel.STATIC_METADATA, pOembed.raw.validationLevel)
        assertEquals(ValidationLevel.STATIC_METADATA, pIframe.raw.validationLevel)
        assertEquals(75, pOembed.raw.validationConfidence)
        assertEquals(75, pIframe.raw.validationConfidence)
    }

    @Test
    fun s11DynamicRendererReceives120KiBSpaHtmlWhenNotTruncated() {
        val size120KiB = 122_880
        val head = "<html><head><title>SPA 120KiB</title></head><body><main><div id='app'></div><script>"
        val tail = "</script></main></body></html>"
        val filler = "var pad='0123456789abcdef';\n"
        val sb = StringBuilder(size120KiB + 64)
        sb.append(head)
        while (sb.length + tail.length < size120KiB) sb.append(filler)
        sb.append(tail)
        val spaBytes = sb.toString().toByteArray(Charsets.UTF_8)
        assertTrue(spaBytes.size in 120_000..130_000)

        var seenInputSize = -1
        val renderer = object : LocalDynamicRenderer {
            override fun isPhysicallyIdle() = true
            override fun render(html: ByteArray, request: EngineRequest, operation: DiscoveryOperation): ByteArray? {
                seenInputSize = html.size
                return "<main><video controls src='https://cdn.example.org/spa-120k.mp4'></video></main>".toByteArray()
            }
        }
        val res = servePage("text/html; charset=utf-8", spaBytes, renderer = renderer, dynamic = true)
        println("P2_SAMPLE id=S11_120kib_engine outcome=${res.outcome} seenInputSize=$seenInputSize")
        assertEquals(EngineOutcome.PAGE_EVIDENCE, res.outcome)
        assertEquals(EngineEvidence.DYNAMIC_VIDEO, res.evidence)
        assertEquals(spaBytes.size, seenInputSize)
    }

    @Test
    fun s16CloudflareChallengeDenied() {
        val cfHtml = "<html><head><title>Just a moment...</title></head><body><form id='challenge-form'><div class='cf-turnstile'></div><p>Verify you are human</p></form></body></html>".toByteArray()
        val cfRes = servePage("text/html; charset=utf-8", cfHtml, extraHeaders = mapOf("cf-mitigated" to "challenge"))
        println("P2_SAMPLE id=S16_cloudflare outcome=${cfRes.outcome}")
        assertEquals(EngineOutcome.DENIED, cfRes.outcome)
    }

    @Test
    fun s16RobotsTxtDenyNeverFetchesPage() {
        val robotsPageUrl = "https://negative-fixture.example/watch/blocked"
        val calls = mutableListOf<String>()
        val finished = CompletableFuture<EngineResult>()
        val engine = LocalVerificationEngine.withScriptedPublicCalls({ request ->
            calls += request.url.encodedPath
            val bodyText = if (request.url.encodedPath == "/robots.txt") "User-agent: *\nDisallow: /watch\n" else "<main><video src='/v.mp4'></video></main>"
            val media = if (request.url.encodedPath == "/robots.txt") "text/plain" else "text/html"
            val executed = AtomicBoolean()
            val cancelled = AtomicBoolean()
            object : Call {
                override fun request() = request
                override fun execute(): Response {
                    check(executed.compareAndSet(false, true))
                    return Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                        .header("Content-Type", media)
                        .body(bodyText.toResponseBody(media.toMediaType())).build()
                }
                override fun enqueue(responseCallback: Callback) = error("unused")
                override fun cancel() { cancelled.set(true) }
                override fun isExecuted() = executed.get()
                override fun isCanceled() = cancelled.get()
                override fun timeout() = Timeout()
                override fun clone() = error("unused")
            }
        }, { 1000L })
        val source = object : VideoSearchProvider {
            override val descriptor = ProviderDescriptor("s16-src", "1")
            override val searchBudget = SourceSearchBudget(1, 1024)
            override fun search(request: SearchRequest, operation: DiscoveryOperation) =
                ProviderPage(candidates = listOf(CandidateUrl(robotsPageUrl)), exhausted = true)
        }
        val registry = ProviderRegistry(listOf(source))
        val admission = SessionCandidateAdmission(registry, epochMillis = { 1000L }, monotonicMillis = { 1000L })
        val engines = VerificationEngineRegistry().apply { register(engine, EngineAccessBoundary.LOCAL_TARGET) }
        val scheduler = VerificationEngineScheduler { 1000L }
        val validator = object : CandidateValidator {
            override fun validate(candidate: CandidateUrl, operation: DiscoveryOperation) = validateEvidence(candidate, operation).raw
            override fun validateEvidence(candidate: CandidateUrl, operation: DiscoveryOperation): CandidateValidation {
                val net = requireNotNull(admission.network(candidate, operation))
                val req = EngineRequest("0".repeat(32), "s16-gen", candidate, 5000L, 2, 262_144L, false, false, net)
                val res = scheduler.verify(req, operation, engines.all(), EngineSelection(fallbackAllowed = false))
                finished.complete(res)
                return CandidateValidation(res.raw, VerificationSummary(res.engineId, res.outcome, res.evidence))
            }
        }
        val timer = object : DiscoveryTimer { override fun schedule(delayMillis: Long, action: () -> Unit) = CancellationHandle {} }
        val pipeline = ValidationPipeline(validator, clock = EpochClock { 1000L }, retainFailedValidationCandidates = true, sessionAdmission = admission)
        val runtime = IsolatedProviderRuntime(pipeline, timer, EpochClock { 1000L })
        val coordinator = VideoDiscoveryCoordinator(registry, runtime, InMemoryDiscoveryStore(), timer, EpochClock { 1000L }, sessionAdmission = admission)
        try {
            coordinator.setVisibility(true, true)
            coordinator.start("s16-session", SearchProfile("s16-profile", "blocked video", filters = SearchFilters(safeSearch = false)), allowSessionCandidateVerification = true)
            val robotsRes = finished.get(3, TimeUnit.SECONDS)
            println("P2_SAMPLE id=S16_robots_deny outcome=${robotsRes.outcome} calls=$calls")
            assertEquals(EngineOutcome.DENIED, robotsRes.outcome)
            assertEquals(listOf("/robots.txt"), calls)
        } finally {
            coordinator.close()
            runtime.close()
            engine.close()
        }
    }

    @Test
    fun s16GzipBombWithoutPrefixEvidenceStopsAtCapFast() {
        val rawBomb = ("<html><head><title>Bomb</title></head><body>" + "x".repeat(4 * 1024 * 1024) + "</body></html>").toByteArray()
        val bombGz = gzip(rawBomb)
        val bombStart = System.nanoTime()
        val bombRes = servePage("text/html; charset=utf-8", bombGz, encoding = "gzip", cap = 524_288L)
        val bombMs = (System.nanoTime() - bombStart) / 1_000_000
        println("P2_SAMPLE id=S16_gzip_bomb outcome=${bombRes.outcome} bytesConsumed=${bombRes.bytesConsumed} rawSize=${rawBomb.size} wireSize=${bombGz.size} elapsedMs=$bombMs")
        assertEquals(EngineOutcome.UNKNOWN, bombRes.outcome)
        assertEquals(524_288L, bombRes.bytesConsumed)
        assertTrue("Gzip bomb took too long: $bombMs ms", bombMs < 2000)
    }

    @Test
    fun s16OneMiBNoisyScriptsAntiReDoSFinishesInMilliseconds() {
        val noisyChunk = "jwplayer('p').setup({sources:[{file:'javascript:alert(1)',url:\"not-a-url\\\\\\\"'\\\",src:'http://insecure.example/a.m3u8',hlsUrl:'https://ads.example.org/ad.mp4'}],extra:'" + "a".repeat(120_000) + "'});"
        val sb = StringBuilder(1_050_000)
        sb.append("<html><body>")
        for (i in 0 until 8) {
            sb.append("<script>/* $i */").append(noisyChunk).append("</script>")
        }
        sb.append("</body></html>")
        val noisyBytes = sb.toString().toByteArray(Charsets.UTF_8)
        assertTrue(noisyBytes.size >= 960_000)
        val redosStart = System.nanoTime()
        val redosParsed = parser.parse(noisyBytes.copyOf(minOf(noisyBytes.size, 524_288)), "https://fixture.example.org/redos")
        val redosMs = (System.nanoTime() - redosStart) / 1_000_000
        println("P2_SAMPLE id=S16_redos_1mib parsed=${redosParsed != null} elapsedMs=$redosMs")
        assertNull(redosParsed)
        assertTrue("Anti-ReDoS parse took too long: $redosMs ms", redosMs < 500)
    }

    @Test
    fun p2Tr05IncompressibleGzipWireOver512KiBAndChunkedTruncatedPreservePrefix() {
        val head = """
            <!doctype html><html><head><title>High Entropy SSR</title>
            <script type="application/ld+json">{"@type":"VideoObject","name":"Wire Cap Video","contentUrl":"https://cdn.example.org/wire-cap.mp4"}</script>
            </head><body><!--
        """.trimIndent().toByteArray(Charsets.UTF_8)
        val rng = java.util.Random(42L)
        val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/".toByteArray()
        val randomBody = ByteArray(700_000) { alphabet[rng.nextInt(alphabet.size)] }
        val payload = head + randomBody + "--></body></html>".toByteArray(Charsets.UTF_8)
        val gzWireOver512 = gzip(payload)
        assertTrue("Expected gzipped wire size > 512 KiB, was ${gzWireOver512.size}", gzWireOver512.size > 524_288)
        val gzRes = servePage("text/html; charset=utf-8", gzWireOver512, encoding = "gzip")
        assertEquals(EngineOutcome.PAGE_EVIDENCE, gzRes.outcome)
        assertEquals("Wire Cap Video", gzRes.raw?.title)
        assertEquals(524_288L, gzRes.bytesConsumed)

        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/page") { ex ->
            ex.responseHeaders.add("Content-Type", "text/html; charset=utf-8")
            ex.sendResponseHeaders(200, 0L) // chunked unknown Content-Length
            ex.responseBody.use { out ->
                out.write(buildLargeSsrHtmlWithHeadJsonLd(700_000))
            }
        }
        server.start()
        try {
            val url = "http://127.0.0.1:${server.address.port}/page"
            LocalVerificationEngine(fixtureLoopbackOnly = true).use { engine ->
                val chunkedRes = engine.verify(loopbackRequest(url, cap = 524_288L), operation())
                assertEquals(EngineOutcome.PAGE_EVIDENCE, chunkedRes.outcome)
                assertEquals("SSR Head Video", chunkedRes.raw?.title)
                assertEquals(524_288L, chunkedRes.bytesConsumed)
            }
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun p2Tr06Iso88591MetaAndRobotsStillRequiresTextPlain() {
        val isoBytes = """
            <html><head><meta http-equiv="Content-Type" content="text/html; charset=iso-8859-1"><title>Café Clip</title></head>
            <body><main><video controls src="https://cdn.example.org/cafe.mp4"></video></main></body></html>
        """.trimIndent().toByteArray(Charsets.ISO_8859_1)
        val isoRes = servePage("text/html", isoBytes)
        assertEquals(EngineOutcome.PAGE_EVIDENCE, isoRes.outcome)
        assertEquals("Café Clip", isoRes.raw?.title)

        val robotsPageUrl = "https://robots-mime.example/watch"
        val calls = mutableListOf<String>()
        val engine = LocalVerificationEngine.withScriptedPublicCalls({ request ->
            calls += request.url.encodedPath
            val executed = AtomicBoolean()
            val cancelled = AtomicBoolean()
            object : Call {
                override fun request() = request
                override fun execute(): Response {
                    check(executed.compareAndSet(false, true))
                    return Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                        .header("Content-Type", "application/xhtml+xml")
                        .body("User-agent: *\nAllow: /\n".toResponseBody("application/xhtml+xml".toMediaType())).build()
                }
                override fun enqueue(responseCallback: Callback) = error("unused")
                override fun cancel() { cancelled.set(true) }
                override fun isExecuted() = executed.get()
                override fun isCanceled() = cancelled.get()
                override fun timeout() = Timeout()
                override fun clone() = error("unused")
            }
        }, { 1000L })
        val source = object : VideoSearchProvider {
            override val descriptor = ProviderDescriptor("robots-mime", "1")
            override val searchBudget = SourceSearchBudget(1, 1024)
            override fun search(request: SearchRequest, operation: DiscoveryOperation) =
                ProviderPage(candidates = listOf(CandidateUrl(robotsPageUrl)), exhausted = true)
        }
        val registry = ProviderRegistry(listOf(source))
        val admission = SessionCandidateAdmission(registry, epochMillis = { 1000L }, monotonicMillis = { 1000L })
        val finished = CompletableFuture<EngineResult>()
        val scheduler = VerificationEngineScheduler { 1000L }
        val engines = VerificationEngineRegistry().apply { register(engine, EngineAccessBoundary.LOCAL_TARGET) }
        val validator = object : CandidateValidator {
            override fun validate(candidate: CandidateUrl, operation: DiscoveryOperation) = validateEvidence(candidate, operation).raw
            override fun validateEvidence(candidate: CandidateUrl, operation: DiscoveryOperation): CandidateValidation {
                val net = requireNotNull(admission.network(candidate, operation))
                val req = EngineRequest("0".repeat(32), "robots-mime-gen", candidate, 5000L, 2, 262_144L, false, false, net)
                val res = scheduler.verify(req, operation, engines.all(), EngineSelection(fallbackAllowed = false))
                finished.complete(res)
                return CandidateValidation(res.raw, VerificationSummary(res.engineId, res.outcome, res.evidence))
            }
        }
        val timer = object : DiscoveryTimer { override fun schedule(delayMillis: Long, action: () -> Unit) = CancellationHandle {} }
        val pipeline = ValidationPipeline(validator, clock = EpochClock { 1000L }, retainFailedValidationCandidates = true, sessionAdmission = admission)
        val runtime = IsolatedProviderRuntime(pipeline, timer, EpochClock { 1000L })
        val coordinator = VideoDiscoveryCoordinator(registry, runtime, InMemoryDiscoveryStore(), timer, EpochClock { 1000L }, sessionAdmission = admission)
        try {
            coordinator.setVisibility(true, true)
            coordinator.start("robots-mime-s", SearchProfile("robots-mime-p", "clip", filters = SearchFilters(safeSearch = false)), allowSessionCandidateVerification = true)
            val res = finished.get(3, TimeUnit.SECONDS)
            assertEquals(EngineOutcome.UNKNOWN, res.outcome)
            assertEquals(listOf("/robots.txt"), calls)
        } finally {
            coordinator.close(); runtime.close(); engine.close()
        }
    }

    @Test
    fun p2Tr07TierGuardsAndConfidencePrecedence() {
        // Ad/unsafe/non-video lazy attributes & banner iframes must remain null.
        assertNull(parser.parse("""<html><body><main><img data-src="https://cdn.example.org/photo.jpg"></main></body></html>""".toByteArray(), "https://fixture.example.org/p"))
        assertNull(parser.parse("""<html><body><main><div data-src="https://cdn.example.org/banner.jpg"></div></main></body></html>""".toByteArray(), "https://fixture.example.org/p"))
        assertNull(parser.parse("""<html><body><main><video data-hls="http://insecure.example.org/a.m3u8"></video></main></body></html>""".toByteArray(), "https://fixture.example.org/p"))
        assertNull(parser.parse("""<html><body><main><iframe src="https://ads.example.org/embed/1" width="640" height="360" allowfullscreen></iframe></main></body></html>""".toByteArray(), "https://fixture.example.org/p"))
        assertNull(parser.parse("""<html><body><main><iframe src="https://player.example.org/embed/1" width="728" height="90" allowfullscreen></iframe></main></body></html>""".toByteArray(), "https://fixture.example.org/p"))

        // Initial state, Nuxt, Plyr, Artplayer and JSON-escaped URLs extract at CONF=72.
        val initState = parser.parse("""<html><body><script>window.__INITIAL_STATE__ = {"media":{"mp4Url":"https:\/\/cdn.example.org\/init\/clip.mp4"}};</script></body></html>""".toByteArray(), "https://fixture.example.org/p")
        assertEquals("https://cdn.example.org/init/clip.mp4", initState?.sourceCandidate)
        assertEquals(72, initState?.raw?.validationConfidence)

        val artplayer = parser.parse("""<html><body><script>new Artplayer({container:".art",url:"https://cdn.example.org/art/live.m3u8",type:"m3u8"});</script></body></html>""".toByteArray(), "https://fixture.example.org/p")
        assertEquals("https://cdn.example.org/art/live.m3u8", artplayer?.sourceCandidate)
        assertEquals(72, artplayer?.raw?.validationConfidence)

        // Microdata node cap (16) and audio exclusion.
        val sixteenIgnored = (1..16).joinToString("") { """<div itemscope itemtype="https://schema.org/VideoObject"><meta itemprop="encodingFormat" content="audio/mp3"><link itemprop="contentUrl" href="https://cdn.example.org/$it.mp3"></div>""" }
        val seventeenth = """<div itemscope itemtype="https://schema.org/VideoObject"><link itemprop="contentUrl" href="https://cdn.example.org/17.mp4"></div>"""
        assertNull(parser.parse("<html><body>$sixteenIgnored$seventeenth</body></html>".toByteArray(), "https://fixture.example.org/p"))

        // 24 script scan cap: 25th script is ignored.
        val twentyFourNoop = (1..24).joinToString("") { "<script>var x$it=1;</script>" }
        val twentyFifth = """<script>jwplayer("p").setup({file:"https://cdn.example.org/25.m3u8"});</script>"""
        assertNull(parser.parse("<html><body>$twentyFourNoop$twentyFifth</body></html>".toByteArray(), "https://fixture.example.org/p"))

        // Confidence hierarchy: JSON-LD(90) > OG(85) > Microdata(82) > DOM(80) > Embed(75) > Inline(72).
        val layered = """
            <html><head>
              <link rel="alternate" type="application/json+oembed" href="https://embed.example.org/oembed?url=https%3A%2F%2Ffixture.example.org%2Fv">
            </head><body>
              <div itemscope itemtype="https://schema.org/VideoObject"><link itemprop="contentUrl" href="https://cdn.example.org/micro.mp4"></div>
              <main><video controls src="https://cdn.example.org/dom.mp4"></video></main>
              <script>jwplayer("p").setup({file:"https://cdn.example.org/jw.m3u8"});</script>
            </body></html>
        """.trimIndent()
        val layeredEvidence = parser.parse(layered.toByteArray(), "https://fixture.example.org/layered")!!
        assertEquals("https://cdn.example.org/micro.mp4", layeredEvidence.sourceCandidate)
        assertEquals(82, layeredEvidence.raw.validationConfidence)
    }

    @Test
    fun redirectedStaticPagePopulatesResolvedPageUrlWhilePreservingCandidatePageUrl() {
        val originalUrl = "https://redirect-fixture.example/videos/lesson-1"
        val landedUrl = "https://redirect-fixture.example/"
        val engine = LocalVerificationEngine.withScriptedPublicCalls({ request ->
            val executed = AtomicBoolean()
            val cancelled = AtomicBoolean()
            object : Call {
                override fun request() = request
                override fun execute(): Response {
                    check(executed.compareAndSet(false, true))
                    return when (request.url.encodedPath) {
                        "/robots.txt" -> Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                            .header("Content-Type", "text/plain")
                            .body("User-agent: *\nAllow: /\n".toResponseBody("text/plain".toMediaType())).build()
                        "/videos/lesson-1" -> Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(302).message("Found")
                            .header("Location", landedUrl)
                            .body("".toResponseBody("text/html".toMediaType())).build()
                        else -> Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                            .header("Content-Type", "text/html")
                            .body("<main><h1>Home</h1><video controls src='https://cdn.example.org/promo.mp4'></video></main>".toResponseBody("text/html".toMediaType())).build()
                    }
                }
                override fun enqueue(responseCallback: Callback) = error("unused")
                override fun cancel() { cancelled.set(true) }
                override fun isExecuted() = executed.get()
                override fun isCanceled() = cancelled.get()
                override fun timeout() = Timeout()
                override fun clone() = error("unused")
            }
        }, { 1000L })
        val req = EngineRequest(
            requestId = "0".repeat(32),
            generation = "redirect-resolved",
            candidate = CandidateUrl(originalUrl),
            deadlineMonotonicMillis = 5000L,
            maxRequests = 3,
            maxBytes = 262_144L,
            dynamicAllowed = false,
            remoteConsent = false,
            network = EngineNetworkConstraints(setOf("https://redirect-fixture.example:443"), requireTls = true, maxRedirects = 2),
        )
        engine.use {
            val res = it.verify(req, operation())
            assertEquals(EngineOutcome.PAGE_EVIDENCE, res.outcome)
            assertEquals(originalUrl, res.raw?.pageUrl)
            assertEquals(landedUrl, res.raw?.resolvedPageUrl)
        }
    }
}
