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
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth as modifierFillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width as modifierWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.voxmachinaaudio.player.ui.theme.Auramite
import com.voxmachinaaudio.player.ui.theme.DimWhite
import com.voxmachinaaudio.player.ui.theme.WarmWhiteAccent
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions
import kotlinx.coroutines.delay
import kotlin.math.cos
import kotlin.math.sin

/**
 * Cogitating Sigil — scanning-in-progress indicator for the empty Library state;
 * also, parameterized ([label]/[progress]/[size]), the Assay's source-decode loading
 * state.
 *
 * Centered cog (12 teeth, fixed 15°/sec rotation, no velocity multiplier) above a
 * cycling "Cogitating . . ." dots ticker. Shown when [hasMediaPermission && isScanning].
 * The cog hub is a **transparent**
 * even-odd cutout — a rotating ring with the surface showing through, not an opaque
 * bore — and the ticker reserves constant width for all three dots so the stem word
 * stays anchored as they cycle.
 *
 * Note: cog Path geometry is intentionally re-implemented here rather
 * than extracted from [com.voxmachinaaudio.player.ui.screens.NowPlayingScreen]'s
 * cog (which is intertwined with spark emission, wisp overlay, velocity ramps, and
 * transport-state multipliers).
 *
 * **Parameterization.** Three optional, defaulted params keep the Library call site above (all-default,
 * `modifier`-only) unchanged:
 *
 * @param label the dots-ticker stem word (default `"Cogitating"`, matching the
 *   Library scan's word). Threaded into [CogitatingDots] so the assay surface can
 *   reuse the exact same ticker without a hard-coded second copy of the string.
 * @param progress when non-null, renders a slim determinate progress-bar fill
 *   beneath the dots (the assay's decode-progress reckoning); when null (the
 *   Library default), no bar is rendered — the indeterminate Library behavior is
 *   unchanged. Bar-only, no percentage readout.
 * @param size explicit override for the cog's [Canvas] size. When null (the
 *   Library default) the cog uses [com.voxmachinaaudio.player.ui.util.VoxDimensions.cogOrnamentSize]
 *   — a Tier-2-budget-scaled, full-screen-ornament token — exactly as before.
 *   Callers needing a smaller inline sigil (e.g. the assay's loading slot) pass an
 *   explicit literal instead of inheriting NowPlaying's budget-scaling path
 *   Note the [size] governs the
 *   COG only — the [label] dots ticker (and [progress] bar, when present) renders
 *   beneath it at its own typography size regardless of [size]; a call site that
 *   wants the cog alone suppresses the ticker via [showLabel].
 * @param showLabel whether the dots ticker (and the [progress] bar it anchors)
 *   renders beneath the cog. Default `true` preserves every existing call site;
 *   the network browse pagination footer passes `false` so the inline list-foot slot shows the rotating cog alone —
 *   ticker text at that altitude would caption every page fetch.
 * @param centerPercent when non-null, renders a static "N%" readout centered in
 *   the cog's transparent hub — held OUTSIDE the
 *   rotation so it never spins with the teeth. Rendered as plain `sp` text
 *   ([androidx.compose.material3.Typography.labelLarge]) at the design size: font scale
 *   is pinned to 1.0 at the Activity context (registry.L8)
 *   and NO scaling layer of the sigil's own is added — the hub is sized so
 *   "100%" fits at that size. When null (every non-loudness
 *   call site) no readout is drawn — those sites stay unchanged.
 */
/**
 * Bucket-flat inline-slot size for callers embedding [CogitatingSigil] inline in a
 * row/section (e.g. beside a status line) rather than as a full-screen ornament.
 * Used by the assay slot — an
 * explicit literal instead of inheriting NowPlaying's budget-scaling
 * `cogOrnamentSize` path); shared here so every inline-slot call site references
 * the one value rather than re-declaring its own private copy.
 */
val COGITATING_SIGIL_INLINE_SLOT_SIZE = 56.dp

/**
 * Base cog size for the loudness "Measuring" slot that hosts a center-% readout
 * A step larger than
 * [COGITATING_SIGIL_INLINE_SLOT_SIZE] so the full "100%" glyph fits inside the
 * transparent hub **at the fontScale-1.0 design anchor** (registry.L8 — the sole
 * binding requirement; overflow above 1.0 is non-binding, and no fontScale-driven
 * resize is applied on top of the OS scaling, per Canon II.3). **This is the
 * visual-tuning knob** — confirm the exact value on-device.
 */
val MEASURING_SIGIL_COG_SIZE = 72.dp

