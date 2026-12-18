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

import kotlinx.coroutines.runBlocking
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
 * Unit tests for [PlexApiClient] — MediaContainer envelope parsing, typed
 * errors, browse/search/timeline shapes, credential-free URL builders.
 * Native Tongues G4 Gate B, deliverable 1.
 */
class PlexApiClientTest {

    private lateinit var server: MockWebServer
    private lateinit var client: PlexApiClient
    private val headers = mapOf("X-Plex-Token" to "tok")

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        val hostAuthority = server.url("/").toString().removeSuffix("/")
        client = PlexApiClient(hostAuthority, OkHttpClient())
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun `getSections parses Directory rows`() = runBlocking {
        server.enqueue(
            MockResponse().setBody(
                """{"MediaContainer":{"Directory":[{"key":"1","title":"Music","type":"artist"},{"key":"2","title":"Movies","type":"movie"}]}}""",
            ),
        )
        val sections = client.getSections(headers)
        assertEquals(2, sections.size)
        assertEquals("Music", sections[0].title)
        assertEquals("artist", sections[0].type)
    }

    // ---- Metadata-shape PRIMARY parsing (W-B2, Noosphericus P0 cure) -------
    //
    // Modern PMS (v1.3+ prettified JSON) returns a uniform "Metadata" array
    // for both /library/sections/{id}/all and /library/metadata/{id}/children
    // -- fetchPage's own KDoc "Metadata-as-primary" paragraph. These fixtures
    // serve "Metadata" and OMIT "Directory"/"Track" entirely, so a test that
    // still passed would prove nothing about which shape actually got parsed.

    @Test
    fun `getChildren parses a track row from the Metadata array, routed by its own type field`() = runBlocking {
        server.enqueue(
            MockResponse().setBody(
                """{"MediaContainer":{"totalSize":1,"Metadata":[
                    {"type":"track","ratingKey":"100","title":"Song","grandparentTitle":"Artist","parentTitle":"Album",
                     "index":3,"duration":210000,"thumb":"/library/metadata/100/thumb/1",
                     "Media":[{"bitDepth":24,"samplingRate":96000,"Part":[{"id":"9","key":"/library/parts/9/file.flac","container":"flac"}]}],
                     "Guid":[{"id":"mbid://abc-123"}],"guid":"plex://track/xyz"}
                ]}}""",
            ),
        )
        val page = client.getChildren(headers, "artist-1")
        assertEquals(1, page.tracks.size)
        assertEquals(0, page.directories.size)
        val track = page.tracks[0]
        assertEquals("Song", track.title)
        assertEquals("Artist", track.artist)
        assertEquals("Album", track.album)
        assertEquals(3, track.index)
        assertEquals(210000L, track.durationMs)
        assertEquals("abc-123", track.mbidGuid)
        assertEquals("plex://track/xyz", track.locatorGuid)
        assertEquals("flac", track.media?.part?.container)
        assertEquals(24, track.media?.bitDepth)
        assertEquals(96000, track.media?.samplingRate)
        assertEquals("/library/parts/9/file.flac", track.media?.part?.key)
    }

    @Test
    fun `getChildren parses a non-track row from the Metadata array as a directory`() = runBlocking {
        server.enqueue(
            MockResponse().setBody(
                """{"MediaContainer":{"Metadata":[
                    {"type":"album","ratingKey":"50","title":"Album One","childCount":10}
                ]}}""",
            ),
        )
        val page = client.getChildren(headers, "artist-1")
        assertEquals(1, page.directories.size)
        assertEquals(0, page.tracks.size)
        assertEquals("Album One", page.directories[0].title)
        assertEquals(10, page.directories[0].childCount)
    }

    @Test
    fun `getChildren parses a mixed Metadata array, routing each row independently by its own type`() = runBlocking {
        server.enqueue(
            MockResponse().setBody(
                """{"MediaContainer":{"Metadata":[
                    {"type":"album","ratingKey":"50","title":"Album One","childCount":10},
                    {"type":"track","ratingKey":"100","title":"Song","index":1,
                     "Media":[{"Part":[{"id":"9","key":"/library/parts/9/file.flac","container":"flac"}]}]}
                ]}}""",
            ),
        )
        val page = client.getChildren(headers, "artist-1")
        assertEquals(1, page.directories.size)
        assertEquals(1, page.tracks.size)
        assertEquals("Album One", page.directories[0].title)
        assertEquals("Song", page.tracks[0].title)
    }

    // ---- legacy Directory/Track shape FALLBACK (W-B2, old-PMS tolerance) ---
    //
    // Metadata absent entirely -- exercises fetchPage's fallback branch, not
    // its primary one. Any accidental regression that made the primary
    // branch swallow a response with no Metadata key (rather than falling
    // through) would zero out both lists here.

