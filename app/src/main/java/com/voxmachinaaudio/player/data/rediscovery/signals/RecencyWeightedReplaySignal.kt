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
 * RecencyWeightedReplay signal implementation.
 *
 * Computes: sigmoid(Σ exp(-daysSinceWholeTrackEvent / 30)) over all whole_track events
 * for the song in the last 90 days.
 *
 * Sigmoid form: Σ / (Σ + 3) — used instead of min(1.0, Σ)
 * to avoid top-end saturation that would flatten the representative-tier ranking for heavy
 * listeners. The sigmoid asymptotically approaches 1.0 but never reaches it, preserving
 * ordinal ranking across heavy-rotation songs. Divisor constant 3 gives the 50% mark at
 * Σ = 3, corresponding to roughly 3 recent plays (each decayed by their age).
 *
 * Days-since data comes from [RediscoveryContext.rollups.recencyReplayIndex] — a pre-computed
 * map from songId to list-of-days-since values for the last 90 days. This avoids any DB
 * access during signal evaluation (signals are pure, no I/O outside context).
 *
 * Range: [0.0, 1.0). Params: [NoParams].
 */
public object RecencyWeightedReplaySignal : RediscoverySignal {

    override fun evaluate(song: SongEntity, ctx: RediscoveryContext, params: TypedParams): Double {
        val daysList = ctx.rollups.recencyReplayIndex?.get(song.id) ?: emptyList()
        if (daysList.isEmpty()) return 0.0
        var rawSum = 0.0
        for (daysSince in daysList) {
            rawSum += exp(-daysSince / DECAY_CONSTANT)
        }
        return rawSum / (rawSum + SIGMOID_DIVISOR)
    }

    /** Exponential decay half-life in days. */
    private const val DECAY_CONSTANT: Double = 30.0

    /**
     * Sigmoid divisor.
     *
     * Replaces min(1.0, Σ) with Σ / (Σ + 3) to avoid top-end saturation. The constant 3
     * puts the 50% mark at Σ = 3 (roughly 3 recent plays), providing meaningful ordinal
     * spread across heavy-rotation songs.
     */
    private const val SIGMOID_DIVISOR: Double = 3.0
}
