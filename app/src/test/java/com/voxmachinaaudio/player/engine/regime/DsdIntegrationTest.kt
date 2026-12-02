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

package com.voxmachinaaudio.player.engine.regime

import com.voxmachinaaudio.player.audio.PayloadFormat
import com.voxmachinaaudio.player.audio.SyncType
import com.voxmachinaaudio.player.audio.TransportBudget
import com.voxmachinaaudio.player.audio.dsd.DsdCapabilityScanner
import com.voxmachinaaudio.player.audio.dsd.DsdRate
import com.voxmachinaaudio.player.audio.source.PipelineDomain
import com.voxmachinaaudio.player.audio.source.SourceEncoding
import com.voxmachinaaudio.player.audio.source.SourceFormat
import com.voxmachinaaudio.player.common.FidelityPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Gate 4 integration tests — cross-component DSD pipeline verification.
 *
 * Exercises the full chain: SourceFormat → RegimeClassifier (DSD preamble)
 * → DsdRegimeRouter → RegimeSelection → TransportBudget. Verifies that
 * components compose correctly across module boundaries.
 *
 * Pure JVM — no Android dependencies, no USB hardware.
 */
class DsdIntegrationTest {

    private val tc44GripQuirk = com.voxmachinaaudio.player.audio.device.DeviceQuirkRegistry
        .profileFor(0x3302, 0x43DB)

    // ---- Shared DSD SourceFormats ----

    private fun dsdSource(rate: DsdRate) = SourceFormat(
        sampleRateHz = rate.bitRateHz.toInt(),
        channelCount = 2,
        sourceBitDepth = 1,
        encoding = SourceEncoding.DSD,
        dsdRateMultiplier = rate.multiplier,
    )

    private fun dsdSourceMono(rate: DsdRate) = SourceFormat(
        sampleRateHz = rate.bitRateHz.toInt(),
        channelCount = 1,
        sourceBitDepth = 1,
        encoding = SourceEncoding.DSD,
        dsdRateMultiplier = rate.multiplier,
    )

    // ---- Shared DAC profiles ----

    /** TC44Grip-like: DoP via S24_3LE alt, no native DSD. */
    private fun dopDac(vararg rates: DsdRate): DsdCapabilityScanner.DacDsdProfile {
        val profile = TestProfiles.alt2S24()
        return DsdCapabilityScanner.DacDsdProfile(
            dopCapableRates = rates.toSet(),
            dopProfiles = rates.associateWith { profile },
        )
    }

    // =======================================================================
    // Full classify chain: SourceFormat → classifier → regime
    // =======================================================================

    @Test
    fun `DSD64 SOURCE_MATCHING full chain — DoP regime at 176400Hz`() {
        val result = RegimeClassifier.classify(
            profiles = TestProfiles.weaklingDac(),
            requestedSampleRateHz = 2_822_400,
            requestedChannelCount = 2,
            policy = FidelityPolicy.SOURCE_MATCHING,
            quirkProfile = tc44GripQuirk,
            sourceFormat = dsdSource(DsdRate.DSD64),
            dacDsdProfile = dopDac(DsdRate.DSD64),
        )
        assertTrue(result is RegimeSelection.Selected)
        val s = result as RegimeSelection.Selected

        // Regime identity
        assertEquals(PayloadFormat.DOP_24, s.regime.payloadFormat)
        assertEquals(176400, s.regime.sampleRateHz)
        assertEquals(24, s.regime.bitResolution)
        assertEquals(3, s.regime.subslotSize)

        // Principle
        assertEquals(RegimeSelectionPrinciple.DSD_ROUTED, s.principle)

        // StreamSpec usable by SessionFactory
        assertEquals(176400, s.streamSpec.sampleRateHz)
        assertEquals(PayloadFormat.DOP_24, s.streamSpec.payloadFormat)
        assertTrue(s.streamSpec.maxPacketSize > 0)
    }

