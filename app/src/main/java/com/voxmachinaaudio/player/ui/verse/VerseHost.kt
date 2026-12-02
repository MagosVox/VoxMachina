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

package com.voxmachinaaudio.player.ui.verse

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.State
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.voxmachinaaudio.player.data.lyrics.LyricRead
import com.voxmachinaaudio.player.data.lyrics.Lyrics
import com.voxmachinaaudio.player.ui.theme.MatteBlack
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions
import com.voxmachinaaudio.player.ui.util.ResolvedBudget
import com.voxmachinaaudio.player.ui.util.VoxScreenClass
import kotlin.math.roundToInt

/**
 * The verse band's host: the vacated transport zone, while the verse is shown. It is a **later sibling of the pointer-swallow Box**
 * inside `NowPlayingScreen`'s wrapper Box, never its child: the swallow consumes at the Initial
 * pass, parent first, so a child would receive only consumed events; a later sibling is
 * hit-tested first and the swallow never sees events inside the verse's bounds, while still
 * swallowing the rest of the transport.
 *
 * The band reads as the `registry.L2` zone "bounded reading band": no card, no border, no radial, no
 * offscreen layer; uniform on every cell, so `registry.L4` is untouched. The vacated-zone host is recorded in the
 * Geometric Canon.
 *
 * **Geometry.** Bottom-anchored (by the caller's `align`) and stationary: height
 * `2 * resolved.spacerXs + resolved.playButtonSize`, read from [ResolvedBudget], never
 * `voxDims`, never measured at runtime (the HEIGHT; the host's root TOP is observed, see `onHostRootTopPx` below). The Closing Vigil countdown row is not given room of its
 * own: when it exists the wrapper's top 48dp is dead space above the host, and the countdown row
 * lies inside the band's lower span at alpha 0 (it fades with the transport), so the host never
 * changes height mid-lyric. 40dp gutters are reserved on both sides while the verse is shown (the
 * verse control trails, the swap leads) and the text measure is capped at `readingColumnMaxWidth`.
 *
 * **Two predicates, not one.**
 * - *Draw:* the host's alpha is `(1 - transportAlpha)` times its own arrival/exit fade
 *   (`graphicsLayer`, `ModulateAlpha`, no offscreen layer), and it is composed only while that
 *   alpha is above zero.
 * - *Pointer input and semantics:* gated on [embeddedAwareCollapsed], the **immediate** boolean,
 *   never on the animated `transportAlpha`. The composition table's first term is that boolean,
 *   so nothing of the host exists, and therefore nothing can intercept a touch, from the frame the
 *   controls are restored: a 48dp sibling over the Play cluster during the 300 ms restore would
 *   otherwise take the Play tap. (The 200 ms exit fade after a carrier answer lingers only while
 *   the screen is still collapsed, with its semantics cleared and its touches consumed, which the
 *   swallow beneath would consume anyway.)
 *
 * **What composes when** is [VerseComposition.resolve], the composition table. The host adds
 * nothing to it but the fades: the control, the lines and the toggle fade in on a confirmed
 * `Present` and out on an `Absent` (fade-only). An `Absent` is either a confirmed one
 * (settled, and cached) or an unsettled answer that has returned or failed with no text,
 * composed as `Absent` for display only: it is never cached, and the next trigger reads again. A read
 * still in flight is `Undetermined`, and that alone holds the chrome.
 *
 * **Arrival.** A text that arrives or changes under a sticky verse fades in per instance inside
 * `key(displayed)` over [VerseTuning.BAND_FADE_MS], the per-instance fade being
 * skipped only when the outer band fade is itself rising from zero (the first show), so that a band
 * born mid-ramp fades its own arrival; `snap()` stands in under reduce-motion, and the outer
 * `bandAlpha` is never dropped across a gap, because the scrim reads it.
 *
 * **Restore.** Restoring the controls hides the band with the zone (a one-frame cut at the restore
 * edge, D42) and leaves the verse choice alone: the host observes
 * no edge and calls nothing (the feed's own composable resets the position hold at that edge);
 * the next collapse composes the band again from the sticky choice.
 *
 * [onHostRootTopPx] reports the host's top in root pixels as measured, and `null` when the host leaves composition: the
 * Luminous stage's lower zone is cut at it.
 */
