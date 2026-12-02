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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Tests for the Unbroken Canticle drain-swap semantics (§TR6, §PS1-PS7).
 *
 * Verifies the deferred drain-swap doctrine: prepare at prewarm,
 * commit at source exhaustion. Queue advance and transition events
 * fire on commit, not prepare.
 */
class DrainSwapCoordinatorTest {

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

    private fun request(name: String) = OneFilePlaybackRequest(
        uriString = "content://test/$name",
        displayName = name,
    )

    private fun tracks(vararg names: String) = names.map { request(it) }

    private fun createFakePayload(): SessionPayload.FloatPayload =
        SessionPayload.FloatPayload(createFakePipeline())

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
            buffer = com.voxmachinaaudio.player.audio.source.PcmFloatBuffer(channelCount = 2, capacityFrames = 480),
        )
    }

    private fun makeCoordinator(vararg names: String): PlaybackQueueCoordinator {
        val mgr = QueueManager(tracks(*names))
        return PlaybackQueueCoordinator(mgr)
    }

    private fun PlaybackQueueCoordinator.playQueue(vararg names: String): List<QueueCommand> {
        return onEvent(QueueEvent.PlayQueue(tracks(*names)))
    }

    /**
     * Arms the 5th-axis gate conjuncts added by two intervening rites:
     *   - Rite of Honored Intent: structuralConfigStale defaults false — already satisfied.
     *   - Rite of the Quenched Cog: _prewarmTriggered and _inPrewarmWindow must both be true.
     *
     * Drives a PacingUpdate that places the coordinator "in tail" at 48 kHz (95 999 frames
     * audible-remaining < 96 000 threshold). The coordinator sets _inPrewarmWindow = true and
     * emits BeginPrewarm, which sets _prewarmTriggered = true — satisfying the 5th axis before
     * the caller presents a PrewarmContext.Ready for SwapSource emission.
     *
     * Call AFTER playQueue() (which sets _sessionActive = true) and BEFORE PrewarmUpdated.
     * The coordinator must have ≥ 2 tracks loaded so peekTrack(1) returns non-null.
     */
    private fun PlaybackQueueCoordinator.primeForDrainSwap() {
        onEvent(QueueEvent.PacingUpdate(
            framesEmitted = 104_001L,
            targetFrames = 200_000L,
            outputSampleRateHz = 48_000,
            pipelineDepthFrames = 0L,
            emissionComplete = false,
            pendingTransitionCount = 0,
        ))
    }

    // ---- §TR6: Deferred drain-swap doctrine ----

    // Re-armed for Honored Intent (structuralConfigStale=false) + Quenched Cog (_prewarmTriggered, _inPrewarmWindow).
    @Test
    fun `prepare emits SwapSource but does not advance queue`() {
        val coordinator = makeCoordinator("a", "b", "c")
        coordinator.playQueue("a", "b", "c")
        coordinator.primeForDrainSwap()
        val gen = coordinator.currentGeneration.get()

        val ctx = PrewarmContext.Ready(
            request("b"), createFakePayload(),
            testRegime, TransitionFeasibility.SAME_RENDER_REGIME, gen)
        val cmds = coordinator.onEvent(QueueEvent.PrewarmUpdated(ctx))

        // SwapSource emitted
        assertTrue("SwapSource must be emitted", cmds.any { it is QueueCommand.SwapSource })
        // Queue NOT advanced (H2)
        assertEquals("a", coordinator.snapshot().currentTrack?.displayName)
        // No transition event at prepare time (H1)
        assertFalse("No transition event at prepare", cmds.any { it is QueueCommand.EmitTransitionEvent })
    }

    @Test
    fun `commit advances queue and emits transition event`() {
        val coordinator = makeCoordinator("a", "b", "c")
        coordinator.playQueue("a", "b", "c")
        val gen = coordinator.currentGeneration.get()

        val ctx = PrewarmContext.Ready(
            request("b"), createFakePayload(),
            testRegime, TransitionFeasibility.SAME_RENDER_REGIME, gen)
        coordinator.onEvent(QueueEvent.PrewarmUpdated(ctx))

        val commitCmds = coordinator.commitDrainSwap(request("a"), request("b"), gen)

        // Queue advanced to "b"
        assertEquals("b", coordinator.snapshot().currentTrack?.displayName)
        // Transition event emitted with SOURCE_SWAP
        val events = commitCmds.filterIsInstance<QueueCommand.EmitTransitionEvent>()
        assertTrue("Transition event must be emitted on commit", events.isNotEmpty())
        assertEquals(TransitionCommitPath.SOURCE_SWAP, events.first().event.commitPath)
    }

    // Re-armed for Honored Intent (structuralConfigStale=false) + Quenched Cog (_prewarmTriggered, _inPrewarmWindow).
    @Test
    fun `integer bypass allows SAME_RENDER_REGIME drain-swap (Universal Drain-Swap)`() {
        // M7 policy lifted — all payload types can drain-swap on SAME_RENDER_REGIME.
        val coordinator = makeCoordinator("a", "b")
        coordinator.playQueue("a", "b")
        coordinator.integerBypassActive = true
        coordinator.primeForDrainSwap()

        val gen = coordinator.currentGeneration.get()
        val ctx = PrewarmContext.Ready(
            request("b"), createFakePayload(),
            testRegime, TransitionFeasibility.SAME_RENDER_REGIME, gen)
        val cmds = coordinator.onEvent(QueueEvent.PrewarmUpdated(ctx))

        // Universal Drain-Swap: integer bypass no longer blocks — SwapSource emitted
        assertTrue("Integer bypass should allow SwapSource",
            cmds.any { it is QueueCommand.SwapSource })
    }

    @Test
    fun `stale generation is ignored`() {
        val coordinator = makeCoordinator("a", "b")
        coordinator.playQueue("a", "b")
        val staleGen = coordinator.currentGeneration.get() - 1

        val ctx = PrewarmContext.Ready(
            request("b"), createFakePayload(),
            testRegime, TransitionFeasibility.SAME_RENDER_REGIME, staleGen)
        val cmds = coordinator.onEvent(QueueEvent.PrewarmUpdated(ctx))

        assertFalse("Stale generation must not emit SwapSource",
            cmds.any { it is QueueCommand.SwapSource })
    }

    @Test
    fun `consecutive commits advance queue correctly`() {
        val coordinator = makeCoordinator("a", "b", "c", "d")
        coordinator.playQueue("a", "b", "c", "d")

        // First swap: a→b
        val gen1 = coordinator.currentGeneration.get()
        val ctx1 = PrewarmContext.Ready(
            request("b"), createFakePayload(),
            testRegime, TransitionFeasibility.SAME_RENDER_REGIME, gen1)
        coordinator.onEvent(QueueEvent.PrewarmUpdated(ctx1))
        coordinator.commitDrainSwap(request("a"), request("b"), gen1)
        assertEquals("b", coordinator.snapshot().currentTrack?.displayName)

        // Second swap: b→c
        val gen2 = coordinator.currentGeneration.get()
        val ctx2 = PrewarmContext.Ready(
            request("c"), createFakePayload(),
            testRegime, TransitionFeasibility.SAME_RENDER_REGIME, gen2)
        coordinator.onEvent(QueueEvent.PrewarmUpdated(ctx2))
        coordinator.commitDrainSwap(request("b"), request("c"), gen2)
        assertEquals("c", coordinator.snapshot().currentTrack?.displayName)
    }

    @Test
    fun `commit emits snapshot after transition event (Law D3)`() {
        val coordinator = makeCoordinator("a", "b")
        coordinator.playQueue("a", "b")
        val gen = coordinator.currentGeneration.get()

        val ctx = PrewarmContext.Ready(
            request("b"), createFakePayload(),
            testRegime, TransitionFeasibility.SAME_RENDER_REGIME, gen)
        coordinator.onEvent(QueueEvent.PrewarmUpdated(ctx))

        val commitCmds = coordinator.commitDrainSwap(request("a"), request("b"), gen)

        val eventIdx = commitCmds.indexOfFirst { it is QueueCommand.EmitTransitionEvent }
        val snapIdx = commitCmds.indexOfFirst { it is QueueCommand.PublishSnapshot }
        assertTrue("Transition event ($eventIdx) must precede snapshot ($snapIdx)",
            eventIdx in 0 until snapIdx)
    }

    // ---- Non-float payload drain-swap tests ----

    private fun createFakeIntegerPayload(): SessionPayload.IntegerPayload {
        val fakeByteSource = object : com.voxmachinaaudio.player.audio.source.PcmByteSource {
            override val sampleRateHz = 48000
            override val channelCount = 2
            override val bitDepth = 24
            override val bytesPerSample = 3
            override val isExhausted = false
            override fun readBytes(target: ByteArray, requestedFrames: Int) = 0
            override fun close() {}
        }
        val stopFlag = java.util.concurrent.atomic.AtomicBoolean(false)
        val pipeline = com.voxmachinaaudio.player.audio.source.BufferedByteSourcePipeline.Pipeline(
            source = fakeByteSource,
            producerThread = Thread {},
            format = SourceFormat(48000, 2, 24),
            readyLatch = CountDownLatch(0),
            stopFlag = stopFlag,
            upstream = fakeByteSource,
            buffer = com.voxmachinaaudio.player.audio.source.PcmByteBuffer(bytesPerFrame = 6, capacityFrames = 480),
            bytesPerFrame = 6,
        )
        return SessionPayload.IntegerPayload(pipeline)
    }

    private fun createFakeDopPayload(): SessionPayload.DopPayload {
        val emptyStream = object : java.io.InputStream() {
            override fun read() = -1
        }
        val dsdInfo = com.voxmachinaaudio.player.audio.dsd.DsdStreamInfo(
            sampleRateHz = 2822400, channelCount = 2,
            sampleCountPerChannel = 2822400 * 300,
            dsdRate = com.voxmachinaaudio.player.audio.dsd.DsdRate.DSD64,
            durationMs = 300_000, blockSizePerChannel = 4096,
            dataOffset = 92, dataSize = 2822400L * 300 / 8 * 2,
            bitOrder = com.voxmachinaaudio.player.audio.dsd.DsdBitOrder.LSB_FIRST,
        )
        val dsdSource = com.voxmachinaaudio.player.audio.dsd.DsdByteSource(emptyStream, dsdInfo)
        return SessionPayload.DopPayload(dsdSource, dsdInfo, com.voxmachinaaudio.player.audio.dsd.DsdRate.DSD64)
    }

    private val dopRegime = TransportRegime(
        alternateSetting = 2, sampleRateHz = 176400, channelCount = 2,
        bitResolution = 24, subslotSize = 3,
        payloadFormat = PayloadFormat.DOP_24, descriptorBitDepth = 24,
        realizedCase = AdmissionCase.NATIVE,
    )

    // Re-armed for Honored Intent (structuralConfigStale=false) + Quenched Cog (_prewarmTriggered, _inPrewarmWindow).
    @Test
    fun `IntegerPayload emits SwapSource on SAME_RENDER_REGIME`() {
        val coordinator = makeCoordinator("a", "b")
        coordinator.playQueue("a", "b")
        coordinator.primeForDrainSwap()
        val gen = coordinator.currentGeneration.get()

        val ctx = PrewarmContext.Ready(
            request("b"), createFakeIntegerPayload(),
            testRegime, TransitionFeasibility.SAME_RENDER_REGIME, gen)
        val cmds = coordinator.onEvent(QueueEvent.PrewarmUpdated(ctx))

        assertTrue("IntegerPayload should emit SwapSource",
            cmds.any { it is QueueCommand.SwapSource })
        val swap = cmds.filterIsInstance<QueueCommand.SwapSource>().first()
        assertTrue("SwapSource payload should be IntegerPayload",
            swap.payload is SessionPayload.IntegerPayload)
    }

    // Re-armed for Honored Intent (structuralConfigStale=false) + Quenched Cog (_prewarmTriggered, _inPrewarmWindow).
    @Test
    fun `DopPayload emits SwapSource on SAME_RENDER_REGIME`() {
        val coordinator = makeCoordinator("a", "b")
        coordinator.playQueue("a", "b")
        coordinator.primeForDrainSwap()
        val gen = coordinator.currentGeneration.get()

        val ctx = PrewarmContext.Ready(
            request("b"), createFakeDopPayload(),
            dopRegime, TransitionFeasibility.SAME_RENDER_REGIME, gen)
        val cmds = coordinator.onEvent(QueueEvent.PrewarmUpdated(ctx))

        assertTrue("DopPayload should emit SwapSource",
            cmds.any { it is QueueCommand.SwapSource })
        val swap = cmds.filterIsInstance<QueueCommand.SwapSource>().first()
        assertTrue("SwapSource payload should be DopPayload",
            swap.payload is SessionPayload.DopPayload)
    }

    @Test
    fun `cross-domain regime change emits TRANSPORT_CYCLE not drain-swap`() {
        val coordinator = makeCoordinator("a", "b")
        coordinator.playQueue("a", "b")
        val gen = coordinator.currentGeneration.get()

        // REGIME_BREAK: DoP payload with float regime → different payloadFormat
        val ctx = PrewarmContext.Ready(
            request("b"), createFakeDopPayload(),
            testRegime, TransitionFeasibility.REGIME_BREAK, gen)
        val cmds = coordinator.onEvent(QueueEvent.PrewarmUpdated(ctx))

        assertFalse("Cross-domain should NOT emit SwapSource",
            cmds.any { it is QueueCommand.SwapSource })
    }

    // ---- NativePayload drain-swap ----

    private fun createFakeNativePayload(): SessionPayload.NativePayload {
        val emptyStream = object : java.io.InputStream() {
            override fun read() = -1
        }
        val dsdInfo = com.voxmachinaaudio.player.audio.dsd.DsdStreamInfo(
            sampleRateHz = 2822400, channelCount = 2,
            sampleCountPerChannel = 2822400 * 300,
            dsdRate = com.voxmachinaaudio.player.audio.dsd.DsdRate.DSD64,
            durationMs = 300_000, blockSizePerChannel = 4096,
            dataOffset = 92, dataSize = 2822400L * 300 / 8 * 2,
            bitOrder = com.voxmachinaaudio.player.audio.dsd.DsdBitOrder.LSB_FIRST,
        )
        val dsdSource = com.voxmachinaaudio.player.audio.dsd.DsdByteSource(emptyStream, dsdInfo)
        return SessionPayload.NativePayload(dsdSource, dsdInfo, com.voxmachinaaudio.player.audio.dsd.DsdRate.DSD64)
    }

    private val nativeRegime = TransportRegime(
        alternateSetting = 4, sampleRateHz = 88200, channelCount = 2,
        bitResolution = 32, subslotSize = 4,
        payloadFormat = PayloadFormat.DSD_RAW, descriptorBitDepth = 32,
        realizedCase = AdmissionCase.NATIVE,
    )

    // Re-armed for Honored Intent (structuralConfigStale=false) + Quenched Cog (_prewarmTriggered, _inPrewarmWindow).
    @Test
    fun `NativePayload emits SwapSource on SAME_RENDER_REGIME`() {
        val coordinator = makeCoordinator("a", "b")
        coordinator.playQueue("a", "b")
        coordinator.primeForDrainSwap()
        val gen = coordinator.currentGeneration.get()

        val ctx = PrewarmContext.Ready(
            request("b"), createFakeNativePayload(),
            nativeRegime, TransitionFeasibility.SAME_RENDER_REGIME, gen)
        val cmds = coordinator.onEvent(QueueEvent.PrewarmUpdated(ctx))

        assertTrue("NativePayload should emit SwapSource",
            cmds.any { it is QueueCommand.SwapSource })
        val swap = cmds.filterIsInstance<QueueCommand.SwapSource>().first()
        assertTrue("SwapSource payload should be NativePayload",
            swap.payload is SessionPayload.NativePayload)
    }
}
