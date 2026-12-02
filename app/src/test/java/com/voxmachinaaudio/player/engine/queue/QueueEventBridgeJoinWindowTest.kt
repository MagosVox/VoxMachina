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
import com.voxmachinaaudio.player.audio.diagnostics.QueueSnapshot
import com.voxmachinaaudio.player.audio.dsd.DsdContinuationTicket
import com.voxmachinaaudio.player.audio.dsd.DsdJoinKey
import com.voxmachinaaudio.player.audio.dsd.ExtendableDsdReader
import com.voxmachinaaudio.player.audio.source.SwappablePcmSource
import com.voxmachinaaudio.player.engine.coordinator.CoordinatorEvent
import com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackRequest
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import sun.misc.Unsafe
import java.util.concurrent.ConcurrentLinkedDeque
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.CoroutineContext

/**
 * Rite of the Unfolded Descent, G2-B ("Restart A cold", the Regent's ruling; contract 11.10 items 5 and 11): a queue edit that changes the true next track BETWEEN the producer's crossing of a same-format join and
 * the consumer's commit cannot withdraw the next track (its bytes already run through the live track's one decimator), so the current track restarts cold. An edit that does not change the true next lets the commit
 * land as planned; an edit BEFORE the crossing withdraws the staged ticket as ever (the old route); an edit after the commit is an ordinary edit.
 *
 * RIG: the sibling [QueueEventBridgeWithdrawnPrewarmTest] idiom - the REAL bridge `dispatchQueueEvent` over an Unsafe-allocated shell (field initialisers skipped, so every field the dispatch reads is set by hand), a REAL [QueueManager], [PlaybackQueueCoordinator], [EngineDiagnosticsPublisher]. DECLARED fakes (TA3): the shell; the null session; the restart seam `requestRestartCurrentCold` (a recording lambda: the
 * engine's cold restart needs the native session and is pinned by `JoinRoutingSourceGrepTest`); the staged continuation is a REAL [DsdContinuationTicket] moved by hand to PRIMED or CROSSED and
 * a REAL [SwappablePcmSource] holding it (the crossing needs a live producer, which `DsdJoinPipelineTest` runs).
 * Each test carries TA1 (the mechanical assertion), TA2 (what a listener loses), TA3 (the invariant it binds), per Doctrine/test_attestation_charter.md.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class QueueEventBridgeJoinWindowTest {

    private val unsafe = Unsafe::class.java.getDeclaredField("theUnsafe").let { it.isAccessible = true; it.get(null) as Unsafe }

    private fun track(name: String) = OneFilePlaybackRequest(uriString = "content://test/$name", displayName = name)
    private val z = track("z"); private val a = track("a"); private val b = track("b"); private val c = track("c"); private val x = track("x")

    private class Rig(
        val bridge: QueueEventBridge,
        val manager: QueueManager,
        val coordinator: PlaybackQueueCoordinator,
        val swappable: SwappablePcmSource,
        val restarts: MutableList<String>,
        val reader: ExtendableDsdReader,
        val ticket: DsdContinuationTicket,
        val stops: AtomicInteger,
        val coldStarts: MutableList<String>,
        /** The published queue snapshot as it stood at the instant each cold restart was requested (null = nothing had been published yet). */
        val publishedAtRestart: MutableList<QueueSnapshot?>,
        val publisher: EngineDiagnosticsPublisher,
    )

    private fun bridgeField(name: String) = QueueEventBridge::class.java.getDeclaredField(name).also { it.isAccessible = true }

    /** Queue [Z, A, B, C], pointer on A (true next B), the swappable holding a ticket moved to [stage] ("staged", "primed", "crossed", "committed"). */
    private fun rig(stage: String): Rig {
        val manager = QueueManager(listOf(z, a, b, c)).also { it.jumpTo(1) }
        val coordinator = PlaybackQueueCoordinator(manager)
        PlaybackQueueCoordinator::class.java.getDeclaredField("_sessionActive").also { it.isAccessible = true }.set(coordinator, true)
        val live = object : PcmFloatSource {
            override val sampleRateHz = 1_000
            override val channelCount = 2
            override val sourceBitDepth = 32
            override val isExhausted = false
            override fun readInterleaved(target: FloatArray, requestedFrames: Int) = 0
            override fun close() = Unit
        }
        val swappable = SwappablePcmSource(live)
        val reader = ExtendableDsdReader(2, 100)
        val ticket = DsdContinuationTicket(requireNotNull(com.voxmachinaaudio.player.audio.dsd.primedDsdReader(reader)), DsdJoinKey(5_644_800L, 2)) { true }
        // "committed": the window has closed - the swappable holds no ticket (the commit clears it), so none is staged. Otherwise staged FIRST (the bridge's order), then primed / crossed by hand.
        if (stage != "committed") check(swappable.stageContinuation(ticket, 100L, 0L, { 0L }, onSwapCommitted = { }, onDead = null))
        if (stage == "crossed") check(ticket.cross() != null)
        val restarts = mutableListOf<String>()
        val publisher = EngineDiagnosticsPublisher()
        val publishedAtRestart = mutableListOf<QueueSnapshot?>()
        val bridge = unsafe.allocateInstance(QueueEventBridge::class.java) as QueueEventBridge
        fun field(name: String, value: Any) = bridgeField(name).set(bridge, value)
        field("passagePublishLock", Any())
        field("pendingTransitionCount", AtomicInteger(0))
        field("pendingTransitions", ConcurrentLinkedDeque<QueueEventBridge.PendingTransition>())
        field("cancellationEpoch", AtomicInteger(0))
        field("getActiveSession", { null })
        field("getActiveSwappableSource", { swappable })
        field("getActiveSwappableByteSource", { null })
        field("getActiveSwappableDsdByteSource", { null })
        field("stagedDrainExtension", AtomicReference<Pair<Long, Long>?>(null))
        field("queueManager", manager)
        field("queueCoordinator", coordinator)
        field("queueLock", Any())
        field("diagnosticsPublisher", publisher)
        field("queueMode", true)
        field("pendingStagedDsdPipeline", AtomicReference<Any?>(null))
        field("prewarmController", PrewarmController(
            pipelineBuilder = { _, _ -> error("no prewarm is built in this rig") },
            currentGeneration = coordinator.currentGeneration,
        ))
        field("requestRestartCurrentCold", { reason: String -> restarts.add(reason); publishedAtRestart.add(publisher.diagnostics.value.queue); Unit })
        // The cold-start door of a current-track removal (StopSession then StartTrack): the stop is counted and the start job is launched on a scope that drops its work.
        val stops = AtomicInteger(0)
        val coldStarts = mutableListOf<String>()
        field("scope", CoroutineScope(SupervisorJob() + object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) { coldStarts.add("start job dropped") }
        } + CoroutineExceptionHandler { _, _ -> }))
        field("getActiveSessionSpec", { null as com.voxmachinaaudio.player.audio.StreamSpec? })
        field("dispatchCoordinatorEvent", { e: CoordinatorEvent -> if (e == CoordinatorEvent.StopRequested) stops.incrementAndGet(); Unit })
        field("setPendingStartSeekFrame", { _: Long? -> })
        field("setPendingStartSeekPositionMs", { _: Long? -> })
        return Rig(bridge, manager, coordinator, swappable, restarts, reader, ticket, stops, coldStarts, publishedAtRestart, publisher)
    }

    private fun idOf(r: Rig, t: OneFilePlaybackRequest): Long = r.manager.displayOrderSnapshot().first.single { it.request === t }.entryId

    // TA1: ticket CROSSED (the window), queue [Z, A, B, C] on A (true next B). Through the REAL dispatchQueueEvent: (1) InsertAfterCurrent([X]) makes X the true next -> exactly ONE cold restart is requested, with the reason
    //      naming the join window; the edit WAS applied (the true next is X), the generation and the epoch are unchanged, the pointer stays on A, and the crossed ticket is untouched (still CROSSED, hasPendingSwap true, its reader
    //      not closed: the bytes are running). (2) On a fresh rig, RemoveTrackByEntryId(B) makes C the true next -> one restart. (3) On a fresh rig, SetRepeatMode(ONE) makes A the true next -> one restart.
    // TA2: removing the next song, putting another in front of it, or turning repeat-one on, in the last fraction of a second before a gapless hand-over that has already begun, plays the current song again from just before where
    //      it stands and then does what the new queue says; the removed song is never heard, and the player never pretends it can take back a hand-over already in the filter.
    // TA3: the Regent's ruling "Restart A cold" ("a removal or replacement of B between the producer crossing and the consumer commit becomes a cold restart of A ... via RestartCurrentAtPositionMs"); contract 11.10 items 5
    //      and 11; I-ST-7 (no edit bumps the generation or the epoch).
    @Test
    fun `an edit that changes the next track inside the join window restarts the current track cold`() {
        val cases = listOf<Pair<String, (Rig) -> QueueEvent>>(
            Pair("insert after current", { _: Rig -> QueueEvent.InsertAfterCurrent(listOf(track("x"))) }),
            Pair("remove the next", { r: Rig -> QueueEvent.RemoveTrackByEntryId(idOf(r, b)) }),
            Pair("repeat one", { _: Rig -> QueueEvent.SetRepeatMode(RepeatMode.ONE) }),
        )
        for ((label, build) in cases) {
            val r = rig("crossed")
            assertTrue(r.swappable.isJoinCrossed)
            val gen = r.coordinator.currentGeneration.get()
            val epoch = r.bridge.cancellationEpoch.get()
            val nextBefore = r.manager.trueNextEntryId()
            r.bridge.dispatchQueueEvent(build(r))
            assertTrue("$label: the edit was applied (the true next changed)", r.manager.trueNextEntryId() != nextBefore)
            assertEquals("$label: exactly one cold restart", 1, r.restarts.size)
            assertTrue("$label: the reason names the join window: ${r.restarts}", r.restarts[0].contains("join window"))
            assertEquals("$label: no generation bump", gen, r.coordinator.currentGeneration.get())
            assertEquals("$label: no epoch bump", epoch, r.bridge.cancellationEpoch.get())
            assertTrue("$label: the pointer stays on A", r.manager.currentTrack() === a)
            assertEquals("$label: the crossed ticket is untouched", DsdContinuationTicket.State.CROSSED, r.ticket.state)
            assertTrue(r.swappable.hasPendingSwap)
            assertEquals("$label: the bytes running through the decimator are not closed under it", 0, r.reader.closeCount)
        }
    }

    // TA1: inside the same window, edits that do NOT change the true next track request NO restart and leave the ticket CROSSED: AppendTracks([Q]) (the true next stays B), SetRepeatMode(ALL) mid-queue (stays B) and an empty
    //      InsertAfterCurrent; the applied edit's own effects stand (the queue grew by the appended track).
    // TA2: adding a song to the end of the queue, or turning repeat-all on, during the last instant of a gapless hand-over changes nothing the listener hears: the hand-over completes.
    // TA3: contract 11.10 item 11 (only a change of the true next restarts); I-ST-6 (an edit that does not change the true next changes nothing in the session).
    @Test
    fun `an edit that leaves the next track alone inside the join window lets the commit land`() {
        for ((label, event) in listOf<Pair<String, QueueEvent>>(
            "append" to QueueEvent.AppendTracks(listOf(track("q"))),
            "repeat all" to QueueEvent.SetRepeatMode(RepeatMode.ALL),
            "empty insert" to QueueEvent.InsertAfterCurrent(emptyList()),
        )) {
            val r = rig("crossed")
            val nextBefore = r.manager.trueNextEntryId()
            r.bridge.dispatchQueueEvent(event)
            assertEquals("$label: the true next is unchanged", nextBefore, r.manager.trueNextEntryId())
            assertTrue("$label: no restart", r.restarts.isEmpty())
            assertEquals("$label: the ticket stays crossed", DsdContinuationTicket.State.CROSSED, r.ticket.state)
        }
    }

    // TA1: outside the window the old route is intact. (1) Ticket PRIMED (staged and pre-read, NOT crossed): InsertAfterCurrent([X]) requests NO restart, and the staged ticket is CANCELLED and its reader closed once (the
    //      ordinary withdrawal: cancelPendingSwap cancels an uncrossed continuation). (2) The window closed (the commit cleared the ticket: none is held): the same edit requests NO restart and cancels nothing.
    // TA2: changing the next song while the hand-over is still only prepared withdraws it quietly, with no jump in the music; once the hand-over is complete the edit is an ordinary one.
    // TA3: contract 11.10 item 5 ("Every edit in the window takes the 'Restart A cold' route" - and only in the window) and item 11; Rite of the Sounding Track G2 (withdrawal of a staged swap before the commit).
    @Test
    fun `before the crossing the staged ticket is withdrawn and after the commit the edit is ordinary`() {
        val pre = rig("primed")
        assertFalse(pre.swappable.isJoinCrossed)
        pre.bridge.dispatchQueueEvent(QueueEvent.InsertAfterCurrent(listOf(track("x"))))
        assertTrue("before the crossing there is no restart", pre.restarts.isEmpty())
        assertEquals("the old route cancelled the uncrossed ticket", DsdContinuationTicket.State.DEAD, pre.ticket.state)
        assertEquals(1, pre.reader.closeCount)
        assertFalse(pre.swappable.hasPendingSwap)

        val post = rig("committed")
        assertFalse(post.swappable.hasPendingSwap)
        post.bridge.dispatchQueueEvent(QueueEvent.InsertAfterCurrent(listOf(track("y"))))
        assertTrue("after the commit there is no restart", post.restarts.isEmpty())
        assertTrue("and a cancel is accepted again (nothing is staged)", post.swappable.cancelContinuation())
    }

    // TA1: ticket CROSSED (the window), queue [Z, A, B, C], pointer on A (true next B), the current track A REMOVED through the real dispatchQueueEvent on all four doors: RemoveTrack(raw index of A) and
    //      RemoveTrackByEntryId(A), each with continuous = false and continuous = true. In every door NO cold restart is requested (the removal of the current track replaces the track by its own route: the
    //      generation moved, a new track is started or cut to; restarting "the current track" at A's position would restart the wrong track, B, from A's offset), the edit WAS applied (A left the queue), the generation
    //      advanced by exactly one, and (non-continuous doors) exactly one StopSession reached the coordinator. POSITIVE CONTROL in the same rig family: removing the NEXT track B (the true next moves, the current
    //      entry does not) still requests exactly one restart, so the recording seam does see a restart when one is made. The rule under test is "restart only when the current entry is unchanged across the edit".
    // TA2: removing the song that is playing, in the last instant before a gapless hand-over, plays what the new queue says, from its beginning; the listener never hears the next song start part-way through at the old
    //      song's position.
    // TA3: the G2-B Veritas Logis P1 ("removing the current track restarts the wrong track") and the cure contract item 3 ("restarts A cold only when the current entry is unchanged across the edit"; pinned for RemoveTrack
    //      and RemoveTrackByEntryId, continuous and not); I-ST-7 for the generation (a current-track removal bumps it by exactly one, as it always did).
    @Test
    fun `removing the current track inside the join window requests no restart on any door`() {
        val control = rig("crossed")
        control.bridge.dispatchQueueEvent(QueueEvent.RemoveTrackByEntryId(idOf(control, b)))
        assertEquals("positive control: removing the NEXT track in the window does request the restart", 1, control.restarts.size)

        for (byId in listOf(false, true)) for (continuous in listOf(false, true)) {
            val label = "${if (byId) "by entry id" else "by raw index"}, continuous=$continuous"
            val r = rig("crossed")
            assertTrue(r.swappable.isJoinCrossed)
            val gen = r.coordinator.currentGeneration.get()
            val event = if (byId) QueueEvent.RemoveTrackByEntryId(idOf(r, a), continuous)
                else QueueEvent.RemoveTrack(r.manager.indexOfTrack(a), continuous)
            r.bridge.dispatchQueueEvent(event)
            assertTrue("$label: the edit was applied (A left the queue)", r.manager.indexOfTrack(a) < 0)
            assertTrue("$label: no restart of a track the removal replaced: ${r.restarts}", r.restarts.isEmpty())
            assertEquals("$label: a current-track removal bumps the generation exactly once", gen + 1, r.coordinator.currentGeneration.get())
            if (!continuous) assertEquals("$label: the session was stopped once for the replacement", 1, r.stops.get())
        }
    }

    // TA1: ticket CROSSED (the window), queue [Z, A, B, C] on A (true next B). Through the REAL dispatchQueueEvent, InsertAfterCurrent([x]) (an edit that changes the true next, whose own command list carries the
    //      PublishSnapshot command): the recording restart seam samples the diagnostics publisher's queue snapshot AT THE INSTANT it is called. That sample is non-null and already names x as the next track - the edit's
    //      own PublishSnapshot command had executed before the restart was requested - and the restart count is exactly one. Control: before the dispatch nothing had been published (the publisher's queue is null).
    // TA2: a listener who changes the next song in the last instant before a gapless hand-over sees the new queue on the screen and then hears the current song restart; the screen is never left naming the old
    //      queue while the music jumps, and the restart is never fired ahead of the edit that asked for it.
    // TA3: pins the ORDER only: the edit's commands run before the cold restart is requested (single-threaded dispatch; the Regent's ruling "Restart A cold", "... after the edit's own commands have run");
    //      contract 11.10 items 5 and 11. It does not exercise the cross-thread cure, which is secured by construction (the decision is a value returned to the dispatching thread) and is not raced here.
    @Test
    fun `the cold restart is requested after the edit's own commands have run`() {
        val r = rig("crossed")
        assertEquals("control: nothing is published before the edit", null, r.publisher.diagnostics.value.queue)
        r.bridge.dispatchQueueEvent(QueueEvent.InsertAfterCurrent(listOf(x)))
        assertEquals("exactly one cold restart", 1, r.restarts.size)
        val seen = r.publishedAtRestart.single()
        assertTrue("the edit's PublishSnapshot had run before the restart was requested", seen != null)
        assertTrue("and it names the inserted track as the next: ${seen?.nextTrack}", seen?.nextTrack === x)
    }

    // TA1: ticket CROSSED, queue [Z, A, B, C] on A. Through the REAL dispatchQueueEvent: (1) a PacingUpdate dispatched alone (no edit) requests no restart; (2) InsertAfterCurrent([x]) requests exactly one;
    //      (3) a PacingUpdate dispatched afterwards takes nothing (still one: the decision was spent with its edit and is not parked anywhere an unrelated dispatch could read it); (4) a second window edit
    //      (RemoveTrackByEntryId(x), the true next moves back to B) requests exactly one more: two edits, two restarts, one per edit. There is no field carrying the decision (the bridge shell is built
    //      without one), so a dispatch of another event has nothing to consume.
    // TA2: a restart belongs to the edit that asked for it: the player's ordinary housekeeping (pacing ticks) never restarts a song, never swallows an edit's restart, and two edits make two restarts.
    // TA3: pins one restart per window edit and none from an unrelated event (single-threaded dispatch); contract 11.10 items 5 and 11. It does not exercise the cross-thread cure: that is secured by
    //      construction (the decision is a value returned to the dispatching thread, no shared state) and is not raced here.
    @Test
    fun `an unrelated event never takes an edits restart and each window edit makes exactly one`() {
        val r = rig("crossed")
        val pacing = QueueEvent.PacingUpdate(framesEmitted = 0L, targetFrames = 1_000_000L, outputSampleRateHz = 44_100)
        r.bridge.dispatchQueueEvent(pacing)
        assertTrue("an unrelated event alone never restarts: ${r.restarts}", r.restarts.isEmpty())
        r.bridge.dispatchQueueEvent(QueueEvent.InsertAfterCurrent(listOf(x)))
        assertEquals("the edit made its one restart", 1, r.restarts.size)
        r.bridge.dispatchQueueEvent(pacing)
        assertEquals("a later unrelated event takes nothing and adds nothing", 1, r.restarts.size)
        r.bridge.dispatchQueueEvent(QueueEvent.RemoveTrackByEntryId(idOf(r, x)))
        assertEquals("the second window edit made exactly one more", 2, r.restarts.size)
        r.bridge.dispatchQueueEvent(pacing)
        assertEquals("and again nothing from an unrelated event", 2, r.restarts.size)
    }
}
