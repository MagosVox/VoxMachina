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
 * Regression for the refactor that routed [QueueManager.advanceTo] through the new [QueueManager.indexOfTrack]
 * (Woven Passage G1c fold round 2): the mapping is unchanged - reference identity first (a duplicate resolves to
 * the item's own queue position), then value equality for a reconstructed track, else absent - and the shuffle
 * position is re-pinned as before. Plain JVM, REAL [QueueManager]; no fakes (TA3).
 * Attestation standard: `Doctrine/test_attestation_charter.md`.
 */
class QueueManagerIndexOfTrackAdvanceToTest {

    private fun track(name: String) = OneFilePlaybackRequest(uriString = "content://test/$name", displayName = name)

    /**
     * TA1 (what tested): Shuffle OFF, queue [d1, x, d2, y] where d1 and d2 are EQUAL but distinct instances.
     *   `indexOfTrack(d1)` is 0, `indexOfTrack(d2)` is 2 (identity beats the earlier equal twin); a fresh instance
     *   equal to d1 maps to 0 (equality fallback, first match); a track not in the queue maps to -1. `advanceTo(d2)`
     *   returns true and lands on index 2 with `currentTrack()` the same reference as d2; `advanceTo(equal copy of
     *   x)` lands on 1; `advanceTo(absent)` returns false and leaves the pointer where it was.
     *
     * TA2 (user-observable): A queue holding the same song twice plays and resumes the entry the listener chose,
     *   not the first copy; a track rebuilt from the same file still finds its place.
     *
     * TA3 (semantics): Preserves SovereignCadence SC24 (advanceTo by identity first, equality fallback). Fails if
     *   the refactor made equality win, dropped the fallback, or let an absent track move the pointer.
     */
    @Test
    fun `indexOfTrack and advanceTo resolve identity first, then equality, else nothing`() {
        val d1 = track("d"); val d2 = track("d"); val x = track("x"); val y = track("y")
        assertEquals(d1, d2)
        val m = QueueManager(listOf(d1, x, d2, y))
        assertEquals(0, m.indexOfTrack(d1))
        assertEquals(2, m.indexOfTrack(d2))
        assertEquals(0, m.indexOfTrack(track("d")))
        assertEquals(-1, m.indexOfTrack(track("absent")))

        assertTrue(m.advanceTo(d2))
        assertEquals(2, m.snapshot().currentIndex)
        assertSame(d2, m.currentTrack())
        assertTrue(m.advanceTo(track("x")))
        assertEquals(1, m.snapshot().currentIndex)
        assertFalse(m.advanceTo(track("absent")))
        assertEquals("an absent track leaves the pointer", 1, m.snapshot().currentIndex)
    }

    /**
     * TA1 (what tested): Shuffle ON (seeded), same duplicate queue. `advanceTo(d2)` lands on raw index 2 and
     *   `advanceTo(d1)` on 0 under shuffle too (identity). Then the shuffle position is re-pinned: from the
     *   starting entry X with next N, `advanceTo(N)` then `advanceTo(X)` restores `nextTrack()` to N (the position,
     *   not merely the index, followed the call). Every track of a shuffled queue is reachable by `advanceTo` and
     *   becomes `currentTrack()` by reference.
     *
     * TA2 (user-observable): With shuffle on, jumping to an entry or returning to the track just left keeps the
     *   shuffled order that follows it.
     *
     * TA3 (semantics): Preserves queue Law Q8 (advanceTo re-pins the shuffle position) through the refactor. Fails
     *   if the shuffle position stops following the index, or identity is lost under shuffle.
     */
    @Test
    fun `advanceTo under shuffle keeps identity and re-pins the shuffle position`() {
        val d1 = track("d"); val d2 = track("d"); val x = track("x"); val y = track("y")
        val dup = QueueManager(listOf(d1, x, d2, y), shuffleMode = ShuffleMode.ON, random = kotlin.random.Random(11))
        assertTrue(dup.advanceTo(d2)); assertEquals(2, dup.snapshot().currentIndex); assertSame(d2, dup.currentTrack())
        assertTrue(dup.advanceTo(d1)); assertEquals(0, dup.snapshot().currentIndex); assertSame(d1, dup.currentTrack())

        val a = track("a"); val b = track("b"); val c = track("c"); val e = track("e")
        val all = listOf(a, b, c, e)
        val m = QueueManager(all, shuffleMode = ShuffleMode.ON, random = kotlin.random.Random(7))
        val start = m.currentTrack()!!
        val next = m.nextTrack()!!
        assertTrue(m.advanceTo(next)); assertSame(next, m.currentTrack())
        assertTrue(m.advanceTo(start))
        assertSame("the shuffle position followed the return", next, m.nextTrack())
        all.forEach { t -> assertTrue(m.advanceTo(t)); assertSame(t, m.currentTrack()) }
    }
}
