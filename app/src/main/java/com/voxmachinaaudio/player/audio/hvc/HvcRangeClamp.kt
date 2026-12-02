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

package com.voxmachinaaudio.player.audio.hvc

/**
 * Pure clamp + wRES-grid-snap helper for HVC SET_CUR dispatch.
 *
 * Extracted from [com.voxmachinaaudio.player.service.PlaybackService] so the clamp logic
 * is unit-testable in isolation without constructing the Android Service. Used at three
 * dispatch sites in `dispatchHvcSetCur` (effective master/level dB; per-channel L; per-channel R)
 * and at the rocker entry-point before persisting the setpoint, ensuring engine state and
 * wire payload converge on the same value.
 *
 * **Behavior:**
 * - When [range] is non-null: clamps [rawDb] into `[range.usableMinDb, range.maxDb]` and
 *   snaps the result to the `range.resDb` grid anchored at `usableMinDb`. The anchor at
 *   `usableMinDb` (rather than raw `wMIN`) means that for silence-sentinel cohorts the
 *   sentinel position itself is excluded from the grid — the first usable position is
 *   `usableMinDb + 0 * resDb = usableMinDb`. Linux `sound/usb/mixer.c` anchors at raw `wMIN`;
 *   our anchor is one step higher under sentinel-clamp cohorts. The grid anchor is a choice the spec text
 *   does not make: UAC1 §5.2.2.4.3.2 (Volume Control) says only that the control "may round the wVolume
 *   attribute value to its closest available setting" and reports that rounded setting on a Get; UAC2
 *   §5.2.5.7.2 (Volume Control) gives the CUR, MIN, MAX and RES value ranges, and §5.2.1 reports a Control's
 *   settings as RANGE `[MIN, MAX, RES]` subranges. Neither names an anchor for the steps.
 * - When [range] is null: falls back to the doctrinal `(-60f, 0f)` clamp — the same envelope
 *   dispatch enforced before the range was carried into ScannerResult. **Defensive-only:** since the witness-first / remember-as-fallback
 *   inversion, a usable-witnessed DAC carries a non-null range in steady state — live on a
 *   completed witness, remembered via `HvcQuirksStore.loadRange` on the witness-incomplete
 *   fallback arm. This null-range branch is reached only for a DAC that has NEVER completed
 *   an HVC interrogation (first-ever attach that also failed to complete) — not the fielded
 *   steady state. The fallback is not "more permissive" or "more conservative" in absolute
 *   terms; relative to a DAC whose `wMAX > 0 dB` it is more conservative (caps at 0 dB), and
 *   relative to a DAC whose `wMIN > -60 dB` it is more permissive (does not raise the floor).
 *   Degenerate FUs are gated out upstream by `capability.isUsable`, so this path is only ever
 *   reached for usable capabilities.
 */
internal object HvcRangeClamp {

    /** Doctrinal floor (in dB) used when [range] is unavailable. Mirrors DVC envelope. */
    const val FALLBACK_MIN_DB: Float = -60f

    /** Doctrinal ceiling (in dB) used when [range] is unavailable. */
    const val FALLBACK_MAX_DB: Float = 0f

    /**
     * The hardware bound on normalization: `min(range.maxDb, max(0 dB, volumeDb))`.
     * Normalization never lifts the Feature Unit above unity or above the DAC's maximum, and a positive volume of the
     * listener's own is never raised by it, only lowered. Null when [range] is null: the fallback clamp carries no bound of
     * its own beyond its own `[-60, 0]` envelope, and that arm is unchanged.
     */
    fun normalizationCeilingDb(volumeDb: Float, range: HvcVolumeRange?): Float? =
        range?.let { minOf(it.maxDb, maxOf(0f, volumeDb)) }

    /**
     * Bound a normalization offset [normDb] by [normalizationCeilingDb]: `min(normDb, ceilHw - volumeDb)`; unchanged when
     * [range] is null. The single place the bound is computed: the dispatch and the displayed level both call it.
     */
    fun boundedNormalizationDb(normDb: Float, volumeDb: Float, range: HvcVolumeRange?): Float {
        val ceiling = normalizationCeilingDb(volumeDb, range) ?: return normDb
        return minOf(normDb, ceiling - volumeDb)
    }

