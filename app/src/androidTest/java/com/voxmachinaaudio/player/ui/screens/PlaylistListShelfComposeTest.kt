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

import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.unit.dp
import androidx.test.espresso.Espresso
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.voxmachinaaudio.player.data.PlaylistRepository
import com.voxmachinaaudio.player.data.Song
import com.voxmachinaaudio.player.data.ShelfOrder
import com.voxmachinaaudio.player.data.ShelfOrderResult
import com.voxmachinaaudio.player.data.rooted.RootedScroll
import com.voxmachinaaudio.player.ui.theme.VoxMachinaSecundusTheme
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions
import com.voxmachinaaudio.player.ui.util.VoxDimensions
import com.voxmachinaaudio.player.ui.viewmodel.RootedScrollTexts
import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Instrumented Compose test of the REAL [PlaylistListScreen] under the Playlists tab's reorder and swipe-to-delete wiring
 * (Rite of the Arrayed Shelf, G3, lock §5.1, §5.3, §5.7 I-AS-1 to I-AS-4, I-AS-7), driven by touch on the real handles and
 * cards, from the gesture to the cards on screen. The host in this file plays the part of the Playlists route and of the
 * two stores: [FakeStore] receives the settled order the screen reports, answers with the typed result the test chooses
 * (computing `Applied.order` with the REAL [ShelfOrder.permute], as the stores do), and shows it to the screen only when
 * the test says its flow has ticked. So the chain tracker, then `ShelfOrderSettle`, then a store, is the production one;
 * only the stores' storage is replaced. (The stores themselves are attested on the JVM, and the window reducer against
 * the real rooted store in `ShelfOrderSettleStoreTest`.)
 *
 * Run on a device or emulator, the screen awake: `./gradlew :app:connectedDebugAndroidTest
 * -Pandroid.testInstrumentationRunnerArguments.class=com.voxmachinaaudio.player.ui.screens.PlaylistListShelfComposeTest`.
 *
 * Attestation charter: `Doctrine/test_attestation_charter.md`. Each test carries its own TA block.
 */
@RunWith(AndroidJUnit4::class)
class PlaylistListShelfComposeTest {

    @get:Rule
    val composeRule = createComposeRule()

    private enum class Answer { HOLD, TICK_FIRST, FAIL }

    /** One group's store: the order its flow shows, the writes it has taken, and how it answers the next. */
    private class FakeStore(initial: List<String>) {
        var stored by mutableStateOf(initial)
        val writes = mutableListOf<List<String>>()
        var answer = Answer.HOLD
        private var next: List<String>? = null

        suspend fun reorder(ids: List<String>): ShelfOrderResult {
            writes += ids
            if (answer == Answer.FAIL) return ShelfOrderResult.Failed
            val sources = ShelfOrder.permute(stored, ids) ?: return ShelfOrderResult.Unchanged
            val order = sources.map { stored[it] }
            if (answer == Answer.TICK_FIRST) stored = order else next = order
            return ShelfOrderResult.Applied(order)
        }

        /** The flow ticks: the screen is shown what the store saved. */
        fun tick() {
            stored = next!!
        }
    }

    private val folder = FakeStore(listOf("f1", "f2"))
    private val manual = FakeStore(listOf("m1", "m2", "m3"))
    private val told = mutableListOf<Unit>()
    private val deleted = mutableListOf<String>()
    private val toggled = mutableListOf<String>()
    private val opened = mutableListOf<String>()
    private val played = mutableListOf<String>()

    /** The one library track every manual playlist holds, so that Play is enabled on its card. */
    private val track = Song(
        id = 1L, title = "Track", artist = "Performer", album = "Record", albumId = 1L, durationMs = 180_000L,
        uri = "content://media/audio/1", albumArtUri = null, folderPath = "/m", dateAdded = 0L, fileName = "1.flac",
    )

    private val names = mapOf(
        "f1" to "Folder One", "f2" to "Folder Two", "m1" to "Manual One", "m2" to "Manual Two", "m3" to "Manual Three",
    )

    /** The export selection the host shows (null: no export mode); a test changes it to enter or leave the mode. */
    private var exportState by mutableStateOf<List<String>?>(null)

    private fun show(exportSelection: List<String>? = null) {
        exportState = exportSelection
        composeRule.setContent {
            VoxMachinaSecundusTheme {
                CompositionLocalProvider(LocalVoxDimensions provides VoxDimensions.from(390, 844)) {
                    PlaylistListScreen(
                        hasDac = false,
                        deviceName = null,
                        bitPerfectTracks = emptyList(),
                        scanProgress = null,
                        manualPlaylists = manual.stored.map {
                            PlaylistRepository.Playlist(id = it, name = names.getValue(it), entries = listOf(PlaylistRepository.PlaylistEntry.Resolved(1L)))
                        },
                        allSongs = listOf(track),
                        onPopulateBitPerfect = {},
                        onClearBitPerfect = {},
                        onBitPerfectTap = {},
                        onManualPlaylistTap = { opened += it.id },
                        onPlayPlaylist = { played += it.id },
                        onDeletePlaylist = { deleted += it.id },
                        onCreatePlaylist = {},
                        rootedRules = folder.stored.map { RootedScroll(it, names.getValue(it), "/m/$it", includeSubfolders = true) },
                        onDeleteRooted = { deleted += it.id },
                        onReorderManual = manual::reorder,
                        onReorderRooted = folder::reorder,
                        onShelfOrderFailed = { told += Unit },
                        exportSelection = exportState,
                        onToggleExportSelection = { toggled += it },
                    )
                }
            }
        }
        composeRule.waitForIdle()
    }

