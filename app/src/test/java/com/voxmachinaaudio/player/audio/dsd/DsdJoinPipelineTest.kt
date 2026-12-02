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

import com.voxmachinaaudio.player.audio.PcmFloatSource
import com.voxmachinaaudio.player.audio.source.HotSwappableResamplerSource
import com.voxmachinaaudio.player.audio.transform.ResamplePlan
import com.voxmachinaaudio.player.audio.transform.ResamplerFilterMode
import com.voxmachinaaudio.player.audio.dsd.JoinScale.BPF
import com.voxmachinaaudio.player.audio.dsd.JoinScale.CH
import com.voxmachinaaudio.player.audio.dsd.JoinScale.L_MIN_FRAMES
import com.voxmachinaaudio.player.audio.dsd.JoinScale.LEN_A
import com.voxmachinaaudio.player.audio.dsd.JoinScale.LEN_B
import com.voxmachinaaudio.player.audio.dsd.JoinScale.RATE
import com.voxmachinaaudio.player.audio.dsd.JoinScale.TRIM
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Unfolded Descent, G2-B (contract 11.10 items 3, 5, 6, 8; the cure contract 11.11): the REAL producer thread ([BufferedDsdPcmPipeline] with its [DsdJoinHost]), the real ring with its boundary marker, the real
 * [com.voxmachinaaudio.player.audio.source.SwappablePcmSource] staged continuation and a real [HotSwappableResamplerSource] (its resampler a deterministic double that obeys the exact-totals law), end to end on the
 * plain JVM. The coda (CC1, CC3): a QUEUE session's HOLD awaits its verdict; the staged ticket is PRIMED by the join prewarm (the pre-read of B's first chunk is the test thread's here, as it is the prewarm thread's in
 * the engine) and A's producer never reads B before the cross. A NON-QUEUE session's host is built declared no-successor (`DsdReservoirHoldTest`, `DsdJoinCodaTest`). The decimator is the byte- and history-dependent
 * [JoinDecimator] fake; the bytes are [ExtendableDsdReader]s (track A beneath the crossing swappable, track B the staged ticket's reader). The scene is [JoinScene]. No native library; no peer code (L7). Each test carries TA1 (the mechanical assertion), TA2 (what a listener loses), TA3 (the invariant it binds), per Doctrine/test_attestation_charter.md.
 */
class DsdJoinPipelineTest {

    private fun await(what: String, timeoutMs: Long = 5_000, cond: () -> Boolean) = awaitCondition(what, timeoutMs, cond)

    // TA1: the full path on a real producer thread. Track A (1_200 bytes per channel = N_A 600 frames) HOLDs with 590 frames in the ring; a ticket for track B (1_000 bytes, 500 frames) is staged on the swappable AND on the
    //      producer host. Asserts, in order: (1) B's first chunk was PRE-READ by the prewarm (the test thread) before the stage - B's reader was read exactly once, A's reader is still open - and A's PRODUCER reads nothing of B
    //      before the crossing (200 ms of waiting while the ring holds more than L_min = 250 frames: B's read count is still 1, the ticket uncrossed); (2) once the consumer has drained the ring to 250 the producer crosses; (3) in the window between the crossing and the
    //      commit isCommitInFlight, isJoinCrossed and hasPendingSwap are true, withCommitExcluded reports in-flight, cancelContinuation() and cancelPendingSwap() are REFUSED (the ticket stays crossed) and isExhausted is
    //      false; (4) the commit fires exactly once, with the consumer's frame count at EXACTLY N_A = 600, receives B's duration (500), sees isCommitInFlight true inside the callback; (5) the stream the consumer reads across
    //      the join equals, sample for sample, the one-stream decimation of the byte concatenation; (6) the decimator factory was called once, the decimator was never reset and flushed once (at B's end), isCommitInFlight is
    //      false afterwards and nothing is pending; (7) teardown: A's reader was closed exactly once (by the crossing) and B's exactly once (with the pipeline).
    // TA2: when one DSD track follows another in the same format, the listener hears the second begin on the very next sample after the first, the music continuous through the filter, and the player moves to the new track
    //      exactly when its first sample is played; no edit can corrupt the join once the bytes are committed to it.
    // TA3: contract 11.10 items 3 (marker at N_A, commit at the marker), 5 (cross at L_min; isCommitInFlight from the crossing; cancel refused after it), 6 (pre-read before the crossing) and 8 (the plain-JVM proof list: one-stream
    //      equivalence through the real ring); I5 (a); I3 (the join builds no decimator); Law TR6 (the callback chain runs inside the read).
    @Test
    fun `a real producer crosses at L_min and the consumer commits at the marker with the one stream equality`() {
        val s = JoinScene()
        s.start()
        try {
            val b = s.bReader()
            val ticket = s.ticket(b)
            var committedAt = -1L
            var committedDuration = -1L
            var inFlightInsideCallback = false
            var commits = 0
            var consumed = 0L
            assertTrue(s.stage(ticket, onCommitted = { d ->
                commits++; committedAt = consumed; committedDuration = d; inFlightInsideCallback = s.sw.isCommitInFlight
            }))

            assertEquals("B's first chunk was pre-read once, by the prewarm, before any stage", 1, b.calls)
            assertEquals(0, s.aReader.closeCount)
            Thread.sleep(200)
            assertTrue("no crossing while the ring holds more than L_min", ticket.state == DsdContinuationTicket.State.STAGED && !ticket.isCrossed)
            assertEquals("A's producer read nothing of B before the cross", 1, b.calls)

            // The consumer drains to L_min: the producer crosses.
            val head = ArrayList<Float>()
            val surplus = drainRingToLMin(s, head)
            consumed += surplus
            await("the crossing") { ticket.isCrossed }
            s.host.declareNoSuccessor()   // B would hold at its own end: the bridge declares that no successor follows

            // The window: crossed, not committed.
            assertTrue(s.sw.isCommitInFlight)
            assertTrue(s.sw.isJoinCrossed)
            assertTrue(s.sw.hasPendingSwap)
            assertTrue(s.sw.withCommitExcluded { inFlight -> inFlight })
            assertFalse("a cancel after the crossing is refused", s.sw.cancelContinuation())
            s.sw.cancelPendingSwap()
            assertTrue("cancelPendingSwap does not cancel a crossed ticket", ticket.isCrossed)
            assertTrue(s.sw.isJoinCrossed)
            assertFalse(s.sw.isExhausted)
            assertEquals("A's reader is closed by the crossing, once", 1, s.aReader.closeCount)

            val tail = consumeToEnd(s.sw) { frames -> consumed = surplus + frames }
            val got = (head + tail.toList()).toFloatArray()
            assertEquals("the commit fired once", 1, commits)
            assertEquals("at exactly N_A", (LEN_A / BPF).toLong(), committedAt)
            assertEquals(500L, committedDuration)
            assertTrue("the chain runs inside the commit window", inFlightInsideCallback)
            assertFalse(s.sw.isCommitInFlight)
            assertFalse("the commit consumed the staged request", s.sw.hasPendingSwap)
            assertArrayEquals("the join differs from the one stream decimation", wholeStreamOf(LEN_A + LEN_B), got, 0f)
            assertEquals(1, s.factoryCalls[0])
            assertEquals(0, s.dec.resets)
            assertEquals(1, s.dec.flushBegins)
            s.pipeline.stopAndJoin(2_000)
            assertEquals(1, s.aReader.closeCount)
            assertEquals("B's reader is closed exactly once, with the pipeline", 1, b.closeCount)
        } finally {
            s.close()
        }
    }

    /** A resampler double obeying the exact-totals law: output after consuming N input frames is ceil(N * out / in), delivered as the input is pulled. It writes no data. */
    private class Rate(private val up: PcmFloatSource, private val inRate: Int, private val outRate: Int) : PcmFloatSource {
        var consumed = 0L
        var delivered = 0L
        override val sampleRateHz: Int = outRate
        override val channelCount: Int get() = up.channelCount
        override val sourceBitDepth: Int get() = up.sourceBitDepth
        private fun target(): Long = (consumed * outRate + inRate - 1) / inRate
        override val isExhausted: Boolean get() = up.isExhausted && delivered >= target()
        override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int {
            if (target() - delivered <= 0) {
                val pull = maxOf(1, requestedFrames.toLong() * inRate / outRate).toInt()
                consumed += up.readInterleaved(FloatArray(pull * channelCount), pull)
            }
            val give = (target() - delivered).coerceAtMost(requestedFrames.toLong()).coerceAtLeast(0L).toInt()
            delivered += give
            return give
        }
        override fun close() = Unit
    }

    // TA1: the same join read THROUGH a real HotSwappableResamplerSource (input 1 kHz, output 2 kHz, the exact-totals double as its resampler factory). The commit callback is the bridge's shape: hws.reconfigure(1_000)
    //      (same rate: the kernel is RETAINED) then hws.atOutgoingEnd { record the output cursor }. Asserts the boundary action ran exactly once at output index ceil(N_A * 2) = 1_200 (the exact index of A's last output frame + 1,
    //      computed from the resampler's exact totals, NOT a chunk later), the resampler factory was called ONCE (the same-rate reconfigure at the commit built no second kernel), and the total output is
    //      ceil(total input * 2) with total input = (A+B)/BPF = 1_100 frames, i.e. 2_200 frames.
    // TA2: the new track's offset, marker and gain land on its first audible frame even though a session resampler sits between the join and the transport, and the resampler is not torn down at the join.
    // TA3: contract 11.10 item 3 ("HWSS same-rate reconfigure retains its kernel, and outgoingEndIndex places the boundary") and item 8 ("atOutgoingEnd fires at the right output index through a HotSwappableResamplerSource
    //      with its fake resamplerFactory"); I2 (exact totals); the True Boundary rite's placeBody (unchanged above the ring).
    @Test
    fun `the boundary action fires at the exact output index through the hot swappable resampler and the kernel is retained`() {
        val s = JoinScene()
        s.start()
        try {
            val b = s.bReader()
            val ticket = s.ticket(b)
            var factoryBuilds = 0
            val hws = HotSwappableResamplerSource(
                inner = s.sw, inputRateHz = RATE, outputRateHz = 2 * RATE, filterMode = ResamplerFilterMode.MATHEMATICAL,
                resamplerFactory = { up, plan: ResamplePlan -> factoryBuilds++; Rate(up, plan.sourceRateHz, plan.targetRateHz) },
                resamplerCeilingExceeded = { _, _, _, _ -> false },
            )
            var written = 0L
            val ranAt = ArrayList<Long>()
            assertEquals("the initial kernel", 1, factoryBuilds)
            assertTrue(s.stage(ticket, onCommitted = {
                hws.reconfigure(RATE)
                hws.atOutgoingEnd { ranAt.add(written) }
            }))
            // Drain the consumer side to L_min through the resampler (output frames are twice the input frames).
            val buf = FloatArray(256 * CH)
            val deadline = System.nanoTime() + 10_000L * 1_000_000
            while (s.pipeline.buffer.availableFrames > L_MIN_FRAMES) {
                written += hws.readInterleaved(buf, 64)
                assertTrue("drain timed out", System.nanoTime() < deadline)
            }
            await("the crossing") { ticket.isCrossed }
            s.host.declareNoSuccessor()   // B would hold at its own end: the bridge declares that no successor follows
            assertTrue(s.sw.isCommitInFlight)
            while (!hws.isExhausted) {
                assertTrue("the stream never ended", System.nanoTime() < deadline)
                val n = hws.readInterleaved(buf, 64)
                if (n == 0) Thread.sleep(1) else written += n
            }
            assertEquals("the boundary action ran exactly once", 1, ranAt.size)
            assertEquals("at ceil(N_A * out / in)", 2L * (LEN_A / BPF), ranAt[0])
            assertEquals("the kernel was retained across the same-rate commit", 1, factoryBuilds)
            assertEquals("total output = ceil(total input * 2)", 2L * ((LEN_A + LEN_B) / BPF), written)
            assertFalse("the commit consumed the staged request", s.sw.hasPendingSwap)
        } finally {
            s.close()
        }
    }

    // TA1: a ticket whose expected generation has moved on by the crossing (the engine advanced past B: a skip, a new queue) is DISCARDED, not crossed: asserts that, with the generation changed after staging and before the
    //      ring reaches L_min, the producer does NOT cross (the ticket ends DEAD), B's reader is closed exactly once and never again, the crossing swappable still reads A's reader (A's reader is not closed), A's tail is
    //      flushed ONCE and the stream ENDS: the consumer reads exactly the never-joined stream of A alone (floor(A/BPF)+0 frames, equal sample for sample), the staged-continuation onDead callback fires once, no commit
    //      callback fires, and the swappable is exhausted at the end.
    // TA2: if the queue moved on while the second track was being prepared, the first track still ends cleanly with its tail, and the player cold-starts whatever is next; the stale next track is never spliced in.
    // TA3: contract 11.10 item 5/6 (the generation guard at the crossing; "a stale generation is discarded"; a dead ticket resolves to a cold start); the SwappablePcmSource TR6(a) preventive guard's analogue.
    @Test
    fun `a stale generation is discarded at the crossing and track A ends whole`() {
        val s = JoinScene()
        s.start()
        try {
            val b = s.bReader()
            val ticket = s.ticket(b)
            var commits = 0
            var dead = 0
            assertTrue(s.stage(ticket, onCommitted = { commits++ }, onDead = { dead++ }))
            s.generation.set(8L)                     // the engine moved on
            drainRingToLMin(s)
            await("the stale ticket dies at the crossing") { ticket.state == DsdContinuationTicket.State.DEAD }
            s.host.declareNoSuccessor()   // the dead ticket resolves to a cold start: the coordinator's END
            val tail = consumeToEnd(s.sw)
            assertEquals("no commit", 0, commits)
            assertEquals("the dead ticket resolves to a cold start once", 1, dead)
            assertTrue(s.sw.isExhausted)
            assertEquals("B's reader closed exactly once", 1, b.closeCount)
            assertEquals("A's reader is not closed by a refused crossing until the pipeline ends", 0, s.aReader.closeCount)
            assertEquals(1, s.dec.flushBegins)
            assertEquals(0, s.dec.resets)
            val aAlone = wholeStreamOf(LEN_A)
            assertEquals("the ring still held L_min frames of A plus its flushed tail", L_MIN_FRAMES + TRIM, tail.size / CH)
            assertArrayEquals("the tail of A equals the never-joined stream's tail", aAlone.copyOfRange(aAlone.size - tail.size, aAlone.size), tail, 0f)
        } finally {
            s.close()
        }
    }

    // TA1: a B reader that FAILS on its first read, in the PREWARM's pre-read (the coda moved the pre-read out of A's producer): primedDsdReader returns null, so nothing is staged (no ticket, no host slot, nothing pending
    //      on the swappable), the caller still owns B's reader (closeCount 0 until the prewarm closes it, here once by the test as the bridge does) and A's producer never touched it (calls 1: the prewarm's read only). A
    //      is untouched: the host still awaits its verdict, nothing flushed; the verdict that follows (the coordinator's derived END, the prewarm's fallback to legacy or cold) ends A whole - equal sample for sample to the
    //      never-joined stream of A alone - no commit, no onDead, the decimator never reset.
    // TA2: a second track that cannot be opened at the moment the first ends never costs the first track a sample: it plays whole, and the player falls back to starting the next track the ordinary way.
    // TA3: coda contract 11.15 item 2 ("A pre-read failure takes the prewarm's existing legacy or cold fallback"); G2-B contract 11.10 item 6 (A flushes and EOSes normally when B cannot cross).
    @Test
    fun `a failed pre-read in the prewarm stages nothing and track A flushes normally`() {
        val s = JoinScene()
        s.start()
        try {
            await("the HOLD began") { s.source.isHolding && s.pipeline.buffer.availableFrames > L_MIN_FRAMES }
            val b = s.bReader(failImmediately = true)
            assertNull("the prewarm's pre-read failed: no primed reader", primedDsdReader(b))
            assertEquals("the pre-read was the only read of B", 1, b.calls)
            assertEquals("the helper closes nothing: the prewarm's fallback does", 0, b.closeCount)
            assertNull("nothing is staged on the host", s.host.staged())
            assertFalse("nothing is pending on the swappable", s.sw.hasPendingSwap)
            Thread.sleep(150)
            assertTrue("A still awaits its verdict", s.host.isAwaitingVerdict)
            assertEquals(0, s.dec.flushBegins)
            b.close()                                    // the fallback: the prewarm closes the reader it could not prime
            assertTrue("the derived END ends A", s.host.declareEndIfAwaiting())
            val all = ArrayList<Float>()
            drainRingToLMin(s, all)
            for (v in consumeToEnd(s.sw)) all.add(v)
            assertEquals(1, b.calls)
            assertEquals(1, b.closeCount)
            assertEquals("no crossing was made", 0, s.aReader.closeCount)
            assertEquals(0, s.dec.resets)
            assertEquals(1, s.dec.flushBegins)
            assertArrayEquals("A whole", wholeStreamOf(LEN_A), all.toFloatArray(), 0f)
        } finally {
            s.close()
        }
    }

    // TA1: a ticket cancelled BEFORE the crossing (the consumer-side cancelContinuation() while the producer still waits above L_min): returns true, the ticket is DEAD, B's reader closed once, the producer then ends its
    //      HOLD with the ordinary flush (no crossing, no commit, no onDead): the consumer reads A whole and the stream ends. The cancel is accepted exactly while the ticket is uncrossed.
    // TA2: removing or replacing the next track while the first is still playing leaves the first track untouched; it ends with its tail, and nothing of the removed track is heard.
    // TA3: contract 11.10 item 5 ("cancelPendingSwap refuses after the crossing" and so accepts before it); item 7 (legacy is the fallback); Law TR6 cancel semantics.
    @Test
    fun `a cancel before the crossing is accepted and track A ends whole`() {
        val s = JoinScene()
        s.start()
        try {
            val b = s.bReader()
            val ticket = s.ticket(b)
            var commits = 0
            var dead = 0
            assertTrue(s.stage(ticket, onCommitted = { commits++ }, onDead = { dead++ }))
            assertTrue("a cancel before the crossing is accepted", s.sw.cancelContinuation())
            assertEquals(DsdContinuationTicket.State.DEAD, ticket.state)
            assertEquals(1, b.closeCount)
            assertFalse(s.sw.hasPendingSwap)
            val all = ArrayList<Float>()
            drainRingToLMin(s, all)
            s.host.declareNoSuccessor()   // the cancelled continuation resolves to the coordinator's END
            for (v in consumeToEnd(s.sw)) all.add(v)
            assertEquals(0, commits)
            assertEquals(0, dead)
            assertEquals(1, b.closeCount)
            assertEquals(0, s.aReader.closeCount)
            assertArrayEquals("A whole", wholeStreamOf(LEN_A), all.toFloatArray(), 0f)
        } finally {
            s.close()
        }
    }

    // TA1: the producer is stopped while it HOLDs with a primed, uncrossed ticket staged (a terminal producer): the ticket goes DEAD and B's reader is closed once; a new ticket staged on the terminal pipeline is
    //      REFUSED (the host's stage returns false: fail closed, the caller cold-starts); the consumer reads the ring's A frames, finds the ring exhausted with the ticket never crossed, the onDead callback fires once,
    //      no commit fires, and the swappable reads as exhausted.
    // TA2: when playback stops or fails while the next track is being prepared for a gapless join, the prepared track is released (no leaked file handle) and the player starts the next track the ordinary way.
    // TA3: contract 11.10 item 6 ("If the producer goes terminal with a ticket staged, the stage fails closed (legacy), and a dead ticket resolves to a cold start (P1-6)").
    @Test
    fun `a terminal producer with a ticket staged fails closed`() {
        val s = JoinScene()
        s.start()
        try {
            val b = s.bReader()
            val ticket = s.ticket(b)
            var commits = 0
            var dead = 0
            assertTrue(s.stage(ticket, onCommitted = { commits++ }, onDead = { dead++ }))
            s.pipeline.stopAndJoin(2_000)
            assertEquals(DsdContinuationTicket.State.DEAD, ticket.state)
            assertEquals("B's reader closed once", 1, b.closeCount)
            val lateReader = s.bReader()
            val late = s.ticket(lateReader)
            assertFalse("a ticket staged on a terminal pipeline is refused", s.host.stage(late))
            assertEquals("the refused ticket's reader is the caller's to close", 0, lateReader.closeCount)
            consumeToEnd(s.sw)
            assertEquals(0, commits)
            assertEquals("the dead ticket resolves to a cold start once", 1, dead)
            assertTrue(s.sw.isExhausted)
        } finally {
            s.close()
        }
    }

    // TA1: B's bytes FAIL after the crossing (B pre-reads its first 4_096-byte chunk, throws on its SECOND read, right after the crossing, with a ring large enough for the producer to get there at once and a 150 ms wait so it
    //      has certainly failed before the consumer reads another frame). Asserts: (1) the commit fires at EXACTLY N_A = 600 consumed frames (A whole, nothing lost), (2) the producer signalled EOS and did NOT close the ring, so the
    //      consumer then drains the B frames written before the failure (a positive number, every frame equal to the one-stream decimation at its index), and (3) the swappable then reports exhausted and the stream ends.
    // TA2: if the next track's file turns out to be damaged the moment the player has committed to it, the track that was ending still plays to its very last sample; the music then stops cleanly where B's good frames end.
    // TA3: contract 11.10 item 6 ("After the crossing, a B read error ends the stream at the marker and never truncates A"; the Fabricator's cure: EOS only after a crossing); L3 (no content is cut off).
    @Test
    fun `a read error of track B after the crossing never truncates track A`() {
        val lenB = 6_000
        val s = JoinScene(capacity = 10_000)
        s.start()
        try {
            val b = s.bReader(failFromLocalPos = 4_096, lenB = lenB)
            val ticket = s.ticket(b)
            var consumed = 0L
            var committedAt = -1L
            assertTrue(s.stage(ticket, onCommitted = { committedAt = consumed }, onDead = { }))
            val head = ArrayList<Float>()
            val surplus = drainRingToLMin(s, head)
            consumed = surplus.toLong()
            await("the crossing") { ticket.isCrossed }
            Thread.sleep(150)
            assertFalse("the ring was not closed by the failure", s.pipeline.buffer.isClosed)
            val rest = consumeToEnd(s.sw) { frames -> consumed = surplus + frames }
            val received = (head + rest.toList()).toFloatArray()
            assertEquals("the commit fired after ALL of A (N_A frames) and no earlier", (LEN_A / BPF).toLong(), committedAt)
            assertTrue("B's frames written before the failure drained", received.size / CH > LEN_A / BPF)
            val whole = wholeStreamOf(LEN_A + lenB)
            assertArrayEquals("every received frame equals the one stream decimation at its index", whole.copyOf(received.size), received, 0f)
            assertTrue(s.sw.isExhausted)
        } finally {
            s.close()
        }
    }

    // TA1: B fails AFTER the commit too: the consumer is held until the commit has fired (it reads past the marker first), then the producer's failure on B's second read behaves the same: the stream drains the B frames already
    //      written and ends; asserts the commit fired once at N_A, A is whole, every received frame equals the one-stream decimation, and the swappable is exhausted.
    // TA2: a damaged next track that fails while it plays leaves the listener with its good frames and then silence, never with a cut in the track before it.
    // TA3: contract 11.10 item 6; the Fabricator's note 1 ("A failure after the commit behaves the same way").
    @Test
    fun `a read error of track B after the commit drains what was written and ends`() {
        val lenB = 6_000
        val s = JoinScene(capacity = 10_000)
        s.start()
        try {
            val b = s.bReader(failFromLocalPos = 4_096, lenB = lenB)
            val ticket = s.ticket(b)
            var consumed = 0L
            var commits = 0
            var committedAt = -1L
            assertTrue(s.stage(ticket, onCommitted = { commits++; committedAt = consumed }, onDead = { }))
            val all = ArrayList<Float>()
            consumed = drainRingToLMin(s, all).toLong()
            await("the crossing") { ticket.isCrossed }
            val buf = FloatArray(32 * CH)
            val deadline = System.nanoTime() + 10_000L * 1_000_000
            while (commits == 0) {
                assertTrue("the commit never fired", System.nanoTime() < deadline)
                val n = s.sw.readInterleaved(buf, 32)
                if (n == 0) { Thread.sleep(1); continue }
                for (i in 0 until n * CH) all.add(buf[i])
                consumed += n
            }
            Thread.sleep(150)   // B's failure is certain by now
            for (v in consumeToEnd(s.sw)) all.add(v)
            assertEquals(1, commits)
            assertEquals((LEN_A / BPF).toLong(), committedAt)
            val received = all.toFloatArray()
            // Whether B's frames written before the failure are still unread when the failure closes the ring depends on whether the producer's failure (immediate after a primed crossing) or the consumer's commit comes first;
            // the invariant is A WHOLE (the commit landed at N_A) and that everything received is the one-stream decimation at its index.
            assertTrue("A whole was received", received.size / CH >= LEN_A / BPF)
            assertArrayEquals(wholeStreamOf(LEN_A + lenB).copyOf(received.size), received, 0f)
            assertTrue(s.sw.isExhausted)
        } finally {
            s.close()
        }
    }

    // TA1: the join floor and the format key at the host: a DsdJoinHost REFUSES a ticket whose key differs in rate or channel count (stage returns false) and accepts a matching one; a second live ticket is refused while one
    //      is staged (single slot) and a dead one is replaced; floorReached is false for a source that has delivered fewer frames than its join floor (leading trim + one chunk of frames, printed) and true once it has
    //      delivered that many; closeToStaging() abandons an uncrossed staged ticket (its reader closed), refuses further staging and withdraws the "accepts a continuation" fact; reopen() (a seek restarted production)
    //      accepts staging again.
    // TA2: a short track (a jingle) is never joined onto, and a next track in another DSD rate or channel count is not spliced onto a decimator built for a different stream: it starts the ordinary way.
    // TA3: contract 11.10 item 7 ("Legacy stays: a format change (rate or channel count); A shorter than its leading trim plus one chunk"); the format key (dsdRateHz, channelCount) of the Rebind ruling.
    @Test
    fun `the host refuses a foreign key and a short track and fails closed after it closes`() {
        val s = JoinScene()
        // No pipeline thread is started: the host is exercised directly.
        val otherRate = DsdJoinKey(s.key.dsdRateHz * 2, CH)
        val otherChannels = DsdJoinKey(s.key.dsdRateHz, CH + 1)
        for (k in listOf(otherRate, otherChannels)) {
            val foreign = DsdContinuationTicket(ExtendableDsdReader(CH, 10), k) { true }
            assertFalse("a foreign key is refused: $k", s.host.stage(foreign))
        }
        val first = DsdContinuationTicket(ExtendableDsdReader(CH, 10), s.key) { true }
        val secondReader = ExtendableDsdReader(CH, 10)
        val second = DsdContinuationTicket(secondReader, s.key) { true }
        assertTrue(s.host.stage(first))
        assertFalse("single slot: a live ticket blocks another", s.host.stage(second))
        first.cancel()
        assertTrue("a dead ticket in the slot is replaced", s.host.stage(second))

        assertFalse("nothing delivered yet: below the floor", s.host.floorReached)
        println("[G2B] join floor = ${s.source.joinFloorFrames} frames (trim $TRIM + one chunk)")
        assertTrue(s.source.joinFloorFrames >= TRIM + 1)

        val reader = secondReader
        assertTrue(s.host.acceptsContinuation)
        s.host.closeToStaging()
        assertEquals("closeToStaging abandons the uncrossed ticket and closes its reader", 1, reader.closeCount)
        assertTrue(s.host.isClosed)
        assertFalse(s.host.acceptsContinuation)
        assertFalse("a closed host refuses staging", s.host.stage(DsdContinuationTicket(ExtendableDsdReader(CH, 10), s.key) { true }))
        s.host.reopen()
        assertTrue(s.host.acceptsContinuation)
        assertTrue("a seek reopens staging", s.host.stage(DsdContinuationTicket(ExtendableDsdReader(CH, 10), s.key) { true }))
    }

    // TA1: the join floor measured. A source of 9_000 bytes per channel (delivered 4_490 frames at the HOLD) is at or above its floor (floorReached true); a source of 3_000 bytes (delivered 1_490) HOLDs too but is BELOW the
    //      floor (floorReached false), as is a source that has delivered nothing. The floor itself is leadingTrimFrames + the frames of one chunk (2_059 here), never below one trim.
    // TA2: a jingle or a stub shorter than the filter's own start-up and one chunk is never made the anchor of a gapless join: it ends the ordinary way and the next track starts cold.
    // TA3: contract 11.10 item 7 ("A shorter than its leading trim plus one chunk" stays legacy: the Senioris amended the record to this exact condition).
    @Test
    fun `the join floor separates a real track from a short stub`() {
        fun floorAfterHold(lenA: Int): Pair<Boolean, Long> {
            val s = JoinScene(lenA)
            val buf = FloatArray(512 * CH)
            var guard = 0
            while (s.source.readInterleaved(buf, 512) > 0 && guard++ < 10_000) { /* to the HOLD */ }
            assertTrue(s.source.isHolding)
            return s.host.floorReached to s.source.joinFloorFrames
        }
        val (longReached, floor) = floorAfterHold(9_000)
        val (shortReached, _) = floorAfterHold(3_000)
        assertEquals("trim + one chunk of frames", (TRIM + 2_049).toLong(), floor)
        assertTrue(longReached)
        assertFalse(shortReached)
    }

    // TA1: a single NON-joined track through the real join-capable producer of a NON-QUEUE session (the host built declared no-successor, no ticket ever staged), at three lengths: a normal one (1_200 bytes per channel), a SHORT
    //      one whose ring never fills past L_min (100 bytes per channel = 50 frames, 40 delivered) and one SHORTER THAN ITS TRIM (10 bytes = 5 frames). Asserts for each: the pipeline becomes ready (the latch counts down at
    //      the HOLD or the EOS), the consumer reads the track WHOLE (equal sample for sample to the never-held stream of the same bytes), the stream ends (exhausted, EOS arrives although the ring was already at or below
    //      L_min), the decimator was flushed once and never reset, the host is closed and accepts no continuation, and no commit or onDead callback fires for a ticket that was never staged.
    // TA2: every DSD track the engine converts to PCM, joined or not, still ends with its own last sample and then ends cleanly; the end of a track never swallows a short track or leaves a stub hanging.
    // TA3: coda contract 11.15 item 1 (a non-queue session's join host is built declared no-successor: its HOLD ends at EOF in flush+EOS, the output of a HOLD that had nothing staged); G2-A I2 (exact count; a track shorter than
    //      the trim delivers its own frames).
    @Test
    fun `a single non joined track ends whole including a short one and one shorter than its trim`() {
        for (len in listOf(LEN_A, 100, 10)) {
            val s = JoinScene(lenA = len, declaredNoSuccessor = true)
            s.start()
            try {
                val got = consumeToEnd(s.sw)
                assertArrayEquals("len $len", wholeStreamOf(len), got, 0f)
                assertTrue("len $len: ended", s.sw.isExhausted)
                assertEquals("len $len: one flush", 1, s.dec.flushBegins)
                assertEquals(0, s.dec.resets)
                if (len != 10) assertTrue("len $len: the host closed with the HOLD", s.host.isClosed)   // a track shorter than its trim never HOLDs: it exhausts
                assertFalse(s.host.acceptsContinuation)
            } finally {
                s.close()
            }
        }
    }
}
