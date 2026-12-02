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

import com.voxmachinaaudio.player.audio.DescriptorProfile
import com.voxmachinaaudio.player.audio.FeedbackDiscoveryState
import com.voxmachinaaudio.player.audio.PayloadFormat
import com.voxmachinaaudio.player.audio.SyncType
import com.voxmachinaaudio.player.audio.TransportConfig
import com.voxmachinaaudio.player.audio.TransportDiagnostics
import com.voxmachinaaudio.player.audio.UsbSpeedClass
import com.voxmachinaaudio.player.audio.device.ClockReadbackSupport
import com.voxmachinaaudio.player.audio.device.DeviceQuirkProfile
import com.voxmachinaaudio.player.audio.device.RateSwitchPrior
import com.voxmachinaaudio.player.audio.device.SetCurBehavior
import com.voxmachinaaudio.player.audio.dsd.DsdCapabilityScanner
import com.voxmachinaaudio.player.audio.dsd.DsdRate
import com.voxmachinaaudio.player.audio.hvc.ChannelControls
import com.voxmachinaaudio.player.common.CodecClass
import com.voxmachinaaudio.player.audio.hvc.ControlPresence
import com.voxmachinaaudio.player.audio.hvc.FeatureUnitControl
import com.voxmachinaaudio.player.audio.hvc.FeatureUnitWitness
import com.voxmachinaaudio.player.audio.hvc.HvcCapability
import com.voxmachinaaudio.player.audio.hvc.HvcVolumeRange
import com.voxmachinaaudio.player.audio.source.PipelineDomain
import com.voxmachinaaudio.player.audio.transform.ResampleMode
import com.voxmachinaaudio.player.doctrine.ModulatedRenderFixtures
import com.voxmachinaaudio.player.engine.coordinator.ConnectionState
import com.voxmachinaaudio.player.engine.coordinator.CoordinatorSessionState
import com.voxmachinaaudio.player.engine.coordinator.CoordinatorSnapshot
import com.voxmachinaaudio.player.engine.coordinator.HardwareState
import com.voxmachinaaudio.player.engine.coordinator.ProfileState
import com.voxmachinaaudio.player.engine.dsp.EqMode
import com.voxmachinaaudio.player.engine.gain.RgSink
import com.voxmachinaaudio.player.engine.output.OutputPathState
import com.voxmachinaaudio.player.engine.policy.TransformationRequirement
import com.voxmachinaaudio.player.engine.queue.QueueDisplayEntry
import com.voxmachinaaudio.player.engine.queue.RepeatMode
import com.voxmachinaaudio.player.engine.queue.ShuffleMode
import com.voxmachinaaudio.player.engine.queue.TransitionCommitPath
import com.voxmachinaaudio.player.engine.queue.TransitionFeasibility
import com.voxmachinaaudio.player.engine.queue.TransitionPolicy
import com.voxmachinaaudio.player.engine.regime.AdmissionCase
import com.voxmachinaaudio.player.engine.regime.ClockProofEvidence
import com.voxmachinaaudio.player.common.FidelityPolicy
import com.voxmachinaaudio.player.engine.regime.RateSwitchOutcome
import com.voxmachinaaudio.player.engine.regime.RateSwitchState
import com.voxmachinaaudio.player.engine.regime.RegimeSelectionSnapshot
import com.voxmachinaaudio.player.engine.session.ClockValidPollResult
import com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackRequest
import com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackSnapshot
import com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

/**
 * Tests for [DiagnosticsTextExporter].
 *
 * Rite of the Spoken Silence — Gate 2.
 *
 * TA1 — what these tests test: that the exhaustive-emission exporter emits
 *       every section header and every key on the bounded reachable graph
 *       for any [PlaybackDiagnostics] state, with `(null)` for unset values
 *       and live values for set ones; that variant fixtures (PcmRender,
 *       DsdRender NATIVE/DOP, regime Selected/Rejected) emit their
 *       variant-specific keys; that every public property on the bounded
 *       graph appears at least once across the fixture set; that the
 *       MainActivity wrapper produces a body byte-identical to the direct
 *       exporter call (excluding the environment-injected header).
 *
 * TA2 — user-observable behavior protected: a consumer reading the exported
 *       diagnostic text (Regent, tester, future Compact session, external
 *       Archmagos) can distinguish "field is genuinely null" from "section
 *       was never emitted" — the silence-is-data doctrine made operational.
 *       New fields landing on diagnostic surfaces cannot silently slip past
 *       the export. The Intent share path and direct exporter path produce
 *       byte-identical bodies, so UI-share matches programmatic capture.
 *
 * TA3 — semantics preserved: structural-stable serialization (keys/sections
 *       invariant under data-state changes); sealed-variant exhaustiveness;
 *       drift-detection invariant on the bounded graph; thin-wrapper
 *       invariant.
 *
 * Rite of the Reported Rate (G1) touched tests: the INV-RR ids in their TA3 lines are the
 * invariants of `memory/completed/campaign_rite_of_the_reported_rate.md` §6.
 */
class DiagnosticsTextExporterTest {

    private val fixedClock: Clock =
        Clock.fixed(Instant.parse("2026-04-30T12:00:00Z"), ZoneOffset.UTC)

    private val testEnvironment = ExportEnvironment(
        versionName = "9.9.9",
        versionCode = 999,
        buildType = "test",
        androidRelease = "TestOS",
        androidSdkInt = 99,
        brand = "Forge",
        model = "TestModel",
    )

    private fun exporter() = DiagnosticsTextExporter(testEnvironment, fixedClock)

    // -----------------------------------------------------------------------
    // Required section headers — EVERY export, every state
    // -----------------------------------------------------------------------

    private val requiredSectionHeaders = listOf(
        "[REGIME]",
        "[SOURCE/RENDER]",
        "[REPLAYGAIN — source tags]",
        "[EQ]",
        "[TRANSPORT CONFIG]",
        "[TRANSPORT]",
        "[CLOCK]",
        "[PACING]",
        "[INTEGRITY]",
        "[DEVICE]",
        "[RESAMPLER]",
        "[CLIPPING]",  // Even Interval G2, G-CLIP / I13b: the session's clip counts (a confession, not a tier)
        "[OUTPUT PATH]",
        "[QUEUE]",
        "[COORDINATOR]",
        "[WORKFLOW]",
        "[FIDELITY POLICY]",
        "[DAEMON]",
        "[SESSION START]",  // Risen Wire Gate 6 (The Seamless Voice)
        "[STREAM STALL]",  // Risen Wire Gate 6 (stall-visibility wave)
        "[LIBRARY]",
        "[SETCUR_WITNESS_HISTORY]",  // Rite of the Reported Rate (G1 — records that survive session teardown)
        "[HVC_SET_CUR]",  // I-V5-DIAGNOSTIC-COMPLETENESS (Rite of the Ceded Gain §G3)
        "[DEVICE FEATURES]",  // I-EXPORTER-GRAPH-EXTENDED (Rite of the Disclosed Faculty G1)
    )

    // -----------------------------------------------------------------------
    // Snapshot fixture: null state — every section + every key emitted
    // -----------------------------------------------------------------------

    /**
     * TA1: builds the export of an empty `PlaybackDiagnostics()` and asserts that every entry of
     *   `requiredSectionHeaders` (now including `[SETCUR_WITNESS_HISTORY]`) appears in the text.
     * TA2: a tester whose session is mid-transition (no source bound, no transport open, no DSP
     *   chain built) still receives a complete export with every section header present,
     *   including the retained sample-rate request records; a missing section is never
     *   mistaken for an engine malfunction.
     * TA3: `diag.X1` (Silence Is Data) at section granularity; `diag.U1` for the
     *   `setCurWitnessHistory` section.
     */
    @Test
    fun `null state emits every section header`() {
        val out = exporter().build(PlaybackDiagnostics())
        for (header in requiredSectionHeaders) {
            assertTrue(
                "Missing section header: $header\nOutput:\n$out",
                out.contains(header),
            )
        }
    }

    /**
     * TA2 (per-test, Magos Juris P2-B 2026-04-30): for the same null-state
     * session, every field key within every section emits its label paired
     * with `(null)` — the consumer can confirm each diagnostic surface was
     * read and found unset, distinct from "the surface was never read." The
     * core silence-is-data property protected by this rite.
     * TA3: silence-is-data invariant at field granularity.
     */
    @Test
    fun `null state emits every per-section key with NULL_TOKEN`() {
        val out = exporter().build(PlaybackDiagnostics())
        val mustEmit = listOf(
            // [REGIME]
            "policy: $NULL_TOKEN",
            "selected: $NULL_TOKEN",
            "selectionLog: $NULL_TOKEN",
            // [SOURCE/RENDER]
            "codec: $NULL_TOKEN",
            "fidelity: $NULL_TOKEN",
            "renderVariant: $NULL_TOKEN",
            // Rite of the Disclosed Envelope — G1. Drift-test envelope field
            // (Logis post-build P2 closure — assert the new field's null emission
            // explicitly so a future removal of appendNullable("envelope", null)
            // would fail this guard, not pass silently).
            "envelope: $NULL_TOKEN",
            // [REPLAYGAIN]
            "replayGain: $NULL_TOKEN",
            // [EQ]
            "eqStatus: ${EqStatus.ABSENT}",
            "mode: $NULL_TOKEN",
            // [TRANSPORT CONFIG]
            "alternateSetting: $NULL_TOKEN",
            "budgetSummary: $NULL_TOKEN",
            // [TRANSPORT]
            "totalFramesWritten: $NULL_TOKEN",
            // [CLOCK]
            "clockReadbackRateHz: $NULL_TOKEN",
            // [PACING]
            "framesEmitted: $NULL_TOKEN",
            "replayGainDb: $NULL_TOKEN",
            // Rite of the Legible Gain (Gate B) — INV-LG-B6 export parity, null branch.
            // PlaybackDiagnostics() default has pacing == null entirely — the exporter's
            // `p == null` branch emits NULL_TOKEN for every PACING key uniformly,
            // independent of PacingDiagnostics.rgSink's own non-null-with-default shape
            // (that default only matters once `p` itself is non-null).
            "loudnessDb: $NULL_TOKEN",
            "rgSink: $NULL_TOKEN",
            // Basshead's Benediction G5 (diag.X1): null-branch parity for the displayed tempered resolution and its DSD mask.
            "temperedDisplay: $NULL_TOKEN",
            "temperedSourceIsDsd: $NULL_TOKEN",
            // [INTEGRITY]
            "transportCrc32: $NULL_TOKEN",
            // [DEVICE]
            "vendorId: $NULL_TOKEN",
            "postSetCurDelayOverrideMs: $NULL_TOKEN",
            "dacCapabilities: $NULL_TOKEN",
            // [DEVICE FEATURES] — I-EXPORTER-GRAPH-EXTENDED (Rite of the Disclosed Faculty G1)
            // Null-branch parity: device==null must still emit all three keys with null token.
            "hvcCapability: $NULL_TOKEN",
            "hvcVolumeRange: $NULL_TOKEN",
            "featureUnitWitnesses: $NULL_TOKEN",
            // [RESAMPLER]
            "tapCount: $NULL_TOKEN",
            "stageCount: $NULL_TOKEN",
            "passbandEdge: $NULL_TOKEN",
            // [CLIPPING] (Even Interval G2)
            "clipTotal: $NULL_TOKEN",
            "clipDvcClamps: $NULL_TOKEN",
            "clipHeadroomClamps: $NULL_TOKEN",
            "clipPackerClamps: $NULL_TOKEN",
            "clipHereticalPackerClamps: $NULL_TOKEN",
            "clipHereticalSourceClamps: $NULL_TOKEN",
            // [OUTPUT PATH]
            "outputPath: $NULL_TOKEN",
            // [QUEUE]
            "currentIndex: $NULL_TOKEN",
            // [COORDINATOR]
            "coordinator: $NULL_TOKEN",
            // [WORKFLOW]
            "workflow: $NULL_TOKEN",
            // [FIDELITY POLICY]
            "configuredFidelityPolicy: $NULL_TOKEN",
            // [DAEMON]
            "daemonState: ${DaemonState.DORMANT}",
            // [SESSION START] — Risen Wire Gate 6 (The Seamless Voice)
            "sessionStartPhase: ${SessionStartPhase.IDLE}",
            // [STREAM STALL] — Risen Wire Gate 6 (stall-visibility wave)
            "streamStallPhase: ${StreamStallPhase.NONE}",
        )
        for (line in mustEmit) {
            assertTrue(
                "Missing line: $line\nOutput:\n$out",
                out.contains(line),
            )
        }
    }

    // -----------------------------------------------------------------------
    // Variant fixtures
    // -----------------------------------------------------------------------

    private fun pcmRender(): RenderTruth.PcmRender = RenderTruth.PcmRender(
        outputSampleRateHz = 48_000,
        outputBitDepth = 24,
        outputChannelCount = 2,
        payloadFormat = PayloadFormat.S24_3LE,
        resamplerMode = ResampleMode.POLYPHASE_WINDOWED_SINC,
        resampleRatio = 48000.0 / 44100.0,
        channelTransforms = listOf(TransformationRequirement.DUPLICATE_MONO_TO_STEREO),
        headroomDb = -4f,
        fidelity = RenderFidelity.LOSSLESS_PROCESSING,
        pipelineDomain = PipelineDomain.FLOAT32,
        digitalVolumeDb = 0f,
        digitalVolumeEnabled = false,
        effectivePreGainDb = -4f,
        preampDb = 0f,
        userHeadroomDb = -4f,
        autoAttenuationDb = 0f,
        packerDitherActive = true,
        programDitherApplied = true, // Honed mode — TPDF actually applied
        gainDitherActive = false,
        dsdOutputRateHz = null,
        dsdIntermediateRateHz = null,
        channelBalanceLeftDb = 0f,
        channelBalanceRightDb = 0f,
        crossfeedActive = false,
        auditoryCompActive = false,
        convolverActive = true,
        convolverIrName = "AutoEQ HD800S",
        convolverIrTaps = 16384,
        convolverPartitions = 64,
        convolverPeakGainDb = -3.5f,
    )

    private fun dsdRender(mode: DsdTransportMode): RenderTruth.DsdRender =
        RenderTruth.DsdRender(
            dsdRateHz = 2_822_400L,
            transportMode = mode,
            channelCount = 2,
            outputSampleRateHz = if (mode == DsdTransportMode.DOP) 176_400 else 352_800,
            fidelity = if (mode == DsdTransportMode.NATIVE) RenderFidelity.BIT_PERFECT else RenderFidelity.LOSSLESS_PROCESSING,
            pipelineDomain = if (mode == DsdTransportMode.NATIVE) PipelineDomain.DSD_NATIVE else PipelineDomain.DOP,
        )

    private fun fullSourceMetadata(): SourceMetadata = SourceMetadata(
        codec = "FLAC",
        codecClass = CodecClass.LOSSLESS,
        sampleRateHz = 44_100,
        bitDepth = 16,
        channelCount = 2,
        durationMs = 240_000L,
        decoderPath = DecoderPath.SOFTWARE_FLAC,
        bitrateKbps = 900,
        replayGain = ReplayGainTags(
            trackGainDb = -6.5f,
            albumGainDb = -7.2f,
            trackPeakLinear = 0.987f,
            albumPeakLinear = 0.991f,
        ),
    )

    /** Rite of the Reported Rate (G1): a VERIFIED UAC1 witness — X then M M, one absence. */
    private fun fullSetCurWitness() = com.voxmachinaaudio.player.engine.session.SetCurWitness(
        requestedRateHz = 44_100,
        setCurRc = 3,
        setCurElapsedMs = 2L,
        settleMs = 50L,
        budgetMs = 500L,
        intervalMs = 25L,
        reads = listOf(
            com.voxmachinaaudio.player.engine.session.SetCurWitnessRead(rawHz = 48_000, elapsedMs = 1L, atMs = 0L),
            com.voxmachinaaudio.player.engine.session.SetCurWitnessRead(rawHz = null, elapsedMs = 1L, atMs = 25L),
            com.voxmachinaaudio.player.engine.session.SetCurWitnessRead(rawHz = 44_100, elapsedMs = 1L, atMs = 50L),
            com.voxmachinaaudio.player.engine.session.SetCurWitnessRead(rawHz = 44_100, elapsedMs = 1L, atMs = 75L),
        ),
        verdict = com.voxmachinaaudio.player.engine.session.SetCurWitnessVerdict.Verified,
    )

    private fun fullPacingDiagnostics(): PacingDiagnostics = PacingDiagnostics(
        framesEmitted = 100_000L,
        targetFrames = 200_000L,
        elapsedMs = 5000L,
        framesPerChunk = 480,
        driftNs = 1234L,
        peakDriftNs = 5678L,
        peakPositiveDriftNs = 3456L,
        positiveDriftOver250usCount = 2L,
        positiveDriftOver500usCount = 1L,
        positiveDriftOver1msCount = 0L,
        positiveDriftOver2msCount = 0L,
        lateChunkCount = 1L,
        emptyReadCount = 0L,
        firstFrameArrivalMs = 12L,
        preRollFrames = 2400L,
        sessionThreadPriority = -16,
        sessionWorkerNicePriority = -19,
        workerTidHandshakeWaitMs = 5L,
        wakeLockHeld = true,
        setCurSucceeded = true,
        setCurResultCode = 4,
        clockReadbackRateHz = 44_100,
        clockReadbackMatch = true,
        clockValidPollResult = ClockValidPollResult.VALID,
        clockValidPollElapsedMs = 12L,
        clockProofState = RateSwitchState.DIGITALLY_CONFIRMED,
        clockProofEvidence = ClockProofEvidence.READBACK_MATCH,
        rateSwitchOutcome = RateSwitchOutcome.PROVEN_SWITCHED,
        provisionalSetCurAttempted = true,
        provisionalSetCurAccepted = true,
        provisionalRequestedRateHz = 44_100,
        selectorControlsIssued = 0,
        selectorControlsFailed = 0,
        setCurWitness = fullSetCurWitness(),
        pipelineDepthFrames = 4800L,
        trackPositionFrames = 100_000L,
        trackDurationFrames = 200_000L,
        trackDeployedFrames = 95_200L,
        trackGeneration = 7L,
        isReservoirStrategy = true,
        integrity = IntegrityDigest(
            transportCrc32 = 0xDEADBEEFL,
            transportBytesHashed = 1_234_567L,
            chunksHashed = 2_572L,
            sourceCrc32 = 0xCAFEBABEL,
            reconciledCrc32 = null,
            status = IntegrityStatus.VERIFIED,
        ),
        replayGainDb = -6.5f,
        // Rite of the Legible Gain (Gate B) — INV-LG-B6 export parity, populated branch.
        loudnessDb = -4.0f,
        rgSink = com.voxmachinaaudio.player.engine.gain.RgSink.HARDWARE,
    )

