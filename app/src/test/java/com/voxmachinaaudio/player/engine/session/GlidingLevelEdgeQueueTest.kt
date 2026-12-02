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

import com.voxmachinaaudio.player.engine.gain.GainController
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.pow

/**
 * Rite of the Gliding Level, G2 Proof row 3: the deployed edges' queue ([PassageEdgeQueue]), driven across crossings with real
 * depths. The edge is the pure function of (emitted, source depth in bytes, frame size, edge): the wire has passed the edge when
 * emitted - depthBytes / frameBytes >= edge (integer division).
 *
 * Real numbers: 96 kHz S32 stereo (8 bytes per frame); a chosen source depth of 30 s = 2,880,000 frames =
 * 23,040,000 bytes, within the 60 s ring `ReservoirCapacityFor` sizes (46,080,000 bytes at this geometry); edges at 5 s = 480,000 frames and 15 s = 1,440,000 frames. Each position is
 * hand-figured in the test's comment as wire = emitted - depthFrames. Attestation standard: `Doctrine/test_attestation_charter.md`.
 */
class GlidingLevelEdgeQueueTest {

    private val fb = 8
    private val e1 = 480_000L
    private val e2 = 1_440_000L

    /** A queue plus the record of what each pop's `fire` saw of the published pair. */
    private class Rig {
        val q = PassageEdgeQueue()
        val fired = ArrayList<Long>()
        val publishedAtFire = ArrayList<PassageEdgeState>()
        val publishedHistory = ArrayList<PassageEdgeState>()
        fun add(edge: Long) = q.append(PassageEdge(edge), 0L, 0, 8)
        /** One compare at [emitted] with [depthFrames] frames of source depth (8 bytes each). Returns the edges popped. */
        fun chunk(emitted: Long, depthFrames: Int): List<Long> {
            val before = fired.size
            q.settle(emitted, depthFrames * 8, 8) { e -> fired.add(e.edgeFrames); publishedAtFire.add(q.published) }
            publishedHistory.add(q.published)
            return fired.subList(before, fired.size).toList()
        }
    }

    /**
     * TA1 (what tested): The pure edge function with hand figures. emitted 1,000 and depth 804 bytes: depth frames = 804 / 8 = 100
     *   (floor), wire = 900. Edge 900 -> crossed; 901 -> not; 899 -> crossed. At 96 kHz: emitted 2,000,000, depth 800,000 frames
     *   (6,400,000 bytes) -> wire 1,200,000 >= 480,000 crossed; depth 1,600,000 frames (12,800,000 bytes) -> wire 400,000 < 480,000 not.
     *   A 6-byte frame (S24 stereo): emitted 600, depth 120 bytes = 20 frames, wire 580: edge 580 crossed, 581 not. An edge of
     *   Long.MAX_VALUE is never crossed.
     * TA2 (user-observable): The level change on the wire lands on the frame the crossfade named, not a fraction of a frame early or
     *   late, whatever the sample width.
     * TA3 (semantics): Preserves the lock's "edgePending = the queue is not empty and (emitted - source depth) < front edge" and the
     *   depth measure "sourceDepthBytes". Fails if the depth is not floored per frame or the comparison is strict at equality.
     */
    @Test
    fun `the edge function is emitted less depth frames against the edge with the boundary frame crossed`() {
        assertTrue(PassageEdgeQueue.edgeCrossed(1_000, 804, 8, 900))
        assertFalse(PassageEdgeQueue.edgeCrossed(1_000, 804, 8, 901))
        assertTrue(PassageEdgeQueue.edgeCrossed(1_000, 804, 8, 899))
        assertTrue(PassageEdgeQueue.edgeCrossed(2_000_000, 6_400_000, 8, 480_000))
        assertFalse(PassageEdgeQueue.edgeCrossed(2_000_000, 12_800_000, 8, 480_000))
        assertTrue(PassageEdgeQueue.edgeCrossed(600, 120, 6, 580))
        assertFalse(PassageEdgeQueue.edgeCrossed(600, 120, 6, 581))
        assertFalse(PassageEdgeQueue.edgeCrossed(9_000_000, 0, 8, Long.MAX_VALUE))
    }

