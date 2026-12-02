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
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

/**
 * [resolveFolderNode] and [folderBreadcrumbSegments], extracted from the Elected Ground's scope picker
 * (`FingerprintScopeScreen`) for the Rooted Scroll's folder picker (G1). These pin the behaviour the
 * Elected Ground had inline, so its move onto the helpers is provably behaviour-neutral.
 *
 * Attestation charter: `Doctrine/test_attestation_charter.md` (`attestation.TA1`, `TA2`, `TA3`). Each
 * test carries its own block.
 */
class FolderNavigationTest {

    private fun node(path: String, vararg children: FolderNode) =
        FolderNode(path, path.substringAfterLast('/'), children.toList(), emptyList())

    private val live = node("/s/Music/Rock/Live")
    private val rock = node("/s/Music/Rock", live)
    private val jazz = node("/s/Music/Jazz")
    private val music = node("/s/Music", rock, jazz)
    private val sd = node("/s2")
    private val tree = listOf(node("/s", music), sd)

    /**
     * TA1: Resolves an empty nav stack and a one-deep stack against a two-root tree.
     * TA2: Opening the folder picker shows the volumes (the root), and tapping a volume shows that volume.
     * TA3: Preserves the Elected Ground's inline behaviour (`FingerprintScopeScreen`, Rooted Scroll §5.4.2:
     *   "extraction, not a third clone"); an empty stack is the root, null.
     */
    @Test
    fun an_empty_stack_is_the_root_and_a_one_deep_stack_is_that_root_node() {
        assertNull(resolveFolderNode(tree, emptyList()))
        assertSame(tree[1], resolveFolderNode(tree, listOf("/s2")))
    }

    /**
     * TA1: Resolves stacks of depth two, three and four down the same branch, and a sibling branch.
     * TA2: Drilling into Music, then Rock, then Live shows the folder the listener tapped at each step.
     * TA3: Preserves the Elected Ground's inline behaviour; the walk follows `FolderNode.subfolders` by
     *   exact path.
     */
    @Test
    fun a_deep_stack_resolves_to_the_node_it_names() {
        assertSame(music, resolveFolderNode(tree, listOf("/s", "/s/Music")))
        assertSame(rock, resolveFolderNode(tree, listOf("/s", "/s/Music", "/s/Music/Rock")))
        assertSame(live, resolveFolderNode(tree, listOf("/s", "/s/Music", "/s/Music/Rock", "/s/Music/Rock/Live")))
        assertSame(jazz, resolveFolderNode(tree, listOf("/s", "/s/Music", "/s/Music/Jazz")))
    }

    /**
     * TA1: Resolves stacks whose path is missing from the tree at the first step, in the middle, and at
     *   the end (a rescan removed the folder), and a stack whose later path would exist elsewhere.
     * TA2: If the folder a listener was browsing disappears in a rescan, the picker falls back to the root
     *   instead of crashing or showing a folder that is gone.
     * TA3: Preserves the Elected Ground's inline behaviour exactly: a stale stack resolves to null (the
     *   root), not to the deepest surviving ancestor.
     */
    @Test
    fun a_stale_stack_resolves_to_the_root() {
        assertNull(resolveFolderNode(tree, listOf("/gone")))
        assertNull(resolveFolderNode(tree, listOf("/s", "/s/Gone", "/s/Music/Rock")))
        assertNull(resolveFolderNode(tree, listOf("/s", "/s/Music", "/s/Music/Gone")))
        assertNull(resolveFolderNode(tree, listOf("/s", "/s2")))
    }

    /**
     * TA1: Computes breadcrumb labels for an empty stack, a deep stack, and a bare-root path with no
     *   segment after the slash.
     * TA2: The strip above the folder list names each folder the listener has opened, by its own name, and
     *   shows the whole path for a root that has no name.
     * TA3: Preserves the Elected Ground's inline labels (`substringAfterLast('/').ifEmpty { it }`) that
     *   `FolderBreadcrumb` renders.
     */
    @Test
    fun breadcrumb_segments_are_the_last_segment_of_each_path() {
        assertEquals(emptyList<String>(), folderBreadcrumbSegments(emptyList()))
        assertEquals(listOf("s", "Music", "Rock"), folderBreadcrumbSegments(listOf("/s", "/s/Music", "/s/Music/Rock")))
        assertEquals(listOf("/"), folderBreadcrumbSegments(listOf("/")))
    }
}
