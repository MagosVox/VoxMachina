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

import com.voxmachinaaudio.player.data.Song
import com.voxmachinaaudio.player.data.SortMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Recent Rail — post-Errant P2 closure (2026-05-28).
 *
 * Enforces the right-edge chrome assignment invariant for the Tracks-tab
 * sort modes: every value in [trackSortModes] MUST appear in exactly one
 * of [sidebarApplicableTrackSortModes] (gets FastScrollSidebar) or
 * [scrollbarApplicableTrackSortModes] (gets the draggable scrollbar).
 *
 * **Why this test exists:** before this closure, the mutex between sidebar
 * and scrollbar chrome assignment lived only in a KDoc comment claiming
 * "mutually exclusive by enumeration." Adding a new SortMode (e.g.
 * SortMode.YEAR) to [trackSortModes] without extending either chrome set
 * silently fell into the `else -> 0.dp` branch of LibraryScreen's
 * contentPadding `when`, rendering the new mode with NO right-edge chrome
 * — no sidebar, no scrollbar. Three sync points; nothing enforced the
 * invariant. The Errant pass on the Recent Rail surfaced the gap; this
 * test closes it.
 *
 * If you add a new SortMode to [trackSortModes] and this test fails, add
 * the new mode to one of the two chrome sets in [LibraryScreen.kt] (or
 * justify a doctrinal exemption and amend this test).
 */
class LibraryScreenTrackSortChromeTest {

    @Test
    fun `every track sort mode has right-edge chrome assignment (exhaustiveness)`() {
        val assigned = sidebarApplicableTrackSortModes + scrollbarApplicableTrackSortModes
        val unassigned = trackSortModes.filterNot { it in assigned }
        assertEquals(
            "Track sort modes without right-edge chrome assignment: $unassigned. " +
                "Add to sidebarApplicableTrackSortModes or scrollbarApplicableTrackSortModes " +
                "in LibraryScreen.kt, or justify a doctrinal exemption.",
            emptyList<SortMode>(),
            unassigned,
        )
    }

    @Test
    fun `sidebar and scrollbar chrome sets are disjoint (mutex)`() {
        val overlap = sidebarApplicableTrackSortModes intersect scrollbarApplicableTrackSortModes
        assertEquals(
            "Sort modes in BOTH chrome sets: $overlap. Sidebar and scrollbar must be " +
                "mutually exclusive — a sort mode cannot have both right-edge affordances.",
            emptySet<SortMode>(),
            overlap,
        )
    }

    @Test
    fun `OLDEST gets the scrollbar and no sidebar`() {
        assertTrue(SortMode.OLDEST in scrollbarApplicableTrackSortModes)
        assertFalse(SortMode.OLDEST in sidebarApplicableTrackSortModes)
        assertTrue(SortMode.RECENT in scrollbarApplicableTrackSortModes)
    }

    @Test
    fun `OLDEST sits directly after RECENT in the track sort menu`() {
        val recentAt = trackSortModes.indexOf(SortMode.RECENT)
        assertTrue(recentAt >= 0)
        assertEquals(SortMode.OLDEST, trackSortModes[recentAt + 1])
        assertEquals(1, trackSortModes.count { it == SortMode.OLDEST })
    }

    @Test
    fun `chrome sets union equals trackSortModes`() {
        assertEquals(
            trackSortModes.toSet(),
            sidebarApplicableTrackSortModes + scrollbarApplicableTrackSortModes,
        )
    }

    @Test
    fun `buildLetterIndexMap is empty for OLDEST and RECENT on non-empty items`() {
        val song = Song(
            id = 1L, title = "Alpha", artist = "Beta", album = "Gamma", albumId = 0L,
            durationMs = 1_000L, uri = "content://stub/1", albumArtUri = null, folderPath = "/m",
            dateAdded = 1L, fileName = "1.flac", dateModified = 1L,
        )
        val items = listOf(LibraryItem.Header("A"), LibraryItem.Track(song), LibraryItem.Header("Z"))
        assertTrue(buildLetterIndexMap(items, SortMode.OLDEST).isEmpty())
        assertTrue(buildLetterIndexMap(items, SortMode.RECENT).isEmpty())
        assertFalse(buildLetterIndexMap(items, SortMode.TITLE).isEmpty())
    }
}
