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

import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import com.voxmachinaaudio.player.engine.dsp.BiquadBand
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.log10

/**
 * The paint core.
 *
 * Reuses the drag-guard family (`BandControls.kt:103-198`
 * `structuralKey`/`onDragActiveChanged`/try-finally-balanced idiom,
 * `EqScreen.kt:291` `activeDragCount`); the unified 2-D canvas
 * gesture-owner, local-stroke sampling, and 1-Euro input smoothing are new.
 *
 * Every function below the gesture-owner Modifier itself is pure/Compose-free
 * so it is directly JVM-testable ([StudioPaintGestureTest]) without the
 * repo's absent JVM Compose harness (`TuningStudioShellRoutingAndGuardsTest`
 * KDoc precedent) — the same extraction discipline as
 * [resolveStudioShellKind] / [studioMutationControlsEnabled] /
 * [studioCurveReplaceNeedsConfirm] in `TuningStudioShell.kt`.
 *
 * ## Design collapse: GRAPHIC and PARAMETRIC sample the SAME field
 *
 * GRAPHIC ("sample at each FIXED band-center frequency") and PARAMETRIC ("sample at
 * each EXISTING band's CURRENT frequency") might look like two different
 * sampling algorithms. They collapse to ONE code path here: [BiquadBand.frequency]
 * already holds exactly the frequency to sample at in BOTH modes — GRAPHIC
 * bands are generated at fixed ISO centers ([BiquadBand.frequency] never
 * changes post-generation for a GRAPHIC band), PARAMETRIC bands carry their
 * live, card-editable frequency in the same field. [paintStrokeToBands] below
 * therefore takes no `mode` parameter at all — it samples every band at its
 * own `.frequency`, unconditionally. This cannot violate the "never touch
 * frequency/Q/type in PARAMETRIC" guardrail, structurally: the
 * `.copy(gainDb = ...)` below is the ONLY field ever mutated.
 */

// Named constants (pure-UI feel tuning). The 1-Euro defaults are paper reference values
// (Casiez et al. 2012: mincutoff=1.0, beta=0.007, dcutoff=1.0), not on-device-tuned for this canvas.

/**
 * 1-Euro minimum cutoff frequency (Hz) — higher = less lag at rest, more jitter.
 * **This is the responsiveness knob** — raise it if the painted curve feels
 * laggy/sticky, lower it if tremor shows through.
 *
 * The 1-Euro-paper reference default (Casiez et al. 2012: mincutoff=1.0) is a
 * pointing-device value and is far too aggressive for direct paint
 * manipulation: at rest (near-zero finger speed) `alpha()` collapses toward
 * `1 / (1 + tau/dt)` with `tau = 1/(2π·cutoff)`. At ~120 Hz sampling
 * (dt≈8ms), a 1.0 Hz cutoff gives alpha≈0.05 — the filtered value moves only
 * ~5%/frame toward the finger, ~160ms to converge. That is the defect
 * this causes: "on a previously set band, wiggling around makes the
 * band progressively move toward the level being touched" — the curve is
 * chasing the hand, not tracking it, because [OneEuroFilter.filter] blends
 * against the OLD filtered value every frame using this near-static alpha.
 *
 * Raised to 20 Hz: alpha≈0.50 at the same dt (~3-4 frames, ~30ms to
 * converge) — near-pass-through at rest so the curve tracks the finger
 * directly, while the derivative term ([STUDIO_PAINT_ONE_EURO_BETA]) still
 * widens the cutoff further on fast flicks to kill overshoot. Tunable
 * FEEL constant — dial higher (30-40) for even
 * snappier/more-direct tracking, lower (8-12) if tremor/jitter shows on
 * real hardware. Do NOT drop this back toward ≤~2 Hz — that reintroduces the
 * drift defect.
 */
internal const val STUDIO_PAINT_ONE_EURO_MIN_CUTOFF_HZ = 20.0f

/**
 * 1-Euro speed coefficient — higher = more aggressive lag reduction at speed
 * (widens the adaptive cutoff above [STUDIO_PAINT_ONE_EURO_MIN_CUTOFF_HZ] as
 * finger velocity rises), trading fast-flick lag for fast-flick jitter.
 * Left at the paper reference default — the next tunable dial if fast-flick lag is
 * still perceptible after the min-cutoff raise.
 */
internal const val STUDIO_PAINT_ONE_EURO_BETA = 0.007f

/**
 * 1-Euro derivative-channel cutoff (Hz) — smooths the velocity ESTIMATE
 * itself (the input to [STUDIO_PAINT_ONE_EURO_BETA]'s adaptive-cutoff term),
 * not the position channel. Left at the paper reference default; tune only if the velocity
 * estimate looks noisy/overreactive on-device.
 */
internal const val STUDIO_PAINT_ONE_EURO_D_CUTOFF_HZ = 1.0f

/**
 * The manual-edit gain envelope, ±dB — [BiquadBand.gainDb] KDoc. Fixed (not
 * the dynamic, curve-content-derived `maxDb` [FrequencyResponseCurve][com.voxmachinaaudio.player.ui.screens.eq.FrequencyResponseCurve]
 * computes for RENDERING). Paint always writes into this fixed envelope —
 * see [canvasYToGainDb] KDoc for why a fixed axis is the correct choice for
 * an INPUT mapping even though the read-only curve's render axis is dynamic.
 */
internal const val STUDIO_PAINT_AXIS_MAX_DB = 12f

/**
 * Minimum |ΔgainDb| for a sample to count as a real paint edit — the
 * dwell/micro-tremor deadband. 1-Euro's filtered output is never bit-identical
 * between touch samples even when the finger is nominally still, so without
 * this every digitizer-jitter sample emitted a "changed" bands list and
 * re-recorded the curve layer at ~120 Hz (the field "wander back and dwell →
 * unresponsive" root cause). Sub-perceptible on the ±12 dB axis. Compared
 * against the band's LAST-COMMITTED gainDb (a true deadband, not a frame-delta),
 * so slow deliberate movement still lands every edit, just coalesced — no lag,
 * no missed edits. Tunable feel constant.
 */
internal const val STUDIO_PAINT_GAIN_DEADBAND_DB = 0.1f

