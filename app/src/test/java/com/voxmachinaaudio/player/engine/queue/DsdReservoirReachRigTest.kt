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
import com.voxmachinaaudio.player.audio.dsd.BufferedDsdPcmPipeline
import com.voxmachinaaudio.player.audio.dsd.DsdContinuationTicket
import com.voxmachinaaudio.player.audio.dsd.DsdJoinKey
import com.voxmachinaaudio.player.audio.dsd.primedDsdReader
import com.voxmachinaaudio.player.audio.dsd.JoinScale
import com.voxmachinaaudio.player.audio.dsd.JoinScene
import com.voxmachinaaudio.player.audio.dsd.BlockingDsdReader
import com.voxmachinaaudio.player.audio.dsd.awaitCondition
import com.voxmachinaaudio.player.audio.dsd.drainRingToLMin
import com.voxmachinaaudio.player.audio.dsd.consumeToEnd
import com.voxmachinaaudio.player.audio.dsd.wholeStreamOf
import com.voxmachinaaudio.player.audio.source.PcmFloatBuffer
import com.voxmachinaaudio.player.audio.source.PipelineDomain
import com.voxmachinaaudio.player.audio.source.SourceFormat
import com.voxmachinaaudio.player.common.FidelityPolicy
import com.voxmachinaaudio.player.engine.session.PacedStreamingSession
import com.voxmachinaaudio.player.engine.session.SessionPayload
import com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackRequest
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
import kotlin.coroutines.CoroutineContext

/**
 * Rite of the Unfolded Descent, G2-B cure contract item 1 (REACH) and its design (a)-(d): the RESERVOIR-DEPTH rig. The REAL [PlaybackQueueCoordinator] is driven through [QueueEvent.PacingUpdate]s at reservoir depth
 * (`emissionComplete`, `pipelineDepthFrames` from 30 s draining to 0 at a 100 ms tick, `isReservoirStrategy`), the REAL [QueueEventBridge] swap arms (`executeQueueSwapSource`, `executeQueueCommand` for
 * [QueueCommand.EndHold]) run over an Unsafe shell, and the REAL join-capable producer ([BufferedDsdPcmPipeline] + [com.voxmachinaaudio.player.audio.dsd.DsdJoinHost]) with its real ring, marker and consumer-side
 * swappable ([JoinScene]) holds track A at its end. The consumer is the test thread: it drains the ring to ZERO at once (the session far ahead of the listener), waits through the drain (the ticks), and re-enters
 * emission to read the verdict's result, as Phase 2 of the pacing loop does. The tick's `holdAwaitingVerdict` is derived from the live host exactly as `SessionLifecycleManager` derives it.
 *
 * DECLARED fakes (TA3): the Unsafe bridge and session shells (no Android Context, no USB; the session carries only the fields read); the prewarm BUILD (`buildDsdPrewarmPayload` needs a real file and an Android Context:
 * the rig makes the join-or-legacy decision with the SAME facts and conjunction the builder uses - the live host's key, `acceptsContinuation` and `floorReached` - whose text is pinned by `JoinRoutingSourceGrepTest`, and
 * hands the payload to the coordinator as `PrewarmUpdated(Ready)`); the legacy payload's pipeline (an unstarted-producer stand-in, as `WideSwapConformProductionPathTest`); the decimator and the byte readers
 * ([com.voxmachinaaudio.player.audio.dsd.JoinDecimator], [com.voxmachinaaudio.player.audio.dsd.ExtendableDsdReader]); the scale (a 1 kHz "output rate", L_min 250 frames, so prewarm threshold 2000 frames and
 * the drain floor 600 frames). The pacing LOOP itself (`PacedStreamingSession.start`, reservoir strategy) needs the native sink and is not run: its tolerance of the drain-length silence is an inline-session run, owed to the device (G8)
 *  and `DsdReservoirHoldTest` (the producer, 5.6 s) and `HeldVerdictSourceGrepTest` (the reservoir arm, structural). No native library; no peer code (L7).
 * Each test carries TA1 (the mechanical assertion), TA2 (what a listener loses), TA3 (the invariant it binds), per Doctrine/test_attestation_charter.md.
 */
class DsdReservoirReachRigTest {

    private val unsafe: Unsafe by lazy {
        Unsafe::class.java.getDeclaredField("theUnsafe").also { it.isAccessible = true }.get(null) as Unsafe
    }

    private fun bridgeSet(b: QueueEventBridge, name: String, value: Any?) {
        QueueEventBridge::class.java.getDeclaredField(name).also { it.isAccessible = true }.set(b, value)
    }

    private fun sessionSet(s: PacedStreamingSession, name: String, value: Any?) {
        PacedStreamingSession::class.java.getDeclaredField(name).also { it.isAccessible = true }.set(s, value)
    }

    private val rate = JoinScale.RATE
    private val promptFrames = 2_000L        // PREWARM_THRESHOLD_MS at 1 kHz
    private val floorFrames = PrewarmController.HOLD_END_FLOOR_MS * rate / 1000
    private val reservoirFrames = 30_000L    // native's reservoir target fill, min(30000 ms, capacity_ms / 2) at its 60 s default (usb_iso_transport.cpp), at 1 kHz
    private val lenA = 6_000                         // bytes per channel: A is long enough to be past its join floor (trim + one chunk = 2_059 frames)
    private val framesA = lenA / JoinScale.BPF       // N_A = 3_000
    private val tail = JoinScale.TRIM

    /** A stand-in for a decoded legacy track: [frames] frames of deterministic samples, exhausted when read out. */
    private class FramesSource(private val frames: Int, override val sampleRateHz: Int) : PcmFloatSource {
        override val channelCount = 2
        override val sourceBitDepth = 32
        private var position = 0
        override val isExhausted: Boolean get() = position >= frames
        override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int {
            val n = minOf(requestedFrames, frames - position)
            for (i in 0 until n * 2) target[i] = 1000f + position * 2 + i
            position += n
            return n
        }
        override fun close() = Unit
    }

