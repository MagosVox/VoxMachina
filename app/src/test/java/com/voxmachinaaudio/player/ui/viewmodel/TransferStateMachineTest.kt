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

package com.voxmachinaaudio.player.ui.viewmodel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger

/**
 * [TransferStateMachine] — the single-flight state machine under the playlist transfer (Rite of the
 * Borne Scroll, §5.6, §7 G2 Tests; I11, S12, S13). Plain JVM: no Android, no coroutines.
 * `memory/completed/campaign_rite_of_the_borne_scroll.md`.
 */
class TransferStateMachineTest {

    private val summary = TransferSummary.Import(emptyList())
    private val other = TransferSummary.PickerUnavailable(TransferKind.EXPORT)

    /**
     * TA1: Calls `tryStart(3)` on a fresh machine and reads the state.
     * TA2: Tapping Export or Import with nothing else going on starts the transfer and shows "0 of 3"
     *   at once — before the first file is touched.
     * TA3: Preserves I11 (a transfer starts only from Idle) and S12 (the claim is made synchronously, on
     *   the calling thread, so the state is Working the instant the call returns).
     */
    @Test
    fun `tryStart from idle claims working at zero of total`() {
        val m = TransferStateMachine()
        assertEquals(TransferState.Idle, m.state.value)
        assertTrue(m.tryStart(3))
        assertEquals(TransferState.Working(0, 3), m.state.value)
    }

    /**
     * TA1: Starts a run, advances its progress, then calls `tryStart` again; later finishes the run and
     *   calls `tryStart` from Done; compares the state and the return value each time.
     * TA2: A second tap on Export or Import while one is running — or while the last run's summary is
     *   still on screen — starts nothing: the running count does not reset and the summary is not lost.
     * TA3: Preserves I11 ("a launch from Working or Done is refused"; "a Done summary must be dismissed
     *   before the next transfer starts") and §5.6 single-flight.
     */
    @Test
    fun `tryStart is refused from working and from done and leaves the state unchanged`() {
        val m = TransferStateMachine()
        m.tryStart(5)
        m.progress(2, 5)
        assertFalse(m.tryStart(9))
        assertEquals(TransferState.Working(2, 5), m.state.value)

        m.finish(summary)
        assertFalse(m.tryStart(9))
        assertEquals(TransferState.Done(summary), m.state.value)

        m.dismiss()
        assertTrue("from Idle again, a new run may start", m.tryStart(9))
        assertEquals(TransferState.Working(0, 9), m.state.value)
    }

    /**
     * TA1: Launches 16 threads released at one instant, each calling `tryStart`; counts the winners.
     * TA2: A frantic double (or triple) tap, even across threads, starts exactly one export — never two
     *   runs writing the same files.
     * TA3: Preserves I11 ("at most one transfer is ever Working") and S12 (compare-and-set, not a
     *   check-then-set).
     */
    @Test
    fun `only one of many racing tryStart calls wins`() {
        val m = TransferStateMachine()
        val gate = CountDownLatch(1)
        val winners = AtomicInteger()
        val threads = List(16) {
            Thread {
                gate.await()
                if (m.tryStart(4)) winners.incrementAndGet()
            }.also { it.start() }
        }
        gate.countDown()
        threads.forEach { it.join() }
        assertEquals(1, winners.get())
        assertEquals(TransferState.Working(0, 4), m.state.value)
    }

    /**
     * TA1: Calls `progress` during a run, then before any run and after the run finished.
     * TA2: The "Writing N of M" the listener watches advances with each finished file, and a late
     *   progress report from a finished or never-started run cannot resurrect the working display.
     * TA3: Preserves §5.6 (`Working(done, total)` is fed by the transfer's `onProgress`) and I11 (only a
     *   Working run is advanced).
     */
    @Test
    fun `progress advances working and is ignored from any other state`() {
        val m = TransferStateMachine()
        assertFalse(m.progress(1, 2))
        assertEquals(TransferState.Idle, m.state.value)

        m.tryStart(2)
        assertTrue(m.progress(1, 2))
        assertEquals(TransferState.Working(1, 2), m.state.value)
        assertTrue(m.progress(2, 2))
        assertEquals(TransferState.Working(2, 2), m.state.value)

        m.finish(summary)
        assertFalse(m.progress(0, 2))
        assertEquals(TransferState.Done(summary), m.state.value)
    }

    /**
     * TA1: Finishes a Working run; then calls `finish` from Done and from Idle.
     * TA2: When a transfer ends, the summary appears and stays; a stray second ending cannot swap the
     *   listener's summary for a different one, nor conjure one from nothing.
     * TA3: Preserves §5.6 ("`Done(Summary)`" until dismissed) and S13 (the run always ends in a summary).
     */
    @Test
    fun `finish moves working to done and is ignored elsewhere`() {
        val m = TransferStateMachine()
        assertFalse(m.finish(summary))
        assertEquals(TransferState.Idle, m.state.value)

        m.tryStart(1)
        assertTrue(m.finish(summary))
        assertEquals(TransferState.Done(summary), m.state.value)
        assertFalse(m.finish(other))
        assertEquals(TransferState.Done(summary), m.state.value)
    }

    /**
     * TA1: Dismisses from Done, then from Idle and from Working.
     * TA2: Pressing OK on the summary returns the tab to normal; pressing it can never cancel a run that is
     *   still writing.
     * TA3: Preserves §5.6 ("dismissal resets it to Idle") and I11 (a Working run is never reset by a dismissal).
     */
    @Test
    fun `dismiss resets done to idle and only done`() {
        val m = TransferStateMachine()
        assertFalse(m.dismiss())
        m.tryStart(2)
        assertFalse(m.dismiss())
        assertEquals(TransferState.Working(0, 2), m.state.value)
        m.finish(summary)
        assertTrue(m.dismiss())
        assertEquals(TransferState.Idle, m.state.value)
    }

    /**
     * TA1: Calls `abandon` from Working, then from Done and from Idle.
     * TA2: If a transfer is cancelled (the screen's owner is torn down) the working display ends rather than
     *   hanging forever, yet an unread summary is never discarded by a stray abandon.
     * TA3: Preserves S3/S13 ("CancellationException -> reset to Idle"; the machine never stays Working).
     */
    @Test
    fun `abandon resets only a working run`() {
        val m = TransferStateMachine()
        assertFalse(m.abandon())
        m.tryStart(2)
        assertTrue(m.abandon())
        assertEquals(TransferState.Idle, m.state.value)

        m.tryStart(2)
        m.finish(summary)
        assertFalse(m.abandon())
        assertEquals(TransferState.Done(summary), m.state.value)
    }

    /**
     * TA1: Calls `tryReport` from Idle, then from Done and from Working.
     * TA2: A transfer that cannot even begin (the system picker is missing, the service is not ready) tells the
     *   listener so in a summary — and that notice never replaces a summary not yet read or interrupts a run.
     * TA3: Preserves S6/S16 (typed refusals, never silence) and I11 (only Idle accepts a new state).
     */
    @Test
    fun `tryReport publishes a refusal only from idle`() {
        val m = TransferStateMachine()
        assertTrue(m.tryReport(other))
        assertEquals(TransferState.Done(other), m.state.value)
        assertFalse(m.tryReport(summary))
        assertEquals(TransferState.Done(other), m.state.value)

        m.dismiss()
        m.tryStart(1)
        assertFalse(m.tryReport(summary))
        assertEquals(TransferState.Working(0, 1), m.state.value)
    }
}
