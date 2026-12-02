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
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for [FolderTreeBuilder].
 *
 * Rite of the Winding Stair — Gate 0.
 */
class FolderTreeBuilderTest {

    // -------------------------------------------------------------------------
    // isDirectChild — internal helper
    // -------------------------------------------------------------------------

    @Test
    fun `isDirectChild returns true for immediate child`() {
        assertTrue(FolderTreeBuilder.isDirectChild("/music", "/music/rock"))
    }

    @Test
    fun `isDirectChild returns false for grandchild`() {
        assertFalse(FolderTreeBuilder.isDirectChild("/music", "/music/rock/pop"))
    }

    @Test
    fun `isDirectChild returns false for self`() {
        assertFalse(FolderTreeBuilder.isDirectChild("/music", "/music"))
    }

    @Test
    fun `isDirectChild returns false for sibling with shared prefix`() {
        // "/music/rock" must NOT be considered a child of "/music/r"
        assertFalse(FolderTreeBuilder.isDirectChild("/music/r", "/music/rock"))
    }

    @Test
    fun `isDirectChild returns false when candidate does not start with parent`() {
        assertFalse(FolderTreeBuilder.isDirectChild("/music", "/other/rock"))
    }

    // -------------------------------------------------------------------------
    // build — empty input
    // -------------------------------------------------------------------------

    @Test
    fun `build returns empty list for empty song list`() {
        val result = FolderTreeBuilder.build(emptyList())
        assertTrue(result.isEmpty())
    }

    // -------------------------------------------------------------------------
    // build — single song in a subfolder
    // -------------------------------------------------------------------------

    @Test
    fun `build with single song in subfolder produces correct tree`() {
        val songs = listOf(song(1, "/storage/emulated/0/Music"))
        val roots = FolderTreeBuilder.build(songs)

        assertEquals(1, roots.size)
        val root = roots[0]
        assertEquals("/storage/emulated/0", root.path)
        assertEquals("0", root.name)
        assertEquals(0, root.tracks.size) // song is not directly in root

        assertEquals(1, root.subfolders.size)
        val music = root.subfolders[0]
        assertEquals("/storage/emulated/0/Music", music.path)
        assertEquals("Music", music.name)
        assertEquals(1, music.tracks.size)
        assertEquals(1L, music.tracks[0].id)
        assertEquals(0, music.subfolders.size)
    }

    // -------------------------------------------------------------------------
    // build — multiple songs in the same folder
    // -------------------------------------------------------------------------

    @Test
    fun `build with multiple songs in same folder groups them together`() {
        val songs = listOf(
            song(1, "/storage/emulated/0/Music"),
            song(2, "/storage/emulated/0/Music"),
            song(3, "/storage/emulated/0/Music"),
        )
        val roots = FolderTreeBuilder.build(songs)

        assertEquals(1, roots.size)
        val music = roots[0].subfolders[0]
        assertEquals(3, music.tracks.size)
        assertEquals(0, music.subfolders.size)
    }

    // -------------------------------------------------------------------------
    // build — sibling folders (flat, same volume)
    // -------------------------------------------------------------------------

    @Test
    fun `build with songs in sibling folders creates two subfolder nodes`() {
        val songs = listOf(
            song(1, "/storage/emulated/0/Rock"),
            song(2, "/storage/emulated/0/Jazz"),
        )
        val roots = FolderTreeBuilder.build(songs)

        assertEquals(1, roots.size)
        val root = roots[0]
        assertEquals(0, root.tracks.size)
        assertEquals(2, root.subfolders.size)

        // Subfolders are sorted alphabetically — Jazz before Rock
        assertEquals("Jazz", root.subfolders[0].name)
        assertEquals("Rock", root.subfolders[1].name)
    }

    // -------------------------------------------------------------------------
    // build — nested folders (intermediate node generation)
    // -------------------------------------------------------------------------

