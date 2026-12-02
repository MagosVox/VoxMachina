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

import com.voxmachinaaudio.player.engine.gain.DisplayedNormalization
import com.voxmachinaaudio.player.engine.gain.GainController
import com.voxmachinaaudio.player.engine.session.GlidingSeam.FB
import com.voxmachinaaudio.player.engine.session.GlidingSeam.R0
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Gliding Level, G4 cure: the HARDWARE cut window (pre-merge P1). An edge E in (deployed, cut] is still pending on the wire but lies at or behind the cut, so the native
 * FIFO KEEPS it (it pops only entries beyond the cut, `usb_iso_transport.cpp` ~1481-1548). The Kotlin queue does the same at the rite: `takeAtOrBehind(cut)` sets aside the entries at or behind the
 * cut; the cap, the outgoing snapshot and the disposal's clear then see only the entries beyond it; `disposePassage` re-appends each kept entry RE-BASED (E - cut, at emitted 0: the cut is the new
 * domain's frame 0) ahead of the hand-over.
 *
 * REAL [PassageEdgeQueue] and REAL [GainController]. DECLARED LIMIT (TA3 for every row): `performT14Rite` and `disposePassage` cannot run on the JVM (a JNI-bound sink), so the rite's COMPOSITION is a
 * transcription ([CutSeam.rite]) of the built code over the real queue's methods: the methods' behaviour is executed, the call order and gating inside the rite are a TEXT PIN (weak, last row).
 * Attestation standard: `Doctrine/test_attestation_charter.md`.
 *
 * Figures: 96 kHz S32 stereo, 8 bytes a frame. Written head F = 1,000,000 frames. Reservoir fill 480,000 bytes (60,000 frames), guard 200 ms = 19,200 frames = 153,600 bytes, so the cut sits
 * (fill - guard) = 326,400 bytes = 40,800 frames behind the head: cut = 959,200. The sink's SOURCE depth is the ring PLUS the bytes in flight (`sourceDepthBytes()`); these figures ASSUME IN-FLIGHT = 0, so
 * depth = the fill, 60,000 frames, and deployed = 940,000; window = (940,000, 959,200]; E = 950,000 lies in it. After the rite the ring is the guard (153,600 B = 19,200 frames) and the cut is frame 0, so
 * the new deployed position is `emitted - 19,200` (the old 940,000 is -19,200). The in-flight figure enters BOTH domains equally (before: fill + inflight; after: guard + inflight), so the re-base is exact
 * for any of it: the row `the re-base is exact for any in-flight figure` runs it nonzero against a hand-figured oracle.
 */
class GlidingLevelCutWindowTest {

    private val f = 1_000_000L
    private val fill = 480_000
    private val guard = 153_600
    private val depth = 480_000
    private val cut = 959_200L
    private val eIn = 950_000L      // inside (deployed 940,000, cut 959,200]
    private val eBeyond = 988_000L  // 0.3 s past the cut

    private class Rig {
        val q = PassageEdgeQueue()
        val gc: GainController = GlidingSeam.controller(q)
        val fired = ArrayList<Long>()
        val dacAtFire = ArrayList<Float>()
        fun live(db: Double) = GlidingSeam.live(gc, db)
        fun leading(): DisplayedNormalization = GlidingSeam.leadingState(gc)
        fun place(edge: Long, snap: DisplayedNormalization, moved: Boolean) = q.append(PassageEdge(edge, snap, moved), 1_000_000L, 480_000, FB)
        fun dac(): Float = GlidingSeam.dac(gc)
        /** After the rite: the new domain (the cut is frame 0); source depth = the truncated ring (the guard, 153,600 B) + [inFlightBytes] (0 unless a row says otherwise). */
        fun after(emitted: Long, inFlightBytes: Int = 0) = q.settle(emitted, 153_600 + inFlightBytes, FB) { fired.add(it.edgeFrames); dacAtFire.add(dac()) }
    }

