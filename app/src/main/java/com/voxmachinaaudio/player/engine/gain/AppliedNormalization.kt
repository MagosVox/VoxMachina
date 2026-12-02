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

package com.voxmachinaaudio.player.engine.gain

import com.voxmachinaaudio.player.audio.hvc.HvcRangeClamp
import com.voxmachinaaudio.player.audio.hvc.HvcVolumeRange

/**
 * The sentinel for "no ceiling": a cut, a SafeDuck, a ReplayGain or a NONE level has no
 * ceiling, so it stays unbounded as it always was. A finite maximum, not infinity, so the same value can travel to the
 * native transport as its pass-through sentinel (`FLT_MAX`).
 */
public const val NO_CEILING_DB: Float = Float.MAX_VALUE

/**
 * The pair the native transport carries as ONE unit: the normalization [factor] (linear,
 * uncapped for a measured level: want plus credit) and its [ceiling] (linear; [NO_CEILING_DB] is the pass-through sentinel,
 * `FLT_MAX`). Natively `ApplyGain` forms `min(factor, ceiling / max(gL, gR))`, so the bound is formed against the actual lever
 * pair. Factor and ceiling never travel apart: no chunk sees a new factor with an old ceiling.
 */
public data class NormalizationPair(val factor: Float, val ceiling: Float) {
    public companion object {
        /** No normalization on the wire: unity factor, no ceiling. */
        public val UNITY: NormalizationPair = NormalizationPair(1.0f, NO_CEILING_DB)
    }
}

/** Which limit, if any, held the applied normalization below what was wanted. */
public enum class NormalizationLimit {
    /** Nothing held it: the applied level is the wanted level. */
    NONE,

    /** A boost was called for and the track has no valid true peak to bound it, so none was granted (DIGITAL). */
    NO_PEAK,

    /** A boost was held at the file's own true-peak ceiling (DIGITAL). */
    PEAK_CEILING,

    /** The level was held at the hardware bound, `min(range.maxDb, max(0 dB, volume))` (HARDWARE). */
    HARDWARE_BOUND,
}

/**
 * The measured-loudness level, sink-neutral: the pair the controller holds. [wantDb] is the
 * normaliser's own uncapped want for the track; [creditDb] the level BassPrint's stage took away that the normaliser is to
 * give back (zero unless the selection is [creditable] and a resolution returned one); [ceilingDb] and [peakValid] are the
 * file's true-peak ceiling. Each sink derives its own applied level from it at read ([appliedNormalization]); no
 * sink-specific value is ever stored. [songId] names the track the level belongs to, so a mid-track reset site re-credits only
 * the track whose want it holds.
 */
public data class LoudnessLevel(
    val songId: Long,
    val wantDb: Float,
    val creditDb: Float,
    val ceilingDb: Float,
    val peakValid: Boolean,
    val creditable: Boolean,
    /**
     * The USB lane's clip pad, dB, at or above 0: while above 0 (a
     * stage holding tier 3 across rate families), the DIGITAL applied gain is lowered by it on EVERY outcome of this level, a boost, a cut, a SafeDuck or a
     * tag-bootstrap alike, after the law's own bound is formed ([appliedNormalization]'s `padDb`). It is carried by the stage's resolution beside the credit
     * (ONE evaluation), and DIGITAL only: HARDWARE derives nothing from it. The file's ceiling is NOT lowered by it, so the pad is never doubled with the boost
     * bound, and the `boostLimit` disclosure reads the same ceiling the native pair does.
     */
    val marginDb: Float = 0f,
) {
    public companion object {
        /** Unity: no want, no credit, no ceiling. */
        public val UNITY: LoudnessLevel = LoudnessLevel(0L, 0f, 0f, NO_CEILING_DB, true, false)
    }
}

/**
 * The native transport's own sanitizer for a BOOST ceiling, mirrored (N4): a ceiling whose dB is non-finite or at the sentinel,
 * or whose linear value `10^(dB/20)` overflows or underflows to a non-finite or non-positive float, fails CLOSED to a 0 dB
 * ceiling (linear 1.0), never to the pass-through sentinel. The pair sent to native and the displayed level both read it.
 */