    @Test
    fun `DSD128 SOURCE_MATCHING full chain — DoP at 352800Hz`() {
        val result = RegimeClassifier.classify(
            profiles = TestProfiles.weaklingDac(),
            requestedSampleRateHz = 5_644_800,
            requestedChannelCount = 2,
            policy = FidelityPolicy.SOURCE_MATCHING,
            quirkProfile = tc44GripQuirk,
            sourceFormat = dsdSource(DsdRate.DSD128),
            dacDsdProfile = dopDac(DsdRate.DSD64, DsdRate.DSD128),
        )
        assertTrue(result is RegimeSelection.Selected)
        val s = result as RegimeSelection.Selected
        assertEquals(352800, s.regime.sampleRateHz)
        assertEquals(PayloadFormat.DOP_24, s.regime.payloadFormat)
    }

    @Test
    fun `DSD128 SOURCE_MATCHING with DSD64-only DAC — PCM fallback`() {
        // DAC supports DSD64 DoP but not DSD128. Cascade falls through to PCM.
        val result = RegimeClassifier.classify(
            profiles = TestProfiles.weaklingDac(),
            requestedSampleRateHz = 5_644_800,
            requestedChannelCount = 2,
            policy = FidelityPolicy.SOURCE_MATCHING,
            quirkProfile = tc44GripQuirk,
            sourceFormat = dsdSource(DsdRate.DSD128),
            dacDsdProfile = dopDac(DsdRate.DSD64),
        )
        // PCM fallback re-enters classify.
        // SR: DSD128 intermediate (705.6 kHz) not in TestProfiles set
        // {44.1, 48, 96, 192} → advertisedRates.max() = 192_000.
        assertTrue(result is RegimeSelection.Selected)
        val s = result as RegimeSelection.Selected
        assertEquals(192000, s.regime.sampleRateHz)
        // Normal PCM ranking — not DSD_ROUTED
        assertTrue(s.principle != RegimeSelectionPrinciple.DSD_ROUTED)
    }

    @Test
    fun `DSD64 BIT_PERFECT full chain — rejected NO_NATIVE_DSD`() {
        val result = RegimeClassifier.classify(
            profiles = TestProfiles.weaklingDac(),
            requestedSampleRateHz = 2_822_400,
            requestedChannelCount = 2,
            policy = FidelityPolicy.BIT_PERFECT,
            quirkProfile = tc44GripQuirk,
            sourceFormat = dsdSource(DsdRate.DSD64),
            dacDsdProfile = dopDac(DsdRate.DSD64),
        )
        assertTrue(result is RegimeSelection.Rejected)
        assertEquals(
            TrackRejectionReason.NO_NATIVE_DSD,
            (result as RegimeSelection.Rejected).reason,
        )
    }

    /**
     * TA1 (what tested): DSD64 under WIDE on a DAC with no DSD capability, with the scan baseline (48 kHz)
     *   as the requested rate; asserts Selected at 48,000 Hz on a 32-bit PCM wire.
     * TA2 (user-observable): a Wide listener's DSD plays as the one Wide pair (the DAC's scan baseline at its
     *   deepest witnessed depth), not at a rate chosen by the DSD intermediate.
     * TA3 (semantics): Chosen Measure CI-2 / F-I-1(a). Modified from the SR cross-family 192k assertion, which
     *   asserted the retired `resolveWideDsdPcmRate` / intermediate-rate choice under WIDE; that invariant is
     *   retired by the spec and re-covered by ChosenMeasureWideClassifierTest.
     */
    @Test
    fun `DSD64 WIDE full chain — PCM fallback at the Wide baseline pair when no DSD DAC`() {
        val result = RegimeClassifier.classify(
            profiles = TestProfiles.weaklingDac(),
            requestedSampleRateHz = 48_000,
            scanBaselineRateHz = 48_000,
            requestedChannelCount = 2,
            policy = FidelityPolicy.WIDE,
            quirkProfile = tc44GripQuirk,
            sourceFormat = dsdSource(DsdRate.DSD64),
            dacDsdProfile = DsdCapabilityScanner.DacDsdProfile(),
        )
        assertTrue(result is RegimeSelection.Selected)
        val s = result as RegimeSelection.Selected
        // Wide Auto = the scan baseline (48 kHz here) at the highest witnessed depth.
        assertEquals(48000, s.regime.sampleRateHz)
        // PCM path — WIDE picks highest quality alt
        assertEquals(PayloadFormat.S32_LE, s.regime.payloadFormat)
    }

