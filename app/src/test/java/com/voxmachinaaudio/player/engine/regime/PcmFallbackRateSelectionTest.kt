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
import com.voxmachinaaudio.player.audio.dsd.DsdRate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * `selectPcmFallbackRateHz` — session output-rate selection for DSD→PCM fallback.
 *
 * **Contract history:**
 *  - **Rite of Clemency (original):** picked the highest byte-aligned
 *    44.1 kHz-family rate the DAC advertised. Return value was simultaneously
 *    the decimator target rate AND the session transport rate (they were
 *    always equal under RoC). Returned null when the DAC didn't advertise
 *    any byte-aligned 44.1 kHz-family rate (e.g. 48 kHz-family-dominant DACs),
 *    triggering `DSD_NO_FALLBACK_RATE` rejection.
 *  - **Sovereign Reach (current):** returns the session's **output rate only**
 *    — the rate that becomes `ctx.spec.sampleRateHz`. Decimator configuration
 *    moved to the sibling `selectDsdIntermediateRateHz` helper. Selection
 *    rule:
 *     1. If the DAC natively advertises the decimator's intermediate rate,
 *        return the intermediate directly (short-circuit). Admission sees
 *        matching source/spec rates and skips Iron Furnace — pure RoC
 *        behavior for 44.1 kHz-family-complete DACs like TC44Grip.
 *     2. Otherwise return `advertisedRates.max()` — the DAC's highest
 *        advertised rate across all families. Admission sees the mismatch
 *        and `TransformationFactory.applyIfNeeded` inserts Iron Furnace at
 *        session assembly, bridging the intermediate → output gap.
 *     3. Returns null **only** when the DAC advertises no PCM rates at all.
 *        DSD_NO_FALLBACK_RATE is now much rarer: SR accepts any DAC that
 *        advertises at least one PCM rate.
 *
 * This test suite locks both the preserved-RoC cases (short-circuit path)
 * and the new SR cases (cross-family engagement). Tests that previously
 * asserted `null` for "no 44.1 kHz-family rate advertised" are now
 * positive assertions about the SR output rate — that case is the whole
 * point of Sovereign Reach.
 */
class PcmFallbackRateSelectionTest {

    /** Helper: build a DescriptorProfile with a specific advertised rate set. */
    private fun profile(rates: Set<Int>): DescriptorProfile = DescriptorProfile(
        interfaceNumber = 1, alternateSetting = 1, endpointAddress = 0x01,
        feedbackEndpointAddress = 0x81, syncType = SyncType.ASYNCHRONOUS,
        channelCount = 2, subslotSize = 3, bitResolution = 24,
        maxPacketSize = 1024, sampleRates = rates,
    )

    // ---- DSD64 — capped at 352.8kHz by byte-step constraint ----

    @Test
    fun `DSD64 + DAC advertising 705_6k caps at 352_8k (byte-step)`() {
        // DSD64 → 705.6k = ratio 4 (fails byte-step). Highest valid is 352.8k = ratio 8.
        val dac = listOf(profile(setOf(44_100, 88_200, 176_400, 352_800, 705_600)))
        assertEquals(352_800, selectPcmFallbackRateHz(DsdRate.DSD64, dac))
    }

    @Test
    fun `DSD64 + 48k-family-only DAC -- SR returns DAC max (192k) via cross-family`() {
        // 48 kHz family only — intermediate 352.8 kHz not advertised.
        // Short-circuit fails → return advertisedRates.max() = 192_000.
        // Under RoC this returned null (no 44.1k-family rate); under SR the
        // cheap 48k-family-dominant DAC now plays DSD via the two-stage
        // path: decimator at 352.8 kHz intermediate → Iron Furnace → 192 kHz DAC.
        val dac = listOf(profile(setOf(48_000, 96_000, 192_000)))
        assertEquals(192_000, selectPcmFallbackRateHz(DsdRate.DSD64, dac))
    }

