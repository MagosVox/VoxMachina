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

import com.voxmachinaaudio.player.data.LibraryViewMode
import com.voxmachinaaudio.player.network.jellyfin.JellyfinLibraryServer.Album
import com.voxmachinaaudio.player.network.jellyfin.JellyfinLibraryServer.Artist
import com.voxmachinaaudio.player.network.jellyfin.JellyfinLibraryServer.SearchVersion
import com.voxmachinaaudio.player.network.jellyfin.JellyfinLibraryServer.Song
import com.voxmachinaaudio.player.network.library.BrowsePageResult
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Search from each Jellyfin view over a mock server: each view searches what it lists, and the
 * answer is complete. Albums and Tracks ask the server one lean question at a fixed window of
 * 2,000 (`Limit` 2,000 at `StartIndex` 6,000); a total under 6,000 is the whole answer and is
 * paged from the server at that same `Limit`, and a total of 6,000 or more may be a cut slice
 * (a 12.x server holds at most three times its `Limit`), so the view's own listing is paged at the
 * normal size and its titles are matched on the device.
 */
class JellyfinLibrarySourcePerViewSearchTest {

    private lateinit var h: JellyfinSourceHarness
    private val fake get() = h.fake
    private val source get() = h.source
    private val window = 10

    /** The window a song or album search asks the server at, written out so the wire is checked against the number. */
    private val B = 2_000

    @Before
    fun setUp() {
        h = JellyfinSourceHarness()
        fake.artists = listOf(
            Artist("a1", "Psalm Choir"),
            Artist("a2", "Psalm Guest", isAlbumArtist = false),
            Artist("a3", "Other Band"),
        )
        fake.albums = listOf(
            Album("al1", "Psalms One", listOf("a1")),
            Album("al2", "Hymns", listOf("a3")),
            Album("al3", "Psalms Two", listOf("a1")),
        )
        fake.setSongs(psalms(5) + listOf(Song("o1", "Hymn")))
    }

    @After
    fun tearDown() = h.stop()

    private fun psalms(count: Int, from: Int = 0) =
        (from until from + count).map { Song("p%04d".format(it), "Psalm %04d".format(it)) }

    private fun requestLimits(type: String) = fake.itemsRequests(type).map { with(fake) { it.limit() } }

    private suspend fun search(query: String, view: LibraryViewMode, pageSize: Int = window) =
        h.collect(source.searchContainerId(query, view), pageSize)

    // ------------------------------------------------------------ each view searches what it lists

    @Test
    fun `Albums searches albums, Tracks songs, Album Artists album artists, Artists every credit`() = runBlocking<Unit> {
        val albums = search("psalm", LibraryViewMode.ALBUMS)
        assertEquals(listOf("Psalms One", "Psalms Two"), albums.containers().map { it.title })
        assertEquals(emptyList<String>(), albums.tracks().map { it.id })
        albums.completed()
        with(fake) {
            val ask = itemsRequests("MusicAlbum").first()
            assertEquals("psalm", ask.param("searchTerm"))
            assertEquals("true", ask.param("Recursive"))
        }

        val tracks = search("psalm", LibraryViewMode.TRACKS)
        assertEquals((0 until 5).map { "Psalm %04d".format(it) }, tracks.tracks().map { it.title })
        assertEquals(emptyList<String>(), tracks.containers().map { it.title })
        tracks.completed()
        with(fake) {
            val ask = itemsRequests("Audio").first()
            assertEquals("psalm", ask.param("searchTerm"))
            assertEquals("true", ask.param("Recursive"))
        }

        val albumArtists = search("psalm", LibraryViewMode.ALBUM_ARTISTS)
        assertEquals(listOf("Psalm Choir"), albumArtists.containers().map { it.title })
        albumArtists.completed()
        assertEquals(1, fake.albumArtistRequests().size)
        with(fake) { assertEquals("psalm", fake.albumArtistRequests().first().param("searchTerm")) }

        val artists = search("psalm", LibraryViewMode.ARTISTS)
        assertEquals(listOf("Psalm Choir", "Psalm Guest"), artists.containers().map { it.title })
        artists.completed()
        with(fake) { assertEquals("psalm", fake.artistRequests().first().param("searchTerm")) }
    }

