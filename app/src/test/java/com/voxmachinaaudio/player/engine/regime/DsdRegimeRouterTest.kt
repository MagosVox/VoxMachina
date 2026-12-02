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
import com.voxmachinaaudio.player.audio.dsd.DsdCapabilityScanner
import com.voxmachinaaudio.player.audio.dsd.DsdRate
import com.voxmachinaaudio.player.common.FidelityPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * DSD regime routing tests — all 3 policies × DAC capability matrix.
 *
 * Verifies the Regent-approved DSD policy doctrine:
 * - BIT_PERFECT: native DSD only, reject otherwise
 * - SOURCE_MATCHING: Native → DoP → PCM cascade
 * - WIDE: a single PCM route (Chosen Measure Campaign I, I-1): never Native, never DoP
 *
 * Gate 4 deliverable; the WIDE rows were rewritten by Chosen Measure Campaign I, Gate 1.
 *
 * TA1 (what tested, WIDE rows): [DsdRegimeRouter.route] under WIDE returns [DsdRouteResult.PcmFallback]
 *   whatever the DAC offers (native, DoP, both, neither) and whatever `preferDopOverNative` says.
 * TA2 (user-observable): a Wide listener's DSD is always converted to the one PCM output; it is never
 *   sent as native DSD or DoP, and never silenced on a DAC that happens to be DSD-capable.
 * TA3 (semantics): CI-1 and scope I-1 of the Chosen Measure. The retired invariant "WIDE uses the same
 *   cascade as SOURCE_MATCHING" (doctrine 2026-03-26) is superseded by the spec for WIDE only; the
 *   SOURCE_MATCHING rows below are unchanged, and the classifier-level proof is
 *   ChosenMeasureWideClassifierTest.
 */
class DsdRegimeRouterTest {

    private val dopProfile = DescriptorProfile(
        interfaceNumber = 2, alternateSetting = 2, endpointAddress = 0x07,
        feedbackEndpointAddress = 0x87, syncType = SyncType.ASYNCHRONOUS,
        channelCount = 2, subslotSize = 3, bitResolution = 24,
        maxPacketSize = 1024, sampleRates = setOf(44100, 176400, 352800),
    )

    /** RAW_DATA alt for DSD native (bFormatType=0x06, 4-byte packing). */
    private val nativeProfile = DescriptorProfile(
        interfaceNumber = 2, alternateSetting = 3, endpointAddress = 0x07,
        feedbackEndpointAddress = 0x87, syncType = SyncType.ASYNCHRONOUS,
        channelCount = 2, subslotSize = 4, bitResolution = 32,
        maxPacketSize = 1024, sampleRates = setOf(88200, 176400, 352800),
        formatType = DescriptorProfile.FORMAT_TYPE_RAW_DATA,
    )

    // ---- HERETICAL: unreachable defensive guard ----

    @Test
    fun `HERETICAL policy is unreachable -- route fires the defensive guard`() {
        // Wayward Rite V.1: HERETICAL forks at the service; the engine never receives it.
        // The `error(...)` arm is the in-engine backstop — witness it fires loud.
        val dac = DsdCapabilityScanner.DacDsdProfile()
        assertThrows(IllegalStateException::class.java) {
            DsdRegimeRouter.route(DsdRate.DSD64, FidelityPolicy.HERETICAL, dac)
        }
    }

    // ---- BIT_PERFECT ----

    @Test
    fun `BIT_PERFECT + native DSD available -- routes to Native`() {
        val dac = DsdCapabilityScanner.DacDsdProfile(
            nativeDsdRates = setOf(DsdRate.DSD64),
            nativeProfiles = mapOf(DsdRate.DSD64 to nativeProfile),
            dopCapableRates = setOf(DsdRate.DSD64),
            dopProfiles = mapOf(DsdRate.DSD64 to dopProfile),
        )
        val result = DsdRegimeRouter.route(DsdRate.DSD64, FidelityPolicy.BIT_PERFECT, dac)
        assertTrue("Should route to Native", result is DsdRouteResult.Native)
        assertEquals(DsdRate.DSD64, (result as DsdRouteResult.Native).dsdRate)
    }

