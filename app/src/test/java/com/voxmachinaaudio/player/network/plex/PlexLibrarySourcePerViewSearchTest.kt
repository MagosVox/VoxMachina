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

import com.voxmachinaaudio.player.data.LibraryViewMode
import com.voxmachinaaudio.player.network.library.BROWSE_STOPPED_ITEMS_CAUSE
import com.voxmachinaaudio.player.network.library.BrowsePageResult
import com.voxmachinaaudio.player.network.library.BrowseSort
import com.voxmachinaaudio.player.network.plex.PlexLibraryServer.Album
import com.voxmachinaaudio.player.network.plex.PlexLibraryServer.Artist
import com.voxmachinaaudio.player.network.plex.PlexLibraryServer.Song
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Search from each Plex view over a mock server: each view searches what it lists, by asking the
 * section's own listing for that kind with a title filter, and pages the answer to completion.
 * The hub search is never asked.
 */
class PlexLibrarySourcePerViewSearchTest {

    private lateinit var h: PlexSourceHarness
    private val fake get() = h.fake
    private val source get() = h.source
    private val pageSize = 10

    @Before
    fun setUp() {
        h = PlexSourceHarness()
        fake.library.artists = listOf(Artist("ar1", "Psalm Choir"), Artist("ar3", "Other Band"))
        fake.library.albums = listOf(
            Album("al1", "Psalms One", "ar1", "Psalm Choir"),
            Album("al2", "Hymns", "ar3", "Other Band"),
            Album("al3", "Psalms Two", "ar1", "Psalm Choir"),
        )
        fake.library.setSongs(psalms(5) + listOf(Song("o1", "Hymn")))
    }

    @After
    fun tearDown() = h.stop()

    private fun psalms(count: Int, from: Int = 0) =
        (from until from + count).map { Song("p%04d".format(it), "Psalm %04d".format(it)) }

    private suspend fun search(query: String, view: LibraryViewMode, size: Int = pageSize) =
        h.collect(source.searchContainerId(query, view), size)

    private fun List<com.voxmachinaaudio.player.network.library.NetworkContainer>.rows() = filterNot { source.isPlaylistsContainer(it.id) }

    // ------------------------------------------------------------ each view searches what it lists

    @Test
    fun `Albums searches albums, Tracks songs, Album Artists artists, each by the section listing's own type and title`() = runBlocking<Unit> {
        val albums = search("psalm", LibraryViewMode.ALBUMS)
        assertEquals(listOf("Psalms One", "Psalms Two"), albums.containers().map { it.title })
        assertEquals(emptyList<String>(), albums.tracks().map { it.id })
        albums.completed()
        assertEquals("psalm", fake.allRequests("9", section = "1").first().param("title"))

        val tracks = search("psalm", LibraryViewMode.TRACKS)
        assertEquals((0 until 5).map { "Psalm %04d".format(it) }, tracks.tracks().map { it.title })
        assertEquals(emptyList<String>(), tracks.containers().map { it.title })
        tracks.completed()
        assertEquals("psalm", fake.allRequests("10", section = "1").first().param("title"))

        val artists = search("psalm", LibraryViewMode.ALBUM_ARTISTS)
        assertEquals(listOf("Psalm Choir"), artists.containers().map { it.title })
        artists.completed()
        assertEquals("psalm", fake.allRequests("8", section = "1").first().param("title"))
    }

    @Test
    fun `no search request ever reaches the hub search, the leaves shortcut or an artist-scoped filter`() = runBlocking<Unit> {
        for (view in listOf(LibraryViewMode.ALBUMS, LibraryViewMode.ALBUM_ARTISTS, LibraryViewMode.TRACKS)) search("psalm", view)
        search("psalm", LibraryViewMode.TRACKS)
        assertEquals(emptyList<String>(), fake.forbiddenRequests().map { it.path })
        assertTrue("every request was a section listing", fake.requests.all { it.pathOnly().startsWith("/library/sections") })
    }

