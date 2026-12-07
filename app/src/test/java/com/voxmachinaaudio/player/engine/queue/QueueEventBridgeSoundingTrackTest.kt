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

import com.voxmachinaaudio.player.audio.diagnostics.EngineDiagnosticsPublisher
import com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackRequest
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
import java.io.File
import java.util.concurrent.ConcurrentLinkedDeque
import java.util.concurrent.atomic.AtomicInteger

/**
 * Rite of the Sounding Track, G1 (`memory/completed/campaign_rite_of_the_sounding_track.md` §6 G1, invariants I-ST-1..4
 * and I-ST-8): between a drain-swap commit and its audible boundary the pointer names B while A still sounds; every
 * command in that window resolves against A, on a PLAIN gapless commit as on a Passage.
 *
 * RIG: the sibling [QueueEventBridgePassagePointerReturnTest] idiom. REAL bridge methods (`cancelSpeculation`,
 * `audibleTrack`, `audibleQueueIndex`, `dispatchQueueEvent`, `handleBoundaryEvent`) over an Unsafe-allocated shell, a
 * REAL [QueueManager], a REAL [PlaybackQueueCoordinator] and a REAL [EngineDiagnosticsPublisher]. DECLARED fakes (TA3):
 * the allocated shell; the null session seam (`getActiveSession` returns null); the coordinator's `_sessionActive`
 * raised by reflection (a commit window exists only inside a live session, and the coordinator's T14 branch keys on it);
 * and the COMMIT, which is replayed by hand ([commit]): the production commit is a closure inside the native session's
 * swap callback and cannot run on the JVM. The replay calls the EXTRACTED production predicate ([audibleFromAtCommit])
 * to decide what the commit records, so restoring a Passage-only predicate makes every plain-commit test here fail;
 * where the production closure calls the predicate, in one lock hold with the pointer advance, is pinned as text by the
 * source test in this file. The boundary's posted cut runs on a RECORDING dispatcher ([Recorder]): the launched block is
 * captured, run for real where its body stays on the JVM (the dropped-cut branch), and otherwise replayed (its two lines
 * are pinned as text), since the T14 command it dispatches needs the native session.
 *
 * WHICH BRANCH EACH TEST REACHES is stated in its TA1. "Plain commit" means a commit with no Passage host holding: the
 * predicate takes no Passage input, so a plain and a Passage commit record alike.
 * Attestation standard: `Doctrine/test_attestation_charter.md`.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class QueueEventBridgeSoundingTrackTest {

    private val unsafe = Unsafe::class.java.getDeclaredField("theUnsafe").let { it.isAccessible = true; it.get(null) as Unsafe }

    private fun track(name: String) = OneFilePlaybackRequest(uriString = "content://test/$name", displayName = name)

    private class Rig(
        val bridge: QueueEventBridge,
        val manager: QueueManager,
        val coordinator: PlaybackQueueCoordinator,
        val publisher: EngineDiagnosticsPublisher,
    )

    /**
     * A bridge over [tracks] with the pointer on raw index [at], the coordinator's session marked live. Seams: the real
     * manager, coordinator and publisher; no session.
     */
    private fun rig(tracks: List<OneFilePlaybackRequest>, at: Int): Rig {
        val manager = QueueManager(tracks).also { it.jumpTo(at) }
        check(manager.snapshot().currentIndex == at)
        val coordinator = PlaybackQueueCoordinator(manager)
        PlaybackQueueCoordinator::class.java.getDeclaredField("_sessionActive").also { it.isAccessible = true }.set(coordinator, true)
        val publisher = EngineDiagnosticsPublisher()
        val bridge = unsafe.allocateInstance(QueueEventBridge::class.java) as QueueEventBridge
        fun field(name: String, value: Any) = QueueEventBridge::class.java.getDeclaredField(name).let {
            it.isAccessible = true; it.set(bridge, value)
        }
        field("passagePublishLock", Any())
        field("pendingTransitionCount", AtomicInteger(0))
        field("pendingTransitions", ConcurrentLinkedDeque<QueueEventBridge.PendingTransition>())
        field("cancellationEpoch", AtomicInteger(0))
        field("getActiveSession", { null })
        // Sounding Track G2: an edit that changes the true next runs the withdrawal executor, which reads these seams.
        field("getActiveSwappableSource", { null })
        field("getActiveSwappableByteSource", { null })
        field("getActiveSwappableDsdByteSource", { null })
        field("stagedDrainExtension", java.util.concurrent.atomic.AtomicReference<Pair<Long, Long>?>(null))
        field("pendingStagedDsdPipeline", java.util.concurrent.atomic.AtomicReference<Any?>(null))
        field("queueManager", manager)
        field("queueCoordinator", coordinator)
        field("queueLock", Any())
        field("diagnosticsPublisher", publisher)
        field("queueMode", true)   // a queue session is playing (the public queue API returns early otherwise)
        return Rig(bridge, manager, coordinator, publisher)
    }

    // Queue [Z, A, B, C], pointer on A: A has a predecessor (Z) and a successor after B (C).
    private val z = track("z"); private val a = track("a"); private val b = track("b"); private val c = track("c")
    private fun zabc(): Rig = rig(listOf(z, a, b, c), at = 1)

    // ---- The commit replay (the production commit closure needs the native session) ----

    private fun bridgeField(name: String) =
        QueueEventBridge::class.java.getDeclaredField(name).also { it.isAccessible = true }

    /** What one commit recorded, as the replayed closure holds it for its placement. */
    private class Committed(
        val from: OneFilePlaybackRequest, val fromEntryId: Long?, val toEntryId: Long?, val audibleFrom: Boolean,
        /** What `commitDrainSwap` returned: the §TR6(b) display commands, its PublishSnapshot carrying the COMMIT-TIME snapshot. */
        val displayCommands: List<QueueCommand>,
    )

    /**
     * What the §TR6(a) commit callback does in its ONE `queueLock` hold (G1-a; `QueueEventBridge` commitCallback): the
     * real `commitDrainSwap(from, to)` advances the pointer; on the success path the count is raised, the unpushed flag
     * takes the EXTRACTED predicate's result (`audibleFromAtCommit(from, fromEntryId)`, the production function itself),
     * and the committed entry's id is read. [from]'s entry id is read just before, as the coordinator's SwapSource
     * dispatch reads it with the pointer on [from]. Nothing is pushed (see [push]).
     */
    private fun commit(r: Rig, from: OneFilePlaybackRequest, to: OneFilePlaybackRequest): Committed =
        synchronized(r.bridge.queueLock) {
            val fromEntryId = r.manager.currentEntryId()
            val audibleFrom = audibleFromAtCommit(from, fromEntryId)
            val cmds = r.coordinator.commitDrainSwap(from, to, r.coordinator.currentGeneration.get())
            assertFalse("the replayed commit is not the void path", cmds.any { it is QueueCommand.StopSession })
            r.bridge.pendingTransitionCount.incrementAndGet()
            bridgeField(UNPUSHED_FROM).set(r.bridge, audibleFrom)
            Committed(from, fromEntryId, r.manager.currentEntryId(), audibleFrom != null, cmds)
        }

    /**
     * The §TR6(b) push `placeBody` makes under queueLock: the transition joins the ledger carrying the commit's record
     * (`audibleFromCommit`, `fromEntryId`, `toEntryId`), and the unpushed flag clears in the same hold.
     */
    private fun push(r: Rig, to: OneFilePlaybackRequest, c: Committed): QueueEventBridge.PendingTransition =
        synchronized(r.bridge.queueLock) {
            QueueEventBridge.PendingTransition(
                generation = r.coordinator.currentGeneration.get(), newTrackOffsetFrames = 0, newDurationFrames = 1,
                trackName = to.displayName, request = to, sourceMetadata = null, fileDurationMs = null, fromTrack = c.from,
                epoch = r.bridge.cancellationEpoch.get(), displayCommands = c.displayCommands,
                audibleFromCommit = c.audibleFrom, fromEntryId = c.fromEntryId, toEntryId = c.toEntryId,
            ).also {
                r.bridge.pendingTransitions.addLast(it)
                bridgeField(UNPUSHED_FROM).set(r.bridge, null)
            }
        }

    /** The bridge's Jump tap as G1-b shapes it (`jumpToQueueIndex`): the cancel's report rides on the JumpTo. */
    private fun jumpEvent(rawIndex: Int, returned: Boolean): QueueEvent = QueueEvent.JumpTo(rawIndex, pointerReturned = returned)

    /** A plain commit A -> B, pushed: the window is open with the pointer on B and A sounding. */
    private fun plainWindow(): Rig = zabc().also { push(it, b, commit(it, a, b)) }

    private fun cut(cmds: List<QueueCommand>): QueueCommand.ImmediateCutSwap =
        cmds.filterIsInstance<QueueCommand.ImmediateCutSwap>().single()

    // ---- 1. Commands in the window on a plain commit ----

    /**
     * TA1 (what tested): Queue [Z, A, B, C], pointer on A, session live. A PLAIN commit A -> B is replayed (the extracted
     *   predicate with passage=false records A) and pushed. `audibleTrack()` reads A while the pointer is on B. The real
     *   `cancelSpeculation()` (the first line of seek, skip, previous and jump) returns true, the pointer is back on A by
     *   reference, `nextTrack()` is B, the ledger is empty and the record clear, and the republished snapshot names A at
     *   index 1. Then, each on a fresh window, the real coordinator receives what each command dispatches after that
     *   cancel: `RestartCurrentAtFrame(44100)` (seekTo's line with a pending count) -> StopSession and StartTrack(A,
     *   seekFrame 44100); `SkipNext` -> ImmediateCutSwap A -> B; `SkipPrevious(10000)` (past the 3 s threshold) ->
     *   ImmediateCutSwap A -> A; `SkipPrevious(0)` -> ImmediateCutSwap A -> Z. Branch reached: the bridge's pointer-return
     *   branch of `cancelSpeculation` (record set, `advanceTo` succeeds) and the coordinator's live-session (T14) branch.
     *
     * TA2 (user-observable): In the last seconds of a track, after the next track was lined up gaplessly but before it is
     *   heard, a seek lands inside the track being heard; Next plays the track that was about to begin instead of skipping
     *   it; Previous late in the track restarts the one being heard, and early in it goes to the one before it. Every one
     *   of these today acts on the track not yet heard: the heard tail is cut off or a track is skipped.
     *
     * TA3 (semantics): Preserves I-ST-1 (the audible track is the outgoing track from the commit to the boundary, on every
     *   drain-swap commit) and I-ST-2 (seek, Next and Previous resolve against it), queue.L1 widened to every drain-swap
     *   commit, and I-ST-4 (a command in the window carries fromTrack = A). Fails if the predicate is Passage-only, the
     *   return is absent, or any command resolves against B.
     */
    @Test
    fun `on a plain commit the cancel returns the pointer to A and seek, next and previous resolve against A`() {
        val r = plainWindow()
        assertSame("the pointer is on B after the commit", b, r.manager.currentTrack())
        assertSame("the audible track is A in the window", a, r.bridge.audibleTrack())
        assertTrue("the cancel reports the return", r.bridge.cancelSpeculation())
        assertSame("pointer back on A", a, r.manager.currentTrack())
        assertSame("next is B again", b, r.manager.nextTrack())
        assertTrue(r.bridge.pendingTransitions.isEmpty())
        assertEquals(0, r.bridge.pendingTransitionCount.get())
        assertSame("with the record clear the audible track is the pointer's", a, r.bridge.audibleTrack())
        val snap = r.publisher.diagnostics.value.queue
        assertNotNull("the snapshot was republished", snap)
        assertSame(a, snap!!.currentTrack)
        assertEquals(1, snap.currentIndex)

        val seek = plainWindow().also { it.bridge.cancelSpeculation() }
            .coordinator.onEvent(QueueEvent.RestartCurrentAtFrame(44_100L))
        assertTrue(seek.any { it is QueueCommand.StopSession })
        val start = seek.filterIsInstance<QueueCommand.StartTrack>().single()
        assertSame("the seek restarts A", a, start.request)
        assertEquals("at the chosen frame", 44_100L, start.seekFrame)

        val next = cut(plainWindow().also { it.bridge.cancelSpeculation() }.coordinator.onEvent(QueueEvent.SkipNext))
        assertSame("next is cut from A", a, next.fromTrack)
        assertSame("next plays B, not C", b, next.toTrack)

        val late = cut(plainWindow().also { it.bridge.cancelSpeculation() }.coordinator.onEvent(QueueEvent.SkipPrevious(10_000L)))
        assertSame("previous past the threshold restarts A", a, late.toTrack)
        assertSame(a, late.fromTrack)

        val early = cut(plainWindow().also { it.bridge.cancelSpeculation() }.coordinator.onEvent(QueueEvent.SkipPrevious(0L)))
        assertSame("previous inside the threshold goes to the track before A", z, early.toTrack)
        assertSame(a, early.fromTrack)
    }

    /**
     * TA1 (what tested): The commit-to-push stretch of a plain commit (pointer on B, count 1, record set, ledger EMPTY):
     *   `audibleTrack()` reads A, and the real `cancelSpeculation()` returns true with the pointer on A, the count 0, the
     *   record clear and the snapshot naming A at index 1. Branch reached: the unpushed carrier of the record (no
     *   transition on the ledger yet).
     *
     * TA2 (user-observable): A seek or skip that lands in the instant after the next track was lined up, before the
     *   engine has registered the change, still acts on the track being heard.
     *
     * TA3 (semantics): Preserves G1-a (the record is set in the same queueLock hold as the pointer advance, so no moment
     *   shows B with no record; Logis P1-3) and I-ST-1 from the commit's first queueLock hold.
     */
    @Test
    fun `before the push a plain commit already resolves against A`() {
        val r = zabc()
        commit(r, a, b)
        assertTrue(r.bridge.pendingTransitions.isEmpty())
        assertEquals(1, r.bridge.pendingTransitionCount.get())
        assertSame(a, r.bridge.audibleTrack())
        assertTrue(r.bridge.cancelSpeculation())
        assertSame(a, r.manager.currentTrack())
        assertEquals(0, r.bridge.pendingTransitionCount.get())
        assertSame("next is B again", b, r.manager.nextTrack())
        assertSame(a, r.bridge.audibleTrack())
        assertEquals(1, r.publisher.diagnostics.value.queue!!.currentIndex)
    }

    /**
     * TA1 (what tested): Jump in the window of a plain commit, replaying the bridge's tap: the real `cancelSpeculation()`
     *   (returns true; pointer on A), then the coordinator receives the JumpTo carrying that report. (1) Jump to B (raw 2):
     *   ImmediateCutSwap A -> B and the pointer on B. (2) Jump to A (raw 1, the index the pointer now holds): the
     *   same-index short-circuit is BYPASSED, the result carries an ImmediateCutSwap A -> A with a bumped generation, and
     *   it is not a bare PublishSnapshot. CONTROL (I-ST-3, outside any window): pointer on A, no commit, the cancel returns
     *   false, and a JumpTo(1) carrying that report short-circuits to exactly one PublishSnapshot with the generation
     *   unchanged. Branch reached: `handleJumpTo`'s cut branch (1, 2) and its short-circuit (control).
     *
     * TA2 (user-observable): Tapping the track that is about to begin plays it. Tapping the track being heard, in its
     *   last seconds, restarts it, exactly as tapping it at any other moment does; it never leaves the next track playing
     *   silently under the heard track's title. Tapping the playing track at any other moment still does nothing.
     *
     * TA3 (semantics): Preserves G1-b (Logis P0-1: after the return, Jump to the sounding track meets the same-index
     *   short-circuit while the session already swapped to B) and I-ST-2 ("Jump resolves as the displayed queue shows,
     *   and Jump to the sounding track restarts it"); I-ST-3 for the control.
     */
    @Test
    fun `jump in the window plays B for B and restarts A for A, and outside the window tapping A does nothing`() {
        val toB = plainWindow()
        val returnedB = toB.bridge.cancelSpeculation()
        val cutB = cut(toB.coordinator.onEvent(jumpEvent(2, returnedB)))
        assertSame(a, cutB.fromTrack)
        assertSame("jump to B plays B", b, cutB.toTrack)
        assertSame(b, toB.manager.currentTrack())

        val toA = plainWindow()
        val returnedA = toA.bridge.cancelSpeculation()
        assertTrue("the cancel reports the return", returnedA)
        val genBefore = toA.coordinator.currentGeneration.get()
        val cmds = toA.coordinator.onEvent(jumpEvent(1, returnedA))
        assertFalse("not a bare snapshot", cmds.all { it is QueueCommand.PublishSnapshot })
        val cutA = cut(cmds)
        assertSame("jump to A restarts A", a, cutA.toTrack)
        assertSame(a, cutA.fromTrack)
        assertEquals("the restart is navigation: the generation moves", genBefore + 1, cutA.generation)

        val outside = zabc()
        assertFalse("outside the window the cancel returns nothing", outside.bridge.cancelSpeculation())
        val genOutside = outside.coordinator.currentGeneration.get()
        val idle = outside.coordinator.onEvent(jumpEvent(1, returned = false))
        assertEquals("outside the window tapping A short-circuits", 1, idle.size)
        assertTrue(idle.single() is QueueCommand.PublishSnapshot)
        assertEquals(genOutside, outside.coordinator.currentGeneration.get())
    }

    /**
     * TA1 (what tested): The rebuild restart in the window of a plain commit, replaying G1-c: the real `cancelSpeculation()`
     *   first, then `RestartCurrentAtPositionMs(61234)` on the real coordinator -> StopSession and StartTrack(A,
     *   seekPositionMs 61234), by reference. Branch reached: the pointer-return branch, then
     *   `handleRestartCurrentAtPositionMs`. The engine's own call order (cancel before the dispatch) is pinned as text in
     *   the source test.
     *
     * TA2 (user-observable): Toggling the volume mode, the DSD equaliser or the modulator in a track's last seconds
     *   rebuilds the track being heard at the place it had reached, instead of jumping into the next track at that time
     *   and cutting the heard tail off.
     *
     * TA3 (semantics): Preserves G1-c and I-ST-2 ("seek and the rebuild restart restart it at the chosen position").
     */
    @Test
    fun `the rebuild restart in the window restarts A at the position`() {
        val r = plainWindow()
        assertTrue(r.bridge.cancelSpeculation())
        val cmds = r.coordinator.onEvent(QueueEvent.RestartCurrentAtPositionMs(61_234L))
        assertTrue(cmds.any { it is QueueCommand.StopSession })
        val start = cmds.filterIsInstance<QueueCommand.StartTrack>().single()
        assertSame("the rebuild restarts A", a, start.request)
        assertEquals(61_234L, start.seekPositionMs)
    }

    // ---- 2. The extracted commit predicate ----

    /**
     * TA1 (what tested): Calls the extracted pure predicate `audibleFromAtCommit(fromTrack, fromEntryId)` directly. A
     *   commit with a fromTrack A and entry id 7 -> `AudibleFrom(A, 7)` (A by reference); with A and an unknown id ->
     *   `AudibleFrom(A, null)`; with a null fromTrack (nothing sounded before it) -> null. The predicate has no Passage
     *   input, so a plain commit and a Passage commit with the same fromTrack receive the same record; that is the
     *   widening, asserted by the first case standing for both.
     *
     * TA2 (user-observable): Every gapless change, crossfaded or not, keeps commands in its last seconds on the track being
     *   heard; a start with nothing before it is never mistaken for one.
     *
     * TA3 (semantics): Preserves G1-a ("records fromTrack as the audible track for every drain-swap commit that has one,
     *   not only a Passage commit") and queue.L1 widened. Fails under the retired Passage-only condition (a plain commit
     *   would record null).
     */
    @Test
    fun `the commit predicate records A for every commit that has a fromTrack`() {
        val known = audibleFromAtCommit(a, 7L)
        assertNotNull("a commit with A records A", known)
        assertSame(a, known!!.track)
        assertEquals(7L, known.entryId)
        val unknownId = audibleFromAtCommit(a, null)
        assertNotNull("an unknown entry id still records A", unknownId)
        assertSame(a, unknownId!!.track)
        assertNull(unknownId.entryId)
        assertNull("no fromTrack records nothing", audibleFromAtCommit(null, 7L))
    }

    // ---- 3. The recovery bookmark ----

    /**
     * TA1 (what tested): `audibleQueueIndex()` in the window of a plain commit: before the push 1 (A's raw index, the
     *   pointer is on 2), after the push 1, after the boundary-less cancel 1 (pointer on A). Branch reached: both carriers
     *   of the record, then the record clear.
     *
     * TA2 (user-observable): A DAC detach, crash or device flip in a track's last seconds resumes the track that was being
     *   heard, not the next one.
     *
     * TA3 (semantics): Preserves I-ST-1 for the bookmark readers (CII-9b's "each of the four bookmark readers records A",
     *   widened with queue.L1 to every drain-swap commit).
     */
    @Test
    fun `the recovery bookmark reads A's index in the window of a plain commit`() {
        val r = zabc()
        val ab = commit(r, a, b)
        assertEquals(2, r.manager.snapshot().currentIndex)
        assertEquals("unpushed: A's index", 1, r.bridge.audibleQueueIndex())
        push(r, b, ab)
        assertEquals("pushed: A's index", 1, r.bridge.audibleQueueIndex())
        r.bridge.cancelSpeculation()
        assertEquals("after the return: A's index", 1, r.bridge.audibleQueueIndex())
    }

    // ---- 4. Stacked commits ----

    /**
     * TA1 (what tested): Two plain commits inside A's window: A -> B (pushed), then B -> C (pushed), so the ledger holds two
     *   transitions and the pointer is on C. `audibleTrack()` reads A (the OLDEST transition's record) and
     *   `audibleQueueIndex()` 1. The real `cancelSpeculation()` returns true with the pointer on A and the ledger empty;
     *   the coordinator's SkipNext then cuts A -> B. Also with the second commit still unpushed (oldest pushed, newest in
     *   its commit-to-push stretch): A again. Branch reached: the oldest-first resolution of the record.
     *
     * TA2 (user-observable): When a very short track is lined up and the one after it is lined up too before the heard
     *   track ends, a seek or Next still acts on the track being heard, and Next plays the short track instead of
     *   skipping it.
     *
     * TA3 (semantics): Preserves I-ST-1 across a stacked commit (Logis P2-5): the audible track is the oldest pending
     *   transition's outgoing track.
     */
    @Test
    fun `stacked commits resolve oldest first`() {
        val r = zabc()
        push(r, b, commit(r, a, b))
        push(r, c, commit(r, b, c))
        assertSame(c, r.manager.currentTrack())
        assertEquals(2, r.bridge.pendingTransitions.size)
        assertSame("the oldest record decides", a, r.bridge.audibleTrack())
        assertEquals(1, r.bridge.audibleQueueIndex())
        assertTrue(r.bridge.cancelSpeculation())
        assertSame(a, r.manager.currentTrack())
        assertTrue(r.bridge.pendingTransitions.isEmpty())
        val next = cut(r.coordinator.onEvent(QueueEvent.SkipNext))
        assertSame("next plays the short track B", b, next.toTrack)

        val half = zabc()
        push(half, b, commit(half, a, b))
        commit(half, b, c)   // the second commit before its push
        assertSame("oldest pushed, newest unpushed: still A", a, half.bridge.audibleTrack())
        assertEquals(1, half.bridge.audibleQueueIndex())
        assertTrue(half.bridge.cancelSpeculation())
        assertSame(a, half.manager.currentTrack())
    }

    // ---- 5. A duplicate request instance ----

    /**
     * TA1 (what tested): The SAME request instance A sits at raw 0 and raw 2 of [A, Z, A, B]; the pointer is on raw 2 (its
     *   entry id recorded). A plain commit A -> B (raw 3), pushed. `audibleQueueIndex()` reads 2, and the real
     *   `cancelSpeculation()` returns the pointer to raw 2 with `currentEntryId()` equal to the recorded id; identity
     *   (`indexOfTrack`) alone would land on raw 0. Branch reached: the return by the carried from-entry id.
     *
     * TA2 (user-observable): With the same track queued twice, a seek or Next in the second copy's last seconds acts on
     *   that copy; the queue does not jump back to the first copy.
     *
     * TA3 (semantics): Preserves the doc's "the pointer return resolves by the entry id" (Logis P2-6, Juris P2-2; G1
     *   carries the id itself if it seals before G2) and I-ST-1.
     */
    @Test
    fun `a duplicate request instance returns the pointer to its own entry`() {
        val r = rig(listOf(a, z, a, b), at = 2)
        val ownId = r.manager.currentEntryId()!!
        assertEquals("identity alone would land on the first copy", 0, r.manager.indexOfTrack(a))
        push(r, b, commit(r, a, b))
        assertEquals(3, r.manager.snapshot().currentIndex)
        assertEquals("the bookmark names the sounding copy", 2, r.bridge.audibleQueueIndex())
        assertTrue(r.bridge.cancelSpeculation())
        assertEquals("the pointer is back on the sounding copy", 2, r.manager.snapshot().currentIndex)
        assertEquals(ownId, r.manager.currentEntryId())
        assertEquals(2, r.publisher.diagnostics.value.queue!!.currentIndex)
    }

    // ---- 6. Removing the committed B in the window ----

    /** A dispatcher that records what is launched on it instead of running it, so the test decides when (and whether) it runs. */
    private class Recorder : kotlinx.coroutines.CoroutineDispatcher() {
        val blocks = mutableListOf<Runnable>()
        override fun dispatch(context: kotlin.coroutines.CoroutineContext, block: Runnable) { blocks.add(block) }
    }

    /** [plainWindow] whose bridge `scope` launches onto a [Recorder] (the boundary's posted cut is captured, not run). */
    private fun plainWindowRecorded(): Pair<Rig, Recorder> {
        val r = plainWindow()
        val rec = Recorder()
        bridgeField("scope").set(r.bridge, kotlinx.coroutines.CoroutineScope(rec))
        return r to rec
    }

    /** The queue snapshot the publisher holds now (what the screen and the media session show). */
    private fun shown(r: Rig) = r.publisher.diagnostics.value.queue!!

    /** The stable entry id of [t] in [r]'s queue (by reference). */
    private fun idOf(r: Rig, t: OneFilePlaybackRequest): Long = r.manager.displayOrderSnapshot().first.single { it.request === t }.entryId

    /** The G1-R record as the bridge holds it: the withdrawn commit's entry id and the successor its boundary moves to. */
    private fun withdrawnId(r: Rig) = bridgeField("withdrawnCommitEntryId").get(r.bridge) as Long?
    private fun successorId(r: Rig) = bridgeField("withdrawnSuccessorEntryId").get(r.bridge) as Long?

    /**
     * Runs A's audible boundary through the REAL `handleBoundaryEvent` on a withdrawn commit (the withdrawn branch; its
     * display phase never runs), then REPLAYS the posted block's two lines (`cancelSpeculation()`, then
     * `WithdrawnCommitBoundary(A, successor, generation)` on the real coordinator, source-pinned in (d)), with the
     * successor the removal recorded, which the boundary copies. Returns the commands of that replayed event.
     */
    private fun boundaryOfWithdrawn(r: Rig, rec: Recorder): List<QueueCommand> {
        val successor = successorId(r)
        val gen = r.coordinator.currentGeneration.get()
        r.bridge.handleBoundaryEvent(r.bridge.cancellationEpoch.get())
        assertTrue("the withdrawn transition left the ledger", r.bridge.pendingTransitions.isEmpty())
        assertEquals("the boundary posts one act", 1, rec.blocks.size)
        assertNull("the boundary took the record", withdrawnId(r))
        assertFalse("nothing is left to return", r.bridge.cancelSpeculation())
        return r.coordinator.onEvent(QueueEvent.WithdrawnCommitBoundary(a, successor, gen))
    }

    /** A commit A -> B pushed over [tracks] (pointer on [at] = A), the bridge scope on a [Recorder]. */
    private fun windowOver(tracks: List<OneFilePlaybackRequest>, at: Int, mode: RepeatMode = RepeatMode.OFF): Pair<Rig, Recorder> {
        val r = rig(tracks, at)
        r.manager.setRepeatMode(mode)
        push(r, b, commit(r, a, b))
        val rec = Recorder()
        bridgeField("scope").set(r.bridge, kotlinx.coroutines.CoroutineScope(rec))
        return r to rec
    }

    /**
     * TA1 (what tested): Queue [Z, A, B, C], session live, a plain commit A -> B pushed (its toEntryId B's). The queue rail
     *   removes B by entry id through the REAL public `removeFromQueueByEntryId` (-> `dispatchQueueEvent` ->
     *   `removeCommittedCurrentLocked` -> `PlaybackQueueCoordinator.removeCommittedCurrent`). At the tap: the generation
     *   does not move (today's current-track removal bumps it and issues StopSession + StartTrack), B is gone from the
     *   queue, the pointer is placed on B's successor C, the record names B with successor C, the ledger still holds the
     *   transition with the count at 1, the audible track is A, and the PUBLISHED snapshot (the real PublishSnapshot arm)
     *   names A as current at raw 1 with C next and Z previous, over a queue of 3. At A's audible boundary the REAL
     *   `handleBoundaryEvent` withdraws the transition (no display phase), takes the record and posts exactly one block on
     *   the bridge scope; that block, RUN FOR REAL after a navigation (generation bumped), is dropped. The block's act,
     *   replayed on a twin rig, is an ImmediateCutSwap A -> C with the generation moved (the T14 door, through
     *   `handleJumpTo`). CONTROL: removing C (not the committed track) in the window is today's non-current removal and
     *   records nothing. RE-CAST for the G1 fold (2026-11-05): the published snapshot formerly named C while A sounded
     *   (Ergonomicus P1-3, Scrutator P1-2), and the cut event was `CutToCurrentAtBoundary`. Branches reached: the window
     *   removal route, the publish projection, the boundary's withdrawn branch, the posted block's drop branch,
     *   `handleWithdrawnCommitBoundary`'s successor branch.
     *
     * TA2 (user-observable): Swiping away the next track in the current track's last seconds lets the current track
     *   finish whole while the screen still names it as playing and shows the track after the removed one as next;
     *   then playback moves on to that track. A skip made in the meantime is not overridden by that late move.
     *
     * TA3 (semantics): Preserves I-ST-2's last clause and F1 (c) (ruled by the Regent 2026-11-05), the Regent's "All
     *   window edits" (I-ST-10: a snapshot published in the window names the sounding track), I-ST-8's ruled exception
     *   (the removed track's first moments may sound before the cut); queue charter T14 unchanged.
     */
    @Test
    fun `removing the committed B in the window lets A finish and the boundary cuts to C`() {
        val (r, rec) = plainWindowRecorded()
        val bId = r.manager.currentEntryId()!!
        val gen = r.coordinator.currentGeneration.get()
        r.bridge.removeFromQueueByEntryId(bId)
        assertEquals("no navigation at the tap: the generation holds", gen, r.coordinator.currentGeneration.get())
        assertFalse("B is gone from the queue", r.manager.snapshot().tracks.any { it === b })
        assertSame("the pointer is placed on B's successor", c, r.manager.currentTrack())
        assertEquals("the record names B", bId, withdrawnId(r))
        assertEquals("and its successor C", idOf(r, c), successorId(r))
        assertEquals(1, r.bridge.pendingTransitions.size)
        assertEquals("the commit is still pending: A still sounds", 1, r.bridge.pendingTransitionCount.get())
        assertSame("A is still the audible track", a, r.bridge.audibleTrack())
        val s = shown(r)
        assertSame("the screen names A while A sounds", a, s.currentTrack)
        assertEquals(1, s.currentIndex)
        assertSame("next is C", c, s.nextTrack)
        assertSame("previous is Z", z, s.previousTrack)
        assertEquals("the published queue has lost B", 3, s.queueSize)
        assertTrue("nothing posted at the tap", rec.blocks.isEmpty())

        r.bridge.handleBoundaryEvent(r.bridge.cancellationEpoch.get())
        assertTrue("the withdrawn transition left the ledger", r.bridge.pendingTransitions.isEmpty())
        assertEquals(0, r.bridge.pendingTransitionCount.get())
        assertEquals("the boundary posts one act", 1, rec.blocks.size)
        assertNull("the boundary took the record", withdrawnId(r))

        // The real posted block after a navigation: dropped.
        r.coordinator.currentGeneration.incrementAndGet()
        val genNavigated = r.coordinator.currentGeneration.get()
        rec.blocks.single().run()
        assertEquals("the dropped act does not navigate", genNavigated, r.coordinator.currentGeneration.get())
        assertSame(c, r.manager.currentTrack())

        // The posted block's act, replayed: the T14 door to C.
        val (t, trec) = plainWindowRecorded()
        t.bridge.removeFromQueueByEntryId(t.manager.currentEntryId()!!)
        val genBefore = t.coordinator.currentGeneration.get()
        val door = cut(boundaryOfWithdrawn(t, trec))
        assertSame("the cut leaves A", a, door.fromTrack)
        assertSame("the cut lands on the true next track", c, door.toTrack)
        assertEquals("the cut is a navigation", genBefore + 1, door.generation)

        // CONTROL: removing a track that is not the committed one is today's removal; no withdrawal is recorded.
        val (k, _) = plainWindowRecorded()
        k.bridge.removeFromQueueByEntryId(idOf(k, c))
        assertSame("the pointer stays on B", b, k.manager.currentTrack())
        assertNull("no withdrawal recorded", withdrawnId(k))
        assertSame(a, k.bridge.audibleTrack())
    }

    // ---- G1 fold: the window display (I-ST-10, the Regent's "All window edits") ----

    /**
     * TA1 (what tested): In the window of a plain commit A -> B over [Z, A, B, C], each queue edit is dispatched through
     *   the REAL `dispatchQueueEvent`, and the snapshot the REAL PublishSnapshot arm publishes is read: InsertAfterCurrent
     *   [X], AppendTracks [Y], MoveTrack (C to the end of [.., C, Y]), SetRepeatMode(ALL), SetShuffleMode(OFF), and a
     *   non-current removal (of C). After every one, the published snapshot names A as current, at A's raw index, with
     *   A's own next and previous (the queue's live repeat and shuffle), never B. The insert also pins the ruled F1 (c)
     *   residue: X lands after B in the raw queue ([Z, A, B, X, C]), so A's next on the screen is still B. Branch reached:
     *   `publishedSnapshotLocked`'s projection (window open, A still queued).
     *
     * TA2 (user-observable): Adding, reordering or removing tracks, or changing repeat or shuffle, in a track's last
     *   seconds never makes the screen or the lock-screen controls name the next track as playing before it is heard. A
     *   track added with "play next" in those seconds plays after the track already lined up (the ruled residue).
     *
     * TA3 (semantics): Preserves I-ST-10 (the Regent's 2026-11-05 ruling "All window edits": every snapshot published in
     *   the window names the sounding track as current) and the ruled F1 (c) residue (window edits resolve relative to the
     *   committed track), I-ST-2.
     */
    @Test
    fun `every edit published in the window names A as current`() {
        val r = plainWindow()
        fun assertNamesA(label: String) {
            val s = shown(r)
            assertSame("$label: A is current", a, s.currentTrack)
            assertEquals("$label: at A's raw index", r.manager.indexOfTrack(a), s.currentIndex)
        }
        val x = track("x"); val y = track("y")
        r.bridge.dispatchQueueEvent(QueueEvent.InsertAfterCurrent(listOf(x)))
        assertNamesA("insert")
        assertEquals("the ruled residue: X lands after B", listOf(z, a, b, x, c), r.manager.snapshot().tracks)
        assertSame("insert: A's next is still B", b, shown(r).nextTrack)
        assertSame("insert: A's previous is Z", z, shown(r).previousTrack)

        r.bridge.dispatchQueueEvent(QueueEvent.AppendTracks(listOf(y)))
        assertNamesA("append")
        assertEquals(6, shown(r).queueSize)

        r.bridge.dispatchQueueEvent(QueueEvent.MoveTrack(fromDisplay = 4, toDisplay = 5))
        assertNamesA("move")
        assertEquals(listOf(z, a, b, x, y, c), r.manager.snapshot().tracks)

        r.bridge.dispatchQueueEvent(QueueEvent.SetRepeatMode(RepeatMode.ALL))
        assertNamesA("repeat")
        assertSame("repeat ALL: A's previous is Z", z, shown(r).previousTrack)

        r.bridge.dispatchQueueEvent(QueueEvent.SetShuffleMode(ShuffleMode.OFF))
        assertNamesA("shuffle")

        r.bridge.dispatchQueueEvent(QueueEvent.RemoveTrackByEntryId(idOf(r, c)))
        assertNamesA("non-current removal")
        assertEquals(5, shown(r).queueSize)
        assertSame("the pointer itself still names B", b, r.manager.currentTrack())
    }

    /**
     * TA1 (what tested): Outside any window ([Z, A, B, C], pointer on A, no commit) an insert dispatched through the REAL
     *   `dispatchQueueEvent` publishes exactly what `PlaybackQueueCoordinator.snapshot()` returns (data-class equality).
     *   With the window open and A then REMOVED from the queue (a non-current removal of raw 1, the pointer on B), the
     *   published snapshot is the raw one again (B current at its raw index), equal to `snapshot()`, and nothing throws.
     *   Branches reached: the publish arm's no-window return, and the projection's absent-track fallback.
     *
     * TA2 (user-observable): Away from a track's last seconds the queue screen shows exactly what it always did; and if
     *   the track being heard is removed from the queue in those seconds, the screen falls back to the queue as it stands.
     *
     * TA3 (semantics): Preserves I-ST-3 (outside the window, as today) and the I-ST-10 fallback (as in
     *   `audibleQueueIndex`: a sounding track no longer queued leaves the raw facts).
     */
    @Test
    fun `outside the window the published snapshot is today's and a removed A falls back to the raw one`() {
        val r = zabc()
        r.bridge.dispatchQueueEvent(QueueEvent.InsertAfterCurrent(listOf(track("x"))))
        assertEquals("outside the window: today's snapshot", r.coordinator.snapshot(), shown(r))

        val g = plainWindow()
        g.bridge.dispatchQueueEvent(QueueEvent.RemoveTrack(1))   // A leaves the queue; the pointer (B) is not raw 1
        assertFalse(g.manager.snapshot().tracks.any { it === a })
        assertSame("raw fallback: B", b, shown(g).currentTrack)
        assertEquals(g.coordinator.snapshot(), shown(g))
    }

    /**
     * TA1 (what tested): The boundary publishes FRESH. A plain commit A -> B over [Z, A, B, C] keeps the display commands
     *   `commitDrainSwap` returned, its PublishSnapshot carrying the COMMIT-TIME snapshot (queue of 4). In the window, an
     *   append of [Y] is dispatched (queue of 5). Then the boundary's display dispatch is replayed: the transition leaves
     *   the ledger (as `handleBoundaryEvent` polls it) and each stored display command runs through the REAL private
     *   `executeQueueCommand` (the loop `applyBoundaryTransition` runs, source-pinned in (e); the rest of that function
     *   needs the policy seams this shell lacks). The published snapshot names B as current, has 5 entries and C as
     *   next, not the commit-time 4. Branch reached: the PublishSnapshot arm rebuilding at publish time, window closed.
     *
     * TA2 (user-observable): A track added in the previous track's last seconds is still shown in the queue when the next
     *   track begins; the screen never jumps back to the queue as it stood before the edit.
     *
     * TA3 (semantics): Preserves I-ST-10's second clause (the Regent's ruling: "the boundary publishes a fresh snapshot,
     *   not the stale one captured at commit"; Ergonomicus P1-4) and §TR6(b) (the display moves at the audible boundary).
     */
    @Test
    fun `the boundary publishes a fresh snapshot that keeps a window edit`() {
        val r = zabc()
        val committed = commit(r, a, b)
        val stale = committed.displayCommands.filterIsInstance<QueueCommand.PublishSnapshot>().single().snapshot
        assertEquals("the commit-time snapshot", 4, stale.queueSize)
        val t = push(r, b, committed)
        val y = track("y")
        r.bridge.dispatchQueueEvent(QueueEvent.AppendTracks(listOf(y)))
        assertSame("in the window: A", a, shown(r).currentTrack)

        synchronized(r.bridge.queueLock) { assertSame(t, r.bridge.pendingTransitions.pollFirst()); r.bridge.pendingTransitionCount.decrementAndGet() }
        val execute = QueueEventBridge::class.java.getDeclaredMethod("executeQueueCommand", QueueCommand::class.java).also { it.isAccessible = true }
        t.displayCommands.forEach { execute.invoke(r.bridge, it) }
        val s = shown(r)
        assertSame("at the boundary: B", b, s.currentTrack)
        assertEquals("fresh: the appended track is kept", 5, s.queueSize)
        assertSame(c, s.nextTrack)
    }

    // ---- G1 fold: removing the committed B, every successor case ----

    /**
     * TA1 (what tested): Removing the committed B in the window through the REAL `removeFromQueueByEntryId`, then the
     *   boundary (`boundaryOfWithdrawn`: the real withdrawn branch, the posted act replayed with the recorded successor):
     *   (1) [Z, A, B], Repeat OFF (B last): the record's successor is null, the pointer is placed back on A, the
     *   published snapshot names A with no next, and the boundary act is the stop (StopSession, the generation moved, no
     *   cut, no StartTrack): the queue ends after A and A is not replayed. (2) The same with Repeat ALL: the successor is
     *   the queue head Z, the pointer on Z, and the act is ImmediateCutSwap A -> Z. (3) [A, B] with Repeat ALL: B's
     *   successor wraps to A itself, which is treated as none: the queue ends, A is not replayed. (4) Repeat ONE over
     *   [Z, A, B, C]: no successor (Repeat ONE names none), the queue ends after A. Branches reached:
     *   `removeCommittedCurrentLocked`'s successor read (none, wrap, wrap-to-sounding, Repeat ONE), `removeCommittedCurrent`'s
     *   land-on-sounding branch, `handleWithdrawnCommitBoundary`'s stop and jump branches.
     *
     * TA2 (user-observable): Removing the last track of the queue while the one before it is ending lets that track
     *   finish and then playback stops; it is never played a second time. With repeat-all the queue starts over from its
     *   first track; with a two-track repeating queue it stops rather than replaying the track just heard.
     *
     * TA3 (semantics): Preserves F1 (c) and I-ST-2 (the removal carried out at the boundary toward the TRUE next track),
     *   I-ST-8 (no replay where the alternative is the end of the queue); Ergonomicus P1-1 / Juris P1-1 cured.
     */
    @Test
    fun `removing the committed last track ends the queue after A and repeat all wraps to the head`() {
        val (off, offRec) = windowOver(listOf(z, a, b), at = 1)
        off.bridge.removeFromQueueByEntryId(off.manager.currentEntryId()!!)
        assertNull("B last: no successor", successorId(off))
        assertSame("the pointer is placed back on A", a, off.manager.currentTrack())
        assertSame(a, shown(off).currentTrack)
        assertNull("nothing is shown next", shown(off).nextTrack)
        val genOff = off.coordinator.currentGeneration.get()
        val stop = boundaryOfWithdrawn(off, offRec)
        assertTrue("the queue ends", stop.any { it is QueueCommand.StopSession })
        assertFalse("no cut", stop.any { it is QueueCommand.ImmediateCutSwap })
        assertFalse("A is not replayed", stop.any { it is QueueCommand.StartTrack })
        assertEquals(genOff + 1, off.coordinator.currentGeneration.get())
        assertSame("the pointer stays on A", a, off.manager.currentTrack())

        val (all, allRec) = windowOver(listOf(z, a, b), at = 1, mode = RepeatMode.ALL)
        all.bridge.removeFromQueueByEntryId(all.manager.currentEntryId()!!)
        assertEquals("repeat ALL: the successor wraps to the head", idOf(all, z), successorId(all))
        assertSame(z, all.manager.currentTrack())
        assertSame("the screen still names A", a, shown(all).currentTrack)
        val wrap = cut(boundaryOfWithdrawn(all, allRec))
        assertSame(a, wrap.fromTrack)
        assertSame("the cut goes to the head", z, wrap.toTrack)

        val (two, twoRec) = windowOver(listOf(a, b), at = 0, mode = RepeatMode.ALL)
        two.bridge.removeFromQueueByEntryId(two.manager.currentEntryId()!!)
        assertNull("a wrap onto the sounding track is no successor", successorId(two))
        assertSame(a, two.manager.currentTrack())
        val twoEnd = boundaryOfWithdrawn(two, twoRec)
        assertFalse("A is not replayed", twoEnd.any { it is QueueCommand.ImmediateCutSwap || it is QueueCommand.StartTrack })
        assertTrue(twoEnd.any { it is QueueCommand.StopSession })

        val (one, oneRec) = windowOver(listOf(z, a, b, c), at = 1, mode = RepeatMode.ONE)
        one.bridge.removeFromQueueByEntryId(one.manager.currentEntryId()!!)
        assertNull("Repeat ONE names no successor", successorId(one))
        assertSame(a, one.manager.currentTrack())
        val oneEnd = boundaryOfWithdrawn(one, oneRec)
        assertFalse(oneEnd.any { it is QueueCommand.ImmediateCutSwap || it is QueueCommand.StartTrack })
        assertTrue(oneEnd.any { it is QueueCommand.StopSession })
    }

    /**
     * TA1 (what tested): Shuffle ON over [A, B, P, Q, R, S] with a seed chosen (first of 1..200, deterministic) so that
     *   the track after B in SHUFFLE order differs from B's raw neighbour. The pointer is on the shuffle order's track
     *   at position 0 (taken as A), B is its shuffle next; a plain commit A -> B, then B is removed through the REAL
     *   `removeFromQueueByEntryId`. The recorded successor, the pointer, and the boundary act's cut target are all the
     *   track after B in the display (shuffle) order taken BEFORE the removal, not B's raw neighbour. Branch reached:
     *   the successor read under shuffle (`QueueManager.nextEntryId` with the pointer on B).
     *
     * TA2 (user-observable): With shuffle on, removing the lined-up next track in the current track's last seconds moves
     *   on to the track the shuffle had placed after it, not to the track that follows it in the album or playlist.
     *
     * TA3 (semantics): Preserves F1 (c) "toward the true next track" under shuffle (Ergonomicus P1-2) and queue Law Q8
     *   (the pointer is placed in play order).
     */
    @Test
    fun `under shuffle the removal moves on to B's shuffle successor`() {
        val tracks = listOf("a0", "b0", "p", "q", "r", "s").map { track(it) }
        var chosen: QueueManager? = null
        for (seed in 1..200) {
            val m = QueueManager(tracks, shuffleMode = ShuffleMode.ON, random = kotlin.random.Random(seed))
            val order = m.displayOrderSnapshot().first.map { it.request }
            if (order.size < 3 || m.currentTrack() !== order[0]) continue
            val rawNeighbour = tracks.getOrNull(tracks.indexOf(order[1]) + 1)
            if (rawNeighbour !== order[2]) { chosen = m; break }
        }
        assertNotNull("a seed separates shuffle from raw order", chosen)
        val manager = chosen!!
        val order = manager.displayOrderSnapshot().first.map { it.request }
        val sa = order[0]; val sb = order[1]; val expected = order[2]

        val r = rig(tracks, at = 0)
        bridgeField("queueManager").set(r.bridge, manager)
        val coordinator = PlaybackQueueCoordinator(manager)
        PlaybackQueueCoordinator::class.java.getDeclaredField("_sessionActive").also { it.isAccessible = true }.set(coordinator, true)
        bridgeField("queueCoordinator").set(r.bridge, coordinator)
        val s = Rig(r.bridge, manager, coordinator, r.publisher)
        val rec = Recorder()
        bridgeField("scope").set(s.bridge, kotlinx.coroutines.CoroutineScope(rec))
        assertSame(sb, manager.nextTrack())
        push(s, sb, commit(s, sa, sb))

        s.bridge.removeFromQueueByEntryId(manager.currentEntryId()!!)
        assertEquals("the successor is B's shuffle successor", idOf(s, expected), successorId(s))
        assertSame(expected, manager.currentTrack())
        assertSame("the screen names A", sa, shown(s).currentTrack)
        val successor = successorId(s)
        val gen = coordinator.currentGeneration.get()
        s.bridge.handleBoundaryEvent(s.bridge.cancellationEpoch.get())
        assertFalse(s.bridge.cancelSpeculation())
        val door = cut(coordinator.onEvent(QueueEvent.WithdrawnCommitBoundary(sa, successor, gen)))
        assertSame("the cut goes to the shuffle successor", expected, door.toTrack)
        assertSame(sa, door.fromTrack)
    }

    /**
     * TA1 (what tested): After removing the committed B in the window of [Z, A, B, C, D] (pointer on C, record B -> C):
     *   (1) Next, replayed as the bridge's `skipNext` does it: the REAL `cancelSpeculation()` returns true, the pointer is
     *   back on A by entry id, the record is cleared (both fields), B stays out of the queue, and the coordinator's SkipNext
     *   cuts A -> C. (2) Seek: the cancel, then `RestartCurrentAtFrame(500)` restarts A. (3) A second removal in the same
     *   window, of C (now the raw current): the record keeps naming B (the committed track) and its successor becomes D,
     *   the pointer on D, the screen still naming A; the boundary act then cuts A -> D. (4) Stacked: A -> B pushed and
     *   B -> C pushed (pointer on C), C removed: the record names C with successor D; the cancel returns the pointer to A
     *   (the oldest), clears the record, and Next then cuts A -> B. Branches reached: `cancelSpeculation`'s record clear,
     *   the second-removal branch of `removeCommittedCurrentLocked`, the withdrawn boundary with a replaced successor.
     *
     * TA2 (user-observable): After swiping away the lined-up track in the current track's last seconds, Next plays the
     *   track after the removed one, a seek lands in the track being heard, swiping away the following track too moves
     *   on one further, and none of this brings the removed track back.
     *
     * TA3 (semantics): Preserves I-ST-2 after a window removal (Logis P1-3: no test covered cancel-after-removal), F1 (c),
     *   and I-ST-1 across a stacked commit.
     */
    @Test
    fun `after the removal next, seek, a second removal and a stacked commit all resolve against A`() {
        val d = track("d")
        val five = listOf(z, a, b, c, d)

        val (n, _) = windowOver(five, at = 1)
        n.bridge.removeFromQueueByEntryId(n.manager.currentEntryId()!!)
        assertSame(c, n.manager.currentTrack())
        assertTrue("the cancel returns the pointer", n.bridge.cancelSpeculation())
        assertSame(a, n.manager.currentTrack())
        assertNull("the record is cleared", withdrawnId(n))
        assertNull(successorId(n))
        assertFalse("B stays out", n.manager.snapshot().tracks.any { it === b })
        val next = cut(n.coordinator.onEvent(QueueEvent.SkipNext))
        assertSame(a, next.fromTrack)
        assertSame("next goes to B's successor", c, next.toTrack)

        val (k, _) = windowOver(five, at = 1)
        k.bridge.removeFromQueueByEntryId(k.manager.currentEntryId()!!)
        assertTrue(k.bridge.cancelSpeculation())
        val seek = k.coordinator.onEvent(QueueEvent.RestartCurrentAtFrame(500L)).filterIsInstance<QueueCommand.StartTrack>().single()
        assertSame("the seek restarts A", a, seek.request)

        val (two, twoRec) = windowOver(five, at = 1)
        val bId = two.manager.currentEntryId()!!
        two.bridge.removeFromQueueByEntryId(bId)
        two.bridge.removeFromQueueByEntryId(idOf(two, c))
        assertEquals("the record still names B", bId, withdrawnId(two))
        assertEquals("its successor is now D", idOf(two, d), successorId(two))
        assertSame(d, two.manager.currentTrack())
        assertSame("the screen still names A", a, shown(two).currentTrack)
        assertSame(d, shown(two).nextTrack)
        val door = cut(boundaryOfWithdrawn(two, twoRec))
        assertSame("the cut goes to D", d, door.toTrack)

        val st = rig(five, at = 1)
        push(st, b, commit(st, a, b))
        push(st, c, commit(st, b, c))
        val cId = st.manager.currentEntryId()!!
        st.bridge.removeFromQueueByEntryId(cId)
        assertEquals("stacked: the record names C", cId, withdrawnId(st))
        assertEquals(idOf(st, d), successorId(st))
        assertSame("stacked: the screen names A", a, shown(st).currentTrack)
        assertTrue(st.bridge.cancelSpeculation())
        assertSame("the oldest record decides", a, st.manager.currentTrack())
        assertNull(withdrawnId(st))
        assertSame("next is B", b, cut(st.coordinator.onEvent(QueueEvent.SkipNext)).toTrack)
    }

    /**
     * TA1 (what tested): The race between the boundary's posted act and a skip. After the removal of B and A's boundary
     *   (generation g, one block posted), the listener skips: the bridge's skip is replayed (`cancelSpeculation()`, then
     *   SkipNext: one ImmediateCutSwap, generation g+1). Then (1) the REAL posted block runs and is dropped by its
     *   pre-check; and (2) the act itself, delivered late with `expectedGeneration = g` (the window between the pre-check
     *   and the dispatch), is refused by the coordinator's re-verify: no commands, the generation still g+1, the pointer
     *   where the skip put it. Exactly one cut in all. Branches reached: the posted block's drop branch and
     *   `handleWithdrawnCommitBoundary`'s generation re-verify.
     *
     * TA2 (user-observable): A skip pressed just as a removed track's predecessor ends is obeyed once; the player does not
     *   cut a second time to somewhere else.
     *
     * TA3 (semantics): Preserves Law S2 (navigation owns the generation) and the fold's cure of Logis P1-1 (the expected
     *   generation re-verified under queueLock), queue charter T14 (one cut per command).
     */
    @Test
    fun `a skip racing the boundary's act gives exactly one cut`() {
        val (r, rec) = windowOver(listOf(z, a, b, c, track("d")), at = 1)
        r.bridge.removeFromQueueByEntryId(r.manager.currentEntryId()!!)
        val successor = successorId(r)
        val g = r.coordinator.currentGeneration.get()
        r.bridge.handleBoundaryEvent(r.bridge.cancellationEpoch.get())
        assertEquals(1, rec.blocks.size)

        r.bridge.cancelSpeculation()
        val skip = r.coordinator.onEvent(QueueEvent.SkipNext)
        assertEquals("the skip is one cut", 1, skip.count { it is QueueCommand.ImmediateCutSwap })
        assertEquals(g + 1, r.coordinator.currentGeneration.get())
        val afterSkip = r.manager.currentTrack()

        rec.blocks.single().run()
        assertEquals("the posted block is dropped", g + 1, r.coordinator.currentGeneration.get())
        val late = r.coordinator.onEvent(QueueEvent.WithdrawnCommitBoundary(a, successor, expectedGeneration = g))
        assertTrue("a late act is refused under the lock", late.isEmpty())
        assertEquals(g + 1, r.coordinator.currentGeneration.get())
        assertSame("the skip's track stands", afterSkip, r.manager.currentTrack())
    }

    /**
     * TA1 (what tested): Both rollback sites clear the G1-R record when they take back the transition it names, through
     *   the REAL private methods (reflection): (1) a plain commit A -> B NOT pushed, B removed in that stretch (the record
     *   names B), then `rollbackUnpushedBoundary(epoch, toEntryId = B's id)` (a throw before the push): count 0, record
     *   cleared (both fields); with a different toEntryId the record is kept. (2) A pushed commit, B removed, then
     *   `rollbackMarkedBoundary(transition, epoch)` (a throw at the marker): the record is cleared. Branches reached: each
     *   rollback's matching and non-matching record test.
     *
     * TA2 (user-observable): When the engine takes back a lined-up change that failed to register, an earlier swipe of
     *   that track cannot later make an unrelated track change vanish or stop playback.
     *
     * TA3 (semantics): Preserves the fold's cure of the Logis P2 (the rollback sites keep `withdrawnCommitEntryId`) and the
     *   Wide Measure W12 ledger transactions (a rollback leaves no residue).
     */
    @Test
    fun `the rollback sites clear the withdrawal record they take back`() {
        val unpushed = QueueEventBridge::class.java.getDeclaredMethod(
            "rollbackUnpushedBoundary", Int::class.javaPrimitiveType, java.lang.Long::class.java,
        ).also { it.isAccessible = true }

        val u = zabc()
        val cu = commit(u, a, b)
        u.bridge.removeFromQueueByEntryId(cu.toEntryId!!)
        assertEquals(cu.toEntryId, withdrawnId(u))
        unpushed.invoke(u.bridge, u.bridge.cancellationEpoch.get(), cu.toEntryId)
        assertEquals(0, u.bridge.pendingTransitionCount.get())
        assertNull("unpushed rollback clears the record", withdrawnId(u))
        assertNull(successorId(u))

        val other = zabc()
        val co = commit(other, a, b)
        other.bridge.removeFromQueueByEntryId(co.toEntryId!!)
        unpushed.invoke(other.bridge, other.bridge.cancellationEpoch.get(), 999L)
        assertEquals("another transition's rollback keeps the record", co.toEntryId, withdrawnId(other))

        val m = zabc()
        val cm = commit(m, a, b)
        val t = push(m, b, cm)
        m.bridge.removeFromQueueByEntryId(cm.toEntryId!!)
        assertEquals(cm.toEntryId, withdrawnId(m))
        QueueEventBridge::class.java.getDeclaredMethod("rollbackMarkedBoundary", QueueEventBridge.PendingTransition::class.java, Int::class.javaPrimitiveType)
            .also { it.isAccessible = true }.invoke(m.bridge, t, m.bridge.cancellationEpoch.get())
        assertNull("marked rollback clears the record", withdrawnId(m))
    }

    // ---- A cold pick inside a commit window; an entry id that has left the queue ----

    /** Runs only the PublishSnapshot of [commands] through the real private `executeQueueCommand` (the rig cannot run StopSession or StartTrack). */
    private fun publishOnly(r: Rig, commands: List<QueueCommand>) {
        val execute = QueueEventBridge::class.java.getDeclaredMethod("executeQueueCommand", QueueCommand::class.java).also { it.isAccessible = true }
        execute.invoke(r.bridge, commands.filterIsInstance<QueueCommand.PublishSnapshot>().single())
    }

    /** Pins that a cold pick inside a commit window publishes the new queue's start track, for an unrelated longer list and for the same list picked again. */
    @Test
    fun `a cold pick in the window publishes the new queue's start track`() {
        val unrelated = plainWindow()
        val soundingId = idOf(unrelated, a)
        val longer = (0 until 8).map { track("y$it") }
        assertTrue("fixture: the new list reaches past the sounding entry's id", longer.size > soundingId)
        val cold = unrelated.coordinator.onEvent(QueueEvent.PlayQueue(longer, 0))
        assertTrue("fixture: a cold pick stops the session", cold.any { it is QueueCommand.StopSession })
        publishOnly(unrelated, cold)
        assertSame("fixture: the window is still open", a, unrelated.bridge.audibleTrack())
        val s = shown(unrelated)
        assertSame("an unrelated list: its start track", longer[0], s.currentTrack)
        assertEquals(0, s.currentIndex)
        assertSame(longer[1], s.nextTrack)
        assertNull(s.previousTrack)
        assertEquals(unrelated.coordinator.snapshot(), s)

        val same = plainWindow()
        val repick = same.coordinator.onEvent(QueueEvent.PlayQueue(listOf(z, a, b, c), 0))
        publishOnly(same, repick)
        assertSame("fixture: the window is still open", a, same.bridge.audibleTrack())
        val t = shown(same)
        assertSame("the same list picked again: its start track", z, t.currentTrack)
        assertEquals(0, t.currentIndex)
        assertSame(a, t.nextTrack)
        assertEquals(same.coordinator.snapshot(), t)
    }

    /** Pins that when the sounding entry is removed inside its window and a value-equal duplicate stays queued, the published snapshot is the raw one. */
    @Test
    fun `a removed sounding entry with a value-equal duplicate queued publishes the raw snapshot`() {
        val twin = track("a")
        val r = rig(listOf(z, a, b, c, twin), at = 1)
        push(r, b, commit(r, a, b))
        r.bridge.dispatchQueueEvent(QueueEvent.RemoveTrack(1))
        assertEquals("fixture: a left, its twin stayed", listOf(z, b, c, twin), r.manager.snapshot().tracks)
        assertFalse("fixture: the sounding instance is gone", r.manager.snapshot().tracks.any { it === a })
        assertSame("fixture: the window is still open", a, r.bridge.audibleTrack())
        val s = shown(r)
        assertSame("the raw current, not the duplicate", b, s.currentTrack)
        assertEquals(1, s.currentIndex)
        assertSame(c, s.nextTrack)
        assertSame(z, s.previousTrack)
        assertEquals(r.coordinator.snapshot(), s)
    }

    /** Pins that a held sounding id absent from the queue does not match the raw current by value: its removal is the committed-track removal. */
    @Test
    fun `a removal of the raw current whose sounding id left the queue is the committed-track removal`() {
        val twin = track("a")
        val r = rig(listOf(z, a, twin, c), at = 1)
        push(r, twin, commit(r, a, twin))
        assertSame("fixture: the pointer names the twin", twin, r.manager.currentTrack())
        val twinId = r.manager.currentEntryId()!!
        val cId = idOf(r, c)
        r.bridge.dispatchQueueEvent(QueueEvent.RemoveTrack(1))
        assertEquals("fixture: the sounding entry left, the twin is the raw current", listOf(z, twin, c), r.manager.snapshot().tracks)
        assertSame(twin, r.manager.currentTrack())
        val gen = r.coordinator.currentGeneration.get()

        val removeCommitted = QueueEventBridge::class.java.getDeclaredMethod("removeCommittedCurrentLocked", QueueEvent::class.java)
            .also { it.isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val commands = synchronized(r.bridge.queueLock) {
            removeCommitted.invoke(r.bridge, QueueEvent.RemoveTrackByEntryId(twinId)) as List<QueueCommand>?
        }
        assertNotNull("the committed-track removal took it", commands)
        assertFalse("the session is not stopped", commands!!.any { it is QueueCommand.StopSession })
        assertFalse("nothing is restarted", commands.any { it is QueueCommand.StartTrack })
        assertEquals("no navigation: the generation holds", gen, r.coordinator.currentGeneration.get())
        assertEquals("the record names the removed entry", twinId, withdrawnId(r))
        assertEquals("and its successor", cId, successorId(r))
        assertEquals(listOf(z, c), r.manager.snapshot().tracks)
        assertSame("the pointer is on the successor", c, r.manager.currentTrack())
    }

    // ---- Source pins for the seams the JVM cannot run ----

    /**
     * TA1 (what tested): Reads QueueEventBridge.kt and PlaybackEngine.kt as text and asserts: (a) the commit callback takes
     *   its record from `audibleFromAtCommit(pendingFromTrack, pendingFromEntryId)`, and writes it
     *   (`audibleFromUnpushed = audibleFrom`) after `queueCoordinator.commitDrainSwap(` with no `synchronized(queueLock)`
     *   opening between them, in the same hold that raises `pendingTransitionCount`; (b) `jumpToQueueIndex` keeps
     *   `cancelSpeculation()`'s result and passes it into the `QueueEvent.JumpTo(rawIndex, ...)` it dispatches; (c)
     *   `requestRegimeRebuild` calls `cancelSpeculation()` before `dispatchQueueEvent(QueueEvent.RestartCurrentAtPositionMs(`;
     *   (d) the boundary's posted act (`postWithdrawnCommitBoundary`) checks the generation, calls `cancelSpeculation()`
     *   and then dispatches `QueueEvent.WithdrawnCommitBoundary(fromTrack, successorEntryId, generation)`, the lines the
     *   removal tests replay, and the retired `CutToCurrentAtBoundary` is gone; (e) `applyBoundaryTransition` runs every
     *   stored display command through `executeQueueCommand` (the loop the fresh-snapshot test replays); (f) the
     *   PublishSnapshot arm publishes `synchronized(queueLock) { publishedSnapshotLocked() }`, not the carried snapshot.
     *   RE-CAST for the G1 fold (2026-11-05): (d) formerly named `postCutToCurrentAtBoundary` / `CutToCurrentAtBoundary`;
     *   (e) and (f) are new. LIMITS (declared): a text pin, not an ordering proof of the pacing thread; the commit
     *   closure needs the native session.
     *
     * TA2 (user-observable): Guards against the record being set a moment after the pointer moves (a command in that
     *   moment would cut the heard tail), against Jump to the heard track doing nothing in its last seconds, against a
     *   volume or equaliser rebuild jumping into the next track, and against a removed next track being followed by
     *   anything but the track after it, and against the screen showing a stale queue when the next track begins.
     *
     * TA3 (semantics): Preserves G1-a (one hold; Logis P1-3), G1-b, G1-c and G1-R of the campaign document, and I-ST-10.
     */
    @Test
    fun `the record is set in the advance's hold, jump carries the cancel's report, the rebuild cancels first`() {
        val root = generateSequence(File(System.getProperty("user.dir") ?: ".").absoluteFile) { it.parentFile }
            .flatMap { sequenceOf(File(it, "app/src/main/java/com/voxmachinaaudio/player"), File(it, "src/main/java/com/voxmachinaaudio/player")) }
            .first { it.isDirectory }
        fun text(rel: String) = File(root, rel).readText().replace("\r\n", "\n")
        val bridge = text("engine/queue/QueueEventBridge.kt")
        val engine = text("engine/PlaybackEngine.kt")

        val advanceAt = bridge.indexOf("queueCoordinator.commitDrainSwap(")
        assertTrue("(a) the commit's advance is found", advanceAt >= 0)
        val lockAt = bridge.lastIndexOf("synchronized(queueLock)", advanceAt)
        val decideAt = bridge.lastIndexOf("val audibleFrom = audibleFromAtCommit(pendingFromTrack, pendingFromEntryId)", advanceAt)
        assertTrue("(a) the record comes from the extracted predicate, just before the hold",
            decideAt >= 0 && decideAt < lockAt && lockAt - decideAt < 400)
        val recordAt = bridge.indexOf("$UNPUSHED_FROM = audibleFrom", advanceAt)
        assertTrue("(a) the record follows the advance", recordAt > advanceAt && recordAt - advanceAt < 1_000)
        assertEquals("(a) no new queueLock hold opens between the advance and the record",
            -1, bridge.substring(advanceAt, recordAt).indexOf("synchronized(queueLock)"))
        assertTrue("(a) the count is raised in the same hold",
            bridge.substring(advanceAt, recordAt).contains("pendingTransitionCount.incrementAndGet()"))

        val jump = bridge.substring(bridge.indexOf("fun jumpToQueueIndex(")).substringBefore("\n    }\n")
        val kept = Regex("""val (\w+) = cancelSpeculation\(\)""").find(jump)
        assertNotNull("(b) the tap keeps the cancel's report", kept)
        assertTrue("(b) the JumpTo carries the report",
            jump.contains("QueueEvent.JumpTo(rawIndex, ${kept!!.groupValues[1]})"))

        val rebuild = engine.substring(engine.indexOf("fun requestRegimeRebuild("))
            .substringBefore("dispatchQueueEvent(QueueEvent.RestartCurrentAtPositionMs(")
        assertTrue("(c) the rebuild cancels before it dispatches", rebuild.contains("cancelSpeculation()"))

        val posted = bridge.substring(bridge.indexOf("private fun postWithdrawnCommitBoundary(")).substringBefore("\n    }\n")
        val postedCheck = posted.indexOf("queueCoordinator.currentGeneration.get() != generation")
        val postedCancel = posted.indexOf("cancelSpeculation()")
        val postedCut = posted.indexOf("dispatchQueueEvent(QueueEvent.WithdrawnCommitBoundary(fromTrack, successorEntryId, generation))")
        assertTrue("(d) the posted act checks the generation, cancels, then dispatches the withdrawn boundary",
            postedCheck in 0 until postedCancel && postedCancel < postedCut)
        assertFalse("(d) the retired event is gone", bridge.contains("CutToCurrentAtBoundary"))

        val display = bridge.substring(bridge.indexOf("private fun applyBoundaryTransition(")).substringBefore("\n    }\n")
        assertTrue("(e) the boundary runs every stored display command through executeQueueCommand",
            Regex("""for \(cmd in pending\.displayCommands\) \{\s*executeQueueCommand\(cmd\)\s*\}""").containsMatchIn(display))
        assertTrue("(f) the publish arm rebuilds at publish time under the lock",
            bridge.contains("is QueueCommand.PublishSnapshot ->\n                diagnosticsPublisher.updateQueue(synchronized(queueLock) { publishedSnapshotLocked() })"))
    }

    private companion object {
        /** The bridge's commit-time audible-from flag for the commit-to-push stretch (an `AudibleFrom?`). */
        const val UNPUSHED_FROM = "audibleFromUnpushed"
    }
}
