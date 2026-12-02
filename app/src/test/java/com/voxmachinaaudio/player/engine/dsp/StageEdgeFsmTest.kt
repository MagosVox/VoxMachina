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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlinx.coroutines.cancel

/**
 * Rite of the Equal Depth, G2 cure round (campaign 13.39 P1-c): the stage-edge STATE MACHINE of the REAL [EqProcessor] and [ConvolverProcessor], executed on the plain JVM through the injected native-ops seam
 * ([EqNativeOps], [ConvolverNativeOps]). The fakes below are DELAY FORMS with a known latency D and a PRIME of D zeros that behave like the native engine: the graphic EQ state is a frame delay of D = 256 behind a pre-roll of 256
 * zeros (eq_configure's pre-rolled output ring), the parametric state is a pass-through; the room convolver state is an identity per block, and the real [ConvolverProcessor] rebuffering supplies its block-long prime
 * (1,024 zeros). So the output ENVELOPE of every edge can be asserted on a steady DC input (no dip) and on single impulses (the total content weight each impulse is emitted with, which must stay >= 0.75).
 *
 * DECLARED SEAMS: the fakes stand in for the native FIR / biquad arithmetic (proven bit-exact in the host gtests, equal_depth_tests EqualDepthSwap.*); what runs here is the Kotlin state machine itself: the phases
 * (WARMING, CATCHUP, WINDOW), the prime hold, the retire handshake, the seek, the tail hold, the busy gate, the refusal and the A1 commit protocol. The DspChainManager's orchestration (generation keys, settle) is pinned
 * structurally in [StageEdgeWiringStructureTest]. Attestation standard: Doctrine/test_attestation_charter.md.
 */
class StageEdgeFsmTest {

    // ------------------------------------------------------------------------------------------------------------------------------
    // The fakes
    // ------------------------------------------------------------------------------------------------------------------------------
    private val negBase: Long = java.lang.Long.parseUnsignedLong("B400000000000000", 16)  // a tagged arm64 heap pointer: NEGATIVE as a jlong

    private inner class FakeEqOps(val graphicDelay: Int = 256, val firTapsValue: Int = 4096) : EqNativeOps {
        inner class State(val handle: Long) {
            var delay = 0
            val q = ArrayDeque<Float>()
            var warmRemaining = -1
            var emitted = 0
            var parametric = false
            val iir = FloatArray(2)   // the one-pole low-pass memory of the parametric fake (per channel)
            var gain = 1f             // the graphic form's linear gain (opt-in through gainByBand)
        }
        val states = LinkedHashMap<Long, State>()
        val destroyed = ArrayList<Long>()
        val freedPlans = ArrayList<Long>()
        val warmCalls = ArrayList<Long>()
        val resets = ArrayList<Long>()
        var gainByBand = false         // true: a graphic state's output is scaled by 10^(gainsDb[0] / 20), so an old and a new curve DIFFER and a step is visible
        var hidePrime = false         // a native that does not report its prime (the revert check)
        var parametricAlpha = 0f       // > 0: the PARAMETRIC state is a one-pole low-pass y += alpha (x - y) with REAL memory (a cold start is a long transient); 0: identity
        var warmUnits = 8              // partition transforms the warm fill needs (a long fill spans several reads)
        var warmResult: Int? = null    // forced result of nativeWarmFromHistory (e.g. -1)
        var commitStatus = 0
        var commitOld = 0L
        private var counter = 0L
        private fun next() = negBase + (++counter)

        override fun create(maxBands: Int, channelCount: Int, sampleRateHz: Int): Long = next().also { states[it] = State(it) }
        override fun destroy(handle: Long) { destroyed.add(handle); states.remove(handle) }
        override fun configure(handle: Long, frequencies: FloatArray, gainsDb: FloatArray, qValues: FloatArray, filterTypes: IntArray, enabled: BooleanArray, bandCount: Int, preampDb: Float, headroomDb: Float, mode: Int) {
            val s = states.getValue(handle)
            s.delay = if (mode == EqMode.GRAPHIC.ordinal && bandCount > 0 && gainsDb.any { it != 0f }) graphicDelay else 0
            s.parametric = mode == EqMode.PARAMETRIC.ordinal
            s.gain = if (gainByBand && mode == EqMode.GRAPHIC.ordinal && bandCount > 0) Math.pow(10.0, gainsDb[0] / 20.0).toFloat() else 1f
            s.iir.fill(0f)
            s.q.clear()
            repeat(s.delay * 2) { s.q.add(0f) }  // the pre-rolled block of silence (the PRIME)
        }
        override fun process(handle: Long, buffer: FloatArray, sampleCount: Int) {
            val s = states.getValue(handle)
            if (s.delay == 0) {
                if (parametricAlpha > 0f && s.parametric) {
                    for (i in 0 until sampleCount) {
                        val c = i and 1
                        val y = s.iir[c] + parametricAlpha * (buffer[i] - s.iir[c])
                        s.iir[c] = y
                        buffer[i] = y
                    }
                }
                return
            }
            for (i in 0 until sampleCount) { s.q.add(buffer[i]); buffer[i] = s.q.removeFirst() * s.gain }
            s.emitted += sampleCount / 2
        }
        override fun resetState(handle: Long) {
            resets.add(handle)
            val s = states.getValue(handle)
            s.iir.fill(0f)
            s.q.clear()
            repeat(s.delay * 2) { s.q.add(0f) }
        }
        override fun isFlat(handle: Long) = false
        override fun peakGainDb(handle: Long) = 0f
        override fun tailFrames(handle: Long) = if (hidePrime) 0 else states.getValue(handle).delay
        override fun firTaps(handle: Long) = firTapsValue
        override fun prepareGraphicPlan(rate: Int, channels: Int, freqs: FloatArray, gains: FloatArray, qs: FloatArray, types: IntArray, enabled: BooleanArray, count: Int, preampDb: Float, headroomDb: Float): Long = next()
        override fun planPeakGainDb(plan: Long) = 3f
        override fun freePlan(plan: Long) { freedPlans.add(plan) }
        override fun commitGraphicPlan(handle: Long, plan: Long, outOld: LongArray): Int {
            if (commitStatus != 0) return commitStatus  // refused: outOld untouched
            outOld[0] = commitOld
            return 0
        }
        override fun warmFromHistory(handle: Long, interleaved: FloatArray, frames: Int, maxUnits: Int): Int {
            warmCalls.add(handle)
            warmResult?.let { return it }
            val s = states.getValue(handle)
            if (s.warmRemaining < 0) s.warmRemaining = warmUnits
            s.warmRemaining = maxOf(0, s.warmRemaining - maxUnits)
            val r = s.warmRemaining
            if (r == 0) s.warmRemaining = -1
            return r
        }
    }

    private inner class FakeConvOps(val block: Int) : ConvolverNativeOps {
        val destroyed = ArrayList<Long>()
        val created = ArrayList<Long>()
        val resets = ArrayList<Long>()
        val warmCalls = ArrayList<Long>()
        var warmUnits = 8              // partition transforms the warm fill needs (a long fill spans several reads)
        var warmResult: Int? = null    // forced result of nativeWarmFromHistory (e.g. -1)
        private val warmRemaining = HashMap<Long, Int>()
        private var counter = 0L
        private fun next() = negBase + (++counter)
        override fun create(sampleRateHz: Int, channelCount: Int, blockSize: Int, irData: FloatArray, irTaps: Int, irChannels: Int) = next().also { created.add(it) }
        override fun destroy(handle: Long) { destroyed.add(handle) }
        override fun process(handle: Long, buffer: FloatArray, frames: Int) { /* identity per block: the room's own latency is the processor's rebuffering */ }
        override fun reset(handle: Long) { resets.add(handle); warmRemaining.remove(handle) }
        override fun partitionCount(handle: Long) = 4
        override fun peakIrGainDb(handle: Long) = 0f
        override fun warmFromHistory(handle: Long, interleaved: FloatArray, frames: Int, maxUnits: Int): Int {
            warmCalls.add(handle)
            warmResult?.let { return it }
            val left = maxOf(0, (warmRemaining[handle] ?: warmUnits) - maxUnits)
            if (left == 0) warmRemaining.remove(handle) else warmRemaining[handle] = left
            return left
        }
    }

    private val graphicBands = listOf(BiquadBand(1000f, 6f, 1f, FilterType.PEAK))
    private fun cfg(mode: EqMode) = EqConfiguration(mode = mode, bands = graphicBands, enabled = true, preampDb = 0f, userHeadroomDb = 0f)
    /** The IR is fitted to [rate], the processor's own (C7: a kernel of another rate is refused at construction). */
    private fun ir(rate: Int = 44100): ConvolverIr = ConvolverIr(FloatArray(64) { if (it == 0) 1f else 0f }, 64, 1, rate, rate, 0f, "test", null, FloatArray(64) { if (it == 0) 1f else 0f })

    /** Feeds a stereo-identical stage; records the LEFT output. */
    private class Feeder(val chunk: Int, val stage: (FloatArray, Int) -> Unit) {
        var frame = 0
        val out = ArrayList<Float>()
        fun feed(frames: Int, signal: (Int) -> Float) {
            var left = frames
            while (left > 0) {
                val n = minOf(chunk, left)
                val buf = FloatArray(n * 2) { signal(frame + it / 2) }
                stage(buf, n)
                for (i in 0 until n) out.add(buf[2 * i])
                frame += n
                left -= n
            }
        }
    }

    private fun eqFeeder(p: EqProcessor, chunk: Int) = Feeder(chunk) { b, n -> p.process(b, n * 2) }
    private fun convFeeder(p: ConvolverProcessor, chunk: Int) = Feeder(chunk) { b, n -> p.process(b, n) }
    private val dc: (Int) -> Float = { 1f }
    private fun impulseAt(at: Int): (Int) -> Float = { if (it == at) 1f else 0f }

    private fun newEq(sr: Int = 44100): Pair<EqProcessor, FakeEqOps> {
        val ops = FakeEqOps()
        return EqProcessor(sr, ops) to ops
    }

    /** A graphic EQ that has finished its cold fade-in (steady state), fed [settle] frames of [signal]. */
    private fun steadyGraphic(chunk: Int, settle: Int = 4000, signal: (Int) -> Float = dc): Triple<EqProcessor, FakeEqOps, Feeder> {
        val (p, ops) = newEq()
        p.configure(graphicBands, 0f, 0f, EqMode.GRAPHIC)
        assertTrue(p.declareColdFadeIn())
        val f = eqFeeder(p, chunk)
        f.feed(settle, signal)
        assertFalse("the cold fade-in must have finished", p.isBusy)
        return Triple(p, ops, f)
    }

    private fun lowest(a: List<Float>, from: Int = 0): Float = a.subList(from, a.size).min()

    // ------------------------------------------------------------------------------------------------------------------------------
    // (a) cold fade-in: no dip
    // ------------------------------------------------------------------------------------------------------------------------------