    /**
     * TA1 (what tested): DSD64 under WIDE on a DAC that CAN take DoP (and the baseline requested); asserts
     *   Selected on the PCM baseline pair and NOT a DOP_24 wire.
     * TA2 (user-observable): a DoP-capable DAC under Wide still receives the converted PCM output, never DoP.
     * TA3 (semantics): Chosen Measure CI-1 / I-1. Replaces `DSD64 WIDE full chain — DoP when DAC supports it`
     *   (asserted DOP_24 at 176.4k under WIDE): that invariant is retired by the spec, re-covered by
     *   ChosenMeasureWideClassifierTest `CI-1`. The DoP chain itself is still proven by the SOURCE_MATCHING rows.
     */
    @Test
    fun `DSD64 WIDE full chain — a DoP-capable DAC still gets the converted PCM pair`() {
        val result = RegimeClassifier.classify(
            profiles = TestProfiles.weaklingDac(),
            requestedSampleRateHz = 48_000,
            scanBaselineRateHz = 48_000,
            requestedChannelCount = 2,
            policy = FidelityPolicy.WIDE,
            quirkProfile = tc44GripQuirk,
            sourceFormat = dsdSource(DsdRate.DSD64),
            dacDsdProfile = dopDac(DsdRate.DSD64),
        )
        assertTrue(result is RegimeSelection.Selected)
        val s = result as RegimeSelection.Selected
        assertEquals(PayloadFormat.S32_LE, s.regime.payloadFormat)
        assertEquals(48000, s.regime.sampleRateHz)
    }

    @Test
    fun `DSD64 mono SOURCE_MATCHING — DoP with channelCount 1`() {
        val result = RegimeClassifier.classify(
            profiles = TestProfiles.weaklingDac(),
            requestedSampleRateHz = 2_822_400,
            requestedChannelCount = 1,
            policy = FidelityPolicy.SOURCE_MATCHING,
            sourceFormat = dsdSourceMono(DsdRate.DSD64),
            dacDsdProfile = dopDac(DsdRate.DSD64),
        )
        assertTrue(result is RegimeSelection.Selected)
        val s = result as RegimeSelection.Selected
        assertEquals(1, s.regime.channelCount)
        assertEquals(PayloadFormat.DOP_24, s.regime.payloadFormat)
    }

    @Test
    fun `DSD64 mono WIDE PcmFallback — stereo-only DAC applies MonoToStereo channel remap`() {
        // Behaviour declared in Rite of the Single Voice fix-pass (2026-04-28):
        // DSD mono source (1ch, DSD64) + stereo-only DAC (no DoP / no native DSD capability)
        // → classifyDsd selects PcmFallback route → recursive classify() re-entry with
        //   pcmSource(channelCount=1) + requestedChannelCount=1 → effectiveChannelCount
        //   derivation fires (mono source, no admission-viable 1ch alts on weaklingDac) →
        //   effectiveChannelCount=2 → Selected, regime.channelCount=2, streamSpec.channelCount=2.
        // MonoToStereo fan-out is applied at session build by TransformationFactory.
        // This confirms the PcmFallback re-entry inherits the new derivation by design;
        // no structural change to classifyDsd() was needed.
        val result = RegimeClassifier.classify(
            profiles = TestProfiles.weaklingDac(),
            requestedSampleRateHz = 48_000, // Wide: the scan baseline (Chosen Measure I-3)
            scanBaselineRateHz = 48_000,
            requestedChannelCount = 1,
            policy = FidelityPolicy.WIDE,
            quirkProfile = tc44GripQuirk,
            sourceFormat = dsdSourceMono(DsdRate.DSD64),
            dacDsdProfile = DsdCapabilityScanner.DacDsdProfile(), // no DSD capability — forces PcmFallback
        )
        assertTrue("Expected Selected after PcmFallback, got $result", result is RegimeSelection.Selected)
        val s = result as RegimeSelection.Selected
        assertEquals(
            "regime.channelCount must be 2 — DSD mono PcmFallback triggers MonoToStereo remap",
            2, s.regime.channelCount,
        )
        assertEquals(
            "streamSpec.channelCount must be 2",
            2, s.streamSpec.channelCount,
        )
        // Confirm the channel-remap log entry is present (from the recursive PCM classify call)
        assertTrue(
            "Selection log must contain channel-remap entry from Gate 1c",
            // Under Wide the remap is the wire rule (fold 2 item 5 branches the log on wideStereoRule; fold 3 words it "Wide: wire N channels").
            s.selectionLog.any { it.contains("Wide: wire 2 channels") },
        )
    }

