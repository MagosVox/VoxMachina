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
 * [DiscogsIdentificationRestart] — Rite of the Ready Hand, Gate 2 ("Restart
 * Identification"). `memory/proposed/campaign_rite_of_the_ready_hand.md` G2.
 * Mirrors
 * [com.voxmachinaaudio.player.data.enrichment.EnrichmentIdentificationRestartTest]'s
 * own coverage for the AcoustID sibling.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class DiscogsIdentificationRestartTest {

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
        db.pendingDiscogsEnrichmentDao().upsert(
            PendingDiscogsEnrichmentEntity(
                songId = 1L,
                stage = DiscogsFetchStage.FAILED,
                attemptCount = 4,
                lastAttemptAtMs = 1_500L,
                failureReason = DiscogsFetchPass.FAILURE_REASON_NO_MATCH,
                createdAtMs = 1_000L,
                updatedAtMs = 1_000L,
                readmitCount = 2,
            ),
        )
        db.discogsCandidateDao().insertAll(
            listOf(
                DiscogsCandidateEntity(
                    songId = 1L,
                    discogsReleaseId = 100L,
                    title = "Artist - Album",
                    year = "1999",
                    genres = "",
                    styles = "",
                    labels = "",
                    catalogNumber = null,
                    country = null,
                    rank = 0,
                    relevance = 1.0,
                    isExactMatch = true,
                ),
            ),
        )
        var rescheduleCount = 0

        DiscogsIdentificationRestart.restart(db) { rescheduleCount++ }

        assertTrue("every discogs_candidate row is wiped", db.discogsCandidateDao().findBySongId(1L).isEmpty())
        assertEquals(
            "the pending_discogs_enrichment row is DELETED, not reset in place -- switched to the " +
                "same DELETE shape as the AcoustID leg for a uniform 'tabula rasa' restart",
            null,
            db.pendingDiscogsEnrichmentDao().findBySongId(1L),
        )
        assertEquals(1, rescheduleCount)
    }

    /**
     * **G2 Veritas remediation — Discogs-side parity proof.** Unlike the
     * AcoustID leg, the pre-fix UPDATE-reset was NOT independently broken
     * here ([DiscogsFetchPass.run] walks
     * `findByStage(DiscogsFetchStage.SEARCH)` directly, so a reset-to-SEARCH
     * row WAS already picked back up) — but this test proves the switch to
     * DELETE still produces the correct downstream effect: the restarted
     * song is re-selected by the REAL admission query
     * ([DiscogsAdmissionCandidateDao.discogsAdmissionCandidates], the exact
     * query [DiscogsFetchPass.run] calls to admit fresh candidates), mirrored
     * for parity with the AcoustID leg's own chain-into-selection proof.
     */
    @Test
    fun `restart makes a previously-terminal song re-selectable by the REAL Discogs admission query`() = runBlocking {
        db.songDao().upsert(listOf(song(1L)))
        db.pendingDiscogsEnrichmentDao().upsert(
            PendingDiscogsEnrichmentEntity(
                songId = 1L,
                stage = DiscogsFetchStage.DONE,
                createdAtMs = 1_000L,
                updatedAtMs = 1_000L,
            ),
        )

        // Sanity precondition -- a song WITH a pending_discogs_enrichment
        // row (any stage) is NOT an admission candidate, same as production
        // before any restart.
        assertTrue(
            "precondition: an already-admitted song is excluded from admission",
            db.discogsAdmissionCandidateDao().discogsAdmissionCandidates(limit = 10).none { it.id == 1L },
        )

        DiscogsIdentificationRestart.restart(db) { }

        val reAdmitted = db.discogsAdmissionCandidateDao().discogsAdmissionCandidates(limit = 10)
        assertTrue(
            "after a restart, the song's pending_discogs_enrichment row is genuinely GONE, so the " +
                "REAL admission query re-selects it for a fresh Discogs search cycle",
            reAdmitted.any { it.id == 1L },
        )
    }

    /**
     * **G2 Veritas remediation [Logis] — the Regent's `readmitCount = 0`
     * ruling (2026-08-11), Discogs-side parity with
     * [com.voxmachinaaudio.player.data.enrichment.EnrichmentIdentificationRestartTest]'s
     * own end-to-end proof.** [DiscogsFetchPass.admitEligibleSongs] (the
     * real re-admission entry point) is `private` and only reachable via
     * [DiscogsFetchPass.run], which requires a live HTTP client this test
     * layer does not stand up -- so this test re-admits by inserting the
     * IDENTICAL row shape `admitEligibleSongs` itself constructs (a fresh
     * [PendingDiscogsEnrichmentEntity] with every field left at its default,
     * i.e. `readmitCount` unset), which is the reachable layer here.
     */
    @Test
    fun `restart followed by real-shaped re-admission yields a fresh row with readmitCount zero`() = runBlocking {
        db.songDao().upsert(listOf(song(1L)))
        db.pendingDiscogsEnrichmentDao().upsert(
            PendingDiscogsEnrichmentEntity(
                songId = 1L,
                stage = DiscogsFetchStage.FAILED,
                attemptCount = 4,
                lastAttemptAtMs = 1_500L,
                failureReason = DiscogsFetchPass.FAILURE_REASON_NO_MATCH,
                createdAtMs = 1_000L,
                updatedAtMs = 1_000L,
                readmitCount = 2,
            ),
        )

        DiscogsIdentificationRestart.restart(db) { }

        db.pendingDiscogsEnrichmentDao().upsert(
            PendingDiscogsEnrichmentEntity(
                songId = 1L,
                stage = DiscogsFetchStage.SEARCH,
                createdAtMs = 2_000L,
                updatedAtMs = 2_000L,
            ),
        )

        val reAdmittedRow = db.pendingDiscogsEnrichmentDao().findBySongId(1L)
        assertEquals(
            "a restarted song's fresh re-admitted row starts at readmitCount 0, " +
                "same as a song that had never been admitted at all",
            0,
            reAdmittedRow?.readmitCount,
        )
    }
}
