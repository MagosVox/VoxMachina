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

import com.voxmachinaaudio.player.data.LibraryViewMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

/**
 * Checks the view-model transitions of the server-browse view: holding a view leaves the
 * standing choice and the held container stack alone, choosing a view sets both and drops the
 * held stack, and clearing navigation drops the held view.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PlaybackViewModelNetworkViewTest {

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun PlaybackViewModel.withTwoCrumbs() {
        pushNetworkContainer("server", "artists", "Artists")
        pushNetworkContainer("server", "artist:1", "Mechanicum")
    }

    @Test
    fun `fresh view model holds no view and the standing view is Albums`() {
        val vm = PlaybackViewModel()
        assertNull(vm.heldNetworkView.value)
        assertEquals(LibraryViewMode.ALBUMS, vm.networkBrowseViewMode.value)
        assertEquals("the saved view is not read until a store is attached", false, vm.networkBrowseViewModeRestored.value)
    }

    @Test
    fun `holdNetworkView sets the held view and leaves the standing view and stack alone`() {
        val vm = PlaybackViewModel()
        vm.withTwoCrumbs()
        val stackBefore = vm.currentNetworkContainerStack.value

        vm.holdNetworkView(LibraryViewMode.ALBUM_ARTISTS)

        assertEquals(LibraryViewMode.ALBUM_ARTISTS, vm.heldNetworkView.value)
        assertEquals(LibraryViewMode.ALBUMS, vm.networkBrowseViewMode.value)
        assertEquals(stackBefore, vm.currentNetworkContainerStack.value)
        assertEquals(2, vm.currentNetworkContainerStack.value.size)
    }

    @Test
    fun `chooseNetworkView sets standing and held views and empties the stack`() {
        val vm = PlaybackViewModel()
        vm.withTwoCrumbs()
        vm.holdNetworkView(LibraryViewMode.ALBUMS)

        vm.chooseNetworkView(LibraryViewMode.ALBUM_ARTISTS)

        assertEquals(LibraryViewMode.ALBUM_ARTISTS, vm.networkBrowseViewMode.value)
        assertEquals(LibraryViewMode.ALBUM_ARTISTS, vm.heldNetworkView.value)
        assertEquals(emptyList<NetworkContainerCrumb>(), vm.currentNetworkContainerStack.value)
    }

    @Test
    fun `chooseNetworkView keeps the server being browsed`() {
        val vm = PlaybackViewModel()
        vm.withTwoCrumbs()
        val serverBefore = vm.currentNetworkServerId.value

        vm.chooseNetworkView(LibraryViewMode.ARTISTS)

        assertEquals(serverBefore, vm.currentNetworkServerId.value)
    }

    @Test
    fun `clearNetworkNavigation nulls the held view and empties the stack but keeps the standing view`() {
        val vm = PlaybackViewModel()
        vm.withTwoCrumbs()
        vm.chooseNetworkView(LibraryViewMode.ALBUM_ARTISTS)
        vm.withTwoCrumbs()

        vm.clearNetworkNavigation()

        assertNull(vm.heldNetworkView.value)
        assertEquals(emptyList<NetworkContainerCrumb>(), vm.currentNetworkContainerStack.value)
        assertNull(vm.currentNetworkServerId.value)
        assertEquals(LibraryViewMode.ALBUM_ARTISTS, vm.networkBrowseViewMode.value)
    }

    @Test
    fun `holding a different view than the held one drops the held children and keeps the standing view`() {
        val vm = PlaybackViewModel()
        vm.holdNetworkView(LibraryViewMode.TRACKS)
        vm.withTwoCrumbs()

        vm.holdNetworkView(LibraryViewMode.ALBUMS)

        assertEquals(emptyList<NetworkContainerCrumb>(), vm.currentNetworkContainerStack.value)
        assertEquals(LibraryViewMode.ALBUMS, vm.heldNetworkView.value)
        assertEquals(LibraryViewMode.ALBUMS, vm.networkBrowseViewMode.value)
    }

    @Test
    fun `holding the same view again keeps the held children`() {
        val vm = PlaybackViewModel()
        vm.holdNetworkView(LibraryViewMode.ALBUM_ARTISTS)
        vm.withTwoCrumbs()

        vm.holdNetworkView(LibraryViewMode.ALBUM_ARTISTS)

        assertEquals(2, vm.currentNetworkContainerStack.value.size)
    }

    @Test
    fun `the first hold on a browse that held no view keeps the children`() {
        val vm = PlaybackViewModel()
        vm.withTwoCrumbs()

        vm.holdNetworkView(LibraryViewMode.ALBUMS)

        assertEquals(2, vm.currentNetworkContainerStack.value.size)
    }
}
