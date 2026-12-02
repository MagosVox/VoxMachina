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

import androidx.compose.animation.core.AnimationState
import androidx.compose.animation.core.DecayAnimationSpec
import androidx.compose.animation.core.animateDecay
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.animation.rememberSplineBasedDecay
import androidx.compose.foundation.LocalOverscrollFactory
import androidx.compose.foundation.gestures.FlingBehavior
import androidx.compose.foundation.gestures.ScrollScope
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListLayoutInfo
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.gestures.awaitFirstDown
import com.voxmachinaaudio.player.data.lyrics.Lyrics
import com.voxmachinaaudio.player.ui.theme.SoftWhite
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.max

/**
 * The verse leaf: one centred `LazyColumn` of logical lyric lines, with the state
 * machine driving where it rests.
 *
 * **One list, two behaviours.** [Lyrics.Synced] is tracked: the active group is held at the
 * vertical centre (half-viewport `contentPadding` top and bottom so the first and last lines can
 * reach it) and the alpha falls off in *logical lines* from it. [Lyrics.Unsynced] is the same
 * column at rest, uniform alpha, no tracking, no recentring: moved only by the listener's hand.
 *
 * **Parameters, not a clock.** The leaf takes [positionMs] and [lyrics] as plain parameters, so the
 * harness drives it with a fixture clock and the production feed with the hoisted seek-display position.
 *
 * - Alpha is a draw-phase `graphicsLayer { alpha }` per item, read from state (no recomposition):
 *   the rest or falloff alpha. The edge fade is a separate
 *   per-PIXEL mask: only a line outside the active group that the window's edge CUTS (read from the
 *   list's last layout) composites offscreen and has a `DstIn` gradient drawn over its edge zone,
 *   0 at the edge and 1 one depth inside, the depth growing with the cut up to
 *   [VerseTuning.EDGE_FADE_DP]; its rows outside the zone, and every uncut line, are drawn exactly
 *   as before.
 * - Centring uses the active GROUP's measured span (the sum of its lines' last measured heights,
 *   an estimate of one pitch per line before they have been measured) and performs a one-frame
 *   correction after layout. A group taller than the viewport top-aligns at its first line;
 *   otherwise the group is centred as a whole.
 * - A change of the viewport height or of the width under a live band (a fold, a split-screen
 *   resize, a screen-class change: the Activity survives them) re-settles the band instantly,
 *   because the list keeps its index and offset while the padding and the line wrap change under
 *   them: no line is left cut or lost by that STALE position. What stays beyond the
 *   window by design is the tail of an active group taller than the window (top-aligned
 *   at its first line) and an UNSYNCED column the listener has dragged (their place is theirs).
 *   Which phases yield to the finger or to the listener's reading is stated at the effect.
 * - A fling is bounded to `max(one viewport, FLING_BOUND_LINES logical lines)`; overscroll is
 *   disabled; there is no extent cue.
 * - The glide runs in its own child scope: a drag that interrupts `animateScrollToItem`
 *   (`MutationInterruptedException`) never reaches the machine.
 * - Tap and horizontal motion are inert here: the leaf owns the vertical drag and the press
 *   itself, observed at the Initial pass without consuming (`awaitFirstDown`).
 *
 * The caller keys it on [contentKey] (track key plus the swap choice): a change re-creates the
 * state at the new text's first line, instantly (the track-change seam).
 *
 * @param fontSizeSp `bodyLarge` size plus `artistNameDeltaSp` (never a literal base).
 * @param pitchDp `fontSizeSp * PITCH_RATIO`, the line pitch the rows are counted in; computed ONCE
 *   by the host and used here for the line height, the blank-line rest and the estimates.
 * @param compactAsymmetric lean the falloff to the next line (Compact and Compact-Short).
 */
@Composable
internal fun VerseBand(
    lyrics: Lyrics,
    positionMs: Long,
    contentKey: String,
    seekReleaseCount: Int,
    reduceMotion: Boolean,
    compactAsymmetric: Boolean,
    fontSizeSp: Float,
    pitchDp: Float,
    modifier: Modifier = Modifier,
) {
    LocalVerseHarnessOptions.current?.onRecompose(SITE_BAND)
    key(contentKey) {
        VerseBandContent(
            lyrics, positionMs, contentKey, seekReleaseCount, reduceMotion, compactAsymmetric, fontSizeSp, pitchDp, modifier,
        )
    }
}

