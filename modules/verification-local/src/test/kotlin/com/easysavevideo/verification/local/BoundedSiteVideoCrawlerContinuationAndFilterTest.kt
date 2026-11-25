package com.easysavevideo.verification.local

import com.easysavevideo.discovery.DownloadedPageUrlNormalizer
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
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

class BoundedSiteVideoCrawlerContinuationAndFilterTest {
    @Test fun budgetRespectedAndContinueCrawlResumesFrontierWithoutDuplicateFetches() {
        val fetchedUrls = CopyOnWriteArrayList<String>()
        val crawler = BoundedSiteVideoCrawler.withScriptedCalls(newCall = { req ->
            val path = req.url.encodedPath
            if (path != "/robots.txt") {
                fetchedUrls += "${req.url.host}$path"
            }
            scriptedCall(req) {
                when {
                    path == "/robots.txt" -> textResponse(req, 404, "text/plain", "")
                    path == "/" -> {
                        val links = (1..14).joinToString("") { "<a href=\"/watch/v$it\">Clip $it</a>" }
                        textResponse(req, 200, "text/html", "<html><body>$links</body></html>")
                    }
                    path.startsWith("/watch/v") -> {
                        val id = path.removePrefix("/watch/v")
                        textResponse(
                            req,
                            200,
                            "text/html",
                            "<html><head><title>Clip $id</title></head><body><video src='https://cdn.example.org/$id.mp4'></video></body></html>",
                        )
                    }
                    else -> textResponse(req, 404, "text/html", "")
                }
            }
        })

        try {
            val budget = SiteCrawlBudget(maxPages = 8, maxMainSitePages = 8, roundTimeoutMs = 15_000L)
            val round1 = crawler.crawlSite(
                entryUrl = "https://series.example/",
                crawlFriendLinks = false,
                blockedDomains = { emptySet() },
                budget = budget,
            )
            assertEquals(SiteCrawlOutcome.COMPLETED, round1.outcome)
            assertEquals(8, round1.pagesScanned)
            assertEquals(8, round1.pageBudget)
            assertTrue("Should report remaining frontier pages", round1.hasMorePages)
            assertNotNull(round1.continuation)
            assertEquals(7, round1.items.size)

            val fetchedAfterRound1 = fetchedUrls.toList()
            assertEquals(8, fetchedAfterRound1.size)
            assertEquals(8, fetchedAfterRound1.distinct().size)

            val round2 = crawler.continueCrawl(
                continuation = round1.continuation!!,
                blockedDomains = { emptySet() },
                budget = budget,
            )
            assertEquals(SiteCrawlOutcome.COMPLETED, round2.outcome)
            assertEquals(15, round2.pagesScanned)
            assertEquals(16, round2.pageBudget)
            assertEquals(7, round2.items.size)
            assertFalse(round2.hasMorePages)

            // Every page (root + 14 clips = 15) must have been fetched exactly once across both rounds.
            assertEquals(15, fetchedUrls.size)
            assertEquals(15, fetchedUrls.distinct().size)
        } finally {
            crawler.close()
        }
    }

    @Test fun excludedDownloadedPageIsFilteredOutWhileLinksOnItAreStillFollowed() {
        val excluded = setOfNotNull(
            DownloadedPageUrlNormalizer.normalize("https://site.example/watch/already-saved"),
        )
        val crawler = BoundedSiteVideoCrawler.withScriptedCalls(newCall = { req ->
            val path = req.url.encodedPath
            scriptedCall(req) {
                when (path) {
                    "/robots.txt" -> textResponse(req, 404, "text/plain", "")
                    "/" -> textResponse(
                        req,
                        200,
                        "text/html",
                        "<html><body><a href='/watch/already-saved'>Already Saved</a></body></html>",
                    )
                    "/watch/already-saved" -> textResponse(
                        req,
                        200,
                        "text/html",
                        """
                        <html><head><title>Already Saved</title></head><body>
                          <video src='https://cdn.example.org/saved.mp4'></video>
                          <a href='/watch/new-related'>New Related Clip</a>
                        </body></html>
                        """.trimIndent(),
                    )
                    "/watch/new-related" -> textResponse(
                        req,
                        200,
                        "text/html",
                        "<html><head><title>New Related Clip</title></head><body><video src='https://cdn.example.org/new.mp4'></video></body></html>",
                    )
                    else -> textResponse(req, 404, "text/html", "")
                }
            }
        })

        try {
            val summary = crawler.crawlSite(
                entryUrl = "https://site.example/",
                crawlFriendLinks = false,
                blockedDomains = { emptySet() },
                excludedPageUrls = { excluded },
            )
            assertEquals(SiteCrawlOutcome.COMPLETED, summary.outcome)
            assertEquals(listOf("https://site.example/watch/new-related"), summary.items.map { it.pageUrl })
        } finally {
            crawler.close()
        }
    }

    @Test fun siteCrawlBudgetClampsBoundsAndMainSiteCap() {
        val low = SiteCrawlBudget(maxPages = 1, maxMainSitePages = 99, roundTimeoutMs = 1_000L)
        assertEquals(8, low.effectiveMaxPages)
        assertEquals(8, low.effectiveMaxMainSitePages)
        assertEquals(10_000L, low.effectiveRoundTimeoutMs)

        val high = SiteCrawlBudget(maxPages = 500, maxMainSitePages = 200, roundTimeoutMs = 999_000L)
        assertEquals(100, high.effectiveMaxPages)
        assertEquals(80, high.effectiveMaxMainSitePages)
        assertEquals(120_000L, high.effectiveRoundTimeoutMs)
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
