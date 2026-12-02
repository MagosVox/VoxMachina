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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The pure decisions of a folder playlist's reorder window (Rite of the Rooted Scroll, G3, section 5.9 B.5, F12,
 * F13): [RootedOrderSettle.mayWrite], [RootedOrderSettle.visibleKeys], [RootedOrderSettle.pendingPlayOrder] and
 * [RootedOrderSettle.caughtUp], and the reducer that holds the window: [RootedOrderSettle.settle],
 * [RootedOrderSettle.answered], [RootedOrderSettle.viewTicked] and [RootedOrderSettle.reorderBusy].
 *
 * Attestation charter: `Doctrine/test_attestation_charter.md` (`attestation.TA1`, `TA2`, `TA3`). Each test carries
 * its own block.
 */
class RootedOrderSettleTest {

    private fun song(id: Long, fileName: String = "$id.flac") = Song(
        id = id, title = "T$id", artist = "A", album = "Al", albumId = 1L, durationMs = 1_000L,
        uri = "content://stub/$id", albumArtUri = null, folderPath = "/m", dateAdded = 0L, fileName = fileName,
    )

    private val rule = RootedScroll("r1", "Rock", "/m", includeSubfolders = true)

    private fun view(members: List<Song>, settled: Boolean = true, order: List<String>? = null) =
        RootedScrollView(rule.copy(order = order), members, settled)

    private fun key(s: Song) = RootedScrollOrder.keyOf(s)!!

    /**
     * TA1: Asks `mayWrite` for a view in Members over a settled library with a readable store (true), then for each
     *   single departure: no view, a Pending view, a NoTracks view, a library not settled, an unreadable store.
     * TA2: A drag made while the library is being rescanned, while the playlist shows nothing, or while the playlist
     *   store cannot be read is never saved behind the listener's back: the rows return to the order that is kept.
     * TA3: Preserves section 5.9 B.5 ("the view must be Members, over a trusted and settled library, and the store must not
     *   be unreadable"), I4 and I5. Catches the mutation that drops any one of the four conditions: its row of the table
     *   turns true.
     */
    @Test
    fun a_settled_drag_is_written_only_over_a_members_view_a_settled_library_and_a_readable_store() {
        val members = view(listOf(song(1), song(2)))
        assertTrue(RootedOrderSettle.mayWrite(members, overSettledLibrary = true, unreadable = false))
        assertFalse("no view", RootedOrderSettle.mayWrite(null, overSettledLibrary = true, unreadable = false))
        assertFalse("pending", RootedOrderSettle.mayWrite(view(emptyList(), settled = false), true, false))
        assertFalse("no tracks", RootedOrderSettle.mayWrite(view(emptyList(), settled = true), true, false))
        assertFalse("library not settled", RootedOrderSettle.mayWrite(members, overSettledLibrary = false, unreadable = false))
        assertFalse("unreadable store", RootedOrderSettle.mayWrite(members, overSettledLibrary = true, unreadable = true))
    }

    /**
     * TA1: Maps a settled order of song ids over four members, one of which has no file name, with an id that is no
     *   member and a repeated id; asserts the keys of the keyed members in the settled order, each once.
     * TA2: What the listener saw when they let go is what is saved: rows that cannot hold a place, and rows that are
     *   no longer there, are left out and never disturb the rest.
     * TA3: Preserves section 5.9 B.5 / B.4 (the visible keys are de-duplicated, an unkeyed member has no stored place).
     *   Catches the mutation that keeps the unkeyed member (null or blank key), the unknown id, or the repeat.
     */
    @Test
    fun the_visible_keys_are_the_settled_order_without_unkeyed_unknown_or_repeated_rows() {
        val a = song(1)
        val b = song(2)
        val blank = song(3, fileName = "")
        val c = song(4)
        val keys = RootedOrderSettle.visibleKeys(listOf(4, 3, 99, 1, 4, 2), listOf(a, b, blank, c))
        assertEquals(listOf(key(c), key(a), key(b)), keys)
    }

