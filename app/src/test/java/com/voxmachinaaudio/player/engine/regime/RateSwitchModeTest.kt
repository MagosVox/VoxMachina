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
import com.voxmachinaaudio.player.audio.ScannerResult
import com.voxmachinaaudio.player.audio.SyncType
import com.voxmachinaaudio.player.audio.UsbSpeedClass
import com.voxmachinaaudio.player.audio.device.DeviceQuirkProfile
import com.voxmachinaaudio.player.audio.device.DeviceQuirkRegistry
import com.voxmachinaaudio.player.audio.device.RateSwitchPrior
import com.voxmachinaaudio.player.audio.device.SetCurBehavior
import com.voxmachinaaudio.player.engine.session.SessionCreationDispatcher
import org.junit.Assert.*
import org.junit.Test

/**
 * Tests for the rate switch mode computation logic.
 *
 * Calls [SessionCreationDispatcher.computeRateSwitchMode] DIRECTLY — no inline mirror
 * (the prior duplicate drifted from production; Ancient Voice Coda T2 replaces it).
 * Pure JVM — no Android dependencies (computeRateSwitchMode reads only data classes).
 */
class RateSwitchModeTest {

    private fun profile(rates: Set<Int>, isUac1: Boolean): DescriptorProfile =
        DescriptorProfile(
            interfaceNumber = 1, alternateSetting = 1, endpointAddress = 0x01,
            feedbackEndpointAddress = if (isUac1) 0 else 0x81,
            syncType = if (isUac1) SyncType.ADAPTIVE else SyncType.ASYNCHRONOUS,
            channelCount = 2, subslotSize = if (isUac1) 2 else 4,
            bitResolution = if (isUac1) 16 else 32, maxPacketSize = 196,
            sampleRates = rates, usbSpeedClass = UsbSpeedClass.HIGH,
            isUac1 = isUac1,
            clockSourceId = if (isUac1) -1 else 10,
            acInterfaceNumber = if (isUac1) -1 else 0,
        )

    /**
     * Drives the production classifier. `isUac1=false` (UAC2) by default to preserve the
     * legacy clock-range fixtures (which witness the UAC2 GET_RANGE gate → UAC2_PROVISIONAL).
     */
    private fun computeMode(
        rateSwitchPrior: RateSwitchPrior = RateSwitchPrior.UNKNOWN,
        setCurBehavior: SetCurBehavior = SetCurBehavior.OPTIONAL,
        provisionalRejectedRates: Set<Int> = emptySet(),
        clockRangeSucceeded: Boolean = false,
        sourceRate: Int = 44100,
        scanRate: Int = 48000,
        advertisedRates: Set<Int> = setOf(44100, 48000, 96000),
        isUac1: Boolean = false,
        continuousRange: IntRange? = null,
    ): RateSwitchMode {
        val quirk = DeviceQuirkRegistry.DEFAULT.copy(
            setCurBehavior = setCurBehavior,
            rateSwitchPrior = rateSwitchPrior,
        )
        val prof = profile(advertisedRates, isUac1).copy(continuousRange = continuousRange)
        val scan = ScannerResult(
            profiles = listOf(prof),
            logLines = emptyList(),
            audioSpecVersion = if (isUac1) 0x0100 else 0x0200,
            clockRangeQuerySucceeded = clockRangeSucceeded,
        )
        return SessionCreationDispatcher.computeRateSwitchMode(
            quirk, scan, sourceRate, scanRate, provisionalRejectedRates,
        )
    }

    @Test
    fun `registry proven KNOWN_SWITCHABLE yields PROVEN`() {
        assertEquals(RateSwitchMode.PROVEN, computeMode(rateSwitchPrior = RateSwitchPrior.KNOWN_SWITCHABLE))
    }

    @Test
    fun `registry proven overrides all other signals`() {
        // Even with failed provisional, no clock range, etc — PROVEN wins
        assertEquals(
            RateSwitchMode.PROVEN,
            computeMode(
                rateSwitchPrior = RateSwitchPrior.KNOWN_SWITCHABLE,
                provisionalRejectedRates = setOf(44100),  // source rate is in rejected set
                clockRangeSucceeded = false,
            ),
        )
    }

