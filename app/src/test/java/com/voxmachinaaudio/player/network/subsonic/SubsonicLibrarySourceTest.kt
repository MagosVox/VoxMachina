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
import com.voxmachinaaudio.player.network.library.Advertised
import com.voxmachinaaudio.player.network.library.BrowsePageResult
import com.voxmachinaaudio.player.network.library.BrowseSort
import com.voxmachinaaudio.player.network.library.LibrarySource
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Unit tests for [SubsonicLibrarySource] — Native Tongues G1 Gate B Wave 2
 * (`memory/proposed/campaign_rite_of_the_first_tongue.md` §4). MockWebServer
 * idiom shared with [SubsonicApiClientTest] — a real HTTP round trip so URI
 * assertions (NT-I2: no auth params in any produced [com.voxmachinaaudio.player.network.library.NetworkTrack.uri])
 * prove something a captured request object could not: what actually landed
 * in the mapped domain object.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SubsonicLibrarySourceTest {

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

    // ---- LibrarySourceContractTest-idiom compliance ------------------------

    @Test
    fun `held as LibrarySource exposes serverId and friendlyName unchanged`() {
        val held: LibrarySource = source
        assertEquals(serverId, held.serverId)
        assertEquals("Test Subsonic Server", held.friendlyName)
    }

    @Test
    fun `LibrarySource-typed browseTracks with default page size resolves the interface default`() = runTest {
        server.enqueue(albumListResponse(emptyList()))
        val held: LibrarySource = source

        val results = held.browseTracks(containerId = SubsonicLibrarySource.ROOT_CONTAINER_ID).toList()

        val recorded = server.takeRequest()
        assertTrue(recorded.path!!.contains("size=${LibrarySource.DEFAULT_PAGE_SIZE}"))
        assertTrue(results.any { it is BrowsePageResult.Completed })
    }

    // ---- credential resolution ----------------------------------------------

    @Test
    fun `no registered credential yields typed auth-required Error, no network call`() = runTest {
        CredentialProviderRegistry.resetForTest()

        val results = source.browseTracks(containerId = SubsonicLibrarySource.ROOT_CONTAINER_ID).toList()

        assertEquals(1, results.size)
        val error = results.first() as BrowsePageResult.Error
        assertTrue(error.isAuthRequired)
        assertEquals(0, server.requestCount)
    }

    // ---- root: flat album sweep via getAlbumList2 (paged, offset loop) ------

    @Test
    fun `root album sweep pages via getAlbumList2 and completes only on an EMPTY page -- a short page is not the last page`() = runTest {
        // Rite of the Unclaimed Name (SW-P1-1): 2 albums against a page ask
        // of 5 is a SHORT page, and a short page proves nothing -- the sweep
        // must ask again and stop only when the server returns nothing.
        server.enqueue(albumListResponse(listOf("al1" to "Litanies", "al2" to "Psalms")))
        server.enqueue(albumListResponse(emptyList())) // the only terminal signal

        val results = source.browseTracks(containerId = SubsonicLibrarySource.ROOT_CONTAINER_ID, requestedPageSize = 5).toList()

        val pages = results.filterIsInstance<BrowsePageResult.Page>()
        assertEquals("short page, then the empty page that ends the sweep", 2, pages.size)
        val page = pages[0]
        assertEquals(0, page.tracks.size)
        // Rite of the Named Garland §4.2 -- the synthetic "Server Playlists"
        // folder leads the root's first page, ahead of the native album rows.
        assertEquals(3, page.containers.size)
        assertEquals("playlists", page.containers[0].id)
        assertEquals("Server Playlists", page.containers[0].title)
        assertEquals("album:al1", page.containers[1].id)
        assertEquals("Litanies", page.containers[1].title)
        assertEquals("the empty trailing page carries no rows and no repeated folder", 0, pages[1].containers.size)

        assertTrue(server.takeRequest().path!!.contains("offset=0"))
        assertTrue("the short page must NOT terminate; a second fetch follows at offset=2", server.takeRequest().path!!.contains("offset=2"))

        val completed = results.filterIsInstance<BrowsePageResult.Completed>().single()
        assertEquals(0, completed.totalTracks)
        assertEquals(3, completed.totalContainers)
    }

    @Test
    fun `root album sweep loops offset across multiple pages until the empty page`() = runTest {
        server.enqueue(albumListResponse(listOf("a" to "A", "b" to "B"))) // full page, size=2
        server.enqueue(albumListResponse(listOf("c" to "C"))) // short page -- NOT terminal
        server.enqueue(albumListResponse(emptyList())) // empty page -- terminates

        val results = source.browseTracks(containerId = SubsonicLibrarySource.ROOT_CONTAINER_ID, requestedPageSize = 2).toList()

        val pages = results.filterIsInstance<BrowsePageResult.Page>()
        assertEquals(3, pages.size)
        // Synthetic "Server Playlists" folder prepended to the FIRST page
        // only (§4.2) -- 2 native rows + 1 folder on page 0, 1 native row
        // (no repeat) on page 1, nothing on the empty page 2.
        assertEquals(3, pages[0].containers.size)
        assertEquals("playlists", pages[0].containers[0].id)
        assertEquals(1, pages[1].containers.size)
        assertEquals(0, pages[2].containers.size)

        assertTrue(server.takeRequest().path!!.contains("offset=0"))
        assertTrue(server.takeRequest().path!!.contains("offset=2"))
        assertTrue("offset advances by what the server actually returned (1), not by the ask (2)", server.takeRequest().path!!.contains("offset=3"))

        assertTrue(results.last() is BrowsePageResult.Completed)
    }

    @Test
    fun `SW-P1-1 -- a server that caps the page below the ask still yields every album`() = runTest {
        // The defect this rite cures: the client asks for 5, the server serves
        // at most 2 per page (its own cap, permitted by the spec). Pre-cure
        // the first 2-row page read as "short = done" and albums c/d/e were
        // silently absent from the root listing.
        server.enqueue(albumListResponse(listOf("a" to "A", "b" to "B")))
        server.enqueue(albumListResponse(listOf("c" to "C", "d" to "D")))
        server.enqueue(albumListResponse(listOf("e" to "E")))
        server.enqueue(albumListResponse(emptyList()))

        val results = source.browseTracks(containerId = SubsonicLibrarySource.ROOT_CONTAINER_ID, requestedPageSize = 5).toList()

        val listed = results.filterIsInstance<BrowsePageResult.Page>()
            .flatMap { it.containers }
            .map { it.id }
            .filter { it.startsWith(SubsonicLibrarySource.ALBUM_PREFIX) }
        assertEquals(
            "every album the server served across its own page cap must reach the listing",
            listOf("album:a", "album:b", "album:c", "album:d", "album:e"),
            listed,
        )
        assertEquals(4, server.requestCount)
        assertTrue(server.takeRequest().path!!.contains("offset=0"))
        assertTrue(server.takeRequest().path!!.contains("offset=2"))
        assertTrue(server.takeRequest().path!!.contains("offset=4"))
        assertTrue(server.takeRequest().path!!.contains("offset=5"))

        val completed = results.filterIsInstance<BrowsePageResult.Completed>().single()
        assertEquals("5 albums + the Server Playlists folder", 6, completed.totalContainers)
    }

    @Test
    fun `Repeated Page -- a server that ignores offset ends the sweep after the second identical page, never Completed`() = runTest {
        // Rite of the Repeated Page (F-UN-1): the same 2-album page for every
        // ask. Under the empty-page rule alone this spun to the 500 cap and
        // accumulated 500 copies of the library. Now the second identical page
        // ends the sweep at once -- not emitted, not accumulated, not Completed.
        repeat(3) { server.enqueue(albumListResponse(listOf("a" to "A", "b" to "B"))) }

        val results = source.browseTracks(containerId = SubsonicLibrarySource.ROOT_CONTAINER_ID, requestedPageSize = 5).toList()

        val pages = results.filterIsInstance<BrowsePageResult.Page>()
        assertEquals("only the FIRST page is emitted; the repeat is not", 1, pages.size)
        assertEquals(3, pages[0].containers.size)
        assertEquals("exactly two fetches: the page, and the repeat that ends it", 2, server.requestCount)
        assertTrue(server.takeRequest().path!!.contains("offset=0"))
        assertTrue(server.takeRequest().path!!.contains("offset=2"))

        val partial = results.last() as BrowsePageResult.PartialWithError
        assertEquals("the folder + 2 albums, no duplicates", 3, partial.containers.size)
        assertEquals(listOf("playlists", "album:a", "album:b"), partial.containers.map { it.id })
        assertTrue(partial.cause.contains("the same albums twice", ignoreCase = true))
        assertFalse("glass carries the surface's nouns, never the loop's", partial.cause.contains("page", ignoreCase = true))
        assertTrue("a repeated page is never Completed -- the sweep cannot know the listing is whole", results.none { it is BrowsePageResult.Completed })
    }

    @Test
    fun `Repeated Page -- the iteration cap still ends a sweep of DISTINCT pages with copy that claims only its own ceiling`() = runTest {
        // 500 distinct one-album pages (the dispatcher keys the album on the
        // asked offset, so no page repeats and the no-progress terminal never
        // fires). The cap arm is this sweep's own ceiling; its copy must not
        // claim what the server holds.
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val offset = request.requestUrl!!.queryParameter("offset")!!
                return albumListResponse(listOf("al-$offset" to "Album $offset"))
            }
        }

        val results = source.browseTracks(containerId = SubsonicLibrarySource.ROOT_CONTAINER_ID, requestedPageSize = 1).toList()

        assertEquals(SubsonicLibrarySource.MAX_ALBUM_PAGE_ITERATIONS, server.requestCount)
        assertEquals(SubsonicLibrarySource.MAX_ALBUM_PAGE_ITERATIONS, results.filterIsInstance<BrowsePageResult.Page>().size)
        val partial = results.last() as BrowsePageResult.PartialWithError
        assertEquals("500 albums + the Server Playlists folder", SubsonicLibrarySource.MAX_ALBUM_PAGE_ITERATIONS + 1, partial.containers.size)
        assertEquals("every accumulated album is distinct", partial.containers.size, partial.containers.map { it.id }.toSet().size)
        assertTrue(partial.cause.contains("stopped before the server finished", ignoreCase = true))
        assertFalse("the cap copy must not assert what the server holds", partial.cause.contains("holds more", ignoreCase = true))
        assertTrue(results.none { it is BrowsePageResult.Completed })
    }

    @Test
    fun `root album sweep on empty library completes with zero containers`() = runTest {
        server.enqueue(albumListResponse(emptyList()))

        val results = source.browseTracks(containerId = SubsonicLibrarySource.ROOT_CONTAINER_ID).toList()

        val page = results.filterIsInstance<BrowsePageResult.Page>().single()
        // Rite of the Named Garland §4.2 -- an empty album library still
        // carries the synthetic "Server Playlists" folder; the root is never
        // truly empty once supportsPlaylists() is true.
        assertEquals(1, page.containers.size)
        assertEquals("playlists", page.containers[0].id)
        val completed = results.filterIsInstance<BrowsePageResult.Completed>().single()
        assertEquals(1, completed.totalContainers)
    }

    @Test
    fun `root album sweep envelope error with no accumulation yields typed Error`() = runTest {
        server.enqueue(
            MockResponse().setBody(
                """{"subsonic-response":{"status":"failed","version":"1.16.1","error":{"code":50,"message":"denied"}}}""",
            ),
        )

        val results = source.browseTracks(containerId = SubsonicLibrarySource.ROOT_CONTAINER_ID).toList()

        assertEquals(1, results.size)
        val error = results.first() as BrowsePageResult.Error
        assertTrue("code 50 (NOT_AUTHORIZED) must be surfaced as auth-required", error.isAuthRequired)
    }

    @Test
    fun `root album sweep envelope error mid-loop with prior accumulation yields PartialWithError`() = runTest {
        server.enqueue(albumListResponse(listOf("a" to "A", "b" to "B"))) // full page, size=2 — triggers a second fetch
        server.enqueue(
            MockResponse().setBody(
                """{"subsonic-response":{"status":"failed","version":"1.16.1","error":{"code":10,"message":"missing param"}}}""",
            ),
        )

        val results = source.browseTracks(containerId = SubsonicLibrarySource.ROOT_CONTAINER_ID, requestedPageSize = 2).toList()

        val partial = results.filterIsInstance<BrowsePageResult.PartialWithError>().single()
        // Rite of the Named Garland §4.2 -- the first (successful) page's
        // synthetic "Server Playlists" folder survives into the accumulated
        // PartialWithError set.
        assertEquals(3, partial.containers.size)
        assertFalse("code 10 is not an auth-class error", partial.cause.isEmpty())
    }

    // ---- Gate B cure 1: requestedPageSize above the client clamp -------------

    @Test
    fun `root album sweep with requestedPageSize above the 500 clamp does not truncate -- second page is fetched`() = runTest {
        // A clamped-500-sized first page must NOT read as "sweep complete"
        // just because it fell short of the raw requestedPageSize=600. Under
        // the empty-page rule (SW-P1-1) the clamp feeds no termination
        // comparison at all -- only the outbound `size`.
        val firstPageAlbums = (1..500).map { "al$it" to "Album $it" }
        server.enqueue(albumListResponse(firstPageAlbums))
        server.enqueue(albumListResponse(listOf("al501" to "Album 501"))) // short page -- NOT terminal
        server.enqueue(albumListResponse(emptyList())) // genuinely done

        val results = source.browseTracks(containerId = SubsonicLibrarySource.ROOT_CONTAINER_ID, requestedPageSize = 600).toList()

        val pages = results.filterIsInstance<BrowsePageResult.Page>()
        assertEquals("a full 500-row page above the 500 clamp must trigger a second fetch", 3, pages.size)
        // +1 for the synthetic "Server Playlists" folder prepended to the
        // first page only (§4.2).
        assertEquals(501, pages[0].containers.size)
        assertEquals(1, pages[1].containers.size)
        assertEquals(0, pages[2].containers.size)

        val completed = results.filterIsInstance<BrowsePageResult.Completed>().single()
        assertEquals(502, completed.totalContainers)

        val firstRequest = server.takeRequest()
        assertTrue("the outbound request itself must still be clamped to 500", firstRequest.path!!.contains("size=500"))
        val secondRequest = server.takeRequest()
        assertTrue(secondRequest.path!!.contains("offset=500"))
        val thirdRequest = server.takeRequest()
        assertTrue(thirdRequest.path!!.contains("offset=501"))
    }

    // ---- Gate B cure 4: malformed (non-JSON) response bodies -----------------

    @Test
    fun `root album sweep against an HTML-as-200 body yields typed Error, does not throw`() = runTest {
        server.enqueue(MockResponse().setBody("<html><body>Not Found</body></html>"))

        val results = source.browseTracks(containerId = SubsonicLibrarySource.ROOT_CONTAINER_ID).toList()

        assertEquals(1, results.size)
        val error = results.first() as BrowsePageResult.Error
        assertFalse("a malformed body is not an auth-class error", error.isAuthRequired)
        assertFalse("the typed cause must never carry raw response-body content (NT-I2)", error.cause.contains("<html>"))
    }

    @Test
    fun `album containerId against an HTML-as-200 body yields typed Error, does not throw`() = runTest {
        server.enqueue(MockResponse().setBody("<html><body>Not Found</body></html>"))

        val results = source.browseTracks(containerId = "${SubsonicLibrarySource.ALBUM_PREFIX}al1").toList()

        assertEquals(1, results.size)
        assertTrue(results.first() is BrowsePageResult.Error)
    }

    // ---- artist index / artist albums (getArtists / getArtist) --------------

    @Test
    fun `artist index sentinel returns artist containers from getArtists`() = runTest {
        server.enqueue(
            MockResponse().setBody(
                """{"subsonic-response":{"status":"ok","version":"1.16.1","artists":{"index":[
                    {"name":"M","artist":[{"id":"1","name":"Mechanicum","albumCount":2}]}
                ]}}}""",
            ),
        )

        val results = source.browseTracks(containerId = SubsonicLibrarySource.ARTISTS_CONTAINER_ID).toList()

        val page = results.filterIsInstance<BrowsePageResult.Page>().single()
        // The synthetic "Server Playlists" folder leads the artist index, ahead of the artists.
        assertEquals(2, page.containers.size)
        assertEquals("playlists", page.containers[0].id)
        assertEquals("artist:1", page.containers[1].id)
        assertEquals("Mechanicum", page.containers[1].title)
        assertTrue(results.last() is BrowsePageResult.Completed)
    }

    @Test
    fun `artist containerId returns that artist's albums from getArtist`() = runTest {
        server.enqueue(
            MockResponse().setBody(
                """{"subsonic-response":{"status":"ok","version":"1.16.1","artist":{
                    "id":"1","name":"Mechanicum","albumCount":1,
                    "album":[{"id":"al1","name":"Litanies","songCount":9}]
                }}}""",
            ),
        )

        val results = source.browseTracks(containerId = "${SubsonicLibrarySource.ARTIST_PREFIX}1").toList()

        val page = results.filterIsInstance<BrowsePageResult.Page>().single()
        assertEquals(1, page.containers.size)
        assertEquals("album:al1", page.containers[0].id)

        val recorded = server.takeRequest()
        assertTrue(recorded.path!!.contains("id=1"))
    }

    // ---- album tracks (getAlbum) — the only track-yielding branch -----------

    @Test
    fun `album containerId returns tracks from getAlbum`() = runTest {
        server.enqueue(
            MockResponse().setBody(
                """{"subsonic-response":{"status":"ok","version":"1.16.1","album":{
                    "id":"al1","name":"Litanies","songCount":1,
                    "song":[{
                        "id":"s1","title":"Binary Psalm","album":"Litanies","artist":"Mechanicum",
                        "duration":300,"suffix":"flac","contentType":"audio/flac","coverArt":"al1"
                    }]
                }}}""",
            ),
        )

        val results = source.browseTracks(containerId = "${SubsonicLibrarySource.ALBUM_PREFIX}al1").toList()

        val page = results.filterIsInstance<BrowsePageResult.Page>().single()
        assertEquals(1, page.tracks.size)
        val track = page.tracks.single()
        assertEquals("Binary Psalm", track.title)
        assertEquals(300_000L, track.durationMs)
        assertEquals(serverId, track.serverId)

        val completed = results.filterIsInstance<BrowsePageResult.Completed>().single()
        assertEquals(1, completed.totalTracks)
    }

    @Test
    fun `mapped track uri is download view — the ratified G1 primary — with no auth params (NT-I2)`() = runTest {
        server.enqueue(
            MockResponse().setBody(
                """{"subsonic-response":{"status":"ok","version":"1.16.1","album":{
                    "id":"al1","name":"Litanies","songCount":1,
                    "song":[{"id":"s1","title":"Binary Psalm","suffix":"flac","contentType":"audio/flac"}]
                }}}""",
            ),
        )

        val results = source.browseTracks(containerId = "${SubsonicLibrarySource.ALBUM_PREFIX}al1").toList()

        val track = results.filterIsInstance<BrowsePageResult.Page>().single().tracks.single()
        assertTrue(
            "uri must use download.view — the ratified crusade §G1 download-first primary " +
                "(Senioris ruling 2026-08-28: the G5 excision covers the save-to-device downloads " +
                "feature, not this endpoint)",
            track.uri.contains("download.view"),
        )
        assertFalse("download.view is the primary, not the format=raw fallback", track.uri.contains("stream.view"))
        // Query-param-boundary checks, not bare substrings — guards against a
        // future param whose name happens to share a bare substring with an
        // auth param name (e.g. a hypothetical "format=raw" sharing "t=").
        assertFalse("mapped uri must never carry auth material (NT-I2)", track.uri.containsQueryParam("u"))
        assertFalse(track.uri.containsQueryParam("t"))
        assertFalse(track.uri.containsQueryParam("s"))
        assertFalse(track.uri.containsQueryParam("apiKey"))
    }

    /** True when [this] contains `?<name>=` or `&<name>=` — a real query-param
     *  presence check, immune to bare-substring false positives (e.g.
     *  `"format=raw"` containing the bare substring `"t="`). */
    private fun String.containsQueryParam(name: String): Boolean =
        contains("?$name=") || contains("&$name=")

    @Test
    fun `mapped albumArtUri is credential-free coverArt url when coverArt present`() = runTest {
        server.enqueue(
            MockResponse().setBody(
                """{"subsonic-response":{"status":"ok","version":"1.16.1","album":{
                    "id":"al1","name":"Litanies","songCount":1,
                    "song":[{"id":"s1","title":"Binary Psalm","suffix":"flac","contentType":"audio/flac","coverArt":"al1"}]
                }}}""",
            ),
        )

        val track = source.browseTracks(containerId = "${SubsonicLibrarySource.ALBUM_PREFIX}al1").toList()
            .filterIsInstance<BrowsePageResult.Page>().single().tracks.single()

        assertTrue(track.albumArtUri!!.contains("getCoverArt.view"))
        assertFalse(track.albumArtUri!!.contains("u="))
    }

    @Test
    fun `mapped albumArtUri is null when coverArt absent`() = runTest {
        server.enqueue(
            MockResponse().setBody(
                """{"subsonic-response":{"status":"ok","version":"1.16.1","album":{
                    "id":"al1","name":"Litanies","songCount":1,
                    "song":[{"id":"s1","title":"Binary Psalm","suffix":"flac","contentType":"audio/flac"}]
                }}}""",
            ),
        )

        val track = source.browseTracks(containerId = "${SubsonicLibrarySource.ALBUM_PREFIX}al1").toList()
            .filterIsInstance<BrowsePageResult.Page>().single().tracks.single()

        assertNull(track.albumArtUri)
    }

    // ---- Advertised.SourceFile / transcodeDeclared pin -----------------------

    @Test
    fun `mapped Advertised SourceFile carries suffix contentType and no transcode when server declares none`() = runTest {
        server.enqueue(
            MockResponse().setBody(
                """{"subsonic-response":{"status":"ok","version":"1.16.1","album":{
                    "id":"al1","name":"Litanies","songCount":1,
                    "song":[{"id":"s1","title":"Binary Psalm","suffix":"flac","contentType":"audio/flac"}]
                }}}""",
            ),
        )

        val track = source.browseTracks(containerId = "${SubsonicLibrarySource.ALBUM_PREFIX}al1").toList()
            .filterIsInstance<BrowsePageResult.Page>().single().tracks.single()

        val advertised = track.advertised as Advertised.SourceFile
        assertEquals("flac", advertised.suffix)
        assertEquals("audio/flac", advertised.contentType)
        assertFalse(advertised.transcodeDeclared)
    }

    @Test
    fun `mapped Advertised SourceFile surfaces transcodeDeclared true — the pre-open admission seam`() = runTest {
        server.enqueue(
            MockResponse().setBody(
                """{"subsonic-response":{"status":"ok","version":"1.16.1","album":{
                    "id":"al1","name":"Litanies","songCount":1,
                    "song":[{
                        "id":"s1","title":"Binary Psalm","suffix":"dsf","contentType":"audio/dsf",
                        "transcodedContentType":"audio/mpeg","transcodedSuffix":"mp3"
                    }]
                }}}""",
            ),
        )

        val track = source.browseTracks(containerId = "${SubsonicLibrarySource.ALBUM_PREFIX}al1").toList()
            .filterIsInstance<BrowsePageResult.Page>().single().tracks.single()

        val advertised = track.advertised as Advertised.SourceFile
        assertTrue(
            "transcodeDeclared must be correctly computed from the Child's own fields even though " +
                "no pre-open admission consumer exists yet in this clave's surface (see class KDoc).",
            advertised.transcodeDeclared,
        )
        assertEquals("audio/mpeg", advertised.transcodedContentType)
        assertEquals("mp3", advertised.transcodedSuffix)
        // Still visible/browsable — never silently dropped from the listing.
        assertEquals("Binary Psalm", track.title)
    }

    // ---- Advertised.SourceFile bitDepth/samplingRate pin (Native Tongues G1 Gate C) ----

    @Test
    fun `mapped Advertised SourceFile carries bitDepth and samplingRate when attested`() = runTest {
        server.enqueue(
            MockResponse().setBody(
                """{"subsonic-response":{"status":"ok","version":"1.16.1","album":{
                    "id":"al1","name":"Litanies","songCount":1,
                    "song":[{
                        "id":"s1","title":"Binary Psalm","suffix":"flac","contentType":"audio/flac",
                        "bitDepth":24,"samplingRate":96000
                    }]
                }}}""",
            ),
        )

        val track = source.browseTracks(containerId = "${SubsonicLibrarySource.ALBUM_PREFIX}al1").toList()
            .filterIsInstance<BrowsePageResult.Page>().single().tracks.single()

        val advertised = track.advertised as Advertised.SourceFile
        assertEquals(24, advertised.bitDepth)
        assertEquals(96000, advertised.samplingRate)
    }

    // ---- Advertised.SourceFile sizeBytes carriage (Rite of the Unbrokered Byte Gate C §1.7) ----

    @Test
    fun `mapped Advertised SourceFile carries catalog sizeBytes when attested`() = runTest {
        // Carriage-only witness evidence: the Child's own `size` (source-file byte
        // count, L21 directory-listing provenance) survives onto
        // Advertised.SourceFile.sizeBytes. No comparator consumes it yet — see
        // that field's KDoc for why an exact Content-Length compare is unlawful
        // without a ratified tolerance.
        server.enqueue(
            MockResponse().setBody(
                """{"subsonic-response":{"status":"ok","version":"1.16.1","album":{
                    "id":"al1","name":"Litanies","songCount":1,
                    "song":[{
                        "id":"s1","title":"Binary Psalm","suffix":"flac","contentType":"audio/flac",
                        "size":31337442
                    }]
                }}}""",
            ),
        )

        val track = source.browseTracks(containerId = "${SubsonicLibrarySource.ALBUM_PREFIX}al1").toList()
            .filterIsInstance<BrowsePageResult.Page>().single().tracks.single()

        assertEquals(31_337_442L, (track.advertised as Advertised.SourceFile).sizeBytes)
    }

    @Test
    fun `mapped Advertised SourceFile sizeBytes is null when the catalog does not attest it`() = runTest {
        server.enqueue(
            MockResponse().setBody(
                """{"subsonic-response":{"status":"ok","version":"1.16.1","album":{
                    "id":"al1","name":"Litanies","songCount":1,
                    "song":[{"id":"s1","title":"Binary Psalm","suffix":"flac","contentType":"audio/flac"}]
                }}}""",
            ),
        )

        val track = source.browseTracks(containerId = "${SubsonicLibrarySource.ALBUM_PREFIX}al1").toList()
            .filterIsInstance<BrowsePageResult.Page>().single().tracks.single()

        assertNull((track.advertised as Advertised.SourceFile).sizeBytes)
    }

    @Test
    fun `mapped Advertised SourceFile leaves bitDepth and samplingRate null on a legacy server response`() = runTest {
        server.enqueue(
            MockResponse().setBody(
                """{"subsonic-response":{"status":"ok","version":"1.16.1","album":{
                    "id":"al1","name":"Litanies","songCount":1,
                    "song":[{"id":"s1","title":"Binary Psalm","suffix":"flac","contentType":"audio/flac"}]
                }}}""",
            ),
        )

        val track = source.browseTracks(containerId = "${SubsonicLibrarySource.ALBUM_PREFIX}al1").toList()
            .filterIsInstance<BrowsePageResult.Page>().single().tracks.single()

        val advertised = track.advertised as Advertised.SourceFile
        assertNull(
            "A legacy (non-OpenSubsonic) response carrying no bitDepth/samplingRate fields " +
                "must fall to the header-witness path unchanged — never fabricated.",
            advertised.bitDepth,
        )
        assertNull(advertised.samplingRate)
    }

    // ---- unrecognized containerId --------------------------------------------

    @Test
    fun `unrecognized containerId shape yields typed Error, no network call`() = runTest {
        val results = source.browseTracks(containerId = "not-a-recognized-shape").toList()

        assertEquals(1, results.size)
        assertTrue(results.first() is BrowsePageResult.Error)
        assertEquals(0, server.requestCount)
    }

    // ---- Rite of the Named Garland, G1 -- server playlists ----------------------

    /**
     * TA1 (what tested): [SubsonicLibrarySource.supportsPlaylists] returns `true`.
     * TA2 (user-observable): the "Server Playlists" folder appears in the root browse for
     *   this lane -- gated entirely on this capability gate.
     * TA3 (semantics): campaign doc §5 NG-I2 ("supportsPlaylists() is declared per lane,
     *   never inferred").
     */
    @Test
    fun `supportsPlaylists is true`() {
        assertTrue(source.supportsPlaylists())
    }

    /**
     * TA1 (what tested): `browseTracks("playlists")` dispatches to
     *   [SubsonicApiClient.getPlaylists] and emits one [NetworkContainer] per playlist with
     *   the `playlist:` id prefix.
     * TA2 (user-observable): tapping the "Server Playlists" folder shows every playlist the
     *   server holds, each tappable to drill in.
     * TA3 (semantics): campaign doc §4.3, NG-I2.
     */
    @Test
    fun `playlists containerId dispatches to getPlaylists and yields playlist containers`() = runTest {
        server.enqueue(
            MockResponse().setBody(
                """{"subsonic-response":{"status":"ok","version":"1.16.1","playlists":{"playlist":[
                    {"id":"pl1","name":"Favorites","songCount":3}
                ]}}}""",
            ),
        )

        val results = source.browseTracks(containerId = SubsonicLibrarySource.PLAYLISTS_CONTAINER_ID).toList()

        val page = results.filterIsInstance<BrowsePageResult.Page>().single()
        assertEquals(1, page.containers.size)
        assertEquals("playlist:pl1", page.containers[0].id)
        assertEquals("Favorites", page.containers[0].title)
        assertEquals(3, page.containers[0].childCount)
        assertTrue(results.any { it is BrowsePageResult.Completed })
    }

    /**
     * TA1 (what tested): `browseTracks("playlist:<id>")` dispatches to
     *   [SubsonicApiClient.getPlaylist] and emits the playlist's entries as tracks, in
     *   server entry order, mapped through the same download-URL mapper album tracks use.
     * TA2 (user-observable): opening a specific server playlist plays its tracks in the
     *   order the server holds them.
     * TA3 (semantics): campaign doc §4.4, NG-I6, NG-I8.
     */
    @Test
    fun `playlist prefix containerId dispatches to getPlaylist and yields tracks in server order`() = runTest {
        server.enqueue(
            MockResponse().setBody(
                """{"subsonic-response":{"status":"ok","version":"1.16.1","playlist":{
                    "id":"pl1","name":"Favorites","songCount":2,
                    "entry":[
                        {"id":"s2","title":"Second","suffix":"flac"},
                        {"id":"s1","title":"First","suffix":"flac"}
                    ]
                }}}""",
            ),
        )

        val results = source.browseTracks(containerId = "${SubsonicLibrarySource.PLAYLIST_PREFIX}pl1").toList()

        val page = results.filterIsInstance<BrowsePageResult.Page>().single()
        assertEquals(2, page.tracks.size)
        assertEquals("s2", page.tracks[0].id)
        assertEquals("s1", page.tracks[1].id)
    }

    /**
     * TA1 (what tested): [SubsonicLibrarySource.clientSortCapabilities] returns only
     *   [BrowseSort.TITLE] for [SubsonicLibrarySource.PLAYLISTS_CONTAINER_ID] and
     *   [emptySet] for a [SubsonicLibrarySource.PLAYLIST_PREFIX] container -- WITHHELD
     *   (Regent fork F-G1, counsel WITHHOLD, built 2026-09-11 for the Regent's named
     *   confirmation): a playlist's authored order IS its meaning, a client re-sort
     *   would erase it.
     * TA2 (user-observable): the sort chip offers only "Title" inside the playlists index,
     *   and hides entirely once inside one playlist's own tracks (empty set, the chip
     *   hides because both tiers are empty (`NetworkBrowseSort.shouldShowSortChip` union
     *   rule)).
     * TA3 (semantics): campaign doc §4.3/§4.4, per §9 counsel F-G1 WITHHOLD and §11
     *   (§4.4 amended to WITHHOLD 2026-09-11).
     */
    @Test
    fun `clientSortCapabilities is Title-only for the playlists index and withheld inside one playlist`() {
        assertEquals(setOf(BrowseSort.TITLE), source.clientSortCapabilities(SubsonicLibrarySource.PLAYLISTS_CONTAINER_ID))
        assertEquals(emptySet<BrowseSort>(), source.clientSortCapabilities("${SubsonicLibrarySource.PLAYLIST_PREFIX}pl1"))
    }

    /**
     * TA1 (what tested): Logis P2 cure — composes the REAL
     *   [SubsonicLibrarySource.clientSortCapabilities] override for one playlist's own
     *   track listing with [com.voxmachinaaudio.player.ui.screens.gatedClientSortKeys]
     *   and [com.voxmachinaaudio.player.ui.screens.shouldShowSortChip] (the actual
     *   screen-side completeness gate and chip-visibility union, Rite of the Ordered
     *   Hand, Gate 2) rather than re-asserting `clientSortCapabilities` alone: even with
     *   a fully-accumulated, non-partial browse state, the gate must still land on
     *   [emptySet], and the chip must still hide, because [BrowseSort.PLAYLIST_PREFIX]'s
     *   WITHHOLD arm returns [emptySet] regardless of what the gate would otherwise pass
     *   through.
     * TA2 (user-observable): the sort chip stays hidden inside one Subsonic server
     *   playlist's own tracks even once the listing has fully loaded — the WITHHOLD
     *   survives composition with the real completeness gate, not just in isolation.
     * TA3 (semantics): campaign doc §4.4, per §9 counsel F-G1 WITHHOLD and §11
     *   (§4.4 amended to WITHHOLD 2026-09-11); Rite of the Ordered
     *   Hand §6 G2 (`gatedClientSortKeys`/`shouldShowSortChip`); INV-OH-2 (unrelated to
     *   this WITHHOLD — the chip hides here because both tiers are empty by the F-G1
     *   arm itself, not because the browse state is partial).
     */
    @Test
    fun `gatedClientSortKeys and shouldShowSortChip stay empty and hidden inside one playlist even when complete`() {
        val playlistContainerId = "${SubsonicLibrarySource.PLAYLIST_PREFIX}pl1"
        val gated = com.voxmachinaaudio.player.ui.screens.gatedClientSortKeys(
            isComplete = true,
            hasPartialResults = false,
            candidate = source.clientSortCapabilities(playlistContainerId),
            tracks = emptyList(),
            containers = emptyList(),
        )
        assertEquals(emptySet<BrowseSort>(), gated)
        assertFalse(
            com.voxmachinaaudio.player.ui.screens.shouldShowSortChip(
                source.sortCapabilities(playlistContainerId),
                gated,
            ),
        )
    }

    /**
     * TA1 (what tested): [SubsonicLibrarySource.isPlaylistsContainer] reads `true` only for
     *   the exact [SubsonicLibrarySource.PLAYLISTS_CONTAINER_ID] literal, `false` for a
     *   [SubsonicLibrarySource.PLAYLIST_PREFIX] container, the root, and a search container.
     * TA2 (user-observable): the "this server holds no playlists" empty-state copy renders
     *   only inside the playlists INDEX itself, never inside one playlist's own (possibly
     *   empty) track listing, the root album sweep, or a zero-hit search.
     * TA3 (semantics): Named Garland G1 cure wave (Ergonomicus P1); [LibrarySource.isPlaylistsContainer].
     */
    @Test
    fun `isPlaylistsContainer is true only for the playlists index, never a single playlist, root, or search`() {
        assertTrue(source.isPlaylistsContainer(SubsonicLibrarySource.PLAYLISTS_CONTAINER_ID))
        assertFalse(source.isPlaylistsContainer("${SubsonicLibrarySource.PLAYLIST_PREFIX}pl1"))
        assertFalse(source.isPlaylistsContainer(SubsonicLibrarySource.ROOT_CONTAINER_ID))
        assertFalse(source.isPlaylistsContainer("${SubsonicLibrarySource.SEARCH_PREFIX}query"))
    }

    // ---- helpers --------------------------------------------------------------

    private fun albumListResponse(albums: List<Pair<String, String>>): MockResponse {
        val albumJson = albums.joinToString(",") { (id, name) ->
            """{"id":"$id","name":"$name","songCount":0,"duration":0}"""
        }
        return MockResponse().setBody(
            """{"subsonic-response":{"status":"ok","version":"1.16.1","albumList2":{"album":[$albumJson]}}}""",
        )
    }
}
