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

package com.voxmachinaaudio.player.data.loudness

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/**
 * A test-only stand-in for [android.os.Process] whose `setThreadPriority(int)` runs [onSet]. [BoundedCallPool] restores
 * the pool thread's priority in its `finally`, AFTER the delivering compare-and-set and BEFORE the future completes: the
 * only point between the two where a test can hold the pool thread, which is what makes the C6 race deterministic.
 */
@Implements(android.os.Process::class)
class HookedProcessShadow {
    companion object {
        @Volatile
        @JvmField
        var onSet: ((Int) -> Unit)? = null

        @JvmStatic
        @Implementation
        fun myTid(): Int = 1

        @JvmStatic
        @Implementation
        fun getThreadPriority(tid: Int): Int = 0

        @JvmStatic
        @Implementation
        fun setThreadPriority(priority: Int) {
            onSet?.invoke(priority)
        }
    }
}

/**
 * Rite of the Released Measure, G3a trimmed, cure C6: an interrupt that races a DELIVERED result no longer drops it.
 *
 * The race, made deterministic: the task returns and the pool thread wins the delivering compare-and-set, then is held in
 * its priority-restore step (the [HookedProcessShadow] hook), so the future is not yet complete. The caller's `cancelled`
 * callback waits for that moment, interrupts its own thread and reports cancelled: [BoundedCallPool.call] therefore enters
 * its abandon-or-deliver step with the state already DELIVERED, the interrupt pending, and the future incomplete (so a
 * plain `future.get()` would throw InterruptedException and the old code would report Cancelled). The helper releases the
 * pool thread only once the caller is parked in the wait. Every wait is `await(10 s)` or a yield-spin that returns at once
 * on the passing path.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], shadows = [HookedProcessShadow::class])
class BoundedCallPoolDeliveredInterruptTest {

    private companion object {
        const val WAIT_S = 10L
        const val RESTORE_PRIORITY = 0 // HookedProcessShadow.getThreadPriority returns 0; the task runs at 5
    }

    @After
    fun tearDown() {
        HookedProcessShadow.onSet = null
    }

    // TA1: a task that returns 42; the pool thread is held between its delivering CAS and the future's completion, and the
    //      caller is interrupted and reports cancelled at exactly that point; asserts the outcome is Completed(42) (not
    //      Cancelled), discardLate was never called, the caller's interrupt flag is restored, and the permit returns.
    // TA2: a worker shut down at the instant its measurement finishes still commits that finished measurement, and still
    //      knows it was interrupted.
    // TA3: C6 (an interrupt racing a DELIVERED result is not allowed to drop it; the wait is uninterruptible and the
    //      interrupt restored).
    @Test
    fun `an interrupt racing a delivered result delivers it as Completed, restores the flag, and never discards`() {
        val pool = BoundedCallPool(poolSize = 1, closeThreads = 1, closeQueueCap = 1, waitSliceMs = 5L)
        val atDelivered = CountDownLatch(1)
        val proceed = CountDownLatch(1)
        HookedProcessShadow.onSet = { p ->
            if (p == RESTORE_PRIORITY) { // the restore in the pool thread's finally: the CAS is already won
                atDelivered.countDown()
                proceed.await()
            }
        }
        val selfInterrupted = AtomicBoolean(false)
        val first = AtomicBoolean(true)
        val discarded = AtomicInteger(0)
        val outcome = AtomicReference<BoundedOutcome<Int>?>(null)
        val flagAfter = AtomicBoolean(false)
        val done = CountDownLatch(1)

        val caller = thread(isDaemon = true, name = "c6-caller") {
            outcome.set(
                pool.call<Int>(
                    ceilingNs = Long.MAX_VALUE,
                    cancelled = {
                        if (first.getAndSet(false)) {
                            atDelivered.await()
                            Thread.currentThread().interrupt()
                            selfInterrupted.set(true)
                            true
                        } else {
                            false
                        }
                    },
                    discardLate = { discarded.incrementAndGet() },
                    threadPriority = 5,
                ) { 42 },
            )
            flagAfter.set(Thread.currentThread().isInterrupted)
            done.countDown()
        }

        // Release the pool thread once the caller is parked in the delivered-result wait (or, with the old code, has
        // already left, in which case the assertions below fail on the outcome rather than hang).
        val deadline = System.nanoTime() + WAIT_S * 1_000_000_000L
        while (!(selfInterrupted.get() && caller.state == Thread.State.WAITING) && done.count != 0L) {
            if (System.nanoTime() > deadline) { proceed.countDown(); fail("the caller never reached the delivered-result wait") }
            Thread.yield()
        }
        proceed.countDown()
        assertTrue(done.await(WAIT_S, TimeUnit.SECONDS))

        val o = outcome.get()
        assertTrue("delivered, not dropped as Cancelled: $o", o is BoundedOutcome.Completed<*>)
        assertEquals(42, (o as BoundedOutcome.Completed<Int>).value)
        assertTrue("the interrupt flag is restored for the caller", flagAfter.get())
        assertEquals("a delivered result is never discarded", 0, discarded.get())
        val permits = System.nanoTime() + WAIT_S * 1_000_000_000L
        while (pool.freePermits != 1) {
            if (System.nanoTime() > permits) fail("permit never returned")
            Thread.yield()
        }
    }
}
