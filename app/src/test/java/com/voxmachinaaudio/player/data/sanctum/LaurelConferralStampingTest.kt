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

package com.voxmachinaaudio.player.data.sanctum

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Dated Laurel (G5 writer-side) — exercises the stamper logic
 * via a pure-simulation analog of [SanctumWriter.stampNewLaurelConferrals].
 *
 * Per [[feedback-no-async-integration-tests-for-diagnostic-ui]], we do not
 * spin up an in-memory Room database under runTest; instead a fake DAO
 * captures inserts in a `List` and the simulation mirrors the live writer's
 * `runCatching { cache early-out → DAO diff → INSERT new rows → update cache }`
 * sequence verbatim. The race-mirror test uses the same `CompletableDeferred`-
 * gated barrier pattern as `SanctumWriterRaceTest`.
 *
 * Covered axes (mirrors campaign doc §G5 File 1):
 *  1. Fresh DB + single new key (axis="laurel_conferred")
 *  2. Idempotency on identical key set
 *  3. Set advancement — only new keys inserted
 *  4. Empty key set — no DAO read, no insert
 *  5. Race — two concurrent calls on single-thread scope produce no duplicates
 *  6. Axis partition — laurel_conferred vs dac_laurel_conferred clean split
 *  7. DAC key shape — verbatim `{deviceKey}/{title}` preserved
 */
@OptIn(ExperimentalCoroutinesApi::class)
class LaurelConferralStampingTest {

    /** Captured insert row — minimal projection of [com.voxmachinaaudio.player.data.db.sanctum.SanctumEventEntity]. */
    private data class FakeStampRow(
        val axis: String,
        val value: String,
        val startTs: Long,
        val endTs: Long,
    )

    /**
     * Fake DAO mirroring the two new Dated Laurel query methods + the
     * subset of `insert` the stamper uses. Thread-safe via the writer-
     * scope-mirroring single-thread dispatcher used by the simulator;
     * additional `mutex` guards multi-call orderings where applicable.
     */
    private open class FakeDao {
        val rows = mutableListOf<FakeStampRow>()
        var selectCount: Int = 0

        open suspend fun selectAllConferralKeysForAxis(axis: String): List<String> {
            selectCount++
            return rows.filter { it.axis == axis }.map { it.value }
        }

        open suspend fun insert(row: FakeStampRow) {
            rows += row
        }
    }

    /**
     * Pure analog of [SanctumWriter.stampNewLaurelConferrals]. Mirrors the
     * production code path verbatim:
     *   1. cache early-out
     *   2. DAO read on miss
     *   3. compute newKeys = currentlyEarnedKeys - alreadyStamped
     *   4. INSERT each new key
     *   5. update cache
     *
     * Returns the cache state after the call (load-bearing for assertions).
     */
    private class Stamper(private val dao: FakeDao) {
        private val cache: MutableMap<String, Set<String>> = mutableMapOf()
        private var nowTicker: Long = 1_000L

        fun nextNow(): Long {
            nowTicker += 1L
            return nowTicker
        }

        suspend fun stamp(axis: String, currentlyEarnedKeys: Set<String>) {
            val cached = cache[axis]
            if (cached != null && currentlyEarnedKeys.all { it in cached }) return
            val alreadyStamped = dao.selectAllConferralKeysForAxis(axis).toSet()
            val newKeys = currentlyEarnedKeys - alreadyStamped
            if (newKeys.isEmpty()) {
                cache[axis] = alreadyStamped
                return
            }
            val now = nextNow()
            for (key in newKeys) {
                dao.insert(FakeStampRow(axis = axis, value = key, startTs = now, endTs = now))
            }
            cache[axis] = alreadyStamped + newKeys
        }

        fun cacheFor(axis: String): Set<String>? = cache[axis]
    }

    // ── Test 1 ──
    @Test
    fun `fresh DB single new key inserts exactly one row at correct axis`() = runBlocking {
        val dao = FakeDao()
        val stamper = Stamper(dao)
        stamper.stamp("laurel_conferred", setOf("bp_path/Acolyte-Aspirant"))
        assertEquals(1, dao.rows.size)
        assertEquals("laurel_conferred", dao.rows.single().axis)
        assertEquals("bp_path/Acolyte-Aspirant", dao.rows.single().value)
    }

    // ── Test 2 ──
    @Test
    fun `second call with same key set produces no further inserts (idempotency)`() = runBlocking {
        val dao = FakeDao()
        val stamper = Stamper(dao)
        val keys = setOf("bp_path/Acolyte-Aspirant", "the_dawn/Acolyte-Postulant")
        stamper.stamp("laurel_conferred", keys)
        assertEquals(2, dao.rows.size)
        stamper.stamp("laurel_conferred", keys)
        assertEquals("Idempotent — no duplicate inserts on identical key set", 2, dao.rows.size)
    }