    @Test
    fun `BIT_PERFECT + no native DSD -- rejects even if DoP available`() {
        val dac = DsdCapabilityScanner.DacDsdProfile(
            nativeDsdRates = emptySet(),
            dopCapableRates = setOf(DsdRate.DSD64),
            dopProfiles = mapOf(DsdRate.DSD64 to dopProfile),
        )
        val result = DsdRegimeRouter.route(DsdRate.DSD64, FidelityPolicy.BIT_PERFECT, dac)
        assertTrue("Should reject — DoP is not native", result is DsdRouteResult.Rejected)
        assertEquals(TrackRejectionReason.NO_NATIVE_DSD, (result as DsdRouteResult.Rejected).reason)
    }

    @Test
    fun `BIT_PERFECT + no DSD support at all -- rejects`() {
        val dac = DsdCapabilityScanner.DacDsdProfile()
        val result = DsdRegimeRouter.route(DsdRate.DSD64, FidelityPolicy.BIT_PERFECT, dac)
        assertTrue(result is DsdRouteResult.Rejected)
    }

    // ---- SOURCE_MATCHING ----

    @Test
    fun `SOURCE_MATCHING + native available -- routes to Native (tier 1)`() {
        val dac = DsdCapabilityScanner.DacDsdProfile(
            nativeDsdRates = setOf(DsdRate.DSD64),
            nativeProfiles = mapOf(DsdRate.DSD64 to nativeProfile),
            dopCapableRates = setOf(DsdRate.DSD64),
            dopProfiles = mapOf(DsdRate.DSD64 to dopProfile),
        )
        val result = DsdRegimeRouter.route(DsdRate.DSD64, FidelityPolicy.SOURCE_MATCHING, dac)
        assertTrue("Native preferred over DoP", result is DsdRouteResult.Native)
    }

    @Test
    fun `SOURCE_MATCHING + no native, DoP available -- routes to DoP (tier 2)`() {
        val dac = DsdCapabilityScanner.DacDsdProfile(
            nativeDsdRates = emptySet(),
            dopCapableRates = setOf(DsdRate.DSD64),
            dopProfiles = mapOf(DsdRate.DSD64 to dopProfile),
        )
        val result = DsdRegimeRouter.route(DsdRate.DSD64, FidelityPolicy.SOURCE_MATCHING, dac)
        assertTrue("Should route to DoP", result is DsdRouteResult.DoP)
        assertEquals(176400, (result as DsdRouteResult.DoP).carrierRateHz)
    }

    @Test
    fun `SOURCE_MATCHING + no native, no DoP -- falls back to PCM (tier 3)`() {
        val dac = DsdCapabilityScanner.DacDsdProfile()
        val result = DsdRegimeRouter.route(DsdRate.DSD64, FidelityPolicy.SOURCE_MATCHING, dac)
        assertTrue("Should fall back to PCM", result is DsdRouteResult.PcmFallback)
        assertEquals(44100, (result as DsdRouteResult.PcmFallback).targetRateHz)
    }

    @Test
    fun `SOURCE_MATCHING + DSD128 DoP -- carrier rate 352800`() {
        val dac = DsdCapabilityScanner.DacDsdProfile(
            dopCapableRates = setOf(DsdRate.DSD128),
            dopProfiles = mapOf(DsdRate.DSD128 to dopProfile),
        )
        val result = DsdRegimeRouter.route(DsdRate.DSD128, FidelityPolicy.SOURCE_MATCHING, dac)
        assertTrue(result is DsdRouteResult.DoP)
        assertEquals(352800, (result as DsdRouteResult.DoP).carrierRateHz)
    }

    // ---- WIDE ----

    @Test
    fun `WIDE + native available -- routes to PcmFallback (Wide never sends native DSD)`() {
        val dac = DsdCapabilityScanner.DacDsdProfile(
            nativeDsdRates = setOf(DsdRate.DSD64),
            nativeProfiles = mapOf(DsdRate.DSD64 to nativeProfile),
        )
        val result = DsdRegimeRouter.route(DsdRate.DSD64, FidelityPolicy.WIDE, dac)
        assertTrue("WIDE must decimate, was $result", result is DsdRouteResult.PcmFallback)
    }

