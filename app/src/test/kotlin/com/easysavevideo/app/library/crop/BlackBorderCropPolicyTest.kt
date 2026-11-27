package com.easysavevideo.app.library.crop

import com.easysavevideo.library.LibraryLimits
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

class BlackBorderCropPolicyTest {
    private val appRoot = listOf(File("."), File("app")).first { File(it, "src/main/kotlin").isDirectory }

    private fun makeFrame(
        width: Int,
        height: Int,
        contentLeft: Int,
        contentTop: Int,
        contentRightExclusive: Int,
        contentBottomExclusive: Int,
        bgRgb: Int = 0x0A0C0E, // Realistic H.264 near-black quantization noise
        fgRgb: Int = 0x58A4D8,
    ): IntArray {
        val pixels = IntArray(width * height) { (0xFF shl 24) or bgRgb }
        for (y in contentTop until contentBottomExclusive) {
            for (x in contentLeft until contentRightExclusive) {
                pixels[y * width + x] = (0xFF shl 24) or fgRgb
            }
        }
        return pixels
    }

    @Test
    fun detectsPortraitLetterboxAndMapsToEvenDisplayCoordinates() {
        // Simulate 432x960 half-scale sample of 864x1920 portrait recording of 16:9 video (y = 358..602)
        val sampleW = 432
        val sampleH = 960
        val frame = makeFrame(sampleW, sampleH, 0, 358, sampleW, 602)
        val rect = BlackBorderCropPolicy.detectFrameContentRect(frame, sampleW, sampleH)
        assertNotNull(rect)
        val box = BlackBorderCropPolicy.resolveDisplayCropBox(
            frameRects = listOf(rect!!),
            sampleWidth = sampleW,
            sampleHeight = sampleH,
            displayWidth = 864,
            displayHeight = 1920,
        )
        assertNotNull(box)
        assertEquals(0, box!!.left)
        assertEquals(864, box.rightExclusive)
        assertEquals(716, box.top)
        assertEquals(1204, box.bottomExclusive)
        assertEquals(864, box.cropWidth)
        assertEquals(488, box.cropHeight)
        assertTrue(box.hasMeaningfulCrop)
    }

    @Test
    fun detectsLandscapePillarboxAndFourSidedWindowbox() {
        // Simulate 640x360 frame with asymmetric black blocks on ALL 4 sides: x in [110..510), y in [46..318)
        val w = 640
        val h = 360
        val frame = makeFrame(w, h, 110, 46, 510, 318)
        // Add isolated stray compression pixel in black bar — must be ignored
        frame[10 * w + 20] = 0xFFFFFFFF.toInt()
        val rect = BlackBorderCropPolicy.detectFrameContentRect(frame, w, h)
        assertNotNull(rect)
        val box = BlackBorderCropPolicy.resolveDisplayCropBox(
            frameRects = listOf(rect!!),
            sampleWidth = w,
            sampleHeight = h,
            displayWidth = 1280,
            displayHeight = 720,
        )
        assertNotNull(box)
        assertEquals(220, box!!.left)
        assertEquals(1020, box.rightExclusive)
        assertEquals(92, box.top)
        assertEquals(636, box.bottomExclusive)
        assertTrue(box.cropWidth % 2 == 0)
        assertTrue(box.cropHeight % 2 == 0)
        assertTrue(box.hasMeaningfulCrop)
        val ndc = box.toNdc()
        assertTrue(ndc[0] > -1f && ndc[1] < 1f && ndc[2] > -1f && ndc[3] < 1f)
    }

    @Test
    fun ignoresFadeFramesAndTakesUnionAcrossBrightFrames() {
        val w = 320
        val h = 640
        val allBlack = IntArray(w * h) { 0xFF050505.toInt() }
        assertNull(BlackBorderCropPolicy.detectFrameContentRect(allBlack, w, h))

        // Frame A lights upper half of 16:9 region, Frame B lights lower half — union must cover full 16:9 region
        val frameA = makeFrame(w, h, 0, 230, w, 320)
        val frameB = makeFrame(w, h, 0, 300, w, 410)
        val rectA = requireNotNull(BlackBorderCropPolicy.detectFrameContentRect(frameA, w, h))
        val rectB = requireNotNull(BlackBorderCropPolicy.detectFrameContentRect(frameB, w, h))
        val box = requireNotNull(
            BlackBorderCropPolicy.resolveDisplayCropBox(listOf(rectA, rectB), w, h, 640, 1280),
        )
        assertEquals(460, box.top)
        assertEquals(820, box.bottomExclusive)
    }

    @Test
    fun fullFrameVideoReportsNoMeaningfulCrop() {
        val w = 640
        val h = 360
        val full = makeFrame(w, h, 0, 0, w, h)
        val rect = requireNotNull(BlackBorderCropPolicy.detectFrameContentRect(full, w, h))
        val box = requireNotNull(BlackBorderCropPolicy.resolveDisplayCropBox(listOf(rect), w, h, 1280, 720))
        assertEquals(0, box.left)
        assertEquals(0, box.top)
        assertEquals(1280, box.cropWidth)
        assertEquals(720, box.cropHeight)
        assertFalse(box.hasMeaningfulCrop)
    }

