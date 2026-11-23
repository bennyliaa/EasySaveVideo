package com.easysavevideo.app.media.transform

import com.easysavevideo.app.BuildConfig
import com.easysavevideo.app.save.storage.OwnedDirectTechnicalDiagnostics
import com.easysavevideo.app.save.storage.OwnedDirectTechnicalDiagnostics.Event as E
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Manager 2026-11-07: the B2 diagnostic events observe only. The real shared runner gives the same outcome,
 * primary, release, fence state and cleanup calls with and without an active capture, and the capture is bounded.
 */
class TransformerDiagnosticsNeutralityTest {
    private class Session(private val confirmed: Boolean, private val contentFailure: Boolean,
        private val cleanupFailure: Boolean) : TransformerSessionControl {
        override val releaseTimeoutMillis: Long = 2_000
        val finishes = AtomicInteger()
        private val closeFailed = AtomicBoolean(false)
        private val content = AtomicBoolean(false)
        private val acknowledged = AtomicBoolean(false)
        override fun enterWorker(entry: TransformerWorkerEntry) { entry.requireActive(this) }
        override fun checkpoint() = Unit
        override fun abandon() = Unit
        override fun endDiagnostics() = Unit
        override fun finish(): Boolean {
            finishes.incrementAndGet(); content.set(contentFailure)
            if (cleanupFailure) closeFailed.set(true)
            acknowledged.set(confirmed); return confirmed
        }
        override fun recordCleanupFailure() { closeFailed.set(true) }
        override fun cleanupFailed(): Boolean = closeFailed.get()
        override fun contentFailed(): Boolean = content.get()
        override fun releaseAcknowledged(): Boolean = acknowledged.get()
    }

    private data class Observed(val kind: String, val primary: String?, val release: TransformerRelease?,
        val occupied: Boolean, val restart: Boolean, val finishes: Int)

    private fun run(confirmed: Boolean, contentFailure: Boolean, cleanupFailure: Boolean, work: () -> String): Observed {
        val owner = TransformerLaneOwner()
        try {
            val session = Session(confirmed, contentFailure, cleanupFailure)
            val outcome = executeTransformerSession(owner, session, work)
            return when (outcome) {
                is TransformerOutcome.Completed -> Observed("COMPLETED:${outcome.value}", null, null,
                    owner.fence.occupied, owner.fence.requiresRestart, session.finishes.get())
                is TransformerOutcome.Failed -> Observed("FAILED", outcome.primary.javaClass.simpleName +
                    ((outcome.primary as? TransformerFailure)?.code?.name ?: ""), outcome.release,
                    owner.fence.occupied, owner.fence.requiresRestart, session.finishes.get())
            }
        } finally { owner.lane.shutdownNow(); owner.lane.awaitTermination(5, TimeUnit.SECONDS) }
    }

    private val scenarios: List<Pair<String, () -> Observed>> = listOf(
        "success" to { run(true, false, false) { "value" } },
        "work failure, confirmed" to { run(true, false, false) { throw IllegalStateException("technical") } },
        "work failure, unconfirmed" to { run(false, false, false) { throw IllegalStateException("technical") } },
        "success, release unconfirmed" to { run(false, false, false) { "value" } },
        "content failure at finish" to { run(true, true, false) { "value" } },
        "cleanup failure at finish" to { run(true, false, true) { "value" } },
    )

    @Test fun runnerOutcomesAreIdenticalWithAndWithoutAnActiveCapture() {
        for ((name, scenario) in scenarios) {
            val without = scenario()
            val with = if (BuildConfig.DEBUG) {
                val key = OwnedDirectTechnicalDiagnostics.begin()
                try { scenario() } finally {
                    val events = OwnedDirectTechnicalDiagnostics.end(key).events.map { it.event }
                    assertTrue(name, events.any { it == E.WORKER_FINISH_RELEASED || it == E.WORKER_FINISH_NOT_RELEASED })
                }
            } else scenario()
            assertEquals(name, without, with)
        }
    }

    @Test fun finishEventsMirrorTheExistingDecisionInputs() {
        assumeTrue(BuildConfig.DEBUG)
        fun events(confirmed: Boolean, cleanupFailure: Boolean): List<E> {
            val key = OwnedDirectTechnicalDiagnostics.begin()
            try { run(confirmed, false, cleanupFailure) { "value" } }
            catch (failure: Throwable) { OwnedDirectTechnicalDiagnostics.end(key); throw failure }
            return OwnedDirectTechnicalDiagnostics.end(key).events.map { it.event }
        }
        assertEquals(listOf(E.WORKER_FINISH_RELEASED), events(true, false))
        assertEquals(listOf(E.WORKER_FINISH_NOT_RELEASED), events(false, false))
        assertEquals(listOf(E.WORKER_FINISH_RELEASED, E.WORKER_CLEANUP_FAILED), events(true, true))
    }

