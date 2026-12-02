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

package com.voxmachinaaudio.player.ui.viewmodel

import com.voxmachinaaudio.player.data.PlaylistRepository.Playlist
import com.voxmachinaaudio.player.data.PlaylistRepository.PlaylistEntry
import com.voxmachinaaudio.player.data.Song
import com.voxmachinaaudio.player.data.rooted.RootedScroll
import com.voxmachinaaudio.player.data.rooted.RootedScrollView
import com.voxmachinaaudio.player.data.rooted.RootedScrolls
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [RootedExport]: what an export may write and when it may start (Rite of the Rooted
 * Scroll, G2, §5.6, F1, FG-2). The host's selection list and the ViewModel's writer build the same list through
 * [RootedExport.exportable], so these pure cases are the whole contract.
 *
 * Attestation charter: `Doctrine/test_attestation_charter.md` (`attestation.TA1`, `TA2`, `TA3`). Each test carries
 * its own block.
 */
class RootedExportTest {

    private fun song(id: Long) = Song(
        id = id, title = "T$id", artist = "A", album = "Al", albumId = 1L, durationMs = 1_000L,
        uri = "content://stub/$id", albumArtUri = null, folderPath = "/Music", dateAdded = 0L, fileName = "$id.flac",
    )

    private fun rule(id: String, name: String = id) = RootedScroll(id, name, "/Music/$id", includeSubfolders = false)
    private fun view(id: String, members: List<Song>, settled: Boolean) = RootedScrollView(rule(id), members, settled)
    private val manual = listOf(
        Playlist("m1", "Mine", listOf(PlaylistEntry.Resolved(9L))),
        Playlist("m2", "Mine too", emptyList()),
    )

    /**
     * TA1: Builds a Ready set with one Members view, one Pending view and one NoTracks view beside two manual
     *   playlists; asserts the result is the manual list in order followed by ONLY the Members scroll as a
     *   playlist with the rule's id and name and its members as Resolved entries in the view's order.
     * TA2: Exporting offers the listener's folder playlists that have tracks, after their own playlists, and
     *   never a folder playlist that would write an empty file or that is still waiting for the library.
     * TA3: Preserves Rooted Scroll §5.6 and F1 (a scroll exports as its derived members at that moment, as a
     *   plain playlist), and I9 (what is written is what the view held).
     */
    @Test
    fun exportable_is_the_manual_playlists_then_only_the_scrolls_in_Members() {
        val scrolls = RootedScrolls.Ready(
            listOf(
                view("pending", emptyList(), settled = false),
                view("full", listOf(song(3), song(1), song(2)), settled = false),
                view("empty", emptyList(), settled = true),
            ),
        )
        val out = RootedExport.exportable(manual, scrolls, unreadable = false)
        assertEquals(listOf("m1", "m2", "full"), out.map { it.id })
        val transient = out.last()
        assertEquals("full", transient.name)
        assertEquals(listOf<PlaylistEntry>(PlaylistEntry.Resolved(3L), PlaylistEntry.Resolved(1L), PlaylistEntry.Resolved(2L)), transient.entries)
    }

    /**
     * TA1: Calls `exportable` with the scrolls Loading, with them Ready but the store unreadable, and with no
     *   scrolls at all; asserts the manual list comes back unchanged each time.
     * TA2: While the folder playlists cannot be known, or their store cannot be read, an export of the
     *   listener's own playlists still works and offers nothing it cannot vouch for.
     * TA3: Preserves FG-2 ("an unreadable scroll store never holds the manual playlists' export hostage") and I4.
     */
    @Test
    fun exportable_is_the_manual_list_alone_while_loading_unreadable_or_empty() {
        val ready = RootedScrolls.Ready(listOf(view("full", listOf(song(1)), settled = true)))
        assertEquals(manual, RootedExport.exportable(manual, RootedScrolls.Loading, unreadable = false))
        assertEquals(manual, RootedExport.exportable(manual, ready, unreadable = true))
        assertEquals(manual, RootedExport.exportable(manual, RootedScrolls.Ready(emptyList()), unreadable = false))
    }