    /** The cards' titles on screen, top to bottom. */
    private fun cards(): List<String> = names.values
        .filter { composeRule.onAllNodesWithText(it).fetchSemanticsNodes().isNotEmpty() }
        .sortedBy { composeRule.onNodeWithText(it).fetchSemanticsNode().positionInRoot.y }

    private fun top(title: String) = composeRule.onNodeWithText(title).fetchSemanticsNode().positionInRoot.y

    /** The top of the FOLDER PLAYLISTS header, whose text `VoxScreenHeader` draws as "+ FOLDER PLAYLISTS +". */
    private fun headerTop() =
        composeRule.onNodeWithText(RootedScrollTexts.GROUP_HEADER, substring = true).fetchSemanticsNode().positionInRoot.y

    /**
     * The distance from one card's top to the next card's, read from the two folder cards, which no test reorders and which
     * are therefore always adjacent. (Manual cards are not a safe ruler: once dragged, two titles are a signed, multiple-slot
     * distance apart, and a "down" drag would go up or too far.)
     */
    private fun pitch() = abs(top("Folder Two") - top("Folder One"))

    /** Presses the handle of the [index]th card from the top and moves it by [cards] pitches, in small steps, and lets go. */
    private fun drag(index: Int, cards: Float) {
        val step = pitch() * cards / 12f
        composeRule.onAllNodesWithContentDescription("Drag to reorder")[index].performTouchInput {
            down(center)
            advanceEventTime(100)
            repeat(12) { moveBy(Offset(0f, step)); advanceEventTime(16) }
            advanceEventTime(100)
            up()
        }
        composeRule.waitForIdle()
    }

    /**
     * Holds the pointer down on the node for [holdMs] (the long-press timeout is 500ms of the test clock), then moves it
     * by [cards] pitches in small steps, and lets go. [at] is where in the node it presses (its centre by default).
     */
    private fun longPressDrag(
        node: androidx.compose.ui.test.SemanticsNodeInteraction,
        cards: Float,
        holdMs: Long = 700,
        at: (androidx.compose.ui.test.TouchInjectionScope.() -> Offset)? = null,
    ) {
        val step = pitch() * cards / 12f
        node.performTouchInput {
            down(at?.invoke(this) ?: center)
            advanceEventTime(holdMs)
            repeat(12) { moveBy(Offset(0f, step)); advanceEventTime(16) }
            advanceEventTime(100)
            up()
        }
        composeRule.waitForIdle()
    }

