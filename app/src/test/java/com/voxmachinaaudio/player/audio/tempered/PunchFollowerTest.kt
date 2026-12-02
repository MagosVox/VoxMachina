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

package com.voxmachinaaudio.player.audio.tempered

import com.voxmachinaaudio.player.audio.assay.AssayCascade
import com.voxmachinaaudio.player.audio.assay.ButterworthDesign
import com.voxmachinaaudio.player.audio.assay.TruePeakInterpolator
import com.voxmachinaaudio.player.audio.assay.ZeroInputDecay
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.sin

/**
 * Tier 3's follower (Basshead's Benediction G3a, execution doc §5.4-0, "The shaper's follower"): the punch path of
 * the bench's `render.shaper_d` streamed, against the bench on a synthetic kick pattern at 44.1 and 96 kHz (fixture
 * `tempered/g3a_golden_vectors.json`, "follower", from `tools/tempered_bench/g3a_golden.py`). The fixture carries
 * the two DECLARED production rules (the causal return to full rate, one decimated period behind the bench's
 * interpolation; the slow follower seeded from the fast one at the first update) and the raw bench's distance from
 * them.
 *
 * TA1: the decimation factor is `round(fs/4000)`; `d` matches the fixture sample for sample; `d` never exceeds
 * `d_max` and is 0 on silence (the −30 dBFS gate); the true peak of `d·LP1(x)` (the scan's `P_shape` at k = 1)
 * matches; a reset restores the from-rest sequence exactly; the settle window (G3b) is the derivation the class KDoc
 * states, at every family rate, and its two pinned premises hold at each: the chain's impulse-response ℓ1 norm sits
 * under `PUNCH_CHAIN_L1_SUPREMUM`, and the impulse tail past the band term's frame is under 1e-3 of the norm.
 * TA2: the shaping the stage will add rides the onset envelope the bench's listening sittings heard, and `P_shape`,
 * which tier 3's `k` is solved from, is that envelope's figure.
 * TA3: `d` within 1e-7 dB (the same double arithmetic; the Butterworth sections differ only in form); `P_shape`
 * within 1e-4 dB.
 */
class PunchFollowerTest {

    private val vectors: List<JsonObject> = run {
        val text = requireNotNull(javaClass.classLoader?.getResource("tempered/g3a_golden_vectors.json")) {
            "fixture tempered/g3a_golden_vectors.json missing"
        }.readText()
        Json.parseToJsonElement(text).jsonObject["follower"]!!.jsonArray.map { it.jsonObject }
    }

    /** `g3a_golden.kick_signal`: a 440 Hz bed with four decaying 60 Hz hits; channels x and 0.9·x; float32 rounding. */
    private fun kick(fs: Int, seconds: Double): Array<DoubleArray> {
        val n = (seconds * fs).toInt()
        val hits = doubleArrayOf(0.3, 0.9, 1.4, 2.0)
        val x = DoubleArray(n) { i ->
            val t = i.toDouble() / fs
            var v = 0.05 * sin(2.0 * PI * 440.0 * t)
            for (h0 in hits) if (t >= h0) v += 0.8 * exp(-(t - h0) / 0.08) * sin(2.0 * PI * 60.0 * (t - h0))
            v
        }
        return arrayOf(DoubleArray(n) { x[it].toFloat().toDouble() }, DoubleArray(n) { (0.9 * x[it]).toFloat().toDouble() })
    }

