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

import com.voxmachinaaudio.player.audio.assay.AssayBiquadCoefficients
import com.voxmachinaaudio.player.audio.assay.ButterworthDesign
import com.voxmachinaaudio.player.audio.tempered.SubOctaveSynthesiser
import kotlin.math.max
import kotlin.math.sqrt

/**
 * A direct-form-I biquad written out in the test, with no flush and no branch of any kind: the arithmetic oracle the
 * stage's tier 1 + tier 2 output is compared against, bit for bit. The expression and its order are the textbook form
 * `y = b0·x + b1·x1 + b2·x2 − a1·y1 − a2·y2`; nothing here reads the unit under test's state or code, only its DESIGN
 * (the coefficient lists, which the design tests pin separately).
 */
internal class ReferenceBiquad(private val c: AssayBiquadCoefficients) {
    private var x1 = 0.0
    private var x2 = 0.0
    private var y1 = 0.0
    private var y2 = 0.0

    fun process(x: Double): Double {
        val y = c.b0 * x + c.b1 * x1 + c.b2 * x2 - c.a1 * y1 - c.a2 * y2
        x2 = x1; x1 = x
        y2 = y1; y1 = y
        return y
    }
}

/**
 * One channel of the stage's tier 1 + tier 2 form `y = H·(x + σ·post(halve(I, Q)) + a·LP1(x))`, from rest, in double and
 * with no flush, reimplemented from the half-angle identity the divider's KDoc states (`s·√(A·(A + I)/2)`, the sign toggled
 * where `I < 0` and the sign of `Q` changes). Used as the bit-exact oracle (tiers 1 and 2 only, `k = 0`, from rest, so no
 * fade and no gate) and, with [synth] alone, as the independent ring-out walk of the end-of-stream tail tests.
 */
internal class ReferenceChannel(fs: Int, corner: Double, private val sigma: Double, private val headroom: Double, private val shelfGain: Double) {
    private val design = SubOctaveSynthesiser(corner, fs)
    private val source = design.sourceSections.map(::ReferenceBiquad)
    private val branchI = design.branchISections.map(::ReferenceBiquad)
    private val branchQ = design.branchQSections.map(::ReferenceBiquad)
    private val post = design.postSections.map(::ReferenceBiquad)
    private val lp = ButterworthDesign.lowPass(1, 120.0, fs).single()
    private var lx1 = 0.0
    private var ly1 = 0.0
    private var sign = 1.0
    private var previousQNegative = false

    /** The synthesis sample for input [x] (the post-filter's output; σ not applied). */
    fun synth(x: Double): Double {
        var band = x
        for (s in source) band = s.process(band)
        var i = band
        for (s in branchI) i = s.process(i)
        var q = band
        for (s in branchQ) q = s.process(q)
        val a = sqrt(i * i + q * q)
        val qNegative = q < 0.0
        if (i < 0.0 && qNegative != previousQNegative) sign = -sign
        previousQNegative = qNegative
        var y = sign * sqrt(max(a * (a + i) * 0.5, 0.0))
        for (s in post) y = s.process(y)
        return y
    }

    /** The stage's output float for input [x]: the stage's own `processFull` expression with `k = 0`. */
    fun output(x: Double): Float {
        val s = synth(x)
        val l = lp.b0 * x + lp.b1 * lx1 - lp.a1 * ly1
        lx1 = x
        ly1 = l
        val base = x + sigma * s
        return (headroom * (base + shelfGain * l)).toFloat()
    }
}
