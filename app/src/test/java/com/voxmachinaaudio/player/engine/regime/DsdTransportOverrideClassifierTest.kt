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

import com.voxmachinaaudio.player.audio.DescriptorProfile
import com.voxmachinaaudio.player.audio.SyncType
import com.voxmachinaaudio.player.audio.device.DeviceQuirkRegistry
import com.voxmachinaaudio.player.audio.device.DsdTransportOverride
import com.voxmachinaaudio.player.common.CodecClass
import com.voxmachinaaudio.player.audio.dsd.DsdCapabilityScanner
import com.voxmachinaaudio.player.audio.dsd.DsdRate
import com.voxmachinaaudio.player.audio.source.SourceEncoding
import com.voxmachinaaudio.player.audio.source.SourceFormat
import com.voxmachinaaudio.player.common.FidelityPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Classifier tests for the [DsdTransportOverride] sealed type added by
 * Rite of Restraint, Phase D. Verifies the new override branches in
 * `RegimeClassifier.classifyDsd`:
 *
 * - Auto branch preserves prior behavior (regression check).
 * - ForceDoP routes to DoP when available, falls to PCM otherwise.
 * - ForceDoPCeiling routes to DoP when source ≤ ceiling, falls to PCM at
 *   the **ceiling's natural carrier rate** when source > ceiling
 *   (NOT DAC max — the key restraint invariant).
 * - ForcePcm always routes to PCM at the user's configured rate.
 * - Force* under BIT_PERFECT triggers Contained Heresy downgrade.
 *
 * Rite of Restraint, Phase E.
 */
class DsdTransportOverrideClassifierTest {

    /**
     * TA1: Runs the real classifier for DSD64 and DSD256 under ForcePcm(192000),
     * SOURCE_MATCHING only (Chosen Measure G1 removed WIDE from the loop: the override is inert there); asserts equal
     * transport regimes at distinct decimator rates.
     * TA2: Gapless DSD advances must keep the next track's speed even when transport identity is unchanged.
     * TA3: Even Interval G1-D I-D1; transport identity does not replace per-track resampler configuration.
     */
    @Test
    fun `G1 D distinct DSD intermediate rates collide in a real forced PCM regime`() {
        // Chosen Measure G1: WIDE removed from the loop (its DSD override is inert, its pair is the Wide pair,
        // proven in ChosenMeasureWideClassifierTest CI-2); the Even Interval I-D1 invariant is carried by SOURCE_MATCHING.
        for (policy in listOf(FidelityPolicy.SOURCE_MATCHING)) {
            val a = classify(DsdRate.DSD64, DsdTransportOverride.ForcePcm(192_000), policy)
            val b = classify(DsdRate.DSD256, DsdTransportOverride.ForcePcm(192_000), policy)
            assertTrue("$policy DSD64 admitted", a is RegimeSelection.Selected)
            assertTrue("$policy DSD256 admitted", b is RegimeSelection.Selected)
            assertEquals("$policy deliberately shares the fallback transport regime",
                (a as RegimeSelection.Selected).regime, (b as RegimeSelection.Selected).regime)
            assertEquals(192_000, a.streamSpec.sampleRateHz)
            assertEquals(192_000, b.streamSpec.sampleRateHz)
        }
    }

    /**
     * TA1: Classifies DSD64/256 against a DAC with only 48/96/192 kHz PCM, no DSD,
     * under SOURCE_MATCHING and BIT_PERFECT (Chosen Measure G1 removed WIDE: it requests the scan baseline, not the
     * DSD intermediate). SOURCE_MATCHING shares a regime; BIT_PERFECT rejects both instead of entering the DSD PCM
     * drain-swap branch.
     * TA2: Pins the actual cohort that can encounter a wrong-speed gapless advance.
     * TA3: G1-D I-D1/I-D4; the BIT_PERFECT exclusion and queue.TR6 regime agreement.
     */
    @Test
    fun `G1 D structural PCM fallback collisions exclude bit perfect`() {
        fun choose(rate: DsdRate, policy: FidelityPolicy) = RegimeClassifier.classify(
            profiles = listOf(pcmAlt.copy(sampleRates = setOf(48_000, 96_000, 192_000))),
            requestedSampleRateHz = 192_000,
            requestedChannelCount = 2,
            policy = policy,
            quirkProfile = DeviceQuirkRegistry.DEFAULT,
            sourceFormat = dsdSource(rate),
            codecClass = CodecClass.LOSSLESS,
            dacDsdProfile = noDsdProfile,
            dsdOverride = DsdTransportOverride.Auto(preferDoP = false),
        )
        // Chosen Measure G1: WIDE removed (it requests the scan baseline, not the DSD intermediate; CI-2 proves it).
        for (policy in listOf(FidelityPolicy.SOURCE_MATCHING)) {
            val a = choose(DsdRate.DSD64, policy)
            val b = choose(DsdRate.DSD256, policy)
            assertTrue("$policy DSD64 fallback", a is RegimeSelection.Selected)
            assertTrue("$policy DSD256 fallback", b is RegimeSelection.Selected)
            assertEquals((a as RegimeSelection.Selected).regime, (b as RegimeSelection.Selected).regime)
            assertEquals(192_000, a.streamSpec.sampleRateHz)
            assertEquals(192_000, b.streamSpec.sampleRateHz)
        }
        assertTrue(choose(DsdRate.DSD64, FidelityPolicy.BIT_PERFECT) is RegimeSelection.Rejected)
        assertTrue(choose(DsdRate.DSD256, FidelityPolicy.BIT_PERFECT) is RegimeSelection.Rejected)
    }

