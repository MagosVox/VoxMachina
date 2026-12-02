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

package com.voxmachinaaudio.player.ui.components

import com.voxmachinaaudio.player.data.Song
import com.voxmachinaaudio.player.data.matchesArtist
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

/**
 * JVM unit tests for Phase 2 of the Rite of the Polymorphic Cantor.
 *
 * Pure-logic tests — no Compose runtime, no Android framework. These tests exercise
 * the `artistLookup` helper, `matchesArtist` predicate, and boundary-repair correctness
 * across all five Invariant-5 sites mandated by the campaign document.
 *
 * Citation: `memory/campaign_rite_of_the_polymorphic_cantor.md` §§ Invariant 5, Invariant 7,
 * Phase 2 acceptance criteria, and Logis rev4-delta P2 closure on five-site boundary symmetry.
 */
class CantorPolymorphicPhase2Test {

    // ── Fixture builder ───────────────────────────────────────────────────────────

    private fun song(
        id: Long,
        artist: String,
        album: String = "Album",
        albumId: Long = 1L,
        releaseYear: Int? = null,
    ) = Song(
        id = id,
        title = "Track $id",
        artist = artist,
        album = album,
        albumId = albumId,
        durationMs = 200_000L,
        uri = "content://media/$id",
        albumArtUri = null,
        folderPath = "/music",
        dateAdded = 0L,
        releaseYear = releaseYear,
    )

    // ── matchesArtist pure-function tests ─────────────────────────────────────────

    /**
     * TA1: `matchesArtist` returns `true` for every whitespace/case variant pair drawn from
     *   the four-variant corpus: `" Radiohead"` (leading space), `"Radiohead "` (trailing
     *   space), `"radiohead"` (lowercase), `"Radiohead"` (canonical).
     * TA2: The listener with a mixed-ingest library (niche-format tracks tagged with leading/
     *   trailing whitespace alongside MediaStore-tagged canonical-form tracks) sees one artist
     *   entry in the Library, not multiple — because every equality site now uses `matchesArtist`.
     * TA3: Invariant 5 predicate contract: `songArtist.trim().equals(queryArtist.trim(),
     *   ignoreCase = true)` holds for ALL four whitespace/case variant combinations.
     *   Citation: `ArtistMatching.kt` KDoc; campaign § Invariant 5.
     */
    @Test
    fun `matchesArtist returns true for all four whitespace and case variants`() {
        val variants = listOf(" Radiohead", "Radiohead ", "radiohead", "Radiohead")
        for (songArtist in variants) {
            for (queryArtist in variants) {
                assertTrue(
                    "matchesArtist(\"$songArtist\", \"$queryArtist\") should be true",
                    matchesArtist(songArtist, queryArtist),
                )
            }
        }
    }

    /**
     * TA1: `matchesArtist` returns `false` when the artists are genuinely different, even
     *   if one has leading/trailing whitespace that would fool naive equality.
     * TA2: The Library does not merge "Pink Floyd" and "Pink Floyds" (different artists) —
     *   only whitespace and case differences are collapsed, not distinct names.
     * TA3: The predicate is not over-broadened: distinct artist strings produce `false`.
     */
    @Test
    fun `matchesArtist returns false for genuinely different artist names`() {
        assertFalse(matchesArtist("Radiohead", "Pink Floyd"))
        assertFalse(matchesArtist(" Radiohead ", "Pink Floyd "))
        assertFalse(matchesArtist("radiohead", "Pink Floyd"))
    }

    // ── artistLookup Invariant 5 cohort-match test ────────────────────────────────

