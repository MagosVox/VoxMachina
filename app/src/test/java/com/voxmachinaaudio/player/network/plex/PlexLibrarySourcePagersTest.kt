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
import com.voxmachinaaudio.player.network.library.BROWSE_SAME_ITEMS_CAUSE
import com.voxmachinaaudio.player.network.library.BROWSE_STOPPED_ITEMS_CAUSE
import com.voxmachinaaudio.player.network.library.BrowsePageResult
import com.voxmachinaaudio.player.network.library.LibrarySource
import com.voxmachinaaudio.player.network.library.NetworkContainer
import com.voxmachinaaudio.player.network.plex.PlexLibraryServer.Album
import com.voxmachinaaudio.player.network.plex.PlexLibraryServer.Artist
import com.voxmachinaaudio.player.network.plex.PlexLibraryServer.Song
import com.voxmachinaaudio.player.ui.viewmodel.ContentDirectoryBrowseViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * The Plex source's paging over a mock server that misbehaves: a sweep that fails part-way,
 * pages that shift under the sweep, a listing without a total, a server that repeats itself, and
 * listings longer than any fixed number of pages. Every flow ends in exactly one terminal result
 * and no listing is cut short silently.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PlexLibrarySourcePagersTest {

    private lateinit var h: PlexSourceHarness
    private val fake get() = h.fake
    private val source get() = h.source
    private val pageSize = 10

    private fun songs(count: Int, albumId: String = "al1", artistId: String = "ar1") = (0 until count).map {
        Song("s%04d".format(it), "Song %04d".format(it), albumId = albumId, album = "First", artistId = artistId, track = it + 1, disc = 1)
    }

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        h = PlexSourceHarness()
        fake.library.artists = listOf(Artist("ar1", "Zed Performer"))
        fake.library.albums = (0 until 3).map { Album("al$it", "Album $it", "ar1", "Zed Performer") }
        fake.library.setSongs(songs(25, albumId = "al0"))
    }

    @After
    fun tearDown() {
        h.stop()
        Dispatchers.resetMain()
    }

    private suspend fun artistPage(): String = h.rowId(h.root(LibraryViewMode.ALBUM_ARTISTS), "Zed Performer")

    private fun List<NetworkContainer>.rows() = filterNot { source.isPlaylistsContainer(it.id) }

    private fun isAlbumListing(r: RecordedRequest) = r.pathOnly().endsWith("/children") && r.pathOnly().contains("ar1")
    private fun isTrackListing(r: RecordedRequest) = r.pathOnly().endsWith("/children") && !r.pathOnly().contains("ar1")

    // ------------------------------------------------------------ a sweep that fails part-way on an artist page

    @Test
    fun `an artist page whose second sweep fails mid-way ends once, partial, with every album and the tracks so far`() = runBlocking<Unit> {
        fake.library.setSongs(songs(25, albumId = "al0") + songs(3, albumId = "al1").map { it.copy(id = "t${it.id}") })
        val page = artistPage()
        fake.requests.clear()
        fake.failWhen = { it.pathOnly().contains("al1") && it.pathOnly().endsWith("/children") }

        val results = h.collect(page, pageSize)

        val partial = results.partial()
        assertEquals("the albums are not wiped", listOf("Album 0", "Album 1", "Album 2"), partial.containers.map { it.title })
        assertEquals("the first album's songs ride on the partial", (0 until 25).map { "Song %04d".format(it) }, partial.tracks.map { it.title })
        assertEquals(partial.tracks, results.pageTracks())
        assertTrue(
            "the albums were gathered before the tracks",
            fake.requests.indexOfFirst(::isAlbumListing) < fake.requests.indexOfFirst(::isTrackListing),
        )
        assertEquals("one terminal only", 1, results.count { it !is BrowsePageResult.Page })
    }

    @Test
    fun `the same failure held by the browse view model keeps the Albums tab and the tracks so far`() = runBlocking<Unit> {
        val vmPage = LibrarySource.DEFAULT_PAGE_SIZE
        fake.library.setSongs(songs(vmPage * 2 + 50, albumId = "al0"))
        val page = artistPage()
        fake.failWhen = { isTrackListing(it) && it.startOffset() >= vmPage }

        val vm = ContentDirectoryBrowseViewModel()
        vm.startBrowse(source, page)
        val state = withTimeout(30_000) { vm.browseState.first { it.isComplete || it.error != null || it.hasPartialResults } }

        assertTrue("partial, not complete: error=${state.error} complete=${state.isComplete}", state.hasPartialResults && !state.isComplete)
        assertEquals("the Albums tab is not wiped", 3, state.containers.size)
        assertEquals(vmPage, state.tracks.size)
    }

    @Test
    fun `an artist page whose songs fail at their first page still carries every album`() = runBlocking<Unit> {
        val page = artistPage()
        fake.failWhen = { isTrackListing(it) }

        val results = h.collect(page, pageSize)

        val partial = results.partial()
        assertEquals(listOf("Album 0", "Album 1", "Album 2"), partial.containers.map { it.title })
        assertEquals(emptyList<String>(), partial.tracks.map { it.title })
    }

    @Test
    fun `an artist page whose albums sweep fails first ends there, and no album's songs are asked`() = runBlocking<Unit> {
        val page = artistPage()
        fake.requests.clear()
        fake.failWhen = { isAlbumListing(it) }

        val results = h.collect(page, pageSize)

        assertTrue("one terminal, an error: $results", results.oneTerminal() is BrowsePageResult.Error)
        assertEquals("no songs asked after a failed first sweep", 0, fake.requests.count(::isTrackListing))
    }

    @Test
    fun `an albums sweep that fails after some albums ends in one partial carrying them and asks for no song`() = runBlocking<Unit> {
        fake.library.albums = (0 until 25).map { Album("al%02d".format(it), "Album %02d".format(it), "ar1", "Zed Performer") }
        val page = artistPage()
        fake.requests.clear()
        fake.failWhen = { isAlbumListing(it) && it.startOffset() >= pageSize }

        val results = h.collect(page, pageSize)

        val partial = results.partial()
        assertEquals((0 until pageSize).map { "Album %02d".format(it) }, partial.containers.map { it.title })
        assertEquals(0, fake.requests.count(::isTrackListing))
    }

    // ------------------------------------------------------------ a listing that shifts under the sweep

    /** The page at offset [pageSize] is served from one row earlier: one row twice, one row never. */
    private fun shiftSecondPageBack(typeNumber: String? = null) {
        fake.servedFrom = { _, start -> if (start == pageSize) start - 1 else start }
    }

    @Test
    fun `a Tracks sweep whose page boundary shifts lists no song twice and ends partial, never complete`() = runBlocking<Unit> {
        shiftSecondPageBack()

        val results = h.collect(h.root(LibraryViewMode.TRACKS), pageSize)

        val partial = results.partial()
        val ids = partial.tracks.map { it.id }
        assertEquals("no duplicate", ids.size, ids.toSet().size)
        assertEquals("one song was served twice and one never: 24 of the 25 declared", 24, ids.size)
        assertEquals("the named stop, the same words every lane uses", BROWSE_STOPPED_ITEMS_CAUSE, partial.cause)
        assertEquals("pages carry no duplicate either", results.pageTracks().size, results.pageTracks().map { it.id }.toSet().size)
        assertFalse(results.any { it is BrowsePageResult.Completed })
    }

    @Test
    fun `an Albums sweep and the artist sweep with a shifted boundary end partial too`() = runBlocking<Unit> {
        fake.library.albums = (0 until 25).map { Album("al%02d".format(it), "Album %02d".format(it), "ar1", "Zed Performer") }
        fake.library.artists = (0 until 25).map { Artist("ar%02d".format(it), "Artist %02d".format(it)) }
        shiftSecondPageBack()

        val albums = h.collect(h.root(LibraryViewMode.ALBUMS), pageSize)
        assertEquals(24, albums.partial().containers.rows().size)
        assertEquals("no duplicate", albums.containers().size, albums.containers().map { it.id }.toSet().size)
        assertEquals(BROWSE_STOPPED_ITEMS_CAUSE, albums.partial().cause)

        val artists = h.collect(h.root(LibraryViewMode.ALBUM_ARTISTS), pageSize)
        val rows = artists.partial().containers.rows()
        assertEquals(24, rows.size)
        assertEquals("no duplicate", rows.size, rows.map { it.id }.toSet().size)
        assertEquals(BROWSE_STOPPED_ITEMS_CAUSE, artists.partial().cause)
    }

    @Test
    fun `a shifted album sweep on an artist page ends partial with the unique albums and asks for no song`() = runBlocking<Unit> {
        fake.library.albums = (0 until 25).map { Album("al%02d".format(it), "Album %02d".format(it), "ar1", "Zed Performer") }
        val page = artistPage()
        fake.requests.clear()
        shiftSecondPageBack()

        val results = h.collect(page, pageSize)

        val partial = results.partial()
        assertEquals(24, partial.containers.size)
        assertEquals(24, partial.containers.map { it.id }.toSet().size)
        assertEquals(0, fake.requests.count(::isTrackListing))
    }

    @Test
    fun `with no declared total the empty page ends the sweep, and a repeated row is still listed once`() = runBlocking<Unit> {
        fake.declaresTotal = false

        val clean = h.collect(h.root(LibraryViewMode.TRACKS), pageSize)

        assertEquals(25, clean.tracks().size)
        assertEquals(25, clean.completed().totalTracks)
        assertEquals("the last asked page is the empty one, never a short page", listOf(0, 10, 20, 25), fake.starts(fake.allRequests("10")))

        fake.requests.clear()
        shiftSecondPageBack()
        val shifted = h.collect(h.root(LibraryViewMode.TRACKS), pageSize)
        val ids = shifted.pageTracks().map { it.id }
        assertEquals("no duplicate", ids.size, ids.toSet().size)
        assertTrue(shifted.oneTerminal() !is BrowsePageResult.Error)
    }

    @Test
    fun `with no declared total an Albums sweep ends on the empty page too`() = runBlocking<Unit> {
        fake.declaresTotal = false
        fake.library.albums = (0 until 25).map { Album("al%02d".format(it), "Album %02d".format(it), "ar1", "Zed Performer") }

        val results = h.collect(h.root(LibraryViewMode.ALBUMS), pageSize)

        assertEquals(25, results.containers().rows().size)
        results.completed()
        assertEquals(listOf(0, 10, 20, 25), fake.starts(fake.allRequests("9")))
    }

    // ------------------------------------------------------------ a server that repeats itself

    @Test
    fun `a server that ignores the container start ends in the named same-items partial with the first page, never a loop`() = runBlocking<Unit> {
        fake.honorsStart = false
        fake.library.albums = (0 until 25).map { Album("al%02d".format(it), "Album %02d".format(it), "ar1", "Zed Performer") }

        for (view in listOf(LibraryViewMode.TRACKS, LibraryViewMode.ALBUMS)) {
            fake.requests.clear()
            val results = h.collect(h.root(view), pageSize)
            val partial = results.partial()
            assertEquals("$view", BROWSE_SAME_ITEMS_CAUSE, partial.cause)
            assertEquals("$view: stops at the second page", 2, fake.requests.count { it.pathOnly().endsWith("/all") })
            val rows = if (view == LibraryViewMode.TRACKS) partial.tracks.size else partial.containers.rows().size
            assertEquals("$view: the first page, once", pageSize, rows)
        }
    }

    // ------------------------------------------------------------ no cap

    @Test
    fun `an Albums sweep needing more than 500 pages of one row is not cut`() = runBlocking<Unit> {
        val rows = 510
        fake.library.albums = (0 until rows).map { Album("al%04d".format(it), "Album %04d".format(it), "ar1", "Zed Performer") }

        val results = h.collect(h.root(LibraryViewMode.ALBUMS), 1)

        assertEquals(rows, results.containers().rows().size)
        results.completed()
        assertTrue("more than 500 requests: ${fake.allRequests("9").size}", fake.allRequests("9").size > 500)
    }

    @Test
    fun `a listing needing more than 500 pages is not cut, in every view and on every page kind`() = runBlocking<Unit> {
        val rows = 1_010
        fake.maxPerAnswer = 2 // 505 pages of two, beyond 500
        fake.library.artists = (0 until rows).map { Artist("ar%04d".format(it), "Artist %04d".format(it)) }
        fake.library.albums = (0 until rows).map { Album("al%04d".format(it), "Album %04d".format(it), "ar0001", "Artist 0001") }
        fake.library.setSongs(songs(rows, albumId = "al0001", artistId = "ar0001"))
        fake.playlists = listOf("p1" to "Long")
        fake.playlistSongs = mapOf("p1" to songs(rows))

        val tracks = h.collect(h.root(LibraryViewMode.TRACKS), 500)
        assertEquals(rows, tracks.tracks().size)
        assertEquals(rows, tracks.completed().totalTracks)
        assertTrue("more than 500 requests: ${fake.allRequests("10").size}", fake.allRequests("10").size > 500)

        val albums = h.collect(h.root(LibraryViewMode.ALBUMS), 500)
        assertEquals(rows, albums.containers().rows().size)
        albums.completed()
        val artists = h.collect(h.root(LibraryViewMode.ALBUM_ARTISTS), 500)
        assertEquals(rows, artists.containers().rows().size)
        artists.completed()

        val album = h.collect(albums.containers().first { it.title == "Album 0001" }.id, 500)
        assertEquals("one album's songs, beyond 500 pages", rows, album.tracks().size)
        album.completed()

        val list = h.collect(h.collect("playlists", 500).containers().first { it.title == "Long" }.id, 500)
        assertEquals("a playlist's songs, beyond 500 pages", rows, list.tracks().size)
        list.completed()
    }

    @Test
    fun `an artist page whose albums and songs each need more than 500 pages is not cut`() = runBlocking<Unit> {
        val rows = 520
        fake.maxPerAnswer = 1
        fake.library.albums = (0 until rows).map { Album("al%04d".format(it), "Album %04d".format(it), "ar1", "Zed Performer") }
        fake.library.setSongs(songs(1, albumId = "al0000"))

        val results = h.collect(artistPage(), 500)

        assertEquals(rows, results.containers().size)
        assertEquals("one song of the first album", 1, results.tracks().size)
        assertEquals(rows, results.completed().totalContainers)
    }

    @Test
    fun `a Tracks listing over 100000 rows is not cut`() = runBlocking<Unit> {
        val total = 100_600
        fake.library.songTotal = total
        fake.library.songAt = { Song("s$it", "S$it") }
        fake.maxPerAnswer = 500

        val results = h.collect(h.root(LibraryViewMode.TRACKS), 500)

        assertEquals(total, results.completed().totalTracks)
    }

    // ------------------------------------------------------------ album and playlist songs, paged to completion

    @Test
    fun `an album of more than 500 songs lists whole and completes, where it used to stop at 500`() = runBlocking<Unit> {
        fake.library.setSongs(songs(1_203, albumId = "al0"))
        val album = h.rowId(h.root(LibraryViewMode.ALBUMS), "Album 0")

        val results = h.collect(album, 500)

        assertEquals(1_203, results.tracks().size)
        assertEquals(1_203, results.completed().totalTracks)
        assertEquals("three pages and no more: ${fake.childrenRequests().map { it.startOffset() }}", listOf(0, 500, 1000), fake.starts(fake.childrenRequests()))
    }

    @Test
    fun `a playlist of more than 500 songs keeps the server's order whole and completes`() = runBlocking<Unit> {
        val entries = songs(1_203).reversed()
        fake.playlists = listOf("p1" to "Evening")
        fake.playlistSongs = mapOf("p1" to entries)

        val results = h.collect(h.rowId("playlists", "Evening"), 500)

        assertEquals(entries.map { it.id }, results.tracks().map { it.id })
        results.completed()
    }

    @Test
    fun `an album page that comes up short of its declared total ends partial, never complete`() = runBlocking<Unit> {
        fake.library.setSongs(songs(25, albumId = "al0"))
        val album = h.rowId(h.root(LibraryViewMode.ALBUMS), "Album 0")
        fake.reportedTotal = { r, total -> if (r.pathOnly().endsWith("/children")) total + 1 else total }

        val results = h.collect(album, pageSize)

        assertEquals(25, results.partial().tracks.size)
    }

    @Test
    fun `a playlist that holds one song twice, across a page boundary, keeps both and completes`() = runBlocking<Unit> {
        val entries = songs(25) + songs(1).map { it.copy(title = "Song 0000 again") }
        fake.playlists = listOf("p1" to "Evening")
        fake.playlistSongs = mapOf("p1" to entries)

        val results = h.collect(h.rowId("playlists", "Evening"), pageSize)

        assertEquals(26, results.tracks().size)
        assertEquals(2, results.tracks().count { it.id == "s0000" })
        results.completed()
    }
}
