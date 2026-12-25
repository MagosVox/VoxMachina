/*
 * Vox Machina
 * Copyright (C) 2026 MagosVox
 *
 * This file is part of Vox Machina. Vox Machina is free software: you can
 * redistribute it and/or modify it under the terms of the GNU General
 * Public License, version 3 only, as published by the Free Software
 * Foundation, with the additional terms and the additional permission in
 * ADDITIONAL-TERMS.md.
 *
 * Vox Machina is distributed WITHOUT ANY WARRANTY; without even the implied
 * warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU General Public License for more details.
 *
 * SPDX-License-Identifier: GPL-3.0-only
 */

package com.voxmachinaaudio.player.audio.diagnostics

import com.voxmachinaaudio.player.audio.HvcWitnessSource
import com.voxmachinaaudio.player.audio.exportLine
import com.voxmachinaaudio.player.audio.TransportConfig
import com.voxmachinaaudio.player.audio.TransportDiagnostics
import com.voxmachinaaudio.player.audio.hvc.FeatureUnitControl
import com.voxmachinaaudio.player.audio.hvc.FeatureUnitWitness
import java.time.Clock
import java.time.Instant

/**
 * Environment record carrying app/OS/device build metadata. Production wrapper
 * passes live `BuildConfig` and `android.os.Build` values; tests pass fixture
 * values for deterministic output.
 *
 */
internal data class ExportEnvironment(
    val versionName: String,
    val versionCode: Int,
    val buildType: String,
    val androidRelease: String,
    val androidSdkInt: Int,
    val brand: String,
    val model: String,
)

/**
 * Builds the Advanced Diagnostics text export against the export spec.
 *
 * **Doctrine — silence is data.** Every section emits. Every field within the
 * bounded reachable graph emits with its label and either its value or the
 * null token ((null)). No within-object field omission, no whole-section
 * collapse to "No X data". A field that is null is not the same as a field
 * that is missing.
 *
 * **Boundary.** The exporter walks the bounded reachable graph: 16 top-level
 * [PlaybackDiagnostics] fields + 10 primary diagnostic struct types + 4 nested
 * diagnostic structs, including [PlaybackDiagnostics.libraryResolution] and
 * [LibraryResolutionDiagnostics], the `[DEVICE FEATURES]` section emitting
 * [DeviceDiagnostics.hvcCapability], [DeviceDiagnostics.hvcVolumeRange], and
 * [DeviceDiagnostics.featureUnitWitnesses], the `[SESSION START]` section emitting
 * [PlaybackDiagnostics.sessionStartPhase], and the `[STREAM STALL]` section emitting
 * [PlaybackDiagnostics.streamStallPhase] — 22 sections total.
 * Non-leaf nested objects outside this set
 * (e.g. [com.voxmachinaaudio.player.engine.coordinator.CoordinatorSnapshot],
 * [QueueSnapshot.currentTrack]) are emitted as one-line projections. Boundary
 * expansion is separate scoped work.
 *
 * **Crash-log boundary.** The exporter returns the diagnostics body only.
 * The MainActivity wrapper concatenates the crash-log suffix.
 *
 * **Field-name mirror.** Field labels mirror the Kotlin data-class property
 * names verbatim (per `diag.D6` grep-friendliness) — `durationMs` not
 * `Duration:`, `transportCrc32` not `URB Submission CRC32:`.
 *
 * Construction: pass the [ExportEnvironment], a [Clock] for the timestamp,
 * and the per-call inputs to [build].
 *
 */
