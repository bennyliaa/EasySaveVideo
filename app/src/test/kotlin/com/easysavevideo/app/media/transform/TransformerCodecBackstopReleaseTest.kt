package com.easysavevideo.app.media.transform

import android.media.MediaCodec
import android.view.Surface
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.decoder.DecoderInputBuffer
import androidx.media3.transformer.Codec
import com.easysavevideo.app.BuildConfig
import com.easysavevideo.app.save.storage.OwnedDirectTechnicalDiagnostics
import com.easysavevideo.app.save.storage.OwnedDirectTechnicalDiagnostics.Event
import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** Real TransformerSession backstop & wrapTrackedCodec concurrency checks; fake Codec, no native drivers. */
@androidx.annotation.OptIn(markerClass = [androidx.media3.common.util.UnstableApi::class])
class TransformerCodecBackstopReleaseTest {
    private class FakeCodec(
        private val codecName: String = "c2.android.aac.encoder",
        private val onRelease: () -> Unit = {},
    ) : Codec {
        val releases = AtomicInteger()
        private val format = Format.Builder().setSampleMimeType(MimeTypes.AUDIO_AAC)
            .setSampleRate(48_000).setChannelCount(2).build()
        override fun getConfigurationFormat(): Format = format
        override fun getName(): String = codecName
        override fun getInputSurface(): Surface = error("unused")
        override fun maybeDequeueInputBuffer(inputBuffer: DecoderInputBuffer): Boolean = false
        override fun queueInputBuffer(inputBuffer: DecoderInputBuffer) = Unit
        override fun signalEndOfInputStream() = Unit
        override fun getInputFormat(): Format = format
        override fun getOutputFormat(): Format? = format
        override fun getOutputBuffer(): ByteBuffer? = null
        override fun getOutputBufferInfo(): MediaCodec.BufferInfo? = null
        override fun releaseOutputBuffer(render: Boolean) = Unit
        override fun releaseOutputBuffer(renderPresentationTimeUs: Long) = Unit
        override fun isEnded(): Boolean = true
        override fun release() {
            releases.incrementAndGet()
            onRelease()
        }
    }

    private fun limits(releaseTimeoutMillis: Long = 2_000L) = TransformerSessionLimits(
        timeoutMillis = 30_000L, stallTimeoutMillis = 30_000L, releaseTimeoutMillis = releaseTimeoutMillis,
        maxInputOpens = 4, maxOpenInputs = 2, maxTransferredBytes = 1024L * 1024L,
        maxLoaders = 2, maxCodecs = 4, maxExecutors = 2,
    )

    private fun terminatedNativeThread(): Thread = Thread({}, "fake-media3-native").apply {
        start()
        join(5_000)
        assertFalse(isAlive)
    }

    private fun runSession(
        releaseTimeoutMillis: Long = 2_000L,
        cancelDispatcher: ((() -> Unit) -> Boolean) = { cb -> cb(); true },
        work: (TransformerSession) -> Unit,
    ): Pair<TransformerOutcome<Unit>, TransformerSession> {
        val owner = TransformerLaneOwner()
        val session = TransformerSession(limits(releaseTimeoutMillis), callerCheckpoint = {}, callerStopReason = { null },
            cancelDispatcher = cancelDispatcher)
        return try {
            executeTransformerSession(owner, session) {
                TransformerSilentDiagnostics.begin(session)
                session.hasTransformer = true
                work(session)
            } to session
        } finally {
            owner.lane.shutdownNow()
            assertTrue(owner.lane.awaitTermination(5, TimeUnit.SECONDS))
        }
    }

