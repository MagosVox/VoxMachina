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
 * Rite of the Lean Window — mapper-parity smoke.
 *
 * Asserts that [SongListRow.toSong] produces a structurally identical [Song] to
 * [SongEntity.toSong] when fed equal column inputs. The two mappers are doctrinal
 * twins: any divergence at the derivation seam (isDsd, embeddedArtPath priority,
 * canonicalLocation → folderPath) is a contract regression.
 *
 * Compares field-by-field (NOT via [Song.equals] / [Song.toString]) per Adnector
 * preflight: equals-based comparison would mask field-shape regressions where two
 * `Song` instances happen to compare equal under a future structural change.
 *
 * Six fixtures cover:
 *  1. DSD-MIME row — `isDsd` true via DSD_MIME_TYPES membership.
 *  2. WVDSD row — `isDsd` true via compressionType.
 *  3. DST trailing-space — `compressionType = "DST "` MUST trimEnd at both sites.
 *  4. MediaStore phantom-art — Elvis fallthrough to albumArtUri.
 *  5. Both-art-present — embeddedArtPath wins.
 *  6. Negative FLAC — `isDsd` MUST stay false.
 */
class SongListRowMapperParityTest {

    private data class RowInputs(
        val id: Long = 1L,
        val title: String = "T",
        val artist: String = "A",
        val album: String = "Alb",
        val albumId: Long = 10L,
        val durationMs: Long = 200_000L,
        val uri: String = "content://media/external/audio/media/1",
        val albumArtUri: String? = null,
        val embeddedArtPath: String? = null,
        val canonicalLocation: String = "/storage/emulated/0/Music",
        val dateAdded: Long = 1_000L,
        val bitDepth: Int? = 16,
        val sampleRate: Int? = 44_100,
        val dateModified: Long = 2_000L,
        val mimeType: String? = "audio/flac",
        val trackNumber: Int? = 1,
        val discNumber: Int? = 1,
        val albumArtist: String? = "AA",
        val lastEnrichedDateModified: Long? = null,
        val mbid: String? = null,
        val fileName: String = "1.flac",
        val fileSize: Long? = 12_345L,
        val releaseYear: Int? = 2024,
        val compressionType: String? = null,
        val containerFormat: String? = "flac",
    )

    private fun entityOf(r: RowInputs): SongEntity = SongEntity(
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
    )

    private fun rowOf(r: RowInputs): SongListRow = SongListRow(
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
    )

    private fun assertStructurallyEqual(label: String, a: Song, b: Song) {
        assertEquals("$label: id", a.id, b.id)
        assertEquals("$label: title", a.title, b.title)
        assertEquals("$label: artist", a.artist, b.artist)
        assertEquals("$label: album", a.album, b.album)
        assertEquals("$label: albumId", a.albumId, b.albumId)
        assertEquals("$label: durationMs", a.durationMs, b.durationMs)
        assertEquals("$label: uri", a.uri, b.uri)
        assertEquals("$label: albumArtUri", a.albumArtUri, b.albumArtUri)
        assertEquals("$label: folderPath", a.folderPath, b.folderPath)
        assertEquals("$label: dateAdded", a.dateAdded, b.dateAdded)
        assertEquals("$label: bitDepth", a.bitDepth, b.bitDepth)
        assertEquals("$label: sampleRate", a.sampleRate, b.sampleRate)
        assertEquals("$label: embeddedArtPath", a.embeddedArtPath, b.embeddedArtPath)
        assertEquals("$label: mimeType", a.mimeType, b.mimeType)
        assertEquals("$label: isDsd", a.isDsd, b.isDsd)
        assertEquals("$label: trackNumber", a.trackNumber, b.trackNumber)
        assertEquals("$label: discNumber", a.discNumber, b.discNumber)
        assertEquals("$label: albumArtist", a.albumArtist, b.albumArtist)
        assertEquals("$label: lastEnrichedDateModified", a.lastEnrichedDateModified, b.lastEnrichedDateModified)
        assertEquals("$label: mbid", a.mbid, b.mbid)
        assertEquals("$label: fileName", a.fileName, b.fileName)
        assertEquals("$label: dateModified", a.dateModified, b.dateModified)
        assertEquals("$label: fileSize", a.fileSize, b.fileSize)
        assertEquals("$label: releaseYear", a.releaseYear, b.releaseYear)
        assertEquals("$label: compressionType", a.compressionType, b.compressionType)
        assertEquals("$label: containerFormat", a.containerFormat, b.containerFormat)
    }

    private fun assertParity(label: String, r: RowInputs, expectedIsDsd: Boolean, expectedAlbumArtUri: String?) {
        val fromEntity = entityOf(r).toSong()
        val fromRow = rowOf(r).toSong()
        assertStructurallyEqual(label, fromEntity, fromRow)
        assertEquals("$label: isDsd expectation", expectedIsDsd, fromEntity.isDsd)
        assertEquals("$label: isDsd expectation (row)", expectedIsDsd, fromRow.isDsd)
        assertEquals("$label: albumArtUri priority", expectedAlbumArtUri, fromEntity.albumArtUri)
        assertEquals("$label: albumArtUri priority (row)", expectedAlbumArtUri, fromRow.albumArtUri)
    }

