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
     *   `browseTracks(ROOT_CONTAINER_ID, sort = ...)` (the artist index), and
     *   asserts the recorded request's query string carries the expected
     *   `SortBy=`/`SortOrder=` presence/absence exactly.
     * TA2 (user-observable): choosing a sort option on the Jellyfin artist
     *   index actually re-queries the server with the matching native sort.
     * TA3 (semantics): Preserves the ratified mapping table (`toJellyfinSort`)
     *   — [BrowseSort.ServerDefault] omits BOTH params (C-Q2/C-Q3 dormancy:
     *   byte-identical to pre-gate behaviour), every other value pins its own
     *   `SortBy`/`SortOrder` pair.
     */
    @Test
    fun `browseTracks root artist index maps every BrowseSort to the ratified SortBy SortOrder pair`() = runTest {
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
     * TA1 (what tested): Asserts `sortCapabilities` returns the SCOPE-
     *   CONDITIONAL distinct-orderings sets — `{TITLE, RECENT}` for
     *   [JellyfinLibrarySource.ROOT_CONTAINER_ID] (queries `MusicArtist`
     *   items) and `{TITLE, ALBUM_ARTIST, RECENT}` for an `ARTIST_PREFIX`-
     *   shaped containerId (queries `MusicAlbum` items) — Gate 3 SECOND
     *   cure wave (Noosphericus P1×2, live Jellyfin master server-source
     *   comparer-type-gating): ALBUM and ALBUM_ARTIST both collapse to the
     *   `SortName` tie-break at ROOT (`AlbumComparer`/`AlbumArtistComparer`
     *   are `Audio`-type-gated and `MusicArtist` is neither), while ALBUM
     *   alone collapses at ARTIST_PREFIX scope (`MusicAlbum` is also not
     *   `Audio`, but DOES implement `IHasAlbumArtist`, so `AlbumArtistComparer`
     *   resolves genuinely at this scope). [emptySet] for an
     *   `ALBUM_PREFIX`-shaped and a `SEARCH_PREFIX`-shaped containerId.
     * TA2 (user-observable): the sort control on the Jellyfin artist index
     *   offers only TITLE/RECENT (a listener choosing "Album" or "Album
     *   Artist" there would see no reordering — the honest floor excludes
     *   it); an artist's own album listing additionally offers ALBUM_ARTIST
     *   (genuinely distinct there); neither an album's own track listing
     *   (C-Q4 — the disc/track authored-order pin) nor search results show
     *   a sort control at all.
     * TA3 (semantics): Preserves the honesty-gate contract and the C-Q4
     *   ratified exclusion of album-track containers from sortability, and
     *   now additionally never offers a key whose ordering collapses to
     *   another advertised key's ordering AT THAT SPECIFIC SCOPE — the
     *   scope-blindness the first cure wave's single flat set missed.
     */
    @Test
    fun `sortCapabilities is scope-conditional, empty for album and search`() {
        assertEquals(
            setOf(BrowseSort.TITLE, BrowseSort.RECENT),
            source.sortCapabilities(JellyfinLibrarySource.ROOT_CONTAINER_ID),
        )
        assertEquals(
            setOf(BrowseSort.TITLE, BrowseSort.ALBUM_ARTIST, BrowseSort.RECENT),
            source.sortCapabilities("${JellyfinLibrarySource.ARTIST_PREFIX}artist-1"),
        )
        assertEquals(emptySet<BrowseSort>(), source.sortCapabilities("${JellyfinLibrarySource.ALBUM_PREFIX}album-1"))
        assertEquals(emptySet<BrowseSort>(), source.sortCapabilities("${JellyfinLibrarySource.SEARCH_PREFIX}query"))
    }

    /**
     * TA1 (what tested): Asserts `clientSortCapabilities` returns [emptySet]
     *   for [JellyfinLibrarySource.ROOT_CONTAINER_ID] and an `ARTIST_PREFIX`-
     *   shaped containerId (both already server-tier above), and the full
     *   native 5-key candidate set for an `ALBUM_PREFIX`-shaped and a
     *   `SEARCH_PREFIX`-shaped containerId — Rite of the Ordered Hand,
     *   Gate 2: the exact COMPLEMENT of `sortCapabilities` above.
     * TA2 (user-observable): the client sort control appears on an album's
     *   own track listing and a search result — the two containers the
     *   SERVER tier withholds — while the artist index and an artist's
     *   albums continue to show ONLY the server-tier control (never both).
     * TA3 (semantics): Preserves the two-tier partition contract
     *   ([LibrarySource.clientSortCapabilities]'s own KDoc). Ordered Hand G2
     *   Veritas cure (Noosphericus P1) note: unlike
     *   [com.voxmachinaaudio.player.network.subsonic.SubsonicLibrarySource]/
     *   [com.voxmachinaaudio.player.network.plex.PlexLibrarySource], which
     *   WITHHOLD client sort on their own search containers (a relevance-
     *   bounded window with no total-match signal), Jellyfin's search STAYS
     *   client-sortable here deliberately — `browseSearch` paginates via the
     *   SAME `pageItems` core as every other branch, to `TotalRecordCount`,
     *   so the accumulated set genuinely IS every match by the time this
     *   lane's completeness gate would admit a re-sort at all — the
     *   per-lane wire-truth distinction this cure names.
     */
    @Test
    fun `clientSortCapabilities is the full candidate set for album and search, empty at root and artist`() {
        assertEquals(emptySet<BrowseSort>(), source.clientSortCapabilities(JellyfinLibrarySource.ROOT_CONTAINER_ID))
        assertEquals(emptySet<BrowseSort>(), source.clientSortCapabilities("${JellyfinLibrarySource.ARTIST_PREFIX}artist-1"))
        val fullCandidate = setOf(BrowseSort.TITLE, BrowseSort.ARTIST, BrowseSort.ALBUM, BrowseSort.ALBUM_ARTIST, BrowseSort.RECENT)
        assertEquals(fullCandidate, source.clientSortCapabilities("${JellyfinLibrarySource.ALBUM_PREFIX}album-1"))
        assertEquals(fullCandidate, source.clientSortCapabilities("${JellyfinLibrarySource.SEARCH_PREFIX}query"))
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