/** Mirrors [com.voxmachinaaudio.player.ui.screens.eq.FrequencyResponseCurve]'s `minFreq`. */
internal const val STUDIO_PAINT_MIN_FREQ_HZ = 20f

/** Mirrors [com.voxmachinaaudio.player.ui.screens.eq.FrequencyResponseCurve]'s `maxFreq`. */
internal const val STUDIO_PAINT_MAX_FREQ_HZ = 20000f


/**
 * The 1-Euro low-pass filter (Casiez, Roussel & Vogel, 2012) — adaptive
 * cutoff: slow motion is smoothed heavily (low jitter), fast motion is
 * smoothed lightly (low lag). Filters ONE scalar channel; [StudioPaintStroke]
 * runs two independent instances (x, y) — "smooth the hand",
 * never the resulting band gains (no post-hoc curve smoothing/auto-feather).
 *
 * Stateful and NOT thread-safe — one instance per stroke, per axis, single
 * composer/gesture thread only (matches [StudioPaintStroke]'s lifetime).
 */
internal class OneEuroFilter(
    private val minCutoffHz: Float = STUDIO_PAINT_ONE_EURO_MIN_CUTOFF_HZ,
    private val beta: Float = STUDIO_PAINT_ONE_EURO_BETA,
    private val derivativeCutoffHz: Float = STUDIO_PAINT_ONE_EURO_D_CUTOFF_HZ,
) {
    private var initialized = false
    private var prevFilteredValue = 0f
    private var prevDerivative = 0f
    private var prevTimestampNanos = 0L

    /**
     * Filter one new sample. The first call seeds state and returns the raw
     * value unfiltered (nothing to smooth against yet) — mirrors the
     * reference implementation's bootstrap behavior.
     */
    fun filter(value: Float, timestampNanos: Long): Float {
        if (!initialized) {
            initialized = true
            prevFilteredValue = value
            prevDerivative = 0f
            prevTimestampNanos = timestampNanos
            return value
        }
        val dtNanos = (timestampNanos - prevTimestampNanos).coerceAtLeast(1L)
        prevTimestampNanos = timestampNanos
        val dtSeconds = dtNanos / 1_000_000_000f

        val rawDerivative = (value - prevFilteredValue) / dtSeconds
        val filteredDerivative = lowPass(rawDerivative, prevDerivative, alpha(derivativeCutoffHz, dtSeconds))
        prevDerivative = filteredDerivative

        val adaptiveCutoff = minCutoffHz + beta * abs(filteredDerivative)
        val filteredValue = lowPass(value, prevFilteredValue, alpha(adaptiveCutoff, dtSeconds))
        prevFilteredValue = filteredValue
        return filteredValue
    }

    private fun alpha(cutoffHz: Float, dtSeconds: Float): Float {
        val tau = 1f / (2f * PI.toFloat() * cutoffHz)
        return 1f / (1f + tau / dtSeconds)
    }

    private fun lowPass(value: Float, prev: Float, a: Float): Float = a * value + (1f - a) * prev
}


/** One (already 1-Euro-filtered) point on a paint stroke, in canvas pixel space. */
internal data class StrokeSample(val xPx: Float, val yPx: Float)

/**
 * Invert [com.voxmachinaaudio.player.ui.screens.eq.FrequencyResponseCurve]'s
 * `y = h/2 - (db/maxDb) * (h/2)` render mapping to recover a gain from a
 * canvas y position. Always clamps to `[-maxDb, maxDb]` — the manual-edit
 * envelope (BiquadBand.gainDb KDoc), matching [STUDIO_PAINT_AXIS_MAX_DB].
 *
 * **Fixed vs. dynamic axis.** The read-only curve's OWN `maxDb` computation is still
 * DYNAMIC by default (`max(12f, max(|curveMin|, |curveMax|) + 2f)` — the
 * inline [com.voxmachinaaudio.player.ui.screens.eq.EqScreen] editor is
 * unaffected and keeps that behavior byte-for-byte). Painting deliberately
 * uses the FIXED [STUDIO_PAINT_AXIS_MAX_DB] (=12) for the y→gain inversion
 * rather than re-deriving the dynamic bound per frame: (a) the manual-edit
 * envelope IS ±12 dB by contract — painting is a manual edit; (b) a dynamic
 * axis would make the mapping itself shift WHILE the user paints (the
 * curve's own maxDb depends on the very gains being painted), which is a
 * circular, jittery target, not a stable canvas. The Studio's own paint
 * canvas RENDERS
 * [com.voxmachinaaudio.player.ui.screens.eq.FrequencyResponseCurve] with
 * `fixedAxisMaxDb = STUDIO_PAINT_AXIS_MAX_DB` — the render axis is pinned to
 * the SAME fixed ±12 axis this input mapping uses, so finger position and
 * drawn curve position agree pixel-for-pixel (no "see one thing, touch
 * another" gap on the Studio surface). An out-of-envelope
 * IMPORTED curve opened in the Studio still renders clamped to ±12 (the
 * curve's existing `coerceIn` does this once its `maxDb` is pinned) and a
 * touch on such a band pulls it back inside the envelope on first stroke
 * contact — intended (manual edit SHOULD re-envelope), not a residual gap.
 */
internal fun canvasYToGainDb(
    yPx: Float,
    canvasHeightPx: Float,
    maxDb: Float = STUDIO_PAINT_AXIS_MAX_DB,
): Float {
    if (canvasHeightPx <= 0f) return 0f
    val halfHeight = canvasHeightPx / 2f
    val gainDb = maxDb * (halfHeight - yPx) / halfHeight
    return gainDb.coerceIn(-maxDb, maxDb)
}

/**
 * Mirrors [com.voxmachinaaudio.player.ui.screens.eq.FrequencyResponseCurve]'s
 * log-Hz→x mapping exactly (`(log10(freq) - logMin) / (logMax - logMin) * w`),
 * so a band's x on the canvas — and a stroke's x — agree with the SAME
 * points the read-only curve draws its band-frequency dots at
 * (`FrequencyResponseCurve.kt:254-262`).
 */