    /**
     * TA1 (what tested): the DECLARED COLD FADE-IN of the REAL processors, on a steady DC input of 1.0 (a dip to silence is a frame below the content floor): (1) the graphic EQ at 44.1 kHz (a 256-frame prime) with chunk sizes
     *   64, 256, 441 and 1,000 frames; (2) the room convolver at 44.1, 48 and 96 kHz (a 1,024-frame prime from its rebuffering) with chunks 480 and 1,024. For every case NO output frame, anywhere in the hold, the ramp or after
     *   it, is below 0.999 (the dry keeps full weight until the incoming prime has drained, then the weights sum to 1), the stage reports itself idle at the end, and the end output is 1.0. THE P0 COUNTEREXAMPLE
     *   (Scrutator, Logis, Interrogus): under the OLD arithmetic (window = the larger tail = 1,024 frames, a ramp from the first frame, no prime hold) the room's 1,024 prime zeros were mixed at weight a = (i + 0.5) / 1,024
     *   against a dry weight of 1 - a, so the output fell as 1 - a to 0.0005 at the window's last frame (silence for about 21 ms at 48 kHz), which this test computes and asserts (the control), and then re-entered from t0.
     * TA2 (user-observable): turning on the room correction or the graphic EQ mid-song never drops the music to silence for a few tens of milliseconds, at any CD / DVD / hi-res rate.
     * TA3 (semantics): campaign 13.39 P0 (the ramp holds at a = 0 until the incoming prime is drained; counted after the hold the window is 4x the larger tail) and 13.37 P1-b (a DECLARED cold fade-in from dry, content never lost).
     */
    @Test
    fun `a cold fade-in never dips below the content floor and the old arithmetic did`() {
        for (chunk in listOf(64, 256, 441, 1000)) {
            val (p, _) = newEq()
            p.configure(graphicBands, 0f, 0f, EqMode.GRAPHIC)
            assertTrue(p.declareColdFadeIn())
            val f = eqFeeder(p, chunk)
            f.feed(6000, dc)
            assertFalse(p.isBusy)
            assertTrue("EQ chunk $chunk: min ${lowest(f.out)}", lowest(f.out) >= 0.999f)
            assertEquals(1f, f.out.last(), 1e-6f)
        }
        for (rate in listOf(44100, 48000, 96000)) for (chunk in listOf(480, 1024)) {
            val p = ConvolverProcessor(rate, 2, 1024, ir(rate), FakeConvOps(1024))
            p.declareColdFadeIn()
            val f = convFeeder(p, chunk)
            f.feed(12000, dc)
            assertFalse(p.isBusy)
            assertTrue("room $rate chunk $chunk: min ${lowest(f.out)}", lowest(f.out) >= 0.999f)
            assertEquals(1f, f.out.last(), 1e-6f)
        }
        // the OLD arithmetic, computed: out = (1 - a) * dry + a * prime-zero over the 1,024 prime frames, a = (i + 0.5) / 1024
        var oldMin = 1f
        for (i in 0 until 1024) oldMin = kotlin.math.min(oldMin, 1f - (i + 0.5f) / 1024f)
        assertTrue("the old arithmetic reached silence: $oldMin", oldMin < 0.001f)
    }

    /**
     * TA1 (what tested): the REVERT CHECK's positive control, in the test itself: the same graphic cold fade-in with a native that does NOT report its prime (the fake's hidePrime flag: tailFrames 0, though the first 256
     *   frames it emits are zeros): the window falls to the 10 ms floor (441 frames) with no hold, and the output DIPS: its minimum is below 0.6 (1 - 256 / 441 = 0.42), so test (a)'s assertion (>= 0.999) can fail.
     * TA2 (user-observable): n/a (a control: it keeps the no-dip test above meaningful).
     * TA3 (semantics): 13.39 P0 (the prime hold is what removes the dip) and the attestation charter (a positive control must be real).
     */
    @Test
    fun `without the reported prime the cold fade-in dips so the no-dip test can fail`() {
        val (p, ops) = newEq()
        ops.hidePrime = true
        p.configure(graphicBands, 0f, 0f, EqMode.GRAPHIC)
        assertTrue(p.declareColdFadeIn())
        val f = eqFeeder(p, 441)
        f.feed(3000, dc)
        assertTrue("a native that hides its prime dips: min ${lowest(f.out)}", lowest(f.out) < 0.6f)
    }

    // ------------------------------------------------------------------------------------------------------------------------------
    // (b) fade out to dry, then retire
    // ------------------------------------------------------------------------------------------------------------------------------

    /** Total weight with which a single impulse is emitted: the sum of the left output. */
    private fun weight(out: List<Float>) = out.sum()

    /**
     * TA1 (what tested): the FADE-OUT to dry of the real processors. EQ (graphic, 44.1 kHz) and room (1,024 block, 44.1 and 96 kHz), steady, then beginFadeOut(): for single impulses fed at 0, 100, 300, 600, 900, 1,500 and
     *   5,000 frames after the fade begins (a fresh processor each), the TOTAL weight with which the impulse reaches the output (old form delayed by D, dry now: a(n0) + (1 - a(n0 + D))) is between 0.75 and 1.0 for every
     *   position (no frame's total content weight below 0.75: the 4x window's floor); a steady DC stays at 1.0 throughout. The RETIRE handshake: when the window ends isRetireDue is true, the processor is still busy and
     *   fading out (it waits for its owner), tailFrames is 0, further input passes untouched (dry), and the owner's destroy() frees exactly its native handle.
     * TA2 (user-observable): turning the EQ or the room correction off fades it out and then removes it: no part of the music the stage was holding is lost, and the stage is gone afterwards.
     * TA3 (semantics): campaign 13.37 P1-A (L = clamp(4 x max tail): the lowest content weight 0.75) and P1-a (the processor fades to dry and raises isRetireDue; the OWNER retires it, deferred destroy).
     */
    @Test
    fun `a fade out keeps every impulse at weight 0_75 or more and ends with the retire handshake`() {
        for (at in listOf(0, 100, 300, 600, 900, 1500, 5000)) {
            run {
                val (p, _, f0) = steadyGraphic(256, signal = impulseAt(-1))
                assertTrue(p.beginFadeOut())
                val f = eqFeeder(p, 256)
                f.feed(9000, impulseAt(at))
                val w = weight(f.out)
                assertTrue("EQ impulse at $at: weight $w", w in 0.749f..1.001f)
                assertTrue(p.isRetireDue)
                assertTrue(f0.out.isNotEmpty())
            }
            for (rate in listOf(44100, 96000)) {
                val cp = ConvolverProcessor(rate, 2, 1024, ir(rate), FakeConvOps(1024))
                cp.declareColdFadeIn()
                convFeeder(cp, 480).feed(12000, impulseAt(-1))
                assertTrue(cp.beginFadeOut())
                val f = convFeeder(cp, 480)
                f.feed(20000, impulseAt(at))
                val w = weight(f.out)
                assertTrue("room $rate impulse at $at: weight $w", w in 0.749f..1.001f)
                assertTrue(cp.isRetireDue)
            }
        }
        val (p, ops, _) = steadyGraphic(441)
        val handle = ops.states.keys.first()
        assertTrue(p.beginFadeOut())
        val f = eqFeeder(p, 441)
        f.feed(6000, dc)
        assertTrue("DC stays at 1 through the fade-out: ${lowest(f.out)}", lowest(f.out) >= 0.999f)
        assertTrue(p.isRetireDue)
        assertTrue("busy stays up for the owner", p.isBusy)
        assertTrue(p.isFadingOut)
        assertEquals(0, p.tailFrames)
        val untouched = FloatArray(100) { it + 5f }
        p.process(untouched, 50)
        for (i in 0 until 100) assertEquals("dry after retire-due", i + 5f, untouched[i], 0f)
        p.destroy()
        assertEquals(listOf(handle), ops.destroyed)
    }

    // ------------------------------------------------------------------------------------------------------------------------------
    // (c) warm flip graphic <-> parametric
    // ------------------------------------------------------------------------------------------------------------------------------

    private fun flip(toGraphic: Boolean, chunk: Int, history: Int, signal: (Int) -> Float, after: Int = 8000, tweak: (FakeEqOps) -> Unit = {}): Triple<Feeder, EqProcessor, FakeEqOps> {
        val (p, ops) = newEq()
        tweak(ops)
        val f = eqFeeder(p, chunk)
        if (toGraphic) {
            p.configure(graphicBands, 0f, 0f, EqMode.PARAMETRIC)
        } else {
            p.configure(graphicBands, 0f, 0f, EqMode.GRAPHIC)
            assertTrue(p.declareColdFadeIn())
        }
        f.feed(history, signal)
        val prepared = p.prepareEdit(cfg(if (toGraphic) EqMode.GRAPHIC else EqMode.PARAMETRIC), live = true) ?: error("flip must prepare")
        assertTrue(p.commitEdit(prepared))
        f.feed(after, signal)
        return Triple(f, p, ops)
    }

    /**
     * TA1 (what tested): the WARM FLIP parametric to graphic (the incoming graphic state warmed from the processor's own history ring: warmFromHistory bounded per read, then the catch-up replay, then the window) with
     *   6,000 frames of history (more than the 4,096 taps), at chunk 441 and at chunk 100 (a SHORT chunk, smaller than the 256-frame block: the catch-up of the first read drains only 100 of the 256 prime frames and the hold
     *   covers the rest): (1) the warm path really ran (the fake saw warmFromHistory, and warmFellCold is false); (2) a steady DC never falls below 0.999 across the whole flip; (3) single impulses fed 0 .. 1,500 frames after the
     *   commit reach the output with total weight in [0.75, 1.25] (the old form is immediate, the new one delayed by 256: no hole, at most a bounded echo); (4) the flip completes (idle) and the incoming state becomes the
     *   primary (the old handle goes to the graveyard and reapRetiredForms destroys exactly it). The reverse flip graphic to parametric (6,000 frames of history: the ring holds everything since the last reset, so the parametric warm is exact and nothing is declared, 13.40) is checked the same way (DC and impulses) with 20,000 frames after the commit so the bounded replay and the window both finish.
     * TA2 (user-observable): switching the EQ between its graphic and parametric modes while playing joins the two with no dropout and no repeated block, even when the player hands the audio over in small buffers.
     * TA3 (semantics): campaign 13.39 P1 (warm pre-roll: the window opens only after the incoming prime is drained, via the hold) and 13.35 H2 / 13.37 P1-b, P1-d (the bounded warm fill from the ring).
     */
    @Test
    fun `a warm flip never dips drains the prime before it ramps and swaps the states`() {
        for (chunk in listOf(441, 100)) {
            val (f, p, ops) = flip(toGraphic = true, chunk = chunk, history = 6000, signal = dc)
            assertTrue("warm ran at chunk $chunk", ops.warmCalls.isNotEmpty())
            assertFalse(p.warmFellCold)
            assertFalse(p.isBusy)
            assertTrue("flip DC dip at chunk $chunk: ${lowest(f.out, 5000)}", lowest(f.out, 5000) >= 0.999f)
            val oldHandle = ops.states.keys.first()
            p.reapRetiredForms()
            assertEquals("the old primary is reaped exactly once", listOf(oldHandle), ops.destroyed)
            for (off in listOf(0, 50, 150, 400, 800, 1500)) {
                val at = 6000 + off
                val (fi, _, _) = flip(toGraphic = true, chunk = chunk, history = 6000, signal = impulseAt(at))
                val w = weight(fi.out)
                assertTrue("warm flip impulse at +$off chunk $chunk: weight $w", w in 0.749f..1.251f)
            }
        }
        val (f, p, _) = flip(toGraphic = false, chunk = 441, history = 6000, signal = dc, after = 20000)
        assertFalse("an unwrapped ring holds the whole history since the last reset: the parametric warm is exact and nothing is declared (13.40)", p.warmFellCold)
        assertTrue("reverse flip DC dip: ${lowest(f.out, 5000)}", lowest(f.out, 5000) >= 0.999f)
        for (off in listOf(0, 100, 400, 900)) {
            val (fi, _, _) = flip(toGraphic = false, chunk = 441, history = 6000, signal = impulseAt(6000 + off), after = 20000)
            val w = weight(fi.out)
            assertTrue("graphic to parametric impulse at +$off: weight $w", w in 0.749f..1.251f)
        }
    }

    // ------------------------------------------------------------------------------------------------------------------------------
    // (d) short history, (j) warm -1
    // ------------------------------------------------------------------------------------------------------------------------------

