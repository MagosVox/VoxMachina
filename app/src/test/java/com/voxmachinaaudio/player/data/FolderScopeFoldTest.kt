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

import com.voxmachinaaudio.player.data.FolderScopeFold.CheckState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for [FolderScopeFold] — Rite of the Elected Ground, Gate 2.
 *
 * Covers the tri-state fold ([FolderScopeFold.stateFor] / [computeStates])
 * and the pushed-down write model ([FolderScopeFold.toggleFolderExclusion]),
 * including EG-INV-3's opaque "Other Sources" non-excludable disposition.
 */
class FolderScopeFoldTest {

    // -------------------------------------------------------------------------
    // Fixture tree:
    //   /music
    //     /music/rock          (2 tracks)
    //       /music/rock/hard   (1 track)
    //     /music/jazz          (1 track)
    //     (1 track directly in /music)
    // -------------------------------------------------------------------------

    private fun buildTree(): List<FolderNode> {
        val songs = listOf(
            song(1, "/music"),
            song(2, "/music/rock"),
            song(3, "/music/rock"),
            song(4, "/music/rock/hard"),
            song(5, "/music/jazz"),
        )
        return FolderTreeBuilder.build(songs)
    }

    private fun node(tree: List<FolderNode>, path: String): FolderNode {
        fun find(nodes: List<FolderNode>): FolderNode? {
            for (n in nodes) {
                if (n.path == path) return n
                find(n.subfolders)?.let { return it }
            }
            return null
        }
        return requireNotNull(find(tree)) { "no node at $path" }
    }

    // -------------------------------------------------------------------------
    // stateFor / computeStates — tri-state fold
    // -------------------------------------------------------------------------

    @Test
    fun `empty exclusion set is fully CHECKED at every level`() {
        val tree = buildTree()
        val states = FolderScopeFold.computeStates(tree, emptySet())
        assertTrue(states.values.all { it == CheckState.CHECKED })
    }

    @Test
    fun `excluding a leaf folder marks only that leaf UNCHECKED`() {
        val tree = buildTree()
        val exclusions = setOf("/music/rock/hard")
        val states = FolderScopeFold.computeStates(tree, exclusions)
        assertEquals(CheckState.UNCHECKED, states["/music/rock/hard"])
    }

    @Test
    fun `excluding a leaf folder makes its parent INDETERMINATE`() {
        val tree = buildTree()
        val exclusions = setOf("/music/rock/hard")
        val states = FolderScopeFold.computeStates(tree, exclusions)
        // /music/rock has its own 2 direct tracks (CHECKED) + hard (UNCHECKED) -> mixed.
        assertEquals(CheckState.INDETERMINATE, states["/music/rock"])
    }

    @Test
    fun `excluding a leaf folder propagates INDETERMINATE up to root`() {
        val tree = buildTree()
        val exclusions = setOf("/music/rock/hard")
        val states = FolderScopeFold.computeStates(tree, exclusions)
        // root /music: own track (CHECKED) + rock (INDETERMINATE) + jazz (CHECKED) -> mixed.
        assertEquals(CheckState.INDETERMINATE, states.getValue("/music"))
    }

    @Test
    fun `excluding a folder with no own tracks and all-excluded children reads UNCHECKED`() {
        val songs = listOf(song(1, "/music/rock"), song(2, "/music/jazz"))
        val tree = FolderTreeBuilder.build(songs)
        // /music has no direct tracks of its own — both children excluded -> UNCHECKED.
        val exclusions = setOf("/music/rock", "/music/jazz")
        val states = FolderScopeFold.computeStates(tree, exclusions)
        assertEquals(CheckState.UNCHECKED, states.getValue("/music"))
    }

    @Test
    fun `ancestor exclusion covers every descendant as UNCHECKED`() {
        val tree = buildTree()
        val exclusions = setOf("/music/rock")
        val states = FolderScopeFold.computeStates(tree, exclusions)
        assertEquals(CheckState.UNCHECKED, states.getValue("/music/rock"))
        assertEquals(CheckState.UNCHECKED, states.getValue("/music/rock/hard"))
    }

    @Test
    fun `opaque Other Sources node is always CHECKED regardless of exclusion set`() {
        val songs = listOf(song(1, "saf:vendor:123"), song(2, "/music/rock"))
        val tree = FolderTreeBuilder.build(songs)
        val exclusions = setOf(FolderTreeBuilder.OTHER_SOURCES_PATH)
        val states = FolderScopeFold.computeStates(tree, exclusions)
        assertEquals(CheckState.CHECKED, states.getValue(FolderTreeBuilder.OTHER_SOURCES_PATH))
    }

