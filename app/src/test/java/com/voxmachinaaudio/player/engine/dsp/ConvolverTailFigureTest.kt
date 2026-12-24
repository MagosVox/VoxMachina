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

package com.voxmachinaaudio.player.engine.dsp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Anchored Ceiling G2 (D1, AC-I4): the room convolver's end-of-stream tail FIGURE, block + live taps - 1, driven through the REAL engine
 * [ConvolverProcessor] over a FAKE native layer ([ConvolverNativeOps], the seam StageEdgeFsmTest already uses).
 *
 * DECLARED SEAM. The native convolver is replaced by [FirOps]: an honest direct-form FIR over the handle's own IR (sparse: only the IR's nonzero taps are
 * summed, so a 131,072-tap room costs two multiply-adds a frame). It is the MODEL of what the native engine does (y[n] = sum h[k] x[n-k], no latency of its
 * own), so the processor's own rebuffering (the real code: one block of pre-filled zeros) is the only latency under test. The expected figures below are derived by hand
 * from that model and never read from [ConvolverProcessor.tailFrames]; where the real native engine must agree, the device test (androidTest) says so.
 *
 * Hand derivation: the input's last frame is index L-1. An impulse there produces h[k] at conv index (L-1)+k; the processor delays the stream by one block B,
 * so the output holds h[k] at (L-1)+B+k. The last nonzero tap is k = T-1, so the last nonzero output sits B + T - 1 frames AFTER the last input frame: feeding exactly
 * B + T - 1 zeros emits it as the very last frame fed. B = 1024: T=1 -> 1,024; T=4,096 -> 5,119; T=131,072 -> 132,095.
 *
 * Attestation standard: Doctrine/test_attestation_charter.md.
 */
class ConvolverTailFigureTest {

    private val block = 1024

    /** A sparse direct-form FIR per handle (two nonzero taps: 1.0 at 0 and 0.5 at T-1; one tap when T == 1), per-channel history of T frames. */
    private class FirOps : ConvolverNativeOps {
        private class State(val taps: Int, val channels: Int) {
            val hist = Array(channels) { FloatArray(taps) }
            var pos = 0
            val nz: List<Pair<Int, Float>> = if (taps == 1) listOf(0 to 1f) else listOf(0 to 1f, (taps - 1) to 0.5f)
        }
        private val states = HashMap<Long, State>()
        private var counter = 0L
        override fun create(sampleRateHz: Int, channelCount: Int, blockSize: Int, irData: FloatArray, irTaps: Int, irChannels: Int): Long {
            val h = -1_000L - (++counter)
            states[h] = State(irTaps, channelCount)
            return h
        }
        override fun destroy(handle: Long) { states.remove(handle) }
        override fun process(handle: Long, buffer: FloatArray, frames: Int) {
            val s = states.getValue(handle)
            val ch = s.channels
            for (f in 0 until frames) {
                s.pos = (s.pos + 1) % s.taps
                for (c in 0 until ch) s.hist[c][s.pos] = buffer[f * ch + c]
                for (c in 0 until ch) {
                    var y = 0f
                    for ((k, v) in s.nz) y += v * s.hist[c][((s.pos - k) % s.taps + s.taps) % s.taps]
                    buffer[f * ch + c] = y
                }
            }
        }
        override fun reset(handle: Long) { states[handle]?.let { st -> st.hist.forEach { java.util.Arrays.fill(it, 0f) } } }
        override fun partitionCount(handle: Long) = 4
        override fun peakIrGainDb(handle: Long) = 0f
        override fun warmFromHistory(handle: Long, interleaved: FloatArray, frames: Int, maxUnits: Int) = 0
    }

    private fun ir(taps: Int): ConvolverIr =
        ConvolverIr(FloatArray(taps), taps, 1, 192000, 192000, 0f, "t$taps", null, FloatArray(taps))

    private fun processor(taps: Int, ops: ConvolverNativeOps = FirOps()) = ConvolverProcessor(192000, 2, block, ir(taps), ops)

    /** Feeds [frames] of stereo-identical signal in chunks of [chunk]; appends the LEFT output to [out]. */
    private fun feed(p: ConvolverProcessor, out: ArrayList<Float>, startFrame: Int, frames: Int, chunk: Int, signal: (Int) -> Float) {
        var done = 0
        while (done < frames) {
            val n = minOf(chunk, frames - done)
            val buf = FloatArray(n * 2) { signal(startFrame + done + it / 2) }
            p.process(buf, n)
            for (i in 0 until n) out.add(buf[2 * i])
            done += n
        }
    }

    private fun lastNonzero(out: List<Float>): Int = out.indexOfLast { it != 0f }

