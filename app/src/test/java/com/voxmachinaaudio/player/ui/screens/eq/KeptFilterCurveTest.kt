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

package com.voxmachinaaudio.player.ui.screens.eq

import com.voxmachinaaudio.player.engine.dsp.BiquadBand
import com.voxmachinaaudio.player.engine.dsp.FilterType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Kept Filter, G2 (L6): the response curve's Y-bounds include an enabled HIGH_PASS / LOW_PASS band at 0 dB stored gain.
 * [computeYBounds] is a pure function; the draw loop's own band filter (FrequencyResponseCurve.kt, inside the Composable) is witnessed
 * structurally in KeptFilterStatusStructureTest, not behaviourally.
 *
 * Hand figures (2nd-order Butterworth, Q 0.7071, 48 kHz; |H|^2 = x^4/(1+x^4) for the high-pass, x = f/fc, bilinear warp changes it by well under 1 dB at x = 0.2):
 * HP 100 Hz at the 20 Hz sample: x = 0.2, x^4 = 0.0016, 10 log10(0.0016/1.0016) = -27.97 dB. LP 1 kHz at 20 kHz: x = 20, |H|^2 = 1/(1+160000), -52 dB
 * (warped: still far below -40).
 */
class KeptFilterCurveTest {
    private val fs = 48000

    // TA1: HP at 0 dB reaches the bounds. TA2: the drawn curve and its scale show the cut (Scrutator P1-1 misdraw). TA3: L6.
    @Test
    fun `high-pass at zero dB widens the curve minimum`() {
        val (lo, hi) = computeYBounds(listOf(BiquadBand(100f, 0f, 0.7071f, FilterType.HIGH_PASS, true)), fs)
        assertTrue("HP 100 Hz at 0 dB: min should be about -28 dB at 20 Hz, got $lo", lo <= -25f)
        assertTrue("a Butterworth high-pass has no passband boost, got max $hi", hi <= 0.01f)
    }

    @Test
    fun `low-pass at zero dB widens the curve minimum`() {
        val (lo, _) = computeYBounds(listOf(BiquadBand(1000f, 0f, 0.7071f, FilterType.LOW_PASS, true)), fs)
        assertTrue("LP 1 kHz at 0 dB: min should be far below -40 dB at 20 kHz, got $lo", lo <= -40f)
    }

    // TA1: unchanged cases stay (0,0): a PEAK at 0 dB and a disabled HP. TA3: "nothing else about flatness changes".
    @Test
    fun `peak at zero dB and disabled high-pass contribute nothing`() {
        val (lo, hi) = computeYBounds(
            listOf(
                BiquadBand(1000f, 0f, 1f, FilterType.PEAK, true),
                BiquadBand(100f, 0f, 0.7071f, FilterType.HIGH_PASS, false),
            ),
            fs,
        )
        assertEquals(0f, lo, 0f)
        assertEquals(0f, hi, 0f)
    }
}
