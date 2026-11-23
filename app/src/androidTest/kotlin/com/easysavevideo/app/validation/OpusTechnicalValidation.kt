package com.easysavevideo.app.validation

import android.app.Instrumentation
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.content.pm.ApplicationInfo
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import android.os.Build
import android.os.Bundle
import com.easysavevideo.app.BuildConfig
import com.easysavevideo.app.media.transform.TransformerOpusHeadMapping
import com.easysavevideo.app.media.verification.AndroidAvcAacOutputInspection
import com.easysavevideo.app.media.verification.AvcAacVerificationFailure
import com.easysavevideo.app.save.AndroidDirectExecutionBridge
import com.easysavevideo.app.save.AndroidLocalMp4Verifier
import com.easysavevideo.app.save.storage.AndroidSaveStorage
import com.easysavevideo.app.save.storage.OwnedDirectTechnicalDiagnostics
import com.easysavevideo.core.model.*
import com.easysavevideo.library.thumbnail.ThumbnailNativeResourceGate
import com.easysavevideo.save.*
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.UUID

/** Debug-only original-asset technical run. No playback/proof/publication acceptance is issued. */
internal object OpusTechnicalValidation {
    // Passive strong references only: no new owner, release action or authority.
    private data class RetainedCase(val storage: AndroidSaveStorage, val admission: SaveExecutionAdmission,
        val claim: SaveExecutionAdmission.Claim?, val nativeGate: ThumbnailNativeResourceGate, val batchOwner: Any,
        val batch: ThumbnailNativeResourceGate.Ownership?, val bridge: AndroidDirectExecutionBridge?,
        val components: AndroidSaveStorage.ControlledComponents?, val coordinator: SaveCoordinator?)
    private var unclosedCase: RetainedCase? = null

    /** Selectable per-process samples: the three owned fixtures and the generated synthetic sample. */
    val CASES = setOf("aligned_1s", "nonaligned_1007ms", "short_audio_600ms", "synthetic")

    fun run(instrumentation: Instrumentation, only: String? = null) {
        require(only == null || only in CASES)
        val report = JSONObject().put("scope", "original Opus technical pipeline only")
            .put("selected_case", only ?: "ALL")
            .put("head_marker_acceptance", "NOT_OBSERVED").put("independent_aac_mapping", "NOT_OBSERVED")
            .put("public_conversion_enabled", false).put("native_codec_identities", "NOT_OBSERVED")
            .put("avc_encoders", OpusPlatformMeasurement.avcEncoderCapabilities())
            .put("raw_N_and_D", "NOT_OBSERVED").put("sdk", Build.VERSION.SDK_INT)
            .put("build_fingerprint", Build.FINGERPRINT).put("abis", JSONArray(Build.SUPPORTED_ABIS.toList()))
        val rows = JSONArray(); val failures = JSONArray()
        var outputRoot: File? = null
        try {
            check(BuildConfig.DEBUG && Build.VERSION.SDK_INT >= 31 && unclosedCase == null)
            val root = File(instrumentation.targetContext.cacheDir, "esv-opus-technical-${UUID.randomUUID()}")
            check(root.mkdir()); outputRoot = root
            val cases = JSONObject(instrumentation.context.assets.open("opus-technical/fixtures.json")
                .bufferedReader().use { it.readText() }).getJSONArray("cases")
            check(cases.length() == 3)
            val expectedIds = listOf("aligned_1s", "nonaligned_1007ms", "short_audio_600ms")
            for (index in 0 until cases.length()) {
                val fixture = cases.getJSONObject(index)
                check(fixture.getString("id") == expectedIds[index])
                val bytes = instrumentation.context.assets.open("opus-technical/${expectedIds[index]}.webm").use { it.readBytes() }
                check(bytes.size in 1..2 * 1024 * 1024 && bytes.size == fixture.getInt("bytes"))
                check(sha256(bytes) == fixture.getString("sha256"))
                if (only != null && only != expectedIds[index]) continue
                val caseRoot = File(root, expectedIds[index]); check(caseRoot.mkdir())
                val row = runCase(IsolatedOpusContext(instrumentation.targetContext, caseRoot), fixture, bytes)
                // B2 measurement: independent platform decode of the same owned bytes (observation only).
                row.put("platform_decode", platformDecode(caseRoot, expectedIds[index], bytes, fixture))
                rows.put(row)
                if (!row.optBoolean("expected_technical_result")) failures.put(expectedIds[index])
                instrumentation.sendStatus(0, Bundle().apply {
                    putString("stream", "Opus technical ${expectedIds[index]}: ${row.optString("terminal_error")}\n")
                })
                if (unclosedCase != null || !row.optBoolean("claim_released")) {
                    failures.put("RESOURCE_RELEASE_UNCONFIRMED"); break
                }
            }
            // B2 measurement: one owned synthetic stereo sample generated in the app-private run root.
            if (only == null || only == "synthetic") report.put("synthetic", syntheticCase(instrumentation, root))
        } catch (failure: Throwable) {
            failures.put("HARNESS_${failure.javaClass.simpleName}")
        }
        report.put("cases", rows).put("failures", failures).put("native_mapping_accepted", false)
        try { outputRoot?.let { File(it, "report.json").writeText(report.toString(2)) } }
        catch (_: Throwable) { failures.put("REPORT_WRITE_FAILED") }
        instrumentation.finish(if (failures.length() == 0) -1 else 0, Bundle().apply {
            putString("stream", "Opus technical report: ${report}\n")
        })
    }

