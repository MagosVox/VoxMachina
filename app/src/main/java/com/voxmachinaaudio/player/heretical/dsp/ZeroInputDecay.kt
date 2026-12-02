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

// MIRROR: copied from audio/assay/ZeroInputDecay.kt per charter.H1.
// Diff on any change to the engine's stage: the DspParityTest goldens and the register pin the pair.
package com.voxmachinaaudio.player.heretical.dsp

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.sqrt

/**
 * The ring-out a Direct Form I cascade still owes from its LIVE state (the end-of-queue flush owes the ring what the stage's filters actually hold at that moment,
 * down to one 24-bit LSB, never a worst-case bound).
 *
 * With the input at zero from now on, a cascade's output is its zero-input response, a sum over its poles
 * `y(n) = Σ_k γ_k·λ_k^n`, linear in the state. In `w = z⁻¹` each section's own-state response is
 * `N_i(w) / D_i(w)` with `D_i(w) = 1 + a1·w + a2·w²` and, for Direct Form I, `N_i(w) = y_i(0) + (b2·x1 − a2·y1)·w`
 * where `y_i(0) = b1·x1 + b2·x2 − a1·y1 − a2·y2` (its first output on a zero input; from the third output on the
 * recursion is homogeneous). By linearity the cascade's response is `Σ_i N_i(w)·Π_{j>i} B_j(w) / Π_{j≥i} D_j(w)`,
 * and the residue at a pole `w_k` of section `m` (`λ_k = 1/w_k`) gives
 * `γ_k = −λ_k·[Σ_{i≤m} N_i(w_k)·Π_{j>i} B_j(w_k) / Π_{j≥i, j≠m} D_j(w_k)] / D_m'(w_k)`, `D_m'(w) = a1 + 2·a2·w`.
 * Then `|y(n)| ≤ Σ_k |γ_k|·r_k^n` with `r_k = |λ_k|`: exact per mode, conservative only where modes cancel, so the
 * frames until the sum falls below a threshold are a bound on the ring-out that follows the live state closely (the
 * stage's proof walks the actual response against it). Poles are taken as distinct, as every Butterworth
 * design and all-pass pair here has them; a non-finite result, or a pure-FIR section, is reported as such (`-1`) and the
 * caller walks instead. Only a LINEAR
 * cascade is read this way: the synthesiser's divider is not linear, so the stage walks the composite fronts' (the source
 * band then each all-pass branch) own decay down to where the divider can no longer matter (`|out| ≤ A`) and reads the
 * post-filter alone. A first-order all-pass pair folded into one biquad with two distinct real poles is read as any
 * second-order section is (`SubOctaveSynthesiserTest` pins it against the walked response).
 *
 * One instance per owner, sized once for its longest cascade: nothing here allocates after construction.
 */
internal class ZeroInputDecay(maxSections: Int) {
    private val capacity = 2 * maxSections

    /** `|γ_k|` and `r_k` of the last [modes] call, valid for `0 until count`. */
    val amplitude = DoubleArray(capacity)
    val radius = DoubleArray(capacity)
    var count = 0
        private set

    // Per-section complex values at the pole in hand: B_j(w), D_j(w), N_i(w).
    private val bRe = DoubleArray(maxSections)
    private val bIm = DoubleArray(maxSections)
    private val dRe = DoubleArray(maxSections)
    private val dIm = DoubleArray(maxSections)
    private val nRe = DoubleArray(maxSections)
    private val nIm = DoubleArray(maxSections)
    private val sections = arrayOfNulls<AssayBiquad>(maxSections)

    /** `Σ_k |γ_k|`: the modal bound on the response's very next sample and on every sample after it. */
    val sum: Double
        get() {
            var s = 0.0
            for (k in 0 until count) s += amplitude[k]
            return s
        }

    /**
     * The modes of [cascade]'s zero-input response from its live state. Returns the mode count; `-1` when a pole pair
     * coincides or the arithmetic failed (see the class KDoc).
     */
    fun modes(cascade: AssayCascade): Int = modes(cascade.stages)

    /**
     * The same read over an explicit chain of [stages] in signal order, which may share their sections with other
     * cascades: tier 2's composite fronts (the source band, then one of the divider's all-pass branches) are built
     * from the live sections, so their state is never copied.
     */
    fun modes(stages: Array<AssayBiquad>): Int {
        var n = 0
        for (s in stages) sections[n++] = s
        count = 0
        for (m in 0 until n) {
            val c = sections[m]!!.coefficients
            if (c.a2 == 0.0) {
                // A pure-FIR section has no pole, and its two taps are not a mode: nothing here reads it, so the
                // caller walks (no design in the Engine's chains is one).
                if (c.a1 == 0.0) return fail()
                if (!residueAt(-1.0 / c.a1, 0.0, m, n)) return fail()
            } else {
                val disc = c.a1 * c.a1 - 4.0 * c.a2
                if (disc < 0.0) {
                    val re = -c.a1 / (2.0 * c.a2)
                    val im = sqrt(-disc) / (2.0 * c.a2)
                    if (!residueAt(re, im, m, n) || !residueAt(re, -im, m, n)) return fail()
                } else {
                    val root = sqrt(disc)
                    if (!residueAt((-c.a1 + root) / (2.0 * c.a2), 0.0, m, n) || !residueAt((-c.a1 - root) / (2.0 * c.a2), 0.0, m, n)) return fail()
                }
            }
        }
        return count
    }

