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

import com.voxmachinaaudio.player.network.library.Advertised
import com.voxmachinaaudio.player.network.library.NetworkTrack
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The network track tap, with no playback service bound: the start is the view model's own and
 * ends at once, so what is observable is whether the tap reports that it started. Only the latest
 * tap reports, and a tap cancelled by another playback command never does.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class NetworkTrackTapBehaviourTest {

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun track(id: String) = NetworkTrack(
        serverId = "s", id = id, uri = "http://x/$id", title = id, artist = null, album = null,
        albumArtUri = null, durationMs = 1_000L,
        advertised = Advertised.Didl(protocolInfo = "p", allResourcesTranscoded = false),
    )

    private fun awaitUntil(condition: () -> Boolean) {
        val deadline = System.nanoTime() + 10_000_000_000L
        while (!condition() && System.nanoTime() < deadline) Thread.sleep(10)
    }

    @Test
    fun `a single tap reports that it started`() {
        val vm = PlaybackViewModel()
        val started = CopyOnWriteArrayList<String>()
        val all = listOf(track("a"), track("b"))

        vm.onNetworkTrackTap(all[1], all, 1, null) { started += "one" }
        awaitUntil { started.isNotEmpty() }

        assertEquals(listOf("one"), started.toList())
    }

    @Test
    fun `two taps in a row leave only the last one started`() {
        val vm = PlaybackViewModel()
        val started = CopyOnWriteArrayList<String>()
        val all = (1..20_000).map { track("t$it") }

        vm.onNetworkTrackTap(all[0], all, 0, null) { started += "first" }
        vm.onNetworkTrackTap(all[1], all, 1, null) { started += "second" }
        awaitUntil { started.isNotEmpty() }
        Thread.sleep(300)

        assertEquals(listOf("second"), started.toList())
    }

    @Test
    fun `a tap cancelled by another playback command never reports`() {
        val vm = PlaybackViewModel()
        val started = CopyOnWriteArrayList<String>()
        val all = (1..20_000).map { track("t$it") }

        vm.onNetworkTrackTap(all[0], all, 0, null) { started += "tap" }
        vm.pause()
        Thread.sleep(500)

        assertEquals(emptyList<String>(), started.toList())
    }

    @Test
    fun `the list is copied when the tap is made, so a later change to it does not reach the tap`() {
        val vm = PlaybackViewModel()
        val started = CopyOnWriteArrayList<String>()
        val all = (1..5_000).map { track("t$it") }.toMutableList()

        vm.onNetworkTrackTap(all[0], all, 0, null) { started += "tap" }
        all.clear()
        awaitUntil { started.isNotEmpty() }

        assertEquals(listOf("tap"), started.toList())
    }
}
