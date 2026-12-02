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

package com.voxmachinaaudio.player.common

// The ONE pair of predicates both lanes decide the BassPrint readout's tier-2 and tier-3 clauses from. It lives in `common` because the
// heretical lane may import neither `engine.*`, `audio.*` nor `data.loudness` (charter.H1 hermeticity) and may not reach up into `ui`, while the readout (ui) and the
// factory (heretical) must read the same rule: the line, the card and the export cannot disagree.

/** The synthesis corner the stage runs tier 2 at: [cornerHz] where synthesis runs (`sigma > 0` and a corner selected), else null (synthesis is not named). */
internal fun benedictionSynthesisCornerHz(sigma: Double, cornerHz: Double?): Double? = cornerHz.takeIf { sigma > 0.0 }

/** Whether the stage shapes onsets (tier 3 runs: `shapingGain > 0`). */
internal fun benedictionShaping(shapingGain: Double): Boolean = shapingGain > 0.0
