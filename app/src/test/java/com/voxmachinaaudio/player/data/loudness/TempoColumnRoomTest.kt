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

import com.voxmachinaaudio.player.audio.assay.TempoGrid
import androidx.room.Room
import com.voxmachinaaudio.player.data.db.AppDatabase
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** The tempo column written through Room and read back. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class TempoColumnRoomTest {

    private lateinit var db: AppDatabase

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
            .allowMainThreadQueries().build()
    }

    @After
    fun tearDown() = db.close()

    private fun row(id: Long, tempo: TempoGrid?) = LoudnessMeasurementEntity(
        songId = id, fingerprint = "t|a|$id", bitDepth = 16, sampleRate = 44_100, mimeType = "audio/flac",
        fileSize = 10L, integratedLufs = -14.0, truePeakDbtp = -1.0, measuredAtMs = 1L,
        provenance = LoudnessProvenance.SCANNED, tempoGrid = tempo,
    )

    /**
     * TA1: rows with no grid, "no beat" and a grid with a beat, upserted and read back; the stored SQLite type and
     *   length of each.
     * TA2: what a scan found, "nothing" and "not yet tried" all survive a restart as what they were.
     * TA3: local contract: one nullable BLOB holding the grid's encoding, read back through the converter.
     */
    @Test
    fun `null, no beat and a beat come back as written`() = runBlocking {
        val written = listOf(null, noTempo, foundTempo)
        written.forEachIndexed { i, tempo -> db.loudnessMeasurementDao().upsert(row(i + 1L, tempo)) }
        val read = written.indices.map { db.loudnessMeasurementDao().findBySongId(it + 1L)!! }
        assertNull(read[0].tempoGrid)
        for (i in 1..2) {
            assertEquals(written[i], read[i].tempoGrid)
            assertEquals(row(i + 1L, written[i]), read[i])
        }
        db.openHelper.readableDatabase.query(
            "SELECT typeof(tempoGrid), length(tempoGrid) FROM loudness_measurements ORDER BY songId",
        ).use { c ->
            val stored = buildList { while (c.moveToNext()) add(c.getString(0) to if (c.isNull(1)) null else c.getInt(1)) }
            assertEquals(listOf("null" to null, "blob" to 24, "blob" to 24), stored)
        }
    }
}
