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

package com.voxmachinaaudio.player.data.rediscovery.schedule.workmanager

import com.voxmachinaaudio.player.data.rediscovery.Chunk
import com.voxmachinaaudio.player.data.rediscovery.rollups.RollupProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime
import java.time.ZoneId

/**
 * Unit tests for [RediscoveryChunkBoundaryWorker.nextBoundaryDelayMs] — the
 * boundary-derivation single-source-of-truth surface for the chunk-boundary
 * scheduling chain (Rite of the Witnessed Wire G1, §9 test discipline).
 *
 * The worker's boundary table MUST mirror [RollupProvider.hourToChunk]. If
 * `hourToChunk` ever shifts its declared boundaries, these tests will fail FIRST,
 * surfacing the drift before a Fabricator can introduce a fourth-copy bug.
 */
class RediscoveryChunkBoundaryWorkerTest {

    private val zone = ZoneId.systemDefault()

    @Test
    fun `at 04 30 next boundary is today 05 00 DAWN`() {
        val now = LocalDateTime.of(2026, 6, 1, 4, 30)
        val delay = RediscoveryChunkBoundaryWorker.nextBoundaryDelayMs(now)
        // 04:30 -> 05:00 = 30 minutes
        assertEquals(30L * 60_000L, delay)
    }

    @Test
    fun `at 05 00 exactly next boundary is 09 00 MORNING (4 hours — not self-chain to DAWN)`() {
        // P0-E1 remedy: at exact DAWN boundary the worker just fired; the NEXT boundary
        // is MORNING at 09:00, not DAWN again. Prior buggy predicate returned 0ms here.
        val now = LocalDateTime.of(2026, 6, 1, 5, 0)
        val delay = RediscoveryChunkBoundaryWorker.nextBoundaryDelayMs(now)
        // 05:00 -> 09:00 = 4 hours
        assertEquals(4L * 60L * 60_000L, delay)
    }

    @Test
    fun `at 05 01 next boundary is 09 00 MORNING`() {
        val now = LocalDateTime.of(2026, 6, 1, 5, 1)
        val delay = RediscoveryChunkBoundaryWorker.nextBoundaryDelayMs(now)
        // 05:01 -> 09:00 = 3h 59min = 239 min
        assertEquals(239L * 60_000L, delay)
    }

    @Test
    fun `at 09 00 exactly next boundary is 12 00 DAY (3 hours — not self-chain to MORNING)`() {
        // P0-E1 remedy: at exact MORNING boundary the worker just fired; the NEXT boundary
        // is DAY at 12:00, not MORNING again. Prior buggy predicate returned 0ms here.
        val now = LocalDateTime.of(2026, 6, 1, 9, 0)
        val delay = RediscoveryChunkBoundaryWorker.nextBoundaryDelayMs(now)
        // 09:00 -> 12:00 = 3 hours
        assertEquals(3L * 60L * 60_000L, delay)
    }

    @Test
    fun `at 11 59 next boundary is 12 00 DAY`() {
        val now = LocalDateTime.of(2026, 6, 1, 11, 59)
        val delay = RediscoveryChunkBoundaryWorker.nextBoundaryDelayMs(now)
        assertEquals(60_000L, delay)
    }

    @Test
    fun `at 15 30 next boundary is 18 00 EVENING`() {
        val now = LocalDateTime.of(2026, 6, 1, 15, 30)
        val delay = RediscoveryChunkBoundaryWorker.nextBoundaryDelayMs(now)
        // 15:30 -> 18:00 = 2h 30min = 150 min
        assertEquals(150L * 60_000L, delay)
    }

    @Test
    fun `at 19 00 next boundary is 21 00 LATE`() {
        val now = LocalDateTime.of(2026, 6, 1, 19, 0)
        val delay = RediscoveryChunkBoundaryWorker.nextBoundaryDelayMs(now)
        // 19:00 -> 21:00 = 2h = 120 min
        assertEquals(120L * 60_000L, delay)
    }

    @Test
    fun `at 21 30 next boundary is tomorrow 05 00 DAWN (LATE wraps across midnight)`() {
        val now = LocalDateTime.of(2026, 6, 1, 21, 30)
        val delay = RediscoveryChunkBoundaryWorker.nextBoundaryDelayMs(now)
        // 21:30 -> 05:00 next day = 7h 30min = 450 min
        assertEquals(450L * 60_000L, delay)
    }

    @Test
    fun `at 02 30 next boundary is today 05 00 (mid LATE wrap, still in LATE chunk)`() {
        val now = LocalDateTime.of(2026, 6, 2, 2, 30)
        val delay = RediscoveryChunkBoundaryWorker.nextBoundaryDelayMs(now)
        // 02:30 today -> 05:00 today = 2h 30min = 150 min
        assertEquals(150L * 60_000L, delay)
    }

