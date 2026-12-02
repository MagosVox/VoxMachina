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

import com.voxmachinaaudio.player.audio.dsd.JoinScale.BPF
import com.voxmachinaaudio.player.audio.dsd.JoinScale.CH
import com.voxmachinaaudio.player.audio.dsd.JoinScale.L_MIN_FRAMES
import com.voxmachinaaudio.player.audio.dsd.JoinScale.LEN_A
import com.voxmachinaaudio.player.audio.dsd.JoinScale.LEN_B
import com.voxmachinaaudio.player.audio.dsd.JoinScale.TRIM
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * A byte reader whose FIRST read blocks (the pre-read of a stalled track in the PREWARM) until the test releases it, until it is cancelled ([cancelUnblocks]), or until [delayMs] has passed. [cancelUnblocks] false is a reader whose cancel is a no-op (a content-provider read: SAF, cloud, NAS). It counts [cancel] and [close]
 * calls and records how many closes had happened at the instant the blocked read returned, so a test can prove that the host closes a reader only AFTER its in-flight read has returned.
 */
internal class BlockingDsdReader(
    channels: Int,
    endBytes: Int,
    indexBase: Int,
    private val cancelUnblocks: Boolean = true,
    private val delayMs: Long = Long.MAX_VALUE,
) : DsdByteReader {
    private val inner = ExtendableDsdReader(channels, endBytes, indexBase = indexBase)
    override val channelCount: Int get() = inner.channelCount
    override val dsdRateHz: Long get() = inner.dsdRateHz
    override val dsdRate: DsdRate? get() = inner.dsdRate
    override val isExhausted: Boolean get() = inner.isExhausted
    override val isSeekable: Boolean get() = inner.isSeekable

    val readEntered = CountDownLatch(1)
    val readReturned = CountDownLatch(1)
    @Volatile var readThread: Thread? = null
    @Volatile var inRead = false
        private set
    @Volatile private var released = false
    @Volatile private var cancelled = false
    val cancelCalls = AtomicInteger()
    val closeCalls = AtomicInteger()
    val closesWhenReadReturned = AtomicInteger(-1)

    fun release() { released = true }

    override fun readBytes(output: ByteArray, bytesPerChannel: Int): Int {
        readThread = Thread.currentThread()
        inRead = true
        readEntered.countDown()
        val start = System.nanoTime()
        try {
            while (!released && !(cancelUnblocks && cancelled) && (System.nanoTime() - start) / 1_000_000 < delayMs) {
                if (System.nanoTime() - start > 15_000_000_000L) throw AssertionError("BlockingDsdReader was never released")
                Thread.sleep(1)
            }
            if (cancelUnblocks && cancelled && !released) throw IOException("cancelled")
            return inner.readBytes(output, bytesPerChannel)
        } finally {
            closesWhenReadReturned.set(closeCalls.get())
            inRead = false
            readReturned.countDown()
        }
    }

    override fun seekTo(dsdByteOffsetPerChannel: Long): Long = inner.seekTo(dsdByteOffsetPerChannel)
    override fun close() { closeCalls.incrementAndGet() }
    override fun cancel() { cancelCalls.incrementAndGet(); cancelled = true }
}

/**
 * Rite of the Unfolded Descent, G2-B, the LAST CURE ROUND as REDUCED BY THE CODA (CC1, CC3): the host and the producer on the REAL join-capable pipeline ([JoinScene]) in the awaited regime (a QUEUE session's host).
 *  - the verdict facts of a staged (always primed) ticket: it ends the wait, it is a resolution in flight, the derived END yields to it and the bridge's no-successor verdict kills it.
 *  - a B-to-C second crossing and a non-read producer failure.
 *  - `stage()` against `declareNoSuccessor` and `closeToStaging`.
 *  - `isResolving` between a verdict and the first frames written after it.
 * RETIRED with the coda (the producer no longer reads B, so none of it can occur): the unprimed-ticket tests, the prime deadline and its race, the unbounded-prime control, the cancel-mid-prime tests through the swappable
 * (`cancelPendingSwap`, `cancelContinuation`, the replacing stage, `swapSource`, `close`), the watchdog and END backstops on a dead-but-priming ticket, and the stop mid-prime test. Their successor is `DsdJoinCodaTest`
 * (a blocking prewarm reader never blocks A's producer). Fakes: [BlockingDsdReader], [ExtendableDsdReader], [JoinDecimator] (its `processGate` holds the producer inside its first call after a verdict; its
 * `failProcessAtBytes` is a failure of the decimator, not of a byte read). No native library; no peer code (L7). Each test carries TA1, TA2, TA3 per Doctrine/test_attestation_charter.md.
 */
