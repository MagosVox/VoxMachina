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

import com.voxmachinaaudio.player.engine.dsp.CrossfeedVoicing

/**
 * The detent grid of the two custom-crossfeed sliders: the cut frequency in 50 Hz
 * steps and the feed level in half-decibel steps, each spanning the bounds of
 * [CrossfeedVoicing]. A detent is a slider position, counted from 0 at the low end.
 */
internal object CrossfeedSliderGrid {
    /** Cut-frequency slider step, in Hz. */
    const val CUT_STEP_HZ = 50

    /** Level slider step, in tenths of a decibel (half a decibel). */
    const val LEVEL_STEP_TENTHS_DB = 5

    /** Number of positions on the cut-frequency slider (300 to 2000 Hz in 50 Hz steps). */
    const val CUT_DETENT_COUNT =
        (CrossfeedVoicing.MAX_CUT_HZ - CrossfeedVoicing.MIN_CUT_HZ) / CUT_STEP_HZ + 1

    /** Number of positions on the level slider (1.0 to 15.0 dB in half-decibel steps). */
    const val LEVEL_DETENT_COUNT =
        (CrossfeedVoicing.MAX_LEVEL_TENTHS_DB - CrossfeedVoicing.MIN_LEVEL_TENTHS_DB) / LEVEL_STEP_TENTHS_DB + 1

    /** Cut frequency in Hz at a slider position (0 is 300 Hz). */
    fun cutHzForDetent(detent: Int): Int =
        CrossfeedVoicing.MIN_CUT_HZ + detent.coerceIn(0, CUT_DETENT_COUNT - 1) * CUT_STEP_HZ

    /** Slider position nearest a cut frequency. */
    fun detentForCutHz(cutHz: Int): Int =
        ((cutHz.coerceIn(CrossfeedVoicing.MIN_CUT_HZ, CrossfeedVoicing.MAX_CUT_HZ) -
            CrossfeedVoicing.MIN_CUT_HZ + CUT_STEP_HZ / 2) / CUT_STEP_HZ)
            .coerceIn(0, CUT_DETENT_COUNT - 1)

    /** Feed level in tenths of a decibel at a slider position (0 is 1.0 dB). */
    fun levelTenthsForDetent(detent: Int): Int =
        CrossfeedVoicing.MIN_LEVEL_TENTHS_DB + detent.coerceIn(0, LEVEL_DETENT_COUNT - 1) * LEVEL_STEP_TENTHS_DB

    /** Slider position nearest a feed level in tenths of a decibel. */
    fun detentForLevelTenths(levelTenthsDb: Int): Int =
        ((levelTenthsDb.coerceIn(CrossfeedVoicing.MIN_LEVEL_TENTHS_DB, CrossfeedVoicing.MAX_LEVEL_TENTHS_DB) -
            CrossfeedVoicing.MIN_LEVEL_TENTHS_DB + LEVEL_STEP_TENTHS_DB / 2) / LEVEL_STEP_TENTHS_DB)
            .coerceIn(0, LEVEL_DETENT_COUNT - 1)
}
