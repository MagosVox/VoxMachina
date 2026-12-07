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
import com.voxmachinaaudio.player.audio.PcmFloatSource
import com.voxmachinaaudio.player.audio.diagnostics.EngineDiagnosticsPublisher
import com.voxmachinaaudio.player.audio.source.SwappablePcmSource
import com.voxmachinaaudio.player.audio.dsd.BufferedDsdByteSourcePipeline
import com.voxmachinaaudio.player.audio.dsd.DsdByteReader
import com.voxmachinaaudio.player.audio.dsd.DsdRate
import com.voxmachinaaudio.player.audio.dsd.SwappableDsdByteSource
import com.voxmachinaaudio.player.common.FidelityPolicy
import com.voxmachinaaudio.player.engine.coordinator.CoordinatorEvent
import com.voxmachinaaudio.player.engine.session.PacedStreamingSession
import com.voxmachinaaudio.player.engine.session.PassageConfig
import com.voxmachinaaudio.player.engine.session.PassageHost
import com.voxmachinaaudio.player.engine.session.SessionPayload
import com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import sun.misc.Unsafe
import java.util.concurrent.ConcurrentLinkedDeque
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.CoroutineContext

/**
 * Rite of the Unbroken Choice, G1 (`memory/completed/campaign_rite_of_the_unbroken_choice.md` section 6 G1.1, G1.2,
 * G1.6 and the cure pass; invariants I-UC-1 to I-UC-6 and I-UC-8): the BRIDGE half, path-level through the real
 * `QueueEventBridge.startQueuePlayback` over an Unsafe-allocated bridge shell, a real [QueueManager],
 * [PlaybackQueueCoordinator], [EngineDiagnosticsPublisher], [PassageHost], [SwappableDsdByteSource] / [SwappablePcmSource]
 * and real DSD pipelines.
 *
 * DECLARED fakes (TA3): the bridge and session shells (the session carries only the fields read); the scope, whose
 * default dispatcher drops work (or, in the one rig variant that runs the PrewarmController collector, queues it for the
 * test to pump) and whose IO launches park (the trial job never completes) or end silently (the cut's
 * build throws `CancellationException`), so no async fall-through races an assertion; the commit in flight, set by
 * reflection. The native session's cut and commit do not run.
 * OBSERVABLES: a cut is a call of `onDrainSwapSourcePrepared` (the T14 door's first act); a cold start is a
 * `CoordinatorEvent.StopRequested`; the pick's cancel is the `cancellationEpoch` bump; the stamp is read through the
 * real `takeTappedSkipFadeFrames`; the published queue is the publisher's `queue`; a cut's `fromTrack` is read from the
 * transition event of the T14 door's cold fall-through (rigs with no spec).
 * Attestation standard: `Doctrine/test_attestation_charter.md`.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class QueueEventBridgeUnbrokenChoiceTest {

    private val unsafe = Unsafe::class.java.getDeclaredField("theUnsafe").let { it.isAccessible = true; it.get(null) as Unsafe }
    private val rate = 8_000
    private val spec = StreamSpec(
        sampleRateHz = rate, channelCount = 2, subslotSize = 2, bitResolution = 16, payloadFormat = PayloadFormat.S16_LE,
        endpointAddress = 7, feedbackEndpointAddress = 0x81, feedbackMaxPacketSize = 4, syncType = SyncType.ASYNCHRONOUS, maxPacketSize = 1024,
    )

    private fun req(name: String, id: Long, seconds: Double = 10.0) =
        OneFilePlaybackRequest(id = id, uriString = "content://t/$name", displayName = name, durationMs = (seconds * 1000).toLong())

    private fun setField(o: Any, name: String, v: Any?) = o.javaClass.getDeclaredField(name).let { it.isAccessible = true; it.set(o, v) }

    private class CountingDsdReader : DsdByteReader {
        val closes = AtomicInteger(0)
        override val channelCount = 2
        override val dsdRateHz = 2_822_400L
        override val dsdRate: DsdRate? = DsdRate.DSD64
        override val isSeekable = false
        private var served = 0
        override val isExhausted: Boolean get() = served >= 10_000_000
        override fun readBytes(output: ByteArray, bytesPerChannel: Int): Int {
            val n = minOf(bytesPerChannel, 10_000_000 - served)
            for (c in 0 until 2) for (i in 0 until n) output[c * n + i] = 0x69
            served += n
            return n
        }
        override fun seekTo(dsdByteOffsetPerChannel: Long) = 0L
        override fun close() { closes.incrementAndGet() }
    }

    private fun startedPipeline(reader: CountingDsdReader): BufferedDsdByteSourcePipeline.Pipeline {
        val p = BufferedDsdByteSourcePipeline.wrap(reader, reader.channelCount, reader.dsdRateHz, DsdRate.DSD64)
        assertTrue("the pipeline must fill", p.startAndAwaitFill(5, TimeUnit.SECONDS))
        return p
    }

    private class Rig(
        val bridge: QueueEventBridge, val session: PacedStreamingSession, val manager: QueueManager,
        val coordinator: PlaybackQueueCoordinator, val publisher: EngineDiagnosticsPublisher, val ledger: AtomicInteger,
        val swappable: SwappableDsdByteSource, val pipelineA: BufferedDsdByteSourcePipeline.Pipeline,
        val staged: BufferedDsdByteSourcePipeline.Pipeline, val stagedReader: CountingDsdReader,
        val scope: CoroutineScope, val cuts: MutableList<Long>, val stops: AtomicInteger,
        val policy: AtomicReference<FidelityPolicy>, val hasSession: AtomicBoolean,
        val floatSwappable: SwappablePcmSource?, val aEntryId: Long,
        /** Runs the work the scope's default dispatcher queued; a no-op unless the rig was built with `runCollector`. */
        val pump: () -> Unit,
    )

    // Old queue [z, a, b], pointer on a (the sounding track). a and b are 10 s songs; S = 3 s at 8 kHz gives Sf 24000.
    private val z = req("z", 1L); private val a = req("a", 2L); private val b = req("b", 3L)

    private class FakeFloat : PcmFloatSource {
        override val sampleRateHz = 8_000
        override val channelCount = 2
        override val sourceBitDepth = 16
        override val isExhausted = false
        override fun readInterleaved(target: FloatArray, requestedFrames: Int) = 0
        override fun close() {}
    }

    private val sessionGeneration = 5L

    /**
     * [specAvailable] false: the T14 door falls through to the cold start at once (no session spec), so the pin of the
     * target frames never runs and a cut's `fromTrack` shows in the transition event. [floatSwap]: the active swappable is
     * a float [SwappablePcmSource] with a staged swap and, with [extension] > 0, a recorded drain extension of the current
     * generation (the session's target holds 1000 + [extension]). [removedWindow]: the pointer already names the committed
     * b, the sounding a has left the queue, its record is unpushed and the ledger count is 1. [runCollector]: the scope's
     * default dispatcher QUEUES instead of dropping, and the test runs the queue with `pump()` after the tap, so the
     * PrewarmController's mirror collector really runs (in production it runs on its own thread, after the tap's
     * `PlayQueue`); with it false, `pump()` does nothing and the collector never starts.
     */
    private fun rig(
        shuffle: ShuffleMode = ShuffleMode.OFF, eligible: Boolean = true, ledgerCount: Int = 0,
        specAvailable: Boolean = true, floatSwap: Boolean = false, extension: Long = 0L, removedWindow: Boolean = false,
        runCollector: Boolean = false,
        block: (Rig) -> Unit,
    ) {
        val manager = QueueManager(listOf(z, a, b), shuffleMode = shuffle).also { check(it.advanceTo(a)) }
        val aEntryId = manager.currentEntryId()!!
        val coordinator = PlaybackQueueCoordinator(manager)
        coordinator.currentGeneration.set(sessionGeneration)
        PlaybackQueueCoordinator::class.java.getDeclaredField("_sessionActive").also { it.isAccessible = true }.set(coordinator, true)
        val publisher = EngineDiagnosticsPublisher()

        val host = PassageHost(2, 256, rate).also { it.adoptSkipSegment(com.voxmachinaaudio.player.engine.session.allocateSkipSegment(spec, 256)!!, spec) }
        val session = unsafe.allocateInstance(PacedStreamingSession::class.java) as PacedStreamingSession
        setField(session, "spec", spec)
        setField(session, "passageConfig", PassageConfig(
            transitionSeconds = 0, skipSeconds = 3, nextEntryId = null, nextDurationFrames = null, outgoingDurationFrames = null,
            outputRateHz = rate, naturalEligible = false, skipEligible = eligible,
        ))
        setField(session, "passageHost", host)
        setField(session, "skipFadeReady", true)
        setField(session, "skipFadeFloorFrames", host.skipFloorFrames)
        setField(session, "drainCommits", AtomicLong(0L))
        setField(session, "_currentTrackGeneration", AtomicLong(sessionGeneration))
        setField(session, "pauseRequested", AtomicBoolean(false))
        setField(session, "_targetFrames", AtomicLong(1_000L + extension))
        setField(session, "_drainSwapPending", AtomicBoolean(floatSwap))
        setField(session, "pipelineDomain", com.voxmachinaaudio.player.audio.source.PipelineDomain.DOP)

        val readerA = CountingDsdReader(); val pipelineA = startedPipeline(readerA)
        val swappable = SwappableDsdByteSource(pipelineA.source)
        val stagedReader = CountingDsdReader(); val staged = startedPipeline(stagedReader)
        val gen = coordinator.currentGeneration.get()
        swappable.prepareSwap(newSource = staged.source, newDurationFrames = 500L, expectedGeneration = gen, generationFn = { gen })
        val slot = AtomicReference<BufferedDsdByteSourcePipeline.Pipeline?>(staged)

        val queued = ConcurrentLinkedQueue<Runnable>()
        val noDispatch = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) { if (runCollector) queued.add(block) }
        }
        val pump: () -> Unit = { while (true) { (queued.poll() ?: break).run() } }
        val scope = CoroutineScope(SupervisorJob() + noDispatch + CoroutineExceptionHandler { _, _ -> })
        val cuts = CopyOnWriteArrayList<Long>()
        val stops = AtomicInteger(0)
        val policy = AtomicReference(FidelityPolicy.WIDE)
        val hasSession = AtomicBoolean(true)
        val ledger = AtomicInteger(if (removedWindow) 1 else ledgerCount)
        val floatSwappable = if (floatSwap) SwappablePcmSource(FakeFloat()).also {
            check(it.prepareSwap(newSource = FakeFloat(), newDurationFrames = 500L, expectedGeneration = gen, generationFn = { gen }))
        } else null
        val parked = Job()

        val bridge = unsafe.allocateInstance(QueueEventBridge::class.java) as QueueEventBridge
        fun f(name: String, v: Any?) = setField(bridge, name, v)
        f("queueManager", manager); f("queueCoordinator", coordinator); f("queueLock", Any()); f("passagePublishLock", Any())
        f("diagnosticsPublisher", publisher); f("pendingTransitionCount", ledger)
        f("pendingTransitions", ConcurrentLinkedDeque<QueueEventBridge.PendingTransition>())
        f("cancellationEpoch", AtomicInteger(0))
        f("stagedDrainExtension", AtomicReference<Pair<Long, Long>?>(if (extension > 0) gen to extension else null))
        f("queueSessionGeneration", AtomicLong(sessionGeneration))
        f("pendingStagedDsdPipeline", slot); f("tappedSkip", AtomicReference<Any?>(null))
        f("activePrewarmedPayload", AtomicReference<SessionPayload?>(null)); f("_isPrewarmActive", MutableStateFlow(false))
        f("scope", scope)
        f("getActiveSession", { if (hasSession.get()) session else null })
        f("getActiveSessionSpec", { if (specAvailable) spec else null })
        f("getActiveFidelityPolicy", { policy.get() })
        f("getActiveSwappableSource", { floatSwappable }); f("getActiveSwappableByteSource", { null })
        f("getActiveSwappableDsdByteSource", { swappable })
        f("setRecoveryBookmark", { _: Any? -> }); f("setPendingRecoverySeekMs", { _: Long? -> })
        f("setPendingStartSeekFrame", { _: Long? -> }); f("setPendingStartSeekPositionMs", { _: Long? -> })
        f("dispatchCoordinatorEvent", { e: CoordinatorEvent -> if (e == CoordinatorEvent.StopRequested) stops.incrementAndGet(); Unit })
        f("getWideOutputTargetLive", { com.voxmachinaaudio.player.common.WideOutputTarget.AUTO })
        f("getTrialJob", { parked })                                   // a cold StartTrack parks here
        f("getCurrentSpec", { throw CancellationException("test: the cut's build ends silently") })
        bridge.onDrainSwapSourcePrepared = { id, _ -> cuts += id }
        if (removedWindow) {
            check(manager.advanceTo(b)); manager.removeTrack(manager.indexOfTrack(a))
            f("audibleFromUnpushed", QueueEventBridge.AudibleFrom(a, aEntryId))
        }

        val r = Rig(bridge, session, manager, coordinator, publisher, ledger, swappable, pipelineA, staged, stagedReader, scope, cuts, stops, policy, hasSession, floatSwappable, aEntryId, pump)
        try { block(r) } finally {
            scope.cancel(); parked.cancel()
            slot.getAndSet(null)?.let { runCatching { it.stopAndJoin() } }
            swappable.cancelPendingSwap()
            runCatching { staged.stopAndJoin() }; runCatching { pipelineA.stopAndJoin() }
        }
    }

    // ---- helpers over the real private methods ----

    private fun slotOf(r: Rig): AtomicReference<*> = QueueEventBridge::class.java.getDeclaredField("pendingStagedDsdPipeline").also { it.isAccessible = true }.get(r.bridge) as AtomicReference<*>
    private fun epoch(r: Rig) = (QueueEventBridge::class.java.getDeclaredField("cancellationEpoch").also { it.isAccessible = true }.get(r.bridge) as AtomicInteger).get()

    private fun decide(r: Rig): Triple<Long, String?, Long>? {
        val m = QueueEventBridge::class.java.getDeclaredMethod("skipFadeAtTap", Function0::class.java).also { it.isAccessible = true }
        val next: () -> OneFilePlaybackRequest? = { r.manager.nextTrack() }
        @Suppress("UNCHECKED_CAST")
        return m.invoke(r.bridge, next) as Triple<Long, String?, Long>?
    }

    /** Plants the stamp an earlier tap on the OLD queue (a skip to b) left behind. */
    private fun plantStaleStamp(r: Rig) {
        val d = decide(r)
        assertNotNull("fixture: the old-queue tap decides a fade", d)
        QueueEventBridge::class.java.getDeclaredMethod("stampSkipFade", Triple::class.java).also { it.isAccessible = true }.invoke(r.bridge, d)
    }

    private fun take(r: Rig, uri: String): Long =
        QueueEventBridge::class.java.getDeclaredMethod("takeTappedSkipFadeFrames", SessionPayload::class.java, String::class.java)
            .also { it.isAccessible = true }.invoke(r.bridge, unsafe.allocateInstance(SessionPayload.FloatPayload::class.java), uri) as Long

    private fun newList(n: Int = 3) = (0 until n).map { req("n$it", 10L + it) }

    private fun assertColdAsToday(label: String, r: Rig, genBefore: Long) {
        assertEquals("$label: the cold StopSession ran", 1, r.stops.get())
        assertTrue("$label: no cut", r.cuts.isEmpty())
        assertEquals("$label: no cancelSpeculation (epoch)", 0, epoch(r))
        assertEquals("$label: one generation bump", genBefore + 1, r.coordinator.currentGeneration.get())
        assertSame("$label: the staged pipeline is untouched", r.staged, slotOf(r).get())
        assertTrue("$label: the staged swap is untouched", r.swappable.hasPendingSwap)
        assertTrue("$label: the staged producer lives", r.staged.producerThread.isAlive)
        assertEquals("$label: the staged reader is not closed", 0, r.stagedReader.closes.get())
    }

    // ---- 1. the discriminator ----

    /**
     * TA1 (what tested): Through the real `startQueuePlayback` on a live session over [z, a, b] with a staged DSD swap,
     *   with ALL terms true (non-empty list, PacedStreamingSession, WIDE, no structural latch, not paused) the pick is
     *   a CUT: the T14 door is entered once for the picked track's song id, no StopSession is issued, the pick's
     *   `cancelSpeculation` ran (epoch 1), the generation moved once, the coordinator's immediate-cut flag is raised, and
     *   the coordinator's queue is the picked queue with the pick current (what is PUBLISHED is the parity tests' claim).
     * TA2 (user-observable): Picking a song from the library on a playing Wide session changes songs through the
     *   transport-continuous cut (with the skip fade) instead of stopping the DAC for a cold start.
     * TA3 (semantics): I-UC-2, I-UC-1, I-UC-6 and G1.1/G1.2 (queue.T14 amended: a Wide pick is a T14 emitter). Fails if
     *   the discriminator is false when all terms hold, the cut is not entered, or the cold StopSession is issued.
     */
    @Test
    fun `with every term true a pick takes the cut and not the cold start`() = rig { r ->
        val new = newList(); val genBefore = r.coordinator.currentGeneration.get()
        r.bridge.startQueuePlayback(new, 1)
        assertEquals("the T14 door entered once, for the picked song", listOf(new[1].id), r.cuts.toList())
        assertEquals("no cold StopSession", 0, r.stops.get())
        assertEquals("the pick cancelled speculation", 1, epoch(r))
        assertEquals(genBefore + 1, r.coordinator.currentGeneration.get())
        assertTrue(r.coordinator.isImmediateCutPending)
        assertEquals("the coordinator holds the picked queue", new.map { it.id }, r.coordinator.snapshot().displayOrder.map { it.request.id })
        assertSame("with the pick current", new[1], r.manager.currentTrack())
    }

    /**
     * TA1 (what tested): Through the real `startQueuePlayback`, each discriminator term made false ALONE (the other four
     *   true): (1) an empty list; (2) no active session; (3) each of the other policies (SOURCE_MATCHING, BIT_PERFECT,
     *   MODULATED_DSD, HERETICAL, PENITENT); (4) the structural latch set; (5) the session paused. In every row the pick is
     *   today's cold start: one StopSession, no cut, no cancelSpeculation (epoch 0), one generation bump, and the old
     *   queue's staged pipeline and swap untouched (no withdrawal, no stamp).
     * TA2 (user-observable): First play, any non-Wide policy (Bit-Perfect, Source Matching, the creeds), a pick while
     *   paused, and a pick right after a policy change keep the cold start they always had; nothing about them moves.
     * TA3 (semantics): I-UC-3 (every refused pick is byte-for-byte today's) and Regent rulings (Wide alone; paused pick
     *   "Cold, as today"). Fails if any single term is dropped from the predicate or the cold entry gained a cancel or a
     *   withdrawal.
     */
    @Test
    fun `each discriminator term false alone leaves today's cold start untouched`() {
        val rows: List<Pair<String, (Rig) -> List<OneFilePlaybackRequest>>> = listOf(
            "empty list" to { _: Rig -> emptyList<OneFilePlaybackRequest>() },
            "no session" to { r: Rig -> r.hasSession.set(false); newList() },
            "latch set" to { r: Rig -> r.coordinator.structuralConfigStale = true; newList() },
            "paused" to { r: Rig -> (r.session.javaClass.getDeclaredField("pauseRequested").also { it.isAccessible = true }.get(r.session) as AtomicBoolean).set(true); newList() },
        ) + FidelityPolicy.values().filter { it != FidelityPolicy.WIDE }.map { p ->
            "policy $p" to { r: Rig -> r.policy.set(p); newList() }
        }
        for ((label, arrange) in rows) rig { r ->
            val tracks = arrange(r)
            val genBefore = r.coordinator.currentGeneration.get()
            r.bridge.startQueuePlayback(tracks, 0)
            assertColdAsToday(label, r, genBefore)
        }
    }

    // ---- 3. shuffle ----

    /**
     * TA1 (what tested): With ShuffleMode ON on the queue ("shuffle all": a 20-song list), the pick at start indexes
     *   {0, 7, 19} cuts to the list element at that index, and the skip-fade stamp the pick wrote is honoured by the real
     *   `takeTappedSkipFadeFrames` for exactly the cut's target URI (24000 frames), after the load's re-shuffle.
     * TA2 (user-observable): Shuffle all fades into the song that actually starts, with the fade sized for it.
     * TA3 (semantics): I-UC-4 (the fade engages for the same target as the cut) and D1/G1.2 (stamp target
     *   `tracks[startIndex]` equals the coordinator's `toTrack` under shuffle). Fails if the stamp names a different
     *   song than the cut.
     */
    @Test
    fun `under shuffle all the stamp's target is the cut's target`() {
        for (start in listOf(0, 7, 19)) rig(shuffle = ShuffleMode.ON) { r ->
            val new = (0 until 20).map { req("s$it", 100L + it) }
            r.bridge.startQueuePlayback(new, start)
            assertEquals("start=$start: the cut's target", listOf(new[start].id), r.cuts.toList())
            assertSame("start=$start: the queue's current", new[start], r.manager.currentTrack())
            assertEquals("start=$start: the stamp serves that target", 24_000L, take(r, new[start].uriString))
        }
    }

    // ---- 4. the stamp ----

    /**
     * TA1 (what tested): After a pick that wrote a stamp (A and the target 10 s, S = 3 s at 8 kHz), a take for a URI that
     *   is NOT the pick's target (the old queue's b) reads 0.
     * TA2 (user-observable): The pick's fade is only ever applied to the song picked, never to some other song.
     * TA3 (semantics): I-UC-4 and Woven Passage G2 (the stamp validates itself by target URI). Fails if the stamp serves
     *   a different target.
     */
    @Test
    fun `the pick's stamp is refused for a target that is not the pick's`() = rig { r ->
        r.bridge.startQueuePlayback(newList(), 2)
        assertEquals("another URI is refused", 0L, take(r, b.uriString))
    }

    /**
     * TA1 (what tested): Honoured read, then replay, on a pick: take(the pick's target) = 24000 (a float payload), and
     *   take(the same target) again = 0.
     * TA2 (user-observable): The fade is armed for the one cut it was decided for, never for a later change to the same
     *   song.
     * TA3 (semantics): Woven Passage G2 Logis P1-1 (single use) applied to the pick. Fails if a stamp can serve two reads.
     */
    @Test
    fun `the pick's stamp serves one read of its target`() = rig { r ->
        val new = newList()
        r.bridge.startQueuePlayback(new, 2)
        assertEquals(24_000L, take(r, new[2].uriString))
        assertEquals("no replay", 0L, take(r, new[2].uriString))
    }

    /**
     * TA1 (what tested): A stamp the old queue's tap left (a skip to b, planted through the real `skipFadeAtTap` and
     *   `stampSkipFade`) is never honoured after a pick: (a) on a CUT pick whose own decision is none (the session's
     *   config is not skip-eligible): the stale stamp for b reads 0 and the pick's target reads 0 (nothing stamped); the
     *   cut is still entered. (b) on a COLD pick (paused): the stale stamp for b reads 0.
     * TA2 (user-observable): A skip that was abandoned, then a pick of a new list, never fades the new list's songs out of
     *   or into the wrong place; the pick is the plain cut.
     * TA3 (semantics): I-UC-5 (nothing armed for the old queue survives in the new one: the stamp) and the entry's
     *   `tappedSkip.set(null)` clear. Fails if the entry stops clearing the stamp or a none decision leaves the old one.
     */
    @Test
    fun `a stamp left by the old queue is never honoured after a pick`() {
        rig(eligible = true) { r ->
            plantStaleStamp(r)
            // make this pick's own decision none while the plant stays: the old queue's stamp is the only candidate
            val cfgField = r.session.javaClass.getDeclaredField("passageConfig").also { it.isAccessible = true }
            cfgField.set(r.session, (cfgField.get(r.session) as PassageConfig).copy(skipEligible = false))
            val new = newList()
            r.bridge.startQueuePlayback(new, 0)
            assertEquals("the cut is still entered", listOf(new[0].id), r.cuts.toList())
            assertEquals("(a) the old queue's stamp", 0L, take(r, b.uriString))
            assertEquals("(a) nothing was stamped for the pick", 0L, take(r, new[0].uriString))
        }
        rig { r ->
            plantStaleStamp(r)
            (r.session.javaClass.getDeclaredField("pauseRequested").also { it.isAccessible = true }.get(r.session) as AtomicBoolean).set(true)
            r.bridge.startQueuePlayback(newList(), 0)
            assertEquals("(b) the cold pick took the cold start", 1, r.stops.get())
            assertEquals("(b) the old queue's stamp", 0L, take(r, b.uriString))
        }
    }

    /**
     * TA1 (what tested): A pick while a commit window is open (the ledger count is 1: a transition pending) stamps
     *   nothing and still takes the cut: the target's stamp reads 0, a stale stamp reads 0, the T14 door is entered for the
     *   pick, the ledger is zeroed by the pick's cancel, and no StopSession is issued.
     * TA2 (user-observable): A pick in the last seconds of a song, while the next one is already lined up, is the plain
     *   cut: no fade out of audio that has already been consumed, and no stop.
     * TA3 (semantics): G1.6.4 and Seams (c): `skipFadeAtTap` reads the ledger before `cancelSpeculation` zeroes it, so
     *   `pendingTransitionCount > 0` gives no fade; I-UC-4 (a fade only where a skip would fade). Fails if the pick
     *   stamps inside the window, reads the ledger after the cancel, or drops the cut.
     */
    @Test
    fun `a pick inside a commit window stamps nothing and still cuts`() = rig(ledgerCount = 1) { r ->
        val new = newList()
        r.bridge.startQueuePlayback(new, 1)
        assertEquals("the cut is still entered", listOf(new[1].id), r.cuts.toList())
        assertEquals("no cold StopSession", 0, r.stops.get())
        assertEquals("the pick's cancel zeroed the ledger", 0, r.ledger.get())
        assertEquals("no stamp inside the window", 0L, take(r, new[1].uriString))
    }

    // ---- 5. the old queue's staged swap and DSD pipeline ----

    /**
     * TA1 (what tested): With a swap staged for the old queue's next track (the swappable's pending swap and the bridge's
     *   staged DSD pipeline slot holding pipeline N, producer running, reader open), a CUT pick leaves: the pending swap
     *   cancelled (`hasPendingSwap` false), the slot empty, N's producer thread gone and N's reader closed.
     * TA2 (user-observable): A staged next song of the replaced queue neither plays after the pick nor leaves a decoder
     *   thread running behind it.
     * TA3 (semantics): I-UC-5 (no staged swap or staged DSD pipeline survives into the new queue) and G1.2 step 4
     *   (`withdrawStagedSwapForPick`: the swap is cancelled and the pipeline claimed in the exclusion hold, stopped
     *   outside). Fails if the pick leaves the swap pending or the pipeline running.
     */
    @Test
    fun `a cut pick withdraws and stops the old queue's staged swap and pipeline`() = rig { r ->
        assertTrue("fixture: staged", r.swappable.hasPendingSwap && slotOf(r).get() === r.staged)
        r.bridge.startQueuePlayback(newList(), 0)
        assertFalse("the staged swap is cancelled", r.swappable.hasPendingSwap)
        assertNull("the slot is claimed", slotOf(r).get())
        r.staged.producerThread.join(2_000)
        assertFalse("the staged producer is gone", r.staged.producerThread.isAlive)
        assertTrue("the staged reader is closed", r.stagedReader.closes.get() >= 1)
        assertEquals("and the pick still cut", 1, r.cuts.size)
    }

    /**
     * TA1 (what tested): The same pick while a commit is IN FLIGHT on the swappable (its decision made, callback not
     *   returned; set by reflection): the pick leaves the stage alone (pending swap kept, slot still N, N's producer
     *   alive, reader open) and still takes the cut.
     * TA2 (user-observable): A pick landing on the very instant of a gapless commit neither stalls waiting for it nor
     *   stops a source the commit is using; the cut proceeds.
     * TA3 (semantics): G1.2 step 4 and the Sounding Track G2 swap exclusion ("with a commit in flight nothing is
     *   touched; the pick never waits"). Fails if the withdrawal touches a swap with a commit in flight.
     */
    @Test
    fun `a pick with a commit in flight leaves the stage alone and still cuts`() = rig { r ->
        val inFlight = SwappableDsdByteSource::class.java.getDeclaredField("commitInFlight").also { it.isAccessible = true }
        inFlight.set(r.swappable, true)
        try {
            r.bridge.startQueuePlayback(newList(), 0)
            assertTrue("the staged swap is kept", r.swappable.hasPendingSwap)
            assertSame("the slot is untouched", r.staged, slotOf(r).get())
            assertTrue("the staged producer lives", r.staged.producerThread.isAlive)
            assertEquals("the staged reader is open", 0, r.stagedReader.closes.get())
            assertEquals("the pick still cut", 1, r.cuts.size)
        } finally { inFlight.set(r.swappable, false) }
    }

    // ---- 6. the sounding track picked again ----

    /**
     * TA1 (what tested): A pick whose list holds the SOUNDING track's file (a, same id and URI, a new request object) at
     *   the start index: the T14 door is entered for that song id (not short-circuited), no StopSession is issued, the
     *   queue's current is the new request, and the stamp for that same URI is honoured (24000).
     * TA2 (user-observable): Tapping the song that is playing crossfades into its own restart from the top; nothing is
     *   swallowed and nothing stops.
     * TA3 (semantics): I-UC-8 and G1.4 ("Crossfade into restart", no same-index short-circuit; the stamp's equality-only
     *   check lawfully admits an equal from/to URI). Fails if the pick of the sounding file is dropped, goes cold, or its
     *   stamp is refused.
     */
    @Test
    fun `picking the sounding track again cuts to its own restart`() = rig { r ->
        val again = listOf(req("a", 2L), req("c", 4L))   // a: the sounding file (same URI and id), a new request object
        r.bridge.startQueuePlayback(again, 0)
        assertEquals("the door is entered for a's song id", listOf(a.id), r.cuts.toList())
        assertEquals("no cold start", 0, r.stops.get())
        assertSame(again[0], r.manager.currentTrack())
        assertEquals("the stamp serves the restart", 24_000L, take(r, a.uriString))
    }

    // ---- the display of a pick: the old snapshot stands until the cut lands (I-UC-10) ----

    private fun publishedNow(r: Rig): com.voxmachinaaudio.player.audio.diagnostics.QueueSnapshot =
        synchronized(r.bridge.queueLock) {
            QueueEventBridge::class.java.getDeclaredMethod("publishedSnapshotLocked").also { it.isAccessible = true }.invoke(r.bridge)
        } as com.voxmachinaaudio.player.audio.diagnostics.QueueSnapshot

    private fun coldFallThrough(r: Rig, to: OneFilePlaybackRequest) {
        QueueEventBridge::class.java.getDeclaredMethod(
            "issueImmediateCutColdStart", OneFilePlaybackRequest::class.java, OneFilePlaybackRequest::class.java, Long::class.javaPrimitiveType,
        ).also { it.isAccessible = true }.invoke(r.bridge, a, to, r.coordinator.currentGeneration.get())
    }

    /** Runs one command through the bridge's real executor, as `dispatchQueueEvent` does for each of an event's commands. */
    private fun execute(r: Rig, command: QueueCommand) {
        QueueEventBridge::class.java.getDeclaredMethod("executeQueueCommand", QueueCommand::class.java)
            .also { it.isAccessible = true }.invoke(r.bridge, command)
    }

    /** What the screen already shows before a tap: the old queue [z, a, b] with a current, published through the bridge. */
    private fun publishOldQueue(r: Rig): com.voxmachinaaudio.player.audio.diagnostics.QueueSnapshot {
        execute(r, QueueCommand.PublishSnapshot(r.coordinator.snapshot()))
        return r.publisher.diagnostics.value.queue!!
    }

    /** The cut lands: the coordinator's own commit, its commands run through the real executor, then the terminal clear. */
    private fun land(r: Rig, from: OneFilePlaybackRequest, to: OneFilePlaybackRequest) {
        val gen = r.coordinator.currentGeneration.get()
        r.coordinator.commitImmediateCut(from, to, gen).forEach { execute(r, it) }
        r.coordinator.clearImmediateCutPending(gen)
    }

    private fun assertOldQueueStands(label: String, r: Rig, old: com.voxmachinaaudio.player.audio.diagnostics.QueueSnapshot) {
        val snap = r.publisher.diagnostics.value.queue!!
        assertSame("$label: nothing was published since", old, snap)
        assertSame("$label: current is the sounding a", a, snap.currentTrack)
        assertEquals("$label: a's index in the old queue", 1, snap.currentIndex)
        assertEquals("$label: the old display order", listOf(z.id, a.id, b.id), snap.displayOrder.map { it.request.id })
        assertTrue("$label: the display index lies inside the display order", snap.currentDisplayIndex in snap.displayOrder.indices)
    }

    /**
     * TA1 (what tested): With the old queue [z, a, b] already published (a current), a cut pick is made through the real
     *   `startQueuePlayback` and the cut is entered but not landed. The publisher's queue is still the very snapshot object
     *   published before the tap (nothing published since): a current at index 1, display order z, a, b, and its current
     *   display index inside the display order. The coordinator itself has moved on (generation bumped, new queue loaded).
     * TA2 (user-observable): Only the published queue state is proved, not any rendering. Between the tap and the cut the
     *   state the screen reads is exactly the old one, naming the sounding song at a valid position, as before a skip's
     *   cut lands; there is no early move to the picked queue.
     * TA3 (semantics): I-UC-10 (a cut-over pick publishes nothing at the tap; the screen keeps the last published
     *   snapshot until the cut lands) and the Regent's ruling "Yep, parity" with a skip. Fails if the pick publishes
     *   before the cut, or publishes an index the old display order cannot resolve.
     *   DOES NOT STAND ALONE: this rig's scope runs on a no-op dispatcher, so the PrewarmController's collector never runs
     *   and its leading `Idle` dispatch (which published the new queue, Juris P0-1) is not exercised here. That claim is
     *   carried by `with the controller's collector running a cut pick still publishes nothing before the cut lands`.
     */
    @Test
    fun `from the tap until the cut lands the published snapshot is the old queue`() = rig { r ->
        val old = publishOldQueue(r)
        val new = newList()
        r.bridge.startQueuePlayback(new, 1)
        assertEquals("the cut was entered", listOf(new[1].id), r.cuts.toList())
        assertOldQueueStands("in the window", r, old)
        assertEquals("the coordinator moved on", sessionGeneration + 1, r.coordinator.currentGeneration.get())
        assertSame("and holds the new queue", new[1], r.manager.currentTrack())
    }

    /**
     * TA1 (what tested): A pick with nothing yet published (the publisher's queue is null) and the cut entered publishes
     *   nothing: the publisher's queue is still null after the tap.
     * TA2 (user-observable): The tap alone puts no queue state in front of the screen.
     * TA3 (semantics): I-UC-10 (no publish at the tap), checked at its starkest. Fails if the entry or the coordinator
     *   publishes at the tap.
     *   DOES NOT STAND ALONE: the same no-op-dispatcher rig, so the PrewarmController's collector never runs and the
     *   publish it once caused is not exercised; see `with the controller's collector running a cut pick still publishes
     *   nothing before the cut lands`, which carries that claim.
     */
    @Test
    fun `a cut pick publishes nothing at the tap`() = rig { r ->
        r.bridge.startQueuePlayback(newList(), 1)
        assertNull(r.publisher.diagnostics.value.queue)
    }

    private fun publishedLoadEpochOf(r: Rig): Long =
        QueueEventBridge::class.java.getDeclaredField("publishedLoadEpoch").also { it.isAccessible = true }.getLong(r.bridge)

    @Suppress("UNCHECKED_CAST")
    private fun controllerFlow(r: Rig): MutableStateFlow<PrewarmContext> =
        PrewarmController::class.java.getDeclaredField("_context").also { it.isAccessible = true }
            .get(r.bridge.prewarmController!!) as MutableStateFlow<PrewarmContext>

    /**
     * TA1 (what tested): In a rig whose scope QUEUES its work and the test pumps it, so the PrewarmController's mirror
     *   collector really runs (proved by the controller's StateFlow having one subscriber after the pump, which means the
     *   collector reached its first value): with the old queue [z, a, b] published, a cut pick is made, the cut entered
     *   and not landed, and the collector pumped (after the tap, the ordering production has). The publisher's queue is
     *   still the very snapshot published before the tap (a current, the old display order), and the bridge's
     *   `publishedLoadEpoch` is below the coordinator's `queueLoadEpoch`. Then the cut lands and the published snapshot is
     *   the new queue, the two epochs equal.
     * TA2 (user-observable): Only the published queue state is proved: with the PrewarmController's collector running, the
     *   state the screen reads between the tap and the cut is still the old queue and the sounding song; the controller's
     *   fresh `Idle` does not put the picked queue in front of the screen early.
     * TA3 (semantics): I-UC-10 against Juris P0-1 and P1-2 (the vacuous-test gap): a collector that dispatches the new
     *   controller's leading `Idle` publishes through `handlePrewarmUpdated`. Fails if the leading `Idle` is dispatched
     *   (revert-checked: with the entry's fix removed this test fails). Proves nothing about a later non-leading context
     *   (see the next test) or about audio.
     */
    @Test
    fun `with the controller's collector running a cut pick still publishes nothing before the cut lands`() = rig(runCollector = true) { r ->
        val old = publishOldQueue(r)
        val new = newList()
        r.bridge.startQueuePlayback(new, 1)
        r.pump()
        assertEquals("the collector ran: the controller's flow has its subscriber", 1, controllerFlow(r).subscriptionCount.value)
        assertEquals("the cut was entered", listOf(new[1].id), r.cuts.toList())
        assertOldQueueStands("collector ran, in the window", r, old)
        assertTrue("the published load epoch lags the queue load epoch (${publishedLoadEpochOf(r)} < ${r.coordinator.queueLoadEpoch})",
            publishedLoadEpochOf(r) < r.coordinator.queueLoadEpoch)
        land(r, a, new[1])
        assertSame("the cut's landing publishes the new queue", new[1], r.publisher.diagnostics.value.queue!!.currentTrack)
        assertEquals("and the epochs agree", r.coordinator.queueLoadEpoch, publishedLoadEpochOf(r))
    }

    /**
     * TA1 (what tested): In the collector-running rig, with the old queue published, an EMPTY-list pick (not a cut: the
     *   cold start, one StopSession) is made. Before the pump the publisher still holds the old snapshot; after the
     *   pump the controller's leading `Idle` has been dispatched and published: the publisher's queue has an empty
     *   display order and `publishedLoadEpoch` equals `queueLoadEpoch`.
     * TA2 (user-observable): Only the published queue state is proved: choosing an empty selection still empties the
     *   queue the screen reads (that publish is the empty pick's only one).
     * TA3 (semantics): I-UC-3 (a refused pick is today's behaviour; the leading-`Idle` withholding is for a cut pick
     *   alone). Fails if a non-cut start stops dispatching its leading `Idle`. Covers the empty-list arm only; other
     *   cold starts publish on their own and are covered by the cold-pick tests.
     */
    @Test
    fun `a non-cut start still dispatches the controller's leading Idle`() = rig(runCollector = true) { r ->
        val old = publishOldQueue(r)
        r.bridge.startQueuePlayback(emptyList(), 0)
        assertEquals("fixture: the cold stop", 1, r.stops.get())
        assertSame("before the pump the old snapshot stands", old, r.publisher.diagnostics.value.queue)
        r.pump()
        assertTrue("the leading Idle published the emptied queue", r.publisher.diagnostics.value.queue!!.displayOrder.isEmpty())
        assertEquals(r.coordinator.queueLoadEpoch, publishedLoadEpochOf(r))
    }

    /**
     * TA1 (what tested): In the collector-running rig, after a cut pick and the first pump (the leading `Idle`), the
     *   controller's flow is set to a `Building` of the current generation and pumped: the coordinator's prewarm state
     *   reads "Building" (that context was dispatched and tracked). The flow is then set to `Idle` and pumped: the
     *   coordinator's prewarm state reads "Idle" (that context was dispatched too).
     * TA2 (user-observable): Only the coordinator's tracked prewarm state is proved: once a real prewarm has begun, its
     *   state changes still reach the queue; only the controller's initial `Idle` is withheld. (The screen's prewarm glow
     *   is not rendered or asserted.)
     * TA3 (semantics): The narrowness of the Juris P0-1 cure (it withholds the leading `Idle` only and leaves the mirror
     *   otherwise intact; a later `Idle` after a `Building` is a real withdrawal that the coordinator must see). Fails if
     *   the cure drops every `Idle` or every context after the first. Does not prove the publish that follows.
     */
    @Test
    fun `a later Idle after a Building still reaches the coordinator`() = rig(runCollector = true) { r ->
        publishOldQueue(r)
        val new = newList()
        r.bridge.startQueuePlayback(new, 1)
        r.pump()
        val flow = controllerFlow(r)
        flow.value = PrewarmContext.Building(new[2], r.coordinator.currentGeneration.get(), null)
        r.pump()
        assertEquals("the Building was dispatched", "Building", r.coordinator.snapshot().prewarmState)
        flow.value = PrewarmContext.Idle
        r.pump()
        assertEquals("the later Idle was dispatched", "Idle", r.coordinator.snapshot().prewarmState)
    }

    /**
     * TA1 (what tested): After the pick, the cut lands (`commitImmediateCut`, its commands run through the bridge's real
     *   executor, then the terminal clear). The published snapshot is now the new queue: three display entries of the new
     *   requests, current the picked track at index 1, previous and next its neighbours, the display index inside the
     *   display order.
     * TA2 (user-observable): Only the published queue state is proved: when the cut lands the state the screen reads moves,
     *   in one publish, from the old queue to the picked queue with the picked song current.
     * TA3 (semantics): I-UC-10 (B and the new queue are published together when the cut lands) and G1.3 step 7 as amended.
     *   Fails if the landing does not publish, or publishes the old queue or an unresolvable index.
     */
    @Test
    fun `when the cut lands the published snapshot is the new queue with the picked track current`() = rig { r ->
        publishOldQueue(r)
        val new = newList()
        r.bridge.startQueuePlayback(new, 1)
        land(r, a, new[1])
        val snap = r.publisher.diagnostics.value.queue!!
        assertEquals(new.map { it.id }, snap.displayOrder.map { it.request.id })
        assertSame(new[1], snap.currentTrack)
        assertEquals(1, snap.currentIndex)
        assertSame(new[0], snap.previousTrack)
        assertSame(new[2], snap.nextTrack)
        assertTrue(snap.currentDisplayIndex in snap.displayOrder.indices)
    }

    /**
     * TA1 (what tested): After a cut pick, the T14 door's cold fall-through (the real `issueImmediateCutColdStart`) is run:
     *   the published snapshot is the new queue, naming the pick as current at its index in the new queue. (Fixture: the
     *   old snapshot stood in the window.)
     * TA2 (user-observable): Only the published queue state is proved: if the cut cannot be made and the player falls
     *   back to a cold start, the state the screen reads moves to the picked queue and the picked song rather than staying
     *   on the old queue.
     * TA3 (semantics): I-UC-10 ("or it falls through cold": the fall-through publishes) and I-UC-6 (no state left
     *   pinned). Fails if the fall-through leaves the old snapshot standing.
     */
    @Test
    fun `after a cold fall-through the snapshot is the new queue with the pick current`() = rig { r ->
        val old = publishOldQueue(r)
        val new = newList()
        r.bridge.startQueuePlayback(new, 1)
        assertOldQueueStands("fixture, in the window", r, old)
        coldFallThrough(r, new[1])
        val snap = r.publisher.diagnostics.value.queue!!
        assertEquals(new.map { it.id }, snap.displayOrder.map { it.request.id })
        assertSame(new[1], snap.currentTrack)
        assertEquals(1, snap.currentIndex)
    }

    /**
     * TA1 (what tested): UI consumer leg. With the old queue published and a cut pick in its window, the published
     *   snapshot's display order and current display index are fed to `deriveProcessionWindow`: slot 2 (the centre) is the
     *   sounding a (by reference), and the current display index lies inside the display order's indices.
     * TA2 (user-observable): Exactly this and no more: the procession derivation that the Now Playing screen reads
     *   places the song still sounding in its centre slot during the window, and the index the queue rail would scroll to
     *   is a valid position. (It does not render anything; title, art and position are read by the screen from these same
     *   fields, which is not asserted here.)
     * TA3 (semantics): I-UC-10 and the anti-precedent of the first cure (never publish a display the UI cannot resolve:
     *   `deriveProcessionWindow` blanks every slot when the anchor is outside the display order). Fails if the window
     *   snapshot's anchor is out of range or names another entry.
     */
    @Test
    fun `during the window the procession centre is the sounding track and the rail index is valid`() = rig { r ->
        publishOldQueue(r)
        r.bridge.startQueuePlayback(newList(), 1)
        val snap = r.publisher.diagnostics.value.queue!!
        assertTrue("the rail's scroll index is within the display order", snap.currentDisplayIndex in snap.displayOrder.indices)
        val window = com.voxmachinaaudio.player.ui.util.deriveProcessionWindow(snap.displayOrder, snap.currentDisplayIndex)
        assertSame("slot 2 is the sounding track", a, window.slots[2]!!.request)
    }

    /**
     * TA1 (what tested): A SECOND pick made while the first pick's cut is still pending publishes nothing either: the
     *   publisher's queue is still the snapshot published before the first tap (a current, old display order).
     * TA2 (user-observable): Only the published queue state is proved: tapping twice quickly never moves the state the
     *   screen reads to either tapped queue; it keeps the old queue and the sounding song until a cut lands.
     * TA3 (semantics): I-UC-10 across a supersession and I-UC-5. Fails if the second pick publishes.
     */
    @Test
    fun `a second pick in the window leaves the old snapshot standing`() = rig { r ->
        val old = publishOldQueue(r)
        r.bridge.startQueuePlayback(newList(), 1)
        r.bridge.startQueuePlayback((0 until 3).map { req("m$it", 50L + it) }, 0)
        assertOldQueueStands("after two picks", r, old)
    }

    // ---- the stale-rail guard (I-UC-11, ruled "Ignore them") ----

    private fun guardDrops(r: Rig, event: QueueEvent): Boolean =
        QueueEventBridge::class.java.getDeclaredMethod("dropsStaleRailEvent", QueueEvent::class.java)
            .also { it.isAccessible = true }.invoke(r.bridge, event) as Boolean

    private val guardedNames = listOf("JumpTo", "RemoveTrack", "RemoveTrackByEntryId", "MoveTrack")

    private fun railEvent(name: String, entryId: Long): QueueEvent = when (name) {
        "JumpTo" -> QueueEvent.JumpTo(0)
        "RemoveTrack" -> QueueEvent.RemoveTrack(0)
        "RemoveTrackByEntryId" -> QueueEvent.RemoveTrackByEntryId(entryId)
        else -> QueueEvent.MoveTrack(0, 2)
    }

    /**
     * TA1 (what tested): Old queue published, a cut pick made (window open, cut not landed). Each of JumpTo, RemoveTrack,
     *   RemoveTrackByEntryId (the old queue's entry id for a, which the new queue does not hold, as entry ids are not
     *   reused across loads: its rows exercise the stale-rail guard, not an id collision) and MoveTrack
     *   is put to the real bridge guard (`dropsStaleRailEvent` must say drop, then
     *   `dispatchQueueEvent`). For each: it is dispatched; the queue manager's track list, pointer and display
     *   order are unchanged, the generation is unchanged, no further cut was entered and no StopSession ran, and the
     *   publisher's queue is still the snapshot published before the tap.
     * TA2 (user-observable): A tap, swipe-delete or reorder on the rail, made while the screen still shows the old queue,
     *   does nothing: it cannot jump to, delete or move a song of the picked queue that the listener has not yet seen.
     * TA3 (semantics): I-UC-11 (ruled "Ignore them": the four index- or entry-id-addressed events are dropped while the
     *   published snapshot predates the queue load) and I-UC-5. Fails if any of the four reaches the coordinator.
     */
    @Test
    fun `each of the four rail events is dropped inside the window`() {
        for (name in guardedNames) rig { r ->
            val old = publishOldQueue(r)
            val new = newList()
            r.bridge.startQueuePlayback(new, 1)
            val event = railEvent(name, r.aEntryId)
            val tracksBefore = r.manager.snapshot().tracks.toList()
            val orderBefore = r.coordinator.snapshot().displayOrder.map { it.entryId }
            val genBefore = r.coordinator.currentGeneration.get()
            val cutsBefore = r.cuts.size

            assertTrue("$name: the guard drops it", guardDrops(r, event))
            r.bridge.dispatchQueueEvent(event)

            assertEquals("$name: tracks unchanged", tracksBefore, r.manager.snapshot().tracks)
            assertSame("$name: the pointer is unmoved", new[1], r.manager.currentTrack())
            assertEquals("$name: display order unchanged", orderBefore, r.coordinator.snapshot().displayOrder.map { it.entryId })
            assertEquals("$name: generation unchanged", genBefore, r.coordinator.currentGeneration.get())
            assertEquals("$name: no further cut", cutsBefore, r.cuts.size)
            assertEquals("$name: no StopSession", 0, r.stops.get())
            assertOldQueueStands(name, r, old)
        }
    }

    /**
     * TA1 (what tested): Old queue published, a cut pick made (window open), then the PUBLIC `jumpToQueueIndex(0)` is
     *   called. The `cancellationEpoch` is unchanged (the dropped tap did not run `cancelSpeculation`), the pick's
     *   skip-fade stamp is still honoured for the pick's target (24000 frames, which the stamp's epoch check would refuse
     *   had the epoch moved), no cut was entered by the tap, the generation is unchanged, the old snapshot still stands,
     *   and the pick's own cut then lands: the commit publishes the new queue with the picked track current.
     * TA2 (user-observable): A tap on the rail during the changeover leaves the pick's skip fade armed and the old
     *   queue on screen until the picked song starts. (Proved on the epoch, the stamp read and the published queue
     *   state; not on audio, and not on the fade's sound.)
     * TA3 (semantics): I-UC-11 (ratified departure: the public jump probes the guard before its `cancelSpeculation`,
     *   whose epoch bump would void the pick's skip-fade stamp and clear the commit-window ledger; the cut itself is
     *   fenced by the generation, not by this epoch, and this test does not claim otherwise) and I-UC-5. Fails if the
     *   jump's tap bumps the epoch (the stamp then reads 0), enters a cut or moves the generation. The ledger half of the
     *   departure is not asserted here (the pick's own cancel has already zeroed the ledger in this fixture).
     */
    @Test
    fun `a dropped jump tap leaves the cancellation epoch and so the pick's stamp intact`() = rig { r ->
        val old = publishOldQueue(r)
        val new = newList()
        r.bridge.startQueuePlayback(new, 1)
        val epochBefore = epoch(r)
        val genBefore = r.coordinator.currentGeneration.get()
        r.bridge.jumpToQueueIndex(0)
        assertEquals("epoch unchanged", epochBefore, epoch(r))
        assertEquals("the pick's stamp is still honoured", 24_000L, take(r, new[1].uriString))
        assertEquals("no cut from the tap", 1, r.cuts.size)
        assertEquals("generation unchanged", genBefore, r.coordinator.currentGeneration.get())
        assertOldQueueStands("after the dropped tap", r, old)
        land(r, a, new[1])
        val snap = r.publisher.diagnostics.value.queue!!
        assertSame("the pick's cut still lands", new[1], snap.currentTrack)
    }

    /**
     * TA1 (what tested): Old queue published, a cut pick made, the cut lands (commit, publish, terminal clear). Then each
     *   of the four events applies normally through `dispatchQueueEvent`: JumpTo(0) moves the pointer to the first entry
     *   of the new queue; RemoveTrack(2) and RemoveTrackByEntryId (the new queue's entry id at display position 2) each
     *   shrink the queue to two tracks; MoveTrack(0, 2) changes the display order.
     * TA2 (user-observable): Once the new song is playing and the rail shows the new queue, taps, swipe-deletes and
     *   reorders on the rail work as they always did.
     * TA3 (semantics): I-UC-11 ("Any publish of the new queue (the cut's...) ends it"; derived per event, never a latch
     *   with clear sites). Fails if the guard keeps dropping after the cut's publish.
     */
    @Test
    fun `after the cut's publish the same four events apply normally`() {
        for (name in guardedNames) rig { r ->
            publishOldQueue(r)
            val new = newList()
            r.bridge.startQueuePlayback(new, 1)
            land(r, a, new[1])
            val orderBefore = r.coordinator.snapshot().displayOrder.map { it.entryId }
            val event = when (name) {
                "RemoveTrackByEntryId" -> QueueEvent.RemoveTrackByEntryId(orderBefore[2])
                "RemoveTrack" -> QueueEvent.RemoveTrack(2)
                else -> railEvent(name, r.aEntryId)
            }
            r.bridge.dispatchQueueEvent(event)
            when (name) {
                "JumpTo" -> assertSame("$name: the pointer moved", new[0], r.manager.currentTrack())
                "RemoveTrack", "RemoveTrackByEntryId" -> assertEquals("$name: one track left the queue", 2, r.manager.snapshot().tracks.size)
                else -> assertTrue("$name: the order changed", orderBefore != r.coordinator.snapshot().displayOrder.map { it.entryId })
            }
        }
    }

    /**
     * TA1 (what tested): In the pick's window, in a fresh rig for each, two events the guard does not name apply:
     *   AppendTracks (the queue grows to four tracks) and SetRepeatMode(ALL) (the coordinator's snapshot repeat mode
     *   becomes ALL). Two of the fourteen other events are asserted here.
     * TA2 (user-observable): Adding a song to the queue or changing repeat while the new song is being brought up still
     *   works. (Only those two are proved; the rail's index-addressed edits are held back by the other test.)
     * TA3 (semantics): I-UC-11 (the guard names exactly four events). Fails if the guard drops AppendTracks or
     *   SetRepeatMode. The remaining twelve events are not asserted here: `staleRailEventName` is an exhaustive `when`
     *   with no `else`, so the compiler fails any event left unclassified, and the fourteen others return null by that
     *   classification.
     */
    @Test
    fun `events the guard does not name still apply inside the window`() {
        rig { r ->
            publishOldQueue(r)
            r.bridge.startQueuePlayback(newList(), 1)
            r.bridge.dispatchQueueEvent(QueueEvent.AppendTracks(listOf(req("extra", 900L))))
            assertEquals("the append applied", 4, r.manager.snapshot().tracks.size)
        }
        rig { r ->
            publishOldQueue(r)
            r.bridge.startQueuePlayback(newList(), 1)
            r.bridge.dispatchQueueEvent(QueueEvent.SetRepeatMode(RepeatMode.ALL))
            assertEquals("the repeat change applied", RepeatMode.ALL, r.coordinator.snapshot().repeatMode)
        }
    }

    /**
     * TA1 (what tested): A plain skip window, no pick anywhere: old queue published, `skipNext` through the real bridge
     *   enters its cut (pending, not landed), then JumpTo(0) is dispatched. The jump applies: the pointer moves to the
     *   first track z and a second cut is entered. Only JumpTo is asserted; RemoveTrack, RemoveTrackByEntryId and
     *   MoveTrack in a skip's window are not.
     * TA2 (user-observable): Tapping a song on the rail during a skip's changeover still jumps to it, as before this
     *   rite. (The other three rail edits in a skip's window are not proved here.)
     * TA3 (semantics): I-UC-9 (nothing else moves) and I-UC-11 (the guard is derived from a queue LOAD newer than the last
     *   publish; a skip loads nothing, so no epoch gap exists for any of the four). Fails if the guard drops JumpTo in
     *   a skip's window.
     */
    @Test
    fun `a plain skip window is untouched by the guard`() = rig { r ->
        publishOldQueue(r)
        setField(r.bridge, "queueMode", true)
        r.bridge.skipNext()
        assertEquals("fixture: the skip's cut was entered", 1, r.cuts.size)
        assertTrue("fixture: the cut is pending", r.coordinator.isImmediateCutPending)
        r.bridge.dispatchQueueEvent(QueueEvent.JumpTo(0))
        assertSame("the jump applied", z, r.manager.currentTrack())
        assertEquals("and entered its own cut", 2, r.cuts.size)
    }

    /**
     * TA1 (what tested): In a pick's window an AppendTracks (not named by the guard) applies and publishes the new queue
     *   (the publisher's queue then names the pick as current); a JumpTo(0) dispatched after that publish applies (the
     *   pointer moves to the new queue's first entry).
     * TA2 (user-observable): Once the screen has been given the picked queue by any route, rail taps are live again.
     * TA3 (semantics): I-UC-11 ("Any publish of the new queue (the cut's, a fall-through's, or any other) ends it").
     *   Fails if the guard outlives a publish that is not the cut's.
     */
    @Test
    fun `any publish of the new queue ends the guard`() = rig { r ->
        publishOldQueue(r)
        val new = newList()
        r.bridge.startQueuePlayback(new, 1)
        r.bridge.dispatchQueueEvent(QueueEvent.AppendTracks(listOf(req("extra", 900L))))
        assertSame("fixture: the append published the new queue", new[1], r.publisher.diagnostics.value.queue!!.currentTrack)
        r.bridge.dispatchQueueEvent(QueueEvent.JumpTo(0))
        assertSame("the jump applied", new[0], r.manager.currentTrack())
    }

    // ---- a rail event after a COLD pick (the guard is epoch-derived, and a cold pick loads a queue too) ----

    /**
     * TA1 (what tested): Old queue published, then a COLD pick (a non-continuous `PlayQueue` taken straight from the
     *   coordinator, its commands run one by one through the bridge's real executor). While the commands before the
     *   cold path's own `PublishSnapshot` have run and that publish has not, each of JumpTo, RemoveTrack,
     *   RemoveTrackByEntryId and MoveTrack is put to the real guard and is dropped. After that publish runs, none is.
     * TA2 (user-observable): Only the guard's verdict is proved: in the instant between a cold pick's queue load and its
     *   own publish a rail edit addressed against the old display is held back; once the cold path has published the new
     *   queue the edits are accepted.
     * TA3 (semantics): I-UC-11 on the cold arm (Logis P2-5): the guard is epoch-derived, so it covers any queue load, and
     *   the cold path's own publish ends it. Fails if the guard stays up after the cold publish or is not up before it.
     *   Cold-arm commands are run directly, not through `startQueuePlayback`, because the instant is not reachable
     *   through it on one thread; the next test goes through it.
     */
    @Test
    fun `after a cold pick the stale rail guard stands only until the cold path publishes`() {
        for (name in guardedNames) rig { r ->
            publishOldQueue(r)
            val cmds = r.coordinator.onEvent(QueueEvent.PlayQueue(newList(), 0))
            val publishAt = cmds.indexOfFirst { it is QueueCommand.PublishSnapshot }
            assertTrue("fixture: the cold path ends in its own publish", publishAt > 0 && cmds.any { it is QueueCommand.StartTrack })
            cmds.take(publishAt).forEach { execute(r, it) }
            assertTrue("$name: dropped before the cold publish", guardDrops(r, railEvent(name, r.aEntryId)))
            execute(r, cmds[publishAt])
            assertFalse("$name: applies after the cold publish", guardDrops(r, railEvent(name, r.aEntryId)))
        }
    }

    /**
     * TA1 (what tested): Old queue published, the session paused, a pick through the real `startQueuePlayback` (the cold
     *   start: one StopSession, no cut), whose commands have all run. The new queue is published (the publisher's queue is
     *   the picked queue, current the first track), and a JumpTo(2) dispatched afterwards applies: the pointer moves to
     *   the new queue's third track.
     * TA2 (user-observable): After a pick made while paused, once the new queue is on screen a tap on the rail jumps to
     *   the tapped song as it always did.
     * TA3 (semantics): I-UC-11 and I-UC-3 (a cold pick's behaviour is today's): the cold path's own publish lifts the
     *   guard, so the cure leaves no cold-arm rail edit dropped for good. Fails if a rail event after a completed cold
     *   pick is dropped.
     */
    @Test
    fun `a rail event after a completed cold pick applies normally`() = rig { r ->
        publishOldQueue(r)
        (r.session.javaClass.getDeclaredField("pauseRequested").also { it.isAccessible = true }.get(r.session) as AtomicBoolean).set(true)
        val new = newList()
        r.bridge.startQueuePlayback(new, 0)
        assertEquals("fixture: the cold start", 1, r.stops.get())
        assertSame("fixture: the cold path published the picked queue", new[0], r.publisher.diagnostics.value.queue!!.currentTrack)
        assertFalse("the guard is down", guardDrops(r, QueueEvent.JumpTo(2)))
        r.bridge.dispatchQueueEvent(QueueEvent.JumpTo(2))
        assertSame("the jump applied", new[2], r.manager.currentTrack())
    }

    // ---- fromOverride ----

    /**
     * TA1 (what tested): The sounding a has been REMOVED from the queue inside its commit window (the pointer names the
     *   committed b, a's record is unpushed, ledger 1), then a cut pick is made in a rig whose door falls through at once
     *   (no spec). The transition event of that fall-through names `fromTrack` = a, and the cut is entered once.
     * TA2 (user-observable): Removing the playing song from the queue and then picking another still records the song that
     *   was heard as ended, and never credits the not-yet-heard next song as played.
     * TA3 (semantics): Cure pass (b) `PlayQueue.fromOverride` (the pointer return fails when a left the queue, so the
     *   coordinator's current is b) and I-ST-4 (a command in the window carries fromTrack = the audible track). Fails
     *   if `fromTrack` is b.
     */
    @Test
    fun `a pick after the sounding track was removed in its window cuts from the sounding track`() = rig(removedWindow = true, specAvailable = false) { r ->
        assertSame("fixture: the pointer names the committed b", b, r.manager.currentTrack())
        r.bridge.startQueuePlayback(newList(), 0)
        assertEquals(1, r.cuts.size)
        assertSame("from is the heard track", a, r.publisher.trackTransitions.replayCache.last().fromTrack)
    }

    // ---- cure pass: the withdrawal on the float arm ----

    /**
     * TA1 (what tested): On the FLOAT swappable (the real Wide arm) with a swap staged and a drain extension of 500 frames
     *   recorded for the current generation (the session's target 1500, its drain-swap signal raised), a cut pick leaves:
     *   the pending swap cancelled, the extension record claimed (null), the target back at 1000 (the extension reversed
     *   once), and the drain-swap signal cleared. (The rig has no spec, so the cut's own pin of the target never runs.)
     * TA2 (user-observable): A gapless hand-over lined up for the replaced queue neither plays nor leaves the old song's
     *   session longer than its own track, so the new song's cut is not pre-empted by a phantom drain.
     * TA3 (semantics): Juris P1-1 and I-UC-5 (no staged swap survives), the Sounding Track G2 withdrawal body shared by
     *   the pick (`withdrawStagedSwapLocked`). Fails if the extension is not reversed, is reversed twice, or the signal
     *   stays raised.
     */
    @Test
    fun `a cut pick on the float arm cancels the swap, reverses the extension and clears the signal`() = rig(floatSwap = true, extension = 500L, specAvailable = false) { r ->
        val target = r.session.javaClass.getDeclaredField("_targetFrames").also { it.isAccessible = true }.get(r.session) as AtomicLong
        val signal = r.session.javaClass.getDeclaredField("_drainSwapPending").also { it.isAccessible = true }.get(r.session) as AtomicBoolean
        assertTrue("fixture", r.floatSwappable!!.hasPendingSwap && target.get() == 1_500L && signal.get())
        r.bridge.startQueuePlayback(newList(), 0)
        assertFalse("swap cancelled", r.floatSwappable.hasPendingSwap)
        assertNull("record claimed", (QueueEventBridge::class.java.getDeclaredField("stagedDrainExtension").also { it.isAccessible = true }.get(r.bridge) as AtomicReference<*>).get())
        assertEquals("extension reversed once", 1_000L, target.get())
        assertFalse("signal cleared", signal.get())
    }

    // ---- cure pass: the stamp's target is clamped like the load ----

    /**
     * TA1 (what tested): A pick whose start index is out of range (99 and -5 over three songs) cuts to the clamped song
     *   (the last, the first), and the stamp is honoured for that song's URI.
     * TA2 (user-observable): A stale or out-of-range index still fades into the song that actually starts.
     * TA3 (semantics): I-UC-4 (the fade's target is the cut's target; the load clamps with `coerceIn`, so the stamp
     *   target must too). Fails if the stamp names another song or none.
     */
    @Test
    fun `an out-of-range start index stamps the clamped song`() {
        for ((start, expected) in listOf(99 to 2, -5 to 0)) rig { r ->
            val new = newList()
            r.bridge.startQueuePlayback(new, start)
            assertEquals("start=$start", listOf(new[expected].id), r.cuts.toList())
            assertEquals("start=$start", 24_000L, take(r, new[expected].uriString))
        }
    }

    /**
     * TA1 (what tested): A NORMAL drain-swap commit window (no pick): the pointer names the committed b, a's record is
     *   unpushed, and the snapshot the bridge publishes names a at its own index 1 with z before it and b next.
     * TA2 (user-observable): In the last seconds of a song with the next lined up gaplessly, the now-playing view still
     *   shows the song being heard, exactly as before the pick rite.
     * TA3 (semantics): I-ST-10 / Sounding Track G1 (a window snapshot names the sounding track) is unchanged by the
     *   Unbroken Choice rite (the pick's override is struck; this derivation is the Sounding Track's alone); I-UC-9
     *   (nothing else moves). Fails if a plain window stops naming the sounding track.
     */
    @Test
    fun `a plain commit window still publishes the sounding track at its own index`() = rig(removedWindow = false) { r ->
        check(r.manager.advanceTo(b))
        QueueEventBridge::class.java.getDeclaredField("audibleFromUnpushed").also { it.isAccessible = true }
            .set(r.bridge, QueueEventBridge.AudibleFrom(a, r.aEntryId))
        r.ledger.set(1)
        val snap = publishedNow(r)
        assertSame(a, snap.currentTrack)
        assertEquals(1, snap.currentIndex)
        assertSame(z, snap.previousTrack)
        assertSame(b, snap.nextTrack)
    }

    // ---- a commit that lands between a tap's cancel and its dispatch ----

    private val c = req("c", 4L)

    private fun bridgeValue(r: Rig, name: String): Any? =
        QueueEventBridge::class.java.getDeclaredField(name).also { it.isAccessible = true }.get(r.bridge)

    private fun unpushedFlag(r: Rig) = bridgeValue(r, "audibleFromUnpushed") as QueueEventBridge.AudibleFrom?

    private fun withdrawnId(r: Rig) = bridgeValue(r, "withdrawnCommitEntryId") as Long?

    private fun pauseSession(r: Rig) =
        (r.session.javaClass.getDeclaredField("pauseRequested").also { it.isAccessible = true }.get(r.session) as AtomicBoolean).set(true)

    private fun lastTransition(r: Rig) = r.publisher.trackTransitions.replayCache.last()

    /** Queue [z, a, b, c]: b is no longer the last track. */
    private fun withTail(r: Rig) = r.manager.addTrack(c)

    /**
     * What a drain-swap commit's queue hold leaves: the pointer on b, the count raised and a's audible-from entry taken (as a pushed
     * transition, or as the unpushed flag when [pushed] is false); with [soundingGone] a has left the queue too.
     */
    private fun commitLands(r: Rig, pushed: Boolean = true, soundingGone: Boolean = false) {
        synchronized(r.bridge.queueLock) {
            check(r.manager.advanceTo(b))
            val toEntryId = r.manager.currentEntryId()
            val from = audibleFromAtCommit(a, r.aEntryId)
            r.ledger.incrementAndGet()
            if (pushed) {
                r.bridge.pendingTransitions.addLast(QueueEventBridge.PendingTransition(
                    generation = r.coordinator.currentGeneration.get(), newTrackOffsetFrames = 0, newDurationFrames = 1,
                    trackName = b.displayName, request = b, sourceMetadata = null, fileDurationMs = null, fromTrack = a,
                    epoch = epoch(r), displayCommands = emptyList(), audibleFromCommit = from != null,
                    fromEntryId = r.aEntryId, toEntryId = toEntryId,
                ))
            } else {
                setField(r.bridge, "audibleFromUnpushed", from)
            }
            if (soundingGone) r.manager.removeTrack(r.manager.indexOfTrack(a))
        }
    }

    /** Runs [act] once, right after the next `cancelSpeculation` has finished its hold: between a tap's cancel and its dispatch. */
    private fun afterCancel(r: Rig, act: () -> Unit) {
        var armed = true
        r.bridge.onNormalizationBoundaryCleared = { if (armed) { armed = false; act() } }
    }

    /** The seams `applyBoundaryTransition` reads, which the dispatch rig leaves unset. */
    private fun stubBoundarySeams(r: Rig) {
        setField(r.bridge, "setTrackOffsetFrames", { _: Long -> })
        setField(r.bridge, "setCurrentTrackDurationFrames", { _: Long -> })
        setField(r.bridge, "getScrobbleListener", { null })
        setField(r.bridge, "setScrobbleEndedViaTransition", { _: Boolean -> })
        setField(r.bridge, "setActiveScrobbleMetadata", { _: com.voxmachinaaudio.player.audio.scrobble.ScrobbleMetadata? -> })
    }

    private class Navigation(val name: String, val tap: (Rig) -> Unit, val startedFromSounding: (Rig, String) -> Unit)

    private fun navigations(): List<Navigation> = listOf(
        Navigation("PlayQueue",
            { r -> r.bridge.cancelSpeculation(); r.bridge.dispatchQueueEvent(QueueEvent.PlayQueue(newList(), 1, continuous = true)) },
            { r, label -> assertSame("$label: the transition starts from a", a, lastTransition(r).fromTrack) }),
        Navigation("SkipNext", { r -> r.bridge.skipNext() }, { r, label ->
            assertSame("$label: the transition starts from a", a, lastTransition(r).fromTrack)
            assertSame("$label: the transition goes to b", b, lastTransition(r).toTrack)
        }),
        Navigation("SkipPrevious", { r -> r.bridge.skipPrevious(0L) }, { r, label ->
            assertSame("$label: the transition starts from a", a, lastTransition(r).fromTrack)
            assertSame("$label: the transition goes to z", z, lastTransition(r).toTrack)
        }),
        Navigation("JumpTo", { r -> r.bridge.jumpToQueueIndex(0) }, { r, label ->
            assertSame("$label: the transition starts from a", a, lastTransition(r).fromTrack)
            assertSame("$label: the transition goes to z", z, lastTransition(r).toTrack)
        }),
        Navigation("Stop", { r -> r.bridge.cancelSpeculation(); r.bridge.dispatchQueueEvent(QueueEvent.Stop) }, { r, label ->
            assertSame("$label: the pointer is on a", a, r.manager.currentTrack())
        }),
        Navigation("RestartCurrentAtFrame",
            { r -> r.bridge.cancelSpeculation(); r.bridge.dispatchQueueEvent(QueueEvent.RestartCurrentAtFrame(44_100L)) },
            { r, label -> assertSame("$label: the pointer is on a", a, r.manager.currentTrack()) }),
        Navigation("RestartCurrentAtPositionMs",
            { r -> r.bridge.cancelSpeculation(); r.bridge.dispatchQueueEvent(QueueEvent.RestartCurrentAtPositionMs(5_000L)) },
            { r, label -> assertSame("$label: the pointer is on a", a, r.manager.currentTrack()) }),
    )

    /**
     * Each of the seven navigations, with a commit landed after its cancel (pushed, or still in the commit-to-push stretch),
     * leaves an empty ledger, one generation bump and the pointer returned to a before it acts.
     */
    @Test
    fun `a navigation that a commit outran leaves an empty ledger and starts from the sounding track`() {
        for (pushed in listOf(true, false)) for (row in navigations()) rig(specAvailable = false) { r ->
            val label = "${row.name}${if (pushed) "" else " (unpushed)"}"
            setField(r.bridge, "queueMode", true)
            withTail(r)
            val genBefore = r.coordinator.currentGeneration.get()
            var epochAtLanding = -1
            afterCancel(r) { epochAtLanding = epoch(r); commitLands(r, pushed = pushed) }
            row.tap(r)
            assertTrue("$label: the commit landed in the gap", epochAtLanding >= 0)
            assertEquals("$label: the count is empty", 0, r.ledger.get())
            assertTrue("$label: no transition is pending", r.bridge.pendingTransitions.isEmpty())
            assertNull("$label: the audible-from flag is clear", unpushedFlag(r))
            assertNull("$label: no window removal is recorded", withdrawnId(r))
            assertEquals("$label: one generation bump", genBefore + 1, r.coordinator.currentGeneration.get())
            assertEquals("$label: the fence followed the cancel", epochAtLanding + 1, epoch(r))
            row.startedFromSounding(r, label)
        }
    }

    /** A Next whose commit landed after its cancel cuts to the sounding track's successor, not to the track after it. */
    @Test
    fun `a next that a commit outran cuts to the sounding track's successor`() = rig { r ->
        setField(r.bridge, "queueMode", true)
        withTail(r)
        afterCancel(r) { commitLands(r) }
        r.bridge.skipNext()
        assertEquals("the cut goes to b, not c", listOf(b.id), r.cuts.toList())
        assertSame(b, r.manager.currentTrack())
        assertEquals(0, r.ledger.get())
    }

    /** A Jump to the sounding track's own index, with a commit landed after its cancel, cuts a to a and leaves an empty ledger. */
    @Test
    fun `a jump to the sounding track that a commit outran restarts it`() = rig(specAvailable = false) { r ->
        setField(r.bridge, "queueMode", true)
        val genBefore = r.coordinator.currentGeneration.get()
        afterCancel(r) { commitLands(r) }
        r.bridge.jumpToQueueIndex(1)
        assertEquals("the jump is a cut, not the same-index short-circuit", listOf(a.id), r.cuts.toList())
        assertSame(a, lastTransition(r).fromTrack)
        assertSame(a, lastTransition(r).toTrack)
        assertEquals(genBefore + 1, r.coordinator.currentGeneration.get())
        assertEquals(0, r.ledger.get())
        assertTrue(r.bridge.pendingTransitions.isEmpty())
    }

    /** A jump whose commit landed after its cancel still cuts when the sounding track has left the queue and the pointer return failed. */
    @Test
    fun `a jump that a commit outran still cuts when the sounding track is gone`() = rig(specAvailable = false) { r ->
        setField(r.bridge, "queueMode", true)
        val genBefore = r.coordinator.currentGeneration.get()
        afterCancel(r) { commitLands(r, soundingGone = true) }
        r.bridge.jumpToQueueIndex(1)
        assertSame("the return failed: the pointer stays on b", b, r.manager.currentTrack())
        assertEquals("a cut, though the index is the pointer's own", listOf(b.id), r.cuts.toList())
        assertEquals(genBefore + 1, r.coordinator.currentGeneration.get())
        assertEquals(0, r.ledger.get())
        assertTrue(r.bridge.pendingTransitions.isEmpty())
        assertNull(unpushedFlag(r))
    }

    /** A continuous pick whose commit landed after its cancel leaves an empty ledger, so the next boundary publishes the track that follows the pick. */
    @Test
    fun `a pick that a commit outran leaves no transition for the next boundary to take first`() = rig { r ->
        stubBoundarySeams(r)
        val new = newList()
        afterCancel(r) { commitLands(r) }
        r.bridge.startQueuePlayback(new, 1)
        assertEquals("the pick cut", listOf(new[1].id), r.cuts.toList())
        assertEquals(0, r.ledger.get())
        assertTrue(r.bridge.pendingTransitions.isEmpty())
        land(r, a, new[1])
        assertSame(new[1], r.publisher.diagnostics.value.queue!!.currentTrack)

        val gen = r.coordinator.currentGeneration.get()
        synchronized(r.bridge.queueLock) {
            val displayCommands = r.coordinator.commitDrainSwap(new[1], new[2], gen)
            r.ledger.incrementAndGet()
            r.bridge.pendingTransitions.addLast(QueueEventBridge.PendingTransition(
                generation = gen, newTrackOffsetFrames = 0, newDurationFrames = 1, trackName = new[2].displayName, request = new[2],
                sourceMetadata = null, fileDurationMs = null, fromTrack = new[1], epoch = epoch(r), displayCommands = displayCommands,
                audibleFromCommit = true, fromEntryId = null, toEntryId = r.manager.currentEntryId(),
            ))
        }
        r.bridge.handleBoundaryEvent(epoch(r))
        assertSame("the first boundary names the track after the pick", new[2], r.publisher.diagnostics.value.queue!!.currentTrack)
    }

    /** A cold pick that finds a commit pending fences it, so removing the new current track is the ordinary removal. */
    @Test
    fun `after a cold pick over a pending commit removing the new current track is the ordinary removal`() = rig { r ->
        pauseSession(r)
        commitLands(r)
        val new = newList()
        r.bridge.startQueuePlayback(new, 1)
        assertEquals("fixture: the pick was the cold start", 1, r.stops.get())
        assertEquals("the pick fenced the pending commit", 0, r.ledger.get())
        assertTrue(r.bridge.pendingTransitions.isEmpty())
        assertNull(unpushedFlag(r))
        assertSame(new[1], r.manager.currentTrack())
        assertEquals("the epoch moved by exactly one, the cold fence's bump", 1, epoch(r))

        r.bridge.removeFromQueueByEntryId(r.manager.currentEntryId()!!)
        assertEquals("the removal stopped the session, as a current-track removal does", 2, r.stops.get())
        assertNull("no committed-track removal was recorded", withdrawnId(r))
        assertEquals(2, r.manager.snapshot().tracks.size)
    }

    /** A skip's fade stamp reads 0 when a commit landed after the tap's cancel. The honoured stamp with no commit is the next test's. */
    @Test
    fun `a skip fade stamp is refused when a commit outran the skip`() = rig { r ->
        setField(r.bridge, "queueMode", true)
        afterCancel(r) { commitLands(r) }
        r.bridge.skipNext()
        assertEquals("the commit landed: the stamp is read as 0", 0L, take(r, b.uriString))
    }

    /**
     * With no commit landed, a tap bumps the epoch once, a pick and a skip keep their stamps, a same-index jump short-circuits,
     * and Stop and both restarts, with an empty ledger, move the epoch only by the tap's own cancel, bump the generation once
     * and leave the pointer on the sounding track.
     */
    @Test
    fun `with no commit landed each tap bumps the epoch once and a same-index jump short-circuits`() {
        val taps: List<Triple<String, (Rig) -> Unit, Pair<String, OneFilePlaybackRequest>>> = listOf(
            Triple("SkipNext", { r: Rig -> r.bridge.skipNext() }, "b" to b),
            Triple("SkipPrevious", { r: Rig -> r.bridge.skipPrevious(0L) }, "z" to z),
            Triple("JumpTo", { r: Rig -> r.bridge.jumpToQueueIndex(0) }, "z" to z),
        )
        for ((name, tap, target) in taps) rig { r ->
            setField(r.bridge, "queueMode", true)
            val genBefore = r.coordinator.currentGeneration.get()
            tap(r)
            assertEquals("$name: one epoch bump", 1, epoch(r))
            assertEquals("$name: one generation bump", genBefore + 1, r.coordinator.currentGeneration.get())
            assertEquals("$name: the stamp is honoured for ${target.first}", 24_000L, take(r, target.second.uriString))
        }
        rig { r ->
            val new = newList(); val genBefore = r.coordinator.currentGeneration.get()
            r.bridge.startQueuePlayback(new, 1)
            assertEquals("pick: one epoch bump", 1, epoch(r))
            assertEquals("pick: one generation bump", genBefore + 1, r.coordinator.currentGeneration.get())
            assertEquals("pick: the stamp is honoured", 24_000L, take(r, new[1].uriString))
        }
        rig { r ->
            setField(r.bridge, "queueMode", true)
            val genBefore = r.coordinator.currentGeneration.get()
            r.bridge.jumpToQueueIndex(1)
            assertEquals("same-index jump: the tap's cancel still bumps the epoch once", 1, epoch(r))
            assertEquals("same-index jump: no generation bump", genBefore, r.coordinator.currentGeneration.get())
            assertTrue("same-index jump: no cut", r.cuts.isEmpty())
        }
        val inPlace: List<Pair<String, QueueEvent>> = listOf(
            "Stop" to QueueEvent.Stop,
            "RestartCurrentAtFrame" to QueueEvent.RestartCurrentAtFrame(44_100L),
            "RestartCurrentAtPositionMs" to QueueEvent.RestartCurrentAtPositionMs(5_000L),
        )
        for ((name, event) in inPlace) rig(specAvailable = false) { r ->
            setField(r.bridge, "queueMode", true)
            val genBefore = r.coordinator.currentGeneration.get()
            r.bridge.cancelSpeculation()
            r.bridge.dispatchQueueEvent(event)
            assertEquals("$name: the epoch moved by the tap's own cancel alone", 1, epoch(r))
            assertEquals("$name: the ledger is empty", 0, r.ledger.get())
            assertEquals("$name: one generation bump", genBefore + 1, r.coordinator.currentGeneration.get())
            assertSame("$name: the pointer is unmoved", a, r.manager.currentTrack())
        }
    }

    /** A removal of the committed track, a withdrawn-commit boundary, a pacing tick and a prewarm update leave a pending ledger and the epoch as they found them. */
    @Test
    fun `a removal or a withdrawn-commit boundary with a commit pending is not fenced`() {
        for (byId in listOf(false, true)) rig { r ->
            commitLands(r)
            val genBefore = r.coordinator.currentGeneration.get()
            val bId = r.manager.currentEntryId()!!
            r.bridge.dispatchQueueEvent(
                if (byId) QueueEvent.RemoveTrackByEntryId(bId) else QueueEvent.RemoveTrack(r.manager.snapshot().currentIndex),
            )
            assertEquals("byId=$byId: the committed-track removal stops nothing", 0, r.stops.get())
            assertEquals("byId=$byId: the commit is still pending", 1, r.ledger.get())
            assertEquals("byId=$byId: the epoch is untouched", 0, epoch(r))
            assertEquals("byId=$byId: no generation bump", genBefore, r.coordinator.currentGeneration.get())
            assertEquals("byId=$byId: the removal is recorded", bId, withdrawnId(r))
        }
        rig { r ->
            commitLands(r)
            val genBefore = r.coordinator.currentGeneration.get()
            r.bridge.dispatchQueueEvent(QueueEvent.WithdrawnCommitBoundary(a, null, genBefore + 7))
            assertEquals("a stale boundary: the commit is still pending", 1, r.ledger.get())
            assertEquals("a stale boundary: the epoch is untouched", 0, epoch(r))
            assertEquals("a stale boundary: no generation bump", genBefore, r.coordinator.currentGeneration.get())
            r.bridge.dispatchQueueEvent(QueueEvent.WithdrawnCommitBoundary(a, null, genBefore))
            assertEquals("a live boundary: the dispatch does not clear the ledger", 1, r.ledger.get())
            assertEquals("a live boundary: the epoch is untouched", 0, epoch(r))
        }
        val others: List<Pair<String, QueueEvent>> = listOf(
            "PacingUpdate" to QueueEvent.PacingUpdate(
                framesEmitted = 0L, targetFrames = 10_000_000L, outputSampleRateHz = rate, pendingTransitionCount = 1,
            ),
            "PrewarmUpdated" to QueueEvent.PrewarmUpdated(PrewarmContext.Idle),
        )
        for ((name, event) in others) rig { r ->
            commitLands(r)
            val genBefore = r.coordinator.currentGeneration.get()
            r.bridge.dispatchQueueEvent(event)
            assertEquals("$name: the commit is still pending", 1, r.ledger.get())
            assertEquals("$name: the epoch is untouched", 0, epoch(r))
            assertEquals("$name: no generation bump", genBefore, r.coordinator.currentGeneration.get())
        }
    }
}
