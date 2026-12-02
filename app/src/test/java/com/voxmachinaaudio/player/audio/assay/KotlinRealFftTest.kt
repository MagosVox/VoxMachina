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

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/**
 * Rite of the Charta Unbound — Gate 2.
 *
 * Correctness coverage for [KotlinRealFft] against known signals with known
 * expected bins — the FFT-correctness leg of the Gate 2 verification plan.
 */
class KotlinRealFftTest {

    @Test
    fun `rejects non power-of-two length`() {
        assertThrows(IllegalArgumentException::class.java) { KotlinRealFft(100) }
    }

    @Test
    fun `rejects n below 2`() {
        assertThrows(IllegalArgumentException::class.java) { KotlinRealFft(1) }
    }

    @Test
    fun `DC-only signal produces energy only in bin 0`() {
        val n = 64
        val fft = KotlinRealFft(n)
        val samples = DoubleArray(n) { 1.0 }
        val mag = fft.magnitudeSpectrum(samples)

        assertEquals(n.toDouble(), mag[0], 1e-9)
        for (k in 1 until mag.size) {
            assertTrue("bin $k should be ~0 for a DC signal, was ${mag[k]}", mag[k] < 1e-9)
        }
    }

    @Test
    fun `pure sinusoid at bin k produces energy concentrated at that bin`() {
        val n = 256
        val fft = KotlinRealFft(n)
        val binIndex = 10 // exact-bin frequency avoids spectral leakage

        val samples = DoubleArray(n) { i -> sin(2.0 * PI * binIndex * i / n) }
        val mag = fft.magnitudeSpectrum(samples)

        // Energy should peak exactly at binIndex.
        var peakBin = 0
        for (k in mag.indices) if (mag[k] > mag[peakBin]) peakBin = k
        assertEquals(binIndex, peakBin)

        // Neighboring bins should carry negligible energy relative to the peak
        // (a small sample of nearby bins, not exhaustive — exact-bin
        // sinusoids should leak ~0 outside the peak).
        val neighborBin = binIndex + 5
        assertTrue(
            "neighbor bin $neighborBin (${mag[neighborBin]}) should be << peak (${mag[peakBin]})",
            mag[neighborBin] < mag[peakBin] * 0.01,
        )
    }

    @Test
    fun `two superposed sinusoids produce two distinct peaks`() {
        val n = 512
        val fft = KotlinRealFft(n)
        val bin1 = 8
        val bin2 = 40

        val samples = DoubleArray(n) { i ->
            sin(2.0 * PI * bin1 * i / n) + 0.5 * sin(2.0 * PI * bin2 * i / n)
        }
        val mag = fft.magnitudeSpectrum(samples)

        // bin1 should be the global peak (larger amplitude).
        var peakBin = 0
        for (k in mag.indices) if (mag[k] > mag[peakBin]) peakBin = k
        assertEquals(bin1, peakBin)

        // bin2 should be a strong local peak relative to its neighbors.
        assertTrue(mag[bin2] > mag[bin2 - 2])
        assertTrue(mag[bin2] > mag[bin2 + 2])
    }

    @Test
    fun `Nyquist bin carries energy for a signal alternating plus-minus-one`() {
        val n = 32
        val fft = KotlinRealFft(n)
        val samples = DoubleArray(n) { i -> if (i % 2 == 0) 1.0 else -1.0 }
        val mag = fft.magnitudeSpectrum(samples)

        val nyquistBin = n / 2
        assertEquals(n.toDouble(), mag[nyquistBin], 1e-9)
        for (k in 0 until nyquistBin) {
            assertTrue("bin $k should be ~0, was ${mag[k]}", mag[k] < 1e-9)
        }
    }

    @Test
    fun `forwardReal on zero signal produces zero spectrum`() {
        val n = 128
        val fft = KotlinRealFft(n)
        val re = DoubleArray(n)
        val im = DoubleArray(n)
        fft.forwardReal(re, im)
        for (k in re.indices) {
            assertEquals(0.0, re[k], 1e-12)
            assertEquals(0.0, im[k], 1e-12)
        }
    }

    @Test
    fun `Parseval energy conservation holds for a random-ish signal`() {
        val n = 64
        val fft = KotlinRealFft(n)
        val samples = DoubleArray(n) { i -> sin(0.7 * i) + cos(0.3 * i) * 0.4 }

        val timeEnergy = samples.sumOf { it * it }

        val re = samples.copyOf()
        val im = DoubleArray(n)
        fft.forwardReal(re, im)
        // Full N-point spectral energy (all bins, not just the non-redundant
        // half) should equal N * time-domain energy (Parseval's theorem for
        // this unnormalized forward transform).
        val freqEnergy = (0 until n).sumOf { k -> re[k] * re[k] + im[k] * im[k] }

        assertTrue(
            "Parseval mismatch: time*N=${timeEnergy * n} vs freq=$freqEnergy",
            abs(freqEnergy - timeEnergy * n) < 1e-6 * timeEnergy * n,
        )
    }

    @Test
    fun `magnitudeSpectrumInto back-to-back calls with different signals produce independent output`() {
        // Coverage note (Gate 2 Veritas re-audit fold-in): magnitudeSpectrumInto
        // reuses instance-hoisted re/im scratch across calls (the whole point
        // of the *Into variant on SpectralAccumulator's hot path, which calls
        // it once per drained FFT window). Assert the second call's output
        // reflects only the second call's input — not contaminated by
        // leftover scratch state from the first call's signal.
        val n = 128
        val fft = KotlinRealFft(n)
        val binA = 10
        val binB = 30

        val magOut = DoubleArray(n / 2 + 1)

        val signalA = DoubleArray(n) { i -> sin(2.0 * PI * binA * i / n) }
        fft.magnitudeSpectrumInto(signalA, magOut)
        val firstCallResult = magOut.copyOf()

        val signalB = DoubleArray(n) { i -> sin(2.0 * PI * binB * i / n) }
        fft.magnitudeSpectrumInto(signalB, magOut)
        val secondCallResult = magOut.copyOf()

        // Second call's peak must be at binB, not binA — proves the output
        // is not a residue/blend of the first call's scratch state.
        var peakBin = 0
        for (k in secondCallResult.indices) if (secondCallResult[k] > secondCallResult[peakBin]) peakBin = k
        assertEquals(binB, peakBin)

        // And it should independently reproduce what a fresh instance
        // computing signalB alone would produce (full independence, not
        // just "peak moved somewhere plausible").
        val freshFft = KotlinRealFft(n)
        val freshResult = freshFft.magnitudeSpectrum(signalB)
        for (k in secondCallResult.indices) {
            assertEquals(
                "bin $k diverges from a fresh-instance computation of the same signal " +
                    "(first-call scratch leaked into second call)",
                freshResult[k],
                secondCallResult[k],
                1e-9,
            )
        }

        // Sanity: the first call's captured result should differ from the
        // second's (different signals really did produce different spectra,
        // so this test isn't vacuously true).
        assertTrue(
            "expected different signals to produce different spectra",
            !firstCallResult.contentEquals(secondCallResult),
        )
    }
}
