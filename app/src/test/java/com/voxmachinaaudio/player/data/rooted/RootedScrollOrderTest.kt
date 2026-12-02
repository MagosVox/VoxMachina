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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

/**
 * The listener's order of a folder playlist as two pure functions (Rite of the Rooted Scroll, G3, section 5.9 B):
 * [RootedScrollOrder.apply], the merge of a stored order over the live members, and
 * [RootedScrollOrder.writtenOrder], the merge of a settled drag over the stored order. Plus the one key both share.
 *
 * Attestation charter: `Doctrine/test_attestation_charter.md` (`attestation.TA1`, `TA2`, `TA3`). Each test carries
 * its own block.
 */
class RootedScrollOrderTest {

    private fun song(id: Long, fileName: String = "$id.flac", folder: String = "/m") = Song(
        id = id, title = "T$id", artist = "A", album = "Al", albumId = 1L, durationMs = 1_000L,
        uri = "content://stub/$id", albumArtUri = null, folderPath = folder, dateAdded = 0L, fileName = fileName,
    )

    private fun key(s: Song): String = RootedScrollOrder.keyOf(s)!!

    private fun ids(songs: List<Song>) = songs.map { it.id }

    /**
     * TA1: Applies a stored order that is `null`, then one that is empty, to four members in folder order; asserts
     *   the very same list comes back both times.
     * TA2: A folder playlist the listener never reordered plays and shows in folder order, exactly as before the
     *   listener's order existed.
     * TA3: Preserves I13 (a never-reordered scroll is identical to G2 in order) and section 5.9 B.3 ("null or [] gives
     *   the members in folder order"). Catches the mutation that treats an empty order as "nothing is placed", sorting
     *   the members by key or moving them all to the tail in another order: the assertSame / order assertions fail.
     */
    @Test
    fun a_null_or_empty_order_leaves_the_folder_order_untouched() {
        val members = listOf(song(3), song(1), song(4), song(2))
        assertSame(members, RootedScrollOrder.apply(members, null))
        assertSame(members, RootedScrollOrder.apply(members, emptyList()))
        assertEquals(listOf(3L, 1L, 4L, 2L), ids(RootedScrollOrder.apply(members, null)))
    }

    /**
     * TA1: Applies an order naming only the third and the first of four members (in folder order 1, 2, 3, 4);
     *   asserts the result is 3, 1, then the two unnamed members 2, 4 in their folder order.
     * TA2: A track added to the folder after the listener arranged the playlist appears at the END of the
     *   playlist; nothing the listener placed moves because of it.
     * TA3: Preserves F7 ("At the end", Regent 2026-10-29) and I2 (the order never adds or hides a member). Catches the
     *   mutation that puts the unnamed members first, drops them, or sorts the placed ones by folder position.
     */
    @Test
    fun a_member_the_order_does_not_name_falls_at_the_end_in_folder_order() {
        val members = listOf(song(1), song(2), song(3), song(4))
        val result = RootedScrollOrder.apply(members, listOf(key(members[2]), key(members[0])))
        assertEquals(listOf(3L, 1L, 2L, 4L), ids(result))
        assertEquals("no member is added or lost", members.map { it.id }.sorted(), ids(result).sorted())
    }

    /**
     * TA1: Applies an order of four keys, two of them naming tracks no longer in the folder and two naming the two
     *   present members, to those two members; asserts the result holds exactly the two members, in the stored
     *   relative order, and nothing for the departed keys.
     * TA2: A track the listener removed from the folder is gone from the playlist, with no ghost row and no count; if
     *   it returns, it takes its old place (the store keeps the key).
     * TA3: Preserves F8 ("Remember it", Regent 2026-10-29) at the read side and I14 (an unseen key is never
     *   surfaced). Catches the mutation that ignores the stored positions once some stored keys are absent, such as
     *   sorting the present members by their keys or leaving them in folder order (the expected 2, 1 becomes 1, 2).
     */
    @Test
    fun a_stored_key_with_no_present_member_is_never_surfaced() {
        val a = song(1)
        val b = song(2)
        val order = listOf("/m/gone1.flac", key(b), "/m/gone2.flac", key(a))
        val result = RootedScrollOrder.apply(listOf(a, b), order)
        assertEquals(listOf(2L, 1L), ids(result))
    }

