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

package com.voxmachinaaudio.player.engine.session

import com.voxmachinaaudio.player.audio.dsd.DsdJoinHost
import com.voxmachinaaudio.player.audio.dsd.JoinScale.LEN_A
import com.voxmachinaaudio.player.audio.dsd.JoinScene
import com.voxmachinaaudio.player.audio.dsd.awaitCondition
import com.voxmachinaaudio.player.audio.dsd.consumeToEnd
import com.voxmachinaaudio.player.audio.dsd.streamFromFrame
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import sun.misc.Unsafe
import java.util.concurrent.atomic.AtomicReference

/**
 * Rite of the Unfolded Descent, G2-B coda cure round (Logis P1): the SESSION half of the seek veto's stamp. The pacing session holds the pending seek as ONE atomic pair (target frame, veto stamp); the claim takes the
 * pair whole; `invokeSeekRequested` arms the claimed stamp on the join host around the request that posts the claimed target. DECLARED fakes (TA3): the session is an Unsafe shell carrying only the fields these paths read
 * (`pendingSeek`, `heldSourceJoin`, `onSeekRequested`: no sink, no native transport); the producer, ring, host and swappable are the REAL ones of [JoinScene]. The pacing loop's two claim sites are
 * `pendingSeek.getAndSet(null)` followed by `invokeSeekRequested` (pinned in `JoinCodaSourceGrepTest`). No native library; no peer code (L7). Each test carries TA1, TA2, TA3 per Doctrine/test_attestation_charter.md.
 */
class JoinSeekStampTest {

    private val unsafe: Unsafe by lazy { Unsafe::class.java.getDeclaredField("theUnsafe").also { it.isAccessible = true }.get(null) as Unsafe }
    private val requestClass: Class<*> = Class.forName("com.voxmachinaaudio.player.engine.session.PacedStreamingSession\$SeekRequest")

    private fun shell(): PacedStreamingSession {
        val s = unsafe.allocateInstance(PacedStreamingSession::class.java) as PacedStreamingSession
        PacedStreamingSession::class.java.getDeclaredField("pendingSeek").also { it.isAccessible = true }.set(s, AtomicReference<Any?>(null))
        return s
    }

    private fun claim(s: PacedStreamingSession): Pair<Long, Long>? {
        val ref = PacedStreamingSession::class.java.getDeclaredField("pendingSeek").also { it.isAccessible = true }.get(s) as AtomicReference<*>
        val r = ref.getAndSet(null) ?: return null
        val frame = requestClass.getDeclaredMethod("getFrame").also { it.isAccessible = true }.invoke(r) as Long
        val stamp = requestClass.getDeclaredMethod("getVetoStamp").also { it.isAccessible = true }.invoke(r) as Long
        return frame to stamp
    }

    /** The pacing loop's post of a claimed pair, through the session's own private helper. */
    private fun invoke(s: PacedStreamingSession, frame: Long, stamp: Long) {
        val request = requestClass.declaredConstructors.single().also { it.isAccessible = true }.newInstance(frame, stamp)
        PacedStreamingSession::class.java.getDeclaredMethod("invokeSeekRequested", requestClass).also { it.isAccessible = true }.invoke(s, request)
    }

    // TA1: the pending seek is ONE pair. seekTo(100, stamp 1) then seekTo(200, stamp 2): the claim takes (200, 2) - the latest target WITH the highest stamp - and a second claim finds nothing. Coalescing a later seek with NO
    //      veto (stamp 0) keeps the earlier stamp: seekTo(100, 3) then seekTo(300, 0) claims (300, 3), so a veto raised for a coalesced-away seek is still covered by the seek that supersedes it. A plain seekTo(frame) (the
    //      interface default, no stamp) carries stamp 0. A negative target clears the pair. The claim of an earlier pair never returns a later seek's stamp: claimed (100, 1) before seekTo(200, 2) stays (100, 1) and the
    //      next claim is (200, 2).
    // TA2: a fast scrub of the seek bar never leaves a standing refusal of the next track, and never lets it cross into a seek the listener has already moved past.
    // TA3: coda cure round, Logis P1 ("the session holds the target and stamp as one atomic pair; the claim takes that pair"); PacedStreamingSession.seekTo KDoc (F11 coalescing).
    @Test
    fun `the pending seek is one atomic pair and the claim takes the latest target with its stamp`() {
        val s = shell()
        s.seekTo(100L, 1L)
        s.seekTo(200L, 2L)
        assertEquals(200L to 2L, claim(s))
        assertNull(claim(s))

        s.seekTo(100L, 3L)
        s.seekTo(300L, 0L)
        assertEquals("coalescing keeps the highest stamp", 300L to 3L, claim(s))

        s.seekTo(400L)
        assertEquals("a plain seek carries stamp 0", 400L to 0L, claim(s))

        s.seekTo(100L, 1L)
        val first = claim(s)
        s.seekTo(200L, 2L)
        assertEquals("an earlier claim is untouched by a later seek", 100L to 1L, first)
        assertEquals(200L to 2L, claim(s))

        s.seekTo(100L, 5L)
        s.seekTo(-1L, 0L)
        assertNull("a negative target clears the pair", claim(s))
    }

