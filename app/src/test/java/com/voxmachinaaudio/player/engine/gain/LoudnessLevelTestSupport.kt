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

package com.voxmachinaaudio.player.engine.gain

/**
 * Test-side writers for the sink-neutral measured level (Rite of the Returned Level). The controller's own
 * `setLoudnessGain(linear)` was retired with the level becoming a (want, credit, ceiling) triple; the tests that only need
 * "a loudness level of x" write it through these, with no credit and no ceiling (a cut or an unbounded want, as the old
 * stored linear was).
 */

/** Write a measured level of [wantDb], with no credit and no ceiling unless given. */
internal fun GainController.setLoudnessLevelDb(
    wantDb: Float,
    songId: Long = 0L,
    ceilingDb: Float = NO_CEILING_DB,
    peakValid: Boolean = true,
    creditable: Boolean = false,
    credit: () -> Float = { 0f },
) = setLoudnessLevel(LoudnessLevel(songId, wantDb, 0f, ceilingDb, peakValid, creditable), credit = credit) // G4: the 2nd positional is now `margin`

/** Write a measured level equal to the old stored [linear] scalar (a want of `20 log10(linear)`, unbounded). */
internal fun GainController.setLoudnessLinear(linear: Float) =
    setLoudnessLevelDb(if (linear <= 0f) 0f else (20.0 * Math.log10(linear.toDouble())).toFloat())
