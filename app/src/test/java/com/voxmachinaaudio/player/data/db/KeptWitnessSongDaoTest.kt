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
import com.voxmachinaaudio.player.common.CodecClass
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * The SQL half of the Rite of the Kept Witness — G1, against the real Room queries on an in-memory
 * v42 database:
 *  - [SongDao.tagEnrichmentCandidates]: `codec IS NULL` sits inside the group AND-ed with the
 *    sentinel. A sentinel-matched row with no codec (an MP3: no reader sets one) is NOT a
 *    candidate; a reset row is; once written, a row whose reader knows no codec is not read again
 *    (no loop). The projection carries the stored codec (the cascade's fallback).
 *  - [SongDao.batchUpdateTagEnrichment] writes the codec.
 *  - [SongDao.countLossless] equals [codecClassOf] over the same rows (LOSSLESS + UNCOMPRESSED).
 *  - [SongDao.allSongs] / [SongDao.availableSongs] project the codec, so `toSong` classifies by it.
 *  - [SongDao.allMediaStoreIdsWithModified] carries the stored codec (the F4 carry-over's source).
 *
 * TA1: each SQL edit's observable behaviour. TA2: the IS NULL arm outside the sentinel group would
 * re-read every MP3/FLAC row on every sync; a codec not projected would classify every ALAC row as
 * AAC; a drifted Sanctum count would disagree with the filter. TA3: exact ids, counts and classes.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class KeptWitnessSongDaoTest {

    private lateinit var db: AppDatabase
    private lateinit var dao: SongDao

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        dao = db.songDao()
    }

    @After
    fun tearDown() {
        if (::db.isInitialized) db.close()
    }

    /** A row with every Patient Witness tag axis filled, so only the sentinel and codec arms decide. */
    private fun row(
        id: Long,
        mimeType: String?,
        codec: String? = null,
        lastEnrichedDateModified: Long? = 1_000L,
        compressionType: String? = null,
        bitDepth: Int? = 16,
        sourceType: Int = SongEntity.SOURCE_MEDIASTORE,
    ) = SongEntity(
        id = id,
        title = "Track $id",
        artist = "Artist",
        album = "Album",
        albumId = 1L,
        durationMs = 180_000L,
        uri = "content://media/external/audio/media/$id",
        albumArtUri = null,
        embeddedArtPath = null,
        artResolved = true,
        canonicalLocation = "/music",
        fileName = "track$id",
        dateAdded = 0L,
        bitDepth = bitDepth,
        sampleRate = 44_100,
        dateModified = 1_000L,
        mimeType = mimeType,
        sourceType = sourceType,
        albumArtist = "Album Artist",
        lastEnrichedDateModified = lastEnrichedDateModified,
        compressionType = compressionType,
        genre = "g", composer = "c", compilation = false, bpm = 120, initialKey = "8A",
        albumMbid = "mb", albumMedia = "CD", albumVersion = "v", albumCatalogNumber = "cat",
        albumBarcode = "bar", recordLabel = "lab", isrc = "isrc",
        releaseDate = "2001", style = "s", country = "UK", producer = "p", engineer = "e", mixer = "m",
        codec = codec,
    )

    @Test
    fun `a sentinel-matched row with a null codec is not a candidate`() = runBlocking {
        dao.upsert(listOf(row(1L, "audio/mpeg", codec = null, lastEnrichedDateModified = 1_000L)))
        assertTrue(dao.tagEnrichmentCandidates().isEmpty())
    }

    @Test
    fun `a reset row is a candidate through the codec arm and carries its stored codec`() = runBlocking {
        dao.upsert(
            listOf(
                row(1L, "audio/mpeg", codec = null, lastEnrichedDateModified = null),
                row(2L, "audio/x-ms-wma", codec = "wmalossless", lastEnrichedDateModified = null),
            ),
        )
        val candidates = dao.tagEnrichmentCandidates().associateBy { it.id }
        assertEquals("row 1 enters on codec IS NULL alone", setOf(1L), candidates.keys)
        assertNull(candidates.getValue(1L).codec)
    }

    @Test
    fun `a row whose reader knows no codec is read once per dateModified, never in a loop`() = runBlocking {
        dao.upsert(listOf(row(1L, "audio/mpeg", codec = null, lastEnrichedDateModified = null)))
        assertEquals(listOf(1L), dao.tagEnrichmentCandidates().map { it.id })
        dao.batchUpdateTagEnrichment(
            listOf(
                TagEnrichmentUpdate(
                    songId = 1L, albumArtist = "Album Artist", genre = "g", composer = "c",
                    compilation = false, bpm = 120, initialKey = "8A", albumMbid = "mb", albumMedia = "CD",
                    albumVersion = "v", albumCatalogNumber = "cat", albumBarcode = "bar", recordLabel = "lab",
                    isrc = "isrc", releaseDate = "2001", style = "s", country = "UK", producer = "p",
                    engineer = "e", mixer = "m", codec = null, lastEnrichedDateModified = 1_000L,
                ),
            ),
        )
        assertTrue("stamped sentinel excludes the row though its codec stays null", dao.tagEnrichmentCandidates().isEmpty())
    }

    @Test
    fun `the batch update writes the codec`() = runBlocking {
        dao.upsert(listOf(row(1L, "audio/mp4", codec = null, lastEnrichedDateModified = null)))
        dao.batchUpdateTagEnrichment(
            listOf(TagEnrichmentUpdate(1L, "Album Artist", "g", "c", false, 120, "8A", codec = "alac", lastEnrichedDateModified = 1_000L)),
        )
        val stored = dao.findSongById(1L)!!
        assertEquals("alac", stored.codec)
        assertEquals(1_000L, stored.lastEnrichedDateModified)
        assertEquals("I1: stored depth untouched by the write", 16, stored.bitDepth)
    }

    @Test
    fun `the Sanctum lossless count equals the shared derivation over a mixed library`() = runBlocking {
        val rows = listOf(
            row(1L, "audio/flac"),
            row(2L, "audio/mp4", codec = "alac"),
            row(3L, "audio/mp4", codec = "aac"),
            row(4L, "audio/mp4"),
            row(5L, "audio/wav"),
            row(6L, "audio/wav", codec = "pcm_mulaw"),
            row(7L, "audio/x-ape"),
            row(8L, "audio/aiff"),
            row(9L, "audio/mpeg"),
            row(10L, "audio/dsf"),
            row(11L, "audio/x-matroska", codec = "flac"),
            row(12L, "audio/ogg", codec = "vorbis"),
            row(13L, "audio/x-ms-wma", codec = "wmalossless"),
            row(14L, "audio/x-wavpack", compressionType = "WVDSD"),
            row(15L, "audio/x-flac"),
            row(16L, "audio/flac"),
        )
        dao.upsert(rows)
        val viaHelper = rows.count {
            codecClassOf(it.mimeType, it.codec, it.compressionType) in setOf(CodecClass.LOSSLESS, CodecClass.UNCOMPRESSED)
        }.toLong()
        // flac x2, alac, wav, ape, aiff, dsf, mka-flac, wmalossless, wvdsd, x-flac = 11
        assertEquals(11L, viaHelper)
        assertEquals(viaHelper, dao.countLossless())
        assertEquals("countDsd unchanged: DSF + WVDSD", 2L, dao.countDsd())

        // C8: the declared deltas against what the replaced SQL counted, run here verbatim.
        val oldIds = mutableSetOf<Long>()
        db.openHelper.readableDatabase.query(
            "SELECT id FROM songs WHERE mimeType LIKE 'audio/flac%' OR mimeType LIKE 'audio/wav%' " +
                "OR mimeType LIKE 'audio/x-wav%' OR mimeType LIKE 'audio/wave%' OR mimeType LIKE 'audio/alac%' " +
                "OR mimeType LIKE 'audio/x-alac%' OR LOWER(mimeType) IN ('audio/dsf','application/dsf','audio/x-dsf'," +
                "'audio/dff','application/dff','audio/x-dff','audio/x-dsd','audio/dsd') " +
                "OR mimeType LIKE 'audio/x-wavpack%' OR compressionType = 'WVDSD' " +
                "OR TRIM(compressionType) = 'DST' OR TRIM(compressionType) = 'DSD'",
        ).use { c -> while (c.moveToNext()) oldIds += c.getLong(0) }
        val newIds = rows.filter {
            codecClassOf(it.mimeType, it.codec, it.compressionType) in setOf(CodecClass.LOSSLESS, CodecClass.UNCOMPRESSED)
        }.map { it.id }.toSet()
        assertEquals("the old SQL: flac x2, wav x2, dsf, wvdsd", setOf(1L, 5L, 6L, 10L, 14L, 16L), oldIds.toSet())
        assertEquals("added: ALAC .m4a (2), APE (7), AIFF (8), FLAC-in-MKA (11), WMA Lossless (13), audio/x-flac (15)", setOf(2L, 7L, 8L, 11L, 13L, 15L), newIds - oldIds)
        assertEquals("removed: the mu-law WAV (6)", setOf(6L), oldIds - newIds)
    }

    @Test
    fun `a codec-only update writes the codec and the sentinel and leaves every tag axis as stored`() = runBlocking {
        dao.upsert(listOf(row(1L, "audio/x-ms-wma", codec = null, lastEnrichedDateModified = null)))
        dao.batchUpdateTagEnrichment(
            listOf(TagEnrichmentUpdate(1L, null, null, null, null, null, null, codec = "wmalossless", lastEnrichedDateModified = 1_000L, tagsRead = false)),
        )
        val stored = dao.findSongById(1L)!!
        assertEquals("wmalossless", stored.codec)
        assertEquals(1_000L, stored.lastEnrichedDateModified)
        assertEquals("Album Artist", stored.albumArtist)
        assertEquals("g", stored.genre)
        assertEquals("c", stored.composer)
        assertEquals(120, stored.bpm)
        assertEquals("cat", stored.albumCatalogNumber)
        assertEquals("m", stored.mixer)
    }

    @Test
    fun `the publisher queries project the codec into the class`() = runBlocking {
        dao.upsert(listOf(row(1L, "audio/mp4", codec = "alac", bitDepth = 24), row(2L, "audio/mp4", codec = null, bitDepth = 16)))
        val listed = dao.allSongs().first().associateBy { it.id }
        assertEquals("alac", listed.getValue(1L).codec)
        assertEquals(CodecClass.LOSSLESS, listed.getValue(1L).toSong().codecClass)
        assertEquals(24, listed.getValue(1L).toSong().bitDepth)
        assertEquals(CodecClass.LOSSY, listed.getValue(2L).toSong().codecClass)
        assertEquals("C1: a null-codec audio/mp4 row keeps its depth as at base", 16, listed.getValue(2L).toSong().bitDepth)
        val available = dao.availableSongs().first().associateBy { it.id }
        assertEquals("alac", available.getValue(1L).codec)
        assertEquals(CodecClass.LOSSLESS, available.getValue(1L).toSong().codecClass)
    }

    @Test
    fun `the MediaStore staleness read carries the stored codec`() = runBlocking {
        dao.upsert(
            listOf(
                row(1L, "audio/mp4", codec = "alac"),
                row(2L, "audio/flac", sourceType = SongEntity.SOURCE_FILESYSTEM, codec = "flac"),
            ),
        )
        val ms = dao.allMediaStoreIdsWithModified()
        assertEquals(listOf(SongDao.IdModified(1L, 1_000L, "alac", fileName = "track1", mimeType = "audio/mp4")), ms)
        val fs = dao.allFilesystemIdsWithModified()
        assertEquals(listOf(2L), fs.map { it.id })
        assertFalse("the filesystem sibling does not read the codec", fs.any { it.codec != null })
    }
}