internal class DiagnosticsTextExporter(
    private val environment: ExportEnvironment,
    private val clock: Clock = Clock.systemUTC(),
) {

    /**
     * Render the diagnostics body as plain text per the silence-is-data
     * doctrine.
     *
     * @param diag the engine diagnostic snapshot.
     * @param postSetCurDelayOverrideMs user-side override for the device's
     *   post-SET_CUR delay; null when no override is set. Read from
     *   `PlaybackEngine.postSetCurDelayOverrideMs` at the call site.
     * @param useLiveClipCounts true while the heretical lane plays: [liveClipCounts] (its ledger's reading, null when none) replaces the
     *   engine snapshot's clip counts, which are not this session's.
     * @param hvcSetCurLog snapshot of the HVC SET_CUR ring buffer from
     *   `PlaybackEngine.hvcSetCurLogFlow.value`. Empty list when no HVC
     *   events have been issued this session. At most the last 32 lines
     *   are emitted (ring buffer holds 128; export renders recent events).
     * @param postSetInterfaceDelayOverrideMs the LIVE engine Interface Stilling override
     *   (the dwell after SET_INTERFACE) at export time; null when the listener holds the
     *   default. Read from `PlaybackEngine.postSetInterfaceDelayOverrideMs` at the call
     *   site (the `postSetCurDelayOverrideMs` precedent). It is NOT the dwell a session
     *   used: a slider moved after the session opened changes this value but not that
     *   session. The dwell a session used is confirmable from
     *   `[TRANSPORT CONFIG] postSetInterfaceDelayMs`, stamped at session assembly.
     * @param hereticalTemperedStage the heretical session's stage truth as one summary line (the Returned Level's
     *   export-parity precedent), from the same snapshot the readout and the Pipeline Card read; null when the heretical lane is not playing (silence is data).
     */
    fun build(
        diag: PlaybackDiagnostics,
        postSetCurDelayOverrideMs: Long? = null,
        hvcSetCurLog: List<String> = emptyList(),
        postSetInterfaceDelayOverrideMs: Int? = null,
        useLiveClipCounts: Boolean = false,
        liveClipCounts: com.voxmachinaaudio.player.common.SessionClipCounts? = null,
        hereticalTemperedStage: String? = null,
        hereticalRoom: String? = null,
    ): String = buildString {
        // The LIVE lane's counts: while the heretical lane plays, its own ledger is the truth (the engine's is not this session's).
        val clipCounts = if (useLiveClipCounts) liveClipCounts else diag.clipCounts
        appendHeader()
        appendLine()
        appendRegimeSection(diag)
        appendLine()
        appendSourceRenderSection(diag)
        appendLine()
        appendReplayGainSection(diag.source?.replayGain)
        appendLine()
        appendEqSection(diag)
        appendLine()
        appendTransportConfigSection(diag.transportConfig)
        appendLine()
        appendTransportSection(diag.transport)
        appendLine()
        appendClockSection(diag.pacing, diag.transport)
        appendLine()
        appendPacingSection(diag.pacing, hereticalTemperedStage, hereticalRoom)
        appendLine()
        appendIntegritySection(diag.pacing?.integrity)
        appendLine()
        appendDeviceSection(diag.device, postSetCurDelayOverrideMs, postSetInterfaceDelayOverrideMs)
        appendLine()
        appendDeviceFeaturesSection(diag.device)
        appendLine()
        appendResamplerSection(diag.resamplerConfig, clipCounts?.resamplerDroppedInputFrames)
        appendLine()
        appendClippingSection(clipCounts)
        appendLine()
        appendOutputPathSection(diag.outputPath)
        appendLine()
        appendQueueSection(diag.queue)
        appendLine()
        appendCoordinatorSection(diag.coordinator)
        appendLine()
        appendWorkflowSection(diag.workflow)
        appendLine()
        appendFidelityPolicySection(diag)
        appendLine()
        appendDaemonSection(diag.daemonState)
        appendLine()
        appendSessionStartSection(diag.sessionStartPhase)
        appendLine()
        appendStreamStallSection(diag.streamStallPhase)
        appendLine()
        appendLibrarySection(diag.libraryResolution, diag.rootsSkippedUnreachable)
        appendLine()
        appendCrossfadeSection(diag)
        appendLine()
        appendSetCurWitnessHistorySection(diag.setCurWitnessHistory)
        appendLine()
        appendHvcSetCurSection(hvcSetCurLog)
    }


    private fun StringBuilder.appendHeader() {
        appendLine("=== Vox Machina Diagnostics ===")
        appendLine("Timestamp: ${Instant.now(clock)}")
        appendLine(
            "App: ${environment.versionName} (${environment.versionCode}) ${environment.buildType}"
        )
        appendLine(
            "Android: ${environment.androidRelease} (API ${environment.androidSdkInt})"
        )
        appendLine("Device: ${environment.brand} ${environment.model}")
    }


    private fun StringBuilder.appendRegimeSection(diag: PlaybackDiagnostics) {
        appendLine("[REGIME]")
        val rs = diag.device?.regimeSelection
        if (rs == null) {
            appendNullable("policy", null)
            appendNullable("selected", null)
            appendNullable("chosenAlternateSetting", null)
            appendNullable("chosenBitResolution", null)
            appendNullable("chosenSubslotSize", null)
            appendNullable("chosenPayloadFormat", null)
            appendNullable("descriptorBitDepth", null)
            appendNullable("principle", null)
            appendNullable("rejectionReason", null)
            appendNullable("totalCandidates", null)
            appendNullable("admittedCandidates", null)
            appendNullable("excludedCandidates", null)
            appendNullable("realizedCase", null)
            appendNullable("selectionLog", null)
            return
        }
        appendNullable("policy", rs.policy)
        appendNullable("selected", rs.selected)
        appendNullable("chosenAlternateSetting", rs.chosenAlternateSetting)
        appendNullable("chosenBitResolution", rs.chosenBitResolution)
        appendNullable("chosenSubslotSize", rs.chosenSubslotSize)
        appendNullable("chosenPayloadFormat", rs.chosenPayloadFormat)
        appendNullable("descriptorBitDepth", rs.descriptorBitDepth)
        appendNullable("principle", rs.principle)
        appendNullable("rejectionReason", rs.rejectionReason)
        appendNullable("totalCandidates", rs.totalCandidates)
        appendNullable("admittedCandidates", rs.admittedCandidates)
        appendNullable("excludedCandidates", rs.excludedCandidates)
        appendNullable("realizedCase", rs.realizedCase)
        appendLine("selectionLog: ${rs.selectionLog.size} entries")
        rs.selectionLog.forEach { line -> appendNullable("", line) }
    }


    private fun StringBuilder.appendSourceRenderSection(diag: PlaybackDiagnostics) {
        appendLine("[SOURCE/RENDER]")
        // SourceMetadata
        val s = diag.source
        if (s == null) {
            appendNullable("codec", null)
            appendNullable("codecClass", null)
            appendNullable("sampleRateHz", null)
            appendNullable("bitDepth", null)
            appendNullable("channelCount", null)
            appendNullable("durationMs", null)
            appendNullable("decoderPath", null)
            appendNullable("bitrateKbps", null)
            appendNullable("replayGain", null)
            appendNullable("envelope", null)
            // display label for network sources.
            appendNullable("sourceIdentifier", null)
            // textual stream tags for network sources.
            appendNullable("streamTags", null)
        } else {
            appendNullable("codec", s.codec)
            appendNullable("codecClass", s.codecClass)
            appendNullable("sampleRateHz", s.sampleRateHz)
            appendNullable("bitDepth", s.bitDepth)
            appendNullable("channelCount", s.channelCount)
            appendNullable("durationMs", s.durationMs)
            appendNullable("decoderPath", s.decoderPath)
            appendNullable("bitrateKbps", s.bitrateKbps)
            // Whole-object marker line; per-field expansion lives in
            // [REPLAYGAIN — source tags] section.
            appendNullable(
                "replayGain",
                if (s.replayGain == null) null else "present",
            )
            // DSD-only population
            // (non-DSD envelope is hydrated at the UI render seam from
            // Song.containerFormat; this exporter sees only SourceMetadata.envelope,
            // which is null for non-DSD by design).
            appendNullable("envelope", s.envelope)
            // display label for network sources;
            // null for local file/URI sessions.
            appendNullable("sourceIdentifier", s.sourceIdentifier)
            // textual stream tags (title/artist/album/
            // year) probed from the network stream's own metadata; null for all
            // local sessions. Data-class rendering keeps every field greppable.
            appendNullable("streamTags", s.streamTags)
        }
        // RenderTruth (sealed)
        val r = diag.render
        if (r == null) {
            // Common (sealed-interface) fields
            appendNullable("fidelity", null)
            appendNullable("pipelineDomain", null)
            appendNullable("digitalVolumeEnabled", null)
            appendNullable("digitalVolumeDb", null)
            appendNullable("effectivePreGainDb", null)
            appendNullable("preampDb", null)
            appendNullable("userHeadroomDb", null)
            appendNullable("autoAttenuationDb", null)
            appendNullable("renderVariant", null)
            // Full variant union — every schema field emitted as (null) when
            // render is null, mirroring the populated-render emission shape so
            // that section/field structure is invariant under data-state.
            appendNullable("outputSampleRateHz", null)
            appendNullable("outputBitDepth", null)
            appendNullable("outputChannelCount", null)
            appendNullable("payloadFormat", null)
            appendNullable("resamplerMode", null)
            appendNullable("resampleRatio", null)
            appendNullable("channelTransforms", null)
            appendNan("headroomDb", null as Float?)
            appendNullable("packerDitherActive", null)
            appendNullable("programDitherApplied", null)
            appendNullable("gainDitherActive", null)
            appendNullable("dsdOutputRateHz", null)
            appendNullable("dsdIntermediateRateHz", null)
            appendNan("channelBalanceLeftDb", null as Float?)
            appendNan("channelBalanceRightDb", null as Float?)
            appendNullable("crossfeedActive", null)
            appendNullable("auditoryCompActive", null)
            appendNullable("convolverActive", null)
            appendNullable("convolverIrName", null)
            appendNullable("convolverIrTaps", null)
            appendNullable("convolverPartitions", null)
            appendNan("convolverPeakGainDb", null as Float?)
            appendNan("convolverPeakGainHz", null as Float?)
            appendNullable("convolverIrFileFrames", null)
            appendNullable("convolverIrSourceRateHz", null)
            appendNullable("convolverRoomCut", null)
            appendNan("convolverKeptMs", null as Double?)
            appendNan("convolverFileMs", null as Double?)
            appendNullable("dsdiffChannelOrderWitnessed", null)
            appendNullable("dsdRateHz", null)
            appendNullable("transportMode", null)
            appendNullable("channelCount", null)
        } else {
            appendNullable("fidelity", r.fidelity)
            appendNullable("pipelineDomain", r.pipelineDomain)
            appendNullable("digitalVolumeEnabled", r.digitalVolumeEnabled)
            appendNan("digitalVolumeDb", r.digitalVolumeDb)
            appendNan("effectivePreGainDb", r.effectivePreGainDb)
            appendNan("preampDb", r.preampDb)
            appendNan("userHeadroomDb", r.userHeadroomDb)
            appendNan("autoAttenuationDb", r.autoAttenuationDb)
            // Emit the FULL variant union. Mode-irrelevant fields render with
            // (null) — the silence-is-data doctrine demands that
            // schema fields never vanish based on which sealed branch is
            // active. (Emission that dropped fields from the inactive variant would
            // recreate the exact omission class this rule exists to prevent.)
            val pcm = r as? RenderTruth.PcmRender
            // A modulated render projects its WIRE as the DSD transport facts (rate, channels, output
            // rate, native transport); the modulated-only facts follow below.
            val modulated = r as? RenderTruth.ModulatedDsdRender
            val dsd = (r as? RenderTruth.DsdRender) ?: modulated?.wire
            appendNullable("renderVariant", when (r) {
                is RenderTruth.PcmRender -> "PcmRender"
                is RenderTruth.DsdRender -> "DsdRender"
                is RenderTruth.ModulatedDsdRender -> "ModulatedDsdRender"
            })
            // outputSampleRateHz exists on both variants
            appendNullable("outputSampleRateHz", pcm?.outputSampleRateHz ?: dsd?.outputSampleRateHz)
            // PCM-only fields
            appendNullable("outputBitDepth", pcm?.outputBitDepth)
            appendNullable("outputChannelCount", pcm?.outputChannelCount)
            appendNullable("payloadFormat", pcm?.payloadFormat)
            appendNullable("resamplerMode", pcm?.resamplerMode)
            appendNullable("resampleRatio", pcm?.resampleRatio)
            if (pcm != null) {
                appendLine("channelTransforms: ${pcm.channelTransforms.size} transforms")
                pcm.channelTransforms.forEach { req -> appendNullable("", req.name) }
                appendNullable("channelConformFixedGain", pcm.channelConformFixedGain)
            } else {
                appendNullable("channelTransforms", null)
            }
            appendNan("headroomDb", pcm?.headroomDb)
            appendNullable("packerDitherActive", pcm?.packerDitherActive)
            appendNullable("programDitherApplied", pcm?.programDitherApplied)
            appendNullable("gainDitherActive", pcm?.gainDitherActive)
            appendNullable("dsdOutputRateHz", pcm?.dsdOutputRateHz)
            appendNullable("dsdIntermediateRateHz", pcm?.dsdIntermediateRateHz)
            appendNan("channelBalanceLeftDb", pcm?.channelBalanceLeftDb)
            appendNan("channelBalanceRightDb", pcm?.channelBalanceRightDb)
            appendNullable("crossfeedActive", pcm?.crossfeedActive)
            appendNullable("auditoryCompActive", pcm?.auditoryCompActive)
            appendNullable("convolverActive", pcm?.convolverActive)
            appendNullable("convolverIrName", pcm?.convolverIrName)
            appendNullable("convolverIrTaps", pcm?.convolverIrTaps)
            appendNullable("convolverPartitions", pcm?.convolverPartitions)
            // convolverPeakGainDb: the kernel's peak gain in dB (max|H| of its frequency response), not the largest tap.
            appendNan("convolverPeakGainDb", pcm?.convolverPeakGainDb)
            // convolverPeakGainHz: the frequency of that peak in Hz (the lowest frequency at which the maximum is reached; the
            // louder channel's on a stereo kernel). Absent when silent.
            appendNan("convolverPeakGainHz", pcm?.convolverPeakGainHz)
            // The room keys follow the live room (republished at every hot-swap commit; off, they are absent and convolverActive is
            // false). The cut, stated: the file's facts and the durations derived from them. convolverRoomCut is true iff the kept
            // kernel (convolverIrTaps at outputSampleRateHz) is shorter than the file's full yield at that rate. convolverKeptMs
            // and convolverFileMs are both on that kernel's rate base (the file figure is its yield in frames at outputSampleRateHz
            // divided by that rate, not fileFrames / convolverIrSourceRateHz).
            appendNullable("convolverIrFileFrames", pcm?.convolverIrFileFrames)
            appendNullable("convolverIrSourceRateHz", pcm?.convolverIrSourceRateHz)
            val keptRoom = pcm?.let {
                val frames = it.convolverIrFileFrames
                val srcRate = it.convolverIrSourceRateHz
                val taps = it.convolverIrTaps
                if (frames != null && srcRate != null && taps != null) {
                    com.voxmachinaaudio.player.engine.dsp.irKeptRoom(frames, srcRate, taps, it.outputSampleRateHz)
                } else null
            }
            appendNullable("convolverRoomCut", keptRoom?.cut)
            appendNan("convolverKeptMs", keptRoom?.keptMs)
            appendNan("convolverFileMs", keptRoom?.fileMs)
            appendNullable("dsdiffChannelOrderWitnessed", pcm?.dsdiffChannelOrderWitnessed)
            // DSD-only fields
            appendNullable("dsdRateHz", dsd?.dsdRateHz)
            appendNullable("transportMode", dsd?.transportMode)
            appendNullable("channelCount", dsd?.channelCount)
            // Modulated-only fields (null for every other variant; silence is data).
            appendNullable("modulatedSourceCodec", modulated?.source?.codec)
            appendNullable("modulatedSourceRateHz", modulated?.source?.sampleRateHz)
            appendNan("modulatorHeadroomDb", modulated?.headroomDb)
            appendNullable("modulatorOversampleStage", modulated?.oversampleStage)
            appendNullable("modulatorLoopOrder", modulated?.loopOrder)
            appendNullable("modulatorLeadingDelayTrimmed", modulated?.leadingDelayTrimmed)
        }
    }


    private fun StringBuilder.appendCrossfadeSection(diag: PlaybackDiagnostics) {
        appendLine("[CROSSFADE]")
        appendNullable("passageStretch", diag.passageStretch?.stretch)
        appendNullable("passageHeldFrames", diag.passageStretch?.heldFrames)
    }


    private fun StringBuilder.appendReplayGainSection(rg: ReplayGainTags?) {
        appendLine("[REPLAYGAIN — source tags]")
        if (rg == null) {
            appendNullable("replayGain", null)
            return
        }
        appendNan("trackGainDb", rg.trackGainDb)
        appendNan("albumGainDb", rg.albumGainDb)
        appendNan("trackPeakLinear", rg.trackPeakLinear)
        appendNan("albumPeakLinear", rg.albumPeakLinear)
    }


    private fun StringBuilder.appendEqSection(diag: PlaybackDiagnostics) {
        appendLine("[EQ]")
        appendNullable("eqStatus", diag.eqStatus)
        val eq = diag.eq
        if (eq == null) {
            appendNullable("mode", null)
            appendNullable("bandCount", null)
            appendNullable("activeBandCount", null)
            appendNullable("peakGainDb", null)
            appendNullable("peakGainFrequencyHz", null)
            appendNullable("autoAttenuationDb", null)
            appendNullable("preampDb", null)
            appendNullable("userHeadroomDb", null)
            appendNullable("effectivePreGainDb", null)
            return
        }
        appendNullable("mode", eq.mode)
        appendNullable("bandCount", eq.bandCount)
        appendNullable("activeBandCount", eq.activeBandCount)
        appendNan("peakGainDb", eq.peakGainDb)
        appendNan("peakGainFrequencyHz", eq.peakGainFrequencyHz)
        appendNan("autoAttenuationDb", eq.autoAttenuationDb)
        appendNan("preampDb", eq.preampDb)
        appendNan("userHeadroomDb", eq.userHeadroomDb)
        appendNan("effectivePreGainDb", eq.effectivePreGainDb)
    }


    private fun StringBuilder.appendTransportConfigSection(tc: TransportConfig?) {
        appendLine("[TRANSPORT CONFIG]")
        if (tc == null) {
            appendNullable("alternateSetting", null)
            appendNullable("endpointAddress", null)
            appendNullable("feedbackEndpointAddress", null)
            appendNullable("feedbackMaxPacketSize", null)
            appendNullable("feedbackEndpointInterval", null)
            appendNullable("usbSpeedClass", null)
            appendNullable("syncType", null)
            appendNullable("maxPacketSize", null)
            appendNullable("bytesPerFrame", null)
            appendNullable("endpointInterval", null)
            appendNullable("packetRateHz", null)
            appendNullable("nominalPacketLengthBytes", null)
            appendNullable("budgetSummary", null)
            appendNullable("feedbackWidthRequested", null)
            appendNullable("postSetInterfaceDelayMs", null)
            return
        }
        appendNullable("alternateSetting", tc.alternateSetting)
        appendNullable("endpointAddress", tc.endpointAddress)
        appendNullable("feedbackEndpointAddress", tc.feedbackEndpointAddress)
        appendNullable("feedbackMaxPacketSize", tc.feedbackMaxPacketSize)
        appendNullable("feedbackEndpointInterval", tc.feedbackEndpointInterval)
        appendNullable("usbSpeedClass", tc.usbSpeedClass)
        appendNullable("syncType", tc.syncType)
        appendNullable("maxPacketSize", tc.maxPacketSize)
        appendNullable("bytesPerFrame", tc.bytesPerFrame)
        appendNullable("endpointInterval", tc.endpointInterval)
        appendNullable("packetRateHz", tc.packetRateHz)
        appendNullable("nominalPacketLengthBytes", tc.nominalPacketLengthBytes)
        appendNullable("budgetSummary", tc.budgetSummary)
        appendNullable("feedbackWidthRequested", tc.feedbackWidthRequested)
        // The dwell this session handed the native open (a session fact, stamped at assembly).
        appendNullable("postSetInterfaceDelayMs", tc.postSetInterfaceDelayMs)
    }


    private fun StringBuilder.appendTransportSection(t: TransportDiagnostics?) {
        appendLine("[TRANSPORT]")
        if (t == null) {
            appendNullable("packetLengthBytes", null)
            appendNullable("totalBytesWritten", null)
            appendNullable("totalFramesWritten", null)
            appendNullable("writeCount", null)
            appendNullable("lastError", null)
            appendNullable("setCurSucceeded", null)
            appendNullable("feedbackDrainActive", null)
            appendNullable("feedbackUrbsSubmitted", null)
            appendNullable("feedbackUrbsReaped", null)
            appendNullable("feedbackAnomalies", null)
            appendNullable("feedbackLastErrno", null)
            appendNullable("feedbackRateHz", null)
            appendNullable("feedbackEmptyReaps", null)
            appendNullable("feedbackTrusted", null)
            appendNullable("feedbackConvergenceCount", null)
            appendNullable("transportStrategy", null)
            appendNullable("reservoirFillBytes", null)
            appendNullable("reservoirLowWaterEvents", null)
            appendNullable("reservoirStarvationCount", null)
            appendNullable("starvationSilenceFrames", null)
            appendNullable("pauseSilenceFrames", null)
            appendNullable("seekSilenceFrames", null)
            appendNullable("gracefulDrainSilenceFrames", null)
            appendNullable("maxAppendStallNs", null)
            appendNullable("maxWorkerReapWaitNs", null)
            appendNullable("maxWorkerSubmitNs", null)
            appendNullable("totalWorkerReapWaitNs", null)
            appendNullable("workerBackpressureCount", null)
            appendNullable("nativeGainLeft", null)
            appendNullable("nativeGainRight", null)
            appendNullable("feedbackRateDeviationPpm", null)
            appendNullable("drainTimeoutCount", null)
            appendNullable("isoFrameErrors", null)
            appendNullable("packetClampCount", null)
            appendNullable("feedbackWidthArrived", null)
            appendNullable("feedbackShift", null)
            appendNullable("feedbackDiscoveryState", null)
            appendNullable("feedbackSourceCapture", null)
            appendNullable("answeringCause", null)
            return
        }
        appendNullable("packetLengthBytes", t.packetLengthBytes)
        appendNullable("totalBytesWritten", t.totalBytesWritten)
        appendNullable("totalFramesWritten", t.totalFramesWritten)
        appendNullable("writeCount", t.writeCount)
        appendNullable("lastError", t.lastError)
        appendNullable("setCurSucceeded", t.setCurSucceeded)
        appendNullable("feedbackDrainActive", t.feedbackDrainActive)
        appendNullable("feedbackUrbsSubmitted", t.feedbackUrbsSubmitted)
        appendNullable("feedbackUrbsReaped", t.feedbackUrbsReaped)
        appendNullable("feedbackAnomalies", t.feedbackAnomalies)
        appendNullable("feedbackLastErrno", t.feedbackLastErrno)
        appendNan("feedbackRateHz", t.feedbackRateHz)
        appendNullable("feedbackEmptyReaps", t.feedbackEmptyReaps)
        appendNullable("feedbackTrusted", t.feedbackTrusted)
        appendNullable("feedbackConvergenceCount", t.feedbackConvergenceCount)
        appendNullable("transportStrategy", t.transportStrategy)
        appendNullable("reservoirFillBytes", t.reservoirFillBytes)
        appendNullable("reservoirLowWaterEvents", t.reservoirLowWaterEvents)
        appendNullable("reservoirStarvationCount", t.reservoirStarvationCount)
        appendNullable("starvationSilenceFrames", t.starvationSilenceFrames)
        appendNullable("pauseSilenceFrames", t.pauseSilenceFrames)
        appendNullable("seekSilenceFrames", t.seekSilenceFrames)
        appendNullable("gracefulDrainSilenceFrames", t.gracefulDrainSilenceFrames)
        appendNullable("maxAppendStallNs", t.maxAppendStallNs)
        appendNullable("maxWorkerReapWaitNs", t.maxWorkerReapWaitNs)
        appendNullable("maxWorkerSubmitNs", t.maxWorkerSubmitNs)
        appendNullable("totalWorkerReapWaitNs", t.totalWorkerReapWaitNs)
        appendNullable("workerBackpressureCount", t.workerBackpressureCount)
        appendNan("nativeGainLeft", t.nativeGainLeft)
        appendNan("nativeGainRight", t.nativeGainRight)
        appendNullable("feedbackRateDeviationPpm", t.feedbackRateDeviationPpm)
        appendNullable("drainTimeoutCount", t.drainTimeoutCount)
        appendNullable("isoFrameErrors", t.isoFrameErrors)
        appendNullable("packetClampCount", t.packetClampCount)
        appendNullable("feedbackWidthArrived", t.feedbackWidthArrived)
        appendNullable("feedbackShift", t.feedbackShift)
        appendNullable("feedbackDiscoveryState", t.feedbackDiscoveryState)
        appendNullable("feedbackSourceCapture", t.feedbackSourceCapture)
        appendNullable("answeringCause", t.answeringCause.name)
    }


    private fun StringBuilder.appendClockSection(
        p: PacingDiagnostics?,
        @Suppress("UNUSED_PARAMETER") t: TransportDiagnostics?,
    ) {
        appendLine("[CLOCK]")
        if (p == null) {
            appendNullable("setCurSucceeded", null)
            appendNullable("setCurResultCode", null)
            appendNullable("clockReadbackRateHz", null)
            appendNullable("clockReadbackMatch", null)
            appendNullable("clockValidPollResult", null)
            appendNullable("clockValidPollElapsedMs", null)
            appendNullable("clockProofState", null)
            appendNullable("clockProofEvidence", null)
            appendNullable("rateSwitchOutcome", null)
            appendNullable("uac1RateSwitchAcceptedHz", null)
            appendNullable("provisionalSetCurAttempted", null)
            appendNullable("provisionalSetCurAccepted", null)
            appendNullable("provisionalRequestedRateHz", null)
            appendNullable("selectorControlsIssued", null)
            appendNullable("selectorControlsFailed", null)
            appendSetCurWitness(null)
            return
        }
        appendNullable("setCurSucceeded", p.setCurSucceeded)
        appendNullable("setCurResultCode", p.setCurResultCode)
        appendNullable("clockReadbackRateHz", p.clockReadbackRateHz)
        appendNullable("clockReadbackMatch", p.clockReadbackMatch)
        appendNullable("clockValidPollResult", p.clockValidPollResult)
        appendNullable("clockValidPollElapsedMs", p.clockValidPollElapsedMs)
        appendNullable("clockProofState", p.clockProofState)
        appendNullable("clockProofEvidence", p.clockProofEvidence)
        appendNullable("rateSwitchOutcome", p.rateSwitchOutcome)
        appendNullable("uac1RateSwitchAcceptedHz", p.uac1RateSwitchAcceptedHz)
        appendNullable("provisionalSetCurAttempted", p.provisionalSetCurAttempted)
        appendNullable("provisionalSetCurAccepted", p.provisionalSetCurAccepted)
        appendNullable("provisionalRequestedRateHz", p.provisionalRequestedRateHz)
        appendNullable("selectorControlsIssued", p.selectorControlsIssued)
        appendNullable("selectorControlsFailed", p.selectorControlsFailed)
        appendSetCurWitness(p.setCurWitness)
    }

    /**
     * The UAC1 SetCurWitness record on the [CLOCK] axis,
     * admitted to the diag.X1 bounded set. Eleven keys;
     * every one is emitted `(null)` on a UAC2 or D0-clear session (Silence Is Data — the
     * schema is invariant across the null/present axis, mirroring [appendIntegritySection]).
     * The FULL read series lives ONLY here (`witnessReads`, one `rawHz@atMs+elapsedMs` token
     * per read — `rawHz` as decoded, `-` for a failed transfer, `atMs` the issue time from
     * settle end, `elapsedMs` the transfer's own blocking time; `(none)` when the record
     * exists but no read ran because the SET_CUR transfer itself failed, distinct from the
     * absent-record `(null)`); the Advanced Diagnostics line is a scalar. The same eleven
     * keys render each record of `[SETCUR_WITNESS_HISTORY]` ([appendSetCurWitnessHistorySection]).
     */
    private fun StringBuilder.appendSetCurWitness(w: com.voxmachinaaudio.player.engine.session.SetCurWitness?) {
        appendNullable("witnessVerdict", w?.verdict)
        appendNullable("witnessRequestedRateHz", w?.requestedRateHz)
        appendNullable("witnessSetCurRc", w?.setCurRc)
        appendNullable("witnessSetCurElapsedMs", w?.setCurElapsedMs)
        appendNullable("witnessSettleMs", w?.settleMs)
        appendNullable("witnessBudgetMs", w?.budgetMs)
        appendNullable("witnessIntervalMs", w?.intervalMs)
        appendNullable("witnessReadCount", w?.reads?.size)
        appendNullable("witnessSeriesElapsedMs", w?.seriesElapsedMs)
        appendNullable("witnessFinalInformativeHz", w?.finalInformativeHz)
        appendNullable(
            "witnessReads",
            w?.reads?.let { reads ->
                if (reads.isEmpty()) "(none)"
                else reads.joinToString(" ") { r -> "${r.rawHz ?: "-"}@${r.atMs}+${r.elapsedMs}" }
            },
        )
    }


    /**
     * The SET_CUR witness HISTORY —
     * [PlaybackDiagnostics.setCurWitnessHistory], the last records (one per UAC1 D0-set
     * session open, newest LAST), retained past session teardown because `resetSession()`
     * clears `pacing` and the dossier is exported AFTER an E06 has ended the session. The
     * adopted session's own record stays in `[CLOCK]`; this section is the post-mortem. Each record
     * is rendered with the SAME eleven `witness*` keys ([appendSetCurWitness]) under a
     * `record: N` line. Empty → `records: (none)` (the key is `records`, distinct from the HVC
     * ring's `history`, so each sentinel stays greppable on its own) — the section is
     * structurally present regardless (diag.X1).
     */
    private fun StringBuilder.appendSetCurWitnessHistorySection(
        history: List<com.voxmachinaaudio.player.engine.session.SetCurWitness>,
    ) {
        appendLine("[SETCUR_WITNESS_HISTORY]")
        if (history.isEmpty()) {
            appendLine("records: (none)")
            return
        }
        appendLine("records: ${history.size}")
        history.forEachIndexed { i, w ->
            appendLine("record: ${i + 1}")
            appendSetCurWitness(w)
        }
    }


    private fun StringBuilder.appendPacingSection(p: PacingDiagnostics?, hereticalTemperedStage: String? = null, hereticalRoom: String? = null) {
        appendLine("[PACING]")
        if (p == null) {
            appendNullable("framesEmitted", null)
            appendNullable("targetFrames", null)
            appendNullable("elapsedMs", null)
            appendNullable("framesPerChunk", null)
            appendNullable("driftNs", null)
            appendNullable("peakDriftNs", null)
            appendNullable("peakPositiveDriftNs", null)
            appendNullable("positiveDriftOver250usCount", null)
            appendNullable("positiveDriftOver500usCount", null)
            appendNullable("positiveDriftOver1msCount", null)
            appendNullable("positiveDriftOver2msCount", null)
            appendNullable("lateChunkCount", null)
            appendNullable("emptyReadCount", null)
            appendNullable("firstFrameArrivalMs", null)
            appendNullable("preRollFrames", null)
            appendNullable("sessionThreadPriority", null)
            appendNullable("sessionWorkerNicePriority", null)
            appendNullable("workerTidHandshakeWaitMs", null)
            appendNullable("wakeLockHeld", null)
            appendNullable("pipelineDepthFrames", null)
            appendNullable("trackPositionFrames", null)
            appendNullable("trackDurationFrames", null)
            appendNullable("trackDeployedFrames", null)
            appendNullable("trackGeneration", null)
            appendNullable("isReservoirStrategy", null)
            appendNullable("replayGainDb", null)
            appendNullable("normalizationDb", null)
            appendNullable("normalizationSource", null)
            // null-branch parity.
            appendNullable("loudnessDb", null)
            appendNullable("loudnessLimit", null)
            appendNullable("loudnessReturnedDb", null)
            appendNullable("rgSink", null)
            // null-branch parity (diag.X1, "Silence Is Data").
            appendNullable("temperedDisplay", null)
            appendNullable("temperedSourceIsDsd", null)
            appendNullable("hereticalTemperedStage", hereticalTemperedStage)
            appendNullable("hereticalRoom", hereticalRoom)
            return
        }
        appendNullable("framesEmitted", p.framesEmitted)
        appendNullable("targetFrames", p.targetFrames)
        appendNullable("elapsedMs", p.elapsedMs)
        appendNullable("framesPerChunk", p.framesPerChunk)
        appendNullable("driftNs", p.driftNs)
        appendNullable("peakDriftNs", p.peakDriftNs)
        appendNullable("peakPositiveDriftNs", p.peakPositiveDriftNs)
        appendNullable("positiveDriftOver250usCount", p.positiveDriftOver250usCount)
        appendNullable("positiveDriftOver500usCount", p.positiveDriftOver500usCount)
        appendNullable("positiveDriftOver1msCount", p.positiveDriftOver1msCount)
        appendNullable("positiveDriftOver2msCount", p.positiveDriftOver2msCount)
        appendNullable("lateChunkCount", p.lateChunkCount)
        appendNullable("emptyReadCount", p.emptyReadCount)
        appendNullable("firstFrameArrivalMs", p.firstFrameArrivalMs)
        appendNullable("preRollFrames", p.preRollFrames)
        appendNullable("sessionThreadPriority", p.sessionThreadPriority)
        // In-band sentinels — render verbatim with annotation.
        if (p.sessionWorkerNicePriority == Int.MIN_VALUE) {
            appendLine("sessionWorkerNicePriority: ${p.sessionWorkerNicePriority} [sentinel: unset]")
        } else {
            appendNullable("sessionWorkerNicePriority", p.sessionWorkerNicePriority)
        }
        if (p.workerTidHandshakeWaitMs == -1L) {
            appendLine("workerTidHandshakeWaitMs: -1 [sentinel: non-USB/pre-open]")
        } else {
            appendNullable("workerTidHandshakeWaitMs", p.workerTidHandshakeWaitMs)
        }
        appendNullable("wakeLockHeld", p.wakeLockHeld)
        appendNullable("pipelineDepthFrames", p.pipelineDepthFrames)
        appendNullable("trackPositionFrames", p.trackPositionFrames)
        appendNullable("trackDurationFrames", p.trackDurationFrames)
        appendNullable("trackDeployedFrames", p.trackDeployedFrames)
        appendNullable("trackGeneration", p.trackGeneration)
        appendNullable("isReservoirStrategy", p.isReservoirStrategy)
        appendNan("replayGainDb", p.replayGainDb)
        // source-aware DIGITAL normalization sibling of replayGainDb.
        appendNan("normalizationDb", p.normalizationDb)
        appendNullable("normalizationSource", p.normalizationSource)
        // sink-agnostic Loudness dB + live sink —
        // B6 export parity, same snapshot the Advanced Diagnostics rows read.
        appendNan("loudnessDb", p.loudnessDb)
        appendNullable("loudnessLimit", p.loudnessLimit)
        appendNan("loudnessReturnedDb", p.loudnessReturnedDb)
        appendNullable("rgSink", p.rgSink)
        // The displayed tempered resolution with its stamped notch (diag.X1).
        appendNullable("temperedDisplay", temperedDisplaySummary(p.temperedDisplay))
        appendNullable("temperedSourceIsDsd", p.temperedSourceIsDsd)
        appendNullable("hereticalTemperedStage", hereticalTemperedStage)
        appendNullable("hereticalRoom", hereticalRoom)
    }

    /** One-line summary of a [TemperedDisplay] for the export: the resolution's kind and figures, and the stamped notch; null stays null. */
    internal fun temperedDisplaySummary(d: com.voxmachinaaudio.player.data.loudness.TemperedDisplay?): String? {
        d ?: return null
        val r = d.resolution
        val body = when (r) {
            is com.voxmachinaaudio.player.data.loudness.TemperedResolution.Tempered ->
                "Tempered liftDb=${r.liftDb} netLevelDb=${r.netLevelDb} reachesTarget=${r.reachesTarget} upperLiftDb=${com.voxmachinaaudio.player.engine.tempered.temperedUpperLiftDb(r.upperGain)} " +
                    "synthesisCornerHz=${com.voxmachinaaudio.player.common.benedictionSynthesisCornerHz(r.sigma, r.synthesisCornerHz)} " +
                    "shaping=${com.voxmachinaaudio.player.common.benedictionShaping(r.shapingGain)}"
            is com.voxmachinaaudio.player.data.loudness.TemperedResolution.Identity -> "Identity reason=${r.reason}"
        }
        return "$body notch=${d.notch} song=${d.songId}"
    }


    private fun StringBuilder.appendIntegritySection(integrity: IntegrityDigest?) {
        appendLine("[INTEGRITY]")
        if (integrity == null) {
            // Null-branch parity per diag.X1 "Silence Is Data":
            // schema must be invariant across the null/present axis. Every field
            // present in the live branch must also appear in the null branch.
            appendNullable("transportCrc32", null)
            appendNullable("transportBytesHashed", null)
            appendNullable("chunksHashed", null)
            appendNullable("sourceCrc32", null)
            appendNullable("reconciledCrc32", null)
            appendNullable("status", null)
            appendNullable("channelDupeMatch", null)
            return
        }
        appendNullable("transportCrc32", integrity.transportCrc32)
        appendNullable("transportBytesHashed", integrity.transportBytesHashed)
        appendNullable("chunksHashed", integrity.chunksHashed)
        appendNullable("sourceCrc32", integrity.sourceCrc32)
        appendNullable("reconciledCrc32", integrity.reconciledCrc32)
        appendNullable("status", integrity.status)
        // channelDupeMatch structural axis — null elides per appendNullable semantics
        // (diag.X1 silence-is-data: null = N/A, not absent). A plain boolean — L=R is
        // a decidable proposition, dumped as its truth value. Post-gain edge under DVC decorrelates L/R
        // via per-channel dither, so this reads false there legitimately; the deliberate-alteration
        // reason lives in the "status" field above, not conflated into this axis.
        appendNullable("channelDupeMatch", integrity.channelDupeMatch)
    }


    private fun StringBuilder.appendDeviceSection(
        d: DeviceDiagnostics?,
        postSetCurDelayOverrideMs: Long?,
        postSetInterfaceDelayOverrideMs: Int?,
    ) {
        appendLine("[DEVICE]")
        if (d == null) {
            appendNullable("vendorId", null)
            appendNullable("productId", null)
            appendNullable("deviceName", null)
            appendNullable("audioSpecVersion", null)
            appendNullable("altSettingCount", null)
            appendNullable("chosenAltSetting", null)
            appendNullable("endpointAddress", null)
            appendNullable("feedbackEndpointAddress", null)
            appendNullable("captureEndpointAddress", null)
            appendNullable("feedbackMaxPacketSize", null)
            appendNullable("syncType", null)
            appendNullable("clockRangeQuerySucceeded", null)
            appendNullable("setCurSucceeded", null)
            appendNullable("discoveredSampleRates", null)
            appendNullable("scanLog", null)
            appendNullable("quirkProfile.displayName", null)
            appendNullable("quirkProfile.postSetCurDelayMs", null)
            appendNullable("postSetCurDelayOverrideMs", postSetCurDelayOverrideMs)
            // The LIVE engine override at export time (not a session fact; see build() KDoc).
            appendNullable("postSetInterfaceDelayOverrideMs", postSetInterfaceDelayOverrideMs)
            appendNullable("quirkProfile.setCurBehavior", null)
            appendNullable("quirkProfile.rateSwitchPrior", null)
            appendNullable("quirkProfile.clockReadbackSupport", null)
            appendNullable("quirksFromRegistry", null)
            appendNullable("usbSpeedClass", null)
            appendNullable("usbSpeedClassInferred", null)
            appendNullable("synchOverrideApplied", null)
            appendNullable("synchOverrideRejected", null)
            appendNullable("clockResolutionPath", null)
            appendNullable("dacCapabilities", null)
            // identity rows, named when no device is attached (diag.X1).
            appendNullable("duplicateAltNumbers", null)
            appendNullable("boundInterfaceNumber", null)
            appendNullable("boundAlternateSetting", null)
            appendNullable("boundEndpointAddress", null)
            appendNullable("boundEndpointSamplingFreqControl", null)
            appendNullable("boundTerminalType", null)
            return
        }
        appendNullable("vendorId", "0x${d.vendorId.toString(16)}")
        appendNullable("productId", "0x${d.productId.toString(16)}")
        appendNullable("deviceName", d.deviceName)
        appendNullable("audioSpecVersion", "0x${d.audioSpecVersion.toString(16)}")
        appendNullable("altSettingCount", d.altSettingCount)
        appendNullable("chosenAltSetting", d.chosenAltSetting)
        appendNullable("endpointAddress", "0x${d.endpointAddress.toString(16)}")
        appendNullable("feedbackEndpointAddress", "0x${d.feedbackEndpointAddress.toString(16)}")
        appendNullable("captureEndpointAddress", "0x${d.captureEndpointAddress.toString(16)}")
        appendNullable("feedbackMaxPacketSize", d.feedbackMaxPacketSize)
        appendNullable("syncType", d.syncType)
        appendNullable("clockRangeQuerySucceeded", d.clockRangeQuerySucceeded)
        appendNullable("setCurSucceeded", d.setCurSucceeded)
        appendLine("discoveredSampleRates: ${d.discoveredSampleRates.size} entries")
        d.discoveredSampleRates.sorted().forEach { rate -> appendNullable("", rate) }
        appendLine("scanLog: ${d.scanLog.size} entries")
        d.scanLog.forEach { line -> appendNullable("", line) }
        // DeviceQuirkProfile — five-field projection (locked).
        val qp = d.quirkProfile
        appendNullable("quirkProfile.displayName", qp.displayName)
        appendNullable("quirkProfile.postSetCurDelayMs", qp.postSetCurDelayMs)
        appendNullable("postSetCurDelayOverrideMs", postSetCurDelayOverrideMs)
        // The LIVE engine override at export time (not a session fact; see build() KDoc).
        appendNullable("postSetInterfaceDelayOverrideMs", postSetInterfaceDelayOverrideMs)
        appendNullable("quirkProfile.setCurBehavior", qp.setCurBehavior)
        appendNullable("quirkProfile.rateSwitchPrior", qp.rateSwitchPrior)
        appendNullable("quirkProfile.clockReadbackSupport", qp.clockReadbackSupport)
        appendNullable("quirksFromRegistry", d.quirksFromRegistry)
        appendNullable("usbSpeedClass", d.usbSpeedClass)
        appendNullable("usbSpeedClassInferred", d.usbSpeedClassInferred)
        appendNullable("synchOverrideApplied", d.synchOverrideApplied)
        appendNullable("synchOverrideRejected", d.synchOverrideRejected)
        appendNullable("clockResolutionPath", d.clockResolutionPath)
        // DacCapabilities — explicit projection per locked rules.
        val caps = d.dacCapabilities
        if (caps == null) {
            appendNullable("dacCapabilities", null)
        } else {
            appendLine("dacCapabilities: present")
            val dsd = caps.dsdProfile
            appendNullable("dsdProfile.nativeDsdRates", dsd.nativeDsdRates)
            // Every advertised native rate the scanner did NOT credit, with its certain cause (GEOMETRY: the
            // endpoint cannot carry the widest stereo packet; CONTAINER: advertised only in a non-32-bit slot).
            // Always printed, `{}` when nothing was withheld: silence is data.
            appendNullable("dsdProfile.withheldNativeRates", dsd.withheldNativeRates.toSortedMap())
            // Every native rate credited ONLY through alternates whose rate list is the Engine's fallback probe list
            // (the clock range was not read for them). The sacred three still send these (nativeDsdRates above is
            // unchanged); the creed (MODULATED_DSD) leaves them out of its target list. Always printed,
            // `[]` when none: silence is data.
            appendNullable("dsdProfile.fallbackCreditedNativeRates", dsd.fallbackCreditedNativeRates.sortedBy { it.bitRateHz })
            // The alternate the creed (MODULATED_DSD) sends each rate through when an ADVERTISED alternate credits it: rate -> alt / endpoint. It can differ from the alternate the sacred three use for the same rate
            // (they keep the first alternate that credits it), so it is named beside them, never inferred. Always
            // printed, `{}` when no alternate advertised a native rate: silence is data.
            appendNullable(
                "dsdProfile.creedNativeAlternates",
                dsd.advertisedNativeProfiles.toSortedMap()
                    .mapValues { (_, p) -> "alt${p.alternateSetting}/ep0x${p.endpointAddress.toString(16)}" },
            )
            // Device-wide provenance (OR-aggregated over alternates): where the rate list came from. A read clock
            // range is a witness; the fallback probe list is the Engine's guess at what the DAC takes. It is NOT the
            // creed's gate: the creed gates on the per-alternate witness behind the line above.
            appendNullable(
                "dsdProfile.rateListEvidence",
                if (d.clockRangeQuerySucceeded) "clock range read from the device"
                else "fallback probe list (the clock range was not read)",
            )
            appendNullable("dsdProfile.dopCapableRates", dsd.dopCapableRates)
            appendNullable("dsdProfile.nativeProfilesCount", dsd.nativeProfiles.size)
            appendNullable("dsdProfile.dopProfilesCount", dsd.dopProfiles.size)
            appendLine("descriptorProfiles: ${caps.descriptorProfiles.size} alt profiles")
            caps.descriptorProfiles.forEach { dp ->
                // The interface number (two interfaces may carry the
                // same alt number), the sink terminal type and the Pitch Control bit ride the same
                // line. terminalType is named, never elided: `(null)` when it cannot be stated.
                appendNullable(
                    "",
                    "alt=${dp.alternateSetting} formatType=${dp.formatType} " +
                        "bitResolution=${dp.bitResolution} rateCount=${dp.sampleRates.size} " +
                        "iface=${dp.interfaceNumber} " +
                        "terminalType=${TerminalTypeText.render(dp.terminalType)} " +
                        "pitch=${dp.pitchControl}",
                )
                // diag.X1 (Silence Is Data).
                // continuousRange admitted to the per-alt bounded set. Every alt emits:
                // continuous alts: continuousRange: 20000..96000; discrete alts: continuousRange: (null).
                // SEPARATE appendNullable call — NOT concatenated into the composed string above.
                // String interpolation of null IntRange? yields "null", not the required "(null)".
                appendNullable("continuousRange", dp.continuousRange)
                // Only a profile that carries an answering witness prints it.
                dp.answering?.let { appendNullable("", it.exportLine()) }
            }
        }
        // Dossier-only identity rows, in [DEVICE]
        // and NOT in [DEVICE FEATURES] (whose mirror-the-UI KDoc is untouched). Always emitted,
        // whether or not dacCapabilities is present.
        appendNullable(
            "duplicateAltNumbers",
            if (d.duplicateAltNumbers.isEmpty()) "(none)" else d.duplicateAltNumbers.joinToString(", "),
        )
        appendNullable("boundInterfaceNumber", d.boundInterfaceNumber)
        appendNullable("boundAlternateSetting", d.boundAlternateSetting)
        appendNullable("boundEndpointAddress", d.boundEndpointAddress?.let { "0x${it.toString(16)}" })
        appendNullable("boundEndpointSamplingFreqControl", d.boundEndpointSamplingFreqControl)
        appendNullable(
            "boundTerminalType",
            d.boundTerminalType?.let { TerminalTypeText.render(it) },
        )
    }


    /**
     * Emit the DEVICE FEATURES text section per the silence-is-data doctrine (diag.X1).
     *
     * **Null-branch parity:** when [d] is null (no device attached), all three field keys
     * are still emitted with the null token — the section header and field structure are
     * invariant under data-state, per `diag.X1`.
     *
     * **Serialization shape** (mirrors the UI DEVICE FEATURES section):
     * ```
     * [DEVICE FEATURES]
     * hvcCapability: <enum-name> | (null)
     * hvcVolumeRange: <min>…<max> dB step <res> | (null)
     * hvcWitnessSource: LIVE | MEMORY_FALLBACK
     * featureUnitWitnesses: N entries
     *   unitId: N  sourceId: N
     *     channelIndex: N
     *       <CONTROL_NAME>: <READ_ONLY|HOST_PROGRAMMABLE|PRESENT|—>
     *       ...
     *   ...
     * ```
     * The FULL applicable control roster is emitted per channel (all 15 controls under
     * UAC2, the 10 inUac1 controls under UAC1) — exposed controls show their attribute,
     * unexposed controls show "—", mirroring the UI section.
     * Channels with no exposed control are omitted; FUs are always emitted.
     *
     * **hvcWitnessSource**: non-null with a
     * default of [HvcWitnessSource.LIVE], so no null-branch parity is required for this
     * field specifically — it always emits its enum name.
     *
     * All [DeviceDiagnostics] fields in this section are in the
     * bounded reachable graph with null-branch parity (where nullable), so this seam
     * cannot pass on an incomplete emit.
     */
    private fun StringBuilder.appendDeviceFeaturesSection(d: DeviceDiagnostics?) {
        appendLine("[DEVICE FEATURES]")
        if (d == null) {
            appendNullable("hvcCapability", null)
            appendNullable("hvcVolumeRange", null)
            appendLine("hvcWitnessSource: ${HvcWitnessSource.LIVE}")
            appendNullable("featureUnitWitnesses", null)
            return
        }
        appendNullable("hvcCapability", d.hvcCapability)
        val range = d.hvcVolumeRange
        if (range == null) {
            appendNullable("hvcVolumeRange", null)
        } else {
            appendLine("hvcVolumeRange: ${range.usableMinDb}…${range.maxDb} dB step ${range.resDb}")
        }
        appendLine("hvcWitnessSource: ${d.hvcWitnessSource}")
        val witnesses = d.featureUnitWitnesses
        appendLine("featureUnitWitnesses: ${witnesses.size} entries")
        // Full applicable roster per channel, mirroring the UI: exposed controls show
        // their attribute, unexposed controls show "—".
        val isUac2 = d.audioSpecVersion >= 0x0200
        val roster = FeatureUnitControl.entries.filter { isUac2 || it.inUac1 }
        for (fu in witnesses) {
            appendLine("  unitId: ${fu.unitId}  sourceId: ${fu.sourceId}")
            for (ch in fu.channels) {
                if (ch.controls.isEmpty()) continue
                appendLine("    channelIndex: ${ch.channelIndex}")
                for (control in roster) {
                    appendLine("      ${control.name}: ${ch.controls[control]?.name ?: "—"}")
                }
            }
        }
    }


    private fun StringBuilder.appendResamplerSection(rc: ResamplerConfiguration?, inputFramesDropped: Long?) {
        appendLine("[RESAMPLER]")
        if (rc == null) {
            appendNullable("mode", null)
            appendNullable("filterMode", null)
            appendNullable("described", null)
            appendNullable("sourceRateHz", null)
            appendNullable("targetRateHz", null)
            appendNullable("ratio", null)
            appendNullable("stageCount", null)
            appendNullable("tapCount", null)
            appendNullable("passbandEdge", null)
            appendNullable("groupDelayMs", null)
            appendNullable("blockLatencyMs", null)
            appendNullable("spanSourceFrames", null)
            appendNullable("channels", null)
            appendNullable("peakBuildBytes", null)
            appendNullable("passbandRippleDb", null)
            appendNullable("minus3dBHz", null)
            appendNullable("phaseDeviationDeg", null)
            appendNullable("inputFramesDropped", inputFramesDropped)
            return
        }
        // Every figure is the built resampler's own (ResamplerConfiguration.of from the native description); the
        // scalar fields of the retired fixed kernel (phaseCount, tapsPerPhase, passbandFactor, kaiserBeta,
        // windowType) are derived sums, not facts of a stage, and are not exported: the stages are.
        appendNullable("mode", rc.mode)
        appendNullable("filterMode", rc.filterMode)
        appendNullable("described", rc.described)
        appendNullable("sourceRateHz", rc.sourceRateHz)
        appendNullable("targetRateHz", rc.targetRateHz)
        appendNullable("ratio", if (rc.ratioP > 0) "${rc.ratioP}/${rc.ratioQ}" else null)
        appendNullable("stageCount", rc.stages.size)
        rc.stages.forEachIndexed { index, s ->
            appendNullable(
                "stage${index + 1}",
                "${s.kindName()} taps=${s.taps} tapsPerPhase=${s.tapsPerPhase} block=${s.block} " +
                    "rateIn=${s.rateInHz} rateOut=${s.rateOutHz} cut=${s.cut} beta=${s.beta} delayIn=${s.delayInSamples}",
            )
        }
        appendNullable("tapCount", rc.tapCount)
        appendNullable("passbandEdge", rc.passbandEdge()?.let { "%.4f".format(java.util.Locale.ROOT, it) })
        appendNullable("groupDelaySourceFrames", rc.groupDelaySourceFrames)
        appendNullable("groupDelayMs", "%.3f".format(java.util.Locale.ROOT, rc.groupDelayMs))
        appendNullable("blockLatencySourceFrames", rc.blockLatencySourceFrames)
        appendNullable("blockLatencyMs", "%.3f".format(java.util.Locale.ROOT, rc.blockLatencyMs))
        appendNullable("spanSourceFrames", rc.spanSourceFrames)
        // The declared figures (measured passband ripple, -3 dB point, phase deviation): absent where unmeasured.
        appendNullable("passbandRippleDb", rc.passbandRippleDb.takeUnless { it.isNaN() })
        appendNullable("minus3dBHz", rc.minus3dBHz.takeUnless { it.isNaN() })
        appendNullable("phaseDeviationDeg", rc.phaseDeviationDeg.takeUnless { it.isNaN() })
        // channels and peakBuildBytes are the description's: absent without one (a default is not a figure).
        appendNullable("channels", rc.channels.takeIf { rc.described })
        appendNullable("peakBuildBytes", rc.peakBuildBytes.takeIf { rc.described })
        // Input frames the resampler dropped (lost content): the session carrier's count.
        appendNullable("inputFramesDropped", inputFramesDropped)
    }


    /**
     * The per-site clamp counts of the session's ONE carrier ([SessionClipCounts]; count definition on
     * `SessionClipLedger`). A confession, not a tier: nothing here feeds the fidelity aggregation. Silence is data:
     * a null carrier (no session) prints as "null", a zero prints as 0.
     */
    private fun StringBuilder.appendClippingSection(c: com.voxmachinaaudio.player.common.SessionClipCounts?) {
        appendLine("[CLIPPING]")
        appendNullable("clipTotal", c?.total)
        appendNullable("clipDvcClamps", c?.dvcClamps)
        appendNullable("clipHeadroomClamps", c?.headroomClamps)
        appendNullable("clipPackerClamps", c?.packerClamps)
        appendNullable("clipHereticalPackerClamps", c?.hereticalPackerClamps)
        appendNullable("clipHereticalSourceClamps", c?.hereticalSourceClamps)
    }


    private fun StringBuilder.appendOutputPathSection(state: com.voxmachinaaudio.player.engine.output.OutputPathState?) {
        appendLine("[OUTPUT PATH]")
        appendNullable("outputPath", state)
    }


    private fun StringBuilder.appendQueueSection(q: QueueSnapshot?) {
        appendLine("[QUEUE]")
        if (q == null) {
            appendNullable("currentIndex", null)
            appendNullable("queueSize", null)
            appendNullable("currentTrack", null)
            appendNullable("nextTrack", null)
            appendNullable("previousTrack", null)
            appendNullable("repeatMode", null)
            appendNullable("shuffleMode", null)
            appendNullable("transitionPolicy", null)
            appendNullable("prewarmState", null)
            appendNullable("transitionFeasibility", null)
            appendNullable("lastCommitPath", null)
            appendNullable("currentGeneration", null)
            appendNullable("transitionActivity", null)
            appendNullable("displayOrder", null)
            appendNullable("currentDisplayIndex", null)
            return
        }
        appendNullable("currentIndex", q.currentIndex)
        appendNullable("queueSize", q.queueSize)
        appendNullable("currentTrack", projectTrack(q.currentTrack))
        appendNullable("nextTrack", projectTrack(q.nextTrack))
        appendNullable("previousTrack", projectTrack(q.previousTrack))
        appendNullable("repeatMode", q.repeatMode)
        appendNullable("shuffleMode", q.shuffleMode)
        appendNullable("transitionPolicy", q.transitionPolicy)
        appendNullable("prewarmState", q.prewarmState)
        appendNullable("transitionFeasibility", q.transitionFeasibility)
        appendNullable("lastCommitPath", q.lastCommitPath)
        appendNullable("currentGeneration", q.currentGeneration)
        appendNullable("transitionActivity", q.transitionActivity)
        appendNullable("displayOrder", "${q.displayOrder.size} entries")
        appendNullable("currentDisplayIndex", q.currentDisplayIndex)
    }

    private fun projectTrack(
        t: com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackRequest?,
    ): String? {
        if (t == null) return null
        val tail = t.uriString.substringAfterLast('/').ifEmpty { t.uriString }
        return "present id=${t.id} uri=…/$tail"
    }


    private fun StringBuilder.appendCoordinatorSection(
        c: com.voxmachinaaudio.player.engine.coordinator.CoordinatorSnapshot?,
    ) {
        appendLine("[COORDINATOR]")
        if (c == null) {
            appendNullable("coordinator", null)
            return
        }
        appendNullable(
            "coordinator",
            "present hardware=${c.hardwareState} connection=${c.connectionState} " +
                "profile=${c.profileState} session=${c.sessionState}",
        )
    }

    // -----------------------------------------------------------------------
    // [WORKFLOW] — OneFilePlaybackSnapshot (out-of-bounded-set; one-line)
    // -----------------------------------------------------------------------

    private fun StringBuilder.appendWorkflowSection(
        w: com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackSnapshot?,
    ) {
        appendLine("[WORKFLOW]")
        if (w == null) {
            appendNullable("workflow", null)
            return
        }
        appendNullable("workflow", "present state=${w.state}")
    }

    // -----------------------------------------------------------------------
    // [FIDELITY POLICY] — configuredFidelityPolicy (enum scalar)
    // -----------------------------------------------------------------------

    private fun StringBuilder.appendFidelityPolicySection(
        diag: PlaybackDiagnostics,
    ) {
        appendLine("[FIDELITY POLICY]")
        appendNullable("configuredFidelityPolicy", diag.configuredFidelityPolicy)
        // DSD Modulated: the creed's engine-held rate facts and the
        // typed voice's readings. Silence is data: null prints as "null" - except the stored rate, whose
        // null is a MEANING (UNSET: the listener has chosen none, the DAC's lowest applies) and prints as
        // "unset"; the one effective line states what is actually in force and why (stored / cap /
        // DAC-resolved -> effective), derived by the Engine's own derivation, never a copy.
        appendNullable("modulatedStoredRate", diag.modulatedStoredRate?.displayName ?: "unset")
        appendNullable("modulatedRateCap", diag.modulatedRateCap?.displayName)
        val creedDac = diag.device?.dacCapabilities?.dsdProfile
        val dacResolved = com.voxmachinaaudio.player.engine.regime.storedRateOnDac(diag.modulatedStoredRate, creedDac)
        val effective = com.voxmachinaaudio.player.engine.regime.modulatedPickerEffectiveRate(
            diag.modulatedStoredRate, diag.modulatedRateCap, creedDac,
        )
        appendNullable(
            "modulatedEffectiveRate",
            "${effective?.displayName ?: "none"} (stored ${diag.modulatedStoredRate?.displayName ?: "unset"}, " +
                "cap ${diag.modulatedRateCap?.displayName ?: "none"}, DAC-resolved ${dacResolved?.displayName ?: "none"})",
        )
        val watch = diag.modulatorWatch
        appendNullable("modulatorWatchVerdict", watch?.verdict)
        appendNullable("modulatorWatchGated", watch?.gated)
        appendNullable("modulatorWatchSamples", watch?.samples)
        appendNullable("modulatorWatchSpanMs", watch?.spanMs)
        appendNullable("modulatorWatchBusyFraction", watch?.busyFraction?.let { "%.3f".format(java.util.Locale.ROOT, it) })
        appendNullable("modulatorWatchDecoderShare", watch?.decoderShare?.let { "%.3f".format(java.util.Locale.ROOT, it) })
        // The session-cumulative loop-event totals: the counts the typed confessions (E19, E41 non-finite) leave out of their text; the clip count has none.
        appendNullable("modulatorOverloads", watch?.overloads)
        appendNullable("modulatorClips", watch?.clips)
        appendNullable("modulatorNonFinite", watch?.nonFinite)
        val admission = diag.modulatorAdmission
        appendNullable("modulatorAdmissionVerdict", admission?.verdict)
        appendNullable("modulatorAdmissionFillElapsedMs", admission?.fillElapsedMs)
        appendNullable("modulatorAdmissionTimedOut", admission?.timedOut)
        // The load the admission VERDICT used, the window it was measured over, and the whole fill's load beside it.
        appendNullable("modulatorAdmissionLoad", admission?.modulatorLoad?.let { "%.3f".format(java.util.Locale.ROOT, it) })
        appendNullable("modulatorAdmissionLoadWindow", admission?.loadWindow)
        appendNullable("modulatorAdmissionWholeFillLoad", admission?.wholeFillLoad?.let { "%.3f".format(java.util.Locale.ROOT, it) })
    }

    // -----------------------------------------------------------------------
    // [DAEMON] — DaemonState (non-nullable enum)
    // -----------------------------------------------------------------------

    private fun StringBuilder.appendDaemonSection(state: DaemonState) {
        appendLine("[DAEMON]")
        appendNullable("daemonState", state)
    }

    // -----------------------------------------------------------------------
    // [SESSION START] — SessionStartPhase (non-nullable enum;
    // The Seamless Voice)
    // -----------------------------------------------------------------------

    private fun StringBuilder.appendSessionStartSection(phase: SessionStartPhase) {
        appendLine("[SESSION START]")
        appendNullable("sessionStartPhase", phase)
    }

    // -----------------------------------------------------------------------
    // [STREAM STALL] — StreamStallPhase (non-nullable enum)
    // -----------------------------------------------------------------------

    private fun StringBuilder.appendStreamStallSection(phase: StreamStallPhase) {
        appendLine("[STREAM STALL]")
        appendNullable("streamStallPhase", phase)
    }

    // -----------------------------------------------------------------------
    // [LIBRARY] — LibraryResolutionDiagnostics
    // -----------------------------------------------------------------------

    /**
     * Emit the library-resolution and library-availability diagnostic section.
     *
     * `diag.X1`: emits [rootsSkippedUnreachable]
     * always, even when 0. "0" distinguishes "all drives connected" from a field missing
     * from the export. Distinguishes "skipped: drive disconnected" (this field > 0) from
     * "skipped: file missing" (SessionOutcome.SKIPPED at PlaybackQueueCoordinator:742-748).
     *
     * When [resolution] is null, the resolution sub-fields are emitted as (null) per
     * silence-is-data doctrine — the keys are structurally present regardless.
     * The section is bounded reachable graph; field-coverage assertion in
     * `DiagnosticsTextExporterTest` enforces drift detection.
     */
    private fun StringBuilder.appendLibrarySection(
        resolution: LibraryResolutionDiagnostics?,
        rootsSkippedUnreachable: Int,
    ) {
        appendLine("[LIBRARY]")
        // diag.X1: "drive disconnected: N root(s) skipped" — always emitted (silence-is-data).
        // Distinct from per-track "file missing" skip (SessionOutcome.SKIPPED at queue coordinator).
        appendLine("rootsSkippedUnreachable: $rootsSkippedUnreachable")
        appendNullable("originalSongId", resolution?.originalSongId)
        appendNullable("playedSongId", resolution?.playedSongId)
        appendNullable("logicalSongId", resolution?.logicalSongId)
    }

    // -----------------------------------------------------------------------
    // [HVC_SET_CUR] — HVC SET_CUR ring buffer
    // -----------------------------------------------------------------------

    /**
     * Emit the recent HVC SET_CUR history from the engine's ring buffer.
     *
     * Emits the last 32 lines from [hvcSetCurLog] (full ring holds 128; exporting
     * a bounded recent window keeps the diagnostic readable). Each line was written
     * by [HvcVolumeWriter] at SET_CUR dispatch time and carries timestamp, volume,
     * and dispatch context per charter.E4 dual-emission.
     *
     * When [hvcSetCurLog] is empty (no HVC events this session, or DAC has no HVC),
     * emits the section header with a single `(none)` sentinel — silence-is-data,
     * section is structurally present regardless.
     *
     */
    private fun StringBuilder.appendHvcSetCurSection(hvcSetCurLog: List<String>) {
        appendLine("[HVC_SET_CUR]")
        if (hvcSetCurLog.isEmpty()) {
            appendLine("history: (none)")
        } else {
            val recent = if (hvcSetCurLog.size > 32) hvcSetCurLog.takeLast(32) else hvcSetCurLog
            appendLine("totalEvents: ${hvcSetCurLog.size}")
            appendLine("emittedEvents: ${recent.size}")
            recent.forEach { line -> appendLine(line) }
        }
    }
}
