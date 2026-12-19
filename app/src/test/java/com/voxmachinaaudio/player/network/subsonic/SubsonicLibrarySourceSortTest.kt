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
import org.junit.Before
import org.junit.Test

/**
 * [BrowseSort] mapping + [SubsonicLibrarySource.sortCapabilities] — Rite of
 * the Mirrored Hand, Gate 3 ("HONEST SORT"). Idiom mirrors
 * [SubsonicLibrarySourceTest]'s own MockWebServer round-trip discipline — a
 * real `getAlbumList2` request so the asserted `type=` query param is what
 * actually left the client, not merely the mapper function's own return
 * value in isolation.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SubsonicLibrarySourceSortTest {

    private lateinit var server: MockWebServer
    private lateinit var apiClient: SubsonicApiClient
    private lateinit var source: SubsonicLibrarySource
    private val serverId = "server-under-test"

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        val hostAuthority = server.url("/").toString().removeSuffix("/")
        apiClient = SubsonicApiClient(hostAuthority, OkHttpClient())
        source = SubsonicLibrarySource(apiClient, serverId, "Test Subsonic Server")
        CredentialProviderRegistry.register(
            serverId,
            SubsonicCredentialProvider("archmagos", "secret", SubsonicAuthScheme.TokenSalt, hostAuthority),
        )
    }

    @After
    fun tearDown() {
        CredentialProviderRegistry.resetForTest()
        server.shutdown()
    }

    private fun albumListResponse(): MockResponse =
        MockResponse().setResponseCode(200)
            .setBody("""{"subsonic-response":{"status":"ok","version":"1.16.1","albumList2":{"album":[]}}}""")

    /**
     * TA1 (what tested): For each (`BrowseSort`, expected `type=` value) pair
     *   covering every member of the enum, enqueues a stub `getAlbumList2`
     *   response, collects `browseTracks(ROOT_CONTAINER_ID, sort = ...)`, and
     *   asserts the recorded request's query string carries the expected
     *   `type=` value.
     * TA2 (user-observable): choosing "Title"/"Artist"/"Album"/"Album Artist"/
     *   "Recent" in the network browse sort control on a Subsonic root album
     *   sweep re-queries the server with the matching native sort — the
     *   album list the listener sees actually reorders, rather than the
     *   control silently doing nothing.
     * TA3 (semantics): Preserves the ratified per-lane mapping table
     *   (`toAlbumListType`) and, for [BrowseSort.ServerDefault], the C-Q2/C-Q3
     *   dormancy contract — `"alphabeticalByName"` is byte-identical to what
     *   this lane sent before this gate existed.
     */
    @Test
    fun `browseTracks maps every BrowseSort to the ratified getAlbumList2 type value`() = runTest {
        val expected = mapOf(
            BrowseSort.ServerDefault to "alphabeticalByName",
            BrowseSort.TITLE to "alphabeticalByName",
            BrowseSort.ALBUM to "alphabeticalByName",
            BrowseSort.ARTIST to "alphabeticalByArtist",
            BrowseSort.ALBUM_ARTIST to "alphabeticalByArtist",
            BrowseSort.RECENT to "newest",
        )
        expected.forEach { (sort, expectedType) ->
            server.enqueue(albumListResponse())
            source.browseTracks(containerId = SubsonicLibrarySource.ROOT_CONTAINER_ID, sort = sort).toList()
            val recorded = server.takeRequest()
            assertEquals(
                "sort=$sort must map to getAlbumList2 type=$expectedType",
                true,
                recorded.path!!.contains("type=$expectedType"),
            )
        }
    }

    /**
     * TA1 (what tested): Asserts `sortCapabilities(ROOT_CONTAINER_ID)` returns
     *   the tightened distinct-orderings 3-key set (ALBUM/ALBUM_ARTIST/RECENT
     *   — Gate 3 cure wave: TITLE/ALBUM collapse to the same
     *   `alphabeticalByName` ordering and ARTIST/ALBUM_ARTIST collapse to the
     *   same `alphabeticalByArtist` ordering at this ROOT album-sweep
     *   granularity, so TITLE and ARTIST are dropped as redundant), while
     *   `sortCapabilities` for the artist index, an artist's albums, and one
     *   album's tracks all return [emptySet].
     * TA2 (user-observable): the sort control appears ONLY on the root
     *   "Albums" flat sweep, offering only the ORDERINGS that actually differ
     *   from one another (Album / Album Artist / Recent) — the artist index,
     *   an artist's own albums, and an album's own track listing show no sort
     *   control at all (the album track listing keeps its authored disc/track
     *   order, per C-Q1).
     * TA3 (semantics): Preserves the honesty-gate contract — this class's own
     *   `sortCapabilities` answers from the SAME containerId-prefix dispatch
     *   `browseTracks` itself uses, never a static/guessed list, and now also
     *   never a REDUNDANT key that produces no observable reordering.
     */
    @Test
    fun `sortCapabilities is the tightened distinct-orderings set only for the root album sweep, empty elsewhere`() {
        assertEquals(
            setOf(BrowseSort.ALBUM, BrowseSort.ALBUM_ARTIST, BrowseSort.RECENT),
            source.sortCapabilities(SubsonicLibrarySource.ROOT_CONTAINER_ID),
        )
        assertEquals(emptySet<BrowseSort>(), source.sortCapabilities(SubsonicLibrarySource.ARTISTS_CONTAINER_ID))
        assertEquals(emptySet<BrowseSort>(), source.sortCapabilities("${SubsonicLibrarySource.ARTIST_PREFIX}artist-1"))
        assertEquals(emptySet<BrowseSort>(), source.sortCapabilities("${SubsonicLibrarySource.ALBUM_PREFIX}album-1"))
    }

    /**
     * TA1 (what tested): Asserts `sortCapabilities("search:<query>")` is empty: search3.view takes no
     *   sort parameter this class negotiates, so no server-tier sort is offered on a search.
     * TA2 (user-observable): a Subsonic search result shows no server-tier sort control (the phone-side
     *   sort chip is a separate tier, asserted below).
     * TA3 (semantics): the server tier and the phone tier stay disjoint.
     */
    @Test
    fun `sortCapabilities is empty for a search containerId`() {
        assertEquals(emptySet<BrowseSort>(), source.sortCapabilities("${SubsonicLibrarySource.SEARCH_PREFIX}agnus"))
    }

    /**
     * TA1 (what tested): Asserts `clientSortCapabilities(ROOT_CONTAINER_ID)`
     *   returns [emptySet], while every non-root containerId (artist index,
     *   an artist's albums, an album's tracks, a search result) returns the
     *   full native 5-key candidate set — Rite of the Ordered Hand, Gate 2:
     *   the exact COMPLEMENT of `sortCapabilities` above.
     * TA2 (user-observable): the client sort control appears on Subsonic's
     *   artist index / an artist's albums / an album's tracks / a search
     *   result — every container the SERVER tier withholds — while the root
     *   album sweep continues to show ONLY the server-tier control (never
     *   both).
     * TA3 (semantics): Preserves the two-tier partition contract
     *   ([LibrarySource.clientSortCapabilities]'s own KDoc) — a container is
     *   never simultaneously server-tier and client-tier.
     */
    @Test
    fun `clientSortCapabilities is the full candidate set for the artist index and an artist page, empty at root and on an album`() {
        assertEquals(emptySet<BrowseSort>(), source.clientSortCapabilities(SubsonicLibrarySource.ROOT_CONTAINER_ID))
        val fullCandidate = setOf(BrowseSort.TITLE, BrowseSort.ARTIST, BrowseSort.ALBUM, BrowseSort.ALBUM_ARTIST, BrowseSort.RECENT)
        assertEquals(fullCandidate, source.clientSortCapabilities(SubsonicLibrarySource.ARTISTS_CONTAINER_ID))
        assertEquals(fullCandidate, source.clientSortCapabilities("${SubsonicLibrarySource.ARTIST_PREFIX}artist-1"))
        assertEquals("an album lists in disc and track order; no sort applies", emptySet<BrowseSort>(), source.clientSortCapabilities("${SubsonicLibrarySource.ALBUM_PREFIX}album-1"))
    }

    /**
     * TA1 (what tested): Asserts `clientSortCapabilities` on every search container shape (song, artist,
     *   album-artist and album tags, and the untagged form) is the full candidate set.
     * TA2 (user-observable): a Subsonic search result shows the sort chip with every key, as a Jellyfin
     *   or Plex search does.
     * TA3 (semantics): a search is paged to completion, so a phone-side sort over a whole result is
     *   honest; a partial result is kept out of any user sort by the screen's completeness gate.
     */
    @Test
    fun `clientSortCapabilities is the full candidate set for every search containerId`() {
        val fullCandidate = setOf(BrowseSort.TITLE, BrowseSort.ARTIST, BrowseSort.ALBUM, BrowseSort.ALBUM_ARTIST, BrowseSort.RECENT)
        for (id in listOf("search:t:x", "search:ar:x", "search:aa:x", "search:al:x", "${SubsonicLibrarySource.SEARCH_PREFIX}agnus")) {
            assertEquals(id, fullCandidate, source.clientSortCapabilities(id))
        }
    }

    /**
     * TA1 (what tested): song, artist and album-artist searches are gathered in title order; an album
     *   search is not gathered and opens in title order through [LibrarySource.defaultClientSort].
     * TA2 (user-observable): the count shows, then the held sort; album rows arrive and take title
     *   order at completion.
     */
    @Test
    fun `a song, artist and album-artist search gather in title order and an album search opens in title order without gathering`() {
        for (id in listOf("search:t:x", "search:ar:x", "search:aa:x")) {
            assertEquals(id, BrowseSort.TITLE, source.gatheredSort(id))
            assertEquals(id, null, source.defaultClientSort(id))
        }
        assertEquals(null, source.gatheredSort("search:al:x"))
        assertEquals(BrowseSort.TITLE, source.defaultClientSort("search:al:x"))
    }

    /**
     * TA1 (what tested): Asserts `supportsSearch()` is unconditionally `true`.
     * TA2 (user-observable): the network browse search field renders for
     *   every Subsonic server — `search3.view` is baseline-universal, not a
     *   probed/optional capability.
     * TA3 (semantics): Preserves the Gate 5 ruling that [SubsonicLibrarySource.supportsSearch]
     *   is NOT gated on [SubsonicApiClient.probePagedSearchCapability]
     *   (a different, suspend, DB-backed question — see that method's own
     *   KDoc).
     */
    @Test
    fun `supportsSearch is unconditionally true`() {
        assertEquals(true, source.supportsSearch())
    }
}
