package com.easysavevideo.verification.local

import com.easysavevideo.discovery.ValidationLevel
import org.junit.Assert.*
import org.junit.Test

class LocalHtmlEvidenceParserTest {
    private val parser = LocalHtmlEvidenceParser()
    private fun parse(html: String) = parser.parse(html.toByteArray(), "https://fixture.example.org/page")

    @Test fun compiledPrimaryPlayerShapesAndGeneralDomTier2() {
        val direct = parse("<main><video controls src='/owned.mp4'></video></main>")!!
        assertEquals(ValidationLevel.STATIC_DOM, direct.raw.validationLevel)
        assertEquals(80, direct.raw.validationConfidence)

        assertNotNull(parse("<main><h1>Owned</h1><div><video controls src='/owned.mp4'></video></div></main>"))
        assertNotNull(parse("<main><video src='/main-player.mp4'></video></main>"))
        assertNotNull(parse("<main><p>Description text</p><video controls src='/owned.mp4'></video></main>"))
        assertNotNull(parse("<main><iframe src='https://comments.example.org/embed'></iframe><video controls src='/owned.mp4'></video></main>"))
    }

    @Test fun articleHiddenAdAsideAndSvgVideosAbstain() {
        assertNotNull(parse("<main><article><video controls src='/incidental.mp4'></video></article></main>"))
        assertNull(parse("<main hidden><video controls src='/owned.mp4'></video></main>"))
        assertNull(parse("<main><div style='display: none'><video controls src='/owned.mp4'></video></div></main>"))
        assertNull(parse("<main><div style='visibility: hidden'><video controls src='/owned.mp4'></video></div></main>"))
        assertNull(parse("<aside><video controls src='/sidebar.mp4'></video></aside>"))
        assertNull(parse("<footer><video controls src='/footer.mp4'></video></footer>"))
        assertNull(parse("<nav><video controls src='/nav.mp4'></video></nav>"))
        assertNull(parse("<svg><foreignObject><video controls src='/svg.mp4'></video></foreignObject></svg>"))
        assertNull(parse("<main class='sponsored'><video controls src='/ad.mp4'></video></main>"))
        assertNull(parse("<main><article class='ad'><video controls src='/ad.mp4'></video></article></main>"))
        assertNull(parse("<main><video data-esv-primary='true' class='ad' src='/ad.mp4'></video></main>"))
        assertNull(parse("<main><article><video width='1' height='1' src='/pixel.mp4'></video></article></main>"))
    }

    @Test fun realJsoupPrimaryVideoEvidenceNotPlaybackOrDownload() {
        val evidence = parse(
            "<html><head><title>Fallback</title><meta name='description' content='Clip summary'></head>" +
                "<body><main><h1>Owned fixture</h1>" +
                "<video data-esv-primary='true' poster='/poster.jpg' data-duration-ms='42000' src='/media.mp4'></video>" +
                "</main></body></html>",
        )!!
        assertEquals("https://fixture.example.org/media.mp4", evidence.sourceCandidate)
        assertEquals("Owned fixture", evidence.raw.title)
        assertEquals("https://fixture.example.org/poster.jpg", evidence.raw.thumbnailUrl)
        assertEquals(42_000L, evidence.raw.durationMs)
        assertEquals("Clip summary", evidence.raw.description)
        assertTrue(evidence.raw.videoConfirmed)
        assertEquals(ValidationLevel.STATIC_DOM, evidence.raw.validationLevel)
        assertEquals(80, evidence.raw.validationConfidence)
    }

    @Test fun wrappedAndMultipleVideoPreferenceOrder() {
        assertNotNull(parse("<main><section><article><video data-esv-primary='true' id='revised' class='v2'><source src='/media.mp4'></video></article></section></main>"))
        val multi = parse(
            "<div class='ad'><video controls src='/ad.mp4'></video></div>" +
                "<video src='/uncontrolled.mp4'></video>" +
                "<video controls src='/controlled.mp4'></video>" +
                "<main><video src='/in-main.mp4'></video></main>" +
                "<video data-esv-primary='true' src='/explicit.mp4'></video>",
        )!!
        assertEquals("https://fixture.example.org/explicit.mp4", multi.sourceCandidate)

        val mainOverControls = parse(
            "<video controls src='/outside.mp4'></video>" +
                "<main><video src='/inside-main.mp4'></video></main>",
        )!!
        assertEquals("https://fixture.example.org/inside-main.mp4", mainOverControls.sourceCandidate)

        val multiSource = parse("<main><video data-esv-primary='true' src='/a.mp4'><source src='/b.mp4'></video></main>")!!
        assertEquals("https://fixture.example.org/a.mp4", multiSource.sourceCandidate)
    }

