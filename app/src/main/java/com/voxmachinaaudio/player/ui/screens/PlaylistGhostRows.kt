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

package com.voxmachinaaudio.player.ui.screens

import com.voxmachinaaudio.player.data.PlaylistRepository.Playlist
import com.voxmachinaaudio.player.data.PlaylistRepository.PlaylistEntry
import com.voxmachinaaudio.player.data.Song
import com.voxmachinaaudio.player.data.m3u.M3uParser
import com.voxmachinaaudio.player.data.m3u.M3uScrollResolver

/**
 * The pure pieces of the playlist detail screen's Ghost rows: the display fallback, removal by position,
 * and an identity never being displayed. No Compose and no Android, so each is JVM-testable.
 */

/**
 * What an explicit Ghost row reads when its computed display is blank. A `NOT_CARRIED`
 * Ghost is a song that may still exist and play on this device (charter §VI.4), so the line must
 * not say "Deleted track" — that wording belongs to [REMOVED_TRACK_TITLE], the auto-detected
 * removed-from-library row. The wording is "Unknown track":
 * it says only that the Engine cannot name the track, which is true of
 * every blank-display Ghost.
 */
internal const val UNKNOWN_TRACK_TITLE = "Unknown track"

/** The auto-detected row for a Resolved entry whose song has left the library. */
internal const val REMOVED_TRACK_TITLE = "Deleted track"

/** The auto-detected row's stand-in for a path (the song's path is gone with the song). */
internal const val REMOVED_TRACK_PATH = "Removed from library"

/**
 * The title an explicit Ghost row displays: its stored title, else — only when its identity is
 * path-shaped ([M3uScrollResolver.isPathShaped]) — its path's file name, else, when that COMPUTED
 * display is blank (null, `""` or whitespace), [UNKNOWN_TRACK_TITLE]. A Ghost from an import can
 * carry an empty path and no title (`REMOVED`), and the row must never render blank.
 *
 * An opaque identity (`saf:…`, `<volume>:<relPath>`) is never displayed (§5.1), and that holds for
 * the title as much as for the path line: a title-less Ghost whose identity is not a path reads
 * [UNKNOWN_TRACK_TITLE] — never `extractFilename` of the identity, which would print the tail of
 * the opaque string.
 */
internal fun explicitGhostDisplayTitle(ghost: PlaylistEntry.Ghost): String {
    val computed = ghost.displayTitle
        ?: if (M3uScrollResolver.isPathShaped(ghost.originalPath)) M3uParser.extractFilename(ghost.originalPath) else ""
    return if (computed.isBlank()) UNKNOWN_TRACK_TITLE else computed
}

/**
 * The Ghost rows of [entries], in entry order. [songExists] says whether a Resolved entry's song is
 * still in the library: one that is not becomes an auto-detected row ([GhostDisplayInfo.resolvedSongId]
 * set, removed by song id); an explicit [PlaylistEntry.Ghost] becomes a row carrying its position in
 * the FULL [entries] list and the STORED Ghost itself, raw nullable fields intact — so the swipe
 * can compare-and-remove at that position and never rebuild the Ghost from the displayed (substituted)
 * title, which would never match a null-title Ghost.
 */
internal fun ghostDisplayInfos(
    entries: List<PlaylistEntry>,
    songExists: (Long) -> Boolean,
): List<GhostDisplayInfo> = buildList {
    entries.forEachIndexed { index, entry ->
        when (entry) {
            is PlaylistEntry.Resolved -> if (!songExists(entry.songId)) {
                add(
                    GhostDisplayInfo(
                        originalPath = REMOVED_TRACK_PATH,
                        displayTitle = REMOVED_TRACK_TITLE,
                        displayArtist = null,
                        resolvedSongId = entry.songId,
                    ),
                )
            }
            is PlaylistEntry.Ghost -> add(
                GhostDisplayInfo(
                    originalPath = entry.originalPath,
                    displayTitle = explicitGhostDisplayTitle(entry),
                    displayArtist = entry.displayArtist,
                    entryIndex = index,
                    storedGhost = entry,
                ),
            )
        }
    }
}

/**
 * One no-break space (U+00A0): a line of text that says nothing. A surface that withholds a count while
 * [derivePlaylistDetail] or [cardGhostCountOf] is not yet answerable renders this in the count's style,
 * so the slot keeps one text line of height.
 */
