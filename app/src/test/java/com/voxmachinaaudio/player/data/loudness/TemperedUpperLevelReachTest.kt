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

import com.voxmachinaaudio.player.audio.assay.AssayBiquadCoefficients
import com.voxmachinaaudio.player.audio.assay.ButterworthDesign
import com.voxmachinaaudio.player.audio.assay.LoudnessAccumulator
import com.voxmachinaaudio.player.audio.assay.responseAt
import com.voxmachinaaudio.player.audio.tempered.TemperedConstants
import com.voxmachinaaudio.player.common.FidelityPolicy
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * The measured reach of L4 (Basshead's Coda; §15 "L4's reach (Logis P2), POSED to the Regent at G2 with a measured figure"): the final level re dry at EVERY frequency
 * from 20 Hz to 20 kHz, `F(f) = H_t·c·|1 + (a + k·d)·LP1(f) + g·HP1(f)|`, with `c = 10^(max(0, −net)/20)` the credit the Returned Level would give (uncapped) and the two first-order responses
 * the stage's own (`ButterworthDesign` at 48 kHz: the bilinear designs, `LP1` zero at Nyquist, `HP1` unity there).
 *
 * **The model (what makes a "representative row").** Pink program (power per octave constant: a unit weight per logarithmic step of frequency) K-weighted by the production BS.1770 design, so the stored
 * inner products are `⟨u, v⟩ = Σ w·|K|²·Re(u·v*) / Σ w·|K|²`: `c_K = ⟨1, LP1⟩`, `d_K = ⟨LP1, LP1⟩`, `x_h = ⟨1, HP1⟩`, `l_h = ⟨LP1, HP1⟩`, `h_h = ⟨HP1, HP1⟩`; tier 3 as a steady
 * punch depth `d₀ = 0.5` (`s = d₀·LP1(x)`; `x_s = d₀·c_K`, `l_s = d₀·d_K`, `s_s = d₀²·d_K`, `s_h = d₀·l_h`) with `P_shape = 0.5·P_full` so `k·d₀ = 0.4125` (the 3 dB stated cost at the full slider).
 * `P_full = 1`, `P_low = 0.5`, a session at any rate (the bound is `T4 = 2g*P_full` everywhere, the stored peak unread; `P_high` is still set to 0.85 as the row's presence figure). The lifts are `a = 10^(L/20) − 1` for L = 3, 6, 9 and 11.9 dB (the shelf's own root with
 * `c = 0, d = 1`, `B_t` set so that `R = 1 + a²`). Both tier sets: the lift alone, and the lift with tier 3.
 *
 * **What is asserted and what is reported.** The law proves `(1 + g)·H_t·c ≤ 1` at the shelf's top, so the final level at Nyquist (`LP1 = 0`, `HP1 = 1`) is asserted at most 1. Everything else is REPORTED
 * (the Regent's "at any frequency" is not provable from the law): per row, the maximum of `F(f)` over the whole range (the bass, which BassPrint lifts by design, so it sits above 1 by intent), over the
 * band above the bass (500 Hz to 20 kHz), the frequency at which each peaks, and `F` at 1, 2, 3 and 20 kHz; the largest figure over the band above the bass, and whether it ever exceeds 1, is printed last.
 *
 * TA1: for each lift and tier set, builds the row from the model above, resolves it at notch 10 with the production resolver at the scan's rate (the law has no rate branch), takes `g`, `H_t`, `net`, `a`, `k` from the result,
 * evaluates `F(f)` on 4000 logarithmic points, asserts the Nyquist figure, and prints the worst figures.
 *
 * TA2: whether a BassPrint listener ever hears the compensated treble or upper mids above their own unprocessed level, which L4 first forbade "at no frequency" and which the Regent's G2 ruling ("The term never lifts past dry") narrowed to the term's own gain, the bass shelf's low-mid skirt outside it: the printed figures are the answer, the
 * assertion only the part the law proves.
 *
 * TA3: `memory/proposed/campaign_rite_of_the_bassheads_coda.md` §2 L4 (never past dry), §7 I4, §15 "L4 in every case" and "L4's reach (Logis P2)".
 */
class TemperedUpperLevelReachTest {

    private val fs = 48_000
    private val d0 = 0.5
    private val lp: List<AssayBiquadCoefficients> = ButterworthDesign.lowPass(1, TemperedConstants.SHELF_CORNER_HZ, fs)
    private val hp: List<AssayBiquadCoefficients> = ButterworthDesign.highPass(1, TemperedConstants.UPPER_CORNER_HZ, fs)
    private val kw = LoudnessAccumulator.kWeightingSections(fs)

    private class C(val re: Double, val im: Double)

    private fun lpAt(f: Double) = lp.responseAt(2.0 * PI * f / fs).let { C(it.re, it.im) }
    private fun hpAt(f: Double) = hp.responseAt(2.0 * PI * f / fs).let { C(it.re, it.im) }
    private fun kPower(f: Double) = kw.responseAt(2.0 * PI * f / fs).let { it.re * it.re + it.im * it.im }

    private class Products(val cK: Double, val dK: Double, val xh: Double, val lh: Double, val hh: Double)

    /** The stored inner products of the pink, K-weighted model, on a logarithmic grid over 10 Hz to 22 kHz (unit weight per log step). */
    private fun products(): Products {
        var k0 = 0.0
        var cK = 0.0
        var dK = 0.0
        var xh = 0.0
        var lh = 0.0
        var hh = 0.0
        val steps = 6000
        for (i in 0 until steps) {
            val f = 10.0 * exp(ln(22_000.0 / 10.0) * (i + 0.5) / steps)
            val w = kPower(f)
            val l = lpAt(f)
            val h = hpAt(f)
            k0 += w
            cK += w * l.re
            dK += w * (l.re * l.re + l.im * l.im)
            xh += w * h.re
            lh += w * (l.re * h.re + l.im * h.im)
            hh += w * (h.re * h.re + h.im * h.im)
        }
        return Products(cK / k0, dK / k0, xh / k0, lh / k0, hh / k0)
    }

    private fun rowFor(liftDb: Double, m: Products): TemperedRow {
        val a = 10.0.pow(liftDb / 20.0) - 1.0
        val r = 1.0 + a * a
        return TemperedRow(
            fullPeakDbtp = 0.0, lowBandLevelDb = TemperedConstants.notchTargetDb(10) - 10.0 * log10(r), lowCornerHz = 63.0, lowPeakDbtp = 20.0 * log10(0.5), sourceEnvelopePeakDbtp = -12.0,
            shelfLowCross = 0.0, shelfLowPower = 1.0, shelfLoudnessCross = m.cK, shelfLoudnessPower = m.dK,
            emptyBand40Db = -10.0, emptyBand50Db = 0.0, emptyBand63Db = 2.0, emptyBand80Db = -3.0,
            synthBand40Db = 0.0, synthBand50Db = 0.0, synthBand63Db = 0.0, synthBand80Db = 0.0,
            shapingPeakDbtp = 20.0 * log10(0.5), bandReferenceDb = -20.0,
            shapingLoudnessCross = d0 * m.cK, shapingShelfLoudnessCross = d0 * m.dK, shapingLoudnessPower = d0 * d0 * m.dK,
            scanSampleRateHz = fs,
            upperPeakDbtp = 20.0 * log10(0.85), upperLoudnessCross = m.xh, upperShelfLoudnessCross = m.lh, upperShapingLoudnessCross = d0 * m.lh, upperLoudnessPower = m.hh,
        )
    }

    @Test
    fun `the final level re dry across 20 Hz to 20 kHz, its peak and where it falls, measured on representative rows`() {
        val m = products()
        println("TemperedUpperLevelReachTest model: c_K=${"%.4f".format(m.cK)} d_K=${"%.4f".format(m.dK)} x_h=${"%.4f".format(m.xh)} l_h=${"%.4f".format(m.lh)} h_h=${"%.4f".format(m.hh)}")
        var worstUpper = 0.0
        var worstUpperAt = ""
        var everExceeds = false
        for (liftDb in doubleArrayOf(3.0, 6.0, 9.0, 11.9)) for (withShaping in booleanArrayOf(false, true)) {
            val tiers = if (withShaping) setOf(TemperedTier.LIFT, TemperedTier.SHAPING) else setOf(TemperedTier.LIFT)
            val t = TemperedResolution.resolve(rowFor(liftDb, m), 10, FidelityPolicy.SOURCE_MATCHING, tiers, fs) as TemperedResolution.Tempered
            val credit = 10.0.pow(maxOf(0.0, -t.netLevelDb) / 20.0)
            val low = t.shelfGain + t.shapingGain * d0
            fun level(f: Double): Double {
                val l = lpAt(f)
                val h = hpAt(f)
                val re = 1.0 + low * l.re + t.upperGain * h.re
                val im = low * l.im + t.upperGain * h.im
                return t.headroomLinear * credit * sqrt(re * re + im * im)
            }
            var maxAll = 0.0
            var maxAllAt = 0.0
            var maxUpper = 0.0
            var maxUpperAt = 0.0
            val points = 4000
            for (i in 0 until points) {
                val f = 20.0 * exp(ln(20_000.0 / 20.0) * i / (points - 1))
                val v = level(f)
                if (v > maxAll) { maxAll = v; maxAllAt = f }
                if (f >= 500.0 && v > maxUpper) { maxUpper = v; maxUpperAt = f }
            }
            val nyquistLevel = t.headroomLinear * credit * (1.0 + t.upperGain)
            val tag = "lift +$liftDb dB${if (withShaping) " + tier 3" else ""}"
            println(
                "  $tag: a=${"%.4f".format(t.shelfGain)} k·d0=${"%.4f".format(t.shapingGain * d0)} g=${"%.4f".format(t.upperGain)} H_t=${"%.4f".format(t.headroomLinear)} net=${"%.3f".format(t.netLevelDb)} dB credit=${"%.4f".format(credit)}; " +
                    "F max over 20 Hz-20 kHz ${"%.4f".format(maxAll)} at ${"%.0f".format(maxAllAt)} Hz (the bass, lifted by design); F max over 500 Hz-20 kHz ${"%.4f".format(maxUpper)} at ${"%.0f".format(maxUpperAt)} Hz; " +
                    "F(1k)=${"%.4f".format(level(1000.0))} F(2k)=${"%.4f".format(level(2000.0))} F(3k)=${"%.4f".format(level(3000.0))} F(20k)=${"%.4f".format(level(20000.0))} F(Nyquist)=${"%.6f".format(nyquistLevel)}",
            )
            assertTrue("$tag: the term is in force", t.upperGain > 0.0)
            assertTrue("$tag: at the shelf's top the law proves (1 + g)·H_t·c <= 1; got $nyquistLevel", nyquistLevel <= 1.0 + 1e-9)
            if (maxUpper > worstUpper) { worstUpper = maxUpper; worstUpperAt = "$tag at ${"%.0f".format(maxUpperAt)} Hz" }
            if (maxUpper > 1.0 + 1e-9) everExceeds = true
        }
        println("TemperedUpperLevelReachTest: the largest final level re dry over 500 Hz-20 kHz across the rows is $worstUpper (${"%.3f".format(20.0 * log10(worstUpper))} dB) at $worstUpperAt; exceeds 1 on some row: $everExceeds")
    }
}
