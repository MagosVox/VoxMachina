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

package com.voxmachinaaudio.player.data.db

import androidx.room.Room
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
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
 * Round-trip proof for [SongDao.resolvedArtForLivenessSweep] and
 * [SongDao.rearmArtForLivenessSweep] — Rite of the Unfading Ikon, Gate 2
 * ("The Liveness Sweep"). `memory/proposed/campaign_rite_of_the_unfading_ikon.md`
 * §12 Gate 2, remediating the Gate 2 Veritas [P0] "no tests for the Gate 2
 * mechanism" finding.
 *
 * Covers the DAO-level shape of INV-2 (genuinely-artless rows excluded) and
 * INV-3 (convergence: a row whose locator is nulled by re-extraction drops
 * out of the candidate set on the next query). The liveness-PROBE behavior
 * (file-present-vs-missing, dual-locator gating, URI-probe) is covered at
 * the [com.voxmachinaaudio.player.data.LibrarySyncManager.sweepDeadArt]
 * layer in `LibrarySyncManagerLivenessSweepTest`; this file proves the SQL
 * projection and re-arm query in isolation against a real (in-memory) Room
 * database, mirroring [SongDaoNeighborQueriesTest]'s convention.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class SongDaoLivenessSweepQueryTest {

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

    private fun songEntity(
        id: Long,
        embeddedArtPath: String? = null,
        albumArtUri: String? = null,
        artResolved: Boolean = true,
    ) = SongEntity(
        id = id,
        title = "Title $id",
        artist = "Artist",
        album = "Album",
        albumId = 1L,
        durationMs = 1000L,
        uri = "content://song/$id",
        fileName = "file_$id.flac",
        albumArtUri = albumArtUri,
        embeddedArtPath = embeddedArtPath,
        artResolved = artResolved,
        canonicalLocation = "loc/$id",
        dateAdded = 0L,
        bitDepth = null,
        sampleRate = null,
    )

    @Test
    fun `both-null resolved row is excluded from the sweep candidate set (INV-2)`() = runBlocking {
        val dao = db.songDao()
        dao.upsert(
            listOf(
                songEntity(id = 1L, embeddedArtPath = null, albumArtUri = null, artResolved = true),
                songEntity(id = 2L, embeddedArtPath = "/cache/art/2.jpg", artResolved = true),
            ),
        )

        val candidates = dao.resolvedArtForLivenessSweep()

        assertEquals("only the single-locator row is a candidate", 1, candidates.size)
        assertEquals(2L, candidates.single().id)
    }

    @Test
    fun `unresolved rows (artResolved=0) are excluded regardless of locator`() = runBlocking {
        val dao = db.songDao()
        dao.upsert(
            listOf(
                songEntity(id = 3L, embeddedArtPath = "/cache/art/3.jpg", artResolved = false),
            ),
        )

        val candidates = dao.resolvedArtForLivenessSweep()

        assertTrue("unresolved rows never enter the sweep candidate set", candidates.isEmpty())
    }

    @Test
    fun `albumArtUri-only row is a candidate`() = runBlocking {
        val dao = db.songDao()
        dao.upsert(
            listOf(
                songEntity(id = 4L, embeddedArtPath = null, albumArtUri = "content://media/art/4", artResolved = true),
            ),
        )

        val candidates = dao.resolvedArtForLivenessSweep()

        assertEquals(1, candidates.size)
        assertEquals(4L, candidates.single().id)
    }

    @Test
    fun `dual-locator row is a candidate carrying both fields`() = runBlocking {
        val dao = db.songDao()
        dao.upsert(
            listOf(
                songEntity(
                    id = 5L,
                    embeddedArtPath = "/cache/art/5.jpg",
                    albumArtUri = "content://media/art/5",
                    artResolved = true,
                ),
            ),
        )

        val candidate = dao.resolvedArtForLivenessSweep().single()

        assertEquals("/cache/art/5.jpg", candidate.embeddedArtPath)
        assertEquals("content://media/art/5", candidate.albumArtUri)
    }

    @Test
    fun `rearmArtForLivenessSweep clears artResolved only for the targeted ids`() = runBlocking {
        val dao = db.songDao()
        dao.upsert(
            listOf(
                songEntity(id = 10L, embeddedArtPath = "/cache/art/10.jpg", artResolved = true),
                songEntity(id = 11L, embeddedArtPath = "/cache/art/11.jpg", artResolved = true),
            ),
        )

        dao.rearmArtForLivenessSweep(listOf(10L))

        val row10 = dao.findSongById(10L)!!
        val row11 = dao.findSongById(11L)!!
        assertEquals("targeted row is re-armed", false, row10.artResolved)
        assertEquals("untargeted sibling is untouched", true, row11.artResolved)
    }

    @Test
    fun `convergence - re-extraction to null drops the row from the next sweep (INV-3)`() = runBlocking {
        val dao = db.songDao()
        dao.upsert(
            listOf(songEntity(id = 20L, embeddedArtPath = "/cache/art/20.jpg", artResolved = true)),
        )
        assertEquals(1, dao.resolvedArtForLivenessSweep().size)

        // Simulate one full liveness-sweep convergence cycle:
        //  1. sweepDeadArt() finds the file dead and re-arms → artResolved = 0.
        //  2. resolveArt() re-extracts on the SAME sync cycle; the source is truly gone,
        //     so extraction yields null. SongDao.updateArt(id, null) is the real write
        //     path here (SongDao.kt:599) — it unconditionally sets embeddedArtPath = :path
        //     (including null) AND artResolved = 1 in one statement.
        dao.rearmArtForLivenessSweep(listOf(20L))
        dao.updateArt(20L, null)

        val candidatesAfterConvergence = dao.resolvedArtForLivenessSweep()

        assertTrue(
            "a both-null resolved row must NOT re-enter the candidate set (bounded convergence)",
            candidatesAfterConvergence.isEmpty(),
        )
    }
}
