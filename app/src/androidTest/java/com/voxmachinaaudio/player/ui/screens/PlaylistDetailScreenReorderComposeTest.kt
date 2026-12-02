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

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.voxmachinaaudio.player.data.Song
import com.voxmachinaaudio.player.data.rooted.PendingOrder
import com.voxmachinaaudio.player.data.rooted.RootedOrderSettle
import com.voxmachinaaudio.player.data.rooted.RootedScroll
import com.voxmachinaaudio.player.data.rooted.RootedScrollResult
import com.voxmachinaaudio.player.data.rooted.RootedScrollView
import com.voxmachinaaudio.player.data.rooted.RootedScrolls
import com.voxmachinaaudio.player.ui.theme.VoxMachinaSecundusTheme
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions
import com.voxmachinaaudio.player.ui.util.VoxDimensions
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Instrumented Compose test of the REAL [PlaylistDetailScreen] under a folder playlist's reorder wiring (Rite of the
 * Rooted Scroll, G3, section 5.9 B.5, test 6 and test 7), driven by touch on the real drag handles, from the gesture to
 * the rows on screen. The host in this file plays the part of the route, with the REAL reducer ([RootedOrderSettle]):
 * it records what the screen reports at the settle edge, holds the window the reducer's `settle` opens from that call
 * on, and derives `reorderBusy` from the reducer; the "stored" order it also holds stays old until the test says the
 * write has landed or failed, and the test then feeds the reducer the store's answer and the view's tick as the route does.
 *
 * Run on a device or emulator: `./gradlew :app:connectedDebugAndroidTest
 * -Pandroid.testInstrumentationRunnerArguments.class=com.voxmachinaaudio.player.ui.screens.PlaylistDetailScreenReorderComposeTest`.
 *
 * Attestation charter: `Doctrine/test_attestation_charter.md`. Each test carries its own TA block.
 */
@RunWith(AndroidJUnit4::class)
class PlaylistDetailScreenReorderComposeTest {

    @get:Rule
    val composeRule = createComposeRule()

    private val songs = (1L..4L).map { id ->
        Song(
            id = id, title = "Track $id", artist = "Performer", album = "Record", albumId = 1L, durationMs = 180_000L,
            uri = "content://media/audio/$id", albumArtUri = null, folderPath = "/m", dateAdded = 0L, fileName = "$id.flac",
        )
    }

    private val rule = RootedScroll("r1", "Rock", "/m", includeSubfolders = true)

    private fun ready(order: List<String>? = null, overSettledLibrary: Boolean = true) =
        RootedScrolls.Ready(listOf(RootedScrollView(rule.copy(order = order), songs, settled = true)), overSettledLibrary)

    /** The "stored" (derived) order the route would hold; changed only by the test. */
    private var stored by mutableStateOf(listOf(1L, 2L, 3L, 4L))

    /** The derived scrolls the route reads; changed only by the test. */
    private var scrolls by mutableStateOf<RootedScrolls>(ready())

    /** The reducer's window: the settled order the route holds from the settle edge; `null` when it holds none. */
    private var window by mutableStateOf<PendingOrder?>(null)
    private val settles = mutableListOf<List<Long>>()
    private val moves = mutableListOf<Pair<Int, Int>>()

    /**
     * Shows the page. [refusing] makes the settle meet a library that is no longer settled at the drop, as when a
     * scan began during the drag: the handles were live when it began, and the reducer refuses the write.
     */
    private fun show(folder: List<Long>? = null, asManualPage: Boolean = false, refusing: Boolean = false) {
        composeRule.setContent {
            VoxMachinaSecundusTheme {
                CompositionLocalProvider(LocalVoxDimensions provides VoxDimensions.from(390, 844)) {
                    PlaylistDetailScreen(
                        playlistName = "Rock",
                        songs = songs,
                        currentPlayingUri = null,
                        entryOrder = window?.ids ?: stored,
                        onSongTap = { _, _ -> },
                        onPlayAll = {},
                        onShuffleAll = {},
                        onMoveTrack = if (asManualPage) {
                            { from, to ->
                                moves += from to to
                                stored = stored.toMutableList().apply { add(to, removeAt(from)) }
                            }
                        } else null,
                        onOrderSettled = if (asManualPage) {
                            null
                        } else {
                            { settled ->
                                settles += settled
                                val atDrop = if (refusing) ready(overSettledLibrary = false) else scrolls
                                window = RootedOrderSettle.settle(window, settled, atDrop, "r1", unreadable = false).window
                            }
                        },
                        reorderBusy = !asManualPage && RootedOrderSettle.reorderBusy(window, scrolls, "r1", unreadable = false),
                        folderOrder = folder,
                    )
                }
            }
        }
        composeRule.waitForIdle()
    }

