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

import com.voxmachinaaudio.player.audio.PcmFloatSource
import com.voxmachinaaudio.player.audio.decode.FfmpegPcmSource
import com.voxmachinaaudio.player.audio.diagnostics.EngineDiagnosticsPublisher
import com.voxmachinaaudio.player.audio.dsd.BufferedDsdPcmPipeline
import com.voxmachinaaudio.player.audio.source.BufferedSourcePipeline
import com.voxmachinaaudio.player.audio.source.PcmFloatBuffer
import com.voxmachinaaudio.player.audio.source.PipelineDomain
import com.voxmachinaaudio.player.audio.source.SourceFormat
import com.voxmachinaaudio.player.audio.source.SwappablePcmSource
import com.voxmachinaaudio.player.common.FidelityPolicy
import com.voxmachinaaudio.player.engine.session.PacedStreamingSession
import com.voxmachinaaudio.player.engine.session.SessionPayload
import com.voxmachinaaudio.player.engine.session.T14Request
import com.voxmachinaaudio.player.engine.session.T14Result
import com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackRequest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import sun.misc.Unsafe
import java.util.concurrent.ConcurrentLinkedDeque
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.reflect.full.callSuspend
import kotlin.reflect.full.declaredMemberFunctions
import kotlin.reflect.jvm.isAccessible

/**
 * Rite of the Witnessed Family G3, cure order A1: a raw TrueHD/MLP next track (an FFmpeg decoder that states no total)
 * carries its stored length on every queue lane, and with no stored length it still starts and plays to exhaustion.
 *
 * Driven for real: `QueueEventBridge.executeQueueSwapSource` (the gapless drain-swap; committed by reading through the
 * real [SwappablePcmSource], the pacing thread's own act), `QueueEventBridge.commitPipelinePayload` (the immediate cut,
 * up to the T14 request it hands the pacing thread), and `QueueEventBridge.buildModulatedPrewarmResult` (the PCM-to-DSD
 * prewarm, through the real [com.voxmachinaaudio.player.engine.session.ModulatedPayloadFactory]).
 *
 * DECLARED fakes (TA3): the Unsafe-allocated bridge and session shells of [WideSwapConformProductionPathTest]; the raw
 * stream's decoder is an Unsafe-allocated [FfmpegPcmSource] with its rate and channels set and no total (exactly what
 * the native open reports for a raw .thd/.mlp; it is never read), behind a pipeline whose readable source is a
 * deterministic frame source standing in for its decoded PCM; the immediate cut's ack is answered `Superseded` by the
 * test (the request it carries is the observed fact); the modulating unit and decoder of [ModulatedBuilderHarness].
 * Hand figures at 48 kHz: stored 4,800 source frames (100 ms); DSD64 packs 88,200 frames per second, so 4,800 source
 * frames at 48 kHz are 8,820 packed frames. Attestation standard: Doctrine/test_attestation_charter.md.
 */
class WitnessedFamilyStoredLengthLanesTest {

    private val unsafe: Unsafe by lazy {
        Unsafe::class.java.getDeclaredField("theUnsafe").also { it.isAccessible = true }.get(null) as Unsafe
    }

    private fun bridgeSet(b: QueueEventBridge, name: String, value: Any?) {
        QueueEventBridge::class.java.getDeclaredField(name).also { it.isAccessible = true }.set(b, value)
    }

    private fun sessionSet(s: PacedStreamingSession, name: String, value: Any?) {
        PacedStreamingSession::class.java.getDeclaredField(name).also { it.isAccessible = true }.set(s, value)
    }

    /** The raw stream's decoder as the native open leaves it: a rate and channels, and no total (0). */
    private fun rawStreamDecoder(rateHz: Int = 48_000): FfmpegPcmSource {
        val d = unsafe.allocateInstance(FfmpegPcmSource::class.java) as FfmpegPcmSource
        fun set(name: String, value: Any?) {
            FfmpegPcmSource::class.java.getDeclaredField(name).also { it.isAccessible = true }.set(d, value)
        }
        set("nativeHandle", AtomicLong(0L))
        set("_sampleRateHz", rateHz)
        set("_channelCount", 2)
        set("_sourceBitDepth", 24)
        assertEquals("the decoder states no total", 0L, d.totalFrames)
        return d
    }