    private fun fullTransportDiagnostics(): TransportDiagnostics = TransportDiagnostics(
        packetLengthBytes = 384,
        totalBytesWritten = 1_234_567L,
        totalFramesWritten = 100_000L,
        writeCount = 2_572L,
        lastError = "",
        setCurSucceeded = true,
        feedbackDrainActive = true,
        feedbackUrbsSubmitted = 1000L,
        feedbackUrbsReaped = 999L,
        feedbackAnomalies = 0L,
        feedbackLastErrno = 0,
        feedbackRateHz = 44100.5,
        feedbackEmptyReaps = 0L,
        feedbackTrusted = true,
        feedbackConvergenceCount = 32,
        transportStrategy = "RESERVOIR",
        reservoirFillBytes = 524288,
        reservoirLowWaterEvents = 0L,
        reservoirStarvationCount = 0L,
        starvationSilenceFrames = 0L,
        pauseSilenceFrames = 0L,
        seekSilenceFrames = 0L,
        gracefulDrainSilenceFrames = 0L,
        maxAppendStallNs = 1_000_000L,
        maxWorkerReapWaitNs = 500_000L,
        maxWorkerSubmitNs = 250_000L,
        totalWorkerReapWaitNs = 10_000_000L,
        workerBackpressureCount = 0L,
        nativeGainLeft = 1.0f,
        nativeGainRight = 1.0f,
        feedbackRateDeviationPpm = 12,
        drainTimeoutCount = 0L,
        isoFrameErrors = 0L,
        packetClampCount = 3L,
        feedbackWidthArrived = 4,
        feedbackShift = 0,
        feedbackDiscoveryState = FeedbackDiscoveryState.LOCKED,
    )

    private fun fullTransportConfig(): TransportConfig = TransportConfig(
        alternateSetting = 1,
        endpointAddress = 0x01,
        feedbackEndpointAddress = 0x81,
        feedbackMaxPacketSize = 4,
        feedbackEndpointInterval = 4,
        usbSpeedClass = UsbSpeedClass.HIGH,
        syncType = SyncType.ASYNCHRONOUS,
        maxPacketSize = 388,
        bytesPerFrame = 8,
        endpointInterval = 1,
        packetRateHz = 8000,
        nominalPacketLengthBytes = 384,
        budgetSummary = "headroom 12%",
        feedbackWidthRequested = 4,
        postSetInterfaceDelayMs = 175,
    )

    private fun fullResamplerConfig(): ResamplerConfiguration = ResamplerConfiguration(
        mode = ResampleMode.POLYPHASE_WINDOWED_SINC,
        sourceRateHz = 44_100,
        targetRateHz = 48_000,
        filterMode = "MATHEMATICAL",
        stages = listOf(
            ResamplerStageInfo(3, 1, 1, 44_100, 44_100, 1_687, 4_096, 0, 0.98, 9.0, 843.0),
            ResamplerStageInfo(2, 160, 147, 44_100, 48_000, 4_480, 0, 28, 0.5, 8.0, 0.0),
        ),
        groupDelaySourceFrames = 2_000.0,
        blockLatencySourceFrames = 4_096.0,
        groupDelayMs = 2_000.0 * 1000.0 / 44_100.0,
        blockLatencyMs = 4_096.0 * 1000.0 / 44_100.0,
        ratioP = 160,
        ratioQ = 147,
        described = true,
    )

    private fun fullClipCounts() = com.voxmachinaaudio.player.common.SessionClipCounts(
        dvcClamps = 11L, headroomClamps = 2L, packerClamps = 3L, hereticalPackerClamps = 5L, hereticalSourceClamps = 7L,
        resamplerDroppedInputFrames = 4L,
    )

    private fun selectedRegime(): RegimeSelectionSnapshot = RegimeSelectionSnapshot(
        policy = FidelityPolicy.SOURCE_MATCHING,
        selected = true,
        chosenAlternateSetting = 1,
        chosenBitResolution = 24,
        chosenSubslotSize = 3,
        chosenPayloadFormat = "S24_3LE",
        descriptorBitDepth = 24,
        principle = "BIT_PERFECT",
        rejectionReason = null,
        totalCandidates = 4,
        admittedCandidates = 2,
        excludedCandidates = 2,
        selectionLog = listOf("alt 0 admitted", "alt 1 admitted (chosen)"),
        realizedCase = AdmissionCase.NATIVE,
    )

    private fun rejectedRegime(): RegimeSelectionSnapshot = RegimeSelectionSnapshot(
        policy = FidelityPolicy.BIT_PERFECT,
        selected = false,
        chosenAlternateSetting = null,
        chosenBitResolution = null,
        chosenSubslotSize = null,
        chosenPayloadFormat = null,
        descriptorBitDepth = null,
        principle = null,
        rejectionReason = "BIT_PERFECT_RATE_UNREACHABLE",
        totalCandidates = 3,
        admittedCandidates = 0,
        excludedCandidates = 3,
        selectionLog = listOf("alt 0 excluded: rate"),
        realizedCase = null,
    )

    private fun fullDeviceDiagnostics(
        regime: RegimeSelectionSnapshot? = selectedRegime(),
    ): DeviceDiagnostics {
        val quirk = DeviceQuirkProfile(
            vendorId = 0x1234,
            productId = 0x5678,
            displayName = "Test DAC",
            postSetCurDelayMs = 50L,
            clockRangeQueryReliable = true,
            setCurBehavior = SetCurBehavior.REQUIRED,
            stableSampleRatesHz = setOf(44_100, 48_000, 96_000, 192_000),
            rateSwitchPrior = RateSwitchPrior.KNOWN_SWITCHABLE,
            blacklistedAlternateSettings = emptySet(),
            postOpenStabilizationMs = 0L,
            clockReadbackSupport = ClockReadbackSupport.PROBE,
        )
        val descProfile = DescriptorProfile(
            interfaceNumber = 1,
            alternateSetting = 1,
            endpointAddress = 0x01,
            feedbackEndpointAddress = 0x81,
            syncType = SyncType.ASYNCHRONOUS,
            channelCount = 2,
            subslotSize = 3,
            bitResolution = 24,
            maxPacketSize = 388,
            sampleRates = setOf(44_100, 48_000, 96_000, 192_000),
            formatType = DescriptorProfile.FORMAT_TYPE_PCM,
        )
        return DeviceDiagnostics(
            vendorId = 0x1234,
            productId = 0x5678,
            deviceName = "Test DAC",
            audioSpecVersion = 0x0200,
            altSettingCount = 4,
            chosenAltSetting = 1,
            endpointAddress = 0x01,
            feedbackEndpointAddress = 0x81,
            feedbackMaxPacketSize = 4,
            syncType = SyncType.ASYNCHRONOUS,
            clockRangeQuerySucceeded = true,
            setCurSucceeded = true,
            discoveredSampleRates = setOf(44_100, 48_000, 96_000, 192_000),
            scanLog = listOf("UAC2 detected", "alt 1 chosen"),
            quirkProfile = quirk,
            quirksFromRegistry = true,
            regimeSelection = regime,
            usbSpeedClass = UsbSpeedClass.HIGH,
            usbSpeedClassInferred = true,
            dacCapabilities = DacCapabilities(
                dsdProfile = DsdCapabilityScanner.DacDsdProfile(
                    nativeDsdRates = setOf(DsdRate.DSD64),
                    dopCapableRates = setOf(DsdRate.DSD64, DsdRate.DSD128),
                    dopProfiles = mapOf(DsdRate.DSD64 to descProfile),
                    nativeProfiles = mapOf(DsdRate.DSD64 to descProfile),
                    withheldNativeRates = mapOf(DsdRate.DSD512 to DsdCapabilityScanner.WithheldCause.GEOMETRY),
                    fallbackCreditedNativeRates = setOf(DsdRate.DSD256, DsdRate.DSD128),
                    // The creed's alternate for DSD64 differs from the sacred three's (alt 1): alt 7, endpoint 0x0a.
                    advertisedNativeProfiles = mapOf(DsdRate.DSD64 to descProfile.copy(alternateSetting = 7, endpointAddress = 0x0a)),
                ),
                descriptorProfiles = listOf(descProfile),
            ),
            synchOverrideApplied = 0,
            synchOverrideRejected = 0,
            // Rite of the Disclosed Faculty — G1 (I-EXPORTER-GRAPH-EXTENDED).
            hvcCapability = HvcCapability.HVC_CAPABLE_MASTER,
            hvcVolumeRange = HvcVolumeRange(usableMinDb = -60f, maxDb = 0f, resDb = 1f),
            // Rite of the Measured Step — G3b (I-EXPORTER-GRAPH-EXTENDED).
            hvcWitnessSource = com.voxmachinaaudio.player.audio.HvcWitnessSource.MEMORY_FALLBACK,
            featureUnitWitnesses = listOf(
                FeatureUnitWitness(
                    unitId = 5,
                    sourceId = 2,
                    channels = listOf(
                        ChannelControls(
                            channelIndex = 0,
                            controls = mapOf(
                                FeatureUnitControl.MUTE to ControlPresence.HOST_PROGRAMMABLE,
                                FeatureUnitControl.VOLUME to ControlPresence.HOST_PROGRAMMABLE,
                            ),
                        ),
                    ),
                ),
            ),
        )
    }

    private fun fullEqDiagnostics(): EqDiagnostics = EqDiagnostics(
        mode = EqMode.GRAPHIC,
        bandCount = 10,
        activeBandCount = 4,
        peakGainDb = 6f,
        peakGainFrequencyHz = 1000f,
        autoAttenuationDb = -6f,
        preampDb = 0f,
        userHeadroomDb = -4f,
        effectivePreGainDb = -10f,
    )

    private fun fullQueueSnapshot(): QueueSnapshot {
        val track = OneFilePlaybackRequest(
            id = 42L,
            uriString = "content://media/external/audio/media/42",
            displayName = "Test Track",
        )
        return QueueSnapshot(
            currentIndex = 0,
            queueSize = 3,
            currentTrack = track,
            nextTrack = track,
            previousTrack = null,
            repeatMode = RepeatMode.OFF,
            shuffleMode = ShuffleMode.OFF,
            transitionPolicy = TransitionPolicy.PREWARMED_HARD_CUT,
            prewarmState = "IDLE",
            transitionFeasibility = TransitionFeasibility.SAME_RENDER_REGIME,
            lastCommitPath = TransitionCommitPath.SOURCE_SWAP,
            currentGeneration = 5L,
            transitionActivity = TransitionActivityState.INACTIVE,
            displayOrder = listOf(
                QueueDisplayEntry(
                    displayIndex = 0,
                    rawIndex = 0,
                    entryId = 1L,
                    request = track,
                ),
            ),
            currentDisplayIndex = 0,
        )
    }

    private fun populated(
        render: RenderTruth = pcmRender(),
        regime: RegimeSelectionSnapshot? = selectedRegime(),
    ): PlaybackDiagnostics = PlaybackDiagnostics(
        source = fullSourceMetadata(),
        render = render,
        device = fullDeviceDiagnostics(regime),
        resamplerConfig = fullResamplerConfig(),
        clipCounts = fullClipCounts(),
        transportConfig = fullTransportConfig(),
        transport = fullTransportDiagnostics(),
        pacing = fullPacingDiagnostics(),
        coordinator = CoordinatorSnapshot.EMPTY.copy(
            hardwareState = HardwareState.DEVICE_ATTACHED_PERMITTED,
            connectionState = ConnectionState.OPEN,
            profileState = ProfileState.SCANNED,
            sessionState = CoordinatorSessionState.RUNNING,
        ),
        workflow = OneFilePlaybackSnapshot(
            state = OneFilePlaybackState.PLAYING,
            request = null,
            probedFormat = null,
            admissionResult = null,
            transformSummary = null,
            fileDurationMs = 240_000L,
            targetFrames = 200_000L,
            terminalResult = null,
            lastError = null,
        ),
        queue = fullQueueSnapshot(),
        outputPath = OutputPathState.USB_DAC,
        eq = fullEqDiagnostics(),
        eqStatus = EqStatus.ACTIVE,
        configuredFidelityPolicy = FidelityPolicy.SOURCE_MATCHING,
        daemonState = DaemonState.BOUND,
    )

    // -----------------------------------------------------------------------
    // Snapshot fixture: fully-populated state
    // -----------------------------------------------------------------------

    /**
     * TA1: builds the export of the fully-populated fixture and asserts that every entry of
     *   `requiredSectionHeaders` (now including `[SETCUR_WITNESS_HISTORY]`) appears in the text.
     * TA2: a tester exporting while a track plays receives the same complete set of section
     *   headers as one exporting between tracks, including the retained sample-rate request
     *   records, so the dossier is read the same way in both states.
     * TA3: `diag.X1` (Silence Is Data) at section granularity; `diag.U1` for the
     *   `setCurWitnessHistory` section.
     */
    @Test
    fun `populated state emits every section header`() {
        val out = exporter().build(populated())
        for (header in requiredSectionHeaders) {
            assertTrue(
                "Missing section header: $header",
                out.contains(header),
            )
        }
    }

    @Test
    fun `populated state emits real values not NULL_TOKEN for set fields`() {
        val out = exporter().build(populated())
        assertTrue(out.contains("codec: FLAC"))
        assertTrue(out.contains("durationMs: 240000"))
        assertTrue(out.contains("trackGainDb: -6.5"))
        assertTrue(out.contains("albumPeakLinear: 0.991"))
        assertTrue(out.contains("eqStatus: ACTIVE"))
        assertTrue(out.contains("mode: GRAPHIC"))
        assertTrue(out.contains("replayGainDb: -6.5"))
        // Rite of the Legible Gain (Gate B) — INV-LG-B6 export parity, populated branch.
        assertTrue(out.contains("loudnessDb: -4.0"))
        assertTrue(out.contains("rgSink: HARDWARE"))
        assertTrue(out.contains("status: VERIFIED"))
        assertTrue(out.contains("vendorId: 0x1234"))
        assertTrue(out.contains("postSetCurDelayOverrideMs: $NULL_TOKEN"))
        assertTrue(out.contains("dsdProfile.nativeDsdRates"))
        assertTrue(out.contains("dsdProfile.dopProfilesCount: 1"))
        assertTrue(out.contains("descriptorProfiles: 1 alt profiles"))
        assertTrue(out.contains("alt=1 formatType=1 bitResolution=24 rateCount=4"))
        assertTrue(out.contains("daemonState: BOUND"))
    }

    /**
     * TA1 (what tested): the [DEVICE] section prints `dsdProfile.withheldNativeRates` beside `nativeDsdRates`
     *   (here `{DSD512=GEOMETRY}`; `{}` when nothing was withheld) and `dsdProfile.rateListEvidence` as plain
     *   provenance: "clock range read from the device" when clockRangeQuerySucceeded, otherwise "fallback probe
     *   list (the clock range was not read)". It also prints `dsdProfile.fallbackCreditedNativeRates` (here the
     *   two rates credited only through fallback alternates, ascending by bit rate: `[DSD128, DSD256]`; `[]` when
     *   none). It also prints `dsdProfile.creedNativeAlternates`, the alternate and endpoint the creed sends each
     *   advertised rate through (here DSD64 -> alt 7 / endpoint 0xa, distinct from the sacred three's alt 1 in the same
     *   fixture; `{}` when no alternate advertised a native rate).
     * TA2 (user-observable): a support export says why an advertised native rate is not offered (the endpoint
     *   cannot carry it, or the container cannot be sent), which rates the creed leaves out because they were only
     *   guessed, which alternate the creed actually uses for a rate, and whether the DAC's rate list was read or
     *   guessed, instead of leaving a silent gap.
     * TA3 (semantics): F-AK (the withheld record; provenance is NOT a gate); Ergonomicus P1. Mutation mf5 (the
     *   record dropped: an empty map) -> the first assertion fails. F-SL-4 (seal fixup): the rates the creed
     *   leaves out of its target list are named in the export, so a missing creed rung is explained, not silent;
     *   diag.X1 (Silence Is Data: the creed's chosen alternates are printed, `{}` when none, beside their siblings).
     */
    @Test
    fun `the dsd profile prints what was withheld and where the rate list came from`() {
        val read = exporter().build(populated())
        assertTrue(read.contains("dsdProfile.withheldNativeRates: {DSD512=GEOMETRY}"))
        assertTrue(read.contains("dsdProfile.rateListEvidence: clock range read from the device"))
        assertTrue(read.contains("dsdProfile.fallbackCreditedNativeRates: [DSD128, DSD256]"))
        assertTrue(read.contains("dsdProfile.creedNativeAlternates: {DSD64=alt7/ep0xa}"))

        val device = fullDeviceDiagnostics().copy(
            clockRangeQuerySucceeded = false,
            dacCapabilities = fullDeviceDiagnostics().dacCapabilities!!.copy(
                dsdProfile = DsdCapabilityScanner.DacDsdProfile(),
            ),
        )
        val guessed = exporter().build(populated().copy(device = device))
        assertTrue(guessed.contains("dsdProfile.withheldNativeRates: {}"))
        assertTrue(guessed.contains("dsdProfile.fallbackCreditedNativeRates: []"))
        val noneAdvertised = exporter().build(
            populated().copy(
                device = fullDeviceDiagnostics().copy(
                    dacCapabilities = fullDeviceDiagnostics().dacCapabilities!!.copy(
                        dsdProfile = fullDeviceDiagnostics().dacCapabilities!!.dsdProfile.copy(advertisedNativeProfiles = emptyMap()),
                    ),
                ),
            ),
        )
        assertTrue(noneAdvertised.contains("dsdProfile.creedNativeAlternates: {}"))
        assertTrue(guessed.contains("dsdProfile.rateListEvidence: fallback probe list (the clock range was not read)"))
    }

