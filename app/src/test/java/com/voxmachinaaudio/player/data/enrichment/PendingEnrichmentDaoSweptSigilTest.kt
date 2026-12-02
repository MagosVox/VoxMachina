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
 * [PendingEnrichmentDao.sweepStrandedFingerprintRows] — Rite of the
 * Unstranded Witness, Gate 2 ("The Swept Sigil"). `memory/proposed/
 * campaign_rite_of_the_unstranded_witness.md` §3 Gate 2, §7 US-INV-7.
 *
 * Real in-memory Room [AppDatabase] (mirrors [PendingEnrichmentDaoRestartTest]'s
 * own idiom) — the sweep is novel hand-written SQL
 * (`DELETE ... WHERE stage = 'FINGERPRINT' AND attestedAtMs IS NULL`), so it
 * is exercised against a real NATIVE-mode SQLite engine, not a fake DAO.
 *
 * Covers: a stage=FINGERPRINT row is deleted; rows at every other stage
 * (MBID/RELEASE/ART/DONE/FAILED) are untouched; the swept song is
 * subsequently re-selected by [FingerprintCandidateDao.fingerprintCandidates]
 * (the self-heal US-INV-2 already names, unmodified); the sweep is
 * idempotent (a second run against an already-swept table deletes nothing).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class PendingEnrichmentDaoSweptSigilTest {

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
    fun `sweep deletes a stranded FINGERPRINT row`() = runBlocking {
        db.songDao().upsert(listOf(song(1L)))
        val dao = db.pendingEnrichmentDao()
        dao.upsert(
            PendingEnrichmentEntity(
                songId = 1L,
                stage = EnrichmentStage.FINGERPRINT,
                createdAtMs = 1_000L,
                updatedAtMs = 1_000L,
            ),
        )

        dao.sweepStrandedFingerprintRows()

        assertNull(
            "a legacy pre-Gate-1 FINGERPRINT strand carries no durable outcome -- deleting it loses nothing",
            dao.findBySongId(1L),
        )
    }

    @Test
    fun `sweep leaves every other stage untouched -- MBID, RELEASE, ART, DONE, FAILED`() = runBlocking {
        val stages = listOf(
            EnrichmentStage.MBID,
            EnrichmentStage.RELEASE,
            EnrichmentStage.ART,
            EnrichmentStage.DONE,
            EnrichmentStage.FAILED,
        )
        db.songDao().upsert(stages.indices.map { song(it.toLong() + 1L) })
        val dao = db.pendingEnrichmentDao()
        stages.forEachIndexed { index, stage ->
            dao.upsert(
                PendingEnrichmentEntity(
                    songId = index + 1L,
                    stage = stage,
                    fingerprint = "fp-${index + 1}",
                    createdAtMs = 1_000L,
                    updatedAtMs = 1_000L,
                ),
            )
        }

        dao.sweepStrandedFingerprintRows()

        stages.forEachIndexed { index, stage ->
            val row = dao.findBySongId(index + 1L)
            assertEquals(
                "sweep is scoped to stage = FINGERPRINT only -- $stage must survive untouched",
                stage,
                row?.stage,
            )
        }
    }

    @Test
    fun `sweep never deletes an attested FINGERPRINT row -- attestedAtMs IS NULL symmetry guard`() = runBlocking {
        // A FINGERPRINT-stage row can never actually carry a set attestedAtMs in
        // production (recordAttested's own WHERE requires stage = 'FAILED'), but
        // the guard is kept for symmetry with deleteAllForRestart -- proven here
        // directly against the SQL rather than assumed.
        db.songDao().upsert(listOf(song(1L)))
        val dao = db.pendingEnrichmentDao()
        dao.upsert(
            PendingEnrichmentEntity(
                songId = 1L,
                stage = EnrichmentStage.FINGERPRINT,
                createdAtMs = 1_000L,
                updatedAtMs = 1_000L,
                attestedAtMs = 5_000L,
            ),
        )

        dao.sweepStrandedFingerprintRows()

        val found = dao.findBySongId(1L)
        assertEquals(EnrichmentStage.FINGERPRINT, found?.stage)
        assertEquals(5_000L, found?.attestedAtMs)
    }

    @Test
    fun `swept song is re-selected by fingerprintCandidates on the next pass -- US-INV-2 self-heal`() = runBlocking {
        db.songDao().upsert(listOf(song(1L)))
        val pendingDao = db.pendingEnrichmentDao()
        pendingDao.upsert(
            PendingEnrichmentEntity(
                songId = 1L,
                stage = EnrichmentStage.FINGERPRINT,
                createdAtMs = 1_000L,
                updatedAtMs = 1_000L,
            ),
        )
        val candidateDao = db.fingerprintCandidateDao()
        assertEquals(
            "before the sweep the stranded row still excludes the song from candidates",
            0,
            candidateDao.fingerprintCandidates(limit = 10).size,
        )

        pendingDao.sweepStrandedFingerprintRows()

        val candidates = candidateDao.fingerprintCandidates(limit = 10)
        assertEquals(1, candidates.size)
        assertEquals(1L, candidates.single().id)
    }

    @Test
    fun `sweep is idempotent -- a second run against an already-swept table deletes nothing`() = runBlocking {
        db.songDao().upsert(listOf(song(1L), song(2L)))
        val dao = db.pendingEnrichmentDao()
        dao.upsert(
            PendingEnrichmentEntity(
                songId = 1L,
                stage = EnrichmentStage.FINGERPRINT,
                createdAtMs = 1_000L,
                updatedAtMs = 1_000L,
            ),
        )
        dao.upsert(
            PendingEnrichmentEntity(
                songId = 2L,
                stage = EnrichmentStage.DONE,
                fingerprint = "fp-2",
                createdAtMs = 1_000L,
                updatedAtMs = 1_000L,
            ),
        )

        dao.sweepStrandedFingerprintRows()
        assertNull(dao.findBySongId(1L))
        assertEquals(EnrichmentStage.DONE, dao.findBySongId(2L)?.stage)

        // Second run: no FINGERPRINT rows left to delete, and the surviving
        // DONE row must remain completely undisturbed.
        dao.sweepStrandedFingerprintRows()
        assertNull(dao.findBySongId(1L))
        assertEquals(
            "a second sweep run must not disturb a surviving non-FINGERPRINT row",
            EnrichmentStage.DONE,
            dao.findBySongId(2L)?.stage,
        )
    }
}
