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

package com.voxmachinaaudio.player.data.db.sanctum

import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.voxmachinaaudio.player.data.db.AppDatabase
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Rite of the Confined Witness (G4) — instrumented Room test for the dedup
 * SQL predicate behind [SanctumEventDao.findOverlappingAxisRowVictims] and
 * [SanctumEventDao.deduplicateOverlappingAxisRows].
 *
 * The dedup is a one-shot destructive operation on the user's Sanctum
 * record (`feedback_auto_backup_lastwriter_wins`); SQL-correctness coverage
 * is commensurate with the consequence. Five test cases enumerated in the
 * campaign doc rev2 §Gate 4:
 *
 *  1. Five known duplicate pairs from the field — exact reproduction of
 *     the on-device DB signature.
 *  2. Legitimate adjacent intervals — zero deletions.
 *  3. Three-way overlap edge — 2 deletions, 1 survivor.
 *  4. Cross-axis startTs collision — zero deletions across axes.
 *  5. Idempotency — second run is a no-op.
 *
 * Per `feedback_no_async_integration_tests_for_diagnostic_ui` — this is NOT
 * an async StateFlow integration test; it is a deterministic SQL-correctness
 * test that happens to need a real Room database. Precedent shape mirrors
 * [SanctumEventDaoTest] (same setUp/tearDown).
 */
@RunWith(AndroidJUnit4::class)
class SanctumEventDaoDedupTest {

    private lateinit var db: AppDatabase
    private lateinit var dao: SanctumEventDao

    @Before
    fun setUp() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        db = Room.inMemoryDatabaseBuilder(ctx, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        dao = db.sanctumEventDao()
    }

    @After
    fun tearDown() {
        db.close()
    }

    private fun row(
        startTs: Long,
        endTs: Long,
        axis: String,
        value: String,
        dayKey: String = "2026-05-25",
        localHour: Int = 12,
    ) = SanctumEventEntity(
        startTs = startTs, endTs = endTs, dayKey = dayKey,
        axis = axis, value = value, localHour = localHour,
    )

    // ── Test 1 — Five field-witnessed duplicate pairs ──────────────────────

    @Test
    fun dedup_destroys_five_known_field_duplicate_pairs_and_keeps_smaller_endTs_survivors() = runBlocking {
        // Each pair: identical (axis='fidelity', startTs), endTs differing
        // by 1-21ms. Mirrors the on-device DB query that motivated the rite.
        val pairs = listOf(
            Triple(1_000_000L, 1_149_400L, 1_149_401L),  // 32 + 33
            Triple(2_000_000L, 2_175_800L, 2_175_802L),  // 142 + 143
            Triple(3_000_000L, 3_178_800L, 3_178_815L),  // 319 + 321
            Triple(4_000_000L, 4_202_800L, 4_202_810L),  // 333 + 334
            Triple(5_000_000L, 8_784_200L, 8_784_221L),  // 718 + 719
        )
        pairs.forEach { (startTs, endTsA, endTsB) ->
            dao.insert(row(startTs, endTsA, axis = "fidelity", value = "BIT_PERFECT"))
            dao.insert(row(startTs, endTsB, axis = "fidelity", value = "BIT_PERFECT"))
        }

        val victims = dao.findOverlappingAxisRowVictims()
        assertEquals("Five victim rows — one per duplicate pair", 5, victims.size)

        dao.deduplicateOverlappingAxisRows()

        val survivors = dao.selectAllFidelityRows()
        assertEquals("Five survivors — one per original pair", 5, survivors.size)
        // Survivor of each pair is the smaller-endTs row.
        val expectedSurvivorEndTimes = pairs.map { it.second }.toSet()
        assertEquals(
            "Survivor endTs values are the smaller of each pair",
            expectedSurvivorEndTimes,
            survivors.map { it.endTs }.toSet(),
        )
    }

    // ── Test 2 — Legitimate adjacent intervals (no overlap) ────────────────

