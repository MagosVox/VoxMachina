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

import com.voxmachinaaudio.player.data.FolderNode
import com.voxmachinaaudio.player.data.FolderTreeBuilder
import com.voxmachinaaudio.player.data.Song
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [RootedPickerModel]: the pure decisions behind the folder picker, the From Folder button and the create dialog
 * (Rite of the Rooted Scroll, G2, section 5.4, Ergonomicus rulings 3 and 4). Every case here is one an
 * unread, rebuilding, empty or opaque library could otherwise turn into a false statement (I4).
 *
 * Attestation charter: `Doctrine/test_attestation_charter.md` (`attestation.TA1`, `TA2`, `TA3`). Each test carries
 * its own block.
 */
class RootedPickerModelTest {

    private fun song(id: Long, folder: String = "/x") = Song(
        id = id, title = "T$id", artist = "A", album = "Al", albumId = 1L, durationMs = 1_000L,
        uri = "content://stub/$id", albumArtUri = null, folderPath = folder, dateAdded = 0L, fileName = "$id.flac",
    )

    private fun node(path: String, tracks: Int = 0, vararg children: FolderNode) =
        FolderNode(path, path.substringAfterLast('/'), children.toList(), List(tracks) { song(path.hashCode().toLong() * 100 + it) })

    private val rock = node("/m/Music/Rock", tracks = 2)
    private val live = node("/m/Music/Rock/Live", tracks = 3)
    private val rockWithLive = node("/m/Music/Rock", 2, live)
    private val music = node("/m/Music", 1, rockWithLive)
    private val root = node("/m", 0, music)
    private val phantom = node("volume:Empty", 0)
    private val other = FolderNode(FolderTreeBuilder.OTHER_SOURCES_PATH, "Other Sources", emptyList(), List(4) { song(900L + it) })

    /**
     * TA1: Builds a three-level tree plus a phantom root and the Other Sources node; asserts every node's
     *   recursive count is its own tracks plus all descendants', that the phantom maps to 0, and that the count
     *   of Other Sources is its own tracks.
     * TA2: Every folder's track count in the picker is its own tracks plus everything beneath it, so a folder
     *   never reads fewer tracks than one inside it, and an empty phantom root reads none. That the row's
     *   subtitle, the pinned action and the dialog's "subfolders on" number all read THIS one map is the
     *   screen's wiring, which the picker goldens (`PickerDepthRegular`, `PickerDepthCompact`) cover, not this test.
     * TA3: Preserves section 5.4.2 (one shared recursive count per tree) and Ergonomicus ruling 3.
     */
    @Test
    fun recursiveCounts_are_own_plus_descendants_in_one_map() {
        val counts = RootedPickerModel.recursiveCounts(listOf(root, phantom, other))
        assertEquals(6, counts["/m"])
        assertEquals(6, counts["/m/Music"])
        assertEquals(5, counts["/m/Music/Rock"])
        assertEquals(3, counts["/m/Music/Rock/Live"])
        assertEquals(0, counts["volume:Empty"])
        assertEquals(4, counts[FolderTreeBuilder.OTHER_SOURCES_PATH])
    }

    /**
     * TA1: Lists a node set holding a trackful node, a phantom, a trackless-childless node and Other Sources;
     *   asserts only the trackful node is listable, and `opaqueNode` finds the Other Sources node.
     * TA2: The picker offers only folders that hold tracks, directly or beneath them, and shows Other Sources
     *   apart, disabled, with its reason.
     * TA3: Preserves section 5.4.2 and the F4 rule (a folder is chosen from the library's own tree, never typed).
     */
    @Test
    fun listable_keeps_only_trackful_nodes_and_opaque_is_found_apart() {
        val nodes = listOf(root, phantom, other)
        val counts = RootedPickerModel.recursiveCounts(nodes)
        assertEquals(listOf("/m"), RootedPickerModel.listable(nodes, counts).map { it.path })
        assertEquals(FolderTreeBuilder.OTHER_SOURCES_PATH, RootedPickerModel.opaqueNode(nodes)?.path)
        assertNull(RootedPickerModel.opaqueNode(listOf(root)))
    }

