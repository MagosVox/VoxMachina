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

package com.voxmachinaaudio.player.common

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Equal Depth, G2 hand-off (campaign 13.35 H2, 13.36, 13.37): the ONE crossfade helper, on the plain JVM. [CrossfadeWindow], [CrossfadeRamp],
 * [InputRing] and [StageCrossfader] are pure (no native, no Android), so the window law, the ramp and the end-of-window behaviour are tested for real here, with
 * FAKE forms that stand in for a native EQ / convolver state (a pure delay line is the honest model: it holds `D` frames back, exactly what a FIR block does).
 *
 * DECLARED SEAMS: the processors that USE this helper (EqProcessor, ConvolverProcessor) reach their native library through `external` bridges and have no JVM
 * fallback for the edge machinery (EqProcessor.supportsEdges is false on the JVM), so their wiring is pinned structurally in
 * [com.voxmachinaaudio.player.engine.dsp.StageEdgeWiringStructureTest]; the bit-level behaviour of the swap and the warm fill is proven in the host gtests
 * (equal_depth_tests: EqualDepthSwap.*). Attestation standard: Doctrine/test_attestation_charter.md.
 */
class StageCrossfadeTest {

    private val rates = intArrayOf(44100, 48000, 88200, 96000, 176400, 192000, 352800, 384000, 705600, 768000)

    /** A pure delay line of [delay] frames (mono): output n = input n - delay, zeros before. The stand-in for a FIR block of latency. */
    private class DelayForm(val delay: Int) : CrossfadeForm {
        private val line = FloatArray(maxOf(delay, 1))
        private var head = 0
        override val tailFrames: Int get() = delay
        override fun processInPlace(buf: FloatArray, frames: Int) {
            if (delay == 0) return
            for (i in 0 until frames) {
                val out = line[head]
                line[head] = buf[i]
                head = (head + 1) % delay
                buf[i] = out
            }
        }
    }

    /** Warm a [DelayForm] with the [history] frames that came before the window (what a warmed incoming form holds). */
    private fun warmed(delay: Int, history: FloatArray): DelayForm = DelayForm(delay).also { it.processInPlace(history.copyOf(), history.size) }

    /**
     * TA1 (what tested): CrossfadeWindow.clampFrames at every standard rate from 44.1 to 768 kHz: a request below 10 ms of output time returns exactly rate*10/1000 frames, above 150 ms exactly
     *   rate*150/1000, and anything between is unchanged; MIN_MS is 10 and MAX_MS is 150; framesForSourceTail converts a source-rate tail to the output rate before clamping.
     * TA2 (user-observable): every stage crossfade lasts between 10 ms and 150 ms, whatever the sample rate: never a click-length ramp, never a long smear.
     * TA3 (semantics): campaign 13.35 H2 / 13.36 ("the 10 ms shortest-lawful-window rule", the cap 150 ms) and arch.DSP.1(a)(v) (the window is bounded in output time).
     */
    @Test
    fun `the window is clamped to ten to one hundred fifty milliseconds of output time at every rate`() {
        assertEquals(10, CrossfadeWindow.MIN_MS)
        assertEquals(150, CrossfadeWindow.MAX_MS)
        for (r in rates) {
            val lo = r * 10 / 1000
            val hi = r * 150 / 1000
            assertEquals("floor at $r", lo, CrossfadeWindow.clampFrames(0L, r))
            assertEquals("below the floor at $r", lo, CrossfadeWindow.clampFrames((lo - 1).toLong(), r))
            assertEquals("inside at $r", (lo + hi) / 2, CrossfadeWindow.clampFrames(((lo + hi) / 2).toLong(), r))
            assertEquals("cap at $r", hi, CrossfadeWindow.clampFrames((hi + 100000).toLong(), r))
        }
        // a 1,000-frame source tail at 96 kHz played at 48 kHz is 500 output frames (10.4 ms): inside the window
        assertEquals(500, CrossfadeWindow.framesForSourceTail(1000, 48000, 96000))
    }