    private fun runCase(context: IsolatedOpusContext, fixture: JSONObject, bytes: ByteArray): JSONObject {
        val id = fixture.getString("id")
        var operationId = ""
        val taskId = "opus-${UUID.randomUUID()}"
        val row = JSONObject().put("id", id).put("sha256", sha256(bytes))
            .put("reference_pcm_sha256", fixture.getString("reference_pcm_sha256"))
            .put("known_source_frames", fixture.getLong("known_source_frames"))
        val clock = EpochClock { System.currentTimeMillis() }
        val limits = SaveLimits(64L * 1024 * 1024, 64L * 1024 * 1024)
        val storage = AndroidSaveStorage(context)
        val nativeGate = ThumbnailNativeResourceGate()
        val batchOwner = Any()
        var batch: ThumbnailNativeResourceGate.Ownership? = null
        // B2 release probe (manager 2026-11-07): harness-side stage names, error codes and code locations only;
        // no message, path or content. Production code is observed through its existing ports, never changed.
        val probe = ReleaseProbe()
        val admission = SaveExecutionAdmission(maxArtifactBytes = limits.maxArtifactBytes,
            resourcesUnreleased = { storage.normalizationReleaseUnconfirmed().also { probe.unreleased("admission", it) } },
            onFirstDirect = { nativeGate.claim(batchOwner).also { probe.mark("native_claim_${it}"); if (it) batch = nativeGate.ownership(batchOwner) } },
            onLastDirectReleased = { probe.mark("native_released"); nativeGate.released(batchOwner); batch = null })
        var claim: SaveExecutionAdmission.Claim? = null
        var retainedBridge: AndroidDirectExecutionBridge? = null
        var retainedComponents: AndroidSaveStorage.ControlledComponents? = null
        var retainedCoordinator: SaveCoordinator? = null
        var captureStarted = false
        var result: SaveRecord? = null
        try {
            val gate = DirectLocalProcessingGate(clock) { storage.normalizationReleaseUnconfirmed().also { probe.unreleased("gate", it) } }
            val bridge = AndroidDirectExecutionBridge(admission, gate) { batch }.also { retainedBridge = it }
            val components = storage.controlledDirectComponents(gate, bridge, clock, limits).also { retainedComponents = it }
            val transfer = object : DirectTransferPort {
                override fun transfer(resource: SelectedMediaResource, artifact: StagingArtifact,
                    checkpoint: DownloadCheckpoint?, context: OperationContext, limits: SaveLimits,
                    progress: TransferProgress): TransferResult {
                    check(checkpoint == null && context.stopReason(clock.nowMillis()) == null)
                    storage.openStaging(artifact, false).use { output -> output.write(bytes); output.fd.sync() }
                    storage.syncStaging(artifact)
                    check(storage.stagingLength(artifact) == bytes.size.toLong())
                    progress.onBytes(bytes.size.toLong())
                    // Exact local fixture bytes; no network request is performed.
                    return TransferResult(artifact.artifactId, bytes.size.toLong(), "application/octet-stream", bytes.size.toLong())
                }
            }
            val verifyTrace = JSONObject()
            fun traceFrames(failure: Throwable) = JSONArray(
                failure.stackTrace.take(6).map { "${it.className.substringAfterLast('.')}.${it.methodName}:${it.lineNumber}" },
            )
            val baseVerifier = AndroidLocalMp4Verifier(storage::verificationFile, 30_000L, components.normalizedOwner, null) { read, resources, expected, checkpoint ->
                verifyTrace.put("native_body_entered", true)
                    .put("expected_duration_us", expected.durationUs)
                    .put("expected_video_frames", expected.videoFrameCount)
                    .put("expected_encoder_pcm_frames", expected.independentAudio?.encoderFrames ?: -1L)
                try {
                    AndroidAvcAacOutputInspection.inspect(read, resources, expected, checkpoint).also { obs ->
                        verifyTrace.put("obs_duration_us", obs.durationUs)
                            .put("obs_video_samples", obs.videoSamples)
                            .put("obs_audio_samples", obs.audioSamples)
                            .put("obs_decoded_video", obs.decodedVideoFrames)
                            .put("obs_decoded_audio", obs.decodedAudioFrames)
                            .put("obs_max_video_dev_us", obs.maximumFixedVideoDeviationUs)
                            .put("obs_presented_audio", obs.presentedAudio?.let { audio ->
                                JSONObject().put("start_us", audio.startUs).put("end_us", audio.endUs).put("frames", audio.frames)
                            } ?: JSONObject.NULL)
                    }
                } catch (failure: Throwable) {
                    verifyTrace.put("native_error", (failure as? AvcAacVerificationFailure)?.code?.name ?: failure.javaClass.simpleName)
                        .put("native_failed_frames", traceFrames(failure))
                    throw failure
                }
            }
            fun tracedVerify(action: () -> VerificationEvidence): VerificationEvidence {
                verifyTrace.put("verifier_called", true)
                return try { action() } catch (failure: Throwable) {
                    verifyTrace.put("verifier_error_class", failure.javaClass.simpleName)
                        .put("verifier_save_error", (failure as? SaveFailure)?.code?.name ?: "NONE")
                        .put("verifier_failed_frames", traceFrames(failure))
                    throw failure
                }
            }
            val verifier = object : ArtifactVerifier {
                override fun requiresProcessRecovery(): Boolean = baseVerifier.requiresProcessRecovery()
                override fun verify(artifact: StagingArtifact, transfer: TransferResult, context: OperationContext): VerificationEvidence =
                    tracedVerify { baseVerifier.verify(artifact, transfer, context) }
                override fun verify(artifact: StagingArtifact, output: ArtifactOutputDescriptor, context: OperationContext): VerificationEvidence =
                    tracedVerify { baseVerifier.verify(artifact, output, context) }
            }
            val coordinator = SaveCoordinator(storage, transfer,
                verifier,
                storage, clock, limits,
                admission = admission,
                controlledDirect = ControlledDirectPipeline(gate, components.storage, conversionExecutionEnabled = true)).also { retainedCoordinator = it }
            operationId = OwnedDirectTechnicalDiagnostics.begin(); captureStarted = true
            // Coordinator admission now requires a bounded single-work budget (submitLocked); match production.
            val operation = OperationContext(operationId, clock.nowMillis() + 120_000, CancellationSource(),
                resourceBudget = ResourceBudget(maxConcurrentWork = 1, maxBytes = limits.maxArtifactBytes))
            val source = SelectedMediaResource("fixture", id, SourceUrl("https://example.invalid/opus-technical/$id"), expectedAudio = true)
            // B2 measurement: harness step markers (fixed names and error codes only) to locate harness failures.
            row.put("harness_step", "ACQUIRE"); probe.step = "ACQUIRE"
            val acquired = requireNotNull(admission.tryAcquireDirect()); claim = acquired
            row.put("harness_step", "SUBMIT"); probe.step = "SUBMIT"
            val submission = coordinator.submit(SaveRequest(taskId, taskId, source), operation, acquired)
            if (submission is SaveSubmission.Rejected) row.put("submission_rejected", submission.error.name)
            check(submission is SaveSubmission.Accepted)
            row.put("harness_step", "EXECUTE"); probe.step = "EXECUTE"
            result = coordinator.execute(taskId, acquired)
            row.put("verify_trace", verifyTrace)
            row.put("harness_step", "RESULT"); probe.step = "RESULT"
            row.put("release_conditions_after_execute", ReleaseProbe.releaseConditions(storage))
            val actual = result ?: error("MISSING_SAVE_RESULT")
            row.put("terminal_state", actual.task.state.name).put("terminal_error", actual.error?.name ?: "NONE")
            val hasConversionProof = actual.directConversion != null
            val visibleMedia = storage.visibleMedia(100)
            val noPublication = actual.directNormalization == null && actual.verification == null && actual.receipt == null && storage.visibleMedia(100).isEmpty()
            row.put("has_conversion_proof", hasConversionProof)
                .put("no_publication", noPublication)
                .put("isolated_visible_media_count", visibleMedia.size)
            if (actual.task.state == TaskState.SUCCEEDED) {
                val proof = actual.verification?.directConversionProof
                val verifiedAudio = proof?.audio
                check(actual.error == null && hasConversionProof && verifiedAudio != null &&
                    actual.receipt != null && visibleMedia.size == 1)
                row.put("verified_converted", true)
                    .put("verified_video_frames", proof.decodedVideoFrameCount)
                    .put("verified_audio_frames", verifiedAudio.effectiveDecodedPcmFrameCount)
                    .put("verified_audio_start_us", verifiedAudio.outputStartUs)
                    .put("verified_audio_end_us", verifiedAudio.outputEndUs)
            } else {
                check(noPublication)
            }
        } catch (failure: Throwable) {
            row.put("primary_failure", failure.javaClass.simpleName)
            row.put("primary_failure_frames", ReleaseProbe.frames(failure))
            row.put("terminal_error", (failure as? SaveFailure)?.code?.name ?: "HARNESS_FAILURE")
        } finally {
            probe.step = "CLEANUP"
            try {
            if (captureStarted) {
                val snapshot = OwnedDirectTechnicalDiagnostics.end(operationId)
                row.put("stages", JSONArray(snapshot.stages.map { it.name }))
                // B2 release diagnostics: bounded enum/component/class-name events from production observation points.
                row.put("diagnostic_events", JSONArray(snapshot.events.map { e ->
                    listOfNotNull(e.event.name, e.role?.name, e.codecName, e.failure, e.detail).joinToString("|") }))
                    .put("diagnostic_events_dropped", snapshot.droppedEvents)
                snapshot.observation?.let { observed ->
                    row.put("video_frames", observed.video.displayedFrames)
                    observed.audio?.let { audio ->
                        row.put("audio", JSONObject().put("source_start_us", audio.sourceFirstLocalPtsUs)
                            .put("source_end_us", audio.sourceEndLocalPtsUs).put("S", audio.sourcePcmFrames)
                            .put("E", audio.encoderPcmFrames).put("A", audio.encoderPcmFrames - audio.sourcePcmFrames)
                            .put("rate", audio.sampleRate).put("channels", audio.channels)
                            .put("codec_delay_us", audio.codecDelayUs).put("seek_preroll_us", audio.seekPrerollUs)
                            .put("discard_padding_us", audio.discardPaddingUs).put("head_mapping", audio.headMapping.name))
                    }
                }
                val hasConversionProof = row.optBoolean("has_conversion_proof")
                val hasRequiredStages = snapshot.stages.containsAll(listOf(
                    OwnedDirectTechnicalDiagnostics.Stage.PREFLIGHT_STARTED,
                    OwnedDirectTechnicalDiagnostics.Stage.CANDIDATE_ADMITTED,
                    OwnedDirectTechnicalDiagnostics.Stage.SOURCE_EOS_OBSERVED,
                    OwnedDirectTechnicalDiagnostics.Stage.RESOURCES_RELEASED,
                    OwnedDirectTechnicalDiagnostics.Stage.SEALED,
                )) &&
                    snapshot.observation?.audio?.sourcePcmFrames == fixture.getLong("known_source_frames") &&
                    snapshot.observation?.audio?.headMapping == TransformerOpusHeadMapping.VERIFIED_CODEC_DELAY_ONCE_ZERO_PCM_ORIGIN
                val preflightRejected = !hasConversionProof &&
                    snapshot.stages == listOf(OwnedDirectTechnicalDiagnostics.Stage.PREFLIGHT_STARTED, OwnedDirectTechnicalDiagnostics.Stage.CANDIDATE_ADMITTED) &&
                    snapshot.events.none { it.event == OwnedDirectTechnicalDiagnostics.Event.CODEC_CREATED }
                val verifiedConversionStoppedAtAac = hasConversionProof && hasRequiredStages &&
                    result?.error == SaveError.UNSUPPORTED_MEDIA && row.optBoolean("no_publication")
                val succeededResult = result
                val verifiedConversionCompleted = succeededResult != null &&
                    succeededResult.task.state == TaskState.SUCCEEDED &&
                    succeededResult.error == null && hasConversionProof && row.optBoolean("verified_converted") &&
                    row.optInt("isolated_visible_media_count") == 1 && hasRequiredStages
                val expected = if (fixture.getBoolean("candidate_expected")) {
                    verifiedConversionCompleted ||
                        ((preflightRejected || verifiedConversionStoppedAtAac) &&
                            result?.error == SaveError.UNSUPPORTED_MEDIA && row.optBoolean("no_publication"))
                } else {
                    snapshot.stages == listOf(OwnedDirectTechnicalDiagnostics.Stage.PREFLIGHT_STARTED) &&
                        !hasConversionProof && result?.error == SaveError.UNSUPPORTED_MEDIA && row.optBoolean("no_publication")
                }
                row.put("expected_technical_result", expected)
            }
            } catch (diagnostic: Throwable) {
                row.put("diagnostic_failure", diagnostic.javaClass.simpleName).put("expected_technical_result", false)
            } finally {
            val batchBeforeRelease = batch
            var released = false
            var storageClosed = false
            var releaseFailure: String? = null
            var closeFailure: String? = null
            // Each existing cleanup is attempted once. A release exception cannot skip the guarded close.
            try { released = claim?.let(admission::release) ?: true }
            catch (cleanup: Throwable) { releaseFailure = cleanup.javaClass.simpleName
                row.put("admission_release_frames", ReleaseProbe.frames(cleanup)) }
            probe.mark("before_close_unreleased_${try { storage.normalizationReleaseUnconfirmed() } catch (_: Throwable) { "THREW" }}")
            row.put("release_conditions_before_close", ReleaseProbe.releaseConditions(storage))
            try { storage.close(); storageClosed = true }
            catch (cleanup: Throwable) { closeFailure = cleanup.javaClass.simpleName
                (cleanup as? SaveFailure)?.let { row.put("storage_close_code", it.code.name) }
                row.put("storage_close_frames", ReleaseProbe.frames(cleanup)) }
            row.put("release_probe", probe.json())
            if (!released || !storageClosed) {
                // Retain the entire original graph even when guarded storage close returned normally.
                unclosedCase = RetainedCase(storage, admission, claim, nativeGate, batchOwner, batchBeforeRelease,
                    retainedBridge, retainedComponents, retainedCoordinator)
            }
            row.put("claim_released", released).put("storage_closed", storageClosed)
            releaseFailure?.let { row.put("admission_release_failure", it) }
            closeFailure?.let { row.put("storage_close_failure", it) }
            if (!released || !storageClosed) row.put("expected_technical_result", false)
            }
        }
        return row
    }