@Composable
internal fun VerseOverlay(
    feed: VerseFeed,
    embeddedAwareCollapsed: Boolean,
    transportAlpha: () -> Float,
    resolved: ResolvedBudget,
    systemReduceMotion: Boolean,
    modifier: Modifier = Modifier,
    onHostRootTopPx: (Int?) -> Unit = {},
) {
    val voxDims = LocalVoxDimensions.current
    val options = LocalVerseHarnessOptions.current
    options?.onRecompose(SITE_OVERLAY)
    val bodyLarge = MaterialTheme.typography.bodyLarge
    val fontSizeSp = bodyLarge.fontSize.value + voxDims.artistNameDeltaSp
    // The pitch is computed ONCE, here, and handed down.
    val pitchDp = VerseLegibility.pitchDp(bodyLarge.fontSize.value, voxDims.artistNameDeltaSp)
    val hostHeight = resolved.spacerXs * 2 + resolved.playButtonSize
    val rows = VerseLegibility.rows(hostHeight.value, pitchDp)

    // The feed's null-ness of `read` is trusted (the feed's obligation, see VerseFeed.read).
    val read = feed.read
    val primary = read?.primary
    val alternate = read?.alternate
    val altActive = feed.lyricAltShown && alternate != null
    val displayed: Lyrics? = if (altActive) alternate else primary
    val subLegible = VerseLegibility.isSubLegible(rows, primary, options?.minRowsOverride)
    val composition = VerseComposition.resolve(
        embeddedAwareCollapsed = embeddedAwareCollapsed,
        carrier = feed.carrier,
        isVerseShown = feed.isVerseShown,
        subLegible = subLegible,
        alternatePresent = alternate != null,
    )
    val reduceMotion = options?.reduceMotionOverride ?: systemReduceMotion

    var hostWidthPx by remember { mutableIntStateOf(0) }
    val density = LocalDensity.current
    val hostWidthDp = with(density) { hostWidthPx.toDp().value }
    val textWidthDp = minOf(hostWidthDp - 2f * VerseTuning.GUTTER_DP, voxDims.readingColumnMaxWidth.value)
    // Harness readout only, and only once the host has measured (not before the first collapse).
    if (options != null && hostWidthPx > 0) {
        SideEffect {
            options.onGeometry(
                VerseGeometry(hostHeight.value, hostWidthDp, textWidthDp, fontSizeSp, pitchDp, rows, subLegible, composition),
            )
        }
    }

    // The arrival/exit fade of the control, the lines and the toggle (fade-only).
    val controlAlpha = animateFloatAsState(
        targetValue = if (composition.control) 1f else 0f,
        animationSpec = if (reduceMotion) snap() else tween(VerseTuning.BAND_FADE_MS),
        label = "verseControlAlpha",
    )
    val live = remember { LiveHolder() }
    if (composition.control) live.frame = LiveFrame(composition, read, displayed, altActive, feed.trackKey)
    val lingering by remember { derivedStateOf { controlAlpha.value > 0f } }

    // Draw predicate: composed while the complement of the transport's alpha is above zero.
    val faded by remember { derivedStateOf { transportAlpha() < 1f } }
    // The immediate boolean gates composition: nothing lingers past a restore.
    // A frame lingering through an exit fade belongs to the track it was captured for. If the key has
    // moved on (Present(A) to Absent(B) in one frame: a refusal, a network track), its LINES are
    // dropped at once -- only the chrome fades -- so no word of A outlives the frame B appears in.
    val frame = when {
        composition.control -> live.frame
        embeddedAwareCollapsed && lingering -> live.frame?.let { if (it.trackKey == feed.trackKey) it else it.withoutLines() }
        else -> null
    }
    if (embeddedAwareCollapsed && faded && frame != null) {
        VerseOverlayBody(
            feed = feed,
            frame = frame,
            interactive = composition.control,
            controlAlpha = { controlAlpha.value },
            transportAlpha = transportAlpha,
            hostHeight = hostHeight,
            fontSizeSp = fontSizeSp,
            pitchDp = pitchDp,
            reduceMotion = reduceMotion,
            onHostWidthPx = { hostWidthPx = it },
            onHostRootTopPx = onHostRootTopPx,
            modifier = modifier,
        )
    }
}