    @Test
    fun `DSD64 + DAC with 88_2k AND 96k -- SR returns 96k (cross-family max)`() {
        // DAC advertises 88.2 kHz but NOT the DSD64 intermediate (352.8 kHz).
        // Short-circuit fails. advertisedRates.max() = 96_000. Under RoC this
        // returned 88_200 (highest advertised 44.1 kHz-family rate); under SR
        // the 96 kHz output is preferred because IF can cross families and
        // 96 > 88.2.
        val dac = listOf(profile(setOf(48_000, 88_200, 96_000)))
        assertEquals(96_000, selectPcmFallbackRateHz(DsdRate.DSD64, dac))
    }

    @Test
    fun `DSD64 + DAC advertising only 44_1k -- returns 44_1k safety floor`() {
        // Intermediate 352.8 kHz not advertised. advertisedRates.max() = 44_100.
        // Same answer as under RoC — this edge case is unchanged.
        val dac = listOf(profile(setOf(44_100)))
        assertEquals(44_100, selectPcmFallbackRateHz(DsdRate.DSD64, dac))
    }

    @Test
    fun `DSD64 + DAC missing 352_8k but having 176_4k and 705_6k -- SR returns 705_6k (max)`() {
        // DAC advertises [44.1, 88.2, 176.4, 705.6] — intermediate 352.8 kHz
        // NOT in the set, so short-circuit fails. advertisedRates.max() = 705_600.
        // Under RoC this returned 176_400 (next-highest 44.1k-family rate that
        // satisfied byte-step); under SR the max across families wins and IF
        // handles the 352.8 → 705.6 upsample at the session layer.
        val dac = listOf(profile(setOf(44_100, 88_200, 176_400, 705_600)))
        assertEquals(705_600, selectPcmFallbackRateHz(DsdRate.DSD64, dac))
    }

    // ---- DSD128 — can hit 705.6k (ratio 8) ----

    @Test
    fun `DSD128 + DAC advertising 705_6k -- selects 705_6k`() {
        // DSD128 → 705.6k = ratio 8 (valid byte-step)
        val dac = listOf(profile(setOf(44_100, 88_200, 176_400, 352_800, 705_600)))
        assertEquals(705_600, selectPcmFallbackRateHz(DsdRate.DSD128, dac))
    }

    @Test
    fun `DSD128 + DAC capped at 352_8k -- selects 352_8k`() {
        val dac = listOf(profile(setOf(44_100, 88_200, 176_400, 352_800)))
        assertEquals(352_800, selectPcmFallbackRateHz(DsdRate.DSD128, dac))
    }

    // ---- DSD256 — all candidates valid ----

    @Test
    fun `DSD256 + DAC advertising 705_6k -- selects 705_6k`() {
        val dac = listOf(profile(setOf(44_100, 88_200, 176_400, 352_800, 705_600)))
        assertEquals(705_600, selectPcmFallbackRateHz(DsdRate.DSD256, dac))
    }

    @Test
    fun `DSD256 + 48k-family-only DAC -- SR returns DAC max (192k) via cross-family`() {
        // Intermediate DSD256 = 705.6 kHz, not in advertised set.
        // advertisedRates.max() = 192_000. Under RoC this returned null;
        // under SR DSD256 plays via decimate-to-705.6 → IF → 192 kHz.
        val dac = listOf(profile(setOf(48_000, 96_000, 192_000)))
        assertEquals(192_000, selectPcmFallbackRateHz(DsdRate.DSD256, dac))
    }

    /**
     * TA1: Runs the fallback selector for DSD64 and DSD256 against a 48/96/192 kHz
     * DAC; both choose 192 kHz while their byte-aligned intermediates differ.
     * TA2: Pins a DAC cohort where gapless DSD changes require a new playback ratio.
     * TA3: G1-D I-D1; matching transport output does not imply matching source rates.
     */
    @Test
    fun `48k family fallback collides DSD64 and DSD256 while their intermediate rates remain distinct`() {
        // The transport regime is deliberately shared at 192 kHz, but the decimator
        // outputs are not: G1-D must retarget the session resampler at the drain swap.
        val dac = listOf(profile(setOf(48_000, 96_000, 192_000)))
        assertEquals(192_000, selectPcmFallbackRateHz(DsdRate.DSD64, dac))
        assertEquals(192_000, selectPcmFallbackRateHz(DsdRate.DSD256, dac))
        assertEquals(352_800, DsdRate.DSD64.bitRateHz / 8)
        assertEquals(705_600, DsdRate.DSD256.bitRateHz / 16)
    }