internal fun freqToCanvasX(
    freqHz: Float,
    canvasWidthPx: Float,
    minFreqHz: Float = STUDIO_PAINT_MIN_FREQ_HZ,
    maxFreqHz: Float = STUDIO_PAINT_MAX_FREQ_HZ,
): Float {
    if (canvasWidthPx <= 0f) return 0f
    val logMin = log10(minFreqHz)
    val logMax = log10(maxFreqHz)
    val clampedFreq = freqHz.coerceIn(minFreqHz, maxFreqHz)
    val logFreq = log10(clampedFreq)
    return ((logFreq - logMin) / (logMax - logMin)) * canvasWidthPx
}

/**
 * Piecewise-linear interpolation of a stroke's y at a given x. Points are
 * sorted by x before interpolating — **judgment call**: this flattens the
 * stroke into a function-of-x (one y per x), which discards any information
 * from a backward or looping finger motion. This is the same "curve is a
 * function of frequency" model [computeGraphicFirTargetDb][com.voxmachinaaudio.player.ui.screens.eq.computeGraphicFirTargetDb]
 * already uses for GRAPHIC-mode band interpolation — not a new modeling
 * choice, just applied to raw stroke input instead of band centers.
 *
 * Outside the stroke's own x-extent, returns the nearest endpoint's y
 * (flat extension) — callers only invoke this for x values ALREADY known to
 * be within the stroke's extent (the local-stroke x-extent gate in
 * [paintStrokeToBands] filters first), so this branch is defensive, not
 * load-bearing in the shipped call path.
 */
internal fun sampleStrokeYAtX(points: List<StrokeSample>, xPx: Float): Float {
    if (points.isEmpty()) return 0f
    if (points.size == 1) return points[0].yPx
    val sorted = points.sortedBy { it.xPx }
    return sampleSortedStrokeYAtX(sorted, xPx)
}

/**
 * Same interpolation/endpoint-extension contract as [sampleStrokeYAtX], but
 * assumes [sortedPoints] is ALREADY ascending by [StrokeSample.xPx] — no
 * internal sort. Avoids the per-band re-sort: calling [sampleStrokeYAtX]
 * once PER BAND PER FRAME re-`sortedBy`s the ENTIRE
 * stroke's points on every one of those calls — O(bands × points × log
 * points) per frame, with `points` itself growing without bound across a
 * long dwelling/backtracking stroke (see [StudioPaintStroke]'s x-quantized
 * store KDoc for the other half). This variant lets a caller sort
 * ONCE per frame ([paintStrokeToBands]'s `strokePointsSorted = true` path)
 * and reuse that single sorted list across every band in the loop.
 *
 * [sampleStrokeYAtX] itself is left untouched (still sorts internally) so
 * its own direct unit tests, and any caller that cannot guarantee
 * pre-sorted input, are unaffected.
 */
internal fun sampleSortedStrokeYAtX(sortedPoints: List<StrokeSample>, xPx: Float): Float {
    if (sortedPoints.isEmpty()) return 0f
    if (sortedPoints.size == 1) return sortedPoints[0].yPx
    val first = sortedPoints.first()
    val last = sortedPoints.last()
    if (xPx <= first.xPx) return first.yPx
    if (xPx >= last.xPx) return last.yPx
    for (i in 0 until sortedPoints.size - 1) {
        val a = sortedPoints[i]
        val b = sortedPoints[i + 1]
        if (xPx in a.xPx..b.xPx) {
            if (b.xPx == a.xPx) return a.yPx
            val t = (xPx - a.xPx) / (b.xPx - a.xPx)
            return a.yPx + t * (b.yPx - a.yPx)
        }
    }
    return last.yPx
}

/**
 * TreeMap-direct sibling of [sampleSortedStrokeYAtX] — same interpolation +
 * endpoint-extension contract, but samples directly from a `TreeMap<Int,
 * Float>` (x pixel-column -> y) via [java.util.TreeMap.floorKey] /
 * [java.util.TreeMap.ceilingKey] (O(log n)) instead of a linear scan over a
 * materialized `List<StrokeSample>`.
 *
 * Avoids per-frame work on the stroke store: materializing a
 * `List<StrokeSample>` of size P from the `store` TreeMap EVERY frame is an
 * O(P) allocation, and linear-scanning that list once PER BAND (as
 * [sampleSortedStrokeYAtX] does) is O(bands × P) per frame. Since the
 * store is already an ascending `TreeMap<Int, Float>`, this sampler goes
 * straight to the map — zero per-frame list allocation, O(log P) per band.
 *
 * [store]'s keys are the quantized (rounded-to-int-pixel) x columns
 * ([StudioPaintStroke]'s own KDoc) — the query point [xPx] is typically NOT
 * an integer (it is a band's [freqToCanvasX] position), so the bracketing
 * keys are located via `floor(xPx)`/`ceil(xPx)` rounded to `Int` before the
 * `floorKey`/`ceilingKey` lookup: since every store key is itself an
 * integer, "largest key <= xPx" is identical to "largest key <=
 * floor(xPx)", and "smallest key >= xPx" is identical to "smallest key >=
 * ceil(xPx)" — this is exact, not an approximation.
 */
internal fun sampleTreeMapYAtX(store: java.util.TreeMap<Int, Float>, xPx: Float): Float {
    if (store.isEmpty()) return 0f
    val firstKey = store.firstKey()
    if (store.size == 1) return store.getValue(firstKey)
    val lastKey = store.lastKey()
    if (xPx <= firstKey) return store.getValue(firstKey)
    if (xPx >= lastKey) return store.getValue(lastKey)

    val floorKey = store.floorKey(kotlin.math.floor(xPx).toInt())
    val ceilKey = store.ceilingKey(kotlin.math.ceil(xPx).toInt())
    // Defensive — unreachable given the endpoint checks above (xPx is strictly
    // between firstKey and lastKey, so both a floor and a ceiling key exist).
    if (floorKey == null) return store.getValue(firstKey)
    if (ceilKey == null) return store.getValue(lastKey)
    if (floorKey == ceilKey) return store.getValue(floorKey)

    val a = floorKey.toFloat()
    val b = ceilKey.toFloat()
    val ay = store.getValue(floorKey)
    val by = store.getValue(ceilKey)
    val t = (xPx - a) / (b - a)
    return ay + t * (by - ay)
}

