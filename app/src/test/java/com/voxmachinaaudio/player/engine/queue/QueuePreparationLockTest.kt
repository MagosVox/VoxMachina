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

import com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackRequest
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import sun.misc.Unsafe
import java.util.concurrent.ConcurrentLinkedDeque
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * The engine-wide queue-ledger cures that the Rite of the Wide Measure made and the Second Coda declared and ratified
 * (W12, P-G): the `queueLock` wraps on `cancelSpeculation` and `handleBoundaryEvent`, the epoch-guarded rollback
 * helpers, and the adoption and cancellation epoch bumps. They are policy-agnostic: no Wide state is read here.
 * (Their commit-callback, boundary-placement and epoch-fence companions are witnessed through the real arm in
 * [CodaSeekProductionPathRigTest].) The armed-ownership ledger these cases once rode with is retired.
 * Real bridge methods over an Unsafe-allocated shell (no USB, no Android Context), the sibling TrueBoundary idiom.
 * Attestation standard: `Doctrine/test_attestation_charter.md`.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class QueuePreparationLockTest {
    private val unsafe = Unsafe::class.java.getDeclaredField("theUnsafe").let { it.isAccessible = true; it.get(null) as Unsafe }

    private fun rig(): QueueEventBridge {
        val bridge = unsafe.allocateInstance(QueueEventBridge::class.java) as QueueEventBridge
        fun field(name: String, value: Any) = QueueEventBridge::class.java.getDeclaredField(name).let {
            it.isAccessible = true; it.set(bridge, value)
        }
        field("passagePublishLock", Any())
        field("pendingTransitionCount", AtomicInteger(0))
        field("pendingTransitions", ConcurrentLinkedDeque<QueueEventBridge.PendingTransition>())
        field("cancellationEpoch", AtomicInteger(0))
        field("getActiveSession", { null })
        field("queueCoordinator", PlaybackQueueCoordinator(QueueManager(emptyList())))
        field("queueLock", Any())
        return bridge
    }

    /** A boundary at [epoch]; generation 1 is stale against the empty coordinator (generation 0), so resolving it takes
     *  the real discard path of `handleBoundaryEvent` without needing a USB session or a display publisher. */
    private fun boundary(name: String, epoch: Int) = QueueEventBridge.PendingTransition(
        generation = 1L, newTrackOffsetFrames = 0, newDurationFrames = 1, trackName = name,
        request = OneFilePlaybackRequest(uriString = "content://test/$name", displayName = name),
        sourceMetadata = null, fileDurationMs = null, fromTrack = null, epoch = epoch,
        displayCommands = emptyList(),
    )

    private fun lockOf(bridge: QueueEventBridge): Any =
        QueueEventBridge::class.java.getDeclaredField("queueLock").let { it.isAccessible = true; it.get(bridge) }

    private fun rollbackUnpushed(bridge: QueueEventBridge, epoch: Int) {
        // RE-CAST 2026-11-05 (Sounding Track G1 fold): the signature gained `toEntryId: Long?` (formerly `(epoch)`);
        // null names no withdrawn commit, so this lock test's behaviour is unchanged.
        QueueEventBridge::class.java.getDeclaredMethod("rollbackUnpushedBoundary", Int::class.javaPrimitiveType, java.lang.Long::class.java)
            .also { it.isAccessible = true }.invoke(bridge, epoch, null)
    }

    private fun rollbackMarked(bridge: QueueEventBridge, transition: QueueEventBridge.PendingTransition, epoch: Int) {
        QueueEventBridge::class.java.getDeclaredMethod(
            "rollbackMarkedBoundary", QueueEventBridge.PendingTransition::class.java, Int::class.javaPrimitiveType,
        ).also { it.isAccessible = true }.invoke(bridge, transition, epoch)
    }

    /** True once [thread] is parked waiting to enter a monitor the caller holds (or has already finished). */
    private fun awaitBlockedOrDone(thread: Thread): Thread.State {
        val deadline = System.nanoTime() + 3_000_000_000L
        while (System.nanoTime() < deadline) {
            val state = thread.state
            if (state == Thread.State.BLOCKED || state == Thread.State.TERMINATED) return state
            Thread.sleep(2)
        }
        return thread.state
    }

    /**
     * TA1: Holds the actual bridge ledger lock while an old-epoch pre-push or marker-failure rollback waits, cancels
     *   speculation or clears for session adoption, optionally reserves a new-epoch count, then lets the rollback
     *   execute. Requires zero to stay zero and the new count to stay one, for every combination.
     * TA2: Skipping or seeking while the next track's boundary is being prepared can never leave the queue believing a
     *   transition is pending (or "un-pending") that is not: the next gapless change still happens at the right moment and
     *   a seek is not wedged.
     * TA3: Second Coda W12 / P-G (ratified engine-wide cure): the epoch validation and the rollback decrement are one
     *   transaction with cancellation and session adoption; `PendingTransition` count has exactly one writer lock.
     */
    @Test fun cancelled_epoch_rollback_cannot_underflow_or_consume_a_new_epoch_reservation() {
        for (adoption in listOf(false, true)) for (marked in listOf(false, true)) for (reserveNew in listOf(false, true)) {
            val bridge = rig()
            bridge.pendingTransitionCount.set(1)
            val pushed = boundary("b", epoch = 0)
            if (marked) bridge.pendingTransitions.add(pushed)
            val lock = lockOf(bridge)
            val ready = CountDownLatch(1)
            var failure: Throwable? = null
            val rollback = Thread {
                ready.countDown()
                try {
                    if (marked) rollbackMarked(bridge, pushed, 0) else rollbackUnpushed(bridge, 0)
                } catch (error: Throwable) { failure = error }
            }
            synchronized(lock) {
                rollback.start()
                assertTrue(ready.await(1, TimeUnit.SECONDS))
                if (adoption) bridge.clearTransitionsForSessionAdoption() else bridge.cancelSpeculation()
                if (reserveNew) bridge.pendingTransitionCount.incrementAndGet()
            }
            rollback.join(1000)
            assertFalse("rollback completes", rollback.isAlive)
            assertNull(failure)
            assertEquals(
                "adoption=$adoption marked=$marked reserveNew=$reserveNew",
                if (reserveNew) 1 else 0, bridge.pendingTransitionCount.get(),
            )
        }
    }

    /**
     * TA1: Clears a real pending ledger (one counted, marked boundary) through the session-adoption door, reserves a new
     *   session's boundary at the new epoch, delivers the old session's late rollbacks and boundary event (old epoch),
     *   then resolves the new boundary; requires the new ledger to survive every old callback and then drain to zero.
     * TA2: Replacing the audio session (a DAC re-attach or a restart) never lets the previous session's late callbacks
     *   cancel, decrement or complete the new session's next-track change.
     * TA3: Second Coda W12 / P-G: the adoption epoch bump invalidates the old ledger; a stale-epoch callback is a no-op
     *   (the same underflow class the cancel bump closes).
     */
    @Test fun session_adoption_voids_the_old_ledger_and_late_old_callbacks_cannot_touch_the_new_one() {
        val bridge = rig()
        val old = boundary("old", epoch = 0)
        bridge.pendingTransitionCount.set(1)
        bridge.pendingTransitions.add(old)
        bridge.clearTransitionsForSessionAdoption()
        assertEquals(1, bridge.cancellationEpoch.get())
        assertTrue(bridge.pendingTransitions.isEmpty())
        assertEquals(0, bridge.pendingTransitionCount.get())

        val fresh = boundary("new", epoch = 1)
        bridge.pendingTransitionCount.set(1)
        bridge.pendingTransitions.add(fresh)
        rollbackUnpushed(bridge, 0)
        rollbackMarked(bridge, old, 0)
        bridge.handleBoundaryEvent(0)
        assertSame("the new boundary is untouched by the old session's callbacks", fresh, bridge.pendingTransitions.peekFirst())
        assertEquals(1, bridge.pendingTransitionCount.get())

        bridge.handleBoundaryEvent(1)
        assertTrue(bridge.pendingTransitions.isEmpty())
        assertEquals("the new boundary resolves exactly once", 0, bridge.pendingTransitionCount.get())
    }

    /**
     * TA1: Cancels speculation over a counted, marked boundary with the real `cancelSpeculation`, then delivers the old
     *   epoch's rollbacks and boundary event after a second boundary is counted at the new epoch.
     * TA2: Skipping, seeking or stopping while a transition is pending leaves the queue with no pending transition; a
     *   late callback from the cancelled change cannot underflow the count (which would wedge seeks) or complete the
     *   next change early.
     * TA3: Second Coda W12 / P-G: cancellation zeroes the ledger and bumps the epoch in one lock hold; stale-epoch
     *   callbacks are no-ops.
     */
    @Test fun cancellation_voids_the_old_ledger_and_late_rollbacks_cannot_underflow() {
        val bridge = rig()
        val old = boundary("old", epoch = 0)
        bridge.pendingTransitionCount.set(1)
        bridge.pendingTransitions.add(old)
        bridge.cancelSpeculation()
        assertEquals(1, bridge.cancellationEpoch.get())
        assertTrue(bridge.pendingTransitions.isEmpty())
        assertEquals(0, bridge.pendingTransitionCount.get())

        rollbackUnpushed(bridge, 0)
        rollbackMarked(bridge, old, 0)
        bridge.handleBoundaryEvent(0)
        assertEquals("no underflow from late old-epoch callbacks", 0, bridge.pendingTransitionCount.get())

        bridge.pendingTransitionCount.set(1)
        val fresh = boundary("fresh", epoch = 1)
        bridge.pendingTransitions.add(fresh)
        rollbackMarked(bridge, old, 0)
        assertSame(fresh, bridge.pendingTransitions.peekFirst())
        assertEquals(1, bridge.pendingTransitionCount.get())
    }

    /**
     * TA1: Holds the ledger lock on the test thread, starts a thread that delivers the real `handleBoundaryEvent`, and
     *   requires that thread to park on the lock (a lock-free reader would run straight through); then cancels speculation
     *   under the held lock (clearing the boundary and the count) and releases. Requires the boundary event to find the
     *   stale epoch and leave the count at exactly zero.
     * TA2: A track skip that races the audible instant of a gapless change cannot leave the queue with a negative pending
     *   count; seeks, the prewarm stay-latch guard and the loudness gain window all read that count.
     * TA3: Second Coda W12 / P-G: `handleBoundaryEvent` reads the epoch, polls the ledger and decrements the count in one
     *   `queueLock` hold, so a concurrent cancel can no longer interleave between the poll and the decrement.
     */
    @Test fun a_boundary_event_contends_for_the_ledger_lock_and_a_racing_cancel_leaves_no_negative_count() {
        val bridge = rig()
        bridge.pendingTransitionCount.set(1)
        bridge.pendingTransitions.add(boundary("b", epoch = 0))
        var failure: Throwable? = null
        val event = Thread { try { bridge.handleBoundaryEvent(0) } catch (t: Throwable) { failure = t } }
        synchronized(lockOf(bridge)) {
            event.start()
            assertEquals("the boundary event must wait for the ledger lock", Thread.State.BLOCKED, awaitBlockedOrDone(event))
            bridge.cancelSpeculation()
        }
        event.join(2000)
        assertFalse(event.isAlive)
        assertNull(failure)
        assertEquals("cancel won: nothing is pending and nothing underflowed", 0, bridge.pendingTransitionCount.get())
        assertTrue(bridge.pendingTransitions.isEmpty())
    }

    /**
     * TA1: Holds the ledger lock on the test thread, starts a thread that runs the real `cancelSpeculation`, and requires
     *   it to park on the lock; then, still under the lock, the test counts and marks a boundary (as a commit would), and
     *   releases. Requires the waiting cancel to clear that boundary and its count, not to have run ahead of it.
     * TA2: Skipping while a gapless change is being committed never leaves a phantom pending change that later fires an
     *   unrelated track-change event or display flourish.
     * TA3: Second Coda W12 / P-G: `cancelSpeculation` takes `queueLock`, so a boundary pushed by a commit is either wholly
     *   before the cancel (cleared) or wholly after it (voided by the epoch), never a ghost entry beside a zero count.
     */
    @Test fun cancel_speculation_contends_for_the_ledger_lock_and_clears_a_boundary_pushed_before_it() {
        val bridge = rig()
        var failure: Throwable? = null
        val cancel = Thread { try { bridge.cancelSpeculation() } catch (t: Throwable) { failure = t } }
        synchronized(lockOf(bridge)) {
            cancel.start()
            assertEquals("cancelSpeculation must wait for the ledger lock", Thread.State.BLOCKED, awaitBlockedOrDone(cancel))
            bridge.pendingTransitionCount.incrementAndGet()
            bridge.pendingTransitions.addLast(boundary("pushed-before-cancel", epoch = 0))
        }
        cancel.join(2000)
        assertFalse(cancel.isAlive)
        assertNull(failure)
        assertTrue("no ghost transition survives the cancel", bridge.pendingTransitions.isEmpty())
        assertEquals(0, bridge.pendingTransitionCount.get())
        assertEquals(1, bridge.cancellationEpoch.get())
    }
}
