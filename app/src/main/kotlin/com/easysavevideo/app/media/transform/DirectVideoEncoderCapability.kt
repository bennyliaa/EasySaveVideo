package com.easysavevideo.app.media.transform

import androidx.media3.common.MimeTypes
import androidx.media3.transformer.EncoderSelector
import androidx.media3.transformer.EncoderUtil

/**
 * Read-only capability check for direct H.264 output dimensions before starting Media3 Transformer.
 * Never creates a MediaCodec instance and never emits diagnostics or logs.
 */
internal fun interface DirectVideoEncoderCapability {
    fun supportsVideoOutput(output: TransformerOutputSpec): Boolean
}

@androidx.annotation.OptIn(markerClass = [androidx.media3.common.util.UnstableApi::class])
internal object AndroidDirectVideoEncoderCapability : DirectVideoEncoderCapability {
    override fun supportsVideoOutput(output: TransformerOutputSpec): Boolean = try {
        val encoders = EncoderSelector.DEFAULT.selectEncoderInfos(MimeTypes.VIDEO_H264)
        encoders.any { info ->
            val supported = EncoderUtil.getSupportedResolution(info, MimeTypes.VIDEO_H264, output.width, output.height)
            supported != null && supported.width == output.width && supported.height == output.height &&
                EncoderUtil.isSizeSupported(info, MimeTypes.VIDEO_H264, output.width, output.height)
        }
    } catch (_: Throwable) {
        false
    }
}
