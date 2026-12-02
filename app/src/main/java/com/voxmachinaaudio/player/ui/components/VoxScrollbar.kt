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

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.verticalDrag
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp
import com.voxmachinaaudio.player.ui.theme.SoftWhite
import kotlinx.coroutines.launch

// ── VoxScrollbar — canonical vertical-scroll chrome for Vox surfaces ──────────
//
// Public surface:
//
//   - Modifier.verticalScrollbar(state: ScrollState, interactive = false)
//   - Modifier.lazyVerticalScrollbar(state: LazyListState, grabState = null)
//   - @Composable BoxScope.LazyVerticalScrollbarOverlay(state, grabState)
//
// The two modifiers render a draw-only position indicator at the right edge of
// the composable they decorate. The `BoxScope.LazyVerticalScrollbarOverlay`
// composable adds an interactive 48dp-wide sibling Box at `Alignment.CenterEnd`
// of the parent Box, providing draggable scrub for the manual-playlist
// surface. Architectural pattern:
//
//   1. Caller hoists `val isGrabbing = remember { mutableStateOf(false) }`.
//   2. Caller applies `.lazyVerticalScrollbar(state, grabState = isGrabbing)`
//      to the LazyColumn's modifier — the modifier reads `isGrabbing` to
//      switch thumb alpha between 0.50f (idle) and 0.70f (active grab).
//   3. Caller conditionally renders `LazyVerticalScrollbarOverlay(state,
//      isGrabbing)` as a sibling Box at the parent's `Alignment.CenterEnd`
//      — owns the pointer-input chain, writes `isGrabbing`, dispatches
//      `state.scrollToItem(...)`.
//
// The sibling-overlay separation is load-bearing for gesture orthogonality
// with `sh.calvin.reorderable`: the library's column-level gesture interceptor
// lives on the LazyColumn's modifier chain, so right-edge touches that land on
// the sibling overlay never reach the reorderable handler. Without this
// separation, the scrollbar's pointer-input would compete with the library
// for the same modifier chain.
//
// WHY the overlay is a separate composable: a Modifier extension cannot render a
// sibling composable, and the modifier+overlay coupling needs shared state. So the
// modifier draws (reading optional grab-state for alpha) and a separate composable
// renders the gesture overlay. The `interactive` parameter on the ScrollState
// variant is reserved for future use (throws on true).
//
// ── Canonical visual contract ─────────────────────────────────────────────────
//
//   barWidth   = 4.dp     (sub-bucket sentinel — see rationale below)
//   rightInset = 4.dp     (sub-bucket sentinel — see rationale below)
//   track      = SoftWhite at alpha 0.15f
//   thumb idle = SoftWhite at alpha 0.50f
//   thumb grab = SoftWhite at alpha 0.70f  (when grabState non-null and true)
//   shape      = rounded-rect, CornerRadius(barWidth / 2f) — capsule ends
//
// Auto-hide gate: drawn only when `visibleItems.size < totalCount` (LazyList
// variant) or `state.maxValue > 0` (ScrollState variant). Short lists that
// fit the viewport render no chrome.
//
// ── Sub-bucket sentinel rationale ───────────────────────────────────────────
//
// Scrollbar visual mass is a hairline-ornament tier alongside the lux
// underline (1.dp) and the auramite border stroke (1.dp), too small to
// bucket via voxDims.spacer* tokens which start at 6.dp. The 4.dp barWidth
// is bucket-universal — it does NOT scale across VoxScreenClass, because
// the bar is an ornament whose visual weight should read identically on
// Compact / Regular / Large; bucketing it would introduce screen-class
// asymmetry on a fixed-purpose element.
//
// The 4.dp rightInset clears any container border (e.g., a 1.dp auramite
// stroke drawn on top of children via Modifier.border at the panel root)
// plus a small visual gap so the bar reads as floating inside its container
// rather than touching the edge. Below all voxDims.spacer* floors; justified
// as a sub-bucket sentinel for "barely past the border."
//
// The 0.05f thumb-height minimum coercion (LazyList variant) prevents the
// thumb from vanishing on very-long lists where the proportional height
// would be sub-pixel — readability floor for the affordance.

private val BAR_WIDTH_DP = 4.dp
private val RIGHT_INSET_DP = 4.dp
private val OVERLAY_HIT_ZONE_DP = 48.dp
private const val TRACK_ALPHA = 0.15f
private const val THUMB_IDLE_ALPHA = 0.50f
private const val THUMB_GRAB_ALPHA = 0.70f

