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
 * The Passage's pointer return, made whole (Rite of the Woven Passage, G1c fold round 2; CII-9b): the commit-time
 * `passage` flag (with the Passage's fromTrack) is recorded at the commit under `queueLock` with the pending count's
 * increment; `audibleTrack()` is the Passage's fromTrack while the flag is set, else the queue's current track;
 * `cancelSpeculation` returns the pointer through `advanceTo(audibleTrack())` when the flag is set - including the
 * commit-to-push micro-window, the ledger still empty - and republishes the snapshot outside the lock; every
 * pending-clear site clears the flag. With the flag unset, everything is today's.
 *
 * RIG: the sibling [QueuePreparationLockTest] idiom - REAL bridge methods over an Unsafe-allocated shell (no USB, no
 * Context), a REAL [QueueManager] over [z, a, b, c], a REAL [PlaybackQueueCoordinator] over that manager and a REAL
 * [EngineDiagnosticsPublisher] (the snapshot's observable sink). DECLARED fakes (TA3): the allocated shell; the null
 * session seam (`getActiveSession` returns null, so no marker clear is reached). The commit is replayed by hand
 * ([commit]: advance the pointer, set the flag, count; the push is a separate step, so the micro-window exists):
 * where the flag is SET in production is pinned by the source test at the foot (the native placement cannot run on
 * the JVM). The micro-window flag is the bridge's private `audibleFromUnpushed`, set and read by reflection ([FLAG_FIELD]).
 * Rite of the Sounding Track G1 re-cast (2026-11-05): the flag is renamed (`passageUnpushedFrom` -> `audibleFromUnpushed`,
 * now an `AudibleFrom?`; `passageCommitted` -> `audibleFromCommit`) and WIDENED to every drain-swap commit with a
 * fromTrack ([audibleFromAtCommit], which [commit] now calls), so a plain gapless commit records A exactly as a Passage
 * does. The tests whose plain half asserted the retired Passage-only shape are re-cast and say so; the widening's own
 * proof is `QueueEventBridgeSoundingTrackTest`.
 * Attestation standard: `Doctrine/test_attestation_charter.md`.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class QueueEventBridgePassagePointerReturnTest {

    private val unsafe = Unsafe::class.java.getDeclaredField("theUnsafe").let { it.isAccessible = true; it.get(null) as Unsafe }

    private fun track(name: String) = OneFilePlaybackRequest(uriString = "content://test/$name", displayName = name)

    private class Rig(
        val bridge: QueueEventBridge,
        val manager: QueueManager,
        val coordinator: PlaybackQueueCoordinator,
        val publisher: EngineDiagnosticsPublisher,
        val z: OneFilePlaybackRequest,
        val a: OneFilePlaybackRequest,
        val b: OneFilePlaybackRequest,
        val c: OneFilePlaybackRequest,
    )

    /** Queue [Z, A, B, C], pointer on A (so A has a predecessor), a bridge whose seams are the real manager, coordinator and publisher. */
    private fun rig(shuffle: Boolean = false): Rig {
        val z = track("z"); val a = track("a"); val b = track("b"); val c = track("c")
        val manager = if (shuffle) {
            QueueManager(listOf(z, a, b, c), shuffleMode = ShuffleMode.ON, random = kotlin.random.Random(7))
        } else QueueManager(listOf(z, a, b, c)).also { check(it.advanceTo(a)) }
        val coordinator = PlaybackQueueCoordinator(manager)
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
        field("queueManager", manager)
        field("queueCoordinator", coordinator)
        field("queueLock", Any())
        field("diagnosticsPublisher", publisher)
        return Rig(bridge, manager, coordinator, publisher, z, a, b, c)
    }

    private fun unpushedField() =
        QueueEventBridge::class.java.getDeclaredField(FLAG_FIELD).also { it.isAccessible = true }

    /** The micro-window flag as the bridge holds it (read through the field, not through a resolver under test). */
    private fun unpushedFrom(r: Rig): OneFilePlaybackRequest? = (unpushedField().get(r.bridge) as QueueEventBridge.AudibleFrom?)?.track

    /** The commit-time flag in any of its two carriers: the unpushed field, or the oldest pending transition's copy. */
    private fun flagSet(r: Rig): Boolean = unpushedFrom(r) != null || r.bridge.pendingTransitions.any { it.audibleFromCommit }

    /**
     * What the §TR6(a) commit does under queueLock: advance the pointer to [to], count the pending transition, and
     * record the commit-time flag as the extracted production predicate decides (`audibleFromAtCommit([from], null)`:
     * Sounding Track G1-a records A for every commit with a fromTrack, Passage or plain; no entry id, so the return
     * maps A by identity as before). [passage] only labels the call site: the predicate takes no Passage input. The
     * transition is NOT pushed here (see [push]).
     */
    @Suppress("UNUSED_PARAMETER")
    private fun commit(r: Rig, to: OneFilePlaybackRequest, from: OneFilePlaybackRequest, passage: Boolean) {
        synchronized(r.bridge.queueLock) {
            assertTrue(r.manager.advanceTo(to))
            r.bridge.pendingTransitionCount.incrementAndGet()
            unpushedField().set(r.bridge, audibleFromAtCommit(from, null))
        }
    }

    /**
     * The §TR6(b) push `placeBoundary` makes under queueLock: the transition joins the ledger carrying the flag
     * (`audibleFromCommit`, true whenever [from] is known, as production's `audibleFrom != null`), and the unpushed
     * field is cleared in the same hold.
     */
    private fun push(
        r: Rig, to: OneFilePlaybackRequest, from: OneFilePlaybackRequest?, generation: Long = 1L,
        offset: Long = 0,
    ): QueueEventBridge.PendingTransition {
        val t = QueueEventBridge.PendingTransition(
            generation = generation, newTrackOffsetFrames = offset, newDurationFrames = 1, trackName = to.displayName,
            request = to, sourceMetadata = null, fileDurationMs = null, fromTrack = from, epoch = 0,
            displayCommands = emptyList(), audibleFromCommit = audibleFromAtCommit(from, null) != null,
        )
        synchronized(r.bridge.queueLock) {
            r.bridge.pendingTransitions.addLast(t)
            unpushedField().set(r.bridge, null)
        }
        return t
    }

    /**
     * TA1 (what tested): Queue [Z, A, B, C], pointer on A. A Passage commit (pointer to B, flag set, fromTrack A,
     *   count 1), then the transition is pushed; `audibleTrack()` reads A (by reference) while the pointer is on B.
     *   The real `cancelSpeculation` runs: the pointer is back on A (and `nextTrack` is B again), the ledger is
     *   empty with count 0 and the epoch bumped (today's cancel), the flag is clear, `audibleTrack()` now reads the
     *   pointer's track (A), and the published queue snapshot names A at index 1. The real coordinator then handles,
     *   in turn on fresh rigs: `RestartCurrentAtFrame(44100)` (the seek's second line) - StopSession then a
     *   StartTrack whose request is A at seekFrame 44100; `SkipNext` - the pointer reaches B; `SkipPrevious(0)` -
     *   the pointer reaches Z, A's predecessor (not A, which is what a pointer left on B would give);
     *   `SkipPrevious(10000)` - the pointer stays on A (restart). A stacked case (A to B, B to C) is not a lawful
     *   Passage state (a second Passage cannot arm inside the first's window, CII-4) and is not asserted.
     *
     * TA2 (user-observable): A listener who seeks, skips forward or goes back in the seconds after a crossfade was
     *   committed, while the old track is still the one heard, finds the command landing against the track they
     *   hear: the seek restarts it, next goes to the track that was about to begin, previous goes to the one before it.
     *
     * TA3 (semantics): Preserves CII-9b and the ruling "Commands inside the commit-to-ear window resolve against the
     *   audible track" (the resolver, the funnel). advanceTo is identity-first (SovereignCadence SC24), so the
     *   references matter. Fails if the return is absent, the flag is not cleared, the snapshot is not republished, or
     *   the pointer lands anywhere but A.
     */
    @Test
    fun `after a Passage commit a cancel returns the pointer to A and each command then resolves against A`() {
        val r = rig()
        commit(r, r.b, r.a, passage = true)
        push(r, r.b, r.a)
        assertSame("the pointer is on B after the commit", r.b, r.manager.currentTrack())
        assertTrue(flagSet(r))
        assertSame("the audible track is A while the flag is set", r.a, r.bridge.audibleTrack())
        r.bridge.cancelSpeculation()
        assertSame("pointer back on A", r.a, r.manager.currentTrack())
        assertSame("next is B again", r.b, r.manager.nextTrack())
        assertTrue(r.bridge.pendingTransitions.isEmpty())
        assertEquals(0, r.bridge.pendingTransitionCount.get())
        assertEquals(1, r.bridge.cancellationEpoch.get())
        assertFalse("the cancel clears the flag", flagSet(r))
        assertSame("with the flag clear the audible track is the pointer's", r.a, r.bridge.audibleTrack())
        val snap = r.publisher.diagnostics.value.queue
        assertNotNull("the snapshot was republished", snap)
        assertSame(r.a, snap!!.currentTrack)
        assertEquals(1, snap.currentIndex)

        val cmds = r.coordinator.onEvent(QueueEvent.RestartCurrentAtFrame(44_100L))
        assertTrue(cmds.any { it is QueueCommand.StopSession })
        val start = cmds.filterIsInstance<QueueCommand.StartTrack>().single()
        assertSame("the restart restarts A", r.a, start.request)
        assertEquals(44_100L, start.seekFrame)

        fun returned(): Rig = rig().also {
            commit(it, it.b, it.a, passage = true); push(it, it.b, it.a); it.bridge.cancelSpeculation()
        }
        val next = returned()
        next.coordinator.onEvent(QueueEvent.SkipNext)
        assertSame("next plays B", next.b, next.manager.currentTrack())
        val prev = returned()
        prev.coordinator.onEvent(QueueEvent.SkipPrevious(0L))
        assertSame("previous applies to A: its predecessor", prev.z, prev.manager.currentTrack())
        val prevLate = returned()
        prevLate.coordinator.onEvent(QueueEvent.SkipPrevious(10_000L))
        assertSame("previous late in A restarts A", prevLate.a, prevLate.manager.currentTrack())
    }

    /**
     * TA1 (what tested): The commit-to-push micro-window. A Passage commit (pointer to B, flag set, count 1) with
     *   NOTHING pushed yet (the ledger is empty): `audibleTrack()` reads A; the real `cancelSpeculation` returns the
     *   pointer to A, clears the flag, zeroes the count, bumps the epoch, and republishes the snapshot (A at index 1).
     *   RE-CAST (Rite of the Sounding Track G1-a, 2026-11-05; the retired contrast asserted a plain commit left the
     *   pointer on B): a plain gapless commit in the same window (pointer to B, count 1, nothing pushed) now records A
     *   too, so `audibleTrack()` reads A and the cancel returns the pointer to A, republishing A at index 1, exactly as
     *   the Passage does.
     *
     * TA2 (user-observable): A seek landing in the instant between a crossfaded or plain gapless change's commit and
     *   its registration still restarts the track being heard.
     *
     * TA3 (semantics): Preserves the lock's "recorded at the commit, under queueLock with the pending count's
     *   increment ... so the micro-window between the two is covered", and queue.L1 as the Sounding Track widens it to
     *   every drain-swap commit (I-ST-1). Fails if the return keys on the pushed transition (the first-round shape)
     *   instead of the commit-time flag, or if a plain commit's window leaves the pointer on B.
     */
    @Test
    fun `the commit-to-push micro-window returns the pointer on a Passage and on a plain gapless commit`() {
        val p = rig()
        commit(p, p.b, p.a, passage = true)
        assertTrue(p.bridge.pendingTransitions.isEmpty())
        assertEquals(1, p.bridge.pendingTransitionCount.get())
        assertSame(p.a, p.bridge.audibleTrack())
        p.bridge.cancelSpeculation()
        assertSame("micro-window: pointer back on A", p.a, p.manager.currentTrack())
        assertFalse(flagSet(p))
        assertEquals(0, p.bridge.pendingTransitionCount.get())
        assertEquals(1, p.bridge.cancellationEpoch.get())
        assertSame(p.a, p.publisher.diagnostics.value.queue!!.currentTrack)
        assertEquals(1, p.publisher.diagnostics.value.queue!!.currentIndex)

        val g = rig()
        commit(g, g.b, g.a, passage = false)
        assertTrue("plain: the commit records A", flagSet(g))
        assertSame("plain: the audible track is A", g.a, g.bridge.audibleTrack())
        assertTrue("plain: the cancel reports the return", g.bridge.cancelSpeculation())
        assertSame("plain micro-window: pointer back on A", g.a, g.manager.currentTrack())
        assertFalse(flagSet(g))
        assertEquals(1, g.publisher.diagnostics.value.queue!!.currentIndex)
        assertEquals(0, g.bridge.pendingTransitionCount.get())
        assertEquals(1, g.bridge.cancellationEpoch.get())
    }

    /**
     * TA1 (what tested): Zero-regression guard, every place the flag is unset: (1) RE-CAST (Rite of the Sounding
     *   Track G1-a, 2026-11-05; the retired case was a plain gapless commit, which now records A): a pushed transition
     *   to B whose commit named NO fromTrack (the predicate records nothing): `cancelSpeculation` leaves the pointer on
     *   B, reports no return, publishes no snapshot, and
     *   ledger, count and epoch behave as today (empty, 0, +1); the real coordinator's `RestartCurrentAtFrame`
     *   then restarts B (today's result) and `SkipPrevious(0)` goes to A; (2) an empty ledger with no flag: the
     *   pointer stays on A, nothing is published, no exception; (3) the flag set but its fromTrack REMOVED from the
     *   queue (A removed in the window): `cancelSpeculation` does not throw, `advanceTo` fails, the pointer stays on
     *   B (today's result, declared), no snapshot is published by the cancel, and the flag is cleared.
     *   The rig is built under no policy: nothing in the gate reads one, so the guard holds under every policy.
     *
     * TA2 (user-observable): Where nothing was sounding before the committed track, a seek or skip behaves exactly as
     *   it always did; if the heard track was removed from the queue meanwhile the app does not crash and does what it
     *   always did.
     *
     * TA3 (semantics): Preserves I-ST-3 (outside a recorded window, every command behaves as today), CII-9b ("A removed
     *   meanwhile gives today's result") and the lock's "if A was removed ... advanceTo fails and today's behaviour
     *   stands". Fails if the unset flag moves the pointer or publishes, or the removed track throws or leaves the flag
     *   stuck.
     */
    @Test
    fun `no flag leaves everything as today and a removed A gives today's result`() {
        /** A commit to B that names no fromTrack: the pointer advances and the count rises; the predicate records nothing. */
        fun unnamedCommit(r: Rig) {
            synchronized(r.bridge.queueLock) {
                assertTrue(r.manager.advanceTo(r.b))
                r.bridge.pendingTransitionCount.incrementAndGet()
                unpushedField().set(r.bridge, audibleFromAtCommit(null, null))
            }
            push(r, r.b, null)
        }
        val plain = rig()
        unnamedCommit(plain)
        assertFalse("no fromTrack: no flag", flagSet(plain))
        assertFalse("no return to report", plain.bridge.cancelSpeculation())
        assertSame("no fromTrack: pointer untouched", plain.b, plain.manager.currentTrack())
        assertNull("no fromTrack: no snapshot from the cancel", plain.publisher.diagnostics.value.queue)
        assertTrue(plain.bridge.pendingTransitions.isEmpty())
        assertEquals(0, plain.bridge.pendingTransitionCount.get())
        assertEquals(1, plain.bridge.cancellationEpoch.get())
        val restart = plain.coordinator.onEvent(QueueEvent.RestartCurrentAtFrame(500L))
        assertSame("no fromTrack: a seek restarts B, as today", plain.b, restart.filterIsInstance<QueueCommand.StartTrack>().single().request)
        val back = rig()
        unnamedCommit(back); back.bridge.cancelSpeculation()
        back.coordinator.onEvent(QueueEvent.SkipPrevious(0L))
        assertSame("no fromTrack: previous from B reaches A, as today", back.a, back.manager.currentTrack())

        val empty = rig()
        empty.bridge.cancelSpeculation()
        assertSame("empty: pointer untouched", empty.a, empty.manager.currentTrack())
        assertNull(empty.publisher.diagnostics.value.queue)
        assertEquals(1, empty.bridge.cancellationEpoch.get())

        val gone = rig()
        commit(gone, gone.b, gone.a, passage = true)
        push(gone, gone.b, gone.a)
        gone.manager.removeTrack(1) // A leaves the queue inside the window
        gone.bridge.cancelSpeculation()
        assertSame("A removed: pointer stays where the commit left it", gone.b, gone.manager.currentTrack())
        assertNull("A removed: no snapshot from the cancel", gone.publisher.diagnostics.value.queue)
        assertFalse("A removed: the flag does not stick", flagSet(gone))
        assertTrue(gone.bridge.pendingTransitions.isEmpty())
    }

    /**
     * TA1 (what tested): Shuffle ON (seeded). With the pointer on the shuffle's first entry X, records
     *   `nextTrack`, commits a Passage to it (flag, fromTrack X), cancels, and asserts the pointer is back on X by
     *   reference and `nextTrack` is the recorded one again (the shuffle position restored, not merely the index),
     *   and the snapshot names X.
     *
     * TA2 (user-observable): With shuffle on, a seek right after a crossfade was committed still lands in the track
     *   being heard, and the order of what plays next is unchanged.
     *
     * TA3 (semantics): Preserves the lock's "mapped ... by identity as QueueManager.advanceTo maps it ... under
     *   shuffle too" and queue Law Q8 (advanceTo re-pins the shuffle position). Fails if only the raw index is restored.
     */
    @Test
    fun `the return restores the shuffle position`() {
        val sh = rig(shuffle = true)
        val x = sh.manager.currentTrack()!!
        val nextBefore = sh.manager.nextTrack()!!
        commit(sh, nextBefore, x, passage = true)
        push(sh, nextBefore, x)
        assertSame(nextBefore, sh.manager.currentTrack())
        sh.bridge.cancelSpeculation()
        assertSame("shuffle: pointer back on X", x, sh.manager.currentTrack())
        assertSame("shuffle: the same next", nextBefore, sh.manager.nextTrack())
        assertSame(x, sh.publisher.diagnostics.value.queue!!.currentTrack)
    }

    /**
     * TA1 (what tested): Each pending-clear site clears the commit-time flag, driven for real where the JVM can
     *   reach it: with a Passage commit recorded (flag set, count 1), (1) `rollbackUnpushedBoundary(epoch, toEntryId)`
     *   (a count leaked by a throw before the push) with the matching epoch and no entry id (RE-CAST 2026-11-05: the
     *   signature gained `toEntryId` in the G1 fold; formerly the one-argument form); (2) `rollbackMarkedBoundary(transition, epoch)`
     *   for a pushed transition, matching epoch; (3) `clearTransitionsForSessionAdoption()`; (4) `cancelSpeculation()`
     *   (also in the other tests); (5) `handleBoundaryEvent(epoch)` consuming the pushed transition (the stale
     *   generation path, which discards the display phase after the poll). After each, the flag is clear and
     *   `audibleTrack()` reads the pointer's track (B). The rollbacks and the adoption do NOT move the pointer
     *   (only the cancel's funnel returns it): asserted on B. LIMITS (declared): the voided `placeBoundary` is a
     *   closure inside the native commit callback and cannot run on the JVM; it is pinned as text in the source test.
     *
     * TA2 (user-observable): After a crossfade's registration is rolled back, a session is replaced, or the track
     *   change lands, no later command is mistaken for one inside a window that has closed.
     *
     * TA3 (semantics): Preserves the lock's "cleared wherever the pending transition is cleared: rollbackUnpushed-
     *   Boundary, rollbackMarkedBoundary, clearTransitionsForSessionAdoption, cancelSpeculation, the boundary
     *   handler, and a voided placeBoundary". Fails if any site leaves the flag set (a stuck flag would return the
     *   pointer wrongly at the next unrelated cancel).
     */
    @Test
    fun `every pending-clear site clears the flag and none of them moves the pointer`() {
        fun armed(): Rig = rig().also { commit(it, it.b, it.a, passage = true) }
        fun assertCleared(label: String, r: Rig) {
            assertFalse("$label: flag cleared", flagSet(r))
            assertSame("$label: the audible track is the pointer's", r.b, r.bridge.audibleTrack())
            assertSame("$label: pointer not moved", r.b, r.manager.currentTrack())
        }

        val unpushed = armed()
        QueueEventBridge::class.java.getDeclaredMethod("rollbackUnpushedBoundary", Int::class.javaPrimitiveType, java.lang.Long::class.java)
            .also { it.isAccessible = true }.invoke(unpushed.bridge, 0, null)
        assertCleared("rollbackUnpushedBoundary", unpushed)
        assertEquals(0, unpushed.bridge.pendingTransitionCount.get())

        val marked = armed()
        val t = push(marked, marked.b, marked.a)
        QueueEventBridge::class.java.getDeclaredMethod("rollbackMarkedBoundary", QueueEventBridge.PendingTransition::class.java, Int::class.javaPrimitiveType)
            .also { it.isAccessible = true }.invoke(marked.bridge, t, 0)
        assertCleared("rollbackMarkedBoundary", marked)
        assertEquals(0, marked.bridge.pendingTransitionCount.get())

        val adopted = armed()
        push(adopted, adopted.b, adopted.a)
        adopted.bridge.clearTransitionsForSessionAdoption()
        assertCleared("clearTransitionsForSessionAdoption", adopted)
        assertTrue(adopted.bridge.pendingTransitions.isEmpty())

        val boundary = armed()
        push(boundary, boundary.b, boundary.a, generation = 99L) // != the coordinator's generation: the discard path
        boundary.bridge.handleBoundaryEvent(0)
        assertCleared("handleBoundaryEvent", boundary)
        assertTrue(boundary.bridge.pendingTransitions.isEmpty())
        assertEquals(0, boundary.bridge.pendingTransitionCount.get())
    }

    /**
     * TA1 (what tested): RE-CAST for the Rite of the Sounding Track G1 rename and widening (2026-11-05; the retired
     *   (b) named `passageCommitted = passageAtCommit`, the retired (d) named `audibleTrack()` in the cancel). Reads the
     *   main sources as text and asserts: (a) QueueEventBridge declares `audibleTrack()`
     *   and `audibleQueueIndex()`, and the commit-time flag `audibleFromUnpushed` is set to a non-null value in
     *   exactly one place, inside the commit callback's `synchronized(queueLock)` block that also increments
     *   `pendingTransitionCount`, and no other main file writes it; (b) `audibleFromCommit` is assigned in one place,
     *   `audibleFromCommit = audibleFrom != null` (the extracted predicate's commit-time result) in the placement's
     *   construction; the push clears `audibleFromUnpushed` in the same placement; (c) every one of the bridge's
     *   `cancellationEpoch.incrementAndGet()` sites (adoption, cancel, session-scoped reset) clears
     *   `audibleFromUnpushed` in the same block, and `rollbackUnpushedBoundary` clears it too; the removing sites
     *   (`rollbackMarkedBoundary`, the boundary handler) remove the transition that carries the copy; (d)
     *   `cancelSpeculation` reads the record through `audibleFromLocked()`, returns the pointer by
     *   `advanceToEntryId(` (else `advanceTo(`), and publishes after the epoch bump
     *   (outside the lock block); (e) SessionLifecycleManager's three readers each read `getAudibleQueueIndex()`
     *   and none still takes `queueSnap.currentIndex` raw; PlaybackEngine wires `audibleQueueIndex()` into the
     *   manager and `prepareUsbHandoff` (the fourth reader, declared a source pin: its engine rig cannot run on
     *   the JVM) uses it before `stopPlayback()`; (f) PlaybackEngine.seekTo calls `cancelSpeculation()` before
     *   `dispatchQueueEvent(QueueEvent.RestartCurrentAtFrame(`. LIMITS (declared): a text pin, not an ordering
     *   proof of the pacing thread; the native commit condition (host holding, armed entry id equals the committed
     *   entry's) and the voided `placeBoundary` (which needs no clear of its own: the cancel that voids it already
     *   cleared the flag) run only on the device/native path.
     *
     * TA2 (user-observable): Guards against the flag being set anywhere but the commit (the pointer would move back
     *   outside any commit window), a clear site that leaves it stuck, a recovery after a
     *   detach, crash or device flip resuming the wrong track, or the return being dropped from the seek path.
     *
     * TA3 (semantics): Preserves queue.L1 as widened by the Sounding Track G1-a (every drain-swap commit with a
     *   fromTrack carries the flag; CII-0's Passage-only scope is retired by that rite, which it does not bind), the
     *   commit-under-queueLock placement, the lock's clear sites, and the seek path's order (the cancel, which returns
     *   the pointer, runs before the restart reads it).
     */
    @Test
    fun `the flag is born at the commit, cleared at every clear site, and the readers name the resolver`() {
        val root = generateSequence(File(System.getProperty("user.dir") ?: ".").absoluteFile) { it.parentFile }
            .flatMap { sequenceOf(File(it, "app/src/main/java/com/voxmachinaaudio/player"), File(it, "src/main/java/com/voxmachinaaudio/player")) }
            .first { it.isDirectory }
        fun text(rel: String) = File(root, rel).readText().replace("\r\n", "\n")
        val bridge = text("engine/queue/QueueEventBridge.kt")
        val engine = text("engine/PlaybackEngine.kt")
        val slm = text("engine/session/SessionLifecycleManager.kt")
        fun body(src: String, header: String, until: String): String {
            val s = src.indexOf(header)
            assertTrue("header not found: $header", s >= 0)
            val e = src.indexOf(until, s + header.length)
            return src.substring(s, if (e < 0) src.length else e)
        }

        assertTrue("(a) audibleTrack declared", Regex("""fun audibleTrack\(\)""").containsMatchIn(bridge))
        assertTrue("(a) audibleQueueIndex declared", Regex("""fun audibleQueueIndex\(\)""").containsMatchIn(bridge))
        val sets = Regex("""\b$FLAG_FIELD\s*=\s*(?!null)\S""").findAll(bridge).toList()
        assertEquals("(a) the flag is set non-null in exactly one place", 1, sets.size)
        val setAt = sets.single().range.first
        val lockAt = bridge.lastIndexOf("synchronized(queueLock)", setAt)
        val incAt = bridge.indexOf("pendingTransitionCount.incrementAndGet()", lockAt)
        assertTrue("(a) set inside the commit's lock block, after the count increment",
            lockAt >= 0 && incAt in lockAt until setAt && setAt - lockAt < 1_500)
        File(root, "engine").walkTopDown().filter { it.isFile && it.extension == "kt" && it.name != "QueueEventBridge.kt" }.forEach {
            assertFalse("(a) ${it.name} must not name the flag", it.readText().contains(FLAG_FIELD))
        }

        assertEquals("(b) audibleFromCommit is assigned in one place", 1, Regex("""\baudibleFromCommit\s*=\s*\S""").findAll(bridge).count())
        val construction = bridge.indexOf("audibleFromCommit = audibleFrom != null")
        assertTrue("(b) from the commit-time capture", construction >= 0)
        assertTrue("(b) the push clears the unpushed field after the construction",
            bridge.indexOf("$FLAG_FIELD = null", construction).let { it > construction && it - construction < 2_500 })

        val epochSites = Regex("""cancellationEpoch\.incrementAndGet\(\)""").findAll(bridge).map { it.range.first }.toList()
        assertTrue("(c) the epoch-bump sites are found", epochSites.size >= 3)
        epochSites.forEach { at ->
            val window = bridge.substring(maxOf(0, at - 400), at + 40)
            // the commit callback's own read is `cancellationEpoch.get()`, not an increment; every increment must clear
            assertTrue("(c) the epoch bump at offset $at clears the flag in the same block", window.contains("$FLAG_FIELD = null"))
        }
        assertTrue("(c) rollbackUnpushedBoundary clears the flag",
            body(bridge, "private fun rollbackUnpushedBoundary", "private fun rollbackMarkedBoundary").contains("$FLAG_FIELD = null"))
        assertTrue("(c) the marked rollback removes the transition (the carrier)",
            body(bridge, "private fun rollbackMarkedBoundary", "internal fun handleBoundaryEvent").contains("pendingTransitions.remove(transition)"))
        assertTrue("(c) the boundary handler polls the transition (the carrier)",
            body(bridge, "internal fun handleBoundaryEvent", "internal fun applyBoundaryTransition").contains("pendingTransitions.pollFirst()"))

        val cancel = body(bridge, "internal fun cancelSpeculation", "private fun rollbackUnpushedBoundary")
        assertTrue("(d) returns the pointer through the resolver",
            cancel.contains("audibleFromLocked()") && cancel.contains("advanceToEntryId(") && cancel.contains("advanceTo("))
        assertTrue("(d) republishes the snapshot", cancel.contains("PublishSnapshot"))
        assertTrue("(d) the republish runs after the lock block (outside queueLock)",
            cancel.indexOf("executeQueueCommand(") > cancel.indexOf("cancellationEpoch.incrementAndGet()"))

        val readers = Regex("""getAudibleQueueIndex\(\)""").findAll(slm).count()
        assertEquals("(e) the three readers read the audible index", 3, readers)
        assertFalse("(e) no reader still takes the raw pointer index", slm.contains("queueIndex = queueSnap.currentIndex"))
        assertTrue("(e) the engine wires the resolver", engine.contains("getAudibleQueueIndex = { queueEventBridge.audibleQueueIndex() }"))
        val handoff = body(engine, "val flipBookmark: RecoveryBookmark?", "\n        stopPlayback()\n")
        assertTrue("(e) prepareUsbHandoff uses the resolver", handoff.contains("audibleQueueIndex()"))
        assertFalse("(e) prepareUsbHandoff no longer takes the raw pointer index", handoff.contains("queueIndex = queueSnap.currentIndex"))

        val seek = engine.substring(engine.indexOf("fun seekTo(trackRelativeFrames: Long)"))
            .substringBefore("activeSession?.seekTo(")
        val cancelAt = seek.indexOf("cancelSpeculation()")
        val restartAt = seek.indexOf("dispatchQueueEvent(QueueEvent.RestartCurrentAtFrame(")
        assertTrue("(f) seekTo cancels before it restarts", cancelAt in 0 until restartAt)
    }

    /**
     * TA1 (what tested): The bookmark readers' index source, `audibleQueueIndex()`, on the real bridge and manager.
     *   Flag set in the micro-window (pointer on B): A's raw index (1), not B's (2). Flag set with the transition
     *   pushed: the same. RE-CAST (Rite of the Sounding Track G1-a, 2026-11-05; the retired case read a plain gapless
     *   commit as flag-clear, index 2): a plain gapless commit now records A, so its index is A's too (1). Flag clear (a
     *   commit naming no fromTrack): the pointer's own index, i.e. today's
     *   `snapshot().currentIndex`. Flag set but A removed from the queue: the pointer's index (today's fallback),
     *   no throw. Duplicates: with A's equal twin earlier in the queue, the index is A's OWN position (identity),
     *   not the twin's.
     *
     * TA2 (user-observable): After a device detach or a crash inside a track's last seconds, once the next track is
     *   lined up (crossfaded or plain gapless), the recovery resumes the track that was being heard, not the one that
     *   had not yet begun; with nothing lined up it resumes where it always did.
     *
     * TA3 (semantics): Preserves CII-9b ("each of the four bookmark readers records A") and the lock's "mapped to
     *   its queue index by identity as QueueManager.advanceTo maps it". Fails if the reader keeps the pointer's
     *   index, a duplicate resolves to the twin, or a removed A throws.
     */
    @Test
    fun `audibleQueueIndex is A's own index while the flag is set and today's pointer index otherwise`() {
        val micro = rig()
        commit(micro, micro.b, micro.a, passage = true)
        assertEquals("micro-window: A's index", 1, micro.bridge.audibleQueueIndex())
        push(micro, micro.b, micro.a)
        assertEquals("pushed: A's index", 1, micro.bridge.audibleQueueIndex())

        val plain = rig()
        commit(plain, plain.b, plain.a, passage = false)
        assertEquals("plain: A's index, as on a Passage", 1, plain.bridge.audibleQueueIndex())

        val unnamed = rig()
        synchronized(unnamed.bridge.queueLock) {
            assertTrue(unnamed.manager.advanceTo(unnamed.b))
            unnamed.bridge.pendingTransitionCount.incrementAndGet()
            unpushedField().set(unnamed.bridge, audibleFromAtCommit(null, null))
        }
        assertEquals("no fromTrack: the pointer's index, today's", 2, unnamed.bridge.audibleQueueIndex())
        assertEquals(unnamed.manager.snapshot().currentIndex, unnamed.bridge.audibleQueueIndex())

        val gone = rig()
        commit(gone, gone.b, gone.a, passage = true)
        gone.manager.removeTrack(1)
        assertEquals("A removed: the pointer's index", gone.manager.snapshot().currentIndex, gone.bridge.audibleQueueIndex())

        // identity: an equal twin of A earlier in the queue must not capture the mapping
        val a1 = track("a"); val a2 = track("a"); val x = track("x"); val y = track("y")
        assertEquals(a1, a2)
        val manager = QueueManager(listOf(a1, x, a2, y))
        val twin = rig()
        val bridge = twin.bridge
        QueueEventBridge::class.java.getDeclaredField("queueManager").also { it.isAccessible = true }.set(bridge, manager)
        check(manager.advanceTo(a2)); check(manager.advanceTo(y))
        synchronized(bridge.queueLock) { unpushedField().set(bridge, audibleFromAtCommit(a2, null)) }
        assertEquals("a duplicate resolves to its own position", 2, bridge.audibleQueueIndex())
    }

    /** A session shell carrying only the Passage host (the seek gate's disposal touches nothing else of the session that this rig needs). */
    private fun sessionShell(host: com.voxmachinaaudio.player.engine.session.PassageHost): com.voxmachinaaudio.player.engine.session.PacedStreamingSession {
        val session = unsafe.allocateInstance(com.voxmachinaaudio.player.engine.session.PacedStreamingSession::class.java)
            as com.voxmachinaaudio.player.engine.session.PacedStreamingSession
        session.passageHost = host
        // allocateInstance runs no initializer: the Gliding Level G2 edge queue (disposePassage clears it) is set by hand.
        com.voxmachinaaudio.player.engine.session.PacedStreamingSession::class.java.getDeclaredField("passageEdges")
            .also { it.isAccessible = true }.set(session, com.voxmachinaaudio.player.engine.session.PassageEdgeQueue())
        return session
    }

    private fun invoke(session: Any, name: String): Any? {
        // Gliding Level G3: `disposePassage` gained `handOverHold` (defaulted, so a reflective call names it); the seek wrapper takes nothing.
        val m = session.javaClass.declaredMethods.first { it.name == name }
        m.isAccessible = true
        // Gliding Level G4: `disposePassage(handOverHold, outgoingSnapshot)` takes two (the snapshot defaulted null).
        return when (m.parameterCount) { 4 -> m.invoke(session, false, null, emptyList<Any>(), 0L); 2 -> m.invoke(session, false, null); 1 -> m.invoke(session, false); else -> m.invoke(session) }
    }

    /**
     * Commits B over A as a Passage (count 1, flag A), then RELEASEs the real host with the placement still deferred behind
     * A's lead; the deferred body REPLAYS the placement's ledger effect ([push]: the transition joins the ledger, the flag
     * clears). Returns the rig and a probe of whether the body ran.
     */
    private fun commitThenReleaseWithBodyPending(): Triple<Rig, com.voxmachinaaudio.player.engine.session.PassageSeam.HostRig, BooleanArray> {
        val r = rig()
        commit(r, r.b, r.a, passage = true)
        val host = com.voxmachinaaudio.player.engine.session.PassageSeam.newHost(2, 8_000)
        check(host.engage(700))
        host.feed(FloatArray(900 * 2) { 1f })
        val ran = BooleanArray(1)
        host.release { ran[0] = true; push(r, r.b, r.a) }
        host.feed(FloatArray(256 * 2) { 2f })   // half-serves the lead: the body is still waiting
        check(!ran[0] && host.deferredPending)
        return Triple(r, host, ran)
    }

    /**
     * TA1 (what tested): A Passage commit (pointer to B, count 1, flag A) and the host in RELEASE with the placement body
     *   still deferred. The seek gate's disposal (`PacedStreamingSession.disposePassageAtSeek`, reflection, over a session
     *   shell holding the real host) runs the body first: afterwards the ledger holds B's transition, `pendingTransitionCount`
     *   is 1 and `passageUnpushedFrom` is null, exactly as after a normal placement, and the host is IDLE with nothing
     *   pending. CONTROL on a fresh rig: the plain `disposePassage` (the other disposal sites) drops the body, leaving the
     *   count at 1 with an EMPTY ledger and the flag still set, which is the leak the seek gate cures.
     * TA2 (user-observable): Seeking in the instant a gapless or crossfaded change was committed strands no pending
     *   change: no raised count and no stale flag is left for a later skip, seek or label to read. DECLARED NARROWER CLAIM:
     *   this test does not claim the seek lands on the right track; the seek in that race routes B's pipeline to A's
     *   frame, a residue that predates fold 2 and is docketed. B's position after the seek is the next test.
     * TA3 (semantics; JVM, the placement body is a REPLAY of `placeBody`'s ledger effect, a DECLARED fake: the real body
     *   is a local lambda inside the commit callback and needs the native session; where it clears the flag is pinned in
     *   `the flag is born at the commit...`): queue.TR6 §SC23 (the epoch and the pending ledger are taken at the commit,
     *   so a body dropped after the commit strands the count). Fails if the seek gate stops running the deferred body.
     */
    @Test
    fun `a seek gate runs a deferred placement so the commit's count is pushed, not stranded`() {
        val (r, host, ran) = commitThenReleaseWithBodyPending()
        assertEquals(1, r.bridge.pendingTransitionCount.get())
        assertSame(r.a, unpushedFrom(r))
        invoke(sessionShell(host.host), "disposePassageAtSeek")
        assertTrue("the body ran", ran[0])
        assertEquals("the transition is on the ledger", 1, r.bridge.pendingTransitions.size)
        assertEquals("the commit's count stands, now owed by a pushed transition", 1, r.bridge.pendingTransitionCount.get())
        assertNull("the flag is cleared by the placement", unpushedFrom(r))
        assertEquals(com.voxmachinaaudio.player.engine.session.PassageSeam.St.IDLE, host.state)
        assertFalse(host.deferredPending)

        val (c, chost, cran) = commitThenReleaseWithBodyPending()
        invoke(sessionShell(chost.host), "disposePassage")
        assertFalse("control: the plain disposal drops the body", cran[0])
        assertTrue("control: nothing was pushed", c.bridge.pendingTransitions.isEmpty())
        assertEquals("control: the count is stranded at 1", 1, c.bridge.pendingTransitionCount.get())
        assertSame("control: the flag is still set", c.a, unpushedFrom(c))
    }

    /**
     * TA1 (what tested): The deferred body of a Passage RELEASE is run (a) by the seek gate (`disposePassageAtSeek`,
     *   reflection, session shell holding the real host) and (b) by the host's ordinary serving once A's lead is spent
     *   (`serveRelease`), each time recording what the body reads from `session.deferredRunsAtSeek`. The body REPLAYS the
     *   line of `placeBody` that picks the pushed transition's offset (`if (flag) currentTrackOffset else framesEmitted`,
     *   with the track offset 777 and `framesEmitted` 999 as fixed stand-ins). Asserts (a) the flag reads true inside the
     *   body and the pushed `newTrackOffsetFrames` is 777, the offset before the seek, not 999; (b) the flag reads false and
     *   the pushed offset is 999; (c) after (a) the flag is false again, also when the body throws.
     * TA2 (user-observable): After a seek that raced a track change, the new track's position reads p (the
     *   pre-seek track offset is kept, so the position derives to the seek's p) instead of the pre-seek write cursor, and an ordinary crossfade or gapless change is positioned
     *   exactly as before.
     * TA3 (semantics; JVM, the offset choice is a REPLAY, a DECLARED fake, because `placeBody` is a local lambda needing the
     *   native session; the line itself is source-pinned in PassageWiringPinTest): the Regent's 2026-11-05 ruling of fold 2,
     *   "Exact: reads p", on `campaign_rite_of_the_woven_passage` G2 A2. Fails if the seek gate stops raising the flag
     *   around the body, leaves it raised, or the control path sees it raised.
     */
    @Test
    fun `a body run by the seek gate sees the seek flag and every other run does not`() {
        val seamPkg = com.voxmachinaaudio.player.engine.session.PassageSeam
        /** A real host in RELEASE with [body] deferred behind A's lead, and a session shell holding it. */
        fun stage(body: () -> Unit): Pair<com.voxmachinaaudio.player.engine.session.PassageSeam.HostRig, com.voxmachinaaudio.player.engine.session.PacedStreamingSession> {
            val host = seamPkg.newHost(2, 8_000)
            check(host.engage(700))
            host.feed(FloatArray(900 * 2) { 1f })
            host.release(body)
            host.feed(FloatArray(256 * 2) { 2f })   // half-serves the lead: the body is still waiting
            return host to sessionShell(host.host)
        }

        // (a) the seek gate: the body sees the flag up and the replayed line picks the track offset
        val a = rig(); commit(a, a.b, a.a, passage = true)
        var seenA: Boolean? = null
        lateinit var sa: com.voxmachinaaudio.player.engine.session.PacedStreamingSession
        val (_, sessionA) = stage { seenA = sa.deferredRunsAtSeek; push(a, a.b, a.a, offset = if (seenA == true) 777L else 999L) }
        sa = sessionA
        assertFalse("the flag is down before the seek gate", sa.deferredRunsAtSeek)
        invoke(sa, "disposePassageAtSeek")
        assertEquals("the body saw the flag up", true, seenA)
        assertEquals("the pushed offset is the track offset, not framesEmitted", 777L, a.bridge.pendingTransitions.peekLast()!!.newTrackOffsetFrames)
        assertFalse("the flag is down after", sa.deferredRunsAtSeek)

        // (b) control: the host's own serving of the lead, then the body
        val c = rig(); commit(c, c.b, c.a, passage = true)
        var seenC: Boolean? = null
        lateinit var sc: com.voxmachinaaudio.player.engine.session.PacedStreamingSession
        val (hostC, sessionC) = stage { seenC = sc.deferredRunsAtSeek; push(c, c.b, c.a, offset = if (seenC == true) 777L else 999L) }
        sc = sessionC
        repeat(8) { hostC.serveLead(256) }
        assertEquals("the ordinary run saw the flag down", false, seenC)
        assertEquals("the ordinary run records framesEmitted", 999L, c.bridge.pendingTransitions.peekLast()!!.newTrackOffsetFrames)

        // (c) a body that throws still lowers the flag
        lateinit var st: com.voxmachinaaudio.player.engine.session.PacedStreamingSession
        var raised = false
        val (_, sessionT) = stage { raised = st.deferredRunsAtSeek; throw IllegalStateException("body fault") }
        st = sessionT
        try { invoke(st, "disposePassageAtSeek") } catch (_: java.lang.reflect.InvocationTargetException) {}
        assertTrue("the throwing body saw the flag up", raised)
        assertFalse("the flag is down after a throw", st.deferredRunsAtSeek)
    }

    /** A tail tick built from the bridge's LIVE count, as `SessionLifecycleManager` builds it (`getPendingTransitionCount()`). */
    private fun liveTick(r: Rig) = QueueEvent.PacingUpdate(
        framesEmitted = 400_000L, targetFrames = 480_000L, outputSampleRateHz = 48_000,
        pendingTransitionCount = r.bridge.pendingTransitionCount.get(),
    )

    /**
     * TA1 (what tested): Queue [Z, A, B, C], pointer on A. The commit callback's causal order is replayed: under `queueLock`
     *   the REAL coordinator's `commitDrainSwap(A, B)` (the pointer to B), then the count's increment. The pointer is on B and
     *   the live count is 1. A `PacingUpdate` built from that live count is fed to the coordinator: BeginPrewarm names C (the
     *   queue's next, by reference). Then the Passage case (fresh rig): a Passage commit (pointer B, count 1, flag A), the
     *   tail tick from the live count prewarms C as well, the same entry `nextTrack` names.
     *
     * TA2 (user-observable): After a gapless or crossfaded change the track that is prepared next is the one after the track
     *   now playing, so a short track never causes the one after it to be skipped.
     *
     * TA3 (semantics; DECLARED fake: the commit callback is a closure inside the native session path and cannot run on the
     *   JVM, so the pointer move and the increment are replayed in its order from the commit hold of `QueueEventBridge.buildDrainSwapCommit`, ~:4548-4563; the
     *   coordinator, manager and bridge count are real): Preserves Rite of the Kept Sequence I1 and queue.TR6(a) (the pointer
     *   advances no later than the count; a count above zero means the pointer is on the committed track). Fails if the
     *   lookahead is offset by the count (it would name nothing here, then a skipped entry).
     */
    @Test
    fun `after a plain commit the live count is 1 with the pointer on B and the prewarm names C`() {
        val plain = rig()
        synchronized(plain.bridge.queueLock) {
            plain.coordinator.commitDrainSwap(plain.a, plain.b, plain.coordinator.currentGeneration.get())
            plain.bridge.pendingTransitionCount.incrementAndGet()
        }
        assertSame(plain.b, plain.manager.currentTrack())
        assertEquals(1, plain.bridge.pendingTransitionCount.get())
        // DISCRIMINATION: the retired `peekTrack(count + 1)` from B names nothing (past C); the peek in force names C.
        assertNull("the retired offset would find nothing", plain.manager.peekTrack(plain.bridge.pendingTransitionCount.get() + 1))
        assertSame("the in-force peek names C", plain.c, plain.manager.peekTrack(1))
        val named = plain.coordinator.onEvent(liveTick(plain)).filterIsInstance<QueueCommand.BeginPrewarm>().single()
        assertSame("the prewarm names C", plain.c, named.request)

        val passage = rig()
        commit(passage, passage.b, passage.a, passage = true)
        assertEquals(1, passage.bridge.pendingTransitionCount.get())
        val passageNamed = passage.coordinator.onEvent(liveTick(passage)).filterIsInstance<QueueCommand.BeginPrewarm>().single()
        assertSame("the Passage case prewarms C", passage.c, passageNamed.request)
        assertSame("the same entry nextTrack names", passage.manager.nextTrack(), passageNamed.request)
    }

    private companion object {
        /** The bridge's commit-time audible-from flag for the micro-window: a nullable `AudibleFrom` (the commit's fromTrack). */
        const val FLAG_FIELD = "audibleFromUnpushed"
    }
}
