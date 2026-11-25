package com.easysavevideo.verification.local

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

class SiteCrawlContinuationSnapshotTest {
    @Test
    fun continuationSnapshotRoundTripsAndResumesWithoutDuplicateFetches() {
        val fetchedPaths = CopyOnWriteArrayList<String>()
        fun createScriptedCrawler(): BoundedSiteVideoCrawler = BoundedSiteVideoCrawler.withScriptedCalls(newCall = { req ->
            val path = req.url.encodedPath
            if (path != "/robots.txt") fetchedPaths += path
            object : Call {
                private val executed = AtomicBoolean(false)
                private val cancelled = AtomicBoolean(false)
                override fun request(): Request = req
                override fun execute(): Response {
                    check(executed.compareAndSet(false, true))
                    if (cancelled.get()) throw IOException("cancelled")
                    val (code, mime, body) = when {
                        path == "/robots.txt" -> Triple(404, "text/plain", "")
                        path == "/" -> {
                            val links = (1..14).joinToString("") { "<a href=\"/watch/v$it\">Clip $it</a>" }
                            Triple(200, "text/html", "<html><body>$links</body></html>")
                        }
                        path.startsWith("/watch/v") -> {
                            val id = path.removePrefix("/watch/v")
                            Triple(
                                200,
                                "text/html",
                                "<html><head><title>Clip $id</title></head><body><video src='https://cdn.example.org/$id.mp4'></video></body></html>",
                            )
                        }
                        else -> Triple(404, "text/html", "")
                    }
                    return Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(code)
                        .message("OK")
                        .header("Content-Type", "$mime; charset=utf-8")
                        .body(body.toResponseBody(mime.toMediaType()))
                        .build()
                }
                override fun enqueue(responseCallback: Callback) = Unit
                override fun cancel() { cancelled.set(true) }
                override fun isExecuted(): Boolean = executed.get()
                override fun isCanceled(): Boolean = cancelled.get()
                override fun timeout(): Timeout = Timeout.NONE
                override fun clone(): Call = createScriptedCrawler().let { error("unused") }
            }
        })

        val crawler1 = createScriptedCrawler()
        val first = try {
            crawler1.crawlSite(
                entryUrl = "https://video.example.org/",
                crawlFriendLinks = false,
                blockedDomains = { emptySet() },
                budget = SiteCrawlBudget(maxPages = 8, maxMainSitePages = 8, roundTimeoutMs = 20_000L),
            )
        } finally {
            crawler1.close()
        }

        assertEquals(SiteCrawlOutcome.COMPLETED, first.outcome)
        assertEquals(8, first.pagesScanned)
        assertTrue(first.hasMorePages)
        val snapshot = first.continuation?.toSnapshot()
        assertNotNull(snapshot)
        assertEquals(8, snapshot!!.totalPagesScannedSoFar)
        assertTrue(snapshot.remainingTasks.isNotEmpty())
        val restored = SiteCrawlContinuation.fromSnapshot(snapshot)
        assertNotNull(restored)

        val fetchedBeforeResume = fetchedPaths.toList()
        val crawler2 = createScriptedCrawler()
        val second = try {
            crawler2.continueCrawl(
                continuation = restored!!,
                blockedDomains = { emptySet() },
                budget = SiteCrawlBudget(maxPages = 16, maxMainSitePages = 16, roundTimeoutMs = 20_000L),
            )
        } finally {
            crawler2.close()
        }

        val combined = (first.items + second.items).map { it.pageUrl }.toSet()
        assertEquals(14, combined.size)
        val resumedOnlyWatchPaths = fetchedPaths.drop(fetchedBeforeResume.size).filter { it.startsWith("/watch/") }
        val priorWatchPaths = fetchedBeforeResume.filter { it.startsWith("/watch/") }.toSet()
        assertTrue(resumedOnlyWatchPaths.none { it in priorWatchPaths })
        assertTrue(second.pagesScanned > first.pagesScanned)
        assertFalse(second.hasMorePages)
    }
}