/**
 * Draws a vertical position-indicator scrollbar at the right edge of a
 * `verticalScroll`-backed composable (ScrollState).
 *
 * Visual contract per VoxScrollbar.kt module KDoc. Auto-hides when
 * `state.maxValue == 0` (no overflow).
 *
 * @param state the [ScrollState] driving the scrollbar's position.
 * @param interactive RESERVED — passing `true` currently throws
 *   [NotImplementedError]. A future feature (e.g., Codex Machina scrub) will
 *   implement the interactive ScrollState path when a ScrollState-backed
 *   surface needs draggable scrub.
 * @param alpha opacity multiplier applied to BOTH track and thumb, coerced to
 *   `[0, 1]` (default `1f` — full canonical weight). Lets a host surface fade
 *   the bar in/out **in sync with its own reveal/exit animation** rather than
 *   hard-toggling it: e.g. the Pressing Sheet passes `alpha = revealProgress`
 *   so the bar fades with the clip-reveal instead of popping in at completion.
 *   At `alpha == 0f` the
 *   bar is not drawn at all.
 */
fun Modifier.verticalScrollbar(
    state: ScrollState,
    interactive: Boolean = false,
    alpha: Float = 1f,
): Modifier {
    if (interactive) {
        throw NotImplementedError(
            "Interactive ScrollState scrollbar is not implemented. " +
                "The lazyVerticalScrollbar(LazyListState) variant implements " +
                "interactive scrub; the " +
                "ScrollState analog is RESERVED — implement when a " +
                "ScrollState-backed surface (e.g., Codex Machina scrub) needs it."
        )
    }
    return this.drawWithContent {
        drawContent()
        if (state.maxValue <= 0) return@drawWithContent
        val a = alpha.coerceIn(0f, 1f)
        if (a <= 0f) return@drawWithContent
        val barWidth = BAR_WIDTH_DP.toPx()
        val rightInset = RIGHT_INSET_DP.toPx()
        val totalPx = size.height + state.maxValue
        val thumbH = size.height * (size.height / totalPx)
        val thumbY = size.height * (state.value.toFloat() / totalPx)
        val x = size.width - barWidth - rightInset
        drawRoundRect(
            color = SoftWhite.copy(alpha = TRACK_ALPHA * a),
            topLeft = Offset(x, 0f),
            size = Size(barWidth, size.height),
            cornerRadius = CornerRadius(barWidth / 2f),
        )
        drawRoundRect(
            color = SoftWhite.copy(alpha = THUMB_IDLE_ALPHA * a),
            topLeft = Offset(x, thumbY),
            size = Size(barWidth, thumbH),
            cornerRadius = CornerRadius(barWidth / 2f),
        )
    }
}

/**
 * Draws a vertical position-indicator scrollbar at the right edge of a
 * `LazyColumn` (LazyListState).
 *
 * Visual contract per VoxScrollbar.kt module KDoc. Auto-hides when the
 * list fits the viewport (`visibleItems.size >= totalCount` — note `>=`
 * correctly suppresses on exact-fit and under-fit).
 *
 * Math: thumb position and size are derived from `averageItemSize` over
 * the currently-visible items × scrollOffset; this assumes roughly uniform
 * row heights. For non-uniform rows the thumb drifts by a few pixels —
 * acceptable for a position-indicator role.
 *
 * @param state the [LazyListState] driving the scrollbar's position.
 * @param grabState OPTIONAL — when non-null, the thumb alpha steps from
 *   0.50f (idle) to 0.70f (active grab) based on `grabState.value`. Pair
 *   with [LazyVerticalScrollbarOverlay] for the manual-playlist scrub
 *   surface: caller hoists a `MutableState<Boolean>`, passes it here for
 *   visual binding, and passes it to the overlay composable for gesture
 *   binding. When null, thumb stays at 0.50f always (legacy draw-only
 *   call-site behavior).
 */
fun Modifier.lazyVerticalScrollbar(
    state: LazyListState,
    grabState: State<Boolean>? = null,
): Modifier {
    return this.drawWithContent {
        drawContent()
        val layoutInfo = state.layoutInfo
        val totalCount = layoutInfo.totalItemsCount
        if (totalCount <= 0) return@drawWithContent
        val visibleItems = layoutInfo.visibleItemsInfo
        if (visibleItems.isEmpty()) return@drawWithContent
        // No overflow: skip scrollbar. >= correctly suppresses on
        // exact-fit (visibleCount == totalCount) and under-fit.
        if (visibleItems.size >= totalCount) return@drawWithContent

        val barWidth = BAR_WIDTH_DP.toPx()
        val rightInset = RIGHT_INSET_DP.toPx()
        val averageItemSize = visibleItems.sumOf { it.size }.toFloat() / visibleItems.size
        if (averageItemSize <= 0f) return@drawWithContent
        val totalContentPx = totalCount * averageItemSize
        val viewportPx = size.height
        val thumbHeightPx = (viewportPx / totalContentPx).coerceIn(0.05f, 1f) * viewportPx
        val firstVisibleIndex = state.firstVisibleItemIndex
        val firstVisibleOffset = state.firstVisibleItemScrollOffset
        val scrollOffsetPx = firstVisibleIndex * averageItemSize + firstVisibleOffset
        val thumbYPx = (scrollOffsetPx / totalContentPx) * viewportPx
        val x = size.width - barWidth - rightInset

        val thumbAlpha = if (grabState?.value == true) THUMB_GRAB_ALPHA else THUMB_IDLE_ALPHA

        drawRoundRect(
            color = SoftWhite.copy(alpha = TRACK_ALPHA),
            topLeft = Offset(x, 0f),
            size = Size(barWidth, viewportPx),
            cornerRadius = CornerRadius(barWidth / 2f),
        )
        drawRoundRect(
            color = SoftWhite.copy(alpha = thumbAlpha),
            topLeft = Offset(x, thumbYPx),
            size = Size(barWidth, thumbHeightPx),
            cornerRadius = CornerRadius(barWidth / 2f),
        )
    }
}