    /**
     * TA1 (what tested): CrossfadeWindow.framesForContentFloor(out, in, rate) = clamp(4 * max(out, in)) to [10, 150] ms at every rate, for the tails (0, 256), (256, 0), (1024, 256), (0, 1024), (0, 0) and a
     *   tail longer than the cap; and the two laws it exists for, over a sweep of tail pairs at every rate: (1) the window covers the latency change, L >= |out - in| (whenever the larger tail fits the cap); (2) the
     *   CONTENT FLOOR: with a delay step of D = max tail across the ramp the lowest total content weight is 1 - D / L >= 0.75 whenever 4D lies inside the clamp range (no V-notch at the window's edges). The
     *   Architect's P1-A case is pinned by name: with L = |dD| (the old rule) the edge frames reach weight 0; the Scrutator's P0 case: a 582-frame room switched off at 44.1 kHz gets 2,328 frames, not 441.
     * TA2 (user-observable): switching the room correction or the EQ never swallows the last milliseconds of the music a stage was holding and never dips the level at the edge of the fade.
     * TA3 (semantics): campaign 13.39 P1-A (L = clamp(4 * max(outgoing, incoming)), the lowest content weight 0.75; still lawful under "window >= |delta D|"), 13.37 P0, arch.DSP.1(c)(ii).
     */
    @Test
    fun `the window is four times the larger tail clamped and keeps the content floor`() {
        for (r in rates) {
            val lo = r * 10 / 1000
            val hi = r * 150 / 1000
            for ((o, i) in listOf(0 to 256, 256 to 0, 1024 to 256, 0 to 1024, 0 to 0, 0 to hi + 5000, hi + 5000 to 0)) {
                assertEquals("4x rule at $r for ($o, $i)", CrossfadeWindow.clampFrames(4L * maxOf(o, i), r), CrossfadeWindow.framesForContentFloor(o, i, r))
            }
            var o = 0
            while (o <= hi) {
                var i = 0
                while (i <= hi) {
                    val w = CrossfadeWindow.framesForContentFloor(o, i, r)
                    assertTrue("window $w must be in [$lo, $hi]", w in lo..hi)
                    val d = maxOf(o, i)
                    if (d <= hi) assertTrue("window $w < |dD| ${kotlin.math.abs(o - i)} at $r ($o, $i)", w >= kotlin.math.abs(o - i))
                    if (d > 0 && 4L * d in lo..hi) assertTrue("content floor at $r ($o, $i): ${1.0 - d.toDouble() / w}", 1.0 - d.toDouble() / w >= 0.75 - 1e-12)
                    i += 97 * 13
                }
                o += 97 * 11
            }
        }
        // the P1-A V-notch: with L = D the last frames of a step of D have content weight 1 - D / L = 0
        assertEquals(0.0, 1.0 - 582.0 / 582.0, 0.0)
        assertEquals(2328, CrossfadeWindow.framesForContentFloor(582, 0, 44100))
        assertTrue("the old incoming-only window (the bug) was the 441-frame floor, shorter than the 582 frames held", 441 < 582)
    }

    /** A cold native-like form: a prime of [delay] zeros, then the input delayed by [delay]; it reports the prime to the crossfader. */
    private class PrimedForm(val delay: Int, private val reportsPrime: Boolean = true) : CrossfadeForm {
        private val q = ArrayDeque<Float>().also { for (k in 0 until delay) it.add(0f) }
        private var drained = 0
        override val tailFrames: Int get() = delay
        override val primeFrames: Int get() = if (reportsPrime) maxOf(0, delay - drained) else 0
        override fun processInPlace(buf: FloatArray, frames: Int) {
            for (i in 0 until frames) { q.add(buf[i]); buf[i] = q.removeFirst() }
            drained += frames
        }
    }

