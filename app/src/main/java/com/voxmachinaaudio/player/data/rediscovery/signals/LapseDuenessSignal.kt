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

package com.voxmachinaaudio.player.data.rediscovery.signals

import com.voxmachinaaudio.player.data.db.SongEntity
import com.voxmachinaaudio.player.data.rediscovery.NoParams
import com.voxmachinaaudio.player.data.rediscovery.RediscoveryContext
import com.voxmachinaaudio.player.data.rediscovery.RediscoverySignal
import com.voxmachinaaudio.player.data.rediscovery.TypedParams
import kotlin.math.exp

/**
 * LapseDueness signal implementation.
 *
 * Computes: 1 - exp(-daysSinceLastWholeTrack(song) / 60).
 *
 * Returns 0.0 if the song has no entry in [RediscoveryContext.rollups.daysSinceLastWholeTrack]
 * (i.e. the song was never played in the tracked window). The map absence is the early-exit
 * path — the signal does NOT pass through an Int.MAX_VALUE guard. This is the actual
 * implementation behavior.
 *
 * The predicate for lapsed_beloveds ensures only played tracks enter the candidate pool,
 * so 0.0 from "never played" will only arise if the signal is used outside that context.
 *
 * Score behaviour:
 *   - 30 days lapse → 1 - exp(-0.5) ≈ 0.39
 *   - 60 days lapse → 1 - exp(-1.0) ≈ 0.63
 *   - 90 days lapse → 1 - exp(-1.5) ≈ 0.78
 *
 * The weight bump to 0.7 in
 * lapsed_beloveds amplifies this score shape to favor deeply-lapsed tracks.
 *
 * Days-since data from [RediscoveryContext.rollups.daysSinceLastWholeTrack]. Missing entry
 * returns 0.0 directly (not via Int.MAX_VALUE path). Params: [NoParams].
 *
 * Range: [0.0, 1.0).
 */
public object LapseDuenessSignal : RediscoverySignal {

    override fun evaluate(song: SongEntity, ctx: RediscoveryContext, params: TypedParams): Double {
        val daysSince = ctx.rollups.daysSinceLastWholeTrack?.get(song.id) ?: return 0.0
        if (daysSince == Int.MAX_VALUE) return 0.0
        return 1.0 - exp(-daysSince / DECAY_CONSTANT)
    }

    /** Exponential decay constant in days. */
    private const val DECAY_CONSTANT: Double = 60.0
}