    /**
     * TA1: Builds the pending play order for members [1, 2, 3, 4] and a pending order [3, 1, 3, 99] (3 named
     *   twice, 99 no member); asserts 3, 1 then the members not named (2, 4) in the view's order, 3 once, and no
     *   entry for the id that is no member.
     * TA2: In the moment after the listener lets go of a row, the page and Shuffle follow the order they just made;
     *   a track that arrived in that moment is not lost, and one that left is not listed.
     * TA3: Preserves I6 and I16 (during the pending window every consumer reads the settled order; no snap-back).
     *   Catches the mutation that drops the members the pending order does not name, keeps the unknown id, or lists a
     *   member twice.
     */
    @Test
    fun the_pending_play_order_is_the_settled_order_then_every_other_member() {
        val members = listOf(song(1), song(2), song(3), song(4))
        assertEquals(listOf(3L, 1L, 2L, 4L), RootedOrderSettle.pendingPlayOrder(members, listOf(3, 1, 3, 99)).map { it.id })
        assertEquals(listOf(1L, 2L, 3L, 4L), RootedOrderSettle.pendingPlayOrder(members, emptyList()).map { it.id })
    }

    /**
     * TA1: Asks `caughtUp` for a view whose rule carries the written order, for one whose rule carries another order,
     *   for one carrying none, and for no view.
     * TA2: The page lets go of the order it is holding exactly when the playlist itself shows that order, and not
     *   before, so the rows never jump back and forth.
     * TA3: Preserves section 5.9 B.5 ("the pending order clears when the view's rule.order equals the written order").
     *   Catches the mutation that answers true for a view still on the old order, or false for the matching one.
     */
    @Test
    fun the_window_closes_only_when_the_view_carries_the_written_order() {
        val members = listOf(song(1), song(2))
        val written = listOf("/m/2.flac", "/m/1.flac")
        assertTrue(RootedOrderSettle.caughtUp(view(members, order = written), written))
        assertFalse(RootedOrderSettle.caughtUp(view(members, order = listOf("/m/1.flac", "/m/2.flac")), written))
        assertFalse(RootedOrderSettle.caughtUp(view(members, order = null), written))
        assertFalse(RootedOrderSettle.caughtUp(null, written))
    }

    // ---- The reducer (F12, F13) ----

    private fun ready(vararg views: RootedScrollView, overSettledLibrary: Boolean = true) =
        RootedScrolls.Ready(views.toList(), overSettledLibrary)

    private val a = song(1)
    private val b = song(2)
    private val c = song(3)
    private val members = view(listOf(a, b, c))
    private val newOrder = listOf(key(c), key(a), key(b))

