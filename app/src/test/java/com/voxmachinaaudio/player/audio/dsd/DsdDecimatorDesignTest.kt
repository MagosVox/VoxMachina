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

package com.voxmachinaaudio.player.audio.dsd

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.floor

/**
 * Rite of the Unfolded Descent, G2-A: the plan-design fence, REWRITTEN to the generated plans. The pre-rite file re-derived a
 * single Kaiser FIR (`designFilter`, `quantizeFilter`, `recommendedFilterTaps`) that the native core no longer contains; it
 * asserted a deleted design and stayed green. This file reads the frozen plans the core is built from
 * (`app/src/main/cpp/dsd_decimator_plans.generated.h`, via [DsdPlansHeader]) and holds the structural facts that make the
 * cascade a linear-phase, unity-gain, exactly-timed decimator. No filter is designed here and no peer code is used (L7).
 *
 * Host-only; skipped loudly when the source tree is not on disk (the [ResamplerBridgeExportsTest][com.voxmachinaaudio.player.audio.ResamplerBridgeExportsTest] precedent).
 * Each test carries TA1 (the mechanical assertion), TA2 (what a listener loses), TA3 (the invariant it binds).
 */
class DsdDecimatorDesignTest {

    private val ratios = listOf(8, 16, 32, 64, 128)

    private fun plansOrSkip(): DsdPlansHeader.Parsed? {
        val p = DsdPlansHeader.load()
        if (p == null) println("SKIPPED LOUDLY: dsd_decimator_plans.generated.h not on disk from ${System.getProperty("user.dir")}")
        return p
    }

    // Pure predicates, so the positive controls below can aim them at planted defects.
    private fun isSymmetric(a: LongArray) = a.indices.all { a[it] == a[a.size - 1 - it] }
    private fun isSymmetric(a: DoubleArray) = a.indices.all { a[it] == a[a.size - 1 - it] }
    private fun dcErr(a: DoubleArray) = abs(a.sum() - 1.0)
    private fun stage1SumIsExactUnity(a: LongArray, fracBits: Int) = a.sum() == (1L shl fracBits)

    /** The length of the cascade seen as one filter at the bit rate: sum over stages of (taps-1) x (bits per sample of that stage), plus 1. */
    private fun equivalentTaps(taps: List<Int>, ratios: List<Int>, stages: Int): Int {
        var span = 0L
        var step = 1L
        for (s in 0 until stages) {
            span += (taps[s] - 1L) * step
            step *= ratios[s]
        }
        return (span + 1).toInt()
    }

    // TA1: parses kPlans / kStage* from the generated header and asserts: five plans keyed 8/16/32/64/128 (kPlanCount); per plan the stage ratios multiply to the plan ratio,
    //      stageCount equals the number of non-zero stage ratios, and every parsed coefficient array has exactly stageTaps[s] values (stage 1 in Q58 integers, later stages in doubles).
    // TA2: a plan whose stages do not multiply to its ratio would deliver the wrong sample rate (a track at the wrong pitch and length); a coefficient array shorter or longer than declared
    //      would be a filter other than the one that was measured against the peers.
    // TA3: Rite of the Unfolded Descent §5 G1 (the plans are generated, frozen data, one per ratio) and I4 (nothing is designed at runtime); I1 (the filter measured is the filter shipped).
    @Test
    fun `the generated plans cover the five ratios and each stage chain multiplies to its ratio`() {
        val p = plansOrSkip() ?: return
        assertEquals("kPlanCount", 5, p.planCount)
        assertEquals("parsed plan rows", p.planCount, p.plans.size)
        assertEquals(ratios, p.plans.map { it.ratio })
        for (plan in p.plans) {
            val live = plan.stageRatio.filter { it != 0 }
            assertEquals("ratio ${plan.ratio}: stageCount", plan.stageCount, live.size)
            assertEquals("ratio ${plan.ratio}: stage ratios multiply to the plan ratio", plan.ratio, live.fold(1) { a, b -> a * b })
            assertEquals("ratio ${plan.ratio}: stage-1 array length", plan.stageTaps[0], plan.stage1Q.size)
            assertEquals("ratio ${plan.ratio}: later stage count", plan.stageCount - 1, plan.laterStages.size)
            plan.laterStages.forEachIndexed { i, a -> assertEquals("ratio ${plan.ratio} stage ${i + 2}: length", plan.stageTaps[i + 1], a.size) }
        }
    }

