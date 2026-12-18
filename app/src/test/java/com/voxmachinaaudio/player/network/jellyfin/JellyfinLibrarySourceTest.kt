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
import com.voxmachinaaudio.player.network.library.Advertised
import com.voxmachinaaudio.player.network.library.BrowsePageResult
import com.voxmachinaaudio.player.network.library.LibrarySource
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Unit tests for [JellyfinLibrarySource] — Native Tongues G2 Gate B Wave 2a
 * (`memory/proposed/campaign_rite_of_the_second_tongue.md` §4). Idiom
 * mirrors [com.voxmachinaaudio.player.network.subsonic.SubsonicLibrarySourceTest]
 * — real MockWebServer round trips through [JellyfinApiClient] so URI/mapping
 * assertions witness what actually lands on the produced [com.voxmachinaaudio.player.network.library.NetworkTrack],
 * not merely intent.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class JellyfinLibrarySourceTest {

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

    private fun itemsResponse(itemsJson: String, total: Int): MockResponse =
        MockResponse().setResponseCode(200).setBody("""{"Items": [$itemsJson], "TotalRecordCount": $total}""")

    private fun artistJson(id: String, name: String) = """{"Id": "$id", "Name": "$name", "Type": "MusicArtist"}"""
    private fun albumJson(id: String, name: String) = """{"Id": "$id", "Name": "$name", "Type": "MusicAlbum"}"""
    private fun audioJson(
        id: String,
        name: String,
        type: String = "Audio",
        container: String = "flac",
        bitDepth: Int = 24,
        sampleRate: Int = 96000,
        mediaSourceId: String? = null,
    ) = """
        {"Id": "$id", "Name": "$name", "Type": "$type", "Album": "An Album", "Artists": ["An Artist"],
         "RunTimeTicks": 30000000,
         "MediaSources": [{${mediaSourceId?.let { "\"Id\": \"$it\", " } ?: ""}"Container": "$container",
           "MediaStreams": [{"Type": "Audio", "Codec": "flac", "BitDepth": $bitDepth, "SampleRate": $sampleRate}]}]}
    """.trimIndent()

    // ---- LibrarySource contract compliance -------------------------------------

    @Test
    fun `held as LibrarySource exposes serverId and friendlyName unchanged`() {
        val held: LibrarySource = source
        assertEquals(serverId, held.serverId)
        assertEquals("Test Jellyfin Server", held.friendlyName)
    }

    @Test
    fun `no registered credential yields typed auth-required Error, no network call`() = runTest {
        CredentialProviderRegistry.resetForTest()

        val results = source.browseTracks(containerId = JellyfinLibrarySource.ROOT_CONTAINER_ID).toList()

        assertEquals(1, results.size)
        val error = results.first() as BrowsePageResult.Error
        assertTrue(error.isAuthRequired)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `unrecognized containerId shape yields typed Error, no network call`() = runTest {
        val results = source.browseTracks(containerId = "not-a-known-shape").toList()

        assertEquals(1, results.size)
        assertTrue(results.first() is BrowsePageResult.Error)
        assertEquals(0, server.requestCount)
    }

    // ---- root: artist index -----------------------------------------------------

    @Test
    fun `root browses the Albums view and completes`() = runTest {
        // The root is the Albums view; the artist index is the Album Artists view's own root.
        server.enqueue(itemsResponse(albumJson("al1", "Palestrina"), total = 1))

        val results = source.browseTracks(containerId = JellyfinLibrarySource.ROOT_CONTAINER_ID).toList()

        val page = results.filterIsInstance<BrowsePageResult.Page>().single()
        assertEquals(0, page.tracks.size)
        // Rite of the Named Garland §4.2 -- the synthetic "Server Playlists"
        // folder leads the root's first page.
        assertEquals(2, page.containers.size)
        assertEquals("playlists", page.containers[0].id)
        assertEquals("album:al1", page.containers[1].id)
        assertEquals("Palestrina", page.containers[1].title)
        assertTrue(results.any { it is BrowsePageResult.Completed })

        val recorded = server.takeRequest()
        assertTrue(recorded.path!!.contains("IncludeItemTypes=MusicAlbum"))
    }

    @Test
    fun `paging loops StartIndex across multiple pages until total reached`() = runTest {
        server.enqueue(itemsResponse(listOf(albumJson("al1", "A"), albumJson("al2", "B")).joinToString(","), total = 3))
        server.enqueue(itemsResponse(albumJson("al3", "C"), total = 3))

        val results = source.browseTracks(containerId = JellyfinLibrarySource.ROOT_CONTAINER_ID, requestedPageSize = 2).toList()

        val pages = results.filterIsInstance<BrowsePageResult.Page>()
        assertEquals(2, pages.size)
        // +1 for the synthetic "Server Playlists" folder on the first page
        // only (§4.2) -- termination against totalRecordCount=3 still counts
        // NATIVE items only, so the second (short) page still fires.
        assertEquals(3, pages[0].containers.size)
        assertEquals(1, pages[1].containers.size)
        val completed = results.filterIsInstance<BrowsePageResult.Completed>().single()
        assertEquals(4, completed.totalContainers)

        server.takeRequest() // page 1
        val second = server.takeRequest()
        assertTrue(second.path!!.contains("StartIndex=2"))
    }

    // ---- artist -> albums ---------------------------------------------------------

    @Test
    fun `artist prefix browses that artist's albums via AlbumArtistIds (Gate B cure)`() = runTest {
        server.enqueue(itemsResponse(albumJson("al1", "Missa Papae Marcelli"), total = 1))

        val results = source.browseTracks(containerId = "${JellyfinLibrarySource.ARTIST_PREFIX}a1").toList()

        val page = results.filterIsInstance<BrowsePageResult.Page>().single()
        assertEquals("album:al1", page.containers[0].id)
        val recorded = server.takeRequest()
        assertTrue(recorded.path!!.contains("AlbumArtistIds=a1"))
    }

    // ---- album -> tracks (the only NetworkTrack-yielding branch) -------------------

    @Test
    fun `album prefix resolves tracks with source-file Advertised mapping`() = runTest {
        server.enqueue(itemsResponse(audioJson("t1", "Kyrie"), total = 1))

        val results = source.browseTracks(containerId = "${JellyfinLibrarySource.ALBUM_PREFIX}al1").toList()

        val page = results.filterIsInstance<BrowsePageResult.Page>().single()
        val track = page.tracks.single()
        assertEquals("t1", track.id)
        assertEquals(serverId, track.serverId)
        assertEquals("Kyrie", track.title)
        assertEquals("An Artist", track.artist)
        assertEquals("An Album", track.album)
        assertEquals(3000L, track.durationMs)
        assertTrue(track.uri.contains("/Audio/t1/stream"))
        assertTrue(track.uri.contains("static=true"))
        assertFalse("uri must be credential-free (NT-I2)", track.uri.contains("Token"))
        val advertised = track.advertised as Advertised.SourceFile
        assertEquals("flac", advertised.suffix)
        assertEquals(24, advertised.bitDepth)
        assertEquals(96000, advertised.samplingRate)
        assertFalse(advertised.transcodeDeclared)

        val recorded = server.takeRequest()
        assertTrue(recorded.path!!.contains("ParentId=al1"))
        assertTrue(recorded.path!!.contains("Fields=MediaSources"))
        assertTrue(recorded.path!!.contains("SortBy=ParentIndexNumber%2CIndexNumber"))
        assertTrue(recorded.path!!.contains("SortOrder=Ascending"))
    }

    @Test
    fun `a track with a MediaSources Id pins the same id onto its stream uri (Gate B cure — R-G2-5 multi-source)`() = runTest {
        server.enqueue(itemsResponse(audioJson("t1", "Kyrie", mediaSourceId = "ms-1"), total = 1))

        val results = source.browseTracks(containerId = "${JellyfinLibrarySource.ALBUM_PREFIX}al1").toList()

        val track = results.filterIsInstance<BrowsePageResult.Page>().single().tracks.single()
        assertTrue(track.uri.contains("MediaSourceId=ms-1"))
    }

    @Test
    fun `a track with no MediaSources Id degrades to today's stream uri byte-identically`() = runTest {
        server.enqueue(itemsResponse(audioJson("t1", "Kyrie"), total = 1))

        val results = source.browseTracks(containerId = "${JellyfinLibrarySource.ALBUM_PREFIX}al1").toList()

        val track = results.filterIsInstance<BrowsePageResult.Page>().single().tracks.single()
        assertFalse(track.uri.contains("MediaSourceId"))
    }

    @Test
    fun `dsd-advertised track threads suffix through unmodified (byte-arbiter verdict-independent, G1 precedent)`() = runTest {
        server.enqueue(itemsResponse(audioJson("t1", "DSD Track", container = "dsf", bitDepth = 1, sampleRate = 2822400), total = 1))

        val results = source.browseTracks(containerId = "${JellyfinLibrarySource.ALBUM_PREFIX}al1").toList()

        val track = results.filterIsInstance<BrowsePageResult.Page>().single().tracks.single()
        val advertised = track.advertised as Advertised.SourceFile
        assertEquals("dsf", advertised.suffix)
    }

    // ---- search (R-G2-5) -------------------------------------------------------------

    @Test
    fun `search prefix resolves tracks via search with Recursive true`() = runTest {
        // The search first asks once for the size of the server's answer window, then sweeps it.
        server.enqueue(itemsResponse(audioJson("t1", "Agnus Dei"), total = 1))
        server.enqueue(itemsResponse(audioJson("t1", "Agnus Dei"), total = 1))

        val results = source.browseTracks(containerId = source.searchContainerId("agnus")).toList()

        val track = results.filterIsInstance<BrowsePageResult.Page>().single().tracks.single()
        assertEquals("t1", track.id)
        val recorded = server.takeRequest()
        assertTrue(recorded.path!!.contains("searchTerm=agnus"))
        assertTrue(recorded.path!!.contains("Recursive=true"))
    }

    // ---- G2-E shape-validation guard (jellyfin#13084) --------------------------------

    /**
     * attestation.TA1 (what tested): server ignores `IncludeItemTypes=MusicArtist` and
     *   returns a mixed bag (jellyfin#13084's exact fail-open shape) -- `pageItems`'s
     *   `validateShape` guard refuses typed rather than silently widening, and the
     *   emitted [BrowsePageResult.Error] carries the exact pinned cause string (Cleared
     *   Dockets G4, D-RP-3).
     * attestation.TA2 (user-observable): a listener browsing an artist list on a server
     *   that fails open and mixes in album rows never sees the wrong item type slip
     *   silently into the list -- they see a plain-language explanation of why the
     *   listing stopped there instead.
     * attestation.TA3 (semantics): preserves `memory/proposed/campaign_rite_of_the_cleared_dockets.md`
     *   §4 I15 -- the shape-validation cause copy is pinned at every site it fires
     *   from, not left as a regression-blind string literal.
     */
    @Test
    fun `shape drift — a returned item of the wrong type — refuses typed, never silently widens`() = runTest {
        // Server ignores IncludeItemTypes=MusicAlbum and returns a mixed bag
        // (jellyfin#13084's exact fail-open shape).
        server.enqueue(
            itemsResponse(
                listOf(albumJson("al1", "A"), artistJson("a1", "Should not be here")).joinToString(","),
                total = 2,
            ),
        )

        val results = source.browseTracks(containerId = JellyfinLibrarySource.ROOT_CONTAINER_ID).toList()

        assertEquals(1, results.size)
        val error = results.first() as BrowsePageResult.Error
        assertFalse(error.isAuthRequired)
        assertEquals(
            "The server returned an unexpected item shape.",
            error.cause,
        )
        assertFalse(
            "shape-drift refusal must never silently widen into a Page",
            results.any { it is BrowsePageResult.Page },
        )
    }

    /**
     * attestation.TA1 (what tested): page 1 is clean and exactly full (`size ==
     *   requestedPageSize`) with `total=2` not yet reached, so the sweep continues to a
     *   second fetch; page 2 carries the shape drift -- the sweep emits
     *   [BrowsePageResult.PartialWithError] (not [BrowsePageResult.Error]) carrying the
     *   already-accumulated page 1 containers AND the exact pinned cause string (Cleared
     *   Dockets G4, D-RP-3).
     * attestation.TA2 (user-observable): a listener browsing a list whose FIRST page
     *   loaded correctly still sees that first page's rows when a LATER page drifts
     *   shape, rather than losing everything already gathered -- with plain-language
     *   copy explaining why the listing stopped there.
     * attestation.TA3 (semantics): preserves `memory/proposed/campaign_rite_of_the_cleared_dockets.md`
     *   §4 I15 -- the shape-validation cause copy is pinned at every site it fires
     *   from, not left as a regression-blind string literal.
     */
    @Test
    fun `shape drift after an already-accumulated page emits PartialWithError, not Error`() = runTest {
        // Page 1: clean, exactly full (size == requestedPageSize) with total=2 not yet
        // reached, so the loop continues to a second fetch. Page 2 carries drift.
        server.enqueue(itemsResponse(albumJson("al1", "A"), total = 2))
        server.enqueue(itemsResponse(artistJson("a1", "Wrong shape"), total = 2))

        val results = source.browseTracks(containerId = JellyfinLibrarySource.ROOT_CONTAINER_ID, requestedPageSize = 1).toList()

        val partial = results.filterIsInstance<BrowsePageResult.PartialWithError>().single()
        assertTrue(partial.containers.any { it.id == "album:al1" })
        assertEquals(
            "The server returned an unexpected item shape.",
            partial.cause,
        )
        assertFalse(results.any { it is BrowsePageResult.Error })
        assertEquals(1, results.filterIsInstance<BrowsePageResult.Page>().size)
    }

    // ---- credential-provider type mismatch (registry holds the wrong lane's provider) --

    @Test
    fun `a registered non-Jellyfin CredentialProvider is treated as missing, not cast-crashed`() = runTest {
        CredentialProviderRegistry.resetForTest()
        CredentialProviderRegistry.register(
            serverId,
            object : com.voxmachinaaudio.player.network.credential.CredentialProvider {
                override fun currentHeaders(): Map<String, String> = emptyMap()
                override fun onAuthRejected() = com.voxmachinaaudio.player.network.credential.RefreshOutcome.NotRefreshable
            },
        )

        val results = source.browseTracks(containerId = JellyfinLibrarySource.ROOT_CONTAINER_ID).toList()

        assertEquals(1, results.size)
        assertTrue((results.first() as BrowsePageResult.Error).isAuthRequired)
        assertEquals(0, server.requestCount)
    }

    // ---- auth-rejection mapping (typed, no local retry — see class KDoc) --------------

    @Test
    fun `a 401 maps to typed auth-required Error without a positive-rejection callback when provider not yet latched`() = runTest {
        server.enqueue(MockResponse().setResponseCode(401))
        var rejectedFor: String? = null
        val guardedSource = JellyfinLibrarySource(
            apiClient,
            serverId,
            "Test Jellyfin Server",
            onPositiveCredentialRejection = { rejectedFor = it },
        )

        val results = guardedSource.browseTracks(containerId = JellyfinLibrarySource.ROOT_CONTAINER_ID).toList()

        val error = results.first() as BrowsePageResult.Error
        assertTrue(error.isAuthRequired)
        assertNull(
            "a single unretried 401 must not, on its own, escalate to a positive-rejection verdict",
            rejectedFor,
        )
    }

    // ---- Rite of the Named Garland, G1 -- server playlists ----------------------

    /**
     * TA1 (what tested): [JellyfinLibrarySource.supportsPlaylists] returns `true`.
     * TA2 (user-observable): the "Server Playlists" folder appears in the root browse for
     *   this lane.
     * TA3 (semantics): campaign doc §5 NG-I2.
     */
    @Test
    fun `supportsPlaylists is true`() {
        assertTrue(source.supportsPlaylists())
    }

    private fun playlistJson(id: String, name: String) = """{"Id": "$id", "Name": "$name", "Type": "Playlist"}"""

    /**
     * TA1 (what tested): `browseTracks("playlists")` dispatches to
     *   [JellyfinApiClient.getPlaylists] and yields one [NetworkContainer] per playlist with
     *   the `playlist:` id prefix.
     * TA2 (user-observable): tapping the "Server Playlists" folder shows every playlist.
     * TA3 (semantics): campaign doc §4.3, NG-I2.
     */
    @Test
    fun `playlists containerId dispatches to getPlaylists and yields playlist containers`() = runTest {
        server.enqueue(itemsResponse(playlistJson("pl1", "Favorites"), total = 1))

        val results = source.browseTracks(containerId = JellyfinLibrarySource.PLAYLISTS_CONTAINER_ID).toList()

        val page = results.filterIsInstance<BrowsePageResult.Page>().single()
        assertEquals(1, page.containers.size)
        assertEquals("playlist:pl1", page.containers[0].id)
        assertEquals("Favorites", page.containers[0].title)
        assertTrue(results.any { it is BrowsePageResult.Completed })
    }

    /**
     * TA1 (what tested): `browseTracks("playlist:<id>")` dispatches to
     *   [JellyfinApiClient.getPlaylistItems] and yields the playlist's tracks in server
     *   entry order via the same mapper album tracks use.
     * TA2 (user-observable): opening a specific server playlist plays its tracks with full
     *   catalog metadata, in the order the server holds them.
     * TA3 (semantics): campaign doc §4.4, NG-I6, NG-I8.
     */
    @Test
    fun `playlist prefix containerId dispatches to getPlaylistItems and yields tracks in server order`() = runTest {
        server.enqueue(itemsResponse(listOf(audioJson("t2", "Second"), audioJson("t1", "First")).joinToString(","), total = 2))

        val results = source.browseTracks(containerId = "${JellyfinLibrarySource.PLAYLIST_PREFIX}pl1").toList()

        val page = results.filterIsInstance<BrowsePageResult.Page>().single()
        assertEquals(2, page.tracks.size)
        assertEquals("t2", page.tracks[0].id)
        assertEquals("t1", page.tracks[1].id)

        val recorded = server.takeRequest()
        assertTrue(recorded.path!!.startsWith("/Playlists/pl1/Items"))
    }

    /**
     * TA1 (what tested): [JellyfinLibrarySource.clientSortCapabilities] returns TITLE+RECENT
     *   for [JellyfinLibrarySource.PLAYLISTS_CONTAINER_ID] and [emptySet] for a
     *   [JellyfinLibrarySource.PLAYLIST_PREFIX] container -- WITHHELD (Regent fork F-G1,
     *   counsel WITHHOLD, confirmed by the Regent by name 2026-09-11): a
     *   playlist's authored order IS its meaning, a client re-sort would erase it.
     * TA2 (user-observable): the sort chip offers Title/Recent inside the playlists index,
     *   and hides entirely once inside one playlist's own tracks (empty set, the chip
     *   hides because both tiers are empty (`NetworkBrowseSort.shouldShowSortChip` union
     *   rule)).
     * TA3 (semantics): campaign doc §4.3/§4.4, per §9 counsel F-G1 WITHHOLD and §11
     *   (§4.4 amended to WITHHOLD 2026-09-11).
     */
    @Test
    fun `clientSortCapabilities is Title-Recent for the playlists index and withheld inside one playlist`() {
        assertEquals(
            setOf(com.voxmachinaaudio.player.network.library.BrowseSort.TITLE, com.voxmachinaaudio.player.network.library.BrowseSort.RECENT),
            source.clientSortCapabilities(JellyfinLibrarySource.PLAYLISTS_CONTAINER_ID),
        )
        assertEquals(
            emptySet<com.voxmachinaaudio.player.network.library.BrowseSort>(),
            source.clientSortCapabilities("${JellyfinLibrarySource.PLAYLIST_PREFIX}pl1"),
        )
    }

    /**
     * TA1 (what tested): [JellyfinLibrarySource.isPlaylistsContainer] reads `true` only for
     *   the exact [JellyfinLibrarySource.PLAYLISTS_CONTAINER_ID] literal, `false` for a
     *   [JellyfinLibrarySource.PLAYLIST_PREFIX] container, the root, and a search container.
     * TA2 (user-observable): the "this server holds no playlists" empty-state copy renders
     *   only inside the playlists INDEX itself, never inside one playlist's own (possibly
     *   empty) track listing, the root artist index, or a zero-hit search.
     * TA3 (semantics): Named Garland G1 cure wave (Ergonomicus P1); [LibrarySource.isPlaylistsContainer].
     */
    @Test
    fun `isPlaylistsContainer is true only for the playlists index, never a single playlist, root, or search`() {
        assertTrue(source.isPlaylistsContainer(JellyfinLibrarySource.PLAYLISTS_CONTAINER_ID))
        assertFalse(source.isPlaylistsContainer("${JellyfinLibrarySource.PLAYLIST_PREFIX}pl1"))
        assertFalse(source.isPlaylistsContainer(JellyfinLibrarySource.ROOT_CONTAINER_ID))
        assertFalse(source.isPlaylistsContainer("${JellyfinLibrarySource.SEARCH_PREFIX}query"))
    }

    // ---- rawItemCount pagination-termination cure (Named Garland G1 cure wave 2 — Scrutator P1) ----

    /**
     * TA1 (what tested): page size 2, `TotalRecordCount=4` (the server's own RAW,
     *   mixed-type-inclusive count -- 2 raw rows per page across 2 pages, NOT the 3 Audio
     *   rows that survive filtering) for a playlist whose Video row sits on the FIRST raw
     *   page (raw page 0 = [Audio(t1), Video(v1)]; raw page 1 = [Audio(t2), Audio(t3)]) --
     *   the sweep does NOT terminate after page 0 despite its FILTERED item count (1) being
     *   below `effectivePageSize` (2); a second request fires at `StartIndex=2` (the RAW
     *   row cursor, not `1` -- the filtered count page 0 would have advanced by pre-cure),
     *   exactly 2 requests total, `Completed.totalTracks == 3`, and no track id repeats
     *   across the two emitted pages (a `StartIndex=1` cursor would have re-requested t1).
     * TA2 (user-observable): a listener opening a mixed-type server playlist whose audio
     *   rows are interleaved with a non-audio row on the FIRST raw page sees every one of
     *   the playlist's audio tracks, not a silently truncated prefix ending at the point the
     *   stray row happened to land, and never sees a track twice.
     * TA3 (semantics): [JellyfinItemsPage.rawItemCount], [JellyfinLibrarySource.pageItems]'s
     *   short-page/`reachedTotal` check AND `startIndex` cursor advance; Named Garland G1
     *   cure wave 2 (Scrutator P1, Senioris ruling: Charter §I.1 no silent failure) + cure
     *   wave 3 -- C8 (cursor advances by raw rows).
     */
    @Test
    fun `mixed-type playlist with the stray row on page 0 does not terminate the sweep early`() = runTest {
        server.enqueue(
            itemsResponse(
                listOf(audioJson("t1", "First"), """{"Id": "v1", "Name": "A Video", "Type": "Video"}""").joinToString(","),
                total = 4,
            ),
        )
        server.enqueue(itemsResponse(listOf(audioJson("t2", "Second"), audioJson("t3", "Third")).joinToString(","), total = 4))

        val results = source.browseTracks(
            containerId = "${JellyfinLibrarySource.PLAYLIST_PREFIX}pl1",
            requestedPageSize = 2,
        ).toList()

        val pages = results.filterIsInstance<BrowsePageResult.Page>()
        assertEquals(2, pages.size)
        assertEquals(1, pages[0].tracks.size)
        assertEquals(2, pages[1].tracks.size)
        val completed = results.filterIsInstance<BrowsePageResult.Completed>().single()
        assertEquals(3, completed.totalTracks)

        assertEquals(2, server.requestCount)
        server.takeRequest() // page 0
        val second = server.takeRequest()
        assertTrue(second.path!!.contains("StartIndex=2"))

        val trackIds = pages.flatMap { it.tracks }.map { it.id }
        assertEquals(trackIds.size, trackIds.toSet().size)
    }

    /**
     * TA1 (what tested): raw page 0 = [Audio(t1), Video(v1)] with `TotalRecordCount=2` (the
     *   raw row count already reached by this one page) -- the sweep terminates after a
     *   SINGLE request via `reachedTotal`, even though the raw page is exactly
     *   `effectivePageSize` (2, not short) and the FILTERED item count (1) alone would not
     *   have signalled completeness either way.
     * TA2 (user-observable): a listener opening a short mixed-type playlist whose raw row
     *   count exactly fills one page never sees a spurious extra request past what the
     *   server already declared as the whole playlist.
     * TA3 (semantics): [JellyfinLibrarySource.pageItems]'s `reachedTotal` fork, driven by the
     *   same raw `fetchedRaw` counter as the cursor advance; Named Garland G1 cure wave 3 --
     *   C8 (cursor advances by raw rows).
     */
    @Test
    fun `mixed-type playlist reaching TotalRecordCount on a non-short raw page terminates after one request`() = runTest {
        server.enqueue(
            itemsResponse(
                listOf(audioJson("t1", "First"), """{"Id": "v1", "Name": "A Video", "Type": "Video"}""").joinToString(","),
                total = 2,
            ),
        )

        val results = source.browseTracks(
            containerId = "${JellyfinLibrarySource.PLAYLIST_PREFIX}pl1",
            requestedPageSize = 2,
        ).toList()

        val pages = results.filterIsInstance<BrowsePageResult.Page>()
        assertEquals(1, pages.size)
        assertEquals(1, pages[0].tracks.size)
        val completed = results.filterIsInstance<BrowsePageResult.Completed>().single()
        assertEquals(1, completed.totalTracks)
        assertEquals(1, server.requestCount)
    }

    /**
     * TA1 (what tested, control; RETRUED -- Cleared Dockets G4, D-UN-3, NT-I14,
     *   this test's own mechanism claim was struck): a page that is genuinely
     *   short at the raw wire level AND whose declared total the fetched raw
     *   count already reaches still terminates the sweep after one page --
     *   [JellyfinItemsPage.rawItemCount] equalling the declared
     *   `TotalRecordCount` (both 1) fires `reachedTotal`; the short-page-ALONE
     *   arm this test's docstring once credited was STRUCK at this gate (a
     *   server may cap a response below the ask without that being its last
     *   page), so this fixture's termination is now driven ENTIRELY by
     *   `reachedTotal`, not by shortness. See "short page under an unreached
     *   total continues the sweep" (Cleared Dockets G4) for the case this
     *   test used to conflate with it.
     * TA2 (user-observable): an ordinary (non-mixed-type) server playlist
     *   whose one page IS the whole playlist still completes after a single
     *   request.
     * TA3 (semantics): [JellyfinLibrarySource.pageItems]'s `reachedTotal`
     *   fork (`memory/proposed/campaign_rite_of_the_cleared_dockets.md` §4
     *   I14 -- "end Completed only on reachedTotal").
     */
    @Test
    fun `a raw page whose declared total is already reached terminates the sweep after one request`() = runTest {
        server.enqueue(itemsResponse(audioJson("t1", "Only Track"), total = 1))

        val results = source.browseTracks(
            containerId = "${JellyfinLibrarySource.PLAYLIST_PREFIX}pl1",
            requestedPageSize = 2,
        ).toList()

        val pages = results.filterIsInstance<BrowsePageResult.Page>()
        assertEquals(1, pages.size)
        val completed = results.filterIsInstance<BrowsePageResult.Completed>().single()
        assertEquals(1, completed.totalTracks)
        assertEquals(1, server.requestCount)
    }

    // ---- Cleared Dockets G4 (D-UN-3 + D-RP-1 + D-RP-2, NT-I14/I15) ----------------

    /**
     * attestation.TA1 (what tested): raw page 0 = 1 audio item, raw page 1 =
     * 1 more audio item -- BOTH short (`effectivePageSize=2`) AND under a
     * declared `TotalRecordCount=5` never reached by either -- the sweep
     * fires a THIRD request rather than terminating after either short page;
     * that third request returns an EMPTY raw page, which DOES terminate the
     * sweep (three requests total, StartIndex `0`, `1`, `2`). The two gathered
     * tracks are fewer than the declared 5, so the end is a [BrowsePageResult.PartialWithError]
     * (the listing moved), not a [BrowsePageResult.Completed]: a gathered count
     * below the server's declared total is never reported complete.
     * attestation.TA2 (user-observable): a listener browsing a server whose
     * pages come back smaller than asked (a common real-server cap, per
     * developer.plex.tv/pms and Infuse/Firecore field reports the Rite of
     * the Unclaimed Name cited for the sibling Plex lane) still sees the
     * WHOLE listing rather than a silently truncated prefix ending at
     * whichever page happened to arrive short.
     * attestation.TA3 (semantics): preserves `memory/proposed/campaign_rite_of_the_cleared_dockets.md`
     * §4 I14 -- "continue past a short page under an unreached total" AND
     * "PartialWithError on a repeated page... [terminate] on an empty page" —
     * this test exercises the CONTINUE half and the empty-page terminal half
     * together, since both sit on the same struck-arm/replacement-arm code
     * path.
     */
    @Test
    fun `two short pages under an unreached total both continue -- a third, empty page terminates`() = runTest {
        server.enqueue(itemsResponse(audioJson("t1", "First"), total = 5))
        server.enqueue(itemsResponse(audioJson("t2", "Second"), total = 5))
        server.enqueue(itemsResponse("", total = 5))

        val results = source.browseTracks(
            containerId = "${JellyfinLibrarySource.ALBUM_PREFIX}al1",
            requestedPageSize = 2,
        ).toList()

        val pages = results.filterIsInstance<BrowsePageResult.Page>()
        // Every fetched page emits a Page event, including the terminal empty one (tracks=[]).
        assertEquals(3, pages.size)
        assertEquals(1, pages[0].tracks.size)
        assertEquals(1, pages[1].tracks.size)
        assertEquals(0, pages[2].tracks.size)
        // The sweep gathered 2 of the declared 5 before the server ran dry: that is a listing that
        // moved under the sweep, not a complete one, so it ends partial with what it has.
        assertTrue(results.none { it is BrowsePageResult.Completed })
        val partial = results.filterIsInstance<BrowsePageResult.PartialWithError>().single()
        assertEquals(2, partial.tracks.size)
        assertEquals("This browse stopped before the server finished; the items gathered so far are shown.", partial.cause)

        assertEquals(3, server.requestCount)
        assertTrue(server.takeRequest().path!!.contains("StartIndex=0"))
        assertTrue(server.takeRequest().path!!.contains("StartIndex=1"))
        assertTrue(server.takeRequest().path!!.contains("StartIndex=2"))
    }

    /**
     * attestation.TA1 (what tested): raw page 0 and raw page 1 both return
     * the IDENTICAL item `Id` ("t1") -- the Rite of the Repeated Page's
     * no-progress terminal fires on the second page, emitting
     * `PartialWithError` carrying the FIRST page's already-accumulated track
     * and the pinned cause copy, WITHOUT a third request.
     * attestation.TA2 (user-observable): a server that stops honouring
     * `StartIndex` (repeats its last page forever) never hangs this browse
     * or double-lists the same track twice -- the listener sees what was
     * gathered before the repeat, with plain-language copy explaining why
     * the listing stopped there.
     * attestation.TA3 (semantics): preserves `memory/proposed/campaign_rite_of_the_cleared_dockets.md`
     * §4 I14/I15 ("PartialWithError on a repeated page"; "cap/cause copy
     * pinned at all four lanes; no casual register") and reuses
     * [com.voxmachinaaudio.player.network.subsonic.SubsonicLibrarySource.browseAlbumSweep]'s
     * own Repeated Page cause-copy sentence shape verbatim, lane-swapped to
     * "items".
     */
    @Test
    fun `a repeated raw page (identical item Id) emits PartialWithError with the pinned cause copy, no third request`() = runTest {
        server.enqueue(itemsResponse(audioJson("t1", "First"), total = 5))
        server.enqueue(itemsResponse(audioJson("t1", "First"), total = 5))

        val results = source.browseTracks(
            containerId = "${JellyfinLibrarySource.ALBUM_PREFIX}al1",
            requestedPageSize = 2,
        ).toList()

        val pages = results.filterIsInstance<BrowsePageResult.Page>()
        assertEquals(
            "only the FIRST page emits before the repeated second page is caught and refused",
            1,
            pages.size,
        )
        assertEquals("t1", pages.single().tracks.single().id)

        val partial = results.filterIsInstance<BrowsePageResult.PartialWithError>().single()
        assertEquals(1, partial.tracks.size)
        assertEquals(
            "The server sent the same items twice; the items gathered so far are shown.",
            partial.cause,
        )
        assertEquals(2, server.requestCount)
    }
}
