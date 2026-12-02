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
import com.voxmachinaaudio.player.audio.PayloadFormat
import com.voxmachinaaudio.player.audio.SyncType
import com.voxmachinaaudio.player.audio.device.DeviceQuirkRegistry
import com.voxmachinaaudio.player.audio.device.DsdTransportOverride
import com.voxmachinaaudio.player.audio.dsd.DsdCapabilityScanner
import com.voxmachinaaudio.player.audio.dsd.DsdRate
import com.voxmachinaaudio.player.audio.source.SourceEncoding
import com.voxmachinaaudio.player.audio.source.SourceFormat
import com.voxmachinaaudio.player.common.CodecClass
import com.voxmachinaaudio.player.common.FidelityPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Shaped Bit G0 - the regime readers under the MODULATED_DSD creed, and the I9 goldens
 * that pin the sacred three's outcomes for the same fixtures.
 *
 * The router decides a DSD FILE's route (native or refused typed - ruling F-B); the classifier's PCM
 * arm refuses a PCM source typed when the caller supplies no target rate (the real admission of
 * Gate 2-A is pinned in `ModulatedDsdPcmAdmissionTest`); the override collapse
 * keeps every Force* override from steering a creed route. The sacred-three rows are goldens written
 * from the policies' definitions (BIT_PERFECT: native only; SOURCE_MATCHING / WIDE: native, then DoP,
 * then PCM), not read back from the current output.
 */
class ModulatedDsdRegimeTest {

    // ---- Fixtures (shape follows DsdTransportOverrideClassifierTest) ----

    private val pcmAlt = DescriptorProfile(
        interfaceNumber = 1, alternateSetting = 1, endpointAddress = 0x01,
        feedbackEndpointAddress = 0x81, syncType = SyncType.ASYNCHRONOUS,
        channelCount = 2, subslotSize = 3, bitResolution = 24, maxPacketSize = 1024,
        sampleRates = setOf(44100, 88200, 176400, 352800, 705600, 192000, 384000, 768000),
        endpointInterval = 1, vendorId = 0x1234, productId = 0x5678,
    )

    private val nativeAlt = DescriptorProfile(
        interfaceNumber = 1, alternateSetting = 3, endpointAddress = 0x02,
        feedbackEndpointAddress = 0x82, syncType = SyncType.ASYNCHRONOUS,
        channelCount = 2, subslotSize = 4, bitResolution = 32, maxPacketSize = 1024,
        sampleRates = setOf(176400, 352800, 705600), endpointInterval = 1,
        vendorId = 0x1234, productId = 0x5678,
        formatType = DescriptorProfile.FORMAT_TYPE_RAW_DATA,
    )

    private val allProfiles = listOf(pcmAlt, nativeAlt)

    private val dualDac = DsdCapabilityScanner.DacDsdProfile(
        nativeDsdRates = setOf(DsdRate.DSD64),
        nativeProfiles = mapOf(DsdRate.DSD64 to nativeAlt),
        dopCapableRates = setOf(DsdRate.DSD64),
        dopProfiles = mapOf(DsdRate.DSD64 to pcmAlt),
    )
    private val dopOnlyDac = DsdCapabilityScanner.DacDsdProfile(
        dopCapableRates = setOf(DsdRate.DSD64),
        dopProfiles = mapOf(DsdRate.DSD64 to pcmAlt),
    )
    private val noDsdDac = DsdCapabilityScanner.DacDsdProfile()

    private fun dsdSource() = SourceFormat(
        sampleRateHz = (DsdRate.DSD64.bitRateHz / 64).toInt(),
        channelCount = 2,
        sourceBitDepth = 1,
        encoding = SourceEncoding.DSD,
        dsdRateMultiplier = DsdRate.DSD64.multiplier,
    )

    private fun pcmSource() = SourceFormat(sampleRateHz = 48000, channelCount = 2, sourceBitDepth = 24)

    private fun classifyDsd(
        policy: FidelityPolicy,
        dac: DsdCapabilityScanner.DacDsdProfile,
        override: DsdTransportOverride = DsdTransportOverride.DEFAULT,
    ): RegimeSelection = RegimeClassifier.classify(
        profiles = allProfiles,
        requestedSampleRateHz = 44100,
        requestedChannelCount = 2,
        policy = policy,
        quirkProfile = DeviceQuirkRegistry.DEFAULT,
        sourceFormat = dsdSource(),
        codecClass = CodecClass.LOSSLESS,
        dacDsdProfile = dac,
        dsdOverride = override,
    )

    // ---- Router ----

