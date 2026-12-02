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

import com.voxmachinaaudio.player.data.Song
import com.voxmachinaaudio.player.data.db.SongLogicalMembershipEntity

/**
 * Pure helper for the "Skip Duplicates" branch of the add-time prompt.
 *
 * Given a flat `duplicateIds` list (as classified by [DedupePromptDetector])
 * the picker returns the songIds that should be persisted under the
 * "Skip Duplicates" decision:
 *
 *  - Groups already represented in the target playlist (via
 *    `existingResolvedIds`) → **dropped entirely**. Adding any candidate
 *    from such a group would produce a duplicate beside the existing
 *    entry — the very outcome the prompt exists to prevent.
 *  - Intra-batch-only duplicate groups → **one canonical kept**, chosen
 *    by the same `comparator` as the Library view's canonical-copy policy
 *    so the surviving entry matches what the user sees.
 *
 * Group-level origin classification is structural: existing-group
 * candidates can never escape the filter.
 *
 * Mirrors the test-attestation pattern of [DedupePromptDetector]: pure,
 * stateless, JVM-unit-testable without a ViewModel or Repository.
 */
object SkipDuplicatesPicker {

    fun pickCanonicalsToKeep(
        duplicateIds: List<Long>,
        existingResolvedIds: Set<Long>,
        memberships: List<SongLogicalMembershipEntity>,
        songsById: Map<Long, Song>,
        comparator: Comparator<Song>,
    ): List<Long> {
        if (duplicateIds.isEmpty()) return emptyList()
        val groupBySong: Map<Long, Long> =
            memberships.associate { it.songId to it.logicalSongId }
        val existingGroups: Set<Long> =
            existingResolvedIds.mapNotNullTo(HashSet()) { groupBySong[it] }

        val byGroup = duplicateIds.groupBy { groupBySong[it] }
        val keep = ArrayList<Long>(byGroup.size)
        for ((groupId, ids) in byGroup) {
            if (groupId == null) {
                // Songs without membership — defensive: detector classifies
                // these as unique, so this branch is unreachable for the
                // intended detector contract. Keep all to avoid silent loss
                // if the contract is ever weakened.
                keep += ids
                continue
            }
            // Group already present in the library: keep nothing.
            if (groupId in existingGroups) continue
            // Intra-batch-only group: keep one canonical.
            val songs = ids.mapNotNull { songsById[it] }
            keep += if (songs.isEmpty()) ids.first() else songs.sortedWith(comparator).first().id
        }
        return keep
    }
}