    @Test
    fun `a search result row opens the page its view's own row opens`() = runBlocking<Unit> {
        val fromRoot = h.rowId(h.root(LibraryViewMode.ALBUM_ARTISTS), "Psalm Choir")
        val fromSearch = search("psalm", LibraryViewMode.ALBUM_ARTISTS).containers().single().id
        assertEquals(fromRoot, fromSearch)
        val performerFromRoot = h.rowId(h.root(LibraryViewMode.ARTISTS), "Psalm Guest")
        val performerFromSearch = search("guest", LibraryViewMode.ARTISTS).containers().single().id
        assertEquals(performerFromRoot, performerFromSearch)
        assertTrue(source.isArtistPage(fromSearch))
        assertTrue(source.isArtistPage(performerFromSearch))
    }

    @Test
    fun `a search lists no Server Playlists row and a query with separators reaches the server whole`() = runBlocking<Unit> {
        fake.playlists = listOf("p1" to "Evening")
        for (view in listOf(LibraryViewMode.ALBUMS, LibraryViewMode.TRACKS, LibraryViewMode.ARTISTS, LibraryViewMode.ALBUM_ARTISTS)) {
            val results = search("psalm", view)
            assertTrue("$view", results.containers().none { source.isPlaylistsContainer(it.id) })
        }
        fake.requests.clear()
        search("a&b/c?d=e", LibraryViewMode.TRACKS).completed()
        with(fake) { assertEquals("a&b/c?d=e", itemsRequests("Audio").first().param("searchTerm")) }
    }

    @Test
    fun `no match completes empty in every view`() = runBlocking<Unit> {
        for (view in listOf(LibraryViewMode.ALBUMS, LibraryViewMode.TRACKS, LibraryViewMode.ARTISTS, LibraryViewMode.ALBUM_ARTISTS)) {
            val results = search("zzz-no-match", view)
            assertEquals("$view", BrowsePageResult.Completed(0, 0), results.completed())
        }
    }

    @Test
    fun `a search that fails after its first page ends once, partial, with the rows so far`() = runBlocking<Unit> {
        fake.searchVersion = SearchVersion.V12
        fake.setSongs(psalms(4_500))
        fake.failWhen = { with(fake) { it.param("searchTerm") != null && it.startIndex() == B } }

        val results = search("psalm", LibraryViewMode.TRACKS)

        val partial = results.partial()
        assertEquals(B, partial.tracks.size)
    }

    @Test
    fun `a search whose very first ask fails ends in one error with nothing listed`() = runBlocking<Unit> {
        fake.failWhen = { with(fake) { it.param("searchTerm") != null } }

        for (view in listOf(LibraryViewMode.ALBUMS, LibraryViewMode.TRACKS, LibraryViewMode.ARTISTS, LibraryViewMode.ALBUM_ARTISTS)) {
            val results = search("psalm", view)
            val error = results.oneTerminal() as BrowsePageResult.Error
            assertFalse("$view", error.isAuthRequired)
            assertEquals("$view", emptyList<String>(), results.pageTracks().map { it.id })
        }
    }

