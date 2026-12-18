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

import com.voxmachinaaudio.player.network.jellyfin.JellyfinApiClient
import com.voxmachinaaudio.player.network.jellyfin.JellyfinLibrarySource
import com.voxmachinaaudio.player.network.plex.PlexApiClient
import com.voxmachinaaudio.player.network.plex.PlexLibrarySource
import com.voxmachinaaudio.player.network.subsonic.SubsonicApiClient
import com.voxmachinaaudio.player.network.subsonic.SubsonicLibrarySource
import okhttp3.OkHttpClient
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Play folder and Shuffle folder are Subsonic's: only its folder ids are folder listings, and
 * every other lane keeps the default, so the screen shows the pair nowhere else.
 */
class LibrarySourceFolderListingTest {

    @Test
    fun `only Subsonic's folder ids are folder listings`() {
        val subsonic: LibrarySource = SubsonicLibrarySource(SubsonicApiClient("http://localhost", OkHttpClient()), "s", "Subsonic")
        for (id in listOf(SubsonicLibrarySource.FOLDERS_CONTAINER_ID, "musicfolder:1", "dir:rock")) {
            assertTrue(id, subsonic.isFolderListing(id))
        }
        for (id in listOf(SubsonicLibrarySource.ROOT_CONTAINER_ID, SubsonicLibrarySource.ARTISTS_CONTAINER_ID, "album:x", "playlists")) {
            assertFalse(id, subsonic.isFolderListing(id))
        }
    }

    @Test
    fun `Jellyfin and Plex are never folder listings`() {
        val jellyfin: LibrarySource = JellyfinLibrarySource(JellyfinApiClient("http://localhost", OkHttpClient()), "j", "Jellyfin")
        val plex: LibrarySource = PlexLibrarySource(PlexApiClient("http://localhost", OkHttpClient()), "p", "Plex")
        for (id in listOf("0", "folders", "dir:x", "musicfolder:1", JellyfinLibrarySource.ROOT_CONTAINER_ID, PlexLibrarySource.ROOT_CONTAINER_ID)) {
            assertFalse("jellyfin $id", jellyfin.isFolderListing(id))
            assertFalse("plex $id", plex.isFolderListing(id))
        }
        kotlinx.coroutines.runBlocking {
            for (id in listOf("0", "folders", "dir:x", "musicfolder:1")) {
                assertNull("jellyfin $id", jellyfin.folderTreeTracks(id, emptyList()) {})
                assertNull("plex $id", plex.folderTreeTracks(id, emptyList()) {})
            }
        }
    }
}
