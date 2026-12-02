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

package com.voxmachinaaudio.player.data.loudness

import com.voxmachinaaudio.player.audio.assay.LoudnessAccumulator
import com.voxmachinaaudio.player.audio.assay.LowBandScanSeries
import com.voxmachinaaudio.player.audio.assay.responseAt
import com.voxmachinaaudio.player.audio.tempered.TemperedConstants
import com.voxmachinaaudio.player.common.FidelityPolicy
import com.voxmachinaaudio.player.common.refusesProcessorChain
import kotlin.math.PI
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * What the stage does to one track: the one pure resolver every consumer calls. The USB lane, the heretical lane and the display all resolve through [resolve];
 * nothing else computes a lift, a σ, a `k`, a bound or `H_t`.
 *
 * **The notch.** The slider is an `Int` notch 0 … [TemperedConstants.NOTCHES];
 * 0 is off. Notch n's tier-1 target is `T_n = FULL_TARGET_DB − (10 − n)·NOTCH_STEP_DB`, and tier 2's profile is
 * the full profile lowered by the same dB. The notch IS the low-band balance each track is solved to, exactly, from
 * its own ratios: there is no fractional slider and no scaling of a fitted target.
 *
 * **Tier 1, exact for every track, lift only.**
 * The shelf `y = x + a·LP1(x)` is linear, so over the scan's gated blocks `B_t` moves by exactly
 * `10·log10(1 + 2a·c + a²·d)` dB and the loudness by `10·log10(1 + 2a·c_K + a²·d_K)` dB, from the track's own
 * ratios ([TemperedRow]). The stage never cuts. A track whose `B_t` is already at or above `T_n` resolves to
 * [IdentityReason.AT_OR_ABOVE_TARGET] and plays untouched, whatever tiers are enabled (tiers 2 and 3 do not run for it either). A track below `T_n` is asked to move by
 * `T_n − B_t > 0` dB; with `R = 10^((T_n − B_t)/10) > 1` the quadratic `d·a² + 2c·a + (1 − R) = 0` has
 * discriminant `c² + d(R − 1) > c²`, so exactly one root is non-negative, `(−c + √disc)/d`, and that is the
 * smallest non-negative change that lands (it is strictly positive, whatever the sign of `c`). `a` stays in
 * `[0, A_MAX]` with `A_MAX = 10^(SHELF_BOUND_DB/20) − 1` ([TemperedConstants.SHELF_BOUND_DB] on `1 + a`); a track
 * that needs more is held at the bound, falls short, and [Tempered.reachesTarget] says so.
 *
 * **Tier 2's σ, per track.** Admissible when `f_corner > f_T`; the empty
 * bands are the profile's bands in `[f_T, f_corner)`. After tier 1 an empty band `b` holds `|1 + a·LP1(f_b)|²·E_b`,
 * the shelf's power gain at the band centre from the analytic first-order response `LP1(f) = 1/(1 + j·f/f_c)`
 * ([shelfPowerGainAt]); synthesis adds `σ²·S_b`, taken as uncorrelated (a disclosed assumption). The divider's output is phase-locked to its source, so where a track already carries the octave below,
 * the landed band may sit up to about +3 dB above the profile (coherent addition) or below it (anti-phase): the
 * assumption bounds the expectation over tracks, not each band of each track. σ is the smallest over the empty bands
 * of `√(max(0, M_b(n) − |1 + a·LP1(f_b)|²·E_b) / S_b)` with `M_b(n)` notch n's profile level, all re the track's own
 * pre-stage 100/125 Hz reference, so the most constrained band lands on the profile and no band overshoots it. A
 * band already at or above its target forces σ = 0 (synthesis only adds). A band with no synthesis energy cannot
 * constrain; with none that can, σ = 0.
 *
 * **Tier 3's k, per track.** The shaping `k·d(t)·LP1(x)`
 * costs a stated peak: at full slider 3.0 dB re the track's own dry peak, sliding with the
 * notch as `C(n) = 3.0·n/10` dB. With `P_shape` the scan's true peak of `d·LP1(x)` at k = 1,
 * `k = (10^(C(n)/20) − 1)·P_full / P_shape`, so `T3 = k·P_shape = (10^(C(n)/20) − 1)·P_full` is the same stated
 * cost on every track, paid as up to that much lower level through `H_t`. A row with no `P_shape`, or one below the
 * no-low-band floor ([TemperedConstants.NO_LOW_BAND_DBTP], guarded as `P_low` is), shapes nothing (k = 0).
 *
 * **The bound and `H_t`.** `B = P_full + T1 + T2 + T3` with `T1 = a·P_low` (`a ≥ 0`),
 * `T2 = σ·‖h‖₁·(P_A·(1 + ε_A) + D·P_full + √2·P_full·R(gate))` and `T3 = k·(P_shape + Δd·P_low)` (linear peaks);
 * `H_t = min(1, P_full/B)`. Tier 2's term is a bound whose constants are benched (`ε_A`, `D`), not a measurement of the output:
 * - **`|synth| ≤ ‖h‖₁·max A`.** The phase-halving divider's output is `s·√(A·(A + I)/2)` with `A = √(I² + Q²)` and
 *   `|I| ≤ A`, so `|out| ≤ A` at every sample for ANY state of its sign `s`; the post-filter is linear with impulse
 *   response ℓ1 norm `‖h‖₁`, so `|synth[n]| ≤ ‖h‖₁·max A` (a sample bound; the output's inter-sample excess is what ε covers, and ε is measured net of the dry file's own excess and is not folded into `B`).
 * - **`P_A`** is the scan's SAMPLE peak of `A` through the source band and the quadrature pair ([TemperedRow.sourceEnvelopePeakDbtp]),
 *   so from rest `A ≤ P_A` at the file's rate, at the file's samples. **`ε_A`** ([TemperedConstants.EPSILON_A]) is the BENCHED
 *   inter-sample allowance alone, not a proof: the continuous `A` can sit above its sample peak between samples.
 *   **`D`** ([TemperedConstants.rateTransferL1], keyed by the pair of rates, the one the scan ran at (the file's own, or a DSD source's decimator rate) and the stage's
 *   session rate, and by the corner) is the BENCHED absolute rate term: the scan runs at the file's rate and the stage at the session's, which may be any
 *   family rate, and `|A_stage − A_file| ≤ D·P_full` for a file band-limited to the LOWER Nyquist of the pair (the file's
 *   and the session's), in band and out (a relative term could not cover a skirt tone at a far lower level; this one does,
 *   at `D·P_full`). **Unbenched residual:** when the file's rate exceeds the session's, the session's resampler removes the
 *   content between the two Nyquists before the stage, while the scan, at the file's rate, still sees that content through
 *   the band-pass's far skirt; the bench does not cover that content. It is far below `D`'s 1e-4 step, but it is not
 *   claimed to be zero. A scan rate that is not a family rate has no
 *   `D`, so tier 2 is withheld for it, never guessed (the key is the rate the scan ran at, `scanSampleRateHz`, the file's own, or a DSD
 *   source's decimator rate).
 * - **After a MID-TRACK reset**, each branch's composite front (the source band, then that branch) started cold lacks the
 *   scan's history by at most `P_full·R_X(n)` at its `n`-th frame, `R_X(n) = Σ_{k>n}|h_X(k)|` the ℓ1 tail of its impulse
 *   response. The divider is fed zeros until BOTH tails are `≤ R(gate)` ([TemperedConstants.DIVIDER_GATE_TAIL_L1], 1e-3; `SubOctaveSynthesiser.gateFrames`), so from the gate's end `|I − I_true| ≤ P_full·R(gate)`
 *   and `|Q − Q_true| ≤ P_full·R(gate)`, and, `‖·‖₂` being a norm, `A ≤ A_true + √2·P_full·R(gate)`. The √2 is the margin
 *   term's: the two branches' errors may both reach their bound at once.
 * `Δd` is the settle window's residual ([TemperedConstants.SHAPING_SETTLE_RESIDUAL_D_DB], 0.0864 dB): after a mid-track reset the stage's follower may read `d` up to `Δd` above the scan's, so the shaping may
 * exceed the scan's `k·d·LP1(x)` by `k·Δd·|LP1(x)|`, at most `k·Δd·P_low`. `σ` and `k` themselves are unchanged
 * (`k·P_shape` stays the stated cost), so `B` grows only by the margins, and the net level, a loudness over the whole
 * track, is untouched.
 * A withheld tier's term is dropped, so a withheld tier costs no level. `‖h‖₁` has one source: the post-filter's ℓ1 norm taken
 * as its supremum over every family rate up to 768 kHz, per corner ([TemperedConstants.POST_FILTER_L1_SUPREMUM]).
 *
 * **The net level, exact for all three tiers.** The stage's output is
 * `H_t·(x + a·LP1x + k·s + σ·synth)`, `s = d·LP1(x)` at k = 1, so its K-weighted gated energy re the dry `K0` is
 * `1 + 2a·c_K + a²·d_K + 2k·xs + 2ak·ls + k²·ss + σ²·T2K` with the row's `xs`, `ls`, `ss` (the shaping's three K
 * products, scan scalars) and `T2K = Σ_b |K(f_b)|²·S_b` over the synthesis bands below the corner, `S_b`
 * read re `K0` through the stored reference and `|K(f_b)|²` the accumulator's own K design at the band centre
 * ([kWeightingPowerGainAt]; evaluated at [K_DESIGN_REFERENCE_RATE_HZ], the standard's reference rate, since the
 * bilinear warp of the K design moves its response at 40–125 Hz by under 1e-3 dB across the family rates, so the
 * figure has no per-session rate, as the shelf's analytic gain has none). The cross terms between the synthesis and
 * the rest are taken as zero (a disclosed assumption: the divider's output is phase-locked to its source, so
 * on a track that carries the octave below they are not zero; the figure is the expectation, not each track's).
 * `T2K` is 0 when the row has no reference (`bandReferenceDb` null: a gated row whose 100 or 125 Hz band holds no
 * energy; such a row is MEASURED, not caught by the absent-scalars predicate). That is exact, not a gap: the scan
 * forms `E_b` and `S_b` re the same reference, so a null reference leaves every `E_b` and `S_b` null, and with no
 * band that can constrain, [synthesisGain] returns σ = 0 — the row never reaches the energy sum with σ > 0.
 * [Tempered.netLevelDb] is `10·log10` of that energy plus `20·log10 H_t`.
 *
 * **The fourth term, the upper band's compensation (arch.DSP.1(d)).**
 * The stage adds `g·HP1(x)`, `HP1` the first-order high-pass at [TemperedConstants.UPPER_CORNER_HZ], and `g ≥ 0` is a function of the lift's own modelled loudness alone: `g₀ = max(1, √E₀) − 1`, the gain that would hand back exactly the loudness the lift added (`E₀` the energy line above, tiers 1 to 3). The one exception to
 * "never judges the highs" is a clamp that may only REDUCE `g`, and it is one closed-form limit, so
 * `g = min(g₀, g_q)`, with no net-sign test:
 * - **`g_q`, never past dry with the credit flowing.** The energy with the term is `E(g) = E₀ + 2g·X + g²·S`, `X = xh + a·lh + k·sh` and `S = hh` (the four K products the
 *   scan stores, [TemperedRow], each re the dry `K0`; the synthesis cross stays a disclosed zero, as tier 2's cross terms). `(1 + g)² ≤ E(g)` is `φ(g) = (S − 1)g² − 2b·g + C ≥ 0`
 *   with `C = E₀ − 1` and `b = 1 − X`; `S ≤ 1`, so `φ` is concave with `φ(0) ≥ 0` and the feasible set is `[0, g_q]`, `g_q = C/(b + √D)`, `D = b² − (S − 1)·C`, the smallest
 *   positive root evaluated without cancellation; `D < 0` or `b + √D ≤ 0` leaves it unbounded. (`Re(LP1*·HP1) < 0`, so the term can LOWER the modelled energy; this clamp is why
 *   the give-back never lifts the upper band past dry.)
 * - **The peak cost, `T4 = 2g·P_full`, at every session rate.** `‖h‖₁ < 2` for the first-order high-pass, and the bound is on TRUE peaks:
 *   `y_c(t) = Σ h[k]·x_c(t − kT)`, so `|HP1 x|_true ≤ ‖h‖₁·P_full`. The stored `P_high`'s VALUE sets nothing in the bound or the size: the 4x true-peak meter under-reads a high-passed peak by up to 3.55 dB on clipped
 *   near-Nyquist content at every family rate (worst-case test), so it is no trustworthy clip bound; it is checked for presence and finiteness only, as the row's "upper band measured" marker. With
 *   the ratio 2 and `B₀ ≥ P_full`, `H_t·(1 + g) = P_full·(1 + g)/(B₀ + 2g·P_full) ≤ 1` for every `g ≥ 0`, so the bound holds at every session rate with no rate branch.
 * `T4` joins the bound, `B = B₀ + T4`, `H_t = min(1, P_full/B)` stands, no limiter; `a` is still solved against `B_t` alone and the term does not
 * count toward the notch's target; [Tempered.netLevelDb] carries `E(g)`. The term is WITHHELD (`g = 0`, today's figures exactly, [Tempered.upperGain] 0) when `g₀ = 0`; when the row
 * has no upper figures (a scan rate at or below 6 kHz, [TemperedConstants.UPPER_CORNER_HZ]); when any of the four K products or the peak (the measured marker) is null or non-finite (never read as 0);
 * when the session rate is known and its Nyquist is at or below the corner (a resolver step, since it needs the rate); or when the clamp leaves no positive size. A null session
 * rate (the DSD launch's resolvability read) never changes whether the result is [Tempered].
 *
 * Identity is the answer whenever the stage must not run: a policy that refuses the processor
 * chain (BIT_PERFECT, the creed), the notch at 0, no tier enabled, a track without the low-band scalars, or the
 * "measured, no low band" sentinel, or a track whose low-band balance already meets or exceeds the notch's target
 * ([IdentityReason.AT_OR_ABOVE_TARGET]).
 */
sealed interface TemperedResolution {

    /** The stage does not run on this track, for [reason]. */
    data class Identity(val reason: IdentityReason) : TemperedResolution

    /**
     * The stage runs. [liftDb] (`20·log10(1 + a)`) and [shelfGain] (`a`) are tier 1's; [sigma] is tier 2's
     * synthesis gain and [shapingGain] tier 3's `k`; [boundLinear] is `B` and [headroomLinear] is `H_t`, the float
     * attenuation the stage applies to the whole track (1 when the bound sits at the file's peak). [netLevelDb] is
     * the track's loudness change through every enabled tier and `H_t`. False [reachesTarget] means tier 1 stops
     * short of `T_n`: the lift the target needs lay beyond the shelf's bound. [shelfGain] is never negative: the
     * stage lifts only. A withheld tier's gain is 0.
     *
     * The stage's instruction beyond the gains: [synthesisCornerHz] selects the synthesiser bank's corner (null
     * when tier 2 is inadmissible or withheld, so no synthesis runs); [shapingPeakLinear] is `P_shape`, 0 where
     * tier 3 has no term in `B`. The phase-halving divider needs no per-track figure: it has no hysteresis, so `P_A`
     * stays in the bound and the row and the stage takes nothing from it.
     */
    data class Tempered(
        val liftDb: Double,
        val shelfGain: Double,
        val boundLinear: Double,
        val headroomLinear: Double,
        val netLevelDb: Double,
        val reachesTarget: Boolean,
        val tiers: Set<TemperedTier>,
        val sigma: Double = 0.0,
        val shapingGain: Double = 0.0,
        val synthesisCornerHz: Double? = null,
        val shapingPeakLinear: Double = 0.0,
        /**
         * The USB lane's clip margin, dB: how far the stage's output may exceed the file's own peak when tier 3 holds
         * across rate families ([crossFamilyCeilingMarginDb]); 0 otherwise. The DIGITAL applied level is lowered by it on every arm (the clip pad), so a gain to the
         * ceiling never lands above 0 dBFS. HARDWARE takes no pad.
         */
        val crossFamilyMarginDb: Double = 0.0,
        /**
         * The fourth term's gain `g ≥ 0` (the class KDoc): the stage adds `g·HP1(x)` with `HP1` the first-order high-pass at
         * [TemperedConstants.UPPER_CORNER_HZ]. 0 where the term is withheld, and then every other figure is today's, exactly.
         */
        val upperGain: Double = 0.0,
    ) : TemperedResolution

    companion object {
        /**
         * Resolve [row] at the slider's [notch] (0 … [TemperedConstants.NOTCHES]) under [policy], with [tiers]
         * enabled. A null [row] is a track with no loudness measurement at all. [sessionRateHz] is the rate the stage runs at
         * (the one its `TemperedProcessor` was built at), the second key of tier 2's rate term `D` with the row's scan rate;
         * null where it is not yet known (the DSD launch's resolvability read), which takes `D`'s worst case over the session
         * rates (conservative, costs level, never changes whether the result is [Tempered]). A session rate outside the
         * family withholds tier 2, as an off-family scan rate does.
         */
        fun resolve(
            row: TemperedRow?,
            notch: Int,
            policy: FidelityPolicy,
            tiers: Set<TemperedTier>,
            sessionRateHz: Int? = null,
        ): TemperedResolution {
            require(notch in 0..TemperedConstants.NOTCHES) { "notch $notch outside 0..${TemperedConstants.NOTCHES}" }
            if (policy.refusesProcessorChain()) return Identity(IdentityReason.POLICY_REFUSES)
            if (notch == 0) return Identity(IdentityReason.SLIDER_AT_ZERO)
            if (tiers.isEmpty()) return Identity(IdentityReason.NO_TIER_ENABLED)
            if (row == null ||
                lowBandScalarsAbsent(
                    row.lowPeakDbtp, row.lowCornerHz, row.shelfLoudnessCross, row.shapingPeakDbtp, row.shapingLoudnessPower,
                    row.sourceEnvelopePeakDbtp, row.scanSampleRateHz, row.upperPeakDbtp,
                )
            ) {
                return Identity(IdentityReason.NOT_MEASURED)
            }
            val bt = row.lowBandLevelDb
            val corner = row.lowCornerHz
            val c = row.shelfLowCross
            val d = row.shelfLowPower
            val cK = row.shelfLoudnessCross
            val dK = row.shelfLoudnessPower
            val pLow = row.lowPeakDbtp ?: return Identity(IdentityReason.NOT_MEASURED)
            if (bt == null || corner == null || c == null || d == null || cK == null || dK == null ||
                !bt.isFinite() || !c.isFinite() || !d.isFinite() || !cK.isFinite() || !dK.isFinite() ||
                !(d > 0.0) || pLow < TemperedConstants.NO_LOW_BAND_DBTP
            ) {
                return Identity(IdentityReason.NO_LOW_BAND)
            }

            // Lift only, untouched: a track already at or above the notch's target is not
            // touched by any tier, whatever the tier mask.
            if (bt >= TemperedConstants.notchTargetDb(notch)) return Identity(IdentityReason.AT_OR_ABOVE_TARGET)

            val slide = (TemperedConstants.NOTCHES - notch) * TemperedConstants.NOTCH_STEP_DB
            val (a, reaches) = if (TemperedTier.LIFT in tiers) shelfGainFor(TemperedConstants.notchTargetDb(notch) - bt, c, d) else 0.0 to true
            val pFull = linear(row.fullPeakDbtp)
            // P_A is tier 2's bound term: a figure that is not a finite positive peak withholds synthesis here, so the bound
            // is never built on it.
            val pA = row.sourceEnvelopePeakDbtp?.let(::linear)?.takeIf { it.isFinite() && it > 0.0 }
            val cornerIndex = TemperedConstants.ADMISSIBLE_CORNERS_HZ.indexOfFirst { it == corner }
            // D is keyed by the rate the scan ran at (a null rate never reaches here: the row is NOT_MEASURED above); a rate
            // outside the family has no bound for tier 2, which is withheld (tiers 1 and 3 are kept).
            val fileRate = row.scanSampleRateHz?.takeIf { TemperedConstants.isFamilyRate(it) }
            val sessionRateOk = sessionRateHz == null || TemperedConstants.isFamilyRate(sessionRateHz)
            val synthesis = TemperedTier.SYNTHESIS in tiers && cornerIndex >= 0 && pA != null && fileRate != null && sessionRateOk
            val sigma = if (synthesis) synthesisGain(a, corner, slide, row.emptyBandsDb(), row.synthBandsDb()) else 0.0
            val pShapeDb = row.shapingPeakDbtp
            val shaping = TemperedTier.SHAPING in tiers && pShapeDb != null && pShapeDb >= TemperedConstants.NO_LOW_BAND_DBTP
            val pShape = if (shaping) linear(pShapeDb!!) else 0.0
            val k = if (shaping) shapingGainFor(notch, pFull, pShape) else 0.0
            val l1 = if (cornerIndex >= 0) TemperedConstants.POST_FILTER_L1_SUPREMUM[cornerIndex] else 0.0
            val bound0 = pFull + a * linear(pLow) + synthesisBoundTerm(sigma, l1, pA ?: 0.0, pFull, fileRate ?: 0, sessionRateHz, corner) + shapingBoundTerm(k, pShape, linear(pLow))
            val t2k = if (synthesis) synthesisLoudnessWeight(corner, row.synthBandsDb(), row.bandReferenceDb) else 0.0
            val xs = row.shapingLoudnessCross ?: 0.0
            val ls = row.shapingShelfLoudnessCross ?: 0.0
            val ss = row.shapingLoudnessPower ?: 0.0
            val energy0 = 1.0 + 2.0 * a * cK + a * a * dK + 2.0 * k * xs + 2.0 * a * k * ls + k * k * ss + sigma * sigma * t2k
            // The fourth term (the class KDoc): g = 0 is today's bound, headroom and energy exactly; nothing below runs for it.
            val upper = upperTerm(row, a, k, energy0, bound0, pFull, sessionRateHz)
            val upperOn = upper.gain > 0.0
            val bound = if (upperOn) bound0 + upper.gain * UPPER_BOUND_L1 * pFull else bound0
            val headroom = min(1.0, pFull / bound)
            val energy = if (upperOn) energy0 + 2.0 * upper.gain * upper.cross + upper.gain * upper.gain * upper.power else energy0
            return Tempered(
                liftDb = 20.0 * log10(1.0 + a),
                shelfGain = a,
                boundLinear = bound,
                headroomLinear = headroom,
                netLevelDb = 10.0 * log10(max(energy, MIN_ENERGY_RATIO)) + 20.0 * log10(headroom),
                reachesTarget = reaches,
                tiers = tiers,
                sigma = sigma,
                shapingGain = k,
                synthesisCornerHz = if (synthesis) corner else null,
                shapingPeakLinear = pShape,
                upperGain = upper.gain,
                crossFamilyMarginDb = if (k > 0.0 && fileRate != null && sessionRateHz != null && TemperedConstants.isRate441Ladder(fileRate) != TemperedConstants.isRate441Ladder(sessionRateHz)) crossFamilyCeilingMarginDb(notch) else 0.0,
            )
        }

        /**
         * The fourth term's size and its figures (the class KDoc), from the row's stored upper-band figures: [energy0] is `E₀`, [bound0] is `B₀`, [pFull] linear,
         * [a] and [k] tier 1's and tier 3's gains. [UpperTerm.NONE] (the term withheld) for any of: `g₀ = 0`; a known [sessionRateHz] whose Nyquist is at or below
         * [TemperedConstants.UPPER_CORNER_HZ]; a null or non-finite peak or K product (a null is never read as 0); a `P_full` that is not a finite positive peak; a clamp that leaves
         * no positive size.
         */
        internal fun upperTerm(row: TemperedRow, a: Double, k: Double, energy0: Double, bound0: Double, pFull: Double, sessionRateHz: Int?): UpperTerm {
            val g0 = max(1.0, sqrt(energy0)) - 1.0
            if (!(g0 > 0.0) || !g0.isFinite()) return UpperTerm.NONE
            if (sessionRateHz != null && !LowBandScanSeries.upperBandMeasurable(sessionRateHz)) return UpperTerm.NONE
            val peakDb = row.upperPeakDbtp
            val xh = row.upperLoudnessCross
            val lh = row.upperShelfLoudnessCross
            val sh = row.upperShapingLoudnessCross
            val hh = row.upperLoudnessPower
            if (peakDb == null || xh == null || lh == null || sh == null || hh == null ||
                !peakDb.isFinite() || !xh.isFinite() || !lh.isFinite() || !sh.isFinite() || !hh.isFinite() ||
                !(pFull > 0.0) || !pFull.isFinite() || !bound0.isFinite()
            ) {
                return UpperTerm.NONE
            }
            val cross = xh + a * lh + k * sh
            val c = energy0 - 1.0
            val b = 1.0 - cross
            val discriminant = b * b - (hh - 1.0) * c
            val gq = if (discriminant < 0.0) Double.POSITIVE_INFINITY else {
                val denominator = b + sqrt(discriminant)
                if (denominator <= 0.0) Double.POSITIVE_INFINITY else c / denominator
            }
            val g = min(g0, gq)
            return if (g > 0.0 && g.isFinite()) UpperTerm(g, cross, hh) else UpperTerm.NONE
        }

        /** Notch [notch]'s stated shaping cost `C(n)`, dB re the track's own peak: [TemperedConstants.SHAPING_COST_FULL_DB]·n/[TemperedConstants.NOTCHES]. */
        fun shapingCostDb(notch: Int): Double = TemperedConstants.SHAPING_COST_FULL_DB * notch / TemperedConstants.NOTCHES

        /**
         * The USB lane's clip margin at [notch], dB: how far, at most, the
         * stage's output may sit above `P_full` when tier 3's follower holds across rate families, from the cross-family follower drift (`d` drifts up to [TemperedConstants.CROSS_FAMILY_FOLLOWER_DRIFT_DB],
         * 0.9 dB, factor `10^(0.9/20)` = 1.1092, where `B` already carries the settle margin `Δd`, factor `1 + 0.01` = 1.0100).
         *
         * **Hand-figure.** With `T3 = k·P_shape = (10^(C(n)/20) − 1)·P_full` (the stated cost, linear): the shaping term the stage adds beyond
         * `B`'s is at most `(1.1092 − 1.0100)·T3 = e·T3`, `e = 0.0992`, so the output is at most `H_t·(B + e·T3)`. Tier 3 is in `B`, so
         * `B ≥ P_full + T3` and `H_t = P_full/B < 1` (any `T3 > 0`), whence the output is at most `P_full·(1 + e·T3/B) ≤ P_full·(1 + e·t/(1 + t))`
         * with `t = 10^(C(n)/20) − 1`. At the full slider (`C` = 3.0 dB, `t` = 0.4125) that is `1 + 0.0992·0.4125/1.4125` = 1.02896, **+0.248 dB**
         * over `P_full`. It scales down with the notch
         * (notch 1: `t` = 0.0350, +0.03 dB) and is 0 at notch 0 (the stage does not run). The figure is the clip pad: the DIGITAL applied level
         * is lowered by it on every outcome (never the ceiling, so it is not doubled with the boost bound); HARDWARE takes none (the Feature Unit carries no digital pad).
         */
        fun crossFamilyCeilingMarginDb(notch: Int): Double {
            val t = 10.0.pow(shapingCostDb(notch) / 20.0) - 1.0
            val e = 10.0.pow(TemperedConstants.CROSS_FAMILY_FOLLOWER_DRIFT_DB / 20.0) - (1.0 + TemperedConstants.SHAPING_SETTLE_GAP_RE_FLOOR)
            return 20.0 * log10(1.0 + e * t / (1.0 + t))
        }

        /**
         * Tier 3's `k` (the class KDoc): `(10^(C(n)/20) − 1)·P_full / P_shape`, with [pFull] and [pShape] linear true
         * peaks, so `k·P_shape` costs exactly `C(n)` dB of the file's own peak in `B`.
         */
        internal fun shapingGainFor(notch: Int, pFull: Double, pShape: Double): Double =
            (10.0.pow(shapingCostDb(notch) / 20.0) - 1.0) * pFull / pShape

        /**
         * T2 (the class KDoc): `σ·‖h‖₁·(P_A·(1 + ε_A) + D·P_full + √2·P_full·R(gate))`, tier 2's ℓ1 bound on the divider's envelope
         * plus the inter-sample allowance, the absolute rate term `D` for the pair ([TemperedConstants.rateTransferL1] at the
         * file's [fileRateHz], the stage's [sessionRateHz] and [cornerHz]; a null [sessionRateHz] takes the worst case over
         * the session rates, [TemperedConstants.rateTransferL1WorstCase]) and the gate's residual margin, with [pA] and [pFull]
         * linear peaks and [l1] the corner's pinned `‖h‖₁`. 0 at σ = 0, where no rate or corner is read (a withheld tier has neither).
         */
        internal fun synthesisBoundTerm(
            sigma: Double,
            l1: Double,
            pA: Double,
            pFull: Double,
            fileRateHz: Int,
            sessionRateHz: Int?,
            cornerHz: Double,
        ): Double =
            if (sigma == 0.0) 0.0 else sigma * l1 * (
                pA * (1.0 + TemperedConstants.EPSILON_A) +
                    (if (sessionRateHz == null) TemperedConstants.rateTransferL1WorstCase(fileRateHz, cornerHz)
                    else TemperedConstants.rateTransferL1(fileRateHz, sessionRateHz, cornerHz)) * pFull +
                    SQRT2 * pFull * TemperedConstants.DIVIDER_GATE_TAIL_L1
                )

        /**
         * T3 (the class KDoc): `k·(P_shape + Δd·P_low)`, the shaping's stated cost plus the settle window's residual
         * margin, with [pShape] and [pLow] linear true peaks. 0 at k = 0.
         */
        internal fun shapingBoundTerm(k: Double, pShape: Double, pLow: Double): Double =
            k * (pShape + TemperedConstants.SHAPING_SETTLE_RESIDUAL_D_DB * pLow)

        /**
         * `T2K = Σ_b |K(f_b)|²·S_b` re `K0` over the synthesis bands below [cornerHz] (the class KDoc): [synthBandsDb]
         * is `S_b` re the reference and [referenceDb] the reference re `K0`, both in dB; a band with no figure
         * contributes nothing, and a null reference gives 0 — exact, since the same null reference leaves every `S_b`
         * null and [synthesisGain] at σ = 0 (the class KDoc).
         */
        internal fun synthesisLoudnessWeight(cornerHz: Double, synthBandsDb: Array<Double?>, referenceDb: Double?): Double {
            val reference = referenceDb ?: return 0.0
            var sum = 0.0
            for (i in TemperedConstants.SYNTHESIS_BANDS_HZ.indices) {
                if (TemperedConstants.SYNTHESIS_BANDS_HZ[i] >= cornerHz) break
                val s = synthBandsDb[i] ?: continue
                sum += kWeightingPowerGainAt(TemperedConstants.THIRD_OCTAVE_CENTRES_HZ[TemperedConstants.SYNTHESIS_BAND_INDEX[i]]) *
                    10.0.pow((s + reference) / 10.0)
            }
            return sum
        }

        /**
         * `|K(f)|²`, the K-weighting's power gain at [frequencyHz] from the accumulator's own design
         * ([LoudnessAccumulator.kWeightingSections]) at [K_DESIGN_REFERENCE_RATE_HZ] (the class KDoc: rate-free to
         * under 1e-3 dB at 40–125 Hz across the family rates).
         */
        internal fun kWeightingPowerGainAt(frequencyHz: Double): Double {
            val r = K_WEIGHTING.responseAt(2.0 * PI * frequencyHz / K_DESIGN_REFERENCE_RATE_HZ)
            return r.re * r.re + r.im * r.im
        }

        /**
         * The shelf gain `a ≥ 0` that moves `B_t` up by [wantDb] (> 0; the caller has already returned
         * [IdentityReason.AT_OR_ABOVE_TARGET] for a track at or above target): the non-negative root of
         * `d·a² + 2c·a + (1 − R) = 0`, `R = 10^(wantDb/10) > 1`, which is `(−c + √(c² + d(R − 1)))/d`; the other root
         * is negative, and so is never taken even when `c < 0`. Evaluated cancellation-free as
         * `(R − 1)/(c + √disc)` (equal to `(−c + √disc)/d`; the denominator is positive since `√disc > |c|`). Then held
         * at [A_MAX]. The flag is true when the bound did not move it. The old cut branches (the root nearest 0, the closest approach `−c/d`, `A_MIN`) are
         * gone: with `R > 1` the discriminant is positive and no cut is ever asked.
         */
        private fun shelfGainFor(wantDb: Double, c: Double, d: Double): Pair<Double, Boolean> {
            // The caller guarantees wantDb > 0, d > 0 and finite scalars (the NO_LOW_BAND and AT_OR_ABOVE_TARGET guards), so no guard here.
            val r = 10.0.pow(wantDb / 10.0)
            val unbounded = (r - 1.0) / (c + sqrt(c * c + d * (r - 1.0)))
            val a = unbounded.coerceAtMost(A_MAX)
            return a to (a == unbounded)
        }

        /**
         * Tier 2's σ (the class KDoc): over the profile's bands below [cornerHz], with [emptyBandsDb] (`E_b`, dB re
         * the reference; null is a band with no energy) and [synthBandsDb] (`S_b` at σ = 1, dB re the same; null
         * cannot constrain), the profile lowered by [slideDb], after tier 1's shelf gain [a] at the band centre.
         */
        internal fun synthesisGain(
            a: Double,
            cornerHz: Double,
            slideDb: Double,
            emptyBandsDb: Array<Double?>,
            synthBandsDb: Array<Double?>,
        ): Double {
            var sigma = Double.POSITIVE_INFINITY
            for (i in TemperedConstants.SYNTHESIS_BANDS_HZ.indices) {
                if (TemperedConstants.SYNTHESIS_BANDS_HZ[i] >= cornerHz) break
                val s = synthBandsDb[i]?.let { 10.0.pow(it / 10.0) } ?: continue
                if (!(s > 0.0)) continue
                val e = emptyBandsDb[i]?.let { 10.0.pow(it / 10.0) } ?: 0.0
                val m = 10.0.pow((TemperedConstants.SYNTHESIS_PROFILE_DB[i] - slideDb) / 10.0)
                val filled = shelfPowerGainAt(a, TemperedConstants.THIRD_OCTAVE_CENTRES_HZ[TemperedConstants.SYNTHESIS_BAND_INDEX[i]]) * e
                val needed = sqrt(max(0.0, m - filled) / s)
                if (needed < sigma) sigma = needed
            }
            return if (sigma.isFinite()) sigma else 0.0
        }

        /**
         * `|1 + a·LP1(f)|²`: the shelf's power gain at [frequencyHz], from the analytic first-order response
         * `LP1(f) = 1/(1 + j·f/f_c)`: `(1 + a/(1 + r²))² + (a·r/(1 + r²))²` with `r = f/f_c`.
         * Rate-free by design; the production bilinear `LP1` sits within 2e-5 of it at 48 kHz.
         */
        internal fun shelfPowerGainAt(a: Double, frequencyHz: Double): Double {
            val r = frequencyHz / TemperedConstants.SHELF_CORNER_HZ
            val re = 1.0 / (1.0 + r * r)
            val im = -r / (1.0 + r * r)
            val gr = 1.0 + a * re
            val gi = a * im
            return gr * gr + gi * gi
        }

        /** `‖h‖₁` bound of the first-order high-pass, `< 2`: the fourth term's peak cost is `2g·P_full` (the class KDoc). */
        private const val UPPER_BOUND_L1 = 2.0
        private val A_MAX = 10.0.pow(TemperedConstants.SHELF_BOUND_DB / 20.0) - 1.0
        private const val MIN_ENERGY_RATIO = 1.0e-12
        private val SQRT2 = sqrt(2.0)

        /** BS.1770's reference rate, at which the K design's band-centre gains are read (the class KDoc). */
        internal const val K_DESIGN_REFERENCE_RATE_HZ = 48_000
        private val K_WEIGHTING = LoudnessAccumulator.kWeightingSections(K_DESIGN_REFERENCE_RATE_HZ)

        private fun linear(dbtp: Double): Double = 10.0.pow(dbtp / 20.0)
    }
}

/**
 * The fourth term as the resolver sized it (the class KDoc): [gain] is `g` (so `T4 = 2g·P_full`), [cross] `X = xh + a·lh + k·sh` and [power] `S = hh`, the
 * two figures `E(g) = E₀ + 2g·X + g²·S` reads. [NONE] is the term withheld.
 */
internal data class UpperTerm(val gain: Double, val cross: Double, val power: Double) {
    companion object {
        val NONE = UpperTerm(0.0, 0.0, 0.0)
    }
}

/**
 * The resolution shown for what is heard, stamped with the notch it was resolved at: the surface compares the live notch against [notch] to know whether a release has landed. [notch] is the
 * stage's own slider value at the resolve (0 … [TemperedConstants.NOTCHES]; 0 when the toggle is off). [songId] is the song the
 * resolution was resolved for (0 when none is known), so the surface reads that song's row, never a neighbour's across a
 * drain window.
 */
data class TemperedDisplay(val resolution: TemperedResolution, val notch: Int, val songId: Long = 0L)

/** Why a track resolves to [TemperedResolution.Identity]. Each is a truth the surface can name. */
enum class IdentityReason {
    /** The fidelity policy refuses the processor chain (BIT_PERFECT, MODULATED_DSD). */
    POLICY_REFUSES,
    /** The slider is at notch 0: no stage, bit-identical output. */
    SLIDER_AT_ZERO,
    /** No tier is enabled. */
    NO_TIER_ENABLED,
    /** No scan has measured the track's low-band scalars ("Play untouched"). */
    NOT_MEASURED,
    /** The "measured, no low band" sentinel, no energy where the shelf acts, or a non-finite scalar. */
    NO_LOW_BAND,
    /**
     * The track's low-band balance already meets or exceeds the notch's target; it plays untouched. No tier runs, whatever the tier mask.
     */
    AT_OR_ABOVE_TARGET,
    /**
     * The session's regime is fixed native DSD or DoP: the track is not demoted mid-session, even
     * when it resolves; a change of resolvability takes effect at DSD_REGIME_REBUILD or the next build.
     */
    FIXED_DSD_REGIME,
    /**
     * The session's stage could not be built (its construction threw and the session proceeds without it): the
     * readout follows the stage, so nothing is shown as running. Set by `TemperedPublisher.stageUnavailable`, until
     * the next cold start. Resolution itself never returns it.
     */
    STAGE_UNAVAILABLE,
}

/** The stage's tiers: tier 1 the shelf, tier 2 synthesis, tier 3 shaping. */
enum class TemperedTier { LIFT, SYNTHESIS, SHAPING }

/**
 * The row inputs the resolver reads: `P_full` and the low-band scan scalars of one loudness measurement. Carried by
 * the drain-swap pending entry and the session, so no resolution needs a DAO read in the engine.
 */
data class TemperedRow(
    val fullPeakDbtp: Double,
    val lowBandLevelDb: Double?,
    val lowCornerHz: Double?,
    val lowPeakDbtp: Double?,
    val sourceEnvelopePeakDbtp: Double?,
    val shelfLowCross: Double?,
    val shelfLowPower: Double?,
    val shelfLoudnessCross: Double?,
    val shelfLoudnessPower: Double?,
    val emptyBand40Db: Double? = null,
    val emptyBand50Db: Double? = null,
    val emptyBand63Db: Double? = null,
    val emptyBand80Db: Double? = null,
    val synthBand40Db: Double? = null,
    val synthBand50Db: Double? = null,
    val synthBand63Db: Double? = null,
    val synthBand80Db: Double? = null,
    val shapingPeakDbtp: Double? = null,
    val bandReferenceDb: Double? = null,
    val shapingLoudnessCross: Double? = null,
    val shapingShelfLoudnessCross: Double? = null,
    val shapingLoudnessPower: Double? = null,
    /**
     * The rate the low-band scan ran at, Hz (`LoudnessMeasurementEntity.scanSampleRateHz`; the file's rate, or a DSD source's
     * decimator rate), the key of tier 2's absolute rate term `D` ([TemperedConstants.rateTransferL1]). Null on an
     * admissible-corner row resolves NOT_MEASURED (as a null `P_A` does); a rate outside the family withholds tier 2.
     */
    val scanSampleRateHz: Int? = null,
    /**
     * `P_high` (`LoudnessMeasurementEntity.upperPeakDbtp`): the SAMPLE peak of `HP1(x)`, dB (the name keeps `Dbtp`; not a true peak). Carried for the resolver's NOT_MEASURED
     * test (the one shared predicate, [lowBandScalarsAbsent]) and as the marker that the upper band was measured (its value sets nothing; presence and finiteness only). Null at a scan rate at or below 6 kHz.
     */
    val upperPeakDbtp: Double? = null,
    /** `xh`, `lh`, `sh` (at k = 1) and `hh`: the four upper-band K products, each re the dry `K0` (the entity's `upperLoudnessCross`, `upperShelfLoudnessCross`, `upperShapingLoudnessCross`, `upperLoudnessPower`); null as [upperPeakDbtp], and with no gated block. A null is never read as 0. */
    val upperLoudnessCross: Double? = null,
    val upperShelfLoudnessCross: Double? = null,
    val upperShapingLoudnessCross: Double? = null,
    val upperLoudnessPower: Double? = null,
) {
    /** `E_b` for 40, 50, 63, 80 Hz, indexed as [TemperedConstants.SYNTHESIS_BANDS_HZ]. */
    fun emptyBandsDb(): Array<Double?> = TemperedConstants.synthesisBandArray(emptyBand40Db, emptyBand50Db, emptyBand63Db, emptyBand80Db)

    /** `S_b` for 40, 50, 63, 80 Hz, indexed as [TemperedConstants.SYNTHESIS_BANDS_HZ]. */
    fun synthBandsDb(): Array<Double?> = TemperedConstants.synthesisBandArray(synthBand40Db, synthBand50Db, synthBand63Db, synthBand80Db)

    companion object {
        fun of(entity: LoudnessMeasurementEntity): TemperedRow = TemperedRow(
            fullPeakDbtp = entity.truePeakDbtp,
            lowBandLevelDb = entity.lowBandLevelDb,
            lowCornerHz = entity.lowCornerHz,
            lowPeakDbtp = entity.lowPeakDbtp,
            sourceEnvelopePeakDbtp = entity.sourceEnvelopePeakDbtp,
            shelfLowCross = entity.shelfLowCross,
            shelfLowPower = entity.shelfLowPower,
            shelfLoudnessCross = entity.shelfLoudnessCross,
            shelfLoudnessPower = entity.shelfLoudnessPower,
            emptyBand40Db = entity.emptyBand40Db,
            emptyBand50Db = entity.emptyBand50Db,
            emptyBand63Db = entity.emptyBand63Db,
            emptyBand80Db = entity.emptyBand80Db,
            synthBand40Db = entity.synthBand40Db,
            synthBand50Db = entity.synthBand50Db,
            synthBand63Db = entity.synthBand63Db,
            synthBand80Db = entity.synthBand80Db,
            shapingPeakDbtp = entity.shapingPeakDbtp,
            bandReferenceDb = entity.bandReferenceDb,
            shapingLoudnessCross = entity.shapingLoudnessCross,
            shapingShelfLoudnessCross = entity.shapingShelfLoudnessCross,
            shapingLoudnessPower = entity.shapingLoudnessPower,
            scanSampleRateHz = entity.scanSampleRateHz,
            upperPeakDbtp = entity.upperPeakDbtp,
            upperLoudnessCross = entity.upperLoudnessCross,
            upperShelfLoudnessCross = entity.upperShelfLoudnessCross,
            upperShapingLoudnessCross = entity.upperShapingLoudnessCross,
            upperLoudnessPower = entity.upperLoudnessPower,
        )
    }
}