    @Test fun orphanCodecWithAllPreconditionsMetIsReleasedOnceAndConfirmed() {
        val orphan = FakeCodec()
        val nativeReleased = FakeCodec("c2.android.opus.decoder")
        val key = if (BuildConfig.DEBUG) OwnedDirectTechnicalDiagnostics.begin() else null
        try {
            val (outcome, session) = runSession { s ->
                s.nativeThreads.add(terminatedNativeThread())
                s.codecsCreated.set(2)
                val trackedReleased = wrapTrackedCodec(nativeReleased, s, OwnedDirectTechnicalDiagnostics.CodecRole.AUDIO_DECODER, "c2.android.opus.decoder")
                wrapTrackedCodec(orphan, s, OwnedDirectTechnicalDiagnostics.CodecRole.AUDIO_ENCODER, "c2.android.aac.encoder")
                trackedReleased.release()
                throw TransformerFailure(TransformerError.EXECUTION_FAILED)
            }
            val failed = outcome as TransformerOutcome.Failed
            assertEquals(TransformerRelease.CONFIRMED, failed.release)
            assertEquals(1, nativeReleased.releases.get())
            assertEquals(1, orphan.releases.get())
            assertEquals(2, session.codecsReleased.get())
            assertTrue(session.releaseAcknowledged())
        } finally {
            if (key != null) {
                val events = OwnedDirectTechnicalDiagnostics.end(key).events
                val backstop = events.single { it.event == Event.CODEC_BACKSTOP_RELEASE }
                assertEquals("attempted:1:succeeded:1", backstop.detail)
            }
        }
    }

    @Test fun orphanCodecNeverBackstopsWhenCancelHasNotReturned() {
        val orphan = FakeCodec()
        val key = if (BuildConfig.DEBUG) OwnedDirectTechnicalDiagnostics.begin() else null
        try {
            val (outcome, session) = runSession(
                releaseTimeoutMillis = 80L,
                cancelDispatcher = { _ -> true }, // cancel callback never invokes cancelReturned.complete(true)
            ) { s ->
                s.nativeThreads.add(terminatedNativeThread())
                s.codecsCreated.set(1)
                wrapTrackedCodec(orphan, s, OwnedDirectTechnicalDiagnostics.CodecRole.AUDIO_ENCODER, "c2.android.aac.encoder")
            }
            val failed = outcome as TransformerOutcome.Failed
            assertEquals(TransformerRelease.UNCONFIRMED, failed.release)
            assertEquals(0, orphan.releases.get())
            assertEquals(0, session.codecsReleased.get())
            assertFalse(session.releaseAcknowledged())
        } finally {
            if (key != null) {
                val events = OwnedDirectTechnicalDiagnostics.end(key).events
                assertFalse(events.any { it.event == Event.CODEC_BACKSTOP_RELEASE })
            }
        }
    }

    @Test fun orphanCodecNeverBackstopsWithoutRegisteredTerminatedNativeThreads() {
        val orphanNoThread = FakeCodec()
        val (outcomeNoThread, _) = runSession(releaseTimeoutMillis = 80L) { s ->
            s.codecsCreated.set(1)
            wrapTrackedCodec(orphanNoThread, s, OwnedDirectTechnicalDiagnostics.CodecRole.AUDIO_ENCODER)
        }
        assertEquals(TransformerRelease.UNCONFIRMED, (outcomeNoThread as TransformerOutcome.Failed).release)
        assertEquals(0, orphanNoThread.releases.get())

        val releaseThread = CountDownLatch(1)
        val liveThread = Thread({ releaseThread.await(5, TimeUnit.SECONDS) }, "alive-native-thread").apply {
            isDaemon = true; start()
        }
        try {
            val orphanAlive = FakeCodec()
            val (outcomeAlive, _) = runSession(releaseTimeoutMillis = 80L) { s ->
                s.nativeThreads.add(liveThread)
                s.codecsCreated.set(1)
                wrapTrackedCodec(orphanAlive, s, OwnedDirectTechnicalDiagnostics.CodecRole.AUDIO_ENCODER)
            }
            assertEquals(TransformerRelease.UNCONFIRMED, (outcomeAlive as TransformerOutcome.Failed).release)
            assertEquals(0, orphanAlive.releases.get())
        } finally {
            releaseThread.countDown()
            liveThread.join(5_000)
        }
    }

