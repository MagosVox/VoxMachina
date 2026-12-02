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

package com.voxmachinaaudio.player.data.enrichment

import androidx.room.Room
import com.voxmachinaaudio.player.data.db.AppDatabase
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
 * [EnrichmentCandidateDao] round-trip proof — Rite of the Attested Identity:
 * Review-UI Remediation, Gate R7-B ("Persistence + grain-split"). `memory/
 * proposed/campaign_rite_of_the_attested_identity_review_remediation.md` §6
 * R7-B, §7 INV-R2.
 *
 * Real in-memory Room [AppDatabase] (mirrors [FingerprintCandidateDaoTest]'s
 * own precedent) — exercises the actual `(songId, rank)` composite-PK
 * REPLACE-on-conflict idempotency argument and the FK `ON DELETE CASCADE`
 * relationship to `pending_enrichment`, neither of which a fake in-memory map
 * (as [com.voxmachinaaudio.player.data.enrichment.EnrichmentFetchPassTest]'s
 * own `FakeEnrichmentCandidateDao` uses) can prove — those are SQLite-level
 * guarantees, not Kotlin-level ones.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class EnrichmentCandidateDaoTest {

    private lateinit var db: AppDatabase

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
            .fallbackToDestructiveMigration()
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() {
        db.close()
    }

    private fun pendingRow(songId: Long) = PendingEnrichmentEntity(
        songId = songId,
        stage = EnrichmentStage.ART,
        recordingMbid = "rec-$songId",
        score = 0.9,
        createdAtMs = 0L,
        updatedAtMs = 0L,
    )

    private fun candidateRow(songId: Long, rank: Int, releaseMbid: String) = EnrichmentCandidateEntity(
        songId = songId,
        releaseMbid = releaseMbid,
        fetchedAlbum = "Album $releaseMbid",
        fetchedAlbumArtist = "Album Artist $releaseMbid",
        fetchedYear = "1999",
        rank = rank,
    )

    @Test
    fun `insertAll then findBySongId round-trips every column, ordered by rank`() = runBlocking {
        db.pendingEnrichmentDao().upsert(pendingRow(1L))
        db.enrichmentCandidateDao().insertAll(
            listOf(candidateRow(1L, rank = 1, releaseMbid = "rel-b"), candidateRow(1L, rank = 0, releaseMbid = "rel-a")),
        )

        val rows = db.enrichmentCandidateDao().findBySongId(1L)

        assertEquals(2, rows.size)
        assertEquals("rank-ascending order, not insertion order", listOf("rel-a", "rel-b"), rows.map { it.releaseMbid })
        assertEquals("Album rel-a", rows[0].fetchedAlbum)
        assertEquals("Album Artist rel-a", rows[0].fetchedAlbumArtist)
        assertEquals("1999", rows[0].fetchedYear)
    }

    @Test
    fun `insertAll REPLACEs on a repeated (songId, rank) -- the idempotent-on-resume argument`() = runBlocking {
        db.pendingEnrichmentDao().upsert(pendingRow(1L))
        db.enrichmentCandidateDao().insertAll(listOf(candidateRow(1L, rank = 0, releaseMbid = "rel-first")))

        // Simulate a retried RELEASE-stage pass re-resolving the SAME
        // recording (EnrichmentCandidateEntity's own class KDoc argument) --
        // must overwrite, never duplicate.
        db.enrichmentCandidateDao().insertAll(listOf(candidateRow(1L, rank = 0, releaseMbid = "rel-first")))

        val rows = db.enrichmentCandidateDao().findBySongId(1L)
        assertEquals("a re-insert at the SAME (songId, rank) must REPLACE, never duplicate", 1, rows.size)
        assertEquals("rel-first", rows.single().releaseMbid)
    }

    @Test
    fun `updateArtLocator mutates only the artLocator column on the targeted (songId, rank) row`() = runBlocking {
        db.pendingEnrichmentDao().upsert(pendingRow(1L))
        db.enrichmentCandidateDao().insertAll(listOf(candidateRow(1L, rank = 0, releaseMbid = "rel-a")))

        db.enrichmentCandidateDao().updateArtLocator(1L, rank = 0, artLocator = "/fake/enrichment_art/rel-a.jpg")

        val row = db.enrichmentCandidateDao().findBySongId(1L).single()
        assertEquals("/fake/enrichment_art/rel-a.jpg", row.artLocator)
        assertEquals("every other column is untouched by the update", "rel-a", row.releaseMbid)
        assertEquals("Album rel-a", row.fetchedAlbum)
    }

    @Test
    fun `deleting the owning pending_enrichment row CASCADEs to its candidate rows`() = runBlocking {
        db.pendingEnrichmentDao().upsert(pendingRow(1L))
        db.enrichmentCandidateDao().insertAll(
            listOf(candidateRow(1L, rank = 0, releaseMbid = "rel-a"), candidateRow(1L, rank = 1, releaseMbid = "rel-b")),
        )
        assertEquals(2, db.enrichmentCandidateDao().findBySongId(1L).size)

        db.pendingEnrichmentDao().deleteBySongId(1L)

        assertTrue(
            "INV-R2/class-KDoc cascade -- a deleted pending_enrichment row takes its candidate set with it",
            db.enrichmentCandidateDao().findBySongId(1L).isEmpty(),
        )
    }

    // -- R7-D [Juris P2 carry] — replaceAllForSong's own atomic-replace proof --

    @Test
    fun `replaceAllForSong clears the OLD candidate set and writes the NEW one, round-trip`() = runBlocking {
        db.pendingEnrichmentDao().upsert(pendingRow(1L))
        db.enrichmentCandidateDao().insertAll(
            listOf(
                candidateRow(1L, rank = 0, releaseMbid = "rel-old-a"),
                candidateRow(1L, rank = 1, releaseMbid = "rel-old-b"),
            ),
        )

        // A re-resolve returning FEWER releases than the prior write — the
        // shape [EnrichmentFetchPass.writeCandidateRows]'s own KDoc names as
        // the reason a bare insertAll (REPLACE-on-conflict only) is
        // insufficient: without a clear first, the stale rank-1 row would
        // survive as an orphan pointing at a release no longer resolved.
        db.enrichmentCandidateDao().replaceAllForSong(1L, listOf(candidateRow(1L, rank = 0, releaseMbid = "rel-new-a")))

        val rows = db.enrichmentCandidateDao().findBySongId(1L)
        assertEquals("the stale rank-1 row must be gone -- not merely overwritten at rank 0", 1, rows.size)
        assertEquals("rel-new-a", rows.single().releaseMbid)
    }

    @Test
    fun `replaceAllForSong on an empty songId is a clean no-op write of zero rows`() = runBlocking {
        db.pendingEnrichmentDao().upsert(pendingRow(1L))

        db.enrichmentCandidateDao().replaceAllForSong(1L, emptyList())

        assertTrue(db.enrichmentCandidateDao().findBySongId(1L).isEmpty())
    }

    @Test
    fun `observeAll emits every candidate row across every song, live`() = runBlocking {
        db.pendingEnrichmentDao().upsert(pendingRow(1L))
        db.pendingEnrichmentDao().upsert(pendingRow(2L))
        db.enrichmentCandidateDao().insertAll(
            listOf(candidateRow(1L, rank = 0, releaseMbid = "rel-a"), candidateRow(2L, rank = 0, releaseMbid = "rel-b")),
        )

        val all = db.enrichmentCandidateDao().observeAll().first()

        assertEquals(2, all.size)
        assertEquals(setOf("rel-a", "rel-b"), all.map { it.releaseMbid }.toSet())
    }

    // -- Rite of the Ready Hand, Gate 2 ("Restart Identification") — deleteAll --

    @Test
    fun `deleteAll clears every candidate row across every song`() = runBlocking {
        db.pendingEnrichmentDao().upsert(pendingRow(1L))
        db.pendingEnrichmentDao().upsert(pendingRow(2L))
        db.enrichmentCandidateDao().insertAll(
            listOf(
                candidateRow(1L, rank = 0, releaseMbid = "rel-a"),
                candidateRow(1L, rank = 1, releaseMbid = "rel-a2"),
                candidateRow(2L, rank = 0, releaseMbid = "rel-b"),
            ),
        )

        db.enrichmentCandidateDao().deleteAll()

        assertTrue(db.enrichmentCandidateDao().findBySongId(1L).isEmpty())
        assertTrue(db.enrichmentCandidateDao().findBySongId(2L).isEmpty())
        assertTrue(db.enrichmentCandidateDao().observeAll().first().isEmpty())
    }
}
