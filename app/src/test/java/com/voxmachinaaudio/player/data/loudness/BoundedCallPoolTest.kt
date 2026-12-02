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

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/**
 * Rite of the Released Measure, G3a (`memory/proposed/campaign_rite_of_the_released_measure.md` section 6c, "Every
 * blocking call ends"): [BoundedCallPool] on its own, with no decoder in the way. Robolectric only so that the pool's
 * `android.util.Log` calls are shadowed.
 *
 * Every test is deterministic and fast: the ceiling is measured on an injected clock that the blocked task itself
 * advances (so the caller sees the ceiling pass on its next wait slice, and no real seconds are waited), tasks block on
 * latches the test releases, and the wait slice is 5 ms. The only bounded waits are latch `await(10 s)` and a yield-spin
 * on the pool's permit count, both of which return at once on the passing path and exist to fail rather than hang.
 *
 * Proof lines: I20 (a blocking call releases its caller at the ceiling or on cancel; a late return is handed to
 * `discardLate` and never published; a rejected call is never started), the exactly-once rule of the delivered/abandoned
 * compare-and-set, and the capped close executor.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class BoundedCallPoolTest {

    private companion object {
        const val CEILING_NS = 5_000_000_000L
        const val WAIT_S = 10L
    }

    private class Clock {
        private val ns = AtomicLong(0L)
        fun advanceMs(ms: Long) { ns.addAndGet(ms * 1_000_000L) }
        val reader: () -> Long = { ns.get() }
    }

    private fun pool(
        clock: Clock,
        size: Int = 2,
        closeThreads: Int = 1,
        closeCap: Int = 1,
    ) = BoundedCallPool(
        poolSize = size, closeThreads = closeThreads, closeQueueCap = closeCap, nanoTime = clock.reader, waitSliceMs = 5L,
    )

    /** Yield-spin to a bounded deadline; never sleeps. Fails the test if [cond] never holds. */
    private fun awaitTrue(what: String, cond: () -> Boolean) {
        val deadline = System.nanoTime() + WAIT_S * 1_000_000_000L
        while (!cond()) {
            if (System.nanoTime() > deadline) fail("never held: $what")
            Thread.yield()
        }
    }

    // TA1: a task returning 42 and, separately, one throwing IllegalStateException, through call(); asserts Completed(42)
    //      and Failed carrying the same exception instance, and that every permit is back after each.
    // TA2: a healthy open or read is delivered untouched, and an open that errors reports its error to the caller, which
    //      charges it as the file's own fault; the pool is never left short of a permit by either.
    // TA3: I20 (completion and the failure rethrow path); the permit is released before the future completes.
    @Test
    fun `a task that returns is Completed and one that throws is Failed, each returning its permit`() {
        val p = pool(Clock())

        val ok = p.call<Int>(CEILING_NS, { false }) { 42 }
        assertTrue(ok is BoundedOutcome.Completed)
        assertEquals(42, (ok as BoundedOutcome.Completed).value)
        assertEquals(2, p.freePermits)

        val boom = IllegalStateException("provider exploded")
        val failed = p.call<Int>(CEILING_NS, { false }) { throw boom }
        assertTrue(failed is BoundedOutcome.Failed)
        assertSame(boom, (failed as BoundedOutcome.Failed).error)
        assertEquals(2, p.freePermits)
    }

    // TA1: a task that returns null and a task whose Failed error is an Error subclass; asserts Completed(null) and Failed
    //      with that Error (the caller, not the pool, decides what an Error means).
    // TA2: a provider that legitimately answers "nothing" is not mistaken for a stall.
    // TA3: I20 (null is a legitimate result; Failed carries any Throwable).
    @Test
    fun `a null result is Completed and an Error is carried by Failed`() {
        val p = pool(Clock())

        val none = p.call<String?>(CEILING_NS, { false }) { null }
        assertTrue(none is BoundedOutcome.Completed)
        assertNull((none as BoundedOutcome.Completed).value)

        val err = StackOverflowError("native-shaped")
        val failed = p.call<Int>(CEILING_NS, { false }) { throw err }
        assertSame(err, (failed as BoundedOutcome.Failed).error)
        assertEquals(2, p.freePermits)
    }

    // TA1: a task that advances the injected clock past the 5 s ceiling and blocks on a latch; asserts TimedOut while the
    //      task is still blocked, the abandon token set, the permit still held; then releases the latch and asserts
    //      discardLate received the late value exactly once and the permit came back.
    // TA2: a provider that never answers releases the scan at the ceiling; whatever it eventually builds is closed by
    //      the discard hook and never reaches a later track.
    // TA3: I20 (ceiling release; a late return is closed and never published).
    @Test
    fun `a task past its ceiling is TimedOut, and its late value goes to discardLate once and returns the permit`() {
        val clock = Clock()
        val p = pool(clock)
        val gate = CountDownLatch(1)
        val discarded = LinkedBlockingQueue<String>()
        val token = AtomicReference<AbandonToken>()

        val outcome = p.call<String>(CEILING_NS, { false }, discardLate = { discarded.add(it) }) { t ->
            token.set(t)
            clock.advanceMs(6_000)
            gate.await()
            "late"
        }

        assertSame(BoundedOutcome.TimedOut, outcome)
        assertEquals("the stranded task still holds its permit", 1, p.freePermits)
        assertTrue("the task was told it is abandoned", token.get().isAbandoned)
        assertEquals("not discarded while it has not returned", 1, gate.count)
        assertTrue(discarded.isEmpty())

        gate.countDown()
        assertEquals("late", discarded.poll(WAIT_S, TimeUnit.SECONDS))
        awaitTrue("permit returned") { p.freePermits == 2 }
        assertTrue("discarded exactly once", discarded.isEmpty())
    }

    // TA1: a task under its ceiling (the clock never advances) that returns; asserts Completed, never TimedOut, however
    //      many wait slices pass; the task here blocks briefly on a latch the test releases from another thread.
    // TA2: a slow-but-alive provider that answers inside the ceiling is measured, not parked.
    // TA3: I20 (the ceiling is the only thing that times a call out; slices alone never do).
    @Test
    fun `a slow task inside its ceiling is Completed across many wait slices`() {
        val p = pool(Clock())
        val entered = CountDownLatch(1)
        val gate = CountDownLatch(1)
        val releaser = thread(isDaemon = true) { entered.await(); gate.countDown() }

        val outcome = p.call<Int>(CEILING_NS, { false }) { entered.countDown(); gate.await(); 9 }

        releaser.join(WAIT_S * 1_000)
        assertTrue(outcome is BoundedOutcome.Completed)
        assertEquals(9, (outcome as BoundedOutcome.Completed).value)
    }

    // TA1: a task that sets the caller's cancel flag and blocks; asserts Cancelled while the task is still blocked (the
    //      release is the cancel, not the task's return), the token abandoned, then that the late value is discarded
    //      exactly once after the latch opens.
    // TA2: a supersession releases the scan within one wait slice even if the provider is stuck.
    // TA3: I20 (cancel releases at once; a late return is discarded).
    @Test
    fun `a cancel flag releases the caller with Cancelled within the wait slices and the late value is discarded once`() {
        val p = pool(Clock())
        val cancel = AtomicBoolean(false)
        val gate = CountDownLatch(1)
        val discarded = LinkedBlockingQueue<String>()
        val token = AtomicReference<AbandonToken>()

        val outcome = p.call<String>(CEILING_NS, { cancel.get() }, discardLate = { discarded.add(it) }) { t ->
            token.set(t)
            cancel.set(true)
            gate.await()
            "late"
        }

        assertSame(BoundedOutcome.Cancelled, outcome)
        assertEquals("returned while the task was still blocked", 1, gate.count)
        assertTrue(token.get().isAbandoned)

        gate.countDown()
        assertEquals("late", discarded.poll(WAIT_S, TimeUnit.SECONDS))
        awaitTrue("permit returned") { p.freePermits == 2 }
        assertTrue(discarded.isEmpty())
    }

    // TA1: the pool thread interrupts the waiting caller thread and blocks; asserts Cancelled and that the caller's
    //      interrupt flag is set on return (restored), then clears it so the test thread is clean.
    // TA2: a worker whose thread is interrupted at shutdown ends its wait as a cancel and still tells its own caller
    //      that it was interrupted.
    // TA3: I20 (an InterruptedException in the sliced wait is a cancel; the interrupt flag is restored).
    @Test
    fun `an interrupt of the waiting thread is Cancelled and the interrupt flag is restored`() {
        val p = pool(Clock())
        val caller = Thread.currentThread()
        val gate = CountDownLatch(1)
        val discarded = LinkedBlockingQueue<String>()
        try {
            val outcome = p.call<String>(CEILING_NS, { false }, discardLate = { discarded.add(it) }) {
                caller.interrupt()
                gate.await()
                "late"
            }

            assertSame(BoundedOutcome.Cancelled, outcome)
            assertTrue("the interrupt flag is restored for the caller", Thread.currentThread().isInterrupted)
        } finally {
            Thread.interrupted() // clear
        }

        gate.countDown()
        assertEquals("late", discarded.poll(WAIT_S, TimeUnit.SECONDS))
        awaitTrue("permit returned") { p.freePermits == 2 }
    }

    // TA1: a pool of two with both permits held by latch-blocked calls on helper threads; asserts a third call is Rejected
    //      at once (while the holders are still blocked) and its task body never runs; then releases the holders and
    //      asserts a healthy call is Completed.
    // TA2: a scan that finds every pool thread stranded gets no verdict on the track and moves on; once threads are free
    //      again the next track is measured normally.
    // TA3: I20 (a hand-off, never a queue; a rejected call is never started and charges nothing).
    @Test
    fun `a full pool Rejects the next call at once without running it, and a healthy call after release Completes`() {
        val p = pool(Clock())
        val entered = CountDownLatch(2)
        val gate = CountDownLatch(1)
        val results = LinkedBlockingQueue<BoundedOutcome<Int>>()
        val holders = List(2) {
            thread(isDaemon = true) {
                results.add(p.call<Int>(CEILING_NS, { false }) { entered.countDown(); gate.await(); 7 })
            }
        }
        assertTrue(entered.await(WAIT_S, TimeUnit.SECONDS))
        assertEquals(0, p.freePermits)

        val ran = AtomicBoolean(false)
        val rejected = p.call<Int>(CEILING_NS, { false }) { ran.set(true); 1 }

        assertSame(BoundedOutcome.Rejected, rejected)
        assertFalse("a rejected task never starts", ran.get())
        assertEquals("holders were still blocked when Rejected returned", 1, gate.count)

        gate.countDown()
        holders.forEach { it.join(WAIT_S * 1_000) }
        repeat(2) {
            val r = results.poll(WAIT_S, TimeUnit.SECONDS)
            assertTrue(r is BoundedOutcome.Completed)
        }
        awaitTrue("permits back") { p.freePermits == 2 }

        val healthy = p.call<Int>(CEILING_NS, { false }) { 5 }
        assertTrue(healthy is BoundedOutcome.Completed)
        assertEquals(5, (healthy as BoundedOutcome.Completed).value)
    }

    // TA1: a stranded (timed-out) task holds its permit for as long as it is blocked; with a pool of one, a second call is
    //      Rejected while it is stranded and Completed once it is released.
    // TA2: the pool's loss is bounded and visible: a stranded thread costs exactly one permit and no more.
    // TA3: I20 / F9 (a stranded task keeps its permit; nothing queues behind it).
    @Test
    fun `a stranded task keeps its permit and a pool of one then Rejects until it returns`() {
        val clock = Clock()
        val p = pool(clock, size = 1)
        val gate = CountDownLatch(1)

        assertSame(
            BoundedOutcome.TimedOut,
            p.call<Int>(CEILING_NS, { false }) { clock.advanceMs(6_000); gate.await(); 1 },
        )
        assertEquals(0, p.freePermits)
        assertSame(BoundedOutcome.Rejected, p.call<Int>(CEILING_NS, { false }) { 2 })

        gate.countDown()
        awaitTrue("permit returned") { p.freePermits == 1 }
        assertTrue(p.call<Int>(CEILING_NS, { false }) { 3 } is BoundedOutcome.Completed)
    }

    // TA1: closeThreads 1 and queue cap 1; the first close blocks on a latch, the second queues, the third and fourth
    //      overflow; asserts no call throws, the overflowed closes never run, and after release exactly the first and
    //      second ran (a marker close queued afterwards proves the queue held nothing else).
    // TA2: when closes pile up behind a stranded one the leak is bounded by the cap: the surplus closes are dropped, and
    //      the scan thread is never blocked by them.
    // TA3: I20 (closeAsync never throws and never awaits; the leak bound is closeThreads + queue cap).
    @Test
    fun `closeAsync drops the overflow beyond the cap, never throws, and never blocks the caller`() {
        val p = pool(Clock(), closeThreads = 1, closeCap = 1)
        val running = CountDownLatch(1)
        val gate = CountDownLatch(1)
        val ran = ConcurrentLinkedQueue<String>()

        p.closeAsync("first") { running.countDown(); gate.await(); ran.add("first") }
        assertTrue(running.await(WAIT_S, TimeUnit.SECONDS))
        p.closeAsync("second") { ran.add("second") }
        p.closeAsync("third") { ran.add("third") }
        p.closeAsync("fourth") { ran.add("fourth") }
        assertTrue("nothing ran while the first close was stuck", ran.isEmpty())

        gate.countDown()
        awaitTrue("second ran") { "second" in ran }
        val marker = CountDownLatch(1)
        p.closeAsync("marker") { marker.countDown() }
        assertTrue(marker.await(WAIT_S, TimeUnit.SECONDS))

        assertEquals(listOf("first", "second"), ran.toList())
    }

    // TA1: a close that throws; asserts closeAsync does not throw and that a close queued after it still runs.
    // TA2: a descriptor whose close errors is logged, not fatal; the next close is not lost.
    // TA3: I20 (closeAsync never throws; a failing close does not poison the executor).
    @Test
    fun `a close that throws is swallowed and the next close still runs`() {
        val p = pool(Clock(), closeThreads = 1, closeCap = 2)
        val after = CountDownLatch(1)

        p.closeAsync("boom") { throw IllegalStateException("close failed") }
        p.closeAsync("after") { after.countDown() }

        assertTrue(after.await(WAIT_S, TimeUnit.SECONDS))
    }

    // TA1: the caller's cancel hook, on its first call, waits until the task has finished and delivered (the permit is
    //      back) and then reports cancelled; asserts the outcome is Completed with the task's value, and discardLate is
    //      never called (a result that wins the race with the abandonment is delivered, not dropped).
    // TA2: a measurement that finished the instant the listener skipped is kept, not thrown away and not closed twice.
    // TA3: I20 (the delivered/abandoned compare-and-set: delivered exactly once, discarded zero times).
    @Test
    fun `a result that finishes before the abandonment is delivered once and never discarded`() {
        val p = pool(Clock())
        val discards = AtomicInteger(0)
        val checks = AtomicInteger(0)

        val outcome = p.call<String>(
            CEILING_NS,
            cancelled = {
                if (checks.getAndIncrement() == 0) {
                    awaitTrue("task finished and delivered") { p.freePermits == 2 }
                    true
                } else {
                    false
                }
            },
            discardLate = { discards.incrementAndGet() },
        ) { "v" }

        assertTrue(outcome is BoundedOutcome.Completed)
        assertEquals("v", (outcome as BoundedOutcome.Completed).value)
        assertEquals(0, discards.get())
    }

    // TA1: 200 calls whose task sets the cancel flag and returns at once, so the task's finish and the caller's abandon
    //      race for real; for every iteration asserts the result is delivered XOR discarded: Completed implies zero
    //      discards, Cancelled implies exactly one.
    // TA2: whichever side wins the race, no measurement is both kept and closed, and none is neither.
    // TA3: I20 (exactly-once, never both).
    @Test
    fun `under a real race a result is delivered exactly once or discarded exactly once, never both`() {
        val p = pool(Clock())
        var delivered = 0
        var discarded = 0
        repeat(200) {
            val cancel = AtomicBoolean(false)
            val discards = AtomicInteger(0)
            val outcome = p.call<Int>(CEILING_NS, { cancel.get() }, discardLate = { discards.incrementAndGet() }) {
                cancel.set(true)
                7
            }
            awaitTrue("permit returned") { p.freePermits == 2 }
            when (outcome) {
                is BoundedOutcome.Completed -> {
                    assertEquals(7, outcome.value)
                    assertEquals("delivered, so never also discarded", 0, discards.get())
                    delivered++
                }
                BoundedOutcome.Cancelled -> {
                    assertEquals("abandoned, so discarded exactly once", 1, discards.get())
                    discarded++
                }
                else -> fail("unexpected outcome $outcome")
            }
        }
        assertEquals(200, delivered + discarded)
    }

    // TA1: an abandoned task whose late result makes discardLate throw, and another whose late return is itself a throw;
    //      asserts neither stops the permit coming back and the pool then serves a healthy call.
    // TA2: a close failure on the late path cannot jam the pool and starve the next track.
    // TA3: I20 (the discard hook and an abandoned task's failure are isolated; the permit is released in finally).
    @Test
    fun `a throwing discard hook or a throwing abandoned task still returns the permit`() {
        val clock = Clock()
        val p = pool(clock)
        val gate1 = CountDownLatch(1)
        val gate2 = CountDownLatch(1)

        assertSame(
            BoundedOutcome.TimedOut,
            p.call<String>(CEILING_NS, { false }, discardLate = { throw IllegalStateException("discard failed") }) {
                clock.advanceMs(6_000); gate1.await(); "late"
            },
        )
        assertSame(
            BoundedOutcome.TimedOut,
            p.call<String>(CEILING_NS, { false }) {
                clock.advanceMs(6_000); gate2.await(); throw IllegalStateException("abandoned task failed")
            },
        )
        assertEquals(0, p.freePermits)

        gate1.countDown()
        gate2.countDown()
        awaitTrue("both permits back") { p.freePermits == 2 }
        assertTrue(p.call<Int>(CEILING_NS, { false }) { 1 } is BoundedOutcome.Completed)
    }
}