    /** [frames] stereo frames; sample (frame f, channel k) = (f * 16 + k + 1) / 256. */
    private class Decoded(private val frames: Int) : PcmFloatSource {
        override val channelCount = 2
        override val sampleRateHz = 48_000
        override val sourceBitDepth = 24
        private var position = 0
        override val isExhausted: Boolean get() = position >= frames
        override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int {
            val n = minOf(requestedFrames, frames - position)
            var o = 0
            for (f in position until position + n) for (k in 0 until 2) target[o++] = (f * 16 + k + 1) / 256f
            position += n
            return n
        }
        override fun close() {}
    }

    private class Rig(
        val bridge: QueueEventBridge,
        val session: PacedStreamingSession,
        val swappable: SwappablePcmSource,
        val coordinator: PlaybackQueueCoordinator,
        val scope: CoroutineScope,
        val reqA: OneFilePlaybackRequest,
        val reqB: OneFilePlaybackRequest,
        val outgoing: PcmFloatSource,
    ) {
        val targetFrames: Long
            get() = (PacedStreamingSession::class.java.getDeclaredField("_targetFrames").also { it.isAccessible = true }
                .get(session) as AtomicLong).get()
    }

    private fun rig(): Rig {
        val reqA = OneFilePlaybackRequest(id = 1, uriString = "content://a.flac", displayName = "A")
        val reqB = OneFilePlaybackRequest(id = 2, uriString = "content://b.thd", displayName = "B", mimeType = "audio/true-hd")
        val manager = QueueManager(listOf(reqA, reqB))
        val coordinator = PlaybackQueueCoordinator(manager)
        val outgoing = Decoded(20)
        val swappable = SwappablePcmSource(outgoing)

        val session = unsafe.allocateInstance(PacedStreamingSession::class.java) as PacedStreamingSession
        sessionSet(session, "_targetFrames", AtomicLong(0L))
        sessionSet(session, "_framesEmitted", AtomicLong(0L))
        sessionSet(session, "_currentTrackGeneration", AtomicLong(0L))
        sessionSet(session, "_t14Request", AtomicReference<Any?>(null))
        sessionSet(session, "drainCommits", AtomicLong(0L))
        sessionSet(session, "pipelineDomain", PipelineDomain.FLOAT32)

        val scope = CoroutineScope(SupervisorJob())
        val b = ModulatedBuilderHarness.wideAutoShell()
        bridgeSet(b, "scope", scope)
        bridgeSet(b, "queueManager", manager)
        bridgeSet(b, "queueCoordinator", coordinator)
        bridgeSet(b, "queueLock", Any())
        bridgeSet(b, "commitGuardLock", Any())
        bridgeSet(b, "pendingStagedDsdPipeline", AtomicReference<Any?>(null))
        bridgeSet(b, "stagedDrainExtension", AtomicReference<Pair<Long, Long>?>(null))
        bridgeSet(b, "pendingTransitions", ConcurrentLinkedDeque<QueueEventBridge.PendingTransition>())
        bridgeSet(b, "pendingTransitionCount", AtomicInteger(0))
        val prewarmMirror = MutableStateFlow(false)
        bridgeSet(b, "_isPrewarmActive", prewarmMirror)
        bridgeSet(b, "isPrewarmActive", prewarmMirror.asStateFlow())
        bridgeSet(b, "cancellationEpoch", AtomicInteger(0))
        bridgeSet(b, "tappedSkip", AtomicReference<Any?>(null))
        bridgeSet(b, "queueSessionGeneration", AtomicLong(-1L))
        bridgeSet(b, "diagnosticsPublisher", EngineDiagnosticsPublisher())
        bridgeSet(b, "getActiveSession", { session })
        bridgeSet(b, "getActiveSwappableSource", { swappable })
        bridgeSet(b, "getSessionResampler", { null as com.voxmachinaaudio.player.audio.source.HotSwappableResamplerSource? })
        bridgeSet(b, "getActiveSessionSpec", { null as com.voxmachinaaudio.player.audio.StreamSpec? })
        bridgeSet(b, "getCurrentSpec", { null as com.voxmachinaaudio.player.audio.StreamSpec? })
        bridgeSet(b, "getActiveFidelityPolicy", { FidelityPolicy.SOURCE_MATCHING })
        bridgeSet(b, "getActiveTransportRegime", { null as com.voxmachinaaudio.player.engine.regime.TransportRegime? })
        bridgeSet(b, "getCurrentRegimeSelection", { null as com.voxmachinaaudio.player.engine.regime.RegimeSelection? })
        bridgeSet(b, "setCurrentRegimeSelection", { _: com.voxmachinaaudio.player.engine.regime.RegimeSelection? -> })
        bridgeSet(b, "getActiveSessionPipeline", { null as BufferedSourcePipeline.Pipeline? })
        bridgeSet(b, "setActiveSessionPipeline", { _: BufferedSourcePipeline.Pipeline? -> })
        bridgeSet(b, "getActiveDsdPipeline", { null })
        bridgeSet(b, "getActiveDsdPcmPipeline", { null as BufferedDsdPcmPipeline.Pipeline? })
        bridgeSet(b, "setActiveDsdPcmPipeline", { _: BufferedDsdPcmPipeline.Pipeline? -> })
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
        // Gliding Level G3: the shell skips constructor defaults; the T14 enqueue reads the sink facts the engine would hand it (neutral: not on the wire, no DAC-volume snapshot).
        bridgeSet(b, "getPassageNormalizationOnWire", { false })
        bridgeSet(b, "getPassageHeardHardwareSnapshot", { null as com.voxmachinaaudio.player.engine.gain.DisplayedNormalization? })
        return Rig(b, session, swappable, coordinator, scope, reqA, reqB, outgoing)
    }

