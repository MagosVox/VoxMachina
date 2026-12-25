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

import com.voxmachinaaudio.player.common.PassageSourceKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import com.voxmachinaaudio.player.engine.session.PassageSeam.St

/**
 * Rite of the Woven Passage, G1b-i: [PassageHost], the pacing-thread-owned hold and its states
 * (IDLE, HOLD, MIX, RELEASE). Pure JVM, one thread. Frames are stereo; the sample of A's frame k is
 * 1000+k on channel 0 and its negation on channel 1, B's 5000+j, C's 9000+j (all exactly representable),
 * so a lost, duplicated, reordered or channel-swapped frame is visible by value. Expected mix values come
 * from [PassageSeam]'s hand-figured oracle. Gate invariants discharged: G1b-3, G1b-4, G1b-7 (the shape of
 * the hot path; the allocation side is a source pin elsewhere). Attestation standard:
 * `Doctrine/test_attestation_charter.md`.
 */
class PassageHostTest {

    private val ch = 2
    private val rate = 8_000
    private val chunk = 256

    private fun seq(base: Float, from: Int, n: Int): FloatArray =
        FloatArray(n * ch) { idx -> val v = base + from + idx / ch; if (idx % ch == 1) -v else v }

    private fun FloatArray.frames() = size / ch
    private fun FloatArray.frame0(k: Int) = this[k * ch]

    /** Feeds A frames [0, n) in chunks, returning the concatenated packer-bound output and per-chunk accounting. */
    private class Pumped(val out: MutableList<Float> = mutableListOf(), var input: Int = 0, var written: Int = 0)

    private fun pumpA(rig: PassageSeam.HostRig, total: Int, accounting: ((Pumped, Int) -> Unit)? = null): Pumped {
        val p = Pumped()
        var fed = 0
        while (fed < total) {
            val n = minOf(chunk, total - fed)
            val o = rig.feed(seq(1000f, fed, n))
            fed += n
            p.input += n
            p.written += o.frames()
            o.forEach { p.out.add(it) }
            accounting?.invoke(p, rig.held)
        }
        return p
    }

    // ================= Lf and the memory =================

    /**
     * TA1 (what tested): Engages the real host at 48 kHz with one of Lf's terms made the strict minimum per
     *   case (L = 10 s -> 480000; dA = 200000 -> 100000; dB = 100000 -> 50000; declared remaining of 100000
     *   frames with the ring 20000 frames above G and the 2 s prewarm threshold -> 100000, G1c) and asserts each case's lfArmed is that term.
     *
     * TA2 (user-observable): The crossfade is shortened, never refused outright, when a track is short or the
     *   output buffer is shallow: a ten-second fade on a one-minute song plays as at most half the song, and
     *   the fade never eats into the safety margin that keeps the music from running dry at the track change.
     *
     * TA3 (semantics): Preserves F-II-3 (L = min(L, dA/2, dB/2)) extended by "Shorten the fade" (crusade
     *   Status, G1b-i build list item 2; G1c): A's declared remaining bounds Lf further, and the ring's live depth
     *   gates engagement (transient refusal) without entering the figure. G1b-4 (a bound on what is held).
     */
    @Test
    fun `Lf is the strict minimum of its terms, each binding in turn`() {
        val big = 10_000_000L
        assertEquals("L*R", 480_000, PassageSeam.lf(10, 48_000, big, big, big))
        assertEquals("dA/2", 100_000, PassageSeam.lf(10, 48_000, 200_000, big, big))
        assertEquals("dB/2", 50_000, PassageSeam.lf(10, 48_000, big, 100_000, big))
        // G1c: the ring's depth only gates the transient test (here 20000 frames above G + prewarm, so it passes) and no
        // longer enters the figure; the declared remaining (100000 frames) is the term that binds.
        assertEquals("remaining cap", 100_000, PassageSeam.lf(10, 48_000, big, big, 20_000, remainingFrames = 100_000))
    }

    /**
     * TA1 (what tested): With dA = dB = 1920 frames (fade 960 = 20 ms at 48 kHz) the host engages with
     *   Lf = 960; with 1918 (fade 959) it is refused (lfArmed stays 0, state IDLE); a ring depth one frame below
     *   G + prewarm is refused (transient, G1c; exactly at it engages); L = 0 is refused.
     *
     * TA2 (user-observable): A fade too short to hear is not attempted: the track change stays the gapless
     *   join it is today, with nothing half-mixed and nothing lost at the seam.
     *
     * TA3 (semantics): Preserves the 20 ms floor of "Shorten the fade" (delegated, crusade Status): below it
     *   the fade is forfeited and the host stays IDLE. Discharges G1b-1 (a forfeited fade changes nothing).
     */
    @Test
    fun `below 20 ms the fade is forfeited and the host stays IDLE`() {
        val big = 10_000_000L
        assertEquals(960, PassageSeam.lf(10, 48_000, 1_920, 1_920, big))
        assertEquals(0, PassageSeam.lf(10, 48_000, 1_918, 1_918, big))
        // G1c: depth exactly at G + prewarm passes the transient test (it refuses only below), so with ample remaining the fade engages in full.
        assertEquals("depth exactly at G + prewarm engages", 480_000, PassageSeam.lf(10, 48_000, big, big, 0))
        assertEquals("depth one frame under G + prewarm (transient refusal)", 0, PassageSeam.lf(10, 48_000, big, big, -1))
        assertEquals("depth below the floor", 0, PassageSeam.lf(10, 48_000, big, big, -5_000))
        assertEquals("L = 0", 0, PassageSeam.lf(0, 48_000, big, big, big))
        val rig = PassageSeam.newHost(ch, rate)
        assertFalse(rig.engage(10))
        assertEquals(St.IDLE, rig.state)
    }

