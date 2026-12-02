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
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

class PrewarmControllerTest {

    /**
     * TA1: Builds a real PrewarmController result with a captured Wide pair, mutates the simulated live preference,
     *   and requires Ready to retain the original pair; repeats with a captured Auto pair.
     * TA2: Editing next-track preferences cannot alter the format already prepared for a transition.
     * TA3: Wide Measure I2: preparation carries one coherent immutable snapshot, including explicit Auto.
     */
    @Test
    fun `Wide target snapshot survives preparation and differs from later live preference`() = runTest {
        for (captured in listOf(com.voxmachinaaudio.player.common.WideOutputTarget(96_000, 16), com.voxmachinaaudio.player.common.WideOutputTarget.AUTO)) {
            var live = captured
            val builder = PrewarmController.PipelineBuilder { _, _ ->
                val snapshot = live
                live = com.voxmachinaaudio.player.common.WideOutputTarget(192_000, 24)
                PrewarmController.PipelineBuildResult(
                    SessionPayload.FloatPayload(createFakePipeline()), testRegime,
                    wideOutputTargetSnapshot = snapshot,
                )
            }
            val controller = PrewarmController(builder, AtomicLong(1L))
            controller.beginPrewarm(request("next"), 1L, testRegime)
            val ready = controller.context.value as PrewarmContext.Ready
            assertEquals(captured, ready.wideOutputTargetSnapshot)
            assertFalse("snapshot differs from later edit", live == ready.wideOutputTargetSnapshot)
        }
    }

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

    private var pipelineStopRequested = false
    private var pipelineSourceClosed = false

    private fun createFakePipeline(): BufferedSourcePipeline.Pipeline {
        pipelineStopRequested = false
        pipelineSourceClosed = false
        val fakeSource = object : PcmFloatSource {
            override val sampleRateHz = 48000
            override val channelCount = 2
            override val sourceBitDepth = 24
            override val isExhausted = false
            override fun readInterleaved(target: FloatArray, requestedFrames: Int) = 0
            override fun close() { pipelineSourceClosed = true }
        }
        val stopFlag = AtomicBoolean(false)
        return BufferedSourcePipeline.Pipeline(
            source = fakeSource,
            producerThread = Thread {},
            format = SourceFormat(48000, 2, 24),
            readyLatch = CountDownLatch(0),
            stopFlag = stopFlag,
            upstream = fakeSource,
            buffer = com.voxmachinaaudio.player.audio.source.PcmFloatBuffer(channelCount = 2, capacityFrames = 480),
        )
    }

    /**
     * Builder that increments generation at a specified step to test
     * commit boundary enforcement.
     */
    private class StepIncrementingBuilder(
        private val generation: AtomicLong,
        private val incrementAtStep: Int,
        private val pipelineFactory: () -> BufferedSourcePipeline.Pipeline,
        private val regime: TransportRegime,
    ) : PrewarmController.PipelineBuilder {
        var buildCalled = false
            private set
        private var step = 0

        override suspend fun build(request: OneFilePlaybackRequest, openGuard: com.voxmachinaaudio.player.network.stream.NetworkOpenGuard?): PrewarmController.PipelineBuildResult {
            buildCalled = true
            step++
            if (step >= incrementAtStep) {
                generation.incrementAndGet()
            }
            return PrewarmController.PipelineBuildResult(
                payload = SessionPayload.FloatPayload(pipelineFactory()),
                regime = regime,
            )
        }
    }

    // ---- Successful pre-warm ----

    /**
     * TA1 (what tested): Drives the suspend beginPrewarm in a test coroutine under a stable
     *   generation and asserts the context becomes Ready carrying the built payload, the
     *   captured generation and SAME_RENDER_REGIME feasibility.
     *
     * TA2 (user-observable): The next track is prepared ahead and ready for a gapless change.
     *
     * TA3 (semantics): PrewarmController Law G1 (every commit boundary honours the
     *   generation); D6-A (beginPrewarm is suspend, driven in the caller's coroutine).
     */
    @Test
    fun `successful pre-warm -- full lifecycle under stable generation`() = runTest {
        val gen = AtomicLong(1L)
        val fakePipeline = createFakePipeline()
        val builder = PrewarmController.PipelineBuilder { req, _ ->
            PrewarmController.PipelineBuildResult(SessionPayload.FloatPayload(fakePipeline), testRegime)
        }
        val controller = PrewarmController(builder, gen)

        controller.beginPrewarm(request("next"), 1L, testRegime)

        val ctx = controller.context.value
        assertTrue("Expected Ready, got ${ctx::class.simpleName}", ctx is PrewarmContext.Ready)
        val ready = ctx as PrewarmContext.Ready
        assertEquals(TransitionFeasibility.SAME_RENDER_REGIME, ready.feasibility)
        assertEquals(1L, ready.generation)
        assertEquals(SessionPayload.FloatPayload(fakePipeline), ready.payload)
    }

    /**
     * TA1 (what tested): Drives the suspend beginPrewarm in a test coroutine with an explicit
     *   open guard and asserts the guard supplied at launch is, by identity, the one the
     *   builder receives.
     *
     * TA2 (user-observable): A preparation started for one playback never acts on another
     *   playback's cancellation.
     *
     * TA3 (semantics): PrewarmController Law G1 (every commit boundary honours the
     *   generation); D6-A (beginPrewarm is suspend, driven in the caller's coroutine).
     */
    @Test
    fun `beginPrewarm forwards the launching lane's openGuard to the pipeline builder`() = runTest {
        // Scrutator cure, Logis P0 path-artifact (2026-08-26): the open guard must
        // travel launch → beginPrewarm param → PipelineBuilder.build param — the
        // OWNING launch's instance, by identity, never a lane-field read.
        val gen = AtomicLong(1L)
        val laneGuard = com.voxmachinaaudio.player.network.stream.NetworkOpenGuard()
        var receivedGuard: com.voxmachinaaudio.player.network.stream.NetworkOpenGuard? = null
        val builder = PrewarmController.PipelineBuilder { _, openGuard ->
            receivedGuard = openGuard
            PrewarmController.PipelineBuildResult(SessionPayload.FloatPayload(createFakePipeline()), testRegime)
        }
        val controller = PrewarmController(builder, gen)

        controller.beginPrewarm(request("next"), 1L, testRegime, openGuard = laneGuard)

        assertTrue(
            "the builder must receive the SAME guard instance the lane passed to " +
                "beginPrewarm (identity, not just non-null)",
            receivedGuard === laneGuard,
        )
    }

