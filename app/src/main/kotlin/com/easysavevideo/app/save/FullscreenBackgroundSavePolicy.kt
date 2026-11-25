package com.easysavevideo.app.save

import com.easysavevideo.core.model.TaskMethod
import com.easysavevideo.hls.HlsVariant

internal data class FullscreenHlsVariantSpec(
    val identity: String,
    val index: Int,
    val width: Int?,
    val height: Int?,
    val bandwidth: Long,
)

/**
 * Pure selection policy for one-tap background saves triggered from fullscreen playback.
 * Never touches Android UI, storage, or browser sessions directly.
 */
internal object FullscreenBackgroundSavePolicy {
    fun pickBestCandidate(
        candidates: List<PageSaveCandidate>,
        canStartMethod: (TaskMethod) -> Boolean,
    ): PageSaveCandidate? {
        val eligible = candidates.filter { candidate ->
            candidate.supported &&
                !candidate.protected &&
                (candidate.method == TaskMethod.DIRECT || candidate.method == TaskMethod.STREAM) &&
                canStartMethod(candidate.method)
        }
        return eligible.firstOrNull { it.method == TaskMethod.DIRECT || it.hlsRole != HlsCandidateRole.VARIANT }
            ?: eligible.firstOrNull()
    }

    fun failureNoticeForEmptyEligible(
        candidates: List<PageSaveCandidate>,
        isMethodDisabled: (TaskMethod) -> Boolean,
        canSave: (TaskMethod) -> Boolean,
    ): SaveRuntimeNotice {
        val first = candidates.firstOrNull()
            ?: return SaveRuntimeNotice.DetectionUnavailable(PageSaveDetection.Reason.NO_MEDIA)
        return when {
            first.protected || !first.supported ->
                SaveRuntimeNotice.Fixed(SaveRuntimeFixedNotice.CANDIDATE_PROTECTED_OR_UNSUPPORTED)
            isMethodDisabled(first.method) ->
                SaveRuntimeNotice.Fixed(SaveRuntimeFixedNotice.METHOD_DISABLED)
            !canSave(first.method) ->
                SaveRuntimeNotice.Fixed(SaveRuntimeFixedNotice.STREAM_ENTITLEMENT_REQUIRED)
            else ->
                SaveRuntimeNotice.Fixed(SaveRuntimeFixedNotice.SAVE_UNAVAILABLE)
        }
    }

    fun pickBestHlsVariantIdentity(directMedia: Boolean, variants: List<HlsVariant>): String? =
        pickBestHlsVariantIdentityFromSpecs(
            directMedia = directMedia,
            specs = variants.map {
                FullscreenHlsVariantSpec(
                    identity = it.identity,
                    index = it.index,
                    width = it.metadata.width,
                    height = it.metadata.height,
                    bandwidth = it.metadata.bandwidth,
                )
            },
        )

    fun pickBestHlsVariantIdentityFromSpecs(
        directMedia: Boolean,
        specs: List<FullscreenHlsVariantSpec>,
    ): String? {
        if (specs.isEmpty()) return null
        return specs.maxWithOrNull(
            compareBy<FullscreenHlsVariantSpec> { (it.width ?: 0).toLong() * (it.height ?: 0).toLong() }
                .thenBy { it.bandwidth }
                .thenByDescending { it.index },
        )?.identity
    }
}
