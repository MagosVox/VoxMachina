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
import com.voxmachinaaudio.player.network.library.BrowsePageResult
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

/**
 * Unit tests for the Rite of the Ordered Hand G1 wire-enrichment on the
 * Subsonic lane (`memory/proposed/campaign_rite_of_the_ordered_hand.md` §4/§6
 * G1) — [SubsonicApiClient]'s new `displayAlbumArtist`/`albumArtists[]`/
 * `created` parsing and [SubsonicLibrarySource]'s threading of
 * `albumArtist`/`dateAddedEpochMs` onto [com.voxmachinaaudio.player.network.library.NetworkTrack]/
 * [com.voxmachinaaudio.player.network.library.NetworkContainer]. Mirrors
 * [SubsonicLibrarySourceTest]'s own MockWebServer idiom.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SubsonicOrderedHandMappingTest {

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

    // ---- SubsonicApiClient parsing -------------------------------------------

    @Test
    fun `parseSong reads displayAlbumArtist when present`() = runTest {
        server.enqueue(
            MockResponse().setBody(
                """{"subsonic-response":{"status":"ok","version":"1.16.1","album":{
                    "id":"al1","name":"Litanies","songCount":1,
                    "song":[{"id":"s1","title":"Binary Psalm","artist":"Guest Cantor","displayAlbumArtist":"Mechanicum"}]
                }}}""",
            ),
        )
        val detail = apiClient.getAlbum(tokenSaltCredential(), "al1")
        assertEquals("Mechanicum", detail.songs.single().albumArtist)
    }

    @Test
    fun `parseSong falls back to first albumArtists entry when displayAlbumArtist is absent`() = runTest {
        server.enqueue(
            MockResponse().setBody(
                """{"subsonic-response":{"status":"ok","version":"1.16.1","album":{
                    "id":"al1","name":"Litanies","songCount":1,
                    "song":[{"id":"s1","title":"Binary Psalm","artist":"Guest Cantor",
                        "albumArtists":[{"id":"aa1","name":"Mechanicum"},{"id":"aa2","name":"Second Credit"}]}]
                }}}""",
            ),
        )
        val detail = apiClient.getAlbum(tokenSaltCredential(), "al1")
        assertEquals("Mechanicum", detail.songs.single().albumArtist)
    }

    @Test
    fun `parseSong leaves albumArtist null on a legacy server response`() = runTest {
        server.enqueue(
            MockResponse().setBody(
                """{"subsonic-response":{"status":"ok","version":"1.16.1","album":{
                    "id":"al1","name":"Litanies","songCount":1,
                    "song":[{"id":"s1","title":"Binary Psalm","artist":"Mechanicum"}]
                }}}""",
            ),
        )
        val detail = apiClient.getAlbum(tokenSaltCredential(), "al1")
        assertNull(
            "a legacy (non-OpenSubsonic) server has no album-artist axis distinct from artist -- must never be fabricated from it",
            detail.songs.single().albumArtist,
        )
    }

    @Test
    fun `parseAlbumRef reads created`() = runTest {
        server.enqueue(
            MockResponse().setBody(
                """{"subsonic-response":{"status":"ok","version":"1.16.1","albumList2":{"album":[
                    {"id":"al1","name":"Litanies","songCount":1,"duration":300,"created":"2021-06-01T12:00:00.000Z"}
                ]}}}""",
            ),
        )
        val albums = apiClient.getAlbumList2(tokenSaltCredential(), type = "newest")
        assertEquals("2021-06-01T12:00:00.000Z", albums.single().created)
    }

    // ---- SubsonicLibrarySource threading onto NetworkTrack -------------------

    @Test
    fun `browseAlbumTracks threads albumArtist and dateAddedEpochMs onto NetworkTrack`() = runTest {
        server.enqueue(
            MockResponse().setBody(
                """{"subsonic-response":{"status":"ok","version":"1.16.1","album":{
                    "id":"al1","name":"Litanies","songCount":1,
                    "song":[{
                        "id":"s1","title":"Binary Psalm","artist":"Guest Cantor",
                        "displayAlbumArtist":"Mechanicum","created":"2021-06-01T12:00:00.000Z"
                    }]
                }}}""",
            ),
        )

        val track = source.browseTracks(containerId = "${SubsonicLibrarySource.ALBUM_PREFIX}al1").toList()
            .filterIsInstance<BrowsePageResult.Page>().single().tracks.single()

        assertEquals("Mechanicum", track.albumArtist)
        assertEquals(1622548800000L, track.dateAddedEpochMs)
    }

    @Test
    fun `browseAlbumTracks maps a parse-failed created string to null dateAddedEpochMs, never a fabricated value`() = runTest {
        server.enqueue(
            MockResponse().setBody(
                """{"subsonic-response":{"status":"ok","version":"1.16.1","album":{
                    "id":"al1","name":"Litanies","songCount":1,
                    "song":[{"id":"s1","title":"Binary Psalm","created":"not-a-timestamp"}]
                }}}""",
            ),
        )

        val track = source.browseTracks(containerId = "${SubsonicLibrarySource.ALBUM_PREFIX}al1").toList()
            .filterIsInstance<BrowsePageResult.Page>().single().tracks.single()

        assertNull(track.dateAddedEpochMs)
    }

    @Test
    fun `browseAlbumTracks maps an out-of-range-but-syntactically-valid created string to null, never throws (Gate 1 P0 boundary)`() = runTest {
        // "+999999999-01-01T00:00:00Z" is well-formed ISO-8601 but overflows
        // Long on epoch-millisecond conversion (Instant.parse succeeds,
        // toEpochMilli() throws ArithmeticException) -- this drives that
        // failure mode THROUGH the real browse path (not just the
        // parseIso8601ToEpochMs helper directly) to pin that the browse
        // coroutine never crashes on untrusted server input.
        server.enqueue(
            MockResponse().setBody(
                """{"subsonic-response":{"status":"ok","version":"1.16.1","album":{
                    "id":"al1","name":"Litanies","songCount":1,
                    "song":[{"id":"s1","title":"Binary Psalm","created":"+999999999-01-01T00:00:00Z"}]
                }}}""",
            ),
        )

        val track = source.browseTracks(containerId = "${SubsonicLibrarySource.ALBUM_PREFIX}al1").toList()
            .filterIsInstance<BrowsePageResult.Page>().single().tracks.single()

        assertNull(track.dateAddedEpochMs)
    }

    @Test
    fun `browseAlbumTracks leaves both fields null when the catalog carries neither`() = runTest {
        server.enqueue(
            MockResponse().setBody(
                """{"subsonic-response":{"status":"ok","version":"1.16.1","album":{
                    "id":"al1","name":"Litanies","songCount":1,
                    "song":[{"id":"s1","title":"Binary Psalm","artist":"Mechanicum"}]
                }}}""",
            ),
        )

        val track = source.browseTracks(containerId = "${SubsonicLibrarySource.ALBUM_PREFIX}al1").toList()
            .filterIsInstance<BrowsePageResult.Page>().single().tracks.single()

        assertNull(track.albumArtist)
        assertNull(track.dateAddedEpochMs)
    }

    // ---- SubsonicLibrarySource threading onto NetworkContainer (root album sweep) ----

    @Test
    fun `root album sweep threads AlbumID3 artist and created onto NetworkContainer`() = runTest {
        server.enqueue(
            MockResponse().setBody(
                """{"subsonic-response":{"status":"ok","version":"1.16.1","albumList2":{"album":[
                    {"id":"al1","name":"Litanies","artist":"Mechanicum","songCount":9,"duration":2400,"created":"2021-06-01T12:00:00.000Z"}
                ]}}}""",
            ),
        )

        val containers = source.browseTracks(containerId = SubsonicLibrarySource.ROOT_CONTAINER_ID).toList()
            .filterIsInstance<BrowsePageResult.Page>().single().containers
        // Named Garland G1 cure wave (Logis P0) -- the root sweep now leads
        // with the synthetic "Server Playlists" folder (§4.2); the mapped
        // album is the SECOND container, not the sole one. Asserting the
        // first container's identity here also witnesses §4.2's own
        // "folder leads the root listing" claim, not merely tolerates it.
        assertEquals(2, containers.size)
        assertEquals(SubsonicLibrarySource.PLAYLISTS_CONTAINER_ID, containers[0].id)
        val container = containers[1]

        assertEquals("Mechanicum", container.albumArtist)
        assertEquals(1622548800000L, container.dateAddedEpochMs)
    }

    @Test
    fun `root album sweep leaves NetworkContainer fields null when the album row carries neither`() = runTest {
        server.enqueue(
            MockResponse().setBody(
                """{"subsonic-response":{"status":"ok","version":"1.16.1","albumList2":{"album":[
                    {"id":"al1","name":"Litanies","songCount":9,"duration":2400}
                ]}}}""",
            ),
        )

        val containers = source.browseTracks(containerId = SubsonicLibrarySource.ROOT_CONTAINER_ID).toList()
            .filterIsInstance<BrowsePageResult.Page>().single().containers
        // Named Garland G1 cure wave (Logis P0) -- see the sibling test's own
        // comment above; the folder leads, the mapped album is second.
        assertEquals(2, containers.size)
        assertEquals(SubsonicLibrarySource.PLAYLISTS_CONTAINER_ID, containers[0].id)
        val container = containers[1]

        assertNull(container.albumArtist)
        assertNull(container.dateAddedEpochMs)
    }

    private fun tokenSaltCredential() = SubsonicCredentialProvider(
        "archmagos", "secret", SubsonicAuthScheme.TokenSalt, "https://nas.local:4040",
    )
}
