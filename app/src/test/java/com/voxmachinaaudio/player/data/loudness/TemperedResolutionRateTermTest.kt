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

package com.voxmachinaaudio.player.data.loudness

import com.voxmachinaaudio.player.audio.tempered.TemperedConstants
import com.voxmachinaaudio.player.common.FidelityPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Tier 2's bound term with the per-file-rate transfer (G3d round two, the Regent's "B, per file rate"):
 * `T2 = σ·‖h‖₁·(P_A·(1 + ε_inter) + D(rate, corner)·P_full + √2·P_full·R_gate)`, `R_gate` = [TemperedConstants.DIVIDER_GATE_TAIL_L1] (1e-3),
 * `‖h‖₁` = [TemperedConstants.POST_FILTER_L1_SUPREMUM] per corner (1.1500, 1.2876, 1.4048, 1.4942 at 50, 63, 80, 100), `ε_inter` the
 * inter-sample term (0.006, [TemperedConstants.EPSILON_A]), `D` = [TemperedConstants.rateTransferL1] (the pair) or [TemperedConstants.rateTransferL1WorstCase] (session rate unknown).
 *
 * TA1: two cases hand-figured below (44.1 kHz file at a 705.6 kHz session, corner 100; 8 kHz file at 768 kHz, corner 50), where every piece but `D` is a figure worked by hand
 * from the constants and `D` is the pinned table's own (pinned separately by `TemperedRateTransferTest` against the bench's fixture and an
 * independent lower bound); σ = 0 gives 0; the term is linear in `D`; a track whose file rate lies outside the family resolves with tier 2
 * WITHHELD (σ = 0, no synthesis corner), not a crash, while the same row at a family rate keeps tier 2.
 * TA2: the bound the stage applies covers a divider whose envelope moved with the session's rate; a track the rate transfer cannot cover
 * is refused its synthesis, never given a bound that is guessed.
 * TA3: hand figures to 1e-9 (the arithmetic is exact in the constants named).
 */
class TemperedResolutionRateTermTest {
    private val sqrt2 = 1.4142135623730951

    /**
     * Case 1, 44.1 kHz, corner 100 (‖h‖₁ = 1.4942): σ = 2.0, P_A = 0.5, P_full = 0.8.
     *   σ·‖h‖₁                 = 2.0 × 1.4942                   = 2.9884
     *   P_A·(1 + ε_inter)      = 0.5 × 1.006                    = 0.503
     *   √2·P_full·R_gate       = 1.4142136 × 0.8 × 1e-3         = 0.0011313708
     *   D·P_full               = 0.8 × D(44100, 100)
     *   T2 = 2.9884 × (0.503 + 0.0011313708 + 0.8·D) = 2.9884 × 0.5041313708 + 2.39072·D = 1.506545... + 2.39072·D
     * (2.9884 × 0.5041313708: 2.9884 × 0.5 = 1.4942; 2.9884 × 0.0041313708 = 0.012346...; sum 1.506546.)
     */
    @Test
    fun `T2 for a 44_1 kHz file at 705_6 kHz and corner 100 is the hand figure with the pinned rate transfer`() {
        val d = TemperedConstants.rateTransferL1(44_100, 705_600, 100.0)
        val bare = 2.9884 * 0.5041313708
        assertEquals("the non-rate part by hand", 1.506546, bare, 1e-6)
        val expected = bare + 2.9884 * 0.8 * d
        assertEquals(expected, TemperedResolution.synthesisBoundTerm(2.0, 1.4942, 0.5, 0.8, 44_100, 705_600, 100.0), 1e-9)
        assertTrue("D is part of the bound (not dropped): T2 exceeds the figure without it unless D is zero", d == 0.0 || TemperedResolution.synthesisBoundTerm(2.0, 1.4942, 0.5, 0.8, 44_100, 705_600, 100.0) > bare)
    }