    /**
     * TA1 (what tested): A MOVED edge inside the cut window, into a quieter track. A is +6 dB, B 0 dB; the edge 950,000 (moved, snapshot of A) sits in (940,000, 959,200]. The first moved held edge beyond the
     *   cut is none, so there is no cap (`Long.MAX_VALUE`), where the G4 formula gave (950,000 - 1,000,000) x 8 + 326,400 = -73,600, coerced to 0, a flush: so the withdrawal takes bytes. The outgoing
     *   snapshot is `displayed` (B, 0 dB), not A's. E is KEPT, re-based: E' = 950,000 - 959,200 = -9,200. With the guard ring (19,200 frames) the new deployed position is emitted - 19,200, so E' pops at new
     *   emitted 10,000 (the same 10,000 frames of deployed advance, 940,000 to 950,000, as before), not at 9,999. Before it pops the DAC answers A's +6; at the pop (the pair republished first) it answers B's 0,
     *   once; the hand-over, behind it at `Long.MAX_VALUE`, is never crossed.
     * TA2 (user-observable): A skip pressed within 200 ms before a crossfade's edge into a quieter track still fades out in full, and the DAC takes its one step at the edge; it is not a hard cut.
     * TA3 (semantics; the rite's composition is a transcription): Lock section 4 item 8 ("It never jumps") and R3, the native FIFO's keep-at-or-below-the-cut. Fails if an edge at or behind the cut still caps
     *   the withdrawal to 0, is dropped, takes A's snapshot, is not re-based, or fires twice or not at all.
     */
    @Test
    fun `a moved edge inside the cut window into a quieter track is kept, uncapped, and pops once`() {
        val r = Rig()
        r.live(6.0)
        r.place(eIn, r.leading(), moved = true)
        r.live(0.0)
        val out = CutSeam.rite(r.q, r.gc, f, fill, guard, depth)
        assertEquals("no cap: the edge is not beyond the cut", Long.MAX_VALUE, out.edgeCapBytes)
        assertFalse("not a flush", out.flushed)
        assertEquals("the snapshot is displayed (B): the DAC at the cut's byte", r.gc.displayedNormalization, out.snapshot)
        assertEquals("the kept edge is the front, re-based (950,000 - 959,200)", eIn - cut, r.q.published.front!!.edgeFrames)
        assertTrue(r.q.published.pending)
        assertEquals("until E pops the DAC still answers A", 6f, r.dac(), 1e-4f)
        r.after(9_999L)
        assertEquals("new deployed 9,999 - 19,200 = -9,201 has not reached -9,200", 0, r.fired.size)
        r.after(10_000L)
        assertEquals("E pops once, at its re-based edge", listOf(eIn - cut), r.fired)
        assertEquals("and its step lands on B", 0f, r.dacAtFire.single(), 1e-4f)
        r.after(500_000L)
        assertEquals("never again; the hand-over at MAX is not crossed", 1, r.fired.size)
        assertTrue("the hand-over remains, unplaced", r.q.published.pending && r.q.published.front!!.edgeFrames == Long.MAX_VALUE)
    }