/** What the body renders: the table's answer and the text it reads from, kept so an exit fade can finish on the last live frame. */
private class LiveFrame(
    val composition: VerseComposition,
    val read: LyricRead?,
    val displayed: Lyrics?,
    val altActive: Boolean,
    /** The displayed track this frame was captured for. */
    val trackKey: String,
) {
    /**
     * The same chrome with no words: what an exit fade may keep once the track has changed. [read] is
     * kept on purpose: it feeds only the swap's source names (only [displayed] carries words), so the
     * labels never collapse to a doubled fallback name mid-fade.
     */
    fun withoutLines() = LiveFrame(composition, read, null, altActive, trackKey)
}

private class LiveHolder {
    var frame: LiveFrame? = null
}

@Composable
private fun VerseOverlayBody(
    feed: VerseFeed,
    frame: LiveFrame,
    interactive: Boolean,
    controlAlpha: () -> Float,
    transportAlpha: () -> Float,
    hostHeight: Dp,
    fontSizeSp: Float,
    pitchDp: Float,
    reduceMotion: Boolean,
    onHostWidthPx: (Int) -> Unit,
    onHostRootTopPx: (Int?) -> Unit,
    modifier: Modifier,
) {
    val voxDims = LocalVoxDimensions.current
    val options = LocalVerseHarnessOptions.current
    val density = LocalDensity.current
    val composition = frame.composition

    // The host's top in root pixels is reported as measured, and cleared exactly when the host leaves composition. The
    // host lingers inert through its exit fade, so a lingering host still counts as composed.
    val hostRootTop by rememberUpdatedState(onHostRootTopPx)
    DisposableEffect(Unit) { onDispose { hostRootTop(null) } }

    // Arrival: the lines fade in from zero on the body's first composition, then follow the toggle.
    var armed by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { armed = true }
    val bandAlpha = animateFloatAsState(
        targetValue = if (armed && composition.band) 1f else 0f,
        animationSpec = if (reduceMotion) snap() else tween(VerseTuning.BAND_FADE_MS),
        label = "verseBandAlpha",
    )
    val horizontalPaddingPx = with(density) { voxDims.horizontalPadding.toPx() }
    // The harness alone may name its comparison plateau, behind the structural gate: a release reads VerseTuning only.
    val plateauAlpha =
        if (VerseDebugConfig.HARNESS && options?.scrimPreset == VerseScrimPreset.PICK_LIGHT) VerseHarnessComparisons.PICK_LIGHT_PLATEAU_ALPHA
        else VerseTuning.SCRIM_PLATEAU_ALPHA
    // The scrim's brush is rebuilt only when an input changes (the 200 ms fade, a resize), never per draw at rest.
    val scrim = remember { ScrimBrushCache() }
    val topRampPx = with(density) { VerseTuning.SCRIM_TOP_RAMP_DP.dp.toPx() }
    val bottomRampPx = with(density) { VerseTuning.SCRIM_BOTTOM_RAMP_DP.dp.toPx() }

    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(hostHeight)
            .onGloballyPositioned { hostRootTop(it.positionInRoot().y.roundToInt()) }
            .onSizeChanged { onHostWidthPx(it.width) }
            .graphicsLayer {
                alpha = (1f - transportAlpha()) * controlAlpha()
                compositingStrategy = CompositingStrategy.ModulateAlpha
            }
            .then(if (interactive) Modifier else Modifier.inert())
            // The scrim: MatteBlack at one plateau across the viewport, ramping outside it along
            // an eased curve (scrimStops). A full-bleed vertical gradient in drawBehind (it may
            // draw outside the bounds and ignores horizontalPadding): no card, no border, no
            // radial, no offscreen layer. The bottom ramp lawfully reaches below the host, into
            // the navigation bar's reserved footprint (still on the screen, never off the canvas).
            .drawBehind {
                val a = bandAlpha.value
                if (a <= 0f) return@drawBehind
                drawRect(
                    brush = scrim.brush(size.height, topRampPx, bottomRampPx, plateauAlpha * a),
                    topLeft = Offset(-horizontalPaddingPx, -topRampPx),
                    size = Size(size.width + 2f * horizontalPaddingPx, size.height + topRampPx + bottomRampPx),
                )
            },
    ) {
        val displayed = frame.displayed
        if ((composition.band || bandAlpha.value > 0f) && displayed != null) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = VerseTuning.GUTTER_DP.dp)
                    .graphicsLayer { alpha = bandAlpha.value },
                contentAlignment = Alignment.Center,
            ) {
                // The band is also re-created when the TEXT changes under one track key (a re-read
                // that yields different lines), because its list state and closures are built for
                // the lines of their first composition. Equal text keeps the instance (data equality).
                key(displayed) {
                    // Arrival: the incoming text of THIS instance fades in from zero, whether the
                    // band was born late (a sticky advance whose read landed after the old text left) or the
                    // source swapped. The outer `bandAlpha` never drops across a gap (the scrim reads it), so
                    // it cannot be the text's fade. When the text is born WITH the band (the outer fade still
                    // at zero: the first show) it is already arriving through that fade: start full, never
                    // square it. Born while the band is part-way up (a read landing mid-ramp after an
                    // interlude) it fades in itself, so it never appears at the band's part-way alpha.
                    val arrival = rememberArrivalAlpha(
                        skipFade = remember { Snapshot.withoutReadObservation { bandAlpha.value } <= 0f },
                        reduceMotion = reduceMotion,
                    )
                    if (options != null) {
                        val alpha = arrival.value // composition read only when a harness is watching
                        SideEffect { options.onBandArrival(alpha) }
                    }
                    VerseBandSlot(
                        feed = feed,
                        lyrics = displayed,
                        contentKey = feed.trackKey + if (frame.altActive) "#alt" else "",
                        reduceMotion = reduceMotion,
                        compactAsymmetric = voxDims.screenClass == VoxScreenClass.Compact,
                        fontSizeSp = fontSizeSp,
                        pitchDp = pitchDp,
                        modifier = Modifier
                            .widthIn(max = voxDims.readingColumnMaxWidth)
                            .fillMaxSize()
                            .graphicsLayer {
                                alpha = arrival.value
                                compositingStrategy = CompositingStrategy.ModulateAlpha
                            },
                    )
                }
            }
        }
        // Trailing gutter: the verse control. A touch footprint centred in the gutter, so it
        // overhangs the text side by GUTTER_OVERHANG_DP, and off the former Play axis (the
        // pause-reflex spot).
        VerseToggle(
            shown = feed.isVerseShown,
            onClick = feed::onToggleVerse,
            modifier = Modifier.align(Alignment.CenterEnd).offset(x = VerseTuning.GUTTER_OVERHANG_DP.dp),
        )
        // Leading gutter: the swap, only with the band composed and two sources.
        if (composition.swap) {
            // The swap control arrives with the same per-instance fade as the text it governs.
            val swapArrival = rememberArrivalAlpha(skipFade = false, reduceMotion = reduceMotion)
            VerseSwap(
                primaryName = VerseSourceNames.of(frame.read?.primaryCarrier),
                alternateName = VerseSourceNames.of(frame.read?.alternateCarrier),
                alternateShown = frame.altActive,
                onClick = feed::onToggleAlt,
                modifier = Modifier
                    .align(Alignment.CenterStart)
                    .offset(x = (-VerseTuning.GUTTER_OVERHANG_DP).dp)
                    .graphicsLayer {
                        alpha = swapArrival.value
                        compositingStrategy = CompositingStrategy.ModulateAlpha
                    },
            )
        }
    }
}