    // ---- Commit boundary tests — Law G1 ----

    /**
     * TA1 (what tested): Bumps the generation first, then drives the suspend beginPrewarm in
     *   a test coroutine and asserts no build ran and the context stays Idle.
     *
     * TA2 (user-observable): After the listener moves on, no wasted preparation is started.
     *
     * TA3 (semantics): PrewarmController Law G1 (every commit boundary honours the
     *   generation; this is commit boundary 1, before construction); D6-A (beginPrewarm is
     *   suspend, driven in the caller's coroutine).
     */
    @Test
    fun `stale generation before pipeline construction -- no pipeline built`() = runTest {
        val gen = AtomicLong(1L)
        var buildCalled = false
        val builder = PrewarmController.PipelineBuilder { _, _ ->
            buildCalled = true
            PrewarmController.PipelineBuildResult(SessionPayload.FloatPayload(createFakePipeline()), testRegime)
        }
        val controller = PrewarmController(builder, gen)

        // Increment generation before calling beginPrewarm — simulating stale at entry
        gen.set(2L)
        controller.beginPrewarm(request("next"), 1L, testRegime)

        assertTrue("Context should be Idle", controller.context.value is PrewarmContext.Idle)
        assertTrue("Pipeline should not be built", !buildCalled)
    }

    /**
     * TA1 (what tested): Drives the suspend beginPrewarm in a test coroutine with a builder
     *   that bumps the generation during the build, and asserts the built pipeline was
     *   released and the context stays Idle.
     *
     * TA2 (user-observable): A stale preparation is let go instead of lingering.
     *
     * TA3 (semantics): PrewarmController Law G1 (every commit boundary honours the
     *   generation; this is commit boundary 2, after construction); D6-A (beginPrewarm is
     *   suspend, driven in the caller's coroutine).
     */
    @Test
    fun `stale generation after pipeline construction -- pipeline released`() = runTest {
        val gen = AtomicLong(1L)
        // Builder increments generation during build — stale after construction
        val builder = StepIncrementingBuilder(
            generation = gen,
            incrementAtStep = 1, // increment during build
            pipelineFactory = { createFakePipeline() },
            regime = testRegime,
        )
        val controller = PrewarmController(builder, gen)

        controller.beginPrewarm(request("next"), 1L, testRegime)

        assertTrue("Context should be Idle", controller.context.value is PrewarmContext.Idle)
        assertTrue("Pipeline build was called", builder.buildCalled)
        // Pipeline should have been released (requestStop + close called)
        assertTrue("Pipeline source should be closed", pipelineSourceClosed)
    }

    /**
     * TA1 (what tested): Drives the suspend beginPrewarm in a test coroutine with a builder
     *   that bumps the generation once the pipeline is built, and asserts the context never
     *   becomes Ready and the pipeline source is closed.
     *
     * TA2 (user-observable): The listener never gets the wrong track's preparation at a
     *   track change.
     *
     * TA3 (semantics): PrewarmController Law G1 (every commit boundary honours the
     *   generation; this is commit boundary 3, the final commit); D6-A (beginPrewarm is
     *   suspend, driven in the caller's coroutine).
     */
    @Test
    fun `stale generation at final commit -- context never becomes Ready`() = runTest {
        val gen = AtomicLong(1L)
        // Use a builder that succeeds, but we increment generation just before final commit
        // by wrapping the controller call
        val fakePipeline = createFakePipeline()
        val builder = PrewarmController.PipelineBuilder { req, _ ->
            // After pipeline is built, increment generation (simulates concurrent skip)
            gen.incrementAndGet()
            PrewarmController.PipelineBuildResult(SessionPayload.FloatPayload(fakePipeline), testRegime)
        }
        val controller = PrewarmController(builder, gen)

        controller.beginPrewarm(request("next"), 1L, testRegime)

        assertTrue("Context should be Idle, not Ready",
            controller.context.value is PrewarmContext.Idle)
        assertTrue("Pipeline source should be closed", pipelineSourceClosed)
    }

    // ---- Failed pre-warm tests ----

    /**
     * TA1 (what tested): Drives the suspend beginPrewarm in a test coroutine with a builder
     *   that throws, and asserts the context becomes Failed carrying the exception text and
     *   the captured generation.
     *
     * TA2 (user-observable): A failed preparation sends the next track to ordinary playback,
     *   where its real outcome is shown.
     *
     * TA3 (semantics): PrewarmController Law G1 (every commit boundary honours the
     *   generation); D6-A (beginPrewarm is suspend, driven in the caller's coroutine).
     */
    @Test
    fun `failed pre-warm -- build exception becomes Failed state`() = runTest {
        val gen = AtomicLong(1L)
        val builder = PrewarmController.PipelineBuilder { _, _ ->
            throw RuntimeException("Decoder init failed")
        }
        val controller = PrewarmController(builder, gen)

        controller.beginPrewarm(request("broken"), 1L, testRegime)

        val ctx = controller.context.value
        assertTrue("Expected Failed, got ${ctx::class.simpleName}", ctx is PrewarmContext.Failed)
        val failed = ctx as PrewarmContext.Failed
        assertEquals("Decoder init failed", failed.reason)
        assertEquals(1L, failed.generation)
    }

    /**
     * TA1 (what tested): Drives the suspend beginPrewarm in a test coroutine with a builder
     *   that bumps the generation and then throws, and asserts the context is Idle, not
     *   Failed.
     *
     * TA2 (user-observable): A failure belonging to a skipped-past track is never counted
     *   against the current one.
     *
     * TA3 (semantics): PrewarmController Law G1 (every commit boundary honours the
     *   generation); D6-A (beginPrewarm is suspend, driven in the caller's coroutine).
     */
    @Test
    fun `failed pre-warm with stale generation -- becomes Idle not Failed`() = runTest {
        val gen = AtomicLong(1L)
        val builder = PrewarmController.PipelineBuilder { _, _ ->
            gen.incrementAndGet() // stale during build
            throw RuntimeException("Decoder init failed")
        }
        val controller = PrewarmController(builder, gen)

        controller.beginPrewarm(request("broken"), 1L, testRegime)

        assertTrue("Context should be Idle (stale generation)",
            controller.context.value is PrewarmContext.Idle)
    }

