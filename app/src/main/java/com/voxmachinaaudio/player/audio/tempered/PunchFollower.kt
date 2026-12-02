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

import com.voxmachinaaudio.player.audio.assay.AssayBiquadCoefficients
import com.voxmachinaaudio.player.audio.assay.AssayCascade
import com.voxmachinaaudio.player.audio.assay.ButterworthDesign
import com.voxmachinaaudio.player.audio.assay.ZeroInputDecay
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Tier 3's follower: the punch path of the bench's `render.shaper_d`,
 * streamed one frame at a time, giving the onset excess `d(t) ≥ 0` in dB that the shaper multiplies into
 * `k·d(t)·LP1(x)`. One implementation: the scan runs it for `P_shape` (the true peak of `d·LP1(x)` at k = 1), the
 * stage for the shaping itself. For the loudness scan only, the scan may run a
 * native port of this path ([com.voxmachinaaudio.player.audio.assay.NativeLoudnessScanMeter], handed this follower's own
 * values), held to a permanent bit-for-bit equality test against it and re-witnessed on the G8 whenever either side changes.
 *
 * The path, on the channel mean: a 2nd-order Butterworth band-pass 40–120 Hz; a 4th-order anti-alias low-pass at
 * 0.4 × the decimated rate and decimation by `round(fs / 4000)`; the absolute value; a fast (1 ms / 20 ms) and a
 * slow (20 ms / 150 ms) attack/release one-pole; `d = 20·log10(max(e_fast, 1e-9) / max(e_slow, 1e-4))` clamped to
 * `[0, d_max]`, forced to 0 while the fast envelope sits at or below −30 dBFS (no onset means no shaping, never the
 * maximum); the 2 ms one-pole smoother at the decimated rate; then back to full rate. Every constant is
 * [TemperedConstants]' with its `measure.py` provenance.
 *
 * **Two declared differences from the bench** (whole-array code the stage cannot run):
 * - **Causal return to full rate.** The bench interpolates linearly between decimated samples `d[j]` and `d[j+1]`,
 *   which needs the future. Here frame `n` in `[j·dec, (j+1)·dec)` interpolates `d[j−1] → d[j]`: the bench's value
 *   delayed by exactly one decimated period (`dec` frames, 0.25 ms at a 4 kHz follower rate). `d[−1]` is 0.
 * - **The slow follower is seeded from the fast one** at the first decimated update after a reset;
 *   the bench starts both at 0. From rest the two differ only by the
 *   first update's attack constant on a band sample that is itself nearly 0.
 * The golden fixture (`g3a_golden.py`, "follower") carries both rules and the raw bench's distance from them.
 *
 * **The settle window after a mid-track reset ([settleFrames]).**
 * The scan's `P_shape` is the uninterrupted run's figure: its follower remembers the audio
 * before any point of the track. A follower started from rest at a seek lacks that memory twice over: the seed fires
 * on a band sample the band-pass has barely begun to pass (so `d` would reach `d_max` within 13 ms of a seek into
 * steady bass), and, the seed gap closed, its slow envelope still knows nothing of a loud passage that
 * ended just before the seek, so quiet kicks after it read as a far larger onset than the scan ever saw (the
 * measured effect: +1.4 to +1.6 dB over `B·H_t` under a 365 ms window). The stage may apply `d` only once its
 * follower provably holds what the scan's holds at the same frame. The seed rule itself is kept (one trajectory from
 * rest, the scan's and a join's, which is why a from-rest reset takes no window); after a mid-track reset the stage
 * holds `d` at 0 for [settleFrames] while the follower runs on, and then fades tier 3 in. The window is derived from
 * the follower's own constants, as a bound on the MEMORY GAP, the distance between the two slow envelopes:
 * - **The ceiling.** Each envelope is a convex combination of `|v|`, the chain's output, and `|v| ≤ ‖h‖₁·max|x|`,
 *   so on a full-scale input (`|x| ≤ 1`) both envelopes lie in `[0, ‖h‖₁]` at every frame and the gap never exceeds
 *   `‖h‖₁` = [TemperedConstants.PUNCH_CHAIN_L1_SUPREMUM] (1.6415, the chain's impulse-response ℓ1 norm over the
 *   family rates, rounded up). A float source above full scale widens the ceiling by its excess, which this window
 *   does not cover (75 ms more per +4 dB; disclosed).
 * - **The contraction.** Each envelope's update `e' = c·e + (1 − c)·a` (c the attack or release coefficient by
 *   `a > e`) is monotone in `e`, and two trajectories on ONE input close their distance by at least the RELEASE
 *   coefficient per update whatever regimes they are in (both attacking: `c_att`; both releasing: `c_rel`; one each,
 *   `e₁ < a ≤ e₂`: `c_rel·(e₂ − a) + c_att·(a − e₁) ≤ c_rel·(e₂ − e₁)`). The slow release, 150 ms, is the follower's
 *   longest constant, so the gap after time `t` is at most `‖h‖₁·e^(−t/0.150)`.
 * - **The target.** `d` reads the slow envelope through `max(e_slow, PUNCH_SLOW_FLOOR)`; a gap below
 *   [TemperedConstants.SHAPING_SETTLE_GAP_RE_FLOOR] (1 %) of that floor moves the denominator by under 1 % whatever
 *   the envelope, so the residual disagreement in `d` is at most `Δd = 20·log10(1.01)` = 0.0864 dB
 *   ([TemperedConstants.SHAPING_SETTLE_RESIDUAL_D_DB]), the smoother and the return to full rate being convex
 *   combinations and the clamp non-expansive. That residual enters `B` as `k·Δd·P_low` (`TemperedResolution`).
 *   `0.150 s × ln(1.6415 / (0.01 × 1e-4))` = 2.147 s.
 * - **The two inputs are not one until the band chain has forgotten its own missing history.** The uninterrupted
 *   chain's output differs from the from-rest chain's by `Σ_{k>n} h(k)·x(n − k)`, the tail of the impulse response,
 *   at most `‖h‖₁` and under 1e-3 of it after `ln(10^(60/20)) / −ln(r)` frames (`r` the chain's dominant pole radius,
 *   65 ms at the band-pass's 9.4 ms constant at every rate; [TemperedConstants.SHAPING_SETTLE_BAND_DECAY_DB], pinned
 *   against the impulse tail). The window takes that first, with the whole ceiling as the gap at its end (the
 *   envelopes never leave `[0, ‖h‖₁]`). The input disagreement that remains decays at the band's constant, sixteen
 *   times faster than the slow release, and its convolution into the gap is at most `(1 − c_att) / (1 − r^dec / c_rel)`
 *   ≈ 0.5 of its own size, under 0.05 % of the ceiling term: the supremum's 0.1 % allowance covers it.
 * - **The fast envelope** closes its own gap at its 20 ms release, `e^(−2.1/0.020)` of the ceiling by the window's
 *   end, below double round-off; the one discontinuity in `d`, the −30 dBFS gate on the fast envelope, could then
 *   split the two only with both envelopes within that round-off of the gate at one update (disclosed, not bounded).
 * `settleFrames = ceil(60 dB / −ln(r) + 0.150 s × ln(‖h‖₁ / (0.01 × 1e-4)) × fs)`: 106,165 frames = 2.212 s at
 * 48 kHz; 97,539 at 44.1 kHz; 2.212 s at every family rate (the band term is the only part with a rate warp, and it
 * is 65.1 ms at each). The stage's proof after a reset (a steady bass, a bass that fades in, and a
 * loud bass that stops dead before quiet kicks, with phases landing just before the stop) runs at this window and
 * the resolver's margin. Where the uninterrupted slow envelope still remembers a louder passage, the stage from rest
 * holds `d` at 0 until that memory could not matter, then shapes as the scan did within `Δd`.
 *
 * Not a limiter: `d` is a depth the shaper multiplies into the low band, clamped at a constant [dMaxDb]; the
 * output's level is bounded elsewhere by `k·(P_shape + Δd·P_low)` entering `B`.
 */
internal class PunchFollower(sampleRateHz: Int, private val dMaxDb: Double = TemperedConstants.D_MAX_DB) {
    init {
        require(sampleRateHz > 0) { "sampleRateHz must be > 0" }
        require(dMaxDb > 0.0) { "d_max must be > 0" }
    }

    /** `round(fs / 4000)`: the followers update every this many frames. */
    val decimation: Int = max(1, (sampleRateHz / TemperedConstants.PUNCH_FS_TARGET_HZ).roundToInt())
    private val decimatedRateHz = sampleRateHz / decimation.toDouble()
    private val inverseDecimation = 1.0 / decimation

    private val bandSections = ButterworthDesign.bandPass(
        TemperedConstants.PUNCH_BAND_ORDER, TemperedConstants.PUNCH_BAND_LOW_HZ, TemperedConstants.PUNCH_BAND_HIGH_HZ, sampleRateHz,
    )
    private val band = AssayCascade(bandSections)
    private val antiAliasSections = if (decimation > 1) {
        ButterworthDesign.lowPass(TemperedConstants.PUNCH_ANTI_ALIAS_ORDER, TemperedConstants.PUNCH_ANTI_ALIAS_RATIO * decimatedRateHz, sampleRateHz)
    } else emptyList()
    private val antiAlias: AssayCascade? = if (decimation > 1) AssayCascade(antiAliasSections) else null

    /**
     * The settle window after a mid-track reset, in frames (the class KDoc): the band-pass chain's
     * [TemperedConstants.SHAPING_SETTLE_BAND_DECAY_DB] of free decay at its dominant pole radius, then the slow
     * envelope's memory gap from its ceiling [TemperedConstants.PUNCH_CHAIN_L1_SUPREMUM] down to
     * [TemperedConstants.SHAPING_SETTLE_GAP_RE_FLOOR] of [TemperedConstants.PUNCH_SLOW_FLOOR] at the slow release.
     */
    val settleFrames: Int = run {
        val r = max(ZeroInputDecay.dominantRadius(bandSections), ZeroInputDecay.dominantRadius(antiAliasSections))
        val bandDecay = ln(10.0.pow(TemperedConstants.SHAPING_SETTLE_BAND_DECAY_DB / 20.0)) / -ln(r)
        val gapDecayS = TemperedConstants.PUNCH_RELEASE_SLOW_S *
            ln(TemperedConstants.PUNCH_CHAIN_L1_SUPREMUM / (TemperedConstants.SHAPING_SETTLE_GAP_RE_FLOOR * TemperedConstants.PUNCH_SLOW_FLOOR))
        ceil(bandDecay + gapDecayS * sampleRateHz).toInt()
    }

    /** The band-pass and anti-alias sections, in chain order: the test's impulse walk pins the chain's `‖h‖₁` and its tail. */
    val chainSections: List<AssayBiquadCoefficients> get() = bandSections + antiAliasSections

    private val attackFast = coefficient(TemperedConstants.PUNCH_ATTACK_FAST_S)
    private val releaseFast = coefficient(TemperedConstants.PUNCH_RELEASE_FAST_S)
    private val attackSlow = coefficient(TemperedConstants.PUNCH_ATTACK_SLOW_S)
    private val releaseSlow = coefficient(TemperedConstants.PUNCH_RELEASE_SLOW_S)
    private val smoother = coefficient(TemperedConstants.PUNCH_SMOOTHER_S)
    private val gateLinear = 10.0.pow(TemperedConstants.PUNCH_GATE_DBFS / 20.0)

    /*
     * Read-only views of the values [process] runs on (the loudness scan's native meter is
     * handed them at create). Nothing here is read on the stage's path.
     */
    val bandDesign: List<AssayBiquadCoefficients> get() = bandSections
    val antiAliasDesign: List<AssayBiquadCoefficients> get() = antiAliasSections
    val inverseDecimationFactor: Double get() = inverseDecimation
    val attackFastCoefficient: Double get() = attackFast
    val releaseFastCoefficient: Double get() = releaseFast
    val attackSlowCoefficient: Double get() = attackSlow
    val releaseSlowCoefficient: Double get() = releaseSlow
    val smootherCoefficient: Double get() = smoother
    val gateLinearLevel: Double get() = gateLinear
    val dMaxDbLimit: Double get() = dMaxDb

    private var fast = 0.0
    private var slow = 0.0
    private var seedSlow = true
    private var smoothed = 0.0
    private var previous = 0.0 // d[j − 1] after the smoother
    private var current = 0.0 // d[j]
    private var phase = 0

    private fun coefficient(seconds: Double): Double = exp(-1.0 / (seconds * decimatedRateHz))

    /** Fold the frame's channel mean [mean] in and return this frame's `d`, in dB, `0 ≤ d ≤ d_max`. */
    fun process(mean: Double): Double {
        var v = band.process(mean)
        antiAlias?.let { v = it.process(v) }
        if (phase == 0) {
            val a = abs(v)
            val cf = if (a > fast) attackFast else releaseFast
            fast = cf * fast + (1.0 - cf) * a
            if (seedSlow) {
                slow = fast
                seedSlow = false
            } else {
                val cs = if (a > slow) attackSlow else releaseSlow
                slow = cs * slow + (1.0 - cs) * a
            }
            var d = 20.0 * log10(max(fast, TemperedConstants.PUNCH_FAST_FLOOR) / max(slow, TemperedConstants.PUNCH_SLOW_FLOOR))
            d = d.coerceIn(0.0, dMaxDb)
            if (fast <= gateLinear) d = 0.0
            smoothed = (1.0 - smoother) * d + smoother * smoothed
            previous = current
            current = smoothed
        }
        val out = previous + (current - previous) * (phase * inverseDecimation)
        phase = if (phase + 1 == decimation) 0 else phase + 1
        return out
    }

    /**
     * Set to 0 every filter and envelope state under [threshold] in magnitude (the stage's end-of-silent-chunk flush;
     * the envelopes and the smoother decay by a multiplier of at least 1/2 and so stall on a subnormal fixed point just
     * as the sections do). Anything at or above [threshold] is untouched, and `d`'s floors (1e-9, 1e-4) sit far above it.
     */
    fun flushBelow(threshold: Double) {
        band.flushBelow(threshold)
        antiAlias?.flushBelow(threshold)
        if (abs(fast) < threshold) fast = 0.0
        if (abs(slow) < threshold) slow = 0.0
        if (abs(smoothed) < threshold) smoothed = 0.0
        if (abs(previous) < threshold) previous = 0.0
        if (abs(current) < threshold) current = 0.0
    }

    /** Append the band-pass and anti-alias section states and the envelope, smoother and interpolation states to [out]. */
    fun appendStatesTo(out: MutableList<Double>) {
        band.appendStatesTo(out)
        antiAlias?.appendStatesTo(out)
        out += fast; out += slow; out += smoothed; out += previous; out += current
    }

    /**
     * Back to rest at the track's frame [trackFrame] (the frame the next [process] call carries): every filter
     * cleared, the slow follower to be seeded from the fast one at the next update, and the decimation phase set so
     * the updates fall on the track's frames `≡ 0 (mod dec)`, the scan's own grid (the settle
     * window's `Δd` compares two followers on one sampling of one input; an unaligned phase samples `|v|` elsewhere
     * and leaves 0.4–0.6 dB the derivation never saw). Frame 0 is a from-rest start, the scan's. [trackFrame] is in
     * this follower's own frames (the session's rate); a session resampling from another rate family has no phase
     * that aligns the grids (`TemperedConstants.SHAPING_SETTLE_RESIDUAL_D_DB`).
     */
    fun reset(trackFrame: Long) {
        require(trackFrame >= 0L) { "trackFrame must be >= 0" }
        band.reset()
        antiAlias?.reset()
        fast = 0.0
        slow = 0.0
        seedSlow = true
        smoothed = 0.0
        previous = 0.0
        current = 0.0
        phase = (trackFrame % decimation).toInt()
    }
}
