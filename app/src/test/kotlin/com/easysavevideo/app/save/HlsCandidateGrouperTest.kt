package com.easysavevideo.app.save

import com.easysavevideo.app.browser.CueConfidence
import com.easysavevideo.app.browser.ObservedMediaCue
import com.easysavevideo.core.model.BrowserContextRef
import com.easysavevideo.core.model.TaskMethod
import org.junit.Assert.*
import org.junit.Test

class HlsCandidateGrouperTest {
    private val context = BrowserContextRef("tab-hls", "session-hls")

    @Test fun prioritizesMasterManifestOverHigherResolutionVariantsAndPreservesQueryTokens() {
        val pageUrl = "https://video.example.invalid/watch/7"
        val payload = """{"page":"$pageUrl","items":[],"jsonLd":[],"unsupported":false}"""
        val cues = listOf(
            ObservedMediaCue("https://cdn.example.invalid/live/1080p.m3u8?token=a&kbps=4500k", TaskMethod.STREAM, "application/vnd.apple.mpegurl", 1L, CueConfidence.CONFIRMED_EXT),
            ObservedMediaCue("https://cdn.example.invalid/live/720p.m3u8?token=b", TaskMethod.STREAM, "application/vnd.apple.mpegurl", 2L, CueConfidence.CONFIRMED_EXT),
            ObservedMediaCue("https://cdn.example.invalid/live/master.m3u8?token=m", TaskMethod.STREAM, "application/vnd.apple.mpegurl", 3L, CueConfidence.CONFIRMED_EXT),
            ObservedMediaCue("https://cdn.example.invalid/live/chunk_01.ts?token=s", TaskMethod.STREAM, "video/mp2t", 4L, CueConfidence.CONFIRMED_EXT),
        )

        val found = PageSaveDetector.parseDetectionPayload(payload, context, 1L, pageUrl, { true }, observedCues = cues) as PageSaveDetection.Found
        val candidates = found.selection.candidates
        assertEquals(3, candidates.size)
        assertEquals("https://cdn.example.invalid/live/master.m3u8?token=m", candidates[0].url.value)
        assertEquals(HlsCandidateRole.MASTER, candidates[0].hlsRole)

        val v1080 = candidates.first { it.url.value.contains("1080p.m3u8?token=a") }
        assertEquals(HlsCandidateRole.VARIANT, v1080.hlsRole)
        assertEquals("1080p", v1080.resolutionTag)
        assertEquals(1920, v1080.width)
        assertEquals(1080, v1080.height)
        assertEquals(4500, v1080.bandwidthKbpsHint)

        val groups = HlsCandidateGrouper.group(candidates)
        assertEquals(1, groups.size)
        assertEquals("https://cdn.example.invalid/live/master.m3u8?token=m", groups[0].primary.url.value)
        assertEquals(2, groups[0].variants.size)
        assertEquals("https://cdn.example.invalid/live/1080p.m3u8?token=a&kbps=4500k", groups[0].variants[0].url.value)
        assertEquals("HlsCandidateGroup([redacted])", groups[0].toString())
    }

    @Test fun recognizesMasterIndicesAndFiltersSegments() {
        for (segment in listOf("seg.ts", "init.m4s", "part.m4f", "track.aac", "sub.vtt", "sub.srt", "drm.key")) {
            assertTrue(HlsCandidateGrouper.isSegmentOrNonPlaylistUrl("https://cdn.example.invalid/path/$segment?tok=1"))
        }
        assertFalse(HlsCandidateGrouper.isSegmentOrNonPlaylistUrl("https://cdn.example.invalid/path/index.m3u8?tok=1"))

        assertEquals(HlsCandidateRole.MASTER, HlsCandidateGrouper.inspectHlsUrl("https://cdn.example.invalid/v1/playlist.m3u8").role)
        assertEquals(HlsCandidateRole.MASTER, HlsCandidateGrouper.inspectHlsUrl("https://cdn.example.invalid/v1/index.m3u8").role)
        assertEquals(HlsCandidateRole.MASTER, HlsCandidateGrouper.inspectHlsUrl("https://cdn.example.invalid/v1/stream?format=hls", masterHint = true).role)

        val standalone = HlsCandidateGrouper.inspectHlsUrl("https://cdn.example.invalid/v1/stream.m3u8")
        assertEquals(HlsCandidateRole.SINGLE, standalone.role)
    }
}
