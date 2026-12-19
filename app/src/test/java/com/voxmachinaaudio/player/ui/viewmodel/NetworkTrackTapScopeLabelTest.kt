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
 * The Now Playing scope label as a network queue start sets it, with no playback service bound:
 * a start applies its label (a container name, or none) before the queue start is requested, and a
 * start cancelled by another playback command never changes it.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class NetworkTrackTapScopeLabelTest {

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

    private fun PlaybackViewModel.tap(label: String?, list: List<NetworkTrack> = listOf(track("a"), track("b"))) {
        val started = CopyOnWriteArrayList<String>()
        onNetworkTrackTap(list[0], list, 0, label) { started += "done" }
        awaitUntil { started.isNotEmpty() }
        assertEquals("the start reported", listOf("done"), started.toList())
    }

    @Test
    fun `an album start names the album as the scope`() {
        val vm = PlaybackViewModel()
        vm.tap("Psalms of Iron")
        assertEquals("Psalms of Iron", vm.queueScopeLabel.value)
    }

    @Test
    fun `a Tracks view start clears a label that was set`() {
        val vm = PlaybackViewModel()
        vm.setQueueScope("Psalms of Iron")
        vm.tap(null)
        assertEquals(null, vm.queueScopeLabel.value)
    }

    @Test
    fun `a start with no label clears a label that was set`() {
        val vm = PlaybackViewModel()
        vm.setQueueScope("Psalms of Iron")
        vm.tap(null)
        assertEquals(null, vm.queueScopeLabel.value)
    }

    @Test
    fun `a start cancelled by another playback command never changes the label`() {
        val vm = PlaybackViewModel()
        vm.setQueueScope("Kept")
        val all = (1..20_000).map { track("t$it") }

        vm.onNetworkTrackTap(all[0], all, 0, "Never") { }
        vm.pause()
        Thread.sleep(500)

        assertEquals("Kept", vm.queueScopeLabel.value)
    }

    @Test
    fun `an earlier start superseded by a later one leaves the later one's label`() {
        val vm = PlaybackViewModel()
        val all = (1..20_000).map { track("t$it") }
        val started = CopyOnWriteArrayList<String>()

        vm.onNetworkTrackTap(all[0], all, 0, "First album") { started += "first" }
        vm.onNetworkTrackTap(all[1], all, 1, "Second album") { started += "second" }
        awaitUntil { started.isNotEmpty() }
        Thread.sleep(300)

        assertEquals(listOf("second"), started.toList())
        assertEquals("Second album", vm.queueScopeLabel.value)
    }
}