    // ---- DSD512 / DSD1024 / DSD2048 — sanity ----

    @Test
    fun `DSD512 + DAC advertising 705_6k -- selects 705_6k`() {
        val dac = listOf(profile(setOf(44_100, 88_200, 176_400, 352_800, 705_600)))
        assertEquals(705_600, selectPcmFallbackRateHz(DsdRate.DSD512, dac))
    }

    @Test
    fun `DSD1024 + DAC advertising 705_6k -- selects 705_6k`() {
        val dac = listOf(profile(setOf(44_100, 88_200, 176_400, 352_800, 705_600)))
        assertEquals(705_600, selectPcmFallbackRateHz(DsdRate.DSD1024, dac))
    }

    @Test
    fun `DSD2048 + DAC advertising 705_6k -- selects 705_6k`() {
        val dac = listOf(profile(setOf(44_100, 88_200, 176_400, 352_800, 705_600)))
        assertEquals(705_600, selectPcmFallbackRateHz(DsdRate.DSD2048, dac))
    }

    // ---- Multi-profile union ----

    @Test
    fun `Multi-profile union -- highest rate from union of all profiles`() {
        // Profile 1 advertises only 44.1k. Profile 2 advertises 705.6k.
        // The union should let 705.6k be selected for DSD128.
        val dac = listOf(
            profile(setOf(44_100)),
            profile(setOf(176_400, 352_800, 705_600)),
        )
        assertEquals(705_600, selectPcmFallbackRateHz(DsdRate.DSD128, dac))
    }

    @Test
    fun `Multi-profile 48k-family-only union -- SR returns 192k via cross-family`() {
        // Union = [48_000, 96_000, 192_000]. Intermediate DSD64 = 352.8 kHz,
        // not in union. advertisedRates.max() = 192_000. Under RoC this
        // returned null (no 44.1k-family rate in the union); under SR the
        // cross-family max wins.
        val dac = listOf(
            profile(setOf(48_000)),
            profile(setOf(96_000, 192_000)),
        )
        assertEquals(192_000, selectPcmFallbackRateHz(DsdRate.DSD64, dac))
    }

    // ---- Empty profile list ----

    @Test
    fun `Empty profile list -- returns null`() {
        assertNull(selectPcmFallbackRateHz(DsdRate.DSD64, emptyList()))
    }

    // ---- Sparse rate sets ----

    @Test
    fun `Sparse advertised set with only 88_2k and 176_4k -- selects 176_4k for DSD64`() {
        val dac = listOf(profile(setOf(88_200, 176_400)))
        assertEquals(176_400, selectPcmFallbackRateHz(DsdRate.DSD64, dac))
    }

    @Test
    fun `Sparse advertised set with only 88_2k -- selects 88_2k`() {
        val dac = listOf(profile(setOf(88_200)))
        assertEquals(88_200, selectPcmFallbackRateHz(DsdRate.DSD64, dac))
    }

    // ---- Sovereign Reach short-circuit regression guards ----

    @Test
    fun `TC44Grip regression -- DSD64 short-circuits to 352_8k, IF skipped`() {
        // TC44Grip advertises the full 44.1 kHz-family lattice plus 48 kHz
        // family rates. Intermediate DSD64 = 352.8 kHz IS in the advertised
        // set, so the short-circuit returns 352.8 kHz directly. Downstream
        // admission sees source.sampleRateHz (352.8k) == spec.sampleRateHz
        // (352.8k) and skips Iron Furnace. Under SR the cheap 48k DAC
        // engages IF; TC44Grip does NOT. This test locks that boundary.
        val tc44Grip = listOf(profile(setOf(
            44_100, 48_000, 88_200, 96_000, 176_400, 192_000,
            352_800, 384_000, 705_600, 768_000,
        )))
        assertEquals(352_800, selectPcmFallbackRateHz(DsdRate.DSD64, tc44Grip))
    }

