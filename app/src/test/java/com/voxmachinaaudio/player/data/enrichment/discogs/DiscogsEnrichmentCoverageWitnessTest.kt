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
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * [DiscogsEnrichmentCoverageWitness.read] — Rite of the Legible Vigil, Gate 1
 * ("Data & derived state"), Logis P0 build-mode cure (no proof artifacts).
 * `memory/proposed/campaign_rite_of_the_legible_vigil.md` §3.2 "Discogs leg,"
 * §5 G1, §6 G1-INV-2. Mirrors
 * [com.voxmachinaaudio.player.data.enrichment.AcoustIdEnrichmentCoverageWitnessTest]'s
 * own harness/shape exactly (Antecessor ADAPTABLE reuse) — the ONE structural
 * difference is X's own two-addend sum (no ART-equivalent stage on this leg)
 * and Y's admission-lag term ([DiscogsAdmissionCandidateDao.countDiscogsAdmissionCandidates],
 * artist+title non-blank admission floor) rather than the AcoustID leg's
 * fingerprint-compute-lag term.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class DiscogsEnrichmentCoverageWitnessTest {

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

    private fun song(id: Long, artist: String = "Artist", title: String = "Title $id"): SongEntity = SongEntity(
        id = id,
        title = title,
        artist = artist,
        album = "Album",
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

    private fun pending(songId: Long, stage: DiscogsFetchStage): PendingDiscogsEnrichmentEntity =
        PendingDiscogsEnrichmentEntity(songId = songId, stage = stage, createdAtMs = 0L, updatedAtMs = 0L)

    private suspend fun readSnapshot(): DiscogsEnrichmentCoverageWitness.Snapshot =
        DiscogsEnrichmentCoverageWitness.read(db, db.pendingDiscogsEnrichmentDao(), db.discogsAdmissionCandidateDao())

    @Test
    fun `an empty library yields x=0, y=0 — hasNothingToIdentify, never a vacuous complete`() = runBlocking {
        val snapshot = readSnapshot()
        assertEquals(0, snapshot.x)
        assertEquals(0, snapshot.y)
        assertTrue(snapshot.hasNothingToIdentify)
        assertTrue(!snapshot.isComplete)
    }

    @Test
    fun `x sums DONE and FAILED rows only — SEARCH and RESOLVE (mid-pipeline) are NOT counted in x — no ART-equivalent addend`() = runBlocking {
        db.songDao().upsert((1L..4L).map { song(it) })
        db.pendingDiscogsEnrichmentDao().upsert(pending(1L, DiscogsFetchStage.SEARCH))
        db.pendingDiscogsEnrichmentDao().upsert(pending(2L, DiscogsFetchStage.RESOLVE))
        db.pendingDiscogsEnrichmentDao().upsert(pending(3L, DiscogsFetchStage.DONE))
        db.pendingDiscogsEnrichmentDao().upsert(pending(4L, DiscogsFetchStage.FAILED))

        val snapshot = readSnapshot()

        assertEquals(
            "x must sum DONE+FAILED only (here: DONE=1, FAILED=1) — SEARCH/RESOLVE excluded, no third addend",
            2,
            snapshot.x,
        )
    }

    @Test
    fun `y sums pending count() plus the eligible-not-yet-admitted Discogs-search front, and the two terms are disjoint`() = runBlocking {
        db.songDao().upsert((1L..5L).map { song(it) })
        db.pendingDiscogsEnrichmentDao().upsert(pending(1L, DiscogsFetchStage.SEARCH))
        db.pendingDiscogsEnrichmentDao().upsert(pending(2L, DiscogsFetchStage.DONE))
        // songs 3/4/5 carry no pending_discogs_enrichment row — counted only
        // via the eligible-not-yet-admitted admission-candidate side.

        val snapshot = readSnapshot()

        assertEquals(
            "y = pending count() (2) + eligible-not-yet-admitted countDiscogsAdmissionCandidates() (3) = 5",
            5,
            snapshot.y,
        )
    }

    @Test
    fun `a song with ANY pending row (any stage) is disjoint from countDiscogsAdmissionCandidates — never double-counted`() = runBlocking {
        db.songDao().upsert(listOf(song(1L)))
        db.pendingDiscogsEnrichmentDao().upsert(pending(1L, DiscogsFetchStage.RESOLVE))

        val eligibleNotAdmitted = db.discogsAdmissionCandidateDao().discogsAdmissionCandidates(limit = 10)
        assertTrue(
            "a song already admitted to the Discogs pipeline must NOT still surface via " +
                "discogsAdmissionCandidates() — the WHERE pde.songId IS NULL predicate's own disjointness",
            eligibleNotAdmitted.none { it.id == 1L },
        )

        val snapshot = readSnapshot()
        assertEquals("y must count this song exactly once (via pending count()), not twice", 1, snapshot.y)
    }

    @Test
    fun `a song with blank artist or title is excluded from y's admission-lag term entirely — the admission floor`() = runBlocking {
        db.songDao().upsert(
            listOf(
                song(1L, artist = "", title = "Has No Artist"),
                song(2L, artist = "Has No Title", title = ""),
                song(3L), // both present — the only genuinely admissible one
            ),
        )

        val snapshot = readSnapshot()

        assertEquals(
            "only song 3 (non-blank artist AND title) counts toward y — a blank-artist or " +
                "blank-title song is never admission-eligible on either the AcoustID leg's fencing " +
                "posture or this leg's own artist+title floor",
            1,
            snapshot.y,
        )
    }

    @Test
    fun `x never exceeds y across a realistic mixed-stage library — G1-INV-2`() = runBlocking {
        db.songDao().upsert((1L..10L).map { song(it) })
        db.pendingDiscogsEnrichmentDao().upsert(pending(1L, DiscogsFetchStage.SEARCH))
        db.pendingDiscogsEnrichmentDao().upsert(pending(2L, DiscogsFetchStage.SEARCH))
        db.pendingDiscogsEnrichmentDao().upsert(pending(3L, DiscogsFetchStage.RESOLVE))
        db.pendingDiscogsEnrichmentDao().upsert(pending(4L, DiscogsFetchStage.DONE))
        db.pendingDiscogsEnrichmentDao().upsert(pending(5L, DiscogsFetchStage.DONE))
        db.pendingDiscogsEnrichmentDao().upsert(pending(6L, DiscogsFetchStage.FAILED))
        // songs 7-10 have no pending_discogs_enrichment row.

        val snapshot = readSnapshot()

        assertEquals("sanity: 6 pending rows were seeded", 6, db.pendingDiscogsEnrichmentDao().count())
        assertTrue(
            "x (${snapshot.x}) must never exceed y (${snapshot.y}) — G1-INV-2's own coherence contract",
            snapshot.x <= snapshot.y,
        )
        // x = DONE(2) + FAILED(1) = 3; y = pending(6) + eligible(4) = 10.
        assertEquals(3, snapshot.x)
        assertEquals(10, snapshot.y)
    }

    @Test
    fun `x reaching y yields isComplete true — the terminal state`() = runBlocking {
        db.songDao().upsert(listOf(song(1L), song(2L)))
        db.pendingDiscogsEnrichmentDao().upsert(pending(1L, DiscogsFetchStage.DONE))
        db.pendingDiscogsEnrichmentDao().upsert(pending(2L, DiscogsFetchStage.FAILED))

        val snapshot = readSnapshot()

        assertEquals(2, snapshot.x)
        assertEquals(2, snapshot.y)
        assertTrue(snapshot.isComplete)
        assertTrue(!snapshot.hasNothingToIdentify)
    }
}
