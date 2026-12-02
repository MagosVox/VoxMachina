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

package com.voxmachinaaudio.player.data.enrichment.review

import androidx.room.Room
import com.voxmachinaaudio.player.data.db.AppDatabase
import com.voxmachinaaudio.player.data.db.SongEntity
import com.voxmachinaaudio.player.data.enrichment.EnrichmentStage
import com.voxmachinaaudio.player.data.enrichment.PendingEnrichmentEntity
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
 * [EnrichmentReviewRepository.observeQueueRows] — Rite of the Attested
 * Identity, Gate 7 gate-close fold [Logis P2]. `memory/proposed/
 * campaign_rite_of_the_attested_identity.md` §6 G7.
 *
 * Real in-memory Room [AppDatabase] (not fakes) — this is exactly the
 * `combine(pendingEnrichmentDao.observeAll(), songDao.allSongsForRediscovery())`
 * join the class exists to prove; a fake DAO pair would just re-assert the
 * `mapNotNull`/`when` logic without exercising the REAL `PendingEnrichmentDao.observeAll()`
 * query this gate added.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class EnrichmentReviewRepositoryTest {

    private lateinit var db: AppDatabase
    private lateinit var repository: EnrichmentReviewRepository

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
            .fallbackToDestructiveMigration()
            .allowMainThreadQueries()
            .build()
        repository = EnrichmentReviewRepository(db.pendingEnrichmentDao(), db.reviewProjectionDao())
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

    private fun pending(songId: Long, stage: EnrichmentStage) = PendingEnrichmentEntity(
        songId = songId,
        stage = stage,
        recordingMbid = if (stage == EnrichmentStage.DONE) "rec-$songId" else null,
        score = if (stage == EnrichmentStage.DONE) 0.9 else null,
        createdAtMs = 0L,
        updatedAtMs = 0L,
    )

    @Test
    fun `DONE and FAILED stage rows classify Ready, mid-pipeline stages classify Resolving`() = runBlocking {
        db.songDao().upsert(listOf(song(1L), song(2L), song(3L), song(4L), song(5L)))
        db.pendingEnrichmentDao().upsert(pending(1L, EnrichmentStage.DONE))
        db.pendingEnrichmentDao().upsert(pending(2L, EnrichmentStage.FAILED))
        db.pendingEnrichmentDao().upsert(pending(3L, EnrichmentStage.FINGERPRINT))
        db.pendingEnrichmentDao().upsert(pending(4L, EnrichmentStage.MBID))
        db.pendingEnrichmentDao().upsert(pending(5L, EnrichmentStage.ART))

        val rows = repository.observeQueueRows().first()

        assertEquals(5, rows.size)
        assertTrue(rows.find { it.songId == 1L } is ReviewQueueRow.Ready)
        assertTrue(rows.find { it.songId == 2L } is ReviewQueueRow.Ready)
        assertTrue(rows.find { it.songId == 3L } is ReviewQueueRow.Resolving)
        assertTrue(rows.find { it.songId == 4L } is ReviewQueueRow.Resolving)
        assertTrue(rows.find { it.songId == 5L } is ReviewQueueRow.Resolving)
    }

    @Test
    fun `a pending row whose song has vanished from the library is silently dropped`() = runBlocking {
        // songId 1 has NO corresponding songs row — mirrors a re-scan/delete
        // racing ahead of the pending_enrichment row's own cleanup (no G7
        // call site owns that cleanup yet; class KDoc "the live song table
        // is truth" posture).
        db.songDao().upsert(listOf(song(2L)))
        db.pendingEnrichmentDao().upsert(pending(1L, EnrichmentStage.DONE))
        db.pendingEnrichmentDao().upsert(pending(2L, EnrichmentStage.DONE))

        val rows = repository.observeQueueRows().first()

        assertEquals(1, rows.size)
        assertEquals(2L, rows.single().songId)
    }

    @Test
    fun `Resolving row carries the live song title and artist, not stale pending data`() = runBlocking {
        db.songDao().upsert(listOf(song(1L, title = "Live Title")))
        db.pendingEnrichmentDao().upsert(pending(1L, EnrichmentStage.MBID))

        val row = repository.observeQueueRows().first().single() as ReviewQueueRow.Resolving
        assertEquals("Live Title", row.title)
    }

    // =========================================================================
    // Rite of the Settled Ledger, Gate 1 (R1) — a reviewed Ready row LEAVES
    // the queue. `memory/proposed/campaign_rite_of_the_settled_ledger.md`
    // §5 G1, §7.
    // =========================================================================

    @Test
    fun `a Ready row with reviewedAtMs set is dropped from the queue`() = runBlocking {
        db.songDao().upsert(listOf(song(1L), song(2L)))
        db.pendingEnrichmentDao().upsert(pending(1L, EnrichmentStage.DONE).copy(reviewedAtMs = 1_000L))
        db.pendingEnrichmentDao().upsert(pending(2L, EnrichmentStage.DONE))

        val rows = repository.observeQueueRows().first()

        assertEquals(
            "the reviewed row must be dropped; the unrelated still-pending row must remain",
            1,
            rows.size,
        )
        assertEquals(2L, rows.single().songId)
    }

    @Test
    fun `a FAILED (SILENT no-match) row with reviewedAtMs set is dropped, same as any other reviewed row`() = runBlocking {
        db.songDao().upsert(listOf(song(1L)))
        db.pendingEnrichmentDao().upsert(pending(1L, EnrichmentStage.FAILED).copy(reviewedAtMs = 1_000L))

        val rows = repository.observeQueueRows().first()

        assertTrue("a reviewed SILENT row must leave the queue exactly like any other reviewed row", rows.isEmpty())
    }

    @Test
    fun `a Resolving row is never filtered by reviewedAtMs`() = runBlocking {
        db.songDao().upsert(listOf(song(1L)))
        // reviewedAtMs is never legitimately set on a mid-pipeline row in
        // production, but the filter must not accidentally key off it for a
        // Resolving stage regardless — Resolving rows carry no verdict to
        // review yet (repository KDoc).
        db.pendingEnrichmentDao().upsert(pending(1L, EnrichmentStage.MBID).copy(reviewedAtMs = 1_000L))

        val rows = repository.observeQueueRows().first()

        assertEquals(1, rows.size)
        assertTrue(rows.single() is ReviewQueueRow.Resolving)
    }

    @Test
    fun `markReviewed stamps the row and observeQueueRows re-emits it as absent`() = runBlocking {
        db.songDao().upsert(listOf(song(1L)))
        db.pendingEnrichmentDao().upsert(pending(1L, EnrichmentStage.DONE))
        assertEquals(1, repository.observeQueueRows().first().size)

        repository.markReviewed(1L, 5_000L)

        assertTrue(repository.observeQueueRows().first().isEmpty())
        assertEquals(5_000L, repository.findPending(1L)?.reviewedAtMs)
    }

    // Rite of the Unwearied Witness, Gate D (2026-08-16) — readmitFailedRow
    // is RETIRED whole (the ceiling-driven automatic re-admit family it
    // belonged to no longer exists); the three tests that used to exercise
    // it here (reviewedAtMs-clearing on re-admission, and the markReviewed
    // vs readmitFailedRow race guard) are deleted wholesale. markReviewed's
    // own `stage IN ('DONE', 'FAILED')` guard is retained defensively (see
    // that method's own KDoc) but has no current production race partner.

    // =========================================================================
    // Rite of the Unwearied Witness, Gate E (INV-11) — bounded review
    // projection, the AcoustID twin of DiscogsReviewRepositoryTest's own
    // parity tests. A large `songs`/`enrichment_candidate` table must not be
    // materialized in full just because a much smaller `pending_enrichment`
    // cohort is being reviewed.
    // =========================================================================

    private fun candidate(songId: Long, rank: Int = 0) = com.voxmachinaaudio.player.data.enrichment.EnrichmentCandidateEntity(
        songId = songId,
        releaseMbid = "release-$songId-$rank",
        fetchedAlbum = "Album",
        fetchedAlbumArtist = "Artist",
        fetchedYear = "2002",
        rank = rank,
    )

    @Test
    fun `the song leg is bounded to the pending table's own songIds, not the whole songs table`() = runBlocking {
        val librarySize = 500
        db.songDao().upsert((1L..librarySize).map { song(it) })
        // Only 3 of the 500 library songs are actually pending review.
        db.pendingEnrichmentDao().upsert(pending(1L, EnrichmentStage.DONE))
        db.pendingEnrichmentDao().upsert(pending(2L, EnrichmentStage.FINGERPRINT))
        db.pendingEnrichmentDao().upsert(pending(3L, EnrichmentStage.ART))

        // The bounded DAO read itself — this is the literal query
        // EnrichmentReviewRepository.observeQueueRows now sources from,
        // replacing songDao.allSongsForRediscovery()'s whole-table read.
        val boundedSongs = db.reviewProjectionDao().songsPendingEnrichmentReview().first()
        assertEquals(
            "songsPendingEnrichmentReview must return exactly the pending cohort, never the whole $librarySize-row songs table",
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
        // enrichment_candidate carries a CASCADE foreign key against
        // pending_enrichment (that entity's own class KDoc) — a candidate
        // row can never outlive its owning pending row, so this test proves
        // the bounded join's PARITY with the pending cohort (every pending
        // row's own candidates present, nothing more, nothing less) rather
        // than an orphan-exclusion scenario the schema itself already makes
        // unreachable.
        db.songDao().upsert(listOf(song(1L), song(2L), song(3L)))
        db.pendingEnrichmentDao().upsert(pending(1L, EnrichmentStage.DONE))
        db.pendingEnrichmentDao().upsert(pending(2L, EnrichmentStage.DONE))
        // songId=3 is pending but has NO candidates yet (still resolving) —
        // its absence from the bounded read must not be mistaken for a bug.
        db.pendingEnrichmentDao().upsert(pending(3L, EnrichmentStage.MBID))
        db.enrichmentCandidateDao().insertAll(listOf(candidate(1L, rank = 0), candidate(1L, rank = 1), candidate(2L)))

        val boundedCandidates = db.reviewProjectionDao().enrichmentCandidatesPendingReview().first()
        assertEquals(
            "the bounded join must return exactly the pending cohort's own candidates",
            3,
            boundedCandidates.size,
        )
        assertEquals(setOf(1L, 2L), boundedCandidates.map { it.songId }.toSet())
    }
}