    /**
     * TA1 (what tested): An UNMOVED edge at or behind the cut, into a louder track. A is 0 dB, B +6 dB; the edge 950,000 (unmoved, snapshot of A) lies in the window. The copy past E was mixed for gB, so the
     *   outgoing side starts from B's state: the outgoing snapshot is `displayed` (B, +6), E is kept (re-based), and the skip's HARDWARE gA, read as the engine's getter reads it
     *   (`passageHeardLevelLinear(range, <the snapshot the rite carried>)`: the rite's own `outgoingSnapshot`, handed through the level callback), is B's landed level lin(6 dB) = 1.9953. Control: the heard-state
     *   resolver's read at the same instant (the front entry's snapshot, A) answers 1.0, the wrong value the carried snapshot exists to avoid. Before E pops the DAC itself answers A (0); at E's pop it answers 6.
     * TA2 (user-observable): A skip pressed just after the edge into a louder track fades the outgoing side at the level the listener already hears there, not dipped to the quieter track's level.
     * TA3 (semantics; the read is the controller's real method over the real queue; the rite's composition is transcribed): R5, G4 step 3 ("the DAC at the cut's byte"). Fails if the snapshot is A's, E is dropped,
     *   or the skip's gA still resolves the front entry's pre-edge snapshot.
     */
    @Test
    fun `an unmoved edge at or behind the cut into a louder track is kept and the skip's gA is the post-edge state`() {
        val r = Rig()
        r.live(0.0)
        r.place(eIn, r.leading(), moved = false)
        r.live(6.0)
        val out = CutSeam.rite(r.q, r.gc, f, fill, guard, depth)
        assertEquals(Long.MAX_VALUE, out.edgeCapBytes)
        assertEquals("the outgoing snapshot is B's (the DAC at the cut's byte)", r.gc.displayedNormalization, out.snapshot)
        assertEquals("E is kept, re-based", eIn - cut, r.q.published.front!!.edgeFrames)
        assertEquals("before E pops the DAC answers A", 0f, r.dac(), 1e-4f)
        assertEquals("the skip's gA is the post-edge level", GlidingSeam.lin(6.0), CutSeam.skipHeardLevel(r.gc, out.snapshot), 1e-4f)
        assertEquals("control: the resolver's read (the front's) would be A's", 1.0f, r.gc.passageHeardLevelLinear(R0, r.gc.heardSnapshot()), 1e-4f)
        r.after(10_000L)
        assertEquals(listOf(eIn - cut), r.fired)
        assertEquals("E's step lands on B", 6f, r.dacAtFire.single(), 1e-4f)
    }

    /**
     * TA1 (what tested): An edge BEYOND the cut is today's G4 behaviour, unchanged. Moved edge 988,000 (0.3 s past the cut at 959,200) with A's snapshot (+6; live 0): the cap is 230,400 bytes, exactly 28,800
     *   frames x 8 (the figure of `GlidingLevelHardwareCureTest`); the snapshot is the ENTRY's (A's +6: the step has not come); the entry is DROPPED and the queue holds only the hand-over (front edge
     *   `Long.MAX_VALUE`, snapshot A's). An unmoved entry beyond the cut is dropped too, with no cap (`Long.MAX_VALUE`).
     * TA2 (user-observable): A skip pressed 0.3 s before a crossfade's edge still fades for exactly 0.3 s and the DAC holds the outgoing level through it.
     * TA3 (semantics; transcribed rite): R3 "Shorter fade" under HARDWARE as it stood at `359102c20`. Fails if the cure moves a beyond-the-cut edge into the kept set or changes the cap.
     */
    @Test
    fun `an edge beyond the cut keeps today's cap, drop and snapshot`() {
        val r = Rig()
        r.live(6.0)
        val snapA = r.leading()
        r.place(eBeyond, snapA, moved = true)
        r.live(0.0)
        val out = CutSeam.rite(r.q, r.gc, f, fill, guard, depth)
        assertEquals(230_400L, out.edgeCapBytes)
        assertEquals((eBeyond - cut) * FB, out.edgeCapBytes)
        assertEquals("the snapshot is the entry's", snapA, out.snapshot)
        assertEquals("only the hand-over remains", Long.MAX_VALUE, r.q.published.front!!.edgeFrames)
        assertEquals(snapA, r.q.published.front!!.snapshot)
        r.after(2_000_000L)
        assertTrue("the dropped entry never pops", r.fired.isEmpty())

        val u = Rig()
        u.live(0.0)
        u.place(eBeyond, u.leading(), moved = false)
        u.live(6.0)
        val outU = CutSeam.rite(u.q, u.gc, f, fill, guard, depth)
        assertEquals(Long.MAX_VALUE, outU.edgeCapBytes)
        assertEquals(Long.MAX_VALUE, u.q.published.front!!.edgeFrames)
        u.after(2_000_000L)
        assertTrue(u.fired.isEmpty())
    }

