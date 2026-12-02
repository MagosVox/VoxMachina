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

package com.voxmachinaaudio.player.ui.screens.sanctum

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.EaseInOutCubic
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import kotlin.math.cos
import kotlin.math.sin
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import com.voxmachinaaudio.player.ui.theme.Auramite
import com.voxmachinaaudio.player.ui.theme.MatteBlack
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

/**
 * One welding spark — emitted at the seam during phase 3, governed by gravity
 * and a linear life-decay. Mirrors the cog-friction spark shape used by
 * the cog's `TurningSpark` (TurningKinematics.kt:400),
 * adapted: emission origin is the central seam line rather than a circular
 * cog perimeter, and the inherited velocity model is a side-biased outward
 * burst rather than tangential.
 */
private data class WeldSpark(
    var x: Float,
    var y: Float,
    var vx: Float,
    var vy: Float,
    var life: Float,
    val maxLife: Float,
    val size: Float,
)

/**
 * Veil-Welding ceremonial transition composable.
 *
 * Triggered at tap-10 of the Sanctum unlock rite. Plays exactly once per install
 * lifetime — gated by `sanctum_unlocked` DataStore sentinel (false→true at tap-10).
 *
 * ## Animation sequence (total ~10.15s — deliberate ceremonial pace, one-time)
 *
 * The composable consumes a [capturedFacade] — a snapshot of the Settings screen
 * taken at the instant tap-10 fires. Throughout the ceremony, the facade is
 * rendered full-bleed so the listener sees what looks like a frozen Settings
 * page. Behind the overlay, navigation has already routed to the Sanctum so it
 * is composed and ready to be revealed.
 *
 * 1. **t=0 → t=5000ms**: The facade is intact. A 3.dp Auramite golden line draws
 *    top-to-bottom at screen centre via [Animatable], ease-in-out. A radial
 *    welding-point glow emits at the leading edge. Slow ceremonial pace.
 * 2. **t=5000ms → t=5150ms**: 150ms hold. Line fully drawn, seal broken.
 * 3. **t=5150ms → t=10150ms**: The facade splits along the seam — the left half
 *    translates left, the right half translates right, each half drawn from its
 *    own clipped half-slice of the captured bitmap. Easing is ease-in-cubic
 *    (slow start, accelerating finish — feels logarithmic to the eye).
 *    The golden line fades to alpha 0 over the first
 *    1200ms of this window so it does not linger as a ghost over the widening
 *    Sanctum gap. The Sanctum, already composed behind the overlay, is
 *    revealed in the widening gap.
 * 4. **t=10150ms**: [onComplete] fires. Parent clears the overlay state.
 *
 * ## The visual trick
 * The Settings page was never sliced — what slides is a bitmap snapshot of it,
 * captured the instant the rite completed. The Sanctum was already there,
 * composed behind. The listener sees the wall they were just looking at part
 * to reveal what was beneath. The illusion is structural.
 *
 * Input is fully absorbed while this composable is active.
 *
 * @param capturedFacade Snapshot of the host view at tap-10. Null falls back to
 *   a MatteBlack panel pair so the ceremony still completes without crashing
 *   (e.g. if View.draw failed for any reason).
 *
 * ## Hazard: mid-ceremony physical fold
 * [capturedFacade] is drawn with [ContentScale.None] — pixel-true against the
 * window dimensions at capture time. A physical hinge fold mid-ceremony resizes
 * the window (`requestedOrientation` pins rotation, not hinge geometry — a fold
 * is unpreventable at this layer), and the stale-dimensioned facade halves no
 * longer cover the re-measured window. Without a backing, the pre-composed
 * Sanctum behind the overlay would leak through the uncovered regions,
 * shattering the once-per-install illusion. The root [BoxWithConstraints]
 * carries a [MatteBlack] background painted beneath both facade halves and the
 * weld-line [Canvas], so any facade/window mismatch degrades to letterboxing —
 * the Engine's own canvas reads as deliberate black — rather than an early
 * reveal of the Sanctum. Note this is imperfect-but-black, not a perfect
 * recovery: the weld-line/glow/spark [Canvas] keys off the live `maxWidth`/
 * `maxHeight` of the [BoxWithConstraints] (`centreX`, `canvasWidth`,
 * `canvasHeight` at the Canvas draw scope, and `halfWidthPx`/`maxHeightPx`
 * above it), so a resize mid-phase re-centers the seam line and spark field
 * on the new window immediately — while the facade bitmap itself stays the
 * stale size and position. The seam geometry and the facade can visibly
 * disagree for a frame or two during/after a fold; the MatteBlack backing
 * only guarantees the disagreement never exposes the Sanctum early.
 */
