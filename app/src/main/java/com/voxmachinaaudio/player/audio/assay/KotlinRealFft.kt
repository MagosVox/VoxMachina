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
import kotlin.math.cos
import kotlin.math.sin

/**
 * Pure-Kotlin, power-of-2, in-place radix-2 Cooley-Tukey FFT.
 *
 * **Reuse-vs-new decision:** `app/src/main/cpp/fft_real.cpp`
 * exists as a native FFT engine (the resampler carries its own, `resampler_fft`,
 * which `convolver.cpp` and `fir_synthesis.cpp` ride;
 * `fft_real` itself is not in the production library and exists
 * only in the Debug FFT spike), but neither has a production JNI bridge —
 * `Grep` for `Java_com_voxmachinaaudio_player.*[Ff]ft` finds
 * only the Debug FFT spike's. Standing up
 * a bridge would mean new JNI surface (a `RealFftSetup*` handle lifecycle
 * exposed across the JNI boundary, buffer marshalling, a new native
 * compilation unit wired into `CMakeLists.txt`) for a call that runs once
 * per Charta summon, never on the audio-thread deadline. The design
 * explicitly sanctions a Kotlin FFT for exactly this shape of tradeoff ("the
 * assay has NO real-time deadline, so Kotlin FFT perf is fine, and it avoids
 * native risk"). Chosen: **Kotlin**, not native reuse — the assay's own
 * throttled-slice budget (EI9) already amortizes the cost across many
 * decode-loop iterations (see [SpectralAccumulator]), so no per-summon
 * latency pressure exists to justify the native-surgery risk.
 *
 * Double-precision internally (this is an analysis path, not a hot
 * real-time DSP path — the doctrinal reason native-signal-chain code stays
 * single-precision-hot-path does not apply here).
 *
 * @param n Transform length. Must be a power of 2, n >= 2.
 */
internal class KotlinRealFft(val n: Int) {
    init {
        require(n >= 2 && (n and (n - 1)) == 0) { "n must be a power of 2 >= 2, was $n" }
    }

    // Precomputed bit-reversal permutation and twiddle factors, computed once
    // per instance (reused across every window in a track's spectral scan).
    private val bitReversal = IntArray(n).also { table ->
        var j = 0
        for (i in 0 until n) {
            table[i] = j
            var bit = n shr 1
            while (bit >= 1 && (j and bit) != 0) {
                j = j xor bit
                bit = bit shr 1
            }
            j = j or bit
        }
    }

    // cosTable[k]/sinTable[k] hold cos(-2*pi*k/n), sin(-2*pi*k/n) for k in 0..n/2-1,
    // reused across every butterfly stage via striding.
    private val cosTable = DoubleArray(n / 2)
    private val sinTable = DoubleArray(n / 2)

    init {
        for (k in 0 until n / 2) {
            val angle = -2.0 * PI * k / n
            cosTable[k] = cos(angle)
            sinTable[k] = sin(angle)
        }
    }

    /**
     * Forward complex FFT, in-place, on real+imaginary arrays of length [n].
     * For a real-only signal, pass the samples in [re] and a zeroed [im].
     *
     * After return, `re[k]`/`im[k]` for k in `0..n/2` hold the non-redundant
     * spectrum (DC at 0, Nyquist at n/2 — both with im == 0 for real input).
     */
    fun forwardReal(re: DoubleArray, im: DoubleArray) {
        require(re.size == n && im.size == n) { "re/im must be length $n" }

        // Bit-reversal permutation.
        for (i in 0 until n) {
            val j = bitReversal[i]
            if (j > i) {
                val tr = re[i]; re[i] = re[j]; re[j] = tr
                val ti = im[i]; im[i] = im[j]; im[j] = ti
            }
        }

        // Iterative radix-2 Cooley-Tukey butterflies.
        var size = 2
        while (size <= n) {
            val half = size / 2
            val stride = n / size
            var start = 0
            while (start < n) {
                var k = 0
                for (j in 0 until half) {
                    val cos = cosTable[k]
                    val sin = sinTable[k]
                    val evenIdx = start + j
                    val oddIdx = start + j + half
                    val oddRe = re[oddIdx] * cos - im[oddIdx] * sin
                    val oddIm = re[oddIdx] * sin + im[oddIdx] * cos
                    re[oddIdx] = re[evenIdx] - oddRe
                    im[oddIdx] = im[evenIdx] - oddIm
                    re[evenIdx] += oddRe
                    im[evenIdx] += oddIm
                    k += stride
                }
                start += size
            }
            size = size shl 1
        }
    }

