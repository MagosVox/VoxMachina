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

package com.voxmachinaaudio.player.audio.tempered

import com.voxmachinaaudio.player.audio.assay.AssayBiquad
import com.voxmachinaaudio.player.audio.assay.AssayBiquadCoefficients
import com.voxmachinaaudio.player.audio.assay.AssayCascade
import com.voxmachinaaudio.player.audio.assay.ButterworthDesign
import com.voxmachinaaudio.player.audio.assay.ZeroInputDecay
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sqrt
import kotlin.math.tan

/**
 * The phase-halving octave divider. It takes the source band twice, a quarter-cycle
 * apart (`I` and `Q`, the two all-pass branches of [SubOctaveSynthesiser]), and halves the note's phase directly.
 *
 * With `I = A·cos φ` and `Q = ±A·sin φ`, the output is `s·√(A·(A + I)/2)`, which is `A·|cos(φ/2)|` (the half-angle
 * identity `cos(x/2) = ±√((1 + cos x)/2)`, mathematics), with the sign `s` toggled where the phase wraps through `±π`:
 * `I < 0` and `Q` changes sign. For a single note this is a pure octave-down at the note's own level `A`. No gain depends
 * on the signal's level, so this is not a limiter: the output is `|out| ≤ A` at every sample FOR ANY STATE OF `s`
 * (`|I| ≤ A`, so `A·(A + I)/2 ≤ A²`), which is the whole of tier 2's amplitude bound, so the bound needs no phase to be
 * right. There is no hysteresis: where the band is small the output is small whichever way `s` falls.
 *
 * Not cured, and disclosed: two notes of comparable level give one octave-down of the louder; the divider is
 * offered for timing and level only, it is no more linear than a zero-crossing divider.
 *
 * Allocation-free after construction; one instance per channel.
 */
internal class PhaseHalvingDivider {
    /** `A = √(I² + Q²)` of the last [process] call: the note's size, the figure `P_A` is the peak of. */
    var envelope: Double = 0.0
        private set

    private var sign = 1.0
    private var previousQNegative = false

    /** The octave-down sample for the quadrature pair ([i], [q]). */
    fun process(i: Double, q: Double): Double {
        val a = sqrt(i * i + q * q)
        envelope = a
        val qNegative = q < 0.0
        if (i < 0.0 && qNegative != previousQNegative) sign = -sign
        previousQNegative = qNegative
        return sign * sqrt(max(a * (a + i) * 0.5, 0.0))
    }

    /** Back to the from-rest state: `s = +1` and the previous `Q` non-negative. */
    fun reset() {
        envelope = 0.0
        sign = 1.0
        previousQNegative = false
    }

    /** Take [other]'s phase state (the stage's shadow). */
    fun copyStateFrom(other: PhaseHalvingDivider) {
        envelope = other.envelope
        sign = other.sign
        previousQNegative = other.previousQNegative
    }
}

/**
 * Tier 2's synthesiser for one channel:
 * the source band-pass `[2·f_T, 2·f_corner·2^(−1/6)]` ([ButterworthDesign], order
 * [TemperedConstants.SOURCE_BAND_ORDER]), the quadrature pair (two all-pass branches on the band,
 * [TemperedConstants.ALL_PASS_I_HZ] and [TemperedConstants.ALL_PASS_Q_HZ]), the [PhaseHalvingDivider], then the
 * post-filter: a 2nd-order Butterworth high-pass at `f_T·2^(−1/2)` and an 8th-order Butterworth low-pass at `f_corner·2^(−1/6)`
 * ([postFilter]). The source band's upper edge is twice the low-pass's (`2·f_corner·2^(−1/6)` against `f_corner·2^(−1/6)`), and
 * its lower edge `2·f_T` halves to `f_T`, a half octave above the high-pass at `f_T·2^(−1/2)`: every halved component lands
 * between the two edges, at the low-pass's −3 dB point at the very top. One implementation: the scan runs it at σ = 1 for the
 * band energies `S_b` and takes `P_A`, the peak of the divider's [envelope], from the same run; the stage runs it at the
 * resolved σ. For the loudness scan only, the scan may run a native port of
 * this unit ([com.voxmachinaaudio.player.audio.assay.NativeLoudnessScanMeter], handed these very sections), held to a
 * permanent bit-for-bit equality test against it and re-witnessed on the G8 whenever either side changes.
 *
 * A caller with the raw signal uses [process]; the stage's gate after a mid-track reset uses [processGated]; its shadow
 * takes the live state by [copyStateFrom] and walks the ring-out the live unit owes (`TemperedProcessor.tailFrames`),
 * reading the composite fronts [frontI] and [frontQ] modally.
 */