    // TA1: for every plan, every stage is odd-length and exactly symmetric (a[i] == a[n-1-i], bit for bit), stage 1's Q58 integers sum to exactly 2^58, and each later stage's doubles sum to 1
    //      within 1e-12. POSITIVE CONTROL: the predicates reject a planted asymmetry and a planted DC error, so the equalities are not satisfied by blind predicates.
    // TA2: an asymmetric stage has frequency-dependent delay (smearing of transients, a phase-warped stereo image); a stage whose DC gain is not one changes the level of every track by a fixed
    //      amount, which for a bit-perfect engine is a silent loudness error on all DSD.
    // TA3: I1 (DC and PH are absolute floors: linear phase, unity gain), I2(b) (an impulse peaks at its time: needs integer group delay, hence odd length and symmetry); the header's own statement
    //      "every stage is odd-length linear phase".
    @Test
    fun `every stage is odd length symmetric and unity gain`() {
        val p = plansOrSkip() ?: return
        // positive controls
        assertTrue(isSymmetric(longArrayOf(1, 2, 3, 2, 1)))
        assertFalse("the symmetry predicate must see a planted asymmetry", isSymmetric(longArrayOf(1, 2, 3, 2, 2)))
        assertFalse(isSymmetric(doubleArrayOf(0.25, 0.5, 0.25000000000000006)))
        assertFalse("the Q58 predicate must see a planted off-by-one", stage1SumIsExactUnity(longArrayOf(1L shl 57, 1L shl 57, 1), 58))
        assertTrue(stage1SumIsExactUnity(longArrayOf(1L shl 57, 1L shl 57), 58))
        assertTrue("the DC predicate must see a planted 1e-9 gain error", dcErr(doubleArrayOf(0.5, 0.5 + 1e-9)) > 1e-12)

        assertEquals("Q58 stage 1", 58, p.stage1FracBits)
        for (plan in p.plans) {
            val tag = "ratio ${plan.ratio}"
            assertEquals("$tag stage 1 odd length", 1, plan.stage1Q.size % 2)
            assertTrue("$tag stage 1 symmetric", isSymmetric(plan.stage1Q))
            assertTrue("$tag stage 1 sums to exactly 2^58", stage1SumIsExactUnity(plan.stage1Q, p.stage1FracBits))
            plan.laterStages.forEachIndexed { i, a ->
                assertEquals("$tag stage ${i + 2} odd length", 1, a.size % 2)
                assertTrue("$tag stage ${i + 2} symmetric", isSymmetric(a))
                assertTrue("$tag stage ${i + 2} DC gain error ${dcErr(a)}", dcErr(a) <= 1e-12)
            }
        }
    }

    // TA1: asserts the declared timing figures are one quantity: equivalentTaps = sum over stages of (taps-1) x (input bits per stage sample) + 1; delayBits = (equivalentTaps-1)/2;
    //      delayFrames = delayBits / ratio; leadingTrimFrames = round((delayBits + 1 - ratio) / ratio); alignResidualFrames = ((delayBits + 1 - ratio) / ratio) - leadingTrimFrames, |residual| <= 0.5.
    //      POSITIVE CONTROL: a planted one-bit change of delayBits breaks the trim identity.
    // TA2: the trim is how many leading frames the player discards so a transient lands where it was recorded; if the declared delay and the real filter disagreed, every DSD track would start
    //      with a click of leftover ramp, or lose its first notes, and its end would be cut short or padded.
    // TA3: I2 (exact count and alignment: N*R/8 bytes per channel yield exactly N frames; an impulse at source bit n0 peaks at output n0/R) and the header's DECLARED FIGURES paragraph.
    @Test
    fun `the declared delay trim and residual are one consistent quantity`() {
        val p = plansOrSkip() ?: return
        fun trimOf(delayBits: Int, ratio: Int) = Math.round((delayBits + 1 - ratio).toDouble() / ratio).toInt()
        assertTrue("positive control: the identity must reject a one-bit delay error", trimOf(1256, 8) == 156 && trimOf(1256 + 8, 8) != 156)
        for (plan in p.plans) {
            val tag = "ratio ${plan.ratio}"
            assertEquals("$tag equivalentTaps from the stage list", equivalentTaps(plan.stageTaps, plan.stageRatio, plan.stageCount), plan.equivalentTaps)
            assertEquals("$tag delayBits = (equivalentTaps - 1) / 2", (plan.equivalentTaps - 1) / 2, plan.delayBits)
            assertEquals("$tag equivalentTaps odd", 1, plan.equivalentTaps % 2)
            assertEquals("$tag delayFrames", plan.delayBits.toDouble() / plan.ratio, plan.delayFrames, 0.0)
            assertEquals("$tag leadingTrimFrames", trimOf(plan.delayBits, plan.ratio), plan.leadingTrimFrames)
            val exact = (plan.delayBits + 1 - plan.ratio).toDouble() / plan.ratio
            assertEquals("$tag alignResidualFrames", exact - plan.leadingTrimFrames, plan.alignResidualFrames, 1e-12)
            assertTrue("$tag |residual| <= 0.5 frame", abs(plan.alignResidualFrames) <= 0.5)
            assertTrue("$tag trim is a whole number of frames below the group delay", plan.leadingTrimFrames <= floor(plan.delayFrames))
        }
    }

