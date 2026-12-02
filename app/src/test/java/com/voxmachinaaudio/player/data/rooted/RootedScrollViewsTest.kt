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
import org.junit.Test

/**
 * [RootedScrollViews.derive] and the one display-state function. The scenarios are the ones that decide
 * whether a listener ever sees "no tracks" or a count of 0 untruthfully (I4): a scan in flight, a restored
 * device with an empty table, a rescan's wipe and refill, and a drive that is absent.
 *
 * Attestation charter: `Doctrine/test_attestation_charter.md` (`attestation.TA1`, `TA2`, `TA3`). Each
 * test carries its own block.
 */
class RootedScrollViewsTest {

    private fun song(id: Long, folderPath: String) = Song(
        id = id,
        title = "T$id",
        artist = "Artist",
        album = "Album",
        albumId = 1L,
        durationMs = 200_000L,
        uri = "content://stub/$id",
        albumArtUri = null,
        folderPath = folderPath,
        dateAdded = 0L,
        fileName = "$id.flac",
    )

    private val rock = RootedScroll("r1", "Rock", "/Music/Rock", includeSubfolders = true)
    private val jazz = RootedScroll("r2", "Jazz", "/Music/Jazz", includeSubfolders = true)

    private fun stateOf(rules: List<RootedScroll>, songs: List<Song>, settled: Boolean): List<RootedDisplayState> =
        RootedScrollViews.derive(rules, songs, settled).map(RootedScrollViews::displayState)

    /**
     * TA1: Derives views for two rules, one with matching rows and one without, over a settled library;
     *   asserts the rules' order, each member list, and the settled flag carried on each view.
     * TA2: Each scroll on the Playlists tab shows its own tracks, in the order the rules were made.
     * TA3: Preserves Rooted Scroll §5.3 (`derive(rules, songs, settled): List<RootedScrollView>`) and I2.
     */
    @Test
    fun derive_yields_one_view_per_rule_in_rule_order_with_its_members() {
        val songs = listOf(song(1, "/Music/Rock"), song(2, "/Music/Rock/Live"), song(3, "/Podcasts"))
        val views = RootedScrollViews.derive(listOf(jazz, rock), songs, settled = true)
        assertEquals(listOf(jazz, rock), views.map { it.rule })
        assertEquals(emptyList<Long>(), views[0].members.map { it.id })
        assertEquals(listOf(1L, 2L), views[1].members.map { it.id })
        assertEquals(listOf(true, true), views.map { it.settled })
    }

    /**
     * TA1: Derives over an empty library while the scan is not settled (a scan in flight), and asserts
     *   Pending; then the same with a library that has members, asserting Members regardless of settledness.
     * TA2: While the library is still being read, a scroll says nothing about its contents: no count of
     *   0 and no "no tracks"; and a scroll that has tracks shows them even mid-scan.
     * TA3: Preserves I4 (no NoTracks or count of 0 unless the library is loaded AND settled) and §5.3
     *   (Pending = empty and not settled; Members = non-empty).
     */
    @Test
    fun an_empty_library_while_scanning_is_Pending_and_members_win_over_settledness() {
        assertEquals(listOf(RootedDisplayState.PENDING), stateOf(listOf(rock), emptyList(), settled = false))
        val songs = listOf(song(1, "/Music/Rock"))
        assertEquals(listOf(RootedDisplayState.MEMBERS), stateOf(listOf(rock), songs, settled = false))
        assertEquals(listOf(RootedDisplayState.MEMBERS), stateOf(listOf(rock), songs, settled = true))
    }

    /**
     * TA1: Derives rules that exist (read from the store) over an empty table with the first scan not yet
     *   complete, which is what a restored device presents, and asserts Pending for every rule.
     * TA2: After a phone restore the listener's scrolls do not announce that their folders are empty
     *   while the library is still being rebuilt; they wait, then fill.
     * TA3: Preserves I4 and Rooted Scroll §5.3 (a restored device whose Room is empty reads Pending,
     *   never NoTracks) and the standing ruling "never hide truth": silence is not a claim of absence.
     */
    @Test
    fun a_restored_device_with_rules_and_an_empty_unscanned_library_is_Pending_for_every_rule() {
        assertEquals(
            listOf(RootedDisplayState.PENDING, RootedDisplayState.PENDING),
            stateOf(listOf(rock, jazz), emptyList(), settled = false),
        )
    }

    /**
     * TA1: Derives a rule with no matching row over a library that is settled (scan complete, not
     *   scanning), asserts NoTracks; and with one unrelated row present, asserts NoTracks still.
     * TA2: Only when the Engine has finished reading the library and the folder truly holds nothing does
     *   the scroll say that no tracks from the folder are in the library.
     * TA3: Preserves I4 and Rooted Scroll §5.3/§5.5 (NoTracks = empty and settled) and F4 (the scroll
     *   stays; it is not deleted).
     */
    @Test
    fun NoTracks_appears_only_when_empty_and_settled() {
        assertEquals(listOf(RootedDisplayState.NO_TRACKS), stateOf(listOf(rock), emptyList(), settled = true))
        assertEquals(
            listOf(RootedDisplayState.NO_TRACKS),
            stateOf(listOf(rock), listOf(song(1, "/Podcasts")), settled = true),
        )
    }

