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

package com.voxmachinaaudio.player.network.jellyfin

import com.voxmachinaaudio.player.network.credential.CredentialProviderRegistry
import com.voxmachinaaudio.player.network.library.BrowseSort
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * [BrowseSort] mapping + [JellyfinLibrarySource.sortCapabilities] — Rite of
 * the Mirrored Hand, Gate 3 ("HONEST SORT"). Idiom mirrors
 * [JellyfinLibrarySourceTest]'s own MockWebServer round-trip discipline.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class JellyfinLibrarySourceSortTest {

    private lateinit var server: MockWebServer
    private lateinit var apiClient: JellyfinApiClient
    private lateinit var source: JellyfinLibrarySource
    private val serverId = "jellyfin-server-under-test"
    private val identity = JellyfinDeviceIdentity(deviceModel = "Pixel", deviceId = "device-1", versionName = "1.0")

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        apiClient = JellyfinApiClient(server.url("/").toString().removeSuffix("/"), OkHttpClient())
        source = JellyfinLibrarySource(apiClient, serverId, "Test Jellyfin Server")
        CredentialProviderRegistry.register(
            serverId,
            JellyfinCredentialProvider(apiClient, identity, JellyfinCredentialShape.TokenOnly, initialToken = "tok-1"),
        )
    }

    @After
    fun tearDown() {
        CredentialProviderRegistry.resetForTest()
        server.shutdown()
    }

    private fun emptyItemsResponse(): MockResponse =
        MockResponse().setResponseCode(200).setBody("""{"Items": [], "TotalRecordCount": 0}""")

    /**
     * TA1 (what tested): For each (`BrowseSort`, expected `SortBy`/`SortOrder`)
     *   pair, enqueues an empty `/Items` response, collects
     *   `browseTracks(ROOT_CONTAINER_ID, sort = ...)` (the Albums root), and
     *   asserts the recorded request's query string carries the expected
     *   `SortBy=`/`SortOrder=` presence/absence exactly.
     * TA2 (user-observable): choosing a sort option on the Jellyfin Albums
     *   root actually re-queries the server with the matching native sort.
     * TA3 (semantics): Preserves the ratified mapping table (`toJellyfinSort`)
     *   — [BrowseSort.ServerDefault] omits BOTH params (C-Q2/C-Q3 dormancy:
     *   byte-identical to pre-gate behaviour), every other value pins its own
     *   `SortBy`/`SortOrder` pair.
     */
    @Test
    fun `browseTracks Albums root maps every BrowseSort to the ratified SortBy SortOrder pair`() = runTest {
        server.enqueue(emptyItemsResponse())
        source.browseTracks(containerId = JellyfinLibrarySource.ROOT_CONTAINER_ID, sort = BrowseSort.ServerDefault).toList()
        var recorded = server.takeRequest()
        assertTrue("ServerDefault must omit SortBy entirely", recorded.path!!.contains("SortBy").not())
        assertTrue("ServerDefault must omit SortOrder entirely", recorded.path!!.contains("SortOrder").not())

        server.enqueue(emptyItemsResponse())
        source.browseTracks(containerId = JellyfinLibrarySource.ROOT_CONTAINER_ID, sort = BrowseSort.TITLE).toList()
        recorded = server.takeRequest()
        assertTrue(recorded.path!!.contains("SortBy=SortName"))

        server.enqueue(emptyItemsResponse())
        source.browseTracks(containerId = JellyfinLibrarySource.ROOT_CONTAINER_ID, sort = BrowseSort.ARTIST).toList()
        recorded = server.takeRequest()
        assertTrue(recorded.path!!.contains("SortBy=AlbumArtist%2CSortName") || recorded.path!!.contains("SortBy=AlbumArtist,SortName"))

        server.enqueue(emptyItemsResponse())
        source.browseTracks(containerId = JellyfinLibrarySource.ROOT_CONTAINER_ID, sort = BrowseSort.ALBUM_ARTIST).toList()
        recorded = server.takeRequest()
        assertTrue(recorded.path!!.contains("SortBy=AlbumArtist%2CSortName") || recorded.path!!.contains("SortBy=AlbumArtist,SortName"))

        server.enqueue(emptyItemsResponse())
        source.browseTracks(containerId = JellyfinLibrarySource.ROOT_CONTAINER_ID, sort = BrowseSort.ALBUM).toList()
        recorded = server.takeRequest()
        assertTrue(recorded.path!!.contains("SortBy=Album%2CSortName") || recorded.path!!.contains("SortBy=Album,SortName"))

        server.enqueue(emptyItemsResponse())
        source.browseTracks(containerId = JellyfinLibrarySource.ROOT_CONTAINER_ID, sort = BrowseSort.RECENT).toList()
        recorded = server.takeRequest()
        assertTrue(recorded.path!!.contains("SortBy=DateCreated"))
        assertTrue(recorded.path!!.contains("SortOrder=Descending"))
    }

    /**
     * TA1 (what tested): Asserts `sortCapabilities` is the album set (TITLE, ALBUM_ARTIST, RECENT)
     *   at [JellyfinLibrarySource.ROOT_CONTAINER_ID], the only server-sorted listing, and empty for
     *   every other id.
     * TA2 (user-observable): the Albums root offers the three orderings an album row carries; no
     *   other listing shows a server sort control.
     * TA3 (semantics): no key is offered whose ordering collapses to another advertised key's.
     */
    // Rewritten for the view selector: the root is the Albums view, so its server tier is the album set
    // (an album carries an album artist, so that key is distinct there); the two artist roots, the
    // Tracks root, an artist's page and search results are gathered whole and sort on the phone; an
    // album's page lists in disc and track order with no sort at all.
    @Test
    fun `sortCapabilities is the album set at the Albums root and empty everywhere else`() {
        assertEquals(
            setOf(BrowseSort.TITLE, BrowseSort.ALBUM_ARTIST, BrowseSort.RECENT),
            source.sortCapabilities(JellyfinLibrarySource.ROOT_CONTAINER_ID),
        )
        for (id in listOf(
            JellyfinLibrarySource.ALBUM_ARTISTS_CONTAINER_ID,
            JellyfinLibrarySource.ARTISTS_CONTAINER_ID,
            JellyfinLibrarySource.TRACKS_CONTAINER_ID,
            "${JellyfinLibrarySource.ARTIST_PREFIX}artist-1",
            "${JellyfinLibrarySource.PERFORMER_PREFIX}artist-1",
            "${JellyfinLibrarySource.ALBUM_PREFIX}album-1",
            source.searchContainerId("query"),
            JellyfinLibrarySource.PLAYLISTS_CONTAINER_ID,
            "${JellyfinLibrarySource.PLAYLIST_PREFIX}p1",
            JellyfinLibrarySource.FOLDERS_CONTAINER_ID,
            "${JellyfinLibrarySource.FOLDER_PREFIX}f1",
        )) {
            assertEquals(id, emptySet<BrowseSort>(), source.sortCapabilities(id))
        }
    }

    // Rewritten alongside the test above: the exact complement of the server tier, with an album's own
    // page and a playlist's page withheld from both tiers.
    @Test
    fun `clientSortCapabilities is the full candidate set for every gathered listing, empty at the Albums root and an album`() {
        assertEquals(emptySet<BrowseSort>(), source.clientSortCapabilities(JellyfinLibrarySource.ROOT_CONTAINER_ID))
        val fullCandidate = setOf(BrowseSort.TITLE, BrowseSort.ARTIST, BrowseSort.ALBUM, BrowseSort.ALBUM_ARTIST, BrowseSort.RECENT)
        for (id in listOf(
            JellyfinLibrarySource.ALBUM_ARTISTS_CONTAINER_ID,
            JellyfinLibrarySource.ARTISTS_CONTAINER_ID,
            JellyfinLibrarySource.TRACKS_CONTAINER_ID,
            "${JellyfinLibrarySource.ARTIST_PREFIX}artist-1",
            "${JellyfinLibrarySource.PERFORMER_PREFIX}artist-1",
            source.searchContainerId("query"),
            source.searchContainerId("query", com.voxmachinaaudio.player.data.LibraryViewMode.ALBUMS),
        )) {
            assertEquals(id, fullCandidate, source.clientSortCapabilities(id))
        }
        assertEquals(emptySet<BrowseSort>(), source.clientSortCapabilities("${JellyfinLibrarySource.ALBUM_PREFIX}album-1"))
        assertEquals(emptySet<BrowseSort>(), source.clientSortCapabilities("${JellyfinLibrarySource.PLAYLIST_PREFIX}p1"))
        // A folder listing sorts on the phone with the folder sort's own keys, the local folder sort's.
        val folderKeys = setOf(
            BrowseSort.TITLE, BrowseSort.ARTIST, BrowseSort.ALBUM, BrowseSort.FILENAME, BrowseSort.TRACK, BrowseSort.RECENT, BrowseSort.OLDEST,
        )
        for (id in listOf(JellyfinLibrarySource.FOLDERS_CONTAINER_ID, "${JellyfinLibrarySource.FOLDER_PREFIX}f1")) {
            assertEquals(id, folderKeys, source.clientSortCapabilities(id))
        }
    }

    /**
     * TA1 (what tested): Asserts `supportsSearch()` is unconditionally `true`.
     * TA2 (user-observable): the network browse search field renders for
     *   every Jellyfin server — `/Items?searchTerm=` is already this class's
     *   own [JellyfinLibrarySource.browseSearch] branch.
     * TA3 (semantics): Preserves the Rite of the Mirrored Hand, Gate 5
     *   capability honesty gate for this lane.
     */
    @Test
    fun `supportsSearch is unconditionally true`() {
        assertEquals(true, source.supportsSearch())
    }
}
