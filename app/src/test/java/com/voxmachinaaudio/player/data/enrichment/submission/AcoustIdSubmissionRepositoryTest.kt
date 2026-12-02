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

package com.voxmachinaaudio.player.data.enrichment.submission

import androidx.room.Room
import com.voxmachinaaudio.player.data.db.AppDatabase
import com.voxmachinaaudio.player.data.db.SongEntity
import com.voxmachinaaudio.player.data.enrichment.EnrichmentFetchPass
import com.voxmachinaaudio.player.data.enrichment.EnrichmentStage
import com.voxmachinaaudio.player.data.enrichment.PendingEnrichmentEntity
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
 * [AcoustIdSubmissionRepository] — Rite of the Retired Offering, Gate 1
 * ("The Durable Contribution Engine"). `memory/proposed/
 * campaign_rite_of_the_retired_offering.md` §2 G1.
 *
 * **Superseded pre-Retired-Offering shape.** This repository's own synchronous
 * `submit` (index→songId join + mid-flight-shrink reconciliation, once tested
 * here) is RETIRED — that chunk/ack/join logic now lives in [ContributionPass]
 * (see [ContributionPassTest] for its own coverage of the SAME two concerns
 * at chunk scale). This class's remaining surface is [AcoustIdSubmissionRepository.loadSubmittableCandidates]
 * (a thin DAO delegate, the read cap removed per campaign §4.2) and
 * [AcoustIdSubmissionRepository.attest] (the RO-INV-1 firewall write) —
 * exercised here against a real in-memory Room DB.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class AcoustIdSubmissionRepositoryTest {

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

    private fun song(id: Long, title: String = "Title $id") = SongEntity(
        id = id,
        title = title,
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

    private fun submittableRow(songId: Long) = PendingEnrichmentEntity(
        songId = songId,
        stage = EnrichmentStage.FAILED,
        fingerprint = "fp-$songId",
        failureReason = EnrichmentFetchPass.FAILURE_REASON_ACOUSTID_NO_MATCH,
        createdAtMs = 0L,
        updatedAtMs = 0L,
    )

    @Test
    fun `loadSubmittableCandidates delegates to the DAO's own unlimited query`() = runBlocking {
        db.songDao().upsert(listOf(song(1L), song(2L)))
        db.pendingEnrichmentDao().upsert(submittableRow(1L))
        db.pendingEnrichmentDao().upsert(submittableRow(2L))
        val repository = AcoustIdSubmissionRepository(db.pendingEnrichmentDao())

        val candidates = repository.loadSubmittableCandidates()

        assertEquals(setOf(1L, 2L), candidates.map { it.songId }.toSet())
    }

    @Test
    fun `attest stamps attestedAtMs on every currently-submittable selected song`() = runBlocking {
        db.songDao().upsert(listOf(song(1L), song(2L)))
        db.pendingEnrichmentDao().upsert(submittableRow(1L))
        db.pendingEnrichmentDao().upsert(submittableRow(2L))
        val repository = AcoustIdSubmissionRepository(db.pendingEnrichmentDao())

        repository.attest(setOf(1L, 2L), attestedAtMs = 5_000L)

        val row1 = db.pendingEnrichmentDao().findBySongId(1L)!!
        val row2 = db.pendingEnrichmentDao().findBySongId(2L)!!
        assertEquals(5_000L, row1.attestedAtMs)
        assertEquals(5_000L, row2.attestedAtMs)
    }

    @Test
    fun `an empty selection is a no-op — no DAO write side effect observable`() = runBlocking {
        db.songDao().upsert(listOf(song(1L)))
        db.pendingEnrichmentDao().upsert(submittableRow(1L))
        val repository = AcoustIdSubmissionRepository(db.pendingEnrichmentDao())

        repository.attest(emptySet(), attestedAtMs = 5_000L)

        assertNull(db.pendingEnrichmentDao().findBySongId(1L)!!.attestedAtMs)
    }

    @Test
    fun `attest silently skips a selected songId that is not currently submittable — the OS-INV-4 firewall regression`() = runBlocking {
        // The RO-INV-1 firewall regression: a songId outside the guarded
        // predicate (never fingerprinted/queried at all, here) must never be
        // stamped attested, no matter what the caller passes.
        db.songDao().upsert(listOf(song(1L)))
        db.pendingEnrichmentDao().upsert(
            PendingEnrichmentEntity(songId = 1L, stage = EnrichmentStage.MBID, createdAtMs = 0L, updatedAtMs = 0L),
        )
        val repository = AcoustIdSubmissionRepository(db.pendingEnrichmentDao())

        repository.attest(setOf(1L), attestedAtMs = 5_000L)

        assertNull(
            "a mid-pipeline (non-submittable) row must never be attested",
            db.pendingEnrichmentDao().findBySongId(1L)!!.attestedAtMs,
        )
    }

    @Test
    fun `attest never re-stamps a row already submitted — write-once`() = runBlocking {
        db.songDao().upsert(listOf(song(1L)))
        db.pendingEnrichmentDao().upsert(submittableRow(1L))
        db.pendingEnrichmentDao().recordAttested(listOf(1L), attestedAtMs = 1_000L)
        db.pendingEnrichmentDao().recordSubmissionAck(
            songId = 1L,
            submissionId = "sub-1",
            submissionStatus = "pending",
            submittedAtMs = 2_000L,
        )
        val repository = AcoustIdSubmissionRepository(db.pendingEnrichmentDao())

        repository.attest(setOf(1L), attestedAtMs = 9_999L)

        assertEquals(
            "a row whose submittedAtMs is already set must never be re-attested",
            1_000L,
            db.pendingEnrichmentDao().findBySongId(1L)!!.attestedAtMs,
        )
    }

    @Test
    fun `loadSubmittableCandidates never returns an already-submitted row`() = runBlocking {
        db.songDao().upsert(listOf(song(1L), song(2L)))
        db.pendingEnrichmentDao().upsert(submittableRow(1L))
        db.pendingEnrichmentDao().upsert(submittableRow(2L))
        db.pendingEnrichmentDao().recordSubmissionAck(
            songId = 1L,
            submissionId = "sub-1",
            submissionStatus = "pending",
            submittedAtMs = 2_000L,
        )
        val repository = AcoustIdSubmissionRepository(db.pendingEnrichmentDao())

        val candidates = repository.loadSubmittableCandidates()

        assertTrue(candidates.none { it.songId == 1L })
        assertEquals(listOf(2L), candidates.map { it.songId })
    }
}