@Composable
public fun VeilWelding(
    capturedFacade: ImageBitmap?,
    modifier: Modifier = Modifier,
    onComplete: () -> Unit,
) {
    val density = LocalDensity.current

    val lineProgress = remember { Animatable(0f) }   // 0=top, 1=bottom
    val lineAlpha = remember { Animatable(1f) }      // 1→0 during slide phase
    val slideProgress = remember { Animatable(0f) }  // 0=joined, 1=fully parted

    val strokeWidthPx = with(density) { 3.dp.toPx() }
    val glowRadiusPx = with(density) { 8.dp.toPx() }

    // Consume ALL touch input — host screen must not receive events.
    val inputConsumeModifier = Modifier.pointerInput(Unit) {
        awaitPointerEventScope {
            while (true) {
                awaitPointerEvent()
            }
        }
    }

    // Ease-in cubic (slow start, accelerating) for the split — feels logarithmic
    // to the eye even though it is mathematically t³. CubicBezierEasing(0.55, 0.055, 0.675, 0.19)
    // is the standard "easeInCubic" curve from cubic-bezier.com / Penner easings.
    val easeInCubic = remember {
        CubicBezierEasing(0.55f, 0.055f, 0.675f, 0.19f)
    }

    LaunchedEffect(Unit) {
        // Phase 1: draw line top-to-bottom, 5000ms ease-in-out. Deliberate,
        // ceremonial pace (plays once per install).
        lineProgress.animateTo(
            targetValue = 1f,
            animationSpec = tween(durationMillis = 5000, easing = EaseInOutCubic),
        )
        // Phase 2: 150ms hold — "moments after the weld completes."
        kotlinx.coroutines.delay(150L)
        // Phase 3: slide halves apart (5000ms, ease-in-cubic: slow → fast) +
        // fade line (1200ms front-loaded so the line is gone well before the
        // halves are fully parted — otherwise the fading line lingers as a
        // pale ghost over the widening Sanctum gap).
        coroutineScope {
            launch {
                slideProgress.animateTo(
                    targetValue = 1f,
                    animationSpec = tween(durationMillis = 5000, easing = easeInCubic),
                )
            }
            launch {
                lineAlpha.animateTo(
                    targetValue = 0f,
                    animationSpec = tween(durationMillis = 1200, easing = EaseInOutCubic),
                )
            }
        }
        // Phase 4: notify parent — slide complete, Sanctum visible behind.
        onComplete()
    }

    // Mirrors the cog-friction model from TurningKinematics.kt:400-464 and NowPlayingScreen.kt:6246-6264 —
    // mutable list + frame counter pattern, gravity + life-decay physics,
    // double-circle render (inner solid + outer glow). Color is Auramite to
    // match the weld line (the sparks read as molten metal ejected from the
    // parting seal). The list is plain MutableList (not a SnapshotStateList);
    // sparkFrame is the recomposition trigger so per-frame mutation is cheap.
    val sparks = remember { mutableListOf<WeldSpark>() }
    val sparkFrame = remember { mutableLongStateOf(0L) }

    BoxWithConstraints(
        modifier = modifier
            .fillMaxSize()
            .background(MatteBlack)
            .then(inputConsumeModifier),
    ) {
        val halfWidthDp = maxWidth / 2
        val halfWidthPx = with(density) { halfWidthDp.toPx() }
        val maxHeightPx = with(density) { maxHeight.toPx() }
        val slideOffsetPx = slideProgress.value * halfWidthPx

        // Runs for the lifetime of the composable. Emits sparks at the seam
        // whenever the slide phase is active (slideProgress in (0, 0.96]) —
        // before that the seal is intact, after that the halves are nearly
        // offscreen and the gap has no further "molten metal" to throw.
        // Physics integrates always so any in-flight sparks finish their arc.
        LaunchedEffect(Unit) {
            val dt = 0.016f
            val gravity = 700f
            val emitWindowMax = 0.96f
            while (true) {
                kotlinx.coroutines.delay(16L)

                // Emit
                if (slideProgress.value in 0.0001f..emitWindowMax) {
                    // Rate ramps up with slide progress — slow at first, then
                    // a denser shower as the halves accelerate apart.
                    val emitChance = 0.45f + slideProgress.value * 0.35f
                    if (Math.random() < emitChance) {
                        val count = 1 + (Math.random() * 3).toInt() // 1..3
                        val currentSlideOffset = slideProgress.value * halfWidthPx
                        repeat(count) {
                            val ySeam = Math.random().toFloat() * maxHeightPx
                            val side = if (Math.random() < 0.5) -1f else 1f
                            val baseSpeed = 90f + Math.random().toFloat() * 220f
                            // Angle spread ±0.45 rad off the horizontal axis;
                            // sin(spread) provides the vertical component, with
                            // a small upward bias so sparks arc rather than
                            // strictly fly sideways before gravity pulls them.
                            val spread = (Math.random().toFloat() - 0.5f) * 0.9f
                            val vx = side * baseSpeed * cos(spread)
                            val vy = baseSpeed * sin(spread) - 55f
                            val maxLife = 0.4f + Math.random().toFloat() * 0.5f
                            val sparkSize = 1.6f + Math.random().toFloat() * 2.4f
                            // Emit origin tracks the moving inner edge of the
                            // facade half this spark belongs to: left side
                            // emits at (centreX − slideOffset), right side at
                            // (centreX + slideOffset). Without this offset the
                            // sparks float at the seam centre while the halves
                            // slide away from them.
                            val emitX = halfWidthPx + side * currentSlideOffset
                            sparks.add(
                                WeldSpark(
                                    x = emitX,
                                    y = ySeam,
                                    vx = vx,
                                    vy = vy,
                                    life = 1f,
                                    maxLife = maxLife,
                                    size = sparkSize,
                                ),
                            )
                        }
                    }
                }

                // Physics
                if (sparks.isNotEmpty()) {
                    val iter = sparks.iterator()
                    while (iter.hasNext()) {
                        val s = iter.next()
                        s.vy += gravity * dt
                        s.x += s.vx * dt
                        s.y += s.vy * dt
                        s.life -= dt / s.maxLife
                        if (s.life <= 0f) iter.remove()
                    }
                    sparkFrame.longValue++
                }
            }
        }

        // A half-width container clipped to its bounds, anchored at the start.
        // The bitmap (full-screen size) is drawn at TopStart with ContentScale.None,
        // so its left half occupies the container and its right half is clipped
        // out. The container offsets left by slideOffsetPx during phase 3.
        Box(
            modifier = Modifier
                .width(halfWidthDp)
                .fillMaxHeight()
                .align(Alignment.CenterStart)
                .offset { IntOffset(x = -slideOffsetPx.toInt(), y = 0) }
                .clipToBounds(),
        ) {
            if (capturedFacade != null) {
                Image(
                    bitmap = capturedFacade,
                    contentDescription = null,
                    contentScale = ContentScale.None,
                    alignment = Alignment.TopStart,
                    modifier = Modifier.fillMaxSize(),
                )
            } else {
                // Fallback — MatteBlack panel so the ceremony still parts cleanly.
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .clipToBounds(),
                ) {}
            }
        }

        // Mirror of the left: anchored at the end, bitmap drawn at TopEnd so
        // its right half occupies the container and its left half is clipped.
        Box(
            modifier = Modifier
                .width(halfWidthDp)
                .fillMaxHeight()
                .align(Alignment.CenterEnd)
                .offset { IntOffset(x = slideOffsetPx.toInt(), y = 0) }
                .clipToBounds(),
        ) {
            if (capturedFacade != null) {
                Image(
                    bitmap = capturedFacade,
                    contentDescription = null,
                    contentScale = ContentScale.None,
                    alignment = Alignment.TopEnd,
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }

        // Rendered LAST so it sits above both facade halves. As the halves part,
        // the line fades — by the time the gap is wide, the line has dissolved.
        Canvas(modifier = Modifier.fillMaxSize()) {
            val canvasWidth = size.width
            val canvasHeight = size.height
            val centreX = canvasWidth / 2f
            val currentLineY = canvasHeight * lineProgress.value
            val currentAlpha = lineAlpha.value

            if (currentAlpha > 0f && currentLineY > 0f) {
                drawLine(
                    brush = Brush.verticalGradient(
                        colors = listOf(
                            Color.Transparent,
                            Auramite.copy(alpha = currentAlpha * 0.6f),
                            Auramite.copy(alpha = currentAlpha),
                            Auramite.copy(alpha = currentAlpha),
                        ),
                        startY = 0f,
                        endY = currentLineY.coerceAtLeast(1f),
                    ),
                    start = Offset(centreX, 0f),
                    end = Offset(centreX, currentLineY),
                    strokeWidth = strokeWidthPx,
                    cap = StrokeCap.Round,
                )

                if (lineProgress.value < 1f) {
                    drawCircle(
                        brush = Brush.radialGradient(
                            colors = listOf(
                                Auramite.copy(alpha = currentAlpha),
                                Auramite.copy(alpha = currentAlpha * 0.5f),
                                Color.Transparent,
                            ),
                            center = Offset(centreX, currentLineY),
                            radius = glowRadiusPx,
                        ),
                        radius = glowRadiusPx,
                        center = Offset(centreX, currentLineY),
                    )
                }
            }

            // ── Sparks (above weld line so molten ejecta read through) ────────
            // sparkFrame read INSIDE the draw scope forces direct draw
            // invalidation each tick (bypasses composition), per the cog-spark
            // pattern. Same double-circle render as NowPlayingScreen sparks:
            // inner solid at full life-alpha, outer glow at 30% — life² gives
            // a slight pop-then-fade curve.
            @Suppress("UNUSED_VARIABLE") val frame = sparkFrame.longValue
            for (s in sparks) {
                val alpha = (s.life * s.life).coerceIn(0f, 1f)
                if (alpha < 0.01f) continue
                drawCircle(
                    color = Auramite.copy(alpha = alpha),
                    radius = s.size,
                    center = Offset(s.x, s.y),
                )
                drawCircle(
                    color = Auramite.copy(alpha = alpha * 0.3f),
                    radius = s.size * 3f,
                    center = Offset(s.x, s.y),
                )
            }
        }
    }
}
