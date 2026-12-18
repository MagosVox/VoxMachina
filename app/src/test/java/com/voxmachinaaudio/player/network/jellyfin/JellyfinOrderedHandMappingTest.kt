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
import com.voxmachinaaudio.player.network.library.BrowsePageResult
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
 * Unit tests for the Rite of the Ordered Hand G1 wire-enrichment on the
 * Jellyfin lane (`memory/proposed/campaign_rite_of_the_ordered_hand.md` §4) —
 * [JellyfinApiClient]'s new `Fields=...,DateCreated` request param + `DateCreated`
 * parsing, and [JellyfinLibrarySource]'s distinct threading of `albumArtist`/
 * `dateAddedEpochMs` onto [com.voxmachinaaudio.player.network.library.NetworkTrack].
 * Idiom shared with [JellyfinApiClientBrowseTest]/[JellyfinLibrarySourceTest].
 */
@OptIn(ExperimentalCoroutinesApi::class)
class JellyfinOrderedHandMappingTest {

    private lateinit var server: MockWebServer
    private lateinit var apiClient: JellyfinApiClient
    private lateinit var source: JellyfinLibrarySource
    private val serverId = "server-under-test"
    private val identity = JellyfinDeviceIdentity(deviceModel = "Pixel", deviceId = "device-1", versionName = "1.0")

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        val hostAuthority = server.url("/").toString().removeSuffix("/")
        apiClient = JellyfinApiClient(hostAuthority, OkHttpClient())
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