    /**
     * TA1 (what tested): a flip into graphic is DECLARED COLD when the history ring holds fewer than ops.firTaps (4,096) frames: with 1,000 frames of history warmFellCold is true, warmFromHistory is never called, the window
     *   begins at once and a steady DC never falls below 0.999 (the hold covers the prime); with 5,000 frames the same flip is warm (warmFellCold false, the warm fill called). warmFellCold is CLEARED per flip: after the cold
     *   flip completes, a flip back to parametric (warm, 13.40) reports false from its first read. EQ WARM -1 (the native could not pin the array or the arguments were bad): the flip with ample history falls cold, declared: the fake saw
     *   exactly one warmFromHistory call, the incoming state was reset (resetState on its handle), warmFellCold is true, DC never dips.
     * TA2 (user-observable): when the EQ has too little recent music to warm the new filter from (just after a seek or at the start of a track) it says so and starts the new filter cold instead of pretending; and a native
     *   failure to warm never stops the sound.
     * TA3 (semantics): campaign 13.39 P1 (Juris: a short history is declared cold; the ring lives from creation), the A1 / JNI contract (the EQ warm returns -1 on a pin failure or bad arguments), arch.DSP.1(a)(iii) (declared, never silent).
     */
    @Test
    fun `a short history and a native warm failure start the flip cold and declared`() {
        val (f, p, ops) = flip(toGraphic = true, chunk = 441, history = 1000, signal = dc)
        assertTrue("short history is declared cold", p.warmFellCold)
        assertTrue(ops.warmCalls.isEmpty())
        assertTrue("short history DC dip: ${lowest(f.out, 1000)}", lowest(f.out, 1000) >= 0.999f)
        assertFalse(p.isBusy)
        val prepared = p.prepareEdit(cfg(EqMode.PARAMETRIC), live = true) ?: error("flip back must prepare")
        assertTrue(p.commitEdit(prepared))
        f.feed(441, dc)  // the first read after the commit begins the flip and clears the declaration
        assertFalse("warmFellCold is cleared per flip", p.warmFellCold)
        val (_, p2, ops2) = flip(toGraphic = true, chunk = 441, history = 5000, signal = dc)
        assertFalse(p2.warmFellCold)
        assertTrue(ops2.warmCalls.isNotEmpty())
        // (j) warm -1
        val (f3, p3, ops3) = flip(toGraphic = true, chunk = 441, history = 6000, signal = dc, tweak = { it.warmResult = -1 })
        assertTrue("a failed warm is declared cold", p3.warmFellCold)
        assertEquals(1, ops3.warmCalls.size)
        assertTrue("the cold incoming state was reset", ops3.resets.isNotEmpty())
        assertTrue("warm -1 DC dip: ${lowest(f3.out, 5000)}", lowest(f3.out, 5000) >= 0.999f)
        assertFalse(p3.isBusy)
    }

    /**
     * TA1 (what tested): the RE-SEEDED PRIME after a catch-up OVERRUN (Logis P1-new). A warm flip parametric to graphic whose warm fill spans 20 reads (the fake needs 320 transforms at 16 per read): the first catch-up read
     *   replays only its budget of 2 x 441 frames, so the incoming form's `drained` count is R = 882 (>= 1, larger than the 256-frame prime) and the catch-up is still incomplete; then ONE huge read of 80,000 frames laps the
     *   69,632-frame history ring (cursor behind the ring's start), which forces the cold restart through startColdWindow: the incoming state is RESET (its 256-frame prime is re-seeded) and `drained` must be zeroed with it.
     *   Asserts: the overrun really happened (warmFellCold, the incoming state reset exactly once, the warm fill read 20 times, busy until the window ends) and a steady DC never falls below 0.999 across the overrun and the
     *   whole window (the hold covers the FULL re-seeded prime). With `drained` left stale (882) the hold would be max(0, 256 - 882) = 0, the re-seeded prime zeros would be mixed into the ramp from its first frame and the
     *   output would fall to 1 - 256 / 1024 = 0.75; that figure is computed from the window law and asserted below the test's 0.999 bound, and the revert (the line removed in a scratch run) is reported by the harness.
     * TA2 (user-observable): when a mode switch has to restart its new filter cold because playback outran the history it was warming from, the music still does not dip: the new filter fades in only after its start-up silence has played out.
     * TA3 (semantics): campaign 13.39 P1 (the prime hold covers whatever prime remains) and Logis P1-new (every reset of the incoming state re-seeds its prime, so `drained` is zeroed at startColdWindow, at the seek's flip
     *   branch and at the primary's resetState); the hold arithmetic is CrossfadeWindow.framesForContentFloor and StageCrossfader.begin.
     */
    @Test
    fun `a catch-up overrun re-seeds the prime and the hold covers all of it`() {
        val (p, ops) = newEq()
        ops.warmUnits = 16 * 20
        p.configure(graphicBands, 0f, 0f, EqMode.PARAMETRIC)
        val f = eqFeeder(p, 441)
        f.feed(6000, dc)
        val prepared = p.prepareEdit(cfg(EqMode.GRAPHIC), live = true) ?: error("flip must prepare")
        assertTrue(p.commitEdit(prepared))
        val incoming = ops.states.keys.last()
        f.feed(441 * 22, dc)          // 20 warm reads, then two partial catch-up reads: drained = 882 > the 256-frame prime
        assertTrue(p.isBusy)
        assertEquals("the warm fill spanned 20 reads", 20, ops.warmCalls.size)
        assertTrue("no overrun yet: the incoming state was not reset", ops.resets.isEmpty())
        val from = f.out.size
        val giant = FloatArray(80000 * 2) { 1f }
        p.process(giant, giant.size)  // ONE read of 80,000 frames laps the 69,632-frame ring: the cursor is behind its start
        for (i in 0 until 80000) f.out.add(giant[2 * i])
        f.feed(4000, dc)
        assertTrue("declared cold by the overrun", p.warmFellCold)
        assertEquals("the incoming state was reset exactly once", listOf(incoming), ops.resets)
        assertFalse(p.isBusy)
        assertTrue("DC dip across the overrun and the window: ${lowest(f.out, from)}", lowest(f.out, from) >= 0.999f)
        // what a stale drained would have produced: no hold, the ramp mixes the re-seeded prime zeros in from its first frame
        assertTrue("the stale-drained floor is 1 - 256/1024 = 0.75, below the bound", 1f - 256f / 1024f < 0.999f)
    }

    // ------------------------------------------------------------------------------------------------------------------------------
    // (k) 13.40: the parametric warm replay (Errant counter-case, "Warm hand-off, whole class")
    // ------------------------------------------------------------------------------------------------------------------------------
    private val slow: (Int) -> Float = { 1f + 0.3f * kotlin.math.sin(it * 0.00105f) }

    /** The reference: a FRESH parametric fake fed the whole input history (the fake's own float arithmetic, in its own order). */
    private fun iirReference(alpha: Float, signal: (Int) -> Float, frames: Int): FloatArray {
        val out = FloatArray(frames)
        var y = 0f
        for (n in 0 until frames) { y += alpha * (signal(n) - y); out[n] = y }
        return out
    }

    /** A graphic EQ at steady state fed [history] frames of [signal], then a flip to parametric committed; returns (processor, ops, feeder). */
    private fun graphicThenParametric(alpha: Float, history: Int, signal: (Int) -> Float): Triple<EqProcessor, FakeEqOps, Feeder> {
        val (p, ops) = newEq()
        ops.parametricAlpha = alpha
        p.configure(graphicBands, 0f, 0f, EqMode.GRAPHIC)
        assertTrue(p.declareColdFadeIn())
        val f = eqFeeder(p, 441)
        f.feed(history, signal)
        assertFalse("the cold fade-in must have finished", p.isBusy)
        val prepared = p.prepareEdit(cfg(EqMode.PARAMETRIC), live = true) ?: error("flip must prepare")
        assertTrue(p.commitEdit(prepared))
        return Triple(p, ops, f)
    }

    private fun finishFlip(p: EqProcessor, f: Feeder, signal: (Int) -> Float) {
        var guard = 0
        while (p.isBusy && guard++ < 4000) f.feed(441, signal)
        assertFalse("the flip must complete", p.isBusy)
    }

    /**
     * TA1 (what tested): a graphic to parametric flip with a FULL history ring hands the biquad MEMORY over. The parametric fake is a one-pole low-pass (alpha = 0.0005, a time constant of 2,000 frames, 45 ms at 44.1 kHz) with
     *   real state, so a cold start is a transient that outlasts the 23 ms window. The graphic stage runs 80,000 frames (more than HISTORY_FRAMES = 69,632) of a slow tone (1 + 0.3 sin), the flip is committed, and the stage is
     *   run until the flip completes (the ring is replayed through the incoming parametric state, output discarded, bounded per read; then the window). Asserts: warmFellCold is false, and over the 3,000 frames after the flip
     *   completes the output is within 1e-4 of the reference, a FRESH parametric fake fed the same entire input from frame 0 (the replay of 69,632 frames leaves a memory error of (1 - alpha)^69632 = 7e-16). A cold start would
     *   differ from that reference by about 0.5 (positive control: the next test).
     * TA2 (user-observable): switching the EQ from graphic to parametric while playing does not make the new filter ring up from silence: its first sound is the sound it would have had all along, with no audible swell or dip
     *   for tens of milliseconds after the crossfade.
     * TA3 (semantics): campaign 13.40 (the Errant's counter-case: the parametric biquads started cold on a graphic to parametric flip; "Warm hand-off, whole class": the parametric incoming form is warmed by replaying the ring) and 13.39 P1
     *   (bounded per read, the prime drained before the window).
     */
    @Test
    fun `a graphic to parametric flip with a full ring hands the filter memory over`() {
        val alpha = 0.0005f
        val (p, _, f) = graphicThenParametric(alpha, 80000, slow)
        finishFlip(p, f, slow)
        assertFalse("a full ring warms the parametric form", p.warmFellCold)
        val done = f.out.size
        f.feed(3000, slow)
        val ref = iirReference(alpha, slow, f.out.size)
        var worst = 0f
        for (i in done until done + 3000) worst = kotlin.math.max(worst, kotlin.math.abs(f.out[i] - ref[i]))
        assertTrue("warm hand-off: the worst deviation from the steady-state reference is $worst", worst < 1e-4f)
    }