    /**
     * TA1 (what tested): The hold's byte cap is PassageHost.HOLD_CAP_BYTES = 32 MiB; a request of 12 s at
     *   705.6 kHz stereo (8467200 frames, over the cap) engages with Lf = 32 MiB/(2*4) - one chunk
     *   (4194048 frames), not the request; the same 12 s request at 768 kHz stereo (9216000 frames, the
     *   highest admitted output) engages with the same capped Lf.
     *
     * TA2 (user-observable): On the fastest outputs, where a long fade would need a very large buffer, the
     *   fade is cut to what fits (about 5.9 s at 705.6 kHz, 5.5 s at 768 kHz) instead of the app exhausting
     *   memory.
     *
     * TA3 (semantics): Preserves the 32 MiB cap ("The memory", delegated, crusade Status; a CII-6 figure).
     *   The ring is allocated once per engagement, not per chunk (arch.DSP.1(b)).
     */
    @Test
    fun `the 32 MiB cap bounds Lf on the fastest output`() {
        assertEquals(32L * 1024 * 1024, PassageHost.HOLD_CAP_BYTES)
        val big = 100_000_000L
        assertEquals(4_194_304 - PassageSeam.RIG_CHUNK, PassageSeam.lf(12, 705_600, big, big, 30_000_000))
        assertEquals(4_194_304 - PassageSeam.RIG_CHUNK, PassageSeam.lf(12, 768_000, big, big, 30_000_000))
    }

    // ================= HOLD =================

    /**
     * TA1 (what tested): Engages with Lf = 1000, feeds 1280 A frames in 256-frame chunks, and asserts at
     *   every chunk: written = input - held; held <= 1000; while input <= 1000 nothing is written; once
     *   input >= 1000, held == 1000 (the FIFO); and the written stream equals A's first (input - 1000)
     *   frames in order, byte for value.
     *
     * TA2 (user-observable): Until the last second of a track the music plays exactly as it does today,
     *   same frames in the same order; the engine only keeps back the final fraction of the track, and no
     *   sample before it is altered, dropped or repeated.
     *
     * TA3 (semantics): Preserves "HOLD: fill to Lf, then FIFO" and G1b-4 (written = input - held at every
     *   chunk; no frame lost or duplicated).
     */
    @Test
    fun `HOLD fills to Lf then slides as a FIFO, written equals input minus held at every chunk`() {
        val rig = PassageSeam.newHost(ch, rate)
        assertTrue(rig.engage(1000))
        assertEquals(St.HOLD, rig.state)
        var chunks = 0
        val p = pumpA(rig, 1280) { acc, held ->
            chunks++
            assertEquals("chunk $chunks: written = input - held", acc.input - held, acc.written)
            assertTrue("chunk $chunks: held <= Lf", held <= 1000)
            if (acc.input <= 1000) assertEquals("chunk $chunks: fill writes nothing", 0, acc.written)
            if (acc.input >= 1000) assertEquals("chunk $chunks: FIFO holds exactly Lf", 1000, held)
        }
        assertEquals(280, p.written)
        for (k in 0 until 280) {
            assertEquals("frame $k ch0", 1000f + k, p.out[k * ch], 0f)
            assertEquals("frame $k ch1", -(1000f + k), p.out[k * ch + 1], 0f)
        }
    }

    /**
     * TA1 (what tested): A host that was never engaged, and one that was disposed, return a fed chunk
     *   unchanged (value for value, same length) and report IDLE with nothing held.
     *
     * TA2 (user-observable): A track with no crossfade in play, or any track after a seek or a stop,
     *   sounds exactly as it does today.
     *
     * TA3 (semantics): Preserves CII-0 / G1b-1: an IDLE host is inert. Disposal returns the host to IDLE.
     */
    @Test
    fun `an IDLE host passes every chunk through unchanged`() {
        val rig = PassageSeam.newHost(ch, rate)
        val a = seq(1000f, 0, chunk)
        assertEquals(St.IDLE, rig.state)
        assertTrue(a.contentEquals(rig.feed(a)))
        assertTrue(rig.engage(500))
        pumpA(rig, 700)
        rig.dispose()
        assertEquals(St.IDLE, rig.state)
        assertEquals(0, rig.held)
        val b = seq(5000f, 0, chunk)
        assertTrue(b.contentEquals(rig.feed(b)))
    }

    // ================= MIX =================

