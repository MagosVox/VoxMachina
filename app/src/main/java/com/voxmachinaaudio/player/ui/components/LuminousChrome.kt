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

import androidx.compose.animation.core.EaseInOutCubic
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.gestures.FlingBehavior
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.ScrollableDefaults
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.gestures.scrollable
import androidx.compose.foundation.layout.Box
import androidx.compose.ui.composed
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.modifier.modifierLocalConsumer
import androidx.compose.ui.modifier.modifierLocalOf
import androidx.compose.ui.modifier.modifierLocalProvider
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.pager.PagerState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardDoubleArrowDown
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.changedToDownIgnoreConsumed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.voxmachinaaudio.player.ui.theme.WarmWhiteAccent
import kotlinx.coroutines.delay

/**
 * The Luminous Immersion's glowing double chevron, floating, centred in the pager
 * container's bottom (hosted above it, at the screen's own box) at the lower of the container's bottom and the page's last
 * line (lifted off the seekbar's track; on the landscape-shaped canvas it sits below the seekbar's scrubber instead,
 * see [floatBelowContentInHost]). It takes no layout space.
 *
 * In COLLAPSED it points down and a tap enters LUMINOUS; in LUMINOUS ([inverted]) the same chevron is turned over and
 * a tap returns to COLLAPSED. It breathes as the settings witness glyph does: the SHARED [WitnessBreath] spec
 * (EaseInOutSine, 900 ms reversed, alpha 0.55 to 1.0, scale 1.0 to 1.25, co-phased), read inside the graphics layer
 * so the breath never recomposes. The glyph is [CHEVRON_GLYPH_SIZE] (20dp), the header `CollapseChevron`'s figure.
 * The IconButton carries the 48dp touch floor (Geometric Canon II.5); the
 * scale rides on the glyph, never the target.
 *
 * @param interactive false while the chevron is not yet visible (the fade-in): the glyph is drawn with NO pointer node,
 *   so there is never a live invisible target.
 */
@Composable
internal fun LuminousChevron(
    inverted: Boolean,
    interactive: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val breath = rememberWitnessBreath(label = "luminousChevron")
    val turn by animateFloatAsState(
        targetValue = if (inverted) 180f else 0f,
        animationSpec = tween(300, easing = EaseInOutCubic),
        label = "luminousChevronTurn",
    )
    fun glyph(description: String?): @Composable () -> Unit = {
        Icon(
            Icons.Filled.KeyboardDoubleArrowDown,
            contentDescription = description,
            tint = WarmWhiteAccent,
            modifier = Modifier
                .size(CHEVRON_GLYPH_SIZE)
                .graphicsLayer {
                    alpha = breath.alpha.value
                    scaleX = breath.scale.value
                    scaleY = breath.scale.value
                    rotationZ = turn
                },
        )
    }
    val description = if (inverted) "Leave immersive view" else "Enter immersive view"
    if (interactive) {
        // The glyph is drawn whole, on one node (its breath and turn); the touch target is a separate, invisible
        // 48 dp button over it, whose parent reports only the LIVE height (the host bounds the touch above the
        // seekbar's top, [ChevronTouchHeight]) and clips to it, because a plain parent does not bound its child's touches.
        // The accessibility node is the one button: it carries the description; the glyph carries none.
        val bound = remember { arrayOf<(Int) -> Int>({ it }) }
        Box(modifier = modifier.size(TOUCH_FLOOR), contentAlignment = Alignment.Center) {
            glyph(null)()
            Box(
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .modifierLocalConsumer { bound[0] = ChevronTouchHeight.current }
                    .clipToBounds()   // OUTSIDE the layout below, so it clips to the reduced size that layout reports
                    .layout { measurable, constraints ->
                        val placeable = measurable.measure(constraints)
                        layout(placeable.width, bound[0](placeable.height).coerceIn(0, placeable.height)) {
                            placeable.place(0, 0)
                        }
                    },
            ) {
                IconButton(onClick = onClick, modifier = Modifier.semantics { contentDescription = description }) {}
            }
        }
    } else {
        // The same 48dp footprint (IconButton's floor), drawn with no pointer node.
        Box(modifier = modifier.size(TOUCH_FLOOR), contentAlignment = Alignment.Center) { glyph(description)() }
    }
}

/** The chevron glyph's size: the Luminous chevron's and the header `CollapseChevron`'s are one figure. */
internal val CHEVRON_GLYPH_SIZE = 20.dp

/**
 * The live height of the chevron's touch target, given its natural height. The floating host provides it; a
 * chevron outside the host (none today) is live whole.
 */