    /**
     * TA1 (what tested): the PRIME HOLD (13.39 P0) on the pure crossfader. A cold incoming form that emits D = 1,024 prime zeros (a room block) is faded in from DRY over a steady input of 1.0 at 44.1 kHz. With the form
     *   reporting its prime, StageCrossfader.begin() sets holdFrames = 1,024 and the output is EXACTLY 1.0 at every frame of the hold and of the ramp and after it (the dry keeps full weight until the prime drained, then
     *   (1 - a) * 1 + a * 1); no frame falls below 0.999. POSITIVE CONTROL (the old arithmetic): the same form that does NOT report its prime (holdFrames 0) dips to the content floor, 0.75 <= min < 0.99 (the 4x
     *   window bounds it, the hold removes it); and the OLD arithmetic (window = the larger tail = 1,024, no hold, no 4x) reaches 0.0005 over the prime (computed from the ramp), the silence of the P0 counterexample.
     * TA2 (user-observable): turning on the room correction or the EQ at 44.1 / 48 / 96 kHz never drops the music to silence for ~20 ms; it joins smoothly.
     * TA3 (semantics): campaign 13.39 P0 (the cold fade-in prime: the ramp holds at a = 0 until the incoming form's prime is drained; the Scrutator's, Logis's and Interrogus's counterexample).
     */
    @Test
    fun `the prime hold keeps a cold fade-in from dipping to silence and its removal does`() {
        for (reports in listOf(true, false)) {
            val xf = StageCrossfader(1, 44100, sliceFrames = 300)
            val form = PrimedForm(1024, reports)
            val len = xf.begin(null, form)
            assertEquals(if (reports) 1024 else 0, xf.holdFrames)
            val total = xf.holdFrames + len + 2000
            val out = FloatArray(total) { 1f }
            var at = 0
            while (at < total) {
                val n = minOf(257, total - at)
                val slice = out.copyOfRange(at, at + n)
                if (xf.isActive) xf.process(slice, n) else form.processInPlace(slice, n)
                System.arraycopy(slice, 0, out, at, n)
                at += n
            }
            val min = out.min()
            if (reports) {
                assertTrue("no dip with the prime hold: min $min", min >= 0.999f)
            } else {
                // without the hold the new 4x window still bounds the dip at the content floor, but the dip is there: 1 - D / L = 0.75
                assertTrue("without the hold the prime dips the level: min $min", min < 0.99f && min >= 0.749f)
                // the OLD arithmetic (window = max tail = 1,024, no hold): out = (1 - a) over the prime, a = (i + 0.5) / 1024, reaches ~0
                var oldMin = 1f
                for (k in 0 until 1024) oldMin = minOf(oldMin, 1f - (k + 0.5f) / 1024f)
                assertTrue("the old arithmetic dipped to silence: min $oldMin", oldMin < 0.001f)
            }
        }
    }

    /**
     * TA1 (what tested): CrossfadeRamp.mix over a window of 1,000 frames: with old = all 0.0f and new = all 1.0f the output is the ramp a_i = (i + 0.5) / 1000 (to 1 ulp), strictly increasing and inside (0, 1); with old and
     *   new both the constant 0.375f the output is 0.375f to 1 ulp at every frame (the weights are complementary and sum to 1); a window position past the end caps the weight at exactly 1 (output = new); multichannel
     *   frames share one weight; mixing may alias the destination with a source.
     * TA2 (user-observable): through a crossfade the level of a steady sound never dips or swells: the two forms' weights always sum to one.
     * TA3 (semantics): campaign 13.35 H2 ("complementary linear ramps"; the WarmReplay ramp is reused, not copied).
     */
    @Test
    fun `the ramp is complementary and linear and never dips a steady sound`() {
        val n = 1000
        val zero = FloatArray(n)
        val one = FloatArray(n) { 1f }
        val out = FloatArray(n)
        CrossfadeRamp.mix(zero, 0, one, 0, out, 0, n, 1, 0, n)
        var prev = 0f
        for (i in 0 until n) {
            assertEquals("ramp at $i", (i + 0.5f) / n, out[i], 1e-6f)
            assertTrue("strictly increasing", out[i] > prev)
            assertTrue(out[i] > 0f && out[i] < 1f)
            prev = out[i]
        }
        val c = FloatArray(n) { 0.375f }
        CrossfadeRamp.mix(c, 0, c.copyOf(), 0, out, 0, n, 1, 0, n)
        for (i in 0 until n) assertEquals("steady level at $i", 0.375f, out[i], 1e-7f)
        val tail = FloatArray(4)
        CrossfadeRamp.mix(zero, 0, one, 0, tail, 0, 4, 1, n + 10, n)
        assertArrayEquals("past the end the weight is exactly 1", floatArrayOf(1f, 1f, 1f, 1f), tail, 0f)
        val st = FloatArray(6) { 1f }
        val sd = FloatArray(6) { 3f }
        CrossfadeRamp.mix(st, 0, sd, 0, st, 0, 3, 2, 0, 3)  // aliasing: dst == old
        assertEquals(st[0], st[1], 0f)
        assertEquals(st[2], st[3], 0f)
        assertTrue(st[0] < st[2] && st[2] < st[4])
    }

