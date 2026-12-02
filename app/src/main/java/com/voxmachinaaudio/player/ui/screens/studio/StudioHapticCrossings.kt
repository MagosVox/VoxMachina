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

package com.voxmachinaaudio.player.ui.screens.studio

import kotlin.math.abs
import kotlin.math.floor

/**
 * The haptic engine's PURE crossing
 * detection layer.
 *
 * The continuous detent/comb crossing math lives here (the acquisition +
 * fault-cage half is in [StudioHaptics]). Every function here is
 * Compose-free and Android-free (no `android.*` import in this file at all)
 * so it is directly JVM-testable ([StudioHapticCrossingsTest]) without the
 * repo's absent JVM Compose harness — same extraction discipline
 * [StudioPaintGesture.kt]'s pure layer already uses.
 *
 * Drives entirely off the SMOOTHED (1-Euro-filtered) stroke samples
 * [StudioPaintStroke] already produces ("smooth the hand,
 * never the truth") — callers feed already-filtered `xPx`/`gainDb` values in;
 * nothing in this file re-derives or re-smooths anything.
 */


/** Per-dB detent granularity — a tick fires every time drawn gain crosses one of these steps. */
internal const val STUDIO_HAPTIC_DETENT_STEP_DB = 1f

/**
 * Swept-comb (band-center frequency crossing) feel — **dormant by default**.
 * The comb logic below is fully implemented and unit-tested, but gated OFF by this
 * constant so it ships present-but-silent. Flip to `true` once the on-device carry
 * witnesses detent + weighted feel.
 */
internal const val STUDIO_HAPTIC_COMB_ENABLED = false

/** Float-comparison tolerance for the center/rail classification below. */
private const val STUDIO_HAPTIC_EPSILON_DB = 0.0001f

/**
 * Px-space float-comparison tolerance for [bandCrossings],
 * the [detentCrossings] EPSILON's sibling. Without it, [bandCrossings]' strict
 * `>`/`<`/`<=`/`>=` comparisons against raw pixel floats can flicker on
 * ordinary FP rounding noise across successive drag-callback samples (the
 * exact class of defect [STUDIO_HAPTIC_EPSILON_DB] already guards
 * [detentCrossings] against) — armed so the dormant comb
 * ([STUDIO_HAPTIC_COMB_ENABLED]) can't misfire the instant it's flipped on,
 * even though it currently never dispatches.
 */
private const val STUDIO_HAPTIC_COMB_EPSILON_PX = 0.01f

/**
 * One integer-dB step crossed while dragging, in the direction the stroke
 * moved. [valueDb] is the crossed step's own value (a multiple of the
 * caller's `dbStep`), NOT a delta.
 *
 * @param isCenter `true` iff this crossing IS the 0 dB center detent — the
 *   "weighted" center tick.
 * @param isRail `true` iff this crossing is at or beyond the ±[STUDIO_PAINT_AXIS_MAX_DB]
 *   envelope rail — the "weighted" rail tick. A crossing
 *   is never both [isCenter] and [isRail] (the envelope is always > 0).
 */
internal data class DetentCrossing(
    val valueDb: Float,
    val isCenter: Boolean,
    val isRail: Boolean,
)

/**
 * Every [STUDIO_HAPTIC_DETENT_STEP_DB]-multiple boundary crossed moving from
 * [prevGainDb] to [newGainDb] ("a light tick each time the
 * drawn gain crosses an integer dB step"), classified against [railDb]
 * ("a heavier ... tick at 0 dB (center) and at the ±12 dB
 * rails").
 *
 * **Contract (symmetric, direction-independent): EXCLUDES the value the
 * stroke started at, INCLUDES the value it just landed on.** A naive
 * floor-bucket-DIFFERENCE (`floor(prev/step) != floor(new/step)`) is
 * asymmetric under this contract: because buckets are right-open
 * `[i*step, (i+1)*step)`, a value exactly ON a boundary belongs to the
 * bucket ABOVE it — so an ASCENDING stroke landing exactly on a boundary
 * changes bucket (correctly detected), but a DESCENDING stroke landing
 * exactly on a boundary does NOT change bucket (silently missed — e.g.
 * `-11.5 -> -12.0` at `dbStep=1` never registers the `-12` rail under a raw
 * bucket-difference test, while the mirror-image ascending `11.5 -> 12.0`
 * DOES register `+12`). Covered by [StudioHapticCrossingsTest]'s "negative
 * rail" case — the code below computes the
 * open/closed bound directly from direction instead of differencing bucket
 * indices, so "landing on" registers identically in both directions.
 *
 * Returns an empty list when [prevGainDb] and [newGainDb] are equal (no
 * motion) or [dbStep] is non-positive (defensive; the caller-side constant
 * is always positive).
 */
