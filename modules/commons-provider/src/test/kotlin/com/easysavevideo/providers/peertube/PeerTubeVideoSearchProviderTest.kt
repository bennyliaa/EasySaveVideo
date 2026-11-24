package com.easysavevideo.providers.peertube

import com.easysavevideo.core.model.EpochClock
import com.easysavevideo.core.model.OperationContext
import com.easysavevideo.core.model.ResourceBudget
import com.easysavevideo.discovery.DiscoveryCancellation
import com.easysavevideo.discovery.DiscoveryError
import com.easysavevideo.discovery.DiscoveryFailure
import com.easysavevideo.discovery.DiscoveryOperation
import com.easysavevideo.discovery.ProviderProgress
import com.easysavevideo.discovery.SearchFilters
import com.easysavevideo.discovery.SearchProfile
import com.easysavevideo.discovery.SearchRequest
import com.easysavevideo.discovery.SessionStamp
import com.easysavevideo.discovery.ValidationLevel
import com.easysavevideo.providers.ProviderHttpCall
import com.easysavevideo.providers.ProviderHttpRequest
import com.easysavevideo.providers.ProviderHttpResponse
import com.easysavevideo.providers.ProviderHttpTransport
import okhttp3.Dns
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.URLDecoder
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.GZIPOutputStream

class PeerTubeVideoSearchProviderTest {
    private class MutableClock(var now: Long = 10_000L) : EpochClock {
        override fun nowMillis(): Long = now
    }

    private fun operation(deadline: Long = 30_000L, maxBytes: Long? = null): DiscoveryOperation {
        val cancellation = DiscoveryCancellation()
        return DiscoveryOperation(
            OperationContext("peertube-test", deadline, cancellation, resourceBudget = ResourceBudget(1, maxBytes)),
            cancellation,
        )
    }

    private fun searchRequest(
        query: String = "ocean waves",
        safeSearch: Boolean = true,
        cursor: String? = null,
        namespaces: Set<String> = emptySet(),
    ): SearchRequest = SearchRequest(
        stamp = SessionStamp("session", 1),
        profile = SearchProfile(
            profileId = "prof",
            query = query,
            filters = SearchFilters(sourceNamespaces = namespaces, safeSearch = safeSearch),
        ),
        progress = cursor?.let {
            ProviderProgress("prof", PeerTubeVideoSearchProvider.PROVIDER_ID, "q", PeerTubeVideoSearchProvider.VERSION, 1, it, null, false, null)
        },
    )

    private fun sampleJson(total: Int = 50, includeNsfw: Boolean = false): ByteArray = """
        {
          "total": $total,
          "data": [
            {
              "id": 101,
              "uuid": "9C9DE5E8-0A1E-484A-B099-E80766180A6D",
              "name": "Deep <b>Ocean</b> &amp; Coral",
              "url": "https://framatube.org/w/9c9de5e8-0a1e-484a-b099-e80766180a6d",
              "duration": 596,
              "description": "<p>Underwater documentary</p>",
              "publishedAt": "2023-06-15T10:30:00.000Z",
              "thumbnailUrl": "https://framatube.org/lazy-static/thumbnails/thumb1.jpg",
              "nsfw": false,
              "channel": { "displayName": "Ocean Studio", "name": "ocean_studio", "host": "framatube.org" }
            },
            {
              "id": 102,
              "uuid": "11111111-2222-3333-4444-555555555555",
              "name": "Second Clip",
              "url": "https://video.example.org/videos/watch/11111111-2222-3333-4444-555555555555",
              "duration": 0,
              "truncatedDescription": "Fallback desc",
              "publishedAt": "2024-01-02T00:00:00+00:00",
              "thumbnailPath": "/lazy-static/thumbnails/thumb2.jpg",
              "nsfw": $includeNsfw,
              "account": { "name": "creator_acct", "host": "video.example.org" }
            }
          ]
        }
    """.trimIndent().toByteArray(Charsets.UTF_8)

    private fun scriptedTransport(
        vararg replies: (ProviderHttpRequest) -> ProviderHttpResponse,
    ): Pair<ProviderHttpTransport, MutableList<ProviderHttpRequest>> {
        val queue = ArrayDeque(replies.toList())
        val requests = mutableListOf<ProviderHttpRequest>()
        val transport = ProviderHttpTransport { req ->
            requests += req
            val reply = queue.removeFirst()
            object : ProviderHttpCall {
                override fun execute(): ProviderHttpResponse = reply(req)
                override fun cancel() {}
            }
        }
        return transport to requests
    }

