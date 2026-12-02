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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The one pure rule behind both stores' reorder of the Playlists tab (Rite of the Arrayed Shelf, G2, §5.2):
 * [ShelfOrder.permute]. A slot is `null` where the stored element names nothing movable. Each test reads the
 * answer as the listener would see it, by laying the slot ids out in the order the answer gives.
 *
 * Attestation charter: `Doctrine/test_attestation_charter.md` (`attestation.TA1`, `TA2`, `TA3`). Each test carries
 * its own block.
 */
class ShelfOrderTest {

    /** The slots as they stand after the answer: slot `i` holds what stood at `sources[i]`. */
    private fun List<String?>.laidOut(sources: List<Int>?): List<String?> = sources?.map { this[it] } ?: this

    /**
     * TA1: Asks `permute` for the order the slots already hold (the whole list, in stored order; a single id; the
     *   ids of two slots left in their own order); asserts it answers null each time.
     * TA2: A drag that ends where it began changes nothing: no write, no flicker, no failure told to the listener.
     * TA3: Preserves Arrayed Shelf lock §5.2 ("a permutation equal to the current order answers unchanged") and
     *   I-AS-2 (no write for a drag that nets no change). Catches the mutation that answers a permutation even
     *   when it is the identity (the store would be written, and the window opened, for nothing).
     */
    @Test
    fun a_permutation_equal_to_the_current_order_is_unchanged() {
        val slots = listOf("a", "b", "c")
        assertNull(ShelfOrder.permute(slots, listOf("a", "b", "c")))
        assertNull(ShelfOrder.permute(slots, listOf("b")))
        assertNull(ShelfOrder.permute(slots, listOf("a", "c")))
    }

    /**
     * TA1: Asks `permute` for the full reverse of four slots and of two; lays the slots out by the answer.
     * TA2: The listener drags the last card to the top, in one move or the sum of many: the cards end up in
     *   exactly the order they left them.
     * TA3: Preserves Arrayed Shelf lock §5.2 (the named ids are written, in that order, into the slots they
     *   occupy) and I-AS-5 (only the array order changes: every element is still present exactly once). Catches
     *   the mutation that writes the named ids in their stored order, or drops or doubles an element.
     */
    @Test
    fun a_full_reverse_lays_the_slots_out_backwards() {
        val four = listOf("a", "b", "c", "d")
        assertEquals(listOf("d", "c", "b", "a"), four.laidOut(ShelfOrder.permute(four, listOf("d", "c", "b", "a"))))
        val two = listOf("x", "y")
        assertEquals(listOf("y", "x"), two.laidOut(ShelfOrder.permute(two, listOf("y", "x"))))
    }

    /**
     * TA1: Asks `permute` with a settled order that names an id twice (first place wins), and over slots where
     *   one id stands twice (the later slot is a duplicate); lays the slots out by each answer.
     * TA2: A card that appears twice in what the screen reports lands once, where the listener first put it; a
     *   second playlist that happens to share an id with the first is never moved by the first one's drag.
     * TA3: Preserves Arrayed Shelf lock §5.2 ("`orderedIds` is de-duplicated (first wins)"; "a later duplicate"
     *   keeps its slot). Catches the mutation that does not de-duplicate (the second mention overwrites the
     *   first and an element is lost or doubled), and the one that moves a later duplicate slot.
     */
    @Test
    fun a_repeated_id_in_either_list_counts_once_and_a_later_duplicate_slot_stays_put() {
        val slots = listOf("a", "b", "c")
        val answer = ShelfOrder.permute(slots, listOf("c", "a", "c", "b", "a"))
        assertNotNull(answer)
        assertEquals(listOf("c", "a", "b"), slots.laidOut(answer))
        assertEquals(slots.size, answer!!.toSet().size)

        val twice = listOf("a", "b", "a", "c")
        assertEquals(listOf("c", "b", "a", "a"), twice.laidOut(ShelfOrder.permute(twice, listOf("c", "b", "a"))))
        assertEquals(listOf(3, 1, 2, 0), ShelfOrder.permute(twice, listOf("c", "b", "a")))
    }

