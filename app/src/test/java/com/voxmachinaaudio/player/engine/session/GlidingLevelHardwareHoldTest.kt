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

import com.voxmachinaaudio.player.audio.hvc.HvcVolumeRange
import com.voxmachinaaudio.player.engine.gain.GainController
import com.voxmachinaaudio.player.engine.session.GlidingSeam.FB
import com.voxmachinaaudio.player.engine.session.GlidingSeam.LEAD_BYTES
import com.voxmachinaaudio.player.engine.session.GlidingSeam.LEAD_FRAMES
import com.voxmachinaaudio.player.engine.session.GlidingSeam.R0
import com.voxmachinaaudio.player.engine.session.GlidingSeam.R6
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Gliding Level, G4 (the DAC's own volume under HARDWARE), the JVM proof list of the lock's section 3 "G4". REAL [GainController] (its
 * resolver `heardHardwareNormalizationDb`, its ReplayGain writer, its duck) and REAL [PassageEdgeQueue] (its published pair, its pop-then-republish-then-fire
 * order), joined as production joins them: the resolver reads the queue's published pair and nothing else (G4 step 3; the join is `GlidingSeam.controller`,
 * pinned as text against the engine in [GlidingLevelHardwarePinTest]). A pop's "dispatch" is what the service makes of it: the resolver's answer read at
 * the instant the entry fires. DECLARED LIMIT (TA3 for every test here): `PlaybackService.dispatchHvcSetCurLocked` and the session's pop lambda cannot run
 * on the JVM (a USB device, a `NativeUsbByteSink` cast); what the resolver answers is proven here, and where the dispatch is called is pinned as text in
 * [GlidingLevelHardwarePinTest].
 *
 * Figures: setpoint -40 dB on a (-60, 0, 0.5) DAC unless a row says otherwise: 40 dB of room, so the resolver's answer is the track's offset itself.
 * 96 kHz S32 stereo, a chosen source depth of 30 s = 2,880,000 frames, within the 60 s ring `ReservoirCapacityFor` sizes (46,080,000 bytes at this geometry); edges at 480,000 (5 s) and 1,440,000 (15 s) frames of the wire.
 * Each position is hand-figured as wire = emitted - depth frames. Attestation standard: `Doctrine/test_attestation_charter.md`. Governing:
 * `Doctrine/architecture.md` arch.DSP.1, Heard Level L1'' / L3'' / I-HL2-1..3.
 */
class GlidingLevelHardwareHoldTest {

    private val e1 = 480_000L
    private val e2 = 1_440_000L

    /** Phase positions against edges e1 and e2, depth = the chosen 30 s source depth: wire = emitted - 2,880,000. */
    private val beforeE1 = 3_000_000L   // wire 120,000 < e1
    private val betweenE1E2 = 3_500_000L  // wire 620,000: >= e1, < e2
    private val afterE2 = 4_400_000L    // wire 1,520,000 >= e2

    private class Rig {
        val q = PassageEdgeQueue()
        val gc: GainController = GlidingSeam.controller(q)
        /** The resolver's answer at the instant each popped entry fired (the pair already republished). */
        val firedAnswers = ArrayList<Float>()
        fun dac(setpoint: Float = -40f, range: HvcVolumeRange? = R0): Float = GlidingSeam.dac(gc, setpoint, range)
        fun live(offsetDb: Double) = GlidingSeam.live(gc, offsetDb)
        fun chunk(emitted: Long, depthBytes: Int = LEAD_BYTES) = q.settle(emitted, depthBytes, FB) { firedAnswers.add(dac()) }
        /** A natural fade's placement: the outgoing LEADING state is captured, the entry queued at [edge]. */
        fun place(edge: Long) = GlidingSeam.enqueue(q, edge, GlidingSeam.leadingState(gc))
    }