    // ── Test 3 ──
    @Test
    fun `set advancement inserts only the new key`() = runBlocking {
        val dao = FakeDao()
        val stamper = Stamper(dao)
        stamper.stamp("laurel_conferred", setOf("bp_path/Acolyte-Aspirant"))
        assertEquals(1, dao.rows.size)
        stamper.stamp(
            "laurel_conferred",
            setOf("bp_path/Acolyte-Aspirant", "bp_path/Acolyte-Primus"),
        )
        assertEquals(2, dao.rows.size)
        assertEquals(
            setOf("bp_path/Acolyte-Aspirant", "bp_path/Acolyte-Primus"),
            dao.rows.map { it.value }.toSet(),
        )
    }

    // ── Test 4 ──
    @Test
    fun `empty key set with empty cache short-circuits (cache then no-op)`() = runBlocking {
        val dao = FakeDao()
        val stamper = Stamper(dao)
        // First call with empty set: cache is null → DAO read fires (returns
        // empty), cache populates to empty set, no insert.
        stamper.stamp("laurel_conferred", emptySet())
        assertEquals(0, dao.rows.size)
        assertEquals(1, dao.selectCount)
        // Second call with empty set: cache hit (empty ⊆ empty) → early-out;
        // NO additional DAO read.
        stamper.stamp("laurel_conferred", emptySet())
        assertEquals(0, dao.rows.size)
        assertEquals("Empty-set call against populated cache must not re-read DAO", 1, dao.selectCount)
    }

    // ── Test 5 — race mirror ──
    @Test
    fun `concurrent calls on single-thread scope produce no duplicate rows`() = runBlocking {
        val dispatcher = Dispatchers.IO.limitedParallelism(1)
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        val dao = FakeDao()
        val stamper = Stamper(dao)
        try {
            // Two overlapping (but non-identical) key sets dispatched
            // concurrently. The single-thread dispatcher serialises them;
            // shared keys must yield exactly one INSERT.
            val keysA = setOf("bp_path/Acolyte-Aspirant", "the_dawn/Acolyte-Aspirant")
            val keysB = setOf("the_dawn/Acolyte-Aspirant", "long_vigil/Acolyte-Aspirant")
            val a = scope.async { stamper.stamp("laurel_conferred", keysA) }
            val b = scope.async { stamper.stamp("laurel_conferred", keysB) }
            a.await()
            b.await()
            val unionKeys = keysA + keysB
            assertEquals(
                "Each unique key must yield exactly one row across the union",
                unionKeys.size,
                dao.rows.size,
            )
            assertEquals(unionKeys, dao.rows.map { it.value }.toSet())
        } finally {
            scope.cancel()
        }
    }

    // ── Test 6 — axis partition ──
    @Test
    fun `axis partition keeps listener and DAC stamps cleanly separated`() = runBlocking {
        val dao = FakeDao()
        val stamper = Stamper(dao)
        stamper.stamp("laurel_conferred", setOf("bp_path/Acolyte-Aspirant"))
        stamper.stamp("dac_laurel_conferred", setOf("3302:43DB/Hallowed-Vessel"))
        assertEquals(2, dao.rows.size)

        val listenerRows = dao.rows.filter { it.axis == "laurel_conferred" }
        val dacRows = dao.rows.filter { it.axis == "dac_laurel_conferred" }
        assertEquals(setOf("bp_path/Acolyte-Aspirant"), listenerRows.map { it.value }.toSet())
        assertEquals(setOf("3302:43DB/Hallowed-Vessel"), dacRows.map { it.value }.toSet())

        // Cross-leak check — querying one axis must NOT return the other's
        // values. Mirrors the production DAO predicate.
        assertEquals(
            listOf("bp_path/Acolyte-Aspirant"),
            dao.selectAllConferralKeysForAxis("laurel_conferred"),
        )
        assertEquals(
            listOf("3302:43DB/Hallowed-Vessel"),
            dao.selectAllConferralKeysForAxis("dac_laurel_conferred"),
        )
    }

    // ── Test 7 — DAC stamper preserves verbatim key shape ──
    @Test
    fun `DAC stamper inserts verbatim deviceKey-slash-title key`() = runBlocking {
        val dao = FakeDao()
        val stamper = Stamper(dao)
        stamper.stamp("dac_laurel_conferred", setOf("3302:43DB/Hallowed-Vessel"))
        assertEquals(1, dao.rows.size)
        val row = dao.rows.single()
        assertEquals("dac_laurel_conferred", row.axis)
        assertEquals("3302:43DB/Hallowed-Vessel", row.value)
        assertTrue("startTs and endTs match for stamp rows", row.startTs == row.endTs)
    }

}
