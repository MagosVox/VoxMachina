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

import com.voxmachinaaudio.player.engine.gain.RgSink
import com.voxmachinaaudio.player.engine.session.GlidingSeam.FB
import com.voxmachinaaudio.player.engine.session.GlidingSeam.R0
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Gliding Level, G4 gate cures: the DAC fact (no usable volume control holds nothing), the heard-level read of the skip's callback, the queue's
 * `firstMovedHeldEdgeFrames` and the "Shorter fade" cap's arithmetic under HARDWARE. REAL [GainController] and REAL [PassageEdgeQueue]. DECLARED LIMIT
 * (TA3 for every test here): the engine's lambdas and the rite are not runnable on the JVM; their text is pinned in [GlidingLevelHardwarePinTest]. The cap's
 * ARITHMETIC is run here by an oracle that transcribes the rite's expression (pinned verbatim there) over the real queue's edge, hand-figured.
 * Attestation standard: `Doctrine/test_attestation_charter.md`. Governing: `Doctrine/architecture.md` arch.DSP.1; lock G4 steps 2 and 3, R3.
 */
class GlidingLevelHardwareCureTest {

    /**
     * TA1 (what tested): HVC absent. A real controller on HARDWARE with `hvcUsable = { false }`, two tracks of different ReplayGain (+6 dB, then +3 dB): `passageLevelLinear(R0)` is exactly 1.0 for each
     *   and `passageHeardLevelLinear(R0, snap)` (the carried snapshot: a hold's of the +6 track queued) is 1.0, so gA = gB and no law, entry or hold follows; `normalizationOnDac()` is false (also false on DIGITAL, even
     *   with a usable DAC). Control, `hvcUsable = { true }`: the levels are lin(6 dB) = 1.9953 and lin(3 dB) = 1.4125 at setpoint -40 on (-60, 0, 0.5) (landed totals -34 and -37), unequal, and
     *   `normalizationOnDac()` is true.
     * TA2 (user-observable): On a DAC with no volume control a crossfade is today's: no level is held or glided for a change the DAC never makes.
     * TA3 (semantics): Lock G4 step 2 and the dispatch's own condition (`canAttemptWire`: no usable capability, no SET_CUR). Fails if the level or the fact ignores `hvcUsable`.
     */
    @Test
    fun `with no usable DAC both levels are unity and the DAC fact is false`() {
        val q = PassageEdgeQueue()
        val gc = GlidingSeam.controller(q, hvcUsable = { false })
        GlidingSeam.live(gc, 6.0)
        val snap = GlidingSeam.leadingState(gc)
        GlidingSeam.enqueue(q, 480_000L, snap)
        assertEquals(1.0f, gc.passageLevelLinear(R0), 0f)
        assertEquals(1.0f, gc.passageHeardLevelLinear(R0, snap), 0f)
        GlidingSeam.live(gc, 3.0)
        assertEquals(1.0f, gc.passageLevelLinear(R0), 0f)
        assertFalse(gc.normalizationOnDac())
        gc.setRgSink(RgSink.DIGITAL)
        assertFalse(GlidingSeam.controller(PassageEdgeQueue(), hvcUsable = { true }).also { it.setRgSink(RgSink.DIGITAL) }.normalizationOnDac())

        val c = GlidingSeam.controller(PassageEdgeQueue(), hvcUsable = { true })
        assertTrue(c.normalizationOnDac())
        GlidingSeam.live(c, 6.0)
        val a = c.passageLevelLinear(R0)
        GlidingSeam.live(c, 3.0)
        val b = c.passageLevelLinear(R0)
        assertEquals(GlidingSeam.lin(6.0), a, 1e-4f)
        assertEquals(GlidingSeam.lin(3.0), b, 1e-4f)
        assertNotEquals(a, b, 0.1f)
    }

