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

package com.voxmachinaaudio.player.data

import com.voxmachinaaudio.player.common.CodecClass
import com.voxmachinaaudio.player.common.classifyMime
import com.voxmachinaaudio.player.data.db.SongEntity
import com.voxmachinaaudio.player.data.db.toSong
import com.voxmachinaaudio.player.ui.components.LossyLossless
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The reading half of the Rite of the Kept Witness — G1: the Lossless filter
 * ([classifyLossyLossless]) and the fidelity stamp ([AlbumFidelityClassifier]) both read
 * [Song.codecClass], which the `toSong` mappers derive from the MIME and the stored codec, and
 * the mappers give a LOSSY row no depth.
 *  - ALAC `.m4a`: Lossless, and with its stored 16-bit depth a STANDARD_LOSSLESS stamp; with no
 *    depth, no stamp (unwitnessed, never "AAC").
 *  - AAC `.m4a` carrying a fake MediaStore depth: Lossy, depth null, the Lossy("audio/mp4") stamp.
 *  - μ-law WAV: Lossy. PCM WAV (no codec): Uncompressed, as at base.
 *  - A Song built outside the mappers defaults its class to `classifyMime` (base).
 *  - The stamp's classifier still imports only `common`.
 *
 * TA1: each class / stamp. TA2: the filter or stamp reading MIME alone would file ALAC as Lossy
 * and stamp AAC with a 16-bit Lossless value. TA3: exact tiers and values.
 */
class KeptWitnessClassificationTest {

    private fun entity(mimeType: String, codec: String?, bitDepth: Int?) = SongEntity(
        id = 1L,
        title = "T",
        artist = "A",
        album = "Al",
        albumId = 1L,
        durationMs = 180_000L,
        uri = "content://media/external/audio/media/1",
        albumArtUri = null,
        embeddedArtPath = null,
        artResolved = true,
        canonicalLocation = "/music",
        fileName = "t",
        dateAdded = 0L,
        bitDepth = bitDepth,
        sampleRate = 44_100,
        dateModified = 1_000L,
        mimeType = mimeType,
        codec = codec,
    )

    @Test
    fun `ALAC files under Lossless and stamps STANDARD_LOSSLESS from its stored depth`() {
        val song = entity("audio/mp4", "alac", 16).toSong()
        assertEquals(CodecClass.LOSSLESS, song.codecClass)
        assertEquals(LossyLossless.LOSSLESS, classifyLossyLossless(song))
        assertEquals(
            TrackFidelity(FidelityTier.STANDARD_LOSSLESS, FidelityValue.Lossless(16, 44_100)),
            AlbumFidelityClassifier.classifyTrack(song),
        )
    }

    @Test
    fun `ALAC with no stored depth gets no stamp, never an AAC one`() {
        val song = entity("audio/mp4", "alac", null).toSong()
        assertEquals(LossyLossless.LOSSLESS, classifyLossyLossless(song))
        assertNull(AlbumFidelityClassifier.classifyTrack(song))
    }

    @Test
    fun `AAC with a fake depth files under Lossy and stamps Lossy`() {
        val song = entity("audio/mp4", "aac", 16).toSong()
        assertEquals(CodecClass.LOSSY, song.codecClass)
        assertNull("a LOSSY row carries no depth", song.bitDepth)
        assertEquals(LossyLossless.LOSSY, classifyLossyLossless(song))
        assertEquals(
            TrackFidelity(FidelityTier.LOSSY, FidelityValue.Lossy("audio/mp4")),
            AlbumFidelityClassifier.classifyTrack(song),
        )
    }

    @Test
    fun `C1 - a null-codec row of an ambiguous container keeps its depth and stamp exactly as base`() {
        for (mime in listOf("audio/mp4", "audio/ogg", "audio/x-ms-wma")) {
            val song = entity(mime, null, 16).toSong()
            assertEquals(mime, 16, song.bitDepth)
            assertEquals(
                mime,
                TrackFidelity(FidelityTier.STANDARD_LOSSLESS, FidelityValue.Lossless(16, 44_100)),
                AlbumFidelityClassifier.classifyTrack(song),
            )
        }
    }

    @Test
    fun `C1 - a null-codec row lossy by MIME alone loses its depth, a witnessed lossy codec too`() {
        for (mime in listOf("audio/mpeg", "audio/aac", "audio/opus", "audio/vorbis")) {
            val song = entity(mime, null, 16).toSong()
            assertNull(mime, song.bitDepth)
            assertEquals(mime, FidelityTier.LOSSY, AlbumFidelityClassifier.classifyTrack(song)?.tier)
        }
        assertNull("vorbis witnessed in an Ogg", entity("audio/ogg", "vorbis", 16).toSong().bitDepth)
        assertNull("WMA lossy witnessed", entity("audio/x-ms-wma", "wmav2", 16).toSong().bitDepth)
        assertEquals("a lossless codec keeps it", 16, entity("audio/x-ms-wma", "wmalossless", 16).toSong().bitDepth)
    }

    @Test
    fun `G2 - an Ogg-FLAC row with codec flac files under Lossless and keeps its depth`() {
        val song = entity("audio/ogg", "flac", 24).toSong()
        assertEquals(CodecClass.LOSSLESS, song.codecClass)
        assertEquals(24, song.bitDepth)
        assertEquals(LossyLossless.LOSSLESS, classifyLossyLossless(song))
        assertEquals(
            TrackFidelity(FidelityTier.STANDARD_LOSSLESS, FidelityValue.Lossless(24, 44_100)),
            AlbumFidelityClassifier.classifyTrack(song),
        )
    }

    @Test
    fun `mu-law WAV is Lossy and PCM WAV stays as at base`() {
        val mulaw = entity("audio/wav", "pcm_mulaw", 8).toSong()
        assertEquals(CodecClass.LOSSY, mulaw.codecClass)
        assertEquals(LossyLossless.LOSSY, classifyLossyLossless(mulaw))
        val pcm = entity("audio/wav", null, 16).toSong()
        assertEquals(classifyMime("audio/wav", false), pcm.codecClass)
        assertEquals(CodecClass.UNCOMPRESSED, pcm.codecClass)
        assertEquals(16, pcm.bitDepth)
        assertEquals(LossyLossless.LOSSLESS, classifyLossyLossless(pcm))
    }

    @Test
    fun `a Song built outside the mappers defaults its class to the MIME verdict`() {
        for ((mime, dsd) in listOf("audio/mp4" to false, "audio/flac" to false, "audio/mpeg" to false, "audio/dsf" to true)) {
            val song = Song(
                id = 1L, title = "T", artist = "A", album = "Al", albumId = 1L, durationMs = 1L,
                uri = "u", albumArtUri = null, folderPath = "/", dateAdded = 0L, mimeType = mime, isDsd = dsd,
            )
            assertEquals(mime, classifyMime(mime, dsd), song.codecClass)
        }
    }

    @Test
    fun `the stamp classifier imports only the common layer`() {
        val rel = "app/src/main/java/com/voxmachinaaudio/player/data/AlbumFidelityClassifier.kt"
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        var source: String? = null
        while (dir != null && source == null) {
            source = listOf(File(dir, rel), File(dir, rel.removePrefix("app/"))).firstOrNull { it.exists() }?.readText()
            dir = dir.parentFile
        }
        val imports = source!!.lines().filter { it.startsWith("import ") }
        assertTrue(imports.isNotEmpty())
        for (line in imports) {
            assertTrue(line, line.startsWith("import com.voxmachinaaudio.player.common."))
        }
    }
}