internal fun detentCrossings(
    prevGainDb: Float,
    newGainDb: Float,
    dbStep: Float = STUDIO_HAPTIC_DETENT_STEP_DB,
    railDb: Float = STUDIO_PAINT_AXIS_MAX_DB,
): List<DetentCrossing> {
    if (dbStep <= 0f || prevGainDb == newGainDb) return emptyList()
    val ascending = newGainDb > prevGainDb

    // Two genuinely different half-open shapes, NOT a mirror-image of the
    // same one — this is the exact defect [StudioHapticCrossingsTest]'s
    // "negative rail" case guards against: naively reusing one
    // "lowExclusive/highInclusive" pair for both directions silently drops
    // the excluded/included sides on the WRONG value when descending.
    val crossedKs = mutableListOf<Int>()
    if (ascending) {
        // (prevGainDb, newGainDb] — exclude the value the stroke started at,
        // include the value it just landed on.
        var k = floor(prevGainDb / dbStep).toInt() + 1
        while (k * dbStep <= newGainDb + STUDIO_HAPTIC_EPSILON_DB) {
            crossedKs += k
            k += 1
        }
    } else {
        // [newGainDb, prevGainDb) — include the (numerically smaller) value
        // just landed on, exclude the (numerically larger) value started at.
        var k = floor(prevGainDb / dbStep - STUDIO_HAPTIC_EPSILON_DB).toInt()
        while (k * dbStep >= newGainDb - STUDIO_HAPTIC_EPSILON_DB) {
            crossedKs += k
            k -= 1
        }
    }
    // Both branches already build in traversal order (ascending: low→high;
    // descending: high→low) — the order the finger actually crossed each
    // boundary. Callers don't depend on order today, but a future
    // per-crossing sequencing feature would.
    return crossedKs.map { kk ->
        val valueDb = kk * dbStep
        DetentCrossing(
            valueDb = valueDb,
            isCenter = abs(valueDb) < STUDIO_HAPTIC_EPSILON_DB,
            isRail = valueDb >= railDb - STUDIO_HAPTIC_EPSILON_DB ||
                valueDb <= -railDb + STUDIO_HAPTIC_EPSILON_DB,
        )
    }
}

/**
 * Every band-center x-position in [bandCenterXsPx] crossed moving from
 * [prevXPx] to [newXPx] (swept-comb; **dormant** per
 * [STUDIO_HAPTIC_COMB_ENABLED]). A center exactly AT [prevXPx] does not
 * re-fire (already felt on the prior sample); a center exactly AT [newXPx]
 * DOES fire (landing on it counts) — mirrors [detentCrossings]'
 * prev-exclusive/new-inclusive convention.
 *
 * Returns indices into [bandCenterXsPx] (not the crossed x-values
 * themselves) so callers can correlate a comb tick back to the specific band
 * if a future gate wants per-band feel differentiation; the driver fires the SAME
 * [StudioDetentClass.COMB] tick for every returned index. **Ordering:**
 * always [bandCenterXsPx]' own index order (list-position order), NOT
 * x-traversal order — unlike [detentCrossings] (which reports
 * high/low-to-low/high traversal order), this walks the input list once via
 * `forEachIndexed` regardless of drag direction. Immaterial to the current
 * caller (fires one undifferentiated tick per non-empty result), documented
 * here only to prevent a future caller from assuming traversal order.
 */
