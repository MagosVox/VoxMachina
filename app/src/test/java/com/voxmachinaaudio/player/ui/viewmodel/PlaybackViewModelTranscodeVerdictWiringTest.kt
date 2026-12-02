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

import com.voxmachinaaudio.player.audio.diagnostics.PlaybackDiagnostics
import com.voxmachinaaudio.player.audio.diagnostics.QueueSnapshot
import com.voxmachinaaudio.player.audio.source.network.NetworkStreamDescriptor
import com.voxmachinaaudio.player.audio.source.network.TranscodingVerdict
import com.voxmachinaaudio.player.engine.queue.RepeatMode
import com.voxmachinaaudio.player.engine.queue.ShuffleMode
import com.voxmachinaaudio.player.engine.queue.TransitionPolicy
import com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackRequest
import com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackSnapshot
import com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

/**
 * WIRING-level proof artifact for the Walked Seam G7 (NT-I6) torn-publish cure
 * (Logis P0 + Scrutator P1 convergent).
 *
 * [com.voxmachinaaudio.player.ui.diagnostics.TranscodeRowDerivationTest] pins the pure
 * identity-gate contract of
 * [com.voxmachinaaudio.player.ui.diagnostics.TranscodeRowDerivation.verdictForCurrentTrack].
 * But a revert that dropped the gate from the live projection — or that mis-sourced either
 * track-uri argument (e.g. read the verdict without threading `queue.currentTrack.uriString`,
 * or threaded the wrong field) — would pass every pure-function test yet reintroduce the exact
 * defect the cure exists to prevent: a stale prior-track network verdict riding a torn publish
 * onto a NEW (possibly local) track and painting a false "Verified" in the pipeline peek.
 *
 * This suite closes that hole by exercising the LIVE collector coroutine — the same code
 * [PlaybackViewModel.bindService] launches — in a REAL [PlaybackViewModel]:
 *
 *   entrypoint (real PlaybackDiagnostics emissions)
 *     → [PlaybackViewModel.launchStaticDiagnosticsCollector] (the production projection,
 *       extracted verbatim from `bindService` and called by it with `eng.playbackDiagnostics`)
 *     → boundary (public [PlaybackViewModel.staticDiagnostics] StateFlow).
 *
 * Seam honesty: JVM tests cannot construct a live [com.voxmachinaaudio.player.engine.PlaybackEngine],
 * so the diagnostics flow is injected through the internal seam — the codebase's established
 * `launchErrorSurfaceCollectors` / [PlaybackViewModelErrorSurfaceWiringTest] posture. What
 * remains unproven here is only the one-line call in `bindService` that passes
 * `eng.playbackDiagnostics` into the seam; everything downstream — the `.map` projection, the
 * identity gate, the boundary publish — is the production code under test.
 *
 * Determinism: single [UnconfinedTestDispatcher] shared by [runTest] and [Dispatchers.setMain]
 * (the `viewModelScope` dispatcher), drained via [advanceUntilIdle] — per the sibling idiom.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PlaybackViewModelTranscodeVerdictWiringTest {

    private val testDispatcher = UnconfinedTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private class Harness {
        val vm = PlaybackViewModel()
        val diagnostics = MutableStateFlow(PlaybackDiagnostics())

        /** The classification snapshot's structural channel: required by the collector since Concordant Postures G2 (no default). */
        val structural = MutableStateFlow<com.voxmachinaaudio.player.audio.diagnostics.StructuralTruth?>(null)

        init {
            vm.launchStaticDiagnosticsCollector(diagnostics = diagnostics, structural = structural)
        }
    }

    private fun request(uri: String) =
        OneFilePlaybackRequest(uriString = uri, displayName = "Track for $uri")

    /** A workflow snapshot carrying [verdict] for the track at [workflowUri]. */
    private fun workflow(workflowUri: String?, verdict: TranscodingVerdict) =
        OneFilePlaybackSnapshot(
            state = OneFilePlaybackState.PLAYING,
            request = workflowUri?.let { request(it) },
            probedFormat = null,
            admissionResult = null,
            transformSummary = null,
            fileDurationMs = null,
            targetFrames = null,
            terminalResult = null,
            lastError = null,
            networkDescriptor = NetworkStreamDescriptor(
                observedContentType = "audio/flac",
                rangeUnsupported = false,
                transcodingVerdict = verdict,
            ),
        )

    /** A queue snapshot whose current track is [currentUri]. */
    private fun queue(currentUri: String?) = QueueSnapshot(
        currentIndex = 0,
        queueSize = 1,
        currentTrack = currentUri?.let { request(it) },
        nextTrack = null,
        previousTrack = null,
        repeatMode = RepeatMode.OFF,
        shuffleMode = ShuffleMode.OFF,
        transitionPolicy = TransitionPolicy.PREWARMED_HARD_CUT,
        prewarmState = "IDLE",
        transitionFeasibility = null,
        lastCommitPath = null,
        currentGeneration = 0L,
    )

    // ---------------------------------------------------------------------------
    // The verdict passes through ONLY when the workflow snapshot is FOR the current track.
    // ---------------------------------------------------------------------------

    @Test
    fun `verdict reaches the boundary when workflow and current track are the same uri`() =
        runTest(testDispatcher) {
            val h = Harness()
            advanceUntilIdle()

            val uri = "http://server/stream/track-A"
            h.diagnostics.value = PlaybackDiagnostics(
                workflow = workflow(workflowUri = uri, verdict = TranscodingVerdict.Clean),
                queue = queue(currentUri = uri),
            )
            advanceUntilIdle()

            assertEquals(
                "A matched workflow snapshot must publish its verdict at the boundary",
                TranscodingVerdict.Clean,
                h.vm.staticDiagnostics.value.networkTranscodingVerdict,
            )
            assertEquals(uri, h.vm.staticDiagnostics.value.trackUri)

            h.vm.cancelScopeChildrenForTest()
        }

    @Test
    fun `a stale workflow verdict does NOT ride a torn publish onto a different current track`() =
        runTest(testDispatcher) {
            val h = Harness()
            advanceUntilIdle()

            // The torn-publish window: `workflow` still describes the PRIOR network track
            // (stale, carrying Clean), but `queue.currentTrack` has already advanced to a NEW
            // (here local-shaped) track. `workflow` is not cleared at transition, so without the
            // identity gate this stale Clean would paint a false "Verified" on the new track.
            h.diagnostics.value = PlaybackDiagnostics(
                workflow = workflow(
                    workflowUri = "http://server/stream/prior-network-track",
                    verdict = TranscodingVerdict.Clean,
                ),
                queue = queue(currentUri = "content://media/external/audio/media/99"),
            )
            advanceUntilIdle()

            assertNull(
                "The stale verdict must be gated out — the new track is NOT the one the " +
                    "workflow snapshot verified, so the peek row must read 'could not verify', " +
                    "never a false 'Verified'",
                h.vm.staticDiagnostics.value.networkTranscodingVerdict,
            )
            assertEquals(
                "content://media/external/audio/media/99",
                h.vm.staticDiagnostics.value.trackUri,
            )

            h.vm.cancelScopeChildrenForTest()
        }

    @Test
    fun `a workflow snapshot with no request uri cannot certify the current track`() =
        runTest(testDispatcher) {
            val h = Harness()
            advanceUntilIdle()

            // Workflow carries a verdict but its request (hence uriString) is null — the gate
            // has nothing to match against and must fail closed.
            h.diagnostics.value = PlaybackDiagnostics(
                workflow = workflow(workflowUri = null, verdict = TranscodingVerdict.Clean),
                queue = queue(currentUri = "http://server/stream/track-A"),
            )
            advanceUntilIdle()

            assertNull(
                "A workflow snapshot with no request uri cannot be proven to describe the " +
                    "current track — the verdict must be gated out",
                h.vm.staticDiagnostics.value.networkTranscodingVerdict,
            )

            h.vm.cancelScopeChildrenForTest()
        }

    @Test
    fun `a local session with no workflow leaves the verdict null`() =
        runTest(testDispatcher) {
            val h = Harness()
            advanceUntilIdle()

            h.diagnostics.value = PlaybackDiagnostics(
                workflow = null,
                queue = queue(currentUri = "content://media/external/audio/media/7"),
            )
            advanceUntilIdle()

            assertNull(
                "No workflow → no network verdict; the null IS the network-vs-local gate for " +
                    "the peek row",
                h.vm.staticDiagnostics.value.networkTranscodingVerdict,
            )

            h.vm.cancelScopeChildrenForTest()
        }
}