    private fun platformDecode(caseRoot: File, id: String, bytes: ByteArray, fixture: JSONObject): JSONObject = try {
        val file = File(caseRoot, "platform-$id.webm").also { it.writeBytes(bytes) }
        OpusPlatformMeasurement.decodeOpus(file, fixture.getLong("known_source_frames")).also { decoded ->
            decoded.put("frames_equal_known", decoded.optLong("output_frames") == fixture.getLong("known_source_frames"))
            decoded.put("pcm_equal_reference", decoded.optString("pcm_sha256") == fixture.getString("reference_pcm_sha256"))
            decoded.put("pcm_prefix_equal_reference", decoded.optString("pcm_prefix_sha256") == fixture.getString("reference_pcm_sha256"))
            file.delete()
        }
    } catch (failure: Throwable) {
        JSONObject().put("failure", failure.javaClass.simpleName)
    }

    /** Observation only: generation, platform decode and the real pipeline run; never counted as acceptance. */
    private fun syntheticCase(instrumentation: Instrumentation, root: File): JSONObject {
        val result = JSONObject()
        try {
            val caseRoot = File(root, "synthetic_stereo").also { check(it.mkdir()) }
            val pipelineSrcFile = File(caseRoot, "synthetic_stereo_pipeline_src.webm")
            val (file, meta) = OpusPlatformMeasurement.generateStereo(caseRoot, 2, rebasedOut = pipelineSrcFile)
            result.put("generated", meta)
            val bytes = file.readBytes()
            val fixture = JSONObject().put("id", "synthetic_stereo_2s").put("reference_pcm_sha256", "NONE")
                .put("known_source_frames", meta.getLong("fed_pcm_frames")).put("candidate_expected", true)
            result.put("platform_decode", platformDecode(caseRoot, "synthetic_stereo_2s", bytes, fixture))
            // Head-offset evidence (a): locate the known chirp in the independently decoded output.
            val fed = meta.getInt("fed_pcm_frames")
            try {
                result.put("chirp_offset", chirpMeasure(caseRoot, "chirp-decode.webm", bytes, fed))
            } catch (failure: Throwable) {
                result.put("chirp_offset_failure", failure.javaClass.simpleName)
            }
            // Manager 2026-11-07: identical bytes except OpusHead pre_skip = 312 (the measured encoder delay).
            // Verified only if the declared value equal to the true delay yields offset 0 (+-1 frame).
            try {
                val (declared, patch) = OpusPlatformMeasurement.withPreSkip(bytes, 312)
                val measured = chirpMeasure(caseRoot, "chirp-preskip312.webm", declared, fed)
                val offset = measured.getInt("offset_frames")
                measured.put("patch", patch)
                    .put("declared_equals_delay_offset_zero", kotlin.math.abs(offset) <= 1 && measured.getDouble("normalised_peak") >= 0.99)
                result.put("chirp_offset_preskip312", measured)
                // Manager option A: insert CodecDelay = 6.5 ms (+ SeekPreRoll = 80 ms). Not a two-byte edit.
                // (i) pre_skip 312 + CodecDelay only (manager 2026-11-07: both declarations equal, no SeekPreRoll,
                // no widened size field): the formal verification case. (ii) pre_skip 0 + CodecDelay only.
                for ((key, base, preroll) in listOf(Triple("chirp_offset_codecdelay_preskip312", declared, null as Long?),
                    Triple("chirp_offset_codecdelay_preskip0", bytes, null))) {
                    try {
                        val (inserted, insertMeta) = OpusPlatformMeasurement.withCodecDelay(base, 6_500_000L, preroll)
                        val row = chirpMeasure(caseRoot, "$key.webm", inserted, fed)
                        val off = row.getInt("offset_frames")
                        row.put("insert", insertMeta).put("media3", media3Configuration(inserted))
                            .put("declared_equals_delay_offset_zero", kotlin.math.abs(off) <= 1 &&
                                row.getDouble("normalised_peak") >= 0.99 && row.optLong("csd1_codec_delay_ns") == 6_500_000L)
                        result.put(key, row)
                    } catch (failure: Throwable) {
                        result.put("${key}_failure", failure.javaClass.simpleName)
                        result.put("${key}_failure_frames", ReleaseProbe.frames(failure))
                    }
                }
            } catch (failure: Throwable) {
                result.put("chirp_offset_preskip312_failure", failure.javaClass.simpleName)
            }
            // The real pipeline run needs a clean native/storage state; otherwise it is reported as skipped.
            if (unclosedCase != null) { result.put("pipeline", "SKIPPED_UNRELEASED_EARLIER_CASE"); return result }
            val (pipelineBytes, preparedMeta) = OpusPlatformMeasurement.preparePipelineSample(
                pipelineSrcFile.readBytes(), meta.getInt("fps"), meta.getInt("duration_s"), meta.getLong("fed_pcm_frames"),
            )
            result.put("pipeline_prepared", preparedMeta)
            val pipelineRoot = File(caseRoot, "pipeline").also { check(it.mkdir()) }
            result.put("pipeline", runCase(IsolatedOpusContext(instrumentation.targetContext, pipelineRoot), fixture, pipelineBytes))
            if (unclosedCase == null) {
                val (aacOnlyFile, aacGenMeta) = OpusPlatformMeasurement.generateAacOnlyMp4(caseRoot, meta.getInt("duration_s"))
                try {
                    result.put("aac_mediamuxer", JSONObject()
                        .put("generated", aacGenMeta)
                        .put("measurement", OpusPlatformMeasurement.measureAacMp4(aacOnlyFile, fed.toLong())))
                } finally { aacOnlyFile.delete() }
                val inWebm = File(caseRoot, "aac_transformer_in.webm").apply { writeBytes(pipelineBytes) }
                val outMp4 = File(caseRoot, "aac_transformer_out.mp4")
                try {
                    val tx = OpusPlatformMeasurement.transcodeWebmToAacMp4(instrumentation.targetContext, inWebm, outMp4)
                    val txObj = JSONObject().put("transformer", tx)
                    if (tx.optBoolean("completed") && outMp4.isFile) {
                        txObj.put("measurement", OpusPlatformMeasurement.measureAacMp4(
                            outMp4, fed.toLong(), meta.getInt("width"), meta.getInt("height"), meta.getInt("fps")))
                    }
                    result.put("aac_transformer", txObj)
                } finally {
                    inWebm.delete()
                    outMp4.delete()
                }
            }
        } catch (failure: Throwable) {
            result.put("failure", failure.javaClass.simpleName)
            result.put("failure_frames", ReleaseProbe.frames(failure))
        }
        return result
    }