    /** A tap on the dialog's scrim: a touch 8% in from the left edge (clear of the back-gesture strip), mid-height, outside the dialog. */
    private fun tapScrim() {
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            // 8% in from the left edge: clear of the system back-gesture strip, and still outside the dialog.
            val x = InstrumentationRegistry.getInstrumentation().targetContext.resources.displayMetrics.widthPixels * 0.08f
            val event = MotionEvent.obtain(SystemClock.uptimeMillis(), SystemClock.uptimeMillis(), action, x, 600f, 0)
            event.source = InputDevice.SOURCE_TOUCHSCREEN
            automation.injectInputEvent(event, true)
            event.recycle()
        }
        composeRule.waitForIdle()
    }

    /** The dialog's title is drawn by `VoxDialogTitle` as "+ Delete Playlist +", so it is found by substring. */
    private companion object {
        const val DIALOG_TITLE = "Delete Playlist"
    }

    /** The screen's order, top to bottom: the manual cards, the divider, the FOLDER PLAYLISTS header, the folder cards. */
    private val start = listOf("Manual One", "Manual Two", "Manual Three", "Folder One", "Folder Two")

    /**
     * TA1: Drags the first manual card two places down by its handle; asserts the manual store took exactly one write with
     *   the settled ids and the folder store none; asserts the cards stay in the dragged order while the store's flow has
     *   NOT ticked; tries a second drag in the same group and asserts it writes nothing; ticks the flow and asserts the
     *   order stands; drags again and asserts a second write.
     * TA2: Letting go of a playlist card saves the order once, and the cards never jump back to the old order while the
     *   Engine is saving; while it saves, the group's cards cannot be dragged again; when the saved order is shown, they can.
     * TA3: Preserves Arrayed Shelf lock §5.1.4 (settle once), §5.1.6 (the group shows the settled order until the store
     *   shows it), §5.1.7 (DRAG inert while the window is open) and I-AS-2, I-AS-3. Catches the mutations that write per
     *   move, show the stored order after the drop, leave the handle live while the window is open, or never close the
     *   window after the flow ticks. Each drag is measured in the folder cards' pitch (always adjacent), never in the manual
     *   cards' own distance, which is a signed multi-slot figure once they have been dragged. Handles are indexed in the
     *   ruled screen order, manual cards first (Arrayed Shelf record §11.18, the Regent's ruling 2026-10-30).
     */
    @Test
    fun a_manual_drag_writes_once_and_the_group_holds_the_settled_order_until_the_store_shows_it() {
        show()
        assertEquals(start, cards())

        drag(index = 0, cards = 2f)
        val settled = listOf("Manual Two", "Manual Three", "Manual One", "Folder One", "Folder Two")
        assertEquals(settled, cards())
        assertEquals(listOf(listOf("m2", "m3", "m1")), manual.writes)
        assertTrue(folder.writes.isEmpty())

        drag(index = 0, cards = 1f)
        assertEquals("busy: nothing more is written, nothing moves", 1, manual.writes.size)
        assertEquals(settled, cards())

        manual.tick()
        composeRule.waitForIdle()
        assertEquals("the store now shows what the group showed", settled, cards())

        manual.answer = Answer.TICK_FIRST
        drag(index = 0, cards = 1f)
        assertEquals("free again after the flow ticked", 2, manual.writes.size)
        assertEquals(listOf("Manual Three", "Manual Two", "Manual One", "Folder One", "Folder Two"), cards())
    }

    /**
     * TA1: Sets the store to tick its flow BEFORE it answers, drags a manual card one place down, then drags again at
     *   once; asserts the cards show the dragged order, two writes were taken (the group was free at the answer), and nothing
     *   was told.
     * TA2: If the Engine has already shown the saved order by the time it reports the save finished, the cards are released
     *   at once and can be dragged again without waiting for any further change.
     * TA3: Preserves I-AS-3 (no hang), composed: a window opened over an order the flow already shows is released.
     *   What closes it here is the keyed `ShelfWindowTick`, which re-evaluates when the window changes; the at-the-answer
     *   evaluation of the Scrutator's G2 carry (2) is pinned in the reducer by `ShelfOrderSettleTest` and
     *   `ShelfOrderSettleStoreTest`, not by this test. Catches the mutation that never releases such a window: the second
     *   drag would write nothing. Handles are indexed in the ruled screen order, manual cards first (Arrayed Shelf record
     *   §11.18, the Regent's ruling 2026-10-30).
     */
    @Test
    fun a_flow_that_ticked_before_the_answer_releases_the_group_at_the_answer() {
        manual.answer = Answer.TICK_FIRST
        show()
        drag(index = 0, cards = 1f)
        assertEquals(listOf("Manual Two", "Manual One", "Manual Three", "Folder One", "Folder Two"), cards())
        drag(index = 1, cards = 1f)
        assertEquals(2, manual.writes.size)
        assertEquals(listOf("Manual Two", "Manual Three", "Manual One", "Folder One", "Folder Two"), cards())
        assertTrue(told.isEmpty())
    }

    /**
     * TA1: Sets the store to fail, drags a manual card two places down; asserts the cards return to the stored order, one
     *   failure was told, and the group is free (a second drag is written).
     * TA2: If the Engine cannot save the new order, the cards go back to where they were and the listener is told; the
     *   cards are not left waiting.
     * TA3: Preserves lock §5.1.6 (`Failed` closes the window, the group reconciles, the failure is said) and `charter.md`
     *   §VI.1 (never swallowed), composed. Catches the mutation that leaves the dragged order on screen, or says nothing.
     *   Handles are indexed in the ruled screen order, manual cards first (Arrayed Shelf record §11.18, the Regent's
     *   ruling 2026-10-30).
     */
    @Test
    fun a_store_that_does_not_take_the_order_puts_the_cards_back_and_the_listener_is_told() {
        manual.answer = Answer.FAIL
        show()
        drag(index = 0, cards = 2f)
        assertEquals(start, cards())
        assertEquals(1, told.size)
        assertEquals(1, manual.writes.size)
        drag(index = 0, cards = 1f)
        assertEquals("the group is free again", 2, manual.writes.size)
        assertEquals(2, told.size)
    }

    /**
     * TA1: Carries the last manual card down over both folder cards and lets go; carries the first folder card up over
     *   the manual cards and lets go (each already stands at the edge of its group, nearest the other); asserts, each time, that no store took a write that moved a card out of its group,
     *   that the cards stand in their groups (manual above folder) and in their own order.
     * TA2: A playlist card carried over the other group of cards settles in the nearest place of its own group; no card is
     *   ever filed into the other group, and the other group's cards do not shuffle aside.
     * TA3: Preserves I-AS-1 (confinement) and lock §5.1.2 (the model guard, with the visual exclusion on top; the card may
     *   be carried over the other group but settles in its own), composed. Catches the mutation that drops the key guard
     *   and the visual exclusion: a card would be written into the other group, or the other group would reorder.
     *   Re-aimed for the ruled screen order, manual cards first (Arrayed Shelf record §11.18, the Regent's ruling
     *   2026-10-30).
     */
    @Test
    fun a_card_carried_over_the_other_group_settles_in_its_own() {
        show()
        drag(index = 2, cards = 3f)
        assertEquals(start, cards())
        assertTrue(folder.writes.isEmpty())
        assertTrue(manual.writes.isEmpty())

        drag(index = 3, cards = -3f)
        assertEquals(start, cards())
        assertTrue(folder.writes.isEmpty())
        assertTrue(manual.writes.isEmpty())
    }

    /**
     * TA1: Swipes a manual card and a folder card from end to start; on each dialog presses Cancel, then swipes again and
     *   presses Back, then swipes again and taps the scrim (a touch outside the dialog, injected into the window), then
     *   swipes once more and presses Cancel; asserts the confirmation is raised every time, that after Cancel, Back and
     *   the scrim the card is back at its place with no gap, and that nothing was deleted. The dialog is found by its title drawn as
     *   "+ Delete Playlist +" (by substring: an exact match found nothing, so every "no dialog" assertion held vacuously until
     *   the G3 first run), and each swipe's assertion names the card and the swipe.
     * TA2: Swiping a playlist card asks whether to delete it; whichever way the question is put away (Cancel, tapping
     *   outside, Back), the card comes back, and the next swipe asks again; nothing is deleted without saying Delete.
     * TA3: Preserves I-AS-4 ("No gesture deletes a playlist without the dialog's Confirm. Every other way the dialog can
     *   leave returns the card to rest in its place, with no gap, and the next swipe raises the dialog again") on both kinds.
     *   Catches the mutation that drops the reset (the card would stay swiped away and the second swipe would not raise the
     *   dialog), that deletes on the swipe, or that deletes on dismiss.
     */
    @Test
    fun a_swipe_cancelled_by_cancel_or_back_returns_the_card_and_the_next_swipe_asks_again() {
        show()
        for (title in listOf("Manual Two", "Folder Two")) {
            val home = composeRule.onNodeWithText(title).fetchSemanticsNode().positionInRoot
            composeRule.onNodeWithText(title).performTouchInput { swipeLeft() }
            composeRule.waitForIdle()
            composeRule.onNodeWithText(DIALOG_TITLE, substring = true).assertExists("$title: swipe 1 raised no dialog")
            composeRule.onNodeWithText("Cancel").performClick()
            composeRule.waitForIdle()
            composeRule.onAllNodesWithText(DIALOG_TITLE, substring = true).assertCountEquals(0)
            assertEquals("$title is back, no gap", home, composeRule.onNodeWithText(title).fetchSemanticsNode().positionInRoot)

            composeRule.onNodeWithText(title).performTouchInput { swipeLeft() }
            composeRule.waitForIdle()
            composeRule.onNodeWithText(DIALOG_TITLE, substring = true).assertExists("$title: swipe 2 raised no dialog")
            Espresso.pressBack()
            composeRule.waitForIdle()
            composeRule.onAllNodesWithText(DIALOG_TITLE, substring = true).assertCountEquals(0)
            assertEquals("$title is back after Back", home, composeRule.onNodeWithText(title).fetchSemanticsNode().positionInRoot)

            composeRule.onNodeWithText(title).performTouchInput { swipeLeft() }
            composeRule.waitForIdle()
            composeRule.onNodeWithText(DIALOG_TITLE, substring = true).assertExists("$title: swipe 3 raised no dialog")
            tapScrim()
            composeRule.onAllNodesWithText(DIALOG_TITLE, substring = true).assertCountEquals(0)
            assertEquals("$title is back after the scrim", home, composeRule.onNodeWithText(title).fetchSemanticsNode().positionInRoot)

            composeRule.onNodeWithText(title).performTouchInput { swipeLeft() }
            composeRule.waitForIdle()
            composeRule.onNodeWithText(DIALOG_TITLE, substring = true).assertExists("$title: swipe 4 raised no dialog")
            composeRule.onNodeWithText("Cancel").performClick()
            composeRule.waitForIdle()
        }
        assertTrue(deleted.isEmpty())
        assertEquals(start, cards())
    }

    /**
     * TA1: Swipes a manual card, presses Delete in the dialog, and waits for the delete; asserts exactly that playlist's id
     *   was handed to the host's delete, once; swipes a folder card and does the same.
     * TA2: Saying Delete to the question a swipe raises deletes that playlist, and only it.
     * TA3: Preserves lock §5.3.3 (Confirm collapses the card, then deletes through the existing `onDeletePlaylist` /
     *   `onDeleteRooted`) and I-AS-4. Catches the mutation that never calls the delete, or calls it for another card.
     */
    @Test
    fun confirming_the_dialog_deletes_that_playlist_through_the_host() {
        show()
        composeRule.onNodeWithText("Manual Two").performTouchInput { swipeLeft() }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Delete").performClick()
        composeRule.waitUntil(timeoutMillis = 3_000) { deleted.isNotEmpty() }
        assertEquals(listOf("m2"), deleted)

        composeRule.onNodeWithText("Folder One").performTouchInput { swipeLeft() }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Delete").performClick()
        composeRule.waitUntil(timeoutMillis = 3_000) { deleted.size == 2 }
        assertEquals(listOf("m2", "f1"), deleted)
    }

    /**
     * TA1: Presses Manual One's Play, holds 700ms and drags it two cards down, then lets go; asserts no card moved and no
     *   store took a write; then holds 700ms on Play and lets go in place; asserts Play's own handler fired for that card,
     *   once.
     * TA2: A long-press that begins on Play is Play's: it never lifts the card and carries it away, and holding the button
     *   and letting go in place still plays.
     * TA3: Preserves Arrayed Shelf lock §5.1.1 ("Play, Shuffle and the warning glyph keep their own taps; a long-press that
     *   begins on one of them does not start a drag") and I-AS-7, composed (the Errant's F2, witnessed on the emulator).
     *   Catches the mutation that puts the body's long-press drag back on the whole card: the drag from Play would
     *   lift and move the card. Manual One's Play is the first in the ruled screen order, manual cards first (Arrayed
     *   Shelf record §11.18, the Regent's ruling 2026-10-30).
     */
    @Test
    fun a_long_press_that_begins_on_play_lifts_nothing_and_play_still_plays() {
        show()
        val play = composeRule.onAllNodesWithContentDescription("Play")[0]
        longPressDrag(play, cards = 2f)
        assertEquals(start, cards())
        assertTrue(manual.writes.isEmpty())
        assertTrue(folder.writes.isEmpty())

        play.performTouchInput { down(center); advanceEventTime(700); up() }
        composeRule.waitForIdle()
        assertEquals(listOf("m1"), played)
        assertTrue(opened.isEmpty())
        assertEquals(start, cards())
    }

    /**
     * TA1: With the store ticking at once, holds on Manual One's art 700ms and drags it one card down; then holds on its
     *   title (now second) 700ms and drags it one card down again; asserts the cards moved each time, the store took two
     *   writes, and the playlist was not opened.
     * TA2: Pressing and holding a playlist card's picture or its name lifts the card and carries it to a new place, as the
     *   handle does; a hold on the art or the title is the card's body.
     * TA3: Preserves lock §5.1.1 ("long-press on the card's body (art, title, count line) ALSO lifts it") and F7a, composed:
     *   the regression row for scoping the body drag to its carriers. Catches the mutation that scopes it away from the art
     *   or the title. The expected orders are those of the ruled screen order, manual cards first (Arrayed Shelf record
     *   §11.18, the Regent's ruling 2026-10-30).
     */
    @Test
    fun a_body_long_press_drag_begun_on_the_art_or_on_the_title_lifts_and_moves_the_card() {
        manual.answer = Answer.TICK_FIRST
        show()
        longPressDrag(composeRule.onNodeWithText("Manual One"), cards = 1f, at = { Offset(70.dp.toPx(), centerY) })
        assertEquals(listOf("Manual Two", "Manual One", "Manual Three", "Folder One", "Folder Two"), cards())
        assertEquals(1, manual.writes.size)

        longPressDrag(composeRule.onNodeWithText("Manual One", useUnmergedTree = true), cards = 1f)
        assertEquals(listOf("Manual Two", "Manual Three", "Manual One", "Folder One", "Folder Two"), cards())
        assertEquals(2, manual.writes.size)
        assertTrue(opened.isEmpty())
    }

    /**
     * TA1: With the test clock held (autoAdvance off), measures every card's signed distance from the FOLDER PLAYLISTS header
     *   (the manual cards stand above it, the folder cards below) with the export mode on and settled, leaves the mode, then
     *   enters it again and steps the clock frame by frame; asserts the header moved down at once (the sticky header was
     *   inserted above the groups: a guard against a vacuous pass) and that, on each of the next three frames, every card
     *   stands at the same distance from its header as when settled.
     * TA2: When the list above the playlists changes height (choosing playlists to export puts a header above them), the
     *   playlist cards move down together with their group header in the same instant; they do not drift after it, and a
     *   header is not drawn over a card while the cards catch up.
     * TA3: Preserves Arrayed Shelf lock I-AS-6 (a card at rest moves as before the rite) and the pre-seal Errant's CC-1
     *   (lock section 11.16, witnessed on the emulator: the folder header drawn over a card for about 400ms), with fork B'
     *   (RULED): a card glides only while its group is reordered. Catches the mutation that gives the cards the library's
     *   default `animateItem` back (the spring and fade the tab's other rows do not have): the cards then trail the header.
     *   Distances are signed for the ruled screen order, manual cards first (Arrayed Shelf record §11.18, the Regent's
     *   ruling 2026-10-30).
     */
    @Test
    fun a_change_of_height_above_the_groups_moves_the_cards_with_their_headers() {
        show()
        val titles = start
        fun gaps() = titles.map { top(it) - headerTop() }

        exportState = emptyList()
        composeRule.waitForIdle()
        val settled = gaps()
        exportState = null
        composeRule.waitForIdle()

        val headerBefore = headerTop()
        composeRule.mainClock.autoAdvance = false
        try {
            exportState = emptyList()
            for (frame in 1..3) {
                composeRule.mainClock.advanceTimeByFrame()
                assertTrue("frame $frame: the header moved down at once", headerTop() > headerBefore + 20f)
                val now = gaps()
                titles.indices.forEach { i ->
                    assertEquals("frame $frame: ${titles[i]} keeps its place beside the header", settled[i], now[i], 1f)
                }
            }
        } finally {
            composeRule.mainClock.autoAdvance = true
        }
    }

    /**
     * TA1: With the test clock held, presses Manual One's handle, drags it down past Manual Two frame by frame, and records
     *   Manual Two's top after each frame; asserts at least five frames caught it between its two places (a spring, not a
     *   jump), and that it came to rest one card pitch higher; lets go.
     * TA2: While a card is carried over its neighbour, the neighbour slides out of the way; it does not jump.
     * TA3: Preserves fork B' (RULED: the placement spring is live "only while a drag is in progress") and lock section 5.1
     *   (the swap is seen). Catches the mutation that removes the spring in a drag (every card is then placed at once and no
     *   frame is caught in between), which is what a B' that never turned the spring on would do. Manual One's handle is the
     *   first, in the ruled screen order, manual cards first (Arrayed Shelf record §11.18, the Regent's ruling 2026-10-30).
     */
    @Test
    fun the_neighbour_of_a_carried_card_slides_aside_it_does_not_jump() {
        show()
        val pitch = pitch()
        val rest = top("Manual Two")
        composeRule.mainClock.autoAdvance = false
        try {
            val samples = mutableListOf<Float>()
            composeRule.onAllNodesWithContentDescription("Drag to reorder")[0].performTouchInput { down(center) }
            composeRule.mainClock.advanceTimeByFrame()
            repeat(40) {
                composeRule.onRoot().performTouchInput { moveBy(Offset(0f, pitch * 1.4f / 40f)) }
                composeRule.mainClock.advanceTimeByFrame()
                samples += top("Manual Two")
            }
            repeat(40) {
                composeRule.mainClock.advanceTimeByFrame()
                samples += top("Manual Two")
            }
            composeRule.onRoot().performTouchInput { up() }
            val between = samples.count { it > rest - pitch + 3f && it < rest - 3f }
            assertTrue("the neighbour was seen in between its places at $between frames (rest $rest, pitch $pitch): $samples", between >= 5)
            assertEquals("it came to rest one card higher", rest - pitch, samples.last(), 2f)
        } finally {
            composeRule.mainClock.autoAdvance = true
        }
    }

    /**
     * TA1: With the test clock held and a store that fails, drags Manual One down past Manual Two and holds it there until
     *   Manual Two has settled in its new place; lets go; records Manual Two's top after each frame; asserts it was caught
     *   between its two places at five frames or more on its way back, ended at its first place, and the failure was told.
     * TA2: When the Engine cannot save a new order, the cards slide back to where they were; they do not jump.
     * TA3: Preserves fork B' (RULED: "a failure's revert still move[s] smoothly") and lock section 5.1.6 (`Failed` closes the
     *   window and the group shows the store's order in that same step). That step changes the order and closes the window
     *   in one composition, so the spring must outlive the window. Catches the mutation that lets the spring go with the
     *   window (the linger removed): the revert would be drawn in one frame. Manual One's handle is the first, in the ruled
     *   screen order, manual cards first (Arrayed Shelf record §11.18, the Regent's ruling 2026-10-30).
     */
    @Test
    fun a_failed_save_slides_the_cards_back_it_does_not_snap_them() {
        manual.answer = Answer.FAIL
        show()
        val pitch = pitch()
        val rest = top("Manual Two")
        composeRule.mainClock.autoAdvance = false
        try {
            composeRule.onAllNodesWithContentDescription("Drag to reorder")[0].performTouchInput { down(center) }
            composeRule.mainClock.advanceTimeByFrame()
            repeat(40) {
                composeRule.onRoot().performTouchInput { moveBy(Offset(0f, pitch * 1.4f / 40f)) }
                composeRule.mainClock.advanceTimeByFrame()
            }
            composeRule.mainClock.advanceTimeBy(800)
            assertEquals("Manual Two settled one card higher while carried", rest - pitch, top("Manual Two"), 2f)

            composeRule.onRoot().performTouchInput { up() }
            val samples = mutableListOf<Float>()
            repeat(60) {
                composeRule.mainClock.advanceTimeByFrame()
                samples += top("Manual Two")
            }
            val between = samples.count { it > rest - pitch + 3f && it < rest - 3f }
            assertTrue("the revert was seen in between at $between frames (rest $rest, pitch $pitch): $samples", between >= 5)
            assertEquals("Manual Two is back in its first place", rest, samples.last(), 2f)
            assertEquals(1, told.size)
        } finally {
            composeRule.mainClock.autoAdvance = true
        }
    }

    /**
     * TA1: Holds still on Manual One's handle for 700ms of the test clock, then drags it one card down, and asserts the
     *   manual store took exactly ONE write, with the cards in the dragged order, and that no playlist was opened; then
     *   pulls Manual Three's handle up at once (no hold) and asserts exactly one more write; then taps Manual Two's handle
     *   and asserts it opened that playlist and wrote nothing.
     * TA2: A card picked up by holding its handle, then carried, is carried once and lands once; picking it up by pulling
     *   the handle at once does the same; and a plain tap on the handle still opens the playlist, as a tap on the card does.
     * TA3: Preserves fork CC-2 (RULED a: the handle also carries the hold) and its C3 dual-start check: the two detectors on
     *   the handle never both start (the hold is chained last, so it consumes first), and a tap, which neither consumes,
     *   still reaches the card. Catches the mutation that chains the hold before the vertical detector, or lets both start
     *   (a hold then a move would write twice, or never settle), and the one that makes the handle swallow a tap. (The
     *   still hold's lift and its release are in `PlaylistListShelfRealTimeTest`, which has the real clock they need.)
     *   Handles are indexed in the ruled screen order, manual cards first (Arrayed Shelf record §11.18, the Regent's
     *   ruling 2026-10-30).
     */
    @Test
    fun the_handle_carries_the_card_once_whether_held_or_pulled_and_a_tap_on_it_still_opens_the_playlist() {
        manual.answer = Answer.TICK_FIRST
        show()
        longPressDrag(composeRule.onAllNodesWithContentDescription("Drag to reorder")[0], cards = 1f)
        assertEquals("a hold then a move on the handle is ONE drag", 1, manual.writes.size)
        assertEquals(listOf("Manual Two", "Manual One", "Manual Three", "Folder One", "Folder Two"), cards())
        assertTrue(opened.isEmpty())

        drag(index = 2, cards = -1f)
        assertEquals("a pull on the handle is one drag", 2, manual.writes.size)
        assertEquals(listOf("Manual Two", "Manual Three", "Manual One", "Folder One", "Folder Two"), cards())
        assertTrue(opened.isEmpty())

        composeRule.onAllNodesWithContentDescription("Drag to reorder")[0].performTouchInput { click() }
        composeRule.waitForIdle()
        assertEquals("a tap on the handle opens the playlist", listOf("m2"), opened)
        assertEquals(2, manual.writes.size)
    }

    /**
     * TA1: Shows the list in the export selection mode; taps a card's handle; drags a card by its handle; swipes a card;
     *   asserts the tap toggled that card's selection, nothing was written and no delete dialog was raised, and the handles
     *   are still there.
     * TA2: While choosing playlists to export, a card cannot be dragged or swiped, and a tap on the handle's place chooses
     *   the playlist as a tap anywhere on the card does; nothing under the handle swallows it, and no card shifts.
     * TA3: Preserves lock §5.4 as amended at fork G3-F2 (the export mode renders NO drag modifier and its swipe box has
     *   its gestures DISABLED, stays composed; the handle stays composed and carries no pointer node, so a tap reaches the
     *   toggle) and I-AS-7 ("In the export mode only tap and long-press toggle, and nothing is swallowed"). Catches the
     *   mutation that leaves the drag or swipe live in the mode (`gesturesEnabled` left true: the swipe raises the dialog),
     *   or gives the handle a click handler. Manual One's handle is the first, in the ruled screen order, manual cards
     *   first (Arrayed Shelf record §11.18, the Regent's ruling 2026-10-30).
     */
    @Test
    fun in_the_export_mode_the_handle_toggles_and_neither_drag_nor_swipe_acts() {
        show(exportSelection = emptyList())
        composeRule.onAllNodesWithContentDescription("Drag to reorder").assertCountEquals(5)

        composeRule.onAllNodesWithContentDescription("Drag to reorder")[0].performClick()
        assertEquals(listOf("m1"), toggled)

        drag(index = 0, cards = 2f)
        composeRule.onNodeWithText("Manual Two").performTouchInput { swipeLeft() }
        composeRule.waitForIdle()
        composeRule.onAllNodesWithText(DIALOG_TITLE, substring = true).assertCountEquals(0)
        assertTrue(manual.writes.isEmpty())
        assertEquals(start, cards())
    }

    /**
     * TA1: Shows the export selection mode; for each of two manual cards, taps the title, long-presses the
     *   title, taps the handle and long-presses the handle; asserts every one of the eight touches toggled that card's
     *   selection (one toggle each, so a long-press toggles once, not twice), none opened a playlist, raised
     *   a dialog or wrote an order, and the title text is found unmerged so the touch lands on the card's body, not on its
     *   merged centre. (The existing row above covers the handle's tap, a drag and a swipe; this one adds the body's tap and
     *   long-press and the handle's long-press.)
     * TA2: While choosing playlists to export, pressing a card's name or its handle, briefly or for long, chooses the playlist;
     *   the card's disabled swipe frame under it takes none of these touches.
     * TA3: Preserves lock §5.4 as amended at fork G3-F2 (the swipe box stays composed in the mode with its gestures disabled;
     *   "the disabled box must lay no pointer node that swallows the toggle's tap") and I-AS-7 ("In the export mode only tap
     *   and long-press toggle, and nothing is swallowed"). HONEST LIMIT: a draggable that is ENABLED does not consume a still
     *   tap or a still long-press either, so this row cannot tell `gesturesEnabled = false` from `true`; that is the swipe row
     *   above's work. It pins the constraint against a future shape that DOES consume (a disabled clickable laid over the card),
     *   which would turn every touch here dead. Handles are indexed in the ruled screen order, manual cards first (Arrayed
     *   Shelf record §11.18, the Regent's ruling 2026-10-30).
     */
    @Test
    fun in_the_export_mode_a_tap_and_a_long_press_on_the_body_and_on_the_handle_still_toggle_the_card() {
        show(exportSelection = emptyList())
        // Handle index 0 = Manual One, 2 = Manual Three (the manual cards come first, the two folder cards last). The folder
        // cards are NOT used: this host gives their folders no tracks, so they are not selectable and their touches are
        // suspended in the mode.
        val expected = mutableListOf<String>()
        for ((title, handleIndex, id) in listOf(Triple("Manual One", 0, "m1"), Triple("Manual Three", 2, "m3"))) {
            composeRule.onNodeWithText(title, useUnmergedTree = true).performTouchInput { click() }
            composeRule.waitForIdle()
            expected += id
            assertEquals("$title: a tap on the title toggles", expected, toggled)

            composeRule.onNodeWithText(title, useUnmergedTree = true).performTouchInput { longClick() }
            composeRule.waitForIdle()
            expected += id
            assertEquals("$title: a long-press on the title toggles", expected, toggled)

            composeRule.onAllNodesWithContentDescription("Drag to reorder")[handleIndex].performTouchInput { click() }
            composeRule.waitForIdle()
            expected += id
            assertEquals("$title: a tap on the handle toggles", expected, toggled)

            composeRule.onAllNodesWithContentDescription("Drag to reorder")[handleIndex].performTouchInput { longClick() }
            composeRule.waitForIdle()
            expected += id
            assertEquals("$title: a long-press on the handle toggles", expected, toggled)
        }
        assertTrue(opened.isEmpty())
        composeRule.onAllNodesWithText(DIALOG_TITLE, substring = true).assertCountEquals(0)
        assertTrue(manual.writes.isEmpty() && folder.writes.isEmpty())
        assertEquals(start, cards())
    }

    /**
     * TA1: Swipes a manual card and presses Delete in its dialog with the test clock held (autoAdvance off), lets the
     *   collapse run 50ms, then enters the export mode (which suspends every swipe) and lets it run another 60ms; asserts
     *   that the collapsing card's title is still drawn off to the left, where its swiped frame holds it, and not back at its
     *   resting place; then lets the collapse finish and asserts the delete was handed to the host exactly once.
     * TA2: A card that is shrinking away after "Delete" goes on shrinking away when the swipe is suspended in the middle of it;
     *   it is not redrawn whole at rest for the rest of its collapse.
     * TA3: Preserves the Scrutator-Primus P2-C (§11.14: a collapsing card flashed fully visible when its group's swipe was
     *   suspended within the 250ms) and lock §5.3.3 (Confirm collapses the card, then deletes). A suspension of the swipe
     *   reaches a collapsing card by the export mode here, the same `swipeLive` flip a settle window makes (a drag's settle
     *   cannot be injected within 250ms of a dialog's Delete in this host). Catches the mutation that takes the card's
     *   content out of its swipe box when the swipe is not live: the title would be back at its resting x.
     */
    @Test
    fun a_card_collapsing_after_delete_stays_swiped_away_when_the_swipe_is_suspended_during_the_collapse() {
        show()
        val resting = composeRule.onNodeWithText("Manual Two", useUnmergedTree = true).fetchSemanticsNode().positionInRoot.x
        composeRule.onNodeWithText("Manual Two").performTouchInput { swipeLeft() }
        composeRule.waitForIdle()
        composeRule.onNodeWithText(DIALOG_TITLE, substring = true).assertExists("the swipe raised no dialog")
        val swiped = composeRule.onNodeWithText("Manual Two", useUnmergedTree = true).fetchSemanticsNode().positionInRoot.x
        assertTrue("the card is swiped away (resting x $resting, swiped x $swiped)", swiped < resting - 100f)

        composeRule.mainClock.autoAdvance = false
        try {
            composeRule.onNodeWithText("Delete").performClick()
            composeRule.mainClock.advanceTimeBy(50)
            exportState = emptyList()
            composeRule.mainClock.advanceTimeBy(60)
            val during = composeRule.onNodeWithText("Manual Two", useUnmergedTree = true).fetchSemanticsNode().positionInRoot.x
            assertTrue("still swiped away mid-collapse (resting x $resting, now $during)", during < resting - 100f)
        } finally {
            composeRule.mainClock.autoAdvance = true
        }
        composeRule.waitUntil(timeoutMillis = 3_000) { deleted.isNotEmpty() }
        assertEquals(listOf("m2"), deleted)
    }

    /**
     * TA1: With both groups present, reads the top of every manual card, of the divider, of the FOLDER PLAYLISTS header and
     *   of every folder card; asserts each manual card is above the divider, the divider above the header, and the header
     *   above each folder card. Then empties the manual store and asserts the divider is gone while the header and both
     *   folder cards are still on screen.
     * TA2: The Playlists tab lists the ordinary playlists first, under MY PLAYLISTS; a divider and the FOLDER PLAYLISTS
     *   group follow. A listener with folder playlists only sees no divider, since nothing stands above it.
     * TA3: Preserves Arrayed Shelf record §11.18, the Regent's ruling 2026-10-30 ("normal playlists fall under 'My
     *   Playlists'. Then a divider, then +folder playlists+."). Catches the mutation that puts the folder group back
     *   above the manual cards, that moves the divider out from between the groups, or that draws the divider when
     *   there are no manual playlists. It does not cover manual playlists present with no folder rules, nor an
     *   unreadable store.
     */
    @Test
    fun the_manual_cards_stand_above_the_divider_and_the_folder_group_below_it() {
        show()
        val manualTops = listOf("Manual One", "Manual Two", "Manual Three").map(::top)
        val divider = composeRule.onNodeWithTag("rooted_divider").fetchSemanticsNode().positionInRoot.y
        val header = headerTop()
        val folderTops = listOf("Folder One", "Folder Two").map(::top)
        assertTrue("every manual card is above the divider: $manualTops, divider $divider", manualTops.all { it < divider })
        assertTrue("the divider is above the FOLDER PLAYLISTS header: divider $divider, header $header", divider < header)
        assertTrue("the header is above every folder card: header $header, cards $folderTops", folderTops.all { header < it })

        manual.stored = emptyList()
        composeRule.waitForIdle()
        composeRule.onAllNodesWithTag("rooted_divider").assertCountEquals(0)
        composeRule.onNodeWithText(RootedScrollTexts.GROUP_HEADER, substring = true).assertExists()
        assertEquals(listOf("Folder One", "Folder Two"), cards())
    }
}
