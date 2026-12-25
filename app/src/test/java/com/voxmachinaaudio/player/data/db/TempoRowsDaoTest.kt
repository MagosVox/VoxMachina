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

import com.voxmachinaaudio.player.data.dedup.computeFingerprint
import com.voxmachinaaudio.player.data.loudness.LoudnessMeasurementEntity
import com.voxmachinaaudio.player.data.loudness.LoudnessProvenance
import com.voxmachinaaudio.player.data.loudness.describesAudioOfSong
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import com.voxmachinaaudio.player.audio.assay.BeatGrid
import com.voxmachinaaudio.player.audio.assay.TempoGrid

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class TempoRowsDaoTest : PagedReadTestBase() {

    private fun song(id: Long) = SongEntity(
        id = id, title = "t$id", artist = "a", album = "b", albumId = 1L, durationMs = 180_000L,
        uri = "content://song/$id", albumArtUri = null, embeddedArtPath = null, artResolved = false,
        canonicalLocation = "loc/$id", dateAdded = 0L, bitDepth = 16, sampleRate = 44_100, mimeType = "audio/flac",
    )

    private fun row(id: Long) = LoudnessMeasurementEntity(
        songId = id, fingerprint = computeFingerprint(song(id)), bitDepth = 16, sampleRate = 44_100,
        mimeType = "audio/flac", fileSize = 10L, integratedLufs = -14.0, truePeakDbtp = -1.0, measuredAtMs = 1L,
        provenance = LoudnessProvenance.SCANNED,
        tempoGrid = TempoGrid(BeatGrid(0.5, 0.125), BeatGrid(0.625, 0.25), 24.0, 12.0, List(8) { BeatGrid(0.5, 0.0) }),
    )

    /**
     * TA1: 501 songs with measurements in a real database; reads 500 of their ids and one id with no rows; asserts
     *   exactly the 500 asked songs come back.
     * TA2: the beats of a long queue are read in one go, for the songs asked and no others.
     * TA3: local contract of `tempoRows`: one row per asked song that has a measurement.
     */
    @Test
    fun `the rows of exactly the asked songs come back`() = runBlocking {
        val ids = (1L..501L).toList()
        db.songDao().upsert(ids.map(::song))
        for (id in ids) db.loudnessMeasurementDao().upsert(row(id))

        val asked = ids.take(500) + 9_999L
        val read = db.loudnessMeasurementDao().tempoRows(asked)

        assertEquals(500, read.size)
        assertEquals(ids.take(500).toSet(), read.map { it.songId }.toSet())
    }

    /**
     * TA1: four measured songs, three of which are stored with another bit depth, sample rate or length than their row
     *   was measured from; reads the rows from a real database and asserts only the unchanged song's row still
     *   describes its audio.
     * TA2: a file replaced since its scan is not matched by the old file's tempo.
     * TA3: local contract of `describesAudioOfSong`: the same comparison as for a single row.
     */
    @Test
    fun `a row whose song has changed no longer describes it`() = runBlocking {
        db.songDao().upsert(
            listOf(
                song(1L), song(2L).copy(bitDepth = 24), song(3L).copy(sampleRate = 48_000),
                song(4L).copy(durationMs = 200_000L),
            ),
        )
        for (id in 1L..4L) db.loudnessMeasurementDao().upsert(row(id))

        val rows = db.loudnessMeasurementDao().tempoRows(listOf(1L, 2L, 3L, 4L))

        assertEquals(4, rows.size)
        assertEquals(listOf(1L), rows.filter { it.describesAudioOfSong() }.map { it.songId })
    }
}