    /**
     * TA1: Applies an order [other, twin] to three members in folder order [twinD (decomposed name), other, twinC
     *   (precomposed name)] where both twins have one NFC key; asserts the result is other, twinD, twinC.
     * TA2: Two files whose names differ only by how an accent was typed are one place in the order and stay
     *   together, in the order the folder lists them, instead of being split apart or one of them lost.
     * TA3: Preserves section 5.9 B.3 ("members sharing one key stay adjacent, in folder order") and the docket that twins
     *   cannot be reordered apart. Catches the mutation that swaps the twins (a tie broken by song id descending) or
     *   sends one of them to the tail.
     */
    @Test
    fun members_sharing_one_key_stay_adjacent_in_folder_order() {
        val twinD = song(1, fileName = "Café.flac")
        val other = song(2)
        val twinC = song(3, fileName = "Café.flac")
        assertEquals(key(twinD), key(twinC))
        val result = RootedScrollOrder.apply(listOf(twinD, other, twinC), listOf(key(other), key(twinC)))
        assertEquals(listOf(2L, 1L, 3L), ids(result))
    }

    /**
     * TA1: Keys a member whose file name is blank and asserts null; applies an order that holds the very path a blank
     *   name would join to ("/m/") and asserts the blank-named member still falls at the end, behind the keyed one.
     * TA2: A track the library holds without a file name cannot be given a place by the listener and simply stays at
     *   the end of the playlist, never taking another track's place or vanishing.
     * TA3: Preserves section 5.9 B.1 (a blank fileName is unkeyed and always falls in the tail). Catches the mutation that
     *   keys a blank name as its folder path: the order's "/m/" would then place it first.
     */
    @Test
    fun a_member_with_a_blank_file_name_has_no_key_and_always_falls_in_the_tail() {
        val blank = song(1, fileName = "")
        val named = song(2)
        assertNull(RootedScrollOrder.keyOf(blank))
        assertNull(RootedScrollOrder.keyOf(song(3, fileName = "   ")))
        val result = RootedScrollOrder.apply(listOf(blank, named), listOf("/m/", key(named)))
        assertEquals(listOf(2L, 1L), ids(result))
    }

    /**
     * TA1: Keys a member whose file name is decomposed (e + combining acute) and asserts the key is the precomposed
     *   path; applies a stored order written from the precomposed spelling and asserts that member is placed by it.
     * TA2: The order the listener made still holds for a file whose name the device stores in the other accent form
     *   (after a restore or a rescan): the track keeps its place instead of dropping to the end.
     * TA3: Preserves section 5.9 B.1 (`nfc(joinPath(folderPath, fileName))`, the M3U8 resolver's path identity). Catches
     *   the mutation that drops the normalization: the decomposed member is no longer found in the order and falls to
     *   the tail.
     */
    @Test
    fun the_key_is_the_nfc_path_so_a_decomposed_name_keeps_its_place() {
        val decomposed = song(1, fileName = "Café.flac", folder = "/m/Séance")
        val plain = song(2)
        assertEquals("/m/Séance/Café.flac", key(decomposed))
        assertEquals("/m/2.flac", key(plain))
        val result = RootedScrollOrder.apply(listOf(plain, decomposed), listOf("/m/Séance/Café.flac", key(plain)))
        assertEquals(listOf(1L, 2L), ids(result))
    }

