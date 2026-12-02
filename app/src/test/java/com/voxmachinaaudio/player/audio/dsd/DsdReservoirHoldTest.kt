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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Unfolded Descent, G2-B cure contract item 1 ("Hold until decided") at the PRODUCER layer: on a reservoir transport (ADAPTIVE / ASYNC, 30 s of audio between the Java side and the DAC) the producer reaches
 * the end of a track about the reservoir before the listener does, the prewarm is timed by AUDIBLE remaining (so it arrives with the ring long drained), and a HOLD that ended by itself at ring <= L_min would have flushed
 * before the join form could ever be staged (the G2-B first sitting's P0). The cure is the awaited verdict: a QUEUE session's HOLD outlives the ring and ends only on a staged ticket that crosses or on
 * [DsdJoinHost.declareNoSuccessor] (or a seek or a stop). The coda (CC1) cut the SELF_DECIDE mode: native runs every USB session on the reservoir, so there is one regime; a NON-QUEUE session's host is built declared no-successor. The "emission" here is the test thread reading the swappable: it drains the ring to ZERO at once (the
 * session far ahead of the listener) and then waits, as Phase 2 of the pacing loop does, before it re-enters to read the verdict's result. The scene is [JoinScene] (the REAL producer thread, ring, marker, swappable;
 * fakes [ExtendableDsdReader] and [JoinDecimator]). The chain through the coordinator's PacingUpdates is `DsdReservoirReachRigTest`. No native library; no peer code (L7).
 * Each test carries TA1 (the mechanical assertion), TA2 (what a listener loses), TA3 (the invariant it binds), per Doctrine/test_attestation_charter.md.
 */
class DsdReservoirHoldTest {

    private val tail = TRIM                        // the frames the decimator still owes at the end of A: its leading trim
    private val framesA = LEN_A / BPF              // N_A = 600

    private fun await(what: String, timeoutMs: Long = 5_000, cond: () -> Boolean) = awaitCondition(what, timeoutMs, cond)

    /** Emission far ahead of the listener: reads everything the ring holds (all of A that the HOLD left), down to ZERO frames. Returns the samples. */
    private fun drainRingToZero(s: JoinScene): FloatArray {
        await("the HOLD began with A's frames in the ring") { s.source.isHolding && s.pipeline.buffer.availableFrames > 0 }
        val n = s.pipeline.buffer.availableFrames
        val buf = FloatArray(n * CH)
        assertEquals(n, s.sw.readInterleaved(buf, n))
        assertEquals("the ring is empty", 0, s.pipeline.buffer.availableFrames)
        return buf
    }

