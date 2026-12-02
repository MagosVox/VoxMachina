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
import java.text.Collator
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [RootedMembership]: who belongs to a scroll, in what order, and which folders may be chosen. Pure JVM.
 * The collator is pinned to [Locale.ENGLISH] wherever order is asserted, so no assertion depends on the
 * machine's locale.
 *
 * Attestation charter: `Doctrine/test_attestation_charter.md` (`attestation.TA1`, `TA2`, `TA3`). Each
 * test carries its own block.
 */
class RootedMembershipTest {

    private fun collator(): Collator = Collator.getInstance(Locale.ENGLISH).apply { strength = Collator.SECONDARY }

    private fun song(
        id: Long,
        folderPath: String,
        album: String = "Album",
        disc: Int? = null,
        track: Int? = null,
        title: String = "T$id",
        fileName: String = "$id.flac",
    ): Song = Song(
        id = id,
        title = title,
        artist = "Artist",
        album = album,
        albumId = album.hashCode().toLong(),
        durationMs = 200_000L,
        uri = "content://stub/$id",
        albumArtUri = null,
        folderPath = folderPath,
        dateAdded = 0L,
        trackNumber = track,
        discNumber = disc,
        fileName = fileName,
    )

    private fun rule(folder: String, include: Boolean) = RootedScroll("id", "Name", folder, include)

    private fun ids(rule: RootedScroll, songs: List<Song>): List<Long> =
        RootedMembership.members(rule, songs, collator()).map { it.id }

    private val rockLibrary = listOf(
        song(1, "/Music/Rock"),
        song(2, "/Music/Rock/Live"),
        song(3, "/Music/Rock/Live/1999"),
        song(4, "/Music/Rockabilly"),
        song(5, "/Music"),
        song(6, "/Podcasts"),
    )

    /**
     * TA1: Evaluates a rule on `/Music/Rock` with subfolders on over a library holding `/Music/Rock`, two
     *   deeper descendants, the sibling `/Music/Rockabilly`, the parent `/Music` and an unrelated folder.
     * TA2: A scroll over "Rock" plays Rock and what is under it, and never leaks the neighbouring folder
     *   whose name merely begins the same way.
     * TA3: Preserves Rooted Scroll §5.3 (the segment-safe prefix matcher `isWithinGrantedScope`, EG-INV-5:
     *   one prefix-matcher, no third) and I2.
     */
    @Test
    fun with_subfolders_a_sibling_sharing_a_string_prefix_is_not_a_member() {
        assertEquals(setOf(1L, 2L, 3L), ids(rule("/Music/Rock", true), rockLibrary).toSet())
    }

    /**
     * TA1: Evaluates the same library with subfolders off, on `/Music/Rock`.
     * TA2: "This folder only" plays exactly the tracks sitting in that folder, none from folders beneath it.
     * TA3: Preserves Rooted Scroll §5.3 (`includeSubfolders = false` is `folderPath.trimEnd('/') == folder`)
     *   and I2.
     */
    @Test
    fun without_subfolders_only_the_folder_itself_is_a_member() {
        assertEquals(listOf(1L), ids(rule("/Music/Rock", false), rockLibrary))
    }

    /**
     * TA1: Tests a row whose folder path ends in a slash against rules on the same folder, subfolders on
     *   and off.
     * TA2: A track the scanner recorded as `/Music/Rock/` is in the Rock scroll like any other Rock track.
     * TA3: Preserves Rooted Scroll §5.3 (membership is by the trimmed folder, as `FolderTreeBuilder` groups).
     */
    @Test
    fun a_trailing_slash_on_the_row_does_not_change_membership() {
        val slashed = listOf(song(1, "/Music/Rock/"))
        assertEquals(listOf(1L), ids(rule("/Music/Rock", true), slashed))
        assertEquals(listOf(1L), ids(rule("/Music/Rock", false), slashed))
    }