class DsdJoinLastCureTest {

    private val lenC = 6_000

    private fun await(what: String, timeoutMs: Long = 5_000, cond: () -> Boolean) = awaitCondition(what, timeoutMs, cond)

    /** The HOLD began and the ring is drained to ZERO (a reservoir session far ahead of the listener); returns the samples read. */
    private fun drainZero(s: JoinScene): FloatArray {
        await("the HOLD began with A's frames in the ring") { s.source.isHolding && s.pipeline.buffer.availableFrames > 0 }
        val n = s.pipeline.buffer.availableFrames
        val buf = FloatArray(n * CH)
        assertEquals(n, s.sw.readInterleaved(buf, n))
        return buf
    }

    // TA1: awaited scene (ring left at 590 frames, above L_min, so a staged ticket WAITS uncrossed). With no ticket the host is awaiting and NOT resolving. Staging a ticket (always primed by the prewarm) ends the wait at
    //      once: isAwaitingVerdict false, isResolving TRUE (cross pending), the host still accepts a continuation's slot being occupied (a second ticket is refused), the ticket uncrossed. Draining the ring to L_min crosses it.
    // TA2: a deep-buffer DAC's session leaves the unfused wait for the next track the moment the next track is ready, and not before.
    // TA3: coda contract 11.15 item 2 (the ticket is staged primed: a staged ticket IS the verdict in flight); G2-B 11.12 item 1 as reduced.
    @Test
    fun `a staged ticket ends the wait and is a resolution in flight`() {
        val s = JoinScene()
        s.start()
        try {
            await("the HOLD began") { s.source.isHolding && s.pipeline.buffer.availableFrames > L_MIN_FRAMES }
            assertTrue("no ticket: awaiting", s.host.isAwaitingVerdict)
            assertFalse("a pure awaiting host is not resolving", s.host.isResolving)
            val ticket = s.ticket(s.bReader())
            assertTrue(s.stage(ticket))
            assertFalse("a staged ticket is a verdict in flight, not a wait", s.host.isAwaitingVerdict)
            assertTrue("a staged uncrossed ticket is resolving (cross pending)", s.host.isResolving)
            assertFalse(ticket.isCrossed)
            val second = s.ticket(s.bReader())
            assertFalse("a live ticket occupies the single slot", s.host.stage(second))
            drainRingToLMin(s)
            await("crossed") { ticket.isCrossed }
        } finally {
            s.close()
        }
    }

