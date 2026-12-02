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

package com.voxmachinaaudio.player.audio.assay

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan

/**
 * The measurement passes' shared filter parts: the Direct Form I section, its coefficients, the BS.1770-5 Annex 2
 * true-peak interpolator, a Butterworth designer for an arbitrary sample rate and the cascade's frequency response.
 *
 * [AssayBiquad], [AssayBiquadCoefficients] and [TruePeakInterpolator] were private to [LoudnessAccumulator] and are
 * moved here unchanged, so the low-band series
 * ([LowBandScanSeries]) runs the same sections and the same interpolator as the loudness figure, never a copy.
 *
 * Amended for the loudness scan only: the scan may run a native implementation of the meter's
 * per-frame accumulation ([NativeLoudnessScanMeter]), handed the coefficients these designs produce, held to a permanent
 * bit-for-bit equality test against the Kotlin meter and re-witnessed on the G8 whenever either side changes.
 */

/** One second-order section's coefficients, `a0` normalised to 1. A first-order section has `b2 = a2 = 0`. */
internal data class AssayBiquadCoefficients(
    val b0: Double,
    val b1: Double,
    val b2: Double,
    val a1: Double,
    val a2: Double,
)

/** A biquad in Direct Form I, double precision, state carried across calls. */
internal class AssayBiquad(val coefficients: AssayBiquadCoefficients) {
    private val c = coefficients

    /** The state: the two previous inputs and outputs. Read by [ZeroInputDecay] for the ring-out the section still owes. */
    var x1 = 0.0
        private set
    var x2 = 0.0
        private set
    var y1 = 0.0
        private set
    var y2 = 0.0
        private set

    fun process(x: Double): Double {
        val y = c.b0 * x + c.b1 * x1 + c.b2 * x2 - c.a1 * y1 - c.a2 * y2
        x2 = x1; x1 = x
        y2 = y1; y1 = y
        return y
    }

    /** Back to rest (cold reset per track). */
    fun reset() {
        x1 = 0.0; x2 = 0.0; y1 = 0.0; y2 = 0.0
    }

    /** Take [other]'s state (a shadow that walks the ring-out the live section owes). Same coefficients assumed. */
    fun copyStateFrom(other: AssayBiquad) {
        x1 = other.x1; x2 = other.x2; y1 = other.y1; y2 = other.y2
    }

    /**
     * Set to 0 every state value whose magnitude is under [threshold]. Direct Form I with exact-zero input settles on
     * subnormal fixed points (the state never reaches 0, and subnormal arithmetic is slow); the tempered stage calls
     * this at the end of an all-zero chunk. A value at or above [threshold] is untouched.
     */
    fun flushBelow(threshold: Double) {
        if (abs(x1) < threshold) x1 = 0.0
        if (abs(x2) < threshold) x2 = 0.0
        if (abs(y1) < threshold) y1 = 0.0
        if (abs(y2) < threshold) y2 = 0.0
    }

    /** Append the four state values to [out] (what a flush test reads). */
    fun appendStatesTo(out: MutableList<Double>) {
        out += x1; out += x2; out += y1; out += y2
    }
}

/** A cascade of [AssayBiquad] sections, one channel. */
internal class AssayCascade(sections: List<AssayBiquadCoefficients>) {
    /** The sections in order; read by [ZeroInputDecay]. */
    val stages: Array<AssayBiquad> = Array(sections.size) { AssayBiquad(sections[it]) }

    fun process(x: Double): Double {
        var y = x
        for (stage in stages) y = stage.process(y)
        return y
    }

    fun reset() {
        for (stage in stages) stage.reset()
    }

    /** Take [other]'s state section by section (same design assumed). */
    fun copyStateFrom(other: AssayCascade) {
        for (i in stages.indices) stages[i].copyStateFrom(other.stages[i])
    }

    /** [AssayBiquad.flushBelow] on every section. */
    fun flushBelow(threshold: Double) {
        for (stage in stages) stage.flushBelow(threshold)
    }