    /** A raw-stream payload: the decoder (upstream) states no total; [decoded] is what it plays. */
    private fun rawStreamPayload(decoded: PcmFloatSource): SessionPayload.FloatPayload = SessionPayload.FloatPayload(
        BufferedSourcePipeline.Pipeline(
            source = decoded, producerThread = Thread { }, format = SourceFormat(48_000, 2, 24),
            readyLatch = CountDownLatch(1), stopFlag = AtomicBoolean(false), upstream = rawStreamDecoder(),
            buffer = PcmFloatBuffer(2, 1024),
        ),
    )

    /** The gapless swap: stage B with [carried] as its prewarm target, read A out, commit by reading; returns B's frames read. */
    private fun gaplessSwap(r: Rig, carried: Long, bFrames: Int): Int {
        val m = QueueEventBridge::class.java.getDeclaredMethod("executeQueueSwapSource", QueueCommand.SwapSource::class.java)
            .also { it.isAccessible = true }
        val command = QueueCommand.SwapSource(
            fromTrack = r.reqA, request = r.reqB, payload = rawStreamPayload(Decoded(bFrames)),
            generation = r.coordinator.currentGeneration.get(), targetFrames = carried,
        )
        try { m.invoke(r.bridge, command) } catch (e: java.lang.reflect.InvocationTargetException) { throw e.targetException }
        assertTrue("the swap is staged", r.swappable.hasPendingSwap)
        val sink = FloatArray(64 * 2)
        var guard = 0
        while (!r.outgoing.isExhausted && guard++ < 100) r.swappable.readInterleaved(sink, 4)
        var read = 0
        guard = 0
        while (guard++ < 100) {
            val n = r.swappable.readInterleaved(sink, 4)
            if (n <= 0) break
            read += n
        }
        assertFalse("the swap committed", r.swappable.hasPendingSwap)
        return read
    }

    /**
     * TA1 (what tested): the real float drain-swap arm with a raw-stream next track (decoder total 0) whose prewarm
     *   carried 4,800 frames (its stored length): after the commit the session's target is 4,800, the carried length;
     *   with no stored length (carried 0) the target is 0 (the sacred unknown) and the swap still commits and the read
     *   delivers all 8 decoded frames to exhaustion.
     * TA2 (user-observable): a raw TrueHD/MLP track reached gaplessly shows its stored length and its seek bar works;
     *   one whose count failed still plays to its last sample.
     * TA3 (semantics): cure order A1 (`QueueEventBridge.kt` swap arm: `totalFrames.takeIf { it > 0 } ?: command.targetFrames`).
     */
    @Test
    fun `the gapless swap carries the stored length and plays to exhaustion without one`() {
        val stored = rig()
        try {
            assertEquals(8, gaplessSwap(stored, carried = 4_800L, bFrames = 8))
            assertEquals("the session target is the stored length", 4_800L, stored.targetFrames)
        } finally { stored.scope.cancel() }
        val none = rig()
        try {
            assertEquals("plays to exhaustion", 8, gaplessSwap(none, carried = 0L, bFrames = 8))
            assertEquals("no length: the sacred unknown", 0L, none.targetFrames)
        } finally { none.scope.cancel() }
    }

