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

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The pure reducer of one Playlists-tab group's pending-order window, `ShelfOrderSettle` (Rite of the Arrayed Shelf,
 * G3, lock §5.1.6 as amended at fork G2-F1, §5.1.7, I-AS-3): every exit of the window, decided over card ids with no
 * Compose host. The same reducer driven by the REAL rooted store is attested in `ShelfOrderSettleStoreTest`; its
 * composed chain (tracker, reducer, a fake store, on the real list) in the instrumented `PlaylistListShelfComposeTest`.
 *
 * Attestation charter: `Doctrine/test_attestation_charter.md` (`attestation.TA1`, `TA2`, `TA3`). Each test carries its
 * own block.
 */
class ShelfOrderSettleTest {

    private val settled = listOf("c", "a", "b")

    private fun open(target: List<String>? = null) = ShelfWindow(ids = settled, target = target)

    // ---- the settle edge ----

    /**
     * TA1: Calls `settle` with no window, a readable store and three settled ids; asserts the window opens over exactly
     *   those ids, unanswered, and the same ids are to be written.
     * TA2: Letting go of a card in a group of cards puts the group in its waiting state at once, over the order the
     *   listener left, and asks the store to keep that order.
     * TA3: Preserves Arrayed Shelf lock §5.1.6 ("Opened at the settle edge with the settled order S. From then on the
     *   group shows S") and I-AS-2 (one write per settled drag). Catches the mutation that opens no window, opens it
     *   over another order, or writes nothing.
     */
    @Test
    fun the_settle_edge_opens_an_unanswered_window_over_the_settled_order_and_asks_for_that_write() {
        val step = ShelfOrderSettle.settle(window = null, settledIds = settled, readable = true)
        assertEquals(ShelfWindow(ids = settled, target = null), step.window)
        assertEquals(settled, step.write)
    }

    /**
     * TA1: Calls `settle` with a window already open; with an unreadable store; and with zero and one settled ids;
     *   asserts that nothing is written each time, and that the window is the one already held (or none).
     * TA2: A group that is already waiting for a write does not start another; a list the Engine cannot read is not
     *   written to; one card, or none, has no order to keep.
     * TA3: Preserves I-AS-2 ("no drag begins while that group's window is open": the defensive half), §5.2 (an
     *   unreadable store is never written) and "a drag that nets no change writes nothing". Catches the mutation that
     *   replaces an open window, writes through an unreadable store, or writes a one-card order.
     */
    @Test
    fun a_busy_group_an_unreadable_store_and_fewer_than_two_cards_write_nothing() {
        val held = open()
        val busy = ShelfOrderSettle.settle(held, listOf("b", "a"), readable = true)
        assertEquals(held, busy.window)
        assertNull(busy.write)

        val unreadable = ShelfOrderSettle.settle(null, settled, readable = false)
        assertNull(unreadable.window)
        assertNull(unreadable.write)

        for (ids in listOf(emptyList(), listOf("a"))) {
            val few = ShelfOrderSettle.settle(null, ids, readable = true)
            assertNull(few.window)
            assertNull(few.write)
        }
    }

    // ---- the store's answer ----

    /**
     * TA1: Answers an open window with `Applied(order)` while the flow still shows the old order; asserts the window
     *   stays open and its target is that `order`; then ticks the flow with the old order (holds) and with the new
     *   one (closes).
     * TA2: After the list has saved the new order, the cards keep the order the listener left them in until the saved
     *   order is what the list itself reports, and then release it, without the cards jumping back and forth.
     * TA3: Preserves lock §5.1.6 `Applied(order)` ("keeps the window open until the group's flow shows that order") and
     *   I-AS-3. Catches the mutation that closes the window at the answer, or never closes it.
     */
    @Test
    fun an_applied_answer_keeps_the_window_open_until_the_flow_shows_the_order() {
        val stored = listOf("a", "b", "c")
        val answer = ShelfOrderSettle.answered(open(), ShelfOrderResult.Applied(settled), latest = stored, readable = true)
        assertEquals(open(target = settled), answer.window)
        assertFalse(answer.told)

        assertEquals(open(target = settled), ShelfOrderSettle.ticked(answer.window, stored, readable = true))
        assertNull(ShelfOrderSettle.ticked(answer.window, settled, readable = true))
    }