internal fun bandCrossings(
    prevXPx: Float,
    newXPx: Float,
    bandCenterXsPx: List<Float>,
): List<Int> {
    if (prevXPx == newXPx || bandCenterXsPx.isEmpty()) return emptyList()
    val ascending = newXPx > prevXPx
    val result = mutableListOf<Int>()
    bandCenterXsPx.forEachIndexed { index, centerX ->
        // Both bounds widened by
        // [STUDIO_HAPTIC_COMB_EPSILON_PX] in the direction of travel, mirroring
        // [detentCrossings]' EPSILON treatment of its own inclusive bound: a
        // centerX that lands within epsilon of prevXPx/newXPx due to ordinary
        // float noise still registers (or still fails to register) the SAME
        // way on every call, rather than flickering across frames.
        val crossed = if (ascending) {
            centerX > prevXPx + STUDIO_HAPTIC_COMB_EPSILON_PX &&
                centerX <= newXPx + STUDIO_HAPTIC_COMB_EPSILON_PX
        } else {
            centerX < prevXPx - STUDIO_HAPTIC_COMB_EPSILON_PX &&
                centerX >= newXPx - STUDIO_HAPTIC_COMB_EPSILON_PX
        }
        if (crossed) result += index
    }
    return result
}

/** One drag-callback sample's worth of haptic events — see [StudioPaintHapticsDriver.onSample]. */
internal data class StudioHapticEvents(
    val detents: List<DetentCrossing>,
    val combIndices: List<Int>,
) {
    val isEmpty: Boolean get() = detents.isEmpty() && combIndices.isEmpty()
}

/**
 * Owns ONE paint stroke's haptic crossing state — the SAME per-stroke
 * lifetime as [StudioPaintStroke] (a fresh instance per stroke, reset at
 * `onDragStart`), tracking the last-seen filtered gain/x so [onSample] can
 * report only NEWLY crossed boundaries each drag callback.
 *
 * Stateful and NOT thread-safe — single composer/gesture thread only,
 * exactly like [StudioPaintStroke].
 */
internal class StudioPaintHapticsDriver(
    private val dbStep: Float = STUDIO_HAPTIC_DETENT_STEP_DB,
    private val railDb: Float = STUDIO_PAINT_AXIS_MAX_DB,
    private val combEnabled: Boolean = STUDIO_HAPTIC_COMB_ENABLED,
) {
    private var lastGainDb: Float? = null
    private var lastXPx: Float? = null

    /**
     * Feed one already-filtered (xPx, gainDb) sample; returns the crossings
     * detected against the PREVIOUS sample (empty on the very first call —
     * nothing to cross yet, mirrors [com.voxmachinaaudio.player.ui.screens.studio.OneEuroFilter]'s
     * own bootstrap-passthrough convention).
     *
     * [bandCenterXsPx] is read fresh every call (band frequencies don't move
     * mid-stroke under paint — only gain does — but a caller COULD pass a
     * stale list defensively; this driver does not cache it).
     *
     * [emit] separates two costs: position tracking
     * ([lastGainDb]/[lastXPx], two assignments — always cheap) from crossing
     * DETECTION ([detentCrossings]/[bandCrossings] — the actual per-frame
     * cost saved while haptics are disabled). Position is
     * updated UNCONDITIONALLY, every call, regardless of [emit]; when [emit]
     * is `false` the detection step is skipped entirely and this returns
     * empty. Without unconditional tracking, a disabled window lets
     * [lastGainDb]/[lastXPx] go stale, and the next enabled sample would
     * diff against that stale value — firing every crossing accumulated
     * across the whole disabled window in one burst instead of just the
     * crossing(s) since the immediately-prior sample. Callers should pass
     * `emit = false` whenever haptics are disabled (to skip detection) but
     * MUST still call [onSample] every frame the driver exists (to keep
     * position current) — see [StudioPaintGesture.kt] call site.
     */
    fun onSample(xPx: Float, gainDb: Float, bandCenterXsPx: List<Float>, emit: Boolean = true): StudioHapticEvents {
        val prevGain = lastGainDb
        val prevX = lastXPx
        lastGainDb = gainDb
        lastXPx = xPx

        if (!emit) return StudioHapticEvents(emptyList(), emptyList())

        val detents = if (prevGain != null) detentCrossings(prevGain, gainDb, dbStep, railDb) else emptyList()
        val combs = if (combEnabled && prevX != null) bandCrossings(prevX, xPx, bandCenterXsPx) else emptyList()
        return StudioHapticEvents(detents, combs)
    }
}