    // -----------------------------------------------------------------------
    // [DEVICE FEATURES] section — I-EXPORTER-GRAPH-EXTENDED
    // (Rite of the Disclosed Faculty G1)
    // -----------------------------------------------------------------------

    /**
     * I-EXPORTER-GRAPH-EXTENDED: populated [DeviceDiagnostics] with all three new fields
     * emits the [DEVICE FEATURES] section with real values, not null tokens.
     */
    @Test
    fun `populated device features section emits hvcCapability hvcVolumeRange and witnesses`() {
        val out = exporter().build(populated())
        assertTrue("[DEVICE FEATURES] header must be present", out.contains("[DEVICE FEATURES]"))
        assertTrue("hvcCapability must emit enum name",
            out.contains("hvcCapability: HVC_CAPABLE_MASTER"))
        assertTrue("hvcVolumeRange must emit range string",
            out.contains("hvcVolumeRange: -60.0…0.0 dB step 1.0"))
        assertTrue("featureUnitWitnesses count must be emitted",
            out.contains("featureUnitWitnesses: 1 entries"))
        assertTrue("FU unitId must be emitted", out.contains("unitId: 5"))
        assertTrue("FU sourceId must be emitted", out.contains("sourceId: 2"))
        assertTrue("channelIndex must be emitted", out.contains("channelIndex: 0"))
        assertTrue("MUTE control must be emitted",
            out.contains("MUTE: HOST_PROGRAMMABLE"))
        assertTrue("VOLUME control must be emitted",
            out.contains("VOLUME: HOST_PROGRAMMABLE"))
        // Full roster (Regent ruling 2026-06-14): an unexposed control — BASS, present in
        // both the UAC1 and UAC2 rosters — emits the em-dash absent marker.
        assertTrue("unexposed control must emit em-dash",
            out.contains("BASS: —"))
    }

    /**
     * I-EXPORTER-GRAPH-EXTENDED null-branch parity: when [DeviceDiagnostics] is null,
     * all three DEVICE FEATURES keys still appear with the null token (diag.X1).
     */
    @Test
    fun `null device emits DEVICE FEATURES section with all three keys as null token`() {
        val out = exporter().build(PlaybackDiagnostics())
        assertTrue("[DEVICE FEATURES] must be present even with null device",
            out.contains("[DEVICE FEATURES]"))
        assertTrue("hvcCapability must emit null token when device is null",
            out.contains("hvcCapability: $NULL_TOKEN"))
        assertTrue("hvcVolumeRange must emit null token when device is null",
            out.contains("hvcVolumeRange: $NULL_TOKEN"))
        assertTrue("featureUnitWitnesses must emit null token when device is null",
            out.contains("featureUnitWitnesses: $NULL_TOKEN"))
    }

    /**
     * I-EXPORTER-GRAPH-EXTENDED: when device is populated but hvcCapability and
     * hvcVolumeRange are null (no HVC), those keys emit null token; featureUnitWitnesses
     * emits "0 entries" when empty.
     */
    @Test
    fun `device with null hvc fields emits null tokens for hvcCapability and hvcVolumeRange`() {
        val device = fullDeviceDiagnostics().copy(
            hvcCapability = null,
            hvcVolumeRange = null,
            featureUnitWitnesses = emptyList(),
        )
        val diag = populated().copy(device = device)
        val out = exporter().build(diag)
        assertTrue("hvcCapability null must emit null token",
            out.contains("hvcCapability: $NULL_TOKEN"))
        assertTrue("hvcVolumeRange null must emit null token",
            out.contains("hvcVolumeRange: $NULL_TOKEN"))
        assertTrue("Empty witness list must emit 0 entries",
            out.contains("featureUnitWitnesses: 0 entries"))
    }

    /**
     * Full-roster amendment (Regent ruling 2026-06-14): a UAC1 device emits the
     * 10-control inUac1 roster — exposed controls show their attribute, unexposed show
     * "—", and the 5 UAC2-only controls are NOT listed (inapplicable to UAC1, not
     * "absent"). Closes the Logis P1 proof gap on the isUac2=false branch.
     */
    @Test
    fun `UAC1 device emits the 10-control roster and excludes UAC2-only controls`() {
        val device = fullDeviceDiagnostics().copy(
            audioSpecVersion = 0x0100,
            featureUnitWitnesses = listOf(
                FeatureUnitWitness(
                    unitId = 1,
                    sourceId = 1,
                    channels = listOf(
                        ChannelControls(
                            channelIndex = 0,
                            controls = mapOf(
                                FeatureUnitControl.MUTE to ControlPresence.PRESENT,
                                // A UAC2-only control deliberately injected — must NOT render on UAC1.
                                FeatureUnitControl.UNDERFLOW to ControlPresence.PRESENT,
                            ),
                        ),
                    ),
                ),
            ),
        )
        val out = exporter().build(populated().copy(device = device))
        assertTrue("inUac1 exposed control must emit", out.contains("MUTE: PRESENT"))
        assertTrue("inUac1 absent control must emit em-dash", out.contains("BASS: —"))
        assertTrue("UAC2-only UNDERFLOW must not appear on a UAC1 device",
            !out.contains("UNDERFLOW:"))
        assertTrue("UAC2-only OVERFLOW must not appear on a UAC1 device",
            !out.contains("OVERFLOW:"))
    }

    @Test
    fun `postSetCurDelayOverrideMs renders alongside quirkProfile delay when set`() {
        val out = exporter().build(populated(), postSetCurDelayOverrideMs = 75L)
        assertTrue(out.contains("quirkProfile.postSetCurDelayMs: 50"))
        assertTrue(out.contains("postSetCurDelayOverrideMs: 75"))
    }

    /**
     * TA1 (what tested): `build(populated(), postSetInterfaceDelayOverrideMs = 200)` emits
     *   `postSetInterfaceDelayOverrideMs: 200` in the [DEVICE] section and nothing named
     *   `postSetInterfaceDelayEffectiveMs` anywhere; with no override (the default call) it
     *   emits `postSetInterfaceDelayOverrideMs: <NULL_TOKEN>`. The populated fixture's
     *   `TransportConfig.postSetInterfaceDelayMs` (175) renders as
     *   `postSetInterfaceDelayMs: 175` inside [TRANSPORT CONFIG], unchanged by the 200 override.
     *
     * TA2 (user-observable): A tester sharing the diagnostics export reads which Interface
     *   Stilling value the engine holds now ([DEVICE], the live override) apart from the
     *   dwell the playing session actually used ([TRANSPORT CONFIG]). A slider moved after
     *   the session opened therefore never rewrites the session's recorded dwell, so a
     *   silent-DAC report (the TC44Grip is silent at exactly 100ms) is read against the
     *   dwell that was in force.
     *
     * TA3 (semantics): Coda campaign doc
     *   `memory/completed/campaign_rite_of_the_measured_idle_coda.md` §8 G2 item 2 (the dwell
     *   export docket) and the Logis P2 that the exported dwell be a per-session fact;
     *   `diag.Dev1` (every exported field traces to what was used); the
     *   `postSetCurDelayOverrideMs` precedent for a live override beside a session value.
     */
    @Test
    fun `session dwell exports in TRANSPORT CONFIG and the live override stays in DEVICE`() {
        val set = exporter().build(populated(), postSetInterfaceDelayOverrideMs = 200)
        assertTrue(sectionBody(set, "[DEVICE]").contains("postSetInterfaceDelayOverrideMs: 200"))
        assertTrue(sectionBody(set, "[TRANSPORT CONFIG]").contains("postSetInterfaceDelayMs: 175"))
        assertFalse(set.contains("postSetInterfaceDelayEffectiveMs"))
        assertFalse(sectionBody(set, "[DEVICE]").contains("postSetInterfaceDelayMs:"))

        val unset = exporter().build(populated())
        assertTrue(sectionBody(unset, "[DEVICE]").contains("postSetInterfaceDelayOverrideMs: $NULL_TOKEN"))
        assertTrue(sectionBody(unset, "[TRANSPORT CONFIG]").contains("postSetInterfaceDelayMs: 175"))
    }

    /**
     * TA1 (what tested): With no session and no device (`PlaybackDiagnostics()`: the
     *   [DEVICE] and [TRANSPORT CONFIG] null branches), `build` still emits
     *   `postSetInterfaceDelayOverrideMs` (the live override's value, or the null token) in
     *   [DEVICE] and `postSetInterfaceDelayMs: <NULL_TOKEN>` in [TRANSPORT CONFIG], the
     *   same keys the live branches carry; and the [TRANSPORT CONFIG] key set is identical
     *   across the null and populated builds.
     *
     * TA2 (user-observable): An export taken with the DAC unplugged still names the
     *   Interface Stilling value the engine holds, and says plainly that no session
     *   recorded a dwell (the null token) rather than omitting the line or inventing a
     *   dwell.
     *
     * TA3 (semantics): `diag.X1` null-branch parity (every live-branch field present in the
     *   null branch; silence is data) and `diag.Dev1`; Coda campaign doc §8 G2 item 2.
     */
    @Test
    fun `postSetInterfaceDelay fields are present in the null branches`() {
        val out = exporter().build(PlaybackDiagnostics(), postSetInterfaceDelayOverrideMs = 175)
        assertTrue(sectionBody(out, "[DEVICE]").contains("postSetInterfaceDelayOverrideMs: 175"))
        assertTrue(sectionBody(out, "[TRANSPORT CONFIG]").contains("postSetInterfaceDelayMs: $NULL_TOKEN"))
        val none = exporter().build(PlaybackDiagnostics())
        assertTrue(sectionBody(none, "[DEVICE]").contains("postSetInterfaceDelayOverrideMs: $NULL_TOKEN"))
        assertEquals(
            sectionKeys(none, "[TRANSPORT CONFIG]"),
            sectionKeys(exporter().build(populated()), "[TRANSPORT CONFIG]"),
        )
    }

    /** The body of the section opened by [header]: from the header to the next `[` section line. */
    private fun sectionBody(out: String, header: String): String {
        val headerIdx = out.indexOf(header)
        require(headerIdx >= 0) { "Section header not found: $header\nOutput:\n$out" }
        val bodyStart = headerIdx + header.length
        val nextHeaderIdx = out.indexOf("\n[", bodyStart)
        return if (nextHeaderIdx >= 0) out.substring(bodyStart, nextHeaderIdx) else out.substring(bodyStart)
    }

    /**
     * TA1 (what tested): The `MainActivity.buildDiagnosticsText` wrapper, given
     *   `postSetInterfaceDelayOverrideMs = 225`, produces a body byte-identical
     *   (past the header) to the direct exporter call with the same override, and that body
     *   carries `postSetInterfaceDelayOverrideMs: 225` in [DEVICE].
     *
     * TA2 (user-observable): The diagnostics a tester shares through the share sheet
     *   carries the live Interface Stilling override; a wrapper that dropped the argument
     *   would export the null token as though the listener had never moved the slider.
     *
     * TA3 (semantics): Thin-wrapper invariant (Rite of the Spoken Silence Gate 2
     *   contract, see the wrapper-equivalence test above) and Coda campaign doc §8 G2
     *   item 2.
     */
    @Test
    fun `wrapper forwards postSetInterfaceDelayOverrideMs to the exporter`() {
        val diag = populated()
        val direct = exporter().build(diag, postSetInterfaceDelayOverrideMs = 225)
        val wrapper = com.voxmachinaaudio.player.buildDiagnosticsText(
            diag,
            postSetInterfaceDelayOverrideMs = 225,
        )
        assertEquals(
            direct.lines().drop(5).joinToString("\n"),
            wrapper.lines().drop(5).joinToString("\n"),
        )
        assertTrue(sectionBody(wrapper, "[DEVICE]").contains("postSetInterfaceDelayOverrideMs: 225"))
    }

    // -----------------------------------------------------------------------
    // Variant fixtures — sealed RenderTruth coverage
    // -----------------------------------------------------------------------

    /**
     * TA2 (per-test, post-Gate-2 fix-pass 2026-04-30): under a PCM render,
     * PCM-specific fields render their values AND DSD-only schema fields
     * still appear with `(null)` — silence-is-data demands no schema field
     * vanish based on which sealed branch is active. A consumer reading a
     * PCM export still sees `dsdRateHz: (null)` and `transportMode: (null)`
     * confirming the schema, never a silent omission.
     */
    @Test
    fun `PcmRender variant emits PCM-specific fields and null-tokens DSD-only fields`() {
        val out = exporter().build(populated(render = pcmRender()))
        assertTrue(out.contains("renderVariant: PcmRender"))
        assertTrue(out.contains("outputSampleRateHz: 48000"))
        assertTrue(out.contains("payloadFormat: S24_3LE"))
        assertTrue(out.contains("convolverIrName: AutoEQ HD800S"))
        assertTrue(out.contains("convolverIrTaps: 16384"))
        // DSD-only fields render with (null), never absent.
        assertTrue(
            "dsdRateHz must appear with (null) under PcmRender variant",
            out.contains("dsdRateHz: $NULL_TOKEN"),
        )
        assertTrue(
            "transportMode must appear with (null) under PcmRender variant",
            out.contains("transportMode: $NULL_TOKEN"),
        )
        assertTrue(
            "channelCount (DsdRender field) must appear with (null) under PcmRender variant",
            out.contains("channelCount: $NULL_TOKEN"),
        )
    }

    /**
     * TA2 (per-test, post-Gate-2 fix-pass 2026-04-30): under a DSD render,
     * DSD-specific fields render their values AND PCM-only schema fields
     * still appear with `(null)` — same silence-is-data invariant in
     * reverse. The consumer reading a DSD export sees the full schema with
     * inactive fields explicitly named.
     */
    @Test
    fun `DsdRender NATIVE variant emits transportMode NATIVE and null-tokens PCM-only fields`() {
        val out = exporter().build(populated(render = dsdRender(DsdTransportMode.NATIVE)))
        assertTrue(out.contains("renderVariant: DsdRender"))
        assertTrue(out.contains("transportMode: NATIVE"))
        assertTrue(out.contains("dsdRateHz: 2822400"))
        // PCM-only fields render with (null), never absent.
        assertTrue(
            "payloadFormat must appear with (null) under DsdRender variant",
            out.contains("payloadFormat: $NULL_TOKEN"),
        )
        assertTrue(
            "convolverActive must appear with (null) under DsdRender variant",
            out.contains("convolverActive: $NULL_TOKEN"),
        )
        assertTrue(
            "channelTransforms must appear with (null) under DsdRender variant",
            out.contains("channelTransforms: $NULL_TOKEN"),
        )
    }

    /**
     * TA1 (what tested): Exports a populated fixture whose render is a [RenderTruth.ModulatedDsdRender]
     *   (DSD256, FLAC 44.1 kHz source, "x64", -6.02 dB, loop order 7, delay trimmed) and asserts
     *   `renderVariant: ModulatedDsdRender`, the wire's facts (`transportMode: NATIVE`, `dsdRateHz:
     *   11289600`), each modulated-only line with its live value, and that a native DsdRender export
     *   carries the same modulated-only keys as the null token (never absent).
     * TA2 (user-observable): A tester's exported dossier states that the session was modulated, from
     *   which source, to which rate, with what chain - and a non-modulated session states those keys as
     *   null rather than leaving a reader to wonder whether they were omitted.
     * TA3 (semantics): `diag.X1` (Silence Is Data) at field granularity and `charter.I` (the readout is
     *   truth). `Doctrine/test_attestation_charter.md`.
     */
    @Test
    fun `ModulatedDsdRender variant emits the wire and the modulated-only fields, others null-token them`() {
        val out = exporter().build(populated(render = ModulatedRenderFixtures.modulated()))
        assertTrue(out.contains("renderVariant: ModulatedDsdRender"))
        assertTrue(out.contains("transportMode: NATIVE"))
        assertTrue(out.contains("dsdRateHz: 11289600"))
        assertTrue(out.contains("modulatedSourceCodec: FLAC"))
        assertTrue(out.contains("modulatedSourceRateHz: 44100"))
        assertTrue(out.contains("modulatorOversampleStage: x64"))
        assertTrue(out.contains("modulatorLoopOrder: 7"))
        assertTrue(out.contains("modulatorLeadingDelayTrimmed: true"))
        assertTrue(Regex("modulatorHeadroomDb: -6\\.02").containsMatchIn(out))

        val native = exporter().build(populated(render = dsdRender(DsdTransportMode.NATIVE)))
        for (key in listOf(
            "modulatedSourceCodec", "modulatedSourceRateHz", "modulatorHeadroomDb",
            "modulatorOversampleStage", "modulatorLoopOrder", "modulatorLeadingDelayTrimmed",
        )) {
            assertTrue("$key must be the null token under a native DsdRender", native.contains("$key: $NULL_TOKEN"))
        }
    }