    @Test
    fun `provisional failed memory yields BASELINE_LOCKED`() {
        assertEquals(
            RateSwitchMode.BASELINE_LOCKED,
            computeMode(
                provisionalRejectedRates = setOf(44100),  // source rate is in rejected set
                clockRangeSucceeded = true,
            ),
        )
    }

    @Test
    fun `GET_RANGE failed yields BASELINE_LOCKED`() {
        assertEquals(
            RateSwitchMode.BASELINE_LOCKED,
            computeMode(clockRangeSucceeded = false),
        )
    }

    @Test
    fun `source rate equals scan rate yields BASELINE_LOCKED`() {
        assertEquals(
            RateSwitchMode.BASELINE_LOCKED,
            computeMode(
                clockRangeSucceeded = true,
                sourceRate = 48000,
                scanRate = 48000,
            ),
        )
    }

    @Test
    fun `source rate not advertised yields BASELINE_LOCKED`() {
        assertEquals(
            RateSwitchMode.BASELINE_LOCKED,
            computeMode(
                clockRangeSucceeded = true,
                sourceRate = 88200,
                advertisedRates = setOf(44100, 48000, 96000), // 88200 not in set
            ),
        )
    }

    @Test
    fun `unknown UAC2 device with GET_RANGE and advertised rate yields UAC2_PROVISIONAL`() {
        assertEquals(
            RateSwitchMode.UAC2_PROVISIONAL,
            computeMode(
                clockRangeSucceeded = true,
                sourceRate = 44100,
                scanRate = 48000,
                advertisedRates = setOf(44100, 48000, 96000),
            ),
        )
    }

    @Test
    fun `UAC2_PROVISIONAL requires all evidence present`() {
        // Clock range succeeded + rate advertised + rate differs from scan = UAC2_PROVISIONAL
        assertEquals(
            RateSwitchMode.UAC2_PROVISIONAL,
            computeMode(
                clockRangeSucceeded = true,
                sourceRate = 96000,
                scanRate = 48000,
                advertisedRates = setOf(44100, 48000, 96000),
            ),
        )
    }

    // ---- UAC1 split (Ancient Voice Coda) ----

    @Test
    fun `UAC1 discrete advertised non-baseline yields UAC1_PROVISIONAL`() {
        assertEquals(
            RateSwitchMode.UAC1_PROVISIONAL,
            computeMode(
                isUac1 = true,
                clockRangeSucceeded = false, // UAC1 never has a UAC2 GET_RANGE witness
                sourceRate = 96000,
                scanRate = 48000,
                advertisedRates = setOf(44100, 48000, 96000),
            ),
        )
    }

    @Test
    fun `UAC1 continuous in-band non-canonical rate yields UAC1_PROVISIONAL`() {
        assertEquals(
            RateSwitchMode.UAC1_PROVISIONAL,
            computeMode(
                isUac1 = true,
                clockRangeSucceeded = false,
                sourceRate = 64000, // non-canonical, not in discrete set, but in [44100,192000]
                scanRate = 48000,
                advertisedRates = setOf(44100, 48000),
                continuousRange = 44100..192000,
            ),
        )
    }

    @Test
    fun `UAC1 baseline rate yields BASELINE_LOCKED`() {
        assertEquals(
            RateSwitchMode.BASELINE_LOCKED,
            computeMode(
                isUac1 = true,
                sourceRate = 48000,
                scanRate = 48000, // Arm E
                advertisedRates = setOf(44100, 48000, 96000),
            ),
        )
    }

    @Test
    fun `UAC1 not-advertised rate yields BASELINE_LOCKED`() {
        assertEquals(
            RateSwitchMode.BASELINE_LOCKED,
            computeMode(
                isUac1 = true,
                sourceRate = 88200, // Arm F — not in discrete set, no continuous range
                scanRate = 48000,
                advertisedRates = setOf(44100, 48000, 96000),
            ),
        )
    }

    @Test
    fun `UAC1 device reporting audioSpecVersion 0x0101 still classified UAC1`() {
        // The classifier reuses DescriptorProfile.isUac1 (= audioSpecVersion < 0x0200),
        // NOT an == 0x0100 exact-equality proxy. A device reporting 0x0101 has isUac1=true.
        val quirk = DeviceQuirkRegistry.DEFAULT
        val prof = profile(setOf(44100, 48000, 96000), isUac1 = true)
        val scan = ScannerResult(
            profiles = listOf(prof),
            logLines = emptyList(),
            audioSpecVersion = 0x0101,
            clockRangeQuerySucceeded = false,
        )
        assertEquals(
            RateSwitchMode.UAC1_PROVISIONAL,
            SessionCreationDispatcher.computeRateSwitchMode(quirk, scan, 96000, 48000, emptySet()),
        )
    }