    private class Rig(
        val scene: JoinScene,
        val bridge: QueueEventBridge,
        val session: PacedStreamingSession,
        val coordinator: PlaybackQueueCoordinator,
        val manager: QueueManager,
        val reqA: OneFilePlaybackRequest,
        val reqB: OneFilePlaybackRequest?,
        val scope: CoroutineScope,
    ) {
        /** The depth (frames) of every tick that produced a BeginPrewarm / an EndHold. */
        val prewarmDepths = ArrayList<Long>()
        val endHoldDepths = ArrayList<Long>()
        /** EndHolds commanded after a ticket was staged: they belong to B, the live track of the same pipeline once it has crossed (in the rig B is seconds long; in the field minutes). */
        val endHoldAfterJoin = ArrayList<Long>()
        /** What the prewarm built: "join" or "legacy" or "failed" per BeginPrewarm. */
        val decisions = ArrayList<String>()
        /** The decimator's flush count at the instant each prewarm was begun. */
        val flushesAtPrewarm = ArrayList<Int>()
        val ticketsStaged = ArrayList<DsdContinuationTicket>()
        var commits = 0
        /** The reader of the last join-form payload the prewarm built (for the leak and ownership assertions). */
        var lastJoinReader: com.voxmachinaaudio.player.audio.dsd.ExtendableDsdReader? = null
    }

    private fun request(name: String, id: Long) = OneFilePlaybackRequest(id = id, uriString = "file:///$name.dsf", displayName = name)

    private fun rig(withNext: Boolean = true, declared: Boolean = false): Rig {
        val reqA = request("a", 1)
        val reqB = if (withNext) request("b", 2) else null
        val manager = QueueManager(listOfNotNull(reqA, reqB))
        val coordinator = PlaybackQueueCoordinator(manager)
        PlaybackQueueCoordinator::class.java.getDeclaredField("_sessionActive").also { it.isAccessible = true }.set(coordinator, true)
        val scene = JoinScene(lenA = lenA, capacity = 6_000, declaredNoSuccessor = declared)

        val session = unsafe.allocateInstance(PacedStreamingSession::class.java) as PacedStreamingSession
        sessionSet(session, "_targetFrames", AtomicLong(framesA.toLong()))
        sessionSet(session, "_framesEmitted", AtomicLong(0L))
        sessionSet(session, "_currentTrackGeneration", AtomicLong(0L))
        sessionSet(session, "_t14Request", AtomicReference<Any?>(null))
        sessionSet(session, "_drainSwapPending", AtomicBoolean(false))
        sessionSet(session, "drainCommits", AtomicLong(0L))
        sessionSet(session, "pipelineDomain", PipelineDomain.FLOAT32)

        val publisher = EngineDiagnosticsPublisher()
        val scope = CoroutineScope(SupervisorJob())
        val b = ModulatedBuilderHarness.wideAutoShell()
        bridgeSet(b, "scope", scope)
        bridgeSet(b, "queueManager", manager)
        bridgeSet(b, "queueCoordinator", coordinator)
        bridgeSet(b, "queueLock", Any())
        bridgeSet(b, "passagePublishLock", Any())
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
        bridgeSet(b, "diagnosticsPublisher", publisher)
        bridgeSet(b, "getActiveSession", { session })
        bridgeSet(b, "getActiveSwappableSource", { scene.sw })
        bridgeSet(b, "getSessionResampler", { null as com.voxmachinaaudio.player.audio.source.HotSwappableResamplerSource? })
        bridgeSet(b, "getActiveSessionSpec", { null as com.voxmachinaaudio.player.audio.StreamSpec? })
        bridgeSet(b, "getCurrentSpec", { null as com.voxmachinaaudio.player.audio.StreamSpec? })
        bridgeSet(b, "getActiveFidelityPolicy", { FidelityPolicy.WIDE })
        bridgeSet(b, "getCurrentRegimeSelection", { null as com.voxmachinaaudio.player.engine.regime.RegimeSelection? })
        bridgeSet(b, "setCurrentRegimeSelection", { _: com.voxmachinaaudio.player.engine.regime.RegimeSelection? -> })
        bridgeSet(b, "getActiveSessionPipeline", { null as com.voxmachinaaudio.player.audio.source.BufferedSourcePipeline.Pipeline? })
        bridgeSet(b, "setActiveSessionPipeline", { _: com.voxmachinaaudio.player.audio.source.BufferedSourcePipeline.Pipeline? -> })
        bridgeSet(b, "getActiveDsdPcmPipeline", { scene.pipeline })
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
        return Rig(scene, b, session, coordinator, manager, reqA, reqB, scope)
    }

    private fun execute(r: Rig, command: QueueCommand) {
        val m = QueueEventBridge::class.java.getDeclaredMethod("executeQueueCommand", QueueCommand::class.java).also { it.isAccessible = true }
        try { m.invoke(r.bridge, command) } catch (e: java.lang.reflect.InvocationTargetException) { throw e.targetException }
    }

    private fun legacyPayload(frames: Int): SessionPayload.DsdPcmFloatPayload {
        val src = FramesSource(frames, rate)
        val pipeline = BufferedDsdPcmPipeline.Pipeline(
            source = src, producerThread = Thread { }, readyLatch = CountDownLatch(1), stopFlag = AtomicBoolean(false),
            upstream = src, buffer = PcmFloatBuffer(2, 1024),
        )
        return SessionPayload.DsdPcmFloatPayload(pipeline, SourceFormat(rate, 2, 32), frames.toLong())
    }

    /**
     * The bridge's BeginPrewarm, modelled at its seam: the prewarm BUILD is the one declared fake. The join-or-legacy decision uses the live host's own facts, the conjunction `buildDsdPrewarmPayload` uses (key,
     * `acceptsContinuation`, `floorReached`). [outcome]: "auto" (join if the facts allow, else legacy), "legacy" (a format or regime break: legacy by the builder's other conjuncts), "failed" (the build throws).
     * The result goes to the coordinator as PrewarmUpdated(Ready or Failed); its SwapSource is executed by the REAL bridge.
     */
    private fun beginPrewarm(r: Rig, begin: QueueCommand.BeginPrewarm, depth: Long, outcome: String) {
        r.prewarmDepths.add(depth)
        r.flushesAtPrewarm.add(r.scene.dec.flushBegins)
        val host = r.scene.host
        val context: PrewarmContext = when {
            outcome == "failed" -> {
                r.decisions.add("failed")
                PrewarmContext.Failed(begin.request, "scripted build failure", begin.generation, begin.targetEntryId)
            }
            else -> {
                val joinable = outcome == "joinForced" || (outcome == "auto" && host.key == DsdJoinKey(r.scene.crossing.dsdRateHz, JoinScale.CH) &&
                    host.acceptsContinuation && host.floorReached)
                val payload: SessionPayload = if (joinable) {
                    // As the prewarm builds it: the incoming reader's first chunk is pre-read here, on the prewarm's (test) thread.
                    val raw = r.scene.bReader().also { r.lastJoinReader = it }
                    SessionPayload.DsdJoinPayload(
                        reader = requireNotNull(primedDsdReader(raw)), joinKey = host.key, format = SourceFormat(rate, JoinScale.CH, 32),
                        durationMs = 500L, targetFrames = 500L, dsdiffChannelOrderWitnessed = false,
                    )
                } else legacyPayload(500)
                r.decisions.add(if (joinable) "join" else "legacy")
                PrewarmContext.Ready(
                    request = begin.request, payload = payload, regime = null, feasibility = TransitionFeasibility.SAME_RENDER_REGIME,
                    generation = begin.generation, targetFrames = 500L, targetEntryId = begin.targetEntryId,
                )
            }
        }
        for (c in r.coordinator.onEvent(QueueEvent.PrewarmUpdated(context))) {
            if (c is QueueCommand.SwapSource) execute(r, c)
        }
        // A ticket staged primed crosses at once when the ring is drained, leaving the host's slot before this line reads it; the consumer-side swappable keeps it until the commit (nothing reads the ring during the ticks).
        val staged = r.scene.host.staged() ?: run {
            val f = com.voxmachinaaudio.player.audio.source.SwappablePcmSource::class.java.getDeclaredField("ticket").also { it.isAccessible = true }
            f.get(r.scene.sw) as DsdContinuationTicket?
        }
        if (staged != null && r.ticketsStaged.none { it === staged }) r.ticketsStaged.add(staged)
    }