    /**
     * Case 2, 8 kHz, corner 50 (‖h‖₁ = 1.1500): σ = 1.5, P_A = 0.25, P_full = 0.9.
     *   σ·‖h‖₁                 = 1.5 × 1.15                     = 1.725
     *   P_A·(1 + ε_inter)      = 0.25 × 1.006                   = 0.2515
     *   √2·P_full·R_gate       = 1.4142136 × 0.9 × 1e-3         = 0.0012727922
     *   D·P_full               = 0.9 × D(8000, 50)
     *   T2 = 1.725 × (0.2515 + 0.0012727922 + 0.9·D) = 1.725 × 0.2527727922 + 1.5525·D = 0.436033 + 1.5525·D
     */
    @Test
    fun `T2 for an 8 kHz file at 768 kHz and corner 50 is the hand figure with the pinned rate transfer`() {
        val d = TemperedConstants.rateTransferL1(8_000, 768_000, 50.0)
        val bare = 1.725 * 0.2527727922
        assertEquals("the non-rate part by hand", 0.436033, bare, 1e-6)
        assertEquals(bare + 1.725 * 0.9 * d, TemperedResolution.synthesisBoundTerm(1.5, 1.15, 0.25, 0.9, 8_000, 768_000, 50.0), 1e-9)
    }

    @Test
    fun `T2 is zero at sigma zero and linear in sigma`() {
        assertEquals(0.0, TemperedResolution.synthesisBoundTerm(0.0, 1.4942, 0.5, 0.8, 48_000, 44_100, 100.0), 0.0)
        val one = TemperedResolution.synthesisBoundTerm(1.0, 1.4942, 0.5, 0.8, 48_000, 44_100, 100.0)
        assertEquals(3.0 * one, TemperedResolution.synthesisBoundTerm(3.0, 1.4942, 0.5, 0.8, 48_000, 44_100, 100.0), 1e-12)
    }

    @Test
    fun `T2 is a non-negative increasing function of the file's peak through the rate term`() {
        val low = TemperedResolution.synthesisBoundTerm(1.0, 1.4942, 0.5, 0.2, 8_000, 768_000, 100.0)
        val high = TemperedResolution.synthesisBoundTerm(1.0, 1.4942, 0.5, 0.9, 8_000, 768_000, 100.0)
        assertTrue(low > 0.0 && high >= low)
    }

    @Test
    fun `a null session rate takes the worst case over the session rates`() {
        val worst = TemperedConstants.rateTransferL1WorstCase(44_100, 100.0)
        val bare = 2.9884 * 0.5041313708
        assertEquals(bare + 2.9884 * 0.8 * worst, TemperedResolution.synthesisBoundTerm(2.0, 1.4942, 0.5, 0.8, 44_100, null, 100.0), 1e-9)
        assertTrue("the worst case covers the pair", worst >= TemperedConstants.rateTransferL1(44_100, 705_600, 100.0))
    }

    @Test
    fun `a same-rate pair adds nothing but the inter-sample and gate terms`() {
        // D = 0 exactly: T2 = 2.9884 × 0.5041313708 by hand (the non-rate part above)
        assertEquals(2.9884 * 0.5041313708, TemperedResolution.synthesisBoundTerm(2.0, 1.4942, 0.5, 0.8, 44_100, 44_100, 100.0), 1e-9)
    }

    // ---- an off-family session rate or file rate: tier 2 withheld, not a crash ----

    private val all = setOf(TemperedTier.LIFT, TemperedTier.SYNTHESIS, TemperedTier.SHAPING)

