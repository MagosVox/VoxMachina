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
import com.voxmachinaaudio.player.audio.dsd.JoinScale.LEN_A
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Unfolded Descent, G2-B cure (owed claims, ticket fold and inCommitWindow): the request fields a staged continuation shares with a deferred swap, and the producer's failure scope. On the plain JVM
 * through [JoinScene] (the real producer thread, ring, marker and swappable). Each test carries TA1, TA2, TA3 per Doctrine/test_attestation_charter.md.
 */
class DsdJoinCommitFieldsTest {

    private fun await(what: String, cond: () -> Boolean) = awaitCondition(what, 5_000, cond)

    // TA1: a CROSSED ticket keeps its request fields through a refused cancel. Staged with duration 777_123, crossed at L_min, then cancelPendingSwap() and cancelContinuation() are called in the window: both leave the
    //      ticket CROSSED and the swappable still pending, and the commit that follows passes EXACTLY 777_123 to onSwapCommitted (not 0, which a cleared pending field would give). POSITIVE CONTROL: on an UNCROSSED
    //      ticket the same cancelPendingSwap() DOES clear the request (nothing pending, no commit callback ever fires), so the call is shown to clear when it is allowed to.
    // TA2: an edit or a seek tapped in the last instant before a gapless hand-over does not make the next track begin with a zero length: the seek bar and the track end still know how long it is.
    // TA3: cure contract 11.11 item 5 (the ticket folded into the swappable's pending request; the duration survives a refused cancelPendingSwap); contract 11.10 item 5 (cancel refused after the crossing).
    @Test
    fun `a crossed ticket keeps its duration through a refused cancel and the commit passes it exactly`() {
        val s = JoinScene()
        s.start()
        try {
            var committed = -1L
            var commits = 0
            val ticket = s.ticket(s.bReader())
            assertTrue(s.stage(ticket, onCommitted = { d -> commits++; committed = d }, durationFrames = 777_123L))
            drainRingToLMin(s)
            await("crossed") { ticket.isCrossed }
            s.sw.cancelPendingSwap()
            assertFalse(s.sw.cancelContinuation())
            assertTrue("the refused cancel kept the ticket crossed", ticket.isCrossed)
            assertTrue("and the request pending", s.sw.hasPendingSwap)
            s.host.declareNoSuccessor()
            consumeToEnd(s.sw)
            assertEquals(1, commits)
            assertEquals("the commit passed the staged duration exactly", 777_123L, committed)
        } finally {
            s.close()
        }

        val u = JoinScene()
        u.start()
        try {
            var commits = 0
            val ticket = u.ticket(u.bReader())
            assertTrue(u.stage(ticket, onCommitted = { commits++ }, durationFrames = 777_123L))
            u.sw.cancelPendingSwap()
            assertFalse("control: an uncrossed request IS cleared by the same call", u.sw.hasPendingSwap)
            drainRingToLMin(u)
            u.host.declareNoSuccessor()   // the cancelled continuation resolves to the coordinator's END
            consumeToEnd(u.sw)
            assertEquals("control: and never commits", 0, commits)
        } finally {
            u.close()
        }
    }

    // TA1: the commit passes pendingDurationFrames as an exact value for a table of durations (1, 500, 123_456_789_012: above Int range) staged on separate scenes: onSwapCommitted receives each exactly, at N_A.
    //      POSITIVE CONTROL: three different staged durations give three different received values (the callback is not handed a constant).
    // TA2: the next track's length reaches the player intact whatever its size, so the seek bar spans the whole track.
    // TA3: cure contract 11.11 item 5 ("the commit passes pendingDurationFrames"); SwappablePcmSource.commitContinuation.
    @Test
    fun `the commit passes the staged duration as an exact value`() {
        val received = ArrayList<Long>()
        for (d in listOf(1L, 500L, 123_456_789_012L)) {
            val s = JoinScene()
            s.start()
            try {
                var got = -1L
                var at = -1L
                var consumed = 0L
                val ticket = s.ticket(s.bReader())
                assertTrue(s.stage(ticket, onCommitted = { v -> got = v; at = consumed }, durationFrames = d))
                val base = drainRingToLMin(s).toLong()
                consumed = base
                await("crossed") { ticket.isCrossed }   // the no-successor verdict kills an uncrossed ticket: it is B's own end that it declares
                s.host.declareNoSuccessor()
                consumeToEnd(s.sw) { frames -> consumed = base + frames }
                assertEquals("duration $d", d, got)
                assertEquals("at N_A", (LEN_A / BPF).toLong(), at)
                received.add(got)
            } finally {
                s.close()
            }
        }
        assertEquals("control: distinct staged values arrive distinct", 3, received.toSet().size)
    }

