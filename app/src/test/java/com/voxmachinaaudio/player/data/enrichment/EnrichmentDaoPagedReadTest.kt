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

package com.voxmachinaaudio.player.data.enrichment

import com.voxmachinaaudio.player.data.db.PagedReadTestBase
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** [EnrichmentDao.allRows] and [EnrichmentDao.appliedHistory] through their public names. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class EnrichmentDaoPagedReadTest : PagedReadTestBase() {

    private fun row(id: Long, n: Int) = EnrichmentEntity(
        songId = id,
        fingerprint = "fp$n",
        bitDepth = 24,
        sampleRate = 96000,
        mimeType = "audio/flac",
        fileSize = 10L * n,
        backupTagBlob = if (n % 5 == 0) ByteArray(3) { (n + it).toByte() } else null,
        backupCapturedAtMs = null,
        appliedFieldsJson = if (n % 3 != 0) "{\"n\":$n}" else null,
        // Distinct: appliedHistory orders by appliedAtMs DESC.
        appliedAtMs = 10_000L + (n * 7919L) % 100_003L,
    )

    private fun seed() {
        mixedIds.forEachIndexed { n, id -> db.seedEnrichment(row(id, n)) }
    }

    private val appliedDirect =
        "SELECT songId FROM enrichment_records WHERE appliedFieldsJson IS NOT NULL ORDER BY appliedAtMs DESC"

    @Test
    fun `allRows returns every row, intact, before and after deletes and updates`() = runBlocking {
        seed()
        val dao = db.enrichmentDao()
        val rows = pagedRead("enrichment_records") { dao.allRows() }
        assertEquals(450, rows.size)
        val seeded = mixedIds.mapIndexed { n, id -> row(id, n) }
        assertEquals(seeded.map { it.asRecordRow() }.toSet(), rows.toSet())
        for (row in seeded) assertArrayEquals(row.backupTagBlob, db.rawBackup(row.songId))

        exec("DELETE FROM enrichment_records WHERE songId IN (${every(4).joinToString(",")})")
        exec("UPDATE enrichment_records SET fileSize = 1 WHERE songId IN (${every(3).joinToString(",")})")
        val live = dao.allRows()
        assertEquals(longs("SELECT songId FROM enrichment_records").sorted(), live.map { it.songId }.sorted())
        assertEquals(live.size, live.map { it.songId }.toSet().size)
        assertEquals(
            longs("SELECT songId FROM enrichment_records WHERE fileSize = 1").sorted(),
            live.filter { it.fileSize == 1L }.map { it.songId }.sorted(),
        )
    }

    @Test
    fun `appliedHistory equals the applied rows newest first and re-emits after an update-only write`() = runBlocking {
        seed()
        val dao = db.enrichmentDao()
        val first = pagedRead("enrichment_records") { dao.appliedHistory().first() }
        assertEquals(longs(appliedDirect), first.map { it.songId })
        assertTrue(first.size > 200)

        val (_, afterDelete) = latestAfterWrite(dao.appliedHistory()) {
            exec("DELETE FROM enrichment_records WHERE songId IN (${every(4).joinToString(",")})")
        }
        assertEquals(longs(appliedDirect), afterDelete.map { it.songId })

        // Reverting applied rows is an update-only write: they leave the history.
        val (before, afterRevert) = latestAfterWrite(dao.appliedHistory()) {
            exec("UPDATE enrichment_records SET appliedFieldsJson = NULL WHERE songId IN (${every(3).joinToString(",")})")
        }
        assertTrue(before.size > afterRevert.size)
        assertEquals(longs(appliedDirect), afterRevert.map { it.songId })

        // A count-preserving update: moving appliedAtMs reorders the history without changing its size.
        val (beforeMove, afterMove) = latestAfterWrite(dao.appliedHistory()) {
            exec("UPDATE enrichment_records SET appliedAtMs = appliedAtMs + 1000000 WHERE songId IN (${every(5).joinToString(",")})")
        }
        assertEquals(beforeMove.size, afterMove.size)
        assertEquals(longs(appliedDirect), afterMove.map { it.songId })
    }

    @Test
    fun `allApplied equals the applied rows in songId order and follows writes`() = runBlocking {
        seed()
        val dao = db.enrichmentDao()
        val direct = "SELECT songId FROM enrichment_records WHERE appliedFieldsJson IS NOT NULL ORDER BY songId"
        val all = pagedRead("enrichment_records") { dao.allApplied() }
        assertTrue(all.size > 200)
        assertEquals(longs(direct), all.map { it.songId })

        exec("DELETE FROM enrichment_records WHERE songId IN (${every(4).joinToString(",")})")
        exec("UPDATE enrichment_records SET appliedFieldsJson = NULL WHERE songId IN (${every(3).joinToString(",")})")
        assertEquals(longs(direct), dao.allApplied().map { it.songId })
    }

    @Test
    fun `findByBatchId equals the batch rows in songId order and follows writes`() = runBlocking {
        seed()
        val dao = db.enrichmentDao()
        val ids = mixedIds.sorted()
        exec("UPDATE enrichment_records SET batchId = 'b1' WHERE songId IN (${ids.filterIndexed { i, _ -> i % 2 == 0 }.joinToString(",")})")
        exec("UPDATE enrichment_records SET batchId = 'b2' WHERE songId IN (${ids.filterIndexed { i, _ -> i % 2 == 1 && i % 5 != 0 }.joinToString(",")})")
        fun direct(b: String) = longs("SELECT songId FROM enrichment_records WHERE batchId = '$b' ORDER BY songId")

        val b1 = pagedRead("enrichment_records") { dao.findByBatchId("b1") }
        assertEquals(225, b1.size)
        assertEquals(direct("b1"), b1.map { it.songId })
        assertEquals(direct("b2"), dao.findByBatchId("b2").map { it.songId })
        assertTrue(dao.findByBatchId("absent").isEmpty())

        exec("DELETE FROM enrichment_records WHERE songId IN (${every(4).joinToString(",")})")
        exec("UPDATE enrichment_records SET batchId = 'b2' WHERE songId IN (${every(3).joinToString(",")})")
        assertEquals(direct("b1"), dao.findByBatchId("b1").map { it.songId })
        assertEquals(direct("b2"), dao.findByBatchId("b2").map { it.songId })
    }
}
