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

import com.voxmachinaaudio.player.data.Song
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Three-way parity guard for the three [toSong] mapper variants.
 *
 * Asserts that [SongEntity.toSong], [SongListRow.toSong], and [SongDao.RootKeyedRow.toSong]
 * all produce a structurally equal [Song] when fed equivalent column inputs.
 *
 * **Why this test exists (Fix 5 — Juris [P2]):** there are three `toSong()` sites:
 *  1. [SongEntity.toSong] — general-purpose non-UI consumers.
 *  2. [SongListRow.toSong] — the reactive UI publisher path (Lean Window).
 *  3. [SongDao.RootKeyedRow.toSong] — Gate C hide-filter path (Rite of the Witnessed Mount).
 *
 * All three are doctrinal twins: same `embeddedArtPath ?: albumArtUri` priority, same
 * `canonicalLocation → folderPath` passthrough, same DSD dual-arm derivation
 * (`mimeType in DSD_MIME_TYPES || compressionType?.trimEnd() in DSD_COMPRESSION_TYPES`).
 * Any future widening of one site that doesn't update the others is a regression.
 *
 * **Detection contract:** if a future edit widens [SongListRow.toSong] or [SongEntity.toSong]
 * with a new field derivation without applying the same change to [SongDao.RootKeyedRow.toSong],
 * this test will fail on the field that differs. The three-way assertion covers all fields
 * carried by [Song]; [SongDao.RootKeyedRow] adds `treeAuthority`/`parentDocId` which are NOT
 * on [Song] and are tested by [HideFilterDispatchTest] separately.
 *
 * **Coverage complement:** [SongListRowMapperParityTest] covers the two-way (SongEntity ↔
 * SongListRow) parity with six input fixtures. This test extends to the three-way (+ RootKeyedRow)
 * parity using a representative fixture set. Fixture overlap is intentional — the three-way
 * assertion is strictly stronger than the two-way.
 *
 * Rite of the Witnessed Mount — Fix 5 (parity guard).
 */
class ToSongParityTest {

    // Representative column set covering the load-bearing derivation seams.
    private data class SharedInputs(
        val id: Long = 1L,
        val title: String = "Track Title",
        val artist: String = "Artist",
        val album: String = "Album",
        val albumId: Long = 10L,
        val durationMs: Long = 300_000L,
        val uri: String = "content://com.android.externalstorage.documents/document/ROOT%2FAlbum%2Ftrack.flac",
        val albumArtUri: String? = null,
        val embeddedArtPath: String? = null,
        val canonicalLocation: String = "com.android.externalstorage.documents/tree/ROOT/Album",
        val dateAdded: Long = 1_000L,
        val bitDepth: Int? = 24,
        val sampleRate: Int? = 96_000,
        val dateModified: Long = 2_000L,
        val mimeType: String? = "audio/flac",
        val trackNumber: Int? = 3,
        val discNumber: Int? = 1,
        val albumArtist: String? = "Album Artist",
        val lastEnrichedDateModified: Long? = 2_000L,
        val mbid: String? = "mbid-test-123",
        val fileName: String = "track.flac",
        val fileSize: Long? = 55_000L,
        val releaseYear: Int? = 2024,
        val compressionType: String? = null,
        val containerFormat: String? = "flac",
        // Rite of the Kept Witness — G1. The stored codec the three mappers classify by.
        val codec: String? = null,
        // RootKeyedRow-specific fields — NOT on Song; used only for Gate C dispatch.
        val treeAuthority: String? = "com.android.externalstorage.documents",
        val parentDocId: String? = "ROOT/Album",
        val sourceType: Int = SongEntity.SOURCE_MEDIASTORE,
    )

    private fun entityOf(r: SharedInputs) = SongEntity(
        id = r.id,
        title = r.title,
        artist = r.artist,
        album = r.album,
        albumId = r.albumId,
        durationMs = r.durationMs,
        uri = r.uri,
        albumArtUri = r.albumArtUri,
        embeddedArtPath = r.embeddedArtPath,
        artResolved = true,
        canonicalLocation = r.canonicalLocation,
        dateAdded = r.dateAdded,
        bitDepth = r.bitDepth,
        sampleRate = r.sampleRate,
        dateModified = r.dateModified,
        mimeType = r.mimeType,
        trackNumber = r.trackNumber,
        discNumber = r.discNumber,
        albumArtist = r.albumArtist,
        lastEnrichedDateModified = r.lastEnrichedDateModified,
        mbid = r.mbid,
        fileName = r.fileName,
        fileSize = r.fileSize,
        releaseYear = r.releaseYear,
        compressionType = r.compressionType,
        containerFormat = r.containerFormat,
        codec = r.codec,
    )