/**
 * A per-instance arrival fade, 0 to 1 over [VerseTuning.BAND_FADE_MS] on the instance's first frames.
 * [skipFade] starts it at 1 (something above already fades this instance in); reduce-motion
 * starts it at 1 as well, so the first frame is at full alpha. The value is read in the draw phase by the
 * caller's `graphicsLayer`, so a frame of the fade recomposes nothing.
 */
@Composable
private fun rememberArrivalAlpha(skipFade: Boolean, reduceMotion: Boolean): State<Float> {
    var arrived by remember { mutableStateOf(skipFade || reduceMotion) }
    LaunchedEffect(Unit) { arrived = true }
    return animateFloatAsState(
        targetValue = if (arrived) 1f else 0f,
        animationSpec = if (reduceMotion) snap() else tween(VerseTuning.BAND_FADE_MS),
        label = "verseArrivalAlpha",
    )
}

/**
 * The scrim's brush, kept across draws: [scrimStops] and the gradient depend only on the
 * host height, the two ramps and the faded plateau, so they are rebuilt when one of those changes
 * (each frame of the 200 ms fade, a resize) and never at rest. Plain fields, not snapshot
 * state: read and written on the draw pass only.
 */
private class ScrimBrushCache {
    private var height = Float.NaN
    private var topRampPx = Float.NaN
    private var bottomRampPx = Float.NaN
    private var plateauAlpha = Float.NaN
    private var brush: Brush? = null