    /**
     * TA1 (what tested): the OFF edge with real content: a ramp signal x[n] = n + 1 (mono) runs through StageCrossfader from a DelayForm of D frames (the outgoing stage, warmed with the D frames that preceded the window)
     *   to the dry successor (null) for a window whose length the crossfader itself computed. Asserts: begin() returns a length >= D (the law); every one of the D frames the delay line was holding appears in the output
     *   with a POSITIVE weight (frame j of the window equals (1 - a_j) * held[j] + a_j * x[j] exactly as the ramp defines it, held[j] nonzero, a_j < 1), so none of the held content is dropped; after the window the output is the
     *   dry input unchanged; process() reports completion exactly once. The same with D = 1,024 at 44.1 kHz and D = 7,000 at 768 kHz (tails above and below the 10 ms floor).
     * TA2 (user-observable): turning a stage off (EQ off, room correction off) fades its held sound out instead of cutting it: no content is lost at the edge.
     * TA3 (semantics): campaign 13.37 P0/P1-a (no content loss across on / off; the fade to dry) and arch.DSP.1(a)(v).
     */
    @Test
    fun `an off edge emits every held frame and then passes the dry input`() {
        for ((rate, d) in listOf(44100 to 582, 44100 to 1024, 768000 to 7000)) {
            val xf = StageCrossfader(1, rate, sliceFrames = 512)
            val history = FloatArray(d) { -(it + 1).toFloat() }          // what the delay line holds when the window opens
            val out = DelayForm(d).also { it.processInPlace(history.copyOf(), d) }
            val len = xf.begin(out, null)
            assertTrue("window $len < D $d", len >= d)
            assertTrue(xf.isActive)
            val total = len + 3000
            val x = FloatArray(total) { (it + 1).toFloat() }
            val buf = x.copyOf()
            var completions = 0
            var at = 0
            while (at < total) {
                val n = minOf(777, total - at)
                val slice = buf.copyOfRange(at, at + n)
                // the owner calls the crossfader only while its window runs; after completion the dry successor is just the input
                if (xf.isActive && xf.process(slice, n)) completions++
                System.arraycopy(slice, 0, buf, at, n)
                at += n
            }
            assertEquals("completes exactly once", 1, completions)
            for (j in 0 until d) {
                val a = ((j + 0.5f) / len).coerceAtMost(1f)
                val expected = (1f - a) * history[j] + a * x[j]
                assertEquals("window frame $j at $rate/$d", expected, buf[j], Math.ulp(expected) * 2)
                assertTrue("held frame $j must keep a positive weight", a < 1f && history[j] != 0f)
            }
            for (j in len until total) assertEquals("after the window the dry input passes at $j", x[j], buf[j], 0f)
        }
    }