/**
 * TreeMap-direct sibling of [paintStrokeToBands] — identical coalescing
 * contract (single `bands.map { ... }` pass, disabled bands never touched,
 * local-stroke x-extent gate, field-isolated `.copy(gainDb = ...)`, same
 * `!==`-same-reference-when-unchanged return), but samples [store] directly
 * via [sampleTreeMapYAtX] instead of materializing a `List<StrokeSample>`
 * first — see [sampleTreeMapYAtX] KDoc for the performance rationale.
 * [store]'s own ascending-key order supplies the `[minX, maxX]` extent gate
 * via [java.util.TreeMap.firstKey]/[java.util.TreeMap.lastKey] (O(log n),
 * no list build).
 *
 * **No direct-manipulation override here.** The grab is written into [store] by
 * [StudioPaintStroke.paint] at the grabbed band's own quantized x-column
 * BEFORE calling this function, so [sampleTreeMapYAtX]'s ordinary
 * exact-column read (`floorKey == ceilKey` at that column) returns the
 * grabbed value on every subsequent frame — snap AND persistence, with
 * [store] as the single source of truth instead of two parallel paths that
 * could disagree once the grab left the current frame. This
 * function is therefore pure store-interpolation, unconditionally.
 *
 * **Extent gate is rounded-int, not raw-float.** [store]'s keys are quantized to integer pixel columns (this
 * class's own KDoc), but a band's [freqToCanvasX] position is a raw float
 * that is essentially NEVER exactly integral. Comparing that raw float
 * directly against `store.firstKey()`/`store.lastKey()` has a real edge case:
 * when a stroke has touched only ONE
 * column (e.g. [StudioPaintStroke.paint]'s fresh grab-write, which anchors
 * the extent to exactly `round(bandX)`), a `bandX` whose fractional part
 * rounds UP lands strictly BELOW that single integer key — so `bandX <
 * minX` was spuriously true and the very band that was just grabbed got
 * excluded from its own extent, silently reverting to "untouched" instead
 * of the grabbed value. The gate rounds `bandX` to the SAME integer
 * pixel-column space the store itself uses before comparing against the
 * (already-integer) `firstKey()`/`lastKey()` — consistent with
 * [sampleTreeMapYAtX]'s own floor/ceil-in-integer-space contract, and exact
 * for the single-column case (the grabbed column's own rounded `bandX`
 * always equals the key it was just written at).
 */
internal fun paintStrokeToBandsFromStore(
    bands: List<BiquadBand>,
    store: java.util.TreeMap<Int, Float>,
    canvasWidthPx: Float,
    canvasHeightPx: Float,
    minFreqHz: Float = STUDIO_PAINT_MIN_FREQ_HZ,
    maxFreqHz: Float = STUDIO_PAINT_MAX_FREQ_HZ,
    maxDb: Float = STUDIO_PAINT_AXIS_MAX_DB,
    deadbandDb: Float = STUDIO_PAINT_GAIN_DEADBAND_DB,
): List<BiquadBand> {
    if (store.isEmpty() || canvasWidthPx <= 0f || canvasHeightPx <= 0f) return bands

    val minKey = store.firstKey()
    val maxKey = store.lastKey()
    if (minKey > maxKey) return bands // defensive; unreachable — TreeMap keys are ordered

    var changed = false
    val updated = bands.map { band ->
        if (!band.enabled) return@map band
        val bandX = freqToCanvasX(band.frequency, canvasWidthPx, minFreqHz, maxFreqHz)
        val bandXRounded = Math.round(bandX)
        if (bandXRounded < minKey || bandXRounded > maxKey) return@map band
        val sampledY = sampleTreeMapYAtX(store, bandX)
        val newGainDb = canvasYToGainDb(sampledY, canvasHeightPx, maxDb)
        if (abs(newGainDb - band.gainDb) < deadbandDb) return@map band
        changed = true
        band.copy(gainDb = newGainDb)
    }
    return if (changed) updated else bands
}

/**
 * The batched, coalesced, gain-only paint write (BINDING).
 * Builds the FULL updated [BiquadBand] list in ONE pass — a single
 * `bands.map { ... }` — so a stroke touching N bands produces exactly ONE
 * list reassignment, never N per-band-writer calls (`onGraphicGainChangedShared`
 * / `onParametricBandChangedShared`, `EqScreen.kt:846-867`, are NOT reused
 * here for that reason — reusing them per-touched-band would reintroduce the
 * N-emits-per-frame defect).
 *
 * Reuses [BiquadBand]'s existing `.copy(gainDb = ...)` idiom — the SAME
 * field-isolated mutation `onGraphicGainChangedShared`/`onParametricBandChangedShared`
 * use, just applied across every locally-touched band in one traversal
 * instead of one call per index.
 *
 * **Local/partial strokes:** a band only responds if its
 * [freqToCanvasX] position falls within `[min(strokePoints.x), max(strokePoints.x)]`
 * — bands outside the stroke's x-extent are left completely untouched
 * (same reference, not even a no-op `.copy()`).
 *
 * **Disabled bands are never touched** — judgment call: disabled bands
 * render no dot on the curve ([FrequencyResponseCurve]'s band-marker loop
 * skips `!band.enabled`) and contribute nothing to the visible curve a
 * stroke is drawn against, so painting "through" one would silently arm a
 * gain the user never saw respond.
 *
 * Returns the SAME [bands] reference (not a copy) when nothing changed —
 * lets callers cheaply detect "did this frame's sample actually touch
 * anything" via referential inequality, which is how the gesture owner
 * decides whether to emit at all (an emit only fires when
 * `paintStrokeToBands(...) !== bands`).
 *
 * @param strokePointsSorted Default `false` sorts [strokePoints] once, here, before the band loop — NOT once
 *   per band via [sampleStrokeYAtX]'s own internal
 *   sort). Callers who can already guarantee [strokePoints] is ascending by
 *   [StrokeSample.xPx] — [StudioPaintStroke.paint], via its x-quantized
 *   `TreeMap` store — pass `true` to skip the sort entirely. Either way the
 *   band loop below calls [sampleSortedStrokeYAtX] (never the self-sorting
 *   [sampleStrokeYAtX]), so the sort happens AT MOST once per frame, not
 *   once per band per frame.
 */
