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

import kotlinx.coroutines.ExperimentalCoroutinesApi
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
 * Unit tests for [JellyfinApiClient]'s Wave 2a `/Items` browse/search/stream
 * additions — Native Tongues G2 Gate B
 * (`memory/proposed/campaign_rite_of_the_second_tongue.md` §4, R-G2-5). Idiom
 * shared with [com.voxmachinaaudio.player.network.subsonic.SubsonicApiClientTest] —
 * real MockWebServer round trips so query-string assertions (the
 * `Recursive=true` pin, `Fields=MediaSources`) prove what actually landed on
 * the wire, not merely what a URL-building unit intended.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class JellyfinApiClientBrowseTest {

    private lateinit var server: MockWebServer
    private lateinit var client: JellyfinApiClient
    private val identity = JellyfinDeviceIdentity(deviceModel = "Pixel", deviceId = "device-1", versionName = "1.0")
    private val headers = mapOf("Authorization" to JellyfinAuthHeader.build(identity, token = "tok-1"))

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        client = JellyfinApiClient(server.url("/").toString().removeSuffix("/"), OkHttpClient())
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun itemsResponse(itemsJson: String, total: Int): MockResponse =
        MockResponse().setResponseCode(200).setBody(
            """{"Items": [$itemsJson], "TotalRecordCount": $total}""",
        )

    private fun artistJson(id: String, name: String): String =
        """{"Id": "$id", "Name": "$name", "Type": "MusicArtist"}"""

    private fun albumJson(id: String, name: String): String =
        """{"Id": "$id", "Name": "$name", "Type": "MusicAlbum"}"""

    private fun audioJson(
        id: String,
        name: String,
        container: String = "flac",
        bitDepth: Int = 24,
        sampleRate: Int = 96000,
        mediaSourceId: String? = null,
    ): String =
        """
        {"Id": "$id", "Name": "$name", "Type": "Audio", "Album": "An Album", "Artists": ["An Artist"],
         "RunTimeTicks": 30000000,
         "MediaSources": [{${mediaSourceId?.let { "\"Id\": \"$it\", " } ?: ""}"Container": "$container",
           "MediaStreams": [{"Type": "Audio", "Codec": "flac", "BitDepth": $bitDepth, "SampleRate": $sampleRate}]}]}
        """.trimIndent()

    // ---- getArtists -----------------------------------------------------------

    // The artist listings moved from `/Items?IncludeItemTypes=MusicArtist` to the artist endpoints, which
    // page with a true total and take a search term; the Album Artists view asks `/Artists/AlbumArtists`
    // and the Artists view asks `/Artists`.
    @Test
    fun `getArtists asks the album-artist endpoint by default and the all-artists endpoint on request, with the search term`() = runTest {
        server.enqueue(itemsResponse(artistJson("a1", "Palestrina"), total = 1))
        server.enqueue(itemsResponse(artistJson("a1", "Palestrina"), total = 1))
        server.enqueue(itemsResponse(artistJson("a1", "Palestrina"), total = 1))

        val page = client.getArtists(headers)
        val albumArtists = server.takeRequest()
        client.getArtists(headers, albumArtistsOnly = false)
        val everyone = server.takeRequest()
        client.getArtists(headers, searchTerm = "pale")
        val searched = server.takeRequest()

        assertEquals("/Artists/AlbumArtists", albumArtists.requestUrl!!.encodedPath)
        assertEquals("/Artists", everyone.requestUrl!!.encodedPath)
        assertEquals("pale", searched.requestUrl!!.queryParameter("searchTerm"))
        assertEquals(null, albumArtists.requestUrl!!.queryParameter("searchTerm"))
        assertEquals(headers["Authorization"], albumArtists.getHeader("Authorization"))
        assertEquals(1, page.items.size)
        assertEquals("a1", page.items[0].id)
        assertEquals("MusicArtist", page.items[0].type)
    }

    @Test
    fun `getArtists StartIndex and Limit carry the paging params, clamped`() = runTest {
        server.enqueue(itemsResponse(artistJson("a1", "Palestrina"), total = 1))

        client.getArtists(headers, startIndex = 40, limit = 999_999)

        val recorded = server.takeRequest()
        assertTrue(recorded.path!!.contains("StartIndex=40"))
        assertTrue(recorded.path!!.contains("Limit=${JellyfinApiClient.MAX_ITEMS_PAGE_SIZE}"))
    }

    // ---- getAlbums for an artist ------------------------------------------------------

    @Test
    fun `getAlbums for an artist scopes by AlbumArtistIds, not ArtistIds, with Recursive true`() = runTest {
        server.enqueue(itemsResponse(albumJson("al1", "Missa Papae Marcelli"), total = 1))

        val page = client.getAlbums(headers, artistId = "a1")

        val recorded = server.takeRequest()
        assertTrue(recorded.path!!.contains("IncludeItemTypes=MusicAlbum"))
        assertTrue(recorded.path!!.contains("AlbumArtistIds=a1"))
        // Gate B cure — the plain (non-Album-prefixed) query param must NOT
        // be present; an artist page is scoped by the album-credited artist,
        // never a per-track guest-performer union.
        assertFalse(recorded.path!!.contains("&ArtistIds=") || recorded.path!!.contains("?ArtistIds="))
        assertTrue(recorded.path!!.contains("Recursive=true"))
        assertEquals("al1", page.items[0].id)
    }

    // ---- getTracksByAlbum -------------------------------------------------------

    @Test
    fun `getTracksByAlbum scopes by ParentId and requests Fields MediaSources`() = runTest {
        server.enqueue(itemsResponse(audioJson("t1", "Kyrie"), total = 1))

        val page = client.getTracksByAlbum(headers, albumId = "al1")

        val recorded = server.takeRequest()
        assertTrue(recorded.path!!.contains("IncludeItemTypes=Audio"))
        assertTrue(recorded.path!!.contains("ParentId=al1"))
        assertTrue(recorded.path!!.contains("Fields=MediaSources"))
        val item = page.items.single()
        assertEquals("t1", item.id)
        assertEquals("flac", item.primaryMediaSource?.container)
        assertEquals(24, item.primaryMediaSource?.primaryAudioStream?.bitDepth)
        assertEquals(96000, item.primaryMediaSource?.primaryAudioStream?.sampleRate)
        assertEquals(3000L, item.runTimeTicks?.div(10_000L)) // 30_000_000 ticks -> 3000ms
    }

    @Test
    fun `getTracksByAlbum pins SortBy ParentIndexNumber,IndexNumber and SortOrder Ascending (Gate B cure)`() = runTest {
        server.enqueue(itemsResponse(audioJson("t1", "Kyrie"), total = 1))

        client.getTracksByAlbum(headers, albumId = "al1")

        val recorded = server.takeRequest()
        assertTrue(recorded.path!!.contains("SortBy=ParentIndexNumber%2CIndexNumber"))
        assertTrue(recorded.path!!.contains("SortOrder=Ascending"))
    }

    @Test
    fun `getTracksByAlbum parses each item's MediaSources Id`() = runTest {
        server.enqueue(itemsResponse(audioJson("t1", "Kyrie", mediaSourceId = "ms-1"), total = 1))

        val page = client.getTracksByAlbum(headers, albumId = "al1")

        assertEquals("ms-1", page.items.single().primaryMediaSource?.id)
    }

    @Test
    fun `search carries no SortBy or SortOrder — server relevance ranking is preserved`() = runTest {
        server.enqueue(itemsResponse(audioJson("t1", "Agnus Dei"), total = 1))

        client.searchItems(headers, "agnus", "Audio", 0, JellyfinApiClient.MAX_ITEMS_PAGE_SIZE)

        val recorded = server.takeRequest()
        assertFalse(recorded.path!!.contains("SortBy="))
        assertFalse(recorded.path!!.contains("SortOrder="))
    }

    // ---- search (R-G2-5, jellyfin#11276) ------------------------------------------

    @Test
    fun `search sends searchTerm with Recursive true and IncludeItemTypes Audio`() = runTest {
        server.enqueue(itemsResponse(audioJson("t1", "Agnus Dei"), total = 1))

        val page = client.searchItems(headers, "agnus", "Audio", 0, JellyfinApiClient.MAX_ITEMS_PAGE_SIZE)

        val recorded = server.takeRequest()
        assertTrue(recorded.path!!.contains("searchTerm=agnus"))
        assertTrue(recorded.path!!.contains("Recursive=true"))
        assertTrue(recorded.path!!.contains("IncludeItemTypes=Audio"))
        assertTrue(recorded.path!!.contains("Fields=MediaSources"))
        assertEquals(1, page.items.size)
    }

    @Test
    fun `search sends the Limit it is given, above the page ceiling too, and the album form asks no images or user data`() = runTest {
        server.enqueue(itemsResponse(audioJson("t1", "Agnus Dei"), total = 1))
        server.enqueue(itemsResponse(albumJson("al1", "Agnus"), total = 1))

        client.searchItems(headers, "agnus", "Audio", 6000, 2000)
        client.searchItems(headers, "agnus", "MusicAlbum", 0, 2000)

        val audio = server.takeRequest().requestUrl!!
        assertEquals("2000", audio.queryParameter("Limit"))
        assertEquals("6000", audio.queryParameter("StartIndex"))
        val album = server.takeRequest().requestUrl!!
        assertEquals("2000", album.queryParameter("Limit"))
        assertEquals("false", album.queryParameter("EnableImages"))
        assertEquals("false", album.queryParameter("EnableUserData"))
        assertEquals("DateCreated", album.queryParameter("Fields"))
    }

    @Test
    fun `searchTotal is one lean request at three limits in, and reads only the total`() = runTest {
        server.enqueue(MockResponse().setBody("""{"Items":[],"TotalRecordCount":6000}"""))
        server.enqueue(MockResponse().setBody("""{"Items":[]}"""))

        val total = client.searchTotal(headers, "agnus", "Audio", 2000)
        val none = client.searchTotal(headers, "agnus", "Audio", 2000)

        assertEquals(6000, total)
        assertEquals("no declared total reads as unknown", null, none)
        val url = server.takeRequest().requestUrl!!
        assertEquals("agnus", url.queryParameter("searchTerm"))
        assertEquals("Audio", url.queryParameter("IncludeItemTypes"))
        assertEquals("true", url.queryParameter("Recursive"))
        assertEquals("6000", url.queryParameter("StartIndex"))
        assertEquals("2000", url.queryParameter("Limit"))
        assertEquals("", url.queryParameter("Fields").orEmpty())
        assertEquals("false", url.queryParameter("EnableImages"))
        assertEquals("false", url.queryParameter("EnableUserData"))
        assertEquals("never combined with Ids", null, url.queryParameter("Ids"))
    }

    // ---- buildStreamUrl / buildImageUrl (credential-free — NT-I2) -------------

    @Test
    fun `buildStreamUrl is credential-free and carries static true`() {
        val url = client.buildStreamUrl("t1")
        assertTrue(url.contains("/Audio/t1/stream"))
        assertTrue(url.contains("static=true"))
        assertFalse(url.contains("Token"))
        assertFalse(url.contains("Authorization"))
        assertFalse(url.contains("token-1"))
    }

    @Test
    fun `buildStreamUrl with a mediaSourceId pins MediaSourceId onto the request`() {
        val url = client.buildStreamUrl("t1", mediaSourceId = "ms-1")
        assertTrue(url.contains("static=true"))
        assertTrue(url.contains("MediaSourceId=ms-1"))
    }

    @Test
    fun `buildStreamUrl with a null mediaSourceId degrades to today's behaviour byte-identically`() {
        val url = client.buildStreamUrl("t1", mediaSourceId = null)
        assertFalse(url.contains("MediaSourceId"))
    }

    @Test
    fun `buildImageUrl is credential-free`() {
        val url = client.buildImageUrl("t1")
        assertTrue(url.contains("/Items/t1/Images/Primary"))
        assertFalse(url.contains("Token"))
    }

    // ---- lenient parsing / clamp -------------------------------------------------

    @Test
    fun `items missing TotalRecordCount parse totalRecordCount as null`() = runTest {
        server.enqueue(
            MockResponse().setResponseCode(200).setBody("""{"Items": [${artistJson("a1", "X")}]}"""),
        )

        val page = client.getArtists(headers)

        assertNull(page.totalRecordCount)
    }

    @Test
    fun `an item missing every optional field still parses, honestly empty-shaped`() = runTest {
        server.enqueue(
            itemsResponse("""{"Id": "bare1"}""", total = 1),
        )

        val page = client.getArtists(headers)

        val item = page.items.single()
        assertEquals("bare1", item.id)
        assertNull(item.name)
        assertNull(item.type)
        assertTrue(item.artists.isEmpty())
        assertTrue(item.mediaSources.isEmpty())
        assertFalse(item.hasImageTag)
    }

    @Test
    fun `clampItemsPageSize clamps to the ceiling`() {
        assertEquals(JellyfinApiClient.MAX_ITEMS_PAGE_SIZE, JellyfinApiClient.clampItemsPageSize(999_999))
        assertEquals(1, JellyfinApiClient.clampItemsPageSize(0))
        assertEquals(50, JellyfinApiClient.clampItemsPageSize(50))
    }

    // ---- getPlaylists / getPlaylistItems -- Rite of the Named Garland, G1 -------

    private fun playlistJson(id: String, name: String): String =
        """{"Id": "$id", "Name": "$name", "Type": "Playlist"}"""

    /**
     * TA1 (what tested): [JellyfinApiClient.getPlaylists]'s recorded request query string
     *   carries `IncludeItemTypes=Playlist`, `Recursive=true`, and the literal
     *   `Fields=MediaSources,ProviderIds,DateCreated`.
     * TA2 (user-observable): without `Recursive=true`, Jellyfin silently answers an
     *   unfiltered, non-matching item set (jellyfin#11276) -- a listener would see the wrong
     *   rows (or none) in the "Server Playlists" folder with no error surfaced at all.
     * TA3 (semantics): campaign doc §3 wire truth table (Jellyfin row) and NG-I5 ("Jellyfin
     *   playlist LISTING calls carry Recursive=true AND the Fields= set").
     */
    @Test
    fun `getPlaylists sends IncludeItemTypes Playlist, Recursive true, and the Fields literal`() = runTest {
        server.enqueue(itemsResponse(playlistJson("pl1", "Favorites"), total = 1))

        val page = client.getPlaylists(headers)

        assertEquals(1, page.items.size)
        assertEquals("Favorites", page.items[0].name)
        val recorded = server.takeRequest()
        assertTrue(recorded.path!!.contains("IncludeItemTypes=Playlist"))
        assertTrue(recorded.path!!.contains("Recursive=true"))
        assertTrue(recorded.path!!.contains("Fields=MediaSources%2CProviderIds%2CDateCreated") || recorded.path!!.contains("Fields=MediaSources,ProviderIds,DateCreated"))
    }

    /**
     * TA1 (what tested): [JellyfinApiClient.getPlaylistItems] issues its request against
     *   the `/Playlists/{id}/Items` path template (not `/Items`) and carries the same
     *   `Fields=MediaSources,ProviderIds,DateCreated` literal.
     * TA2 (user-observable): opening a playlist folder shows its tracks with full
     *   SOURCE-FILE catalog truth (bit depth/sample rate/MBID) populated, the same as an
     *   album's own tracks -- a missing `Fields=` request would silently degrade those
     *   fields to null for playlist-sourced tracks only.
     * TA3 (semantics): campaign doc §3 wire truth table, NG-I5, NG-I8 (same mapper as
     *   album tracks).
     *
     * TA1 (what tested, cure wave 2 addendum -- Scrutator P2, mutation h): the recorded
     *   request path does NOT contain `Recursive` -- [JellyfinApiClient.getPlaylistItems]'s
     *   own KDoc states `Recursive` is deliberately never set here (the endpoint is already
     *   scoped to one playlist's own membership list, no library-wide recursion ambiguity to
     *   resolve), but nothing previously pinned the absence.
     * TA2 (user-observable, addendum): an accidental `Recursive=true` here would not break
     *   this already-scoped endpoint today, but silently normalizes the call site toward the
     *   listing endpoints' discipline where it does not belong -- a negative pin catches the
     *   drift at the source.
     * TA3 (semantics, addendum): Named Garland G1 cure wave 2 -- Scrutator P2 (mutation h
     *   uncaught).
     */
    @Test
    fun `getPlaylistItems requests the Playlists items path and carries the Fields literal`() = runTest {
        server.enqueue(itemsResponse(audioJson("t1", "Binary Psalm"), total = 1))

        val page = client.getPlaylistItems(headers, "pl1")

        assertEquals(1, page.items.size)
        assertEquals("Binary Psalm", page.items[0].name)
        val recorded = server.takeRequest()
        assertTrue(recorded.path!!.startsWith("/Playlists/pl1/Items"))
        assertTrue(recorded.path!!.contains("Fields=MediaSources%2CProviderIds%2CDateCreated") || recorded.path!!.contains("Fields=MediaSources,ProviderIds,DateCreated"))
        assertFalse(recorded.path!!.contains("Recursive"))
    }

    /**
     * TA1 (what tested): [JellyfinApiClient.getPlaylistItems] filters out a `Type=Video`
     *   row from a mixed-type playlist page BEFORE returning it -- a 3-row page holding
     *   two `Audio` rows and one `Video` row yields exactly 2 items, no thrown exception --
     *   AND [JellyfinItemsPage.rawItemCount] on the returned page still reads 3, the
     *   pre-filter row count (Named Garland G1 cure wave 2 -- Scrutator P1 cure).
     * TA2 (user-observable): a listener opening a server playlist that happens to also
     *   hold a non-audio item (e.g. a video) sees the playlist's audio tracks play normally
     *   instead of the whole folder refusing to load over one row this lane was never going
     *   to play anyway; AND [JellyfinLibrarySource]'s paging sweep does not mistake the
     *   thinned page for a short page and stop fetching one page early, which would have
     *   silently truncated the playlist.
     * TA3 (semantics): Named Garland G1 cure wave (Noosphericus P2) -- UNCONFIRMED from
     *   docs, device-bench §8: Jellyfin playlist mixed-type behaviour; cure wave 2 --
     *   Scrutator P1 (Senioris ruling: Charter §I.1 no silent failure).
     */
    @Test
    fun `getPlaylistItems drops a non-Audio row from a mixed-type playlist page without throwing`() = runTest {
        server.enqueue(
            itemsResponse(
                listOf(
                    audioJson("t1", "First"),
                    """{"Id": "v1", "Name": "A Video", "Type": "Video"}""",
                    audioJson("t2", "Second"),
                ).joinToString(","),
                total = 3,
            ),
        )

        val page = client.getPlaylistItems(headers, "pl1")

        assertEquals(2, page.items.size)
        assertTrue(page.items.all { it.type == "Audio" })
        assertEquals(setOf("t1", "t2"), page.items.map { it.id }.toSet())
        assertEquals(3, page.rawItemCount)
    }
}