    /**
     * TA1 (what tested): a SHORT but UNWRAPPED ring is NOT declared cold, and a parametric flip with NO history is. (1) A graphic stage with 1,500 frames of history (the cold fade-in done, far fewer than HISTORY_FRAMES)
     *   flips to the one-pole parametric fake (alpha 0.0005): warmFellCold is FALSE, and over the 1,000 frames after the flip completes the output is within 1e-4 of the reference, a fresh parametric fake fed the whole
     *   input (the ring holds everything played since the last reset, so replaying it is exact); POSITIVE CONTROL: the same filter started cold at the flip (no replay) would deviate from that reference by more than 0.05,
     *   which the test computes, so the bound can fail. (2) DC through the short-ring flip never falls below 0.999. (3) ZERO history: after a seek (resetState clears the ring and ends the cold fade-in) a flip is
     *   committed and the first read is zero frames long (the ring is still empty when the flip begins; a read with frames appends them BEFORE the flip begins, so only a zero-length read reaches this branch through
     *   the fake ops): warmFellCold is TRUE (declared), the flip still completes, and a steady DC ends at 1.0.
     * TA2 (user-observable): switching to the parametric EQ right after listening a short while is exact (nothing to apologise for), and the EQ says so only when it truly has nothing to warm from.
     * TA3 (semantics): campaign 13.40, the short-ring flag cure (an unwrapped ring holds the stage's whole history since the last reset, so a flip with ANY history is warm; only a flip with no history is declared, arch.DSP.1(a)(iii);
     *   the post-wrap span residue is declared in doctrine, not flagged) and the attestation charter (a positive control must be real: the cold deviation is measured, not assumed).
     */
    @Test
    fun `a short unwrapped ring is warm and only a flip with no history is declared cold`() {
        val alpha = 0.0005f
        val (p, _, f) = graphicThenParametric(alpha, 1500, slow)
        finishFlip(p, f, slow)
        assertFalse("a short unwrapped ring warms the parametric form: nothing is declared", p.warmFellCold)
        val done = f.out.size
        f.feed(1000, slow)
        val ref = iirReference(alpha, slow, f.out.size)
        var worst = 0f
        for (i in done until done + 1000) worst = kotlin.math.max(worst, kotlin.math.abs(f.out[i] - ref[i]))
        assertTrue("the replay of the whole short history is exact: worst deviation $worst", worst < 1e-4f)
        // POSITIVE CONTROL: the metric and the fake can see a cold start: the same filter started cold at the flip (y = 0, no replay) deviates by far more than the bound
        var yCold = 0f
        var coldWorst = 0f
        for (i in 1500 until done + 1000) {
            yCold += alpha * (slow(i) - yCold)
            if (i >= done) coldWorst = kotlin.math.max(coldWorst, kotlin.math.abs(yCold - ref[i]))
        }
        assertTrue("a cold start would have deviated by $coldWorst", coldWorst > 0.05f)
        // DC through a short-ring flip
        val (pd, _, fd) = graphicThenParametric(0f, 1500, dc)
        finishFlip(pd, fd, dc)
        assertFalse(pd.warmFellCold)
        assertTrue("short-ring flip DC dip: ${lowest(fd.out, 1000)}", lowest(fd.out, 1000) >= 0.999f)
        // ZERO history: a seek clears the ring; the flip begins on a zero-length read
        val (pz, _) = newEq()
        pz.configure(graphicBands, 0f, 0f, EqMode.GRAPHIC)
        assertTrue(pz.declareColdFadeIn())
        val fz = eqFeeder(pz, 441)
        fz.feed(1500, dc)
        pz.resetState()
        assertFalse("the seek ended the cold fade-in", pz.isBusy)
        val prepared = pz.prepareEdit(cfg(EqMode.PARAMETRIC), live = true) ?: error("flip must prepare")
        assertTrue(pz.commitEdit(prepared))
        pz.process(FloatArray(0), 0)
        assertTrue("a flip with no history is declared cold", pz.warmFellCold)
        finishFlip(pz, fz, dc)
        fz.feed(500, dc)
        assertEquals("the declared-cold flip still completes and settles", 1f, fz.out.last(), 1e-6f)
    }

    // ------------------------------------------------------------------------------------------------------------------------------
    // (e) seek mid-window
    // ------------------------------------------------------------------------------------------------------------------------------

    /**
     * TA1 (what tested): a SEEK (resetState) in the middle of a window, three cases, EQ and room: (1) a cold fade-in: the window ends, the stage is no longer busy and installs COLD (the next output is the wet path alone,
     *   with its prime: the first frames after the seek are the processor's silence of one block, not a half-faded dry); the native state was reset; (2) a fade-out: the dry successor installs at once: isRetireDue is true and the
     *   input then passes untouched; (3) an EQ flip: the incoming state is reset and PROMOTED to primary at once (busy false), the old primary is reaped, and the output is the incoming (graphic) form's alone. For
     *   every case the history ring is cleared (a following flip cannot warm from pre-seek audio).
     * TA2 (user-observable): seeking while a fade is running never leaves a half-finished fade playing at the new position: the stage is in its final state, cold, immediately.
     * TA3 (semantics): campaign 13.35 H2 ("a seek ends the window and installs cold at the seek position (lawful)").
     */
    @Test
    fun `a seek in the middle of a window ends it and installs cold`() {
        // (1) cold fade-in
        run {
            val (p, ops) = newEq()
            p.configure(graphicBands, 0f, 0f, EqMode.GRAPHIC)
            assertTrue(p.declareColdFadeIn())
            val f = eqFeeder(p, 100)
            f.feed(500, dc)  // inside the hold / ramp
            assertTrue(p.isBusy)
            p.resetState()
            assertFalse("the window ended", p.isBusy)
            assertTrue(ops.resets.isNotEmpty())
            val g = eqFeeder(p, 100)
            g.feed(256, dc)
            assertEquals("cold: the wet path alone, its 256-frame prime of silence", 0f, g.out[0], 0f)
            assertEquals(0f, g.out[255], 0f)
            g.feed(100, dc)
            assertEquals(1f, g.out.last(), 0f)
        }
        // (2) fade-out
        run {
            val (p, _, _) = steadyGraphic(256)
            assertTrue(p.beginFadeOut())
            eqFeeder(p, 100).feed(300, dc)
            assertFalse(p.isRetireDue)
            p.resetState()
            assertTrue("a dry successor installs at once", p.isRetireDue)
        }
        run {
            val cp = ConvolverProcessor(44100, 2, 1024, ir(), FakeConvOps(1024))
            cp.declareColdFadeIn()
            convFeeder(cp, 480).feed(9000, dc)
            assertTrue(cp.beginFadeOut())
            convFeeder(cp, 480).feed(480, dc)
            assertFalse(cp.isRetireDue)
            cp.resetState()
            assertTrue(cp.isRetireDue)
            val cp2 = ConvolverProcessor(44100, 2, 1024, ir(), FakeConvOps(1024))
            cp2.declareColdFadeIn()
            convFeeder(cp2, 480).feed(500, dc)
            assertTrue(cp2.isBusy)
            cp2.resetState()
            assertFalse("room cold fade-in ended by the seek", cp2.isBusy)
        }
        // (3) flip
        run {
            val (p, ops) = newEq()
            p.configure(graphicBands, 0f, 0f, EqMode.PARAMETRIC)
            val f = eqFeeder(p, 441)
            f.feed(6000, dc)
            val oldHandle = ops.states.keys.first()
            val prepared = p.prepareEdit(cfg(EqMode.GRAPHIC), live = true) ?: error("prepare")
            assertTrue(p.commitEdit(prepared))
            f.feed(441, dc)  // the warm phase
            assertTrue(p.isBusy)
            p.resetState()
            assertFalse("the flip completes at the seek", p.isBusy)
            p.reapRetiredForms()
            assertEquals(listOf(oldHandle), ops.destroyed)
            val g = eqFeeder(p, 100)
            g.feed(300, dc)
            assertEquals("the incoming graphic state alone: its prime", 0f, g.out[0], 0f)
        }
    }

    // ------------------------------------------------------------------------------------------------------------------------------
    // (f) tail armed
    // ------------------------------------------------------------------------------------------------------------------------------

    /**
     * TA1 (what tested): with the end-of-stream tail ARMED (holdEdges(true)) a PENDING edge does not begin: an EQ flip to graphic is committed, 8,000 frames are fed at chunk 441, and the output is exactly the primary's
     *   (a ramp input comes back unchanged, frame for frame) with the processor still busy; a cold fade-in of the room is declared and 8,000 frames fed: no window runs (the room's output stays the wet path alone,
     *   its prime of silence then the input). After holdEdges(false) the edge begins and the output departs from the old path. tailFrames while the edge is held is the primary's alone.
     * TA2 (user-observable): no crossfade starts in the last block of a track, where the flush is emitting what the stage holds.
     * TA3 (semantics): campaign 13.35 H2 ("no install while the end-of-stream tail is armed").
     */
    @Test
    fun `an armed tail holds a pending edge`() {
        val (p, _) = newEq()
        p.configure(graphicBands, 0f, 0f, EqMode.PARAMETRIC)
        val f = eqFeeder(p, 441)
        val ramp: (Int) -> Float = { (it + 1).toFloat() }
        f.feed(6000, ramp)
        p.holdEdges(true)
        val prepared = p.prepareEdit(cfg(EqMode.GRAPHIC), live = true) ?: error("prepare")
        assertTrue(p.commitEdit(prepared))
        f.feed(8000, ramp)
        for (i in 6000 until 14000) assertEquals("held edge: the old path alone at $i", (i + 1).toFloat(), f.out[i], 0f)
        assertTrue(p.isBusy)
        assertEquals("tail frames are the primary's alone while held", 0, p.tailFrames)
        p.holdEdges(false)
        f.feed(3000, ramp)
        var departed = false
        for (i in 14000 until 17000) if (f.out[i] != (i + 1).toFloat()) departed = true
        assertTrue("released: the edge begins", departed)
        // the room
        val cp = ConvolverProcessor(44100, 2, 1024, ir(), FakeConvOps(1024))
        cp.holdEdges(true)
        cp.declareColdFadeIn()
        val g = convFeeder(cp, 480)
        g.feed(8000, ramp)
        assertEquals("held room edge: the wet path's prime of silence", 0f, g.out[0], 0f)
        assertEquals("then the delayed input, no fade", (1 + 0).toFloat(), g.out[1024], 0f)
        assertTrue(cp.isBusy)
    }

    /**
     * TA1 (what tested): the tail armed DURING the warm catch-up: an EQ flip is committed and the first read starts the warm; the tail is then armed (holdEdges(true)) and 8,000 more frames fed at chunk 441: the output
     *   stays the old path alone (a ramp unchanged), the window never begins, and releasing the hold lets it begin. This is the reading of the contract "no edge begins, either from a pending edge or from the catch-up".
     * TA2 (user-observable): as above, also for an edge that was already warming when the track reached its last block.
     * TA3 (semantics): campaign 13.35 H2 and the Regent's tail law; FINDING F1: EqProcessor.advanceCatchUp and startColdWindow began the window without consulting tailArmed; this test failed against that code and
     *   was @Ignore'd until the cure (the window held while armed, begun on disarm; campaign §13.39) landed. It now passes.
     */
    @Test
    fun `an armed tail during the catch-up also holds the window`() {
        val (p, _) = newEq()
        p.configure(graphicBands, 0f, 0f, EqMode.PARAMETRIC)
        val f = eqFeeder(p, 441)
        val ramp: (Int) -> Float = { (it + 1).toFloat() }
        f.feed(6000, ramp)
        val prepared = p.prepareEdit(cfg(EqMode.GRAPHIC), live = true) ?: error("prepare")
        assertTrue(p.commitEdit(prepared))
        f.feed(441, ramp)       // the first read after the commit: the warm phase starts
        p.holdEdges(true)
        f.feed(8000, ramp)
        for (i in 6000 until 14441) assertEquals("armed during the catch-up: no window at $i", (i + 1).toFloat(), f.out[i], 0f)
    }

    // ------------------------------------------------------------------------------------------------------------------------------
    // (g) edits mid-window, (h) refusals, (i) A1
    // ------------------------------------------------------------------------------------------------------------------------------

    /**
     * TA1 (what tested): an edit arriving while a window runs WAITS: with the EQ in its cold fade-in (busy), a prepared graphic plan is refused by commitEdit (false) and beginFadeOut returns false (another window is
     *   running), the plan is NOT freed by the processor (the caller still owns it); for the room, commitFlip and beginFadeOut are likewise refused while busy and the prepared state is not freed. After the window ends the SAME
     *   operations succeed: the latest plan commits (the cached peak and mode are the latest configuration's, set at commit), and the fade-out starts.
     * TA2 (user-observable): moving a slider or replacing the room file during a fade is never half-applied; it lands once the fade is over, and the last setting wins.
     * TA3 (semantics): campaign 13.37 P2 ("an H1 edit arriving during an H2 window waits") and P1-c (the diagnostic caches are set at commit); the settle-to-latest orchestration is the manager's (StageEdgeWiringStructureTest).
     */
    @Test
    fun `edits during a window are refused and land after it`() {
        val (p, ops) = newEq()
        p.configure(graphicBands, 0f, 0f, EqMode.GRAPHIC)
        assertTrue(p.declareColdFadeIn())
        val f = eqFeeder(p, 441)
        f.feed(300, dc)
        assertTrue(p.isBusy)
        val prepared = p.prepareEdit(cfg(EqMode.GRAPHIC), live = false) ?: error("plan")
        assertFalse("a commit during the window is refused", p.commitEdit(prepared))
        assertFalse(p.beginFadeOut())
        assertTrue("the processor did not free the caller's plan", ops.freedPlans.isEmpty())
        f.feed(3000, dc)
        assertFalse(p.isBusy)
        assertTrue("after the window the commit lands", p.commitEdit(prepared))
        assertEquals("the diagnostic cache is set at commit", 3f, p.peakGainDb(), 0f)
        assertEquals(EqMode.GRAPHIC, p.mode)
        assertTrue(p.beginFadeOut())
        val cops = FakeConvOps(1024)
        val cp = ConvolverProcessor(44100, 2, 1024, ir(), cops)
        cp.declareColdFadeIn()
        convFeeder(cp, 480).feed(500, dc)
        assertTrue(cp.isBusy)
        val k = cp.prepareFlip(ir()) ?: error("flip")
        assertFalse("a flip commit during the window is refused", cp.commitFlip(k))
        assertFalse(cp.beginFadeOut())
        assertFalse("the processor did not free the caller's prepared state", k.handle in cops.destroyed)
        convFeeder(cp, 480).feed(9000, dc)
        assertFalse(cp.isBusy)
        assertTrue(cp.commitFlip(k))
        assertTrue("a committed flip holds the processor busy until its window ends", cp.isBusy)
    }

