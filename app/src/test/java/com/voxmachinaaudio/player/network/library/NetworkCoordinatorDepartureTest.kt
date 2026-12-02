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

import com.voxmachinaaudio.player.network.content.BrowseOutcome
import com.voxmachinaaudio.player.network.content.ContentDirectoryBrowser
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.TestScope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Tests for bindNetworkCoordinator logic — server departure events.
 *
 * [PlaybackViewModel] cannot be instantiated in JVM tests (Android ViewModel dependency).
 * These tests validate the same bookkeeping logic using a pure-JVM simulator that mirrors
 * the ViewModel's exact implementation.
 *
 * Covers Gate 1 acceptance criteria:
 * - 1C: [_serverDepartedEvent] emits friendly-name on playback-server departure.
 * - 1C: browse-server departure does NOT emit [_serverDepartedEvent].
 *
 * The former 1G axis (Wide-tier opt-in auto-dismiss on server departure) was excised
 * with the opt-in repeal (Regent amendment 2026-08-24, Risen Wire Gate 5) — no
 * pending-dialog state exists to dismiss.
 *
 * Network UX Gate 1 — 1C.
 */
class NetworkCoordinatorDepartureTest {

    // -------------------------------------------------------------------------
    // Fakes
    // -------------------------------------------------------------------------

    /** Minimal [ContentDirectoryBrowser] fake — browse is never called in departure tests. */
    private class NoOpBrowser : ContentDirectoryBrowser {
        override suspend fun browse(
            controlUrl: String,
            containerId: String,
            startingIndex: Int,
            requestedCount: Int,
        ): BrowseOutcome = BrowseOutcome.NetworkError(
            message = "NoOpBrowser — not intended for use",
            httpCode = null,
        )
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private fun makeSource(serverId: String, friendlyName: String): NetworkLibrarySource =
        NetworkLibrarySource(
            serverId = serverId,
            friendlyName = friendlyName,
            controlUrl = "http://192.168.1.1/control",
            contentDirectoryClient = NoOpBrowser(),
            scope = TestScope().backgroundScope,
        )

    /**
     * Pure-JVM simulator mirroring the bindNetworkCoordinator logic from PlaybackViewModel.
     *
     * Reproduces the exact departure detection algorithm:
     * - Browse-server departure → clear navigation.
     * - Playback-server departure → emit serverDepartedEvent (using prior source list for
     *   friendly-name lookup).
     */
    private class DepartureSimulator {
        private val _networkSources = MutableStateFlow<List<NetworkLibrarySource>>(emptyList())
        val networkSources: StateFlow<List<NetworkLibrarySource>> = _networkSources

        private var currentBrowseServerId: String? = null
        private var activeSessionServerId: String? = null

        val departedFriendlyNames = mutableListOf<String>()
        var navigationCleared = false

        fun setBrowseServer(id: String) { currentBrowseServerId = id }
        fun setPlayingServer(id: String?) { activeSessionServerId = id }

        /** Seed initial source list (simulates prior state before the test's departure event). */
        fun seedSources(sources: List<NetworkLibrarySource>) {
            _networkSources.value = sources
        }

        /**
         * Simulates coordinator.networkSources.collect { sources -> ... } body.
         */
        fun onSourcesUpdate(sources: List<NetworkLibrarySource>) {
            val priorSources = _networkSources.value
            _networkSources.value = sources

            // Browse-server departure
            val browsedId = currentBrowseServerId
            if (browsedId != null && sources.none { it.serverId == browsedId }) {
                navigationCleared = true
                currentBrowseServerId = null
            }

            // Playback-server departure
            val playingId = activeSessionServerId
            if (playingId != null && sources.none { it.serverId == playingId }) {
                val friendlyName = priorSources
                    .firstOrNull { it.serverId == playingId }
                    ?.friendlyName
                    ?: playingId
                departedFriendlyNames.add(friendlyName)
            }
        }
    }

    // -------------------------------------------------------------------------
    // 1C: playback-server departure emits friendly-name event
    // -------------------------------------------------------------------------

    @Test
    fun `playback-server departure emits friendly name`() {
        val sim = DepartureSimulator()
        val serverY = makeSource("uuid-Y", "BubbleUPnP")
        sim.seedSources(listOf(serverY))
        sim.setPlayingServer("uuid-Y")

        // Server Y departs
        sim.onSourcesUpdate(emptyList())

        assertEquals(1, sim.departedFriendlyNames.size)
        assertEquals("BubbleUPnP", sim.departedFriendlyNames.first())
    }

    @Test
    fun `playback-server departure event not emitted when only browse-server departs`() {
        val sim = DepartureSimulator()
        val serverX = makeSource("uuid-X", "Plex")
        val serverY = makeSource("uuid-Y", "BubbleUPnP")
        sim.seedSources(listOf(serverX, serverY))
        sim.setBrowseServer("uuid-X") // X is being browsed
        sim.setPlayingServer("uuid-Y") // Y is playing

        // Only X departs (Y is still present)
        sim.onSourcesUpdate(listOf(serverY))

        assertTrue(
            "serverDepartedEvent must NOT fire when only the browse-server departs",
            sim.departedFriendlyNames.isEmpty(),
        )
        assertTrue("Navigation must be cleared because browse-server departed", sim.navigationCleared)
    }

    @Test
    fun `playback-server departure fires when playing server departs while browse server remains`() {
        val sim = DepartureSimulator()
        val serverX = makeSource("uuid-X", "Plex")
        val serverY = makeSource("uuid-Y", "BubbleUPnP")
        sim.seedSources(listOf(serverX, serverY))
        sim.setBrowseServer("uuid-X") // X is being browsed
        sim.setPlayingServer("uuid-Y") // Y is playing

        // Only Y departs (X remains)
        sim.onSourcesUpdate(listOf(serverX))

        assertEquals(1, sim.departedFriendlyNames.size)
        assertEquals("BubbleUPnP", sim.departedFriendlyNames.first())
        assertFalse(
            "Navigation must NOT be cleared when only the playing server departs",
            sim.navigationCleared,
        )
    }

    @Test
    fun `playback-server departure falls back to UUID when friendly name unavailable`() {
        val sim = DepartureSimulator()
        // Prior list is empty — server was already gone before seeding
        sim.seedSources(emptyList())
        sim.setPlayingServer("uuid-unknown")

        sim.onSourcesUpdate(emptyList()) // No new sources; prior was also empty

        // Falls back to UUID string
        assertEquals(1, sim.departedFriendlyNames.size)
        assertEquals("uuid-unknown", sim.departedFriendlyNames.first())
    }

    @Test
    fun `no departure event when active session server id is null`() {
        val sim = DepartureSimulator()
        val serverX = makeSource("uuid-X", "Plex")
        sim.seedSources(listOf(serverX))
        sim.setPlayingServer(null) // No active session

        sim.onSourcesUpdate(emptyList())

        assertTrue(
            "serverDepartedEvent must not fire when no active session",
            sim.departedFriendlyNames.isEmpty(),
        )
    }

    @Test
    fun `no departure event and no nav clear when no server actually departs`() {
        val sim = DepartureSimulator()
        val serverX = makeSource("uuid-X", "Plex")
        val serverY = makeSource("uuid-Y", "BubbleUPnP")
        sim.seedSources(listOf(serverX))
        sim.setBrowseServer("uuid-X")
        sim.setPlayingServer("uuid-X")

        // Server X stays; Y is added
        sim.onSourcesUpdate(listOf(serverX, serverY))

        assertTrue(sim.departedFriendlyNames.isEmpty())
        assertFalse(sim.navigationCleared)
    }
}