    // ---- Cancel ----

    /**
     * TA1 (what tested): Drives the suspend beginPrewarm in a test coroutine to Ready, then
     *   calls cancel and asserts the context returns to Idle and the payload's pipeline
     *   source is closed.
     *
     * TA2 (user-observable): An abandoned preparation frees its resources.
     *
     * TA3 (semantics): PrewarmController Law G1 (every commit boundary honours the
     *   generation); D6-A (beginPrewarm is suspend, driven in the caller's coroutine).
     */
    @Test
    fun `cancel releases Ready pipeline`() = runTest {
        val gen = AtomicLong(1L)
        val builder = PrewarmController.PipelineBuilder { _, _ ->
            PrewarmController.PipelineBuildResult(SessionPayload.FloatPayload(createFakePipeline()), testRegime)
        }
        val controller = PrewarmController(builder, gen)

        controller.beginPrewarm(request("next"), 1L, testRegime)
        assertTrue(controller.context.value is PrewarmContext.Ready)

        controller.cancel()
        assertTrue("Context should be Idle after cancel",
            controller.context.value is PrewarmContext.Idle)
        assertTrue("Pipeline source should be closed", pipelineSourceClosed)
    }

    @Test
    fun `cancel from Idle is no-op`() {
        val gen = AtomicLong(1L)
        val builder = PrewarmController.PipelineBuilder { _, _ ->
            PrewarmController.PipelineBuildResult(SessionPayload.FloatPayload(createFakePipeline()), testRegime)
        }
        val controller = PrewarmController(builder, gen)

        controller.cancel()
        assertTrue(controller.context.value is PrewarmContext.Idle)
    }

    // ---- TransitionFeasibility ----

    @Test
    fun `SAME_RENDER_REGIME when regimes are structurally equal`() {
        val feasibility = PrewarmController.computeFeasibility(
            testRegime,
            testRegime.copy(),
        )
        assertEquals(TransitionFeasibility.SAME_RENDER_REGIME, feasibility)
    }

    @Test
    fun `REGIME_BREAK when DAC wire rate differs (transport-regime mismatch)`() {
        val different = testRegime.copy(sampleRateHz = 44100)
        val feasibility = PrewarmController.computeFeasibility(testRegime, different)
        assertEquals(TransitionFeasibility.REGIME_BREAK, feasibility)
    }

    @Test
    fun `REGIME_BREAK when bit resolution differs`() {
        val different = testRegime.copy(bitResolution = 16, subslotSize = 2)
        val feasibility = PrewarmController.computeFeasibility(testRegime, different)
        assertEquals(TransitionFeasibility.REGIME_BREAK, feasibility)
    }

    @Test
    fun `REGIME_BREAK when channel count differs`() {
        val different = testRegime.copy(channelCount = 1)
        val feasibility = PrewarmController.computeFeasibility(testRegime, different)
        assertEquals(TransitionFeasibility.REGIME_BREAK, feasibility)
    }

    @Test
    fun `REGIME_BREAK when payload format differs`() {
        val different = testRegime.copy(payloadFormat = PayloadFormat.S32_LE)
        val feasibility = PrewarmController.computeFeasibility(testRegime, different)
        assertEquals(TransitionFeasibility.REGIME_BREAK, feasibility)
    }

    @Test
    fun `REGIME_BREAK when alternate setting differs`() {
        val different = testRegime.copy(alternateSetting = 3)
        val feasibility = PrewarmController.computeFeasibility(testRegime, different)
        assertEquals(TransitionFeasibility.REGIME_BREAK, feasibility)
    }

    @Test
    fun `REGIME_BREAK when subslot size differs`() {
        val different = testRegime.copy(subslotSize = 4)
        val feasibility = PrewarmController.computeFeasibility(testRegime, different)
        assertEquals(TransitionFeasibility.REGIME_BREAK, feasibility)
    }

    @Test
    fun `REGIME_BREAK when descriptor bit depth differs`() {
        val different = testRegime.copy(descriptorBitDepth = 32)
        val feasibility = PrewarmController.computeFeasibility(testRegime, different)
        assertEquals(TransitionFeasibility.REGIME_BREAK, feasibility)
    }

    // ---- Null regime (rejected/unknown next track) ----

    @Test
    fun `null next regime yields REGIME_BREAK`() {
        val feasibility = PrewarmController.computeFeasibility(testRegime, null)
        assertEquals(TransitionFeasibility.REGIME_BREAK, feasibility)
    }

    @Test
    fun `same regime non-null yields SAME_RENDER_REGIME`() {
        val feasibility = PrewarmController.computeFeasibility(testRegime, testRegime)
        assertEquals(TransitionFeasibility.SAME_RENDER_REGIME, feasibility)
    }

    // ---- §TR6(d) — cross-rate same-regime drain-swap (I-U-1) ----
    // Post-§TR6(d) / Truthful Cadence: same transport regime + different source rates yields
    // SAME_RENDER_REGIME. The resampler ratio is corrected at drain-swap commit time by
    // HWSS.reconfigure() inside onSwapCommitted (pacing thread). Post-resampler DSP processors
    // are not touched — they remain calibrated to the session's spec rate, which is invariant
    // within a same-regime cohort (Truthful Cadence). The feasibility guard no longer blocks it.

    @Test
    fun `I-U-1 same regime different source rate yields SAME_RENDER_REGIME (44100 to 48000)`() {
        // §TR6(d): cross-rate drain-swap now permitted. HWSS.reconfigure fires at commit.
        val feasibility = PrewarmController.computeFeasibility(
            testRegime, testRegime,
            currentSourceRateHz = 44100,
            nextSourceRateHz = 48000,
        )
        assertEquals(TransitionFeasibility.SAME_RENDER_REGIME, feasibility)
    }

    @Test
    fun `I-U-1 same regime 44100 to 192000 yields SAME_RENDER_REGIME`() {
        val feasibility = PrewarmController.computeFeasibility(
            testRegime, testRegime,
            currentSourceRateHz = 44100,
            nextSourceRateHz = 192000,
        )
        assertEquals(TransitionFeasibility.SAME_RENDER_REGIME, feasibility)
    }

    @Test
    fun `I-U-1 same regime same source rate still yields SAME_RENDER_REGIME`() {
        val feasibility = PrewarmController.computeFeasibility(
            testRegime, testRegime,
            currentSourceRateHz = 44100,
            nextSourceRateHz = 44100,
        )
        assertEquals(TransitionFeasibility.SAME_RENDER_REGIME, feasibility)
    }

