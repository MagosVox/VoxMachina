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

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.Collections

/**
 * Rite of the Abiding Measure G1 (F-AM-12 a, section 4a): the three-valued, fail-closed read of whether a Backfill pass
 * is running, [BackfillWorkerInitializer.readBackfillRunState]. The per-name read is injected, so no WorkManager is
 * involved (the JVM cannot reach it: house precedent, BackfillWorkerInitializerFullSpeedTest). The timeout bound is real
 * and short; no virtual time is assumed, so the test does not depend on which dispatcher the production code waits on.
 */
class BackfillRunStateReadTest {

    private val names = listOf(
        BackfillWorkerInitializer.WORK_NAME,
        BackfillWorkerInitializer.CONTINUATION_WORK_NAME_A,
        BackfillWorkerInitializer.CONTINUATION_WORK_NAME_B,
    )
    private val shortBoundMs = 100L
    private val generousBoundMs = 5_000L

    private fun read(timeoutMs: Long = generousBoundMs, reader: suspend (String) -> Boolean): BackfillRunState =
        runBlocking { BackfillWorkerInitializer.readBackfillRunState(timeoutMs, reader) }

    // TA1: a reader answering false for every name; asserts NOT_RUNNING.
    // TA2: only a read that positively sees no pass running may let the re-kick restart measurement.
    // TA3: I-AM-6 (NOT_RUNNING only on three false reads); L2a.
    @Test
    fun `all three names reading false is NOT_RUNNING`() {
        assertEquals(BackfillRunState.NOT_RUNNING, read { false })
    }

    // TA1: for each of the three names in turn, that name reads true and the others read false; asserts RUNNING.
    // TA2: returning to the app never cancels a pass it can see running, on whichever name the pass runs.
    // TA3: I-AM-6; L2a ("never cancels a pass it can see running").
    @Test
    fun `any one name reading true is RUNNING`() {
        for (running in names) {
            assertEquals("running on $running", BackfillRunState.RUNNING, read { name -> name == running })
        }
    }

    // TA1: for each name in turn reading true, the other two throw; asserts RUNNING (a positive sighting is not undone by
    //      another name's failure), whichever order the reads happen in.
    // TA2: a pass that is plainly running is left alone even when WorkManager is flaky on another name.
    // TA3: I-AM-6; section 4a ("RUNNING if any name reads true").
    @Test
    fun `a true read wins over a throwing read on another name`() {
        for (running in names) {
            val state = read { name ->
                if (name == running) true else throw IllegalStateException("unreadable $name")
            }
            assertEquals("running on $running, others throw", BackfillRunState.RUNNING, state)
        }
    }

    // TA1: a reader that throws for every name, and one that throws for one name while the rest read false; asserts
    //      UNKNOWN each time and never NOT_RUNNING.
    // TA2: when the app cannot tell whether measurement is running it does nothing (fail closed).
    // TA3: I-AM-6 (UNKNOWN is never treated as NOT_RUNNING); F-AM-12 a.
    @Test
    fun `a throwing read with none true is UNKNOWN`() {
        assertEquals(BackfillRunState.UNKNOWN, read { throw IllegalStateException("WorkManager unreadable") })
        for (broken in names) {
            val state = read { name -> if (name == broken) throw IllegalStateException("unreadable") else false }
            assertEquals("$broken throws, others false", BackfillRunState.UNKNOWN, state)
        }
    }

    // TA1: a reader that never returns, with a 100 ms bound; asserts UNKNOWN, returned within seconds (not hung).
    // TA2: a stuck WorkManager read cannot stall the foreground leg or be mistaken for "idle".
    // TA3: I-AM-6; section 4a ("one that exceeds the status poll's own bound"); F-AM-12 a.
    @Test
    fun `a read that never returns within the bound is UNKNOWN`() {
        val started = System.nanoTime()
        val state = read(timeoutMs = shortBoundMs) { awaitCancellation() }
        val elapsedMs = (System.nanoTime() - started) / 1_000_000
        assertEquals(BackfillRunState.UNKNOWN, state)
        assertTrue("returned within the bound, took ${elapsedMs}ms", elapsedMs < 4_000)
    }

    // TA1: one name reads true at once while another never returns, with a 100 ms bound; asserts RUNNING (a sighting
    //      made before the bound is kept).
    // TA2: a pass that is plainly running is left alone even when WorkManager is slow on another name.
    // TA3: I-AM-6; section 4a.
    @Test
    fun `a true read before the bound wins over a read that never returns`() {
        val state = read(timeoutMs = shortBoundMs) { name ->
            if (name == BackfillWorkerInitializer.WORK_NAME) true else awaitCancellation()
        }
        assertEquals(BackfillRunState.RUNNING, state)
    }

    // TA1: a reader that throws CancellationException; asserts the same exception type propagates and no state is returned.
    // TA2: when the foreground leg's scope is cancelled, the read stops rather than swallowing the cancellation into UNKNOWN.
    // TA3: structured-concurrency discipline (isBackfillRunning's own CancellationException rethrow); section 4a.
    @Test
    fun `cancellation propagates and is not read as UNKNOWN`() {
        try {
            read { throw CancellationException("scope cancelled") }
            fail("a CancellationException from the reader must propagate")
        } catch (expected: CancellationException) {
            // propagated
        }
    }

    // TA1: a recording reader; asserts it was asked for exactly the periodic anchor and the two continuation slots,
    //      each once, when none reads true.
    // TA2: a pass running under any of its three work names is seen; none is missed and none is invented.
    // TA3: section 4a ("a three-valued read of the three work names"); BackfillWorkerInitializer.isBackfillRunning's name set.
    @Test
    fun `the reader is asked for exactly the three unique work names`() {
        val asked = Collections.synchronizedList(mutableListOf<String>())
        read { name -> asked += name; false }
        assertEquals(3, asked.size)
        assertEquals(names.toSet(), asked.toSet())
        assertEquals("the three names are distinct", 3, names.toSet().size)
    }
}
