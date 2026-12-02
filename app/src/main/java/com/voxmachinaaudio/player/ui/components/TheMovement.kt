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

package com.voxmachinaaudio.player.ui.components

import androidx.compose.animation.core.withInfiniteAnimationFrameNanos
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.voxmachinaaudio.player.ui.theme.DimWhite
import com.voxmachinaaudio.player.ui.theme.WarmWhiteAccent
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions
import com.voxmachinaaudio.player.ui.util.rememberReduceMotion
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin


/** Driver gear: degrees-per-second at full velocity (full rotation ~24s). */
private const val DRIVER_DEG_PER_SEC = 15f

/** Velocity acceleration/deceleration rate (0→1 in ~0.5s). */
private const val ACCEL_RATE_PER_SEC = 2f

// Tooth counts — choose visibly distinct values so the kinematic speed difference is obvious.
private const val DRIVER_TEETH = 12
private const val SAT_L_TEETH  =  8   // faster satellite
private const val SAT_R_TEETH  = 18   // slower satellite


/**
 * Builds a gear [Path] centred at the origin with [toothCount] symmetric teeth,
 * using the same cog-profile as the Now-Playing cog (NowPlayingScreen.kt ~6199-6217).
 *
 * Per tooth, with `arc = 2π / toothCount`:
 * - Valley in:  `angle − arc·0.35`         at [innerR]
 * - Crest left: `angle − arc·0.35·0.6`     at [outerR]
 * - Crest right:`angle + arc·0.35·0.6`     at [outerR]
 * - Valley out: `angle + arc·0.35`         at [innerR]
 *
 * This is shallower and cleaner than a naïve rectangular tooth — matches the
 * canonical cog used throughout the Engine's visual language.
 *
 * [outerR] = crest (tip) radius; [innerR] = valley (root) radius.
 */
private fun buildGearPath(toothCount: Int, outerR: Float, innerR: Float): Path {
    val path = Path()
    val arc = (2.0 * PI / toothCount).toFloat()
    val halfTooth = arc * 0.35f          // half tooth angular width at root
    var first = true
    for (i in 0 until toothCount) {
        val angle = i * arc
        // Four corner angles per tooth — identical profile to NowPlayingScreen cog.
        val r0a = angle - halfTooth          // valley leading
        val t0a = angle - halfTooth * 0.6f  // crest leading
        val t0b = angle + halfTooth * 0.6f  // crest trailing
        val r0b = angle + halfTooth          // valley trailing
        // Valley in
        val x0 = cos(r0a.toDouble()).toFloat() * innerR
        val y0 = sin(r0a.toDouble()).toFloat() * innerR
        // Crest left
        val x1 = cos(t0a.toDouble()).toFloat() * outerR
        val y1 = sin(t0a.toDouble()).toFloat() * outerR
        // Crest right
        val x2 = cos(t0b.toDouble()).toFloat() * outerR
        val y2 = sin(t0b.toDouble()).toFloat() * outerR
        // Valley out
        val x3 = cos(r0b.toDouble()).toFloat() * innerR
        val y3 = sin(r0b.toDouble()).toFloat() * innerR

        if (first) { path.moveTo(x0, y0); first = false } else path.lineTo(x0, y0)
        path.lineTo(x1, y1)
        path.lineTo(x2, y2)
        path.lineTo(x3, y3)
    }
    path.close()
    return path
}


