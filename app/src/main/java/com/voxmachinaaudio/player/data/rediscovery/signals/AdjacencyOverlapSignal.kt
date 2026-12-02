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
import com.voxmachinaaudio.player.data.rediscovery.RediscoveryContext
import com.voxmachinaaudio.player.data.rediscovery.RediscoverySignal
import com.voxmachinaaudio.player.data.rediscovery.RisingFavoritesParams
import com.voxmachinaaudio.player.data.rediscovery.TypedParams
import com.voxmachinaaudio.player.data.rediscovery.vibe.CanonicalGenreFallback
import com.voxmachinaaudio.player.data.rediscovery.vibe.KeyCluster

/**
 * AdjacencyOverlapSignal implementation.
 *
 * Computes: count of (genre, key-cluster, tempo-band, composer) dimensions overlapping
 * with the BEST rising signature, divided by the number of dimensions where BOTH the song
 * and the best signature have a non-null value. "Best" = the signature that maximises the
 * overlap count with this song.
 *
 * Tempo band: BPM quantized to 20-BPM buckets (bucket = (bpm / 20) * 20, integer division).
 * Key cluster: song.initialKey resolved to a [KeyCluster] via [KeyCluster.toCamelotPosition]
 *   and cluster membership check.
 * Genre: compared via canonical-set collapse.
 * Composer: verbatim case-insensitive equality.
 *
 * A null dimension on either the song or the signature is NOT counted as a match or present.
 *
 * Divisor is dynamic over dimensions where BOTH song
 * and best signature have non-null values, clamped to at least 1. A fixed divisor of 4
 * crushes sparse-tag hoarder libraries where 60% null composer + 30% null bpm + 20%
 * null key meant max possible score <= 0.5 for many candidates.
 *
 * SEPARATION NOTE: the cross-genre guard (composer + genre = fail;
 * composer + tempo/key = pass) is applied at the [WagerCrossGenreGuard] predicate layer,
 * NOT inside this signal. This signal returns the raw fractional overlap count; the guard
 * logic lives in the predicate evaluator. This preserves signal purity.
 *
 * Range: [0.0, 1.0]. Params: [RisingFavoritesParams].
 */
public object AdjacencyOverlapSignal : RediscoverySignal {

    override fun evaluate(song: SongEntity, ctx: RediscoveryContext, params: TypedParams): Double {
        val rParams = params as RisingFavoritesParams
        if (rParams.signatures.isEmpty()) return 0.0

        val songTempoBand = song.bpm?.let { tempoBand(it) }
        val songKeyCluster = song.initialKey?.let { key ->
            val camelot = KeyCluster.toCamelotPosition(key) ?: return@let null
            KeyCluster.all.firstOrNull { cluster -> camelot in cluster.camelotPositions }
        }
        val songGenreCanonical = song.genre?.let { CanonicalGenreFallback.resolveForMatching(it) }
        val songComposer = song.composer

        var maxOverlap = 0
        var divisorForBest = 1

        for (sig in rParams.signatures) {
            var overlap = 0
            var presentDims = 0

            if (songGenreCanonical != null && sig.genre != null) {
                presentDims++
                val sigCanonical = CanonicalGenreFallback.resolveForMatching(sig.genre)
                if (songGenreCanonical == sigCanonical) overlap++
            }
            if (songKeyCluster != null && sig.keyCluster != null) {
                presentDims++
                if (songKeyCluster == sig.keyCluster) overlap++
            }
            if (songTempoBand != null && sig.tempoBand != null) {
                presentDims++
                if (songTempoBand == sig.tempoBand) overlap++
            }
            if (songComposer != null && sig.composer != null) {
                presentDims++
                if (songComposer.equals(sig.composer, ignoreCase = true)) overlap++
            }

            if (overlap > maxOverlap) {
                maxOverlap = overlap
                divisorForBest = presentDims.coerceAtLeast(1)
            }
        }

        return maxOverlap.toDouble() / divisorForBest
    }

    /** Quantize BPM to 20-BPM bands: bucket = (bpm / 20) * 20. */
    private fun tempoBand(bpm: Int): Int = (bpm / 20) * 20
}
