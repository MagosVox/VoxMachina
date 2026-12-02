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

package com.voxmachinaaudio.player.data.rooted

import com.voxmachinaaudio.player.data.FolderNode
import com.voxmachinaaudio.player.data.FolderTreeBuilder
import com.voxmachinaaudio.player.data.LibrarySyncManager
import com.voxmachinaaudio.player.data.Song
import com.voxmachinaaudio.player.data.albumCollator
import com.voxmachinaaudio.player.data.albumThenTrackComparator
import java.text.Collator

/**
 * Who belongs to a [RootedScroll], in what order, and which folders may be chosen for one.
 * Pure: no Android, no I/O, no state.
 */
object RootedMembership {

    /**
     * True when [song] is a member of [rule].
     *
     * - `includeSubfolders`: [LibrarySyncManager.isWithinGrantedScope] over `listOf(rule.folder)`, called as
     *   it is: the one segment-safe prefix matcher, so `/Music/Rock` never takes
     *   `/Music/Rockabilly`. No third matcher is written here.
     * - Otherwise: `song.folderPath.trimEnd('/') == rule.folder`. This is the set `FolderNode.tracks` holds
     *   for that node BY CONSTRUCTION: [FolderTreeBuilder] groups every non-`saf:` row by exactly
     *   `folderPath.trimEnd('/')` and hands the group to the node bearing that path, so the two cannot
     *   differ by normalization. A blank [RootedScroll.folder] matches nothing: the tree never holds a
     *   row whose trimmed path is empty, and a rule must not claim one.
     *
     * The feed is the PHYSICAL library (`allSongsUnfiltered`), so a logical duplicate is its own member,
     * and a row on an unreachable root is a member too.
     */
    fun isMember(rule: RootedScroll, song: Song): Boolean =
        if (rule.folder.isBlank()) {
            false
        } else if (rule.includeSubfolders) {
            LibrarySyncManager.isWithinGrantedScope(song.folderPath, listOf(rule.folder))
        } else {
            song.folderPath.trimEnd('/') == rule.folder
        }

    /**
     * The members of [rule] among [songs], in the authored order Shuffle and the cards play: folder path, then the
     * shipped album shape ([albumThenTrackComparator]: album, disc, track, title), then file name, then
     * id, so the order is total and never depends on the feed's own order. The folder key is the
     * trimmed path, so one folder is one run however its rows were written. [collator] is the caller's
     * (a [Collator] is not thread-safe): a derivation makes one fresh per call, never a cached one.
     */
    fun members(rule: RootedScroll, songs: List<Song>, collator: Collator = albumCollator()): List<Song> =
        songs.filter { isMember(rule, it) }.sortedWith(memberOrder(collator))

    internal fun memberOrder(collator: Collator): Comparator<Song> =
        compareBy<Song, String>(collator) { it.folderPath.trimEnd('/') }
            .then(albumThenTrackComparator(collator))
            .thenBy(collator) { it.fileName }
            .thenBy { it.id }

    /**
     * True when [node] may be chosen as a scroll's folder: its recursive subtree holds at least
     * one track. That excludes the synthetic Other Sources node ([FolderTreeBuilder.OTHER_SOURCES_PATH]),
     * whose path is no real location, and the trackless, childless phantom roots that
     * `FolderTreeBuilder.detectVolumeRoots` makes from `volume:relPath` rows.
     */
    fun isSelectable(node: FolderNode): Boolean =
        node.path != FolderTreeBuilder.OTHER_SOURCES_PATH && holdsTracks(node)

    private fun holdsTracks(node: FolderNode): Boolean =
        node.tracks.isNotEmpty() || node.subfolders.any(::holdsTracks)
}
