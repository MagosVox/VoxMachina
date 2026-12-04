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
import com.voxmachinaaudio.player.audio.diagnostics.EngineDiagnosticsPublisher
import com.voxmachinaaudio.player.audio.source.BufferedSourcePipeline
import com.voxmachinaaudio.player.audio.source.PcmFloatBuffer
import com.voxmachinaaudio.player.audio.source.SourceFormat
import com.voxmachinaaudio.player.engine.regime.AdmissionCase
import com.voxmachinaaudio.player.engine.regime.TransportRegime
import com.voxmachinaaudio.player.engine.session.SessionPayload
import com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackRequest
import kotlinx.coroutines.runBlocking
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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.random.Random

/**
 * Rite of the Sounding Track, G2 (`memory/completed/campaign_rite_of_the_sounding_track.md` section 6 "G2, the withdrawn
 * prewarm", invariants I-ST-5 to I-ST-7): a queue edit that changes the true next track BEFORE the commit withdraws the
 * prewarm and the staged swap aimed at the old next track, and the prewarm re-fires for the new one, with no generation
 * or epoch bump.
 *
 * RIG: the sibling [QueueEventBridgeSoundingTrackTest] idiom. REAL bridge `dispatchQueueEvent` (the edit-time helper and
 * the in-hold withdrawal and its cleanup run for real) over an Unsafe-allocated shell, a REAL [QueueManager], a REAL
 * [PlaybackQueueCoordinator], a REAL [EngineDiagnosticsPublisher] and a REAL [PrewarmController]. DECLARED fakes (TA3):
 * the allocated shell; the null session seam (`getActiveSession` returns null, so a SwapSource is staged on the
 * COORDINATOR side only: the swappable's own pending slot, the target extension and the drain-swap signal live on the
 * native session and are not reached here); the coordinator's `_sessionActive` raised by reflection; the prewarm's
 * payload (an empty float source with a close flag, the proof a payload was released); the controller's collector, which
 * the shell does not run (a test relays the controller's context to the bridge by hand where the collector would); and
 * the COMMIT, replayed by hand in the window tests (the production commit closure needs the native session). The tick
 * (`PacingUpdate`) is a 1 s "short" track against the 2 s local threshold, so the prewarm is in its tail at once.
 *
 * STATE VOCABULARY. "Staged": a tick has fired BeginPrewarm (latch held), the controller built the payload, the
 * coordinator turned its Ready into a SwapSource, and the controller was consumed (the session owns the payload now).
 * "Building": the latch is held, the controller holds a built Ready payload the coordinator has not turned into a
 * swap (it saw only Building). "Re-fire" is a tick that emits BeginPrewarm: it can only do so with the latch clear and
 * the coordinator's context Idle.
 * Attestation standard: `Doctrine/test_attestation_charter.md`.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class QueueEventBridgeWithdrawnPrewarmTest {

    private val unsafe = Unsafe::class.java.getDeclaredField("theUnsafe").let { it.isAccessible = true; it.get(null) as Unsafe }

    private fun track(name: String) = OneFilePlaybackRequest(uriString = "content://test/$name", displayName = name)

    private val regime = TransportRegime(
        alternateSetting = 2, sampleRateHz = 48000, channelCount = 2, bitResolution = 24, subslotSize = 3,
        payloadFormat = PayloadFormat.S24_3LE, descriptorBitDepth = 24, realizedCase = AdmissionCase.NATIVE,
    )

    private class Rig(
        val bridge: QueueEventBridge,
        val manager: QueueManager,
        val coordinator: PlaybackQueueCoordinator,
        val publisher: EngineDiagnosticsPublisher,
        val controller: PrewarmController,
        /** Per request name: the close flag of the payload the controller last built for it. */
        val closed: MutableMap<String, AtomicBoolean>,
    )

    private fun fakePayload(closedFlag: AtomicBoolean): SessionPayload.FloatPayload {
        val fake = object : PcmFloatSource {
            override val sampleRateHz = 48000
            override val channelCount = 2
            override val sourceBitDepth = 24
            override val isExhausted = false
            override fun readInterleaved(target: FloatArray, requestedFrames: Int) = 0
            override fun close() { closedFlag.set(true) }
        }
        return SessionPayload.FloatPayload(BufferedSourcePipeline.Pipeline(
            source = fake, producerThread = Thread {}, format = SourceFormat(48000, 2, 24),
            readyLatch = CountDownLatch(0), stopFlag = AtomicBoolean(false), upstream = fake,
            buffer = PcmFloatBuffer(channelCount = 2, capacityFrames = 480),
        ))
    }

    private fun bridgeField(name: String) =
        QueueEventBridge::class.java.getDeclaredField(name).also { it.isAccessible = true }

    private fun coordinatorField(name: String) =
        PlaybackQueueCoordinator::class.java.getDeclaredField(name).also { it.isAccessible = true }

    /** A bridge over [manager] (pointer already placed), the coordinator's session marked live, a real controller. */
    private fun rig(manager: QueueManager): Rig {
        val coordinator = PlaybackQueueCoordinator(manager)
        coordinatorField("_sessionActive").set(coordinator, true)
        val publisher = EngineDiagnosticsPublisher()
        val closed = mutableMapOf<String, AtomicBoolean>()
        val controller = PrewarmController(
            pipelineBuilder = { request, _ ->
                val flag = AtomicBoolean(false).also { closed[request.displayName] = it }
                PrewarmController.PipelineBuildResult(payload = fakePayload(flag), regime = regime)
            },
            currentGeneration = coordinator.currentGeneration,
        )
        val bridge = unsafe.allocateInstance(QueueEventBridge::class.java) as QueueEventBridge
        fun field(name: String, value: Any) = bridgeField(name).set(bridge, value)
        field("passagePublishLock", Any())
        field("pendingTransitionCount", AtomicInteger(0))
        field("pendingTransitions", ConcurrentLinkedDeque<QueueEventBridge.PendingTransition>())
        field("cancellationEpoch", AtomicInteger(0))
        field("getActiveSession", { null })
        field("getActiveSwappableSource", { null })
        field("getActiveSwappableByteSource", { null })
        field("getActiveSwappableDsdByteSource", { null })
        field("stagedDrainExtension", AtomicReference<Pair<Long, Long>?>(null))
        field("queueManager", manager)
        field("queueCoordinator", coordinator)
        field("queueLock", Any())
        field("diagnosticsPublisher", publisher)
        field("queueMode", true)
        field("prewarmController", controller)
        field("pendingStagedDsdPipeline", AtomicReference<Any?>(null))   // the shell skips field initialisers
        return Rig(bridge, manager, coordinator, publisher, controller, closed)
    }

    // Queue [Z, A, B, C], pointer on A (raw 1): the true next is B.
    private val z = track("z"); private val a = track("a"); private val b = track("b"); private val c = track("c")
    private fun zabc(mode: RepeatMode = RepeatMode.OFF): Rig =
        rig(QueueManager(listOf(z, a, b, c), repeatMode = mode).also { it.jumpTo(1) })

    private fun shown(r: Rig) = r.publisher.diagnostics.value.queue!!
    private fun idOf(r: Rig, t: OneFilePlaybackRequest): Long = r.manager.displayOrderSnapshot().first.single { it.request === t }.entryId
    private fun sessionActive(r: Rig) = coordinatorField("_sessionActive").get(r.coordinator) as Boolean

    // ---- Driving the prewarm ----

    private fun tick(r: Rig): List<QueueCommand> = r.coordinator.onEvent(QueueEvent.PacingUpdate(
        framesEmitted = 0L, targetFrames = 48_000L, outputSampleRateHz = 48_000,
    ))

    /** The BeginPrewarm a tick emits (null when the latch is held or the context is not Idle). */
    private fun refire(r: Rig): QueueCommand.BeginPrewarm? = tick(r).filterIsInstance<QueueCommand.BeginPrewarm>().firstOrNull()

    /** The controller builds [begin]'s target for real, as the bridge's executor does. */
    private fun build(r: Rig, begin: QueueCommand.BeginPrewarm) =
        runBlocking { r.controller.beginPrewarm(begin.request, begin.generation, regime, targetEntryId = begin.targetEntryId) }

    /** STAGED: tick, build, the coordinator stages the Ready as a SwapSource, the controller is consumed. */
    private fun stage(r: Rig): QueueCommand.SwapSource {
        val begin = refire(r) ?: error("the tick did not fire a prewarm")
        build(r, begin)
        val ready = r.controller.context.value as PrewarmContext.Ready
        assertEquals(TransitionFeasibility.SAME_RENDER_REGIME, ready.feasibility)
        val swap = r.coordinator.onEvent(QueueEvent.PrewarmUpdated(ready)).filterIsInstance<QueueCommand.SwapSource>().single()
        r.controller.consume()   // the session now owns the payload
        return swap
    }

    /** BUILDING: tick, build; the coordinator is told only of Building, so the controller holds a built Ready. */
    private fun building(r: Rig): QueueCommand.BeginPrewarm {
        val begin = refire(r) ?: error("the tick did not fire a prewarm")
        build(r, begin)
        r.coordinator.onEvent(QueueEvent.PrewarmUpdated(PrewarmContext.Building(begin.request, begin.generation, begin.targetEntryId)))
        assertTrue(r.controller.context.value is PrewarmContext.Ready)
        return begin
    }

    /**
     * One edit through the REAL `dispatchQueueEvent`. Asserts what every edit shares (I-ST-7): the generation and the
     * epoch hold, the published snapshot carries the unchanged generation (the media-session position gate,
     * `MediaSyncProjection`'s `pacing.trackGeneration == queue.currentGeneration`, is the text-pinned consumer), the
     * session stays live and the pointer stays on the outgoing track.
     */
    private fun edit(r: Rig, event: QueueEvent) {
        val gen = r.coordinator.currentGeneration.get()
        val epoch = r.bridge.cancellationEpoch.get()
        val current = r.manager.currentTrack()
        r.bridge.dispatchQueueEvent(event)
        assertEquals("no edit bumps the generation", gen, r.coordinator.currentGeneration.get())
        assertEquals("no edit bumps the epoch", epoch, r.bridge.cancellationEpoch.get())
        assertEquals("the published snapshot keeps the generation the media session gates on", gen, shown(r).currentGeneration)
        assertTrue("the session is not stopped", sessionActive(r))
        assertSame("the pointer does not move", current, r.manager.currentTrack())
    }

    /** WITHDRAWN: the latch is clear and the context Idle, so a tick re-fires for [expected] with its entry id. */
    private fun assertRefiresFor(r: Rig, expected: OneFilePlaybackRequest, label: String) {
        val begin = refire(r)
        assertNotNull("$label: the prewarm re-fires", begin)
        assertSame("$label: for the new true next", expected, begin!!.request)
        assertEquals("$label: carrying its entry id", idOf(r, expected), begin.targetEntryId)
    }

    /** UNTOUCHED: the latch still holds, so a tick is silent. */
    private fun assertLatchHeld(r: Rig, label: String) = assertNull("$label: nothing re-fires", refire(r))

    // ---- 1. Per covered edit: a change withdraws and re-fires, a non-change touches nothing ----

    /**
     * TA1 (what tested): Queue [Z, A, B, C], pointer on A, B STAGED (the SwapSource carries B's entry id). The REAL
     *   `dispatchQueueEvent(InsertAfterCurrent([X]))` makes X the true next. After it: a tick fires BeginPrewarm for X by
     *   reference with X's entry id (the latch was cleared, the context Idle); the generation, the epoch and the
     *   published snapshot's generation are unchanged; the session is live; the pointer is on A. The re-fired prewarm
     *   then stages X: the SwapSource names X with X's entry id (not B). CONTROL: an insert of an empty list leaves the
     *   true next B and the latch held. Branch reached: the edit-time helper's changed branch, the in-hold withdrawal
     *   executor's latch and context clear, and the coordinator's re-arm.
     *
     * TA2 (user-observable): Choosing "play next" for a song in the last seconds before the hand-over, before the next
     *   song is lined up for good, makes that song the one that plays next, gaplessly; the song queued before it is not
     *   played in its place.
     *
     * TA3 (semantics): Preserves I-ST-5 (no prewarm or staged swap aimed at the old next track after an edit that
     *   changes the true next), I-ST-7 (no generation or epoch bump) and D2's `handleInsertAfterCurrent` cure. This is the
     *   revert-check test: with the edit-time helper disabled, the tick stays silent (the latch holds) and the test
     *   fails.
     */
    @Test
    fun `an insert after current withdraws the staged swap and the prewarm re-fires for the inserted track`() {
        val r = zabc()
        val staged = stage(r)
        assertSame(b, staged.request)
        assertEquals(idOf(r, b), staged.toEntryId)

        edit(r, QueueEvent.InsertAfterCurrent(emptyList()))
        assertLatchHeld(r, "an empty insert changes nothing")

        val x = track("x")
        edit(r, QueueEvent.InsertAfterCurrent(listOf(x)))
        assertEquals("the true next is X", idOf(r, x), r.manager.trueNextEntryId())
        assertRefiresFor(r, x, "insert")

        // The re-fired prewarm stages X, not B.
        val begin = QueueCommand.BeginPrewarm(x, r.coordinator.currentGeneration.get(), idOf(r, x))
        build(r, begin)
        val swap = r.coordinator.onEvent(QueueEvent.PrewarmUpdated(r.controller.context.value)).filterIsInstance<QueueCommand.SwapSource>().single()
        assertSame("the new swap names X", x, swap.request)
        assertEquals(idOf(r, x), swap.toEntryId)
    }

    /**
     * TA1 (what tested): [Z, A, B, C], pointer on A, B STAGED. (1) `SetRepeatMode(ONE)`: the true next becomes A itself
     *   (B to A). The helper withdraws; a tick fires BeginPrewarm for A (by reference, with A's entry id); the
     *   re-fired prewarm's Ready stages a SwapSource A -> A whose `toEntryId` is A's. Generation and epoch hold. (2)
     *   `SetRepeatMode(ALL)` on a fresh rig mid-queue: the true next stays B, nothing is withdrawn (the tick is silent).
     *   (3) Toggling Repeat ONE back to OFF on the first rig changes the true next A to B again: withdrawn, a tick
     *   names B. Branch reached: the helper's changed and unchanged branches for `SetRepeatMode`; the Repeat ONE arm of
     *   `trueNextEntryId`.
     *
     * TA2 (user-observable): Turning on repeat-one in the last seconds of a song makes the same song start again
     *   gaplessly, rather than the lined-up next song; turning repeat-all on mid-queue disturbs nothing.
     *
     * TA3 (semantics): Preserves I-ST-5 and I-ST-6 (an edit that does not change the true next changes nothing in the
     *   prewarm or the session), the campaign's "Repeat ONE (formerly F3)" test case, and the `peekTrack(1)`
     *   consistency of the predicate (Logis P2-1).
     */
    @Test
    fun `repeat mode toggles withdraw only when the true next changes, and repeat one re-stages A to A`() {
        val r = zabc()
        stage(r)
        edit(r, QueueEvent.SetRepeatMode(RepeatMode.ONE))
        assertEquals("repeat ONE names the current entry", idOf(r, a), r.manager.trueNextEntryId())
        assertRefiresFor(r, a, "repeat ONE")
        val begin = QueueCommand.BeginPrewarm(a, r.coordinator.currentGeneration.get(), idOf(r, a))
        build(r, begin)
        val swap = r.coordinator.onEvent(QueueEvent.PrewarmUpdated(r.controller.context.value)).filterIsInstance<QueueCommand.SwapSource>().single()
        assertSame("A to A", a, swap.fromTrack)
        assertSame(a, swap.request)
        assertEquals("the staged target is A's own entry", idOf(r, a), swap.toEntryId)
        r.controller.consume()

        edit(r, QueueEvent.SetRepeatMode(RepeatMode.OFF))
        assertEquals(idOf(r, b), r.manager.trueNextEntryId())
        assertRefiresFor(r, b, "repeat OFF again")

        val all = zabc()
        stage(all)
        edit(all, QueueEvent.SetRepeatMode(RepeatMode.ALL))
        assertEquals("repeat ALL mid-queue leaves B next", idOf(all, b), all.manager.trueNextEntryId())
        assertLatchHeld(all, "repeat ALL mid-queue")
    }

    /** The first seeds (1..500) for which turning shuffle ON over [tracks] changes the next track from raw index 1, and for which it does not. */
    private fun shuffleSeeds(tracks: List<OneFilePlaybackRequest>): Pair<Int, Int> {
        var changing: Int? = null; var holding: Int? = null
        for (seed in 1..500) {
            val m = QueueManager(tracks, random = Random(seed)).also { it.jumpTo(0) }
            val before = m.trueNextEntryId()
            m.setShuffleMode(ShuffleMode.ON)
            val after = m.trueNextEntryId()
            if (after != before && changing == null) changing = seed
            if (after == before && holding == null) holding = seed
            if (changing != null && holding != null) break
        }
        assertNotNull("a seed whose shuffle changes the next track", changing)
        assertNotNull("a seed whose shuffle keeps the next track", holding)
        return changing!! to holding!!
    }

    /**
     * TA1 (what tested): Six tracks [t0..t5], pointer on t0, Repeat OFF, t1 STAGED. Two seeded random sources chosen by a
     *   twin search (first of 1..500, deterministic): one where `SetShuffleMode(ON)` moves the true next off t1, one
     *   where it leaves t1 next. (1) The changing seed: after the REAL dispatch a tick fires BeginPrewarm for the shuffle's
     *   new next (the twin's `peekTrack(1)`, by reference, with its entry id); generation and epoch hold. (2) The holding
     *   seed: the tick is silent and nothing is withdrawn. (3) Shuffle ON then `SetShuffleMode(OFF)` on the changing seed:
     *   the true next returns to t1 and the prewarm re-fires for it. Branch reached: the helper around `SetShuffleMode`
     *   in both outcomes and the shuffle arm of `trueNextEntryId`.
     *
     * TA2 (user-observable): Switching shuffle on or off in the last seconds of a song makes the song the queue now names
     *   next the one that plays next, gaplessly; a switch that does not change the next song changes nothing.
     *
     * TA3 (semantics): Preserves I-ST-5, I-ST-6 and I-ST-7 for `handleSetShuffleMode`, and queue Law Q8 (play order is
     *   the shuffle order). DECLARED: the seed search stands in for a fixed shuffle (the permutation is the manager's).
     */
    @Test
    fun `a shuffle toggle withdraws only when the shuffle changes the next track`() {
        val tracks = (0..5).map { track("t$it") }
        val (changing, holding) = shuffleSeeds(tracks)
        fun shuffleRig(seed: Int) = rig(QueueManager(tracks, random = Random(seed)).also { it.jumpTo(0) })

        val r = shuffleRig(changing)
        stage(r)
        val twin = QueueManager(tracks, random = Random(changing)).also { it.jumpTo(0); it.setShuffleMode(ShuffleMode.ON) }
        val expected = twin.peekTrack(1)!!
        edit(r, QueueEvent.SetShuffleMode(ShuffleMode.ON))
        assertEquals(expected.displayName, r.manager.peekTrack(1)!!.displayName)
        assertRefiresFor(r, r.manager.peekTrack(1)!!, "shuffle ON")

        edit(r, QueueEvent.SetShuffleMode(ShuffleMode.OFF))
        assertSame("shuffle OFF returns to the raw neighbour", tracks[1], r.manager.peekTrack(1))
        // the second tick's latch was set by the previous re-fire: withdrawal is what clears it again
        assertRefiresFor(r, tracks[1], "shuffle OFF")

        val h = shuffleRig(holding)
        stage(h)
        edit(h, QueueEvent.SetShuffleMode(ShuffleMode.ON))
        assertSame("the shuffle kept t1 next", tracks[1], h.manager.peekTrack(1))
        assertLatchHeld(h, "a shuffle that keeps the next")
    }

    /**
     * TA1 (what tested): [Z, A, B, C], pointer on A, B STAGED. (1) `MoveTrack(fromDisplay = 3, toDisplay = 2)` drags C
     *   ahead of B ([Z, A, C, B]): the true next becomes C; withdrawn, a tick fires BeginPrewarm for C with C's entry id.
     *   (2) On a fresh rig `MoveTrack(0, 3)` drags Z to the end ([A, B, C, Z]): the true next stays B (the pointer's
     *   track keeps its place relative to B); the tick is silent. (3) Generation and epoch hold in both. Branch reached:
     *   the helper around `MoveTrack` in both outcomes.
     *
     * TA2 (user-observable): Dragging a song up to second place in the queue in the last seconds of the current song
     *   makes it the next song played, gaplessly; dragging a song that is not next changes nothing.
     *
     * TA3 (semantics): Preserves I-ST-5, I-ST-6, I-ST-7, and D2's `handleMoveTrack` cure ("carries no prewarm guard" is
     *   superseded by the edit-time helper).
     */
    @Test
    fun `a move withdraws only when it changes the true next`() {
        val r = zabc()
        stage(r)
        edit(r, QueueEvent.MoveTrack(fromDisplay = 3, toDisplay = 2))
        assertEquals(listOf(z, a, c, b), r.manager.snapshot().tracks)
        assertRefiresFor(r, c, "move C ahead of B")

        val k = zabc()
        stage(k)
        edit(k, QueueEvent.MoveTrack(fromDisplay = 0, toDisplay = 3))
        assertEquals(listOf(a, b, c, z), k.manager.snapshot().tracks)
        assertSame("B is still next", b, k.manager.peekTrack(1))
        assertLatchHeld(k, "a move of a track that is not next")
    }

    /**
     * TA1 (what tested): [Z, A, B, C], pointer on A, B STAGED. (1) The REAL `dispatchQueueEvent(RemoveTrack(2))` removes
     *   the STAGED next B. No StopSession reaches the session: the coordinator keeps `_sessionActive`, the pointer stays on
     *   A, the generation and epoch hold, the published snapshot still names A as current (queue of 3); B is gone from the
     *   queue; a tick fires BeginPrewarm for C (the new next) with C's entry id. (2) The same by entry id
     *   (`RemoveTrackByEntryId`) on a fresh rig. (3) CONTROL: removing Z (raw 0, not next) leaves the latch held.
     *   (4) The removal of the staged next as a coordinator-level control for today's defect: the commit of the dead B
     *   (replayed with `commitDrainSwap(A, B, ...)` and no entry id, the pre-G2 call shape) still voids with a
     *   StopSession, which is what the withdrawal pre-empts. Branch reached: the helper around the non-current arms of
     *   `RemoveTrack` and `RemoveTrackByEntryId`; `handleRemoveTrack`'s non-current branch.
     *
     * TA2 (user-observable): Removing the lined-up next song from the queue in the last seconds of the current song lets
     *   the current song play out whole, and the song after the removed one is lined up in its place; playback is not
     *   stopped.
     *
     * TA3 (semantics): Preserves I-ST-5 and D2's non-current `handleRemoveTrack` finding (Juris P1-2, Logis P1-6: removing
     *   the staged B voids the commit and `commitDrainSwap` emits StopSession, which stops A) and I-ST-8 (no cut-off).
     */
    @Test
    fun `removing the staged next track withdraws it, stops nothing and lines up the track after it`() {
        for (byId in listOf(false, true)) {
            val r = zabc()
            stage(r)
            val queueBefore = r.manager.snapshot().tracks.size
            edit(r, if (byId) QueueEvent.RemoveTrackByEntryId(idOf(r, b)) else QueueEvent.RemoveTrack(2))
            assertFalse("B is gone", r.manager.snapshot().tracks.any { it === b })
            assertEquals(queueBefore - 1, r.manager.snapshot().tracks.size)
            assertSame("the screen still names A", a, shown(r).currentTrack)
            assertEquals("the published queue lost B", queueBefore - 1, shown(r).queueSize)
            assertRefiresFor(r, c, "removal ${if (byId) "by id" else "by index"}")
        }

        val k = zabc()
        stage(k)
        edit(k, QueueEvent.RemoveTrack(0))
        assertSame("Z was not next", b, k.manager.peekTrack(1))
        assertLatchHeld(k, "removing a track that is not next")

        // Today's defect the withdrawal pre-empts: the commit of a removed B voids with StopSession.
        val d = zabc()
        d.manager.removeTrack(2)
        val voided = d.coordinator.commitDrainSwap(a, b, d.coordinator.currentGeneration.get())
        assertTrue("without the withdrawal the dead commit stops the session", voided.any { it is QueueCommand.StopSession })
    }

    /**
     * TA1 (what tested): Shuffle ON over six tracks, seeded; the pointer on the shuffle order's first track, the next
     *   track STAGED. Two seeds chosen by a twin search (first of 1..500): one where `AppendTracks([N])` lands at shuffle
     *   position + 1 (the true next becomes N), one where it lands further on. (1) The first: after the REAL dispatch a
     *   tick fires BeginPrewarm for N (by reference, with N's entry id); generation and epoch hold. (2) The second: the
     *   true next is unchanged and the tick is silent. (3) CONTROL, shuffle OFF, pointer mid-queue: an append never
     *   changes the true next and the tick is silent. Branch reached: the helper around `AppendTracks`, and
     *   `QueueManager.addTrack`'s shuffle insertion arm.
     *
     * TA2 (user-observable): With shuffle on, adding a song to the queue in the last seconds of the current song can place
     *   it next in the shuffled order; when it does, that song is the one that plays next, gaplessly, and when it does
     *   not, nothing changes.
     *
     * TA3 (semantics): Preserves I-ST-5 and I-ST-6 for `handleAppendTracks` (the campaign's "append under shuffle" case,
     *   `QueueManager.kt` `addTrack` shuffle insertion). DECLARED: the twin search stands for a fixed shuffle draw.
     */
    @Test
    fun `an append under shuffle withdraws only when it lands right after the pointer`() {
        val tracks = (0..5).map { track("t$it") }
        val novel = track("n")
        fun build(seed: Int) = QueueManager(tracks, shuffleMode = ShuffleMode.ON, random = Random(seed))
        var landing: Int? = null; var elsewhere: Int? = null
        for (seed in 1..500) {
            val twin = build(seed)
            val before = twin.trueNextEntryId()
            twin.addTrack(novel)
            val moved = twin.trueNextEntryId() != before
            if (moved && landing == null) landing = seed
            if (!moved && elsewhere == null) elsewhere = seed
            if (landing != null && elsewhere != null) break
        }
        assertNotNull(landing); assertNotNull(elsewhere)

        val r = rig(build(landing!!))
        stage(r)
        edit(r, QueueEvent.AppendTracks(listOf(novel)))
        assertSame("the appended track is next in play order", novel, r.manager.peekTrack(1))
        assertRefiresFor(r, novel, "append landing next")

        val e = rig(build(elsewhere!!))
        val stagedNext = e.manager.peekTrack(1)
        stage(e)
        edit(e, QueueEvent.AppendTracks(listOf(novel)))
        assertSame("the next is unchanged", stagedNext, e.manager.peekTrack(1))
        assertLatchHeld(e, "an append that lands further on")

        val off = zabc()
        stage(off)
        edit(off, QueueEvent.AppendTracks(listOf(novel)))
        assertLatchHeld(off, "an append without shuffle")
    }

    // ---- 2. The media-session position (I-ST-7) ----

    /**
     * TA1 (what tested): [Z, A, B, C], B STAGED. For each edit that changes the true next and so withdraws, on a fresh
     *   rig (insert, repeat ONE, move, removal of B by index, removal of B by entry id, and shuffle ON on a seeded
     *   rig), the published snapshot's `currentGeneration` equals the generation read before the edit and the
     *   coordinator's `currentGeneration` (the value the pacing diagnostics carry), so the check
     *   `pacing.trackGeneration == queue.currentGeneration` that `MediaSyncProjection` makes on every position write
     *   still holds after the withdrawal; the epoch holds as well (in `edit`). Each edit also did withdraw (a tick
     *   re-fires). Branch reached: the in-hold withdrawal of every edit kind (it must not call a
     *   generation-bumping handler).
     *
     * TA2 (user-observable): After such an edit the lock-screen and notification position keeps moving; it does not freeze
     *   until the next song starts.
     *
     * TA3 (semantics): Preserves I-ST-7 and queue S1-S2 (only navigation bumps the generation) and the campaign's "generation
     *   trap" ruling (`MediaSyncProjection.kt:112-113`). DECLARED: the projection's 250 ms poll is not run; its gate is
     *   pinned as text in `QueueEventBridgeTest`, and this test pins its input, the published generation. Fails if the
     *   withdrawal bumps either counter.
     */
    @Test
    fun `no withdrawal bumps the generation, so the media-session position stays live`() {
        val x = track("x")
        val edits: List<Pair<String, (Rig) -> QueueEvent>> = listOf(
            "insert" to { QueueEvent.InsertAfterCurrent(listOf(x)) },
            "repeat ONE" to { QueueEvent.SetRepeatMode(RepeatMode.ONE) },
            "move" to { QueueEvent.MoveTrack(3, 2) },
            "removal of B" to { QueueEvent.RemoveTrack(2) },
            "removal of B by id" to { r -> QueueEvent.RemoveTrackByEntryId(idOf(r, b)) },
        )
        for ((label, event) in edits) {
            val r = zabc()
            stage(r)
            val gen = r.coordinator.currentGeneration.get()
            edit(r, event(r))
            assertEquals("$label: generation", gen, r.coordinator.currentGeneration.get())
            assertEquals("$label: published generation", gen, shown(r).currentGeneration)
            assertNotNull("$label: it did withdraw", refire(r))
        }
        val tracks = (0..5).map { track("t$it") }
        val (changing, _) = shuffleSeeds(tracks)
        val s = rig(QueueManager(tracks, random = Random(changing)).also { it.jumpTo(0) })
        stage(s)
        val gen = s.coordinator.currentGeneration.get()
        edit(s, QueueEvent.SetShuffleMode(ShuffleMode.ON))
        assertEquals("shuffle: published generation", gen, shown(s).currentGeneration)
        assertNotNull("shuffle: it did withdraw", refire(s))
    }

    /**
     * TA1 (what tested): Basshead's Benediction G2b. [Z, A, B, C], pointer on A, B STAGED. The REAL
     *   `withdrawStagedSuccessorForTemperedCrossing` (the tempered slider crossed 0 on a DSD session) withdraws through
     *   the same body as an edit: it returns true, the latch and context clear, and a tick re-fires for B itself with B's
     *   entry id; the generation, the epoch and the published generation hold; the pointer stays on A. CONTROL: with a
     *   transition pending (the G1 window) it returns false and the latch holds.
     * TA2 (user-observable): moving the bass benediction off or onto 0 in the last seconds of a DSD track lines the next
     *   DSD track up again for the new setting, native or decimated, rather than the regime chosen before the move.
     * TA3 (semantics): execution doc §5.3b (native DSD: "on s crossing 0 in either direction, a staged successor is
     *   re-staged", Juris P2-1), by the withdrawal of the Rite of the Sounding Track G2 (I-ST-5, I-ST-7). DECLARED: the
     *   staged successor is a float payload in this shell; the regime the re-staged prewarm chooses is the prewarm's own
     *   (`buildDsdPrewarmPayload`'s tempered check, pinned in TemperedWiringTest).
     */
    @Test
    fun `a tempered crossing of 0 re-stages the successor by the edit's withdrawal`() {
        val r = zabc()
        stage(r)
        val gen = r.coordinator.currentGeneration.get()
        val epoch = r.bridge.cancellationEpoch.get()
        assertTrue("it withdraws", r.bridge.withdrawStagedSuccessorForTemperedCrossing())
        assertEquals(gen, r.coordinator.currentGeneration.get())
        assertEquals(epoch, r.bridge.cancellationEpoch.get())
        assertSame(a, r.manager.currentTrack())
        assertRefiresFor(r, b, "tempered crossing")

        val held = zabc()
        stage(held)
        held.bridge.pendingTransitionCount.set(1)
        assertFalse("a pending transition is the G1 window: untouched", held.bridge.withdrawStagedSuccessorForTemperedCrossing())
        held.bridge.pendingTransitionCount.set(0)
        assertLatchHeld(held, "pending transition")
    }

    // ---- 3. Late prewarm results ----

    /**
     * TA1 (what tested): [Z, A, B, C], pointer on A, the prewarm for B is BUILDING (the controller holds a built Ready for B;
     *   the coordinator saw Building(B)). An insert of X makes X the true next, and the REAL helper withdraws: the
     *   controller is Idle and B's payload is released (its close flag set), the withdrawal's CancelPrewarm having
     *   reached the controller (the one effect the shell can see of that command). The shell does not run the
     *   controller's collector, so the controller's Idle is relayed to the bridge by hand, as the collector would.
     *   Then a LATE result for the old target arrives through the REAL `dispatchQueueEvent(PrewarmUpdated)`: (1) Building(B,
     *   target B's id), (2) a Ready(B) built again by a racing builder, (3) Failed(B). After each the coordinator stored
     *   nothing (a tick still fires BeginPrewarm for X: a stored context would hold it silent) and no SwapSource was
     *   staged; after (2) the Ready's payload is RELEASED (the close flag set, the controller Idle). CONTROL: a Ready for
     *   X itself (the current true next) is accepted and stages a SwapSource to X. Branch reached: `handlePrewarmUpdated`'s
     *   target check for all three context kinds, and `executeQueueCancelPrewarm` on a dropped result.
     *
     * TA2 (user-observable): A song prepared for the old next position never plays; the song the queue now names next does,
     *   and the memory held for the discarded preparation is given back.
     *
     * TA3 (semantics): Preserves I-ST-5 and the campaign's "target check on late prewarm results" (Logis P1-7: drops any
     *   Building, Ready or Failed whose target is not `trueNextEntryId()`, emitting CancelPrewarm to release the payload).
     *   DECLARED: the collector's relay is performed by the test; the race it models is the controller's build
     *   finishing after the edit.
     */
    @Test
    fun `a late building, ready or failed result for the old target is dropped and its payload released`() {
        val r = zabc()
        val begin = building(r)
        assertSame(b, begin.request)
        assertEquals(idOf(r, b), begin.targetEntryId)
        val firstFlag = r.closed.getValue("b")

        val x = track("x")
        edit(r, QueueEvent.InsertAfterCurrent(listOf(x)))
        assertTrue("the withdrawal's CancelPrewarm released the built payload", firstFlag.get())
        assertTrue("and the controller is Idle", r.controller.context.value is PrewarmContext.Idle)
        r.bridge.dispatchQueueEvent(QueueEvent.PrewarmUpdated(r.controller.context.value))   // the collector's relay of Idle

        val gen = r.coordinator.currentGeneration.get()
        val bId = idOf(r, b)
        val staleCommands = mutableListOf<List<QueueCommand>>()
        // (1) a late Building for B.
        staleCommands += r.coordinator.onEvent(QueueEvent.PrewarmUpdated(PrewarmContext.Building(b, gen, bId)))
        // (3) a late Failed for B.
        staleCommands += r.coordinator.onEvent(QueueEvent.PrewarmUpdated(PrewarmContext.Failed(b, "late", gen, bId)))
        for (cmds in staleCommands) {
            assertTrue("a dropped result asks for the prewarm to be cancelled", cmds.any { it is QueueCommand.CancelPrewarm })
            assertTrue("and stages nothing", cmds.none { it is QueueCommand.SwapSource })
        }
        assertRefiresFor(r, x, "after the dropped Building and Failed the latch and context are still clear")
        r.coordinator.rearmPrewarm()

        // (2) a late Ready for B: a racing builder finishes after the edit; the REAL bridge executes the CancelPrewarm.
        runBlocking { r.controller.beginPrewarm(b, gen, regime, targetEntryId = bId) }
        val lateFlag = r.closed.getValue("b")
        val lateReady = r.controller.context.value as PrewarmContext.Ready
        assertFalse("the late payload is live until it is dropped", lateFlag.get())
        r.bridge.dispatchQueueEvent(QueueEvent.PrewarmUpdated(lateReady))
        assertTrue("the dropped Ready's payload is released", lateFlag.get())
        assertTrue("and the controller is Idle", r.controller.context.value is PrewarmContext.Idle)
        r.bridge.dispatchQueueEvent(QueueEvent.PrewarmUpdated(r.controller.context.value))
        assertRefiresFor(r, x, "after the dropped Ready the prewarm is free to fire for X")

        // CONTROL: a Ready for the current true next is accepted.
        val xBegin = QueueCommand.BeginPrewarm(x, gen, idOf(r, x))
        build(r, xBegin)
        val accepted = r.coordinator.onEvent(QueueEvent.PrewarmUpdated(r.controller.context.value))
        assertSame("a Ready for the true next stages", x, accepted.filterIsInstance<QueueCommand.SwapSource>().single().request)
    }

    // ---- 4. The locked swap (Regent's ruling "Lock the swap", campaign doc 11.8) ----
    // RETIRED: `the commit fence voids a stale swap without stopping the session`. The fence it tested is removed, and its
    // TA2 overclaimed: it fed `SessionTerminated` by hand, so it never witnessed that the swappable had already installed B.

    /** A source that is exhausted at once and never yields a frame (the outgoing track A, played out). */
    private fun exhaustedSource() = object : PcmFloatSource {
        override val sampleRateHz = 48000
        override val channelCount = 2
        override val sourceBitDepth = 24
        override val isExhausted = true
        override fun readInterleaved(target: FloatArray, requestedFrames: Int) = 0
        override fun close() {}
    }

    /** The incoming track B: yields 0.5 frames until closed; [reads] counts the frames it ever handed out. */
    private class IncomingSource(val closedFlag: AtomicBoolean, val reads: java.util.concurrent.atomic.AtomicInteger) : PcmFloatSource {
        override val sampleRateHz = 48000
        override val channelCount = 2
        override val sourceBitDepth = 24
        override val isExhausted = false
        override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int {
            target.fill(0.5f); reads.addAndGet(requestedFrames); return requestedFrames
        }
        override fun close() { closedFlag.set(true) }
    }

    /**
     * TA1 (what tested): A REAL `SwappablePcmSource` whose current source A is exhausted and whose pending swap is B (a
     *   source that would yield 0.5 frames), installed as the bridge's active swappable. [Z, A, B, C], pointer on A, B
     *   STAGED. Before the edit the swappable is not exhausted (a swap is pending) and a read would reach B. The REAL
     *   `dispatchQueueEvent(InsertAfterCurrent([X]))` changes the true next. After it: `hasPendingSwap` is false, B's
     *   source was closed, `isExhausted` is TRUE, and `readInterleaved` returns 0 frames, writes none into the buffer
     *   (it stays all zero) and B's source was never read (0 frames handed out), however many times the pacing loop
     *   reads. CONTROL: an edit that does not change the true next (Repeat ALL mid-queue) leaves B pending and not
     *   exhausted. Branch reached: the edit-time exclusion's discard of the pending swap, observed on the source that the
     *   pacing loop reads.
     *
     * TA2 (user-observable): What this witnesses: after such an edit the engine's source holds nothing of the old next
     *   song, so when the current song ends the source is finished and reads yield silence rather than that song's audio;
     *   that is the state in which the queue's new next song can begin at the boundary. NOT witnessed here: the cold
     *   start of the new next song and the session's own end (the pacing loop and the session are not run).
     *
     * TA3 (semantics): Preserves I-ST-5 (no staged swap aimed at the old next track) and F2 (b)'s outcome as re-ruled
     *   ("Lock the swap"): an edit before the commit voids the staged swap, A plays out. This is the revert-check test:
     *   with the discard disabled, B stays pending, `isExhausted` is false and the read returns B's frames. DECLARED: the
     *   pacing loop is replaced by direct reads on the swappable; the bridge's session is absent.
     */
    @Test
    fun `an edit discards the pending swap so A plays out and B never sounds`() {
        val r = zabc()
        stage(r)
        val closedB = AtomicBoolean(false)
        val reads = java.util.concurrent.atomic.AtomicInteger(0)
        val swappable = com.voxmachinaaudio.player.audio.source.SwappablePcmSource(exhaustedSource())
        val gen = r.coordinator.currentGeneration.get()
        assertTrue(swappable.prepareSwap(IncomingSource(closedB, reads), 200L, gen, { r.coordinator.currentGeneration.get() }))
        bridgeField("getActiveSwappableSource").set(r.bridge, { swappable })
        assertFalse("while B is pending the source is not finished", swappable.isExhausted)

        edit(r, QueueEvent.SetRepeatMode(RepeatMode.ALL))
        assertTrue("an edit that keeps the next leaves B pending", swappable.hasPendingSwap)
        assertFalse(closedB.get())

        edit(r, QueueEvent.InsertAfterCurrent(listOf(track("x"))))
        assertFalse("B is discarded", swappable.hasPendingSwap)
        assertTrue("B's source was released", closedB.get())
        assertTrue("A plays out: the source is exhausted", swappable.isExhausted)
        val buffer = FloatArray(64)
        repeat(5) { assertEquals("no frame follows A", 0, swappable.readInterleaved(buffer, 64)) }
        assertTrue("and none of B's audio reached the buffer", buffer.all { it == 0f })
        assertEquals("B was never read", 0, reads.get())
    }

    /**
     * TA1 (what tested): A REAL `SwappablePcmSource` with A exhausted and B pending, whose commit callback is held
     *   mid-flight on a PACING THREAD (a latch inside the callback; the commit has installed B and the callback has not
     *   returned), with a session shell whose target is A + B = 1200 and the extension record and the drain signal raised.
     *   An edit thread then dispatches `InsertAfterCurrent([X])` through the REAL bridge. (1) While the callback is held
     *   the edit has NOT applied: after 300 ms its thread is alive and the queue still has 4 tracks. (2) The callback is
     *   released; it replays the commit's queue hold (`commit`: the pointer moves to B, the ledger count 1). (3) The
     *   edit thread then finishes (joined within 5 s), and the edit applied as a WINDOW edit: X is in the queue after B,
     *   the pointer is on B, the session shell's target is still 1200 and the drain signal is still raised (no
     *   withdrawal reversed anything), the generation and epoch hold. The flag `isCommitInFlight` is false once the
     *   callback has returned, and the edit finished under 500 ms after the release (a deleted `finally` clear would leave
     *   the edit waiting out the 1000 ms bound and fail this). Branch reached: the exclusion's commit-in-flight wait and
     *   its retry as a window edit. The bound of the wait is exercised by the overrun test below.
     *
     * TA2 (user-observable): What this witnesses: a queue edit made at the very instant the next song takes over waits for
     *   the hand-over to finish and then applies relative to the song that has taken over; it neither lands in the middle
     *   of the hand-over nor undoes it. NOT witnessed: audible output.
     *
     * TA3 (semantics): Preserves F2 (b) as re-ruled ("Lock the swap": an edit lands wholly before the swap or wholly after
     *   the commit hold, where it is a window edit under G1 / F1 (c)) and I-ST-7. DECLARED: the commit callback is the
     *   test's replay of the commit hold, not the bridge's closure; the pacing thread is a test thread calling
     *   `readInterleaved`.
     */
    @Test
    fun `an edit during a commit in flight waits for the commit hold and applies as a window edit`() {
        val r = zabc()
        val swap = stage(r)
        val s = attachSession(r, r.coordinator.currentGeneration.get())
        // attachSession staged its own pending swap on its own swappable; use a dedicated one for this test.
        val swappable = com.voxmachinaaudio.player.audio.source.SwappablePcmSource(exhaustedSource())
        val inside = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val gen = r.coordinator.currentGeneration.get()
        assertTrue(swappable.prepareSwap(
            IncomingSource(AtomicBoolean(false), java.util.concurrent.atomic.AtomicInteger(0)), 200L, gen,
            { r.coordinator.currentGeneration.get() },
            onSwapCommitted = {
                inside.countDown()
                release.await(10, java.util.concurrent.TimeUnit.SECONDS)
                commit(r, a, b)
            },
        ))
        bridgeField("getActiveSwappableSource").set(r.bridge, { swappable })

        val pacing = Thread { swappable.readInterleaved(FloatArray(64), 64) }.also { it.start() }
        assertTrue("the commit is in flight", inside.await(5, java.util.concurrent.TimeUnit.SECONDS))
        val x = track("x")
        val failure = AtomicReference<Throwable?>(null)
        val editor = Thread {
            try { r.bridge.dispatchQueueEvent(QueueEvent.InsertAfterCurrent(listOf(x))) } catch (t: Throwable) { failure.set(t) }
        }.also { it.start() }
        Thread.sleep(300)
        assertTrue("the edit is waiting for the commit", editor.isAlive)
        assertEquals("and has not applied", 4, r.manager.snapshot().tracks.size)

        val releasedAt = System.nanoTime()
        release.countDown()
        editor.join(5_000)
        val finishedAfterMs = (System.nanoTime() - releasedAt) / 1_000_000L
        pacing.join(5_000)
        assertFalse("the edit finished", editor.isAlive)
        assertTrue("it finished well under the 1000 ms wait bound (took $finishedAfterMs ms): the flag cleared when the callback returned",
            finishedAfterMs < 500L)
        assertFalse("the commit-in-flight flag is clear once the callback has returned", swappable.isCommitInFlight)
        assertNull(failure.get())
        assertEquals("the edit applied", 5, r.manager.snapshot().tracks.size)
        assertSame("after the commit: the pointer is on B", b, r.manager.currentTrack())
        assertEquals("X sits after B", listOf(z, a, b, x, c), r.manager.snapshot().tracks)
        assertEquals("no withdrawal reversed the extension", 1_200L, s.target.get())
        assertTrue("and none cleared the drain signal", s.signal.get())
        assertEquals("the generation holds", gen, r.coordinator.currentGeneration.get())
        assertEquals(swap.generation, gen)
    }

    /**
     * TA1 (what tested): [Z, A, B, C], pointer on A, B STAGED. An insert of X withdraws (the REAL dispatch; a tick
     *   re-fires for X, which re-sets the latch). The coordinator then receives `SkipNext`: its T14 state is in force,
     *   `isImmediateCutPending` is true and a tick is silent (the Skip's latch holds). A SECOND covered edit then
     *   lands (Insert Y) while the cut is in flight: it withdraws nothing, so the Skip's latch and flag are still held
     *   afterwards. Branch reached: the helper's ordering against a Skip, on both sides of it.
     *
     * TA2 (user-observable): What this witnesses: a skip tapped right after a queue edit keeps the engine from preparing
     *   a second track behind the skip's own preparation, and a further edit during the skip does not disturb it. NOT
     *   witnessed: the interleaving of the two threads (the exclusion makes the withdrawal wholly precede or follow the
     *   Skip's own hold; this test pins the two sequential orders).
     *
     * TA3 (semantics): Preserves the queue.T14 suppression window (`handleSkipNext` holds the latch and the flag until the
     *   cut completes) and Logis P1-2 (a withdrawal must not clear a Skip's latch or flag).
     */
    @Test
    fun `a skip after a withdrawal keeps its immediate-cut latch and flag`() {
        val r = zabc()
        stage(r)
        edit(r, QueueEvent.InsertAfterCurrent(listOf(track("x"))))
        assertNotNull("the edit withdrew: a tick re-fires", refire(r))

        r.coordinator.onEvent(QueueEvent.SkipNext)
        assertTrue("the Skip's T14 flag is raised", r.coordinator.isImmediateCutPending)
        assertLatchHeld(r, "the Skip's latch")

        r.bridge.dispatchQueueEvent(QueueEvent.InsertAfterCurrent(listOf(track("y"))))
        assertTrue("a later edit leaves the flag", r.coordinator.isImmediateCutPending)
        assertLatchHeld(r, "the Skip's latch after a further edit")
    }

    /**
     * TA1 (what tested): Source pins, comments stripped. (1) `executeQueueBeginPrewarm` passes
     *   `targetEntryId = command.targetEntryId` to `controller.beginPrewarm`. (2) The coordinator's prewarm trigger arms
     *   (`pacingPrewarmCommands`) build `BeginPrewarm(..., queueManager.trueNextEntryId())` in both phases (two sites).
     *   (3) `executeQueueSwapSource` reads `command.toEntryId` (the staged target the staging re-verify compares with
     *   `trueNextEntryId()`).
     *
     * TA2 (user-observable): What this witnesses: nothing audible; it keeps the ids the withdrawal compares carried from the
     *   tick that chose the next song to the staging that lines it up.
     *
     * TA3 (semantics): Preserves Scrutator P1-3 (no test pinned `toEntryId` or `targetEntryId` threading). LIMITS
     *   (declared): text pins, not behaviour; the behavioural legs are the staging and late-result tests.
     */
    @Test
    fun `source pins - the entry ids are threaded from the tick to the staging`() {
        val src = bridgeSource()
        val begin = bodyOf(src, "private fun executeQueueBeginPrewarm(command: QueueCommand.BeginPrewarm) {")
        assertTrue(begin.contains("targetEntryId = command.targetEntryId"))
        val staging = memberBody(src, "private fun stageSwapLocked(")
        assertTrue("staging compares the staged target with the true next",
            staging.contains("val toEntryId = command.toEntryId") && staging.contains("toEntryId != queueManager.trueNextEntryId()"))
        assertTrue("every arm stages through it", memberBody(src, "private fun executeQueueSwapSource(").contains("stageSwapLocked("))
        val root = java.io.File(System.getProperty("user.dir") ?: ".").absoluteFile.let { f ->
            generateSequence(f) { it.parentFile }.map { java.io.File(it, "app/src/main/java/com/voxmachinaaudio/player") }.first { it.isDirectory }
        }
        val coordinatorSrc = java.io.File(root, "engine/queue/PlaybackQueueCoordinator.kt").readText().replace("\r\n", "\n")
        val sites = Regex("""QueueCommand\.BeginPrewarm\(nextTrack, currentGeneration\.get\(\), queueManager\.trueNextEntryId\(\)\)""")
            .findAll(coordinatorSrc).count()
        assertEquals("both trigger phases carry the target id", 2, sites)
    }

    // ---- 5. A T14 in flight, and a commit pending ----

    /**
     * TA1 (what tested): [Z, A, B, C], pointer on A, B STAGED, then the coordinator's `_immediateCutPending` raised by
     *   reflection (a T14 immediate cut is in flight). An insert of X changes the true next, and the REAL dispatch
     *   withdraws NOTHING: a tick stays silent (the latch is held). CONTROL: with the flag cleared, a second insert
     *   (Y) changes the true next again and now the prewarm re-fires for Y: the flag was the only gate. Branch reached:
     *   the helper's `_immediateCutPending` refusal.
     *
     * TA2 (user-observable): A queue edit made while a skip is mid-way never disturbs that skip's own preparation.
     *
     * TA3 (semantics): Preserves the campaign's G2 helper rule (Juris P1-4: acts only when `_immediateCutPending` is
     *   false) and the T14 suppression window (`handleSkipNext`), which owns the latch and the prewarm while it runs.
     */
    @Test
    fun `an edit during an in-flight immediate cut withdraws nothing`() {
        val r = zabc()
        stage(r)
        coordinatorField("_immediateCutPending").set(r.coordinator, true)
        val x = track("x")
        edit(r, QueueEvent.InsertAfterCurrent(listOf(x)))
        assertEquals("the true next did change", idOf(r, x), r.manager.trueNextEntryId())
        assertLatchHeld(r, "T14 in flight")

        coordinatorField("_immediateCutPending").set(r.coordinator, false)
        val y = track("y")
        edit(r, QueueEvent.InsertAfterCurrent(listOf(y)))
        assertRefiresFor(r, y, "with the T14 over")
    }

    /** The commit replay of the window tests: the real `commitDrainSwap`, the ledger count and the unpushed flag, as the commit closure's one hold leaves them. */
    private fun commit(r: Rig, from: OneFilePlaybackRequest, to: OneFilePlaybackRequest) = synchronized(r.bridge.queueLock) {
        val fromEntryId = r.manager.currentEntryId()
        val audibleFrom = audibleFromAtCommit(from, fromEntryId)
        val cmds = r.coordinator.commitDrainSwap(from, to, r.coordinator.currentGeneration.get())
        assertFalse("the replayed commit is not the void path", cmds.any { it is QueueCommand.StopSession })
        r.bridge.pendingTransitionCount.incrementAndGet()
        bridgeField("audibleFromUnpushed").set(r.bridge, audibleFrom)
        Triple(from, fromEntryId, cmds)
    }

    /** The §TR6(b) push: the transition joins the ledger and the unpushed flag clears. */
    private fun push(r: Rig, to: OneFilePlaybackRequest, c: Triple<OneFilePlaybackRequest, Long?, List<QueueCommand>>): QueueEventBridge.PendingTransition =
        synchronized(r.bridge.queueLock) {
            QueueEventBridge.PendingTransition(
                generation = r.coordinator.currentGeneration.get(), newTrackOffsetFrames = 0, newDurationFrames = 1,
                trackName = to.displayName, request = to, sourceMetadata = null, fileDurationMs = null, fromTrack = c.first,
                epoch = r.bridge.cancellationEpoch.get(), displayCommands = c.third,
                audibleFromCommit = audibleFromAtCommit(c.first, c.second) != null, fromEntryId = c.second, toEntryId = r.manager.currentEntryId(),
            ).also {
                r.bridge.pendingTransitions.addLast(it)
                bridgeField("audibleFromUnpushed").set(r.bridge, null)
            }
        }

    /**
     * TA1 (what tested): [Z, A, B, C], pointer on A, B staged and then COMMITTED by the replay (the pointer on B, the ledger
     *   count 1, the transition pushed; A still sounds). A tick prewarms C (the latch is held for it). An insert of X
     *   (after B, the committed track: the ruled F1 (c) residue) changes the true next from C to X, and the REAL dispatch
     *   withdraws NOTHING: a tick stays silent, the generation and epoch hold, the pointer stays on B. CONTROL: the boundary
     *   is then taken (the transition leaves the ledger and the count returns to 0), and a second insert (Y) changes the
     *   true next again and the prewarm re-fires for Y. Branch reached: the helper's refusal while a commit is pending.
     *
     * TA2 (user-observable): An edit made after the next song has already been committed but before it is heard is governed
     *   by the commit window's rules (relative to the committed song), and never tears down the gapless hand-over that is
     *   under way.
     *
     * TA3 (semantics): Preserves the campaign's "G2 covers only the pre-commit interval; after the commit, G1-R governs",
     *   the helper rule "no commit is pending" and the F1 (c) ruled residue. DECLARED: the commit and the push are replayed.
     */
    @Test
    fun `an edit while a commit is pending withdraws nothing`() {
        val r = zabc()
        stage(r)
        val committed = commit(r, a, b)
        push(r, b, committed)
        assertSame("the pointer is on B", b, r.manager.currentTrack())
        assertEquals("C is the lookahead from B", c, refire(r)?.request)   // the latch is now held for C

        val x = track("x")
        val gen = r.coordinator.currentGeneration.get()
        r.bridge.dispatchQueueEvent(QueueEvent.InsertAfterCurrent(listOf(x)))
        assertEquals("the true next did change (C to X)", idOf(r, x), r.manager.trueNextEntryId())
        assertEquals(gen, r.coordinator.currentGeneration.get())
        assertSame("the pointer stays on B", b, r.manager.currentTrack())
        assertLatchHeld(r, "a commit pending")

        // The boundary is taken: the ledger empties.
        synchronized(r.bridge.queueLock) { r.bridge.pendingTransitions.pollFirst(); r.bridge.pendingTransitionCount.decrementAndGet() }
        val y = track("y")
        r.bridge.dispatchQueueEvent(QueueEvent.InsertAfterCurrent(listOf(y)))
        assertRefiresFor(r, y, "with no commit pending")
    }

    // ---- 6. The session-side withdrawal (behavioural on a session shell and a real swappable) ----

    private fun fakeSource(closedFlag: AtomicBoolean) = object : PcmFloatSource {
        override val sampleRateHz = 48000
        override val channelCount = 2
        override val sourceBitDepth = 24
        override val isExhausted = false
        override fun readInterleaved(target: FloatArray, requestedFrames: Int) = 0
        override fun close() { closedFlag.set(true) }
    }

    /** The session-side state a staged drain-phase swap leaves: A's target pre-extended by B, B in the swappable, the signal raised. */
    private class Session(
        val shell: com.voxmachinaaudio.player.engine.session.PacedStreamingSession,
        val swappable: com.voxmachinaaudio.player.audio.source.SwappablePcmSource,
        val stagedClosed: AtomicBoolean,
        val target: java.util.concurrent.atomic.AtomicLong,
        val signal: AtomicBoolean,
    )

    private fun attachSession(r: Rig, recordGeneration: Long?): Session {
        val stagedClosed = AtomicBoolean(false)
        val swappable = com.voxmachinaaudio.player.audio.source.SwappablePcmSource(fakeSource(AtomicBoolean(false)))
        val gen = r.coordinator.currentGeneration.get()
        assertTrue(swappable.prepareSwap(fakeSource(stagedClosed), 200L, gen, { r.coordinator.currentGeneration.get() }))
        assertTrue(swappable.hasPendingSwap)
        val shell = unsafe.allocateInstance(com.voxmachinaaudio.player.engine.session.PacedStreamingSession::class.java)
            as com.voxmachinaaudio.player.engine.session.PacedStreamingSession
        val target = java.util.concurrent.atomic.AtomicLong(1_000L + 200L)   // A (1000) pre-extended by B (200)
        val signal = AtomicBoolean(true)
        fun sessionField(name: String, value: Any) = shell.javaClass.getDeclaredField(name).also { it.isAccessible = true }.set(shell, value)
        sessionField("_targetFrames", target)
        sessionField("_drainSwapPending", signal)
        bridgeField("getActiveSession").set(r.bridge, { shell })
        bridgeField("getActiveSwappableSource").set(r.bridge, { swappable })
        if (recordGeneration != null) {
            @Suppress("UNCHECKED_CAST")
            (bridgeField("stagedDrainExtension").get(r.bridge) as AtomicReference<Pair<Long, Long>?>).set(recordGeneration to 200L)
        }
        return Session(shell, swappable, stagedClosed, target, signal)
    }

    private fun extensionRecord(r: Rig) = (bridgeField("stagedDrainExtension").get(r.bridge) as AtomicReference<*>).get()

    /**
     * TA1 (what tested): [Z, A, B, C], pointer on A, B STAGED, with a session SHELL carrying A's target pre-extended by B
     *   (1000 + 200 = 1200), the drain-swap signal raised, a REAL `SwappablePcmSource` holding B's source as its pending
     *   swap, and the bridge's extension record (current generation, 200) as `executeQueueSwapSource` leaves it. (1) An
     *   insert of X, dispatched for real, withdraws: the swappable has NO pending swap and B's source was closed
     *   (`cancelPendingSwap`), the target is back to 1000 (A alone), the signal is clear, the record is consumed; then X's
     *   own staging extends by its span (300) and the target reads 1300, A + X and not A + B + X. (2) CONTROL, an edit
     *   that does not change the true next (Repeat ALL mid-queue): the pending swap, the 1200 target, the signal and the
     *   record all stand. (3) A record left by an OLDER generation is ignored: the target stays 1200 (nothing to reverse)
     *   while the swap and the signal are still withdrawn. Branch reached: `applyEditLocked`'s withdrawal with a session,
     *   a swappable, a current and a stale record.
     *
     * TA2 (user-observable): After a late "play next" the current song's playing time is not stretched by the removed
     *   song's length: it ends when it should and the chosen song follows, with no silence, no early stop and no repeat.
     *
     * TA3 (semantics): Preserves I-ST-5 (no staged swap or target extension aimed at the old next track) and the campaign's
     *   withdrawal list (cancelPendingSwap, reverse the extension with the negative span, clear the drain-swap signal).
     *   DECLARED: the extension record is installed by the test as `executeQueueSwapSource` leaves it (the swap command
     *   cannot run without a native session; its write is pinned as text below); the session is an allocated shell
     *   carrying only the target and the signal.
     */
    @Test
    fun `a withdrawal cancels the pending swap, reverses the extension and clears the signal`() {
        val r = zabc()
        stage(r)
        val s = attachSession(r, r.coordinator.currentGeneration.get())
        val x = track("x")
        edit(r, QueueEvent.InsertAfterCurrent(listOf(x)))
        assertFalse("the swappable holds no pending swap", s.swappable.hasPendingSwap)
        assertTrue("B's staged source was closed", s.stagedClosed.get())
        assertEquals("the extension is reversed: A alone", 1_000L, s.target.get())
        assertFalse("the drain-swap signal is cleared", s.signal.get())
        assertNull("the record is consumed", extensionRecord(r))
        s.shell.extendTargetFrames(300L)   // X's staging extends by its own span
        assertEquals("the target is A + X, not A + B + X", 1_300L, s.target.get())

        val k = zabc()
        stage(k)
        val ks = attachSession(k, k.coordinator.currentGeneration.get())
        edit(k, QueueEvent.SetRepeatMode(RepeatMode.ALL))
        assertTrue("no change: the swap stands", ks.swappable.hasPendingSwap)
        assertFalse(ks.stagedClosed.get())
        assertEquals(1_200L, ks.target.get())
        assertTrue(ks.signal.get())
        assertNotNull(extensionRecord(k))

        val o = zabc()
        stage(o)
        val os = attachSession(o, o.coordinator.currentGeneration.get() - 1)
        edit(o, QueueEvent.InsertAfterCurrent(listOf(track("y"))))
        assertEquals("an older generation's record is not reversed", 1_200L, os.target.get())
        assertFalse(os.swappable.hasPendingSwap)
        assertFalse(os.signal.get())
    }

    private fun bridgeSource(): String {
        val root = generateSequence(java.io.File(System.getProperty("user.dir") ?: ".").absoluteFile) { it.parentFile }
            .flatMap { sequenceOf(java.io.File(it, "app/src/main/java/com/voxmachinaaudio/player"), java.io.File(it, "src/main/java/com/voxmachinaaudio/player")) }
            .first { it.isDirectory }
        return java.io.File(root, "engine/queue/QueueEventBridge.kt").readText().replace("\r\n", "\n")
    }

    /** [src] from [header] to the next member of the class (its KDoc or declaration at the 4-space indent), comments dropped. */
    private fun memberBody(src: String, header: String): String {
        val at = src.indexOf(header)
        assertTrue("$header is found", at >= 0)
        assertEquals("$header is unique", -1, src.indexOf(header, at + header.length))
        val rest = src.substring(at + header.length)
        val end = Regex("\n    (/\\*\\*|private |internal |fun )").find(rest)?.range?.first ?: rest.length
        return (header + rest.substring(0, end)).lines().filterNot { it.trim().startsWith("//") || it.trim().startsWith("*") }.joinToString("\n")
    }

    /**
     * `executeQueueSwapSource` together with `buildDrainSwapCommit` (which holds its commit callback) and the six member
     * functions its routing arms call (each holds one arm's body), each taken by [memberBody].
     */
    private fun swapSourceWithArmBodies(src: String): String =
        (listOf("private fun executeQueueSwapSource(", "private fun buildDrainSwapCommit(") +
            listOf("Float", "Integer", "DsdJoin", "Dop", "Native", "Modulated").map { "private fun stage${it}Swap(" })
            .joinToString("\n") { memberBody(src, it) }

    /** [src] from [header] on to the first line that closes at the function's indent, with whole-line comments dropped. */
    private fun bodyOf(src: String, header: String): String {
        val at = src.indexOf(header)
        assertTrue("$header is found", at >= 0)
        assertEquals("$header is unique", -1, src.indexOf(header, at + header.length))
        val rest = src.substring(at)
        val end = rest.indexOf("\n    }\n")
        return rest.substring(0, end).lines().filterNot { it.trim().startsWith("//") || it.trim().startsWith("*") }.joinToString("\n")
    }

    /**
     * TA1 (what tested): Source pins on `QueueEventBridge.kt`, comments stripped. (1) `applyEditLocked` runs inside
     *   `withSwapExcluded`, calls the shared `withdrawStagedSwapLocked(discardPending)` and only then clears the prewarm
     *   intent (`withdrawPrewarmIntent()`); its withdrawal condition holds no commit in flight, no pending commit, no T14,
     *   and an unmoved generation. (1b) `withdrawStagedSwapLocked` discards the pending swap (`discardPending()`), then
     *   reverses the drain extension (`extendTargetFrames(-`), then clears the drain-swap signal (`clearDrainSwapPending()`),
     *   then claims the staged DSD pipeline (`pendingStagedDsdPipeline.getAndSet(null)`). (2)
     *   `runWithdrawCleanup` (outside the holds) cancels the captured job and guard, `cancelIfCurrent`, and stops the
     *   captured staged DSD pipeline (`stopAndJoin`). (3) `stageSwapLocked` extends, then records, then signals, after
     *   `prepare()`, in its one `queueLock` hold.
     *
     * TA2 (user-observable): What this witnesses: nothing audible. It keeps the withdrawal's steps and their order; the
     *   effects the shell can observe are covered by the behavioural tests above and in QueueEventBridgeUnbrokenChoiceTest.
     *   A withdrawn staged DSD hand-over leaves no half-built DSD stream behind it only by this order and the captured
     *   claim (not observable on the JVM).
     *
     * TA3 (semantics): Preserves the campaign's withdrawal list (P1-8c, the staged DSD pipeline), D2's extension record, and
     *   the "Lock the swap" ruling (the discard and the latch clear happen inside one hold), now with the one shared body
     *   used by both the edit and the Unbroken Choice pick (the pick's use, with its commit-in-flight leg, is observed
     *   behaviourally in QueueEventBridgeUnbrokenChoiceTest).
     *   LIMITS (declared): text pins. The staged DSD pipeline is a native-thread object with no JVM fake here, so its stop
     *   is pinned, not observed.
     */
    @Test
    fun `source pins - the withdrawal steps, the staging hold and the helper's conditions`() {
        val src = bridgeSource()
        val edit = memberBody(src, "private fun applyEditLocked(")
        val shared = edit.indexOf("withdrawStagedSwapLocked(")
        val intent = edit.indexOf("withdrawPrewarmIntent()")
        assertTrue("the shared withdrawal, then the intent", shared in 0 until intent)
        assertTrue(edit.contains("withSwapExcluded"))
        for (clause in listOf("!commitInFlight", "pendingTransitionCount.get() == 0", "!queueCoordinator.isImmediateCutPending",
            "queueCoordinator.currentGeneration.get() == generationBefore")) {
            assertTrue("the withdrawal condition holds $clause", edit.contains(clause))
        }
        val helper = memberBody(src, "private fun withdrawStagedSwapLocked(")
        val discard = helper.indexOf("discardPending()")
        val reverse = helper.indexOf("extendTargetFrames(-")
        val signal = helper.indexOf("clearDrainSwapPending()")
        val claim = helper.indexOf("pendingStagedDsdPipeline.getAndSet(null)")
        assertTrue("discard, extension reversal, signal, DSD claim", discard in 0 until reverse && reverse in 0 until signal && signal in 0 until claim)
        val cleanup = memberBody(src, "private fun runWithdrawCleanup(")
        assertTrue(cleanup.contains("prewarmJob?.cancel()") && cleanup.contains("cancelIfCurrent(") && cleanup.contains("stagedDsd?.stopAndJoin()"))

        val staging = memberBody(src, "private fun stageSwapLocked(")
        assertTrue("one queueLock hold", staging.contains("synchronized(queueLock)"))
        val prepare = staging.indexOf("prepare()")
        val extend = staging.indexOf("session.extendTargetFrames(trackBDurationFrames)")
        val record = staging.indexOf("stagedDrainExtension.set(command.generation to trackBDurationFrames)")
        val wake = staging.indexOf("session.signalDrainSwapPending()")
        assertTrue("prepare, extend, record, signal", prepare in 0 until extend && extend in 0 until record && record in 0 until wake)
    }

    /**
     * TA1 (what tested): [Z, A, B, C], pointer on A, B STAGED, the coordinator's session flag lowered so the removal emits no
     *   StopSession. The coordinator receives `RemoveTrack(1)`, the CURRENT track: its generation advances and the commands
     *   carry a StartTrack for the new current. That is the premise of the bridge helper's generation-unchanged clause: such
     *   an edit changes the true next but is not withdrawn by the helper (pinned as text above), since the removal's own
     *   restart owns the prewarm. CONTROL: a non-current removal moves no generation (the removal test above).
     *
     * TA2 (user-observable): Removing the playing song restarts playback on the song that takes its place; the lined-up
     *   preparation is replaced by that restart, not by a second, competing withdrawal.
     *
     * TA3 (semantics): Preserves queue S1-S2 (a current-track removal is navigation and bumps the generation) and I-ST-7
     *   (only navigation bumps it). DECLARED: the bridge dispatch of a current removal needs the cold-start machinery
     *   (`executeQueueStartTrack`), absent from the shell, so the helper's refusal is pinned as text, its premise here.
     */
    @Test
    fun `removing the current track is navigation, which the helper leaves to its own restart`() {
        val r = zabc()
        stage(r)
        coordinatorField("_sessionActive").set(r.coordinator, false)
        val gen = r.coordinator.currentGeneration.get()
        val cmds = r.coordinator.onEvent(QueueEvent.RemoveTrack(1))
        assertTrue("the removal is navigation: the generation advances", r.coordinator.currentGeneration.get() > gen)
        assertTrue("and restarts on the new current", cmds.any { it is QueueCommand.StartTrack })
    }

    /**
     * TA1 (what tested): As the commit-in-flight test, but the commit callback is held PAST `COMMIT_WAIT_MS` (1 s): a real
     *   `SwappablePcmSource` with A exhausted and B pending, its callback blocked on a latch for up to 10 s, a session
     *   shell (target 1200, signal raised, extension record). The edit thread dispatches `InsertAfterCurrent([X])`. After
     *   2.2 s, with the callback still held, the edit thread has FINISHED: it overran the wait, logged, and applied the
     *   edit ONCE with no withdrawal. The queue has 5 tracks with X after A (the commit has not run, the pointer is on A),
     *   the session shell's target is still 1200 and the drain signal still raised (nothing was reversed), and the
     *   swappable still reports its commit in flight. The callback is then released and the pacing thread finishes.
     *   Branch reached: the wait's timeout branch.
     *
     * TA2 (user-observable): What this witnesses: a queue edit never hangs behind a hand-over that overruns; after about a
     *   second it is applied, once, and the hand-over is left alone. This outcome is RULED RESIDUE, not a lock guarantee
     *   (the Regent, 2026-11-05: "Keep the 1 s limit"): in this overrun the edit is not excluded from the commit, so it
     *   can sit on either side of the hand-over. NOT witnessed: what the hand-over then does with the inserted song (the
     *   commit hold is the test's, and runs only after the edit).
     *
     * TA3 (semantics): Preserves the Regent's 2026-11-05 ruling of the 1 s overrun fallback as ruled residue
     *   (`COMMIT_WAIT_MS`, then the edit applies once without exclusion and without withdrawal; the lock guarantee does not
     *   hold past the bound) and I-ST-6 for the overrun leg. DECLARED: the 1 s bound is waited out in real time (this test
     *   takes about 1.5 s).
     */
    @Test
    fun `an edit that outwaits a commit in flight applies once without a withdrawal`() {
        val r = zabc()
        stage(r)
        val s = attachSession(r, r.coordinator.currentGeneration.get())
        val swappable = com.voxmachinaaudio.player.audio.source.SwappablePcmSource(exhaustedSource())
        val inside = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val gen = r.coordinator.currentGeneration.get()
        assertTrue(swappable.prepareSwap(
            IncomingSource(AtomicBoolean(false), java.util.concurrent.atomic.AtomicInteger(0)), 200L, gen,
            { r.coordinator.currentGeneration.get() },
            onSwapCommitted = { inside.countDown(); release.await(10, java.util.concurrent.TimeUnit.SECONDS) },
        ))
        bridgeField("getActiveSwappableSource").set(r.bridge, { swappable })
        val pacing = Thread { swappable.readInterleaved(FloatArray(64), 64) }.also { it.start() }
        assertTrue(inside.await(5, java.util.concurrent.TimeUnit.SECONDS))

        val x = track("x")
        val failure = AtomicReference<Throwable?>(null)
        val editor = Thread {
            try { r.bridge.dispatchQueueEvent(QueueEvent.InsertAfterCurrent(listOf(x))) } catch (t: Throwable) { failure.set(t) }
        }.also { it.start() }
        editor.join(2_200)
        try {
            assertFalse("the edit outwaited the bound and finished while the commit is still held", editor.isAlive)
            assertNull(failure.get())
            assertTrue("the commit is still in flight", swappable.isCommitInFlight)
            assertEquals("the edit applied once", listOf(z, a, x, b, c), r.manager.snapshot().tracks)
            assertSame("the commit has not run: the pointer is on A", a, r.manager.currentTrack())
            assertEquals("nothing was reversed", 1_200L, s.target.get())
            assertTrue("and the signal stands", s.signal.get())
            assertEquals(gen, r.coordinator.currentGeneration.get())
        } finally {
            release.countDown()
            pacing.join(5_000)
        }
    }

    /** The real private `stageSwapLocked`, as every `executeQueueSwapSource` arm calls it. Returns whether it staged. */
    private fun stageLocked(
        r: Rig, swap: QueueCommand.SwapSource, session: com.voxmachinaaudio.player.engine.session.PacedStreamingSession,
        span: Long, prepare: () -> Unit,
    ): Boolean {
        val m = QueueEventBridge::class.java.declaredMethods.single { it.name == "stageSwapLocked" }.also { it.isAccessible = true }
        return m.invoke(r.bridge, swap, session, r.bridge.cancellationEpoch.get(), true, span, prepare) as Boolean
    }

    private fun bareSession(target: Long): Pair<com.voxmachinaaudio.player.engine.session.PacedStreamingSession, Pair<java.util.concurrent.atomic.AtomicLong, AtomicBoolean>> {
        val shell = unsafe.allocateInstance(com.voxmachinaaudio.player.engine.session.PacedStreamingSession::class.java)
            as com.voxmachinaaudio.player.engine.session.PacedStreamingSession
        val t = java.util.concurrent.atomic.AtomicLong(target)
        val sig = AtomicBoolean(false)
        shell.javaClass.getDeclaredField("_targetFrames").also { it.isAccessible = true }.set(shell, t)
        shell.javaClass.getDeclaredField("_drainSwapPending").also { it.isAccessible = true }.set(shell, sig)
        return shell to (t to sig)
    }

    /**
     * TA1 (what tested): [Z, A, B, C], pointer on A. B is chosen by the tick, built and turned into a SwapSource
     *   (`toEntryId` = B's), but NOT yet staged. (1) An insert of X lands first (the REAL dispatch). Then the real
     *   private `stageSwapLocked` runs for that SwapSource on a session shell (target 1000, drain phase): it returns false,
     *   its `prepare` is never run (a real swappable holds no pending swap), the target is still 1000 (not A + B, not
     *   A + B + X), the extension record is empty, the drain signal is not raised, and a tick re-fires the prewarm for X.
     *   (2) CONTROL on a fresh rig, no edit: staging returns true, `prepare` ran (the swap is pending), the target reads
     *   1200, the record is (generation, 200) and the signal is raised. (3) A stale generation (a bump before staging)
     *   is refused the same way. Branch reached: the staging hold's target check and its generation barrier.
     *
     * TA2 (user-observable): What this witnesses: a song that a queue edit has displaced as "next" is not lined up behind
     *   the playing song, and the playing song's length is not stretched by it. NOT witnessed: the cold start of the
     *   new next song.
     *
     * TA3 (semantics): Preserves I-ST-5 and the ruling "Lock the swap" (staging re-verifies the target in one queueLock
     *   hold; a stale target stages nothing and the prewarm re-fires). DECLARED: `executeQueueSwapSource`'s arms are not
     *   run; the common hold they all call is.
     */
    @Test
    fun `staging refuses a swap whose target an edit displaced, extends nothing and the prewarm re-fires`() {
        val r = zabc()
        val swap = stage(r)
        val x = track("x")
        edit(r, QueueEvent.InsertAfterCurrent(listOf(x)))
        val (shell, state) = bareSession(1_000L)
        val swappable = com.voxmachinaaudio.player.audio.source.SwappablePcmSource(exhaustedSource())
        val gen = r.coordinator.currentGeneration.get()
        var prepared = false
        val staged = stageLocked(r, swap, shell, 200L) {
            prepared = true
            swappable.prepareSwap(IncomingSource(AtomicBoolean(false), java.util.concurrent.atomic.AtomicInteger(0)), 200L, gen, { gen })
        }
        assertFalse("a displaced target is not staged", staged)
        assertFalse("prepare never ran", prepared)
        assertFalse(swappable.hasPendingSwap)
        assertEquals("the target is not extended", 1_000L, state.first.get())
        assertNull(extensionRecord(r))
        assertFalse("the signal is not raised", state.second.get())
        assertRefiresFor(r, x, "after the refused staging")

        val k = zabc()
        val kSwap = stage(k)
        val (kShell, kState) = bareSession(1_000L)
        val kSwappable = com.voxmachinaaudio.player.audio.source.SwappablePcmSource(exhaustedSource())
        val kGen = k.coordinator.currentGeneration.get()
        assertTrue(stageLocked(k, kSwap, kShell, 200L) {
            kSwappable.prepareSwap(IncomingSource(AtomicBoolean(false), java.util.concurrent.atomic.AtomicInteger(0)), 200L, kGen, { kGen })
        })
        assertTrue("unedited: staged", kSwappable.hasPendingSwap)
        assertEquals(1_200L, kState.first.get())
        assertEquals(kGen to 200L, extensionRecord(k))
        assertTrue(kState.second.get())

        val s = zabc()
        val sSwap = stage(s)
        val (sShell, sState) = bareSession(1_000L)
        s.coordinator.currentGeneration.incrementAndGet()
        assertFalse("a stale generation is refused", stageLocked(s, sSwap, sShell, 200L) { error("must not run") })
        assertEquals(1_000L, sState.first.get())
    }

    /**
     * TA1 (what tested): Source pins on the commit closure after the fold: (1) the closure's queue hold calls
     *   `queueCoordinator.commitDrainSwap(` with exactly `fromTrack`, `toTrack` and `generation` (no staged-id argument)
     *   after the `attemptEpoch != cancellationEpoch.get()) return@synchronized emptyList<QueueCommand>()` stale-epoch
     *   return, G1's order; (2) the removed machinery is gone: no `WithdrawStagedSwap`, no `fenced`, no `pendingToEntryId`
     *   anywhere in the bridge, the queue command file or the coordinator.
     *
     * TA2 (user-observable): What this witnesses: nothing audible; G1's stale-epoch commit (a cancel that landed since the
     *   reactive guard leaves the pointer, latch and ledger alone) is as it was at G1's seal, and the commit-time fence that
     *   could not void a swap is gone.
     *
     * TA3 (semantics): Preserves G1's stale-epoch path (I-ST-4: the commit, the boundary and T14's mechanics unchanged) and
     *   the ruling that the commit-time fence is removed as unreachable. LIMITS (declared): text pins; the G1
     *   behavioural pins in `QueueEventBridgeSoundingTrackTest` are re-run in the same slice.
     */
    @Test
    fun `source pins - the commit closure is G1's and the fence machinery is gone`() {
        val src = bridgeSource()
        val closure = src.substring(src.indexOf("val commitCallback: (Long) -> Unit = commitCallback@{"))
            .lines().filterNot { it.trim().startsWith("//") }.joinToString("\n")
        val stale = closure.indexOf("if (attemptEpoch != cancellationEpoch.get()) return@synchronized emptyList<QueueCommand>()")
        val call = closure.indexOf("queueCoordinator.commitDrainSwap(")
        assertTrue("the stale-epoch return precedes the commit call", stale in 0 until call)
        val args = closure.substring(call, closure.indexOf(")", call))
        assertFalse("no staged-id argument", args.contains("toEntryId"))
        assertTrue(args.contains("fromTrack = pendingFromTrack") && args.contains("toTrack = pendingRequest") && args.contains("generation = pendingGen"))

        val root = java.io.File(System.getProperty("user.dir") ?: ".").absoluteFile.let { f ->
            generateSequence(f) { it.parentFile }.map { java.io.File(it, "app/src/main/java/com/voxmachinaaudio/player/engine/queue") }.first { it.isDirectory }
        }
        for (name in listOf("QueueEventBridge.kt", "QueueCommand.kt", "PlaybackQueueCoordinator.kt")) {
            val code = java.io.File(root, name).readText().lines().filterNot { it.trim().startsWith("//") || it.trim().startsWith("*") || it.trim().startsWith("/*") }.joinToString("\n")
            for (gone in listOf("WithdrawStagedSwap", "pendingToEntryId", "fenced")) {
                assertFalse("$name no longer holds $gone", Regex("\\b$gone\\b").containsMatchIn(code))
            }
        }
    }

    // ---- 7. The refusal at staging against a re-fired prewarm, and the other two swappables ----

    private fun coordinatorValue(r: Rig, name: String): Any? = coordinatorField(name).get(r.coordinator)

    /**
     * TA1 (what tested): [Z, A, B, C], pointer on A, B STAGED. (1) An insert of X withdraws (the REAL dispatch). A tick
     *   re-fires BeginPrewarm for X and the controller builds X; the coordinator is told Building(X), so Building(X) is
     *   TRACKED and the latch is held. Then the STALE SwapSource for B (taken before the edit) reaches the real private
     *   `stageSwapLocked` and is refused. After the refusal: the coordinator's latch is still held and its tracked
     *   context is still the Building(X) (neither cleared), the next tick fires no second BeginPrewarm, and a late
     *   Ready(X) from the controller is STAGED (a SwapSource naming X), not wedged. (2) CONTROL, nothing newer tracked:
     *   B's prewarm is tracked as Building(B) with the latch held when an edit lands during an in-flight immediate cut (no
     *   withdrawal); with the cut over, the stale SwapSource for B is refused and the refusal DOES withdraw: a tick
     *   re-fires for X. Branch reached: the staging refusal's guard in both outcomes (a newer attempt tracked; the stale
     *   entry tracked).
     *
     * TA2 (user-observable): What this witnesses: a late, stale preparation of the old next song cannot cancel the
     *   preparation of the song the queue now names next, so that song is still lined up gaplessly. NOT witnessed: the
     *   audio of either preparation.
     *
     * TA3 (semantics): Preserves I-ST-5 and the ruling "Lock the swap" (a refused stale staging stages nothing; it must not
     *   undo a newer attempt: Logis P1-1, Scrutator interleave). DECLARED: the controller's collector is relayed by hand and
     *   the six `executeQueueSwapSource` arms are not run, only the hold they share.
     */
    @Test
    fun `a refused stale staging leaves a newer prewarm attempt tracked and withdraws when nothing newer is`() {
        val r = zabc()
        val stale = stage(r)
        val x = track("x")
        edit(r, QueueEvent.InsertAfterCurrent(listOf(x)))
        val begin = refire(r)
        assertSame(x, begin!!.request)
        build(r, begin)
        val gen = r.coordinator.currentGeneration.get()
        r.coordinator.onEvent(QueueEvent.PrewarmUpdated(PrewarmContext.Building(x, gen, idOf(r, x))))
        assertTrue(coordinatorValue(r, "_prewarmContext") is PrewarmContext.Building)

        val (shell, state) = bareSession(1_000L)
        assertFalse("the stale swap is refused", stageLocked(r, stale, shell, 200L) { error("must not run") })
        assertEquals("nothing extended", 1_000L, state.first.get())
        assertEquals("the latch survives the refusal", true, coordinatorValue(r, "_prewarmTriggered"))
        assertTrue("so does the tracked Building(X)", coordinatorValue(r, "_prewarmContext") is PrewarmContext.Building)
        assertLatchHeld(r, "no second BeginPrewarm for X")
        val late = r.coordinator.onEvent(QueueEvent.PrewarmUpdated(r.controller.context.value))
        assertSame("a late Ready(X) is staged, not wedged", x, late.filterIsInstance<QueueCommand.SwapSource>().single().request)

        // CONTROL: the stale entry itself is what is tracked, so the refusal withdraws.
        val c = zabc()
        val cBegin = refire(c)!!
        assertSame(b, cBegin.request)
        build(c, cBegin)
        val cGen = c.coordinator.currentGeneration.get()
        c.coordinator.onEvent(QueueEvent.PrewarmUpdated(PrewarmContext.Building(b, cGen, idOf(c, b))))
        coordinatorField("_immediateCutPending").set(c.coordinator, true)
        val cx = track("cx")
        edit(c, QueueEvent.InsertAfterCurrent(listOf(cx)))
        coordinatorField("_immediateCutPending").set(c.coordinator, false)
        val staleSwap = QueueCommand.SwapSource(
            fromTrack = a, request = b, payload = fakePayload(AtomicBoolean(false)), generation = cGen, toEntryId = idOf(c, b),
        )
        val (cShell, _) = bareSession(1_000L)
        assertFalse(stageLocked(c, staleSwap, cShell, 200L) { error("must not run") })
        assertRefiresFor(c, cx, "the refusal withdrew the stale attempt")
    }

    /** A byte source (24-bit stereo) that is exhausted at once, or yields frames until closed. */
    private class FakeByteSource(val exhausted: Boolean, val closedFlag: AtomicBoolean, val reads: AtomicInteger) :
        com.voxmachinaaudio.player.audio.source.PcmByteSource {
        override val sampleRateHz = 48000
        override val channelCount = 2
        override val bitDepth = 24
        override val bytesPerSample = 3
        override val isExhausted get() = exhausted
        override fun readBytes(target: ByteArray, requestedFrames: Int): Int {
            if (exhausted) return 0
            reads.addAndGet(requestedFrames); target.fill(1); return requestedFrames
        }
        override fun close() { closedFlag.set(true) }
    }

    /** A DSD reader that is exhausted at once, or yields bytes until closed. */
    private class FakeDsdReader(val exhausted: Boolean, val closedFlag: AtomicBoolean, val reads: AtomicInteger) :
        com.voxmachinaaudio.player.audio.dsd.DsdByteReader {
        override val channelCount = 2
        override val dsdRateHz = 2_822_400L
        override val dsdRate: com.voxmachinaaudio.player.audio.dsd.DsdRate? = null
        override val isExhausted get() = exhausted
        override val isSeekable = false
        override fun readBytes(output: ByteArray, bytesPerChannel: Int): Int {
            if (exhausted) return 0
            reads.addAndGet(bytesPerChannel); output.fill(1); return bytesPerChannel
        }
        override fun seekTo(dsdByteOffsetPerChannel: Long) = 0L
        override fun close() { closedFlag.set(true) }
    }

    /**
     * TA1 (what tested): A real `SwappableByteSource` (A exhausted, B pending). (1) A commit callback held on a pacing
     *   thread (a latch) makes `isCommitInFlight` TRUE and `withCommitExcluded` hand its block `true`; after the release
     *   and the pacing thread's end the flag is FALSE. (2) On a fresh one, `withCommitExcluded` hands `false`, and a
     *   `cancelPendingSwap()` inside the block leaves no pending slot: B is closed, `isExhausted` is true, and reads
     *   return 0 frames and never reach B. Branch reached: the byte swappable's flag set at the fresh decision, its
     *   `finally` clear, and the in-lock discard.
     *
     * TA2 (user-observable): What this witnesses: on this source kind too, a swap an edit discarded never sounds, and a
     *   commit that is under way is visible to the edit. NOT witnessed: the bridge's wiring of this kind (the bridge
     *   tests above run the float kind; the common helpers are kind-blind and pinned by the staging-site pin).
     *
     * TA3 (semantics): Preserves the "Lock the swap" exclusion contract on `SwappableByteSource` (Logis P1-2): the flag is
     *   set inside `pendingLock` on the fresh decision and cleared in a `finally` after the callback returns.
     */
    @Test
    fun `the byte swappable sets the commit flag, clears it, and discards in the exclusion`() {
        val a = FakeByteSource(true, AtomicBoolean(false), AtomicInteger(0))
        val swappable = com.voxmachinaaudio.player.audio.source.SwappableByteSource(a)
        val inside = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        swappable.prepareSwap(FakeByteSource(false, AtomicBoolean(false), AtomicInteger(0)), 200L, 0L, { 0L },
            onSwapCommitted = { inside.countDown(); release.await(10, java.util.concurrent.TimeUnit.SECONDS) })
        val pacing = Thread { swappable.readBytes(ByteArray(64), 8) }.also { it.start() }
        assertTrue(inside.await(5, java.util.concurrent.TimeUnit.SECONDS))
        assertTrue("the flag is up while the callback is held", swappable.isCommitInFlight)
        assertTrue("the exclusion sees it", swappable.withCommitExcluded { it })
        release.countDown()
        pacing.join(5_000)
        assertFalse("and down once the callback returned", swappable.isCommitInFlight)

        val closedB = AtomicBoolean(false)
        val reads = AtomicInteger(0)
        val s = com.voxmachinaaudio.player.audio.source.SwappableByteSource(FakeByteSource(true, AtomicBoolean(false), AtomicInteger(0)))
        s.prepareSwap(FakeByteSource(false, closedB, reads), 200L, 0L, { 0L })
        s.withCommitExcluded { inFlight -> assertFalse(inFlight); s.cancelPendingSwap() }
        assertFalse(s.hasPendingSwap)
        assertTrue(closedB.get())
        assertTrue(s.isExhausted)
        repeat(3) { assertEquals(0, s.readBytes(ByteArray(64), 8)) }
        assertEquals("B was never read", 0, reads.get())
    }

    /**
     * TA1 (what tested): The same two legs on a real `SwappableDsdByteSource` (A exhausted, B pending): the flag is true
     *   while a held callback runs and the exclusion sees it, false after; an in-block `cancelPendingSwap()` leaves
     *   nothing pending, closes B, and reads return 0 bytes without reaching B.
     *
     * TA2 (user-observable): As the byte kind: a discarded DSD swap never sounds. NOT witnessed: the DoP or native
     *   assembler above the source, and the bridge's DSD arms.
     *
     * TA3 (semantics): Preserves the "Lock the swap" exclusion contract on `SwappableDsdByteSource` (Logis P1-2).
     */
    @Test
    fun `the dsd swappable sets the commit flag, clears it, and discards in the exclusion`() {
        val swappable = com.voxmachinaaudio.player.audio.dsd.SwappableDsdByteSource(FakeDsdReader(true, AtomicBoolean(false), AtomicInteger(0)))
        val inside = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        swappable.prepareSwap(FakeDsdReader(false, AtomicBoolean(false), AtomicInteger(0)), 200L, 0L, { 0L },
            onSwapCommitted = { inside.countDown(); release.await(10, java.util.concurrent.TimeUnit.SECONDS) })
        val pacing = Thread { swappable.readBytes(ByteArray(64), 8) }.also { it.start() }
        assertTrue(inside.await(5, java.util.concurrent.TimeUnit.SECONDS))
        assertTrue(swappable.isCommitInFlight)
        assertTrue(swappable.withCommitExcluded { it })
        release.countDown()
        pacing.join(5_000)
        assertFalse(swappable.isCommitInFlight)

        val closedB = AtomicBoolean(false)
        val reads = AtomicInteger(0)
        val s = com.voxmachinaaudio.player.audio.dsd.SwappableDsdByteSource(FakeDsdReader(true, AtomicBoolean(false), AtomicInteger(0)))
        s.prepareSwap(FakeDsdReader(false, closedB, reads), 200L, 0L, { 0L })
        s.withCommitExcluded { inFlight -> assertFalse(inFlight); s.cancelPendingSwap() }
        assertFalse(s.hasPendingSwap)
        assertTrue(closedB.get())
        assertTrue(s.isExhausted)
        repeat(3) { assertEquals(0, s.readBytes(ByteArray(64), 8)) }
        assertEquals(0, reads.get())
    }

    /**
     * TA1 (what tested): Source pins on `executeQueueSwapSource`, `buildDrainSwapCommit` (its commit callback) and the six member functions its routing arms call
     *   (`stageFloatSwap` ... `stageModulatedSwap`; "the method" below means all eight), comments stripped: exactly seven `stageLocked {` call sites
     *   (the float, byte, DoP, native, DSD-to-PCM and modulated arms, each staging a `prepareSwap(`, and the DSD join arm,
     *   which stages a continuation), and every `prepareSwap(` in the method sits
     *   directly inside one of them (the count of `stageLocked { x.prepareSwap(` equals the count of `prepareSwap(`), so no
     *   arm stages outside the one hold.
     *
     * TA2 (user-observable): What this witnesses: nothing audible; it keeps every payload kind's staging under the same
     *   target check, so no kind can line up a displaced song.
     *
     * TA3 (semantics): Preserves the "Lock the swap" staging re-verify on all six arms (Logis P1-2c). LIMITS (declared): a
     *   text pin; the behavioural leg is the staging test on the shared hold.
     */
    @Test
    fun `source pins - six arms stage through the one hold and none prepares outside it`() {
        val body = swapSourceWithArmBodies(bridgeSource())
        val sites = Regex("""stageLocked \{""").findAll(body).count()
        // The three DSD-family arms (DSD stream, Native, Modulated) open the lambda with the slot claim, then prepareSwap.
        val inLambda = Regex("""stageLocked \{\s*(?:supersededDsd = pendingStagedDsdPipeline\.getAndSet\(newDsdPipeline\)\s*)?\w+\.prepareSwap\(""")
            .findAll(body).count()
        val prepares = Regex("""\bprepareSwap\(""").findAll(body).count()
        assertEquals("seven stageLocked call sites (G2-B adds the DSD-to-PCM join arm, which stages the continuation through the same hold)", 7, sites)
        assertEquals("every prepareSwap( is inside one", prepares, inLambda)
        assertEquals("the join arm stages a continuation, not prepareSwap: six prepareSwap calls", 6, prepares)
    }

    /**
     * TA1 (what tested): Source pins on `executeQueueSwapSource` (with `buildDrainSwapCommit`, which holds its commit callback, and the six member functions its routing arms call;
     *   "the method" below means all eight) and `releaseUnstagedDsd`, comments stripped. (1) In each of
     *   the three DSD-family arms the claim `pendingStagedDsdPipeline.getAndSet(newDsdPipeline)` appears exactly three times
     *   in the method, each directly after a `stageLocked {` and before the next `prepareSwap(`; (2) no call site claims the slot
     *   as `getAndSet(newDsdPipeline)?.stopAndJoin()` (the old, pre-hold claim that stopped a newer pipeline); (3) each claim's
     *   superseded pipeline is stopped after the hold (three `supersededDsd?.stopAndJoin()`); (4) `releaseUnstagedDsd` stops
     *   the pipeline and releases the payload without `compareAndSet`.
     *
     * TA2 (user-observable): What this witnesses: nothing audible; it keeps the claim order that the behavioural test
     *   `a stale dsd arm leaves the newer staged pipeline alone...` witnesses on the modulated arm, on the other two arms.
     *
     * TA3 (semantics): Rite of the Sounding Track G2 coda, Errant finding (1), the staging re-verify hold: a stale arm
     *   refused at staging must not stop the correct pipeline already staged. LIMITS (declared): text pins; only the modulated
     *   arm is run (in `ModulatedDrainSwapArmTest`).
     */
    @Test
    fun `source pins - the dsd arms claim the staged slot inside the hold and a refused arm stops only its own pipeline`() {
        val src = bridgeSource()
        val body = swapSourceWithArmBodies(src)
        val claim = "pendingStagedDsdPipeline.getAndSet(newDsdPipeline)"
        assertEquals("three DSD-family claims", 3, Regex(Regex.escape(claim)).findAll(body).count())
        val claimedInside = Regex("""stageLocked \{\s*supersededDsd = ${Regex.escape(claim)}\s*\w+\.prepareSwap\(""").findAll(body).count()
        assertEquals("each claim opens a stageLocked lambda, before its prepareSwap", 3, claimedInside)
        assertFalse("no pre-hold claim that stops the displaced pipeline", body.contains("$claim?.stopAndJoin()"))
        assertEquals("the superseded pipeline is stopped after the hold, thrice", 3, Regex("""supersededDsd\?\.stopAndJoin\(\)""").findAll(body).count())

        val release = memberBody(src, "private fun releaseUnstagedDsd(")
        assertFalse("the refused arm does not CAS the slot", release.contains("compareAndSet"))
        assertFalse("nor touch the slot at all", release.contains("pendingStagedDsdPipeline"))
        assertTrue("it stops its own pipeline", release.contains("pipeline.stopAndJoin()"))
        assertTrue("and releases the payload", release.contains("command.payload.release()"))
    }
}