    /**
     * TA1 (what tested): [DsdRegimeRouter.route] under MODULATED_DSD returns Native when the DAC
     *   has a witnessed native alternate; Rejected(NO_NATIVE_DSD) when it has DoP only (never DoP)
     *   and when it has nothing (never PcmFallback); Rejected(MODULATED_DSD_UNDELIVERABLE) for a
     *   multichannel source even on a native-capable DAC.
     *
     * TA2 (user-observable): a DSD file under the creed is either carried as native DSD or refused
     *   by name; it is never silently re-encoded as DoP or decimated to PCM.
     *
     * TA3 (semantics): campaign ruling F-B (`tryNative ?: Rejected`), invariant I1 (no PCM alternate
     *   ranked under the creed), `charter.VI.1` (no silent fallback).
     */
    @Test
    fun `router - creed carries native or refuses typed, never DoP nor PCM`() {
        val native = DsdRegimeRouter.route(DsdRate.DSD64, FidelityPolicy.MODULATED_DSD, dualDac)
        assertTrue(native is DsdRouteResult.Native)

        val dopOnly = DsdRegimeRouter.route(DsdRate.DSD64, FidelityPolicy.MODULATED_DSD, dopOnlyDac)
        assertEquals(TrackRejectionReason.NO_NATIVE_DSD, (dopOnly as DsdRouteResult.Rejected).reason)

        val none = DsdRegimeRouter.route(DsdRate.DSD64, FidelityPolicy.MODULATED_DSD, noDsdDac)
        assertEquals(TrackRejectionReason.NO_NATIVE_DSD, (none as DsdRouteResult.Rejected).reason)

        val multi = DsdRegimeRouter.route(DsdRate.DSD64, FidelityPolicy.MODULATED_DSD, dualDac, channelCount = 6)
        assertEquals(
            TrackRejectionReason.MODULATED_DSD_UNDELIVERABLE,
            (multi as DsdRouteResult.Rejected).reason,
        )
    }

    /**
     * TA1 (what tested): the sacred three's router goldens - BIT_PERFECT: native on a dual DAC,
     *   Rejected(NO_NATIVE_DSD) on DoP-only; SOURCE_MATCHING: DoP on DoP-only; WIDE: PcmFallback on
     *   a DAC with no DSD alternate.
     *
     * TA2 (user-observable): a listener on Bit-Perfect, Source Matching or Wide hears the routes the
     *   policies have always chosen; adding the creed changed none of them.
     *
     * TA3 (semantics): campaign invariant I9; the DSD policy doctrine of 2026-03-26 recorded in the
     *   router's KDoc.
     */
    @Test
    fun `router - sacred three goldens unmoved (I9)`() {
        assertTrue(DsdRegimeRouter.route(DsdRate.DSD64, FidelityPolicy.BIT_PERFECT, dualDac) is DsdRouteResult.Native)
        assertEquals(
            TrackRejectionReason.NO_NATIVE_DSD,
            (DsdRegimeRouter.route(DsdRate.DSD64, FidelityPolicy.BIT_PERFECT, dopOnlyDac) as DsdRouteResult.Rejected).reason,
        )
        assertTrue(
            DsdRegimeRouter.route(DsdRate.DSD64, FidelityPolicy.SOURCE_MATCHING, dopOnlyDac) is DsdRouteResult.DoP,
        )
        assertTrue(
            DsdRegimeRouter.route(DsdRate.DSD64, FidelityPolicy.WIDE, noDsdDac) is DsdRouteResult.PcmFallback,
        )
    }

    // ---- Classifier ----

    /**
     * TA1 (what tested): [RegimeClassifier.classify] under MODULATED_DSD for a PCM source (no DSD
     *   encoding) with NO target DSD rate supplied (the derivation yields none: the stored rate lies
     *   below the DAC's lowest, Gate 3 F-V) returns Rejected(MODULATED_DSD_NO_NATIVE_ALT) - the DAC
     *   reason, naming no rate the DAC lacks - carrying the creed as policy and a non-empty selection
     *   log, and never a Selected PCM regime; the same PCM source under WIDE and SOURCE_MATCHING is
     *   Selected (I9). Re-scoped at Gate 2-A: the real admission (target supplied) is pinned in
     *   `ModulatedDsdPcmAdmissionTest`; this test keeps the fail-closed no-target arm.
     *
     * TA2 (user-observable): a creed track whose target rate was never supplied is skipped by name
     *   rather than guessed onto a rate the listener did not choose; PCM tracks under the ordinary
     *   policies play as always.
     *
     * TA3 (semantics): campaign invariants I1 and I9; `charter.VI.1`.
     */
    @Test
    fun `classifier - PCM source under the creed with no target is refused typed, ordinary policies still select`() {
        val creed = RegimeClassifier.classify(
            profiles = TestProfiles.weaklingDac(),
            requestedSampleRateHz = 48000,
            requestedChannelCount = 2,
            policy = FidelityPolicy.MODULATED_DSD,
            sourceFormat = pcmSource(),
            codecClass = CodecClass.LOSSLESS,
        )
        assertTrue(creed is RegimeSelection.Rejected)
        creed as RegimeSelection.Rejected
        assertEquals(TrackRejectionReason.MODULATED_DSD_NO_NATIVE_ALT, creed.reason)
        assertEquals(FidelityPolicy.MODULATED_DSD, creed.policy)
        assertTrue(creed.selectionLog.isNotEmpty())

        for (p in listOf(FidelityPolicy.WIDE, FidelityPolicy.SOURCE_MATCHING)) {
            val r = RegimeClassifier.classify(
                profiles = TestProfiles.weaklingDac(),
                requestedSampleRateHz = 48000,
                requestedChannelCount = 2,
                policy = p,
                sourceFormat = pcmSource(),
                codecClass = CodecClass.LOSSLESS,
            )
            assertTrue("PCM 48k under $p must select", r is RegimeSelection.Selected)
        }
    }

