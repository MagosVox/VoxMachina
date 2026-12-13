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

package com.voxmachinaaudio.player.ui.screens.dsp

import com.voxmachinaaudio.player.engine.dsp.CrossfeedPreset
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The detent grid of the two custom-crossfeed sliders (the engine lane's voicing type only; the grid is a UI
 * concern and the heretical lane has none). Every expectation is a number written here.
 */
class CrossfeedSliderGridTest {

    /**
     * TA1 (what tested): Asserts the detent counts (35 cut positions, 29 level positions) and the step constants
     *   (50 Hz, 5 tenths); that position 0 is 300 Hz and 1.0 dB and the last is 2000 Hz and 15.0 dB; that every
     *   detent's value is the stepped one and maps back to the same detent (round trip); that off-grid values go
     *   to the nearest detent (710 to 700, 740 to 750, 62 to 60, 63 to 65); and that positions and values beyond
     *   the ends clamp (-3 and 99; Int.MIN_VALUE and Int.MAX_VALUE).
     *
     * TA2 (user-observable): Each Custom slider runs from the range's low end to its high end in even steps, and
     *   a stored value that is off the grid lands on the nearest position instead of an error.
     *
     * TA3 (semantics): Preserves the detent grids (cut in 50 Hz steps, level in half-decibel steps) as one pure
     *   conversion per slider, spanning exactly the voicing type's bounds.
     */
    @Test
    fun `detent conversions step evenly, round trip and clamp at the ends`() {
        assertEquals(50, CrossfeedSliderGrid.CUT_STEP_HZ)
        assertEquals(5, CrossfeedSliderGrid.LEVEL_STEP_TENTHS_DB)
        assertEquals(35, CrossfeedSliderGrid.CUT_DETENT_COUNT)
        assertEquals(29, CrossfeedSliderGrid.LEVEL_DETENT_COUNT)
        assertEquals(300, CrossfeedSliderGrid.cutHzForDetent(0))
        assertEquals(2000, CrossfeedSliderGrid.cutHzForDetent(34))
        assertEquals(10, CrossfeedSliderGrid.levelTenthsForDetent(0))
        assertEquals(150, CrossfeedSliderGrid.levelTenthsForDetent(28))
        for (d in 0 until 35) {
            assertEquals("cut detent $d value", 300 + 50 * d, CrossfeedSliderGrid.cutHzForDetent(d))
            assertEquals("cut detent $d round trip", d, CrossfeedSliderGrid.detentForCutHz(CrossfeedSliderGrid.cutHzForDetent(d)))
        }
        for (d in 0 until 29) {
            assertEquals("level detent $d value", 10 + 5 * d, CrossfeedSliderGrid.levelTenthsForDetent(d))
            assertEquals("level detent $d round trip", d, CrossfeedSliderGrid.detentForLevelTenths(CrossfeedSliderGrid.levelTenthsForDetent(d)))
        }
        assertEquals(700, CrossfeedSliderGrid.cutHzForDetent(CrossfeedSliderGrid.detentForCutHz(710)))
        assertEquals(750, CrossfeedSliderGrid.cutHzForDetent(CrossfeedSliderGrid.detentForCutHz(740)))
        assertEquals(60, CrossfeedSliderGrid.levelTenthsForDetent(CrossfeedSliderGrid.detentForLevelTenths(62)))
        assertEquals(65, CrossfeedSliderGrid.levelTenthsForDetent(CrossfeedSliderGrid.detentForLevelTenths(63)))
        assertEquals(300, CrossfeedSliderGrid.cutHzForDetent(-3))
        assertEquals(2000, CrossfeedSliderGrid.cutHzForDetent(99))
        assertEquals(10, CrossfeedSliderGrid.levelTenthsForDetent(-3))
        assertEquals(150, CrossfeedSliderGrid.levelTenthsForDetent(99))
        assertEquals(0, CrossfeedSliderGrid.detentForCutHz(Int.MIN_VALUE))
        assertEquals(34, CrossfeedSliderGrid.detentForCutHz(Int.MAX_VALUE))
        assertEquals(0, CrossfeedSliderGrid.detentForLevelTenths(Int.MIN_VALUE))
        assertEquals(28, CrossfeedSliderGrid.detentForLevelTenths(Int.MAX_VALUE))
    }

    /**
     * TA1 (what tested): Takes each named preset's own voicing from the engine's preset table (LOW, MEDIUM,
     *   HIGH) and asserts the cut and the level each map to a detent whose value is exactly the preset's
     *   number, at positions 7, 8, 8 (cut) and 17, 10, 7 (level).
     *
     * TA2 (user-observable): Each Custom slider has a position for every value the preset rows use, so the
     *   listener can dial exactly Subtle, Natural or Strong and then move away from it.
     *
     * TA3 (semantics): Preserves that the detent grids contain the three presets' numbers (650 and 700 Hz; 4.5,
     *   6.0 and 9.5 dB).
     */
    @Test
    fun `the grids hold the three presets' own numbers`() {
        val named = listOf(CrossfeedPreset.LOW, CrossfeedPreset.MEDIUM, CrossfeedPreset.HIGH)
        val voicings = named.map { it.voicing!! }
        for ((preset, v) in named.zip(voicings)) {
            assertEquals("$preset cut on the grid", v.cutHz, CrossfeedSliderGrid.cutHzForDetent(CrossfeedSliderGrid.detentForCutHz(v.cutHz)))
            assertEquals("$preset level on the grid", v.levelTenthsDb, CrossfeedSliderGrid.levelTenthsForDetent(CrossfeedSliderGrid.detentForLevelTenths(v.levelTenthsDb)))
        }
        assertEquals(listOf(7, 8, 8), voicings.map { CrossfeedSliderGrid.detentForCutHz(it.cutHz) })
        assertEquals(listOf(17, 10, 7), voicings.map { CrossfeedSliderGrid.detentForLevelTenths(it.levelTenthsDb) })
    }
}
