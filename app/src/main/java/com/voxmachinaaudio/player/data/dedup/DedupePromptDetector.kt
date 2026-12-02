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

package com.voxmachinaaudio.player.data.dedup

import com.voxmachinaaudio.player.data.db.SongLogicalMembershipEntity

/**
 * Pure overlap-detection helper for the add-time dedup prompt. Stateless; given
 * identical inputs produces identical outputs.
 *
 * Mirrors the internal algorithm of
 * [com.voxmachinaaudio.player.ui.viewmodel.PlaybackViewModel.computeDedupePayload]
 * and exists as a free helper so JVM unit tests can exercise the
 * detection without spinning a full ViewModel.
 *
 * **Detection rule:**
 *  - For each candidate songId, look up its `logicalSongId` from
 *    [memberships]. Songs without a membership row cannot be deduped.
 *  - **Intra-batch overlap (b):** any two candidates share a logical
 *    group with each other.
 *  - **Existing-entry overlap (a):** a candidate shares a logical group
 *    with any [existingResolvedIds] entry.
 *  - Either firing → return non-null payload describing the duplicate /
 *    unique split. Neither firing → return null (silent persist).
 */
object DedupePromptDetector {

    enum class OverlapKind { IntraBatch, ExistingEntry }

    data class Payload(
        val playlistName: String,
        val duplicateIds: List<Long>,
        val uniqueIds: List<Long>,
        val overlapKinds: Set<OverlapKind>,
    )

    fun detect(
        playlistName: String,
        songIds: List<Long>,
        existingResolvedIds: Set<Long>,
        memberships: List<SongLogicalMembershipEntity>,
    ): Payload? {
        if (songIds.isEmpty()) return null
        val groupBySong: Map<Long, Long> = memberships.associate { it.songId to it.logicalSongId }

        val existingGroups: Set<Long> = existingResolvedIds.mapNotNullTo(HashSet()) { groupBySong[it] }

        val intraBatchGroupCounts = HashMap<Long, Int>()
        for (id in songIds) {
            val g = groupBySong[id] ?: continue
            intraBatchGroupCounts[g] = (intraBatchGroupCounts[g] ?: 0) + 1
        }

        val duplicates = ArrayList<Long>()
        val uniques = ArrayList<Long>()
        val overlapKinds = HashSet<OverlapKind>()

        for (id in songIds) {
            val g = groupBySong[id]
            val isIntraBatchDup = g != null && (intraBatchGroupCounts[g] ?: 0) > 1
            val isExistingDup = g != null && g in existingGroups
            when {
                g == null -> uniques.add(id)
                isIntraBatchDup || isExistingDup -> {
                    duplicates.add(id)
                    if (isIntraBatchDup) overlapKinds += OverlapKind.IntraBatch
                    if (isExistingDup) overlapKinds += OverlapKind.ExistingEntry
                }
                else -> uniques.add(id)
            }
        }
        if (duplicates.isEmpty()) return null
        return Payload(
            playlistName = playlistName,
            duplicateIds = duplicates,
            uniqueIds = uniques,
            overlapKinds = overlapKinds,
        )
    }
}