    fun brush(height: Float, topRampPx: Float, bottomRampPx: Float, plateauAlpha: Float): Brush {
        val kept = brush
        if (kept != null && height == this.height && topRampPx == this.topRampPx &&
            bottomRampPx == this.bottomRampPx && plateauAlpha == this.plateauAlpha
        ) return kept
        val total = height + topRampPx + bottomRampPx
        val built = Brush.verticalGradient(
            colorStops = scrimStops(
                plateauAlpha = plateauAlpha,
                topFraction = topRampPx / total,
                bottomStartFraction = (topRampPx + height) / total,
            ),
            startY = -topRampPx,
            endY = height + bottomRampPx,
        )
        this.height = height
        this.topRampPx = topRampPx
        this.bottomRampPx = bottomRampPx
        this.plateauAlpha = plateauAlpha
        brush = built
        return built
    }
}

/**
 * The scrim's gradient stops: a ramp up to the plateau over `[0, topFraction]`, the plateau, a
 * ramp down over `[bottomStartFraction, 1]`. Each ramp is [VerseTuning.SCRIM_RAMP_STOPS]
 * segments along the smoothstep curve `alpha = plateau * (3t^2 - 2t^3)` (so the edge meets the
 * substrate and the plateau with zero slope: no visible band edge).
 */
private fun scrimStops(
    plateauAlpha: Float,
    topFraction: Float,
    bottomStartFraction: Float,
): Array<Pair<Float, Color>> {
    val rampStops = VerseTuning.SCRIM_RAMP_STOPS
    fun curve(t: Float): Float = t * t * (3f - 2f * t)
    val stops = ArrayList<Pair<Float, Color>>(2 * (rampStops + 1))
    for (i in 0..rampStops) {
        val t = i.toFloat() / rampStops
        stops += (t * topFraction) to MatteBlack.copy(alpha = plateauAlpha * curve(t))
    }
    for (i in 0..rampStops) {
        val t = i.toFloat() / rampStops
        stops += (bottomStartFraction + t * (1f - bottomStartFraction)) to MatteBlack.copy(alpha = plateauAlpha * curve(1f - t))
    }
    return stops.toTypedArray()
}

/**
 * A host that is only finishing an exit fade: no semantics of its own or its children's, and
 * every touch consumed at the Initial pass (before any child sees it). The transport swallow
 * beneath is still collapsed and would consume the same touches.
 */
private fun Modifier.inert(): Modifier = this
    .clearAndSetSemantics { }
    .pointerInput(Unit) {
        awaitPointerEventScope {
            while (true) {
                awaitPointerEvent(PointerEventPass.Initial).changes.forEach { it.consume() }
            }
        }
    }

/**
 * Reads the fixture or hoisted position in its own scope, so a position tick recomposes this
 * slot and the leaf, not the host or the screen.
 */
@Composable
private fun VerseBandSlot(
    feed: VerseFeed,
    lyrics: Lyrics,
    contentKey: String,
    reduceMotion: Boolean,
    compactAsymmetric: Boolean,
    fontSizeSp: Float,
    pitchDp: Float,
    modifier: Modifier,
) {
    LocalVerseHarnessOptions.current?.onRecompose(SITE_SLOT)
    VerseBand(
        lyrics = lyrics,
        positionMs = feed.positionMs,
        contentKey = contentKey,
        seekReleaseCount = feed.seekReleaseCount,
        reduceMotion = reduceMotion,
        compactAsymmetric = compactAsymmetric,
        fontSizeSp = fontSizeSp,
        pitchDp = pitchDp,
        modifier = modifier,
    )
}