    /**
     * TA1 (what tested): the processor-level figure for a room of T taps at block 1,024 against hand-derived values: T=1 -> 1,024, T=4,096 -> 5,119, T=131,072 -> 132,095 (block + T - 1);
     *   AND the figure is the true last-nonzero distance: 2,048 input frames with a 0.25 impulse on the LAST input frame (index 2,047), then exactly the figure's worth of zeros: the last frame fed is the
     *   last nonzero output (0.125 = 0.25 x 0.5, or 0.25 for T=1), and 5,000 more zeros stay silent (nothing is owed past the figure).
     * TA2 (user-observable): a room that rings for nearly three seconds at 44.1 kHz (131,072 taps) plays out whole at the end of a track, and a short room adds only what it owes.
     * TA3 (semantics): AC-I4, campaign §3 "block + taps - 1" (Logis: outputCount is pre-filled with one block; the last nonzero output sits block + T - 1 after the last input frame). The expected values come from
     *   the hand arithmetic above and the FIR model, never from the getter.
     */
    @Test
    fun `the tail figure is block plus taps minus one and it is where the last nonzero output sits`() {
        for ((taps, expected) in listOf(1 to 1_024, 4_096 to 5_119, 131_072 to 132_095)) {
            val p = processor(taps)
            assertEquals("figure for $taps taps", expected, p.tailFrames)
            val last = 2_048
            val out = ArrayList<Float>()
            feed(p, out, 0, last, 441) { if (it == last - 1) 0.25f else 0f }
            assertEquals("the figure does not move as the stream plays ($taps taps)", expected, p.tailFrames)
            feed(p, out, last, expected, 1024) { 0f }
            assertEquals(last + expected, out.size)
            assertEquals("the last nonzero output is the last frame of the tail ($taps taps)", out.size - 1, lastNonzero(out))
            assertEquals(if (taps == 1) 0.25f else 0.125f, out.last(), 0f)
            val sizeAfterTail = out.size
            feed(p, out, last + expected, 5_000, 1024) { 0f }
            assertEquals("nothing is owed past the figure ($taps taps)", sizeAfterTail - 1, lastNonzero(out))
            p.destroy()
        }
    }

    /**
     * TA1 (what tested): the figure is 0 when the stage is dry or retired. After destroy() it is 0 (handle gone). A fade-out run to completion (beginFadeOut, then fed until isRetireDue) reads 0 with
     *   isRetireDue true, while the same room before the fade reads block + taps - 1 = 1,024 + 4,096 - 1 = 5,119 and, mid-fade (busy, not yet retire-due), still 5,119.
     * TA2 (user-observable): a room switched off (faded to dry) owes no ring-out at the end of a track.
     * TA3 (semantics): campaign §3 "It is 0 once the stage is dry or retired (isRetireDue)".
     */
    @Test
    fun `the figure is zero once destroyed or retire due`() {
        val p = processor(4_096)
        assertEquals(5_119, p.tailFrames)
        val out = ArrayList<Float>()
        feed(p, out, 0, 3_000, 441) { 1f }
        assertTrue(p.beginFadeOut())
        feed(p, out, 3_000, 200, 100) { 1f }
        assertFalse("mid-fade the room is still audible", p.isRetireDue)
        assertEquals(5_119, p.tailFrames)
        var fed = 3_200
        while (!p.isRetireDue && fed < 400_000) { feed(p, out, fed, 1_000, 500) { 1f }; fed += 1_000 }
        assertTrue("the fade ran to dry", p.isRetireDue)
        assertEquals(0, p.tailFrames)
        val q = processor(4_096)
        q.destroy()
        assertEquals(0, q.tailFrames)
    }

