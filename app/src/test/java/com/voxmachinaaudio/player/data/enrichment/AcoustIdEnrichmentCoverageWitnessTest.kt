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

/**
 * [AcoustIdEnrichmentCoverageWitness.read] — Rite of the Legible Vigil, Gate
 * 1 ("Data & derived state"), Logis P0 build-mode cure (no proof artifacts).
 * `memory/proposed/campaign_rite_of_the_legible_vigil.md` §3.2, §5 G1, §6
 * G1-INV-2.
 *
 * Room-instrumented (real in-memory database), mirroring
 * [com.voxmachinaaudio.player.data.enrichment.FingerprintCandidateDaoTest]'s
 * own harness verbatim (Robolectric + `allowMainThreadQueries` in-memory
 * Room — JVM-runnable, does not hang). Proves G1-INV-2's own "X ≤ Y, the two
 * Y terms are disjoint" coherence contract by seeding pending rows across
 * every terminal/non-terminal [EnrichmentStage] plus eligible-not-yet-
 * enrolled songs.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class AcoustIdEnrichmentCoverageWitnessTest {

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

    private fun song(id: Long, canonicalLocation: String = "/storage/x/$id"): SongEntity = SongEntity(
        id = id,
        title = "Title $id",
        artist = "Artist",
        album = "Album",
        albumId = 0L,
        durationMs = 200_000L,
        uri = "content://stub/$id",
        albumArtUri = null,
        embeddedArtPath = null,
        artResolved = false,
        canonicalLocation = canonicalLocation,
        dateAdded = 0L,
        bitDepth = 16,
        sampleRate = 44_100,
        dateModified = 0L,
        mimeType = "audio/flac",
        fileSize = 40_000_000L,
        compressionType = null,
    )

    private fun pending(songId: Long, stage: EnrichmentStage): PendingEnrichmentEntity =
        PendingEnrichmentEntity(songId = songId, stage = stage, createdAtMs = 0L, updatedAtMs = 0L)

    private suspend fun readSnapshot(): AcoustIdEnrichmentCoverageWitness.Snapshot =
        AcoustIdEnrichmentCoverageWitness.read(db, db.pendingEnrichmentDao(), db.fingerprintCandidateDao())

    @Test
    fun `an empty library yields x=0, y=0 — hasNothingToIdentify, never a vacuous complete`() = runBlocking {
        val snapshot = readSnapshot()
        assertEquals(0, snapshot.x)
        assertEquals(0, snapshot.y)
        assertTrue(snapshot.hasNothingToIdentify)
        assertTrue("a y=0 library must never read isComplete", !snapshot.isComplete)
    }

    @Test
    fun `x sums ART, DONE, and FAILED rows only — MBID and RELEASE (mid-pipeline) are NOT counted in x`() = runBlocking {
        db.songDao().upsert((1L..5L).map { song(it) })
        db.pendingEnrichmentDao().upsert(pending(1L, EnrichmentStage.FINGERPRINT))
        db.pendingEnrichmentDao().upsert(pending(2L, EnrichmentStage.MBID))
        db.pendingEnrichmentDao().upsert(pending(3L, EnrichmentStage.RELEASE))
        db.pendingEnrichmentDao().upsert(pending(4L, EnrichmentStage.ART))
        db.pendingEnrichmentDao().upsert(pending(5L, EnrichmentStage.DONE))

        val snapshot = readSnapshot()

        assertEquals(
            "x must sum ART+DONE+FAILED only (here: ART=1, DONE=1, FAILED=0) — FINGERPRINT/MBID/RELEASE excluded",
            2,
            snapshot.x,
        )
    }

    @Test
    fun `y sums pending count() plus the eligible-not-yet-enrolled fingerprint front, and the two terms are disjoint`() = runBlocking {
        // Two songs admitted to the pipeline (any stage counts toward
        // pending count()); three more songs with NO pending_enrichment row
        // at all, so they are counted only by the eligible-not-yet-enrolled
        // fingerprint-candidate side.
        db.songDao().upsert((1L..5L).map { song(it) })
        db.pendingEnrichmentDao().upsert(pending(1L, EnrichmentStage.FINGERPRINT))
        db.pendingEnrichmentDao().upsert(pending(2L, EnrichmentStage.DONE))

        val snapshot = readSnapshot()

        assertEquals(
            "y = pending count() (2) + eligible-not-yet-enrolled fingerprintCandidates() (3, songs " +
                "3/4/5 which carry no pending_enrichment row) = 5",
            5,
            snapshot.y,
        )
    }

    @Test
    fun `a song with ANY pending row (any stage) is disjoint from countFingerprintCandidates — never double-counted`() = runBlocking {
        db.songDao().upsert(listOf(song(1L)))
        db.pendingEnrichmentDao().upsert(pending(1L, EnrichmentStage.MBID))

        val eligibleNotEnrolled = db.fingerprintCandidateDao().fingerprintCandidates(limit = 10)
        assertTrue(
            "a song already admitted to the pipeline must NOT still surface via " +
                "fingerprintCandidates() — the WHERE pe.songId IS NULL predicate's own disjointness",
            eligibleNotEnrolled.none { it.id == 1L },
        )

        val snapshot = readSnapshot()
        assertEquals("y must count this song exactly once (via pending count()), not twice", 1, snapshot.y)
    }

    @Test
    fun `x never exceeds y across a realistic mixed-stage library — G1-INV-2`() = runBlocking {
        db.songDao().upsert((1L..12L).map { song(it) })
        db.pendingEnrichmentDao().upsert(pending(1L, EnrichmentStage.FINGERPRINT))
        db.pendingEnrichmentDao().upsert(pending(2L, EnrichmentStage.FINGERPRINT))
        db.pendingEnrichmentDao().upsert(pending(3L, EnrichmentStage.MBID))
        db.pendingEnrichmentDao().upsert(pending(4L, EnrichmentStage.RELEASE))
        db.pendingEnrichmentDao().upsert(pending(5L, EnrichmentStage.ART))
        db.pendingEnrichmentDao().upsert(pending(6L, EnrichmentStage.ART))
        db.pendingEnrichmentDao().upsert(pending(7L, EnrichmentStage.DONE))
        db.pendingEnrichmentDao().upsert(pending(8L, EnrichmentStage.FAILED))
        // songs 9-12 have no pending_enrichment row — eligible-not-yet-enrolled.

        val snapshot = readSnapshot()

        assertEquals("sanity: 8 pending rows were seeded", 8, db.pendingEnrichmentDao().count())
        assertTrue(
            "x (${snapshot.x}) must never exceed y (${snapshot.y}) — G1-INV-2's own coherence contract",
            snapshot.x <= snapshot.y,
        )
        // x = ART(2) + DONE(1) + FAILED(1) = 4; y = pending(8) + eligible(4) = 12.
        assertEquals(4, snapshot.x)
        assertEquals(12, snapshot.y)
    }

    @Test
    fun `x reaching y yields isComplete true — the terminal state`() = runBlocking {
        db.songDao().upsert(listOf(song(1L), song(2L)))
        db.pendingEnrichmentDao().upsert(pending(1L, EnrichmentStage.DONE))
        db.pendingEnrichmentDao().upsert(pending(2L, EnrichmentStage.FAILED))

        val snapshot = readSnapshot()

        assertEquals(2, snapshot.x)
        assertEquals(2, snapshot.y)
        assertTrue(snapshot.isComplete)
        assertTrue(!snapshot.hasNothingToIdentify)
    }
}
