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
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * TO-4 (Rite of the Trued Obverse, Gate 1) — [SongDao.batchUpdateArt] conditional
 * offset-write proof against a real (in-memory) Room database, mirroring
 * [SongDaoLivenessSweepQueryTest]'s convention.
 *
 * A row's `apicOffset`/`apicSize` must be written ONLY when its [ArtUpdate] carries
 * `writeApicLocator = true` (a positive typed find + successful bake). Every other
 * row must route through the legacy [SongDao.updateArtSync] path and retain
 * whatever locator it already had — a failed/MMR-fallback/RAF resolve must never
 * destroy a pre-existing offset (Architect P0-3).
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class SongDaoApicLocatorRetentionTest {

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
        apicOffset: Long? = null,
        apicSize: Int? = null,
    ) = SongEntity(
        id = id,
        title = "Title $id",
        artist = "Artist",
        album = "Album",
        albumId = 1L,
        durationMs = 1000L,
        uri = "content://song/$id",
        fileName = "file_$id.flac",
        albumArtUri = null,
        embeddedArtPath = null,
        artResolved = false,
        canonicalLocation = "loc/$id",
        dateAdded = 0L,
        bitDepth = null,
        sampleRate = null,
        apicOffset = apicOffset,
        apicSize = apicSize,
    )

    @Test
    fun `writeApicLocator false leaves a pre-existing apicOffset and apicSize untouched`() = runBlocking {
        val dao = db.songDao()
        dao.upsert(listOf(songEntity(id = 1L, apicOffset = 999L, apicSize = 4096)))

        // Simulates a failed/MMR-fallback resolve on a row that already carried a
        // pre-existing FS-origin locator — writeApicLocator defaults to false.
        dao.batchUpdateArt(
            listOf(
                ArtUpdate(songId = 1L, artPath = "/cache/art/1.jpg", nullifyAlbumArt = false),
            ),
        )

        val row = dao.findSongById(1L)!!
        assertEquals(
            "a writeApicLocator=false update must never touch the pre-existing apicOffset",
            999L,
            row.apicOffset,
        )
        assertEquals(
            "a writeApicLocator=false update must never touch the pre-existing apicSize",
            4096,
            row.apicSize,
        )
        // The legacy embeddedArtPath/artResolved write still applies via updateArtSync.
        assertEquals("/cache/art/1.jpg", row.embeddedArtPath)
        assertEquals(true, row.artResolved)
    }

    @Test
    fun `writeApicLocator true persists the typed-front offsets`() = runBlocking {
        val dao = db.songDao()
        dao.upsert(listOf(songEntity(id = 2L, apicOffset = null, apicSize = null)))

        dao.batchUpdateArt(
            listOf(
                ArtUpdate(
                    songId = 2L,
                    artPath = "/cache/art/2.jpg",
                    nullifyAlbumArt = false,
                    apicOffset = 12_345L,
                    apicSize = 6_789,
                    writeApicLocator = true,
                ),
            ),
        )

        val row = dao.findSongById(2L)!!
        assertEquals(
            "writeApicLocator=true must persist the typed-front apicOffset",
            12_345L,
            row.apicOffset,
        )
        assertEquals(
            "writeApicLocator=true must persist the typed-front apicSize",
            6_789,
            row.apicSize,
        )
        assertEquals("/cache/art/2.jpg", row.embeddedArtPath)
        assertEquals(true, row.artResolved)
    }

    @Test
    fun `writeApicLocator false on a row with no prior locator leaves it null`() = runBlocking {
        val dao = db.songDao()
        dao.upsert(listOf(songEntity(id = 3L, apicOffset = null, apicSize = null)))

        dao.batchUpdateArt(
            listOf(
                ArtUpdate(songId = 3L, artPath = null, nullifyAlbumArt = false),
            ),
        )

        val row = dao.findSongById(3L)!!
        assertNull("a row with no prior locator and writeApicLocator=false stays null", row.apicOffset)
        assertNull(row.apicSize)
    }
}