    /**
     * The offset the Feature Unit actually LANDS after the dispatch's own clamp and grid snap (N6.1): `clampAndSnap(volumeDb +
     * bounded norm, range, ceiling) - volumeDb`, exactly the dispatch's arithmetic (a non-zero offset is bounded and floor-snapped
     * at the ceiling; a zero offset is unchanged, the nearest snap of the volume alone). For the DISPLAYED level only: the dispatch
     * itself keeps reading the unquantized [boundedNormalizationDb]. Unchanged when [range] is null.
     */
    fun landedNormalizationDb(normDb: Float, volumeDb: Float, range: HvcVolumeRange?): Float {
        if (range == null || normDb == 0f) return normDb
        val ceiling = normalizationCeilingDb(volumeDb, range)
        return clampAndSnap(volumeDb + boundedNormalizationDb(normDb, volumeDb, range), range, ceiling) - volumeDb
    }

    /**
     * The level the Feature Unit LANDS for a track whose HARDWARE offset is [offsetDb], relative to the setpoint [volumeDb], formed exactly as
     * the dispatch forms its total (`PlaybackService.dispatchHvcSetCurLocked`): `clampAndSnap(volumeDb + bounded offset, range, ceiling) - volumeDb`.
     * The zero test is on [offsetDb] as the dispatch tests it: a zero offset takes the nearest snap and no ceiling (and so lands the setpoint's own
     * snap, which [landedNormalizationDb] does not), a non-zero offset takes the ceiling and the floor snap. The quantized
     * HARDWARE arm of the one level function; two tracks' levels compared through it differ by exactly the step the DAC takes.
     */
    fun landedLevelDb(offsetDb: Float, volumeDb: Float, range: HvcVolumeRange?): Float {
        val bound = offsetDb != 0f
        val ceiling = if (bound) normalizationCeilingDb(volumeDb, range) else null
        val bounded = if (bound) boundedNormalizationDb(offsetDb, volumeDb, range) else offsetDb
        return clampAndSnap(volumeDb + bounded, range, ceiling) - volumeDb
    }

    /**
     * Clamp [rawDb] to the DAC's declared range and snap to the `wRES` grid.
     *
     * @param rawDb The desired setpoint in dB (may be out of range before clamping).
     * @param range Validated dB range from classification (live) or from
     *              [HvcQuirksStore.loadRange] (witness-incomplete fallback arm), or null when
     *              this DAC has never completed an HVC interrogation (defensive-only corner,
     *              not the fielded steady state).
     * @param ceilingDb An upper bound tighter than `range.maxDb` (the normalization ceiling,
     *              [normalizationCeilingDb]), or null for none. When given, the value is clamped
     *              to it and the snap never rounds above it: it rounds DOWN to the last grid
     *              point at or below the ceiling. Ignored when [range] is null (that arm is
     *              unchanged). Callers without a ceiling keep today's behaviour exactly.
     * @return A dB value in `[usableMinDb, maxDb]` aligned to the `resDb` grid anchored at
     *         `usableMinDb`. When `range == null`, returns `rawDb` clamped to
     *         `[FALLBACK_MIN_DB, FALLBACK_MAX_DB]`. Always finite.
     */
    fun clampAndSnap(rawDb: Float, range: HvcVolumeRange?, ceilingDb: Float? = null): Float {
        if (range == null) {
            return rawDb.coerceIn(FALLBACK_MIN_DB, FALLBACK_MAX_DB)
        }
        val upper = if (ceilingDb == null) range.maxDb else maxOf(range.usableMinDb, minOf(range.maxDb, ceilingDb))
        val clamped = rawDb.coerceIn(range.usableMinDb, upper)
        if (range.resDb <= 0f) return clamped
        var steps = kotlin.math.round((clamped - range.usableMinDb) / range.resDb).toInt()
        // The snap at a ceiling rounds down, never up: a nearest grid point above the ceiling gives way to the one below.
        if (ceilingDb != null && range.usableMinDb + steps * range.resDb > upper + CEILING_SNAP_EPSILON_DB) steps -= 1
        val snapped = range.usableMinDb + steps * range.resDb
        // Rounding may push the last fractional step past maxDb; re-clamp defensively.
        return snapped.coerceIn(range.usableMinDb, upper)
    }

    /** Float noise allowed before a grid point counts as above the ceiling (dB; far below any wRES). */
    private const val CEILING_SNAP_EPSILON_DB: Float = 1e-4f
}