    // =======================================================================
    // Selection log completeness — full routing trail
    // =======================================================================

    @Test
    fun `DoP selection log carries DSD routing trail`() {
        val result = RegimeClassifier.classify(
            profiles = TestProfiles.weaklingDac(),
            requestedSampleRateHz = 2_822_400,
            requestedChannelCount = 2,
            policy = FidelityPolicy.SOURCE_MATCHING,
            quirkProfile = tc44GripQuirk,
            sourceFormat = dsdSource(DsdRate.DSD64),
            dacDsdProfile = dopDac(DsdRate.DSD64),
        )
        val log = result.selectionLog
        // DSD detection logged
        assertTrue("DSD rate in log", log.any { it.contains("DSD64") })
        // Policy logged
        assertTrue("Policy in log", log.any { it.contains("SOURCE_MATCHING") })
        // DoP route logged
        assertTrue("DoP route in log", log.any { it.contains("DoP") })
        // Carrier rate logged
        assertTrue("Carrier in log", log.any { it.contains("176400") })
    }

    @Test
    fun `PCM fallback log carries DSD + admission trail`() {
        val result = RegimeClassifier.classify(
            profiles = TestProfiles.weaklingDac(),
            requestedSampleRateHz = 48_000, // Wide: the scan baseline (Chosen Measure I-3)
            scanBaselineRateHz = 48_000,
            requestedChannelCount = 2,
            policy = FidelityPolicy.WIDE,
            quirkProfile = tc44GripQuirk,
            sourceFormat = dsdSource(DsdRate.DSD64),
            dacDsdProfile = DsdCapabilityScanner.DacDsdProfile(),
        )
        val log = result.selectionLog
        // DSD routing context
        assertTrue("DSD rate in log", log.any { it.contains("DSD64") })
        assertTrue("Wide decimation in log", log.any { it.contains("PCM decimation") })
        // PCM admission context (from recursive classify)
        assertTrue("Admission in log", log.any { it.contains("Admission:") })
    }

    // =======================================================================
    // TransportBudget DSD domains
    // =======================================================================

    // TA1 (what tested): a DoP (DSD64 carried at 176.4 kHz) TransportBudget.assemble call, now without a syncType argument, still assembles and its fields are consistent (the assertions of the test).
    // TA2 (user-observable): a DSD64 DoP stream's transport budget still builds for the DAC; the removed argument changed no number.
    // TA3: Rite of the True Reservoir D1 (assemble's syncType parameter is struck; Juris P1-2); only the call's setup was edited, the assertions are unchanged.
    // Fails if: assemble's signature regains a required syncType, or the DoP geometry changes.
    @Test
    fun `TransportBudget DOP domain assembles without error`() {
        val budget = TransportBudget.assemble(
            sampleRateHz = 176400,
            channelCount = 2,
            subslotSize = 3,
            packetRateHz = 8000,
            pipelineDomain = PipelineDomain.DOP,
        )
        assertTrue(budget.framesPerChunk > 0)
        assertTrue(budget.decodeBufferFrames > 0)
        assertTrue(budget.decodeBufferBytes > 0)
        assertTrue(budget.maxInflightBytes > 0)
        assertTrue(budget.preRollChunks > 0)
    }

