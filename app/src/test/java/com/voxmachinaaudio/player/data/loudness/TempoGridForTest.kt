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
 */

package com.voxmachinaaudio.player.data.loudness

import com.voxmachinaaudio.player.audio.assay.BeatGrid
import com.voxmachinaaudio.player.audio.assay.TempoGrid

/** A grid with a 0.5 s beat at both ends and no blocks, in values a 4-byte float holds exactly. */
internal val foundTempo get() = TempoGrid(BeatGrid(0.5, 0.125), BeatGrid(0.5, 0.25), 0.0, 0.0, emptyList())

/** "Tried, no beat". */
internal val noTempo get() = TempoGrid.NONE
