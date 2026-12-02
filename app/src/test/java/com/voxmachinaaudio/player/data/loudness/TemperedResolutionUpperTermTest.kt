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
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * The Basshead's Coda G2 resolver law as RE-RULED by the Regent, 2026-11-15, "Proven bound everywhere": the size `g = min(g0, g_q)`, the term's peak bounded at EVERY session rate by
 * `T4 = 2*g*P_full` (`||h||_1 < 2`), `B = B0 + T4`, `H_t = min(1, P_full/B)`, `netLevelDb = 10*log10(E(g)) + 20*log10(H_t)`; the stored `P_high` is not read by the bound; withheld (`g = 0`,
 * today's figures exactly) on every case section 15 still names (the size has two limits, g0 and g_q, and no rate branch).
 *
 * **The hand-worked row.** Lift only, notch 10, `P_full` = 1 (0 dBTP), `c = 0`, `d = 1` and `B_t` set so `R = 2`, so the shelf's root is `a = 1/(0 + 1) = 1`. `P_low = 0.5`, `c_K = 0.5`, `d_K = 0.5`:
 *   - `E0 = 1 + 2a*c_K + a^2*d_K = 2.5`; `B0 = P_full + a*P_low = 1.5`; `H0 = 2/3`; `g0 = sqrt(2.5) - 1 = 0.581139`;
 *   - the upper figures `(X, S)` come from `xh = X` (`lh = sh = 0`) and `hh = S`.
 *
 * | row | X | S | quadratic: C = 1.5, b = 1 - X, D = b^2 - (S - 1)*1.5 | g_q | g = min(g0, g_q) |
 * |---|---|---|---|---|---|
 * | A g0 binds | 0.2 | 0.5 | b = 0.8, D = 1.39, sqrt(D) = 1.178983 | 1.5/1.978983 = 0.757965 | **0.581139** |
 * | B g_q binds | -0.4 | 0.5 | b = 1.4, D = 2.71, sqrt(D) = 1.646208 | 1.5/3.046208 = 0.492416 | **0.492416** |
 * | E S = 1 | -0.4 | 1.0 | D = b^2 = 1.96, sqrt(D) = 1.4 | 1.5/2.8 = 0.535714 | **0.535714** |
 * | F S > 1 (hand-built) | -0.4 | 1.2 | D = 1.96 - 0.3 = 1.66, sqrt(D) = 1.288410 | 1.5/2.688410 = 0.557951 | **0.557951** |
 * | G D < 0 (hand-built) | 0.2 | 3.0 | D = 0.64 - 3 = -2.36 < 0 | infinity | **0.581139** |
 * | H b + sqrt(D) <= 0 | 3.0 | 1.0 | b = -2, D = 4, sqrt(D) = 2, b + sqrt(D) = 0 | infinity | **0.581139** |
 *
 * Then `T4 = 2g`, `B = 1.5 + 2g`, `H_t = 1/B`, `E(g) = 2.5 + 2g*X + g^2*S`. Row A by hand: `T4 = 1.162278`, `B = 2.662278`, `H_t = 0.375618`, `H_t*(1 + g) = 0.593905 <= 1`.
 * Row B: `E(g) = 2.227304 = (1.492416)^2`, the clamp lands `(1 + g)^2 = E(g)` exactly.
 *
 * TA1: resolves the hand rows and asserts `upperGain`, `boundLinear` (T4 = B - B0 = 2g), `headroomLinear` and `netLevelDb` against the hand figures (1e-6); asserts a same-rate, a resampled and a
 * null session rate resolve identically; asserts the row's `upperPeakDbtp` VALUE (varied from -60 to +6 dBTP) changes nothing, while its absence on a row scanned above 6 kHz is NOT_MEASURED; resolves every
 * withheld case and asserts it equals the Nyquist-withheld resolution (today's figures); sweeps a deterministic grid of lawful rows and asserts L4: `(1 + g)^2 <= E(g)`, `H_t*(1 + g) <= 1` for EVERY row
 * (by construction, `B0 >= P_full`), and `(1 + g)*H_t*10^(credit/20) <= 1` with `credit = max(0, -netLevelDb)`; the size never exceeds `g0`, `E0` and `B0` are today's figures.
 *
 * TA2: a listener on BassPrint never hears the upper band raised past its own unprocessed level (L4) and never hears a track clip because of the raise (L5, I3); a track the term cannot lawfully help
 * plays exactly as before the rite (I1).
 *
 * TA3: `memory/proposed/campaign_rite_of_the_bassheads_coda.md` section 2 L2, L4, L5, section 7 I1-I5, section 15 as amended by the Regent's "Proven bound everywhere" (T4 = 2g*P_full at every rate; no hold).
 */
class TemperedResolutionUpperTermTest {

    private val lift = setOf(TemperedTier.LIFT)
    private val liftAndShaping = setOf(TemperedTier.LIFT, TemperedTier.SHAPING)
    private val policy = FidelityPolicy.SOURCE_MATCHING

    private fun lin20(db: Double) = 10.0.pow(db / 20.0)

    /** `B_t` for which the notch-10 shelf asks `wantDb` of the track (`T = FULL_TARGET_DB` at notch 10). */
    private fun btFor(wantDb: Double) = TemperedConstants.notchTargetDb(10) - wantDb

    private fun row(
        wantDb: Double = 10.0 * log10(2.0),
        shelfCross: Double = 0.0,
        shelfPower: Double = 1.0,
        pLow: Double = 0.5,
        cK: Double? = 0.5,
        dK: Double? = 0.5,
        pHighLinear: Double? = 0.2,
        xh: Double? = 0.2,
        lh: Double? = 0.0,
        sh: Double? = 0.0,
        hh: Double? = 0.5,
        scanRate: Int? = 48_000,
        pShapeDb: Double? = 3.0,
        shaping: DoubleArray = doubleArrayOf(0.02, 0.01, 0.005),
        pHighDb: Double? = pHighLinear?.let { 20.0 * log10(it) },
    ) = TemperedRow(
        fullPeakDbtp = 0.0, lowBandLevelDb = btFor(wantDb), lowCornerHz = 63.0, lowPeakDbtp = 20.0 * log10(pLow), sourceEnvelopePeakDbtp = -12.0,
        shelfLowCross = shelfCross, shelfLowPower = shelfPower, shelfLoudnessCross = cK, shelfLoudnessPower = dK,
        emptyBand40Db = -10.0, emptyBand50Db = 0.0, emptyBand63Db = 2.0, emptyBand80Db = -3.0,
        synthBand40Db = 0.0, synthBand50Db = 0.0, synthBand63Db = 0.0, synthBand80Db = 0.0,
        shapingPeakDbtp = pShapeDb, bandReferenceDb = -20.0,
        shapingLoudnessCross = shaping[0], shapingShelfLoudnessCross = shaping[1], shapingLoudnessPower = shaping[2],
        scanSampleRateHz = scanRate,
        upperPeakDbtp = pHighDb, upperLoudnessCross = xh, upperShelfLoudnessCross = lh, upperShapingLoudnessCross = sh, upperLoudnessPower = hh,
    )

    private fun at(r: TemperedRow, session: Int?, tiers: Set<TemperedTier> = lift, notch: Int = 10) =
        TemperedResolution.resolve(r, notch, policy, tiers, session) as TemperedResolution.Tempered

    /** The same row resolved with the term withheld by the session's Nyquist: today's figures, the pre-rite reference. */
    private fun preRite(r: TemperedRow, tiers: Set<TemperedTier> = lift) = at(r, WITHHELD_SESSION_HZ, tiers)

    // ---- the hand-worked rows ------------------------------------------------------------------------------------------

    private class Hand(val name: String, val x: Double, val s: Double, val g: Double, val t4: Double, val h: Double, val net: Double)

    private val hands = listOf(
        Hand("A g0 binds", 0.2, 0.5, 0.5811388300841898, 1.1622776601683795, 0.3756182215557312, -3.879115576984349),
        Hand("B g_q binds", -0.4, 0.5, 0.4924155266308656, 0.9848310532617311, 0.4024418475804795, -4.42814214391461),
        Hand("E S = 1", -0.4, 1.0, 0.5357142857142857, 1.0714285714285714, 0.38888888888888895, -4.477280817033638),
        Hand("F S > 1", -0.4, 1.2, 0.5579506366374374, 1.1159012732748748, 0.38227742392895786, -4.501353124716735),
        Hand("G D < 0", 0.2, 3.0, 0.5811388300841898, 1.1622776601683795, 0.3756182215557312, -2.7698268466166827),
        Hand("H b + sqrt(D) <= 0", 3.0, 1.0, 0.5811388300841898, 1.1622776601683795, 0.3756182215557312, -0.4947670014490697),
    )

    @Test
    fun `each limit binds in turn and every degenerate quadratic lands on the hand figures`() {
        for (h in hands) {
            val r = row(xh = h.x, hh = h.s)
            val t = at(r, 48_000)
            assertEquals("${h.name}: the same figures resampled", t, at(r, 44_100))
            assertEquals("${h.name}: the same figures rate-less", t, at(r, null))
            assertEquals("${h.name}: a is 1 by construction", 1.0, t.shelfGain, 1e-9)
            assertEquals("${h.name}: g", h.g, t.upperGain, 1e-6)
            assertEquals("${h.name}: T4 = B - B0", h.t4, t.boundLinear - 1.5, 1e-6)
            assertEquals("${h.name}: B = B0 + T4", 1.5 + h.t4, t.boundLinear, 1e-6)
            assertEquals("${h.name}: H_t", h.h, t.headroomLinear, 1e-6)
            assertEquals("${h.name}: net level", h.net, t.netLevelDb, 1e-5)
        }
    }

    @Test
    fun `the minimum is the binding limit, so a clamp only ever reduces the size`() {
        val g0 = sqrt(2.5) - 1.0
        for (h in hands) {
            assertTrue("${h.name}: g <= g0", h.g <= g0 + 1e-12)
        }
        assertTrue("B: g_q binds below g0", hands[1].g < g0 - 0.05)
        assertEquals("A, G, H take g0", g0, hands[0].g, 1e-12)
    }

    @Test
    fun `the stored peak's value changes nothing and its absence still withholds`() {
        val base = at(row(xh = -0.4), 48_000)
        for (db in doubleArrayOf(-60.0, -20.0, -6.0, -0.5, 0.0, 3.0, 6.0)) {
            for (session in intArrayOf(48_000, 44_100)) assertEquals("P_high $db dBTP session $session", base, at(row(xh = -0.4, pHighDb = db), session))
        }
        val absent = TemperedResolution.resolve(row(pHighLinear = null, pHighDb = null), 10, policy, lift, 48_000)
        assertEquals(IdentityReason.NOT_MEASURED, (absent as TemperedResolution.Identity).reason)
    }

    /**
     * The cross term `X = xh + a·lh + k·sh` with BOTH `lh` and `sh` non-zero (lift + tier 3, `P_shape = 0.5·P_full` so `k = (10^(3/20) − 1)/0.5 = 0.8251`): `xh = −0.4`, `lh = −0.1`, `sh = −0.05`, `hh = 0.5`.
     * The expected size is worked in the test from `a`, `k` and the row's K products by the closed form `g_q = C/(b + √D)` (and `g₀ = √E₀ − 1`), and the test asserts the clamp binds and that dropping either `a·lh` or `k·sh` moves `g` by more than 1e-3.
     */
    @Test
    fun `the cross term is xh plus a lh plus k sh`() {
        val r = row(xh = -0.4, lh = -0.1, sh = -0.05, hh = 0.5, pShapeDb = 20.0 * log10(0.5), cK = 0.5, dK = 0.5)
        val t = at(r, 48_000, liftAndShaping)
        val a = t.shelfGain
        val k = t.shapingGain
        assertTrue("tier 3 is in force (k = $k)", k > 0.0)
        val e0 = 1.0 + 2 * a * 0.5 + a * a * 0.5 + 2 * k * 0.02 + 2 * a * k * 0.01 + k * k * 0.005
        val g0 = sqrt(e0) - 1.0
        fun gq(cross: Double): Double {
            val c = e0 - 1.0
            val b = 1.0 - cross
            val d = b * b - (0.5 - 1.0) * c
            return if (d < 0.0 || b + sqrt(d) <= 0.0) Double.POSITIVE_INFINITY else c / (b + sqrt(d))
        }
        val full = gq(-0.4 + a * -0.1 + k * -0.05)
        assertTrue("the clamp binds: g_q $full < g0 $g0", full < g0)
        assertEquals(full, t.upperGain, 1e-9)
        assertTrue("dropping a·lh moves g", abs(gq(-0.4 + k * -0.05) - full) > 1e-3)
        assertTrue("dropping k·sh moves g", abs(gq(-0.4 + a * -0.1) - full) > 1e-3)
    }

    // ---- every withheld case --------------------------------------------------------------------------------------------

    private fun assertToday(name: String, withheld: TemperedResolution.Tempered, reference: TemperedResolution.Tempered) {
        assertEquals("$name: g is 0", 0.0, withheld.upperGain, 0.0)
        assertEquals("$name: today's bound", reference.boundLinear, withheld.boundLinear, 0.0)
        assertEquals("$name: today's headroom", reference.headroomLinear, withheld.headroomLinear, 0.0)
        assertEquals("$name: today's net level", reference.netLevelDb, withheld.netLevelDb, 0.0)
        assertEquals("$name: today's lift", reference.liftDb, withheld.liftDb, 0.0)
    }

    /**
     * Hand figures of the pre-rite row: `B₀ = 1.5`, `H₀ = 2/3`, `E₀ = 2.5`, net = 10·log10(2.5) + 20·log10(2/3) = 3.979400 − 3.521825 = 0.457575 dB.
     */
    @Test
    fun `the withheld path is today's figures by hand`() {
        val t = preRite(row())
        assertEquals(1.5, t.boundLinear, 1e-9)
        assertEquals(2.0 / 3.0, t.headroomLinear, 1e-9)
        assertEquals(0.4575749, t.netLevelDb, 1e-6)
        assertEquals(0.0, t.upperGain, 0.0)
    }

    @Test
    fun `g0 = 0 withholds the term, with E0 at or below 1`() {
        // E0 = 1 + 2·1·(−0.2) + 0.25 = 0.85 < 1: the lift lowered the modelled loudness, nothing to give back. B0 = 1.5, H0 = 2/3, net = 10·log10(0.85) + 20·log10(2/3) = −0.705810 − 3.521825 = −4.227635.
        val r = row(cK = -0.2, dK = 0.25)
        val t = at(r, 48_000)
        assertEquals(0.0, t.upperGain, 0.0)
        assertEquals(-4.227635, t.netLevelDb, 1e-5)
        assertEquals(1.5, t.boundLinear, 1e-9)
        // E0 exactly 1 (c_K = −0.25, d_K = 0.5: 1 − 0.5 + 0.5 = 1) is g0 = 0 too.
        assertEquals(0.0, at(row(cK = -0.25, dK = 0.5), 48_000).upperGain, 0.0)
    }

    @Test
    fun `a row with no upper figures at a scan rate at or below 6 kHz is withheld, never NOT_MEASURED`() {
        for (rate in intArrayOf(6_000, 4_000, 2_000)) {
            val r = row(scanRate = rate, pHighLinear = null, xh = null, lh = null, sh = null, hh = null)
            val res = TemperedResolution.resolve(r, 10, policy, lift, 48_000)
            assertTrue("scan rate $rate: the row is measured and resolves", res is TemperedResolution.Tempered)
            assertToday("scan rate $rate", res as TemperedResolution.Tempered, preRite(row()))
        }
    }

    @Test
    fun `a scan between 6 and 8 kHz with figures present takes the term`() {
        // G1 stores the figures once Nyquist exceeds 3 kHz (scan rate above 6 kHz): a 7 kHz scan is such a row.
        val r = row(scanRate = 7_000)
        assertTrue("a 7 kHz scan's row carries figures and the term applies at a same-rate session", at(r, 7_000).upperGain > 0.0)
    }

    @Test
    fun `any null or non-finite upper figure withholds the term and never reads as 0`() {
        val reference = preRite(row())
        val bad = listOf(null, Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY)
        for (v in bad) {
            assertToday("xh=$v", at(row(xh = v), 48_000), reference)
            assertToday("lh=$v", at(row(lh = v), 48_000), reference)
            assertToday("sh=$v", at(row(sh = v), 48_000), reference)
            assertToday("hh=$v", at(row(hh = v), 48_000), reference)
        }
        // A null peak on a row scanned above 6 kHz is the shared predicate's NOT_MEASURED (it re-measures), never a zero peak.
        val noPeak = TemperedResolution.resolve(row(pHighLinear = null, pHighDb = null), 10, policy, lift, 48_000)
        assertEquals(IdentityReason.NOT_MEASURED, (noPeak as TemperedResolution.Identity).reason)
    }

    @Test
    fun `a session whose Nyquist is at or below 3 kHz withholds and one above it does not`() {
        val reference = preRite(row())
        for (rate in intArrayOf(6_000, 5_000, 4_000, 2_000)) assertToday("session $rate", at(row(scanRate = rate), rate), reference)
        assertTrue("session 6001 (Nyquist 3000.5) takes the term", at(row(scanRate = 6_001), 6_001).upperGain > 0.0)
        assertTrue("session 8000 takes the term", at(row(scanRate = 8_000), 8_000).upperGain > 0.0)
    }

    @Test
    fun `a row with E0 above 1 has B0 strictly above P_full, so T4 = 2g P_full only deepens H_t`() {
        // B0 = P_full + a·P_low with a > 0 (lift only) and P_low above the no-low-band floor: B0 > P_full strictly, over a sweep of lifts and P_low.
        for (want in doubleArrayOf(0.5, 2.0, 5.0, 9.0, 11.5)) for (pLowDb in doubleArrayOf(-6.0, -20.0, -40.0, TemperedConstants.NO_LOW_BAND_DBTP + 0.5)) {
            val rr = row(wantDb = want, shelfCross = 0.3, shelfPower = 0.5, cK = 0.4, dK = 0.6, pLow = lin20(pLowDb))
            val t = preRite(rr)
            assertTrue("lift $want, P_low $pLowDb: B0 > P_full", t.boundLinear > 1.0)
            assertTrue("lift $want, P_low $pLowDb: a > 0", t.shelfGain > 0.0)
        }
    }

    // ---- L4 as a property over a deterministic grid ---------------------------------------------------------------------

    private class Counters(var rows: Int = 0, var applied: Int = 0, var boundByQ: Int = 0, var netPositive: Int = 0, var worstL4: Double = 0.0, var worstHold: Double = 0.0, var worstCredit: Double = 0.0)

    @Test
    fun `never past dry holds over the whole grid, the size never exceeds g0 and E0 and B0 are today's figures`() {
        val n = Counters()
        val ss = 0.005
        for (want in doubleArrayOf(1.0, 3.0, 6.0, 9.0, 11.0)) for (dK in doubleArrayOf(0.3, 0.7, 1.0)) for (cK in doubleArrayOf(-0.1, 0.2, 0.6)) {
            if (cK * cK > dK) continue
            for (hh in doubleArrayOf(0.05, 0.3, 0.7, 1.0)) for (xs in doubleArrayOf(-0.9, -0.5, 0.0, 0.5, 0.9)) for (ls in doubleArrayOf(-0.9, 0.0, 0.9)) {
                for (v in doubleArrayOf(-0.9, 0.0, 0.9)) for (withShaping in booleanArrayOf(false, true)) {
                    if (!withShaping && v != 0.0) continue
                    val tiers = if (withShaping) liftAndShaping else lift
                    for (ph in doubleArrayOf(0.3, 1.3)) for (session in intArrayOf(48_000, 44_100, -1)) {
                        val sessionRate: Int? = if (session < 0) null else session
                        val r = row(
                            wantDb = want, shelfCross = 0.3, shelfPower = 0.5, cK = cK, dK = dK, pHighLinear = ph,
                            xh = xs * sqrt(hh), lh = ls * sqrt(dK * hh), sh = v * sqrt(ss * hh), hh = hh,
                        )
                        n.rows++
                        val t = at(r, sessionRate, tiers)
                        val pre = preRite(r, tiers)
                        assertEquals("a is not moved by the term", pre.shelfGain, t.shelfGain, 0.0)
                        assertEquals("k is not moved by the term", pre.shapingGain, t.shapingGain, 0.0)
                        assertEquals("deterministic in its inputs", t, at(r, sessionRate, tiers))
                        val a = t.shelfGain
                        val k = t.shapingGain
                        val e0 = 1.0 + 2 * a * cK + a * a * dK + 2 * k * 0.02 + 2 * a * k * 0.01 + k * k * ss
                        val b0 = pre.boundLinear
                        val h0 = minOf(1.0, 1.0 / b0)
                        assertEquals("E0 is the pre-rite energy", 10 * log10(e0) + 20 * log10(h0), pre.netLevelDb, 1e-9)
                        val g0 = max(1.0, sqrt(e0)) - 1.0
                        val g = t.upperGain
                        assertTrue("g in [0, g0]: g=$g g0=$g0", g >= 0.0 && g <= g0 + 1e-12)
                        if (g == 0.0) {
                            assertEquals("withheld is today's bound", b0, t.boundLinear, 0.0)
                            assertEquals("withheld is today's net level", pre.netLevelDb, t.netLevelDb, 0.0)
                            continue
                        }
                        n.applied++
                        if (g < g0 - 1e-12) n.boundByQ++
                        val cross = xs * sqrt(hh) + a * ls * sqrt(dK * hh) + k * v * sqrt(ss * hh)
                        val eg = e0 + 2 * g * cross + g * g * hh
                        assertEquals("B = B0 + 2g*P_full", b0 + 2.0 * g, t.boundLinear, 1e-12)
                        assertEquals("H_t = min(1, P_full/B)", minOf(1.0, 1.0 / t.boundLinear), t.headroomLinear, 1e-12)
                        assertEquals("net = 10 log10 E(g) + 20 log10 H_t", 10 * log10(eg) + 20 * log10(t.headroomLinear), t.netLevelDb, 1e-9)
                        // L4, the energy form: (1 + g)^2 <= E(g).
                        val l4 = (1 + g) * (1 + g) / eg
                        n.worstL4 = max(n.worstL4, l4)
                        assertTrue("(1+g)^2 <= E(g) (ratio $l4) want=$want dK=$dK cK=$cK hh=$hh x=$xs l=$ls v=$v ph=$ph session=$session", l4 <= 1.0 + 1e-9)
                        // By construction (B0 >= P_full, T4 = 2g*P_full): H_t*(1 + g) <= 1 on EVERY row, whatever the net level's sign.
                        val level = t.headroomLinear * (1 + g)
                        if (t.netLevelDb >= 0.0) n.netPositive++
                        n.worstHold = max(n.worstHold, level)
                        assertTrue("H_t*(1+g) = $level <= 1", level <= 1.0 + 1e-9)
                        assertTrue("g > 0 implies net < 0 (net = ${t.netLevelDb})", t.netLevelDb < 0.0)
                        // The credit the Returned Level would give: max(0, −net).
                        val credit = 10.0.pow(max(0.0, -t.netLevelDb) / 20.0)
                        val finalLevel = level * credit
                        n.worstCredit = max(n.worstCredit, finalLevel)
                        assertTrue("(1+g)·H_t·c = $finalLevel <= 1", finalLevel <= 1.0 + 1e-9)
                    }
                }
            }
        }
        println("TemperedResolutionUpperTermTest grid: ${n.rows} rows, ${n.applied} with the term, g_q bound ${n.boundByQ}, net >= 0 on ${n.netPositive}; worst (1+g)^2/E(g) ${n.worstL4}, worst H_t(1+g) ${n.worstHold}, worst credited final level ${n.worstCredit}")
        assertTrue("the grid exercises the term", n.applied > 1000)
        assertTrue("the grid exercises g_q", n.boundByQ > 0)
    }

    @Test
    fun `a corrupt row with S above 1 can only reduce the size and never raises it past dry`() {
        for (s in doubleArrayOf(1.0001, 1.5, 3.0, 10.0)) for (x in doubleArrayOf(-0.9, 0.0, 0.5, 2.0)) {
            val t = at(row(xh = x, hh = s), 48_000)
            val g0 = sqrt(2.5) - 1.0
            assertTrue("S=$s X=$x: g <= g0", t.upperGain <= g0 + 1e-12)
            if (t.upperGain > 0.0) {
                val eg = 2.5 + 2 * t.upperGain * x + t.upperGain * t.upperGain * s
                // Past dry would be (1+g)^2 > E(g). With S > 1, phi is convex: feasible up to the smallest positive root (taken as g_q), and where g_q is unbounded phi has no positive root at all.
                assertTrue("S=$s X=$x: (1+g)^2 <= E(g)", (1 + t.upperGain).pow(2) <= eg * (1 + 1e-9))
            }
        }
    }

    private companion object {
        /** A session rate whose Nyquist is exactly the corner: the term is withheld by the resolver's step 6, every other figure today's. */
        const val WITHHELD_SESSION_HZ = 6_000
    }
}
