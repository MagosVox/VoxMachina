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
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.TimeUnit

/**
 * Rite of the Unfolded Descent, G2-B CODA (contract 11.15): the proofs of CC2 (the seek veto) and CC3 (the pre-read is the prewarm's) on the REAL join-capable producer ([JoinScene]: the real producer thread, ring,
 * marker, swappable and host; fakes [ExtendableDsdReader], [JoinDecimator], [BlockingDsdReader], [SeekGatedDsdReader]). The engine's seek is `PlaybackEngine.seekTo`: the veto on the live host, then the consumer-side
 * cancel of the continuation, then the request to the producer; the scene's [JoinScene.seekVetoAndCancel] and [JoinScene.requestSeek] are those steps, separated so a stage, or a second seek, can be placed in the
 * window between them (the order in the engine is pinned by `JoinCodaSourceGrepTest`). The scale: A is 1_200 bytes per channel (600 frames), L_min 250 frames; a seek to frame 300 leaves 300 frames of A. No native
 * library; no peer code (L7). Each test carries TA1, TA2, TA3 per Doctrine/test_attestation_charter.md.
 */
class DsdJoinCodaTest {

    private fun await(what: String, timeoutMs: Long = 5_000, cond: () -> Boolean) = awaitCondition(what, timeoutMs, cond)

    /** The HOLD began and the ring is drained to ZERO: any staged ticket would cross at once. */
    private fun drainZero(s: JoinScene): FloatArray {
        await("the HOLD began with A's frames in the ring") { s.source.isHolding && s.pipeline.buffer.availableFrames > 0 }
        val n = s.pipeline.buffer.availableFrames
        val buf = FloatArray(n * CH)
        assertEquals(n, s.sw.readInterleaved(buf, n))
        return buf
    }

    /** After a seek was applied: A replays and holds again, awaiting a verdict (the veto is void), its ring non-empty. */
    private fun awaitReplayed(s: JoinScene) {
        await("A replayed and holds again, staging open") {
            s.host.acceptsContinuation && s.host.isAwaitingVerdict && s.pipeline.buffer.availableFrames > 0
        }
        var last = -1L
        var stable = 0
        await("the ring settled") {
            val w = s.pipeline.buffer.writtenFrames
            if (w == last) stable++ else { stable = 0; last = w }
            stable >= 10
        }
    }

    // TA1: CC2 ON THE REAL PRODUCER. A is held with the ring at ZERO (any primed ticket would cross at once). The seek's veto and cancel are made (the engine's order); then, IN THE WINDOW before the seek reaches the producer,
    //      the bridge stages B (the swappable first, the host second). Asserts: the stage is REFUSED (false) - the ticket is not in the host's slot, B's reader is untouched (read once, by the prewarm; never closed), the
    //      swappable holds no request - and over 150 ms nothing crosses (A's reader is not closed: a crossing closes it; the ticket is still STAGED, never CROSSED). The seek is then requested: the producer applies it (one
    //      decimator reset), A replays from frame 300 and holds again with staging open (the veto voided by the applied seek), and after the derived END the stream the consumer reads is, sample for sample, A seeked to
    //      frame 300: B is never heard at A's position and never heard at all. POSITIVE CONTROL (the window is real): the same script WITHOUT the veto (only the consumer-side cancel, the pre-coda engine) accepts the
    //      stage, the producer CROSSES at once, and then applies the seek to B's reader (B's reader is seeked to byte 600 - B at A's position).
    // TA2: a listener who seeks within the last moments of a track never hears the next track's first notes at the wrong place, and never hears the next track twice.
    // TA3: coda contract 11.15 item 3 (CC2: "from the moment seekTo cancels the continuation until the producer has applied that seek, no ticket can cross"); Errant finding CC2.
    @Test
    fun `a ticket staged in the seek window never crosses and the seek lands on A alone`() {
        val control = JoinScene()
        control.start()
        try {
            drainZero(control)
            control.sw.cancelContinuation()                       // the pre-coda engine: no veto
            val b = control.bReader()
            val t = control.ticket(b)
            assertTrue("control: the window accepts the stage", control.stage(t))
            await("control: B crossed in the window") { t.isCrossed }
            control.requestSeek(300L)
            await("control: the producer sought B's reader to A's position") { b.seeks.isNotEmpty() }
            assertEquals(listOf(600L), b.seeks)
        } finally {
            control.close()
        }

        val s = JoinScene()
        s.start()
        try {
            drainZero(s)
            val stamp = s.seekVetoAndCancel()
            val b = s.bReader()
            val t = s.ticket(b)
            assertFalse("the stage in the window is refused", s.stage(t))
            assertNull(s.host.staged())
            assertFalse(s.sw.hasPendingSwap)
            Thread.sleep(150)
            assertFalse("nothing crossed", t.isCrossed)
            assertEquals("the bridge withdrew the refused ticket without closing its reader", DsdContinuationTicket.State.DEAD, t.state)
            assertEquals("A's reader is not closed by a crossing", 0, s.aReader.closeCount)
            assertEquals("B untouched beyond the prewarm's pre-read", 1, b.calls)
            assertEquals(0, b.closeCount)
            assertTrue(b.seeks.isEmpty())
            s.requestSeek(300L, stamp)
            awaitReplayed(s)
            assertEquals("the seek was applied once", 1, s.dec.resets)
            assertTrue(s.host.declareEndIfAwaiting())
            val got = consumeToEnd(s.sw)
            assertArrayEquals("A from frame 300, whole", streamFromFrame(LEN_A, 300L), got, 0f)
            assertTrue(b.seeks.isEmpty())
            assertEquals(0, s.aReader.closeCount)
        } finally {
            s.close()
        }
    }

