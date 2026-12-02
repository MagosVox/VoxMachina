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
import com.voxmachinaaudio.player.data.rediscovery.FateRollupParams
import com.voxmachinaaudio.player.data.rediscovery.RediscoveryContext
import com.voxmachinaaudio.player.data.rediscovery.RediscoverySignal
import com.voxmachinaaudio.player.data.rediscovery.TypedParams

/**
 * FateCount signal implementation.
 *
 * Computes: min(1.0, songFateCount / max(2, topFateCountInLibrary)).
 *
 * A "fate" event for song X is a whole_track for X whose 2 immediately-preceding events
 * in temporal order are session_start rows WITHOUT matching whole_track rows
 * (= 2 consecutive skips ended on X).
 *
 * Divisor is clamped to max(2, topFateCountInLibrary)
 * to avoid divide-by-zero on cold cohorts.
 *
 * The card-level gate ensures topFateCountInLibrary >= 2 before scoring arrives here;
 * the max(2, ...) clamp is defense-in-depth for any future consumer of this signal.
 *
 * songFateCount is read from [RediscoveryContext.rollups.fateRollup.perSongFateCount].
 *
 * Range: [0.0, 1.0]. Params: [FateRollupParams].
 */
public object FateCountSignal : RediscoverySignal {

    override fun evaluate(song: SongEntity, ctx: RediscoveryContext, params: TypedParams): Double {
        val fateParams = params as FateRollupParams
        val fateRollup = ctx.rollups.fateRollup ?: return 0.0
        val songFateCount = fateRollup.perSongFateCount[song.id] ?: 0
        if (songFateCount == 0) return 0.0
        val divisor = maxOf(MIN_DIVISOR, fateParams.topFateCountInLibrary)
        return (songFateCount.toDouble() / divisor).coerceIn(0.0, 1.0)
    }

    /**
     * Minimum divisor.
     *
     * Card-level gate ensures topFateCountInLibrary >= 2 before scoring; the clamp is
     * defense-in-depth for any future consumer.
     */
    private const val MIN_DIVISOR: Int = 2
}