    /**
     * Decode [bytes] once with channel-0 capture and locate the known chirp. Tail accounting uses the known
     * fed frame count: frames after (offset + fed) are padding the decoder did not trim.
     */
    private fun chirpMeasure(caseRoot: File, name: String, bytes: ByteArray, fed: Int): JSONObject {
        val capture = ShortArray(48_000)
        val file = File(caseRoot, name).also { it.writeBytes(bytes) }
        try {
            val decoded = OpusPlatformMeasurement.decodeOpus(file, fed.toLong(), capture)
            val measured = OpusPlatformMeasurement.chirpOffset(capture, fed)
            val output = decoded.optLong("output_frames")
            val offset = measured.getInt("offset_frames")
            return measured.put("output_frames", output)
                .put("opushead_pre_skip", decoded.optInt("opushead_pre_skip", -1))
                .put("csd1_codec_delay_ns", decoded.optLong("csd1_codec_delay_ns", -1))
                .put("csd2_seek_preroll_ns", decoded.optLong("csd2_seek_preroll_ns", -1))
                .put("input_samples", decoded.optInt("input_samples"))
                .put("packets_x960_minus_preskip", decoded.optInt("input_samples") * 960L - decoded.optInt("opushead_pre_skip"))
                .put("fed_pcm_frames", fed)
                .put("tail_excess_frames", output - offset - fed)
        } finally { file.delete() }
    }