    /**
     * TA1: Settles the final order [3, 1, 2] over a Ready set holding the scroll as a Members view over a settled
     *   library with a readable store; asserts the window becomes pending-unanswered over exactly [3, 1, 2] (written
     *   null) and the keys to write are the three members' keys in that order. Then settles under each departure
     *   (the library not settled, an unreadable store, no view of that scroll id among the views, the scrolls
     *   Loading, ids that name no member) while a prior window is held; asserts nothing is written (keys null), the
     *   held window is returned unchanged, and `refused` is true for each guard departure while the playlist is
     *   still there, and false for the ids that name no member (nothing to write is not a refusal) and for a Ready
     *   set with no view of the scroll (the playlist is gone; its route's fallback tells it). The written settle
     *   answers `refused` false.
     * TA2: Letting go of a row on a settled folder playlist makes the page hold the order the listener just made, and
     *   saves it; letting go while the library is being rescanned, while the store cannot be read, or on a row that is
     *   no longer there saves nothing and does not disturb what the page is holding; and when a save is refused
     *   because something changed during the drag, the listener is told rather than seeing the rows jump back in
     *   silence; a playlist removed during the drag is not reported as a failed save.
     * TA3: Preserves section 5.9 B.5 (guarded at settle time; the settle edge sets the pending order), I15, I16, and
     *   the coda's E-3b (a refusal at the settle is never silent, `charter.md` §VI.1). Catches the mutation that sets
     *   the window to `PendingOrder(emptyList())` or to the folder order instead of the settled ids (the window
     *   equality fails), that drops the guard (a refused departure returns keys), that drops the empty-keys return
     *   (the ids that name no member return a window and no keys), that drops or inverts `refused`, and that
     *   tells a vanished playlist as a refused save.
     */
    @Test
    fun the_settle_edge_opens_a_pending_window_over_the_settled_ids_and_writes_only_when_the_guard_allows() {
        val settled = listOf(3L, 1L, 2L)
        val step = RootedOrderSettle.settle(null, settled, ready(members), "r1", unreadable = false)
        assertEquals(PendingOrder(settled), step.window)
        assertNull("not yet answered", step.window?.written)
        assertEquals(newOrder, step.keys)
        assertEquals("a written settle is not a refusal", false, step.refused)

        val held = PendingOrder(listOf(9L))
        fun departs(label: String, scrolls: RootedScrolls, ids: List<Long> = settled, unreadable: Boolean = false, refused: Boolean = true) {
            val refusal = RootedOrderSettle.settle(held, ids, scrolls, "r1", unreadable)
            assertNull("$label: nothing is written", refusal.keys)
            assertSame("$label: the held window is untouched", held, refusal.window)
            assertEquals("$label: refused", refused, refusal.refused)
        }
        departs("library not settled", ready(members, overSettledLibrary = false))
        departs("unreadable store", ready(members), unreadable = true)
        departs("no view of that scroll", ready(RootedScrollView(RootedScroll("r2", "Other", "/m", true), listOf(a, b, c), true)), refused = false)
        departs("scrolls loading", RootedScrolls.Loading)
        departs("ids that name no member", ready(members), ids = listOf(98L, 99L), refused = false)
    }

    /**
     * TA1: Answers a pending-unanswered window [2, 1] with `Updated` over a rule whose order is [k2, k1]; asserts the
     *   window now carries written = [k2, k1], the same ids, and nothing is told. Answers it with `StoreFailed`,
     *   `NotFound` and `NameTaken`; asserts each clears the window and tells that very result. Answers `Updated`
     *   when no window is held (a view tick already cleared it) and `Updated` over a rule with no order; asserts the
     *   window stays none and nothing is told.
     * TA2: When the device saves the new order, the page keeps the order the listener made until the playlist itself
     *   shows it; when the device cannot save, or the playlist has been removed, the page lets go at once and the
     *   listener is told, in the one way that is always used; and a save that lands after the page has already
     *   moved on does not bring the old window back.
     * TA3: Preserves section 5.9 B.5 (a typed failure clears the window and is told through the one edit-outcome
     *   function; `Updated` records the written order) and F13 (the window then waits for the view, not a clock).
     *   Catches the mutation that deletes `.copy(written = ...)` from `Updated` (the window stays unanswered: the
     *   equality fails), that keeps the window on a typed failure or drops the told result, and that creates a
     *   window from `Updated` when none is held.
     */
    @Test
    fun the_store_answer_records_the_written_order_on_updated_and_clears_and_tells_a_typed_failure() {
        val window = PendingOrder(listOf(2L, 1L))
        val written = listOf(key(b), key(a))
        val updated = RootedScrollResult.Updated(rule.copy(order = written))
        assertEquals(OrderAnswer(PendingOrder(listOf(2L, 1L), written), null), RootedOrderSettle.answered(window, updated))

        for (failure in listOf(RootedScrollResult.StoreFailed, RootedScrollResult.NotFound, RootedScrollResult.NameTaken)) {
            assertEquals(OrderAnswer(null, failure), RootedOrderSettle.answered(window, failure))
        }
        assertEquals("no window held: none is made", OrderAnswer(null, null), RootedOrderSettle.answered(null, updated))
        assertEquals(
            "an order of nothing leaves nothing to wait for",
            OrderAnswer(null, null),
            RootedOrderSettle.answered(window, RootedScrollResult.Updated(rule.copy(order = null))),
        )
    }