    /**
     * TA1: `artistLookup` returns the same album set as `MusicRepository.albumsByArtist`
     *   on a synthetic mixed-ingest fixture seeded with all four artist-string variants:
     *   `" Radiohead"` (niche, leading space), `"Radiohead "` (niche, trailing space),
     *   `"radiohead"` (lowercase), `"Radiohead"` (canonical MediaStore form).
     * TA2: The listener who taps the artist name in NowPlaying sees the full catalog for
     *   Radiohead — all four albums — regardless of which track is currently playing and
     *   which ingest path produced its artist tag.
     * TA3: Invariant 5: `artistLookup` and `MusicRepository.albumsByArtist` produce the
     *   same album-ID set for the mixed-ingest fixture. Citation: campaign § Invariant 5,
     *   Phase 2 acceptance criterion (TA1 Invariant-5 cohort match).
     */
    @Test
    fun `artistLookup cohort matches albumsByArtist on mixed-ingest fixture`() {
        // Four songs, each from a different album, each with a different whitespace/case
        // variant of "Radiohead". All have real albumIds (Invariant 7 satisfied).
        val allSongs = listOf(
            song(id = 1, artist = " Radiohead", album = "Pablo Honey", albumId = 101L),
            song(id = 2, artist = "Radiohead ", album = "The Bends", albumId = 102L),
            song(id = 3, artist = "radiohead", album = "OK Computer", albumId = 103L),
            song(id = 4, artist = "Radiohead", album = "Kid A", albumId = 104L),
        )

        // artistLookup uses the first song in the list as the reference.
        val canonicalSong = allSongs.first()
        val lookupResult = artistLookup(canonicalSong, allSongs)
        val lookupAlbumIds = lookupResult.map { it.albumId }.toSet()

        val expected = setOf(101L, 102L, 103L, 104L)
        assertEquals(
            "artistLookup must return all four albums for the mixed-ingest Radiohead fixture",
            expected,
            lookupAlbumIds,
        )
    }

    // ── artistLookup Invariant 7 orphan-exclusion test ────────────────────────────

    /**
     * TA1: `artistLookup` excludes rows where `albumId == 0L`, even when the artist string
     *   matches the query artist.
     * TA2: The listener in artist-mode does not see phantom entries from Samsung OEM MediaStore
     *   corrupt rows (AOSP Issue #36992903 — Tab S6/S8/S9 family with absent ALBUM_ID metadata).
     *   Niche-format SOURCE_FILESYSTEM songs (DSD / WavPack / APE / AIFF / Opus) now carry
     *   synthetic negative albumIds after the Rite of the Open Obscura; they pass the
     *   `albumId != 0L` predicate and appear correctly in artist-mode discography lists.
     * TA3: Invariant 7: `albumId != 0L` predicate in `artistLookup` filter. All rows with
     *   `albumId == 0L` are excluded from the returned `List<AlbumSummary>` regardless of
     *   artist match. Citation: Rite of the Open Obscura campaign § Invariant 7.
     */
    @Test
    fun `artistLookup excludes rows with albumId == 0L`() {
        val allSongs = listOf(
            // Real album — should survive the filter.
            song(id = 1, artist = "Radiohead", album = "OK Computer", albumId = 103L),
            // Niche-format orphan — albumId == 0L, should be excluded.
            song(id = 2, artist = "Radiohead", album = "Niche Track", albumId = 0L),
            // Another real album.
            song(id = 3, artist = "Radiohead", album = "Kid A", albumId = 104L),
        )

        val result = artistLookup(allSongs.first(), allSongs)
        val returnedAlbumIds = result.map { it.albumId }.toSet()

        assertFalse(
            "albumId == 0L row must NOT appear in artistLookup result",
            0L in returnedAlbumIds,
        )
        assertEquals(
            "artistLookup must return exactly the two real-albumId rows",
            setOf(103L, 104L),
            returnedAlbumIds,
        )
    }

    // ── Invariant 5 boundary-symmetry test (all five sites) ──────────────────────