@Composable
private fun VerseBandContent(
    lyrics: Lyrics,
    positionMs: Long,
    contentKey: String,
    seekReleaseCount: Int,
    reduceMotion: Boolean,
    compactAsymmetric: Boolean,
    fontSizeSp: Float,
    pitchDp: Float,
    modifier: Modifier,
) {
    LocalVerseHarnessOptions.current?.onRecompose(SITE_CONTENT)
    val density = LocalDensity.current
    // Read outside DEBUG_HOOKS on purpose: the local is null in release, so the read folds to `false`; the switch exists only for rows (a)-(c) of the host test.
    val edgeFadeOff = LocalVerseHarnessOptions.current?.edgeFadeOff == true // test-only; false in production
    val fadePx = with(density) { VerseTuning.EDGE_FADE_DP.dp.toPx() }
    val synced = lyrics as? Lyrics.Synced
    val timeline = remember(lyrics) { synced?.let(::VerseTimeline) }
    val activeFirst = timeline?.activeFirst(positionMs) ?: VerseTimeline.NO_ACTIVE
    val activeLast = timeline?.groupLast(activeFirst) ?: VerseTimeline.NO_ACTIVE
    val activeFirstState = rememberUpdatedState(activeFirst)
    val activeLastState = rememberUpdatedState(activeLast)
    val reduceMotionState = rememberUpdatedState(reduceMotion)
    val lines = lyrics.lines
    val pitchPx = with(density) { pitchDp.dp.toPx() }

    BoxWithConstraints(modifier.clipToBounds().testTag(TAG_BAND)) {
        val viewportPx = with(density) { maxHeight.toPx() }
        val widthPx = with(density) { maxWidth.toPx() }
        val halfPaddingDp = maxHeight / 2
        val halfPx = viewportPx / 2f
        // The centring below is created once per content and is also run by the machine's effects
        // long after the composition that made them; it reads the viewport through state so that
        // every settle, whenever it runs, sees the current one. (A change of the viewport itself
        // is acted on by the resize effect, further down.)
        val viewportState = rememberUpdatedState(viewportPx)

        // Entry positions BEFORE the first draw: the target line's estimated half-height
        // now, the exact one-frame group correction below.
        val initialIndex = if (synced != null) max(activeFirst, 0) else 0
        val initialOffsetPx = if (synced != null) (pitchPx / 2f).toInt() else halfPx.toInt()
        val listState = rememberLazyListState(initialIndex, initialOffsetPx)

        fun measuredHeightPx(index: Int): Float =
            listState.layoutInfo.visibleItemsInfo.firstOrNull { it.index == index }?.size?.toFloat() ?: pitchPx

        /** The measured extent of the group `first..last` (an unmeasured line counts as one pitch). */
        fun groupSpanPx(first: Int, last: Int): Float =
            (first..last).sumOf { measuredHeightPx(it).toDouble() }.toFloat()

        fun centreOffsetPx(spanPx: Float): Int =
            // A group as tall as the viewport top-aligns at its first line and stays
            // reachable; otherwise the group is centred as a whole.
            if (spanPx >= viewportState.value) (viewportState.value / 2f).toInt() else (spanPx / 2f).toInt()

        suspend fun centre(rawIndex: Int, animated: Boolean) {
            if (lines.isEmpty()) return
            val index = rawIndex.coerceIn(0, lines.lastIndex)
            val first = listState.firstVisibleItemIndex
            if (animated && abs(index - first) > VerseTuning.GLIDE_JUMP_LINES) {
                // A seek that jumps many lines: jump to within the bound, glide the rest.
                val near = if (index > first) index - VerseTuning.GLIDE_JUMP_LINES else index + VerseTuning.GLIDE_JUMP_LINES
                listState.scrollToItem(near.coerceIn(0, lines.lastIndex), 0)
            }
            // The active group: pre-first-line there is none, so the line alone is centred.
            val last = if (synced != null && activeFirstState.value >= 0) (timeline?.groupLast(index) ?: index) else index
            val offset = centreOffsetPx(groupSpanPx(index, last))
            if (animated) listState.animateScrollToItem(index, offset) else listState.scrollToItem(index, offset)
            // One-frame correction: the target's true height is known only after it has been laid out.
            androidx.compose.runtime.withFrameNanos { }
            val corrected = centreOffsetPx(groupSpanPx(index, last))
            if (abs(corrected - offset) > 1) listState.scrollToItem(index, corrected)
        }

        // UNSYNCED only: the listener has dragged the column since it last rested. The lazy list
        // cannot say whether it is at rest (it omits items wholly inside the leading padding from
        // the position it reports), so the band records the one thing that moves an unsynced text
        // away from rest: a drag that CAN move it (below). Every unsynced settle puts it back
        // at rest and clears the record.
        var listenerScrolled by remember { mutableStateOf(false) }

        suspend fun settle(animated: Boolean) {
            if (synced != null) {
                centre(max(activeFirstState.value, 0), animated)
            } else {
                listenerScrolled = false
                listState.scrollToItem(0, (viewportState.value / 2f).toInt())
            }
        }

        val scope = rememberCoroutineScope()
        val glideScope = remember(scope) { CoroutineScope(scope.coroutineContext + SupervisorJob(scope.coroutineContext[Job])) }
        var motionJob by remember { androidx.compose.runtime.mutableStateOf<Job?>(null) }
        lateinit var machineRef: VerseMachine

        val effects = remember {
            object : VerseEffects {
                override fun follow(animated: Boolean) {
                    motionJob?.cancel()
                    motionJob = glideScope.launch { settle(animated) }
                }

                override fun glide(animated: Boolean) {
                    motionJob?.cancel()
                    motionJob = glideScope.launch {
                        settle(animated)
                        machineRef.onGlideCompleted()
                    }
                }

                override fun cancelGlide() {
                    motionJob?.cancel()
                }
            }
        }
        val machine = remember {
            VerseMachine(
                scope = scope,
                contextProvider = {
                    val first = activeFirstState.value
                    val last = activeLastState.value
                    val inView = listState.layoutInfo.visibleItemsInfo.any {
                        if (first < 0) it.index == 0 else it.index in first..last
                    }
                    VerseContext(
                        synced = synced != null,
                        activeIndex = first,
                        activeGroupInView = inView,
                        reduceMotion = reduceMotionState.value,
                    )
                },
                effects = effects,
            )
        }
        machineRef = machine
        // Centre instantly: the band's own resize re-settle (not a machine effect; the machine never asks for it).
        fun recentreInstant() {
            motionJob?.cancel()
            motionJob = glideScope.launch { settle(false) }
        }
        // The debug harness reads the machine's phase and timers; null in production.
        val harnessOptions = LocalVerseHarnessOptions.current
        if (harnessOptions != null) {
            DisposableEffect(machine) {
                harnessOptions.onMachine(machine)
                onDispose { harnessOptions.onMachine(null) }
            }
        }

        // Entry: exact centring on the first layout, instantly.
        LaunchedEffect(Unit) { settle(false) }

        // Resize: the viewport height or the width changed under a live band. The list keeps its
        // index and offset while `contentPadding` and the line wrap change beneath them, so the
        // held position is stale (the first line cut or lost); recentre instantly, no glide. The
        // first composition is skipped: the entry settle above already runs there. Per phase,
        // whether a re-settle is the band's to make:
        //  - TRACKING (and every UNSYNCED text the listener has not dragged, which is the same
        //    claim: the band owns the position): re-settle. A dragged UNSYNCED text is left where
        //    the hand put it (`listenerScrolled`, set by the drag and cleared by every unsynced
        //    settle); a tap never sets it.
        //  - TOUCHED, SETTLING: a finger owns the list; moving it under the thumb is wrong. The
        //    settle's own guard then returns to TRACKING (a Follow, which settles at the new
        //    viewport) or starts the dwell.
        //  - DWELL, AWAIT_LINE: the listener has scrolled away and is reading; their place is
        //    theirs. The glide back that ends the dwell settles at the new viewport.
        //  - GLIDE_BACK: a glide is running; a second scroll would interrupt it. The glide's own
        //    one-frame correction reads the current viewport when it lands.
        var seenViewportPx by remember { mutableFloatStateOf(viewportPx) }
        var seenWidthPx by remember { mutableFloatStateOf(widthPx) }
        LaunchedEffect(viewportPx, widthPx) {
            if (viewportPx == seenViewportPx && widthPx == seenWidthPx) return@LaunchedEffect
            seenViewportPx = viewportPx
            seenWidthPx = widthPx
            val bandOwnsPosition = if (synced != null) machine.state.phase == VersePhase.TRACKING else !listenerScrolled
            if (bandOwnsPosition) recentreInstant()
        }
        // The drag that takes an UNSYNCED text off its rest. A tap emits no drag interaction. A drag
        // on a text that stands whole inside the window at rest (its measured extent no taller than
        // the viewport) marks nothing: such a text has no place of the listener's to keep, and
        // the next resize re-settles it whole instead of keeping a kept offset that cuts its first
        // line. Decided on the measured extent, never on the index the list reports.
        LaunchedEffect(listState) {
            listState.interactionSource.interactions.collect {
                if (it is DragInteraction.Start && contentExceedsViewport(listState.layoutInfo)) listenerScrolled = true
            }
        }

        // Tracking: a changed active index asks the machine to follow (or to retarget a glide).
        var lastActive by remember { mutableIntStateOf(activeFirst) }
        LaunchedEffect(activeFirst) {
            if (activeFirst != lastActive) {
                lastActive = activeFirst
                machine.dispatch(VerseEvent.ActiveIndexChanged)
            }
        }
        // A seek released on the slider: the listener has named a new place.
        var lastSeek by remember { mutableIntStateOf(seekReleaseCount) }
        LaunchedEffect(seekReleaseCount) {
            if (seekReleaseCount != lastSeek) {
                lastSeek = seekReleaseCount
                machine.dispatch(VerseEvent.SeekReleased)
            }
        }
        // The list's own settle: a fling's release is not its settle.
        LaunchedEffect(listState) {
            snapshotFlow { listState.isScrollInProgress }.collect { scrolling ->
                if (!scrolling) machine.dispatch(VerseEvent.ScrollSettled)
            }
        }

        val phase = machine.state.phase
        val mode = when {
            synced == null -> VerseAlphaMode.STATIC
            phase == VersePhase.TRACKING -> VerseAlphaMode.TRACKING
            else -> VerseAlphaMode.PAUSED
        }
        val floor by animateFloatAsState(
            targetValue = VerseAlpha.floor(mode),
            animationSpec = if (reduceMotion) snap() else tween(VerseTuning.BAND_FADE_MS),
            label = "verseFloor",
        )

        val base = MaterialTheme.typography.bodyLarge.copy(
            fontSize = fontSizeSp.sp,
            lineHeight = pitchDp.sp,
            color = SoftWhite,
            textAlign = TextAlign.Center,
            textDirection = TextDirection.Content,
            lineHeightStyle = LineHeightStyle(LineHeightStyle.Alignment.Center, LineHeightStyle.Trim.None),
        )
        val decay = rememberSplineBasedDecay<Float>()
        val fling = remember(decay) {
            BoundedFling(decay) {
                val visible = listState.layoutInfo.visibleItemsInfo
                val average = if (visible.isEmpty()) pitchPx else visible.sumOf { it.size }.toFloat() / visible.size
                max(viewportPx, VerseTuning.FLING_BOUND_LINES * average)
            }
        }

        CompositionLocalProvider(LocalOverscrollFactory provides null) {
            LazyColumn(
                state = listState,
                modifier = Modifier
                    .matchParentSize()
                    .pointerInput(machine, listState) {
                        awaitPointerEventScope {
                            while (true) {
                                awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                                machine.dispatch(VerseEvent.PointerDown)
                                do {
                                    val event = awaitPointerEvent(PointerEventPass.Initial)
                                } while (event.changes.any { it.pressed })
                                machine.dispatch(VerseEvent.PointerUp(scrolling = listState.isScrollInProgress))
                            }
                        }
                    },
                contentPadding = PaddingValues(vertical = halfPaddingDp),
                flingBehavior = fling,
            ) {
                itemsIndexed(lines, key = { index, _ -> index }) { index, line ->
                    if (line.text.isBlank()) {
                        // A blank line is still a logical line: it keeps one pitch of rest.
                        Spacer(Modifier.fillMaxWidth().height(pitchDp.dp))
                    } else {
                        val isActive by remember(index) {
                            derivedStateOf { synced != null && index in activeFirstState.value..activeLastState.value }
                        }
                        Text(
                            text = line.text,
                            style = base.copy(fontWeight = if (isActive) VerseTuning.ACTIVE_WEIGHT else VerseTuning.REST_WEIGHT),
                            modifier = Modifier
                                .fillMaxWidth()
                                .graphicsLayer {
                                    alpha = VerseAlpha.alpha(
                                        index, activeFirstState.value, activeLastState.value, floor, mode, compactAsymmetric,
                                    )
                                    // Only a line the window's edge cuts composites offscreen, so the mask below can fade its pixels there.
                                    compositingStrategy =
                                        if (!isActive && !edgeFadeOff && edgeZones(listState.layoutInfo, index, fadePx).isNotEmpty()) {
                                            CompositingStrategy.Offscreen
                                        } else {
                                            CompositingStrategy.Auto
                                        }
                                }
                                .drawWithContent {
                                    drawContent()
                                    if (isActive || edgeFadeOff) return@drawWithContent
                                    val zones = edgeZones(listState.layoutInfo, index, fadePx)
                                    for (zone in zones) drawEdgeMask(zone)
                                },
                        )
                    }
                }
            }
        }
    }
}

