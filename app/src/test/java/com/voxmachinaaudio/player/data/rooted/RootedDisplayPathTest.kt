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
import org.junit.Test

/**
 * [RootedDisplayPath]: the one producer of a volume's and a folder path's listener-facing name (Rite of the
 * Rooted Scroll, G2, Linguistica section 0).
 *
 * Attestation charter: `Doctrine/test_attestation_charter.md` (`attestation.TA1`, `TA2`, `TA3`). Each test carries
 * its own block.
 */
class RootedDisplayPathTest {

    private fun song(id: Long, folder: String) = Song(
        id = id, title = "T$id", artist = "A", album = "Al", albumId = 1L, durationMs = 1_000L,
        uri = "content://stub/$id", albumArtUri = null, folderPath = folder, dateAdded = 0L, fileName = "$id.flac",
    )

    private fun node(path: String, vararg children: FolderNode, tracks: List<Song> = emptyList()) =
        FolderNode(path, path.substringAfterLast('/'), children.toList(), tracks)

    /**
     * TA1: Labels an internal volume, one removable card, two removable cards, an unknown `/storage/<x>` mount
     *   and a root outside `/storage`; asserts each label, with the serial added only at two or more cards.
     * TA2: The picker, the card footer and the create dialog name the phone's own storage "Internal storage" and
     *   a lone SD card "Removable storage"; two cards are told apart by their serial, so two rows never read alike.
     * TA3: Preserves the `LibraryRootsScreen` idiom the object mirrors and Linguistica section 0 (a path never
     *   reads two ways).
     */
    @Test
    fun volume_labels_follow_the_roots_idiom() {
        assertEquals("Internal storage", RootedDisplayPath.volumeLabel("/storage/emulated/0", 0))
        assertEquals("Removable storage", RootedDisplayPath.volumeLabel("/storage/A1B2-C3D4", 1))
        assertEquals("Removable storage (A1B2-C3D4)", RootedDisplayPath.volumeLabel("/storage/A1B2-C3D4", 2))
        assertEquals("External · usbdrive", RootedDisplayPath.volumeLabel("/storage/usbdrive", 0))
        assertEquals("sdcard", RootedDisplayPath.volumeLabel("/sdcard", 0))
    }

    /**
     * TA1: Builds display strings for a volume root, a folder two levels down, and a folder on a removable card
     *   (one card and two); asserts the segments, the joined string with the no-break chevron separator, and the
     *   leaf name (the volume label at a root).
     * TA2: A folder reads as its volume's name, then its segments, joined so a wrapped line never begins with
     *   the chevron; a volume root reads as the volume alone.
     * TA3: Preserves Linguistica section 0 and Geometricus item 2 (the separator is the no-break space and the chevron).
     */
    @Test
    fun segments_display_and_leaf_name() {
        assertEquals(listOf("Internal storage"), RootedDisplayPath.segments("/storage/emulated/0", 0))
        assertEquals(
            listOf("Internal storage", "Music", "Rock"),
            RootedDisplayPath.segments("/storage/emulated/0/Music/Rock", 0),
        )
        assertEquals(
            "Internal storage" + RootedDisplayPath.SEPARATOR + "Music" + RootedDisplayPath.SEPARATOR + "Rock",
            RootedDisplayPath.display("/storage/emulated/0/Music/Rock", 0),
        )
        assertEquals("the separator opens with a no-break space and holds the chevron", " › ", RootedDisplayPath.SEPARATOR)
        assertEquals("Internal storage", RootedDisplayPath.leafName("/storage/emulated/0", 0))
        assertEquals("Rock", RootedDisplayPath.leafName("/storage/emulated/0/Music/Rock", 0))
        assertEquals("Removable storage", RootedDisplayPath.leafName("/storage/A1B2-C3D4/", 1))
        assertEquals(
            listOf("Removable storage (A1B2-C3D4)", "Jazz"),
            RootedDisplayPath.segments("/storage/A1B2-C3D4/Jazz", 2),
        )
    }

    /**
     * TA1: Counts removable volumes over a list of volume roots with repeats, over the folders of rules on two cards and
     *   one internal volume, and over a tree built by `FolderTreeBuilder.build` from songs on two cards and internal
     *   storage.
     * TA2: The serial appears exactly when two distinct cards are known to the library, whatever the number of
     *   folders on each.
     * TA3: Preserves Linguistica section 0 (two cards are never two identical rows).
     */
    @Test
    fun removable_volumes_are_counted_distinct() {
        assertEquals(1, RootedDisplayPath.removableCountOfRoots(listOf("/storage/A1B2-C3D4", "/storage/A1B2-C3D4", "/storage/emulated/0")))
        assertEquals(
            2,
            RootedDisplayPath.removableCountOf(
                emptyList(),
                listOf(rule("a", "/storage/A1B2-C3D4/X"), rule("b", "/storage/A1B2-C3D4/Y"), rule("c", "/storage/0000-1111/Z"), rule("d", "/storage/emulated/0/M")),
            ),
        )
        assertEquals(
            2,
            RootedDisplayPath.removableCountOf(
                FolderTreeBuilder.build(
                    listOf(song(1, "/storage/A1B2-C3D4/Jazz"), song(2, "/storage/0000-1111/Rock"), song(3, "/storage/emulated/0/Music")),
                ),
                emptyList(),
            ),
        )
        assertEquals(0, RootedDisplayPath.removableCountOf(emptyList(), emptyList()))
    }

