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

import com.voxmachinaaudio.player.data.db.PagedReadTestBase
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** [LoudnessMeasurementDao.allRowsForExport] through its public name. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class LoudnessMeasurementDaoPagedReadTest : PagedReadTestBase() {

    private fun row(id: Long, n: Int) = LoudnessMeasurementEntity(
        songId = id,
        fingerprint = "fp$n",
        bitDepth = 24,
        sampleRate = 96000,
        mimeType = "audio/flac",
        fileSize = 10L * n,
        integratedLufs = -14.0 - n / 100.0,
        truePeakDbtp = -1.0,
        measuredAtMs = 1L,
        provenance = LoudnessProvenance.SCANNED,
    )

    @Test
    fun `allRowsForExport returns every row exactly once and follows later writes`() = runBlocking {
        val dao = db.loudnessMeasurementDao()
        val seeded = mixedIds.mapIndexed { n, id -> row(id, n) }
        seeded.forEach { dao.upsert(it) }

        val all = pagedRead("loudness_measurements") { dao.allRowsForExport() }
        assertEquals(450, all.size)
        assertEquals(seeded.toSet(), all.toSet())
        assertEquals(all.size, all.map { it.songId }.toSet().size)

        exec("DELETE FROM loudness_measurements WHERE songId IN (${every(4).joinToString(",")})")
        exec("UPDATE loudness_measurements SET reverifyPending = 1 WHERE songId IN (${every(3).joinToString(",")})")
        val live = dao.allRowsForExport()
        assertEquals(longs("SELECT songId FROM loudness_measurements").sorted(), live.map { it.songId }.sorted())
        assertEquals(
            longs("SELECT songId FROM loudness_measurements WHERE reverifyPending = 1").sorted(),
            live.filter { it.reverifyPending }.map { it.songId }.sorted(),
        )
        assertTrue(live.size < 450)
    }
}
