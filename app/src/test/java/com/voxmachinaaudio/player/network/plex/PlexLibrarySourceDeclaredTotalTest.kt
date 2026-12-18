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
import com.voxmachinaaudio.player.network.plex.PlexLibraryServer.Album
import com.voxmachinaaudio.player.network.plex.PlexLibraryServer.Artist
import com.voxmachinaaudio.player.network.plex.PlexLibraryServer.Song
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * What the Plex source asks and how it reads the answers' totals: the container window sent as headers,
 * a total declared on an early page and remembered, a first page that declares nothing, and a playlist
 * whose rows are keyed by their own entry id.
 */
class PlexLibrarySourceDeclaredTotalTest {

    private lateinit var h: PlexSourceHarness
    private val fake get() = h.fake
    private val pageSize = 10

    private fun songs(count: Int) = (0 until count).map {
        Song("s%04d".format(it), "Song %04d".format(it), albumId = "al0", album = "Album 0", artistId = "ar1", track = it + 1, disc = 1)
    }

    @Before
    fun setUp() {
        h = PlexSourceHarness()
        fake.library.artists = listOf(Artist("ar1", "Zed Performer"))
        fake.library.albums = listOf(Album("al0", "Album 0", "ar1", "Zed Performer"))
        fake.library.setSongs(songs(25))
    }

    @After
    fun tearDown() = h.stop()

    // ------------------------------------------------------------ the container window rides in headers

    @Test
    fun `every paged request carries its start and size as headers, the same as the query's`() = runBlocking<Unit> {
        fake.playlists = listOf("p1" to "Evening")
        fake.playlistSongs = mapOf("p1" to songs(12))
        h.collect(h.root(LibraryViewMode.TRACKS), pageSize).completed()
        h.collect(h.root(LibraryViewMode.ALBUMS), pageSize).completed()
        h.collect(PlexLibrarySource.ALBUM_PREFIX + "al0", pageSize).completed()
        h.collect(PlexLibrarySource.ARTIST_PREFIX + "ar1", pageSize).completed()
        h.collect(h.rowId("playlists", "Evening"), pageSize).completed()

        val paged = fake.requests.filter { it.pathOnly() != "/library/sections" && it.pathOnly() != "/playlists" }
        assertTrue("paged requests were made", paged.size >= 8)
        for (r in paged) {
            assertNotNull("start header on ${r.path}", r.getHeader("X-Plex-Container-Start"))
            assertEquals("size header on ${r.path}", pageSize.toString(), r.getHeader("X-Plex-Container-Size"))
            assertEquals("the query agrees: ${r.path}", r.getHeader("X-Plex-Container-Start"), r.requestUrl!!.queryParameter("X-Plex-Container-Start"))
            assertEquals("the query agrees: ${r.path}", r.getHeader("X-Plex-Container-Size"), r.requestUrl!!.queryParameter("X-Plex-Container-Size"))
        }
        assertEquals(listOf("0", "10", "20"), fake.allRequests("10").map { it.getHeader("X-Plex-Container-Start") })
    }

    // ------------------------------------------------------------ a declared total is remembered

    @Test
    fun `a total declared on earlier pages holds when the empty last page omits it, and a short count ends partial`() = runBlocking<Unit> {
        fake.reportedTotal = { r, total -> if (r.requestUrl!!.queryParameter("type") == "10") total + 5 else total }
        fake.omitsTotalOnEmptyPage = true

        val results = h.collect(h.root(LibraryViewMode.TRACKS), pageSize)

        val partial = results.partial()
        assertEquals(25, partial.tracks.size)
        assertEquals(BROWSE_STOPPED_ITEMS_CAUSE, partial.cause)
        assertFalse(results.any { it is BrowsePageResult.Completed })
        assertEquals("the empty page was the last asked", listOf(0, 10, 20, 25), fake.starts(fake.allRequests("10")))
    }