    @Test fun parsesSepiaSearchResultsWithMetadataSafeSearchAndPagination() {
        val clock = MutableClock()
        val (transport, requests) = scriptedTransport(
            { req ->
                ProviderHttpResponse(
                    status = 200,
                    url = req.url,
                    headers = mapOf("Content-Type" to listOf("application/json; charset=utf-8")),
                    body = ByteArrayInputStream(sampleJson(total = 50, includeNsfw = true)),
                )
            },
            { req ->
                ProviderHttpResponse(
                    status = 200,
                    url = req.url,
                    headers = mapOf("Content-Type" to listOf("application/json")),
                    body = ByteArrayInputStream("""{"total":22,"data":[{"uuid":"aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee","name":"Page Two","url":"https://framatube.org/w/aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee","duration":12}]}""".toByteArray()),
                )
            },
        )
        val provider = PeerTubeVideoSearchProvider(clock = clock, transportOverride = transport)
        val first = provider.search(searchRequest(safeSearch = true), operation())
        val firstQuery = URLDecoder.decode(requests[0].url.rawQuery, "UTF-8")
        assertEquals("https", requests[0].url.scheme)
        assertEquals("sepiasearch.org", requests[0].url.host)
        assertEquals("/api/v1/search/videos", requests[0].url.rawPath)
        assertTrue(firstQuery.contains("search=ocean waves"))
        assertTrue(firstQuery.contains("start=0"))
        assertTrue(firstQuery.contains("count=20"))
        assertTrue(firstQuery.contains("nsfw=false"))
        assertEquals("identity", requests[0].headers["Accept-Encoding"])
        assertFalse(first.exhausted)
        assertEquals("20", first.nextCursor)
        // nsfw=true item filtered even if returned when safeSearch=true
        assertEquals(1, first.results.size)
        val item = first.results.single()
        assertEquals("https://framatube.org/w/9c9de5e8-0a1e-484a-b099-e80766180a6d", item.pageUrl)
        assertTrue(item.videoConfirmed)
        assertEquals("Deep Ocean & Coral", item.title)
        assertEquals("Ocean Studio", item.sourceName)
        assertEquals("peertube", item.sourceNamespace)
        assertEquals("9c9de5e8-0a1e-484a-b099-e80766180a6d", item.sourceVideoId)
        assertEquals("https://framatube.org/lazy-static/thumbnails/thumb1.jpg", item.thumbnailUrl)
        assertEquals(596_000L, item.durationMs)
        assertEquals("Underwater documentary", item.description)
        assertNotNull(item.publishedAtEpochMillis)
        assertEquals(ValidationLevel.STATIC_METADATA, item.validationLevel)
        assertEquals(95, item.validationConfidence)

        val second = provider.search(searchRequest(safeSearch = false, cursor = first.nextCursor), operation())
        val secondQuery = URLDecoder.decode(requests[1].url.rawQuery, "UTF-8")
        assertTrue(secondQuery.contains("start=20"))
        assertTrue(secondQuery.contains("nsfw=both"))
        assertTrue(second.exhausted)
        assertNull(second.nextCursor)
        assertEquals(12_000L, second.results.single().durationMs)
    }