    /**
     * TA1 (what tested): the exported admission lines are the verdict's own figures (coda C4), through the
     *   one builder the dispatcher publishes with ([com.voxmachinaaudio.player.engine.regime.preAdmissionDiagnostics]):
     *   with a warm-up baseline (process 521 000 000 over produced 500 000 000, baseline 200 000 000 /
     *   200 000 000) the export reads `modulatorAdmissionVerdict: COST_STARVATION`, `modulatorAdmissionLoad:
     *   1.070` (the verdict's own `modulatorLoad`), `modulatorAdmissionLoadWindow: STEADY_EXCLUDING_WARMUP`
     *   and `modulatorAdmissionWholeFillLoad: 1.042`; with a cold-inflated baseline over a steady 0.95 it
     *   reads HEALTHY beside `0.950` (and the whole fill's `1.170`); in the fallback (no baseline, an
     *   overran fill at load 1.0) it reads `1.000` with window `WHOLE_FILL`.
     * TA2 (user-observable): a tester's dossier never shows HEALTHY beside a load of 1.05 or
     *   COST_STARVATION beside 0.98: the load printed is the load that decided, and its window is named.
     * TA3 (semantics): `diag.Dev1` and `diag.X1` (every exported field traces to what was used; silence is
     *   data); coda C4.
     */
    @Test
    fun `the admission lines export the load the verdict used and name its window`() {
        fun export(elapsed: Long, process: Long, baseline: com.voxmachinaaudio.player.engine.regime.ModulatorWarmupBaseline?): Pair<com.voxmachinaaudio.player.engine.regime.ModulatorCostVerdict, String> {
            val verdict = com.voxmachinaaudio.player.engine.regime.evaluatePreAdmission(elapsed, false, 500_000_000L, process, 500_000_000L, 0L, baseline)
            val admission = com.voxmachinaaudio.player.engine.regime.preAdmissionDiagnostics(verdict, elapsed, false, process, 500_000_000L, baseline)
            return verdict to exporter().build(populated().copy(modulatorAdmission = admission))
        }
        val warm = com.voxmachinaaudio.player.engine.regime.ModulatorWarmupBaseline(200_000_000L, 200_000_000L)
        val cold = com.voxmachinaaudio.player.engine.regime.ModulatorWarmupBaseline(300_000_000L, 200_000_000L)

        val (steadyVerdict, steady) = export(560_000_000L, 521_000_000L, warm)
        assertTrue(steadyVerdict is com.voxmachinaaudio.player.engine.regime.ModulatorCostVerdict.CostStarvation)
        assertEquals(1.07, (steadyVerdict as com.voxmachinaaudio.player.engine.regime.ModulatorCostVerdict.CostStarvation).modulatorLoad, 1e-9)
        assertTrue(steady, steady.contains("modulatorAdmissionVerdict: COST_STARVATION"))
        assertTrue(steady, steady.contains("modulatorAdmissionLoad: 1.070"))
        assertTrue(steady, steady.contains("modulatorAdmissionLoadWindow: STEADY_EXCLUDING_WARMUP"))
        assertTrue(steady, steady.contains("modulatorAdmissionWholeFillLoad: 1.042"))

        val (_, coldOut) = export(590_000_000L, 585_000_000L, cold)
        assertTrue(coldOut, coldOut.contains("modulatorAdmissionVerdict: HEALTHY"))
        assertTrue(coldOut, coldOut.contains("modulatorAdmissionLoad: 0.950"))
        assertTrue(coldOut, coldOut.contains("modulatorAdmissionLoadWindow: STEADY_EXCLUDING_WARMUP"))
        assertTrue(coldOut, coldOut.contains("modulatorAdmissionWholeFillLoad: 1.170"))

        val (_, fallback) = export(600_000_001L, 500_000_000L, null)
        assertTrue(fallback, fallback.contains("modulatorAdmissionVerdict: COST_STARVATION"))
        assertTrue(fallback, fallback.contains("modulatorAdmissionLoad: 1.000"))
        assertTrue(fallback, fallback.contains("modulatorAdmissionLoadWindow: WHOLE_FILL"))
    }

    /**
     * TA1 (what tested): An export of a fixture carrying the creed's rate facts (stored DSD256, cap
     *   DSD128), a watch reading (COST_STARVATION, not gated, 31 samples over 3 000 ms, busy 0.8604,
     *   decoder share 0.0123) and an admission witness (UNCERTAIN_STARVATION:NOTHING_PRODUCED, fill 912 ms,
     *   timed out, load null) prints each as a `key: value` line in the [FIDELITY POLICY] section
     *   (`modulatedStoredRate: DSD256`, `modulatedRateCap: DSD128`, `modulatorWatchVerdict:
     *   COST_STARVATION`, `modulatorWatchGated: false`, `modulatorWatchSamples: 31`,
     *   `modulatorWatchSpanMs: 3000`, `modulatorWatchBusyFraction: 0.860`,
     *   `modulatorWatchDecoderShare: 0.012`, the session-cumulative loop-event totals `modulatorOverloads: 4`,
     *   `modulatorClips: 17` and `modulatorNonFinite: 2`, `modulatorAdmissionVerdict`, `modulatorAdmissionFillElapsedMs:
     *   912`, `modulatorAdmissionTimedOut: true`, `modulatorAdmissionLoad: null`) and the Engine's one
     *   derivation as `modulatedEffectiveRate: DSD64 (stored DSD256, cap DSD128, DAC-resolved DSD64)` on the
     *   fixture's DAC (native DSD64 only, so the stored DSD256 resolves DOWN to DSD64 and the cap above it
     *   does not bind); a default fixture prints every one of those keys as the null token (never absent) -
     *   EXCEPT the stored rate, whose null is a meaning and prints `modulatedStoredRate: unset` (the
     *   effective line then reads `DSD64 (stored unset, cap none, DAC-resolved DSD64)`: unset resolves to
     *   the DAC's lowest).
     * TA2 (user-observable): A tester's exported dossier states which rate was chosen, which cap the
     *   Engine placed, what the watch last saw and what the first fill showed - and states "null" rather
     *   than omitting a figure that does not exist; and an unset rate reads "unset", never "null" (the
     *   listener chose none, which is not a missing reading), with the rate actually in force stated beside
     *   its causes.
     * TA3 (semantics): `diag.X1` (Silence Is Data) at field granularity for the typed voice's readings
     *   (Gate 2-B ITEM 8 and ITEM 6: the cap and the watch are published, not only logged); G3 Veritas
     *   R5 (Linguistica P2-5: an unset store printed as the token for a missing reading).
     */
    @Test
    fun `the modulator voice readings are exported and null-token when absent`() {
        val keys = listOf(
            "modulatedRateCap", "modulatorWatchVerdict", "modulatorWatchGated",
            "modulatorWatchSamples", "modulatorWatchSpanMs", "modulatorWatchBusyFraction",
            "modulatorWatchDecoderShare", "modulatorOverloads", "modulatorClips", "modulatorNonFinite",
            "modulatorAdmissionVerdict", "modulatorAdmissionFillElapsedMs",
            "modulatorAdmissionTimedOut", "modulatorAdmissionLoad",
            "modulatorAdmissionLoadWindow", "modulatorAdmissionWholeFillLoad",
        )
        val withVoice = populated().copy(
            modulatedStoredRate = com.voxmachinaaudio.player.audio.dsd.DsdRate.DSD256,
            modulatedRateCap = com.voxmachinaaudio.player.audio.dsd.DsdRate.DSD128,
            modulatorWatch = ModulatorWatchDiagnostics(
                verdict = "COST_STARVATION", gated = false, samples = 31, spanMs = 3_000L,
                busyFraction = 0.8604, decoderShare = 0.0123,
                overloads = 4L, clips = 17L, nonFinite = 2L,
            ),
            modulatorAdmission = ModulatorAdmissionDiagnostics(
                verdict = "UNCERTAIN_STARVATION:NOTHING_PRODUCED", fillElapsedMs = 912L, timedOut = true, modulatorLoad = null,
            ),
        )
        val out = exporter().build(withVoice)
        assertTrue(out.contains("modulatedStoredRate: DSD256"))
        assertTrue(out.contains("modulatedRateCap: DSD128"))
        assertTrue(out, out.contains("modulatedEffectiveRate: DSD64 (stored DSD256, cap DSD128, DAC-resolved DSD64)"))
        assertTrue(out.contains("modulatorWatchVerdict: COST_STARVATION"))
        assertTrue(out.contains("modulatorWatchGated: false"))
        assertTrue(out.contains("modulatorWatchSamples: 31"))
        assertTrue(out.contains("modulatorWatchSpanMs: 3000"))
        assertTrue(out.contains("modulatorWatchBusyFraction: 0.860"))
        assertTrue(out.contains("modulatorWatchDecoderShare: 0.012"))
        assertTrue(out.contains("modulatorOverloads: 4"))
        assertTrue(out.contains("modulatorClips: 17"))
        assertTrue(out.contains("modulatorNonFinite: 2"))
        assertTrue(out.contains("modulatorAdmissionVerdict: UNCERTAIN_STARVATION:NOTHING_PRODUCED"))
        assertTrue(out.contains("modulatorAdmissionFillElapsedMs: 912"))
        assertTrue(out.contains("modulatorAdmissionTimedOut: true"))
        assertTrue(out.contains("modulatorAdmissionLoad: $NULL_TOKEN"))

        val bare = exporter().build(populated())
        for (key in keys) assertTrue("$key must be present as the null token", bare.contains("$key: $NULL_TOKEN"))
        assertTrue("an unset store reads 'unset', not the missing-reading token", bare.contains("modulatedStoredRate: unset"))
        assertFalse(bare.contains("modulatedStoredRate: $NULL_TOKEN"))
        assertTrue(bare, bare.contains("modulatedEffectiveRate: DSD64 (stored unset, cap none, DAC-resolved DSD64)"))
    }

    @Test
    fun `DsdRender DOP variant emits transportMode DOP`() {
        val out = exporter().build(populated(render = dsdRender(DsdTransportMode.DOP)))
        assertTrue(out.contains("transportMode: DOP"))
        assertTrue(out.contains("outputSampleRateHz: 176400"))
    }

    @Test
    fun `null render emits common-field nulls and renderVariant null`() {
        val out = exporter().build(PlaybackDiagnostics(render = null))
        assertTrue(out.contains("fidelity: $NULL_TOKEN"))
        assertTrue(out.contains("renderVariant: $NULL_TOKEN"))
    }

    @Test
    fun `regime-selected fixture emits chosen fields`() {
        val out = exporter().build(populated(regime = selectedRegime()))
        assertTrue(out.contains("selected: true"))
        assertTrue(out.contains("chosenAlternateSetting: 1"))
        assertTrue(out.contains("realizedCase: NATIVE"))
        assertTrue(out.contains("rejectionReason: $NULL_TOKEN"))
        assertTrue(out.contains("alt 0 admitted"))
    }

    @Test
    fun `regime-rejected fixture emits rejection reason and null chosen fields`() {
        val out = exporter().build(populated(regime = rejectedRegime()))
        assertTrue(out.contains("selected: false"))
        assertTrue(out.contains("chosenAlternateSetting: $NULL_TOKEN"))
        assertTrue(out.contains("rejectionReason: BIT_PERFECT_RATE_UNREACHABLE"))
        assertTrue(out.contains("realizedCase: $NULL_TOKEN"))
    }

    // -----------------------------------------------------------------------
    // G2.3 — diag.X1 continuousRange bounded-set extension (Open Range G2)
    // -----------------------------------------------------------------------

    /**
     * diag.X1 (Silence Is Data) proof for the `continuousRange` bounded-set extension.
     *
     * A DacCapabilities with two descriptor profiles is exported:
     *  - alt 1: continuous-range alt (`continuousRange = 20000..96000`) — must emit
     *    `continuousRange: 20000..96000` (IntRange.toString() form).
     *  - alt 2: discrete-only alt (`continuousRange = null`) — MUST emit
     *    `continuousRange: (null)`. Silent omission is forbidden under diag.X1.
     *
     * The `(null)` assertion is the mandatory diag.X1 proof: it demonstrates that
     * the `appendNullable` call (not string interpolation) is used for emission,
     * since string interpolation of a null IntRange? would yield "null", not "(null)".
     *
     * Rite of the Open Range — G2.3. Mandatory audit check-item.
     */
    @Test
    fun `G2_3 continuousRange emits populated value for continuous alt and null token for discrete alt`() {
        val baseProfile = DescriptorProfile(
            interfaceNumber = 1,
            alternateSetting = 1,
            endpointAddress = 0x01,
            feedbackEndpointAddress = 0x81,
            syncType = SyncType.ASYNCHRONOUS,
            channelCount = 2,
            subslotSize = 3,
            bitResolution = 24,
            maxPacketSize = 388,
            sampleRates = setOf(44_100, 48_000, 96_000),
            formatType = DescriptorProfile.FORMAT_TYPE_PCM,
        )
        val continuousAlt = baseProfile.copy(
            alternateSetting = 1,
            continuousRange = 20000..96000,
        )
        val discreteAlt = baseProfile.copy(
            alternateSetting = 2,
            sampleRates = setOf(44_100, 48_000),
            continuousRange = null,
        )
        val caps = DacCapabilities(
            dsdProfile = DsdCapabilityScanner.DacDsdProfile(),
            descriptorProfiles = listOf(continuousAlt, discreteAlt),
        )
        val device = fullDeviceDiagnostics().copy(dacCapabilities = caps)
        val diag = populated().copy(device = device)
        val out = exporter().build(diag)

        // Continuous alt: populated value — IntRange.toString() yields "20000..96000"
        assertTrue(
            "continuous alt must emit continuousRange: 20000..96000\nOutput:\n$out",
            out.contains("continuousRange: 20000..96000"),
        )
        // Discrete alt: explicit null token — mandatory diag.X1 proof
        assertTrue(
            "discrete alt must emit continuousRange: $NULL_TOKEN (diag.X1 — silent omission forbidden)\nOutput:\n$out",
            out.contains("continuousRange: $NULL_TOKEN"),
        )
    }

    // -----------------------------------------------------------------------
    // In-band sentinel rendering
    // -----------------------------------------------------------------------

    /**
     * TA2 (per-test, Magos Juris P2-B 2026-04-30): a tester reading
     * `sessionWorkerNicePriority: -2147483648` without prior knowledge of the
     * `Int.MIN_VALUE` sentinel cannot decode it as "unset" rather than "kernel
     * granted catastrophically wrong priority." The annotation suffix
     * `[sentinel: unset]` makes the meaning self-describing — preserves
     * `diag.P4` (no fabrication) while remaining consumer-decodable.
     * TA3: in-band sentinel preservation per locked rule 10.
     */
    @Test
    fun `Int_MIN_VALUE sessionWorkerNicePriority renders with sentinel annotation`() {
        val pacing = PacingDiagnostics(
            framesEmitted = 0L, targetFrames = 0L, elapsedMs = 0L,
            framesPerChunk = 0, driftNs = 0L, peakDriftNs = 0L,
            peakPositiveDriftNs = 0L, positiveDriftOver250usCount = 0L,
            positiveDriftOver500usCount = 0L, positiveDriftOver1msCount = 0L,
            positiveDriftOver2msCount = 0L, lateChunkCount = 0L,
            emptyReadCount = 0L, firstFrameArrivalMs = null, preRollFrames = 0L,
            sessionThreadPriority = 0, wakeLockHeld = false,
        )
        val out = exporter().build(PlaybackDiagnostics(pacing = pacing))
        assertTrue(
            out.contains("sessionWorkerNicePriority: ${Int.MIN_VALUE} [sentinel: unset]"),
        )
        assertTrue(
            out.contains("workerTidHandshakeWaitMs: -1 [sentinel: non-USB/pre-open]"),
        )
    }

    /**
     * TA2 (per-test, Magos Juris P2-B 2026-04-30): for an all-zero impulse
     * response (silent convolver), `convolverPeakGainDb = Float.NEGATIVE_INFINITY`
     * is a real value, not an absence. The export renders it as `-Infinity`
     * verbatim — the tester sees the silent-convolver state honestly rather
     * than as `(null)` (which would imply the field was never computed) or
     * `NaN` (which would imply a numeric error).
     * TA3: locked projection rule 11; sentinel-as-real-value preservation.
     */
    /**
     * TA1 (what tested): Exports a PcmRender with `channelConformFixedGain` true and the default false through the real
     *   exporter; requires the line "channelConformFixedGain: true" / "false" beside channelTransforms.
     * TA2 (user-observable): A listener's exported diagnostics state whether the Wide fixed-gain conform shaped the
     *   channels, so the log agrees with the Pipeline Card.
     * TA3 (semantics): Chosen Measure I-6; locked projection (every render truth field is exported or null-collapsed).
     */
    @Test
    fun `channelConformFixedGain is exported beside channelTransforms`() {
        val on = exporter().build(populated(render = pcmRender().copy(channelConformFixedGain = true)))
        assertTrue(on, on.contains("channelConformFixedGain: true"))
        val off = exporter().build(populated(render = pcmRender()))
        assertTrue(off, off.contains("channelConformFixedGain: false"))
    }

    @Test
    fun `Float NEGATIVE_INFINITY convolverPeakGainDb renders verbatim`() {
        val render = pcmRender().copy(convolverPeakGainDb = Float.NEGATIVE_INFINITY)
        val out = exporter().build(populated(render = render))
        assertTrue(
            "Expected '-Infinity' for all-zero IR, found:\n$out",
            out.contains("convolverPeakGainDb: -Infinity"),
        )
    }

