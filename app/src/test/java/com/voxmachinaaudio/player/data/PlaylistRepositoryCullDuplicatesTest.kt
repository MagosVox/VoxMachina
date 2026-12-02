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

package com.voxmachinaaudio.player.data

import com.voxmachinaaudio.player.data.PlaylistRepository.PlaylistEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

/**
 * The pure transform behind Clean Up Duplicates, [PlaylistRepository.Companion.cullDuplicates] (Rite of the
 * Culled Echo, Gate 1, B1). Plain JVM: the function takes and returns entry lists, no Context, no DataStore.
 * The write that wraps it is covered in [PlaylistRepositoryCullDuplicatesStoreTest].
 *
 * Notation: letters are Resolved songIds (A=1, B=2, C=3, N=9), `G1`/`G2` are Ghost entries.
 */
class PlaylistRepositoryCullDuplicatesTest {

    private fun r(id: Long) = PlaylistEntry.Resolved(id)
    private fun ghost(path: String, title: String? = null, artist: String? = null) =
        PlaylistEntry.Ghost(path, title, artist)

    private val a = 1L
    private val b = 2L
    private val c = 3L
    private val n = 9L

    /**
     * TA1 (what tested): `cullDuplicates([A,B,A,A], drop = {}, collapse = {A})` returns `[A,B]`: the
     *   first A stays in its place, the two later A's are dropped, B is untouched.
     * TA2 (user-observable): a listener who has the same track in a playlist three times and runs Clean Up
     *   Duplicates is left with one copy, the one that was first in the list, in its original position.
     * TA3 (semantics): campaign doc Rulings F1 (first occurrence survives) and B1; library.L1 (the removal
     *   is the explicit act the listener consented to in the preview).
     */
    @Test
    fun `a repeated song collapses to its first occurrence`() {
        val out = PlaylistRepository.cullDuplicates(listOf(r(a), r(b), r(a), r(a)), emptySet(), setOf(a))
        assertEquals(listOf(r(a), r(b)), out)
    }

    /**
     * TA1 (what tested): `cullDuplicates([A,G1,A,G2], drop = {}, collapse = {A})` where G1 and G2 are
     *   Ghosts (one pair sharing an identical path, title and artist; one with an empty path and no
     *   display fields) returns `[A,G1,G2]`: both Ghosts survive in order, only the repeated Resolved goes.
     * TA2 (user-observable): tracks shown as unavailable (greyed missing files) are never removed by
     *   Clean Up Duplicates, even when two of them look identical; only the repeat of a playable track goes.
     * TA3 (semantics): campaign doc Rulings F2 (Ghosts out of scope, kept in place) and B1.
     */
    @Test
    fun `ghost entries are never culled, even when identical`() {
        val g1 = ghost("/old/x.flac", "X", "Y")
        val g2 = ghost("/old/x.flac", "X", "Y")
        val g3 = ghost("", null, null)
        val out = PlaylistRepository.cullDuplicates(listOf(r(a), g1, r(a), g2, g3), emptySet(), setOf(a))
        assertEquals(listOf(r(a), g1, g2, g3), out)

        val ghostsOnly = listOf<PlaylistEntry>(g1, g2, g3, g3)
        assertSame(ghostsOnly, PlaylistRepository.cullDuplicates(ghostsOnly, emptySet(), setOf(a)))
    }

    /**
     * TA1 (what tested): `cullDuplicates([N,C], drop = {N}, collapse = {})` returns `[C]`: a logical-group
     *   non-canonical songId named in `dropSongIds` is removed wholesale with no repeats involved.
     * TA2 (user-observable): the cross-file duplicate cleanup that shipped in the Rite of Collation still
     *   works: the lesser copy of a track is removed from the playlist and the preferred copy stays.
     * TA3 (semantics): campaign doc B1 (drop set = today's behaviour) and the Logis primary falsifier;
     *   preserves the songId-scoped removal outcome of the `removeSong` contract (Magos Juris P2 v8).
     */
    @Test
    fun `a dropped cross-copy songId is removed and its canonical kept`() {
        val out = PlaylistRepository.cullDuplicates(listOf(r(n), r(c)), setOf(n), emptySet())
        assertEquals(listOf(r(c)), out)
    }

    /**
     * TA1 (what tested): `cullDuplicates([N,C,C,N,A,A,G], drop = {N}, collapse = {C,A})` returns
     *   `[C,A,G]`: every N goes (drop is wholesale, both occurrences), the later C and A go, the first C and
     *   first A and the trailing Ghost remain in original order.
     * TA2 (user-observable): one Apply removes the lesser copies and the extra repeats together, in a list
     *   that mixes both kinds, and what is left is each track once in its original order, plus the
     *   unavailable entry.
     * TA3 (semantics): campaign doc B1 and Ruling F3 (one atomic value transform, one write).
     */
    @Test
    fun `drop and collapse apply together in one pass`() {
        val g = ghost("/g.flac", "G", null)
        val out = PlaylistRepository.cullDuplicates(
            listOf(r(n), r(c), r(c), r(n), r(a), r(a), g),
            setOf(n),
            setOf(c, a),
        )
        assertEquals(listOf(r(c), r(a), g), out)
    }

    /**
     * TA1 (what tested): `cullDuplicates` with a collapse set naming a songId that occurs once (and a
     *   drop set naming a songId that is absent), then with both sets empty, over lists that do hold
     *   repeats of un-named songs; asserts the SAME list reference comes back each time (`assertSame`).
     * TA2 (user-observable): when Apply has nothing to remove the playlist is not rewritten, so it does not
     *   churn storage or disturb the open list.
     * TA3 (semantics): campaign doc B1 no-op contract (same reference on no change, the write-skip signal
     *   shared with `moveResolvedAtomic` / `removeResolvedAtomic` / `removeGhostAt`).
     */
    @Test
    fun `no change returns the same list reference`() {
        val withRepeat = listOf<PlaylistEntry>(r(a), r(b), r(a))
        assertSame(withRepeat, PlaylistRepository.cullDuplicates(withRepeat, emptySet(), setOf(b)))
        assertSame(withRepeat, PlaylistRepository.cullDuplicates(withRepeat, setOf(99L), emptySet()))
        assertSame(withRepeat, PlaylistRepository.cullDuplicates(withRepeat, emptySet(), emptySet()))

        val empty = emptyList<PlaylistEntry>()
        assertSame(empty, PlaylistRepository.cullDuplicates(empty, setOf(a), setOf(b)))
    }

    /**
     * TA1 (what tested): `cullDuplicates([A,B,A,B,B], drop = {}, collapse = {A})` returns `[A,B,B,B]`:
     *   the later A is gone; B, repeated but not named, keeps all three copies.
     * TA2 (user-observable): Clean Up Duplicates removes only the tracks the preview listed; a track the
     *   preview did not name is never touched, even if it also repeats.
     * TA3 (semantics): library.L1 (consent: nothing unseen is removed) and campaign doc B2 ("the
     *   transform touches only the songIds the preview listed").
     */
    @Test
    fun `a repeat not named in the collapse set is kept`() {
        val out = PlaylistRepository.cullDuplicates(listOf(r(a), r(b), r(a), r(b), r(b)), emptySet(), setOf(a))
        assertEquals(listOf(r(a), r(b), r(b), r(b)), out)
    }
}