    /**
     * TA1 (what tested): The skip's A level under HARDWARE. A hold is up with a snapshot of A (+6 dB) handed over, live state B (0 dB), setpoint -40 on (-60, 0, 0.5): `passageHeardLevelLinear(R0, snapA)` (the carried snapshot) is the
     *   landed level of A, lin(6 dB) = 1.9953 (total -34 against the setpoint -40), and `passageLevelLinear(R0)` is B's, 1.0; they differ. With the hold gone (the entry popped) the heard level is live: 1.0.
     * TA2 (user-observable): A skip's outgoing track fades from the level the DAC is held at, not from the next track's level.
     * TA3 (semantics): Lock G4 step 3 ("On the skip it is what the resolver answers before the rite's disposal") and G3 step 2 (the callback forms gA from the held state under HARDWARE); Scrutator P1-2.
     *   Fails if the heard level reads `displayed` while a hold is up, or the live level reads the snapshot.
     */
    @Test
    fun `the heard level is the held snapshot's landed level, the live level is B's`() {
        val q = PassageEdgeQueue()
        val gc = GlidingSeam.controller(q)
        GlidingSeam.live(gc, 6.0)
        val snapA = GlidingSeam.captureOutgoing(gc)
        GlidingSeam.live(gc, 0.0)
        GlidingSeam.handOver(q, snapA, 0L, 0)
        assertEquals("the carried snapshot (the hand-over entry's) is read", GlidingSeam.lin(6.0), gc.passageHeardLevelLinear(R0, snapA), 1e-4f)
        assertEquals(1.0f, gc.passageLevelLinear(R0), 1e-6f)
        q.settle(9_000_000L, 0, FB) { }
        assertTrue("an unplaced entry is never crossed", q.published.pending)
        q.replaceNewest(PassageEdge(100L), 0L, 0, FB)
        q.settle(9_000_000L, 0, FB) { }
        assertFalse(q.published.pending)
        assertEquals("with the hold gone the heard level is live (the resolver answers displayed)", 1.0f, gc.passageHeardLevelLinear(R0, gc.heardSnapshot()), 1e-6f)
    }

    private fun held(gc: com.voxmachinaaudio.player.engine.gain.GainController) = gc.displayedNormalization

    private fun queueOf(gc: com.voxmachinaaudio.player.engine.gain.GainController, vararg es: PassageEdge): PassageEdgeQueue {
        val q = PassageEdgeQueue()
        for (e in es) q.append(e, 0L, 0, FB)
        return q
    }

    /**
     * TA1 (what tested): `firstMovedHeldEdgeFrames` over real entries. (1) An unmoved entry with a snapshot (a louder fade's edge at W, edge 100) is skipped: null. (2) A moved entry with no snapshot (created
     *   under DIGITAL, edge 200): null. (3) A moved held entry armed at `Long.MAX_VALUE` (the hand-over before its callback): null. (4) Queue in wire order [unmoved held 100, moved unheld 200, moved held
     *   300, moved held 400]: 300, the first moved held entry. (5) After that first entry pops (wire past 300), the next answers: 400. (6) `replaceNewest` carries the NEW edge's `moved` and the OLD snapshot: a
     *   hand-over entry (MAX, snapshot, unmoved) replaced by (500, moved) answers 500, and by (500, unmoved) answers null. (7) An empty queue: null.
     * TA2 (user-observable): The skip's fade is shortened only for a crossfade into a quieter track that the DAC has yet to step for, and never for one that does not move the DAC late.
     * TA3 (semantics): R3 ("Shorter fade", section 4 item 8) under HARDWARE; G4 step 3 (held entries only). Fails if `moved`, the snapshot or the sentinel is ignored, or wire order is not kept.
     */
    @Test
    fun `the first moved held edge skips unmoved, unheld and armed entries and keeps wire order`() {
        val gc = GlidingSeam.controller(PassageEdgeQueue())
        val s = held(gc)
        assertNull(queueOf(gc, PassageEdge(100L, s, moved = false)).firstMovedHeldEdgeFrames())
        assertNull(queueOf(gc, PassageEdge(200L, null, moved = true)).firstMovedHeldEdgeFrames())
        assertNull(queueOf(gc, PassageEdge(Long.MAX_VALUE, s, moved = true)).firstMovedHeldEdgeFrames())
        val q = queueOf(gc, PassageEdge(100L, s, false), PassageEdge(200L, null, true), PassageEdge(300L, s, true), PassageEdge(400L, s, true))
        assertEquals(300L, q.firstMovedHeldEdgeFrames())
        q.settle(1_000L, 0, FB) { }
        assertTrue(q.isEmpty())
        val q2 = queueOf(gc, PassageEdge(100L, s, false), PassageEdge(200L, null, true), PassageEdge(300L, s, true), PassageEdge(400L, s, true))
        q2.settle(350L, 0, FB) { }
        assertEquals("after the earlier entries pop", 400L, q2.firstMovedHeldEdgeFrames())
        val h = queueOf(gc, PassageEdge(Long.MAX_VALUE, s, false))
        h.replaceNewest(PassageEdge(500L, null, moved = true), 0L, 0, FB)
        assertEquals("the new edge's moved, the old snapshot", 500L, h.firstMovedHeldEdgeFrames())
        val u = queueOf(gc, PassageEdge(Long.MAX_VALUE, s, false))
        u.replaceNewest(PassageEdge(500L, null, moved = false), 0L, 0, FB)
        assertNull(u.firstMovedHeldEdgeFrames())
        assertNull(PassageEdgeQueue().firstMovedHeldEdgeFrames())
    }

