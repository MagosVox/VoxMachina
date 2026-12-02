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

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.voxmachinaaudio.player.ui.theme.Auramite
import com.voxmachinaaudio.player.ui.theme.AuramiteDim
import com.voxmachinaaudio.player.ui.theme.GraphiteMetal
import com.voxmachinaaudio.player.ui.theme.MatteBlack
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin

/**
 * Abstract sleeve placeholder for missing album art.
 *
 * Charter:
 * - Obsidian field with satin-lacquer vertical falloff (no busy noise).
 * - Concentric broken arcs in Auramite / AuramiteDim / GraphiteMetal. Each arc is
 *   drawn with a per-arc sweep-gradient brush (canvas rotated per arc so the brush
 *   aligns with the arc's own angular range). The brush bakes in both the alpha
 *   bell-curve taper (0 → peak → 0 across the arc length) and the color luster
 *   (dim gold → bright gold → warm pale gold specular → bright gold → dim gold).
 *   Single core draw + single halo draw per arc. No multi-pass stacking, no seams.
 * - Small dim warm gravitational center — gravitational point only, never a button.
 * - Radial bloom glints at each hero arc's midpoint — simulates lens flare bleeding
 *   off polished metal.
 * - Detailed composition (minDim.toDp() >= [DETAILED_TIER_MIN_DP], i.e. 64dp,
 *   density-independent): horizontal axis hairline across full width, scattered dust
 *   motes, bloom glints. Smaller thumbnails strip these and render two simplified
 *   orbit bands only.
 * - All five orbit bands drift at non-commensurate ratios of [spinPeriodMs]; groups 2
 *   and 4 counter-rotate. Extremely slow, no synchronized spin.
 * - Static-first: spinning=false must look intentional and finished.
 *
 * @param intensity Overall brightness multiplier clamped to [0f, 1f]. Default 1.0f.
 *   Passed to all brush alphas and per-segment alphas. Set below 1.0 to fade the
 *   placeholder (e.g., for a dim background context).
 */
