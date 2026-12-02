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

package com.voxmachinaaudio.player.audio.dsd

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Rite of the Unfolded Descent, F-AUG-1 ("Lock both steps"): the PRIMITIVE-level proof of the hazard and of the lock the bridge's join arm now takes. The bridge's own arm is driven in
 * `DsdReservoirReachRigTest`; here the same two steps (the swappable's `stageContinuation`, then the host's `stage`, then the refusal's withdrawal `cancelContinuation(closeReader = false)`) are run on the
 * shared [JoinScene], with the seek's cancel (`cancelContinuation()`, closeReader = true) placed between them by LATCHES and thread states, never by time.
 * Each test carries TA1, TA2, TA3 per Doctrine/test_attestation_charter.md.
 */
class DsdJoinStageExclusionTest {

    // TA1: NEGATIVE CONTROL, the pre-cure interleaving, unlocked. The host has been vetoed by a seek (it will refuse the ticket). The two steps run in the bridge's order WITHOUT the commit exclusion, with the seek's
    //      `sw.cancelContinuation()` between them: the cancel succeeds and CLOSES B's reader (closeCount 1) before the host refuses and the withdrawal runs, so the legacy fallback that follows would be built over a closed reader.
    // TA2: this is the audible defect: about 12 ms of the next track, then a skipped track the queue believes it played.
    // TA3: the Scrutator-Augment finding F-AUG-1 (11.22): the two stage steps were not one hold of the swappable's exclusion. This test documents that the hazard is real at the primitive, which is what the cure's lock closes.
    @Test
    fun `without the exclusion a seeks cancel between the two stage steps closes the incoming reader`() {
        val s = JoinScene()
        s.start()
        try {
            val b = s.bReader()
            val ticket = s.ticket(b)
            s.host.vetoForSeek()
            assertTrue(s.sw.stageContinuation(ticket, 500L, JoinScale.GENERATION, { s.generation.get() }, {}, null))   // step 1
            assertTrue("the seek's cancel (closeReader = true) lands between the steps", s.sw.cancelContinuation())
            assertFalse("step 2: the vetoed host refuses", s.host.stage(ticket))
            s.sw.cancelContinuation(closeReader = false)                                                         // the withdrawal
            assertEquals("B's reader was closed by the seek, under the bridge: the legacy build would run over it", 1, b.closeCount)
        } finally {
            s.close()
        }
    }

    // TA1: the CURE's primitive. The same steps run inside ONE `sw.withCommitExcluded { }` on thread X; between the steps X waits (bounded, by thread state) until the seek's cancel on thread C is BLOCKED on the swappable's lock.
    //      C then finds nothing to cancel (true) without closing anything: closeCount stays 0.
    // TA2: a listener's seek during the staging of the next track can no longer cut that track's head: the incoming reader survives the refusal whole for the legacy hand-over.
    // TA3: the Regent's ruling "Lock both steps" (11.22 item 1); the swappable's documented lock order (caller lock, pendingLock, ticket monitor) and `withCommitExcluded`'s KDoc ("inside this block the pending slot cannot be committed
    //      or cancelled by anyone else"). The same pendingLock guards the consumer's dead-continuation resolve, so the competitor is representative of both.
    @Test
    fun `inside the exclusion a seeks cancel waits and the refused stage withdraws a ticket the bridge still owns`() {
        val s = JoinScene()
        s.start()
        try {
            val b = s.bReader()
            val ticket = s.ticket(b)
            s.host.vetoForSeek()
            val failure = AtomicReference<Throwable?>(null)
            val between = CountDownLatch(1)
            val cancelResult = AtomicReference<Boolean?>(null)
            val cancelThread = Thread({ cancelResult.set(s.sw.cancelContinuation()) }, "seek-cancel")
            val stager = Thread({
                try {
                    s.sw.withCommitExcluded {
                        assertTrue(s.sw.stageContinuation(ticket, 500L, JoinScale.GENERATION, { s.generation.get() }, {}, null))   // step 1
                        between.countDown()
                        cancelThread.start()
                        awaitCondition("the seek's cancel is waiting on the swappable's lock") { cancelThread.state == Thread.State.BLOCKED }
                        assertEquals("nothing closed B's reader between the steps", 0, b.closeCount)
                        if (!s.host.stage(ticket)) s.sw.cancelContinuation(closeReader = false)                                  // step 2 and the withdrawal
                        else throw AssertionError("the vetoed host accepted the ticket")
                    }
                } catch (t: Throwable) {
                    failure.set(t)
                }
            }, "stager")
            stager.start()
            assertTrue(between.await(5, TimeUnit.SECONDS))
            stager.join(10_000)
            cancelThread.join(10_000)
            assertFalse(stager.isAlive)
            assertFalse(cancelThread.isAlive)
            failure.get()?.let { throw it }
            assertEquals("the seek's cancel, run after the block, found nothing to cancel", true, cancelResult.get())
            assertEquals("ticket withdrawn, not cancelled with a close", DsdContinuationTicket.State.DEAD, ticket.state)
            assertFalse(s.sw.hasPendingSwap)
            assertEquals("the reader is intact for the legacy build", 0, b.closeCount)
        } finally {
            s.close()
        }
    }
}