    // -----------------------------------------------------------------------
    // Rite of the Stated Room G2 — the cut, stated in the export (F-WR2 (a), SR-I5)
    // -----------------------------------------------------------------------

    private fun exportedValue(out: String, key: String): String {
        val line = out.lineSequence().firstOrNull { it.startsWith("$key: ") }
        assertNotNull("export carries a '$key' line:\n$out", line)
        return line!!.substringAfter(": ").trim()
    }

    // TA1: a 48k IR of 40,000 frames kept at 65,536 taps in a 192k session (outputSampleRateHz 192,000): yield 160,000 > 65,536, so the export says convolverIrFileFrames 40000,
    //   convolverIrSourceRateHz 48000, convolverRoomCut true, convolverKeptMs 65,536 / 192,000 * 1000 = 341.3333, convolverFileMs 40,000 / 48,000 * 1000 = 833.3333 (each within 0.001).
    // TA2: a tester reading the dossier sees both durations and the verdict, the same as the card and the DSP screen state.
    // TA3: SR-I5 on the export lane; one function (irKeptRoom) derives the verdict for the card, the screen and the export.
    @Test
    fun `a cut IR exports its facts, the verdict and both durations`() {
        val render = pcmRender().copy(
            outputSampleRateHz = 192_000,
            convolverIrTaps = 65_536,
            convolverIrFileFrames = 40_000,
            convolverIrSourceRateHz = 48_000,
        )
        val out = exporter().build(populated(render = render))
        assertEquals("40000", exportedValue(out, "convolverIrFileFrames"))
        assertEquals("48000", exportedValue(out, "convolverIrSourceRateHz"))
        assertEquals("true", exportedValue(out, "convolverRoomCut"))
        assertEquals(341.3333, exportedValue(out, "convolverKeptMs").toDouble(), 1e-3)
        assertEquals(833.3333, exportedValue(out, "convolverFileMs").toDouble(), 1e-3)
    }

    // TA1: an IR that fits exports convolverRoomCut false and no cut: 44.1k x 4,096 frames kept at 4,459 taps in a 48k session (yield ceil(655,360 / 147) = 4,459): false;
    //   convolverKeptMs 4,459 / 48,000 * 1000 = 92.896, convolverFileMs 4,096 / 44,100 * 1000 = 92.880 (the room is whole; the two durations are its own facts, not a cut).
    //   The same IR in a 96k session where the kept taps are 8,917 (yield ceil(4,096 * 96,000 / 44,100) = ceil(8,916.7) = 8,917): still false.
    // TA2: the export never calls a whole room cut.
    // TA3: SR-I5 (the converse). Mutation: convolverRoomCut true whenever the rates differ -> the pin fails.
    @Test
    fun `an IR that fits exports no cut`() {
        val render = pcmRender().copy(
            outputSampleRateHz = 48_000,
            convolverIrTaps = 4_459,
            convolverIrFileFrames = 4_096,
            convolverIrSourceRateHz = 44_100,
        )
        val out = exporter().build(populated(render = render))
        assertEquals("false", exportedValue(out, "convolverRoomCut"))
        assertEquals(92.896, exportedValue(out, "convolverKeptMs").toDouble(), 1e-3)
        // Stated Room G3 (P2-2): the file's figure is on the kept kernel's clock: its yield 4,459 / 48,000 * 1000 = 92.8958 ms (not 4,096 / 44,100 = 92.880): a whole room's two durations agree.
        assertEquals(92.8958, exportedValue(out, "convolverFileMs").toDouble(), 1e-3)
        val at96 = exporter().build(populated(render = render.copy(outputSampleRateHz = 96_000, convolverIrTaps = 8_917)))
        assertEquals("false", exportedValue(at96, "convolverRoomCut"))
    }

    // TA1: the export's verdict is taken at the SESSION rate: the same 48k x 40,000-frame IR kept at 65,536 taps is cut in a 192k session (yield 160,000) and NOT cut in a 48k session
    //   if its taps were the whole 40,000 (yield 40,000): false. (Taps 40,000 at 48k is the whole file.)
    // TA2: the export reads the rate the room plays at, not the file's.
    // TA3: SR-I5; the seam from PcmRender.outputSampleRateHz into irKeptRoom's finalRateHz. Mutation: finalRate taken from convolverIrSourceRateHz -> the 192k case reads false (65,536 < 40,000 is false) -> a pin fails.
    @Test
    fun `the export judges the cut at the output sample rate`() {
        val base = pcmRender().copy(convolverIrFileFrames = 40_000, convolverIrSourceRateHz = 48_000)
        val at192 = exporter().build(populated(render = base.copy(outputSampleRateHz = 192_000, convolverIrTaps = 65_536)))
        assertEquals("true", exportedValue(at192, "convolverRoomCut"))
        val at48 = exporter().build(populated(render = base.copy(outputSampleRateHz = 48_000, convolverIrTaps = 40_000)))
        assertEquals("false", exportedValue(at48, "convolverRoomCut"))
    }

    // TA1: no convolver (every convolver fact null), and a PARTIAL carry (frames present, source rate null), export the null token on all five cut keys; never a guess, never a missing line.
    //   The DSD / null-render branch is pinned by the null-state key test above (the five keys appear with (null)).
    // TA2: silence is data: an absent room is stated as absent.
    // TA3: diag.X1 (Silence Is Data); SR-I5 does not accuse what it cannot measure.
    @Test
    fun `no convolver, or a partial carry, exports the null token on every cut key`() {
        val keys = listOf("convolverIrFileFrames", "convolverIrSourceRateHz", "convolverRoomCut", "convolverKeptMs", "convolverFileMs")
        val none = pcmRender().copy(
            convolverActive = false, convolverIrName = null, convolverIrTaps = null, convolverPartitions = null, convolverPeakGainDb = null,
            convolverIrFileFrames = null, convolverIrSourceRateHz = null,
        )
        val outNone = exporter().build(populated(render = none))
        for (k in keys) assertEquals("$k with no convolver", NULL_TOKEN, exportedValue(outNone, k))
        val partial = pcmRender().copy(convolverIrFileFrames = 40_000, convolverIrSourceRateHz = null)
        val outPartial = exporter().build(populated(render = partial))
        assertEquals("40000", exportedValue(outPartial, "convolverIrFileFrames"))
        for (k in listOf("convolverIrSourceRateHz", "convolverRoomCut", "convolverKeptMs", "convolverFileMs"))
            assertEquals("$k with a partial carry", NULL_TOKEN, exportedValue(outPartial, k))
    }

    // TA1: Stated Room G3 (F-SR3): the export carries `convolverPeakGainHz` in the LIVE branch beside the dB: a PcmRender with dB 2.5 and Hz 4,699.5 exports "convolverPeakGainHz: 4699.5" (Float.toString of a value exact in binary); 6,000 exports "6000.0";
    //   a silent kernel (dB -Infinity, Hz null) exports the null token for the Hz and "-Infinity" for the dB; a render with no convolver exports the null token.
    // TA2: a tester reads the frequency of the peak the card and the DSP screen state. TA3: SR-I6, production item 4 (the key in both branches).
    @Test
    fun `the peak frequency key is exported beside the peak gain`() {
        val live = exporter().build(populated(render = pcmRender().copy(convolverPeakGainDb = 2.5f, convolverPeakGainHz = 4_699.5f)))
        assertEquals("4699.5", exportedValue(live, "convolverPeakGainHz"))
        assertEquals("6000.0", exportedValue(exporter().build(populated(render = pcmRender().copy(convolverPeakGainHz = 6_000f))), "convolverPeakGainHz"))
        val silent = exporter().build(populated(render = pcmRender().copy(convolverPeakGainDb = Float.NEGATIVE_INFINITY, convolverPeakGainHz = null)))
        assertEquals("-Infinity", exportedValue(silent, "convolverPeakGainDb"))
        assertEquals(NULL_TOKEN, exportedValue(silent, "convolverPeakGainHz"))
        val none = exporter().build(populated(render = pcmRender().copy(convolverActive = false, convolverPeakGainDb = null, convolverPeakGainHz = null)))
        assertEquals(NULL_TOKEN, exportedValue(none, "convolverPeakGainHz"))
    }

    // TA1: the key is present, as the null token, in the NON-PCM placeholder branch (a DSD render, and a null render): the schema never loses a key.
    // TA3: production item 4 (":306" parity pin).
    @Test
    fun `the peak frequency key is present as null for a DSD render and for no render`() {
        assertEquals(NULL_TOKEN, exportedValue(exporter().build(populated(render = dsdRender(DsdTransportMode.NATIVE))), "convolverPeakGainHz"))
        assertEquals(NULL_TOKEN, exportedValue(exporter().build(PlaybackDiagnostics()), "convolverPeakGainHz"))
    }

    // -----------------------------------------------------------------------
    // ReplayGain section — whole-object null collapse
    // -----------------------------------------------------------------------

    /**
     * TA2 (per-test, Magos Juris P2-B 2026-04-30): when the source carries
     * no ReplayGain tags (or the source path doesn't support them, e.g. DSD),
     * the export honors the production-model collapse — single
     * `replayGain: (null)` line, no fabricated four-field expansion. Consumer
     * cannot misread "all-NaN" as "all-zero" or vice versa, because the
     * production model itself does not preserve that distinction.
     * TA3: locked projection rule 6; production-model-honoring serialization.
     */
    @Test
    fun `null replayGain emits single line under REPLAYGAIN section`() {
        val s = fullSourceMetadata().copy(replayGain = null)
        val out = exporter().build(PlaybackDiagnostics(source = s))
        assertTrue(out.contains("[REPLAYGAIN — source tags]\nreplayGain: $NULL_TOKEN"))
        assertFalse("No per-field expansion when whole-object null", out.contains("trackGainDb:"))
    }

    @Test
    fun `partial replayGain tags emit per-field nulls for absent tags`() {
        val s = fullSourceMetadata().copy(
            replayGain = ReplayGainTags(
                trackGainDb = -3f,
                albumGainDb = null,
                trackPeakLinear = null,
                albumPeakLinear = null,
            ),
        )
        val out = exporter().build(PlaybackDiagnostics(source = s))
        assertTrue(out.contains("trackGainDb: -3.0"))
        assertTrue(out.contains("albumGainDb: $NULL_TOKEN"))
        assertTrue(out.contains("trackPeakLinear: $NULL_TOKEN"))
    }

    // -----------------------------------------------------------------------
    // Field-coverage assertion — drift detection (TA3) via data-class toString
    // -----------------------------------------------------------------------

    /**
     * Drift-detection on the bounded reachable graph. Walks each primary type's
     * `toString()` (Kotlin data classes emit `Type(prop=value, prop=value, ...)`)
     * to derive the property names without requiring `kotlin-reflect` at test
     * runtime. Asserts every public property name appears at least once across
     * the variant fixture set.
     *
     * TA1: builds five exports (empty, PCM-selected, native DSD, DoP, rejected regime), derives
     *   the property names of each sample instance in the bounded graph from its `toString()`,
     *   and asserts every name (or its `projectionAliases` entry; this rite added the
     *   `setCurWitness` and `setCurWitnessHistory` aliases and the `PacingDiagnostics` /
     *   `PlaybackDiagnostics` fixtures that carry them) appears somewhere in the exports.
     * TA2: future field additions to any diagnostic surface in the bounded graph cannot
     *   silently slip past the export; a tester's dossier always names every field the Engine
     *   carries, so a new fact is never present in the app yet absent from the text.
     * TA3: drift-detection invariant on the bounded graph (`diag.X1`, Silence Is Data).
     */
    @Test
    fun `every public property on bounded reachable graph is emitted across fixture set`() {
        val outputs = listOf(
            exporter().build(PlaybackDiagnostics()),
            exporter().build(populated(render = pcmRender(), regime = selectedRegime())),
            exporter().build(populated(render = dsdRender(DsdTransportMode.NATIVE))),
            exporter().build(populated(render = dsdRender(DsdTransportMode.DOP))),
            // Rite of the Shaped Bit, Gate 2-A: the modulated variant joins the fixture set so its
            // modulated-only properties are held to the same emission drift test.
            exporter().build(populated(render = ModulatedRenderFixtures.modulated())),
            exporter().build(populated(regime = rejectedRegime())),
        ).joinToString("\n=====\n")

        val sampleInstances: List<Any> = listOf(
            // PlaybackDiagnostics itself — drift on top-level fields
            // (post-Gate-2 P2 fix-pass 2026-04-30): a new defaulted top-level
            // field added to PlaybackDiagnostics must trigger this assertion
            // unless the exporter handles it.
            PlaybackDiagnostics(),
            fullSourceMetadata(),
            ReplayGainTags(trackGainDb = -1f, albumGainDb = -1f, trackPeakLinear = 0.5f, albumPeakLinear = 0.5f),
            pcmRender(),
            dsdRender(DsdTransportMode.NATIVE),
            ModulatedRenderFixtures.modulated(),
            fullDeviceDiagnostics(),
            fullTransportDiagnostics(),
            fullTransportConfig(),
            fullPacingDiagnostics(),
            IntegrityDigest(transportCrc32 = 0L, transportBytesHashed = 0L, chunksHashed = 0L, sourceCrc32 = 0L, status = IntegrityStatus.VERIFIED),
            fullEqDiagnostics(),
            fullResamplerConfig(),
            fullClipCounts(),
            selectedRegime(),
            DacCapabilities(
                dsdProfile = DsdCapabilityScanner.DacDsdProfile(),
                descriptorProfiles = emptyList(),
            ),
            // Rite of Collation Gate 2 — library resolution diagnostic carrier.
            // A populated instance proves all three songId fields are emitted by
            // the [LIBRARY] section. Drift detection: a new field on this struct
            // must be paired with an exporter update.
            LibraryResolutionDiagnostics(
                originalSongId = 1L,
                playedSongId = 2L,
                logicalSongId = 3L,
            ),
        )

        // Property names projected to non-mirroring labels per locked rules.
        val projectionAliases: Map<String, List<String>> = mapOf(
            // ModulatedDsdRender (Rite of the Shaped Bit, Gate 2-A): the wire projects as the DSD
            // transport facts; the modulated-only facts carry a `modulator` / `modulated` prefix.
            "wire" to listOf("dsdRateHz:"),
            "oversampleStage" to listOf("modulatorOversampleStage:"),
            "loopOrder" to listOf("modulatorLoopOrder:"),
            "leadingDelayTrimmed" to listOf("modulatorLeadingDelayTrimmed:"),
            // PlaybackDiagnostics.modulatorWatch / modulatorAdmission (Gate 2-B) expand as flat keys
            // under [FIDELITY POLICY]; each is proven by its verdict key.
            "modulatorWatch" to listOf("modulatorWatchVerdict:"),
            "modulatorAdmission" to listOf("modulatorAdmissionVerdict:"),
            // PlaybackDiagnostics top-level fields project to section headers
            // or to nested struct expansion. Each top-level field is proven
            // present by either its own section header or the nested-struct
            // header it expands into.
            "source" to listOf("[SOURCE/RENDER]"),
            "render" to listOf("renderVariant:"),
            "device" to listOf("[DEVICE]"),
            "resamplerConfig" to listOf("[RESAMPLER]"),
            // Even Interval G2 (G-CLIP / I13b): the carrier projects to the [CLIPPING] section; each site carries a `clip` prefix.
            "clipCounts" to listOf("[CLIPPING]"),
            "dvcClamps" to listOf("clipDvcClamps:"),
            "headroomClamps" to listOf("clipHeadroomClamps:"),
            "packerClamps" to listOf("clipPackerClamps:"),
            "hereticalPackerClamps" to listOf("clipHereticalPackerClamps:"),
            "hereticalSourceClamps" to listOf("clipHereticalSourceClamps:"),
            "resamplerDroppedInputFrames" to listOf("inputFramesDropped:"),   // lives under [RESAMPLER], not [CLIPPING]
            // TransportDiagnostics.dvcClampCount is the transport's reading of the same native counter; the carrier folds it in at the
            // publisher and the export prints the folded figure once, as clipDvcClamps (not twice under two names).
            "dvcClampCount" to listOf("clipDvcClamps:"),
            // ResamplerConfiguration, Even Interval G2: the stage list projects to stageCount + stageN lines; the ratio to one `ratio` key.
            "stages" to listOf("stageCount:"),
            "ratioP" to listOf("ratio:"),
            "ratioQ" to listOf("ratio:"),
            "transportConfig" to listOf("[TRANSPORT CONFIG]"),
            "transport" to listOf("[TRANSPORT]"),
            "pacing" to listOf("[PACING]"),
            "coordinator" to listOf("[COORDINATOR]"),
            "workflow" to listOf("[WORKFLOW]"),
            "queue" to listOf("[QUEUE]"),
            "outputPath" to listOf("[OUTPUT PATH]"),
            "eq" to listOf("[EQ]"),
            "eqStatus" to listOf("eqStatus:"),
            "configuredFidelityPolicy" to listOf("[FIDELITY POLICY]"),
            "daemonState" to listOf("[DAEMON]"),
            // Rite of Collation Gate 2: top-level field projects to [LIBRARY]
            // section header. Per-field labels (originalSongId, playedSongId,
            // logicalSongId) are matched by the default `${key}:` rule.
            "libraryResolution" to listOf("[LIBRARY]"),
            // Nested-type aliases.
            "dsdProfile" to listOf(
                "dsdProfile.nativeDsdRates", "dsdProfile.dopCapableRates",
                "dsdProfile.nativeProfilesCount", "dsdProfile.dopProfilesCount",
                "dsdProfile.withheldNativeRates", "dsdProfile.rateListEvidence",
                "dsdProfile.fallbackCreditedNativeRates", "dsdProfile.creedNativeAlternates",
            ),
            "descriptorProfiles" to listOf("descriptorProfiles:"),
            // DeviceDiagnostics.quirkProfile is expanded as the locked
            // five-field projection under the [DEVICE] section
            // (quirkProfile.displayName, .postSetCurDelayMs, .setCurBehavior,
            // .rateSwitchPrior, .clockReadbackSupport).
            "quirkProfile" to listOf("quirkProfile.displayName"),
            // DeviceDiagnostics.regimeSelection is expanded as a flat field
            // block under the [REGIME] section header. Its presence is
            // proven by the [REGIME] header itself plus its scalar fields
            // (e.g. policy:, selected:).
            "regimeSelection" to listOf("[REGIME]"),
            // PacingDiagnostics.integrity is expanded as a flat field block
            // under the [INTEGRITY] section header (transportCrc32, etc.).
            "integrity" to listOf("[INTEGRITY]"),
            // PacingDiagnostics.setCurWitness (Rite of the Reported Rate G1) is expanded
            // as eleven flat `witness*` keys inside [CLOCK]; proven by its verdict key.
            "setCurWitness" to listOf("witnessVerdict:"),
            // PlaybackDiagnostics.setCurWitnessHistory (Reported Rate G1): its own section.
            "setCurWitnessHistory" to listOf("[SETCUR_WITNESS_HISTORY]"),
        )

        // The retired fixed kernel's derived scalars (sums and maxima across stages, not facts of a stage) are NOT exported: the stages are.
        // Their absence is pinned by `the resampler section prints the built stages and none of the retired scalars`.
        val retiredScalars = setOf("phaseCount", "tapsPerPhase", "passbandFactor", "kaiserBeta", "windowType")
        // SourceMetadata.sampleEncoding is deliberately NOT exported: lock L5 of the Rite of the Stated Encoding
        // (memory/completed/campaign_rite_of_the_stated_encoding.md:38) puts the export OUT of scope.
        val missing = mutableListOf<String>()
        for (instance in sampleInstances) {
            val props = extractPropertyNames(instance)
            for (key in props) {
                if (instance is ResamplerConfiguration && key in retiredScalars) continue
                if (instance is SourceMetadata && key == "sampleEncoding") continue
                val needles = projectionAliases[key] ?: listOf("$key:")
                val seen = needles.any { outputs.contains(it) }
                if (!seen) {
                    missing += "${instance::class.simpleName}.$key (looked for: $needles)"
                }
            }
        }
        assertTrue(
            "Bounded-graph properties never emitted (drift):\n${missing.joinToString("\n")}",
            missing.isEmpty(),
        )
    }

