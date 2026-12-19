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

import com.voxmachinaaudio.player.data.LibraryViewMode
import com.voxmachinaaudio.player.data.db.FakeServerEndpointDossierDao
import com.voxmachinaaudio.player.network.credential.CredentialProviderRegistry
import com.voxmachinaaudio.player.network.library.BrowsePageResult
import com.voxmachinaaudio.player.network.library.BrowseSort
import com.voxmachinaaudio.player.network.library.ContainersHeader
import com.voxmachinaaudio.player.network.library.NetworkContainer
import com.voxmachinaaudio.player.network.library.NetworkTrack
import com.voxmachinaaudio.player.network.library.ViewOffer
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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Checks the Subsonic source's per-view search: the search container ids, the one kind each
 * search asks for, role filtering for artists and album artists, paging to completion at 500
 * per page, de-duplication, the partial result on a repeated page, the single download probe
 * per search, and the offsets carried on the wire.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SubsonicLibrarySourcePerViewSearchTest {

    private lateinit var server: MockWebServer
    private lateinit var apiClient: SubsonicApiClient
    private lateinit var source: SubsonicLibrarySource
    private val serverId = "server-under-test"
    private val requests = mutableListOf<RecordedRequest>()

    /** Answers each search3 request from [script], keyed by the offset of the kind asked. */
    private inner class Script(
        val kind: String,
        val pages: Map<Int, String>,
        val fallback: String = "",
        val type: String? = null,
    ) : Dispatcher() {
        override fun dispatch(request: RecordedRequest): MockResponse {
            requests += request
            if (request.path!!.contains("download.view")) {
                return MockResponse().setResponseCode(200).setHeader("Content-Type", "audio/flac").setBody("bytes")
            }
            val offset = request.requestUrl!!.queryParameter("${kind}Offset")?.toInt() ?: 0
            val body = pages[offset] ?: fallback
            return MockResponse().setBody(
                """{"subsonic-response":{"status":"ok","version":"1.16.1"${type?.let { ""","type":"$it"""" } ?: ""},"searchResult3":{$body}}}""",
            )
        }
    }

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        val host = server.url("/").toString().removeSuffix("/")
        apiClient = SubsonicApiClient(host, OkHttpClient())
        source = SubsonicLibrarySource(apiClient, serverId, "Test Subsonic Server")
        CredentialProviderRegistry.register(
            serverId,
            SubsonicCredentialProvider("archmagos", "secret", SubsonicAuthScheme.TokenSalt, host),
        )
    }

    @After
    fun tearDown() {
        CredentialProviderRegistry.resetForTest()
        server.shutdown()
    }

    private fun song(id: String) =
        """{"id":"$id","title":"T-$id","album":"Litanies","artist":"Mechanicum","duration":60,"suffix":"flac","contentType":"audio/flac"}"""

    private fun songs(ids: List<String>) = """"song":[${ids.joinToString(",") { song(it) }}]"""

    private fun artist(id: String, roles: String? = null) =
        """{"id":"$id","name":"N-$id","albumCount":1${roles?.let { ""","roles":$it""" } ?: ""}}"""

    private fun album(id: String) = """{"id":"$id","name":"A-$id","artist":"Mechanicum","songCount":3,"duration":100}"""

    private suspend fun run(containerId: String) = source.browseTracks(containerId = containerId).toList()

    private fun List<BrowsePageResult>.tracks(): List<NetworkTrack> =
        filterIsInstance<BrowsePageResult.Page>().flatMap { it.tracks }

    private fun List<BrowsePageResult>.containers(): List<NetworkContainer> =
        filterIsInstance<BrowsePageResult.Page>().flatMap { it.containers }

    private fun searchRequests() = requests.filter { it.path!!.contains("search3.view") }

    @Test
    fun `search container id names the view`() {
        assertEquals("search:t:psalm", source.searchContainerId("psalm", LibraryViewMode.TRACKS))
        assertEquals("search:ar:psalm", source.searchContainerId("psalm", LibraryViewMode.ARTISTS))
        assertEquals("search:aa:psalm", source.searchContainerId("psalm", LibraryViewMode.ALBUM_ARTISTS))
        assertEquals("search:al:psalm", source.searchContainerId("psalm", LibraryViewMode.ALBUMS))
        assertEquals(
            source.searchContainerId("psalm", LibraryViewMode.TRACKS),
            source.searchContainerId("psalm", LibraryViewMode.FOLDERS),
        )
        assertEquals("search:t:psalm", source.searchContainerId("psalm"))
        for (view in LibraryViewMode.entries) {
            assertTrue(source.isSearchContainer(source.searchContainerId("psalm", view)))
        }
    }

    @Test
    fun `tracks search returns songs only and asks the server for songs only`() = runTest {
        server.dispatcher = Script("song", mapOf(0 to """${songs(listOf("s1", "s2"))},"artist":[${artist("a1")}],"album":[${album("al1")}]"""))

        val results = run("search:t:psalm")

        assertEquals(listOf("s1", "s2"), results.tracks().map { it.id })
        assertEquals(0, results.containers().size)
        val first = searchRequests().first().path!!
        assertTrue(first, first.contains("songCount=500"))
        assertTrue(first, first.contains("artistCount=0"))
        assertTrue(first, first.contains("albumCount=0"))
    }

    @Test
    fun `albums search returns album containers and asks for albums only`() = runTest {
        server.dispatcher = Script("album", mapOf(0 to """"album":[${album("al1")},${album("al2")}]"""))

        val results = run("search:al:psalm")

        assertEquals(listOf("album:al1", "album:al2"), results.containers().map { it.id })
        assertEquals(0, results.tracks().size)
        val first = searchRequests().first().path!!
        assertTrue(first, first.contains("albumCount=500"))
        assertTrue(first, first.contains("artistCount=0"))
        assertTrue(first, first.contains("songCount=0"))
    }

    @Test
    fun `artists search keeps entries whose roles contain artist and drops entries with absent or empty roles`() = runTest {
        server.dispatcher = Script(
            "artist",
            mapOf(
                0 to """"artist":[
                    ${artist("a1", """["artist","composer"]""")},
                    ${artist("a2", """["albumartist"]""")},
                    ${artist("a3", """["composer"]""")},
                    ${artist("a4")},
                    ${artist("a5", "[]")}
                ]""",
            ),
        )

        val results = run("search:ar:psalm")

        assertEquals(
            listOf(SubsonicLibrarySource.PERFORMER_PREFIX + SubsonicLibrarySource.lengthPrefixed("a1", "N-a1")),
            results.containers().map { it.id },
        )
        assertTrue(searchRequests().first().path!!.contains("artistCount=500"))
    }

    @Test
    fun `album artists search keeps entries whose roles contain albumartist and keeps all when roles are absent or empty`() = runTest {
        server.dispatcher = Script(
            "artist",
            mapOf(
                0 to """"artist":[
                    ${artist("a1", """["artist"]""")},
                    ${artist("a2", """["artist","albumartist"]""")}
                ]""",
            ),
        )
        assertEquals(listOf("artist:a2"), run("search:aa:psalm").containers().map { it.id })

        server.dispatcher = Script("artist", mapOf(0 to """"artist":[${artist("b1")},${artist("b2")}]"""))
        assertEquals(listOf("artist:b1", "artist:b2"), run("search:aa:psalm").containers().map { it.id })

        server.dispatcher = Script("artist", mapOf(0 to """"artist":[${artist("c1", "[]")},${artist("c2", "[]")}]"""))
        assertEquals(listOf("artist:c1", "artist:c2"), run("search:aa:psalm").containers().map { it.id })
    }

    @Test
    fun `a short middle page does not end the search and paging stops on an empty page`() = runTest {
        val first = (0 until 500).map { "p1-$it" }
        val second = (0 until 120).map { "p2-$it" }
        val third = (0 until 30).map { "p3-$it" }
        server.dispatcher = Script(
            "song",
            mapOf(0 to songs(first), 500 to songs(second), 620 to songs(third), 650 to ""),
        )

        val results = run("search:t:psalm")

        assertEquals(650, results.tracks().size)
        assertEquals(650, results.tracks().map { it.id }.toSet().size)
        val offsets = searchRequests().map { it.requestUrl!!.queryParameter("songOffset") }
        assertEquals(listOf("0", "500", "620", "650"), offsets)
        assertTrue(searchRequests().all { it.requestUrl!!.queryParameter("songCount") == "500" })
        val completed = results.last() as BrowsePageResult.Completed
        assertEquals(650, completed.totalTracks)
    }

    @Test
    fun `an id repeated on a later page appears once`() = runTest {
        server.dispatcher = Script(
            "song",
            mapOf(0 to songs(listOf("s1", "s2", "s3")), 3 to songs(listOf("s3", "s4")), 5 to ""),
        )

        val results = run("search:t:psalm")

        assertEquals(listOf("s1", "s2", "s3", "s4"), results.tracks().map { it.id })
        assertTrue(results.last() is BrowsePageResult.Completed)
        assertEquals(4, (results.last() as BrowsePageResult.Completed).totalTracks)
    }

    @Test
    fun `a raw page that repeats ends the search as a partial result`() = runTest {
        server.dispatcher = Script(
            "song",
            mapOf(0 to songs(listOf("s1", "s2")), 2 to songs(listOf("s1", "s2"))),
            fallback = songs(listOf("s1", "s2")),
        )

        val results = run("search:t:psalm")

        val last = results.last()
        assertTrue("last was $last", last is BrowsePageResult.PartialWithError)
        val seen = results.tracks().map { it.id } + (last as BrowsePageResult.PartialWithError).tracks.map { it.id }
        assertEquals(setOf("s1", "s2"), seen.toSet())
        assertTrue("the search must stop, not loop", searchRequests().size <= 3)
    }

    @Test
    fun `a page holding only ids already seen ends the search as a partial result`() = runTest {
        server.dispatcher = Script(
            "song",
            mapOf(0 to songs(listOf("s1", "s2")), 2 to songs(listOf("s2", "s1"))),
            fallback = songs(listOf("s1", "s2")),
        )

        val results = run("search:t:psalm")

        assertTrue("last was ${results.last()}", results.last() is BrowsePageResult.PartialWithError)
        assertTrue(searchRequests().size <= 3)
    }

    @Test
    fun `a search with no matches completes with nothing`() = runTest {
        server.dispatcher = Script("album", mapOf(0 to ""))

        val results = run("search:al:psalm")

        assertEquals(0, results.tracks().size)
        assertEquals(0, results.containers().size)
        assertEquals(BrowsePageResult.Completed(0, 0), results.last())
        assertEquals(1, searchRequests().size)
    }

    @Test
    fun `a multi-page song search probes the download endpoint once`() = runTest {
        val dao = FakeServerEndpointDossierDao()
        val probed = SubsonicLibrarySource(apiClient, serverId, "Test Subsonic Server", dossierDao = dao)
        server.dispatcher = Script(
            "song",
            mapOf(0 to songs((0 until 500).map { "a$it" }), 500 to songs(listOf("b1", "b2")), 502 to ""),
        )

        val results = probed.browseTracks(containerId = "search:t:psalm").toList()

        assertEquals(502, results.tracks().size)
        assertEquals(1, requests.count { it.path!!.contains("download.view") })
        assertTrue(results.tracks().all { it.uri.contains("download.view") })
    }

    @Test
    fun `search3 sends the three offsets`() = runTest {
        server.dispatcher = Script("song", mapOf(0 to ""))
        val credential = CredentialProviderRegistry.lookup(serverId) as SubsonicCredentialProvider

        apiClient.search3(credential, "psalm", artistCount = 5, albumCount = 6, songCount = 7, artistOffset = 11, albumOffset = 12, songOffset = 13)
        apiClient.search3(credential, "psalm")

        val explicit = requests[0].requestUrl!!
        assertEquals("11", explicit.queryParameter("artistOffset"))
        assertEquals("12", explicit.queryParameter("albumOffset"))
        assertEquals("13", explicit.queryParameter("songOffset"))
        val defaulted = requests[1].requestUrl!!
        assertEquals("0", defaulted.queryParameter("artistOffset"))
        assertEquals("0", defaulted.queryParameter("albumOffset"))
        assertEquals("0", defaulted.queryParameter("songOffset"))
    }

    @Test
    fun `artist roles parse from the response and are null when absent`() = runTest {
        server.dispatcher = Script(
            "song",
            mapOf(0 to """"artist":[${artist("a1", """["artist","albumartist"]""")},${artist("a2", "[]")},${artist("a3")}]"""),
        )
        val credential = CredentialProviderRegistry.lookup(serverId) as SubsonicCredentialProvider

        val result = apiClient.search3(credential, "psalm")

        assertEquals(listOf("artist", "albumartist"), result.artists[0].roles)
        assertEquals(emptyList<String>(), result.artists[1].roles)
        assertNull(result.artists[2].roles)
    }

    @Test
    fun `tracks is a live view and a root with no dossier lists only the playlists folder and says its check did not answer`() = runTest {
        assertEquals("tracks", SubsonicLibrarySource.TRACKS_CONTAINER_ID)
        assertEquals(ViewOffer.Live("tracks"), source.browseViews().value[LibraryViewMode.TRACKS])

        val results = run("tracks")

        assertEquals(listOf("playlists"), results.containers().map { it.id })
        assertEquals(0, results.tracks().size)
        val partial = results.last() as BrowsePageResult.PartialWithError
        assertEquals("This server did not answer; songs are found by search for now.", partial.cause)
        assertEquals(0, partial.tracks.size)
    }

    @Test
    fun `search containers get the header of what they list`() {
        assertEquals(ContainersHeader.ARTISTS, source.containersHeader("search:ar:x"))
        assertEquals(ContainersHeader.ARTISTS, source.containersHeader("search:aa:x"))
        assertEquals(ContainersHeader.ALBUMS, source.containersHeader("search:al:x"))
        assertEquals(ContainersHeader.ALBUMS, source.containersHeader("0"))
        assertEquals(ContainersHeader.ARTISTS, source.containersHeader("artists"))
    }

    @Test
    fun `search containers offer the full client sort, the tracks container the full set, an album none, and existing ids are unchanged`() {
        val full = setOf(BrowseSort.TITLE, BrowseSort.ARTIST, BrowseSort.ALBUM, BrowseSort.ALBUM_ARTIST, BrowseSort.RECENT)
        for (id in listOf("search:t:x", "search:ar:x", "search:aa:x", "search:al:x", "search:x")) {
            assertEquals(id, full, source.clientSortCapabilities(id))
        }
        assertEquals(emptySet<BrowseSort>(), source.clientSortCapabilities("0"))
        assertEquals(full, source.clientSortCapabilities("artists"))
        assertEquals(full, source.clientSortCapabilities("artist:1"))
        assertEquals("an album lists in disc and track order; no sort applies", emptySet<BrowseSort>(), source.clientSortCapabilities("album:1"))
        assertEquals(full, source.clientSortCapabilities("tracks"))
    }

    @Test
    fun `the tracks root, the artists root and the artist pages are gathered whole and open in title order`() {
        assertEquals(BrowseSort.TITLE, source.gatheredSort("tracks"))
        val performer = SubsonicLibrarySource.PERFORMER_PREFIX + SubsonicLibrarySource.lengthPrefixed("p1", "Name")
        for (id in listOf("performers", "artist:1", performer)) {
            assertEquals(id, BrowseSort.TITLE, source.gatheredSort(id))
        }
        for (id in listOf("0", "artists", "album:1", "playlists", "search:al:x", "")) {
            assertEquals(id, null, source.gatheredSort(id))
        }
    }

    @Test
    fun `song, artist and album-artist searches are gathered whole and open in title order, an album search is not gathered`() {
        for (id in listOf("search:t:x", "search:ar:x", "search:aa:x")) {
            assertEquals(id, BrowseSort.TITLE, source.gatheredSort(id))
        }
        assertEquals(null, source.gatheredSort("search:al:x"))
        assertEquals(BrowseSort.TITLE, source.defaultClientSort("search:al:x"))
    }

    private val tooShort = "This server needs at least two characters to search."

    /** The messages carried by the partial results of a run. */
    private fun List<BrowsePageResult>.causes() =
        filterIsInstance<BrowsePageResult.PartialWithError>().map { it.cause }

    @Test
    fun `a Navidrome server with an empty first page for a one-byte query ends with only the short-query message`() = runTest {
        for (query in listOf("a", "a*", " a ", "a**", "*")) {
            server.dispatcher = Script("song", mapOf(0 to ""), type = "navidrome")

            val results = run("search:t:$query")

            assertEquals(query, 1, results.size)
            val only = results.single() as BrowsePageResult.PartialWithError
            assertEquals(query, tooShort, only.cause)
            assertEquals(query, 0, only.tracks.size)
            assertEquals(query, 0, only.containers.size)
        }
    }

    @Test
    fun `the Navidrome type matches without regard to case and the rule holds in every view`() = runTest {
        for (type in listOf("navidrome", "Navidrome", "NAVIDROME")) {
            server.dispatcher = Script("album", mapOf(0 to ""), type = type)
            assertEquals(type, listOf(tooShort), run("search:al:a").causes())
        }
        server.dispatcher = Script("artist", mapOf(0 to ""), type = "navidrome")
        assertEquals(listOf(tooShort), run("search:ar:a").causes())
        assertEquals(listOf(tooShort), run("search:aa:a").causes())
    }

    @Test
    fun `a Navidrome server with an empty first page for a two-byte query completes plainly`() = runTest {
        for (query in listOf("ab", "ab*", "\u00e9", "\u00e9*")) {
            server.dispatcher = Script("song", mapOf(0 to ""), type = "navidrome")

            val results = run("search:t:$query")

            assertEquals(query, BrowsePageResult.Completed(0, 0), results.last())
            assertEquals(query, emptyList<String>(), results.causes())
        }
    }

    @Test
    fun `a server that is not Navidrome completes plainly for a one-byte query`() = runTest {
        for (type in listOf(null, "gonic", "ampache")) {
            server.dispatcher = Script("song", mapOf(0 to ""), type = type)

            val results = run("search:t:a")

            assertEquals(type, BrowsePageResult.Completed(0, 0), results.last())
            assertEquals(type, emptyList<String>(), results.causes())
        }
    }

    @Test
    fun `a Navidrome one-byte query that finds results is not marked short`() = runTest {
        server.dispatcher = Script("song", mapOf(0 to songs(listOf("s1")), 1 to ""), type = "navidrome")

        val results = run("search:t:a")

        assertEquals(listOf("s1"), results.tracks().map { it.id })
        assertEquals(emptyList<String>(), results.causes())
        assertTrue(results.last() is BrowsePageResult.Completed)
    }

    @Test
    fun `a later empty page of a Navidrome one-byte query completes plainly`() = runTest {
        server.dispatcher = Script("song", mapOf(0 to songs(listOf("s1", "s2")), 2 to ""), type = "navidrome")

        val results = run("search:t:a")

        assertEquals(emptyList<String>(), results.causes())
        assertEquals(BrowsePageResult.Completed(2, 0), results.last())
    }

    @Test
    fun `the declared server type is recorded from the envelope and a later response without one keeps it`() = runTest {
        val credential = CredentialProviderRegistry.lookup(serverId) as SubsonicCredentialProvider
        assertNull(apiClient.declaredServerType)

        server.dispatcher = Script("song", mapOf(0 to ""))
        apiClient.search3(credential, "psalm")
        assertNull(apiClient.declaredServerType)

        server.dispatcher = Script("song", mapOf(0 to ""), type = "Navidrome")
        apiClient.search3(credential, "psalm")
        assertEquals("Navidrome", apiClient.declaredServerType)

        server.dispatcher = Script("song", mapOf(0 to ""))
        apiClient.search3(credential, "psalm")
        assertEquals("Navidrome", apiClient.declaredServerType)
    }
}
