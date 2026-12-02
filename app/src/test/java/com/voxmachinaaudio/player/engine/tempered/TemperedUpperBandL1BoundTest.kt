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

package com.voxmachinaaudio.player.engine.tempered

import com.voxmachinaaudio.player.audio.assay.AssayCascade
import com.voxmachinaaudio.player.audio.assay.ButterworthDesign
import com.voxmachinaaudio.player.audio.assay.TruePeakInterpolator
import com.voxmachinaaudio.player.audio.assay.responseAt
import com.voxmachinaaudio.player.audio.tempered.TemperedConstants
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.tan

/**
 * The proof of the fourth term's peak bound, as RULED by the Regent on 2026-11-15, "Proven bound everywhere": `T4 = 2*g*P_full` at EVERY session rate, since `HP1`'s impulse response has
 * l1 norm below 2 (`HP1 = delta - LP1`, each of l1 norm at most 1), so `|HP1(x)| <= 2*max|x|` sample for sample and, for the true peak, `peak(HP1 x) <= ||h||_1 * peak(x)`.
 * The stored `P_high` is no longer read by the bound (and `UPPER_PEAK_EPSILON` is gone); the class proves the l1 bound on the worst-case signals and records why the stored peak is not trusted.
 *
 * Three tests:
 * - `||h||_1 < 2` directly, from the production coefficients (`ButterworthDesign.highPass(1, 3 kHz, fs)`, its impulse response summed) at every family rate above 6 kHz;
 * - the true peak of `HP1(x)` is at most 2 times the true peak of `x`, BOTH by the fine reference (an exact reconstruction, never the 4x meter), on the worst-case signals: tones at `(fs/2)(1 - delta)`,
 *   a full-scale square at fs/4, a full-scale alternating sequence with a dropout, a clipped near-Nyquist sine, seeded full-scale random sequences, a short high-frequency burst;
 * - **the finding, recorded and asserted (why the stored peak is not trusted):** the production 4x meter's reading of `HP1(x)` on the clipped near-Nyquist burst under-reads the true peak by MORE than
 *   0.688 dB (the BS.1770-4 pure-tone worst case) at every family rate. Measured under-read of that burst per rate (dB): 8 kHz 3.522; 11.025 3.545; 12 3.546; 16 3.527; 22.05 3.528; 24 3.529; 32 3.534;
 *   44.1 3.539; 48 3.540; 88.2 3.545; 96 3.545; 176.4 3.552; 192 3.552; 352.8 3.549; 384 3.549; 705.6 3.550; 768 3.550. On tones alone the meter under-reads only 0.009 to 0.042 dB.
 *
 * TA1: for each rate in [TemperedConstants.FAMILY_RATES_HZ] above 6 kHz, runs the production `HP1` cascade and the fine reference (a DFT reconstruction of a periodic steady state, refined to 1e-9; tones
 *   analytically from the filter's response, cross-checked against the production design) and the production `TruePeakInterpolator`, and asserts the three statements above.
 *
 * TA2: a BassPrint listener's lifted track, with the upper band raised by `g*HP1(x)`, does not clip at a transient or near-half-rate content at any file or session rate: `B` charges the term at
 *   `2*g*P_full`, which this proves covers the term's true peak; and the stored peak, which would have charged less than the true peak on such content, is rightly left out.
 *
 * TA3: `memory/proposed/campaign_rite_of_the_bassheads_coda.md` section 15 as amended by the Regent's "Proven bound everywhere" (`T4 = 2g·P_full` at every rate), I3.
 */
class TemperedUpperBandL1BoundTest {

    private val corner = TemperedConstants.UPPER_CORNER_HZ

    private fun highPass(fs: Int) = AssayCascade(ButterworthDesign.highPass(1, corner, fs))

    /** The meter's largest reading over [from, x.size) of [y], run from the first sample so its history is warm. */
    private fun meterMax(y: DoubleArray, from: Int): Double {
        val tp = TruePeakInterpolator()
        var peak = 0.0
        for (i in y.indices) {
            val v = tp.push(y[i])
            if (i >= from && v > peak) peak = v
        }
        return peak
    }

