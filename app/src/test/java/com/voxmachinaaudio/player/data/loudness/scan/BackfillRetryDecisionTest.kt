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

package com.voxmachinaaudio.player.data.loudness.scan

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Abiding Measure G1: the pure retry decision, [BackfillRetryDecision], as a table (campaign sections 4, 5).
 * No Context, no WorkManager: [BackfillWorker.doWork] calls these two functions, so the test exercises the production
 * expressions. The decision has no attempt count and no cap (L2 as amended, 2026-11-16, "Remove both").
 */
class BackfillRetryDecisionTest {

    private val bools = listOf(false, true)

    /**
     * What the fold must say of one reason. An exhaustive `when` expression: a new HaltReason fails to COMPILE here until
     * it is classified, so it cannot slip through untested.
     */
    private fun expectedRetryable(reason: ScanGovernor.HaltReason): Boolean = when (reason) {
        ScanGovernor.HaltReason.THERMAL_CEILING -> true
        ScanGovernor.HaltReason.ASSAY_IN_FLIGHT -> true
        ScanGovernor.HaltReason.BATTERY_SAVER -> false
        ScanGovernor.HaltReason.LOW_BATTERY -> false
        ScanGovernor.HaltReason.NOT_CHARGING -> false
    }

    // TA1: isRetryableHalt over the empty list; asserts false.
    // TA2: a pass that ran no worker has no halt to wait out; the listener sees no retry over nothing.
    // TA3: section 4 fold rule ("only when every worker ended on a halt").
    @Test
    fun `an empty list of worker end reasons is not retryable`() {
        assertFalse(BackfillRetryDecision.isRetryableHalt(emptyList()))
    }

    // TA1: isRetryableHalt over 1 to 4 workers all ending on the same reason, once per HaltReason value (enumerated from
    //      values()); asserts only THERMAL_CEILING and ASSAY_IN_FLIGHT are retryable, whatever the worker count.
    // TA2: a hot phone or an examination in progress resumes measuring by itself; a phone off the charger, in Battery
    //      Saver or low on battery waits for WorkManager's constraints or the listener, never for a timer.
    // TA3: L1, L4 (the wake-storm guard stands); I-AM-1; I-AM-2.
    @Test
    fun `every halt reason is classified, for one worker and for several`() {
        for (reason in ScanGovernor.HaltReason.values()) {
            for (workers in 1..4) {
                assertEquals(
                    "$workers workers all ending on $reason",
                    expectedRetryable(reason),
                    BackfillRetryDecision.isRetryableHalt(List(workers) { BackfillWorkerEnd.Halted(reason) }),
                )
            }
        }
        assertTrue(
            "thermal beside an examination is still retryable",
            BackfillRetryDecision.isRetryableHalt(listOf(halted(ScanGovernor.HaltReason.THERMAL_CEILING), halted(ScanGovernor.HaltReason.ASSAY_IN_FLIGHT))),
        )
    }

    private fun halted(reason: ScanGovernor.HaltReason): BackfillWorkerEnd = BackfillWorkerEnd.Halted(reason)

    // TA1: isRetryableHalt where one worker ended otherwise (on the time bound, on list exhaustion, or on the store-dead exit),
    //      at every position, beside thermal and assay halts, and alone; asserts false.
    // TA2: a pass that finished some other way is not retried as though heat stopped it; the device is not woken for it.
    // TA3: section 4 fold rule ("any worker that ended otherwise means no retry"); I-AM-1 last sentence; I-AM-13 (a worker that
    //      ended on the bound means the pass is never retried).
    @Test
    fun `any worker that did not end on a halt makes the pass not retryable`() {
        val thermal = halted(ScanGovernor.HaltReason.THERMAL_CEILING)
        val assay = halted(ScanGovernor.HaltReason.ASSAY_IN_FLIGHT)
        for (other in listOf(BackfillWorkerEnd.Bound, BackfillWorkerEnd.Exhausted, BackfillWorkerEnd.StoreDead)) {
            assertFalse("$other alone", BackfillRetryDecision.isRetryableHalt(listOf(other)))
            assertFalse("$other twice", BackfillRetryDecision.isRetryableHalt(listOf(other, other)))
            assertFalse("$other after thermal", BackfillRetryDecision.isRetryableHalt(listOf(thermal, other)))
            assertFalse("$other before thermal", BackfillRetryDecision.isRetryableHalt(listOf(other, thermal)))
            assertFalse("$other between thermal and assay", BackfillRetryDecision.isRetryableHalt(listOf(thermal, other, assay)))
            assertFalse("$other after assays", BackfillRetryDecision.isRetryableHalt(listOf(assay, assay, other)))
        }
    }
    // TA1: isRetryableHalt where a power halt (each of the three) sits beside thermal halts at every position; asserts
    //      false whichever worker holds it.
    // TA2: a device off the charger on one worker's reading is not woken by a retry timer all night.
    // TA3: L4; I-AM-2 (NOT_CHARGING, BATTERY_SAVER, LOW_BATTERY never retry).
    @Test
    fun `any power halt among thermal halts makes the pass not retryable`() {
        val thermal = ScanGovernor.HaltReason.THERMAL_CEILING
        val powerHalts = listOf(
            ScanGovernor.HaltReason.NOT_CHARGING,
            ScanGovernor.HaltReason.BATTERY_SAVER,
            ScanGovernor.HaltReason.LOW_BATTERY,
        )
        for (power in powerHalts) {
            assertFalse("$power first", BackfillRetryDecision.isRetryableHalt(listOf(power, thermal, thermal).map(::halted)))
            assertFalse("$power middle", BackfillRetryDecision.isRetryableHalt(listOf(thermal, power, thermal).map(::halted)))
            assertFalse("$power last", BackfillRetryDecision.isRetryableHalt(listOf(thermal, thermal, power).map(::halted)))
            assertFalse("$power with assay", BackfillRetryDecision.isRetryableHalt(listOf(halted(ScanGovernor.HaltReason.ASSAY_IN_FLIGHT), halted(power))))
        }
    }