    /**
     * One pacing tick of the reservoir session, as `SessionLifecycleManager` publishes it: `holdAwaitingVerdict` derived LIVE from the host, the coordinator's commands executed (BeginPrewarm at the seam above, the rest by
     * the real bridge). Returns the commands the coordinator answered.
     */
    private fun tick(r: Rig, depth: Long, reservoir: Boolean = true, emissionComplete: Boolean = true, emitted: Long = 2_990L, outcome: String = "auto"): List<QueueCommand> {
        val update = QueueEvent.PacingUpdate(
            framesEmitted = emitted, targetFrames = framesA.toLong(), outputSampleRateHz = rate, pipelineDepthFrames = depth,
            isReservoirStrategy = reservoir, emissionComplete = emissionComplete, pendingTransitionCount = 0,
            holdAwaitingVerdict = r.scene.host.isAwaitingVerdict,
        )
        val commands = r.coordinator.onEvent(update)
        for (c in commands) when (c) {
            is QueueCommand.BeginPrewarm -> beginPrewarm(r, c, depth, outcome)
            is QueueCommand.EndHold -> { if (r.ticketsStaged.isEmpty()) r.endHoldDepths.add(depth) else r.endHoldAfterJoin.add(depth); execute(r, c) }
            is QueueCommand.SwapSource -> execute(r, c)
            else -> Unit
        }
        return commands
    }

    /** Emission far ahead of the listener: reads the whole ring down to zero once the HOLD began. */
    private fun drainToZero(r: Rig): FloatArray {
        awaitCondition("the HOLD began with A's frames in the ring") { r.scene.source.isHolding && r.scene.pipeline.buffer.availableFrames > 0 }
        val n = r.scene.pipeline.buffer.availableFrames
        val buf = FloatArray(n * JoinScale.CH)
        assertEquals(n, r.scene.sw.readInterleaved(buf, n))
        return buf
    }

    private fun teardown(r: Rig) {
        r.scene.close()
        r.scope.cancel()
    }

    private fun drainTicks(r: Rig, from: Long, downTo: Long, step: Long = 100L, outcome: String = "auto", each: (Long, List<QueueCommand>) -> Unit = { _, _ -> }) {
        var depth = from
        while (depth >= downTo) {
            val commands = tick(r, depth, outcome = outcome)
            each(depth, commands)
            Thread.sleep(1)
            depth -= step
        }
    }

    // TA1: THE REACH, end to end on a reservoir transport (a queue session: the host awaits its verdict). A is held at its end with its frames drained to ZERO; the coordinator is fed 300 ticks of `emissionComplete`, `pipelineDepthFrames` 30_000 down
    //      to 100 frames (30 s draining at a 100 ms tick). Asserts: (1) through every tick with depth > 2000 the coordinator commands NOTHING (no BeginPrewarm, no EndHold), the source still HOLDs, the host still awaits the
    //      verdict and still accepts a continuation, nothing was flushed; (2) EXACTLY ONE BeginPrewarm, at the tick of depth 2000 (the late prewarm: audible remaining, `PREWARM_THRESHOLD_MS`), and the facts at that tick
    //      make the JOIN form (decisions == [join], zero flushes before it); (3) the REAL bridge swap arm stages the ticket (swappable first, host second), the producer primes and CROSSES at once (the ring is at 0
    //      <= L_min), and from that tick the host no longer awaits, so NO EndHold is ever commanded through the rest of the drain; (4) the consumer re-entering emission commits at EXACTLY N_A = 600 frames, the pointer of the
    //      queue moved onto B, one drain commit was counted on the session, and the stream read across the join equals, sample for sample, the one-stream decimation of A+B; the decimator was never reset, flushed once.
    // TA2: on a DAC with a deep buffer (most USB DACs in asynchronous mode), two tracks of an album in the same DSD format still follow one another without a gap, a click or a restart of the filter, even though the
    //      player read the whole of the first track half a minute before the listener heard its end.
    // TA3: the Scrutator's P0 of the G2-B Veritas (the join unreachable on reservoir DACs); the cure contract 11.11 item 1 and design (a) CROSS, (b) the verdict sources, (d) the proof ("a reservoir-depth JVM rig through
    //      PacingUpdates"); contract 11.10 item 3 (N_A exact) and item 5 (cross at L_min).
    @Test
    fun `at reservoir depth the late prewarm still joins and no verdict is commanded`() {
        val r = rig()
        r.scene.start()
        try {
            val head = ArrayList<Float>()
            for (v in drainToZero(r)) head.add(v)
            val emitted = head.size / JoinScale.CH
            sessionSet(r.session, "emissionComplete", true)
            drainTicks(r, reservoirFrames, 100) { depth, commands ->
                if (depth > promptFrames) {
                    assertTrue("depth $depth: nothing is commanded before the prewarm window", commands.none { it is QueueCommand.BeginPrewarm || it is QueueCommand.EndHold })
                    assertTrue("depth $depth: the source still holds", r.scene.source.isHolding)
                    assertTrue("depth $depth: the host still awaits", r.scene.host.isAwaitingVerdict)
                    assertTrue(r.scene.host.acceptsContinuation)
                    assertEquals("depth $depth: nothing flushed", 0, r.scene.dec.flushBegins)
                }
            }
            assertEquals("one late prewarm, at the 2 s window", listOf(promptFrames), r.prewarmDepths)
            assertEquals(listOf("join"), r.decisions)
            assertEquals("the host had flushed nothing when the prewarm began", listOf(0), r.flushesAtPrewarm)
            assertTrue("no EndHold was ever commanded: ${r.endHoldDepths}", r.endHoldDepths.isEmpty())
            val ticket = r.ticketsStaged.single()
            awaitCondition("the staged ticket crossed") { ticket.isCrossed }
            r.scene.host.declareNoSuccessor()  // B is the live track now; the bridge ends its hold (idempotent with any derived EndHold)

            var consumed = emitted.toLong()
            var committedAt = -1L
            val rest = consumeToEnd(r.scene.sw) { frames ->
                consumed = emitted + frames
                if (committedAt < 0 && r.manager.currentTrack() === r.reqB) committedAt = consumed
            }
            val got = (head + rest.toList()).toFloatArray()
            assertTrue("the queue pointer moved onto B at the commit", r.manager.currentTrack() === r.reqB)
            assertEquals("the commit landed once on the session", 1L, sessionDrainCommits(r))
            assertTrue("the commit landed at or after N_A", committedAt >= framesA)
            assertArrayEquals("the join differs from the one stream decimation of A+B", wholeStreamOf(lenA + JoinScale.LEN_B), got, 0f)
            assertEquals(0, r.scene.dec.resets)
            assertEquals(1, r.scene.dec.flushBegins)
        } finally {
            teardown(r)
        }
    }