    /**
     * TA1 (what tested): a DSD64 file on a native-capable DAC under the creed selects the native
     *   alternate for Auto and for every Force* override (the overrides collapse to Auto, stored
     *   value untouched); on a DoP-only DAC it is Rejected(NO_NATIVE_DSD). Under SOURCE_MATCHING the
     *   same ForceDoP override still selects the DoP (PCM) alternate (I9).
     *
     * TA2 (user-observable): a listener's stored transport override is preserved but cannot steer
     *   the creed onto DoP or PCM; under the ordinary policies the override works as before.
     *
     * TA3 (semantics): campaign invariant I3 (stored preserved, effective derived - the
     *   Bit-Perfect collapse precedent extended by name) and I9.
     */
    @Test
    fun `classifier - Force overrides collapse under the creed, sacred behaviour unmoved`() {
        val nativeAltNumber = nativeAlt.alternateSetting
        val overrides = listOf(
            DsdTransportOverride.DEFAULT,
            DsdTransportOverride.ForceDoP,
            DsdTransportOverride.ForcePcm(48000),
            DsdTransportOverride.ForceDoPCeiling(DsdRate.DSD128),
        )
        for (o in overrides) {
            val r = classifyDsd(FidelityPolicy.MODULATED_DSD, dualDac, o)
            assertTrue("creed + $o must select", r is RegimeSelection.Selected)
            assertEquals("creed + $o must stay native", nativeAltNumber, (r as RegimeSelection.Selected).regime.alternateSetting)
            assertEquals("creed + $o must publish the creed, not an expediency policy", FidelityPolicy.MODULATED_DSD, r.policy)
        }
        val dopOnly = classifyDsd(FidelityPolicy.MODULATED_DSD, dopOnlyDac)
        assertEquals(TrackRejectionReason.NO_NATIVE_DSD, (dopOnly as RegimeSelection.Rejected).reason)

        val sm = classifyDsd(FidelityPolicy.SOURCE_MATCHING, dualDac, DsdTransportOverride.ForceDoP)
        assertEquals(pcmAlt.alternateSetting, (sm as RegimeSelection.Selected).regime.alternateSetting)
        val bp = classifyDsd(FidelityPolicy.BIT_PERFECT, dualDac, DsdTransportOverride.ForceDoP)
        assertEquals(nativeAltNumber, (bp as RegimeSelection.Selected).regime.alternateSetting)
    }

    // ---- Ranker ----

    /**
     * TA1 (what tested): [RegimeRanker.rank] under MODULATED_DSD with two candidates (so the
     *   single-candidate short-circuit is not taken) returns null - the fail-closed answer - while
     *   the same two candidates under WIDE yield a winner.
     *
     * TA2 (user-observable): a PCM alternate is never chosen to carry the creed; a source the creed
     *   cannot carry is refused by name rather than silently played through a PCM path.
     *
     * TA3 (semantics): campaign invariant I1 (no PCM alternate ranked under the creed), `charter.VI.1`
     *   (no silent fallback) and I9 (WIDE ranks as before).
     */
    @Test
    fun `ranker - the creed ranks no candidate, WIDE still does`() {
        val candidates = listOf(
            TransportRegimeCandidate(TestProfiles.alt1S16(), PayloadFormat.S16_LE),
            TransportRegimeCandidate(TestProfiles.alt3S32(), PayloadFormat.S32_LE),
        )
        assertEquals(
            null,
            RegimeRanker.rank(candidates, FidelityPolicy.MODULATED_DSD, requestedSampleRateHz = 48000),
        )
        assertTrue(RegimeRanker.rank(candidates, FidelityPolicy.WIDE, requestedSampleRateHz = 48000) != null)
    }
}