    // TA1: queue-session scene. Track A's frames in the ring (590 of its 600) are drained to ZERO - far below L_min = 250 - and the test waits 400 ms of real time (forty producer HOLD polls, four producer chunks), as a
    //      reservoir drain does. Asserts through the wait: the source is still HOLDing, the host is still awaiting the verdict and still accepts a continuation, nothing was flushed (flushBegins 0), the ring did not reach
    //      end of stream (isExhausted false), a read answers 0. THEN the late stage: the join form is staged (swappable first, host second) as the prewarm does at 2 s remaining, the producer primes and CROSSES at once
    //      (the ring is at 0 <= L_min), and the consumer re-entering emission commits at EXACTLY N_A = 600 frames (590 already emitted + the 10 the filter owed), once, and the whole stream equals, sample for sample, the one-stream
    //      decimation of A+B; the decimator was never reset and flushed once (at B's end).
    // TA2: on a DAC with a deep buffer, the next track still follows the previous one without a gap and without a click, even though the player had read the whole of the previous track half a minute before the listener
    //      heard its end: the filter was not closed on the first track's end while the second was still being prepared.
    // TA3: cure contract 11.11 item 1 and design (a) ("a drained, unresolved HOLD ... the verdict re-enters emission: CROSS: the staged join is primed, then crosses"); the P0 of the Scrutator (the join unreachable on
    //      reservoir DACs); contract 11.10 item 3 (commit at the marker, N_A exact); I5 (a).
    @Test
    fun `on a reservoir transport the hold survives the drain and the late stage still joins`() {
        val s = JoinScene()
        s.start()
        try {
            val head = ArrayList<Float>()
            for (v in drainRingToZero(s)) head.add(v)
            val emittedBefore = head.size / CH
            Thread.sleep(400)
            assertTrue("still holding after a drain-length silence", s.source.isHolding)
            assertTrue("the host still awaits the verdict", s.host.isAwaitingVerdict)
            assertTrue(s.host.acceptsContinuation)
            assertEquals("nothing was flushed through the wait", 0, s.dec.flushBegins)
            assertFalse("no end of stream through the wait", s.sw.isExhausted)
            assertEquals("a read answers 0 (not exhausted)", 0, s.sw.readInterleaved(FloatArray(8 * CH), 8))

            val b = s.bReader()
            val ticket = s.ticket(b)
            var consumed = emittedBefore.toLong()
            var commits = 0
            var committedAt = -1L
            assertTrue("the late stage is accepted", s.stage(ticket, onCommitted = { commits++; committedAt = consumed }))
            await("the crossing") { ticket.isCrossed }
            // B is now the live track of the same pipeline and, in this regime, will HOLD at its own end awaiting a verdict: the test is the bridge and declares that no successor follows.
            s.host.declareNoSuccessor()

            val rest = consumeToEnd(s.sw) { frames -> consumed = emittedBefore + frames }
            val got = (head + rest.toList()).toFloatArray()
            assertEquals("one commit", 1, commits)
            assertEquals("at exactly N_A: A's emitted frames plus the owed tail", framesA.toLong(), committedAt)
            assertEquals("the tail A still owed was 10 frames", tail, framesA - emittedBefore)
            assertArrayEquals("the join differs from the one stream decimation", wholeStreamOf(LEN_A + LEN_B), got, 0f)
            assertEquals(0, s.dec.resets)
            assertEquals(1, s.dec.flushBegins)
            assertEquals(1, s.factoryCalls[0])
        } finally {
            s.close()
        }
    }

    // TA1: queue-session scene, no next track (or a legacy payload, or a failed or cancelled prewarm: every one of those bridge points makes the same call, [DsdJoinHost.declareNoSuccessor]; the bridge's own points are
    //      `QueueEventBridgeHoldVerdictTest`). A's frames drained to ZERO, 300 ms of waiting, then the verdict END. Asserts: the HOLD ends in a flush AT ONCE (flushBegins 1 within the deadline), staging is refused from here
    //      on (a ticket staged afterwards returns false), and the consumer RE-ENTERING emission reads exactly the 10 frames A still owed and then the end of stream: the total delivered is N_A = 600 frames exactly, equal sample
    //      for sample to the never-held stream of A alone (nothing cut off, nothing repeated). The declaration is idempotent (a second call changes nothing).
    // TA2: when the last track of the queue (or a track whose successor cannot join) is being played on a reservoir DAC, it still plays to its very last sample, never cut half a second before the end.
    // TA3: cure contract 11.11 item 1 ("the declaration is raised at the bridge points that already know no continuation will come") and design (a) END ("flush+EOS. A's owed tail is emitted on re-entry, and nothing is cut"); the
    //      Regent's "Any content cut-off is a no-go".
    @Test
    fun `a no successor verdict flushes the owed tail and ends the stream with every frame`() {
        val s = JoinScene()
        s.start()
        try {
            val all = ArrayList<Float>()
            for (v in drainRingToZero(s)) all.add(v)
            Thread.sleep(300)
            assertTrue(s.host.isAwaitingVerdict)
            assertEquals(0, s.dec.flushBegins)
            s.host.declareNoSuccessor()
            s.host.declareNoSuccessor()
            await("the HOLD ends in a flush at once") { s.dec.flushBegins == 1 }
            assertFalse(s.host.acceptsContinuation)
            assertFalse("a stage after the verdict is refused", s.stage(s.ticket(s.bReader())))
            val tailSamples = consumeToEnd(s.sw)
            assertEquals("the owed tail is exactly the filter's leading trim", tail, tailSamples.size / CH)
            for (v in tailSamples) all.add(v)
            assertEquals("N_A frames in all", framesA, all.size / CH)
            assertArrayEquals("A whole, equal to the never-held stream", wholeStreamOf(LEN_A), all.toFloatArray(), 0f)
            assertTrue(s.sw.isExhausted)
            assertEquals(1, s.dec.flushBegins)
            assertEquals(0, s.dec.resets)
        } finally {
            s.close()
        }
    }