    /**
     * TA1: Enumerates all sixteen combinations of the four flags and compares `gateOpen` with the written
     *   formula `manual && (rooted || unreadable) && ready`; then names the cases that matter.
     * TA2: Export and the restored selection wait for the playlists, the folder playlists (or the word that
     *   they cannot be read) and a library that can be trusted; a selection restored after process death is
     *   never pruned to nothing before all three have spoken, and an unreadable store never blocks the manual export.
     * TA3: Preserves FG-2 (the amended gate) and the Borne Scroll gate `manualLoaded && librarySongsReady`
     *   (D-RESCAN-GHOST-FLASH), which the amended gate contains.
     */
    @Test
    fun gateOpen_is_manual_and_rooted_or_unreadable_and_library_ready() {
        val bools = listOf(false, true)
        for (m in bools) for (r in bools) for (u in bools) for (l in bools) {
            assertEquals("m=$m r=$r u=$u l=$l", m && (r || u) && l, RootedExport.gateOpen(m, r, u, l))
        }
        assertTrue("unreadable store opens the gate", RootedExport.gateOpen(true, false, true, true))
        assertFalse("rules not yet spoken", RootedExport.gateOpen(true, false, false, true))
        assertFalse("library not ready", RootedExport.gateOpen(true, true, false, false))
        assertFalse("manual not loaded", RootedExport.gateOpen(false, true, false, true))
    }

    private fun ready(overSettled: Boolean) = RootedScrolls.Ready(emptyList(), overSettledLibrary = overSettled)

    /**
     * TA1: Calls `pruneGateOpen` for every combination of the four read flags, with the scrolls Loading, Ready
     *   over an unsettled or untrusted list (`overSettledLibrary = false`), and Ready over a trusted, settled
     *   list; asserts it is open only when the export gate is open AND (the store is unreadable OR the scrolls are
     *   Ready over a settled list).
     * TA2: A selection restored after the app was killed that names a folder playlist is not pruned while the
     *   folder playlists' views are still a pass behind the rules, or were derived over a rescan's rebuild window
     *   or before the scan settled; it is pruned once the views are current, or once the store is declared
     *   unreadable (no folder playlist is offered then, so its id is rightly dropped).
     * TA3: Preserves the Senioris ruling on the prune race (Veritas G2: the prune additionally waits for the
     *   views; the EXPORT gate `gateOpen` is unchanged) and I10 (a restored selection is held until the lists have
     *   spoken). Catches the mutation that makes `pruneGateOpen` equal `gateOpen`.
     */
    @Test
    fun pruneGateOpen_adds_current_views_to_the_export_gate_and_leaves_the_export_gate_alone() {
        val bools = listOf(false, true)
        val scrollsCases = listOf(RootedScrolls.Loading, ready(false), ready(true))
        for (m in bools) for (r in bools) for (u in bools) for (l in bools) for (s in scrollsCases) {
            val expected = RootedExport.gateOpen(m, r, u, l) &&
                (u || (s is RootedScrolls.Ready && s.overSettledLibrary))
            assertEquals("m=$m r=$r u=$u l=$l s=$s", expected, RootedExport.pruneGateOpen(m, r, u, l, s))
        }
        // The race itself: rules and library have spoken, the views are a pass behind.
        assertTrue("export gate is open", RootedExport.gateOpen(true, true, false, true))
        assertFalse("prune waits on the views (Loading)", RootedExport.pruneGateOpen(true, true, false, true, RootedScrolls.Loading))
        assertFalse("prune waits on the views (rebuild or unsettled pass)", RootedExport.pruneGateOpen(true, true, false, true, ready(false)))
        assertTrue("prune opens over current views", RootedExport.pruneGateOpen(true, true, false, true, ready(true)))
        assertTrue("unreadable store opens the prune without views", RootedExport.pruneGateOpen(true, false, true, true, RootedScrolls.Loading))
    }
}