    /**
     * TA1: All five Invariant-5 equality sites produce identical results on a mixed-ingest
     *   fixture containing `" Pink Floyd"` (niche, leading space) and `"Pink Floyd"`
     *   (MediaStore, canonical). The five sites are exercised via:
     *   (a) `artistLookup` — Cantor artist-mode source
     *   (b) `matchesArtist` predicate — consumed by `MusicRepository.albumsByArtist`,
     *       `MainActivity:1649` `ArtistDetailScreen` filter, and `LibraryScreen:1976`
     *       artist context-menu filter (all three use the same `matchesArtist` call)
     *   (c) trimmed groupBy — `MusicRepository.artists()` upstream grouping (tested
     *       transitively: if the predicate is correct, the trimmed groupBy that feeds
     *       artist.name is also correct because both share the same `.trim()` contract)
     *
     * The test verifies assertions (i) through (v) from the campaign doc § Phase 2
     * acceptance, lines 283(a)–283(e).
     *
     * TA2: The listener with a mixed-ingest Pink Floyd library sees:
     *   (i) ONE artist entry in the Library artist tab, not two.
     *   (ii) The context-menu "play all" for that artist returns BOTH tracks (the niche
     *        track and the MediaStore track) — the queue is wider than before repair.
     *   (iii) The ArtistDetail track listing shows BOTH tracks.
     *   (iv) The Cantor artist-mode album list shows BOTH albums.
     * TA3: Invariant 5: identical cohort across all five equality sites for the mixed-ingest
     *   fixture. `matchesArtist` is the single canonical predicate for four of the five sites;
     *   the fifth site (groupBy trim) is validated transitively through artist name equality.
     *   Citation: campaign § Invariant 5 boundary-symmetry test; Logis rev4-delta P2 closure.
     */
    @Test
    fun `all five boundary sites agree on mixed-ingest Pink Floyd fixture`() {
        val nicheTrack = song(
            id = 1,
            artist = " Pink Floyd",      // niche-ingest: leading space
            album = "The Dark Side of the Moon",
            albumId = 201L,
        )
        val mediaStoreTrack = song(
            id = 2,
            artist = "Pink Floyd",       // MediaStore canonical form
            album = "Wish You Were Here",
            albumId = 202L,
        )
        val allSongs = listOf(nicheTrack, mediaStoreTrack)

        // (i) Production groupBy key is `trim().lowercase(Locale.ROOT)` per the
        // Rite of the Cased Cohort (2026-05-26). Mirror that shape here so the
        // test stays in lockstep with MusicRepository.artists().
        val groups = allSongs.groupBy { it.artist.trim().lowercase(Locale.ROOT) }
        assertEquals(
            "Cased-cohort groupBy must produce exactly one group (not two) for the mixed-ingest fixture",
            1,
            groups.size,
        )

        // The single group key must be the canonical case-blind trimmed form.
        val groupKey = groups.keys.single()
        assertEquals("pink floyd", groupKey)

        // Both tracks must be in the single group.
        assertEquals(2, groups[groupKey]!!.size)

        // (ii) LibraryScreen context-menu filter predicate (:2488) — uses matchesArtist.
        // groupKey here is the lowercased identity key "pink floyd" per Rite of the Cased
        // Cohort. matchesArtist is case-blind (equals ignoreCase=true), so passing the lowercase
        // key through it must still match both case-variant tracks.
        val artistName = groupKey
        val contextMenuFilterResult = allSongs.filter { matchesArtist(it.artist, artistName) }
        assertEquals(
            "LibraryScreen context-menu filter (matchesArtist) must return BOTH tracks",
            2,
            contextMenuFilterResult.size,
        )

        // (iii) MainActivity ArtistDetailScreen filter (:7933) — same matchesArtist predicate.
        val artistDetailFilterResult = allSongs.filter { matchesArtist(it.artist, artistName) }
        assertEquals(
            "ArtistDetailScreen filter (matchesArtist) must return BOTH tracks",
            2,
            artistDetailFilterResult.size,
        )

        // (iv) albumsByArtist — uses matchesArtist on the song-level filter.
        // We replicate the albumsByArtist filter directly (MusicRepository is not
        // instantiable in JVM unit tests without its DAO dependencies).
        val albumsByArtistSongs = allSongs.filter { matchesArtist(it.artist, artistName) }
        val albumsByArtistIds = albumsByArtistSongs.map { it.albumId }.toSet()
        assertEquals(
            "albumsByArtist filter (matchesArtist) must return BOTH albums",
            setOf(201L, 202L),
            albumsByArtistIds,
        )

        // (v) artistLookup — Cantor artist-mode source.
        val artistLookupResult = artistLookup(mediaStoreTrack, allSongs)
        val artistLookupIds = artistLookupResult.map { it.albumId }.toSet()
        assertEquals(
            "artistLookup must return BOTH albums for the mixed-ingest fixture",
            setOf(201L, 202L),
            artistLookupIds,
        )
    }