    /**
     * TA1: Ticks the view into windows. A pending-written window [3, 1, 2] written [k3, k1, k2]: ticked with a
     *   Members view still on another order, on no order, and on the written order; asserts it holds for the first
     *   two and clears for the third. A pending-unanswered window: ticked with a Members view on another order and
     *   with one already on the order the store will write; asserts it holds both times. Both windows ticked with a
     *   Pending view, a NoTracks view, no view, and (with a Members view) with the playlist gone; asserts each
     *   clears. No window ticked with a Members view stays none.
     * TA2: The page keeps the order the listener made until the playlist shows it, so the rows never jump back and
     *   forth (no flicker); it lets go the moment the playlist shows that order, and also when the playlist stops
     *   listing tracks (a rescan has begun, the folder is empty) or has been removed, so a stale order is never
     *   held over a list it no longer fits.
     * TA3: Preserves F13, "Hold until the view shows it" (Regent, 2026-10-29): the window clears only on `caughtUp`,
     *   on the view leaving MEMBERS, or on the playlist being gone, and never before the view carries the order.
     *   Catches the mutation that never clears on `caughtUp` (the third tick holds), that clears on any tick (the
     *   first two ticks and the unanswered ticks clear), that clears an unanswered window on a tick that leaves the
     *   track list in place, and that ignores a view leaving MEMBERS or the playlist going missing (those ticks hold).
     */
    @Test
    fun the_window_clears_only_when_the_view_carries_the_order_leaves_the_track_list_or_the_playlist_is_gone() {
        val written = listOf(key(c), key(a), key(b))
        val writtenWindow = PendingOrder(listOf(3L, 1L, 2L), written)
        val unanswered = PendingOrder(listOf(3L, 1L, 2L))
        val staleOrder = view(listOf(a, b, c), order = listOf(key(a), key(b), key(c)))
        val noOrder = view(listOf(a, b, c), order = null)
        val carries = view(listOf(c, a, b), order = written)

        assertSame("view on another order: held", writtenWindow, RootedOrderSettle.viewTicked(writtenWindow, staleOrder, gone = false))
        assertSame("view on no order: held", writtenWindow, RootedOrderSettle.viewTicked(writtenWindow, noOrder, gone = false))
        assertNull("view carries it: clears", RootedOrderSettle.viewTicked(writtenWindow, carries, gone = false))

        assertSame("unanswered, view on another order: held", unanswered, RootedOrderSettle.viewTicked(unanswered, staleOrder, gone = false))
        assertSame("unanswered, view already on the order: held", unanswered, RootedOrderSettle.viewTicked(unanswered, carries, gone = false))

        val pendingView = view(emptyList(), settled = false, order = written)
        val noTracks = view(emptyList(), settled = true, order = written)
        for (window in listOf(writtenWindow, unanswered)) {
            assertNull("view Pending", RootedOrderSettle.viewTicked(window, pendingView, gone = false))
            assertNull("view NoTracks", RootedOrderSettle.viewTicked(window, noTracks, gone = false))
            assertNull("no view", RootedOrderSettle.viewTicked(window, null, gone = false))
            assertNull("playlist gone", RootedOrderSettle.viewTicked(window, staleOrder, gone = true))
        }
        assertNull("no window stays none", RootedOrderSettle.viewTicked(null, carries, gone = false))
    }