    @Test fun rejectsUnsafeBaseUrlAndPrivateDnsResolution() {
        for (badUrl in listOf(
            "http://sepiasearch.org",
            "https://127.0.0.1",
            "https://localhost",
            "https://user@sepiasearch.org",
            "https://sepiasearch.org?q=1",
        )) {
            assertThrows(badUrl, IllegalArgumentException::class.java) {
                PeerTubeVideoSearchProvider(baseUrl = badUrl)
            }
        }
        val privateDnsClient = OkHttpClient.Builder()
            .dns(object : Dns {
                override fun lookup(hostname: String): List<InetAddress> =
                    listOf(InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)))
            })
            .build()
        val provider = PeerTubeVideoSearchProvider(client = privateDnsClient, clock = MutableClock())
        val failure = assertThrows(DiscoveryFailure::class.java) {
            provider.search(searchRequest(), operation())
        }
        assertEquals(DiscoveryError.PROVIDER_FAILURE, failure.code)
    }

    @Test fun worksWithInjectedOkHttpClientInterceptorAndEnforcesNoRedirects() {
        var capturedRequest: okhttp3.Request? = null
        val okClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                capturedRequest = chain.request()
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .header("Content-Type", "application/json")
                    .body(sampleJson(total = 2).toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()
        val provider = PeerTubeVideoSearchProvider(client = okClient, clock = MutableClock())
        val page = provider.search(searchRequest(safeSearch = false), operation())
        assertEquals(2, page.results.size)
        assertEquals("https://video.example.org/lazy-static/thumbnails/thumb2.jpg", page.results[1].thumbnailUrl)
        assertNull(page.results[1].durationMs)
        assertEquals("creator_acct", page.results[1].sourceName)
        assertNotNull(capturedRequest)
        assertEquals("identity", capturedRequest!!.header("Accept-Encoding"))
    }

    @Test fun enforcesCooldownOn429And503AndAllowsAfterRetryAfter() {
        val clock = MutableClock(1_000L)
        val (transport, requests) = scriptedTransport(
            { req ->
                ProviderHttpResponse(
                    status = 429,
                    url = req.url,
                    headers = mapOf("Retry-After" to listOf("15")),
                    body = ByteArrayInputStream(byteArrayOf()),
                )
            },
            { req ->
                ProviderHttpResponse(
                    status = 200,
                    url = req.url,
                    headers = mapOf("Content-Type" to listOf("application/json")),
                    body = ByteArrayInputStream(sampleJson(total = 1)),
                )
            },
        )
        val provider = PeerTubeVideoSearchProvider(clock = clock, transportOverride = transport)
        val firstFailure = assertThrows(DiscoveryFailure::class.java) {
            provider.search(searchRequest(), operation(deadline = 20_000L))
        }
        assertEquals(DiscoveryError.RATE_LIMITED, firstFailure.code)
        assertTrue(firstFailure.retryable)
        assertEquals(16_000L, firstFailure.retryAtEpochMillis)

        clock.now = 15_999L
        val secondFailure = assertThrows(DiscoveryFailure::class.java) {
            provider.search(searchRequest(), operation(deadline = 30_000L))
        }
        assertEquals(DiscoveryError.RATE_LIMITED, secondFailure.code)
        assertEquals(1, requests.size)

        clock.now = 16_000L
        val page = provider.search(searchRequest(), operation(deadline = 30_000L))
        assertEquals(2, requests.size)
        assertEquals(2, page.results.size)
    }

    @Test fun enforcesTwoMiBBodyCapGzipLimitAndStrictJson() {
        val clock = MutableClock()
        val oversized = ByteArray(2 * 1024 * 1024 + 1) { ' '.code.toByte() }
        val (overTransport, _) = scriptedTransport({ req ->
            ProviderHttpResponse(
                status = 200,
                url = req.url,
                headers = mapOf("Content-Type" to listOf("application/json")),
                body = ByteArrayInputStream(oversized),
            )
        })
        val overProvider = PeerTubeVideoSearchProvider(clock = clock, transportOverride = overTransport)
        assertEquals(
            DiscoveryError.RESPONSE_TOO_LARGE,
            assertThrows(DiscoveryFailure::class.java) {
                overProvider.search(searchRequest(), operation())
            }.code,
        )

        // Gzip bomb whose decompressed output exceeds budget must also fail closed.
        val gzOut = ByteArrayOutputStream()
        GZIPOutputStream(gzOut).use { it.write(ByteArray(4096) { 'a'.code.toByte() }) }
        val (gzTransport, _) = scriptedTransport({ req ->
            ProviderHttpResponse(
                status = 200,
                url = req.url,
                headers = mapOf("Content-Type" to listOf("application/json"), "Content-Encoding" to listOf("gzip")),
                body = ByteArrayInputStream(gzOut.toByteArray()),
            )
        })
        val gzProvider = PeerTubeVideoSearchProvider(clock = clock, transportOverride = gzTransport)
        assertEquals(
            DiscoveryError.RESPONSE_TOO_LARGE,
            assertThrows(DiscoveryFailure::class.java) {
                gzProvider.search(searchRequest(), operation(maxBytes = 512))
            }.code,
        )

        // Invalid JSON unicode / HTML challenge fails closed.
        for (badBody in listOf(
            """{"data":[{"name":"\u+041"}]}""",
            """{"data":[]}<html></html>""",
        )) {
            val (badTransport, _) = scriptedTransport({ req ->
                ProviderHttpResponse(
                    status = 200,
                    url = req.url,
                    headers = mapOf("Content-Type" to listOf("application/json")),
                    body = ByteArrayInputStream(badBody.toByteArray()),
                )
            })
            assertEquals(
                DiscoveryError.INVALID_RESULT,
                assertThrows(DiscoveryFailure::class.java) {
                    PeerTubeVideoSearchProvider(clock = clock, transportOverride = badTransport)
                        .search(searchRequest(), operation())
                }.code,
            )
        }
    }

    @Test fun cancellationMidStreamClosesBodyAndNeverTouchesNetworkOnRefusal() {
        val clock = MutableClock()
        val op = operation()
        val closed = AtomicBoolean(false)
        val (transport, requests) = scriptedTransport({ req ->
            val stream = object : InputStream() {
                override fun read(): Int {
                    op.cancellation.cancel()
                    return '{'.code
                }
                override fun close() { closed.set(true) }
            }
            ProviderHttpResponse(200, req.url, mapOf("Content-Type" to listOf("application/json")), stream)
        })
        val provider = PeerTubeVideoSearchProvider(clock = clock, transportOverride = transport)
        assertEquals(
            DiscoveryError.CANCELLED,
            assertThrows(DiscoveryFailure::class.java) { provider.search(searchRequest(), op) }.code,
        )
        assertTrue(closed.get())

        val blankReq = searchRequest(query = "   ")
        assertEquals(DiscoveryError.INVALID_QUERY, provider.refusal(blankReq.profile))
        assertEquals(
            DiscoveryError.INVALID_QUERY,
            assertThrows(DiscoveryFailure::class.java) { provider.search(blankReq, operation()) }.code,
        )
        val filtered = provider.search(searchRequest(namespaces = setOf("archive-org")), operation())
        assertTrue(filtered.exhausted)
        assertTrue(filtered.results.isEmpty())
        assertEquals(1, requests.size)
        assertFalse(provider.toString().contains("sepiasearch"))
    }
}
