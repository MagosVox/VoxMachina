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
import com.voxmachinaaudio.player.data.db.SongEntity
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
import org.robolectric.annotation.SQLiteMode

/**
 * [EnrichmentIdentificationRestart] — Rite of the Ready Hand, Gate 2
 * ("Restart Identification"). `memory/proposed/
 * campaign_rite_of_the_ready_hand.md` G2.
 *
 * Exercises the `(db, rescheduleWorker)` overload directly — real in-memory
 * Room, a fake/spy `rescheduleWorker` lambda in place of WorkManager (no
 * `Context`/WorkManager needed for this test, per the campaign's own "a
 * fake/spy worker-scheduler is fine" allowance).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
// Rite of the Unstranded Witness, Gate 1 — see
// EnrichmentFingerprintPassCompositionTest's own comment: NATIVE mode is
// required because this suite exercises
// EnrichmentFingerprintRecorder.recordOutcome's INSERT...ON CONFLICT DO
// UPDATE statements, which Robolectric's default LEGACY SQLite shadow
// cannot parse.
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class EnrichmentIdentificationRestartTest {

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

    private fun song(id: Long) = SongEntity(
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
    )

    @Test
    fun `restart clears every candidate row, deletes every pending row, and invokes the reschedule callback`() = runBlocking {
        db.songDao().upsert(listOf(song(1L)))
        db.pendingEnrichmentDao().upsert(
            PendingEnrichmentEntity(
                songId = 1L,
                stage = EnrichmentStage.FAILED,
                fingerprint = "fp-1",
                failureReason = EnrichmentFetchPass.FAILURE_REASON_ACOUSTID_NO_MATCH,
                createdAtMs = 1_000L,
                updatedAtMs = 1_000L,
                readmitCount = 3,
            ),
        )
        db.enrichmentCandidateDao().insertAll(
            listOf(
                EnrichmentCandidateEntity(
                    songId = 1L,
                    releaseMbid = "rel-a",
                    fetchedAlbum = "Album",
                    fetchedAlbumArtist = "Album Artist",
                    fetchedYear = "1999",
                    rank = 0,
                ),
            ),
        )
        var rescheduleCount = 0

        EnrichmentIdentificationRestart.restart(db) { rescheduleCount++ }

        assertTrue("every enrichment_candidate row is wiped", db.enrichmentCandidateDao().findBySongId(1L).isEmpty())
        assertEquals(
            "the pending_enrichment row is DELETED, not reset in place -- G2 Veritas remediation [P0, Scrutator]",
            null,
            db.pendingEnrichmentDao().findBySongId(1L),
        )
        assertEquals(1, rescheduleCount)
    }

    @Test
    fun `restart never disturbs an already-attested row, even inside the same transaction`() = runBlocking {
        db.songDao().upsert(listOf(song(1L)))
        db.pendingEnrichmentDao().upsert(
            PendingEnrichmentEntity(
                songId = 1L,
                stage = EnrichmentStage.FAILED,
                fingerprint = "fp-1",
                failureReason = EnrichmentFetchPass.FAILURE_REASON_ACOUSTID_NO_MATCH,
                createdAtMs = 1_000L,
                updatedAtMs = 1_000L,
                attestedAtMs = 5_000L,
            ),
        )

        EnrichmentIdentificationRestart.restart(db) { }

        assertEquals(EnrichmentStage.FAILED, db.pendingEnrichmentDao().findBySongId(1L)?.stage)
    }

    /**
     * **G2 Veritas remediation [P0, Scrutator] — the CRITICAL chain-into-
     * selection proof.** The defect this closes: the original build's
     * `restartAllForIdentification` UPDATEd `pending_enrichment.stage` back
     * to FINGERPRINT in place, but
     * [FingerprintCandidateDao.fingerprintCandidates] (the ONLY query that
     * ever re-selects a FINGERPRINT-stage song for a fresh decode) selects
     * on `pe.songId IS NULL` — a song WITH a row at all, whatever its stage,
     * is invisible to it. A reset-in-place row therefore sat at FINGERPRINT
     * forever; the AcoustID leg of a restart never actually re-ran
     * identification, even though the DB write "succeeded" and the
     * reschedule callback fired.
     *
     * This test does NOT stop at asserting the DB write happened (the prior
     * build's own tests already did that, and passed, despite the leg being
     * completely broken downstream) — it chains PAST the write into the
     * REAL production selection primitive
     * ([FingerprintCandidateDao.fingerprintCandidates], the exact query
     * [EnrichmentFingerprintPass.run] calls) and proves the restarted song
     * is NOW selected, i.e. genuinely eligible for a fresh decode/fingerprint
     * cycle — the AcoustID leg actually re-identifies, not merely "wrote
     * something to the DB."
     */
    @Test
    fun `restart makes a previously-terminal song re-selectable by the REAL fingerprint admission query`() = runBlocking {
        db.songDao().upsert(listOf(song(1L)))
        db.pendingEnrichmentDao().upsert(
            PendingEnrichmentEntity(
                songId = 1L,
                stage = EnrichmentStage.DONE,
                fingerprint = "fp-1",
                recordingMbid = "mbid-1",
                createdAtMs = 1_000L,
                updatedAtMs = 1_000L,
            ),
        )

        // Sanity precondition -- a song WITH a pending_enrichment row (any
        // stage) is NOT a fingerprint candidate, same as production before
        // any restart.
        assertTrue(
            "precondition: an already-pipelined song is excluded from admission",
            db.fingerprintCandidateDao().fingerprintCandidates(limit = 10).none { it.id == 1L },
        )

        EnrichmentIdentificationRestart.restart(db) { }

        val reAdmitted = db.fingerprintCandidateDao().fingerprintCandidates(limit = 10)
        assertTrue(
            "the P0 fix: after a restart, the song's pending_enrichment row is genuinely GONE, " +
                "so the REAL admission query re-selects it for a fresh fingerprint cycle -- not " +
                "merely 'a DB write happened'",
            reAdmitted.any { it.id == 1L },
        )
    }

    /**
     * **G2 Veritas remediation [Logis] — the Regent's `readmitCount = 0`
     * ruling (2026-08-11), proven end-to-end rather than by static
     * inspection alone.** [deleteAllForRestart]'s own KDoc argues this is
     * TRIVIALLY true because a deleted row carries no state forward and a
     * fresh insert's [PendingEnrichmentEntity.readmitCount] default-constructs
     * to 0 -- this test closes the loop by driving a real restarted song
     * through the REAL re-admission entry point and reading the resulting
     * row back, so the ruling is asserted against production code, not just
     * its documented reasoning.
     *
     * **Rite of the Unstranded Witness, Gate 1 amendment** — the re-admission
     * entry point is no longer [EnrichmentFingerprintRecorder.ensureQueued]
     * (deleted whole, US-INV-1: no row is ever created before a fingerprint
     * OUTCOME exists). [EnrichmentFingerprintRecorder.recordOutcome] is now
     * the sole row-creating call — the exact one the fingerprint pass makes
     * once a re-admitted, rowless candidate's decode completes — so this test
     * drives THAT instead, with a non-null fingerprint standing in for "the
     * decode succeeded."
     */
    @Test
    fun `restart followed by real re-admission yields a fresh row with readmitCount zero`() = runBlocking {
        db.songDao().upsert(listOf(song(1L)))
        db.pendingEnrichmentDao().upsert(
            PendingEnrichmentEntity(
                songId = 1L,
                stage = EnrichmentStage.FAILED,
                fingerprint = "fp-1",
                failureReason = EnrichmentFetchPass.FAILURE_REASON_ACOUSTID_NO_MATCH,
                createdAtMs = 1_000L,
                updatedAtMs = 1_000L,
                readmitCount = 3,
            ),
        )

        EnrichmentIdentificationRestart.restart(db) { }

        EnrichmentFingerprintRecorder(db.pendingEnrichmentDao()).recordOutcome(1L, "fp-1-fresh")

        val reAdmittedRow = db.pendingEnrichmentDao().findBySongId(1L)
        assertEquals(
            "a restarted song's fresh re-admitted row starts at readmitCount 0, " +
                "same as a song that had never been fingerprinted at all",
            0,
            reAdmittedRow?.readmitCount,
        )
    }
}