    /**
     * TA1: Derives the same rule across a rescan's sequence: full library settled; the wipe (empty library,
     *   scanning); the first partial refill still scanning with the folder not yet back; the refilled,
     *   settled library; asserts Members, Pending, Pending, Members.
     * TA2: During a Force Rescan the scroll quietly empties and refills; it never claims its folder is
     *   gone, and it is whole again when the rescan ends.
     * TA3: Preserves I4 and Rooted Scroll §5.3 ("No latch": the list empties and refills as every
     *   library surface does; "derive, don't latch").
     */
    @Test
    fun across_a_rescan_a_scroll_reads_Members_then_Pending_then_Members() {
        val full = listOf(song(1, "/Music/Rock"), song(2, "/Music/Jazz"))
        val partial = listOf(song(2, "/Music/Jazz"))
        val sequence = listOf(
            stateOf(listOf(rock), full, settled = true),
            stateOf(listOf(rock), emptyList(), settled = false),
            stateOf(listOf(rock), partial, settled = false),
            stateOf(listOf(rock), full, settled = true),
        ).map { it.single() }
        assertEquals(
            listOf(
                RootedDisplayState.MEMBERS,
                RootedDisplayState.PENDING,
                RootedDisplayState.PENDING,
                RootedDisplayState.MEMBERS,
            ),
            sequence,
        )
    }

    /**
     * TA1: Derives a rule over rows that sit on an unreachable root (the physical feed still carries them),
     *   plus rows elsewhere, settled; asserts the rows are members and the scroll reads Members.
     * TA2: Unplugging a drive does not make a scroll over that drive say it holds no tracks: its tracks are
     *   listed (and later shown unavailable), never counted as gone.
     * TA3: Preserves I11 (a member on an unreachable root is listed and unavailable, never counted as
     *   absence) and LR6 (an authored reference persists while its drive is absent): `derive` removes no
     *   member for an unreachable root (the unreachable ids only mark `unavailable`, below).
     */
    @Test
    fun rows_on_an_unreachable_root_are_members() {
        val unplugged = listOf(song(1, "/storage/ABCD-1234/Music/Rock"), song(2, "/storage/ABCD-1234/Music/Rock/Live"))
        val onDrive = RootedScroll("d", "Drive", "/storage/ABCD-1234/Music/Rock", includeSubfolders = true)
        val views = RootedScrollViews.derive(listOf(onDrive), unplugged, settled = true)
        assertEquals(listOf(1L, 2L), views.single().members.map { it.id })
        assertEquals(RootedDisplayState.MEMBERS, RootedScrollViews.displayState(views.single()))
    }

    /**
     * TA1: Derives two rules over four rows with an unreachable-id set naming one member of the first rule, one
     *   id that is no member of any rule, and (separately) with the default empty set; asserts each view's
     *   `unavailable` is exactly its own members that are in the set, in member order, that the members
     *   themselves are unchanged by the set, and that an empty set leaves every view's `unavailable` empty.
     * TA2: A folder playlist's card ("N unavailable") and its page (the unavailable rows) read the SAME list off
     *   the view, so the card's number is the page's row count; a track on a drive that is not present is marked,
     *   a track on a drive that is present is not, and an unrelated unreachable track marks nothing here.
     * TA3: Preserves Rooted Scroll I11 (a member on an unreachable root is listed AND marked unavailable) and the
     *   close wave's Reductor ruling that the marker travels with the view it annotates. Catches the mutation that
     *   marks every member, or ignores the set.
     */
    @Test
    fun a_view_carries_exactly_its_members_that_are_unreachable() {
        val songs = listOf(song(1, "/Music/Rock"), song(2, "/Music/Rock/Live"), song(3, "/Music/Jazz"), song(4, "/Podcasts"))
        val views = RootedScrollViews.derive(listOf(rock, jazz), songs, settled = true, unreachable = setOf(2L, 3L, 4L))
        assertEquals(listOf(1L, 2L), views[0].members.map { it.id })
        assertEquals("only the rock member that is unreachable", listOf(2L), views[0].unavailable.map { it.id })
        assertEquals(listOf(3L), views[1].unavailable.map { it.id })
        val none = RootedScrollViews.derive(listOf(rock, jazz), songs, settled = true)
        assertEquals(listOf(emptyList<Long>(), emptyList<Long>()), none.map { v -> v.unavailable.map { it.id } })
        assertEquals(views.map { v -> v.members.map { it.id } }, none.map { v -> v.members.map { it.id } })
    }

