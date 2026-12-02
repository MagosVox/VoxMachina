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
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan

/**
 * [ButterworthDesign] against the closed form of the bilinear-transformed Butterworth magnitude, which is what
 * `scipy.signal.butter(..., fs=fs)` designs: at digital frequency ω the analog frequency is Ω = 2·fs·tan(ω/2), and
 * |H|² = 1 / (1 + (Ω/wc)^(2N)) for a low-pass, 1 / (1 + ((Ω² − wo²)/(Ω·bw))^(2N)) for a band-pass with prewarped
 * edges. Magnitude agreement across the band fixes the poles and the gain; the zeros are placed by construction.
 *
 * TA1: every design the scan uses (orders 1 and 2 low-pass at 120 Hz, order 3 third-octave band-passes from 20 to
 * 125 Hz, order 4 source bands up to [80, 200] Hz) at 44.1, 48, 96, 192, 384 and 768 kHz.
 * TA2: the scan's `B_t`, `f_corner` and `P_A`'s source band are only Gate 0's definitions if these filters are scipy's; the golden
 * vectors check that up to 192 kHz, and this test carries it to the 768 kHz the rate contract reaches.
 * TA3: 1e-6 dB from DC to 4 kHz, which covers every band and its skirts to well below −100 dB.
 */
class ButterworthDesignTest {

    private val rates = intArrayOf(44_100, 48_000, 96_000, 192_000, 384_000, 768_000)

    private fun responseDb(sections: List<AssayBiquadCoefficients>, w: Double): Double {
        var mag = 1.0
        for (s in sections) {
            val nr = s.b0 + s.b1 * cos(w) + s.b2 * cos(2 * w)
            val ni = -s.b1 * sin(w) - s.b2 * sin(2 * w)
            val dr = 1.0 + s.a1 * cos(w) + s.a2 * cos(2 * w)
            val di = -s.a1 * sin(w) - s.a2 * sin(2 * w)
            mag *= hypot(nr, ni) / hypot(dr, di)
        }
        return 20 * log10(mag)
    }

    private fun probe(fs: Int, sections: List<AssayBiquadCoefficients>, expectedPower: (Double) -> Double) {
        var f = 5.0
        while (f < 4000.0) {
            val w = 2 * PI * f / fs
            val omega = 2.0 * fs * tan(w / 2)
            val expected = 10 * log10(expectedPower(omega))
            val actual = responseDb(sections, w)
            if (expected > -150.0) assertEquals("fs=$fs f=$f", expected, actual, 1e-6 * maxOf(1.0, abs(expected)))
            f *= 1.07
        }
    }

    @Test
    fun `low-pass orders 1 and 2 match the bilinear Butterworth magnitude`() {
        for (fs in rates) for (order in 1..2) {
            val wc = 2.0 * fs * tan(PI * 120.0 / fs)
            probe(fs, ButterworthDesign.lowPass(order, 120.0, fs)) { o -> 1.0 / (1.0 + (o / wc).pow(2 * order)) }
        }
    }

    @Test
    fun `band-pass orders 3 and 4 match the bilinear Butterworth magnitude`() {
        val bands = buildList {
            for (n in -17..-9) {
                val c = 1000.0 * 10.0.pow(n / 10.0)
                add(Triple(3, c * 10.0.pow(-1 / 20.0), c * 10.0.pow(1 / 20.0)))
            }
            for (corner in doubleArrayOf(50.0, 63.0, 80.0, 100.0)) add(Triple(4, 80.0, 2 * corner))
        }
        for (fs in rates) for ((order, lo, hi) in bands) {
            val w1 = 2.0 * fs * tan(PI * lo / fs)
            val w2 = 2.0 * fs * tan(PI * hi / fs)
            val bw = w2 - w1
            val wo2 = w1 * w2
            probe(fs, ButterworthDesign.bandPass(order, lo, hi, fs)) { o ->
                1.0 / (1.0 + ((o * o - wo2) / (o * bw)).pow(2 * order))
            }
            // Unity at the image of the analog centre.
            val w0 = 2.0 * kotlin.math.atan(sqrt(wo2) / (2.0 * fs))
            assertEquals(0.0, responseDb(ButterworthDesign.bandPass(order, lo, hi, fs), w0), 1e-9)
        }
    }

    @Test
    fun `a first-order low-pass is one section with b2 and a2 zero`() {
        val s = ButterworthDesign.lowPass(1, 120.0, 48_000).single()
        assertEquals(0.0, s.b2, 0.0)
        assertEquals(0.0, s.a2, 0.0)
        assertEquals(s.b0, s.b1, 0.0)
    }
}