internal fun failClosedCeilingDb(ceilingDb: Float): Float {
    if (!ceilingDb.isFinite() || ceilingDb >= NO_CEILING_DB) return 0f
    val linear = Math.pow(10.0, ceilingDb.toDouble() / 20.0).toFloat()
    return if (linear.isFinite() && linear > 0f) ceilingDb else 0f
}

/**
 * What a sink applies, as [appliedNormalization] derives it: [appliedDb] the level applied; [returnedDb] the part of the credit
 * that reached the listener (the applied level less the applied level without the credit); [limit] what held it.
 */
public data class AppliedNormalization(
    val appliedDb: Float,
    val returnedDb: Float,
    val limit: NormalizationLimit,
)

/**
 * The display-side MIRROR of the native normalization law per sink. The statement of the
 * DIGITAL law is the native `min` in `ApplyGain` (one formation function); this reads it for display, so the controller's
 * derivation, the readout, the Legible Gain rows, the Pipeline Card, the hardware getter and the Passage's levels agree
 * with what the stage applies.
 *
 * - **DIGITAL.** `norm_eff = min(norm, ceiling / max(gL, gR))`, in dB `min(total, ceilingDb - leverMaxDb)`, where [leverMaxLinear]
 *   is `max` of the USER lever pair (DVC x balance, no duck: the duck is applied in full after the bound), at most 1, so a
 *   lowered volume leaves room. A total that is not a boost (`want + credit <= 0`) has no ceiling and is unbounded; a boost is
 *   held at the file's ceiling ([ceilingDb], failing closed to 0 dB when it overflows, [failClosedCeilingDb]); a boost with no
 *   valid peak ([peakValid] false) carries a ceiling of 0 dB, so none is granted. [unbounded] states that the source carries
 *   no ceiling at all (ReplayGain, whose own scalar is peak-limited): the bound is skipped. A muted lever pair (0) has no
 *   division: the result is silence either way and the total stands.
 * - **HARDWARE.** The file's ceiling does not apply: the Feature Unit never lifts the stream above its own level. The bound is
 *   the unit's: `ceilHw = min(range.maxDb, max(0 dB, volumeDb))` and `applied = min(total, ceilHw - volumeDb)`, so
 *   normalization never lifts the unit above unity or above the DAC's maximum, and a positive volume of the listener's own is
 *   never raised by it, only lowered. A null [range] carries no bound (the fallback clamp at dispatch is unchanged).
 * - **The clip pad ([padDb]).** On DIGITAL, after the law above is formed, the applied level is lowered by
 *   [padDb] on EVERY outcome, a cut and an unbounded level included: `applied = law(...) - padDb`. The ceiling is never lowered by it (the pad is the only
 *   place it acts, never doubled with the boost bound), and [AppliedNormalization.returnedDb] is untouched (both sides of the difference carry it). HARDWARE
 *   and DISABLED ignore it: DIGITAL only. Hand-figures, pad `0.248 dB`, lever 0 dB: a boost held at its ceiling (want `+6`, ceiling `+3`): `min(6, 3) - 0.248` =
 *   `+2.752` dB; a boost the ceiling does not hold (want `+2`, ceiling `+3`): `min(2, 3) - 0.248` = `+1.752` dB; a cut (`-6`): `-6 - 0.248` = `-6.248` dB; a
 *   SafeDuck (`-3`): `-3.248` dB. On the wire the pad rides the pair, factor and ceiling both scaled by `10^(-pad/20)`, so the native `min(factor, ceiling / lever)`
 *   is exactly `10^(-pad/20)` times the unpadded `min`: the same value, formed once.
 * - **DISABLED.** No sink carries normalization: nothing is applied.
 * - [quantize] (display only): the HARDWARE level shown is what the unit LANDS on its grid ([HvcRangeClamp.landedNormalizationDb]).
 *
 * Pure; the argument is the sink-neutral level. [wantDb] is the track's own want and [creditDb] the credit, kept apart so the
 * returned level can be stated.
 */