    /**
     * TA1 (what tested): Two entries, one each side of the cut, in wire order [E1 = 950,000 unmoved in the window, snapshot X; E2 = 988,000 moved beyond the cut, snapshot Y]. The cap is E2's (230,400): E1, at or
     *   behind the cut, is not a candidate. The outgoing snapshot is Y (the FIRST entry beyond the cut), never X. After the rite E1 is kept (re-based to -9,200) and E2 gone: E1 pops once at new emitted 10,000
     *   and then only the hand-over (snapshot Y) is left, with no second pop at any position.
     * TA2 (user-observable): A skip between two close crossfades fades to the second edge, with the DAC at the level it takes at the first.
     * TA3 (semantics): Brief items 1-3 (kept at-or-behind; cap and snapshot only at the first entry beyond). Fails if the cap or the snapshot reads the kept entry, or E2 survives.
     */
    @Test
    fun `with an edge each side of the cut the cap and the snapshot read the one beyond and only it is dropped`() {
        val r = Rig()
        r.live(0.0)
        val x = r.leading()
        r.place(eIn, x, moved = false)
        r.live(3.0)
        val y = r.leading()
        r.place(eBeyond, y, moved = true)
        r.live(6.0)
        val out = CutSeam.rite(r.q, r.gc, f, fill, guard, depth)
        assertEquals(230_400L, out.edgeCapBytes)
        assertEquals(y, out.snapshot)
        assertEquals(eIn - cut, r.q.published.front!!.edgeFrames)
        r.after(10_000L)
        assertEquals(listOf(eIn - cut), r.fired)
        assertEquals("only the hand-over is left", Long.MAX_VALUE, r.q.published.front!!.edgeFrames)
        assertEquals(y, r.q.published.front!!.snapshot)
        r.after(3_000_000L)
        assertEquals(1, r.fired.size)
    }

    /**
     * TA1 (what tested): The cut's boundary and the domain. The cut is `framesEmitted - (fill - guard) / bytesPerFrame` = 1,000,000 - 326,400 / 8 = 959,200 frames, the identity the cap's formula uses: the old cap
     *   (E - F) x 8 + 326,400 is <= 0 exactly when E <= 959,200 (E = 959,200 gives 0; 959,201 gives 8). An edge AT the cut (959,200) is kept; 959,201 is dropped. Kept entries are RE-BASED by the cut
     *   (`disposePassage` appends E - cut at emitted 0): E = 959,200 becomes 0 and pops when new emitted - 19,200 >= 0, at 19,200 and not 19,199; 959,199 becomes -1 and pops at 19,199 and not 19,198.
     * TA2 (user-observable): The DAC's step lands at the same instant it would have without the skip.
     * TA3 (semantics): Brief item 4 (domain) and item 1. The hand arithmetic is the oracle. Fails if the filter is off by one, or the re-base is wrong.
     */
    @Test
    fun `the cut keeps an edge at it, drops one past it, and a kept edge is re-based by the cut`() {
        assertEquals(959_200L, f - (fill - guard).toLong() / FB)
        assertEquals(0L, (959_200L - f) * FB + (fill - guard))
        assertEquals(8L, (959_201L - f) * FB + (fill - guard))
        for ((edge, kept) in listOf(959_200L to true, 959_201L to false, 959_199L to true)) {
            val r = Rig()
            r.live(6.0)
            r.place(edge, r.leading(), moved = true)
            r.live(0.0)
            CutSeam.rite(r.q, r.gc, f, fill, guard, depth)
            if (kept) {
                val rebased = edge - cut
                assertEquals("edge $edge is kept, re-based by the cut", rebased, r.q.published.front!!.edgeFrames)
                r.after(rebased + 19_200L - 1)
                assertTrue("not yet at $edge", r.fired.isEmpty())
                r.after(rebased + 19_200L)
                assertEquals(listOf(rebased), r.fired)
            } else {
                assertEquals("edge $edge is dropped", Long.MAX_VALUE, r.q.published.front!!.edgeFrames)
            }
        }
    }