    /** Append every section's state to [out]. */
    fun appendStatesTo(out: MutableList<Double>) {
        for (stage in stages) stage.appendStatesTo(out)
    }
}

/**
 * One channel's BS.1770-5 Annex 2 true-peak interpolator: a 4x zero-stuffed oversampler and the standard's 48-tap
 * low-pass FIR, evaluated in polyphase form. Each of the four output phases is a 12-tap dot product over the same
 * 12-sample input history ([LoudnessAccumulator.TRUE_PEAK_PHASES]; phase k, tap j is the standard's tap 4j + k, so
 * output phase k of input sample n is Σ_j h[4j + k] · x[n − j]). The history is a ring buffer that persists across
 * calls (streaming: the first taps see silence before the stream starts, exactly as a file that begins from digital
 * silence would). The ring is stored twice over (each sample written at `newest` and `newest + 12`), so the twelve
 * taps from `newest` read one contiguous run with no wrap.
 */
internal class TruePeakInterpolator {
    private val history = DoubleArray(2 * TAPS_PER_PHASE)
    private var newest = 0

    /**
     * Fold one sample in and return the largest absolute value over the sample itself and the four interpolated
     * phases that follow it.
     */
    fun push(x: Double): Double {
        newest = if (newest == 0) TAPS_PER_PHASE - 1 else newest - 1
        history[newest] = x
        history[newest + TAPS_PER_PHASE] = x
        var peak = abs(x)
        for (phase in LoudnessAccumulator.TRUE_PEAK_PHASES) {
            var acc = 0.0
            for (tap in 0 until TAPS_PER_PHASE) {
                acc += phase[tap] * history[newest + tap]
            }
            val mag = abs(acc)
            if (mag > peak) peak = mag
        }
        return peak
    }

    private companion object {
        const val TAPS_PER_PHASE = 12
    }
}

/**
 * Butterworth low-pass, high-pass and band-pass designs for any sample rate, as cascades of second-order sections (plus one
 * first-order section for an odd low-pass order). The transfer function is that of `scipy.signal.butter(N, Wn,
 * btype, fs=fs)`: the analog prototype's poles, the band edges (or the cutoff) prewarped by `2·fs·tan(π·f/fs)`, the
 * low-pass to band-pass substitution for a band-pass, then the bilinear transform. Only the gain is set differently,
 * and to the same value: each low-pass section has unity gain at DC, and each band-pass section has unity gain at
 * the digital image of the analog centre `√(w1·w2)`, where the analog Butterworth band-pass has exactly unity gain.
 * The bilinear transform maps that point exactly, so the product of the sections equals the scipy design's gain.
 *
 * Sections are formed from conjugate pole pairs, the numerator zeros placed as the bilinear transform places them:
 * all at z = −1 for a low-pass, and one at z = +1 and one at z = −1 per section for a band-pass. Real poles, which
 * a band-pass much wider than its centre frequency would produce, are paired two to a section.
 */
internal object ButterworthDesign {

    fun lowPass(order: Int, cutoffHz: Double, sampleRateHz: Int): List<AssayBiquadCoefficients> {
        require(order >= 1) { "order must be >= 1" }
        require(cutoffHz > 0.0 && cutoffHz < sampleRateHz / 2.0) { "cutoff must lie inside (0, fs/2)" }
        val fs2 = 2.0 * sampleRateHz
        val wc = fs2 * tan(PI * cutoffHz / sampleRateHz)
        val sections = ArrayList<AssayBiquadCoefficients>()
        for (k in 0 until order / 2) {
            // Prototype pole in the upper half-plane; its conjugate completes the section.
            val theta = PI * (2 * k + 1 + order) / (2.0 * order)
            val (zr, zi) = bilinear(wc * cos(theta), wc * sin(theta), fs2)
            val a1 = -2.0 * zr
            val a2 = zr * zr + zi * zi
            val g = (1.0 + a1 + a2) / 4.0 // unity at DC: numerator (1 + z^-1)^2 is 4 there
            sections += AssayBiquadCoefficients(g, 2.0 * g, g, a1, a2)
        }
        if (order % 2 == 1) {
            val (zr, _) = bilinear(-wc, 0.0, fs2)
            val g = (1.0 - zr) / 2.0 // unity at DC: numerator (1 + z^-1) is 2 there
            sections += AssayBiquadCoefficients(g, g, 0.0, -zr, 0.0)
        }
        return sections
    }

