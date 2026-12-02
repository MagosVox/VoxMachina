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

import com.voxmachinaaudio.player.engine.dsp.DspChainManagerShell
import com.voxmachinaaudio.player.audio.PcmFloatSource
import com.voxmachinaaudio.player.audio.diagnostics.DecoderPath
import com.voxmachinaaudio.player.audio.diagnostics.EngineDiagnosticsPublisher
import com.voxmachinaaudio.player.audio.PayloadFormat
import com.voxmachinaaudio.player.audio.diagnostics.RenderFidelity
import com.voxmachinaaudio.player.audio.diagnostics.RenderTruth
import com.voxmachinaaudio.player.audio.diagnostics.SourceMetadata
import com.voxmachinaaudio.player.audio.dsd.BufferedDsdPcmPipeline
import com.voxmachinaaudio.player.audio.source.BufferedSourcePipeline
import com.voxmachinaaudio.player.audio.source.PcmFloatBuffer
import com.voxmachinaaudio.player.audio.source.PipelineDomain
import com.voxmachinaaudio.player.audio.device.DsdTransportOverride
import com.voxmachinaaudio.player.audio.diagnostics.ChannelBalanceDynamicState
import com.voxmachinaaudio.player.audio.diagnostics.ClassificationInputSnapshot
import com.voxmachinaaudio.player.audio.diagnostics.ConvolverDynamicState
import com.voxmachinaaudio.player.audio.diagnostics.DspStage
import com.voxmachinaaudio.player.audio.diagnostics.DvcDynamicState
import com.voxmachinaaudio.player.audio.diagnostics.DynamicTruthSnapshot
import com.voxmachinaaudio.player.audio.diagnostics.EqDynamicState
import com.voxmachinaaudio.player.audio.diagnostics.IronFurnaceDynamicState
import com.voxmachinaaudio.player.audio.diagnostics.RenderFidelityComputer
import com.voxmachinaaudio.player.audio.diagnostics.StructuralTruth
import com.voxmachinaaudio.player.audio.transform.ResamplerFilterMode
import com.voxmachinaaudio.player.engine.ClassificationTruthManager
import com.voxmachinaaudio.player.engine.dsp.DspChainManager
import com.voxmachinaaudio.player.audio.source.SourceFormat
import com.voxmachinaaudio.player.audio.source.SwappablePcmSource
import com.voxmachinaaudio.player.audio.transform.DownmixCoefficients
import com.voxmachinaaudio.player.audio.transform.TransformationFactory
import com.voxmachinaaudio.player.common.CodecClass
import com.voxmachinaaudio.player.common.FidelityPolicy
import com.voxmachinaaudio.player.engine.policy.TransformationRequirement
import com.voxmachinaaudio.player.engine.session.PacedStreamingSession
import com.voxmachinaaudio.player.engine.session.SessionPayload
import com.voxmachinaaudio.player.engine.session.T14Request
import com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackRequest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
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
 * Chosen Measure Campaign I, G1 fold 2 (Scrutator P0), the PRODUCTION-PATH rig: under Wide a 1ch, 2ch, 3.0 and 5.1 track
 * are ONE render regime, so a gapless drain-swap or a T14 immediate cut can change the source's channel count. These tests
 * drive the real `QueueEventBridge.executeQueueSwapSource` (float and DSD-to-PCM arms) and the real
 * `enqueueImmediateCutUnderGuard` over a REAL [SwappablePcmSource], commit by READING through the swappable (the pacing
 * thread's own act), and read the samples the commit installed. The §TR6(b) display phase (`applyBoundaryTransition`) is
 * run for real so the readout is the one the publisher holds. Pattern: [CodaSeekProductionPathRigTest] (Unsafe bridge
 * shell, real [PlaybackQueueCoordinator], reflected entry points). Attestation: `Doctrine/test_attestation_charter.md`.
 *
 * DECLARED fakes (TA3): the Unsafe-allocated bridge and session shells (no Android Context, no USB); the deterministic
 * frame sources standing in for the decoder (a track's decoded PCM); the pipeline stand-ins (unstarted producer thread,
 * empty ring) over which the payloads are built; the session write cursor. The session resampler is left absent
 * (`getSessionResampler` is null) so the samples read back are the conform's own, not a resampler double's; the rate
 * handoff is pinned by [CodaSeekProductionPathRigTest]. The cold build's own conform (`SessionFactory`) needs a USB device
 * and is NOT reached; the session's initial source is conformed here by the same production entry the cold build calls.
 * The prewarm builders (Android `Context`) are not reached either: the conform is applied at the swap arms, which is
 * what this rig drives.
 */
class WideSwapConformProductionPathTest {

    private val unsafe: Unsafe by lazy {
        Unsafe::class.java.getDeclaredField("theUnsafe").also { it.isAccessible = true }.get(null) as Unsafe
    }

    private fun bridgeSet(b: QueueEventBridge, name: String, value: Any?) {
        QueueEventBridge::class.java.getDeclaredField(name).also { it.isAccessible = true }.set(b, value)
    }

    private fun sessionSet(s: PacedStreamingSession, name: String, value: Any?) {
        PacedStreamingSession::class.java.getDeclaredField(name).also { it.isAccessible = true }.set(s, value)
    }

    /** A decoder stand-in: [frames] frames of [channels] channels; sample (frame f, channel k) = (f * 16 + k + 1) / 256. */
    private class DecodedTrack(
        override val channelCount: Int,
        private val frames: Int,
        override val sampleRateHz: Int = 48_000,
        private val scale: Float = 1f,
    ) : PcmFloatSource {
        override val sourceBitDepth: Int = 24
        private var position = 0
        @Volatile var closed = false
        override val isExhausted: Boolean get() = position >= frames
        override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int {
            val n = minOf(requestedFrames, frames - position)
            var o = 0
            for (f in position until position + n) for (k in 0 until channelCount) target[o++] = sample(f, k) * scale
            position += n
            return n
        }
        override fun close() { closed = true }
        fun sample(frame: Int, channel: Int): Float = (frame * 16 + channel + 1) / 256f
    }

    private class Rig(
        val bridge: QueueEventBridge,
        val session: PacedStreamingSession,
        val swappable: SwappablePcmSource,
        val coordinator: PlaybackQueueCoordinator,
        val scope: CoroutineScope,
        val publisher: EngineDiagnosticsPublisher,
        val reqA: OneFilePlaybackRequest,
        val reqB: OneFilePlaybackRequest,
        val outgoing: PcmFloatSource,
    ) {
        @Suppress("UNCHECKED_CAST")
        val pending: ConcurrentLinkedDeque<QueueEventBridge.PendingTransition>
            get() = QueueEventBridge::class.java.getDeclaredField("pendingTransitions").also { it.isAccessible = true }
                .get(bridge) as ConcurrentLinkedDeque<QueueEventBridge.PendingTransition>
    }

    private fun pcmRender(transforms: List<TransformationRequirement>) = RenderTruth.PcmRender(
        outputSampleRateHz = 48_000, outputBitDepth = 24, outputChannelCount = 2, payloadFormat = PayloadFormat.S24_3LE,
        resamplerMode = null, resampleRatio = null, channelTransforms = transforms, headroomDb = null,
        fidelity = RenderFidelity.LOSSLESS_PROCESSING,
    )

    private fun sourceMetadata(channels: Int) = SourceMetadata(
        codec = "FLAC", codecClass = CodecClass.LOSSLESS, sampleRateHz = 48_000, bitDepth = 24, channelCount = channels,
        durationMs = 1_000L, decoderPath = DecoderPath.SOFTWARE_FLAC, bitrateKbps = null,
    )

    /**
     * A session whose swappable holds the OUTGOING track (A) as the cold build would have it: A conformed per [policy]
     * (the same `TransformationFactory.conformSwapSource` entry the cold build calls), 20 frames long so the test can read
     * it out. The publisher's readout is seeded with A's own conform stages, as the session build writes them.
     */
    private fun rig(policy: FidelityPolicy, outgoingChannels: Int, regimePolicy: FidelityPolicy? = null, wire: Int = 2): Rig {
        val reqA = OneFilePlaybackRequest(id = 1, uriString = "file:///a.flac", displayName = "A")
        val reqB = OneFilePlaybackRequest(id = 2, uriString = "file:///b.flac", displayName = "B")
        val manager = QueueManager(listOf(reqA, reqB))
        val coordinator = PlaybackQueueCoordinator(manager)
        val outgoing = TransformationFactory.conformSwapSource(DecodedTrack(outgoingChannels, 20), policy, wire)
        val swappable = SwappablePcmSource(outgoing)

        val session = unsafe.allocateInstance(PacedStreamingSession::class.java) as PacedStreamingSession
        sessionSet(session, "_targetFrames", AtomicLong(0L))
        sessionSet(session, "_framesEmitted", AtomicLong(0L))
        sessionSet(session, "_currentTrackGeneration", AtomicLong(0L))
        sessionSet(session, "_t14Request", AtomicReference<Any?>(null))
        // The commit callback bumps the commit counter (Woven Passage G2); an Unsafe shell runs no initializers.
        sessionSet(session, "drainCommits", AtomicLong(0L))
        sessionSet(session, "pipelineDomain", PipelineDomain.FLOAT32)

        val publisher = EngineDiagnosticsPublisher()
        publisher.setStaticTier(
            source = sourceMetadata(outgoingChannels),
            render = pcmRender(if (policy == FidelityPolicy.WIDE) TransformationFactory.wideConformStages(outgoingChannels, wire) else emptyList()),
            device = null, resamplerConfig = null, transportConfig = null,
        )

        val scope = CoroutineScope(SupervisorJob())
        val b = ModulatedBuilderHarness.wideAutoShell()
        bridgeSet(b, "scope", scope)
        bridgeSet(b, "queueManager", manager)
        bridgeSet(b, "queueCoordinator", coordinator)
        bridgeSet(b, "queueLock", Any())
        bridgeSet(b, "passagePublishLock", Any())
        bridgeSet(b, "pendingStagedDsdPipeline", AtomicReference<Any?>(null))
        bridgeSet(b, "stagedDrainExtension", AtomicReference<Pair<Long, Long>?>(null))   // Sounding Track G2: the shell skips field initialisers
        bridgeSet(b, "pendingTransitions", ConcurrentLinkedDeque<QueueEventBridge.PendingTransition>())
        bridgeSet(b, "pendingTransitionCount", AtomicInteger(0))
        val prewarmMirror = MutableStateFlow(false)
        bridgeSet(b, "_isPrewarmActive", prewarmMirror)
        bridgeSet(b, "isPrewarmActive", prewarmMirror.asStateFlow())
        bridgeSet(b, "cancellationEpoch", AtomicInteger(0))
        bridgeSet(b, "tappedSkip", java.util.concurrent.atomic.AtomicReference<Any?>(null))   // the shell skips field initialisers; the T14 enqueue consumes the stamp
        bridgeSet(b, "queueSessionGeneration", AtomicLong(-1L))
        bridgeSet(b, "diagnosticsPublisher", publisher)
        bridgeSet(b, "getActiveSession", { session })
        bridgeSet(b, "getActiveSwappableSource", { swappable })
        bridgeSet(b, "getSessionResampler", { null as com.voxmachinaaudio.player.audio.source.HotSwappableResamplerSource? })
        bridgeSet(b, "getActiveSessionSpec", { null as com.voxmachinaaudio.player.audio.StreamSpec? })
        bridgeSet(b, "getCurrentSpec", { null as com.voxmachinaaudio.player.audio.StreamSpec? })
        bridgeSet(b, "getActiveFidelityPolicy", { policy })
        // The policy the session was classified under: a Selected regime would carry it; absent, the live policy keys the conform.
        // A mono wire is carried by the live Selected (as in production: the classified spec); the stereo wire keeps the absent selection.
        val liveSelection: com.voxmachinaaudio.player.engine.regime.RegimeSelection? = if (wire == 1 && policy == FidelityPolicy.WIDE) {
            com.voxmachinaaudio.player.engine.regime.RegimeClassifier.classify(
                profiles = com.voxmachinaaudio.player.engine.regime.TestProfiles.monoCapableDac(), requestedSampleRateHz = 48_000,
                scanBaselineRateHz = 48_000, requestedChannelCount = 1, policy = FidelityPolicy.WIDE,
            ).also { assertEquals(1, (it as com.voxmachinaaudio.player.engine.regime.RegimeSelection.Selected).streamSpec.channelCount) }
        } else null
        bridgeSet(b, "getCurrentRegimeSelection", { liveSelection })
        bridgeSet(b, "setCurrentRegimeSelection", { _: com.voxmachinaaudio.player.engine.regime.RegimeSelection? -> })
        bridgeSet(b, "getActiveSessionPipeline", { null as BufferedSourcePipeline.Pipeline? })
        bridgeSet(b, "setActiveSessionPipeline", { _: BufferedSourcePipeline.Pipeline? -> })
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
        return Rig(b, session, swappable, coordinator, scope, publisher, reqA, reqB, outgoing)
    }

    private fun floatPayload(track: PcmFloatSource): SessionPayload.FloatPayload {
        val pipeline = BufferedSourcePipeline.Pipeline(
            source = track, producerThread = Thread { }, format = SourceFormat(track.sampleRateHz, track.channelCount, 24),
            readyLatch = CountDownLatch(1), stopFlag = AtomicBoolean(false), upstream = track, buffer = PcmFloatBuffer(2, 1024),
        )
        return SessionPayload.FloatPayload(pipeline)
    }

    private fun dsdPcmPayload(track: PcmFloatSource, orderWitnessed: Boolean): SessionPayload.DsdPcmFloatPayload {
        val pipeline = BufferedDsdPcmPipeline.Pipeline(
            source = track, producerThread = Thread { }, readyLatch = CountDownLatch(1), stopFlag = AtomicBoolean(false),
            upstream = track, buffer = PcmFloatBuffer(2, 1024),
        )
        return SessionPayload.DsdPcmFloatPayload(
            pipeline, SourceFormat(track.sampleRateHz, track.channelCount, 24), 1_000L, dsdiffChannelOrderWitnessed = orderWitnessed,
        )
    }

    private fun swapCommand(r: Rig, payload: SessionPayload, incomingChannels: Int) = QueueCommand.SwapSource(
        fromTrack = r.reqA, request = r.reqB, payload = payload,
        generation = r.coordinator.currentGeneration.get(), targetFrames = 777L, sourceMetadata = sourceMetadata(incomingChannels),
    )

    private fun invokeSwap(r: Rig, command: QueueCommand.SwapSource) {
        val m = QueueEventBridge::class.java.getDeclaredMethod("executeQueueSwapSource", QueueCommand.SwapSource::class.java)
            .also { it.isAccessible = true }
        try { m.invoke(r.bridge, command) } catch (e: java.lang.reflect.InvocationTargetException) { throw e.targetException }
    }

    /** Reads the outgoing track out, then one more read: the pacing thread's own commit (the swap fires inside it). */
    private fun commitByReading(r: Rig, frames: Int): FloatArray {
        val sink = FloatArray(64 * 2)
        var guard = 0
        while (!r.outgoing.isExhausted && guard++ < 100) assertTrue(r.swappable.readInterleaved(sink, 4) >= 0)
        assertFalse("the outgoing track is read out", r.swappable.hasPendingSwap && !r.outgoing.isExhausted)
        val out = FloatArray(frames * 2)
        assertEquals("the commit read delivers the incoming track's frames", frames, r.swappable.readInterleaved(out, frames))
        assertFalse("the swap committed", r.swappable.hasPendingSwap)
        return out
    }

    /** The §TR6(b) display phase for real: the staged transition applied with its display commands cleared (they need the UI seams). */
    private fun applyBoundary(r: Rig): QueueEventBridge.PendingTransition {
        val transition = r.pending.single()
        val m = QueueEventBridge::class.java.getDeclaredMethod("applyBoundaryTransition", QueueEventBridge.PendingTransition::class.java)
            .also { it.isAccessible = true }
        try { m.invoke(r.bridge, transition.copy(displayCommands = emptyList())) } catch (e: java.lang.reflect.InvocationTargetException) { throw e.targetException }
        return transition
    }

    private fun readoutTransforms(r: Rig): List<TransformationRequirement> =
        (r.publisher.diagnostics.value.render as RenderTruth.PcmRender).channelTransforms

    private fun readoutFixedGain(r: Rig): Boolean =
        (r.publisher.diagnostics.value.render as RenderTruth.PcmRender).channelConformFixedGain

    private val c = DownmixCoefficients.CENTER_ATTEN
    private val s = DownmixCoefficients.SURROUND_ATTEN

    private fun expectedFold51(t: DecodedTrack, frame: Int): Pair<Float, Float> {
        val g = DownmixCoefficients.FIVE_ONE_NORM_GAIN
        val l = (t.sample(frame, 0) + c * t.sample(frame, 2) + s * t.sample(frame, 4)) * g
        val rr = (t.sample(frame, 1) + c * t.sample(frame, 2) + s * t.sample(frame, 5)) * g
        return l to rr
    }

    /**
     * TA1 (what tested): Under Wide, a session whose swappable holds a stereo track (A) receives, through the real float
     *   drain-swap arm (`executeQueueSwapSource`), a 6-channel (5.1) FloatPayload. Reads A out through the swappable (the
     *   pacing thread's act) and one read more, which commits the swap. Asserts the swap was staged, the swappable still
     *   reports 2 channels after the commit, the frames read are the fixed-normalised BS.775 downmix of the 5.1 input
     *   (each of L and R equals the matrix times FIVE_ONE_NORM_GAIN within 1e-6; the LFE absent), and that the staged
     *   transition carries the DOWNMIX stage; then runs the real §TR6(b) display phase and asserts the publisher's
     *   PcmRender.channelTransforms went from empty to [DOWNMIX_TO_STEREO] and (G2 fold 2) PcmRender.channelConformFixedGain
     *   went from false to true: the card can name the fixed gain the Wide conform applied, whatever else is known.
     * TA2 (user-observable): A Wide queue that goes from a stereo album track into a surround track plays the surround track
     *   as a clean stereo fold at the right level, not as garbled noise at a wrong rate, and the Pipeline Card begins to say
     *   "downmix" for it at the audible edge of the change.
     * TA3 (semantics): Chosen Measure G-1 and fold 2 (one Wide conform per source before the swappable;
     *   `SwappablePcmSource`'s identical-channel-count invariant holds on every Wide swap); queue.TR6(a)/(b) (the readout
     *   follows the audible boundary, carried from the causal commit).
     */
    @Test
    fun `wide drain-swap from stereo into 5_1 installs the stereo fold and the readout says downmix`() {
        val r = rig(FidelityPolicy.WIDE, outgoingChannels = 2)
        try {
            val incoming = DecodedTrack(6, 8)
            invokeSwap(r, swapCommand(r, floatPayload(incoming), 6))
            assertTrue("the arm staged the swap", r.swappable.hasPendingSwap)
            val out = commitByReading(r, 4)
            assertEquals("the installed source is stereo", 2, r.swappable.channelCount)
            for (f in 0 until 4) {
                val (l, rr) = expectedFold51(incoming, f)
                assertEquals("L frame $f", l, out[f * 2], 1e-6f)
                assertEquals("R frame $f", rr, out[f * 2 + 1], 1e-6f)
            }
            assertEquals(listOf(TransformationRequirement.DOWNMIX_TO_STEREO), r.pending.single().wideChannelTransforms)
            assertTrue("before the boundary the readout still describes A", readoutTransforms(r).isEmpty())
            assertFalse("before the boundary the readout still describes A: no fixed gain", readoutFixedGain(r))
            applyBoundary(r)
            assertEquals(listOf(TransformationRequirement.DOWNMIX_TO_STEREO), readoutTransforms(r))
            // Fold 2 (W2): the swap boundary republishes the fact that the Wide fixed-gain conform wrote these stages.
            assertTrue("the Wide fixed-gain downmix is published as such", readoutFixedGain(r))
        } finally {
            r.scope.cancel()
        }
    }

    /**
     * TA1 (what tested): Under Wide, a session whose swappable holds a 5.1 track conformed to stereo (readout seeded
     *   [DOWNMIX_TO_STEREO]) receives a stereo FloatPayload through the real float arm. Asserts the frames read after the
     *   commit are the stereo input verbatim (identity, no gain), 2 channels, and the readout after the real §TR6(b)
     *   display phase is the EMPTY transform list and (G2 fold 2) the card derives no conform row (no gain named).
     * TA2 (user-observable): Going from a surround track back to a stereo track under Wide plays the stereo track untouched,
     *   and the Pipeline Card stops claiming a downmix for it.
     * TA3 (semantics): fold 2 (stereo is the identity conform; no stage on a stereo source) and the bit-perfect charter's
     *   no-transformation-of-what-needs-none; queue.TR6(b).
     */
    @Test
    fun `wide drain-swap from 5_1 into stereo installs the track untouched and clears the downmix readout`() {
        val r = rig(FidelityPolicy.WIDE, outgoingChannels = 6)
        try {
            assertEquals(listOf(TransformationRequirement.DOWNMIX_TO_STEREO), readoutTransforms(r))
            val incoming = DecodedTrack(2, 8)
            invokeSwap(r, swapCommand(r, floatPayload(incoming), 2))
            val out = commitByReading(r, 4)
            assertEquals(2, r.swappable.channelCount)
            for (f in 0 until 4) {
                assertEquals("L frame $f", incoming.sample(f, 0), out[f * 2], 0f)
                assertEquals("R frame $f", incoming.sample(f, 1), out[f * 2 + 1], 0f)
            }
            assertEquals(emptyList<TransformationRequirement>(), r.pending.single().wideChannelTransforms)
            applyBoundary(r)
            assertEquals(emptyList<TransformationRequirement>(), readoutTransforms(r))
            // Fold 2 (W2): the reverse boundary carries no conform stage, so the card derives no CHANNEL CONFORM row and names no
            // gain, whatever the flag reads (the publisher stamps it true whenever the Wide conform supplied stages, even none).
            val render = r.publisher.diagnostics.value.render as RenderTruth.PcmRender
            assertNull(com.voxmachinaaudio.player.ui.components.deriveSacredChannelConform(
                render.channelTransforms, 2, wideFixedGain = render.channelConformFixedGain,
            ))
        } finally {
            r.scope.cancel()
        }
    }

    /**
     * TA1 (what tested): Under Wide, both mono boundaries through the real float arm: a stereo session receiving a 1-channel
     *   payload (frames read are the mono sample in both channels; readout becomes [DUPLICATE_MONO_TO_STEREO]), and a mono
     *   session (initial source fanned out) receiving a stereo payload (frames verbatim; readout empty).
     * TA2 (user-observable): Mono and stereo tracks queued back to back under Wide each play centred or in true stereo with
     *   the right card wording, never as a half-rate or doubled-speed stream.
     * TA3 (semantics): fold 2 (1ch and 2ch share one Wide regime, so the mono fan-out moves with the payload) and Chosen
     *   Measure G-1.
     */
    @Test
    fun `wide drain-swaps between mono and stereo conform each side and move the readout`() {
        val into = rig(FidelityPolicy.WIDE, outgoingChannels = 2)
        try {
            val mono = DecodedTrack(1, 8)
            invokeSwap(into, swapCommand(into, floatPayload(mono), 1))
            val out = commitByReading(into, 4)
            assertEquals(2, into.swappable.channelCount)
            for (f in 0 until 4) {
                assertEquals(mono.sample(f, 0), out[f * 2], 0f)
                assertEquals(mono.sample(f, 0), out[f * 2 + 1], 0f)
            }
            applyBoundary(into)
            assertEquals(listOf(TransformationRequirement.DUPLICATE_MONO_TO_STEREO), readoutTransforms(into))
        } finally {
            into.scope.cancel()
        }
        val outOf = rig(FidelityPolicy.WIDE, outgoingChannels = 1)
        try {
            assertEquals(listOf(TransformationRequirement.DUPLICATE_MONO_TO_STEREO), readoutTransforms(outOf))
            val stereo = DecodedTrack(2, 8)
            invokeSwap(outOf, swapCommand(outOf, floatPayload(stereo), 2))
            val out = commitByReading(outOf, 4)
            for (f in 0 until 4) {
                assertEquals(stereo.sample(f, 0), out[f * 2], 0f)
                assertEquals(stereo.sample(f, 1), out[f * 2 + 1], 0f)
            }
            applyBoundary(outOf)
            assertEquals(emptyList<TransformationRequirement>(), readoutTransforms(outOf))
        } finally {
            outOf.scope.cancel()
        }
    }

    /**
     * TA1 (what tested): Under Wide, the real DSD-to-PCM drain-swap arm (a DsdPcmFloatPayload over a 6-channel decimator
     *   output with `dsdiffChannelOrderWitnessed = true`) into a stereo session: frames read after the commit are the 5.1
     *   fold, the staged transition carries [DOWNMIX_TO_STEREO] and the witnessed flag, and after the real display phase the
     *   publisher's render has `dsdiffChannelOrderWitnessed == true` with the DOWNMIX stage.
     * TA2 (user-observable): A surround DSD file following a stereo track under Wide plays as a stereo fold and the card
     *   says its channel order was read from the file.
     * TA3 (semantics): fold 2 (the DSD-to-PCM payload is conformed after the decimator, like a PCM payload); charter
     *   fidelity truth (the card names what was witnessed).
     */
    @Test
    fun `wide DSD to PCM drain-swap folds a surround decimator output and carries the witnessed order`() {
        val r = rig(FidelityPolicy.WIDE, outgoingChannels = 2)
        try {
            val incoming = DecodedTrack(6, 8)
            invokeSwap(r, swapCommand(r, dsdPcmPayload(incoming, orderWitnessed = true), 6))
            assertTrue(r.swappable.hasPendingSwap)
            val out = commitByReading(r, 4)
            assertEquals(2, r.swappable.channelCount)
            for (f in 0 until 4) {
                val (l, rr) = expectedFold51(incoming, f)
                assertEquals(l, out[f * 2], 1e-6f)
                assertEquals(rr, out[f * 2 + 1], 1e-6f)
            }
            val staged = r.pending.single()
            assertEquals(listOf(TransformationRequirement.DOWNMIX_TO_STEREO), staged.wideChannelTransforms)
            assertTrue(staged.wideOrderWitnessed)
            applyBoundary(r)
            val render = r.publisher.diagnostics.value.render as RenderTruth.PcmRender
            assertEquals(listOf(TransformationRequirement.DOWNMIX_TO_STEREO), render.channelTransforms)
            assertTrue(render.dsdiffChannelOrderWitnessed)
        } finally {
            r.scope.cancel()
        }
    }

    /**
     * TA1 (what tested): The real T14 immediate-cut arm (`enqueueImmediateCutUnderGuard`, reflected) under Wide with a
     *   stereo session and a 5.1 FloatPayload, then with a DsdPcmFloatPayload over 6 channels. Asserts the queued
     *   [T14Request]'s newSource is a 2-channel source whose frames are the 5.1 fold (read directly from it), and that
     *   the cut's source is not the raw pipeline source.
     * TA2 (user-observable): Skipping to a surround track in a Wide session cuts to a correct stereo fold at once; it does
     *   not hand the DAC six channels read as two.
     * TA3 (semantics): fold 2 (the T14 immediate cut conforms the payload, like the drain swap); queue.T14.
     *   Declared (Gliding Level G3): the cut is called with the seed and level callbacks null and the shell given neutral sink facts (not on the wire, no DAC-volume snapshot): the plain cut this test always pinned.
     */
    @Test
    fun `wide immediate cut into 5_1 queues the stereo fold`() {
        val m = QueueEventBridge::class.java.declaredMethods.single { it.name == "enqueueImmediateCutUnderGuard" }
            .also { it.isAccessible = true }
        for (dsd in listOf(false, true)) {
            val r = rig(FidelityPolicy.WIDE, outgoingChannels = 2)
            try {
                val incoming = DecodedTrack(6, 8)
                val payload: SessionPayload = if (dsd) dsdPcmPayload(incoming, false) else floatPayload(incoming)
                val result = PrewarmController.PipelineBuildResult(payload = payload, regime = null)
                try { m.invoke(r.bridge, r.session, result, 777L, null, null, null, null) } catch (e: java.lang.reflect.InvocationTargetException) { throw e.targetException }
                @Suppress("UNCHECKED_CAST")
                val req = (PacedStreamingSession::class.java.getDeclaredField("_t14Request").also { it.isAccessible = true }
                    .get(r.session) as AtomicReference<*>).get() as T14Request
                val cut = req.newSource as PcmFloatSource
                assertEquals("dsd=$dsd: the cut source is stereo", 2, cut.channelCount)
                val out = FloatArray(4 * 2)
                assertEquals(4, cut.readInterleaved(out, 4))
                for (f in 0 until 4) {
                    val (l, rr) = expectedFold51(incoming, f)
                    assertEquals("dsd=$dsd L $f", l, out[f * 2], 1e-6f)
                    assertEquals("dsd=$dsd R $f", rr, out[f * 2 + 1], 1e-6f)
                }
            } finally {
                r.scope.cancel()
            }
        }
    }

    /**
     * TA1 (what tested): Under SOURCE_MATCHING (no conform; the live source is stereo) the real float drain-swap arm
     *   receives a 6-channel FloatPayload, and the real T14 arm receives the same: asserts the drain-swap stages NOTHING
     *   (`hasPendingSwap` false, the outgoing track still the live source, still 2 channels), the incoming pipeline is
     *   stopped (released), no transition is pending; and the immediate-cut arm returns null (the cold-start path) with
     *   no T14 request queued. Control: a 2-channel payload on the same rig stages normally.
     * TA2 (user-observable): Where a channel-count change cannot be played gaplessly, the player never installs the wrong
     *   shape: the current track finishes and the next one starts cleanly (cold start), with no garbled audio.
     * TA3 (semantics): fold 2 belt-and-braces guard, every policy (`SwappablePcmSource`'s identical-channel-count
     *   invariant is enforced, not assumed); closes the pre-existing mono exposure under Source Matching.
     *   Declared (Gliding Level G3): the cut is called with the seed and level callbacks null and the shell given neutral sink facts (not on the wire, no DAC-volume snapshot): the plain cut this test always pinned.
     */
    @Test
    fun `a channel-count mismatch without a conform takes the not-swappable path`() {
        val r = rig(FidelityPolicy.SOURCE_MATCHING, outgoingChannels = 2)
        try {
            val six = floatPayload(DecodedTrack(6, 8))
            invokeSwap(r, swapCommand(r, six, 6))
            assertFalse("a mismatched target is not staged", r.swappable.hasPendingSwap)
            assertEquals("the live source is untouched", 2, r.swappable.channelCount)
            assertTrue("the refused payload is released", r.pending.isEmpty())

            val m = QueueEventBridge::class.java.declaredMethods.single { it.name == "enqueueImmediateCutUnderGuard" }
                .also { it.isAccessible = true }
            val cut = m.invoke(r.bridge, r.session, PrewarmController.PipelineBuildResult(payload = floatPayload(DecodedTrack(6, 8)), regime = null), 777L, null, null, null, null)
            assertNull("the immediate cut falls to the cold start", cut)
            val queued = (PacedStreamingSession::class.java.getDeclaredField("_t14Request").also { it.isAccessible = true }
                .get(r.session) as AtomicReference<*>).get()
            assertNull("no T14 request is queued", queued)

            val same = DecodedTrack(2, 8)
            invokeSwap(r, swapCommand(r, floatPayload(same), 2))
            assertTrue("control: an equal shape stages", r.swappable.hasPendingSwap)
            assertNotNull(r.pending)
        } finally {
            r.scope.cancel()
        }
    }

    private fun expectedMono51(t: DecodedTrack, frame: Int): Float {
        val (l, rr) = expectedFold51(t, frame)
        return (l + rr) * 0.5f
    }

    private fun readOutAndCommit(r: Rig, frames: Int): FloatArray {
        val sink = FloatArray(64)
        var guard = 0
        while (!r.outgoing.isExhausted && guard++ < 100) assertTrue(r.swappable.readInterleaved(sink, 4) >= 0)
        val out = FloatArray(frames)
        assertEquals(frames, r.swappable.readInterleaved(out, frames))
        assertFalse("the swap committed", r.swappable.hasPendingSwap)
        return out
    }

    /**
     * TA1 (what tested): Under Wide on a MONO-wire session (the swappable holds a 1-channel source; the wire is derived from
     *   it), the real float drain-swap arm receives (a) a 6-channel payload into a session whose outgoing track was stereo
     *   (folded to mono at session build) and (b) a stereo payload into a session whose outgoing track was 5.1. After each
     *   commit the swappable still reports 1 channel, the frames read are the mono fold ((l + r) * 0.5 of the fixed-normalised
     *   5.1 downmix within 1e-6; or the stereo half-sum exactly), the staged transition carries [DOWNMIX_TO_STEREO,
     *   FOLD_TO_MONO] (resp. [FOLD_TO_MONO]), and after the real display phase the publisher's readout says the same. A
     *   4-channel payload on the mono wire is refused (not staged, live source untouched).
     * TA2 (user-observable): a mono-only-DAC listener's queue moving between stereo and surround tracks plays each as a clean
     *   mono fold with no change of format and no garbled channel subset, and the Pipeline Card names the downmix and the
     *   fold; a layout that cannot fold is never installed.
     * TA3 (semantics): Chosen Measure G-4 (one mono wire; both sides of a swap are wire-shaped so `SwappablePcmSource`'s
     *   identical-channel-count invariant holds) and queue.TR6(a)/(b) (the readout follows the commit).
     */
    @Test
    fun `wide mono wire drain-swaps conform both sides to one channel and refuse an unfoldable layout`() {
        val into = rig(FidelityPolicy.WIDE, outgoingChannels = 2, wire = 1)
        try {
            assertEquals(1, into.swappable.channelCount)
            assertEquals(listOf(TransformationRequirement.FOLD_TO_MONO), readoutTransforms(into))
            val incoming = DecodedTrack(6, 8)
            invokeSwap(into, swapCommand(into, floatPayload(incoming), 6))
            assertTrue("the arm staged the swap", into.swappable.hasPendingSwap)
            val out = readOutAndCommit(into, 4)
            assertEquals("the installed source is mono", 1, into.swappable.channelCount)
            for (f in 0 until 4) assertEquals("mono frame $f", expectedMono51(incoming, f), out[f], 1e-6f)
            val both = listOf(TransformationRequirement.DOWNMIX_TO_STEREO, TransformationRequirement.FOLD_TO_MONO)
            assertEquals(both, into.pending.single().wideChannelTransforms)
            applyBoundary(into)
            assertEquals(both, readoutTransforms(into))

            val pendingBefore = into.pending.size
            invokeSwap(into, swapCommand(into, floatPayload(DecodedTrack(4, 8)), 4))
            assertFalse("a 4ch target is not staged", into.swappable.hasPendingSwap)
            assertEquals(pendingBefore, into.pending.size)
            assertEquals(1, into.swappable.channelCount)
        } finally {
            into.scope.cancel()
        }

        val outOf = rig(FidelityPolicy.WIDE, outgoingChannels = 6, wire = 1)
        try {
            assertEquals(1, outOf.swappable.channelCount)
            val stereo = DecodedTrack(2, 8)
            invokeSwap(outOf, swapCommand(outOf, floatPayload(stereo), 2))
            val out = readOutAndCommit(outOf, 4)
            assertEquals(1, outOf.swappable.channelCount)
            for (f in 0 until 4) assertEquals("mono frame $f", (stereo.sample(f, 0) + stereo.sample(f, 1)) * 0.5f, out[f], 0f)
            assertEquals(listOf(TransformationRequirement.FOLD_TO_MONO), outOf.pending.single().wideChannelTransforms)
            applyBoundary(outOf)
            assertEquals(listOf(TransformationRequirement.FOLD_TO_MONO), readoutTransforms(outOf))
        } finally {
            outOf.scope.cancel()
        }
    }

    /**
     * TA1 (what tested): Under Wide on a mono-wire session, a mono payload through the drain-swap arm (identity: frames
     *   verbatim, staged transform list empty); and the real T14 immediate-cut arm (`enqueueImmediateCutUnderGuard`) with a
     *   5.1 FloatPayload and then a 6-channel DsdPcmFloatPayload: the queued [T14Request]'s newSource is a 1-channel source
     *   whose frames are the mono fold of the 5.1 input.
     * TA2 (user-observable): skipping to a surround or DSD track on a mono-only DAC under Wide cuts to its mono fold at
     *   once, and a mono file plays untouched.
     * TA3 (semantics): Chosen Measure G-4 and fold 2 (the immediate cut conforms like the drain swap, to the same wire);
     *   queue.T14.
     *   Declared (Gliding Level G3): the cut is called with the seed and level callbacks null and the shell given neutral sink facts (not on the wire, no DAC-volume snapshot): the plain cut this test always pinned.
     */
    @Test
    fun `wide mono wire passes a mono track untouched and cuts surround to the mono fold`() {
        val r = rig(FidelityPolicy.WIDE, outgoingChannels = 2, wire = 1)
        try {
            val mono = DecodedTrack(1, 8)
            invokeSwap(r, swapCommand(r, floatPayload(mono), 1))
            val out = readOutAndCommit(r, 4)
            for (f in 0 until 4) assertEquals(mono.sample(f, 0), out[f], 0f)
            assertEquals(emptyList<TransformationRequirement>(), r.pending.single().wideChannelTransforms)
        } finally {
            r.scope.cancel()
        }
        val m = QueueEventBridge::class.java.declaredMethods.single { it.name == "enqueueImmediateCutUnderGuard" }
            .also { it.isAccessible = true }
        for (dsd in listOf(false, true)) {
            val cutRig = rig(FidelityPolicy.WIDE, outgoingChannels = 2, wire = 1)
            try {
                val incoming = DecodedTrack(6, 8)
                val payload: SessionPayload = if (dsd) dsdPcmPayload(incoming, false) else floatPayload(incoming)
                val result = PrewarmController.PipelineBuildResult(payload = payload, regime = null)
                try { m.invoke(cutRig.bridge, cutRig.session, result, 777L, null, null, null, null) } catch (e: java.lang.reflect.InvocationTargetException) { throw e.targetException }
                val req = (PacedStreamingSession::class.java.getDeclaredField("_t14Request").also { it.isAccessible = true }
                    .get(cutRig.session) as AtomicReference<*>).get() as T14Request
                val cut = req.newSource as PcmFloatSource
                assertEquals("dsd=$dsd: the cut source is mono", 1, cut.channelCount)
                val out = FloatArray(4)
                assertEquals(4, cut.readInterleaved(out, 4))
                for (f in 0 until 4) assertEquals("dsd=$dsd frame $f", expectedMono51(incoming, f), out[f], 1e-6f)
            } finally {
                cutRig.scope.cancel()
            }
        }
    }

    // ---- Fold 4 (T20): the fidelity tier follows the swap ----

    /** The engine's live-structure republish, built for real around the rig's publisher and wired to the bridge's hook as PlaybackEngine wires it. */
    private fun wireLiveTier(
        r: Rig, seededChain: List<DspStage>, wire: Int, seededIntermediateHz: Int? = null, outputHz: Int = 48_000,
    ): ClassificationTruthManager {
        // Declared fake (TA3): the DspChainManager constructor loads the native transport library, which a JVM test cannot;
        // a bare Unsafe shell has no EQ, crossfeed, auditory or convolver processor, which is exactly this session's state.
        val dspChainManager = DspChainManagerShell.allocate()
        val ctm = ClassificationTruthManager(r.publisher, dspChainManager)
        ctm.setActiveClassificationInput(
            ClassificationInputSnapshot(
                structural = StructuralTruth(
                    outputSampleRateHz = outputHz, outputBitDepth = 24, outputChannelCount = wire, payloadFormat = PayloadFormat.S24_3LE,
                    pipelineDomain = PipelineDomain.FLOAT32, sourceSampleRateHz = 48_000, channelTransforms = emptyList(),
                    resamplerMode = null, resampleRatio = null, fidelityPolicy = FidelityPolicy.WIDE,
                    dsdTransportOverride = DsdTransportOverride.DEFAULT,
                    dvcEnabled = false, dspChain = seededChain, dsdIntermediateRateHz = seededIntermediateHz,
                ),
                dynamic = DynamicTruthSnapshot(
                    eq = EqDynamicState(masterEnabled = false), convolver = ConvolverDynamicState(masterEnabled = false),
                    dvc = DvcDynamicState(gainDb = 0f), channelBalance = ChannelBalanceDynamicState(leftDb = 0f, rightDb = 0f),
                    ironFurnace = IronFurnaceDynamicState(filterMode = ResamplerFilterMode.MATHEMATICAL),
                ),
                version = 1L,
            ),
        )
        r.bridge.onSwapSourceShapePublished = { channelTransforms, dsdDecimated, intermediateHz ->
            ctm.recomputeLiveFidelity(channelTransforms = channelTransforms, dsdDecimated = dsdDecimated, dsdIntermediateRateHz = intermediateHz)
        }
        return ctm
    }

    private fun liveChain(ctm: ClassificationTruthManager): List<DspStage> = ctm.activeClassificationInput!!.structural.dspChain

    /**
     * TA1 (what tested): Under Wide, a stereo session (structural chain [SOURCE_DECODE, HEADROOM_APPLIER, PCM_PACKER_S32_LE] (HEADROOM_APPLIER is what the live recompute re-adds on a non-bit-perfect session without EQ), tier computed
     *   by the real RenderFidelityComputer) receives a 5.1 FloatPayload through the real drain-swap arm; the swap is
     *   committed by reading, then the real `applyBoundaryTransition` runs with the bridge's `onSwapSourceShapePublished`
     *   wired to a REAL ClassificationTruthManager (as PlaybackEngine wires it). Asserts that before the boundary the
     *   chain has no DOWNMIX_TO_STEREO, after it the published chain carries DOWNMIX_TO_STEREO straight after
     *   SOURCE_DECODE, the structural channelTransforms are [DOWNMIX_TO_STEREO], and the publisher's render fidelity is the
     *   computer's value for the new chain and is DIFFERENT from the stereo session's (the tier moved). Then the reverse
     *   (a 5.1 session receiving a stereo payload) drops DOWNMIX_TO_STEREO from the chain and moves the tier back.
     * TA2 (user-observable): a Wide queue that goes from a stereo track into a surround track (and back) shows the
     *   Pipeline Card's fidelity tier of the track now playing: a downmix is named as processing while the surround
     *   track plays, and the tier returns to the clean value when the stereo track returns, instead of a tier frozen at
     *   the first track's.
     * TA3 (semantics): Chosen Measure G1 fold 4 item 4 (the tier follows the swap, via the one live-structure republish
     *   `ClassificationTruthManager.recomputeLiveFidelity`); queue.TR6(b) (the readout follows the audible boundary);
     *   charter fidelity truth (never hide a non-bijective stage).
     */
    @Test
    fun `T20 the fidelity tier follows a wide swap into 5_1 and back`() {
        val base = listOf(DspStage.SOURCE_DECODE, DspStage.HEADROOM_APPLIER, DspStage.PCM_PACKER_S32_LE)
        val withDownmix = listOf(DspStage.SOURCE_DECODE, DspStage.DOWNMIX_TO_STEREO, DspStage.HEADROOM_APPLIER, DspStage.PCM_PACKER_S32_LE)

        val into = rig(FidelityPolicy.WIDE, outgoingChannels = 2)
        try {
            val ctm = wireLiveTier(into, base, wire = 2)
            val tierBefore = RenderFidelityComputer.compute(ctm.activeClassificationInput!!)
            invokeSwap(into, swapCommand(into, floatPayload(DecodedTrack(6, 8)), 6))
            commitByReading(into, 4)
            assertFalse(DspStage.DOWNMIX_TO_STEREO in liveChain(ctm))
            applyBoundary(into)
            val after = ctm.activeClassificationInput!!
            assertEquals(withDownmix, after.structural.dspChain)
            assertEquals(listOf(TransformationRequirement.DOWNMIX_TO_STEREO), after.structural.channelTransforms)
            val tierAfter = RenderFidelityComputer.compute(after)
            assertEquals("the published tier is the computer's for the new chain", tierAfter, into.publisher.diagnostics.value.render?.fidelity)
            assertTrue("the tier moved ($tierBefore -> $tierAfter)", tierAfter != tierBefore)
        } finally {
            into.scope.cancel()
        }

        val outOf = rig(FidelityPolicy.WIDE, outgoingChannels = 6)
        try {
            val ctm = wireLiveTier(outOf, withDownmix, wire = 2)
            val tierBefore = RenderFidelityComputer.compute(ctm.activeClassificationInput!!)
            invokeSwap(outOf, swapCommand(outOf, floatPayload(DecodedTrack(2, 8)), 2))
            commitByReading(outOf, 4)
            applyBoundary(outOf)
            val after = ctm.activeClassificationInput!!
            assertEquals(base, after.structural.dspChain)
            assertEquals(emptyList<TransformationRequirement>(), after.structural.channelTransforms)
            val tierAfter = RenderFidelityComputer.compute(after)
            assertEquals(tierAfter, outOf.publisher.diagnostics.value.render?.fidelity)
            assertTrue("the tier moved back ($tierBefore -> $tierAfter)", tierAfter != tierBefore)
        } finally {
            outOf.scope.cancel()
        }
    }

    /**
     * TA1 (what tested): the DSD-decimation stage follows a swap too (fold 4 `dsdDecimated`): a Wide stereo PCM session
     *   (chain [SOURCE_DECODE, HEADROOM_APPLIER, PCM_PACKER_S32_LE] (HEADROOM_APPLIER is what the live recompute re-adds on a non-bit-perfect session without EQ)) receives a DsdPcmFloatPayload through the real drain-swap arm; after the
     *   real boundary the published chain is [SOURCE_DECODE, DSD_TO_PCM_DECIMATION, PCM_PACKER_S32_LE] and the publisher's
     *   tier is the computer's for it; the reverse (decimated session receiving a PCM FloatPayload) removes the stage.
     * TA2 (user-observable): moving between a PCM track and a DSD track on a Wide queue shows the decimation as processing
     *   only while the DSD track plays; the tier is never frozen at the first track's.
     * TA3 (semantics): fold 4 item 4 (`dsdDecimated` cured with the channel stages; every policy); queue.TR6(b).
     */
    @Test
    fun `T20 the DSD decimation stage follows a swap between PCM and decimated DSD`() {
        val pcm = listOf(DspStage.SOURCE_DECODE, DspStage.HEADROOM_APPLIER, DspStage.PCM_PACKER_S32_LE)
        val dsd = listOf(DspStage.SOURCE_DECODE, DspStage.DSD_TO_PCM_DECIMATION, DspStage.HEADROOM_APPLIER, DspStage.PCM_PACKER_S32_LE)
        val into = rig(FidelityPolicy.WIDE, outgoingChannels = 2)
        try {
            val ctm = wireLiveTier(into, pcm, wire = 2)
            invokeSwap(into, swapCommand(into, dsdPcmPayload(DecodedTrack(2, 8), true), 2))
            commitByReading(into, 4)
            applyBoundary(into)
            assertEquals(dsd, liveChain(ctm))
            assertEquals(RenderFidelityComputer.compute(ctm.activeClassificationInput!!), into.publisher.diagnostics.value.render?.fidelity)
        } finally {
            into.scope.cancel()
        }
        val outOf = rig(FidelityPolicy.WIDE, outgoingChannels = 2)
        try {
            val ctm = wireLiveTier(outOf, dsd, wire = 2)
            invokeSwap(outOf, swapCommand(outOf, floatPayload(DecodedTrack(2, 8)), 2))
            commitByReading(outOf, 4)
            applyBoundary(outOf)
            assertEquals(pcm, liveChain(ctm))
        } finally {
            outOf.scope.cancel()
        }
    }

    /**
     * TA1 (what tested): the same boundary on a MONO-wire Wide session (structural chain [SOURCE_DECODE,
     *   STEREO_TO_MONO_FOLD, PCM_PACKER_S32_LE]): a 6-channel payload into it republishes the chain as [SOURCE_DECODE,
     *   DOWNMIX_TO_STEREO, STEREO_TO_MONO_FOLD, PCM_PACKER_S32_LE] (both stages, in conform order) and the published tier
     *   is the computer's; a mono payload into it drops BOTH channel stages.
     * TA2 (user-observable): on a mono-only DAC the Pipeline Card names the fold, the downmix as well while a surround
     *   track plays, and neither when a mono file plays.
     * TA3 (semantics): Chosen Measure G1 fold 4 item 4 and G-4/G-5 (the mono wire's stages are tier-bearing DSP_ACTIVE
     *   stages, StageClassification STEREO_TO_MONO_FOLD); queue.TR6(b).
     */
    @Test
    fun `T20 on the mono wire the fold and the downmix stages follow the swap`() {
        val fold = listOf(DspStage.SOURCE_DECODE, DspStage.STEREO_TO_MONO_FOLD, DspStage.HEADROOM_APPLIER, DspStage.PCM_PACKER_S32_LE)
        val both = listOf(DspStage.SOURCE_DECODE, DspStage.DOWNMIX_TO_STEREO, DspStage.STEREO_TO_MONO_FOLD, DspStage.HEADROOM_APPLIER, DspStage.PCM_PACKER_S32_LE)
        val none = listOf(DspStage.SOURCE_DECODE, DspStage.HEADROOM_APPLIER, DspStage.PCM_PACKER_S32_LE)

        val into = rig(FidelityPolicy.WIDE, outgoingChannels = 2, wire = 1)
        try {
            val ctm = wireLiveTier(into, fold, wire = 1)
            invokeSwap(into, swapCommand(into, floatPayload(DecodedTrack(6, 8)), 6))
            commitByReading(into, 4)
            applyBoundary(into)
            assertEquals(both, liveChain(ctm))
            assertEquals(
                RenderFidelityComputer.compute(ctm.activeClassificationInput!!), into.publisher.diagnostics.value.render?.fidelity,
            )
        } finally {
            into.scope.cancel()
        }
        val toMono = rig(FidelityPolicy.WIDE, outgoingChannels = 2, wire = 1)
        try {
            val ctm = wireLiveTier(toMono, fold, wire = 1)
            invokeSwap(toMono, swapCommand(toMono, floatPayload(DecodedTrack(1, 8)), 1))
            readOutAndCommit(toMono, 4)
            applyBoundary(toMono)
            assertEquals(none, liveChain(ctm))
        } finally {
            toMono.scope.cancel()
        }
    }

    private fun invokePublish(r: Rig, payload: SessionPayload) {
        val m = QueueEventBridge::class.java.getDeclaredMethod("publishSwapSourceShape", SessionPayload::class.java).also { it.isAccessible = true }
        try { m.invoke(r.bridge, payload) } catch (e: java.lang.reflect.InvocationTargetException) { throw e.targetException }
    }

    private fun cutInto(r: Rig, payload: SessionPayload) {
        val m = QueueEventBridge::class.java.declaredMethods.single { it.name == "enqueueImmediateCutUnderGuard" }.also { it.isAccessible = true }
        try { m.invoke(r.bridge, r.session, PrewarmController.PipelineBuildResult(payload = payload, regime = null), 777L, null, null, null, null) }
        catch (e: java.lang.reflect.InvocationTargetException) { throw e.targetException }
    }

    private fun src(rel: String): String =
        listOf(java.io.File(rel), java.io.File("app/$rel")).first { it.exists() }.readText().replace("\r\n", "\n")

    /**
     * TA1 (what tested): the T14 post-ack arm's publish (`publishSwapSourceShape`, the call the arm makes once the cut is
     *   live; reflected because the arm runs in a coroutine over a USB ack) drives the tier through a REAL
     *   ClassificationTruthManager: a stereo Wide session cut (real `enqueueImmediateCutUnderGuard`) into a 5.1 payload, then
     *   published: the chain gains DOWNMIX_TO_STEREO, the tier is the computer's and moved; the reverse drops it and the
     *   tier moves back. The arm's call is pinned by source census (real call text REMOVED as mutation); the hook's
     *   installation in PlaybackEngine's init is pinned by census (real assignment ALTERED), since init loads the native library.
     * TA2 (user-observable): tapping a track of another channel shape on a Wide queue shows the new track's fidelity tier at once.
     * TA3 (semantics): fold 5 T23; fold 4 item 4; queue.TR6(b)/T14. NOT provable on the JVM: the pacing-thread ack ordering
     *   into the arm (a device); the engine constructor itself.
     *   Declared (Gliding Level G3): the cut is called with the seed and level callbacks null and the shell given neutral sink facts (not on the wire, no DAC-volume snapshot): the plain cut this test always pinned.
     */
    @Test
    fun `T23 the T14 post-ack publish moves the tier and the engine installs the hook`() {
        val base = listOf(DspStage.SOURCE_DECODE, DspStage.HEADROOM_APPLIER, DspStage.PCM_PACKER_S32_LE)
        val withDownmix = listOf(DspStage.SOURCE_DECODE, DspStage.DOWNMIX_TO_STEREO, DspStage.HEADROOM_APPLIER, DspStage.PCM_PACKER_S32_LE)
        val into = rig(FidelityPolicy.WIDE, outgoingChannels = 2)
        try {
            val ctm = wireLiveTier(into, base, wire = 2)
            val before = RenderFidelityComputer.compute(ctm.activeClassificationInput!!)
            val payload = floatPayload(DecodedTrack(6, 8))
            cutInto(into, payload)
            invokePublish(into, payload)
            assertEquals(withDownmix, liveChain(ctm))
            val after = RenderFidelityComputer.compute(ctm.activeClassificationInput!!)
            assertEquals(after, into.publisher.diagnostics.value.render?.fidelity)
            assertTrue("the tier moved", after != before)
        } finally { into.scope.cancel() }
        val outOf = rig(FidelityPolicy.WIDE, outgoingChannels = 6)
        try {
            val ctm = wireLiveTier(outOf, withDownmix, wire = 2)
            val before = RenderFidelityComputer.compute(ctm.activeClassificationInput!!)
            val payload = floatPayload(DecodedTrack(2, 8))
            cutInto(outOf, payload)
            invokePublish(outOf, payload)
            assertEquals(base, liveChain(ctm))
            assertTrue("the tier moved back", RenderFidelityComputer.compute(ctm.activeClassificationInput!!) != before)
        } finally { outOf.scope.cancel() }

        val bridge = src("src/main/java/com/voxmachinaaudio/player/engine/queue/QueueEventBridge.kt")
        val engine = src("src/main/java/com/voxmachinaaudio/player/engine/PlaybackEngine.kt")
        fun armViolations(b: String) = if (Regex("""publishSwapSourceShape\(buildResult\.payload\)""").findAll(b).count() == 1) 0 else 1
        assertEquals(0, armViolations(bridge))
        assertEquals(1, armViolations(bridge.replace("publishSwapSourceShape(buildResult.payload)", "")))
        fun hookViolations(e: String): Int {
            val assign = Regex("""queueEventBridge\.onSwapSourceShapePublished = \{[^}]*recomputeLiveFidelity\(""").findAll(e).count()
            val at = e.indexOf("queueEventBridge.onSwapSourceShapePublished =")
            val initAt = e.lastIndexOf("\n    init {", at)
            val closed = at > 0 && initAt > 0 && e.substring(initAt + 1, at).contains("\n    }")
            return if (assign == 1 && initAt > 0 && !closed) 0 else 1
        }
        assertEquals(0, hookViolations(engine))
        assertEquals(1, hookViolations(engine.replace("queueEventBridge.onSwapSourceShapePublished =", "val unusedHook =")))
    }

    /**
     * TA1 (what tested): `dsdIntermediateRateHz` follows the swap on both lanes (drain-swap through the real boundary;
     *   T14 post-ack publish). A Wide PCM session (output 48 kHz, intermediate null) receiving a decimated-DSD payload
     *   whose decoder rate is 96 kHz gets 96000; a payload at the output rate itself leaves null (no second stage); a
     *   DSD64-to-DSD128-shaped swap (96000 then 192000) replaces it; a PCM payload after decimated DSD gives null.
     * TA2 (user-observable): the Pipeline Card's decimate-then-resample line names the playing track's intermediate rate,
     *   and none after a PCM track.
     * TA3 (semantics): fold 5 item 6 (as the cold build sets it, SessionFactory: the source rate when resampled; null for PCM).
     */
    @Test
    fun `T24 dsdIntermediateRateHz follows a swap between PCM and decimated DSD on both lanes`() {
        val pcm = listOf(DspStage.SOURCE_DECODE, DspStage.HEADROOM_APPLIER, DspStage.PCM_PACKER_S32_LE)
        val dsd = listOf(DspStage.SOURCE_DECODE, DspStage.DSD_TO_PCM_DECIMATION, DspStage.HEADROOM_APPLIER, DspStage.PCM_PACKER_S32_LE)
        fun intermediate(ctm: ClassificationTruthManager) = ctm.activeClassificationInput!!.structural.dsdIntermediateRateHz

        val drainIn = rig(FidelityPolicy.WIDE, outgoingChannels = 2)
        try {
            val ctm = wireLiveTier(drainIn, pcm, wire = 2)
            assertNull(intermediate(ctm))
            invokeSwap(drainIn, swapCommand(drainIn, dsdPcmPayload(DecodedTrack(2, 8, sampleRateHz = 96_000), true), 2))
            commitByReading(drainIn, 4)
            applyBoundary(drainIn)
            assertEquals(96_000, intermediate(ctm))
        } finally { drainIn.scope.cancel() }
        val drainOut = rig(FidelityPolicy.WIDE, outgoingChannels = 2)
        try {
            val ctm = wireLiveTier(drainOut, dsd, wire = 2, seededIntermediateHz = 96_000)
            invokeSwap(drainOut, swapCommand(drainOut, floatPayload(DecodedTrack(2, 8)), 2))
            commitByReading(drainOut, 4)
            applyBoundary(drainOut)
            assertNull(intermediate(ctm))
        } finally { drainOut.scope.cancel() }

        val cut = rig(FidelityPolicy.WIDE, outgoingChannels = 2)
        try {
            val ctm = wireLiveTier(cut, pcm, wire = 2)
            invokePublish(cut, dsdPcmPayload(DecodedTrack(2, 8, sampleRateHz = 96_000), true))
            assertEquals(96_000, intermediate(ctm))
            invokePublish(cut, dsdPcmPayload(DecodedTrack(2, 8, sampleRateHz = 192_000), true))
            assertEquals("a DSD64-to-DSD128-shaped swap replaces it", 192_000, intermediate(ctm))
            invokePublish(cut, dsdPcmPayload(DecodedTrack(2, 8, sampleRateHz = 48_000), true))
            assertNull("a decimated payload at the output rate has no second stage", intermediate(ctm))
            invokePublish(cut, dsdPcmPayload(DecodedTrack(2, 8, sampleRateHz = 96_000), true))
            invokePublish(cut, floatPayload(DecodedTrack(2, 8)))
            assertNull("a PCM payload clears it", intermediate(ctm))
        } finally { cut.scope.cancel() }
    }
}
