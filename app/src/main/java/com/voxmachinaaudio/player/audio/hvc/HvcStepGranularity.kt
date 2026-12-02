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

import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.round

/**
 * Pure per-DAC volume-step granularity math.
 *
 * A hardware DAC declares its native volume quantum as [HvcVolumeRange.resDb] (`> 0`
 * guaranteed for any usable DAC — the rejection set in [HvcVolumeRange.fromRaw] discards
 * `wRES == 0`, inverted, and zero-span ranges). A rocker press moves the setpoint by
 * `N` native steps, i.e. `N * resDb` dB. `N` is an integer multiple of the atom — the
 * only physically realizable set of steps. Finer than `resDb` is impossible on the
 * hardware volume unit and is NOT faked (that would require digital attenuation off the
 * bit-perfect path); the fine end hard-stops at `N = 1`.
 *
 * All functions are pure over [HvcVolumeRange] — no Android types, no state. The
 * production callers (rocker delta, VolumeProvider projection, Settings slider, and the
 * resolved-`N` flow) consume these as the single derivation point, so panel index,
 * snapped setpoint, and slider position cannot drift apart.
 *
 * **Grid alignment.** The projection grid step is `N * resDb`, an integer multiple of the
 * native `resDb` grid, co-anchored at [HvcVolumeRange.usableMinDb]. The panel grid is thus
 * a strict sub-grid (every N-th node) of the native grid that
 * [HvcRangeClamp.clampAndSnap] snaps to — they stay aligned at all extremes. This object
 * rounds with [kotlin.math.round] (ties-to-even), the SAME primitive
 * [HvcRangeClamp.clampAndSnap] uses, so the projection and the native snap never disagree
 * on which node a boundary value takes.
 *
 * **Degenerate-range guard.** A malformed `span < resDb`
 * range (usable span narrower than the native step) is rejected at BOTH `HvcVolumeRange`
 * construction sites: [HvcVolumeRange.fromRaw] (non-sentinel `span < wRES` → `HVC_DEGENERATE`)
 * and the per-channel intersection path in `HvcClassifier.validateVolumeRange` (sub-step
 * intersection → falls back to the ch1 range). One narrow corner remains OPEN by design:
 * the silence-sentinel arm of [HvcVolumeRange.fromRaw] accepts when `wMAX > wMIN + wRES` by
 * as little as one raw Q7.8 unit (its Linux-`sound/usb/mixer.c`-aligned threshold), so a
 * sentinel-clamped range can still have `span < resDb`. That arm is deliberately NOT
 * tightened (tightening it would diverge from the documented Linux alignment). For that
 * exotic corner — and any direct [HvcVolumeRange] construction — the floors here are the
 * backstop: [nMax] flooring to 1 (hiding the slider via [collapsed]) and [panelMaxVolume]
 * flooring to 2 keep the artifact benign (cosmetic only).
 *
 * **Fine floor.** [nMin] adds a second clamp bound alongside
 * [nMax]: no discrete actuator (rocker press, panel notch, granularity slider position) is
 * ever finer than [fineFloorDb], regardless of how fine the DAC's native `resDb` is. A
 * rocker press is a gesture, not a coordinate — sub-0.1 dB per-press steps sit below
 * single-step audibility and turn the control into hundreds of presses per audible dB, a
 * precision the gesture cannot deliver. The native grid is never distorted to hit a
 * round number: the floor selects the first native multiple at or above [fineFloorDb], so
 * an ultra-fine DAC may floor to e.g. 0.125 dB, not a fabricated "0.1". The in-app dB
 * slider (native-`resDb`-fine, uncapped) remains the precise surgeon's tool for exactly
 * this reason — the floor governs the discrete actuators only.
 *
 * The fine floor adds [nMin]/[fineFloorDb] and
 * folds the floor into [resolveN] and [defaultN] at the same single derivation point.
 */
public object HvcStepGranularity {

    /**
     * The rocker gesture magnitude in dB (`direction * 1.2f`).
     * [defaultN] targets the multiple of `resDb` closest to this so day-one felt behavior
     * is preserved per DAC.
     */
    public const val NOMINAL_GESTURE_DB: Float = 1.2f

    /**
     * Default coarse-end ceiling (dB) on the effective step. Bounds [nMax] so a wide/fine
     * DAC does not present a hundred-position granularity slider. 
     */
    public const val DEFAULT_COARSE_CAP_DB: Float = 6.0f