    // TA1: THE P1 ORDER THROUGH THE SESSION'S OWN HELPER, on the real producer. A is held (queue host, ring at zero). Seek 1: the engine raises veto 1 and cancels, hands (500, stamp 1) to the session; the pacing loop CLAIMS
    //      it. Seek 2 then raises veto 2 and sets its pair (300, stamp 2). Only now does the loop post the claimed seek 1 through invokeSeekRequested (the stamp armed on the host, the request posted, disarmed). The producer
    //      applies seek 1; its reopen runs with veto 2 outstanding: the HOLD ends again in a flush, staging stays closed (acceptsContinuation false, a stage refused). The loop claims the next pair - (300, 2) - and posts it:
    //      the host then accepts staging again, A replays from frame 300, holds, and after the derived END the stream is A seeked to 300 alone.
    // TA2: a seek that the pacing loop has already claimed never carries a later seek's veto with it; the next track cannot cross into either seek.
    // TA3: coda cure round, Logis P1; contract 11.15 item 3 ("It must survive two seeks interleaved").
    @Test
    fun `a claimed seek posts with its own stamp even when a later seek raised its veto first`() {
        val scene = JoinScene()
        scene.start()
        try {
            awaitCondition("the HOLD began with A's frames") { scene.source.isHolding && scene.pipeline.buffer.availableFrames > 0 }
            val drain = FloatArray(scene.pipeline.buffer.availableFrames * 2)
            scene.sw.readInterleaved(drain, drain.size / 2)

            val session = shell()
            val host: DsdJoinHost = scene.host
            PacedStreamingSession::class.java.getDeclaredField("heldSourceJoin").also { it.isAccessible = true }.set(session, { host })
            PacedStreamingSession::class.java.getDeclaredField("onSeekRequested").also { it.isAccessible = true }
                .set(session, { f: Long -> scene.pipeline.requestSeek(f); f })

            val stamp1 = scene.seekVetoAndCancel()
            session.seekTo(500L, stamp1)
            val claimed1 = claim(session)!!
            assertEquals(500L to stamp1, claimed1)
            val stamp2 = scene.seekVetoAndCancel()
            session.seekTo(300L, stamp2)

            invoke(session, claimed1.first, claimed1.second)
            awaitCondition("seek 1 was applied by the producer") { scene.dec.resets >= 1 }
            Thread.sleep(300)
            assertFalse("veto 2 stands after seek 1 was applied", scene.host.acceptsContinuation)
            val b = scene.bReader()
            assertFalse("a stage is refused", scene.stage(scene.ticket(b)))
            assertEquals(0, scene.aReader.closeCount)

            val claimed2 = claim(session)!!
            assertEquals(300L to stamp2, claimed2)
            invoke(session, claimed2.first, claimed2.second)
            awaitCondition("A replayed and holds again, staging open") {
                scene.host.acceptsContinuation && scene.host.isAwaitingVerdict && scene.pipeline.buffer.availableFrames > 0
            }
            assertEquals("both seeks were applied", 2, scene.dec.resets)
            Thread.sleep(100)
            assertTrue(scene.host.declareEndIfAwaiting())
            assertArrayEquals("A from frame 300, whole", streamFromFrame(LEN_A, 300L), consumeToEnd(scene.sw), 0f)
        } finally {
            scene.close()
        }
    }
}
