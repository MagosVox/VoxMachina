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

package com.voxmachinaaudio.player.data

import java.text.Collator
import java.util.Locale

/**
 * The shared within-album track ordering (disc -> track number -> collated title) for the
 * three sites it serves: [MusicRepository.tracksByAlbum],
 * `resolveContextMenuAlbumSongs` (ui/components/TrackContextMenu.kt), and the playlist ALBUM
 * sort chip (ui/screens/PlaylistDetailScreen.kt).
 *
 * This is NOT the only disc -> track -> title ordering in the codebase.
 * `LibraryScreen.folderTrackComparator` and `MusicRepository.sorted`'s `ALBUM` /
 * `TRACK_NUMBER` arms carry the same shape but have not yet converged on this comparator
 * — do not assume completeness this code doesn't have.
 *
 * The disc key normalizes `null`, zero, and negative [Song.discNumber] to disc `1` via the
 * shared [normalizedDiscNumber] derivation point. This mirrors `groupTracksByDisc`
 * (ui/screens/AlbumDetailScreen.kt) EXACTLY — both route through the same helper — so the
 * sort order and the per-disc grouping agree: a `DISCNUMBER=0` "unknown" tagger convention
 * (admitted by `VorbisCommentDecoder`) must sort into the same disc-1 run it groups into,
 * else a disc-0 track would sort before a disc-1 track yet group INTO disc 1 (visual
 * disorder).
 *
 * **Signature note:** returns a *fresh* [Comparator] per call and takes the [Collator] as a
 * parameter — never a cached `object`/`val` comparator. `java.text.Collator` is not
 * thread-safe, and a singleton would freeze [Locale.getDefault] at first access.
 */
internal fun albumTrackComparator(collator: Collator): Comparator<Song> =
    discTrackTitleComparator(collator, { it.discNumber }, { it.trackNumber }, { it.title })

/**
 * The disc -> track number -> collated title ordering over any row type: the disc key is the
 * shared [normalizedDiscNumber] fold, a missing track number sorts last, and [title] breaks ties
 * through [collator]. [albumTrackComparator] and the network track sorts (Track, Album) share it; the local
 * folder comparator and the local ALBUM sort keep their own copies of the same shape.
 */
internal fun <T> discTrackTitleComparator(
    collator: Collator,
    disc: (T) -> Int?,
    track: (T) -> Int?,
    title: (T) -> String,
): Comparator<T> =
    compareBy<T> { normalizedDiscNumber(disc(it)) }
        .thenBy { track(it) ?: Int.MAX_VALUE }
        .thenBy(collator) { title(it) }

/**
 * A fresh, default-locale [Collator] configured for the within-album title tiebreak
 * ([albumTrackComparator]'s third key). Constructed fresh per call — see that function's
 * KDoc for why no singleton is cached.
 */
internal fun albumCollator(): Collator =
    Collator.getInstance(Locale.getDefault()).apply {
        strength = Collator.SECONDARY
    }

/**
 * An album's tracks, filtered by [albumId] and ordered disc -> track number -> collated
 * title via [albumTrackComparator]. [collator] defaults to a fresh [albumCollator] when the
 * caller has no already-scoped instance to reuse (e.g. a `remember`-scoped one in Compose).
 */
internal fun albumTracksInOrder(
    songs: List<Song>,
    albumId: Long,
    collator: Collator = albumCollator(),
): List<Song> =
    songs.filter { it.albumId == albumId }.sortedWith(albumTrackComparator(collator))

/**
 * Songs grouped by album (alphabetically, `<unknown>` album last), each album's tracks
 * ordered within it via [albumTrackComparator]. Used by the playlist ALBUM sort chip.
 *
 * **Pure view transform.** This function's output must never feed a `PlaylistRepository`
 * write (library_charter §IV.4) — callers use it for display/selection ordering only.
 *
 * **Groups by album string, not `albumId`.** The grouping key is [Song.album] (the raw
 * title string), not the album identity. Two *distinct* albums that happen to share an
 * identical title (e.g. two different "Greatest Hits") will interleave their tracks by
 * disc/track number within this view, since they collapse into one group. This is
 * view-only — no fidelity, persistence, dispatch, or selection-index impact — and is a
 * pre-existing shape: the inline sort this function replaced also keyed on the album
 * string. Documented so a maintainer isn't surprised by it; not a defect introduced here.
 */
internal fun sortSongsByAlbumThenTrack(songs: List<Song>, collator: Collator): List<Song> =
    songs.sortedWith(albumThenTrackComparator(collator))

/**
 * The comparator [sortSongsByAlbumThenTrack] sorts with (`<unknown>` album last, then album, then
 * [albumTrackComparator]), exposed so a caller that must order by something ELSE first (the Rooted
 * Scroll's folder key, `data/rooted/RootedMembership.kt`) composes it instead of copying the shape.
 * A fresh [Comparator] per call, for the reason [albumTrackComparator] gives.
 */
internal fun albumThenTrackComparator(collator: Collator): Comparator<Song> =
    compareBy<Song> { it.album == "<unknown>" }
        .thenBy(collator) { it.album }
        .then(albumTrackComparator(collator))
