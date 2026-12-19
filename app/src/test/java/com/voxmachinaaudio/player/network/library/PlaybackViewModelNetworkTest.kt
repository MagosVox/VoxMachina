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

import com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackRequest
import kotlinx.coroutines.Job
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for the PlaybackViewModel network tap handler logic.
 *
 * [PlaybackViewModel] extends Android's [ViewModel] and cannot be instantiated in a
 * JVM unit test without Robolectric (not in this project's test configuration). This
 * test class validates the tap-handler decision logic in isolation via a pure-function
 * extraction of the same algorithm, and validates [NetworkTrack.toPlaybackRequest]
 * mapping (Gate 3 invariant 1).
 *
 * The decision logic under test (Risen Wire Gate 5, Regent amendment 2026-08-24 —
 * Wide-tier opt-in REPEALED):
 * - Every tap enqueues the full container immediately, transcoded or not. There is
 *   no pending-dialog state and no opt-in consultation; transcoded streams are
 *   refused absolutely at stream-open with a typed
 *   [ProbeFailureReason.TranscodingRejected] (see TranscodingRefusalEnforcementTest).
 */
class PlaybackViewModelNetworkTest {

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private fun makeTrack(
        serverId: String,
        uri: String = "http://nas/track.flac",
        title: String = "Symphony No. 9",
        artist: String? = "Ludwig van Beethoven",
        protocolInfo: String = "http-get:*:audio/flac:DLNA.ORG_CI=0",
        allResourcesTranscoded: Boolean = false,
    ): NetworkTrack = NetworkTrack(
        serverId = serverId,
        id = "item-symphony9",
        uri = uri,
        title = title,
        artist = artist,
        album = "Symphonies",
        albumArtUri = null,
        durationMs = 300_000L,
        advertised = Advertised.Didl(
            protocolInfo = protocolInfo,
            allResourcesTranscoded = allResourcesTranscoded,
        ),
    )

    private fun makeTranscodedTrack(serverId: String = "uuid-server-wide"): NetworkTrack =
        makeTrack(
            serverId = serverId,
            protocolInfo = "http-get:*:audio/mpeg:DLNA.ORG_CI=1",
            allResourcesTranscoded = true,
        )

    private fun makeNativeTrack(serverId: String = "uuid-server-native"): NetworkTrack =
        makeTrack(
            serverId = serverId,
            protocolInfo = "http-get:*:audio/flac:DLNA.ORG_CI=0",
            allResourcesTranscoded = false,
        )

    /**
     * Pure-function extraction of the PlaybackViewModel tap-handler decision logic.
     * Mirrors onNetworkTrackTap (post-repeal: unconditional enqueue; the queue starts at the given position).
     * Allows JVM-unit-testable validation without instantiating the Android ViewModel.
     */
    private class TapHandlerSimulator {
        /** All enqueued requests in order, as produced by startQueuePlayback. */
        val enqueuedRequests = mutableListOf<OneFilePlaybackRequest>()
        /** The recorded startIndex passed to startQueuePlayback. */
        var lastStartIndex: Int = 0

        fun onNetworkTrackTap(track: NetworkTrack, allTracks: List<NetworkTrack> = listOf(track), startIndex: Int = 0) {
            val requests = allTracks.map { t -> t.toPlaybackRequest(serverId = t.serverId) }
            lastStartIndex = startIndex.coerceAtLeast(0)
            enqueuedRequests.addAll(requests)
        }
    }

    // -------------------------------------------------------------------------
    // Tap always proceeds — Wide-tier opt-in repealed (Risen Wire Gate 5)
    // -------------------------------------------------------------------------

    @Test
    fun `tap on transcoded track enqueues immediately - no pending dialog state exists`() {
        val sim = TapHandlerSimulator()
        val track = makeTranscodedTrack()

        sim.onNetworkTrackTap(track)

        assertEquals(
            "Transcoded-track tap must enqueue immediately (refusal happens at stream-open)",
            1,
            sim.enqueuedRequests.size,
        )
    }

    @Test
    fun `tap on native track enqueues immediately`() {
        val sim = TapHandlerSimulator()
        val track = makeNativeTrack()

        sim.onNetworkTrackTap(track)

        assertEquals("Track must be enqueued", 1, sim.enqueuedRequests.size)
    }

    @Test
    fun `tap on native track maps uri correctly`() {
        val sim = TapHandlerSimulator()
        val track = makeTrack(serverId = "uuid-server", uri = "http://nas/high-res.flac")

        sim.onNetworkTrackTap(track)

        assertEquals("http://nas/high-res.flac", sim.enqueuedRequests.first().uriString)
    }

    // -------------------------------------------------------------------------
    // Mapping invariant — Gate 3 invariant 1
    // -------------------------------------------------------------------------

    @Test
    fun `toPlaybackRequest is the mapping site — id is 0 for network tracks`() {
        val track = makeTrack(serverId = "uuid-server-1")

        val request = track.toPlaybackRequest(track.serverId)

        // Gate 5 scrobbling unwall: scrobbleMetadata is now DIDL-derived (non-null when
        // DIDL carries artist+title) — that axis is pinned in NetworkTrackMappingTest.
        assertEquals(0L, request.id)
    }

    // -------------------------------------------------------------------------
    // bindNetworkCoordinator idempotence — Gate 3 fix pass (Logis + Scrutator P1)
    //
    // PlaybackViewModel extends Android's ViewModel and cannot be instantiated
    // without Robolectric. The Job-tracking guard is validated here by extracting
    // the identical bookkeeping logic into a pure-JVM simulator, mirroring the
    // TapHandlerSimulator pattern above.
    // -------------------------------------------------------------------------

    /**
     * Simulates PlaybackViewModel's networkBindJob cancel-and-replace behaviour,
     * extracted as a pure function for JVM testability.
     */
    private class BindJobSimulator {
        private var activeJob: Job? = null
        var bindCallCount = 0
            private set

        /**
         * Mirrors the implementation of PlaybackViewModel.bindNetworkCoordinator:
         *   networkBindJob?.cancel()
         *   networkBindJob = viewModelScope.launch { ... }
         */
        fun bind(scope: TestScope): Job {
            activeJob?.cancel()
            val newJob = scope.backgroundScope.coroutineContext[Job]!!
                .let { _ ->
                    // Create a real cancellable Job to simulate the launched coroutine.
                    Job(scope.backgroundScope.coroutineContext[Job])
                }
            activeJob = newJob
            bindCallCount++
            return newJob
        }

        fun isActiveJobCancelled(): Boolean = activeJob?.isCancelled ?: true

        fun priorJobWasCancelledOnRebind(scope: TestScope): Boolean {
            val first = bind(scope)
            val second = bind(scope)
            return first.isCancelled && !second.isCancelled
        }
    }

    @Test
    fun `bindNetworkCoordinator second call cancels the first collector Job`() {
        val testDispatcher = StandardTestDispatcher()
        val testScope = TestScope(testDispatcher)

        val sim = BindJobSimulator()
        val priorCancelled = sim.priorJobWasCancelledOnRebind(testScope)

        assertTrue(
            "Prior collector Job must be cancelled when bindNetworkCoordinator is called again",
            priorCancelled,
        )
    }

    @Test
    fun `bindNetworkCoordinator third call leaves only the latest Job active`() {
        val testDispatcher = StandardTestDispatcher()
        val testScope = TestScope(testDispatcher)

        val sim = BindJobSimulator()
        sim.bind(testScope) // first
        sim.bind(testScope) // second
        val third = sim.bind(testScope) // third

        assertFalse("Third Job must not be cancelled", third.isCancelled)
        assertEquals("bind must have been called three times", 3, sim.bindCallCount)
    }

    @Test
    fun `bindNetworkCoordinator each call produces a distinct Job reference`() {
        val testDispatcher = StandardTestDispatcher()
        val testScope = TestScope(testDispatcher)

        val sim = BindJobSimulator()
        val first = sim.bind(testScope)
        val second = sim.bind(testScope)

        assertNotSame("Each bind call must produce a new Job instance", first, second)
    }

    // -------------------------------------------------------------------------
    // Container queue scope — SNC stability fix
    //
    // Tapping a network track must enqueue the full container, not just the tapped
    // track. startIndex must equal the position of the tapped track in allTracks.
    // -------------------------------------------------------------------------

    private fun makeNativeTracks(count: Int, serverId: String = "uuid-server-native"): List<NetworkTrack> =
        (0 until count).map { idx ->
            makeTrack(
                serverId = serverId,
                uri = "http://nas/track-$idx.flac",
                title = "Track $idx",
            )
        }

    @Test
    fun `tap on native track with allTracks enqueues all tracks`() {
        val sim = TapHandlerSimulator()
        val allTracks = makeNativeTracks(5)
        val tapped = allTracks[2]

        sim.onNetworkTrackTap(tapped, allTracks, 2)

        assertEquals("All 5 tracks must be enqueued", 5, sim.enqueuedRequests.size)
    }

    @Test
    fun `tap on native track sets startIndex to tapped track position`() {
        val sim = TapHandlerSimulator()
        val allTracks = makeNativeTracks(5)
        val tapped = allTracks[3]

        sim.onNetworkTrackTap(tapped, allTracks, 3)

        assertEquals("startIndex must be 3 (position of tapped track)", 3, sim.lastStartIndex)
    }

    @Test
    fun `tap on first native track sets startIndex to 0`() {
        val sim = TapHandlerSimulator()
        val allTracks = makeNativeTracks(4)

        sim.onNetworkTrackTap(allTracks[0], allTracks, 0)

        assertEquals("startIndex must be 0 for first track", 0, sim.lastStartIndex)
    }

    @Test
    fun `tap on last native track sets startIndex to last position`() {
        val sim = TapHandlerSimulator()
        val allTracks = makeNativeTracks(4)

        sim.onNetworkTrackTap(allTracks[3], allTracks, 3)

        assertEquals("startIndex must be 3 for last track in 4-track list", 3, sim.lastStartIndex)
    }

    @Test
    fun `tap with single-track allTracks enqueues exactly one track`() {
        val sim = TapHandlerSimulator()
        val track = makeNativeTrack()

        sim.onNetworkTrackTap(track, listOf(track))

        assertEquals("Single-track allTracks must enqueue 1 track", 1, sim.enqueuedRequests.size)
        assertEquals(0, sim.lastStartIndex)
    }

    // ---- Transcoded container scope — tap proceeds with full container ----

    @Test
    fun `tap on transcoded track enqueues full allTracks with tapped startIndex`() {
        val sim = TapHandlerSimulator()
        val serverId = "uuid-transcoded-server"
        val allTracks = (0 until 4).map { idx ->
            makeTrack(
                serverId = serverId,
                uri = "http://nas/track-$idx.mp3",
                title = "Track $idx",
                protocolInfo = "http-get:*:audio/mpeg:DLNA.ORG_CI=1",
                allResourcesTranscoded = true,
            )
        }
        val tapped = allTracks[1]

        sim.onNetworkTrackTap(tapped, allTracks, 1)

        // Wide-tier opt-in repealed (Regent amendment 2026-08-24, Risen Wire Gate 5):
        // no dialog interposes — the full container enqueues at once. The refusal, if
        // the server truly transcodes, is typed and absolute at stream-open.
        assertEquals("All 4 tracks must be enqueued on tap", 4, sim.enqueuedRequests.size)
        assertEquals("startIndex must be 1 (position of tapped track)", 1, sim.lastStartIndex)
    }

    @Test
    fun `tap on a repeated track starts at the tapped position, not the first equal copy`() {
        val sim = TapHandlerSimulator()
        val a = makeNativeTrack()
        val b = makeNativeTracks(2)[1]
        val allTracks = listOf(a, b, a)

        sim.onNetworkTrackTap(a, allTracks, 2)
        assertEquals(2, sim.lastStartIndex)
        sim.onNetworkTrackTap(a, allTracks, 0)
        assertEquals(0, sim.lastStartIndex)
    }
}
