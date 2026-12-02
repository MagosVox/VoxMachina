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

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationVector1D
import androidx.compose.animation.core.FastOutLinearInEasing
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Stable
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.snapshots.SnapshotStateList
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.RadialGradientShader
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.unit.dp
import com.voxmachinaaudio.player.ui.theme.Auramite
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * The transient golden-glow visual pulse, co-choreographed with the haptic engine off the SAME
 * detent-crossing events ([StudioHapticEvents]).
 *
 * Reuses the `RadialGradientShader`-in-`drawBehind` primitive
 * from [com.voxmachinaaudio.player.ui.components.AuramiteHalo] (`AuramiteHalo.kt:61`)
 * — adapted from a CONTINUOUS `infiniteRepeatable` ambient breath to an
 * EVENT-TRIGGERED transient: one [Animatable] per pulse, attack to peak then
 * decay to zero, positioned at the gesture point rather than the composable's
 * own bounding-box center, self-removing on completion instead of looping.
 *
 * **Register defense** (no oversized circular radiance/blooms): both weights are deliberately
 * small (16dp/26dp draw radius, well under the halo's own art-frame-scale
 * dimensions) and low-peak-alpha (0.30/0.50) — a brief, tight, data-style
 * flash at the touch point, not a bloom. Ship subtle; these are tunable FEEL constants.
 *
 * This file's PURE half ([studioGlowWeightForEvents]) is Compose/Android-free
 * and directly JVM-testable ([StudioGlowTest]) — same extraction discipline
 * as [StudioHapticCrossings.kt]'s pure half. The Compose-rendering half below
 * ([StudioGlowController], [Modifier.studioGlowOverlay]) is carried on-device
 * (no JVM Compose harness — [StudioPaintGesture.kt]'s own KDoc precedent).
 */


/** Draw radius (dp) for a [StudioGlowWeight.LIGHT] pulse (per-dB detent). */
internal const val STUDIO_GLOW_LIGHT_RADIUS_DP = 16f

/** Draw radius (dp) for a [StudioGlowWeight.HEAVY] pulse (center/rail detent) — larger, still restrained. */
internal const val STUDIO_GLOW_HEAVY_RADIUS_DP = 26f

/** Peak alpha (0f-1f) for a [StudioGlowWeight.LIGHT] pulse — deliberately faint, per the register defense. */
internal const val STUDIO_GLOW_LIGHT_PEAK_ALPHA = 0.30f

/** Peak alpha (0f-1f) for a [StudioGlowWeight.HEAVY] pulse — brighter than LIGHT, still not a bloom. */
internal const val STUDIO_GLOW_HEAVY_PEAK_ALPHA = 0.50f

/** Attack duration (ms) — quick rise to peak, mirrors a struck-not-lit feel. */
internal const val STUDIO_GLOW_ATTACK_MS = 40

/** Decay duration (ms) — quick fall to zero; attack+decay totals ~200ms (150-250ms band). */
internal const val STUDIO_GLOW_DECAY_MS = 160

/**
 * Maximum number of glow pulses that may be visible (animating) at once —
 * [StudioGlowController.fire] evicts the OLDEST active pulse once this cap is
 * reached.
 *
 * [Modifier.studioPaintGesture] fires a glow pulse on EVERY drag sample (not only on a detent
 * crossing — see that Modifier's `onGlowPulse` call site), so this cap bounds the TRAIL LENGTH:
 * how many of the most-recent per-sample positions glow at once, i.e. how far back the continuous
 * trail reaches behind the finger. At ~120Hz sampling and the ~200ms attack+decay pulse life
 * above, roughly 24 samples occur within one pulse's lifetime, so a cap anywhere near that traces
 * the finger's last ~120-200ms of travel as an unbroken, overlapping flow rather than isolated
 * dots at ~1dB detent spacing (a cap as low as 3 is far too low for per-sample firing — most of a
 * pulse's own life elapses before the next one could even join it onscreen). Tunable FEEL
 * constant: raise for a longer trail, lower for a shorter/tighter one; the register defense
 * against excessive size/brightness is owned by the per-weight radius/alpha constants above,
 * not this cap.
 */
internal const val STUDIO_GLOW_MAX_CONCURRENT_PULSES = 14


/** Which visual weight a glow pulse fires at — mirrors [StudioDetentClass]'s LIGHT/HEAVY split (COMB has no glow analog). */
internal enum class StudioGlowWeight {
    /** Per-dB step crossing — the frequent, faint pulse. */
    LIGHT,

    /** Center (0 dB) or rail crossing — the weighted, slightly stronger pulse. */
    HEAVY,
}

/**
 * Classify one drag-callback sample's [StudioHapticEvents] into the glow
 * pulse it should fire, if any — the SAME crossing data
 * [StudioPaintHapticsDriver.onSample] already produces for the haptic engine
 * (co-choreography: feel and sight react to the identical crossings).
 *
 * Returns `null` when [events] carries no detent crossings this sample (no
 * pulse fires — most samples, since detents are per-integer-dB, not
 * per-frame). [events.combIndices][StudioHapticEvents.combIndices] has no
 * glow analog (the swept-comb tier is dormant per [STUDIO_HAPTIC_COMB_ENABLED])
 * and is ignored here.
 *
 * **Judgment call:** when a single fast sample crosses MULTIPLE detents at
 * once (a fast flick spanning several dB in one drag callback —
 * [detentCrossings] can return more than one crossing per sample), this
 * returns ONE weight for the whole sample (HEAVY if ANY crossing in the
 * batch is a center/rail crossing, else LIGHT) rather than one pulse per
 * crossing — mirrors firing exactly one glow flash per rendered frame's
 * touch point, avoiding a burst of overlapping pulses at the same on-screen
 * position that a multi-crossing sample would otherwise produce. The haptic
 * engine itself DOES fire one tick per crossing in that case
 * ([Modifier.studioPaintGesture]'s `events.detents.forEach`) — the visual
 * and haptic channels are not perfectly 1:1 under a fast flick, only under
 * the common one-crossing-per-sample case.
 */
internal fun studioGlowWeightForEvents(events: StudioHapticEvents): StudioGlowWeight? {
    if (events.detents.isEmpty()) return null
    val heavy = events.detents.any { it.isCenter || it.isRail }
    return if (heavy) StudioGlowWeight.HEAVY else StudioGlowWeight.LIGHT
}

/**
 * The full glow-decision gate for one drag-callback sample — composes
 * [studioGlowWeightForEvents] with the reduce-motion suppression contract
 * (binding: "reduce-motion ON → NO glow, fully suppressed").
 * [Modifier.studioPaintGesture] calls this (rather than
 * [studioGlowWeightForEvents] directly) so the suppression gate is a single,
 * directly-testable pure function rather than an inline boolean check spread
 * across the gesture Modifier's own body.
 *
 * @param glowAllowed The caller's reduce-motion-derived permission —
 *   [TuningStudioShell] passes `!reduceMotion` (see [Modifier.studioPaintGesture]'s
 *   `glowEnabled` param KDoc for why this is independent of the haptics
 *   consent toggle). `false` unconditionally suppresses — [events] is never
 *   even inspected — mirroring [shouldDispatchStudioHaptic]'s own
 *   "gate first, before touching anything else" contract for the haptic
 *   engine's per-user consent toggle.
 */
internal fun studioGlowPulseForSample(events: StudioHapticEvents, glowAllowed: Boolean): StudioGlowWeight? {
    if (!glowAllowed) return null
    return studioGlowWeightForEvents(events)
}


/** One currently-animating glow pulse — position, weight, and its own [Animatable] driving attack/decay. */
internal data class ActiveGlowPulse(
    val id: Long,
    val xPx: Float,
    val yPx: Float,
    val weight: StudioGlowWeight,
    val progress: Animatable<Float, AnimationVector1D>,
)

/**
 * Owns the Tuning Studio canvas's live set of [ActiveGlowPulse]s for one
 * session — `remember`ed once at [rememberStudioGlowController], mirroring
 * [StudioHaptics]' own session-lifetime acquisition shape (not per-stroke:
 * a controller outlives any single stroke, unlike [StudioPaintHapticsDriver]).
 *
 * [fire] is a plain, non-suspending call (mirrors [StudioHaptics.fire]'s own
 * "fire-and-forget from a drag callback" contract) — it appends one
 * [ActiveGlowPulse] and launches its attack→decay→self-remove animation on
 * [scope] (a session-lifetime `rememberCoroutineScope`, cancelled when the
 * Studio leaves composition — no leaked animator).
 */
@Stable
internal class StudioGlowController internal constructor(private val scope: CoroutineScope) {
    private val _activePulses: SnapshotStateList<ActiveGlowPulse> = mutableStateListOf()

    /** Read-only view for the draw layer ([Modifier.studioGlowOverlay]). */
    val activePulses: List<ActiveGlowPulse> get() = _activePulses

    private var nextId = 0L

    /**
     * Fire one glow pulse at ([xPx], [yPx]) with the given [weight] — see class
     * KDoc. Bounds the concurrently-animating set to
     * [STUDIO_GLOW_MAX_CONCURRENT_PULSES], evicting the oldest pulse first.
     */
    fun fire(weight: StudioGlowWeight, xPx: Float, yPx: Float) {
        val id = nextId++
        val progress = Animatable(0f)
        val pulse = ActiveGlowPulse(id = id, xPx = xPx, yPx = yPx, weight = weight, progress = progress)
        // Trail-length bound (see
        // STUDIO_GLOW_MAX_CONCURRENT_PULSES KDoc): evict the oldest pulse(s)
        // once the cap is reached, so the continuous per-sample-fired trail
        // stays bounded to its most-recent span rather than growing forever
        // across a long stroke. The evicted pulse's animator coroutine
        // completes harmlessly (its terminal removeAll-by-id is then a no-op).
        while (_activePulses.size >= STUDIO_GLOW_MAX_CONCURRENT_PULSES) {
            _activePulses.removeAt(0)
        }
        _activePulses += pulse
        // Cost note: fire() runs on every drag
        // sample (~120Hz) rather than only on detent crossings, so this
        // allocates a fresh Animatable per sample (capped to at most
        // STUDIO_GLOW_MAX_CONCURRENT_PULSES live at once by the eviction
        // above). The draw side is a handful of small RadialGradientShader
        // circles inside this glow's own graphics-layer-isolated sibling
        // (studioGlowOverlay KDoc), so this is cheap in practice and the
        // per-frame-invalidation churn this file's rendering design
        // guards against is unaffected — a future optimization (a ring
        // buffer of raw positions instead of one Animatable per sample) is
        // possible if profiling ever shows otherwise, but is NOT needed and is
        // deliberately not attempted here.
        scope.launch {
            progress.animateTo(1f, tween(durationMillis = STUDIO_GLOW_ATTACK_MS, easing = LinearOutSlowInEasing))
            progress.animateTo(0f, tween(durationMillis = STUDIO_GLOW_DECAY_MS, easing = FastOutLinearInEasing))
            _activePulses.removeAll { it.id == id }
        }
    }
}

/** `remember`ed, session-lifetime [StudioGlowController] — see its own KDoc. */
@Composable
internal fun rememberStudioGlowController(): StudioGlowController {
    val scope = rememberCoroutineScope()
    return remember { StudioGlowController(scope) }
}

/**
 * Draws every [StudioGlowController.activePulses] entry on top of this
 * Modifier's existing content, via the SAME `RadialGradientShader`-in-a-draw-
 * scope primitive [com.voxmachinaaudio.player.ui.components.AuramiteHalo]
 * uses (Auramite-tinted center fading to fully transparent at the pulse's own
 * small draw radius) — adapted to draw N independent small circles at their
 * own gesture-point centers instead of one large circle centered on the
 * composable's own bounds.
 *
 * This modifier hangs off its OWN
 * empty sibling `Box`, placed AFTER
 * [com.voxmachinaaudio.player.ui.screens.eq.FrequencyResponseCurve] in
 * [com.voxmachinaaudio.player.ui.screens.studio.TuningStudioShell]'s
 * `StudioPaintCanvas`, rather than wrapping the curve's own content — sibling
 * placement provides the z-order-above-the-curve guarantee, so
 * `drawBehind` (draw-only, no `drawContent()` passthrough needed) is the
 * correct primitive here. This also isolates the glow's per-frame draw
 * invalidation into its own `graphicsLayer` sibling at the call site, so an
 * animating pulse cannot force the ROOT `AndroidComposeView` display
 * list to re-record every frame (see the call site's own comment).
 */
internal fun Modifier.studioGlowOverlay(controller: StudioGlowController): Modifier = this.drawBehind {
    controller.activePulses.forEach { pulse ->
        val envelope = pulse.progress.value
        if (envelope <= 0f) return@forEach
        val radiusPx = when (pulse.weight) {
            StudioGlowWeight.LIGHT -> STUDIO_GLOW_LIGHT_RADIUS_DP
            StudioGlowWeight.HEAVY -> STUDIO_GLOW_HEAVY_RADIUS_DP
        }.dp.toPx()
        val peakAlpha = when (pulse.weight) {
            StudioGlowWeight.LIGHT -> STUDIO_GLOW_LIGHT_PEAK_ALPHA
            StudioGlowWeight.HEAVY -> STUDIO_GLOW_HEAVY_PEAK_ALPHA
        }
        val center = Offset(pulse.xPx, pulse.yPx)
        // The shader's own color stops are FIXED at full peak alpha (envelope-independent),
        // so the shader's identity depends only on (center, radius, peakAlpha),
        // never on the per-frame envelope. The per-frame fade is applied via
        // `drawCircle`'s own `alpha` parameter instead (DrawScope multiplies the
        // whole draw by it) — same visual result (peakAlpha * envelope at the
        // pixel), without churning a fresh color list keyed on the animating envelope
        // (the `Auramite.copy(alpha = ...)` pair and the
        // `RadialGradientShader`/`ShaderBrush` construction) every frame; only the
        // scalar passed to `drawCircle` changes per frame.
        val brush = ShaderBrush(
            RadialGradientShader(
                center = center,
                radius = radiusPx,
                colors = listOf(
                    Auramite.copy(alpha = peakAlpha),
                    Auramite.copy(alpha = 0f),
                ),
                colorStops = listOf(0f, 1f),
            )
        )
        drawCircle(brush = brush, radius = radiusPx, center = center, alpha = envelope)
    }
}