/** Test tag of the band's viewport. */
internal const val TAG_BAND = "verse-band"

/** The recomposition sites a harness may count ([VerseHarnessOptions.onRecompose]). */
internal const val SITE_OVERLAY = "overlay"
internal const val SITE_SLOT = "slot"
internal const val SITE_BAND = "band"
internal const val SITE_CONTENT = "content"

/**
 * A fling that stops once it has travelled [boundPx] (`max(one viewport, N logical
 * lines)`), so a 40-line text is reachable in a few flicks but a flick is never a teleport. The
 * rest is the stock decay.
 */
private class BoundedFling(
    private val decay: DecayAnimationSpec<Float>,
    private val boundPx: () -> Float,
) : FlingBehavior {
    override suspend fun ScrollScope.performFling(initialVelocity: Float): Float {
        if (abs(initialVelocity) <= 1f) return initialVelocity
        val bound = boundPx()
        var travelled = 0f
        var last = 0f
        var remaining = initialVelocity
        AnimationState(0f, initialVelocity).animateDecay(decay) {
            val delta = value - last
            val room = bound - travelled
            val consumed = scrollBy(delta.coerceIn(-room, room))
            last = value
            travelled += abs(consumed)
            remaining = velocity
            if (abs(delta - consumed) > 0.5f || travelled >= bound) cancelAnimation()
        }
        return if (travelled >= bound) 0f else remaining
    }
}

