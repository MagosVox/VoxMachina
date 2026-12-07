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

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import coil3.compose.AsyncImage
import com.voxmachinaaudio.player.engine.queue.QueueDisplayEntry
import com.voxmachinaaudio.player.ui.theme.LocalTextContrastColors
import com.voxmachinaaudio.player.ui.theme.SoftWhite
import com.voxmachinaaudio.player.ui.theme.Auramite
import com.voxmachinaaudio.player.ui.theme.WarmWhiteAccent
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions
import sh.calvin.reorderable.ReorderableItem
import sh.calvin.reorderable.rememberReorderableLazyRowState
import kotlinx.coroutines.launch
import kotlin.math.roundToInt
import kotlin.math.sin

/** Edit-mode drift: amplitude and period of the slow mechanical sway (NOT an iOS wiggle).
 *  Affordance on the MOTION channel. */
private const val DRIFT_ANGLE_DEG = 2.5f
private const val DRIFT_PERIOD_MS = 1500

/** Edit-mode delete gate: a delete requires an upward flick faster than this (px/s),
 *  so a fumbled pickup that drifts upward before the long-press latches does not delete. */
private const val DELETE_FLICK_VELOCITY_PX_S = 1200f

/** Per-tile drift phase offset (radians) so tiles don't sway in lockstep. */
private const val DRIFT_PHASE_STAGGER_RAD = 0.7f

/**
 * Horizontal queue thumbnail rail for the NowPlaying queue browser.
 *
 * Two-mode gesture model:
 * - **Normal mode:** tap a tile = jump to it; quick **swipe-up** = remove it;
 *   horizontal drag = scroll the rail.
 * - **Edit mode** (entered by long-pressing a tile): non-current tiles do a slow
 *   mechanical drift (motion channel — Auramite glow stays reserved for the playing
 *   track); press-hold-then-drag reorders; swipe-up still removes; tap-to-jump is
 *   suppressed. Exit on back-button. Reorder is locked during the prewarm window
 *   ([reorderEnabled] == false), which also exits edit mode.
 *
 * The current track is the immovable anchor: it does not drift, cannot be picked up
 * (`longPressDraggableHandle(enabled = … && !isCurrent)` — never a drag source), and is
 * never a drop target — `ReorderableItem(enabled = !isCurrent)` removes its key from the
 * library's `reorderableKeys`, so the reorderable engine never selects it as a swap
 * target and instead glides a dragged tile PAST it to the far-side slot. (The model
 * guard rejecting a current-index endpoint remains as defense-in-depth.) This anchor
 * passage is what lets a history tile cross into the up-next tail.
 */