    // TA1: the populated fixture (two stages, 44.1 -> 48, described) exports: mode/filterMode/described true; sourceRateHz 44100, targetRateHz 48000; ratio 160/147; stageCount 2; stage1 =
    //   "FFT lowpass taps=1687 tapsPerPhase=0 block=4096 rateIn=44100 rateOut=44100 cut=0.98 beta=9.0 delayIn=843.0", stage2 = "Polyphase 160/147 taps=4480 tapsPerPhase=28 ..." ; tapCount 6167;
    //   passbandEdge 0.9600 (0.98 * 44100 / 22050 - 1); groupDelaySourceFrames 2000.0; groupDelayMs 45.351; blockLatencySourceFrames 4096.0; blockLatencyMs 92.880 (hand-checked: 2000000/44100,
    //   4096000/44100). NONE of the retired keys (phaseCount:, tapsPerPhase: as a section key, passbandFactor:, kaiserBeta:, windowType:) appears as a line key in the section. An undescribed
    //   configuration prints stageCount 0 and passbandEdge as the null token, never an invented figure.
    // TA2: a tester's export names the cascade that played, stage by stage, with the figures the native layer built.
    // TA3: DiagnosticsTextExporter [RESAMPLER] (G2 section 2.4); diag.X1 (silence is data).
    @Test
    fun `the resampler section prints the built stages and none of the retired scalars`() {
        val text = exporter().build(populated())
        val section = text.substringAfter("[RESAMPLER]\n").substringBefore("\n[")
        val lines = section.lines().associate { l -> l.substringBefore(":").trim() to l.substringAfter(":", "").trim() }
        assertEquals("true", lines["described"])
        assertEquals("44100", lines["sourceRateHz"]); assertEquals("48000", lines["targetRateHz"])
        assertEquals("160/147", lines["ratio"])
        assertEquals("2", lines["stageCount"])
        assertEquals("FFT lowpass taps=1687 tapsPerPhase=0 block=4096 rateIn=44100 rateOut=44100 cut=0.98 beta=9.0 delayIn=843.0", lines["stage1"])
        assertTrue(lines["stage2"]!!.startsWith("Polyphase 160/147 taps=4480 tapsPerPhase=28 "))
        assertEquals("6167", lines["tapCount"])
        assertEquals("0.9600", lines["passbandEdge"])
        assertEquals("2000.0", lines["groupDelaySourceFrames"]); assertEquals("45.351", lines["groupDelayMs"])
        assertEquals("4096.0", lines["blockLatencySourceFrames"]); assertEquals("92.880", lines["blockLatencyMs"])
        for (gone in listOf("phaseCount", "passbandFactor", "kaiserBeta", "windowType")) assertFalse("$gone must be gone", lines.containsKey(gone))
        assertFalse(lines.containsKey("tapsPerPhase"))

        val bare = exporter().build(populated().copy(resamplerConfig = ResamplerConfiguration(
            mode = ResampleMode.POLYPHASE_WINDOWED_SINC,
            sourceRateHz = 44_100, targetRateHz = 48_000, filterMode = "BRICKWALL",
        )))
        val bareSection = bare.substringAfter("[RESAMPLER]\n").substringBefore("\n[")
        assertTrue(bareSection.contains("described: false"))
        assertTrue(bareSection.contains("stageCount: 0"))
        assertTrue(bareSection.contains("passbandEdge: $NULL_TOKEN"))
        assertTrue(bareSection.contains("filterMode: BRICKWALL"))
    }

    // TA1: the resampler's dropped input reaches the export under [RESAMPLER]: with a carrier holding 4 dropped input frames the section contains the line "inputFramesDropped: 4"; with a zero carrier
    //   "inputFramesDropped: 0" (a zero is data); with a null carrier the null token; and the [CLIPPING] section carries no clipResamplerDroppedInputFrames key.
    // TA2: a tester sees whether the resampler lost any of the file's frames (a hole in the audio that nothing else reports), beside the filter that did it.
    // TA3: DiagnosticsTextExporter [RESAMPLER] inputFramesDropped; SessionClipCounts.resamplerDroppedInputFrames.
    @Test
    fun `the dropped input frames are exported under the resampler section`() {
        fun res(c: com.voxmachinaaudio.player.common.SessionClipCounts?) = exporter().build(populated().copy(clipCounts = c)).substringAfter("[RESAMPLER]\n").substringBefore("\n[")
        assertTrue(res(fullClipCounts()).contains("inputFramesDropped: 4"))
        assertTrue(res(com.voxmachinaaudio.player.common.SessionClipCounts()).contains("inputFramesDropped: 0"))
        assertTrue(res(null).contains("inputFramesDropped: $NULL_TOKEN"))
        assertFalse(exporter().build(populated()).contains("clipResamplerDroppedInputFrames"))
    }

    // TA1: the exporter prints the LIVE lane's clip ledger: with useLiveClipCounts = false (the engine plays) the [CLIPPING] and [RESAMPLER] lines are the engine carrier's (dvc 11, dropped 4); with
    //   useLiveClipCounts = true and a heretical ledger reading (dvc 91, packer 2, dropped 9) they are THAT ledger's (clipDvcClamps: 91, clipTotal: 93, inputFramesDropped: 9) and none of the engine's
    //   (no "clipDvcClamps: 11"); with useLiveClipCounts = true and no ledger reading (null) every clip key and inputFramesDropped read the null token, NEVER the engine's stale counts.
    // TA2: a listener on the heretical lane who exports diagnostics must read their own session's clamps and lost frames; the engine's counts belong to a session that is not playing, and a stale
    //   figure there would blame, or absolve, the wrong lane.
    // TA3: DiagnosticsTextExporter.build(useLiveClipCounts, liveClipCounts); AdvancedDiagnosticsScreen picks hereticalClipCounts when hereticalActive (the same rule on screen; a composable, pinned by this export rule).
    @Test
    fun `the exporter prints the heretical ledger while that lane plays and the engine's otherwise`() {
        val her = com.voxmachinaaudio.player.common.SessionClipCounts(dvcClamps = 91L, packerClamps = 2L, resamplerDroppedInputFrames = 9L)
        val engine = exporter().build(populated(), useLiveClipCounts = false, liveClipCounts = her)
        assertTrue(engine.contains("clipDvcClamps: 11") && engine.contains("inputFramesDropped: 4"))
        assertFalse(engine.contains("clipDvcClamps: 91"))
        val live = exporter().build(populated(), useLiveClipCounts = true, liveClipCounts = her)
        assertTrue(live.contains("clipDvcClamps: 91") && live.contains("clipTotal: 93") && live.contains("inputFramesDropped: 9"))
        assertFalse(live.contains("clipDvcClamps: 11") || live.contains("inputFramesDropped: 4"))
        val none = exporter().build(populated(), useLiveClipCounts = true, liveClipCounts = null)
        assertTrue(none.contains("clipDvcClamps: $NULL_TOKEN") && none.contains("inputFramesDropped: $NULL_TOKEN"))
        assertFalse(none.contains("clipDvcClamps: 11"))
    }

    // TA1: the DECLARED FIGURES reach the export: a described MINIMUM_PHASE configuration carrying ripple 0.0012 dB, a -3 dB point of 21900 Hz and a phase deviation of 326.608 degrees prints the three
    //   lines passbandRippleDb: 0.0012, minus3dBHz: 21900.0, phaseDeviationDeg: 326.608 in [RESAMPLER]; the same configuration with NaN figures (a pair outside S) prints the null token on all three
    //   (unmeasured is absent, not zero); a null configuration prints the null token on all three.
    // TA2: a tester reading the export sees the filter's declared passband and phase as the Engine measured them, and never a zero standing for "nobody measured this pair".
    // TA3: DiagnosticsTextExporter [RESAMPLER] (declared figures, describe v3 slots [15..17]); "NEVER hide truth".
    @Test
    fun `the declared figures are exported and an unmeasured pair exports the null token`() {
        fun rc(ripple: Double, f3: Double, phase: Double) = ResamplerConfiguration(
            mode = ResampleMode.POLYPHASE_WINDOWED_SINC, sourceRateHz = 44_100, targetRateHz = 48_000, filterMode = "MINIMUM_PHASE", described = true,
            passbandRippleDb = ripple, minus3dBHz = f3, phaseDeviationDeg = phase,
        )
        fun sec(c: ResamplerConfiguration?) = exporter().build(populated().copy(resamplerConfig = c)).substringAfter("[RESAMPLER]\n").substringBefore("\n[")
        val measured = sec(rc(0.0012, 21_900.0, 326.608))
        assertTrue(measured, measured.contains("passbandRippleDb: 0.0012"))
        assertTrue(measured, measured.contains("minus3dBHz: 21900.0"))
        assertTrue(measured, measured.contains("phaseDeviationDeg: 326.608"))
        val unmeasured = sec(rc(Double.NaN, Double.NaN, Double.NaN))
        for (k in listOf("passbandRippleDb", "minus3dBHz", "phaseDeviationDeg")) assertTrue("$k: $unmeasured", unmeasured.contains("$k: $NULL_TOKEN"))
        val none = sec(null)
        for (k in listOf("passbandRippleDb", "minus3dBHz", "phaseDeviationDeg")) assertTrue("$k: $none", none.contains("$k: $NULL_TOKEN"))
    }

    // TA1: the [CLIPPING] section prints the carrier's total and every site: for dvc 11, headroom 2, packer 3, heretical packer 5, heretical source 7 (and 4 resampler-dropped input frames in the carrier) the lines read clipTotal: 28, clipDvcClamps: 11,
    //   clipHeadroomClamps: 2, clipPackerClamps: 3, clipHereticalPackerClamps: 5, clipHereticalSourceClamps: 7 and NO clipResamplerDroppedInputFrames line (the key moved to [RESAMPLER] inputFramesDropped; the total stays 28); an all-zero carrier prints zeros (a zero is data), and a null carrier prints the null token on
    //   every key. The tier fields are untouched by the carrier: the same fixture without the carrier differs ONLY in the [CLIPPING] section (the exports are equal once that section and the [RESAMPLER] inputFramesDropped line, the carrier's other projection, are cut out).
    // TA2: a tester can see whether a session clamped, and where; lost content is a different harm and is not folded into the clamp section.
    // TA3: DiagnosticsTextExporter [CLIPPING] (I13b); a confession, not a tier.
    @Test
    fun `the clipping section prints every site and moves nothing else`() {
        val with = exporter().build(populated())
        val sec = with.substringAfter("[CLIPPING]\n").substringBefore("\n[")
        assertEquals(
            listOf("clipTotal: 28", "clipDvcClamps: 11", "clipHeadroomClamps: 2", "clipPackerClamps: 3", "clipHereticalPackerClamps: 5", "clipHereticalSourceClamps: 7"),
            sec.trim().lines().map { it.trim() },
        )
        val zero = exporter().build(populated().copy(clipCounts = com.voxmachinaaudio.player.common.SessionClipCounts()))
        assertTrue(zero.substringAfter("[CLIPPING]\n").substringBefore("\n[").contains("clipTotal: 0"))
        val none = exporter().build(populated().copy(clipCounts = null))
        assertEquals(6, Regex("clip\\w+: " + Regex.escape(NULL_TOKEN)).findAll(none.substringAfter("[CLIPPING]\n").substringBefore("\n[")).count())
        fun cut(t: String) = t.replace(Regex("\\[CLIPPING\\]\\n.*?\\n(?=\\[)", RegexOption.DOT_MATCHES_ALL), "").replace(Regex("inputFramesDropped: [^\\n]*\\n"), "")   // [RESAMPLER] inputFramesDropped is the carrier's other projection
        assertEquals(cut(none), cut(with))
    }

    /**
     * Extract top-level property names from a Kotlin data-class `toString()`
     * of the form `Type(name1=value1, name2=value2, ...)`, respecting nested
     * parens/brackets so values containing `,` or `=` don't split a property.
     */
    private fun extractPropertyNames(instance: Any): List<String> {
        val s = instance.toString()
        val open = s.indexOf('(')
        if (open < 0 || !s.endsWith(')')) return emptyList()
        val body = s.substring(open + 1, s.length - 1)
        val names = mutableListOf<String>()
        var depth = 0
        val current = StringBuilder()
        for (ch in body) {
            when (ch) {
                '(', '[', '{' -> { depth++; current.append(ch) }
                ')', ']', '}' -> { depth--; current.append(ch) }
                ',' -> if (depth == 0) {
                    captureName(current.toString(), names)
                    current.clear()
                } else current.append(ch)
                else -> current.append(ch)
            }
        }
        if (current.isNotEmpty()) captureName(current.toString(), names)
        return names
    }

    private fun captureName(segment: String, names: MutableList<String>) {
        val eq = segment.indexOf('=')
        if (eq <= 0) return
        names += segment.substring(0, eq).trim()
    }

    // -----------------------------------------------------------------------
    // Wrapper-vs-direct equivalence — diagnostic-body byte-identical
    // -----------------------------------------------------------------------

    /**
     * TA2 (per-test, post-Gate-2 fix-pass 2026-04-30): a tester sharing via the
     * `MainActivity` Intent path receives the same diagnostic body as a
     * direct exporter consumer would. **This test calls the actual
     * `MainActivity.buildDiagnosticsText` wrapper** (an `internal` top-level
     * function, callable from JVM unit tests in the same module) and asserts
     * its body matches a direct exporter call. A future refactor that injects
     * logic into the wrapper (filtering fields, reformatting lines, swapping
     * the exporter, dropping `postSetCurDelayOverrideMs` forwarding) fails
     * this test before the regression reaches the share sheet.
     *
     * Header lines (timestamp, app version, device) are excluded from the
     * equivalence assertion because the wrapper reads `BuildConfig` and
     * `android.os.Build` live, while the direct call uses the fixture
     * environment — preflight ruling: diagnostic-body byte-identical, header
     * tested separately.
     *
     * TA3: thin-wrapper invariant per the campaign's Gate 2 contract; no
     * structural logic in the wrapper beyond `ExportEnvironment` construction
     * + `DiagnosticsTextExporter(env).build(diag, override)` delegation.
     */
    @Test
    fun `wrapper produces body byte-identical to direct exporter call excluding header`() {
        val diag = populated()
        // Direct call via fixture environment.
        val direct = exporter().build(diag, postSetCurDelayOverrideMs = 75L)
        // Actual wrapper at MainActivity.buildDiagnosticsText (internal top-level).
        val wrapper = com.voxmachinaaudio.player.buildDiagnosticsText(
            diag,
            postSetCurDelayOverrideMs = 75L,
        )
        val directBody = direct.lines().drop(5).joinToString("\n")
        val wrapperBody = wrapper.lines().drop(5).joinToString("\n")
        assertEquals(directBody, wrapperBody)
    }