    // -------------------------------------------------------------------------
    // scopeSummary
    // -------------------------------------------------------------------------

    @Test
    fun `scopeSummary reports full coverage with empty exclusion set`() {
        val tree = buildTree()
        val summary = FolderScopeFold.scopeSummary(tree, emptySet())
        assertEquals(summary.totalFolders, summary.inScopeFolders)
        assertFalse(summary.isNarrowed)
    }

    @Test
    fun `scopeSummary counts INDETERMINATE folders as in-scope, not narrowed-out`() {
        val tree = buildTree()
        val exclusions = setOf("/music/rock/hard")
        val summary = FolderScopeFold.scopeSummary(tree, exclusions)
        // 4 folders total (/music, rock, hard, jazz); only "hard" is fully UNCHECKED.
        assertEquals(4, summary.totalFolders)
        assertEquals(3, summary.inScopeFolders)
        assertTrue(summary.isNarrowed)
    }

    // -------------------------------------------------------------------------
    // toggleFolderExclusion — exclude direction
    // -------------------------------------------------------------------------

    @Test
    fun `excluding a folder adds its path to the set`() {
        val tree = buildTree()
        val result = FolderScopeFold.toggleFolderExclusion(tree, emptySet(), "/music/rock", checked = false)
        assertEquals(setOf("/music/rock"), result)
    }

    @Test
    fun `excluding a folder drops redundant descendant rows`() {
        val tree = buildTree()
        val current = setOf("/music/rock/hard")
        val result = FolderScopeFold.toggleFolderExclusion(tree, current, "/music/rock", checked = false)
        // /music/rock/hard's row is now redundant (covered by the new /music/rock row).
        assertEquals(setOf("/music/rock"), result)
    }

    @Test
    fun `excluding the opaque Other Sources node is a no-op`() {
        val songs = listOf(song(1, "saf:vendor:123"), song(2, "/music/rock"))
        val tree = FolderTreeBuilder.build(songs)
        val result = FolderScopeFold.toggleFolderExclusion(
            tree, emptySet(), FolderTreeBuilder.OTHER_SOURCES_PATH, checked = false,
        )
        assertTrue(result.isEmpty())
    }

    // -------------------------------------------------------------------------
    // toggleFolderExclusion — include direction, simple cases
    // -------------------------------------------------------------------------

    @Test
    fun `re-including a directly-excluded folder removes its own row`() {
        val tree = buildTree()
        val current = setOf("/music/rock")
        val result = FolderScopeFold.toggleFolderExclusion(tree, current, "/music/rock", checked = true)
        assertTrue(result.isEmpty())
    }

    @Test
    fun `re-including an INDETERMINATE folder clears its own excluded descendants`() {
        val tree = buildTree()
        val current = setOf("/music/rock/hard")
        val result = FolderScopeFold.toggleFolderExclusion(tree, current, "/music/rock", checked = true)
        assertTrue(result.isEmpty())
    }

    // -------------------------------------------------------------------------
    // toggleFolderExclusion — include direction, push-down (the NOVEL case)
    // -------------------------------------------------------------------------

    @Test
    fun `re-including a deep child under an excluded ancestor pushes exclusion onto siblings`() {
        val tree = buildTree()
        val current = setOf("/music") // whole library excluded via one root row
        val result = FolderScopeFold.toggleFolderExclusion(tree, current, "/music/rock/hard", checked = true)

        // /music's blanket row must be lifted (hard is now in scope).
        assertFalse("/music" in result)
        assertFalse("/music/rock/hard" in result)
        // Everything else under /music must still be excluded: jazz (sibling of rock),
        // and rock's OTHER child... but rock has no other subfolders, so only rock's
        // own direct tracks need covering, which (per the documented residual limitation)
        // cannot be expressed without also covering "hard" — so rock's own-track coverage
        // is deliberately NOT re-derived here; assert what the push-down algorithm DOES
        // guarantee: jazz stays excluded.
        assertTrue("/music/jazz" in result)

        // The resulting tree state must show "hard" as CHECKED (successfully re-included)
        // and jazz as UNCHECKED (correctly still excluded).
        val states = FolderScopeFold.computeStates(tree, result)
        assertEquals(CheckState.CHECKED, states.getValue("/music/rock/hard"))
        assertEquals(CheckState.UNCHECKED, states.getValue("/music/jazz"))
    }