    /**
     * TA1: Walks one drag through the reducer as the route calls it: settle over a Members view; a view tick before
     *   the store answers; the answer `Updated`; a view tick on the old order; a view tick on the written order; and,
     *   from a second drag, a typed failure. Asserts the window after every step: pending-unanswered, held,
     *   pending-written, held, none; and none after the failure, with the failure told.
     * TA2: After a drag the rows keep the new order through the whole save, however many times the playlist is
     *   re-read in between, and settle onto the playlist's own order only once it is the new one: no double flicker.
     * TA3: Preserves F13 and I16 (no snap-back): the window, once the store has answered `Updated`, is closed by the
     *   view alone, with no second clock. Catches the mutation that clears the window at the answer, or on the first
     *   tick after it (the "held" steps fail), and the one that leaves it open for ever (the last step fails).
     */
    @Test
    fun one_drag_walks_settle_tick_answer_tick_tick_and_a_failed_drag_walks_to_none_told() {
        val settled = listOf(3L, 1L, 2L)
        val stale = view(listOf(a, b, c), order = null)
        val written = newOrder
        val landed = view(listOf(c, a, b), order = written)

        var window = RootedOrderSettle.settle(null, settled, ready(stale), "r1", unreadable = false).window
        assertEquals(PendingOrder(settled), window)
        window = RootedOrderSettle.viewTicked(window, stale, gone = false)
        assertEquals("tick before the answer", PendingOrder(settled), window)
        window = RootedOrderSettle.answered(window, RootedScrollResult.Updated(rule.copy(order = written))).window
        assertEquals(PendingOrder(settled, written), window)
        window = RootedOrderSettle.viewTicked(window, stale, gone = false)
        assertEquals("tick on the old order", PendingOrder(settled, written), window)
        window = RootedOrderSettle.viewTicked(window, landed, gone = false)
        assertNull("tick on the written order", window)

        val second = RootedOrderSettle.settle(null, settled, ready(stale), "r1", unreadable = false).window
        val failed = RootedOrderSettle.answered(second, RootedScrollResult.StoreFailed)
        assertNull(failed.window)
        assertEquals(RootedScrollResult.StoreFailed, failed.told)
    }

    /**
     * TA1: Asks `reorderBusy` for no window over a Members view, a settled library and a readable store (false);
     *   then for a pending-unanswered window and a pending-written window over the same (true); then for no window
     *   under each refusal `settle` would make: the library not settled, an unreadable store, a Pending view, a
     *   NoTracks view, no view of that scroll, the scrolls Loading (true each).
     * TA2: The drag handles of a folder playlist are dimmed and do nothing whenever a drag could not be saved: while a
     *   save is going on, while the library is being rescanned, while the playlist store cannot be read, and while the
     *   playlist shows no tracks; they wake as soon as a drag can be saved.
     * TA3: Preserves F12 ("Inert and dimmed", Regent, 2026-10-29) and I15 (no drag starts while a write is in flight
     *   or would be refused), over the same `mayWrite` predicate the settle uses. Catches the mutation that drops the
     *   window clause (the first two true cases fail), that drops the `mayWrite` clause (the refusal cases fail), or
     *   that reads a different predicate from the settle's (a refusal case fails).
     */
    @Test
    fun the_handles_are_busy_while_a_write_is_pending_or_whenever_a_settle_would_be_refused() {
        assertFalse(RootedOrderSettle.reorderBusy(null, ready(members), "r1", unreadable = false))
        assertTrue("unanswered", RootedOrderSettle.reorderBusy(PendingOrder(listOf(1L)), ready(members), "r1", unreadable = false))
        assertTrue("written", RootedOrderSettle.reorderBusy(PendingOrder(listOf(1L), newOrder), ready(members), "r1", unreadable = false))

        assertTrue("library not settled", RootedOrderSettle.reorderBusy(null, ready(members, overSettledLibrary = false), "r1", false))
        assertTrue("unreadable store", RootedOrderSettle.reorderBusy(null, ready(members), "r1", unreadable = true))
        assertTrue("view Pending", RootedOrderSettle.reorderBusy(null, ready(view(emptyList(), settled = false)), "r1", false))
        assertTrue("view NoTracks", RootedOrderSettle.reorderBusy(null, ready(view(emptyList(), settled = true)), "r1", false))
        assertTrue("no view of that scroll", RootedOrderSettle.reorderBusy(null, ready(), "r1", false))
        assertTrue("scrolls loading", RootedOrderSettle.reorderBusy(null, RootedScrolls.Loading, "r1", false))
    }
}
