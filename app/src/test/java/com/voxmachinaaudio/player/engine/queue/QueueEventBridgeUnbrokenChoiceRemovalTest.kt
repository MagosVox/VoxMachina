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
import org.junit.Assert.assertNotSame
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
 * Rite of the Unbroken Choice, G2 (`memory/completed/campaign_rite_of_the_unbroken_choice.md` section 6 G2.1 and G2.4,
 * as amended at G2 open: the removal defers its publish to the cut; invariants I-UC-3, I-UC-4, I-UC-5, I-UC-6, I-UC-7,
 * I-UC-10, I-UC-11): the BRIDGE half, path-level through the real `QueueEventBridge.removeFromQueue` /
 * `removeFromQueueByEntryId` over an Unsafe-allocated bridge shell, a real [QueueManager], [PlaybackQueueCoordinator],
 * [EngineDiagnosticsPublisher], [PassageHost], [SwappableDsdByteSource] / [SwappablePcmSource] and real DSD pipelines.
 *
 * The rig is a copy of the G1 rig in [QueueEventBridgeUnbrokenChoiceTest] (its minimal setup; that file is untouched),
 * generalised over the queue and the current track. DECLARED fakes (TA3): the bridge and session shells (the session
 * carries only the fields read); the scope, whose default dispatcher drops work (or, in the `runCollector` variant,
 * queues it for the test to pump, so the PrewarmController's mirror collector really runs), and whose IO launches park or
 * end silently, so no async fall-through races an assertion; the commit in flight. The native session's cut does not run.
 * OBSERVABLES: a cut is a call of `onDrainSwapSourcePrepared` (the T14 door's first act, recording the target song id);
 * a cold start is a `CoordinatorEvent.StopRequested`; the tap's cancel is the `cancellationEpoch` bump; the stamp is read
 * through the real `takeTappedSkipFadeFrames`; the published queue is the publisher's `queue`. The event's `continuous`
 * flag is not read directly: it shows as the coordinator's cut versus its StopSession.
 * Attestation standard: `Doctrine/test_attestation_charter.md`.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class QueueEventBridgeUnbrokenChoiceRemovalTest {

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

    private class FakeFloat : PcmFloatSource {
        override val sampleRateHz = 8_000
        override val channelCount = 2
        override val sourceBitDepth = 16
        override val isExhausted = false
        override fun readInterleaved(target: FloatArray, requestedFrames: Int) = 0
        override fun close() {}
    }

    private class Rig(
        val bridge: QueueEventBridge, val session: PacedStreamingSession, val manager: QueueManager,
        val coordinator: PlaybackQueueCoordinator, val publisher: EngineDiagnosticsPublisher, val ledger: AtomicInteger,
        val swappable: SwappableDsdByteSource, val staged: BufferedDsdByteSourcePipeline.Pipeline,
        val stagedReader: CountingDsdReader, val cuts: MutableList<Long>, val stops: AtomicInteger,
        val policy: AtomicReference<FidelityPolicy>, val hasSession: AtomicBoolean,
        val floatSwappable: SwappablePcmSource?, val currentEntryId: Long, val pump: () -> Unit,
    )

    private val z = req("z", 1L); private val a = req("a", 2L); private val b = req("b", 3L); private val c = req("c", 4L)
    private val sessionGeneration = 5L

    /**
     * [queue] / [current]: the loaded queue and the track the pointer names (default [z, a, b], a). [specAvailable] false:
     * the T14 door falls through at once. [floatSwap] / [extension]: a float swappable with a staged swap and a recorded
     * drain extension. [runCollector]: the scope QUEUES its work and the test runs it with `pump()`.
     */
    private fun rig(
        queue: List<OneFilePlaybackRequest> = listOf(z, a, b), current: OneFilePlaybackRequest? = null,
        shuffle: ShuffleMode = ShuffleMode.OFF, specAvailable: Boolean = true, floatSwap: Boolean = false,
        extension: Long = 0L, runCollector: Boolean = false, block: (Rig) -> Unit,
    ) {
        val manager = QueueManager(queue, shuffleMode = shuffle).also { check(it.advanceTo(current ?: a)) }
        val currentEntryId = manager.currentEntryId()!!
        val coordinator = PlaybackQueueCoordinator(manager)
        coordinator.currentGeneration.set(sessionGeneration)
        PlaybackQueueCoordinator::class.java.getDeclaredField("_sessionActive").also { it.isAccessible = true }.set(coordinator, true)
        val publisher = EngineDiagnosticsPublisher()

        val host = PassageHost(2, 256, rate).also { it.adoptSkipSegment(com.voxmachinaaudio.player.engine.session.allocateSkipSegment(spec, 256)!!, spec) }
        val session = unsafe.allocateInstance(PacedStreamingSession::class.java) as PacedStreamingSession
        setField(session, "spec", spec)
        setField(session, "passageConfig", PassageConfig(
            transitionSeconds = 0, skipSeconds = 3, nextEntryId = null, nextDurationFrames = null, outgoingDurationFrames = null,
            outputRateHz = rate, naturalEligible = false, skipEligible = true,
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
        val ledger = AtomicInteger(0)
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
        f("queueMode", true)
        f("getActiveSession", { if (hasSession.get()) session else null })
        f("getActiveSessionSpec", { if (specAvailable) spec else null })
        f("getActiveFidelityPolicy", { policy.get() })
        f("getActiveSwappableSource", { floatSwappable }); f("getActiveSwappableByteSource", { null })
        f("getActiveSwappableDsdByteSource", { swappable })
        f("setRecoveryBookmark", { _: Any? -> }); f("setPendingRecoverySeekMs", { _: Long? -> })
        f("setPendingStartSeekFrame", { _: Long? -> }); f("setPendingStartSeekPositionMs", { _: Long? -> })
        f("dispatchCoordinatorEvent", { e: CoordinatorEvent -> if (e == CoordinatorEvent.StopRequested) stops.incrementAndGet(); Unit })
        f("getWideOutputTargetLive", { com.voxmachinaaudio.player.common.WideOutputTarget.AUTO })
        f("getTrialJob", { parked })
        f("getCurrentSpec", { throw CancellationException("test: the cut's build ends silently") })
        bridge.onDrainSwapSourcePrepared = { id, _ -> cuts += id }

        val r = Rig(bridge, session, manager, coordinator, publisher, ledger, swappable, staged, stagedReader, cuts, stops, policy, hasSession, floatSwappable, currentEntryId, pump)
        try { block(r) } finally {
            scope.cancel(); parked.cancel()
            slot.getAndSet(null)?.let { runCatching { it.stopAndJoin() } }
            swappable.cancelPendingSwap()
            runCatching { staged.stopAndJoin() }; runCatching { pipelineA.stopAndJoin() }
        }
    }

    // ---- helpers over the real private members ----

    private fun slotOf(r: Rig): AtomicReference<*> = QueueEventBridge::class.java.getDeclaredField("pendingStagedDsdPipeline").also { it.isAccessible = true }.get(r.bridge) as AtomicReference<*>
    private fun epoch(r: Rig) = (QueueEventBridge::class.java.getDeclaredField("cancellationEpoch").also { it.isAccessible = true }.get(r.bridge) as AtomicInteger).get()
    private fun bridgeField(r: Rig, name: String) = QueueEventBridge::class.java.getDeclaredField(name).also { it.isAccessible = true }.get(r.bridge)
    private fun pauseFlag(r: Rig) = r.session.javaClass.getDeclaredField("pauseRequested").also { it.isAccessible = true }.get(r.session) as AtomicBoolean

    private fun take(r: Rig, uri: String): Long =
        QueueEventBridge::class.java.getDeclaredMethod("takeTappedSkipFadeFrames", SessionPayload::class.java, String::class.java)
            .also { it.isAccessible = true }.invoke(r.bridge, unsafe.allocateInstance(SessionPayload.FloatPayload::class.java), uri) as Long

    private fun idOf(r: Rig, t: OneFilePlaybackRequest): Long = r.manager.displayOrderSnapshot().first.single { it.request === t }.entryId

    private fun execute(r: Rig, command: QueueCommand) {
        QueueEventBridge::class.java.getDeclaredMethod("executeQueueCommand", QueueCommand::class.java)
            .also { it.isAccessible = true }.invoke(r.bridge, command)
    }

    private fun publishNow(r: Rig): com.voxmachinaaudio.player.audio.diagnostics.QueueSnapshot {
        execute(r, QueueCommand.PublishSnapshot(r.coordinator.snapshot()))
        return r.publisher.diagnostics.value.queue!!
    }

    private fun land(r: Rig, from: OneFilePlaybackRequest, to: OneFilePlaybackRequest) {
        val gen = r.coordinator.currentGeneration.get()
        r.coordinator.commitImmediateCut(from, to, gen).forEach { execute(r, it) }
        r.coordinator.clearImmediateCutPending(gen)
    }

    private fun guardDrops(r: Rig, event: QueueEvent): Boolean =
        QueueEventBridge::class.java.getDeclaredMethod("dropsStaleRailEvent", QueueEvent::class.java)
            .also { it.isAccessible = true }.invoke(r.bridge, event) as Boolean

    private fun publishedLoadEpochOf(r: Rig): Long =
        QueueEventBridge::class.java.getDeclaredField("publishedLoadEpoch").also { it.isAccessible = true }.getLong(r.bridge)

    @Suppress("UNCHECKED_CAST")
    private fun controllerFlow(r: Rig): MutableStateFlow<PrewarmContext> =
        PrewarmController::class.java.getDeclaredField("_context").also { it.isAccessible = true }
            .get(r.bridge.prewarmController!!) as MutableStateFlow<PrewarmContext>

    /** Removes [t] through the named public entry: "raw" by its current raw index, "id" by its entry id. */
    private fun remove(r: Rig, entry: String, t: OneFilePlaybackRequest) {
        if (entry == "raw") r.bridge.removeFromQueue(r.manager.indexOfTrack(t)) else r.bridge.removeFromQueueByEntryId(idOf(r, t))
    }

    private val entries = listOf("raw", "id")

    // ---- 7. the discriminator ----

    private enum class Expect { COLD_STOP, SHAPE_ONLY }

    private class Row(val label: String, val queue: List<OneFilePlaybackRequest>, val removed: OneFilePlaybackRequest, val expect: Expect, val arrange: (Rig) -> Unit)

    /**
     * TA1 (what tested): Through the real `removeFromQueue` (raw index) and `removeFromQueueByEntryId` (entry id) on a
     *   live session with a staged DSD swap, each continuous term made false ALONE: no PacedStreamingSession, each
     *   non-WIDE policy, the structural latch, paused, a commit window (ledger count 1 with no audible-from, and an
     *   audible-from with count 0), the removed entry not current, and the queue holding only the removed track. In every
     *   row the call is today's: current removals issue one StopSession and no cut, a non-current removal issues neither;
     *   in all rows no cancelSpeculation (epoch 0), no stamp (the target URI reads 0), no cut, the staged pipeline and
     *   swap untouched, and the generation moves exactly as today (+1 for a current removal, 0 otherwise).
     * TA2 (user-observable): A removal while paused, off Wide, latched, inside the changeover window, of a song that is
     *   not playing, or of the only song keeps the behaviour it always had; nothing about them moves.
     * TA3 (semantics): I-UC-3 (every refused removal is byte-for-byte today's) and G2.1 (the same G1 discriminator plus
     *   current, no commit window, more than one track), both entries (Juris P2-5). Fails if any single term is dropped
     *   from the decision or the refused path gained a cancel, a stamp or a withdrawal.
     */
    @Test
    fun `each discriminator term false alone leaves today's removal untouched on both entries`() {
        val rows: List<Row> = listOf(
            Row("no session", listOf(z, a, b), a, Expect.COLD_STOP) { r -> r.hasSession.set(false) },
            Row("latch set", listOf(z, a, b), a, Expect.COLD_STOP) { r -> r.coordinator.structuralConfigStale = true },
            Row("paused", listOf(z, a, b), a, Expect.COLD_STOP) { r -> pauseFlag(r).set(true) },
            Row("ledger count 1, no audible-from", listOf(z, a, b), a, Expect.COLD_STOP) { r -> r.ledger.set(1) },
            Row("audible-from set, count 0", listOf(z, a, b), a, Expect.COLD_STOP) { r ->
                setField(r.bridge, "audibleFromUnpushed", QueueEventBridge.AudibleFrom(z, idOf(r, z)))
            },
            Row("removed entry not current", listOf(z, a, b), z, Expect.SHAPE_ONLY) { },
            Row("only track", listOf(a), a, Expect.COLD_STOP) { },
        ) + FidelityPolicy.values().filter { it != FidelityPolicy.WIDE }.map { p ->
            Row("policy $p", listOf(z, a, b), a, Expect.COLD_STOP) { r -> r.policy.set(p) }
        }
        for (entry in entries) for (row in rows) rig(queue = row.queue, current = a) { r ->
            val label = "$entry / ${row.label}"
            row.arrange(r)
            val genBefore = r.coordinator.currentGeneration.get()
            val removedUri = row.removed.uriString
            remove(r, entry, row.removed)
            when (row.expect) {
                Expect.COLD_STOP -> {
                    assertEquals("$label: the cold StopSession ran", 1, r.stops.get())
                    assertEquals("$label: one generation bump", genBefore + 1, r.coordinator.currentGeneration.get())
                }
                Expect.SHAPE_ONLY -> {
                    assertEquals("$label: no StopSession", 0, r.stops.get())
                    assertEquals("$label: no generation change", genBefore, r.coordinator.currentGeneration.get())
                }
            }
            assertTrue("$label: no cut", r.cuts.isEmpty())
            assertEquals("$label: no cancelSpeculation (epoch)", 0, epoch(r))
            assertEquals("$label: no stamp for the removed URI", 0L, take(r, removedUri))
            assertEquals("$label: no stamp for the neighbour", 0L, take(r, b.uriString))
            assertSame("$label: the staged pipeline is untouched", r.staged, slotOf(r).get())
            assertTrue("$label: the staged swap is untouched", r.swappable.hasPendingSwap)
            assertTrue("$label: the staged producer lives", r.staged.producerThread.isAlive)
            assertEquals("$label: the staged reader is not closed", 0, r.stagedReader.closes.get())
        }
    }

    /**
     * TA1 (what tested): With EVERY term true (WIDE, PacedStreamingSession, no latch, not paused, no commit window, the
     *   removed entry current, three tracks) over [z, a, b] with a current, through each entry: the T14 door is entered
     *   once for b's song id, no StopSession is issued, the tap's cancelSpeculation ran (epoch 1), the generation moved
     *   once, the immediate-cut flag is raised, the pointer is on b and a has left the queue; the stamp serves b's URI (24000
     *   frames).
     * TA2 (user-observable): Deleting the playing song from a playing Wide session changes songs through the
     *   transport-continuous cut with the skip fade, instead of stopping the DAC for a cold start.
     * TA3 (semantics): I-UC-7, I-UC-2's twin for the removal, and G2.1 (the tap trio and the cut-over run when the
     *   discriminator holds). Fails if the decision is false when all terms hold, the cut is not entered, or the cold
     *   StopSession is issued.
     */
    @Test
    fun `with every term true a current removal takes the cut on both entries`() {
        for (entry in entries) rig { r ->
            val genBefore = r.coordinator.currentGeneration.get()
            remove(r, entry, a)
            assertEquals("$entry: the door entered once, for b", listOf(b.id), r.cuts.toList())
            assertEquals("$entry: no cold StopSession", 0, r.stops.get())
            assertEquals("$entry: the tap cancelled speculation", 1, epoch(r))
            assertEquals("$entry: one bump", genBefore + 1, r.coordinator.currentGeneration.get())
            assertTrue("$entry: flag raised", r.coordinator.isImmediateCutPending)
            assertSame("$entry: pointer on b", b, r.manager.currentTrack())
            assertEquals("$entry: a has left the queue", listOf(z, b), r.manager.snapshot().tracks)
            assertEquals("$entry: the stamp serves b", 24_000L, take(r, b.uriString))
        }
    }

    // ---- 8. the P0 regression: a current removal inside a commit window keeps the G1-R route ----

    /**
     * TA1 (what tested): Queue [z, a, b, c], a commit a -> b replayed by hand: the pointer names b, the ledger count is
     *   1, the audible-from record is a. With every other discriminator term true, the committed b is removed through
     *   each entry. Nothing is tapped and nothing is cancelled: generation unchanged, `cancellationEpoch` 0, the load epoch
     *   unchanged, no cut, no StopSession, the ledger count still 1, no stamp for c or b, the staged pipeline and swap
     *   untouched, the immediate-cut flag clear. The G1-R record is made (the withdrawn commit is b's entry id, its
     *   successor c's), the pointer is placed on c, the audible track is still a, and the PUBLISHED queue names a as
     *   current. Then the boundary's event (`WithdrawnCommitBoundary(a, successor, generation)` on the real coordinator)
     *   yields one ImmediateCutSwap from a to c and no command starts b.
     * TA2 (user-observable): Swiping away the next song in the playing song's last seconds lets the playing song finish
     *   whole, and playback then moves on to the song after the deleted one; the deleted song never sounds.
     * TA3 (semantics): The campaign's P0-1 (Logis): inside a commit window the G1-R route (`removeCommittedCurrentLocked`)
     *   still sees its ledger, so the removal tap must not `cancelSpeculation`; I-UC-7's last sentence and the Sounding Track
     *   I-ST-2 / F1 (c). Fails if the tap cancels, stamps, cuts, stops, or withdraws the stage, or if B is made to sound.
     */
    @Test
    fun `a current removal inside a commit window keeps the Sounding Track route and the committed track never sounds`() {
        for (entry in entries) rig(queue = listOf(z, a, b, c), current = a) { r ->
            val aId = r.currentEntryId
            check(r.manager.advanceTo(b))
            val bId = r.manager.currentEntryId()!!
            val cId = idOf(r, c)
            r.ledger.set(1)
            setField(r.bridge, "audibleFromUnpushed", QueueEventBridge.AudibleFrom(a, aId))
            val genBefore = r.coordinator.currentGeneration.get()
            val loadEpochBefore = r.coordinator.queueLoadEpoch

            remove(r, entry, b)

            assertEquals("$entry: generation holds", genBefore, r.coordinator.currentGeneration.get())
            assertEquals("$entry: no cancelSpeculation", 0, epoch(r))
            assertEquals("$entry: load epoch holds", loadEpochBefore, r.coordinator.queueLoadEpoch)
            assertTrue("$entry: no cut", r.cuts.isEmpty())
            assertEquals("$entry: no StopSession", 0, r.stops.get())
            assertEquals("$entry: the ledger is intact", 1, r.ledger.get())
            assertFalse("$entry: flag clear", r.coordinator.isImmediateCutPending)
            assertEquals("$entry: no stamp for c", 0L, take(r, c.uriString))
            assertEquals("$entry: no stamp for b", 0L, take(r, b.uriString))
            assertSame("$entry: the staged pipeline is untouched", r.staged, slotOf(r).get())
            assertTrue("$entry: the staged swap is untouched", r.swappable.hasPendingSwap)
            assertEquals("$entry: the G1-R record names b", bId, bridgeField(r, "withdrawnCommitEntryId"))
            assertEquals("$entry: and its successor c", cId, bridgeField(r, "withdrawnSuccessorEntryId"))
            assertSame("$entry: the pointer is placed on c", c, r.manager.currentTrack())
            assertFalse("$entry: b left the queue", r.manager.snapshot().tracks.any { it === b })
            assertSame("$entry: a is still the audible track", a, r.bridge.audibleTrack())
            assertSame("$entry: the screen names a", a, r.publisher.diagnostics.value.queue!!.currentTrack)

            val boundary = r.coordinator.onEvent(QueueEvent.WithdrawnCommitBoundary(a, cId, genBefore))
            val door = boundary.filterIsInstance<QueueCommand.ImmediateCutSwap>().single()
            assertSame("$entry: the boundary cuts from a", a, door.fromTrack)
            assertSame("$entry: to c, not b", c, door.toTrack)
            assertFalse("$entry: nothing starts b", boundary.any { it is QueueCommand.StartTrack && it.request === b })
        }
    }

    // ---- 9. the stamp's target is the coordinator's toTrack ----

    /**
     * TA1 (what tested): The target is made to differ in length from the removed track so a stamp sized for the wrong
     *   track would read differently. (1) Middle: [z, a(10 s), b(2 s)] with a current, removal of a: the cut is entered for b,
     *   the queue's current is b, and the stamp serves b's URI with 8000 frames (min of 3 s, the halves of 10 s and 2 s =
     *   8000). (2) Last: [z, a(2 s), b(10 s)] with b current, removal of b (the last raw entry): the cut is for a, the
     *   previous track, with 8000 frames. (3) Shuffle ON over eight tracks with the pointer on raw 3: the cut is for the RAW
     *   next, raw 4, and the stamp reads 24000 for that URI. Each through both entries.
     * TA2 (user-observable): The skip fade on a deleted song is sized for the song that actually starts next, including
     *   when the deleted song was the last in the list and when shuffle is on.
     * TA3 (semantics): I-UC-4 (the fade engages for the same target as the cut) and G2.1 (the fade's target is the track
     *   `removeTrack` will make current: the raw next, or the previous when the last was removed). Fails if the stamp names
     *   another track, or the shuffle order is consulted.
     */
    @Test
    fun `the stamp's target is the track the removal makes current`() {
        for (entry in entries) {
            val zS = req("zs", 21L); val aL = req("al", 22L, 10.0); val bS = req("bs", 23L, 2.0)
            rig(queue = listOf(zS, aL, bS), current = aL) { r ->
                remove(r, entry, aL)
                assertEquals("$entry middle: cut for the raw next", listOf(bS.id), r.cuts.toList())
                assertSame(bS, r.manager.currentTrack())
                assertEquals("$entry middle: stamp sized for the target", 8_000L, take(r, bS.uriString))
            }
            val zL = req("zl", 31L); val aS = req("as", 32L, 2.0); val bL = req("bl", 33L, 10.0)
            rig(queue = listOf(zL, aS, bL), current = bL) { r ->
                remove(r, entry, bL)
                assertEquals("$entry last: cut for the previous track", listOf(aS.id), r.cuts.toList())
                assertSame(aS, r.manager.currentTrack())
                assertEquals("$entry last: stamp sized for the previous", 8_000L, take(r, aS.uriString))
            }
            val eight = (0 until 8).map { req("s$it", 100L + it) }
            rig(queue = eight, current = eight[3], shuffle = ShuffleMode.ON) { r ->
                remove(r, entry, eight[3])
                assertEquals("$entry shuffle: cut for the raw next", listOf(eight[4].id), r.cuts.toList())
                assertSame(eight[4], r.manager.currentTrack())
                assertEquals("$entry shuffle: the stamp serves it", 24_000L, take(r, eight[4].uriString))
            }
        }
    }

    // ---- 10. the deferred publish and the stale-rail guard ----

    /**
     * Collector rig, then: a Wide cut pick of [n0, n1, n2] at 1 runs (it builds the bridge's real PrewarmController and
     * mirror collector, with the leading-Idle drop), the collector is pumped, and the pick's cut is landed so the new
     * queue is the published one. Returns the nominal old snapshot.
     */
    private fun withController(r: Rig, new: List<OneFilePlaybackRequest>): com.voxmachinaaudio.player.audio.diagnostics.QueueSnapshot {
        r.bridge.startQueuePlayback(new, 1)
        r.pump()
        check(r.cuts.size == 1 && r.stops.get() == 0) { "fixture: the pick cut over" }
        check(r.bridge.prewarmController != null)
        land(r, a, new[1])
        return r.publisher.diagnostics.value.queue!!
    }

    private val guarded = listOf("JumpTo", "RemoveTrack", "RemoveTrackByEntryId", "MoveTrack")

    /**
     * TA1 (what tested): In the collector-running rig (the PrewarmController's collector has a subscriber, proved by the
     *   flow's subscription count) over a published queue [n0, n1, n2, n3] with n1 current, the current n1 is removed through
     *   each entry and the collector is pumped. The publisher's queue is still the very snapshot published before the
     *   tap; the cut was entered for n2; `publishedLoadEpoch` is below `queueLoadEpoch`. Then each of
     *   `jumpToQueueIndex(0)`, `removeFromQueue(0)`, `removeFromQueueByEntryId(n0)` and `moveQueueEntry(0, 2)` is called:
     *   dropped, with the tracks, the display order, the generation, the cancellation epoch and the pointer unchanged, no new
     *   cut (the stamp is not read here: the pumped cut build consumes it; the pending-pick test carries that claim). Then the cut lands (commit, publish): the published
     *   queue is [n0, n2] with n2 current, the epochs agree, and the same call is ADMITTED (a jump cuts to n0, a removal
     *   shrinks the queue to two tracks, a move changes the display order).
     * TA2 (user-observable): Only the published queue state and the guard's verdicts are proved: between deleting the
     *   playing song and the cut landing the screen keeps naming the old queue; a rail tap, delete or reorder made
     *   against that old display does nothing; once the cut lands the rail works as it always did.
     * TA3 (semantics): I-UC-10 (no publish at the tap; Now Playing keeps naming the sounding song), I-UC-11 (the removal
     *   bumps the load epoch like a load, so the four index-addressed events are dropped until the cut publishes) and
     *   I-UC-5. The collector is running so a controller Idle cannot fake the publish (G1's lesson). Fails if the removal
     *   publishes, the guard is not up, a guarded event reaches the queue, or the guard outlives the cut's publish.
     *   The prewarm-in-flight case is the next test.
     */
    @Test
    fun `after a continuous removal nothing is published until the cut and the four rail events are dropped then admitted`() {
        for (entry in entries) for (name in guarded) rig(runCollector = true) { r ->
            val n = listOf(req("n0", 10L), req("n1", 11L), req("n2", 12L), req("n3", 13L))
            withController(r, n)
            val old = r.publisher.diagnostics.value.queue!!
            val label = "$entry/$name"
            val n0Id = idOf(r, n[0])
            val cutsBefore = r.cuts.size

            remove(r, entry, n[1])
            r.pump()
            assertEquals("$label: the collector is live", 1, controllerFlow(r).subscriptionCount.value)
            assertEquals("$label: the removal's cut was entered for n2", n[2].id, r.cuts.last())
            assertEquals("$label: exactly one more cut", cutsBefore + 1, r.cuts.size)
            assertSame("$label: nothing was published", old, r.publisher.diagnostics.value.queue)
            assertTrue("$label: the published epoch lags", publishedLoadEpochOf(r) < r.coordinator.queueLoadEpoch)
            assertEquals("$label: n1 left the queue", listOf(n[0], n[2], n[3]), r.manager.snapshot().tracks)

            val tracksBefore = r.manager.snapshot().tracks.toList()
            val orderBefore = r.coordinator.snapshot().displayOrder.map { it.entryId }
            val genBefore = r.coordinator.currentGeneration.get()
            val epochBefore = epoch(r)
            val cutsAfterRemoval = r.cuts.size
            fun call() = when (name) {
                "JumpTo" -> r.bridge.jumpToQueueIndex(0)
                "RemoveTrack" -> r.bridge.removeFromQueue(0)
                "RemoveTrackByEntryId" -> r.bridge.removeFromQueueByEntryId(n0Id)
                else -> r.bridge.moveQueueEntry(0, 2)
            }
            call()
            assertEquals("$label: tracks unchanged", tracksBefore, r.manager.snapshot().tracks)
            assertEquals("$label: display order unchanged", orderBefore, r.coordinator.snapshot().displayOrder.map { it.entryId })
            assertEquals("$label: generation unchanged", genBefore, r.coordinator.currentGeneration.get())
            assertEquals("$label: epoch unchanged", epochBefore, epoch(r))
            assertEquals("$label: no new cut", cutsAfterRemoval, r.cuts.size)
            assertSame("$label: the pointer is unmoved", n[2], r.manager.currentTrack())
            assertSame("$label: still nothing published", old, r.publisher.diagnostics.value.queue)

            land(r, n[1], n[2])
            val snap = r.publisher.diagnostics.value.queue!!
            assertEquals("$label: the cut's publish", listOf(n[0].id, n[2].id, n[3].id), snap.displayOrder.map { it.request.id })
            assertSame(n[2], snap.currentTrack)
            assertEquals("$label: epochs agree", r.coordinator.queueLoadEpoch, publishedLoadEpochOf(r))
            call()
            when (name) {
                "JumpTo" -> { assertSame("$label: admitted, pointer moved", n[0], r.manager.currentTrack()); assertEquals(cutsAfterRemoval + 1, r.cuts.size) }
                "RemoveTrack", "RemoveTrackByEntryId" -> assertEquals("$label: admitted, two tracks left", 2, r.manager.snapshot().tracks.size)
                else -> assertTrue("$label: admitted, order changed", orderBefore != r.coordinator.snapshot().displayOrder.map { it.entryId })
            }
        }
    }

    /**
     * TA1 (what tested): In the collector-running rig over a published queue [n0, n1, n2] (n1 current), the controller's
     *   flow is set to a `Building` of the current generation and pumped (the coordinator tracks Building), then n1 is
     *   removed through the by-entry-id entry (the coordinator's CancelPrewarm drives the controller to Idle) and the
     *   collector is pumped. Asserted: the removal's cut was entered for n2, the publisher's queue is no longer the snapshot
     *   published before the tap (it was published BEFORE the cut landed) and is the post-removal queue [n0, n2] with n2
     *   current, and `publishedLoadEpoch` equals the live `queueLoadEpoch` (the stale-rail guard has ended). The twin rig
     *   does the same with `skipNext`: its cut entered for n2, its queue published before the cut landed with n2 current,
     *   and the epochs agree.
     * TA2 (user-observable): When a next-song prewarm is in flight at the moment the playing song is deleted, the queue
     *   state moves to the post-removal queue a moment before the fade lands, exactly as it does on a skip; the rail is
     *   usable at once, and Now Playing names the post-removal queue's current song as the cut begins.
     * TA3 (semantics): The Regent's ruling "Accept at skip parity" (campaign section 9, 2026-11-06): I-UC-10's ruled caveat
     *   (no publish at the tap holds on the continuous path; the Building-prewarm case publishes through the existing
     *   controller-Idle publish, `handlePrewarmUpdated` answering Idle with a PublishSnapshot) and parity with the skip,
     *   which is identical. Fails if the removal stops publishing early while the skip still does (or the reverse), if the
     *   published queue is anything but the post-removal one, or if the guard outlives the early publish.
     */
    @Test
    fun `a removal with a prewarm in flight publishes before the cut at skip parity and the guard has ended`() {
        fun early(label: String, act: (Rig, List<OneFilePlaybackRequest>) -> Unit) {
            rig(runCollector = true) { r ->
                val n = listOf(req("n0", 10L), req("n1", 11L), req("n2", 12L))
                withController(r, n)
                controllerFlow(r).value = PrewarmContext.Building(n[2], r.coordinator.currentGeneration.get(), null)
                r.pump()
                assertEquals("$label fixture: Building was tracked", "Building", r.coordinator.snapshot().prewarmState)
                val old = r.publisher.diagnostics.value.queue
                val cutsBefore = r.cuts.size
                act(r, n)
                r.pump()
                assertEquals("$label: the cut was entered", cutsBefore + 1, r.cuts.size)
                assertEquals("$label: the cut is for n2", n[2].id, r.cuts.last())
                val published = r.publisher.diagnostics.value.queue!!
                assertNotSame("$label: published before the cut landed", old, published)
                assertSame("$label: the published current is n2", n[2], published.currentTrack)
                if (label == "removal") {
                    assertEquals("$label: the post-removal queue", listOf(n[0].id, n[2].id), published.displayOrder.map { it.request.id })
                }
                assertEquals("$label: the published epoch equals the live epoch", r.coordinator.queueLoadEpoch, publishedLoadEpochOf(r))
            }
        }
        early("removal") { r, n -> r.bridge.removeFromQueueByEntryId(idOf(r, n[1])) }
        early("skip") { r, _ -> r.bridge.skipNext() }
    }

    // ---- 11. a removal during a pending pick's window ----

    /**
     * TA1 (what tested): Old queue [z, a, b] published, a Wide cut pick of a new list made (its cut entered, not landed).
     *   Each of `removeFromQueue(0)` and `removeFromQueueByEntryId(the old entry id of a)` is then called. The
     *   `cancellationEpoch` is unchanged (the dropped call ran no `cancelSpeculation`), the pick's stamp is still honoured
     *   for the pick's target (24000, which the stamp's epoch check would refuse had the epoch moved), no further cut,
     *   no StopSession, the generation unchanged, the picked queue untouched, the old snapshot still standing, and the
     *   pick's own cut then lands.
     * TA2 (user-observable): Deleting a song on the rail during a pick's changeover leaves the pick's fade armed and the
     *   old queue on screen until the picked song starts. (Proved on the epoch, the stamp read and the published state.)
     * TA3 (semantics): I-UC-11 (the removal entries probe the guard before their side effects) and I-UC-5, mirrored from
     *   G1's "a dropped jump tap leaves the cancellation epoch and so the pick's stamp intact". Fails if the removal
     *   cancels (the stamp then reads 0) or reaches the new queue.
     */
    @Test
    fun `a removal during a pending pick's window is dropped with no side effect`() {
        for (entry in entries) rig { r ->
            val old = publishNow(r)
            val new = (0 until 3).map { req("p$it", 40L + it) }
            r.bridge.startQueuePlayback(new, 1)
            val epochBefore = epoch(r)
            val genBefore = r.coordinator.currentGeneration.get()
            val cutsBefore = r.cuts.size
            val tracksBefore = r.manager.snapshot().tracks.toList()
            if (entry == "raw") r.bridge.removeFromQueue(0) else r.bridge.removeFromQueueByEntryId(r.currentEntryId)
            assertEquals("$entry: epoch unchanged", epochBefore, epoch(r))
            assertEquals("$entry: the pick's stamp is intact", 24_000L, take(r, new[1].uriString))
            assertEquals("$entry: no further cut", cutsBefore, r.cuts.size)
            assertEquals("$entry: no StopSession", 0, r.stops.get())
            assertEquals("$entry: generation unchanged", genBefore, r.coordinator.currentGeneration.get())
            assertEquals("$entry: the picked queue is untouched", tracksBefore, r.manager.snapshot().tracks)
            assertSame("$entry: the old snapshot stands", old, r.publisher.diagnostics.value.queue)
            land(r, a, new[1])
            assertSame("$entry: the pick's cut lands", new[1], r.publisher.diagnostics.value.queue!!.currentTrack)
        }
    }

    // ---- 12. the staged swap and DSD pipeline are withdrawn ----

    /**
     * TA1 (what tested): With a swap staged for the old next track (the swappable's pending swap and the bridge's staged
     *   DSD slot holding the pipeline, producer running, reader open), a continuous removal of the current track
     *   leaves the pending swap cancelled, the slot empty, the staged producer gone and its reader closed, and the cut
     *   entered. Then, on the FLOAT arm with a swap staged and a drain extension of 500 frames recorded (target 1500, signal
     *   raised): the pending swap cancelled, the extension record claimed, the target back at 1000 (reversed ONCE; a double
     *   withdrawal would read 500), and the signal cleared. Each through both entries.
     * TA2 (user-observable): A gapless hand-over lined up for the deleted song's old successor neither plays after the
     *   removal nor leaves a decoder thread running behind it, nor shortens the new song's session by a phantom drain.
     * TA3 (semantics): I-UC-5 (nothing armed for the old queue survives: no staged swap or staged DSD pipeline) and the
     *   Sounding Track G2 withdrawal body shared with the pick (`withdrawStagedSwapLocked`). Fails if the swap stays pending,
     *   the pipeline keeps running, or the extension is reversed twice (the edit-time helper must not withdraw again).
     *   Not asserted: a commit IN FLIGHT at the tap. The removal is an edit that waits up to the 1 s COMMIT_WAIT_MS for it
     *   (ruled residue), so that arm is not reachable without a one-second sleep and is left to the Scrutator.
     */
    @Test
    fun `a continuous removal withdraws the staged swap and pipeline once`() {
        for (entry in entries) {
            rig { r ->
                assertTrue("fixture: staged", r.swappable.hasPendingSwap && slotOf(r).get() === r.staged)
                remove(r, entry, a)
                assertFalse("$entry: the staged swap is cancelled", r.swappable.hasPendingSwap)
                assertNull("$entry: the slot is claimed", slotOf(r).get())
                r.staged.producerThread.join(2_000)
                assertFalse("$entry: the staged producer is gone", r.staged.producerThread.isAlive)
                assertTrue("$entry: the staged reader is closed", r.stagedReader.closes.get() >= 1)
                assertEquals("$entry: the cut was entered", 1, r.cuts.size)
            }
            rig(floatSwap = true, extension = 500L, specAvailable = false) { r ->
                val target = r.session.javaClass.getDeclaredField("_targetFrames").also { it.isAccessible = true }.get(r.session) as AtomicLong
                val signal = r.session.javaClass.getDeclaredField("_drainSwapPending").also { it.isAccessible = true }.get(r.session) as AtomicBoolean
                assertTrue("fixture", r.floatSwappable!!.hasPendingSwap && target.get() == 1_500L && signal.get())
                remove(r, entry, a)
                assertFalse("$entry float: swap cancelled", r.floatSwappable.hasPendingSwap)
                assertNull("$entry float: record claimed", (bridgeField(r, "stagedDrainExtension") as AtomicReference<*>).get())
                assertEquals("$entry float: reversed exactly once", 1_000L, target.get())
                assertFalse("$entry float: signal cleared", signal.get())
            }
        }
    }
}
