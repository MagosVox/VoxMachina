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

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The one decision behind the Folders list's scroll position (Rite of the Arrayed Shelf, Gate 1): whether the list
 * returns to the top, given the path the list was last seen in and the path of the folder now shown. The composed
 * list, its saved slot and the restore after turning the phone are attested by the instrumented
 * `FolderScrollResetComposeTest`, and where LibraryScreen holds them by `ArrayedShelfG1FolderScrollGrepTest`; what is
 * decided WITHOUT a composition is decided here.
 *
 * Attestation charter: `Doctrine/test_attestation_charter.md` (`attestation.TA1`, `TA2`, `TA3`). Each test carries
 * its own block.
 */
class FolderScrollResetTest {

    /**
     * TA1: Asks `shouldResetFolderScroll` with a never-written slot (null) and a leaf folder's path; asserts it answers
     *   true.
     * TA2: The first time the listener opens a folder, the list starts at the top of that folder.
     * TA3: Preserves Arrayed Shelf lock §5.5 / I-AS-8 (the list returns to the top when a different folder is opened).
     *   Catches the mutation that answers false for an unset slot (the first folder would open at whatever
     *   position the list held).
     */
    @Test
    fun an_unset_slot_against_a_leaf_resets_the_list() {
        assertTrue(shouldResetFolderScroll(savedPath = null, currentPath = "/music/Album"))
    }

    /**
     * TA1: Asks `shouldResetFolderScroll` with the same path on both sides (a leaf, and the root's null on both);
     *   asserts it answers false each time.
     * TA2: Coming back to the Folders tab, closing Now Playing, or a rescan that finds the same folder
     *   leaves the list exactly where the listener had scrolled it.
     * TA3: Preserves Arrayed Shelf lock §5.5 / I-AS-8 ("Leaving and returning by any path restores the prior position
     *   on the first frame"; a rescan within the same folder no longer resets the list). Catches the mutation that
     *   always answers true (the position is lost on every re-entry and every rescan), or that treats null-against-null
     *   as a change.
     */
    @Test
    fun equal_paths_leave_the_list_where_it_is() {
        assertFalse(shouldResetFolderScroll(savedPath = "/music/Album", currentPath = "/music/Album"))
        assertFalse(shouldResetFolderScroll(savedPath = null, currentPath = null))
    }

    /**
     * TA1: Asks `shouldResetFolderScroll` with two different leaf paths (including a path that only extends the other
     *   by a name segment, and one that differs only by case); asserts it answers true each time.
     * TA2: Opening a different folder, whether a sibling, a subfolder, or the parent one came from, lands the list at
     *   the top.
     * TA3: Preserves Arrayed Shelf lock §5.5 / I-AS-8 (returns to the top only when the listener opens a different
     *   folder). Catches the mutation that always answers false (a new folder opens at the old folder's scroll position),
     *   a prefix or case-insensitive comparison (a child or a differently-cased folder would keep the old position).
     */
    @Test
    fun different_paths_reset_the_list() {
        assertTrue(shouldResetFolderScroll(savedPath = "/music/A", currentPath = "/music/B"))
        assertTrue(shouldResetFolderScroll(savedPath = "/music/A", currentPath = "/music/A/Disc 1"))
        assertTrue(shouldResetFolderScroll(savedPath = "/music/A/Disc 1", currentPath = "/music/A"))
        assertTrue(shouldResetFolderScroll(savedPath = "/music/a", currentPath = "/music/A"))
    }

    /**
     * TA1: Asks `shouldResetFolderScroll` with a saved leaf path against the root's null (what a process death leaves:
     *   the slot is saved, the folder is not), and with the root's null saved against a leaf (opening a folder from
     *   the root); asserts it answers true both ways.
     * TA2: After the app was killed and reopened, the Folders tab shows the root and the list starts at its top rather
     *   than at the position of a folder that is no longer open; opening a folder from the root starts it at the top.
     * TA3: Preserves Arrayed Shelf lock §5.5 ("After process death the root's null path differs from the saved leaf, so
     *   the list resets to the top"). Catches the mutation that treats a null path as "no change" (a stale position
     *   carried onto the root list after process death, or onto a folder opened from the root).
     */
    @Test
    fun the_root_against_a_saved_leaf_resets_the_list_both_ways() {
        assertTrue(shouldResetFolderScroll(savedPath = "/music/Album", currentPath = null))
        assertTrue(shouldResetFolderScroll(savedPath = null, currentPath = "/music/Album"))
    }
}
