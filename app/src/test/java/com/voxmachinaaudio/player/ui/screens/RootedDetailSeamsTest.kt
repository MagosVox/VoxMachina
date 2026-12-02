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

package com.voxmachinaaudio.player.ui.screens

import com.voxmachinaaudio.player.data.Song
import com.voxmachinaaudio.player.data.rooted.RootedScroll
import com.voxmachinaaudio.player.data.rooted.RootedScrollView
import com.voxmachinaaudio.player.data.rooted.RootedScrollViews
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * The pure decisions of the shared playlist detail page that the folder playlist relies on (Rite of the Rooted Scroll,
 * G2 and Fixup A): which sort chips it offers, which actions the unavailable-tracks menu holds, whether its overflow
 * menu has anything to open, and the one authored order a folder playlist's Shuffle, cards, export and Keep read. The composed page is attested by
 * its screenshot previews and the wiring pins; what is decided WITHOUT a composition is decided here.
 *
 * Attestation charter: `Doctrine/test_attestation_charter.md` (`attestation.TA1`, `TA2`, `TA3`). Each test carries
 * its own block.
 */
class RootedDetailSeamsTest {

    private fun song(id: Long, title: String, album: String = "Al", track: Int = 0) = Song(
        id = id, title = title, artist = "A", album = album, albumId = 1L, durationMs = 1_000L,
        uri = "content://stub/$id", albumArtUri = null, folderPath = "/m", dateAdded = 0L, fileName = "$id.flac",
    )

    /**
     * TA1: Asks `detailSortModes` for a page with an opening order (a folder playlist and a manual playlist alike: the
     *   function no longer tells them apart) and for a page with none (the bit-perfect playlist).
     * TA2: A folder playlist offers the five chips a normal playlist offers: manual order, title, artist, album and
     *   folder, in that order; the bit-perfect page keeps its four and has no manual-order chip.
     * TA3: Preserves section 5.9 B.7 and F10 ("I envisioned 5 chips - manual order, folder order, title, artist, album";
     *   Regent, 2026-10-29) and I12 (the bit-perfect page is unchanged). Catches the mutation that hides FOLDER (or any
     *   chip) whenever there is an opening order, or offers MANUAL without one.
     */
    @Test
    fun a_page_with_an_opening_order_offers_the_five_chips_and_one_without_offers_four() {
        assertEquals(
            listOf(
                PlaylistSortMode.MANUAL, PlaylistSortMode.TITLE, PlaylistSortMode.ARTIST,
                PlaylistSortMode.ALBUM, PlaylistSortMode.FOLDER,
            ),
            detailSortModes(hasEntryOrder = true),
        )
        assertEquals(
            listOf(PlaylistSortMode.TITLE, PlaylistSortMode.ARTIST, PlaylistSortMode.ALBUM, PlaylistSortMode.FOLDER),
            detailSortModes(hasEntryOrder = false),
        )
    }

    /**
     * TA1: Sorts songs by `songsInFolderOrder` against a folder order that is neither their title order nor their
     *   path-then-title order, with one song the folder order does not name; asserts the folder order, then the
     *   unnamed song last.
     * TA2: The Folder chip of a folder playlist lists the tracks in the order the folder holds them, whatever order
     *   the listener has arranged them in, so the listener can always see (and compare with) the folder's own order.
     * TA3: Preserves section 5.9 B.7 ("On a folder playlist the screen sorts FOLDER by the view's folderOrder"). Catches the
     *   mutation that sorts by title (the expected ids 2, 3, 1, 9 become 1, 9, 2, 3) or by file path (they become
     *   1, 2, 3, 9), or drops the unnamed song 9 (2, 3, 1).
     */
    @Test
    fun the_folder_chip_of_a_folder_playlist_sorts_by_the_views_folder_order() {
        val songs = listOf(song(3, "Zulu"), song(9, "Echo"), song(1, "Alpha"), song(2, "Mike"))
        assertEquals(listOf(2L, 3L, 1L, 9L), songsInFolderOrder(songs, listOf(2L, 3L, 1L)).map { it.id })
    }

