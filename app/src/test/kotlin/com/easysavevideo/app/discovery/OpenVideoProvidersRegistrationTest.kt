package com.easysavevideo.app.discovery

import com.easysavevideo.app.ResourceTextFixture
import com.easysavevideo.discovery.ProviderProgressScope
import com.easysavevideo.discovery.SearchFilters
import com.easysavevideo.discovery.SearchProfile
import com.easysavevideo.providers.archive.ArchiveOrgVideoSearchProvider
import com.easysavevideo.providers.peertube.PeerTubeVideoSearchProvider
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.*
import org.junit.Test

class OpenVideoProvidersRegistrationTest {
    private val appRoot = listOf(File("src"), File("app/src")).first { it.isDirectory }.parentFile

    @Test fun defaultRegistrationExposesPeerTubeAndArchiveWithDurableProgressAndSafeSearchSupport() {
        val providers = OpenVideoProvidersRegistration.providersForConfig()
        assertEquals(listOf("peertube", "archive-org"), providers.map { it.descriptor.id })
        assertTrue(providers.all { it.descriptor.progressScope == ProviderProgressScope.DURABLE })
        val safeProfile = SearchProfile("p1", "nature documentary", filters = SearchFilters(safeSearch = true))
        assertTrue(providers.all { it.refusal(safeProfile) == null })

        assertEquals(
            listOf("archive-org"),
            OpenVideoProvidersRegistration.providersForConfig(peertubeEnabled = false, archiveEnabled = true)
                .map { it.descriptor.id },
        )
        assertEquals(
            listOf("peertube"),
            OpenVideoProvidersRegistration.providersForConfig(peertubeEnabled = true, archiveEnabled = false)
                .map { it.descriptor.id },
        )
        assertTrue(
            OpenVideoProvidersRegistration.providersForConfig(peertubeEnabled = false, archiveEnabled = false).isEmpty(),
        )
    }

    @Test fun peerTubeCustomBaseUrlValidationEnforcesPublicHttpsAndRejectsUnsafeInputs() {
        assertEquals(
            "https://peertube.example.org",
            OpenVideoProvidersRegistration.validatePeerTubeBaseUrl("  https://peertube.example.org/  "),
        )
        assertEquals(
            "https://video.example.net/sub",
            OpenVideoProvidersRegistration.validatePeerTubeBaseUrl("https://video.example.net/sub/"),
        )
        for (unsafe in listOf(
            "",
            "   ",
            "http://sepiasearch.org",
            "https://localhost",
            "https://mybox.local",
            "https://127.0.0.1",
            "https://192.168.1.10",
            "https://user:pass@sepiasearch.org",
            "https://sepiasearch.org:443",
            "https://sepiasearch.org?q=1",
            "https://sepiasearch.org#frag",
            "https://sepiasearch.org/../etc",
            "https://sepiasearch.org/%2e%2e/etc",
            "https://sepiasearch.org/a/..",
            "https://sepiasearch.org/path\\bad",
            "https://sepiasearch.org/\uD800",
        )) {
            assertNull(unsafe, OpenVideoProvidersRegistration.validatePeerTubeBaseUrl(unsafe))
        }

        // Invalid override in config falls back safely without throwing or breaking registration.
        val providers = OpenVideoProvidersRegistration.providersForConfig(
            peertubeEnabled = true,
            archiveEnabled = true,
            peertubeBaseUrl = "http://127.0.0.1/unsafe",
        )
        assertEquals(listOf("peertube", "archive-org"), providers.map { it.descriptor.id })
    }

    @Test fun buildDiscoveryKeepsZeroSourceDefaultAndSupportsOpenProvidersOutOfTheBox() {
        assertTrue(BuildDiscovery.registry(demoEnabled = false, commonsEnabled = false).all().isEmpty())

        val open = OpenVideoProvidersRegistration.providersForConfig()
        val registry = BuildDiscovery.registry(
            demoEnabled = false,
            commonsEnabled = false,
            searxng = null,
            declarativeProviders = emptyList(),
            openProviders = open,
        )
        val ids = registry.all().map { it.descriptor.id }
        assertEquals(listOf(PeerTubeVideoSearchProvider.PROVIDER_ID, ArchiveOrgVideoSearchProvider.PROVIDER_ID), ids)

        // Demo mode remains strictly isolated from real open providers.
        if (BuildDiscovery.supportsDemo) {
            val demoRegistry = BuildDiscovery.registry(
                demoEnabled = true,
                commonsEnabled = false,
                openProviders = open,
            )
            assertEquals(listOf("local-demo"), demoRegistry.all().map { it.descriptor.id })
        }
    }

    @Test fun openSourcesResourcesArePairedHaveMatchingPlaceholdersAndAreWiredInGradle() {
        fun readStrings(locale: String): Map<String, String> {
            val factory = DocumentBuilderFactory.newInstance()
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
            val nodes = factory.newDocumentBuilder()
                .parse(File(appRoot, "src/main/res/$locale/discovery_open_sources.xml"))
                .getElementsByTagName("string")
            return (0 until nodes.length).associate { idx ->
                val node = nodes.item(idx)
                node.attributes.getNamedItem("name").nodeValue to node.textContent
            }.also { assertEquals(nodes.length, it.size) }
        }

        val en = readStrings("values")
        val zh = readStrings("values-zh-rCN")
        assertEquals(5, en.size)
        assertEquals(en.keys, zh.keys)
        val placeholder = Regex("%[0-9]+\\$[ds]")
        for (key in en.keys) {
            assertTrue(key, en.getValue(key).isNotBlank())
            assertTrue(key, zh.getValue(key).isNotBlank())
            assertFalse(key, en.getValue(key).any { it in '\u4e00'..'\u9fff' })
            assertEquals(
                key,
                placeholder.findAll(en.getValue(key)).map { it.value }.toList(),
                placeholder.findAll(zh.getValue(key)).map { it.value }.toList(),
            )
        }
        for (entry in OpenSourceCopy.entries) {
            assertEquals(entry.fallback, ResourceTextFixture.text(entry.resource, "values"))
            assertTrue(ResourceTextFixture.text(entry.resource, "values-zh-rCN").isNotBlank())
        }
        val buildText = File(appRoot, "build.gradle.kts").readText()
        assertTrue(buildText.contains("\"discovery_open_sources.xml\""))
        assertTrue(buildText.contains("\"src/main/kotlin/com/easysavevideo/app/discovery/OpenVideoProvidersRegistration.kt\""))
    }
}