    /**
     * TA1 (what tested): `takeAtOrBehind` and the cap's guards. An entry with no snapshot (created under DIGITAL) is never a cap; an empty queue takes nothing, caps nothing and resolves `displayed`;
     *   over edges [100, 200, 300], `takeAtOrBehind(200)` returns [100, 200] oldest first (at-or-behind inclusive) and leaves 300 as the published front.
     * TA2 (user-observable): Nothing changes on the digital route.
     * TA3 (semantics; the DIGITAL path itself is the rite's gate, pinned in the next test, weak). Fails if an unheld entry is read as a cap or the prefix is mis-cut.
     */
    @Test
    fun `an unheld entry is never a cap, an empty queue is plain displayed, and the prefix is cut inclusively`() {
        val r = Rig()
        r.live(6.0)
        r.q.append(PassageEdge(eBeyond, null, moved = true), f, depth, FB)
        assertNull(r.q.firstMovedHeldEdgeFrames())
        val e = Rig()
        assertNull(e.q.firstMovedHeldEdgeFrames())
        assertTrue(e.q.takeAtOrBehind(cut, f, depth, FB).isEmpty())
        assertEquals(e.gc.displayedNormalization, CutSeam.snapshotBeyond(e.q, e.gc.displayedNormalization))
        val p = PassageEdgeQueue()
        for (x in listOf(100L, 200L, 300L)) p.append(PassageEdge(x), 0L, 0, FB)
        assertEquals(listOf(100L, 200L), p.takeAtOrBehind(200L, 0L, 0, FB).map { it.edgeFrames })
        assertEquals(300L, p.published.front!!.edgeFrames)
    }

    /**
     * TA1 (what tested): The re-base is exact for any in-flight figure. In-flight bytes in {0, 8,000, 400,000} (the sink's source depth = ring + in-flight: before the rite fill + inflight, after it guard + inflight).
     *   The oracle is hand-figured from the wire, not from the re-base: E = 950,000 pops when the DEPLOYED position reaches it; before the rite deployed = 1,000,000 - (480,000 + inflight) / 8, so the pop is
     *   `E - deployed` = 950,000 - 1,000,000 + (480,000 + inflight) / 8 frames of emitted advance after the rite (the new domain starts at emitted 0). It pops at exactly that emitted frame and not one before.
     * TA2 (user-observable): The DAC's step lands at the same instant it would have without the skip, however much was in flight at the press.
     * TA3 (semantics; the transcribed rite over the real queue): Brief item 4 (domain); the disposal's re-base comment. Fails if the re-base depends on the in-flight figure.
     */
    @Test
    fun `the re-base is exact for any in-flight figure`() {
        for (inFlight in listOf(0, 8_000, 400_000)) {
            val r = Rig()
            r.live(6.0)
            r.place(eIn, r.leading(), moved = true)
            r.live(0.0)
            CutSeam.rite(r.q, r.gc, f, fill, guard, depth + inFlight)
            val pop = eIn - f + (fill + inFlight) / FB   // hand-figured: emitted frames after the rite at which the deployed position reaches E
            r.after(pop - 1L, inFlight)
            assertTrue("inflight=$inFlight: not at ${pop - 1}", r.fired.isEmpty())
            r.after(pop, inFlight)
            assertEquals("inflight=$inFlight: pops once at $pop", listOf(eIn - cut), r.fired)
        }
    }

    /**
     * TA1 (what tested): The pre-take settle. An edge E0 = 930,000 the deployed position (940,000) has ALREADY crossed but the per-chunk compare has not yet popped (it lags up to ~100 ms at the gated
     *   sites) sits at the front, ahead of E = 950,000 in the window. The rite settles first: E0 pops once and fires its step before the take, so the take sets aside only E (kept, re-based) and E0 is never
     *   re-based into the new domain (where it would be crossed at once and fire a SECOND step). Control (`settleFirst = false`, the pre-cure order): the take sets aside BOTH, E0 re-based to -29,200 with
     *   it, and the settle in the new domain pops E0 at once, out of wire order with the DAC's real position.
     * TA2 (user-observable): A skip pressed just after a crossfade's edge never replays that edge's level step.
     * TA3 (semantics; the transcribed rite over the real queue, DECLARED WEAK for the order inside the real rite, pinned by the text row): Juris P2 (make the crossed-unsettled case unreachable). Fails if the
     *   take precedes the settle.
     */
    @Test
    fun `the rite settles a crossed edge before the take, so it fires once and is never re-based`() {
        val e0 = 930_000L
        val r = Rig()
        r.live(0.0)
        r.place(e0, r.leading(), moved = false)
        r.live(6.0)
        r.place(eIn, r.leading(), moved = true)
        r.live(0.0)
        val out = CutSeam.rite(r.q, r.gc, f, fill, guard, depth, settleFirst = true) { r.fired.add(it.edgeFrames) }
        assertEquals("E0 popped once, before the take", listOf(e0), r.fired)
        assertEquals("only E is kept", listOf(eIn), out.kept.map { it.edgeFrames })
        assertEquals(eIn - cut, r.q.published.front!!.edgeFrames)

        val c = Rig()
        c.live(0.0)
        c.place(e0, c.leading(), moved = false)
        c.live(6.0)
        c.place(eIn, c.leading(), moved = true)
        c.live(0.0)
        val ctl = CutSeam.rite(c.q, c.gc, f, fill, guard, depth, settleFirst = false)
        assertEquals("control: the take sets both aside", listOf(e0, eIn), ctl.kept.map { it.edgeFrames })
        assertEquals("control: E0 is re-based behind the cut", e0 - cut, c.q.published.front!!.edgeFrames)
    }

