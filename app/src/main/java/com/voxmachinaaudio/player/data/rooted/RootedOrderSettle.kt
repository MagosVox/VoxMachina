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

package com.voxmachinaaudio.player.data.rooted

import com.voxmachinaaudio.player.data.Song

/**
 * The settled order a folder playlist's page holds from the settle edge until the derived view shows it:
 * the song [ids] in the order the listener left them, and, once the store has
 * answered `Updated`, the [written] order of path keys the derived view must come to carry. The route's window
 * is a `PendingOrder?` with three states: `null` (none), [written] null (pending, the store not yet answered)
 * and [written] set (pending, written, waiting for the view).
 */
data class PendingOrder(val ids: List<Long>, val written: List<String>? = null)

/**
 * What a settled drag decides: the [window] the route holds from now on and the [keys] to write. [keys] is null
 * when nothing is written, and then [window] is the window the route already held. [refused] is true when the
 * write was refused by the guard at the settle while the playlist was not known to be gone (the scrolls Loading,
 * the library not settled, the store unreadable, or the view no longer in Members): the rows reconcile back, and
 * the route tells it, never silently. A playlist known to be gone (a Ready set
 * with no view of it) is not a refusal: its route falls back, and that is the telling. Nor is a settle with nothing
 * to write: ids that name no member, or members with no key.
 */
data class OrderSettle(val window: PendingOrder?, val keys: List<String>?, val refused: Boolean = false)

/**
 * What the store's answer decides: the [window] the route holds from now on and, for a typed failure, the
 * [told] result the route is to tell through its one edit-outcome function (null for `Updated`, which says nothing).
 */
data class OrderAnswer(val window: PendingOrder?, val told: RootedScrollResult?)

/**
 * The pure decisions of a folder playlist's reorder window:
 * what a settled drag may write, which keys it writes, what the page's MANUAL rows, Shuffle and Keep read while
 * the write is not yet visible, whether the handles may drag, and when the window closes. The route owns the state and the glue
 * (the launch, the toasts, the exit); these functions are the whole reducer, so each transition is testable
 * without a Compose host:
 * - [settle]: the settle edge, guard then window (none to pending-unanswered);
 * - [answered]: the store's answer (`Updated` to pending-written; any typed failure to none, told);
 * - [viewTicked]: the derived view's tick (it carries the order, it leaves the track list, or the playlist is
 *   gone: to none).
 * There is no clock: after `Updated` the window stays until the view shows the order or leaves.
 */
object RootedOrderSettle {

    /**
     * True when a settled drag may be written: the view is in Members, was derived over a trusted and settled
     * library ([overSettledLibrary]), and the rule store is readable. Read AT SETTLE TIME. Otherwise nothing is
     * written and the rows reconcile back to the stored order.
     */
    fun mayWrite(view: RootedScrollView?, overSettledLibrary: Boolean, unreadable: Boolean): Boolean =
        !unreadable && overSettledLibrary && RootedScrollViews.displayState(view) == RootedDisplayState.MEMBERS

    /**
     * The path keys of the settled order [settledIds] (song ids, the page's final order) over [members]: an id
     * that is no member, a member with no key ([RootedScrollOrder.keyOf] null) and a repeated key are dropped.
     * What is left is the `visibleKeys` the store merges with the unseen keys.
     */
    fun visibleKeys(settledIds: List<Long>, members: List<Song>): List<String> {
        val byId = members.associateBy { it.id }
        return settledIds.mapNotNull { id -> byId[id]?.let(RootedScrollOrder::keyOf) }.distinct()
    }

    /**
     * What the page's MANUAL rows show, and Shuffle and Keep read, from the settle edge until the write is visible: the
     * [pendingIds], those still members and in that order, then every other member in the view's order, so a
     * track that arrived in the window is not lost.
     */
    fun pendingPlayOrder(members: List<Song>, pendingIds: List<Long>): List<Song> {
        val byId = members.associateBy { it.id }
        val settled = pendingIds.distinct().mapNotNull(byId::get)
        val placed = settled.mapTo(HashSet()) { it.id }
        return settled + members.filter { it.id !in placed }
    }

    /** True when [view]'s rule already carries the [written] order: the derived view has caught up with the write. */
    fun caughtUp(view: RootedScrollView?, written: List<String>): Boolean = view?.rule?.order == written

    /**
     * The settle edge: [settledIds] is the page's final song-id order. Guarded NOW, on the live view of
     * [scrollId] in [scrolls] and the store flags ([mayWrite]): a refused or keyless drag returns the [window]
     * unchanged and writes nothing; otherwise the window becomes pending-unanswered over [settledIds] and the
     * [OrderSettle.keys] are the keys to write. The route calls this synchronously, before it launches the write,
     * so no frame shows the old order between the settle and the pending order.
     */
    fun settle(
        window: PendingOrder?,
        settledIds: List<Long>,
        scrolls: RootedScrolls,
        scrollId: String,
        unreadable: Boolean,
    ): OrderSettle {
        val live = liveView(scrolls, scrollId)
        val gone = scrolls is RootedScrolls.Ready && live == null
        if (!mayWrite(live, overSettledLibrary(scrolls), unreadable)) return OrderSettle(window, null, refused = !gone)
        val keys = visibleKeys(settledIds, live?.members.orEmpty())
        if (keys.isEmpty()) return OrderSettle(window, null)
        return OrderSettle(PendingOrder(settledIds), keys)
    }

    /**
     * The store's answer to the write. `Updated` records the order the store wrote ([PendingOrder.written]) on
     * the window if one is still held, and tells nothing. Any other result is a typed failure (`StoreFailed`,
     * `NotFound`, a refusal): the window clears at once and the result is [OrderAnswer.told]. An `Updated` rule
     * with no order has nothing for the view to carry, so it clears the window too.
     */
    fun answered(window: PendingOrder?, result: RootedScrollResult): OrderAnswer {
        if (result !is RootedScrollResult.Updated) return OrderAnswer(null, result)
        val order = result.rule.order ?: return OrderAnswer(null, null)
        return OrderAnswer(window?.copy(written = order), null)
    }

    /**
     * The derived view's tick. The window clears when the playlist is [gone], when [view] has left the
     * track list ([RootedScrollViews.displayState] is no longer MEMBERS), or when the window is pending-written
     * and the view [caughtUp] with the written order. A pending-unanswered window holds through every tick that
     * leaves the track list in place: the view cannot yet carry an order the store has not written.
     */
    fun viewTicked(window: PendingOrder?, view: RootedScrollView?, gone: Boolean): PendingOrder? {
        if (window == null) return null
        if (gone || RootedScrollViews.displayState(view) != RootedDisplayState.MEMBERS) return null
        val written = window.written ?: return window
        return if (caughtUp(view, written)) null else window
    }

    /**
     * True when the folder page's drag handles are inert and dimmed: a write is pending, or a settle
     * now would be refused ([mayWrite] over the live view of [scrollId] and the store flags). The handles stay
     * composed either way.
     */
    fun reorderBusy(window: PendingOrder?, scrolls: RootedScrolls, scrollId: String, unreadable: Boolean): Boolean =
        window != null || !mayWrite(liveView(scrolls, scrollId), overSettledLibrary(scrolls), unreadable)

    private fun liveView(scrolls: RootedScrolls, scrollId: String): RootedScrollView? =
        (scrolls as? RootedScrolls.Ready)?.views?.firstOrNull { it.rule.id == scrollId }

    private fun overSettledLibrary(scrolls: RootedScrolls): Boolean = (scrolls as? RootedScrolls.Ready)?.overSettledLibrary == true
}
