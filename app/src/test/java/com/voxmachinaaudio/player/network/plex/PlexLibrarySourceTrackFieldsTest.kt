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
import com.voxmachinaaudio.player.data.db.FakeNetworkTrackWitnessDao
import com.voxmachinaaudio.player.data.db.ServerLane
import com.voxmachinaaudio.player.network.library.BrowsePageResult
import com.voxmachinaaudio.player.network.plex.PlexLibraryServer.Song
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * What the Plex source reads from a track row: the disc from `parentIndex`, the track number from
 * `index`, the file name from the last segment of `Part.file` (either path style), the order of an
 * album's songs, and the witness stamp of every page.
 */
class PlexLibrarySourceTrackFieldsTest {

    private lateinit var h: PlexSourceHarness
    private lateinit var witnessDao: FakeNetworkTrackWitnessDao
    private val fake get() = h.fake

    @Before
    fun setUp() {
        witnessDao = FakeNetworkTrackWitnessDao()
        h = PlexSourceHarness(witnessDao = witnessDao)
        fake.musicFixture()
    }

    @After
    fun tearDown() = h.stop()

    @Test
    fun `a song carries its disc, its track number and its file name, from Tracks, an album, a playlist and a search`() = runBlocking<Unit> {
        fake.library.setSongs(
            listOf(
                Song("s1", "Binary Psalm", albumId = "al1", artistId = "ar1", disc = 2, track = 5, file = "/music/Mechanicum/Litanies/05 Binary Psalm.flac"),
                Song("s2", "No Fields", albumId = "al1", artistId = "ar1", disc = null, track = null, file = null),
            ),
        )
        fake.playlistSongs = mapOf("p1" to fake.library.songAt(0).let { listOf(it) })
        val flows = listOf(
            h.collect(h.root(LibraryViewMode.TRACKS)),
            h.collect(h.rowId(h.root(LibraryViewMode.ALBUMS), "First")),
            h.collect(h.source.searchContainerId("i", LibraryViewMode.TRACKS)),
        )
        for (results in flows) {
            val first = results.tracks().first { it.title == "Binary Psalm" }
            assertEquals(2, first.discNumber)
            assertEquals(5, first.trackNumber)
            assertEquals("05 Binary Psalm.flac", first.fileName)
            val bare = results.tracks().first { it.title == "No Fields" }
            assertNull(bare.discNumber)
            assertNull(bare.trackNumber)
            assertNull(bare.fileName)
            results.completed()
        }
        val playlist = h.collect(h.rowId("playlists", "Evening"))
        assertEquals(listOf(2), playlist.tracks().map { it.discNumber })
        assertEquals(listOf("05 Binary Psalm.flac"), playlist.tracks().map { it.fileName })
    }

    @Test
    fun `a Windows path and a POSIX path both give the last segment as the file name`() = runBlocking<Unit> {
        fake.library.setSongs(
            listOf(
                Song("w1", "Windows", file = "D:\\Music\\Band\\Album\\01 Windows Song.flac"),
                Song("p1", "Posix", file = "/volume1/music/Band/Album/02 Posix Song.flac"),
                Song("m1", "Mixed", file = "C:\\Music/Band/03 Mixed Song.flac"),
                Song("u1", "Unicode", file = "/music/Bj\u00f6rk/Vespertine/04 \u00c1tt.flac"),
            ),
        )

        val names = h.collect(h.root(LibraryViewMode.TRACKS)).tracks().associate { it.title to it.fileName }

        assertEquals("01 Windows Song.flac", names["Windows"])
        assertEquals("02 Posix Song.flac", names["Posix"])
        assertEquals("03 Mixed Song.flac", names["Mixed"])
        assertEquals("04 \u00c1tt.flac", names["Unicode"])
    }

    @Test
    fun `an album lists disc one before disc two, then track number, then title, whatever order the server sends`() = runBlocking<Unit> {
        fake.library.setSongs(
            listOf(
                Song("a", "Disc Two Track One", albumId = "al1", disc = 2, track = 1),
                Song("b", "Disc One Track Two", albumId = "al1", disc = 1, track = 2),
                Song("c", "Beta Untracked", albumId = "al1", disc = 1, track = null),
                Song("d", "Disc One Track One", albumId = "al1", disc = 1, track = 1),
                Song("e", "Alpha Untracked", albumId = "al1", disc = 1, track = null),
                Song("f", "Disc Two Track Two", albumId = "al1", disc = 2, track = 2),
            ),
        )

        val results = h.collect(h.rowId(h.root(LibraryViewMode.ALBUMS), "First"))

        assertEquals(
            listOf("Disc One Track One", "Disc One Track Two", "Alpha Untracked", "Beta Untracked", "Disc Two Track One", "Disc Two Track Two"),
            results.tracks().map { it.title },
        )
        assertEquals(listOf(1, 1, 1, 1, 2, 2), results.tracks().map { it.discNumber })
        results.completed()
        assertEquals("no sort chip on an album", emptySet<com.voxmachinaaudio.player.network.library.BrowseSort>(), h.source.clientSortCapabilities(h.rowId(h.root(LibraryViewMode.ALBUMS), "First")))
    }