    // TA1: the veto's KILL. A ticket already staged on the host (ring above L_min, so it waits uncrossed, primed) when the veto is raised - the consumer-side cancel NOT made, so only the host's own kill can save it - is
    //      DEAD at once, its reader closed once, and staging refuses from then on; draining the ring to L_min then crosses NOTHING (the HOLD ends in a flush; A whole). Host-level control on an unstarted scene: a CROSSED
    //      ticket is not touched by the veto (still CROSSED, its reader not closed).
    // TA2: a seek that arrives while the next track is already waiting never lets that track in behind it.
    // TA3: coda contract 11.15 item 3 ("It kills any uncrossed ticket (no yield to a primed ticket)"); the host's vetoForSeek KDoc.
    @Test
    fun `the veto kills an uncrossed staged ticket and spares a crossed one`() {
        val s = JoinScene()
        s.start()
        try {
            await("the HOLD began") { s.source.isHolding && s.pipeline.buffer.availableFrames > L_MIN_FRAMES }
            val b = s.bReader()
            val t = s.ticket(b)
            assertTrue(s.stage(t))
            s.host.vetoForSeek()
            assertEquals(DsdContinuationTicket.State.DEAD, t.state)
            assertEquals("B's reader closed once by the kill", 1, b.closeCount)
            assertFalse(s.host.acceptsContinuation)
            drainRingToLMin(s)
            await("the hold ended under the veto") { s.dec.flushBegins == 1 }
            assertFalse("the killed ticket never crossed", t.isCrossed)
            assertEquals(0, s.aReader.closeCount)
        } finally {
            s.close()
        }

        val u = JoinScene()
        try {
            val b = u.bReader()
            val t = DsdContinuationTicket(requireNotNull(primedDsdReader(b)), u.key) { true }
            assertTrue(u.host.stage(t))
            assertTrue(t.cross() != null)
            u.host.vetoForSeek()
            assertEquals("a crossed ticket is past recall", DsdContinuationTicket.State.CROSSED, t.state)
            assertEquals(0, b.closeCount)
        } finally {
            u.close()
        }
    }

