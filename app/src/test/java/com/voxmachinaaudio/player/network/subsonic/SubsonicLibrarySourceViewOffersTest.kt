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

package com.voxmachinaaudio.player.network.subsonic

import com.voxmachinaaudio.player.data.LibraryViewMode
import com.voxmachinaaudio.player.network.credential.CredentialProviderRegistry
import com.voxmachinaaudio.player.network.library.BrowsePageResult
import com.voxmachinaaudio.player.network.library.ContainersHeader
import com.voxmachinaaudio.player.network.library.GreyedReason
import com.voxmachinaaudio.player.network.library.LibrarySource
import com.voxmachinaaudio.player.network.library.ViewOffer
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

/**
 * Checks the Subsonic source's view offers, container headers, per-view search id, and the
 * artist index that leads with the Server Playlists folder.
 */
class SubsonicLibrarySourceViewOffersTest {

    private lateinit var server: MockWebServer
    private lateinit var source: SubsonicLibrarySource
    private val serverId = "server-under-test"

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        val host = server.url("/").toString().removeSuffix("/")
        source = SubsonicLibrarySource(SubsonicApiClient(host, OkHttpClient()), serverId, "Test Subsonic Server")
        CredentialProviderRegistry.register(
            serverId,
            SubsonicCredentialProvider("archmagos", "secret", SubsonicAuthScheme.TokenSalt, host),
        )
    }

    @After
    fun tearDown() {
        CredentialProviderRegistry.resetForTest()
        server.shutdown()
    }

    @Test
    fun `with no dossier the offers map Albums, Album Artists and Tracks live, Artists and Folders unanswered`() {
        val greyed = ViewOffer.Greyed(GreyedReason.UNANSWERED)
        val expected = mapOf(
            LibraryViewMode.ALBUMS to ViewOffer.Live(SubsonicLibrarySource.ROOT_CONTAINER_ID),
            LibraryViewMode.ALBUM_ARTISTS to ViewOffer.Live(SubsonicLibrarySource.ARTISTS_CONTAINER_ID),
            LibraryViewMode.ARTISTS to ViewOffer.Greyed(GreyedReason.UNANSWERED),
            LibraryViewMode.TRACKS to ViewOffer.Live(SubsonicLibrarySource.TRACKS_CONTAINER_ID),
            LibraryViewMode.FOLDERS to greyed,
        )
        val held: LibrarySource = source
        assertEquals(expected, held.browseViews().value)
        assertEquals("0", SubsonicLibrarySource.ROOT_CONTAINER_ID)
        assertEquals("artists", SubsonicLibrarySource.ARTISTS_CONTAINER_ID)
        assertEquals("tracks", SubsonicLibrarySource.TRACKS_CONTAINER_ID)
    }

    @Test
    fun `the tracks root is search-only on Subsonic, which keeps the line the screen shows for an empty one`() {
        assertEquals(true, source.tracksRootIsSearchOnly())
    }

    @Test
    fun `container header follows the id shape`() {
        assertEquals(ContainersHeader.ALBUMS, source.containersHeader(SubsonicLibrarySource.ROOT_CONTAINER_ID))
        assertEquals(ContainersHeader.ARTISTS, source.containersHeader(SubsonicLibrarySource.ARTISTS_CONTAINER_ID))
        assertEquals(ContainersHeader.ALBUMS, source.containersHeader("${SubsonicLibrarySource.ARTIST_PREFIX}42"))
        assertEquals(ContainersHeader.FOLDERS, source.containersHeader("album:al1"))
        assertEquals(ContainersHeader.FOLDERS, source.containersHeader("playlists"))
        assertEquals(ContainersHeader.FOLDERS, source.containersHeader("something-else"))
    }

    @Test
    fun `search container id of a view names the view and the one-argument form is the Tracks form`() {
        assertEquals("search:t:psalms", source.searchContainerId("psalms"))
        assertEquals("search:t:psalms", source.searchContainerId("psalms", LibraryViewMode.TRACKS))
        assertEquals("search:t:psalms", source.searchContainerId("psalms", LibraryViewMode.FOLDERS))
        assertEquals("search:ar:psalms", source.searchContainerId("psalms", LibraryViewMode.ARTISTS))
        assertEquals("search:aa:psalms", source.searchContainerId("psalms", LibraryViewMode.ALBUM_ARTISTS))
        assertEquals("search:al:psalms", source.searchContainerId("psalms", LibraryViewMode.ALBUMS))
    }

    @Test
    fun `artist index leads with the playlists folder, then the artists`() = runBlocking {
        server.enqueue(
            MockResponse().setBody(
                """{"subsonic-response":{"status":"ok","version":"1.16.1","artists":{"index":[
                    {"name":"M","artist":[{"id":"1","name":"Mechanicum","albumCount":2},{"id":"2","name":"Myriad","albumCount":1}]}
                ]}}}""",
            ),
        )

        val results = source.browseTracks(containerId = SubsonicLibrarySource.ARTISTS_CONTAINER_ID).toList()

        val page = results.filterIsInstance<BrowsePageResult.Page>().single()
        assertEquals(listOf("playlists", "artist:1", "artist:2"), page.containers.map { it.id })
        assertEquals("Server Playlists", page.containers[0].title)
        assertEquals(true, results.last() is BrowsePageResult.Completed)
    }
}