    @Test
    fun `the follower reproduces the fixture's d and P_shape on both rates`() {
        for (v in vectors) {
            val fs = v["fs"]!!.jsonPrimitive.int
            val x = kick(fs, v["seconds"]!!.jsonPrimitive.double)
            val stride = v["stride"]!!.jsonPrimitive.int
            val golden = v["d_sampled"]!!.jsonArray.map { it.jsonPrimitive.double }
            val follower = PunchFollower(fs)
            assertEquals("decimation at $fs", v["dec"]!!.jsonPrimitive.int, follower.decimation)
            val lp1 = Array(2) { AssayCascade(ButterworthDesign.lowPass(1, TemperedConstants.SHELF_CORNER_HZ, fs)) }
            val tp = Array(2) { TruePeakInterpolator() }
            var peak = 0.0
            var dMax = 0.0
            for (i in x[0].indices) {
                val d = follower.process((x[0][i] + x[1][i]) / 2.0)
                assertTrue("d within [0, d_max] at $i: $d", d >= 0.0 && d <= TemperedConstants.D_MAX_DB)
                dMax = max(dMax, d)
                if (i % stride == 0) assertEquals("d at $fs @$i", golden[i / stride], d, D_TOL)
                for (c in 0..1) peak = max(peak, tp[c].push(d * lp1[c].process(x[c][i])))
            }
            assertEquals("max d at $fs", v["d_max"]!!.jsonPrimitive.double, dMax, D_TOL)
            assertEquals("P_shape at $fs", v["lp1_shaped_peak_dbtp"]!!.jsonPrimitive.double, 20.0 * log10(peak), 1e-4)
            println("PunchFollowerTest: at $fs Hz the raw bench (non-causal interp, slow from 0) differs from the shifted production rule by at most ${v["bench_shifted_max_abs_diff"]!!.jsonPrimitive.double} dB")
        }
    }

    @Test
    fun `silence gives no shaping, and a reset restores the from-rest sequence`() {
        val fs = 48_000
        val quiet = PunchFollower(fs)
        for (i in 0 until fs) assertEquals(0.0, quiet.process(1e-4 * sin(2.0 * PI * 60.0 * i / fs)), 0.0)

        val x = kick(fs, 1.0)
        val f = PunchFollower(fs)
        val first = DoubleArray(x[0].size) { f.process((x[0][it] + x[1][it]) / 2.0) }
        assertTrue("the kicks shape: max d = ${first.max()}", first.max() > 3.0)
        f.reset(0L)
        for (i in first.indices) assertEquals("after reset @$i", first[i], f.process((x[0][i] + x[1][i]) / 2.0), 0.0)
    }

