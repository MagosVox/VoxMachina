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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** [PendingEnrichmentDao.observeAll] and [PendingEnrichmentDao.findByStage] through their public names. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class PendingEnrichmentDaoPagedReadTest : PagedReadTestBase() {

    private fun row(id: Long, n: Int) = PendingEnrichmentEntity(
        songId = id,
        stage = if (n % 3 == 0) EnrichmentStage.MBID else EnrichmentStage.FINGERPRINT,
        attemptCount = 0,
        // Distinct sort keys: findByStage orders by COALESCE(lastAttemptAtMs, createdAtMs).
        lastAttemptAtMs = if (n % 2 == 0) 5_000_000L + (n * 7919L) % 100_003L else null,
        createdAtMs = 1_000_000L + n * 3L + (if (n % 2 == 0) 0 else (n * 104_729L) % 3_000_000L) ,
        updatedAtMs = 1L,
    )

    private suspend fun seed() {
        val dao = db.pendingEnrichmentDao()
        mixedIds.forEachIndexed { n, id -> dao.upsert(row(id, n)) }
    }

    private fun directIds() = longs("SELECT songId FROM pending_enrichment")

    @Test
    fun `observeAll equals the table across page boundaries and after deletes`() = runBlocking {
        seed()
        val dao = db.pendingEnrichmentDao()
        val first = pagedRead("pending_enrichment") { dao.observeAll().first() }
        assertEquals(directIds().toSet(), first.map { it.songId }.toSet())
        assertEquals(450, first.size)
        assertEquals(first.size, first.map { it.songId }.toSet().size)

        val (_, afterDelete) = latestAfterWrite(dao.observeAll()) {
            exec("DELETE FROM pending_enrichment WHERE songId IN (${every(4).joinToString(",")})")
        }
        assertEquals(directIds().sorted(), afterDelete.map { it.songId }.sorted())
        assertEquals(afterDelete.size, afterDelete.map { it.songId }.toSet().size)
    }

    @Test
    fun `observeAll emits again after an update-only write and the latest equals the table`() = runBlocking {
        seed()
        val dao = db.pendingEnrichmentDao()
        val (before, after) = latestAfterWrite(dao.observeAll()) {
            exec("UPDATE pending_enrichment SET attemptCount = 99, failureReason = 'x' WHERE songId IN (${every(3).joinToString(",")})")
        }
        assertTrue(before.none { it.attemptCount == 99 })
        val expected = longs("SELECT songId FROM pending_enrichment WHERE attemptCount = 99")
        assertEquals(expected.sorted(), after.filter { it.attemptCount == 99 }.map { it.songId }.sorted())
        assertEquals(450, after.size)
        assertTrue(after.filter { it.attemptCount == 99 }.all { it.failureReason == "x" })
    }

    @Test
    fun `findByStage returns exactly the stage rows in wait order`() = runBlocking {
        seed()
        val dao = db.pendingEnrichmentDao()
        for (stage in listOf(EnrichmentStage.MBID, EnrichmentStage.FINGERPRINT)) {
            val direct = longs(
                "SELECT songId FROM pending_enrichment WHERE stage = '${stage.name}' " +
                    "ORDER BY COALESCE(lastAttemptAtMs, createdAtMs) ASC",
            )
            assertEquals(direct, dao.findByStage(stage).map { it.songId })
        }
        assertTrue(pagedRead("pending_enrichment") { dao.findByStage(EnrichmentStage.FINGERPRINT) }.size > 200)

        exec("DELETE FROM pending_enrichment WHERE songId IN (${every(5).joinToString(",")})")
        exec("UPDATE pending_enrichment SET stage = 'MBID' WHERE songId IN (${every(6).joinToString(",")})")
        for (stage in listOf(EnrichmentStage.MBID, EnrichmentStage.FINGERPRINT)) {
            val direct = longs(
                "SELECT songId FROM pending_enrichment WHERE stage = '${stage.name}' " +
                    "ORDER BY COALESCE(lastAttemptAtMs, createdAtMs) ASC",
            )
            assertEquals(direct, dao.findByStage(stage).map { it.songId })
        }
    }
}