    @Test
    fun `WIDE + no native, DoP available -- routes to PcmFallback (Wide never sends DoP)`() {
        val dac = DsdCapabilityScanner.DacDsdProfile(
            dopCapableRates = setOf(DsdRate.DSD64),
            dopProfiles = mapOf(DsdRate.DSD64 to dopProfile),
        )
        val result = DsdRegimeRouter.route(DsdRate.DSD64, FidelityPolicy.WIDE, dac)
        assertTrue("WIDE must decimate, was $result", result is DsdRouteResult.PcmFallback)
    }

    @Test
    fun `WIDE + no DSD support -- falls back to PCM`() {
        val dac = DsdCapabilityScanner.DacDsdProfile()
        val result = DsdRegimeRouter.route(DsdRate.DSD64, FidelityPolicy.WIDE, dac)
        assertTrue(result is DsdRouteResult.PcmFallback)
    }

    // ---- CASCADE ORDER enforcement ----

    @Test
    fun `cascade order -- Native chosen over DoP when both available`() {
        val dac = DsdCapabilityScanner.DacDsdProfile(
            nativeDsdRates = setOf(DsdRate.DSD64),
            nativeProfiles = mapOf(DsdRate.DSD64 to nativeProfile),
            dopCapableRates = setOf(DsdRate.DSD64),
            dopProfiles = mapOf(DsdRate.DSD64 to dopProfile),
        )
        // SOURCE_MATCHING prefers Native; WIDE no longer cascades at all (Chosen Measure I-1)
        val sm = DsdRegimeRouter.route(DsdRate.DSD64, FidelityPolicy.SOURCE_MATCHING, dac)
        val wide = DsdRegimeRouter.route(DsdRate.DSD64, FidelityPolicy.WIDE, dac)
        assertTrue("SOURCE_MATCHING: Native over DoP", sm is DsdRouteResult.Native)
        assertTrue("WIDE: single PCM route, no cascade", wide is DsdRouteResult.PcmFallback)
    }

    @Test
    fun `cascade order -- DoP chosen over PCM when both available`() {
        val dac = DsdCapabilityScanner.DacDsdProfile(
            dopCapableRates = setOf(DsdRate.DSD64),
            dopProfiles = mapOf(DsdRate.DSD64 to dopProfile),
        )
        val result = DsdRegimeRouter.route(DsdRate.DSD64, FidelityPolicy.SOURCE_MATCHING, dac)
        assertTrue("DoP over PCM fallback", result is DsdRouteResult.DoP)
    }

    // ---- Rate mismatch ----

    @Test
    fun `DSD128 source + DAC only supports DSD64 native -- no native match`() {
        val dac = DsdCapabilityScanner.DacDsdProfile(
            nativeDsdRates = setOf(DsdRate.DSD64),  // only DSD64
            nativeProfiles = mapOf(DsdRate.DSD64 to nativeProfile),
        )
        val result = DsdRegimeRouter.route(DsdRate.DSD128, FidelityPolicy.BIT_PERFECT, dac)
        assertTrue("DSD128 should not match DSD64 native", result is DsdRouteResult.Rejected)
    }

    @Test
    fun `DSD256 source + DAC supports DSD64 DoP only -- PCM fallback`() {
        val dac = DsdCapabilityScanner.DacDsdProfile(
            dopCapableRates = setOf(DsdRate.DSD64),
            dopProfiles = mapOf(DsdRate.DSD64 to dopProfile),
        )
        val result = DsdRegimeRouter.route(DsdRate.DSD256, FidelityPolicy.SOURCE_MATCHING, dac)
        assertTrue("DSD256 should not match DSD64 DoP", result is DsdRouteResult.PcmFallback)
    }

    // ---- TC44Grip scenario ----

