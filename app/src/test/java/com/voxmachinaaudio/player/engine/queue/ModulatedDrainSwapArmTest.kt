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
import com.voxmachinaaudio.player.audio.StreamSpec
import com.voxmachinaaudio.player.audio.SyncType
import com.voxmachinaaudio.player.audio.diagnostics.EngineDiagnosticsPublisher
import com.voxmachinaaudio.player.audio.dsd.BufferedDsdByteSourcePipeline
import com.voxmachinaaudio.player.audio.dsd.DsdBitOrder
import com.voxmachinaaudio.player.audio.dsd.DsdByteReader
import com.voxmachinaaudio.player.audio.dsd.DsdInterleaveMode
import com.voxmachinaaudio.player.audio.dsd.DsdRate
import com.voxmachinaaudio.player.audio.dsd.DsdStreamInfo
import com.voxmachinaaudio.player.audio.dsd.ModulatingDsdByteReader
import com.voxmachinaaudio.player.audio.dsd.DsdModulatorFactory
import com.voxmachinaaudio.player.audio.dsd.ScriptedModulatorUnit
import com.voxmachinaaudio.player.audio.dsd.ScriptedPcmSource
import com.voxmachinaaudio.player.audio.dsd.SwappableDsdByteSource
import com.voxmachinaaudio.player.audio.diagnostics.RenderTruth
import com.voxmachinaaudio.player.audio.source.PipelineDomain
import com.voxmachinaaudio.player.doctrine.ModulatedRenderFixtures
import com.voxmachinaaudio.player.engine.session.PacedStreamingSession
import com.voxmachinaaudio.player.engine.session.SessionPayload
import com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackRequest
import com.voxmachinaaudio.player.ui.diagnostics.ModulationStageDerivation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import sun.misc.Unsafe
import java.util.concurrent.ConcurrentLinkedDeque
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Rite of the Shaped Bit, Gate 2-A fixup R9(i) / R3 - the DRAIN-SWAP modulated arm of
 * `QueueEventBridge.executeQueueSwapSource`, run end to end through the Unsafe bridge shell:
 * a REAL [ModulatingDsdByteReader] (scripted decoder + unit) in a REAL [BufferedDsdByteSourcePipeline]
 * is staged with `prepareSwap` onto a REAL [SwappableDsdByteSource] and COMMITTED by draining the old
 * track; the commit callback (Phase A) runs for real against a real [PlaybackQueueCoordinator], and the
 * Phase B publish (`applyBoundaryTransition`) then runs against a real [EngineDiagnosticsPublisher].
 *
 * DECLARED fakes (TA3): the Unsafe-allocated bridge and session shells (no Android Context, no USB),
 * the scripted decoder and unit, the display-command list emptied at Phase B (those commands drive
 * the transition UI, not the chain under test), and, in the first test, track B's source metadata (96 kHz / 24-bit,
 * a fixture) declared over a scripted 44.1 kHz decoder: the metadata feeds the published format line, the decoder
 * feeds the bytes, and the two are deliberately not the same file.
 * Attestation standard: `Doctrine/test_attestation_charter.md`.
 */
class ModulatedDrainSwapArmTest {

    private val unsafe: Unsafe by lazy {
        Unsafe::class.java.getDeclaredField("theUnsafe").also { it.isAccessible = true }.get(null) as Unsafe
    }

    private fun bridgeSet(b: QueueEventBridge, name: String, value: Any?) {
        QueueEventBridge::class.java.getDeclaredField(name).also { it.isAccessible = true }.set(b, value)
    }

    private fun sessionSet(s: PacedStreamingSession, name: String, value: Any?) {
        PacedStreamingSession::class.java.getDeclaredField(name).also { it.isAccessible = true }.set(s, value)
    }

    private val swapMethod by lazy {
        QueueEventBridge::class.java.getDeclaredMethod("executeQueueSwapSource", QueueCommand.SwapSource::class.java)
            .also { it.isAccessible = true }
    }

    private val phaseB by lazy {
        QueueEventBridge::class.java.getDeclaredMethod("applyBoundaryTransition", QueueEventBridge.PendingTransition::class.java)
            .also { it.isAccessible = true }
    }

    private class Rig(
        val bridge: QueueEventBridge,
        val session: PacedStreamingSession,
        val swappable: SwappableDsdByteSource,
        val coordinator: PlaybackQueueCoordinator,
        val manager: QueueManager,
        val publisher: EngineDiagnosticsPublisher,
        val events: MutableList<String>,
        val installed: MutableList<BufferedDsdByteSourcePipeline.Pipeline?>,
        val reqA: OneFilePlaybackRequest,
        val reqB: OneFilePlaybackRequest,
    )

