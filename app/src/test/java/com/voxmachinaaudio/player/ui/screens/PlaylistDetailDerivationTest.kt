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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The pure derivation behind the playlist detail page and the Playlists tab's ghost count
 * ([derivePlaylistDetail], [cardGhostCountOf] in `PlaylistGhostRows.kt`) - D-RESTORED-GHOST-FLASH, Rite of
 * the Borne Scroll (Regent, 2026-10-28: "Cure here"). JVM-only: the verdict is a pure function of the playlist,
 * the library map and the two "read" flags, so it is pinned here without a screen.
 * Attestation charter: `Doctrine/test_attestation_charter.md` (`attestation.TA1`, `TA2`, `TA3`).
 */
class PlaylistDetailDerivationTest {

    private fun song(id: Long) = Song(
        id = id,
        title = "Title $id",
        artist = "Artist",
        album = "Album",
        albumId = 0L,
        durationMs = 200_000L,
        uri = "content://s/$id",
        albumArtUri = null,
        folderPath = "/m",
        dateAdded = id,
        bitDepth = 16,
        sampleRate = null,
        embeddedArtPath = null,
        mimeType = "audio/flac",
        isDsd = false,
        trackNumber = 1,
        discNumber = 1,
        albumArtist = null,
        mbid = null,
        fileName = "$id.flac",
        dateModified = id,
        fileSize = id * 1000L,
    )

    private val stored = PlaylistEntry.Ghost("/gone/a.flac", "Stored title", "Stored artist")
    private val playlist = Playlist(
        id = "p",
        name = "Mix",
        entries = listOf(PlaylistEntry.Resolved(1), PlaylistEntry.Resolved(2), stored),
    )
    private val fullMap = mapOf(1L to song(1), 2L to song(2))

    private fun derive(
        playlist: Playlist? = this.playlist,
        songMap: Map<Long, Song> = fullMap,
        manualLoaded: Boolean = true,
        songsLoaded: Boolean = true,
        isBitPerfect: Boolean = false,
        bitPerfectTracks: List<Song> = emptyList(),
    ) = derivePlaylistDetail(isBitPerfect, bitPerfectTracks, playlist, songMap, manualLoaded, songsLoaded)

    /**
     * TA1: Calls [derivePlaylistDetail] on a playlist of two Resolved entries and one stored Ghost, over the EMPTY
     *   seed map (the library table not yet read: `songsLoaded` false), and again with the playlist store not yet read
     *   (`manualLoaded` false, playlist null), and with both false; asserts each result is pending with no songs, no
     *   Ghost rows and no deleted ids.
     * TA2: Reopening the app straight onto a playlist after the system has killed it does not flash "0 tracks · 2
     *   unavailable", does not list every song as deleted, and does not offer "Remove all unavailable" over songs that
     *   are merely not read yet - a tap there would delete the listener's real tracks.
     * TA3: Preserves the Regent's never-hide-the-truth axiom (project memory `feedback_never_hide_the_truth.md`; Borne Scroll rite doc section 10.11) in its true sense
     *   (a verdict is withheld only while it cannot be known; the same predicates apply after) and
     *   D-RESTORED-GHOST-FLASH, the Regent's ruling "Cure here".
     */
    @Test
    fun `before the library or the playlists are read the derivation is pending and empty`() {
        listOf(
            derive(songMap = emptyMap(), songsLoaded = false),
            derive(playlist = null, manualLoaded = false),
            derive(playlist = null, songMap = emptyMap(), manualLoaded = false, songsLoaded = false),
        ).forEachIndexed { i, d ->
            assertTrue("case $i is pending", d.pending)
            assertEquals("case $i has no songs", emptyList<Song>(), d.resolvedSongs)
            assertEquals("case $i has no Ghost rows", emptyList<GhostDisplayInfo>(), d.ghostEntries)
            assertEquals("case $i has no deleted ids", emptySet<Long>(), d.deletedSongIds)
        }
    }

    /**
     * TA1: Calls [derivePlaylistDetail] with both flags true and a library map holding every Resolved song; asserts the
     *   songs are listed in entry order, the only Ghost row is the STORED explicit Ghost (no auto-detected row), and no
     *   id is deleted.
     * TA2: A playlist whose songs are all in the library shows all of them and no false "unavailable" row: once the
     *   library has been read, nothing is invented.
     * TA3: Preserves the unchanged predicates of D-RESTORED-GHOST-FLASH: ready with a full map yields no false ghost
     *   (`ghostDisplayInfos`' Resolved branch fires only for an absent song).
     */
    @Test
    fun `once both are read a full library yields the songs and no false ghost`() {
        val d = derive()
        assertFalse(d.pending)
        assertEquals(listOf(song(1), song(2)), d.resolvedSongs)
        assertEquals(1, d.ghostEntries.size)
        assertTrue("the one row is the stored explicit Ghost", d.ghostEntries.single().storedGhost == stored)
        assertEquals(emptySet<Long>(), d.deletedSongIds)
    }