internal class SubOctaveSynthesiser(
    val cornerHz: Double,
    val sampleRateHz: Int,
) {
    /** The post-filter's sections at this rate. Their `‖h‖₁` is bounded by [TemperedConstants.POST_FILTER_L1_SUPREMUM], the bound term's one source. */
    val postSections: List<AssayBiquadCoefficients> = postFilter(cornerHz, sampleRateHz)

    /** The source band-pass's sections at this rate (`render.src_sos`). */
    val sourceSections: List<AssayBiquadCoefficients> = ButterworthDesign.bandPass(
        TemperedConstants.SOURCE_BAND_ORDER,
        2.0 * TemperedConstants.SYNTHESIS_FLOOR_HZ,
        2.0 * cornerHz * TemperedConstants.POST_FILTER_PASS_TOP_RATIO,
        sampleRateHz,
    )

    /** The two all-pass branches, each ONE biquad (two first-order sections with distinct real poles), at this rate. */
    val branchISections: List<AssayBiquadCoefficients> = listOf(allPassBiquad(TemperedConstants.ALL_PASS_I_HZ, sampleRateHz))
    val branchQSections: List<AssayBiquadCoefficients> = listOf(allPassBiquad(TemperedConstants.ALL_PASS_Q_HZ, sampleRateHz))

    /** The source band-pass, live; read by the stage's tail through [frontI] and [frontQ]. */
    val source = AssayCascade(sourceSections)
    private val branchI = AssayCascade(branchISections)
    private val branchQ = AssayCascade(branchQSections)

    /**
     * The composite fronts, the source band and then one branch, over the live sections (no state is copied): what
     * `I` and `Q` are, as linear time-invariant filters of the input. The gate and the tail's freeze test read them.
     */
    val frontI: Array<AssayBiquad> = source.stages + branchI.stages
    val frontQ: Array<AssayBiquad> = source.stages + branchQ.stages
    private val divider = PhaseHalvingDivider()

    /** The post-filter, live; read by the stage's tail (`ZeroInputDecay`). */
    val post = AssayCascade(postSections)

    /** `A` at the last sample processed (0 inside the gate): the figure the scan keeps the peak of as `P_A`. */
    val envelope: Double get() = divider.envelope

    fun process(x: Double): Double = fromSourceBand(source.process(x))

    /**
     * The gated frame after a mid-track reset (`TemperedConstants.DIVIDER_GATE_TAIL_L1`): the source band-pass and both
     * branches run on [x] and keep their state, the divider and the post-filter are fed zeros. The output is exactly 0
     * while the gate holds (the post-filter never leaves rest), so the sub-octave returns from the post-filter's own rest
     * once the gate lifts.
     */
    fun processGated(x: Double): Double {
        val band = source.process(x)
        branchI.process(band)
        branchQ.process(band)
        return post.process(divider.process(0.0, 0.0))
    }

    /** The divider and post-filter on a source-band sample (the scan already has it). */
    fun fromSourceBand(band: Double): Double {
        val i = branchI.process(band)
        val q = branchQ.process(band)
        return post.process(divider.process(i, q))
    }

    /**
     * Set to 0 every filter-state value of magnitude under [threshold] (the stage's end-of-silent-chunk flush: with
     * exact-zero input the Direct Form I sections settle on subnormal fixed points and never reach 0). The divider
     * holds no filter state. Values at or above [threshold] are untouched.
     */
    fun flushBelow(threshold: Double) {
        source.flushBelow(threshold)
        branchI.flushBelow(threshold)
        branchQ.flushBelow(threshold)
        post.flushBelow(threshold)
    }

    /** Append the source band's, both branches' and the post-filter's section states to [out] (a flush test reads them). */
    fun appendStatesTo(out: MutableList<Double>) {
        source.appendStatesTo(out)
        branchI.appendStatesTo(out)
        branchQ.appendStatesTo(out)
        post.appendStatesTo(out)
    }

    fun reset() {
        source.reset()
        branchI.reset()
        branchQ.reset()
        divider.reset()
        post.reset()
    }

    /** Take [other]'s whole state (same corner and rate assumed): the stage's shadow at a tail query. */
    fun copyStateFrom(other: SubOctaveSynthesiser) {
        source.copyStateFrom(other.source)
        branchI.copyStateFrom(other.branchI)
        branchQ.copyStateFrom(other.branchQ)
        divider.copyStateFrom(other.divider)
        post.copyStateFrom(other.post)
    }

    companion object {
        /**
         * The divider's gate for this synthesiser's two composite fronts (`TemperedConstants.DIVIDER_GATE_TAIL_L1`):
         * the smallest `g` with `R_I(g) ≤ tail` and `R_Q(g) ≤ tail`, `R_X(g) = Σ_{k>g} |h_X(k)|` the ℓ1 tail of the front's impulse response
         * (the source band then the branch), each by [sourceGateFrames]. After a mid-track reset the cold fronts lack the history
         * the scan's had, by at most `P_full·R_X(n)` at their `n`-th frame, so from the gate's end
         * `|I − I_true| ≤ P_full·tail` and `|Q − Q_true| ≤ P_full·tail`, and `A ≤ A_true + √2·P_full·tail`
         * (`TemperedResolution.synthesisBoundTerm`).
         *
         * The figure is a function of `(corner, rate, tail)` alone, so it is memoised process-wide: the first build at a
         * (corner, rate) pays the walk, every later one (another session, another channel, the scan's bank) a map read.
         * Thread-safe; construction time only, never the pacing thread.
         */
        fun gateFrames(unit: SubOctaveSynthesiser, tail: Double): Int {
            val key = GateKey(unit.cornerHz, unit.sampleRateHz, tail)
            gateMemo[key]?.let { return it }
            val g = max(
                sourceGateFrames(unit.sourceSections + unit.branchISections, tail),
                sourceGateFrames(unit.sourceSections + unit.branchQSections, tail),
            )
            gateMemo.putIfAbsent(key, g)
            return g
        }

        private data class GateKey(val cornerHz: Double, val sampleRateHz: Int, val tail: Double)

        private val gateMemo = java.util.concurrent.ConcurrentHashMap<GateKey, Int>()

        /** Frames between the modal remainder's evaluations in [sourceGateFrames]: it only falls, so the stop overshoots by under this. */
        private const val REMAINDER_STRIDE = 1024

        /**
         * The gate for one front [sections] (`TemperedConstants.DIVIDER_GATE_TAIL_L1`): the smallest `g` with
         * `R(g) = Σ_{k>g} |h(k)| ≤ tail`, `h` the cascade's impulse response, walked here from an impulse. The
         * walk's end is the modal bound on everything the cascade still holds ([ZeroInputDecay]: `Σ|γ_k|/(1 − r_k)`
         * from the live state after `n` frames), taken as part of the tail so `R` is never under-read; it stops once
         * that remainder is under a millionth of [tail], far under one sample of the response at the gate, so the gate is
         * the bench's frame (`phase_halver.gate_frames`). The remainder (a `pow` per mode) is read every [REMAINDER_STRIDE]
         * frames, not every frame: it only falls, so the walk stops at most 1023 frames later than a per-frame read
         * would, and `norm = walked + remainder` is still an upper bound on `Σ|h|` (the extra walked frames are true
         * samples, no longer in the remainder). Construction-time only (the stage's bank), never on the pacing thread.
         */
        fun sourceGateFrames(sections: List<AssayBiquadCoefficients>, tail: Double): Int {
            require(tail > 0.0 && tail.isFinite()) { "tail must be a finite positive ℓ1 figure" }
            val cascade = AssayCascade(sections)
            val decay = ZeroInputDecay(sections.size)
            // Pass 1: the ℓ1 norm, as the walked prefix plus the modal remainder where the walk stops.
            var walked = abs(cascade.process(1.0))
            // The modes are read from the state after the impulse's own sample: |h(k)| ≤ Σ|γ|·r^(k−1) for k ≥ 1, so
            // after n frames walked the remainder Σ_{k≥n} |h(k)| is bounded at exponent n − 1.
            check(decay.modes(cascade) > 0) { "the front's poles are distinct by design" }
            var n = 1
            var remainder = decay.tailSumBound(n - 1)
            val stopAt = tail * 1.0e-6
            while (remainder > stopAt) {
                val upTo = n + REMAINDER_STRIDE
                while (n < upTo) {
                    walked += abs(cascade.process(0.0))
                    n++
                }
                remainder = decay.tailSumBound(n - 1)
            }
            val norm = walked + remainder
            // Pass 2: the first g with norm − Σ_{k≤g} |h(k)| ≤ tail.
            cascade.reset()
            var prefix = abs(cascade.process(1.0))
            var g = 0
            while (norm - prefix > tail) {
                prefix += abs(cascade.process(0.0))
                g++
                check(g <= n) { "the gate walk passed the norm walk" }
            }
            return g
        }

        /**
         * Tier 2's post-filter for [cornerHz] at [sampleRateHz] (`render.post_sos`): a 2nd-order Butterworth high-pass at
         * [TemperedConstants.POST_FILTER_HIGH_PASS_HZ] and a [TemperedConstants.POST_FILTER_LOW_PASS_ORDER]th-order
         * Butterworth low-pass at `cornerHz·`[TemperedConstants.POST_FILTER_PASS_TOP_RATIO].
         */
        fun postFilter(cornerHz: Double, sampleRateHz: Int): List<AssayBiquadCoefficients> =
            ButterworthDesign.highPass(TemperedConstants.POST_FILTER_HIGH_PASS_ORDER, TemperedConstants.POST_FILTER_HIGH_PASS_HZ, sampleRateHz) +
                ButterworthDesign.lowPass(TemperedConstants.POST_FILTER_LOW_PASS_ORDER, cornerHz * TemperedConstants.POST_FILTER_PASS_TOP_RATIO, sampleRateHz)

        /**
         * One quadrature branch at [sampleRateHz]: the two first-order all-pass sections `(a + z⁻¹)/(1 + a·z⁻¹)` of the
         * break frequencies [breakHz], `a = (tan(π·f_b/fs) − 1)/(tan(π·f_b/fs) + 1)`, folded into one biquad whose
         * numerator is the denominator reversed: `(a₁a₂ + (a₁ + a₂)z⁻¹ + z⁻²)/(1 + (a₁ + a₂)z⁻¹ + a₁a₂z⁻²)`. The two poles are
         * real and distinct (`−a₁ ≠ −a₂`), so [ZeroInputDecay] reads the section unchanged.
         */
        fun allPassBiquad(breakHz: DoubleArray, sampleRateHz: Int): AssayBiquadCoefficients {
            require(breakHz.size == 2) { "a branch is two first-order sections" }
            val a1 = allPassCoefficient(breakHz[0], sampleRateHz)
            val a2 = allPassCoefficient(breakHz[1], sampleRateHz)
            return AssayBiquadCoefficients(b0 = a1 * a2, b1 = a1 + a2, b2 = 1.0, a1 = a1 + a2, a2 = a1 * a2)
        }

        private fun allPassCoefficient(breakHz: Double, sampleRateHz: Int): Double {
            val t = tan(PI * breakHz / sampleRateHz)
            return (t - 1.0) / (t + 1.0)
        }
    }
}