/**
 * The edge zones of logical line [index] from the list's last layout, in the line's own
 * coordinates. `visibleItemsInfo` holds the items standing in the half-viewport padding too, and its
 * offsets are measured from the content start, so a line's top inside the window is
 * `offset - viewportStartOffset` and the window is `viewportEndOffset - viewportStartOffset`. A line
 * the pass did not lay out has no zone.
 */
private fun edgeZones(info: LazyListLayoutInfo, index: Int, fadePx: Float): List<VerseAlpha.EdgeZone> {
    val item = info.visibleItemsInfo.firstOrNull { it.index == index } ?: return emptyList()
    return VerseAlpha.edgeZones(
        topPx = (item.offset - info.viewportStartOffset).toFloat(),
        heightPx = item.size.toFloat(),
        viewportPx = (info.viewportEndOffset - info.viewportStartOffset).toFloat(),
        fadePx = fadePx,
    )
}

/**
 * The mask over one edge zone's overlap with the line being drawn: a vertical gradient from
 * alpha 0 at the window's edge to 1 one depth inside, kept in by `DstIn` over the line's own
 * offscreen layer, so only the pixels inside the overlap change and each by its distance from the
 * edge. Only the alpha of the gradient matters to `DstIn`.
 */
private fun DrawScope.drawEdgeMask(zone: VerseAlpha.EdgeZone) {
    drawRect(
        brush = Brush.verticalGradient(
            0f to Color.White.copy(alpha = 0f),
            1f to Color.White,
            startY = zone.zeroY,
            endY = zone.fullY,
        ),
        topLeft = Offset(0f, zone.from),
        size = Size(size.width, zone.to - zone.from),
        blendMode = BlendMode.DstIn,
    )
}

/**
 * Does this column hold a place of the listener's worth keeping? Only when its measured
 * extent is taller than the window. A text that fits the window can still move under a drag,
 * within the half-viewport padding, but it has no position of the listener's to keep: the next
 * re-settle puts it back whole without cutting anything, which is exactly what the listener's-place
 * mark exists to prevent. The predicate is "extent > window" (every line laid out and their heights
 * summing to no more than the window means "fits") because the mark is set at `DragInteraction.Start`,
 * before any displacement exists to measure.
 */
private fun contentExceedsViewport(info: LazyListLayoutInfo): Boolean {
    val visible = info.visibleItemsInfo
    if (visible.size < info.totalItemsCount) return true
    return visible.sumOf { it.size } > info.viewportEndOffset - info.viewportStartOffset
}
