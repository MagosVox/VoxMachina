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
import com.voxmachinaaudio.player.data.rediscovery.LapseAnchorParams
import com.voxmachinaaudio.player.data.rediscovery.RediscoveryContext
import com.voxmachinaaudio.player.data.rediscovery.RediscoverySignal
import com.voxmachinaaudio.player.data.rediscovery.TypedParams

/**
 * PastPeakDensity signal implementation.
 *
 * Computes: clamp(maxDensityPast30dWindow(song) / lapseAnchorThreshold, 0.0, 1.0).
 *
 * maxDensityPast30dWindow: the maximum number of whole_track events recorded for this song
 * in any contiguous 30-day window within the last 90 days. Computed from the
 * [RecencyReplayIndex] — the per-song list of days-since values — by counting how many
 * events fall within any 30-day span.
 *
 * Returns 0.0 if the song has no recency-replay entries (never played in last 90 days).
 *
 * Internal upper-bound clamp of the daysList to the last
 * 90 days (RECENCY_WINDOW_DAYS) as defense-in-depth against O(n²) pathology. The RecencyReplayIndex
 * is already bounded by the DAO query window, so this clamp is a structural guard only.
 *
 * Range: [0.0, 1.0]. Params: [LapseAnchorParams].
 */
public object PastPeakDensitySignal : RediscoverySignal {

    override fun evaluate(song: SongEntity, ctx: RediscoveryContext, params: TypedParams): Double {
        val lapseParams = params as LapseAnchorParams
        if (lapseParams.lapseAnchorThreshold <= 0) return 0.0

        val rawList = ctx.rollups.recencyReplayIndex?.get(song.id) ?: return 0.0
        if (rawList.isEmpty()) return 0.0

        // Defense-in-depth: clamp to last RECENCY_WINDOW_DAYS.
        val daysList = if (rawList.size > RECENCY_WINDOW_DAYS) rawList.takeLast(RECENCY_WINDOW_DAYS) else rawList

        val maxDensity = maxDensityIn30dWindow(daysList)
        return (maxDensity.toDouble() / lapseParams.lapseAnchorThreshold).coerceIn(0.0, 1.0)
    }

    /**
     * Compute the maximum number of events falling in any contiguous 30-day window.
     *
     * [daysList] is a list of "days-since-now" integers. For each event, we count how many
     * other events fall within 30 days later (i.e. daysSince in [event, event + 30]).
     * This O(n²) is acceptable because the list is bounded by [RECENCY_WINDOW_DAYS] entries.
     */
    private fun maxDensityIn30dWindow(daysList: List<Int>): Int {
        if (daysList.isEmpty()) return 0
        var maxCount = 0
        for (anchor in daysList) {
            val count = daysList.count { it in anchor..(anchor + WINDOW_DAYS) }
            if (count > maxCount) maxCount = count
        }
        return maxCount
    }

    /** Sliding window width in days. */
    private const val WINDOW_DAYS: Int = 30

    /** Defense-in-depth upper bound for daysList size. */
    private const val RECENCY_WINDOW_DAYS: Int = 90
}