    // TA1: the prewarm's pre-read FAILS (B's first read throws) while the HOLD waits with the ring at zero: primedDsdReader returns null, NOTHING is staged (the host's slot empty, nothing pending on the swappable), B's reader
    //      is the prewarm's to close (closeCount 0 until it does) and A's producer never touched it. The HOLD does NOT end by itself - the host is still awaiting a verdict - for 300 ms (flushBegins 0, isAwaitingVerdict true);
    //      the verdict that follows (the coordinator's derived END) is honoured: declareEndIfAwaiting flushes A's tail and the consumer reads A whole.
    // TA2: when the next track cannot be opened at the moment the first is about to end, the first still plays whole to its end and the next one then starts the ordinary way.
    // TA3: coda contract 11.15 item 2 (a pre-read failure takes the prewarm's fallback); contract 11.10 item 6 in the awaited regime; a failed prewarm must not wedge the HOLD: the END verdict still resolves it.
    @Test
    fun `a failed pre-read in the prewarm leaves the hold awaiting the verdict which then ends it whole`() {
        val s = JoinScene()
        s.start()
        try {
            val all = ArrayList<Float>()
            for (v in drainRingToZero(s)) all.add(v)
            val b = s.bReader(failImmediately = true)
            assertNull(primedDsdReader(b))
            assertNull(s.host.staged())
            assertFalse(s.sw.hasPendingSwap)
            assertEquals("the helper closes nothing", 0, b.closeCount)
            b.close()
            Thread.sleep(300)
            assertEquals("the hold persists after the failed prewarm", 0, s.dec.flushBegins)
            assertTrue(s.host.isAwaitingVerdict)
            assertTrue(s.host.declareEndIfAwaiting())
            for (v in consumeToEnd(s.sw)) all.add(v)
            assertArrayEquals("A whole", wholeStreamOf(LEN_A), all.toFloatArray(), 0f)
            assertEquals(1, b.calls)
        } finally {
            s.close()
        }
    }

    // TA1: no starvation fuse through a drain-length wait. The producer's own B7 fuse is 5 s of zero frames from upstream; a HOLD is not starvation (the source answers 0 with isExhausted false by design, and the HOLD branch
    //      clears the fuse's clock). queue-session scene, ring drained to zero, then 5.6 s of REAL time (longer than the 5 s fuse): asserts the producer thread is still alive, the ring was neither closed nor ended, the
    //      source still HOLDs, nothing was flushed, and the late stage of B STILL joins after the wait (a crossing is made, the commit lands at N_A). One test of this length by design.
    // TA2: a track whose successor is still being prepared, on a DAC with a deep buffer, never makes the player give up waiting and stop playback with an error.
    // TA3: cure contract 11.11 item 1 / design (d) ("a JVM pin that no fuse fires ... through the wait"); the B7 law (unbounded silence from a stalled decoder is a failure) NOT weakened for a stalled decoder: this wait is
    //      declared, owned by the bridge's verdict, and bounded by it.
    @Test
    fun `the producer fuse does not fire through a hold longer than the fuse`() {
        val s = JoinScene()
        s.start()
        try {
            val head = ArrayList<Float>()
            for (v in drainRingToZero(s)) head.add(v)
            Thread.sleep(5_600)
            assertTrue("the producer thread survived the wait", s.pipeline.producerThread.isAlive)
            assertFalse(s.pipeline.buffer.isClosed)
            assertFalse(s.sw.isExhausted)
            assertTrue(s.source.isHolding)
            assertEquals(0, s.dec.flushBegins)
            val ticket = s.ticket(s.bReader())
            var commits = 0
            assertTrue(s.stage(ticket, onCommitted = { commits++ }))
            await("the crossing after a long wait") { ticket.isCrossed }
            s.host.declareNoSuccessor()  // B is the live track now and would hold at its own end: the bridge declares no successor
            consumeToEnd(s.sw)
            assertEquals(1, commits)
        } finally {
            s.close()
        }
    }