    /**
     * TA1: Feeds a `DragSettleTracker<Long>` the drag states of a drag that moved rows (many `true` states with the mirror
     *   changing, then `false`); asserts nothing before the end, the final order at the end, and nothing again after.
     * TA2: One drag of a row across many others saves the playlist's order once, with the order the listener left
     *   it in, not once per row it passed.
     * TA3: Preserves section 5.9 B.5 / I15 ("fires once per drag at the settle edge ... carries the mirror's final
     *   order"; one write per settled drag, none mid-drag). Catches the mutation that answers on every `true` state,
     *   answers the order at the start, or answers twice.
     */
    @Test
    fun a_drag_settles_exactly_once_with_the_final_order() {
        val tracker = DragSettleTracker<Long>()
        assertEquals(null, tracker.onDragState(false, listOf(1, 2, 3)))
        assertEquals(null, tracker.onDragState(true, listOf(1, 2, 3)))
        assertEquals(null, tracker.onDragState(true, listOf(2, 1, 3)))
        assertEquals(null, tracker.onDragState(true, listOf(2, 3, 1)))
        assertEquals(listOf(2L, 3L, 1L), tracker.onDragState(false, listOf(2, 3, 1)))
        assertEquals("the same edge is not reported twice", null, tracker.onDragState(false, listOf(2, 3, 1)))
        assertEquals(null, tracker.onDragState(true, listOf(2, 3, 1)))
        assertEquals("a second drag settles on its own", listOf(3L, 2L, 1L), tracker.onDragState(false, listOf(3, 2, 1)))
    }

    /**
     * TA1: Feeds a `DragSettleTracker<Long>` three drags through `onMove` (the start before each move) and `onDragState`:
     *   one whose first `true` arrives after its move; one whose `true` is never seen at all, only its end; and one
     *   that moved twice and was put back. Asserts the first two settle once with their final order, the third
     *   settles nothing, and a move after the first never reads the order (the id list is built once per drag).
     * TA2: A quick flick of a row on a folder playlist is always saved, even when the phone is busy and stutters, and
     *   a long drag does no extra work for each row it passes. (That the page then holds the saved order is the
     *   route's, attested in `RootedOrderSettleTest` and on the device.)
     * TA3: Preserves section 5.9 B.5 / I15 / I16 under the coda's E-3a (the Errant's missed settle edge). Catches the
     *   mutation that takes the start at the first `true` state again (the late drag nets "no change" and is lost),
     *   that lets a later move overwrite the start (the put-back drag settles), that answers the conflated end
     *   twice, or that reads the order on every move.
     */
    @Test
    fun a_drag_settles_even_when_its_first_true_state_is_seen_after_its_move() {
        // Late `true`: the move happens, then the collector first sees `true` with the mirror already moved.
        val late = DragSettleTracker<Long>()
        late.onMove { listOf(1, 2, 3) }
        assertEquals(null, late.onDragState(true, listOf(2, 1, 3)))
        assertEquals("the one-move drag is saved", listOf(2L, 1L, 3L), late.onDragState(false, listOf(2, 1, 3)))

        // Conflated: the collector never sees `true`; it sees only the end, carried by the move counter.
        val conflated = DragSettleTracker<Long>()
        conflated.onMove { listOf(1, 2, 3) }
        conflated.onMove { fail("a move after the first never reads the order"); emptyList() }
        assertEquals("the unseen drag is saved", listOf(2L, 3L, 1L), conflated.onDragState(false, listOf(2, 3, 1)))
        assertEquals("and only once", null, conflated.onDragState(false, listOf(2, 3, 1)))

        // A later move in the same drag never moves the start.
        val start = DragSettleTracker<Long>()
        start.onMove { listOf(1, 2, 3) }
        start.onMove { listOf(2, 1, 3) }
        assertEquals("moved back to the start nets nothing", null, start.onDragState(false, listOf(1, 2, 3)))
    }