    // TA1: CC2, THE TWO-SEEK INTERLEAVE (mandatory). A is held, ring at zero; A's reader gates its seek. Seek 1 is made (veto, cancel, request 500); the producer enters the application of seek 1 and BLOCKS inside the byte
    //      seek, BEFORE its reopen(). Seek 2's veto is then raised (its request not yet made - the window of seek 2). The gate opens: seek 1's reopen runs while seek 2's veto is outstanding. Asserts: A replays its last 100
    //      frames and the HOLD ENDS AGAIN in a flush (flushBegins one more than before) - the veto of seek 2 survived seek 1's reopen, the host does not accept a continuation - and a stage attempted now is REFUSED, no
    //      ticket crosses (A's reader never closed, B read once). Seek 2 is then requested (to frame 300): the producer applies it, staging reopens, A replays from 300 and holds, the derived END ends it and the stream is A
    //      seeked to frame 300 alone, sample for sample; B is never heard.
    // TA2: two quick seeks near a track's end, the second landing while the first is still being applied, never let the next track cross into either.
    // TA3: coda contract 11.15 item 3 ("It must survive two seeks interleaved with the first seek's reopen(). That test is mandatory."); the host's seekVetoes / seekVetoesCovered counters.
    @Test
    fun `a second seeks veto raised before the first seeks reopen survives it until the second is applied`() {
        val s = JoinScene(gatedSeek = true)
        s.start()
        try {
            drainZero(s)
            s.aGate!!.armSeekGate()
            val stamp1 = s.seekVetoAndCancel()              // seek 1
            s.requestSeek(500L, stamp1)
            assertTrue("the producer is inside seek 1's byte seek, before its reopen", s.aGate.seekEntered.await(5, TimeUnit.SECONDS))
            val flushesBefore = s.dec.flushBegins
            val stamp2 = s.seekVetoAndCancel()              // seek 2's veto, raised before seek 1's reopen
            s.aGate.releaseSeek()                           // seek 1's reopen now runs
            await("the hold ended again under seek 2's veto") { s.dec.flushBegins == flushesBefore + 1 }
            assertFalse("seek 1's reopen did not void seek 2's veto", s.host.acceptsContinuation)
            val b = s.bReader()
            val t = s.ticket(b)
            assertFalse("a stage before seek 2 is applied is refused", s.stage(t))
            Thread.sleep(100)
            assertFalse(t.isCrossed)
            assertEquals(0, s.aReader.closeCount)
            assertEquals(1, b.calls)
            assertEquals(0, b.closeCount)
            s.requestSeek(300L, stamp2)                     // seek 2's request: the producer applies it
            awaitReplayed(s)
            assertEquals("both seeks were applied", 2, s.dec.resets)
            assertTrue(s.host.declareEndIfAwaiting())
            assertArrayEquals("A from frame 300, whole", streamFromFrame(LEN_A, 300L), consumeToEnd(s.sw), 0f)
            assertTrue(b.seeks.isEmpty())
        } finally {
            s.close()
        }
    }

    // TA1: THE P1 ORDER (Logis, the cure round): the second seek's veto is raised BEFORE the first seek's request is posted, and the first seek is applied before the second is posted. A is held, ring at zero, A's reader
    //      gates its seek. Seek 1: veto (stamp 1), cancel. Seek 2's veto is raised (stamp 2) BEFORE seek 1's postSeek. Seek 1's request is then posted with ITS stamp (1): it covers stamp 1 only. The producer applies seek 1
    //      (blocked in the byte seek, released) and its reopen runs while veto 2 is outstanding and seek 2 is NOT yet posted. Asserts: the HOLD ends again in a flush (flushBegins one more), the host does not accept a
    //      continuation, a stage is REFUSED, nothing crosses (A's reader never closed; B read once). Seek 2 is then posted with stamp 2: applied, staging reopens, A replays from frame 300 and holds, the derived END ends it
    //      and the stream is A seeked to frame 300 alone, sample for sample. Pre-cure `postSeek` covered "every veto raised so far" (stamp 2 at seek 1's post), so seek 1's reopen voided veto 2 and the stage crossed.
    //      The same script also covers "reopen before postSeek(2)": seek 1's reopen runs before seek 2 is posted.
    // TA2: two quick seeks near a track's end, the second veto landing before the first seek reaches the producer, never let the next track cross into either.
    // TA3: coda cure round (Logis P1: "vetoForSeek returns a stamp; postSeek sets covered = max(covered, stamp); seeks with no veto carry stamp 0"); contract 11.15 item 3.
    @Test
    fun `a second veto raised before the first seek is posted survives the first seeks reopen`() {
        val s = JoinScene(gatedSeek = true)
        s.start()
        try {
            drainZero(s)
            s.aGate!!.armSeekGate()
            val stamp1 = s.seekVetoAndCancel()              // seek 1's veto
            val stamp2 = s.seekVetoAndCancel()              // seek 2's veto, BEFORE seek 1 is posted
            assertTrue("stamps are ordered", stamp2 > stamp1)
            s.requestSeek(500L, stamp1)                     // seek 1 is posted with its own stamp
            assertTrue("the producer is inside seek 1's byte seek, before its reopen", s.aGate.seekEntered.await(5, TimeUnit.SECONDS))
            val flushesBefore = s.dec.flushBegins
            s.aGate.releaseSeek()                           // seek 1's reopen runs; seek 2 is not yet posted
            await("the hold ended again under seek 2's veto") { s.dec.flushBegins == flushesBefore + 1 }
            assertFalse("seek 1's post did not cover veto 2", s.host.acceptsContinuation)
            val b = s.bReader()
            val t = s.ticket(b)
            assertFalse("a stage before seek 2 is applied is refused", s.stage(t))
            Thread.sleep(100)
            assertFalse(t.isCrossed)
            assertEquals(0, s.aReader.closeCount)
            assertEquals(1, b.calls)
            s.requestSeek(300L, stamp2)
            awaitReplayed(s)
            assertEquals("both seeks were applied", 2, s.dec.resets)
            assertTrue(s.host.declareEndIfAwaiting())
            assertArrayEquals("A from frame 300, whole", streamFromFrame(LEN_A, 300L), consumeToEnd(s.sw), 0f)
            assertTrue(b.seeks.isEmpty())
        } finally {
            s.close()
        }
    }