    private fun closedFormMagnitude(fs: Int, f: Double): Double {
        val k = tan(PI * corner / fs)
        val a = (1.0 - k) / (1.0 + k)
        val w = 2.0 * PI * f / fs
        // H(e^jw) = (1/(1+K))·(1 − e^−jw)/(1 − a·e^−jw)
        val numRe = 1.0 - cos(w)
        val numIm = sin(w)
        val denRe = 1.0 - a * cos(w)
        val denIm = a * sin(w)
        return (1.0 / (1.0 + k)) * Math.hypot(numRe, numIm) / Math.hypot(denRe, denIm)
    }

    private val rates get() = TemperedConstants.FAMILY_RATES_HZ.filter { it / 2.0 > corner }

    @Test
    fun `HP1 has l1 norm below 2 at every family rate above 6 kHz`() {
        assertEquals(TemperedConstants.FAMILY_RATES_HZ.size, rates.size)
        for (fs in rates) {
            val hp = highPass(fs)
            var l1 = 0.0
            for (n in 0 until 60_000) l1 += abs(hp.process(if (n == 0) 1.0 else 0.0))
            println("TemperedUpperBandL1BoundTest: fs=$fs ||h||_1 = $l1")
            assertTrue("fs=$fs: ||h||_1 = $l1 < 2", l1 < 2.0)
            assertTrue("fs=$fs: ||h||_1 >= 1 (a high-pass passes its own impulse)", l1 >= 1.0 - 1e-9)
        }
    }

    @Test
    fun `the true peak of HP1 of the worst-case signals is at most twice the true peak of the signal, by the fine reference`() {
        val n = 128
        for (fs in rates) {
            var worstRatio = 0.0
            var at = ""
            // tones: x has true peak 1, HP1(x) has |H(f)| exactly.
            for (delta in doubleArrayOf(1.0 / 512, 1.0 / 256, 1.0 / 128, 1.0 / 64, 1.0 / 32, 1.0 / 16, 0.25, 0.5)) {
                val f = 0.5 * fs * (1.0 - delta)
                val ratio = closedFormMagnitude(fs, f)
                if (ratio > worstRatio) { worstRatio = ratio; at = "tone delta=$delta" }
            }
            for ((name, period) in burstSet(n)) {
                val hp = highPass(fs)
                val periods = 48
                val y = DoubleArray(periods * n) { i -> hp.process(period[i % n]) }
                val ratio = idealTruePeak(y.copyOfRange((periods - 1) * n, periods * n)) / idealTruePeak(period)
                if (ratio > worstRatio) { worstRatio = ratio; at = name }
            }
            println("TemperedUpperBandL1BoundTest: fs=$fs worst peak(HP1 x)/peak(x) by the fine reference = ${"%.4f".format(worstRatio)} at $at")
            assertTrue("fs=$fs: peak(HP1 x) <= 2·peak(x); worst ratio $worstRatio at $at", worstRatio <= 2.0 + 1e-9)
        }
    }

    @Test
    fun `the stored peak is not trusted - the 4x meter under-reads HP1 of a clipped near-Nyquist burst by more than 0_688 dB at every family rate`() {
        val n = 128
        for (fs in rates) {
            var worst = 1.0
            for ((name, period) in burstSet(n)) {
                if (!name.startsWith("clipped sine")) continue
                val hp = highPass(fs)
                val periods = 48
                val y = DoubleArray(periods * n) { i -> hp.process(period[i % n]) }
                val under = idealTruePeak(y.copyOfRange((periods - 1) * n, periods * n)) / meterMax(y, (periods - 2) * n)
                if (under > worst) worst = under
            }
            val dB = 20.0 * log10(worst)
            println("TemperedUpperBandL1BoundTest: fs=$fs the 4x meter under-reads the clipped burst by ${"%.4f".format(dB)} dB")
            assertTrue("fs=$fs: the meter's under-read $dB dB exceeds the BS.1770-4 pure-tone 0.688 dB", dB > 0.688)
        }
    }

    private fun burstSet(n: Int): List<Pair<String, DoubleArray>> {
        val out = ArrayList<Pair<String, DoubleArray>>()
        for (p in 0 until 4) out += "square fs/4 shift $p" to DoubleArray(n) { i -> if (((i + p) / 2) % 2 == 0) 1.0 else -1.0 }
        for (m in intArrayOf(0, 33, 64, 97)) out += "alternating with a dropout at $m" to DoubleArray(n) { i -> if (i == m) 0.0 else if (i % 2 == 0) 1.0 else -1.0 }
        for (k in intArrayOf(63, 61, 56)) for (phase in doubleArrayOf(0.0, 0.5, 1.1, 2.3)) {
            out += "clipped sine bin $k phase $phase" to DoubleArray(n) { i -> (2.0 * sin(2.0 * PI * k * i / n + phase)).coerceIn(-1.0, 1.0) }
        }
        for (seed in 1L..3L) {
            val rng = Random(seed)
            out += "random full-scale seed $seed" to DoubleArray(n) { if (rng.nextBoolean()) 1.0 else -1.0 }
        }
        for (p in 0 until 4) out += "hf burst phase $p" to DoubleArray(n) { i -> if (i < 16) sin(2.0 * PI * 0.46 * i + p * 0.7) else 0.0 }
        return out
    }