    /**
     * TA1: Feeds a `DragSettleTracker<String>` (the Playlists tab's cards, keyed by playlist id) the whole shape of a drag
     *   through `onMove` and `onDragState`: a drag that moves a card (settles once, with the final order), a second tracker
     *   that is fed the same drag states and never moved (the group that was not dragged), and a move that is put back.
     * TA2: Dragging a playlist card to a new place saves the cards' order once, with the order the listener left them in, and
     *   the other group of cards, which the drag only passed over, saves nothing.
     * TA3: Preserves Arrayed Shelf lock §5.1.4 ("`DragSettleTracker` is generalized over its key type ... The two groups'
     *   trackers may share `isAnyItemDragging`: the undragged group nets no change and answers null") and I-AS-2 (one
     *   write per settled drag, none for a drag that nets no change). Catches the mutation that answers the undragged
     *   group's order, answers twice, or answers a put-back drag.
     */
    @Test
    fun the_tracker_settles_a_group_of_cards_by_id_and_the_group_not_dragged_settles_nothing() {
        val dragged = DragSettleTracker<String>()
        val bystander = DragSettleTracker<String>()
        val folder = listOf("f1", "f2", "f3")
        val manual = listOf("m1", "m2")

        // The library's drag state rises; each group's tracker is fed it with the order that group shows.
        assertEquals(null, dragged.onDragState(true, folder))
        assertEquals(null, bystander.onDragState(true, manual))
        dragged.onMove { folder }
        assertEquals(null, dragged.onDragState(true, listOf("f2", "f1", "f3")))
        dragged.onMove { fail("a move after the first never reads the order"); emptyList() }

        assertEquals(listOf("f2", "f3", "f1"), dragged.onDragState(false, listOf("f2", "f3", "f1")))
        assertEquals("the group that was not dragged nets no change", null, bystander.onDragState(false, manual))
        assertEquals("and only once", null, dragged.onDragState(false, listOf("f2", "f3", "f1")))

        dragged.onMove { listOf("f2", "f3", "f1") }
        assertEquals("put back to where it began", null, dragged.onDragState(false, listOf("f2", "f3", "f1")))
    }

    /**
     * TA1: Feeds a `DragSettleTracker<Long>` a drag whose rows were moved and then put back to where they began, and a drag
     *   that moved nothing; asserts neither settles.
     * TA2: Picking a row up and putting it down where it was saves nothing and shows no waiting state.
     * TA3: Preserves section 5.9 B.5 ("A drag that nets no change fires nothing"). Catches the mutation that compares
     *   against nothing (a drag always settles, even one that put every row back).
     */
    @Test
    fun a_drag_that_nets_no_change_settles_nothing() {
        val tracker = DragSettleTracker<Long>()
        tracker.onDragState(true, listOf(1, 2, 3))
        tracker.onDragState(true, listOf(2, 1, 3))
        tracker.onDragState(true, listOf(1, 2, 3))
        assertEquals(null, tracker.onDragState(false, listOf(1, 2, 3)))
        tracker.onDragState(true, listOf(1, 2, 3))
        assertEquals(null, tracker.onDragState(false, listOf(1, 2, 3)))
    }