@Composable
fun CogitatingSigil(
    modifier: Modifier = Modifier,
    label: String = "Cogitating",
    progress: Float? = null,
    size: Dp? = null,
    centerPercent: Int? = null,
    showLabel: Boolean = true,
) {
    val voxDims = LocalVoxDimensions.current
    // NO fontScale-driven resize. The
    // center-% is plain `sp` text at the design size (font scale is pinned to 1.0 at
    // the Activity context — registry.L8); the hub is calibrated
    // to fit "100%" at that size. Growing the cog with fontScale would be
    // the "two scaling layers fighting" anti-pattern L8 forbids.
    val cogSize = size ?: voxDims.cogOrnamentSize
    Box(modifier = modifier, contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            // Cog rotation: fixed 15°/sec (24s/rotation). No velocity multiplier —
            // the sigil runs at the player's INACTIVE base rate unconditionally.
            val cogAngle = remember { mutableFloatStateOf(0f) }
            LaunchedEffect(Unit) {
                var lastNanos = 0L
                while (true) {
                    withInfiniteAnimationFrameNanos { nanos ->
                        if (lastNanos != 0L) {
                            val dt = (nanos - lastNanos) / 1_000_000_000f
                            cogAngle.floatValue = (cogAngle.floatValue + dt * 15f) % 360f
                        }
                        lastNanos = nanos
                    }
                }
            }

            // Path is built once on first draw and cached — only rotation changes per frame.
            // Geometry mirror of NowPlayingScreen cog: 12 teeth, innerR=outerR*0.88,
            // halfTooth=toothArc*0.35, bore at innerR*0.92.
            val cogPath = remember { Path() }
            val cogPathInit = remember { booleanArrayOf(false) }
            // Inner Box centers the static %-readout
            // over the cog HUB. The Canvas draws the rotating teeth; the Text (below)
            // is a Box sibling OUTSIDE the Canvas draw scope, so it never rotates.
            Box(contentAlignment = Alignment.Center) {
            Canvas(modifier = Modifier.size(cogSize)) canvasScope@{
                val cx = this@canvasScope.size.width / 2f
                val cy = this@canvasScope.size.height / 2f
                val outerR = this@canvasScope.size.minDimension / 2f
                val innerR = outerR * 0.88f
                val cogColor = WarmWhiteAccent.copy(alpha = 0.10f)

                if (!cogPathInit[0]) {
                    // Even-odd fill so the hub is genuinely TRANSPARENT (the surface
                    // shows through) — a rotating gear ring, not an opaque punched bore.
                    // Works on any backdrop, no hardcoded surface tone. (A drawCircle(Color.Black) bore
                    // would read as a void because MatteBlack #050505 is not pure black.)
                    cogPath.fillType = PathFillType.EvenOdd
                    val teeth = 12
                    val toothArc = Math.PI.toFloat() * 2f / teeth
                    val halfTooth = toothArc * 0.35f
                    for (i in 0 until teeth) {
                        val angle = i * toothArc
                        val r0a = angle - halfTooth
                        val t0a = angle - halfTooth * 0.6f
                        val t0b = angle + halfTooth * 0.6f
                        val r0b = angle + halfTooth
                        if (i == 0) {
                            cogPath.moveTo(cx + innerR * cos(r0a), cy + innerR * sin(r0a))
                        } else {
                            cogPath.lineTo(cx + innerR * cos(r0a), cy + innerR * sin(r0a))
                        }
                        cogPath.lineTo(cx + outerR * cos(t0a), cy + outerR * sin(t0a))
                        cogPath.lineTo(cx + outerR * cos(t0b), cy + outerR * sin(t0b))
                        cogPath.lineTo(cx + innerR * cos(r0b), cy + innerR * sin(r0b))
                    }
                    cogPath.close()
                    // Inner bore as a second subpath — even-odd cuts it from the fill,
                    // leaving a transparent hub.
                    val boreR = innerR * 0.92f
                    cogPath.addOval(Rect(cx - boreR, cy - boreR, cx + boreR, cy + boreR))
                    cogPathInit[0] = true
                }

                rotate(cogAngle.floatValue, pivot = Offset(cx, cy)) {
                    drawPath(cogPath, cogColor)
                }
            }
                // Static %-readout in the transparent hub.
                // Full "%" glyph; WarmWhiteAccent — the
                // solid form of the cog's own faint WarmWhiteAccent tint; labelLarge
                // (sp, Canon Axis 5); single line so it never wraps inside the hub.
                if (centerPercent != null) {
                    Text(
                        text = "$centerPercent%",
                        style = MaterialTheme.typography.labelLarge,
                        color = WarmWhiteAccent,
                        maxLines = 1,
                        softWrap = false,
                    )
                }
            }
            // Icon-only mode (showLabel = false): the cog alone, no ticker and
            // no progress bar — the bar is anchored to the ticker's slot, so it
            // is suppressed with it (no current caller combines the two).
            if (showLabel) {
                Spacer(Modifier.height(voxDims.spacerSm))
                CogitatingDots(label = label)
                if (progress != null) {
                    Spacer(Modifier.height(voxDims.spacerXs))
                    CogitatingProgressBar(progress = progress)
                }
            }
        }
    }
}

