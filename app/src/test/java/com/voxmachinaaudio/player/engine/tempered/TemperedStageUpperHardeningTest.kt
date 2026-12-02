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

package com.voxmachinaaudio.player.engine.tempered

import com.voxmachinaaudio.player.audio.assay.AssayCascade
import com.voxmachinaaudio.player.audio.assay.ButterworthDesign
import com.voxmachinaaudio.player.audio.tempered.TemperedConstants
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sin

/**
 * The fourth term's stage hardening (Basshead's Coda G2, the Concillium cure wave): the high-pass state's subnormal flush on every chunk the term ran in, the tail at a zero-pole session, and the
 * from-rest seed of the term's filter.
 *
 * The resolution is hand-built: `a = k = σ = 0`, `H = 1`, `g = 0.5`, so the stage's output is exactly `x + g·HP1(x)` and the term is the only filter in play.
 */
class TemperedStageUpperHardeningTest : TemperedStageTestBase() {

    private val g = 0.5
    private val lsb = 1.0 / (1 shl 23)

    private fun termOnly() = tempered(0.0, 0.0, 0.0, 1.0, null, 0.0).copy(upperGain = g)

    private fun hpCascade(fs: Int) = AssayCascade(ButterworthDesign.highPass(1, TemperedConstants.UPPER_CORNER_HZ, fs))

    /** The term's own states: [TemperedProcessor.filterStatesForTest] appends HP1's `x1`, `y1` per channel LAST (two channels: the final four). */
    private fun hpStates(p: TemperedProcessor): DoubleArray = p.filterStatesForTest().let { it.copyOfRange(it.size - 4, it.size) }

    private fun assertNeverSubnormal(name: String, states: DoubleArray) {
        for (s in states) assertTrue("$name: an HP1 state of magnitude $s sits in (0, 1e-30)", s == 0.0 || abs(s) >= 1e-30)
    }

    /**
     * TA1: with the term in force at 44.1 kHz, stereo, in the heretical lane's 4096-frame chunks: (i) a 50-frame 8 kHz burst, then a held constant of −1 LSB (HP1's step response decays through the subnormal
     *   range to a fixed point that never reaches 0 without a flush), and (ii) a burst then exact silence in ONE long chunk, then more silent chunks; asserts that within 3 chunks, and in every chunk after, every
     *   HP1 state of [TemperedProcessor.filterStatesForTest] is exactly 0.0 or of magnitude at least 1e-30, and that the output differs from an unflushed double-precision reference chain by less than 1e-30 per sample.
     * TA2: a long quiet passage or a silent tail after treble content does not make the stage slow (subnormal arithmetic costs real time per sample on the pacing thread, and a glitch there is a dropout).
     * TA3: the stage's flush contract (`flushSubnormals`: states under 1e-30 are set to 0), campaign doc §12 ("its own path in `flushSubnormals`, `filterStatesForTest`").
     */
    @Test
    fun `with the term active the HP1 state never sits subnormal, on a held constant and on a burst then silence in one long chunk`() {
        val fs = 44_100
        val chunk = 4_096
        for (case in 0..1) {
            val frames = chunk * 6
            val x = FloatArray(frames * 2)
            for (i in 0 until frames) for (c in 0 until 2) {
                x[2 * i + c] = when {
                    i < 50 -> (0.5 * sin(2.0 * PI * 8_000.0 * i / fs)).toFloat()
                    case == 0 -> (-lsb).toFloat()
                    i < 512 && case == 1 -> (0.3 * sin(2.0 * PI * 9_000.0 * i / fs)).toFloat()
                    else -> 0f
                }
            }
            val hp = Array(2) { hpCascade(fs) }
            val ref = FloatArray(x.size)
            for (i in 0 until frames) for (c in 0 until 2) {
                val s = x[2 * i + c].toDouble()
                ref[2 * i + c] = (s + g * hp[c].process(s)).toFloat()
            }
            val stage = TemperedProcessor(2, fs).apply { reset(termOnly(), fromRest = true, trackFrame = 0L) }
            var worst = 0.0
            for (ch in 0 until 6) {
                val buf = x.copyOfRange(ch * chunk * 2, (ch + 1) * chunk * 2)
                stage.process(buf, chunk)
                for (i in buf.indices) worst = max(worst, abs((buf[i] - ref[ch * chunk * 2 + i]).toDouble()))
                if (ch >= 2) assertNeverSubnormal("case $case chunk $ch", hpStates(stage))
            }
            assertTrue("case $case: the output differs from the unflushed reference by under 1e-30 per sample (worst $worst)", worst < 1e-30)
        }
    }