    @Test
    fun `getChildren falls back to the legacy Track key when Metadata is absent`() = runBlocking {
        server.enqueue(
            MockResponse().setBody(
                """{"MediaContainer":{"totalSize":1,"Track":[
                    {"ratingKey":"100","title":"Song","grandparentTitle":"Artist","parentTitle":"Album",
                     "index":3,"duration":210000,"thumb":"/library/metadata/100/thumb/1",
                     "Media":[{"bitDepth":24,"samplingRate":96000,"Part":[{"id":"9","key":"/library/parts/9/file.flac","container":"flac"}]}],
                     "Guid":[{"id":"mbid://abc-123"}],"guid":"plex://track/xyz"}
                ]}}""",
            ),
        )
        val page = client.getChildren(headers, "artist-1")
        assertEquals(1, page.tracks.size)
        val track = page.tracks[0]
        assertEquals("Song", track.title)
        assertEquals("Artist", track.artist)
        assertEquals("Album", track.album)
        assertEquals(3, track.index)
        assertEquals(210000L, track.durationMs)
        assertEquals("abc-123", track.mbidGuid)
        assertEquals("plex://track/xyz", track.locatorGuid)
        assertEquals("flac", track.media?.part?.container)
        assertEquals(24, track.media?.bitDepth)
        assertEquals(96000, track.media?.samplingRate)
        assertEquals("/library/parts/9/file.flac", track.media?.part?.key)
    }

    @Test
    fun `getChildren falls back to the legacy Directory key when Metadata is absent`() = runBlocking {
        server.enqueue(
            MockResponse().setBody(
                """{"MediaContainer":{"Directory":[{"ratingKey":"50","title":"Album One","childCount":10}]}}""",
            ),
        )
        val page = client.getChildren(headers, "artist-1")
        assertEquals(1, page.directories.size)
        assertEquals("Album One", page.directories[0].title)
        assertEquals(10, page.directories[0].childCount)
    }

    @Test
    fun `searchSection asks the section listing for one type with a title filter and reads its rows and total`() = runBlocking {
        server.enqueue(
            MockResponse().setBody(
                """{"MediaContainer":{"size":1,"offset":0,"totalSize":1,"Metadata":[{"type":"track","ratingKey":"77","title":"Found Track"}]}}""",
            ),
        )
        val page = client.searchSection(headers, "3", "10", "query", 0, 50)
        val recorded = server.takeRequest()
        assertTrue(recorded.path!!.startsWith("/library/sections/3/all?"))
        assertTrue(recorded.path!!.contains("type=10"))
        assertTrue(recorded.path!!.contains("title=query"))
        assertFalse("never the hub search", recorded.path!!.contains("/hubs"))
        assertEquals(1, page.tracks.size)
        assertEquals("Found Track", page.tracks[0].title)
        assertEquals(1, page.totalSize)
    }

