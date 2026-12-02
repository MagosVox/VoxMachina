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

package com.voxmachinaaudio.player.ui.components

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.Locale

/**
 * Rite of the Stated Room G3, cure C3 / T2 (Logis P1-1): the Pipeline Card's "Peak gain" row value is ONE pure function,
 * `convolverPeakRowValue(peakDb, peakHz): String?`, so the card leg of the export-to-card chain can be pinned on the JVM.
 * Null means the row is omitted. The format is the card's own default-locale `"%.1f"` / `"%.0f"`; this test fixes the default locale to
 * US (restored after) so the figures are deterministic, and does not pin any other locale (the card's locale is out of this round, ruled).
 *
 * Hand figures: threshold is "a gain above +0.05 dB": 0.05f is NOT above itself (omitted); 0.06f prints "%.1f" -> "0.1".
 * 6.0f -> "6.0"; 4699.4f (4699.400390625 as a float) -> "%.0f" -> "4699"; 12_000f -> "12000"; 9.04f (9.0399999618 as a float) -> "9.0".
 */
class ConvolverPeakRowValueTest {

    private fun withUs(block: () -> Unit) {
        val saved = Locale.getDefault()
        Locale.setDefault(Locale.US)
        try { block() } finally { Locale.setDefault(saved) }
    }

    // TA1: Omitted (null): peakDb null; negative infinity (a silent kernel); NaN; positive infinity (non-finite); 0.0f; -3.0f (a cut); exactly 0.05f (the boundary is exclusive). Never an empty string: null.
    // TA2: the card shows no Peak gain row for a silent kernel, a unity or attenuating one, or an unmeasured one, and never prints "-inf" or "NaN".
    // TA3: cure C3, behaviour unchanged from the inline composable. Mutation: the threshold flipped to >= 0.05f prints "+0.1 dB" for 0.05f -> the boundary pin fails; the isFinite() guard dropped -> "+Infinity dB" for +inf.
    @Test
    fun `the row is omitted for null, non-finite, and gains at or below 0_05 dB`() = withUs {
        assertNull(convolverPeakRowValue(null, 4_699.4f))
        assertNull(convolverPeakRowValue(null, null))
        assertNull(convolverPeakRowValue(Float.NEGATIVE_INFINITY, null))
        assertNull(convolverPeakRowValue(Float.NEGATIVE_INFINITY, 1_000f))
        assertNull(convolverPeakRowValue(Float.NaN, 1_000f))
        assertNull(convolverPeakRowValue(Float.POSITIVE_INFINITY, 1_000f))
        assertNull(convolverPeakRowValue(0f, 1_000f))
        assertNull(convolverPeakRowValue(-3f, 1_000f))
        assertNull(convolverPeakRowValue(0.05f, 1_000f))
    }

    // TA1: "+6.0 dB @ 4699 Hz" for (6.0f, 4699.4f); "+9.0 dB @ 12000 Hz" for (9.04f, 12_000f); with the Hz null (a finite gain with no measured frequency) only "+6.0 dB"; just above the threshold (0.06f) prints "+0.1 dB".
    // TA2: the listener reads the peak's gain and the frequency it sits at, and only the gain when the engine has no frequency.
    // TA3: cure C3. Mutation: Hz printed with a decimal ("%.1f") -> "4699.4"; the " @ Hz" tail not dropped when Hz is null -> "+6.0 dB @ null Hz" / a crash; the plus sign dropped.
    @Test
    fun `the value reads gain and frequency, or the gain alone`() = withUs {
        assertEquals("+6.0 dB @ 4699 Hz", convolverPeakRowValue(6f, 4_699.4f))
        assertEquals("+9.0 dB @ 12000 Hz", convolverPeakRowValue(9.04f, 12_000f))
        assertEquals("+6.0 dB", convolverPeakRowValue(6f, null))
        assertEquals("+0.1 dB @ 100 Hz", convolverPeakRowValue(0.06f, 100f))
    }
}