    private fun rig(
        domain: PipelineDomain,
        initial: DsdByteReader,
        active: BufferedDsdByteSourcePipeline.Pipeline?,
        uriB: String = "file:///b.flac",
        wire: DsdRate? = DsdRate.DSD64,
        noticeDecodeEndOf: (Any?) -> Unit = { },
    ): Rig {
        val reqA = OneFilePlaybackRequest(id = 1, uriString = "file:///a.flac", displayName = "A")
        val reqB = OneFilePlaybackRequest(id = 2, uriString = uriB, displayName = "B")
        val manager = QueueManager(listOf(reqA, reqB))
        val coordinator = PlaybackQueueCoordinator(manager)
        val swappable = SwappableDsdByteSource(initial)
        val session = unsafe.allocateInstance(PacedStreamingSession::class.java) as PacedStreamingSession
        sessionSet(session, "_targetFrames", AtomicLong(0L))
        sessionSet(session, "_framesEmitted", AtomicLong(0L))
        sessionSet(session, "_currentTrackGeneration", AtomicLong(0L))
        sessionSet(session, "drainCommits", AtomicLong(0L))   // the shell skips field initialisers; the drain commit counts here
        sessionSet(session, "pipelineDomain", domain)

        val publisher = EngineDiagnosticsPublisher()
        val events = mutableListOf<String>()
        val installed = mutableListOf<BufferedDsdByteSourcePipeline.Pipeline?>()
        val b = unsafe.allocateInstance(QueueEventBridge::class.java) as QueueEventBridge
        // The audible-boundary phase reads the live policy (Wide Measure: it publishes the boundary's Wide snapshot only
        // under WIDE). This rig is a modulated session, so the policy is the creed and that branch is not taken.
        bridgeSet(b, "getActiveFidelityPolicy", { com.voxmachinaaudio.player.common.FidelityPolicy.MODULATED_DSD })
        bridgeSet(b, "queueManager", manager)
        bridgeSet(b, "queueCoordinator", coordinator)
        bridgeSet(b, "queueLock", Any())
        bridgeSet(b, "passagePublishLock", Any())
        // The drain-swap commit hands the outgoing pipeline to the decode-end notice (Witnessed Family G2).
        bridgeSet(b, "noticeDecodeEndOf", noticeDecodeEndOf)
        bridgeSet(b, "pendingStagedDsdPipeline", AtomicReference<BufferedDsdByteSourcePipeline.Pipeline?>(null))
        bridgeSet(b, "stagedDrainExtension", AtomicReference<Pair<Long, Long>?>(null))   // Sounding Track G2: the shell skips field initialisers
        bridgeSet(b, "pendingTransitions", ConcurrentLinkedDeque<QueueEventBridge.PendingTransition>())
        bridgeSet(b, "pendingTransitionCount", AtomicInteger(0))
        bridgeSet(b, "cancellationEpoch", AtomicInteger(0))
        bridgeSet(b, "queueSessionGeneration", AtomicLong(-1L))
        bridgeSet(b, "diagnosticsPublisher", publisher)
        // Fold 2: the swap arms key the Wide stereo conform to the session policy (selection first, else live).
        bridgeSet(b, "getCurrentRegimeSelection", { null as com.voxmachinaaudio.player.engine.regime.RegimeSelection? })
        bridgeSet(b, "getActiveSession", { session })
        bridgeSet(b, "getActiveSwappableDsdByteSource", { swappable })
        bridgeSet(b, "getActiveDsdPipeline", { active })
        // The session's transport spec: the wire the drain-swap door checks a modulated payload's density against.
        bridgeSet(b, "getActiveSessionSpec", { wire?.let { wireSpec(it) } })
        bridgeSet(b, "getActiveDsdStreamInfo", { null as DsdStreamInfo? })
        bridgeSet(b, "setActiveDsdPipeline", { p: BufferedDsdByteSourcePipeline.Pipeline? ->
            events += "setActiveDsdPipeline(${if (p == null) "null" else "non-null"})"
            installed += p
        })
        bridgeSet(b, "setActiveDsdStreamInfo", { _: DsdStreamInfo? -> events += "setActiveDsdStreamInfo" })
        bridgeSet(b, "setActiveTrackUriString", { _: String? -> })
        bridgeSet(b, "setActiveTrackServerId", { _: String? -> })
        bridgeSet(b, "setActiveTrackMimeType", { _: String? -> })
        bridgeSet(b, "setActiveTrackServerDeclaredTranscode", { _: Boolean -> })
        bridgeSet(b, "setSessionDescription", { _: String? -> })
        bridgeSet(b, "getReplayGainDbForHvc", { 0f })
        bridgeSet(b, "setTrackOffsetFrames", { _: Long -> })
        bridgeSet(b, "setCurrentTrackDurationFrames", { _: Long -> })
        bridgeSet(b, "getScrobbleListener", { null })
        bridgeSet(b, "setScrobbleEndedViaTransition", { _: Boolean -> })
        bridgeSet(b, "setActiveScrobbleMetadata", { _: com.voxmachinaaudio.player.audio.scrobble.ScrobbleMetadata? -> })
        return Rig(b, session, swappable, coordinator, manager, publisher, events, installed, reqA, reqB)
    }

    /** The packed DSD_RAW wire of a native modulated session at [rate]: [rate] / 32 packed frames per second, 4-byte subslots. */
    private fun wireSpec(rate: DsdRate) = StreamSpec(
        sampleRateHz = (rate.bitRateHz / 32L).toInt(), channelCount = 2, subslotSize = 4, bitResolution = 32,
        payloadFormat = PayloadFormat.DSD_RAW, endpointAddress = 0x07, feedbackEndpointAddress = 0x87,
        syncType = SyncType.ASYNCHRONOUS, maxPacketSize = 1024,
    )

    private fun reader(decoder: com.voxmachinaaudio.player.audio.source.SeekablePcmSource) = ModulatingDsdByteReader(
        decoder = decoder, target = DsdRate.DSD64, feed = decoder,
        modulatorFactory = DsdModulatorFactory { _, _, _ -> ScriptedModulatorUnit(channels = 2) },
    )

    /** The track-A pipeline of the live session: a real reader in a real pipeline, started and filled. */
    private fun startedPipeline(decoder: com.voxmachinaaudio.player.audio.source.SeekablePcmSource): BufferedDsdByteSourcePipeline.Pipeline {
        val r = reader(decoder)
        val p = BufferedDsdByteSourcePipeline.wrap(r, r.channelCount, r.dsdRateHz, DsdRate.DSD64)
        assertTrue("track A must fill", p.startAndAwaitFill(5, java.util.concurrent.TimeUnit.SECONDS))
        return p
    }

