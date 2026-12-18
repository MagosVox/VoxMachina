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
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Checks that the view-offer contract is inert on the DLNA, Jellyfin and Plex sources: no
 * offers, the Folders header for every container, and a search container id that does not
 * depend on the view, no search-only container, and a one-byte minimum search length.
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
            assertEquals("search-only for '$id'", false, source.isSearchOnlyContainer(id))
        }
        for (q in queries) {
            for (view in LibraryViewMode.entries) {
                assertEquals("'$q' in $view", source.searchContainerId(q), source.searchContainerId(q, view))
            }
        }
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

    @Test
    fun `Jellyfin source is dormant`() {
        assertDormant(JellyfinLibrarySource(JellyfinApiClient("http://localhost:1", OkHttpClient()), "jf", "Jellyfin"))
    }

    @Test
    fun `Plex source is dormant`() {
        assertDormant(PlexLibrarySource(PlexApiClient("http://localhost:1", OkHttpClient()), "px", "Plex"))
    }
}
