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

/**
 * Scored song entry produced by the scoring engine for input to greedy fair selection.
 *
 * [finalScore] already incorporates fatigue decay (invariant 4).
 * Ordering: finalScore DESC, song.id ASC (invariant 9, mandatory tiebreak).
 */
public data class ScoredEntry(
    val song: SongEntity,
    val finalScore: Double,
)

/**
 * Pure greedy fair-select function.
 *
 * Applies fairness caps post-sort (invariant 5). Input [ordered] must already be
 * sorted by (finalScore DESC, song.id ASC) — this function does NOT re-sort.
 *
 * Invariant 9: mandatory secondary key song.id ASC ensures deterministic tiebreaks.
 * The caller ([RediscoveryScoringEngine]) sorts before calling this function.
 *
 * [guards]: fairness caps (maxPerArtist, maxPerAlbum).
 * [cap]: maximum output size — total selected count never exceeds this value.
 *
 * Returns the selected subset, preserving input order among selected entries.
 */
public fun rediscoveryGreedyFairSelect(
    ordered: List<ScoredEntry>,
    guards: ShelfGuards,
    cap: Int,
): List<ScoredEntry> {
    val artistCount = mutableMapOf<String, Int>()
    val albumCount = mutableMapOf<Long, Int>()
    val selected = mutableListOf<ScoredEntry>()

    for (entry in ordered) {
        if (selected.size >= cap) break
        val artist = entry.song.artist
        val albumId = entry.song.albumId
        val ac = artistCount.getOrDefault(artist, 0)
        val alc = albumCount.getOrDefault(albumId, 0)
        if (ac >= guards.maxPerArtist) continue
        if (alc >= guards.maxPerAlbum) continue
        selected += entry
        artistCount[artist] = ac + 1
        albumCount[albumId] = alc + 1
    }

    return selected
}