    /**
     * TA1 (what tested): A hold is up (one entry pending at edge 480,000, snapshot of A at +6 dB; the live state then moved to B at 0 dB). The resolver answers at
     *   each dispatch reason's OWN setpoint and range, A's level, hand-figured: rocker (-40, 0 range): 6; resync (-20): 6; sink toggle (-3): ceiling min(0, max(0, -3)) = 0,
     *   room 3, so 3; resume after pause (-0.3 on a +6 DAC): ceiling min(6, max(0, -0.3)) = 0, room 0.3, so 0.3; focus regain (+2 on a +6 DAC): ceiling min(6, 2) = 2, room 0, so 0;
     *   attach with no range (-3): unbounded 6. Live B would answer 0 at every one of these. After the entry pops (emitted 3,500,000 against depth 23,040,000 bytes: wire 620,000)
     *   every row answers B's 0. A duck (`duck()` then `unduck()`) during the hold changes nothing: -12 dB native and digital, never in the dispatch's total.
     * TA2 (user-observable): On a DAC with its own volume, a volume press, a resume or a focus regain during a crossfade keeps the outgoing track at the level it was
     *   set to until the crossfade's one change; nothing in between jumps the DAC to the next track's level early.
     * TA3 (semantics): Lock G4 step 3, "Every dispatch for every reason sends the outgoing level until the edge: rocker, resync, toggle, resume, focus regain, and the marker and
     *   post-ack dispatches", and "a state resolved at each dispatch's own setpoint, never a held dB" (F-HL-3); the duck's exclusion (R1, last bullet). Fails if the resolver
     *   answers the live state, or a dB held at the snapshot's setpoint.
     */
    @Test
    fun `every dispatch reason inside the hold resolves the outgoing state at its own setpoint, and a duck changes nothing`() {
        val r = Rig()
        r.live(6.0)
        r.place(e1)
        r.live(0.0)
        class Reason(val name: String, val sp: Float, val range: HvcVolumeRange?, val held: Float)
        val reasons = listOf(
            Reason("rocker", -40f, R0, 6f), Reason("resync", -20f, R0, 6f), Reason("sink toggle", -3f, R0, 3f),
            Reason("resume", -0.3f, R6, 0.3f), Reason("focus regain", 2f, R6, 0f), Reason("attach, no range", -3f, null, 6f),
        )
        assertTrue("premise: the hold is up", r.q.published.pending)
        for (x in reasons) assertEquals("${x.name} inside the hold", x.held, r.dac(x.sp, x.range), 1e-4f)
        r.gc.duck()
        for (x in reasons) assertEquals("${x.name} under a duck inside the hold", x.held, r.dac(x.sp, x.range), 1e-4f)
        r.gc.unduck()
        r.chunk(betweenE1E2)
        assertFalse(r.q.published.pending)
        for (x in reasons) assertEquals("${x.name} after the edge", 0f, r.dac(x.sp, x.range), 1e-4f)
    }

    /** One crossfade pair of offsets (dB) for the four-order test: A, B, C. */
    private class Order(val name: String, val a: Double, val b: Double, val c: Double)

    private val orders = listOf(
        Order("quieter then quieter", 6.0, 3.0, 0.0),
        Order("quieter then louder", 3.0, 0.0, 6.0),
        Order("louder then quieter", 0.0, 6.0, 3.0),
        Order("louder then louder", 0.0, 3.0, 6.0),
    )