/**
 * Renders a 48dp-wide invisible gesture-handling sibling Box at
 * `Alignment.CenterEnd` of the surrounding Box, providing interactive
 * drag-scrub for a LazyColumn.
 *
 * Architectural pattern (load-bearing — see VoxScrollbar.kt module KDoc):
 *
 *   1. Caller hoists `val isGrabbing = remember { mutableStateOf(false) }`.
 *   2. LazyColumn modifier: `.lazyVerticalScrollbar(state, grabState = isGrabbing)`
 *      — modifier reads `isGrabbing` for thumb-alpha switch.
 *   3. Sibling at `Alignment.CenterEnd` of the same parent Box:
 *      `LazyVerticalScrollbarOverlay(state, isGrabbing)` — owns the pointer
 *      chain, writes `isGrabbing`, dispatches `scrollToItem`.
 *
 * The sibling-overlay placement isolates the scrollbar's pointer-input from
 * any modifier-chain-level gesture interceptor on the LazyColumn (e.g.,
 * `sh.calvin.reorderable`'s drag interceptor). The reorderable library
 * cannot intercept touches that land on the sibling Box.
 *
 * Gesture math (absolute-position mapping, thumb-center-tracks-finger —
 * load-bearing):
 *   - Clamp finger Y to `[thumbHeight/2, viewport - thumbHeight/2]` (the
 *     thumb's physical range of motion centers).
 *   - `fraction = (fingerYClamped - thumbHeight/2) / (viewport - thumbHeight)`
 *     — finger's position WITHIN the thumb's range of motion.
 *   - `targetOffsetPx = fraction * (totalContent - viewport)` — scroll
 *     offset that places the thumb center at the clamped finger Y. This
 *     keeps the thumb glued to the finger throughout the gesture (a naive
 *     `(fingerY / viewport) * (total - viewport)` linear mapping diverges from the
 *     draw convention by ±thumbHeight/2 at intermediate positions).
 *   - Invert via `averageItemSize`: `targetItem = (targetOffsetPx /
 *     averageItemSize).toInt().coerceIn(0, totalCount - 1)`,
 *     `withinItem = (targetOffsetPx % averageItemSize).toInt().coerceAtLeast(0)`
 *   - Dispatch `scope.launch { state.scrollToItem(targetItem, withinItem) }` —
 *     absolute, idempotent, MutatorMutex-serialized; each 60Hz launch sets
 *     an absolute target so queued launches under rapid bidirectional scrub
 *     don't fight each other (vs `scrollBy(delta)` which would race).
 *
 * Guards (load-bearing):
 *   - `if (visibleItems.isEmpty() || totalCount <= 0 || viewportPx <= 0f) return`
 *     before computing averageItemSize. The `averageItemSize <= 0f` check is
 *     insufficient on its own (NaN <= 0f is false under IEEE 754).
 *   - Retain `if (averageItemSize <= 0f) return` AFTER the upstream guard
 *     as belt-and-suspenders (mid-measure pass; degenerate Spacer-only state).
 *
 * `isGrabbing` reset (load-bearing — empty-list visual-stuck bug):
 *   - Pattern: `isGrabbing.value = true; try { verticalDrag(...) { ... } }
 *     finally { isGrabbing.value = false }`. The `value = true` assignment
 *     fires BEFORE the `try` (single-bytecode boundary) so any cancellation
 *     after that point lands in `finally`. Without `finally`, an early-return
 *     path inside `verticalDrag` (e.g., guard fires after `awaitFirstDown`
 *     set `isGrabbing=true`) leaves the thumb stuck at 0.70f alpha
 *     indefinitely.
 *
 * @param state the [LazyListState] to scroll; same instance passed to the
 *   companion [lazyVerticalScrollbar] modifier.
 * @param isGrabbing the shared `MutableState<Boolean>` hoisted at the caller
 *   — written here on drag start/end; read by the modifier for thumb alpha.
 */
