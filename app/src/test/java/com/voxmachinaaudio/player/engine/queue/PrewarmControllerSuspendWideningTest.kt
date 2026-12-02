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
import com.voxmachinaaudio.player.engine.regime.AdmissionCase
import com.voxmachinaaudio.player.engine.regime.TransportRegime
import com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.awaitCancellation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.concurrent.atomic.AtomicLong

/**
 * Rite of the Doubted Tongue, Gate 2 / Strand C (D6-A) — what widening the prewarm builder
 * to `suspend` obliges of the controller that drives it.
 *
 * Campaign: `memory/completed/campaign_rite_of_the_doubted_tongue.md`. Attestation standard:
 * `Doctrine/test_attestation_charter.md`.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PrewarmControllerSuspendWideningTest {

    private fun request(name: String) = OneFilePlaybackRequest(
        uriString = "http://server.example/stream/$name",
        displayName = name,
    )

    private val regime = TransportRegime(
        alternateSetting = 2,
        sampleRateHz = 48000,
        channelCount = 2,
        bitResolution = 24,
        subslotSize = 3,
        payloadFormat = PayloadFormat.S24_3LE,
        descriptorBitDepth = 24,
        realizedCase = AdmissionCase.NATIVE,
    )

    /**
     * TA1 (what tested): Starts a prewarm in a coroutine whose builder suspends forever,
     *   cancels the coroutine, and asserts the cancellation reaches the caller as a
     *   cancellation (the launched job ends cancelled) and the controller is NOT left
     *   reporting a failed prewarm.
     * TA2 (user-observable): When the listener skips ahead while the next track is being
     *   prepared, the stale preparation stops quietly; it is never counted as a failure that
     *   would make the following track change start from scratch instead of gaplessly.
     * TA3 (semantics): The cancellation-swallow lesson on the exact span D6-A widens
     *   (campaign §4 Cure C iii): `beginPrewarm` must rethrow CancellationException, not map
     *   it to Failed. Law G1 (every commit boundary honours the generation).
     */
    @Test
    fun `a cancelled prewarm propagates cancellation and is never reported as Failed`() = runTest {
        val controller = PrewarmController(
            pipelineBuilder = { _, _ -> awaitCancellation() },
            currentGeneration = AtomicLong(1L),
        )
        val scope = TestScope(StandardTestDispatcher())
        val job: Job = scope.launch { controller.beginPrewarm(request("a"), 1L, regime) }
        scope.advanceUntilIdle()
        assertTrue("the prewarm must be mid-build (Building)", controller.context.value is PrewarmContext.Building)

        job.cancel()
        scope.advanceUntilIdle()

        assertTrue("the cancellation must end the prewarm coroutine as cancelled", job.isCancelled)
        assertFalse(
            "a cancelled prewarm must not be mapped to Failed",
            controller.context.value is PrewarmContext.Failed,
        )
    }

    /**
     * TA1 (what tested): Gives the controller a builder that itself throws a
     *   CancellationException; asserts `beginPrewarm` lets it escape instead of returning
     *   normally with a Failed context. A second builder throwing an ordinary exception still
     *   maps to Failed (the pre-existing contract).
     * TA2 (user-observable): A genuine failure to prepare the next track (for example a
     *   refused DSD file) still sends that track to normal playback at the track change, where
     *   the listener sees its real error; only a cancelled preparation is exempt.
     * TA3 (semantics): Campaign §4 Cure C iii and §9 (prewarm refusal idiom: a thrown
     *   refusal becomes Failed, hence cold start); INV-DT-3.
     */
    @Test
    fun `an ordinary build failure still becomes Failed but a cancellation escapes`() = runTest {
        val failing = PrewarmController(
            pipelineBuilder = { _, _ -> throw IllegalStateException("DSD prewarm: refused") },
            currentGeneration = AtomicLong(1L),
        )
        failing.beginPrewarm(request("b"), 1L, regime)
        val ctx = failing.context.value
        assertTrue("refusal maps to Failed -> cold start, got $ctx", ctx is PrewarmContext.Failed)
        assertEquals("DSD prewarm: refused", (ctx as PrewarmContext.Failed).reason)

        val cancelling = PrewarmController(
            pipelineBuilder = { _, _ -> throw CancellationException("superseded") },
            currentGeneration = AtomicLong(1L),
        )
        try {
            cancelling.beginPrewarm(request("c"), 1L, regime)
            fail("a CancellationException must escape beginPrewarm")
        } catch (e: CancellationException) {
            assertEquals("superseded", e.message)
        }
        assertFalse(cancelling.context.value is PrewarmContext.Failed)
    }

    /**
     * TA1 (what tested): Runs `beginPrewarm` with a builder that suspends on a latch the test
     *   completes later; asserts the controller reports Building while suspended and Ready
     *   after the latch opens (the suspend widening preserves the lifecycle).
     * TA2 (user-observable): A next track that has to wait on the network for its header is
     *   still prepared and ready for a gapless change; the preparation neither gives up early
     *   nor never finishes.
     * TA3 (semantics): Sub-charter Laws G1/G2/P1-P6 lifecycle (Building then Ready under a
     *   stable generation), as already pinned for the synchronous builder in
     *   `PrewarmControllerTest`.
     */
    @Test
    fun `a suspending builder moves the controller from Building to Ready`() = runTest {
        val gate = CompletableDeferred<Unit>()
        val pipeline = com.voxmachinaaudio.player.engine.session.SessionPayload.FloatPayload(
            com.voxmachinaaudio.player.audio.source.BufferedSourcePipeline.Pipeline(
                source = object : com.voxmachinaaudio.player.audio.PcmFloatSource {
                    override val sampleRateHz = 48000
                    override val channelCount = 2
                    override val sourceBitDepth = 24
                    override val isExhausted = false
                    override fun readInterleaved(target: FloatArray, requestedFrames: Int) = 0
                    override fun close() {}
                },
                producerThread = Thread {},
                format = com.voxmachinaaudio.player.audio.source.SourceFormat(48000, 2, 24),
                readyLatch = java.util.concurrent.CountDownLatch(0),
                stopFlag = java.util.concurrent.atomic.AtomicBoolean(false),
                upstream = object : com.voxmachinaaudio.player.audio.PcmFloatSource {
                    override val sampleRateHz = 48000
                    override val channelCount = 2
                    override val sourceBitDepth = 24
                    override val isExhausted = false
                    override fun readInterleaved(target: FloatArray, requestedFrames: Int) = 0
                    override fun close() {}
                },
                buffer = com.voxmachinaaudio.player.audio.source.PcmFloatBuffer(channelCount = 2, capacityFrames = 480),
            ),
        )
        val controller = PrewarmController(
            pipelineBuilder = { _, _ ->
                gate.await()
                PrewarmController.PipelineBuildResult(payload = pipeline, regime = regime)
            },
            currentGeneration = AtomicLong(1L),
        )
        val scope = TestScope(StandardTestDispatcher())
        scope.launch { controller.beginPrewarm(request("d"), 1L, regime) }
        scope.advanceUntilIdle()
        assertTrue("suspended mid-build -> Building", controller.context.value is PrewarmContext.Building)

        gate.complete(Unit)
        scope.advanceUntilIdle()
        assertTrue("after the build returns -> Ready", controller.context.value is PrewarmContext.Ready)
    }
}