    /**
     * TA1 (what tested): Two Passages within the reservoir's lead (a B of 20 s), in all four orders, offsets A, B, C in dB: quieter-quieter 6, 3, 0; quieter-louder 3, 0, 6; louder-quieter
     *   0, 6, 3; louder-louder 0, 3, 6. Each crossfade is queued as the bridge queues it (the outgoing LEADING state read at its placement: A's, then, after B is seeded, B's): edge 480,000
     *   with A's snapshot, edge 1,440,000 with B's. Setpoint -40 on (-60, 0, 0.5), so the resolver answers the offset itself. The DAC answers A before the first edge (emitted 3,000,000, depth
     *   2,880,000 frames: wire 120,000), the pop of the first edge fires once and answers B (the second entry's snapshot), the pop of the second fires once and answers C (live); the answers
     *   in between (wire 620,000) are B and after the second (wire 1,520,000) C. Two dispatches in all, A to B then B to C, one each. Control for louder-quieter: with the louder fade's entry
     *   OMITTED (the single slot the lock refuses), the second entry's snapshot answers B before the first edge: the wrong level (Logis v9 P1-1).
     * TA2 (user-observable): Two short tracks in a row, each pair crossfaded, each change the DAC makes lands once, at its own crossfade, in order, in every mix of louder and quieter: the
     *   first never swallows the second, and into a quieter track after a louder one the DAC is never lifted early.
     * TA3 (semantics): Lock G4 step 2 and step 4, R9, the proof's "Two Passages ... in all four orders" and its "In louder-quieter, no dispatch before W1 resolves B". Fails if a queue entry
     *   is dropped, a snapshot answers for the wrong crossfade, or an entry fires twice.
     */
    @Test
    fun `two Passages within the lead change the DAC once each at their own edge in all four orders`() {
        for (o in orders) {
            val r = Rig()
            r.live(o.a)
            r.place(e1)
            r.live(o.b)
            r.place(e2)
            r.live(o.c)
            assertEquals("${o.name}: A before the first edge", o.a.toFloat(), r.dac(), 1e-4f)
            r.chunk(beforeE1)
            assertEquals("${o.name}: nothing fires before the first edge", 0, r.firedAnswers.size)
            assertEquals("${o.name}: A still, after a compare before the edge", o.a.toFloat(), r.dac(), 1e-4f)
            r.chunk(betweenE1E2)
            assertEquals("${o.name}: one dispatch at the first edge", 1, r.firedAnswers.size)
            assertEquals("${o.name}: A to B", o.b.toFloat(), r.firedAnswers[0], 1e-4f)
            assertEquals("${o.name}: B between the edges", o.b.toFloat(), r.dac(), 1e-4f)
            r.chunk(afterE2)
            assertEquals("${o.name}: one more at the second edge", 2, r.firedAnswers.size)
            assertEquals("${o.name}: B to C", o.c.toFloat(), r.firedAnswers[1], 1e-4f)
            assertEquals("${o.name}: C after the last edge", o.c.toFloat(), r.dac(), 1e-4f)
            r.chunk(afterE2 + 4_800)
            assertEquals("${o.name}: a later compare fires nothing", 2, r.firedAnswers.size)
        }
        // The control: louder then quieter, the louder fade's entry omitted. The second entry's snapshot (B) answers before the first edge.
        val c = Rig()
        c.live(0.0)
        c.live(6.0)
        c.place(e2)
        c.live(3.0)
        assertEquals("control: without the louder fade's entry the DAC is lifted to B early", 6f, c.dac(), 1e-4f)
        assertNotEquals("control: and that is not A's level", 0f, c.dac(), 1e-4f)
    }

    /**
     * TA1 (what tested): One entry (edge 480,000, snapshot of A at +6), live B at 0. (1) An append republishes pending = true with the entry's snapshot at the front. (2) At the pop, the
     *   pair the fire sees is already the republished one: pending false, no front. The resolver answers 0 inside the fire (B's), not 6: the pop publishes BEFORE it fires its dispatch.
     *   (3) Exactly one fire for the one entry, however many later compares run, even through a transient depth overcount (emitted 3,500,000 against depth 2,904,000 frames, wire 596,000, then
     *   emitted 3,504,800 against depth 3,000,000 frames, wire 504,800: both past the edge; and emitted 3,100,000 against depth 3,000,000 frames, wire 100,000, before it again).
     * TA2 (user-observable): The DAC is told the next track's level once, and the one telling reads the next track's level, never the outgoing one's.
     * TA3 (semantics): Lock G4 step 4 ("Each popped entry fires ... once"), "Publication: ... A pop publishes before it fires its dispatch", I8. Fails if the dispatch can read the
     *   hold after its own pop, or an entry fires twice.
     */
    @Test
    fun `a pop republishes before its dispatch reads, and fires once`() {
        val r = Rig()
        r.live(6.0)
        r.place(e1)
        r.live(0.0)
        assertTrue(r.q.published.pending)
        assertNotNull(r.q.published.front)
        assertEquals(6f, r.dac(), 1e-4f)
        r.q.settle(betweenE1E2, LEAD_BYTES, FB) {
            assertFalse("the pair is republished before the fire", r.q.published.pending)
            assertNull(r.q.published.front)
            r.firedAnswers.add(r.dac())
        }
        assertEquals(listOf(0f), r.firedAnswers)
        r.chunk(3_500_000L, 2_904_000 * FB)
        r.chunk(3_504_800L, 3_000_000 * FB)
        r.chunk(3_100_000L, 3_000_000 * FB)
        r.chunk(3_100_000L + 4_800, 2_000_000 * FB)
        assertEquals("fired once in all", 1, r.firedAnswers.size)
    }