    /**
     * TA1: Evaluates `posture` for: library not ready (any tree); ready, empty tree, settled and not settled;
     *   ready, only Other Sources; ready with a real folder.
     * TA2: The picker says nothing while the library cannot be known, says "no tracks" only once it is known and
     *   settled, says why when only untraceable sources remain, and otherwise lists folders.
     * TA3: Preserves I4 (no verdict over an unread or rebuilding library) and Ergonomicus ruling 4.
     */
    @Test
    fun posture_withholds_a_verdict_until_the_library_is_known() {
        val tree = listOf(root)
        val counts = RootedPickerModel.recursiveCounts(tree)
        assertEquals(PickerPosture.PENDING, RootedPickerModel.posture(false, true, tree, counts))
        assertEquals(PickerPosture.PENDING, RootedPickerModel.posture(false, false, emptyList(), emptyMap()))
        assertEquals(PickerPosture.NO_LIBRARY, RootedPickerModel.posture(true, true, emptyList(), emptyMap()))
        assertEquals(PickerPosture.PENDING, RootedPickerModel.posture(true, false, emptyList(), emptyMap()))
        val opaque = listOf(other)
        assertEquals(PickerPosture.ONLY_OPAQUE, RootedPickerModel.posture(true, true, opaque, RootedPickerModel.recursiveCounts(opaque)))
        assertEquals(PickerPosture.READY, RootedPickerModel.posture(true, true, tree, counts))
        assertEquals(PickerPosture.READY, RootedPickerModel.posture(true, false, tree, counts))
    }

    /**
     * TA1: Evaluates `settled` over the eight combinations of its three flags; finds a node deep in a tree, a
     *   missing path, and tests `stackResolves` on a good stack, an empty stack, and stacks with a wrong or
     *   skipped step.
     * TA2: A picker restored after process death resumes where it was only if the folders it names still exist
     *   beneath one another, and otherwise returns to the root rather than showing a stale path.
     * TA3: Preserves Ergonomicus ruling 2 (a restored drill path that no longer resolves falls back to the root)
     *   and I4 (settled is trusted, scan completed, and not scanning).
     */
    @Test
    fun settled_findNode_and_stackResolves() {
        val bools = listOf(false, true)
        for (r in bools) for (c in bools) for (s in bools) {
            assertEquals("r=$r c=$c s=$s", r && c && !s, RootedPickerModel.settled(r, c, s))
        }
        val tree = listOf(root)
        assertEquals("/m/Music/Rock/Live", RootedPickerModel.findNode(tree, "/m/Music/Rock/Live")?.path)
        assertNull(RootedPickerModel.findNode(tree, "/m/Nope"))
        assertTrue(RootedPickerModel.stackResolves(tree, emptyList()))
        assertTrue(RootedPickerModel.stackResolves(tree, listOf("/m", "/m/Music", "/m/Music/Rock")))
        assertFalse(RootedPickerModel.stackResolves(tree, listOf("/m", "/m/Music/Rock")))
        assertFalse(RootedPickerModel.stackResolves(tree, listOf("/gone")))
    }

    /**
     * TA1: Computes `liveCount` for a node with subfolders on and off, for a missing node, and for a node absent
     *   from the counts map.
     * TA2: The create dialog's count beside the switch is the folder's direct tracks with subfolders off and the
     *   whole subtree with them on; it never invents a number for a folder it cannot find.
     * TA3: Preserves section 5.4.3 (live count) and feeds I4: the zero that the dialog's warning fires on is the real
     *   count of the tree it is given. That the count is BLANK until the library is settled is `rootedLiveCount`'s
     *   rule, attested in `RootedCreateFlowTest`, not this function's.
     */
    @Test
    fun liveCount_follows_the_switch() {
        val counts = RootedPickerModel.recursiveCounts(listOf(root))
        val rockNode = RootedPickerModel.findNode(listOf(root), "/m/Music/Rock")
        assertNotNull(rockNode)
        assertEquals(2, RootedPickerModel.liveCount(rockNode, counts, includeSubfolders = false))
        assertEquals(5, RootedPickerModel.liveCount(rockNode, counts, includeSubfolders = true))
        assertEquals(0, RootedPickerModel.liveCount(null, counts, includeSubfolders = true))
        assertEquals(0, RootedPickerModel.liveCount(rockNode, emptyMap(), includeSubfolders = true))
    }