    /**
     * The Butterworth high-pass of [order] at [cutoffHz] (`scipy.signal.butter(N, Wn, 'highpass', fs=fs)`). Its poles
     * are the low-pass's at the same cutoff (the set of Butterworth poles is its own inversion), so the sections'
     * denominators are [lowPass]'s; the zeros all sit at z = +1 (numerator `(1 − z⁻¹)²` per second-order section,
     * `(1 − z⁻¹)` for an odd order's first-order one) and each section has unity gain at Nyquist.
     */
    fun highPass(order: Int, cutoffHz: Double, sampleRateHz: Int): List<AssayBiquadCoefficients> {
        require(order >= 1) { "order must be >= 1" }
        require(cutoffHz > 0.0 && cutoffHz < sampleRateHz / 2.0) { "cutoff must lie inside (0, fs/2)" }
        val fs2 = 2.0 * sampleRateHz
        val wc = fs2 * tan(PI * cutoffHz / sampleRateHz)
        val sections = ArrayList<AssayBiquadCoefficients>()
        for (k in 0 until order / 2) {
            val theta = PI * (2 * k + 1 + order) / (2.0 * order)
            val (zr, zi) = bilinear(wc * cos(theta), wc * sin(theta), fs2)
            val a1 = -2.0 * zr
            val a2 = zr * zr + zi * zi
            val g = (1.0 - a1 + a2) / 4.0 // unity at Nyquist: numerator (1 − z^-1)^2 is 4 at z = −1
            sections += AssayBiquadCoefficients(g, -2.0 * g, g, a1, a2)
        }
        if (order % 2 == 1) {
            val (zr, _) = bilinear(-wc, 0.0, fs2)
            val g = (1.0 + zr) / 2.0 // unity at Nyquist: numerator (1 − z^-1) is 2 at z = −1, denominator 1 − a1 = 1 + zr
            sections += AssayBiquadCoefficients(g, -g, 0.0, -zr, 0.0)
        }
        return sections
    }

    fun bandPass(order: Int, lowHz: Double, highHz: Double, sampleRateHz: Int): List<AssayBiquadCoefficients> {
        require(order >= 1) { "order must be >= 1" }
        require(lowHz > 0.0 && lowHz < highHz && highHz < sampleRateHz / 2.0) { "band must lie inside (0, fs/2)" }
        val fs2 = 2.0 * sampleRateHz
        val w1 = fs2 * tan(PI * lowHz / sampleRateHz)
        val w2 = fs2 * tan(PI * highHz / sampleRateHz)
        val bw = w2 - w1
        val wo2 = w1 * w2
        // The 2N analog band-pass poles, s = p·bw/2 ± √((p·bw/2)² − wo²), for each prototype pole p, as digital poles.
        val upper = ArrayList<DoubleArray>() // complex poles with Im > 0 (each stands for its conjugate pair)
        val real = ArrayList<Double>()
        for (k in 0 until order) {
            val theta = PI * (2 * k + 1 + order) / (2.0 * order)
            val hr = cos(theta) * bw / 2.0
            val hi = sin(theta) * bw / 2.0
            // d = h² − wo²
            val dr = hr * hr - hi * hi - wo2
            val di = 2.0 * hr * hi
            val (qr, qi) = complexSqrt(dr, di)
            for (sign in intArrayOf(1, -1)) {
                val (zr, zi) = bilinear(hr + sign * qr, hi + sign * qi, fs2)
                when {
                    abs(zi) <= REAL_POLE_TOLERANCE * (1.0 + abs(zr)) -> real += zr
                    zi > 0.0 -> upper += doubleArrayOf(zr, zi)
                    // The conjugate of every lower-half pole is produced by the conjugate prototype pole.
                }
            }
        }
        check(real.size % 2 == 0) { "an odd number of real band-pass poles cannot be paired" }
        val omega0 = 2.0 * atan(sqrt(wo2) / fs2)
        val sections = ArrayList<AssayBiquadCoefficients>()
        for (p in upper) sections += bandSection(-2.0 * p[0], p[0] * p[0] + p[1] * p[1], omega0)
        real.sort()
        for (i in real.indices step 2) sections += bandSection(-(real[i] + real[i + 1]), real[i] * real[i + 1], omega0)
        check(sections.size == order) { "band-pass of order $order produced ${sections.size} sections" }
        return sections
    }

