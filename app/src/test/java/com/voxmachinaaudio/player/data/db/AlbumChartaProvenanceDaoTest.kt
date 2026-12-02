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
 * Round-trip proof for [SongDao.albumChartaProvenance] — the Charta-scoped ALBUM-level
 * pressing-provenance read (Rite of the Album Charta — Gate A #1; Veritas fixup, Logis/
 * Scrutator [P1]).
 *
 * Covers:
 *  - The six columns ([SongEntity.albumMbid] / [SongEntity.albumMedia] /
 *    [SongEntity.albumVersion] / [SongEntity.albumCatalogNumber] / [SongEntity.recordLabel] /
 *    [SongEntity.albumBarcode]) map correctly onto [AlbumChartaProvenanceRow] — the
 *    positional SELECT→constructor binding guard (a reordered `SELECT` column list would
 *    silently bind to the wrong constructor parameter; only a per-column value assertion
 *    catches that).
 *  - **No `LIMIT`** — a multi-track album returns ONE [AlbumChartaProvenanceRow] per track
 *    sharing the `albumId`, not a single representative row.
 *  - Cross-album isolation: querying one `albumId` never returns rows from a sibling album.
 *  - Negative synthetic `albumId` (filesystem songs, P8) is queryable exactly like a positive
 *    id — the DAO itself does not special-case sign.
 *
 * Same in-memory Room + Robolectric pattern as [ChartaProvenanceDaoTest].
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class AlbumChartaProvenanceDaoTest {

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
        albumId: Long,
        albumMbid: String? = null,
        albumMedia: String? = null,
        albumVersion: String? = null,
        albumCatalogNumber: String? = null,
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
        albumId = albumId,
        durationMs = 1000L,
        uri = "content://song/$id",
        albumArtUri = null,
        embeddedArtPath = null,
        artResolved = false,
        canonicalLocation = "loc/$id",
        dateAdded = 0L,
        bitDepth = null,
        sampleRate = null,
        albumMbid = albumMbid,
        albumMedia = albumMedia,
        albumVersion = albumVersion,
        albumCatalogNumber = albumCatalogNumber,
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
    fun `albumChartaProvenance maps all six populated columns correctly for a single-track album`() = runBlocking {
        val dao = db.songDao()
        dao.upsert(
            listOf(
                songEntity(
                    id = 1L,
                    albumId = 100L,
                    albumMbid = "f4c8b8f0-1a2b-4c3d-9e8f-1234567890ab",
                    albumMedia = "SACD",
                    albumVersion = "Remastered 2011",
                    albumCatalogNumber = "CAT-001",
                    recordLabel = "Deutsche Grammophon",
                    albumBarcode = "0028947793281",
                ),
            ),
        )

        val result = dao.albumChartaProvenance(100L)

        assertEquals(
            "albumChartaProvenance must map all six SongEntity columns onto AlbumChartaProvenanceRow verbatim",
            listOf(
                AlbumChartaProvenanceRow(
                    albumMbid = "f4c8b8f0-1a2b-4c3d-9e8f-1234567890ab",
                    albumMedia = "SACD",
                    albumVersion = "Remastered 2011",
                    albumCatalogNumber = "CAT-001",
                    recordLabel = "Deutsche Grammophon",
                    albumBarcode = "0028947793281",
                ),
            ),
            result,
        )
    }

    @Test
    fun `albumChartaProvenance returns ONE row per track for a multi-track same-album query, no LIMIT truncation`() = runBlocking {
        val dao = db.songDao()
        dao.upsert(
            listOf(
                songEntity(id = 1L, albumId = 200L, albumMedia = "CD", albumBarcode = "012345678905"),
                songEntity(id = 2L, albumId = 200L, albumMedia = "CD", albumBarcode = null),
                songEntity(id = 3L, albumId = 200L, albumMedia = "Vinyl", albumBarcode = null),
            ),
        )

        val result = dao.albumChartaProvenance(200L)

        assertEquals(
            "a 3-track album must return exactly 3 rows — no LIMIT truncation to a single representative row",
            3,
            result.size,
        )
        assertEquals(2, result.count { it.albumMedia == "CD" })
        assertEquals(1, result.count { it.albumMedia == "Vinyl" })
        assertEquals(1, result.count { it.albumBarcode == "012345678905" })
    }

    @Test
    fun `albumChartaProvenance never returns rows from a sibling album`() = runBlocking {
        val dao = db.songDao()
        dao.upsert(
            listOf(
                songEntity(id = 1L, albumId = 300L, albumMedia = "CD"),
                songEntity(id = 2L, albumId = 301L, albumMedia = "Vinyl"),
            ),
        )

        val result = dao.albumChartaProvenance(300L)

        assertEquals(1, result.size)
        assertEquals("CD", result.single().albumMedia)
        assertTrue(
            "querying albumId 300L must never surface albumId 301L's Vinyl row",
            result.none { it.albumMedia == "Vinyl" },
        )
    }

    @Test
    fun `albumChartaProvenance preserves null fields as null`() = runBlocking {
        val dao = db.songDao()
        dao.upsert(listOf(songEntity(id = 1L, albumId = 400L)))

        val result = dao.albumChartaProvenance(400L)

        assertEquals(
            listOf(
                AlbumChartaProvenanceRow(
                    albumMbid = null,
                    albumMedia = null,
                    albumVersion = null,
                    albumCatalogNumber = null,
                    recordLabel = null,
                    albumBarcode = null,
                ),
            ),
            result,
        )
    }

    @Test
    fun `albumChartaProvenance is queryable by a negative synthetic albumId exactly like a positive one`() = runBlocking {
        val dao = db.songDao()
        dao.upsert(
            listOf(
                songEntity(id = 1L, albumId = -7L, albumMedia = "CD", albumBarcode = "012345678905"),
            ),
        )

        val result = dao.albumChartaProvenance(-7L)

        assertEquals(
            "P8: a negative synthetic albumId (filesystem songs) must be queryable exactly " +
                "like a positive id — the DAO does not special-case sign",
            listOf(
                AlbumChartaProvenanceRow(
                    albumMbid = null,
                    albumMedia = "CD",
                    albumVersion = null,
                    albumCatalogNumber = null,
                    recordLabel = null,
                    albumBarcode = "012345678905",
                ),
            ),
            result,
        )
    }

    /**
     * Rite of the Shown Ledger — Gate C-G1. Round-trip proof for the seven new columns
     * (genre/style/country/producer/engineer/mixer/releaseDate) — the same positional
     * SELECT→constructor binding guard as the original six columns' own test above,
     * extended to the widened projection. **No `isrc` column** — SongEntity.isrc is
     * populated on this row but the projection's SELECT list never names it, so it
     * cannot round-trip onto [AlbumChartaProvenanceRow] (the type itself has no isrc
     * slot — see that data class's KDoc, Regent ruling 2026-08-09).
     */
    @Test
    fun `albumChartaProvenance maps all seven Shown Ledger columns correctly, isrc absent`() = runBlocking {
        val dao = db.songDao()
        dao.upsert(
            listOf(
                songEntity(
                    id = 1L,
                    albumId = 600L,
                    genre = "Progressive Rock",
                    isrc = "GBAYE7500001", // populated on the entity — proves it does NOT leak into the row
                    style = "Symphonic Rock",
                    country = "UK",
                    producer = "Bob Ezrin",
                    engineer = "James Guthrie",
                    mixer = "James Guthrie",
                    releaseDate = "1975-09-12",
                ),
            ),
        )

        val result = dao.albumChartaProvenance(600L)

        assertEquals(
            "albumChartaProvenance must map all seven Shown Ledger SongEntity columns onto " +
                "AlbumChartaProvenanceRow verbatim, with no isrc field to leak onto",
            listOf(
                AlbumChartaProvenanceRow(
                    albumMbid = null,
                    albumMedia = null,
                    albumVersion = null,
                    albumCatalogNumber = null,
                    recordLabel = null,
                    albumBarcode = null,
                    genre = "Progressive Rock",
                    style = "Symphonic Rock",
                    country = "UK",
                    producer = "Bob Ezrin",
                    engineer = "James Guthrie",
                    mixer = "James Guthrie",
                    releaseDate = "1975-09-12",
                ),
            ),
            result,
        )
    }

    @Test
    fun `albumChartaProvenance returns an empty list for an albumId with no tracks`() = runBlocking {
        val dao = db.songDao()
        dao.upsert(listOf(songEntity(id = 1L, albumId = 500L, albumMedia = "CD")))

        val result = dao.albumChartaProvenance(999_999L)

        assertTrue(
            "an albumId matching no tracks must return an empty list (honest absence — the " +
                "assembly layer's reducer turns this into an all-null carrier, not the DAO)",
            result.isEmpty(),
        )
    }
}
