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

import com.voxmachinaaudio.player.data.LibraryViewMode
import com.voxmachinaaudio.player.network.library.GreyedReason
import com.voxmachinaaudio.player.network.library.ViewOffer
import org.junit.Assert.assertEquals
import com.voxmachinaaudio.player.ui.viewmodel.NetworkContainerCrumb
import org.junit.Assert.assertNull
import org.junit.Test

/** Pure-function tests for [resolveNetworkEntryView]. */
class NetworkBrowseViewsTest {

    private val live = { id: String -> ViewOffer.Live(id) }
    private val greyed = ViewOffer.Greyed(GreyedReason.UNANSWERED)

    private fun resolved(view: LibraryViewMode, root: String) = ResolvedNetworkView(view, root)

    @Test
    fun `empty offers resolve to null`() {
        for (mode in LibraryViewMode.entries) assertNull(resolveNetworkEntryView(mode, emptyMap()))
    }

    @Test
    fun `a live persisted view is kept`() {
        val offers = mapOf(
            LibraryViewMode.ALBUMS to live("0"),
            LibraryViewMode.ALBUM_ARTISTS to live("artists"),
        )
        assertEquals(resolved(LibraryViewMode.ALBUM_ARTISTS, "artists"), resolveNetworkEntryView(LibraryViewMode.ALBUM_ARTISTS, offers))
        assertEquals(resolved(LibraryViewMode.ALBUMS, "0"), resolveNetworkEntryView(LibraryViewMode.ALBUMS, offers))
    }

    @Test
    fun `a greyed persisted view falls back to Albums`() {
        val offers = mapOf(
            LibraryViewMode.ALBUMS to live("0"),
            LibraryViewMode.ALBUM_ARTISTS to live("artists"),
            LibraryViewMode.FOLDERS to greyed,
            LibraryViewMode.TRACKS to greyed,
        )
        assertEquals(resolved(LibraryViewMode.ALBUMS, "0"), resolveNetworkEntryView(LibraryViewMode.FOLDERS, offers))
        assertEquals(resolved(LibraryViewMode.ALBUMS, "0"), resolveNetworkEntryView(LibraryViewMode.TRACKS, offers))
    }

    @Test
    fun `a checking persisted view falls back and is never chosen`() {
        val offers = mapOf(
            LibraryViewMode.ALBUMS to live("0"),
            LibraryViewMode.ARTISTS to ViewOffer.Checking,
        )
        assertEquals(resolved(LibraryViewMode.ALBUMS, "0"), resolveNetworkEntryView(LibraryViewMode.ARTISTS, offers))
    }

    @Test
    fun `an absent persisted view falls back`() {
        val offers = mapOf(LibraryViewMode.ALBUMS to live("0"))
        assertEquals(resolved(LibraryViewMode.ALBUMS, "0"), resolveNetworkEntryView(LibraryViewMode.FOLDERS, offers))
    }

    @Test
    fun `fallback order is Albums, Album Artists, Artists, Tracks, Folders`() {
        val order = listOf(
            LibraryViewMode.ALBUMS,
            LibraryViewMode.ALBUM_ARTISTS,
            LibraryViewMode.ARTISTS,
            LibraryViewMode.TRACKS,
            LibraryViewMode.FOLDERS,
        )
        for (i in order.indices) {
            // Only the views from index i onward are live; the persisted view is a greyed one.
            val offers = LibraryViewMode.entries.associateWith { m ->
                if (order.indexOf(m) >= i) live("root-$m") else ViewOffer.Checking
            }
            val persistedNotLive = if (i > 0) order[0] else null
            if (persistedNotLive != null) {
                assertEquals(
                    resolved(order[i], "root-${order[i]}"),
                    resolveNetworkEntryView(persistedNotLive, offers),
                )
            }
        }
    }

    @Test
    fun `no live offer resolves to null`() {
        val offers = mapOf(
            LibraryViewMode.ALBUMS to ViewOffer.Checking,
            LibraryViewMode.ALBUM_ARTISTS to greyed,
            LibraryViewMode.FOLDERS to greyed,
        )
        for (mode in LibraryViewMode.entries) assertNull(resolveNetworkEntryView(mode, offers))
    }

    private val children = listOf(NetworkContainerCrumb("artist:1", "Mechanicum"))

    @Test
    fun `held children are kept when the held view still resolves to itself`() {
        assertEquals(children, restoredChildren(LibraryViewMode.ALBUM_ARTISTS, resolved(LibraryViewMode.ALBUM_ARTISTS, "artists"), children))
    }

    @Test
    fun `held children are dropped when the held view no longer resolves to itself`() {
        assertEquals(emptyList<NetworkContainerCrumb>(), restoredChildren(LibraryViewMode.TRACKS, resolved(LibraryViewMode.ALBUMS, "0"), children))
        assertEquals(emptyList<NetworkContainerCrumb>(), restoredChildren(LibraryViewMode.TRACKS, null, children))
    }

    @Test
    fun `a browse holding no view keeps its children`() {
        assertEquals(children, restoredChildren(null, resolved(LibraryViewMode.ALBUMS, "0"), children))
        assertEquals(children, restoredChildren(null, null, children))
    }
}