    /**
     * TA1: Answers with `Applied(order)` when the flow's latest value ALREADY shows that order (the flow ticked before
     *   the answer arrived); asserts the window is closed at the answer, and that no further tick is needed.
     * TA2: When the store reports its change a moment before it tells the list it has finished, the cards are released at
     *   once and are not left waiting for a report that has already come.
     * TA3: Preserves the Scrutator's G2 carry (2): `Applied.order` is evaluated against the LATEST flow value at the
     *   moment of the answer. Catches the mutation that evaluates the answer against the flow value at the settle
     *   edge, or only on a later tick (the window would hang if the flow never ticks again).
     */
    @Test
    fun a_flow_that_ticked_before_the_answer_closes_the_window_at_the_answer() {
        val answer = ShelfOrderSettle.answered(open(), ShelfOrderResult.Applied(settled), latest = settled, readable = true)
        assertNull(answer.window)
        assertFalse(answer.told)
    }

    /**
     * TA1: Ticks an UNANSWERED window with the flow showing the settled order, with a card the window does not hold
     *   (a create), with a card missing (a delete) and with an unrelated order; asserts the window is the same each time.
     * TA2: While the list has not yet said it has saved the order, nothing that happens to the list, a playlist made
     *   or removed included, makes the cards flash their stored order and back.
     * TA3: Preserves the Scrutator's G2 carry (1) and lock §5.1.6 as amended by name at fork G3-F1 (Regent,
     *   2026-10-30): an unanswered window holds through a membership change, and the store's answer is its exit.
     *   Catches the mutation that lets a flow tick close the window before the answer.
     */
    @Test
    fun an_unanswered_window_holds_through_every_tick_and_leaves_only_by_the_answer() {
        val window = open()
        assertEquals(window, ShelfOrderSettle.ticked(window, settled, readable = true))
        assertEquals(window, ShelfOrderSettle.ticked(window, listOf("a", "b", "c", "n"), readable = true))
        assertEquals(window, ShelfOrderSettle.ticked(window, listOf("a", "b"), readable = true))
        assertEquals(window, ShelfOrderSettle.ticked(window, listOf("a", "b", "c"), readable = true))
    }

    /**
     * TA1: Answers `Unchanged` with a window open (and none); asserts the window is closed, nothing is told.
     * TA2: When the list reports that the order was already as the listener left it, the cards are released at once;
     *   no report is awaited, and no message is shown.
     * TA3: Preserves lock §5.1.6 ("`Unchanged` closes it at once. No flow tick is owed, so none is awaited"). Catches the
     *   mutation that leaves the window open on `Unchanged` (the group would be inert for ever).
     */
    @Test
    fun an_unchanged_answer_closes_the_window_at_once() {
        for (window in listOf(open(), null)) {
            val answer = ShelfOrderSettle.answered(window, ShelfOrderResult.Unchanged, latest = settled, readable = true)
            assertNull(answer.window)
            assertFalse(answer.told)
        }
    }

    /**
     * TA1: Answers `Failed` with a window open and with none; asserts the window is closed and the failure is told in
     *   both.
     * TA2: When the Engine cannot save the new order, the cards go back to the stored order and the listener is told, even
     *   if the waiting state had already ended for another reason; the failure is never swallowed.
     * TA3: Preserves lock §5.1.6 (`Failed` "closes it, the group reconciles to the stored order, and the failure is
     *   said"), `charter.md` §VI.1 and "never hide truth". Catches the mutation that does not tell the failure, tells
     *   it only when a window is open, or leaves the window open.
     */
    @Test
    fun a_failed_answer_closes_the_window_and_is_told() {
        for (window in listOf(open(), open(target = settled), null)) {
            val answer = ShelfOrderSettle.answered(window, ShelfOrderResult.Failed, latest = listOf("a", "b", "c"), readable = true)
            assertNull(answer.window)
            assertTrue(answer.told)
        }
    }

    // ---- what the window is caught up to ----