/**
 * Cycling-dots ticker, also the in-progress ticker on the review rows ("Writing").
 * 600ms/phase, 2400ms full cycle. `LaunchedEffect`+`delay()` mandated (wall-clock) —
 * `rememberInfiniteTransition` would depend on the Compose frame clock and can drift
 * on Choreographer miss under Cursed-cohort load.
 *
 * @param label the ticker stem word (default `"Cogitating"`) — see [CogitatingSigil]'s
 *   `label` param KDoc.
 * @param style the text style of the ticker (default `bodyMedium`).
 * @param color the text colour of the ticker (default [DimWhite]).
 * @param textAlign the text alignment within the ticker's width; `null` leaves the
 *   platform default.
 * @param modifier the modifier applied to the ticker text.
 */
@Composable
internal fun CogitatingDots(
    label: String = "Cogitating",
    style: TextStyle = MaterialTheme.typography.bodyMedium,
    color: Color = DimWhite,
    textAlign: TextAlign? = null,
    modifier: Modifier = Modifier,
) {
    var phase by remember { mutableIntStateOf(0) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(600)
            phase = (phase + 1) % 4
        }
    }
    // Constant-width layout: the full "$label . . ." (all three dots) is always laid
    // out; dots past the current phase render transparent, so the stem word stays
    // anchored (positioned as if all three dots were present) and the dots appear in
    // place rather than shoving the word left as they accrue.
    val visibleDots = phase // cycles 0 → 1 → 2 → 3 → 0
    val dotsText = buildAnnotatedString {
        append(label)
        repeat(3) { i ->
            withStyle(SpanStyle(color = if (i < visibleDots) color else Color.Transparent)) {
                append(" .")
            }
        }
    }
    Text(
        text = dotsText,
        style = style,
        color = color,
        textAlign = textAlign ?: TextAlign.Unspecified,
        modifier = modifier,
    )
}

/**
 * Slim horizontal progress-bar fill — the instrument-cluster/Pipeline-Card idiom
 * (bar only, no percentage readout). [progress] is expected pre-clamped to [0.0, 1.0] by the
 * caller (the assay's own [0, 0.99]-clamp lives at the decode-driver/VM seam, not
 * here); this composable defensively re-clamps so a malformed caller value cannot
 * paint outside the track.
 *
 * Reuses existing theme tokens only (no new visual primitive):
 * [DimWhite] track, [Auramite]/[WarmWhiteAccent] fill gradient — the same pairing
 * [AssaySection]'s divider already uses.
 */
@Composable
private fun CogitatingProgressBar(progress: Float) {
    val clamped = progress.coerceIn(0f, 1f)
    Box(
        modifier = Modifier
            .modifierWidth(COGITATING_PROGRESS_BAR_WIDTH_DP)
            .height(COGITATING_PROGRESS_BAR_HEIGHT_DP)
            .background(DimWhite.copy(alpha = 0.18f)),
    ) {
        Box(
            modifier = Modifier
                .modifierFillMaxWidth(clamped)
                .height(COGITATING_PROGRESS_BAR_HEIGHT_DP)
                .background(
                    androidx.compose.ui.graphics.Brush.horizontalGradient(
                        listOf(AuramiteDimForBar, WarmWhiteAccent),
                    ),
                ),
        )
    }
}

/** Bar geometry — a slim inline fill, not a full-width scrubber; sized to sit
 *  comfortably beneath the dots ticker at either the Library ornament size or the
 *  assay's smaller inline [CogitatingSigil.size]. */
private val COGITATING_PROGRESS_BAR_WIDTH_DP = 96.dp
private val COGITATING_PROGRESS_BAR_HEIGHT_DP = 3.dp

/** Local alias so the gradient reads left-to-right from the muted Auramite tone
 *  up to the warm-white accent, matching [AssaySection]'s divider gradient feel
 *  without introducing a new color token. */
private val AuramiteDimForBar
    get() = Auramite.copy(alpha = 0.55f)