    // TA1: the no-successor verdict on a STAGED (primed) uncrossed ticket kills it (the coda: "declareNoSuccessor now kills a primed uncrossed ticket"). Ring above L_min so the ticket waits uncrossed: declareNoSuccessor()
    //      makes the ticket DEAD at once, closes B's reader exactly once, refuses staging from then on, and the producer flushes: A comes out whole after the consumer drains. A ticket that has CROSSED is past recall: its
    //      declareNoSuccessor leaves it CROSSED (the verdict is B's own end).
    // TA2: when the player decides no successor follows, a next track prepared a moment too early is let go cleanly and the previous track ends whole; once the next track has begun it is never torn away.
    // TA3: the host's declareNoSuccessor KDoc ("the verdict yields to no ticket: a crossed one is past recall"); "Any content cut-off is a no-go".
    @Test
    fun `the end verdict kills a staged uncrossed ticket and spares a crossed one`() {
        val a = JoinScene()
        a.start()
        try {
            await("the HOLD began") { a.source.isHolding && a.pipeline.buffer.availableFrames > L_MIN_FRAMES }
            val b = a.bReader()
            val ticket = a.ticket(b)
            assertTrue(a.stage(ticket))
            a.host.declareNoSuccessor()
            assertEquals(DsdContinuationTicket.State.DEAD, ticket.state)
            assertEquals("B's reader closed once", 1, b.closeCount)
            assertFalse(a.host.acceptsContinuation)
            assertFalse("staging is refused from here on", a.host.stage(a.ticket(a.bReader())))
            await("the hold ended in a flush") { a.dec.flushBegins == 1 }
            assertArrayEquals("A whole", wholeStreamOf(LEN_A), consumeToEnd(a.sw), 0f)
            assertEquals(1, b.closeCount)
        } finally {
            a.close()
        }

        val c = JoinScene()
        c.start()
        try {
            await("the HOLD began") { c.source.isHolding && c.pipeline.buffer.availableFrames > L_MIN_FRAMES }
            val b = c.bReader()
            val ticket = c.ticket(b)
            assertTrue(c.stage(ticket))
            drainRingToLMin(c)
            await("crossed") { ticket.isCrossed }
            c.host.declareNoSuccessor()
            assertEquals("a crossed ticket is past recall", DsdContinuationTicket.State.CROSSED, ticket.state)
            assertEquals(0, b.closeCount)
            consumeToEnd(c.sw)
        } finally {
            c.close()
        }
    }

    // TA1: declareEndIfAwaiting is the coordinator's derived END, re-checked live. (a) STAGED ticket (ring above L_min, so it waits uncrossed): returns FALSE, declares nothing (acceptsContinuation true, flushBegins 0
    //      after 150 ms), the ticket stays live and its reader is not closed; the ring is then drained to L_min, the ticket crosses and the join equals the one-stream decimation of A+B. (b) a host with NO ticket: TRUE (the
    //      positive control), and a second call has nothing to declare (FALSE).
    // TA2: when the next track is ready at the very moment the player's timer says "no successor", the next track still follows; when it is not, the previous track ends whole.
    // TA3: G2-B 11.12 item 1 ("The derived END yields to a live ticket"), the coda contract (the END remains the backstop); the Reductor's ruling (the two ends are not one fact derived twice).
    @Test
    fun `the derived end yields to a staged ticket and takes a host with none`() {
        val p = JoinScene()
        p.start()
        try {
            await("the HOLD began") { p.source.isHolding && p.pipeline.buffer.availableFrames > L_MIN_FRAMES }
            val b = p.bReader()
            val ticket = p.ticket(b)
            var commits = 0
            assertTrue(p.stage(ticket, onCommitted = { commits++ }))
            assertFalse("the END yields to a staged ticket", p.host.declareEndIfAwaiting())
            Thread.sleep(150)
            assertTrue(p.host.acceptsContinuation)
            assertEquals(0, p.dec.flushBegins)
            assertTrue(ticket.isLive)
            assertEquals(0, b.closeCount)
            val head = ArrayList<Float>()
            drainRingToLMin(p, head)
            await("crossed") { ticket.isCrossed }
            p.host.declareNoSuccessor()   // B would hold at its own end
            for (v in consumeToEnd(p.sw)) head.add(v)
            assertEquals(1, commits)
            assertArrayEquals(wholeStreamOf(LEN_A + LEN_B), head.toFloatArray(), 0f)
        } finally {
            p.close()
        }

        val e = JoinScene()
        e.start()
        try {
            drainZero(e)
            assertTrue(e.host.declareEndIfAwaiting())
            assertFalse("once declared, a second call has nothing to declare", e.host.declareEndIfAwaiting())
        } finally {
            e.close()
        }
    }