internal val PENDING_BLANK: String = Char(0x00A0).toString()

/**
 * What the playlist detail page derives from a playlist and the library: the songs it lists, the
 * Ghost rows it shows, and the song ids "Remove all unavailable" would delete — plus whether the
 * verdict is still [pending].
 */
internal data class PlaylistDetailDerivation(
    val resolvedSongs: List<Song>,
    val ghostEntries: List<GhostDisplayInfo>,
    /** The Resolved song ids absent from the library: what `removeAllGhosts` is handed. */
    val deletedSongIds: Set<Long>,
    /**
     * True while the page cannot yet tell a missing song from an unread library. The page then
     * renders no count, no warning and no empty-body text; it composes on the first truth.
     */
    val pending: Boolean,
)

/**
 * The playlist detail page's derivation (D-RESTORED-GHOST-FLASH), pure so it is JVM-testable.
 *
 * A Resolved entry reads as unavailable when its song is absent from [songMap]. Before the library
 * table has been read ([songsLoaded] false) [songMap] is only the empty seed, so every entry would
 * read as unavailable, and "Remove all unavailable" would be offered with every song's id: a false
 * statement beside a destructive action. Likewise the playlist itself is only the empty seed until
 * the repository has spoken ([manualLoaded] false). While either is false the derivation is
 * [PlaylistDetailDerivation.pending] and yields nothing: no songs, no Ghost rows, no deleted ids.
 * The BIT-PERFECT list is exempt: it comes from [bitPerfectTracks], never from [songMap].
 *
 * Once both are true the predicates are unchanged and nothing is withheld: a song truly absent from
 * the library is an unavailable row and a deleted id at once, and a stored explicit Ghost is shown.
 */
internal fun derivePlaylistDetail(
    isBitPerfect: Boolean,
    bitPerfectTracks: List<Song>,
    playlist: Playlist?,
    songMap: Map<Long, Song>,
    manualLoaded: Boolean,
    songsLoaded: Boolean,
): PlaylistDetailDerivation {
    if (isBitPerfect) {
        return PlaylistDetailDerivation(bitPerfectTracks, emptyList(), emptySet(), pending = false)
    }
    if (!manualLoaded || !songsLoaded) {
        return PlaylistDetailDerivation(emptyList(), emptyList(), emptySet(), pending = true)
    }
    if (playlist == null) {
        return PlaylistDetailDerivation(emptyList(), emptyList(), emptySet(), pending = false)
    }
    return PlaylistDetailDerivation(
        resolvedSongs = playlist.entries
            .filterIsInstance<PlaylistEntry.Resolved>()
            .mapNotNull { songMap[it.songId] },
        ghostEntries = ghostDisplayInfos(playlist.entries) { songMap.containsKey(it) },
        deletedSongIds = playlist.songIds.filter { songMap[it] == null }.toSet(),
        pending = false,
    )
}

/**
 * The ghost count a Playlists-tab card carries (its triangle and popup): the playlist's [storedGhosts]
 * plus its Resolved entries ([songIds]) whose song has left the library. Zero until the library table
 * has been read ([songsLoaded]): before then every entry would read as missing (a false triangle and a
 * false popup), and the detail page withholds the stored Ghosts too while it is pending, so the card and
 * the page agree. The same predicate as [derivePlaylistDetail] once loaded.
 */
internal fun cardGhostCountOf(
    storedGhosts: Int,
    songIds: List<Long>,
    songExists: (Long) -> Boolean,
    songsLoaded: Boolean,
): Int = if (songsLoaded) storedGhosts + songIds.count { !songExists(it) } else 0

/** How a swiped Ghost row is removed. */
internal sealed interface GhostRemoval {
    /** An auto-detected Ghost: its Resolved entry is removed by song id (the existing route). */
    data class BySongId(val songId: Long) : GhostRemoval

    /** An explicit Ghost: compare-and-remove [stored] at [index] of the full entry list. */
    data class AtIndex(val index: Int, val stored: PlaylistEntry.Ghost) : GhostRemoval

    /** The row carries neither a song id nor a position and a stored Ghost; nothing is removed. */
    data object None : GhostRemoval
}