    private fun listRowOf(r: SharedInputs) = SongListRow(
        id = r.id,
        title = r.title,
        artist = r.artist,
        album = r.album,
        albumId = r.albumId,
        durationMs = r.durationMs,
        uri = r.uri,
        albumArtUri = r.albumArtUri,
        embeddedArtPath = r.embeddedArtPath,
        canonicalLocation = r.canonicalLocation,
        dateAdded = r.dateAdded,
        bitDepth = r.bitDepth,
        sampleRate = r.sampleRate,
        dateModified = r.dateModified,
        mimeType = r.mimeType,
        trackNumber = r.trackNumber,
        discNumber = r.discNumber,
        albumArtist = r.albumArtist,
        lastEnrichedDateModified = r.lastEnrichedDateModified,
        mbid = r.mbid,
        fileName = r.fileName,
        fileSize = r.fileSize,
        releaseYear = r.releaseYear,
        compressionType = r.compressionType,
        containerFormat = r.containerFormat,
        codec = r.codec,
    )

    private fun rootKeyedRowOf(r: SharedInputs) = SongDao.RootKeyedRow(
        id = r.id,
        title = r.title,
        artist = r.artist,
        album = r.album,
        albumId = r.albumId,
        durationMs = r.durationMs,
        uri = r.uri,
        albumArtUri = r.albumArtUri,
        embeddedArtPath = r.embeddedArtPath,
        canonicalLocation = r.canonicalLocation,
        dateAdded = r.dateAdded,
        bitDepth = r.bitDepth,
        sampleRate = r.sampleRate,
        dateModified = r.dateModified,
        mimeType = r.mimeType,
        trackNumber = r.trackNumber,
        discNumber = r.discNumber,
        albumArtist = r.albumArtist,
        lastEnrichedDateModified = r.lastEnrichedDateModified,
        mbid = r.mbid,
        fileName = r.fileName,
        fileSize = r.fileSize,
        releaseYear = r.releaseYear,
        compressionType = r.compressionType,
        containerFormat = r.containerFormat,
        treeAuthority = r.treeAuthority,
        parentDocId = r.parentDocId,
        sourceType = r.sourceType,
        codec = r.codec,
    )

    private fun assertTripleEqual(label: String, a: Song, b: Song, c: Song) {
        // SongEntity ↔ SongListRow
        assertSongsEqual("$label [Entity vs ListRow]", a, b)
        // SongEntity ↔ RootKeyedRow
        assertSongsEqual("$label [Entity vs RootKeyedRow]", a, c)
        // SongListRow ↔ RootKeyedRow (transitive, but explicit for clarity)
        assertSongsEqual("$label [ListRow vs RootKeyedRow]", b, c)
    }

    private fun assertSongsEqual(label: String, x: Song, y: Song) {
        assertEquals("$label: id", x.id, y.id)
        assertEquals("$label: title", x.title, y.title)
        assertEquals("$label: artist", x.artist, y.artist)
        assertEquals("$label: album", x.album, y.album)
        assertEquals("$label: albumId", x.albumId, y.albumId)
        assertEquals("$label: durationMs", x.durationMs, y.durationMs)
        assertEquals("$label: uri", x.uri, y.uri)
        assertEquals("$label: albumArtUri", x.albumArtUri, y.albumArtUri)
        assertEquals("$label: folderPath", x.folderPath, y.folderPath)
        assertEquals("$label: dateAdded", x.dateAdded, y.dateAdded)
        assertEquals("$label: bitDepth", x.bitDepth, y.bitDepth)
        assertEquals("$label: sampleRate", x.sampleRate, y.sampleRate)
        assertEquals("$label: embeddedArtPath", x.embeddedArtPath, y.embeddedArtPath)
        assertEquals("$label: mimeType", x.mimeType, y.mimeType)
        assertEquals("$label: isDsd", x.isDsd, y.isDsd)
        assertEquals("$label: compressionType", x.compressionType, y.compressionType)
        assertEquals("$label: trackNumber", x.trackNumber, y.trackNumber)
        assertEquals("$label: discNumber", x.discNumber, y.discNumber)
        assertEquals("$label: albumArtist", x.albumArtist, y.albumArtist)
        assertEquals("$label: lastEnrichedDateModified", x.lastEnrichedDateModified, y.lastEnrichedDateModified)
        assertEquals("$label: mbid", x.mbid, y.mbid)
        assertEquals("$label: fileName", x.fileName, y.fileName)
        assertEquals("$label: dateModified", x.dateModified, y.dateModified)
        assertEquals("$label: fileSize", x.fileSize, y.fileSize)
        assertEquals("$label: releaseYear", x.releaseYear, y.releaseYear)
        assertEquals("$label: containerFormat", x.containerFormat, y.containerFormat)
        assertEquals("$label: codecClass", x.codecClass, y.codecClass)
        assertEquals("$label: codec", x.codec, y.codec)
    }

