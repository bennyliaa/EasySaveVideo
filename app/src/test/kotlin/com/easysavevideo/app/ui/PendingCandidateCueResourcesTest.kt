package com.easysavevideo.app.ui

import com.easysavevideo.app.R
import com.easysavevideo.discovery.PendingCandidateReason
import java.io.File
import java.util.Locale
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PendingCandidateCueResourcesTest {
    private val appDir = listOf(File("src"), File("app/src")).first { it.isDirectory }.parentFile

    private fun cueStrings(locale: String): Map<String, String> {
        val factory = DocumentBuilderFactory.newInstance()
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
        val nodes = factory.newDocumentBuilder()
            .parse(File(appDir, "src/main/res/$locale/discovery_pending_cues.xml"))
            .getElementsByTagName("string")
        val map = linkedMapOf<String, String>()
        for (i in 0 until nodes.length) {
            val node = nodes.item(i)
            val key = node.attributes.getNamedItem("name").nodeValue
            assertNull("duplicate key $key", map.put(key, node.textContent))
        }
        return map
    }

    @Test
    fun allPendingCandidateReasonsHaveDistinctLabelsAndStrictBounceWarnings() {
        val expectedIds = mapOf(
            PendingCandidateReason.UNVERIFIED_BUDGET_EXHAUSTED to R.string.discovery_pending_reason_budget_exhausted,
            PendingCandidateReason.NO_STATIC_EVIDENCE to R.string.discovery_pending_reason_no_static_evidence,
            PendingCandidateReason.ROOT_REDIRECT_COLLAPSE to R.string.discovery_pending_reason_root_redirect_collapse,
            PendingCandidateReason.KEYWORD_DRIFT_ZERO_HIT to R.string.discovery_pending_reason_keyword_drift,
            PendingCandidateReason.VERIFICATION_FAILED to R.string.discovery_pending_reason_verification_failed,
        )
        assertEquals(PendingCandidateReason.entries.toSet(), expectedIds.keys)
        assertEquals(expectedIds.size, expectedIds.values.toSet().size)
        PendingCandidateReason.entries.forEach { reason ->
            assertEquals(expectedIds.getValue(reason), pendingCandidateReasonLabel(reason))
        }
        assertTrue(pendingCandidateReasonIsWarning(PendingCandidateReason.ROOT_REDIRECT_COLLAPSE))
        assertTrue(pendingCandidateReasonIsWarning(PendingCandidateReason.KEYWORD_DRIFT_ZERO_HIT))
        assertFalse(pendingCandidateReasonIsWarning(PendingCandidateReason.UNVERIFIED_BUDGET_EXHAUSTED))
        assertFalse(pendingCandidateReasonIsWarning(PendingCandidateReason.NO_STATIC_EVIDENCE))
        assertFalse(pendingCandidateReasonIsWarning(PendingCandidateReason.VERIFICATION_FAILED))
    }

    @Test
    fun reportedDurationPartsNormalizePositiveValuesAndFormatCleanly() {
        assertNull(pendingReportedDurationParts(null))
        assertNull(pendingReportedDurationParts(0L))
        assertNull(pendingReportedDurationParts(-1500L))
        assertEquals(Triple(0L, 0L, 1L), pendingReportedDurationParts(500L))
        val msParts = pendingReportedDurationParts(95_000L)!!
        assertEquals(Triple(0L, 1L, 35L), msParts)
        val hmsParts = pendingReportedDurationParts(3_665_000L)!!
        assertEquals(Triple(1L, 1L, 5L), hmsParts)

        val en = cueStrings("values")
        val zh = cueStrings("values-zh-rCN")
        assertEquals("Duration 1:35", String.format(Locale.US, en.getValue("discovery_pending_cue_duration_ms"), msParts.second, msParts.third))
        assertEquals("参考时长 1:35", String.format(Locale.SIMPLIFIED_CHINESE, zh.getValue("discovery_pending_cue_duration_ms"), msParts.second, msParts.third))
        assertEquals("Duration 1:01:05", String.format(Locale.US, en.getValue("discovery_pending_cue_duration_hms"), hmsParts.first, hmsParts.second, hmsParts.third))
        assertEquals("参考时长 1:01:05", String.format(Locale.SIMPLIFIED_CHINESE, zh.getValue("discovery_pending_cue_duration_hms"), hmsParts.first, hmsParts.second, hmsParts.third))
    }

    @Test
    fun englishAndChineseCueResourcesMatchKeysPlaceholdersAndContractInputs() {
        val en = cueStrings("values")
        val zh = cueStrings("values-zh-rCN")
        assertEquals(13, en.size)
        assertEquals(en.keys, zh.keys)

        val formats = Regex("%(?:[0-9]+\\$)?0?[0-9]*[dsf]")
        val cjk = Regex("[\\u4E00-\\u9FFF]")
        val latin = Regex("[A-Za-z]+")
        val bannedCommercialSites = listOf("youtube", "bilibili", "tiktok", "douyin", "vimeo", "twitch")

        en.keys.forEach { key ->
            val enText = en.getValue(key)
            val zhText = zh.getValue(key)
            assertTrue("$key EN blank", enText.isNotBlank())
            assertTrue("$key ZH blank", zhText.isNotBlank())
            assertFalse("$key EN replacement char", enText.contains('\uFFFD'))
            assertFalse("$key ZH replacement char", zhText.contains('\uFFFD'))
            assertEquals(
                key,
                formats.findAll(enText).map { it.value }.toList(),
                formats.findAll(zhText).map { it.value }.toList(),
            )
            assertFalse("$key EN contains CJK", cjk.containsMatchIn(enText))
            val zhWithoutFormats = formats.replace(zhText, "")
            assertFalse("$key ZH contains Latin text: $zhText", latin.containsMatchIn(zhWithoutFormats))
            bannedCommercialSites.forEach { site ->
                assertFalse("$key mentions $site", enText.lowercase(Locale.US).contains(site))
                assertFalse("$key ZH mentions $site", zhText.lowercase(Locale.US).contains(site))
            }
        }

        val buildText = File(appDir, "build.gradle.kts").readText()
        assertTrue(buildText.contains("\"discovery_pending_cues.xml\""))
        assertTrue(buildText.contains("\"src/main/kotlin/com/easysavevideo/app/ui/PendingCandidateCueResources.kt\""))
    }

    @Test
    fun pendingCandidateCardsWiresReasonCuesAndGenericSummaryCleanly() {
        val cards = File(appDir, "src/main/kotlin/com/easysavevideo/app/ui/PendingCandidateCards.kt").readText()
        for (required in listOf(
            "R.string.discovery_pending_cues_scope_summary",
            "pendingCandidateReasonLabel(reason)",
            "pendingCandidateReasonIsWarning(reason)",
            "pendingReportedDurationParts(",
            "R.string.discovery_pending_cues_header",
            "R.string.discovery_pending_cue_keyword_matched",
            "R.string.discovery_pending_cue_video_url",
            "R.string.discovery_pending_cue_duration",
            "R.string.discovery_pending_cue_duration_ms",
            "R.string.discovery_pending_cue_duration_hms",
            "R.string.discovery_pending_cue_thumbnail",
        )) {
            assertTrue("Missing $required", cards.contains(required))
        }
    }
}
