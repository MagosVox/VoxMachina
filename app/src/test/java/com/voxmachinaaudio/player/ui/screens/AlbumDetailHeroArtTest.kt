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

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Unit tests for [stableHeroArtUri] — the AlbumDetailScreen Seam C hero-art flash guard
 * (Rite of the Sundered Pressing — Gate 4). Pure retain-last-non-blank reducer; no Compose
 * runtime. Exercises the exact top-level function the composable's `LaunchedEffect` calls.
 *
 * Proves the guard bridges only transient blanks and never pins a stale URI over a genuine
 * successor cover (Geometricus scoping): incoming non-blank always wins.
 */
class AlbumDetailHeroArtTest {

    /** Incoming non-blank → adopt incoming (steady state / first resolution). */
    @Test
    fun `incoming non-blank is adopted`() {
        assertEquals(
            "content://media/art/99",
            stableHeroArtUri(previous = "content://media/art/42", incoming = "content://media/art/99"),
        )
    }

    /** Incoming null (transient re-split window) → retain previous, no blank flash. */
    @Test
    fun `incoming null retains previous`() {
        assertEquals(
            "content://media/art/42",
            stableHeroArtUri(previous = "content://media/art/42", incoming = null),
        )
    }

    /** Incoming blank string (transient re-split window) → retain previous, no blank flash. */
    @Test
    fun `incoming blank retains previous`() {
        assertEquals(
            "content://media/art/42",
            stableHeroArtUri(previous = "content://media/art/42", incoming = "   "),
        )
    }

    /**
     * Genuine album change: a NEW non-blank URI is adopted, NOT pinned to the stale previous.
     * This is the load-bearing scoping assertion — the guard only bridges transient blanks; a
     * real successor cover still swaps (Geometricus).
     */
    @Test
    fun `genuine album change adopts new non-blank uri not stale previous`() {
        val previous = "content://media/art/old-album"
        val incoming = "content://media/art/new-album"
        val result = stableHeroArtUri(previous = previous, incoming = incoming)
        assertEquals(incoming, result)
        // Explicitly assert it did NOT pin the stale previous.
        assert(result != previous)
    }

    /** First composition with a null previous and null incoming → null (no crash, no art). */
    @Test
    fun `null previous and null incoming yields null`() {
        assertNull(stableHeroArtUri(previous = null, incoming = null))
    }

    /** First composition with null previous and a valid incoming → adopt incoming. */
    @Test
    fun `null previous with valid incoming adopts incoming`() {
        assertEquals(
            "content://media/art/first",
            stableHeroArtUri(previous = null, incoming = "content://media/art/first"),
        )
    }
}