    /**
     * TA1: Calls [derivePlaylistDetail] with both flags true and a library map LACKING song 2; asserts song 2 is an
     *   auto-detected Ghost row (`resolvedSongId` 2), is in `deletedSongIds`, is absent from the listed songs, and that
     *   song 1 is still listed; then asserts the same playlist over the same map is pending (and empty) with the
     *   `songsLoaded` flag false.
     * TA2: A song the listener really deleted shows as unavailable the moment the library has been read, and "Remove all
     *   unavailable" offers to drop exactly that song - the warning is never hidden, only never invented.
     * TA3: Preserves "Never hide truth" (the predicate is unchanged after the flag flips) and the Borne Scroll D-LEG-1
     *   count-line warning.
     */
    @Test
    fun `once both are read a truly missing song is a ghost and a deleted id`() {
        val oneSong = mapOf(1L to song(1))
        val d = derive(songMap = oneSong)
        assertFalse(d.pending)
        assertEquals(listOf(song(1)), d.resolvedSongs)
        assertEquals(setOf(2L), d.deletedSongIds)
        assertEquals(listOf<Long?>(2L, null), d.ghostEntries.map { it.resolvedSongId })
        assertTrue(derive(songMap = oneSong, songsLoaded = false).pending)
    }

    /**
     * TA1: Calls [derivePlaylistDetail] with `isBitPerfect` true, a list of two tracks, a null playlist, an empty map and
     *   both flags false; asserts the tracks are returned, there are no Ghost rows or deleted ids, and the result is not
     *   pending.
     * TA2: The BIT-PERFECT list opens at once on a restored page: it comes from the scanner's own list, not from the
     *   library table, so it is never held back.
     * TA3: Preserves the D-RESTORED-GHOST-FLASH exemption ("BIT-PERFECT is exempt; it uses `bitPerfectTracks`").
     */
    @Test
    fun `the bit-perfect list is never pending`() {
        val tracks = listOf(song(7), song(8))
        val d = derive(isBitPerfect = true, bitPerfectTracks = tracks, playlist = null, songMap = emptyMap(), manualLoaded = false, songsLoaded = false)
        assertFalse(d.pending)
        assertEquals(tracks, d.resolvedSongs)
        assertEquals(emptyList<GhostDisplayInfo>(), d.ghostEntries)
        assertEquals(emptySet<Long>(), d.deletedSongIds)
    }

    /**
     * TA1: Calls [derivePlaylistDetail] over a playlist holding only a stored explicit Ghost, once with the library not
     *   read and once with both read; asserts no Ghost row while pending and the stored Ghost's row afterwards; and with
     *   both read and a null playlist asserts an empty, not-pending result.
     * TA2: A track the listener's imported playlist could not match still appears in the unavailable list once the page
     *   has composed, and a page whose playlist is genuinely absent states its emptiness rather than waiting for ever.
     * TA3: Preserves the Regent's never-hide-the-truth axiom (project memory `feedback_never_hide_the_truth.md`; Borne Scroll rite doc section 10.11)
     *   (a stored Ghost is stored truth, shown once the page is ready) and the Borne Scroll S5/S11 rows.
     */
    @Test
    fun `a stored explicit ghost appears once ready and a missing playlist is not pending forever`() {
        val onlyGhost = Playlist("g", "Imported", listOf(stored))
        assertEquals(emptyList<GhostDisplayInfo>(), derive(playlist = onlyGhost, songMap = emptyMap(), songsLoaded = false).ghostEntries)
        val ready = derive(playlist = onlyGhost, songMap = emptyMap())
        assertEquals(1, ready.ghostEntries.size)
        assertEquals(0, ready.ghostEntries.single().entryIndex)
        val absent = derive(playlist = null)
        assertFalse(absent.pending)
        assertEquals(emptyList<Song>(), absent.resolvedSongs)
    }

    /**
     * TA1: Calls [cardGhostCountOf] with two stored Ghosts and three song ids of which one is absent from the predicate,
     *   with `songsLoaded` false and true; and with no stored Ghost, no ids and `songsLoaded` true.
     * TA2: The Playlists tab's card shows no warning triangle and no "not available on this device" popup while the
     *   library is unread - not even for the playlist's stored unmatched tracks, which the detail page also holds back
     *   until it is ready - and shows the true total (stored plus missing: three) the moment the library has been read.
     * TA3: Preserves D-RESTORED-GHOST-FLASH (the list's twin of the detail page's withholding; Veritas stored-Ghost-triangle P2) and the
     *   unchanged predicate, per the Regent's never-hide-the-truth axiom (project memory `feedback_never_hide_the_truth.md`; Borne Scroll rite doc section 10.11).
     */
    @Test
    fun `the card's ghost count, stored included, is zero until the library is read`() {
        val exists = { id: Long -> id != 2L }
        assertEquals(0, cardGhostCountOf(2, listOf(1, 2, 3), exists, songsLoaded = false))
        assertEquals(3, cardGhostCountOf(2, listOf(1, 2, 3), exists, songsLoaded = true))
        assertEquals(0, cardGhostCountOf(0, emptyList(), exists, songsLoaded = true))
        assertEquals("stored Ghosts alone are held back too", 0, cardGhostCountOf(2, emptyList(), exists, songsLoaded = false))
    }
}
