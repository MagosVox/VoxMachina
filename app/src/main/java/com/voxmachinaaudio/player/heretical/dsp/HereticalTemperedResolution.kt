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

// Zero engine.* or audio.* imports (charter.H1): the heretical-owned DTO the stage is reset with.
package com.voxmachinaaudio.player.heretical.dsp

/**
 * What the Basshead's Benediction's stage does to one heretical track, as the lane's own type: the
 * `RgComputed` shape. The service boundary resolves the track's row through the engine's one pure resolver and hands the lane these primitives, so
 * `heretical/` imports nothing from `engine.*`, `audio.*` or `data.loudness`. A null [HereticalTemperedResolution] at the stage is identity: the stage
 * leaves every sample untouched.
 *
 * @property shelfGain tier 1's `a` (never negative: the stage lifts only).
 * @property headroomLinear `H_t`, the stage's own float attenuation (1 when the bound sits at the file's peak).
 * @property sigma tier 2's synthesis gain (0 where withheld).
 * @property shapingGain tier 3's `k` (0 where withheld).
 * @property synthesisCornerHz the admissible corner tier 2's bank selects; null when no synthesis runs.
 * @property upperGain the fourth term's `g`: the stage adds `g·HP1(x)`, `HP1` the first-order high-pass at the upper corner; 0 where the term is withheld.
 *   No default: every build site states it (the service boundary passes the resolver's `upperGain`).
 */
data class HereticalTemperedResolution(
    val shelfGain: Double,
    val headroomLinear: Double,
    val sigma: Double,
    val shapingGain: Double,
    val synthesisCornerHz: Double?,
    val upperGain: Double,
)
