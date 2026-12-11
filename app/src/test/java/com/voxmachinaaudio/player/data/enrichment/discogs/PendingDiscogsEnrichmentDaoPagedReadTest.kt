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

package com.voxmachinaaudio.player.data.enrichment.discogs

import com.voxmachinaaudio.player.data.db.PagedReadTestBase
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * [PendingDiscogsEnrichmentDao.observeAll], [PendingDiscogsEnrichmentDao.findByStage] and
 * [DiscogsAdmissionCandidateDao.discogsAdmissionCandidates] through their public names.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class PendingDiscogsEnrichmentDaoPagedReadTest : PagedReadTestBase() {

    private fun row(id: Long, n: Int) = PendingDiscogsEnrichmentEntity(
        songId = id,
        stage = if (n % 3 == 0) DiscogsFetchStage.RESOLVE else DiscogsFetchStage.SEARCH,
        lastAttemptAtMs = if (n % 2 == 0) 5_000_000L + (n * 7919L) % 100_003L else null,
        createdAtMs = 1_000_000L + n * 3L + (if (n % 2 == 0) 0 else (n * 104_729L) % 3_000_000L),
        updatedAtMs = 1L,
    )

    private suspend fun seed() {
        val dao = db.pendingDiscogsEnrichmentDao()
        mixedIds.forEachIndexed { n, id -> dao.upsert(row(id, n)) }
    }

    private fun direct(stage: DiscogsFetchStage) = longs(
        "SELECT songId FROM pending_discogs_enrichment WHERE stage = '${stage.name}' " +
            "ORDER BY COALESCE(lastAttemptAtMs, createdAtMs) ASC",
    )

    @Test
    fun `observeAll equals the table and re-emits after deletes and updates`() = runBlocking {
        seed()
        val dao = db.pendingDiscogsEnrichmentDao()
        val first = pagedRead("pending_discogs_enrichment") { dao.observeAll().first() }
        assertEquals(450, first.size)
        assertEquals(longs("SELECT songId FROM pending_discogs_enrichment").toSet(), first.map { it.songId }.toSet())
        assertEquals(450, first.map { it.songId }.toSet().size)

        val (_, afterDelete) = latestAfterWrite(dao.observeAll()) {
            exec("DELETE FROM pending_discogs_enrichment WHERE songId IN (${every(4).joinToString(",")})")
        }
        assertEquals(longs("SELECT songId FROM pending_discogs_enrichment").sorted(), afterDelete.map { it.songId }.sorted())

        val (before, afterUpdate) = latestAfterWrite(dao.observeAll()) {
            exec("UPDATE pending_discogs_enrichment SET attemptCount = 77 WHERE songId IN (${every(3).joinToString(",")})")
        }
        assertTrue(before.none { it.attemptCount == 77 })
        assertEquals(
            longs("SELECT songId FROM pending_discogs_enrichment WHERE attemptCount = 77").sorted(),
            afterUpdate.filter { it.attemptCount == 77 }.map { it.songId }.sorted(),
        )
        assertEquals(longs("SELECT COUNT(*) FROM pending_discogs_enrichment").single().toInt(), afterUpdate.size)
    }

    @Test
    fun `findByStage returns exactly the stage rows in wait order`() = runBlocking {
        seed()
        val dao = db.pendingDiscogsEnrichmentDao()
        for (stage in listOf(DiscogsFetchStage.SEARCH, DiscogsFetchStage.RESOLVE)) {
            assertEquals(direct(stage), dao.findByStage(stage).map { it.songId })
        }
        assertTrue(pagedRead("pending_discogs_enrichment") { dao.findByStage(DiscogsFetchStage.SEARCH) }.size > 200)
        exec("DELETE FROM pending_discogs_enrichment WHERE songId IN (${every(5).joinToString(",")})")
        exec("UPDATE pending_discogs_enrichment SET stage = 'RESOLVE' WHERE songId IN (${every(6).joinToString(",")})")
        for (stage in listOf(DiscogsFetchStage.SEARCH, DiscogsFetchStage.RESOLVE)) {
            assertEquals(direct(stage), dao.findByStage(stage).map { it.songId })
        }
    }

    @Test
    fun `findStaleTerminalRows equals the direct read in songId order across pages`() = runBlocking {
        db.songDao().upsert(mixedIds.map { song(it) })
        val dao = db.pendingDiscogsEnrichmentDao()
        mixedIds.forEachIndexed { n, id ->
            dao.upsert(
                row(id, n).copy(
                    stage = when (n % 4) {
                        0 -> DiscogsFetchStage.DONE
                        1 -> DiscogsFetchStage.FAILED
                        2 -> DiscogsFetchStage.SEARCH
                        else -> DiscogsFetchStage.DONE
                    },
                ),
            )
        }
        // A song whose write-back generation moved past the admitted one makes its terminal row stale.
        exec("UPDATE songs SET enrichmentWriteBackGeneration = 3 WHERE id IN (${every(1).joinToString(",")})")
        exec("UPDATE songs SET enrichmentWriteBackGeneration = 0 WHERE id IN (${every(5).joinToString(",")})")
        val direct = "SELECT pde.songId FROM pending_discogs_enrichment pde INNER JOIN songs ON songs.id = pde.songId " +
            "WHERE pde.stage IN ('DONE', 'FAILED') AND songs.enrichmentWriteBackGeneration != pde.admittedAtGeneration ORDER BY pde.songId"
        val got = pagedRead("pending_discogs_enrichment") { dao.findStaleTerminalRows() }
        assertTrue(got.size > 200)
        assertTrue(got.any { it.songId < 0 } && got.any { it.songId > 0 })
        assertEquals(longs(direct), got.map { it.songId })

        exec("DELETE FROM pending_discogs_enrichment WHERE songId IN (${every(4).joinToString(",")})")
        exec("UPDATE pending_discogs_enrichment SET admittedAtGeneration = 3 WHERE songId IN (${every(3).joinToString(",")})")
        assertEquals(longs(direct), dao.findStaleTerminalRows().map { it.songId })
    }

    @Test
    fun `discogsAdmissionCandidates returns the eligible not-yet-admitted songs up to the limit`() = runBlocking {
        val songs = mixedIds.mapIndexed { n, id ->
            song(id).copy(
                title = if (n % 10 == 9) "  " else "t$id",
                mimeType = if (n % 10 == 8) "audio/x-unknown" else "audio/flac",
            )
        }
        db.songDao().upsert(songs)
        val dao = db.discogsAdmissionCandidateDao()
        val admitted = mixedIds.filterIndexed { n, _ -> n % 10 == 7 }
        db.pendingDiscogsEnrichmentDao().let { p -> admitted.forEach { p.upsert(row(it, 1)) } }

        val expected = mixedIds.filterIndexed { n, _ -> n % 10 !in setOf(7, 8, 9) }.toSet()
        assertTrue(expected.size > 200)
        val all = dao.discogsAdmissionCandidates(10_000)
        assertEquals(expected, all.map { it.id }.toSet())
        assertEquals(expected.size, all.size)

        val capped = dao.discogsAdmissionCandidates(250)
        assertEquals(250, capped.size)
        assertEquals(250, capped.map { it.id }.toSet().size)
        assertTrue(expected.containsAll(capped.map { it.id }))
        assertEquals(7, dao.discogsAdmissionCandidates(7).size)
        assertEquals(1, dao.discogsAdmissionCandidates(1).size)

        // Admitting rows and deleting songs between reads: the read tracks the live tables.
        val newlyAdmitted = expected.sorted().filterIndexed { i, _ -> i % 4 == 0 }
        newlyAdmitted.forEach { db.pendingDiscogsEnrichmentDao().upsert(row(it, 1)) }
        val deleted = expected.sorted().filterIndexed { i, _ -> i % 4 == 1 }
        exec("DELETE FROM songs WHERE id IN (${deleted.joinToString(",")})")
        val live = expected - newlyAdmitted.toSet() - deleted.toSet()
        assertEquals(live, dao.discogsAdmissionCandidates(10_000).map { it.id }.toSet())
    }
}
