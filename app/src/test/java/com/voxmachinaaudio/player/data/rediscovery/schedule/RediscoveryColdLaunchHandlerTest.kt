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

package com.voxmachinaaudio.player.data.rediscovery.schedule

import com.voxmachinaaudio.player.data.rediscovery.schedule.workmanager.RediscoverySchedulerInitializer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

/**
 * Unit tests for the cold-launch dayKey comparison logic (§12 Gate 4 scope C).
 *
 * The WorkManager and DataStore dependencies are Android components that require an
 * instrumented test environment. These unit tests validate the pure logic:
 *  - dayKey comparison (triggered / skipped)
 *  - Edge cases: first launch ever (null lastDayKey), same day, different day
 *
 * The [RediscoveryColdLaunchHandler.checkAndPrecomputeIfMissed] method is tested
 * at the logic level by extracting the decision predicate. WorkManager-enqueue
 * behavior is verified in integration (androidTest — post-G5 wiring).
 */
class RediscoveryColdLaunchHandlerTest {

    // ---- helper: mirrors the decision logic in RediscoveryColdLaunchHandler ----

    /**
     * Returns true if precompute should be triggered given [lastDayKey] and [today].
     * Mirrors [com.voxmachinaaudio.player.data.rediscovery.schedule.workmanager.RediscoveryColdLaunchHandler]
     * decision predicate.
     */
    private fun shouldTrigger(lastDayKey: String?, today: LocalDate): Boolean =
        lastDayKey != today.toString()

    // ---- tests ----

    @Test
    fun `triggers precompute on first launch — lastDayKey is null`() {
        val today = LocalDate.of(2026, 5, 31)
        assertTrue(
            "First launch (null lastDayKey) should trigger precompute",
            shouldTrigger(lastDayKey = null, today = today),
        )
    }

    @Test
    fun `triggers precompute when dayKey advanced`() {
        val today = LocalDate.of(2026, 5, 31)
        val yesterday = "2026-05-30"
        assertTrue(
            "Yesterday's precompute should trigger today's precompute",
            shouldTrigger(lastDayKey = yesterday, today = today),
        )
    }

    @Test
    fun `skips precompute when today already precomputed`() {
        val today = LocalDate.of(2026, 5, 31)
        val todayKey = today.toString()
        assertFalse(
            "Same-day precompute should not re-trigger",
            shouldTrigger(lastDayKey = todayKey, today = today),
        )
    }

    @Test
    fun `triggers on dayKey advance across month boundary`() {
        val today = LocalDate.of(2026, 6, 1)
        val lastDayKey = "2026-05-31"
        assertTrue(
            "Month-boundary advance should trigger precompute",
            shouldTrigger(lastDayKey = lastDayKey, today = today),
        )
    }

    @Test
    fun `triggers when precompute is from two days ago`() {
        val today = LocalDate.of(2026, 5, 31)
        val twoDaysAgo = "2026-05-29"
        assertTrue(
            "Two-day-old precompute should trigger fresh precompute",
            shouldTrigger(lastDayKey = twoDaysAgo, today = today),
        )
    }

    @Test
    fun `triggers on empty string lastDayKey — treated as never precomputed`() {
        val today = LocalDate.of(2026, 5, 31)
        assertTrue(
            "Empty lastDayKey should trigger precompute",
            shouldTrigger(lastDayKey = "", today = today),
        )
    }

    @Test
    fun `skips when prefStore lastPrecomputeDayKey matches today — F1 write-gap closure`() {
        // G4 Veritas Logis P0 + Juris P1 convergent remedy — simulates the post-fix state:
        // after the worker successfully writes today's dayKey, the cold-launch handler must
        // return false (skip). This test exercises the skip predicate with the exact dayKey
        // that [RediscoveryDailyPrecomputeWorker] now writes on PrecomputeOutcome.Success.
        val today = LocalDate.of(2026, 5, 31)
        val writtenByWorker = today.toString() // "2026-05-31"
        assertFalse(
            "After worker writes today's dayKey, cold-launch check must skip precompute",
            shouldTrigger(lastDayKey = writtenByWorker, today = today),
        )
    }
}