    private fun assertParity(r: SharedInputs, label: String) {
        val fromEntity = entityOf(r).toSong()
        val fromListRow = listRowOf(r).toSong()
        val fromRootKeyed = rootKeyedRowOf(r).toSong()
        assertTripleEqual(label, fromEntity, fromListRow, fromRootKeyed)
    }

    // -----------------------------------------------------------------------
    // TP1 — baseline FLAC row (non-DSD)
    // -----------------------------------------------------------------------

    @Test
    fun `TP1 three-way parity — baseline FLAC row`() {
        assertParity(SharedInputs(), "TP1-FLAC")
    }

    // -----------------------------------------------------------------------
    // TP2 — DSD-MIME row — isDsd true via DSD_MIME_TYPES at all three sites
    // -----------------------------------------------------------------------

    @Test
    fun `TP2 three-way parity — DSD-MIME row isDsd true`() {
        assertParity(
            SharedInputs(mimeType = "audio/dsf", compressionType = null),
            "TP2-DSD-MIME",
        )
    }

    // -----------------------------------------------------------------------
    // TP3 — WVDSD compressionType row — isDsd true via DSD_COMPRESSION_TYPES
    // -----------------------------------------------------------------------

    @Test
    fun `TP3 three-way parity — WVDSD compressionType isDsd true`() {
        assertParity(
            SharedInputs(mimeType = "audio/x-wavpack", compressionType = "WVDSD"),
            "TP3-WVDSD",
        )
    }

    // -----------------------------------------------------------------------
    // TP4 — DST trailing-space compressionType (trimEnd matters)
    // -----------------------------------------------------------------------

    @Test
    fun `TP4 three-way parity — DST trailing-space compressionType`() {
        assertParity(
            SharedInputs(mimeType = "audio/x-dff", compressionType = "DST "),
            "TP4-DST",
        )
    }

    // -----------------------------------------------------------------------
    // TP5 — embeddedArtPath wins over albumArtUri (Elvis priority)
    // -----------------------------------------------------------------------

    @Test
    fun `TP5 three-way parity — embeddedArtPath priority over albumArtUri`() {
        assertParity(
            SharedInputs(
                embeddedArtPath = "/cache/art/cover.jpg",
                albumArtUri = "content://media/external/audio/albumart/999",
            ),
            "TP5-art-priority",
        )
    }

    // -----------------------------------------------------------------------
    // TP6 — null embeddedArtPath falls through to albumArtUri
    // -----------------------------------------------------------------------

    @Test
    fun `TP6 three-way parity — null embeddedArtPath falls through to albumArtUri`() {
        assertParity(
            SharedInputs(
                embeddedArtPath = null,
                albumArtUri = "content://media/external/audio/albumart/42",
            ),
            "TP6-art-fallthrough",
        )
    }

    // -----------------------------------------------------------------------
    // Rite of the Kept Witness — G1: the three mappers derive one class, and one depth, from
    // the stored codec.
    // -----------------------------------------------------------------------

    @Test
    fun `TP7 three-way parity — ALAC in MP4 classifies Lossless and keeps its depth`() {
        val r = SharedInputs(mimeType = "audio/mp4", codec = "alac", bitDepth = 24, fileName = "t.m4a")
        assertParity(r, "TP7-alac")
        val song = entityOf(r).toSong()
        assertEquals(com.voxmachinaaudio.player.common.CodecClass.LOSSLESS, song.codecClass)
        assertEquals(24, song.bitDepth)
        // Rite of the True Name: the stored codec rides on the Song from every mapper.
        assertEquals("alac", song.codec)
        assertEquals("alac", listRowOf(r).toSong().codec)
        assertEquals("alac", rootKeyedRowOf(r).toSong().codec)
    }

    @Test
    fun `TP8 three-way parity — AAC loses the fake depth`() {
        val r = SharedInputs(mimeType = "audio/mp4", codec = "aac", bitDepth = 16, fileName = "t.m4a")
        assertParity(r, "TP8-aac")
        val song = entityOf(r).toSong()
        assertEquals(com.voxmachinaaudio.player.common.CodecClass.LOSSY, song.codecClass)
        assertEquals(null, song.bitDepth)
    }

    @Test
    fun `TP9 three-way parity — mu-law WAV classifies Lossy and a null-codec WAV as at base`() {
        assertParity(SharedInputs(mimeType = "audio/wav", codec = "pcm_mulaw", bitDepth = null), "TP9-mulaw")
        assertParity(SharedInputs(mimeType = "audio/wav", codec = null, bitDepth = 16), "TP9-pcm")
        assertEquals(
            com.voxmachinaaudio.player.common.CodecClass.UNCOMPRESSED,
            entityOf(SharedInputs(mimeType = "audio/wav", codec = null, bitDepth = 16)).toSong().codecClass,
        )
    }
}