    /** The titles on screen, top to bottom. */
    private fun rows(): List<String> = songs.map { it.title }
        .filter { composeRule.onAllNodesWithText(it).fetchSemanticsNodes().isNotEmpty() }
        .sortedBy { composeRule.onNodeWithText(it).fetchSemanticsNode().positionInRoot.y }

    /** The distance between neighbouring rows, whatever order they are in. */
    private fun rowHeight(): Float {
        val ys = songs.map { composeRule.onNodeWithText(it.title).fetchSemanticsNode().positionInRoot.y }.sorted()
        return (ys.last() - ys.first()) / (ys.size - 1)
    }

    /** Presses the first row's handle, moves it by [rowsDown] row heights in small steps, and lets go. */
    private fun dragFirstHandle(rowsDown: Float, thenBackToStart: Boolean = false) {
        val step = rowHeight() * rowsDown / 12f
        composeRule.onAllNodesWithContentDescription("Drag to reorder")[0].performTouchInput {
            down(center)
            advanceEventTime(100)
            repeat(12) { moveBy(Offset(0f, step)); advanceEventTime(16) }
            if (thenBackToStart) repeat(12) { moveBy(Offset(0f, -step)); advanceEventTime(16) }
            advanceEventTime(100)
            up()
        }
        composeRule.waitForIdle()
    }

    /**
     * TA1: Presses the first row's drag handle, drags it down past two rows in many small moves (so the screen's
     *   `onMove` fires several times), lets go; asserts exactly ONE settle call carrying the final order, and that
     *   the rows on screen hold that order while the "stored" order the host also holds is still the old one.
     * TA2: A listener who drags a track down a folder playlist sees it stay where they dropped it, and the playlist
     *   saves once for the whole drag; the rows do not jump back to the old order while the saving is going on.
     * TA3: Preserves section 5.9 B.5 / I15 / I16 (one write per settled drag; no snap-back from the settle edge until the
     *   write is visible or refused). Catches the mutation that fires the settle per move (more than one call), that
     *   fires it with the order the drag began from (the settled order equals the old one), or that never fires it.
     *   (That the settle precedes the drag flag's fall, so no frame shows the old order, is pinned by
     *   `RootedScrollG2SurfacesGrepTest`: this test sees only the end state.)
     */
    @Test
    fun a_drag_across_rows_settles_once_with_the_final_order_and_the_rows_hold_it_while_the_stored_order_is_old() {
        show()
        assertEquals(listOf("Track 1", "Track 2", "Track 3", "Track 4"), rows())

        dragFirstHandle(rowsDown = 2.2f)

        assertEquals("exactly one settle for the whole drag", 1, settles.size)
        val settled = settles.single()
        assertEquals(songs.map { it.id }.sorted(), settled.sorted())
        assertTrue("the dragged track left the top", settled.first() != 1L)
        assertEquals(listOf(1L, 2L, 3L, 4L), stored)
        assertEquals("the rows are the settled order", settled.map { "Track $it" }, rows())
    }

    /**
     * TA1: Drags a row, lets go, then feeds the reducer a typed failure (`StoreFailed`) as the route does when the
     *   store answers; asserts the reducer clears the window and the rows return to the stored order.
     * TA2: When the device cannot save the new order, the playlist goes back to the order that is kept, and the listener
     *   is told (the route's toast); the screen never keeps showing an order that was not saved.
     * TA3: Preserves section 5.9 B.5 ("On StoreFailed ... the pending order clears and the rows reconcile to the stored
     *   order") and `charter.md` section VI.1 (never silent). Catches the mutation that leaves the mirror on the settled order
     *   once the pending order is gone, and the reducer mutation that keeps the window on a typed failure (the rows stay
     *   on the settled order).
     */
    @Test
    fun a_failed_write_returns_the_rows_to_the_stored_order() {
        show()
        dragFirstHandle(rowsDown = 2.2f)
        assertEquals(1, settles.size)
        assertTrue(rows() != listOf("Track 1", "Track 2", "Track 3", "Track 4"))

        composeRule.runOnIdle { window = RootedOrderSettle.answered(window, RootedScrollResult.StoreFailed).window }
        composeRule.waitForIdle()

        assertNull(window)
        assertEquals(listOf("Track 1", "Track 2", "Track 3", "Track 4"), rows())
    }