    // ---- Reorder equivalence (UAC2 clockRange=false → BASELINE_LOCKED) ----

    @Test
    fun `UAC2 clockRange false with rate equal scan yields BASELINE_LOCKED`() {
        // Arm E fires before the (deleted-and-reintroduced) UAC2 clock-range arm; outcome-neutral.
        assertEquals(
            RateSwitchMode.BASELINE_LOCKED,
            computeMode(
                isUac1 = false,
                clockRangeSucceeded = false,
                sourceRate = 48000,
                scanRate = 48000,
                advertisedRates = setOf(44100, 48000, 96000),
            ),
        )
    }

    @Test
    fun `UAC2 clockRange false with not-advertised rate yields BASELINE_LOCKED`() {
        // Arm F fires before the UAC2 clock-range arm; outcome-neutral with the old order.
        assertEquals(
            RateSwitchMode.BASELINE_LOCKED,
            computeMode(
                isUac1 = false,
                clockRangeSucceeded = false,
                sourceRate = 88200,
                scanRate = 48000,
                advertisedRates = setOf(44100, 48000, 96000),
            ),
        )
    }

    @Test
    fun `UAC2 advertised non-baseline but clockRange false yields BASELINE_LOCKED`() {
        // The positive Arm I requires clockRangeQuerySucceeded; absent it, Arm J → BASELINE_LOCKED.
        assertEquals(
            RateSwitchMode.BASELINE_LOCKED,
            computeMode(
                isUac1 = false,
                clockRangeSucceeded = false,
                sourceRate = 96000,
                scanRate = 48000,
                advertisedRates = setOf(44100, 48000, 96000),
            ),
        )
    }

    @Test
    fun `SKIP setCurBehavior yields BASELINE_LOCKED regardless of prior`() {
        assertEquals(
            RateSwitchMode.BASELINE_LOCKED,
            computeMode(
                setCurBehavior = SetCurBehavior.SKIP,
                rateSwitchPrior = RateSwitchPrior.KNOWN_SWITCHABLE,
                clockRangeSucceeded = true,
            ),
        )
    }

    @Test
    fun `KNOWN_LOCKED yields BASELINE_LOCKED`() {
        assertEquals(
            RateSwitchMode.BASELINE_LOCKED,
            computeMode(
                rateSwitchPrior = RateSwitchPrior.KNOWN_LOCKED,
                clockRangeSucceeded = true,
                sourceRate = 96000,
                scanRate = 48000,
            ),
        )
    }

    @Test
    fun `BASELINE_LOCKED never enters provisional check — no infinite retry`() {
        // This test verifies the invariant: BASELINE_LOCKED with all evidence present
        // still produces BASELINE_LOCKED because the rate matches scan
        assertEquals(
            RateSwitchMode.BASELINE_LOCKED,
            computeMode(
                clockRangeSucceeded = true,
                sourceRate = 48000,  // same as scan
                scanRate = 48000,
            ),
        )
    }

    // ---- Pure helper tests ----

    @Test
    fun `shouldResetProvisionalDiagnostics true on first entry`() {
        assertTrue(shouldResetProvisionalDiagnostics(null))
    }

    @Test
    fun `shouldResetProvisionalDiagnostics false on retry`() {
        assertFalse(shouldResetProvisionalDiagnostics(RateSwitchMode.BASELINE_LOCKED))
        assertFalse(shouldResetProvisionalDiagnostics(RateSwitchMode.PROVEN))
        assertFalse(shouldResetProvisionalDiagnostics(RateSwitchMode.UAC1_PROVISIONAL))
        assertFalse(shouldResetProvisionalDiagnostics(RateSwitchMode.UAC2_PROVISIONAL))
    }

    @Test
    fun `deriveRateSwitchOutcome PROVEN_SWITCHED when registry and rate differs`() {
        assertEquals(
            RateSwitchOutcome.PROVEN_SWITCHED,
            deriveRateSwitchOutcome(rateSwitchPrior = RateSwitchPrior.KNOWN_SWITCHABLE, sessionRateDiffersFromScan = true, provisionalAttempted = false, provisionalAccepted = false),
        )
    }