internal val ChevronTouchHeight = modifierLocalOf<(Int) -> Int> { { it } }

/**
 * Floats the chevron's target, centred, at the LOWER of two places inside its container (below the
 * readout): the container's bottom edge, or [contentBottomPx], the bottom of the page's last line as laid out. The
 * target's top is never above the content's bottom, so it never covers the readout. It takes no layout space of its own
 * beyond the container it fills, and [contentBottomPx] is read in the placement phase, so a change re-places without
 * recomposing.
 *
 * The placement is hosted ABOVE the container so the target can descend out of it and still take
 * the tap (an unclipped parent does not stop a touch on a child drawn outside it; only a clip does, and among overlapping siblings the hit order decides). It fills its parent (which must have bounded
 * size and reach at least as far as the descended target). The container's top, relative to this host, is
 * [containerTopPx]; its height [containerHeightPx]. The target sits at the anchor (the lower of the container's
 * bottom, lifted by [CHEVRON_SEEKBAR_CLEARANCE], and [contentBottomPx]) plus [descentPx], the seekbar's own descent.
 * The container's bottom is the seekbar's top, so a target
 * flush with it would put the glyph's foot a few pixels above the track; the bottom-edge branch alone is lifted by the clearance
 * (the readout rule is untouched), converted with the host's density in the composition so the touch bound and the
 * placement read one value. All four are read in the placement phase,
 * so a change re-places without recomposing. Nothing is placed until the container has been measured.
 *
 * Touch bound: the target's TOUCH region ends at the descended seekbar's top (the container's
 * bottom plus [descentPx]), whatever the descent. At rest (a descent of 0) that is the container's bottom: the part of the
 * 48 dp target below it takes no touch, so the seekbar's top zone keeps its touches there; descended, the target reaches
 * the seekbar's top at most, so a scrub that starts at the seekbar's edge stays a scrub. The host provides the live height
 * as [ChevronTouchHeight]; [LuminousChevron]'s clipped touch parent applies it, so the glyph still draws whole.
 *
 * Tablet landscape: the readout ends only a few dp above the seekbar there, so no clearance lifts the
 * chevron off the track; when the screen passes [below] (only on the
 * landscape-shaped canvas, `isLandscapeShaped`, and once the seekbar and the transport are measured), the target's top is the
 * seekbar's scrubber bottom as measured now: the target sits below the scrubber, centred between the time labels, riding the
 * descent with the seekbar, and takes none of the scrubber's own hit zone. Its touch ends at the transport row's measured top
 * (the transport drop included, because it is measured, not rebuilt), so it never covers the play cluster. Both figures are the
 * screen's MEASURED rests with the descent they have this frame added back when read in the placement phase, so they are exact
 * on every frame of the glide and the host adds none. Every other layout is the anchor above, unchanged.
 */
internal fun Modifier.floatBelowContentInHost(
    containerTopPx: () -> Int,
    containerHeightPx: () -> Int,
    contentBottomPx: () -> Int,
    descentPx: () -> Int,
    below: ChevronBelowSeekbar? = null,
): Modifier = composed {
    val clearancePx = with(LocalDensity.current) { CHEVRON_SEEKBAR_CLEARANCE.roundToPx() }
    fun top(targetHeight: Int): Int =
        chevronTopPx(containerTopPx(), containerHeightPx(), contentBottomPx(), descentPx(), targetHeight, clearancePx, below)
    fun limit(): Int = chevronLimitPx(containerTopPx(), containerHeightPx(), descentPx(), below)
    Modifier
        .modifierLocalProvider(ChevronTouchHeight) {
            { natural: Int ->
                (limit() - top(natural)).coerceIn(0, natural)
            }
        }
        .layout { measurable, constraints ->
            val placeable = measurable.measure(constraints.copy(minWidth = 0, minHeight = 0))
            layout(constraints.maxWidth, constraints.maxHeight) {
                if (containerHeightPx() > 0) {
                    placeable.place((constraints.maxWidth - placeable.width) / 2, top(placeable.height))
                }
            }
        }
}

/** The air between the chevron glyph's foot and the seekbar's track when the target rides the container's bottom edge. */
internal val CHEVRON_SEEKBAR_CLEARANCE = 8.dp

/**
 * The extra drop (tablet landscape in LUMINOUS, to make more space for the chevron) of the transport wrapper below the seekbar's own descent on the landscape-shaped canvas, times
 * the luminous progress. The screen bounds it by the navigation inset it already reads, so the wrapper stays inside the host.
 */
