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
import com.voxmachinaaudio.player.network.jellyfin.JellyfinLibraryServer.Song
import com.voxmachinaaudio.player.network.library.BrowsePageResult
import com.voxmachinaaudio.player.ui.viewmodel.ContentDirectoryBrowseViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * The Jellyfin source's paging over a mock server that misbehaves: a sweep that fails part-way,
 * pages that shift under the sweep, a listing without a total, a server that repeats itself, and
 * listings longer than any fixed number of pages. Every flow ends in exactly one terminal result
 * and no listing is cut short silently.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class JellyfinLibrarySourcePagersTest {

    private lateinit var h: JellyfinSourceHarness
    private val fake get() = h.fake
    private val source get() = h.source
    private val pageSize = 10

    private fun songs(count: Int, albumId: String = "al1", artist: String = "a1") = (0 until count).map {
        Song(
            "s%03d".format(it), "Song %03d".format(it), albumId = albumId, album = "First",
            artistIds = listOf(artist), albumArtistIds = listOf(artist), track = it + 1, disc = 1,
        )
    }

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        h = JellyfinSourceHarness()
        fake.artists = listOf(Artist("a1", "Zed Performer"))
        fake.albums = (0 until 3).map { Album("al$it", "Album $it", listOf("a1")) }
        fake.setSongs(songs(25))
    }

    @After
    fun tearDown() {
        h.stop()
        Dispatchers.resetMain()
    }

    private suspend fun artistPage(): String = h.rowId(h.root(LibraryViewMode.ALBUM_ARTISTS), "Zed Performer")

    private fun isAudio(r: okhttp3.mockwebserver.RecordedRequest) = with(fake) { r.param("IncludeItemTypes") == "Audio" }
    private fun isAlbum(r: okhttp3.mockwebserver.RecordedRequest) = with(fake) { r.param("IncludeItemTypes") == "MusicAlbum" }

    // ------------------------------------------------------------ a sweep that fails part-way on an artist page

    @Test
    fun `an artist page whose tracks sweep fails mid-way ends once, partial, with every album and the tracks so far`() = runBlocking<Unit> {
        val page = artistPage()
        fake.requests.clear()
        fake.failWhen = { isAudio(it) && with(fake) { it.startIndex() } >= pageSize }

        val results = h.collect(page, pageSize)

        val partial = results.partial()
        assertEquals("the albums are not wiped", listOf("Album 0", "Album 1", "Album 2"), partial.containers.map { it.title })
        assertEquals("the tracks gathered so far ride on the partial", (0 until pageSize).map { "Song %03d".format(it) }, partial.tracks.map { it.title })
        assertEquals(partial.tracks, results.pageTracks())
        assertTrue("the albums were gathered before the tracks", fake.requests.indexOfFirst(::isAlbum) < fake.requests.indexOfFirst(::isAudio))
    }

    @Test
    fun `the same failure held by the browse view model keeps the Albums tab and the tracks so far`() = runBlocking<Unit> {
        val vmPage = com.voxmachinaaudio.player.network.library.LibrarySource.DEFAULT_PAGE_SIZE
        fake.setSongs(songs(vmPage * 2 + 50))
        val page = artistPage()
        fake.failWhen = { isAudio(it) && with(fake) { it.startIndex() } >= vmPage }

        val vm = ContentDirectoryBrowseViewModel()
        vm.startBrowse(source, page)
        val state = withTimeout(30_000) { vm.browseState.first { it.isComplete || it.error != null || it.hasPartialResults } }

        assertTrue("partial, not complete: error=${state.error} complete=${state.isComplete}", state.hasPartialResults && !state.isComplete)
        assertEquals("the Albums tab is not wiped", 3, state.containers.size)
        assertEquals(vmPage, state.tracks.size)
    }

    @Test
    fun `an artist page whose tracks sweep fails at its first page still carries every album`() = runBlocking<Unit> {
        val page = artistPage()
        fake.failWhen = { isAudio(it) }

        val results = h.collect(page, pageSize)

        val partial = results.partial()
        assertEquals(listOf("Album 0", "Album 1", "Album 2"), partial.containers.map { it.title })
        assertEquals(emptyList<String>(), partial.tracks.map { it.title })
    }

    @Test
    fun `an artist page whose first sweep fails ends there, and the second sweep is never asked`() = runBlocking<Unit> {
        val page = artistPage()
        fake.requests.clear()
        fake.failWhen = { isAlbum(it) }

        val results = h.collect(page, pageSize)

        assertTrue("one terminal, an error: $results", results.oneTerminal() is BrowsePageResult.Error)
        assertEquals("no tracks sweep after a failed first sweep", 0, fake.itemsRequests("Audio").size)
    }

    @Test
    fun `a first sweep that fails after some albums ends in one partial carrying them and asks for no track`() = runBlocking<Unit> {
        fake.albums = (0 until 25).map { Album("al%02d".format(it), "Album %02d".format(it), listOf("a1")) }
        val page = artistPage()
        fake.requests.clear()
        fake.failWhen = { isAlbum(it) && with(fake) { it.startIndex() } >= pageSize }

        val results = h.collect(page, pageSize)

        val partial = results.partial()
        assertEquals((0 until pageSize).map { "Album %02d".format(it) }, partial.containers.map { it.title })
        assertEquals(0, fake.itemsRequests("Audio").size)
    }

    // ------------------------------------------------------------ a listing that shifts under the sweep

    /** The page at offset [pageSize] is served from one row earlier: one row twice, the row after the next page's end never. */
    private fun shiftSecondPageBack(type: String) {
        fake.servedFrom = { t, start -> if (t == type && start == pageSize) start - 1 else start }
    }

    @Test
    fun `a Tracks sweep whose page boundary shifts lists no song twice and ends partial, never complete`() = runBlocking<Unit> {
        shiftSecondPageBack("Audio")

        val results = h.collect(h.root(LibraryViewMode.TRACKS), pageSize)

        val partial = results.partial()
        val ids = partial.tracks.map { it.id }
        assertEquals("no duplicate", ids.size, ids.toSet().size)
        assertEquals("one song was served twice and one never: 24 of the 25 declared", 24, ids.size)
        assertEquals("the named stop, the same words every lane uses", com.voxmachinaaudio.player.network.library.BROWSE_STOPPED_ITEMS_CAUSE, partial.cause)
        assertEquals("pages carry no duplicate either", results.pageTracks().size, results.pageTracks().map { it.id }.toSet().size)
        assertFalse(results.any { it is BrowsePageResult.Completed })
    }

    @Test
    fun `an Albums sweep and the artist sweeps with a shifted boundary end partial too`() = runBlocking<Unit> {
        fake.albums = (0 until 25).map { Album("al%02d".format(it), "Album %02d".format(it), listOf("a1")) }
        fake.artists = (0 until 25).map { Artist("a%02d".format(it), "Artist %02d".format(it)) }
        shiftSecondPageBack("MusicAlbum")
        val albums = h.collect(h.root(LibraryViewMode.ALBUMS), pageSize)
        assertEquals(24, albums.partial().containers.filterNot { source.isPlaylistsContainer(it.id) }.size)
        assertEquals("no duplicate", albums.containers().map { it.id }.size, albums.containers().map { it.id }.toSet().size)

        fake.servedFrom = { t, start -> if (t == "MusicArtist" && start == pageSize) start - 1 else start }
        for (view in listOf(LibraryViewMode.ALBUM_ARTISTS, LibraryViewMode.ARTISTS)) {
            val results = h.collect(h.root(view), pageSize)
            val rows = results.partial().containers.filterNot { source.isPlaylistsContainer(it.id) }
            assertEquals("$view", 24, rows.size)
            assertEquals("$view no duplicate", rows.size, rows.map { it.id }.toSet().size)
        }
    }

    @Test
    fun `a shifted artist page ends partial with its albums and the unique tracks`() = runBlocking<Unit> {
        val page = artistPage()
        shiftSecondPageBack("Audio")

        val results = h.collect(page, pageSize)

        val partial = results.partial()
        assertEquals(3, partial.containers.size)
        assertEquals(24, partial.tracks.size)
        assertEquals(24, partial.tracks.map { it.id }.toSet().size)
    }

    @Test
    fun `with no declared total the empty page ends the sweep, and a repeated row is still listed once`() = runBlocking<Unit> {
        fake.declaresTotal = false

        val clean = h.collect(h.root(LibraryViewMode.TRACKS), pageSize)

        assertEquals(25, clean.tracks().size)
        assertEquals(25, clean.completed().totalTracks)
        assertEquals("the last asked page is the empty one", listOf(0, 10, 20, 25), fake.starts(fake.itemsRequests("Audio")))

        fake.requests.clear()
        shiftSecondPageBack("Audio")
        val shifted = h.collect(h.root(LibraryViewMode.TRACKS), pageSize)
        val ids = shifted.pageTracks().map { it.id }
        assertEquals("no duplicate", ids.size, ids.toSet().size)
        assertTrue(shifted.oneTerminal() !is BrowsePageResult.Error)
    }

    // ------------------------------------------------------------ a server that repeats itself

    @Test
    fun `a server that ignores the start index ends in the named partial with the first page, never a loop`() = runBlocking<Unit> {
        fake.honorsStartIndex = false
        fake.albums = (0 until 25).map { Album("al%02d".format(it), "Album %02d".format(it), listOf("a1")) }

        for (view in listOf(LibraryViewMode.TRACKS, LibraryViewMode.ALBUMS)) {
            fake.requests.clear()
            val results = h.collect(h.root(view), pageSize)
            val partial = results.partial()
            assertTrue("$view: ${partial.cause}", partial.cause.isNotBlank())
            assertEquals("$view: stops at the second page", 2, fake.requests.size)
            val rows = if (view == LibraryViewMode.TRACKS) partial.tracks.size else partial.containers.count { !source.isPlaylistsContainer(it.id) }
            assertEquals("$view: the first page, once", pageSize, rows)
        }
    }

    // ------------------------------------------------------------ no cap

    @Test
    fun `a listing needing more than 500 pages is not cut, in every view and on every page kind`() = runBlocking<Unit> {
        val rows = 1_010
        fake.maxPerAnswer = 2 // 505 pages of two, beyond 500
        fake.artists = (0 until rows).map { Artist("a%04d".format(it), "Artist %04d".format(it)) }
        fake.albums = (0 until rows).map { Album("al%04d".format(it), "Album %04d".format(it), listOf("a%04d".format(it))) }
        fake.setSongs(songs(rows, albumId = "al0001", artist = "a0001"))
        fake.playlists = listOf("p1" to "Long")
        fake.playlistSongs = mapOf("p1" to songs(rows))

        fun real(list: List<com.voxmachinaaudio.player.network.library.NetworkContainer>) = list.filterNot { source.isPlaylistsContainer(it.id) }

        val tracks = h.collect(h.root(LibraryViewMode.TRACKS), 500)
        assertEquals(rows, tracks.tracks().size)
        assertEquals(rows, tracks.completed().totalTracks)
        assertTrue("more than 500 requests: ${fake.itemsRequests("Audio").size}", fake.itemsRequests("Audio").size > 500)

        val albums = h.collect(h.root(LibraryViewMode.ALBUMS), 500)
        assertEquals(rows, real(albums.containers()).size)
        albums.completed()
        val albumArtists = h.collect(h.root(LibraryViewMode.ALBUM_ARTISTS), 500)
        assertEquals(rows, real(albumArtists.containers()).size)
        albumArtists.completed()
        val artists = h.collect(h.root(LibraryViewMode.ARTISTS), 500)
        assertEquals(rows, real(artists.containers()).size)
        artists.completed()

        val album = h.collect(albums.containers().first { it.title == "Album 0001" }.id, 500)
        assertEquals("one album's songs, beyond 500 pages", rows, album.tracks().size)
        album.completed()

        val artist = h.collect(albumArtists.containers().first { it.title == "Artist 0001" }.id, 500)
        assertEquals(rows, artist.tracks().size)
        assertEquals(1, artist.containers().size)
        artist.completed()

        val list = h.collect(h.collect("playlists", 500).containers().first { it.title == "Long" }.id, 500)
        assertEquals(rows, list.tracks().size)
        list.completed()
    }

    @Test
    fun `a Tracks listing over 100000 rows is not cut`() = runBlocking<Unit> {
        val total = 100_600
        fake.songTotal = total
        fake.songAt = { Song("s$it", "S$it") }
        fake.maxPerAnswer = 500

        val results = h.collect(h.root(LibraryViewMode.TRACKS), 500)

        assertEquals(total, results.completed().totalTracks)
    }

    // ------------------------------------------------------------ a playlist that repeats a track

    private fun track(id: String) = Song(id, "Title $id", albumId = "al1", track = 1, disc = 1)

    /** Plays [ids] as one playlist's entries, in order, and returns what the source made of it at [size] rows a page. */
    private suspend fun playlist(ids: List<String>, size: Int): List<BrowsePageResult> {
        fake.playlists = listOf("p1" to "Evening")
        fake.playlistSongs = mapOf("p1" to ids.map(::track))
        fake.requests.clear()
        return h.collect(h.rowId("playlists", "Evening"), size)
    }

    @Test
    fun `a playlist that repeats a track within one page keeps every repeat and completes`() = runBlocking<Unit> {
        val results = playlist(listOf("A", "B", "A", "C", "A"), size = 10)

        assertEquals(listOf("A", "B", "A", "C", "A"), results.tracks().map { it.id })
        assertEquals(5, results.completed().totalTracks)
    }

    @Test
    fun `a playlist that repeats a track across a page boundary keeps every repeat and is not a false partial`() = runBlocking<Unit> {
        val entries = listOf("A", "B", "C", "A", "D", "B", "A")
        val results = playlist(entries, size = 2)

        assertEquals(entries, results.tracks().map { it.id })
        assertEquals(entries, results.pageTracks().map { it.id })
        assertEquals(entries.size, results.completed().totalTracks)
        assertEquals("every page was asked", listOf(0, 2, 4, 6), with(fake) { fake.requests.filter { it.path!!.startsWith("/Playlists/") }.map { it.startIndex() } })
    }

    @Test
    fun `a playlist whose repeat sits first on the next page, and the last row repeats the first, completes`() = runBlocking<Unit> {
        val entries = listOf("A", "B", "B", "C", "C", "A")
        val results = playlist(entries, size = 2)

        assertEquals(entries, results.tracks().map { it.id })
        results.completed()
    }

    @Test
    fun `a playlist whose consecutive pages hold the same songs in the same order plays whole, the server's offset echo showing each page is its own`() = runBlocking<Unit> {
        val results = playlist(listOf("A", "B", "A", "B"), size = 2)

        assertEquals(listOf("A", "B", "A", "B"), results.tracks().map { it.id })
        assertEquals(listOf("A", "B", "A", "B"), results.pageTracks().map { it.id })
        assertEquals(4, results.completed().totalTracks)
        assertEquals("every page was asked", listOf(0, 2), with(fake) { fake.requests.filter { it.path!!.startsWith("/Playlists/") }.map { it.startIndex() } })
    }

    @Test
    fun `a playlist of one song repeated plays whole`() = runBlocking<Unit> {
        val results = playlist(listOf("A", "A", "A", "A"), size = 2)

        assertEquals(listOf("A", "A", "A", "A"), results.tracks().map { it.id })
        assertEquals(4, results.completed().totalTracks)
    }

    @Test
    fun `a 1000-entry playlist built as a 500-song playlist twice plays whole at 500 a page`() = runBlocking<Unit> {
        val half = (0 until 500).map { "S%03d".format(it) }
        val results = playlist(half + half, size = 500)

        assertEquals(1_000, results.tracks().size)
        assertEquals(half + half, results.pageTracks().map { it.id })
        assertEquals(1_000, results.completed().totalTracks)
        assertEquals(listOf(0, 500), with(fake) { fake.requests.filter { it.path!!.startsWith("/Playlists/") }.map { it.startIndex() } })
    }

    @Test
    fun `a playlist on a server that ignores the offset stops, partial with the same-items cause, on the page whose echo is not the offset asked`() = runBlocking<Unit> {
        fake.honorsStartIndex = false

        val results = playlist(listOf("A", "B", "C", "D"), size = 2)

        val partial = results.partial()
        assertEquals(listOf("A", "B"), partial.tracks.map { it.id })
        assertEquals(SAME_ITEMS_SENTENCE, partial.cause)
        assertEquals("two asks, then it stops", 2, fake.requests.count { it.path!!.startsWith("/Playlists/") })
    }

    @Test
    fun `a playlist on a server that echoes the offset asked, omits the total and serves from the first row every time ends partial with the same-items cause, never a loop`() = runBlocking<Unit> {
        fake.servedFrom = { _, _ -> 0 }
        fake.declaresTotal = false

        val results = withTimeout(10_000) { playlist(listOf("A", "B", "C", "D", "E", "F"), size = 2) }

        val partial = results.partial()
        assertEquals(listOf("A", "B"), partial.tracks.map { it.id })
        assertEquals(SAME_ITEMS_SENTENCE, partial.cause)
        assertEquals("two asks, then it stops", 2, fake.requests.count { it.path!!.startsWith("/Playlists/") })
    }

    @Test
    fun `a playlist on a server that omits the total and echoes an offset other than the one asked ends partial with the same-items cause`() = runBlocking<Unit> {
        fake.honorsStartIndex = false
        fake.declaresTotal = false

        val results = withTimeout(10_000) { playlist(listOf("A", "B", "C", "D", "E", "F"), size = 2) }

        assertEquals(listOf("A", "B"), results.partial().tracks.map { it.id })
        assertEquals(SAME_ITEMS_SENTENCE, results.partial().cause)
        assertEquals("two asks, then it stops", 2, fake.requests.count { it.path!!.startsWith("/Playlists/") })
    }

    @Test
    fun `a playlist that repeats itself whole, with a declared total and an honest offset echo, still plays whole`() = runBlocking<Unit> {
        val entries = listOf("A", "B") + listOf("A", "B") + listOf("A", "B")
        val results = withTimeout(10_000) { playlist(entries, size = 2) }

        assertEquals(entries, results.tracks().map { it.id })
        assertEquals(entries.size, results.completed().totalTracks)
        assertEquals("every page was asked, once", listOf(0, 2, 4), with(fake) { fake.requests.filter { it.path!!.startsWith("/Playlists/") }.map { it.startIndex() } })
    }

    @Test
    fun `a server that omits the offset echo falls back to the identical-page guard, and a repeating playlist ends partial`() = runBlocking<Unit> {
        fake.echoesStartIndex = false

        val results = playlist(listOf("A", "B", "A", "B"), size = 2)

        val partial = results.partial()
        assertEquals("the first page only, gathered before the repeat is refused", listOf("A", "B"), partial.tracks.map { it.id })
        assertEquals(SAME_ITEMS_SENTENCE, partial.cause)
    }

    @Test
    fun `a server that omits the echo and ignores the offset still stops on its repeated first page`() = runBlocking<Unit> {
        fake.echoesStartIndex = false
        fake.honorsStartIndex = false

        val results = playlist(listOf("A", "B", "C", "D"), size = 2)

        assertEquals(listOf("A", "B"), results.partial().tracks.map { it.id })
        assertEquals(SAME_ITEMS_SENTENCE, results.partial().cause)
        assertEquals("two asks, then it stops", 2, fake.requests.count { it.path!!.startsWith("/Playlists/") })
    }

    @Test
    fun `a server that omits the echo still plays a playlist whose pages differ whole`() = runBlocking<Unit> {
        fake.echoesStartIndex = false

        val results = playlist(listOf("A", "B", "C", "A", "B", "D"), size = 3)

        assertEquals(listOf("A", "B", "C", "A", "B", "D"), results.tracks().map { it.id })
        results.completed()
    }
}

/** The one sentence a browse ends with when the server sends the same items twice. */
private const val SAME_ITEMS_SENTENCE = "The server sent the same items twice; the items gathered so far are shown."