internal fun paintStrokeToBands(
    bands: List<BiquadBand>,
    strokePoints: List<StrokeSample>,
    canvasWidthPx: Float,
    canvasHeightPx: Float,
    minFreqHz: Float = STUDIO_PAINT_MIN_FREQ_HZ,
    maxFreqHz: Float = STUDIO_PAINT_MAX_FREQ_HZ,
    maxDb: Float = STUDIO_PAINT_AXIS_MAX_DB,
    strokePointsSorted: Boolean = false,
    deadbandDb: Float = STUDIO_PAINT_GAIN_DEADBAND_DB,
): List<BiquadBand> {
    if (strokePoints.isEmpty() || canvasWidthPx <= 0f || canvasHeightPx <= 0f) return bands

    val sortedPoints = if (strokePointsSorted) strokePoints else strokePoints.sortedBy { it.xPx }
    val minX = sortedPoints.first().xPx
    val maxX = sortedPoints.last().xPx
    if (minX > maxX) return bands // defensive; unreachable given a non-empty sorted list

    var changed = false
    val updated = bands.map { band ->
        if (!band.enabled) return@map band
        val bandX = freqToCanvasX(band.frequency, canvasWidthPx, minFreqHz, maxFreqHz)
        if (bandX < minX || bandX > maxX) return@map band
        val sampledY = sampleSortedStrokeYAtX(sortedPoints, bandX)
        val newGainDb = canvasYToGainDb(sampledY, canvasHeightPx, maxDb)
        if (abs(newGainDb - band.gainDb) < deadbandDb) return@map band
        changed = true
        band.copy(gainDb = newGainDb)
    }
    return if (changed) updated else bands
}

/** Pure, direct-test-target predicate for the tap-vs-stroke gate — see [studioPaintGesture] KDoc. */
internal fun strokeExceedsTouchSlop(accumulatedDistancePx: Float, touchSlopPx: Float): Boolean =
    accumulatedDistancePx > touchSlopPx


/**
 * Owns ONE paint stroke's state: two independent [OneEuroFilter]s (x, y —
 * "smooth the hand") and the growing, filtered point history. [paint] is the
 * single entry point the gesture owner calls once per drag callback,
 * delegating to [paintStrokeToBands] for the actual batched write.
 *
 * Stateful, single-use — a fresh instance per stroke (constructed in
 * [studioPaintGesture]'s `onDragStart`).
 *
 * **Point-store bounding:** an unbounded history (one more sample on every drag callback)
 * would let a long dwelling/backtracking stroke (never lifting) accumulate
 * thousands of points, and [paintStrokeToBands] would sample that WHOLE growing
 * list once per band per frame (O(bands × points × log points) per frame,
 * quadratic over the stroke's lifetime).
 *
 * [sampleStrokeYAtX] (and [sampleSortedStrokeYAtX]) already flattens the
 * stroke into a function of x — one y per x — before anything reads it, so
 * the point store never needed more than one sample per canvas x-column in
 * the first place. The store below is therefore keyed on the QUANTIZED
 * (rounded-to-int-pixel) x column, last-write-wins: `TreeMap<Int, Float>`
 * (key = x pixel-column, value = filtered y) gives O(log n) ordered insert
 * AND free ascending-key iteration, so the point count is bounded by the
 * canvas's pixel width regardless of how long or how much the finger
 * dwells/backtracks — and revisiting a column simply overwrites its y to the
 * finger's current position, which is also the intuitive backtrack
 * behavior. Sub-pixel quantization is imperceptible on the drawn curve.
 * [addRawPoint]'s RETURNED [StrokeSample] is still the exact, un-quantized
 * 1-Euro-filtered value — haptics/glow co-choreography reads that return
 * value directly, never the store, so this bounding is invisible to them.
 */
