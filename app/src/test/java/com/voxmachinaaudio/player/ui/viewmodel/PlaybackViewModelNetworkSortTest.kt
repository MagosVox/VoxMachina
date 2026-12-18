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



package com.voxmachinaaudio.player.ui.viewmodel

import com.voxmachinaaudio.player.network.library.BrowseSort
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

/** The server-browse sort the views hold and the one a folder listing holds are two standing choices. */
@OptIn(ExperimentalCoroutinesApi::class)
class PlaybackViewModelNetworkSortTest {

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun `a fresh view model holds Default for the views and Title for a folder`() {
        val vm = PlaybackViewModel()

        assertEquals(BrowseSort.ServerDefault, vm.currentNetworkBrowseSortMode.value)
        assertEquals(BrowseSort.TITLE, vm.currentNetworkFolderSortMode.value)
    }

    @Test
    fun `choosing a folder sort leaves the views' sort alone`() {
        val vm = PlaybackViewModel()

        vm.setNetworkFolderSortMode(BrowseSort.ALBUM)

        assertEquals(BrowseSort.ALBUM, vm.currentNetworkFolderSortMode.value)
        assertEquals(BrowseSort.ServerDefault, vm.currentNetworkBrowseSortMode.value)
    }

    @Test
    fun `choosing a views' sort leaves the folder sort alone`() {
        val vm = PlaybackViewModel()

        vm.setNetworkBrowseSortMode(BrowseSort.ARTIST)

        assertEquals(BrowseSort.ARTIST, vm.currentNetworkBrowseSortMode.value)
        assertEquals(BrowseSort.TITLE, vm.currentNetworkFolderSortMode.value)
    }
}
