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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class QueueManagerTest {

    private fun request(name: String) = OneFilePlaybackRequest(
        uriString = "content://test/$name",
        displayName = name,
    )

    private fun tracks(vararg names: String) = names.map { request(it) }

    // ---- Rite of the Woven Passage G1a: currentEntryId / nextEntryId ----

    private fun assertAligned(mgr: QueueManager, ids: Map<String, Long>) {
        val cur = mgr.currentTrack()
        assertEquals(cur?.let { ids[it.displayName] }, mgr.currentEntryId())
        val next = mgr.nextTrack()
        val distinct = next != null && next.displayName != cur?.displayName
        assertEquals(if (distinct) ids[next!!.displayName] else null, mgr.nextEntryId())
    }

    /**
     * TA1 (what tested): On a three-track queue, asserts currentEntryId is the head's id and nextEntryId
     *   the second's; at the end under RepeatMode.OFF nextEntryId is null; under RepeatMode.ONE it is null
     *   (repeat-one restarts cold); under RepeatMode.ALL at the end it wraps to the first track's id; a
     *   one-track ALL queue (wraps to itself) gives null; an empty queue gives null for both.
     *
     * TA2 (user-observable): The crossfade is aimed only at a genuinely different next track: never at the
     *   end of the queue, never into a repeated-one track, never a track fading into itself.
     *
     * TA3 (semantics): Preserves the Passage config's "next track's queue entry id" (campaign "The
     *   config"; "End of queue: no next track, so no host. A single-track repeat-all is repeat-one").
     */
    @Test
    fun `entry ids - OFF end, ONE, ALL wrap, one-track ALL and empty`() {
        val mgr = QueueManager(tracks("a", "b", "c"))
        assertEquals(0L, mgr.currentEntryId())
        assertEquals(1L, mgr.nextEntryId())
        mgr.advance(); mgr.advance() // c, the end
        assertEquals(2L, mgr.currentEntryId())
        assertNull(mgr.nextEntryId())
        mgr.setRepeatMode(RepeatMode.ALL)
        assertEquals(0L, mgr.nextEntryId())
        mgr.setRepeatMode(RepeatMode.ONE)
        assertNull(mgr.nextEntryId())
        assertEquals(2L, mgr.currentEntryId())

        val one = QueueManager(tracks("solo"), repeatMode = RepeatMode.ALL)
        assertEquals(0L, one.currentEntryId())
        assertNull(one.nextEntryId())

        val empty = QueueManager(emptyList())
        assertNull(empty.currentEntryId())
        assertNull(empty.nextEntryId())
    }

    /**
     * TA1 (what tested): With shuffle ON (seeded Random), walks the whole permutation with advance() and
     *   asserts at every step that currentEntryId and nextEntryId name the same requests as currentTrack()
     *   and nextTrack() (id-by-name map from the initial order), and that the last step has a null next
     *   under OFF.
     *
     * TA2 (user-observable): With Shuffle on, the track the crossfade is aimed at is the track that
     *   actually plays next, not the next one in list order.
     *
     * TA3 (semantics): Preserves the config's entry id tracking the queue's own next-track resolution
     *   (shuffle order included), the same resolver nextTrack() uses.
     */
    @Test
    fun `entry ids - shuffle follows the permutation nextTrack follows`() {
        val names = listOf("a", "b", "c", "d", "e")
        val ids = names.mapIndexed { i, n -> n to i.toLong() }.toMap()
        val mgr = QueueManager(tracks(*names.toTypedArray()), shuffleMode = ShuffleMode.ON, random = kotlin.random.Random(42))
        repeat(names.size) {
            assertAligned(mgr, ids)
            if (it < names.size - 1) assertTrue(mgr.nextEntryId() != null)
            mgr.advance()
        }
        assertNull(mgr.nextEntryId())
    }

    /**
     * TA1 (what tested): After moveDisplayEntry (a non-current row moved), removeTrack of a row before the
     *   current, and removeTrack of the row after the current, asserts currentEntryId and nextEntryId still
     *   name the same requests as currentTrack() and nextTrack() (ids stay glued to their requests).
     *
     * TA2 (user-observable): A queue edit (dragging a track, removing one) never makes the engine fade
     *   into a different track than the one now queued next.
     *
     * TA3 (semantics): Preserves stable entry identity under mutation (QueueManager's entry-id list moves
     *   in lockstep with the tracks); the Passage's arm-time validation compares these ids.
     */
    @Test
    fun `entry ids stay aligned after move and remove`() {
        val names = listOf("a", "b", "c", "d", "e")
        val ids = names.mapIndexed { i, n -> n to i.toLong() }.toMap()
        val mgr = QueueManager(tracks(*names.toTypedArray()))
        mgr.advance() // b current
        assertAligned(mgr, ids)
        mgr.moveDisplayEntry(4, 2) // e jumps to between b and c; current b is not the anchor
        assertAligned(mgr, ids)
        assertEquals(ids["e"], mgr.nextEntryId())
        mgr.removeTrack(0) // before the current
        assertAligned(mgr, ids)
        assertEquals(ids["b"], mgr.currentEntryId())
        mgr.removeTrack(1) // the next row (e)
        assertAligned(mgr, ids)
        assertEquals(ids["c"], mgr.nextEntryId())
    }

    // ---- Linear navigation ----

    @Test
    fun `nextTrack advances correctly`() {
        val mgr = QueueManager(tracks("a", "b", "c"))
        assertEquals("b", mgr.nextTrack()?.displayName)
        mgr.advance()
        assertEquals("c", mgr.nextTrack()?.displayName)
    }

    @Test
    fun `previousTrack retreats correctly`() {
        val mgr = QueueManager(tracks("a", "b", "c"))
        mgr.advance() // now at "b"
        assertEquals("a", mgr.previousTrack()?.displayName)
    }

    @Test
    fun `nextTrack at end returns null -- RepeatMode OFF`() {
        val mgr = QueueManager(tracks("a", "b"))
        mgr.advance() // now at "b"
        assertNull(mgr.nextTrack())
    }

    // ---- RepeatMode.OFF ----

    @Test
    fun `RepeatMode OFF -- queue ends at last track`() {
        val mgr = QueueManager(tracks("a", "b", "c"))
        mgr.advance() // b
        mgr.advance() // c
        assertNull(mgr.nextTrack())
        assertEquals("c", mgr.currentTrack()?.displayName)
    }

    // ---- RepeatMode.ONE ----

    @Test
    fun `RepeatMode ONE -- nextTrack always returns current track`() {
        val mgr = QueueManager(tracks("a", "b"), repeatMode = RepeatMode.ONE)
        assertEquals("a", mgr.nextTrack()?.displayName)
        assertEquals("a", mgr.currentTrack()?.displayName)
    }

    @Test
    fun `RepeatMode ONE -- advance does not move index`() {
        val mgr = QueueManager(tracks("a", "b"), repeatMode = RepeatMode.ONE)
        mgr.advance()
        assertEquals("a", mgr.currentTrack()?.displayName)
    }

    // ---- RepeatMode.ALL ----

    @Test
    fun `RepeatMode ALL -- nextTrack wraps from last to first`() {
        val mgr = QueueManager(tracks("a", "b"), repeatMode = RepeatMode.ALL)
        mgr.advance() // b
        assertEquals("a", mgr.nextTrack()?.displayName)
    }

    @Test
    fun `RepeatMode ALL -- previousTrack wraps from first to last`() {
        val mgr = QueueManager(tracks("a", "b"), repeatMode = RepeatMode.ALL)
        assertEquals("b", mgr.previousTrack()?.displayName)
    }

    @Test
    fun `RepeatMode ALL -- advance wraps correctly`() {
        val mgr = QueueManager(tracks("a", "b"), repeatMode = RepeatMode.ALL)
        mgr.advance() // b
        mgr.advance() // wraps to a
        assertEquals("a", mgr.currentTrack()?.displayName)
    }

    // ---- ShuffleMode.ON ----

    @Test
    fun `ShuffleMode ON -- permutation computed on activation`() {
        val mgr = QueueManager(tracks("a", "b", "c", "d", "e"))
        mgr.setShuffleMode(ShuffleMode.ON)
        val snap = mgr.snapshot()
        assertNotNull(snap.shuffleOrder)
        assertEquals(5, snap.shuffleOrder!!.size)
        // Permutation contains all indices
        assertEquals((0..4).toSet(), snap.shuffleOrder!!.toSet())
    }

    @Test
    fun `ShuffleMode ON -- nextTrack follows permutation not random each call`() {
        val mgr = QueueManager(tracks("a", "b", "c", "d", "e"))
        mgr.setShuffleMode(ShuffleMode.ON)
        val first = mgr.nextTrack()
        val second = mgr.nextTrack()
        // Same call should return same result (deterministic peek)
        assertEquals(first, second)
    }

    @Test
    fun `ShuffleMode ON -- permutation persists across nextTrack calls`() {
        val mgr = QueueManager(tracks("a", "b", "c", "d", "e"))
        mgr.setShuffleMode(ShuffleMode.ON)
        val snap1 = mgr.snapshot()
        mgr.advance()
        val snap2 = mgr.snapshot()
        // Shuffle order itself doesn't change on advance
        assertEquals(snap1.shuffleOrder, snap2.shuffleOrder)
    }

    // ---- Shuffle toggle OFF→ON ----

    @Test
    fun `shuffle toggle OFF to ON -- current track preserved as anchor`() {
        val mgr = QueueManager(tracks("a", "b", "c"))
        mgr.advance() // now at "b"
        mgr.setShuffleMode(ShuffleMode.ON)
        assertEquals("b", mgr.currentTrack()?.displayName)
        // Current track is at position 0 of shuffle order
        val snap = mgr.snapshot()
        assertEquals(1, snap.shuffleOrder!![0]) // index 1 = "b"
    }

    // ---- Shuffle toggle ON→OFF ----

    @Test
    fun `shuffle toggle ON to OFF -- current track preserved at natural index`() {
        val mgr = QueueManager(tracks("a", "b", "c"))
        mgr.advance() // "b"
        mgr.setShuffleMode(ShuffleMode.ON)
        // Advance in shuffle
        mgr.advance()
        val currentAfterShuffle = mgr.currentTrack()
        // Now disable shuffle
        mgr.setShuffleMode(ShuffleMode.OFF)
        // Current track should still be the same
        assertEquals(currentAfterShuffle, mgr.currentTrack())
        assertNull(mgr.snapshot().shuffleOrder)
    }

    // ---- Previous track threshold -- Law Q3 ----

    @Test
    fun `retreat with elapsed above threshold restarts current track`() {
        val mgr = QueueManager(tracks("a", "b", "c"))
        mgr.advance() // "b"
        mgr.retreat(elapsedMs = 5000L) // > 3000ms threshold
        assertEquals("b", mgr.currentTrack()?.displayName)
    }

    @Test
    fun `retreat with elapsed below threshold moves to prior`() {
        val mgr = QueueManager(tracks("a", "b", "c"))
        mgr.advance() // "b"
        mgr.retreat(elapsedMs = 1000L) // < 3000ms threshold
        assertEquals("a", mgr.currentTrack()?.displayName)
    }

    // ---- Edge cases ----

    @Test
    fun `single track queue -- all navigation laws hold`() {
        val mgr = QueueManager(tracks("only"))
        assertEquals("only", mgr.currentTrack()?.displayName)
        assertNull(mgr.nextTrack()) // OFF mode, single track
        assertNull(mgr.previousTrack())
    }

    @Test
    fun `single track queue -- RepeatMode ONE`() {
        val mgr = QueueManager(tracks("only"), repeatMode = RepeatMode.ONE)
        assertEquals("only", mgr.nextTrack()?.displayName)
    }

    @Test
    fun `single track queue -- RepeatMode ALL`() {
        val mgr = QueueManager(tracks("only"), repeatMode = RepeatMode.ALL)
        assertEquals("only", mgr.nextTrack()?.displayName)
        mgr.advance()
        assertEquals("only", mgr.currentTrack()?.displayName)
    }

    @Test
    fun `empty queue -- all queries return null safely`() {
        val mgr = QueueManager(emptyList())
        assertNull(mgr.currentTrack())
        assertNull(mgr.nextTrack())
        assertNull(mgr.previousTrack())
        mgr.advance() // no-op
        mgr.retreat() // no-op
    }

    // ---- addTrack / removeTrack ----

    @Test
    fun `addTrack to empty queue sets currentIndex to 0`() {
        val mgr = QueueManager(emptyList())
        mgr.addTrack(request("new"))
        assertEquals("new", mgr.currentTrack()?.displayName)
        assertEquals(0, mgr.snapshot().currentIndex)
    }

    @Test
    fun `removeTrack adjusts currentIndex`() {
        val mgr = QueueManager(tracks("a", "b", "c"))
        mgr.advance() // "b" at index 1
        mgr.removeTrack(0) // remove "a" — "b" is now at index 0
        assertEquals("b", mgr.currentTrack()?.displayName)
        assertEquals(0, mgr.snapshot().currentIndex)
    }

    @Test
    fun `removeTrack current track selects next`() {
        val mgr = QueueManager(tracks("a", "b", "c"))
        mgr.advance() // "b" at index 1
        mgr.removeTrack(1) // remove "b" — current becomes "c" at index 1
        assertEquals("c", mgr.currentTrack()?.displayName)
    }

    @Test
    fun `removeTrack last track from end`() {
        val mgr = QueueManager(tracks("a", "b"))
        mgr.advance() // "b" at index 1
        mgr.removeTrack(1) // remove "b" — current clamps to 0
        assertEquals("a", mgr.currentTrack()?.displayName)
    }

    // ---- jumpTo ----

    @Test
    fun `jumpTo valid index`() {
        val mgr = QueueManager(tracks("a", "b", "c"))
        mgr.jumpTo(2)
        assertEquals("c", mgr.currentTrack()?.displayName)
    }

    @Test
    fun `jumpTo clamps to valid range`() {
        val mgr = QueueManager(tracks("a", "b"))
        mgr.jumpTo(99)
        assertEquals("b", mgr.currentTrack()?.displayName)
        mgr.jumpTo(-5)
        assertEquals("a", mgr.currentTrack()?.displayName)
    }

    // ---- Snapshot consistency ----

    @Test
    fun `snapshot reflects current state accurately`() {
        val mgr = QueueManager(tracks("a", "b", "c"), repeatMode = RepeatMode.ALL)
        mgr.advance()
        val snap = mgr.snapshot()
        assertEquals(1, snap.currentIndex)
        assertEquals(3, snap.tracks.size)
        assertEquals(RepeatMode.ALL, snap.repeatMode)
        assertEquals(ShuffleMode.OFF, snap.shuffleMode)
        assertNull(snap.shuffleOrder)
    }

    // ---- loadTracks ----

    @Test
    fun `loadTracks replaces track list and resets index`() {
        val mgr = QueueManager(tracks("a", "b"))
        mgr.advance() // at "b"
        mgr.loadTracks(tracks("x", "y", "z"), startIndex = 0)
        assertEquals("x", mgr.currentTrack()?.displayName)
        assertEquals(3, mgr.snapshot().tracks.size)
        assertEquals(0, mgr.snapshot().currentIndex)
    }

    @Test
    fun `loadTracks with startIndex`() {
        val mgr = QueueManager(tracks("a"))
        mgr.loadTracks(tracks("x", "y", "z"), startIndex = 2)
        assertEquals("z", mgr.currentTrack()?.displayName)
        assertEquals(2, mgr.snapshot().currentIndex)
    }

    @Test
    fun `loadTracks clears shuffle permutation`() {
        val mgr = QueueManager(tracks("a", "b", "c"), shuffleMode = ShuffleMode.ON)
        assertNotNull(mgr.snapshot().shuffleOrder)
        mgr.loadTracks(tracks("x", "y"))
        // Shuffle mode preserved — new permutation generated
        assertNotNull(mgr.snapshot().shuffleOrder)
        assertEquals(2, mgr.snapshot().shuffleOrder!!.size)
    }

    @Test
    fun `loadTracks with empty list`() {
        val mgr = QueueManager(tracks("a", "b"))
        mgr.loadTracks(emptyList())
        assertNull(mgr.currentTrack())
        assertEquals(-1, mgr.snapshot().currentIndex)
    }

    // ---- insertAfterCurrent (Gate 4D-2) ----

    @Test
    fun `insertAfterCurrent places tracks after current index`() {
        val mgr = QueueManager(tracks("a", "b", "c"))
        mgr.advance() // at "b" index 1
        mgr.insertAfterCurrent(tracks("x", "y"))
        // Queue should be: a, b, x, y, c
        assertEquals("b", mgr.currentTrack()?.displayName)
        mgr.advance()
        assertEquals("x", mgr.currentTrack()?.displayName)
        mgr.advance()
        assertEquals("y", mgr.currentTrack()?.displayName)
        mgr.advance()
        assertEquals("c", mgr.currentTrack()?.displayName)
        assertEquals(5, mgr.snapshot().tracks.size)
    }

    @Test
    fun `insertAfterCurrent on empty queue starts at 0`() {
        val mgr = QueueManager(emptyList())
        mgr.insertAfterCurrent(tracks("x", "y"))
        assertEquals("x", mgr.currentTrack()?.displayName)
        assertEquals(2, mgr.snapshot().tracks.size)
    }

    @Test
    fun `insertAfterCurrent at position 0`() {
        val mgr = QueueManager(tracks("a", "b"))
        // At "a" index 0
        mgr.insertAfterCurrent(tracks("x"))
        // Queue should be: a, x, b
        assertEquals("a", mgr.currentTrack()?.displayName)
        mgr.advance()
        assertEquals("x", mgr.currentTrack()?.displayName)
        mgr.advance()
        assertEquals("b", mgr.currentTrack()?.displayName)
    }

    @Test
    fun `insertAfterCurrent with empty tracks list is no-op`() {
        val mgr = QueueManager(tracks("a", "b"))
        mgr.insertAfterCurrent(emptyList())
        assertEquals(2, mgr.snapshot().tracks.size)
    }

    @Test
    fun `insertAfterCurrent at end of queue`() {
        val mgr = QueueManager(tracks("a", "b"))
        mgr.advance() // at "b" index 1
        mgr.insertAfterCurrent(tracks("x"))
        // Queue should be: a, b, x
        assertEquals("b", mgr.currentTrack()?.displayName)
        mgr.advance()
        assertEquals("x", mgr.currentTrack()?.displayName)
    }

    // ---- Deterministic shuffle with injectable Random ----

    @Test
    fun `shuffle with seeded Random is deterministic`() {
        val mgr1 = QueueManager(
            tracks("a", "b", "c", "d", "e"),
            shuffleMode = ShuffleMode.ON,
            random = kotlin.random.Random(42),
        )
        val mgr2 = QueueManager(
            tracks("a", "b", "c", "d", "e"),
            shuffleMode = ShuffleMode.ON,
            random = kotlin.random.Random(42),
        )
        assertEquals(mgr1.snapshot().shuffleOrder, mgr2.snapshot().shuffleOrder)
    }

    // ---- moveDisplayEntry — Rite of the Restless Procession G1 ----

    // Helper: extract display-ordered track names from the manager.
    private fun QueueManager.displayNames(): List<String> =
        displayOrderSnapshot().first.map { it.request.displayName }

    @Test
    fun `moveDisplayEntry -- no-op when from equals to`() {
        // [a, b, c], current = a(0). Move 2→2. Queue unchanged.
        val mgr = QueueManager(tracks("a", "b", "c"))
        mgr.moveDisplayEntry(2, 2)
        assertEquals(listOf("a", "b", "c"), mgr.displayNames())
        assertEquals("a", mgr.currentTrack()?.displayName)
    }

    @Test
    fun `moveDisplayEntry -- guard rejects from == currentDisplayIndex`() {
        // [a, b, c], current = b(1). Attempt to move the current track (1→2). Rejected.
        val mgr = QueueManager(tracks("a", "b", "c"))
        mgr.advance() // current = b, index 1
        mgr.moveDisplayEntry(1, 2)
        assertEquals(listOf("a", "b", "c"), mgr.displayNames())
        assertEquals("b", mgr.currentTrack()?.displayName)
    }

    @Test
    fun `moveDisplayEntry -- guard rejects to == currentDisplayIndex`() {
        // [a, b, c], current = b(1). Attempt to drop a track onto the current slot (2→1). Rejected.
        val mgr = QueueManager(tracks("a", "b", "c"))
        mgr.advance() // current = b, index 1
        mgr.moveDisplayEntry(2, 1)
        assertEquals(listOf("a", "b", "c"), mgr.displayNames())
        assertEquals("b", mgr.currentTrack()?.displayName)
    }

    @Test
    fun `moveDisplayEntry -- tail-only move -- both after current -- currentIndex unchanged`() {
        // [a, b, c, d], current = a(0). Move c(2)→d(3) (tail→tail). currentIndex stays 0.
        val mgr = QueueManager(tracks("a", "b", "c", "d"))
        mgr.moveDisplayEntry(2, 3)
        assertEquals(listOf("a", "b", "d", "c"), mgr.displayNames())
        assertEquals("a", mgr.currentTrack()?.displayName)
        assertEquals(0, mgr.snapshot().currentIndex)
    }

    @Test
    fun `moveDisplayEntry -- history-only move -- both before current -- currentIndex unchanged`() {
        // [a, b, c, d], current = d(3). Move a(0)→b(1) (history→history). currentIndex stays 3.
        val mgr = QueueManager(tracks("a", "b", "c", "d"))
        mgr.jumpTo(3) // current = d
        mgr.moveDisplayEntry(0, 1)
        // After removing a(0) and inserting before b: [b, a, c, d]
        assertEquals("d", mgr.currentTrack()?.displayName)
        // _currentIndex should still resolve to d; just verify identity
        assertEquals("d", mgr.currentTrack()?.displayName)
    }

    @Test
    fun `moveDisplayEntry -- cross-boundary history to tail -- currentIndex adjusted down`() {
        // [a, b, c, d], current = b(1). Move a(0) to tail (3). a was before current; current shifts down.
        val mgr = QueueManager(tracks("a", "b", "c", "d"))
        mgr.advance() // current = b at index 1
        mgr.moveDisplayEntry(0, 3)
        // Convention B (matches the library): removeAt(0) → [b, c, d]; add(3, a) → [b, c, d, a]
        assertEquals(listOf("b", "c", "d", "a"), mgr.displayNames())
        // from(0) < currentIndex(1) && to(3) >= currentIndex(1) → _currentIndex--  → 0
        assertEquals("b", mgr.currentTrack()?.displayName)
        assertEquals(0, mgr.snapshot().currentIndex)
    }

    @Test
    fun `moveDisplayEntry -- cross-boundary tail to history -- currentIndex adjusted up`() {
        // [a, b, c, d], current = b(1). Move d(3) before b (0→1 target; from > current).
        // Actually: current = b(1). Move d(3)→b(1): rejected (to==current).
        // Use: current = c(2). Move d(3) before a (→0). from(3) > current(2), to(0) <= current(2) → _currentIndex++.
        val mgr = QueueManager(tracks("a", "b", "c", "d"))
        mgr.advance(); mgr.advance() // current = c at index 2
        mgr.moveDisplayEntry(3, 0)
        // from(3) > to(0), adjustedTo = 0. removeAt(3) → [a, b, c]; add(0, d) → [d, a, b, c]
        assertEquals(listOf("d", "a", "b", "c"), mgr.displayNames())
        // from(3) > currentIndex(2) && to(0) <= currentIndex(2) → _currentIndex++ → 3
        assertEquals("c", mgr.currentTrack()?.displayName)
        assertEquals(3, mgr.snapshot().currentIndex)
    }

    @Test
    fun `moveDisplayEntry -- adjacent below current -- currentIndex unchanged`() {
        // [a, b, c, d, e], current = c(2). Move b(1)→a(0). Both before current. currentIndex unchanged.
        val mgr = QueueManager(tracks("a", "b", "c", "d", "e"))
        mgr.advance(); mgr.advance() // current = c at index 2
        mgr.moveDisplayEntry(1, 0)
        assertEquals("c", mgr.currentTrack()?.displayName)
        assertEquals(2, mgr.snapshot().currentIndex)
    }

    @Test
    fun `moveDisplayEntry -- adjacent above current -- currentIndex unchanged`() {
        // [a, b, c, d, e], current = c(2). Move d(3)→e(4). Both after current. currentIndex unchanged.
        val mgr = QueueManager(tracks("a", "b", "c", "d", "e"))
        mgr.advance(); mgr.advance() // current = c at index 2
        mgr.moveDisplayEntry(3, 4)
        assertEquals("c", mgr.currentTrack()?.displayName)
        assertEquals(2, mgr.snapshot().currentIndex)
    }

    @Test
    fun `moveDisplayEntry -- two-element queue -- non-current to tail`() {
        // [a, b], current = a(0). Move b(1)→a(0) rejected (to==current=0).
        // Non-trivially: current = b(1). Move a(0) forward (to 1, rejected, to==current).
        // Two elements: no non-current, non-trivial move possible → guard fires on both.
        val mgr = QueueManager(tracks("a", "b"))
        // current = a(0): only valid non-current is b(1). Moving b(1)→a(0) rejected (to=0=current).
        mgr.moveDisplayEntry(1, 0)
        assertEquals(listOf("a", "b"), mgr.displayNames())
        assertEquals("a", mgr.currentTrack()?.displayName)
    }

    @Test
    fun `moveDisplayEntry -- nextTrack reflects reordered tail`() {
        // [a, b, c], current = a(0). Move c(2)→b(1). Then nextTrack() should be c, not b.
        // Convention B (to direct): removeAt(2)→[a,b]; add(1,c)→[a,c,b]
        val mgr = QueueManager(tracks("a", "b", "c"))
        mgr.moveDisplayEntry(2, 1)
        assertEquals(listOf("a", "c", "b"), mgr.displayNames())
        assertEquals("c", mgr.nextTrack()?.displayName)
    }

    @Test
    fun `moveDisplayEntry -- re-hear-later motion -- history tile into tail`() {
        // [a, b, c, d], current = c(2). Drag a(0) to position 3 (tail).
        // Convention B: removeAt(0)→[b,c,d]; add(3,a)→[b,c,d,a]
        // from(0) < currentIndex(2) && to(3) >= currentIndex(2) → _currentIndex-- → 1
        val mgr = QueueManager(tracks("a", "b", "c", "d"))
        mgr.advance(); mgr.advance() // current = c at index 2
        mgr.moveDisplayEntry(0, 3)
        assertEquals(listOf("b", "c", "d", "a"), mgr.displayNames())
        assertEquals("c", mgr.currentTrack()?.displayName)
        assertEquals(1, mgr.snapshot().currentIndex)
    }

    // ---- moveDisplayEntry — Shuffle ON ----

    @Test
    fun `moveDisplayEntry shuffle ON -- move within tail -- currentTrack and shufflePosition correct`() {
        // 5 tracks, seeded shuffle, current anchored at display 0.
        // Move display[3] to display[4]. currentTrack() stays unchanged; shufflePosition recomputed.
        val mgr = QueueManager(
            tracks("a", "b", "c", "d", "e"),
            shuffleMode = ShuffleMode.ON,
            random = kotlin.random.Random(0),
        )
        val currentBefore = mgr.currentTrack()?.displayName
        val (displayBefore, _) = mgr.displayOrderSnapshot()
        val d3Before = displayBefore[3].request.displayName
        val d4Before = displayBefore[4].request.displayName

        mgr.moveDisplayEntry(3, 4)

        val (displayAfter, currentDisplayAfter) = mgr.displayOrderSnapshot()
        // Convention B on the permutation: removeAt(3) then add(4, raw) → the d3/d4 pair
        // swaps. Display order becomes [d0,d1,d2,d4,d3].
        assertEquals(d4Before, displayAfter[3].request.displayName)
        assertEquals(d3Before, displayAfter[4].request.displayName)
        // currentTrack unchanged
        assertEquals(currentBefore, mgr.currentTrack()?.displayName)
        // shufflePosition points back to the current track in display space (display index 0)
        assertEquals(0, currentDisplayAfter)
    }

    @Test
    fun `moveDisplayEntry shuffle ON -- currentTrack identity and nextTrack reflect new order`() {
        // [a, b, c], shuffle ON seeded. current anchored at display[0].
        // Move display[2] to display[1]. nextTrack() should now be the track that was at [2].
        val mgr = QueueManager(
            tracks("a", "b", "c"),
            shuffleMode = ShuffleMode.ON,
            random = kotlin.random.Random(7),
        )
        val currentTrackName = mgr.currentTrack()?.displayName
        val (displayBefore, _) = mgr.displayOrderSnapshot()
        val d1Before = displayBefore[1].request.displayName
        val d2Before = displayBefore[2].request.displayName

        // Guard: from=2, to=1. currentDisplayIndex=0. Neither == 0. OK.
        mgr.moveDisplayEntry(2, 1)

        val (displayAfter, _) = mgr.displayOrderSnapshot()
        // Convention B: removeAt(2) then add(1, d2_raw) → [d0, d2_raw, d1_raw]
        assertEquals(d2Before, displayAfter[1].request.displayName)
        assertEquals(d1Before, displayAfter[2].request.displayName)
        assertEquals(currentTrackName, mgr.currentTrack()?.displayName)
        // nextTrack() is now displayAfter[1]
        assertEquals(d2Before, mgr.nextTrack()?.displayName)
    }

    @Test
    fun `moveDisplayEntry shuffle ON -- NON-adjacent forward move places at to direct`() {
        // Errant CC5: the adjacent shuffle tests can't distinguish convention B (to direct)
        // from the abandoned to-1 — a non-adjacent forward move CAN. 5 tracks, shuffle ON,
        // current anchored at display 0. Move display[1] → display[4].
        // Convention B: removeAt(1); add(4, raw) → display order [d0, d2, d3, d4, d1].
        //   → displayAfter[4] == d1Before, displayAfter[1] == d2Before.
        // The wrong to-1 convention would add at 3 → [d0,d2,d3,d1,d4] → displayAfter[4]==d4Before.
        val mgr = QueueManager(
            tracks("a", "b", "c", "d", "e"),
            shuffleMode = ShuffleMode.ON,
            random = kotlin.random.Random(0),
        )
        val (displayBefore, _) = mgr.displayOrderSnapshot()
        val d1Before = displayBefore[1].request.displayName
        val d2Before = displayBefore[2].request.displayName

        mgr.moveDisplayEntry(1, 4)

        val (displayAfter, currentDisplayAfter) = mgr.displayOrderSnapshot()
        assertEquals(d2Before, displayAfter[1].request.displayName)
        assertEquals(d1Before, displayAfter[4].request.displayName) // would fail under to-1
        assertEquals(0, currentDisplayAfter) // current still anchored at display 0
    }

    // ---- Rite of the Yielding Anchor — cross-anchor moves ----
    // The parent rite's headline "re-hear later" motion: pull a history tile (before the
    // current track) forward across the anchor into the up-next tail. With the anchor
    // excluded from the library's swap-target set (`ReorderableItem(enabled = !isCurrent)`),
    // the library emits a SINGLE far-target onMove with both endpoints non-current — these
    // tests pin the model contract that single move produces. (Shuffle-OFF forward/backward
    // crosses are covered above at `re-hear-later motion` and `cross-boundary tail to history`.)

    /**
     * TA1 (what tested): On a 5-track shuffle-ON QueueManager (Random(0)) advanced once so
     *   current sits at display 1, calls moveDisplayEntry(0, 3) — a history→tail move that
     *   crosses the anchor. Asserts the dragged display[0] entry lands at display[3], that
     *   currentTrack() identity is unchanged, and that currentDisplayAfter == 0 (i.e.
     *   _shufflePosition recomputed to still index the playing raw track).
     * TA2 (user-observable): With shuffle on, a listener drags an already-played track from
     *   the rail's history forward across the now-playing tile into the up-next tail — the
     *   track lands there and the current song keeps playing uninterrupted. The "re-hear this
     *   later" motion works in shuffle mode, not only in linear order.
     * TA3 (semantics): Preserves I3 (current-track anchor — identity untouched by a
     *   cross-anchor reorder) and I2 (shuffle coherence — _shufflePosition still indexes the
     *   playing raw track after a permutation mutation). Rite of the Yielding Anchor.
     */
    @Test
    fun `moveDisplayEntry shuffle ON -- cross-anchor history into tail -- identity preserved, shufflePosition recomputed`() {
        // The shuffle-ON cross-anchor case (current NOT at display 0) had no prior witness.
        // 5 tracks, seeded shuffle; advance once so current sits at display 1 (not the
        // anchored-at-0 start). Drag display[0] (history) to display[3] (tail), crossing the
        // anchor at display 1. Both endpoints (0, 3) != currentDisplayIndex(1) → guard passes.
        val mgr = QueueManager(
            tracks("a", "b", "c", "d", "e"),
            shuffleMode = ShuffleMode.ON,
            random = kotlin.random.Random(0),
        )
        mgr.advance() // shuffle position advances → current at display 1
        val currentBefore = mgr.currentTrack()?.displayName
        val (displayBefore, currentDisplayBefore) = mgr.displayOrderSnapshot()
        assertEquals(1, currentDisplayBefore) // precondition: current is past display 0
        val draggedName = displayBefore[0].request.displayName

        mgr.moveDisplayEntry(0, 3)

        val (displayAfter, currentDisplayAfter) = mgr.displayOrderSnapshot()
        // The dragged history entry landed in the tail at display 3.
        assertEquals(draggedName, displayAfter[3].request.displayName)
        // Current track identity is untouched by the cross (anchor is never moved by it).
        assertEquals(currentBefore, mgr.currentTrack()?.displayName)
        // A tile that was before current crossed to after it → current's display position
        // shifts down by one (1 → 0); _shufflePosition recomputes to still index the
        // playing raw track via order.indexOf(_currentIndex).
        assertEquals(0, currentDisplayAfter)
        assertEquals(currentBefore, displayAfter[currentDisplayAfter].request.displayName)
    }

    /**
     * TA1 (what tested): With current at raw index 2, calls moveDisplayEntry(0, 2)
     *   (to == current) and moveDisplayEntry(2, 4) (from == current); asserts both are
     *   no-ops — display order and currentIndex unchanged after each.
     * TA2 (user-observable): The now-playing track can never be displaced or overwritten by a
     *   reorder. Even a malformed or desynced move request that targets the playing slot
     *   leaves the playing track exactly where it is and still playing — the user never sees
     *   the current song jump position or get swapped out mid-listen.
     * TA3 (semantics): Preserves I3 (the current track is neither a drag source nor a drop
     *   target) at the MODEL layer as defense-in-depth beneath the library-layer exclusion
     *   (ReorderableItem enabled=!isCurrent) — load-bearing only in the one-frame auto-advance
     *   window where a stray endpoint could otherwise reach the model. Rite of the Yielding Anchor.
     */
    @Test
    fun `moveDisplayEntry -- current-index endpoint rejected -- defense-in-depth (Yielding Anchor)`() {
        // Under steady-state library dispatch the anchor is out of `reorderableKeys`, so no
        // move with a current-index endpoint is ever delivered; the model guard rejecting one
        // is defense-in-depth, load-bearing only in the one-frame auto-advance-mid-drag window
        // (campaign §I-Sync). Pin that the guard still no-ops both directions if one arrives.
        val mgr = QueueManager(tracks("a", "b", "c", "d", "e"))
        mgr.advance(); mgr.advance() // current = c at index 2
        // to == current: reject.
        mgr.moveDisplayEntry(0, 2)
        assertEquals(listOf("a", "b", "c", "d", "e"), mgr.displayNames())
        assertEquals(2, mgr.snapshot().currentIndex)
        // from == current: reject.
        mgr.moveDisplayEntry(2, 4)
        assertEquals(listOf("a", "b", "c", "d", "e"), mgr.displayNames())
        assertEquals("c", mgr.currentTrack()?.displayName)
        assertEquals(2, mgr.snapshot().currentIndex)
    }

    @Test
    fun `rawIndexOfEntryId resolves identity across a reorder`() {
        // Underpins identity-targeted delete (RemoveTrackByEntryId): a stable entry id must
        // resolve to the track's CURRENT raw index even after a reorder moved it.
        // [a, b, c, d], current = a(0). Capture c's entry id (raw 2). Move b(1)→tail(3)
        // (a non-current move that displaces c): _tracks becomes [a, c, d, b], c now raw 1.
        val mgr = QueueManager(tracks("a", "b", "c", "d"))
        val cId = mgr.displayOrderSnapshot().first.first { it.request.displayName == "c" }.entryId
        assertEquals(2, mgr.rawIndexOfEntryId(cId))
        mgr.moveDisplayEntry(1, 3)
        assertEquals(listOf("a", "c", "d", "b"), mgr.displayNames())
        assertEquals(1, mgr.rawIndexOfEntryId(cId)) // identity tracked, not stale
        assertEquals(-1, mgr.rawIndexOfEntryId(99_999L)) // absent id → -1 (no-op delete)
    }

    // ---- Rite of the Sounding Track G2: trueNextEntryId, the one predicate ----

    /** The entry id of [track] (by reference) in [mgr]'s display order; null when [track] is null. */
    private fun entryOf(mgr: QueueManager, track: OneFilePlaybackRequest?): Long? =
        track?.let { t -> mgr.displayOrderSnapshot().first.single { it.request === t }.entryId }

    /**
     * TA1 (what tested): Over distinct tracks, `trueNextEntryId()` is compared with the entry id of `peekTrack(1)` at
     *   every pointer position of each shape: (1) linear [a, b, c, d], Repeat OFF, from the head to the last track (the
     *   last gives null on both sides); (2) Repeat ALL, the last track wraps to the head's id; (3) Repeat ONE, the id of
     *   the CURRENT entry at every position (where `nextEntryId()` is null); (4) shuffle ON (seeded), at every position
     *   in play order, ending on the last (null); (5) shuffle ON with Repeat ALL, the last wraps to the first in play
     *   order; (6) a one-track queue under Repeat ALL names itself and under Repeat OFF names nothing; (7) an empty
     *   queue gives null. Branch reached: all four arms of `trueNextEntryId` (empty, Repeat ONE, shuffle position,
     *   linear) and the wrap in `resolveNextIndex`.
     *
     * TA2 (user-observable): The track that the queue screen calls next, the track the engine prepares gaplessly, and the
     *   track a queue edit re-checks against are one and the same under every repeat and shuffle setting.
     *
     * TA3 (semantics): Preserves Rite of the Sounding Track I-ST-5 (the track the queue names next is the track that plays
     *   next) and D2 / G2's "consistent with `peekTrack(1)`" clause (Logis P2-1: under Repeat ONE the next entry is the
     *   current one). Fails if the predicate diverges from `peekTrack(1)` in any one shape.
     */
    @Test
    fun `trueNextEntryId agrees with peekTrack(1) in linear, repeat, shuffle, single and empty queues`() {
        fun assertAgrees(label: String, mgr: QueueManager) {
            assertEquals("$label: trueNextEntryId names peekTrack(1)", entryOf(mgr, mgr.peekTrack(1)), mgr.trueNextEntryId())
        }
        val names = arrayOf("a", "b", "c", "d")

        val linear = QueueManager(tracks(*names))
        for (i in names.indices) { linear.jumpTo(i); assertAgrees("linear@$i", linear) }
        linear.jumpTo(3); assertNull("last track: nothing follows", linear.trueNextEntryId())
        linear.jumpTo(1); assertEquals("linear mid-queue: the next raw entry", linear.nextEntryId(), linear.trueNextEntryId())

        val all = QueueManager(tracks(*names), repeatMode = RepeatMode.ALL)
        for (i in names.indices) { all.jumpTo(i); assertAgrees("all@$i", all) }
        all.jumpTo(3); assertEquals("repeat ALL wraps to the head", 0L, all.trueNextEntryId())

        val one = QueueManager(tracks(*names), repeatMode = RepeatMode.ONE)
        for (i in names.indices) {
            one.jumpTo(i); assertAgrees("one@$i", one)
            assertEquals("repeat ONE names the current entry", one.currentEntryId(), one.trueNextEntryId())
            assertNull("while nextEntryId() stays null", one.nextEntryId())
        }

        val shuffled = QueueManager(tracks(*names), shuffleMode = ShuffleMode.ON, random = kotlin.random.Random(7))
        val order = shuffled.displayOrderSnapshot().first.map { it.request }
        for (request in order) {
            shuffled.jumpTo(shuffled.snapshot().tracks.indexOfFirst { it === request })
            assertAgrees("shuffle@${request.displayName}", shuffled)
        }
        assertNull("end of the shuffle order", shuffled.trueNextEntryId())
        shuffled.setRepeatMode(RepeatMode.ALL)
        assertAgrees("shuffle+ALL at the end", shuffled)
        assertEquals("shuffle+ALL wraps to the first in play order", entryOf(shuffled, order.first()), shuffled.trueNextEntryId())

        val single = QueueManager(tracks("solo"))
        assertNull("one track, Repeat OFF: nothing follows", single.trueNextEntryId())
        single.setRepeatMode(RepeatMode.ALL)
        assertAgrees("single+ALL", single)
        assertEquals("one track under Repeat ALL names itself", single.currentEntryId(), single.trueNextEntryId())

        assertNull("an empty queue has no next", QueueManager(emptyList()).trueNextEntryId())
    }

    // ---- Entry ids are never reused ----

    private fun QueueManager.entryIds(): List<Long> = displayOrderSnapshot().first.map { it.entryId }

    /** Pins that entry ids are disjoint across construction, loadTracks, addTrack, insertAfterCurrent, removeTrack and later loadTracks calls. */
    @Test
    fun `entry ids are never reused across loads, appends, inserts and removals`() {
        val seen = mutableSetOf<Long>()
        fun assertFresh(label: String, ids: List<Long>) {
            assertEquals("$label: ids are unique within the queue", ids.size, ids.toSet().size)
            assertTrue("$label: $ids were minted before ($seen)", ids.none { it in seen })
            seen += ids
        }

        val mgr = QueueManager(tracks("a", "b", "c"))
        assertFresh("constructor", mgr.entryIds())

        mgr.loadTracks(tracks("d", "e", "f", "g"))
        assertFresh("first load", mgr.entryIds())

        val beforeAppend = mgr.entryIds()
        mgr.addTrack(request("h"))
        assertEquals("append keeps the existing ids", beforeAppend, mgr.entryIds().take(beforeAppend.size))
        assertFresh("append", mgr.entryIds() - beforeAppend.toSet())

        val beforeInsert = mgr.entryIds()
        mgr.insertAfterCurrent(tracks("n", "o"))
        val afterInsert = mgr.entryIds()
        assertEquals("insert keeps the existing ids in order", beforeInsert, afterInsert.filter { it in beforeInsert })
        val inserted = afterInsert - beforeInsert.toSet()
        assertEquals("insert adds one id per track", 2, inserted.size)
        assertFresh("insert after current", inserted)

        mgr.loadTracks(tracks("i", "j", "k"))
        assertFresh("second load", mgr.entryIds())

        val beforeRemove = mgr.entryIds()
        mgr.removeTrack(1)
        assertEquals("remove drops only its own id", beforeRemove - beforeRemove[1], mgr.entryIds())

        mgr.loadTracks(tracks("l", "m"))
        assertFresh("load after a removal", mgr.entryIds())

        mgr.loadTracks(tracks("l", "m"))
        assertFresh("the same list loaded again", mgr.entryIds())
    }

    /** Pins that pointerViewAt resolves a held entry id by that id alone: an id absent from the queue gives null, even with a value-equal request queued. */
    @Test
    fun `pointerViewAt - a held id absent from the queue gives null even when a value-equal request is queued`() {
        val mgr = QueueManager(tracks("a", "b", "c"))
        assertNull("an id never minted", mgr.pointerViewAt(99_999L, request("b")))

        val bId = mgr.entryIds()[1]
        mgr.addTrack(request("b"))
        mgr.removeTrack(1)
        assertTrue("fixture: a value-equal b is still queued", mgr.snapshot().tracks.contains(request("b")))
        assertNull("an id that left the queue", mgr.pointerViewAt(bId, request("b")))

        val earlierLoadId = mgr.entryIds()[0]
        mgr.loadTracks(tracks("a", "b", "c"))
        assertNull("an id from an earlier load of the same list", mgr.pointerViewAt(earlierLoadId, request("a")))

        val held = mgr.pointerViewAt(mgr.entryIds()[1], request("not queued"))
        assertNotNull("a present id resolves by that id", held)
        assertEquals(1, held!!.currentIndex)
        assertEquals(request("b"), held.currentTrack)
    }

    /** Pins that pointerViewAt with no entry id resolves the request by identity first, then by value. */
    @Test
    fun `pointerViewAt - a null id resolves by identity, then by value`() {
        val first = request("a")
        val second = request("a")
        val mgr = QueueManager(listOf(first, request("b"), second))

        val byIdentity = mgr.pointerViewAt(null, second)
        assertNotNull(byIdentity)
        assertEquals("the duplicate instance resolves to its own entry", 2, byIdentity!!.currentIndex)
        assertSame(second, byIdentity.currentTrack)
        assertEquals("b", byIdentity.previousTrack?.displayName)
        assertNull(byIdentity.nextTrack)

        val byValue = mgr.pointerViewAt(null, request("b"))
        assertNotNull(byValue)
        assertEquals("a request not queued by identity resolves by value", 1, byValue!!.currentIndex)

        assertNull("a request not queued at all", mgr.pointerViewAt(null, request("not queued")))
    }
}