    /**
     * TA1: Asks `freeName` for a free base, a taken base, a base whose "(2)" is also taken, and a padded base.
     * TA2: The create dialog opens with the folder's own name, numbered only when another playlist already
     *   bears it, and never offers a name that would be refused at once.
     * TA3: Preserves section 5.4.3 (default name = the folder's leaf, free by the store's equality).
     */
    @Test
    fun freeName_numbers_only_when_taken() {
        assertEquals("Rock", RootedPickerModel.freeName("Rock", emptySet()))
        assertEquals("Rock (2)", RootedPickerModel.freeName("Rock", setOf("Rock")))
        assertEquals("Rock (3)", RootedPickerModel.freeName("Rock", setOf("Rock", "Rock (2)")))
        assertEquals("Rock", RootedPickerModel.freeName("  Rock  ", setOf("Other")))
    }

    /**
     * TA1: Evaluates `fromFolderGate` over the combinations of the library, the settled flag, the tree (empty, not
     *   empty, or NOT YET SPOKEN = null), the rule store, and its unreadability; asserts UNREADABLE wins, then WAITING
     *   for an unspoken library, rule store or tree, then EMPTY_TREE only when settled, else WAITING, else AVAILABLE.
     * TA2: From Folder is dimmed with no line while anything is still being read, the folder tree included (no flash
     *   of "the Archives hold no tracks" at cold start), dimmed with a reason once the library is settled and holds no
     *   folder, dimmed with a reason when the playlists cannot be saved, and live otherwise.
     * TA3: Preserves I4, Ergonomicus ruling 4, the struck wait line (a transient Loading shows no line) and the
     *   Veritas G2 Fixup A ruling (C2: the folder tree's empty seed is not an empty library). Catches the mutation that
     *   reads an unspoken (null) tree as empty.
     */
    @Test
    fun fromFolderGate_orders_its_reasons() {
        fun gate(ready: Boolean, settled: Boolean, empty: Boolean?, loaded: Boolean, unreadable: Boolean) =
            RootedPickerModel.fromFolderGate(ready, settled, empty, loaded, unreadable)
        assertEquals("an unspoken tree is waiting, never the empty-tree reason", FromFolderGate.WAITING, gate(true, true, null, true, false))
        assertEquals(FromFolderGate.UNREADABLE, gate(true, true, null, true, true))
        assertEquals(FromFolderGate.UNREADABLE, gate(true, true, false, true, true))
        assertEquals(FromFolderGate.UNREADABLE, gate(false, false, true, false, true))
        assertEquals(FromFolderGate.WAITING, gate(false, true, false, true, false))
        assertEquals(FromFolderGate.WAITING, gate(true, true, false, false, false))
        assertEquals(FromFolderGate.EMPTY_TREE, gate(true, true, true, true, false))
        assertEquals(FromFolderGate.WAITING, gate(true, false, true, true, false))
        assertEquals(FromFolderGate.AVAILABLE, gate(true, true, false, true, false))
        assertEquals(FromFolderGate.AVAILABLE, gate(true, false, false, true, false))
    }

    /**
     * TA1: Takes ONE library state through both decisions at once, for every library/settled/tree combination:
     *   a tree of only the Other Sources node, an empty tree, a built tree, over a ready or unready, settled or
     *   unsettled library. Asserts `fromFolderGate` equals `posture`'s verdict under the one mapping (PENDING to
     *   WAITING, NO_LIBRARY to EMPTY_TREE, READY to AVAILABLE) and, for the only-opaque tree, pins the intended
     *   pair: From Folder AVAILABLE while the picker it opens is ONLY_OPAQUE.
     * TA2: The button and the picker never tell two stories about the same library. A listener whose library
     *   holds only sources that cannot be traced to a folder can still open From Folder, and is told there, beside
     *   the disabled Other Sources row, why no folder can be chosen; the button is not dimmed with no reason.
     * TA3: Preserves I4 (one decision table over the library's state, not two) and Ergonomicus ruling 4. Catches the
     *   mutation that passes `settled = true` into the table (an empty tree of an unsettled library reads EMPTY_TREE
     *   where the posture says WAITING), the one that passes `librarySongsReady = true` (a not-ready library reads
     *   AVAILABLE or EMPTY_TREE where the posture says WAITING), and the one that negates `treeEmpty` (the built tree
     *   reads EMPTY_TREE or WAITING where the posture says AVAILABLE). It cannot catch a change to the ONLY_OPAQUE arm
     *   of `fromFolderGate`: that arm is unreachable, because the gate asks the table with `noneListable = false`, so
     *   a non-empty tree is AVAILABLE through READY either way. The ONLY_OPAQUE posture itself is held by the
     *   assertion on `posture` after the loop.
     */
    @Test
    fun the_gate_is_the_postures_verdict_mapped_and_an_only_opaque_tree_leaves_the_button_available() {
        val onlyOpaque = listOf(other)
        val built = listOf(root)
        val trees = listOf(emptyList(), onlyOpaque, built)
        val bools = listOf(false, true)
        for (tree in trees) for (ready in bools) for (settled in bools) {
            val posture = RootedPickerModel.posture(ready, settled, tree, RootedPickerModel.recursiveCounts(tree))
            val gate = RootedPickerModel.fromFolderGate(ready, settled, tree.isEmpty(), rootedLoaded = true, rootedUnreadable = false)
            val expected = when (posture) {
                PickerPosture.PENDING -> FromFolderGate.WAITING
                PickerPosture.NO_LIBRARY -> FromFolderGate.EMPTY_TREE
                PickerPosture.ONLY_OPAQUE, PickerPosture.READY -> FromFolderGate.AVAILABLE
            }
            assertEquals("tree=${tree.size} ready=$ready settled=$settled", expected, gate)
        }
        val opaqueCounts = RootedPickerModel.recursiveCounts(onlyOpaque)
        assertEquals(PickerPosture.ONLY_OPAQUE, RootedPickerModel.posture(true, true, onlyOpaque, opaqueCounts))
        assertEquals(FromFolderGate.AVAILABLE, RootedPickerModel.fromFolderGate(true, true, false, rootedLoaded = true, rootedUnreadable = false))
    }

