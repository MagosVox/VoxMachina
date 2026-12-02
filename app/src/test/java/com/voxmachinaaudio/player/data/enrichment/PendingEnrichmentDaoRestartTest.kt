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
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * [PendingEnrichmentDao.deleteAllForRestart]/[PendingEnrichmentDao.countEligibleForRestart] —
 * Rite of the Ready Hand, Gate 2 ("Restart Identification"). `memory/proposed/
 * campaign_rite_of_the_ready_hand.md` G2.
 *
 * **G2 Veritas remediation [P0, Scrutator] — DELETE, not UPDATE-reset.** The
 * original build UPDATEd every row in place. This DAO-level test now covers
 * the corrected DELETE shape; [EnrichmentIdentificationRestart]'s own
 * chain-into-selection test proves the DOWNSTREAM effect this DELETE exists
 * to produce (the deleted song is re-selected by
 * [FingerprintCandidateDao.fingerprintCandidates], not merely that a DB
 * write happened).
 *
 * Real in-memory Room [AppDatabase] (mirrors
 * [PendingEnrichmentDaoRetiredOfferingTest]'s own idiom). Covers the bulk
 * DELETE's own contract — every non-attested row REMOVED, regardless of its
 * stage — and the SOLE load-bearing safety property the campaign names
 * explicitly: `enrichment_records` (applied-tag + revert history) survives a
 * restart completely untouched, because it is a disjoint table with no FK
 * relationship to `pending_enrichment` or `enrichment_candidate`.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class PendingEnrichmentDaoRestartTest {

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
    fun `deleteAllForRestart deletes every non-attested row -- DONE, FAILED, and mid-pipeline alike`() = runBlocking {
        db.songDao().upsert(listOf(song(1L), song(2L), song(3L)))
        val dao = db.pendingEnrichmentDao()
        dao.upsert(
            PendingEnrichmentEntity(
                songId = 1L,
                stage = EnrichmentStage.DONE,
                fingerprint = "fp-1",
                recordingMbid = "mbid-1",
                attemptCount = 4,
                createdAtMs = 1_000L,
                updatedAtMs = 1_000L,
                lastAttemptAtMs = 1_500L,
                readmitCount = 3,
                reviewedAtMs = 2_000L,
            ),
        )
        dao.upsert(
            PendingEnrichmentEntity(
                songId = 2L,
                stage = EnrichmentStage.FAILED,
                fingerprint = "fp-2",
                failureReason = EnrichmentFetchPass.FAILURE_REASON_ACOUSTID_NO_MATCH,
                createdAtMs = 1_000L,
                updatedAtMs = 1_000L,
                readmitCount = 1,
            ),
        )
        dao.upsert(
            PendingEnrichmentEntity(
                songId = 3L,
                stage = EnrichmentStage.RELEASE,
                fingerprint = "fp-3",
                createdAtMs = 1_000L,
                updatedAtMs = 1_000L,
            ),
        )

        dao.deleteAllForRestart()

        for (songId in listOf(1L, 2L, 3L)) {
            assertNull(
                "every non-attested row is DELETED, not reset in place -- the DB-write-only " +
                    "no-op the P0 remediation closes",
                dao.findBySongId(songId),
            )
        }
    }

    @Test
    fun `deleteAllForRestart never disturbs an already-attested, mid-contribution row`() = runBlocking {
        db.songDao().upsert(listOf(song(1L)))
        val dao = db.pendingEnrichmentDao()
        dao.upsert(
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

        dao.deleteAllForRestart()

        val found = dao.findBySongId(1L)!!
        assertEquals(
            "the attestedAtMs IS NULL guard is kept verbatim -- a mid-contribution row must " +
                "never be deleted by this bulk write",
            EnrichmentStage.FAILED,
            found.stage,
        )
        assertEquals(5_000L, found.attestedAtMs)
    }

    @Test
    fun `deleteAllForRestart never touches enrichment_records -- disjoint table, no FK relationship`() = runBlocking {
        db.songDao().upsert(listOf(song(1L)))
        db.pendingEnrichmentDao().upsert(
            PendingEnrichmentEntity(
                songId = 1L,
                stage = EnrichmentStage.DONE,
                fingerprint = "fp-1",
                createdAtMs = 1_000L,
                updatedAtMs = 1_000L,
            ),
        )
        db.enrichmentDao().upsert(
            EnrichmentEntity(
                songId = 1L,
                fingerprint = "song|artist|180000",
                bitDepth = 16,
                sampleRate = 44_100,
                mimeType = "audio/flac",
                fileSize = 0L,
                backupTagBlob = "original-backup-bytes".toByteArray(),
                backupCapturedAtMs = 1_000L,
                appliedFieldsJson = """{"title":"enriched"}""",
                appliedAtMs = 100L,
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

        // The full G2 reset shape -- candidate wipe + bulk delete, the SAME
        // pair EnrichmentIdentificationRestart.restart runs in one
        // transaction -- exercised directly here (no WorkManager/Context
        // needed) to prove the load-bearing safety property the campaign
        // names explicitly.
        db.enrichmentCandidateDao().deleteAll()
        db.pendingEnrichmentDao().deleteAllForRestart()

        val record = db.enrichmentDao().findBySongId(1L)
        assertEquals(
            "enrichment_records (applied tags + revert history) MUST survive a restart untouched",
            "song|artist|180000",
            record?.fingerprint,
        )
        assertEquals("""{"title":"enriched"}""", record?.appliedFieldsJson)
        assertEquals(100L, record?.appliedAtMs)
        assertEquals("original-backup-bytes", record?.backupTagBlob?.let { String(it) })
    }

    @Test
    fun `countEligibleForRestart counts every non-attested row, excludes an attested one`() = runBlocking {
        db.songDao().upsert(listOf(song(1L), song(2L), song(3L)))
        val dao = db.pendingEnrichmentDao()
        assertEquals(0, dao.countEligibleForRestart())

        dao.upsert(
            PendingEnrichmentEntity(
                songId = 1L,
                stage = EnrichmentStage.DONE,
                fingerprint = "fp-1",
                createdAtMs = 1_000L,
                updatedAtMs = 1_000L,
            ),
        )
        dao.upsert(
            PendingEnrichmentEntity(
                songId = 2L,
                stage = EnrichmentStage.RELEASE,
                fingerprint = "fp-2",
                createdAtMs = 1_000L,
                updatedAtMs = 1_000L,
            ),
        )
        dao.upsert(
            PendingEnrichmentEntity(
                songId = 3L,
                stage = EnrichmentStage.FAILED,
                fingerprint = "fp-3",
                createdAtMs = 1_000L,
                updatedAtMs = 1_000L,
                attestedAtMs = 5_000L,
            ),
        )

        assertEquals(
            "the attested row is excluded from the count -- SAME predicate deleteAllForRestart itself deletes on",
            2,
            dao.countEligibleForRestart(),
        )
    }
}
