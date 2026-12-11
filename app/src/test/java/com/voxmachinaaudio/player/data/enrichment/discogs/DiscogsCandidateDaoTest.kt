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
 * [DiscogsCandidateDao.deleteAll] — Rite of the Ready Hand, Gate 2 ("Restart
 * Identification"). `memory/proposed/campaign_rite_of_the_ready_hand.md` §6
 * G2. Mirrors
 * [com.voxmachinaaudio.player.data.enrichment.EnrichmentCandidateDaoTest]'s
 * own `deleteAll` coverage for the AcoustID sibling — real in-memory Room,
 * the same "SQLite-level guarantee, not a Kotlin-level one" argument that
 * class's own KDoc gives for exercising the real DAO rather than a fake.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class DiscogsCandidateDaoTest {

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

    private fun pendingRow(songId: Long) = PendingDiscogsEnrichmentEntity(
        songId = songId,
        stage = DiscogsFetchStage.RESOLVE,
        attemptCount = 0,
        lastAttemptAtMs = null,
        failureReason = null,
        createdAtMs = 0L,
        updatedAtMs = 0L,
    )

    private fun candidateRow(songId: Long, rank: Int, discogsReleaseId: Long) = DiscogsCandidateEntity(
        songId = songId,
        discogsReleaseId = discogsReleaseId,
        title = "Artist - Album $discogsReleaseId",
        year = "1999",
        genres = "",
        styles = "",
        labels = "",
        catalogNumber = null,
        country = null,
        rank = rank,
        relevance = 1.0,
        isExactMatch = true,
    )

    @Test
    fun `deleteAll clears every candidate row across every song`() = runBlocking {
        db.songDao().upsert(listOf(song(1L), song(2L)))
        db.pendingDiscogsEnrichmentDao().upsert(pendingRow(1L))
        db.pendingDiscogsEnrichmentDao().upsert(pendingRow(2L))
        db.discogsCandidateDao().insertAll(
            listOf(
                candidateRow(1L, rank = 0, discogsReleaseId = 100L),
                candidateRow(1L, rank = 1, discogsReleaseId = 101L),
                candidateRow(2L, rank = 0, discogsReleaseId = 200L),
            ),
        )

        db.discogsCandidateDao().deleteAll()

        assertTrue(db.discogsCandidateDao().findBySongId(1L).isEmpty())
        assertTrue(db.discogsCandidateDao().findBySongId(2L).isEmpty())
        db.openHelper.readableDatabase.query("SELECT COUNT(*) FROM discogs_candidate").use { c ->
            c.moveToFirst()
            assertEquals(0, c.getInt(0))
        }
    }

    @Test
    fun `deleteAll on an already-empty table is a clean no-op`() = runBlocking {
        db.discogsCandidateDao().deleteAll()

        db.openHelper.readableDatabase.query("SELECT COUNT(*) FROM discogs_candidate").use { c ->
            c.moveToFirst()
            assertEquals(0, c.getInt(0))
        }
    }
}
