package com.easysavevideo.app.save

import com.easysavevideo.core.model.TaskMethod
import com.easysavevideo.save.SourceUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class FullscreenBackgroundSavePolicyTest {
    private fun candidate(
        url: String = "https://cdn.example.invalid/video.mp4",
        method: TaskMethod = TaskMethod.DIRECT,
        supported: Boolean = true,
        protected: Boolean = false,
        hlsRole: HlsCandidateRole? = null,
        width: Int? = null,
        height: Int? = null,
    ) = PageSaveCandidate(
        id = url,
        url = SourceUrl(url),
        displayIndices = pageSaveCandidateIndices(1, 0),
        width = width,
        height = height,
        durationMillis = 30_000L,
        expectedAudio = true,
        protected = protected,
        supported = supported,
        method = method,
        hlsRole = hlsRole,
    )

    @Test
    fun pickBestCandidateSkipsProtectedUnsupportedAndDisabledMethods() {
        val protectedDirect = candidate("https://cdn.example.invalid/drm.mp4", protected = true)
        val unsupported = candidate("https://cdn.example.invalid/unsupported.mp4", supported = false)
        val variantHls = candidate(
            "https://cdn.example.invalid/v360.m3u8",
            method = TaskMethod.STREAM,
            hlsRole = HlsCandidateRole.VARIANT,
        )
        val masterHls = candidate(
            "https://cdn.example.invalid/master.m3u8",
            method = TaskMethod.STREAM,
            hlsRole = HlsCandidateRole.MASTER,
        )
        val direct = candidate("https://cdn.example.invalid/main.mp4", method = TaskMethod.DIRECT)

        val picked = FullscreenBackgroundSavePolicy.pickBestCandidate(
            candidates = listOf(protectedDirect, unsupported, variantHls, masterHls, direct),
            canStartMethod = { true },
        )
        assertEquals(masterHls, picked)

        val fallbackDirect = FullscreenBackgroundSavePolicy.pickBestCandidate(
            candidates = listOf(masterHls, direct),
            canStartMethod = { it == TaskMethod.DIRECT },
        )
        assertEquals(direct, fallbackDirect)

        val onlyVariant = FullscreenBackgroundSavePolicy.pickBestCandidate(
            candidates = listOf(protectedDirect, variantHls),
            canStartMethod = { true },
        )
        assertEquals(variantHls, onlyVariant)
    }

    @Test
    fun failureNoticeForEmptyEligibleReportsExactCause() {
        assertEquals(
            SaveRuntimeNotice.DetectionUnavailable(PageSaveDetection.Reason.NO_MEDIA),
            FullscreenBackgroundSavePolicy.failureNoticeForEmptyEligible(
                candidates = emptyList(),
                isMethodDisabled = { false },
                canSave = { true },
            ),
        )
        assertEquals(
            SaveRuntimeNotice.Fixed(SaveRuntimeFixedNotice.CANDIDATE_PROTECTED_OR_UNSUPPORTED),
            FullscreenBackgroundSavePolicy.failureNoticeForEmptyEligible(
                candidates = listOf(candidate(protected = true)),
                isMethodDisabled = { false },
                canSave = { true },
            ),
        )
        assertEquals(
            SaveRuntimeNotice.Fixed(SaveRuntimeFixedNotice.METHOD_DISABLED),
            FullscreenBackgroundSavePolicy.failureNoticeForEmptyEligible(
                candidates = listOf(candidate(method = TaskMethod.STREAM)),
                isMethodDisabled = { it == TaskMethod.STREAM },
                canSave = { true },
            ),
        )
        assertEquals(
            SaveRuntimeNotice.Fixed(SaveRuntimeFixedNotice.STREAM_ENTITLEMENT_REQUIRED),
            FullscreenBackgroundSavePolicy.failureNoticeForEmptyEligible(
                candidates = listOf(candidate(method = TaskMethod.STREAM)),
                isMethodDisabled = { false },
                canSave = { it != TaskMethod.STREAM },
            ),
        )
        assertEquals(
            SaveRuntimeNotice.Fixed(SaveRuntimeFixedNotice.SAVE_UNAVAILABLE),
            FullscreenBackgroundSavePolicy.failureNoticeForEmptyEligible(
                candidates = listOf(candidate(method = TaskMethod.DIRECT)),
                isMethodDisabled = { false },
                canSave = { true },
            ),
        )
    }

    @Test
    fun pickBestHlsVariantIdentityChoosesHighestResolutionThenBandwidth() {
        assertNull(FullscreenBackgroundSavePolicy.pickBestHlsVariantIdentityFromSpecs(true, emptyList()))

        val audioOrLow = FullscreenHlsVariantSpec("audio", index = 0, width = null, height = null, bandwidth = 900_000L)
        val sd = FullscreenHlsVariantSpec("sd", index = 1, width = 854, height = 480, bandwidth = 1_200_000L)
        val hdLowBitrate = FullscreenHlsVariantSpec("hd-low", index = 2, width = 1280, height = 720, bandwidth = 2_000_000L)
        val hdHighBitrate = FullscreenHlsVariantSpec("hd-high", index = 3, width = 1280, height = 720, bandwidth = 3_500_000L)
        val fhd = FullscreenHlsVariantSpec("fhd", index = 4, width = 1920, height = 1080, bandwidth = 2_800_000L)

        assertEquals(
            "fhd",
            FullscreenBackgroundSavePolicy.pickBestHlsVariantIdentityFromSpecs(
                directMedia = false,
                specs = listOf(audioOrLow, sd, hdLowBitrate, hdHighBitrate, fhd),
            ),
        )
        assertEquals(
            "hd-high",
            FullscreenBackgroundSavePolicy.pickBestHlsVariantIdentityFromSpecs(
                directMedia = false,
                specs = listOf(audioOrLow, sd, hdLowBitrate, hdHighBitrate),
            ),
        )
    }
}
