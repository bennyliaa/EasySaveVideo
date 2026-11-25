package com.easysavevideo.app.browser

import com.easysavevideo.core.model.BrowserContextRef
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class TransientMediaProbeRegistryTest {
    private fun appFile(relative: String): String =
        listOf(File(relative), File("app/$relative")).first { it.isFile }.readText()

    @Test fun registryIsolatesContextCancelsIdempotentlyAndIsThreadSafeUnderConcurrentReads() {
        val registry = SystemBrowserHost.TransientMediaProbeRegistry()
        val ctxA = BrowserContextRef("tab-a", "sess-1")
        val ctxB = BrowserContextRef("tab-b", "sess-1")

        val cancelsA = AtomicInteger(0)
        val cancelsB = AtomicInteger(0)
        val handleA = registry.register(ctxA) { cancelsA.incrementAndGet() }
        val handleB = registry.register(ctxB) { cancelsB.incrementAndGet() }

        assertTrue(handleA.isLive())
        assertTrue(handleB.isLive())
        assertEquals(2, registry.activeCountForTest())

        // Tab-specific cancellation stops ctxA immediately without cancelling ctxB.
        val readerErrors = AtomicInteger(0)
        val stopSignal = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(4)
        try {
            val futures = (0 until 4).map {
                pool.submit {
                    try {
                        while (stopSignal.count > 0) {
                            handleA.isLive()
                            handleB.isLive()
                        }
                    } catch (_: Throwable) {
                        readerErrors.incrementAndGet()
                    }
                }
            }

            registry.cancel(ctxA)
            assertFalse(handleA.isLive())
            assertTrue(handleB.isLive())
            assertEquals(1, cancelsA.get())
            assertEquals(0, cancelsB.get())

            // Duplicate cancel on ctxA is idempotent; global cancel stops ctxB.
            registry.cancel(ctxA)
            assertEquals(1, cancelsA.get())
            registry.cancel(null)
            assertFalse(handleB.isLive())
            assertEquals(1, cancelsB.get())
            assertEquals(0, registry.activeCountForTest())

            stopSignal.countDown()
            futures.forEach { it.get(5, TimeUnit.SECONDS) }
        } finally {
            pool.shutdownNow()
        }
        assertEquals(0, readerErrors.get())

        // Completing without cancellation removes active tracking cleanly without invoking onCancel.
        val cancelsC = AtomicInteger(0)
        val handleC = registry.register(ctxA) { cancelsC.incrementAndGet() }
        assertEquals(1, registry.activeCountForTest())
        registry.unregister(handleC)
        assertEquals(0, registry.activeCountForTest())
        assertEquals(0, cancelsC.get())
    }

    @Test fun systemBrowserHostProbeHandlesUseAtomicStateOnlyAndCancelOnAllInvalidations() {
        val host = appFile("src/main/kotlin/com/easysavevideo/app/browser/SystemBrowserHost.kt")
        val regBody = host
            .substringAfter("internal fun registerTransientMediaProbe(")
            .substringBefore("internal fun saveInspectionPage(")

        assertFalse(regBody.substringAfter("val registered = transientMediaProbes.register").contains("entryLive("))
        assertFalse(regBody.substringAfter("val registered = transientMediaProbes.register").contains("isSelected("))
        assertFalse(regBody.substringAfter("val registered = transientMediaProbes.register").contains("state.selectedTab"))
        assertTrue(regBody.contains("isLive = { registered.isLive() }"))

        val requiredCallers = listOf(
            "internal fun enterPrivateMode(): Boolean" to "internal fun returnToOrdinaryMode(): Boolean",
            "internal fun returnToOrdinaryMode(): Boolean" to "internal fun exitPrivateSession()",
            "internal fun exitPrivateSession()" to "private fun blockPrivateExposure(",
            "private fun blockPrivateExposure(" to "internal fun mutePrivateCaptureAudio(",
            "private fun invalidateDocumentAuthority(entry: Entry)" to "internal fun captureSaveRequestContext(",
            "fun closeTab(id: String)" to "fun navigate(input: String)",
            "private fun loadOwned(" to "fun back(): Boolean",
            "fun pause()" to "fun hideFullscreen()",
            "private fun leaveCurrentTab(): Boolean" to "private fun interactionChanged()",
            "override fun close()" to "private fun completeClose()",
            "private fun completeClose()" to "internal fun settleOrdinaryAddressRequest(",
        )
        for ((start, end) in requiredCallers) {
            val section = host.substringAfter(start).substringBefore(end)
            assertTrue("Expected cancelTransientMediaProbes in $start", section.contains("cancelTransientMediaProbes("))
        }

        val runtime = appFile("src/main/kotlin/com/easysavevideo/app/save/AndroidSaveRuntime.kt")
        val inspectBody = runtime
            .substringAfter("fun inspectFromUserClick(browser: SystemBrowserHost)")
            .substringBefore("fun dismissSelection()")
        assertTrue(inspectBody.contains("activeProbeCancellation?.isCancelled == true"))
        assertTrue(inspectBody.contains("if (inspectionToken != inspectionGeneration) return@post"))
    }
}
