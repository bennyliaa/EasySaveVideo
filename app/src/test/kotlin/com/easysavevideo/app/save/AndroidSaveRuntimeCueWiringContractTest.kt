package com.easysavevideo.app.save

import java.io.File
import org.junit.Assert.*
import org.junit.Test

/** Wave 2 integration & closed-gate preservation source contracts. */
class AndroidSaveRuntimeCueWiringContractTest {
    private val appRoot = listOf(File("src"), File("app/src")).first { it.isDirectory }.absoluteFile.parentFile
    private val repoRoot = appRoot.parentFile
    private fun mainSource(path: String): String = File(appRoot, "src/main/kotlin/com/easysavevideo/app/$path").readText()

    @Test fun saveRuntimeCapturesDocumentScopedMediaCuesBeforeDetectorInvocation() {
        val runtime = mainSource("save/AndroidSaveRuntime.kt")
        val inspect = runtime.substringAfter("fun inspectFromUserClick(browser: SystemBrowserHost)")
            .substringBefore("fun dismissSelection()")
        val cueCall = "val cues = browser.observedMediaCues(captured.context, captured.epoch, captured.documentRevision)"
        val detectorCall = "detector.inspectFromUserClick(source, captured.context, captured.epoch, pageUrl, ::isCurrent, cues)"
        val cueIdx = inspect.indexOf(cueCall)
        val detectorIdx = inspect.indexOf(detectorCall)
        assertTrue("Missing observedMediaCues call", cueIdx >= 0)
        assertTrue("Missing detector.inspectFromUserClick call with cues", detectorIdx > cueIdx)
    }

    @Test fun discoveryControllerWiresOpenProvidersModeValidationLimitAndDualThumbnailCapability() {
        val controller = mainSource("discovery/AndroidDiscoveryController.kt")
        val init = controller.substringAfter("private fun initialize(").substringBefore("private fun fenceSourceConfiguration(")
        assertTrue(init.contains("openProviders = if (demo) emptyList() else OpenVideoProvidersRegistration.providers(appContext)"))
        assertTrue(init.contains("maxValidationsPerPage = maxValidationsForMode(settings.mode)"))

        val modeLimit = controller.substringAfter("fun maxValidationsForMode(").substringBefore("}")
        assertTrue(modeLimit.contains("DiscoveryMode.POWER_SAVING -> 4"))
        assertTrue(modeLimit.contains("DiscoveryMode.BALANCED -> 10"))
        assertTrue(modeLimit.contains("DiscoveryMode.AGGRESSIVE -> 20"))

        val viewport = controller.substringAfter("internal fun updateThumbnailViewport(")
            .substringBefore("private fun beginThumbnailIntent(")
        assertTrue(viewport.contains("CommonsSourceRegistration.thumbnailCapability("))
        assertTrue(viewport.contains("OpenVideoProvidersRegistration.thumbnailCapability("))
        assertTrue(viewport.contains("commonsAllowed || openAllowed"))
    }

    @Test fun closedGatesAndCommonsArtifactsRemainStrictlyUntouched() {
        val save = mainSource("save/AndroidSaveRuntime.kt")
        assertTrue(save.contains("movAdmissionEnabled = false"))
        assertTrue(save.contains("conversionExecutionEnabled = false"))

        val declarative = mainSource("discovery/DeclarativeProviderRegistration.kt")
        assertTrue(declarative.contains("const val INTERPRETER_ENABLED: Boolean = false"))

        val activity = mainSource("MainActivity.kt")
        assertTrue(activity.contains("privateWindowGuard.setPendingGates(setOf("))
        assertTrue(activity.contains("PrivateWindowPendingGate.RETAINED_INPUT_CONNECTION"))
        assertTrue(activity.contains("PrivateWindowPendingGate.NATIVE_PRESENTATIONS"))
        assertTrue(activity.contains("PrivateWindowPendingGate.ANDROID_DEVICE_VALIDATION"))

        val entitlements = File(repoRoot, "modules/core-domain/src/main/kotlin/com/easysavevideo/core/domain/EntitlementManager.kt").readText()
        assertTrue(entitlements.contains("Feature.VAULT -> emptySet()"))
        val vaultEntry = mainSource("vault/AndroidVaultRuntimeEntry.kt")
        assertTrue(vaultEntry.contains("const val ENABLED: Boolean = true"))
    }
}