    /**
     * TA1 (what tested): the ON edge (dry to a form that holds D frames) and the FLIP edge (a form of D1 frames to a form of D2 frames, D2 > D1 and D2 < D1) with warmed incoming forms: StageCrossfader.begin() returns a
     *   length >= |D1 - D2| (>= D2 for the on edge, whose outgoing tail is 0); at the window's end the output equals the incoming form's OWN output for the same input (warmed, so identical), frame for frame from the
     *   window's last frame; before it, the window frames are the complementary mix of the two forms' outputs. Content check: the incoming form's output carries the input stream (x[n - D2]) without a hole after the window.
     * TA2 (user-observable): switching the EQ between graphic and parametric, or turning it on, joins the new sound to the old with no gap and no repeated block, even though the two forms delay the sound differently.
     * TA3 (semantics): campaign 13.35 H2 / 13.37 P0 (the window covers the latency change) and P1-b (warmed incoming forms: the successor holds the history).
     */
    @Test
    fun `an on edge and a flip edge join the forms without a hole after a window that covers the delay change`() {
        for ((d1, d2) in listOf(0 to 256, 256 to 1024, 1024 to 256, 0 to 1024)) {
            val rate = 44100
            val xf = StageCrossfader(1, rate, sliceFrames = 300)
            val hist = FloatArray(3000) { -(it + 1).toFloat() }
            val outF = if (d1 == 0) null else warmed(d1, hist)
            val inF = warmed(d2, hist)
            val reference = warmed(d2, hist)       // the incoming form run alone, the yardstick for the tail of the output
            val refOutOld = if (d1 == 0) null else warmed(d1, hist)
            val len = xf.begin(outF, inF)
            assertTrue("window $len must cover |dD| ${kotlin.math.abs(d1 - d2)}", len >= kotlin.math.abs(d1 - d2))
            val total = len + 2000
            val x = FloatArray(total) { (it + 1).toFloat() }
            val buf = x.copyOf()
            var at = 0
            while (at < total) {
                val n = minOf(533, total - at)
                val slice = buf.copyOfRange(at, at + n)
                // while the window runs the crossfader mixes; the call that completes it runs the rest through the incoming form;
                // afterwards the OWNER runs the incoming form alone (it has become the primary state)
                if (xf.isActive) xf.process(slice, n) else inF.processInPlace(slice, n)
                System.arraycopy(slice, 0, buf, at, n)
                at += n
            }
            val newOut = x.copyOf().also { reference.processInPlace(it, total) }
            val oldOut = x.copyOf().also { if (refOutOld != null) refOutOld.processInPlace(it, total) }
            for (j in 0 until len) {
                val a = ((j + 0.5f) / len).coerceAtMost(1f)
                val expected = (1f - a) * oldOut[j] + a * newOut[j]
                assertEquals("window frame $j ($d1 -> $d2)", expected, buf[j], Math.ulp(expected) * 4 + 1e-3f)
            }
            for (j in len until total) assertEquals("after the window the output is the incoming form's at $j ($d1 -> $d2)", newOut[j], buf[j], 0f)
            if (d2 > 0) for (j in len + d2 until total) assertEquals("the stream continues without a hole at $j", x[j - d2], buf[j], 0f)
        }
    }

