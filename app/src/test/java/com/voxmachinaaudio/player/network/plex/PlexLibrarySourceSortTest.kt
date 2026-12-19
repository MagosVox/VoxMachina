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

package com.voxmachinaaudio.player.network.plex

import com.voxmachinaaudio.player.network.credential.CredentialProviderRegistry
import com.voxmachinaaudio.player.network.library.BrowseSort
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * [BrowseSort] mapping + [PlexLibrarySource.sortCapabilities] — Rite of the
 * Mirrored Hand, Gate 3 ("HONEST SORT"). Idiom mirrors
 * [PlexLibrarySourceTest]'s own MockWebServer round-trip discipline.
 */
class PlexLibrarySourceSortTest {

    private lateinit var server: MockWebServer
    private lateinit var apiClient: PlexApiClient
    private val serverId = "server-1"

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        val hostAuthority = server.url("/").toString().removeSuffix("/")
        apiClient = PlexApiClient(hostAuthority, OkHttpClient())
        CredentialProviderRegistry.register(
            serverId,
            PlexCredentialProvider(PlexAccountApiClient(), PlexClientIdentity("d", "n", "v", "1"), PlexCredentialShape.Opaque("tok")),
        )
    }

    @After
    fun tearDown() {
        server.shutdown()
        CredentialProviderRegistry.resetForTest()
    }

    private fun source() = PlexLibrarySource(apiClient, serverId, "My Plex")

    private fun emptyMetadataResponse(): MockResponse =
        MockResponse().setBody("""{"MediaContainer":{"Metadata":[]}}""")

    /**
     * TA1 (what tested): For each (`BrowseSort`, expected `sort=` value or
     *   absence) pair, enqueues an empty section-artist-index response,
     *   collects `browseTracks("${ARTISTS_SECTION_PREFIX}1", sort = ...)`, and
     *   asserts the recorded request's query string carries — or, for
     *   [BrowseSort.ServerDefault], omits — the expected `sort=` value.
     * TA2 (user-observable): choosing a sort option on a Plex music
     *   section's artist index actually re-queries the server with the
     *   matching native `sort=` value.
     * TA3 (semantics): Preserves the ratified mapping table (`toPlexSort`) —
     *   [BrowseSort.ServerDefault] omits the param entirely (C-Q2/C-Q3
     *   dormancy), every other value pins its own `sort=` string.
     */
    private fun sentSort(path: String): String? =
        java.net.URLDecoder.decode(path.substringAfter("?", ""), "UTF-8").split("&").firstOrNull { it.startsWith("sort=") }?.removePrefix("sort=")

    @Test
    fun `browseTracks section artist index sends every BrowseSort as its qualified sort ending in the artist id`() = runBlocking {
        val expected = mapOf(
            BrowseSort.ServerDefault to "artist.titleSort,artist.id",
            BrowseSort.TITLE to "artist.titleSort,artist.id",
            BrowseSort.ARTIST to "artist.titleSort,artist.id",
            BrowseSort.ALBUM_ARTIST to "artist.titleSort,artist.id",
            BrowseSort.ALBUM to "album.titleSort,artist.id",
            BrowseSort.RECENT to "artist.addedAt:desc,artist.id",
        )
        expected.forEach { (sort, value) ->
            server.enqueue(emptyMetadataResponse())
            source().browseTracks(containerId = "${PlexLibrarySource.ARTISTS_SECTION_PREFIX}1", sort = sort).toList()
            val recorded = server.takeRequest()
            assertTrue("type=8 asked: ${recorded.path}", recorded.path!!.contains("type=8"))
            assertEquals("sort=$sort", value, sentSort(recorded.path!!))
        }
    }

    /** The Albums view's section sweep sends a sort the same way, asked of the albums listing. */
    @Test
    fun `browseTracks section albums listing sends every BrowseSort as its qualified sort ending in the album id`() = runBlocking {
        val expected = mapOf(
            BrowseSort.ServerDefault to "album.titleSort,album.id",
            BrowseSort.TITLE to "album.titleSort,album.id",
            BrowseSort.ALBUM to "album.titleSort,album.id",
            BrowseSort.ARTIST to "artist.titleSort,album.titleSort,album.id",
            BrowseSort.ALBUM_ARTIST to "artist.titleSort,album.titleSort,album.id",
            BrowseSort.RECENT to "album.addedAt:desc,album.id",
        )
        expected.forEach { (sort, value) ->
            server.enqueue(emptyMetadataResponse())
            source().browseTracks(containerId = "${PlexLibrarySource.ALBUMS_SECTION_PREFIX}1", sort = sort).toList()
            val recorded = server.takeRequest()
            assertTrue("type=9 asked: ${recorded.path}", recorded.path!!.contains("type=9"))
            assertEquals("sort=$sort", value, sentSort(recorded.path!!))
        }
    }

    @Test
    fun `the tracks listing is swept in one stable id order whatever the screen's sort`() = runBlocking {
        for (sort in listOf(BrowseSort.ServerDefault, BrowseSort.TITLE)) {
            server.enqueue(emptyMetadataResponse())
            source().browseTracks(containerId = "${PlexLibrarySource.TRACKS_SECTION_PREFIX}1", sort = sort).toList()
            val recorded = server.takeRequest()
            assertTrue("type=10 asked: ${recorded.path}", recorded.path!!.contains("type=10"))
            assertEquals("track.id", sentSort(recorded.path!!))
        }
    }

    @Test
    fun `sortCapabilities is server-tier only on the Albums and Album Artists views and Album Artists offers no Album Artist key and their section containers`() {
        val albums = setOf(BrowseSort.TITLE, BrowseSort.ALBUM_ARTIST, BrowseSort.RECENT)
        val artists = setOf(BrowseSort.TITLE, BrowseSort.ALBUM, BrowseSort.RECENT)
        assertEquals(albums, source().sortCapabilities("${PlexLibrarySource.ALBUMS_SECTION_PREFIX}1"))
        assertEquals(albums, source().sortCapabilities(PlexLibrarySource.ROOT_CONTAINER_ID))
        assertEquals(artists, source().sortCapabilities("${PlexLibrarySource.ARTISTS_SECTION_PREFIX}1"))
        assertEquals(artists, source().sortCapabilities(PlexLibrarySource.ALBUM_ARTISTS_CONTAINER_ID))
        for (id in listOf(
            PlexLibrarySource.TRACKS_CONTAINER_ID,
            "${PlexLibrarySource.TRACKS_SECTION_PREFIX}1",
            "${PlexLibrarySource.ARTIST_PREFIX}artist-1",
            "${PlexLibrarySource.ALBUM_PREFIX}album-1",
            source().searchContainerId("query"),
            PlexLibrarySource.PLAYLISTS_CONTAINER_ID,
        )) {
            assertEquals(id, emptySet<BrowseSort>(), source().sortCapabilities(id))
        }
    }

    @Test
    fun `clientSortCapabilities is the full candidate set for Tracks, an artist page and a search, and empty on an album page and the server-tier views`() {
        val fullCandidate = setOf(BrowseSort.TITLE, BrowseSort.ARTIST, BrowseSort.ALBUM, BrowseSort.ALBUM_ARTIST, BrowseSort.RECENT)
        for (id in listOf(
            PlexLibrarySource.TRACKS_CONTAINER_ID,
            "${PlexLibrarySource.TRACKS_SECTION_PREFIX}1",
            "${PlexLibrarySource.ARTIST_PREFIX}artist-1",
            source().searchContainerId("query"),
        )) {
            assertEquals(id, fullCandidate, source().clientSortCapabilities(id))
        }
        for (id in listOf(
            PlexLibrarySource.ROOT_CONTAINER_ID,
            PlexLibrarySource.ALBUM_ARTISTS_CONTAINER_ID,
            "${PlexLibrarySource.ALBUMS_SECTION_PREFIX}1",
            "${PlexLibrarySource.ARTISTS_SECTION_PREFIX}1",
            "${PlexLibrarySource.ALBUM_PREFIX}album-1",
        )) {
            assertEquals(id, emptySet<BrowseSort>(), source().clientSortCapabilities(id))
        }
    }

    /**
     * A search is paged to its true total in each section, so a client sort over it is honest:
     * every search id offers the full candidate set on the phone and none on the server.
     */
    @Test
    fun `clientSortCapabilities is the full candidate set for a search containerId of every view`() {
        val fullCandidate = setOf(BrowseSort.TITLE, BrowseSort.ARTIST, BrowseSort.ALBUM, BrowseSort.ALBUM_ARTIST, BrowseSort.RECENT)
        for (view in listOf(com.voxmachinaaudio.player.data.LibraryViewMode.ALBUMS, com.voxmachinaaudio.player.data.LibraryViewMode.ALBUM_ARTISTS, com.voxmachinaaudio.player.data.LibraryViewMode.TRACKS)) {
            val id = source().searchContainerId("query", view)
            assertEquals(fullCandidate, source().clientSortCapabilities(id))
            assertEquals(emptySet<BrowseSort>(), source().sortCapabilities(id))
        }
    }

    @Test
    fun `supportsSearch is unconditionally true`() {
        assertEquals(true, source().supportsSearch())
    }
}