/**
 * The Movement — a thin self-owned transport control surface for the Artificer's Annex.
 *
 * **Contract: zero edits to `NowPlayingScreen.kt`.** This component is entirely
 * self-contained and dispatches to the shared player through the [onPlayPause]
 * callback threaded in by `MainActivity`'s Annex composable block (which shares
 * the same `PlaybackViewModel` instance used by `NowPlayingScreen`).
 *
 * **Three-gear train:** a central driver flanked by left (faster) and right (slower)
 * kinematic satellites. Tooth profile matches the Now-Playing cog exactly
 * (`NowPlayingScreen.kt` ~6199–6217): per tooth, valley at `arc·0.35`, crest at
 * `arc·0.35·0.6`. Constant tooth depth (`toothDepthPx`) is shared across all three
 * gears so that tooth crests physically seat into valleys at every mesh contact —
 * real gear behaviour.
 *
 * **Pitch model for meshing:**
 * - `driverPitchR = driverOuterR − toothDepthPx` where `toothDepthPx = driverOuterR * 0.06f`.
 *   This gives `innerR = driverOuterR * 0.88f`, matching the Now-Playing cog ratio.
 * - Each satellite's pitch radius scales by `satTeeth / driverTeeth` (equal circular
 *   pitch). `satOuterR = satPitchR + toothDepthPx`, `satInnerR = satPitchR − toothDepthPx`.
 * - `meshDist = driverPitchR + satPitchR` (centre-to-centre).
 *
 * **Mounting-phase offsets** (static, applied once at construction time via a phase
 * added to each satellite's draw rotation) ensure a tooth gap on each satellite aligns
 * to the driver crest at the contact line at driverAngle = 0:
 * - Right satellite (contact at angle π on the sat): `phaseR = 180° + arc_R/2` (deg).
 * - Left satellite (contact at angle 0 on the sat): `phaseL = arc_L/2` (deg).
 * These are stable per-frame — counter-rotation from [satelliteAngleDeg] preserves
 * the interlock across all subsequent angles.
 *
 * The driver's angle is advanced by a single vsync frame loop
 * (`withInfiniteAnimationFrameNanos`, the `CantorDissolution` idiom).
 * Satellites derive their angles from the driver by the inverse-tooth-count rule:
 * `satelliteAngle = -driverAngle × (driverTeeth / satelliteTeeth)`.
 *
 * Frame loop is:
 * - Suspended (not launched) when [rememberReduceMotion] is true — train renders
 *   statically at angle 0.
 * - The loop runs while the Annex is in the composition tree. When velocity reaches
 *   zero the train is visually no-op (zero angle delta per frame); the vsync
 *   subscription remains active while composed. The loop is cancelled when the
 *   Annex leaves the tree. The outer `LaunchedEffect` has `reduceMotion` as its
 *   only key, so it is only restarted on reduce-motion changes.
 *
 * **Driver = the player cog.** The central driver renders the Now-Playing cog exactly
 * (warm tooth-ring + black bore at `innerR · 0.92`) with an upright play/pause button
 * glyph in the bore — a triangle when paused, two bars when playing — so the listener
 * reads the train as a tappable transport control. The whole Box dispatches [onPlayPause].
 *
 * **Seek:** the full ElegantSlider seek is on NowPlayingScreen; no seek gesture is wired here.
 *
 * @param isPlaying   True when the engine session is active and not paused.
 * @param positionMs  Playback position in ms (from PlaybackViewModel.positionMs).
 * @param durationMs  Track duration in ms (from PlaybackViewModel.durationMs); 0 = unknown.
 * @param onPlayPause Dispatches `PlaybackViewModel.togglePlayPause()` from the caller.
 * @param modifier    Applied to the outer [Column].
 */