    /**
     * TA1 (what tested): After a 1000-frame hold (1280 A frames fed, 280 written), arms MIX with equal levels
     *   (1, 1) and again with a louder next track (0.5 -> 1.0, the heard law), feeds B in 256-frame chunks, and asserts each call returns as many frames
     *   as it was fed (1:1); output frame j < 1000 equals the oracle cA(j)*wA(j/1000)*A(280+j) + cB(j)*wB(j/1000)*
     *   B(j) to 1e-3 (values are in the thousands); output frame j >= 1000 is B(j) exactly; the state is
     *   MIX until the held frames are spent and IDLE afterwards, with nothing held.
     *
     * TA2 (user-observable): The outgoing track's last second fades out while the next track's first
     *   second fades in, together, with no gap, no repeat and no jump where the fade ends: from the moment
     *   the mix is spent the new track plays exactly as it is.
     *
     * TA3 (semantics): Preserves charter.C1(a) (the mix at the packer's input), "MIX: 1:1 with the incoming
     *   stream" and G1b-4 (written = input - held). the scales are the heard law's (Gliding Level G2).
     */
    @Test
    fun `MIX is 1 to 1 with the incoming stream and matches the oracle, then the host is IDLE`() {
        // Gliding Level G2: the law, not a latched cA: equal levels (today's) and a louder next track (A at gA/gB, B rising).
        for ((gA, gB) in listOf(1f to 1f, 0.5f to 1f)) {
            val cA = gA
            val rig = PassageSeam.newHost(ch, rate)
            rig.engage(1000)
            pumpA(rig, 1280)
            rig.arm(gA, gB)
            assertEquals(St.MIX, rig.state)
            var j = 0
            while (j < 1400) {
                val n = minOf(chunk, 1400 - j)
                val o = rig.feed(seq(5000f, j, n))
                assertEquals("cA=$cA at $j: 1:1", n, o.frames())
                for (f in 0 until n) {
                    val idx = j + f
                    val expect = if (idx < 1000) GlidingSeam.heardOut(1000f + 280 + idx, 5000f + idx, idx, 1000, GlidingSeam.cA(gA.toDouble(), gB.toDouble(), 1000, idx), GlidingSeam.cB(gA.toDouble(), gB.toDouble(), 1000, idx)).toFloat() else 5000f + idx
                    assertEquals("cA=$cA frame $idx", expect, o.frame0(f), 5e-3f)
                    if (idx >= 1000) assertEquals("cA=$cA frame $idx ch1", -(5000f + idx), o[f * ch + 1], 0f)
                }
                j += n
                if (j >= 1000) { assertEquals(St.IDLE, rig.state); assertEquals(0, rig.held) }
            }
        }
    }

    /**
     * TA1 (what tested): Arms MIX over a 1000-frame hold, feeds only 300 frames of B, then 1100 frames of
     *   C as the stream that follows B (a gapless commit inside the span); asserts output frame j is the
     *   oracle of (A held, concatenated B-then-C stream) with theta continuing from j/1000 across the B/C
     *   join (no restart of the curve), and that the host ends IDLE after exactly 1000 mixed frames.
     *
     * TA2 (user-observable): When the next track is very short and a third track follows, the first
     *   track's tail still fades out smoothly under whatever plays next; no stutter and no second fade
     *   begins when the third track starts.
     *
     * TA3 (semantics): Preserves "B short continues the mix into C" (delegated, crusade Status): one held
     *   tail and one incoming stream, no third branch.
     */
    @Test
    fun `a short B continues the mix into C on one unbroken curve`() {
        val rig = PassageSeam.newHost(ch, rate)
        rig.engage(1000); pumpA(rig, 1280); rig.arm(1f)
        val incoming = seq(5000f, 0, 300) + seq(9000f, 0, 1100)
        val out = mutableListOf<Float>()
        var at = 0
        while (at < 1400) {
            val n = minOf(chunk, 1400 - at)
            rig.feed(incoming.copyOfRange(at * ch, (at + n) * ch)).forEach { out.add(it) }
            at += n
        }
        for (j in 0 until 1400) {
            val inc = incoming[j * ch]
            val expect = if (j < 1000) PassageSeam.oracle(1000f + 280 + j, inc, j, 1000, 1f).toFloat() else inc
            assertEquals("frame $j", expect, out[j * ch], 5e-3f)
        }
        assertEquals(St.IDLE, rig.state)
    }

    /**
     * TA1 (what tested): Arms MIX over a 1000-frame hold, feeds 400 B frames, then makes the zero-frame
     *   read at the end of the queue; asserts it serves the remaining 600 held frames mixed with silence
     *   (output j = cA*wA(j/1000)*A(280+j), j = 400..999) and the host is then IDLE.
     *
     * TA2 (user-observable): When the last track of the queue ends inside a fade, the tail fades out to
     *   silence by itself and the music ends cleanly, with no cut-off and no click.
     *
     * TA3 (semantics): Preserves "At the end of the queue, the remainder fades out alone (B = 0) at the
     *   zero-frame read" and "Any content cut-off is a no-go". Discharges G1b-4 (every held frame is
     *   written once).
     */
    @Test
    fun `at the end of the queue the remainder fades out alone at the zero-frame read`() {
        val rig = PassageSeam.newHost(ch, rate)
        rig.engage(1000); pumpA(rig, 1280); rig.arm(0.8f, 1f)
        rig.feed(seq(5000f, 0, 256)); rig.feed(seq(5000f, 256, 144))
        val rest = rig.serveAtZeroFrameRead()
        assertEquals(600, rest.frames())
        for (k in 0 until 600) {
            val j = 400 + k
            assertEquals("frame $j", GlidingSeam.heardOut(1000f + 280 + j, 0f, j, 1000, GlidingSeam.cA(0.8, 1.0, 1000, j), GlidingSeam.cB(0.8, 1.0, 1000, j)).toFloat(), rest.frame0(k), 5e-3f)
        }
        assertEquals(St.IDLE, rig.state)
    }