    /**
     * TA1 (what tested): the REFUSAL FALLBACKS of the real processors. EQ: the native refuses the plan (status 1): commitEdit is false, the plan is the caller's and discardEdit frees exactly it; the fallback the manager takes
     *   is fade-out, retire, rebuild with a declared cold fade-in: the steady stage beginFadeOut()s, retires (isRetireDue), and a REBUILT processor's declareColdFadeIn enters from dry: the concatenated output (the old fading out,
     *   the dry after the retire, the new fading in) is 1.0 on a steady DC at every frame (never below 0.999), and the old handle is destroyed on retire. Room: the same with the flip commit refused (the room fades out), the prepared state
     *   freed by discardFlip, and a rebuilt ConvolverProcessor's cold fade-in.
     * TA2 (user-observable): when a new curve or room file cannot be swapped in warm, the old sound fades out and the new one fades in; no gap, no click, no half-applied filter.
     * TA3 (semantics): campaign 13.39 P1-B (the EQ refusal fallback mirrors the convolver's: fade-out, retire, rebuild with a declared cold fade-in; the in-place configure is gone) and 13.37 P1-c.
     */
    @Test
    fun `a refused commit falls back to fade out retire and a cold rebuild without a dip`() {
        val (p, ops, f) = steadyGraphic(441)
        ops.commitStatus = 1
        val prepared = p.prepareEdit(cfg(EqMode.GRAPHIC), live = false) ?: error("plan")
        assertFalse(p.commitEdit(prepared))
        assertTrue(ops.freedPlans.isEmpty())
        p.discardEdit(prepared)
        assertEquals(1, ops.freedPlans.size)
        val handle = ops.states.keys.first()
        assertTrue(p.beginFadeOut())
        f.feed(4000, dc)
        assertTrue(p.isRetireDue)
        p.destroy()
        assertEquals(listOf(handle), ops.destroyed)
        val (p2, _) = newEq()
        p2.configure(graphicBands, 0f, 0f, EqMode.GRAPHIC)
        assertTrue(p2.declareColdFadeIn())
        val g = eqFeeder(p2, 441)
        g.feed(4000, dc)
        assertTrue("EQ refusal chain DC dip: ${lowest(f.out + g.out)}", lowest(f.out + g.out) >= 0.999f)
        // room
        val cops = FakeConvOps(1024)
        val cp = ConvolverProcessor(44100, 2, 1024, ir(), cops)
        cp.declareColdFadeIn()
        val cf = convFeeder(cp, 480)
        cf.feed(9000, dc)
        assertTrue(cp.beginFadeOut())
        val k = cp.prepareFlip(ir()) ?: error("flip")
        assertFalse("a flip cannot commit while the room fades out", cp.commitFlip(k))
        assertTrue(cops.destroyed.isEmpty())
        cp.discardFlip(k)
        assertEquals(listOf(k.handle), cops.destroyed)
        cf.feed(20000, dc)
        assertTrue(cp.isRetireDue)
        cp.destroy()
        assertEquals(2, cops.destroyed.size)
        val cp2 = ConvolverProcessor(44100, 2, 1024, ir(), FakeConvOps(1024))
        cp2.declareColdFadeIn()
        val cg = convFeeder(cp2, 480)
        cg.feed(12000, dc)
        assertTrue("room refusal chain DC dip: ${lowest(cf.out + cg.out)}", lowest(cf.out + cg.out) >= 0.999f)
    }

    /**
     * TA1 (what tested): AMENDMENT A1, the commit protocol, EQ and room. (1) a SUCCESSFUL commit whose old plan / kernel handle is NEGATIVE (a tagged arm64 heap pointer, 0xB400...) returns true and the processor
     *   frees exactly that old handle (never sign-tested: a `> 0` test would have leaked it) and not the new one; (2) a successful commit whose old handle is 0 (none) frees nothing; (3) a NONZERO status (1, 2, 3 and -1)
     *   is a refusal: commitEdit (EQ plan, no live session) / commitFlip (room, while a window runs) returns false, the processor frees nothing, and the caller's discard frees the prepared plan / state.
     * TA2 (user-observable): replacing the curve or the room file repeatedly never leaks native memory (a negative-pointer old plan would otherwise be skipped), and a refused swap leaves the old sound untouched.
     * TA3 (semantics): campaign 13.39 P0 (the signed-pointer sentinel) and the contract's Amendment A1 (a status return plus a LongArray out-param; never a sign test).
     */
    @Test
    fun `a successful commit with a negative old handle frees it and a nonzero status is a refusal`() {
        val negOld = negBase + 0x77
        val (p, ops, _) = steadyGraphic(441)
        ops.commitOld = negOld
        val prepared = p.prepareEdit(cfg(EqMode.GRAPHIC), live = false) ?: error("plan")
        assertTrue(p.commitEdit(prepared))
        assertEquals("the negative old plan is freed, the new one is not", listOf(negOld), ops.freedPlans)
        ops.freedPlans.clear()
        ops.commitOld = 0L
        val prepared2 = p.prepareEdit(cfg(EqMode.GRAPHIC), live = false) ?: error("plan")
        assertTrue(p.commitEdit(prepared2))
        assertTrue("no old plan, nothing freed", ops.freedPlans.isEmpty())
        for (status in listOf(1, 2, 3, -1)) {
            ops.commitStatus = status
            val pr = p.prepareEdit(cfg(EqMode.GRAPHIC), live = false) ?: error("plan")
            assertFalse("status $status is a refusal", p.commitEdit(pr))
            assertTrue(ops.freedPlans.isEmpty())
            p.discardEdit(pr)
            assertEquals(listOf((pr as EqPrepared.GraphicPlan).plan), ops.freedPlans)
            ops.freedPlans.clear()
        }
        // room
        val cops = FakeConvOps(1024)
        val cp = ConvolverProcessor(44100, 2, 1024, ir(), cops)
        val first = cops.created.single()  // a fake handle is NEGATIVE (a tagged arm64 pointer): the reap must never sign-test it
        val cf = convFeeder(cp, 441)
        cf.feed(6000, dc)
        val k = cp.prepareFlip(ir()) ?: error("flip")
        assertTrue(cp.commitFlip(k))
        cf.feed(8000, dc)
        assertFalse("the flip completed", cp.isBusy)
        assertTrue("the old primary is parked, not freed on the pacing thread", cops.destroyed.isEmpty())
        cp.reapRetiredForms()
        assertEquals("the negative old handle is reaped, the new one is not", listOf(first), cops.destroyed)
        cp.reapRetiredForms()
        assertEquals("a handle is reaped exactly once", listOf(first), cops.destroyed)
        // (3) a commit refused (a window runs) frees nothing; the caller's discard frees exactly the prepared state
        assertTrue(cp.beginFadeOut())
        val kk = cp.prepareFlip(ir()) ?: error("flip")
        assertFalse(cp.commitFlip(kk))
        assertEquals(listOf(first), cops.destroyed)
        cp.discardFlip(kk)
        assertEquals(listOf(first, kk.handle), cops.destroyed)
    }

    // ------------------------------------------------------------------------------------------------------------------------------
    // 13.43 P1-2: a same-geometry edit is a FLIP (EQ graphic edit, room IR swap), never a hard switch
    // ------------------------------------------------------------------------------------------------------------------------------

    /**
     * TA1 (what tested): the same-mode graphic edit on a LIVE session is the stage FLIP: prepareEdit(live = true) returns an INCOMING form (never a kernel plan), the commit holds the processor busy, the warm fill runs
     *   (the fake saw warmFromHistory), a steady DC never falls below 0.999 across the whole window, the flip completes (idle) and the old primary is reaped exactly once; with live = false (no session) the same edit is the kernel
     *   plan (the O(1) hard commit: nothing is playing).
     * TA2 (user-observable): moving a graphic-EQ slider while music plays joins the old and the new curve through a crossfade instead of switching kernels at a block boundary (the folded pre-gain would step).
     * TA3 (semantics): campaign 13.43 P1-2 (the Antecessor's shape A: reuse the H2 FLIP; the window is framesForContentFloor, unmodified).
     */
    @Test
    fun `a same-mode graphic edit on a live session is a warm flip and with no session it is the plan`() {
        val (p, ops, f) = steadyGraphic(441, settle = 6000)
        val oldHandle = ops.states.keys.first()
        val plan = p.prepareEdit(cfg(EqMode.GRAPHIC), live = false) ?: error("plan")
        assertTrue("with no session the edit is the O(1) plan", plan is EqPrepared.GraphicPlan)
        p.discardEdit(plan)
        val prepared = p.prepareEdit(cfg(EqMode.GRAPHIC), live = true) ?: error("flip must prepare")
        assertTrue("a live same-mode edit is an incoming form", prepared is EqPrepared.Incoming)
        assertTrue(p.commitEdit(prepared))
        assertTrue(p.isBusy)
        val from = f.out.size
        f.feed(8000, dc)
        assertTrue("the warm fill ran", ops.warmCalls.isNotEmpty())
        assertFalse(p.warmFellCold)
        assertFalse(p.isBusy)
        assertTrue("same-geometry flip DC dip: ${lowest(f.out, from)}", lowest(f.out, from) >= 0.999f)
        p.reapRetiredForms()
        assertEquals(listOf(oldHandle), ops.destroyed)
    }

    private class RoomRun(val feeder: Feeder, val processor: ConvolverProcessor, val ops: FakeConvOps)

    private fun roomFlip(chunk: Int, impulse: Int?, history: Int, newTaps: Int = 64, tweak: (FakeConvOps) -> Unit = {}): RoomRun {
        val cops = FakeConvOps(1024).also(tweak)
        val cp = ConvolverProcessor(44100, 2, 1024, ir(), cops)
        val f = convFeeder(cp, chunk)
        val sig: (Int) -> Float = if (impulse == null) dc else impulseAt(impulse)
        f.feed(history, sig)
        val incomingIr = if (newTaps == 64) ir() else ConvolverIr(FloatArray(newTaps) { if (it == 0) 1f else 0f }, newTaps, 1, 44100, 44100, 0f, "long", null, FloatArray(newTaps))
        assertTrue(cp.commitFlip(cp.prepareFlip(incomingIr) ?: error("flip")))
        f.feed(8000, sig)
        return RoomRun(f, cp, cops)
    }