    /**
     * TA1: at session rates 8, 11.025, 12, 16 and 22.05 kHz (at 12 kHz HP1's pole is exactly 0, so a last non-zero input leaves one frame of ring-out and no more), a mono stage fed `0.8·f`
     *   content with no low band (`a = k = σ = 0`, only the term in force) and then 0, 1, 2 or 5 frames of silence reports `tailFrames` at least the actual ring-out walked to one 24-bit LSB (zeros through the
     *   stage, the last frame whose output exceeds the LSB), and, where the ring-out is non-zero, a tail above 0.
     * TA2: the end of a track that ends on treble plays its last frames, whatever the session rate; none is cut at a 12 kHz session.
     * TA3: `TemperedProcessor.tailFrames` "never under" (§5.3b "flushed, never dropped"); the existing `TemperedStageTailsTest` method.
     */
    @Test
    fun `the tail covers HP1's ring-out at 8, 11_025, 12, 16 and 22_05 kHz, a zero pole included`() {
        for (fs in intArrayOf(8_000, 11_025, 12_000, 16_000, 22_050)) {
            for (silence in intArrayOf(0, 1, 2, 5)) {
                val proc = TemperedProcessor(1, fs).apply { reset(termOnly(), fromRest = true, trackFrame = 0L) }
                val n = fs / 10
                val x = FloatArray(n + silence) { i -> if (i < n) (0.5 * sin(2.0 * PI * 0.4 * fs * i / fs + 0.5)).toFloat() else 0f }
                assertTrue("fs=$fs: the last sample of the tone is non-zero", abs(x[n - 1]) > 0.05f)
                proc.process(x, x.size)
                val tail = proc.tailFrames
                var walked = 0
                var last = -1
                val total = tail + 4_096
                while (walked < total) {
                    val m = minOf(1_024, total - walked)
                    val block = FloatArray(m)
                    proc.process(block, m)
                    for (i in 0 until m) if (abs(block[i].toDouble()) > lsb) last = walked + i
                    walked += m
                }
                val walk = last + 1
                assertTrue("fs=$fs silence=$silence: the ring-out ($walk frames) is within the declared tail ($tail)", walk <= tail)
                if (silence == 0) assertTrue("fs=$fs: a ring-out is owed straight after the tone ($walk frames)", walk > 0 && tail > 0)
            }
        }
    }

    /**
     * TA1: a from-rest reset on a signal whose first sample is far from 0 (`x = 0.6 + 0.1·sin(2π·5 kHz·t)`, first sample 0.6): the term's contribution to the output (the stage's output minus the same resolution
     *   with `g = 0`) is 0 at the first frame, and over the first 200 frames equals `g·HP1(x)` worked in the test with the filter primed on a held 0.6 (the prehistory held at `x[0]`, so HP1's state is the steady one for
     *   a constant and its output a function of the 5 kHz part only); a mid-track reset on the same signal still starts the term cold and fades it in (its first-frame contribution is at most the ramp's first
     *   increment of the cold `g·HP1`, and not 0 before the ramp).
     * TA2: a joined track that begins at a non-zero level (a DC offset, a loud first sample) does not receive a step from the treble raise: the raise carries no start-up click.
     * TA3: campaign doc §12 ("a cold `HP1` in `base` clicks and breaks the bound"; the term's own seed at a from-rest reset), I1/I3.
     */
    @Test
    fun `a from-rest reset seeds HP1 with the first sample, so the term contributes nothing at frame 0 and no step`() {
        val fs = 48_000
        val frames = 2_000
        val x = FloatArray(frames * 2) { i -> (0.6 + 0.1 * sin(2.0 * PI * 5_000.0 * (i / 2) / fs)).toFloat() }
        val withTerm = termOnly()
        val without = withTerm.copy(upperGain = 0.0)
        val y1 = x.copyOf()
        TemperedProcessor(2, fs).apply { reset(withTerm, fromRest = true, trackFrame = 0L) }.process(y1, frames)
        val y0 = x.copyOf()
        TemperedProcessor(2, fs).apply { reset(without, fromRest = true, trackFrame = 0L) }.process(y0, frames)
        assertEquals("the term's contribution at frame 0, channel 0", 0.0, (y1[0] - y0[0]).toDouble(), 1e-9)
        assertEquals("the term's contribution at frame 0, channel 1", 0.0, (y1[1] - y0[1]).toDouble(), 1e-9)
        // The reference: HP1 primed on the held first sample (its steady state for a constant is output 0), then run over the signal.
        val hp = Array(2) { hpCascade(fs) }
        for (c in 0 until 2) repeat(20_000) { hp[c].process(x[c].toDouble()) }
        var worst = 0.0
        var largest = 0.0
        for (i in 0 until 200) for (c in 0 until 2) {
            val expected = g * hp[c].process(x[2 * i + c].toDouble())
            worst = max(worst, abs((y1[2 * i + c] - y0[2 * i + c]) - expected))
            largest = max(largest, abs(expected))
        }
        println("TemperedStageUpperHardeningTest seed: worst difference from the primed reference $worst; the term's largest contribution in the first 200 frames $largest")
        assertTrue("the term follows the primed reference (worst $worst)", worst <= 2e-6)
        assertTrue("the term's contribution has no start-up step: largest $largest, at most g·0.1 plus rounding", largest <= g * 0.1 + 1e-6)
        // Mid-track: cold HP1, faded in by tier 1's ramp: the first frame's contribution is the ramp's first increment of the cold term, and not zero before the ramp (a = 0, so the ramp is the term's alone).
        val fade = com.voxmachinaaudio.player.common.CrossfadeWindow.clampFrames(0L, fs)
        val m1 = x.copyOf()
        TemperedProcessor(2, fs).apply { reset(withTerm, fromRest = false, trackFrame = 500L) }.process(m1, frames)
        val cold = hpCascade(fs).process(x[0].toDouble())
        val expectedFirst = g * cold * (0.5 / fade)
        assertEquals("mid-track: the cold term enters at the ramp's first increment", expectedFirst, (m1[0] - x[0]).toDouble(), 2e-6)
        assertTrue("mid-track: the cold term is not zero at frame 0, so the seed is not applied (|term| ${abs(expectedFirst)})", abs(expectedFirst) > 1e-4)
    }
}