/** The removal [ghost]'s swipe performs: by song id when auto-detected, else by position. */
internal fun ghostRemovalOf(ghost: GhostDisplayInfo): GhostRemoval {
    ghost.resolvedSongId?.let { return GhostRemoval.BySongId(it) }
    val stored = ghost.storedGhost
    return if (stored != null && ghost.entryIndex >= 0) GhostRemoval.AtIndex(ghost.entryIndex, stored) else GhostRemoval.None
}

/**
 * The path line [ViewUnavailableDialog][com.voxmachinaaudio.player.ui.screens.PlaylistDetailScreen]
 * shows under a Ghost's title, or null when there is none to show. An identity is opaque and
 * never displayed, so only a path-shaped [originalPath] ([M3uScrollResolver.isPathShaped])
 * is shown; a `saf:…` or `<volume>:<relPath>` identity, an empty path, or the `/storage/home`
 * mapping shows the title alone.
 *
 * **Scope.** "Opaque and never displayed" protects the Engine's OWN device-local identities
 * (the `canonicalLocation` forms above). A listener's own rooted path, drive-letter path or URL
 * (`scheme://…`) carried in a foreign M3U is not one: it is shown. That
 * widens what is shown toward charter §VI.4 and narrows nothing.
 */
internal fun ghostPathLine(originalPath: String): String? =
    originalPath.takeIf { M3uScrollResolver.isPathShaped(it) }

/**
 * What a Ghost row's Compose state is keyed on: the row ([ghost], its position and stored Ghost
 * included) AND the whole ghost list it sits in ([listSize], [listHash]).
 *
 * The list is part of the key because a row's identity is not its content. Imports produce Ghosts
 * that are EQUAL to one another (an empty path, no title, no artist — every `REMOVED` entry), and a
 * removal shifts every later row's position down by one, so after the first of three such rows is
 * removed, the row now at position 0 is equal to the row that was there. Keyed on the row alone, it
 * would inherit the removed row's collapsed state and render at zero height.
 * A removal always changes [listSize], so no surviving row can match a key it held
 * before; any other edit changes [listHash], barring a hash collision.
 *
 * **Re-key policy.** Any change to the ghost list — a rescan altering the auto-detected rows, a
 * same-size replacement — changes the key of every row, so each row's state starts afresh: an open
 * confirm dialog closes and a pending removal (the collapse delay) is cancelled, and the row
 * reappears. That fails closed — a removal is never reported that did not happen — and is the price
 * of never letting a row inherit another row's collapsed state.
 */
internal data class GhostRowStateKey(val ghost: GhostDisplayInfo, val listSize: Int, val listHash: Int)

/**
 * One Ghost row's two identities: the [lazyKey] the `LazyColumn` keys the item on, and the
 * [stateKey] its swipe, dialog and collapse state is keyed on.
 */
internal data class GhostRowIdentity(val lazyKey: String, val stateKey: GhostRowStateKey)

/**
 * The [GhostRowIdentity] of every row of [ghosts], in list order.
 *
 * The lazy key follows the row's CONTENT (the song id of an auto-detected row; path, title and
 * artist of an explicit one), not its ordinal, so removing one row leaves every other DISTINCT
 * row's item — and its placement animation — in place. Rows with equal content are separated by
 * an occurrence number (`#0`, `#1`, … in list order), so every key is unique by construction (a
 * duplicate key would crash the list). The declared limit: that number follows list order, so it
 * can shift when an earlier twin is removed — removing the first of `[T, X, T']` renumbers `T'`.
 * A hash collision between two different rows only shares a prefix: the occurrence number still
 * separates them.
 */
internal fun ghostRowIdentities(ghosts: List<GhostDisplayInfo>): List<GhostRowIdentity> {
    val seen = HashMap<Int, Int>()
    val size = ghosts.size
    val listHash = ghosts.hashCode()
    return ghosts.map { ghost ->
        val contentHash = java.util.Objects.hash(ghost.resolvedSongId, ghost.originalPath, ghost.displayTitle, ghost.displayArtist)
        val occurrence = seen.merge(contentHash, 1, Int::plus)!! - 1
        GhostRowIdentity(
            lazyKey = "ghost_${Integer.toHexString(contentHash)}#$occurrence",
            stateKey = GhostRowStateKey(ghost, size, listHash),
        )
    }
}