    /**
     * TA1: Shows the folder page with a settle the guard refuses (`refusing`: the library is not settled at the drop,
     *   so the reducer writes nothing and the window stays none, as the route does when a scan began during the drag);
     *   drags the first row down past two rows and lets go; asserts one settle call, no window, and the rows back in
     *   the stored order.
     * TA2: When a drag cannot be saved because the library began a rescan while the track was held, the playlist goes
     *   back to the order that is kept, so the message that it is as it was is true of what the listener sees.
     * TA3: Preserves the Rooted Scroll coda's E-3b and its re-read P1 (a refused settle changes neither the window nor
     *   the stored order, so only the drag-end reconcile can put the rows back). Catches the mutation that unkeys the
     *   reconcile from both the drag flag and the drag-end count, so it never re-runs at a drag's end (the rows stay
     *   on the dragged order under a toast saying they did not). Removing the count alone passes here: this harness
     *   composes between gesture frames, so it does not force the timing in which no composition sees the drag flag
     *   rise. That case's wire, the drag-end count, is pinned by `RootedScrollG2SurfacesGrepTest`.
     */
    @Test
    fun a_settle_refused_at_the_drop_returns_the_rows_to_the_stored_order() {
        show(refusing = true)
        dragFirstHandle(rowsDown = 2.2f)

        assertEquals(1, settles.size)
        assertNull("a refused settle holds no window", window)
        assertEquals(listOf("Track 1", "Track 2", "Track 3", "Track 4"), rows())
    }

    /**
     * TA1: Drags a row down two rows and back up to where it began before letting go; asserts no settle call, and the
     *   rows as they were.
     * TA2: Picking a track up and putting it down where it was saves nothing and shows no waiting state.
     * TA3: Preserves section 5.9 B.5 ("A drag that nets no change fires nothing"). Catches the mutation that fires on every
     *   drag end.
     */
    @Test
    fun a_drag_that_nets_no_change_fires_nothing() {
        show()
        dragFirstHandle(rowsDown = 2.2f, thenBackToStart = true)

        assertTrue("no settle for a drag that changed nothing", settles.isEmpty())
        assertEquals(listOf("Track 1", "Track 2", "Track 3", "Track 4"), rows())
    }

    /**
     * TA1: Shows a folder page whose derived library is NOT settled and asserts all four drag handles are still
     *   composed; drags the first handle across rows and asserts no settle call and no change of the rows; settles
     *   the library and drags again and asserts one settle; drags once more while that write is pending (the reducer's
     *   window held) and asserts no second settle and the rows as the first drag left them; then feeds the reducer
     *   the store's `Updated` answer and a view tick carrying the written order, asserts the window is gone, and
     *   drags again and asserts the second settle.
     * TA2: While a drag could not be saved (the library is being rescanned) or while a save is going on, the drag
     *   handles stay where they are (no row shifts) but do nothing, so a second drag cannot start on top of the
     *   first; once the library is settled, or the save has landed and the playlist shows it, they work again.
     * TA3: Preserves I15 ("no drag starts while a write is in flight"), F12 ("Inert and dimmed", Regent, 2026-10-29)
     *   and F13 (the window closes when the view shows the order) and section 5.9 B.5 ("keeps the handles composed but
     *   inert ... never removed, so no row shifts"), through the real reducer's `reorderBusy`, `settle`, `answered`
     *   and `viewTicked`. Catches the mutation that removes the handles while inert (the count assertion fails), leaves
     *   them live (a drag settles when it must not), or never reopens the window (the last drag does not settle).
     *   That the inert handles are DRAWN dimmed is held by the `DetailHandlesInertRegular` golden, not here.
     */
    @Test
    fun handles_stay_composed_but_inert_whenever_a_drag_could_not_be_saved_or_a_write_is_pending() {
        scrolls = ready(overSettledLibrary = false)
        show()
        composeRule.onAllNodesWithContentDescription("Drag to reorder").assertCountEquals(4)

        dragFirstHandle(rowsDown = 2.2f)
        assertTrue("an inert handle starts no drag", settles.isEmpty())
        assertEquals(listOf("Track 1", "Track 2", "Track 3", "Track 4"), rows())

        composeRule.runOnIdle { scrolls = ready() }
        composeRule.waitForIdle()
        composeRule.onAllNodesWithContentDescription("Drag to reorder").assertCountEquals(4)
        dragFirstHandle(rowsDown = 2.2f)
        assertEquals(1, settles.size)
        val settled = settles.single()

        dragFirstHandle(rowsDown = 2.2f)
        assertEquals("no second drag while the write is pending", 1, settles.size)
        assertEquals(settled.map { "Track $it" }, rows())

        val written = settled.map { id -> "/m/$id.flac" }
        composeRule.runOnIdle {
            window = RootedOrderSettle.answered(window, RootedScrollResult.Updated(rule.copy(order = written))).window
            stored = settled
            scrolls = ready(order = written)
            window = RootedOrderSettle.viewTicked(window, (scrolls as RootedScrolls.Ready).views.single(), gone = false)
        }
        composeRule.waitForIdle()
        assertNull("the view carries the order, so the window is gone", window)
        dragFirstHandle(rowsDown = 2.2f)
        assertEquals(2, settles.size)
    }

