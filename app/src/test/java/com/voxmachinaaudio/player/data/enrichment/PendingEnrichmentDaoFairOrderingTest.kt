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
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * [PendingEnrichmentDao.findByStage] — Rite of the Unwearied Witness, Gate B
 * [B] ("Fair ordering + admission/retry fairness"). `memory/proposed/
 * campaign_rite_of_the_unwearied_witness.md` §6 Gate B [B], §5 INV-5/INV-14.
 *
 * Real in-memory Room [AppDatabase] — mirrors
 * [com.voxmachinaaudio.player.data.enrichment.discogs.PendingDiscogsEnrichmentDaoTest]'s
 * own Discogs-leg sibling coverage of the SAME `ORDER BY
 * COALESCE(lastAttemptAtMs, createdAtMs) ASC` shape, proven here against the
 * AcoustID leg's own DAO.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class PendingEnrichmentDaoFairOrderingTest {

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
    )

    private fun row(
        songId: Long,
        stage: EnrichmentStage = EnrichmentStage.MBID,
        createdAtMs: Long = 0L,
        lastAttemptAtMs: Long? = null,
    ) = PendingEnrichmentEntity(
        songId = songId,
        stage = stage,
        attemptCount = 0,
        lastAttemptAtMs = lastAttemptAtMs,
        createdAtMs = createdAtMs,
        updatedAtMs = createdAtMs,
    )

    @Test
    fun `findByStage orders least-recently-attempted first -- never-attempted rows lead by createdAtMs, not by an eternal NULL`() = runBlocking {
        db.songDao().upsert(listOf(song(1L), song(2L), song(3L)))
        val dao = db.pendingEnrichmentDao()
        // Row 2 was attempted long ago (due for retry). Row 3 was attempted
        // recently. Row 1 has never been attempted -- COALESCE falls back to
        // its own createdAtMs, which sits BETWEEN the other two.
        dao.upsert(row(songId = 2L, createdAtMs = 500L, lastAttemptAtMs = 1_000L))
        dao.upsert(row(songId = 1L, createdAtMs = 2_000L, lastAttemptAtMs = null))
        dao.upsert(row(songId = 3L, createdAtMs = 500L, lastAttemptAtMs = 3_000L))

        val ordered = dao.findByStage(EnrichmentStage.MBID).map { it.songId }

        assertEquals(
            "ordered by COALESCE(lastAttemptAtMs, createdAtMs) ASC -- 2 (attempted @1000) then 1 (never-attempted, createdAtMs=2000) then 3 (attempted @3000)",
            listOf(2L, 1L, 3L),
            ordered,
        )
    }

    @Test
    fun `INV-14 -- a genuinely retry-due row is served ahead of a continuous stream of fresh-admission rows`() = runBlocking {
        // Mirrors PendingDiscogsEnrichmentDaoTest's own INV-14 counterexample
        // on the AcoustID leg's DAO. Row 1 was attempted once, long ago, and
        // is now genuinely due for retry. A continuous stream of
        // never-attempted fresh admissions (rows 2..500) arrives AFTER row
        // 1's own attempt -- under a bare nulls-first `ORDER BY
        // lastAttemptAtMs ASC` every one of those 499 fresh rows would sort
        // BEFORE row 1 forever. COALESCE gives each fresh row its own
        // createdAtMs instead, so row 1 (the oldest wait) still sorts FIRST.
        val songs = (1L..500L).map { song(it) }
        db.songDao().upsert(songs)
        val dao = db.pendingEnrichmentDao()

        dao.upsert(row(songId = 1L, createdAtMs = 0L, lastAttemptAtMs = 100L))
        for (songId in 2L..500L) {
            dao.upsert(row(songId = songId, createdAtMs = 1_000L + songId, lastAttemptAtMs = null))
        }

        val ordered = dao.findByStage(EnrichmentStage.MBID)

        assertEquals(
            "the retry-due row (songId=1, waiting since its own attempt at 100L) must be served FIRST, " +
                "ahead of all 499 never-attempted fresh-admission rows",
            1L,
            ordered.first().songId,
        )
    }
}