    // TA1: a later UNVETOED post never uncovers an earlier stamp (covered = max(covered, stamp)). A is held, ring at zero, A's reader gates its seek. Seek 1: veto (stamp 1), cancel, posted with stamp 1 - it covers 1. The producer
    //      blocks in the byte seek. A second post with stamp 0 (a seek that raised no veto, e.g. an internal one) is then made (target 300): the covered stamp must stay 1. The gate opens: seek 1's reopen voids veto 1 (1 == 1),
    //      the pending stamp-0 seek is applied, its reopen voids nothing more, and A replays from frame 300, holds with staging OPEN and the stream is A seeked to frame 300 alone. A plain assignment (covered = the armed stamp)
    //      would drop the cover to 0 and leave veto 1 standing for ever: staging never reopens.
    // TA2: an internal seek that follows a listener's seek never leaves the next track's gapless join disabled for the rest of the track.
    // TA3: coda cure round (Logis P1: "postSeek sets covered = max(covered, stamp); seeks with no veto carry stamp 0").
    @Test
    fun `a later unvetoed post never uncovers an earlier stamp`() {
        val s = JoinScene(gatedSeek = true)
        s.start()
        try {
            drainZero(s)
            s.aGate!!.armSeekGate()
            val stamp = s.seekVetoAndCancel()
            s.requestSeek(500L, stamp)
            assertTrue(s.aGate.seekEntered.await(5, TimeUnit.SECONDS))
            s.requestSeek(300L, 0L)                         // an unvetoed post while seek 1 is being applied
            s.aGate.releaseSeek()
            awaitReplayed(s)
            assertEquals("both seeks were applied", 2, s.dec.resets)
            assertTrue(s.host.declareEndIfAwaiting())
            assertArrayEquals("A from frame 300, whole", streamFromFrame(LEN_A, 300L), consumeToEnd(s.sw), 0f)
        } finally {
            s.close()
        }
    }

    // TA1: COALESCED seeks. Two vetoes (V1, V2) are raised and ONE request is made (the producer coalesces two requests into the one it applies): the single applied seek covers both vetoes (postSeek covers every
    //      veto raised so far), so its reopen voids them: staging reopens, A replays from frame 300 and holds, a B staged now is ACCEPTED, crosses when the ring drains to L_min, and the stream the consumer reads is the
    //      one-stream decimation of A+B seeked to frame 300 (the join works after a coalesced seek: the veto does not stay up).
    // TA2: a burst of seeks on the seek bar does not leave the next track's gapless join disabled for the rest of the track.
    // TA3: the host KDoc ("a veto whose seek never arrived is covered by the next seek"; postSeek).
    @Test
    fun `two vetoes covered by one applied seek are both voided and the join works afterwards`() {
        val s = JoinScene()
        s.start()
        try {
            drainZero(s)
            s.seekVetoAndCancel()
            val stamp2 = s.seekVetoAndCancel()
            s.requestSeek(300L, stamp2)                     // the session coalesces the two seeks into one pair carrying the highest stamp
            awaitReplayed(s)
            val b = s.bReader()
            val t = s.ticket(b)
            var commits = 0
            assertTrue("staging is open after the coalesced seek", s.stage(t, onCommitted = { commits++ }))
            val all = ArrayList<Float>()
            drainRingToLMin(s, all)
            await("B crossed") { t.isCrossed }
            s.host.declareNoSuccessor()
            for (v in consumeToEnd(s.sw)) all.add(v)
            assertEquals(1, commits)
            assertArrayEquals("A from frame 300 then B, one stream", streamFromFrame(LEN_A + LEN_B, 300L), all.toFloatArray(), 0f)
        } finally {
            s.close()
        }
    }