@Composable
fun BoxScope.LazyVerticalScrollbarOverlay(
    state: LazyListState,
    isGrabbing: MutableState<Boolean>,
) {
    val scope = rememberCoroutineScope()
    Box(
        modifier = Modifier
            .width(OVERLAY_HIT_ZONE_DP)
            .fillMaxHeight()
            .align(Alignment.CenterEnd)
            .pointerInput(state) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    down.consume()
                    isGrabbing.value = true
                    try {
                        // Initial scroll on touch-down (so a tap, not a drag,
                        // also scrubs to the tapped position).
                        dispatchScrollToFinger(state, scope, down)
                        verticalDrag(down.id) { change ->
                            change.consume()
                            dispatchScrollToFinger(state, scope, change)
                        }
                    } finally {
                        isGrabbing.value = false
                    }
                }
            },
    )
}

/**
 * Compute absolute scroll target from current finger Y and dispatch via
 * `scrollToItem(index, withinItem)`. See [LazyVerticalScrollbarOverlay] KDoc
 * for the load-bearing rationale (absolute-idempotent under rapid scrub).
 *
 * **Thumb-center-tracks-finger math:**
 * the draw convention positions `thumbTop = (scrollOffsetPx / totalContentPx) * viewportPx`
 * over the range `[0, viewport - thumbHeight]`. A naive
 * `targetOffsetPx = (fingerY / viewportPx) * (totalContent - viewport)` mapping
 * (linear over `[0, viewport]`) would leave the thumb center lagging the
 * finger by up to ±thumbHeight/2 at intermediate positions (matches at top,
 * center, and bottom; diverges at quartiles). To keep the thumb center
 * GLUED to the finger throughout the gesture, we:
 *   1. Compute thumbHeightPx exactly as the draw path does.
 *   2. Clamp finger Y to `[thumbHeight/2, viewport - thumbHeight/2]` — the
 *      finger cannot move the thumb beyond where the thumb can physically
 *      sit (its top edge ≥ 0, its bottom edge ≤ viewport).
 *   3. Map the clamped finger via `fraction = (fingerY - thumbHeight/2) /
 *      (viewport - thumbHeight)` — i.e., the finger's position WITHIN the
 *      thumb's range of motion.
 *   4. `targetOffsetPx = fraction * (totalContent - viewport)` — scroll
 *      offset that places the thumb center at the clamped finger Y.
 *
 * Guards:
 *   - `viewportPx <= 0` (pre-layout pointer event): early return.
 *   - `visibleItems.isEmpty() || totalCount <= 0` (empty list): early return.
 *   - `averageItemSize <= 0f` (mid-measure or degenerate): early return
 *     (belt-and-suspenders; the upstream empty-list guard cannot catch
 *     NaN-from-zero-division-by-non-empty-but-zero-sized cases).
 *   - `viewportPx <= thumbHeightPx` (thumb fills viewport — no scroll
 *     range): early return (degenerate; division by zero in fraction).
 */
private fun androidx.compose.ui.input.pointer.PointerInputScope.dispatchScrollToFinger(
    state: LazyListState,
    scope: kotlinx.coroutines.CoroutineScope,
    change: PointerInputChange,
) {
    val viewportPx = size.height.toFloat()
    if (viewportPx <= 0f) return
    val layoutInfo = state.layoutInfo
    val totalCount = layoutInfo.totalItemsCount
    if (totalCount <= 0) return
    val visibleItems = layoutInfo.visibleItemsInfo
    if (visibleItems.isEmpty()) return
    val averageItemSize = visibleItems.sumOf { it.size }.toFloat() / visibleItems.size
    if (averageItemSize <= 0f) return
    val totalContentPx = totalCount * averageItemSize
    val thumbHeightPx = (viewportPx / totalContentPx).coerceIn(0.05f, 1f) * viewportPx
    val thumbRangePx = viewportPx - thumbHeightPx
    if (thumbRangePx <= 0f) return
    val fingerYClamped = change.position.y.coerceIn(thumbHeightPx / 2f, viewportPx - thumbHeightPx / 2f)
    val fraction = (fingerYClamped - thumbHeightPx / 2f) / thumbRangePx
    val targetOffsetPx = fraction * (totalContentPx - viewportPx)
    val targetItem = (targetOffsetPx / averageItemSize).toInt().coerceIn(0, totalCount - 1)
    val withinItem = (targetOffsetPx % averageItemSize).toInt().coerceAtLeast(0)
    scope.launch { state.scrollToItem(targetItem, withinItem) }
}