    /**
     * TA1: Picks the NoTracks variant for: subfolders off and the folder in the tree; subfolders off and the
     *   folder absent; subfolders on and the folder in the tree.
     * TA2: The pointer "turn on Include subfolders" is said only where it is true; a moved or emptied folder
     *   gets the text that says the playlist fills again when tracks appear there.
     * TA3: Preserves Linguistica 6a / 6b and Ergonomicus O5 (witnessed or silent: a text that names a toggle
     *   is shown only when the toggle can help). Also asserts that a tree that has not spoken (null) witnesses
     *   nothing: 6a (Veritas G2 Fixup A, C2). Catches the mutation that reads a null tree as "folder present".
     */
    @Test
    fun noTracksVariant_is_direct_only_when_witnessed() {
        val tree = listOf(root)
        fun rule(folder: String, sub: Boolean) = RootedScroll("r", "R", folder, sub)
        assertEquals(RootedPickerModel.NoTracksVariant.DIRECT, RootedPickerModel.noTracksVariant(rule("/m/Music", false), tree))
        assertEquals(RootedPickerModel.NoTracksVariant.ABSENT, RootedPickerModel.noTracksVariant(rule("/gone", false), tree))
        assertEquals(RootedPickerModel.NoTracksVariant.ABSENT, RootedPickerModel.noTracksVariant(rule("/m/Music", true), tree))
        assertEquals(RootedPickerModel.NoTracksVariant.ABSENT, RootedPickerModel.noTracksVariant(rule("/m/Music", false), null))
    }

    /**
     * TA1: Passes `spokenTree` an empty tree before the library has loaded, an empty tree after it loaded with songs
     *   present, an empty tree after it loaded with none, and a built tree before and after it loaded.
     * TA2: The folder tree's empty seed is never read as "the library holds no folders": From Folder, the picker and
     *   the NoTracks text wait until the tree has really spoken, and a library that is truly empty is told so.
     * TA3: Preserves I4 (no verdict over an unread library) and the Veritas G2 Fixup A ruling C2. Catches the mutation
     *   that drops the loaded check or the songs-present check.
     */
    @Test
    fun spokenTree_is_null_until_the_tree_has_really_spoken() {
        assertNull(RootedPickerModel.spokenTree(emptyList(), libraryLoaded = false, songCount = 0))
        assertNull(RootedPickerModel.spokenTree(emptyList(), libraryLoaded = true, songCount = 3))
        assertEquals(emptyList<FolderNode>(), RootedPickerModel.spokenTree(emptyList(), libraryLoaded = true, songCount = 0))
        assertNull(RootedPickerModel.spokenTree(listOf(root), libraryLoaded = false, songCount = 3))
        assertEquals(listOf(root), RootedPickerModel.spokenTree(listOf(root), libraryLoaded = true, songCount = 3))
    }
}