    private fun rule(id: String, folder: String) = RootedScroll(id, id, folder, includeSubfolders = true)

    /**
     * TA1: Counts removable volumes over a tree holding only card A's root, with two rules whose folders sit on card A
     *   and on card B (B has been ejected, so the tree no longer has it); compares the count over ALL the rules with
     *   the count over the tree and ONE rule (the second card's), which is what the detail page used to compute.
     * TA2: With two cards known to the Engine, the playlist on card A reads "Removable storage (A1B2-C3D4)" on the
     *   list AND on its own page; before, the page counted one card and dropped the serial, so the same folder read two
     *   ways. The ejected second card still counts, so the serial stays.
     * TA3: Preserves Linguistica section 0 (two cards are never two identical rows) and the KDoc promise that a volume
     *   label "never reads two ways". Catches the mutation that counts the tree and only the opened rule.
     */
    @Test
    fun one_recipe_counts_the_ejected_second_card_so_the_card_and_the_page_agree() {
        val tree = listOf(node("/storage/A1B2-C3D4"), node("/storage/emulated/0"))
        val onA = rule("a", "/storage/A1B2-C3D4/Music")
        val onB = rule("b", "/storage/0000-1111/Music")
        val all = RootedDisplayPath.removableCountOf(tree, listOf(onA, onB))
        assertEquals("both cards are known through the rules", 2, all)
        assertEquals("the page that is handed ONE rule would count a single card", 1, RootedDisplayPath.removableCountOf(tree, listOf(onA)))
        assertEquals(
            "Removable storage (A1B2-C3D4)" + RootedDisplayPath.SEPARATOR + "Music",
            RootedDisplayPath.display(onA.folder, all),
        )
    }

    /**
     * TA1: Asserts `FolderTreeBuilder.volumeRootOf`, the one per-path volume-root rule, against literal roots for
     *   internal storage (a user id of 0 and of 10), a card, a bare `/storage`, a `/storage/<x>` mount, a
     *   non-`/storage` root and the empty path; then builds a real tree with `FolderTreeBuilder.build` over songs
     *   on those volumes and asserts the built root paths equal the literal set (so the builder takes its roots
     *   from that same rule) and that every built root is its own volume root.
     * TA2: A volume label is attached to the same root the Elected Ground and the picker list, so a folder
     *   never carries the label of a different volume than the one it lives on.
     * TA3: Preserves the one-rule contract in `RootedDisplayPath`'s KDoc (the display path and the tree builder
     *   share `FolderTreeBuilder.volumeRootOf`) and the `FolderTreeBuilder.detectVolumeRoots` rule. Catches the
     *   mutation that changes a branch of `volumeRootOf` (for example the emulated user-id segment), which moves
     *   a literal root.
     */
    @Test
    fun volumeRootOf_is_the_one_rule_the_tree_builder_and_the_display_share() {
        assertEquals("/storage/emulated/0", FolderTreeBuilder.volumeRootOf("/storage/emulated/0/Music/Rock"))
        assertEquals("/storage/emulated/10", FolderTreeBuilder.volumeRootOf("/storage/emulated/10/Other"))
        assertEquals("/storage/A1B2-C3D4", FolderTreeBuilder.volumeRootOf("/storage/A1B2-C3D4/Jazz"))
        assertEquals("/storage/0000-1111", FolderTreeBuilder.volumeRootOf("/storage/0000-1111"))
        assertEquals("/storage/usbdrive", FolderTreeBuilder.volumeRootOf("/storage/usbdrive/Disk"))
        assertEquals("/storage", FolderTreeBuilder.volumeRootOf("/storage"))
        assertEquals("/data", FolderTreeBuilder.volumeRootOf("/data/local/Music"))
        assertEquals("/", FolderTreeBuilder.volumeRootOf(""))
        val folders = listOf(
            "/storage/emulated/0/Music/Rock", "/storage/emulated/0/Podcasts",
            "/storage/A1B2-C3D4/Jazz", "/storage/0000-1111",
            "/storage/usbdrive/Disk", "/data/local/Music", "/storage/emulated/10/Other",
        )
        val tree = FolderTreeBuilder.build(folders.mapIndexed { i, f -> song(i.toLong(), f) })
        assertEquals(
            setOf(
                "/storage/emulated/0", "/storage/A1B2-C3D4", "/storage/0000-1111",
                "/storage/usbdrive", "/data", "/storage/emulated/10",
            ),
            tree.map { it.path }.toSet(),
        )
        tree.forEach { assertEquals(it.path, FolderTreeBuilder.volumeRootOf(it.path)) }
    }
}