    private class Pump(val s: JoinScene) {
        val out = ArrayList<Float>()
        fun read(n: Int): Int {
            val buf = FloatArray(n * CH)
            val got = s.sw.readInterleaved(buf, n)
            for (i in 0 until got * CH) out.add(buf[i])
            return got
        }
        fun until(what: String, cond: () -> Boolean) {
            val deadline = System.nanoTime() + 10_000L * 1_000_000
            while (!cond()) {
                if (System.nanoTime() > deadline) throw AssertionError("timed out pumping until: $what")
                if (read(10) == 0) Thread.sleep(1)
            }
        }
    }

    /** A joined A to B, the consumer past B's marker (B committed), B held at its end with the ring above L_min, then C staged, primed and the ring drained to L_min so the producer crosses to C. */
    private fun crossBThenC(s: JoinScene, commitsC: AtomicInteger): Pump {
        val pump = Pump(s)
        val commitsB = AtomicInteger()
        val tB = s.ticket(s.bReader())
        assertTrue(s.stage(tB, onCommitted = { commitsB.incrementAndGet() }))
        pump.until("A drained to L_min") { s.pipeline.buffer.availableFrames <= L_MIN_FRAMES }
        await("A to B crossed") { tB.isCrossed }
        pump.until("B committed") { commitsB.get() == 1 }
        await("B holds at its end") { s.source.isHolding }
        assertTrue("B's tail waits above L_min", s.pipeline.buffer.availableFrames > L_MIN_FRAMES)
        val rC = ExtendableDsdReader(CH, lenC, failWithoutExtension = true, indexBase = LEN_A + LEN_B)
        val tC = s.ticket(rC)
        assertTrue(s.stage(tC, onCommitted = { commitsC.incrementAndGet() }))
        pump.until("B drained to L_min") { s.pipeline.buffer.availableFrames <= L_MIN_FRAMES }
        await("B to C crossed") { tC.isCrossed }
        return pump
    }

    // TA1: F2, a second crossing. A joins B (the consumer commits at B's marker: the FIRST marker is consumed, boundaryPlaced was true), B holds at its end, C is staged and the producer crosses B to C; the
    //      decimator (NOT a byte read) then throws on the first process call that feeds C's bytes - after C's crossing and BEFORE C's marker exists (the marker is placed after the first read that reaches N_B).
    //      Asserts: the producer thread died of that failure; the ring is NOT closed (B's tail intact); the consumer drains to the end and receives EXACTLY the frames the producer had written, (A+B bytes)/BPF - TRIM = 1090
    //      frames, equal sample for sample to the one-stream decimation of the byte concatenation over that prefix; the stream ends (exhausted). CONTROL (the same scene, the failure moved to C's SECOND refill, after the
    //      consumer has committed at C's marker): the ring IS CLOSED, C's commit fired once before it. The pre-cure code kept boundaryPlaced true from the first crossing, so the window test saw "marker placed and
    //      consumed" and closed the ring under B's unread tail; the control shows the close itself is intact when the failure really is past the commit.
    // TA2: a damaged or failing stage at the junction of the second and third tracks of an album never cuts the second track's last seconds.
    // TA3: 11.12 item 4 (Logis F2 = Juris P2-1: boundaryPlaced = false at every crossing, with a B to C case); "Any content cut-off is a no-go"; contract 11.10 item 6.
    @Test
    fun `a producer failure between a second crossing and its marker never truncates the previous track`() {
        val pre = JoinScene(capacity = 2_000)
        pre.dec.failProcessAtBytes = (LEN_A + LEN_B).toLong()
        pre.start()
        try {
            val commitsC = AtomicInteger()
            val pump = crossBThenC(pre, commitsC)
            await("the producer died of the decimator's failure") { !pre.pipeline.producerThread.isAlive }
            assertFalse("the ring is not closed: B's tail is intact", pre.pipeline.buffer.isClosed)
            for (v in consumeToEnd(pre.sw)) pump.out.add(v)
            val frames = pump.out.size / CH
            assertEquals("every frame the producer wrote was delivered (A + B, less the filter's owed trim)", (LEN_A + LEN_B) / BPF - TRIM, frames)
            assertArrayEquals(
                "the delivered frames equal the one stream decimation",
                wholeStreamOf(LEN_A + LEN_B + lenC).copyOf(pump.out.size), pump.out.toFloatArray(), 0f,
            )
            assertTrue(pre.sw.isExhausted)
            assertEquals("C never reached its marker, so it never committed", 0, commitsC.get())
        } finally {
            pre.close()
        }

        val post = JoinScene(capacity = 2_000)
        post.dec.failProcessAtBytes = (LEN_A + LEN_B + 4_096).toLong()
        post.start()
        try {
            val commitsC = AtomicInteger()
            val pump = crossBThenC(post, commitsC)
            pump.until("the failure after C's commit closed the ring") { post.pipeline.buffer.isClosed }
            assertEquals("control: C committed at its marker before the failure", 1, commitsC.get())
            await("control: the producer died") { !post.pipeline.producerThread.isAlive }
        } finally {
            post.close()
        }
    }