    /**
     * TA1 (what tested): the crossfader's bookkeeping: before begin() and after a completed window tailFrames is 0 and isActive false; during a window tailFrames is max(outgoing tail, incoming tail) (checked for
     *   (1024, 256), (256, 1024) and (0, 1024)) and isActive is true; end() (a seek) ends the window at once: isActive false, tailFrames 0, and the next process() call returns false and leaves the buffer UNTOUCHED
     *   (the owner then installs the successor cold); both forms null is the identity; begin() resets the position.
     * TA2 (user-observable): at the end of a track that stops inside a crossfade, the stage reports the larger of the two delays, so the end-of-stream flush emits everything either form still holds; after a seek no
     *   half-finished fade is left running.
     * TA3 (semantics): campaign 13.35 H2 ("a seek ends the window and installs cold"), 13.37 P2 ("during a window, tailFrames = max(out, in)") and the end-of-stream tail contract.
     */
    @Test
    fun `tail frames are the larger tail during a window and a seek ends the window at once`() {
        val xf = StageCrossfader(1, 44100)
        assertEquals(0, xf.tailFrames)
        assertFalse(xf.isActive)
        for ((o, i) in listOf(1024 to 256, 256 to 1024, 0 to 1024)) {
            xf.begin(if (o == 0) null else DelayForm(o), DelayForm(i))
            assertTrue(xf.isActive)
            assertEquals("max(out, in) during the window ($o, $i)", maxOf(o, i), xf.tailFrames)
            assertEquals(0, xf.position)
            xf.end()
            assertFalse(xf.isActive)
            assertEquals(0, xf.tailFrames)
        }
        xf.begin(DelayForm(300), DelayForm(100))
        val buf = FloatArray(64) { it.toFloat() }
        xf.process(buf, 64)  // part way
        assertTrue(xf.isActive)
        xf.end()  // the seek
        val untouched = FloatArray(64) { it + 1000f }
        xf.process(untouched, 64)
        assertArrayEquals("after a seek the crossfader runs no form: the buffer is left to the cold successor", FloatArray(64) { it + 1000f }, untouched, 0f)
        xf.begin(null, null)
        val id = FloatArray(32) { it * 3f }
        val idCopy = id.copyOf()
        xf.process(id, 32)
        assertArrayEquals("with no forms the window is the identity", idCopy, id, 1e-4f)
        // completion: tail drops to 0
        val small = StageCrossfader(1, 44100)
        small.begin(DelayForm(10), DelayForm(20))
        val len = small.length
        val run = FloatArray(len + 50)
        assertTrue(small.process(run, run.size))
        assertEquals(0, small.tailFrames)
        assertFalse(small.isActive)
    }

    /**
     * TA1 (what tested): InputRing: an empty ring holds nothing (start == end == 0); after appending 10 frames of a 16-frame ring copyTo returns them in order from absolute frame 0; appending 12 more wraps (end 22, start 6) and
     *   copyTo(6) returns frames 6..21 in order across the wrap; copyTo before start or at/after end returns 0; an append larger than the capacity keeps only the last capacity frames (start advances); two channels stay
     *   interleaved; clear() empties it.
     * TA2 (user-observable): the history a warmed stage is filled from is exactly the audio that just played, in order, with nothing older than its reach.
     * TA3 (semantics): campaign 13.35 H2 / 13.37 P1-b (a pacing-thread input-history ring per processor; the warm fill reads it) and the WarmReplay InputRing contract it was lifted from.
     */
    @Test
    fun `the input ring holds the most recent frames in order across the wrap`() {
        val r = InputRing(16, 2)
        assertEquals(0L, r.end)
        assertEquals(0L, r.start)
        fun frames(from: Int, n: Int) = FloatArray(n * 2) { (from + it / 2).toFloat() * 10f + (it % 2) }
        r.append(frames(0, 10), 10)
        val dst = FloatArray(16 * 2)
        assertEquals(10, r.copyTo(0, dst, 16))
        for (i in 0 until 10) { assertEquals(i * 10f, dst[2 * i], 0f); assertEquals(i * 10f + 1f, dst[2 * i + 1], 0f) }
        r.append(frames(10, 12), 12)
        assertEquals(22L, r.end)
        assertEquals(6L, r.start)
        assertEquals(16, r.copyTo(6, dst, 16))
        for (i in 0 until 16) assertEquals("wrapped frame ${6 + i}", (6 + i) * 10f, dst[2 * i], 0f)
        assertEquals(0, r.copyTo(5, dst, 16))
        assertEquals(0, r.copyTo(22, dst, 16))
        r.append(frames(100, 40), 40)
        assertEquals(62L, r.end)
        assertEquals(46L, r.start)
        assertEquals(16, r.copyTo(46, dst, 16))
        assertEquals((100 + 24) * 10f, dst[0], 0f)
        r.clear()
        assertEquals(0L, r.end)
        assertEquals(0, r.copyTo(0, dst, 16))
    }
}
