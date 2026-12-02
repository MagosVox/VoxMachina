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

package com.voxmachinaaudio.player.data.enrichment.discogs

import androidx.room.Room
import com.voxmachinaaudio.player.data.db.AppDatabase
import com.voxmachinaaudio.player.data.db.SongEntity
import kotlinx.coroutines.flow.first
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
 * [DiscogsReviewRepository.observeQueueRows] — Rite of the Faithful
 * Concordance, Gate 2 ("Surfaced Concordance"), FC-4. `memory/proposed/
 * campaign_rite_of_the_faithful_concordance.md` §4 G2, §5 FC-4.
 *
 * Real in-memory Room [AppDatabase] (not fakes) — mirrors
 * [com.voxmachinaaudio.player.data.enrichment.review.EnrichmentReviewRepositoryTest]'s
 * own posture, exercising the REAL three-way [kotlinx.coroutines.flow.combine]
 * this repository's own class KDoc describes, not a re-assertion of the
 * `mapNotNull`/`when` logic against fakes.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class DiscogsReviewRepositoryTest {

    private lateinit var db: AppDatabase
    private lateinit var repository: DiscogsReviewRepository

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
            .fallbackToDestructiveMigration()
            .allowMainThreadQueries()
            .build()
        repository = DiscogsReviewRepository(db.pendingDiscogsEnrichmentDao(), db.reviewProjectionDao())
    }

    @After
    fun tearDown() {
        db.close()
    }

    private fun song(id: Long, title: String = "Song $id") = SongEntity(
        id = id,
        title = title,
        artist = "Artist",
        album = "Album",
        albumId = 1L,
        durationMs = 180_000L,
        uri = "content://fake/$id",
        albumArtUri = null,
        embeddedArtPath = null,
        artResolved = false,
        canonicalLocation = "loc/$id",
        dateAdded = 0L,
        bitDepth = 16,
        sampleRate = 44_100,
    )

    private fun pending(songId: Long, stage: DiscogsFetchStage) = PendingDiscogsEnrichmentEntity(
        songId = songId,
        stage = stage,
        createdAtMs = 0L,
        updatedAtMs = 0L,
    )

    private fun candidate(songId: Long, rank: Int = 0) = DiscogsCandidateEntity(
        songId = songId,
        discogsReleaseId = 100L + rank,
        title = "Boards Of Canada - Geogaddi",
        year = "2002",
        genres = "Electronic",
        styles = "IDM",
        labels = "Warp Records",
        catalogNumber = "WARPCD177",
        country = "UK",
        relevance = 0.9,
        isExactMatch = true,
        rank = rank,
    )

    // =========================================================================
    // FC-4 — the load-bearing new behavior. A terminal (DONE/FAILED) row with
    // an EMPTY candidate list must now surface as a Ready no-match row,
    // never dropped by mapNotNull.
    // =========================================================================

    @Test
    fun `a DONE row with NO candidates surfaces as a Ready no-match row, never dropped`() = runBlocking {
        db.songDao().upsert(listOf(song(1L)))
        db.pendingDiscogsEnrichmentDao().upsert(pending(1L, DiscogsFetchStage.DONE))
        // Deliberately no db.discogsCandidateDao().insertAll(...) call.

        val rows = repository.observeQueueRows().first()

        assertEquals("the no-match song must surface, not vanish", 1, rows.size)
        val row = rows.single() as DiscogsReviewRow.Ready
        assertEquals(1L, row.songId)
        assertTrue("a no-candidate row's own candidate list must genuinely be empty", row.candidate.candidates.isEmpty())
        assertEquals(0.0, row.candidate.relevance, 0.0)
        assertEquals(false, row.candidate.isExactMatch)
        assertTrue("no primary candidate -> no comparisons -> nothing fillable", row.candidate.fillableFields.isEmpty())
    }

    @Test
    fun `a FAILED row with NO candidates also surfaces as a Ready no-match row`() = runBlocking {
        db.songDao().upsert(listOf(song(1L)))
        db.pendingDiscogsEnrichmentDao().upsert(pending(1L, DiscogsFetchStage.FAILED))

        val rows = repository.observeQueueRows().first()

        assertEquals(1, rows.size)
        val row = rows.single() as DiscogsReviewRow.Ready
        assertTrue(row.candidate.candidates.isEmpty())
    }

    @Test
    fun `a terminal row WITH candidates still yields a normal Ready row, unaffected by FC-4`() = runBlocking {
        db.songDao().upsert(listOf(song(1L)))
        db.pendingDiscogsEnrichmentDao().upsert(pending(1L, DiscogsFetchStage.DONE))
        db.discogsCandidateDao().insertAll(listOf(candidate(1L)))

        val rows = repository.observeQueueRows().first()

        assertEquals(1, rows.size)
        val row = rows.single() as DiscogsReviewRow.Ready
        assertEquals(1, row.candidate.candidates.size)
        assertEquals(0.9, row.candidate.relevance, 0.0)
        assertTrue(row.candidate.isExactMatch)
    }

    @Test
    fun `a mid-pipeline SEARCH or RESOLVE row still classifies Resolving, unaffected by FC-4`() = runBlocking {
        db.songDao().upsert(listOf(song(1L), song(2L)))
        db.pendingDiscogsEnrichmentDao().upsert(pending(1L, DiscogsFetchStage.SEARCH))
        db.pendingDiscogsEnrichmentDao().upsert(pending(2L, DiscogsFetchStage.RESOLVE))

        val rows = repository.observeQueueRows().first()

        assertEquals(2, rows.size)
        assertTrue(rows.find { it.songId == 1L } is DiscogsReviewRow.Resolving)
        assertTrue(rows.find { it.songId == 2L } is DiscogsReviewRow.Resolving)
    }

    @Test
    fun `a pending row whose song has vanished from the library is silently dropped, no-match or not`() = runBlocking {
        db.songDao().upsert(listOf(song(2L)))
        db.pendingDiscogsEnrichmentDao().upsert(pending(1L, DiscogsFetchStage.DONE))
        db.pendingDiscogsEnrichmentDao().upsert(pending(2L, DiscogsFetchStage.DONE))

        val rows = repository.observeQueueRows().first()

        assertEquals(1, rows.size)
        assertEquals(2L, rows.single().songId)
    }

    // =========================================================================
    // Rite of the Unwearied Witness, Gate E (INV-11) — bounded review
    // projection. A large `songs`/`discogs_candidate` table must not be
    // materialized in full just because a much smaller `pending_discogs_
    // enrichment` cohort is being reviewed.
    // =========================================================================

    @Test
    fun `the song leg is bounded to the pending table's own songIds, not the whole songs table`() = runBlocking {
        val librarySize = 500
        db.songDao().upsert((1L..librarySize).map { song(it) })
        // Only 3 of the 500 library songs are actually pending review.
        db.pendingDiscogsEnrichmentDao().upsert(pending(1L, DiscogsFetchStage.DONE))
        db.pendingDiscogsEnrichmentDao().upsert(pending(2L, DiscogsFetchStage.SEARCH))
        db.pendingDiscogsEnrichmentDao().upsert(pending(3L, DiscogsFetchStage.RESOLVE))

        // The bounded DAO read itself — this is the literal query
        // DiscogsReviewRepository.observeQueueRows now sources from,
        // replacing songDao.allSongsForRediscovery()'s whole-table read.
        val boundedSongs = db.reviewProjectionDao().songsPendingDiscogsReview().first()
        assertEquals(
            "songsPendingDiscogsReview must return exactly the pending cohort, never the whole $librarySize-row songs table",
            3,
            boundedSongs.size,
        )
        assertEquals(setOf(1L, 2L, 3L), boundedSongs.map { it.id }.toSet())

        // The repository's own emitted output is unaffected — same rows a
        // whole-table combine() would have produced.
        val rows = repository.observeQueueRows().first()
        assertEquals(3, rows.size)
        assertEquals(setOf(1L, 2L, 3L), rows.map { it.songId }.toSet())
    }

    @Test
    fun `the candidate leg reflects exactly the pending table's own songIds, via the bounded join`() = runBlocking {
        // discogs_candidate carries a CASCADE foreign key against
        // pending_discogs_enrichment (that entity's own class KDoc) — a
        // candidate row can never outlive its owning pending row, so this
        // test proves the bounded join's PARITY with the pending cohort
        // (every pending row's own candidates present, nothing more, nothing
        // less) rather than an orphan-exclusion scenario the schema itself
        // already makes unreachable.
        db.songDao().upsert(listOf(song(1L), song(2L), song(3L)))
        db.pendingDiscogsEnrichmentDao().upsert(pending(1L, DiscogsFetchStage.DONE))
        db.pendingDiscogsEnrichmentDao().upsert(pending(2L, DiscogsFetchStage.DONE))
        // songId=3 is pending but has NO candidates yet (still SEARCHing) —
        // its absence from the bounded read must not be mistaken for a bug.
        db.pendingDiscogsEnrichmentDao().upsert(pending(3L, DiscogsFetchStage.SEARCH))
        db.discogsCandidateDao().insertAll(listOf(candidate(1L, rank = 0), candidate(1L, rank = 1), candidate(2L)))

        val boundedCandidates = db.reviewProjectionDao().discogsCandidatesPendingReview().first()
        assertEquals(
            "the bounded join must return exactly the pending cohort's own candidates",
            3,
            boundedCandidates.size,
        )
        assertEquals(setOf(1L, 2L), boundedCandidates.map { it.songId }.toSet())
    }
}