    /** The immediate cut: the real commitPipelinePayload up to the T14 request it hands the pacing thread. */
    private fun cutRequest(r: Rig, carried: Long): T14Request = runBlocking {
        withTimeout(10_000) {
            val fn = QueueEventBridge::class.declaredMemberFunctions.single { it.name == "commitPipelinePayload" }
                .also { it.isAccessible = true }
            val result = PrewarmController.PipelineBuildResult(payload = rawStreamPayload(Decoded(8)), regime = null, targetFrames = carried)
            val command = QueueCommand.ImmediateCutSwap(fromTrack = r.reqA, toTrack = r.reqB, generation = r.coordinator.currentGeneration.get())
            val commit = async(kotlinx.coroutines.Dispatchers.Default) {
                fn.callSuspend(r.bridge, result, command, r.coordinator.currentGeneration.get())
            }
            val slot = PacedStreamingSession::class.java.getDeclaredField("_t14Request").also { it.isAccessible = true }
                .get(r.session) as AtomicReference<*>
            var request: T14Request? = null
            while (request == null) {
                request = slot.get() as T14Request?
                if (request == null) delay(5)
            }
            request.ack.complete(T14Result.Superseded)
            commit.await()
            request
        }
    }

    /**
     * TA1 (what tested): the real immediate-cut commit (`commitPipelinePayload`) with a raw-stream payload whose build
     *   carried 4,800 frames: the T14 request it hands the pacing thread names 4,800 as the new track's target; with no
     *   stored length (carried 0) it names 0 and the cut is still enqueued (the session starts the track).
     * TA2 (user-observable): tapping a raw TrueHD/MLP track mid-queue shows its stored length; one whose count failed
     *   still starts and plays.
     * TA3 (semantics): cure order A1 (`QueueEventBridge.kt` commit arm: `totalFrames.takeIf { it > 0 } ?: buildResult.targetFrames`).
     *   Declared (Gliding Level G3): the cut is called with the seed and level callbacks null and the shell given neutral sink facts (not on the wire, no DAC-volume snapshot): the plain cut this test always pinned.
     */
    @Test
    fun `the immediate cut carries the stored length and starts without one`() {
        val stored = rig()
        try {
            assertEquals(4_800L, cutRequest(stored, 4_800L).newTargetFrames)
        } finally { stored.scope.cancel() }
        val none = rig()
        try {
            assertEquals(0L, cutRequest(none, 0L).newTargetFrames)
        } finally { none.scope.cancel() }
    }

    /**
     * TA1 (what tested): the real PCM-to-DSD prewarm builder over an orchestrator holding a raw-stream pipeline (decoder
     *   total 0) and the stored 4,800 source frames: the build result carries 8,820 packed DSD64 frames (4,800 × 88,200 /
     *   48,000), the stored length at the packed rate; with no stored length it carries 0.
     * TA2 (user-observable): a raw TrueHD/MLP track on the PCM-to-DSD creed shows its stored length and starts.
     * TA3 (semantics): cure order A1 (`ModulatedPayloadFactory.totalSourceFrames`: a decoder that states no total yields
     *   to its fallback); the adoption of that build (0 included) is [com.voxmachinaaudio.player.engine.session.WitnessedFamilyModulatedAdoptionTest].
     */
    @Test
    fun `the PCM-to-DSD prewarm carries the stored length at the packed rate`() {
        fun packed(storedSourceFrames: Long): Long {
            val pipeline = BufferedSourcePipeline.Pipeline(
                source = Decoded(8), producerThread = Thread { }, format = SourceFormat(48_000, 2, 24),
                readyLatch = CountDownLatch(1), stopFlag = AtomicBoolean(false), upstream = rawStreamDecoder(),
                buffer = PcmFloatBuffer(2, 1024),
            )
            val meta = ModulatedBuilderHarness.meta().copy(sampleRateHz = 48_000)
            val orch = ModulatedBuilderHarness.orchestratorHolding(pipeline, meta, storedSourceFrames)
            val result = ModulatedBuilderHarness.runBuilder(ModulatedBuilderHarness.bridge(), orch, meta)
            result.payload.release()
            return result.targetFrames
        }
        assertEquals(8_820L, packed(4_800L))
        assertEquals(0L, packed(0L))
    }