    /**
     * TA1 (what tested): One entry (edge 480,000). (1) emitted 1,000,000, depth 800,000 frames: wire 200,000 < edge: no pop, published
     *   pending = true. (2) emitted 1,100,000, depth 600,000 frames: wire 500,000 >= edge: pops exactly [480,000]; the queue is empty;
     *   published pending = false. (3) the TRANSIENT OVERCOUNT: emitted 1,104,096, depth 900,000 frames: wire 204,096 < edge, which would
     *   reopen a latch keyed on the comparison, but the entry was popped: nothing pops, the queue stays empty, pending stays false, and
     *   no later published pair is pending. (4) a later chunk with the wire past the edge again pops nothing.
     * TA2 (user-observable): The level change at a crossfade's edge happens once. A momentary misreading of how much audio is still
     *   queued never re-applies the old level or fires the change a second time.
     * TA3 (semantics): Preserves "Each entry is popped once, so a transient depth overcount cannot reopen it. There is no separate
     *   latch" (Reductor v7 P2-1) and I8 "each queue entry fires its sink's step at most once". Fails if the compare is a latch on the
     *   comparison result, or a popped entry can re-enter.
     */
    @Test
    fun `an entry is popped once and a transient depth overcount never reopens it`() {
        val r = Rig(); r.add(e1)
        assertTrue("pending after the append", r.q.published.pending)
        assertEquals(emptyList<Long>(), r.chunk(1_000_000, 800_000))
        assertTrue(r.q.published.pending)
        assertEquals(listOf(e1), r.chunk(1_100_000, 600_000))
        assertTrue(r.q.isEmpty())
        assertFalse(r.q.published.pending)
        val mark = r.publishedHistory.size
        assertEquals("the overcount reopens nothing", emptyList<Long>(), r.chunk(1_104_096, 900_000))
        assertTrue(r.q.isEmpty())
        assertFalse(r.q.published.pending)
        assertEquals(emptyList<Long>(), r.chunk(1_200_000, 100_000))
        assertTrue("no pair after the pop is pending", r.publishedHistory.drop(mark).none { it.pending })
        assertEquals(listOf(e1), r.fired)
    }

    /**
     * TA1 (what tested): Two pending entries (480,000 and 1,440,000: a B of 20 s, both within the reservoir's lead). (1) emitted 2,000,000,
     *   depth 800,000 frames: wire 1,200,000 >= 480,000 and < 1,440,000: pops [480,000] only; one entry remains; pending stays true with the
     *   front at 1,440,000. (2) emitted 2,400,000, depth 800,000: wire 1,600,000 >= 1,440,000: pops [1,440,000]; empty; pending false. A second
     *   queue crossed in ONE compare (emitted 3,000,000, depth 600,000: wire 2,400,000) pops [480,000, 1,440,000] in that order.
     * TA2 (user-observable): Two crossfades in quick succession each change level once, at their own edge and in order: the first's change
     *   never swallows the second's, nor the reverse.
     * TA3 (semantics): Preserves "It repeats for the next entry" and "edges arrive in wire order, and the queue only appends at the back and
     *   pops at the front" (admission caps each fade at half its track), R9. Fails if a single slot loses an entry or the pops are out of order.
     */
    @Test
    fun `two pending entries pop in order, singly across chunks and together in one compare`() {
        val r = Rig(); r.add(e1); r.add(e2)
        assertEquals(listOf(e1), r.chunk(2_000_000, 800_000))
        assertFalse(r.q.isEmpty())
        assertTrue("the second edge is still ahead", r.q.published.pending)
        assertEquals(e2, r.q.published.front!!.edgeFrames)
        assertEquals(listOf(e2), r.chunk(2_400_000, 800_000))
        assertTrue(r.q.isEmpty())
        assertFalse(r.q.published.pending)

        val both = Rig(); both.add(e1); both.add(e2)
        assertEquals(listOf(e1, e2), both.chunk(3_000_000, 600_000))
        assertTrue(both.q.isEmpty())
    }