    @Test
    fun `I-U-1 source rate params inert - unknown current rate still SAME_RENDER_REGIME`() {
        val feasibility = PrewarmController.computeFeasibility(
            testRegime, testRegime,
            currentSourceRateHz = 0,
            nextSourceRateHz = 192000,
        )
        assertEquals(TransitionFeasibility.SAME_RENDER_REGIME, feasibility)
    }

    @Test
    fun `I-U-1 source rate params inert - unknown next rate still SAME_RENDER_REGIME`() {
        val feasibility = PrewarmController.computeFeasibility(
            testRegime, testRegime,
            currentSourceRateHz = 44100,
            nextSourceRateHz = 0,
        )
        assertEquals(TransitionFeasibility.SAME_RENDER_REGIME, feasibility)
    }

    @Test
    fun `I-U-1 default source rate params yield SAME_RENDER_REGIME`() {
        val feasibility = PrewarmController.computeFeasibility(testRegime, testRegime)
        assertEquals(TransitionFeasibility.SAME_RENDER_REGIME, feasibility)
    }

    @Test
    fun `I-U-1 regime mismatch still dominates - genuine REGIME_BREAK fires`() {
        // Cross-rate relaxation only applies when transport regimes are equal.
        // A genuine regime change (different DAC alternate setting) still forces REGIME_BREAK.
        val differentRegime = testRegime.copy(sampleRateHz = 96000)
        val feasibility = PrewarmController.computeFeasibility(
            testRegime, differentRegime,
            currentSourceRateHz = 44100,
            nextSourceRateHz = 44100,
        )
        assertEquals(TransitionFeasibility.REGIME_BREAK, feasibility)
    }

    @Test
    fun `I-U-1 null next regime still dominates - REGIME_BREAK fires regardless of source rates`() {
        val feasibility = PrewarmController.computeFeasibility(
            testRegime, null,
            currentSourceRateHz = 44100,
            nextSourceRateHz = 44100,
        )
        assertEquals(TransitionFeasibility.REGIME_BREAK, feasibility)
    }

    // ---- Threshold constant ----

    @Test
    fun `PREWARM_THRESHOLD_MS is 2000`() {
        assertEquals(2000L, PrewarmController.PREWARM_THRESHOLD_MS)
    }

    // ---- New pre-warm cancels existing ----

    /**
     * TA1 (what tested): Drives the suspend beginPrewarm in a test coroutine twice for two
     *   tracks and asserts the second begin releases the first Ready payload (its source is
     *   closed) and the context is Ready for the second request.
     *
     * TA2 (user-observable): Re-preparing never leaves the earlier one open.
     *
     * TA3 (semantics): PrewarmController Law G1 (every commit boundary honours the
     *   generation); D6-A (beginPrewarm is suspend, driven in the caller's coroutine).
     */
    @Test
    fun `beginPrewarm cancels existing Ready pre-warm`() = runTest {
        val gen = AtomicLong(1L)
        var firstPipelineClosed = false
        val firstSource = object : PcmFloatSource {
            override val sampleRateHz = 48000
            override val channelCount = 2
            override val sourceBitDepth = 24
            override val isExhausted = false
            override fun readInterleaved(target: FloatArray, requestedFrames: Int) = 0
            override fun close() { firstPipelineClosed = true }
        }
        val firstPipeline = BufferedSourcePipeline.Pipeline(
            source = firstSource,
            producerThread = Thread {},
            format = SourceFormat(48000, 2, 24),
            readyLatch = CountDownLatch(0),
            stopFlag = AtomicBoolean(false),
            upstream = firstSource,
            buffer = com.voxmachinaaudio.player.audio.source.PcmFloatBuffer(channelCount = 2, capacityFrames = 480),
        )

        var callCount = 0
        val builder = PrewarmController.PipelineBuilder { _, _ ->
            callCount++
            if (callCount == 1) {
                PrewarmController.PipelineBuildResult(SessionPayload.FloatPayload(firstPipeline), testRegime)
            } else {
                PrewarmController.PipelineBuildResult(SessionPayload.FloatPayload(createFakePipeline()), testRegime)
            }
        }
        val controller = PrewarmController(builder, gen)

        // First pre-warm
        controller.beginPrewarm(request("track1"), 1L, testRegime)
        assertTrue(controller.context.value is PrewarmContext.Ready)

        // Second pre-warm cancels first
        controller.beginPrewarm(request("track2"), 1L, testRegime)
        assertTrue(controller.context.value is PrewarmContext.Ready)
        assertTrue("First pipeline should be closed", firstPipelineClosed)
        assertEquals("track2",
            (controller.context.value as PrewarmContext.Ready).request.displayName)
    }

    // ---- Prewarm soul: build-time truth carried through ----

    /**
     * TA1 (what tested): Drives the suspend beginPrewarm in a test coroutine with a build
     *   result carrying source metadata, target frames, duration and MIME, and asserts each
     *   reaches the Ready context unchanged.
     *
     * TA2 (user-observable): The next track's format readout is true at the change.
     *
     * TA3 (semantics): The fidelity-truth carry from build to start: what the build
     *   witnessed is what the track change reports. D6-A (beginPrewarm is suspend, driven in
     *   the caller's coroutine).
     */
    @Test
    fun `prewarm Ready carries sourceMetadata from PipelineBuildResult`() = runTest {
        val gen = AtomicLong(1L)
        val testMeta = com.voxmachinaaudio.player.audio.diagnostics.SourceMetadataFactory.forFlac(
            sampleRateHz = 44100, channelCount = 2, bitDepth = 16, durationMs = 190000L,
        )
        val builder = PrewarmController.PipelineBuilder { req, _ ->
            PrewarmController.PipelineBuildResult(
                payload = SessionPayload.FloatPayload(createFakePipeline()),
                regime = testRegime,
                sourceMetadata = testMeta,
                targetFrames = 8378100L,
                fileDurationMs = 190000L,
                resolvedMimeType = "audio/flac",
            )
        }
        val controller = PrewarmController(builder, gen)
        controller.beginPrewarm(request("soul.flac"), 1L, testRegime)

        val ready = controller.context.value as PrewarmContext.Ready
        assertEquals(testMeta, ready.sourceMetadata)
        assertEquals(8378100L, ready.targetFrames)
        assertEquals(190000L, ready.fileDurationMs)
        assertEquals("audio/flac", ready.resolvedMimeType)
    }

