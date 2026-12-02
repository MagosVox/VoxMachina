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

package com.voxmachinaaudio.player.data.rediscovery

import com.voxmachinaaudio.player.data.db.SongEntity
import com.voxmachinaaudio.player.data.rediscovery.rollups.RisingSongSignature
import com.voxmachinaaudio.player.data.rediscovery.vibe.CanonicalGenreFallback
import com.voxmachinaaudio.player.data.rediscovery.vibe.KeyCluster

/**
 * Resolves Mode A vs Mode B for a song in the the_forges_wager shelf.
 *
 * The WagerCrossGenreGuard enforces the cross-genre composer-exclusion constraint. For songs that pass the guard, this resolver
 * determines which matched branch fired:
 *
 *  - **Mode A (same composer, different genre):** composer matched AND the other matched
 *    dimension is tempo-band OR key-cluster (NOT genre). Voice: the composer goes elsewhere.
 *  - **Mode B (different composer, same tempo/key):** tempo OR key matched AND composer
 *    did NOT match. Voice: beside what claims you — same gait, different maker.
 *
 * Persisted as `"A"` or `"B"` in `shelf_materializations.wagerModeBySongId` JSON column. Only
 * `the_forges_wager` rows carry this field; all other slugs have it null.
 *
 * Default: `"A"` when mode cannot be unambiguously determined (song passes guard but
 * matched dims are ambiguous — should not occur in normal operation given the guard's
 * exclusive branches).
 */
public object WagerModeResolver {

    public const val MODE_A = "A"
    public const val MODE_B = "B"

    /**
     * Determine the wager mode for [song] given [risingSignatures].
     *
     * Returns [MODE_A] when composer is one of the matched dimensions (same composer,
     * different genre). Returns [MODE_B] when composer is not matched but tempo or key is
     * (different composer, same gait). Falls back to [MODE_A] on ambiguity.
     */
    public fun resolve(song: SongEntity, risingSignatures: List<RisingSongSignature>): String {
        if (risingSignatures.isEmpty()) return MODE_A

        val songGenreCanonical = song.genre?.let { CanonicalGenreFallback.resolveForMatching(it) }
        val songKeyCluster = song.initialKey?.let { key ->
            val camelot = KeyCluster.toCamelotPosition(key) ?: return@let null
            KeyCluster.all.firstOrNull { cluster -> camelot in cluster.camelotPositions }
        }
        val songTempoBand = song.bpm?.let { (it / 20) * 20 }
        val songComposer = song.composer

        for (sig in risingSignatures) {
            val matched = mutableListOf<String>()
            if (songGenreCanonical != null && sig.genre != null) {
                val sigCanonical = CanonicalGenreFallback.resolveForMatching(sig.genre)
                if (songGenreCanonical == sigCanonical) matched.add("genre")
            }
            if (songKeyCluster != null && sig.keyCluster != null && songKeyCluster == sig.keyCluster) {
                matched.add("key")
            }
            if (songTempoBand != null && sig.tempoBand != null && songTempoBand == sig.tempoBand) {
                matched.add("tempo")
            }
            if (songComposer != null && sig.composer != null &&
                songComposer.equals(sig.composer, ignoreCase = true)
            ) {
                matched.add("composer")
            }

            if (matched.size < 2) continue

            if ("composer" in matched) {
                val otherDims = matched - "composer"
                val hasTempoOrKey = "tempo" in otherDims || "key" in otherDims
                if (hasTempoOrKey) {
                    // Mode A: same composer, other matched dim is tempo or key (not genre).
                    return MODE_A
                }
            } else {
                // Mode B: composer not matched; tempo or key drove the adjacency.
                if ("tempo" in matched || "key" in matched) {
                    return MODE_B
                }
            }
        }

        // Default: Mode A (guard passed, ambiguous branch — defense-in-depth).
        return MODE_A
    }
}