    // TA1: a STOP interrupts a reservoir hold at once (T14, a skip and a stop all end a producer through requestStop): queue-session scene, ring drained, a primed ticket staged; stopAndJoin returns with the producer thread
    //      dead inside the 2 s bound, the ticket is DEAD with its reader closed once, the host is closed to staging and the ring reads exhausted (EOS signalled). A SEEK interrupts it too and VOIDS an earlier verdict: after
    //      declareNoSuccessor(), requestSeek(0) makes the host accept a continuation again (reopen), the track plays from its start and HOLDs again at its end awaiting a new verdict, with nothing flushed by the old one.
    // TA2: skipping or seeking while the next track is being prepared never leaves a thread waiting for a successor of a track the listener has left.
    // TA3: cure contract 11.11 item 1 ("It ends on one of: a staged ticket that crosses, a no-successor declaration, a seek, or a stop"); the host KDoc on reopen ("the earlier no-successor verdict is void").
    @Test
    fun `a stop ends a reservoir hold and a seek voids the verdict`() {
        val stopped = JoinScene()
        stopped.start()
        try {
            drainRingToZero(stopped)
            val b = stopped.bReader()
            val t = stopped.ticket(b)
            assertTrue(stopped.stage(t, onCommitted = { }, onDead = { }))
            stopped.pipeline.stopAndJoin(2_000)
            assertFalse("the producer thread ended", stopped.pipeline.producerThread.isAlive)
            assertEquals(DsdContinuationTicket.State.DEAD, t.state)
            assertEquals(1, b.closeCount)
            assertTrue(stopped.host.isClosed)
            assertFalse(stopped.host.acceptsContinuation)
        } finally {
            stopped.close()
        }

        val s = JoinScene()
        s.start()
        try {
            drainRingToZero(s)
            s.host.declareNoSuccessor()
            await("the declared verdict flushed") { s.dec.flushBegins == 1 }
            s.pipeline.requestSeek(0L)
            await("the seek reopened staging") { s.host.acceptsContinuation }
            await("the track plays again and holds at its end") { s.source.isHolding && s.pipeline.buffer.availableFrames > 0 }
            assertTrue("the old verdict is void: the new end awaits its own", s.host.isAwaitingVerdict)
            assertEquals("the seek reset the decimator, the old verdict flushed once", 1, s.dec.resets)
        } finally {
            s.close()
        }
    }

    // TA1: the NON-QUEUE session (CC1): a host built declared no-successor. The HOLD ends at the track's end AT ONCE (flushBegins 1 within the deadline, whatever the ring level), the host is closed, accepts no continuation
    //      and never awaits (isAwaitingVerdict false before and after), a stage is REFUSED (false, B's reader untouched beyond the prewarm's own pre-read: calls 1, closeCount 0), and the consumer reads A whole - equal
    //      sample for sample to the never-held stream of A, the bytes the old self-decided HOLD (with nothing staged) delivered - then the end of stream. The tail is whole with flush+EOS: N_A frames in all, the
    //      decimator flushed once and never reset. Run twice: the consumer reading first, and not.
    // TA2: a track played outside a queue (a single file) still plays to its very last sample and ends cleanly; it neither waits for a successor that does not exist nor loses its tail.
    // TA3: coda contract 11.15 item 1 ("A non-queue session's join host is built already declared no-successor ... the output is the same as today's SELF_DECIDE with nothing staged (the tail is whole), and this is pinned").
    @Test
    fun `a non queue host ends its hold at the end of the track with the tail whole`() {
        for (drain in listOf(true, false)) {
            val s = JoinScene(declaredNoSuccessor = true)
            s.start()
            try {
                assertFalse("never awaits", s.host.isAwaitingVerdict)
                assertFalse(s.host.acceptsContinuation)
                val all = ArrayList<Float>()
                if (drain) await("A's frames in the ring") { s.pipeline.buffer.availableFrames > 0 }
                await("the HOLD ended in a flush at once") { s.dec.flushBegins == 1 }
                val b = s.bReader()
                assertFalse("a stage is refused", s.stage(s.ticket(b)))
                assertEquals("B untouched beyond the prewarm's pre-read", 1, b.calls)
                assertEquals(0, b.closeCount)
                for (v in consumeToEnd(s.sw)) all.add(v)
                assertEquals("N_A frames in all", framesA, all.size / CH)
                assertArrayEquals("A whole, equal to the never-held stream", wholeStreamOf(LEN_A), all.toFloatArray(), 0f)
                assertTrue(s.sw.isExhausted)
                assertEquals(1, s.dec.flushBegins)
                assertEquals(0, s.dec.resets)
                assertTrue(s.host.isClosed)
                assertFalse(s.host.isAwaitingVerdict)
            } finally {
                s.close()
            }
        }
    }