@Composable
fun QueueRail(
    displayOrder: List<QueueDisplayEntry>,
    currentDisplayIndex: Int,
    initialDisplayIndex: Int,
    onTrackTap: (rawIndex: Int) -> Unit,
    onTrackRemove: ((entryId: Long) -> Unit)? = null,
    onTrackMove: ((fromDisplay: Int, toDisplay: Int) -> Unit)? = null,
    reorderEnabled: Boolean = true,
    modifier: Modifier = Modifier,
) {
    // Centering must be computed against this composable's own measured CONTAINER
    // width, not the device's `LocalConfiguration.current.screenWidthDp`. Embedded
    // as the Library right pane, the device width overshoots the pane width and a
    // device-width read would pad content out past the pane edge.
    // `BoxWithConstraints.maxWidth` measures the actual render surface this rail is
    // laid out in, whatever that surface is (pane or full device width).
    //
    // In the standalone portrait NowPlaying tab this
    // rail's container IS the full device width (its caller's AnimatedVisibility
    // wraps it in `Modifier.fillMaxWidth()` with no competing pane divider), so
    // `maxWidth` there equals the device width exactly.
    BoxWithConstraints(modifier = modifier) {
    val containerWidthDp = maxWidth
    val itemWidth = LocalVoxDimensions.current.queueThumbnailWidth
    val contentPadding = ((containerWidthDp - itemWidth) / 2).coerceAtLeast(0.dp)
    val density = LocalDensity.current
    val contentPaddingPx = with(density) { contentPadding.roundToPx() }
    val haptics = LocalHapticFeedback.current

    var editMode by remember { mutableStateOf(false) }

    // Local mirror of the display order, mutated SYNCHRONOUSLY on reorder so the LazyRow
    // renders the new slot next frame (no snap-back during the engine round-trip).
    // Reconciled with the incoming snapshot whenever no drag is in flight.
    // Pattern transcribed from PlaylistDetailScreen.kt:444-521.
    val localOrder = remember { mutableStateListOf<QueueDisplayEntry>().apply { addAll(displayOrder) } }

    val listState = rememberLazyListState()
    val reorderState = rememberReorderableLazyRowState(listState) { from, to ->
        // Resolve via STABLE KEYS, not LazyListItemInfo.index (fast-drag hotfix —
        // multiple onMove callbacks fire before recomposition). Keys are "queue_<entryId>".
        val fromIdx = localOrder.indexOfFirst { "queue_${it.entryId}" == from.key }
        val toIdx = localOrder.indexOfFirst { "queue_${it.entryId}" == to.key }
        if (fromIdx in localOrder.indices && toIdx in localOrder.indices) {
            localOrder.add(toIdx, localOrder.removeAt(fromIdx))
            // Display-space move (fromIdx/toIdx ARE display indices). Model uses
            // removeAt(from)/add(to) with `to` direct — pass through unchanged.
            onTrackMove?.invoke(fromIdx, toIdx)
        }
    }

    // Reconcile the mirror with the authoritative snapshot when no drag is in flight.
    // Single equality-guarded reconciler (mirrors PlaylistDetailScreen.kt:502-521): the
    // `localOrder != displayOrder` guard avoids the redundant clear/addAll flash on every
    // settle, and keying on (displayOrder, isAnyItemDragging) reconciles both when a fresh
    // snapshot arrives AND on the drag-settle edge — without a stale-closure second effect.
    LaunchedEffect(displayOrder, reorderState.isAnyItemDragging) {
        if (!reorderState.isAnyItemDragging && localOrder.toList() != displayOrder) {
            localOrder.clear()
            localOrder.addAll(displayOrder)
        }
    }

    // Prewarm-window lock exits edit mode (I9). Drift settles; rail dims via itemAlpha.
    LaunchedEffect(reorderEnabled) { if (!reorderEnabled) editMode = false }

    // Back-button exits edit mode.
    BackHandler(enabled = editMode) { editMode = false }

    // scrollToItem(N, scrollOffset = contentPaddingPx) places item N near the left of the
    // visible rail, with preceding items trailing off to the left.
    LaunchedEffect(Unit) {
        listState.scrollToItem(
            index = initialDisplayIndex,
            scrollOffset = contentPaddingPx,
        )
    }

    // Single rail-level drift clock — each tile offsets its phase by index (I10).
    val driftTransition = rememberInfiniteTransition(label = "queueDrift")
    val driftPhase by driftTransition.animateFloat(
        initialValue = 0f,
        targetValue = (2f * Math.PI).toFloat(),
        animationSpec = infiniteRepeatable(
            tween(DRIFT_PERIOD_MS, easing = LinearEasing),
            RepeatMode.Restart,
        ),
        label = "queueDriftPhase",
    )

    // Identity of the playing track survives local reordering (positions shift, entryId
    // does not). The anchor is matched by entryId, never by index.
    val currentEntryId = displayOrder.getOrNull(currentDisplayIndex)?.entryId

    LazyRow(
        state = listState,
        modifier = Modifier.fillMaxWidth(),
        contentPadding = PaddingValues(horizontal = contentPadding),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        itemsIndexed(
            items = localOrder,
            key = { _, entry -> "queue_${entry.entryId}" },
        ) { index, entry ->
            val isCurrent = entry.entryId == currentEntryId
            // Anchor exclusion: `enabled = !isCurrent`
            // drops the now-playing tile's key from the library's `reorderableKeys`, so it
            // is never a swap target. A dragged history tile glides PAST the anchor to the
            // up-next tail instead of trying to swap onto it — without this, every
            // cross-anchor onMove targets the current index, the model guard rejects it,
            // mirror and model desync, and the cross snaps back.
            ReorderableItem(reorderState, key = "queue_${entry.entryId}", enabled = !isCurrent) { isDragging ->
                // Per-item drift phase offset so tiles don't sway in lockstep.
                val phase = driftPhase + index * DRIFT_PHASE_STAGGER_RAD
                val driftDeg =
                    if (editMode && !isCurrent && !isDragging) sin(phase) * DRIFT_ANGLE_DEG else 0f

                QueueRailItem(
                    entry = entry,
                    published = displayOrder,
                    isCurrent = isCurrent,
                    isDragging = isDragging,
                    driftDeg = driftDeg,
                    dimmed = editMode && !reorderEnabled,
                    editMode = editMode,
                    onTap = { if (!editMode) onTrackTap(entry.rawIndex) },
                    onRemove = if (onTrackRemove != null) {
                        // Identity-targeted delete — entryId, not the (reorder-stale) rawIndex.
                        { onTrackRemove(entry.entryId) }
                    } else null,
                    // Whole-tile long-press pickup. Enters edit mode + haptic on grab.
                    // Locked during the prewarm window (reorderEnabled == false).
                    dragHandle = if (onTrackMove != null) {
                        // Anchor exclusion (I3): the current tile is not draggable at the UI
                        // layer either — no false haptic + snap-back on a press that the model
                        // guard would reject anyway.
                        Modifier.longPressDraggableHandle(
                            enabled = reorderEnabled && !isCurrent,
                            onDragStarted = {
                                editMode = true
                                haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                            },
                        )
                    } else Modifier,
                    modifier = Modifier
                        .animateItem()
                        .zIndex(if (isDragging) 1f else 0f),
                )
            }
        }
    }
    }
}