    @Test
    fun dedup_leaves_adjacent_intervals_with_different_startTs_alone() = runBlocking {
        // Two fidelity rows where one closes at the same instant the next
        // opens — legitimate axis advance, not a duplicate.
        dao.insert(row(1_000L, 2_000L, axis = "fidelity", value = "BIT_PERFECT"))
        dao.insert(row(2_000L, 3_000L, axis = "fidelity", value = "LOSSLESS_PROCESSING"))

        assertEquals(0, dao.findOverlappingAxisRowVictims().size)
        dao.deduplicateOverlappingAxisRows()
        assertEquals("Adjacent intervals survive dedup", 2, dao.selectAllFidelityRows().size)
    }

    // ── Test 3 — Three-way overlap edge case ───────────────────────────────

    @Test
    fun dedup_keeps_smallest_endTs_row_among_three_way_collisions_with_id_tiebreak() = runBlocking {
        // Three rows sharing (axis='fidelity', startTs=500). End times: 600,
        // 700, 700 (tie). Survivor must be endTs=600; among the endTs=700
        // pair, the smaller id (inserted first) loses to keep "smallest endTs
        // wins, smaller id as tiebreaker" deterministic.
        dao.insert(row(500L, 600L, axis = "fidelity", value = "BIT_PERFECT"))
        dao.insert(row(500L, 700L, axis = "fidelity", value = "BIT_PERFECT"))
        dao.insert(row(500L, 700L, axis = "fidelity", value = "BIT_PERFECT"))

        val victims = dao.findOverlappingAxisRowVictims()
        assertEquals("Two victims among three colliding rows", 2, victims.size)

        dao.deduplicateOverlappingAxisRows()
        val survivors = dao.selectAllFidelityRows()
        assertEquals(1, survivors.size)
        assertEquals("Survivor has the smallest endTs", 600L, survivors.single().endTs)
    }

    // ── Test 4 — Cross-axis startTs collision (lawful) ─────────────────────

    @Test
    fun dedup_does_not_destroy_rows_across_different_axes_sharing_startTs() = runBlocking {
        // Different axes open simultaneously on the same `now` — lawful.
        // Predicate keyed on (axis, startTs) so cross-axis collision is
        // not a duplicate.
        dao.insert(row(1_000L, 2_000L, axis = "fidelity", value = "BIT_PERFECT"))
        dao.insert(row(1_000L, 2_000L, axis = "codec", value = "FLAC"))
        dao.insert(row(1_000L, 2_000L, axis = "render_route", value = "PCM_INTEGER"))

        assertEquals(0, dao.findOverlappingAxisRowVictims().size)
        dao.deduplicateOverlappingAxisRows()
        assertEquals(1, dao.selectAllFidelityRows().size)
        // Use a histogram query to confirm the codec and render_route rows
        // survived as well.
        val codecHist = dao.durationHistogramByAxis("codec")
        assertEquals(1, codecHist.size)
        assertEquals(1_000L, codecHist.single().totalMs)
        val routeHist = dao.durationHistogramByAxis("render_route")
        assertEquals(1, routeHist.size)
        assertEquals(1_000L, routeHist.single().totalMs)
    }

    // ── Test 5 — Idempotency ──────────────────────────────────────────────

    @Test
    fun dedup_second_run_is_a_noop() = runBlocking {
        // Seed one duplicate pair + one legitimate adjacent pair.
        dao.insert(row(1_000L, 2_000L, axis = "fidelity", value = "BIT_PERFECT"))
        dao.insert(row(1_000L, 2_005L, axis = "fidelity", value = "BIT_PERFECT"))
        dao.insert(row(2_005L, 3_000L, axis = "fidelity", value = "LOSSLESS_PROCESSING"))

        assertEquals(1, dao.findOverlappingAxisRowVictims().size)
        dao.deduplicateOverlappingAxisRows()
        val afterFirst = dao.selectAllFidelityRows().size

        // Second run.
        assertEquals(
            "Second run finds no victims — predicate is idempotent",
            0,
            dao.findOverlappingAxisRowVictims().size,
        )
        dao.deduplicateOverlappingAxisRows()
        val afterSecond = dao.selectAllFidelityRows().size

        assertEquals("Second dedup is a no-op", afterFirst, afterSecond)
        assertTrue("At least one row survived", afterSecond > 0)
    }
}
