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

package com.voxmachinaaudio.player.network.library

import com.voxmachinaaudio.player.data.LibraryViewMode
import com.voxmachinaaudio.player.network.content.BrowseOutcome
import com.voxmachinaaudio.player.network.content.ContentDirectoryBrowser
import com.voxmachinaaudio.player.network.jellyfin.JellyfinApiClient
import com.voxmachinaaudio.player.network.jellyfin.JellyfinLibrarySource
import com.voxmachinaaudio.player.network.plex.PlexApiClient
import com.voxmachinaaudio.player.network.plex.PlexLibrarySource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Checks that the view-offer contract is inert on the DLNA and Plex sources: no offers, the
 * Folders header for every container, a search container id that does not depend on the view, no
 * gathered container, and no search-only tracks root. The Jellyfin source is not dormant: it
 * offers views (its own tests pin them), and only its tracks root being a real listing, never
 * search-only, is pinned here beside the two it is compared with.
 */
class LibrarySourceViewOffersDormancyTest {

    private class NeverBrowser : ContentDirectoryBrowser {
        override suspend fun browse(
            controlUrl: String,
            containerId: String,
            startingIndex: Int,
            requestedCount: Int,
        ): BrowseOutcome = error("not called")
    }

    private val queries = listOf("", "abbey road", "a&b/c?d=e", "artist:1")
    private val containerIds = listOf("0", "artists", "artist:1", "album:2", "playlists", "x/y", "")

    private fun assertDormant(source: LibrarySource) {
        assertTrue("offers empty", source.browseViews().value.isEmpty())
        for (id in containerIds) {
            assertEquals("header for '$id'", ContainersHeader.FOLDERS, source.containersHeader(id))
        }
        for (id in containerIds + "tracks") {
            assertEquals("gathered sort for '$id'", null, source.gatheredSort(id))
        }
        for (q in queries) {
            for (view in LibraryViewMode.entries) {
                assertEquals("'$q' in $view", source.searchContainerId(q), source.searchContainerId(q, view))
            }
        }
        assertFalse("no search-only tracks root", source.tracksRootIsSearchOnly())
    }

    @Test
    fun `DLNA source is dormant`() {
        val scope = CoroutineScope(SupervisorJob())
        try {
            assertDormant(
                NetworkLibrarySource(
                    serverId = "uuid",
                    friendlyName = "DLNA",
                    controlUrl = "http://server/ContentDirectory/control",
                    contentDirectoryClient = NeverBrowser(),
                    scope = scope,
                ),
            )
        } finally {
            scope.cancel()
        }
    }

    // Rewritten: the Jellyfin source used to be dormant here (no offers, Folders header everywhere,
    // one search id for every view). It now offers views, so the same questions have the opposite
    // answers; the DLNA and Plex tests above and below keep the dormant assertions.
    @Test
    fun `Jellyfin source is live, not dormant, and its tracks root is never search-only`() {
        val source: LibrarySource = JellyfinLibrarySource(JellyfinApiClient("http://localhost:1", OkHttpClient()), "jf", "Jellyfin")
        val offers = source.browseViews().value
        assertTrue("offers not empty", offers.isNotEmpty())
        for (view in listOf(LibraryViewMode.ALBUMS, LibraryViewMode.ALBUM_ARTISTS, LibraryViewMode.ARTISTS, LibraryViewMode.TRACKS)) {
            assertTrue("$view is live", offers[view] is ViewOffer.Live)
        }
        assertNotEquals("the Albums root lists albums, not folders", ContainersHeader.FOLDERS, source.containersHeader((offers[LibraryViewMode.ALBUMS] as ViewOffer.Live).rootContainerId))
        assertNotEquals(source.searchContainerId("q", LibraryViewMode.ALBUMS), source.searchContainerId("q", LibraryViewMode.ARTISTS))
        assertEquals(BrowseSort.TITLE, source.gatheredSort((offers[LibraryViewMode.TRACKS] as ViewOffer.Live).rootContainerId))
        assertFalse("a Jellyfin tracks root lists every song; it is never search-only", source.tracksRootIsSearchOnly())
    }

    // Rewritten: the Plex source used to be dormant here (no offers, Folders header everywhere, one
    // search id for every view). It now offers views, so the same questions have the opposite answers;
    // the DLNA test above keeps the dormant assertions.
    @Test
    fun `Plex source offers its three views live from construction, and its tracks root is never search-only`() {
        val source: LibrarySource = PlexLibrarySource(PlexApiClient("http://localhost:1", OkHttpClient()), "px", "Plex")
        val offers = source.browseViews().value
        assertTrue("offers not empty", offers.isNotEmpty())
        for (view in listOf(LibraryViewMode.ALBUMS, LibraryViewMode.ALBUM_ARTISTS, LibraryViewMode.TRACKS)) {
            assertTrue("$view is live from construction: ${offers[view]}", offers[view] is ViewOffer.Live)
        }
        assertEquals(ViewOffer.Live(PlexLibrarySource.ROOT_CONTAINER_ID), offers[LibraryViewMode.ALBUMS])
        assertEquals(ViewOffer.Live(PlexLibrarySource.ALBUM_ARTISTS_CONTAINER_ID), offers[LibraryViewMode.ALBUM_ARTISTS])
        assertEquals(ViewOffer.Live(PlexLibrarySource.TRACKS_CONTAINER_ID), offers[LibraryViewMode.TRACKS])
        assertTrue("no offer is ever being checked", offers.values.none { it is ViewOffer.Checking })
        assertEquals(ViewOffer.Greyed(GreyedReason.NO_PERFORMER_ROLES), offers[LibraryViewMode.ARTISTS])
        assertNotEquals(source.searchContainerId("q", LibraryViewMode.ALBUMS), source.searchContainerId("q", LibraryViewMode.TRACKS))
        assertEquals(BrowseSort.TITLE, source.gatheredSort(PlexLibrarySource.TRACKS_CONTAINER_ID))
        assertEquals(ContainersHeader.ALBUMS, source.containersHeader(PlexLibrarySource.ROOT_CONTAINER_ID))
        assertFalse("a Plex tracks root lists every song; it is never search-only", source.tracksRootIsSearchOnly())
    }
}