    private fun audioJson(
        id: String,
        name: String,
        albumArtist: String? = "Mechanicum",
        dateCreated: String? = "2021-06-01T12:00:00.0000000Z",
    ): String {
        val albumArtistField = albumArtist?.let { ""","AlbumArtist": "$it"""" } ?: ""
        val dateCreatedField = dateCreated?.let { ""","DateCreated": "$it"""" } ?: ""
        return """
        {"Id": "$id", "Name": "$name", "Type": "Audio", "Album": "An Album", "Artists": ["Guest Cantor"]$albumArtistField$dateCreatedField,
         "RunTimeTicks": 30000000,
         "MediaSources": [{"Container": "flac", "MediaStreams": []}]}
        """.trimIndent()
    }

    // ---- JellyfinApiClient — Fields= param + DateCreated parsing -------------

    @Test
    fun `getTracksByAlbum requests Fields DateCreated alongside MediaSources and ProviderIds`() = runTest {
        server.enqueue(itemsResponse(audioJson("t1", "Binary Psalm"), total = 1))

        apiClient.getTracksByAlbum(headers(), albumId = "al1")

        val recorded = server.takeRequest()
        assertTrue(recorded.path!!.contains("Fields=MediaSources%2CProviderIds%2CDateCreated"))
    }

    @Test
    fun `search requests Fields DateCreated alongside MediaSources and ProviderIds`() = runTest {
        server.enqueue(itemsResponse(audioJson("t1", "Binary Psalm"), total = 1))

        apiClient.searchItems(headers(), "psalm", "Audio", 0, JellyfinApiClient.MAX_ITEMS_PAGE_SIZE)

        val recorded = server.takeRequest()
        assertTrue(recorded.path!!.contains("Fields=MediaSources%2CProviderIds%2CDateCreated"))
    }

    @Test
    fun `getTracksByAlbum parses DateCreated onto JellyfinItem`() = runTest {
        server.enqueue(itemsResponse(audioJson("t1", "Binary Psalm", dateCreated = "2021-06-01T12:00:00.0000000Z"), total = 1))

        val page = apiClient.getTracksByAlbum(headers(), albumId = "al1")

        assertEquals("2021-06-01T12:00:00.0000000Z", page.items.single().dateCreated)
    }

    @Test
    fun `getTracksByAlbum leaves dateCreated null when the response omits it`() = runTest {
        server.enqueue(itemsResponse(audioJson("t1", "Binary Psalm", dateCreated = null), total = 1))

        val page = apiClient.getTracksByAlbum(headers(), albumId = "al1")

        assertNull(page.items.single().dateCreated)
    }

    // ---- JellyfinLibrarySource threading onto NetworkTrack --------------------

    @Test
    fun `browseAlbumTracks threads albumArtist distinctly and dateAddedEpochMs onto NetworkTrack`() = runTest {
        server.enqueue(
            itemsResponse(
                audioJson("t1", "Binary Psalm", albumArtist = "Mechanicum", dateCreated = "2021-06-01T12:00:00.0000000Z"),
                total = 1,
            ),
        )

        val track = source.browseTracks(containerId = "${JellyfinLibrarySource.ALBUM_PREFIX}al1").toList()
            .filterIsInstance<BrowsePageResult.Page>().single().tracks.single()

        // The pre-existing artist-fallback shape stays intact -- Artists[0]
        // ("Guest Cantor") wins over AlbumArtist for `artist`, while
        // `albumArtist` now exposes the AlbumArtist value distinctly.
        assertEquals("Guest Cantor", track.artist)
        assertEquals("Mechanicum", track.albumArtist)
        assertEquals(1622548800000L, track.dateAddedEpochMs)
    }

    @Test
    fun `browseAlbumTracks maps a parse-failed dateCreated string to null, never a fabricated value`() = runTest {
        server.enqueue(itemsResponse(audioJson("t1", "Binary Psalm", dateCreated = "not-a-timestamp"), total = 1))

        val track = source.browseTracks(containerId = "${JellyfinLibrarySource.ALBUM_PREFIX}al1").toList()
            .filterIsInstance<BrowsePageResult.Page>().single().tracks.single()

        assertNull(track.dateAddedEpochMs)
    }

    @Test
    fun `browseAlbumTracks leaves both fields null when the catalog carries neither`() = runTest {
        server.enqueue(itemsResponse(audioJson("t1", "Binary Psalm", albumArtist = null, dateCreated = null), total = 1))

        val track = source.browseTracks(containerId = "${JellyfinLibrarySource.ALBUM_PREFIX}al1").toList()
            .filterIsInstance<BrowsePageResult.Page>().single().tracks.single()

        assertNull(track.albumArtist)
        assertNull(track.dateAddedEpochMs)
    }

    private fun headers(): Map<String, String> = mapOf("Authorization" to JellyfinAuthHeader.build(identity, token = "tok-1"))

    // ---- Cure 4: album-container enrichment (getAlbums for an artist -> NetworkContainer) ----

    private fun albumJson(id: String, name: String, albumArtist: String?, dateCreated: String?): String {
        val albumArtistField = albumArtist?.let { ""","AlbumArtist": "$it"""" } ?: ""
        val dateCreatedField = dateCreated?.let { ""","DateCreated": "$it"""" } ?: ""
        return """{"Id": "$id", "Name": "$name", "Type": "MusicAlbum"$albumArtistField$dateCreatedField, "ChildCount": 9}"""
    }

    @Test
    fun `getAlbums for an artist requests Fields DateCreated only, never the non-existent AlbumArtist ItemFields token`() = runTest {
        server.enqueue(itemsResponse(albumJson("al1", "Litanies", "Mechanicum", "2021-06-01T12:00:00.0000000Z"), total = 1))

        apiClient.getAlbums(headers(), artistId = "artist-1")

        val recorded = server.takeRequest()
        assertTrue(recorded.path!!.contains("Fields=DateCreated"))
        // Micro-cure A (Noosphericus [P1]): AlbumArtist is not a member of
        // Jellyfin's ItemFields enum -- requesting it risks the server
        // rejecting the whole Fields= value, silently dropping DateCreated
        // too. (The request legitimately carries "AlbumArtistIds=artist-1"
        // as its scoping param -- a substring match on "AlbumArtist" alone
        // would false-positive against that; assert the exact Fields= value
        // instead.)
        assertFalse(recorded.path!!.contains("Fields=AlbumArtist"))
    }

    @Test
    fun `browseArtistAlbums threads AlbumArtist and DateCreated onto NetworkContainer`() = runTest {
        server.enqueue(itemsResponse(albumJson("al1", "Litanies", "Mechanicum", "2021-06-01T12:00:00.0000000Z"), total = 1))

        val container = source.browseTracks(containerId = "${JellyfinLibrarySource.ARTIST_PREFIX}artist-1").toList()
            .filterIsInstance<BrowsePageResult.Page>().single().containers.single()

        assertEquals("Mechanicum", container.albumArtist)
        assertEquals(1622548800000L, container.dateAddedEpochMs)
    }

    @Test
    fun `browseArtistAlbums leaves NetworkContainer fields null when the row carries neither, never fabricated`() = runTest {
        server.enqueue(itemsResponse(albumJson("al1", "Litanies", albumArtist = null, dateCreated = null), total = 1))

        val container = source.browseTracks(containerId = "${JellyfinLibrarySource.ARTIST_PREFIX}artist-1").toList()
            .filterIsInstance<BrowsePageResult.Page>().single().containers.single()

        assertNull(container.albumArtist)
        assertNull(container.dateAddedEpochMs)
    }
}
