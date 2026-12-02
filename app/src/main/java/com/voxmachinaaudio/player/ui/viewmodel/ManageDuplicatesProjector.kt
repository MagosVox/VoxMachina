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

package com.voxmachinaaudio.player.ui.viewmodel

import com.voxmachinaaudio.player.data.Song
import com.voxmachinaaudio.player.data.db.UserDedupOverrideEntity
import com.voxmachinaaudio.player.data.db.SongSplitOverrideEntity

/**
 * Pure projection function for the Manage Duplicates screen.
 *
 * Groups [songs] by [fingerprintFn], filters singleton groups, resolves the
 * canonical member per group, and returns the rows the screen renders. Extracted
 * from the [PlaybackViewModel.manageDuplicatesGroups] combine lambda so the logic
 * is directly testable without a coroutine / StateFlow harness.
 *
 * @param songs        Full physical song list (all copies, including split-marked).
 * @param overrides    All `user_dedup_overrides` rows.
 * @param splits       All `song_split_override` rows.
 * @param comparator   Canonical-copy ordering comparator (preference-derived).
 * @param fingerprintFn Maps a [Song] to its fingerprint string.
 * @return Rows ordered by `members.minOf { it.id }` ascending; groups with
 *         exactly one physical member are excluded.
 */
internal fun projectLogicalGroups(
    songs: List<Song>,
    overrides: List<UserDedupOverrideEntity>,
    splits: List<SongSplitOverrideEntity>,
    comparator: Comparator<Song>,
    fingerprintFn: (Song) -> String,
): List<PlaybackViewModel.LogicalGroupRow> {
    val splitIds: Set<Long> = splits.map { it.songId }.toSet()
    val overrideByFingerprint = overrides.associateBy { it.fingerprint }

    val byFingerprint: Map<String, List<Song>> = songs.groupBy { fingerprintFn(it) }

    return byFingerprint.entries
        .filter { (_, members) -> members.size > 1 }
        .sortedBy { (_, members) -> members.minOf { it.id } }
        .map { (fp, members) ->
            val nonSplit = members.filter { it.id !in splitIds }
            val override = overrideByFingerprint[fp]?.canonicalSongId
            val nonSplitIds: Set<Long> = nonSplit.map { it.id }.toSet()
            val explicit = override != null && override in nonSplitIds
            val canonicalId = if (explicit) {
                override!!
            } else if (nonSplit.isNotEmpty()) {
                nonSplit.sortedWith(comparator).first().id
            } else {
                members.sortedWith(comparator).first().id
            }
            val ordered = members.sortedBy { it.id }
            PlaybackViewModel.LogicalGroupRow(
                fingerprint = fp,
                canonicalSongId = canonicalId,
                members = ordered,
                splitMemberIds = members.map { it.id }.filter { it in splitIds }.toSet(),
                isCanonicalExplicit = explicit,
            )
        }
}