    /**
     * TA1: Evaluates rules on `/Music/Rock` (both modes) and on the blank folder over rows whose folder is a
     *   `volume:relPath` form, an opaque `saf:` authority form, and the empty string.
     * TA2: Rows the library cannot place in a real folder never appear in an ordinary scroll, and a damaged
     *   rule with no folder claims nothing.
     * TA3: Preserves Rooted Scroll §5.3 (predicate over `volume:relPath`, `saf:` and `""` rows) and the
     *   by-construction tie to `FolderNode.tracks`, which never holds an empty-path row.
     */
    @Test
    fun volume_saf_and_empty_rows_are_never_members_of_an_ordinary_or_blank_rule() {
        val odd = listOf(
            song(1, "volume:Music/Rock"),
            song(2, "saf:authority/doc"),
            song(3, ""),
            song(4, "/Music/Rock"),
        )
        assertEquals(listOf(4L), ids(rule("/Music/Rock", true), odd))
        assertEquals(listOf(4L), ids(rule("/Music/Rock", false), odd))
        assertEquals(emptyList<Long>(), ids(rule("", true), odd))
        assertEquals(emptyList<Long>(), ids(rule("", false), odd))
    }

    /**
     * TA1: Builds the real folder tree from a mixed library (nested folders, a trailing-slash row, a
     *   `saf:` row, a bare volume-root row) and, for every selectable node, compares the scroll's member
     *   set with subfolders off to that node's own `tracks`.
     * TA2: "This folder only" shows exactly what the folder browser shows in that folder; the two surfaces
     *   never disagree about a folder's contents.
     * TA3: Preserves Rooted Scroll §5.3 ("the same set as `FolderNode.tracks` by construction") against the
     *   real `FolderTreeBuilder`, so a future change to either grouping fails here.
     */
    @Test
    fun without_subfolders_the_member_set_is_exactly_the_folder_nodes_tracks() {
        val library = listOf(
            song(1, "/storage/emulated/0"),
            song(2, "/storage/emulated/0/Music"),
            song(3, "/storage/emulated/0/Music/"),
            song(4, "/storage/emulated/0/Music/Rock"),
            song(5, "/storage/emulated/0/Music/Rock/Live"),
            song(6, "/storage/1234-ABCD/Jazz"),
            song(7, "saf:authority/doc"),
        )
        val tree = FolderTreeBuilder.build(library)
        val nodes = generateSequence(tree) { level -> level.flatMap { it.subfolders }.takeIf { it.isNotEmpty() } }
            .flatten().toList()
        var compared = 0
        for (node in nodes.filter { RootedMembership.isSelectable(it) }) {
            assertEquals(
                "node ${node.path}",
                node.tracks.map { it.id }.toSet(),
                ids(rule(node.path, false), library).toSet(),
            )
            compared++
        }
        assertTrue("the tree held selectable nodes", compared >= 5)
    }

    /**
     * TA1: Builds the tree from one `volume:relPath` row and asks whether its only (phantom) root may be
     *   chosen; builds a tree with an Other Sources node and a real folder and asks the same of each.
     * TA2: The picker never offers a folder that holds nothing or is not a real place, so a listener cannot
     *   create a scroll that is empty from birth by choosing a phantom.
     * TA3: Preserves Rooted Scroll §5.1 (selectable only if the recursive subtree holds at least one track;
     *   Other Sources and the trackless phantom roots excluded; pinned by a one-row test).
     */
    @Test
    fun a_phantom_root_and_other_sources_are_not_selectable() {
        val phantom = FolderTreeBuilder.build(listOf(song(1, "volume:Music/Rock")))
        assertEquals(1, phantom.size)
        assertTrue(phantom[0].tracks.isEmpty())
        assertFalse(RootedMembership.isSelectable(phantom[0]))

        val mixed = FolderTreeBuilder.build(listOf(song(1, "saf:authority/doc"), song(2, "/storage/emulated/0/Music")))
        val other = mixed.single { it.path == FolderTreeBuilder.OTHER_SOURCES_PATH }
        assertTrue(other.tracks.isNotEmpty())
        assertFalse(RootedMembership.isSelectable(other))
        assertTrue(RootedMembership.isSelectable(mixed.single { it.path != FolderTreeBuilder.OTHER_SOURCES_PATH }))
    }