    @Test
    fun `build with nested folders creates intermediate nodes`() {
        val songs = listOf(
            song(1, "/storage/emulated/0/Music/Rock/Classic"),
        )
        val roots = FolderTreeBuilder.build(songs)

        assertEquals(1, roots.size)
        val root = roots[0] // /storage/emulated/0
        assertEquals(0, root.tracks.size)

        // Intermediate: Music
        assertEquals(1, root.subfolders.size)
        val music = root.subfolders[0]
        assertEquals("/storage/emulated/0/Music", music.path)
        assertEquals(0, music.tracks.size) // no direct tracks in Music

        // Intermediate: Rock
        assertEquals(1, music.subfolders.size)
        val rock = music.subfolders[0]
        assertEquals("/storage/emulated/0/Music/Rock", rock.path)
        assertEquals(0, rock.tracks.size) // no direct tracks in Rock

        // Leaf: Classic
        assertEquals(1, rock.subfolders.size)
        val classic = rock.subfolders[0]
        assertEquals("/storage/emulated/0/Music/Rock/Classic", classic.path)
        assertEquals(1, classic.tracks.size)
        assertEquals(0, classic.subfolders.size)
    }

    // -------------------------------------------------------------------------
    // build — two storage volumes
    // -------------------------------------------------------------------------

    @Test
    fun `build with songs across two volumes produces two root nodes`() {
        val songs = listOf(
            song(1, "/storage/emulated/0/Music"),
            song(2, "/storage/ABCD-1234/Downloads"),
        )
        val roots = FolderTreeBuilder.build(songs)

        assertEquals(2, roots.size)
        val paths = roots.map { it.path }.toSet()
        assertTrue("/storage/emulated/0" in paths)
        assertTrue("/storage/ABCD-1234" in paths)

        val internal = roots.first { it.path == "/storage/emulated/0" }
        assertEquals(1, internal.subfolders.size)
        assertEquals("Music", internal.subfolders[0].name)
        assertEquals(1, internal.subfolders[0].tracks.size)

        val sdCard = roots.first { it.path == "/storage/ABCD-1234" }
        assertEquals(1, sdCard.subfolders.size)
        assertEquals("Downloads", sdCard.subfolders[0].name)
        assertEquals(1, sdCard.subfolders[0].tracks.size)
    }

    // -------------------------------------------------------------------------
    // build — tracks directly at volume root
    // -------------------------------------------------------------------------

    @Test
    fun `build assigns songs at volume root to that volume node's tracks`() {
        val songs = listOf(
            song(1, "/storage/emulated/0"),
        )
        val roots = FolderTreeBuilder.build(songs)

        assertEquals(1, roots.size)
        val root = roots[0]
        assertEquals("/storage/emulated/0", root.path)
        assertEquals(1, root.tracks.size)
        assertEquals(1L, root.tracks[0].id)
        assertEquals(0, root.subfolders.size)
    }

    @Test
    fun `build mixes volume-root tracks with subfolder tracks correctly`() {
        val songs = listOf(
            song(1, "/storage/emulated/0"),           // directly at volume root
            song(2, "/storage/emulated/0/Music"),     // in a subfolder
        )
        val roots = FolderTreeBuilder.build(songs)

        assertEquals(1, roots.size)
        val root = roots[0]
        assertEquals(1, root.tracks.size)  // only the root-level song
        assertEquals(1L, root.tracks[0].id)

        assertEquals(1, root.subfolders.size)
        val music = root.subfolders[0]
        assertEquals(1, music.tracks.size)
        assertEquals(2L, music.tracks[0].id)
    }

    // -------------------------------------------------------------------------
    // build — deeply nested (5+ levels)
    // -------------------------------------------------------------------------

    @Test
    fun `build with deeply nested path (5 levels below volume root) creates full chain`() {
        val songs = listOf(
            song(1, "/storage/emulated/0/A/B/C/D/E"),
        )
        val roots = FolderTreeBuilder.build(songs)

        assertEquals(1, roots.size)

        // Walk down the chain
        var node = roots[0]
        assertEquals("/storage/emulated/0", node.path)
        assertEquals(0, node.tracks.size)

        val expectedPath = listOf("A", "B", "C", "D", "E")
        val basePrefix = "/storage/emulated/0"
        for ((i, segment) in expectedPath.withIndex()) {
            assertEquals(1, node.subfolders.size)
            node = node.subfolders[0]
            val expectedFullPath = basePrefix + "/" + expectedPath.take(i + 1).joinToString("/")
            assertEquals(expectedFullPath, node.path)
            assertEquals(segment, node.name)
            if (i < expectedPath.lastIndex) {
                assertEquals(0, node.tracks.size) // intermediate nodes have no direct tracks
            } else {
                assertEquals(1, node.tracks.size) // leaf has the song
            }
        }
    }

