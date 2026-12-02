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

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Gliding Level, G3 (lock G3 step 1 (3) and (5), step 2): the skip's queue entry and its edge, on the REAL [PassageEdgeQueue].
 * The entry is installed by the rite's hand-over with the edge `Long.MAX_VALUE`, which is never crossed, so the hold is up across the guard and the
 * raw prefix; the level callback sets the edge to W (into a louder track) or W + R (into a quieter one); a span-0 load removes the entry at once.
 * The queue operations are bound in [GlidingSeam].
 *
 * Real numbers: 96 kHz S32 stereo (8 bytes per frame), W = 480,000 frames (5 s), R = 96,000 frames (1 s), so W + R = 576,000. A position is the wire
 * = emitted - depthBytes / 8 (integer division): emitted 600,000 with depth 100,000 frames (800,000 bytes) is wire 500,000; depth 124,000 frames
 * (992,000 bytes) is wire 476,000 + ... computed per row below. Attestation standard: `Doctrine/test_attestation_charter.md`.
 */
class GlidingLevelSkipEdgeTest {

    private val fb = 8
    private val w = 480_000L
    private val r = 96_000L

    private fun settle(q: PassageEdgeQueue, emitted: Long, depthFrames: Long, fired: MutableList<Long> = ArrayList()): List<Long> {
        val before = fired.size
        q.settle(emitted, (depthFrames * fb).toInt(), fb) { fired.add(it.edgeFrames) }
        return fired.subList(before, fired.size).toList()
    }

    /**
     * TA1 (what tested): After the rite's install the queue holds ONE entry, published pending with the front edge `Long.MAX_VALUE`. The wire then runs
     *   on through the guard, the cut and the prefix: settles at emitted 1,000,000 / 5,000,000 / 90,000,000 with depth 0 pop NOTHING and the pair stays
     *   pending (an edge of `Long.MAX_VALUE` is never crossed).
     * TA2 (user-observable): The outgoing track keeps its level from the press, through the guard and the raw tail, until the crossfade's first frame
     *   names the edge; nothing steps in between.
     * TA3 (semantics; JVM, real queue): Lock "The skip's edge is `Long.MAX_VALUE` from its arming in the rite until the level callback at W sets it; that
     *   follows `_targetFrames`. The hold is therefore up across the guard and prefix"; I8. Fails if the install is a finite edge or the compare pops
     *   the sentinel.
     * Governing: queue.T14(c) (the skip fade), queue.T15(c) (the generation re-verify around the cut's ack), charter.D1 (the session withdraws and holds the segment).
     */
    @Test
    fun `the installed entry's edge is Long MAX_VALUE and holds across the guard and prefix`() {
        val q = PassageEdgeQueue()
        GlidingSeam.installUnplaced(q, 0L, 0, fb)
        assertEquals(Long.MAX_VALUE, q.published.front!!.edgeFrames)
        assertTrue(q.published.pending)
        for (emitted in listOf(1_000_000L, 5_000_000L, 90_000_000L)) {
            assertEquals("nothing pops at $emitted", emptyList<Long>(), settle(q, emitted, 0))
            assertTrue(q.published.pending)
        }
        assertFalse(q.isEmpty())
    }

    /**
     * TA1 (what tested): Into a LOUDER track the callback sets the edge to W = 480,000. Settle at emitted 600,000 with depth 200,000 frames: wire 400,000
     *   < 480,000, no pop, pending; depth 100,000 frames: wire 500,000 >= 480,000, pops exactly [480,000], the queue is empty, published pending false.
     * TA2 (user-observable): The next track's level change reaches the wire at the first frame of the crossfade, as the louder track's does today.
     * TA3 (semantics; JVM, real queue): Lock G3 step 2 "sets its queue entry's edge ... to that frame (W)"; section 3 "Into a louder track (U = gB) the
     *   edge is W, the mix's first byte". Fails if the edge stays at the sentinel or is set to W + R.
     * Governing: queue.T14(c) (the skip fade), queue.T15(c) (the generation re-verify around the cut's ack), charter.D1 (the session withdraws and holds the segment).
     */
    @Test
    fun `the callback sets the edge to W into a louder track and it pops once the wire passes W`() {
        val q = PassageEdgeQueue()
        GlidingSeam.installUnplaced(q, 400_000L, 0, fb)
        GlidingSeam.setNewestEdge(q, w, 400_000L, 0, fb)
        assertEquals(w, q.published.front!!.edgeFrames)
        assertTrue(q.published.pending)
        assertEquals(emptyList<Long>(), settle(q, 600_000L, 200_000L))
        assertTrue(q.published.pending)
        assertEquals(listOf(w), settle(q, 600_000L, 100_000L))
        assertTrue(q.isEmpty()); assertFalse(q.published.pending)
    }