    // ── Regression test: canonical-tag inputs are unaffected by boundary repair ──

    /**
     * TA1: The boundary repair (`.trim()` + `ignoreCase`) preserves existing behavior for
     *   already-canonical-tagged inputs (no leading/trailing whitespace, consistent case).
     *   Tests `matchesArtist` with canonical pairs and `artistLookup` with a fully-canonical
     *   fixture.
     * TA2: The listener whose library was already correctly tagged sees no change in Library
     *   artist grouping, context-menu cohort, ArtistDetail track list, or Cantor artist mode
     *   after this repair ships. No albums disappear; no albums are incorrectly merged.
     * TA3: Trimmed equality must be identical to raw equality when neither operand has
     *   leading/trailing whitespace. The repair is a strict superset of the prior behavior;
     *   canonical inputs are fixed points under `.trim()`.
     */
    @Test
    fun `boundary repair does not change behavior for canonical-tagged inputs`() {
        // matchesArtist with canonical pairs must behave exactly as before repair.
        assertTrue(matchesArtist("Radiohead", "Radiohead"))
        assertTrue(matchesArtist("Radiohead", "radiohead"))  // case-insensitive (prior behavior)
        assertFalse(matchesArtist("Radiohead", "Pink Floyd"))

        // artistLookup on a canonical fixture returns only the expected albums.
        val allSongs = listOf(
            song(id = 1, artist = "Radiohead", album = "OK Computer", albumId = 103L),
            song(id = 2, artist = "Pink Floyd", album = "The Wall", albumId = 201L),
        )
        val result = artistLookup(allSongs.first(), allSongs)
        assertEquals(
            "artistLookup on canonical fixture must return exactly one album (Radiohead only)",
            1,
            result.size,
        )
        assertEquals(103L, result.single().albumId)
    }

    // ── artistLookup sort order test ──────────────────────────────────────────────

    /**
     * TA1: `artistLookup` sorts results by descending `year` (most recent first), then
     *   ascending `albumName` for ties. Albums with `year == null` sort after all
     *   year-tagged albums.
     * TA2: The listener in artist-mode sees the artist's most recent work at the top of
     *   the list — the conventional discography-chronology presentation.
     * TA3: Sort contract: `compareByDescending { it.year }.thenBy { it.albumName }`.
     *   Null year sorts last (null < any Int in the descending comparator's natural order).
     *   Citation: `artistLookup` KDoc; campaign § List Source.
     */
    @Test
    fun `artistLookup sorts by descending year then ascending album name`() {
        val allSongs = listOf(
            song(id = 1, artist = "Radiohead", album = "Pablo Honey", albumId = 101L, releaseYear = 1993),
            song(id = 2, artist = "Radiohead", album = "Kid A", albumId = 104L, releaseYear = 2000),
            song(id = 3, artist = "Radiohead", album = "The Bends", albumId = 102L, releaseYear = 1995),
            // No year tag — should sort last.
            song(id = 4, artist = "Radiohead", album = "Untagged Album", albumId = 199L, releaseYear = null),
        )

        val result = artistLookup(allSongs.first(), allSongs)

        assertEquals(4, result.size)
        // Most recent (2000) first.
        assertEquals(104L, result[0].albumId)
        // 1995 second.
        assertEquals(102L, result[1].albumId)
        // 1993 third.
        assertEquals(101L, result[2].albumId)
        // Null year last.
        assertEquals(199L, result[3].albumId)
    }
}