    // TA1: inCommitWindow, BOTH directions, on the real producer. (a) PRE-COMMIT: B pre-reads its first chunk and throws on its SECOND read while a ring of capacity 10_000 lets the producer reach it before the consumer
    //      has read a frame past the crossing: the producer thread dies, the ring is NOT closed (A's tail and its marker are intact), the consumer then commits at exactly N_A and drains and ends. (b) POST-COMMIT: a small
    //      ring (700 frames) blocks the producer on backpressure before B's failing second read (the producer is alive and the ring open after 150 ms); the consumer reads THROUGH the marker (the commit fires), and only
    //      then does the producer reach the failure: now the ring IS CLOSED and the producer thread is dead - a failure of the live track after its commit is an ordinary failure and keeps the close. Each direction asserts
    //      the producer died of the failure, so each is a real failure of B (the post-commit direction is the positive control of the pre-commit one).
    // TA2: a damaged next track that fails while the previous one is still sounding never cuts that previous track; one that fails after it has begun is torn down like any failing track, and playback does not hang.
    // TA3: cure contract 11.11 item 6 (crossedSinceStart replaced by an inCommitWindow scope; the P2 "crossedSinceStart outliving the commit"); contract 11.10 item 6; BufferedDsdPcmPipeline's catch.
    @Test
    fun `a failure of B before the commit leaves the ring open and after the commit closes it`() {
        val lenB = 6_000
        val pre = JoinScene(capacity = 10_000)
        pre.start()
        try {
            val ticket = pre.ticket(pre.bReader(failFromLocalPos = 4_096, lenB = lenB))
            var committedAt = -1L
            var consumed = 0L
            assertTrue(pre.stage(ticket, onCommitted = { committedAt = consumed }))
            val surplus = drainRingToLMin(pre)
            consumed = surplus.toLong()
            await("crossed") { ticket.isCrossed }
            await("the producer died of B's failure") { !pre.pipeline.producerThread.isAlive }
            assertFalse("pre-commit: the ring is not closed", pre.pipeline.buffer.isClosed)
            consumeToEnd(pre.sw) { frames -> consumed = surplus + frames }
            assertEquals("pre-commit: the commit still lands at N_A", (LEN_A / BPF).toLong(), committedAt)
        } finally {
            pre.close()
        }

        val post = JoinScene(capacity = 700)
        post.start()
        try {
            val ticket = post.ticket(post.bReader(failFromLocalPos = 4_096, lenB = lenB))
            var commits = 0
            assertTrue(post.stage(ticket, onCommitted = { commits++ }))
            drainRingToLMin(post)
            await("crossed") { ticket.isCrossed }
            Thread.sleep(150)
            assertTrue("post: the producer is blocked on backpressure, not yet failed", post.pipeline.producerThread.isAlive)
            assertFalse(post.pipeline.buffer.isClosed)
            val buf = FloatArray(64 * JoinScale.CH)
            val deadline = System.nanoTime() + 10_000L * 1_000_000
            while (!post.pipeline.buffer.isClosed && System.nanoTime() < deadline) {
                if (post.sw.readInterleaved(buf, 64) == 0) Thread.sleep(1)
            }
            assertEquals("post: the commit fired before the failure", 1, commits)
            assertTrue("post: the failure after the commit closed the ring", post.pipeline.buffer.isClosed)
            await("post: the producer died") { !post.pipeline.producerThread.isAlive }
        } finally {
            post.close()
        }
    }
}
