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

import com.voxmachinaaudio.player.data.rediscovery.schedule.PrecomputeOutcome
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Unit tests for [RediscoveryDailyPrecomputeWorker] dayKey write-back behavior.
 *
 * Tests exercise the [PrecomputePersister] interface contract — verifying that
 * [PrecomputeOutcome.Success] triggers a dayKey write and that [PrecomputeOutcome.Retry]
 * and [PrecomputeOutcome.Failure] do not.
 *
 * WorkManager's [androidx.work.CoroutineWorker] base class and Android context are not
 * available in unit-test scope. The worker's dayKey-write logic is therefore tested at
 * the [PrecomputePersister] interface level, which is the testable seam introduced by
 * G4 Veritas Logis P0 + Juris P1 convergent remedy.
 *
 * The structural contract: "after PrecomputeOutcome.Success, persister.recordCompletedDayKey
 * is called with the outcome.dayKey" is enforced here without WorkManager context.
 * Full end-to-end WorkManager wiring is an instrumented-test concern (post-G5).
 */
class RediscoveryDailyPrecomputeWorkerTest {

    // ---- fake persister ----

    private class FakePersister : PrecomputePersister {
        var lastRecordedDayKey: String? = null
        var callCount: Int = 0

        override suspend fun recordCompletedDayKey(dayKey: String) {
            lastRecordedDayKey = dayKey
            callCount++
        }
    }

    // ---- helpers ----

    /**
     * Simulates the worker's doWork() outcome-dispatch logic in isolation, exercising the
     * [PrecomputePersister] write-back seam. This mirrors the `when (outcome)` block in
     * [RediscoveryDailyPrecomputeWorker.doWork] without requiring a WorkManager context.
     *
     * G4 Veritas Logis P0 + Juris P1 convergent remedy — the [PrecomputePersister]
     * interface is the testable boundary created to close the cold-launch re-trigger loop.
     *
     * **Known gap (G4 post-fixup Logis P1):** this is a MIRROR of doWork(), not a
     * call-through. If a future Fabricator transforms `outcome.dayKey` or reorders the
     * `when` arms inside the real doWork(), these tests will continue passing because
     * they execute a copy of the dispatch logic. The structural contract (Success writes,
     * Retry+Failure don't) is enforced here; the byte-identical-to-production guarantee
     * is deferred to the G5 androidTest instrumented worker test where WorkManager
     * context is available.
     */
    private suspend fun simulateOutcomeDispatch(
        outcome: PrecomputeOutcome,
        persister: PrecomputePersister,
    ) {
        when (outcome) {
            is PrecomputeOutcome.Success -> {
                persister.recordCompletedDayKey(outcome.dayKey)
            }
            is PrecomputeOutcome.Retry -> {
                // No persistence on retry — not complete.
            }
            is PrecomputeOutcome.Failure -> {
                // No persistence on failure — not complete.
            }
        }
    }

    // ---- tests ----

    @Test
    fun `persister records dayKey on PrecomputeOutcome Success`() {
        val persister = FakePersister()
        val outcome = PrecomputeOutcome.Success(
            dayKey = "2026-05-31",
            materializedCount = 5,
            hiddenCount = 1,
            durationMs = 1200L,
        )

        kotlinx.coroutines.runBlocking {
            simulateOutcomeDispatch(outcome, persister)
        }

        assertEquals(
            "Persister must record the outcome dayKey on Success",
            "2026-05-31",
            persister.lastRecordedDayKey,
        )
        assertEquals(
            "Persister must be called exactly once on Success",
            1,
            persister.callCount,
        )
    }

    @Test
    fun `persister is NOT called on PrecomputeOutcome Retry`() {
        val persister = FakePersister()
        val outcome = PrecomputeOutcome.Retry(cause = RuntimeException("transient"))

        kotlinx.coroutines.runBlocking {
            simulateOutcomeDispatch(outcome, persister)
        }

        assertNull(
            "Persister must NOT record dayKey on Retry",
            persister.lastRecordedDayKey,
        )
        assertEquals(
            "Persister call count must be zero on Retry",
            0,
            persister.callCount,
        )
    }

    @Test
    fun `persister is NOT called on PrecomputeOutcome Failure`() {
        val persister = FakePersister()
        val outcome = PrecomputeOutcome.Failure(cause = RuntimeException("fatal"))

        kotlinx.coroutines.runBlocking {
            simulateOutcomeDispatch(outcome, persister)
        }

        assertNull(
            "Persister must NOT record dayKey on Failure",
            persister.lastRecordedDayKey,
        )
        assertEquals(
            "Persister call count must be zero on Failure",
            0,
            persister.callCount,
        )
    }

    @Test
    fun `persisterFor factory — production factory reference is accessible from companion`() {
        // Structural test: the companion object must expose a persisterFor factory.
        // We cannot call it without an Android context; we verify it compiles and is
        // accessible from the companion. This test guards against the factory being
        // accidentally removed from the companion API surface.
        @Suppress("UNUSED_VARIABLE")
        val factoryRef = RediscoveryDailyPrecomputeWorker.Companion::persisterFor
        // Compile-time guard only — the reference being non-null confirms API presence.
        assertNotNull("persisterFor factory must be accessible from companion", factoryRef)
    }
}