    // TA1: F3, stage() against the verdict and the close, BOTH ORDERS, on an unstarted producer (nobody primes): (a) declareNoSuccessor() THEN stage -> false, the reader never closed, the ticket still STAGED and not in
    //      the slot, the reader still usable by a legacy build (a read succeeds); (b) stage THEN declareNoSuccessor -> true, the ticket in the slot, then abandoned: DEAD and its reader closed once; (c) closeToStaging()
    //      THEN stage -> false, untouched; (d) stage THEN closeToStaging -> true, abandoned once. STRESS: 400 rounds of stage() on one thread against declareNoSuccessor() (or closeToStaging()) on another, released together
    //      by a barrier; for EVERY round the result is (true, the ticket is in the slot) or (false, the ticket is not in the slot and its reader was never closed and is still readable) - never (false, closed) and never
    //      (true, not in the slot). A RUNNING producer: while declareNoSuccessor lands among 60 stage attempts, every refused ticket's reader was neither closed nor read (the prime never consumed it).
    // TA2: the next track's file is never closed behind the engine's back when the join is refused at the last moment: the ordinary (legacy) build then plays it; and no ticket is left that nobody will ever close.
    // TA3: 11.12 item 5 (Logis F3: stage() re-checks before it publishes; the legacy fallback must never inherit a closed or consumed reader); 11.11 item 2 (a refused late stage is legacy, never a cold start).
    @Test
    fun `stage racing the verdict or the close never hands the fallback a closed or consumed reader`() {
        fun fresh() = JoinScene()

        val a = fresh()
        try {
            a.host.declareNoSuccessor()
            val r = ExtendableDsdReader(CH, LEN_B, failWithoutExtension = true, indexBase = LEN_A)
            val t = a.ticket(r)
            assertFalse(a.host.stage(t))
            assertEquals(0, r.closeCount)
            assertEquals(DsdContinuationTicket.State.STAGED, t.state)
            assertNull(a.host.staged())
            assertTrue("still readable for the legacy build", t.reader.readBytes(ByteArray(4_096 * CH), 4_096) > 0)
        } finally { a.close() }

        val b = fresh()
        try {
            val r = ExtendableDsdReader(CH, LEN_B, failWithoutExtension = true, indexBase = LEN_A)
            val t = b.ticket(r)
            assertTrue(b.host.stage(t))
            assertSame(t, b.host.staged())
            b.host.declareNoSuccessor()
            assertEquals(DsdContinuationTicket.State.DEAD, t.state)
            assertEquals(1, r.closeCount)
        } finally { b.close() }

        val c = fresh()
        try {
            c.host.closeToStaging()
            val r = ExtendableDsdReader(CH, LEN_B, failWithoutExtension = true, indexBase = LEN_A)
            val t = c.ticket(r)
            assertFalse(c.host.stage(t))
            assertEquals(0, r.closeCount)
            assertNull(c.host.staged())
            assertTrue(t.reader.readBytes(ByteArray(4_096 * CH), 4_096) > 0)
        } finally { c.close() }

        val d = fresh()
        try {
            val r = ExtendableDsdReader(CH, LEN_B, failWithoutExtension = true, indexBase = LEN_A)
            val t = d.ticket(r)
            assertTrue(d.host.stage(t))
            d.host.closeToStaging()
            assertEquals(DsdContinuationTicket.State.DEAD, t.state)
            assertEquals(1, r.closeCount)
        } finally { d.close() }

        var trues = 0
        var falses = 0
        repeat(400) { round ->
            val s = fresh()
            try {
                val r = ExtendableDsdReader(CH, LEN_B, failWithoutExtension = true, indexBase = LEN_A)
                val t = s.ticket(r)
                val barrier = CyclicBarrier(2)
                var staged = false
                val stager = Thread { barrier.await(); staged = s.host.stage(t) }
                val rival = Thread { barrier.await(); if (round % 2 == 0) s.host.declareNoSuccessor() else s.host.closeToStaging() }
                stager.start(); rival.start(); stager.join(5_000); rival.join(5_000)
                if (staged) {
                    trues++
                    assertSame("round $round: true means the ticket is in the slot", t, s.host.staged())
                    assertTrue("round $round: a published ticket ended abandoned or live, never lost", t.state == DsdContinuationTicket.State.DEAD)
                    assertEquals("round $round: closed once by the host", 1, r.closeCount)
                } else {
                    falses++
                    assertNull("round $round: false means the slot never held it", s.host.staged())
                    assertEquals("round $round: the refused reader was never closed", 0, r.closeCount)
                    assertEquals("round $round: and still STAGED, untouched", DsdContinuationTicket.State.STAGED, t.state)
                    assertTrue("round $round: usable by the legacy build", t.reader.readBytes(ByteArray(4_096 * CH), 4_096) > 0)
                }
            } finally { s.close() }
        }
        assertEquals(400, trues + falses)

        val live = JoinScene()
        live.start()
        try {
            await("the HOLD began") { live.source.isHolding && live.pipeline.buffer.availableFrames > L_MIN_FRAMES }
            val declarer = Thread { Thread.sleep(5); live.host.declareNoSuccessor() }
            declarer.start()
            val refused = ArrayList<ExtendableDsdReader>()
            val accepted = ArrayList<ExtendableDsdReader>()
            repeat(60) {
                val r = ExtendableDsdReader(CH, LEN_B, failWithoutExtension = true, indexBase = LEN_A)
                if (live.host.stage(live.ticket(r))) accepted.add(r) else refused.add(r)
                Thread.sleep(1)
            }
            declarer.join(5_000)
            Thread.sleep(100)
            assertTrue("at least one ticket was refused", refused.isNotEmpty())
            for (r in refused) {
                assertEquals("a refused reader is never closed", 0, r.closeCount)
                assertEquals("A's producer never reads a refused reader (only the prewarm's own pre-read)", 1, r.calls)
            }
        } finally {
            live.close()
        }
    }

