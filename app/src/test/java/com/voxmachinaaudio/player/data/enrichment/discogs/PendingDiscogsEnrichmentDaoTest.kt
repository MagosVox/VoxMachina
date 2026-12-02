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
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * [PendingDiscogsEnrichmentDao] — Rite of the Concordant Ledger, Gate 1
 * ("Read pipeline, INERT"). `memory/proposed/
 * campaign_rite_of_the_concordant_ledger.md` §6 G1, §7 [U6] resolution.
 *
 * Room-instrumented (real in-memory database) — mirrors
 * [com.voxmachinaaudio.player.data.enrichment.PendingEnrichmentDaoSubmittableCandidateTest]'s
 * own idiom. Proves: CRUD + stage transitions, the bounded terminal-failure
 * write, and — the load-bearing new behavior for this campaign — the [U6]
 * stale-terminal-row sweep (`findStaleTerminalRows`/`recordReAdmission`).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class PendingDiscogsEnrichmentDaoTest {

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

    private fun song(
        id: Long,
        enrichmentWriteBackGeneration: Long = 0L,
    ): SongEntity = SongEntity(
        id = id,
        title = "Title $id",
        artist = "Artist $id",
        album = "Album $id",
        albumId = 0L,
        durationMs = 200_000L,
        uri = "content://stub/$id",
        albumArtUri = null,
        embeddedArtPath = null,
        artResolved = false,
        canonicalLocation = "/storage/x/$id",
        dateAdded = 0L,
        bitDepth = 16,
        sampleRate = 44_100,
        dateModified = 0L,
        mimeType = "audio/flac",
        fileSize = 40_000_000L,
        compressionType = null,
        enrichmentWriteBackGeneration = enrichmentWriteBackGeneration,
    )

    private fun row(
        songId: Long,
        stage: DiscogsFetchStage = DiscogsFetchStage.SEARCH,
        admittedAtGeneration: Long = 0L,
    ) = PendingDiscogsEnrichmentEntity(
        songId = songId,
        stage = stage,
        attemptCount = 0,
        lastAttemptAtMs = null,
        failureReason = null,
        createdAtMs = 1_000L,
        updatedAtMs = 1_000L,
        admittedAtGeneration = admittedAtGeneration,
    )

    @Test
    fun `upsert then findBySongId round-trips the row`() = runBlocking {
        db.songDao().upsert(listOf(song(1L)))
        val dao = db.pendingDiscogsEnrichmentDao()
        dao.upsert(row(songId = 1L))

        val found = dao.findBySongId(1L)
        assertEquals(DiscogsFetchStage.SEARCH, found?.stage)
    }

    @Test
    fun `findByStage returns only rows at the requested stage`() = runBlocking {
        db.songDao().upsert(listOf(song(1L), song(2L), song(3L)))
        val dao = db.pendingDiscogsEnrichmentDao()
        dao.upsert(row(songId = 1L, stage = DiscogsFetchStage.SEARCH))
        dao.upsert(row(songId = 2L, stage = DiscogsFetchStage.RESOLVE))
        dao.upsert(row(songId = 3L, stage = DiscogsFetchStage.SEARCH))

        val searchRows = dao.findByStage(DiscogsFetchStage.SEARCH)
        assertEquals(2, searchRows.size)
        assertTrue(searchRows.all { it.stage == DiscogsFetchStage.SEARCH })
    }

    @Test
    fun `advanceStage moves the row and resets attemptCount`() = runBlocking {
        db.songDao().upsert(listOf(song(1L)))
        val dao = db.pendingDiscogsEnrichmentDao()
        dao.upsert(row(songId = 1L, stage = DiscogsFetchStage.SEARCH).copy(attemptCount = 3))

        dao.advanceStage(1L, DiscogsFetchStage.RESOLVE, updatedAtMs = 2_000L)

        val found = dao.findBySongId(1L)
        assertEquals(DiscogsFetchStage.RESOLVE, found?.stage)
        assertEquals(0, found?.attemptCount)
    }

    @Test
    fun `recordTerminalFailureAndAdvance stamps failureReason and FAILED stage atomically`() = runBlocking {
        db.songDao().upsert(listOf(song(1L)))
        val dao = db.pendingDiscogsEnrichmentDao()
        dao.upsert(row(songId = 1L))

        dao.recordTerminalFailureAndAdvance(
            songId = 1L,
            attemptAtMs = 5_000L,
            failureReason = DiscogsFetchPass.FAILURE_REASON_NO_MATCH,
            newStage = DiscogsFetchStage.FAILED,
            updatedAtMs = 5_000L,
        )

        val found = dao.findBySongId(1L)
        assertEquals(DiscogsFetchStage.FAILED, found?.stage)
        assertEquals(DiscogsFetchPass.FAILURE_REASON_NO_MATCH, found?.failureReason)
    }

    // =========================================================================
    // [U6] stale-terminal-row sweep — the load-bearing new behavior.
    // =========================================================================

    @Test
    fun `findStaleTerminalRows returns a DONE row whose generation lags the song's live generation`() = runBlocking {
        db.songDao().upsert(listOf(song(1L, enrichmentWriteBackGeneration = 5L)))
        val dao = db.pendingDiscogsEnrichmentDao()
        dao.upsert(row(songId = 1L, stage = DiscogsFetchStage.DONE, admittedAtGeneration = 2L))

        val stale = dao.findStaleTerminalRows()
        assertEquals(1, stale.size)
        assertEquals(1L, stale[0].songId)
    }

    @Test
    fun `findStaleTerminalRows excludes a terminal row whose generation matches the song's live generation`() = runBlocking {
        db.songDao().upsert(listOf(song(1L, enrichmentWriteBackGeneration = 5L)))
        val dao = db.pendingDiscogsEnrichmentDao()
        dao.upsert(row(songId = 1L, stage = DiscogsFetchStage.DONE, admittedAtGeneration = 5L))

        assertTrue(dao.findStaleTerminalRows().isEmpty())
    }

    @Test
    fun `findStaleTerminalRows never surfaces a non-terminal (SEARCH or RESOLVE) row`() = runBlocking {
        db.songDao().upsert(listOf(song(1L, enrichmentWriteBackGeneration = 9L)))
        val dao = db.pendingDiscogsEnrichmentDao()
        dao.upsert(row(songId = 1L, stage = DiscogsFetchStage.SEARCH, admittedAtGeneration = 0L))

        assertTrue(dao.findStaleTerminalRows().isEmpty())
    }

    @Test
    fun `recordReAdmission resets a terminal row back to SEARCH with a fresh generation stamp`() = runBlocking {
        db.songDao().upsert(listOf(song(1L, enrichmentWriteBackGeneration = 7L)))
        val dao = db.pendingDiscogsEnrichmentDao()
        dao.upsert(
            row(songId = 1L, stage = DiscogsFetchStage.FAILED, admittedAtGeneration = 1L)
                .copy(attemptCount = 4, failureReason = DiscogsFetchPass.FAILURE_REASON_NO_MATCH),
        )

        dao.recordReAdmission(songId = 1L, currentGeneration = 7L, updatedAtMs = 9_000L)

        val found = dao.findBySongId(1L)
        assertEquals(DiscogsFetchStage.SEARCH, found?.stage)
        assertEquals(0, found?.attemptCount)
        assertNull(found?.failureReason)
        assertEquals(7L, found?.admittedAtGeneration)

        // Once re-admitted with the CURRENT generation stamped, the row no
        // longer reads as stale — CL-INV-5's own re-admission fixed point.
        assertTrue(dao.findStaleTerminalRows().isEmpty())
    }

    @Test
    fun `recordReAdmission resets createdAtMs to the passed updatedAtMs, but leaves readmitCount UNCHANGED -- Gate A A3`() = runBlocking {
        // Rite of the Truthful Passage, Gate A [Scrutator P1, gate-close
        // fixup] — A.3 had ZERO test coverage before this. recordReAdmission
        // shares the SAME age-anchor reset the (since-retired, Rite of the
        // Unwearied Witness Gate D) readmitFailedRow once carried — at the
        // time this reset was added, a stale createdAtMs left over from
        // BEFORE this re-admission could have immediately re-hit
        // EnrichmentBackoff.MAX_AGE_MS with zero attempts charged against
        // the fresh cycle (the "resolving forever" starvation shape that
        // ceiling used to force terminal for). MAX_AGE_MS no longer exists
        // (no ceiling, no starvation-into-terminal to guard against any
        // more) — the reset itself is retained here as inert-but-harmless:
        // resetting createdAtMs on tag-staleness re-admission is still the
        // correct "this is a fresh cycle" semantic even with no age gate
        // left to consult it.
        //
        // readmitCount is asserted UNCHANGED — the deliberate asymmetry
        // this method's own KDoc draws against readmitFailedRow: a TAG
        // edit (this method's own trigger, via [U6]) is not a chargeable
        // re-admission against the lifetime re-admit cap, unlike
        // readmitFailedRow's own TRANSIENT-EXHAUSTED cooldown trigger.
        db.songDao().upsert(listOf(song(1L, enrichmentWriteBackGeneration = 7L)))
        val dao = db.pendingDiscogsEnrichmentDao()
        dao.upsert(
            row(songId = 1L, stage = DiscogsFetchStage.FAILED, admittedAtGeneration = 1L)
                .copy(createdAtMs = 1_000L, readmitCount = 2, failureReason = DiscogsFetchPass.FAILURE_REASON_NO_MATCH),
        )

        dao.recordReAdmission(songId = 1L, currentGeneration = 7L, updatedAtMs = 9_000L)

        val found = dao.findBySongId(1L)!!
        assertEquals(
            "recordReAdmission MUST reset createdAtMs -- Gate A [A.3]: historically guarded against re-hitting " +
                "the (since-retired, Rite of the Unwearied Witness Gate D) EnrichmentBackoff.MAX_AGE_MS ceiling " +
                "with zero attempts charged against this fresh re-admission cycle; the reset itself is kept as " +
                "the correct fresh-cycle semantic regardless",
            9_000L,
            found.createdAtMs,
        )
        assertEquals(
            "recordReAdmission must NOT touch readmitCount -- the deliberate asymmetry with readmitFailedRow: a " +
                "tag-staleness re-admission is never chargeable against the lifetime re-admit cap",
            2,
            found.readmitCount,
        )
    }

    @Test
    fun `findStaleTerminalRows excludes a row whose owning song no longer exists`() = runBlocking {
        val dao = db.pendingDiscogsEnrichmentDao()
        // No corresponding songs row inserted — an orphaned queue row.
        dao.upsert(row(songId = 999L, stage = DiscogsFetchStage.DONE, admittedAtGeneration = 0L))

        assertTrue(dao.findStaleTerminalRows().isEmpty())
    }

    // Rite of the Unwearied Witness, Gate D (2026-08-16) — readmitFailedRow
    // and findByStageAndFailureReason (Rite of the Patient Witness, Gate 2)
    // are RETIRED whole; their DAO-level coverage is deleted wholesale here.

    // =========================================================================
    // Rite of the Ready Hand, Gate 2 ("Restart Identification") —
    // deleteAllForRestart/countEligibleForRestart. G2 Veritas remediation
    // [P0, Scrutator] — DELETE, not UPDATE-reset (see that method's own
    // KDoc for the AcoustID-side defect this closes). Mirrors
    // PendingEnrichmentDaoRestartTest's own coverage for the AcoustID
    // sibling.
    // =========================================================================

    @Test
    fun `deleteAllForRestart deletes every row -- DONE, FAILED, and mid-pipeline alike -- unconditionally`() = runBlocking {
        db.songDao().upsert(listOf(song(1L), song(2L), song(3L)))
        val dao = db.pendingDiscogsEnrichmentDao()
        dao.upsert(
            row(songId = 1L, stage = DiscogsFetchStage.DONE)
                .copy(attemptCount = 4, createdAtMs = 1_000L, lastAttemptAtMs = 1_500L, readmitCount = 3),
        )
        dao.upsert(
            row(songId = 2L, stage = DiscogsFetchStage.FAILED)
                .copy(failureReason = DiscogsFetchPass.FAILURE_REASON_NO_MATCH, readmitCount = 1),
        )
        dao.upsert(row(songId = 3L, stage = DiscogsFetchStage.RESOLVE))

        dao.deleteAllForRestart()

        for (songId in listOf(1L, 2L, 3L)) {
            assertEquals(
                "no attestedAtMs-style guard on this table -- every row is deleted unconditionally",
                null,
                dao.findBySongId(songId),
            )
        }
    }

    @Test
    fun `countEligibleForRestart counts every row in the table`() = runBlocking {
        db.songDao().upsert(listOf(song(1L), song(2L)))
        val dao = db.pendingDiscogsEnrichmentDao()
        assertEquals(0, dao.countEligibleForRestart())

        dao.upsert(row(songId = 1L, stage = DiscogsFetchStage.DONE))
        dao.upsert(row(songId = 2L, stage = DiscogsFetchStage.SEARCH))

        assertEquals(2, dao.countEligibleForRestart())
    }

    // =========================================================================
    // Rite of the Unwearied Witness, Gate B [B] — fair ordering. `memory/
    // proposed/campaign_rite_of_the_unwearied_witness.md` §6 Gate B [B],
    // §5 INV-5/INV-14. `findByStage` now orders by
    // `COALESCE(lastAttemptAtMs, createdAtMs) ASC` — a never-attempted row's
    // effective sort key is its OWN createdAtMs, not an eternal NULL-first
    // lead, so a genuinely retry-due row is never starved by a continuous
    // stream of fresh (never-attempted) admissions.
    // =========================================================================

    @Test
    fun `findByStage orders least-recently-attempted first -- never-attempted rows lead by createdAtMs, not by an eternal NULL`() = runBlocking {
        db.songDao().upsert(listOf(song(1L), song(2L), song(3L)))
        val dao = db.pendingDiscogsEnrichmentDao()
        // Row 2 was attempted long ago (due for retry). Row 3 was attempted
        // recently. Row 1 has never been attempted -- COALESCE falls back to
        // its own createdAtMs, which sits BETWEEN the other two.
        dao.upsert(row(songId = 2L).copy(createdAtMs = 500L, lastAttemptAtMs = 1_000L))
        dao.upsert(row(songId = 1L).copy(createdAtMs = 2_000L, lastAttemptAtMs = null))
        dao.upsert(row(songId = 3L).copy(createdAtMs = 500L, lastAttemptAtMs = 3_000L))

        val ordered = dao.findByStage(DiscogsFetchStage.SEARCH).map { it.songId }

        assertEquals(
            "ordered by COALESCE(lastAttemptAtMs, createdAtMs) ASC -- 2 (attempted @1000) then 1 (never-attempted, createdAtMs=2000) then 3 (attempted @3000)",
            listOf(2L, 1L, 3L),
            ordered,
        )
    }

    @Test
    fun `INV-14 -- a genuinely retry-due row is served ahead of a continuous stream of fresh-admission rows`() = runBlocking {
        // The starvation counterexample a bare `ORDER BY lastAttemptAtMs ASC`
        // (nulls-first) would fail: row 1 was attempted once, long ago, and
        // is now genuinely due for retry (its backoff has elapsed). A
        // continuous stream of never-attempted fresh admissions (rows
        // 2..500) arrives AFTER row 1's own attempt -- under a bare
        // nulls-first ordering every one of those 499 fresh rows would sort
        // BEFORE row 1 forever (NULL always sorts first in SQLite), so row 1
        // would never again reach the front of a bounded per-tick work-list
        // walk. COALESCE gives each fresh row its own createdAtMs as its
        // sort key instead -- since every fresh row here was admitted AFTER
        // row 1's last attempt, row 1 (the oldest wait) still sorts FIRST.
        val songs = (1L..500L).map { song(it) }
        db.songDao().upsert(songs)
        val dao = db.pendingDiscogsEnrichmentDao()

        dao.upsert(row(songId = 1L).copy(createdAtMs = 0L, lastAttemptAtMs = 100L))
        for (songId in 2L..500L) {
            // Every fresh admission lands strictly AFTER row 1's own last
            // attempt -- the realistic "continuous admission stream" shape.
            dao.upsert(row(songId = songId).copy(createdAtMs = 1_000L + songId, lastAttemptAtMs = null))
        }

        val ordered = dao.findByStage(DiscogsFetchStage.SEARCH)

        assertEquals(
            "the retry-due row (songId=1, waiting since its own attempt at 100L) must be served FIRST, " +
                "ahead of all 499 never-attempted fresh-admission rows",
            1L,
            ordered.first().songId,
        )
    }
}