    private fun payloadB(decoder: ScriptedPcmSource): SessionPayload.ModulatedPayload {
        val orch = ModulatedBuilderHarness.orchestratorHolding(
            ModulatedBuilderHarness.pipelineOver(decoder), ModulatedBuilderHarness.meta(), decoder.totalFrames,
        )
        return ModulatedBuilderHarness.runBuilder(ModulatedBuilderHarness.bridge(), orch).payload as SessionPayload.ModulatedPayload
    }

    private fun swapCommand(
        r: Rig, payload: SessionPayload, meta: com.voxmachinaaudio.player.audio.diagnostics.SourceMetadata?,
        toEntryId: Long? = null,
    ) =
        QueueCommand.SwapSource(
            fromTrack = r.reqA, request = r.reqB, payload = payload,
            generation = r.coordinator.currentGeneration.get(), targetFrames = 777L, sourceMetadata = meta,
            toEntryId = toEntryId,
        )

    private fun invokeSwap(r: Rig, command: QueueCommand.SwapSource) {
        try {
            swapMethod.invoke(r.bridge, command)
        } catch (e: java.lang.reflect.InvocationTargetException) {
            throw e.targetException
        }
    }

    /** Reads the swappable planar-to-exhaustion, returning the bytes per channel delivered across both tracks. */
    private fun drain(swappable: SwappableDsdByteSource): Long {
        val buf = ByteArray(2 * 512)
        var total = 0L
        val deadline = System.nanoTime() + 10_000_000_000L
        while (!swappable.isExhausted && System.nanoTime() < deadline) {
            val n = swappable.readBytes(buf, 512)
            if (n == 0) Thread.sleep(1) else total += n
        }
        assertTrue("drain must finish inside 10 s", swappable.isExhausted)
        return total
    }

    /**
     * TA1 (what tested): Track A (300 source frames) plays on a real modulating pipeline behind a
     *   [SwappableDsdByteSource]; the real swap arm stages a [SessionPayload.ModulatedPayload] for track B
     *   (500 frames, built by the real shared builder), then the swappable is drained. Asserts: the arm
     *   waits the first fill and stages B (`hasPendingSwap`); draining delivers 300 x 8 + 500 x 8 = 6 400
     *   bytes per channel (A's 2 400 then B's 4 000 - a swap that never adopted B would stop at 2 400);
     *   the commit installs exactly ONE new active pipeline (B's, whose upstream is B's reader), tears
     *   down A's (A's producer thread is no longer alive and A's decoder was closed exactly once), writes NO DSD
     *   stream info, leaves the session's target frames at 777 (the shell starts them at 0; the arm's extension by
     *   the command's 777 is what reads as 777), and leaves one [QueueEventBridge.PendingTransition] whose `modulatedSpec` is B's
     *   spec; the real Phase B publish then moves the published render to B's source and chain.
     * TA2 (user-observable): The second track of a modulated queue starts gaplessly from its own
     *   modulation, the first track's producer does not leak, the seek bar extends by the new track's
     *   length, and the format line / Signal Path name track B once it is audible.
     * TA3 (semantics): The drain-swap contract (`queue.TR6`: causal commit at the source swap, display at
     *   the audible boundary) for the modulated family: byte-side swap exactly as native DSD, with no
     *   fabricated `DsdStreamInfo` (`SessionPayload.ModulatedPayload` KDoc) and the R1 per-track republish.
     */
    @Test
    fun `a modulated payload is staged, committed on drain and published at the boundary`() {
        val decoderA = ScriptedPcmSource(totalFrames = 300L)
        val pipelineA = startedPipeline(decoderA)
        val r = rig(PipelineDomain.DSD_MODULATED, pipelineA.source, pipelineA)
        val srcB = ModulatedRenderFixtures.source(sampleRateHz = 96_000, bitDepth = 24)
        val decoderB = ScriptedPcmSource(sampleRateHz = 44_100, totalFrames = 500L)
        val payload = payloadB(decoderB)
        r.publisher.setStaticTier(
            source = ModulatedRenderFixtures.source(), render = ModulatedRenderFixtures.modulated(),
            device = null, resamplerConfig = null, transportConfig = null,
        )

        invokeSwap(r, swapCommand(r, payload, srcB))
        assertTrue("the arm must stage B", r.swappable.hasPendingSwap)

        val total = drain(r.swappable)

        assertEquals("A's 300 x 8 plus B's 500 x 8 bytes per channel", 6_400L, total)
        assertEquals(listOf("setActiveDsdPipeline(non-null)"), r.events)
        val installed = r.installed.single()!!
        assertSame("the installed pipeline wraps B's reader", payload.reader, installed.upstream)
        pipelineA.producerThread.join(2_000)
        assertFalse("A's producer is gone after the commit", pipelineA.producerThread.isAlive)
        assertEquals("A's decoder is closed exactly once", 1, decoderA.closes)
        val targetFrames = PacedStreamingSession::class.java.getDeclaredField("_targetFrames").also { it.isAccessible = true }
            .get(r.session) as AtomicLong
        assertEquals(777L, targetFrames.get())
        val pending = (QueueEventBridge::class.java.getDeclaredField("pendingTransitions").also { it.isAccessible = true }
            .get(r.bridge) as ConcurrentLinkedDeque<*>).single() as QueueEventBridge.PendingTransition
        assertSame(payload.spec, pending.modulatedSpec)
        assertEquals(srcB, pending.sourceMetadata)

        phaseB.invoke(r.bridge, pending.copy(displayCommands = emptyList()))
        val published = r.publisher.diagnostics.value.render as RenderTruth.ModulatedDsdRender
        assertEquals(srcB, published.source)
        assertEquals("FLAC 96 kHz / 24 → DSD256", ModulationStageDerivation.formatLine(published))
        assertEquals(payload.spec.oversampleLabel, published.oversampleStage)
        installed.stopAndJoin()
    }

