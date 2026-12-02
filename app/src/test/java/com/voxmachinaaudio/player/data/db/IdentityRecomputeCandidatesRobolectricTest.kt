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

package com.voxmachinaaudio.player.data.db

import androidx.room.Room
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Real-SQL proof for [SongDao.identityRecomputeCandidates] (the cohort-completeness gate)
 * and [SongDao.batchUpdateAlbumIds] — Rite of the Sundered Pressing — Gate 2.
 *
 * **Why Robolectric, not a hand-simulated predicate (contrast with
 * [SongDaoTagEnrichmentPredicateTest]'s pure-Kotlin mirror approach):** the completeness
 * query's `GROUP BY (album, COALESCE(NULLIF(TRIM(albumArtist), ''), artist)) ... HAVING
 * COUNT(*) = SUM(...)` clause plus the correlated `IN (...)` subquery is materially more
 * complex SQL than the flat boolean predicate `tagEnrichmentCandidates` uses — a
 * hand-written Kotlin mirror risks silently drifting from what SQLite actually executes
 * (e.g. NULL-grouping semantics, `COALESCE`/`NULLIF` edge cases). This test runs the REAL
 * `@Query` against a real in-memory Room database (same pattern as
 * [SanctumEventDaoAuguryUnlockedFlowRobolectricTest]) — no `fallbackToDestructiveMigration`
 * risk since Gate 2 has NO schema bump (verified: no new column, no new table).
 *
 * Coverage:
 *  - (I4) A 100%-enriched cohort's rows ARE returned; a partially-enriched cohort's rows
 *    are NOT returned — deferred-until-complete.
 *  - The identity-artist COALESCE expression groups rows the same way
 *    [FilesystemScanPolicy.syntheticAlbumId]'s cascade does (blank/null albumArtist falls
 *    back to artist).
 *  - [SongDao.batchUpdateAlbumIds] writes land atomically and are visible on read-back.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class IdentityRecomputeCandidatesRobolectricTest {

    private lateinit var db: AppDatabase
    private lateinit var dao: SongDao

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(
            RuntimeEnvironment.getApplication(),
            AppDatabase::class.java,
        )
            .fallbackToDestructiveMigration()
            .allowMainThreadQueries()
            .build()
        dao = db.songDao()
    }

    @After
    fun tearDown() {
        if (::db.isInitialized) db.close()
    }

    private fun song(
        id: Long,
        album: String,
        artist: String,
        albumArtist: String? = null,
        lastEnrichedDateModified: Long? = null,
        albumMedia: String? = null,
        albumBarcode: String? = null,
        albumId: Long = -1L,
    ) = SongEntity(
        id = id,
        title = "Track $id",
        artist = artist,
        album = album,
        albumId = albumId,
        durationMs = 180_000L,
        uri = "content://media/external/audio/media/$id",
        albumArtUri = null,
        embeddedArtPath = null,
        artResolved = false,
        canonicalLocation = "/music",
        fileName = "track$id.flac",
        dateAdded = 0L,
        bitDepth = null,
        sampleRate = null,
        dateModified = 1000L,
        sourceType = SongEntity.SOURCE_FILESYSTEM,
        albumArtist = albumArtist,
        lastEnrichedDateModified = lastEnrichedDateModified,
        albumMedia = albumMedia,
        albumBarcode = albumBarcode,
    )

    @Test
    fun `fully_enriched_cohort_rows_are_returned`() = runBlocking {
        dao.upsert(
            listOf(
                song(1L, album = "Bocanada", artist = "Gustavo Cerati", lastEnrichedDateModified = 1000L),
                song(2L, album = "Bocanada", artist = "Gustavo Cerati", lastEnrichedDateModified = 1000L),
            )
        )

        val candidates = dao.identityRecomputeCandidates()

        assertEquals(
            "Both rows of a 100%-enriched cohort must be returned",
            setOf(1L, 2L),
            candidates.map { it.id }.toSet(),
        )
    }

    @Test
    fun `partially_enriched_cohort_is_deferred_I4_not_returned_at_all`() = runBlocking {
        dao.upsert(
            listOf(
                song(1L, album = "Bocanada", artist = "Gustavo Cerati", lastEnrichedDateModified = 1000L),
                song(2L, album = "Bocanada", artist = "Gustavo Cerati", lastEnrichedDateModified = null), // straggler
            )
        )

        val candidates = dao.identityRecomputeCandidates()

        assertTrue(
            "A cohort where even ONE row lacks lastEnrichedDateModified must be excluded " +
                "entirely (I4 deferred-until-complete) — NEITHER row returned, not just the " +
                "straggler",
            candidates.isEmpty(),
        )
    }

    @Test
    fun `two_independent_cohorts_one_complete_one_partial_only_complete_cohort_returned`() = runBlocking {
        dao.upsert(
            listOf(
                // Cohort A: complete.
                song(1L, album = "Bocanada", artist = "Gustavo Cerati", lastEnrichedDateModified = 1000L),
                song(2L, album = "Bocanada", artist = "Gustavo Cerati", lastEnrichedDateModified = 1000L),
                // Cohort B: partial (row 4 straggler).
                song(3L, album = "Kind of Blue", artist = "Miles Davis", lastEnrichedDateModified = 1000L),
                song(4L, album = "Kind of Blue", artist = "Miles Davis", lastEnrichedDateModified = null),
            )
        )

        val candidates = dao.identityRecomputeCandidates()

        assertEquals(
            "Only cohort A's rows must be returned; cohort B is deferred in full",
            setOf(1L, 2L),
            candidates.map { it.id }.toSet(),
        )
    }

    @Test
    fun `identity_artist_coalesce_groups_blank_albumArtist_with_artist_fallback`() = runBlocking {
        // Row 1: albumArtist explicitly set to the SAME value as artist.
        // Row 2: albumArtist NULL, artist matches row 1's artist/albumArtist.
        // Row 3: albumArtist blank-string, artist matches too.
        // All three must be treated as ONE cohort (same COALESCE-derived identity-artist).
        dao.upsert(
            listOf(
                song(1L, album = "Bocanada", artist = "Gustavo Cerati", albumArtist = "Gustavo Cerati", lastEnrichedDateModified = 1000L),
                song(2L, album = "Bocanada", artist = "Gustavo Cerati", albumArtist = null, lastEnrichedDateModified = 1000L),
                song(3L, album = "Bocanada", artist = "Gustavo Cerati", albumArtist = "", lastEnrichedDateModified = 1000L),
            )
        )

        val candidates = dao.identityRecomputeCandidates()

        assertEquals(
            "All three rows (explicit albumArtist, null albumArtist, blank albumArtist) " +
                "must group into ONE cohort via the COALESCE(NULLIF(TRIM(albumArtist),''),artist) " +
                "expression — mirrors FilesystemScanPolicy.syntheticAlbumId's Kotlin cascade",
            setOf(1L, 2L, 3L),
            candidates.map { it.id }.toSet(),
        )
    }

    @Test
    fun `distinct_albumArtist_values_form_distinct_cohorts`() = runBlocking {
        dao.upsert(
            listOf(
                song(1L, album = "Now 90", artist = "Anyone", albumArtist = "Various Artists", lastEnrichedDateModified = 1000L),
                song(2L, album = "Now 90", artist = "Someone Else", albumArtist = "Various Artists", lastEnrichedDateModified = 1000L),
                // A DIFFERENT identity-artist for the same album title — distinct cohort,
                // independently gated on ITS OWN completeness.
                song(3L, album = "Now 90", artist = "Cover Band", albumArtist = "Tribute Act", lastEnrichedDateModified = null),
            )
        )

        val candidates = dao.identityRecomputeCandidates()

        assertEquals(
            "Rows 1+2 (identity-artist 'Various Artists', complete) must be returned; " +
                "row 3 (identity-artist 'Tribute Act', incomplete — its own single-row cohort " +
                "lacks lastEnrichedDateModified) must be excluded",
            setOf(1L, 2L),
            candidates.map { it.id }.toSet(),
        )
    }

    @Test
    fun `P1_case_variant_album_titles_group_into_ONE_cohort_folded_completeness_gate`() = runBlocking {
        // Rite of the Reunified Annal — P1. The completeness GROUP BY / composite key folds
        // TRIM(LOWER(...)) on both album and identity-artist. "Greatest Hits" and
        // "GREATEST HITS" (same identity-artist) must therefore form ONE cohort — both rows
        // returned together — matching the case-blind albumId hash. Pre-P1 (BINARY case)
        // they were two single-row cohorts, each independently gated.
        dao.upsert(
            listOf(
                song(1L, album = "Greatest Hits", artist = "Queen", lastEnrichedDateModified = 1000L),
                song(2L, album = "GREATEST HITS", artist = "Queen", lastEnrichedDateModified = 1000L),
            )
        )

        val candidates = dao.identityRecomputeCandidates()

        assertEquals(
            "Case-variant album titles must group into ONE folded cohort — both rows returned",
            setOf(1L, 2L),
            candidates.map { it.id }.toSet(),
        )
    }

    @Test
    fun `P1_case_variant_album_arts_survive_completeness_gate_together_not_split`() = runBlocking {
        // A single case-variant row lacking enrichment must hold its WHOLE folded cohort out
        // (I4 deferred-until-complete) — proving the two case-variants are ONE cohort, not two
        // independently-gated single-row cohorts. If the fold were absent, row 1 (its own
        // complete cohort) would return alone.
        dao.upsert(
            listOf(
                song(1L, album = "Greatest Hits", artist = "Queen", lastEnrichedDateModified = 1000L),
                song(2L, album = "GREATEST HITS", artist = "Queen", lastEnrichedDateModified = null), // straggler
            )
        )

        val candidates = dao.identityRecomputeCandidates()

        assertTrue(
            "One case-variant straggler must defer the ENTIRE folded cohort (both rows), " +
                "proving they are one cohort, not two — got: ${candidates.map { it.id }}",
            candidates.isEmpty(),
        )
    }

    @Test
    fun `P1_case_variant_identity_artist_groups_into_ONE_cohort`() = runBlocking {
        // The identity-artist half of the composite key is also folded: same album, but
        // albumArtist "Queen" vs "QUEEN" must collapse to one cohort.
        dao.upsert(
            listOf(
                song(1L, album = "Innuendo", artist = "x", albumArtist = "Queen", lastEnrichedDateModified = 1000L),
                song(2L, album = "Innuendo", artist = "x", albumArtist = "QUEEN", lastEnrichedDateModified = 1000L),
            )
        )

        val candidates = dao.identityRecomputeCandidates()

        assertEquals(
            "Case-variant identity-artist must fold into ONE cohort",
            setOf(1L, 2L),
            candidates.map { it.id }.toSet(),
        )
    }

    @Test
    fun `discriminator_columns_are_projected_correctly`() = runBlocking {
        dao.upsert(
            listOf(
                song(1L, album = "Bocanada", artist = "Gustavo Cerati", lastEnrichedDateModified = 1000L, albumMedia = "Vinyl"),
            )
        )

        val candidates = dao.identityRecomputeCandidates()
        val row = candidates.single { it.id == 1L }
        assertEquals("Vinyl", row.albumMedia)
    }

    @Test
    fun `marked_pressing_albumBarcode_column_is_projected_correctly`() = runBlocking {
        // Rite of the Marked Pressing — Gate 2. The @Query SELECT column list must carry
        // albumBarcode alongside the other discriminator columns — a data-class-only
        // addition without widening the SELECT is a Room projection-mismatch crash at
        // runtime (see identityRecomputeCandidates KDoc). Confirms the round-trip: a
        // populated albumBarcode column reads back unmangled on the projected row.
        dao.upsert(
            listOf(
                song(
                    1L,
                    album = "Nevermind",
                    artist = "Nirvana",
                    lastEnrichedDateModified = 1000L,
                    albumBarcode = "0720642442920",
                ),
            )
        )

        val candidates = dao.identityRecomputeCandidates()
        val row = candidates.single { it.id == 1L }
        assertEquals("0720642442920", row.albumBarcode)
    }

    @Test
    fun `batchUpdateAlbumIds_writes_land_and_are_visible_on_readback`() = runBlocking {
        dao.upsert(
            listOf(
                song(1L, album = "Bocanada", artist = "Gustavo Cerati", albumId = -111L),
                song(2L, album = "Bocanada", artist = "Gustavo Cerati", albumId = -111L),
            )
        )

        dao.batchUpdateAlbumIds(mapOf(1L to -222L, 2L to -222L))

        val updated1 = dao.findSongById(1L)
        val updated2 = dao.findSongById(2L)
        assertEquals(-222L, updated1?.albumId)
        assertEquals(-222L, updated2?.albumId)
    }

    @Test
    fun `batchUpdateAlbumIds_only_touches_specified_rows`() = runBlocking {
        dao.upsert(
            listOf(
                song(1L, album = "Bocanada", artist = "Gustavo Cerati", albumId = -111L),
                song(2L, album = "Kind of Blue", artist = "Miles Davis", albumId = -333L),
            )
        )

        dao.batchUpdateAlbumIds(mapOf(1L to -222L))

        assertEquals(-222L, dao.findSongById(1L)?.albumId)
        assertEquals(
            "Row 2 must be untouched — batchUpdateAlbumIds only writes the songIds present in the map",
            -333L,
            dao.findSongById(2L)?.albumId,
        )
    }
}