    /**
     * TA1: Asks `unavailableMenuActions` with a removal handler and without one.
     * TA2: The unavailable-tracks menu of a folder playlist (read-only) offers only "View unavailable"; "Remove all
     *   unavailable" is absent, not dimmed, because it could act on nothing; a manual playlist offers both, the
     *   view first, so the destructive action is never the first thing under the thumb.
     * TA3: Preserves Rooted Scroll section 5.6 (a read-only page offers only View) and D-LEG-1 (the two actions in the
     *   count line, in this order). Catches the mutation that offers Remove all without a handler.
     */
    @Test
    fun remove_all_unavailable_is_absent_without_a_removal_handler() {
        assertEquals(listOf(VIEW_UNAVAILABLE), unavailableMenuActions(canRemoveAll = false))
        assertEquals(listOf(VIEW_UNAVAILABLE, REMOVE_ALL_UNAVAILABLE), unavailableMenuActions(canRemoveAll = true))
        assertEquals("View unavailable", VIEW_UNAVAILABLE)
        assertEquals("Remove all unavailable", REMOVE_ALL_UNAVAILABLE)
    }

    /**
     * TA1: Asks `detailOverflowHasItems` with no rename, no cleanup and no extra items; with each alone.
     * TA2: A folder playlist's page whose rule has not arrived (or whose store cannot be read) shows no menu button at
     *   all instead of a button that opens an empty menu; any page with one item keeps its button.
     * TA3: Preserves Rooted Scroll section 5.4.5 (Pending and unreadable pages) and Ergonomicus (no affordance without
     *   an action). Catches the mutation that always shows the button.
     */
    @Test
    fun the_overflow_menu_button_exists_only_when_it_has_an_item() {
        assertFalse(detailOverflowHasItems(hasRename = false, hasCleanup = false, extraItems = emptyList()))
        assertTrue(detailOverflowHasItems(hasRename = true, hasCleanup = false, extraItems = emptyList()))
        assertTrue(detailOverflowHasItems(hasRename = false, hasCleanup = true, extraItems = emptyList()))
        assertTrue(detailOverflowHasItems(false, false, listOf(DetailOverflowItem("Keep", onClick = {}))))
    }

    /**
     * TA1: Derives a folder playlist's play order from a view whose members are NOT in title order, then builds the
     *   page's opening display list the way the page does for the authored/opening order (its `entryOrder` over
     *   `manualOrderedTracks`); asserts the display order, the play order and the member order are one list, and that
     *   the page's alphabetical order is a different list.
     * TA2: The MANUAL order, the listener's own, that Shuffle, the playlist cards, export and Keep start from is
     *   exactly the order the page shows under its MANUAL chip. (The page's own Play All plays whichever order the page
     *   is showing: Rite of the Kept Order, G2.)
     * TA3: Preserves what stands of I6 (the MANUAL order is the one authored order) at the PURE seam: `playOrder` and `orderIds` are
     *   the one recipe the display list is built from. Catches the mutation that makes `RootedScrollViews.playOrder`
     *   (or `orderIds`) return another order than the derived members (for example a title sort): the 3, 1, 2
     *   assertions fail. It does NOT prove that the routes call `playOrder`; that wire (the detail route's
     *   Shuffle and `entryOrder`, and the card's) is pinned by `RootedScrollG2SurfacesGrepTest`
     *   (`the play and shuffle wires of the page and the card read the one play order`).
     */
    @Test
    fun the_authored_play_order_is_the_order_the_manual_chip_shows() {
        val members = listOf(song(3, "Zulu"), song(1, "Alpha"), song(2, "Mike"))
        val view = RootedScrollView(RootedScroll("r1", "Rock", "/m", includeSubfolders = false), members, settled = true)

        val playOrder = RootedScrollViews.playOrder(view)
        val entryOrder = RootedScrollViews.orderIds(playOrder)
        val rows = entryOrder.mapIndexed { index, id -> ManualRow(entryId = index.toLong(), songId = id) }
        val displayed = manualOrderedTracks(rows, members).map { it.song }

        assertEquals("the MANUAL chip shows the authored play order", displayed, playOrder)
        assertEquals(listOf(3L, 1L, 2L), playOrder.map { it.id })
        assertEquals(listOf(3L, 1L, 2L), entryOrder)
        assertFalse("the order is not the alphabetical one", playOrder.map { it.title } == playOrder.map { it.title }.sorted())
    }
}