    /**
     * TA1 (what tested): Two entries pending; `clear()` (what `disposePassage` calls) empties the queue, the published pair is exactly the
     *   empty one (no front, pending false), no `fire` ran, and a later compare far past both edges (emitted 9,000,000, depth 0) pops nothing.
     *   The session's `disposePassage` calls `passageEdges.clear()` (text pin below, and in [GlidingLevelCompareWiringPinTest]).
     * TA2 (user-observable): After a seek or a rate change the Passage is gone with its pending level changes: nothing is left that could fire
     *   a stale level change into the new position.
     * TA3 (semantics): Preserves "Disposal. A seek or a rate reopen clears the queue in `disposePassage`" and I8. Fails if an entry survives
     *   the clear or the published pending flag stays true.
     */
    @Test
    fun `dispose clears the queue and nothing pops after it`() {
        val r = Rig(); r.add(e1); r.add(e2)
        assertEquals(e1, r.q.published.front!!.edgeFrames)
        r.q.clear()
        assertTrue(r.q.isEmpty())
        assertNull(r.q.published.front)
        assertFalse(r.q.published.pending)
        assertEquals(emptyList<Long>(), r.chunk(9_000_000, 0))
        assertTrue("no fire ever ran", r.fired.isEmpty())
    }

    /**
     * TA1 (what tested): DIGITAL with DVC off appends nothing, because the levels the placement reads are equal. A controller with DVC off and
     *   `setReplayGain(-6 dB)` reports `normalizationOnWire() == false` and `passageLevelLinear(null) == 1.0` (unity), so a pair of such reads
     *   has gA = gB and the placement's `law.gA != law.gB` guard queues no edge; control, DVC on: `passageLevelLinear(null)` is the hand value
     *   10^(-6/20) and `normalizationOnWire()` is true. The bridge's single `appendPassageEdge` sits inside that guard (text pin in
     *   [GlidingLevelPlacementPinTest]).
     * TA2 (user-observable): With the loudness controls off (no normalization on the wire) a crossfade has no level change to schedule and
     *   nothing is held or changed.
     * TA3 (semantics): Preserves "DIGITAL with DVC off enters nothing" and I1. Fails if a DVC-off sink reads a level other than unity.
     */
    @Test
    fun `DIGITAL with DVC off reads unity so the placement queues nothing`() {
        val db = 10.0.pow(-6.0 / 20.0).toFloat()
        val off = GlidingSeam.controller({ 0 }, { false }, { false }, { _, _ -> }, dvcEnabled = { false })
        off.setReplayGain(db)
        assertFalse(off.normalizationOnWire())
        assertEquals(1.0f, off.passageLevelLinear(null), 0f)
        val on = GlidingSeam.controller({ 0 }, { false }, { false }, { _, _ -> })
        on.setReplayGain(db)
        assertTrue(on.normalizationOnWire())
        assertEquals(db, on.passageLevelLinear(null), 1e-6f)
    }

    /**
     * TA1 (what tested): Publication order. Entries (480,000) and (1,440,000); one compare crosses the first only (emitted 2,000,000, depth
     *   800,000). The pair `fire` reads for 480,000 is already the republished one (front 1,440,000, pending true), not the popped entry's; the
     *   second compare (emitted 2,400,000, depth 800,000) fires 1,440,000 and its `fire` reads the empty pair (no front, pending false). With
     *   both crossed in one compare, the first `fire` reads front 1,440,000 and the second the empty pair.
     * TA2 (user-observable): The volume write that follows a crossfade's edge resolves the right track's level: it never reads the outgoing
     *   track's level as the incoming one's because a pop and its dispatch ran in the wrong order.
     * TA3 (semantics): Preserves "A pop publishes before it fires its dispatch" (Juris v9 P1-1; Logis v9 P1-2) and "The routing predicate and the
     *   HARDWARE resolver read only this pair". Fails if `fire` runs before the republication.
     */
    @Test
    fun `the published pair is republished before a pop's fire runs`() {
        val r = Rig(); r.add(e1); r.add(e2)
        assertEquals(listOf(e1), r.chunk(2_000_000, 800_000))
        assertEquals(e2, r.publishedAtFire.single().front!!.edgeFrames)
        assertTrue(r.publishedAtFire.single().pending)
        assertEquals(listOf(e2), r.chunk(2_400_000, 800_000))
        assertNull(r.publishedAtFire[1].front)
        assertFalse(r.publishedAtFire[1].pending)

        val both = Rig(); both.add(e1); both.add(e2)
        both.chunk(3_000_000, 600_000)
        assertEquals(e2, both.publishedAtFire[0].front!!.edgeFrames)
        assertNull(both.publishedAtFire[1].front)
    }
}