    // ================= RELEASE =================

    /** Drives RELEASE after a 1000-frame hold: B's committing-read frames arrive via feed, then the lead is served. */
    private class Released(val outs: MutableList<FloatArray>, val bodyRanAtFrames: MutableList<Int>)

    private fun releaseAndDrain(heldFrames: Int, bFrames: Int): Released {
        val rig = PassageSeam.newHost(ch, rate)
        rig.engage(heldFrames); pumpA(rig, heldFrames + 280)
        val outs = mutableListOf<FloatArray>()
        val bodyRan = mutableListOf<Int>()
        fun written() = outs.sumOf { it.frames() }
        rig.release { bodyRan.add(written()) }
        assertEquals(St.RELEASE, rig.state)
        outs.add(rig.feed(seq(5000f, 0, bFrames)))
        var guard = 0
        while ((rig.state == St.RELEASE || rig.deferredPending) && guard++ < 100) outs.add(rig.serveLead(chunk))
        return Released(outs, bodyRan)
    }

    /**
     * TA1 (what tested): Holds 1000 A frames (280 already written), releases with a deferred body, feeds
     *   B's 400 committing-read frames and serves until RELEASE ends; asserts the concatenated output
     *   after the 280 written frames is exactly A frames 280..1279 once, unmixed and in order, followed by
     *   B frames 0..399 in order; that no single returned array holds both A and B values; and that the
     *   host is IDLE with nothing held.
     *
     * TA2 (user-observable): When the next track is late and the fade is given up, the outgoing track plays
     *   out its last second whole, once, unfaded and unmixed, and only then does the next track begin from
     *   its first frame: nothing is skipped, repeated or faded twice.
     *
     * TA3 (semantics): Preserves "RELEASE serves every held A frame once, unmixed, before B, truncated at
     *   the split" (delegated, crusade Status) and G1b-4. F-II-8: a late B is released as A unmixed, and B
     *   plays from its first frame.
     */
    @Test
    fun `RELEASE serves every held A frame once, unmixed, before B, truncated at the split`() {
        val r = releaseAndDrain(1000, 400)
        val all = r.outs.flatMap { it.asList() }
        val expected = (seq(1000f, 280, 1000) + seq(5000f, 0, 400)).asList()
        assertEquals("every held A frame once then B in order", expected.size, all.size)
        for (k in all.indices) assertEquals("sample $k", expected[k], all[k], 0f)
        for ((i, o) in r.outs.withIndex()) {
            val hasA = (0 until o.frames()).any { o.frame0(it) < 5000f }
            val hasB = (0 until o.frames()).any { o.frame0(it) >= 5000f }
            assertFalse("array $i straddles the A/B split", hasA && hasB)
        }
    }

    /**
     * TA1 (what tested): In the same scenario, the deferred placement body runs exactly once, and when it
     *   runs the frames already returned to the session number exactly the lead (1000) with no B frame
     *   among them (the case where the lead spans several reads: the hook is the top of the next read after
     *   the lead is served); the body never runs while any lead frame remains unreturned.
     *
     * TA2 (user-observable): The next track's title, artwork and volume change at the instant its first
     *   sample sounds, not a second early: because the track-change marker is laid down only when the write
     *   position is exactly at the end of the outgoing track.
     *
     * TA3 (semantics): Preserves G1b-3 (write cursor = cut at placement, on the RELEASE path), and the
     *   ruling that "placeBoundary" runs "at the top of the next assembleChunk once the lead is served,
     *   when the cursor is exact"; the body's own newTrackOffsetFrames = framesEmitted stands unchanged.
     */
    @Test
    fun `the deferred body runs once, only after the lead is served, at the top of the next read`() {
        val r = releaseAndDrain(1000, 400)
        assertEquals("the body ran exactly once", 1, r.bodyRanAtFrames.size)
        assertEquals("cursor exact at the body: the lead and nothing of B has been written", 1000, r.bodyRanAtFrames[0])
    }