    /**
     * The ESV Media3 path's own view (WebmProfileProbe over the bounded Media3 Matroska extractor) of the Opus
     * track configuration: initializationData sizes and [1] / [2] as native-order longs (codec delay /
     * seek pre-roll in ns, as Media3 builds them). Owned in-memory bytes only; no storage or network.
     */
    private fun media3Configuration(bytes: ByteArray): JSONObject = try {
        val input = object : com.easysavevideo.app.save.conversion.WebmOwnedInput {
            override val length: Long = bytes.size.toLong()
            override fun validateIdentity() = Unit
            override fun readAt(offset: Long, target: ByteArray, targetOffset: Int, length: Int): Int {
                if (offset < 0 || offset >= bytes.size || length <= 0) throw java.io.EOFException()
                val count = minOf(length.toLong(), bytes.size - offset).toInt()
                System.arraycopy(bytes, offset.toInt(), target, targetOffset, count)
                return count
            }
        }
        val facts = com.easysavevideo.app.save.conversion.WebmProfileProbe.probe(input,
            com.easysavevideo.app.save.conversion.WebmProbeLimits(maxIoBytes = 64L * 1024 * 1024), true) { }
        val audio = facts.tracks.single { it.mimeType == "audio/opus" }
        val init = audio.initializationData
        fun nativeLong(value: ByteArray?) = value?.takeIf { it.size == 8 }?.let {
            java.nio.ByteBuffer.wrap(it).order(java.nio.ByteOrder.nativeOrder()).long } ?: -1L
        JSONObject().put("init_sizes", JSONArray(init.map { it.size }))
            .put("init1_codec_delay_ns", nativeLong(init.getOrNull(1)))
            .put("init2_seek_preroll_ns", nativeLong(init.getOrNull(2)))
            .put("opushead_pre_skip", init.getOrNull(0)?.takeIf { it.size >= 12 }?.let { (it[10].toInt() and 255) or ((it[11].toInt() and 255) shl 8) } ?: -1)
    } catch (failure: Throwable) {
        JSONObject().put("failure", failure.javaClass.simpleName)
            .put("probe_failure", (failure as? com.easysavevideo.app.save.conversion.WebmProbeException)?.failure?.name ?: "NONE")
    }

