package com.easysavevideo.app.save.storage

import androidx.media3.transformer.ExportException
import com.easysavevideo.app.media.transform.*
import com.easysavevideo.app.save.conversion.OwnedWebmInputBinding
import com.easysavevideo.save.SaveError
import com.easysavevideo.save.SaveFailure
import org.junit.Assert.*
import org.junit.Test
import sun.misc.Unsafe
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** Real attempt failure-selection boundary checks for B2 (c1); no native codec execution. */
@androidx.annotation.OptIn(markerClass = [androidx.media3.common.util.UnstableApi::class])
class DirectFirstFailureProtectionTest {
    private val unsafe = Unsafe::class.java.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null) as Unsafe
    private fun allocateEngine() = unsafe.allocateInstance(TransformerEngine::class.java) as TransformerEngine

    private fun setField(target: Any, name: String, value: Any?) {
        target.javaClass.getDeclaredField(name).apply { isAccessible = true }.set(target, value)
    }

    private fun setPhase(attempt: OwnedDirectTranscodeAttempt, phaseName: String) {
        val field = attempt.javaClass.getDeclaredField("runPhase").apply { isAccessible = true }
        val target = field.type.enumConstants!!.single { (it as Enum<*>).name == phaseName }
        field.set(attempt, target)
    }

    private fun setupWorking(
        attempt: OwnedDirectTranscodeAttempt,
        engine: TransformerEngine,
        session: TransformerSession,
        binding: OwnedWebmInputBinding,
    ) {
        attempt.bindSession(binding, session)
        setField(attempt, "runEngine", engine)
        setField(attempt, "runSession", session)
        setField(attempt, "runPair", binding)
        setField(attempt, "runCallerThread", Thread.currentThread())
        setField(attempt, "runWorker", Thread.currentThread())
        setPhase(attempt, "WORKING")
    }

    private fun sessionFor(attempt: OwnedDirectTranscodeAttempt, limits: TransformerSessionLimits): TransformerSession =
        TransformerSession(limits, callerCheckpoint = {
            try {
                attempt.javaClass.getDeclaredMethod("runCheckpoint").apply { isAccessible = true }.invoke(attempt)
            } catch (e: java.lang.reflect.InvocationTargetException) {
                throw e.targetException
            }
        }, callerStopReason = { null }, cancelDispatcher = { cb -> cb(); true })

    @Test fun userCancellationDuringReadRecordsCancelledAndWinsNativeError() = OwnedTranscodeTestFixture().run { h, _ ->
        val attempt = h.prepare()
        val engine = allocateEngine()
        val binding = attempt.bindWebmInputOnce()
        val session = sessionFor(attempt, h.session().limits)
        setupWorking(attempt, engine, session, binding)
        try {
            h.f.io.before = { call ->
                if (call.operation == "pread") {
                    h.f.cancellation.cancel()
                    throw IOException("READ_INTERRUPTED_ON_CANCEL")
                }
            }
            val ex = assertThrows(SaveFailure::class.java) {
                attempt.borrowedWebmInput(binding).readAt(0, ByteArray(1), 0, 1)
            }
            assertEquals(SaveError.CANCELLED, ex.code)
            val first = attempt.directOriginalFailure(engine, session) as SaveFailure
            assertEquals(SaveError.CANCELLED, first.code)
            attempt.completeDirectNativeFailure(engine, session, ExportException.ERROR_CODE_ENCODING_FORMAT_UNSUPPORTED)
            val completionError = assertThrows(java.util.concurrent.ExecutionException::class.java) {
                session.completion.get(5, TimeUnit.SECONDS)
            }.cause as SaveFailure
            assertEquals(SaveError.CANCELLED, completionError.code)
        } finally {
            h.f.io.before = {}
            val closeFailure = assertThrows(SaveFailure::class.java) { attempt.close() }
            assertEquals(SaveError.RESOURCE_RELEASE_UNCONFIRMED, closeFailure.code)
        }
    }

    @Test fun deadlineExceededAtCheckpointRecordsDeadlineAndWinsNativeError() = OwnedTranscodeTestFixture().run { h, _ ->
        val attempt = h.prepare()
        val engine = allocateEngine()
        val binding = attempt.bindWebmInputOnce()
        val session = sessionFor(attempt, h.session().limits)
        setupWorking(attempt, engine, session, binding)
        try {
            h.f.now = h.f.context.deadlineEpochMillis
            val ex = assertThrows(SaveFailure::class.java) { session.checkpoint() }
            assertEquals(SaveError.DEADLINE_EXCEEDED, ex.code)
            val first = attempt.directOriginalFailure(engine, session) as SaveFailure
            assertEquals(SaveError.DEADLINE_EXCEEDED, first.code)
            attempt.completeDirectNativeFailure(engine, session, ExportException.ERROR_CODE_UNSPECIFIED)
            val completionError = assertThrows(java.util.concurrent.ExecutionException::class.java) {
                session.completion.get(5, TimeUnit.SECONDS)
            }.cause as SaveFailure
            assertEquals(SaveError.DEADLINE_EXCEEDED, completionError.code)
        } finally {
            attempt.close()
        }
    }

    @Test fun foreignLoaderThreadInterruptAtCheckpointAndReadNeverMasksMedia3Error() = OwnedTranscodeTestFixture().run { h, _ ->
        val attempt = h.prepare()
        val engine = allocateEngine()
        val binding = attempt.bindWebmInputOnce()
        val session = sessionFor(attempt, h.session().limits)
        setupWorking(attempt, engine, session, binding)
        try {
            // Checkpoint interrupt on a foreign Media3 loader thread (no user cancellation).
            val checkpointFailure = AtomicReference<Throwable?>()
            val tCheckpoint = Thread {
                Thread.currentThread().interrupt()
                try { session.checkpoint() } catch (t: Throwable) { checkpointFailure.set(t) }
                finally { Thread.interrupted() }
            }
            tCheckpoint.start(); tCheckpoint.join(5_000); assertFalse(tCheckpoint.isAlive)
            assertTrue(checkpointFailure.get() is SaveFailure && (checkpointFailure.get() as SaveFailure).code == SaveError.CANCELLED)
            assertNull(attempt.directOriginalFailure(engine, session))

            // Blocked read interrupted on a foreign Media3 loader thread (no user cancellation).
            h.f.io.before = { call ->
                if (call.operation == "pread") {
                    Thread.currentThread().interrupt()
                    throw IOException("LOADER_INTERRUPTED")
                }
            }
            val readFailure = AtomicReference<Throwable?>()
            val tRead = Thread {
                try { attempt.borrowedWebmInput(binding).readAt(0, ByteArray(1), 0, 1) }
                catch (t: Throwable) { readFailure.set(t) }
                finally { Thread.interrupted() }
            }
            tRead.start(); tRead.join(5_000); assertFalse(tRead.isAlive)
            assertTrue(readFailure.get() is SaveFailure && (readFailure.get() as SaveFailure).code == SaveError.CANCELLED)
            assertNull(attempt.directOriginalFailure(engine, session))

            // Original Media3 native error wins as terminal failure and never becomes success.
            attempt.completeDirectNativeFailure(engine, session, ExportException.ERROR_CODE_ENCODING_FORMAT_UNSUPPORTED)
            val completionError = assertThrows(java.util.concurrent.ExecutionException::class.java) {
                session.completion.get(5, TimeUnit.SECONDS)
            }.cause as TransformerFailure
            assertEquals(TransformerError.UNSUPPORTED_PROFILE, completionError.code)
        } finally {
            h.f.io.before = {}
            val closeFailure = assertThrows(SaveFailure::class.java) { attempt.close() }
            assertEquals(SaveError.RESOURCE_RELEASE_UNCONFIRMED, closeFailure.code)
        }
    }

    @Test fun stoppingSessionThreadInterruptOnWorkerNeverMasksMedia3Error() = OwnedTranscodeTestFixture().run { h, _ ->
        val attempt = h.prepare()
        val engine = allocateEngine()
        val binding = attempt.bindWebmInputOnce()
        val session = sessionFor(attempt, h.session().limits)
        setupWorking(attempt, engine, session, binding)
        try {
            session.postCancel()
            Thread.currentThread().interrupt()
            try {
                val ex = assertThrows(SaveFailure::class.java) { session.checkpoint() }
                assertEquals(SaveError.CANCELLED, ex.code)
            } finally {
                Thread.interrupted()
            }
            assertNull(attempt.directOriginalFailure(engine, session))
            attempt.completeDirectNativeFailure(engine, session, ExportException.ERROR_CODE_DECODING_FAILED)
            val completionError = assertThrows(java.util.concurrent.ExecutionException::class.java) {
                session.completion.get(5, TimeUnit.SECONDS)
            }.cause as TransformerFailure
            assertEquals(TransformerError.EXECUTION_FAILED, completionError.code)
        } finally {
            attempt.close()
        }
    }

    @Test fun teardownReadInterruptNeverPoisonsOutputVerification() = OwnedTranscodeTestFixture().run { h, _ ->
        val attempt = h.prepare()
        val engine = allocateEngine()
        val binding = attempt.bindWebmInputOnce()
        val session = sessionFor(attempt, h.session().limits)
        try {
            val outcome = runTransformerSession(session) {
                setupWorking(attempt, engine, session, binding)
                val target = attempt.ownedTarget(binding)
                setField(attempt, "runTarget", target)
                val writer = target.openEmptyWriter()
                session.retainWriter(target)

                // Foreign Media3 reader thread interrupted during ExoPlayer teardown (no user cancellation,
                // no storage IO error — local regular-file pread returns cleanly and live() observes interrupt).
                h.f.io.before = { call ->
                    if (call.operation == "pread") {
                        Thread.currentThread().interrupt()
                    }
                }
                val readFailure = AtomicReference<Throwable?>()
                val tRead = Thread {
                    try { attempt.borrowedWebmInput(binding).readAt(0, ByteArray(1), 0, 1) }
                    catch (t: Throwable) { readFailure.set(t) }
                    finally { Thread.interrupted() }
                }
                tRead.start(); tRead.join(5_000); assertFalse(tRead.isAlive)
                assertTrue(readFailure.get() is SaveFailure && (readFailure.get() as SaveFailure).code == SaveError.CANCELLED)
                assertNull(attempt.directOriginalFailure(engine, session))

                // Subsequent muxer finalization / target.verifyIdentity() on NATIVE thread must succeed without
                // throwing NormalizationRecovery or overwriting firstOriginalFailure with OUTPUT:NATIVE.
                val nativeFailure = AtomicReference<Throwable?>()
                val tNative = Thread {
                    try {
                        writer.beginFinalization()
                        target.verifyIdentity()
                        writer.close()
                    } catch (t: Throwable) {
                        nativeFailure.set(t)
                    }
                }
                session.nativeThreads.add(tNative)
                tNative.start(); tNative.join(5_000); assertFalse(tNative.isAlive)
                assertNull(nativeFailure.get())
                assertNull(attempt.directOriginalFailure(engine, session))

                attempt.completeDirectNativeFailure(engine, session, ExportException.ERROR_CODE_FAILED_RUNTIME_CHECK)
                val completionError = assertThrows(java.util.concurrent.ExecutionException::class.java) {
                    session.completion.get(5, TimeUnit.SECONDS)
                }.cause as TransformerFailure
                assertEquals(TransformerError.EXECUTION_FAILED, completionError.code)
                TransformerEngineFacts(0, 0, 0)
            }
            val failedOutcome = outcome as? TransformerOutcome.Failed
                ?: fail("Expected Failed(EXECUTION_FAILED) but got $outcome").let { error("unreachable") }
            assertEquals(TransformerRelease.CONFIRMED, failedOutcome.release)
            assertTrue(failedOutcome.primary is TransformerFailure)
            assertEquals(TransformerError.EXECUTION_FAILED, (failedOutcome.primary as TransformerFailure).code)
        } finally {
            h.f.io.before = {}
            attempt.close()
        }
    }
}