    private fun sessionDrainCommits(r: Rig): Long =
        (PacedStreamingSession::class.java.getDeclaredField("drainCommits").also { it.isAccessible = true }.get(r.session) as AtomicLong).get()

    // TA1: reservoir, NO NEXT TRACK (a one-track queue). No prewarm is ever begun. The coordinator derives the END from the tick: through every tick with depth > 600 (the drain floor, `HOLD_END_FLOOR_MS`) it commands
    //      nothing and A stays held with nothing flushed; at the FIRST tick with depth <= 600 it commands exactly one EndHold; the real bridge executes it (`declareLiveDsdNoSuccessor`), and from then the host no longer
    //      awaits so no second EndHold is commanded. The producer flushes at once; the consumer re-entering emission reads exactly the 10 frames A still owed and then the end of stream: N_A = 600 frames in all, equal
    //      sample for sample to the never-held stream of A (no cut-off, nothing repeated). The EndHold came with the reservoir still sounding (depth 600 >= the owed tail's 10 frames by a wide margin).
    // TA2: the last track of the queue on a deep-buffer DAC plays to its very last sample; it is not cut half a second early, and the player does not wait forever for a successor that does not exist.
    // TA3: cure contract 11.11 item 1 (the declaration at the bridge points that know no continuation will come; "no next track") and design (b) (a derived END from the coordinator's pacing tick, "raised while the
    //      reservoir still sounds"), (d) END-tail-emitted pin; the Regent's "Any content cut-off is a no-go".
    @Test
    fun `at reservoir depth with no next track the derived end flushes the owed tail whole`() {
        val r = rig(withNext = false)
        r.scene.start()
        try {
            val head = ArrayList<Float>()
            for (v in drainToZero(r)) head.add(v)
            sessionSet(r.session, "emissionComplete", true)
            drainTicks(r, reservoirFrames, 100) { depth, commands ->
                if (depth > floorFrames) {
                    assertTrue("depth $depth: nothing is commanded above the floor", commands.isEmpty() || commands.none { it is QueueCommand.EndHold || it is QueueCommand.BeginPrewarm })
                    assertEquals("depth $depth: nothing flushed above the floor", 0, r.scene.dec.flushBegins)
                    assertTrue(r.scene.source.isHolding)
                }
            }
            assertTrue("no prewarm without a next track", r.prewarmDepths.isEmpty())
            assertEquals("exactly one EndHold, at the first tick at or below the floor", listOf(floorFrames), r.endHoldDepths)
            awaitCondition("the hold ended in a flush") { r.scene.dec.flushBegins == 1 }
            assertFalse(r.scene.host.acceptsContinuation)
            val rest = consumeToEnd(r.scene.sw)
            assertEquals("the owed tail is exactly the filter's leading trim", tail, rest.size / JoinScale.CH)
            val all = (head + rest.toList()).toFloatArray()
            assertEquals("N_A frames in all", framesA, all.size / JoinScale.CH)
            assertArrayEquals("A whole, equal to the never-held stream", wholeStreamOf(lenA), all, 0f)
            assertTrue(r.scene.sw.isExhausted)
        } finally {
            teardown(r)
        }
    }

    // TA1: reservoir, the late prewarm FAILS (the build throws: a missing file, a refused open). The coordinator receives PrewarmUpdated(Failed); nothing is staged and the host keeps awaiting; the derived END is
    //      commanded at the floor (depth 600) and not before; the hold flushes and A plays whole (the same assertions as the no-next case). The next track then cold-starts the ordinary way (the coordinator's Failed path).
    // TA2: a next track that cannot be opened never costs the previous track a sample on a deep-buffer DAC.
    // TA3: cure contract 11.11 item 1 ("a cancelled or withdrawn prewarm" and a failed one are points where no continuation will come) and design (b).
    @Test
    fun `at reservoir depth a failed prewarm leaves the hold awaiting until the derived end`() {
        val r = rig()
        r.scene.start()
        try {
            val head = ArrayList<Float>()
            for (v in drainToZero(r)) head.add(v)
            sessionSet(r.session, "emissionComplete", true)
            drainTicks(r, reservoirFrames, 100, outcome = "failed") { depth, commands ->
                if (depth > floorFrames) assertTrue("depth $depth: no EndHold above the floor", commands.none { it is QueueCommand.EndHold })
            }
            assertEquals(listOf("failed"), r.decisions)
            assertTrue("nothing was staged", r.ticketsStaged.isEmpty())
            assertEquals("the derived END at the floor", listOf(floorFrames), r.endHoldDepths)
            awaitCondition("the hold ended in a flush") { r.scene.dec.flushBegins == 1 }
            val rest = consumeToEnd(r.scene.sw)
            assertArrayEquals("A whole", wholeStreamOf(lenA), (head + rest.toList()).toFloatArray(), 0f)
        } finally {
            teardown(r)
        }
    }

