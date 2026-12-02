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
 * RecencyFreshness signal implementation.
 *
 * Computes: 1 - exp(-daysSinceLastWholeTrack(song) / 30).
 * Returns 1.0 if the song has never been played.
 *
 * This is the INVERSE of RecencyWeightedReplay: RecencyFreshness is high for tracks that
 * are either new/never-played or have not been played recently (lapsed). RecencyWeightedReplay
 * is high for tracks currently in heavy rotation.
 *
 * Score behaviour:
 *   - Never played → 1.0 (maximum freshness)
 *   - 30 days since last play → 1 - exp(-1.0) ≈ 0.63
 *   - 7 days since last play → 1 - exp(-0.23) ≈ 0.21
 *   - 1 day since last play → 1 - exp(-0.03) ≈ 0.03
 *
 * Used in the_forges_wager (weight=0.1) and the_genre_codex (weight=0.2) to provide a
 * small freshness tilt toward tracks the user hasn't heard recently.
 *
 * Days-since data from [RediscoveryContext.rollups.daysSinceLastWholeTrack]. Missing entry
 * = "never played" → returns 1.0.
 *
 * Range: (0.0, 1.0]. Params: [NoParams].
 */
public object RecencyFreshnessSignal : RediscoverySignal {

    override fun evaluate(song: SongEntity, ctx: RediscoveryContext, params: TypedParams): Double {
        val map = ctx.rollups.daysSinceLastWholeTrack ?: return 1.0
        val daysSince = map[song.id] ?: return 1.0
        if (daysSince == Int.MAX_VALUE) return 1.0
        return 1.0 - exp(-daysSince / DECAY_CONSTANT)
    }

    /** Exponential decay constant in days. */
    private const val DECAY_CONSTANT: Double = 30.0
}