@Composable
private fun QueueRailItem(
    entry: QueueDisplayEntry,
    published: List<QueueDisplayEntry>,
    isCurrent: Boolean,
    isDragging: Boolean,
    driftDeg: Float,
    dimmed: Boolean,
    editMode: Boolean,
    onTap: () -> Unit,
    onRemove: (() -> Unit)?,
    dragHandle: Modifier,
    modifier: Modifier = Modifier,
) {
    val voxDims = LocalVoxDimensions.current
    val glowAlpha by animateFloatAsState(
        targetValue = if (isCurrent) 1f else 0f,
        animationSpec = tween(400, easing = FastOutSlowInEasing),
        label = "queueGlow",
    )

    // Breathing pulse for the radial glow on current track
    val glowPulse = if (isCurrent) {
        val infinite = rememberInfiniteTransition(label = "glowPulse")
        val pulse by infinite.animateFloat(
            initialValue = 0.5f, targetValue = 0.8f,
            animationSpec = infiniteRepeatable(
                tween(2000, easing = FastOutSlowInEasing), RepeatMode.Reverse,
            ),
            label = "glowPulseAlpha",
        )
        pulse
    } else 0f

    // Swipe-up-to-remove state (retained in both modes; reorder rides on long-press).
    val dragOffsetY = remember { Animatable(0f) }
    val scope = rememberCoroutineScope()
    val dismissThreshold = with(LocalDensity.current) { 60.dp.toPx() }
    // A swipe-remove is valid only against the snapshot it was made on. It
    // is remembered as that published list instance and holds while that instance is the one rendered, or while the
    // newer published list no longer holds this exact entry (the removal landed; the tile stays gone until the mirror
    // reconciles, so no flash-back). A removal the stale-rail guard dropped (a pick's or a removal's cut still
    // pending, whose load epoch bump leaves a removal's queue with the same entry ids) never landed, so its tile must
    // not stay hidden: a republish that still holds this exact entry lifts the dismissal and the tile returns in place
    // (its swipe offset reset).
    val latestPublished by rememberUpdatedState(published)
    var dismissedOn by remember { mutableStateOf<List<QueueDisplayEntry>?>(null) }
    val dismissed = dismissedOn?.let { it === published || published.none { shown -> shown == entry } } ?: false
    // The dismissal has lapsed but the cleanup below has not yet run: this very composition already draws the tile at
    // rest (offset 0, no drag fade), so the stale -2x-threshold / faded frame is never drawn before the snap.
    val lapsed = dismissedOn != null && !dismissed
    LaunchedEffect(dismissed, dismissedOn) {
        if (dismissedOn != null && !dismissed) {
            dismissedOn = null
            dragOffsetY.snapTo(0f)
        }
    }
    // Directional lock: only engage vertical drag after initial movement is
    // primarily vertical. Prevents triggering during horizontal rail scrolling.
    var dragLocked by remember { mutableStateOf(false) }
    var dragDecided by remember { mutableStateOf(false) }
    // Velocity for the edit-mode delete gate: in edit mode a delete requires a deliberate
    // fast upward flick (not a slow drag-up), so a fumbled pickup doesn't delete a track.
    val velocityTracker = remember { VelocityTracker() }

    // Derived alpha: fade out as item drags up
    val dragFraction = if (lapsed) 0f else (-dragOffsetY.value / dismissThreshold).coerceIn(0f, 1f)
    val baseAlpha = if (dimmed) 0.5f else 1f
    val itemAlpha = baseAlpha * (1f - dragFraction * 0.7f)

    // Removed — LazyRow animateItem handles gap fill. The dismissal lapses (and the tile reappears in place, drawn at
    // rest via `lapsed`) when the republished queue still holds this entry, i.e. the removal never landed.
    if (dismissed) return

    Column(
        modifier = modifier
            .width(voxDims.queueThumbnailWidth)
            .graphicsLayer { rotationZ = driftDeg }
            .offset { IntOffset(0, if (lapsed) 0 else dragOffsetY.value.roundToInt()) }
            .alpha(itemAlpha)
            .then(dragHandle)
            .clickable { onTap() }
            .then(
                if (onRemove != null) Modifier.pointerInput(entry.rawIndex) {
                    detectVerticalDragGestures(
                        onDragStart = {
                            dragLocked = false
                            dragDecided = false
                            velocityTracker.resetTracking()
                        },
                        onDragEnd = {
                            // Normal mode: displacement past threshold deletes. Edit mode:
                            // ALSO require a fast upward flick (anti-accidental-delete on a
                            // fumbled pickup). Velocity in px/s; upward is negative.
                            val flickFast =
                                velocityTracker.calculateVelocity().y < -DELETE_FLICK_VELOCITY_PX_S
                            if (dragLocked && dragOffsetY.value < -dismissThreshold &&
                                (!editMode || flickFast)
                            ) {
                                scope.launch {
                                    dragOffsetY.animateTo(
                                        -dismissThreshold * 2,
                                        tween(150, easing = FastOutSlowInEasing),
                                    )
                                    dismissedOn = latestPublished
                                    onRemove()
                                }
                            } else {
                                scope.launch {
                                    dragOffsetY.animateTo(0f, spring(dampingRatio = 0.6f))
                                }
                            }
                            dragLocked = false
                            dragDecided = false
                        },
                        onDragCancel = {
                            scope.launch { dragOffsetY.animateTo(0f, spring(dampingRatio = 0.6f)) }
                            dragLocked = false
                            dragDecided = false
                        },
                    ) { change, dragAmount ->
                        velocityTracker.addPosition(change.uptimeMillis, change.position)
                        // Directional lock: decide on first significant movement.
                        // Only engage if initial drag is primarily upward.
                        if (!dragDecided) {
                            val absX = kotlin.math.abs(change.position.x - change.previousPosition.x)
                            val absY = kotlin.math.abs(dragAmount)
                            if (absY > 8f || absX > 8f) {
                                dragDecided = true
                                dragLocked = absY > absX && dragAmount < 0f
                            }
                        }
                        if (dragLocked) {
                            val newOffset = (dragOffsetY.value + dragAmount).coerceAtMost(0f)
                            scope.launch { dragOffsetY.snapTo(newOffset) }
                        }
                    }
                } else Modifier
            ),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        // Thumbnail with animated radial glow on current track.
        Box(
            modifier = Modifier
                .size(voxDims.queueThumbnailWidth - 8.dp)
                .then(
                    if (glowAlpha > 0f) Modifier.drawBehind {
                        val glowRadius = size.minDimension * 0.75f
                        val center = Offset(size.width / 2f, size.height / 2f)
                        drawCircle(
                            brush = Brush.radialGradient(
                                listOf(
                                    Auramite.copy(alpha = glowPulse * glowAlpha),
                                    Color.Transparent,
                                ),
                                center = center,
                                radius = glowRadius,
                            ),
                            radius = glowRadius,
                            center = center,
                        )
                    } else Modifier
                )
                .then(
                    // Lifted-tile tint while dragging — WarmWhiteAccent, never Auramite.
                    if (isDragging) Modifier.drawBehind {
                        drawRect(color = WarmWhiteAccent.copy(alpha = 0.15f))
                    } else Modifier
                )
                .clip(RoundedCornerShape(8.dp)),
            contentAlignment = Alignment.Center,
        ) {
            if (entry.request.albumArtUri != null) {
                var loadFailed by remember { mutableStateOf(false) }
                if (!loadFailed) {
                    AsyncImage(
                        model = entry.request.albumArtUri,
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize(),
                        onError = { loadFailed = true },
                    )
                } else {
                    VinylGroovePlaceholder(
                        modifier = Modifier.fillMaxSize(),
                        cornerRadius = 0f,
                        intensity = 0.40f,
                    )
                }
            } else {
                VinylGroovePlaceholder(
                    modifier = Modifier.fillMaxSize(),
                    cornerRadius = 0f,
                    intensity = 0.40f,
                )
            }
        }

        Spacer(modifier = Modifier.height(4.dp))

        // Title
        Text(
            text = entry.request.displayName,
            style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
            color = if (isCurrent) SoftWhite else LocalTextContrastColors.current.lead,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center,
            modifier = Modifier.width(voxDims.queueThumbnailWidth),
        )

        // Artist
        val artist = entry.request.artist
        if (!artist.isNullOrEmpty()) {
            Text(
                text = artist,
                style = MaterialTheme.typography.labelSmall.copy(fontSize = 9.sp),
                color = LocalTextContrastColors.current.secondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Center,
                modifier = Modifier.width(voxDims.queueThumbnailWidth),
            )
        }
    }
}
