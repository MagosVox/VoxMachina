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

import com.voxmachinaaudio.player.audio.assay.AssayCascade
import com.voxmachinaaudio.player.audio.assay.ButterworthDesign
import com.voxmachinaaudio.player.audio.assay.LoudnessAccumulator
import com.voxmachinaaudio.player.audio.assay.responseAt
import com.voxmachinaaudio.player.audio.tempered.TemperedConstants
import com.voxmachinaaudio.player.common.FidelityPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * The Basshead's Benediction's resolver (execution doc §5.3a, §5.4-0, §5.4-1, §5.1; G3a, G3b): the notch law, tier 1
 * solved exactly per track, tier 2's σ solved per track, tier 3's `k` from the Regent's cost law, the bound with
 * every enabled tier's term, and the net level exact for all three tiers.
 *
 * TA1: every identity reason, in precedence order (a row without `P_shape`, or one without the shaping's K products,
 * is unmeasured; a track at or above the notch's target is AT_OR_ABOVE_TARGET, whatever the tier mask); the notch law (notch n
 * lands a track below it on `FULL_TARGET_DB − (10 − n)` dB exactly, lift only, and the fitted T is gone); tier 1 against
 * figures worked by hand from the closed form at notch 10 (row `P_full` −1 dBTP, `P_low` −7 dBTP, `B_t` −6 dB,
 * c 0.75, d 0.625, c_K 0.375, d_K 0.25: `B_t` asked to move +7.7527 dB, a 1.862111, lift +9.13373 dB,
 * B 1.723025, `H_t` 0.517259, net −0.58907 dB) and a lift at notch 4 from `B_t` −9 (a 0.9493); the +12 dB bound
 * with the shortfall stated, and `a` never negative (the Regent, 2026-11-13: "Lift only, untouched"); σ against hand figures with the shelf withheld (a = 0, so the band gains are
 * 1), the band-at-target identity (`|1 + a·LP1|²·E_b + σ²·S_b = M_b` on the binding band, ≤ on the rest), σ = 0
 * when a band already sits at its profile and when tier 2 is inadmissible, the shelf's own filling of a band, the
 * profile sliding with the notch; the bound takes T2 only with SYNTHESIS enabled, with the per-corner supremum
 * `‖h‖₁` as its one source; tier 3's `k` costs exactly `C(n) = 3.0·n/10` dB of the file's own peak in `B` at every
 * notch (hand figures at notches 10 and 1), is 0 below the no-low-band floor, and T3 = `k·(P_shape + Δd·P_low)`
 * (the settle window's margin, hand-figured) enters `B` only with SHAPING enabled; a `P_A` that is not a finite
 * positive peak withholds synthesis rather than building the bound on it; the net level is `10·log10(1 + 2a·c_K + a²·d_K + 2k·xs + 2ak·ls + k²·ss + σ²·T2K) + 20·log10 H_t`
 * with `T2K` the K-weighted synthesis energy from the stored reference and the accumulator's own K design at the band
 * centres (rate-free to under 1e-3 dB across the family rates); `B·H_t` ≤ `P_full` everywhere; the shelf's
 * power gain is the analytic first-order response (DC `(1 + a)²`, the corner, the production bilinear `LP1` within
 * its 48 kHz warp); and the law against the production meter itself, on a signal the scan measures and the shelf
 * then processes.
 * TA2: a track the stage may not touch plays untouched; each notch is one low-band balance every track is solved
 * to, exactly, from its own ratios; the bound the stage will apply never sits above the file's own peak.
 * TA3: exact identity reasons; hand figures within 1e-5 (the hand-worked digits); the σ identities to 1e-12; the
 * peak bound exact to 1e-12; the meter check within 0.01 dB (the meter's gate may keep a different block set on the
 * processed signal).
 */
class TemperedResolutionTest {

    private val lift = setOf(TemperedTier.LIFT)
    private val all = setOf(TemperedTier.LIFT, TemperedTier.SYNTHESIS, TemperedTier.SHAPING)

    /** The settle window's margin term in `B` on the standard row (`P_low` −7 dBTP): `k·Δd·P_low`. */
    private fun margin(k: Double) = k * TemperedConstants.SHAPING_SETTLE_RESIDUAL_D_DB * lin20(-7.0)

    private fun row(
        bt: Double? = -6.0,
        corner: Double? = 63.0,
        pLow: Double? = -7.0,
        pFull: Double = -1.0,
        pBand: Double? = -12.0, // P_A, dB (the row's sourceEnvelopePeakDbtp)
        shelf: DoubleArray? = doubleArrayOf(0.75, 0.625, 0.375, 0.25),
        empty: Array<Double?> = arrayOf(-10.0, 0.0, 2.0, -3.0),
        synth: Array<Double?> = arrayOf(0.0, 0.0, 0.0, 0.0),
        pShape: Double? = 3.0,
        reference: Double? = -20.0,
        shapingK: DoubleArray? = doubleArrayOf(0.02, 0.01, 0.005),
        scanRate: Int? = 44_100,
        pHigh: Double? = -12.0, // P_high, dB (the row's upperPeakDbtp; nothing reads it but the NOT_MEASURED predicate, Coda G1)
    ) = TemperedRow(
        fullPeakDbtp = pFull, lowBandLevelDb = bt, lowCornerHz = corner, lowPeakDbtp = pLow, sourceEnvelopePeakDbtp = pBand,
        shelfLowCross = shelf?.get(0), shelfLowPower = shelf?.get(1),
        shelfLoudnessCross = shelf?.get(2), shelfLoudnessPower = shelf?.get(3),
        emptyBand40Db = empty[0], emptyBand50Db = empty[1], emptyBand63Db = empty[2], emptyBand80Db = empty[3],
        synthBand40Db = synth[0], synthBand50Db = synth[1], synthBand63Db = synth[2], synthBand80Db = synth[3],
        shapingPeakDbtp = pShape,
        bandReferenceDb = reference,
        shapingLoudnessCross = shapingK?.get(0), shapingShelfLoudnessCross = shapingK?.get(1), shapingLoudnessPower = shapingK?.get(2),
        scanSampleRateHz = scanRate,
        upperPeakDbtp = pHigh,
    )

    private fun resolve(
        r: TemperedRow?,
        notch: Int = 10,
        policy: FidelityPolicy = FidelityPolicy.SOURCE_MATCHING,
        tiers: Set<TemperedTier> = lift,
    ) = TemperedResolution.resolve(r, notch, policy, tiers)

    private fun reasonOf(res: TemperedResolution) = (res as TemperedResolution.Identity).reason

    private fun tempered(res: TemperedResolution) = res as TemperedResolution.Tempered

    /** `B_t` after the shelf, against the dry file's fixed reference. */
    private fun btAfter(bt: Double, a: Double, c: Double = 0.75, d: Double = 0.625) = bt + 10 * log10(1 + 2 * a * c + a * a * d)

    private fun lin10(db: Double) = 10.0.pow(db / 10.0)
    private fun lin20(db: Double) = 10.0.pow(db / 20.0)

    @Test
    fun `identity reasons, in precedence order`() {
        assertEquals(IdentityReason.POLICY_REFUSES, reasonOf(resolve(null, policy = FidelityPolicy.BIT_PERFECT)))
        assertEquals(IdentityReason.POLICY_REFUSES, reasonOf(resolve(row(), policy = FidelityPolicy.MODULATED_DSD)))
        assertEquals(IdentityReason.SLIDER_AT_ZERO, reasonOf(resolve(row(), notch = 0)))
        assertEquals(IdentityReason.NO_TIER_ENABLED, reasonOf(resolve(row(), tiers = emptySet())))
        assertEquals(IdentityReason.NOT_MEASURED, reasonOf(resolve(null)))
        assertEquals(IdentityReason.NOT_MEASURED, reasonOf(resolve(row(pLow = null))))
        assertEquals("a row measured before P_shape joined v41 is unmeasured", IdentityReason.NOT_MEASURED, reasonOf(resolve(row(pShape = null))))
        assertEquals("a row measured before the shaping's K products joined v41 is unmeasured", IdentityReason.NOT_MEASURED, reasonOf(resolve(row(shapingK = null))))
        assertEquals("a row at an admissible corner with no P_A (measured before G3d's divider) is unmeasured", IdentityReason.NOT_MEASURED, reasonOf(resolve(row(pBand = null))))
        assertEquals(IdentityReason.NO_LOW_BAND, reasonOf(resolve(row(bt = null, corner = null))))
        assertEquals(IdentityReason.NO_LOW_BAND, reasonOf(resolve(row(pLow = -90.5))))
        assertEquals(IdentityReason.NOT_MEASURED, reasonOf(resolve(row(shelf = null))))
        assertEquals(IdentityReason.NO_LOW_BAND, reasonOf(resolve(row(shelf = doubleArrayOf(0.0, 0.0, 0.375, 0.25)))))
        for (bad in listOf(-1, 11)) {
            try {
                resolve(row(), notch = bad)
                throw AssertionError("notch $bad must be refused")
            } catch (e: IllegalArgumentException) {
                // the notch is an Int 0 … 10
            }
        }
    }

    @Test
    fun `the notch law lands a track below the target on it, and leaves one at or above it untouched`() {
        assertEquals(1.7527, TemperedConstants.notchTargetDb(10), 0.0)
        assertEquals(-7.2473, TemperedConstants.notchTargetDb(1), 1e-12)
        for (n in 1..TemperedConstants.NOTCHES) {
            val target = TemperedConstants.FULL_TARGET_DB - (10 - n) * 1.0
            assertEquals(target, TemperedConstants.notchTargetDb(n), 1e-12)
            for (delta in listOf(-4.0, -1e-6)) { // below every notch's target: lifts the +12 dB shelf can make
                val bt = target + delta
                val t = tempered(resolve(row(bt = bt), notch = n))
                assertTrue("notch $n from B_t $bt reaches", t.reachesTarget)
                assertEquals("notch $n lands from B_t $bt", target, btAfter(bt, t.shelfGain), 1e-12)
                assertTrue("a lift toward the target", t.shelfGain > 0.0)
            }
            for (delta in listOf(0.0, 3.0)) { // at and above: untouched
                assertEquals(IdentityReason.AT_OR_ABOVE_TARGET, reasonOf(resolve(row(bt = target + delta), notch = n)))
            }
        }
        // Monotone: a higher notch lifts more.
        val gains = (1..10).map { tempered(resolve(row(bt = -20.0), notch = it)).shelfGain }
        assertEquals(gains, gains.sorted())
    }

    @Test
    fun `a track far below any library is lifted, one far above it plays untouched`() {
        for (bt in listOf(-60.0, -30.0)) assertTrue(resolve(row(bt = bt)) is TemperedResolution.Tempered)
        for (bt in listOf(15.0, 30.0)) assertEquals(IdentityReason.AT_OR_ABOVE_TARGET, reasonOf(resolve(row(bt = bt))))
    }

    /** The Regent, 2026-11-13: "Lift only, untouched". At or above the target: identity, every tier mask, every notch. */
    @Test
    fun `a non-finite scalar resolves to NO_LOW_BAND and never throws`() {
        val bad = listOf(Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY)
        for (v in bad) {
            assertEquals("B_t $v", IdentityReason.NO_LOW_BAND, reasonOf(resolve(row(bt = v), tiers = all)))
            assertEquals("c $v", IdentityReason.NO_LOW_BAND, reasonOf(resolve(row(shelf = doubleArrayOf(v, 0.625, 0.375, 0.25)), tiers = all)))
            assertEquals("d $v", IdentityReason.NO_LOW_BAND, reasonOf(resolve(row(shelf = doubleArrayOf(0.75, v, 0.375, 0.25)), tiers = all)))
            assertEquals("c_K $v", IdentityReason.NO_LOW_BAND, reasonOf(resolve(row(shelf = doubleArrayOf(0.75, 0.625, v, 0.25)))))
            assertEquals("d_K $v", IdentityReason.NO_LOW_BAND, reasonOf(resolve(row(shelf = doubleArrayOf(0.75, 0.625, 0.375, v)))))
        }
    }

    @Test
    fun `a track at or above the target resolves to AT_OR_ABOVE_TARGET under every tier mask`() {
        val masks = listOf(lift, setOf(TemperedTier.SYNTHESIS), setOf(TemperedTier.SHAPING), setOf(TemperedTier.SYNTHESIS, TemperedTier.SHAPING), all)
        for (n in 1..TemperedConstants.NOTCHES) {
            val target = TemperedConstants.notchTargetDb(n)
            for (bt in listOf(target, target + 1e-9, target + 0.5, target + 6.0)) {
                for (mask in masks) {
                    assertEquals("notch $n B_t $bt $mask", IdentityReason.AT_OR_ABOVE_TARGET, reasonOf(resolve(row(bt = bt, corner = 100.0), notch = n, tiers = mask)))
                }
            }
        }
        // Precedence: the earlier reasons still win, and a track below the target under SYNTHESIS/SHAPING only still runs.
        assertEquals(IdentityReason.NO_LOW_BAND, reasonOf(resolve(row(bt = 20.0, pLow = -90.5))))
        assertEquals(IdentityReason.SLIDER_AT_ZERO, reasonOf(resolve(row(bt = 20.0), notch = 0)))
        assertTrue(resolve(row(bt = -6.0, corner = 100.0), tiers = setOf(TemperedTier.SYNTHESIS, TemperedTier.SHAPING)) is TemperedResolution.Tempered)
    }

    /**
     * With `c < 0` the old nearest-0 rule always picked the NEGATIVE root (|(−c − √disc)/d| < (−c + √disc)/d exactly
     * when c < 0), a cut. Row c = −0.3, d = 0.625, B_t −2 at notch 10 asks +3.7527 dB, R = 2.3727, disc =
     * 0.09 + 0.625 × 1.3727 = 0.94794, root 0.97363, a = (0.3 + 0.97363)/0.625 = 2.03781; the old rule's root,
     * (0.3 − 0.97363)/0.625 = −1.0778, was past the bound and clamped to a −12 dB cut. Now a lift that lands.
     */
    @Test
    fun `with c negative the lift is the non-negative root and lands`() {
        val shelf = doubleArrayOf(-0.3, 0.625, 0.375, 0.25)
        val t = tempered(resolve(row(bt = -2.0, shelf = shelf)))
        assertEquals(2.03781, t.shelfGain, 1e-4)
        assertTrue(t.reachesTarget)
        assertEquals(TemperedConstants.notchTargetDb(10), btAfter(-2.0, t.shelfGain, c = -0.3), 1e-9)
        // c < 0 with a tiny d (roots +1000 and −0.122 for a 0.5 dB ask): the old rule took −0.122, a cut. Now the
        // positive root, capped at the bound, short of target.
        for (n in 1..TemperedConstants.NOTCHES) {
            val bt = TemperedConstants.notchTargetDb(n) - 0.5
            val tiny = tempered(resolve(row(bt = bt, shelf = doubleArrayOf(-0.5, 0.001, 0.375, 0.25)), notch = n))
            assertTrue("notch $n: a = ${tiny.shelfGain} is a lift, never the old negative root", tiny.shelfGain >= 0.0)
            assertFalse("the 12 dB bound binds on this ask", tiny.reachesTarget)
            assertEquals(TemperedConstants.SHELF_BOUND_DB, tiny.liftDb, 1e-9)
        }
    }

    @Test
    fun `tier 1 at notch 10 matches the hand-worked figures and a lift at notch 4 too`() {
        val t = tempered(resolve(row()))
        assertEquals(1.862111, t.shelfGain, 1e-5)
        assertEquals(9.13373, t.liftDb, 1e-5)
        assertEquals(1.723025, t.boundLinear, 1e-5)
        assertEquals(0.517259, t.headroomLinear, 1e-5)
        assertEquals(-0.58907, t.netLevelDb, 1e-5)
        assertTrue(t.reachesTarget)
        assertEquals(0.0, t.sigma, 0.0)
        assertEquals(0.0, t.shapingGain, 0.0)
        assertEquals(TemperedConstants.notchTargetDb(10), btAfter(-6.0, t.shelfGain), 1e-12)
        assertEquals(lift, t.tiers)

        // Notch 4 (target −4.2473) from B_t −9: asks +4.7527 dB, R = 2.98725, disc = 0.5625 + 0.625 × 1.98725 = 1.80453,
        // root 1.34333, a = (−0.75 + 1.34333)/0.625 = 0.94932 (the closed form by hand; the test's own quadratic
        // below is the cross-check). This replaces the old cut case (B_t +1.5 at notch 4, a −0.684267): the stage no
        // longer cuts, and that track now resolves to AT_OR_ABOVE_TARGET (see the at-or-above test).
        val lifted = tempered(resolve(row(bt = -9.0), notch = 4))
        val r = lin10(TemperedConstants.notchTargetDb(4) + 9.0)
        assertEquals((-0.75 + sqrt(0.5625 + 0.625 * (r - 1.0))) / 0.625, lifted.shelfGain, 1e-12)
        assertEquals(0.949321, lifted.shelfGain, 1e-4)
        assertEquals(20 * log10(1 + lifted.shelfGain), lifted.liftDb, 1e-12)
        assertTrue(lifted.liftDb > 0.0 && lifted.headroomLinear in 0.0..1.0)
        assertTrue(lifted.reachesTarget)
        assertEquals(-4.2473, btAfter(-9.0, lifted.shelfGain), 1e-12)
        assertEquals(IdentityReason.AT_OR_ABOVE_TARGET, reasonOf(resolve(row(bt = 1.5), notch = 4)))
    }

    @Test
    fun `the shelf stops at its +12 dB bound and says it fell short, and never cuts`() {
        val aMax = 10.0.pow(TemperedConstants.SHELF_BOUND_DB / 20.0) - 1.0
        val up = tempered(resolve(row(bt = -40.0)))
        assertEquals(TemperedConstants.SHELF_BOUND_DB, up.liftDb, 1e-9)
        assertEquals(aMax, up.shelfGain, 1e-12)
        assertFalse(up.reachesTarget)
        // A track needing more than the bound is capped at A_MAX at every notch, short of target.
        for (n in 1..TemperedConstants.NOTCHES) {
            val far = tempered(resolve(row(bt = TemperedConstants.notchTargetDb(n) - 40.0), notch = n))
            assertEquals(aMax, far.shelfGain, 1e-12)
            assertFalse(far.reachesTarget)
        }
        // A track far above the target is untouched (identity), not cut to the bound (the old test's B_t +20 at notch 1).
        assertEquals(IdentityReason.AT_OR_ABOVE_TARGET, reasonOf(resolve(row(bt = 20.0), notch = 1)))
    }

    @Test
    fun `the shelf gain is never negative over a sweep of notches and B_t, whatever the sign of c`() {
        for (c in listOf(-0.9, -0.3, 0.0, 0.3, 0.75, 1.5)) {
            for (n in 1..TemperedConstants.NOTCHES) {
                for (i in 0..160) {
                    val bt = -60.0 + i * 0.5
                    for (mask in listOf(lift, all)) {
                        val res = resolve(row(bt = bt, shelf = doubleArrayOf(c, 0.625, 0.375, 0.25), corner = 100.0), notch = n, tiers = mask)
                        if (bt >= TemperedConstants.notchTargetDb(n)) {
                            assertEquals(IdentityReason.AT_OR_ABOVE_TARGET, reasonOf(res))
                        } else {
                            val t = tempered(res)
                            assertTrue("c $c notch $n B_t $bt: a = ${t.shelfGain}", t.shelfGain >= 0.0 && t.liftDb >= 0.0)
                            if (mask == lift && t.reachesTarget) assertEquals(TemperedConstants.notchTargetDb(n), btAfter(bt, t.shelfGain, c = c), 1e-9)
                        }
                    }
                }
            }
        }
    }

    /**
     * σ with the shelf withheld (a = 0, every band gain exactly 1), corner 100, notch 10 (the full profile):
     * E = (−10, 0, 2, −3) dB and S = 0 dB in every band, so σ_b = √(M_b − E_b) in linear energy:
     * 40: √(1.65387 − 0.1) = 1.24655; 50: √(5.78758 − 1) = 2.18805; 63: √(3.23893 − 1.58489) = 1.28610;
     * 80: √(1.69512 − 0.50119) = 1.09268. The smallest, 80 Hz, binds.
     */
    @Test
    fun `sigma is solved per track onto the profile, the binding band landing exactly on it`() {
        val r = row(corner = 100.0)
        val t = tempered(resolve(r, tiers = setOf(TemperedTier.SYNTHESIS)))
        assertEquals(0.0, t.shelfGain, 0.0)
        assertTrue(t.reachesTarget)
        val expected = sqrt(lin10(2.292) - lin10(-3.0))
        assertEquals(1.09268, expected, 1e-5)
        assertEquals(expected, t.sigma, 1e-12)
        // The identity on every band: E_b + σ²·S_b ≤ M_b, with equality on the binding band.
        val e = doubleArrayOf(-10.0, 0.0, 2.0, -3.0)
        for (i in 0..3) {
            val after = lin10(e[i]) + t.sigma * t.sigma * lin10(0.0)
            val m = lin10(TemperedConstants.SYNTHESIS_PROFILE_DB[i])
            assertTrue("band ${TemperedConstants.SYNTHESIS_BANDS_HZ[i]} not above its profile", after <= m + 1e-12)
            if (i == 3) assertEquals("the binding band lands on the profile", m, after, 1e-12)
        }
        // T2 enters B: σ·‖h‖₁·(P_A·(1 + ε_A) + √2·P_full·R(gate)) (G3d, cure A) with the per-corner supremum for corner 100, the
        // one source of ‖h‖₁, the rate term ε_A = 0.006 and the divider gate's residual (G3b, "Gate the divider briefly"; the
        // √2 is the two fronts' errors arriving together). By hand: σ·‖h‖₁ = 1.09268 × 1.4942 = 1.632682; P_A 0.251189 × 1.006 =
        // 0.252696; the gate margin √2 × 0.891251 × 1e-3 = 0.001260; their sum 0.253956; × 1.632682 = 0.414630; B = 0.891251 +
        // 0.414630 = 1.305881 (tier 2 alone). The two margins are 1.632682 × (0.251189 × 0.006 + 0.001260) = 0.004519 of it,
        // 0.0301 dB over the bare σ·‖h‖₁·P_A bound of 1.301362. G3d round two adds D·P_full with the row's scan rate 44.1 kHz and no
        // session rate (the worst case over session rates, corner 100: the fixture's row maximum 0.0157): 0.0157 × 0.891251 × 1.632682 =
        // 0.022846, so B = 1.305881 + 0.022846 = 1.328727, 0.1808 dB over the bare bound.
        val pA = lin20(-12.0)
        val pFull = lin20(-1.0)
        val l1 = TemperedConstants.POST_FILTER_L1_SUPREMUM[3]
        val gate = sqrt(2.0) * pFull * TemperedConstants.DIVIDER_GATE_TAIL_L1
        assertEquals(1.4942, l1, 0.0)
        val worstD = TemperedConstants.rateTransferL1WorstCase(44_100, 100.0)
        assertEquals("the bench's row maximum", 0.0157, worstD, 0.0)
        assertEquals(pFull + t.sigma * l1 * (pA * (1.0 + TemperedConstants.EPSILON_A) + worstD * pFull + gate), t.boundLinear, 1e-12)
        assertEquals("by hand", 1.328727, t.boundLinear, 1e-5)
        assertEquals(0.004519, t.sigma * l1 * (pA * TemperedConstants.EPSILON_A + gate), 1e-6)
        assertEquals("the inter-sample, rate and gate margins' cost on B, dB", 0.1808, 20 * log10(t.boundLinear / (pFull + t.sigma * l1 * pA)), 1e-3)
        assertEquals(pFull / t.boundLinear, t.headroomLinear, 1e-15)
    }

    @Test
    fun `sigma honours the shelf's filling, the sliding profile, a band at target, and inadmissibility`() {
        // With tier 1 on, the +9.13 dB shelf lifts 63 and 80 Hz past their profile levels: σ = 0 (synthesis only adds).
        val filled = tempered(resolve(row(corner = 100.0, empty = arrayOf(-9.0, -2.0, -1.0, 6.0), synth = arrayOf(-16.0, 1.3, -17.0, -35.0)), tiers = all))
        assertEquals(1.862111, filled.shelfGain, 1e-5)
        assertEquals(0.0, filled.sigma, 0.0)
        assertEquals("with σ = 0 the bound is tier 1's plus tier 3's stated cost and margin", lin20(-1.0) + filled.shelfGain * lin20(-7.0) + (lin20(3.0) - 1.0) * lin20(-1.0) + margin(filled.shapingGain), filled.boundLinear, 1e-12)
        // The same bands with a smaller lift: the shelf's gain at each band centre is what fills them.
        val a = 0.5
        val partial = tempered(resolve(row(bt = TemperedConstants.notchTargetDb(10) - 10 * log10(1 + 2 * a * 0.75 + a * a * 0.625), corner = 100.0), tiers = all))
        assertEquals(a, partial.shelfGain, 1e-9)
        var expected = Double.POSITIVE_INFINITY
        val e = doubleArrayOf(-10.0, 0.0, 2.0, -3.0)
        for (i in 0..3) {
            val g2 = TemperedResolution.shelfPowerGainAt(a, TemperedConstants.THIRD_OCTAVE_CENTRES_HZ[3 + i])
            expected = minOf(expected, sqrt(maxOf(0.0, lin10(TemperedConstants.SYNTHESIS_PROFILE_DB[i]) - g2 * lin10(e[i]))))
        }
        assertEquals(expected, partial.sigma, 1e-12)
        assertTrue("the shelf lowers the synthesis needed", partial.sigma < 1.09268)
        // The profile slides with the notch: at notch 4 every target is 6 dB lower, and 63 Hz (E = 2 dB vs 5.104 − 6) is over it.
        val slid = tempered(resolve(row(corner = 100.0), notch = 4, tiers = setOf(TemperedTier.SYNTHESIS)))
        assertEquals(0.0, slid.sigma, 0.0)
        val slidLow = tempered(resolve(row(corner = 100.0, empty = arrayOf(-20.0, -10.0, -10.0, -10.0)), notch = 4, tiers = setOf(TemperedTier.SYNTHESIS)))
        val expectedSlid = (0..3).minOf { sqrt(lin10(TemperedConstants.SYNTHESIS_PROFILE_DB[it] - 6.0) - lin10(if (it == 0) -20.0 else -10.0)) }
        assertEquals(expectedSlid, slidLow.sigma, 1e-12)
        // Only the bands below the corner count: at corner 63 the 63 and 80 Hz bands are not empty bands.
        val c63 = tempered(resolve(row(corner = 63.0, empty = arrayOf(-10.0, 0.0, 20.0, 20.0)), tiers = setOf(TemperedTier.SYNTHESIS)))
        assertEquals(minOf(sqrt(lin10(2.185) - lin10(-10.0)), sqrt(lin10(7.625) - 1.0)), c63.sigma, 1e-12)
        // Inadmissible (f_corner ≤ f_T), or no P_A: σ = 0 and no T2.
        val inadmissible = tempered(resolve(row(corner = 31.5, pBand = null), tiers = all))
        assertEquals(0.0, inadmissible.sigma, 0.0)
        assertEquals(lin20(-1.0) + abs(inadmissible.shelfGain) * lin20(-7.0) + (lin20(3.0) - 1.0) * lin20(-1.0) + margin(inadmissible.shapingGain), inadmissible.boundLinear, 1e-12)
        // A band with no synthesis energy cannot constrain; with none that can, σ = 0.
        val noSynth = tempered(resolve(row(corner = 50.0, synth = arrayOf(null, null, null, null)), tiers = setOf(TemperedTier.SYNTHESIS)))
        assertEquals(0.0, noSynth.sigma, 0.0)
        // SYNTHESIS withheld: σ = 0 and the bound has no T2, whatever the bands say.
        assertEquals(0.0, tempered(resolve(row(corner = 100.0), tiers = lift)).sigma, 0.0)
        // With every tier on and σ = 0, the bound is tier 1's plus tier 3's stated cost (G3b): no T2 term.
        val shaped = tempered(resolve(row(corner = 100.0, empty = arrayOf(10.0, 10.0, 10.0, 10.0)), tiers = all))
        assertEquals(0.260295, shaped.shapingGain, 1e-5)
        assertEquals(0.0, shaped.sigma, 0.0)
        assertEquals(lin20(-1.0) + abs(shaped.shelfGain) * lin20(-7.0) + (lin20(3.0) - 1.0) * lin20(-1.0) + margin(shaped.shapingGain), shaped.boundLinear, 1e-12)
    }

    /**
     * The shelf's band-centre gain is the analytic first-order response `|1 + a/(1 + j·f/f_c)|²` (§5.4-0
     * "analytic"), rate-free: `(1 + a)²` at DC, `1 + a + a²/2` at the corner, `→ 1` far above it; and the
     * production bilinear `LP1` at 48 kHz sits within its 2e-5 warp of it (so the scan's own filter agrees).
     */
    @Test
    fun `the shelf's power gain at a band centre is the analytic one-pole response`() {
        for (a in listOf(-0.7, 0.0, 0.5, 2.98)) {
            for (f in TemperedConstants.THIRD_OCTAVE_CENTRES_HZ) {
                val r = f / TemperedConstants.SHELF_CORNER_HZ
                val analog = (1 + a / (1 + r * r)).pow(2) + (a * r / (1 + r * r)).pow(2)
                assertEquals(analog, TemperedResolution.shelfPowerGainAt(a, f), 1e-12)
                val h = ButterworthDesign.lowPass(1, TemperedConstants.SHELF_CORNER_HZ, 48_000).responseAt(2 * PI * f / 48_000)
                val bilinear = (1 + a * h.re).pow(2) + (a * h.im).pow(2)
                assertEquals("the production LP1 at 48 kHz within its warp of the analytic response", analog, bilinear, 2e-5 * analog)
            }
            assertEquals("at DC the shelf is (1 + a)²", (1 + a) * (1 + a), TemperedResolution.shelfPowerGainAt(a, 0.0), 0.0)
            assertEquals("at the corner, 1 + a + a²/2", 1 + a + a * a / 2, TemperedResolution.shelfPowerGainAt(a, TemperedConstants.SHELF_CORNER_HZ), 1e-12)
            assertEquals("far above the corner the shelf vanishes", 1.0, TemperedResolution.shelfPowerGainAt(a, 1.0e9), 1e-6)
        }
    }

    @Test
    fun `the bound times H_t never exceeds the file's own peak, with every tier`() {
        val pFull = lin20(-1.0)
        for (i in 0..100) {
            val bt = -40.0 + i * 0.6
            for (n in listOf(1, 5, 10)) {
                for (pLow in listOf(-30.0, -7.0, -1.0)) {
                    for (tiers in listOf(lift, all)) {
                        val res = resolve(row(bt = bt, pLow = pLow, corner = 100.0, empty = arrayOf(-30.0, -20.0, -20.0, -20.0)), notch = n, tiers = tiers)
                        if (bt >= TemperedConstants.notchTargetDb(n)) {
                            assertEquals(IdentityReason.AT_OR_ABOVE_TARGET, reasonOf(res)) // untouched: no bound to hold
                            continue
                        }
                        val t = tempered(res)
                        assertTrue(t.headroomLinear in 0.0..1.0)
                        assertTrue(t.boundLinear * t.headroomLinear <= pFull + 1e-12)
                        assertTrue(t.liftDb <= TemperedConstants.SHELF_BOUND_DB + 1e-9)
                        assertTrue("lift only", t.liftDb >= 0.0 && t.shelfGain >= 0.0)
                        assertTrue(t.sigma >= 0.0)
                        if (tiers == lift) {
                            assertEquals(0.0, t.sigma, 0.0)
                            assertEquals(0.0, t.shapingGain, 0.0)
                            assertEquals(0.0, t.shapingPeakLinear, 0.0)
                        } else {
                            // T3 = k·P_shape is the stated cost of the file's own peak, at every notch and every track.
                            assertEquals((lin20(TemperedResolution.shapingCostDb(n)) - 1.0) * pFull, t.shapingGain * t.shapingPeakLinear, 1e-12)
                            assertEquals(100.0, t.synthesisCornerHz!!, 0.0)
                        }
                    }
                }
            }
        }
    }

    /**
     * Tier 3's cost law (§2, the Regent, 2026-11-12): `k = (10^(C(n)/20) − 1)·P_full / P_shape`, `C(n) = 3.0·n/10` dB.
     * Hand figures on the row (`P_full` −1 dBTP = 0.891251, `P_shape` +3 dBTP = 1.412538): at notch 10,
     * `10^0.15 − 1` = 0.412538, `k·P_shape` = 0.367672, k = 0.260295; at notch 1, `10^0.015 − 1` = 0.035142,
     * k = 0.022172. The settle window's margin (§2 "Hold punch ~2.1 s"): `Δd` = 20·log10(1.01) = 0.0864275 dB,
     * `k·Δd·P_low` = 0.260295 × 0.0864275 × 0.446684 = 0.010049 at notch 10 (0.069 dB on this row's `B`), so
     * T3 = 0.377721 and B = 1.268972; `k` itself is the cost law's, unchanged, and the margin is 0 at k = 0.
     * `P_shape` below the floor shapes nothing; SHAPING withheld drops T3 from `B`.
     */
    @Test
    fun `tier 3's k costs the stated peak at every notch and is 0 below the floor or withheld`() {
        assertEquals(3.0, TemperedResolution.shapingCostDb(10), 0.0)
        assertEquals(0.3, TemperedResolution.shapingCostDb(1), 1e-12)
        val shaping = setOf(TemperedTier.SHAPING)
        val full = tempered(resolve(row(), notch = 10, tiers = shaping))
        assertEquals(0.260295, full.shapingGain, 1e-5)
        assertEquals(0.367672, full.shapingGain * full.shapingPeakLinear, 1e-5)
        assertEquals(0.010049, margin(full.shapingGain), 1e-6)
        assertEquals(lin20(-1.0) + 0.367672 + 0.010049, full.boundLinear, 1e-5)
        assertEquals(1.268972, full.boundLinear, 1e-5)
        assertEquals("the margin's cost on B, dB", 0.069, 20 * log10(full.boundLinear / (lin20(-1.0) + 0.367672)), 1e-3)
        assertEquals(0.0, full.shelfGain, 0.0)
        assertEquals(0.0, full.sigma, 0.0)
        val first = tempered(resolve(row(bt = -20.0), notch = 1, tiers = shaping)) // B_t -20 sits below notch 1's target, so the stage runs
        assertEquals(0.022172, first.shapingGain, 1e-5)
        for (n in 1..10) {
            val t = tempered(resolve(row(bt = -20.0), notch = n, tiers = all))
            assertEquals("notch $n costs C(n) of the peak", lin20(0.3 * n) - 1.0, t.shapingGain * t.shapingPeakLinear / lin20(-1.0), 1e-12)
        }
        val floor = tempered(resolve(row(pShape = -90.5), notch = 10, tiers = all))
        assertEquals("P_shape below the floor shapes nothing", 0.0, floor.shapingGain, 0.0)
        assertEquals(0.0, floor.shapingPeakLinear, 0.0)
        val withheld = tempered(resolve(row(), notch = 10, tiers = lift))
        assertEquals("a withheld tier costs no level", 0.0, withheld.shapingGain, 0.0)
        assertEquals(tempered(resolve(row(), tiers = all)).boundLinear - 0.377721, withheld.boundLinear, 1e-5)
    }

    @Test
    fun `a P_A that is not a finite positive peak withholds synthesis and the bound is never built on it`() {
        for (pA in listOf(Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY)) {
            val t = tempered(resolve(row(corner = 100.0, pBand = pA), tiers = all))
            assertEquals("P_A $pA: σ", 0.0, t.sigma, 0.0)
            assertEquals("P_A $pA: no corner", null, t.synthesisCornerHz)
            assertTrue("P_A $pA: the bound is finite", t.boundLinear.isFinite())
        }
        // Digital silence in the divider's envelope (−∞ dBTP → 0 linear) is the same: nothing to halve.
        assertEquals(0.0, tempered(resolve(row(corner = 100.0, pBand = -400.0), tiers = all)).sigma, 0.0)
    }

    /**
     * The net level with every tier (§5.4-1): `10·log10(1 + 2a·c_K + a²·d_K + 2k·xs + 2ak·ls + k²·ss + σ²·T2K)` plus
     * `20·log10 H_t`, with `T2K = Σ_b |K(f_b)|²·S_b` re `K0` over the bands below the corner. `|K(f)|²` is read from
     * the accumulator's own K design: at 100 Hz the high-pass alone gives `w⁴/((1 − w²)² + (w/Q)²)` = 0.7624 with
     * `w = 100/38.1355`, the shelf unity there; and the design's band-centre gains move by under 1e-3 dB between
     * 8 kHz and 768 kHz, so the figure needs no session rate.
     */
    @Test
    fun `the net level carries every tier's K-weighted term`() {
        val r = row(corner = 100.0, empty = arrayOf(-30.0, -20.0, -20.0, -20.0), synth = arrayOf(-10.0, -8.0, -9.0, -12.0), reference = -15.0)
        val t = tempered(resolve(r, notch = 10, tiers = all))
        assertTrue(t.sigma > 0.0 && t.shapingGain > 0.0 && t.shelfGain != 0.0)
        val a = t.shelfGain
        val k = t.shapingGain
        var t2k = 0.0
        for ((i, band) in listOf(40.0, 50.0, 63.0, 80.0).withIndex()) {
            val centre = TemperedConstants.THIRD_OCTAVE_CENTRES_HZ[TemperedConstants.SYNTHESIS_BAND_INDEX[i]]
            t2k += TemperedResolution.kWeightingPowerGainAt(centre) * lin10(r.synthBandsDb()[i]!! + r.bandReferenceDb!!)
            assertTrue(band < 100.0)
        }
        val energy = 1 + 2 * a * 0.375 + a * a * 0.25 + 2 * k * 0.02 + 2 * a * k * 0.01 + k * k * 0.005 + t.sigma * t.sigma * t2k
        assertEquals(10 * log10(energy) + 20 * log10(t.headroomLinear), t.netLevelDb, 1e-12)
        assertEquals(t2k, TemperedResolution.synthesisLoudnessWeight(100.0, r.synthBandsDb(), r.bandReferenceDb), 1e-15)
        // Bands at or above the corner, or without a figure, add nothing; no reference, nothing.
        assertEquals(0.0, TemperedResolution.synthesisLoudnessWeight(40.0, r.synthBandsDb(), r.bandReferenceDb), 0.0)
        assertEquals(0.0, TemperedResolution.synthesisLoudnessWeight(100.0, r.synthBandsDb(), null), 0.0)
        assertEquals(TemperedResolution.kWeightingPowerGainAt(TemperedConstants.THIRD_OCTAVE_CENTRES_HZ[3]) * lin10(-10.0 - 15.0),
            TemperedResolution.synthesisLoudnessWeight(50.0, r.synthBandsDb(), r.bandReferenceDb), 1e-15)
        // Without synthesis or shaping the figure is tier 1's alone.
        val liftOnly = tempered(resolve(r, notch = 10, tiers = lift))
        assertEquals(10 * log10(1 + 2 * liftOnly.shelfGain * 0.375 + liftOnly.shelfGain * liftOnly.shelfGain * 0.25) + 20 * log10(liftOnly.headroomLinear), liftOnly.netLevelDb, 1e-12)
        // The K design at the band centres.
        val w = 100.0 / 38.13547087602444
        val highPass = w.pow(4) / ((1 - w * w).pow(2) + (w / 0.5003270373238773).pow(2))
        assertEquals(highPass, TemperedResolution.kWeightingPowerGainAt(100.0), 2e-3)
        var worstDb = 0.0
        for (fs in intArrayOf(8_000, 44_100, 48_000, 192_000, 768_000)) {
            val sections = LoudnessAccumulator.kWeightingSections(fs)
            for (f in doubleArrayOf(39.81, 50.12, 63.10, 79.43, 100.0, 125.9)) {
                val r0 = sections.responseAt(2 * PI * f / fs)
                val g = r0.re * r0.re + r0.im * r0.im
                worstDb = maxOf(worstDb, abs(10 * log10(g / TemperedResolution.kWeightingPowerGainAt(f))))
            }
        }
        assertTrue("the K design's band-centre gains move by $worstDb dB across the family rates", worstDb < 1e-3)
    }

    /**
     * The law against the production meter: a bass-light stereo signal is scanned, resolved at notch 7, processed by
     * the shelf `x + a·LP1(x)` (the scan's own LP1), and scanned again. The loudness moves by the predicted amount,
     * and `B_t` read against the dry file's reference lands on the notch's target.
     */
    @Test
    fun `the predicted loudness and B_t match the meter on the shelved signal`() {
        val fs = 48_000
        val n = 4 * fs
        val dry = FloatArray(n * 2)
        for (i in 0 until n) {
            for (c in 0 until 2) {
                val t = i.toDouble() / fs
                dry[i * 2 + c] = (0.1 * sin(2 * PI * 55 * t + 0.4 * c) + 0.15 * sin(2 * PI * 95 * t) +
                    0.25 * sin(2 * PI * 1000 * t + 0.7 * c) + 0.05 * sin(2 * PI * 4000 * t)).toFloat()
            }
        }
        val dryResult = scan(dry, fs)
        val low = dryResult.lowBand!!
        val entity = LoudnessMeasurementEntity(
            songId = 1L, fingerprint = "f", bitDepth = 24, sampleRate = fs, mimeType = "audio/flac", fileSize = 1L,
            integratedLufs = dryResult.integratedLoudnessLufs!!, truePeakDbtp = dryResult.truePeakDbtp!!,
            measuredAtMs = 1L, provenance = LoudnessProvenance.SCANNED,
            lowBandLevelDb = low.lowBandLevelDb, lowCornerHz = low.cornerHz, lowPeakDbtp = low.lowPeakDbtp,
            sourceEnvelopePeakDbtp = low.sourceEnvelopePeakDbtp, scanSampleRateHz = low.scanSampleRateHz, shelfLowCross = low.shelfLowCross,
            shelfLowPower = low.shelfLowPower, shelfLoudnessCross = low.shelfLoudnessCross,
            shelfLoudnessPower = low.shelfLoudnessPower,
            emptyBand40Db = low.emptyBand40Db, emptyBand50Db = low.emptyBand50Db, emptyBand63Db = low.emptyBand63Db,
            emptyBand80Db = low.emptyBand80Db, synthBand40Db = low.synthBand40Db, synthBand50Db = low.synthBand50Db,
            synthBand63Db = low.synthBand63Db, synthBand80Db = low.synthBand80Db, shapingPeakDbtp = low.shapingPeakDbtp,
            bandReferenceDb = low.bandReferenceDb, shapingLoudnessCross = low.shapingLoudnessCross,
            shapingShelfLoudnessCross = low.shapingShelfLoudnessCross, shapingLoudnessPower = low.shapingLoudnessPower,
            upperPeakDbtp = low.upperPeakDbtp, upperLoudnessCross = low.upperLoudnessCross, upperShelfLoudnessCross = low.upperShelfLoudnessCross,
            upperShapingLoudnessCross = low.upperShapingLoudnessCross, upperLoudnessPower = low.upperLoudnessPower,
        )
        val notch = 7
        val t = tempered(resolve(TemperedRow.of(entity), notch = notch))
        assertTrue("a bass-light signal is lifted: a = ${t.shelfGain}, B_t = ${low.lowBandLevelDb}", t.shelfGain > 0.0)
        assertTrue("the lift lands within the bound: ${t.liftDb} dB", t.reachesTarget)

        val lp1 = Array(2) { AssayCascade(ButterworthDesign.lowPass(1, TemperedConstants.SHELF_CORNER_HZ, fs)) }
        val wet = FloatArray(dry.size) { k -> (dry[k] + t.shelfGain * lp1[k % 2].process(dry[k].toDouble())).toFloat() }
        val wetResult = scan(wet, fs)
        val loudnessChange = wetResult.integratedLoudnessLufs!! - dryResult.integratedLoudnessLufs!!
        // Coda G2: the resolver's net level now carries the fourth term, which this shelf-only signal does not run (a stale fixture, cured here): the shelf-only
        // loudness is the term-withheld resolution's (session Nyquist at the corner), and the full stage, with g·HP1(x) added, is proven against the meter below.
        val shelfOnly = tempered(TemperedResolution.resolve(TemperedRow.of(entity), notch, FidelityPolicy.SOURCE_MATCHING, lift, 6_000))
        assertEquals(shelfOnly.netLevelDb - 20 * log10(shelfOnly.headroomLinear), loudnessChange, 0.01)
        assertEquals(TemperedConstants.notchTargetDb(notch), wetResult.lowBand!!.lowBandLevelDb!! + loudnessChange, 0.01)
        assertTrue("the term is in force on this row (g = ${t.upperGain})", t.upperGain > 0.0)
        val hp1 = Array(2) { AssayCascade(ButterworthDesign.highPass(1, TemperedConstants.UPPER_CORNER_HZ, fs)) }
        val lp2 = Array(2) { AssayCascade(ButterworthDesign.lowPass(1, TemperedConstants.SHELF_CORNER_HZ, fs)) }
        val full = FloatArray(dry.size) { k -> (dry[k] + t.shelfGain * lp2[k % 2].process(dry[k].toDouble()) + t.upperGain * hp1[k % 2].process(dry[k].toDouble())).toFloat() }
        val fullChange = scan(full, fs).integratedLoudnessLufs!! - dryResult.integratedLoudnessLufs!!
        assertEquals("the four-term net level matches the meter", t.netLevelDb - 20 * log10(t.headroomLinear), fullChange, 0.01)
    }

    private fun scan(x: FloatArray, fs: Int): LoudnessAccumulator.Result {
        val acc = LoudnessAccumulator(channelCount = 2, sampleRateHz = fs, measureLowBand = true)
        acc.accumulate(x, x.size / 2)
        return acc.finish()
    }
}