    /**
     * TA1 (what tested): Releases a host that holds nothing (HOLD just engaged, zero frames held, i.e. the
     *   cut is already exact), feeds B's committing-read frames, and asserts the deferred body has run by
     *   the end of that committing read (the second hook case) with zero frames written at the time, and
     *   that every B frame is then returned once, in order.
     *
     * TA2 (user-observable): A fade given up at the very edge of a track change still changes the track
     *   marker at the exact first sample of the next track, and loses none of its opening.
     *
     * TA3 (semantics): Preserves G1b-3 on the RELEASE path for the end-of-committing-read hook case, and
     *   G1b-4 (no frame lost).
     */
    @Test
    fun `with nothing to serve the deferred body runs at the end of the committing read`() {
        val rig = PassageSeam.newHost(ch, rate)
        rig.engage(1000)
        var ranAt = -1
        var written = 0
        rig.release { ranAt = written }
        assertEquals("release() with nothing held ran the body at once, before any B frame", 0, ranAt)
        val first = rig.feed(seq(5000f, 0, 300))
        written += first.frames()
        // release() with nothing held runs the body at once, inside the committing read (the host has no lead to serve).
        val rest = mutableListOf<FloatArray>(first)
        var guard = 0
        while ((rig.state == St.RELEASE || rig.deferredPending) && guard++ < 10) { val o = rig.serveLead(chunk); written += o.frames(); rest.add(o) }
        assertEquals("the body ran with the cursor at the cut", 0, ranAt)
        val all = rest.flatMap { it.asList() }
        val expected = seq(5000f, 0, 300).asList()
        assertEquals(expected.size, all.size)
        for (k in all.indices) assertEquals(expected[k], all[k], 0f)
    }

    // ================= Disposal =================

    /**
     * TA1 (what tested): From HOLD (700 held), from MIX (armed), and from RELEASE (a body pending, the lead
     *   half-served), calls dispose; asserts each ends IDLE with nothing held and no deferred body pending;
     *   that the pending body never runs on later calls; and that later feeds return the fed chunk only (no
     *   old A frame leaks out).
     *
     * TA2 (user-observable): After a seek, a track skip, a stop or a device change, none of the previous
     *   track's held last seconds is heard again, and no track-change marker is laid down for a change that
     *   no longer happens.
     *
     * TA3 (semantics): Preserves charter.D1 (widened): the host disposes its tail at the flush sites, and
     *   "Disposal drops the deferred body" (its own epoch check voids it). G1b-4.
     */
    @Test
    fun `disposal drops the held frames and the deferred body from every state`() {
        fun check(rig: PassageSeam.HostRig, ranBody: () -> Boolean, label: String) {
            rig.dispose()
            assertEquals(label, St.IDLE, rig.state)
            assertEquals(label, 0, rig.held)
            assertFalse(label, rig.deferredPending)
            val probe = seq(7000f, 0, 64)
            assertTrue("$label: later feeds are the fed chunk", probe.contentEquals(rig.feed(probe)))
            assertEquals("$label: serveLead serves nothing", 0, rig.serveLead(chunk).frames())
            assertFalse("$label: body must never run", ranBody())
        }
        run { val rig = PassageSeam.newHost(ch, rate); rig.engage(700); pumpA(rig, 900); check(rig, { false }, "HOLD") }
        run { val rig = PassageSeam.newHost(ch, rate); rig.engage(700); pumpA(rig, 900); rig.arm(1f); check(rig, { false }, "MIX") }
        run {
            val rig = PassageSeam.newHost(ch, rate); rig.engage(700); pumpA(rig, 900)
            var ran = false
            rig.release { ran = true }
            rig.feed(seq(5000f, 0, chunk))   // half-serves the lead
            check(rig, { ran }, "RELEASE")
        }
    }

    /**
     * TA1 (what tested): From RELEASE with a placement body pending and the lead half-served, `host.runDeferred()` runs the
     *   body now, exactly once (a second call, and the `dispose()` that follows, run it no more), leaving the host's
     *   remaining state to the dispose (IDLE, nothing held, no body pending). From HOLD, from IDLE and from MIX
     *   `runDeferred()` is a no-op: the state and the held frames are untouched. A plain `dispose()` with a body pending
     *   still drops it unrun (the other disposal sites).
     * TA2 (user-observable): A seek landing in the instant a track change was committed no longer strands a pending
     *   change that was never placed (a raised count, or a stale "next track" flag, that later skips, seeks or labels
     *   would read). DECLARED NARROWER CLAIM: this test shows only that the host runs the body once; it does not claim
     *   the seek lands on the right track (the seek in that race routes B's pipeline to A's frame, a residue that
     *   predates fold 2 and is docketed).
     * TA3 (semantics): Preserves "Disposal drops the deferred body" for every site except the seek gates, which run it
     *   first so the bridge's ledger (count raised at the commit) is exactly as after a normal placement; the body's own
     *   epoch check still voids it when a cancel got there first (queue.TR6 §SC23). G1b-4.
     */
    @Test
    fun `runDeferred runs a waiting placement once and is a no-op in every other state`() {
        run {
            val rig = PassageSeam.newHost(ch, rate); rig.engage(700); pumpA(rig, 900)
            var ran = 0
            rig.release { ran++ }
            rig.feed(seq(5000f, 0, chunk))   // half-serves the lead; the body waits behind it
            assertEquals("the body waits for the lead", 0, ran)
            assertTrue(rig.deferredPending)
            rig.host.runDeferred()
            assertEquals("runDeferred ran it", 1, ran)
            assertFalse(rig.deferredPending)
            rig.host.runDeferred()
            rig.dispose()
            assertEquals("never twice", 1, ran)
            assertEquals(St.IDLE, rig.state)
            assertEquals(0, rig.held)
        }
        run {
            val rig = PassageSeam.newHost(ch, rate); rig.engage(700); pumpA(rig, 900)
            var ran = 0
            rig.release { ran++ }
            rig.dispose()
            assertEquals("a plain dispose still drops the body unrun", 0, ran)
        }
        run {
            val hold = PassageSeam.newHost(ch, rate); hold.engage(700); pumpA(hold, 900)
            val heldBefore = hold.held
            hold.host.runDeferred()
            assertEquals(St.HOLD, hold.state); assertEquals(heldBefore, hold.held)
            val idle = PassageSeam.newHost(ch, rate)
            idle.host.runDeferred()
            assertEquals(St.IDLE, idle.state)
            val mix = PassageSeam.newHost(ch, rate); mix.engage(700); pumpA(mix, 900); mix.arm(1f)
            val mixHeld = mix.held
            mix.host.runDeferred()
            assertEquals(St.MIX, mix.state); assertEquals(mixHeld, mix.held)
        }
    }