    /** A band-pass section (numerator 1 − z^-2) scaled to unity gain at [omega0]. */
    private fun bandSection(a1: Double, a2: Double, omega0: Double): AssayBiquadCoefficients {
        // |N(e^jw)| for N = 1 − z^-2 is 2|sin w|; D(e^jw) = 1 + a1 e^-jw + a2 e^-2jw.
        val dr = 1.0 + a1 * cos(omega0) + a2 * cos(2.0 * omega0)
        val di = -a1 * sin(omega0) - a2 * sin(2.0 * omega0)
        val g = hypot(dr, di) / (2.0 * abs(sin(omega0)))
        return AssayBiquadCoefficients(g, 0.0, -g, a1, a2)
    }

    /** z = (fs2 + s) / (fs2 − s). */
    private fun bilinear(sr: Double, si: Double, fs2: Double): Pair<Double, Double> {
        val nr = fs2 + sr
        val dr = fs2 - sr
        val den = dr * dr + si * si
        // (nr + j si)(dr + j si) / den, since 1/(dr − j si) = (dr + j si)/den
        return Pair((nr * dr - si * si) / den, (nr * si + si * dr) / den)
    }

    /** The principal square root of dr + j·di. */
    private fun complexSqrt(dr: Double, di: Double): Pair<Double, Double> {
        val m = hypot(dr, di)
        val re = sqrt((m + dr) / 2.0)
        val im = sqrt((m - dr) / 2.0)
        return Pair(re, if (di < 0.0) -im else im)
    }

    private const val REAL_POLE_TOLERANCE = 1e-12
}

/** The complex gain of a cascade at one angular frequency: see [responseAt]. */
internal class ComplexResponse(val re: Double, val im: Double) {
    fun magnitude(): Double = hypot(re, im)
}

/**
 * The cascade's frequency response `H(e^jω)` at [omega] (radians per sample): the product over the sections of
 * `(b0 + b1·e^-jω + b2·e^-2jω) / (1 + a1·e^-jω + a2·e^-2jω)`. Shared by the tests and the resolver's K-weighting
 * band-centre gain ([com.voxmachinaaudio.player.data.loudness.TemperedResolution]).
 */
internal fun List<AssayBiquadCoefficients>.responseAt(omega: Double): ComplexResponse {
    val c1 = cos(omega)
    val s1 = -sin(omega)
    val c2 = cos(2.0 * omega)
    val s2 = -sin(2.0 * omega)
    var re = 1.0
    var im = 0.0
    for (s in this) {
        val nr = s.b0 + s.b1 * c1 + s.b2 * c2
        val ni = s.b1 * s1 + s.b2 * s2
        val dr = 1.0 + s.a1 * c1 + s.a2 * c2
        val di = s.a1 * s1 + s.a2 * s2
        val den = dr * dr + di * di
        val qr = (nr * dr + ni * di) / den
        val qi = (ni * dr - nr * di) / den
        val r = re * qr - im * qi
        im = re * qi + im * qr
        re = r
    }
    return ComplexResponse(re, im)
}
