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
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Unbroken Choice, G2 (`memory/completed/campaign_rite_of_the_unbroken_choice.md` section 6 G2.2 and G2.4;
 * invariants I-UC-3, I-UC-6, I-UC-7, I-UC-10): the COORDINATOR half. A `RemoveTrack` / `RemoveTrackByEntryId` with
 * `continuous = true` of the current track on a live session cuts by T14 to the track the removal makes current, with
 * no `StopSession` and no snapshot published before the cut.
 *
 * RIG: the real [PlaybackQueueCoordinator] over a real [QueueManager], plain JVM. The live session is made by a prior
 * non-continuous `PlayQueue` (which sets the coordinator's session flag, as production does). DECLARED fakes (TA3): none.
 * The bridge half (discriminator, window carve-out, stamp, deferral, withdrawal) is in
 * [QueueEventBridgeUnbrokenChoiceRemovalTest]. Attestation standard: `Doctrine/test_attestation_charter.md`.
 */
class UnbrokenChoiceRemovalCoordinatorTest {

    private fun req(name: String, id: Long) =
        OneFilePlaybackRequest(id = id, uriString = "content://test/$name", displayName = name)

    private class Live(val coordinator: PlaybackQueueCoordinator, val manager: QueueManager, val tracks: List<OneFilePlaybackRequest>)

    /** A coordinator with a live session over [names] with the pointer on raw index [at]. */
    private fun live(vararg names: String, at: Int, shuffle: ShuffleMode = ShuffleMode.OFF): Live {
        val tracks = names.mapIndexed { i, n -> req(n, i + 1L) }
        val manager = QueueManager(emptyList(), shuffleMode = shuffle)
        val c = PlaybackQueueCoordinator(manager)
        c.onEvent(QueueEvent.PlayQueue(tracks, at))
        return Live(c, manager, tracks)
    }

    private fun cut(cmds: List<QueueCommand>) = cmds.filterIsInstance<QueueCommand.ImmediateCutSwap>().single()

    private fun shapeOf(cmds: List<QueueCommand>): List<String> = cmds.map { it::class.simpleName ?: "?" }

    // ---- 1-2. continuous, current, session live ----

    /**
     * TA1 (what tested): Live session over [a, b, c] with the pointer on b (raw 1). `RemoveTrack(1, continuous = true)`
     *   is processed. The command list is exactly one ImmediateCutSwap whose `fromTrack` is b (by reference), whose
     *   `toTrack` is c, carrying the new generation; the generation moved exactly once; there is no StopSession, no
     *   StartTrack and no PublishSnapshot; `queueLoadEpoch` rose by one; the immediate-cut flag is raised; the queue now
     *   holds [a, c] with c current.
     * TA2 (user-observable): Removing the song that is playing from the queue fades into the next song through the
     *   transport-continuous cut, and the old song is named as the one being left; the DAC is not stopped.
     * TA3 (semantics): I-UC-7 (the removal cuts by T14 to the track today's removal makes current), I-UC-6 (one bump, the
     *   flag raised via the one emit helper), I-UC-10 (no publish at the tap) and queue.T14. Fails if StopSession or
     *   StartTrack is emitted, a snapshot is published, the bump is doubled, or `fromTrack` is read after the removal.
     */
    @Test
    fun `a continuous removal of the current middle track cuts from it to the next with one bump and no publish`() {
        val l = live("a", "b", "c", at = 1)
        val genBefore = l.coordinator.currentGeneration.get()
        val epochBefore = l.coordinator.queueLoadEpoch
        val cmds = l.coordinator.onEvent(QueueEvent.RemoveTrack(1, continuous = true))
        assertEquals("exactly the cut: $cmds", listOf("ImmediateCutSwap"), shapeOf(cmds))
        val c = cut(cmds)
        assertSame(l.tracks[1], c.fromTrack)
        assertSame(l.tracks[2], c.toTrack)
        assertEquals(genBefore + 1, l.coordinator.currentGeneration.get())
        assertEquals(genBefore + 1, c.generation)
        assertEquals("the load epoch rose once", epochBefore + 1, l.coordinator.queueLoadEpoch)
        assertTrue(l.coordinator.isImmediateCutPending)
        assertEquals(listOf(l.tracks[0], l.tracks[2]), l.manager.snapshot().tracks)
        assertSame(l.tracks[2], l.manager.currentTrack())
    }

    /**
     * TA1 (what tested): Live session over [a, b, c] with the pointer on c, the LAST raw entry. `RemoveTrack(2,
     *   continuous = true)`: the single ImmediateCutSwap runs from c to b (the previous track: the clamp), with no
     *   StopSession, no StartTrack and no PublishSnapshot, the queue [a, b] with b current, one generation bump.
     * TA2 (user-observable): Removing the playing last song fades back into the song before it rather than stopping.
     * TA3 (semantics): I-UC-7 and `QueueManager.removeTrack`'s clamp (`coerceAtMost(size - 1)`): the cut's target is the
     *   track today's removal makes current. Fails if the target is anything but the previous track.
     */
    @Test
    fun `a continuous removal of the last entry cuts to the previous track`() {
        val l = live("a", "b", "c", at = 2)
        val genBefore = l.coordinator.currentGeneration.get()
        val cmds = l.coordinator.onEvent(QueueEvent.RemoveTrack(2, continuous = true))
        assertEquals(listOf("ImmediateCutSwap"), shapeOf(cmds))
        val c = cut(cmds)
        assertSame(l.tracks[2], c.fromTrack)
        assertSame("the clamp: the previous track", l.tracks[1], c.toTrack)
        assertEquals(genBefore + 1, c.generation)
        assertSame(l.tracks[1], l.manager.currentTrack())
        assertEquals(2, l.manager.snapshot().tracks.size)
    }

    /**
     * TA1 (what tested): Live session over [a, b, c, d, e, f] with ShuffleMode ON and the pointer on raw 2. A continuous
     *   removal of raw 2: the cut's `toTrack` is the RAW next track d (not a shuffle-order successor) and equals the
     *   queue's current track after the removal.
     * TA2 (user-observable): With shuffle on, deleting the playing song fades into the song that actually starts, the one
     *   the bridge sized the fade for.
     * TA3 (semantics): I-UC-4 / I-UC-7: the bridge's target is the raw next (`QueueManager.removeTrack` keeps the raw
     *   pointer index), so the coordinator's `toTrack` must be it under shuffle too. Fails if shuffle moves the target.
     */
    @Test
    fun `under shuffle a continuous removal still targets the raw next track`() {
        val l = live("a", "b", "c", "d", "e", "f", at = 2, shuffle = ShuffleMode.ON)
        val c = cut(l.coordinator.onEvent(QueueEvent.RemoveTrack(2, continuous = true)))
        assertSame(l.tracks[3], c.toTrack)
        assertSame(l.tracks[3], l.manager.currentTrack())
    }

    // ---- 3. the only track ----

    /**
     * TA1 (what tested): A live session over [a] alone; `RemoveTrack(0, continuous = true)` (the defensive path; the
     *   bridge never sends it). The commands are exactly StopSession then PublishSnapshot of an empty queue: no
     *   ImmediateCutSwap, no StartTrack; the flag is not raised; the generation moved once.
     * TA2 (user-observable): Removing the only song stops playback; the old song does not play on over an empty queue.
     * TA3 (semantics): I-UC-7 ("the queue stops only when it becomes empty") and Juris P1-3's pattern (a null target
     *   takes today's StopSession tail). Fails if a cut to nothing is emitted or the session is left running.
     */
    @Test
    fun `a continuous removal of the only track stops and publishes as today`() {
        val l = live("a", at = 0)
        val genBefore = l.coordinator.currentGeneration.get()
        val cmds = l.coordinator.onEvent(QueueEvent.RemoveTrack(0, continuous = true))
        assertEquals(listOf("StopSession", "PublishSnapshot"), shapeOf(cmds))
        assertEquals(0, cmds.filterIsInstance<QueueCommand.PublishSnapshot>().single().snapshot.queueSize)
        assertFalse(l.coordinator.isImmediateCutPending)
        assertEquals(genBefore + 1, l.coordinator.currentGeneration.get())
    }

    // ---- 4. continuous = false is today's, in full ----

    /**
     * TA1 (what tested): The same middle removal with `continuous = false` (and the default): the full command list is
     *   [StopSession, StartTrack(c, generation), PublishSnapshot] in that order; no ImmediateCutSwap; the flag is clear;
     *   one bump.
     * TA2 (user-observable): Every removal the cut-over does not claim (non-Wide, paused, latched, commit window) is the
     *   same stop-and-restart as before the rite.
     * TA3 (semantics): I-UC-3 (every refused removal behaves byte-for-byte as today). Fails if the default path changed.
     */
    @Test
    fun `without continuous a middle removal is today's stop and restart`() {
        for (explicit in listOf(true, false)) {
            val l = live("a", "b", "c", at = 1)
            val genBefore = l.coordinator.currentGeneration.get()
            val cmds = if (explicit) l.coordinator.onEvent(QueueEvent.RemoveTrack(1, continuous = false))
            else l.coordinator.onEvent(QueueEvent.RemoveTrack(1))
            assertEquals(listOf("StopSession", "StartTrack", "PublishSnapshot"), shapeOf(cmds))
            val start = cmds.filterIsInstance<QueueCommand.StartTrack>().single()
            assertSame(l.tracks[2], start.request)
            assertEquals(genBefore + 1, start.generation)
            assertFalse(l.coordinator.isImmediateCutPending)
            assertEquals(genBefore + 1, l.coordinator.currentGeneration.get())
        }
    }

    /**
     * TA1 (what tested): The last-entry removal with `continuous = false`: [StopSession, StartTrack(b), PublishSnapshot];
     *   and the only-track removal with `continuous = false`: [StopSession, PublishSnapshot]. No cut in either.
     * TA2 (user-observable): As above, at the queue's end and for a one-song queue.
     * TA3 (semantics): I-UC-3. Fails if either branch gained a cut or lost its StopSession.
     */
    @Test
    fun `without continuous the last-entry and only-track removals are today's`() {
        val l = live("a", "b", "c", at = 2)
        val cmds = l.coordinator.onEvent(QueueEvent.RemoveTrack(2, continuous = false))
        assertEquals(listOf("StopSession", "StartTrack", "PublishSnapshot"), shapeOf(cmds))
        assertSame(l.tracks[1], cmds.filterIsInstance<QueueCommand.StartTrack>().single().request)
        assertFalse(l.coordinator.isImmediateCutPending)

        val o = live("a", at = 0)
        assertEquals(listOf("StopSession", "PublishSnapshot"), shapeOf(o.coordinator.onEvent(QueueEvent.RemoveTrack(0, continuous = false))))
        assertFalse(o.coordinator.isImmediateCutPending)
    }

    /**
     * TA1 (what tested): A coordinator with NO live session (never started; the queue is loaded in its manager) receives
     *   `RemoveTrack(1, continuous = true)` of the current track: the commands are [StartTrack(c), PublishSnapshot], no
     *   StopSession, no ImmediateCutSwap, the flag clear.
     * TA2 (user-observable): With nothing playing, deleting the current entry behaves as it always did; no cut is
     *   attempted on a transport that does not exist.
     * TA3 (semantics): I-UC-3 and the `continuous && _sessionActive` conjunct (the same one G1's pick carries). Fails if
     *   `continuous` alone cuts.
     */
    @Test
    fun `continuous without a live session is today's cold path`() {
        val tracks = listOf(req("a", 1L), req("b", 2L), req("c", 3L))
        val manager = QueueManager(tracks).also { it.jumpTo(1) }
        val c = PlaybackQueueCoordinator(manager)
        val cmds = c.onEvent(QueueEvent.RemoveTrack(1, continuous = true))
        assertEquals(listOf("StartTrack", "PublishSnapshot"), shapeOf(cmds))
        assertFalse(c.isImmediateCutPending)
    }

    // ---- 5. non-current ----

    /**
     * TA1 (what tested): Live session over [a, b, c] with the pointer on b. `RemoveTrack(0, continuous = true)` and
     *   `RemoveTrackByEntryId(a's id, continuous = true)` (each on its own coordinator) remove a non-current track: the
     *   commands are exactly [PublishSnapshot]; the generation does not move; the flag stays clear; b is still current.
     * TA2 (user-observable): Deleting a song other than the playing one never interrupts or cuts the playing song.
     * TA3 (semantics): I-UC-3 / I-UC-7 (the cut is for the CURRENT track's removal only; a non-current removal is a plain
     *   shape edit). Fails if the `continuous` flag alone makes a non-current removal bump or cut.
     */
    @Test
    fun `a non-current removal with continuous is a plain shape edit`() {
        for (byId in listOf(false, true)) {
            val l = live("a", "b", "c", at = 1)
            val genBefore = l.coordinator.currentGeneration.get()
            val event = if (byId) QueueEvent.RemoveTrackByEntryId(l.manager.displayOrderSnapshot().first.single { it.request === l.tracks[0] }.entryId, continuous = true)
            else QueueEvent.RemoveTrack(0, continuous = true)
            val cmds = l.coordinator.onEvent(event)
            assertEquals("byId=$byId", listOf("PublishSnapshot"), shapeOf(cmds))
            assertEquals(genBefore, l.coordinator.currentGeneration.get())
            assertFalse(l.coordinator.isImmediateCutPending)
            assertSame(l.tracks[1], l.manager.currentTrack())
            assertEquals(2, l.manager.snapshot().tracks.size)
        }
    }

    // ---- 6. by entry id ----

    /**
     * TA1 (what tested): `RemoveTrackByEntryId(current's id, continuous = true)` for the middle and for the last
     *   entry routes as `RemoveTrack`: the single ImmediateCutSwap from the removed track to c (middle) or to b (last),
     *   one bump, flag raised, load epoch +1, no StopSession and no PublishSnapshot. With `continuous` defaulted it is
     *   today's [StopSession, StartTrack, PublishSnapshot].
     * TA2 (user-observable): Swipe-deleting the playing song on the rail fades into its successor exactly as the index
     *   path does.
     * TA3 (semantics): G2.1 "both entries" and I-UC-7; `handleRemoveTrackByEntryId` routes through the one removal
     *   handler. Fails if the by-id route drops `continuous`.
     */
    @Test
    fun `the by-entry-id removal routes the same as the by-index one`() {
        for ((at, expectTo) in listOf(1 to 2, 2 to 1)) {
            val l = live("a", "b", "c", at = at)
            val id = l.manager.currentEntryId()!!
            val genBefore = l.coordinator.currentGeneration.get()
            val epochBefore = l.coordinator.queueLoadEpoch
            val cmds = l.coordinator.onEvent(QueueEvent.RemoveTrackByEntryId(id, continuous = true))
            assertEquals("at=$at", listOf("ImmediateCutSwap"), shapeOf(cmds))
            val c = cut(cmds)
            assertSame(l.tracks[at], c.fromTrack)
            assertSame(l.tracks[expectTo], c.toTrack)
            assertEquals(genBefore + 1, c.generation)
            assertEquals(epochBefore + 1, l.coordinator.queueLoadEpoch)
            assertTrue(l.coordinator.isImmediateCutPending)
        }
        val l = live("a", "b", "c", at = 1)
        val cmds = l.coordinator.onEvent(QueueEvent.RemoveTrackByEntryId(l.manager.currentEntryId()!!))
        assertEquals(listOf("StopSession", "StartTrack", "PublishSnapshot"), shapeOf(cmds))
    }

    // ---- the cut's landing and the flag ----

    /**
     * TA1 (what tested): After a continuous middle removal, `commitImmediateCut(from = the removed track, to = c, gen)`
     *   returns an EmitTransitionEvent (from the removed b, to c) then a PublishSnapshot of the NEW queue (size 2,
     *   c current, display index inside the display order), with no StopSession. A stale clear (the pre-removal
     *   generation) leaves the flag raised; the cut's own generation lowers it.
     * TA2 (user-observable): Only the coordinator's commands are proved: when the cut lands, the queue state handed to the
     *   screen is the queue without the deleted song, with the next song current; an older cut finishing late cannot
     *   unlock the end-of-song advance mid-cut.
     * TA3 (semantics): I-UC-10 (the removal's snapshot arrives with the cut), I-UC-6 (flag discipline, queue.T14 Gate 1d
     *   generation-guarded clear) and queue.D3 (event before snapshot). Fails if the landing does not publish the new
     *   queue, voids the cut because the removed `from` has left the queue, or a stale clear lowers the flag.
     */
    @Test
    fun `the cut's landing publishes the queue without the removed track and the flag discipline holds`() {
        val l = live("a", "b", "c", at = 1)
        val before = l.coordinator.currentGeneration.get()
        val c = cut(l.coordinator.onEvent(QueueEvent.RemoveTrack(1, continuous = true)))
        l.coordinator.clearImmediateCutPending(before)
        assertTrue("a stale clear is a no-op", l.coordinator.isImmediateCutPending)
        val landed = l.coordinator.commitImmediateCut(c.fromTrack, c.toTrack, c.generation)
        assertFalse(landed.any { it is QueueCommand.StopSession })
        assertTrue("event precedes publish", landed.indexOfFirst { it is QueueCommand.EmitTransitionEvent } < landed.indexOfFirst { it is QueueCommand.PublishSnapshot })
        val ev = landed.filterIsInstance<QueueCommand.EmitTransitionEvent>().single().event
        assertSame(l.tracks[1], ev.fromTrack)
        assertSame(l.tracks[2], ev.toTrack)
        val snap = landed.filterIsInstance<QueueCommand.PublishSnapshot>().single().snapshot
        assertEquals(2, snap.queueSize)
        assertSame(l.tracks[2], snap.currentTrack)
        assertTrue(snap.currentDisplayIndex in snap.displayOrder.indices)
        l.coordinator.clearImmediateCutPending(c.generation)
        assertFalse(l.coordinator.isImmediateCutPending)
    }
}
