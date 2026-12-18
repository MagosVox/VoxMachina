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

package com.voxmachinaaudio.player.persistence

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Round trip of the app-wide network view mode on a real DataStore (Robolectric). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class PlaybackStateStoreNetworkViewTest {

    @Before
    fun setUp() {
        runBlocking { PlaybackStateStore.clearAllForTest(RuntimeEnvironment.getApplication()) }
    }

    private fun newStore() = PlaybackStateStore(RuntimeEnvironment.getApplication())

    @Test
    fun `an unset network view mode loads as ALBUMS`() = runBlocking {
        assertEquals("ALBUMS", newStore().networkBrowseViewMode.first())
    }

    @Test
    fun `a saved network view mode survives a new store instance`() = runBlocking {
        newStore().setNetworkBrowseViewMode("ALBUM_ARTISTS")
        assertEquals("ALBUM_ARTISTS", newStore().networkBrowseViewMode.first())
    }

    @Test
    fun `the network view mode is independent of the local library view mode`() = runBlocking {
        val store = newStore()
        store.setLibraryViewMode("FOLDERS")
        store.setNetworkBrowseViewMode("ALBUM_ARTISTS")
        assertEquals("FOLDERS", store.libraryViewMode.first())
        assertEquals("ALBUM_ARTISTS", store.networkBrowseViewMode.first())
    }
}