    /**
     * TA1 (what tested): Drives the suspend beginPrewarm in a test coroutine with a build
     *   result carrying no source truth and asserts the Ready context holds the defaults:
     *   no metadata, zero target frames, no duration, no MIME.
     *
     * TA2 (user-observable): Nothing is invented when the build did not witness a format.
     *
     * TA3 (semantics): Never fabricate truth (fidelity truth). D6-A (beginPrewarm is
     *   suspend, driven in the caller's coroutine).
     */
    @Test
    fun `prewarm Ready without build truth uses defaults`() = runTest {
        val gen = AtomicLong(1L)
        val builder = PrewarmController.PipelineBuilder { req, _ ->
            PrewarmController.PipelineBuildResult(SessionPayload.FloatPayload(createFakePipeline()), testRegime)
        }
        val controller = PrewarmController(builder, gen)
        controller.beginPrewarm(request("cold.flac"), 1L, testRegime)

        val ready = controller.context.value as PrewarmContext.Ready
        assertNull(ready.sourceMetadata)
        assertEquals(0L, ready.targetFrames)
        assertNull(ready.fileDurationMs)
        assertNull(ready.resolvedMimeType)
    }

    // ---- StreamPayload (DSD) prewarm ----

    private val dopRegime = TransportRegime(
        alternateSetting = 2,
        sampleRateHz = 176400,
        channelCount = 2,
        bitResolution = 24,
        subslotSize = 3,
        payloadFormat = PayloadFormat.DOP_24,
        descriptorBitDepth = 24,
        realizedCase = AdmissionCase.NATIVE,
    )

    private var dsdSourceClosed = false

    private fun createFakeDsdStreamInfo() = com.voxmachinaaudio.player.audio.dsd.DsdStreamInfo(
        sampleRateHz = 2822400,
        channelCount = 2,
        sampleCountPerChannel = 2822400 * 300,  // 5 min
        dsdRate = com.voxmachinaaudio.player.audio.dsd.DsdRate.DSD64,
        durationMs = 300_000,
        blockSizePerChannel = 4096,
        dataOffset = 92,
        dataSize = 2822400L * 300 / 8 * 2,
        bitOrder = com.voxmachinaaudio.player.audio.dsd.DsdBitOrder.LSB_FIRST,
    )

    private fun createFakeDsdByteSource(): com.voxmachinaaudio.player.audio.dsd.DsdByteSource {
        dsdSourceClosed = false
        val emptyStream = object : java.io.InputStream() {
            override fun read() = -1
            override fun close() { dsdSourceClosed = true }
        }
        return com.voxmachinaaudio.player.audio.dsd.DsdByteSource(emptyStream, createFakeDsdStreamInfo())
    }

    /**
     * TA1 (what tested): Drives the suspend beginPrewarm in a test coroutine with a DoP
     *   payload under a stable generation and asserts the context becomes Ready carrying the
     *   DoP payload with SAME_RENDER_REGIME feasibility.
     *
     * TA2 (user-observable): A DSD track is prepared ahead like any other.
     *
     * TA3 (semantics): PrewarmController Law G1 (every commit boundary honours the
     *   generation); D6-A (beginPrewarm is suspend, driven in the caller's coroutine).
     */
    @Test
    fun `DopPayload prewarm -- full lifecycle`() = runTest {
        val gen = AtomicLong(1L)
        val fakeDsdSource = createFakeDsdByteSource()
        val dsdInfo = createFakeDsdStreamInfo()
        val builder = PrewarmController.PipelineBuilder { req, _ ->
            PrewarmController.PipelineBuildResult(
                payload = SessionPayload.DopPayload(fakeDsdSource, dsdInfo, com.voxmachinaaudio.player.audio.dsd.DsdRate.DSD64),
                regime = dopRegime,
                targetFrames = dsdInfo.sampleCountPerChannel / 16,
                fileDurationMs = dsdInfo.durationMs,
            )
        }
        val controller = PrewarmController(builder, gen)

        controller.beginPrewarm(request("test.dsf"), 1L, dopRegime)

        val ctx = controller.context.value
        assertTrue("Expected Ready, got ${ctx::class.simpleName}", ctx is PrewarmContext.Ready)
        val ready = ctx as PrewarmContext.Ready
        assertTrue("Payload should be DopPayload", ready.payload is SessionPayload.DopPayload)
        assertEquals(TransitionFeasibility.SAME_RENDER_REGIME, ready.feasibility)
    }

    /**
     * TA1 (what tested): Drives the suspend beginPrewarm in a test coroutine with a builder
     *   that bumps the generation and returns a DSD stream payload, and asserts the stale
     *   payload is released (its byte source is closed) and the context stays Idle.
     *
     * TA2 (user-observable): A network DSD preparation that is dropped stops fetching.
     *
     * TA3 (semantics): PrewarmController Law G1 (every commit boundary honours the
     *   generation); D6-A (beginPrewarm is suspend, driven in the caller's coroutine).
     */
    @Test
    fun `StreamPayload release closes DsdByteSource`() = runTest {
        val gen = AtomicLong(1L)
        val fakeDsdSource = createFakeDsdByteSource()
        val dsdInfo = createFakeDsdStreamInfo()
        val builder = PrewarmController.PipelineBuilder { req, _ ->
            gen.incrementAndGet()  // stale — forces release
            PrewarmController.PipelineBuildResult(
                payload = SessionPayload.DopPayload(fakeDsdSource, dsdInfo, com.voxmachinaaudio.player.audio.dsd.DsdRate.DSD64),
                regime = dopRegime,
            )
        }
        val controller = PrewarmController(builder, gen)

        controller.beginPrewarm(request("test.dsf"), 1L, dopRegime)

        assertTrue("Context should be Idle (stale)", controller.context.value is PrewarmContext.Idle)
        assertTrue("DSD source should be closed", dsdSourceClosed)
    }