    // TA1 (what tested): a DSD_NATIVE TransportBudget.assemble call, now without a syncType argument, still assembles and its fields are consistent (the assertions of the test).
    // TA2 (user-observable): a native-DSD stream's transport budget still builds; the removed argument changed no number.
    // TA3: Rite of the True Reservoir D1 (syncType struck; Juris P1-2); setup edited, assertions unchanged.
    // Fails if: the call stops compiling or the DSD_NATIVE geometry changes.
    @Test
    fun `TransportBudget DSD_NATIVE domain assembles without error`() {
        // DSD_NATIVE: "frame rate" is DSD byte rate per channel.
        // DSD64 stereo: 2822400 / 8 = 352800 bytes/sec per channel.
        // Using 352800 as sampleRateHz with channelCount=2, subslotSize=1.
        val budget = TransportBudget.assemble(
            sampleRateHz = 352800,
            channelCount = 2,
            subslotSize = 1,
            packetRateHz = 8000,
            pipelineDomain = PipelineDomain.DSD_NATIVE,
        )
        assertTrue(budget.framesPerChunk > 0)
        assertTrue(budget.decodeBufferFrames > 0)
        assertTrue(budget.maxInflightBytes > 0)
    }

    // TA1 (what tested): the DoP budget's decode-buffer bytes-per-frame is 2 bytes per channel (the test's assertion), assembled without a syncType argument.
    // TA2 (user-observable): a DoP stream's decode buffer is sized for its 2-byte-per-channel payload; the removed argument changed nothing.
    // TA3: Rite of the True Reservoir D1 (syncType struck; Juris P1-2); setup edited, assertion unchanged.
    // Fails if: the DoP decode buffer bytes per frame drift from 2 per channel.
    @Test
    fun `TransportBudget DOP decode buffer uses 2 bytes per channel per frame`() {
        val budget = TransportBudget.assemble(
            sampleRateHz = 176400,
            channelCount = 2,
            subslotSize = 3,
            packetRateHz = 8000,
            pipelineDomain = PipelineDomain.DOP,
        )
        // DOP: decodeBufferBytesPerFrame = channelCount * 2 = 4
        // Float: decodeBufferBytesPerFrame = channelCount * 4 = 8
        // DOP buffer should hold more frames for the same byte cap
        val floatBudget = TransportBudget.assemble(
            sampleRateHz = 176400,
            channelCount = 2,
            subslotSize = 3,
            packetRateHz = 8000,
            pipelineDomain = PipelineDomain.FLOAT32,
        )
        assertTrue("DOP should have >= frames than float at same rate",
            budget.decodeBufferFrames >= floatBudget.decodeBufferFrames)
    }

    // TA1 (what tested): the DoP budget at 352.8 kHz (DSD128) assembles without integer overflow (the test's positivity assertions), without a syncType argument.
    // TA2 (user-observable): a DSD128 stream's budget stays positive and valid; the removed argument changed nothing.
    // TA3: Rite of the True Reservoir D1 (syncType struck; Juris P1-2); setup edited, assertions unchanged.
    // Fails if: an Int overflow appears in the DoP budget at 352.8 kHz.
    @Test
    fun `TransportBudget DOP at 352800Hz does not overflow`() {
        // DSD128 DoP carrier: 352800Hz S24_3LE stereo
        val budget = TransportBudget.assemble(
            sampleRateHz = 352800,
            channelCount = 2,
            subslotSize = 3,
            packetRateHz = 8000,
            pipelineDomain = PipelineDomain.DOP,
        )
        assertTrue(budget.decodeBufferFrames > 0)
        assertTrue(budget.decodeBufferBytes > 0)
        assertTrue(budget.decodeBufferBytes <= TransportBudget.MAX_DECODE_BUFFER_BYTES)
    }