    @Test fun eventsAreBoundedTokensWithoutMessages() {
        assumeTrue(BuildConfig.DEBUG)
        // No capture: a no-op that never throws.
        OwnedDirectTechnicalDiagnostics.activeEvent(E.CODEC_CREATED, codecName = "c2.android.opus.decoder")
        val key = OwnedDirectTechnicalDiagnostics.begin()
        try {
            OwnedDirectTechnicalDiagnostics.event("foreign-operation", E.TRANSFORMER_FAILED)
            OwnedDirectTechnicalDiagnostics.activeEvent(E.CODEC_CREATE_FAILED, OwnedDirectTechnicalDiagnostics.CodecRole.AUDIO_ENCODER,
                "c2.android.aac.encoder", IllegalStateException("https://example.invalid/secret title"), "320x240")
            OwnedDirectTechnicalDiagnostics.event(key, E.TRANSFORMER_FAILED, failure = TransformerFailure(TransformerError.EXECUTION_FAILED))
            OwnedDirectTechnicalDiagnostics.activeEvent(E.CODEC_CREATED, codecName = "bad name/with path", detail = "a".repeat(65))
            repeat(40) { OwnedDirectTechnicalDiagnostics.activeEvent(E.CODEC_RELEASED) }
        } catch (failure: Throwable) { OwnedDirectTechnicalDiagnostics.end(key); throw failure }
        val snapshot = OwnedDirectTechnicalDiagnostics.end(key)
        assertEquals(OwnedDirectTechnicalDiagnostics.MAX_EVENTS, snapshot.events.size)
        assertEquals(3 + 40 - OwnedDirectTechnicalDiagnostics.MAX_EVENTS, snapshot.droppedEvents)
        val first = snapshot.events[0]
        assertEquals(E.CODEC_CREATE_FAILED, first.event)
        assertEquals("c2.android.aac.encoder", first.codecName)
        assertEquals("IllegalStateException", first.failure) // class name only, never the message
        assertEquals("320x240", first.detail)
        assertEquals("TransformerFailure:EXECUTION_FAILED", snapshot.events[1].failure)
        assertNull(snapshot.events[2].codecName) // a name with '/' or spaces is dropped, never shown
        assertEquals("a".repeat(64), snapshot.events[2].detail) // truncated to the 64-character bound
        assertFalse(snapshot.toString().contains("secret") || snapshot.toString().contains("example.invalid"))
    }

    @Test fun diagnosticsStayDebugOnlyAndOutsideEveryDecision() {
        val app = listOf(File("src"), File("app/src")).first { it.isDirectory }
        val diagnostics = File(app, "main/kotlin/com/easysavevideo/app/save/storage/OwnedDirectTechnicalDiagnostics.kt").readText()
        assertTrue(diagnostics.substringAfter("private fun append(").contains("if (!BuildConfig.DEBUG) return"))
        assertEquals(listOf("PREFLIGHT_STARTED", "CANDIDATE_ADMITTED", "SOURCE_EOS_OBSERVED", "RESOURCES_RELEASED", "SEALED",
            "UNVERIFIED_MAPPING_REJECTED"), OwnedDirectTechnicalDiagnostics.Stage.entries.map { it.name })
        for (path in listOf("media/transform/TransformerSessionExecution.kt", "media/transform/TransformerNativeFactories.kt",
            "media/transform/TransformerSession.kt", "save/storage/OwnedDirectTranscodeAttempt.kt")) {
            val source = File(app, "main/kotlin/com/easysavevideo/app/$path").readText()
            // Every call is a statement: no value of the diagnostics object is read back by production code.
            for (line in source.lines().filter { "OwnedDirectTechnicalDiagnostics." in it && ("event(" in it || "activeEvent(" in it) }) {
                val code = line.trim()
                assertTrue("$path: $code", code.startsWith("OwnedDirectTechnicalDiagnostics.") ||
                    code.startsWith("if (session.cleanupFailed()) OwnedDirectTechnicalDiagnostics.") ||
                    code.startsWith("OwnedDirectTechnicalDiagnostics.event(context.operationId, if ("))
            }
        }
    }
}
