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

import com.voxmachinaaudio.player.audio.diagnostics.ReplayGainTags
import com.voxmachinaaudio.player.engine.gain.NO_CEILING_DB
import kotlin.math.pow

/**
 * Side-effect-free cold-cascade gain-SELECTION primitive.
 *
 * **This is a selection RULE, not a value store.** [select] answers "given what is known about this track
 * right now, which source and which dB value should the play use" — it reads
 * nothing, writes nothing, and holds no state across calls. Wiring it into
 * [com.voxmachinaaudio.player.engine.gain.GainController]'s
 * apply-time machinery, and the "picked once and held for
 * the play" discipline, belong to the caller — this object merely computes what would be
 * picked at any single instant it is asked; a caller that calls it twice
 * mid-play and applies both answers has violated that discipline on ITS side, not this
 * primitive's.
 *
 * **The cascade, in priority order:**
 * 1. **[GainSourceCascade.Selection.Measured]** — the store's own R128
 *    integration. The steady state; wins whenever present, unconditionally
 *    (subject to its own peak clamp — see immediately below).
 * 2. **[GainSourceCascade.Selection.TagBootstrap]** — an RG tag on the file,
 *    re-referenced to the ratified LN target (−18 LUFS) and
 *    clip-bounded by the tag's own peak, exactly like the existing
 *    [com.voxmachinaaudio.player.audio.ReplayGainScalar] doctrine (no
 *    valid peak ⇒ no boost — reused, not reimplemented, see [tagBootstrapDb]).
 * 3. **[GainSourceCascade.Selection.SafeDuck]** — the hearing-safety floor
 *    (a hearing-safety limiter, not leveling) for
 *    the untagged-and-unmeasured residue. Never absent; this cascade always
 *    returns SOME selection.
 *
 * **True-peak clamp lives HERE, at selection time.** [select] reads
 * [truePeakDbtp][select]'s own
 * parameter and clamps [Selection.Measured.gainDb] via [clampToTruePeak],
 * the same "no valid peak ⇒ no boost" law [tagBootstrapDb] already applies
 * to tier 2. Both tiers share one clamp shape. [Selection.gainDb] /
 * [Selection.gainLinear] keep that capped meaning (the heretical lane applies
 * it directly, bit-identical). A
 * [Selection] ALSO carries the uncapped [Selection.wantDb] and its
 * [Selection.ceilingDb]; the controller's sinks derive their own level from
 * those (`appliedNormalization`), so a give-back credit can be added before the
 * ceiling bounds the DIGITAL sum, and the HARDWARE sink is bounded by the
 * Feature Unit instead of the file's peak.
 *
 * **Law: picked once, held for the play.** This object's KDoc states
 * the law; ENFORCING it — never re-invoking [select] mid-track and never
 * riding the returned gain — is the caller's apply-time duty. [select] itself is a side-effect-free function of
 * its inputs and has no way to detect or prevent a caller re-invoking it
 * mid-play.
 */
internal object GainSourceCascade {

    /** Ratified Loudness Normalization target. **Coincides with the classic RG reference**
     *  — the reason [tagBootstrapDb] needs ZERO offset for a classic-tagged
     *  file, unlike [com.voxmachinaaudio.player.audio.ReplayGainScalar]'s
     *  own [com.voxmachinaaudio.player.audio.ReplayGainScalar.CLASSIC_RG_TO_R128_OFFSET_DB]
     *  (which bridges classic RG's −18 reference to the EXISTING ReplayGain
     *  feature's −23/R128 target — a DIFFERENT feature with a DIFFERENT
     *  target). Never conflate
     *  the two offsets — they solve different re-referencing problems for two
     *  distinct, mutually-exclusive features. */
    const val LN_TARGET_LUFS: Float = -18.0f

    /** The classic ReplayGain tag reference level (at the
     *  ratified −18 target, classic-RG-referenced tags need zero offset — the
     *  references coincide). Named separately from [LN_TARGET_LUFS] even
     *  though the values are numerically identical at present — this
     *  constant documents WHAT a classic tag is referenced to (a fact about
     *  the tag format, independent of this Engine's chosen LN target), while
     *  [LN_TARGET_LUFS] documents WHAT THIS ENGINE targets (a fact about our
     *  own choice). A future change of [LN_TARGET_LUFS] (unlikely, but not
     *  structurally impossible) would change [tagBootstrapOffsetDb]'s
     *  computed result without this constant needing to move. */
    const val CLASSIC_RG_TAG_REFERENCE_LUFS: Float = -18.0f