    @Test
    fun `a search result row opens the page its view's own row opens`() = runBlocking<Unit> {
        val fromRoot = h.rowId(h.root(LibraryViewMode.ALBUM_ARTISTS), "Psalm Choir")
        val fromSearch = search("psalm", LibraryViewMode.ALBUM_ARTISTS).containers().single().id
        assertEquals(fromRoot, fromSearch)
        assertTrue(source.isArtistPage(fromSearch))
        val albumFromRoot = h.rowId(h.root(LibraryViewMode.ALBUMS), "Psalms Two")
        assertEquals(albumFromRoot, search("two", LibraryViewMode.ALBUMS).containers().single().id)
    }

    @Test
    fun `a search lists no Server Playlists row, and a query with separators reaches the server whole`() = runBlocking<Unit> {
        fake.playlists = listOf("p1" to "Evening")
        for (view in listOf(LibraryViewMode.ALBUMS, LibraryViewMode.TRACKS, LibraryViewMode.ALBUM_ARTISTS)) {
            assertTrue("$view", search("psalm", view).containers().none { source.isPlaylistsContainer(it.id) })
        }
        fake.requests.clear()
        search("a&b/c?d=e", LibraryViewMode.TRACKS).completed()
        assertEquals("a&b/c?d=e", fake.allRequests("10").first().param("title"))
    }

    @Test
    fun `no match completes empty in every view`() = runBlocking<Unit> {
        for (view in listOf(LibraryViewMode.ALBUMS, LibraryViewMode.ALBUM_ARTISTS, LibraryViewMode.TRACKS)) {
            val results = search("zzz", view)
            assertEquals("$view", 0, results.tracks().size + results.containers().size)
            results.completed()
        }
    }

    // ------------------------------------------------------------ complete: paged to the end

    @Test
    fun `a search with more matches than a page is paged to completion in every view`() = runBlocking<Unit> {
        fake.library.setSongs(psalms(47) + listOf(Song("o1", "Hymn")))
        fake.library.albums = (0 until 47).map { Album("al%02d".format(it), "Psalms %02d".format(it), "ar1", "Psalm Choir") } + Album("alx", "Hymns", "ar3", "Other Band")
        fake.library.artists = (0 until 47).map { Artist("ar%02d".format(it), "Psalm Choir %02d".format(it)) } + Artist("arx", "Other")

        val tracks = search("psalm", LibraryViewMode.TRACKS)
        assertEquals(47, tracks.tracks().size)
        assertEquals(47, tracks.completed().totalTracks)
        assertEquals(listOf(0, 10, 20, 30, 40), fake.starts(fake.allRequests("10")))

        val albums = search("psalm", LibraryViewMode.ALBUMS)
        assertEquals(47, albums.containers().size)
        albums.completed()
        val artists = search("psalm", LibraryViewMode.ALBUM_ARTISTS)
        assertEquals(47, artists.containers().size)
        artists.completed()
    }

    @Test
    fun `a search needing more than 500 pages is not cut`() = runBlocking<Unit> {
        fake.library.setSongs(psalms(1_010))
        fake.maxPerAnswer = 2

        val results = search("psalm", LibraryViewMode.TRACKS, 500)

        assertEquals(1_010, results.tracks().size)
        results.completed()
        assertTrue(fake.allRequests("10").size > 500)
    }

    @Test
    fun `a search that fails after its first page ends once, partial, with the rows so far`() = runBlocking<Unit> {
        fake.library.setSongs(psalms(25))
        fake.failWhen = { it.param("title") != null && it.startOffset() >= pageSize }

        val results = search("psalm", LibraryViewMode.TRACKS)

        val partial = results.partial()
        assertEquals(pageSize, partial.tracks.size)
    }

    @Test
    fun `a search whose very first ask fails ends in one error with nothing listed`() = runBlocking<Unit> {
        fake.failWhen = { it.param("title") != null }

        val results = search("psalm", LibraryViewMode.ALBUMS)

        assertTrue(results.oneTerminal() is BrowsePageResult.Error)
        assertEquals(0, results.pageContainers().size + results.pageTracks().size)
    }