@Composable
fun VinylGroovePlaceholder(
    modifier: Modifier = Modifier,
    spinning: Boolean = false,
    cornerRadius: Float = 8f,
    intensity: Float = 1.00f,
    spinPeriodMs: Int = 10_000,
) {
    val transition = rememberInfiniteTransition(label = "vinylSleeve")

    val driftA by if (spinning) {
        transition.animateFloat(
            initialValue = 0f,
            targetValue = 360f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = (spinPeriodMs * 8).coerceAtLeast(70_000), easing = LinearEasing),
            ),
            label = "driftA",
        )
    } else {
        rememberUpdatedState(0f)
    }
    val driftB by if (spinning) {
        transition.animateFloat(
            initialValue = 0f,
            targetValue = -360f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = (spinPeriodMs * 11).coerceAtLeast(92_000), easing = LinearEasing),
            ),
            label = "driftB",
        )
    } else {
        rememberUpdatedState(0f)
    }
    val driftC by if (spinning) {
        transition.animateFloat(
            initialValue = 0f,
            targetValue = 360f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = (spinPeriodMs * 15).coerceAtLeast(124_000), easing = LinearEasing),
            ),
            label = "driftC",
        )
    } else {
        rememberUpdatedState(0f)
    }
    val driftD by if (spinning) {
        transition.animateFloat(
            initialValue = 0f,
            targetValue = -360f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = (spinPeriodMs * 19).coerceAtLeast(154_000), easing = LinearEasing),
            ),
            label = "driftD",
        )
    } else {
        rememberUpdatedState(0f)
    }
    val driftE by if (spinning) {
        transition.animateFloat(
            initialValue = 0f,
            targetValue = 360f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = (spinPeriodMs * 24).coerceAtLeast(192_000), easing = LinearEasing),
            ),
            label = "driftE",
        )
    } else {
        rememberUpdatedState(0f)
    }
    val breath by if (spinning) {
        transition.animateFloat(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = (spinPeriodMs * 5).coerceAtLeast(48_000), easing = LinearEasing),
                repeatMode = RepeatMode.Reverse,
            ),
            label = "breath",
        )
    } else {
        rememberUpdatedState(0.5f)
    }

    // Clamp to valid alpha-multiplier range. Default 1.00f matches all seven
    // callsites (four library/album/artist/playlist + three NowPlayingScreen).
    @Suppress("NAME_SHADOWING")
    val intensity = intensity.coerceIn(0f, 1f)

    Box(
        modifier = modifier
            .clip(RoundedCornerShape(cornerRadius.dp))
            .background(MatteBlack),
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val cxBase = size.width * 0.5f
            val cyBase = size.height * 0.5f
            val minDim = size.minDimension
            val maxRadius = minDim * 0.492f

            // Detail tier: small thumbnails (≤ ~44dp list rows) can't show fine
            // accents — they collapse into mush — and the full hero composition
            // (5 bands × 2-3 sweep-gradient arcs + bloom glints + 12 dust motes +
            // axis hairlines) is far too costly to draw per row during a scroll
            // fling. Strip them to the cheap two-band tier below the cutoff.
            //
            // Gate on DP, not raw px: a 40dp thumbnail measures 140px at density 3.5x
            // (e.g. LG G8, 1440p/~564ppi) but fewer px at 2.6x, so a px threshold would put the
            // same thumbnail in different tiers on different devices. `toDp()` (DrawScope is a
            // Density) makes the cutoff device-independent: thumbnails stay simple on every screen.
            val detailed = isVinylDetailedTier(minDim.toDp())

            // Satin-lacquer vertical falloff — spec's "faint vertical light falloff"
            // secondary accent. Kept from council, alpha restrained.
            drawRect(
                brush = Brush.verticalGradient(
                    colorStops = arrayOf(
                        0f to Color.Transparent,
                        0.52f to Color(0xFF121212).copy(alpha = 0.018f),
                        1f to Color(0xFF1C1C1C).copy(alpha = 0.045f),
                    ),
                ),
            )

            val offsetA = if (spinning) driftA else 0f
            val offsetB = if (spinning) driftB else 0f
            val offsetC = if (spinning) driftC else 0f
            val offsetD = if (spinning) driftD else 0f
            val offsetE = if (spinning) driftE else 0f

            // Per-arc lustre+taper is built per-segment below. The approach:
            // for each arc, build a sweep-gradient brush whose stops span the
            // arc's own angular range, with both ALPHA (bell curve, 0 → 1 → 0)
            // and COLOR (dim bronze → warm gold → cream specular → warm gold →
            // dim bronze) baked in. The canvas is then rotated so the arc
            // starts at 0°, and the brush is sampled continuously along the
            // arc's length — no discrete passes, no seams, no alpha ripples.
            val gradientCenter = Offset(cxBase, cyBase)

            val bands = if (detailed) ORBIT_BANDS else ORBIT_BANDS_THUMBNAIL

            for (band in bands) {
                val radius = maxRadius * band.radiusFraction
                val driftOffset = when (band.motionGroup) {
                    1 -> offsetA
                    2 -> offsetB
                    3 -> offsetC
                    4 -> offsetD
                    5 -> offsetE
                    else -> 0f
                }
                for (segment in band.segments) {
                    val toneBase: Color
                    val toneMid: Color
                    val tonePeak: Color
                    when (segment.tone) {
                        Tone.WARM -> {
                            // Auramite × 1.20 for the mid/flank, warm pale
                            // gold at the tight peak. Stays fully in the gold
                            // family — no cream, no desaturation.
                            toneBase = Auramite
                            toneMid = Color(0xFFFEC652)
                            tonePeak = Color(0xFFFFE8AE)
                        }
                        Tone.BRONZE -> {
                            // Supporting arcs — taper from dim bronze through
                            // brightened gold, peak at warm pale gold.
                            toneBase = AuramiteDim
                            toneMid = Color(0xFFFEC652)
                            tonePeak = Color(0xFFFFE8AE)
                        }
                        Tone.GRAPHITE -> {
                            toneBase = GraphiteMetal
                            toneMid = GraphiteMetal
                            tonePeak = Color(0xFF9A8F82)
                        }
                    }
                    val toneGain = when (segment.tone) {
                        Tone.WARM -> 1.00f
                        Tone.BRONZE -> 0.92f
                        Tone.GRAPHITE -> 0.55f
                    }
                    val stroke = max(0.9f, minDim * segment.strokeScale)
                    val topLeft = Offset(cxBase - radius, cyBase - radius)
                    val arcSize = Size(radius * 2f, radius * 2f)
                    val start = segment.startDeg + driftOffset
                    val sweep = segment.sweepDeg
                    val perSegmentAlpha = segment.alpha * toneGain * intensity

                    // Build a per-arc sweep-gradient brush. Canvas is rotated
                    // below so the arc starts at 0°; the brush's 0..sweepFrac
                    // range maps to the arc's full length. Continuous alpha
                    // (sin-ish bell curve) + color shift baked into the stops
                    // means Compose interpolates smoothly and no seams exist.
                    val sweepFrac = (sweep / 360f).coerceIn(0.001f, 0.999f)
                    val arcBrush = Brush.sweepGradient(
                        0.00f to toneBase.copy(alpha = 0.06f),
                        sweepFrac * 0.05f to toneBase.copy(alpha = 0.36f),
                        sweepFrac * 0.13f to toneMid.copy(alpha = 0.82f),
                        sweepFrac * 0.24f to toneMid.copy(alpha = 0.98f),
                        sweepFrac * 0.42f to toneMid.copy(alpha = 1.00f),
                        sweepFrac * 0.47f to tonePeak.copy(alpha = 1.00f),
                        sweepFrac * 0.53f to tonePeak.copy(alpha = 1.00f),
                        sweepFrac * 0.58f to toneMid.copy(alpha = 1.00f),
                        sweepFrac * 0.76f to toneMid.copy(alpha = 0.98f),
                        sweepFrac * 0.87f to toneMid.copy(alpha = 0.82f),
                        sweepFrac * 0.95f to toneBase.copy(alpha = 0.36f),
                        sweepFrac to toneBase.copy(alpha = 0.06f),
                        1.00f to toneBase.copy(alpha = 0.06f),
                        center = gradientCenter,
                    )

                    // Rotate the canvas so the arc starts at 0° and the brush
                    // aligns with the arc's own angular range.
                    rotate(degrees = start, pivot = gradientCenter) {
                        // Halo — wider stroke, lower alpha.
                        drawArc(
                            brush = arcBrush,
                            alpha = perSegmentAlpha * 0.30f,
                            startAngle = 0f,
                            sweepAngle = sweep,
                            useCenter = false,
                            topLeft = topLeft,
                            size = arcSize,
                            style = Stroke(width = stroke * 1.9f, cap = StrokeCap.Round),
                        )
                        // Core — full stroke, full per-segment alpha.
                        drawArc(
                            brush = arcBrush,
                            alpha = perSegmentAlpha,
                            startAngle = 0f,
                            sweepAngle = sweep,
                            useCenter = false,
                            topLeft = topLeft,
                            size = arcSize,
                            style = Stroke(width = stroke, cap = StrokeCap.Round),
                        )
                    }

                    // Radial bloom glint at this arc's midpoint — simulates
                    // lens flare bleeding off polished metal. Only hero and
                    // supporting arcs bloom; whispers (perSegmentAlpha < 0.50)
                    // and graphite arcs are skipped to avoid firefly clutter.
                    if (detailed &&
                        segment.tone != Tone.GRAPHITE &&
                        perSegmentAlpha >= 0.50f
                    ) {
                        val midAngle = (start + sweep * 0.5f) * (PI.toFloat() / 180f)
                        val midX = cxBase + radius * cos(midAngle)
                        val midY = cyBase + radius * sin(midAngle)
                        val bloomRadius = minDim * 0.032f
                        drawCircle(
                            brush = Brush.radialGradient(
                                colorStops = arrayOf(
                                    0f to Color(0xFFFFF0CC).copy(alpha = perSegmentAlpha * 0.58f),
                                    0.35f to Color(0xFFFFE8AE).copy(alpha = perSegmentAlpha * 0.28f),
                                    1f to Color.Transparent,
                                ),
                                center = Offset(midX, midY),
                                radius = bloomRadius,
                            ),
                            radius = bloomRadius,
                            center = Offset(midX, midY),
                        )
                    }
                }
            }

            if (detailed) {
                // Horizontal axis hairline — signature compositional element.
                // Bright through the center, fading to near-invisible at the edges.
                val axisY = cyBase
                val axisStrokeWidth = max(0.9f, minDim * 0.0022f)
                drawLine(
                    brush = Brush.horizontalGradient(
                        colorStops = arrayOf(
                            0f to Auramite.copy(alpha = 0.04f * intensity),
                            0.18f to Auramite.copy(alpha = 0.14f * intensity),
                            0.42f to Auramite.copy(alpha = 0.36f * intensity),
                            0.50f to Auramite.copy(alpha = 0.50f * intensity),
                            0.58f to Auramite.copy(alpha = 0.36f * intensity),
                            0.82f to Auramite.copy(alpha = 0.14f * intensity),
                            1f to Auramite.copy(alpha = 0.04f * intensity),
                        ),
                    ),
                    start = Offset(0f, axisY),
                    end = Offset(size.width, axisY),
                    strokeWidth = axisStrokeWidth,
                    cap = StrokeCap.Round,
                )
                // Axis halo — narrow soft wash beneath the core line.
                drawLine(
                    brush = Brush.horizontalGradient(
                        colorStops = arrayOf(
                            0f to Color.Transparent,
                            0.36f to Auramite.copy(alpha = 0.05f * intensity),
                            0.50f to Auramite.copy(alpha = 0.14f * intensity),
                            0.64f to Auramite.copy(alpha = 0.05f * intensity),
                            1f to Color.Transparent,
                        ),
                    ),
                    start = Offset(0f, axisY),
                    end = Offset(size.width, axisY),
                    strokeWidth = axisStrokeWidth * 3.2f,
                    cap = StrokeCap.Round,
                )

                // Dust motes — scattered metallic sparks at fixed positions.
                for (mote in DUST_MOTES) {
                    val mx = size.width * mote.x
                    val my = size.height * mote.y
                    val moteRadius = max(0.7f, minDim * mote.radiusScale)
                    drawCircle(
                        color = Auramite.copy(alpha = mote.alpha * 0.60f * intensity),
                        radius = moteRadius * 2.1f,
                        center = Offset(mx, my),
                    )
                    drawCircle(
                        color = Auramite.copy(alpha = mote.alpha * intensity),
                        radius = moteRadius,
                        center = Offset(mx, my),
                    )
                }
            }

            // Center anchor — tiny bright bead at the gravitational center.
            // In the detailed tier this is where the horizontal axis line
            // crosses the center, making the bead read as the crossing
            // highlight. In the thumbnail tier (no axis line), it remains
            // the static focal point of the orbit system.
            val center = Offset(cxBase, cyBase)
            val breathGain = 0.97f + 0.05f * sin(breath * (2f * PI.toFloat()))
            val innerHaloRadius = minDim * 0.030f
            drawCircle(
                brush = Brush.radialGradient(
                    colorStops = arrayOf(
                        0f to Auramite.copy(alpha = 0.20f * breathGain * intensity),
                        1f to Color.Transparent,
                    ),
                    center = center,
                    radius = innerHaloRadius,
                ),
                radius = innerHaloRadius,
                center = center,
            )
            drawCircle(
                color = Auramite.copy(alpha = 0.98f * breathGain * intensity),
                radius = max(1.1f, minDim * 0.0050f),
                center = center,
            )
        }
    }
}