    /**
     * TA1 (what tested): A skip pressed while an earlier crossfade is still draining. A at +6; a natural fade into B (+3, quieter) queued with A's snapshot (edge 1,440,000); B seeded live.
     *   The DAC answers 6 (held). The skip's rite captures the outgoing state as what the resolver answers now: the FRONT's snapshot (A's, whose resolver answer is 6), not `displayed`
     *   (B's, 3). It disposes with the hand-over: the queue is cleared and ONE entry {Long.MAX_VALUE, that snapshot} is installed in the same step, with no dispatch between: the DAC still
     *   answers 6. The seed writes C (0) live: still 6 (the entry is unplaced, so pending). The level callback at W sets the entry's edge (replaceNewest, which keeps the snapshot): still 6
     *   before the edge (wire 120,000 against a W of 480,000). At the edge: ONE dispatch, answering 0. So the DAC changes once, 6 to 0, never through B's 3.
     * TA2 (user-observable): Skipping during a crossfade that has not finished does not drop the DAC's level to the half-finished track's: the outgoing track keeps the level the DAC is at
     *   until the skip's own crossfade changes it, once.
     * TA3 (semantics): Lock G4 step 3 ("On the skip it is what the resolver answers before the rite's disposal: the front entry's snapshot if a hold is up, otherwise `displayed`"), step 5
     *   ("The T14 rite's disposal never lapses. It hands over"), G3 record C1 (`replaceNewest` keeps the snapshot), R7. Fails if the snapshot is `displayed`, the hand-over fires, or
     *   the callback's replacement loses the snapshot.
     */
    @Test
    fun `a skip during a draining crossfade inherits the held level and the DAC changes once`() {
        val r = Rig()
        r.live(6.0)
        val snapA = GlidingSeam.leadingState(r.gc)
        GlidingSeam.enqueue(r.q, e2, snapA)
        r.live(3.0)
        assertEquals("premise: held at A", 6f, r.dac(), 1e-4f)
        val snap = GlidingSeam.captureOutgoing(r.gc)
        assertEquals("the snapshot is the front's, the held state", snapA, snap)
        assertNotEquals("and not displayed", r.gc.displayedNormalization, snap)
        r.q.clear()
        GlidingSeam.handOver(r.q, snap, beforeE1, LEAD_BYTES)
        assertTrue("the hand-over is pending at once", r.q.published.pending)
        assertEquals("no dispatch at the disposal: the DAC is where it was", 6f, r.dac(), 1e-4f)
        assertEquals("the hand-over has not fired", 0, r.firedAnswers.size)
        r.live(0.0)
        assertEquals("the seed's write leaves the DAC held", 6f, r.dac(), 1e-4f)
        r.chunk(beforeE1)
        assertEquals("unplaced: Long.MAX_VALUE is never crossed", 0, r.firedAnswers.size)
        GlidingSeam.setNewestEdge(r.q, e1, beforeE1, LEAD_BYTES, FB)
        assertEquals("the callback's edge keeps the snapshot", 6f, r.dac(), 1e-4f)
        r.chunk(beforeE1)
        assertEquals(0, r.firedAnswers.size)
        r.chunk(betweenE1E2)
        assertEquals("one dispatch at the skip's edge", listOf(0f), r.firedAnswers)
        assertEquals(0f, r.dac(), 1e-4f)
    }