    @Test
    fun `MalformedEnvelope thrown when MediaContainer is absent`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"notAMediaContainer":true}"""))
        val thrown = runCatching { client.getSections(headers) }.exceptionOrNull()
        assertTrue(thrown is PlexApiException.MalformedEnvelope)
    }

    @Test
    fun `401 response throws AuthRejected`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(401).setBody("unauthorized"))
        val thrown = runCatching { client.getSections(headers) }.exceptionOrNull()
        assertTrue(thrown is PlexApiException.AuthRejected)
        assertEquals(401, (thrown as PlexApiException.AuthRejected).httpCode)
    }

    @Test
    fun `500 response throws OpsFailure with code but does NOT echo the response body`() = runBlocking {
        // Walked Seam G7 (P2-5): the raw HTTP error body is no longer captured into the
        // exception — it must not reach serverMessage (nor, therefore, the exception message
        // that lands in logcat / crash logs). The HTTP code is the diagnostic that survives.
        server.enqueue(MockResponse().setResponseCode(500).setBody("server exploded"))
        val thrown = runCatching { client.getSections(headers) }.exceptionOrNull()
        assertTrue(thrown is PlexApiException.OpsFailure)
        assertEquals(500, (thrown as PlexApiException.OpsFailure).httpCode)
        assertNull("HTTP error body must not be echoed into serverMessage", thrown.serverMessage)
        assertFalse(
            "the response body must not leak into the exception message",
            (thrown.message ?: "").contains("server exploded"),
        )
    }

    @Test
    fun `buildStreamUrl and buildArtUrl are credential-free and literal-prefixed`() {
        val streamUrl = client.buildStreamUrl("/library/parts/9/file.flac")
        val artUrl = client.buildArtUrl("/library/metadata/100/thumb/1")
        assertTrue(streamUrl.endsWith("/library/parts/9/file.flac"))
        assertTrue(artUrl.endsWith("/library/metadata/100/thumb/1"))
        assertTrue("must never carry X-Plex-Token", !streamUrl.contains("X-Plex-Token"))
    }

    @Test
    fun `page size is clamped client-side`() {
        assertEquals(1, PlexApiClient.clampPageSize(0))
        assertEquals(PlexApiClient.MAX_PAGE_SIZE, PlexApiClient.clampPageSize(999_999))
        assertEquals(50, PlexApiClient.clampPageSize(50))
    }

    @Test
    fun `reportTimeline issues a GET carrying the expected params`() = runBlocking {
        server.enqueue(MockResponse().setBody(""))
        client.reportTimeline(headers, ratingKey = "100", state = "playing", timeMs = 5000L, durationMs = 210000L)
        val recorded = server.takeRequest()
        assertTrue(recorded.path!!.contains("ratingKey=100"))
        assertTrue(recorded.path!!.contains("state=playing"))
        assertTrue(recorded.path!!.contains("time=5000"))
    }

    // Rite of the Walked Seam, Gate 4, P0-2 (NT-I13/NT-I8).
    @Test
    fun `reportTimeline key param carries the metadata key derived from ratingKey, never a Part path`() = runBlocking {
        server.enqueue(MockResponse().setBody(""))
        client.reportTimeline(headers, ratingKey = "100", state = "playing", timeMs = 5000L, durationMs = 210000L)
        val recorded = server.takeRequest()
        val decodedPath = java.net.URLDecoder.decode(recorded.path!!, "UTF-8")
        assertTrue(
            "key must be the metadata key '/library/metadata/100', not a Part path",
            decodedPath.contains("key=/library/metadata/100"),
        )
    }

    @Test
    fun `getChildren with no Directory or Track key yields empty page, not an error`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"MediaContainer":{"size":0}}"""))
        val page = client.getChildren(headers, "empty-album")
        assertEquals(0, page.tracks.size)
        assertEquals(0, page.directories.size)
        assertNull(page.totalSize)
    }

    // ---- getPlaylists / getPlaylistItems -- Rite of the Named Garland, G1 -------

    /**
     * TA1 (what tested): [PlexApiClient.getPlaylists] parses a `Metadata[]` playlist row
     *   into [PlexPlaylistRef], reading `leafCount` (NOT `childCount`), and its request
     *   carries `playlistType=audio`.
     * TA2 (user-observable): the "Server Playlists" folder shows every audio playlist with
     *   its correct track count, not a movie/photo playlist Plex's own server would
     *   otherwise mix in without the `playlistType=audio` filter.
     * TA3 (semantics): campaign doc §3 wire truth table (Plex row), §4.3.
     */
    @Test
    fun `getPlaylists parses leafCount and sends playlistType audio`() = runBlocking {
        server.enqueue(
            MockResponse().setBody(
                """{"MediaContainer":{"totalSize":1,"Metadata":[
                    {"ratingKey":"200","title":"Favorites","leafCount":12,"addedAt":1700000000}
                ]}}""",
            ),
        )
        val page = client.getPlaylists(headers)
        assertEquals(1, page.playlists.size)
        assertEquals("Favorites", page.playlists[0].title)
        assertEquals(12, page.playlists[0].leafCount)
        val recorded = server.takeRequest()
        assertTrue(recorded.path!!.contains("playlistType=audio"))
    }

    /**
     * TA1 (what tested): a `/playlists/{id}/items` row carrying BOTH `ratingKey` and
     *   `playlistItemID` maps to a [PlexTrack] whose [PlexTrack.ratingKey] equals the row's
     *   `ratingKey` -- never `playlistItemID` -- and [PlexTrack] carries no property that
     *   could hold `playlistItemID` at all (compile-time enforced, no field to assert absent).
     * TA2 (user-observable): tapping a track inside a playlist plays and witnesses the
     *   CATALOG track (its own stable `ratingKey`), never a transient per-playlist
     *   membership-row id that would silently break replay/witness identity if two
     *   playlists both held the same track.
     * TA3 (semantics): NG-I4 (WL-PIN-1, `Doctrine/laws_compendium.md` §pins) -- "Plex
     *   persists/keys ratingKey; playlistItemID never reaches NetworkTrack.nativeId."
     */
    @Test
    fun `getPlaylistItems maps ratingKey to the track's native id, never playlistItemID`() = runBlocking {
        server.enqueue(
            MockResponse().setBody(
                """{"MediaContainer":{"totalSize":1,"Metadata":[
                    {"type":"track","ratingKey":"100","playlistItemID":"99999","title":"Song",
                     "grandparentTitle":"Artist","parentTitle":"Album","index":1,"duration":200000,
                     "Media":[{"bitDepth":24,"samplingRate":96000,"Part":[{"id":"9","key":"/library/parts/9/file.flac","container":"flac"}]}]}
                ]}}""",
            ),
        )
        val page = client.getPlaylistItems(headers, "200")
        assertEquals(1, page.tracks.size)
        assertEquals("100", page.tracks[0].ratingKey)
        assertTrue("ratingKey must never equal the playlistItemID row", page.tracks[0].ratingKey != "99999")
    }
}
