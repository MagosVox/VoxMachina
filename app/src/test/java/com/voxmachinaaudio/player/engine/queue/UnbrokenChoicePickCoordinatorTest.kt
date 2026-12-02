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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Unbroken Choice, G1 (`memory/completed/campaign_rite_of_the_unbroken_choice.md` section 6 G1.3 and G1.6
 * tests 2, 3, 6; invariants I-UC-1, I-UC-2, I-UC-3, I-UC-6, I-UC-8): the COORDINATOR half. A `PlayQueue(continuous = true)`
 * on a live session replaces the queue and cuts by T14 with no `StopSession`.
 *
 * RIG: the real [PlaybackQueueCoordinator] over a real [QueueManager], plain JVM. The live session is made by a prior
 * non-continuous `PlayQueue` (which sets the coordinator's session flag, as production does). DECLARED fakes (TA3): none.
 * The bridge half (discriminator, stamp, staged-swap withdrawal) is in [QueueEventBridgeUnbrokenChoiceTest].
 * Attestation standard: `Doctrine/test_attestation_charter.md`.
 */
class UnbrokenChoicePickCoordinatorTest {

    private fun req(name: String, id: Long = 0L) =
        OneFilePlaybackRequest(id = id, uriString = "content://test/$name", displayName = name)

    private fun list(vararg names: String) = names.mapIndexed { i, n -> req(n, i + 1L) }

    private class Live(val coordinator: PlaybackQueueCoordinator, val old: List<OneFilePlaybackRequest>, val oldCurrent: OneFilePlaybackRequest)

    /** A coordinator with a live session over [old] = [a, b, c] with the pointer on b (raw 1). */
    private fun live(shuffle: ShuffleMode = ShuffleMode.OFF): Live {
        val old = list("a", "b", "c")
        val manager = QueueManager(emptyList(), shuffleMode = shuffle)
        val c = PlaybackQueueCoordinator(manager)
        c.onEvent(QueueEvent.PlayQueue(old, 1))
        return Live(c, old, old[1])
    }

    private fun pick(l: Live, tracks: List<OneFilePlaybackRequest>, start: Int, continuous: Boolean = true) =
        l.coordinator.onEvent(QueueEvent.PlayQueue(tracks, start, continuous))

    private fun cut(cmds: List<QueueCommand>) = cmds.filterIsInstance<QueueCommand.ImmediateCutSwap>().single()

    /**
     * TA1 (what tested): Live session over [a, b, c] with the pointer on b. A continuous PlayQueue of [x, y, z] at index 2
     *   is processed. The single ImmediateCutSwap's `fromTrack` is the old queue's current track b (by reference, read
     *   before the load replaced the queue) and its `toTrack` is z.
     * TA2 (user-observable): Picking a song while one plays fades out of the song that was sounding (the skip fade needs
     *   that song named as the one being left) and into the picked song, rather than naming the wrong outgoing song.
     * TA3 (semantics): I-UC-2 and G1.3 step 1 (`fromTrack` captured before `loadTracks`); queue.T14 (the cut names the
     *   audible track as its source). Fails if `fromTrack` is read after the load (it would be z) or is null.
     */
    @Test
    fun `a continuous pick names the pre-load current track as the cut's source and the picked track as its target`() {
        val l = live()
        val new = list("x", "y", "z")
        val c = cut(pick(l, new, 2))
        assertSame("from is the old queue's current track", l.oldCurrent, c.fromTrack)
        assertSame("to is the picked track", new[2], c.toTrack)
    }

    /**
     * TA1 (what tested): The same continuous pick bumps `currentGeneration` by exactly one, and the ImmediateCutSwap
     *   carries that new generation.
     * TA2 (user-observable): A pick cuts once and cleanly; no leftover earlier-generation work can later cut again or
     *   stop the new song.
     * TA3 (semantics): Law S2 (every navigation bumps the generation once) and I-UC-6 (exactly one bump). Fails if the
     *   continuous branch bumps twice or not at all, or stamps the cut with the stale generation.
     */
    @Test
    fun `a continuous pick bumps the generation exactly once and the cut carries it`() {
        val l = live()
        val before = l.coordinator.currentGeneration.get()
        val c = cut(pick(l, list("x", "y", "z"), 0))
        assertEquals(before + 1, l.coordinator.currentGeneration.get())
        assertEquals(before + 1, c.generation)
    }

    /**
     * TA1 (what tested): The continuous pick's command list holds no StopSession and no StartTrack.
     * TA2 (user-observable): The audio device is never stopped and restarted on a pick: no cold-start gap.
     * TA3 (semantics): I-UC-2 and queue.T14 (transport-continuous cut); G1.3 step 2 ("no StopSession"). Fails if the
     *   cold-start commands are emitted on the continuous path.
     */
    @Test
    fun `a continuous pick emits no StopSession and no StartTrack`() {
        val l = live()
        val cmds = pick(l, list("x", "y"), 1)
        assertFalse(cmds.any { it is QueueCommand.StopSession })
        assertFalse(cmds.any { it is QueueCommand.StartTrack })
    }

    /**
     * TA1 (what tested): The continuous pick's own command list holds an ImmediateCutSwap and NO PublishSnapshot at all
     *   (so none precedes the cut), as the sibling skip's list is (control: `SkipNext` on a live session also carries the
     *   cut and no PublishSnapshot).
     * TA2 (user-observable): Nothing in the pick's own step changes what the screen shows; the old queue stays displayed
     *   until the cut lands. (Only the absence of the command is proved here; what the bridge then publishes is proved in
     *   QueueEventBridgeUnbrokenChoiceTest.)
     * TA3 (semantics): G1.3 step 7 as amended at the re-cure (the pick defers its snapshot to the cut, as
     *   `handleSkipNext` does) and I-UC-10. Fails if the continuous branch publishes before the cut.
     */
    @Test
    fun `a continuous pick publishes no snapshot before the cut`() {
        val l = live()
        val cmds = pick(l, list("x", "y", "z"), 2)
        assertNotNull("the cut is present", cmds.filterIsInstance<QueueCommand.ImmediateCutSwap>().singleOrNull())
        assertFalse("no snapshot is published by the pick", cmds.any { it is QueueCommand.PublishSnapshot })
        val skip = live().coordinator.onEvent(QueueEvent.SkipNext)
        assertNotNull("control: the skip cuts", skip.filterIsInstance<QueueCommand.ImmediateCutSwap>().singleOrNull())
        assertFalse("control: the skip publishes nothing either", skip.any { it is QueueCommand.PublishSnapshot })
    }

    /**
     * TA1 (what tested): After the pick, the cut's commit (`commitImmediateCut(from, to, generation)`) returns a
     *   PublishSnapshot whose snapshot is the NEW queue: size 3, current index 2, current track z, three display entries,
     *   and a current display index that lies inside them.
     * TA2 (user-observable): Only the coordinator's command is proved: when the cut lands, the queue state handed out
     *   for display is the picked queue with the picked song current. That the screen shows it is the bridge test's claim.
     * TA3 (semantics): G1.3 step 7 as amended (`commitImmediateCut` publishes the new queue) and I-UC-10 (B and the new
     *   queue are published together when the cut lands, as on a skip). Fails if the commit does not publish or publishes
     *   the old queue.
     */
    @Test
    fun `the cut's commit publishes the new queue with the picked track current`() {
        val l = live()
        val new = list("x", "y", "z")
        val c = cut(pick(l, new, 2))
        val landed = l.coordinator.commitImmediateCut(c.fromTrack, c.toTrack, c.generation)
        val snap = landed.filterIsInstance<QueueCommand.PublishSnapshot>().single().snapshot
        assertEquals(3, snap.queueSize)
        assertEquals(2, snap.currentIndex)
        assertSame(new[2], snap.currentTrack)
        assertEquals(3, snap.displayOrder.size)
        assertTrue(snap.currentDisplayIndex in snap.displayOrder.indices)
    }

    /**
     * TA1 (what tested): After a continuous pick, `isImmediateCutPending` is true; then the bridge's own completion call
     *   `clearImmediateCutPending(generation)` with the cut's generation clears it (no flag left pinned).
     * TA2 (user-observable): While the cut builds, the song cannot also auto-advance by itself (no double change), and
     *   once the cut finishes the player advances naturally again at the song's end.
     * TA3 (semantics): I-UC-6 (the `_immediateCutPending` discipline) and queue.T14 Gate 1d. Fails if the flag is not
     *   raised on emission, or cannot be cleared by the cut's generation.
     */
    @Test
    fun `a continuous pick raises the immediate-cut flag and the cut's generation clears it`() {
        val l = live()
        val c = cut(pick(l, list("x", "y"), 0))
        assertTrue(l.coordinator.isImmediateCutPending)
        l.coordinator.clearImmediateCutPending(c.generation)
        assertFalse(l.coordinator.isImmediateCutPending)
    }

    /**
     * TA1 (what tested): Continuous PlayQueue with an EMPTY list on a live session: the commands hold a StopSession, no
     *   ImmediateCutSwap and no StartTrack, the flag is not raised, and the generation moved once.
     * TA2 (user-observable): Choosing an empty selection stops playback; the old song does not play on over an empty
     *   queue.
     * TA3 (semantics): G1.3 step 6 and Juris P1-3 (`toTrack == null` takes today's tail with StopSession); I-UC-6.
     *   Fails if the old session is left running or a cut to nothing is emitted.
     */
    @Test
    fun `a continuous pick of an empty list stops the session as today`() {
        val l = live()
        val before = l.coordinator.currentGeneration.get()
        val cmds = pick(l, emptyList(), 0)
        assertTrue(cmds.any { it is QueueCommand.StopSession })
        assertFalse(cmds.any { it is QueueCommand.ImmediateCutSwap })
        assertFalse(cmds.any { it is QueueCommand.StartTrack })
        assertFalse(l.coordinator.isImmediateCutPending)
        assertEquals(before + 1, l.coordinator.currentGeneration.get())
    }

    /**
     * TA1 (what tested): Picking the track that is sounding, as a new list holding the same file (same URI, new request
     *   object) at the start index, on a live session with `continuous = true`: an ImmediateCutSwap is emitted from the
     *   old current to the new request, and both name the same URI. Nothing short-circuits it.
     * TA2 (user-observable): Tapping the song that is playing crossfades into its own restart from the top, as the
     *   Regent ruled, instead of doing nothing or a hard restart.
     * TA3 (semantics): I-UC-8 and G1.4 (no same-index short-circuit; the jump's rail rule is not copied). Fails if the
     *   coordinator drops the cut for an equal from/to.
     */
    @Test
    fun `picking the sounding track again still emits the cut to its own restart`() {
        val l = live()
        val again = listOf(req("b", 2L), req("c", 3L))   // "b" is the sounding track's file; a new request object
        val c = cut(pick(l, again, 0))
        assertSame(l.oldCurrent, c.fromTrack)
        assertSame(again[0], c.toTrack)
        assertEquals(l.oldCurrent.uriString, c.toTrack.uriString)
    }

    /**
     * TA1 (what tested): With ShuffleMode ON on the coordinator's manager, for a 20-track list ("shuffle all") and every
     *   start index in {0, 7, 19}, the continuous pick's cut `toTrack` is the list's element at that start index (the
     *   element the bridge's skip-fade decision names as the target: `tracks[startIndex]`), and the queue's current
     *   track after the load is the same element.
     * TA2 (user-observable): Shuffle all fades into the song that actually starts, never into a different one than the
     *   fade was sized for.
     * TA3 (semantics): I-UC-4 (the skip fade engages for the same target as the cut) and D1 (`loadTracks` re-shuffles
     *   under ShuffleMode ON but keeps the chosen start current). Fails if shuffling moves the cut's target off
     *   `tracks[startIndex]`.
     */
    @Test
    fun `under shuffle the cut's target is the list element at the start index`() {
        for (start in listOf(0, 7, 19)) {
            val l = live(ShuffleMode.ON)
            val new = (0 until 20).map { req("t$it", 100L + it) }
            val c = cut(pick(l, new, start))
            assertSame("start=$start", new[start], c.toTrack)
            assertSame("start=$start: the queue's current agrees", new[start], l.coordinator.snapshot().currentTrack)
        }
    }

    /**
     * TA1 (what tested): Controls. (a) A NON-continuous PlayQueue on a live session emits StopSession then StartTrack,
     *   no ImmediateCutSwap, and leaves the flag clear. (b) A continuous PlayQueue with NO live session (first play)
     *   emits StartTrack and no ImmediateCutSwap and no StopSession.
     * TA2 (user-observable): Every pick the cut-over does not claim (first play, other policies, paused) is the same
     *   cold start as before the rite.
     * TA3 (semantics): I-UC-3 (every refused pick behaves as today) and G1.3 ("Otherwise: today's path"); the
     *   `continuous && sessionActive` conjunct. Fails if the default path changed or `continuous` alone cuts.
     */
    @Test
    fun `without continuous or without a live session the pick is today's cold start`() {
        val l = live()
        val cmds = pick(l, list("x", "y"), 0, continuous = false)
        val stop = cmds.indexOfFirst { it is QueueCommand.StopSession }
        val start = cmds.indexOfFirst { it is QueueCommand.StartTrack }
        assertTrue(stop >= 0 && start > stop)
        assertFalse(cmds.any { it is QueueCommand.ImmediateCutSwap })
        assertFalse(l.coordinator.isImmediateCutPending)

        val fresh = PlaybackQueueCoordinator(QueueManager(emptyList()))
        val first = fresh.onEvent(QueueEvent.PlayQueue(list("x", "y"), 0, continuous = true))
        assertNotNull(first.filterIsInstance<QueueCommand.StartTrack>().singleOrNull())
        assertFalse(first.any { it is QueueCommand.ImmediateCutSwap })
        assertFalse(first.any { it is QueueCommand.StopSession })
    }

    /**
     * TA1 (what tested): A continuous PlayQueue carrying `fromOverride` = r, a track that is NOT in the queue (it was
     *   removed from the rail inside its window, so the pointer holds the committed b), emits an ImmediateCutSwap whose
     *   `fromTrack` is r, not the queue's current b. With a null override `fromTrack` is the current track (control).
     * TA2 (user-observable): Removing the playing song and then picking another still closes the song that was heard,
     *   and never credits the not-yet-heard one.
     * TA3 (semantics): Cure pass (b) and I-ST-4 (a command in the commit window carries fromTrack = the audible track);
     *   I-UC-2 (the cut's source is the track the jump would name). Fails if the override is ignored.
     */
    @Test
    fun `fromOverride names the cut's source when the sounding track has left the queue`() {
        val l = live()
        val gone = req("gone", 99L)
        val cmds = l.coordinator.onEvent(QueueEvent.PlayQueue(list("x", "y"), 0, continuous = true, fromOverride = gone))
        assertSame(gone, cut(cmds).fromTrack)
        val l2 = live()
        assertSame(l2.oldCurrent, cut(pick(l2, list("x", "y"), 0)).fromTrack)
    }

    /**
     * TA1 (what tested): Pick, then the bridge's landing: `commitImmediateCut(from, to, gen)` on the REPLACED queue, where
     *   the new list holds two value-equal but distinct requests at indexes 0 and 1 and the pick is index 1. After the
     *   commit: no StopSession, the pointer is on the picked instance (index 1, `advanceTo` by identity, not the first
     *   equal one), the transition event names from = the old current and to = the picked instance, the event precedes
     *   the publish, and the session is still live (a following skip emits a cut, not a start).
     * TA2 (user-observable): Picking the second of two identical entries lands on that entry (the queue's position
     *   marker and the next song are right), and the player keeps running.
     * TA3 (semantics): Scrutator P1-2 and queue.T14 / SC24 (commit advances by identity; D3: event before snapshot);
     *   I-UC-6. Fails if the commit re-points to the first equal entry, voids the cut, or drops the session.
     */
    @Test
    fun `landing a pick advances by identity to the picked duplicate and keeps the session`() {
        val l = live()
        val d1 = req("dup", 7L); val d2 = req("dup", 7L); val tail = req("tail", 8L)
        assertEquals("fixture: value-equal, distinct", d1, d2)
        val c = cut(pick(l, listOf(d1, d2, tail), 1))
        val landed = l.coordinator.commitImmediateCut(c.fromTrack, c.toTrack, c.generation)
        assertFalse(landed.any { it is QueueCommand.StopSession })
        assertEquals(1, l.coordinator.snapshot().currentIndex)
        assertSame(d2, l.coordinator.snapshot().currentTrack)
        val event = landed.filterIsInstance<QueueCommand.EmitTransitionEvent>().single().event
        assertSame(l.oldCurrent, event.fromTrack)
        assertSame(d2, event.toTrack)
        assertTrue("the event precedes the publish", landed.indexOfFirst { it is QueueCommand.EmitTransitionEvent } < landed.indexOfFirst { it is QueueCommand.PublishSnapshot })
        l.coordinator.clearImmediateCutPending(c.generation)
        assertNotNull("still live: a skip cuts", l.coordinator.onEvent(QueueEvent.SkipNext).filterIsInstance<QueueCommand.ImmediateCutSwap>().singleOrNull())
    }

    /**
     * TA1 (what tested): Pick of the sounding file again (a new request, value-equal to the old current), then the landing:
     *   the commit finds the new request by identity, the pointer is index 0 on it, no StopSession, and from and to name
     *   the same URI in the event.
     * TA2 (user-observable): Tapping the song that is playing restarts it cleanly and the queue shows it as current.
     * TA3 (semantics): I-UC-8 and Scrutator P1-2 (the same-file case through the landing). Fails if the landing voids
     *   the cut for an equal from/to.
     */
    @Test
    fun `landing a pick of the sounding file again points at the new request`() {
        val l = live()
        val again = listOf(req("b", 2L), req("c", 3L))
        val c = cut(pick(l, again, 0))
        val landed = l.coordinator.commitImmediateCut(c.fromTrack, c.toTrack, c.generation)
        assertFalse(landed.any { it is QueueCommand.StopSession })
        assertSame(again[0], l.coordinator.snapshot().currentTrack)
        assertEquals(0, l.coordinator.snapshot().currentIndex)
        val event = landed.filterIsInstance<QueueCommand.EmitTransitionEvent>().single().event
        assertEquals(event.fromTrack!!.uriString, event.toTrack.uriString)
    }

    /**
     * TA1 (what tested): Pick, then a stale T14 from BEFORE the pick completes (its clear carries the old generation):
     *   the pick's flag stays raised. Then the pick's own cold fall-through clear (`rearmPrewarm` and
     *   `clearImmediateCutPending(pick generation)`) lowers it, and the pick's queue is still the current queue.
     * TA2 (user-observable): An older cut finishing late cannot unlock the player's own end-of-song advance in the middle
     *   of the pick's cut, and a failed cut hands the player back to normal advancing.
     * TA3 (semantics): I-UC-6 and queue.T14 Gate 1d (the clear is guarded by the caller's generation); the cold
     *   fall-through leg of Scrutator P1-2. Fails if a stale clear lowers the flag or the fall-through leaves it pinned.
     */
    @Test
    fun `a stale clear cannot lower the pick's flag and the fall-through clear does`() {
        val l = live()
        val before = l.coordinator.currentGeneration.get()
        val c = cut(pick(l, list("x", "y"), 0))
        l.coordinator.clearImmediateCutPending(before)
        assertTrue("stale clear is a no-op", l.coordinator.isImmediateCutPending)
        l.coordinator.rearmPrewarm()
        l.coordinator.clearImmediateCutPending(c.generation)
        assertFalse(l.coordinator.isImmediateCutPending)
        assertEquals(2, l.coordinator.snapshot().queueSize)
    }
}
