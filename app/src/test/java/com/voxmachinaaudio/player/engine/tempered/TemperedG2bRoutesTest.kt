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

package com.voxmachinaaudio.player.engine.tempered

import com.voxmachinaaudio.player.audio.PayloadFormat
import com.voxmachinaaudio.player.audio.StreamSpec
import com.voxmachinaaudio.player.audio.SyncType
import com.voxmachinaaudio.player.audio.diagnostics.DspStage
import com.voxmachinaaudio.player.audio.diagnostics.IntegrityLedger
import com.voxmachinaaudio.player.audio.source.BufferedPcmFloatSource
import com.voxmachinaaudio.player.audio.source.PcmFloatBuffer
import com.voxmachinaaudio.player.audio.source.PipelineDomain
import com.voxmachinaaudio.player.audio.source.SourceFormat
import com.voxmachinaaudio.player.common.FidelityPolicy
import com.voxmachinaaudio.player.data.loudness.IdentityReason
import com.voxmachinaaudio.player.data.loudness.TemperedResolution
import com.voxmachinaaudio.player.engine.dsp.DspChainManager
import com.voxmachinaaudio.player.engine.dsp.IrResampleDispatcher
import com.voxmachinaaudio.player.engine.session.AssembleResult
import com.voxmachinaaudio.player.engine.session.FloatPayloadAssembler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The Basshead's Benediction G2b routes outside the stage itself (execution doc §5.3b).
 *
 * TA1:
 * - a fixed native-DSD or DoP regime publishes identity (FIXED_DSD_REGIME) at the cold start, the join and every
 *   reset site, even for a resolvable track; the next PCM cold start lifts it (Juris P1-C);
 * - the DSD launch's checks: no row in hand → a read is needed (only when the resolution could run); the bounded read
 *   keeps its row for that launch's cold start and always runs its continuation, on a timeout or a failure too;
 * - the display callback fires when the heard stage turns on or off, and not otherwise;
 * - the assembler at identity packs byte-identically to no stage (I1); with the stage running it owes and flushes the
 *   stage's ring-out, nothing truncated;
 * - the live readout puts TEMPERED first in the float group, before EQUALIZER, and drops it under a refusing policy.
 *
 * TA2: a native DSD track never changes regime mid-play; a DSD launch waits at most the bounded read; the fidelity
 * readout names the stage exactly while it runs; the stage's tail is heard to its end at the end of the queue.
 *
 * TA3: §5.3b (native DSD, crossing 0, the tail), LB3, I1, I2.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TemperedG2bRoutesTest {

    private val scheduler = TestScope()
    private val io = StandardTestDispatcher(scheduler.testScheduler)
    private var slider = 10
    private var policy = FidelityPolicy.SOURCE_MATCHING
    private val rows = mutableMapOf<Long, TemperedRowRead?>(B to TemperedRowRead(TemperedPublisherTest.SCANNED))
    private val reads = mutableListOf<Long>()

    private fun publisher(timeoutMs: Long = 50L) = TemperedPublisher(
        scope = scheduler, currentTrackId = { B }, slider = { slider }, policy = { policy }, io = io,
        coldReadTimeoutMs = timeoutMs,
    ).also { p -> p.rowResolver = { songId -> reads += songId; rows[songId] } }

    private fun settle() = scheduler.testScheduler.advanceUntilIdle()

    private fun reasonOf(r: TemperedResolution) = (r as TemperedResolution.Identity).reason

    @Test
    fun `a fixed DSD regime publishes identity everywhere until a PCM cold start`() {
        val p = publisher()
        p.readForLaunch(B) {}
        settle()
        assertEquals(true, p.resolvableHeld(B, policy))
        assertEquals(IdentityReason.FIXED_DSD_REGIME, reasonOf(p.coldStart(B, fixedDsdRegime = true)))
        assertEquals(IdentityReason.FIXED_DSD_REGIME, reasonOf(p.atReset()))
        assertEquals(IdentityReason.FIXED_DSD_REGIME, reasonOf(p.publishAtJoin(B)))
        // The regime decision itself never reads the fixed flag.
        assertEquals(true, p.resolvableHeld(B, policy))
        assertTrue(p.coldStart(B, fixedDsdRegime = false) is TemperedResolution.Tempered)
        assertTrue(p.atReset() is TemperedResolution.Tempered)
    }

    @Test
    fun `the DSD launch reads only when a row could run and none is in hand`() {
        val p = publisher()
        assertNull(p.resolvableHeld(B, policy))
        assertTrue(p.launchNeedsRead(B, policy))
        assertFalse("songId 0 never reads", p.launchNeedsRead(0L, policy))
        assertFalse("a refusing policy never reads", p.launchNeedsRead(B, FidelityPolicy.BIT_PERFECT))
        slider = 0
        assertFalse("slider 0 never reads", p.launchNeedsRead(B, policy))
        slider = 10
        var continued = 0
        p.readForLaunch(B) { continued++ }
        assertEquals("the continuation waits for the read", 0, continued)
        settle()
        assertEquals(1, continued)
        assertFalse("the row is now in hand", p.launchNeedsRead(B, policy))
        reads.clear()
        assertTrue("the launch's cold start uses it with no read", p.coldStart(B) is TemperedResolution.Tempered)
        assertTrue(reads.isEmpty())
    }

    @Test
    fun `a timed-out or failed launch read still continues, untempered`() {
        val slow = TemperedPublisher(
            scope = scheduler, currentTrackId = { B }, slider = { slider }, policy = { policy }, io = io, coldReadTimeoutMs = 10L,
        ).also { it.rowResolver = { kotlinx.coroutines.delay(1_000L); TemperedRowRead(TemperedPublisherTest.SCANNED) } }
        var continued = 0
        slow.readForLaunch(B) { continued++ }
        settle()
        assertEquals(1, continued)
        assertNull("nothing in hand after a timeout", slow.resolvableHeld(B, policy))

        val failing = publisher().also { it.rowResolver = { error("a read that throws") } }
        var failedContinued = 0
        failing.readForLaunch(B) { failedContinued++ }
        settle()
        assertEquals(1, failedContinued)
    }

    @Test
    fun `the display callback fires only when the heard stage turns on or off`() {
        val p = publisher()
        val seen = mutableListOf<Boolean>()
        p.onDisplayedActiveChanged = { seen += it }
        p.readForLaunch(B) {}
        settle()
        p.coldStart(B) // tempered: on
        p.atReset() // still tempered: no call
        slider = 0
        p.atReset() // identity: off
        p.atReset()
        assertEquals(listOf(true, false), seen)
    }

    private val spec = StreamSpec(
        sampleRateHz = 44100, channelCount = 2, subslotSize = 3, bitResolution = 24, payloadFormat = PayloadFormat.S24_3LE,
        endpointAddress = 1, feedbackEndpointAddress = 0, syncType = SyncType.ASYNCHRONOUS, maxPacketSize = 576,
    )

    private fun endedSource(frames: Int): BufferedPcmFloatSource {
        val buffer = PcmFloatBuffer(channelCount = 2, capacityFrames = frames + 64)
        val source = BufferedPcmFloatSource(format = SourceFormat(sampleRateHz = 44100, channelCount = 2, sourceBitDepth = 32), buffer = buffer)
        buffer.write(FloatArray(frames * 2) { i -> if (i % 2 == 0) 0.25f else -0.125f }, 0, frames)
        buffer.signalEndOfStream()
        return source
    }

    private fun drain(stage: TemperedProcessor?, frames: Int): Pair<ByteArray, Int> {
        val assembler = FloatPayloadAssembler(
            source = endedSource(frames), spec = spec, framesPerChunk = 64, bitPerfect = false,
            eqProcessorProvider = { null }, ledger = IntegrityLedger(16), temperedProcessorProvider = { stage },
        )
        val out = java.io.ByteArrayOutputStream()
        val packed = ByteArray(64 * 2 * 3)
        var total = 0
        var guard = 0
        while (guard++ < 10_000) {
            val r = assembler.assembleChunk(64, packed)
            if (r is AssembleResult.Exhausted) break
            val n = (r as AssembleResult.Produced).framesProduced
            out.write(packed, 0, n * 2 * 3)
            total += n
        }
        assertFalse(assembler.owesTail)
        return out.toByteArray() to total
    }

    @Test
    fun `the assembler at identity packs byte-identically to no stage`() {
        val (none, n0) = drain(null, 300)
        val identity = TemperedProcessor(2, 44_100).apply { reset(TemperedResolution.Identity(IdentityReason.SLIDER_AT_ZERO), true, 0L) }
        val (ident, n1) = drain(identity, 300)
        assertEquals(300, n0)
        assertEquals(n0, n1)
        assertArrayEquals(none, ident)
    }

    @Test
    fun `the assembler owes and flushes the running stage's ring-out`() {
        val resolution = TemperedResolution.Tempered(6.0, 1.0, 2.0, 0.5, 0.0, true, setOf(com.voxmachinaaudio.player.data.loudness.TemperedTier.LIFT))
        val running = TemperedProcessor(2, 44_100).apply { reset(resolution, true, 0L) }
        // The tail is sized from the LIVE state at the moment the source ends (G3b): a twin run over the same 300
        // frames reads the figure the assembler read.
        val twin = TemperedProcessor(2, 44_100).apply { reset(resolution, true, 0L) }
        twin.process(FloatArray(300 * 2) { i -> if (i % 2 == 0) 0.25f else -0.125f }, 300)
        val tail = twin.tailFrames
        assertTrue(tail > 0)
        val (_, n) = drain(running, 300)
        assertEquals("program plus exactly the stage's tail", 300 + tail, n)
    }

    @Test
    fun `the live readout puts the stage first in the float group and drops it under a refusing policy`() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val fake = object : IrResampleDispatcher {
                override fun resample(samples: FloatArray, channels: Int, sourceRate: Int, targetRate: Int): FloatArray? = samples
            }
            val m = DspChainManager(scope, {}, {}, { null }, { FidelityPolicy.WIDE }, { 2 },
                com.voxmachinaaudio.player.audio.diagnostics.EngineDiagnosticsPublisher(), fake, com.voxmachinaaudio.player.engine.dsp.FakeIrPeakGainMeasurer())
            val cached = listOf(DspStage.SOURCE_DECODE, DspStage.HEADROOM_APPLIER, DspStage.PCM_PACKER_DITHERED)
            m.temperedStageActive = true
            val on = m.recomputeLiveFidelity(cached, null, null, null, PipelineDomain.FLOAT32, FidelityPolicy.WIDE)!!.newChain
            assertEquals(listOf(DspStage.SOURCE_DECODE, DspStage.TEMPERED, DspStage.HEADROOM_APPLIER, DspStage.PCM_PACKER_DITHERED), on)
            val again = m.recomputeLiveFidelity(on, null, null, null, PipelineDomain.FLOAT32, FidelityPolicy.WIDE)!!.newChain
            assertEquals("idempotent: the stage is stripped and re-added", on, again)
            m.temperedStageActive = false
            assertFalse(DspStage.TEMPERED in m.recomputeLiveFidelity(on, null, null, null, PipelineDomain.FLOAT32, FidelityPolicy.WIDE)!!.newChain)
            m.temperedStageActive = true
            assertFalse(DspStage.TEMPERED in m.recomputeLiveFidelity(on, null, null, null, PipelineDomain.FLOAT32, FidelityPolicy.BIT_PERFECT)!!.newChain)
        } finally {
            scope.cancel()
        }
    }

    private companion object {
        const val B = 2L
    }
}