    /**
     * TA1: Shows a manual playlist's wiring (an `onMoveTrack` that applies each move to the stored order, as the
     *   playlist store does, and no `onOrderSettled`), drags the first handle across rows; asserts `onMoveTrack`
     *   heard the moves one by one, no settle was reported, and the rows hold the dragged order.
     * TA2: A normal playlist's drag-to-reorder is exactly what it was: every step of the drag reaches the playlist as it
     *   happens.
     * TA3: Preserves the manual-playlist path's behaviour unchanged (Rooted Scroll G3, "the manual and BIT-PERFECT
     *   detail paths stay behaviour-identical"; Rite of the Authored Hand G3). Catches the mutation that stops
     *   forwarding a manual page's moves to `onMoveTrack` (the recorded moves are then empty).
     */
    @Test
    fun a_manual_page_still_reports_each_move_through_onMoveTrack() {
        show(asManualPage = true)
        dragFirstHandle(rowsDown = 2.2f)

        assertTrue("onMoveTrack heard the drag", moves.isNotEmpty())
        assertTrue(settles.isEmpty())
        assertEquals("the rows are the order the moves made", stored.map { "Track $it" }, rows())
        assertTrue(rows().first() != "Track 1")
    }

    /**
     * TA1: Shows a folder playlist whose listener's order differs from its folder order (folder order 4, 3, 2, 1);
     *   asserts the five chips; taps the Folder chip and asserts the rows follow the folder order and no drag handle is
     *   shown; taps the Manual chip and asserts the listener's order and the handles return.
     * TA2: A folder playlist offers the same five ways of looking as a normal one, and the Folder one always shows the
     *   folder's own order whatever the listener has arranged; the handles belong to the listener's order only.
     * TA3: Preserves section 5.9 B.7 / F10 (five chips; FOLDER sorts by the view's folderOrder; the handles show only
     *   under MANUAL). Catches the mutation that hides a chip, sorts Folder by path and title (1, 2, 3, 4), or shows the
     *   handles under Folder.
     */
    @Test
    fun a_folder_page_offers_five_chips_and_the_folder_chip_shows_the_folder_order() {
        show(folder = listOf(4L, 3L, 2L, 1L))

        composeRule.onNodeWithContentDescription("Manual order").assertExists()
        listOf("Title", "Artist", "Album", "Folder").forEach { composeRule.onNodeWithText(it).assertExists() }
        composeRule.onAllNodesWithContentDescription("Drag to reorder").assertCountEquals(4)

        composeRule.onNodeWithText("Folder").performClick()
        composeRule.waitForIdle()
        assertEquals(listOf("Track 4", "Track 3", "Track 2", "Track 1"), rows())
        composeRule.onAllNodesWithContentDescription("Drag to reorder").assertCountEquals(0)

        composeRule.onNodeWithContentDescription("Manual order").performClick()
        composeRule.waitForIdle()
        assertEquals(listOf("Track 1", "Track 2", "Track 3", "Track 4"), rows())
        composeRule.onAllNodesWithContentDescription("Drag to reorder").assertCountEquals(4)
    }
}