/**
 * Minimum tile size (smallest dimension, in dp, INCLUSIVE: `>=`) at which the
 * placeholder renders its full detailed composition. Below this, the cheap two-band
 * thumbnail tier is used. Compared against `minDim.toDp()` so the boundary is
 * density-independent — see the call site.
 *
 * Caller map relative to this 64dp cut (verify before changing the value):
 * - Thumbnail tier (below 64dp): SongItem 40dp, GhostSongItem 40dp, AuguryCard 44dp,
 *   CantorObscura 24dp, LibraryScreen Artists 48dp / Albums 56dp, ArtistDetail small
 *   art 56dp, QueueRail at Compact (56dp).
 * - Detailed tier (>= 64dp): all hero art (NowPlaying / Album / Artist / Queue / Playlist,
 *   `fillMaxSize` in large containers) AND QueueRail at Regular (exactly 64dp) and Large
 *   (72dp) — queue thumbnails are deliberately large enough to earn the detail. The
 *   Regular case sits exactly on the inclusive boundary; this is intentional, not a cliff.
 *
 * Note: this is a private Canvas DRAW-tier threshold —
 * it selects a rendering path inside an already-sized surface, it is not a structural
 * layout dimension consumed by any composable — so it is exempt from `VoxDimensions`
 * bucketing and correctly lives as a file-private constant.
 */