    @Test fun jsonLdTier1AExtractsObjectArrayAndGraphWithMetadata() {
        val objEvidence = parse(
            """
            <html><head>
              <script type="application/ld+json">
              {
                "@context": "https://schema.org",
                "@type": ["VideoObject", "MediaObject"],
                "name": "JSON-LD Film",
                "description": "Structured video summary",
                "thumbnailUrl": {"@type": "ImageObject", "url": "/thumb.jpg"},
                "duration": "PT1H2M3S",
                "uploadDate": "2024-05-01T12:34:56Z",
                "contentUrl": "/media.mp4"
              }
              </script>
            </head><body></body></html>
            """.trimIndent(),
        )!!
        assertEquals("https://fixture.example.org/media.mp4", objEvidence.sourceCandidate)
        assertEquals("JSON-LD Film", objEvidence.raw.title)
        assertEquals("https://fixture.example.org/thumb.jpg", objEvidence.raw.thumbnailUrl)
        assertEquals(3_723_000L, objEvidence.raw.durationMs)
        assertEquals("Structured video summary", objEvidence.raw.description)
        assertEquals(java.time.Instant.parse("2024-05-01T12:34:56Z").toEpochMilli(), objEvidence.raw.publishedAtEpochMillis)
        assertEquals(ValidationLevel.STATIC_METADATA, objEvidence.raw.validationLevel)
        assertEquals(90, objEvidence.raw.validationConfidence)

        val graphEvidence = parse(
            """
            <html><head>
              <script type="application/ld+json">
              {
                "@graph": [
                  {"@type": "BreadcrumbList"},
                  {"@type": "VideoObject", "name": "Graph Clip", "thumbnailUrl": ["/t1.png"], "duration": "PT45S", "embedUrl": "https://player.example.org/embed/1"}
                ]
              }
              </script>
            </head><body></body></html>
            """.trimIndent(),
        )!!
        assertEquals("https://player.example.org/embed/1", graphEvidence.sourceCandidate)
        assertEquals("Graph Clip", graphEvidence.raw.title)
        assertEquals(45_000L, graphEvidence.raw.durationMs)
        assertEquals(90, graphEvidence.raw.validationConfidence)

        val arrayEvidence = parse(
            """
            <html><head>
              <script type="application/ld+json">[{"@type":"VideoObject","contentUrl":"/arr.mp4"}]</script>
            </head><body></body></html>
            """.trimIndent(),
        )!!
        assertEquals("https://fixture.example.org/arr.mp4", arrayEvidence.sourceCandidate)
    }

    @Test fun openGraphAndTwitterTier1BExtractMetadata() {
        val og = parse(
            """
            <html><head>
              <meta property="og:type" content="video.other">
              <meta property="og:title" content="OG Video Title">
              <meta property="og:video:secure_url" content="https://cdn.example.org/stream.mp4">
              <meta property="og:image" content="https://cdn.example.org/poster.jpg">
              <meta property="og:description" content="OG desc">
              <meta property="video:duration" content="125">
            </head><body></body></html>
            """.trimIndent(),
        )!!
        assertEquals("https://cdn.example.org/stream.mp4", og.sourceCandidate)
        assertEquals("OG Video Title", og.raw.title)
        assertEquals("https://cdn.example.org/poster.jpg", og.raw.thumbnailUrl)
        assertEquals(125_000L, og.raw.durationMs)
        assertEquals("OG desc", og.raw.description)
        assertEquals(ValidationLevel.STATIC_METADATA, og.raw.validationLevel)
        assertEquals(85, og.raw.validationConfidence)

        val twitter = parse(
            """
            <html><head>
              <meta name="twitter:card" content="player">
              <meta name="twitter:title" content="Twitter Clip">
              <meta name="twitter:player" content="https://player.example.org/embed/9">
            </head><body></body></html>
            """.trimIndent(),
        )!!
        assertEquals("https://player.example.org/embed/9", twitter.sourceCandidate)
        assertEquals("Twitter Clip", twitter.raw.title)
        assertEquals(85, twitter.raw.validationConfidence)
    }

    @Test fun deletedTargetScriptsPosterAudioOnlyAndArticleRemainUnknown() {
        assertNull(parse("<main><a id='player' href='/media.mp4'>Decoy</a></main>"))
        assertNull(parse("<main><script>document.write('<video src=/media.mp4>')</script></main>"))
        assertNull(parse("<main><img src='/poster.jpg'></main>"))
        assertNull(parse("<main><audio controls><source src='/owned.webm' type='audio/webm'></audio></main>"))
        assertNull(parse("<main><video controls><source src='/owned.webm' type='audio/webm'></video></main>"))
        assertNull(parse("<main><video controls><source src='/owned.webm' type='video/webm; codecs=\"opus\"'></video></main>"))
        assertNull(parse("<article><h1>News Article</h1><p>Just prose without video.</p></article>"))
        assertNotNull(parse("<main><article><video src='/related.mp4'></video></article></main>"))
        assertNull(parse("<html><head><meta property='og:type' content='video.other'><meta property='og:title' content='No media URL'></head><body></body></html>"))
    }

    @Test fun hiddenMissingUnsafeAndStandaloneIframeRemainUnknown() {
        for (body in listOf(
            "<video data-esv-primary='true' hidden src='/a.mp4'></video>",
            "<video data-esv-primary='true'></video>",
            "<video data-esv-primary='true' src='javascript:alert(1)'></video>",
            "<video data-esv-primary='true' src='https://user:pass@example.org/a.mp4'></video>",
            "<iframe src='/player'></iframe>",
        )) {
            assertNull(body, parse("<main>$body</main>"))
        }
    }

    @Test fun malformedUtf8AndFinite512KiBSize() {
        assertNull(parser.parse(byteArrayOf(0xc3.toByte(), 0x28), "https://fixture.example.org/page"))
        assertNull(parser.parse(ByteArray(524_289), "https://fixture.example.org/page"))
        val padding = " ".repeat(524_288 - "<main><video controls src='/owned.mp4'></video></main>".length)
        val exact = ("<main><video controls src='/owned.mp4'></video></main>$padding").toByteArray()
        assertEquals(524_288, exact.size)
        assertNotNull(parser.parse(exact, "https://fixture.example.org/page"))
    }

    @Test fun evidenceIsRedactedAndDoesNotInventMetadata() {
        val result = parse("<main><video data-esv-primary='true' src='/media.mp4'></video></main>")!!
        assertNull(result.raw.title)
        assertNull(result.raw.thumbnailUrl)
        assertNull(result.raw.durationMs)
        assertFalse(result.toString().contains("media.mp4"))
    }
}