    /**
     * TA1 (what tested): the ROOM FLIP of the real [ConvolverProcessor] with a block-identity fake: after 6,000 frames of history (more than the 64 taps) the IR swap warms its incoming state (warmFromHistory called,
     *   warmFellCold false), a steady DC never falls below 0.999 from 2,000 frames on (the first block is the primary's own prime), single impulses fed 0..1,500 frames after the commit reach the output with total weight 1
     *   (both forms carry the same one-block delay, so the incoming prime hold and the catch-up must leave no hole and no echo), the flip completes (idle) and the old state is reaped exactly once; at chunks 441 and 100. With 40
     *   frames of history plus the first read (fewer than the incoming 5,000 taps) the flip is DECLARED COLD (no warm call); a native warm failure (-1) is declared cold too and the incoming state is reset; neither dips.
     * TA2 (user-observable): replacing the room-correction file while playing crossfades the old room into the new, with no click, no silence and no repeated block.
     * TA3 (semantics): campaign 13.43 P1-2 (the convolver FLIP mirrors the EQ's: warm, catch-up, the stage crossfader, promote, graveyard, reap).
     */
    @Test
    fun `a room IR swap is a warm flip that never dips and a short history is declared cold`() {
        for (chunk in listOf(441, 100)) {
            val warm = roomFlip(chunk, null, 6000)
            assertTrue("warm ran at chunk $chunk", warm.ops.warmCalls.isNotEmpty())
            assertFalse(warm.processor.warmFellCold)
            assertFalse(warm.processor.isBusy)
            assertTrue("room flip DC dip at chunk $chunk: ${lowest(warm.feeder.out, 2000)}", lowest(warm.feeder.out, 2000) >= 0.999f)
            val first = warm.ops.created.first()
            warm.processor.reapRetiredForms()
            assertEquals("the old primary is reaped exactly once", listOf(first), warm.ops.destroyed)
            for (off in listOf(0, 50, 150, 400, 800, 1500)) {
                val w = weight(roomFlip(chunk, 6000 + off, 6000).feeder.out)
                assertEquals("room flip impulse at +$off chunk $chunk", 1f, w, 0.001f)
            }
            val cold = roomFlip(chunk, null, 40, newTaps = 5000)
            assertTrue("short history is declared cold", cold.processor.warmFellCold)
            assertTrue(cold.ops.warmCalls.isEmpty())
            assertFalse(cold.processor.isBusy)
            assertTrue("cold room flip DC dip: ${lowest(cold.feeder.out, 2000)}", lowest(cold.feeder.out, 2000) >= 0.999f)
            val failed = roomFlip(chunk, null, 6000) { it.warmResult = -1 }
            assertTrue("a failed warm is declared cold", failed.processor.warmFellCold)
            assertEquals(1, failed.ops.warmCalls.size)
            assertTrue("the cold incoming state was reset", failed.ops.resets.isNotEmpty())
            assertTrue("warm -1 room flip DC dip: ${lowest(failed.feeder.out, 2000)}", lowest(failed.feeder.out, 2000) >= 0.999f)
        }
    }

    /**
     * TA1 (what tested): the room flip against a SEEK and the TAIL HOLD, like the EQ's. (1) A seek (resetState) while the incoming form warms ends the flip at once, cold (not busy), the old state is parked and reaped
     *   exactly once, and the output after the seek is the new primary's own prime of silence. (2) With the end-of-stream tail armed a committed flip does not begin (the output stays the primary's: a ramp comes back delayed by
     *   one block, frame for frame, and the processor stays busy); released, the window runs and the flip completes.
     * TA2 (user-observable): a seek during a room change just lands on the new room; no crossfade starts in the last block of a track.
     * TA3 (semantics): campaign 13.43 P1-2 (seek, tail hold and resetState "behave exactly as for the existing EQ FLIP").
     */
    @Test
    fun `a room flip ends at a seek and waits out an armed tail`() {
        run {
            val cops = FakeConvOps(1024)
            val cp = ConvolverProcessor(44100, 2, 1024, ir(), cops)
            val f = convFeeder(cp, 441)
            f.feed(6000, dc)
            val first = cops.created.first()
            assertTrue(cp.commitFlip(cp.prepareFlip(ir()) ?: error("flip")))
            f.feed(441, dc)  // the warm phase
            assertTrue(cp.isBusy)
            cp.resetState()
            assertFalse("the flip completes at the seek", cp.isBusy)
            cp.reapRetiredForms()
            assertEquals(listOf(first), cops.destroyed)
            val g = convFeeder(cp, 100)
            g.feed(1100, dc)
            assertEquals("the incoming state alone: its prime of silence", 0f, g.out[0], 0f)
            assertEquals(0f, g.out[1023], 0f)
            assertEquals(1f, g.out[1099], 0f)
        }
        run {
            val cops = FakeConvOps(1024)
            val cp = ConvolverProcessor(44100, 2, 1024, ir(), cops)
            val f = convFeeder(cp, 441)
            val ramp: (Int) -> Float = { (it + 1).toFloat() }
            f.feed(6000, ramp)
            cp.holdEdges(true)
            assertTrue(cp.commitFlip(cp.prepareFlip(ir()) ?: error("flip")))
            f.feed(8000, ramp)
            for (i in 6000 until 14000) assertEquals("held flip: the primary alone at $i", (i - 1024 + 1).toFloat(), f.out[i], 0f)
            assertTrue(cp.isBusy)
            cp.holdEdges(false)
            f.feed(9000, ramp)
            assertFalse("released: the flip ran and completed", cp.isBusy)
        }
    }

    // ------------------------------------------------------------------------------------------------------------------------------
    // 13.43 P1-1: a window whose session ended is ended cold; P2-a: the graveyard never overwrites
    // ------------------------------------------------------------------------------------------------------------------------------

    /**
     * TA1 (what tested): abandonWindow, the owner's answer when the session a window belonged to is gone (a window only advances on the pacing thread). EQ and room, each in the three windows: (1) a fade to dry becomes
     *   retire-due (the owner retires it) while it is still busy; (2) a cold fade-in completes (not busy, nothing retire-due); (3) a flip installs its incoming state cold (not busy) and the old primary is reaped exactly
     *   once. With no window running it changes nothing. After it the stage processes normally (a steady DC passes through).
     * TA2 (user-observable): stopping or unplugging in the middle of an EQ or room change leaves no stage stuck: the next edit applies at once instead of waiting forever.
     * TA3 (semantics): campaign 13.43 P1-1 (stop, detach or teardown inside any window, either stage).
     */
    @Test
    fun `abandoning a window ends it cold in every kind`() {
        run {
            val (p, _, f) = steadyGraphic(256)
            assertTrue(p.beginFadeOut())
            f.feed(300, dc)
            assertFalse(p.isRetireDue)
            p.abandonWindow()
            assertTrue("a fade to dry is retire-due", p.isRetireDue)
        }
        run {
            val (p, _) = newEq()
            p.configure(graphicBands, 0f, 0f, EqMode.GRAPHIC)
            assertTrue(p.declareColdFadeIn())
            eqFeeder(p, 100).feed(300, dc)
            assertTrue(p.isBusy)
            p.abandonWindow()
            assertFalse(p.isBusy)
            assertFalse(p.isRetireDue)
        }
        run {
            val (p, ops, f) = steadyGraphic(441, settle = 6000)
            val old = ops.states.keys.first()
            assertTrue(p.commitEdit(p.prepareEdit(cfg(EqMode.GRAPHIC), live = true) ?: error("flip")))
            f.feed(441, dc)
            assertTrue(p.isBusy)
            p.abandonWindow()
            assertFalse(p.isBusy)
            p.reapRetiredForms()
            assertEquals(listOf(old), ops.destroyed)
            p.abandonWindow()  // idle: nothing changes
            assertFalse(p.isBusy)
            assertFalse(p.isRetireDue)
        }
        run {
            val cp = ConvolverProcessor(44100, 2, 1024, ir(), FakeConvOps(1024))
            val f = convFeeder(cp, 480)
            f.feed(3000, dc)
            assertTrue(cp.beginFadeOut())
            f.feed(480, dc)
            assertFalse(cp.isRetireDue)
            cp.abandonWindow()
            assertTrue(cp.isRetireDue)
        }
        run {
            val cp = ConvolverProcessor(44100, 2, 1024, ir(), FakeConvOps(1024))
            cp.declareColdFadeIn()
            convFeeder(cp, 480).feed(500, dc)
            assertTrue(cp.isBusy)
            cp.abandonWindow()
            assertFalse(cp.isBusy)
            assertFalse(cp.isRetireDue)
        }
        run {
            val cops = FakeConvOps(1024)
            val cp = ConvolverProcessor(44100, 2, 1024, ir(), cops)
            val f = convFeeder(cp, 441)
            f.feed(6000, dc)
            val old = cops.created.first()
            assertTrue(cp.commitFlip(cp.prepareFlip(ir()) ?: error("flip")))
            f.feed(441, dc)
            assertTrue(cp.isBusy)
            cp.abandonWindow()
            assertFalse(cp.isBusy)
            cp.reapRetiredForms()
            assertEquals(listOf(old), cops.destroyed)
            val g = convFeeder(cp, 480)
            g.feed(4000, dc)
            assertEquals("the stage carries on after the abandonment", 1f, g.out.last(), 0f)
        }
    }

    /**
     * TA1 (what tested): the graveyard never overwrites a live handle (13.43 P2-a). Two flips complete back to back with NO reap between them (both incoming states prepared first): both old primaries are parked, and one
     *   reapRetiredForms destroys BOTH, each exactly once (the pre-cure `graveyard.set(old)` kept only the last and leaked the first). The same for the room.
     * TA2 (user-observable): no native memory leaks when two edits land before the watcher's poll.
     * TA3 (semantics): the Scrutator-Primus P2-a at EqProcessor promoteIncoming.
     */
    @Test
    fun `two flips completing before a reap park both old states`() {
        val (p, ops) = newEq()
        p.configure(graphicBands, 0f, 0f, EqMode.PARAMETRIC)
        val f = eqFeeder(p, 441)
        f.feed(6000, dc)
        val first = ops.states.keys.first()
        val a = p.prepareEdit(cfg(EqMode.GRAPHIC), live = true) ?: error("flip")
        val b = p.prepareEdit(cfg(EqMode.GRAPHIC), live = true) ?: error("flip")
        assertTrue(p.commitEdit(a))
        f.feed(8000, dc)
        assertFalse(p.isBusy)
        assertTrue(p.commitEdit(b))
        f.feed(8000, dc)
        assertFalse(p.isBusy)
        assertTrue("nothing freed on the pacing thread", ops.destroyed.isEmpty())
        p.reapRetiredForms()
        assertEquals(setOf(first, (a as EqPrepared.Incoming).handle), ops.destroyed.toSet())
        assertEquals(2, ops.destroyed.size)
        val cops = FakeConvOps(1024)
        val cp = ConvolverProcessor(44100, 2, 1024, ir(), cops)
        val cf = convFeeder(cp, 441)
        cf.feed(6000, dc)
        val k1 = cp.prepareFlip(ir()) ?: error("flip")
        val k2 = cp.prepareFlip(ir()) ?: error("flip")
        assertTrue(cp.commitFlip(k1))
        cf.feed(8000, dc)
        assertTrue(cp.commitFlip(k2))
        cf.feed(8000, dc)
        assertFalse(cp.isBusy)
        assertTrue(cops.destroyed.isEmpty())
        cp.reapRetiredForms()
        assertEquals(setOf(cops.created.first(), k1.handle), cops.destroyed.toSet())
        assertEquals(2, cops.destroyed.size)
    }

    // ------------------------------------------------------------------------------------------------------------------------------
    // 13.43 pre-merge cure proof (Testificator): continuity of the same-geometry FLIP, the convolver warm, the graveyard bound
    // ------------------------------------------------------------------------------------------------------------------------------