    private fun fail(): Int {
        count = 0
        return -1
    }

    /** The residue of the chain's response at the pole `w = (wRe, wIm)` of section [m]; false when not finite. */
    private fun residueAt(wRe: Double, wIm: Double, m: Int, n: Int): Boolean {
        // Evaluate every section's B(w), D(w) and own-state N(w) at this pole.
        val w2Re = wRe * wRe - wIm * wIm
        val w2Im = 2.0 * wRe * wIm
        for (j in 0 until n) {
            val s = sections[j]!!
            val c = s.coefficients
            bRe[j] = c.b0 + c.b1 * wRe + c.b2 * w2Re
            bIm[j] = c.b1 * wIm + c.b2 * w2Im
            dRe[j] = 1.0 + c.a1 * wRe + c.a2 * w2Re
            dIm[j] = c.a1 * wIm + c.a2 * w2Im
            val y0 = c.b1 * s.x1 + c.b2 * s.x2 - c.a1 * s.y1 - c.a2 * s.y2
            val n1 = c.b2 * s.x1 - c.a2 * s.y1
            nRe[j] = y0 + n1 * wRe
            nIm[j] = n1 * wIm
        }
        // Σ_{i≤m} N_i · Π_{j>i} B_j / Π_{j≥i, j≠m} D_j
        var totRe = 0.0
        var totIm = 0.0
        for (i in 0..m) {
            var tRe = nRe[i]
            var tIm = nIm[i]
            for (j in i + 1 until n) {
                val r = tRe * bRe[j] - tIm * bIm[j]
                tIm = tRe * bIm[j] + tIm * bRe[j]
                tRe = r
            }
            for (j in i until n) {
                if (j == m) continue
                val den = dRe[j] * dRe[j] + dIm[j] * dIm[j]
                if (den == 0.0) return false
                val r = (tRe * dRe[j] + tIm * dIm[j]) / den
                tIm = (tIm * dRe[j] - tRe * dIm[j]) / den
                tRe = r
            }
            totRe += tRe
            totIm += tIm
        }
        // γ = −λ · tot / D_m'(w), λ = 1/w.
        val cm = sections[m]!!.coefficients
        val dpRe = cm.a1 + 2.0 * cm.a2 * wRe
        val dpIm = 2.0 * cm.a2 * wIm
        val wAbs2 = wRe * wRe + wIm * wIm
        val dpAbs2 = dpRe * dpRe + dpIm * dpIm
        if (wAbs2 == 0.0 || dpAbs2 == 0.0) return false
        val gamma = hypot(totRe, totIm) / (sqrt(wAbs2) * sqrt(dpAbs2))
        val r = 1.0 / sqrt(wAbs2)
        if (!gamma.isFinite() || !r.isFinite() || r >= 1.0) return false
        amplitude[count] = gamma
        radius[count] = r
        count++
        return true
    }

    /**
     * The smallest `n` with `Σ_k |γ_k|·r_k^n < threshold` for the modes in hand (0 when already below): the frames
     * after which the chain's zero-input response stays below [threshold] for good.
     */
    fun framesUntilBelow(threshold: Double): Int {
        val total = sum
        if (!(total >= threshold)) return 0
        var rMax = 0.0
        for (k in 0 until count) if (radius[k] > rMax) rMax = radius[k]
        if (rMax <= 0.0) return 0
        // Σ|γ|·r^n ≤ Σ|γ|·rMax^n, so the dominant-radius figure is an upper bound; bisect below it.
        var hi = ceil(ln(threshold / total) / ln(rMax)).toInt().coerceAtLeast(1)
        var lo = 0
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (boundAt(mid) < threshold) hi = mid else lo = mid + 1
        }
        return lo
    }

    /**
     * `Σ_k |γ_k|·r_k^n / (1 − r_k)`: a bound on the ℓ1 sum of the response from sample `n` on, for the modes in hand
     * (the geometric tail of each mode's bound). The synthesiser's gate walk reads its remainder through this.
     */
    fun tailSumBound(n: Int): Double {
        var s = 0.0
        for (k in 0 until count) s += amplitude[k] * Math.pow(radius[k], n.toDouble()) / (1.0 - radius[k])
        return s
    }

    private fun boundAt(n: Int): Double {
        var s = 0.0
        for (k in 0 until count) s += amplitude[k] * Math.pow(radius[k], n.toDouble())
        return s
    }

    companion object {
        /** The largest pole radius over [sections]: `√a₂` for a second-order section, `|a₁|` for a first-order one. */
        fun dominantRadius(sections: List<AssayBiquadCoefficients>): Double {
            var r = 0.0
            for (s in sections) {
                val radius = if (s.a2 != 0.0) sqrt(abs(s.a2)) else abs(s.a1)
                if (radius > r) r = radius
            }
            return r
        }

        /** Frames for a decay of [amplitude] at [poleRadius] per frame to fall below [threshold]; 0 when already below. */
        fun decayFrames(amplitude: Double, poleRadius: Double, threshold: Double): Int {
            if (amplitude <= threshold || poleRadius <= 0.0 || poleRadius >= 1.0) return 0
            return ceil(ln(threshold / amplitude) / ln(poleRadius)).toInt().coerceAtLeast(0)
        }
    }
}