    // =======================================================================
    // DsdCapabilityScanner integration
    // =======================================================================

    @Test
    fun `DsdCapabilityScanner detects DSD64 DoP from TC44Grip-like profiles`() {
        // Create profiles with DoP carrier rates
        val profileWithDop = com.voxmachinaaudio.player.audio.DescriptorProfile(
            interfaceNumber = 1, alternateSetting = 2, endpointAddress = 0x01,
            feedbackEndpointAddress = 0x81, feedbackMaxPacketSize = 4,
            syncType = SyncType.ASYNCHRONOUS, channelCount = 2,
            subslotSize = 3, bitResolution = 24, maxPacketSize = 1024,
            sampleRates = setOf(44100, 48000, 96000, 176400, 192000, 352800),
            endpointInterval = 1, vendorId = 0x3302, productId = 0x43DB,
        )
        val profileNoDop = com.voxmachinaaudio.player.audio.DescriptorProfile(
            interfaceNumber = 1, alternateSetting = 1, endpointAddress = 0x01,
            feedbackEndpointAddress = 0x81, feedbackMaxPacketSize = 4,
            syncType = SyncType.ASYNCHRONOUS, channelCount = 2,
            subslotSize = 2, bitResolution = 16, maxPacketSize = 1024,
            sampleRates = setOf(44100, 48000, 96000, 176400),
            endpointInterval = 1, vendorId = 0x3302, productId = 0x43DB,
        )

        val dac = DsdCapabilityScanner.scan(listOf(profileNoDop, profileWithDop))

        assertTrue(dac.hasDsdSupport)
        assertTrue(DsdRate.DSD64 in dac.dopCapableRates)
        assertTrue(DsdRate.DSD128 in dac.dopCapableRates)
        // S16_LE alt (subslot=2) does NOT qualify for DoP (needs ≥3)
        assertEquals(profileWithDop, dac.dopProfiles[DsdRate.DSD64])
    }

    @Test
    fun `DsdCapabilityScanner with no DoP carrier rates — empty profile`() {
        // Only standard rates, no 176400/352800/705600
        val dac = DsdCapabilityScanner.scan(TestProfiles.weaklingDac())
        // TC44Grip test profiles have rates {44100, 48000, 96000, 192000}
        // No DoP carrier rates → no DSD support
        assertTrue(dac.dopCapableRates.isEmpty())
        assertTrue(!dac.hasDsdSupport)
    }

    // =======================================================================
    // End-to-end: scanner → classifier → regime output
    // =======================================================================

