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

package com.voxmachinaaudio.player.ui.screens.library

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

/**
 * Unit tests for [LibrarySubTab] enum — Gate 4 deliverable 34.
 *
 * [LibrarySubTab] drives the Library screen's PrimaryTabRow. Tests confirm:
 * - Exactly two entries exist: [Local] and [Streaming].
 * - Enum ordinals are stable (Local=0, Streaming=1 — matches Tab index order).
 * - Default tab is [Local] (first ordinal).
 *
 * The [rememberSaveable] persistence of the selected tab in [LibraryScreen] is
 * validated through the enum value's Parcelable/Serializable round-trip behaviour,
 * which Compose's [rememberSaveable] uses for primitive-compatible enum values.
 * Compose runtime persistence is exercised in the instrumented screenshot test suite.
 *
 * SNC Campaign II Gate 4 — I37 (sub-tab structure).
 */
class LibrarySubTabTest {

    @Test
    fun `LibrarySubTab has exactly two entries`() {
        assertEquals(
            "LibrarySubTab must have exactly 2 entries: Local and Streaming",
            2,
            LibrarySubTab.entries.size,
        )
    }

    @Test
    fun `Local is the first entry — ordinal 0`() {
        assertEquals(0, LibrarySubTab.Local.ordinal)
    }

    @Test
    fun `Streaming is the second entry — ordinal 1`() {
        assertEquals(1, LibrarySubTab.Streaming.ordinal)
    }

    @Test
    fun `default sub-tab is Local — first entry matches entries index 0`() {
        assertEquals(LibrarySubTab.Local, LibrarySubTab.entries[0])
    }

    @Test
    fun `entry name strings are stable — used by rememberSaveable serialisation`() {
        // rememberSaveable serialises enum via name. Renaming breaks saved state.
        assertEquals("Local", LibrarySubTab.Local.name)
        assertEquals("Streaming", LibrarySubTab.Streaming.name)
    }

    @Test
    fun `Local and Streaming are distinct`() {
        assertNotEquals(LibrarySubTab.Local, LibrarySubTab.Streaming)
    }

    @Test
    fun `valueOf round-trip is stable — Local`() {
        assertEquals(LibrarySubTab.Local, LibrarySubTab.valueOf("Local"))
    }

    @Test
    fun `valueOf round-trip is stable — Streaming`() {
        assertEquals(LibrarySubTab.Streaming, LibrarySubTab.valueOf("Streaming"))
    }
}
