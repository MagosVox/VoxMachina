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

import com.voxmachinaaudio.player.engine.session.PassageAdmission
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The pure tempo order. Every expected list of picks is worked out by hand. */
class BeatOrderTest {

    private fun ends(head: Double, tail: Double) = BeatOrder.Ends(headPeriodSec = head, tailPeriodSec = tail)

    /** A song whose head matches nothing here and whose tail is 0.5 s. */
    private val other = ends(2.0, 0.5)
    private val current = ends(3.0, 0.5)

    private fun assertPicks(expected: List<Int>, current: BeatOrder.Ends?, upcoming: List<BeatOrder.Ends?>) =
        assertArrayEquals(expected.toIntArray(), BeatOrder.picks(current, upcoming))

    /**
     * TA1: empty, one and two upcoming songs, with and without a match.
     * TA2: a short queue is shuffled without a crash, and a matching song still comes first.
     * TA3: local contract: one pick per place, each inside what remains.
     */
    @Test
    fun `short queues`() {
        assertPicks(emptyList(), current, emptyList())
        assertPicks(listOf(0), current, listOf(other))
        assertPicks(listOf(0), null, listOf(null))
        assertPicks(listOf(1, 0), current, listOf(other, ends(0.5, 0.9)))
        assertPicks(listOf(0, 0), current, listOf(other, other))
    }

    /**
     * TA1: 600 upcoming songs with no beat; asserts 600 picks, all 0.
     * TA2: a long queue loses no song in the order; the cap on how much is arranged is the caller's.
     * TA3: local contract: one pick per upcoming song.
     */
    @Test
    fun `picks cover every song given`() {
        assertPicks(List(600) { 0 }, null, List(600) { null })
    }

    /**
     * TA1: the only match standing tenth, then eleventh; asserts it is taken at once in the first case, and in the second
     *   only when it has come within ten places.
     * TA2: the order stays random: no song is pulled forward from further than ten places.
     * TA3: queue.Q10: each place takes from the ten earliest remaining.
     */
    @Test
    fun `the look ahead is ten places`() {
        val match = ends(0.5, 0.9)
        assertPicks(listOf(9) + List(9) { 0 }, current, List(9) { other } + match)
        assertPicks(listOf(0, 9) + List(9) { 0 }, current, List(10) { other } + match)
    }

    /**
     * TA1: several matches in the window, and songs with no beat before and after; asserts the first match is taken and
     *   everything else keeps its relative order.
     * TA2: songs without a beat map keep their random place among themselves.
     * TA3: queue.Q10: the first that matches, else the earliest remaining.
     */
    @Test
    fun `the first match wins and the rest keep their order`() {
        assertPicks(listOf(1, 0, 0), current, listOf(null, ends(0.5, 0.9), ends(0.5, 0.9)))
        assertPicks(listOf(0, 0, 0), current, listOf(null, null, null))
        assertPicks(listOf(0, 0, 0), null, listOf(other, ends(0.5, 0.5), null))
        // The current song has no beat: the first is taken as it stands, and its tail drives the next place.
        assertPicks(listOf(0, 1, 0), null, listOf(other, null, ends(0.5, 0.9)))
    }

    /**
     * TA1: a chain in which each song's head matches only the tail of the one before it, head and tail always different;
     *   asserts the chain is followed.
     * TA2: the change that is matched is the one heard: the end of a song against the start of the next.
     * TA3: queue.Q10: head tempo against the tail of the track before.
     */
    @Test
    fun `the tail of the song taken drives the next place`() {
        // Tail 0.5; remaining heads 0.6, none, 0.4, 0.5: takes the 0.5 (tail 0.4), then the 0.4 (tail 0.6), then the 0.6.
        assertPicks(
            listOf(3, 2, 0, 0),
            ends(0.7, 0.5),
            listOf(ends(0.6, 0.8), null, ends(0.4, 0.6), ends(0.5, 0.4)),
        )
    }

    /**
     * TA1: the tempo ratio at both limits and just beyond them, through the order and through the match test; a period
     *   of 0 on either side.
     * TA2: only tempos the crossfade can actually match are preferred, and a song without a steady beat never is.
     * TA3: queue.Q10 and the crossfade's own stretch limit of a tenth.
     */
    @Test
    fun `the tempo limit`() {
        for (tail in listOf(0.55, 0.45, 0.5)) {
            assertPicks(listOf(1, 0), ends(3.0, tail), listOf(other, ends(0.5, 0.9)))
            assertTrue("$tail", PassageAdmission.tempoMatches(tail, 0.5))
        }
        for (tail in listOf(0.5505, 0.4495, 0.0)) {
            assertPicks(listOf(0, 0), ends(3.0, tail), listOf(other, ends(0.5, 0.9)))
            assertFalse("$tail", PassageAdmission.tempoMatches(tail, 0.5))
        }
        assertPicks(listOf(0, 0), current, listOf(other, ends(0.0, 0.9)))
        assertFalse(PassageAdmission.tempoMatches(0.5, 0.0))
    }
}
