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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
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
 * [EnrichmentEntity.batchId] + its Gate 6 Phase A `EnrichmentDao` query
 * siblings — round-trip, `findByBatchId`, `findBySongIds`, `appliedHistory`,
 * `allApplied`, `stampReverted`, and the manifest count queries. Rite of the
 * Attested Identity, Gate 6 Phase A. `memory/proposed/
 * campaign_rite_of_the_attested_identity.md` §6 G6, §11 G6 Phase A.
 *
 * Same in-memory Room + Robolectric pattern as
 * [EnrichmentDaoReanchorGuardedTest] / [com.voxmachinaaudio.player.data.loudness.LoudnessMeasurementDaoTest].
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class EnrichmentDaoBatchIdTest {

    private lateinit var db: AppDatabase

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        db = Room.inMemoryDatabaseBuilder(
            RuntimeEnvironment.getApplication(),
            AppDatabase::class.java,
        )
            .fallbackToDestructiveMigration()
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() {
        if (::db.isInitialized) db.close()
        Dispatchers.resetMain()
    }

    private fun row(
        songId: Long,
        batchId: String? = null,
        appliedAtMs: Long? = null,
        backup: String = "blob-$songId",
    ) = EnrichmentEntity(
        songId = songId,
        fingerprint = "a song|an artist|180000",
        bitDepth = 16,
        sampleRate = 44100,
        mimeType = "audio/flac",
        fileSize = 40_000_000L,
        backupTagBlob = backup.toByteArray(),
        backupCapturedAtMs = 1_000L,
        appliedFieldsJson = if (appliedAtMs != null) """{"title":"x"}""" else null,
        appliedAtMs = appliedAtMs,
        batchId = batchId,
    )

    @Test
    fun `a row inserted without batchId reads back null (pre-G6A row shape)`() = runBlocking {
        val dao = db.enrichmentDao()
        db.seedEnrichment(row(songId = 1L))
        assertNull(dao.findBySongId(1L)!!.batchId)
    }

    @Test
    fun `batchId round-trips through upsert and findBySongId`() = runBlocking {
        val dao = db.enrichmentDao()
        db.seedEnrichment(row(songId = 1L, batchId = "batch-A"))
        assertEquals("batch-A", dao.findBySongId(1L)!!.batchId)
    }

    @Test
    fun `findByBatchId returns only rows sharing that batchId`() = runBlocking {
        val dao = db.enrichmentDao()
        db.seedEnrichment(row(songId = 1L, batchId = "batch-A"))
        db.seedEnrichment(row(songId = 2L, batchId = "batch-A"))
        db.seedEnrichment(row(songId = 3L, batchId = "batch-B"))
        db.seedEnrichment(row(songId = 4L, batchId = null))

        val found = dao.findByBatchId("batch-A").map { it.songId }.sorted()
        assertEquals(listOf(1L, 2L), found)
    }

    @Test
    fun `findBySongIds returns exactly the requested rows, deduplicated, in ascending id order`() = runBlocking {
        val dao = db.enrichmentDao()
        (1L..5L).forEach { db.seedEnrichment(row(songId = it)) }

        assertTrue(dao.findBySongIds(emptyList()).isEmpty())
        val found = dao.findBySongIds(listOf(2L, 4L, 99L)).map { it.songId }.sorted()
        assertEquals(listOf(2L, 4L), found)

        // Duplicate ids collapse, a missing id is skipped, and rows come back in ascending id order.
        assertEquals(listOf(1L, 3L, 5L), dao.findBySongIds(listOf(5L, 3L, 99L, 1L, 3L, 5L, 5L)).map { it.songId })
    }

    @Test
    fun `appliedHistory and allApplied only include rows with a non-null appliedAtMs`() = runBlocking {
        val dao = db.enrichmentDao()
        db.seedEnrichment(row(songId = 1L, appliedAtMs = 100L))
        db.seedEnrichment(row(songId = 2L, appliedAtMs = null)) // backup only, never applied
        db.seedEnrichment(row(songId = 3L, appliedAtMs = 200L))

        val history = dao.appliedHistory().first().map { it.songId }
        assertEquals(listOf(3L, 1L), history) // newest appliedAtMs first
        assertEquals(setOf(1L, 3L), dao.allApplied().map { it.songId }.toSet())
    }

    @Test
    fun `stampReverted sets ONLY lastRevertedAtMs, leaving every other column untouched`() = runBlocking {
        val dao = db.enrichmentDao()
        db.seedEnrichment(row(songId = 1L, batchId = "batch-A", appliedAtMs = 100L))

        dao.stampReverted(1L, 9_999L)

        val after = dao.findBySongId(1L)!!
        assertEquals(9_999L, after.lastRevertedAtMs)
        assertEquals("batch-A", after.batchId)
        assertEquals(100L, after.appliedAtMs)
    }

    @Test
    fun `manifest count queries -- countApplied, countAppliedByBatch, countAppliedByAlbum`() = runBlocking {
        val dao = db.enrichmentDao()
        val songDao = db.songDao()

        db.seedEnrichment(row(songId = 1L, batchId = "batch-A", appliedAtMs = 100L))
        db.seedEnrichment(row(songId = 2L, batchId = "batch-A", appliedAtMs = 200L))
        db.seedEnrichment(row(songId = 3L, batchId = "batch-B", appliedAtMs = 300L))
        db.seedEnrichment(row(songId = 4L, batchId = null, appliedAtMs = null)) // backup only

        assertEquals(3, dao.countApplied())
        assertEquals(2, dao.countAppliedByBatch("batch-A"))
        assertEquals(1, dao.countAppliedByBatch("batch-B"))
        assertEquals(0, dao.countAppliedByBatch("batch-nonexistent"))

        songDao.upsert(
            listOf(
                songEntity(id = 1L, albumId = 77L),
                songEntity(id = 2L, albumId = 77L),
                songEntity(id = 3L, albumId = 88L),
            ),
        )
        assertEquals(2, dao.countAppliedByAlbum(77L))
        assertEquals(1, dao.countAppliedByAlbum(88L))
        assertEquals(0, dao.countAppliedByAlbum(99L))
    }

    private fun songEntity(id: Long, albumId: Long) = com.voxmachinaaudio.player.data.db.SongEntity(
        id = id,
        title = "Title $id",
        artist = "Artist",
        album = "Album",
        albumId = albumId,
        durationMs = 180_000L,
        uri = "content://fake/document/$id",
        albumArtUri = null,
        embeddedArtPath = null,
        artResolved = false,
        canonicalLocation = "/storage/x/$id",
        dateAdded = 0L,
        bitDepth = 16,
        sampleRate = 44_100,
        dateModified = 0L,
        mimeType = "audio/flac",
        fileName = "Track$id.flac",
        fileSize = 40_000_000L,
    )
}
