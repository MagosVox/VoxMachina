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
import com.voxmachinaaudio.player.network.library.BrowsePageResult
import com.voxmachinaaudio.player.network.library.BrowseSort
import com.voxmachinaaudio.player.network.library.LibrarySource
import com.voxmachinaaudio.player.network.library.NetworkServerRow
import com.voxmachinaaudio.player.network.library.ServerAvailability
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for [PlaybackService.needsDiscoveryForPlayingServer] — Walked Seam
 * G2 Cure 2 (Logis P0). This is the production mechanism gating whether native
 * playback drops the multicast lock; prior to this cure the derivation was
 * untested. Mirrors the production combine's own shape at
 * [PlaybackService]'s `networkPlaybackGuard` collector: `lane == null` (DLNA)
 * ⇒ discovery held; a resolved [ServerLane] (enrolled native lane) ⇒ discovery
 * released; an unresolved/missing row ⇒ fail-safe held.
 */
class PlaybackServiceNeedsDiscoveryDerivationTest {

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

    @Test
    fun `native-lane row means discovery is not needed`() {
        val rows = listOf(nativeRow("subsonic-1"))
        assertFalse(
            "A row with a resolved ServerLane (enrolled native-tongue server) must not hold discovery",
            PlaybackService.needsDiscoveryForPlayingServer(rows, "subsonic-1"),
        )
    }

    @Test
    fun `DLNA row means discovery is needed`() {
        val rows = listOf(dlnaRow("dlna-1"))
        assertTrue(
            "A row with lane == null (DLNA) must hold discovery",
            PlaybackService.needsDiscoveryForPlayingServer(rows, "dlna-1"),
        )
    }

    @Test
    fun `missing or unmatched row fails safe to true`() {
        val rows = listOf(nativeRow("subsonic-1"))
        assertTrue(
            "An unresolved/missing row must fail-safe to holding discovery",
            PlaybackService.needsDiscoveryForPlayingServer(rows, "unknown-server"),
        )
        assertTrue(
            "A null serverId (no track resolved yet) must fail-safe to holding discovery",
            PlaybackService.needsDiscoveryForPlayingServer(rows, null),
        )
        assertTrue(
            "An empty row list must fail-safe to holding discovery",
            PlaybackService.needsDiscoveryForPlayingServer(emptyList(), "subsonic-1"),
        )
    }

    // Fabricator cure wave 6 (Noosphericus P2): pins the IMPLICIT invariant
    // that the derivation depends only on the row's LANE, never on the
    // high-cadence `ghostCount` display field. `ghostCount` re-emits on every
    // SSDP `discoveredDevices` tick during an active DLNA discovery window,
    // far more often than lane changes — if the derivation were ever keyed
    // on it (directly or via equality), per-track multicast-lock thrash
    // would silently reappear. RED-on-mutation: keying the derivation on
    // `ghostCount` (e.g. `row.lane == null || row.ghostCount > 0`) flips
    // either assertion below.
    @Test
    fun `derivation is blind to ghostCount for both native and DLNA lanes`() {
        val nativeLowGhosts = listOf(nativeRow("subsonic-1").copy(ghostCount = 0))
        val nativeHighGhosts = listOf(nativeRow("subsonic-1").copy(ghostCount = 99))
        assertTrue(
            "native-lane row's needsDiscovery must be identical regardless of ghostCount",
            PlaybackService.needsDiscoveryForPlayingServer(nativeLowGhosts, "subsonic-1") ==
                PlaybackService.needsDiscoveryForPlayingServer(nativeHighGhosts, "subsonic-1"),
        )

        val dlnaLowGhosts = listOf(dlnaRow("dlna-1").copy(ghostCount = 0))
        val dlnaHighGhosts = listOf(dlnaRow("dlna-1").copy(ghostCount = 99))
        assertTrue(
            "DLNA/null-lane row's needsDiscovery must be identical regardless of ghostCount",
            PlaybackService.needsDiscoveryForPlayingServer(dlnaLowGhosts, "dlna-1") ==
                PlaybackService.needsDiscoveryForPlayingServer(dlnaHighGhosts, "dlna-1"),
        )
    }

    // RED-on-mutation guard: flipping `row.lane == null` to `row.lane != null`
    // in the production derivation must flip both directional assertions above.
    // This test documents the mutation-sensitivity, not a separate mechanism.
    @Test
    fun `derivation is sensitive to the lane null-check direction`() {
        val nativeRows = listOf(nativeRow("subsonic-1"))
        val dlnaRows = listOf(dlnaRow("dlna-1"))
        assertTrue(
            "native and DLNA rows must yield OPPOSITE needsDiscovery results",
            PlaybackService.needsDiscoveryForPlayingServer(nativeRows, "subsonic-1") !=
                PlaybackService.needsDiscoveryForPlayingServer(dlnaRows, "dlna-1"),
        )
    }
}
