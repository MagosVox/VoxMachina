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
import com.voxmachinaaudio.player.network.library.BrowsePageResult
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Unit tests for the Rite of the Ordered Hand G1 wire-enrichment on the Plex
 * lane (`memory/proposed/campaign_rite_of_the_ordered_hand.md` §4/§4.1) —
 * [PlexApiClient.parseTrack]'s F1 truthful re-split (`artist = originalTitle
 * ?: grandparentTitle`, `albumArtist = grandparentTitle`) and `addedAt`
 * parsing, plus [PlexLibrarySource]'s threading of `albumArtist`/
 * `dateAddedEpochMs` onto [com.voxmachinaaudio.player.network.library.NetworkTrack].
 * Idiom shared with [PlexLibrarySourceTest].
 */
class PlexOrderedHandMappingTest {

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

    // ---- F1 truthful re-split -------------------------------------------------

    @Test
    fun `compilation track (originalTitle present) -- artist is the true performer, albumArtist is the album credit`() = runBlocking {
        server.enqueue(
            MockResponse().setBody(
                """{"MediaContainer":{"Metadata":[
                    {"type":"track","ratingKey":"100","title":"Song","grandparentTitle":"Various Artists",
                     "originalTitle":"The Real Performer","parentTitle":"Compilation Album","index":1,"duration":180000,
                     "Media":[{"Part":[{"key":"/library/parts/9/file.flac","container":"flac"}]}]}
                ]}}""",
            ),
        )
        val track = source().browseTracks("${PlexLibrarySource.ALBUM_PREFIX}album-1").toList()
            .filterIsInstance<BrowsePageResult.Page>().single().tracks.single()

        assertEquals("The Real Performer", track.artist)
        assertEquals("Various Artists", track.albumArtist)
    }

    @Test
    fun `normal track (originalTitle absent) -- artist stays grandparentTitle, byte-identical to pre-rite behavior`() = runBlocking {
        server.enqueue(
            MockResponse().setBody(
                """{"MediaContainer":{"Metadata":[
                    {"type":"track","ratingKey":"100","title":"Song","grandparentTitle":"Mechanicum",
                     "parentTitle":"Litanies","index":1,"duration":180000,
                     "Media":[{"Part":[{"key":"/library/parts/9/file.flac","container":"flac"}]}]}
                ]}}""",
            ),
        )
        val track = source().browseTracks("${PlexLibrarySource.ALBUM_PREFIX}album-1").toList()
            .filterIsInstance<BrowsePageResult.Page>().single().tracks.single()

        assertEquals("Mechanicum", track.artist)
        assertEquals("Mechanicum", track.albumArtist)
    }

    // ---- addedAt → dateAddedEpochMs (epoch SECONDS × 1000) --------------------

    @Test
    fun `addedAt (epoch seconds) converts to dateAddedEpochMs (epoch milliseconds)`() = runBlocking {
        server.enqueue(
            MockResponse().setBody(
                """{"MediaContainer":{"Metadata":[
                    {"type":"track","ratingKey":"100","title":"Song","grandparentTitle":"Mechanicum",
                     "parentTitle":"Litanies","index":1,"duration":180000,"addedAt":1622548800,
                     "Media":[{"Part":[{"key":"/library/parts/9/file.flac","container":"flac"}]}]}
                ]}}""",
            ),
        )
        val track = source().browseTracks("${PlexLibrarySource.ALBUM_PREFIX}album-1").toList()
            .filterIsInstance<BrowsePageResult.Page>().single().tracks.single()

        assertEquals(1622548800000L, track.dateAddedEpochMs)
    }

    @Test
    fun `absent addedAt leaves dateAddedEpochMs null, never a fabricated value`() = runBlocking {
        server.enqueue(
            MockResponse().setBody(
                """{"MediaContainer":{"Metadata":[
                    {"type":"track","ratingKey":"100","title":"Song","grandparentTitle":"Mechanicum",
                     "parentTitle":"Litanies","index":1,"duration":180000,
                     "Media":[{"Part":[{"key":"/library/parts/9/file.flac","container":"flac"}]}]}
                ]}}""",
            ),
        )
        val track = source().browseTracks("${PlexLibrarySource.ALBUM_PREFIX}album-1").toList()
            .filterIsInstance<BrowsePageResult.Page>().single().tracks.single()

        assertNull(track.dateAddedEpochMs)
    }

    @Test
    fun `addedAt present as a non-numeric value leaves dateAddedEpochMs null, never a fabricated epoch-0 (Cure 3 P2)`() = runBlocking {
        server.enqueue(
            MockResponse().setBody(
                """{"MediaContainer":{"Metadata":[
                    {"type":"track","ratingKey":"100","title":"Song","grandparentTitle":"Mechanicum",
                     "parentTitle":"Litanies","index":1,"duration":180000,"addedAt":"not-a-number",
                     "Media":[{"Part":[{"key":"/library/parts/9/file.flac","container":"flac"}]}]}
                ]}}""",
            ),
        )
        val track = source().browseTracks("${PlexLibrarySource.ALBUM_PREFIX}album-1").toList()
            .filterIsInstance<BrowsePageResult.Page>().single().tracks.single()

        assertNull(track.dateAddedEpochMs)
    }

    // ---- Cure 4: album-container enrichment (browseArtistAlbums -> NetworkContainer) ----

    @Test
    fun `browseArtistAlbums threads parentTitle and addedAt onto NetworkContainer as albumArtist and dateAddedEpochMs`() = runBlocking {
        server.enqueue(
            MockResponse().setBody(
                """{"MediaContainer":{"Metadata":[
                    {"type":"album","ratingKey":"al1","title":"Litanies","parentTitle":"Mechanicum",
                     "addedAt":1622548800,"childCount":9}
                ]}}""",
            ),
        )
        val container = source().browseTracks("${PlexLibrarySource.ARTIST_PREFIX}artist-1").toList()
            .filterIsInstance<BrowsePageResult.Page>().first().containers.single()

        assertEquals("Mechanicum", container.albumArtist)
        assertEquals(1622548800000L, container.dateAddedEpochMs)
    }

    @Test
    fun `browseArtistAlbums leaves NetworkContainer fields null when the row carries neither, never fabricated`() = runBlocking {
        server.enqueue(
            MockResponse().setBody(
                """{"MediaContainer":{"Metadata":[
                    {"type":"album","ratingKey":"al1","title":"Litanies","childCount":9}
                ]}}""",
            ),
        )
        val container = source().browseTracks("${PlexLibrarySource.ARTIST_PREFIX}artist-1").toList()
            .filterIsInstance<BrowsePageResult.Page>().first().containers.single()

        assertNull(container.albumArtist)
        assertNull(container.dateAddedEpochMs)
    }

    // ---- Micro-cure B [P2 Scrutator]: shared pageDirectories/parseDirectory
    // also serves the ARTIST-INDEX row (browseArtistIndex), not only the
    // album row (browseArtistAlbums) exercised above. An artist row has no
    // `parentTitle` of its own (it IS the top of the hierarchy) -- this pins
    // that the shared function does not mis-populate an artist row's
    // albumArtist, while still honoring a genuinely-present addedAt. ----

    @Test
    fun `browseArtistIndex leaves NetworkContainer albumArtist honestly null for a top-level artist row`() = runBlocking {
        server.enqueue(
            MockResponse().setBody(
                """{"MediaContainer":{"Metadata":[
                    {"type":"artist","ratingKey":"artist-1","title":"Mechanicum","addedAt":1622548800}
                ]}}""",
            ),
        )
        val container = source().browseTracks("${PlexLibrarySource.ARTISTS_SECTION_PREFIX}section-1").toList()
            .filterIsInstance<BrowsePageResult.Page>().first().containers.single()

        // An artist row has no parentTitle of its own -- parseDirectory's
        // shared albumArtist = parentTitle read must stay honestly null
        // here, never fabricated from the artist's own title.
        assertNull(container.albumArtist)
        assertEquals(1622548800000L, container.dateAddedEpochMs)
    }

    // ---- Ordered Hand G2 Veritas cure (INV-OH-2, Noosphericus P1) --------
    // browseAlbumTracks' own honesty check: a single-shot `/children` fetch
    // that returns FEWER tracks than the envelope's own totalSize must not
    // claim Completed -- that would let a client re-sort silently reorder a
    // truncated set as though it were the whole album (a false order).

    @Test
    fun `browseAlbumTracks emits PartialWithError when totalSize exceeds the fetched track count`() = runBlocking {
        server.enqueue(
            MockResponse().setBody(
                """{"MediaContainer":{"totalSize":3,"Metadata":[
                    {"type":"track","ratingKey":"100","title":"Song One","grandparentTitle":"Mechanicum",
                     "parentTitle":"Litanies","index":1,"duration":180000,
                     "Media":[{"Part":[{"key":"/library/parts/9/file.flac","container":"flac"}]}]}
                ]}}""",
            ),
        )
        // the sweep asks for the rest; the server answers an empty page that still declares its total
        server.enqueue(MockResponse().setBody("""{"MediaContainer":{"totalSize":3,"Metadata":[]}}"""))
        val results = source().browseTracks("${PlexLibrarySource.ALBUM_PREFIX}album-1").toList()

        val terminal = results.last()
        assertTrue(
            "expected the terminal BrowsePageResult to be PartialWithError when the envelope's own " +
                "totalSize (3) exceeds the fetched track count (1) -- an unconditional Completed here " +
                "would falsely claim this truncated single-shot fetch is the whole album",
            terminal is BrowsePageResult.PartialWithError,
        )
        val partial = terminal as BrowsePageResult.PartialWithError
        assertEquals(1, partial.tracks.size)
    }

    @Test
    fun `browseAlbumTracks emits Completed when totalSize equals the fetched track count`() = runBlocking {
        server.enqueue(
            MockResponse().setBody(
                """{"MediaContainer":{"totalSize":1,"Metadata":[
                    {"type":"track","ratingKey":"100","title":"Song One","grandparentTitle":"Mechanicum",
                     "parentTitle":"Litanies","index":1,"duration":180000,
                     "Media":[{"Part":[{"key":"/library/parts/9/file.flac","container":"flac"}]}]}
                ]}}""",
            ),
        )
        // the sweep asks for the rest; the server answers an empty page that still declares its total
        server.enqueue(MockResponse().setBody("""{"MediaContainer":{"totalSize":3,"Metadata":[]}}"""))
        val results = source().browseTracks("${PlexLibrarySource.ALBUM_PREFIX}album-1").toList()

        val terminal = results.last()
        assertTrue(
            "expected the terminal BrowsePageResult to be Completed when the envelope's own totalSize " +
                "(1) matches the fetched track count (1) -- a genuinely complete single-shot fetch must " +
                "not be downgraded to PartialWithError",
            terminal is BrowsePageResult.Completed,
        )
    }
}
