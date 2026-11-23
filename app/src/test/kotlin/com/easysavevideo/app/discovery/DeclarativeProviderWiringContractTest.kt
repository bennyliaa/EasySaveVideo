package com.easysavevideo.app.discovery

import com.easysavevideo.app.vault.AndroidVaultRuntimeEntry
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.*
import org.junit.Test

/** Structural and gate contracts for Gap Review B4 (signed declarative Provider wiring). */
class DeclarativeProviderWiringContractTest {
    private val appRoot = listOf(File("src"), File("app/src")).first { it.isDirectory }.parentFile
    private fun mainSource(path: String): String = File(appRoot, "src/main/kotlin/com/easysavevideo/app/$path").readText()
    private fun debugSource(path: String): String = File(appRoot, "src/debug/kotlin/com/easysavevideo/app/$path").readText()
    private fun releaseSource(path: String): String = File(appRoot, "src/release/kotlin/com/easysavevideo/app/$path").readText()

    @Test fun interpreterGateIsDefaultClosedAndProductionSpecsAndRootsStayEmpty() {
        val reg = mainSource("discovery/DeclarativeProviderRegistration.kt")
        assertTrue(reg.contains("const val INTERPRETER_ENABLED: Boolean = false"))
        assertTrue(reg.contains("private val productionSpecs: List<DeclarativeProviderSpec> = emptyList()"))
        assertFalse(DeclarativeProviderRegistration.INTERPRETER_ENABLED)
        assertFalse(DeclarativeProviderRegistration.configured)
        assertFalse(AndroidVaultRuntimeEntry.ENABLED)
        for (forbidden in listOf("System.getProperty", "SharedPreferences", "BEGIN CERTIFICATE", "RSA PRIVATE KEY", "generatePrivate", "Log.")) {
            assertFalse(forbidden, reg.contains(forbidden))
        }
    }

    @Test fun releaseAndDebugDiscoveryWireDeclarativeProvidersAndPreserveAuthority() {
        val debugDiscovery = debugSource("discovery/BuildDiscovery.kt")
        val releaseDiscovery = releaseSource("discovery/BuildDiscovery.kt")
        for (source in listOf(debugDiscovery, releaseDiscovery)) {
            assertTrue(source.contains("declarativeProviders: List<VideoSearchProvider> = DeclarativeProviderRegistration.providers()"))
            assertTrue(source.contains("+ declarativeProviders"))
        }
        val searxng = mainSource("discovery/SearxngSourceRegistration.kt")
        assertTrue(searxng.contains("if (provider.requiresAuthority) provider"))
        val filter = mainSource("discovery/DiscoveryFilterPresentationPolicy.kt")
        assertTrue(filter.contains("declarativeChoices: List<DiscoverySourceChoice> = DeclarativeProviderRegistration.sourceChoices(descriptors)"))
        assertTrue(filter.contains("descriptor.version != \"unavailable\" && descriptor.id in declarativeById"))
    }

    @Test fun controllerTracksDeclarativeRevisionsAndLifecycleCleanly() {
        val controller = mainSource("discovery/AndroidDiscoveryController.kt")
        assertTrue(controller.contains("val declarativeSourceRevision: Long = -1L"))
        assertTrue(controller.contains("DeclarativeProviderRegistration.subscribeChanges"))
        assertTrue(controller.contains("DeclarativeProviderRegistration.initialize(appContext)"))
        assertTrue(controller.contains("state.declarativeSourceRevision != DeclarativeProviderRegistration.managementRevision"))
        assertTrue(controller.contains("declarativeSourceRevision = declarativeManagementRevision"))
        assertTrue(controller.contains("declarativeChangeSubscription.close()"))
    }

    @Test fun phoneSourcesScreenDisplaysReadOnlyDeclarativeStatusWithoutTouchingTabletBranch() {
        val screen = mainSource("ui/ProviderManagementScreen.kt")
        assertTrue(screen.contains("declarativeStatus: DeclarativeProviderHostStatus = DeclarativeProviderRegistration.status()"))
        val wideBranch = screen.substringAfter("if (wide) {").substringBefore("} else {")
        val phoneBranch = screen.substringAfter("} else {").substringBefore("confirmation?.let")
        assertFalse(wideBranch.contains("DeclarativeProviderSection"))
        assertTrue(phoneBranch.contains("DeclarativeProviderSection(declarativeStatus)"))
        val section = screen.substringAfter("@Composable\nprivate fun DeclarativeProviderSection(")
            .substringBefore("@Composable\nprivate fun ProviderSection(")
        assertTrue(section.contains("DeclarativeProviderPresentationPolicy.present(status)"))
        assertTrue(section.contains("ProviderSection("))
        for (forbidden in listOf("EsvButton(", "Switch(", "Checkbox(", "INTERPRETER_ENABLED =")) {
            assertFalse(forbidden, section.contains(forbidden))
        }
        val activity = mainSource("MainActivity.kt")
        assertTrue(activity.contains("declarativeStatus = DeclarativeProviderRegistration.status()"))
    }

    @Test fun pairedResourcesMatchKeysAndPlaceholdersAndAreRegisteredInGradle() {
        fun strings(locale: String): Map<String, String> {
            val factory = DocumentBuilderFactory.newInstance()
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
            val nodes = factory.newDocumentBuilder()
                .parse(File(appRoot, "src/main/res/$locale/declarative_provider.xml"))
                .getElementsByTagName("string")
            val map = linkedMapOf<String, String>()
            for (i in 0 until nodes.length) {
                val item = nodes.item(i)
                assertNull(map.put(item.attributes.getNamedItem("name").nodeValue, item.textContent))
            }
            return map
        }
        val en = strings("values")
        val zh = strings("values-zh-rCN")
        assertEquals(11, en.size)
        assertEquals(en.keys, zh.keys)
        val placeholder = Regex("%[0-9]+\\$[dsf]")
        en.keys.forEach { key ->
            assertEquals(key, placeholder.findAll(en.getValue(key)).map { it.value }.toList(),
                placeholder.findAll(zh.getValue(key)).map { it.value }.toList())
        }

        val build = File(appRoot, "build.gradle.kts").readText()
        assertTrue(build.contains("\"declarative_provider.xml\""))
        for (path in listOf(
            "src/main/kotlin/com/easysavevideo/app/discovery/DeclarativeProviderRegistration.kt",
            "src/main/kotlin/com/easysavevideo/app/discovery/DeclarativeProviderPresentation.kt",
            "src/main/kotlin/com/easysavevideo/app/discovery/SearxngSourceRegistration.kt",
            "src/debug/kotlin/com/easysavevideo/app/discovery/BuildDiscovery.kt",
            "src/release/kotlin/com/easysavevideo/app/discovery/BuildDiscovery.kt",
        )) {
            assertTrue(path, build.contains("\"$path\""))
        }
    }
}