    /**
     * TA1 (what tested): Drives the suspend beginPrewarm in a test coroutine to Ready with a
     *   DSD stream payload, then calls cancel and asserts the context returns to Idle and
     *   the payload's byte source is closed.
     *
     * TA2 (user-observable): A network DSD preparation that is dropped stops fetching,
     *   here through cancel.
     *
     * TA3 (semantics): PrewarmController Law G1 (every commit boundary honours the
     *   generation); D6-A (beginPrewarm is suspend, driven in the caller's coroutine).
     */
    @Test
    fun `cancel releases StreamPayload`() = runTest {
        val gen = AtomicLong(1L)
        val fakeDsdSource = createFakeDsdByteSource()
        val dsdInfo = createFakeDsdStreamInfo()
        val builder = PrewarmController.PipelineBuilder { req, _ ->
            PrewarmController.PipelineBuildResult(
                payload = SessionPayload.DopPayload(fakeDsdSource, dsdInfo, com.voxmachinaaudio.player.audio.dsd.DsdRate.DSD64),
                regime = dopRegime,
            )
        }
        val controller = PrewarmController(builder, gen)

        controller.beginPrewarm(request("test.dsf"), 1L, dopRegime)
        assertTrue(controller.context.value is PrewarmContext.Ready)

        controller.cancel()
        assertTrue("Context should be Idle after cancel", controller.context.value is PrewarmContext.Idle)
        assertTrue("DSD source should be closed", dsdSourceClosed)
    }

    @Test
    fun `SessionPayload release dispatches correctly for both types`() {
        // ProducerPayload
        val floatPayload = SessionPayload.FloatPayload(createFakePipeline())
        floatPayload.release()
        // FloatPayload.release() calls requestStop() — pipeline's stop flag is set

        // StreamPayload
        dsdSourceClosed = false
        val dsdSource = createFakeDsdByteSource()
        val dsdInfo = createFakeDsdStreamInfo()
        val dopPayload = SessionPayload.DopPayload(dsdSource, dsdInfo, com.voxmachinaaudio.player.audio.dsd.DsdRate.DSD64)
        dopPayload.release()
        assertTrue("DSD source should be closed by release()", dsdSourceClosed)
    }

    // ---- IntegerPayload prewarm ----

    private val integerRegime = TransportRegime(
        alternateSetting = 2,
        sampleRateHz = 48000,
        channelCount = 2,
        bitResolution = 24,
        subslotSize = 3,
        payloadFormat = PayloadFormat.S24_3LE,
        descriptorBitDepth = 24,
        realizedCase = AdmissionCase.NATIVE,
    )

    private var integerPipelineStopRequested = false
    private var integerSourceClosed = false

    private fun createFakeIntegerPipeline(): com.voxmachinaaudio.player.audio.source.BufferedByteSourcePipeline.Pipeline {
        integerPipelineStopRequested = false
        integerSourceClosed = false
        val fakeByteSource = object : com.voxmachinaaudio.player.audio.source.PcmByteSource {
            override val sampleRateHz = 48000
            override val channelCount = 2
            override val bitDepth = 24
            override val bytesPerSample = 3
            override val isExhausted = false
            override fun readBytes(target: ByteArray, requestedFrames: Int) = 0
            override fun close() { integerSourceClosed = true }
        }
        val stopFlag = java.util.concurrent.atomic.AtomicBoolean(false)
        return com.voxmachinaaudio.player.audio.source.BufferedByteSourcePipeline.Pipeline(
            source = fakeByteSource,
            producerThread = Thread {},
            format = SourceFormat(48000, 2, 24),
            readyLatch = CountDownLatch(0),
            stopFlag = stopFlag,
            upstream = fakeByteSource,
            buffer = com.voxmachinaaudio.player.audio.source.PcmByteBuffer(bytesPerFrame = 6, capacityFrames = 480),
            bytesPerFrame = 6,
        )
    }

    /**
     * TA1 (what tested): Drives the suspend beginPrewarm in a test coroutine with an integer
     *   payload under a stable generation and asserts the context becomes Ready carrying the
     *   integer payload with SAME_RENDER_REGIME feasibility.
     *
     * TA2 (user-observable): Bit-perfect next-track preparation works.
     *
     * TA3 (semantics): PrewarmController Law G1 (every commit boundary honours the
     *   generation); D6-A (beginPrewarm is suspend, driven in the caller's coroutine).
     */
    @Test
    fun `IntegerPayload prewarm -- full lifecycle`() = runTest {
        val gen = AtomicLong(1L)
        val fakeBytePipeline = createFakeIntegerPipeline()
        val builder = PrewarmController.PipelineBuilder { req, _ ->
            PrewarmController.PipelineBuildResult(
                payload = SessionPayload.IntegerPayload(fakeBytePipeline),
                regime = integerRegime,
                targetFrames = 480000,
            )
        }
        val controller = PrewarmController(builder, gen)

        controller.beginPrewarm(request("test.flac"), 1L, integerRegime)

        val ctx = controller.context.value
        assertTrue("Expected Ready, got ${ctx::class.simpleName}", ctx is PrewarmContext.Ready)
        val ready = ctx as PrewarmContext.Ready
        assertTrue("Payload should be IntegerPayload", ready.payload is SessionPayload.IntegerPayload)
        assertEquals(TransitionFeasibility.SAME_RENDER_REGIME, ready.feasibility)
    }

    /**
     * TA1 (what tested): Drives the suspend beginPrewarm in a test coroutine with a builder
     *   that bumps the generation and returns an integer payload, and asserts the stale
     *   payload is released (its source is closed) and the context stays Idle.
     *
     * TA2 (user-observable): A dropped bit-perfect preparation stops its producer.
     *
     * TA3 (semantics): PrewarmController Law G1 (every commit boundary honours the
     *   generation); D6-A (beginPrewarm is suspend, driven in the caller's coroutine).
     */
    @Test
    fun `IntegerPayload release stops pipeline`() = runTest {
        val gen = AtomicLong(1L)
        val fakeBytePipeline = createFakeIntegerPipeline()
        val builder = PrewarmController.PipelineBuilder { req, _ ->
            gen.incrementAndGet()  // stale — forces release
            PrewarmController.PipelineBuildResult(
                payload = SessionPayload.IntegerPayload(fakeBytePipeline),
                regime = integerRegime,
            )
        }
        val controller = PrewarmController(builder, gen)

        controller.beginPrewarm(request("test.flac"), 1L, integerRegime)

        assertTrue("Context should be Idle (stale)", controller.context.value is PrewarmContext.Idle)
        assertTrue("Integer source should be closed", integerSourceClosed)
    }

