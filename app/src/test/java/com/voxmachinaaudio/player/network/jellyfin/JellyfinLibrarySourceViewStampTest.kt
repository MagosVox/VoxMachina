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
import com.voxmachinaaudio.player.data.db.FakeNetworkTrackWitnessDao
import com.voxmachinaaudio.player.network.jellyfin.JellyfinLibraryServer.Album
import com.voxmachinaaudio.player.network.jellyfin.JellyfinLibraryServer.Artist
import com.voxmachinaaudio.player.network.jellyfin.JellyfinLibraryServer.Song
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Which Jellyfin listings write witness stamps: every one that yields songs, one stamp per song
 * per page and no repeat for a song seen twice; none that lists albums, artists or playlists.
 */
class JellyfinLibrarySourceViewStampTest {

    private lateinit var h: JellyfinSourceHarness
    private lateinit var dao: FakeNetworkTrackWitnessDao

    @Before
    fun setUp() {
        dao = FakeNetworkTrackWitnessDao()
        h = JellyfinSourceHarness(witnessDao = dao)
        fill(h)
    }

    private fun fill(h: JellyfinSourceHarness) {
        h.fake.artists = listOf(Artist("a1", "Zed Performer"))
        h.fake.albums = listOf(Album("al1", "First", listOf("a1")))
        h.fake.setSongs(
            (0 until 25).map {
                Song("s$it", "Psalm %02d".format(it), albumId = "al1", album = "First", artistIds = listOf("a1"), albumArtistIds = listOf("a1"), disc = 1, track = it + 1, path = "A/B/%02d Psalm.flac".format(it))
            },
        )
        h.fake.playlists = listOf("p1" to "Evening")
    }

    @After
    fun tearDown() = h.stop()

    /** Runs [browse] against a fresh library and store, so a song already stamped by an earlier listing cannot hide a missing stamp. */
    private fun stampsOf(browse: suspend JellyfinSourceHarness.() -> Unit): List<String> {
        h.stop()
        dao = FakeNetworkTrackWitnessDao()
        h = JellyfinSourceHarness(witnessDao = dao)
        fill(h)
        runBlocking { h.browse() }
        return dao.touchCalls.map { it.nativeId }
    }

    private val allIds = (0 until 25).map { "s$it" }

    @Test
    fun `the Tracks root stamps every song once, with the file name as the locator`() {
        assertEquals(allIds, stampsOf { collect(root(LibraryViewMode.TRACKS), 10).completed() })
        assertEquals("00 Psalm.flac", dao.touchCalls.first().locatorBasename)
    }

    @Test
    fun `an artist page stamps its songs once, not its albums`() {
        assertEquals(allIds, stampsOf { collect(rowId(root(LibraryViewMode.ALBUM_ARTISTS), "Zed Performer"), 10).completed() })
    }

    @Test
    fun `an album and a song search stamp their songs once, the window probe stamps nothing`() {
        assertEquals(allIds, stampsOf { collect(rowId(root(LibraryViewMode.ALBUMS), "First"), 10).completed() })
        assertEquals(allIds, stampsOf { collect(source.searchContainerId("psalm", LibraryViewMode.TRACKS), 10).completed() })
    }

    @Test
    fun `a song served twice by a shifting listing is stamped once`() = runBlocking<Unit> {
        h.fake.servedFrom = { type, start -> if (type == "Audio" && start == 10) 9 else start }

        h.collect(h.root(LibraryViewMode.TRACKS), 10)

        val ids = dao.touchCalls.map { it.nativeId }
        assertEquals(ids.size, ids.toSet().size)
        assertEquals(24, ids.size)
    }

    @Test
    fun `a folder listing stamps its songs once and its folders never, and a folder's subtree stamps its songs once`() {
        fun tree(h: JellyfinSourceHarness) {
            h.fake.tree = mapOf(
                "f1" to listOf(
                    JellyfinLibraryServer.Dir("f2", "Inner"),
                    JellyfinLibraryServer.Leaf(Song("s0", "Psalm 00", path = "A/B/00 Psalm.flac")),
                    JellyfinLibraryServer.Leaf(Song("s1", "Psalm 01", path = "A/B/01 Psalm.flac")),
                ),
                "f2" to listOf(JellyfinLibraryServer.Leaf(Song("s2", "Psalm 02", path = "A/B/02 Psalm.flac"))),
            )
        }
        val listed = stampsOf { tree(this); collect("folder:f1", 10).completed() }
        assertEquals(listOf("s0", "s1"), listed)
        assertEquals("00 Psalm.flac", dao.touchCalls.first().locatorBasename)

        val subtree = stampsOf { tree(this); source.folderTreeTracks("folder:f1") {} }
        assertEquals(listOf("s0", "s1", "s2"), subtree.sorted())
    }

    @Test
    fun `listings of albums, artists and playlists never stamp`() = runBlocking<Unit> {
        for (view in listOf(LibraryViewMode.ALBUMS, LibraryViewMode.ALBUM_ARTISTS, LibraryViewMode.ARTISTS)) {
            h.collect(h.root(view), 10)
            h.collect(h.source.searchContainerId("o", view), 10)
        }
        h.collect("playlists", 10)
        assertTrue(dao.touchCalls.isEmpty())
    }
}