    @Test
    fun `a search whose page boundary shifts lists no match twice and ends partial with the named stop`() = runBlocking<Unit> {
        fake.library.setSongs(psalms(25))
        fake.servedFrom = { _, start -> if (start == pageSize) start - 1 else start }

        val results = search("psalm", LibraryViewMode.TRACKS)

        val partial = results.partial()
        assertEquals(24, partial.tracks.size)
        assertEquals(24, partial.tracks.map { it.id }.toSet().size)
        assertEquals(BROWSE_STOPPED_ITEMS_CAUSE, partial.cause)
    }

    @Test
    fun `a search with no declared total ends on the empty page`() = runBlocking<Unit> {
        fake.declaresTotal = false
        fake.library.setSongs(psalms(25))

        val results = search("psalm", LibraryViewMode.TRACKS)

        assertEquals(25, results.tracks().size)
        results.completed()
        assertEquals(listOf(0, 10, 20, 25), fake.starts(fake.allRequests("10")))
    }

    // ------------------------------------------------------------ several music sections

    @Test
    fun `with several music sections a search asks each section's listing and lists the matches of all, once`() = runBlocking<Unit> {
        fake.secondSection()
        fake.libraries.getValue("2").setSongs(listOf(Song("g1", "Psalm Live", albumId = "al9", artistId = "ar9"), Song("g2", "Encore", albumId = "al9", artistId = "ar9")))
        fake.libraries.getValue("2").albums = listOf(Album("al9", "Psalm Gigs", "ar9", "Gig Band"))
        fake.libraries.getValue("2").artists = listOf(Artist("ar9", "Psalm Band"))

        val tracks = search("psalm", LibraryViewMode.TRACKS)
        assertEquals(((0 until 5).map { "Psalm %04d".format(it) } + "Psalm Live").toSet(), tracks.tracks().map { it.title }.toSet())
        assertEquals("no match listed twice", 6, tracks.tracks().size)
        tracks.completed()
        assertTrue("section 1 asked", fake.allRequests("10", section = "1").isNotEmpty())
        assertTrue("section 2 asked", fake.allRequests("10", section = "2").isNotEmpty())
        assertTrue("the movie section never asked", fake.requests.none { it.pathOnly().startsWith("/library/sections/9") })

        val albums = search("psalm", LibraryViewMode.ALBUMS)
        assertEquals(setOf("Psalms One", "Psalms Two", "Psalm Gigs"), albums.containers().map { it.title }.toSet())
        albums.completed()
        val artists = search("psalm", LibraryViewMode.ALBUM_ARTISTS)
        assertEquals(setOf("Psalm Choir", "Psalm Band"), artists.containers().map { it.title }.toSet())
        artists.completed()
    }

    // ------------------------------------------------------------ the display rulings

    @Test
    fun `song and artist searches are gathered in title order, an album search is not, and every search sorts on the phone`() {
        assertEquals(BrowseSort.TITLE, source.gatheredSort(source.searchContainerId("q", LibraryViewMode.TRACKS)))
        assertEquals(BrowseSort.TITLE, source.gatheredSort(source.searchContainerId("q", LibraryViewMode.ALBUM_ARTISTS)))
        assertEquals(null, source.gatheredSort(source.searchContainerId("q", LibraryViewMode.ALBUMS)))
        for (view in listOf(LibraryViewMode.ALBUMS, LibraryViewMode.ALBUM_ARTISTS, LibraryViewMode.TRACKS)) {
            val id = source.searchContainerId("q", view)
            assertEquals("server tier of $id", emptySet<BrowseSort>(), source.sortCapabilities(id))
            assertTrue("client tier of $id", BrowseSort.TITLE in source.clientSortCapabilities(id))
            assertFalse(source.isArtistPage(id))
        }
        assertEquals(BrowseSort.TITLE, source.defaultClientSort(source.searchContainerId("q", LibraryViewMode.ALBUMS)))
    }
}
