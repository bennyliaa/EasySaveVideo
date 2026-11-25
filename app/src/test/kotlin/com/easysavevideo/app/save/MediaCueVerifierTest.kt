package com.easysavevideo.app.save

import com.easysavevideo.app.browser.CueConfidence
import com.easysavevideo.app.browser.ObservedMediaCue
import com.easysavevideo.core.model.CancellationSource
import com.easysavevideo.core.model.TaskMethod
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.net.URI

class MediaCueVerifierTest {
    private data class RecordedRequest(
        val method: String,
        val uri: URI,
        val headers: Map<String, String>,
        val maxBodyBytes: Int,
        val timeoutMillis: Int,
    )

    private class ScriptedTransport(
        private val handler: (RecordedRequest) -> ProbeHttpResponse,
    ) : ProbeHttpTransport {
        val requests = mutableListOf<RecordedRequest>()
        override fun execute(
            method: String,
            uri: URI,
            headers: Map<String, String>,
            maxBodyBytes: Int,
            timeoutMillis: Int,
            cancellationToken: com.easysavevideo.core.model.CancellationToken,
        ): ProbeHttpResponse {
            val rec = RecordedRequest(method, uri, headers, maxBodyBytes, timeoutMillis)
            requests += rec
            return handler(rec)
        }
    }

    @Test fun headConfirmedHlsSkipsBodyGetAndBoundsProbeCountToThreeWithTimeoutCap() {
        val transport = ScriptedTransport { req ->
            assertEquals("HEAD", req.method)
            assertEquals(MediaCueVerifier.PER_PROBE_TIMEOUT_MILLIS.toInt(), req.timeoutMillis)
            assertFalse(req.headers.keys.any { it.equals("Cookie", true) || it.equals("Authorization", true) })
            ProbeHttpResponse(
                statusCode = 200,
                contentType = "application/vnd.apple.mpegurl; charset=utf-8",
                contentLengthBytes = 4096L,
                contentRangeTotalBytes = null,
                bodyPrefix = ByteArray(0),
            )
        }
        val verifier = MediaCueVerifier(transport)
        val suspects = listOf(
            ObservedMediaCue("https://cdn.example.invalid/s/seg0.ts", TaskMethod.STREAM, null, 1L, CueConfidence.HEADER_HINT),
            ObservedMediaCue("https://127.0.0.1/private?format=hls", TaskMethod.STREAM, null, 2L, CueConfidence.SEMANTIC_HINT),
            ObservedMediaCue("https://cdn.example.invalid/p1?format=hls", TaskMethod.STREAM, null, 3L, CueConfidence.SEMANTIC_HINT),
            ObservedMediaCue("https://cdn.example.invalid/p1?format=hls#frag", TaskMethod.STREAM, null, 4L, CueConfidence.SEMANTIC_HINT),
            ObservedMediaCue("https://cdn.example.invalid/p2?mime=video/mp4", TaskMethod.DIRECT, null, 5L, CueConfidence.SEMANTIC_HINT),
            ObservedMediaCue("https://cdn.example.invalid/p3?type=hls", TaskMethod.STREAM, null, 6L, CueConfidence.SEMANTIC_HINT),
            ObservedMediaCue("https://cdn.example.invalid/p4?type=hls", TaskMethod.STREAM, null, 7L, CueConfidence.SEMANTIC_HINT),
        )

        val verified = verifier.verify(suspects, "https://iframe.example.invalid/watch/1", { true }, CancellationSource())
        assertEquals(3, verified.size)
        assertEquals(3, transport.requests.size)
        assertEquals(
            listOf(
                "https://cdn.example.invalid/p1?format=hls",
                "https://cdn.example.invalid/p2?mime=video/mp4",
                "https://cdn.example.invalid/p3?type=hls",
            ),
            verified.map { it.cue.url },
        )
        assertTrue(verified.all { it.cue.confidence == CueConfidence.CONFIRMED_EXT })
        assertTrue(verified.all { it.cue.referer == "https://iframe.example.invalid/watch/1" })
    }