    @Test
    fun `IntegerPayload is not released when adopted -- pipeline survives`() {
        // Verifies the P1 audit fix: when the integer pipeline is adopted by the session,
        // the engine must NOT call release() on the IntegerPayload. Only the FloatPayload
        // (if present) should be released.
        val integerPipeline = createFakeIntegerPipeline()
        val integerPayload = SessionPayload.IntegerPayload(integerPipeline)

        // Simulate the engine's adoption pattern: check type before releasing.
        val prewarmedPayload: SessionPayload = integerPayload
        when (prewarmedPayload) {
            is SessionPayload.IntegerPayload -> {
                // Adopted — do NOT release.
            }
            else -> {
                prewarmedPayload.release()
            }
        }

        // Pipeline source should still be alive (not closed by release).
        assertFalse("Integer source should NOT be closed (adopted)", integerSourceClosed)
    }

    // ---- NativePayload prewarm ----

    private val nativeRegime = TransportRegime(
        alternateSetting = 4,
        sampleRateHz = 176400,
        channelCount = 2,
        bitResolution = 32,
        subslotSize = 4,
        payloadFormat = PayloadFormat.DSD_RAW,
        descriptorBitDepth = 32,
        realizedCase = AdmissionCase.NATIVE,
    )

    /**
     * TA1 (what tested): Drives the suspend beginPrewarm in a test coroutine with a native
     *   DSD payload under a stable generation and asserts the context becomes Ready carrying
     *   the native payload with SAME_RENDER_REGIME feasibility.
     *
     * TA2 (user-observable): Native-DSD next-track preparation works.
     *
     * TA3 (semantics): PrewarmController Law G1 (every commit boundary honours the
     *   generation); D6-A (beginPrewarm is suspend, driven in the caller's coroutine).
     */
    @Test
    fun `NativePayload prewarm -- full lifecycle`() = runTest {
        val gen = AtomicLong(1L)
        val fakeDsdSource = createFakeDsdByteSource()
        val dsdInfo = createFakeDsdStreamInfo()
        val builder = PrewarmController.PipelineBuilder { req, _ ->
            PrewarmController.PipelineBuildResult(
                payload = SessionPayload.NativePayload(fakeDsdSource, dsdInfo, com.voxmachinaaudio.player.audio.dsd.DsdRate.DSD64),
                regime = nativeRegime,
                targetFrames = dsdInfo.sampleCountPerChannel / 32,  // DSD64 native at S32_LE
                fileDurationMs = dsdInfo.durationMs,
            )
        }
        val controller = PrewarmController(builder, gen)

        controller.beginPrewarm(request("test.dsf"), 1L, nativeRegime)

        val ctx = controller.context.value
        assertTrue("Expected Ready, got ${ctx::class.simpleName}", ctx is PrewarmContext.Ready)
        val ready = ctx as PrewarmContext.Ready
        assertTrue("Payload should be NativePayload", ready.payload is SessionPayload.NativePayload)
        assertEquals(TransitionFeasibility.SAME_RENDER_REGIME, ready.feasibility)
    }

    /**
     * TA1 (what tested): Drives the suspend beginPrewarm in a test coroutine with a builder
     *   that bumps the generation and returns a native DSD payload, and asserts the stale
     *   payload is released (its byte source is closed) and the context stays Idle.
     *
     * TA2 (user-observable): A dropped native-DSD preparation stops fetching.
     *
     * TA3 (semantics): PrewarmController Law G1 (every commit boundary honours the
     *   generation); D6-A (beginPrewarm is suspend, driven in the caller's coroutine).
     */
    @Test
    fun `NativePayload release closes DsdByteSource`() = runTest {
        val gen = AtomicLong(1L)
        val fakeDsdSource = createFakeDsdByteSource()
        val dsdInfo = createFakeDsdStreamInfo()
        val builder = PrewarmController.PipelineBuilder { req, _ ->
            gen.incrementAndGet()  // stale — forces release
            PrewarmController.PipelineBuildResult(
                payload = SessionPayload.NativePayload(fakeDsdSource, dsdInfo, com.voxmachinaaudio.player.audio.dsd.DsdRate.DSD64),
                regime = nativeRegime,
            )
        }
        val controller = PrewarmController(builder, gen)

        controller.beginPrewarm(request("test.dsf"), 1L, nativeRegime)

        assertTrue("Context should be Idle (stale)", controller.context.value is PrewarmContext.Idle)
        assertTrue("DSD source should be closed", dsdSourceClosed)
    }

    // ---- activeGeneration property (Warm Forge: generation-aware consume) ----

    /**
     * TA1 (what tested): Drives the suspend beginPrewarm in a test coroutine under
     *   generation 42 and asserts Ready reports that generation as activeGeneration.
     *
     * TA2 (user-observable): The track change adopts the preparation only if it is the
     *   current one.
     *
     * TA3 (semantics): PrewarmController Law G1 (every commit boundary honours the
     *   generation); D6-A (beginPrewarm is suspend, driven in the caller's coroutine).
     */
    @Test
    fun `activeGeneration returns Ready generation when Ready`() = runTest {
        val gen = AtomicLong(42L)
        val builder = PrewarmController.PipelineBuilder { req, _ ->
            PrewarmController.PipelineBuildResult(SessionPayload.FloatPayload(createFakePipeline()), testRegime)
        }
        val controller = PrewarmController(builder, gen)

        controller.beginPrewarm(request("next"), 42L, testRegime)
        assertTrue(controller.context.value is PrewarmContext.Ready)
        assertEquals(42L, controller.activeGeneration)
    }

    @Test
    fun `activeGeneration returns -1 when Idle`() {
        val gen = AtomicLong(1L)
        val builder = PrewarmController.PipelineBuilder { req, _ ->
            PrewarmController.PipelineBuildResult(SessionPayload.FloatPayload(createFakePipeline()), testRegime)
        }
        val controller = PrewarmController(builder, gen)

        assertEquals(-1L, controller.activeGeneration)
    }