    /**
     * TA1: Opens a window over `[b, c, a]`, answers it with `Applied([b, a, c])` (the order a store reads back when a
     *   stored duplicate of `a` precedes its owner's new slot: stored `[a1, a2dup, b, c]`), and ticks the flow with
     *   `[b, a, c]`; asserts the window closes. Asserts the same flow does NOT satisfy the settled order `[b, c, a]`
     *   (the projection over the settled order would never be reached).
     * TA2: When the saved order differs from the one the listener left only because the store keeps an old duplicate where
     *   it stood, the cards are released once the list shows what was saved, instead of waiting for an order it will
     *   never show.
     * TA3: Preserves fork G2-F1, ruled A, "what the store saved" (lock §5.1.6 as amended: once the store answers
     *   `Applied(order)`, the target is that `order`, never `S`) and I-AS-3 (no hang). Catches the mutation that projects
     *   the flow over the settled ids rather than the answered order.
     */
    @Test
    fun the_target_after_an_answer_is_what_the_store_saved_not_what_the_listener_left() {
        val left = ShelfWindow(ids = listOf("b", "c", "a"))
        val saved = listOf("b", "a", "c")
        val answer = ShelfOrderSettle.answered(left, ShelfOrderResult.Applied(saved), latest = listOf("a", "b", "c"), readable = true)
        assertEquals(left.copy(target = saved), answer.window)
        assertNull(ShelfOrderSettle.ticked(answer.window, saved, readable = true))
        assertFalse("the settled order is never what this flow shows", ShelfOrderSettle.caughtUp(saved, left.ids))
    }

    /**
     * TA1: Asks `caughtUp` with the same ids in the same order, the same ids in another order, a flow missing a target
     *   id, a flow holding an id the target lacks, and both at once; asserts true only where the shared ids stand in
     *   the same order.
     * TA2: A playlist deleted or made by someone else while the new order is waiting can never keep the cards waiting; the
     *   cards that are on both sides still have to be in the order the listener left.
     * TA3: Preserves lock §5.1.6 ("Caught up is a projection, never exact equality"). Catches the mutation that
     *   compares the two lists for equality (a created or deleted card would hold the window for ever), or compares
     *   nothing (the window would close before the order is shown).
     */
    @Test
    fun caught_up_is_a_projection_over_the_ids_both_sides_hold() {
        val target = listOf("b", "a", "c")
        assertTrue(ShelfOrderSettle.caughtUp(listOf("b", "a", "c"), target))
        assertFalse(ShelfOrderSettle.caughtUp(listOf("a", "b", "c"), target))
        assertTrue("a card deleted underneath", ShelfOrderSettle.caughtUp(listOf("b", "c"), target))
        assertTrue("a card created concurrently", ShelfOrderSettle.caughtUp(listOf("b", "n", "a", "c"), target))
        assertTrue("both", ShelfOrderSettle.caughtUp(listOf("n", "b", "c"), target))
        assertFalse("a concurrent create does not hide a wrong order", ShelfOrderSettle.caughtUp(listOf("n", "a", "b", "c"), target))
    }

    // ---- the other exits of an answered window ----

    /**
     * TA1: Holds an answered window and ticks the flow with a card deleted underneath, before the write (the answer's
     *   order lacks it) and after it (the answer's order holds it); asserts the window closes both times.
     * TA2: A playlist removed while the new order is waiting does not leave the cards waiting: they are released and show
     *   the stored order, which holds the order the listener left.
     * TA3: Preserves lock §5.1.6 (a delete underneath cannot hold the window open; "membership change closes it") and
     *   I-AS-3. Catches the mutation that drops the membership exit and the projection together.
     */
    @Test
    fun a_card_deleted_underneath_closes_the_window() {
        val before = ShelfOrderSettle.answered(open(), ShelfOrderResult.Applied(listOf("c", "b")), latest = listOf("a", "b", "c"), readable = true)
        assertNull("deleted before the write: the answer lacks a", ShelfOrderSettle.ticked(before.window, listOf("c", "b"), true))

        val after = ShelfOrderSettle.answered(open(), ShelfOrderResult.Applied(settled), latest = listOf("a", "b", "c"), readable = true)
        assertEquals(open(target = settled), after.window)
        assertNull("deleted after the write: the flow holds neither set", ShelfOrderSettle.ticked(after.window, listOf("c", "b"), true))
    }

