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

package com.voxmachinaaudio.player.audio.assay

import com.voxmachinaaudio.player.audio.tempered.SubOctaveSynthesiser
import com.voxmachinaaudio.player.audio.tempered.TemperedConstants
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.sin

/**
 * The modal bound on a Direct Form I cascade's zero-input response from its live state ([ZeroInputDecay]; Basshead's
 * Benediction G3b, "Size from live state").
 *
 * TA1: on tier 2's source band, the divider's two composite fronts (the source band then each all-pass branch, a biquad of
 * two distinct real poles: the all-pass is read modally like any second-order section) and post-filter at every admissible
 * corner across the family rates, driven by tones and then left to ring, `Σ_k |γ_k|·r_k^n` is never below the actual response at any frame, and the frames it declares
 * until the response stays below one 24-bit LSB cover the walked ring-out and do not exceed it grossly; a first-order
 * section (the stage's `LP1`) is read exactly; a cascade at rest declares nothing; a pure-FIR section returns −1 (the
 * caller walks) rather than being skipped as if it owed nothing.
 * TA2: what the end-of-queue flush is told the stage owes is what the stage holds, never less.
 * TA3: the bound at or above the response within 1e-6 relative plus 1e-15 (the walk's own double round-off: a DF1
 * recursion on poles within 1e-5 of the circle at 384 kHz drifts by about 2e-9 of its value by frame 1.5 M, which
 * is 4e-15 absolute at that amplitude); declared ≥ walk; declared ≤ 1.5 × walk.
 */
class ZeroInputDecayTest {

    private fun drive(cascade: AssayCascade, fs: Int, tones: DoubleArray, seconds: Double) {
        val n = (seconds * fs).toInt()
        for (i in 0 until n) {
            val t = i.toDouble() / fs
            var v = 0.0
            for ((k, f) in tones.withIndex()) v += 0.4 * sin(2.0 * PI * f * t + 0.3 * k)
            cascade.process(v)
        }
    }

    private fun check(name: String, cascade: AssayCascade, decay: ZeroInputDecay, fs: Int, report: StringBuilder) {
        assertTrue("$name: modes read", decay.modes(cascade) > 0)
        val declared = decay.framesUntilBelow(LSB)
        val n = declared + fs
        var walk = 0
        var worstRatio = 0.0
        for (i in 0 until n) {
            val y = abs(cascade.process(0.0))
            var bound = 0.0
            for (k in 0 until decay.count) bound += decay.amplitude[k] * decay.radius[k].pow(i.toDouble())
            if (y > LSB) walk = i + 1
            assertTrue("$name: the bound holds at frame $i: |y| $y > bound $bound", y <= bound * (1.0 + 1e-6) + 1e-15)
            if (y > 1e-12) worstRatio = max(worstRatio, y / bound)
        }
        assertTrue("$name: declared $declared covers the walk $walk", declared >= walk)
        assertTrue("$name: declared $declared is not grossly over the walk $walk", declared <= 1.5 * walk + 16)
        report.append(" $name walk=$walk declared=$declared tightness=${"%.3f".format(worstRatio)};")
    }

    @Test
    fun `the modal bound covers the ring-out of the source band and the post-filter at every corner and rate`() {
        val report = StringBuilder()
        for (fs in intArrayOf(8_000, 44_100, 48_000, 96_000, 192_000, 384_000, 768_000)) {
            for (corner in TemperedConstants.ADMISSIBLE_CORNERS_HZ) {
                val synth = SubOctaveSynthesiser(corner, fs)
                val decay = ZeroInputDecay(max(synth.frontI.size, synth.postSections.size))
                val source = AssayCascade(synth.sourceSections)
                drive(source, fs, doubleArrayOf(80.0, 1.7 * corner, 2.0 * corner), 0.5)
                check("src fs=$fs corner=$corner", source, decay, fs, if (fs == 44_100) report else StringBuilder())
                // The composite fronts: the source band and then each all-pass branch, one cascade each, driven and left to ring.
                for ((name, branch) in listOf("I" to synth.branchISections, "Q" to synth.branchQSections)) {
                    val front = AssayCascade(synth.sourceSections + branch)
                    drive(front, fs, doubleArrayOf(80.0, 1.7 * corner, 2.0 * corner), 0.5)
                    check("front $name fs=$fs corner=$corner", front, decay, fs, if (fs == 44_100) report else StringBuilder())
                }
                val post = AssayCascade(synth.postSections)
                drive(post, fs, doubleArrayOf(40.0, corner * 0.8, corner), 0.5)
                check("post fs=$fs corner=$corner", post, decay, fs, if (fs == 44_100) report else StringBuilder())
            }
        }
        println("ZeroInputDecayTest at 44.1 kHz:$report")
    }

