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

package com.voxmachinaaudio.player.engine.session

import com.voxmachinaaudio.player.audio.diagnostics.CrossfadeStretch
import com.voxmachinaaudio.player.common.BeatGrid
import com.voxmachinaaudio.player.common.TempoGrid

/**
 * What a skip fade needs to match beats, carried by the T14 request: the [outgoing] track's grid, the [incoming] track's
 * head beat, whether the outgoing source seeks to the exact sample, and the publication of the figures of a mix that
 * runs matched (called on the pacing thread at its first chunk).
 */
internal class SkipMatch(
    val outgoing: TempoGrid,
    val incoming: BeatGrid,
    val exactSeek: Boolean,
    val onMatched: (CrossfadeStretch) -> Unit,
)
