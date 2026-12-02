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

import com.voxmachinaaudio.player.data.db.SongEntity
import com.voxmachinaaudio.player.data.db.toEntity
import com.voxmachinaaudio.player.data.db.toSong
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Rite of the Disclosed Envelope — G1 scan-time persistence chain test (G1-T12).
 *
 * Asserts the **non-DSD scan-time persistence chain** terminates correctly at
 * `Song.containerFormat`:
 *
 *   SongEntity.containerFormat → toSong() passthrough → Song.containerFormat
 *
 * Per the rev2 mixed-provenance doctrine, this chain does **not** continue into
 * `SourceMetadata.envelope` (which is DSD-only). The UI render seam consumes
 * `Song.containerFormat` directly via
 * `LosslessContainerOracle.envelopeFromContainerFormat` at render time —
 * separately proved at G2-T9.
 *
 * G1-T11 covered the probe-level boundary (`FidelityProbeResult.containerFormat`
 * populated, not dropped). G1-T12 covers the persistence + domain-model passthrough.
 */
class NonDsdScanTimePersistenceChainTest {

    private fun makeEntity(containerFormat: String?) = SongEntity(
        id = 1L,
        title = "T",
        artist = "A",
        album = "Al",
        albumId = 0L,
        durationMs = 0L,
        uri = "content://media/external/audio/media/1",
        albumArtUri = null,
        embeddedArtPath = null,
        artResolved = false,
        canonicalLocation = "Music/T.flac",
        dateAdded = 0L,
        bitDepth = 16,
        sampleRate = 44100,
        dateModified = 0L,
        mimeType = "audio/flac",
        containerFormat = containerFormat,
    )

    @Test
    fun `flac containerFormat propagates through toSong`() {
        val entity = makeEntity("flac")
        val song = entity.toSong()
        assertEquals("flac", song.containerFormat)
    }

    @Test
    fun `ogg containerFormat propagates through toSong`() {
        val entity = makeEntity("ogg")
        val song = entity.toSong()
        assertEquals("ogg", song.containerFormat)
    }

    @Test
    fun `mp4 canonical FFmpeg name propagates through toSong`() {
        val entity = makeEntity("mov,mp4,m4a")
        val song = entity.toSong()
        assertEquals("mov,mp4,m4a", song.containerFormat)
    }

    @Test
    fun `wv containerFormat propagates through toSong for non-DSD WavPack`() {
        // WavPack-PCM (non-DSD) is probed via FFmpeg; iformat->name is "wv".
        // WavPack-DSD short-circuits the probe entirely (DSD MIME), so its
        // containerFormat remains null on the persisted entity — the test below
        // exercises that case.
        val entity = makeEntity("wv")
        val song = entity.toSong()
        assertEquals("wv", song.containerFormat)
    }

    @Test
    fun `mp3 containerFormat propagates through toSong`() {
        val entity = makeEntity("mp3")
        val song = entity.toSong()
        assertEquals("mp3", song.containerFormat)
    }

    @Test
    fun `null containerFormat propagates through toSong as null (pre-rite or DSD row)`() {
        // Pre-rite-scanned rows + DSD rows (probe short-circuit) carry null.
        // Surface elides cleanly at the UI render seam (G2-I4 benign-degrade).
        val entity = makeEntity(null)
        val song = entity.toSong()
        assertNull(song.containerFormat)
    }

    @Test
    fun `Song toEntity round-trip preserves containerFormat`() {
        // Round-trip discipline: domain → entity → domain preserves the field.
        val original = makeEntity("flac").toSong()
        val roundtripped = original.toEntity().toSong()
        assertEquals(original.containerFormat, roundtripped.containerFormat)
    }
}