private val DETAILED_TIER_MIN_DP = 64.dp

/**
 * Whether a placeholder of the given smallest-dimension [size] renders the full detailed
 * composition (`true`) or the cheap two-band thumbnail tier (`false`). Pure predicate over
 * the density-independent dp size — extracted from the Canvas draw lambda for JVM-unit
 * coverage of the tier boundary. Inclusive at [DETAILED_TIER_MIN_DP].
 */
internal fun isVinylDetailedTier(size: Dp): Boolean = size >= DETAILED_TIER_MIN_DP

private enum class Tone { WARM, BRONZE, GRAPHITE }

private data class ArcSegment(
    val startDeg: Float,
    val sweepDeg: Float,
    val strokeScale: Float,
    val alpha: Float,
    val tone: Tone,
)

private data class OrbitBand(
    val radiusFraction: Float,
    val motionGroup: Int,
    val segments: List<ArcSegment>,
)

private data class DustMote(
    val x: Float,
    val y: Float,
    val radiusScale: Float,
    val alpha: Float,
)

// Full-detail five-band orbit system for hero art and playlist cards.
//
// Composition principles (v2 rebalance vs. reference image):
// - TWO HERO ARCS dominate: outer ~172° sweep (band 0.95), mid ~208° sweep
//   (band 0.64). These carry the "almost a full ring" gesture.
// - Strong brightness hierarchy: hero arcs at 1.0, supporting at ~0.55, whisper
//   fragments at ~0.22-0.32. No flat distribution.
// - Bias toward the upper-left quadrant (start angles clustered 185°-240°),
//   with sparse right-side fragments — matches the reference's weight.
// - Empty zones are intentional. ~10 total segments, down from v1's ~24.
private val ORBIT_BANDS = listOf(
    // Outer band — HERO sweep + single right fragment
    OrbitBand(
        radiusFraction = 0.95f,
        motionGroup = 1,
        segments = listOf(
            ArcSegment(228f, 172f, 0.0054f, 1.00f, Tone.WARM),   // hero: upper-left over the top
            ArcSegment(58f, 22f, 0.0034f, 0.32f, Tone.BRONZE),   // mid-right whisper
        ),
    ),
    // Second band — supporting sweep clustered left
    OrbitBand(
        radiusFraction = 0.80f,
        motionGroup = 2,
        segments = listOf(
            ArcSegment(198f, 64f, 0.0040f, 0.68f, Tone.WARM),    // left upper supporting
            ArcSegment(96f, 18f, 0.0030f, 0.22f, Tone.GRAPHITE), // tiny lower whisper
        ),
    ),
    // Mid band — HERO 2 broken sweep (shorter than v2 to avoid ring-feel)
    OrbitBand(
        radiusFraction = 0.64f,
        motionGroup = 3,
        segments = listOf(
            ArcSegment(202f, 148f, 0.0048f, 0.88f, Tone.WARM),   // hero 2: left-over-top, broken
            ArcSegment(4f, 40f, 0.0032f, 0.44f, Tone.BRONZE),    // right-side companion fragment
            ArcSegment(74f, 18f, 0.0026f, 0.22f, Tone.GRAPHITE), // tiny lower whisper
        ),
    ),
    // Inner band — mid-left segment + tiny upper fragment
    OrbitBand(
        radiusFraction = 0.50f,
        motionGroup = 4,
        segments = listOf(
            ArcSegment(218f, 88f, 0.0030f, 0.52f, Tone.WARM),    // mid-left supporting
            ArcSegment(340f, 22f, 0.0024f, 0.28f, Tone.BRONZE),  // upper-right fragment
        ),
    ),
    // Innermost — tiny warm accents close to center
    OrbitBand(
        radiusFraction = 0.34f,
        motionGroup = 5,
        segments = listOf(
            ArcSegment(232f, 46f, 0.0024f, 0.46f, Tone.WARM),    // small warm accent
            ArcSegment(24f, 14f, 0.0020f, 0.22f, Tone.BRONZE),   // tiny upper-right
        ),
    ),
)