internal fun appliedNormalization(
    sink: RgSink,
    wantDb: Float,
    creditDb: Float,
    ceilingDb: Float,
    peakValid: Boolean,
    volumeDb: Float,
    range: HvcVolumeRange?,
    leverMaxLinear: Float = 1f,
    unbounded: Boolean = false,
    quantize: Boolean = false,
    padDb: Float = 0f,
): AppliedNormalization {
    // N7: the lever's dB is formed once and handed down; both applyLaw calls share it.
    val leverDb =
        if (leverMaxLinear > 0f && leverMaxLinear < 1f) (20.0 * Math.log10(leverMaxLinear.toDouble())).toFloat() else 0f
    val pad = padDb.coerceAtLeast(0f)
    val withCredit = applyLaw(sink, wantDb + creditDb, ceilingDb, peakValid, volumeDb, range, leverDb, unbounded, quantize, pad)
    if (creditDb == 0f) return AppliedNormalization(withCredit.first, 0f, withCredit.second)
    val withoutCredit = applyLaw(sink, wantDb, ceilingDb, peakValid, volumeDb, range, leverDb, unbounded, quantize, pad)
    return AppliedNormalization(withCredit.first, withCredit.first - withoutCredit.first, withCredit.second)
}

private fun applyLaw(
    sink: RgSink,
    totalDb: Float,
    ceilingDb: Float,
    peakValid: Boolean,
    volumeDb: Float,
    range: HvcVolumeRange?,
    leverDb: Float,
    unbounded: Boolean,
    quantize: Boolean,
    padDb: Float,
): Pair<Float, NormalizationLimit> = when (sink) {
    RgSink.DISABLED -> 0f to NormalizationLimit.NONE
    RgSink.DIGITAL -> {
        // The law's own bound first, then the clip pad on whatever it left: the limit named is the law's, never the pad's.
        val (bounded, limit) = if (totalDb <= 0f || unbounded) {
            totalDb to NormalizationLimit.NONE
        } else {
            // The native min in dB: ceiling / max(gL, gR), the ceiling failing closed as the native sanitizer does (N4).
            val applied = minOf(totalDb, failClosedCeilingDb(ceilingDb) - leverDb)
            when {
                applied >= totalDb -> totalDb to NormalizationLimit.NONE
                !peakValid -> applied to NormalizationLimit.NO_PEAK
                else -> applied to NormalizationLimit.PEAK_CEILING
            }
        }
        (bounded - padDb) to limit
    }
    RgSink.HARDWARE -> {
        val applied = HvcRangeClamp.boundedNormalizationDb(totalDb, volumeDb, range)
        val shown = if (quantize) HvcRangeClamp.landedNormalizationDb(applied, volumeDb, range) else applied
        shown to (if (applied < totalDb) NormalizationLimit.HARDWARE_BOUND else NormalizationLimit.NONE)
    }
}

/**
 * The one level function: the linear level a track plays at under [sink], over the pair the
 * native transport carries. It is the one function for the level a Passage plays at: the wire-level truth over the native pair. Today its callers
 * are the controller ([GainController.passageLevelLinear]) and the engine's Passage read, and the skip's level callback ([GainController.passageLevelLinearOfPair]) is the third.
 * The readout's dB route ([GainController.effectiveNormalization] / [appliedNormalization]) remains the display consumer; the two
 * agree to within float rounding, and a test pins that.
 *
 * - **DIGITAL:** the native law, `min(factor, ceiling / max(gL, gR))` against the live USER lever [leverMaxLinear] (no duck). The
 *   pair already carries the DVC gate, the ceiling's fail-closed form and the clip pad, so a gated-off pair is unity.
 * - **HARDWARE:** the DAC's own level, the QUANTIZED arm: [hardwareDb] is the track's HARDWARE offset, and the level is the step the Feature
 *   Unit lands at the dispatch's own [setpointDb] and [range] ([HvcRangeClamp.landedLevelDb], formed as the dispatch forms its total), as
 *   `10^(dB/20)`. With no range and a zero setpoint it is the offset itself, clamped to the fallback envelope.
 * - **DISABLED:** 1.
 */
internal fun normalizationLevelLinear(
    sink: RgSink,
    pair: NormalizationPair,
    leverMaxLinear: Float,
    hardwareDb: Float,
    setpointDb: Float = 0f,
    range: HvcVolumeRange? = null,
): Float = when (sink) {
    RgSink.DIGITAL -> minOf(pair.factor, pair.ceiling / leverMaxLinear)
    RgSink.HARDWARE -> Math.pow(10.0, HvcRangeClamp.landedLevelDb(hardwareDb, setpointDb, range) / 20.0).toFloat()
    RgSink.DISABLED -> 1.0f
}