    /**
     * TA1: Writes the order for old = [a, u1, u2, b] (u1, u2 have no present member) and visible = [b, a]; then for a
     *   second drag back to [a, b] over that written order; asserts [b, a, u1, u2] and then [a, u1, u2, b].
     * TA2: Tracks that are away from the folder keep their places in the playlist through any number of reorders: when
     *   they come back they are exactly where the listener left them, next to the track they followed.
     * TA3: Preserves section 5.9 B.4 and I14 (an unseen key keeps its place across reorders). Catches the mutation that
     *   drops the unseen keys, appends them at the end, or re-inserts them without their anchor.
     */
    @Test
    fun unseen_keys_follow_their_anchor_across_successive_reorders() {
        val first = RootedScrollOrder.writtenOrder(listOf("a", "u1", "u2", "b"), listOf("b", "a"))
        assertEquals(listOf("b", "a", "u1", "u2"), first)
        assertEquals(listOf("a", "u1", "u2", "b"), RootedScrollOrder.writtenOrder(first, listOf("a", "b")))
    }

    /**
     * TA1: Writes for old = [a, u1, u2, b, u3] with visible = [b, a], where u1 u2 are a run after a and u3 follows b;
     *   asserts [b, u3, a, u1, u2]: each run moved whole with its own anchor.
     * TA2: Several absent tracks that sat together stay together and keep their order; they are not scattered by a
     *   drag of the tracks around them.
     * TA3: Preserves section 5.9 B.4 ("a run of consecutive unseen keys moves as one group, in its old relative order").
     *   Catches the mutation that anchors the whole run to the last or first visible key, or reverses a run.
     */
    @Test
    fun a_run_of_unseen_keys_moves_as_one_group_with_its_own_anchor() {
        assertEquals(
            listOf("b", "u3", "a", "u1", "u2"),
            RootedScrollOrder.writtenOrder(listOf("a", "u1", "u2", "b", "u3"), listOf("b", "a")),
        )
    }

    /**
     * TA1: Writes for old = [u0, a, b] with visible = [b, a]; asserts the leading unseen key stays at the head:
     *   [u0, b, a]. Writes for old = [u1, u2] with visible = [x, y]; asserts [u1, u2, x, y].
     * TA2: A removed track that was first in the playlist is still first when it returns, whatever the listener
     *   drags in the meantime.
     * TA3: Preserves section 5.9 B.4 ("or at the head"). Catches the mutation that anchors a head run to the first
     *   visible key, or to the end.
     */
    @Test
    fun an_unseen_key_with_no_visible_predecessor_stays_at_the_head() {
        assertEquals(listOf("u0", "b", "a"), RootedScrollOrder.writtenOrder(listOf("u0", "a", "b"), listOf("b", "a")))
        assertEquals(listOf("u1", "u2", "x", "y"), RootedScrollOrder.writtenOrder(listOf("u1", "u2"), listOf("x", "y")))
    }

    /**
     * TA1: Writes with no visible keys over a non-empty old order; with both empty; and with old repeating a key and
     *   visible repeating a key; asserts the old order back, empty, and [b, a, u] (each key once, first wins).
     * TA2: A drag that somehow reports no rows, or a hand-edited file with a repeated entry, can never lose a stored place
     *   or write the same track twice.
     * TA3: Preserves I13 (the write builder is pure and total) and section 5.9 B.4 (both inputs de-duplicated). Catches the
     *   mutation that throws or returns empty on no visible keys, or leaves duplicates in the written order.
     */
    @Test
    fun the_write_builder_is_total_all_unseen_empty_and_duplicated_inputs() {
        assertEquals(listOf("u1", "u2"), RootedScrollOrder.writtenOrder(listOf("u1", "u2"), emptyList()))
        assertEquals(emptyList<String>(), RootedScrollOrder.writtenOrder(emptyList(), emptyList()))
        assertEquals(listOf("b", "a", "u"), RootedScrollOrder.writtenOrder(listOf("a", "a", "u", "b"), listOf("b", "b", "a")))
    }
}