    /**
     * TA1: Derives a folder playlist whose rule carries a stored order [third, first] over three tracks (two in the
     *   folder, one in a subfolder), with two of them unreachable; asserts `members` is the merged order, `folderOrder`
     *   is the folder's own order, `unavailable` follows the merged order, and a rule with no order is unchanged.
     * TA2: A folder playlist the listener arranged lists, plays and counts its tracks in their arranged order, while
     *   the Folder chip still has the folder's own order to show; a playlist never arranged is exactly as it was.
     * TA3: Preserves section 5.9 B.3 / B.8 (the merge runs inside `derive`, the one funnel; each view also carries
     *   `folderOrder`) and I13. Catches the mutation that skips the merge (members equal the folder order), copies the
     *   merged list into `folderOrder`, or computes `unavailable` from the folder order.
     */
    @Test
    fun derive_merges_the_stored_order_into_members_and_keeps_the_folder_order_beside_it() {
        val songs = listOf(song(1, "/Music/Rock"), song(2, "/Music/Rock"), song(3, "/Music/Rock/Live"))
        val ordered = rock.copy(order = listOf(RootedScrollOrder.keyOf(songs[2])!!, RootedScrollOrder.keyOf(songs[0])!!))

        val view = RootedScrollViews.derive(listOf(ordered), songs, settled = true, unreachable = setOf(1L, 3L)).single()
        assertEquals(listOf(3L, 1L, 2L), view.members.map { it.id })
        assertEquals(listOf(1L, 2L, 3L), view.folderOrder.map { it.id })
        assertEquals(listOf(3L, 1L), view.unavailable.map { it.id })

        val plain = RootedScrollViews.derive(listOf(rock), songs, settled = true).single()
        assertEquals(listOf(1L, 2L, 3L), plain.members.map { it.id })
        assertEquals(plain.members, plain.folderOrder)
    }

    /**
     * TA1: Derives a folder playlist that carries a stored order over an EMPTY song list (an untrusted library), then
     *   over the songs again; asserts the first view has no members, reads Pending and still carries the rule's
     *   stored order, and that the second derive gives the merged order.
     * TA2: While the library is being rebuilt the playlist shows nothing and claims nothing, and when the tracks come
     *   back they come back in the listener's order: the rebuild does not forget or flatten the arrangement.
     * TA3: Preserves section 5.9 B.3 ("over an untrusted or Pending derive the members are empty, so the merge is a no-op
     *   and nothing latches") and I4. Catches the mutation that clears or rewrites the rule's order on an empty
     *   pass (the carried order assertion fails) or loses it for the next derive (the merged order assertion fails).
     */
    @Test
    fun the_stored_order_survives_an_untrusted_derive_without_latching() {
        val songs = listOf(song(1, "/Music/Rock"), song(2, "/Music/Rock"))
        val ordered = rock.copy(order = listOf(RootedScrollOrder.keyOf(songs[1])!!, RootedScrollOrder.keyOf(songs[0])!!))

        val untrusted = RootedScrollViews.derive(listOf(ordered), emptyList(), settled = false).single()
        assertEquals(emptyList<Long>(), untrusted.members.map { it.id })
        assertEquals(RootedDisplayState.PENDING, RootedScrollViews.displayState(untrusted))
        assertEquals("the rule keeps its order through the empty pass", ordered.order, untrusted.rule.order)

        assertEquals(listOf(2L, 1L), RootedScrollViews.derive(listOf(ordered), songs, settled = true).single().members.map { it.id })
    }

    /**
     * TA1: Asks `displayState` for a null view, a view with members, an empty unsettled view and an empty settled
     *   view; asserts PENDING, MEMBERS, PENDING and NO_TRACKS.
     * TA2: A folder playlist the views have not caught up with (its rule is shown, its view is not yet derived)
     *   reads as waiting, never as "no tracks": the card and the page show a blank count, not a false statement.
     * TA3: Preserves I4 (no NoTracks over an unread library) and the close wave's ruling that the card and the page
     *   ask ONE function for a possibly absent view. Catches the mutation that reads a null view as NO_TRACKS.
     */
    @Test
    fun a_scroll_with_no_view_yet_is_pending() {
        val withMembers = RootedScrollView(rock, listOf(song(1, "/Music/Rock")), settled = true)
        val unsettled = RootedScrollView(rock, emptyList(), settled = false)
        val settledEmpty = RootedScrollView(rock, emptyList(), settled = true)
        assertEquals(RootedDisplayState.PENDING, RootedScrollViews.displayState(null))
        assertEquals(RootedDisplayState.MEMBERS, RootedScrollViews.displayState(withMembers))
        assertEquals(RootedDisplayState.PENDING, RootedScrollViews.displayState(unsettled))
        assertEquals(RootedDisplayState.NO_TRACKS, RootedScrollViews.displayState(settledEmpty))
    }
}