    // ── The decode-failure notice at the float and integer drain-swap commits (Testificator cure, G2 I5) ──────────
    //
    // Until this cure these two commits were proven only by a regex over QueueEventBridge's text
    // (WitnessedFamilyDecoderWordTest); the modulated commit alone was driven (ModulatedDrainSwapArmTest).

    /** Track A's decoder as the pipeline holds it: its end reason is the one fact the notice reads. */
    private class EndedFloatDecoder(override val endedAtShapeChange: Boolean) :
        PcmFloatSource by Decoded(0), com.voxmachinaaudio.player.common.DecodeEndWitness

    /** [frames] stereo 16-bit frames of a fixed byte pattern. */
    private class Bytes(private val frames: Int) : com.voxmachinaaudio.player.audio.source.PcmByteSource {
        override val sampleRateHz = 48_000
        override val channelCount = 2
        override val bitDepth = 16
        override val bytesPerSample = 2
        private var position = 0
        override val isExhausted: Boolean get() = position >= frames
        override fun readBytes(target: ByteArray, requestedFrames: Int): Int {
            val n = minOf(requestedFrames, frames - position)
            for (i in 0 until n * bytesPerFrame) target[i] = (position * bytesPerFrame + i).toByte()
            position += n
            return n
        }
        override fun close() {}
    }

    private class EndedByteDecoder(override val endedAtShapeChange: Boolean) :
        com.voxmachinaaudio.player.audio.source.PcmByteSource by Bytes(0), com.voxmachinaaudio.player.common.DecodeEndWitness

    private fun bytePipeline(source: com.voxmachinaaudio.player.audio.source.PcmByteSource,
                             upstream: com.voxmachinaaudio.player.audio.source.PcmByteSource) =
        com.voxmachinaaudio.player.audio.source.BufferedByteSourcePipeline.Pipeline(
            source = source, producerThread = Thread { }, format = SourceFormat(48_000, 2, 16),
            readyLatch = CountDownLatch(1), stopFlag = AtomicBoolean(false), upstream = upstream,
            buffer = com.voxmachinaaudio.player.audio.source.PcmByteBuffer(4, 64), bytesPerFrame = 4,
        )

    /** The real SessionLifecycleManager rule behind the bridge's notice hook; returns the counter of raised notices. */
    private fun wireNotice(r: Rig): AtomicInteger {
        val notices = AtomicInteger(0)
        val slm = com.voxmachinaaudio.player.engine.session.SessionLifecycleManagerFixture.build(
            onDecodeEndedAtShapeChange = { notices.incrementAndGet() },
        )
        bridgeSet(r.bridge, "noticeDecodeEndOf", slm::noticeDecodeEndOf)
        return notices
    }

    /**
     * TA1 (what tested): the real float drain-swap arm (`executeQueueSwapSource`), track A's installed pipeline holding a
     *   decoder whose end reason is [endedA], its notice hook wired to the real `SessionLifecycleManager.noticeDecodeEndOf`;
     *   B is staged and committed by reading through the real [SwappablePcmSource]. Returns the notices raised, asserting
     *   B's 8 frames were delivered (the hand-off went on).
     */
    private fun floatCommitNotices(endedA: Boolean): Int {
        val r = rig()
        try {
            val pipelineA = BufferedSourcePipeline.Pipeline(
                source = r.outgoing, producerThread = Thread { }, format = SourceFormat(48_000, 2, 24),
                readyLatch = CountDownLatch(1), stopFlag = AtomicBoolean(false), upstream = EndedFloatDecoder(endedA),
                buffer = PcmFloatBuffer(2, 64),
            )
            // One installed pointer, as SessionLifecycleManager holds it: the commit's set changes what the get returns, so a
            // notice read after the install would read B.
            val installed = AtomicReference<BufferedSourcePipeline.Pipeline?>(pipelineA)
            bridgeSet(r.bridge, "getActiveSessionPipeline", { installed.get() })
            bridgeSet(r.bridge, "setActiveSessionPipeline", { p: BufferedSourcePipeline.Pipeline? -> installed.set(p) })
            val notices = wireNotice(r)
            assertEquals("B follows gaplessly", 8, gaplessSwap(r, carried = 0L, bFrames = 8))
            return notices.get()
        } finally { r.scope.cancel() }
    }