    @Test
    fun `header is environment-injected and deterministic under fixed clock`() {
        val out = exporter().build(PlaybackDiagnostics())
        val header = out.lines().take(5)
        assertEquals("=== Vox Machina Diagnostics ===", header[0])
        assertEquals("Timestamp: 2026-04-30T12:00:00Z", header[1])
        assertEquals("App: 9.9.9 (999) test", header[2])
        assertEquals("Android: TestOS (API 99)", header[3])
        assertEquals("Device: Forge TestModel", header[4])
    }

    @Test
    fun `output terminates with newline`() {
        val out = exporter().build(PlaybackDiagnostics())
        assertNotNull(out)
        assertTrue("Output must end with newline", out.endsWith("\n"))
    }

    // -----------------------------------------------------------------------
    // [LIBRARY] section — rootsSkippedUnreachable emission (H5, Juris [P2])
    // diag.X1: "drive disconnected: N root(s) skipped" — always emitted.
    // -----------------------------------------------------------------------

    /**
     * H5 (Juris [P2]): the [LIBRARY] section always emits `rootsSkippedUnreachable:`,
     * even when the count is 0. Guards the silence-is-data emission against future removal
     * of the `appendLine("rootsSkippedUnreachable: ...")` call in [appendLibrarySection].
     *
     * diag.X1: "0" distinguishes "all drives connected" from a field missing from the export.
     * A consumer reading "rootsSkippedUnreachable: 0" knows every root was probed and reached.
     * A missing key is not the same as a zero.
     */
    @Test
    fun `LIBRARY section always emits rootsSkippedUnreachable including when zero`() {
        // Null-state: rootsSkippedUnreachable defaults to 0 on PlaybackDiagnostics.
        val out = exporter().build(PlaybackDiagnostics())
        assertTrue(
            "[LIBRARY] section must be present",
            out.contains("[LIBRARY]"),
        )
        assertTrue(
            "rootsSkippedUnreachable: must be emitted even when 0 (diag.X1 — silence-is-data)",
            out.contains("rootsSkippedUnreachable:"),
        )
        assertTrue(
            "rootsSkippedUnreachable: 0 must render when no roots are skipped",
            out.contains("rootsSkippedUnreachable: 0"),
        )
    }

    /**
     * H5 (Juris [P2]): when [PlaybackDiagnostics.rootsSkippedUnreachable] is non-zero,
     * the count renders correctly in the export. Asserts that the count is forwarded from
     * the diagnostics struct to the emitted line — a future removal of the forwarding call
     * at DiagnosticsTextExporter would cause this to emit 0 instead of the real count.
     */
    @Test
    fun `LIBRARY section emits non-zero rootsSkippedUnreachable count`() {
        val diag = PlaybackDiagnostics(rootsSkippedUnreachable = 3)
        val out = exporter().build(diag)
        assertTrue(
            "rootsSkippedUnreachable: 3 must render when 3 roots were skipped",
            out.contains("rootsSkippedUnreachable: 3"),
        )
    }

    // -----------------------------------------------------------------------
    // [HVC_SET_CUR] section — I-V5-DIAGNOSTIC-COMPLETENESS
    // (Rite of the Ceded Gain §G3)
    // -----------------------------------------------------------------------

    @Test
    fun `HVC_SET_CUR section emits sentinel when no log entries provided`() {
        val out = exporter().build(PlaybackDiagnostics(), hvcSetCurLog = emptyList())
        assertTrue("HVC_SET_CUR header must be present", out.contains("[HVC_SET_CUR]"))
        assertTrue("Empty log must emit (none) sentinel", out.contains("history: (none)"))
    }

    @Test
    fun `HVC_SET_CUR section emits all lines when fewer than 32 entries`() {
        val log = listOf("event-0", "event-1", "event-2")
        val out = exporter().build(PlaybackDiagnostics(), hvcSetCurLog = log)
        assertTrue(out.contains("[HVC_SET_CUR]"))
        assertTrue(out.contains("event-0"))
        assertTrue(out.contains("event-1"))
        assertTrue(out.contains("event-2"))
        assertFalse("No (none) sentinel when log is non-empty", out.contains("history: (none)"))
    }

    @Test
    fun `HVC_SET_CUR section emits last 32 lines when more than 32 provided`() {
        val log = (0 until 50).map { "event-$it" }
        val out = exporter().build(PlaybackDiagnostics(), hvcSetCurLog = log)
        assertTrue(out.contains("[HVC_SET_CUR]"))
        // Last 32 entries: indices 18..49 should appear.
        assertTrue("event-18 should be in the emitted window", out.contains("event-18"))
        assertTrue("event-49 should be in the emitted window", out.contains("event-49"))
        // First entries outside the window should NOT appear.
        assertFalse("event-0 should be outside the 32-entry window", out.contains("event-0\n"))
        assertFalse("event-17 should be outside the 32-entry window", out.contains("event-17\n"))
    }

    @Test
    fun `HVC_SET_CUR section emits totalEvents and emittedEvents counts`() {
        val log = (0 until 40).map { "entry-$it" }
        val out = exporter().build(PlaybackDiagnostics(), hvcSetCurLog = log)
        assertTrue("totalEvents count must be emitted", out.contains("totalEvents: 40"))
        assertTrue("emittedEvents count must be emitted (capped at 32)", out.contains("emittedEvents: 32"))
    }

    @Test
    fun `HVC_SET_CUR section emits all lines when exactly 32 provided`() {
        val log = (0 until 32).map { "exact-$it" }
        val out = exporter().build(PlaybackDiagnostics(), hvcSetCurLog = log)
        assertTrue(out.contains("[HVC_SET_CUR]"))
        assertTrue(out.contains("totalEvents: 32"))
        assertTrue(out.contains("emittedEvents: 32"))
        assertTrue(out.contains("exact-0"))
        assertTrue(out.contains("exact-31"))
    }

    // -----------------------------------------------------------------------
    // Rite of the Fresh Witness — B3/T4: truthful witness on every snapshot
    // path (INV-5). The exporter itself has no notion of "error path" — it
    // only ever sees a PacingDiagnostics instance. These tests prove it
    // renders the ten clock-adjacent fields identically regardless of
    // which PacedStreamingSession snapshot site (periodic or catch-block
    // error path) produced the values, and that the [CLOCK] section's key
    // set does not drift between the null branch and the populated branch.
    // -----------------------------------------------------------------------

    /**
     * An error-path-shaped PacingDiagnostics — as PSS's catch-block snapshot
     * now produces per B3 — carries non-default values in all ten
     * clock-adjacent fields. The exporter renders each one verbatim; none
     * silently falls back to a default-shaped export. `uac1RateSwitchAcceptedHz`
     * and `clockReadbackMatch` are asserted explicitly: they are the two
     * fields rev3's B3 omitted (folded into rev4 — see campaign
     * doc §13) and are exactly the fields a UAC1_SWITCHED session faulting
     * mid-stream would otherwise export as lies (`0` / `$NULL_TOKEN`).
     *
     * TA1: copies `fullPacingDiagnostics()` with non-default values for the ten fields of the
     *   INV-5 pin and asserts each renders: `setCurSucceeded`, `setCurResultCode`,
     *   `selectorControlsIssued`, `selectorControlsFailed`, `uac1RateSwitchAcceptedHz`,
     *   `clockReadbackRateHz`, `clockReadbackMatch`, `clockValidPollResult`,
     *   `clockValidPollElapsedMs` and `setCurWitness` (the tenth, added by the Rite of the
     *   Reported Rate G1, rendered as the `witness*` keys; asserted here by its requested
     *   rate). Nine are write-once session fields; `clockReadbackMatch` is derived from
     *   `clockReadbackRateHz` at both snapshot sites in `PacedStreamingSession`.
     * TA2: a dossier exported after a session faulted mid-stream shows the same clock truth a
     *   clean ending would have shown, never a default-shaped export that hides the fault.
     * TA3: INV-5 of the Rite of the Fresh Witness (the error-path snapshot carries what the
     *   periodic one carries) widened to ten fields by INV-RR-1.2 (no lie window).
     */
    @Test
    fun `error-path-shaped pacing diagnostics renders all ten clock-adjacent fields`() {
        val errorPathPacing = fullPacingDiagnostics().copy(
            setCurSucceeded = true,
            setCurResultCode = 7,
            selectorControlsIssued = 3,
            selectorControlsFailed = 2,
            uac1RateSwitchAcceptedHz = 48_000,
            clockReadbackRateHz = 96_000,
            clockReadbackMatch = false,
            clockValidPollResult = ClockValidPollResult.VALID,
            clockValidPollElapsedMs = 77L,
            setCurWitness = fullSetCurWitness().copy(requestedRateHz = 96_000),
        )
        val out = exporter().build(populated().copy(pacing = errorPathPacing))
        assertTrue(out.contains("setCurSucceeded: true"))
        assertTrue(out.contains("setCurResultCode: 7"))
        assertTrue(out.contains("selectorControlsIssued: 3"))
        assertTrue(out.contains("selectorControlsFailed: 2"))
        assertTrue(
            "uac1RateSwitchAcceptedHz must render the non-default value (rev3 B3 omission)",
            out.contains("uac1RateSwitchAcceptedHz: 48000"),
        )
        assertTrue(
            "clockReadbackMatch must render the non-default value (rev3 B3 omission)",
            out.contains("clockReadbackMatch: false"),
        )
        assertTrue(out.contains("clockReadbackRateHz: 96000"))
        assertTrue(out.contains("clockValidPollResult: VALID"))
        assertTrue(out.contains("clockValidPollElapsedMs: 77"))
        assertTrue("the tenth field, the witness record, renders", out.contains("witnessRequestedRateHz: 96000"))
    }

    /** Extracts the set of field-name keys (text before `: `) rendered inside one
     *  named section of an exporter body — from the line after [header] up to
     *  (not including) the next `\n[` section boundary, or end of string. */
    private fun sectionKeys(out: String, header: String): Set<String> {
        val headerIdx = out.indexOf(header)
        require(headerIdx >= 0) { "Section header not found: $header\nOutput:\n$out" }
        val bodyStart = headerIdx + header.length
        val nextHeaderIdx = out.indexOf("\n[", bodyStart)
        val body = if (nextHeaderIdx >= 0) out.substring(bodyStart, nextHeaderIdx) else out.substring(bodyStart)
        return body.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .map { it.substringBefore(": ") }
            .toSet()
    }

    // -----------------------------------------------------------------------
    // Rite of the Discerned Cadence — B5: the four feedback-interpretation
    // fields (one static in [TRANSPORT CONFIG], three periodic in [TRANSPORT]).
    // -----------------------------------------------------------------------

    /**
     * Populated-branch proof: all four B5 fields render their real values,
     * at their documented sites — the static field in [TRANSPORT CONFIG],
     * the three periodic fields in [TRANSPORT].
     */
    @Test
    fun `populated state emits the four Discerned Cadence feedback interpretation fields`() {
        val out = exporter().build(populated())
        assertTrue(
            "feedbackWidthRequested must render in [TRANSPORT CONFIG]",
            out.contains("feedbackWidthRequested: 4"),
        )
        assertTrue(
            "feedbackWidthArrived must render in [TRANSPORT]",
            out.contains("feedbackWidthArrived: 4"),
        )
        assertTrue("feedbackShift must render in [TRANSPORT]", out.contains("feedbackShift: 0"))
        assertTrue(
            "feedbackDiscoveryState must render its typed enum NAME in [TRANSPORT], " +
                "not a bare int — rev4 F-8",
            out.contains("feedbackDiscoveryState: LOCKED"),
        )
    }

    /**
     * TA1 (what tested): the export carries `packetClampCount` in [TRANSPORT] with its populated value (3) and as the
     *   null token when [TransportDiagnostics] is absent.
     * TA2 (user-observable): a tester's exported dossier names how many packets the native sizer had to cut down to the
     *   endpoint maximum, so a clamped stream is visible in the file they send, never hidden.
     * TA3 (semantics): Rite of the Shaped Bit native fixup gate A6 (witness for the silent packet clamp);
     *   Doctrine/charter.md -- never hide truth.
     */
    @Test
    fun `export carries the packet clamp count populated and as the null token`() {
        assertTrue(exporter().build(populated()).contains("packetClampCount: 3"))
        assertTrue(exporter().build(PlaybackDiagnostics()).contains("packetClampCount: $NULL_TOKEN"))
    }

    /**
     * Null-branch parity (diag.X1): all four B5 fields emit the null token
     * when [TransportConfig] / [TransportDiagnostics] are absent — the field
     * keys are structurally present regardless of data state.
     */
    @Test
    fun `null state emits the four Discerned Cadence feedback interpretation fields as NULL_TOKEN`() {
        val out = exporter().build(PlaybackDiagnostics())
        assertTrue(out.contains("feedbackWidthRequested: $NULL_TOKEN"))
        assertTrue(out.contains("feedbackWidthArrived: $NULL_TOKEN"))
        assertTrue(out.contains("feedbackShift: $NULL_TOKEN"))
        assertTrue(out.contains("feedbackDiscoveryState: $NULL_TOKEN"))
    }

    /**
     * TA1: Builds the export for an empty and a populated PlaybackDiagnostics, extracts the [CLOCK]
     *   section keys, asserts the two key sets are equal and number 26 (15 prior keys plus the 11
     *   witness keys).
     * TA2: The exported dossier a tester sends always lists the same clock keys -- including the
     *   eleven Rate Witness keys -- so a missing key can never be mistaken for a quiet one.
     * TA3: `diag.X1` (Silence Is Data: every field of the bounded type named, populated or not) and
     *   `diag.U1`.
     */
    @Test
    fun `CLOCK section key set is identical across null and populated branches`() {
        val nullKeys = sectionKeys(exporter().build(PlaybackDiagnostics()), "[CLOCK]")
        val populatedKeys = sectionKeys(exporter().build(populated()), "[CLOCK]")
        assertEquals(nullKeys, populatedKeys)
        // 15 pre-rite keys + 11 SetCurWitness keys (Rite of the Reported Rate G1, diag.X1).
        assertEquals(26, nullKeys.size)
    }

    // -----------------------------------------------------------------------
    // Rite of the Reported Rate (G1) — the SetCurWitness record on the [CLOCK] axis.
    // -----------------------------------------------------------------------

    /** The eleven witness keys the exporter must emit on every build (schema invariant). */
    private val witnessKeys = listOf(
        "witnessVerdict", "witnessRequestedRateHz", "witnessSetCurRc", "witnessSetCurElapsedMs",
        "witnessSettleMs", "witnessBudgetMs", "witnessIntervalMs", "witnessReadCount",
        "witnessSeriesElapsedMs", "witnessFinalInformativeHz", "witnessReads",
    )

    /**
     * TA1: Exports a populated session whose `setCurWitness` is null (a UAC2 session); asserts each
     *   of the eleven `witness*` keys appears as `key: (null)` inside [CLOCK].
     * TA2: A UAC2 DAC's dossier says plainly that no UAC1 rate record exists, rather than omitting
     *   the lines.
     * TA3: `diag.X1` (Silence Is Data) and INV-RR-1.2.
     */
    @Test
    fun `witness - a UAC2 session (record null, pacing present) emits every witness key as the null token (diag X1)`() {
        val uac2Pacing = fullPacingDiagnostics().copy(setCurWitness = null)
        val out = exporter().build(populated().copy(pacing = uac2Pacing))
        for (k in witnessKeys) {
            assertTrue("UAC2 session must emit '$k: $NULL_TOKEN' — never elide", out.contains("$k: $NULL_TOKEN"))
        }
        val keys = sectionKeys(out, "[CLOCK]")
        assertTrue(keys.containsAll(witnessKeys))
    }

    /**
     * TA1: Exports a populated session carrying a VERIFIED four-read witness; asserts the verdict,
     *   request, rc, elapsed, settle, budget, interval, read count, series elapsed, final
     *   informative rate and the full series token `48000@0+1 -@25+1 44100@50+1 44100@75+1`.
     * TA2: A tester's dossier shows exactly what the DAC answered to the sample rate request, read
     *   by read, so a rate dispute can be settled from the text.
     * TA3: `charter.E4` (SET_CUR explicit and logged), INV-RR-1.2 and `diag.X1`.
     */
    @Test
    fun `witness - a populated record renders verdict, counts, final report and the FULL read series`() {
        val out = exporter().build(populated())
        assertTrue(out.contains("witnessVerdict: VERIFIED"))
        assertTrue(out.contains("witnessRequestedRateHz: 44100"))
        assertTrue(out.contains("witnessSetCurRc: 3"))
        assertTrue(out.contains("witnessSetCurElapsedMs: 2"))
        assertTrue(out.contains("witnessSettleMs: 50"))
        assertTrue(out.contains("witnessBudgetMs: 500"))
        assertTrue(out.contains("witnessIntervalMs: 25"))
        assertTrue(out.contains("witnessReadCount: 4"))
        assertTrue(out.contains("witnessSeriesElapsedMs: 76"))
        assertTrue(out.contains("witnessFinalInformativeHz: 44100"))
        assertTrue("series token per read: rawHz@atMs+elapsedMs, '-' for a failed transfer",
            out.contains("witnessReads: 48000@0+1 -@25+1 44100@50+1 44100@75+1"))
    }