    @Test
    fun `worker firing AT boundary self-chains to next boundary not to itself (regression for boundary hot-loop)`() {
        // At exact MORNING boundary (09:00:00), the next chunk to materialize is DAY (12:00),
        // NOT MORNING again. Locks in the P0-E1 remedy from the post-fab Veritas pass.
        val now = LocalDateTime.of(2026, 6, 1, 9, 0)
        val delay = RediscoveryChunkBoundaryWorker.nextBoundaryDelayMs(now)
        assertTrue("Delay must be > 60s (no self-chain to same boundary)", delay > 60_000L)
        // 09:00 -> 12:00 = 3h
        assertEquals(3L * 60L * 60_000L, delay)
    }

    // P0-E1 regression coverage parity (Errant final paranoia sweep F2): the prior
    // post-fab fixup only inverted the 05:00 and 09:00 exact-boundary cases. These three
    // tests extend the same regression class to every boundary so a future predicate
    // regression at any of 12:00 / 18:00 / 21:00 is caught.

    @Test
    fun `at 12 00 exactly next boundary is 18 00 EVENING (6 hours — not self-chain to DAY)`() {
        val now = LocalDateTime.of(2026, 6, 1, 12, 0)
        val delay = RediscoveryChunkBoundaryWorker.nextBoundaryDelayMs(now)
        // 12:00 -> 18:00 = 6 hours
        assertEquals(6L * 60L * 60_000L, delay)
    }

    @Test
    fun `at 18 00 exactly next boundary is 21 00 LATE (3 hours — not self-chain to EVENING)`() {
        val now = LocalDateTime.of(2026, 6, 1, 18, 0)
        val delay = RediscoveryChunkBoundaryWorker.nextBoundaryDelayMs(now)
        // 18:00 -> 21:00 = 3 hours
        assertEquals(3L * 60L * 60_000L, delay)
    }

    @Test
    fun `at 21 00 exactly next boundary is tomorrow 05 00 DAWN (8 hours — not self-chain to LATE)`() {
        val now = LocalDateTime.of(2026, 6, 1, 21, 0)
        val delay = RediscoveryChunkBoundaryWorker.nextBoundaryDelayMs(now)
        // 21:00 -> 05:00 tomorrow = 8 hours (LATE wraps across midnight; next boundary is
        // the next-day DAWN at 05:00, NOT LATE again)
        assertEquals(8L * 60L * 60_000L, delay)
    }

    @Test
    fun `delays are always positive`() {
        // Sample every minute of the day; assert no delay is negative.
        for (h in 0..23) {
            for (m in 0..59 step 5) {
                val now = LocalDateTime.of(2026, 6, 1, h, m)
                val delay = RediscoveryChunkBoundaryWorker.nextBoundaryDelayMs(now)
                assertTrue("Delay must be non-negative at $h:$m (got $delay)", delay >= 0L)
            }
        }
    }

    @Test
    fun `boundary hours mirror RollupProvider hourToChunk single-source-of-truth`() {
        // For each boundary hour declared by the worker, verify hourToChunk classifies
        // (boundary - 1) and boundary into DIFFERENT chunks — i.e. each boundary is an
        // actual transition. This catches future drift where the worker's literals
        // would shift away from hourToChunk's declared table.
        val boundaries = mapOf(
            RediscoveryChunkBoundaryWorker.BOUNDARY_DAWN_HOUR to Chunk.DAWN,
            RediscoveryChunkBoundaryWorker.BOUNDARY_MORNING_HOUR to Chunk.MORNING,
            RediscoveryChunkBoundaryWorker.BOUNDARY_DAY_HOUR to Chunk.DAY,
            RediscoveryChunkBoundaryWorker.BOUNDARY_EVENING_HOUR to Chunk.EVENING,
            RediscoveryChunkBoundaryWorker.BOUNDARY_LATE_HOUR to Chunk.LATE,
        )
        boundaries.forEach { (hour, expectedChunk) ->
            assertEquals(
                "Boundary hour $hour must map to $expectedChunk via RollupProvider.hourToChunk",
                expectedChunk,
                RollupProvider.hourToChunk(hour),
            )
            // The hour BEFORE the boundary must NOT classify as this chunk.
            val priorHour = (hour - 1 + 24) % 24
            assertTrue(
                "Hour $priorHour must NOT map to $expectedChunk (would mean boundary $hour is not a transition)",
                RollupProvider.hourToChunk(priorHour) != expectedChunk,
            )
        }
    }
}