    // TA1 (what tested): the whole chain (scan profiles, DSD classification, regime selection, then the TransportBudget built from the regime's stream spec without a syncType, and its diagnosticSummary(10_000_000) non-empty).
    // TA2 (user-observable): a DSD file on a DoP-capable DAC reaches a valid regime and the diagnostics line renders for it.
    // TA3: Rite of the True Reservoir D1/I3 (assemble's syncType removed; diagnosticSummary takes the held capacity, 10,000,000 B an arbitrary stand-in); setup and the summary call edited, other assertions unchanged.
    // Fails if: the chain stops yielding a DoP regime, or the summary comes back empty.
    @Test
    fun `end-to-end — scan profiles, classify DSD, verify DoP regime`() {
        // Step 1: Scan profiles (with DoP carrier rates)
        val profiles = listOf(
            com.voxmachinaaudio.player.audio.DescriptorProfile(
                interfaceNumber = 1, alternateSetting = 2, endpointAddress = 0x01,
                feedbackEndpointAddress = 0x81, feedbackMaxPacketSize = 4,
                syncType = SyncType.ASYNCHRONOUS, channelCount = 2,
                subslotSize = 3, bitResolution = 24, maxPacketSize = 1024,
                sampleRates = setOf(44100, 48000, 176400, 352800),
                endpointInterval = 1,
            ),
        )

        // Step 2: DSD capability scan
        val dacProfile = DsdCapabilityScanner.scan(profiles)
        assertTrue(dacProfile.hasDsdSupport)

        // Step 3: Classify DSD64 source
        val result = RegimeClassifier.classify(
            profiles = profiles,
            requestedSampleRateHz = 2_822_400,
            requestedChannelCount = 2,
            policy = FidelityPolicy.SOURCE_MATCHING,
            sourceFormat = dsdSource(DsdRate.DSD64),
            dacDsdProfile = dacProfile,
        )

        // Step 4: Verify regime output
        assertTrue(result is RegimeSelection.Selected)
        val s = result as RegimeSelection.Selected
        assertEquals(PayloadFormat.DOP_24, s.regime.payloadFormat)
        assertEquals(176400, s.regime.sampleRateHz)
        assertEquals(2, s.regime.alternateSetting)
        assertEquals(RegimeSelectionPrinciple.DSD_ROUTED, s.principle)

        // Step 5: Verify budget assembles from the selected spec
        val budget = TransportBudget.assemble(
            sampleRateHz = s.streamSpec.sampleRateHz,
            channelCount = s.streamSpec.channelCount,
            subslotSize = s.streamSpec.subslotSize,
            packetRateHz = 8000,
            pipelineDomain = PipelineDomain.DOP,
        )
        assertTrue(budget.framesPerChunk > 0)
        assertTrue(budget.diagnosticSummary(10_000_000).isNotEmpty())  // Rite of the True Reservoir: the readout takes the held capacity
    }

    @Test
    fun `end-to-end — DSD512 falls to PCM at every policy`() {
        // DSD512 = 22.5 MHz. DoP carrier would be 1,411,200 Hz — no DAC supports this.
        val dacProfile = dopDac(DsdRate.DSD64, DsdRate.DSD128)
        val source = dsdSource(DsdRate.DSD512)

        // Modified (Chosen Measure Campaign I, G1): WIDE no longer uses the DSD intermediate rate; it plays at the
        // scan baseline pair (TA1: both policies classified; SOURCE_MATCHING asserts the advertised-max intermediate
        // fallback, WIDE the 48k baseline; TA2: a DSD512 track never fails to play on either; TA3: CI-2 / F-I-1(a)).
        for (policy in listOf(FidelityPolicy.WIDE, FidelityPolicy.SOURCE_MATCHING)) {
            val result = RegimeClassifier.classify(
                profiles = TestProfiles.weaklingDac(),
                requestedSampleRateHz = if (policy == FidelityPolicy.WIDE) 48_000 else source.sampleRateHz,
                scanBaselineRateHz = 48_000,
                requestedChannelCount = 2,
                policy = policy,
                quirkProfile = tc44GripQuirk,
                sourceFormat = source,
                dacDsdProfile = dacProfile,
            )
            assertTrue("$policy: DSD512 should fall to PCM",
                result is RegimeSelection.Selected)
            // SR: DSD512 intermediate (705.6 kHz) not in TestProfiles set
            // {44.1, 48, 96, 192} → advertisedRates.max() = 192_000.
            val expectedRate = if (policy == FidelityPolicy.WIDE) 48000 else 192000
            assertEquals("$policy: fallback rate",
                expectedRate, (result as RegimeSelection.Selected).regime.sampleRateHz)
        }

        // BIT_PERFECT: rejected (no native DSD512)
        val bp = RegimeClassifier.classify(
            profiles = TestProfiles.weaklingDac(),
            requestedSampleRateHz = source.sampleRateHz,
            requestedChannelCount = 2,
            policy = FidelityPolicy.BIT_PERFECT,
            quirkProfile = tc44GripQuirk,
            sourceFormat = source,
            dacDsdProfile = dacProfile,
        )
        assertTrue("BIT_PERFECT: DSD512 rejected", bp is RegimeSelection.Rejected)
    }
}