// Thumbnail-tier simplified orbits — two bands with wider cleaner segments.
// Preserves the warm-arc character at 48-56dp where full detail collapses.
private val ORBIT_BANDS_THUMBNAIL = listOf(
    OrbitBand(
        radiusFraction = 0.92f,
        motionGroup = 1,
        segments = listOf(
            ArcSegment(252f, 96f, 0.0060f, 0.88f, Tone.WARM),
            ArcSegment(20f, 46f, 0.0056f, 0.54f, Tone.BRONZE),
            ArcSegment(112f, 34f, 0.0054f, 0.34f, Tone.BRONZE),
        ),
    ),
    OrbitBand(
        radiusFraction = 0.58f,
        motionGroup = 3,
        segments = listOf(
            ArcSegment(218f, 74f, 0.0048f, 0.74f, Tone.WARM),
            ArcSegment(330f, 40f, 0.0046f, 0.42f, Tone.BRONZE),
            ArcSegment(78f, 28f, 0.0044f, 0.28f, Tone.GRAPHITE),
        ),
    ),
)

// Seeded hand-placed dust motes — fixed positions, not random. Varied alpha and
// size for natural scatter. Slightly weighted toward the right side to match
// the reference image's off-center emphasis.
private val DUST_MOTES = listOf(
    DustMote(x = 0.72f, y = 0.27f, radiusScale = 0.0032f, alpha = 0.82f),
    DustMote(x = 0.88f, y = 0.41f, radiusScale = 0.0025f, alpha = 0.60f),
    DustMote(x = 0.80f, y = 0.53f, radiusScale = 0.0021f, alpha = 0.46f),
    DustMote(x = 0.93f, y = 0.48f, radiusScale = 0.0023f, alpha = 0.64f),
    DustMote(x = 0.66f, y = 0.63f, radiusScale = 0.0020f, alpha = 0.40f),
    DustMote(x = 0.22f, y = 0.66f, radiusScale = 0.0027f, alpha = 0.66f),
    DustMote(x = 0.14f, y = 0.51f, radiusScale = 0.0021f, alpha = 0.44f),
    DustMote(x = 0.30f, y = 0.78f, radiusScale = 0.0024f, alpha = 0.52f),
    DustMote(x = 0.55f, y = 0.19f, radiusScale = 0.0019f, alpha = 0.38f),
    DustMote(x = 0.40f, y = 0.88f, radiusScale = 0.0021f, alpha = 0.42f),
    DustMote(x = 0.85f, y = 0.73f, radiusScale = 0.0022f, alpha = 0.48f),
    DustMote(x = 0.08f, y = 0.30f, radiusScale = 0.0020f, alpha = 0.36f),
)