    // ---- DSD-capable test fixture ----
    // PCM alt with 44.1 kHz family for DoP + a wide PCM range for fallback.
    private val pcmAlt = DescriptorProfile(
        interfaceNumber = 1,
        alternateSetting = 1,
        endpointAddress = 0x01,
        feedbackEndpointAddress = 0x81,
        syncType = SyncType.ASYNCHRONOUS,
        channelCount = 2,
        subslotSize = 3,
        bitResolution = 24,
        maxPacketSize = 1024,
        sampleRates = setOf(44100, 88200, 176400, 352800, 705600, 192000, 384000, 768000),
        endpointInterval = 1,
        vendorId = 0x1234,
        productId = 0x5678,
    )

    private val s32Alt = DescriptorProfile(
        interfaceNumber = 1,
        alternateSetting = 2,
        endpointAddress = 0x01,
        feedbackEndpointAddress = 0x81,
        syncType = SyncType.ASYNCHRONOUS,
        channelCount = 2,
        subslotSize = 4,
        bitResolution = 32,
        maxPacketSize = 1024,
        sampleRates = setOf(44100, 88200, 176400, 352800, 705600, 192000, 384000, 768000),
        endpointInterval = 1,
        vendorId = 0x1234,
        productId = 0x5678,
    )

    private val nativeDsdAlt = DescriptorProfile(
        interfaceNumber = 1,
        alternateSetting = 3,
        endpointAddress = 0x02,
        feedbackEndpointAddress = 0x82,
        syncType = SyncType.ASYNCHRONOUS,
        channelCount = 2,
        subslotSize = 4,
        bitResolution = 32,
        maxPacketSize = 1024,
        sampleRates = setOf(176400, 352800, 705600),
        endpointInterval = 1,
        vendorId = 0x1234,
        productId = 0x5678,
        formatType = DescriptorProfile.FORMAT_TYPE_RAW_DATA,
    )

    private val allProfiles = listOf(pcmAlt, s32Alt, nativeDsdAlt)

    // DAC supports DSD64-DSD256 via Native AND DoP.
    private val dualCapableProfile = DsdCapabilityScanner.DacDsdProfile(
        nativeDsdRates = setOf(DsdRate.DSD64, DsdRate.DSD128, DsdRate.DSD256),
        nativeProfiles = mapOf(
            DsdRate.DSD64 to nativeDsdAlt,
            DsdRate.DSD128 to nativeDsdAlt,
            DsdRate.DSD256 to nativeDsdAlt,
        ),
        dopCapableRates = setOf(DsdRate.DSD64, DsdRate.DSD128, DsdRate.DSD256),
        dopProfiles = mapOf(
            DsdRate.DSD64 to pcmAlt,
            DsdRate.DSD128 to pcmAlt,
            DsdRate.DSD256 to pcmAlt,
        ),
    )

    // DAC has no DSD capability at all.
    private val noDsdProfile = DsdCapabilityScanner.DacDsdProfile()

    private fun dsdSource(rate: DsdRate): SourceFormat = SourceFormat(
        sampleRateHz = (rate.bitRateHz / 64).toInt(),  // approximate, doesn't matter for routing
        channelCount = 2,
        sourceBitDepth = 1,
        encoding = SourceEncoding.DSD,
        dsdRateMultiplier = rate.multiplier,
    )