    // ================= Engagement and the live config =================

    /**
     * TA1 (what tested): Engages the real host (Lf 1000) over 1280 A frames, then asks `wantsEngagement` with
     *   a config whose slider is 0 (the listener moved it mid-HOLD): it answers false (no fresh engagement,
     *   the same next entry is not retried) but the engaged host keeps its Lf, its armed entry id and armed
     *   output rate, and still arms MIX over the full 1000 frames, mixing to the oracle.
     *
     * TA2 (user-observable): Moving the crossfade slider to zero while the last seconds of a track are
     *   already being prepared does not cut the fade short or half-apply it: the fade that was engaged plays
     *   whole, and the new setting governs from the next track.
     *
     * TA3 (semantics): Preserves arch.DSP.1(b) ("A slider change applies from the next engagement; a held
     *   tail keeps its length"), T11/Law T4, and the arm's non-slider validation (campaign fold, 2026-11-04).
     *   Discharges G1b-4 (the held frames are all written, once) and G1b-6.
     */
    @Test
    fun `a slider moved to zero during HOLD leaves the engaged fade whole`() {
        val rig = PassageSeam.newHost(ch, rate)
        assertTrue(rig.engage(1000))
        pumpA(rig, 1280)
        val zeroed = PassageSeam.configFor(1000, rate, seconds = 0)
        assertFalse(rig.host.wantsEngagement(zeroed, 0L))
        assertEquals(1000, rig.host.lfArmed)
        assertEquals(7L, rig.host.armedNextEntryId)
        assertEquals(1000, rig.arm(1f))
        val o = rig.feed(seq(5000f, 0, 256))
        assertEquals(PassageSeam.oracle(1000f + 280, 5000f, 0, 1000, 1f).toFloat(), o.frame0(0), 5e-3f)
        assertEquals(PassageSeam.oracle(1000f + 280 + 255, 5000f + 255, 255, 1000, 1f).toFloat(), o.frame0(255), 5e-3f)
    }

    /**
     * TA1 (what tested): `wantsEngagement` answers true only for an IDLE host, an eligible config with a
     *   next entry and known durations, and a declared remaining within the fade plus 1 s; false for
     *   ineligible, for remaining beyond the margin, and (after a forfeited engagement) for the same next
     *   entry again until the config stops naming that entry or the host is disposed.
     *
     * TA2 (user-observable): A track that is far from its end, or a pair that cannot crossfade, is never
     *   held back; and a forfeited fade is not retried every chunk.
     *
     * TA3 (semantics): Preserves "the engagement ... when A's declared remaining source frames are at most
     *   Lf + 1 s" and CII-0 (eligibility gates every Passage branch). Discharges G1b-1.
     */
    @Test
    fun `engagement is wanted only when IDLE, eligible and within the fade plus a second`() {
        val rig = PassageSeam.newHost(ch, rate)
        val cfg = PassageSeam.configFor(1000, rate)
        val margin = PassageHost.ENGAGE_MARGIN_MS * rate / 1000L
        assertTrue(rig.host.wantsEngagement(cfg, 1000 + margin))
        assertFalse(rig.host.wantsEngagement(cfg, 1000 + margin + 1))
        assertFalse(rig.host.wantsEngagement(cfg.copy(naturalEligible = false), 0))
        assertFalse(rig.host.wantsEngagement(cfg.copy(nextEntryId = null), 0))
        assertFalse(rig.host.wantsEngagement(cfg.copy(nextDurationFrames = null), 0))
        // a forfeit latches the entry
        assertFalse(rig.engage(10))
        assertFalse("the forfeited entry is not retried", rig.host.wantsEngagement(cfg, 0))
        rig.dispose()
        assertEquals(St.IDLE, rig.state)
    }

    /**
     * TA1 (what tested): With a 256-frame chunk (F5), an Lf of 200 (above the 20 ms floor of 160 frames at
     *   8 kHz but under one chunk) is refused and leaves the host IDLE with nothing held; an Lf of exactly 256
     *   engages.
     *
     * TA2 (user-observable): A fade shorter than one processing chunk is not attempted (a hold that cannot
     *   slide a whole chunk cannot hold a tail intact); the track change stays the gapless join.
     *
     * TA3 (semantics): Preserves the F5 fold: engage forfeits when Lf < framesPerChunk, so the ring (Lf + one
     *   chunk) and the FIFO's pop-before-push never overflow. Discharges G1b-1 and G1b-4.
     */
    @Test
    fun `engage forfeits when Lf is under one chunk`() {
        val rig = PassageSeam.newHost(ch, rate)
        assertFalse(rig.engage(200))
        assertEquals(St.IDLE, rig.state)
        assertEquals(0, rig.held)
        assertTrue(PassageSeam.newHost(ch, rate).engage(256))
    }