    // TA1: reservoir, a LEGACY payload is chosen at the late prewarm (a format or regime break: legacy by the builder's other conjuncts). The REAL bridge's legacy swap arm stages the swap and declares the verdict
    //      (`declareLiveDsdNoSuccessor`): the hold ENDS in a flush at the prewarm tick (depth 2000 - 1400 ms before the floor), flushBegins is 1 within the deadline, NO EndHold is ever commanded, no ticket was ever staged,
    //      and the consumer re-entering emission reads A's owed 10 frames and then the legacy track commits (the queue pointer moves onto B): A whole, then B.
    // TA2: when the next track is in another format, the last of the previous track is still heard whole, and the next begins the ordinary way.
    // TA3: cure contract 11.11 item 1 ("a legacy payload built or chosen") and design (b) ("the bridge's legacy-swap arm (`prepareSwap` over a holding pipeline means END)").
    @Test
    fun `at reservoir depth a legacy payload ends the hold at the prewarm and plays A whole`() {
        val r = rig()
        r.scene.start()
        try {
            val head = ArrayList<Float>()
            for (v in drainToZero(r)) head.add(v)
            sessionSet(r.session, "emissionComplete", true)
            drainTicks(r, reservoirFrames, 100, outcome = "legacy")
            assertEquals(listOf("legacy"), r.decisions)
            assertEquals(listOf(promptFrames), r.prewarmDepths)
            assertTrue("no EndHold: the legacy swap declared the verdict itself", r.endHoldDepths.isEmpty())
            assertTrue("no ticket was staged", r.ticketsStaged.isEmpty())
            awaitCondition("the hold ended in a flush at the prewarm") { r.scene.dec.flushBegins == 1 }
            val rest = consumeToEnd(r.scene.sw)
            val aTail = rest.copyOf(tail * JoinScale.CH)
            val aWhole = wholeStreamOf(lenA)
            assertArrayEquals("A's owed tail", aWhole.copyOfRange(aWhole.size - tail * JoinScale.CH, aWhole.size), aTail, 0f)
            assertEquals("A's frames in the ring plus the tail are N_A", framesA, head.size / JoinScale.CH + tail)
            assertTrue("then the legacy track committed (the pointer moved onto B)", r.manager.currentTrack() === r.reqB)
        } finally {
            teardown(r)
        }
    }

    // TA1: THE PRIMED TICKET IS NOT KILLED BY THE END. Reservoir, no next track in the queue, A held with the ring at 2_990 frames (above L_min, so the primed ticket waits uncrossed). A normal ticket is staged and
    //      primes. Asserts: the host does NOT await (a verdict is in flight); a tick at depth 600 (the floor) commands NO EndHold; an EndHold delivered to the bridge anyway (a stale tick that saw the host awaiting
    //      a moment before) is a no-op: the ticket stays primed and uncrossed, the host still accepts a continuation, nothing flushed after 150 ms, B's reader unclosed. The consumer then drains to L_min, the
    //      ticket crosses, and the stream read across the join equals, sample for sample, the one-stream decimation of A+B (the join was not lost to the END). POSITIVE CONTROL: the previous test, where the same EndHold
    //      kills an UNPRIMED ticket.
    // TA2: when the next track is ready at the instant the player's timer says "no successor", the two tracks still join: the late end verdict does not cost the gapless hand-over.
    // TA3: 11.12 item 1 ("The derived END yields only to a PRIMED live ticket", Logis F4).
    @Test
    fun `a primed ticket is not killed by a stale end verdict and still crosses`() {
        val r = rig(withNext = false)
        r.scene.start()
        try {
            awaitCondition("the HOLD began") { r.scene.source.isHolding && r.scene.pipeline.buffer.availableFrames > JoinScale.L_MIN_FRAMES }
            sessionSet(r.session, "emissionComplete", true)
            val b = r.scene.bReader()
            val ticket = r.scene.ticket(b)
            assertTrue(r.scene.stage(ticket))
            assertFalse("a staged (primed) ticket is a verdict in flight", r.scene.host.isAwaitingVerdict)
            val commands = tick(r, floorFrames)
            assertTrue("no EndHold while a primed ticket is staged", commands.none { it is QueueCommand.EndHold })
            execute(r, QueueCommand.EndHold)   // a stale tick's command
            Thread.sleep(150)
            assertTrue(ticket.isLive && !ticket.isCrossed)
            assertTrue(r.scene.host.acceptsContinuation)
            assertEquals(0, r.scene.dec.flushBegins)
            assertEquals(0, b.closeCount)
            val head = ArrayList<Float>()
            drainRingToLMin(r.scene, head)
            awaitCondition("the crossing") { ticket.isCrossed }
            r.scene.host.declareNoSuccessor()   // B would hold at its own end
            for (v in consumeToEnd(r.scene.sw)) head.add(v)
            assertArrayEquals("the join equals the one stream decimation", wholeStreamOf(lenA + JoinScale.LEN_B), head.toFloatArray(), 0f)
        } finally {
            teardown(r)
        }
    }

    // TA1: the LATE STAGE IS LEGACY. The host has ENDED its hold (a host built declared no-successor: its HOLD ended at once, the producer flushed), and a join-form payload still arrives (the prewarm built it a moment before the host closed; here
    //      forced). Through the REAL bridge swap arm: the swappable accepts the request, the host REFUSES the ticket (it is closed), the swappable's request is withdrawn WITHOUT closing the reader, and the arm goes on to
    //      build the LEGACY handle over the same reader (`buildLegacyDsdPcmPayload`) - it is never released to a cold start. The legacy builder constructs a hold-permitted DsdToPcmSource whose default decimator is the
    //      native bridge, which a plain JVM cannot load: the arm's call to the builder is therefore observed as the thrown error whose stack passes through `buildLegacyDsdPcmPayload` (an arm that merely released the payload
    //      would return normally and the assertion on the throw would fail). After it: nothing is pending on the swappable, no ticket was ever staged on the host, and the join reader was closed exactly once (by the
    //      builder's failure path, not also by a release). POSITIVE CONTROL: the same forced payload against a queue-session host that still accepts is STAGED (no throw, a ticket on the host, the reader unclosed).
    // TA2: a gapless hand-over that arrives a moment too late is not lost to a gap: the next track still follows the previous one through its own filter, the ordinary way, instead of starting cold after a silence.
    // TA3: cure contract 11.11 item 2 ("Late stage is legacy ... never released to a cold start") and contract 11.10 item 7 ("a stage-time fallback").
    @Test
    fun `a late stage refused at the host builds the legacy handle and is never released to a cold start`() {
        val closed = rig(declared = true)   // a host that refuses staging: built declared no-successor, its HOLD ended at once
        closed.scene.start()
        try {
            sessionSet(closed.session, "emissionComplete", true)
            awaitCondition("the declared end") { closed.scene.host.isClosed }
            val thrown = runCatching { tick(closed, promptFrames, outcome = "joinForced") }.exceptionOrNull()
            assertTrue("the arm did not simply return: it went on to build something", thrown != null)
            assertTrue(
                "the build that was reached is the legacy handle: ${thrown?.stackTrace?.take(6)?.joinToString { it.methodName }}",
                thrown!!.stackTrace.any { it.methodName.contains("buildLegacyDsdPcmPayload") },
            )
            assertFalse("the swappable's request was withdrawn", closed.scene.sw.hasPendingSwap)
            assertNull("no ticket was ever staged on the host", closed.scene.host.staged())
            assertEquals("the join reader was closed exactly once", 1, closed.lastJoinReader!!.closeCount)
        } finally {
            teardown(closed)
        }

        val open = rig()
        open.scene.start()
        try {
            drainToZero(open)
            sessionSet(open.session, "emissionComplete", true)
            tick(open, promptFrames, outcome = "joinForced")
            assertEquals("control: a host that accepts takes the ticket", 1, open.ticketsStaged.size)
            assertEquals("control: the reader is unclosed", 0, open.lastJoinReader!!.closeCount)
        } finally {
            teardown(open)
        }
    }