    /**
     * Fine-end floor (dB) on the effective step
     * Single derivation point for [nMin] — see the class KDoc "Fine floor"
     * section for the rationale (a rocker press is a gesture, not a coordinate; the in-app
     * dB slider is the precise control for finer-than-this work).
     */
    public const val fineFloorDb: Float = 0.1f

    /**
     * Maximum selectable granularity multiple `N` for this DAC: the smaller of the number
     * of native steps that fit the usable span and the number that fit [coarseCapDb],
     * floored at 1. Always `>= 1`.
     */
    public fun nMax(range: HvcVolumeRange, coarseCapDb: Float = DEFAULT_COARSE_CAP_DB): Int {
        val span = range.maxDb - range.usableMinDb
        val byRange = floor(span / range.resDb).toInt()
        val byCap = ceil(coarseCapDb / range.resDb).toInt()
        return minOf(byRange, byCap).coerceAtLeast(1)
    }

    /**
     * Minimum selectable granularity multiple `N` for this DAC: the first native
     * multiple of `resDb` at or above [fineFloorDb]. For any DAC with `resDb >= fineFloorDb`
     * (coarse and typical DACs, including the 0.5 dB fielded unit) this is `1` — the floor
     * only bites on ultra-fine hardware. Always `>= 1`.
     *
     * No round-number fiction: the returned `N` selects the first *native* step at or past
     * the floor (e.g. `resDb = 0.0625` floors to `N = 2` → `0.125 dB`, not a fabricated
     * `0.1`). Uniform spacing above the floor remains an exact multiple of `resDb`.
     */
    public fun nMin(range: HvcVolumeRange): Int =
        ceil(fineFloorDb / range.resDb).toInt().coerceAtLeast(1)

    /**
     * The default granularity multiple: the multiple of `resDb` whose step is closest to
     * [NOMINAL_GESTURE_DB], **clamped to `[nMin, nMax]`**.
     *
     * The clamp is load-bearing: the raw
     * `round(1.2 / resDb)` can exceed [nMax] on a narrow range even when the granularity
     * slider is not collapsed (e.g. `resDb = 0.34, span = 0.75` → raw `4` vs `nMax = 2`),
     * which would place the default off the end of its own slider. The `nMin` floor is
     * belt-and-suspenders here — `defaultN`'s ~1.2 dB target sits above `fineFloorDb` for
     * every witnessed DAC by construction — but the clamp bound must include it so the
     * single derivation point cannot silently fall out of sync with [resolveN]. Clamping at
     * this single derivation point guarantees the default is always a reachable position.
     */
    public fun defaultN(range: HvcVolumeRange, coarseCapDb: Float = DEFAULT_COARSE_CAP_DB): Int {
        val raw = round(NOMINAL_GESTURE_DB / range.resDb).toInt()
        val lo = minOf(nMin(range), nMax(range, coarseCapDb))
        return raw.coerceIn(lo, nMax(range, coarseCapDb))
    }

    /**
     * True when the DAC affords fewer than two selectable granularity positions
     * (`nMax <= nMin`) — the granularity *slider* should be hidden. Generalizes the original
     * `nMax == 1` check to account for the fine floor: a DAC whose entire `[1, nMax]`
     * range sits below [nMin] (e.g. an ultra-fine DAC with a narrow span) is equally
     * collapsed even though `nMax > 1`. Distinct from the panel-degeneracy guard in
     * [panelMaxVolume].
     */
    public fun collapsed(range: HvcVolumeRange, coarseCapDb: Float = DEFAULT_COARSE_CAP_DB): Boolean =
        nMax(range, coarseCapDb) <= nMin(range)

    /** Effective dB moved per rocker press at granularity [n]: `n * resDb`. */
    public fun stepDb(range: HvcVolumeRange, n: Int): Float = n * range.resDb

    /**
     * The Android system VolumeProvider `maxVolume` (integer step count) at granularity
     * [n], **floored at 2**.
     *
     * The `coerceAtLeast(2)` guard: with a user-picked coarse [n] on an
     * already-narrow DAC, the raw round can yield `1` — a single-notch, non-functional
     * panel — while `nMax > 1` so [collapsed] does not catch it (e.g. `span = 1.5,
     * resDb = 0.5, n = 3` → raw `1`). This floor keeps the system panel usable; it is a
     * distinct guard from the granularity-slider collapse.
     */
    public fun panelMaxVolume(range: HvcVolumeRange, n: Int): Int {
        val span = range.maxDb - range.usableMinDb
        return round(span / (n * range.resDb)).toInt().coerceAtLeast(2)
    }