    /**
     * TA1 (what tested): With a modulated session, a modulated payload whose decoder blocks its first
     *   read for ~2.6 s is staged when the incoming track is a NETWORK URI (budget 8 s) and is refused
     *   (not staged, nothing installed, the payload released so the decoder is closed) when the incoming
     *   track is a LOCAL URI (budget 2 s); the budgets are `PrewarmController.prewarmReadyLatchSecondsFor`.
     * TA2 (user-observable): A gapless advance onto a slow-to-open network track still happens
     *   gaplessly instead of silently degrading to a cold start (an audible gap) because a fixed 2 s
     *   wait expired on a connection that needs longer; a local track that stalls still falls back.
     * TA3 (semantics): Risen Wire Gate 6 ("mirror" = reuse the forged per-source latch budget): the
     *   modulated swap arm takes `prewarmReadyLatchSecondsFor(command.request.uriString)`, not a literal.
     */
    @Test
    fun `the first-fill wait follows the incoming track's source`() {
        // NETWORK: the fill lands at ~2.6 s, inside the 8 s budget.
        run {
            val pipelineA = startedPipeline(ScriptedPcmSource(totalFrames = 300L))
            val r = rig(PipelineDomain.DSD_MODULATED, pipelineA.source, pipelineA, uriB = "https://nas.example/b.flac")
            val gate = CountDownLatch(1)
            val decoderB = ScriptedPcmSource(totalFrames = 500L).also { it.gate = gate }
            val payload = payloadB(decoderB)
            val opener = Thread { Thread.sleep(2_600); gate.countDown() }.also { it.start() }
            invokeSwap(r, swapCommand(r, payload, ModulatedRenderFixtures.source()))
            opener.join()
            assertTrue("a network first fill at 2.6 s must be waited for", r.swappable.hasPendingSwap)
            r.swappable.cancelPendingSwap()
            pipelineA.stopAndJoin()
        }
        // LOCAL: the same 2.6 s fill exceeds the 2 s budget; the arm refuses and releases.
        run {
            val pipelineA = startedPipeline(ScriptedPcmSource(totalFrames = 300L))
            val r = rig(PipelineDomain.DSD_MODULATED, pipelineA.source, pipelineA, uriB = "file:///b.flac")
            val gate = CountDownLatch(1)
            val decoderB = ScriptedPcmSource(totalFrames = 500L).also { it.gate = gate }
            val payload = payloadB(decoderB)
            invokeSwap(r, swapCommand(r, payload, ModulatedRenderFixtures.source()))
            assertFalse("a local first fill past 2 s must not be staged", r.swappable.hasPendingSwap)
            assertTrue(r.events.isEmpty())
            gate.countDown()
            val deadline = System.nanoTime() + 3_000_000_000L
            while (decoderB.closes == 0 && System.nanoTime() < deadline) Thread.sleep(5)
            assertEquals("the refused payload's decoder is released", 1, decoderB.closes)
            pipelineA.stopAndJoin()
        }
    }

    private class StubReader : DsdByteReader {
        override val channelCount = 2
        override val dsdRateHz = 2_822_400L
        override val dsdRate: DsdRate? = DsdRate.DSD64
        override val isExhausted = false
        override val isSeekable = false
        @Volatile var closed = false
        override fun readBytes(output: ByteArray, bytesPerChannel: Int) = 0
        override fun seekTo(dsdByteOffsetPerChannel: Long) = 0L
        override fun close() { closed = true }
    }

    private fun streamInfo() = DsdStreamInfo(
        sampleRateHz = 2_822_400L, channelCount = 2, sampleCountPerChannel = 2_822_400L, dsdRate = DsdRate.DSD64,
        durationMs = 1_000L, blockSizePerChannel = 4_096, dataOffset = 0L, dataSize = 2_822_400L / 8 * 2,
        interleaveMode = DsdInterleaveMode.BLOCK_PER_CHANNEL, bitOrder = DsdBitOrder.MSB_FIRST,
    )

    /**
     * TA1 (what tested): Through the real swap arm, a DoP payload and a Native payload offered to a
     *   MODULATED session, and a modulated payload offered to a NATIVE-DSD and to a DoP session, are each
     *   refused at the door: nothing is staged (`hasPendingSwap` false), no pipeline or stream info is
     *   written, and the payload is released (the stub reader is closed / the decoder is closed).
     * TA2 (user-observable): A queue that mixes DSD files and PCM tracks under the creed never splices
     *   one family's stream into the other's session; the boundary becomes a clean cold start.
     * TA3 (semantics): The cross-family admission rule (`PacedStreamingSession.admitsPayload`) at the
     *   three drain-swap doors, each fail-CLOSED with its own exit.
     */
    @Test
    fun `every drain-swap door refuses the other family`() {
        for ((domain, offered) in listOf(
            PipelineDomain.DSD_MODULATED to "dop", PipelineDomain.DSD_MODULATED to "native",
            PipelineDomain.DSD_NATIVE to "modulated", PipelineDomain.DOP to "modulated",
        )) {
            val old = StubReader()
            val r = rig(domain, old, active = null)
            val stub = StubReader()
            val decoder = ScriptedPcmSource(totalFrames = 1_000L)
            val payload: SessionPayload = when (offered) {
                "dop" -> SessionPayload.DopPayload(stub, streamInfo(), DsdRate.DSD64)
                "native" -> SessionPayload.NativePayload(stub, streamInfo(), DsdRate.DSD64)
                else -> payloadB(decoder)
            }
            invokeSwap(r, swapCommand(r, payload, null))
            assertFalse("$domain <- $offered must not stage", r.swappable.hasPendingSwap)
            assertTrue("$domain <- $offered wrote: ${r.events}", r.events.isEmpty())
            if (offered == "modulated") assertEquals("$domain <- $offered", 1, decoder.closes)
            else assertTrue("$domain <- $offered", stub.closed)
            assertNotNull(r.swappable)
        }
    }

