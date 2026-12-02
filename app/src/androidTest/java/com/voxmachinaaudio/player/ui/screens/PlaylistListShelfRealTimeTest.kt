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

import android.graphics.Rect
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.semantics.getAllSemanticsNodes
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.voxmachinaaudio.player.data.PlaylistRepository
import com.voxmachinaaudio.player.data.ShelfOrder
import com.voxmachinaaudio.player.data.ShelfOrderResult
import com.voxmachinaaudio.player.data.Song
import com.voxmachinaaudio.player.ui.theme.VoxMachinaSecundusTheme
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions
import com.voxmachinaaudio.player.ui.util.VoxDimensions
import org.junit.After
import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Instrumented test of the REAL [PlaylistListScreen] in a real activity, with REAL TIME and real window-manager input
 * (Rite of the Arrayed Shelf, G3, the fold of the Veritas findings F1 and F2). `PlaylistListShelfComposeTest` runs under the
 * Compose test rule, whose clock is virtual: a finger held still in real time never completes a long-press there, and a
 * hold injected on the virtual clock does not behave as a finger on the glass does (the up of a completed lift is consumed
 * by the drag, so the tap never follows). The two gestures the Ergonomicus found failing on the emulator, a hold on the card
 * released in place and a long-press begun on Play, are attested HERE, as `adb shell input` makes them.
 *
 * The screen is read through the activity's own semantics owner, never through the test rule, so the clock stays real.
 *
 * Run on a device or emulator, the screen awake: `./gradlew :app:connectedDebugAndroidTest
 * -Pandroid.testInstrumentationRunnerArguments.class=com.voxmachinaaudio.player.ui.screens.PlaylistListShelfRealTimeTest`.
 *
 * Attestation charter: `Doctrine/test_attestation_charter.md`. Each test carries its own TA block.
 */
@RunWith(AndroidJUnit4::class)
class PlaylistListShelfRealTimeTest {

    private lateinit var scenario: ActivityScenario<ComponentActivity>
    private val opened = java.util.Collections.synchronizedList(mutableListOf<String>())
    private val played = java.util.Collections.synchronizedList(mutableListOf<String>())
    private val automation get() = InstrumentationRegistry.getInstrumentation().uiAutomation
    private val density get() = InstrumentationRegistry.getInstrumentation().targetContext.resources.displayMetrics.density

    /**
     * Three library tracks with three DISTINCT cover URIs, which every playlist holds: the art then cycles. The strings must be
     * distinct because `CyclingPlaylistArt` takes `artUris.distinct()`: identical strings collapse to one cover and nothing
     * swaps. (It keys its `Crossfade` on the cycling index, not on the cover.) Coil cannot load these `content://art/N`
     * URIs, and need not. The art swaps every 2s and the outgoing image leaves composition 800ms later, as on a card with
     * several real covers.
     */
    private val tracks = (1L..3L).map { id ->
        Song(
            id = id, title = "Track $id", artist = "Performer", album = "Record", albumId = id, durationMs = 180_000L,
            uri = "content://media/audio/$id", albumArtUri = "content://art/$id", folderPath = "/m", dateAdded = 0L, fileName = "$id.flac",
        )
    }

    /** The order the store holds; changed by a reorder only when [persist] is set (else every reorder answers "unchanged"). */
    private var stored by mutableStateOf(listOf("m1", "m2", "m3"))
    private var persist = false

    /** The export selection the screen shows (null: no export mode); a test changes it to enter or leave the mode. */
    private var exportSelection by mutableStateOf<List<String>?>(null)

    /** The titles by id. `m4` is wide enough to marquee in the card's title slot; the tests that need it add it to [stored]. */
    private val names = mapOf(
        "m1" to "Manual One", "m2" to "Manual Two", "m3" to "Manual Three",
        "m4" to "Manual Four: The Great Procession of the Machine-God Through Every Hall of the Forge",
    )
    private val longName = names.getValue("m4")

    private suspend fun reorderManual(ids: List<String>): ShelfOrderResult {
        if (!persist) return ShelfOrderResult.Unchanged
        val sources = ShelfOrder.permute(stored, ids) ?: return ShelfOrderResult.Unchanged
        val order = sources.map { stored[it] }
        stored = order
        return ShelfOrderResult.Applied(order)
    }