    @Test
    fun `an album's order holds across pages, not only within one`() = runBlocking<Unit> {
        fake.library.setSongs((0 until 25).map { Song("s%02d".format(it), "T%02d".format(it), albumId = "al1", disc = 1 + (24 - it) / 13, track = 25 - it) })

        val results = h.collect(h.rowId(h.root(LibraryViewMode.ALBUMS), "First"), 10)

        val order = results.tracks().map { it.discNumber!! to it.trackNumber!! }
        assertEquals(order.sortedWith(compareBy({ it.first }, { it.second })), order)
        assertEquals(25, order.size)
    }

    @Test
    fun `every page of a song listing is stamped, as it arrives, and a refused row is never stamped`() = runBlocking<Unit> {
        fake.library.setSongs((0 until 25).map { Song("s%02d".format(it), "T%02d".format(it), mbid = if (it == 0) "11111111-2222-3333-4444-555555555555" else null) } + Song("nokey", "No Part Key", partKey = null))
        val stampedWhenPageArrived = mutableListOf<Int>()
        val rowsSoFar = mutableListOf<Int>()
        var rows = 0

        h.source.browseTracks(h.root(LibraryViewMode.TRACKS), 10, com.voxmachinaaudio.player.network.library.BrowseSort.ServerDefault).collect { r ->
            if (r is BrowsePageResult.Page) {
                stampedWhenPageArrived += witnessDao.touchCalls.size
                rows += r.tracks.size
                rowsSoFar += rows
            }
        }

        assertEquals("25 stamped, the keyless row refused", 25, witnessDao.touchCalls.size)
        assertEquals(25, witnessDao.touchCalls.map { it.nativeId }.toSet().size)
        assertTrue("every row stamped is a Plex row", witnessDao.touchCalls.all { it.lane == ServerLane.PLEX && it.serverId == h.serverId })
        assertTrue("page k is stamped by the time page k+1 arrives: $stampedWhenPageArrived vs $rowsSoFar", stampedWhenPageArrived.drop(1).zip(rowsSoFar).all { (stamped, previousRows) -> stamped >= previousRows })
        assertEquals("11111111-2222-3333-4444-555555555555", witnessDao.touchCalls.first { it.nativeId == "s00" }.mbid)
        assertEquals("file.flac", witnessDao.touchCalls.first { it.nativeId == "s00" }.locatorBasename)
    }

    @Test
    fun `the album, playlist and search branches stamp every page too, and a container root never stamps`() = runBlocking<Unit> {
        fake.library.setSongs(
            (0 until 25).map { Song("s%02d".format(it), "T%02d".format(it), albumId = "al1") } +
                (0 until 25).map { Song("q%02d".format(it), "Q%02d".format(it), albumId = "al2") },
        )
        fake.playlists = listOf("p1" to "Evening")
        fake.playlistSongs = mapOf("p1" to (0 until 25).map { Song("l%02d".format(it), "L%02d".format(it)) })

        h.collect(h.root(LibraryViewMode.ALBUMS)).completed()
        h.collect(h.root(LibraryViewMode.ALBUM_ARTISTS)).completed()
        assertTrue("container roots never stamp", witnessDao.touchCalls.isEmpty())

        h.collect(h.rowId(h.root(LibraryViewMode.ALBUMS), "First"), 10).completed()
        assertEquals(25, witnessDao.touchCalls.size)
        h.collect(h.rowId("playlists", "Evening"), 10).completed()
        assertEquals(50, witnessDao.touchCalls.size)
        h.collect(h.source.searchContainerId("Q", LibraryViewMode.TRACKS), 10).completed()
        assertEquals(75, witnessDao.touchCalls.size)
    }

    @Test
    fun `a row with no direct file to play is refused, and the rest of the page still lists`() = runBlocking<Unit> {
        fake.library.setSongs(listOf(Song("a", "Kept"), Song("b", "Refused", partKey = null), Song("c", "Also Kept")))

        val results = h.collect(h.root(LibraryViewMode.TRACKS))

        assertEquals(listOf("Kept", "Also Kept"), results.tracks().map { it.title })
        results.completed()
    }
}
