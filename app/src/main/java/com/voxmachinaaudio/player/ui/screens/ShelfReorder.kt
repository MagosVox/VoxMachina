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

package com.voxmachinaaudio.player.ui.screens

import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.VisibilityThreshold
import androidx.compose.animation.core.spring
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.lazy.LazyItemScope
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.unit.IntOffset
import com.voxmachinaaudio.player.data.ShelfOrderSettle
import com.voxmachinaaudio.player.data.ShelfWindow
import kotlinx.coroutines.delay
import sh.calvin.reorderable.DragGestureDetector

/**
 * The two groups of reorderable cards on the Playlists tab: the manual playlists above,
 * the folder playlists below. A card moves only inside its own group.
 */
internal enum class ShelfGroup { FOLDER, MANUAL }

private const val FOLDER_KEY_PREFIX = "rooted:"

/**
 * The LazyColumn key of the card [id] of [group]. A folder card's key has always been prefixed, so the two groups
 * can never collide; a manual card's key is its id.
 */
internal fun shelfKey(group: ShelfGroup, id: String): String =
    if (group == ShelfGroup.FOLDER) FOLDER_KEY_PREFIX + id else id

/** A move inside one [group], as indices into that group's id order. */
internal data class ShelfMove(val group: ShelfGroup, val from: Int, val to: Int)

/**
 * The model layer of the confinement (lock §5.1.2, I-AS-1): the move the library asks for, mapped BY KEY (never by
 * absolute LazyColumn index) onto the id order of the group the dragged card belongs to, or null when it is refused.
 * Refused: a dragged key in no group (the SMART header, the BIT-PERFECT card, the Augury shelf, a divider), a target
 * key in the OTHER group or in no group, and a target that is the dragged card itself. This holds even if the visual
 * exclusion (`ReorderableItem(enabled = false)` on the other group) lags a frame. [folder] and [manual] are the ids
 * each group shows now, in order.
 */
internal fun resolveShelfMove(fromKey: Any?, toKey: Any?, folder: List<String>, manual: List<String>): ShelfMove? {
    val from = fromKey as? String ?: return null
    val to = toKey as? String ?: return null
    for ((group, ids) in listOf(ShelfGroup.FOLDER to folder, ShelfGroup.MANUAL to manual)) {
        val fromIndex = ids.indexOfFirst { shelfKey(group, it) == from }
        if (fromIndex < 0) continue
        val toIndex = ids.indexOfFirst { shelfKey(group, it) == to }
        return if (toIndex < 0 || toIndex == fromIndex) null else ShelfMove(group, fromIndex, toIndex)
    }
    return null
}

/**
 * One group's reorder state on the Playlists tab. The group shows the STORE's order
 * (what it has always shown) except while a drag is in progress or its pending-order window is open: then it shows
 * the id-keyed [mirror], which the drag moves synchronously and which holds the settled order until the store
 * shows it. So at rest nothing here stands between the store and the cards, and the reconcile
 * needs no effect: a card created during a drag joins when the group stops showing the mirror.
 */
@Stable
internal class ShelfGroupState {
    /** The ids the group shows while [frozen] or while [window] is open; seeded from the store at the first freeze. */
    val mirror = mutableStateListOf<String>()

    /** True from a drag's start (its first move, or the library's drag state) to its settle edge. */
    var frozen by mutableStateOf(false)

    /** The pending-order window (lock §5.1.6); null when none. Written only through `ShelfOrderSettle`. */
    var window by mutableStateOf<ShelfWindow?>(null)

    /** The settle edge of this group's drags, over card ids. */
    val tracker = DragSettleTracker<String>()

    /** Lock §5.1.7: while the window is open this group's DRAG and SWIPE are inert (composed, never removed). */
    val busy: Boolean get() = window != null

    /** The ids the group shows now, given the store's order [store]. */
    fun shown(store: List<String>): List<String> = if (frozen || window != null) mirror else store

    /** Starts holding the group's order: the mirror is seeded from [store] unless it already holds one. Idempotent. */
    fun freeze(store: List<String>) {
        if (!frozen && window == null) {
            mirror.clear()
            mirror.addAll(store)
        }
        frozen = true
    }
}

/**
 * Closes the group's window when the store's flow ticks (lock §5.1.6; `ShelfOrderSettle.ticked`). Keyed on the
 * window, the store order and the store's readability, so a window opened over an order the store already shows,
 * and a store that stops being readable, are both seen.
 */
