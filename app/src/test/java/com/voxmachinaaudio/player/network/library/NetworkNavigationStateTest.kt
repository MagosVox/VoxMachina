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

package com.voxmachinaaudio.player.network.library

import com.voxmachinaaudio.player.ui.viewmodel.NetworkContainerCrumb
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for the ViewModel-scoped Streaming sub-tab navigation state.
 *
 * [PlaybackViewModel] extends Android's [ViewModel] and cannot be instantiated in a JVM
 * unit test without Robolectric. The push/pop/clear stack logic is validated here via a
 * pure-function extraction using the same [TapHandlerSimulator] pattern established in
 * [PlaybackViewModelNetworkTest].
 *
 * SNC stability fix — tab-switch navigation persistence.
 */
class NetworkNavigationStateTest {

    /**
     * Mirrors the push/pop/clear/server-departure logic of
     * [PlaybackViewModel.pushNetworkContainer] / [PlaybackViewModel.popNetworkContainer] /
     * [PlaybackViewModel.clearNetworkNavigation] and the departure guard in
     * [PlaybackViewModel.bindNetworkCoordinator].
     *
     * The P2-A Wide-tier opt-in dialog auto-dismiss branch was excised with the
     * opt-in repeal (Regent amendment 2026-08-24, Risen Wire Gate 5) — there is no
     * pending-dialog state left to dismiss on departure.
     */
    private class NavStateSimulator {
        var currentServerId: String? = null
            private set
        private val _stack = mutableListOf<NetworkContainerCrumb>()
        val stack: List<NetworkContainerCrumb> get() = _stack.toList()

        fun pushContainer(serverId: String, containerId: String, displayName: String) {
            currentServerId = serverId
            _stack += NetworkContainerCrumb(containerId, displayName)
        }

        fun popContainer() {
            if (_stack.isNotEmpty()) _stack.removeLast()
        }

        fun clearNavigation() {
            currentServerId = null
            _stack.clear()
        }

        /** Mirrors the departure guard in [PlaybackViewModel.bindNetworkCoordinator]. */
        fun onSourceListUpdated(activeServerIds: List<String>) {
            val browsed = currentServerId ?: return
            if (browsed !in activeServerIds) {
                clearNavigation()
            }
        }
    }

    // ---- Basic stack discipline ----

    @Test
    fun `push records serverId`() {
        val sim = NavStateSimulator()
        sim.pushContainer("server-1", "container-A", "Folder A")
        assertEquals("server-1", sim.currentServerId)
    }

    @Test
    fun `push appends crumb to stack`() {
        val sim = NavStateSimulator()
        sim.pushContainer("s", "A", "Folder A")
        assertEquals(1, sim.stack.size)
        assertEquals(NetworkContainerCrumb("A", "Folder A"), sim.stack[0])
    }

    @Test
    fun `push A then push B stack has two entries in order`() {
        val sim = NavStateSimulator()
        sim.pushContainer("s", "A", "Folder A")
        sim.pushContainer("s", "B", "Folder B")
        assertEquals(2, sim.stack.size)
        assertEquals("A", sim.stack[0].containerId)
        assertEquals("B", sim.stack[1].containerId)
    }

    @Test
    fun `pop removes last entry`() {
        val sim = NavStateSimulator()
        sim.pushContainer("s", "A", "Folder A")
        sim.pushContainer("s", "B", "Folder B")

        sim.popContainer()

        assertEquals(1, sim.stack.size)
        assertEquals("A", sim.stack[0].containerId)
    }

    @Test
    fun `pop to empty stack does not throw`() {
        val sim = NavStateSimulator()
        sim.pushContainer("s", "A", "Folder A")

        sim.popContainer() // to empty
        sim.popContainer() // on empty — must not throw

        assertTrue(sim.stack.isEmpty())
    }

    @Test
    fun `pop does not clear serverId`() {
        val sim = NavStateSimulator()
        sim.pushContainer("s", "A", "Folder A")
        sim.pushContainer("s", "B", "Folder B")

        sim.popContainer()

        assertEquals("s", sim.currentServerId)
    }

    // ---- Clear ----

    @Test
    fun `clear sets serverId to null`() {
        val sim = NavStateSimulator()
        sim.pushContainer("s", "A", "Folder A")

        sim.clearNavigation()

        assertNull(sim.currentServerId)
    }

    @Test
    fun `clear empties stack`() {
        val sim = NavStateSimulator()
        sim.pushContainer("s", "A", "Folder A")
        sim.pushContainer("s", "B", "Folder B")
        sim.pushContainer("s", "C", "Folder C")

        sim.clearNavigation()

        assertTrue(sim.stack.isEmpty())
    }

    // ---- Server departure ----

    @Test
    fun `departure of browsed server clears navigation`() {
        val sim = NavStateSimulator()
        sim.pushContainer("server-gone", "A", "Folder A")
        sim.pushContainer("server-gone", "B", "Folder B")

        // Server departs
        sim.onSourceListUpdated(activeServerIds = listOf("server-other"))

        assertNull(sim.currentServerId)
        assertTrue(sim.stack.isEmpty())
    }

    @Test
    fun `departure of non-browsed server does not clear navigation`() {
        val sim = NavStateSimulator()
        sim.pushContainer("server-mine", "A", "Folder A")

        // A different server departs
        sim.onSourceListUpdated(activeServerIds = listOf("server-mine"))

        assertEquals("server-mine", sim.currentServerId)
        assertEquals(1, sim.stack.size)
    }

    @Test
    fun `departure check with null serverId is no-op`() {
        val sim = NavStateSimulator()
        // No server browsed — departure check must not throw or change state
        sim.onSourceListUpdated(activeServerIds = emptyList())

        assertNull(sim.currentServerId)
        assertTrue(sim.stack.isEmpty())
    }

    // ---- Full drill-in scenario ----

    @Test
    fun `full drill-in then pop sequence matches expected stack`() {
        val sim = NavStateSimulator()
        sim.pushContainer("s", "root", "Root")
        sim.pushContainer("s", "A", "Albums")
        sim.pushContainer("s", "A1", "Jazz")

        assertEquals(3, sim.stack.size)
        assertEquals("A1", sim.stack.last().containerId)

        sim.popContainer() // back to Albums
        assertEquals(2, sim.stack.size)
        assertEquals("A", sim.stack.last().containerId)

        sim.popContainer() // back to Root
        assertEquals(1, sim.stack.size)

        sim.clearNavigation() // exit to server list
        assertTrue(sim.stack.isEmpty())
        assertNull(sim.currentServerId)
    }
}
