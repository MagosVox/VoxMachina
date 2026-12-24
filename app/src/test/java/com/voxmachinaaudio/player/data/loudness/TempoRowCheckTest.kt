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

package com.voxmachinaaudio.player.data.loudness

import com.voxmachinaaudio.player.data.db.SongEntity
import com.voxmachinaaudio.player.data.dedup.computeFingerprint
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Whether a stored row's beats still describe a song's audio, against rows stamped by the real fingerprint. */
class TempoRowCheckTest {

    private val song = SongEntity(
        id = 1L, title = "Title | with a bar", artist = "Artist", album = "Album", albumId = 1L, durationMs = 180_000L,
        uri = "content://song/1", albumArtUri = null, embeddedArtPath = null, artResolved = false,
        canonicalLocation = "loc/1", dateAdded = 0L, bitDepth = 16, sampleRate = 44_100, mimeType = "audio/flac",
    )

    private val row = LoudnessMeasurementEntity(
        songId = 1L, fingerprint = computeFingerprint(song), bitDepth = 16, sampleRate = 44_100, mimeType = "audio/flac",
        fileSize = 10L, integratedLufs = -14.0, truePeakDbtp = -1.0, measuredAtMs = 1L,
        provenance = LoudnessProvenance.SCANNED,
    )

    /**
     * TA1: the row against its own song, then the song with another title and artist and with a length in the same
     *   30 ms bucket; then with another bucket, bit depth, sample rate and MIME type.
     * TA2: editing tags keeps a track's beats; replacing its audio drops them.
     * TA3: local contract: duration bucket, depth, rate and MIME; never title or artist.
     */
    @Test
    fun `a tag edit still matches and different audio does not`() {
        for (same in listOf(song, song.copy(title = "Other", artist = "Else"), song.copy(durationMs = 180_029L))) {
            assertTrue("$same", row.describesAudioOf(same))
        }
        for (other in listOf(
            song.copy(durationMs = 180_030L),
            song.copy(durationMs = 179_999L),
            song.copy(bitDepth = 24),
            song.copy(sampleRate = 48_000),
            song.copy(mimeType = "audio/wav"),
        )) assertFalse("$other", row.describesAudioOf(other))
    }
}
