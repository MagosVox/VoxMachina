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

package com.voxmachinaaudio.player.data

/**
 * The pending-order window one group of the Playlists tab holds from the settle edge of a drag until the store shows
 * the order: the card [ids] in the order the
 * listener left them (`S`; what the group shows while the window is open) and, once the store has answered
 * [ShelfOrderResult.Applied], the [target] it will emit. `null` for the window means none; [target] null means the
 * store has not yet answered.
 */
data class ShelfWindow(val ids: List<String>, val target: List<String>? = null)

/** What a settled drag decides: the [window] the group holds from now on and the [write] to hand the store (null when nothing is written). */
data class ShelfSettle(val window: ShelfWindow?, val write: List<String>?)

/** What the store's answer decides: the [window] the group holds from now on, and whether the failure is [told] to the listener. */
data class ShelfAnswer(val window: ShelfWindow?, val told: Boolean)

/**
 * The pure decisions of one group's reorder window, over card
 * ids, one group at a time; the twin of `RootedOrderSettle` for the tab's cards. The screen owns the state and the
 * glue (the launch, the telling); these functions are the whole reducer, so each exit is testable without a Compose
 * host:
 * - [settle]: the settle edge (none to unanswered), which also says what to write;
 * - [answered]: the store's typed answer (`Applied` to answered, evaluated at once against the latest flow value;
 *   `Unchanged` to none; `Failed` to none, told);
 * - [ticked]: the group's flow tick. First, any window, answered or not, goes to none when the store can no longer be
 *   read. Otherwise an unanswered window holds through the tick, a membership change included; and an answered one goes
 *   to none when the order is caught up, or when the group's id set differs from BOTH the set it was opened over and the
 *   set the store answered.
 *
 * Every state has an exit, and there is no clock:
 * - an UNANSWERED window holds through every flow tick, a membership change included, and leaves by the answer, or when
 *   the store can no longer be read (below), and by nothing else
 *   (so a card created or imported while the write is in flight cannot make the group flash its stored order and
 *   back);
 * - an ANSWERED window leaves when the flow has caught up to the answer's order, or when the group's id set is neither
 *   the one it was opened over nor the one the store answered (a create, an import, a delete, or a legacy id re-minted
 *   after the answer: the group then shows the store, which holds the settled order);
 * - any window leaves when the store can no longer be read (`readable` false: its flow ended or it holds no readable
 *   array), because a flow that will not tick would otherwise hold it for ever.
 */
object ShelfOrderSettle {

    /**
     * The settle edge: [settledIds] is the group's final card-id order. A window is opened over it and the same ids
     * are to be written. Nothing is written, and the window returned is the one already held, when: a window is
     * already open (no drag begins in a busy group; defensive), the store is not [readable], or fewer than two
     * cards are named (nothing to put in order). Read AT the settle edge, synchronously, so no frame shows the old
     * order between the drop and the window.
     */
    fun settle(window: ShelfWindow?, settledIds: List<String>, readable: Boolean): ShelfSettle {
        if (window != null) return ShelfSettle(window, null)
        if (!readable || settledIds.size < 2) return ShelfSettle(null, null)
        return ShelfSettle(ShelfWindow(settledIds), settledIds)
    }

    /**
     * The store's answer to the write. [latest] is the group's flow value AT THIS MOMENT, not at the settle: the flow
     * may have ticked before the answer arrived, and an `Applied` order it already shows closes the window now.
     * `Applied(order)` makes `order` the window's target (what the store will emit, never the settled order) and then
     * asks [ticked]. `Unchanged` closes the window (no tick is owed, so none is awaited). `Failed` closes it and is
     * [ShelfAnswer.told]: the group reconciles to the stored order, and the listener is told, whatever became of the
     * window meanwhile.
     */
    fun answered(window: ShelfWindow?, result: ShelfOrderResult, latest: List<String>, readable: Boolean): ShelfAnswer =
        when (result) {
            is ShelfOrderResult.Applied -> ShelfAnswer(ticked(window?.copy(target = result.order), latest, readable), told = false)
            ShelfOrderResult.Unchanged -> ShelfAnswer(null, told = false)
            ShelfOrderResult.Failed -> ShelfAnswer(null, told = true)
        }

    /**
     * The group's flow tick, [flow] being its card ids in the store's order. FIRST: a store that [readable] says cannot be
     * read closes ANY window, answered or not (a flow that will not tick would hold it for ever). Then an unanswered
     * window holds, whatever the tick. An answered window closes when the flow has [caughtUp], or when its id set differs
     * from both the set the window was opened over and the set the store answered.
     */
    fun ticked(window: ShelfWindow?, flow: List<String>, readable: Boolean): ShelfWindow? {
        if (window == null || !readable) return null
        val target = window.target ?: return window
        val ids = flow.toSet()
        if (ids != window.ids.toSet() && ids != target.toSet()) return null
        return if (caughtUp(flow, target)) null else window
    }

    /**
     * True when the flow's order, restricted to the ids present in both it and the [target], equals the target
     * restricted the same way. A projection, never exact equality: a card deleted underneath, or created concurrently,
     * can never hold a window open.
     */
    fun caughtUp(flow: List<String>, target: List<String>): Boolean = restricted(flow, target) == restricted(target, flow)

    private fun restricted(order: List<String>, to: List<String>): List<String> {
        val kept = to.toSet()
        return order.filter { it in kept }
    }
}