    /**
     * Compute magnitude spectrum bins `0..n/2` (inclusive, n/2+1 bins) from a
     * real-only input, without requiring the caller to manage separate re/im
     * scratch arrays across calls. Allocates fresh scratch on each call —
     * convenient for one-off/test callers (e.g. [KotlinRealFftTest]), but see
     * [powerSpectrumInto] for the reuse-friendly, sqrt-free hot-path entry
     * point that [SpectralAccumulator] uses.
     *
     * @param samples Real input, length [n] (already windowed by the caller).
     * @return Magnitude (linear, not dB) for bins 0..n/2.
     */
    fun magnitudeSpectrum(samples: DoubleArray): DoubleArray {
        val mag = DoubleArray(n / 2 + 1)
        magnitudeSpectrumInto(samples, mag)
        return mag
    }

    // Reused re/im scratch — hoisted to an instance field so a hot-path caller
    // (draining many windows per accumulate() call) does not allocate two
    // length-n DoubleArrays per window.
    // Safe because KotlinRealFft instances are not shared across concurrent
    // callers (one instance per SpectralAccumulator, itself per-assay-decode,
    // single-threaded).
    private val scratchRe = DoubleArray(n)
    private val scratchIm = DoubleArray(n)

    /**
     * **Sqrt-free power spectrum — the hot-path entry point.** Writes the
     * per-bin *power* (`re² + im²`, linear, NOT magnitude, NOT dB) for bins
     * `0..n/2` into caller-supplied [powerOut] (length `n/2 + 1`), reusing this
     * instance's internal re/im scratch. [samples] is read-only.
     *
     * **Why power, not magnitude:**
     * [SpectralAccumulator] accumulates a running *maximum* per bin across
     * every window, then converts to dBFS exactly once in `finish()`. Because
     * `max(√a, √b) == √max(a, b)` (sqrt is monotonic), the per-window sqrt is
     * pure waste — the max of the powers carries identical ordering, and the
     * one dB conversion `10·log10(power / ref²)` at the end is arithmetically
     * identical to `20·log10(√power / ref)` while dropping ~n/2 sqrt calls
     * *per window* across thousands of windows. Fidelity is preserved exactly
     * (double precision throughout; power avoids even the sqrt's own rounding
     * — strictly not-worse than the magnitude path near the −130 dBFS floor).
     *
     * @param samples Real input, length [n] (already windowed by the caller).
     * @param powerOut Destination for power bins 0..n/2, length `n/2 + 1`.
     */
    fun powerSpectrumInto(samples: DoubleArray, powerOut: DoubleArray) {
        require(samples.size == n) { "samples must be length $n" }
        val bins = n / 2 + 1
        require(powerOut.size == bins) { "powerOut must be length $bins" }
        System.arraycopy(samples, 0, scratchRe, 0, n)
        java.util.Arrays.fill(scratchIm, 0.0)
        forwardReal(scratchRe, scratchIm)
        for (k in 0 until bins) {
            val reV = scratchRe[k]
            val imV = scratchIm[k]
            powerOut[k] = reV * reV + imV * imV
        }
    }

    /**
     * Magnitude-spectrum variant of [powerSpectrumInto] — computes power, then
     * takes the per-bin sqrt in place. Retained for one-off / test callers
     * that want linear magnitude directly; production's hot path uses
     * [powerSpectrumInto] and defers the sqrt out of the per-window loop
     * entirely. [samples] is read-only.
     *
     * @param samples Real input, length [n] (already windowed by the caller).
     * @param magOut Destination for magnitude bins 0..n/2, length `n/2 + 1`.
     */
    fun magnitudeSpectrumInto(samples: DoubleArray, magOut: DoubleArray) {
        powerSpectrumInto(samples, magOut)
        for (k in magOut.indices) {
            magOut[k] = kotlin.math.sqrt(magOut[k])
        }
    }
}
