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

package com.voxmachinaaudio.player.network.library

import java.text.Collator

/**
 * The folder sort's choices, the local folder sort's own (title, artist, album, file name, track number,
 * recently added, oldest added). File name, track number and the two recency orders are pruned on a listing
 * whose rows carry no such field (see `availableClientSortKeys`).
 */
internal val FOLDER_SORTABLE_KEYS: Set<BrowseSort> = setOf(
    BrowseSort.TITLE,
    BrowseSort.ARTIST,
    BrowseSort.ALBUM,
    BrowseSort.FILENAME,
    BrowseSort.TRACK,
    BrowseSort.RECENT,
    BrowseSort.OLDEST,
)

/** One subfolder of a [FolderListing]: the [id] a fetch of it takes, and the [name] its siblings are ordered by. */
internal class FolderEntry(val id: String, val name: String)

/** One directory as [walkFolderTree] reads it: its subfolders and its own songs. */
internal class FolderListing<T>(val folders: List<FolderEntry>, val songs: List<T>)

/**
 * The songs of a whole folder tree, depth-first: a directory's own songs, then each subfolder's, every
 * level's subfolders by name in [collator] order, one directory fetched at a time, each directory and song
 * taken once, no cap. [fetchRoot] reads the folder the walk starts from ([rootId] is its directory id when
 * it has one, so the walk never reads it again); [fetchDirectory] reads one subfolder by id. [songId] is a
 * song's identity. [onProgress] is called with the count gathered so far after each directory. A fault in
 * either fetch propagates and no song is returned.
 */
internal suspend fun <T> walkFolderTree(
    collator: Collator,
    rootId: String?,
    fetchRoot: suspend () -> FolderListing<T>,
    fetchDirectory: suspend (String) -> FolderListing<T>,
    songId: (T) -> String,
    onProgress: (Int) -> Unit,
): List<T> {
    val songs = ArrayList<T>()
    val seenSongs = HashSet<String>()
    val seenDirs = HashSet<String>()
    val pending = ArrayDeque<String>()
    // Subfolders walk by name at every level, as the local folder tree orders them.
    fun take(listing: FolderListing<T>) {
        listing.songs.filterTo(songs) { seenSongs.add(songId(it)) }
        pending.addAll(0, listing.folders.sortedWith(compareBy(collator) { it.name }).map { it.id }.distinct())
        onProgress(songs.size)
    }
    val first = fetchRoot()
    rootId?.let { seenDirs.add(it) }
    take(first)
    while (pending.isNotEmpty()) {
        val id = pending.removeFirst()
        if (!seenDirs.add(id)) continue
        take(fetchDirectory(id))
    }
    return songs
}
