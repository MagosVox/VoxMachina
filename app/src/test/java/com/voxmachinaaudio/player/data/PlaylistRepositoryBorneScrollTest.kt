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

import com.voxmachinaaudio.player.data.PlaylistRepository.Playlist
import com.voxmachinaaudio.player.data.PlaylistRepository.PlaylistEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Borne Scroll (G1) — the pure companion helpers [PlaylistRepository.appendImported] and
 * [PlaylistRepository.removeGhostAt]. JVM-only, per the [PlaylistRepositoryTest] precedent (the
 * DataStore-bound suspend methods delegate to these). The JSON golden is
 * [PlaylistRepositorySerializerGoldenTest]. `memory/completed/campaign_rite_of_the_borne_scroll.md`
 * §5.3 "Identity", §5.5.7, §7 G1 (items 6 and 10).
 */
class PlaylistRepositoryBorneScrollTest {

    private fun ghost(path: String, title: String? = null, artist: String? = null) =
        PlaylistEntry.Ghost(path, title, artist)

    // ---- appendImported ----

    /**
     * TA1: Appends an import to a list holding two playlists and inspects the returned pair.
     * TA2: The playlist the listener is taken to after an import is the one just imported — the pair
     *   carries the new playlist itself, so nothing is guessed by name.
     * TA3: Preserves I6 (import creates, never modifies; the created id is the write's own) and §3 D9.
     */
    @Test
    fun `appendImported returns the created playlist and leaves the others untouched`() {
        val a = Playlist("a", "Rock", listOf(PlaylistEntry.Resolved(1)))
        val b = Playlist("b", "Jazz", emptyList())
        val entries = listOf<PlaylistEntry>(PlaylistEntry.Resolved(7), ghost("/x.flac", "X", null))
        val (updated, created) = PlaylistRepository.appendImported(listOf(a, b), "Pop", entries)
        assertEquals(listOf(a, b, created), updated)
        assertSame(a, updated[0])
        assertSame(b, updated[1])
        assertEquals("Pop", created.name)
        assertEquals(entries, created.entries)
        assertTrue(created.id.isNotEmpty() && created.id != "a" && created.id != "b")
    }

    /**
     * TA1: Appends an import named "Mix" to lists already holding "Mix", then also "Mix (2)".
     * TA2: Importing a playlist whose name is taken makes "Mix (2)", "Mix (3)" — and the returned
     *   playlist is that new one, never the existing "Mix".
     * TA3: Preserves `importPlaylist`'s name de-duplication (§4 Kept) and §3 D9 (the old by-name lookup
     *   returned the EXISTING playlist after a clash).
     */
    @Test
    fun `appendImported de-duplicates the name and returns the new playlist, not the clashing one`() {
        val mix = Playlist("m1", "Mix", emptyList())
        val (one, created1) = PlaylistRepository.appendImported(listOf(mix), "Mix", emptyList())
        assertEquals("Mix (2)", created1.name)
        assertNotSame(mix, created1)
        val (two, created2) = PlaylistRepository.appendImported(one, "Mix", emptyList())
        assertEquals("Mix (3)", created2.name)
        assertEquals(listOf("Mix", "Mix (2)", "Mix (3)"), two.map { it.name })
        assertEquals(mix, two.first())
    }

    /**
     * TA1: Appends to an empty list, with an empty entry list.
     * TA2: Importing an empty playlist file into a fresh library creates one empty playlist.
     * TA3: Preserves §5.3 "Empty files" at the repository seam.
     */
    @Test
    fun `appendImported onto nothing creates the one empty playlist`() {
        val (updated, created) = PlaylistRepository.appendImported(emptyList(), "Empty", emptyList())
        assertEquals(listOf(created), updated)
        assertEquals(emptyList<PlaylistEntry>(), created.entries)
    }

    // ---- removeGhostAt ----

    /**
     * TA1: Removes the Ghost at index 2 of a list holding three Ghosts with an identical empty path.
     * TA2: Swiping one of several identical "Deleted track" rows removes exactly the row swiped, not
     *   the first of them.
     * TA3: Preserves §5.5.7 (compare-and-remove at the entry index) and I2's empty-path Ghosts.
     */
    @Test
    fun `only the indexed empty-path Ghost goes`() {
        val g = ghost("", null, null)
        val keepA = ghost("", "A", null)
        val entries = listOf<PlaylistEntry>(g, keepA, g, PlaylistEntry.Resolved(5), g)
        val out = PlaylistRepository.removeGhostAt(entries, 2, g)
        assertEquals(listOf<PlaylistEntry>(g, keepA, PlaylistEntry.Resolved(5), g), out)
        assertNotSame(entries, out)
        val out0 = PlaylistRepository.removeGhostAt(entries, 0, g)
        assertEquals(listOf<PlaylistEntry>(keepA, g, PlaylistEntry.Resolved(5), g), out0)
    }

    /**
     * TA1: Removes at a stale index (a different entry now sits there), at an out-of-range index, at a
     *   negative index, and at an index holding a Resolved entry.
     * TA2: A swipe on a row that the list has since shifted away from does nothing, instead of deleting
     *   whatever slid into that place.
     * TA3: Preserves §5.5.7 "deletes only when the entry there is still a Ghost equal to the one shown"
     *   and the reference-equality refusal contract of the sibling helpers.
     */
    @Test
    fun `a stale or invalid index refuses and returns the list itself`() {
        val g = ghost("/p.flac", "T", "A")
        val entries = listOf<PlaylistEntry>(PlaylistEntry.Resolved(1), g, ghost("/q.flac"))
        assertSame(entries, PlaylistRepository.removeGhostAt(entries, 0, g))
        assertSame(entries, PlaylistRepository.removeGhostAt(entries, 2, g))
        assertSame(entries, PlaylistRepository.removeGhostAt(entries, 3, g))
        assertSame(entries, PlaylistRepository.removeGhostAt(entries, -1, g))
        assertSame(entries, PlaylistRepository.removeGhostAt(entries, 1, ghost("/p.flac", "T", "other")))
        assertEquals(listOf(entries[0], entries[2]), PlaylistRepository.removeGhostAt(entries, 1, g))
    }
}