    private fun classify(
        rate: DsdRate,
        override: DsdTransportOverride,
        // Chosen Measure Campaign I G1 (I-2): the override acts only under SOURCE_MATCHING, so the helper's
        // default policy moves from WIDE to SOURCE_MATCHING; the override rows below are unchanged otherwise.
        policy: FidelityPolicy = FidelityPolicy.SOURCE_MATCHING,
        dac: DsdCapabilityScanner.DacDsdProfile = dualCapableProfile,
    ): RegimeSelection = RegimeClassifier.classify(
        profiles = allProfiles,
        requestedSampleRateHz = 44100,  // ignored for DSD
        requestedChannelCount = 2,
        policy = policy,
        quirkProfile = DeviceQuirkRegistry.DEFAULT,
        sourceFormat = dsdSource(rate),
        codecClass = CodecClass.LOSSLESS,
        dacDsdProfile = dac,
        dsdOverride = override,
    )

    // ---- Auto branch — regression check ----

    @Test
    fun `Auto preferDoP=false routes DSD64 to Native (regression)`() {
        val result = classify(DsdRate.DSD64, DsdTransportOverride.Auto(preferDoP = false))
        assertTrue(result is RegimeSelection.Selected)
        // Native uses the RAW_DATA alt
        assertEquals(nativeDsdAlt.alternateSetting,
            (result as RegimeSelection.Selected).regime.alternateSetting)
    }

    @Test
    fun `Auto preferDoP=true routes DSD64 to DoP (regression)`() {
        val result = classify(DsdRate.DSD64, DsdTransportOverride.Auto(preferDoP = true))
        assertTrue(result is RegimeSelection.Selected)
        // DoP uses the PCM alt at the carrier rate
        assertEquals(pcmAlt.alternateSetting,
            (result as RegimeSelection.Selected).regime.alternateSetting)
    }

    // ---- ForceDoP ----

    @Test
    fun `ForceDoP routes DSD128 to DoP via PCM alt`() {
        val result = classify(DsdRate.DSD128, DsdTransportOverride.ForceDoP)
        assertTrue(result is RegimeSelection.Selected)
        val selected = result as RegimeSelection.Selected
        assertEquals(pcmAlt.alternateSetting, selected.regime.alternateSetting)
        // Carrier rate for DSD128 is 352.8 kHz
        assertEquals(352800, selected.streamSpec.sampleRateHz)
    }

    @Test
    fun `ForceDoP falls back to PCM at DAC max when DoP unavailable`() {
        val result = classify(DsdRate.DSD64, DsdTransportOverride.ForceDoP, dac = noDsdProfile)
        assertTrue(result is RegimeSelection.Selected)
        // Falls through to PCM via selectPcmFallbackRateHz, which picks the
        // DAC's intermediate-or-max rate. For our pcmAlt with 705.6 kHz
        // advertised, the DSD64 intermediate (352.8 kHz) is in the set so
        // the short-circuit fires and selects 352.8 kHz.
        val selected = result as RegimeSelection.Selected
        assertEquals(352800, selected.streamSpec.sampleRateHz)
    }

    // ---- ForceDoPCeiling ----

    @Test
    fun `ForceDoPCeiling DSD128 with DSD64 source routes to DoP`() {
        val result = classify(
            DsdRate.DSD64,
            DsdTransportOverride.ForceDoPCeiling(DsdRate.DSD128),
        )
        assertTrue(result is RegimeSelection.Selected)
        val selected = result as RegimeSelection.Selected
        // DSD64 ≤ DSD128 ceiling → DoP at 176.4 kHz carrier
        assertEquals(pcmAlt.alternateSetting, selected.regime.alternateSetting)
        assertEquals(176400, selected.streamSpec.sampleRateHz)
    }

    @Test
    fun `ForceDoPCeiling DSD128 with DSD256 source falls to ceiling carrier rate`() {
        val result = classify(
            DsdRate.DSD256,
            DsdTransportOverride.ForceDoPCeiling(DsdRate.DSD128),
        )
        assertTrue(result is RegimeSelection.Selected)
        val selected = result as RegimeSelection.Selected
        // DSD256 > DSD128 ceiling → fallback to DSD128's natural carrier
        // rate (352.8 kHz), NOT DAC max (768 kHz). This is the key
        // restraint invariant from disposition #5.
        assertEquals(352800, selected.streamSpec.sampleRateHz)
        assertNotEquals("Must NOT fall back to DAC max", 768000, selected.streamSpec.sampleRateHz)
    }

    @Test
    fun `ForceDoPCeiling DSD64 with DSD256 source falls to DSD64 carrier rate`() {
        val result = classify(
            DsdRate.DSD256,
            DsdTransportOverride.ForceDoPCeiling(DsdRate.DSD64),
        )
        assertTrue(result is RegimeSelection.Selected)
        val selected = result as RegimeSelection.Selected
        assertEquals(176400, selected.streamSpec.sampleRateHz)
    }