    @Test
    fun `deriveRateSwitchOutcome BASELINE when proven but same rate`() {
        assertEquals(
            RateSwitchOutcome.BASELINE,
            deriveRateSwitchOutcome(rateSwitchPrior = RateSwitchPrior.KNOWN_SWITCHABLE, sessionRateDiffersFromScan = false, provisionalAttempted = false, provisionalAccepted = false),
        )
    }

    @Test
    fun `deriveRateSwitchOutcome PROVISIONAL_ACCEPTED`() {
        assertEquals(
            RateSwitchOutcome.PROVISIONAL_ACCEPTED,
            deriveRateSwitchOutcome(rateSwitchPrior = RateSwitchPrior.UNKNOWN, sessionRateDiffersFromScan = true, provisionalAttempted = true, provisionalAccepted = true),
        )
    }

    @Test
    fun `deriveRateSwitchOutcome PROVISIONAL_FAILED_RETRIED`() {
        assertEquals(
            RateSwitchOutcome.PROVISIONAL_FAILED_RETRIED,
            deriveRateSwitchOutcome(rateSwitchPrior = RateSwitchPrior.UNKNOWN, sessionRateDiffersFromScan = true, provisionalAttempted = true, provisionalAccepted = false),
        )
    }

    @Test
    fun `deriveRateSwitchOutcome KNOWN_SWITCHABLE same-rate with provisional — falls through to PROVISIONAL_ACCEPTED`() {
        // KNOWN_SWITCHABLE guard requires sessionRateDiffersFromScan=true.
        // When same-rate, it falls through to the provisional arms.
        // Documents the actual fall-through behavior as a contract.
        assertEquals(
            RateSwitchOutcome.PROVISIONAL_ACCEPTED,
            deriveRateSwitchOutcome(rateSwitchPrior = RateSwitchPrior.KNOWN_SWITCHABLE, sessionRateDiffersFromScan = false, provisionalAttempted = true, provisionalAccepted = true),
        )
    }

    @Test
    fun `deriveRateSwitchOutcome BASELINE when nothing attempted`() {
        assertEquals(
            RateSwitchOutcome.BASELINE,
            deriveRateSwitchOutcome(rateSwitchPrior = RateSwitchPrior.UNKNOWN, sessionRateDiffersFromScan = false, provisionalAttempted = false, provisionalAccepted = false),
        )
    }

    // ---- UAC1_SWITCHED (Ancient Voice Coda Gate 3) ----

    @Test
    fun `deriveRateSwitchOutcome UAC1_SWITCHED when uac1 rate accepted and differs from scan`() {
        // UAC1 session: provisionalAttempted=false (no UAC2 GET_RANGE probe). The dedicated
        // UAC1 arm catches it before the BASELINE fallthrough.
        assertEquals(
            RateSwitchOutcome.UAC1_SWITCHED,
            deriveRateSwitchOutcome(
                rateSwitchPrior = RateSwitchPrior.UNKNOWN,
                sessionRateDiffersFromScan = true,
                provisionalAttempted = false,
                provisionalAccepted = false,
                uac1AcceptedRateHz = 96000,
            ),
        )
    }

    @Test
    fun `deriveRateSwitchOutcome BASELINE when uac1 accepted rate is zero`() {
        // uac1AcceptedRateHz=0 (no UAC1 switch) → unchanged BASELINE.
        assertEquals(
            RateSwitchOutcome.BASELINE,
            deriveRateSwitchOutcome(
                rateSwitchPrior = RateSwitchPrior.UNKNOWN,
                sessionRateDiffersFromScan = true,
                provisionalAttempted = false,
                provisionalAccepted = false,
                uac1AcceptedRateHz = 0,
            ),
        )
    }

    @Test
    fun `deriveRateSwitchOutcome BASELINE when uac1 rate accepted but same as scan`() {
        // A UAC1 accepted rate that equals scan (no actual switch) does not promote to UAC1_SWITCHED.
        assertEquals(
            RateSwitchOutcome.BASELINE,
            deriveRateSwitchOutcome(
                rateSwitchPrior = RateSwitchPrior.UNKNOWN,
                sessionRateDiffersFromScan = false,
                provisionalAttempted = false,
                provisionalAccepted = false,
                uac1AcceptedRateHz = 48000,
            ),
        )
    }
}