    /**
     * TA1 (what tested): WEAK TEXT PIN (TA3 declared). In `performT14Rite`: (1) `passageEdges.takeAtOrBehind(` precedes the cap read, the withdrawal and the disposal, directly under
     *   `if (!holdUnderDigitalDvc && t14Pending.levelAtMix != null)`; (1b) `settlePassageEdges()` runs inside that guard, BEFORE the take, with no withdrawal between them; (2) the kept entries reach
     *   `disposePassage` only under `holdUnderHardware`; (3) `disposePassage` re-appends `kept.edgeFrames - cutFrames` at emitted 0 before the hand-over; (4) one reading: the rite's callback is handed
     *   `outgoingSnapshot`, the engine's heard-level getter takes it as its parameter, and neither `newestSnapshot` nor the engine's `activeSession` cast survives.
     * TA2 (user-observable): none directly; it guards the order and the DIGITAL identity the executed rows cannot reach.
     * TA3 (semantics; STRUCTURE ONLY, WEAK): Brief constraint "DIGITAL, SM, BP and DSD stay byte for byte". A pin proves presence and order, not behaviour; fails if the retention is missing, ungated or follows the cap.
     */
    @Test
    fun `the rite settles then retains at the cut before the cap, gated off DIGITAL, and the disposal re-bases`() {
        val src = GlidingSeam.source("engine/session/PacedStreamingSession.kt")
        val rite = GlidingSeam.flat(GlidingSeam.between(src, GlidingSeam.Tokens.RITE_FROM, GlidingSeam.Tokens.RITE_TO))
        val retain = GlidingSeam.idx(rite, CutSeam.RETAIN_CALL)
        assertTrue("retention precedes the cap read", retain < GlidingSeam.idx(rite, "passageEdges.firstMovedHeldEdgeFrames()"))
        assertTrue("retention precedes the withdrawal", retain < GlidingSeam.idx(rite, GlidingSeam.Tokens.WITHDRAW))
        assertTrue("retention precedes the disposal", retain < GlidingSeam.idx(rite, GlidingSeam.Tokens.DISPOSE, retain))
        val before = rite.substring(maxOf(0, retain - 320), retain)
        assertTrue("guarded off the native DIGITAL hold: $before", before.contains("if (!holdUnderDigitalDvc && t14Pending.levelAtMix != null)"))
        val guardAt = rite.lastIndexOf("if (!holdUnderDigitalDvc && t14Pending.levelAtMix != null)", retain)
        val settleAt = rite.indexOf("settlePassageEdges()", guardAt)
        assertTrue("the settle sits inside the guard, before the take", settleAt in (guardAt + 1) until retain)
        assertFalse("no withdrawal between the settle and the take", rite.substring(settleAt, retain).contains(GlidingSeam.Tokens.WITHDRAW))
        assertTrue("kept entries reach the disposal only under HARDWARE", rite.contains("keptAtCut = if (holdUnderHardware) keptAtCut else emptyList()"))
        val d = GlidingSeam.flat(GlidingSeam.bodyOf(src, "private fun disposePassage("))
        val reb = GlidingSeam.idx(d, "PassageEdge(kept.edgeFrames - cutFrames, kept.snapshot, kept.moved), 0L, depth, bpf)")
        assertTrue("the hand-over is installed behind the kept entries", reb < GlidingSeam.idx(d, "appendPassageEdge(Long.MAX_VALUE, outgoingSnapshot, emittedFrames = 0L)"))
        assertTrue("the rite's callback is handed the carried snapshot", rite.contains(GlidingSeam.Tokens.RITE_LEVEL_CALL))
        val eng = GlidingSeam.flat(GlidingSeam.source("engine/PlaybackEngine.kt"))
        assertTrue("the engine's heard level takes the carried snapshot", eng.contains("getPassageHeardLevel = { outgoing -> gainController.passageHeardLevelLinear(hvcVolumeRange, outgoing) },"))
        assertFalse("no second reading in the engine", eng.contains("newestSnapshot"))
        assertFalse("the queue's newestSnapshot is deleted", GlidingSeam.flat(GlidingSeam.source("engine/session/PassageEdgeQueue.kt")).contains("fun newestSnapshot"))
    }
}