    /**
     * The window (the class KDoc): `ceil(60 dB / −ln r + 0.150·ln(‖h‖₁ / (0.01·1e-4))·fs)`; by hand at 48 kHz the
     * band term is 3125 frames (65.1 ms) and the gap term `7200·ln(1.6415e6)` = 103,040.1, so 106,165 frames
     * (2.212 s); 97,539 at 44.1 kHz. The premises: the chain's ℓ1 norm walked from an impulse sits under the pinned
     * supremum at every family rate (1.639816 at 8 kHz is the largest), and the impulse tail past the band term's
     * frame is under 1e-3 of the norm (measured 8.0e-4).
     */
    @Test
    fun `the settle window is the band decay then the memory gap's fall from the l1 ceiling to 1 percent of the slow floor, at every family rate`() {
        var worstL1 = 0.0
        var worstTail = 0.0
        for (fs in intArrayOf(8_000, 32_000, 44_100, 48_000, 96_000, 192_000, 384_000, 768_000)) {
            val f = PunchFollower(fs)
            val dec = f.decimation
            val band = ButterworthDesign.bandPass(TemperedConstants.PUNCH_BAND_ORDER, TemperedConstants.PUNCH_BAND_LOW_HZ, TemperedConstants.PUNCH_BAND_HIGH_HZ, fs)
            var r = ZeroInputDecay.dominantRadius(band)
            if (dec > 1) r = max(r, ZeroInputDecay.dominantRadius(ButterworthDesign.lowPass(TemperedConstants.PUNCH_ANTI_ALIAS_ORDER, TemperedConstants.PUNCH_ANTI_ALIAS_RATIO * fs / dec, fs)))
            val bandTerm = ln(1000.0) / -ln(r)
            val gapS = TemperedConstants.PUNCH_RELEASE_SLOW_S * ln(TemperedConstants.PUNCH_CHAIN_L1_SUPREMUM / (0.01 * TemperedConstants.PUNCH_SLOW_FLOOR))
            val expected = ceil(bandTerm + gapS * fs).toInt()
            assertEquals("settle at $fs", expected, f.settleFrames)
            if (fs == 48_000) assertEquals(106_165, f.settleFrames)
            if (fs == 44_100) assertEquals(97_539, f.settleFrames)
            val ms = 1000.0 * f.settleFrames / fs
            assertTrue("the window is about 2.2 s: $ms ms at $fs", ms > 2_150.0 && ms < 2_300.0)
            // The premises, from the chain's impulse response: l1 under the supremum; the tail past the band term under 1e-3.
            val chain = AssayCascade(f.chainSections)
            val n = (1.5 * fs).toInt()
            val mags = DoubleArray(n) { i -> abs(chain.process(if (i == 0) 1.0 else 0.0)) }
            val l1 = mags.sum()
            var tail = 0.0
            for (i in ceil(bandTerm).toInt() until n) tail += mags[i]
            assertTrue("fs=$fs: the chain's l1 norm $l1 sits under the pinned supremum", l1 <= TemperedConstants.PUNCH_CHAIN_L1_SUPREMUM)
            assertTrue("fs=$fs: the impulse tail past the band term is under 1e-3 of the norm: ${tail / l1}", tail / l1 <= 1e-3)
            worstL1 = max(worstL1, l1)
            worstTail = max(worstTail, tail / l1)
            if (fs == 48_000) println("PunchFollowerTest: settle window ${f.settleFrames} frames at 48 kHz (${"%.1f".format(ms)} ms; band term ${"%.1f".format(1000.0 * bandTerm / fs)} ms at τ ${"%.2f".format(-1000.0 / (fs * ln(r)))} ms; gap term ${"%.3f".format(gapS)} s)")
        }
        println("PunchFollowerTest: chain l1 norm worst ${"%.6f".format(worstL1)} (pinned ${TemperedConstants.PUNCH_CHAIN_L1_SUPREMUM}); impulse tail past the band term worst ${"%.2e".format(worstTail)} of the norm")
        assertEquals("Δd by hand: 20·log10(1.01)", 0.0864275, TemperedConstants.SHAPING_SETTLE_RESIDUAL_D_DB, 1e-7)
    }

    /**
     * The Errant's three stimuli (G3b cure pass, `errant_g3b.py`, `_b.py`, `_c.py`): (A) a 60 Hz bass at 0.5 fading
     * in over 1.5 s that stops dead at 5 s, then −26 dB 55 Hz kicks at 6, 6.5 and 7 s; (B) the same bass at a quarter
     * level stepping to full at 5 s; (C) a 55 Hz kick train every 0.5 s. Mono, 8 s, at [fs].
     */
    private fun errantStimulus(kind: Char, fs: Int): DoubleArray {
        val n = 8 * fs
        return DoubleArray(n) { i ->
            val t = i.toDouble() / fs
            when (kind) {
                'A' -> {
                    var v = (if (t < 5.0) (t / 1.5).coerceAtMost(1.0) else 0.0) * 0.5 * sin(2.0 * PI * 60.0 * t)
                    for (t0 in doubleArrayOf(6.0, 6.5, 7.0)) if (t >= t0 && t < t0 + 0.12) v += 0.05 * sin(2.0 * PI * 55.0 * (t - t0)) * exp(-(t - t0) / 0.04)
                    v
                }
                'B' -> (t / 1.5).coerceAtMost(1.0) * (if (t < 5.0) 0.25 else 1.0) * 0.5 * sin(2.0 * PI * 60.0 * t)
                else -> {
                    var v = 0.0
                    var t0 = 0.5
                    while (t0 < 7.8) {
                        if (t >= t0 && t < t0 + 0.25) v += 0.5 * sin(2.0 * PI * 55.0 * (t - t0)) * exp(-(t - t0) / 0.06)
                        t0 += 0.5
                    }
                    v
                }
            }
        }
    }