    /**
     * The shared-stage read (G3d): [ZeroInputDecay.modes] over a front built from the live sections of the source band and
     * a branch ([SubOctaveSynthesiser.frontI]) equals the read of a separate cascade driven by the same input, and the modal
     * bound covers the live unit's own ring-out, so the stage's shadow can read the fronts without copying them.
     */
    @Test
    fun `the composite fronts read in place agree with a separate cascade and bound the live ring-out`() {
        for (fs in intArrayOf(8_000, 48_000, 768_000)) {
            for (corner in TemperedConstants.ADMISSIBLE_CORNERS_HZ) {
                val unit = SubOctaveSynthesiser(corner, fs)
                val separate = AssayCascade(unit.sourceSections + unit.branchISections)
                val n = (0.4 * fs).toInt()
                for (i in 0 until n) {
                    val x = 0.3 * sin(2.0 * PI * 90.0 * i / fs) + 0.2 * sin(2.0 * PI * 1.7 * corner * i / fs)
                    unit.process(x)
                    separate.process(x)
                }
                val inPlace = ZeroInputDecay(unit.frontI.size)
                val apart = ZeroInputDecay(unit.frontI.size)
                assertEquals(10, inPlace.modes(unit.frontI))
                assertEquals(10, apart.modes(separate))
                assertEquals("fs=$fs corner=$corner: the modal sum", apart.sum, inPlace.sum, 1e-12 * max(1.0, apart.sum))
                // The ring-out of the front, walked from the state both read, against the modal bound from that state.
                for (i in 0 until fs / 4) {
                    val y = abs(separate.process(0.0))
                    var bound = 0.0
                    for (k in 0 until apart.count) bound += apart.amplitude[k] * apart.radius[k].pow(i.toDouble())
                    assertTrue("fs=$fs corner=$corner frame $i: |y| $y ≤ bound $bound", y <= bound * (1.0 + 1e-6) + 1e-15)
                }
            }
        }
    }

    @Test
    fun `a first-order section is read exactly and a cascade at rest declares nothing`() {
        val fs = 48_000
        val lp1 = AssayCascade(ButterworthDesign.lowPass(1, TemperedConstants.SHELF_CORNER_HZ, fs))
        val decay = ZeroInputDecay(1)
        assertEquals(1, decay.modes(lp1))
        assertEquals("at rest", 0.0, decay.sum, 0.0)
        assertEquals(0, decay.framesUntilBelow(LSB))
        drive(lp1, fs, doubleArrayOf(60.0), 0.25)
        assertEquals(1, decay.modes(lp1))
        val first = abs(lp1.process(0.0))
        // One real pole: the response is exactly y(0)·|a1|^n, so the modal amplitude is y(0) itself.
        assertEquals("the one mode is the first zero-input output", first, decay.amplitude[0], 1e-15)
        assertEquals(abs(lp1.stages[0].coefficients.a1), decay.radius[0], 1e-15)
    }

    @Test
    fun `a pure-FIR section is not read modally and the caller is told to walk`() {
        val fir = AssayCascade(listOf(AssayBiquadCoefficients(b0 = 0.5, b1 = 0.5, b2 = 0.0, a1 = 0.0, a2 = 0.0)))
        val decay = ZeroInputDecay(1)
        drive(fir, 48_000, doubleArrayOf(60.0), 0.01)
        assertEquals(-1, decay.modes(fir))
        assertEquals(0, decay.count)
    }

    private companion object {
        const val LSB = 1.0 / (1 shl 23)
    }
}
