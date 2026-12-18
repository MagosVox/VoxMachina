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
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * What a browse keeps of its searches: each search is a container of its own, so a long run of
 * distinct searches never grows what is held without bound. Returning to a search long past asks
 * the server again.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class JellyfinSearchRetentionTest {

    private lateinit var h: JellyfinSourceHarness
    private val fake get() = h.fake
    private val searches = 30

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        h = JellyfinSourceHarness()
        fake.artists = (0 until searches).map { Artist("a$it", "Zq%02d Artist".format(it)) }
        fake.albums = (0 until searches).map { Album("al$it", "Zq%02d Album".format(it), listOf("a$it")) }
        fake.setSongs((0 until searches).map { Song("s$it", "Zq%02d Song".format(it)) })
    }

    @After
    fun tearDown() {
        h.stop()
        Dispatchers.resetMain()
    }

    private fun asksFor(term: String) = fake.requests.count { with(fake) { it.param("searchTerm") == term } }

    private fun retainsOnlyFewSearches(view: LibraryViewMode) = runBlocking<Unit> {
        val vm = ContentDirectoryBrowseViewModel()
        val ids = (0 until searches).map { h.source.searchContainerId("zq%02d".format(it), view) }
        for (id in ids) {
            vm.startBrowse(h.source, id)
            withTimeout(30_000) { vm.browseState.first { it.isComplete } }
        }

        val asked = asksFor("zq00")
        vm.startBrowse(h.source, ids.first())
        val state = withTimeout(30_000) { vm.browseState.first { it.isComplete } }

        assertTrue("$view: the first of $searches searches shows its row", state.tracks.isNotEmpty() || state.containers.isNotEmpty())
        assertTrue("$view: returning to the first of $searches distinct searches asks the server again", asksFor("zq00") > asked)
    }

    @Test
    fun `thirty distinct song searches do not all stay held, and returning to the first asks again`() = retainsOnlyFewSearches(LibraryViewMode.TRACKS)

    @Test
    fun `thirty distinct Artists searches do not all stay held, and returning to the first asks again`() = retainsOnlyFewSearches(LibraryViewMode.ARTISTS)

    @Test
    fun `thirty distinct Album Artists searches do not all stay held, and returning to the first asks again`() = retainsOnlyFewSearches(LibraryViewMode.ALBUM_ARTISTS)

    @Test
    fun `thirty distinct album searches do not all stay held, and returning to the first asks again`() = retainsOnlyFewSearches(LibraryViewMode.ALBUMS)
}