    // TA1: the declared verdict SURVIVES A SEEK. A non-queue host: the track ends (flush once); the consumer reads A; requestSeek(300) restarts production (reopen); the track plays again from the seek and its HOLD ENDS AGAIN
    //      at the end in a second flush (flushBegins 2, resets 1) with the tail whole - equal sample for sample to the never-held stream of A seeked to frame 300 - and the host STILL never awaits and still refuses
    //      staging. A reopen that cleared the verdict would leave the HOLD waiting forever for a bridge that does not exist.
    // TA2: seeking in a single file played outside a queue never makes the track hang at its end after the seek.
    // TA3: coda contract 11.15 item 1 / the host's reopen KDoc ("A host built declaredNoSuccessor returns to that verdict").
    @Test
    fun `a non queue host returns to its declared verdict after a seek`() {
        val s = JoinScene(declaredNoSuccessor = true)
        s.start()
        try {
            await("the first HOLD ended") { s.dec.flushBegins == 1 }
            consumeToEnd(s.sw)
            s.requestSeek(300L)
            await("the second HOLD ended in a flush, not a wait") { s.dec.flushBegins == 2 }
            assertEquals(1, s.dec.resets)
            assertFalse(s.host.isAwaitingVerdict)
            assertFalse(s.host.acceptsContinuation)
            val got = consumeToEnd(s.sw)
            assertArrayEquals("the tail after the seek is whole", streamFromFrame(LEN_A, 300L), got, 0f)
        } finally {
            s.close()
        }
    }

    // TA1: the pairing is checked at construction: BufferedDsdPcmPipeline.wrap throws IllegalArgumentException for a hold-permitted DsdToPcmSource with no join host, for a join host with a source that was not told it may
    //      hold, and for a host that drives a different source than the one wrapped. The paired construction (a JoinScene) succeeds.
    // TA2: none directly (structural); a source that may HOLD with no host to end the hold would answer zero forever with "not exhausted" and hang the session.
    // TA3: cure contract 11.11 item 6 (the P2 "the hold-permitted/host pairing by convention").
    @Test
    fun `wrap refuses an unpaired hold source or host`() {
        val a = JoinScene()
        val bare = DsdToPcmSource(SwappableDsdByteSource(ExtendableDsdReader(CH, 100)), DsdBitOrder.MSB_FIRST, 352_800, true) { _, _, _ -> JoinDecimator(CH, 2, TRIM) }
        val notHold = DsdToPcmSource(SwappableDsdByteSource(ExtendableDsdReader(CH, 100)), DsdBitOrder.MSB_FIRST, 352_800, false) { _, _, _ -> JoinDecimator(CH, 2, TRIM) }
        try {
            BufferedDsdPcmPipeline.wrap(upstream = bare, format = JoinScale.FORMAT, bufferCapacityFrames = 2_000)
            org.junit.Assert.fail("a hold-permitted source with no host must be refused")
        } catch (_: IllegalArgumentException) { }
        try {
            BufferedDsdPcmPipeline.wrap(upstream = notHold, format = JoinScale.FORMAT, bufferCapacityFrames = 2_000, join = a.host)
            org.junit.Assert.fail("a host with a source that may not hold must be refused")
        } catch (_: IllegalArgumentException) { }
        try {
            BufferedDsdPcmPipeline.wrap(upstream = bare, format = JoinScale.FORMAT, bufferCapacityFrames = 2_000, join = a.host)
            org.junit.Assert.fail("a host driving another source must be refused")
        } catch (_: IllegalArgumentException) { }
        assertNotNull(a.pipeline)
    }
}