    /**
     * TA1 (what tested): The hold across the guard and the prefix, then the span-0 removal. The hand-over entry sits at Long.MAX_VALUE: at any position (emitted 9,000,000 against depth 0, wire
     *   9,000,000) the pair stays pending and the DAC answers the outgoing +6 against live 0. Span 0 (the host loaded no span): the rite removes the entry at once (`clear`, the queue then
     *   holding only it): the pair is not pending, the DAC answers live 0, and nothing fired.
     * TA2 (user-observable): A skip whose next track never gets a crossfade (it loaded too late) is never stranded with the DAC held at the outgoing track's level.
     * TA3 (semantics): Lock G4 proof, "the edge at Long.MAX_VALUE until the callback; span 0 removes it at once"; I8 ("the DAC is never left held past ... a disposal"); R8's
     *   cold-start complement. Fails if the sentinel edge can be crossed, or the removal leaves the hold published.
     */
    @Test
    fun `the hand-over holds at Long MAX_VALUE until the callback, and span 0 removes it at once`() {
        val r = Rig()
        r.live(6.0)
        val snap = GlidingSeam.captureOutgoing(r.gc)
        GlidingSeam.handOver(r.q, snap, 0L, 0)
        r.live(0.0)
        r.chunk(9_000_000L, 0)
        assertTrue("never crossed", r.q.published.pending)
        assertEquals("held across the guard and the prefix", 6f, r.dac(), 1e-4f)
        assertEquals(0, r.firedAnswers.size)
        GlidingSeam.removeInstalled(r.q)
        assertFalse(r.q.published.pending)
        assertNull(r.q.published.front)
        assertEquals("live after the removal", 0f, r.dac(), 1e-4f)
        assertEquals(0, r.firedAnswers.size)
    }

    /**
     * TA1 (what tested): A lapse: a seek or a rate reopen disposes the Passage with the queue not empty (two entries, snapshots +6 and +3, live 0). `clear` empties it and republishes the empty
     *   pair; the dispatch the lapse then fires reads LIVE: 0, not 6 or 3 (after the clear). Hand-figure at setpoint -40: 0; at setpoint -3 on (-60, 0): 0. And the DAC is not left held:
     *   a compare far past both edges fires nothing (the queue is gone).
     * TA2 (user-observable): After a seek in the middle of a crossfade, the DAC settles at the track now playing's level, once, and does not stay at the outgoing track's.
     * TA3 (semantics): Lock G4 step 5 ("A lapse without the edge ... fires the same single dispatch, after the queue is cleared, so it reads live. The DAC is never left at an outgoing
     *   level"), I8, L3'' extended (the third dispatch site). Fails if the lapse reads the hold, or an entry survives the clear.
     */
    @Test
    fun `a lapse reads live after the queue is cleared`() {
        val r = Rig()
        r.live(6.0)
        r.place(e1)
        r.live(3.0)
        r.place(e2)
        r.live(0.0)
        assertEquals("premise: held at A", 6f, r.dac(), 1e-4f)
        r.q.clear()
        assertFalse(r.q.published.pending)
        assertEquals("the lapse's dispatch reads live", 0f, r.dac(), 1e-4f)
        assertEquals(0f, r.dac(-3f, R0), 1e-4f)
        r.chunk(9_000_000L, 0)
        assertEquals("nothing is left to fire", 0, r.firedAnswers.size)
    }

    /**
     * TA1 (what tested): The Regent retired the toggle cancel ("Retire it"): a sink or DVC toggle during a hold leaves the hold in place. Entry at 480,000 with A's snapshot (+6), live 0:
     *   the DAC answers 6. After `setRgSink(DIGITAL)`, then back to HARDWARE, and `setDigitalVolumeEnabled(false)` then `(true)` (each a genuine change), the front is still pending and still
     *   answers A's 6 (the resolver is the HARDWARE arm, sink-neutral; no snapshot is voided); the queue still holds its one entry. The pop at wire 620,000 fires ONCE and answers live 0.
     * TA2 (user-observable): Switching the normalization route or the digital volume in the middle of a crossfade does not move the DAC early: the outgoing track keeps its level until the
     *   crossfade's one change.
     * TA3 (semantics): Lock G4 step 3 (the hold answers the snapshot) and the ruling that retired step 6's snapshot clearing (the Regent, "Retire it"); R1 (a toggle mid-fade is a declared
     *   residual); I8 (each entry fires at most once). Fails if a toggle voids or replaces the snapshot, drops the entry, or the later pop fires twice or not at all.
     */
    @Test
    fun `a toggle during the hold leaves the held snapshot answering and the entry pops once`() {
        val r = Rig()
        r.live(6.0)
        r.place(e1)
        r.live(0.0)
        assertEquals(6f, r.dac(), 1e-4f)
        r.gc.setRgSink(com.voxmachinaaudio.player.engine.gain.RgSink.DIGITAL)
        r.gc.setRgSink(com.voxmachinaaudio.player.engine.gain.RgSink.HARDWARE)
        r.gc.setDigitalVolumeEnabled(true)
        assertTrue("a genuine DVC change", r.gc.setDigitalVolumeEnabled(false))
        assertTrue("and back", r.gc.setDigitalVolumeEnabled(true))
        assertFalse("the entry stays", r.q.isEmpty())
        assertTrue("and stays pending", r.q.published.pending)
        assertEquals("the hold still answers A", 6f, r.dac(), 1e-4f)
        r.chunk(beforeE1)
        assertEquals("nothing fires before the edge", 0, r.firedAnswers.size)
        r.chunk(betweenE1E2)
        assertEquals("the pop fires once, at live", listOf(0f), r.firedAnswers)
        r.chunk(afterE2)
        assertEquals(1, r.firedAnswers.size)
    }