internal val LANDSCAPE_TRANSPORT_DROP: Dp get() = NOW_PLAYING_BOTTOM_PAD

/**
 * The Now Playing column's bottom padding. The drop above is this same figure (one name, not two copies: the drop spends
 * the padding the column keeps free above the host's bottom).
 */
internal val NOW_PLAYING_BOTTOM_PAD = 16.dp

/**
 * The chevron's below-the-seekbar anchor, when the screen is landscape-shaped and both things are measured (null
 * otherwise: the anchor above stands). One value, so "a top without a limit" cannot be represented. Both are in the
 * host's pixels and exact per frame: [topPx] the scrubber's bottom, [limitPx] the transport row's top, each the measured rest
 * plus the descent it has this frame (the lambdas add it, read in the placement phase; the host adds none).
 */
internal class ChevronBelowSeekbar(val topPx: () -> Int, val limitPx: () -> Int)

/**
 * The chevron target's top in the host: the anchor (the lower of the container's bottom, lifted by [clearance], and
 * the readout's) plus the descent.
 */
private fun chevronTopPx(
    containerTop: Int,
    containerHeight: Int,
    contentBottom: Int,
    descent: Int,
    targetHeight: Int,
    clearance: Int,
    below: ChevronBelowSeekbar?,
): Int =
    if (below != null) {
        below.topPx()
    } else {
        containerTop + maxOf(contentBottom, containerHeight - targetHeight - clearance) + descent
    }

/**
 * Where the chevron's TOUCH ends, in the host. Above the seekbar (every layout but the tablet landscape's) that is the
 * descended seekbar's top; below it, the descended top of the transport, so the target never covers the play cluster.
 */
private fun chevronLimitPx(containerTop: Int, containerHeight: Int, descent: Int, below: ChevronBelowSeekbar?): Int =
    if (below != null) {
        below.limitPx()
    } else {
        containerTop + containerHeight + descent
    }

/** No verse host is composed (the sentinel of the verse host's measured rest top). */
internal const val NO_VERSE_HOST = Int.MIN_VALUE

/**
 * How far the framework widens the touch of a pointer node shorter than the minimum touch target, on each side: half the
 * shortfall, rounded up so the neighbour never takes the odd pixel; 0 for a node at or over the minimum.
 */
internal fun widenedRingPx(heightPx: Int, minimumTouchTargetPx: Int): Int =
    ((minimumTouchTargetPx - heightPx + 1) / 2).coerceAtLeast(0)

/**
 * Where the lower stage zone ends, in the host's pixels (Geometric Canon Amendment VIII). While the controls are summoned (from the
 * first frame of their fade-in) it ends at the seekbar's measured top less [seekbarRingPx], the seekbar's own widened touch ring,
 * so that strip stays the seekbar's as it always was. Through the fade-in the control block
 * beneath (the seekbar, its labels, the spacer under it and the row) is not stage: it swallows as it always has until it is
 * touch-live (a touch on it then does nothing). From the instant the controls start to hide the zone has its hidden extent
 * again, so a tap on the fading block is a stage tap and summons. The zone never covers a summoned control block, so a stage tap
 * can never hide the controls from over it. Hidden, it ends at the verse host's top whenever that host composes (no cut-out
 * around the lyric toggle: the band takes no swipe and a tap on it does not summon), else at the host's bottom. A pure function
 * of the measured figures, so no flag is latched.
 */
internal fun stageZoneBottomPx(
    controlsSummoned: Boolean,
    seekbarTopPx: Int,
    seekbarRingPx: Int,
    verseHostTopPx: Int,
    hostHeightPx: Int,
): Int =
    when {
        controlsSummoned -> seekbarTopPx - seekbarRingPx
        verseHostTopPx != NO_VERSE_HOST -> verseHostTopPx
        else -> hostHeightPx
    }

/**
 * The lower stage zone, hosted at the
 * chevron's host level. It is the full width of the host; its top is the pager container's bottom ([containerTopPx] plus
 * [containerHeightPx], in the host's pixels) and its bottom is [bottomPx], given the host's height. It reports the host's whole
 * size to its parent (it adds none) and always places its content at the zone's top, so the content's bounds are the
 * touch bounds: put the pointer modifier AFTER it in the chain. Nothing is measured until the container has been (a height of
 * zero). All three lambdas are read in the layout phase only, so a change re-lays-out and never recomposes: the zone stays
 * composed for the whole stay and only its bottom edge moves.
 */