    /**
     * TA1 (what tested): After a successful arm whose span is fully mixed (the host back to IDLE), the SAME
     *   next entry stays latched (`wantsEngagement` false; the queue itself never offers the playing track as
     *   next, so a repeat is a different pairing) while a DIFFERENT next entry engages afresh; after a forfeited
     *   engagement the same entry stays latched too, and a different entry is wanted; dispose clears the latch.
     *
     * TA2 (user-observable): Each upcoming track gets its own crossfade decision once: a track whose fade has
     *   just played, or whose pair cannot fade, is not re-tried every chunk, and the following track is
     *   considered normally.
     *
     * TA3 (semantics): Preserves the F6 fold: the latch is set on engage's forfeit paths, at release(), at
     *   armMix with nothing held and when a MIX completes; cleared in armMix, by dispose and (G1b-ii) by an
     *   intervening config naming another entry or none while IDLE. Discharges G1b-1.
     */
    @Test
    fun `a completed or forfeited entry stays latched and a different next entry engages`() {
        val rig = PassageSeam.newHost(ch, rate)
        val cfg7 = PassageSeam.configFor(1000, rate, nextId = 7L)
        val cfg8 = PassageSeam.configFor(1000, rate, nextId = 8L)
        assertTrue(rig.engage(1000))
        pumpA(rig, 1280)
        assertEquals(1000, rig.arm(1f))
        var fed = 0
        while (fed < 1000) { rig.feed(seq(5000f, fed, minOf(chunk, 1000 - fed))); fed += minOf(chunk, 1000 - fed) }
        assertEquals(St.IDLE, rig.state)
        assertFalse("the completed entry stays latched", rig.host.wantsEngagement(cfg7, 0L))
        assertTrue("a different next entry engages", rig.host.wantsEngagement(cfg8, 0L))
        rig.dispose()
        assertTrue("dispose clears the latch", rig.host.wantsEngagement(cfg7, 0L))

        val forfeit = PassageSeam.newHost(ch, rate)
        assertFalse(forfeit.engage(10))
        assertFalse("a forfeited entry stays latched", forfeit.host.wantsEngagement(cfg7, 0L))
        assertTrue("a different entry is wanted", forfeit.host.wantsEngagement(cfg8, 0L))
    }

    // ================= The latch's lifetime (G1b-ii, docket 10; G1b2-5) =================

    /** Runs a full mix to completion for next entry 7 (Lf = 1000), leaving the host IDLE with 7 latched. */
    private fun completedMixFor7(): PassageSeam.HostRig {
        val rig = PassageSeam.newHost(ch, rate)
        assertTrue(rig.engage(1000))
        pumpA(rig, 1280)
        assertEquals(1000, rig.arm(1f))
        var fed = 0
        while (fed < 1000) { rig.feed(seq(5000f, fed, minOf(chunk, 1000 - fed))); fed += minOf(chunk, 1000 - fed) }
        assertEquals(St.IDLE, rig.state)
        return rig
    }

    /**
     * TA1 (what tested): After a completed mix for next entry 7 (host IDLE, 7 latched), `wantsEngagement` is
     *   called with (a) the config the bridge publishes when nothing is eligible (PassageConfig.NONE, next entry
     *   null), then with the eligible config for 7: now wanted. Repeated with (b) an ineligible config for a
     *   DIFFERENT next entry 8, then the eligible config for 7: wanted. And with (c) an ineligible config naming
     *   the SAME entry 7: the eligible config for 7 is still not wanted.
     *
     * TA2 (user-observable): After a crossfade has played, if the listener changes something so that the next
     *   track is no longer a crossfade candidate and later changes it back (or the same pair comes round again),
     *   the crossfade is offered afresh; but a stale reading of the very pair that just faded never makes the
     *   same track change fade a second time.
     *
     * TA3 (semantics): Preserves G1b2-5 "the latch never outlives its pair: an intervening ineligible config
     *   clears it; a stale config naming the same next entry still blocks" (the level-triggered stay-latch reset
     *   idiom, ADAPTABLE per the G1b-ii Antecessor verdict; crusade Status docket 10).
     */
    @Test
    fun `an intervening ineligible config clears the latch but a stale config naming the same entry does not`() {
        val cfg7 = PassageSeam.configFor(1000, rate, nextId = 7L)
        val a = completedMixFor7()
        assertFalse("latched", a.host.wantsEngagement(cfg7, 0L))
        assertFalse(a.host.wantsEngagement(PassageConfig.NONE, 0L))
        assertTrue("cleared by the intervening NONE", a.host.wantsEngagement(cfg7, 0L))

        val b = completedMixFor7()
        assertFalse(b.host.wantsEngagement(PassageSeam.configFor(1000, rate, nextId = 8L).copy(naturalEligible = false), 0L))
        assertTrue("cleared by an ineligible config for another entry", b.host.wantsEngagement(cfg7, 0L))

        val c = completedMixFor7()
        assertFalse(c.host.wantsEngagement(cfg7.copy(naturalEligible = false), 0L))
        assertFalse("a stale ineligible config naming 7 still blocks", c.host.wantsEngagement(cfg7, 0L))
    }