    /**
     * TA1 (what tested): the figure follows the form that is PLAYING, and during a flip window the larger of the two rooms. (a) GROW: a 64-tap room plays; a 4,096-tap IR is committed (commitFlip);
     *   committedIrFacts already reads 4,096 but the playing room is 64: while the flip warms and catches up the figure is 1,024 + 64 - 1 = 1,087; during the window (busy, the crossfade running) it is
     *   max(64, 4,096) -> 5,119; after the window it is 5,119. Every observed value is one of {1,087, 5,119}, none before the window is 5,119, and a value of 5,119 is observed while busy.
     *   (b) SHRINK: a 4,096-tap room is flipped to 64 taps: the window shows max = 5,119, and AFTER the window the figure is 1,087 (the promotion moved the playing taps down); never a value outside
     *   {5,119, 1,087}, and non-increasing.
     * TA2 (user-observable): an IR swap near the end of a track still plays out the larger of the two rooms during the crossfade, then exactly the new room's decay.
     * TA3 (semantics): Scrutator P1-1 (the getter must track the LIVE room, not committedIrFacts, which commitFlip overwrites before the window); campaign §3 "larger of outgoing and incoming".
     */
    @Test
    fun `during a flip the figure is the larger room and afterwards the new playing room`() {
        for ((from, to) in listOf(64 to 4_096, 4_096 to 64)) {
            val ops = FirOps()
            val p = processor(from, ops)
            val out = ArrayList<Float>()
            feed(p, out, 0, 6_000, 441) { 1f }
            val before = 1_024 + from - 1
            assertEquals(before, p.tailFrames)
            assertTrue(p.commitFlip(p.prepareFlip(ir(to)) ?: error("flip")))
            val seen = ArrayList<Int>()
            val busyWhenSeen = ArrayList<Boolean>()
            var frame = 6_000
            while (p.isBusy && frame < 100_000) {
                feed(p, out, frame, 100, 100) { 1f }
                frame += 100
                seen += p.tailFrames
                busyWhenSeen += p.isBusy
            }
            assertFalse("the flip completed", p.isBusy)
            val max = 1_024 + maxOf(from, to) - 1
            val after = 1_024 + to - 1
            assertEquals("after the window the figure is the new room's", after, p.tailFrames)
            assertTrue("only the lawful figures: $seen", (seen + before).all { it == before || it == max || it == after })
            assertTrue("the larger room's figure is shown while the window runs", seen.indices.any { busyWhenSeen[it] && seen[it] == max })
            val all = listOf(before) + seen
            if (to > from) assertTrue("growing: never shows the new room's figure before the window ($all)", all.takeWhile { it != max }.all { it == before })
            else assertTrue("shrinking: never rises ($all)", all.zipWithNext().all { (a, b) -> b <= a })
            p.reapRetiredForms()
            p.destroy()
        }
    }

    /**
     * TA1 (what tested): a flip COMMITTED but HELD by the armed tail (holdEdges(true), as the assembler does at the end of a stream): the 64-tap room keeps playing, so the figure stays 1,024 + 64 - 1 = 1,087 (the
     *   incoming 4,096 taps are not audible), and the impulse's last nonzero output (0.125, the 64-tap room's) sits exactly 1,087 frames after the last input frame, the last frame of a 1,087-frame flush. The
     *   processor stays busy (the flip is pending). Released (holdEdges(false)) and fed, the flip runs and the figure becomes 5,119.
     * TA2 (user-observable): swapping the room file in the last second of a track does not add the new room's decay to the old room's ring-out; the old room finishes as it was.
     * TA3 (semantics): campaign §3 (flip window max) with the 13.35 tail hold (arch.DSP.1(c)(v)): a held flip never begins, so the playing room is the primary.
     */
    @Test
    fun `a flip held by the armed tail leaves the playing room's figure and its tail`() {
        val p = processor(64)
        val out = ArrayList<Float>()
        val last = 2_048
        feed(p, out, 0, last, 441) { if (it == last - 1) 0.25f else 0f }
        p.holdEdges(true)
        assertTrue(p.commitFlip(p.prepareFlip(ir(4_096)) ?: error("flip")))
        assertEquals(1_087, p.tailFrames)
        feed(p, out, last, 1_087, 1_024) { 0f }
        assertEquals("the playing room's last nonzero output is the last tail frame", out.size - 1, lastNonzero(out))
        assertEquals(0.125f, out.last(), 0f)
        assertTrue("the held flip is still pending", p.isBusy)
        assertEquals(1_087, p.tailFrames)
        p.holdEdges(false)
        feed(p, out, last + 1_087, 20_000, 441) { 1f }
        assertFalse("released, the flip ran and completed", p.isBusy)
        assertEquals(5_119, p.tailFrames)
    }

    /**
     * TA1: a stereo room whose largest sample is negative, on the second channel at frame 300; asserts the delay is the
     *   block plus 300, and 0 after `destroy`.
     * TA2: a beat-matched crossfade stays on the beat through a room filter whose direct sound arrives late.
     * TA3: local contract: the delay is the block plus the frame of the largest magnitude over all channels.
     */
    @Test
    fun `the room's delay is the block plus its peak frame and zero once destroyed`() {
        val samples = FloatArray(4_096 * 2).also { it[0] = 0.1f; it[2 * 300 + 1] = -0.9f }
        val room = ConvolverProcessor(192000, 2, block, ConvolverIr(samples, 4_096, 2, 192000, 192000, 0f, "late", null, FloatArray(4_096)), FirOps())
        assertEquals(block + 300, room.delayFrames)
        room.destroy()
        assertEquals(0, room.delayFrames)
    }
}
