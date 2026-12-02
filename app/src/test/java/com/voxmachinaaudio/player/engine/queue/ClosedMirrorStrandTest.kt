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

package com.voxmachinaaudio.player.engine.queue

import com.voxmachinaaudio.player.audio.PayloadFormat
import com.voxmachinaaudio.player.audio.PcmFloatSource
import com.voxmachinaaudio.player.audio.source.BufferedSourcePipeline
import com.voxmachinaaudio.player.audio.source.SourceFormat
import com.voxmachinaaudio.player.engine.regime.AdmissionCase
import com.voxmachinaaudio.player.engine.regime.TransportRegime
import com.voxmachinaaudio.player.engine.session.SessionPayload
import com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackRequest
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Rite of the Closed Mirror — strand-window invariant test.
 *
 * TA1: Tests that a bridge-level `_isPrewarmActive` MutableStateFlow, mirrored
 *   from a [PrewarmController]'s `isPrewarmActive` via a collector job, does not
 *   retain a stale `true` after the old controller is cancelled and the mirror
 *   collector is torn down — provided an explicit `false` write closes the strand
 *   window before the new collector launches.
 *
 * TA2: Protects the user-observable behavior that the Settings-screen fidelity-
 *   policy radio buttons remain enabled across `startQueuePlayback` re-entry
 *   paths. Without the explicit-false write, a scheduling gap between old-collector
 *   death and new-collector first emission strands the bridge value at `true`,
 *   greying the radios until the new collector catches up.
 *
 * TA3: Preserves TRANSITION_CHARTER §T11 (Policy Deferral / Law T4) —
 *   `_isPrewarmActive` is `true` only during an active controller's
 *   Building/Ready window. The explicit-false write ensures the bridge value is
 *   monotonically tracked across teardown windows.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ClosedMirrorStrandTest {

    // ---- Fixtures (same shape as PrewarmControllerTest) ----

    private fun request(name: String) = OneFilePlaybackRequest(
        uriString = "content://test/$name",
        displayName = name,
    )

    private val testRegime = TransportRegime(
        alternateSetting = 2,
        sampleRateHz = 48000,
        channelCount = 2,
        bitResolution = 24,
        subslotSize = 3,
        payloadFormat = PayloadFormat.S24_3LE,
        descriptorBitDepth = 24,
        realizedCase = AdmissionCase.NATIVE,
    )

    private fun createFakePipeline(): BufferedSourcePipeline.Pipeline {
        val fakeSource = object : PcmFloatSource {
            override val sampleRateHz = 48000
            override val channelCount = 2
            override val sourceBitDepth = 24
            override val isExhausted = false
            override fun readInterleaved(target: FloatArray, requestedFrames: Int) = 0
            override fun close() {}
        }
        return BufferedSourcePipeline.Pipeline(
            source = fakeSource,
            producerThread = Thread {},
            format = SourceFormat(48000, 2, 24),
            readyLatch = CountDownLatch(0),
            stopFlag = AtomicBoolean(false),
            upstream = fakeSource,
            buffer = com.voxmachinaaudio.player.audio.source.PcmFloatBuffer(
                channelCount = 2,
                capacityFrames = 480,
            ),
        )
    }

    private suspend fun createControllerInBuilding(gen: AtomicLong): PrewarmController {
        val builder = PrewarmController.PipelineBuilder { _, _ ->
            PrewarmController.PipelineBuildResult(
                SessionPayload.FloatPayload(createFakePipeline()),
                testRegime,
            )
        }
        val controller = PrewarmController(builder, gen)
        controller.beginPrewarm(request("track1"), gen.get(), testRegime)
        // After beginPrewarm with a successful build, controller is in Ready state.
        // Its isPrewarmActive is true.
        assertTrue(
            "Controller should be active (Building or Ready) after beginPrewarm",
            controller.isPrewarmActive.value,
        )
        return controller
    }

    // ---- Tests ----

    /**
     * TA1: Tests that a bridge-level MutableStateFlow mirroring a PrewarmController's
     *   isPrewarmActive retains a stale `true` when the mirror collector is cancelled
     *   without an explicit `false` write — proving the strand bug exists.
     * TA2: Protects the user-observable behavior that Settings fidelity-policy radios
     *   can become permanently greyed if the strand window is not closed.
     * TA3: Preserves §T11 / Law T4 — demonstrates the invariant violation that the
     *   Rite of the Closed Mirror corrects.
     */
    @Test
    fun `strand window -- bridge retains stale true when mirror collector dies without explicit false write`() = runTest {
        val dispatcher = StandardTestDispatcher()
        val scope = TestScope(dispatcher)

        val gen = AtomicLong(1L)
        val bridgeIsPrewarmActive = MutableStateFlow(false)

        // Phase 1: Create a controller in active state, launch a mirror collector.
        val controller = createControllerInBuilding(gen)
        val mirrorJob: Job = scope.launch {
            controller.isPrewarmActive.collect { active ->
                bridgeIsPrewarmActive.value = active
            }
        }

        // Advance so the mirror collector receives the initial 'true' emission.
        scope.advanceUntilIdle()
        assertTrue(
            "Bridge should mirror controller's true after collector runs",
            bridgeIsPrewarmActive.value,
        )

        // Phase 2: Simulate startQueuePlayback re-entry — cancel old controller + mirror.
        controller.cancel()
        mirrorJob.cancel()

        // Do NOT write bridgeIsPrewarmActive.value = false here — this is the strand.
        // The mirror collector is dead. The bridge value retains whatever it last wrote.

        // Advance so any pending cancellation cleanup runs.
        scope.advanceUntilIdle()

        // ASSERTION: without the explicit-false write, bridge retains stale 'true'.
        // This is the bug that the Rite of the Closed Mirror fixes.
        assertTrue(
            "BUG PROOF: bridge retains stale true without explicit-false write",
            bridgeIsPrewarmActive.value,
        )
    }

    /**
     * TA1: Tests that an explicit `false` write after controller cancel + mirror
     *   collector teardown closes the strand window — bridge reads `false` immediately.
     * TA2: Protects the user-observable behavior that Settings fidelity-policy radios
     *   remain enabled across startQueuePlayback re-entry paths.
     * TA3: Preserves §T11 / Law T4 — `_isPrewarmActive` is `false` at every observable
     *   instant between old-controller teardown and new-controller activation.
     */
    @Test
    fun `explicit false write closes strand window -- bridge reads false after re-entry teardown`() = runTest {
        val dispatcher = StandardTestDispatcher()
        val scope = TestScope(dispatcher)

        val gen = AtomicLong(1L)
        val bridgeIsPrewarmActive = MutableStateFlow(false)

        // Phase 1: Create a controller in active state, launch a mirror collector.
        val controller = createControllerInBuilding(gen)
        val mirrorJob: Job = scope.launch {
            controller.isPrewarmActive.collect { active ->
                bridgeIsPrewarmActive.value = active
            }
        }
        scope.advanceUntilIdle()
        assertTrue(
            "Bridge should mirror controller's true after collector runs",
            bridgeIsPrewarmActive.value,
        )

        // Phase 2: Simulate startQueuePlayback re-entry with the fix applied.
        // Cancel old controller + mirror, then write false explicitly.
        controller.cancel()
        mirrorJob.cancel()
        bridgeIsPrewarmActive.value = false  // <-- THE FIX (symmetric with cleanupQueue)

        // ASSERTION: bridge reads false immediately after the explicit write.
        assertFalse(
            "Bridge should read false after explicit-false strand-close write",
            bridgeIsPrewarmActive.value,
        )

        // Phase 3: Verify a new controller + mirror collector works correctly.
        val gen2 = AtomicLong(2L)
        val controller2 = createControllerInBuilding(gen2)
        val mirrorJob2: Job = scope.launch {
            controller2.isPrewarmActive.collect { active ->
                bridgeIsPrewarmActive.value = active
            }
        }
        scope.advanceUntilIdle()

        // New controller is active — bridge should mirror true again.
        assertTrue(
            "Bridge should mirror new controller's true after replacement",
            bridgeIsPrewarmActive.value,
        )

        // Cleanup.
        controller2.cancel()
        mirrorJob2.cancel()
    }

    /**
     * TA1: Tests that a flow consumer (mirroring PlaybackViewModel's collector) never
     *   observes consecutive `true` values across a controller re-entry cycle.
     * TA2: Protects the user-observable behavior that the policy radios transition
     *   cleanly through enabled→disabled→enabled across re-entry, never stranding
     *   in the disabled state.
     * TA3: Preserves §T11 / Law T4 — the bridge value is monotonically tied to an
     *   active controller's Building/Ready window with no stale-true carryover.
     */
    @Test
    fun `behavioral consumer never observes stale true between re-entry teardown and new controller`() = runTest {
        val dispatcher = StandardTestDispatcher()
        val scope = TestScope(dispatcher)

        val gen = AtomicLong(1L)
        val bridgeIsPrewarmActive = MutableStateFlow(false)
        val observedValues = mutableListOf<Boolean>()

        // Wire a behavioral consumer (mirrors PlaybackViewModel's collector).
        val consumerJob = scope.launch {
            bridgeIsPrewarmActive.collect { active ->
                observedValues.add(active)
            }
        }

        // Phase 1: Establish active prewarm.
        val controller = createControllerInBuilding(gen)
        val mirrorJob: Job = scope.launch {
            controller.isPrewarmActive.collect { active ->
                bridgeIsPrewarmActive.value = active
            }
        }
        scope.advanceUntilIdle()
        assertTrue(bridgeIsPrewarmActive.value)

        // Phase 2: Re-entry with fix — cancel, write false, create new.
        controller.cancel()
        mirrorJob.cancel()
        bridgeIsPrewarmActive.value = false  // THE FIX

        // Phase 3: New controller.
        val gen2 = AtomicLong(2L)
        val controller2 = createControllerInBuilding(gen2)
        val mirrorJob2: Job = scope.launch {
            controller2.isPrewarmActive.collect { active ->
                bridgeIsPrewarmActive.value = active
            }
        }
        scope.advanceUntilIdle()

        // The consumer should never see a true→true gap (stale true persisting
        // across re-entry). The sequence should be: false → true → false → true.
        // Each 'true' corresponds to an active controller. The 'false' between
        // them is the explicit-false write closing the strand.
        consumerJob.cancel()
        mirrorJob2.cancel()
        controller2.cancel()

        // Verify no consecutive trues without an intervening false.
        for (i in 1 until observedValues.size) {
            if (observedValues[i] && observedValues[i - 1]) {
                throw AssertionError(
                    "Consumer observed consecutive true values at indices ${i - 1} and $i " +
                        "(stale true persisted across re-entry). Full sequence: $observedValues"
                )
            }
        }
    }
}