    /**
     * TA1: Asks selectability of a container folder with no direct tracks whose only tracks sit two levels
     *   down, of a track-bearing leaf, and of a hand-built folder subtree holding no track anywhere.
     * TA2: A folder that holds music only in its subfolders can still be chosen as a scroll (with
     *   subfolders on it fills), while an empty branch cannot.
     * TA3: Preserves Rooted Scroll §5.1 (the recursive subtree, not the direct tracks, decides).
     */
    @Test
    fun selectability_follows_the_recursive_subtree_not_the_direct_tracks() {
        val tree = FolderTreeBuilder.build(listOf(song(1, "/storage/emulated/0/Music/Rock/Live")))
        val volume = tree.single()
        val music = volume.subfolders.single()
        assertTrue(volume.tracks.isEmpty() && music.tracks.isEmpty())
        assertTrue(RootedMembership.isSelectable(volume))
        assertTrue(RootedMembership.isSelectable(music))
        assertTrue(RootedMembership.isSelectable(music.subfolders.single().subfolders.single()))

        val empty = FolderNode("/x", "x", listOf(FolderNode("/x/y", "y", emptyList(), emptyList())), emptyList())
        assertFalse(RootedMembership.isSelectable(empty))
    }

    /**
     * TA1: Orders a single folder holding two albums whose tracks arrive interleaved by track number.
     * TA2: A flat folder of loose tracks from several albums plays album by album, never interleaving
     *   track 1 of one record with track 1 of another.
     * TA3: Preserves Rooted Scroll §5.3 (order: folder, then the `sortSongsByAlbumThenTrack` shape, album
     *   axis first) and I6 (the order shown is the order that plays).
     */
    @Test
    fun a_flat_folder_of_mixed_albums_plays_album_by_album() {
        val songs = listOf(
            song(1, "/m", album = "Beta", track = 1),
            song(2, "/m", album = "Alpha", track = 2),
            song(3, "/m", album = "Beta", track = 2),
            song(4, "/m", album = "Alpha", track = 1),
            song(5, "/m", album = "<unknown>", track = 1),
        )
        assertEquals(listOf(4L, 2L, 1L, 3L, 5L), ids(rule("/m", true), songs))
    }

    /**
     * TA1: Orders tracks spread over two sibling subfolders and a trailing-slash spelling of one of them,
     *   with a second disc and a missing track number, under a rule on the parent.
     * TA2: The scroll plays folder by folder in folder order; within a folder by disc then track; and a
     *   folder written two ways is still one run.
     * TA3: Preserves Rooted Scroll §5.3 (folder key first, then album, disc, track, title) and I6.
     */
    @Test
    fun disc_and_track_order_holds_within_each_subfolder_and_subfolders_follow_folder_order() {
        val songs = listOf(
            song(1, "/m/b", album = "X", track = 1),
            song(2, "/m/a", album = "X", disc = 2, track = 1),
            song(3, "/m/a/", album = "X", disc = 1, track = 3),
            song(4, "/m/a", album = "X", disc = 1, track = 1),
            song(5, "/m/a", album = "X", disc = 1, track = null, title = "Zed"),
        )
        // /m/a: disc 1 -> track 1 (4), track 3 (3), no number (5); disc 2 -> (2). Then /m/b.
        assertEquals(listOf(4L, 3L, 5L, 2L, 1L), ids(rule("/m", true), songs))
    }

    /**
     * TA1: Orders rows that tie on folder, album, disc, track and title, differing only in file name, and
     *   then rows that tie on file name too, differing only in id; once with the feed reversed.
     * TA2: The order never reshuffles between two reads of the same library, whatever order the database
     *   hands rows back, so the list a listener sees is the list that plays.
     * TA3: Preserves Rooted Scroll §5.3 (then fileName, then id: a total order) and I6.
     */
    @Test
    fun ties_break_by_file_name_then_id_and_do_not_depend_on_feed_order() {
        val songs = listOf(
            song(9, "/m", track = 1, title = "Same", fileName = "b.flac"),
            song(7, "/m", track = 1, title = "Same", fileName = "a.flac"),
            song(8, "/m", track = 1, title = "Same", fileName = "a.flac"),
        )
        val expected = listOf(7L, 8L, 9L)
        assertEquals(expected, ids(rule("/m", true), songs))
        assertEquals(expected, ids(rule("/m", true), songs.reversed()))
    }
}