/**
 * The one place this file binds to the cure's production signatures, and the transcription of the rite TA3 declares.
 */
internal object CutSeam {

    /** The rite's retention call, verbatim. */
    const val RETAIN_CALL = "passageEdges.takeAtOrBehind("

    /** The resolver's answer after the retention: the first entry beyond the cut (`heldSnapshot()`: the front entry's, while pending), else [displayed]. */
    fun snapshotBeyond(q: PassageEdgeQueue, displayed: DisplayedNormalization): DisplayedNormalization = q.heldSnapshot() ?: displayed

    /** A's heard level for the skip's callback, as the engine's getter reads it: the controller's read with the snapshot the rite carried (`outgoingSnapshot`). */
    fun skipHeardLevel(gc: GainController, carried: DisplayedNormalization): Float = gc.passageHeardLevelLinear(R0, carried)

    class Out(val edgeCapBytes: Long, val flushed: Boolean, val snapshot: DisplayedNormalization, val kept: List<PassageEdge>)

    /**
     * The rite's HARDWARE half, transcribed from `performT14Rite` and `disposePassage` as built: cut = framesEmitted - (fill - guard) / bpf; the entries at or behind it are taken; the cap reads the first
     * moved held entry that remains; the outgoing snapshot is the resolver's answer, else displayed; the disposal clears, re-appends each kept entry as E - cut at emitted 0 with the truncated ring's depth
     * (source depth: the guard + in-flight), then the hand-over (`Long.MAX_VALUE`, the snapshot) at emitted 0.
     */
    fun rite(
        q: PassageEdgeQueue, gc: GainController, framesEmitted: Long, fill: Int, guard: Int, depth: Int,
        settleFirst: Boolean = true, onPop: (PassageEdge) -> Unit = {},
    ): Out {
        val bpf = FB
        // Cure round 2: the queue is settled immediately before the take, as the pacing loop's `settlePassageEdges()` does, so an edge the deployed position has crossed pops (and fires its step) first.
        if (settleFirst) q.settle(framesEmitted, depth, bpf, onPop)
        val cut = framesEmitted - (fill - guard).toLong() / bpf
        val kept = q.takeAtOrBehind(cut, framesEmitted, depth, bpf)
        val cap = q.firstMovedHeldEdgeFrames()?.let { edge ->
            ((edge - framesEmitted) * bpf + (fill - guard)).coerceIn(0L, Int.MAX_VALUE.toLong())
        } ?: Long.MAX_VALUE
        val flushed = cap <= 0L
        val snap = snapshotBeyond(q, gc.displayedNormalization)
        q.clear()
        if (!flushed) {
            for (k in kept) q.append(PassageEdge(k.edgeFrames - cut, k.snapshot, k.moved), 0L, guard, bpf)
            q.append(PassageEdge(Long.MAX_VALUE, snap), 0L, guard, bpf)
        }
        return Out(cap, flushed, snap, kept)
    }
}