    @Test
    fun `DSD-MIME row — isDsd true via DSD_MIME_TYPES`() {
        assertParity(
            label = "DSD-MIME",
            r = RowInputs(mimeType = "audio/dsf", compressionType = null),
            expectedIsDsd = true,
            expectedAlbumArtUri = null,
        )
    }

    @Test
    fun `WVDSD row — isDsd true via compressionType`() {
        assertParity(
            label = "WVDSD",
            r = RowInputs(mimeType = "audio/x-wavpack", compressionType = "WVDSD"),
            expectedIsDsd = true,
            expectedAlbumArtUri = null,
        )
    }

    @Test
    fun `DST trailing-space compressionType — both arms recognize DST`() {
        // "DST " is the DFF/DSDIFF 4CC artifact. Both sites recognize the row as
        // DSD via TWO arms: the MIME arm (audio/x-dff IS in DSD_MIME_TYPES) AND the
        // compressionType arm (Promised Arm rite added DSD_COMPRESSION_TYPES, of
        // which "DST" is a member). The narrow-MIME-edge cohort — where SAF returns
        // a non-canonical MIME that bypasses the Annalist fallback chain — is
        // covered by fixtures 7-9 below.
        assertParity(
            label = "DST",
            r = RowInputs(mimeType = "audio/x-dff", compressionType = "DST "),
            expectedIsDsd = true,
            expectedAlbumArtUri = null,
        )
    }

    @Test
    fun `DST narrow-MIME-edge cohort — compressionType arm rescues without DSD MIME`() {
        // Models the Promised Arm defect cohort: SAF provider returned a non-canonical
        // MIME (not in DSD_MIME_TYPES, not blank, not octet-stream — so Annalist's
        // fallback at MediaAnnalist.kt:911-914 honored it as-is). compressionType is
        // correctly persisted as "DST " by DffExtractor. Before this rite, isDsd
        // returned false on this row; after this rite, the compressionType arm rescues.
        assertParity(
            label = "DST-narrow-MIME",
            r = RowInputs(mimeType = "application/unknown", compressionType = "DST "),
            expectedIsDsd = true,
            expectedAlbumArtUri = null,
        )
    }

    @Test
    fun `uncompressed DSDIFF narrow-MIME-edge cohort — compressionType arm rescues without DSD MIME`() {
        // Sibling defect class to the DST narrow-MIME-edge fixture above. Uncompressed
        // DSDIFF (raw DSD payload in DFF container) persists compressionType = "DSD "
        // (4CC default at DffContainerParser.kt:283). Errant-surfaced during Promised
        // Arm cross-check: closing only the DST sub-cohort would leave this structurally-
        // identical sub-cohort silently open. α closure via DSD_COMPRESSION_TYPES set
        // rescues both atomically.
        assertParity(
            label = "DSD-narrow-MIME",
            r = RowInputs(mimeType = "application/unknown", compressionType = "DSD "),
            expectedIsDsd = true,
            expectedAlbumArtUri = null,
        )
    }

    @Test
    fun `WVDSD narrow-MIME-edge cohort — compressionType arm rescues without DSD MIME`() {
        // Sibling to the DST and uncompressed-DSDIFF narrow-MIME-edge fixtures.
        // Tests that the WVDSD member of DSD_COMPRESSION_TYPES rescues when the MIME
        // arm misses. NOTE (Logis honesty): this fixture passes PRE-rite via the
        // existing `compressionType?.trimEnd() == "WVDSD"` arm. It does not load-bear
        // like fixtures 7 and 8. Defensive coverage — documents the contract path,
        // not a regression validator.
        assertParity(
            label = "WVDSD-narrow-MIME",
            r = RowInputs(mimeType = "application/unknown", compressionType = "WVDSD"),
            expectedIsDsd = true,
            expectedAlbumArtUri = null,
        )
    }

    @Test
    fun `MediaStore phantom-art row — Elvis fallthrough to albumArtUri`() {
        assertParity(
            label = "phantom-art",
            r = RowInputs(
                embeddedArtPath = null,
                albumArtUri = "content://media/external/audio/albumart/123",
            ),
            expectedIsDsd = false,
            expectedAlbumArtUri = "content://media/external/audio/albumart/123",
        )
    }

    @Test
    fun `both-art-present — embeddedArtPath wins`() {
        assertParity(
            label = "both-art",
            r = RowInputs(
                embeddedArtPath = "/cache/art/abc.jpg",
                albumArtUri = "content://media/external/audio/albumart/456",
            ),
            expectedIsDsd = false,
            expectedAlbumArtUri = "/cache/art/abc.jpg",
        )
    }

    @Test
    fun `negative FLAC — isDsd MUST stay false`() {
        assertParity(
            label = "negative-FLAC",
            r = RowInputs(mimeType = "audio/flac", compressionType = null),
            expectedIsDsd = false,
            expectedAlbumArtUri = null,
        )
    }
}
