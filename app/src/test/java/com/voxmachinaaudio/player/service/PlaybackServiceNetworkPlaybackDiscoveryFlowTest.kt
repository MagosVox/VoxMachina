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

package com.voxmachinaaudio.player.service

import com.voxmachinaaudio.player.data.db.ServerLane
import com.voxmachinaaudio.player.heretical.HereticalControllerState
import com.voxmachinaaudio.player.network.library.BrowsePageResult
import com.voxmachinaaudio.player.network.library.BrowseSort
import com.voxmachinaaudio.player.network.library.LibrarySource
import com.voxmachinaaudio.player.network.library.NetworkServerRow
import com.voxmachinaaudio.player.network.library.ServerAvailability
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Walked Seam Gate 2, Fabricator cure wave 5 (REACTIVITY fix): tests for
 * [PlaybackService.buildNetworkPlaybackDiscoveryFlow] — the extracted,
 * testable pipeline behind the `networkPlaybackGuard` collector.
 *
 * [PlaybackServiceNeedsDiscoveryDerivationTest] exercises
 * [PlaybackService.needsDiscoveryForPlayingServer] as a pure function and is
 * structurally blind to whether the production collector actually RE-RUNS
 * that derivation when the coordinator's `serverRows` hydrates after a
 * fail-safe first emission. This file closes that gap by driving the
 * `serverRows` arm as a live [Flow] across the enrollment race that motivated
 * this cure: cold start / service-restart resume observes `serverRows` still
 * `emptyList()` on the very first emission (the coordinator's row-hydration
 * job is launched by the same `onSessionStart` edge this collector reacts
 * to), and only a live re-emission of `serverRows` — never a `.value`
 * snapshot read inside the `combine` lambda — lets `needsDiscovery` drop out
 * of fail-safe `true` once the playing server's native row resolves.
 */
class PlaybackServiceNetworkPlaybackDiscoveryFlowTest {

    /** Minimal fixed-identity [LibrarySource] fake — only [serverId] is consulted. */
    private class FakeLibrarySource(override val serverId: String) : LibrarySource {
        override val friendlyName: String = "Fake $serverId"
        override fun browseTracks(
            containerId: String,
            requestedPageSize: Int,
            sort: BrowseSort,
        ): Flow<BrowsePageResult> = emptyFlow()
        override fun sortCapabilities(containerId: String): Set<BrowseSort> = emptySet()
        override fun supportsSearch(): Boolean = false
    }

    private fun dlnaRow(serverId: String) = NetworkServerRow(
        source = FakeLibrarySource(serverId),
        availability = ServerAvailability.DISCOVERED_UNENROLLED,
        lane = null,
        dualMouthAmbiguous = false,
    )

    private fun nativeRow(serverId: String, lane: ServerLane = ServerLane.SUBSONIC) = NetworkServerRow(
        source = FakeLibrarySource(serverId),
        availability = ServerAvailability.ENROLLED_REACHABLE,
        lane = lane,
        dualMouthAmbiguous = false,
    )

    /**
     * The enrollment race this cure fixes: `serverRows` starts empty (fail-safe
     * discovery held), then hydrates the playing server's NATIVE row — the
     * collector must re-derive and drop discovery WITHOUT any change to
     * serverId/sessionActive/hereticalState. If the `serverRows` arm is
     * reverted to a non-reactive `.value` snapshot read (i.e. removed from the
     * `combine`), this second emission never arrives and the test fails —
     * this is the RED-on-mutation bite the campaign brief calls for.
     */
    @Test
    fun `enrollment race - discovery drops after serverRows hydrates the native row`() = runTest {
        val serverRows = MutableStateFlow<List<NetworkServerRow>>(emptyList())
        val emissions = mutableListOf<Pair<Boolean, Boolean>>()
        val job = launch {
            PlaybackService.buildNetworkPlaybackDiscoveryFlow(
                serverIdFlow = flowOf("subsonic-1"),
                sessionActiveFlow = flowOf(true),
                hereticalFlow = flowOf(HereticalControllerState.Idle),
                serverRowsFlow = serverRows,
            ).collect { emissions.add(it) }
        }
        advanceUntilIdle()
        assertEquals(
            "First emission must fail-safe to needsDiscovery=true while serverRows is still empty",
            listOf(true to true),
            emissions.toList(),
        )

        serverRows.value = listOf(nativeRow("subsonic-1"))
        advanceUntilIdle()
        assertEquals(
            "A subsequent serverRows hydration to a native row must re-derive and drop discovery",
            listOf(true to true, true to false),
            emissions.toList(),
        )

        job.cancel()
    }

    /**
     * Sibling of the race above with a DLNA row instead of a native row:
     * hydration must NOT drop discovery for an enrolled DLNA server (lane ==
     * null), so no second emission should arrive — distinctUntilChanged
     * collapses the redundant (true, true) repeat.
     */
    @Test
    fun `enrollment race - DLNA row hydration keeps discovery held`() = runTest {
        val serverRows = MutableStateFlow<List<NetworkServerRow>>(emptyList())
        val emissions = mutableListOf<Pair<Boolean, Boolean>>()
        val job = launch {
            PlaybackService.buildNetworkPlaybackDiscoveryFlow(
                serverIdFlow = flowOf("dlna-1"),
                sessionActiveFlow = flowOf(true),
                hereticalFlow = flowOf(HereticalControllerState.Idle),
                serverRowsFlow = serverRows,
            ).collect { emissions.add(it) }
        }
        advanceUntilIdle()
        assertEquals(listOf(true to true), emissions.toList())

        serverRows.value = listOf(dlnaRow("dlna-1"))
        advanceUntilIdle()
        assertEquals(
            "A DLNA row hydration must not change the (active, needsDiscovery) pair — " +
                "distinctUntilChanged collapses the redundant repeat",
            listOf(true to true),
            emissions.toList(),
        )

        job.cancel()
    }

    /**
     * Steady native playback must not thrash: once discovery has already
     * dropped, further no-op serverRows re-emissions (e.g. an unrelated
     * enrollment change to a different server) must not produce a repeat
     * emission.
     */
    @Test
    fun `steady native playback does not thrash on redundant serverRows emissions`() = runTest {
        val serverRows = MutableStateFlow<List<NetworkServerRow>>(listOf(nativeRow("subsonic-1")))
        val emissions = mutableListOf<Pair<Boolean, Boolean>>()
        val job = launch {
            PlaybackService.buildNetworkPlaybackDiscoveryFlow(
                serverIdFlow = flowOf("subsonic-1"),
                sessionActiveFlow = flowOf(true),
                hereticalFlow = flowOf(HereticalControllerState.Idle),
                serverRowsFlow = serverRows,
            ).collect { emissions.add(it) }
        }
        advanceUntilIdle()
        assertEquals(listOf(true to false), emissions.toList())

        // Unrelated re-emission: an additional row for a different server.
        serverRows.value = listOf(nativeRow("subsonic-1"), dlnaRow("dlna-2"))
        advanceUntilIdle()
        assertEquals(
            "An unrelated serverRows re-emission that does not change the playing " +
                "server's resolved lane must not produce a repeat (active, needsDiscovery) emission",
            listOf(true to false),
            emissions.toList(),
        )

        job.cancel()
    }
}
