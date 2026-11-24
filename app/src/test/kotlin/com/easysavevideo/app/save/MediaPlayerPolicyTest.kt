package com.easysavevideo.app.save

import com.easysavevideo.library.MediaDateKind
import com.easysavevideo.library.MediaItem
import com.easysavevideo.library.MediaLifecycle
import com.easysavevideo.save.MediaCommitReceipt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

class MediaPlayerPolicyTest {
    private val resRoot = listOf(File("src/main/res"), File("app/src/main/res")).first { it.isDirectory }
    private val kotlinRoot = listOf(File("src/main/kotlin"), File("app/src/main/kotlin")).first { it.isDirectory }
    private val appBuild = listOf(File("build.gradle.kts"), File("app/build.gradle.kts")).first { it.isFile }

    @Test
    fun clampFractionAndFromFractionHandleBoundsAndNonFiniteInputs() {
        assertEquals(0L, PreviewSeekPolicy.clamp(-500L, 120_000L))
        assertEquals(120_000L, PreviewSeekPolicy.clamp(200_000L, 120_000L))
        assertEquals(0L, PreviewSeekPolicy.clamp(5_000L, -10L))

        assertEquals(0f, PreviewSeekPolicy.fraction(500L, 0L), 0.0001f)
        assertEquals(0.25f, PreviewSeekPolicy.fraction(30_000L, 120_000L), 0.0001f)
        assertEquals(1f, PreviewSeekPolicy.fraction(200_000L, 120_000L), 0.0001f)

        assertEquals(60_000L, PreviewSeekPolicy.fromFraction(0.5f, 120_000L))
        assertEquals(0L, PreviewSeekPolicy.fromFraction(Float.NaN, 120_000L))
        assertEquals(120_000L, PreviewSeekPolicy.fromFraction(2.5f, 120_000L))
    }

    @Test
    fun timestampAndSpeedFormattingUseConsistentDigitsAndUnicodeMultiplier() {
        assertEquals("00:00", PreviewSeekPolicy.formatTimestamp(-5_000L))
        assertEquals("00:09", PreviewSeekPolicy.formatTimestamp(9_999L))
        assertEquals("03:45", PreviewSeekPolicy.formatTimestamp(225_000L))
        assertEquals("1:02:05", PreviewSeekPolicy.formatTimestamp(3_725_000L))

        assertEquals("0.5\u00D7", PreviewSeekPolicy.formatSpeedMultiplier(0.5f))
        assertEquals("0.75\u00D7", PreviewSeekPolicy.formatSpeedMultiplier(0.75f))
        assertEquals("1.0\u00D7", PreviewSeekPolicy.formatSpeedMultiplier(1.0f))
        assertEquals("1.25\u00D7", PreviewSeekPolicy.formatSpeedMultiplier(1.25f))
        assertEquals("1.5\u00D7", PreviewSeekPolicy.formatSpeedMultiplier(1.5f))
        assertEquals("2.0\u00D7", PreviewSeekPolicy.formatSpeedMultiplier(2.0f))
    }

    @Test
    fun aspectModesCycleAndScaleLandscapeAndPortraitFramesProperly() {
        assertEquals(PlayerAspectMode.FILL, PlayerAspectMode.FIT.next())
        assertEquals(PlayerAspectMode.WIDE_16_9, PlayerAspectMode.FILL.next())
        assertEquals(PlayerAspectMode.FIT, PlayerAspectMode.WIDE_16_9.next())

        // 16:9 video in portrait 1080x2400 container
        val fitPortrait = PreviewSeekPolicy.computeVideoViewportLayout(1080f, 2400f, 16f / 9f, PlayerAspectMode.FIT)
        assertEquals(1080f, fitPortrait.clipWidth, 0.5f)
        assertEquals(607.5f, fitPortrait.clipHeight, 0.5f)

        val fillPortrait = PreviewSeekPolicy.computeVideoViewportLayout(1080f, 2400f, 16f / 9f, PlayerAspectMode.FILL)
        assertEquals(1080f, fillPortrait.clipWidth, 0.5f)
        assertEquals(2400f, fillPortrait.clipHeight, 0.5f)
        assertTrue(fillPortrait.contentHeight >= 2400f && fillPortrait.contentWidth >= 1080f)

        // 9:16 portrait video in landscape 2400x1080 container -> cinema 16:9 window
        val wideCinema = PreviewSeekPolicy.computeVideoViewportLayout(2400f, 1080f, 9f / 16f, PlayerAspectMode.WIDE_16_9)
        assertEquals(1920f, wideCinema.clipWidth, 1f)
        assertEquals(1080f, wideCinema.clipHeight, 1f)
        assertTrue(wideCinema.contentWidth >= wideCinema.clipWidth && wideCinema.contentHeight >= wideCinema.clipHeight)

        // Invalid dimensions safely yield zero size
        val zero = PreviewSeekPolicy.computeVideoFrameSize(0f, -10f, Float.NaN, PlayerAspectMode.FIT)
        assertEquals(0f, zero.width, 0.001f)
        assertEquals(0f, zero.height, 0.001f)
    }

