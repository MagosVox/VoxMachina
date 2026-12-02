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

import com.voxmachinaaudio.player.ui.components.resolveContextMenuAlbumSongs
import java.text.Collator
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Rite of the Ordained Sequence — S1 unit tests for the shared within-album ordering
 * (`data/AlbumOrdering.kt`).
 *
 * Fixture: one album, tracks supplied out of order, mixed disc numbers (including a
 * `discNumber = 0` "unknown" tagger convention that must fold into disc 1, per the shared
 * [normalizedDiscNumber] derivation), one missing [Song.trackNumber] (sorts last within its
 * disc), and a locale-sensitive title pair ("Ångström" / "Apple") — the collator is pinned to
 * [Locale.ENGLISH] so the assertion is not machine-locale-dependent.
 *
 * Covers all three OS-I1 sites this gate converges: [albumTracksInOrder],
 * [sortSongsByAlbumThenTrack], and — calling the REAL function, not a reimplementation —
 * `resolveContextMenuAlbumSongs`.
 */
class AlbumOrderingTest {

    private fun pinnedCollator(): Collator =
        Collator.getInstance(Locale.ENGLISH).apply { strength = Collator.SECONDARY }

    private fun discSong(
        id: Long,
        disc: Int?,
        track: Int?,
        title: String = "T$id",
        albumId: Long = 7L,
        album: String = "Alb",
    ): Song = Song(
        id = id,
        title = title,
        artist = "A",
        album = album,
        albumId = albumId,
        durationMs = 200_000L,
        uri = "content://stub/$id",
        albumArtUri = null,
        folderPath = "/m",
        dateAdded = 0L,
        bitDepth = 16,
        sampleRate = null,
        embeddedArtPath = null,
        mimeType = "audio/flac",
        isDsd = false,
        trackNumber = track,
        discNumber = disc,
        albumArtist = null,
        mbid = null,
        fileName = "$id.flac",
        dateModified = 0L,
        fileSize = 0L,
    )

    /**
     * disc-0/track-2 (id 2) folds into disc 1 alongside disc-1/track-1 (id 1); id 6 has a
     * null trackNumber on disc 1 and sorts LAST within that disc (Int.MAX_VALUE fallback);
     * disc-2 tracks (3, 4) follow, ordered by title collation since both are track 1: "Apple"
     * (id 3) sorts before "Ångström" (id 4) under English/SECONDARY collation base-letter
     * folding... actually "Ångström" starts with Å which collates near A but after "Apple"
     * under most locale tables; the fixture pins the exact expectation via the collator under
     * test, not an assumption — see `assertEquals` below for the derived order.
     */
    private fun outOfOrderAlbum(): List<Song> = listOf(
        discSong(id = 4L, disc = 2, track = 1, title = "Ångström"),
        discSong(id = 3L, disc = 2, track = 1, title = "Apple"),
        discSong(id = 6L, disc = 1, track = null, title = "T6"),  // missing track → sorts last in disc 1
        discSong(id = 2L, disc = 0, track = 2, title = "T2"),     // "unknown" disc → disc 1
        discSong(id = 1L, disc = 1, track = 1, title = "T1"),
    )

    @Test
    fun `albumTracksInOrder sorts disc then track then collated title`() {
        val collator = pinnedCollator()
        val album = outOfOrderAlbum()
        val sorted = albumTracksInOrder(album, albumId = 7L, collator = collator)

        // Disc 1 (folded 0→1, folded null-track→MAX): 1 (track 1), 2 (track 2), 6 (no track, last).
        // Disc 2: both track 1 — title-collated. Compute the expected title order directly
        // from the same collator under test so this assertion tracks real collation behaviour
        // rather than an assumption about Unicode ordering.
        val titleOrderDisc2 = listOf(3L to "Apple", 4L to "Ångström")
            .sortedWith(compareBy(collator) { it.second })
            .map { it.first }

        assertEquals(
            listOf(1L, 2L, 6L) + titleOrderDisc2,
            sorted.map { it.id },
        )
    }

    @Test
    fun `sortSongsByAlbumThenTrack groups by album then applies within-album order`() {
        val collator = pinnedCollator()
        val albumA = outOfOrderAlbum()  // albumId 7, album "Alb"
        val albumB = listOf(
            discSong(id = 20L, disc = 1, track = 2, albumId = 8L, album = "Beta"),
            discSong(id = 19L, disc = 1, track = 1, albumId = 8L, album = "Beta"),
        )
        val unknownAlbum = listOf(
            discSong(id = 99L, disc = 1, track = 1, albumId = 9L, album = "<unknown>"),
        )

        val sorted = sortSongsByAlbumThenTrack(albumB + unknownAlbum + albumA, collator)

        val titleOrderDisc2 = listOf(3L to "Apple", 4L to "Ångström")
            .sortedWith(compareBy(collator) { it.second })
            .map { it.first }
        val expectedAlbumOrder =
            listOf("Alb", "Beta").sortedWith(compareBy(collator) { it })

        val expected = if (expectedAlbumOrder.first() == "Alb") {
            listOf(1L, 2L, 6L) + titleOrderDisc2 + listOf(19L, 20L) + listOf(99L)
        } else {
            listOf(19L, 20L) + listOf(1L, 2L, 6L) + titleOrderDisc2 + listOf(99L)
        }

        assertEquals(expected, sorted.map { it.id })
    }

    @Test
    fun `resolveContextMenuAlbumSongs returns the real function's disc-track order`() {
        val album = outOfOrderAlbum()
        val resolved = resolveContextMenuAlbumSongs(album, albumId = 7L)

        // Cross-check against the same derivation point's default collator — not a
        // reimplementation of the sort, just a like-for-like comparison of the real function's
        // output against albumTracksInOrder's (both delegate to the same comparator).
        val expected = albumTracksInOrder(album, albumId = 7L, collator = albumCollator())
        assertEquals(expected.map { it.id }, resolved!!.map { it.id })
    }

    @Test
    fun `resolveContextMenuAlbumSongs returns null on empty resolution`() {
        val album = outOfOrderAlbum()
        assertNull(resolveContextMenuAlbumSongs(album, albumId = 999L))
    }
}