    /**
     * TA1 (what tested): DENSITY = WIRE AT THE DOOR. Through the real modulated drain-swap arm, a DSD64
     *   payload offered to a session whose wire is DSD128 is refused (nothing staged, no pipeline
     *   installed, the payload released so its decoder is closed exactly once); the same payload offered
     *   to a session that has NO transport spec (the wire cannot be read) is refused likewise; offered to
     *   a session whose wire is DSD64 it is staged.
     * TA2 (user-observable): A reader modulated at one DSD density is never spliced under a wire of
     *   another (the wrong rate on the DAC); the boundary falls back to a cold start at the wire's rate.
     * TA3 (semantics): Seat E P2-d: density = wire is a property of the door itself
     *   (`ModulatedPayloadFactory.wireRateOf` + `adoptable`), not only of the four upstream guards; fail
     *   CLOSED like the family door.
     */
    @Test
    fun `the modulated drain-swap door refuses a payload whose density is not the session's wire`() {
        for ((wire, expectStaged) in listOf<Pair<DsdRate?, Boolean>>(DsdRate.DSD128 to false, null to false, DsdRate.DSD64 to true)) {
            val pipelineA = startedPipeline(ScriptedPcmSource(totalFrames = 300L))
            val r = rig(PipelineDomain.DSD_MODULATED, pipelineA.source, pipelineA, wire = wire)
            val decoderB = ScriptedPcmSource(totalFrames = 500L)
            val payload = payloadB(decoderB)
            invokeSwap(r, swapCommand(r, payload, ModulatedRenderFixtures.source()))
            assertEquals("wire=$wire", expectStaged, r.swappable.hasPendingSwap)
            if (expectStaged) {
                r.swappable.cancelPendingSwap()
            } else {
                assertTrue("wire=$wire wrote: ${r.events}", r.events.isEmpty())
                assertEquals("wire=$wire: the refused payload's decoder is released once", 1, decoderB.closes)
            }
            pipelineA.stopAndJoin()
        }
    }

    /** An upstream whose `close()` blocks on [gate] (up to 5 s) and records which thread called it. */
    private class BlockingCloseReader(
        private val inner: DsdByteReader,
        private val gate: CountDownLatch,
    ) : DsdByteReader by inner {
        val closers = java.util.concurrent.CopyOnWriteArrayList<Thread>()
        override fun close() {
            closers += Thread.currentThread()
            gate.await(5, java.util.concurrent.TimeUnit.SECONDS)
            inner.close()
        }
    }

    /** A finite DSD byte reader: [total] bytes per channel of 0x69, then exhausted. */
    private class FiniteDsdReader(private val total: Int) : DsdByteReader {
        override val channelCount = 2
        override val dsdRateHz = 2_822_400L
        override val dsdRate: DsdRate? = DsdRate.DSD64
        override val isSeekable = false
        private var served = 0
        override val isExhausted: Boolean get() = served >= total
        override fun readBytes(output: ByteArray, bytesPerChannel: Int): Int {
            val n = minOf(bytesPerChannel, total - served)
            for (c in 0 until 2) for (i in 0 until n) output[c * n + i] = 0x69
            served += n
            return n
        }
        override fun seekTo(dsdByteOffsetPerChannel: Long) = 0L
        override fun close() {}
    }

