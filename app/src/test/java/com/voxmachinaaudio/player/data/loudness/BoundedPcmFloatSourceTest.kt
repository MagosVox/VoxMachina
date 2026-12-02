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
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/**
 * Rite of the Released Measure, G3a, I21 and the split close: [BoundedPcmFloatSource] over a latch-blocked inner source.
 * The "decimator" and the "byte source" are two counters (`closeLast` and `closeUnblock`); the inner source records
 * whether a read is inside it, so a decimator close under an in-flight read is counted as a violation rather than
 * inferred.
 *
 * Deterministic and fast: the read ceiling is measured on an injected clock that the blocked read advances, reads
 * block on latches the test releases, the wait slice is 5 ms, and the only bounded waits are `await(10 s)` and a
 * yield-spin that return at once on the passing path.
 *
 * Proof lines: I21 (a blocked read releases its caller), I20 (cancel, rejection), and the close rule: the decimator is
 * closed exactly once, by the thread that last used it, never while a read is inside it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class BoundedPcmFloatSourceTest {

    private companion object {
        const val CEILING_NS = 5_000_000_000L
        const val WAIT_S = 10L
    }

    private class Clock {
        private val ns = AtomicLong(0L)
        fun advanceMs(ms: Long) { ns.addAndGet(ms * 1_000_000L) }
        val reader: () -> Long = { ns.get() }
    }

    private fun pool(clock: Clock, size: Int = 2, closeThreads: Int = 2, closeCap: Int = 8) = BoundedCallPool(
        poolSize = size, closeThreads = closeThreads, closeQueueCap = closeCap, nanoTime = clock.reader, waitSliceMs = 5L,
    )

    private fun awaitTrue(what: String, cond: () -> Boolean) {
        val deadline = System.nanoTime() + WAIT_S * 1_000_000_000L
        while (!cond()) {
            if (System.nanoTime() > deadline) fail("never held: $what")
            Thread.yield()
        }
    }

    /** An inner source whose read is scripted; [readActive] is true exactly while a read is inside it. */
    private class Inner(private val onRead: (FloatArray, Int) -> Int) : PcmFloatSource {
        override val sampleRateHz = 48_000
        override val channelCount = 2
        override val sourceBitDepth = 16
        override val isExhausted: Boolean get() = false
        val readActive = AtomicBoolean(false)
        val reads = AtomicInteger(0)

        override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int {
            reads.incrementAndGet()
            readActive.set(true)
            try {
                return onRead(target, requestedFrames)
            } finally {
                readActive.set(false)
            }
        }

        override fun close() {}
    }

    /** The two closes, recorded: order, count, the thread that ran closeLast, and any closeLast under a live read. */
    private class Closers(private val inner: Inner) {
        val events = ConcurrentLinkedQueue<String>()
        val unblock = AtomicInteger(0)
        val last = AtomicInteger(0)
        val lastWhileReading = AtomicInteger(0)
        val lastThread = AtomicReference<Thread?>(null)
        val unblockLatch = CountDownLatch(1)
        val lastLatch = CountDownLatch(1)

        val closeUnblock: () -> Unit = {
            events.add("unblock")
            unblock.incrementAndGet()
            unblockLatch.countDown()
        }
        val closeLast: () -> Unit = {
            if (inner.readActive.get()) lastWhileReading.incrementAndGet()
            lastThread.set(Thread.currentThread())
            events.add("last")
            last.incrementAndGet()
            lastLatch.countDown()
        }
    }

    private fun source(inner: Inner, closers: Closers, p: BoundedCallPool, cancel: AtomicBoolean = AtomicBoolean(false)) =
        BoundedPcmFloatSource(
            inner = inner, pool = p, ceilingNs = CEILING_NS, cancelled = { cancel.get() }, readPriority = null,
            label = "fake", closeUnblock = closers.closeUnblock, closeLast = closers.closeLast,
        )

    // TA1: a read that advances the clock past the 5 s ceiling and blocks on a latch; asserts Stalled is thrown while the
    //      read is still blocked, closeUnblock ran promptly (queued at abandonment), closeLast has NOT run; then close()
    //      (read still in flight) issues a second closeUnblock and still no closeLast; then the read is released and
    //      closeLast runs exactly once, on a measure-bounded pool thread, with no read inside the decimator.
    // TA2: a DSD byte source stuck in I/O releases the scan at the ceiling; its descriptor is closed at once so the stuck
    //      read can end, and the native decimator is never freed under a read that is still inside it.
    // TA3: I21 (a blocked DSD read releases the scan) and the close rule (the decimator closes once, by its last user).
    @Test
    fun `a stalled read throws Stalled, closes the byte source at once, and defers the decimator close to the read's own thread`() {
        val clock = Clock()
        val p = pool(clock)
        val entered = CountDownLatch(1)
        val gate = CountDownLatch(1)
        val inner = Inner { _, _ -> entered.countDown(); clock.advanceMs(6_000); gate.await(); 0 }
        val c = Closers(inner)
        val src = source(inner, c, p)

        assertThrows(BoundedCallException.Stalled::class.java) { src.readInterleaved(FloatArray(400), 100) }

        assertEquals("the read is still blocked", 1, gate.count)
        assertTrue("closeUnblock issued promptly", c.unblockLatch.await(WAIT_S, TimeUnit.SECONDS))
        assertEquals("the decimator is not closed while a read is inside it", 0, c.last.get())

        src.close()
        // Changed in G3a trimmed (C1): close() while the abandoned read is in flight no longer issues a second
        // closeUnblock (it runs at most once, and the abandonment already issued it).
        assertEquals("closeUnblock is issued once only", 1, c.unblock.get())
        assertEquals("still no decimator close under the in-flight read", 0, c.last.get())

        gate.countDown()
        assertTrue(c.lastLatch.await(WAIT_S, TimeUnit.SECONDS))
        awaitTrue("permits back") { p.freePermits == 2 }
        assertEquals("the decimator is closed exactly once", 1, c.last.get())
        assertEquals(0, c.lastWhileReading.get())
        assertTrue(
            "closed by the stranded read's own pool thread, not the caller",
            c.lastThread.get()!!.name.startsWith("measure-bounded"),
        )
        assertNotSame(Thread.currentThread(), c.lastThread.get())
    }

    // TA1: a read that sets the cancel flag and blocks; asserts Cancelled, closeUnblock issued, closeLast not run; then
    //      close() and the read's release; closeLast runs exactly once afterwards.
    // TA2: a skip releases the scan at once even from a stuck read, with the same close discipline as a stall.
    // TA3: I20 (cancel releases a read) and the close rule.
    @Test
    fun `a cancel mid-read throws Cancelled and the decimator is still closed once, after the read returns`() {
        val p = pool(Clock())
        val cancel = AtomicBoolean(false)
        val gate = CountDownLatch(1)
        val inner = Inner { _, _ -> cancel.set(true); gate.await(); 0 }
        val c = Closers(inner)
        val src = source(inner, c, p, cancel)

        assertThrows(BoundedCallException.Cancelled::class.java) { src.readInterleaved(FloatArray(400), 100) }

        assertEquals(1, gate.count)
        assertTrue(c.unblockLatch.await(WAIT_S, TimeUnit.SECONDS))
        assertEquals(0, c.last.get())

        src.close()
        assertEquals("still blocked, still no decimator close", 0, c.last.get())
        gate.countDown()
        assertTrue(c.lastLatch.await(WAIT_S, TimeUnit.SECONDS))
        awaitTrue("permits back") { p.freePermits == 2 }
        assertEquals(1, c.last.get())
        assertEquals(0, c.lastWhileReading.get())
    }

    // TA1: a read that returns 10 frames and then close() with no read in flight; asserts the frames reach the caller's
    //      target and that close queues the decimator close then the byte-source close, once each, in that order.
    // TA2: an ordinary finished decode closes exactly as it always did: decimator first, then the descriptor.
    // TA3: the close rule's normal path (no read in flight); the order of DsdToPcmSource.close is preserved.
    @Test
    fun `a normal read copies its frames and a close with no read in flight is closeLast then closeUnblock, once each`() {
        val p = pool(Clock())
        val inner = Inner { buf, frames -> buf[0] = 0.5f; buf[1] = -0.5f; minOf(10, frames) }
        val c = Closers(inner)
        val src = source(inner, c, p)
        val target = FloatArray(400)

        assertEquals(10, src.readInterleaved(target, 100))
        assertEquals(0.5f, target[0], 0f)
        assertEquals(-0.5f, target[1], 0f)

        src.close()
        assertTrue(c.lastLatch.await(WAIT_S, TimeUnit.SECONDS))
        assertTrue(c.unblockLatch.await(WAIT_S, TimeUnit.SECONDS))
        assertEquals(listOf("last", "unblock"), c.events.toList())
        assertEquals(1, c.last.get())
        assertEquals(1, c.unblock.get())
    }

    // TA1: a pool of one whose only permit is held by a blocked call; asserts the read throws Rejected without the inner
    //      source being read, and that a following close() takes the NORMAL path (closeLast then closeUnblock, once each),
    //      proving a rejected read leaves no phantom in-flight count behind.
    // TA2: a scan that finds the pool full gives no verdict and still frees its descriptors.
    // TA3: I20 (a rejected read is never started) and the in-flight counter's repair on rejection.
    @Test
    fun `a rejected read throws Rejected without reading, and the following close is not deferred`() {
        val clock = Clock()
        val p = pool(clock, size = 1)
        val entered = CountDownLatch(1)
        val gate = CountDownLatch(1)
        val holder = thread(isDaemon = true) {
            p.call<Int>(Long.MAX_VALUE, { false }) { entered.countDown(); gate.await(); 0 }
        }
        assertTrue(entered.await(WAIT_S, TimeUnit.SECONDS))

        val inner = Inner { _, _ -> 1 }
        val c = Closers(inner)
        val src = source(inner, c, p)

        assertThrows(BoundedCallException.Rejected::class.java) { src.readInterleaved(FloatArray(400), 100) }
        assertEquals("the rejected read never ran", 0, inner.reads.get())

        src.close()
        assertTrue(c.lastLatch.await(WAIT_S, TimeUnit.SECONDS))
        assertTrue(c.unblockLatch.await(WAIT_S, TimeUnit.SECONDS))
        assertEquals(listOf("last", "unblock"), c.events.toList())

        gate.countDown()
        holder.join(WAIT_S * 1_000)
    }

    // TA1: a read that throws IllegalStateException; asserts the same exception instance is rethrown to the caller and a
    //      following close() takes the normal path.
    // TA2: a decode error is reported as itself, and its resources are still freed in order.
    // TA3: I20 (Failed rethrows) and the in-flight counter's repair on failure.
    @Test
    fun `a read that throws rethrows that exception and the close is then the normal path`() {
        val p = pool(Clock())
        val boom = IllegalStateException("read failed")
        val inner = Inner { _, _ -> throw boom }
        val c = Closers(inner)
        val src = source(inner, c, p)

        val thrown = assertThrows(IllegalStateException::class.java) { src.readInterleaved(FloatArray(400), 100) }
        assertSame(boom, thrown)

        src.close()
        assertTrue(c.lastLatch.await(WAIT_S, TimeUnit.SECONDS))
        assertTrue(c.unblockLatch.await(WAIT_S, TimeUnit.SECONDS))
        assertEquals(listOf("last", "unblock"), c.events.toList())
    }

    // TA1: 100 rounds in which a cancelled read is blocked, then close() on the test thread and the read's release on
    //      another thread are released together through a barrier, so the close and the read's return race for real;
    //      asserts in every round closeLast ran exactly once and never while the read was inside the decimator.
    // TA2: whichever of the close and the stranded read's return comes last frees the native handle, once; never a
    //      double free and never a leak, and never a free under a live read.
    // TA3: the close rule's exactly-once, by the thread that last used the decimator.
    @Test
    fun `racing the close against the stranded read's return closes the decimator exactly once, never under a read`() {
        val p = pool(Clock())
        repeat(100) { round ->
            val cancel = AtomicBoolean(false)
            val gate = CountDownLatch(1)
            val entered = CountDownLatch(1)
            val inner = Inner { _, _ -> entered.countDown(); cancel.set(true); gate.await(); 0 }
            val c = Closers(inner)
            val src = source(inner, c, p, cancel)

            assertThrows(BoundedCallException.Cancelled::class.java) { src.readInterleaved(FloatArray(400), 100) }

            val barrier = CyclicBarrier(2)
            val releaser = thread(isDaemon = true) { barrier.await(); gate.countDown() }
            barrier.await()
            src.close()
            releaser.join(WAIT_S * 1_000)

            assertTrue("round $round: closeLast never ran", c.lastLatch.await(WAIT_S, TimeUnit.SECONDS))
            awaitTrue("round $round permits back") { p.freePermits == 2 }
            assertEquals("round $round: closed exactly once", 1, c.last.get())
            assertEquals("round $round: never under a live read", 0, c.lastWhileReading.get())
        }
    }

    // TA1: a stalled read whose abandoned attempt buffer is written LATE by the released read; asserts the caller's own
    //      target and the next attempt's data are untouched by the late write (each attempt owns its buffer).
    // TA2: a late write from an abandoned read can never corrupt a later measurement.
    // TA3: I20 (a late return is never published): the per-attempt buffer discipline.
    @Test
    fun `a late write by an abandoned read never reaches the caller's target or the next read`() {
        val clock = Clock()
        val p = pool(clock)
        val gate = CountDownLatch(1)
        val first = AtomicBoolean(true)
        val inner = Inner { buf, frames ->
            if (first.getAndSet(false)) {
                clock.advanceMs(6_000)
                gate.await()
                for (i in buf.indices) buf[i] = 99f // the late write into the abandoned attempt's buffer
                frames
            } else {
                for (i in 0 until frames * 2) buf[i] = 1f
                frames
            }
        }
        val c = Closers(inner)
        val src = source(inner, c, p)
        val target = FloatArray(200)

        assertThrows(BoundedCallException.Stalled::class.java) { src.readInterleaved(target, 100) }
        gate.countDown()
        awaitTrue("late read returned") { p.freePermits == 2 }

        assertTrue("the caller's target is untouched by the late write", target.all { it == 0f })
        assertEquals(100, src.readInterleaved(target, 100))
        assertTrue("the next read's data is its own", target.all { it == 1f })
    }
}