    private fun hostGate(r: Rig): Any =
        com.voxmachinaaudio.player.audio.dsd.DsdJoinHost::class.java.getDeclaredField("gate").also { it.isAccessible = true }.get(r.scene.host)

    // TA1: F-AUG-1 ("Lock both steps"), through the REAL bridge swap arm. A queue host is vetoed by a seek (`vetoForSeek`: the host will refuse the ticket), the test thread HOLDS the host's gate, and the arm runs on thread T with a forced
    //      join payload: T stages the swappable's request (step 1) and blocks at the host's stage (step 2, which takes the gate). The seek's other half, `sw.cancelContinuation()` (closeReader = true), is then run on thread C. The placement is by
    //      thread state, not by time: T BLOCKED (at the gate, so step 1 is done) and C settled as BLOCKED or TERMINATED. Asserts: (1) at that point C is BLOCKED (the arm holds the swappable's commit exclusion across both steps, so the seek's cancel
    //      waits) and B's reader is NOT closed; (2) after the gate is released T finishes the refusal (withdraws the ticket it still owns) and goes on to the LEGACY build (stack passes through `buildLegacyDsdPcmPayload`), C finishes after it;
    //      (3) nothing is pending on the swappable, no ticket ever reached the host, and the reader was closed EXACTLY ONCE, by the builder's own failure path (before the cure the seek's cancel also closed it: twice, and the legacy
    //      build ran over a closed reader). The pre-cure interleaving is shown to close the reader by the negative control in `DsdJoinStageExclusionTest`; reverting the bridge's exclusion turns assertion (1) red here.
    // TA2: a listener who taps a seek while the next track of the same DSD format is being staged for the gapless hand-over never hears about 12 ms of the next track and then a silent skip of it; the next track starts whole, through the
    //      ordinary path.
    // TA3: the Regent's ruling "Lock both steps" (11.22 item 1: stageContinuation, liveJoin.stage and the refusal withdrawal run inside one `swappable.withCommitExcluded`); contract 11.11 item 2 (a refused late stage builds the legacy
    //      handle over a reader that is intact). DECLARED fakes as this class: the prewarm build, the Unsafe shells, the byte readers; the legacy builder's native decimator is not loadable, observed as the throw through the builder.
    @Test
    fun `a seeks cancel cannot land between the two stage steps and the refused stage keeps its reader whole`() {
        val r = rig()
        r.scene.start()
        try {
            sessionSet(r.session, "emissionComplete", true)
            r.scene.host.vetoForSeek()   // the seek's first half: the host will refuse the ticket
            val thrown = AtomicReference<Throwable?>(null)
            val armThread = Thread({ thrown.set(runCatching { tick(r, promptFrames, outcome = "joinForced") }.exceptionOrNull()) }, "arm")
            var cancelResult: Boolean? = null
            val cancelThread = Thread({ cancelResult = r.scene.sw.cancelContinuation() }, "seek-cancel")
            synchronized(hostGate(r)) {
                armThread.start()
                awaitCondition("the arm reached the host stage (step 1 done, step 2 waiting at the gate)") { armThread.state == Thread.State.BLOCKED }
                cancelThread.start()
                awaitCondition("the seek's cancel either completed or is waiting") {
                    cancelThread.state == Thread.State.BLOCKED || cancelThread.state == Thread.State.TERMINATED
                }
                assertEquals("the seek's cancel is held off by the arm's commit exclusion", Thread.State.BLOCKED, cancelThread.state)
                assertEquals("B's reader is not closed between the two steps", 0, r.lastJoinReader!!.closeCount)
            }
            armThread.join(10_000)
            cancelThread.join(10_000)
            assertFalse("the arm finished", armThread.isAlive)
            assertFalse("the seek's cancel finished", cancelThread.isAlive)
            val error = thrown.get()
            assertTrue("the refusal went on to build the legacy handle: $error", error != null && error.stackTrace.any { it.methodName.contains("buildLegacyDsdPcmPayload") })
            assertEquals("the seek's cancel found nothing left to cancel", true, cancelResult)
            assertFalse("the withdrawal cleared the swappable", r.scene.sw.hasPendingSwap)
            assertNull("no ticket reached the host", r.scene.host.staged())
            assertEquals("the reader was closed once, by the builder's failure path alone", 1, r.lastJoinReader!!.closeCount)
        } finally {
            teardown(r)
        }
    }