    @Test
    fun `TC44Grip -- no native DSD, DSD64 DoP via 176400 Hz S24_3LE`() {
        // TC44Grip: S24_3LE alt with rates 44.1k-768kHz, no native DSD alts
        val tc44Profile = DsdCapabilityScanner.DacDsdProfile(
            nativeDsdRates = emptySet(),
            dopCapableRates = setOf(DsdRate.DSD64, DsdRate.DSD128, DsdRate.DSD256),
            dopProfiles = mapOf(
                DsdRate.DSD64 to dopProfile,
                DsdRate.DSD128 to dopProfile,
                DsdRate.DSD256 to dopProfile,
            ),
        )

        // BIT_PERFECT rejects (no native)
        val bp = DsdRegimeRouter.route(DsdRate.DSD64, FidelityPolicy.BIT_PERFECT, tc44Profile)
        assertTrue("BIT_PERFECT rejects on TC44Grip", bp is DsdRouteResult.Rejected)

        // SOURCE_MATCHING routes to DoP
        val sm = DsdRegimeRouter.route(DsdRate.DSD64, FidelityPolicy.SOURCE_MATCHING, tc44Profile)
        assertTrue("SOURCE_MATCHING routes to DoP on TC44Grip", sm is DsdRouteResult.DoP)

        // WIDE decimates to PCM (Chosen Measure I-1), even though the DAC could take DoP
        val wide = DsdRegimeRouter.route(DsdRate.DSD64, FidelityPolicy.WIDE, tc44Profile)
        assertTrue("WIDE decimates on TC44Grip", wide is DsdRouteResult.PcmFallback)
    }

    // ---- preferDopOverNative toggle ----

    private val dualCapableProfile = DsdCapabilityScanner.DacDsdProfile(
        nativeDsdRates = setOf(DsdRate.DSD64),
        nativeProfiles = mapOf(DsdRate.DSD64 to nativeProfile),
        dopCapableRates = setOf(DsdRate.DSD64),
        dopProfiles = mapOf(DsdRate.DSD64 to dopProfile),
    )

    @Test
    fun `preferDopOverNative=false -- SOURCE_MATCHING routes to Native when both available`() {
        val result = DsdRegimeRouter.route(DsdRate.DSD64, FidelityPolicy.SOURCE_MATCHING, dualCapableProfile, preferDopOverNative = false)
        assertTrue("Default cascade prefers Native", result is DsdRouteResult.Native)
    }

    @Test
    fun `preferDopOverNative=true -- SOURCE_MATCHING routes to DoP when both available`() {
        val result = DsdRegimeRouter.route(DsdRate.DSD64, FidelityPolicy.SOURCE_MATCHING, dualCapableProfile, preferDopOverNative = true)
        assertTrue("Reversed cascade prefers DoP", result is DsdRouteResult.DoP)
    }

    @Test
    fun `preferDopOverNative=true -- WIDE ignores the preference and decimates`() {
        val result = DsdRegimeRouter.route(DsdRate.DSD64, FidelityPolicy.WIDE, dualCapableProfile, preferDopOverNative = true)
        assertTrue("WIDE ignores the DoP preference", result is DsdRouteResult.PcmFallback)
    }

    @Test
    fun `preferDopOverNative=true -- BIT_PERFECT ignores preference, routes to Native`() {
        val result = DsdRegimeRouter.route(DsdRate.DSD64, FidelityPolicy.BIT_PERFECT, dualCapableProfile, preferDopOverNative = true)
        assertTrue("BIT_PERFECT ignores DoP preference", result is DsdRouteResult.Native)
    }

    @Test
    fun `preferDopOverNative=true -- falls back to Native when DoP unavailable`() {
        val nativeOnlyProfile = DsdCapabilityScanner.DacDsdProfile(
            nativeDsdRates = setOf(DsdRate.DSD64),
            nativeProfiles = mapOf(DsdRate.DSD64 to nativeProfile),
            dopCapableRates = emptySet(),
            dopProfiles = emptyMap(),
        )
        val result = DsdRegimeRouter.route(DsdRate.DSD64, FidelityPolicy.SOURCE_MATCHING, nativeOnlyProfile, preferDopOverNative = true)
        assertTrue("Falls back to Native when DoP unavailable", result is DsdRouteResult.Native)
    }

    @Test
    fun `preferDopOverNative=true -- PCM fallback when neither available`() {
        val emptyProfile = DsdCapabilityScanner.DacDsdProfile()
        val result = DsdRegimeRouter.route(DsdRate.DSD64, FidelityPolicy.SOURCE_MATCHING, emptyProfile, preferDopOverNative = true)
        assertTrue("PCM fallback when neither available", result is DsdRouteResult.PcmFallback)
    }
}