    /**
     * TA1 (what tested): The path-level edge as a pure function of (emitted, source depth, frame size, edge), real depths: 96 kHz S32 stereo (8 bytes per frame), a source depth of 30 s =
     *   23,040,000 bytes (2,880,000 frames), emitted advancing 4,800 frames (50 ms) a chunk from 3,000,000 against an edge of 480,000. Wire = emitted - 2,880,000: the entry pops at the first chunk
     *   whose wire is >= 480,000, emitted 3,360,000 = 3,000,000 + 75 x 4,800 exactly (chunk 74, emitted 3,355,200, wire 475,200, does not). Exactly one fire. Then the drain: emitted fixed at
     *   3,000,000 and the depth falling 4,800 frames a chunk from 2,880,000: wire = 3,000,000 - depth, crossing at depth 2,520,000 = 2,880,000 - 75 x 4,800: chunk 75, exactly. Exactly one fire.
     * TA2 (user-observable): The DAC changes when the crossfade's last byte of the outgoing track has reached it (the wire), not 30 s early at the source depth, and it changes in the
     *   drain at the end of a session too.
     * TA3 (semantics): Lock section 3, "The depth measure is sourceDepthBytes", "edgePending = the queue is not empty and (emitted - source depth) < front edge", R8 (the Phase 2 compare
     *   is the edge's last home). Fails if the pop keys off emitted alone, or off a coarser measure.
     */
    @Test
    fun `the pop lands on the first chunk whose wire reaches the edge, filling and draining`() {
        val fill = Rig()
        fill.live(6.0); fill.place(e1); fill.live(0.0)
        var firedAt = -1
        for (n in 0..100) {
            val before = fill.firedAnswers.size
            fill.chunk(3_000_000L + n * 4_800L)
            if (fill.firedAnswers.size > before) { assertEquals(-1, firedAt); firedAt = n }
        }
        assertEquals("the fill pops at chunk 75", 75, firedAt)
        assertEquals(1, fill.firedAnswers.size)

        val drain = Rig()
        drain.live(6.0); drain.place(e1); drain.live(0.0)
        firedAt = -1
        for (n in 0..100) {
            val before = drain.firedAnswers.size
            drain.chunk(3_000_000L, (LEAD_FRAMES - n * 4_800) * FB)
            if (drain.firedAnswers.size > before) { assertEquals(-1, firedAt); firedAt = n }
        }
        assertEquals("the drain pops at chunk 75", 75, firedAt)
        assertEquals(1, drain.firedAnswers.size)
    }

    /**
     * TA1 (what tested): I8's last clause, "the DAC is never left held past the last edge, a disposal, or a toggle": after the last entry pops, the pair is the empty one (no front, pending false)
     *   and the resolver answers live for every setpoint tried (-40: 0; -3: 0; +2 on a +6 DAC: 0); the same after a clear.
     * TA2 (user-observable): However a crossfade ends, the DAC is on the playing track's level afterwards.
     * TA3 (semantics): I8; Heard Level I-HL2-1 (outside a window, heard equals live). Fails if the published pair or the resolver keeps the snapshot after the last pop.
     */
    @Test
    fun `after the last edge the pair is empty and the DAC answers live`() {
        val r = Rig()
        r.live(6.0); r.place(e1); r.live(0.0)
        r.chunk(betweenE1E2)
        assertNull(r.q.published.front)
        assertFalse(r.q.published.pending)
        for ((sp, range) in listOf(-40f to R0, -3f to R0, 2f to R6)) assertEquals(0f, r.dac(sp, range), 1e-4f)
    }
}