    @Test
    fun doubleTapZonesAndGestureSeekBrightnessVolumeBehaveSmoothly() {
        assertEquals(DoubleTapZone.REWIND, PreviewSeekPolicy.resolveDoubleTapZone(100f, 1000f))
        assertEquals(DoubleTapZone.TOGGLE_PLAY, PreviewSeekPolicy.resolveDoubleTapZone(500f, 1000f))
        assertEquals(DoubleTapZone.FORWARD, PreviewSeekPolicy.resolveDoubleTapZone(800f, 1000f))

        // Full-width horizontal swipe on 5-minute video advances at most 90s
        assertEquals(45_000L, PreviewSeekPolicy.computeGestureSeekDeltaMillis(500f, 1000f, 300_000L))
        assertEquals(-45_000L, PreviewSeekPolicy.computeGestureSeekDeltaMillis(-500f, 1000f, 300_000L))
        // 8s short clip scales smoothly within its 8s window
        assertEquals(4_000L, PreviewSeekPolicy.computeGestureSeekDeltaMillis(500f, 1000f, 8_000L))

        // Upward drag (negative dy) increases brightness/volume; downward decreases and clamps to 0..1
        val brighter = PreviewSeekPolicy.computeVerticalGestureLevel(0.4f, -300f, 1000f)
        assertEquals(0.9f, brighter, 0.001f)
        assertEquals(1.0f, PreviewSeekPolicy.computeVerticalGestureLevel(0.8f, -500f, 1000f), 0.001f)
        assertEquals(0.0f, PreviewSeekPolicy.computeVerticalGestureLevel(0.2f, 500f, 1000f), 0.001f)
    }

    @Test
    fun libraryItemAndReceiptMapToPlaybackMediaInfo() {
        val item = MediaItem(
            itemId = "item_1",
            revision = 2L,
            representationGeneration = 1L,
            folderId = null,
            displayName = "Ocean Clip",
            createdAtMillis = 1_700_000_000_000L,
            dateKind = MediaDateKind.SAVED,
            sizeBytes = 2_097_152L,
            durationMillis = 42_000L,
            width = 1920,
            height = 1080,
            lifecycle = MediaLifecycle.READY,
        )
        val info = item.toPlaybackMediaInfo(playlistIndex = 2, playlistCount = 5)
        assertEquals("Ocean Clip", info.title)
        assertEquals(PlaybackSourceKind.LIBRARY, info.sourceKind)
        assertEquals(2_097_152L, info.sizeBytes)
        assertEquals(42_000L, info.durationMillis)
        assertEquals(1920, info.width)
        assertEquals(1080, info.height)
        assertEquals(2, info.playlistIndex)
        assertEquals(5, info.playlistCount)

        val receipt = MediaCommitReceipt(
            commitId = "commit_1",
            artifactId = "art_1",
            mediaId = "item_1",
            sizeBytes = 123_456L,
            sha256 = "0".repeat(64),
        )
        val fallback = (null as com.easysavevideo.save.SaveRecord?).toPlaybackMediaInfo(receipt, item)
        assertEquals("Ocean Clip", fallback.title)
        assertEquals(PlaybackSourceKind.LIBRARY, fallback.sourceKind)
        assertEquals(1920, fallback.width)
    }

    @Test
    fun mediaPlayerResourcesAndWiringContractsAreCompleteAndAligned() {
        val factory = DocumentBuilderFactory.newInstance().apply {
            setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
        }
        fun parse(locale: String): Map<String, String> {
            val file = File(resRoot, "$locale/media_player.xml")
            assertTrue(file.isFile)
            val nodes = factory.newDocumentBuilder().parse(file).getElementsByTagName("string")
            return buildMap {
                for (i in 0 until nodes.length) {
                    val item = nodes.item(i)
                    val key = item.attributes.getNamedItem("name").nodeValue
                    put(key, item.textContent)
                }
            }
        }
        val en = parse("values")
        val zh = parse("values-zh-rCN")
        assertTrue(en.size >= 40)
        assertEquals(en.keys, zh.keys)
        val placeholder = Regex("%(?:[0-9]+\\$)?(?:\\.[0-9]+)?[dsf]")
        en.keys.forEach { key ->
            assertFalse(key, en.getValue(key).contains('\uFFFD'))
            assertFalse(key, zh.getValue(key).contains('\uFFFD'))
            assertEquals(
                key,
                placeholder.findAll(en.getValue(key)).map { it.value }.toList(),
                placeholder.findAll(zh.getValue(key)).map { it.value }.toList(),
            )
        }

        val buildText = appBuild.readText()
        assertTrue(buildText.contains("media_player.xml"))
        assertTrue(buildText.contains("src/main/kotlin/com/easysavevideo/app/save/MediaPlayerScreen.kt"))
        assertTrue(buildText.contains("src/main/kotlin/com/easysavevideo/app/save/VerifiedMediaPreview.kt"))

        val screenSource = File(kotlinRoot, "com/easysavevideo/app/save/MediaPlayerScreen.kt").readText()
        assertTrue(screenSource.contains("TextureView("))
        assertTrue(screenSource.contains("RotatableCinemaLayout("))
        assertTrue(screenSource.contains("PlayerDetailsAndOptionsSheet("))
    }
}