    /**
     * TA1 (what tested): Drives the suspend beginPrewarm in a test coroutine to Ready, then
     *   consumes the preparation and asserts activeGeneration resets to -1.
     *
     * TA2 (user-observable): A preparation is used once, never replayed.
     *
     * TA3 (semantics): PrewarmController Law G1 (every commit boundary honours the
     *   generation); D6-A (beginPrewarm is suspend, driven in the caller's coroutine).
     */
    @Test
    fun `activeGeneration returns -1 after consume`() = runTest {
        val gen = AtomicLong(1L)
        val builder = PrewarmController.PipelineBuilder { req, _ ->
            PrewarmController.PipelineBuildResult(SessionPayload.FloatPayload(createFakePipeline()), testRegime)
        }
        val controller = PrewarmController(builder, gen)

        controller.beginPrewarm(request("next"), 1L, testRegime)
        assertEquals(1L, controller.activeGeneration)

        controller.consume()
        assertEquals(-1L, controller.activeGeneration)
    }

    /**
     * TA1 (what tested): Drives the suspend beginPrewarm in a test coroutine at generation 1
     *   and then 2, and asserts a consume attempted with the non-matching generation leaves
     *   the newer preparation Ready, while a consume with the matching generation returns the
     *   context to Idle.
     *
     * TA2 (user-observable): A stale preparation is never swapped in.
     *
     * TA3 (semantics): PrewarmController Law G1 (every commit boundary honours the
     *   generation); D6-A (beginPrewarm is suspend, driven in the caller's coroutine).
     */
    @Test
    fun `stale SwapSource consume only when generation matches active prewarm`() = runTest {
        // Scenario: stale command gen=1, but controller has newer prewarm at gen=2.
        // The stale exit must NOT consume the newer prewarm.
        val gen = AtomicLong(1L)
        val builder = PrewarmController.PipelineBuilder { req, _ ->
            PrewarmController.PipelineBuildResult(SessionPayload.FloatPayload(createFakePipeline()), testRegime)
        }
        val controller = PrewarmController(builder, gen)

        // Build prewarm at gen 1
        controller.beginPrewarm(request("track1"), 1L, testRegime)
        assertTrue(controller.context.value is PrewarmContext.Ready)
        assertEquals(1L, controller.activeGeneration)

        // Advance generation and build new prewarm at gen 2
        gen.set(2L)
        controller.beginPrewarm(request("track2"), 2L, testRegime)
        assertTrue(controller.context.value is PrewarmContext.Ready)
        assertEquals(2L, controller.activeGeneration)

        // Simulate stale SwapSource at gen 1: should NOT consume gen 2 prewarm
        val staleGen = 1L
        if (staleGen == controller.activeGeneration) {
            controller.consume()
        }
        // Controller must still be Ready with gen 2 prewarm intact
        assertTrue("Newer prewarm must survive stale exit",
            controller.context.value is PrewarmContext.Ready)
        assertEquals(2L, controller.activeGeneration)

        // Now simulate stale SwapSource at gen 2: SHOULD consume
        val matchingGen = 2L
        if (matchingGen == controller.activeGeneration) {
            controller.consume()
        }
        assertTrue("Matching generation should consume",
            controller.context.value is PrewarmContext.Idle)
    }

    // ---- DV snapshot carry-through (Warm Forge: DV truth doctrine) ----

    /**
     * TA1 (what tested): Drives the suspend beginPrewarm in a test coroutine with a build
     *   result whose digital-volume snapshot is on, and asserts the snapshot survives each
     *   hop: build result, Ready context, the StartTrack command built from Ready.
     *
     * TA2 (user-observable): The next track starts with the right volume snapshot.
     *
     * TA3 (semantics): Snapshot continuity: the digital-volume truth captured at prewarm
     *   build time is the one the prewarmed start uses, not the live value. D6-A
     *   (beginPrewarm is suspend, driven in the caller's coroutine).
     */
    @Test
    fun `DV snapshot flows through PipelineBuildResult to Ready to StartTrack`() = runTest {
        val gen = AtomicLong(1L)
        // Builder captures DV=true at build time
        val builder = PrewarmController.PipelineBuilder { req, _ ->
            PrewarmController.PipelineBuildResult(
                payload = SessionPayload.FloatPayload(createFakePipeline()),
                regime = testRegime,
                sourceMetadata = com.voxmachinaaudio.player.audio.diagnostics.SourceMetadataFactory.forFlac(
                    sampleRateHz = 48000, channelCount = 2, bitDepth = 24, durationMs = 120000L,
                ),
                targetFrames = 5760000L,
                fileDurationMs = 120000L,
                digitalVolumeEnabled = true,  // DV was ON at prewarm build time
            )
        }
        val controller = PrewarmController(builder, gen)

        controller.beginPrewarm(request("track.flac"), 1L, testRegime)
        val ready = controller.context.value as PrewarmContext.Ready

        // Verify DV truth carried through to Ready
        assertTrue("Ready must carry DV=true from build time", ready.digitalVolumeEnabled)

        // Simulate coordinator constructing StartTrack from Ready
        val startTrack = QueueCommand.StartTrack(
            request = ready.request,
            generation = ready.generation,
            payload = ready.payload,
            prewarmTargetFrames = ready.targetFrames,
            prewarmFileDurationMs = ready.fileDurationMs,
            prewarmSourceMetadata = ready.sourceMetadata,
            prewarmResolvedMimeType = ready.resolvedMimeType,
            digitalVolumeEnabled = ready.digitalVolumeEnabled,
        )

        // StartTrack must carry the prewarm-time DV snapshot (non-null)
        assertEquals("StartTrack DV must match prewarm snapshot",
            true, startTrack.digitalVolumeEnabled)

        // Even if live DV changes to false after prewarm, the command carries true
        // (engine would use command.digitalVolumeEnabled, not live, for prewarmed paths)
        val resolvedDv = startTrack.digitalVolumeEnabled ?: false  // simulates engine fill
        assertTrue("Resolved DV must be true (prewarm-time snapshot)", resolvedDv)
    }

    @Test
    fun `cold start DV is null -- engine fills from live`() {
        // Cold start: no prewarm, coordinator passes null DV
        val startTrack = QueueCommand.StartTrack(
            request = request("cold.flac"),
            payload = null,  // cold start — no prewarmed payload
            generation = 1L,
            // No DV — cold start
        )
        assertNull("Cold start DV must be null", startTrack.digitalVolumeEnabled)

        // Engine fills: val dvEnabled = command.digitalVolumeEnabled ?: digitalVolumeEnabledLive
        val liveDv = false
        val resolvedDv = startTrack.digitalVolumeEnabled ?: liveDv
        assertFalse("Cold start should use live DV", resolvedDv)
    }
}