    /**
     * TA1 (what tested): the float drain-swap commit raises exactly one notice when the outgoing track's decoder ended at a
     *   change of shape, and none when it ended naturally; the next track's frames are delivered either way.
     * TA2 (user-observable): a queued file that ends early at a change of layout, rate, format or depth (an AC-3 TV capture
     *   switching 5.1 and 2.0) shows "File could not be decoded [E03]" once on the gapless float lane, and the next track
     *   still follows without a gap.
     * TA3 (semantics): lock I5 ("its track ends there with a terminal decode failure on every lane"), §3.3.3 ("on a
     *   gapless hand-off the reason is read before the old source closes"); ruling "Notice, then move on". Mutation
     *   caught that the source pin did not: the notice handed B's pipeline, or the call moved after
     *   `setActiveSessionPipeline(pendingPipeline)` (reads the incoming track).
     */
    @Test
    fun `the float drain-swap commit raises the notice once for an outgoing track ended at a change of shape`() {
        assertEquals("one notice", 1, floatCommitNotices(endedA = true))
        assertEquals("no notice for a natural end", 0, floatCommitNotices(endedA = false))
    }

    private fun integerCommitNotices(endedA: Boolean): Int {
        val r = rig()
        try {
            val outgoing = Bytes(20)
            val swappable = com.voxmachinaaudio.player.audio.source.SwappableByteSource(outgoing)
            val pipelineA = bytePipeline(outgoing, EndedByteDecoder(endedA))
            sessionSet(r.session, "pipelineDomain", PipelineDomain.INTEGER_PASSTHROUGH)
            bridgeSet(r.bridge, "getActiveSwappableSource", { null as SwappablePcmSource? })
            bridgeSet(r.bridge, "getActiveSwappableByteSource", { swappable })
            val installed = AtomicReference<com.voxmachinaaudio.player.audio.source.BufferedByteSourcePipeline.Pipeline?>(pipelineA)
            bridgeSet(r.bridge, "getActiveByteSessionPipeline", { installed.get() })
            bridgeSet(r.bridge, "setActiveByteSessionPipeline",
                { p: com.voxmachinaaudio.player.audio.source.BufferedByteSourcePipeline.Pipeline? -> installed.set(p) })
            bridgeSet(r.bridge, "rebindIntegerSeek",
                { _: PacedStreamingSession, _: com.voxmachinaaudio.player.audio.source.BufferedByteSourcePipeline.Pipeline -> })
            val notices = wireNotice(r)
            val m = QueueEventBridge::class.java.getDeclaredMethod("executeQueueSwapSource", QueueCommand.SwapSource::class.java)
                .also { it.isAccessible = true }
            val command = QueueCommand.SwapSource(
                fromTrack = r.reqA, request = r.reqB,
                payload = SessionPayload.IntegerPayload(bytePipeline(Bytes(8), Bytes(0))),
                generation = r.coordinator.currentGeneration.get(), targetFrames = 0L,
            )
            try { m.invoke(r.bridge, command) } catch (e: java.lang.reflect.InvocationTargetException) { throw e.targetException }
            assertTrue("the swap is staged", swappable.hasPendingSwap)
            val sink = ByteArray(64 * 4)
            var guard = 0
            while (!outgoing.isExhausted && guard++ < 100) swappable.readBytes(sink, 4)
            var read = 0
            guard = 0
            while (guard++ < 100) {
                val n = swappable.readBytes(sink, 4)
                if (n <= 0) break
                read += n
            }
            assertFalse("the swap committed", swappable.hasPendingSwap)
            assertEquals("B follows gaplessly", 8, read)
            return notices.get()
        } finally { r.scope.cancel() }
    }

    /**
     * TA1 (what tested): as the float test, on the real integer drain-swap arm: track A's installed byte pipeline holds a
     *   decoder whose end reason is [endedA]; B (an integer payload) is staged and committed by reading through the real
     *   [com.voxmachinaaudio.player.audio.source.SwappableByteSource]; asserts one notice for A ended at a change of
     *   shape, none for a natural end, and B's 8 frames delivered either way.
     * TA2 (user-observable): the same on the bit-perfect integer lane: "File could not be decoded [E03]" once, the next
     *   track follows gaplessly.
     * TA3 (semantics): lock I5 on the integer gapless hand-off; §3.3.3; ruling "Notice, then move on".
     */
    @Test
    fun `the integer drain-swap commit raises the notice once for an outgoing track ended at a change of shape`() {
        assertEquals("one notice", 1, integerCommitNotices(endedA = true))
        assertEquals("no notice for a natural end", 0, integerCommitNotices(endedA = false))
    }
}