    @Test
    fun `re-including a child two levels down excludes the other top-level sibling only`() {
        // Tree: /music/rock (no own tracks) with two children: hard, soft.
        val songs = listOf(song(1, "/music/rock/hard"), song(2, "/music/rock/soft"))
        val tree = FolderTreeBuilder.build(songs)
        val current = setOf("/music") // everything excluded via the root
        val result = FolderScopeFold.toggleFolderExclusion(tree, current, "/music/rock/hard", checked = true)

        assertEquals(setOf("/music/rock/soft"), result)
        val states = FolderScopeFold.computeStates(tree, result)
        assertEquals(CheckState.CHECKED, states.getValue("/music/rock/hard"))
        assertEquals(CheckState.UNCHECKED, states.getValue("/music/rock/soft"))
        assertEquals(CheckState.INDETERMINATE, states.getValue("/music/rock"))
    }

    @Test
    fun `toggleFolderExclusion never returns two rows in an ancestor-descendant relationship`() {
        val songs = listOf(song(1, "/music/rock/hard"), song(2, "/music/rock/soft"), song(3, "/music/jazz"))
        val tree = FolderTreeBuilder.build(songs)
        var exclusions = setOf<String>()
        exclusions = FolderScopeFold.toggleFolderExclusion(tree, exclusions, "/music", checked = false)
        exclusions = FolderScopeFold.toggleFolderExclusion(tree, exclusions, "/music/rock/hard", checked = true)
        exclusions = FolderScopeFold.toggleFolderExclusion(tree, exclusions, "/music/jazz", checked = true)

        for (p in exclusions) {
            for (other in exclusions) {
                if (p != other) assertFalse(p.startsWith("$other/"))
            }
        }
    }

    @Test
    fun `re-including a target under a NON-MINIMAL stacked pair of covering ancestors fully lifts coverage`() {
        // Regression for the G2-veritas P1 re-include race: a stale Compose
        // snapshot diffing [FingerprintScopeRoute.applyExclusions] against two
        // rapid taps can persist a non-minimal exclusion set with two rows
        // both covering the same target ("/music" AND its child "/music/rock"
        // are both present, even though "/music" alone already makes
        // "/music/rock" redundant). The OLD `firstOrNull` covering-ancestor
        // lookup lifted only the nearer row ("/music/rock") and left the
        // outer "/music" row in place, silently re-excluding "hard" again.
        // The fold must be robust to this non-minimal INPUT even though it
        // never itself produces one.
        val tree = buildTree()
        val nonMinimalCurrent = setOf("/music", "/music/rock") // hand-constructed, non-minimal
        val result = FolderScopeFold.toggleFolderExclusion(
            tree, nonMinimalCurrent, "/music/rock/hard", checked = true,
        )

        assertFalse("/music" in result)
        assertFalse("/music/rock" in result)
        assertFalse("/music/rock/hard" in result)
        // Both stacked ancestor rows lifted correctly — the outer "/music"
        // row's own push-down excludes its OTHER child, "/music/jazz" (a
        // sibling of "rock" on the path to the target), matching exactly what
        // a single "/music" row alone would have produced. The old
        // `firstOrNull` bug lifted only "/music/rock" and left "/music"
        // standing, which would have kept "hard" UNCHECKED (silent no-op).
        assertEquals(setOf("/music/jazz"), result)

        val states = FolderScopeFold.computeStates(tree, result)
        assertEquals(CheckState.CHECKED, states.getValue("/music/rock/hard"))
        assertEquals(CheckState.UNCHECKED, states.getValue("/music/jazz"))
    }

    @Test
    fun `re-including everything after full exclusion restores empty set`() {
        val tree = buildTree()
        var exclusions = setOf("/music")
        exclusions = FolderScopeFold.toggleFolderExclusion(tree, exclusions, "/music", checked = true)
        assertTrue(exclusions.isEmpty())
        val states = FolderScopeFold.computeStates(tree, exclusions)
        assertTrue(states.values.all { it == CheckState.CHECKED })
    }

    // -------------------------------------------------------------------------
    // Fixture helper — same shape as FolderTreeBuilderTest's own `song()`.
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
