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
import com.voxmachinaaudio.player.network.library.Advertised
import com.voxmachinaaudio.player.network.library.BrowsePageResult
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Unit tests for [PlexLibrarySource] — containerId routing, mapping to
 * [com.voxmachinaaudio.player.network.library.NetworkTrack], the
 * pre-open no-Part refusal, and typed-error posture. Native Tongues G4 Gate
 * B, deliverable 5.
 */
class PlexLibrarySourceTest {

    private lateinit var server: MockWebServer
    private lateinit var apiClient: PlexApiClient
    private val serverId = "server-1"

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        // a sweep asks past a page that declares no total; the empty page it is then answered ends it
        (server.dispatcher as okhttp3.mockwebserver.QueueDispatcher).setFailFast(MockResponse().setBody("""{"MediaContainer":{"Metadata":[]}}"""))
        val hostAuthority = server.url("/").toString().removeSuffix("/")
        apiClient = PlexApiClient(hostAuthority, OkHttpClient())
        CredentialProviderRegistry.register(serverId, PlexCredentialProvider(PlexAccountApiClient(), PlexClientIdentity("d", "n", "v", "1"), PlexCredentialShape.Opaque("tok")))
    }

    @After
    fun tearDown() {
        server.shutdown()
        CredentialProviderRegistry.resetForTest()
    }

    private fun source(witnessDao: com.voxmachinaaudio.player.data.db.NetworkTrackWitnessDao? = null) =
        PlexLibrarySource(apiClient, serverId, "My Plex", witnessDao = witnessDao)

    @Test
    fun `root browse over several music sections lists one row per artist-type section and no other kind`() = runBlocking {
        // opening a view root also re-reads the section list for the offers, so every ask is answered alike
        server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
            override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest) = MockResponse().setBody(
                """{"MediaContainer":{"Directory":[{"key":"1","title":"Music","type":"artist"},{"key":"2","title":"Movies","type":"movie"},{"key":"3","title":"Live","type":"artist"}]}}""",
            )
        }
        val results = source().browseTracks(PlexLibrarySource.ROOT_CONTAINER_ID).toList()
        val page = results.filterIsInstance<BrowsePageResult.Page>().first()
        // The synthetic "Server Playlists" folder leads the root's page.
        assertEquals(3, page.containers.size)
        assertEquals(PlexLibrarySource.PLAYLISTS_CONTAINER_ID, page.containers[0].id)
        assertEquals("${PlexLibrarySource.ALBUMS_SECTION_PREFIX}1", page.containers[1].id)
        assertEquals("${PlexLibrarySource.ALBUMS_SECTION_PREFIX}3", page.containers[2].id)
    }

    @Test
    fun `album track branch maps track to NetworkTrack with SourceFile evidence (Metadata shape, W-B2)`() = runBlocking {
        server.enqueue(
            MockResponse().setBody(
                """{"MediaContainer":{"Metadata":[
                    {"type":"track","ratingKey":"100","title":"Song","grandparentTitle":"Artist","parentTitle":"Album",
                     "index":1,"duration":180000,
                     "Media":[{"bitDepth":16,"samplingRate":44100,"Part":[{"key":"/library/parts/9/file.flac","container":"flac"}]}],
                     "Guid":[{"id":"mbid://mb-recording-1"}]}
                ]}}""",
            ),
        )
        val results = source().browseTracks("${PlexLibrarySource.ALBUM_PREFIX}album-1").toList()
        val page = results.filterIsInstance<BrowsePageResult.Page>().first()
        assertEquals(1, page.tracks.size)
        val track = page.tracks[0]
        assertEquals("Song", track.title)
        assertTrue(track.uri.endsWith("/library/parts/9/file.flac"))
        assertEquals("mb-recording-1", track.mbid)
        val advertised = track.advertised as Advertised.SourceFile
        assertEquals("flac", advertised.suffix)
        assertEquals(16, advertised.bitDepth)
        assertEquals(44100, advertised.samplingRate)
        assertTrue("Plex never declares a catalog transcode pairing", !advertised.transcodeDeclared)
    }

    @Test
    fun `album track branch maps track to NetworkTrack with SourceFile evidence (legacy Track-key shape fallback)`() = runBlocking {
        server.enqueue(
            MockResponse().setBody(
                """{"MediaContainer":{"Track":[
                    {"ratingKey":"100","title":"Song","grandparentTitle":"Artist","parentTitle":"Album",
                     "index":1,"duration":180000,
                     "Media":[{"bitDepth":16,"samplingRate":44100,"Part":[{"key":"/library/parts/9/file.flac","container":"flac"}]}],
                     "Guid":[{"id":"mbid://mb-recording-1"}]}
                ]}}""",
            ),
        )
        val results = source().browseTracks("${PlexLibrarySource.ALBUM_PREFIX}album-1").toList()
        val page = results.filterIsInstance<BrowsePageResult.Page>().first()
        assertEquals(1, page.tracks.size)
        val track = page.tracks[0]
        assertEquals("Song", track.title)
        assertTrue(track.uri.endsWith("/library/parts/9/file.flac"))
        assertEquals("mb-recording-1", track.mbid)
    }

    @Test
    fun `track with no direct-playable Part is refused, never emitted`() = runBlocking {
        server.enqueue(
            MockResponse().setBody(
                """{"MediaContainer":{"Track":[{"ratingKey":"100","title":"No Part Track"}]}}""",
            ),
        )
        val results = source().browseTracks("${PlexLibrarySource.ALBUM_PREFIX}album-1").toList()
        val page = results.filterIsInstance<BrowsePageResult.Page>().first()
        assertTrue("track with no Part must be dropped, not emitted with an empty uri", page.tracks.isEmpty())
    }

    @Test
    fun `search branch asks each music section's listing and yields tracks directly`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"MediaContainer":{"Directory":[{"key":"1","title":"Music","type":"artist"}]}}"""))
        server.enqueue(
            MockResponse().setBody(
                """{"MediaContainer":{"size":1,"totalSize":1,"Metadata":[
                    {"type":"track","ratingKey":"55","title":"Hit","Media":[{"Part":[{"key":"/library/parts/1/x.flac","container":"flac"}]}]}
                ]}}""",
            ),
        )
        val results = source().browseTracks(source().searchContainerId("query")).toList()
        val page = results.filterIsInstance<BrowsePageResult.Page>().first()
        assertEquals(1, page.tracks.size)
        assertEquals("Hit", page.tracks[0].title)
        server.takeRequest()
        val ask = server.takeRequest()
        assertTrue(ask.path!!.startsWith("/library/sections/1/all?"))
        assertTrue(ask.path!!.contains("type=10") && ask.path!!.contains("title=query"))
    }

    @Test
    fun `unregistered credential yields typed auth-required error, not a crash`() = runBlocking {
        CredentialProviderRegistry.unregister(serverId)
        val results = source().browseTracks(PlexLibrarySource.ROOT_CONTAINER_ID).toList()
        val error = results.filterIsInstance<BrowsePageResult.Error>().first()
        assertTrue(error.isAuthRequired)
    }

    @Test
    fun `401 from the server maps to a typed auth-required error`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(401))
        val results = source().browseTracks("${PlexLibrarySource.ALBUMS_SECTION_PREFIX}1").toList()
        val error = results.filterIsInstance<BrowsePageResult.Error>().first()
        assertTrue(error.isAuthRequired)
    }

    @Test
    fun `unrecognized containerId yields a typed not-found error`() = runBlocking {
        val results = source().browseTracks("bogus:shape").toList()
        val error = results.filterIsInstance<BrowsePageResult.Error>().first()
        assertTrue(!error.isAuthRequired)
    }

    // ---- Rite of the Named Garland, G1 -- server playlists ----------------------

    /**
     * TA1 (what tested): [PlexLibrarySource.supportsPlaylists] returns `true`.
     * TA2 (user-observable): the "Server Playlists" folder appears in the root browse for
     *   this lane.
     * TA3 (semantics): campaign doc §5 NG-I2.
     */
    @Test
    fun `supportsPlaylists is true`() {
        assertTrue(source().supportsPlaylists())
    }

    /**
     * TA1 (what tested): `browseTracks("playlists")` dispatches to
     *   [PlexApiClient.getPlaylists] and yields one [com.voxmachinaaudio.player.network.library.NetworkContainer]
     *   per playlist, reading `leafCount` as the child count.
     * TA2 (user-observable): tapping the "Server Playlists" folder shows every audio
     *   playlist with its correct track count.
     * TA3 (semantics): campaign doc §4.3, NG-I2.
     */
    @Test
    fun `playlists containerId dispatches to getPlaylists and yields playlist containers`() = runBlocking {
        server.enqueue(
            MockResponse().setBody(
                """{"MediaContainer":{"totalSize":1,"Metadata":[
                    {"ratingKey":"200","title":"Favorites","leafCount":5}
                ]}}""",
            ),
        )
        val results = source().browseTracks(PlexLibrarySource.PLAYLISTS_CONTAINER_ID).toList()
        val page = results.filterIsInstance<BrowsePageResult.Page>().first()
        assertEquals(1, page.containers.size)
        assertEquals("${PlexLibrarySource.PLAYLIST_PREFIX}200", page.containers[0].id)
        assertEquals("Favorites", page.containers[0].title)
        assertEquals(5, page.containers[0].childCount)
    }

    /**
     * TA1 (what tested): `browseTracks("playlist:<id>")` dispatches to
     *   [PlexApiClient.getPlaylistItems] and yields tracks in server entry order, keyed by
     *   `ratingKey` -- never `playlistItemID` -- via the SAME pre-open-refusal mapper every
     *   other track branch uses.
     * TA2 (user-observable): opening a specific server playlist plays its tracks in the
     *   order the server holds them; the track's identity survives being seen in a playlist
     *   as well as its own album.
     * TA3 (semantics): campaign doc §4.4, NG-I4, NG-I6, NG-I8.
     */
    @Test
    fun `playlist prefix containerId dispatches to getPlaylistItems and yields tracks keyed by ratingKey`() = runBlocking {
        server.enqueue(
            MockResponse().setBody(
                """{"MediaContainer":{"totalSize":1,"Metadata":[
                    {"type":"track","ratingKey":"100","playlistItemID":"999","title":"Song","grandparentTitle":"Artist","parentTitle":"Album",
                     "index":1,"duration":180000,
                     "Media":[{"bitDepth":16,"samplingRate":44100,"Part":[{"key":"/library/parts/9/file.flac","container":"flac"}]}]}
                ]}}""",
            ),
        )
        val results = source().browseTracks("${PlexLibrarySource.PLAYLIST_PREFIX}200").toList()
        val page = results.filterIsInstance<BrowsePageResult.Page>().first()
        assertEquals(1, page.tracks.size)
        assertEquals("100", page.tracks[0].id)
        assertTrue("track id must never be the playlistItemID row", page.tracks[0].id != "999")
        assertTrue(results.any { it is BrowsePageResult.Completed })
    }

    /**
     * TA1 (what tested): [PlexLibrarySource.clientSortCapabilities] returns TITLE-only for
     *   [PlexLibrarySource.PLAYLISTS_CONTAINER_ID] and [emptySet] for a
     *   [PlexLibrarySource.PLAYLIST_PREFIX] container -- WITHHELD (Regent fork F-G1, counsel
     *   WITHHOLD, confirmed by the Regent by name 2026-09-11): a playlist's
     *   authored order IS its meaning, a client re-sort would erase it.
     * TA2 (user-observable): the sort chip offers only "Title" inside the playlists index,
     *   and hides entirely once inside one playlist's own tracks (empty set, the chip
     *   hides because both tiers are empty (`NetworkBrowseSort.shouldShowSortChip` union
     *   rule)).
     * TA3 (semantics): campaign doc §4.3/§4.4, per §9 counsel F-G1 WITHHOLD and §11
     *   (§4.4 amended to WITHHOLD 2026-09-11).
     */
    @Test
    fun `clientSortCapabilities is Title-only for the playlists index and withheld inside one playlist`() {
        val librarySource = source()
        assertEquals(
            setOf(com.voxmachinaaudio.player.network.library.BrowseSort.TITLE),
            librarySource.clientSortCapabilities(PlexLibrarySource.PLAYLISTS_CONTAINER_ID),
        )
        assertEquals(
            emptySet<com.voxmachinaaudio.player.network.library.BrowseSort>(),
            librarySource.clientSortCapabilities("${PlexLibrarySource.PLAYLIST_PREFIX}200"),
        )
    }

    /**
     * TA1 (what tested): [PlexLibrarySource.isPlaylistsContainer] reads `true` only for
     *   the exact [PlexLibrarySource.PLAYLISTS_CONTAINER_ID] literal, `false` for a
     *   [PlexLibrarySource.PLAYLIST_PREFIX] container, the root, and a search container.
     * TA2 (user-observable): the "this server holds no playlists" empty-state copy renders
     *   only inside the playlists INDEX itself, never inside one playlist's own (possibly
     *   empty) track listing, the root section sweep, or a zero-hit search.
     * TA3 (semantics): Named Garland G1 cure wave (Ergonomicus P1); [com.voxmachinaaudio.player.network.library.LibrarySource.isPlaylistsContainer].
     */
    @Test
    fun `isPlaylistsContainer is true only for the playlists index, never a single playlist, root, or search`() {
        val librarySource = source()
        assertTrue(librarySource.isPlaylistsContainer(PlexLibrarySource.PLAYLISTS_CONTAINER_ID))
        assertFalse(librarySource.isPlaylistsContainer("${PlexLibrarySource.PLAYLIST_PREFIX}200"))
        assertFalse(librarySource.isPlaylistsContainer(PlexLibrarySource.ROOT_CONTAINER_ID))
        assertFalse(librarySource.isPlaylistsContainer("${PlexLibrarySource.SEARCH_PREFIX}query"))
    }

    // ---- Cleared Dockets G4 (D-UN-3 + D-RP-1 + D-RP-2, NT-I14/I15) ----------------

    /**
     * attestation.TA1 (what tested): [PlexLibrarySource.pageDirectories]
     * (reached via the `section:<key>` artist index) -- raw page 0 and raw
     * page 1 each return ONE directory, both SHORT (`effectivePageSize=2`)
     * and under a `totalSize=5` neither reaches -- the sweep fires a THIRD
     * request rather than terminating after either short page; that third
     * request returns an empty `Directory` array, which DOES terminate the
     * sweep (`Completed.totalContainers == 2`, three requests total).
     * attestation.TA2 (user-observable): a Plex server that caps a response
     * below the client's ask (developer.plex.tv/pms; Infuse/Firecore field
     * reports) still yields its listener the WHOLE artist index, not a
     * silently truncated prefix.
     * attestation.TA3 (semantics): preserves `memory/proposed/campaign_rite_of_the_cleared_dockets.md`
     * §4 I14 -- "continue past a short page under an unreached total" and
     * the empty-page terminal half of the same invariant.
     */
    @Test
    fun `an Album Artists sweep -- two short pages under an unreached total both continue -- an empty third page ends it partial, never complete`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"MediaContainer":{"totalSize":5,"Directory":[{"ratingKey":"a1","title":"Artist One"}]}}"""))
        server.enqueue(MockResponse().setBody("""{"MediaContainer":{"totalSize":5,"Directory":[{"ratingKey":"a2","title":"Artist Two"}]}}"""))
        server.enqueue(MockResponse().setBody("""{"MediaContainer":{"totalSize":5,"Directory":[]}}"""))

        val results = source().browseTracks("${PlexLibrarySource.ARTISTS_SECTION_PREFIX}sec1", requestedPageSize = 2).toList()

        val pages = results.filterIsInstance<BrowsePageResult.Page>()
        assertEquals(3, pages.size)
        assertEquals(1, pages[0].containers.size)
        assertEquals(1, pages[1].containers.size)
        assertEquals(0, pages[2].containers.size)
        assertTrue("the empty page ends it, but two of five declared is not a whole listing", results.none { it is BrowsePageResult.Completed })
        val partial = results.filterIsInstance<BrowsePageResult.PartialWithError>().single()
        assertEquals(2, partial.containers.size)
        assertEquals(com.voxmachinaaudio.player.network.library.BROWSE_STOPPED_ITEMS_CAUSE, partial.cause)
        assertEquals(3, server.requestCount)
    }

    /**
     * attestation.TA1 (what tested): [PlexLibrarySource.pageDirectories] --
     * raw page 0 and raw page 1 both return the IDENTICAL directory
     * `ratingKey` ("a1") -- the Rite of the Repeated Page's no-progress
     * terminal fires on the second page, emitting `PartialWithError`
     * carrying the first page's already-accumulated container and the
     * pinned cause copy, without a third request.
     * attestation.TA2 (user-observable): a server that stops honouring the
     * paging cursor (repeats its last page forever) never hangs this browse
     * or double-lists the same artist twice.
     * attestation.TA3 (semantics): preserves `memory/proposed/campaign_rite_of_the_cleared_dockets.md`
     * §4 I14/I15 and reuses [com.voxmachinaaudio.player.network.subsonic.SubsonicLibrarySource.browseAlbumSweep]'s
     * own Repeated Page cause-copy sentence shape verbatim, lane-swapped to
     * "items".
     */
    @Test
    fun `pageDirectories -- a repeated raw page (identical ratingKey) emits PartialWithError with the pinned cause copy`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"MediaContainer":{"totalSize":5,"Directory":[{"ratingKey":"a1","title":"Artist One"}]}}"""))
        server.enqueue(MockResponse().setBody("""{"MediaContainer":{"totalSize":5,"Directory":[{"ratingKey":"a1","title":"Artist One"}]}}"""))

        val results = source().browseTracks("${PlexLibrarySource.ARTISTS_SECTION_PREFIX}sec1", requestedPageSize = 2).toList()

        val pages = results.filterIsInstance<BrowsePageResult.Page>()
        assertEquals(
            "only the FIRST page emits before the repeated second page is caught and refused",
            1,
            pages.size,
        )
        val partial = results.filterIsInstance<BrowsePageResult.PartialWithError>().single()
        assertEquals(1, partial.containers.size)
        assertEquals(com.voxmachinaaudio.player.network.library.BROWSE_SAME_ITEMS_CAUSE, partial.cause)
        assertEquals(2, server.requestCount)
    }

    /**
     * attestation.TA1 (what tested): [PlexLibrarySource.browsePlaylistIndex]
     * -- raw page 0 and raw page 1 each return ONE playlist, both SHORT
     * (`effectivePageSize=2`) and under a `totalSize=5` neither reaches --
     * the sweep fires a THIRD request; that third request returns an empty
     * `Metadata` array, which terminates the sweep
     * (`Completed.totalContainers == 2`, three requests total).
     * attestation.TA2 (user-observable): a server-capped playlist index
     * still shows every playlist, not a truncated prefix.
     * attestation.TA3 (semantics): preserves `memory/proposed/campaign_rite_of_the_cleared_dockets.md`
     * §4 I14, mirroring [PlexLibrarySource.pageDirectories]'s own identical
     * cure (this method's own KDoc already names that method its paging
     * twin).
     */
    @Test
    fun `the playlist index -- two short pages under an unreached total both continue -- an empty third page ends it partial, never complete`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"MediaContainer":{"totalSize":5,"Metadata":[{"ratingKey":"200","title":"Favorites","leafCount":5}]}}"""))
        server.enqueue(MockResponse().setBody("""{"MediaContainer":{"totalSize":5,"Metadata":[{"ratingKey":"201","title":"Recents","leafCount":2}]}}"""))
        server.enqueue(MockResponse().setBody("""{"MediaContainer":{"totalSize":5,"Metadata":[]}}"""))

        val results = source().browseTracks(PlexLibrarySource.PLAYLISTS_CONTAINER_ID, requestedPageSize = 2).toList()

        assertEquals(3, results.filterIsInstance<BrowsePageResult.Page>().size)
        assertTrue(results.none { it is BrowsePageResult.Completed })
        val partial = results.filterIsInstance<BrowsePageResult.PartialWithError>().single()
        assertEquals(2, partial.containers.size)
        assertEquals(com.voxmachinaaudio.player.network.library.BROWSE_STOPPED_ITEMS_CAUSE, partial.cause)
        assertEquals(3, server.requestCount)
    }

    /**
     * attestation.TA1 (what tested): [PlexLibrarySource.browsePlaylistIndex]
     * -- raw page 0 and raw page 1 both return the IDENTICAL playlist
     * `ratingKey` ("200") -- the Repeated Page terminal fires on the second
     * page, `PartialWithError` with the pinned "playlists" cause copy, no
     * third request.
     * attestation.TA2 (user-observable): a server that repeats its last
     * playlist page forever never hangs the "Server Playlists" folder or
     * double-lists the same playlist twice.
     * attestation.TA3 (semantics): preserves `memory/proposed/campaign_rite_of_the_cleared_dockets.md`
     * §4 I14/I15 -- the "playlists" noun in the cause copy matches this
     * method's own pre-existing cap-copy noun (`browsePlaylistIndex`'s
     * `MAX_PAGE_ITERATIONS` cap message).
     */
    @Test
    fun `browsePlaylistIndex -- a repeated raw page (identical ratingKey) emits PartialWithError with the pinned playlists cause copy`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"MediaContainer":{"totalSize":5,"Metadata":[{"ratingKey":"200","title":"Favorites","leafCount":5}]}}"""))
        server.enqueue(MockResponse().setBody("""{"MediaContainer":{"totalSize":5,"Metadata":[{"ratingKey":"200","title":"Favorites","leafCount":5}]}}"""))

        val results = source().browseTracks(PlexLibrarySource.PLAYLISTS_CONTAINER_ID, requestedPageSize = 2).toList()

        val pages = results.filterIsInstance<BrowsePageResult.Page>()
        assertEquals(
            "only the FIRST page emits before the repeated second page is caught and refused",
            1,
            pages.size,
        )
        val partial = results.filterIsInstance<BrowsePageResult.PartialWithError>().single()
        assertEquals(1, partial.containers.size)
        assertEquals(com.voxmachinaaudio.player.network.library.BROWSE_SAME_ITEMS_CAUSE, partial.cause)
        assertEquals(2, server.requestCount)
    }
}
