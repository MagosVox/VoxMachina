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

import com.voxmachinaaudio.player.data.ShelfWindow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The model layer of the Playlists tab's reorder (Rite of the Arrayed Shelf, G3): the confinement guard that maps a
 * library move BY KEY onto one group, and the state a group holds while it is dragged or waits for the store. The
 * composed list (the visual exclusion, the gesture arbitration, the settle chain on the real LazyColumn) is attested by
 * the instrumented `PlaylistListShelfComposeTest` and on the emulator; what is decided WITHOUT a composition is decided
 * here.
 *
 * Attestation charter: `Doctrine/test_attestation_charter.md` (`attestation.TA1`, `TA2`, `TA3`). Each test carries its
 * own block.
 */
class ShelfReorderTest {

    private val folder = listOf("f1", "f2", "f3")
    private val manual = listOf("m1", "m2", "m3", "m4")

    private fun key(group: ShelfGroup, id: String) = shelfKey(group, id)

    private fun move(fromKey: Any?, toKey: Any?) = resolveShelfMove(fromKey, toKey, folder, manual)

    // ---- the keys ----

    /**
     * TA1: Asks `shelfKey` for the same id in each group, and for a folder id and a manual id that differ.
     * TA2: A folder playlist and a manual playlist can never be mistaken for one another in the list, whatever their ids.
     * TA3: Preserves Arrayed Shelf lock §4 (folder cards keyed `"rooted:" + id`, manual cards by id) and I-AS-1 (the
     *   group of a card is read from its key). Catches the mutation that gives the groups one key space.
     */
    @Test
    fun a_folder_card_key_is_prefixed_and_a_manual_card_key_is_its_id() {
        assertEquals("rooted:x", key(ShelfGroup.FOLDER, "x"))
        assertEquals("x", key(ShelfGroup.MANUAL, "x"))
        assertNotEquals(key(ShelfGroup.FOLDER, "x"), key(ShelfGroup.MANUAL, "x"))
    }

    // ---- the confinement guard ----

    /**
     * TA1: Resolves moves between two folder cards and between two manual cards, by key; asserts the group, the source
     *   index and the target index, in each direction.
     * TA2: Dragging a playlist card over another card of its own kind moves it to that place, in the group it belongs to.
     * TA3: Preserves lock §5.1.2 ("`onMove` maps by key, never by absolute `LazyColumn` index"). Catches the mutation that
     *   maps the indices against the wrong group, or against the whole list.
     */
    @Test
    fun a_move_between_two_cards_of_one_group_resolves_by_key_in_that_group() {
        assertEquals(ShelfMove(ShelfGroup.FOLDER, 0, 2), move(key(ShelfGroup.FOLDER, "f1"), key(ShelfGroup.FOLDER, "f3")))
        assertEquals(ShelfMove(ShelfGroup.FOLDER, 2, 1), move(key(ShelfGroup.FOLDER, "f3"), key(ShelfGroup.FOLDER, "f2")))
        assertEquals(ShelfMove(ShelfGroup.MANUAL, 3, 0), move(key(ShelfGroup.MANUAL, "m4"), key(ShelfGroup.MANUAL, "m1")))
        assertEquals(ShelfMove(ShelfGroup.MANUAL, 1, 2), move(key(ShelfGroup.MANUAL, "m2"), key(ShelfGroup.MANUAL, "m3")))
    }

    /**
     * TA1: Resolves a folder card over a manual card and a manual card over a folder card; asserts both are refused (null).
     * TA2: A card carried over the other group of cards never lands in it: that group's cards are not places it can take.
     * TA3: Preserves I-AS-1 ("No card is ever written into the other group") and lock §5.1.2 ("a move whose target key
     *   belongs to the other group ... is refused. This holds even if the visual exclusion lags a frame"). Catches the
     *   mutation that drops the target-group check.
     */
    @Test
    fun a_target_in_the_other_group_is_refused() {
        assertNull(move(key(ShelfGroup.FOLDER, "f2"), key(ShelfGroup.MANUAL, "m1")))
        assertNull(move(key(ShelfGroup.MANUAL, "m3"), key(ShelfGroup.FOLDER, "f3")))
    }

    /**
     * TA1: Resolves a folder card and a manual card over the keys of items that belong to no group (the group header,
     *   the divider, the unreadable line, the two Augury rows, the export header, and an id no group holds), each of those
     *   as the dragged key over a card of each group, and a null key and non-string keys either way.
     * TA2: Neither a card nor any other part of the list can be dropped into the headers, the divider or the fixed cards,
     *   and none of them can be picked up.
     * TA3: Preserves I-AS-1 ("No fixed card moves or is a swap target") and lock §5.1.2 ("or to no group, is refused").
     *   Catches the mutation that accepts a key that is in no group.
     */
    @Test
    fun a_target_or_a_source_in_no_group_is_refused() {
        for (fixed in listOf("rooted_header", "rooted_divider", "rooted_unreadable", "augury_disclosure", "augury_sub_threshold", "export_selection_header", "nobody")) {
            assertNull("folder over $fixed", move(key(ShelfGroup.FOLDER, "f1"), fixed))
            assertNull("manual over $fixed", move(key(ShelfGroup.MANUAL, "m1"), fixed))
            assertNull("$fixed over a folder card", move(fixed, key(ShelfGroup.FOLDER, "f1")))
            assertNull("$fixed over a manual card", move(fixed, key(ShelfGroup.MANUAL, "m1")))
        }
        assertNull(move(null, key(ShelfGroup.MANUAL, "m1")))
        assertNull(move(key(ShelfGroup.MANUAL, "m1"), null))
        assertNull(move(7, 8))
    }