    /** Safe-duck fixed attenuation (Roon's −5 dB pattern as
     *  the starting value). This is a FLOOR, not leveling
     *  (safe-duck is flat — it preserves inter-track deltas
     *  — so it is a floor, not leveling). */
    const val SAFE_DUCK_DB: Float = -5.0f

    /** Selected gain source + the dB value to hold for the play. */
    sealed class Selection {
        /** Held dB attenuation/boost value for this selection, **capped at the file's
         *  0 dBFS ceiling at selection time** (today's meaning, unchanged: the heretical
         *  lane reads it as is, bit-identical). The DIGITAL and HARDWARE sinks of the
         *  give-back do not read this value: each derives its own level from [wantDb] and
         *  [ceilingDb]. Sign convention matches the
         *  existing RG path (negative = attenuate). */
        abstract val gainDb: Float

        /** The normaliser's own want for the track, before any cap: `LN_TARGET − measured` (Measured) or the
         *  re-referenced tag gain (TagBootstrap), `-5 dB` for SafeDuck. The sink-neutral half of the pair a sink derives
         *  from; the credit is added to it, then [ceilingDb] bounds the DIGITAL sum. */
        abstract val wantDb: Float

        /** The ceiling a boost is bounded by, in dB: `−truePeakDbtp` for a valid
         *  peak, 0 dB when no valid peak exists ("no peak ⇒ no boost"), [NO_CEILING_DB] where no ceiling is carried
         *  (SafeDuck). It bounds a boost only: a want + credit that is a cut is unbounded, as today. */
        abstract val ceilingDb: Float

        /** False when a ceiling could not be taken from a valid peak (so [ceilingDb] is the 0 dB "no peak" ceiling). */
        abstract val peakValid: Boolean

        /**
         * [gainDb] converted to the linear scalar
         * [com.voxmachinaaudio.player.engine.gain.GainController.setReplayGain]
         * actually expects. `10^(gainDb/20)`, the exact
         * inverse of [com.voxmachinaaudio.player.engine.gain.GainController]'s
         * own linear-to-dB derivation (`20 * log10(linear)`, that class's
         * `replayGainDb` KDoc) — this cascade's selection is dB-native
         * (the measured-LUFS/tag-gain arithmetic is naturally dB), but the
         * apply-time sink [com.voxmachinaaudio.player.engine.gain.GainController.setReplayGain]
         * is linear-native; the caller's wiring needs exactly this conversion and no
         * other, so it is computed once here rather than re-derived (or,
         * worse, silently assumed) at every call site.
         */
        val gainLinear: Float
            get() = 10.0.pow(gainDb.toDouble() / 20.0).toFloat()

        /** The store's own measurement won (tier 1).
         *  [boostRefused] mirrors [TagBootstrap]'s own field exactly: true when
         *  the target-minus-measured-LUFS delta called for a boost but no
         *  valid [measuredTruePeakDbtp] was available at [select] time to
         *  bound it, so [gainDb] was clamped to 0 (unity) rather than
         *  distorting. Carried solely for diagnostics/tests — the caller does
         *  not need to branch on it. [gainDb] holds the capped value;
         *  [wantDb] / [ceilingDb] hold the uncapped want and its ceiling, which
         *  a sink derives from (the credit rides on this selection alone). */
        data class Measured(
            override val gainDb: Float,
            val boostRefused: Boolean = false,
            override val wantDb: Float = gainDb,
            override val ceilingDb: Float = NO_CEILING_DB,
            override val peakValid: Boolean = true,
        ) : Selection()

        /** An RG tag on the file provided the provisional gain (tier 2),
         *  re-referenced to [LN_TARGET_LUFS] and clip-bounded.
         *  [boostRefused] mirrors [com.voxmachinaaudio.player.audio.ReplayGainScalar]'s
         *  own peak-required-boost doctrine: true when the tag called for a
         *  boost but no valid peak was present to bound it, so [gainDb] was
         *  clamped to 0 (unity) rather than distorting. Carried purely for
         *  diagnostics/tests — the caller does not need to branch on it. [gainDb]
         *  holds the capped value; [wantDb] / [ceilingDb] the uncapped want and its
         *  ceiling. A tag-bootstrap selection carries no credit. */
        data class TagBootstrap(
            override val gainDb: Float,
            val boostRefused: Boolean,
            override val wantDb: Float = gainDb,
            override val ceilingDb: Float = NO_CEILING_DB,
            override val peakValid: Boolean = true,
        ) : Selection()