    /**
     * TA1 (what tested): For each of the three DSD drain-swap arms (DoP, Native, Modulated) the outgoing
     *   pipeline's upstream is made to BLOCK in `close()` (up to 5 s), as a stalled network cancel or a
     *   slow decoder/unit teardown would. The commit - the swappable's drain reaching the staged source -
     *   completes in under 3 s, the outgoing producer is still alive afterwards (it is the one blocked in
     *   `close()`), the thread that called `upstream.close()` first is that PRODUCER thread and not the
     *   committing thread, and once the block is released the producer exits (joined within 2 s).
     * TA2 (user-observable): A gapless boundary never waits on the old track's teardown: the thread that
     *   feeds the DAC is not held by a decoder close, a unit free or a socket cancel.
     * TA3 (semantics): queue_charter PS4 (non-blocking duties on the pacing thread) and F-AC' (a): the
     *   three onSwapCommitted arms call `requestStop()`, never `stopAndJoin()` (which closes the upstream
     *   on the CALLING thread and joins). The outgoing producer is parked at end-of-stream at a commit by
     *   construction (`SwappableDsdByteSource.tryCommitPending` is entered only for an exhausted source),
     *   so the stop flag releases its park within one 50 ms tick and its own `finally` closes the upstream.
     */
    @Test
    fun `no drain-swap arm joins or closes the outgoing producer on the committing thread`() {
        for (arm in listOf("modulated", "dop", "native")) {
            val gate = CountDownLatch(1)
            val decoderA = ScriptedPcmSource(totalFrames = 300L)
            val outgoing: BlockingCloseReader
            val pipelineA: BufferedDsdByteSourcePipeline.Pipeline
            if (arm == "modulated") {
                val real = reader(decoderA)
                outgoing = BlockingCloseReader(real, gate)
            } else {
                outgoing = BlockingCloseReader(FiniteDsdReader(total = 2_400), gate)
            }
            pipelineA = BufferedDsdByteSourcePipeline.wrap(outgoing, outgoing.channelCount, outgoing.dsdRateHz, DsdRate.DSD64)
            assertTrue("$arm: track A must fill", pipelineA.startAndAwaitFill(5, java.util.concurrent.TimeUnit.SECONDS))
            val domain = when (arm) {
                "modulated" -> PipelineDomain.DSD_MODULATED
                "dop" -> PipelineDomain.DOP
                else -> PipelineDomain.DSD_NATIVE
            }
            val r = rig(domain, pipelineA.source, pipelineA)
            val payload: SessionPayload = when (arm) {
                "modulated" -> payloadB(ScriptedPcmSource(sampleRateHz = 44_100, totalFrames = 500L))
                "dop" -> SessionPayload.DopPayload(FiniteDsdReader(total = 4_000), streamInfo(), DsdRate.DSD64)
                else -> SessionPayload.NativePayload(FiniteDsdReader(total = 4_000), streamInfo(), DsdRate.DSD64)
            }
            invokeSwap(r, swapCommand(r, payload, null))
            assertTrue("$arm: the arm must stage B", r.swappable.hasPendingSwap)

            val committingThread = Thread.currentThread()
            val startedAt = System.nanoTime()
            drain(r.swappable)
            val elapsedMs = (System.nanoTime() - startedAt) / 1_000_000L
            assertTrue("$arm: the commit must not wait on the outgoing teardown (took ${elapsedMs} ms)", elapsedMs < 3_000L)
            assertEquals("$arm: the commit installed B's pipeline", 1, r.installed.size)

            // The producer's own finally is the first (and only) caller of upstream.close(), on ITS thread.
            val deadline = System.nanoTime() + 2_000_000_000L
            while (outgoing.closers.isEmpty() && System.nanoTime() < deadline) Thread.sleep(5)
            assertEquals("$arm: exactly one close so far", 1, outgoing.closers.size)
            assertSame("$arm: the close is made by the producer thread", pipelineA.producerThread, outgoing.closers.first())
            assertTrue("$arm: not the committing thread", outgoing.closers.first() !== committingThread)
            assertTrue("$arm: the producer is still inside its blocked close", pipelineA.producerThread.isAlive)

            gate.countDown()
            pipelineA.producerThread.join(2_000)
            assertFalse("$arm: the producer exits once the close returns", pipelineA.producerThread.isAlive)
            r.installed.single()!!.stopAndJoin()
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun stagedSlot(r: Rig): AtomicReference<BufferedDsdByteSourcePipeline.Pipeline?> =
        QueueEventBridge::class.java.getDeclaredField("pendingStagedDsdPipeline").also { it.isAccessible = true }
            .get(r.bridge) as AtomicReference<BufferedDsdByteSourcePipeline.Pipeline?>

    private fun entryId(r: Rig, request: OneFilePlaybackRequest): Long =
        r.manager.displayOrderSnapshot().first.single { it.request === request }.entryId

    /** A long finite DSD reader that counts its closes, so a pipeline over it that is stopped is visible. */
    private class CountingDsdReader(private val inner: DsdByteReader = FiniteDsdReader(total = 10_000_000)) : DsdByteReader by inner {
        val closes = AtomicInteger(0)
        override fun close() { closes.incrementAndGet(); inner.close() }
    }

    private fun awaitReaderCloses(reader: CountingDsdReader, expected: Int) {
        val deadline = System.nanoTime() + 3_000_000_000L
        while (reader.closes.get() < expected && System.nanoTime() < deadline) Thread.sleep(5)
    }

    private fun startedDsdPipeline(reader: CountingDsdReader): BufferedDsdByteSourcePipeline.Pipeline {
        val p = BufferedDsdByteSourcePipeline.wrap(reader, reader.channelCount, reader.dsdRateHz, DsdRate.DSD64)
        assertTrue("the pipeline must fill", p.startAndAwaitFill(5, java.util.concurrent.TimeUnit.SECONDS))
        return p
    }

    /**
     * TA1 (what tested): The same two legs as the modulated test, through the real DoP arm (`SessionPayload.DopPayload`, DOP
     *   session) and the real Native arm (`SessionPayload.NativePayload`, native DSD session). STALE leg: a newer pipeline N
     *   is staged (in `pendingStagedDsdPipeline` and as the swappable's pending swap) and an arm whose `toEntryId` is A's
     *   entry, not the true next, is offered: N stays in the slot, its producer is alive and its reader unclosed, the swappable
     *   still has its pending swap, nothing is installed, and the stale arm's own reader is closed (its pipeline stopped and
     *   payload released). CURRENT leg: with an older pipeline O in the slot, an arm whose `toEntryId` is the true next
     *   stages, the slot holds that arm's pipeline (upstream is the payload's reader), and O is stopped (reader closed, producer gone).
     *
     * TA2 (user-observable): A late, stale preparation of the old next DSD song cannot stop the pipeline of the song the queue
     *   now names next, so that song still starts gaplessly; a current preparation still replaces an older one without leaking
     *   its producer thread.
     *
     * TA3 (semantics): Rite of the Sounding Track G2 coda, Errant finding (1) and Logis P1-1 (the DoP and Native arms were
     *   covered by text pins only): the slot is claimed only inside the staging hold, after the checks, and a refused arm
     *   stops only its own pipeline. DECLARED: the Unsafe bridge and session shells; the pipelines over a finite reader
     *   (10 000 000 bytes per channel) that counts its closes; the older pipelines placed in the slot by reflection. The
     *   DSD-to-PCM arm is not a DSD-family claim site (the pin counts three claims: DoP, Native, Modulated).
     */
    @Test
    fun `a stale dop or native arm leaves the newer staged pipeline alone and a current arm supersedes the older one`() {
        for (arm in listOf("dop", "native")) {
            val domain = if (arm == "dop") PipelineDomain.DOP else PipelineDomain.DSD_NATIVE
            fun payloadOver(reader: DsdByteReader): SessionPayload =
                if (arm == "dop") SessionPayload.DopPayload(reader, streamInfo(), DsdRate.DSD64)
                else SessionPayload.NativePayload(reader, streamInfo(), DsdRate.DSD64)

            // STALE
            run {
                val pipelineA = startedDsdPipeline(CountingDsdReader())
                val r = rig(domain, pipelineA.source, pipelineA)
                val readerN = CountingDsdReader()
                val n = startedDsdPipeline(readerN)
                val gen = r.coordinator.currentGeneration.get()
                r.swappable.prepareSwap(newSource = n.source, newDurationFrames = 500L, expectedGeneration = gen, generationFn = { gen })
                stagedSlot(r).set(n)
                assertTrue("$arm: fixture", r.swappable.hasPendingSwap)

                val readerS = CountingDsdReader()
                val stale = swapCommand(r, payloadOver(readerS), null, toEntryId = entryId(r, r.reqA))
                assertTrue("$arm: the fixture is stale", stale.toEntryId != r.manager.trueNextEntryId())
                invokeSwap(r, stale)

                assertSame("$arm: the newer pipeline is still in the slot", n, stagedSlot(r).get())
                assertTrue("$arm: the newer producer was not stopped", n.producerThread.isAlive)
                assertEquals("$arm: the newer reader was not closed", 0, readerN.closes.get())
                assertTrue("$arm: the staged swap is untouched", r.swappable.hasPendingSwap)
                assertTrue("$arm: nothing installed: ${r.events}", r.events.isEmpty())
                awaitReaderCloses(readerS, 1)
                assertTrue("$arm: the stale arm's own pipeline was stopped and its payload released", readerS.closes.get() >= 1)

                r.swappable.cancelPendingSwap()
                stagedSlot(r).set(null)
                n.stopAndJoin()
                pipelineA.stopAndJoin()
            }
            // CURRENT
            run {
                val pipelineA = startedDsdPipeline(CountingDsdReader())
                val r = rig(domain, pipelineA.source, pipelineA)
                val readerO = CountingDsdReader()
                val o = startedDsdPipeline(readerO)
                stagedSlot(r).set(o)

                val readerC = CountingDsdReader()
                invokeSwap(r, swapCommand(r, payloadOver(readerC), null, toEntryId = r.manager.trueNextEntryId()))

                assertTrue("$arm: the current arm stages", r.swappable.hasPendingSwap)
                val claimed = stagedSlot(r).get()!!
                assertTrue("$arm: the slot moved off the older pipeline", claimed !== o)
                assertSame("$arm: the slot holds the current arm's pipeline", readerC, claimed.upstream)
                awaitReaderCloses(readerO, 1)
                // stopAndJoin may close the upstream on both the caller and the producer's finally, so the raw count is not pinned.
                assertTrue("$arm: the older pipeline was stopped (reader closed)", readerO.closes.get() >= 1)
                o.producerThread.join(2_000)
                assertFalse("$arm: the older producer is gone", o.producerThread.isAlive)
                assertEquals("$arm: the current reader is live", 0, readerC.closes.get())

                r.swappable.cancelPendingSwap()
                stagedSlot(r).set(null)
                claimed.stopAndJoin()
                pipelineA.stopAndJoin()
            }
        }
    }

    private fun awaitCloses(decoder: ScriptedPcmSource, expected: Int) {
        val deadline = System.nanoTime() + 3_000_000_000L
        while (decoder.closes < expected && System.nanoTime() < deadline) Thread.sleep(5)
    }

    /**
     * TA1 (what tested): Through the real modulated swap arm. STALE leg: track B's pipeline N (decoder N, started and filled) is
     *   STAGED - in the bridge's `pendingStagedDsdPipeline` slot and as the swappable's pending swap - and a second payload
     *   S arrives whose `toEntryId` is A's entry (not the true next, B). After the arm returns: the slot still holds N; N's
     *   producer is alive and N's decoder is not closed; the swappable still has its pending swap; S's own pipeline was
     *   stopped (S's decoder closed once, S's producer gone) and the slot never held it. CURRENT leg: an older pipeline O sits
     *   in the slot, and a payload C whose `toEntryId` IS the true next is offered: the arm stages it (`hasPendingSwap`), the
     *   slot now holds C's pipeline (upstream is C's reader), and O was stopped (O's decoder closed once, O's producer gone).
     *
     * TA2 (user-observable): A late, stale preparation of the old next song, refused at staging, cannot stop the pipeline of
     *   the song the queue now names next, so that song still starts gaplessly; and a current preparation still replaces an
     *   older one without leaking its producer thread.
     *
     * TA3 (semantics): Rite of the Sounding Track G2 coda, Errant finding (1): the staged-pipeline slot is claimed only
     *   after the staging re-verify hold passes (generation, epoch and `toEntryId` against the true next), so a refused arm
     *   never touches a slot it did not claim, and `releaseUnstagedDsd` stops the refused arm's own pipeline
     *   unconditionally. DECLARED: the Unsafe bridge and session shells; the older pipelines are set into the slot by
     *   reflection (the state a prior arm would have left); the modulated arm stands for the DSD stream and Native arms,
     *   which are pinned by source in `QueueEventBridgeWithdrawnPrewarmTest`.
     */
    @Test
    fun `a stale dsd arm leaves the newer staged pipeline alone and a current arm supersedes the older one`() {
        // STALE: a newer pipeline N is staged; the stale arm S is refused at the hold.
        run {
            val pipelineA = startedPipeline(ScriptedPcmSource(totalFrames = 300L))
            val r = rig(PipelineDomain.DSD_MODULATED, pipelineA.source, pipelineA)
            val decoderN = ScriptedPcmSource(totalFrames = 500L)
            val n = startedPipeline(decoderN)
            val gen = r.coordinator.currentGeneration.get()
            r.swappable.prepareSwap(newSource = n.source, newDurationFrames = 500L, expectedGeneration = gen, generationFn = { gen })
            stagedSlot(r).set(n)
            assertTrue(r.swappable.hasPendingSwap)

            val decoderS = ScriptedPcmSource(totalFrames = 500L)
            val stale = swapCommand(r, payloadB(decoderS), null, toEntryId = entryId(r, r.reqA))
            assertTrue("the fixture is stale", stale.toEntryId != r.manager.trueNextEntryId())
            invokeSwap(r, stale)

            assertSame("the newer pipeline is still in the slot", n, stagedSlot(r).get())
            assertTrue("the newer pipeline's producer was not stopped", n.producerThread.isAlive)
            assertEquals("the newer pipeline's decoder was not closed", 0, decoderN.closes)
            assertTrue("the staged swap is untouched", r.swappable.hasPendingSwap)
            assertTrue("nothing was committed or installed", r.events.isEmpty())
            awaitCloses(decoderS, 1)
            assertEquals("the stale arm's own pipeline was stopped and its payload released", 1, decoderS.closes)

            r.swappable.cancelPendingSwap()
            stagedSlot(r).set(null)
            n.stopAndJoin()
            pipelineA.stopAndJoin()
        }
        // CURRENT: the true-next arm claims the slot and stops the older pipeline O.
        run {
            val pipelineA = startedPipeline(ScriptedPcmSource(totalFrames = 300L))
            val r = rig(PipelineDomain.DSD_MODULATED, pipelineA.source, pipelineA)
            val decoderO = ScriptedPcmSource(totalFrames = 500L)
            val o = startedPipeline(decoderO)
            stagedSlot(r).set(o)

            val decoderC = ScriptedPcmSource(totalFrames = 500L)
            val payloadC = payloadB(decoderC)
            invokeSwap(r, swapCommand(r, payloadC, null, toEntryId = r.manager.trueNextEntryId()))

            assertTrue("the current arm stages", r.swappable.hasPendingSwap)
            val claimed = stagedSlot(r).get()!!
            assertTrue("the slot moved off the older pipeline", claimed !== o)
            assertSame("the slot holds the current arm's pipeline", payloadC.reader, claimed.upstream)
            awaitCloses(decoderO, 1)
            assertEquals("the older pipeline was stopped", 1, decoderO.closes)
            o.producerThread.join(2_000)
            assertFalse("the older producer is gone", o.producerThread.isAlive)
            assertEquals("the current pipeline is live", 0, decoderC.closes)

            r.swappable.cancelPendingSwap()
            stagedSlot(r).set(null)
            claimed.stopAndJoin()
            pipelineA.stopAndJoin()
        }
    }

    /** Track A's decoder answering [endedAtShapeChange] as its [com.voxmachinaaudio.player.common.DecodeEndWitness]. */
    private class WitnessedDecoder(
        private val inner: ScriptedPcmSource,
        override val endedAtShapeChange: Boolean,
    ) : com.voxmachinaaudio.player.audio.source.SeekablePcmSource by inner,
        com.voxmachinaaudio.player.common.DecodeEndWitness

    /** Drives the real modulated drain-swap commit with A's decoder ending as [aEndedAtShapeChange]; returns the notices. */
    private fun commitNotices(aEndedAtShapeChange: Boolean): Int {
        val count = AtomicInteger(0)
        val slm = com.voxmachinaaudio.player.engine.session.SessionLifecycleManagerFixture.build(
            onDecodeEndedAtShapeChange = { count.incrementAndGet() },
        )
        val pipelineA = startedPipeline(WitnessedDecoder(ScriptedPcmSource(totalFrames = 300L), aEndedAtShapeChange))
        val r = rig(PipelineDomain.DSD_MODULATED, pipelineA.source, pipelineA, noticeDecodeEndOf = slm::noticeDecodeEndOf)
        val payload = payloadB(ScriptedPcmSource(sampleRateHz = 44_100, totalFrames = 500L))
        invokeSwap(r, swapCommand(r, payload, ModulatedRenderFixtures.source(sampleRateHz = 96_000, bitDepth = 24)))
        assertTrue("the arm must stage B", r.swappable.hasPendingSwap)
        assertEquals("A's and B's bytes are both delivered", 6_400L, drain(r.swappable))
        assertEquals("the commit installed B", listOf("setActiveDsdPipeline(non-null)"), r.events)
        return count.get()
    }

    /**
     * TA1 (what tested): Track A's modulating reader sits over a decoder that is a DecodeEndWitness; the real swap arm
     *   stages B and the drain reaches the real commit (QueueEventBridge's modulated onSwapCommitted), whose notice call
     *   is wired to the real SessionLifecycleManager.noticeDecodeEndOf. Asserts one notice when A ended at a change of
     *   shape and none when it ended naturally; B is installed and both tracks' bytes are delivered either way.
     * TA2 (user-observable): on the DSD Modulated path, a queued track that ended early at a change of shape shows "File
     *   could not be decoded" once, and the next track still follows gaplessly.
     * TA3 (semantics): campaign_rite_of_the_witnessed_family.md §5 ("Notice, then move on") on the modulated drain-swap
     *   lane; G2 cure item 1. DECLARED fakes as this class (scripted decoder and unit, Unsafe bridge shell).
     */
    @Test
    fun `the modulated drain-swap commit raises the notice once when the outgoing track ended at a change of shape`() {
        assertEquals("one notice for A ended at a change of shape", 1, commitNotices(aEndedAtShapeChange = true))
        assertEquals("no notice for A ended naturally", 0, commitNotices(aEndedAtShapeChange = false))
    }
}