    // TA1: F-AUG-2 ("Restart A cold"), the bridge accessor `seekRequiresColdRestart()` on the real bridge over the real swappables. (1) Nothing staged, nothing committing: false and no side effect. (2) An UNCROSSED staged join ticket: false, and
    //      the call itself cancelled it (reader closed once, nothing pending): the decision and the cancel are one step. (3) A CROSSED ticket (the ring drained to L_min): true, and the ticket is KEPT (not cancelled, reader unclosed, still
    //      crossed). (4) An ORDINARY deferred swap, staged and UNCOMMITTED (cure 6, "Withdraw inside the hold"): false AND withdrawn by the accessor itself (nothing pending); a pacing read after it commits nothing (the callback never fires), with a POSITIVE CONTROL that the same staging without the accessor does commit on a pacing read; then the commit callback held on a pacing thread (no ticket at all, so only the in-flight half can answer): true while held, false once the callback returned.
    // TA2: a listener who seeks at the very instant the next track's swap is being committed, or its gapless join has crossed, has the current track restarted at the chosen place instead of a seek that lands on the next track's bytes and cuts its head.
    // TA3: the Regent's ruling "Restart A cold" (11.22 item 2: "commit in flight, or cancel refused" decided atomically under the commit exclusion; the same gap exists on the ordinary deferred swaps). The route in `PlaybackEngine.seekTo` is
    //      `JoinRoutingSourceGrepTest` (structural: the engine is not constructible here).
    @Test
    fun `the seek's cold restart decision is atomic over a staged ticket a crossed ticket and a commit in flight`() {
        val r = rig()
        r.scene.start()
        try {
            assertFalse("nothing staged, nothing committing", r.bridge.seekRequiresColdRestart())

            val b1 = r.scene.bReader()
            val t1 = r.scene.ticket(b1)
            assertTrue(r.scene.stage(t1))
            assertFalse("an uncrossed ticket does not force the cold restart", r.bridge.seekRequiresColdRestart())
            assertFalse("the call cancelled it", r.scene.sw.hasPendingSwap)
            assertEquals("and closed its reader once", 1, b1.closeCount)

            val b2 = r.scene.bReader()
            val t2 = r.scene.ticket(b2)
            assertTrue(r.scene.stage(t2))
            drainRingToLMin(r.scene)
            awaitCondition("the crossing") { t2.isCrossed }
            assertTrue("a crossed ticket forces the cold restart", r.bridge.seekRequiresColdRestart())
            assertTrue("and is KEPT", t2.isCrossed && r.scene.sw.isJoinCrossed)
            assertEquals("its reader is not closed", 0, b2.closeCount)
        } finally {
            teardown(r)
        }

        val c = rig()
        c.scene.start()
        try {
            val swappable = com.voxmachinaaudio.player.audio.source.SwappablePcmSource(FramesSource(0, rate))
            bridgeSet(c.bridge, "getActiveSwappableSource", { swappable })
            val inside = CountDownLatch(1)
            val release = CountDownLatch(1)
            assertTrue(swappable.prepareSwap(FramesSource(500, rate), 500L, 0L, { 0L }, onSwapCommitted = { inside.countDown(); release.await(10, java.util.concurrent.TimeUnit.SECONDS) }))
            // Cure 6 ("Withdraw inside the hold"): a staged but UNCOMMITTED ordinary swap is not a commit in flight, and the accessor WITHDRAWS it in the same hold.
            assertFalse("a staged but uncommitted ordinary swap is not a commit in flight", c.bridge.seekRequiresColdRestart())
            assertFalse("the accessor withdrew the plain staged swap in the same hold", swappable.hasPendingSwap)
            // The deterministic interleaving: the accessor has returned, THEN a pacing read runs. No commit lands: the callback never fires.
            swappable.readInterleaved(FloatArray(8), 4)
            assertEquals("a pacing read after the accessor commits nothing (the callback never fired)", 1L, inside.count)
            assertFalse("and nothing is pending", swappable.hasPendingSwap)
            // POSITIVE CONTROL: the same staging WITHOUT the accessor commits on a pacing read (the callback fires and is held), so the rig can see a commit and the silence above is the withdrawal's.
            assertTrue(swappable.prepareSwap(FramesSource(500, rate), 500L, 0L, { 0L }, onSwapCommitted = { inside.countDown(); release.await(10, java.util.concurrent.TimeUnit.SECONDS) }))
            val pacing = Thread { swappable.readInterleaved(FloatArray(8), 4) }.also { it.start() }
            assertTrue("control: without the accessor the pacing read commits", inside.await(5, java.util.concurrent.TimeUnit.SECONDS))
            assertTrue("the commit decision is taken and its callback has not returned", c.bridge.seekRequiresColdRestart())
            release.countDown()
            pacing.join(5_000)
            assertFalse("once the callback returned the window is shut", c.bridge.seekRequiresColdRestart())
        } finally {
            teardown(c)
        }
    }

    private fun queueLockOf(r: Rig): Any = QueueEventBridge::class.java.getDeclaredField("queueLock").also { it.isAccessible = true }.get(r.bridge)

    // TA1: cure 5 ("Cancel unconditionally"), the FENCE on the real bridge. A legacy swap is staged by the real swap arm over the held pipeline (the plain-swap commit path of the real `commitCallback`), the consumer thread reads A's tail and reaches the
    //      commit, and the commit callback is held IN FLIGHT at its `queueLock` hold (the test thread holds the lock; the consumer is observed BLOCKED with `isCommitInFlight` true) with `pendingTransitionCount` still 0 - the window of the defect. Asserts:
    //      the accessor answers true (commit in flight); `cancelSpeculation()` (what `seekTo` now calls unconditionally) rewinds nothing, leaves the count at 0 and BUMPS `cancellationEpoch`; when the held callback is released it is FENCED: the
    //      queue pointer STAYS on A (never advances to B), the count stays 0, no transition is registered. (The callback did run: the session counted the drain commit.) POSITIVE CONTROL: `at reservoir depth a legacy payload ends the hold at the
    //      prewarm and plays A whole` runs the same commit with no cancel and the pointer moves onto B.
    // TA2: a listener who seeks the instant the next track's swap is committing hears the track they were in restarted at the chosen place; the late commit does not drag the queue onto the next track (the screen naming one track while another sounds).
    // TA3: the Regent's ruling "Cancel unconditionally" (11.22 item 5; Logis/Scrutator P1-A: the unbumped epoch let a late callback advance to B). That `seekTo` calls the cancel unconditionally is the source pin in `JoinRoutingSourceGrepTest`; the
    //      engine is not constructible here. DECLARED fakes as this class (Unsafe shells, the prewarm build).
    @Test
    fun `a commit callback held in flight is fenced by the unconditional cancel and never advances the pointer to B`() {
        val r = rig()
        r.scene.start()
        try {
            drainToZero(r)
            sessionSet(r.session, "emissionComplete", true)
            tick(r, promptFrames, outcome = "legacy")
            awaitCondition("the hold ended in a flush at the prewarm") { r.scene.dec.flushBegins == 1 }
            val epochBefore = r.bridge.cancellationEpoch.get()
            val consumer = Thread({ runCatching { consumeToEnd(r.scene.sw) } }, "pacing")
            synchronized(queueLockOf(r)) {
                consumer.start()
                awaitCondition("the commit callback is in flight, held at the queue lock") { consumer.state == Thread.State.BLOCKED && r.scene.sw.isCommitInFlight }
                assertEquals("the window of the defect: the count is still 0", 0, r.bridge.pendingTransitionCount.get())
                assertTrue("the accessor sees the commit in flight", r.bridge.seekRequiresColdRestart())
                assertTrue("the pointer has not moved yet", r.manager.currentTrack() === r.reqA)
                r.bridge.cancelSpeculation()   // what seekTo now calls unconditionally before restartCurrentColdAt
                assertEquals("the cancel bumped the epoch", epochBefore + 1, r.bridge.cancellationEpoch.get())
                assertEquals("with a count of 0 it rewound nothing", 0, r.bridge.pendingTransitionCount.get())
            }
            consumer.join(10_000)
            assertFalse("the held callback finished", consumer.isAlive)
            assertEquals("the callback did run (the session counted the commit)", 1L, sessionDrainCommits(r))
            assertTrue("fenced: the pointer stays on A", r.manager.currentTrack() === r.reqA)
            assertEquals("fenced: no transition was registered", 0, r.bridge.pendingTransitionCount.get())
        } finally {
            teardown(r)
        }
    }