        /** Neither a measurement nor a usable tag exists — the hearing-safety
         *  floor (tier 3). [gainDb] is always [SAFE_DUCK_DB]; it is a
         *  cut, so it carries no ceiling and no credit. */
        data class SafeDuck(override val gainDb: Float = SAFE_DUCK_DB) : Selection() {
            override val wantDb: Float get() = gainDb
            override val ceilingDb: Float get() = NO_CEILING_DB
            override val peakValid: Boolean get() = true
        }
    }

    /**
     * Select the gain source for one play, given what is currently known.
     *
     * @param measuredLufs The store's integrated LUFS for this track, or
     *   null if unmeasured.
     * @param measuredTruePeakDbtp The store's true-peak (dBTP) for this
     *   track, from the SAME [LoudnessMeasurementEntity] row as [measuredLufs]
     *   (both columns are written atomically by one [LoudnessMeasurementDao.upsert] —
     *   whole-row-only). **Consulted by this function:** the clamp belongs HERE,
     *   at selection time, exactly where [TagBootstrap]'s own peak-bound already
     *   lives, so both tiers share one clamp shape and one call site owns the
     *   counterexample this closes: a −30 LUFS / −0.5 dBTP master at the ratified −18
     *   target calls for +12 dB, which would be a 3.76× full-scale boost
     *   without this bound. When [measuredLufs] is non-null but this
     *   parameter is null/non-finite/non-positive, a called-for boost is
     *   REFUSED (mirrors [tagBootstrapDb]'s own "no valid peak ⇒ no boost"
     *   rule, itself mirroring [com.voxmachinaaudio.player.audio.ReplayGainScalar.compute]'s
     *   house doctrine) — cuts are never affected by an absent/invalid peak.
     * @param sessionTags Session-probed RG tags (tier 2's data
     *   source — the SAME session-time tag probe the existing RG feature
     *   already reads; this is tag-bootstrap-at-APPLY-time). Null if no tags were probed
     *   or the file carries none.
     * @return The selected [Selection], never null — the cascade always
     *   resolves to something (SafeDuck is the guaranteed floor).
     */
    fun select(
        measuredLufs: Double?,
        measuredTruePeakDbtp: Double? = null,
        sessionTags: ReplayGainTags?,
    ): Selection {
        if (measuredLufs != null) {
            val rawDb = (LN_TARGET_LUFS - measuredLufs).toFloat()
            val (finalDb, boostRefused) = clampToTruePeak(rawDb, measuredTruePeakDbtp)
            val peakValid = measuredTruePeakDbtp != null && measuredTruePeakDbtp.isFinite()
            return Selection.Measured(
                gainDb = finalDb,
                boostRefused = boostRefused,
                wantDb = rawDb,
                ceilingDb = if (peakValid) (-measuredTruePeakDbtp!!).toFloat() else NO_PEAK_CEILING_DB,
                peakValid = peakValid,
            )
        }

        val tagGainDb = sessionTags?.trackGainDb
        if (tagGainDb != null) {
            val peakLinear = sessionTags.trackPeakLinear
            val (finalDb, boostRefused) = tagBootstrapDb(tagGainDb, peakLinear)
            val peakValid = peakLinear != null && peakLinear > 0f && peakLinear.isFinite()
            return Selection.TagBootstrap(
                gainDb = finalDb,
                boostRefused = boostRefused,
                wantDb = tagBootstrapWantDb(tagGainDb),
                ceilingDb = if (peakValid) (-20.0 * kotlin.math.log10(peakLinear!!.toDouble())).toFloat() else NO_PEAK_CEILING_DB,
                peakValid = peakValid,
            )
        }

        return Selection.SafeDuck()
    }

    /** The ceiling carried when no valid peak exists: 0 dB, "no peak ⇒ no boost". */
    private const val NO_PEAK_CEILING_DB: Float = 0f

    /** The tag gain re-referenced to [LN_TARGET_LUFS], before any peak bound: the want [tagBootstrapDb] then clamps. */
    private fun tagBootstrapWantDb(tagGainDb: Float): Float {
        val offsetDb = LN_TARGET_LUFS - CLASSIC_RG_TAG_REFERENCE_LUFS
        return tagGainDb + offsetDb
    }