internal class StudioPaintStroke(
    private val minFreqHz: Float = STUDIO_PAINT_MIN_FREQ_HZ,
    private val maxFreqHz: Float = STUDIO_PAINT_MAX_FREQ_HZ,
    private val maxDb: Float = STUDIO_PAINT_AXIS_MAX_DB,
) {
    private val filterX = OneEuroFilter()
    private val filterY = OneEuroFilter()

    /** x pixel-column (rounded) -> filtered y, last-write-wins; TreeMap keeps ascending-x order for free. */
    private val store = java.util.TreeMap<Int, Float>()

    /**
     * Feed one raw (unfiltered) canvas-pixel sample; filters it in place
     * before recording. Returns the filtered [StrokeSample] — the haptics driver reuses
     * this same value (never a re-derivation) to drive [StudioHaptics]
     * crossing detection off the identical smoothed coordinates the curve
     * itself paints from ("smooth the hand, never the truth").
     * The RETURNED value is the exact filtered sample, unaffected by the
     * store's x-quantization (see class KDoc) — only the recorded history
     * used for [paint]'s sampling is quantized.
     */
    fun addRawPoint(xPx: Float, yPx: Float, timestampNanos: Long): StrokeSample {
        val filteredX = filterX.filter(xPx, timestampNanos)
        val filteredY = filterY.filter(yPx, timestampNanos)
        store[Math.round(filteredX)] = filteredY
        return StrokeSample(filteredX, filteredY)
    }

    /** Number of distinct x-columns recorded so far (bounded by canvas width) — test/diagnostic visibility only. */
    fun pointCount(): Int = store.size

    /**
     * Batched write against the CURRENT stroke history — see
     * [paintStrokeToBandsFromStore] for the coalescing contract. Returns
     * `bands` unchanged (same reference) if this stroke has not yet touched
     * anything.
     *
     * Calls [paintStrokeToBandsFromStore]
     * directly against [store] — zero per-frame list allocation (`P` = distinct
     * x-columns touched so far), O(log P) per band via [sampleTreeMapYAtX].
     *
     * **Grab persistence.** The grab is recorded in [store], not applied as a
     * same-frame-only override: an override that snapped the nearest-to-finger band directly to the
     * finger's current y WITHOUT recording it would revert once a DIFFERENT band became nearest,
     * since the grabbed band would be re-derived from [store] via [sampleTreeMapYAtX], which
     * never learned about the grab. So BEFORE delegating to
     * [paintStrokeToBandsFromStore], this function finds the single enabled
     * band whose [freqToCanvasX] position is nearest [currentSampleXPx] (one
     * linear pass, same O(bands) cost the old override paid) and writes
     * `store[Math.round(nearestBandX)] = currentSampleYPx` — i.e. it records
     * the grab AT THE BAND'S OWN COLUMN in the stroke history itself, not as
     * a parallel override. Deliberately NOT gated by the `[minX, maxX]`
     * extent check [paintStrokeToBandsFromStore] applies to every other
     * column: writing this column is what EXTENDS/anchors the extent to
     * include the grabbed band (grabbing a band must register it even if
     * it is the stroke's first, or only, touched column). From then on,
     * [sampleTreeMapYAtX]'s ordinary exact-column read (`floorKey ==
     * ceilKey` at that column) returns the grabbed value on every
     * subsequent frame regardless of which band is nearest NOW — snap AND
     * persistence, [store] as the single source of truth. [paintStrokeToBandsFromStore]
     * therefore takes no separate override parameters (the grab lives in the map itself) —
     * see that function's KDoc.
     *
     * @param currentSampleXPx the finger's CURRENT (this-frame) filtered
     *   canvas x — the grab-persistence anchor above. Defaults to `NaN`,
     *   which skips the grab-write entirely (pure store-interpolation for
     *   every band) — callers that
     *   don't (yet) have a current sample are unaffected.
     * @param currentSampleYPx the finger's CURRENT (this-frame) filtered
     *   canvas y, paired with [currentSampleXPx]. Defaults to `NaN`.
     */
    fun paint(
        bands: List<BiquadBand>,
        canvasWidthPx: Float,
        canvasHeightPx: Float,
        currentSampleXPx: Float = Float.NaN,
        currentSampleYPx: Float = Float.NaN,
    ): List<BiquadBand> {
        if (!currentSampleXPx.isNaN() && canvasWidthPx > 0f) {
            var nearestBandX = Float.NaN
            var bestDistance = Float.MAX_VALUE
            for (band in bands) {
                if (!band.enabled) continue
                val bandX = freqToCanvasX(band.frequency, canvasWidthPx, minFreqHz, maxFreqHz)
                val distance = abs(bandX - currentSampleXPx)
                if (distance < bestDistance) {
                    bestDistance = distance
                    nearestBandX = bandX
                }
            }
            if (!nearestBandX.isNaN()) {
                // Write BOTH bracketing integer columns (floor and ceil of the
                // band's own, generally non-integral, x) to the SAME grabbed
                // value — not just Math.round()'s single nearest column.
                // [sampleTreeMapYAtX] only short-circuits to an EXACT read
                // when its floorKey/ceilKey search lands on the SAME key,
                // which for a non-integer query x is mathematically
                // impossible with a single written column (floor(x) and
                // ceil(x) are two DIFFERENT integers whenever x isn't already
                // integral, so a lone `round(x)` write leaves the OTHER side
                // of the bracket to fall through to the nearest pre-existing
                // stroke column — a smaller version of the
                // "moves away and reverts" defect, and a break in `sampleTreeMapYAtX`'s
                // tight-tolerance parity with a directly-set gain). Writing floor AND ceil to the identical
                // value makes both bracket keys resolve to THIS write
                // regardless of `bandX`'s fractional part, and interpolating
                // between two equal y-values returns that value exactly
                // (`ay + t * (by - ay)` with `ay == by`) — the same
                // floor/ceil-bracketing discipline this file's own deadband
                // tests already use to pin an exact sample.
                val floorX = kotlin.math.floor(nearestBandX).toInt()
                val ceilX = kotlin.math.ceil(nearestBandX).toInt()
                store[floorX] = currentSampleYPx
                store[ceilX] = currentSampleYPx
            }
        }
        return paintStrokeToBandsFromStore(bands, store, canvasWidthPx, canvasHeightPx, minFreqHz, maxFreqHz, maxDb)
    }
}


