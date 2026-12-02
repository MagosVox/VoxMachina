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
 * Round-trip proof for [SongDao.chartaProvenance] — the Charta-scoped per-track
 * pressing-provenance read (Rite of the Witnessed Pressing, Gate 1).
 *
 * Covers:
 *  - The six columns ([SongEntity.albumMedia] / [SongEntity.albumVersion] /
 *    [SongEntity.albumCatalogNumber] / [SongEntity.composer] / [SongEntity.recordLabel] /
 *    [SongEntity.albumBarcode] — the latter two added Rite of the Marked Pressing, Gate 2)
 *    map correctly onto [ChartaProvenance] when populated.
 *  - [ChartaProvenance.id] round-trips as the queried track id (the render-time
 *    guard's synchronous id-comparison depends on this — Veritas [P1] WP-I1b fixup).
 *  - Blank string values are preserved AS blank (not coerced to null by the query
 *    itself) — honest absence is the UI's job (WP-I3 renders no row when a field
 *    is null OR blank), not the DAO's; the DAO returns exactly what is persisted.
 *  - Null values are preserved as null.
 *  - A track-absent id returns null for the whole carrier (mirrors
 *    [SongDao.findSongById]'s nullable-on-absent contract).
 *
 * Same in-memory Room + Robolectric pattern as
 * [SanctumEventDaoAuguryUnlockedFlowRobolectricTest].
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class ChartaProvenanceDaoTest {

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
        // Pairs @Before's Dispatchers.setMain() — an unpaired setMain leaks the
        // UnconfinedTestDispatcher as the global Main delegate into whichever
        // test class runs next (see QueueDomainScannerTest for the full writeup).
        Dispatchers.resetMain()
    }

    private fun songEntity(
        id: Long,
        albumMedia: String? = null,
        albumVersion: String? = null,
        albumCatalogNumber: String? = null,
        composer: String? = null,
        recordLabel: String? = null,
        albumBarcode: String? = null,
        genre: String? = null,
        isrc: String? = null,
        style: String? = null,
        country: String? = null,
        producer: String? = null,
        engineer: String? = null,
        mixer: String? = null,
        releaseDate: String? = null,
    ) = SongEntity(
        id = id,
        title = "Title $id",
        artist = "Artist",
        album = "Album",
        albumId = 1L,
        durationMs = 1000L,
        uri = "content://song/$id",
        albumArtUri = null,
        embeddedArtPath = null,
        artResolved = false,
        canonicalLocation = "loc/$id",
        dateAdded = 0L,
        bitDepth = null,
        sampleRate = null,
        albumMedia = albumMedia,
        albumVersion = albumVersion,
        albumCatalogNumber = albumCatalogNumber,
        composer = composer,
        recordLabel = recordLabel,
        albumBarcode = albumBarcode,
        genre = genre,
        isrc = isrc,
        style = style,
        country = country,
        producer = producer,
        engineer = engineer,
        mixer = mixer,
        releaseDate = releaseDate,
    )

    @Test
    fun `chartaProvenance maps all six populated columns correctly`() = runBlocking {
        val dao = db.songDao()
        dao.upsert(
            listOf(
                songEntity(
                    id = 1L,
                    albumMedia = "SACD",
                    albumVersion = "Remastered 2011",
                    albumCatalogNumber = "CAT-001",
                    composer = "Gustav Mahler",
                    recordLabel = "Deutsche Grammophon",
                    albumBarcode = "0028947793281",
                ),
            ),
        )

        val result = dao.chartaProvenance(1L)

        assertEquals(
            "chartaProvenance must map all six SongEntity columns onto ChartaProvenance verbatim",
            ChartaProvenance(
                id = 1L,
                albumMedia = "SACD",
                albumVersion = "Remastered 2011",
                albumCatalogNumber = "CAT-001",
                composer = "Gustav Mahler",
                recordLabel = "Deutsche Grammophon",
                albumBarcode = "0028947793281",
            ),
            result,
        )
        assertEquals(
            "ChartaProvenance.id must equal the queried track id (render-time guard depends on this)",
            1L,
            result?.id,
        )
    }

    @Test
    fun `chartaProvenance preserves null fields as null`() = runBlocking {
        val dao = db.songDao()
        dao.upsert(listOf(songEntity(id = 2L)))

        val result = dao.chartaProvenance(2L)

        assertEquals(
            "All six fields absent at extraction must round-trip as null (honest absence)",
            ChartaProvenance(
                id = 2L,
                albumMedia = null,
                albumVersion = null,
                albumCatalogNumber = null,
                composer = null,
                recordLabel = null,
                albumBarcode = null,
            ),
            result,
        )
        assertEquals(
            "ChartaProvenance.id must equal the queried track id (render-time guard depends on this)",
            2L,
            result?.id,
        )
    }

    @Test
    fun `chartaProvenance preserves blank fields verbatim — pruning is the UI's job`() = runBlocking {
        val dao = db.songDao()
        dao.upsert(
            listOf(
                songEntity(
                    id = 3L,
                    albumMedia = "   ",
                    albumVersion = "",
                    albumCatalogNumber = "CAT-777",
                    composer = null,
                    recordLabel = "",
                    albumBarcode = "   ",
                ),
            ),
        )

        val result = dao.chartaProvenance(3L)

        assertEquals(
            "The DAO returns exactly what is persisted, blank strings included — the Charta " +
                "composable (not the query) is responsible for pruning null/blank rows (WP-I3, MP-I4)",
            ChartaProvenance(
                id = 3L,
                albumMedia = "   ",
                albumVersion = "",
                albumCatalogNumber = "CAT-777",
                composer = null,
                recordLabel = "",
                albumBarcode = "   ",
            ),
            result,
        )
        assertEquals(
            "ChartaProvenance.id must equal the queried track id (render-time guard depends on this)",
            3L,
            result?.id,
        )
    }

    /**
     * Rite of the Shown Ledger — Gate C-G1. Round-trip proof for the eight new columns
     * (genre/isrc/style/country/producer/engineer/mixer/releaseDate) — same positional
     * SELECT→constructor binding guard as the original six-column test above, extended
     * to the widened per-track projection. **Includes `isrc`** — unlike the album-level
     * sibling projection, ISRC IS carried here (per-recording, per-track — the correct
     * granularity for it, Regent ruling 2026-08-09).
     */
    @Test
    fun `chartaProvenance maps all eight Shown Ledger columns correctly`() = runBlocking {
        val dao = db.songDao()
        dao.upsert(
            listOf(
                songEntity(
                    id = 5L,
                    genre = "Classical",
                    isrc = "DEA630500123",
                    style = "Symphony",
                    country = "Germany",
                    producer = "Rainer Maillard",
                    engineer = "Rainer Maillard",
                    mixer = "Rainer Maillard",
                    releaseDate = "2011-03-14",
                ),
            ),
        )

        val result = dao.chartaProvenance(5L)

        assertEquals(
            "chartaProvenance must map all eight Shown Ledger SongEntity columns onto " +
                "ChartaProvenance verbatim",
            ChartaProvenance(
                id = 5L,
                albumMedia = null,
                albumVersion = null,
                albumCatalogNumber = null,
                composer = null,
                recordLabel = null,
                albumBarcode = null,
                genre = "Classical",
                isrc = "DEA630500123",
                style = "Symphony",
                country = "Germany",
                producer = "Rainer Maillard",
                engineer = "Rainer Maillard",
                mixer = "Rainer Maillard",
                releaseDate = "2011-03-14",
            ),
            result,
        )
    }

    @Test
    fun `chartaProvenance returns null for an absent track id`() = runBlocking {
        val dao = db.songDao()
        dao.upsert(listOf(songEntity(id = 4L, albumMedia = "CD")))

        val result = dao.chartaProvenance(999L)

        assertNull(
            "A track-absent id must return null for the whole carrier — mirrors " +
                "findSongById's nullable-on-absent contract; the Charta carrier treats " +
                "this as 'no rows' (honest absence)",
            result,
        )
    }
}