    @Test fun throwingBackstopReleaseMarksCleanupFailedAndStaysUnconfirmed() {
        val failingOrphan = FakeCodec { throw IllegalStateException("native-release-error") }
        val key = if (BuildConfig.DEBUG) OwnedDirectTechnicalDiagnostics.begin() else null
        try {
            val (outcome, session) = runSession(releaseTimeoutMillis = 80L) { s ->
                s.nativeThreads.add(terminatedNativeThread())
                s.codecsCreated.set(1)
                wrapTrackedCodec(failingOrphan, s, OwnedDirectTechnicalDiagnostics.CodecRole.AUDIO_ENCODER, "c2.android.aac.encoder")
            }
            val failed = outcome as TransformerOutcome.Failed
            assertEquals(TransformerRelease.UNCONFIRMED, failed.release)
            assertEquals(1, failingOrphan.releases.get())
            assertTrue(session.cleanupFailed())
            assertEquals(0, session.codecsReleased.get())
            assertFalse(session.releaseAcknowledged())
        } finally {
            if (key != null) {
                val events = OwnedDirectTechnicalDiagnostics.end(key).events
                val backstop = events.single { it.event == Event.CODEC_BACKSTOP_RELEASE }
                assertEquals("attempted:1:succeeded:0", backstop.detail)
            }
        }
    }

    @Test fun alreadyReleasedCodecDoesNotTriggerBackstopOrDoubleRelease() {
        val codec = FakeCodec()
        val key = if (BuildConfig.DEBUG) OwnedDirectTechnicalDiagnostics.begin() else null
        try {
            val (outcome, session) = runSession { s ->
                s.nativeThreads.add(terminatedNativeThread())
                s.codecsCreated.set(1)
                val tracked = wrapTrackedCodec(codec, s, OwnedDirectTechnicalDiagnostics.CodecRole.AUDIO_ENCODER, "c2.android.aac.encoder")
                tracked.release()
            }
            assertTrue(outcome is TransformerOutcome.Completed)
            assertEquals(1, codec.releases.get())
            assertEquals(1, session.codecsReleased.get())
            assertTrue(session.releaseAcknowledged())
        } finally {
            if (key != null) {
                val events = OwnedDirectTechnicalDiagnostics.end(key).events
                assertFalse(events.any { it.event == Event.CODEC_BACKSTOP_RELEASE })
            }
        }
    }

    @Test fun concurrentTrackedReleaseCallsInvokeUnderlyingCodecReleaseAtMostOnce() {
        val entered = CountDownLatch(1)
        val allowFinish = CountDownLatch(1)
        val session = TransformerSession(limits(), callerCheckpoint = {}, callerStopReason = { null })
        TransformerSilentDiagnostics.begin(session)
        session.hasTransformer = true
        session.codecsCreated.set(1)
        val underlying = FakeCodec {
            entered.countDown()
            assertTrue(allowFinish.await(5, TimeUnit.SECONDS))
        }
        val tracked = wrapTrackedCodec(underlying, session, OwnedDirectTechnicalDiagnostics.CodecRole.AUDIO_ENCODER)
        val startSecond = CountDownLatch(1)
        val t1Error = AtomicBoolean(false)
        val t2Error = AtomicBoolean(false)
        val t1 = Thread {
            try { tracked.release() } catch (_: Throwable) { t1Error.set(true) }
        }
        val t2 = Thread {
            assertTrue(startSecond.await(5, TimeUnit.SECONDS))
            try { tracked.release() } catch (_: Throwable) { t2Error.set(true) }
        }
        t1.start(); t2.start()
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        startSecond.countDown()
        t2.join(5_000)
        assertFalse(t2.isAlive)
        assertEquals(1, underlying.releases.get())
        allowFinish.countDown()
        t1.join(5_000)
        assertFalse(t1.isAlive)
        assertFalse(t1Error.get()); assertFalse(t2Error.get())
        assertEquals(1, underlying.releases.get())
        assertEquals(1, session.codecsReleased.get())
    }
}