    /**
     * TA1 (what tested): Into a QUIETER track the edge is W + R = 576,000. emitted 700,000 with depth 124,001 frames: wire 575,999 < 576,000, no pop (one
     *   frame early); depth 124,000 frames: wire 576,000, pops exactly [576,000] once; a later settle (emitted 900,000, depth 0) pops nothing.
     * TA2 (user-observable): The outgoing track is held at the louder level and the level changes at the crossfade's LAST frame, never a frame early.
     * TA3 (semantics; JVM, real queue): Section 3 "Into a quieter track (U = gA) the edge is W + R, its last"; the edge test is `>=` at equality (the
     *   boundary frame is crossed). Fails if the edge is off by one frame in either direction.
     * Governing: queue.T14(c) (the skip fade), queue.T15(c) (the generation re-verify around the cut's ack), charter.D1 (the session withdraws and holds the segment).
     */
    @Test
    fun `the callback sets the edge to W plus R into a quieter track and it pops on the very frame`() {
        val q = PassageEdgeQueue()
        GlidingSeam.installUnplaced(q, 400_000L, 0, fb)
        GlidingSeam.setNewestEdge(q, w + r, 400_000L, 0, fb)
        assertEquals(w + r, q.published.front!!.edgeFrames)
        assertEquals(emptyList<Long>(), settle(q, 700_000L, 124_001L))
        assertEquals(listOf(w + r), settle(q, 700_000L, 124_000L))
        assertEquals(emptyList<Long>(), settle(q, 900_000L, 0L))
        assertTrue(q.isEmpty())
    }

    /**
     * TA1 (what tested): A span-0 load removes the entry AT ONCE: the queue is empty, the published pair is `NONE` (front null, pending false) with
     *   nothing settled since, and no later settle (emitted 90,000,000, depth 0) fires anything: no hold can strand on an edge that will never be set.
     *   (The rite clears the whole queue in the disposal before installing, so the removal is `clear()`, built as `passageEdges.clear()`.)
     * TA2 (user-observable): A skip whose fade could not load plays as a plain cut: the level is not held to the end of the track by an entry no one
     *   will ever place.
     * TA3 (semantics; JVM, real queue): Lock G3 step 1 (5) "if `loadSkip` returned span 0, the queue entry is removed at once and republished, so no hold can
     *   strand (Conductus v8 P1-A; Logis v8 P2-1)"; I8 (the DAC is never left held past the last edge). Fails if the entry survives, the pair stays
     *   pending, or a set on the emptied queue resurrects an entry.
     * Governing: queue.T14(c) (the skip fade), queue.T15(c) (the generation re-verify around the cut's ack), charter.D1 (the session withdraws and holds the segment).
     */
    @Test
    fun `span 0 removes the newest entry at once and republishes, and strands nothing`() {
        val q = PassageEdgeQueue()
        GlidingSeam.installUnplaced(q, 0L, 0, fb)
        GlidingSeam.removeInstalled(q)
        assertTrue(q.isEmpty())
        assertNull(q.published.front); assertFalse(q.published.pending)
        assertEquals(emptyList<Long>(), settle(q, 90_000_000L, 0L))
        // After the removal nothing is left to place: a later set on the empty queue is a no-op (the callback was never given the load).
        GlidingSeam.setNewestEdge(q, w, 0L, 0, fb)
        assertTrue(q.isEmpty())
        assertNull(q.published.front)
    }

    /**
     * TA1 (what tested): With an earlier crossfade's entry (edge 480,000) pending and the skip's unplaced entry behind it, the callback's set moves ONLY
     *   the newest: the front stays 480,000; once the earlier edge pops (wire 500,000) the front is the skip's entry with its NEW edge 1,000,000, pending;
     *   a hand-over `clear()` then drops both without firing (the queue-level clear; under HARDWARE the session's cut window re-installs the entries at or behind the cut, GlidingLevelCutWindowTest), and a fresh install starts again at `Long.MAX_VALUE`.
     * TA2 (user-observable): A skip pressed while an earlier crossfade is still draining changes the DAC's or wire's level once for each crossfade, at its
     *   own edge, in order.
     * TA3 (semantics; JVM, real queue): Section 3 "the queue only appends at the back and pops at the front", I4 "At most one entry sits ahead of the
     *   written cursor, and it is the newest", the hand-over's "clears the queue without a lapse" (a clear fires nothing). Fails if the set rewrites the
     *   front or the clear fires.
     * Governing: queue.T14(c) (the skip fade), queue.T15(c) (the generation re-verify around the cut's ack), charter.D1 (the session withdraws and holds the segment).
     */
    @Test
    fun `the set moves only the newest entry, and the hand-over's clear fires nothing`() {
        val q = PassageEdgeQueue()
        val fired = ArrayList<Long>()
        q.append(PassageEdge(w), 0L, 0, fb)
        GlidingSeam.installUnplaced(q, 0L, 0, fb)
        GlidingSeam.setNewestEdge(q, 1_000_000L, 0L, 0, fb)
        assertEquals(w, q.published.front!!.edgeFrames)
        assertEquals(listOf(w), settle(q, 600_000L, 100_000L, fired))
        assertEquals(1_000_000L, q.published.front!!.edgeFrames)
        assertTrue(q.published.pending)
        q.clear()
        assertEquals("the clear fired nothing", listOf(w), fired)
        assertTrue(q.isEmpty())
        GlidingSeam.installUnplaced(q, 0L, 0, fb)
        assertEquals(Long.MAX_VALUE, q.published.front!!.edgeFrames)
    }
}