@Composable
fun TheMovement(
    isPlaying: Boolean,
    positionMs: Long,
    durationMs: Long,
    onPlayPause: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val voxDims = LocalVoxDimensions.current
    val reduceMotion = rememberReduceMotion()
    val density = LocalDensity.current

    // ── Gear geometry — pitch model; constant tooth depth across all gears ──────
    // Driver visual diameter = cogOrnamentSize (shared dim with NowPlaying cog size).
    val driverVisualDp: Dp = voxDims.cogOrnamentSize
    val driverOuterR = with(density) { (driverVisualDp / 2f).toPx() }

    // Tooth depth: same px for all three gears → crests seat into valleys at mesh.
    // 0.06 * outerR per side gives innerR = outerR * 0.88f — matches NowPlaying cog.
    val toothDepthPx = driverOuterR * 0.06f
    val driverPitchR = driverOuterR - toothDepthPx   // = driverOuterR * 0.94f
    val driverInnerR = driverPitchR - toothDepthPx   // = driverOuterR * 0.88f

    // Satellite pitch radii: proportional to tooth count (equal circular pitch).
    val satLPitchR = driverPitchR * (SAT_L_TEETH.toFloat() / DRIVER_TEETH)
    val satLOuterR = satLPitchR + toothDepthPx
    val satLInnerR = satLPitchR - toothDepthPx

    val satRPitchR = driverPitchR * (SAT_R_TEETH.toFloat() / DRIVER_TEETH)
    val satROuterR = satRPitchR + toothDepthPx
    val satRInnerR = satRPitchR - toothDepthPx

    // Centre-to-centre mesh distances (sum of pitch radii — teeth seat correctly).
    val meshDistL = driverPitchR + satLPitchR
    val meshDistR = driverPitchR + satRPitchR

    // ── Mounting-phase offsets — ensure gap-on-crest interlock at contact line ──
    // At driverAngle = 0: driver tooth 0 crest is at angle 0 (→ right sat contact)
    // and at angle π (→ left sat contact). We add a static phase so each satellite
    // presents a gap (not a crest) at its contact angle.
    //
    // Right satellite: contact is at angle π on the satellite (it faces the driver
    // from the right, so its leftward point is the contact). Driver crest at angle 0
    // → satellite needs a gap at angle π on the satellite → phase = π + arc_R/2.
    val arcRRad = (2.0 * PI / SAT_R_TEETH).toFloat()
    val phaseRDeg = Math.toDegrees((PI + arcRRad / 2.0)).toFloat()

    // Left satellite: contact is at angle 0 on the satellite (it faces the driver
    // from the left, its rightward point is the contact). Driver crest at angle π
    // → satellite needs a gap at angle 0 on the satellite → phase = 0 + arc_L/2.
    val arcLRad = (2.0 * PI / SAT_L_TEETH).toFloat()
    val phaseLDeg = Math.toDegrees((arcLRad / 2.0)).toFloat()

    // Canvas size: driver centred; satellites offset to its left and right.
    val canvasPad = with(density) { voxDims.spacerSm.toPx() }
    val canvasWidthPx = (satLOuterR * 2f) + meshDistL + (driverOuterR * 2f) + meshDistR +
        (satROuterR * 2f) + canvasPad * 2f
    val canvasHeightPx = (maxOf(driverOuterR, satLOuterR, satROuterR) * 2f) +
        with(density) { voxDims.spacerXs.toPx() } * 2f
    val canvasWidthDp  = with(density) { canvasWidthPx.toDp() }
    val canvasHeightDp = with(density) { canvasHeightPx.toDp() }

    // Gear paths — stable; rebuilt only when density changes.
    val driverPath = remember(driverOuterR) { buildGearPath(DRIVER_TEETH, driverOuterR, driverInnerR) }
    val satLPath   = remember(satLOuterR)   { buildGearPath(SAT_L_TEETH,  satLOuterR,   satLInnerR)   }
    val satRPath   = remember(satROuterR)   { buildGearPath(SAT_R_TEETH,  satROuterR,   satRInnerR)   }

    val driverAngle  = remember { mutableFloatStateOf(0f) }
    val gearVelocity = remember { mutableFloatStateOf(if (isPlaying) 1f else 0f) }
    val currentIsPlaying by rememberUpdatedState(isPlaying)

    // Own vsync frame loop — self-contained, never touches NowPlayingScreen.
    // Key = reduceMotion only: the loop runs continuously while the Annex is composed
    // and the Composable is in the tree; it naturally "suspends" visually when velocity
    // reaches 0. The loop shares no state with the NowPlaying cog loop.
    LaunchedEffect(reduceMotion) {
        if (reduceMotion) return@LaunchedEffect
        var lastNanos = 0L
        while (true) {
            withInfiniteAnimationFrameNanos { nanos ->
                if (lastNanos != 0L) {
                    val dt = (nanos - lastNanos) / 1_000_000_000f
                    gearVelocity.floatValue = stepGearVelocity(
                        current = gearVelocity.floatValue,
                        isPlaying = currentIsPlaying,
                        dtSec = dt,
                        accelPerSec = ACCEL_RATE_PER_SEC,
                    )
                    val eased = gearVelocity.floatValue * gearVelocity.floatValue
                    driverAngle.floatValue =
                        (driverAngle.floatValue + dt * DRIVER_DEG_PER_SEC * eased) % 360f
                }
                lastNanos = nanos
            }
        }
    }

    val gearFill   = WarmWhiteAccent.copy(alpha = 0.85f)
    val satFill    = DimWhite.copy(alpha = 0.45f)
    val boreColor  = Color.Black.copy(alpha = 0.70f)

    Column(
        modifier = modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Spacer(modifier = Modifier.height(voxDims.spacerSm))

        // Gear train: Canvas (draw) + transparent clickable overlay (tap).
        // Canvas does not consume pointer events — the Box overlay captures the tap
        // and dispatches onPlayPause. The driver is visually centred; the tap target
        // is the entire Box (conservative: if the driver is large enough the full Box
        // approach means the whole train area triggers play/pause — acceptable for a
        // bench surface).
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier
                .size(canvasWidthDp, canvasHeightDp)
                .clickable(onClick = onPlayPause)
                .minimumInteractiveComponentSize()
                .semantics { role = Role.Button },
        ) {
            val dAngle = if (reduceMotion) 0f else driverAngle.floatValue
            val satLAngleBase = satelliteAngleDeg(dAngle, DRIVER_TEETH, SAT_L_TEETH)
            val satRAngleBase = satelliteAngleDeg(dAngle, DRIVER_TEETH, SAT_R_TEETH)

            // Apply mounting-phase offsets so tooth gaps seat into driver crests at contact.
            val satLDraw = satLAngleBase + phaseLDeg
            val satRDraw = satRAngleBase + phaseRDeg

            // Snapshot isPlaying for the Canvas draw pass — the Canvas lambda executes
            // during the draw phase, not recomposition, so capturing via a local val
            // here ensures the value is stable for the whole draw pass.
            val drawIsPlaying = isPlaying

            Canvas(modifier = Modifier.size(canvasWidthDp, canvasHeightDp)) {
                val cx = size.width / 2f
                val cy = size.height / 2f

                // Driver centred at (cx, cy).
                val driverCx = cx
                val driverCy = cy

                // Left satellite: meshed to driver's left.
                val satLCx = driverCx - meshDistL
                val satLCy = cy

                // Right satellite: meshed to driver's right.
                val satRCx = driverCx + meshDistR
                val satRCy = cy

                withTransform({ translate(satLCx, satLCy) }) {
                    rotate(satLDraw, Offset.Zero) {
                        drawPath(satLPath, satFill)
                    }
                    drawCircle(boreColor, satLInnerR * 0.38f, Offset.Zero)
                }

                // ── Driver — matches the Now-Playing cog: warm tooth-ring + black bore ──
                withTransform({ translate(driverCx, driverCy) }) {
                    rotate(dAngle, Offset.Zero) {
                        drawPath(driverPath, gearFill)
                        // Black bore — identical to the player cog (innerR * 0.92).
                        drawCircle(Color.Black, driverInnerR * 0.92f, Offset.Zero)
                    }
                    // Play / pause button glyph in the bore — drawn OUTSIDE the rotation so it
                    // stays upright and reads as a tappable transport control.
                    val glyph = driverInnerR * 0.45f
                    val glyphColor = WarmWhiteAccent.copy(alpha = 0.92f)
                    if (drawIsPlaying) {
                        // Pause — two vertical bars.
                        val barW = glyph * 0.34f
                        val barH = glyph * 1.1f
                        val gap = glyph * 0.40f
                        drawRect(glyphColor, Offset(-gap / 2f - barW, -barH / 2f), Size(barW, barH))
                        drawRect(glyphColor, Offset(gap / 2f, -barH / 2f), Size(barW, barH))
                    } else {
                        // Play — right-pointing triangle (nudged right for optical centring).
                        val nudge = glyph * 0.12f
                        val tri = Path().apply {
                            moveTo(-glyph * 0.5f + nudge, -glyph)
                            lineTo(-glyph * 0.5f + nudge, glyph)
                            lineTo(glyph * 0.92f + nudge, 0f)
                            close()
                        }
                        drawPath(tri, glyphColor)
                    }
                }

                withTransform({ translate(satRCx, satRCy) }) {
                    rotate(satRDraw, Offset.Zero) {
                        drawPath(satRPath, satFill)
                    }
                    drawCircle(boreColor, satRInnerR * 0.38f, Offset.Zero)
                }
            }
        }

        Spacer(modifier = Modifier.height(voxDims.spacerXs))

        // Position readout — sp text, voxDims spacing.
        Row(
            horizontalArrangement = Arrangement.Center,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(
                text = buildString {
                    append(formatMovementMs(positionMs))
                    append(" / ")
                    append(if (durationMs > 0L) formatMovementMs(durationMs) else "--:--")
                },
                style = MaterialTheme.typography.bodySmall,
                color = DimWhite,
            )
        }

        Spacer(modifier = Modifier.height(voxDims.spacerSm))

    }
}


/** Formats milliseconds as `m:ss` (e.g. 3:07). */
private fun formatMovementMs(ms: Long): String {
    val totalSec = (ms / 1_000L).coerceAtLeast(0L)
    val min = totalSec / 60L
    val sec = totalSec % 60L
    return "%d:%02d".format(min, sec)
}
