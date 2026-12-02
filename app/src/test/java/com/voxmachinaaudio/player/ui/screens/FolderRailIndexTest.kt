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

import com.voxmachinaaudio.player.data.FolderNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import java.text.Collator
import java.util.Locale

/**
 * Unit tests for [buildFolderLetterIndex] and [computeFolderLetterBucket].
 *
 * TA1 (what): [buildFolderLetterIndex] returns the correct first-occurrence index for each
 *   canonical letter bucket across ASCII, NFD-foldable Latin, non-Latin, and whitespace-leading
 *   first characters when inputs are fed in production-collated order.
 *
 * TA2 (behavioral protection): protects the user-observable behavior that every folder is
 *   reachable via the rail. Production order is enforced upstream by FolderTreeBuilder
 *   (Collator SECONDARY, Locale.US). This test feeds the same order so index assertions
 *   reflect runtime reality. Regression here would silently lose accented-name, non-Latin,
 *   or whitespace-leading folders at the 1907-folder scale where manual scroll alone is the
 *   failure mode the campaign exists to remedy.
 *
 * TA3 (preserved semantics): preserves FastScrollSidebar's `# + A-Z` letter set as the
 *   rail's address space (no expansion to non-Latin), and displayFolders' Collator-SECONDARY
 *   alphabetic order as the index domain.
 *
 * Rite of the Long Scroll Remedy — Gate 1.
 */
class FolderRailIndexTest {

    // ---- Helpers ----

    private fun collator(): Collator = Collator.getInstance(Locale.US).apply {
        strength = Collator.SECONDARY
    }

    private fun sorted(names: List<String>): List<FolderNode> {
        val c = collator()
        return names.sortedWith { a, b -> c.compare(a, b) }.map { folderNode(it) }
    }

    private fun folderNode(name: String): FolderNode = FolderNode(
        path = "/test/$name",
        name = name,
        subfolders = emptyList(),
        tracks = emptyList(),
    )

    // ---- Tests ----

    @Test
    fun `letterIndex basicAlphabetical keysMatchPositions`() {
        // Input already in production collation order for Locale.US at SECONDARY strength.
        val folders = sorted(listOf("Apple", "Banana", "Cherry"))
        val map = buildFolderLetterIndex(folders)

        assertEquals(0, map['A'])
        assertEquals(1, map['B'])
        assertEquals(2, map['C'])
        assertEquals(3, map.size)
    }

    @Test
    fun `letterIndex NFDFolds accentedToBase`() {
        // SECONDARY strength folds diacritics for ordering: Apple < Elan < Etude.
        // Both 'E' entries take the same bucket; only the first (index 1) is recorded.
        val folders = sorted(listOf("Apple", "Élan", "Étude"))
        val map = buildFolderLetterIndex(folders)

        assertEquals(0, map['A'])
        assertEquals(1, map['E'])
        assertFalse("Map must not contain raw 'É' key", map.containsKey('É'))
        assertEquals(2, map.size)
    }

    @Test
    fun `letterIndex nonLatinFirstChar bucketsUnderHash`() {
        // Under Locale.US Collator SECONDARY: digits sort before Basic Latin,
        // CJK sorts after Basic Latin. Input is pre-sorted accordingly.
        val folders = sorted(listOf("123Numeric", "Apple", "中文"))
        val map = buildFolderLetterIndex(folders)

        assertEquals(0, map['#'])
        assertEquals(1, map['A'])
        // CJK also maps to '#'; putIfAbsent preserves the first occurrence (index 0).
        assertEquals(2, map.size)
    }

    @Test
    fun `letterIndex whitespaceLeadingName bucketsUnderHash`() {
        // Leading-space folder sorts before "A" under Locale.US Collator SECONDARY.
        // Whitespace is skipped; no non-whitespace base char found before 't' in "  " (space only),
        // but " Étude" has 'É' after the space — still '#' because leading whitespace triggers
        // the skip loop and the first non-whitespace non-mark char is 'E', which gives 'E'.
        // Use a purely whitespace-only name to exercise the '#' path cleanly.
        val folders = sorted(listOf("   ", "Apple"))
        val map = buildFolderLetterIndex(folders)

        assertEquals(0, map['#'])
        assertEquals(1, map['A'])
        assertEquals(2, map.size)
    }

    @Test
    fun `letterIndex indicesPointAtCorrectBucket roundTrip`() {
        // I1 binding contract: every (letter, index) in the returned map must satisfy
        // computeFolderLetterBucket(folders[index].name) == letter. This protects against
        // a future helper bug that returns an index pointing at a folder whose own bucket
        // does not match the key.
        val folders = listOf(
            folderNode("Apple"),
            folderNode("Étude"),
            folderNode("中文"),
            folderNode("Banana"),
            folderNode("  Cherry"),
        )
        val map = buildFolderLetterIndex(folders)
        map.forEach { (letter, index) ->
            val folder = folders[index]
            val computed = computeFolderLetterBucket(folder.name)
            assertEquals(
                "Map entry ($letter -> $index) points at folder \"${folder.name}\" " +
                    "whose computed bucket is $computed; expected $letter",
                letter, computed,
            )
        }
    }
}
