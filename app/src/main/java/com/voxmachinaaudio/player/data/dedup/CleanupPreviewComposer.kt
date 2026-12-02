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

import com.voxmachinaaudio.player.data.PlaylistRepository.PlaylistEntry
import com.voxmachinaaudio.player.data.Song
import com.voxmachinaaudio.player.data.db.SongLogicalMembershipEntity
import com.voxmachinaaudio.player.data.db.UserDedupOverrideEntity
import com.voxmachinaaudio.player.ui.viewmodel.PlaybackViewModel.CleanupPreviewEntry

/**
 * A track present more than once in a playlist as the SAME song.
 * Cleanup keeps the first copy and removes [extraCopies] later ones.
 *
 * @param songId       the repeated song.
 * @param extraCopies  how many later copies will be removed (always at least 1).
 */
data class RepeatPreviewEntry(
    val songId: Long,
    val extraCopies: Int,
)

/**
 * The per-playlist Clean Up Duplicates preview: cross-copy logical [groups] and same-song [repeats].
 * An empty preview (both lists empty) is a value, not an absence.
 */
data class CleanupPreview(
    val groups: List<CleanupPreviewEntry>,
    val repeats: List<RepeatPreviewEntry>,
    /** Entries Apply will actually remove: every occurrence of each dropped songId plus each repeat's extra copies. */
    val removedEntryCount: Int,
) {
    /** SongIds Apply removes wholesale: the union of every group's `removeIds`. */
    val dropSongIds: Set<Long> get() = groups.flatMapTo(HashSet()) { it.removeIds }

    /** SongIds Apply collapses to their first copy: the repeated songIds. */
    val collapseSongIds: Set<Long> get() = repeats.mapTo(HashSet()) { it.songId }

    /** True when there is nothing to remove. The single predicate for the dialog and Apply. */
    val isEmpty: Boolean get() = groups.isEmpty() && repeats.isEmpty()
}

/**
 * Pure composition of the Clean Up Duplicates preview. Stateless and JVM-testable, a sibling of
 * [DedupePromptDetector] and [SkipDuplicatesPicker].
 *
 * Groups: the cross-copy logical-group logic.
 * Repeats: computed independently of the group path and its early returns. A songId that the groups
 * remove wholesale is not listed as a repeat, nor is a songId absent from [songsById] (a track gone from
 * the library is treated as unavailable, like a Ghost, and is never collapsed).
 */
object CleanupPreviewComposer {

    /**
     * @param comparator canonical-copy comparator; `null` means the music repository is unavailable,
     *                   in which case no groups are composed (repeats still are).
     */
    fun compose(
        entries: List<PlaylistEntry>,
        memberships: List<SongLogicalMembershipEntity>,
        songsById: Map<Long, Song>,
        overrides: List<UserDedupOverrideEntity>,
        comparator: Comparator<Song>?,
    ): CleanupPreview {
        val resolvedIds = entries.filterIsInstance<PlaylistEntry.Resolved>().map { it.songId }
        val groups = composeGroups(resolvedIds, memberships, songsById, overrides, comparator)
        val groupRemoved = groups.flatMapTo(HashSet()) { it.removeIds }
        val repeats = composeRepeats(resolvedIds, groupRemoved, songsById)
        val removed = resolvedIds.count { it in groupRemoved } + repeats.sumOf { it.extraCopies }
        return CleanupPreview(groups = groups, repeats = repeats, removedEntryCount = removed)
    }

    private fun composeRepeats(
        resolvedIds: List<Long>,
        groupRemoved: Set<Long>,
        songsById: Map<Long, Song>,
    ): List<RepeatPreviewEntry> {
        val counts = LinkedHashMap<Long, Int>()
        for (id in resolvedIds) counts[id] = (counts[id] ?: 0) + 1
        return counts.entries
            .filter { it.value > 1 && it.key !in groupRemoved && it.key in songsById }
            .map { RepeatPreviewEntry(songId = it.key, extraCopies = it.value - 1) }
    }

    private fun composeGroups(
        resolvedIds: List<Long>,
        memberships: List<SongLogicalMembershipEntity>,
        songsById: Map<Long, Song>,
        overrides: List<UserDedupOverrideEntity>,
        comparator: Comparator<Song>?,
    ): List<CleanupPreviewEntry> {
        val distinctIds = resolvedIds.distinct()
        val groupBySong: Map<Long, Long> = memberships.associate { it.songId to it.logicalSongId }

        val byGroup = HashMap<Long, MutableList<Long>>()
        for (id in distinctIds) {
            val g = groupBySong[id] ?: continue
            byGroup.getOrPut(g) { ArrayList() }.add(id)
        }
        val multi = byGroup.filter { it.value.size > 1 }
        if (multi.isEmpty()) return emptyList()

        if (comparator == null) return emptyList()
        val overrideByFingerprint = overrides.associateBy { it.fingerprint }
        return multi.entries.sortedBy { it.key }.map { (groupId, ids) ->
            val songs = ids.mapNotNull { songsById[it] }
            val fp = if (songs.isNotEmpty()) fingerprintOf(songs.first().title, songs.first().artist, songs.first().durationMs) else ""
            val overrideId = overrideByFingerprint[fp]?.canonicalSongId
            val canonical = if (overrideId != null && overrideId in ids && songsById.containsKey(overrideId)) {
                overrideId
            } else if (songs.isNotEmpty()) {
                songs.sortedWith(comparator).first().id
            } else {
                ids.first()
            }
            CleanupPreviewEntry(
                logicalSongId = groupId,
                canonicalSongId = canonical,
                removeIds = ids.filter { it != canonical },
            )
        }
    }
}