    // ---- ForcePcm ----

    @Test
    fun `ForcePcm routes to user-configured rate regardless of source`() {
        val result = classify(DsdRate.DSD64, DsdTransportOverride.ForcePcm(192_000))
        assertTrue(result is RegimeSelection.Selected)
        val selected = result as RegimeSelection.Selected
        assertEquals(192_000, selected.streamSpec.sampleRateHz)
    }

    @Test
    fun `ForcePcm with high-rate source still uses configured rate`() {
        val result = classify(DsdRate.DSD256, DsdTransportOverride.ForcePcm(88_200))
        assertTrue(result is RegimeSelection.Selected)
        val selected = result as RegimeSelection.Selected
        assertEquals(88_200, selected.streamSpec.sampleRateHz)
    }

    // ---- Contained Heresy under BIT_PERFECT ----

    @Test
    fun `Auto under BIT_PERFECT with no Native rejects`() {
        val noNative = DsdCapabilityScanner.DacDsdProfile(
            nativeDsdRates = emptySet(),
            dopCapableRates = setOf(DsdRate.DSD64),
            dopProfiles = mapOf(DsdRate.DSD64 to pcmAlt),
        )
        val result = classify(
            DsdRate.DSD64,
            DsdTransportOverride.Auto(preferDoP = false),
            policy = FidelityPolicy.BIT_PERFECT,
            dac = noNative,
        )
        // BP requires Native. No DVC, no float forced — strict rejection.
        assertTrue("Should reject — BP without DVC requires Native",
            result is RegimeSelection.Rejected)
        assertEquals(
            TrackRejectionReason.NO_NATIVE_DSD,
            (result as RegimeSelection.Rejected).reason,
        )
    }

    // ---- Doctrinal tightening: Force* are inactive under BIT_PERFECT ----
    //
    // Force* overrides are route preferences for non-BP policies. Under
    // BIT_PERFECT, the classifier silently collapses the override to Auto
    // — the user must switch policies (a UI policy-mismatch warning
    // directs them) to actually use the override. The stored preference
    // is preserved unchanged.

    @Test
    fun `ForceDoP under BIT_PERFECT inactive — falls back to Auto Native`() {
        // DAC has Native available; Force DoP is inactive under BP, so the
        // classifier behaves as if override = Auto, which routes via Native.
        val result = classify(
            DsdRate.DSD64,
            DsdTransportOverride.ForceDoP,
            policy = FidelityPolicy.BIT_PERFECT,
        )
        assertTrue(result is RegimeSelection.Selected)
        // Routes via Native (BP), NOT DoP — the override was silently inactivated.
        assertEquals(nativeDsdAlt.alternateSetting,
            (result as RegimeSelection.Selected).regime.alternateSetting)
    }

    @Test
    fun `ForceDoP under BIT_PERFECT with no Native rejects (override stays inactive)`() {
        // Even though Force DoP COULD have routed via DoP, under BP the
        // override is inactive and Auto rejects (no Native available).
        val noNative = DsdCapabilityScanner.DacDsdProfile(
            nativeDsdRates = emptySet(),
            dopCapableRates = setOf(DsdRate.DSD64),
            dopProfiles = mapOf(DsdRate.DSD64 to pcmAlt),
        )
        val result = classify(
            DsdRate.DSD64,
            DsdTransportOverride.ForceDoP,
            policy = FidelityPolicy.BIT_PERFECT,
            dac = noNative,
        )
        assertTrue("BP must reject — Force DoP is inactive under BP",
            result is RegimeSelection.Rejected)
        assertEquals(
            TrackRejectionReason.NO_NATIVE_DSD,
            (result as RegimeSelection.Rejected).reason,
        )
    }

    @Test
    fun `ForcePcm under BIT_PERFECT inactive — falls back to Auto Native`() {
        // DAC has Native; ForcePcm is inactive under BP, so Auto routes via Native.
        val result = classify(
            DsdRate.DSD64,
            DsdTransportOverride.ForcePcm(192_000),
            policy = FidelityPolicy.BIT_PERFECT,
        )
        assertTrue(result is RegimeSelection.Selected)
        assertEquals(nativeDsdAlt.alternateSetting,
            (result as RegimeSelection.Selected).regime.alternateSetting)
    }