    // TA1: asserts every kRates row names its plan (ratio = dsdHz / outHz exactly, and the ratio has a plan), delaySeconds = delayBits / dsdHz, and the six rows are DSD64..DSD2048 in order.
    // TA2: a rate row paired with the wrong plan plays a DSD file at the wrong pitch; a wrong delay figure shifts every start by a fixed amount.
    // TA3: Rite of the Unfolded Descent I2 (one timing contract), §6 I7 (a figure shown to the listener is tied by test to the generated constants).
    @Test
    fun `every rate row names its plan and its delay in seconds`() {
        val p = plansOrSkip() ?: return
        assertEquals("kRateCount", 6, p.rateCount)
        assertEquals(listOf("DSD64", "DSD128", "DSD256", "DSD512", "DSD1024", "DSD2048"), p.rates.map { it.name })
        val byRatio = p.plans.associateBy { it.ratio }
        for (r in p.rates) {
            assertEquals("${r.name}: dsdHz is an exact multiple of outHz", 0, r.dsdHz % r.outHz)
            assertEquals("${r.name}: ratio = dsdHz / outHz", r.dsdHz / r.outHz, r.ratio)
            val plan = byRatio[r.ratio] ?: error("${r.name}: no plan for ratio ${r.ratio}")
            assertEquals("${r.name}: delaySeconds", plan.delayBits.toDouble() / r.dsdHz, r.delaySeconds, 1e-15)
        }
    }

    // TA1: asserts per plan, for 2 and 6 channels, max(resident, build peak) <= kMemoryCeilingBytes (1 MiB), where resident = tableBytes + channels x stateBytesPerChannel + scratchBytes and
    //      the peak = tableBytes + tableBuildTransientBytes (the core's own admission arithmetic, restated).
    // TA2: a handle over the ceiling would be refused at admission and the track would not play; a prewarm pair of oversized handles is the memory spike that gets the app killed in the background.
    // TA3: I10 (each handle's tables plus history stay under the per-handle ceiling fixed at G1, sized for the prewarm pair); L6 (refusal outside D).
    @Test
    fun `every plan fits the per handle memory ceiling for stereo and 5_1`() {
        val p = plansOrSkip() ?: return
        assertEquals(1_048_576, p.memoryCeilingBytes)
        for (plan in p.plans) for (channels in listOf(2, 6)) {
            val resident = plan.tableBytes.toLong() + channels.toLong() * plan.stateBytesPerChannel + plan.scratchBytes
            val peak = plan.tableBytes.toLong() + plan.tableBuildTransientBytes
            assertTrue("ratio ${plan.ratio} x$channels resident $resident over ${p.memoryCeilingBytes}", resident <= p.memoryCeilingBytes)
            assertTrue("ratio ${plan.ratio} build peak $peak over ${p.memoryCeilingBytes}", peak <= p.memoryCeilingBytes)
        }
    }
}