    @Before
    fun setUp() {
        scenario = ActivityScenario.launch(ComponentActivity::class.java)
        scenario.onActivity { activity ->
            activity.setContent {
                VoxMachinaSecundusTheme {
                    CompositionLocalProvider(LocalVoxDimensions provides VoxDimensions.from(390, 844)) {
                        PlaylistListScreen(
                            hasDac = false,
                            deviceName = null,
                            bitPerfectTracks = emptyList(),
                            scanProgress = null,
                            manualPlaylists = stored.map { id ->
                                PlaylistRepository.Playlist(id = id, name = names.getValue(id), entries = tracks.map { PlaylistRepository.PlaylistEntry.Resolved(it.id) })
                            },
                            allSongs = tracks,
                            onPopulateBitPerfect = {},
                            onClearBitPerfect = {},
                            onBitPerfectTap = {},
                            onManualPlaylistTap = { opened += it.id },
                            onPlayPlaylist = { played += it.id },
                            onReorderManual = ::reorderManual,
                            onCreatePlaylist = {},
                            exportSelection = exportSelection,
                            onToggleExportSelection = {},
                        )
                    }
                }
            }
        }
        Thread.sleep(1500)
    }

    @After
    fun tearDown() {
        scenario.close()
    }

    /**
     * The on-screen bounds of the topmost node of the live semantics tree (merged, as the Compose test rule reads it) whose
     * text, or with [description] whose content description, is [label] ([merged] false reads the UNMERGED tree, where a card's
     * title is a node of its own). Read from the activity's own composition on the
     * main thread, so the clock stays the real one.
     */
    @OptIn(InternalComposeUiApi::class)
    private fun bounds(label: String, description: Boolean = false, merged: Boolean = true): Rect {
        var found: Rect? = null
        scenario.onActivity { activity ->
            val root = (activity.findViewById<android.view.ViewGroup>(android.R.id.content).getChildAt(0) as android.view.ViewGroup).getChildAt(0)
            val owner = (root as RootForTest).semanticsOwner
            found = owner.getAllSemanticsNodes(mergingEnabled = merged)
                .filter { node ->
                    if (description) {
                        node.config.getOrNull(SemanticsProperties.ContentDescription)?.any { it == label } == true
                    } else {
                        node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == label } == true
                    }
                }
                .minByOrNull { it.positionOnScreen.y }
                ?.let { Rect(it.positionOnScreen.x.toInt(), it.positionOnScreen.y.toInt(), (it.positionOnScreen.x + it.size.width).toInt(), (it.positionOnScreen.y + it.size.height).toInt()) }
        }
        return found ?: throw AssertionError("no node '$label' on screen")
    }

    private fun inject(action: Int, downTime: Long, x: Float, y: Float) {
        val event = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), action, x, y, 0)
        event.source = InputDevice.SOURCE_TOUCHSCREEN
        automation.injectInputEvent(event, true)
        event.recycle()
    }

    /**
     * Presses at ([x], [y]), holds still for [holdMs] of real time, optionally drags to ([x], [toY]) in steps, calls
     * [whileDown] with the finger still down (the default store answers "unchanged", so a lifted card is back in its place
     * once released: what a lift did can only be seen now), and lets go. The finger is lifted even when [whileDown] throws,
     * so a failed assertion cannot leave a pointer down to spoil the tests that follow.
     */
    private fun press(x: Float, y: Float, holdMs: Long, toY: Float? = null, whileDown: () -> Unit = {}) {
        val down = SystemClock.uptimeMillis()
        inject(MotionEvent.ACTION_DOWN, down, x, y)
        try {
            Thread.sleep(holdMs)
            if (toY != null) {
                for (i in 1..20) {
                    inject(MotionEvent.ACTION_MOVE, down, x, y + (toY - y) * i / 20f)
                    Thread.sleep(16)
                }
                Thread.sleep(200)
            }
            whileDown()
        } finally {
            inject(MotionEvent.ACTION_UP, down, x, if (toY != null) toY else y)
        }
        Thread.sleep(600)
    }

    /** The card's body points: the middle of its title (left of centre) and of its art, as the card is laid out. */
    private fun titlePoint(card: Rect) = card.left + (48 + 44 + 12 + 24) * density to card.top + (8 + 12) * density
    private fun artPoint(card: Rect) = card.left + (48 + 22) * density to card.centerY().toFloat()

    private fun order(): List<String> = listOf("Manual One", "Manual Two", "Manual Three").sortedBy { bounds(it).top }

    /**
     * The brightness of the screen at ([x], [y]), from a real screenshot. A lifted card is drawn on an opaque base with a
     * tint over it, a card at rest is a translucent fill over the window, so a point in the card's blank middle reads
     * differently once the card is lifted: that is how a lift is SEEN while the finger is down.
     */
    private fun luma(x: Float, y: Float): Int {
        val shot = automation.takeScreenshot()
        val c = shot.getPixel(x.toInt(), y.toInt())
        return (android.graphics.Color.red(c) * 299 + android.graphics.Color.green(c) * 587 + android.graphics.Color.blue(c) * 114) / 1000
    }

    /** A point in the blank middle of the card, between its title column's text and Play. */
    private fun blankPoint(card: Rect) = card.left + 235 * density to card.centerY().toFloat()

    /**
     * How far the blank middle's brightness must move for the card to count as lifted. A true lift moves it by about 100; a
     * card that is merely pressed, not lifted, gains about 11.5 from the Material ripple. 40 sits well clear of both.
     */
    private val LIFT_LUMA_MARGIN = 40

    private fun assertLifted(card: Rect, restingLuma: Int, what: String) {
        val (bx, by) = blankPoint(card)
        assertTrue("$what: the card is lifted (resting $restingLuma, now ${luma(bx, by)})", abs(luma(bx, by) - restingLuma) > LIFT_LUMA_MARGIN)
    }

    /**
     * TA1: Taps Manual One's title quickly; then holds still on its title for 900ms of real time and lets go in place;
     *   then the same on its art; asserts, with the finger still down, that the card is LIFTED (its blank middle reads
     *   differently from the resting card's, in a real screenshot), and after each release that the tap opened the playlist
     *   and neither hold opened it or moved a card.
     * TA2: Pressing and holding a playlist card's picture or name lifts the card, and putting it down in place does not open
     *   the playlist, as a plain tap does.
     * TA3: Preserves lock §5.1.1 ("long-press on the card's body (art, title, count line) ALSO lifts it") and I-AS-7 (body
     *   long-press-drag and tap each reach their own handler), and the Ergonomicus F1 (witnessed 3 of 3 on the emulator) with
     *   its positive control. The card's tap needs
     *   no guard of its own: the drag rides on a child, and in real time the stock detector consumes the up that ends a lift
     *   before the Column's clickable can see it. (A tap guard was built and then removed: with the drag on the children,
     *   no test could tell its presence, so it was dead code.) Catches the mutation that moves the body drag onto the
     *   Column, outer to the clickable, where the hold-and-release opens the playlist.
     */
    @Test
    fun a_still_hold_released_in_place_does_not_open_the_playlist_and_a_tap_does() {
        val card = bounds("Manual One")
        val (tx, ty) = titlePoint(card)
        val resting = blankPoint(card).let { (bx, by) -> luma(bx, by) }
        press(tx, ty, holdMs = 40)
        assertEquals("a tap opens", listOf("m1"), opened)

        press(tx, ty, holdMs = 900, whileDown = { assertLifted(card, resting, "title hold") })
        assertEquals("the hold on the title opened nothing more", listOf("m1"), opened)
        val (ax, ay) = artPoint(card)
        press(ax, ay, holdMs = 900, whileDown = { assertLifted(card, resting, "art hold") })
        assertEquals("the hold on the art opened nothing more", listOf("m1"), opened)
        assertEquals(listOf("Manual One", "Manual Two", "Manual Three"), order())
    }

    /**
     * TA1: Taps Manual One's handle quickly; then holds still on the handle for 1.2s of real time and lets go in place;
     *   asserts, with the finger still down, that the card is LIFTED (its blank middle reads differently from the resting
     *   card's, in a real screenshot), and after the release that the hold opened nothing more and moved no card.
     * TA2: Pressing and holding a playlist card's drag handle lifts the card, and putting it down in place does not open the
     *   playlist, as a plain tap on the handle does.
     * TA3: Preserves fork CC-2 (RULED a, pre-seal Errant, WITNESSED on the emulator: a 1.2s still hold on the handle gave no
     *   lift and its release opened the playlist) and lock section 5.1.1 (a long-press lifts and does not open): the handle also
     *   carries the hold, so the lift appears and its consumed up cannot reach the card's tap. The tap's own half is the
     *   control: it opened before the fix and must still. Catches the mutation that removes the hold from the handle: no lift,
     *   and the release opens the playlist.
     */
    @Test
    fun a_still_hold_on_the_handle_lifts_the_card_and_its_release_opens_nothing_while_a_tap_on_it_does() {
        val card = bounds("Manual One")
        val resting = blankPoint(card).let { (bx, by) -> luma(bx, by) }
        val handle = bounds("Drag to reorder", description = true)
        val hx = handle.exactCenterX()
        val hy = handle.exactCenterY()
        // A real-time tap injected as `adb shell input` makes it is sometimes lost on the emulator (seen at the unchanged
        // baseline too), so the tap is offered up to three times until one opens; a tap that opens is never repeated.
        repeat(3) { if (opened.isEmpty()) press(hx, hy, holdMs = 40) }
        assertEquals("a tap on the handle opens", listOf("m1"), opened)

        press(hx, hy, holdMs = 1200, whileDown = { assertLifted(card, resting, "handle hold") })
        assertEquals("the hold on the handle opened nothing more", listOf("m1"), opened)
        assertEquals(listOf("Manual One", "Manual Two", "Manual Three"), order())
    }

    /**
     * TA1: Presses Manual One's Play, holds 900ms and drags one and a half card-heights down; asserts, with the finger still
     *   down, that no card has moved; lets go; then holds on Play in place and lets go; asserts Play's handler fired for that
     *   card.
     * TA2: A long-press that begins on Play is Play's: it never lifts the card and carries it away.
     * TA3: Preserves lock §5.1.1 (a long-press that begins on Play, Shuffle or the glyph "does not start a drag"), the
     *   Errant's F2 (witnessed on the emulator) in real time. Catches the mutation that puts the body drag back on the whole
     *   card.
     */
    @Test
    fun a_long_press_begun_on_play_lifts_nothing_in_real_time() {
        val card = bounds("Manual One")
        val play = bounds("Play", description = true)
        val pitch = bounds("Manual Two").top - card.top
        val px = play.exactCenterX()
        val py = play.exactCenterY()
        var carried = emptyList<String>()
        press(px, py, holdMs = 900, toY = py + 1.5f * pitch, whileDown = { carried = order() })
        assertEquals("nothing was lifted from Play", listOf("Manual One", "Manual Two", "Manual Three"), carried)

        press(px, py, holdMs = 900)
        assertEquals(listOf("m1"), played.toList())
        assertTrue(opened.isEmpty())
    }

    /**
     * TA1: Holds still on Manual One's art, whose playlist holds three distinct covers, for 3.6s of real time (longer than
     *   a cover swap, 2s, plus the 800ms fade that ends with the outgoing image leaving composition), asserts with the finger
     *   still down that the card is lifted, then lets go in place; asserts the playlist was not opened.
     * TA2: A card that has been picked up stays picked up however long the finger rests, though the picture on it changes
     *   under the finger; putting it down in place does not open the playlist.
     * TA3: Preserves lock §5.1.1 (the body long-press lifts the card) and I-AS-7 (each of tap and body long-press reaches its
     *   own handler), against the Logis P1-1 (the carrier of the body drag must outlive the gesture: a carrier that left
     *   composition mid-hold dropped the lift, left the up unconsumed, and the Column's tap opened the playlist). Not vacuous:
     *   the mutant that puts the drag back on the crossfade's leaf image (the art Box loses it, the `AsyncImage` path gains
     *   it) turns this row RED, at the lift assertion or at the opened-playlist assertion (see the mutant record).
     */
    @Test
    fun a_hold_longer_than_a_cover_swap_is_still_a_lift_and_does_not_open_the_playlist() {
        val card = bounds("Manual One")
        val resting = blankPoint(card).let { (bx, by) -> luma(bx, by) }
        val (ax, ay) = artPoint(card)
        press(ax, ay, holdMs = 3600, whileDown = { assertLifted(card, resting, "after 3.6s on the art") })
        assertTrue("the long hold opened nothing", opened.isEmpty())
        assertEquals(listOf("Manual One", "Manual Two", "Manual Three"), order())
    }

    /**
     * TA1: With a store that keeps what it is given, long-presses Manual One's art, then drags it 1.2 card-heights down over
     *   about 3.5s of real time (across at least one cover swap and its fade); asserts with the finger still down that the
     *   card is carried below Manual Two, lets go, and asserts the cards stand in that order, saved.
     * TA2: Carrying a card slowly, while the picture on it changes, does not let it fall; it lands where it was let go.
     * TA3: Preserves lock §5.1.1 (the body long-press) and Logis P1-1, in real time: the drag survives the art's crossfade.
     *   Catches the mutation that puts the drag on the leaf image: the card would drop at the first fade's end.
     */
    @Test
    fun a_slow_drag_across_a_cover_swap_keeps_carrying_the_card_and_lands_where_released() {
        persist = true
        val card = bounds("Manual One")
        val (x, y) = artPoint(card)
        val pitch = bounds("Manual Two").top - card.top
        val down = SystemClock.uptimeMillis()
        inject(MotionEvent.ACTION_DOWN, down, x, y)
        Thread.sleep(700)
        for (i in 1..40) {
            inject(MotionEvent.ACTION_MOVE, down, x, y + 1.2f * pitch * i / 40f)
            Thread.sleep(70)
        }
        Thread.sleep(300)
        val carried = order()
        inject(MotionEvent.ACTION_UP, down, x, y + 1.2f * pitch)
        Thread.sleep(1000)
        assertEquals("carried below Manual Two", listOf("Manual Two", "Manual One", "Manual Three"), carried)
        assertEquals("landed where released", listOf("Manual Two", "Manual One", "Manual Three"), order())
        assertEquals(listOf("m2", "m1", "m3"), stored)
        assertTrue(opened.isEmpty())
    }

    /**
     * TA1: Presses Manual One's title and then its art, each time holds 700ms and drags 1.2 card-heights down without
     *   letting go; asserts, while the finger is down, that the card has been carried below Manual Two.
     * TA2: Pressing and holding a playlist card's name or picture lifts it and carries it, as the handle does.
     * TA3: Preserves lock §5.1.1 (the body long-press, F7a), in real time: the regression row for scoping the body drag to
     *   the art, the title and the count line.
     */
    @Test
    fun a_body_long_press_drag_from_the_title_and_from_the_art_carries_the_card_in_real_time() {
        for (pointOf in listOf(::titlePoint, ::artPoint)) {
            val card = bounds("Manual One")
            val (x, y) = pointOf(card)
            val pitch = bounds("Manual Two").top - card.top
            val down = SystemClock.uptimeMillis()
            inject(MotionEvent.ACTION_DOWN, down, x, y)
            Thread.sleep(700)
            for (i in 1..20) {
                inject(MotionEvent.ACTION_MOVE, down, x, y + 1.2f * pitch * i / 20f)
                Thread.sleep(16)
            }
            Thread.sleep(300)
            val carried = order()
            inject(MotionEvent.ACTION_UP, down, x, y + 1.2f * pitch)
            Thread.sleep(800)
            assertEquals("carried below Manual Two", listOf("Manual Two", "Manual One", "Manual Three"), carried)
        }
        assertTrue(opened.isEmpty())
    }

    /** The title's visible slot as pixels from a real screenshot: from the text's left edge, at most 150dp wide, its row tall. */
    private fun titleShot(text: String): IntArray {
        val r = bounds(text, merged = false)
        val shot = automation.takeScreenshot()
        val w = minOf(r.width(), (150 * density).toInt(), shot.width - r.left)
        val h = r.height()
        return IntArray(w * h).also { shot.getPixels(it, 0, w, r.left, r.top, w, h) }
    }

    private fun lumaOf(c: Int) = (android.graphics.Color.red(c) * 299 + android.graphics.Color.green(c) * 587 + android.graphics.Color.blue(c) * 114) / 1000

    /**
     * Whether [text]'s title is SCROLLING now: two real screenshots [gapMs] apart, and the share of the title slot's pixels
     * that changed between them. A marquee that is running moves 30dp a second, so a third of a second shifts the text by
     * about 10dp and a good part of the slot's ink changes; a marquee that has just restarted waits 1.2s still at the start, and
     * the two shots are identical. (The marquee's offset is drawn, never laid out, so no semantics node can say where it is.)
     */
    private fun scrolling(text: String, gapMs: Long = 300): Pair<Boolean, Double> {
        val a = titleShot(text)
        Thread.sleep(gapMs)
        val b = titleShot(text)
        val changed = a.indices.count { abs(lumaOf(a[it]) - lumaOf(b[it])) > 40 }.toDouble() / a.size
        return (changed > 0.02) to changed
    }

    /** A fresh four-card manual group whose last card has a title wide enough to marquee, and the marquee well under way. */
    private fun showLongTitleGroup() {
        stored = listOf("m1", "m2", "m3", "m4")
        Thread.sleep(3500)
        val (moving, changed) = scrolling(longName)
        assertTrue("setup: the long title is marqueeing (changed share $changed)", moving)
    }

    /**
     * TA1: Shows four manual cards without list scrolling, the last with a title wider than its slot, waits 3.5s until its marquee is under way (two
     *   screenshots 300ms apart differ), drags the FIRST card's handle one and a fifth cards down over the second so the two
     *   swap and the store keeps the order; asserts the two swapped, then, within about a second of letting go, that the long
     *   card's title is STILL scrolling (two screenshots 300ms apart differ), where a marquee that restarted is still at its
     *   start for 1.2s.
     * TA2: Moving two other cards in a group does not send a long title in that group back to the start of its run.
     * TA3: Preserves lock section 5.4 as amended at fork G3-F2 and by Settled Shelf §3: a reorder WITHOUT list scrolling
     *   preserves marquee phase; list motion intentionally suspends/restarts it. Also preserves Scrutator-Primus P2-B. The title's
     *   offset is drawn, not laid out, so it is read as motion in real screenshots. Catches the mutation that takes the card's
     *   content out of its swipe box while the group's window is open: the marquee node detaches and restarts, and the title
     *   stands still for 1.2s. Real time, a real activity, real window-manager input.
     */
    @Test
    fun a_reorder_of_two_other_cards_does_not_send_a_marqueeing_title_back_to_its_start() {
        persist = true
        showLongTitleGroup()
        val handle = bounds("Drag to reorder", description = true)
        val pitch = bounds("Manual Two").top - bounds("Manual One").top
        val x = handle.exactCenterX()
        val y = handle.exactCenterY()
        val down = SystemClock.uptimeMillis()
        inject(MotionEvent.ACTION_DOWN, down, x, y)
        Thread.sleep(60)
        for (i in 1..20) {
            inject(MotionEvent.ACTION_MOVE, down, x, y + 1.2f * pitch * i / 20f)
            Thread.sleep(16)
        }
        Thread.sleep(150)
        inject(MotionEvent.ACTION_UP, down, x, y + 1.2f * pitch)
        Thread.sleep(100)
        val (moving, changed) = scrolling(longName)
        assertEquals("the two cards swapped", listOf("Manual Two", "Manual One", "Manual Three"), order())
        assertEquals(listOf("m2", "m1", "m3", "m4"), stored)
        assertTrue("the long title went on scrolling across the reorder (changed share $changed)", moving)
    }

    /**
     * TA1: Shows four manual cards, the last with a long, marqueeing title; enters the export selection mode, waits a quarter
     *   of a second and asserts the title is still scrolling (two screenshots 300ms apart differ); leaves the mode and asserts
     *   the same.
     * TA2: Starting to choose playlists to export, and finishing, does not send a long title back to the start of its run.
     * TA3: Preserves lock section 5.4 as amended at fork G3-F2 and the Scrutator-Primus P2-B ("the export mode does the same to
     *   both groups"). Catches the mutation that takes the card's content out of its swipe box in the mode: the marquee detaches
     *   on entry and again on exit, and the title stands still for 1.2s each time. Real time.
     */
    @Test
    fun entering_and_leaving_the_export_mode_does_not_send_a_marqueeing_title_back_to_its_start() {
        showLongTitleGroup()
        exportSelection = emptyList()
        Thread.sleep(250)
        val (movingIn, changedIn) = scrolling(longName)
        assertTrue("the long title went on scrolling into the mode (changed share $changedIn)", movingIn)
        exportSelection = null
        Thread.sleep(250)
        val (movingOut, changedOut) = scrolling(longName)
        assertTrue("the long title went on scrolling out of the mode (changed share $changedOut)", movingOut)
    }
}