    /**
     * TA1: Asks `permute` with a settled order that names ids no slot holds (a playlist deleted underneath the
     *   drag), mixed with ids that are held, and with none that are held; lays the slots out by each answer.
     * TA2: A playlist removed on another screen while the listener was dragging does not scramble or blank the
     *   rest: the cards that remain are ordered as the listener left them, and a drag naming only ghosts
     *   changes nothing.
     * TA3: Preserves Arrayed Shelf lock §5.2 ("ids not in `slotIds` are dropped") and I-AS-5. Catches the
     *   mutation that keeps an absent id (it would claim a slot, shifting a real element out of place) or that
     *   treats a wholly absent order as a change.
     */
    @Test
    fun an_id_that_owns_no_slot_is_dropped() {
        val slots = listOf("a", "b", "c")
        assertEquals(listOf("c", "b", "a"), slots.laidOut(ShelfOrder.permute(slots, listOf("gone", "c", "ghost", "a"))))
        assertNull(ShelfOrder.permute(slots, listOf("gone", "ghost")))
    }

    /**
     * TA1: Asks `permute` over no slots with a non-empty order, and over three slots with an empty order, and over
     *   both empty; asserts null each time and that the argument lists are left as they were.
     * TA2: An empty shelf, or a drag that reports nothing, is not an edit: no card is invented, and nothing is
     *   written over a store that showed no cards.
     * TA3: Preserves Arrayed Shelf lock §5.2 ("empty input on either side ... answers unchanged"; "total and
     *   pure"). Catches the mutation that throws on an empty side (an index into an empty list, say) or that
     *   mutates either argument. It does not claim to catch the removal of the two emptiness guards: with them
     *   gone an empty side still falls out as the identity and answers null, so those guards are equivalent
     *   mutants; the contract is pinned, the guards are not.
     */
    @Test
    fun empty_input_on_either_side_is_unchanged_and_nothing_is_mutated() {
        val slots = listOf<String?>("a", null, "b")
        val ordered = listOf("b", "a")
        assertNull(ShelfOrder.permute(emptyList(), ordered))
        assertNull(ShelfOrder.permute(slots, emptyList()))
        assertNull(ShelfOrder.permute(emptyList(), emptyList()))
        ShelfOrder.permute(slots, ordered)
        assertEquals(listOf<String?>("a", null, "b"), slots)
        assertEquals(listOf("b", "a"), ordered)
    }

    /**
     * TA1: Asks `permute` over slots where some name nothing (null: an unreadable rooted element) and some are
     *   held by ids the settled order does not name; lays the slots out by each answer and checks each pinned
     *   slot's index in the answer.
     * TA2: A card the drag did not carry, and an entry the Engine cannot read, stay exactly where they were
     *   while the named cards trade places around them: nothing the listener did not touch moves.
     * TA3: Preserves Arrayed Shelf lock §5.2 ("Every other slot keeps its element") and I-AS-5 (unnamed elements
     *   keep their slots). Catches the mutation that compacts the named ids to the front, or writes into an
     *   unnamed slot, or fills a null slot.
     */
    @Test
    fun a_slot_that_names_nothing_or_is_not_named_keeps_its_element() {
        val slots = listOf("a", null, "b", "x", "c")
        val answer = ShelfOrder.permute(slots, listOf("c", "a", "b"))
        assertEquals(listOf("c", null, "a", "x", "b"), slots.laidOut(answer))
        assertEquals(1, answer!![1])
        assertEquals(3, answer[3])

        val unnamed = listOf("a", "m", "b", "n", "c")
        assertEquals(listOf("c", "m", "b", "n", "a"), unnamed.laidOut(ShelfOrder.permute(unnamed, listOf("c", "a"))))
    }
}