    @Test
    fun ignoresFloatingEdgeSidebarPillsAndGestureBarsInsideBlackBorders() {
        // Exact AAA (OPPO ColorOS) reproduction: 864x1920 video with 4:3 content at y=384..1536,
        // PLUS a 180px-long x 14px-thick grey Smart Sidebar pill at y=0..13 AND a bottom gesture bar at y=1904..1914.
        val w = 864
        val h = 1920
        val frame = makeFrame(w, h, 0, 384, w, 1536)
        for (y in 0 until 14) {
            for (x in 580 until 760) {
                frame[y * w + x] = 0xFF52565C.toInt()
            }
        }
        for (y in 1904 until 1914) {
            for (x in 312 until 552) {
                frame[y * w + x] = 0xFF666A70.toInt()
            }
        }
        val rect = requireNotNull(BlackBorderCropPolicy.detectFrameContentRect(frame, w, h))
        val box = requireNotNull(BlackBorderCropPolicy.resolveDisplayCropBox(listOf(rect), w, h, w, h))
        assertEquals(0, box.left)
        assertEquals(864, box.rightExclusive)
        assertEquals(384, box.top)
        assertEquals(1536, box.bottomExclusive)

        // Landscape pillarbox (1920x864) with video at x=192..1728 AND a vertical sidebar handle at x=1906..1919.
        val lw = 1920
        val lh = 864
        val lFrame = makeFrame(lw, lh, 192, 0, 1728, lh)
        for (y in 160 until 340) {
            for (x in 1906 until 1920) {
                lFrame[y * lw + x] = 0xFF52565C.toInt()
            }
        }
        val lRect = requireNotNull(BlackBorderCropPolicy.detectFrameContentRect(lFrame, lw, lh))
        val lBox = requireNotNull(BlackBorderCropPolicy.resolveDisplayCropBox(listOf(lRect), lw, lh, lw, lh))
        assertEquals(192, lBox.left)
        assertEquals(1728, lBox.rightExclusive)
        assertEquals(0, lBox.top)
        assertEquals(864, lBox.bottomExclusive)
    }

    @Test
    fun backupDisplayNameReservesBak1ForBlackBorderAndBak2PlusForVideoCrop() {
        assertEquals("YouTubebak1", BlackBorderCropPolicy.backupDisplayName("YouTube", 0, BackupNamingKind.BLACK_BORDER))
        assertEquals("YouTubebak1 (2)", BlackBorderCropPolicy.backupDisplayName("YouTube", 1, BackupNamingKind.BLACK_BORDER))
        assertEquals("clipbak1.mp4", BlackBorderCropPolicy.backupDisplayName("clip.mp4", 0, BackupNamingKind.BLACK_BORDER))
        assertEquals("clipbak1 (3).MP4", BlackBorderCropPolicy.backupDisplayName("clip.MP4", 2, BackupNamingKind.BLACK_BORDER))

        assertEquals("YouTubebak2", BlackBorderCropPolicy.backupDisplayName("YouTube", 0, BackupNamingKind.VIDEO_CROP))
        assertEquals("YouTubebak3", BlackBorderCropPolicy.backupDisplayName("YouTube", 1, BackupNamingKind.VIDEO_CROP))
        assertEquals("YouTubebak4", BlackBorderCropPolicy.backupDisplayName("YouTube", 2, BackupNamingKind.VIDEO_CROP))
        assertEquals("clipbak2.mp4", BlackBorderCropPolicy.backupDisplayName("clip.mp4", 0, BackupNamingKind.VIDEO_CROP))
        assertEquals("clipbak5.MP4", BlackBorderCropPolicy.backupDisplayName("clip.MP4", 3, BackupNamingKind.VIDEO_CROP))

        assertNull(BlackBorderCropPolicy.extractVideoCropBakNumber("YouTubebak1", "YouTube"))
        assertEquals(2, BlackBorderCropPolicy.extractVideoCropBakNumber("YouTubebak2", "YouTube"))
        assertEquals(4, BlackBorderCropPolicy.extractVideoCropBakNumber("clipbak4.mp4", "clip.mp4"))

        val longTitle = "测试超长视频标题".repeat(20)
        val bounded = BlackBorderCropPolicy.backupDisplayName(longTitle, 0, BackupNamingKind.BLACK_BORDER)
        assertTrue(bounded.endsWith("bak1"))
        assertTrue(bounded.toByteArray(Charsets.UTF_8).size <= LibraryLimits.MAX_NAME_UTF8_BYTES)
    }

    @Test
    fun uiAndLocaleContractsForBlackBorderCropAreConsistent() {
        val v5Parts = File(appRoot, "src/main/kotlin/com/easysavevideo/app/library/LibraryV5Parts.kt").readText()
        assertTrue(v5Parts.contains("R.string.lib_action_trim_black_borders"))
        val settingsUi = File(appRoot, "src/main/kotlin/com/easysavevideo/app/ui/shell/EsvSettingsScreen.kt").readText()
        assertTrue(settingsUi.contains("SettingsEdit.BlackBorderCropMode"))

        val enFile = File(appRoot, "src/main/res/values/library_black_border_crop.xml")
        val zhFile = File(appRoot, "src/main/res/values-zh-rCN/library_black_border_crop.xml")
        fun names(f: File): Set<String> {
            val nodes = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(f).getElementsByTagName("string")
            return (0 until nodes.length).map { i ->
                assertTrue(nodes.item(i).textContent.isNotBlank())
                nodes.item(i).attributes.getNamedItem("name").nodeValue
            }.toSet()
        }
        assertEquals(names(enFile), names(zhFile))
    }
}