/**
 * The unified paint gesture-owner Modifier — ONE `pointerInput` over the
 * studio canvas region. A drag = a paint
 * stroke; a tap that never exceeds touch-slop is a no-op (never jumps a
 * single band) — this is [androidx.compose.foundation.gestures.detectDragGestures]'s
 * OWN built-in slop handling (`onDragStart` fires only after slop is
 * crossed), not a hand-rolled re-implementation.
 *
 * Gate-5 reuse (`BandControls.kt:150-198` `GraphicBandRow`'s drag block):
 * the outer `try`/`finally` rebalances [onPaintingChanged]`(false)` if the
 * `pointerInput` COROUTINE itself is cancelled (key change / composable
 * leaves composition) mid-stroke — a path `detectDragGestures`'s own
 * `onDragEnd`/`onDragCancel` callbacks do NOT run for, exactly the hazard
 * `BandControls.kt:152-159`'s comment documents for its own drag block.
 *
 * **Hazard:** unlike
 * the `BandControls` drag guard (which only needs to rebalance a counter),
 * a stroke that never calls [onStrokeEnd] leaves the ViewModel's `markDirty`
 * PERMANENTLY deferred even though the engine/DataStore already
 * received the painted config — the Apply-Now visibility machinery would
 * never learn the config changed. Both `onDragCancel` (pointer stolen by
 * another gesture consumer, e.g. a `BackHandler`-adjacent system gesture)
 * AND the `finally` coroutine-cancellation path therefore call [onStrokeEnd]
 * exactly like `onDragEnd` — cancellation is treated identically to a
 * deliberate release, not as "discard and forget," because the alternative
 * (a silently-diverged engine/orchestrator dirty-state) is the worse failure
 * mode. [onStrokeEnd] is only actually invoked once a stroke has painted at
 * least one band (`strokeDidPaint`) — a slop-crossing drag that never landed
 * over any band's x-extent still counts as a true no-op, matching the tap
 * case, and does not spuriously assert `markDirty`.
 *
 * @param canPaint Gate on `studioMutationControlsEnabled` at the
 *   call site — this Modifier does not re-derive that predicate itself.
 *   Keys the `pointerInput` block, so flipping it mid-stroke restarts (and,
 *   per the paragraph above, cleanly rebalances) the gesture.
 * @param bandsProvider Read the LATEST `bands` at the moment a NEW stroke
 *   begins (`onDragStart`) — a lambda, not a captured `List<BiquadBand>`
 *   parameter, so successive strokes see fresh state without needing
 *   `pointerInput`'s key to include `bands` (which would restart the
 *   gesture — and drop an in-flight stroke — on every single paint frame,
 *   since painting itself mutates `bands`). Callers pass
 *   `{ latestBands.value }` off a `rememberUpdatedState` (mirrors
 *   `EqScreen`'s own stale-closure defenses).
 * @param onPaint Fired at most once per drag callback (i.e., once per
 *   frame's pointer sample) with the FULL updated `bands` list — the
 *   emit-coalescing contract: the caller wires this to the
 *   debounced-push half of the `emitConfig`/`emitConfigImmediate` pair
 *   (`immediate = false`, `deferMarkDirty = true`).
 * @param onStrokeEnd Fired once per stroke on release/cancel — but ONLY if
 *   the stroke actually touched a band (see hazard note above). Caller wires
 *   this to the immediate-flush + markDirty-assert half
 *   (`immediate = true`, `deferMarkDirty = false`) — the pointer-up
 *   `markDirty(EQ)` assertion.
 * @param onPaintingChanged `true` at stroke start, `false` at every exit
 *   path (end/cancel/coroutine-cancellation) — the drag-guard contract
 *   (`BandControls.onDragActiveChanged` KDoc) reused verbatim. Caller
 *   threads this into the SAME hoisted `activeDragCount` instance
 *   [TuningStudioShell] owns (shares the SAME
 *   `activeDragCount` instance, not a new one).
 * @param haptics The tiered, fault-caged detent engine
 *   ([StudioHaptics]). `null` fully disables the haptic layer (no
 *   [StudioPaintHapticsDriver] is even constructed) — this Modifier does not
 *   re-derive the per-user "studio haptics" consent toggle itself; the call
 *   site ([TuningStudioShell]'s `rememberStudioHaptics`) passes `null` when
 *   the toggle is off OR passes a live [StudioHaptics] whose own `enabled`
 *   field may ALSO independently gate dispatch — either is sufficient to
 *   silence the engine. Driven off the SAME filtered [StrokeSample] values
 *   [StudioPaintStroke.addRawPoint] already computes ("smooth
 *   the hand, never the truth"); never blocks the stroke (fire-and-forget,
 *   [StudioHaptics.fire] itself never suspends).
 * @param glowEnabled The golden-glow visual pulse's own gate,
 *   deliberately SEPARATE from [haptics]/`haptics.enabled` (the glow is gated on
 *   `rememberReduceMotion()` only, NOT the haptics toggle — keep them
 *   independent). A PROVIDER (`() -> Boolean`),
 *   not a raw `Boolean` — mirrors [bandsProvider]: it is dereferenced LIVE
 *   inside this Modifier's `pointerInput(canPaint)` coroutine at every drag
 *   sample (the `glowEnabled()` calls below), not once at composition time.
 *   A raw `Boolean` parameter would freeze into the coroutine's closure at
 *   whatever value held when `pointerInput(canPaint)` last (re)launched —
 *   this file's own stale-closure discipline forbids that for any
 *   value the caller can still mutate mid-stroke. The call site
 *   ([TuningStudioShell]) passes `{ latestGlowEnabled.value }` off a
 *   `rememberUpdatedState(!reduceMotion)` — a user with haptics OFF but
 *   reduce-motion also off still sees the glow, and vice versa.
 * @param onGlowPulse Fired on EVERY
 *   drag sample while [glowEnabled] holds (a continuous trail, not only on
 *   detent crossings), positioned at the SAME filtered [StrokeSample] the
 *   haptic engine reads. Weight is classified off the SAME crossing data
 *   [haptics] fires from (co-choreography, [studioGlowWeightForEvents]) —
 *   HEAVY exactly at a center/rail crossing, LIGHT for every other sample
 *   (the continuous base that fills the inter-detent gaps). `null` fully
 *   disables glow-event generation (no cost beyond the crossing detection
 *   [haptics]'s own driver already performs).
 */
