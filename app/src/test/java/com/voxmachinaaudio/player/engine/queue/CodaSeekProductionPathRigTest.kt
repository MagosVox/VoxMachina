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
import com.voxmachinaaudio.player.audio.diagnostics.EngineDiagnosticsPublisher
import com.voxmachinaaudio.player.audio.source.HotSwappableResamplerSource
import com.voxmachinaaudio.player.audio.source.PipelineDomain
import com.voxmachinaaudio.player.audio.source.SourceFormat
import com.voxmachinaaudio.player.audio.source.SwappablePcmSource
import com.voxmachinaaudio.player.audio.transform.ResamplePlan
import com.voxmachinaaudio.player.audio.transform.ResamplerFilterMode
import com.voxmachinaaudio.player.engine.session.PacedStreamingSession
import com.voxmachinaaudio.player.engine.session.SeekRouting
import com.voxmachinaaudio.player.engine.session.SessionLifecycleManager
import com.voxmachinaaudio.player.engine.session.SessionLifecycleManagerFixture
import com.voxmachinaaudio.player.engine.session.SessionLifecycleManagerFixture.DsdPcmProbe
import com.voxmachinaaudio.player.engine.session.SessionLifecycleManagerFixture.FloatProbe
import com.voxmachinaaudio.player.engine.session.SessionPayload
import com.voxmachinaaudio.player.engine.session.T14Request
import com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackRequest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import sun.misc.Unsafe
import java.util.concurrent.ConcurrentLinkedDeque
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Coda of the Even Interval, F3 / I-C4: the PRODUCTION-PATH rig for the float-domain drain-swap and the T14 pointer
 * install. It drives the real `QueueEventBridge.executeQueueSwapSource` (float and DSD-to-PCM arms) through a REAL
 * [SwappablePcmSource] and a REAL [HotSwappableResamplerSource], commits by READING through the resampler (the
 * commit fires inside `readInterleaved`; the boundary is deferred by `atOutgoingEnd`), and wires the bridge's
 * pointer lambdas to the REAL [SessionLifecycleManager] installers (not stubs). Pattern: [ModulatedDrainSwapArmTest]
 * (Unsafe bridge shell, real [PlaybackQueueCoordinator], reflected entry points) and [ImmediateCutWithheldCutTest.wire]
 * for the T14 entry. Attestation standard: `Doctrine/test_attestation_charter.md`.
 *
 * DECLARED fakes (TA3): the Unsafe-allocated bridge and session shells (no Android Context, no USB); the resampler
 * kernel ([LagResampler], a rate-faithful test double holding back a fixed look-ahead; the native kernel is JNI) built
 * through the [TrackingFactory] seam; the stub PCM sources; the session write cursor `_framesEmitted`, which the test
 * advances by what each read returned (the pacing thread's own bookkeeping). The test double has no `drainTail`, so
 * the outgoing look-ahead is not played out: the boundary INDEX is exact, the frames before it are the stream's own.
 * The pipelines are real [com.voxmachinaaudio.player.audio.source.BufferedSourcePipeline.Pipeline] /
 * [com.voxmachinaaudio.player.audio.dsd.BufferedDsdPcmPipeline.Pipeline] values built over a test-held pending-seek
 * cell ([SessionLifecycleManagerFixture]); a seek is observed by reading which cell received which source frame (a
 * declared fake: the producer thread that would consume it is an unstarted stub). The seek is the production
 * `SeekRouting.seek` (the binder's single call), fed the rig's real resampler and the SLM's installed pointers.
 * Second Coda of the Wide Measure extends the rig: the kept engine-wide ledger cures (boundary placement, the commit
 * callback's epoch+count transaction, the stale-epoch fence), the Wide edit landing (latch only, never a cancel), and the
 * policy-picker lock windows are witnessed through this same real arm. The Wide target chain (bridge capture, classify,
 * dispatcher, opened spec) has its own rig, [WideChainProductionPathRigTest], on the same shell factory.
 * NOT covered here (declared): the T14 rite body, which runs on the pacing thread (the request it receives is
 * asserted instead); and the seek binder closure inside `SessionCreationDispatcher` that gathers the arguments,
 * pinned by `CodaWiringSourcePinTest`.
 */
class CodaSeekProductionPathRigTest {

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

    private val t14Method by lazy {
        QueueEventBridge::class.java.declaredMethods.single { it.name == "enqueueImmediateCutUnderGuard" }
            .also { it.isAccessible = true }
    }

    /** A rate-faithful resampler double: output = floor(consumed * dst / src) minus a fixed look-ahead [lag]. */
    private class LagResampler(
        private val upstream: PcmFloatSource,
        val plan: ResamplePlan,
        private val lag: Int,
    ) : PcmFloatSource {
        private var consumed = 0L
        private var delivered = 0L
        @Volatile var closed = false
        override val sampleRateHz: Int get() = plan.targetRateHz
        override val channelCount: Int get() = upstream.channelCount
        override val sourceBitDepth: Int get() = upstream.sourceBitDepth
        override val isExhausted: Boolean get() = upstream.isExhausted
        override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int {
            val need = Math.ceil(requestedFrames.toDouble() * plan.sourceRateHz / plan.targetRateHz).toInt().coerceAtLeast(1)
            val scratch = FloatArray(need * channelCount)
            consumed += upstream.readInterleaved(scratch, need).toLong()
            val avail = (consumed * plan.targetRateHz / plan.sourceRateHz - lag - delivered).coerceAtLeast(0L)
            val n = minOf(requestedFrames.toLong(), avail).toInt()
            target.fill(0.25f, 0, n * channelCount)
            delivered += n
            return n
        }
        override fun close() { closed = true }
    }

    /** The factory seam of [HotSwappableResamplerSource]: records every double it builds (as the unit suite's). */
    private class TrackingFactory(private val lag: Int) {
        val created = CopyOnWriteArrayList<LagResampler>()
        val fn: (PcmFloatSource, ResamplePlan) -> PcmFloatSource = { up, plan -> LagResampler(up, plan, lag).also { created.add(it) } }
    }

    /** The pending-transition ledger, recording whether `queueLock` was held at the moment of each push. */
    private class LockProbeDeque(private val lock: Any) : ConcurrentLinkedDeque<QueueEventBridge.PendingTransition>() {
        @Volatile var heldAtPush: Boolean? = null
        override fun addLast(e: QueueEventBridge.PendingTransition) {
            heldAtPush = Thread.holdsLock(lock)
            super.addLast(e)
        }
    }

    private sealed interface Side {
        val rateHz: Int
        data class Pcm(override val rateHz: Int) : Side
        data class Dsd(override val rateHz: Int) : Side
    }

    private class Rig(
        val bridge: QueueEventBridge,
        val session: PacedStreamingSession,
        val slm: SessionLifecycleManager,
        val swappable: SwappablePcmSource,
        val resampler: HotSwappableResamplerSource,
        val coordinator: PlaybackQueueCoordinator,
        val scope: CoroutineScope,
        val outgoingFloat: FloatProbe?,
        val outgoingDsd: DsdPcmProbe?,
        val rateAtQueueCommit: AtomicInteger,
        val observed: CopyOnWriteArrayList<Int>,
        val observedLatch: CountDownLatch,
        val reqA: OneFilePlaybackRequest,
        val reqB: OneFilePlaybackRequest,
        val factory: TrackingFactory,
        val events: CopyOnWriteArrayList<String>,
    ) {
        val pending: ConcurrentLinkedDeque<QueueEventBridge.PendingTransition>
            get() = QueueEventBridge::class.java.getDeclaredField("pendingTransitions").also { it.isAccessible = true }
                .get(bridge) as ConcurrentLinkedDeque<QueueEventBridge.PendingTransition>
        val framesEmitted: AtomicLong
            get() = PacedStreamingSession::class.java.getDeclaredField("_framesEmitted").also { it.isAccessible = true }
                .get(session) as AtomicLong
    }

    private val outputRateHz = 192_000

    private fun rig(outgoing: Side, lag: Int = 3): Rig {
        val reqA = OneFilePlaybackRequest(id = 1, uriString = "file:///a.dsf", displayName = "A")
        val reqB = OneFilePlaybackRequest(id = 2, uriString = "file:///b.dsf", displayName = "B")
        val manager = QueueManager(listOf(reqA, reqB))
        val coordinator = PlaybackQueueCoordinator(manager)
        val slm = SessionLifecycleManagerFixture.build()
        var outFloat: FloatProbe? = null
        var outDsd: DsdPcmProbe? = null
        val initial: PcmFloatSource = when (outgoing) {
            is Side.Pcm -> SessionLifecycleManagerFixture.floatProbe(outgoing.rateHz).also { outFloat = it; slm.installFloatPipeline(it.pipeline) }.source
            is Side.Dsd -> SessionLifecycleManagerFixture.dsdPcmProbe(outgoing.rateHz).also { outDsd = it; slm.installDsdPcmPipeline(it.pipeline) }.source
        }
        val swappable = SwappablePcmSource(initial)
        val factory = TrackingFactory(lag)
        val resampler = HotSwappableResamplerSource(
            inner = swappable,
            inputRateHz = outgoing.rateHz,
            outputRateHz = outputRateHz,
            filterMode = ResamplerFilterMode.MATHEMATICAL,
            resamplerFactory = factory.fn,
            replayWindow = { _, _, _, _ -> null },
            stageExecutor = java.util.concurrent.Executor { it.run() },
        )
        val session = unsafe.allocateInstance(PacedStreamingSession::class.java) as PacedStreamingSession
        sessionSet(session, "_targetFrames", AtomicLong(0L))
        sessionSet(session, "_framesEmitted", AtomicLong(0L))
        sessionSet(session, "_currentTrackGeneration", AtomicLong(0L))
        sessionSet(session, "_t14Request", AtomicReference<Any?>(null))
        sessionSet(session, "drainCommits", AtomicLong(0L))   // the shell skips field initialisers; the drain commit counts here
        sessionSet(session, "pipelineDomain", PipelineDomain.FLOAT32)

        val scope = CoroutineScope(SupervisorJob())
        val rateAtCommit = AtomicInteger(Int.MIN_VALUE)
        val observed = CopyOnWriteArrayList<Int>()
        val events = CopyOnWriteArrayList<String>()
        val latch = CountDownLatch(1)
        val b = ModulatedBuilderHarness.wideAutoShell()
        bridgeSet(b, "scope", scope)
        bridgeSet(b, "queueManager", manager)
        bridgeSet(b, "queueCoordinator", coordinator)
        val ledgerLock = Any()
        bridgeSet(b, "queueLock", ledgerLock)
        bridgeSet(b, "pendingStagedDsdPipeline", AtomicReference<Any?>(null))
        bridgeSet(b, "stagedDrainExtension", AtomicReference<Pair<Long, Long>?>(null))   // Sounding Track G2: the shell skips field initialisers
        // The pending list is instrumented to record whether the ledger lock was held at the push (Second Coda W12).
        bridgeSet(b, "pendingTransitions", LockProbeDeque(ledgerLock))
        bridgeSet(b, "pendingTransitionCount", AtomicInteger(0))
        // The policy-picker lock mirror the Wide edit door and the ViewModel read (prewarm-only for every policy).
        val prewarmMirror = kotlinx.coroutines.flow.MutableStateFlow(false)
        bridgeSet(b, "_isPrewarmActive", prewarmMirror)
        bridgeSet(b, "isPrewarmActive", prewarmMirror.asStateFlow())
        bridgeSet(b, "cancellationEpoch", AtomicInteger(0))
        bridgeSet(b, "tappedSkip", java.util.concurrent.atomic.AtomicReference<Any?>(null))   // the shell skips field initialisers; the T14 enqueue consumes the stamp
        bridgeSet(b, "queueSessionGeneration", AtomicLong(-1L))
        bridgeSet(b, "diagnosticsPublisher", EngineDiagnosticsPublisher())
        // Fold 2: the swap arms key the Wide stereo conform to the session policy (selection first, else live).
        bridgeSet(b, "getCurrentRegimeSelection", { null as com.voxmachinaaudio.player.engine.regime.RegimeSelection? })
        bridgeSet(b, "getActiveFidelityPolicy", { com.voxmachinaaudio.player.common.FidelityPolicy.WIDE })
        bridgeSet(b, "getActiveSession", { session })
        bridgeSet(b, "getActiveSwappableSource", { swappable })
        bridgeSet(b, "getSessionResampler", { resampler })
        bridgeSet(b, "getActiveSessionSpec", { null as com.voxmachinaaudio.player.audio.StreamSpec? })
        bridgeSet(b, "getCurrentSpec", { null as com.voxmachinaaudio.player.audio.StreamSpec? })
        // The REAL installers behind the bridge's pointer lambdas (as PlaybackEngine wires them).
        bridgeSet(b, "getActiveSessionPipeline", { slm.activeSessionPipeline })
        bridgeSet(b, "setActiveSessionPipeline", { p: com.voxmachinaaudio.player.audio.source.BufferedSourcePipeline.Pipeline? -> slm.installFloatPipeline(p) })
        bridgeSet(b, "getActiveDsdPcmPipeline", { slm.activeDsdPcmPipeline })
        bridgeSet(b, "setActiveDsdPcmPipeline", { p: com.voxmachinaaudio.player.audio.dsd.BufferedDsdPcmPipeline.Pipeline? -> slm.installDsdPcmPipeline(p) })
        // The first act after the queue's own commit (commitDrainSwap) in the commit callback: the installed input rate here proves reconfigure ran BEFORE it.
        bridgeSet(b, "setActiveTrackUriString", { _: String? ->
            events.add("commit")
            rateAtCommit.compareAndSet(Int.MIN_VALUE, resampler.inputRateHz)
        })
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
        b.onDrainSwapResamplerCommitted = { rate -> events.add("observed"); observed.add(rate); latch.countDown() }
        return Rig(b, session, slm, swappable, resampler, coordinator, scope, outFloat, outDsd, rateAtCommit, observed, latch, reqA, reqB, factory, events)
    }

    private class Incoming(val payload: SessionPayload, val float: FloatProbe?, val dsd: DsdPcmProbe?)

    private fun incoming(side: Side): Incoming = when (side) {
        is Side.Pcm -> SessionLifecycleManagerFixture.floatProbe(side.rateHz, emptyFirstRead = true)
            .let { Incoming(SessionPayload.FloatPayload(it.pipeline), it, null) }
        is Side.Dsd -> SessionLifecycleManagerFixture.dsdPcmProbe(side.rateHz, emptyFirstRead = true)
            .let { Incoming(SessionPayload.DsdPcmFloatPayload(it.pipeline, SourceFormat(side.rateHz, 2, 24), 1_000L), null, it) }
    }

    private fun swapCommand(r: Rig, payload: SessionPayload) = QueueCommand.SwapSource(
        fromTrack = r.reqA, request = r.reqB, payload = payload,
        generation = r.coordinator.currentGeneration.get(), targetFrames = 777L, sourceMetadata = null,
    )

    private fun invokeSwap(r: Rig, command: QueueCommand.SwapSource) {
        try {
            swapMethod.invoke(r.bridge, command)
        } catch (e: java.lang.reflect.InvocationTargetException) {
            throw e.targetException
        }
    }

    private class Drive(val pendingAfterCommitRead: Int, val reads: Int)

    /**
     * Reads through the resampler as the pacing thread does, advancing the write cursor by what each read returned,
     * until the boundary has been placed. Reports how many transitions were pending right after the read in which the
     * swap committed.
     */
    private fun drive(r: Rig): Drive {
        val buf = FloatArray(256 * 2)
        var emitted = 0L
        var pendingAfterCommit = -1
        var reads = 0
        while (reads < 600) {
            reads++
            val hadPending = r.swappable.hasPendingSwap
            val n = r.resampler.readInterleaved(buf, 256)
            emitted += n
            r.framesEmitted.set(emitted)
            if (hadPending && !r.swappable.hasPendingSwap && pendingAfterCommit < 0) pendingAfterCommit = r.pending.size
            if (r.pending.isNotEmpty()) break
        }
        return Drive(pendingAfterCommit, reads)
    }

    private fun ceilDiv(a: Long, b: Long) = (a + b - 1) / b

    /**
     * One drain-swap case end to end: [outgoing] track A (1000 source frames) to [incoming] track B at a 192 kHz output.
     */
    private fun runDrainSwapCase(outgoing: Side, incomingSide: Side) {
        val r = rig(outgoing)
        val inc = incoming(incomingSide)
        try {
            val incomingPipelineFloat = inc.float?.pipeline
            val incomingPipelineDsd = inc.dsd?.pipeline

            assertEquals("before the swap the resampler runs at the outgoing track's rate", outgoing.rateHz, r.resampler.inputRateHz)

            val builtBeforeSwap = r.factory.created.size
            invokeSwap(r, swapCommand(r, inc.payload))
            assertTrue("the arm must stage B", r.swappable.hasPendingSwap)
            assertEquals("staging does not move the installed rate", outgoing.rateHz, r.resampler.inputRateHz)
            // Staging precedes the commit: the arm built B's kernel (through the factory seam) while A still plays, before any read.
            assertEquals("the arm stages the incoming ratio's kernel before the commit", builtBeforeSwap + 1, r.factory.created.size)
            assertEquals(
                "the staged kernel is B's ratio",
                incomingSide.rateHz, r.factory.created.last().plan.sourceRateHz,
            )
            val builtAfterStaging = r.factory.created.size

            val drive = drive(r)
            assertEquals("the commit installs the staged kernel and builds nothing further", builtAfterStaging, r.factory.created.size)

            // The swap committed inside a read, and reconfigure ran BEFORE the queue's commit callback body.
            assertFalse("the swap must have committed", r.swappable.hasPendingSwap)
            assertEquals("resampler.inputRateHz == the incoming rate at the queue commit", incomingSide.rateHz, r.rateAtQueueCommit.get())
            assertEquals("resampler.inputRateHz == the incoming rate after the swap", incomingSide.rateHz, r.resampler.inputRateHz)

            // The boundary is placed at the OUTGOING END, not at the commit: nothing was pushed by the committing read,
            // and the placed transition's offset is the outgoing track's total output frames at the output rate.
            assertEquals("no boundary is placed by the committing read (deferred via atOutgoingEnd)", 0, drive.pendingAfterCommitRead)
            val transition = r.pending.single()
            assertEquals(
                "the boundary lands at ceil(1000 x output / outgoing rate), the outgoing track's last output frame",
                ceilDiv(1_000L * outputRateHz, outgoing.rateHz.toLong()), transition.newTrackOffsetFrames,
            )

            // The observer (launched on Dispatchers.IO) fires with the incoming rate.
            assertTrue("onDrainSwapResamplerCommitted must fire", r.observedLatch.await(5, TimeUnit.SECONDS))
            assertEquals(listOf(incomingSide.rateHz), r.observed.toList())
            // Ordering: the notice fires after the commit callback's acts, never before them.
            val commitAt = r.events.lastIndexOf("commit")
            val observedAt = r.events.indexOf("observed")
            assertTrue("the commit callback ran", commitAt >= 0)
            assertTrue("the resampler-committed notice follows the commit callback: ${r.events}", observedAt > commitAt)

            // I-C2 settled state: exactly the incoming track's pointer is non-null, the outgoing pipeline is stopped.
            when (incomingSide) {
                is Side.Pcm -> {
                    assertSame(incomingPipelineFloat, r.slm.activeSessionPipeline)
                    assertNull("the decimator pointer is retired", r.slm.activeDsdPcmPipeline)
                    assertFalse(inc.float!!.stopRequested)
                }
                is Side.Dsd -> {
                    assertSame(incomingPipelineDsd, r.slm.activeDsdPcmPipeline)
                    assertNull("the float pointer is retired", r.slm.activeSessionPipeline)
                    assertFalse(inc.dsd!!.stopRequested)
                }
            }
            r.outgoingFloat?.let { assertTrue("the outgoing float pipeline is stopped", it.stopRequested) }
            r.outgoingDsd?.let { assertTrue("the outgoing decimator is stopped", it.stopRequested) }

            // SeekRouting.seek (the production binder's single call), given the live state: the stale outgoing decimator is
            // still the CAPTURED one. 2:00 into B maps at B's rate and reaches exactly the installed pipeline.
            val captured = r.outgoingDsd ?: SessionLifecycleManagerFixture.dsdPcmProbe(outgoing.rateHz)
            val route = SeekRouting.seek(
                resampler = r.resampler,
                activeFloat = r.slm.activeSessionPipeline,
                activeDsdPcm = r.slm.activeDsdPcmPipeline,
                capturedDsdPcm = captured.pipeline,
                capturedSourceRateHz = outgoing.rateHz,
                outputRateHz = outputRateHz,
                trackRelativeOutputFrames = 120L * outputRateHz,
            )
            val expectedFrame = 120L * incomingSide.rateHz
            val seeks = mapOf(
                "incoming float" to inc.float?.seekFrame, "incoming decimator" to inc.dsd?.seekFrame,
                "outgoing float" to r.outgoingFloat?.seekFrame, "outgoing decimator" to r.outgoingDsd?.seekFrame,
                "captured decimator" to captured.seekFrame,
            )
            val receiver = when (incomingSide) {
                is Side.Pcm -> {
                    assertEquals(SeekRouting.Route.FLOAT, route)
                    "incoming float"
                }
                is Side.Dsd -> {
                    assertEquals(SeekRouting.Route.DSD_PCM, route)
                    "incoming decimator"
                }
            }
            for ((name, cell) in seeks) {
                if (cell == null) continue
                if (name == receiver) assertEquals("$name receives the seek at B's source frame", expectedFrame, cell.get())
                else assertEquals("$name must NOT receive the seek", -1L, cell.get())
            }
        } finally {
            r.scope.cancel()
        }
    }

    /**
     * TA1 (what tested): The real DSD-to-PCM drain-swap arm, DSD64 (352,800 Hz decimator output) to DSD256
     *   (705,600 Hz) at a 192 kHz output, driven by reading through a real [HotSwappableResamplerSource]. Asserts
     *   the installed rate is the incoming 705,600 at the queue commit (reconfigure before the commit callback),
     *   the boundary is deferred to the outgoing end (the widened `outgoingGate`), the observer fires with 705,600,
     *   the settled pointers are the decimator only (installers real). Staging precedes the commit: the factory
     *   builds the incoming 705,600 Hz kernel after `executeQueueSwapSource` and before the first read, and the
     *   commit builds nothing further. The resampler-committed notice is recorded AFTER the commit callback.
     *   `SeekRouting.seek` (production) returns DSD_PCM, and 2:00 (23,040,000 output frames) reaches the incoming
     *   decimator at 84,672,000 source frames while the outgoing and captured decimators receive nothing.
     * TA2 (user-observable): The second DSD track of a queue seeks to the right place, and its title and gain
     *   change at the audible edge of the previous track rather than early.
     * TA3 (semantics): Campaign I-C1/I-C2/I-C4 and G1-D I-D1..I-D3; fakes as in the class KDoc.
     */
    @Test
    fun `drain-swap DSD64 to DSD256 installs the incoming rate and decimator`() =
        runDrainSwapCase(Side.Dsd(352_800), Side.Dsd(705_600))

    /**
     * TA1 (what tested): The reverse pair, DSD256 to DSD64 (705,600 to 352,800), through the same real arm; same
     *   assertions (`SeekRouting.seek` delivers 42,336,000 source frames to the incoming decimator, not 84,672,000).
     * TA2 (user-observable): A seek in the second track no longer runs past the end of its content.
     * TA3 (semantics): Campaign F1 (the reverse lands at double) and I-C1.
     */
    @Test
    fun `drain-swap DSD256 to DSD64 installs the incoming rate and decimator`() =
        runDrainSwapCase(Side.Dsd(705_600), Side.Dsd(352_800))

    /**
     * TA1 (what tested): The real FLOAT drain-swap arm (a [SessionPayload.FloatPayload]), PCM 44.1 kHz to 96 kHz;
     *   same assertions, with the float pointer the settled one and `SeekRouting.seek` returning FLOAT with 2:00 at
     *   11,520,000 source frames delivered to the incoming float pipeline only. The float arm's own staging
     *   (QueueEventBridge float `stageForRate`) is proven by the factory growing before the first read.
     * TA2 (user-observable): Gapless PCM queues seek at the right rate after the change.
     * TA3 (semantics): Campaign I-C1 for PCM to PCM and the G1-D float arm placement (I-D2).
     */
    @Test
    fun `drain-swap PCM to PCM installs the incoming rate and float pipeline`() =
        runDrainSwapCase(Side.Pcm(44_100), Side.Pcm(96_000))

    /**
     * TA1 (what tested): DSD to PCM across domains: a decimator session continues into a FLAC track. Asserts the
     *   decimator pointer is stopped and nulled by the install, the float pipeline is the only pointer, and
     *   `SeekRouting.seek` returns FLOAT and delivers 2:00 at 44,100 Hz (5,292,000 frames) to the float pipeline although
     *   the stopped captured decimator is still passed in (the stale-pipeline defect); the decimator receives nothing.
     *   The DsdPcm arm's staging precedes the commit (factory grew before the first read; no build at commit).
     * TA2 (user-observable): After a DSD album track, seeking within the next FLAC track works instead of going to a
     *   stopped decimator.
     * TA3 (semantics): Campaign F2 and I-C2 "Seek routing" (After DSD to PCM, `requestSeek` lands on the float pipeline).
     */
    @Test
    fun `drain-swap DSD to PCM retires the decimator and routes seeks to float`() =
        runDrainSwapCase(Side.Dsd(352_800), Side.Pcm(44_100))

    /**
     * TA1 (what tested): PCM to DSD across domains: the float pipeline is stopped and nulled, the decimator is the
     *   only pointer; `SeekRouting.seek` returns DSD_PCM and delivers 2:00 at 705,600 Hz (84,672,000 frames) to the
     *   decimator only, the stopped float pipeline and the captured stand-in receiving nothing.
     * TA2 (user-observable): After a FLAC track, seeking within the next DSD track reaches the live decimator at the
     *   decimator's rate.
     * TA3 (semantics): Campaign F1/F2 and I-C2 "Seek routing" (After PCM to DSD, `requestSeek` lands on the decimator).
     */
    @Test
    fun `drain-swap PCM to DSD retires the float pipeline and routes seeks to the decimator`() =
        runDrainSwapCase(Side.Pcm(44_100), Side.Dsd(705_600))

    /**
     * TA1 (what tested): The T14 immediate-cut float arms (`enqueueImmediateCutUnderGuard`, reflected) with a
     *   [SessionPayload.FloatPayload] and a [SessionPayload.DsdPcmFloatPayload] over a session whose other domain is
     *   active, wired to the real installers: the incoming pointer is installed, the other domain is stopped and
     *   nulled (settled state), and the queued [T14Request] carries the session resampler and the incoming source rate
     *   for the pacing-thread rite.
     * TA2 (user-observable): A skip from DSD to a FLAC track (and back) leaves seeks on a live pipeline.
     * TA3 (semantics): Campaign F2 (the T14 arms set one pointer and never retired the other) and I-C2. Declared: the
     *   rite's `reconfigure` is on the pacing thread and is not run here.
     *   Declared (Gliding Level G3): the cut is called with the seed and level callbacks null and the shell given neutral sink facts (not on the wire, no DAC-volume snapshot): the plain cut this test always pinned.
     */
    @Test
    fun `T14 arms install the incoming pointer retire the other domain and carry the incoming rate`() {
        for ((outgoing, incomingSide) in listOf(
            Side.Dsd(352_800) to Side.Pcm(44_100),
            Side.Pcm(44_100) to Side.Dsd(705_600),
        )) {
            val r = rig(outgoing)
            val inc = incoming(incomingSide)
            try {
                val result = PrewarmController.PipelineBuildResult(payload = inc.payload, regime = null)
                try {
                    t14Method.invoke(r.bridge, r.session, result, 777L, null, null, null, null)
                } catch (e: java.lang.reflect.InvocationTargetException) {
                    throw e.targetException
                }
                val req = (PacedStreamingSession::class.java.getDeclaredField("_t14Request").also { it.isAccessible = true }
                    .get(r.session) as AtomicReference<*>).get() as T14Request
                assertSame(r.resampler, req.resamplerRef)
                assertEquals(incomingSide.rateHz, req.newSourceRateHz)
                when (incomingSide) {
                    is Side.Pcm -> {
                        assertSame(inc.float!!.pipeline, r.slm.activeSessionPipeline)
                        assertNull(r.slm.activeDsdPcmPipeline)
                        assertTrue("outgoing decimator stopped", r.outgoingDsd!!.stopRequested)
                    }
                    is Side.Dsd -> {
                        assertSame(inc.dsd!!.pipeline, r.slm.activeDsdPcmPipeline)
                        assertNull(r.slm.activeSessionPipeline)
                        assertTrue("outgoing float stopped", r.outgoingFloat!!.stopRequested)
                    }
                }
                assertNotNull(req.newPipeline)
            } finally {
                r.scope.cancel()
            }
        }
    }

    // ---- Second Coda of the Wide Measure: the kept ledger cures and the Wide edit landing, through the real arm ----

    private fun cancelEpoch(r: Rig): Int = r.bridge.cancellationEpoch.get()

    /** A bare engine over this rig's bridge: the live Wide edit door (`setWideOutputTarget`) under [policy]. */
    private fun engineOver(r: Rig, policy: com.voxmachinaaudio.player.common.FidelityPolicy): com.voxmachinaaudio.player.engine.PlaybackEngine {
        val engine = unsafe.allocateInstance(com.voxmachinaaudio.player.engine.PlaybackEngine::class.java)
            as com.voxmachinaaudio.player.engine.PlaybackEngine
        fun set(name: String, value: Any?) = com.voxmachinaaudio.player.engine.PlaybackEngine::class.java
            .getDeclaredField(name).also { it.isAccessible = true }.set(engine, value)
        set("queueEventBridge", r.bridge)
        set("activeFidelityPolicy", policy)
        return engine
    }

    private fun creditedResolution() = com.voxmachinaaudio.player.data.loudness.TemperedResolution.Tempered(
        liftDb = 6.0, shelfGain = 2.0, boundLinear = 1.0, headroomLinear = 1.0, netLevelDb = -3.0, reachesTarget = true,
        tiers = emptySet(),
    )

    /**
     * TA1 (what tested): Arms the real PCM drain-swap through `executeQueueSwapSource` with `onTemperedJoin` returning a
     *   resolution; runs the real placement; requires the join to have been asked for B exactly once and the normalisation
     *   seed hook (`onDrainSwapSourceAdvanced`) to be handed THAT resolution with B's id.
     * TA2 (user-observable): The track that joins gapless is levelled with the cost its own BassPrint resolution earned, from
     *   the placement's own join, never from a re-read.
     * TA3 (semantics): Returned Level L1 ("the credit is the value returned to this placement by publishAtJoin") and I2.
     */
    @Test
    fun `placement hands the seed the resolution its own join returned`() {
        val r = rig(Side.Pcm(44_100))
        val inc = incoming(Side.Pcm(96_000))
        try {
            val resolution = creditedResolution()
            val joined = mutableListOf<Long>()
            val seeds = mutableListOf<Pair<Long, com.voxmachinaaudio.player.data.loudness.TemperedResolution?>>()
            r.bridge.onTemperedJoin = { id -> joined.add(id); resolution }
            r.bridge.onDrainSwapSourceAdvanced = { _, id, tempered -> seeds.add(id to tempered) }
            invokeSwap(r, swapCommand(r, inc.payload))
            drive(r)
            assertEquals("the join asked for the incoming track once", listOf(2L), joined)
            assertEquals("the seed got the join's own resolution", listOf(2L to resolution), seeds)
            assertTrue("the placement completed", r.pending.isNotEmpty())
        } finally {
            r.scope.cancel()
        }
    }

    /**
     * TA1 (what tested): as above with `onTemperedJoin` throwing; requires the placement to continue and the seed hook to be
     *   handed null (credit 0).
     * TA2 (user-observable): A failed BassPrint publication costs the listener the give-back for that one track, never the
     *   gapless change.
     * TA3 (semantics): Returned Level L1 ("A failed onTemperedJoin yields credit 0").
     */
    @Test
    fun `a join that throws still places the boundary and hands the seed null`() {
        val r = rig(Side.Pcm(44_100))
        val inc = incoming(Side.Pcm(96_000))
        try {
            val seeds = mutableListOf<Pair<Long, com.voxmachinaaudio.player.data.loudness.TemperedResolution?>>()
            r.bridge.onTemperedJoin = { error("the publisher failed") }
            r.bridge.onDrainSwapSourceAdvanced = { _, id, tempered -> seeds.add(id to tempered) }
            invokeSwap(r, swapCommand(r, inc.payload))
            drive(r)
            assertEquals(listOf<Pair<Long, com.voxmachinaaudio.player.data.loudness.TemperedResolution?>>(2L to null), seeds)
            assertTrue("the placement completed", r.pending.isNotEmpty())
        } finally {
            r.scope.cancel()
        }
    }

    /**
     * TA1 (what tested): Arms a real PCM drain-swap (44.1 to 96 kHz) through `executeQueueSwapSource`, then, from inside
     *   the boundary placement's own seed hook (after its epoch check, before the push, the exact window the ledger lock
     *   closes), runs the real `cancelSpeculation`; reads on until the outgoing end. Requires no pending transition, a
     *   zero count and the bumped epoch.
     * TA2 (user-observable): Skipping or seeking at the instant a gapless change commits leaves no phantom change behind;
     *   the track-change flourish and the title swap fire for the track the listener actually chose, never for one they
     *   just left.
     * TA3 (semantics): Second Coda W12 / P-G (ratified engine-wide cure): placement re-validates the epoch and pushes
     *   under `queueLock`, so a cancel cannot slip between the check and the push (the ghost `PendingTransition`).
     */
    @Test
    fun `a cancel landing inside the boundary placement leaves no ghost transition`() {
        val r = rig(Side.Pcm(44_100))
        val inc = incoming(Side.Pcm(96_000))
        try {
            r.bridge.onDrainSwapSourceAdvanced = { _, _, _ -> r.bridge.cancelSpeculation() }
            invokeSwap(r, swapCommand(r, inc.payload))
            drive(r)
            assertEquals("the cancel ran", 1, cancelEpoch(r))
            assertTrue("no ghost transition", r.pending.isEmpty())
            assertEquals("no counted transition", 0, r.bridge.pendingTransitionCount.get())
        } finally {
            r.scope.cancel()
        }
    }

    /**
     * TA1 (what tested): Arms the same real PCM drain-swap and, from the active-track hook, runs the real
     *   `cancelSpeculation`. The hook runs inside the commit callback AFTER its `queueLock` hold, which has by then
     *   checked the epoch, moved the pointer, raised the count to 1 and recorded the epoch for the placement; the
     *   cancel zeroes the count and bumps the epoch. Reads on to the outgoing end; the callback runs to its end and
     *   the placement's own epoch check finds the epoch moved and pushes nothing. Requires a zero count and no pending
     *   transition afterwards.
     * TA2 (user-observable): A skip that lands in the same instant as a gapless change cannot leave the player believing
     *   a track change is forever pending, which would stall seeks and the next track's preparation.
     * TA3 (semantics): Second Coda W12 / P-G: the commit callback validates the epoch and raises the pending count in one
     *   `queueLock` transaction, so a cancel cannot leave the count stuck at 1 with nothing pushed.
     */
    @Test
    fun `a cancel landing between the commit and the ledger count leaves no stuck count`() {
        val r = rig(Side.Pcm(44_100))
        val inc = incoming(Side.Pcm(96_000))
        try {
            bridgeSet(r.bridge, "setActiveTrackUriString", { _: String? ->
                r.events.add("commit")
                r.bridge.cancelSpeculation()
            })
            invokeSwap(r, swapCommand(r, inc.payload))
            drive(r)
            assertTrue("the commit callback ran to the hook", r.events.contains("commit"))
            assertEquals("the cancel ran", 1, cancelEpoch(r))
            assertEquals("the count is not stuck", 0, r.bridge.pendingTransitionCount.get())
            assertTrue(r.pending.isEmpty())
        } finally {
            r.scope.cancel()
        }
    }

    /**
     * TA1 (what tested): Arms the real PCM drain-swap, runs the real `cancelSpeculation` BEFORE the queue generation moves
     *   (the window between a skip's cancel and its generation bump), then reads the session on past the outgoing end.
     *   Requires that the swap is discarded: the incoming pipeline is never installed, the resampler keeps the outgoing
     *   rate, the queue still names track A, the commit callback never ran and nothing is pending.
     * TA2 (user-observable): After a skip or seek cancels the prepared next track, the player does not still slide into
     *   that track at the end of the current one (an extra, unwanted track appearing in the queue).
     * TA3 (semantics): Second Coda W12 / P-G: the swappable's generation function carries the stale-epoch fence (a
     *   cancelled attempt reads `Long.MIN_VALUE`), so the discard needs no generation bump to take effect.
     */
    @Test
    fun `a cancelled arm is fenced out before the generation moves and commits no extra track`() {
        val r = rig(Side.Pcm(44_100))
        val inc = incoming(Side.Pcm(96_000))
        try {
            invokeSwap(r, swapCommand(r, inc.payload))
            assertTrue(r.swappable.hasPendingSwap)
            r.bridge.cancelSpeculation()
            drive(r)
            assertFalse("the cancelled swap is discarded", r.swappable.hasPendingSwap)
            assertEquals("the resampler keeps the outgoing rate", 44_100, r.resampler.inputRateHz)
            assertNotSame("the incoming pipeline is not installed", inc.float!!.pipeline, r.slm.activeSessionPipeline)
            assertEquals("A", r.coordinator.snapshot().currentTrack?.displayName)
            assertEquals("the commit callback never ran", Int.MIN_VALUE, r.rateAtQueueCommit.get())
            assertTrue(r.pending.isEmpty())
            assertEquals(0, r.bridge.pendingTransitionCount.get())
        } finally {
            r.scope.cancel()
        }
    }

    /**
     * TA1 (what tested): Arms the real PCM drain-swap, then edits the Wide pair through the real engine door
     *   (`setWideOutputTarget`, engine under WIDE) while the swap is armed and still in its drain; reads on through the
     *   commit. Requires the edit to force the structural latch (and not to cancel the arm), the swap to commit gaplessly at
     *   the old pair (the resampler lands on the incoming rate), the boundary to be placed, and the latch to still be set
     *   after the commit.
     * TA2 (user-observable): Changing the Wide output format while the next track is already queued never interrupts or
     *   gaps the music: the queued track plays on gaplessly, and the new format applies from the track after it.
     * TA3 (semantics): Second Coda I1/P-B (edit landing is latch-only, the Bellows/Gauge precedent, seamlessness before
     *   efficiency) and Logis P2-5 (an edit while a swap is armed in the drain phase still reaches the boundary).
     */
    @Test
    fun `a wide edit while a swap is armed forces the latch and the swap still reaches its boundary`() {
        val r = rig(Side.Pcm(44_100))
        val inc = incoming(Side.Pcm(96_000))
        try {
            val engine = engineOver(r, com.voxmachinaaudio.player.common.FidelityPolicy.WIDE)
            invokeSwap(r, swapCommand(r, inc.payload))
            assertTrue(r.swappable.hasPendingSwap)
            assertFalse(r.coordinator.structuralConfigStale)

            engine.setWideOutputTarget(com.voxmachinaaudio.player.common.WideOutputTarget(96_000, 16))

            assertTrue("the edit forces the latch", r.coordinator.structuralConfigStale)
            assertTrue("the edit does not cancel the arm", r.swappable.hasPendingSwap)
            assertEquals("no cancellation was issued", 0, cancelEpoch(r))
            drive(r)
            assertFalse("the swap committed", r.swappable.hasPendingSwap)
            assertEquals("gapless at the incoming rate", 96_000, r.resampler.inputRateHz)
            assertEquals("the boundary was placed", 1, r.pending.size)
            assertTrue("the edit survives the commit and lands at the next boundary", r.coordinator.structuralConfigStale)
        } finally {
            r.scope.cancel()
        }
    }

    /**
     * TA1 (what tested): Calls the real engine edit door `setWideOutputTarget` on an engine under each of Bit Perfect,
     *   Source Matching and DSD Modulated, over the rig's real queue coordinator; then under Wide as the control.
     *   Requires the latch to stay clear under the first three and to be forced only under Wide.
     * TA2 (user-observable): A saved Wide choice (or a DAC attach seeding it) never changes how Bit Perfect, Source
     *   Matching or DSD Modulated play; those policies' next track is not rebuilt because of a setting they ignore.
     * TA3 (semantics): Second Coda I1 ("under every other policy an edit, DAC attach or seed touches no session state")
     *   and Wide Measure I1 (Wide is dormant outside Wide).
     */
    @Test
    fun `a wide edit forces the latch under wide only`() {
        val target = com.voxmachinaaudio.player.common.WideOutputTarget(96_000, 16)
        for (policy in listOf(
            com.voxmachinaaudio.player.common.FidelityPolicy.BIT_PERFECT,
            com.voxmachinaaudio.player.common.FidelityPolicy.SOURCE_MATCHING,
            com.voxmachinaaudio.player.common.FidelityPolicy.MODULATED_DSD,
        )) {
            val r = rig(Side.Pcm(44_100))
            try {
                engineOver(r, policy).setWideOutputTarget(target)
                assertFalse("$policy: the edit touches no session state", r.coordinator.structuralConfigStale)
            } finally {
                r.scope.cancel()
            }
        }
        val wide = rig(Side.Pcm(44_100))
        try {
            engineOver(wide, com.voxmachinaaudio.player.common.FidelityPolicy.WIDE).setWideOutputTarget(target)
            assertTrue("WIDE: the edit forces the latch", wide.coordinator.structuralConfigStale)
        } finally {
            wide.scope.cancel()
        }
    }

    /**
     * TA1 (what tested): Reads the bridge's policy-picker lock mirror (`isPrewarmActive`) and its synchronous controller
     *   read (`isPrewarmActiveNow`) before the arm, with the real swap armed, and with its boundary pending; then gives the
     *   bridge a real [PrewarmController] that is Building and reads the synchronous lock again, then after the controller
     *   is consumed. Requires "enabled" (false) in the first three states, "locked" (true) while Building, "enabled" after.
     * TA2 (user-observable): The policy picker and the queue-reorder control grey out only while the next track is being
     *   built; they are usable while the track is armed or its change is pending (an edit in those windows is deferred by
     *   the latch, not refused).
     * TA3 (semantics): Second Coda I1 ("`isPrewarmActive` reverts to prewarm-only for every policy"; the lock narrowing of
     *   P-B, Juris N-3) and queue.T11 / Law T4 (prewarm-window lock).
     */
    @Test
    fun `the policy picker lock covers the prewarm window only`() {
        val r = rig(Side.Pcm(44_100))
        val inc = incoming(Side.Pcm(96_000))
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val controller = PrewarmController(
            pipelineBuilder = { _, _ -> gate.await(); throw IllegalStateException("never completes") },
            currentGeneration = AtomicLong(0L),
        )
        val building = CoroutineScope(SupervisorJob() + kotlinx.coroutines.Dispatchers.Default)
        try {
            // Under WIDE specifically: the rite once locked the armed and pending windows under this policy alone.
            bridgeSet(r.bridge, "getActiveFidelityPolicy", { com.voxmachinaaudio.player.common.FidelityPolicy.WIDE })
            fun enabled() = !r.bridge.isPrewarmActive.value && !r.bridge.isPrewarmActiveNow()
            assertTrue("before the arm", enabled())
            invokeSwap(r, swapCommand(r, inc.payload))
            assertTrue(r.swappable.hasPendingSwap)
            assertTrue("armed swap", enabled())
            drive(r)
            assertEquals(1, r.pending.size)
            assertTrue("pending boundary", enabled())

            bridgeSet(r.bridge, "prewarmController", controller)
            building.launch {
                controller.beginPrewarm(r.reqB, 0L, ModulatedBuilderHarness.regime)
            }
            val deadline = System.nanoTime() + 5_000_000_000L
            while (!r.bridge.isPrewarmActiveNow() && System.nanoTime() < deadline) Thread.sleep(2)
            assertTrue("while the next track is Building, the synchronous read is locked", r.bridge.isPrewarmActiveNow())
            controller.consume()
            assertFalse("consumed", r.bridge.isPrewarmActiveNow())
        } finally {
            gate.completeExceptionally(IllegalStateException("test over"))
            building.cancel()
            r.scope.cancel()
        }
    }

    /**
     * TA1 (what tested): Arms and commits the real PCM drain-swap through `executeQueueSwapSource` with the pending list
     *   instrumented (a deque that records `Thread.holdsLock(queueLock)` at the push), reads to the boundary, and requires
     *   that the boundary was pushed under the ledger lock.
     * TA2 (user-observable): The player's list of pending track changes cannot be edited by a skip while a gapless change is
     *   being recorded; a skip at that instant leaves no phantom change behind, so the next change and seeks behave.
     * TA3 (semantics): Second Coda W12 / P-G: the placement's recheck, push and marker are one `queueLock` hold (the
     *   structural half of the cure whose cancel-injection case is above).
     */
    @Test
    fun `the boundary push is taken under the ledger lock`() {
        val r = rig(Side.Pcm(44_100))
        val inc = incoming(Side.Pcm(96_000))
        try {
            invokeSwap(r, swapCommand(r, inc.payload))
            drive(r)
            assertEquals(1, r.pending.size)
            assertEquals("the boundary was pushed under the ledger lock", true, (r.pending as LockProbeDeque).heldAtPush)
        } finally {
            r.scope.cancel()
        }
    }
}
