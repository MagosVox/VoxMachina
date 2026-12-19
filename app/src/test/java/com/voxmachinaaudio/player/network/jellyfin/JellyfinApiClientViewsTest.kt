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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * The wire each Jellyfin view asks for, request by request: the whole-library album and song
 * sweeps, an artist's albums and songs by album credit or by any credit, the search by item
 * type, and the rows' disc, track and path fields as parsed.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class JellyfinApiClientViewsTest {

    private lateinit var server: MockWebServer
    private lateinit var client: JellyfinApiClient
    private val headers = mapOf("Authorization" to "MediaBrowser Token=\"tok\"")

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        client = JellyfinApiClient(server.url("/").toString().removeSuffix("/"), OkHttpClient())
    }

    @After
    fun tearDown() = server.shutdown()

    private fun empty() = MockResponse().setBody("""{"Items": [], "TotalRecordCount": 0}""")

    private fun query(request: okhttp3.mockwebserver.RecordedRequest, name: String) = request.requestUrl!!.queryParameter(name)

    @Test
    fun `getAlbums sweeps every album of the library, recursive, with the server sort when given`() = runTest {
        server.enqueue(empty())
        server.enqueue(empty())

        client.getAlbums(headers, startIndex = 40, limit = 20)
        val plain = server.takeRequest()
        client.getAlbums(headers, sortBy = "SortName", sortOrder = "Ascending")
        val sorted = server.takeRequest()

        assertEquals("/Items", plain.requestUrl!!.encodedPath)
        assertEquals("MusicAlbum", query(plain, "IncludeItemTypes"))
        assertEquals("true", query(plain, "Recursive"))
        assertEquals("40", query(plain, "StartIndex"))
        assertEquals("20", query(plain, "Limit"))
        assertNull(query(plain, "SortBy"))
        assertNull("no parent or artist scope", query(plain, "ParentId") ?: query(plain, "AlbumArtistIds") ?: query(plain, "ArtistIds"))
        assertEquals("SortName", query(sorted, "SortBy"))
    }

    @Test
    fun `getAlbums scopes by the album credit, or by every credit for a performer`() = runTest {
        server.enqueue(empty())
        server.enqueue(empty())

        client.getAlbums(headers, artistId = "a1")
        val byAlbumCredit = server.takeRequest()
        client.getAlbums(headers, artistId = "a2", asPerformer = true)
        val byAnyCredit = server.takeRequest()

        assertEquals("a1", query(byAlbumCredit, "AlbumArtistIds"))
        assertNull(query(byAlbumCredit, "ArtistIds"))
        assertEquals("a2", query(byAnyCredit, "ArtistIds"))
        assertNull(query(byAnyCredit, "AlbumArtistIds"))
        for (r in listOf(byAlbumCredit, byAnyCredit)) {
            assertEquals("MusicAlbum", query(r, "IncludeItemTypes"))
            assertEquals("true", query(r, "Recursive"))
        }
    }

    @Test
    fun `getTracks sweeps every song, recursive, and scopes by credit only when given an artist`() = runTest {
        server.enqueue(empty())
        server.enqueue(empty())
        server.enqueue(empty())

        client.getTracks(headers)
        val all = server.takeRequest()
        client.getTracks(headers, artistId = "a1")
        val albumArtist = server.takeRequest()
        client.getTracks(headers, artistId = "a2", asPerformer = true)
        val performer = server.takeRequest()

        for (r in listOf(all, albumArtist, performer)) {
            assertEquals("/Items", r.requestUrl!!.encodedPath)
            assertEquals("Audio", query(r, "IncludeItemTypes"))
            assertEquals("true", query(r, "Recursive"))
            val fields = query(r, "Fields")!!
            assertTrue("media sources are asked for: $fields", "MediaSources" in fields)
        }
        assertNull(query(all, "AlbumArtistIds"))
        assertNull(query(all, "ArtistIds"))
        assertEquals("a1", query(albumArtist, "AlbumArtistIds"))
        assertEquals("a2", query(performer, "ArtistIds"))
        assertNull(query(performer, "AlbumArtistIds"))
    }

    @Test
    fun `searchItems asks for one item type with the term, recursive, and the window it is given`() = runTest {
        server.enqueue(empty())
        server.enqueue(empty())

        client.searchItems(headers, "psalm", "MusicAlbum", startIndex = 0, limit = 1_000)
        val albums = server.takeRequest()
        client.searchItems(headers, "a&b/c?d=e", "Audio", startIndex = 5, limit = 10)
        val songs = server.takeRequest()

        assertEquals("psalm", query(albums, "searchTerm"))
        assertEquals("MusicAlbum", query(albums, "IncludeItemTypes"))
        assertEquals("true", query(albums, "Recursive"))
        assertEquals("a window larger than one page is passed on whole", "1000", query(albums, "Limit"))
        assertEquals("a&b/c?d=e", query(songs, "searchTerm"))
        assertEquals("Audio", query(songs, "IncludeItemTypes"))
        assertEquals("5", query(songs, "StartIndex"))
        assertNull("search order is the server's own relevance", query(songs, "SortBy"))
    }

    @Test
    fun `a song row's disc, track number and path parse, and a row without them parses without`() = runTest {
        server.enqueue(
            MockResponse().setBody(
                """{"Items": [
                    {"Id": "t1", "Name": "With", "Type": "Audio", "ParentIndexNumber": 2, "IndexNumber": 5,
                     "MediaSources": [{"Container": "flac", "Path": "/music/A/B/05 With.flac"}]},
                    {"Id": "t2", "Name": "Without", "Type": "Audio", "MediaSources": [{"Container": "flac"}]}
                ], "TotalRecordCount": 2}""",
            ),
        )

        val items = client.getTracks(headers).items

        assertEquals(2, items[0].parentIndexNumber)
        assertEquals(5, items[0].indexNumber)
        assertEquals("/music/A/B/05 With.flac", items[0].primaryMediaSource?.path)
        assertNull(items[1].parentIndexNumber)
        assertNull(items[1].indexNumber)
        assertNull(items[1].primaryMediaSource?.path)
    }

    @Test
    fun `getUserViews asks for the libraries the user hid from My Media too`() = runTest {
        server.enqueue(empty())

        client.getUserViews(headers)
        val request = server.takeRequest()

        assertEquals("/UserViews", request.requestUrl!!.encodedPath)
        assertEquals("true", query(request, "includeHidden"))
    }
}