@Composable
internal fun Modifier.studioPaintGesture(
    canPaint: Boolean,
    bandsProvider: () -> List<BiquadBand>,
    onPaint: (List<BiquadBand>) -> Unit,
    onStrokeEnd: (List<BiquadBand>) -> Unit,
    onPaintingChanged: (Boolean) -> Unit,
    minFreqHz: Float = STUDIO_PAINT_MIN_FREQ_HZ,
    maxFreqHz: Float = STUDIO_PAINT_MAX_FREQ_HZ,
    maxDb: Float = STUDIO_PAINT_AXIS_MAX_DB,
    haptics: StudioHaptics? = null,
    glowEnabled: () -> Boolean = { false },
    onGlowPulse: ((StudioGlowWeight, Float, Float) -> Unit)? = null,
): Modifier = this.pointerInput(canPaint) {
    if (!canPaint) return@pointerInput
    // Per-stroke mutable state — reset at each onDragStart (a fresh gesture
    // round; detectDragGestures loops internally like awaitEachGesture, so
    // this pointerInput block runs ONE detector for the composable's whole
    // lifetime, not one per stroke). Declared OUTSIDE the try below (not
    // inside it) so the finally block — which must rebalance/commit against
    // the SAME in-flight stroke on coroutine-level cancellation — can still
    // see them; a try-scoped declaration would be invisible to its own
    // finally.
    var strokeActive = false
    var stroke: StudioPaintStroke? = null
    var currentBands: List<BiquadBand> = emptyList()
    var strokeDidPaint = false
    // A fresh crossing-detection driver per stroke, exactly like
    // `stroke` itself; `null` when [haptics] is null so the change callback
    // below can skip the whole haptic branch with one cheap check per frame.
    var hapticsDriver: StudioPaintHapticsDriver? = null
    try {
        detectDragGestures(
            onDragStart = { offset ->
                strokeActive = true
                strokeDidPaint = false
                onPaintingChanged(true)
                currentBands = bandsProvider()
                stroke = StudioPaintStroke(minFreqHz, maxFreqHz, maxDb).also {
                    it.addRawPoint(offset.x, offset.y, System.nanoTime())
                }
                // The driver is shared infrastructure for BOTH
                // haptics and glow (co-choreography), so it must exist
                // whenever EITHER consumer wants it, not only when [haptics]
                // is non-null.
                if (haptics != null || onGlowPulse != null) hapticsDriver = StudioPaintHapticsDriver()
            },
            onDragEnd = {
                strokeActive = false
                onPaintingChanged(false)
                if (strokeDidPaint) onStrokeEnd(currentBands)
                stroke = null
                hapticsDriver = null
            },
            onDragCancel = {
                strokeActive = false
                onPaintingChanged(false)
                // See KDoc "Hazard" note — cancel commits identically to
                // a deliberate release, not a silent discard.
                if (strokeDidPaint) onStrokeEnd(currentBands)
                stroke = null
                hapticsDriver = null
            },
        ) { change, _ ->
            change.consume()
            val activeStroke = stroke ?: return@detectDragGestures
            val filteredSample = activeStroke.addRawPoint(change.position.x, change.position.y, System.nanoTime())
            val newBands = activeStroke.paint(
                currentBands, size.width.toFloat(), size.height.toFloat(),
                currentSampleXPx = filteredSample.xPx, currentSampleYPx = filteredSample.yPx,
            )
            if (newBands !== currentBands) {
                currentBands = newBands
                strokeDidPaint = true
                onPaint(currentBands)
            }
            // Fire-and-forget haptic dispatch off the SAME filtered
            // sample [paint] just consumed above. Driven AFTER the paint write
            // (never gates or delays it) so a haptic fault can never stall the
            // stroke — `hapticsDriver`/`haptics` are both null-checked, and
            // [StudioHaptics.fire] itself is internally caged (never throws).
            //
            // The glow is INDEPENDENT of the per-user haptics toggle (gated on
            // reduce-motion only), so crossing detection runs whenever ANY consumer
            // (haptics OR glow) wants it (`crossingsWanted`), not only when haptics
            // is enabled. `hapticsOn` (below) still independently gates the actual
            // `StudioHaptics.fire` dispatch, so a disabled haptics toggle
            // still silences vibration — only the shared crossing-math is not
            // skipped. [detentCrossings] is a small bounded loop
            // (≤~24 iterations at the shipped ±12dB/1dB-step defaults), so
            // this is a bounded, cheap per-frame cost.
            val activeHapticsDriver = hapticsDriver
            if (activeHapticsDriver != null) {
                val gainDb = canvasYToGainDb(filteredSample.yPx, size.height.toFloat(), maxDb)
                val hapticsHandle = haptics
                val hapticsOn = hapticsHandle != null && hapticsHandle.enabled
                val crossingsWanted = hapticsOn || (glowEnabled() && onGlowPulse != null)
                // Band-center x-positions are only computed when the comb tier
                // is armed (STUDIO_HAPTIC_COMB_ENABLED) — dormant by default
                // (see StudioHapticCrossings.kt), so this list-build is a
                // per-frame no-op cost in the shipped default configuration.
                val bandCenterXsPx = if (crossingsWanted && STUDIO_HAPTIC_COMB_ENABLED) {
                    currentBands.filter { it.enabled }
                        .map { band -> freqToCanvasX(band.frequency, size.width.toFloat(), minFreqHz, maxFreqHz) }
                } else {
                    emptyList()
                }
                val events = activeHapticsDriver.onSample(
                    filteredSample.xPx, gainDb, bandCenterXsPx, emit = crossingsWanted,
                )
                if (hapticsOn) {
                    events.detents.forEach { crossing ->
                        hapticsHandle.fire(
                            if (crossing.isCenter || crossing.isRail) StudioDetentClass.HEAVY else StudioDetentClass.LIGHT,
                        )
                    }
                    if (events.combIndices.isNotEmpty()) hapticsHandle.fire(StudioDetentClass.COMB)
                }
                // The glow fires EVERY sample the finger is dragged through (not only
                // on a detent crossing), so it follows the finger at frame
                // rate and overlaps into a continuous trail instead of
                // isolated dots at ~1dB detent spacing with dead gaps
                // between. [studioGlowPulseForSample] supplies the
                // co-choreographed HEAVY/LIGHT classification off the SAME
                // [events] the haptic branch above consumed (brighter exactly
                // at center/rail detents, same crossing data, same filtered
                // gesture point) — a `null` result (no crossing this sample,
                // the common case since detents are per-integer-dB not
                // per-frame) falls back to LIGHT instead of suppressing
                // the fire entirely, so the base trail fills the inter-detent
                // gaps. The suppression contract (reduce-motion) is
                // owned by [studioGlowPulseForSample]/[glowEnabled] — a
                // disabled gate fires nothing at all. Haptics are
                // NOT affected: [hapticsHandle.fire] above
                // dispatches only from `events.detents`/`combIndices`
                // (crossing-only), never per-sample — a continuous BUZZ would
                // be a regression.
                if (onGlowPulse != null && glowEnabled()) {
                    val weight = studioGlowPulseForSample(events, glowAllowed = true) ?: StudioGlowWeight.LIGHT
                    onGlowPulse(weight, filteredSample.xPx, filteredSample.yPx)
                }
            }
        }
    } finally {
        // Gate-5 reuse (BandControls.kt:152-159 KDoc) — coroutine-level
        // cancellation of THIS pointerInput block (its key is `canPaint`; a
        // mid-stroke flip restarts it) skips BOTH onDragEnd and onDragCancel
        // above, so the hoisted activeDragCount/markDirty-defer state would
        // wedge, and a painted-but-uncommitted stroke would leave markDirty
        // permanently deferred, without this rebalancing path.
        if (strokeActive) {
            onPaintingChanged(false)
            if (strokeDidPaint) onStrokeEnd(currentBands)
        }
    }
}