    // TA1: a veto whose seek NEVER ARRIVES (the engine raised it and the seek was abandoned). The veto stands: the HOLD ends in a flush (flushBegins 1), staging is refused. The NEXT real seek (veto 2, request) is
    //      applied by the producer and COVERS the orphan (covered = vetoes), so its reopen voids both: A replays from frame 300, holds, staging is open again, and a stage is accepted.
    // TA2: a seek the engine started and dropped never leaves the next track unable to join for the rest of the playing track once the listener seeks again.
    // TA3: the host's postSeek KDoc ("each veto was raised before this request, by a seek this request carries or supersedes").
    @Test
    fun `a veto whose seek never arrives is covered by the next seek`() {
        val s = JoinScene()
        s.start()
        try {
            drainZero(s)
            s.host.vetoForSeek()                            // the orphan
            await("the hold ended under the orphan veto") { s.dec.flushBegins == 1 }
            assertFalse(s.host.acceptsContinuation)
            val stamp = s.seekVetoAndCancel()
            s.requestSeek(300L, stamp)
            awaitReplayed(s)
            assertTrue("the next seek covered the orphan", s.stage(s.ticket(s.bReader())))
        } finally {
            s.close()
        }
    }

    // TA1: CASE (c): a ticket that CROSSED before the cancel keeps the restart-cold route. A is held, a ticket staged and the ring drained to L_min: the producer crosses. The engine's seek then: the veto does not touch the
    //      crossed ticket (still CROSSED), the consumer-side cancelContinuation() is REFUSED (false: the caller restarts the track cold at the requested position), the staged request is kept (hasPendingSwap) and the commit
    //      still lands exactly once at N_A; the stream, with the veto standing through B's end, is A+B whole (the veto corrupts nothing of the crossed join).
    // TA2: a seek tapped in the instant after the next track has begun to flow into the decimator is answered by restarting the playing track at the requested place, never by cutting either track.
    // TA3: G2-B "Restart A cold" (the Regent's ruling) as kept by the coda contract 11.15 item 3 ("A ticket crossed before the cancel keeps today's restart-cold route").
    @Test
    fun `a ticket crossed before the cancel refuses it and keeps the restart cold route`() {
        val s = JoinScene()
        s.start()
        try {
            await("the HOLD began") { s.source.isHolding && s.pipeline.buffer.availableFrames > L_MIN_FRAMES }
            val t = s.ticket(s.bReader())
            var commits = 0
            var committedAt = -1L
            var consumed = 0L
            assertTrue(s.stage(t, onCommitted = { commits++; committedAt = consumed }))
            val all = ArrayList<Float>()
            consumed = drainRingToLMin(s, all).toLong()
            await("crossed") { t.isCrossed }
            s.host.vetoForSeek()
            assertEquals("the veto spares a crossed ticket", DsdContinuationTicket.State.CROSSED, t.state)
            assertFalse("the cancel is refused: the engine restarts cold", s.sw.cancelContinuation())
            assertTrue("the request is kept for the commit", s.sw.hasPendingSwap)
            val base = consumed
            for (v in consumeToEnd(s.sw) { frames -> consumed = base + frames }) all.add(v)
            assertEquals(1, commits)
            assertEquals((LEN_A / BPF).toLong(), committedAt)
            assertArrayEquals("A+B whole", wholeStreamOf(LEN_A + LEN_B), all.toFloatArray(), 0f)
        } finally {
            s.close()
        }
    }