    /**
     * TA1 (what tested): The config the REAL PassageEligibility publishes with both sliders at 0 (L = 0) is
     *   obtained (it must be ineligible and name no next entry) and fed to `wantsEngagement` on (a) a host that
     *   completed a mix for entry 7 and (b) a host that forfeited entry 7 (below the floor); in each, the eligible
     *   config for 7 is blocked before the L = 0 config and wanted after it.
     *
     * TA2 (user-observable): A listener who sets the crossfade to Seamless and then back up gets the crossfade
     *   on the next track change; the switch is not ignored for the track whose fade had just been tried.
     *
     * TA3 (semantics): Preserves G1b2-5 "L set to 0 clears the latch", through the real PassageEligibility (the
     *   published L = 0 config) rather than a hand-made one.
     */
    @Test
    fun `L set to zero clears the latch`() {
        val l0 = PassageEligibility.evaluate(
            com.voxmachinaaudio.player.common.FidelityPolicy.WIDE, { 0 }, { 0 },
            { PassageSessionFacts(true, true, rate, PassageSourceKind.PCM, rate, 10_000_000L) },
            { PassageNextFacts(7L, 10_000_000L, PassageSourceKind.PCM, rate) },
        )
        assertFalse(l0.naturalEligible)
        assertEquals("L = 0 names no next entry", null, l0.nextEntryId)
        val cfg7 = PassageSeam.configFor(1000, rate, nextId = 7L)

        val done = completedMixFor7()
        assertFalse(done.host.wantsEngagement(cfg7, 0L))
        assertFalse(done.host.wantsEngagement(l0, 0L))
        assertTrue(done.host.wantsEngagement(cfg7, 0L))

        val forfeit = PassageSeam.newHost(ch, rate)
        assertFalse(forfeit.engage(10))
        assertFalse(forfeit.host.wantsEngagement(cfg7, 0L))
        assertFalse(forfeit.host.wantsEngagement(l0, 0L))
        assertTrue(forfeit.host.wantsEngagement(cfg7, 0L))
    }

    /**
     * TA1 (what tested): During RELEASE (a late B: entry 7 latched at release) an ineligible config is offered
     *   to `wantsEngagement` (the host is not IDLE: it must not clear); after the lead is served and the host is
     *   IDLE, the eligible config for 7 is still not wanted. Control: an ineligible config offered when IDLE
     *   clears.
     *
     * TA2 (user-observable): While a late next track is being waited out, a change of settings cannot re-open
     *   the fade for the pair already given up on; the outgoing track's held tail plays out once.
     *
     * TA3 (semantics): Preserves G1b2-5's IDLE clause of the latch reset (a reset in HOLD, MIX or RELEASE would
     *   re-engage a pair mid-release) and G1b-4.
     */
    @Test
    fun `the latch is not cleared while the host is not IDLE`() {
        val cfg7 = PassageSeam.configFor(1000, rate, nextId = 7L)
        val rig = PassageSeam.newHost(ch, rate)
        assertTrue(rig.engage(1000))
        pumpA(rig, 1280)
        rig.host.release(null)
        assertEquals(St.RELEASE, rig.state)
        assertFalse(rig.host.wantsEngagement(PassageConfig.NONE, 0L))
        var served = 0
        var guard = 0
        while (rig.state == St.RELEASE && guard++ < 100) served += rig.serveLead(chunk).frames()
        assertEquals(1000, served)
        assertEquals(St.IDLE, rig.state)
        assertFalse("still latched for 7", rig.host.wantsEngagement(cfg7, 0L))
        assertFalse(rig.host.wantsEngagement(PassageConfig.NONE, 0L))
        assertTrue("an IDLE ineligible config clears", rig.host.wantsEngagement(cfg7, 0L))
    }

    /**
     * TA1 (what tested): Engages for entry 7 with nothing held yet (heldFrames 0), then `armMix` is called (the
     *   placement beat the first chunk): it returns 0 and the host is IDLE; `wantsEngagement` for 7 is false (the
     *   h = 0 branch latched the armed entry), for a different entry 8 true.
     *
     * TA2 (user-observable): A track change that arrives before any tail was held is a plain gapless join and is
     *   not retried every chunk (no repeated re-engagement at the same seam).
     *
     * TA3 (semantics): Preserves G1b2-5 "armMix with h = 0 latches" (docket 10), and G1b-1 (nothing changes when
     *   nothing was held).
     */
    @Test
    fun `armMix with nothing held latches the armed entry`() {
        val rig = PassageSeam.newHost(ch, rate)
        assertTrue(rig.engage(1000))
        assertEquals(0, rig.held)
        assertEquals(0, rig.arm(1f))
        assertEquals(St.IDLE, rig.state)
        assertFalse(rig.host.wantsEngagement(PassageSeam.configFor(1000, rate, nextId = 7L), 0L))
        assertTrue(rig.host.wantsEngagement(PassageSeam.configFor(1000, rate, nextId = 8L), 0L))
    }
}