    @Test
    fun `a song search answered with another item type is refused typed and lists nothing`() = runBlocking<Unit> {
        val stray = fake.albumJson(Album("al9", "Stray", listOf("a1")))
        fake.server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
            override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest) =
                okhttp3.mockwebserver.MockResponse().setBody("""{"Items":[$stray],"TotalRecordCount":1}""")
        }

        val results = search("psalm", LibraryViewMode.TRACKS)

        assertTrue(results.oneTerminal() is BrowsePageResult.Error)
        assertEquals(emptyList<String>(), results.pageTracks().map { it.id })
        assertEquals(emptyList<String>(), results.pageContainers().map { it.id })
    }

    // ------------------------------------------------------------ the fixed window and the probe

    /** [matches] songs titled "Psalm ...", then [others] songs that do not match "psalm". */
    private fun library(matches: Int, others: Int = 0) {
        fake.setSongs(psalms(matches) + (0 until others).map { Song("h%05d".format(it), "Hymn %05d".format(it)) })
    }

    private fun searchRequests(type: String) = fake.itemsRequests(type).filter { with(fake) { it.param("searchTerm") != null } }

    /** The request that asks the window's size: `StartIndex` three windows in. */
    private fun probes(type: String) = searchRequests(type).filter { with(fake) { it.startIndex() == 3 * B } }
    private fun pagesOf(type: String) = searchRequests(type).filter { with(fake) { it.startIndex() != 3 * B } }

    private fun assertOneCheapProbe(type: String) {
        val probe = probes(type).single()
        with(fake) {
            assertEquals("2000", probe.param("Limit"))
            assertEquals("6000", probe.param("StartIndex"))
            assertEquals("psalm", probe.param("searchTerm"))
            assertEquals("true", probe.param("Recursive"))
            assertEquals("the probe asks for no fields", "", probe.param("Fields").orEmpty())
        }
        assertEquals("the probe is the first request", probe, fake.itemsRequests(type).first())
        assertEquals("the probe reads no rows on a capped server", 0, fake.answered.first { it.first === probe }.second)
    }

    @Test
    fun `12x with fewer matches than three windows is answered by the server at the window limit on every page, whole and bounded`() = runBlocking<Unit> {
        for (matches in listOf(5_999, 4_001)) {
            fake.requests.clear()
            fake.answered.clear()
            fake.searchVersion = SearchVersion.V12
            library(matches, others = 3_000)

            val results = search("psalm", LibraryViewMode.TRACKS, pageSize = 500)

            assertEquals("$matches matches, in order, once", psalms(matches).map { it.id }, results.tracks().map { it.id })
            results.completed()
            assertOneCheapProbe("Audio")
            val pages = pagesOf("Audio")
            assertEquals("$matches: every page asks the same Limit", setOf("2000"), pages.map { with(fake) { it.param("Limit") } }.toSet())
            assertEquals("$matches: pages", (0 until matches step B).toList(), fake.starts(pages))
            assertTrue("the library listing was never swept", fake.itemsRequests("Audio").all { with(fake) { it.param("searchTerm") != null } })
            assertTrue("no response holds more than the window", fake.answered.all { it.second <= B })
        }
    }

    @Test
    fun `12x with exactly three windows of matches, or more, is matched on the device, whole`() = runBlocking<Unit> {
        for (matches in listOf(3 * B, 3 * B + 1, 3 * B + 700)) {
            fake.requests.clear()
            fake.answered.clear()
            fake.searchVersion = SearchVersion.V12
            library(matches, others = 1_000)

            val results = search("psalm", LibraryViewMode.TRACKS, pageSize = 500)

            val ids = results.tracks().map { it.id }
            assertEquals("$matches: every match, once", psalms(matches).map { it.id }.toSet(), ids.toSet())
            assertEquals("$matches: no repeat", matches, ids.size)
            assertFalse("$matches: not partial", results.last() is BrowsePageResult.PartialWithError)
            results.completed()
            assertOneCheapProbe("Audio")
            assertEquals("the probe is the only searchTerm request", 1, searchRequests("Audio").size)
            val listing = fake.itemsRequests("Audio").filter { with(fake) { it.param("searchTerm") == null } }
            assertEquals("the listing is paged at the normal size", setOf("500"), listing.map { with(fake) { it.param("Limit") } }.toSet())
            assertEquals((0 until matches + 1_000 step 500).toList(), fake.starts(listing))
            assertTrue("no response holds more than a page, bar the empty probe", fake.answered.all { it.second <= 500 })
        }
    }

    @Test
    fun `the same two paths hold for albums`() = runBlocking<Unit> {
        for ((matches, onDevice) in listOf(5_999 to false, 6_001 to true)) {
            fake.requests.clear()
            fake.answered.clear()
            fake.searchVersion = SearchVersion.V12
            fake.albums = (0 until matches).map { Album("al%05d".format(it), "Psalms %05d".format(it), listOf("a1")) } +
                (0 until 500).map { Album("hy%05d".format(it), "Hymns %05d".format(it), listOf("a3")) }

            val results = search("psalm", LibraryViewMode.ALBUMS, pageSize = 500)

            assertEquals("$matches", matches, results.containers().size)
            assertEquals("$matches", matches, results.containers().map { it.id }.toSet().size)
            results.completed()
            assertOneCheapProbe("MusicAlbum")
            val sentLimits = fake.itemsRequests("MusicAlbum").map { with(fake) { it.param("Limit") } }.toSet()
            if (onDevice) {
                assertEquals(setOf("2000", "500"), sentLimits)
                assertEquals(1, searchRequests("MusicAlbum").size)
            } else {
                assertEquals(setOf("2000"), sentLimits)
            }
        }
    }

    @Test
    fun `10_11 answers a large search uncapped, and the search is whole whichever path it takes`() = runBlocking<Unit> {
        for (matches in listOf(5_999, 6_000, 6_500, 13_000)) {
            fake.requests.clear()
            fake.searchVersion = SearchVersion.V10_11
            library(matches, others = 200)

            val results = search("psalm", LibraryViewMode.TRACKS, pageSize = 500)

            val ids = results.tracks().map { it.id }
            assertEquals("$matches: every match, once", psalms(matches).map { it.id }.toSet(), ids.toSet())
            assertEquals("$matches: no repeat", matches, ids.size)
            results.completed()
            assertTrue("$matches: one probe at 6000", probes("Audio").size == 1)
            val limits = fake.itemsRequests("Audio").map { with(fake) { it.param("Limit") } }.toSet()
            assertTrue("$matches: only the window and the normal page size are ever asked: $limits", limits.all { it == "2000" || it == "500" })
            val searchLimits = searchRequests("Audio").map { with(fake) { it.param("Limit") } }.toSet()
            assertEquals("$matches: one search Limit throughout", setOf("2000"), searchLimits)
        }
    }

    @Test
    fun `the device path pages in the view's own listing and emits each page's matches as the page arrives`() = runBlocking<Unit> {
        fake.searchVersion = SearchVersion.V12
        library(matches = 6_500, others = 3_500)
        val arrivals = mutableListOf<Pair<Int, BrowsePageResult>>()

        source.browseTracks(source.searchContainerId("psalm", LibraryViewMode.TRACKS), 500, com.voxmachinaaudio.player.network.library.BrowseSort.ServerDefault)
            .collect { arrivals += fake.requests.size to it }

        val pageArrivals = arrivals.filter { it.second is BrowsePageResult.Page }
        assertEquals("the first rows arrive after the probe and one page", 2, pageArrivals.first().first)
        assertEquals("a page is emitted per page that holds matches: 6500 matches in the first 13 pages", 13, pageArrivals.size)
        val counts = pageArrivals.map { it.first }
        assertEquals("each emission follows its own request", counts, counts.sorted().distinct())
        assertTrue("the terminal comes after the last request", arrivals.last().first == fake.requests.size)
        assertEquals("the probe and twenty pages of the 10,000-song listing", 21, fake.requests.size)
    }


    @Test
    fun `no search request ever carries Ids, on either path and in every view`() = runBlocking<Unit> {
        fake.searchVersion = SearchVersion.V12
        for (matches in listOf(40, 6_200)) {
            library(matches, others = 10)
            fake.albums = (0 until matches).map { Album("al%05d".format(it), "Psalms %05d".format(it), listOf("a1")) }
            for (view in LibraryViewMode.values().filter { it != LibraryViewMode.FOLDERS }) {
                search("psalm", view, pageSize = 500)
            }
        }
        assertEquals(emptyList<String>(), fake.searchesWithIds().map { it.path })
        assertTrue("requests were made", fake.requests.size > 10)
    }

    @Test
    fun `a probe whose answer carries no total sends the search to the device path, whole`() = runBlocking<Unit> {
        fake.declaresTotal = false
        library(30)

        val results = search("psalm", LibraryViewMode.TRACKS, pageSize = 500)

        // No total to trust: the view's own listing is paged and matched on the device, whole.
        assertEquals(psalms(30).map { it.id }, results.tracks().map { it.id })
        results.completed()
    }

    @Test
    fun `the device path matches titles by case and diacritics, as a literal, and only in the title`() = runBlocking<Unit> {
        fake.searchVersion = SearchVersion.V12
        val hits = listOf(
            Song("c1", "Cafe Noir"),
            Song("c2", "CAFE au lait"),
            Song("c3", "Un caf\u00e9 noir"),
            Song("c4", "caf\u0065\u0301 combining"),
            Song("c5", "Le Caf\u00c9"),
        )
        val misses = listOf(
            Song("m1", "Tea", album = "Cafe Sessions", artist = "Cafe Band"),
            Song("m2", "Cabaret"),
            Song("m3", "C a f e"),
        )
        // 6,000 padding matches fill the cap, so the device path is the one that answers.
        fake.setSongs(hits + misses + (0 until 6_000).map { Song("pad%05d".format(it), "Cafe pad %05d".format(it)) })

        val results = search("cafe", LibraryViewMode.TRACKS, pageSize = 500)

        val ids = results.tracks().map { it.id }.toSet()
        assertTrue("every folded hit is listed: $ids", hits.all { it.id in ids })
        assertTrue("no miss is listed", misses.none { it.id in ids })
        assertEquals(hits.size + 6_000, ids.size)
        results.completed()
    }

    @Test
    fun `a query of regex and wildcard characters is matched literally on the device`() = runBlocking<Unit> {
        fake.searchVersion = SearchVersion.V12
        fake.setSongs(
            listOf(Song("x1", "a.c (live)"), Song("x2", "abc (live)"), Song("x3", "a*c"), Song("x4", "ac")) +
                (0 until 6_000).map { Song("pad%05d".format(it), "a.c pad %05d".format(it)) },
        )

        val results = search("a.c", LibraryViewMode.TRACKS, pageSize = 500)

        val ids = results.tracks().map { it.id }.toSet()
        assertTrue("x1" in ids)
        assertTrue("a dot is not a wildcard", "x2" !in ids && "x4" !in ids)
        assertEquals(6_001, ids.size)
    }

    @Test
    fun `a device-path sweep that fails part-way ends once, partial, with the matches so far`() = runBlocking<Unit> {
        fake.searchVersion = SearchVersion.V12
        library(7_000)
        fake.failWhen = { with(fake) { it.param("searchTerm") == null && it.startIndex() == 2_000 } }

        val results = search("psalm", LibraryViewMode.TRACKS, pageSize = 500)

        val partial = results.partial()
        assertEquals(2_000, partial.tracks.size)
        assertEquals(results.pageTracks(), partial.tracks)
    }

    @Test
    fun `a probe that fails ends in one error, and no listing is asked`() = runBlocking<Unit> {
        fake.searchVersion = SearchVersion.V12
        library(30)
        fake.failWhen = { with(fake) { it.startIndex() == 3 * B } }

        for (view in listOf(LibraryViewMode.TRACKS, LibraryViewMode.ALBUMS)) {
            fake.requests.clear()
            val results = search("psalm", view, pageSize = 500)
            assertTrue("$view", results.oneTerminal() is BrowsePageResult.Error)
            assertEquals("$view: only the probe was asked", 1, fake.requests.size)
        }
    }

    @Test
    fun `a library that moves under a device-path sweep never lists a song twice and is never complete`() = runBlocking<Unit> {
        fake.searchVersion = SearchVersion.V12
        library(7_000)
        fake.servedFrom = { type, start -> if (type == "Audio" && start == 500) 499 else start }

        val results = search("psalm", LibraryViewMode.TRACKS, pageSize = 500)

        val ids = results.pageTracks().map { it.id }
        assertEquals("no repeat", ids.size, ids.toSet().size)
        assertFalse(results.any { it is BrowsePageResult.Completed })
        assertEquals(com.voxmachinaaudio.player.network.library.BROWSE_STOPPED_ITEMS_CAUSE, results.partial().cause)
    }

    @Test
    fun `a server-path search whose page boundary shifts lists no match twice and ends partial with the named stop`() = runBlocking<Unit> {
        fake.searchVersion = SearchVersion.V12
        library(4_500)
        fake.servedFrom = { type, start -> if (type == "Audio" && start == B) B - 1 else start }

        val results = search("psalm", LibraryViewMode.TRACKS, pageSize = 500)

        val ids = results.pageTracks().map { it.id }
        assertEquals("no repeat across pages", ids.size, ids.toSet().size)
        assertFalse(results.any { it is BrowsePageResult.Completed })
        assertEquals(com.voxmachinaaudio.player.network.library.BROWSE_STOPPED_ITEMS_CAUSE, results.partial().cause)
    }

    @Test
    fun `a server-path page whose total differs from the probe's ends with the named stop, never complete`() = runBlocking<Unit> {
        fake.searchVersion = SearchVersion.V12
        library(5_990, others = 500)
        // the library grew between the probe and the pages: the probe read 5,990, a later page reports 6,000
        fake.reportedTotal = { request, total -> if (with(fake) { request.startIndex() } in B until 3 * B) 6_000 else total }

        val results = search("psalm", LibraryViewMode.TRACKS, pageSize = 500)

        val ids = results.tracks().map { it.id }
        assertEquals("no repeat", ids.size, ids.toSet().size)
        assertFalse("never complete", results.any { it is BrowsePageResult.Completed })
        val partial = results.partial()
        assertEquals(com.voxmachinaaudio.player.network.library.BROWSE_STOPPED_ITEMS_CAUSE, partial.cause)
        assertEquals("the first page, whose total agreed, is kept", psalms(B).map { it.id }, ids)
    }

    @Test
    fun `a first page whose total differs from the probe's ends in one error with the named stop and nothing listed`() = runBlocking<Unit> {
        fake.searchVersion = SearchVersion.V12
        library(5_990, others = 500)
        fake.reportedTotal = { request, total -> if (with(fake) { request.startIndex() } == 3 * B) total else 6_000 }

        val results = search("psalm", LibraryViewMode.TRACKS, pageSize = 500)

        assertFalse("never complete", results.any { it is BrowsePageResult.Completed })
        assertEquals(emptyList<String>(), results.pageTracks().map { it.id })
        assertEquals(com.voxmachinaaudio.player.network.library.BROWSE_STOPPED_ITEMS_CAUSE, (results.oneTerminal() as BrowsePageResult.Error).cause)
    }

    @Test
    fun `a server that clamps Limit below the window gives a short first page, and the search falls to the device and is whole`() = runBlocking<Unit> {
        for (version in SearchVersion.values()) {
            fake.requests.clear()
            fake.answered.clear()
            fake.searchVersion = version
            fake.maxHonoredLimit = 500
            library(3_000, others = 1_000)

            val results = search("psalm", LibraryViewMode.TRACKS, pageSize = 500)

            val ids = results.pageTracks().map { it.id }
            assertEquals("$version: every match, in order, once", psalms(3_000).map { it.id }, ids)
            results.completed()
            assertEquals("$version: the first page was asked at the window", "2000", with(fake) { pagesOf("Audio").first().param("Limit") })
            assertEquals("$version: it came back short", 500, fake.answered.first { it.first === pagesOf("Audio").first() }.second)
            val listing = fake.itemsRequests("Audio").filter { with(fake) { it.param("searchTerm") == null } }
            assertTrue("$version: the device path paged the view's listing", listing.isNotEmpty())
            assertEquals(
                "$version: one emitted page per listing page that held matches, none from the abandoned page",
                6,
                results.filterIsInstance<BrowsePageResult.Page>().size,
            )
        }
    }

    // ------------------------------------------------------------ the server's own shape, pinned

    @Test
    fun `the mock server answers a 12x search as the real one does`() = runBlocking<Unit> {
        fake.searchVersion = SearchVersion.V12
        library(50)

        fun ask(start: Int, limit: Int): Pair<Int, Int> {
            val body = okhttp3.OkHttpClient().newCall(
                okhttp3.Request.Builder().url(
                    fake.server.url("/Items?searchTerm=psalm&IncludeItemTypes=Audio&Recursive=true&StartIndex=$start&Limit=$limit"),
                ).build(),
            ).execute().use { org.json.JSONObject(it.body!!.string()) }
            return body.getJSONArray("Items").length() to body.getInt("TotalRecordCount")
        }

        assertEquals("a slice of three limits is held, and its size is the total", 2 to 6, ask(0, 2))
        assertEquals(2 to 6, ask(4, 2))
        assertEquals("a start past the slice answers no rows and the same capped total", 0 to 6, ask(6, 2))
        assertEquals(0 to 6, ask(40, 2))
        assertEquals("under the cap the total is the match count", 50 to 50, ask(0, 50))
        assertEquals("a page is cut by Limit while the total stays min(N, 3 x Limit)", 20 to 50, ask(10, 20))
        fake.searchVersion = SearchVersion.V10_11
        assertEquals("10.11 is uncapped: the true total, every offset served", 2 to 50, ask(40, 2))
        assertEquals(2 to 50, ask(0, 2))
        assertEquals(10 to 50, ask(40, 20))
    }
}