    /**
     * The Errant's (1), G3b: `Δd`'s derivation assumes the stage's follower samples the same frames the scan's did.
     * With the phase aligned to the track's frame at the reset ([PunchFollower.reset]), the follower restarted at
     * every one of the `dec` offsets past 2.0 s (2.2 s for the kick train) sits within `Δd` of the uninterrupted run
     * once the settle window has passed, on all three of the Errant's stimuli at 44.1 and 48 kHz; the UNALIGNED
     * residual (the phase restarted at 0, what the stage did before the cure, and what a session resampling across
     * rate families cannot avoid) is reported beside it, not asserted.
     */
    @Test
    fun `after an aligned mid-track reset d sits within the settle residual of the uninterrupted run at every decimation offset`() {
        var worstAligned = 0.0
        var worstUnaligned = 0.0
        var at = ""
        val perRate = StringBuilder()
        for (fs in intArrayOf(44_100, 48_000)) {
            val reference = PunchFollower(fs)
            val dec = reference.decimation
            val settle = reference.settleFrames
            for (kind in charArrayOf('A', 'B', 'C')) {
                val x = errantStimulus(kind, fs)
                val scan = DoubleArray(x.size) { reference.process(x[it]) }
                reference.reset(0L)
                val base = ((if (kind == 'C') 2.2 else 2.0) * fs).toInt()
                for (offset in 0 until dec) {
                    val n0 = base + offset
                    for (aligned in booleanArrayOf(true, false)) {
                        val f = PunchFollower(fs)
                        f.reset(if (aligned) n0.toLong() else 0L)
                        var gap = 0.0
                        for (i in n0 until x.size) {
                            val d = f.process(x[i])
                            if (i - n0 >= settle) gap = max(gap, abs(d - scan[i]))
                        }
                        if (aligned) {
                            if (gap > worstAligned) { worstAligned = gap; at = "fs=$fs kind=$kind offset=$offset" }
                        } else worstUnaligned = max(worstUnaligned, gap)
                    }
                }
            }
            perRate.append(" fs=$fs (dec $dec): aligned ${"%.4f".format(worstAligned)} dB, unaligned ${"%.3f".format(worstUnaligned)} dB;")
        }
        println("PunchFollowerTest Δd at every offset after the window:$perRate worst aligned $worstAligned dB at $at (Δd ${TemperedConstants.SHAPING_SETTLE_RESIDUAL_D_DB}); worst unaligned $worstUnaligned dB (REPORTED)")
        assertTrue("aligned, the residual sits within Δd: $worstAligned dB at $at", worstAligned <= TemperedConstants.SHAPING_SETTLE_RESIDUAL_D_DB)
    }

    @Test
    fun `the reset sets the decimation phase to the track's frame modulo the decimation`() {
        val fs = 48_000
        val x = kick(fs, 1.0)
        // Restarted inside the first kick at a frame that is not a multiple of dec: the output's first visible change
        // comes one frame after an update (the update writes `current`; the ramp toward it starts on the next frame),
        // and the updates fall on the track's frames ≡ 0 (mod dec), the scan's grid, not on the restart's own.
        val n0 = 16_807
        val f = PunchFollower(fs)
        assertEquals(7, n0 % f.decimation)
        f.reset(n0.toLong())
        var firstChangeAt = -1
        var previous = 0.0
        for (i in n0 until n0 + 20 * f.decimation) {
            val d = f.process((x[0][i] + x[1][i]) / 2.0)
            if (firstChangeAt < 0 && d != previous) firstChangeAt = i
            previous = d
        }
        assertTrue("the kick moves d within twenty updates", firstChangeAt >= 0)
        assertEquals("the first ramp starts one frame past a track frame ≡ 0 (mod dec)", 1, firstChangeAt % f.decimation)
    }

    private companion object {
        const val D_TOL = 1e-7
    }
}