    /** A room fake whose forms DIFFER: gain = irData[0]; irData[1] > 0 makes the state a one-pole low-pass with REAL memory (a cold start is visible); warm replays the snapshot through that memory. */
    private inner class GainPoleConvOps : ConvolverNativeOps {
        inner class St(val gain: Float, val alpha: Float) { val y = FloatArray(2) }
        val states = HashMap<Long, St>()
        val destroyed = ArrayList<Long>()
        val created = ArrayList<Long>()
        val warmCalls = ArrayList<Long>()
        var warmResult: Int? = null
        private var counter = 0L
        override fun create(sampleRateHz: Int, channelCount: Int, blockSize: Int, irData: FloatArray, irTaps: Int, irChannels: Int): Long {
            val h = negBase + (++counter)
            states[h] = St(irData[0], irData[1]); created.add(h)
            return h
        }
        override fun destroy(handle: Long) { destroyed.add(handle) }
        private fun run(s: St, buffer: FloatArray, frames: Int, emit: Boolean) {
            for (i in 0 until frames * 2) {
                val c = i and 1
                val v = if (s.alpha > 0f) { s.y[c] += s.alpha * (buffer[i] - s.y[c]); s.y[c] } else buffer[i]
                if (emit) buffer[i] = v * s.gain
            }
        }
        override fun process(handle: Long, buffer: FloatArray, frames: Int) = run(states.getValue(handle), buffer, frames, true)
        override fun reset(handle: Long) { states.getValue(handle).y.fill(0f) }
        override fun partitionCount(handle: Long) = 4
        override fun peakIrGainDb(handle: Long) = 0f
        override fun warmFromHistory(handle: Long, interleaved: FloatArray, frames: Int, maxUnits: Int): Int {
            warmCalls.add(handle)
            warmResult?.let { return it }
            val s = states.getValue(handle)
            s.y.fill(0f)
            run(s, interleaved.copyOf(frames * 2), frames, false)
            return 0
        }
    }

    private fun irG(gain: Float, alpha: Float = 0f, taps: Int = 64): ConvolverIr =
        ConvolverIr(FloatArray(taps).also { it[0] = gain; it[1] = alpha }, taps, 1, 44100, 44100, 0f, "g$gain", null, FloatArray(taps))

    /** The crossfade-law check: out = (1 - r) g1 + r g2, r in [0,1], never decreasing, no per-frame step above [maxStep], reaching 1, no frame below 0.75 of the lower form. Null = continuous. */
    private fun continuityViolation(out: List<Float>, from: Int, g1: Float, g2: Float, maxStep: Float = 1f / 200f): String? {
        var prev = (out[from - 1] - g1) / (g2 - g1)
        if (kotlin.math.abs(prev) > 0.001f) return "not on the old form before the commit: r=$prev"
        var peak = prev
        for (i in from until out.size) {
            val r = (out[i] - g1) / (g2 - g1)
            if (r < -0.01f || r > 1.01f) return "r=$r outside [0,1] at $i (overshoot or hole)"
            if (r < peak - 0.005f) return "r fell back from $peak to $r at $i"
            if (kotlin.math.abs(r - prev) > maxStep) return "a STEP of ${kotlin.math.abs(r - prev)} at $i"
            if (out[i] < 0.75f * minOf(g1, g2)) return "content weight below 0.75 at $i"
            prev = r; peak = kotlin.math.max(peak, r)
        }
        return if (kotlin.math.abs(prev - 1f) > 0.001f) "never reached the new form: r=$prev" else null
    }

    /**
     * TA1 (what tested): STEP-FREE CONTINUITY of the same-geometry flip with an old and a NEW form that really DIFFER (room IR gain 1.0 to 0.5 and 0.5 to 1.0; graphic EQ 6 dB to 3 dB and 3 dB to 6 dB; steady DC): from
     *   the commit on, out = (1 - r) old + r new with r in [0,1] never decreasing, no per-frame step of r above 1/200 (the window is at least 10 ms), no frame below 0.75 of the lower form (the content weight; no silent or cut
     *   frame), ending exactly on the new form. REVERT CHECK (executed, production untouched): the same checker is run on the series a HARD COMMIT yields (the old form to the commit frame, the new form from it: a fake that
     *   switches instantly) and MUST report a STEP; a production flip reverted to the pre-cure kernel switch would produce exactly that series, and this test would fail on the real run above.
     * TA2 (user-observable): moving a graphic-EQ slider or swapping the room file while music plays gives no click, no dropout and no zipper step: the curves are joined through a crossfade.
     * TA3 (semantics): campaign 13.43 P1-2 (a same-geometry live change is a warm flip through the StageCrossfader, never a hard commit; window clamp(4 x max tails, 10-150 ms); minimum content weight 0.75).
     */
    @Test
    fun `a same geometry flip tracks the crossfade of old and new and a hard commit would step`() {
        for ((a, b) in listOf(1f to 0.5f, 0.5f to 1f)) {
            val cp = ConvolverProcessor(44100, 2, 1024, irG(a), GainPoleConvOps())
            val f = convFeeder(cp, 441)
            f.feed(6000, dc)
            assertTrue(cp.commitFlip(cp.prepareFlip(irG(b)) ?: error("flip")))
            val from = f.out.size
            f.feed(8000, dc)
            assertFalse(cp.isBusy)
            assertNull("room $a to $b", continuityViolation(f.out, from, a, b))
        }
        for ((db1, db2) in listOf(6f to 3f, 3f to 6f)) {
            val (p, ops) = newEq()
            ops.gainByBand = true
            val g1 = Math.pow(10.0, db1 / 20.0).toFloat()
            val g2 = Math.pow(10.0, db2 / 20.0).toFloat()
            fun cfgDb(db: Float) = EqConfiguration(mode = EqMode.GRAPHIC, bands = listOf(BiquadBand(1000f, db, 1f, FilterType.PEAK)), enabled = true, preampDb = 0f, userHeadroomDb = 0f)
            p.configure(cfgDb(db1).bands, 0f, 0f, EqMode.GRAPHIC)
            assertTrue(p.declareColdFadeIn())
            val f = eqFeeder(p, 441)
            f.feed(6000, dc)
            assertTrue(p.commitEdit(p.prepareEdit(cfgDb(db2), live = true) ?: error("flip")))
            val from = f.out.size
            f.feed(8000, dc)
            assertFalse(p.isBusy)
            assertNull("EQ $db1 dB to $db2 dB", continuityViolation(f.out, from, g1, g2))
        }
        val hard = List(3000) { 1f } + List(3000) { 0.5f }
        val verdict = continuityViolation(hard, 3000, 1f, 0.5f)
        assertTrue("the continuity check must FAIL on a hard commit: $verdict", verdict != null && verdict.contains("STEP"))
    }

    /**
     * TA1 (what tested): the ROOM FLIP WARM against a REFERENCE. The fake room is a one-pole low-pass (alpha 0.0005, time constant 2,000 frames) with real memory; the stage runs 80,000 frames (more than the 69,632-frame
     *   history ring) of a slow tone, an IR swap to the same filter is committed, 20,000 frames follow. With the ring FULL the warm fill replays it into the incoming state, so for EVERY frame from the commit on the output is
     *   within 1e-4 of a FRESH reference one-pole fed the whole input and delayed by the rebuffering block (1,024 frames), and warmFellCold is false. POSITIVE CONTROL: with the native warm failing (-1) the flip starts cold, is
     *   declared, and the same measure deviates by more than 0.05 (the bound can fail). With NO history (a seek cleared the ring, then one read of 100 frames, fewer than the incoming 5,000 taps) the flip is DECLARED cold and the
     *   warm fill is never called.
     * TA2 (user-observable): replacing the room file mid-song joins the new room with its filter memory already in place; no swell or dip while the new correction rings up.
     * TA3 (semantics): campaign 13.43 P1-2 (warm from the InputRing, then catch-up) and arch.DSP.1(a)(iii) (a start with no history is declared, never silent).
     */
    @Test
    fun `a room flip with a full ring matches a fresh reference and with no history is declared cold`() {
        val alpha = 0.0005f
        fun run(failWarm: Boolean): Triple<List<Float>, ConvolverProcessor, GainPoleConvOps> {
            val ops = GainPoleConvOps().also { if (failWarm) it.warmResult = -1 }
            val cp = ConvolverProcessor(44100, 2, 1024, irG(1f, alpha), ops)
            val f = convFeeder(cp, 441)
            f.feed(80000, slow)
            assertTrue(cp.commitFlip(cp.prepareFlip(irG(1f, alpha)) ?: error("flip")))
            f.feed(20000, slow)
            assertFalse(cp.isBusy)
            return Triple(f.out, cp, ops)
        }
        fun worst(out: List<Float>): Float {
            val ref = iirReference(alpha, slow, out.size)
            var w = 0f
            for (i in 80000 until out.size) w = kotlin.math.max(w, kotlin.math.abs(out[i] - ref[i - 1024]))
            return w
        }
        val (out, cp, ops) = run(false)
        assertFalse("a full ring is warm", cp.warmFellCold)
        assertEquals(1, ops.warmCalls.size)
        assertTrue("warm flip deviation from the fresh reference ${worst(out)}", worst(out) < 1e-4f)
        val (coldOut, coldCp, _) = run(true)
        assertTrue("a failed warm is declared cold", coldCp.warmFellCold)
        assertTrue("positive control: the cold start deviates by ${worst(coldOut)}", worst(coldOut) > 0.05f)
        val nops = GainPoleConvOps()
        val ncp = ConvolverProcessor(44100, 2, 1024, irG(1f, alpha), nops)
        val nf = convFeeder(ncp, 100)
        nf.feed(3000, slow)
        ncp.resetState()
        assertTrue(ncp.commitFlip(ncp.prepareFlip(irG(1f, alpha, taps = 5000)) ?: error("flip")))
        nf.feed(100, slow)
        assertTrue("no history is declared cold", ncp.warmFellCold)
        assertTrue(nops.warmCalls.isEmpty())
        nf.feed(9000, slow)
        assertFalse(ncp.isBusy)
    }

    /**
     * TA1 (what tested): the tail armed DURING the room's warm catch-up (the EQ twin is `an armed tail during the catch-up also holds the window`): a room flip is committed, the first read starts the warm, the tail is
     *   armed and 8,000 frames of a ramp follow: the output is the primary's alone, frame for frame (the ramp delayed by one 1,024-frame block), the processor stays busy and the window never begins; released, the window
     *   runs and completes. (Seek, resetState and the tail held from before the commit are `a room flip ends at a seek and waits out an armed tail`.)
     * TA2 (user-observable): no crossfade starts in the last block of a track, also for a room change already warming when the track reached its end.
     * TA3 (semantics): campaign 13.43 P1-2 ("seek, tail hold and resetState behave exactly as for the existing EQ FLIP") and 13.35 H2.
     */
    @Test
    fun `an armed tail during the room catch-up holds the window`() {
        val cp = ConvolverProcessor(44100, 2, 1024, ir(), FakeConvOps(1024))
        val f = convFeeder(cp, 441)
        val ramp: (Int) -> Float = { (it + 1).toFloat() }
        f.feed(6000, ramp)
        assertTrue(cp.commitFlip(cp.prepareFlip(ir()) ?: error("flip")))
        f.feed(441, ramp)
        cp.holdEdges(true)
        f.feed(8000, ramp)
        for (i in 6000 until 14441) assertEquals("armed during the catch-up: the primary alone at $i", (i - 1024 + 1).toFloat(), f.out[i], 0f)
        assertTrue(cp.isBusy)
        cp.holdEdges(false)
        f.feed(9000, ramp)
        assertFalse("released: the flip ran and completed", cp.isBusy)
    }