    /** The rite's cap, transcribed from the expression pinned verbatim in [GlidingLevelHardwarePinTest] (bytes; edge in emitted frames). */
    private fun edgeCapBytes(q: PassageEdgeQueue, framesEmitted: Long, bytesPerFrame: Int, fillBytes: Int, guardBytes: Int): Long =
        q.firstMovedHeldEdgeFrames()?.let { edge ->
            ((edge - framesEmitted) * bytesPerFrame + (fillBytes - guardBytes)).coerceIn(0L, Int.MAX_VALUE.toLong())
        } ?: Long.MAX_VALUE

    /**
     * TA1 (what tested): The cap's arithmetic, 96 kHz S32 stereo (8 bytes a frame). Guard 200 ms = 19,200 frames = 153,600 bytes. Written head framesEmitted F = 1,000,000. Reservoir fill 480,000 bytes
     *   (60,000 frames), so the cut sits fill - guard = 326,400 bytes = 40,800 frames behind the head, at frame 959,200. (1) The edge 0.3 s past the cut = 28,800 frames: E = 988,000. The cap is
     *   (988,000 - 1,000,000) x 8 + 326,400 = -96,000 + 326,400 = 230,400 bytes = 28,800 frames x 8: EXACTLY the bytes from the cut to the edge, 0.3 s. (2) An edge 0.01 s past the cut (960 frames,
     *   E = 960,160): cap = (960,160 - 1,000,000) x 8 + 326,400 = -318,720 + 326,400 = 7,680 bytes, below a 48 ms floor (4,608 frames = 36,864 bytes): the native floor returns Nothing and the rite
     *   takes the flush fallback (the cap is not widened to the floor). (3) An edge behind the cut (E = 950,000): (-50,000 x 8) + 326,400 < 0, coerced to 0: no bytes. (4) No moved held entry: no cap
     *   (`Long.MAX_VALUE`), so `maxBytes` is the want or the segment's capacity as today. (5) A huge edge coerces to `Int.MAX_VALUE`.
     * TA2 (user-observable): A skip pressed 0.3 s before the DAC's step fades for exactly 0.3 s, never into the louder-or-quieter stretch played for a DAC at the other level; 10 ms before it, the skip takes a plain
     *   cut (no fade) rather than a 10 ms one.
     * TA3 (semantics; the rite itself is text-pinned, lock section 7): R3 under HARDWARE, section 4 item 8, G4's "Shorter fade"; the native clamp's floor (G1 step 2). Fails if the arithmetic is mis-signed or the
     *   fill and guard are not both in bytes.
     */
    @Test
    fun `the cap is exactly the bytes from the cut to the edge, and below the floor it is the flush fallback`() {
        val gc = GlidingSeam.controller(PassageEdgeQueue())
        val s = held(gc)
        val f = 1_000_000L
        val fill = 480_000
        val guard = 153_600
        val floor = 36_864L
        val e1 = queueOf(gc, PassageEdge(988_000L, s, moved = true))
        assertEquals(230_400L, edgeCapBytes(e1, f, FB, fill, guard))
        assertEquals("exactly the cut to the edge", (988_000L - 959_200L) * FB, edgeCapBytes(e1, f, FB, fill, guard))
        val e2 = queueOf(gc, PassageEdge(960_160L, s, moved = true))
        assertEquals(7_680L, edgeCapBytes(e2, f, FB, fill, guard))
        assertTrue("below the floor: the flush fallback", edgeCapBytes(e2, f, FB, fill, guard) < floor)
        assertEquals(0L, edgeCapBytes(queueOf(gc, PassageEdge(950_000L, s, moved = true)), f, FB, fill, guard))
        assertEquals(Long.MAX_VALUE, edgeCapBytes(queueOf(gc, PassageEdge(988_000L, s, moved = false)), f, FB, fill, guard))
        assertEquals(Int.MAX_VALUE.toLong(), edgeCapBytes(queueOf(gc, PassageEdge(900_000_000_000L, s, moved = true)), f, FB, fill, guard))
    }
}
