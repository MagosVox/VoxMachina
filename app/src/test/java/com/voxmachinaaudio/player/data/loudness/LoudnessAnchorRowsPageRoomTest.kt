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

import androidx.room.Room
import com.voxmachinaaudio.player.data.db.AppDatabase
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** The paged read of the rows' anchor columns, against a real in-memory Room database. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class LoudnessAnchorRowsPageRoomTest {

    private lateinit var db: AppDatabase

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
            .allowMainThreadQueries().build()
    }

    @After
    fun tearDown() = db.close()

    private fun row(id: Long) = LoudnessMeasurementEntity(
        songId = id,
        fingerprint = "title$id|artist|${id * 1_000}",
        bitDepth = 16 + (id % 2).toInt() * 8,
        sampleRate = 44_100 + id.toInt(),
        mimeType = if (id % 2 == 0L) "audio/flac" else "audio/wav",
        fileSize = 1_000_000L + id,
        integratedLufs = -18.0,
        truePeakDbtp = -1.0,
        measuredAtMs = id,
        provenance = LoudnessProvenance.SCANNED,
    )

    /**
     * TA1: seven rows inserted out of order, read in pages of three from the start and after each page's last id; asserts
     *   pages of 3, 3, 1 and then none, ids ascending, and in every row the six columns equal to the whole row's; and
     *   that `allAnchorRows` returns the same seven.
     * TA2: a library rebuild re-finds every stored measurement, however many there are.
     * TA3: local contract: keyset paging on songId; the projection carries the six anchor columns unchanged.
     */
    @Test
    fun `the anchor page walks every row once with its six columns`() = runBlocking {
        val dao = db.loudnessMeasurementDao()
        for (id in listOf(5L, 2L, 9L, 1L, 30L, 4L, 7L)) dao.upsert(row(id))

        val pages = ArrayList<List<AnchorCandidateRow>>()
        var after = 0L
        while (true) {
            val page = dao.anchorRowsPage(after, 3)
            if (page.isEmpty()) break
            pages.add(page)
            after = page.last().songId
        }
        assertEquals(listOf(3, 3, 1), pages.map { it.size })
        val rows = pages.flatten()
        assertEquals(listOf(1L, 2L, 4L, 5L, 7L, 9L, 30L), rows.map { it.songId })
        val whole = dao.allRowsForExport().associateBy { it.songId }
        for (r in rows) {
            val w = whole.getValue(r.songId)
            assertEquals(
                AnchorCandidateRow(w.songId, w.fingerprint, w.bitDepth, w.sampleRate, w.mimeType, w.fileSize),
                r,
            )
        }
        assertEquals(rows, dao.allAnchorRows())
    }
}