    /**
     * TA1: Resolves a card over itself, and a card whose bare id is another group's key (a manual id equal to a folder
     *   id).
     * TA2: Dropping a card where it already is does nothing; a playlist whose id equals a folder playlist's id is still the
     *   card of its own group.
     * TA3: Preserves lock §5.1.2 (the key, not the id, names the group) and "a drag that nets no change writes nothing".
     *   Catches the mutation that returns a self-move, or that reads the group from the id alone.
     */
    @Test
    fun a_move_onto_itself_is_refused_and_the_key_not_the_id_names_the_group() {
        assertNull(move(key(ShelfGroup.FOLDER, "f1"), key(ShelfGroup.FOLDER, "f1")))
        assertNull(move(key(ShelfGroup.MANUAL, "m2"), key(ShelfGroup.MANUAL, "m2")))
        val sameId = resolveShelfMove(key(ShelfGroup.MANUAL, "x"), key(ShelfGroup.MANUAL, "y"), listOf("x"), listOf("x", "y"))
        assertEquals(ShelfMove(ShelfGroup.MANUAL, 0, 1), sameId)
        assertNull(resolveShelfMove(key(ShelfGroup.MANUAL, "x"), key(ShelfGroup.FOLDER, "x"), listOf("x"), listOf("x", "y")))
    }

    // ---- what a group shows ----

    /**
     * TA1: Reads `shown` on a fresh group state against a store order; freezes it and reads again; asserts the first is the
     *   store's own list and the second is a copy of it.
     * TA2: A list of playlists that nobody is dragging shows exactly what the store holds, with nothing between the two.
     * TA3: Preserves I-AS-6 (a card at rest renders as before the rite) and lock §5.1.5 (reconcile needs no effect at
     *   rest). Catches the mutation that makes the group always show its own copy.
     */
    @Test
    fun a_group_at_rest_shows_the_store_itself() {
        val state = ShelfGroupState()
        val store = listOf("a", "b")
        assertTrue("the very list", state.shown(store) === store)
        assertFalse(state.busy)
        state.freeze(store)
        assertEquals(store, state.shown(store))
        assertFalse("now its own copy", state.shown(store) === store)
    }

    /**
     * TA1: Freezes a group, then hands `shown` a store order that has gained a card; moves the mirror; freezes again;
     *   asserts the group still shows the mirror, without the new card, and that the second freeze did not reseed it.
     * TA2: While a card is being dragged, a playlist created or imported by someone else does not appear or shift the
     *   cards under the finger; it joins when the card is let go and the group is released.
     * TA3: Preserves lock §5.1.5 ("Reconcile is deferred while a drag is in progress. A card created or imported during a
     *   drag joins the mirror only after the settle"). Catches the mutation that reseeds the mirror on every freeze, or
     *   shows the store while frozen.
     */
    @Test
    fun a_frozen_group_shows_its_mirror_and_ignores_a_card_created_meanwhile() {
        val state = ShelfGroupState()
        state.freeze(listOf("a", "b", "c"))
        state.mirror.add(0, state.mirror.removeAt(2))
        assertEquals(listOf("c", "a", "b"), state.shown(listOf("a", "b", "c", "n")))
        state.freeze(listOf("a", "b", "c", "n"))
        assertEquals("not reseeded", listOf("c", "a", "b"), state.shown(listOf("a", "b", "c", "n")))
        state.frozen = false
        assertEquals("released: the store, with the new card", listOf("a", "b", "c", "n"), state.shown(listOf("a", "b", "c", "n")))
    }

    /**
     * TA1: Opens a window on a frozen group, releases the freeze, and reads `shown` and `busy`; then closes the window and
     *   reads again; then freezes a group whose window is open and asserts the mirror is not reseeded.
     * TA2: After the card is let go, the cards keep the order the listener left them in while the Engine saves it, the group
     *   is busy (its cards cannot be dragged or swiped) and, when the save is shown, the cards show the store; a drag in the
     *   other group meanwhile does not disturb the waiting one.
     * TA3: Preserves lock §5.1.6 ("From then on the group shows S"), §5.1.7 ("While a group's window is open, that group's
     *   DRAG and SWIPE are inert") and I-AS-3. Catches the mutation that shows the store while the window is open (the
     *   snap-back), that leaves the group not busy, or that reseeds a held mirror.
     */
    @Test
    fun an_open_window_holds_the_mirror_and_makes_the_group_busy_until_it_closes() {
        val state = ShelfGroupState()
        val store = listOf("a", "b", "c")
        state.freeze(store)
        state.mirror.add(0, state.mirror.removeAt(2))
        state.window = ShelfWindow(ids = state.mirror.toList())
        state.frozen = false
        assertTrue(state.busy)
        assertEquals(listOf("c", "a", "b"), state.shown(store))

        state.freeze(store)
        assertEquals("a drag in the other group does not reseed it", listOf("c", "a", "b"), state.shown(store))
        state.frozen = false

        state.window = null
        assertFalse(state.busy)
        assertTrue("the store again", state.shown(store) === store)
    }
}