    /**
     * The seams a queue start and its cold-start commands read, with the bridge's default dispatcher handing work to no one
     * and a cold start's own launch parked. Returns the scope to cancel when the test ends.
     */
    private fun armQueueSeams(r: Rig): CoroutineScope {
        bridgeSet(r.bridge, "dispatchCoordinatorEvent", { _: com.voxmachinaaudio.player.engine.coordinator.CoordinatorEvent -> })
        bridgeSet(r.bridge, "setRecoveryBookmark", { _: Any? -> })
        bridgeSet(r.bridge, "setPendingRecoverySeekMs", { _: Long? -> })
        bridgeSet(r.bridge, "setPendingStartSeekFrame", { _: Long? -> })
        bridgeSet(r.bridge, "setPendingStartSeekPositionMs", { _: Long? -> })
        // The parked start reads it when the test cancels its scope.
        bridgeSet(r.bridge, "setPendingDvSnapshot", { _: Boolean? -> })
        bridgeSet(r.bridge, "activePrewarmedPayload", AtomicReference<SessionPayload?>(null))
        val noDispatch = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) = Unit
        }
        val parked = kotlinx.coroutines.Job()
        bridgeSet(r.bridge, "getTrialJob", { parked })
        return CoroutineScope(SupervisorJob() + noDispatch).also { bridgeSet(r.bridge, "scope", it) }
    }

    /**
     * Stages a legacy swap and holds its commit callback at its queue hold (the test thread holds the lock), so an event
     * applied inside [during] arrives after the callback's generation check and before its hold. The lock is then released
     * and the callback runs to its end.
     */
    private fun withCommitHeld(r: Rig, during: () -> Unit) {
        drainToZero(r)
        sessionSet(r.session, "emissionComplete", true)
        tick(r, promptFrames, outcome = "legacy")
        awaitCondition("the hold ended in a flush at the prewarm") { r.scene.dec.flushBegins == 1 }
        val consumer = Thread({ runCatching { consumeToEnd(r.scene.sw) } }, "pacing")
        synchronized(queueLockOf(r)) {
            consumer.start()
            awaitCondition("the commit callback is in flight, held at the queue lock") { consumer.state == Thread.State.BLOCKED && r.scene.sw.isCommitInFlight }
            during()
        }
        consumer.join(10_000)
        assertFalse("the held callback finished", consumer.isAlive)
        assertEquals("the callback did run (the session counted the commit)", 1L, sessionDrainCommits(r))
    }

    /** A cold re-pick made while a commit callback is held at its queue hold leaves the pointer on the picked track and the ledger empty. */
    @Test
    fun `a cold re-pick while a commit is held at its hold keeps the picked track and an empty ledger`() {
        val r = rig()
        r.scene.start()
        var queueScope: CoroutineScope? = null
        try {
            val picked = listOf(request("a", 1), request("b", 2), request("c", 3))   // picked[1] is value-equal to the rig's reqB: the baseline advances by value
            withCommitHeld(r) {
                queueScope = armQueueSeams(r)
                sessionSet(r.session, "pauseRequested", AtomicBoolean(true))
                r.bridge.startQueuePlayback(picked, 2)
                assertTrue("fixture: the pick loaded its list", r.manager.currentTrack() === picked[2])
            }
            assertTrue("the pointer stays on the picked track", r.manager.currentTrack() === picked[2])
            assertEquals("the late commit took no ledger", 0, r.bridge.pendingTransitionCount.get())
            assertTrue(r.bridge.pendingTransitions.isEmpty())
        } finally {
            queueScope?.cancel()
            teardown(r)
        }
    }

    /** A rebuild restart of the current track made while a commit callback is held at its queue hold keeps the sounding track current. */
    @Test
    fun `a restart while a commit is held at its hold keeps the sounding track`() {
        val r = rig()
        r.scene.start()
        var queueScope: CoroutineScope? = null
        try {
            withCommitHeld(r) {
                queueScope = armQueueSeams(r)
                r.bridge.dispatchQueueEvent(QueueEvent.RestartCurrentAtPositionMs(5_000L))
            }
            assertTrue("the pointer stays on the sounding track", r.manager.currentTrack() === r.reqA)
            assertEquals("the late commit took no ledger", 0, r.bridge.pendingTransitionCount.get())
        } finally {
            queueScope?.cancel()
            teardown(r)
        }
    }

    /** A skip made while a commit callback is held at its queue hold leaves the pointer where the skip put it and takes no ledger. */
    @Test
    fun `a skip while a commit is held at its hold leaves the pointer where the skip put it`() {
        val r = rig()
        r.scene.start()
        var queueScope: CoroutineScope? = null
        try {
            val queued = request("x", 9)
            withCommitHeld(r) {
                queueScope = armQueueSeams(r)
                r.manager.insertAfterCurrent(listOf(queued))
                r.bridge.dispatchQueueEvent(QueueEvent.SkipNext)
                assertTrue("fixture: the skip moved the pointer onto the queued track", r.manager.currentTrack() === queued)
            }
            assertTrue("the commit did not move the pointer again", r.manager.currentTrack() === queued)
            assertEquals("the late commit took no ledger", 0, r.bridge.pendingTransitionCount.get())
            assertTrue(r.bridge.pendingTransitions.isEmpty())
        } finally {
            queueScope?.cancel()
            teardown(r)
        }
    }
}