    // TA1: isResolving, the fact the Starved arm reads instead of the source's HOLD flag. Three scenes, each with the decimator's `processGate` closed so the producer is held INSIDE its first call after the verdict.
    //      (a) CROSS: A held, ring above L_min, a primed ticket crosses once the ring drains to L_min; while the producer is blocked in the first process call after the crossing the source is no longer holding
    //      (the pre-cure derivation `source.isHolding && !isAwaitingVerdict` is FALSE there: the flicker), yet isAwaitingVerdict is false and isResolving is TRUE, and stays true for 150 ms with no frame written;
    //      opening the gate writes B's first frames and isResolving falls to false (it does not stay up). (b) END: ring at zero, a pure awaiting host is NOT resolving; the END is declared; the producer is blocked in
    //      the flush: holding false, isResolving TRUE, the pre-cure derivation false; the gate opens, A's owed tail is written, isResolving false. (c) END with NOTHING TO WRITE (a decimator with no leading trim: the
    //      flush yields no frames): isResolving true until the stream ends, false once EOS is signalled, and stays false.
    // TA2: a deep-buffer DAC's player never flashes a "stalled" glow in the milliseconds between a verdict and the first frames that follow it, and never hides a real stall after them.
    // TA3: 11.12 item 6 (Juris P2-3: holdResolving covers cross-pending and END-pending until the first frames are written, via a host fact); the Antecessor's "a false stall glow".
    @Test
    fun `is resolving covers the cross and the end until the first frames are written`() {
        val cross = JoinScene()
        cross.start()
        try {
            await("the HOLD began") { cross.source.isHolding && cross.pipeline.buffer.availableFrames > L_MIN_FRAMES }
            val gate = CountDownLatch(1)
            val ticket = cross.ticket(cross.bReader())
            assertTrue(cross.stage(ticket))
            cross.dec.processGate = gate
            drainRingToLMin(cross)
            await("crossed") { ticket.isCrossed }  // (B then runs on to its own end and awaits afresh: the crossing window is observed with the decimator gate in the resolving test)
            val w0 = cross.pipeline.buffer.writtenFrames
            assertFalse("the source left its HOLD", cross.source.isHolding)
            assertFalse(cross.host.isAwaitingVerdict)
            assertFalse("control: the pre-cure derivation (holding and not awaiting) is false in this window", cross.source.isHolding && !cross.host.isAwaitingVerdict)
            assertTrue("the host fact covers it", cross.host.isResolving)
            Thread.sleep(150)
            assertTrue(cross.host.isResolving)
            assertEquals("no frame was written meanwhile", w0, cross.pipeline.buffer.writtenFrames)
            gate.countDown()
            await("the first frames after the crossing") { cross.pipeline.buffer.writtenFrames > w0 }
            await("resolving falls once they are written") { !cross.host.isResolving }
        } finally {
            cross.dec.processGate?.countDown()
            cross.close()
        }

        val end = JoinScene()
        end.start()
        try {
            drainZero(end)
            assertTrue(end.host.isAwaitingVerdict)
            assertFalse("a pure awaiting host is not resolving", end.host.isResolving)
            val gate = CountDownLatch(1)
            end.dec.processGate = gate
            val w0 = end.pipeline.buffer.writtenFrames
            end.host.declareNoSuccessor()
            await("the producer ended the HOLD") { !end.source.isHolding }
            assertFalse(end.host.isAwaitingVerdict)
            assertFalse("control: the pre-cure derivation is false here", end.source.isHolding && !end.host.isAwaitingVerdict)
            assertTrue("END pending is resolving", end.host.isResolving)
            Thread.sleep(150)
            assertTrue(end.host.isResolving)
            assertEquals(w0, end.pipeline.buffer.writtenFrames)
            gate.countDown()
            await("A's owed tail was written") { end.pipeline.buffer.writtenFrames > w0 }
            await("resolving falls") { !end.host.isResolving }
            Thread.sleep(100)
            assertFalse(end.host.isResolving)
        } finally {
            end.dec.processGate?.countDown()
            end.close()
        }

        val bare = JoinScene(trim = 0)
        bare.start()
        try {
            drainZero(bare)
            val gate = CountDownLatch(1)
            bare.dec.processGate = gate
            bare.host.declareNoSuccessor()
            await("the producer ended the HOLD") { !bare.source.isHolding }
            assertTrue("END pending with nothing to write is resolving", bare.host.isResolving)
            assertFalse(bare.pipeline.buffer.isEndOfStream)
            gate.countDown()
            await("the stream ended") { bare.pipeline.buffer.isEndOfStream }
            await("resolving falls at EOS") { !bare.host.isResolving }
            Thread.sleep(100)
            assertFalse(bare.host.isResolving)
        } finally {
            bare.dec.processGate?.countDown()
            bare.close()
        }
    }
}