    private fun row(scanRate: Int?): TemperedRow = TemperedRow(
        fullPeakDbtp = -1.0, lowBandLevelDb = -6.0, lowCornerHz = 100.0, lowPeakDbtp = -7.0, sourceEnvelopePeakDbtp = -12.0,
        shelfLowCross = 0.75, shelfLowPower = 0.625, shelfLoudnessCross = 0.375, shelfLoudnessPower = 0.25,
        emptyBand40Db = -10.0, emptyBand50Db = 0.0, emptyBand63Db = 2.0, emptyBand80Db = -3.0,
        synthBand40Db = 0.0, synthBand50Db = 0.0, synthBand63Db = 0.0, synthBand80Db = 0.0,
        shapingPeakDbtp = 3.0, bandReferenceDb = -20.0,
        shapingLoudnessCross = 0.02, shapingShelfLoudnessCross = 0.01, shapingLoudnessPower = 0.005,
        scanSampleRateHz = scanRate, upperPeakDbtp = -12.0,
    )

    private fun resolve(r: TemperedRow, session: Int?) =
        TemperedResolution.resolve(r, 10, FidelityPolicy.SOURCE_MATCHING, all, session)

    @Test
    fun `an off-family session rate withholds tier 2 and keeps tiers 1 and 3`() {
        // Synthesis without the shelf (a = 0, so the profile is not already filled by the lift): σ > 0 at a family session rate.
        val synthTiers = setOf(TemperedTier.SYNTHESIS, TemperedTier.SHAPING)
        val control = TemperedResolution.resolve(row(44_100), 10, FidelityPolicy.SOURCE_MATCHING, synthTiers, 705_600) as TemperedResolution.Tempered
        assertNotNull("control: at a family session rate tier 2 acts", control.synthesisCornerHz)
        assertTrue("control: σ > 0", control.sigma > 0.0)
        for (session in intArrayOf(44_000, 7_999, 768_001, 50_000)) {
            val synthOnly = TemperedResolution.resolve(row(44_100), 10, FidelityPolicy.SOURCE_MATCHING, synthTiers, session) as TemperedResolution.Tempered
            assertNull("session $session: no synthesis corner", synthOnly.synthesisCornerHz)
            assertEquals("session $session: σ = 0", 0.0, synthOnly.sigma, 0.0)
            assertTrue("session $session: the shaping still acts", synthOnly.shapingGain > 0.0)
            val res = resolve(row(44_100), session) as TemperedResolution.Tempered
            assertTrue("session $session: the shelf still lifts", res.shelfGain > 0.0)
            assertTrue("session $session: the shaping still acts", res.shapingGain > 0.0)
            assertEquals("session $session: σ = 0 with every tier", 0.0, res.sigma, 0.0)
            assertTrue("session $session: the bound is finite", res.boundLinear.isFinite() && res.headroomLinear in 0.0..1.0)
        }
    }

    @Test
    fun `an off-family file rate withholds tier 2, and a null session rate resolves at the worst case`() {
        val synthTiers = setOf(TemperedTier.SYNTHESIS, TemperedTier.SHAPING)
        fun r(row: TemperedRow, session: Int?) = TemperedResolution.resolve(row, 10, FidelityPolicy.SOURCE_MATCHING, synthTiers, session) as TemperedResolution.Tempered
        val res = r(row(44_000), 48_000)
        assertNull(res.synthesisCornerHz)
        assertEquals(0.0, res.sigma, 0.0)
        val worst = r(row(44_100), null)
        val pair = r(row(44_100), 705_600)
        assertTrue("synthesis acts: σ ${pair.sigma}", pair.sigma > 0.0)
        assertTrue("null session = worst case: the bound is at least any pair's", worst.boundLinear >= pair.boundLinear)
        val same = r(row(44_100), 44_100)
        assertTrue("the same-rate session's bound is the smallest: ${same.boundLinear} <= ${pair.boundLinear}", same.boundLinear <= pair.boundLinear)
        assertEquals("σ is the same whatever the rate (D enters B only)", same.sigma, pair.sigma, 1e-15)
    }

    @Test
    fun `a row with no scan rate at an admissible corner is not measured`() {
        assertEquals(IdentityReason.NOT_MEASURED, (resolve(row(null), 48_000) as TemperedResolution.Identity).reason)
    }
}
