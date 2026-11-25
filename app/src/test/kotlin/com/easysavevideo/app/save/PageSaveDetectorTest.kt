package com.easysavevideo.app.save

import com.easysavevideo.app.browser.CueConfidence
import com.easysavevideo.app.browser.ObservedMediaCue
import com.easysavevideo.core.model.BrowserContextRef
import com.easysavevideo.core.model.TaskMethod
import org.junit.Assert.*
import org.junit.Test

class PageSaveDetectorTest {
    private val context = BrowserContextRef("tab-1", "session-1")
    private val pageUrl = "https://media.example.invalid/watch/42"

    private fun jsonQuote(raw: String): String = buildString {
        append('"')
        raw.forEach { ch ->
            when (ch) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> append(ch)
            }
        }
        append('"')
    }

    @Test fun rejectsInvalidOversizedNullAndMismatchedResponses() {
        assertEquals(
            PageSaveDetection.Unavailable(PageSaveDetection.Reason.INVALID_RESPONSE),
            PageSaveDetector.parseEvaluateJavascriptResponse(null, context, 1L, pageUrl, { true }),
        )
        assertEquals(
            PageSaveDetection.Unavailable(PageSaveDetection.Reason.INVALID_RESPONSE),
            PageSaveDetector.parseEvaluateJavascriptResponse("null", context, 1L, pageUrl, { true }),
        )
        assertEquals(
            PageSaveDetection.Unavailable(PageSaveDetection.Reason.INVALID_RESPONSE),
            PageSaveDetector.parseEvaluateJavascriptResponse("123", context, 1L, pageUrl, { true }),
        )
        assertEquals(
            PageSaveDetection.Unavailable(PageSaveDetection.Reason.INVALID_RESPONSE),
            PageSaveDetector.parseEvaluateJavascriptResponse("\"${"a".repeat(256 * 1024 + 10)}\"", context, 1L, pageUrl, { true }),
        )
        val wrongPage = """{"page":"https://other.example.invalid/","items":[],"unsupported":false}"""
        assertEquals(
            PageSaveDetection.Unavailable(PageSaveDetection.Reason.INVALID_RESPONSE),
            PageSaveDetector.parseDetectionPayload(wrongPage, context, 1L, pageUrl, { true }),
        )
        val tooManyItems = """{"page":"$pageUrl","items":[${(1..33).joinToString(",") { "{}" }}],"unsupported":false}"""
        assertEquals(
            PageSaveDetection.Unavailable(PageSaveDetection.Reason.INVALID_RESPONSE),
            PageSaveDetector.parseDetectionPayload(tooManyItems, context, 1L, pageUrl, { true }),
        )
    }

    @Test fun promotesBlobVideoWithObservedM3u8CueAndInheritsPlayerMetadata() {
        val payload = """
            {
              "page": "$pageUrl",
              "items": [
                {
                  "url": "blob:https://media.example.invalid/9d9a1b2e",
                  "type": "",
                  "video": 1,
                  "width": 1920,
                  "height": 1080,
                  "duration": 185.5,
                  "audio": true,
                  "protected": false,
                  "playing": true,
                  "readyState": 4,
                  "rectArea": 480000,
                  "inAdContainer": false,
                  "isBlob": true
                }
              ],
              "jsonLd": [],
              "unsupported": false
            }
        """.trimIndent()

        // Without cues, blob-only is UNSUPPORTED.
        assertEquals(
            PageSaveDetection.Unavailable(PageSaveDetection.Reason.UNSUPPORTED),
            PageSaveDetector.parseEvaluateJavascriptResponse(jsonQuote(payload), context, 1L, pageUrl, { true }),
        )

        // With observed .m3u8 cue, promotes into playable STREAM candidate inheriting dimensions/duration/audio!
        val cue = ObservedMediaCue(
            url = "https://cdn.example.invalid/hls/master.m3u8?token=A%2FB",
            method = TaskMethod.STREAM,
            mimeHint = "application/vnd.apple.mpegurl",
            observedAtMillis = 1234L,
        )
        val detected = PageSaveDetector.parseEvaluateJavascriptResponse(
            jsonQuote(payload),
            context,
            1L,
            pageUrl,
            { true },
            observedCues = listOf(cue),
        )
        assertTrue(detected is PageSaveDetection.Found)
        val selection = (detected as PageSaveDetection.Found).selection
        assertEquals(1, selection.candidates.size)
        val candidate = selection.candidates.single()
        assertEquals("https://cdn.example.invalid/hls/master.m3u8?token=A%2FB", candidate.url.value)
        assertEquals(TaskMethod.STREAM, candidate.method)
        assertTrue(candidate.supported)
        assertFalse(candidate.protected)
        assertEquals(1920, candidate.width)
        assertEquals(1080, candidate.height)
        assertEquals(185_500L, candidate.durationMillis)
        assertTrue(candidate.expectedAudio)
        assertEquals(1, candidate.displayIndices.videoNumber)
        assertEquals("PageSaveCandidate([redacted])", candidate.toString())
        assertEquals("PageSaveSelection([redacted])", selection.toString())
    }

    @Test fun rejectsDrmAndNeverBypassesWithObservedCuesOrJsonLd() {
        val payload = """
            {
              "page": "$pageUrl",
              "items": [
                {
                  "url": "blob:https://media.example.invalid/drm-stream",
                  "type": "",
                  "video": 1,
                  "width": 1920,
                  "height": 1080,
                  "duration": 120,
                  "audio": true,
                  "protected": true,
                  "playing": true,
                  "readyState": 4,
                  "rectArea": 480000,
                  "inAdContainer": false,
                  "isBlob": true
                }
              ],
              "jsonLd": [
                {
                  "contentUrl": "https://cdn.example.invalid/clear.mp4",
                  "encodingFormat": "video/mp4",
                  "duration": "PT2M",
                  "width": 1920,
                  "height": 1080
                }
              ],
              "unsupported": false
            }
        """.trimIndent()
        val cue = ObservedMediaCue("https://cdn.example.invalid/drm/master.m3u8", TaskMethod.STREAM, "application/vnd.apple.mpegurl", 1L)
        val detected = PageSaveDetector.parseDetectionPayload(payload, context, 1L, pageUrl, { true }, observedCues = listOf(cue))
        assertTrue(detected is PageSaveDetection.Found)
        val candidates = (detected as PageSaveDetection.Found).selection.candidates
        assertTrue(candidates.isNotEmpty())
        candidates.forEach { candidate ->
            assertTrue("Expected protected candidate", candidate.protected)
            assertFalse("DRM candidate must never be marked supported", candidate.supported)
        }
    }

    @Test fun filtersAdAndTinyVideosWhenMainPlayerExistsAndRanksDeterministically() {
        val payload = """
            {
              "page": "$pageUrl",
              "items": [
                {
                  "url": "https://cdn.example.invalid/ad-preroll.mp4",
                  "type": "video/mp4",
                  "video": 1,
                  "width": 1920,
                  "height": 1080,
                  "duration": 15,
                  "audio": true,
                  "protected": false,
                  "playing": true,
                  "readyState": 4,
                  "rectArea": 500000,
                  "inAdContainer": true,
                  "isBlob": false
                },
                {
                  "url": "https://cdn.example.invalid/tiny-tracker.mp4",
                  "type": "video/mp4",
                  "video": 2,
                  "width": 16,
                  "height": 16,
                  "duration": 5,
                  "audio": false,
                  "protected": false,
                  "playing": false,
                  "readyState": 4,
                  "rectArea": 256,
                  "inAdContainer": false,
                  "isBlob": false
                },
                {
                  "url": "https://cdn.example.invalid/secondary-clip.mp4",
                  "type": "video/mp4",
                  "video": 3,
                  "width": 640,
                  "height": 360,
                  "duration": 40,
                  "audio": true,
                  "protected": false,
                  "playing": false,
                  "readyState": 4,
                  "rectArea": 120000,
                  "inAdContainer": false,
                  "isBlob": false
                },
                {
                  "url": "https://cdn.example.invalid/main-player.mp4",
                  "type": "video/mp4",
                  "video": 4,
                  "width": 1280,
                  "height": 720,
                  "duration": 300,
                  "audio": true,
                  "protected": false,
                  "playing": false,
                  "readyState": 4,
                  "rectArea": 360000,
                  "inAdContainer": false,
                  "isBlob": false
                },
                {
                  "url": "https://cdn.example.invalid/main-player.m3u8",
                  "type": "application/vnd.apple.mpegurl",
                  "video": 4,
                  "width": 1280,
                  "height": 720,
                  "duration": 300,
                  "audio": true,
                  "protected": false,
                  "playing": false,
                  "readyState": 4,
                  "rectArea": 360000,
                  "inAdContainer": false,
                  "isBlob": false
                }
              ],
              "jsonLd": [],
              "unsupported": false
            }
        """.trimIndent()

        val detected = PageSaveDetector.parseDetectionPayload(payload, context, 1L, pageUrl, { true })
        assertTrue(detected is PageSaveDetection.Found)
        val candidates = (detected as PageSaveDetection.Found).selection.candidates
        assertEquals(3, candidates.size)
        // Ad and tiny hidden videos filtered out; remaining ranked by area/resolution then HLS > Direct MP4!
        assertEquals("https://cdn.example.invalid/main-player.m3u8", candidates[0].url.value)
        assertEquals(TaskMethod.STREAM, candidates[0].method)
        assertEquals(PageSaveCandidateIndices(4, 5), candidates[0].displayIndices)

        assertEquals("https://cdn.example.invalid/main-player.mp4", candidates[1].url.value)
        assertEquals(TaskMethod.DIRECT, candidates[1].method)
        assertEquals(PageSaveCandidateIndices(4, 4), candidates[1].displayIndices)

        assertEquals("https://cdn.example.invalid/secondary-clip.mp4", candidates[2].url.value)
        assertEquals(PageSaveCandidateIndices(3, 3), candidates[2].displayIndices)
    }

    @Test fun promotesDirectMp4AndUnsupportedContainerCuesAppropriately() {
        val payload = """{"page":"$pageUrl","items":[],"jsonLd":[],"unsupported":false}"""
        val cues = listOf(
            ObservedMediaCue("https://cdn.example.invalid/direct.mp4", TaskMethod.DIRECT, "video/mp4", 1L),
            ObservedMediaCue("https://cdn.example.invalid/clip.webm", TaskMethod.DIRECT, "video/webm", 2L),
            ObservedMediaCue("https://cdn.example.invalid/live.m3u8", TaskMethod.STREAM, "application/vnd.apple.mpegurl", 3L),
        )
        val detected = PageSaveDetector.parseDetectionPayload(payload, context, 1L, pageUrl, { true }, observedCues = cues)
        assertTrue(detected is PageSaveDetection.Found)
        val candidates = (detected as PageSaveDetection.Found).selection.candidates
        assertEquals(3, candidates.size)
        assertEquals(TaskMethod.STREAM, candidates[0].method)
        assertTrue(candidates[0].supported)
        assertEquals(TaskMethod.DIRECT, candidates[1].method)
        assertTrue(candidates[1].supported)
        assertEquals("https://cdn.example.invalid/clip.webm", candidates[2].url.value)
        assertFalse(candidates[2].supported)
    }

    @Test fun upgradesOpaqueDomCurrentSrcWithMatchingHlsCueAndPreservesFragments() {
        val payload = """
            {
              "page": "$pageUrl",
              "items": [
                {
                  "url": "https://cdn.example.invalid/playback?id=42#t=10",
                  "type": "",
                  "video": 1,
                  "width": 1280,
                  "height": 720,
                  "duration": 60,
                  "audio": true,
                  "protected": false,
                  "playing": true,
                  "readyState": 4,
                  "rectArea": 300000,
                  "inAdContainer": false,
                  "isBlob": false
                },
                {
                  "url": "https://cdn.example.invalid/playback?id=42",
                  "type": "application/vnd.apple.mpegurl",
                  "video": 1,
                  "width": 1280,
                  "height": 720,
                  "duration": 60,
                  "audio": true,
                  "protected": false,
                  "playing": true,
                  "readyState": 4,
                  "rectArea": 300000,
                  "inAdContainer": false,
                  "isBlob": false
                }
              ],
              "jsonLd": [],
              "unsupported": false
            }
        """.trimIndent()

        val detected = PageSaveDetector.parseDetectionPayload(payload, context, 1L, pageUrl, { true })
        val candidates = (detected as PageSaveDetection.Found).selection.candidates
        assertEquals(1, candidates.size)
        assertEquals("https://cdn.example.invalid/playback?id=42", candidates[0].url.value)
        assertEquals(TaskMethod.STREAM, candidates[0].method)
        assertTrue(candidates[0].supported)
    }

    @Test fun mergesJsonLdAndPeerTubeAdaptersEndToEnd() {
        val peerTubeUrl = "https://tube.example.invalid/w/xyz987"
        val payload = """
            {
              "page": "$peerTubeUrl",
              "items": [
                {
                  "url": "blob:https://tube.example.invalid/abc",
                  "type": "",
                  "video": 1,
                  "width": 1920,
                  "height": 1080,
                  "duration": 240,
                  "audio": true,
                  "protected": false,
                  "playing": true,
                  "readyState": 4,
                  "rectArea": 400000,
                  "inAdContainer": false,
                  "isBlob": true
                }
              ],
              "jsonLd": [
                {
                  "contentUrl": "https://tube.example.invalid/static/webseed/xyz-1080.mp4",
                  "encodingFormat": "video/mp4",
                  "duration": "PT4M",
                  "width": 1920,
                  "height": 1080
                }
              ],
              "unsupported": false
            }
        """.trimIndent()
        val cues = listOf(
            ObservedMediaCue("https://tube.example.invalid/static/streaming-playlists/hls/xyz/360-fragmented.m3u8", TaskMethod.STREAM, "application/vnd.apple.mpegurl", 1L),
            ObservedMediaCue("https://tube.example.invalid/static/streaming-playlists/hls/xyz/master.m3u8", TaskMethod.STREAM, "application/vnd.apple.mpegurl", 2L),
        )
        val detected = PageSaveDetector.parseDetectionPayload(payload, context, 1L, peerTubeUrl, { true }, observedCues = cues)
        assertTrue(detected is PageSaveDetection.Found)
        val candidates = (detected as PageSaveDetection.Found).selection.candidates
        assertEquals(3, candidates.size)
        // master.m3u8 promoted by PeerTubeSiteAdapter should rank #1 ahead of 1080.mp4 and 360-fragmented.m3u8.
        assertEquals("https://tube.example.invalid/static/streaming-playlists/hls/xyz/master.m3u8", candidates[0].url.value)
        assertEquals(TaskMethod.STREAM, candidates[0].method)
        assertTrue(candidates.any { it.url.value.endsWith("xyz-1080.mp4") && it.method == TaskMethod.DIRECT && it.supported })
    }

    @Test fun archiveOrgAdapterAndOverloadSignaturesAreAvailable() {
        val archiveUrl = "https://archive.org/details/sample_item_42"
        val payload = """{"page":"$archiveUrl","items":[],"jsonLd":[],"unsupported":false}"""
        val cues = listOf(
            ObservedMediaCue("https://ia800100.us.archive.org/download/sample_item_42/clip_512kb.mp4", TaskMethod.DIRECT, "video/mp4", 1L),
            ObservedMediaCue("https://ia800100.us.archive.org/download/sample_item_42/clip.mp4", TaskMethod.DIRECT, "video/mp4", 2L),
        )
        val detected = PageSaveDetector.parseDetectionPayload(payload, context, 1L, archiveUrl, { true }, observedCues = cues)
        assertTrue(detected is PageSaveDetection.Found)
        val candidates = (detected as PageSaveDetection.Found).selection.candidates
        assertEquals(2, candidates.size)
        assertEquals("https://ia800100.us.archive.org/download/sample_item_42/clip.mp4", candidates[0].url.value)

        val overloads = PageSaveDetector::class.java.methods.filter { it.name == "inspectFromUserClick" && !it.isSynthetic }
        assertTrue(overloads.any { it.parameterCount == 6 })
        assertTrue(overloads.any { it.parameterCount == 7 })
    }

    @Test fun recoversEarlyMseStreamsFromResourceTimingAndMergesVerifiedSuffixlessCues() {
        val payload = """
            {
              "page": "$pageUrl",
              "items": [
                {
                  "url": "blob:https://media.example.invalid/mse-stream-1",
                  "type": "",
                  "video": 1,
                  "width": 1280,
                  "height": 720,
                  "duration": 180,
                  "audio": true,
                  "protected": false,
                  "playing": true,
                  "readyState": 4,
                  "rectArea": 500000,
                  "inAdContainer": false,
                  "isBlob": true
                }
              ],
              "jsonLd": [],
              "resources": [
                { "url": "https://cdn.example.invalid/chunk.ts", "initiatorType": "fetch" },
                { "url": "https://cdn.example.invalid/style.css", "initiatorType": "css" },
                { "url": "https://cdn.example.invalid/early/playlist.m3u8?token=early", "initiatorType": "fetch" },
                { "url": "https://cdn.example.invalid/unknown_suffixless?id=9", "initiatorType": "xmlhttprequest" }
              ],
              "unsupported": false
            }
        """.trimIndent()
        val semanticCue = ObservedMediaCue(
            url = "https://cdn.example.invalid/videoplayback?mime=video/mp4&id=7",
            method = TaskMethod.DIRECT,
            mimeHint = "video/mp4",
            observedAtMillis = 10L,
            confidence = CueConfidence.SEMANTIC_HINT,
            referer = "https://iframe.example.invalid/embed",
            origin = "https://iframe.example.invalid",
        )
        val detection = PageSaveDetector.parseDetectionPayload(payload, context, 1L, pageUrl, { true }, observedCues = listOf(semanticCue))
        assertTrue(detection is PageSaveDetection.Found)
        val selection = (detection as PageSaveDetection.Found).selection
        assertEquals(listOf("https://cdn.example.invalid/early/playlist.m3u8?token=early"), selection.candidates.map { it.url.value })
        assertTrue(selection.suspectCues.any { it.url == semanticCue.url })
        assertTrue(selection.suspectCues.any { it.url == "https://cdn.example.invalid/unknown_suffixless?id=9" })

        val merged = PageSaveDetector.mergeVerifiedCues(
            decodedPayload = selection.decodedPayload!!,
            context = context,
            epoch = 1L,
            pageUrl = pageUrl,
            stillCurrent = { true },
            observedCues = listOf(semanticCue),
            verifiedCues = listOf(
                VerifiedMediaCue(
                    cue = semanticCue.copy(confidence = CueConfidence.CONFIRMED_EXT),
                    contentLengthBytes = 12_345_678L,
                ),
            ),
        ) as PageSaveDetection.Found
        assertEquals(2, merged.selection.candidates.size)
        val mergedMp4 = merged.selection.candidates.first { it.url.value == semanticCue.url }
        assertEquals(12_345_678L, mergedMp4.contentLengthBytes)
        assertEquals("https://iframe.example.invalid/embed", mergedMp4.referer)
        assertEquals("https://iframe.example.invalid", mergedMp4.origin)
    }

    @Test fun scriptReadsResourceTimingReadOnlyWithNoWebRuntimeHooks() {
        val script = PageSaveDetector.SCRIPT
        assertTrue(script.contains("getEntriesByType('resource')"))
        for (forbiddenHook in listOf("XMLHttpRequest.prototype", "window.fetch =", "Response.prototype", "MediaSource.prototype")) {
            assertFalse("Must not hook $forbiddenHook", script.contains(forbiddenHook))
        }
    }

    @Test fun scriptPreFiltersSegmentAndStaticExtensionsBeforeResourceTimingCap() {
        val resSection = PageSaveDetector.SCRIPT
            .substringAfter("var resources = [];")
            .substringBefore("return JSON.stringify(")

        for (ext in listOf(
            "'.ts'", "'.m4s'", "'.m4f'", "'.aac'", "'.vtt'", "'.srt'", "'.key'", "'.mpd'",
            "'.js'", "'.mjs'", "'.css'", "'.png'", "'.jpg'", "'.jpeg'", "'.gif'", "'.webp'",
            "'.svg'", "'.ico'", "'.woff'", "'.woff2'", "'.ttf'", "'.otf'",
            "'.json'", "'.xml'", "'.html'", "'.htm'", "'.map'",
        )) {
            assertTrue("Missing ignored extension $ext in ResourceTiming filter", resSection.contains(ext))
        }
        val filterPos = resSection.indexOf("ignoredResExt")
        val checkPos = resSection.indexOf("if ((resExt &&")
        val pushPos = resSection.indexOf("resources.push(")
        assertTrue(filterPos in 0 until checkPos)
        assertTrue(checkPos in 0 until pushPos)
        assertTrue(resSection.contains("resUrl.split('#')[0].split('?')[0].split(';')[0]"))
    }
}
