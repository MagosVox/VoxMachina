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

import com.voxmachinaaudio.player.common.CrossfadeWindow
import com.voxmachinaaudio.player.common.StageCrossfader
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Rite of the Anchored Ceiling cure round (the Errant's P2-1, the content cut-off law): the graphic EQ's end-of-stream tail FIGURE, block + the live FIR's
 * taps - 1, driven through the REAL engine [EqProcessor] (its getter, its edge state machine, its crossfader) over a FAKE native layer ([EqNativeOps], the seam
 * StageEdgeFsmTest already uses). The mirror of [ConvolverTailFigureTest].
 *
 * DECLARED SEAM. The native EQ is replaced by [FakeEqOps]: a graphic state reports the native block through `tailFrames` (as eq_get_tail_frames does: the block
 * while graphic, non-flat and with bands; else 0) and the rate tier's tap count through `firTaps` (as eq_get_fir_taps does, whether or not the FIR is live).
 * A fake cannot prove where the native's last nonzero output lands; that is measured against the real native EQ by the host gtest
 * AnchoredCeiling.TheGraphicEqsLastNonzeroOutputLandsBlockPlusTapsMinusOneAfterTheLastInput (measured: +4,351 / +33,023 / +66,559). What is under test here is
 * the processor's arithmetic and its arms. Every expected figure below is hand arithmetic, never read from the getter:
 * block 256, taps 4,096 (44.1 / 48 kHz) -> 256 + 4,096 - 1 = 4,351; block 1,024, taps 65,536 (705.6 / 768 kHz) -> 1,024 + 65,536 - 1 = 66,559.
 * Attestation standard: Doctrine/test_attestation_charter.md.
 */
class EqTailFigureTest {

    /** A delay form (D = the block when graphic-live, the PRIME of D zeros); parametric and flat states are pass-throughs. */
    private class FakeEqOps(val block: Int = 256, val taps: Int = 4_096) : EqNativeOps {
        inner class State {
            var delay = 0
            val q = ArrayDeque<Float>()
            var warmRemaining = -1
        }
        val states = LinkedHashMap<Long, State>()
        private var counter = 0L
        override fun create(maxBands: Int, channelCount: Int, sampleRateHz: Int): Long = (-500L - (++counter)).also { states[it] = State() }
        override fun destroy(handle: Long) { states.remove(handle) }
        override fun configure(handle: Long, frequencies: FloatArray, gainsDb: FloatArray, qValues: FloatArray, filterTypes: IntArray, enabled: BooleanArray, bandCount: Int, preampDb: Float, headroomDb: Float, mode: Int) {
            val s = states.getValue(handle)
            s.delay = if (mode == EqMode.GRAPHIC.ordinal && bandCount > 0 && gainsDb.any { it != 0f }) block else 0
            s.q.clear()
            repeat(s.delay * 2) { s.q.add(0f) }
        }
        override fun process(handle: Long, buffer: FloatArray, sampleCount: Int) {
            val s = states.getValue(handle)
            if (s.delay == 0) return
            for (i in 0 until sampleCount) { s.q.add(buffer[i]); buffer[i] = s.q.removeFirst() }
        }
        override fun resetState(handle: Long) {
            val s = states.getValue(handle)
            s.q.clear()
            repeat(s.delay * 2) { s.q.add(0f) }
        }
        override fun isFlat(handle: Long) = false
        override fun peakGainDb(handle: Long) = 0f
        override fun tailFrames(handle: Long) = states[handle]?.delay ?: 0
        override fun firTaps(handle: Long) = if (handle == 0L) 0 else taps
        override fun prepareGraphicPlan(rate: Int, channels: Int, freqs: FloatArray, gains: FloatArray, qs: FloatArray, types: IntArray, enabled: BooleanArray, count: Int, preampDb: Float, headroomDb: Float): Long = -9L
        override fun planPeakGainDb(plan: Long) = 0f
        override fun freePlan(plan: Long) {}
        override fun commitGraphicPlan(handle: Long, plan: Long, outOld: LongArray): Int { outOld[0] = 0L; return 0 }
        override fun warmFromHistory(handle: Long, interleaved: FloatArray, frames: Int, maxUnits: Int): Int {
            val s = states.getValue(handle)
            if (s.warmRemaining < 0) s.warmRemaining = 8
            s.warmRemaining = maxOf(0, s.warmRemaining - maxUnits)
            val r = s.warmRemaining
            if (r == 0) s.warmRemaining = -1
            return r
        }
    }

    private val bands = listOf(BiquadBand(1000f, 6f, 1f, FilterType.PEAK))
    private val flatBands = listOf(BiquadBand(1000f, 0f, 1f, FilterType.PEAK))
    private fun cfg(mode: EqMode) = EqConfiguration(mode = mode, bands = bands, enabled = true, preampDb = 0f, userHeadroomDb = 0f)

    private fun feed(p: EqProcessor, frames: Int, chunk: Int = 441, each: (() -> Unit)? = null) {
        var left = frames
        while (left > 0) {
            val n = minOf(chunk, left)
            p.process(FloatArray(n * 2) { 1f }, n * 2)
            each?.invoke()
            left -= n
        }
    }

    private fun crossfader(p: EqProcessor): StageCrossfader? =
        EqProcessor::class.java.getDeclaredField("crossfader").also { it.isAccessible = true }.get(p) as StageCrossfader?

    /**
     * TA1 (what tested): the figure's arms on the REAL getter. GRAPHIC with a non-flat table: block 256 + taps 4,096 - 1 = 4,351; the top tier (block 1,024, taps
     *   65,536): 66,559; the figure does not move as the stream plays (4,000 frames fed). PARAMETRIC (same bands): 0. GRAPHIC with a FLAT table (every gain 0 dB): 0.
     *   Reconfigured back to graphic non-flat: 4,351 again. After destroy(): 0. The JVM FALLBACK (the production constructor, no native library): 0 in graphic mode.
     * TA2 (user-observable): with the graphic EQ on, a track's last note rings out through the whole EQ filter; with the EQ parametric or flat, nothing is added.
     * TA3 (semantics): the cure's contract ("block + the live FIR's taps - 1 when the graphic FIR is live; 0 parametric, flat, destroyed, JVM fallback").
     */
    @Test
    fun `the figure is block plus taps minus one when graphic and zero otherwise`() {
        val p = EqProcessor(44_100, FakeEqOps())
        p.configure(bands, 0f, 0f, EqMode.GRAPHIC)
        assertEquals(4_351, p.tailFrames)
        feed(p, 4_000)
        assertEquals("the figure does not move as the stream plays", 4_351, p.tailFrames)
        p.configure(bands, 0f, 0f, EqMode.PARAMETRIC)
        assertEquals("parametric owes no FIR tail", 0, p.tailFrames)
        p.configure(flatBands, 0f, 0f, EqMode.GRAPHIC)
        assertEquals("a flat graphic table puts no FIR in the chain", 0, p.tailFrames)
        p.configure(bands, 0f, 0f, EqMode.GRAPHIC)
        assertEquals(4_351, p.tailFrames)
        p.destroy()
        assertEquals("destroyed", 0, p.tailFrames)

        val top = EqProcessor(768_000, FakeEqOps(block = 1_024, taps = 65_536))
        top.configure(bands, 0f, 0f, EqMode.GRAPHIC)
        assertEquals(66_559, top.tailFrames)
        top.destroy()

        val fallback = EqProcessor(44_100)
        fallback.configure(bands, 0f, 0f, EqMode.GRAPHIC)
        assertEquals("the JVM fallback owes no tail", 0, fallback.tailFrames)
        fallback.destroy()
    }

    /**
     * TA1 (what tested): the WINDOW MAX on a live mode flip (prepareEdit(live = true) + commitEdit), every read sampled with the crossfader's state.
     *   (a) PARAMETRIC -> GRAPHIC (the discriminating direction: the primary reads 0, the incoming 4,351): before the flip 0; while the window runs (crossfader
     *       active) 4,351 is observed; after the window (promoted) 4,351; no value outside {0, 4,351}; and 4,351 is never observed before the window.
     *   (b) GRAPHIC -> PARAMETRIC: before 4,351; during the window 4,351; after the window 0; non-increasing.
     *   (c) a FADE-OUT of a graphic EQ: 4,351 mid-fade, 0 once retire-due.
     * TA2 (user-observable): switching the EQ to graphic in the last moments of a track still plays the new filter's ring-out; switching it off owes it until the fade ends.
     * TA3 (semantics): the cure's contract ("during an engine crossfade window it is the max over outgoing and incoming of that figure"), campaign 13.37 P2.
     */
    @Test
    fun `during a window the figure is the larger of outgoing and incoming`() {
        for (toGraphic in listOf(true, false)) {
            val p = EqProcessor(44_100, FakeEqOps())
            p.configure(bands, 0f, 0f, if (toGraphic) EqMode.PARAMETRIC else EqMode.GRAPHIC)
            feed(p, 6_000)  // more history than the kernel's taps: a warm flip
            val before = if (toGraphic) 0 else 4_351
            assertEquals(before, p.tailFrames)
            assertTrue(p.commitEdit(p.prepareEdit(cfg(if (toGraphic) EqMode.GRAPHIC else EqMode.PARAMETRIC), live = true) ?: error("flip must prepare")))
            val seen = ArrayList<Int>()
            val inWindow = ArrayList<Boolean>()
            var guard = 0
            while (p.isBusy && guard++ < 1_000) feed(p, 100, 100) { seen += p.tailFrames; inWindow += crossfader(p)?.isActive == true }
            assertFalse("the flip completed", p.isBusy)
            val after = if (toGraphic) 4_351 else 0
            assertEquals("after the window the figure is the new form's", after, p.tailFrames)
            assertTrue("only the lawful figures: $seen", seen.all { it == 0 || it == 4_351 })
            assertTrue("the window ran", inWindow.any { it })
            assertTrue("inside the window the figure is the larger form's", seen.indices.filter { inWindow[it] }.all { seen[it] == 4_351 })
            if (toGraphic) {
                val firstWindow = inWindow.indexOf(true)
                assertTrue("before the window the playing parametric form owes nothing", seen.subList(0, firstWindow).all { it == 0 })
            } else {
                assertTrue("shrinking: never rises ($seen)", (listOf(before) + seen).zipWithNext().all { (a, b) -> b <= a })
            }
            p.reapRetiredForms()
            p.destroy()
        }
        val fading = EqProcessor(44_100, FakeEqOps())
        fading.configure(bands, 0f, 0f, EqMode.GRAPHIC)
        feed(fading, 2_000)
        assertTrue(fading.beginFadeOut())
        feed(fading, 100, 100)
        assertFalse("mid-fade", fading.isRetireDue)
        assertEquals(4_351, fading.tailFrames)
        var guard = 0
        while (!fading.isRetireDue && guard++ < 1_000) feed(fading, 441)
        assertTrue(fading.isRetireDue)
        assertEquals("faded to dry", 0, fading.tailFrames)
        fading.destroy()
    }

    /**
     * TA1 (what tested): the COLD FADE-IN window (declareColdFadeIn: the stage fades in from dry, `xf.begin(null, primaryForm)`), the one window arm the max test above does
     *   not reach. A graphic EQ (block 256, taps 4,096) is configured, the cold fade-in declared, and the processor fed in 100-frame chunks, every read of `tailFrames` sampled
     *   with the crossfader's state and the processor's private `incomingForm` (reflection). Asserts: before the first chunk the figure is 4,351; the window ran (crossfader
     *   active on some read); inside the window `incomingForm` is null (the dry side has no form) and every figure read is 4,351 (the PRIMARY is counted, block + taps - 1 =
     *   256 + 4,096 - 1; the dry side adds 0, so the max is the primary's alone, never 0 and never doubled); after the window (not busy) 4,351.
     * TA2 (user-observable): switching the graphic EQ on in the last moments of a track still plays its filter's ring-out whole, though the EQ is still fading in.
     * TA3 (semantics): the cure's contract ("during an engine crossfade window it is the max over outgoing and incoming"; for COLD_FADE_IN the outgoing side is dry: 0);
     *   campaign section 20 docket ("no COLD_FADE_IN case in EqTailFigureTest").
     */
    @Test
    fun `during a cold fade-in the figure is the primary's and the dry side adds nothing`() {
        val p = EqProcessor(44_100, FakeEqOps())
        p.configure(bands, 0f, 0f, EqMode.GRAPHIC)
        assertEquals("before the window", 4_351, p.tailFrames)
        assertTrue("the cold fade-in is declared", p.declareColdFadeIn())
        val incoming = EqProcessor::class.java.getDeclaredField("incomingForm").also { it.isAccessible = true }
        val seen = ArrayList<Int>()
        val inWindow = ArrayList<Boolean>()
        val incomingDuringWindow = ArrayList<Any?>()
        var guard = 0
        while (p.isBusy && guard++ < 1_000) feed(p, 100, 100) {
            val active = crossfader(p)?.isActive == true
            seen += p.tailFrames
            inWindow += active
            if (active) incomingDuringWindow += incoming.get(p)
        }
        assertFalse("the fade-in completed", p.isBusy)
        assertTrue("the window ran", inWindow.any { it })
        assertTrue("the dry side has no form", incomingDuringWindow.all { it == null })
        assertTrue("inside the window the primary is counted: $seen", seen.indices.filter { inWindow[it] }.all { seen[it] == 4_351 })
        assertTrue("every read is the primary's figure: $seen", seen.all { it == 4_351 })
        assertEquals("after the window", 4_351, p.tailFrames)
        p.destroy()
    }

    /**
     * TA1 (what tested): the FORMS' LATENCY is unchanged (NativeForm.tailFrames and primeFrames, which the stage crossfader reads). Read from the REAL crossfader at the
     *   moment its window begins: (a) a COLD flip parametric -> graphic (1,000 frames of history, fewer than the kernel's 4,096 taps, so declared cold): holdFrames =
     *   the incoming prime = the block, 256 (not 4,351), and length = framesForContentFloor = clamp(4 x max(0, 256)) at 44.1 kHz = clamp(1,024, 441..6,615) = 1,024
     *   (were the forms' figure block + taps - 1 it would be clamp(17,404) = 6,615); (b) a WARM flip parametric -> graphic (6,000 frames of history): length 1,024,
     *   hold within 0..256 (what of the one-block prime the catch-up left; never the 4,351 figure); (c) a fade-out of a graphic EQ: length 1,024. Cross-checked against CrossfadeWindow.framesForContentFloor(0, 256, 44,100).
     *   And as text: NativeForm's `tailFrames` is `ops.tailFrames(handle)` and its `primeFrames` `ops.tailFrames(handle) - drained`.
     * TA2 (user-observable): an EQ edit mid-song crossfades exactly as before the cure (10-23 ms at 44.1 kHz), never stretched to the ceiling.
     * TA3 (semantics): the cure's contract ("the forms' latency ... is UNCHANGED"); campaign 13.39 P0 / P1-A (prime hold, content-floor window).
     */
    @Test
    fun `the forms' latency the crossfader reads is unchanged`() {
        assertEquals(1_024, CrossfadeWindow.framesForContentFloor(0, 256, 44_100))
        for (history in listOf(1_000, 6_000)) {
            val p = EqProcessor(44_100, FakeEqOps())
            p.configure(bands, 0f, 0f, EqMode.PARAMETRIC)
            feed(p, history)
            assertTrue(p.commitEdit(p.prepareEdit(cfg(EqMode.GRAPHIC), live = true) ?: error("flip must prepare")))
            var guard = 0
            while (crossfader(p)?.isActive != true && guard++ < 1_000) feed(p, 10, 10)
            val xf = crossfader(p)!!
            assertTrue("the window began", xf.isActive)
            assertEquals("ramp length, history $history", 1_024, xf.length)
            if (history < 4_096) assertEquals("cold: the prime hold is the whole block", 256, xf.holdFrames)
            else assertTrue("warm: the hold is what of the block the catch-up left, at most one block (${xf.holdFrames})", xf.holdFrames in 0..256)
            p.destroy()
        }
        val f = EqProcessor(44_100, FakeEqOps())
        f.configure(bands, 0f, 0f, EqMode.GRAPHIC)
        feed(f, 2_000)
        assertTrue(f.beginFadeOut())
        feed(f, 10, 10)
        assertEquals(1_024, crossfader(f)!!.length)
        f.destroy()

        val src = listOf(File("src/main/java/com/voxmachinaaudio/player/engine/dsp/EqProcessor.kt"), File("app/src/main/java/com/voxmachinaaudio/player/engine/dsp/EqProcessor.kt"))
            .first { it.exists() }.readText().replace("\r\n", "\n")
        assertTrue("NativeForm.tailFrames stays the native block", src.contains("override val tailFrames: Int get() = ops.tailFrames(handle)"))
        assertTrue("NativeForm.primeFrames stays the block less what drained", src.contains("override val primeFrames: Int get() = maxOf(0, ops.tailFrames(handle) - drained)"))
    }
}