    /**
     * TA1: Holds an answered window and ticks the flow with a card created concurrently: one the answer holds (created
     *   before the write) while the flow still shows the old order, then the new order; and one the answer does not hold
     *   (created after the write); asserts the window holds, then closes, and closes.
     * TA2: A playlist made or imported while the new order is waiting appears when the cards are released, and the
     *   cards never flash the old order first.
     * TA3: Preserves lock §5.1.5 (a card created during a drag joins after the settle), §5.1.6 (a concurrent create can
     *   never hold the window open; membership change closes it) and the carry (1): after the answer the cards hold
     *   through a flow that has not yet caught up. Catches the mutation that closes on any difference from the settled ids
     *   (a flicker to the stored order) or never on a create.
     */
    @Test
    fun a_card_created_concurrently_never_holds_the_window_and_never_flashes_it() {
        val saved = listOf("c", "a", "b", "n")
        val answer = ShelfOrderSettle.answered(open(), ShelfOrderResult.Applied(saved), latest = listOf("a", "b", "c", "n"), readable = true)
        assertEquals("the flow shows the new card with the old order", open(target = saved), answer.window)
        assertNull(ShelfOrderSettle.ticked(answer.window, saved, true))

        val late = ShelfOrderSettle.answered(open(), ShelfOrderResult.Applied(settled), latest = listOf("a", "b", "c"), readable = true)
        assertNull("a card created after the write", ShelfOrderSettle.ticked(late.window, listOf("c", "a", "b", "n"), true))
    }

    /**
     * TA1: Opens a window over a group holding a legacy card (its screen id `x1`, minted at the parse), answers it
     *   with an order that holds the id the write persisted (`p`), ticks the flow with the old order still showing
     *   (holds), then with the persisted id (closes); and ticks it with a card re-minted again by another parse
     *   (closes).
     * TA2: A playlist from the old file format changes its internal name once, the first time the playlists are saved;
     *   the cards are released and show the saved order, and nothing waits for a name that no longer exists.
     * TA3: Preserves lock §5.2 ("The group's id set then changes, which closes the window (§5.1.6). The card may re-key
     *   once") and the G3 test row "a legacy re-mint". Catches the mutation that waits for the minted id to appear in
     *   the flow.
     */
    @Test
    fun a_legacy_id_re_minted_by_the_write_closes_the_window() {
        val legacy = ShelfWindow(ids = listOf("x1", "c", "b"))
        val saved = listOf("p", "c", "b")
        val answer = ShelfOrderSettle.answered(legacy, ShelfOrderResult.Applied(saved), latest = listOf("x1", "b", "c"), readable = true)
        assertEquals(legacy.copy(target = saved), answer.window)
        assertNull(ShelfOrderSettle.ticked(answer.window, listOf("p", "c", "b"), true))
        assertNull("the next parse mints another id: neither set", ShelfOrderSettle.ticked(answer.window, listOf("x2", "b", "c"), true))
    }

    // ---- no window without an exit ----

    /**
     * TA1: Ticks an unanswered window and an answered one with an unreadable store; answers `Applied` with an unreadable
     *   store; asserts every window ends.
     * TA2: If the folder playlists can no longer be read (their reader ended or found no list), the cards do not stay
     *   waiting for a change that will never come.
     * TA3: Preserves I-AS-3 ("Every open window has an exit") and the Scrutator's G2 carry (3): an exit for an ended
     *   collector or an unreadable store. Catches the mutation that ignores `readable`.
     */
    @Test
    fun an_unreadable_store_ends_every_window() {
        assertNull(ShelfOrderSettle.ticked(open(), settled, readable = false))
        assertNull(ShelfOrderSettle.ticked(open(target = settled), listOf("a", "b", "c"), readable = false))
        val answer = ShelfOrderSettle.answered(open(), ShelfOrderResult.Applied(settled), latest = listOf("a", "b", "c"), readable = false)
        assertNull(answer.window)
        assertNull(ShelfOrderSettle.ticked(null, settled, readable = true))
    }
}