    @Test
    fun `ForcePcm under BIT_PERFECT with no Native rejects`() {
        val noNative = DsdCapabilityScanner.DacDsdProfile(
            nativeDsdRates = emptySet(),
            dopCapableRates = setOf(DsdRate.DSD64),
            dopProfiles = mapOf(DsdRate.DSD64 to pcmAlt),
        )
        val result = classify(
            DsdRate.DSD64,
            DsdTransportOverride.ForcePcm(192_000),
            policy = FidelityPolicy.BIT_PERFECT,
            dac = noNative,
        )
        assertTrue(result is RegimeSelection.Rejected)
        assertEquals(
            TrackRejectionReason.NO_NATIVE_DSD,
            (result as RegimeSelection.Rejected).reason,
        )
    }

    @Test
    fun `ForceDoPCeiling under BIT_PERFECT inactive — falls back to Auto Native`() {
        val result = classify(
            DsdRate.DSD64,
            DsdTransportOverride.ForceDoPCeiling(DsdRate.DSD128),
            policy = FidelityPolicy.BIT_PERFECT,
        )
        assertTrue(result is RegimeSelection.Selected)
        assertEquals(nativeDsdAlt.alternateSetting,
            (result as RegimeSelection.Selected).regime.alternateSetting)
    }

    // Force* under SOURCE_MATCHING / WIDE — the override IS effective.

    @Test
    fun `ForcePcm under SOURCE_MATCHING is effective`() {
        val result = classify(
            DsdRate.DSD64,
            DsdTransportOverride.ForcePcm(192_000),
            policy = FidelityPolicy.SOURCE_MATCHING,
        )
        assertTrue(result is RegimeSelection.Selected)
        assertEquals(192_000, (result as RegimeSelection.Selected).streamSpec.sampleRateHz)
    }

    /**
     * TA1 (what tested): classifies DSD64 under SOURCE_MATCHING with the ForceDoP override on the dual-capable DAC
     *   (was WIDE before Chosen Measure G1); asserts Selected and that the chosen alternate is the DoP carrier's, not
     *   the Native one.
     * TA2 (user-observable): a Source Matching listener who forces DoP gets DoP although the DAC could play native DSD.
     * TA3 (semantics): Chosen Measure I-2 / CI-3 (the override acts only under Source Matching) over the Rite of
     *   Restraint Phase E invariant (a force is effective).
     */
    @Test
    fun `ForceDoP under SOURCE_MATCHING is effective`() {
        val result = classify(
            DsdRate.DSD64,
            DsdTransportOverride.ForceDoP,
            policy = FidelityPolicy.SOURCE_MATCHING,
        )
        assertTrue(result is RegimeSelection.Selected)
        // Routes via DoP, not Native, despite Native being available.
        val selected = result as RegimeSelection.Selected
        assertEquals(pcmAlt.alternateSetting, selected.regime.alternateSetting)
    }

    /**
     * TA1 (what tested): every DSD override (Auto, ForceDoP, ForceDoPCeiling, ForcePcm) classified for DSD64
     *   under WIDE on the dual-capable DAC with the scan baseline requested; the result must be identical to the
     *   Auto result and must never be the Native alternate or a DoP carrier.
     * TA2 (user-observable): a Wide listener's stored DSD transport setting changes nothing they hear.
     * TA3 (semantics): Chosen Measure CI-3 / I-2 (the override takes effect only under Source Matching); replaces
     *   `ForceDoP under WIDE is effective` (retired by the spec). SOURCE_MATCHING variant carried above.
     */
    @Test
    fun `every override is inert under WIDE`() {
        fun wide(o: DsdTransportOverride) = RegimeClassifier.classify(
            profiles = allProfiles, requestedSampleRateHz = 44_100, scanBaselineRateHz = 44_100, requestedChannelCount = 2, // this fixture's scan baseline (pcmAlt carries no 48k)
            policy = FidelityPolicy.WIDE, quirkProfile = DeviceQuirkRegistry.DEFAULT,
            sourceFormat = dsdSource(DsdRate.DSD64), codecClass = CodecClass.LOSSLESS,
            dacDsdProfile = dualCapableProfile, dsdOverride = o,
        )
        val auto = wide(DsdTransportOverride.DEFAULT) as RegimeSelection.Selected
        assertNotEquals(nativeDsdAlt.alternateSetting, auto.regime.alternateSetting)
        for (o in listOf(
            DsdTransportOverride.Auto(preferDoP = true), DsdTransportOverride.ForceDoP,
            DsdTransportOverride.ForceDoPCeiling(DsdRate.DSD128), DsdTransportOverride.ForcePcm(88_200),
        )) {
            val r = wide(o) as RegimeSelection.Selected
            assertEquals("$o", auto.regime, r.regime)
            assertEquals("$o", auto.streamSpec, r.streamSpec)
        }
    }
}
