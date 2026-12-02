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
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Round-trip proof for the three played-neighborhood queries added to
 * [SongDao] — Rite of the Unbidden Level, Gate 3 ("The Long Tail").
 * `memory/proposed/campaign_rite_of_the_unbidden_level.md` §6.2, §13 G3
 * cascade tier 1.
 *
 * Same in-memory Room + Robolectric pattern as [ChartaProvenanceDaoTest].
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class SongDaoNeighborQueriesTest {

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
        albumId: Long = 1L,
        artist: String = "An Artist",
        canonicalLocation: String = "loc/$id",
    ) = SongEntity(
        id = id,
        title = "Title $id",
        artist = artist,
        album = "Album",
        albumId = albumId,
        durationMs = 1000L,
        uri = "content://song/$id",
        // Distinct per row — `(canonicalLocation, fileName)` carries a UNIQUE
        // index (SongEntity), so folder-sibling fixtures sharing one
        // canonicalLocation must NOT also share the fileName default (would
        // collide and silently drop rows via upsert's REPLACE semantics).
        fileName = "file_$id.flac",
        albumArtUri = null,
        embeddedArtPath = null,
        artResolved = false,
        canonicalLocation = canonicalLocation,
        dateAdded = 0L,
        bitDepth = null,
        sampleRate = null,
    )

    @Test
    fun `songIdsByAlbum returns every song sharing the album`() = runBlocking {
        db.songDao().upsert(
            listOf(
                songEntity(id = 1L, albumId = 10L),
                songEntity(id = 2L, albumId = 10L),
                songEntity(id = 3L, albumId = 20L),
            ),
        )

        val result = db.songDao().songIdsByAlbum(10L)

        assertEquals(setOf(1L, 2L), result.toSet())
    }

    /** Mirrors [com.voxmachinaaudio.player.data.MusicRepository.foldKey]
     *  exactly (`trim().lowercase(Locale.ROOT)`) — the caller's contract for
     *  [SongDao.songIdsByNormalizedArtist] (Juris [P1] fixup: house
     *  identity-folding parity, not `COLLATE NOCASE`). */
    private fun foldKey(s: String): String = s.trim().lowercase(java.util.Locale.ROOT)

    @Test
    fun `songIdsByNormalizedArtist matches case-insensitively`() = runBlocking {
        db.songDao().upsert(
            listOf(
                songEntity(id = 1L, artist = "Gustavo Cerati"),
                songEntity(id = 2L, artist = "gustavo cerati"),
                songEntity(id = 3L, artist = "Someone Else"),
            ),
        )

        val result = db.songDao().songIdsByNormalizedArtist(foldKey("GUSTAVO CERATI"))

        assertEquals(setOf(1L, 2L), result.toSet())
    }

    @Test
    fun `songIdsByNormalizedArtist matches across leading and trailing whitespace (house fold-key parity)`() = runBlocking {
        // The house's single fold-key derivation (MusicRepository.foldKey)
        // trims as well as lower-cases — a query using bare COLLATE NOCASE
        // (no trim) would MISS this pair; songIdsByNormalizedArtist must not.
        db.songDao().upsert(
            listOf(
                songEntity(id = 1L, artist = " Madonna"),
                songEntity(id = 2L, artist = "Madonna "),
            ),
        )

        val result = db.songDao().songIdsByNormalizedArtist(foldKey("Madonna"))

        assertEquals(setOf(1L, 2L), result.toSet())
    }

    @Test
    fun `songIdsByCanonicalLocation returns folder siblings`() = runBlocking {
        db.songDao().upsert(
            listOf(
                songEntity(id = 1L, canonicalLocation = "music/bocanada"),
                songEntity(id = 2L, canonicalLocation = "music/bocanada"),
                songEntity(id = 3L, canonicalLocation = "music/other"),
            ),
        )

        val result = db.songDao().songIdsByCanonicalLocation("music/bocanada")

        assertEquals(setOf(1L, 2L), result.toSet())
    }

    @Test
    fun `neighbor queries return empty for a non-matching key`() = runBlocking {
        db.songDao().upsert(listOf(songEntity(id = 1L, albumId = 10L)))

        assertEquals(emptyList<Long>(), db.songDao().songIdsByAlbum(999L))
        assertEquals(emptyList<Long>(), db.songDao().songIdsByNormalizedArtist(foldKey("Nobody")))
        assertEquals(emptyList<Long>(), db.songDao().songIdsByCanonicalLocation("nowhere"))
    }
}
