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

import com.voxmachinaaudio.player.audio.PcmFloatSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Rite of the Released Measure, G3a trimmed, cure C1: the split close of [BoundedPcmFloatSource] and the stranded-close
 * lane of [BoundedCallPool]. Proves: [BoundedPcmFloatSource.close] is idempotent; closeUnblock and closeLast each run at
 * most once; with no read in flight closeLast runs INLINE on the caller and only closeUnblock goes to the close lane; after
 * an abandoned read closeUnblock runs on a one-shot daemon thread named `measure-bounded-strand-close`, never on the close
 * lane (even when the lane is full of blocked closes); and past [BoundedCallPool.poolSize] live stranded closes the close
 * is leaked and counted, never thrown.
 *
 * Deterministic: latches, an injected clock the blocked read advances, a 5 ms wait slice; every wait is `await(10 s)` or
 * a yield-spin that returns at once on the passing path; the close lane is drained by a FIFO sentinel (one close thread),
 * never by a sleep.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class BoundedPcmFloatSourceCloseCuresTest {

    private companion object {
        const val CEILING_NS = 5_000_000_000L
        const val WAIT_S = 10L
        const val STRAND = "measure-bounded-strand-close"
    }

    private class Clock {
        private val ns = AtomicLong(0L)
        fun advanceMs(ms: Long) { ns.addAndGet(ms * 1_000_000L) }
        val reader: () -> Long = { ns.get() }
    }

    /** One close thread so a sentinel queued behind a close proves that close has finished. */
    private fun pool(clock: Clock, size: Int = 2, closeCap: Int = 8) = BoundedCallPool(
        poolSize = size, closeThreads = 1, closeQueueCap = closeCap, nanoTime = clock.reader, waitSliceMs = 5L,
    )

    private fun awaitTrue(what: String, cond: () -> Boolean) {
        val deadline = System.nanoTime() + WAIT_S * 1_000_000_000L
        while (!cond()) {
            if (System.nanoTime() > deadline) fail("never held: $what")
            Thread.yield()
        }
    }

    /** Returns once every close queued so far on the (single-thread) close lane has finished. */
    private fun drainCloseLane(p: BoundedCallPool) {
        val done = CountDownLatch(1)
        assertTrue(p.closeAsync("sentinel") { done.countDown() })
        assertTrue(done.await(WAIT_S, TimeUnit.SECONDS))
    }

    private class Inner(private val onRead: (FloatArray, Int) -> Int) : PcmFloatSource {
        override val sampleRateHz = 48_000
        override val channelCount = 2
        override val sourceBitDepth = 16
        override val isExhausted: Boolean get() = false
        override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int = onRead(target, requestedFrames)
        override fun close() {}
    }

    private class Closers {
        val unblock = AtomicInteger(0)
        val last = AtomicInteger(0)
        val unblockThread = AtomicReference<Thread?>(null)
        val lastThread = AtomicReference<Thread?>(null)
        val unblockLatch = CountDownLatch(1)
        val lastLatch = CountDownLatch(1)
        val closeUnblock: () -> Unit = {
            unblockThread.set(Thread.currentThread())
            unblock.incrementAndGet()
            unblockLatch.countDown()
        }
        val closeLast: () -> Unit = {
            lastThread.set(Thread.currentThread())
            last.incrementAndGet()
            lastLatch.countDown()
        }
    }

    private fun source(inner: Inner, c: Closers, p: BoundedCallPool, cancel: AtomicBoolean = AtomicBoolean(false)) =
        BoundedPcmFloatSource(
            inner = inner, pool = p, ceilingNs = CEILING_NS, cancelled = { cancel.get() }, readPriority = null,
            label = "fake", closeUnblock = c.closeUnblock, closeLast = c.closeLast,
        )

    // TA1: a source that never read; close() three times; asserts closeLast ran once and closeUnblock ran once after the
    //      close lane is drained by a FIFO sentinel (so a stray second queued close would have run by then).
    // TA2: a descriptor and a native decimator are each freed once however many times a teardown path calls close().
    // TA3: C1 (close idempotent; each close at most once) on the no-read path.
    @Test
    fun `a double close with no read is a no-op and each close runs once`() {
        val p = pool(Clock())
        val c = Closers()
        val src = source(Inner { _, _ -> 0 }, c, p)

        src.close()
        src.close()
        src.close()
        drainCloseLane(p)

        assertEquals("closeLast once", 1, c.last.get())
        assertEquals("closeUnblock once", 1, c.unblock.get())
    }

    // TA1: a source with no read in flight; close(); asserts closeLast has ALREADY run when close() returns, on the calling
    //      thread (inline), and that closeUnblock runs on the close lane (a measure-bounded-close thread), not on the caller.
    // TA2: freeing the native decimator needs no I/O, so the scan thread does it at once and only the descriptor close,
    //      which may block, is handed off.
    // TA3: C1 (no read: the decimator is freed inline; only the byte-source close goes async).
    @Test
    fun `a close with no read in flight frees the decimator inline on the caller and queues only the byte-source close`() {
        val p = pool(Clock())
        val c = Closers()
        val src = source(Inner { _, _ -> 0 }, c, p)

        src.close()

        assertEquals("closeLast already ran when close() returned", 1, c.last.get())
        assertSame("closeLast ran on the caller thread", Thread.currentThread(), c.lastThread.get())
        assertTrue(c.unblockLatch.await(WAIT_S, TimeUnit.SECONDS))
        val t = c.unblockThread.get()!!
        assertTrue("closeUnblock ran on the close lane, was ${t.name}", t.name.startsWith("measure-bounded-close"))
        assertFalse(t.name == STRAND)
    }

    // TA1: an abandoned (Stalled) read, then close() twice and the read released; asserts closeUnblock ran exactly once in
    //      all, on a thread named measure-bounded-strand-close, and closeLast exactly once, only after the release.
    // TA2: a stalled descriptor is closed once, at the moment the scan gave up on the read, and never again by the later
    //      teardown.
    // TA3: C1 (closeUnblock at most once; the stranded close runs on its own one-shot thread; closeLast at most once).
    @Test
    fun `an abandoned read issues closeUnblock once, on a strand-close thread, however often close is called`() {
        val clock = Clock()
        val p = pool(clock)
        val gate = CountDownLatch(1)
        val c = Closers()
        val src = source(Inner { _, _ -> clock.advanceMs(6_000); gate.await(); 0 }, c, p)

        assertThrows(BoundedCallException.Stalled::class.java) { src.readInterleaved(FloatArray(400), 100) }
        assertTrue(c.unblockLatch.await(WAIT_S, TimeUnit.SECONDS))
        assertEquals("the stranded name", STRAND, c.unblockThread.get()!!.name)
        assertTrue(c.unblockThread.get()!!.isDaemon)

        src.close()
        src.close()
        drainCloseLane(p)
        assertEquals("close() after the abandonment does not issue closeUnblock again", 1, c.unblock.get())
        assertEquals("no decimator close under the in-flight read", 0, c.last.get())

        gate.countDown()
        assertTrue(c.lastLatch.await(WAIT_S, TimeUnit.SECONDS))
        awaitTrue("permits back") { p.freePermits == 2 }
        drainCloseLane(p)
        assertEquals(1, c.last.get())
        assertEquals(1, c.unblock.get())
    }

    // TA1: the close lane (one thread, queue of one) filled with two blocked closes so the lane refuses a third; then an
    //      abandoned read; asserts closeUnblock still runs (on the strand thread) while both lane closes remain blocked.
    // TA2: a descriptor close that hangs on a blocked provider cannot starve the close of another track's stalled read.
    // TA3: C1 (the stranded byte-source close never runs on, and never waits for, the close lane).
    @Test
    fun `a stranded close still runs when the close lane is full of blocked closes`() {
        val clock = Clock()
        val p = pool(clock, closeCap = 1)
        val block = CountDownLatch(1)
        val firstRunning = CountDownLatch(1)
        assertTrue(p.closeAsync("blocked-1") { firstRunning.countDown(); block.await() })
        assertTrue(firstRunning.await(WAIT_S, TimeUnit.SECONDS))
        assertTrue(p.closeAsync("blocked-2") { block.await() })
        assertFalse("the close lane is full", p.closeAsync("refused") { })
        assertEquals(1, p.droppedCloseCount)

        val gate = CountDownLatch(1)
        val c = Closers()
        val src = source(Inner { _, _ -> clock.advanceMs(6_000); gate.await(); 0 }, c, p)
        assertThrows(BoundedCallException.Stalled::class.java) { src.readInterleaved(FloatArray(400), 100) }

        assertTrue("closeUnblock ran although the lane is jammed", c.unblockLatch.await(WAIT_S, TimeUnit.SECONDS))
        assertEquals(STRAND, c.unblockThread.get()!!.name)
        assertEquals("the lane closes are still blocked", 1L, block.count)

        block.countDown()
        gate.countDown()
        awaitTrue("permits back") { p.freePermits == 2 }
    }

    // TA1: a cancelled read (Cancelled) takes the same stranded lane as a stall; asserts closeUnblock on the strand thread,
    //      once.
    // TA2: a skip mid-read closes the descriptor off the scan thread, once.
    // TA3: C1 (the Cancelled abandonment issues closeUnblock on the strand lane).
    @Test
    fun `a cancelled read also issues closeUnblock once on a strand-close thread`() {
        val p = pool(Clock())
        val cancel = AtomicBoolean(false)
        val gate = CountDownLatch(1)
        val c = Closers()
        val src = source(Inner { _, _ -> cancel.set(true); gate.await(); 0 }, c, p, cancel)

        assertThrows(BoundedCallException.Cancelled::class.java) { src.readInterleaved(FloatArray(400), 100) }
        assertTrue(c.unblockLatch.await(WAIT_S, TimeUnit.SECONDS))
        assertEquals(STRAND, c.unblockThread.get()!!.name)
        src.close()
        gate.countDown()
        assertTrue(c.lastLatch.await(WAIT_S, TimeUnit.SECONDS))
        drainCloseLane(p)
        assertEquals(1, c.unblock.get())
        assertEquals(1, c.last.get())
    }

    // TA1: a pool of two with two stranded closes alive (blocked on a latch); a third stranded close; asserts it does not
    //      throw, leakedStrandCloseCount rises to 1, liveStrandCloseThreads stays 2 and the leaked close never runs; then a
    //      real abandoned read through a BoundedPcmFloatSource at the cap throws only Stalled and leaks (count 2), and once
    //      the live closes end a later stranded close runs again.
    // TA2: a hostile cohort of hung descriptors costs a bounded number of threads; past the bound a close is leaked and
    //      logged, and the scan is never thrown at.
    // TA3: C1 (stranded closes capped at poolSize live; past the cap leaked and counted; liveStrandCloseThreads).
    @Test
    fun `past the stranded-close cap the close is leaked and counted and nothing throws`() {
        val clock = Clock()
        val p = pool(clock, size = 2)
        val hold = CountDownLatch(1)
        val running = CountDownLatch(2)
        repeat(2) { p.closeStranded("held-$it") { running.countDown(); hold.await() } }
        assertTrue(running.await(WAIT_S, TimeUnit.SECONDS))
        assertEquals(2, p.liveStrandCloseThreads)
        assertEquals(0, p.leakedStrandCloseCount)

        val ranLeaked = AtomicBoolean(false)
        p.closeStranded("third") { ranLeaked.set(true) }
        assertEquals(1, p.leakedStrandCloseCount)
        assertEquals(2, p.liveStrandCloseThreads)

        val gate = CountDownLatch(1)
        val c = Closers()
        val src = source(Inner { _, _ -> clock.advanceMs(6_000); gate.await(); 0 }, c, p)
        assertThrows(BoundedCallException.Stalled::class.java) { src.readInterleaved(FloatArray(400), 100) }
        assertEquals("the source's byte-source close was leaked too", 2, p.leakedStrandCloseCount)
        assertEquals("it never ran", 0, c.unblock.get())
        assertFalse(ranLeaked.get())

        hold.countDown()
        awaitTrue("live strand closes ended") { p.liveStrandCloseThreads == 0 }
        val later = CountDownLatch(1)
        p.closeStranded("later") { later.countDown() }
        assertTrue("a close after the cap clears runs again", later.await(WAIT_S, TimeUnit.SECONDS))
        assertEquals(2, p.leakedStrandCloseCount)
        gate.countDown()
        awaitTrue("permits back") { p.freePermits == 2 }
    }
}
