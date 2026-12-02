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

package com.voxmachinaaudio.player.data.rooted

import com.voxmachinaaudio.player.data.Song
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [RootedRouteResolution]: what a folder playlist's detail route shows for its id (Rite of the Rooted Scroll, G2,
 * Ergonomicus ruling 1, the missing-rule rule). The cases are the ones that would bounce a listener off a page they
 * have just made, or leave them on a page that no longer exists.
 *
 * Attestation charter: `Doctrine/test_attestation_charter.md` (`attestation.TA1`, `TA2`, `TA3`). Each test carries
 * its own block.
 */
class RootedRouteTest {

    private fun song(id: Long) = Song(
        id = id, title = "T$id", artist = "A", album = "Al", albumId = 1L, durationMs = 1_000L,
        uri = "content://stub/$id", albumArtUri = null, folderPath = "/m", dateAdded = 0L, fileName = "$id.flac",
    )

    private val rule = RootedScroll("r1", "Rock", "/m/Rock", includeSubfolders = false)
    private val view = RootedScrollView(rule, listOf(song(1)), settled = true)

    private fun resolve(
        id: String = "r1",
        rules: List<RootedScroll>? = listOf(rule),
        loaded: Boolean = true,
        unreadable: Boolean = false,
        justCreated: RootedScroll? = null,
        scrolls: RootedScrolls = RootedScrolls.Ready(listOf(view)),
    ) = RootedRouteResolution.resolve(id, rules, loaded, unreadable, justCreated, scrolls)

    /**
     * TA1: Resolves an id present in the rules with a view; asserts Shown with that view.
     * TA2: The listener's playlist opens on its page.
     * TA3: Preserves I6 (the opening order is the view's) and section 5.3 (one view per rule).
     */
    @Test
    fun a_rule_with_a_view_is_shown() {
        assertEquals(RootedRoute.Shown(view), resolve())
    }

    /**
     * TA1: Resolves an id present in the rules while the scrolls are Loading, and while Ready without that id.
     * TA2: Between the rule and its view the page is quiet (pending), never a fallback and never a count.
     * TA3: Preserves I4 and Ergonomicus ruling 1 (a rule with no view yet is Waiting, not Missing).
     */
    @Test
    fun a_rule_with_no_view_yet_waits_with_its_rule() {
        assertEquals(RootedRoute.Waiting(rule), resolve(scrolls = RootedScrolls.Loading))
        assertEquals(RootedRoute.Waiting(rule), resolve(scrolls = RootedScrolls.Ready(emptyList())))
    }

    /**
     * TA1: Resolves an id the rule list does not yet show but `justCreated` carries; with a justCreated of a
     *   different id; and with the rule list null.
     * TA2: A page the listener has just made never bounces them off before the rule list shows it, and a
     *   carried copy of another playlist never holds a different page open.
     * TA3: Preserves Ergonomicus ruling 1 (the missing-rule rule) and FG-4's carried copy.
     */
    @Test
    fun a_just_created_rule_stands_in_until_the_list_shows_it() {
        assertEquals(RootedRoute.Waiting(rule), resolve(rules = emptyList(), justCreated = rule, scrolls = RootedScrolls.Loading))
        assertEquals(RootedRoute.Missing, resolve(rules = emptyList(), justCreated = rule.copy(id = "other")))
        assertEquals(RootedRoute.Waiting(rule), resolve(rules = null, loaded = false, justCreated = rule, scrolls = RootedScrolls.Loading))
    }

    /**
     * TA1: Resolves an absent id with the rules loaded and readable (Missing); not yet loaded (Waiting, no rule);
     *   unreadable (Waiting, no rule); and a null rule list.
     * TA2: A playlist struck elsewhere (or by another surface) takes the listener off its page, but a store that
     *   has not spoken, or cannot be read, never does.
     * TA3: Preserves Ergonomicus ruling 1 and the standing rule "never state absence over an unread store" (I4).
     */
    @Test
    fun a_missing_rule_leaves_the_page_only_when_the_store_has_spoken_readably() {
        assertEquals(RootedRoute.Missing, resolve(id = "gone"))
        assertEquals(RootedRoute.Waiting(null), resolve(id = "gone", loaded = false))
        assertEquals(RootedRoute.Waiting(null), resolve(id = "gone", unreadable = true))
        assertEquals(RootedRoute.Waiting(null), resolve(id = "gone", rules = null, loaded = false))
        assertTrue(resolve(id = "gone", loaded = true, unreadable = false) is RootedRoute.Missing)
    }

    /**
     * TA1: Asks `keptMayOpen` for a Keep answered on the page that asked and still showing the same playlist; on a page
     *   no longer composed; on a page now showing another playlist; and with no current playlist.
     * TA2: When the copy has been kept the listener is told (the Toast is the host's), and is taken to the copy only if
     *   they are still on the page they asked from: a listener who has gone elsewhere (back out, or another playlist
     *   chosen in the two-pane list) is not pulled away.
     * TA3: Preserves the Veritas G2 Fixup A ruling E7 (the Keep result is guarded by the page that asked) and I8 (Keep
     *   writes a manual playlist and nothing else). Catches the mutation that opens the copy unconditionally.
     */
    @Test
    fun a_kept_copy_opens_only_for_the_page_that_asked() {
        assertTrue(RootedRouteResolution.keptMayOpen("r1", "r1", composed = true))
        assertEquals(false, RootedRouteResolution.keptMayOpen("r1", "r1", composed = false))
        assertEquals(false, RootedRouteResolution.keptMayOpen("r1", "r2", composed = true))
        assertEquals(false, RootedRouteResolution.keptMayOpen("r1", null, composed = true))
    }
}