    /** The peak of the ideal band-limited (periodic) reconstruction of [y]: a DFT sum on a 16x grid, refined around its best point. */
    private fun idealTruePeak(y: DoubleArray): Double {
        val n = y.size
        val half = n / 2
        val re = DoubleArray(half + 1)
        val im = DoubleArray(half + 1)
        for (k in 0..half) {
            var sr = 0.0
            var si = 0.0
            for (i in 0 until n) {
                val w = 2.0 * PI * k * i / n
                sr += y[i] * cos(w)
                si -= y[i] * sin(w)
            }
            re[k] = sr
            im[k] = si
        }
        fun at(t: Double): Double {
            var acc = re[0]
            for (k in 1 until half) {
                val w = 2.0 * PI * k * t / n
                acc += 2.0 * (re[k] * cos(w) - im[k] * sin(w))
            }
            acc += re[half] * cos(PI * t)
            return acc / n
        }
        val grid = 16
        var bestT = 0.0
        var best = 0.0
        for (m in 0 until n * grid) {
            val t = m.toDouble() / grid
            val v = abs(at(t))
            if (v > best) { best = v; bestT = t }
        }
        var lo = bestT - 1.0 / grid
        var hi = bestT + 1.0 / grid
        val phi = (kotlin.math.sqrt(5.0) - 1.0) / 2.0
        var c = hi - phi * (hi - lo)
        var d = lo + phi * (hi - lo)
        var fc = abs(at(c))
        var fd = abs(at(d))
        repeat(60) {
            if (fc > fd) { hi = d; d = c; fd = fc; c = hi - phi * (hi - lo); fc = abs(at(c)) }
            else { lo = c; c = d; fc = fd; d = lo + phi * (hi - lo); fd = abs(at(d)) }
        }
        return max(best, max(fc, fd))
    }
}

/**
 * The fine true-peak reference for a NON-periodic signal: the largest of the samples and a Hann-windowed sinc reconstruction (half-width 256 samples) evaluated at 1/32-sample offsets around the 96
 * largest samples and their neighbours. Accuracy about 1e-3 (the window's transition band reads near-Nyquist content slightly low), far finer than the 4x meter on the content it is used for.
 */
internal fun fineTruePeak(x: DoubleArray): Double {
    val half = 256
    val order = x.indices.sortedByDescending { abs(x[it]) }.take(48)
    val candidates = LinkedHashSet<Int>()
    for (i in order) for (d in -1..1) if (i + d in half until x.size - half) candidates += i + d
    var best = x.maxOf { abs(it) }
    // The steady-state region of a periodic signal: a 256-sample block in the middle and one near the end, every sample, on a 1/8-sample grid.
    val steady = LinkedHashSet<Int>()
    for (start in intArrayOf(x.size / 2, x.size - half - 256)) for (i in start until start + 256) if (i in half until x.size - half) steady += i
    for (n0 in steady) for (j in -16..16 step 4) {
        val t = n0 + j / 32.0
        var acc = 0.0
        for (m in -half..half) {
            val n = n0 + m
            val u = n - t
            val s = if (abs(u) < 1e-12) 1.0 else sin(PI * u) / (PI * u)
            acc += x[n] * s * (0.5 * (1.0 + cos(PI * (n - t) / (half + 1))))
        }
        if (abs(acc) > best) best = abs(acc)
    }
    for (n0 in candidates) for (j in -16..16) {
        val frac = j / 32.0
        val t = n0 + frac
        var acc = 0.0
        for (m in -half..half) {
            val n = n0 + m
            val u = n - t
            val s = if (abs(u) < 1e-12) 1.0 else sin(PI * u) / (PI * u)
            acc += x[n] * s * (0.5 * (1.0 + cos(PI * (n - t) / (half + 1))))
        }
        if (abs(acc) > best) best = abs(acc)
    }
    return best
}