internal fun Modifier.stageZoneInHost(
    containerTopPx: () -> Int,
    containerHeightPx: () -> Int,
    bottomPx: (hostHeightPx: Int) -> Int,
): Modifier = layout { measurable, constraints ->
    val zoneTop = containerTopPx() + containerHeightPx()
    val zoneHeight = if (containerHeightPx() > 0) {
        (minOf(bottomPx(constraints.maxHeight), constraints.maxHeight) - zoneTop).coerceAtLeast(0)
    } else {
        0
    }
    val placeable = measurable.measure(Constraints.fixed(constraints.maxWidth, zoneHeight))
    layout(constraints.maxWidth, constraints.maxHeight) {
        placeable.place(0, zoneTop)
    }
}

/**
 * An observer at the Initial pass that summons the controls on any press ([LuminousControlsState.summon]); it consumes
 * nothing, so the node's own handlers decide what the press does. It is used only on the seekbar and transport while their controls are live,
 * where a press restarts the hide timer. The hidden control area does not summon on press: summoning is on TAP, through the
 * stage zone above it, so a low swipe skips and does not
 * pop the controls up.
 */
internal fun Modifier.summonOnDown(controls: LuminousControlsState): Modifier = pointerInput(controls) {
    awaitPointerEventScope {
        while (true) {
            val event = awaitPointerEvent(pass = PointerEventPass.Initial)
            if (event.changes.any { it.changedToDownIgnoreConsumed() }) controls.summon()
        }
    }
}

/**
 * The hidden control area's swallow: consumes every press at the Initial pass, parent first, so the children's own
 * handlers (a button, a seek drag, a timestamp tap) never fire. One definition for the transport wrapper and the seekbar.
 * It guards the hidden controls (the fades, and the strip under the lyric band); it does not
 * summon: the stage zone above the hidden controls takes the tap. Its users: the pager, the seekbar, the transport
 * wrapper, and the shell's cover over a leaving player (MainActivity's per-child wrapper).
 */
internal fun Modifier.swallowPresses(): Modifier = pointerInput(Unit) {
    awaitPointerEventScope {
        while (true) awaitPointerEvent(pass = PointerEventPass.Initial).changes.forEach { it.consume() }
    }
}

private val TOUCH_FLOOR = 48.dp   // Geometric Canon II.5, the same floor IconButton enforces

/**
 * The summoned controls' ONE state holder: whether they are UP,
 * and the 4 s hide timer that runs while they are. The controls are the existing Now Playing transport row; this
 * holder owns only their summons, never their handlers.
 *
 * Visibility is `luminous && up`, nothing else. A HOLD (playback not running, the picker open, a scrub in progress)
 * only SUSPENDS the timer; it never summons and never forces the controls visible. A stage tap
 * toggles ([toggleFromStage]): up hides them, hidden summons them. Summons: entering LUMINOUS, the PAUSE edge (
 * debounced so a track-boundary blink of the playing flag never pops them), a swipe up, a stage tap while hidden, a press
 * anywhere in the transport zone while summoned (a PRESS restarts the timer, a held press does not extend it: an observer on
 * the seekbar and in the transport's wrapper calls [summon], consuming nothing). Playback resuming ends the hold and starts the 4 s timer.
 * The hidden control area does not summon on press; summoning is on TAP, through the stage (Geometric Canon Amendment VIII). A
 * stage tap does not HIDE the controls within [ENTRY_HOLD_OFF_MS] of the entry summon (a quick double tap on the entry chevron
 * must not undo it), derived from the time of that summon, never a latched flag.
 *
 * The picker and scrub flags arrive as EVENTS ([onPickerOpenChanged], [onScrubChanged]), never as composition writes.
 */
@Stable
internal class LuminousControlsState {
    /** The controls are summoned (visible while in LUMINOUS). */
    var up by mutableStateOf(false)
        private set
    var touchStamp by mutableIntStateOf(0)
        private set
    var pickerOpen by mutableStateOf(false)
        private set
    var scrubbing by mutableStateOf(false)
        private set

    // Whether playback has been running in this LUMINOUS stay: the pause EDGE needs a running-to-paused transition.
    internal var sawPlaying = false

    private var entrySummonNs = NO_ENTRY

    fun summon() {
        up = true
        touchStamp++
    }

    /** Entering LUMINOUS summons the controls and records the time, for [toggleFromStage]'s hold-off. */
    fun summonOnEntry() {
        entrySummonNs = System.nanoTime()
        summon()
    }

    fun hide() {
        up = false
    }