    // TA1: CC3 ON THE REAL PRODUCER: a prewarm B reader whose read BLOCKS and whose cancel is a NO-OP (a content-provider read: SAF, cloud, NAS). A is held, the ring at ZERO. A "prewarm" thread runs primedDsdReader on the
    //      blocking reader and is stuck inside the read; the read runs on THAT thread and never on the producer's. Over 1.5 s (a stall far longer than the producer ever waits on anything, with the stall in force): the producer thread
    //      is alive and responsive, nothing is staged (the host still awaits its verdict, the slot is empty), the reader was neither cancelled nor closed. The derived END (the coordinator's, declareEndIfAwaiting) is then
    //      honoured at once: the HOLD ends in a flush within the deadline, A's tail is WHOLE (head + tail equal the never-held stream of A), EOS arrives, the ring is not closed and the producer thread is alive (it parked
    //      after the end: no fuse fired, no exception). When the read is finally released the prewarm thread gets its primed reader, the stage is REFUSED (the verdict was declared) and the reader is the prewarm's to
    //      close.
    // TA2: a next track on a cloud or network share that stalls never costs the listener the last seconds of the track that is playing: it is heard whole, and the player moves on the ordinary way.
    // TA3: coda contract 11.15 item 2 ("A's producer never reads B before the cross. A stalled B read stalls only the prewarm, and A's tail is then ended by the derived END. This is pinned"); Errant finding CC3.
    @Test
    fun `a blocking prewarm reader with a no op cancel never blocks A and the tail plays whole`() {
        val s = JoinScene()
        s.start()
        val b = BlockingDsdReader(CH, LEN_B, indexBase = LEN_A, cancelUnblocks = false)
        var primed: DsdByteReader? = null
        val prewarm = Thread { primed = primedDsdReader(b) }.apply { isDaemon = true; name = "test-prewarm" }
        try {
            val head = ArrayList<Float>()
            for (v in drainZero(s)) head.add(v)
            prewarm.start()
            assertTrue("the prewarm is inside the blocking read", b.readEntered.await(5, TimeUnit.SECONDS))
            assertNotSame("the blocked read is the prewarm's, not the producer's", s.pipeline.producerThread, b.readThread)
            assertEquals("test-prewarm", b.readThread!!.name)
            Thread.sleep(1_500)
            assertTrue("the read is still blocked", b.inRead)
            assertTrue("the producer is alive", s.pipeline.producerThread.isAlive)
            assertNull("nothing was staged", s.host.staged())
            assertTrue("the host still awaits", s.host.isAwaitingVerdict)
            assertEquals(0, b.cancelCalls.get())
            assertEquals(0, b.closeCalls.get())
            assertEquals(0, s.dec.flushBegins)
            val began = System.nanoTime()
            assertTrue("the derived END is honoured", s.host.declareEndIfAwaiting())
            await("the producer ended the HOLD in a flush", 2_000) { s.dec.flushBegins == 1 }
            val ms = (System.nanoTime() - began) / 1_000_000
            assertTrue("promptly ($ms ms)", ms < 1_500)
            for (v in consumeToEnd(s.sw)) head.add(v)
            assertEquals("A's frame count exact", LEN_A / BPF, head.size / CH)
            assertArrayEquals("A whole", wholeStreamOf(LEN_A), head.toFloatArray(), 0f)
            assertTrue(s.sw.isExhausted)
            assertFalse("no fuse closed the ring", s.pipeline.buffer.isClosed)
            assertTrue("the producer survived the end", s.pipeline.producerThread.isAlive)

            b.release()
            prewarm.join(5_000)
            assertFalse(prewarm.isAlive)
            val ticket = DsdContinuationTicket(requireNotNull(primed), s.key) { true }
            assertFalse("the late stage is refused", s.host.stage(ticket))
            assertEquals("the prewarm's reader is its own to close", 0, b.closeCalls.get())
            ticket.reader.close()
            assertEquals(1, b.closeCalls.get())
        } finally {
            b.release()
            s.close()
        }
    }

    // TA1: the same stall ended by the OTHER verdict, the bridge's declareNoSuccessor (a legacy payload chosen, the prewarm cancelled): the blocked prewarm read costs A nothing. Ring at zero, the prewarm stuck, the verdict
    //      declared: the HOLD flushes at once and A's tail is whole; the host refuses staging; the producer never read the blocking reader (its only read is the prewarm's: readThread is the prewarm thread).
    // TA2: as above, for the player's own verdict.
    // TA3: coda contract 11.15 item 2.
    @Test
    fun `a blocking prewarm reader does not delay the no successor verdict either`() {
        val s = JoinScene()
        s.start()
        val b = BlockingDsdReader(CH, LEN_B, indexBase = LEN_A, cancelUnblocks = false)
        val prewarm = Thread { primedDsdReader(b) }.apply { isDaemon = true; name = "test-prewarm-2" }
        try {
            val head = ArrayList<Float>()
            for (v in drainZero(s)) head.add(v)
            prewarm.start()
            assertTrue(b.readEntered.await(5, TimeUnit.SECONDS))
            s.host.declareNoSuccessor()
            await("flushed at once", 2_000) { s.dec.flushBegins == 1 }
            for (v in consumeToEnd(s.sw)) head.add(v)
            assertArrayEquals("A whole", wholeStreamOf(LEN_A), head.toFloatArray(), 0f)
            assertEquals("test-prewarm-2", b.readThread!!.name)
        } finally {
            b.release()
            s.close()
        }
    }
}