    /**
     * TA1: Exports a session whose witness is Refused(REPORTED_DIFFERENT_RATE, 48000) with two
     *   reads; asserts `witnessVerdict: REFUSED_REPORTED_DIFFERENT_RATE`, final informative 48000
     *   and read count 2.
     * TA2: After an E06 'reported a different sample rate' banner, the exported dossier names the
     *   refusal kind and the rate the DAC reported.
     * TA3: `charter.E4`, INV-RR-1.2 (the record is written once, before the throw) and `diag.X1`
     *   (Silence Is Data: the export carries the refused record's kind and reported rate, never
     *   elided).
     */
    @Test
    fun `witness - a REFUSED record on an error-path-shaped export renders its kind and the reported rate`() {
        val refused = fullSetCurWitness().copy(
            reads = listOf(
                com.voxmachinaaudio.player.engine.session.SetCurWitnessRead(rawHz = 44_100, elapsedMs = 1L, atMs = 0L),
                com.voxmachinaaudio.player.engine.session.SetCurWitnessRead(rawHz = 48_000, elapsedMs = 1L, atMs = 25L),
            ),
            verdict = com.voxmachinaaudio.player.engine.session.SetCurWitnessVerdict.Refused(
                com.voxmachinaaudio.player.engine.session.SetCurRefusalKind.REPORTED_DIFFERENT_RATE, 48_000,
            ),
        )
        val out = exporter().build(populated().copy(pacing = fullPacingDiagnostics().copy(setCurWitness = refused)))
        assertTrue(out.contains("witnessVerdict: REFUSED_REPORTED_DIFFERENT_RATE"))
        assertTrue(out.contains("witnessFinalInformativeHz: 48000"))
        assertTrue(out.contains("witnessReadCount: 2"))
    }

    /**
     * TA1: Exports a NO_RESPONSE witness with no reads and settle 0; asserts `witnessVerdict:
     *   REFUSED_NO_RESPONSE`, read count 0, `witnessReads: (none)` and settle 0.
     * TA2: A DAC that never answered is shown in the dossier with an empty list of reads, not
     *   as a missing record.
     * TA3: `diag.X1` (an empty series is distinct from an absent record) and INV-RR-1.2 (the
     *   record is a named field, emitted as `(null)` when absent and never elided).
     */
    @Test
    fun `witness - a no-response record with zero reads renders witnessReads as (none), distinct from the absent-record (null)`() {
        val noResponse = fullSetCurWitness().copy(
            setCurRc = -1, setCurElapsedMs = 1000L, settleMs = 0L, reads = emptyList(),
            verdict = com.voxmachinaaudio.player.engine.session.SetCurWitnessVerdict.Refused(
                com.voxmachinaaudio.player.engine.session.SetCurRefusalKind.NO_RESPONSE, null,
            ),
        )
        val out = exporter().build(populated().copy(pacing = fullPacingDiagnostics().copy(setCurWitness = noResponse)))
        assertTrue(out.contains("witnessVerdict: REFUSED_NO_RESPONSE"))
        assertTrue(out.contains("witnessReadCount: 0"))
        assertTrue(out.contains("witnessReads: (none)"))
        assertTrue(out.contains("witnessSettleMs: 0"))
    }

    // -----------------------------------------------------------------------
    // [SETCUR_WITNESS_HISTORY] — Rite of the Reported Rate (G1)
    // -----------------------------------------------------------------------

    /**
     * TA1: Exports an empty PlaybackDiagnostics; asserts the [SETCUR_WITNESS_HISTORY] header and
     *   `records: (none)`.
     * TA2: A fresh install's dossier states that no rate record has been retained, rather than
     *   hiding the section.
     * TA3: `diag.X1` (whole-section omission is forbidden) and `diag.T3`.
     */
    @Test
    fun `SETCUR_WITNESS_HISTORY emits the (none) sentinel when no record has been retained`() {
        val out = exporter().build(PlaybackDiagnostics())
        assertTrue(out.contains("[SETCUR_WITNESS_HISTORY]"))
        assertTrue(out.contains("records: (none)"))
    }

    /**
     * TA1: Exports a PlaybackDiagnostics with no session adopted and two retained witnesses; asserts
     *   `records: 2`, `record: 1` and `record: 2`, three `witnessVerdict:` lines (`(null)` for no
     *   live record, plus two) and the VERIFIED record before the REFUSED one.
     * TA2: After the E06 banner ends the session, the exported dossier still carries the refusal
     *   record (and the earlier one), newest last, so the refusal the listener just saw is in the
     *   report.
     * TA3: `diag.T3` / `diag.U1` (`setCurWitnessHistory`: process-lifetime Event tier), `diag.X1`
     *   and `charter.E4`.
     */
    @Test
    fun `SETCUR_WITNESS_HISTORY renders every retained record with the same eleven witness keys, newest last`() {
        val refused = fullSetCurWitness().copy(
            reads = listOf(com.voxmachinaaudio.player.engine.session.SetCurWitnessRead(rawHz = 48_000, elapsedMs = 1L, atMs = 0L)),
            verdict = com.voxmachinaaudio.player.engine.session.SetCurWitnessVerdict.Refused(
                com.voxmachinaaudio.player.engine.session.SetCurRefusalKind.REPORTED_DIFFERENT_RATE, 48_000,
            ),
        )
        // No session adopted (pacing null — the post-E06 export shape); two retained records.
        val out = exporter().build(PlaybackDiagnostics().copy(setCurWitnessHistory = listOf(fullSetCurWitness(), refused)))
        assertTrue(out.contains("[SETCUR_WITNESS_HISTORY]"))
        assertTrue(out.contains("records: 2"))
        assertTrue(out.contains("record: 1"))
        assertTrue(out.contains("record: 2"))
        assertFalse(out.contains("records: (none)"))
        // Three witnessVerdict lines: `(null)` for no live [CLOCK] record, plus two records.
        assertEquals(3, Regex("witnessVerdict: ").findAll(out).count())
        assertTrue("the live record is absent", out.contains("witnessVerdict: (null)"))
        val idxVerified = out.indexOf("witnessVerdict: VERIFIED")
        val idxRefused = out.indexOf("witnessVerdict: REFUSED_REPORTED_DIFFERENT_RATE")
        assertTrue("newest last", idxVerified in 0 until idxRefused)
    }

    // -----------------------------------------------------------------------
    // Rite of the Reported Rate, G2 -- the Named Sink: terminal type, Pitch, duplicate-alt census,
    // bound-profile identity. [DEVICE] section only; [DEVICE FEATURES] is untouched.
    // -----------------------------------------------------------------------

    private fun namedSinkAlt(
        interfaceNumber: Int,
        alternateSetting: Int,
        endpointAddress: Int,
        terminalType: Int?,
        pitchControl: Boolean,
    ) = DescriptorProfile(
        interfaceNumber = interfaceNumber,
        alternateSetting = alternateSetting,
        endpointAddress = endpointAddress,
        feedbackEndpointAddress = 0,
        syncType = SyncType.ASYNCHRONOUS,
        channelCount = 2,
        subslotSize = 3,
        bitResolution = 24,
        maxPacketSize = 294,
        sampleRates = setOf(44_100),
        terminalType = terminalType,
        pitchControl = pitchControl,
    )

    private fun deviceWithAlts(alts: List<DescriptorProfile>): DeviceDiagnostics =
        fullDeviceDiagnostics().copy(
            dacCapabilities = DacCapabilities(
                dsdProfile = DsdCapabilityScanner.DacDsdProfile(),
                descriptorProfiles = alts,
            ),
        )

    /**
     * TA1: exports a device whose three scanned alts are (interface 1, alt 1, S/PDIF type 0x0605,
     *   pitch set), (interface 2, alt 1, an unnamed type 0x0301, pitch clear) and (interface 3,
     *   alt 2, no terminal type, pitch clear), with the duplicate census [1], and bound identity
     *   interface 2 / alt 1 / endpoint 0x2 / sampling control true / type 0x0301; asserts the
     *   three per-alt lines carry `iface=`, `terminalType=` (the S/PDIF name beside 0x0605, bare
     *   hex for 0x0301, `(null)` for the absent type) and `pitch=`, and that `duplicateAltNumbers`
     *   and the five bound rows print their values.
     * TA2: a listener who exports the report from a DAC with two stream interfaces that share an
     *   alt number sees the shared number named, which interface each stream line belongs to, what
     *   output kind each declares (the digital S/PDIF output named, any other kind as a bare code),
     *   and exactly which stream the Engine selected (and, once a track has started, opened); none
     *   of this changes playback.
     * TA3: `diag.X1` (`Doctrine/diagnostic_surface_charter.md:158`, absence is named, never
     *   elided) and INV-RR-2.1 (`memory/completed/campaign_rite_of_the_reported_rate.md:148`, dossier
     *   only); the terminal type names are Terminal Types 1.0 Table 2-6
     *   (`memory/reference_uac1_spec_termt10_extracted.txt:370`, 0x0605 S/PDIF interface).
     */
    @Test
    fun `named sink rows - per-alt terminal type and pitch, the duplicate census and the bound identity are printed`() {
        val alts = listOf(
            namedSinkAlt(1, 1, 0x01, terminalType = 0x0605, pitchControl = true),
            namedSinkAlt(2, 1, 0x02, terminalType = 0x0301, pitchControl = false),
            namedSinkAlt(3, 2, 0x03, terminalType = null, pitchControl = false),
        )
        val device = deviceWithAlts(alts).copy(
            duplicateAltNumbers = listOf(1),
            boundInterfaceNumber = 2,
            boundAlternateSetting = 1,
            boundEndpointAddress = 0x02,
            boundEndpointSamplingFreqControl = true,
            boundTerminalType = 0x0301,
        )
        val out = exporter().build(populated().copy(device = device))
        assertTrue(out, out.contains("alt=1 formatType=1 bitResolution=24 rateCount=1 iface=1 terminalType=0x0605 (S/PDIF interface) pitch=true"))
        assertTrue(out, out.contains("alt=1 formatType=1 bitResolution=24 rateCount=1 iface=2 terminalType=0x0301 pitch=false"))
        assertTrue(out, out.contains("alt=2 formatType=1 bitResolution=24 rateCount=1 iface=3 terminalType=$NULL_TOKEN pitch=false"))
        assertTrue(out, out.contains("duplicateAltNumbers: 1\n"))
        assertTrue(out, out.contains("boundInterfaceNumber: 2\n"))
        assertTrue(out, out.contains("boundAlternateSetting: 1\n"))
        assertTrue(out, out.contains("boundEndpointAddress: 0x2\n"))
        assertTrue(out, out.contains("boundEndpointSamplingFreqControl: true\n"))
        assertTrue(out, out.contains("boundTerminalType: 0x0301\n"))
    }

    /**
     * TA1: exports a device with scanned alts in which the alt numbers are unique, with the census
     *   left at its default and no bound identity; asserts `duplicateAltNumbers: (none)` and each
     *   of the five bound rows prints `(null)`. A second device with the census [1, 2] asserts
     *   `duplicateAltNumbers: 1, 2`, and a bound Digital audio interface type 0x0602 asserts its name.
     * TA2: a listener's report from a DAC whose stream numbers are all distinct says so
     *   (none) rather than leaving the line out, so the absence of a clash is a stated fact; and a
     *   report whose stream rows hold no value (the state with no DAC attached) shows them as absent
     *   instead of omitting them.
     * TA3: `diag.X1` (`Doctrine/diagnostic_surface_charter.md:158`) and INV-RR-2.1
     *   (`memory/completed/campaign_rite_of_the_reported_rate.md:148`); 0x0602 is Terminal Types 1.0
     *   Table 2-6 (`memory/reference_uac1_spec_termt10_extracted.txt:360`).
     */
    @Test
    fun `named sink rows - an empty census prints none, absent identity prints null, several clashes print ascending`() {
        val unique = deviceWithAlts(
            listOf(namedSinkAlt(1, 1, 0x01, 0x0602, false), namedSinkAlt(2, 2, 0x02, 0x0602, false)),
        )
        val outUnique = exporter().build(populated().copy(device = unique))
        assertTrue(outUnique, outUnique.contains("duplicateAltNumbers: (none)\n"))
        for (key in listOf(
            "boundInterfaceNumber", "boundAlternateSetting", "boundEndpointAddress",
            "boundEndpointSamplingFreqControl", "boundTerminalType",
        )) {
            assertTrue("$key must print the null token: $outUnique", outUnique.contains("$key: $NULL_TOKEN\n"))
        }
        assertTrue(outUnique, outUnique.contains("iface=1 terminalType=0x0602 (Digital audio interface) pitch=false"))

        val several = unique.copy(duplicateAltNumbers = listOf(1, 2), boundTerminalType = 0x0602)
        val outSeveral = exporter().build(populated().copy(device = several))
        assertTrue(outSeveral, outSeveral.contains("duplicateAltNumbers: 1, 2\n"))
        assertTrue(outSeveral, outSeveral.contains("boundTerminalType: 0x0602 (Digital audio interface)\n"))
    }

    /**
     * TA1: exports with no device attached and asserts the six new keys each print the null token;
     *   exports a populated device and asserts all six keys sit between the `[DEVICE]` header and
     *   the `[DEVICE FEATURES]` header (the features section carries none of them).
     * TA2: a report taken with no DAC attached still lists the rows, as absent, so the reader can
     *   tell "no DAC" from "the report predates the rows"; and the rows sit in the device section
     *   a reader looks in, not among the volume-control features.
     * TA3: `diag.X1` (`Doctrine/diagnostic_surface_charter.md:158`, the null branch has parity with
     *   the populated one) and the placement ruling in
     *   `memory/completed/campaign_rite_of_the_reported_rate.md` section 5, row G2 (identity rows in
     *   the device section, not in the features section whose text mirrors the screen).
     */
    @Test
    fun `named sink rows - the null branch names every key and the rows sit in the device section`() {
        val keys = listOf(
            "duplicateAltNumbers", "boundInterfaceNumber", "boundAlternateSetting",
            "boundEndpointAddress", "boundEndpointSamplingFreqControl", "boundTerminalType",
        )
        val outNone = exporter().build(PlaybackDiagnostics())
        for (key in keys) {
            assertTrue("$key must print the null token with no device: $outNone", outNone.contains("$key: $NULL_TOKEN\n"))
        }
        val out = exporter().build(populated())
        val deviceAt = out.indexOf("[DEVICE]")
        val featuresAt = out.indexOf("[DEVICE FEATURES]")
        assertTrue(deviceAt in 0 until featuresAt)
        for (key in keys) {
            val at = out.indexOf("$key:")
            assertTrue("$key must sit inside [DEVICE]", at in deviceAt until featuresAt)
        }
    }

    /**
     * TA1 (what tested): a populated PACING section carrying a Tempered display (lift 3.5, net level -0.5, reaches target,
     *   stamped notch 7) and temperedSourceIsDsd true exports the lines `temperedDisplay: Tempered liftDb=3.5
     *   netLevelDb=-0.5 reachesTarget=true notch=7 song=42` and `temperedSourceIsDsd: true`; an Identity display
     *   (AT_OR_ABOVE_TARGET, notch 4) exports `temperedDisplay: Identity reason=AT_OR_ABOVE_TARGET notch=4 song=99`; a null
     *   display exports `temperedDisplay: (null)`; the summary helper returns null for null and the same strings.
     * TA2 (user-observable): A diagnostics report states what the Bass stage did to the heard track and at which notch, or
     *   that nothing was published; silence is never a missing line.
     * TA3 (semantics): diag.X1 "Silence Is Data" and the export convention (appendNullable: a null prints the null token).
     */
    @Test
    fun `the tempered display and its DSD mask are exported for every display kind`() {
        fun out(display: com.voxmachinaaudio.player.data.loudness.TemperedDisplay?, dsd: Boolean): String {
            val base = populated()
            return exporter().build(base.copy(pacing = base.pacing!!.copy(temperedDisplay = display, temperedSourceIsDsd = dsd)))
        }
        val tempered = com.voxmachinaaudio.player.data.loudness.TemperedResolution.Tempered(
            liftDb = 3.5, shelfGain = 0.5, boundLinear = 1.0, headroomLinear = 1.0, netLevelDb = -0.5, reachesTarget = true,
            tiers = setOf(com.voxmachinaaudio.player.data.loudness.TemperedTier.LIFT),
        )
        val lifted = out(com.voxmachinaaudio.player.data.loudness.TemperedDisplay(tempered, 7, songId = 42L), dsd = true)
        assertTrue(lifted, lifted.contains("temperedDisplay: Tempered liftDb=3.5 netLevelDb=-0.5 reachesTarget=true upperLiftDb=0.0 synthesisCornerHz=null shaping=false notch=7 song=42"))
        assertTrue(lifted.contains("temperedSourceIsDsd: true"))
        val identity = out(
            com.voxmachinaaudio.player.data.loudness.TemperedDisplay(
                com.voxmachinaaudio.player.data.loudness.TemperedResolution.Identity(com.voxmachinaaudio.player.data.loudness.IdentityReason.AT_OR_ABOVE_TARGET), 4, songId = 99L,
            ),
            dsd = false,
        )
        assertTrue(identity, identity.contains("temperedDisplay: Identity reason=AT_OR_ABOVE_TARGET notch=4 song=99"))
        assertTrue(identity.contains("temperedSourceIsDsd: false"))
        assertTrue(out(null, false).contains("temperedDisplay: $NULL_TOKEN"))
        assertEquals(null, exporter().temperedDisplaySummary(null))
        // `song=` carries TemperedDisplay.songId verbatim: distinct ids, the default 0, and a large id.
        val resolution = com.voxmachinaaudio.player.data.loudness.TemperedResolution.Identity(com.voxmachinaaudio.player.data.loudness.IdentityReason.NOT_MEASURED)
        for (id in listOf(0L, 1L, 42L, 9_000_000_001L)) {
            val summary = exporter().temperedDisplaySummary(com.voxmachinaaudio.player.data.loudness.TemperedDisplay(resolution, 5, songId = id))
            assertEquals("Identity reason=NOT_MEASURED notch=5 song=$id", summary)
        }
        assertEquals("Identity reason=NOT_MEASURED notch=5 song=0", exporter().temperedDisplaySummary(com.voxmachinaaudio.player.data.loudness.TemperedDisplay(resolution, 5)))
    }
}