    /** A tap on the stage: up hides them (not within [ENTRY_HOLD_OFF_MS] of the entry summon), hidden summons them. */
    fun toggleFromStage() {
        if (!up) {
            summon()
        } else if (entrySummonNs == NO_ENTRY || (System.nanoTime() - entrySummonNs) / NANOS_PER_MS >= ENTRY_HOLD_OFF_MS) {
            hide()
        }
    }

    fun onPickerOpenChanged(open: Boolean) {
        pickerOpen = open
    }

    fun onScrubChanged(dragging: Boolean) {
        scrubbing = dragging
    }
}

/** The pause must persist this long before it summons the controls (a boundary blink is shorter). */
private const val PAUSE_SUMMON_DEBOUNCE_MS = 400L

/** A stage tap within this long of the entry summon does not hide the controls (the same span as the pause debounce). */
internal const val ENTRY_HOLD_OFF_MS = PAUSE_SUMMON_DEBOUNCE_MS
private const val NO_ENTRY = Long.MIN_VALUE
private const val NANOS_PER_MS = 1_000_000L

/** The stage's swipe-up distance, dp. The pager's own vertical threshold in the screen is a raw px figure of its own, so the two are not shared. */
private const val SWIPE_UP_DP = 80f

/** The summoned controls stay up about this long after the last touch. */
private const val CONTROLS_HOLD_MS = 4_000L

/** Remember the holder and run its effects. [playing] is the engine's live truth (session active and not paused). */
@Composable
internal fun rememberLuminousControlsState(luminous: Boolean, playing: Boolean): LuminousControlsState {
    val s = remember { LuminousControlsState() }
    // Entering shows the controls; leaving clears the summon.
    LaunchedEffect(luminous) { if (luminous) s.summonOnEntry() else s.hide() }
    // The PAUSE edge summons them once: running -> paused, persisting past the debounce.
    LaunchedEffect(luminous, playing) {
        if (!luminous) {
            s.sawPlaying = false
            return@LaunchedEffect
        }
        if (playing) {
            s.sawPlaying = true
            return@LaunchedEffect
        }
        if (s.sawPlaying) {
            delay(PAUSE_SUMMON_DEBOUNCE_MS)
            s.sawPlaying = false
            s.summon()
        }
    }
    // About 4 s after the last touch; suspended by any hold (not playing, picker open, scrubbing); re-keyed by a touch.
    LaunchedEffect(luminous, s.up, s.touchStamp, playing, s.pickerOpen, s.scrubbing) {
        if (luminous && s.up && playing && !s.pickerOpen && !s.scrubbing) {
            delay(CONTROLS_HOLD_MS)
            s.hide()
        }
    }
    return s
}

/**
 * The stage's gestures, present only while LUMINOUS is shown.
 *
 * A horizontal drag scrolls the PAGER's own state with the pager's own fling, so the existing settle dispatch skips:
 * there is ONE skip path. [enabled] mirrors the pager's own `userScrollEnabled` predicate. A tap calls [onTap]; a swipe up
 * past [SWIPE_UP_DP] (80 dp, scaled by the density) calls [onSwipeUp]; swipe down does nothing.
 * The one modifier is hosted on three SIBLING layers (the
 * pager container, the header row, the lower zone, [stageZoneInHost]), each placed by hit order and never an ancestor of
 * anything that takes a touch; each node instantiates its own nodes from the shared elements.
 */
@Composable
internal fun Modifier.luminousStageGestures(
    pagerState: PagerState,
    flingBehavior: FlingBehavior,
    enabled: Boolean,
    onTap: () -> Unit,
    onSwipeUp: () -> Unit,
): Modifier {
    val layoutDirection = LocalLayoutDirection.current
    val swipeUpPx = with(LocalDensity.current) { SWIPE_UP_DP.dp.toPx() }
    val tap by rememberUpdatedState(onTap)
    val swipeUp by rememberUpdatedState(onSwipeUp)
    return this
        .scrollable(
            state = pagerState,
            orientation = Orientation.Horizontal,
            enabled = enabled,
            reverseDirection = ScrollableDefaults.reverseDirection(
                layoutDirection, Orientation.Horizontal, reverseScrolling = false,
            ),
            flingBehavior = flingBehavior,
        )
        .pointerInput(Unit) {
            detectTapGestures(onTap = { tap() })
        }
        .pointerInput(Unit) {
            var accumulated = 0f
            detectVerticalDragGestures(
                onDragStart = { accumulated = 0f },
                onDragEnd = { accumulated = 0f },
                onDragCancel = { accumulated = 0f },
            ) { _, dragAmount ->
                accumulated += dragAmount
                if (accumulated < -swipeUpPx) {
                    swipeUp()
                    accumulated = 0f
                }
            }
        }
}
