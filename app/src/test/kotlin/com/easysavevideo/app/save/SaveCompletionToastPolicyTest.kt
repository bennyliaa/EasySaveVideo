package com.easysavevideo.app.save

import com.easysavevideo.core.model.TaskMethod
import org.junit.Assert.assertEquals
import org.junit.Test

class SaveCompletionToastPolicyTest {

    @Test
    fun resolvesDirectMp4StrippingDuplicateExtensionFromDisplayName() {
        val (name, format) = SaveCompletionToastPolicy.resolveNameAndFormat(
            displayName = "Holiday Clip.mp4",
            mediaUrl = "https://cdn.example.com/videos/clip.mp4?token=123",
            mimeType = "video/mp4",
            method = TaskMethod.DIRECT,
            fallbackName = "video",
        )
        assertEquals("Holiday Clip", name)
        assertEquals("MP4", format)
    }

    @Test
    fun resolvesStreamTaskAsMp4UnlessM3u8Specified() {
        val (nameDefault, formatDefault) = SaveCompletionToastPolicy.resolveNameAndFormat(
            displayName = "Episode 03",
            mediaUrl = "https://cdn.example.com/hls/master.m3u8",
            mimeType = null,
            method = TaskMethod.STREAM,
            fallbackName = "video",
        )
        assertEquals("Episode 03", nameDefault)
        assertEquals("MP4", formatDefault)

        val (nameM3u8, formatM3u8) = SaveCompletionToastPolicy.resolveNameAndFormat(
            displayName = "Live Stream",
            mediaUrl = "https://cdn.example.com/hls/master.m3u8",
            mimeType = "application/vnd.apple.mpegurl",
            method = TaskMethod.STREAM,
            fallbackName = "video",
        )
        assertEquals("Live Stream", nameM3u8)
        assertEquals("M3U8", formatM3u8)
    }

    @Test
    fun fallsBackToMimeTypeAndUrlExtensionAndFallbackName() {
        val (fromMimeName, fromMimeFormat) = SaveCompletionToastPolicy.resolveNameAndFormat(
            displayName = "Screen Capture",
            mediaUrl = "https://cdn.example.com/stream",
            mimeType = "video/quicktime; codecs=avc1",
            method = TaskMethod.DIRECT,
            fallbackName = "video",
        )
        assertEquals("Screen Capture", fromMimeName)
        assertEquals("MOV", fromMimeFormat)

        val (fromUrlName, fromUrlFormat) = SaveCompletionToastPolicy.resolveNameAndFormat(
            displayName = "   ",
            mediaUrl = "https://cdn.example.com/assets/sample_clip.webm#t=10",
            mimeType = null,
            method = TaskMethod.DIRECT,
            fallbackName = "video",
        )
        assertEquals("sample_clip", fromUrlName)
        assertEquals("WEBM", fromUrlFormat)

        val (fallbackResolved, fallbackFormat) = SaveCompletionToastPolicy.resolveNameAndFormat(
            displayName = "",
            mediaUrl = null,
            mimeType = null,
            method = TaskMethod.DIRECT,
            fallbackName = "SavedVideo",
        )
        assertEquals("SavedVideo", fallbackResolved)
        assertEquals("MP4", fallbackFormat)
    }

    @Test
    fun mapsUnsupportedAndNoMediaFullscreenDetectionToRecordGuidance() {
        assertEquals(
            FullscreenSaveStatus.UNSUPPORTED_USE_RECORD,
            SaveCompletionToastPolicy.fullscreenUnavailableStatus(PageSaveDetection.Reason.UNSUPPORTED),
        )
        assertEquals(
            FullscreenSaveStatus.UNSUPPORTED_USE_RECORD,
            SaveCompletionToastPolicy.fullscreenUnavailableStatus(PageSaveDetection.Reason.NO_MEDIA),
        )
        assertEquals(
            FullscreenSaveStatus.FAILED,
            SaveCompletionToastPolicy.fullscreenUnavailableStatus(PageSaveDetection.Reason.TIMED_OUT),
        )
    }
}