    // TA1: shouldRetry over all eight (retryableHalt, workRemaining, madeProgress) rows with HAND-WRITTEN expected values;
    //      asserts exactly one row is true: halt, work remaining, no progress.
    // TA2: a heat or examination stop with work left and nothing done is retried; every other pass returns as it did.
    // TA3: L1; I-AM-1; I-AM-1a.
    @Test
    fun `shouldRetry is true on exactly one of the eight rows`() {
        // (retryableHalt, workRemaining, madeProgress) -> expected
        val table = listOf(
            Triple(false, false, false) to false,
            Triple(false, false, true) to false,
            Triple(false, true, false) to false,
            Triple(false, true, true) to false,
            Triple(true, false, false) to false,
            Triple(true, false, true) to false,
            Triple(true, true, false) to true,
            Triple(true, true, true) to false,
        )
        assertEquals("every row is present once", 8, table.map { it.first }.toSet().size)
        for ((row, expected) in table) {
            assertEquals(
                "halt=${row.first} remaining=${row.second} progress=${row.third}",
                expected,
                BackfillRetryDecision.shouldRetry(row.first, row.second, row.third),
            )
        }
    }

    // TA1: shouldRetry with workRemaining = false across every other input; asserts false each time.
    // TA2: a fully measured or empty library on a warm phone never retries over nothing, every few minutes.
    // TA3: I-AM-1a (Juris P1-D, Logis P1-1: the docketed design omitted "work remains").
    @Test
    fun `no pass retries when no work remains`() {
        for (halt in bools) for (progress in bools) {
            assertFalse("halt=$halt progress=$progress", BackfillRetryDecision.shouldRetry(halt, workRemaining = false, madeProgress = progress))
        }
    }

    // TA1: for all sixteen boolean rows (halt, work remaining, progress, bound end), shouldRetry and shouldReChainAfterPass
    //      (isStopped = false) are never both true; the one unreachable pair (an all-halt pass that also ended on the bound) is
    //      skipped.
    // TA2: a pass either waits out a heat stop by WorkManager's own retry or enqueues a continuation, never both, so
    //      no pass doubles itself.
    // TA3: I-AM-4 (exclusive); I-AM-5 as amended by L8 (a pass that did not end on the bound still re-chains only with progress).
    @Test
    fun `no pass both retries and re-chains`() {
        for (halt in bools) for (remaining in bools) for (progress in bools) for (bound in bools) {
            if (halt && bound) continue // every worker halted, so none ended on the bound
            val retries = BackfillRetryDecision.shouldRetry(halt, remaining, progress)
            val reChains = BackfillReChainDecision.shouldReChainAfterPass(remaining, progress, bound, isStopped = false)
            assertFalse("halt=$halt remaining=$remaining progress=$progress bound=$bound: retry=$retries reChain=$reChains", retries && reChains)
        }
    }

    // TA1: by reflection, BackfillRetryDecision declares exactly one method named shouldRetry, with exactly three
    //      parameters all of Boolean type, and no MAX_RETRY_ATTEMPTS field.
    // TA2: the retry is not cut off by a count, so a heat stop that outlasts any number of waits still resumes when the
    //      phone cools (the device look reads it); and runAttemptCount can never reach the decision.
    // TA3: I-AM-3 as now worded ("the decision takes no attempt count"); L2 as amended 2026-11-16 ("Remove both").
    @Test
    fun `the retry decision takes no attempt count`() {
        val methods = BackfillRetryDecision.javaClass.declaredMethods.filter { it.name == "shouldRetry" }
        assertEquals("exactly one shouldRetry", 1, methods.size)
        assertEquals("three parameters", 3, methods.single().parameterCount)
        assertTrue("all three are Boolean", methods.single().parameterTypes.all { it == java.lang.Boolean.TYPE })
        assertTrue(
            "no retry cap constant",
            BackfillRetryDecision.javaClass.declaredFields.none { it.name.contains("MAX_RETRY", ignoreCase = true) },
        )
    }
}