@Composable
internal fun ShelfWindowTick(group: ShelfGroupState, storeOrder: List<String>, readable: Boolean) {
    LaunchedEffect(group.window, storeOrder, readable) {
        group.window = ShelfOrderSettle.ticked(group.window, storeOrder, readable)
    }
}

/** The spring a card glides by while its group is being reordered: the library's own default, so a swap moves as it would have. */
private val ShelfPlacementSpring = spring<IntOffset>(
    stiffness = Spring.StiffnessMediumLow,
    visibilityThreshold = IntOffset.VisibilityThreshold,
)

/**
 * How long a group's cards keep the spring after the last thing that needed it (see [ShelfGlide]). Two facts of foundation
 * 1.10.5 set it. (1) A card whose `animateItem` node leaves the modifier chain has its running placement animation released
 * at the next measure (`LazyLayoutItemAnimator.updateAnimation`: no specs, so `release()` zeroes the delta), which would snap
 * a neighbour that is still gliding to its swapped place. (2) A failure's revert changes the shown order in the very
 * composition that closes the window, so the spring must still be on that frame. The spring (critically damped, stiffness 400)
 * settles within about half a second for any distance the viewport holds, so the spring stays until that has passed.
 */
internal const val SHELF_GLIDE_LINGER_MS = 600L

/**
 * Whether one group's cards animate their placement. They do
 * only while a drag is in progress or the group's pending-order window is open ([live]: the swap, the drop's settle and a
 * failure's revert still move), and for [SHELF_GLIDE_LINGER_MS] after. At every other time a card takes its place at once, as
 * every other row of the tab does, so a change of height above the groups moves the cards with their headers and not after
 * them. [live] is read in composition, so the first frame of a drag already glides; the linger is held by [ShelfGlideKeeper].
 */
@Stable
internal class ShelfGlide(val live: () -> Boolean) {
    private var lingering by mutableStateOf(false)

    /** True while the group's cards should animate their placement. */
    val active: Boolean get() = live() || lingering

    /** The keeper's step: [isLive] holds the linger on, and a group that stops being live lets it go after [SHELF_GLIDE_LINGER_MS]. */
    suspend fun follow(isLive: Boolean) {
        if (isLive) {
            lingering = true
        } else if (lingering) {
            delay(SHELF_GLIDE_LINGER_MS)
            lingering = false
        }
    }
}

/** Holds [glide]'s linger: restarts on every change of liveness, so a group that goes live again cancels a linger under way. */
@Composable
internal fun ShelfGlideKeeper(glide: ShelfGlide) {
    val live = glide.live()
    LaunchedEffect(live) { glide.follow(live) }
}

/**
 * The `animateItemModifier` of a shelf card: the library's `animateItem` with NO fade-in and NO fade-out (the list's other
 * rows have none, and a created, imported or deleted card must come and go without a fade), and a placement
 * spring only while [glide] is active. When it is not, the modifier is the empty one, so the card is placed at once.
 */
internal fun LazyItemScope.shelfItemMotion(glide: ShelfGlide): Modifier =
    if (glide.active) {
        Modifier.animateItem(fadeInSpec = null, placementSpec = ShelfPlacementSpring, fadeOutSpec = null)
    } else {
        Modifier
    }

/**
 * The handle's drag detector: a press that moves VERTICALLY past touch slop starts the reorder at once (no long
 * press), and a horizontal motion is left alone, so a swipe begun on the handle is the card's swipe (I-AS-7). The
 * library's own press detector claims a motion in any direction, which would turn a leftward swipe that happened to
 * begin on the handle into a reorder. The handle also carries the library's hold (`longPressDraggableHandle`), chained
 * after this one; a still hold lifts the card, and the pair can never both start (see `gesturesOf`).
 */
internal object VerticalPressDrag : DragGestureDetector {
    override suspend fun PointerInputScope.detect(
        onDragStart: (Offset) -> Unit,
        onDragEnd: () -> Unit,
        onDragCancel: () -> Unit,
        onDrag: (change: PointerInputChange, dragAmount: Offset) -> Unit,
    ) = detectVerticalDragGestures(
        onDragStart = onDragStart,
        onDragEnd = onDragEnd,
        onDragCancel = onDragCancel,
    ) { change, dragAmount -> onDrag(change, Offset(0f, dragAmount)) }
}
