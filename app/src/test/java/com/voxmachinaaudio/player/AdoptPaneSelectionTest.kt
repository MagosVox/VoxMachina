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

package com.voxmachinaaudio.player

import com.voxmachinaaudio.player.ui.navigation.Screen
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Unit tests for [adoptPaneSelection] — the pure nav-entry -> [PlaylistPaneSelection]
 * mapping extracted from the Twin Naves Gate 3 rotation/resize adoption
 * `LaunchedEffect` (Veritas P0 evidence fixup).
 *
 * Exercises the mapping with primitives (route + already-resolved nav-args)
 * rather than a `NavBackStackEntry`/`Bundle`, so it runs on the plain JVM
 * unit-test classpath with no Android Navigation/Robolectric dependency.
 */
class AdoptPaneSelectionTest {

    @Test
    fun `PlaylistDetail route with a non-bit_perfect id maps to Manual`() {
        val result = adoptPaneSelection(
            route = Screen.PlaylistDetail.route,
            id = "playlist-42",
            slug = null,
            dayKey = null,
            title = null,
        )
        assertEquals(PlaylistPaneSelection.Manual("playlist-42"), result)
    }

    @Test
    fun `PlaylistDetail route with id bit_perfect maps to BitPerfect`() {
        val result = adoptPaneSelection(
            route = Screen.PlaylistDetail.route,
            id = "bit_perfect",
            slug = null,
            dayKey = null,
            title = null,
        )
        assertEquals(PlaylistPaneSelection.BitPerfect, result)
    }

    @Test
    fun `PlaylistDetail route with a null id maps to null (nothing to adopt)`() {
        val result = adoptPaneSelection(
            route = Screen.PlaylistDetail.route,
            id = null,
            slug = null,
            dayKey = null,
            title = null,
        )
        assertNull(result)
    }

    @Test
    fun `AuguryDetail route with slug and dayKey maps to Augury, title threaded through`() {
        val result = adoptPaneSelection(
            route = Screen.AuguryDetail.route,
            id = null,
            slug = "late_night_lofi",
            dayKey = "2026-07-12",
            title = "Late Night Lo-Fi",
        )
        assertEquals(PlaylistPaneSelection.Augury("late_night_lofi", "2026-07-12", "Late Night Lo-Fi"), result)
    }

    @Test
    fun `AuguryDetail route with a null title maps to Augury with a null title`() {
        val result = adoptPaneSelection(
            route = Screen.AuguryDetail.route,
            id = null,
            slug = "chunk_vibe",
            dayKey = "2026-07-01",
            title = null,
        )
        assertEquals(PlaylistPaneSelection.Augury("chunk_vibe", "2026-07-01", null), result)
    }

    @Test
    fun `AuguryDetail route missing slug maps to null`() {
        val result = adoptPaneSelection(
            route = Screen.AuguryDetail.route,
            id = null,
            slug = null,
            dayKey = "2026-07-01",
            title = "Some Title",
        )
        assertNull(result)
    }

    @Test
    fun `AuguryDetail route missing dayKey maps to null`() {
        val result = adoptPaneSelection(
            route = Screen.AuguryDetail.route,
            id = null,
            slug = "chunk_vibe",
            dayKey = null,
            title = "Some Title",
        )
        assertNull(result)
    }

    @Test
    fun `Playlists root route maps to null`() {
        val result = adoptPaneSelection(
            route = Screen.Playlists.route,
            id = null,
            slug = null,
            dayKey = null,
            title = null,
        )
        assertNull(result)
    }

    @Test
    fun `a null route maps to null`() {
        val result = adoptPaneSelection(
            route = null,
            id = "playlist-42",
            slug = "chunk_vibe",
            dayKey = "2026-07-01",
            title = "Some Title",
        )
        assertNull(result)
    }

    @Test
    fun `an unrecognized route maps to null`() {
        val result = adoptPaneSelection(
            route = "some_other_route",
            id = "playlist-42",
            slug = "chunk_vibe",
            dayKey = "2026-07-01",
            title = "Some Title",
        )
        assertNull(result)
    }

    /**
     * TA1: Adopts the folder playlist's detail route with an id; with a id that is "bit_perfect"; and with a null id.
     * TA2: Rotating to landscape while a folder playlist's page is open puts that playlist in the right-hand pane, and
     *   never a manual playlist (which would find nothing under that id) or the Bit-Perfect playlist; a route with no
     *   id adopts nothing.
     * TA3: Preserves Twin Naves Gate 3 (the rotation adoption maps each detail destination to its selection) and G2's
     *   `rooted_detail` destination. Catches the mutation that maps the folder playlist route to `Manual`.
     */
    @Test
    fun `RootedDetail route maps to Rooted, never Manual`() {
        assertEquals(
            PlaylistPaneSelection.Rooted("r1"),
            adoptPaneSelection(route = Screen.RootedDetail.route, id = "r1", slug = null, dayKey = null, title = null),
        )
        assertEquals(
            "an id that happens to be \"bit_perfect\" is still a folder playlist's id",
            PlaylistPaneSelection.Rooted("bit_perfect"),
            adoptPaneSelection(route = Screen.RootedDetail.route, id = "bit_perfect", slug = null, dayKey = null, title = null),
        )
        assertNull(adoptPaneSelection(route = Screen.RootedDetail.route, id = null, slug = "s", dayKey = "d", title = "t"))
    }

    /**
     * TA1: Adopts the folder playlist route with an id that holds a colon, encodes what it adopted and decodes that key
     *   back.
     * TA2: What rotation adopts survives the next rotation: the adopted folder playlist's key decodes back to the same
     *   folder playlist.
     * TA3: Preserves INV-3c (adoption and decode agree) for the G2 key. Catches the mutation that adopts a selection whose
     *   key decodes to something else.
     */
    @Test
    fun `an adopted folder playlist survives the next decode`() {
        val adopted = adoptPaneSelection(route = Screen.RootedDetail.route, id = "r:7", slug = null, dayKey = null, title = null)!!
        assertEquals(adopted, PlaylistPaneSelection.decode(adopted.encode()))
    }
}