    @Test
    fun `TC44Grip regression -- DSD128 short-circuits to 705_6k, IF skipped`() {
        // Same TC44Grip lattice. Intermediate DSD128 = 705.6 kHz IS in the
        // advertised set. Short-circuit returns 705.6 kHz. IF skipped.
        val tc44Grip = listOf(profile(setOf(
            44_100, 48_000, 88_200, 96_000, 176_400, 192_000,
            352_800, 384_000, 705_600, 768_000,
        )))
        assertEquals(705_600, selectPcmFallbackRateHz(DsdRate.DSD128, tc44Grip))
    }

    @Test
    fun `TC44Grip regression -- DSD256 short-circuits to 705_6k, IF skipped`() {
        // DSD256 intermediate is also 705.6 kHz (ratio 16). Short-circuit.
        val tc44Grip = listOf(profile(setOf(
            44_100, 48_000, 88_200, 96_000, 176_400, 192_000,
            352_800, 384_000, 705_600, 768_000,
        )))
        assertEquals(705_600, selectPcmFallbackRateHz(DsdRate.DSD256, tc44Grip))
    }

    // ---- Sovereign Reach cross-family engagement ----

    @Test
    fun `SR cross-family -- 384k DAC + DSD128 returns 384k`() {
        // DAC advertises [44.1, 48, 96, 192, 384] — intermediate DSD128 =
        // 705.6 kHz NOT in set. advertisedRates.max() = 384_000. SR engages
        // Iron Furnace to downsample 705.6 → 384 kHz at session assembly.
        val dac = listOf(profile(setOf(44_100, 48_000, 96_000, 192_000, 384_000)))
        assertEquals(384_000, selectPcmFallbackRateHz(DsdRate.DSD128, dac))
    }

    @Test
    fun `SR cross-family -- mixed-family DAC returns max regardless of family`() {
        // DAC advertises both 44.1k-family and 48k-family rates but NOT the
        // DSD128 intermediate (705.6). advertisedRates.max() = 384_000.
        // Proves the selector does not prefer 44.1 kHz family over 48 kHz
        // family — just picks the max.
        val dac = listOf(profile(setOf(44_100, 88_200, 176_400, 48_000, 96_000, 192_000, 384_000)))
        assertEquals(384_000, selectPcmFallbackRateHz(DsdRate.DSD128, dac))
    }

    // ---- Continuous-range completeness (Rite of the Ancient Voice Coda, T1b fallback leg) ----

    /** Helper: continuous-range profile [tLower, tUpper] (bSamFreqType==0). */
    private fun continuousProfile(range: IntRange, discrete: Set<Int> = emptySet()): DescriptorProfile =
        profile(discrete).copy(
            isUac1 = true, endpointSamplingFreqControl = true, continuousRange = range,
        )

    @Test
    fun `continuous range spanning DSD64 intermediate short-circuits to 352_8k`() {
        // Intermediate DSD64 = 352.8 kHz lies within [44100, 705600] though it is in no
        // discrete set. The continuous endpoint serves it directly → short-circuit returns it.
        val dac = listOf(continuousProfile(44_100..705_600))
        assertEquals(352_800, selectPcmFallbackRateHz(DsdRate.DSD64, dac))
    }

    @Test
    fun `continuous range bounds enter the candidate union as the max`() {
        // No discrete rates; intermediate (DSD64 = 352.8k) is NOT in [44100, 192000].
        // The continuous upper bound (192000) must enter the union so max() returns it
        // rather than null.
        val dac = listOf(continuousProfile(44_100..192_000))
        assertEquals(192_000, selectPcmFallbackRateHz(DsdRate.DSD64, dac))
    }
}