    private fun sha256(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { "%02x".format(it.toInt() and 255) }
}

/**
 * B2 release probe: bounded harness-side markers. Records fixed stage names, the harness step at which a
 * release-unconfirmed port first answered true, and code locations (class.method:line of app frames).
 * Never records a throwable message, path, URL or media content.
 */
private class ReleaseProbe {
    @Volatile var step = "SETUP"
    private val marks = mutableListOf<String>()
    private val firstTrue = linkedMapOf<String, String>()
    private val calls = linkedMapOf<String, Int>()
    @Synchronized fun mark(name: String) { if (marks.size < 32) marks += "$step:$name" }
    @Synchronized fun unreleased(port: String, value: Boolean) {
        calls[port] = (calls[port] ?: 0) + 1
        if (value && port !in firstTrue) firstTrue[port] = step
    }
    @Synchronized fun json(): JSONObject = JSONObject().put("marks", JSONArray(marks))
        .put("unreleased_first_true_at", JSONObject(firstTrue as Map<*, *>)).put("unreleased_calls", JSONObject(calls as Map<*, *>))

    companion object {
        /**
         * Manager 2026-11-07 option (1): read-only reflection of the five release conditions behind
         * AndroidSaveStorage.normalizationReleaseUnconfirmed(). Booleans only; a missing field or method is
         * recorded as FIELD_MISSING / METHOD_MISSING and never interrupts the measurement. Production is unchanged.
         */
        fun releaseConditions(storage: Any): JSONObject {
            val out = JSONObject()
            for ((field, method) in listOf("normalizationReservations" to "resourcesUnreleased",
                "normalizationReservations" to "requiresProcessRecovery", "normalizationFilesOwner" to "releaseUnconfirmed",
                "canonicalReadOwner" to "requiresProcessRecovery", "controlledStorage" to "requiresProcessRecovery")) {
                out.put("$field.$method", try {
                    val f = generateSequence<Class<*>>(storage.javaClass) { it.superclass }.flatMap { it.declaredFields.asSequence() }
                        .firstOrNull { it.name == field || it.name == "$field\$delegate" }
                    if (f == null) "FIELD_MISSING" else {
                        f.isAccessible = true
                        var owner = f.get(storage)
                        if (owner is Lazy<*>) owner = if (owner.isInitialized()) owner.value else null
                        if (owner == null) "NULL" else {
                            val m = generateSequence<Class<*>>(owner.javaClass) { it.superclass }.flatMap { it.declaredMethods.asSequence() }
                                .firstOrNull { (it.name == method || it.name.startsWith("$method\$")) && it.parameterCount == 0 }
                            if (m == null) "METHOD_MISSING" else { m.isAccessible = true; m.invoke(owner).toString() }
                        }
                    }
                } catch (failure: Throwable) { "THREW:${(failure.cause ?: failure).javaClass.simpleName}" })
            }
            return out
        }

        /** Up to eight app frames per throwable in the cause chain (max three causes): code locations only. */
        fun frames(failure: Throwable): JSONArray {
            val out = JSONArray()
            var current: Throwable? = failure; var depth = 0
            while (current != null && depth < 3) {
                out.put("cause${depth}:${current.javaClass.simpleName}")
                current.stackTrace.filter { it.className.startsWith("com.easysavevideo") }.take(8).forEach {
                    out.put("${it.className.substringAfterLast('.')}.${it.methodName}:${it.lineNumber}")
                }
                current = current.cause.takeIf { it !== current }; depth++
            }
            return out
        }
    }
}

/** All touched storage entrypoints stay under one unique root; no fallback to application data. */
private class IsolatedOpusContext(base: Context, root: File) : ContextWrapper(base) {
    private val root = root.canonicalFile.also { check(it.isDirectory) }
    private fun child(name: String): File = inside(File(root, name)).also { check(it.isDirectory || it.mkdirs()) }
    private fun inside(file: File): File = file.canonicalFile.also {
        check(it.path.startsWith(root.path + File.separator)) { "TEST_STORAGE_ESCAPE" }
    }
    private fun simple(name: String): String = name.also { check(it.matches(Regex("[A-Za-z0-9_.-]{1,128}")) && it != "." && it != "..") }
    override fun getApplicationContext(): Context = this
    override fun getApplicationInfo(): ApplicationInfo = ApplicationInfo(super.getApplicationInfo()).apply {
        dataDir = root.path; deviceProtectedDataDir = root.path
    }
    override fun getDataDir(): File = root
    override fun getNoBackupFilesDir(): File = child("no-backup")
    override fun getFilesDir(): File = child("files")
    override fun getCacheDir(): File = child("cache")
    override fun getCodeCacheDir(): File = child("code-cache")
    override fun getDir(name: String, mode: Int): File { check(mode == MODE_PRIVATE); return child("app-${simple(name)}") }
    override fun getDatabasePath(name: String): File = inside(if (File(name).isAbsolute) File(name) else File(child("databases"), simple(name)))
    override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?): SQLiteDatabase =
        openOrCreateDatabase(name, mode, factory, null)
    override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?, errorHandler: DatabaseErrorHandler?): SQLiteDatabase {
        check(mode == MODE_PRIVATE)
        val file = getDatabasePath(name); check(file.parentFile!!.isDirectory || file.parentFile!!.mkdirs())
        return SQLiteDatabase.openDatabase(file.path, factory, SQLiteDatabase.OPEN_READWRITE or SQLiteDatabase.CREATE_IF_NECESSARY, errorHandler)
    }
    override fun databaseList(): Array<String> = child("databases").list() ?: emptyArray()
    override fun deleteDatabase(name: String): Boolean = error("UNEXPECTED_DATABASE_DELETE")
    override fun getFileStreamPath(name: String): File = inside(File(filesDir, simple(name)))
    override fun openFileInput(name: String): FileInputStream = FileInputStream(getFileStreamPath(name))
    override fun openFileOutput(name: String, mode: Int): FileOutputStream {
        check(mode == MODE_PRIVATE); return FileOutputStream(getFileStreamPath(name), false)
    }
    override fun fileList(): Array<String> = filesDir.list() ?: emptyArray()
    override fun deleteFile(name: String): Boolean = error("UNEXPECTED_FILE_DELETE")
    override fun getSharedPreferences(name: String, mode: Int): SharedPreferences = error("UNEXPECTED_PREFERENCES")
    override fun createDeviceProtectedStorageContext(): Context = error("UNEXPECTED_STORAGE_CONTEXT")
    override fun getExternalFilesDir(type: String?): File? = error("UNEXPECTED_EXTERNAL_STORAGE")
    override fun getExternalFilesDirs(type: String?): Array<File> = error("UNEXPECTED_EXTERNAL_STORAGE")
    override fun getExternalCacheDir(): File? = error("UNEXPECTED_EXTERNAL_STORAGE")
    override fun getExternalCacheDirs(): Array<File> = error("UNEXPECTED_EXTERNAL_STORAGE")
    override fun getExternalMediaDirs(): Array<File> = error("UNEXPECTED_EXTERNAL_STORAGE")
    override fun getObbDir(): File = error("UNEXPECTED_EXTERNAL_STORAGE")
    override fun getObbDirs(): Array<File> = error("UNEXPECTED_EXTERNAL_STORAGE")
}