    /**
     * Project a dB setpoint onto the panel step index at granularity [n] — the value the
     * system VolumeProvider reports as `currentVolume`. Clamped to
     * `[0, panelMaxVolume(range, n)]`.
     */
    public fun panelCurrentVolume(db: Float, range: HvcVolumeRange, n: Int): Int {
        val idx = round((db - range.usableMinDb) / (n * range.resDb)).toInt()
        return idx.coerceIn(0, panelMaxVolume(range, n))
    }

    /**
     * Inverse of [panelCurrentVolume]: the dB setpoint at panel step index [idx],
     * granularity [n]. Lands exactly on a native `resDb` grid node (a no-op through
     * [HvcRangeClamp.clampAndSnap]). Clamped to the usable dB bounds.
     */
    public fun stepIndexToDb(idx: Int, range: HvcVolumeRange, n: Int): Float {
        val db = range.usableMinDb + idx * n * range.resDb
        return db.coerceIn(range.usableMinDb, range.maxDb)
    }

    /**
     * Resolve the effective granularity `N` for the current DAC from the persisted
     * preference and the live range — the single derivation point both the ViewModel
     * and the rocker/Service consume. The clamp is floored at [nMin] so rocker,
     * panel projection, and slider all agree on the fine floor.
     *
     * - [range] null (defensive-only corner — a DAC that has NEVER completed an HVC
     *   interrogation; witness runs every attach, so
     *   this is not the fielded steady state): return `(persisted ?: 1).coerceAtLeast(1)` —
     *   hold the last-known preference (or 1) until the range returns, at which point the
     *   flow re-resolves and clamps to the then-known `[nMin, nMax]`. No floor is applied
     *   here (no `resDb` to floor against); the post-range re-resolve applies it.
     * - [range] present: `(persisted ?: defaultN).coerceIn(nMin, nMax)`. A previously persisted
     *   `N` below the floor (e.g. a sub-0.1-dB/press setting saved on an ultra-fine DAC
     *   before the floor existed) resolves UP to `nMin` — the floor applies retroactively at this
     *   single point, no migration needed. The degenerate ordering `nMin > nMax` (a
     *   pathologically narrow range) cannot make `coerceIn` throw: `nMax(range, coarseCapDb)`
     *   is passed as-is for the upper bound, and the lower bound is `min(nMin, nMax)` so the
     *   range is always well-formed (collapses to `nMax` when `nMin` would otherwise exceed
     *   it).
     *
     * Idempotent on identical inputs — the `distinctUntilChanged` contract on the resolved
     * flow rests on this: a same-value re-emit resolves to the same
     * `N`, so no spurious provider re-install fires.
     */
    public fun resolveN(
        persisted: Int?,
        range: HvcVolumeRange?,
        coarseCapDb: Float = DEFAULT_COARSE_CAP_DB,
    ): Int {
        if (range == null) return (persisted ?: 1).coerceAtLeast(1)
        val hi = nMax(range, coarseCapDb)
        val lo = minOf(nMin(range), hi)
        return (persisted ?: defaultN(range, coarseCapDb)).coerceIn(lo, hi)
    }

    /**
     * Decimal places the granularity label needs to keep **adjacent selectable choices
     * visually distinct**.
     *
     * Adjacent choices differ by exactly one `resDb` (`N` vs `N+1`). A one-decimal label
     * has 0.1 dB resolution, so **any `resDb < 0.1` produces systematic collisions** — not
     * an edge case, a recurring one across the whole slider. Concrete proof: `resDb = 0.06`
     * → `N=3` → `0.18` → `"0.2"`, and `N=4` → `0.24` → `"0.2"` — the SAME rendered label for
     * two different, both-selectable steps. Two decimals resolve to 0.01 dB, distinct for
     * any `resDb >= 0.01`, comfortably covering the fine-DAC cohort this addresses.
     *
     * The threshold is `resDb`, not [fineFloorDb]-derived: label legibility is a property of
     * the raw grid spacing, independent of where the floor happens to land `N`.
     */
    public fun labelDecimals(resDb: Float): Int = if (resDb < 0.1f) 2 else 1
}