    @Test fun head405FallsBackToRangeGetAndVerifiesM3u8AndMp4MagicAndRejectsQuickTimeHtml() {
        val ftypMp4 = byteArrayOf(0, 0, 0, 0x18) + "ftypisom".encodeToByteArray() + byteArrayOf(0, 0, 2, 0)
        val ftypQt = byteArrayOf(0, 0, 0, 0x14) + "ftypqt  ".encodeToByteArray() + byteArrayOf(0, 0, 0, 0)
        val masterM3u = "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=2400000\n720p.m3u8\n".encodeToByteArray()

        val transport = ScriptedTransport { req ->
            when {
                req.method == "HEAD" && req.uri.path == "/hls_play" -> ProbeHttpResponse(405, null, null, null, ByteArray(0))
                req.method == "GET" && req.uri.path == "/hls_play" -> {
                    assertEquals("bytes=0-4095", req.headers["Range"])
                    assertEquals(MediaCueVerifier.MAX_PROBE_BYTES, req.maxBodyBytes)
                    assertEquals("https://embed.example.invalid/player", req.headers["Referer"])
                    assertEquals("https://embed.example.invalid", req.headers["Origin"])
                    ProbeHttpResponse(206, "application/octet-stream", 128L, null, masterM3u)
                }
                req.method == "HEAD" && req.uri.path == "/mp4_play" -> ProbeHttpResponse(200, "application/octet-stream", null, null, ByteArray(0))
                req.method == "GET" && req.uri.path == "/mp4_play" -> ProbeHttpResponse(206, "application/octet-stream", 4096L, 50_000_000L, ftypMp4)
                req.method == "HEAD" && req.uri.path == "/mov_play" -> ProbeHttpResponse(405, null, null, null, ByteArray(0))
                req.method == "GET" && req.uri.path == "/mov_play" -> ProbeHttpResponse(206, "application/octet-stream", 16L, 1_000L, ftypQt)
                req.method == "HEAD" && req.uri.path == "/html_trap" -> ProbeHttpResponse(405, null, null, null, ByteArray(0))
                req.method == "GET" && req.uri.path == "/html_trap" -> ProbeHttpResponse(200, "application/octet-stream", 32L, null, "<!doctype html><html>".encodeToByteArray())
                else -> ProbeHttpResponse(403, "text/html", null, null, ByteArray(0))
            }
        }

        val verifier = MediaCueVerifier(transport)
        val hlsAndMp4 = verifier.verify(
            suspects = listOf(
                ObservedMediaCue(
                    url = "https://cdn.example.invalid/hls_play?format=hls",
                    method = TaskMethod.STREAM,
                    mimeHint = null,
                    observedAtMillis = 1L,
                    confidence = CueConfidence.SEMANTIC_HINT,
                    referer = "https://embed.example.invalid/player",
                    origin = "https://embed.example.invalid",
                ),
                ObservedMediaCue(
                    url = "https://cdn.example.invalid/mp4_play?mime=video/mp4",
                    method = TaskMethod.DIRECT,
                    mimeHint = null,
                    observedAtMillis = 2L,
                    confidence = CueConfidence.SEMANTIC_HINT,
                ),
                ObservedMediaCue(
                    url = "https://cdn.example.invalid/mov_play",
                    method = TaskMethod.DIRECT,
                    mimeHint = null,
                    observedAtMillis = 3L,
                    confidence = CueConfidence.HEADER_HINT,
                ),
            ),
            pageUrl = "https://page.example.invalid/watch",
            isCurrent = { true },
            cancellationToken = CancellationSource(),
        )
        assertEquals(2, hlsAndMp4.size)
        assertEquals(TaskMethod.STREAM, hlsAndMp4[0].cue.method)
        assertTrue(hlsAndMp4[0].cue.masterHint)
        assertEquals(TaskMethod.DIRECT, hlsAndMp4[1].cue.method)
        assertEquals(50_000_000L, hlsAndMp4[1].contentLengthBytes)

        val htmlRejected = verifier.verify(
            suspects = listOf(ObservedMediaCue("https://cdn.example.invalid/html_trap", TaskMethod.DIRECT, null, 4L, CueConfidence.HEADER_HINT)),
            pageUrl = "https://page.example.invalid/watch",
            isCurrent = { true },
            cancellationToken = CancellationSource(),
        )
        assertTrue(htmlRejected.isEmpty())
    }

    @Test fun stopsOnCancellationOrStalePageAndOkHttpTransportRejectsCancelledCallImmediately() {
        val cancel = CancellationSource()
        var calls = 0
        val transport = ScriptedTransport { req ->
            calls++
            if (calls == 1) cancel.cancel()
            ProbeHttpResponse(200, "video/mp4", 1024L, null, ByteArray(0))
        }
        val verifier = MediaCueVerifier(transport)
        val result = verifier.verify(
            suspects = listOf(
                ObservedMediaCue("https://cdn.example.invalid/a?mime=video/mp4", TaskMethod.DIRECT, null, 1L, CueConfidence.SEMANTIC_HINT),
                ObservedMediaCue("https://cdn.example.invalid/b?mime=video/mp4", TaskMethod.DIRECT, null, 2L, CueConfidence.SEMANTIC_HINT),
            ),
            pageUrl = "https://page.example.invalid/watch",
            isCurrent = { true },
            cancellationToken = cancel,
        )
        assertTrue(result.isEmpty())
        assertEquals(1, calls)

        assertThrows(IOException::class.java) {
            OkHttpProbeTransport().execute(
                method = "HEAD",
                uri = URI("https://cdn.example.invalid/test"),
                headers = emptyMap(),
                maxBodyBytes = 0,
                timeoutMillis = 500,
                cancellationToken = CancellationSource().apply { cancel() },
            )
        }
        assertEquals("VerifiedMediaCue([redacted])", VerifiedMediaCue(ObservedMediaCue("https://cdn.example.invalid/x", TaskMethod.DIRECT, null, 0L)).toString())
    }
}