    /**
     * TA1 (what tested): the 4-slot GRAVEYARD never drops a handle (13.43 P2-a). FIVE flips complete with NO reap between them (all five incoming states prepared first, since a prepare reaps): the old primaries are the
     *   original handle and the first four incoming states; the first four park in the four slots, the FIFTH finds every slot taken and is freed at once (never overwriting a parked one), so before any reap exactly one
     *   destroy is counted; one reapRetiredForms frees the rest. Result: all five old handles are destroyed EXACTLY once each (no duplicate, none missing) and the live last state is untouched. EQ and room.
     * TA2 (user-observable): a burst of edits that outruns the watcher's poll never leaks native memory nor frees a state twice.
     * TA3 (semantics): campaign 13.43 P2-a (a 4-slot graveyard with bury(), which never overwrites).
     */
    @Test
    fun `five flips with no reap destroy every old handle exactly once`() {
        val (p, ops) = newEq()
        p.configure(graphicBands, 0f, 0f, EqMode.PARAMETRIC)
        val f = eqFeeder(p, 441)
        f.feed(6000, dc)
        val first = ops.states.keys.first()
        val prepared = List(5) { p.prepareEdit(cfg(EqMode.GRAPHIC), live = true) ?: error("flip") }
        for (k in prepared) {
            assertTrue(p.commitEdit(k))
            f.feed(8000, dc)
            assertFalse(p.isBusy)
        }
        assertEquals("only the fifth burial was freed at once", 1, ops.destroyed.size)
        p.reapRetiredForms()
        val expected = listOf(first) + prepared.take(4).map { (it as EqPrepared.Incoming).handle }
        assertEquals("every old handle destroyed", expected.toSet(), ops.destroyed.toSet())
        assertEquals("each exactly once", 5, ops.destroyed.size)
        assertTrue("the live state is untouched", (prepared[4] as EqPrepared.Incoming).handle !in ops.destroyed)
        val cops = FakeConvOps(1024)
        val cp = ConvolverProcessor(44100, 2, 1024, ir(), cops)
        val cf = convFeeder(cp, 441)
        cf.feed(6000, dc)
        val ks = List(5) { cp.prepareFlip(ir()) ?: error("flip") }
        for (k in ks) {
            assertTrue(cp.commitFlip(k))
            cf.feed(8000, dc)
            assertFalse(cp.isBusy)
        }
        assertEquals(1, cops.destroyed.size)
        cp.reapRetiredForms()
        assertEquals((listOf(cops.created.first()) + ks.take(4).map { it.handle }).toSet(), cops.destroyed.toSet())
        assertEquals(5, cops.destroyed.size)
        assertTrue(ks[4].handle !in cops.destroyed)
    }

    // ------------------------------------------------------------------------------------------------------------------------------
    // 13.43 P1-1 through the REAL DspChainManager (Logis P1 on proof shape): entrypoint -> watcher -> abandonWindow -> retire / settle
    // ------------------------------------------------------------------------------------------------------------------------------

    private fun unsafeSession(): com.voxmachinaaudio.player.engine.session.PacedStreamingSession {
        val f = sun.misc.Unsafe::class.java.getDeclaredField("theUnsafe").also { it.isAccessible = true }
        return (f.get(null) as sun.misc.Unsafe).allocateInstance(com.voxmachinaaudio.player.engine.session.PacedStreamingSession::class.java) as com.voxmachinaaudio.player.engine.session.PacedStreamingSession
    }

    private fun waitFor(what: String, ms: Long = 5000, cond: () -> Boolean) {
        val end = System.nanoTime() + ms * 1_000_000
        while (!cond()) {
            if (System.nanoTime() > end) org.junit.Assert.fail("timed out waiting for: $what")
            Thread.sleep(5)
        }
    }

    private fun flag(m: DspChainManager, name: String): Boolean =
        DspChainManager::class.java.getDeclaredField(name).also { it.isAccessible = true }.getBoolean(m)

    private fun setFlag(m: DspChainManager, name: String, v: Boolean) =
        DspChainManager::class.java.getDeclaredField(name).also { it.isAccessible = true }.setBoolean(m, v)

    /**
     * TA1 (what tested): the P1-1 CHAIN through the REAL [DspChainManager] (a TEST-source fake IrResampleDispatcher injected at the constructor seam, a real scope on Dispatchers.Default, the real 20 ms watcher poll, a
     *   controllable `currentSession` lambda over an allocated PacedStreamingSession, processors built through their internal constructors on FakeEqOps / FakeConvOps; every wait polls with a 5 s deadline). (a) EQ: a graphic
     *   edit through updateEqConfiguration becomes a real FLIP window (prepared off-lock, committed under the key, processor busy), a second edit WAITS (eqDeferredWhileBusy true), the session goes null: within the poll the
     *   processor is idle, the flag cleared, the old state reaped; an EQ-off fade-out in flight with the session then nulled is retired (activeEqProcessor null, native destroy after the 500 ms defer) and the published
     *   status is not ACTIVE. (b) ROOM: a fade-out started through setRoomEnabled(false) is retired the same way, and a committed IR flip watched by watchConvolver (private, called by reflection: its public caller builds the
     *   IR off-lock) ends cold, idle, flag cleared, old state reaped. (c) NO SESSION: EQ-off destroys at once (even a stranded cold fade-in) and clears the deferred flag; room-off unlinks at once and clears its flag.
     * TA2 (user-observable): stopping or unplugging in the middle of an EQ or room change leaves no stuck stage, no stale ACTIVE card and no lost edit; the next edit applies.
     * TA3 (semantics): campaign 13.43 P1-1 (DspChainManager applyEqConfigurationLocked, watchEq / watchConvolver, abandonEqWindow / abandonConvolverWindow, fadeOutOrRetireConvolver); the Logis P1 that source-order text is not proof of an integration chain.
     */
    @Test
    fun `a session ending inside a window is ended settled and retired by the real manager`() {
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Default)
        try {
            val fakeResampler = object : IrResampleDispatcher {
                override fun resample(samples: FloatArray, channels: Int, sourceRate: Int, targetRate: Int): FloatArray? = samples
            }
            val noSession = java.util.concurrent.atomic.AtomicReference<com.voxmachinaaudio.player.engine.session.PacedStreamingSession?>(null)
            fun refLive() = java.util.concurrent.atomic.AtomicReference<com.voxmachinaaudio.player.engine.session.PacedStreamingSession?>(unsafeSession())
            fun manager(session: java.util.concurrent.atomic.AtomicReference<com.voxmachinaaudio.player.engine.session.PacedStreamingSession?>, pub: com.voxmachinaaudio.player.audio.diagnostics.EngineDiagnosticsPublisher = com.voxmachinaaudio.player.audio.diagnostics.EngineDiagnosticsPublisher()) =
                DspChainManager(scope, {}, {}, { session.get() }, { com.voxmachinaaudio.player.common.FidelityPolicy.WIDE }, { 2 }, pub, fakeResampler, FakeIrPeakGainMeasurer())
            fun gainCfg(db: Float, enabled: Boolean = true) = EqConfiguration(mode = EqMode.GRAPHIC, bands = listOf(BiquadBand(1000f, db, 1f, FilterType.PEAK)), enabled = enabled, preampDb = 0f, userHeadroomDb = 0f)
            fun steadyEq(): Pair<EqProcessor, FakeEqOps> {
                val (p, ops) = newEq()
                p.configure(gainCfg(6f).bands, 0f, 0f, EqMode.GRAPHIC)
                assertTrue(p.declareColdFadeIn())
                eqFeeder(p, 441).feed(4000, dc)
                assertFalse(p.isBusy)
                return p to ops
            }

            // (a1) EQ flip window, an edit waits, the session ends
            run {
                val ref = refLive()
                val m = manager(ref)
                val (p, ops) = steadyEq()
                val old = ops.states.keys.first()
                m.activeEqProcessor = p
                m.updateEqConfiguration(gainCfg(3f), immediate = true)
                waitFor("the EQ flip window to commit") { p.isBusy }
                m.updateEqConfiguration(gainCfg(9f), immediate = true)
                assertTrue("an edit during the window waits", flag(m, "eqDeferredWhileBusy"))
                ref.set(null)
                waitFor("the abandoned EQ flip to end") { !p.isBusy }
                waitFor("the deferred flag to clear") { !flag(m, "eqDeferredWhileBusy") }
                waitFor("the old state to be reaped") { old in ops.destroyed }
            }
            // (a2) EQ fade-out window, the session ends: retire
            run {
                val ref = refLive()
                val pub = com.voxmachinaaudio.player.audio.diagnostics.EngineDiagnosticsPublisher()
                val m = manager(ref, pub)
                val (p, ops) = steadyEq()
                val handle = ops.states.keys.first()
                m.activeEqProcessor = p
                m.updateEqConfiguration(gainCfg(0f, enabled = false), immediate = true)
                assertTrue("the fade-out window is in flight", p.isBusy && p.isFadingOut)
                m.updateEqConfiguration(gainCfg(6f), immediate = true)
                assertTrue(flag(m, "eqDeferredWhileBusy"))
                ref.set(null)
                waitFor("the abandoned fade-out to retire") { m.activeEqProcessor == null }
                waitFor("the deferred flag to clear") { !flag(m, "eqDeferredWhileBusy") }
                waitFor("the native destroy after the 500 ms defer") { handle in ops.destroyed }
                assertTrue("no stale ACTIVE status", pub.diagnostics.value.eqStatus != com.voxmachinaaudio.player.audio.diagnostics.EqStatus.ACTIVE)
            }
            // (b1) room fade-out window, the session ends
            run {
                val ref = refLive()
                val m = manager(ref)
                val cp = ConvolverProcessor(44100, 2, 1024, ir(), FakeConvOps(1024))
                convFeeder(cp, 441).feed(6000, dc)
                m.activeConvolverProcessor = cp
                m.setRoomEnabled(false)  // the delta act: the intent's switch goes off and the reconcile runs (Rite of the Held Room)
                assertTrue("the room fade-out is in flight", cp.isBusy && cp.isFadingOut)
                setFlag(m, "convDeferredWhileBusy", true)
                ref.set(null)
                waitFor("the abandoned room fade-out to retire") { m.activeConvolverProcessor == null }
                waitFor("the deferred flag to clear") { !flag(m, "convDeferredWhileBusy") }
                waitFor("the room native destroy after the defer") { cp.isDestroyed }
            }
            // (b2) room flip window, the session ends
            run {
                val ref = refLive()
                val m = manager(ref)
                val cops = FakeConvOps(1024)
                val cp = ConvolverProcessor(44100, 2, 1024, ir(), cops)
                convFeeder(cp, 441).feed(6000, dc)
                val old = cops.created.first()
                m.activeConvolverProcessor = cp
                assertTrue(cp.commitFlip(cp.prepareFlip(ir()) ?: error("flip")))
                DspChainManager::class.java.getDeclaredMethod("watchConvolver", ConvolverProcessor::class.java).also { it.isAccessible = true }.invoke(m, cp)
                setFlag(m, "convDeferredWhileBusy", true)
                assertTrue(cp.isBusy)
                ref.set(null)
                waitFor("the abandoned room flip to end") { !cp.isBusy }
                waitFor("the deferred flag to clear") { !flag(m, "convDeferredWhileBusy") }
                waitFor("the old room state to be reaped") { old in cops.destroyed }
            }
            // (c) no session: EQ-off and room-off end at once
            run {
                val m = manager(noSession)
                val (p0, ops) = newEq()
                p0.configure(gainCfg(6f).bands, 0f, 0f, EqMode.GRAPHIC)
                assertTrue(p0.declareColdFadeIn())
                assertTrue(p0.isBusy)
                m.activeEqProcessor = p0
                setFlag(m, "eqDeferredWhileBusy", true)
                m.updateEqConfiguration(gainCfg(0f, enabled = false), immediate = true)
                assertTrue("destroyed at once, even stranded", p0.isDestroyed)
                assertEquals(1, ops.destroyed.size)
                assertTrue(m.activeEqProcessor == null)
                assertFalse(flag(m, "eqDeferredWhileBusy"))
                val cp = ConvolverProcessor(44100, 2, 1024, ir(), FakeConvOps(1024))
                cp.declareColdFadeIn()
                m.activeConvolverProcessor = cp
                setFlag(m, "convDeferredWhileBusy", true)
                m.setRoomEnabled(false)  // the delta act: the intent's switch goes off and the reconcile runs (Rite of the Held Room)
                assertTrue(m.activeConvolverProcessor == null)
                assertFalse(flag(m, "convDeferredWhileBusy"))
                waitFor("the room native destroy after the defer") { cp.isDestroyed }
            }
        } finally {
            scope.cancel()
        }
    }
}