    // -------------------------------------------------------------------------
    // build — subfolder alphabetical sort
    // -------------------------------------------------------------------------

    @Test
    fun `build sorts subfolders alphabetically by name`() {
        val songs = listOf(
            song(1, "/storage/emulated/0/Zebra"),
            song(2, "/storage/emulated/0/Apple"),
            song(3, "/storage/emulated/0/Mango"),
            song(4, "/storage/emulated/0/Banana"),
        )
        val roots = FolderTreeBuilder.build(songs)

        val names = roots[0].subfolders.map { it.name }
        assertEquals(listOf("Apple", "Banana", "Mango", "Zebra"), names)
    }

    @Test
    fun `build sorts subfolders case-insensitively`() {
        val songs = listOf(
            song(1, "/storage/emulated/0/zebra"),
            song(2, "/storage/emulated/0/Apple"),
            song(3, "/storage/emulated/0/banana"),
        )
        val roots = FolderTreeBuilder.build(songs)

        val names = roots[0].subfolders.map { it.name }
        // SECONDARY collator strength: case-insensitive. Expect apple < banana < zebra.
        assertEquals(listOf("Apple", "banana", "zebra"), names)
    }

    // -------------------------------------------------------------------------
    // build — FolderNode.name for volume root
    // -------------------------------------------------------------------------

    @Test
    fun `volume root name is the last path segment`() {
        val songs = listOf(song(1, "/storage/emulated/0/Music"))
        val root = FolderTreeBuilder.build(songs)[0]
        assertEquals("0", root.name)
    }

    @Test
    fun `volume root with no trailing segment uses full path as name`() {
        // Unusual: root exactly "/storage" — no slash to split on
        val songs = listOf(song(1, "/storage"))
        val root = FolderTreeBuilder.build(songs)[0]
        // path = "/storage", substringAfterLast('/') = "storage"
        assertEquals("storage", root.name)
    }

    // -------------------------------------------------------------------------
    // build — tracks not duplicated into ancestor nodes
    // -------------------------------------------------------------------------

    @Test
    fun `tracks are only in their direct folder, not duplicated in ancestors`() {
        val songs = listOf(
            song(1, "/storage/emulated/0/Music/Rock"),
            song(2, "/storage/emulated/0/Music"),
        )
        val roots = FolderTreeBuilder.build(songs)
        val root = roots[0]

        // Volume root: no tracks
        assertEquals(0, root.tracks.size)

        val music = root.subfolders.first { it.name == "Music" }
        // Music has song(2) directly
        assertEquals(1, music.tracks.size)
        assertEquals(2L, music.tracks[0].id)

        val rock = music.subfolders.first { it.name == "Rock" }
        // Rock has song(1) directly
        assertEquals(1, rock.tracks.size)
        assertEquals(1L, rock.tracks[0].id)
    }

    // -------------------------------------------------------------------------
    // build — empty-track intermediate folder
    // -------------------------------------------------------------------------

    @Test
    fun `intermediate folder with no direct tracks has empty tracks list`() {
        val songs = listOf(
            song(1, "/storage/emulated/0/Music/Pop/Chart"),
        )
        val roots = FolderTreeBuilder.build(songs)

        val music = roots[0].subfolders[0]
        assertEquals("Music", music.name)
        assertEquals(0, music.tracks.size)
        assertEquals(1, music.subfolders.size)

        val pop = music.subfolders[0]
        assertEquals("Pop", pop.name)
        assertEquals(0, pop.tracks.size)
        assertEquals(1, pop.subfolders.size)

        val chart = pop.subfolders[0]
        assertEquals("Chart", chart.name)
        assertEquals(1, chart.tracks.size)
    }

    // -------------------------------------------------------------------------
    // Helper
    // -------------------------------------------------------------------------

    private fun song(
        id: Long,
        folderPath: String,
        title: String = "Track $id",
    ): Song = Song(
        id = id,
        title = title,
        artist = "Artist",
        album = "Album",
        albumId = 1L,
        durationMs = 180_000L,
        uri = "$folderPath/track$id.flac",
        albumArtUri = null,
        folderPath = folderPath,
        dateAdded = 0L,
    )
}