    @Test
    fun `an empty last page that omits the total after pages that declared the whole of it completes`() = runBlocking<Unit> {
        fake.library.setSongs(songs(20))
        fake.omitsTotalOnEmptyPage = true

        val results = h.collect(h.root(LibraryViewMode.TRACKS), pageSize)

        assertEquals(20, results.tracks().size)
        assertEquals(20, results.completed().totalTracks)
    }

    @Test
    fun `an Albums sweep remembers its declared total across pages the same way`() = runBlocking<Unit> {
        fake.library.albums = (0 until 25).map { Album("al%02d".format(it), "Album %02d".format(it), "ar1", "Zed Performer") }
        fake.reportedTotal = { r, total -> if (r.requestUrl!!.queryParameter("type") == "9") total + 3 else total }
        fake.omitsTotalOnEmptyPage = true

        val results = h.collect(h.root(LibraryViewMode.ALBUMS), pageSize)

        assertEquals(BROWSE_STOPPED_ITEMS_CAUSE, results.partial().cause)
    }

    @Test
    fun `a first page with no total and no offset that holds fewer rows than asked completes at once`() = runBlocking<Unit> {
        fake.declaresTotal = false
        fake.echoesOffset = false
        fake.library.setSongs(songs(7))

        val results = h.collect(h.root(LibraryViewMode.TRACKS), pageSize)

        assertEquals(7, results.tracks().size)
        assertEquals(7, results.completed().totalTracks)
        assertEquals("one request, no empty page after it", 1, fake.allRequests("10").size)
    }

    @Test
    fun `a first page with no total and no offset that fills the page is followed to the empty page`() = runBlocking<Unit> {
        fake.declaresTotal = false
        fake.echoesOffset = false

        val results = h.collect(h.root(LibraryViewMode.TRACKS), pageSize)

        assertEquals(25, results.completed().totalTracks)
        assertEquals(listOf(0, 10, 20, 25), fake.starts(fake.allRequests("10")))
    }

    // ------------------------------------------------------------ playlist rows keyed by their own entry id

    @Test
    fun `a playlist page boundary that shifts repeats an entry id and ends in the named stop`() = runBlocking<Unit> {
        fake.playlists = listOf("p1" to "Evening")
        fake.playlistSongs = mapOf("p1" to songs(25))
        fake.servedFrom = { path, start -> if (path.endsWith("/items") && start == pageSize) start - 1 else start }

        val results = h.collect(h.rowId("playlists", "Evening"), pageSize)

        val partial = results.partial()
        assertEquals(BROWSE_STOPPED_ITEMS_CAUSE, partial.cause)
        assertEquals("no entry listed twice, one never served", 24, partial.tracks.size)
        assertEquals(partial.tracks.size, partial.tracks.map { it.title }.toSet().size)
        assertFalse(results.any { it is BrowsePageResult.Completed })
    }

    @Test
    fun `one track held twice in a playlist under two entry ids is listed twice and the playlist completes`() = runBlocking<Unit> {
        val twice = songs(3) + songs(1)
        fake.playlists = listOf("p1" to "Evening")
        fake.playlistSongs = mapOf("p1" to twice)

        val results = h.collect(h.rowId("playlists", "Evening"), 2)

        assertEquals(listOf("s0000", "s0001", "s0002", "s0000"), results.tracks().map { it.id })
        assertEquals(4, results.completed().totalTracks)
    }

    @Test
    fun `a track keeps its own catalogue id in a playlist, whatever the entry id`() = runBlocking<Unit> {
        fake.playlists = listOf("p1" to "Evening")
        fake.playlistSongs = mapOf("p1" to songs(2))
        fake.playlistItemIdAt = { _, pos -> "entry-$pos" }

        val ids = h.collect(h.rowId("playlists", "Evening"), pageSize).tracks().map { it.id }

        assertEquals(listOf("s0000", "s0001"), ids)
    }
}