    /**
     * Clip-bound a called-for measured-path boost by [truePeakDbtp]. Same
     * shape as [tagBootstrapDb]'s own peak gate and
     * [com.voxmachinaaudio.player.audio.ReplayGainScalar.compute]'s house
     * doctrine — "no valid peak ⇒ no boost," cuts unaffected — but operating
     * in the dBTP convention the measured store carries ([truePeakDbtp] is
     * already a dB quantity referenced to full scale, unlike [tagBootstrapDb]'s
     * linear `peakLinear` input) rather than re-deriving a linear peak from a
     * dBTP value only to log10 it straight back (dBTP → linear → dB round-trip
     * would be a needless, precision-losing detour when the ceiling arithmetic
     * is one subtraction in the dBTP domain directly: `ceilingDb = -truePeakDbtp`,
     * the headroom remaining before the sample would reach 0 dBFS).
     *
     * @return the final dB value to hold, and whether a called-for boost was
     *   refused for lack of a valid peak (diagnostics only, mirrors
     *   [TagBootstrap.boostRefused]'s own contract).
     */
    private fun clampToTruePeak(rawDb: Float, truePeakDbtp: Double?): Pair<Float, Boolean> {
        if (rawDb <= 0f) {
            // Attenuation (or unity) — never subject to the peak-required-boost
            // gate, mirrors tagBootstrapDb's / ReplayGainScalar.compute's own
            // branch structure exactly.
            return rawDb to false
        }

        // Boost called for — peak-bound it. A valid dBTP measurement is
        // always finite (LoudnessAccumulator.finish's own contract — see
        // LoudnessMeasurementDecoder's null-propagation on a non-finite
        // result); this predicate is defensive against a hypothetical
        // corrupted/out-of-range persisted row, mirroring the linear-domain
        // validity check tagBootstrapDb/ReplayGainScalar.compute both apply.
        val validPeak = truePeakDbtp != null && truePeakDbtp.isFinite()
        if (!validPeak) {
            return 0f to true
        }
        // Headroom remaining before a sample reaches 0 dBFS, in dB — the
        // dBTP-domain equivalent of tagBootstrapDb's linear
        // `-20*log10(1/peakLinear)` ceiling, computed directly without a
        // linear round-trip (KDoc above).
        val peakCeilingDb = -truePeakDbtp!!
        val cappedDb = minOf(rawDb.toDouble(), peakCeilingDb).toFloat()
        return cappedDb to (cappedDb < rawDb)
    }

    /**
     * Re-reference [tagGainDb] (a classic RG `REPLAYGAIN_TRACK_GAIN` value,
     * assumed referenced to [CLASSIC_RG_TAG_REFERENCE_LUFS]) to
     * [LN_TARGET_LUFS], then clip-bound any resulting boost by [peakLinear]
     * — the SAME peak-required-boost law as
     * [com.voxmachinaaudio.player.audio.ReplayGainScalar.compute] (no
     * valid peak ⇒ no boost, reused by restating the identical rule rather
     * than calling that function directly: [ReplayGainScalar.compute] is
     * shaped around [ReplayGainMode]/`isOpus`/`enabled` — the FULL existing
     * RG feature's own apply-time contract — and calling into it here would
     * entangle this cold-cascade SELECTION primitive with that unrelated
     * feature's enablement plumbing. The clip-safety MATH is identical and
     * documented as such; the two call sites remain independent:
     * LN and RG are separate
     * features that happen to share a clip-safety law, not a shared
     * implementation).
     *
     * **Offset: `target − tagReference`.** At the ratified
     * −18 LUFS target, `−18 − (−18) = 0` — classic-RG-referenced tags need
     * ZERO offset. This function computes
     * the general formula rather than hardcoding zero, so a future change
     * of [LN_TARGET_LUFS] (however unlikely) correctly re-derives a non-zero
     * offset without this function changing shape.
     *
     * @return the final dB value to hold, and whether a called-for boost was
     *   refused for lack of a valid peak (diagnostics only).
     */
    private fun tagBootstrapDb(tagGainDb: Float, peakLinear: Float?): Pair<Float, Boolean> {
        val adjustedDb = tagBootstrapWantDb(tagGainDb)

        if (adjustedDb <= 0f) {
            // Attenuation (or unity) — never subject to the peak-required-boost
            // gate, mirrors ReplayGainScalar.compute's own branch structure.
            return adjustedDb to false
        }

        // Boost called for — peak-bound it (dB domain: cap at 20*log10(1/peak)).
        val validPeak = peakLinear != null && peakLinear > 0f && peakLinear.isFinite()
        if (!validPeak) {
            return 0f to true
        }
        val peakCeilingDb = -20.0 * kotlin.math.log10(peakLinear!!.toDouble())
        val cappedDb = minOf(adjustedDb.toDouble(), peakCeilingDb).toFloat()
        return cappedDb to (cappedDb < adjustedDb)
    }
}
