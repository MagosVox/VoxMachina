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

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.captureToImage
import android.util.Log
import android.view.ViewConfiguration
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.voxmachinaaudio.player.ui.theme.MatteBlack
import com.voxmachinaaudio.player.ui.theme.VoxMachinaSecundusTheme
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions
import com.voxmachinaaudio.player.ui.util.VoxDimensions
import com.voxmachinaaudio.player.ui.verse.HarnessCell
import com.voxmachinaaudio.player.ui.verse.LocalVerseHarnessOptions
import com.voxmachinaaudio.player.ui.verse.TAG_BAND
import com.voxmachinaaudio.player.ui.verse.TAG_SWAP
import com.voxmachinaaudio.player.ui.verse.TAG_TOGGLE
import com.voxmachinaaudio.player.ui.verse.VerseCarrierState
import com.voxmachinaaudio.player.ui.verse.VerseFixtures
import com.voxmachinaaudio.player.ui.verse.VerseHarnessState
import com.voxmachinaaudio.player.ui.verse.VerseTuning
import com.voxmachinaaudio.player.ui.viewmodel.PlaybackViewModel
import com.voxmachinaaudio.player.ui.viewmodel.PlayerLevel
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.abs
import kotlin.math.ceil
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The verse band inside the REAL `NowPlayingScreen` on `VoxTablet` (Rite of the Inscribed Verse,
 * G1-S): what composes when, where the controls sit, that the band scrolls and swallows nothing
 * it should not, and that a tap on Play during the 300 ms restore still reaches Play. The
 * standalone collapsed state WITHOUT a verse is `NowPlayingCollapsedZoneBaselineTest`; this file
 * is its counterpart WITH one. Like that file, each cell is an explicit-size box under the real
 * `VoxDimensions.from` of its window; the fixture feed is the harness's own `VerseHarnessState`
 * (a snapshot-state `VerseFeed`), driven without the `VerseDebugConfig` gate.
 *
 * Disclosure: one emulator at density 1.0; no session, so Play is idle and `togglePlayPause()`
 * has no engine; "reaches Play" is witnessed as the DOWN arriving unconsumed at the Final pass
 * and the UP arriving consumed there (the clickable took the tap), not as a playback change.
 * The sub-legible predicate cannot be reached on any real cell (the play button never scales
 * below 0.60, so a zone is never under 3 rows): it is witnessed by `VerseModelTest`, not here.
 */
@RunWith(AndroidJUnit4::class)
class NowPlayingVerseHostComposeTest {

    @get:Rule
    val composeRule = createComposeRule()

    // C7: the cells and the feed are the harness's own (`HarnessCell`, `VerseHarnessState`): one cell
    // table and one fixture clock in the tree, not a second copy in the test.
    private val compactShort = HarnessCell.COMPACT_SHORT
    private val regular = HarnessCell.REGULAR
    private val tablet1280 = HarnessCell.TABLET_1280

    private data class Pointer(val position: Offset, val consumed: Boolean, val down: Boolean)

    private val pointers = CopyOnWriteArrayList<Pointer>()

    @Volatile
    private var hostBounds: Rect = Rect.Zero

    private lateinit var vm: PlaybackViewModel
    private lateinit var feed: VerseHarnessState

    /** The cell the screen is currently framed in; a test may change it under a live band ([resizeTo]). */
    private val cellState = mutableStateOf(HarnessCell.REGULAR)

    private fun launch(cell: HarnessCell, embedded: Boolean = false, collapsed: Boolean = true, withFeed: Boolean = true, surround: Boolean = false) {
        vm = composeRule.runOnUiThread { PlaybackViewModel() }
        vm.setPlayerLevel(if (collapsed) PlayerLevel.COLLAPSED else PlayerLevel.NORMAL)
        feed = VerseHarnessState()
        feed.reduceMotion = true // instant recentre: no animation timing in assertions
        pointers.clear()
        cellState.value = cell
        composeRule.setContent {
            VoxMachinaSecundusTheme {
                val framed = cellState.value
                CompositionLocalProvider(
                    LocalVoxDimensions provides VoxDimensions.from(framed.widthDp, framed.windowHeightDp, framed.orientation),
                    LocalVerseHarnessOptions provides feed,
                ) {
                    val frame = if (surround) {
                        Modifier.fillMaxSize().background(Color.White).padding(start = SURROUND_LEFT_DP.dp, top = SURROUND_TOP_DP.dp)
                    } else {
                        Modifier
                    }
                    Box(frame) {
                    Box(
                        Modifier
                            .size(framed.widthDp.dp, framed.canvasHeightDp.dp)
                            .onGloballyPositioned { hostBounds = it.boundsInRoot() }
                            .pointerInput(Unit) {
                                awaitPointerEventScope {
                                    while (true) {
                                        val event = awaitPointerEvent(PointerEventPass.Final)
                                        event.changes.forEach { c ->
                                            if (c.pressed && !c.previousPressed) pointers.add(Pointer(c.position, c.isConsumed, down = true))
                                            if (!c.pressed && c.previousPressed) pointers.add(Pointer(c.position, c.isConsumed, down = false))
                                        }
                                    }
                                }
                            },
                    ) {
                        NowPlayingScreen(viewModel = vm, embedded = embedded, verse = if (withFeed) feed else null)
                    }
                    }
                }
            }
        }
        composeRule.waitForIdle()
    }

    /** Re-frames the live screen in [cell] (a window or fold change): the screen, the host and the band stay composed. */
    private fun resizeTo(cell: HarnessCell) {
        composeRule.runOnIdle { cellState.value = cell }
        composeRule.waitForIdle()
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.waitForIdle()
    }

    private fun count(tag: String) = composeRule.onAllNodesWithTag(tag).fetchSemanticsNodes().size

    private fun bounds(tag: String): Rect = composeRule.onNodeWithTag(tag).fetchSemanticsNode().boundsInRoot

    /** The touch target (the 48dp minimum-interactive expansion included); `boundsInRoot` is the visible 40dp container. */
    private fun touchBounds(tag: String): Rect = composeRule.onNodeWithTag(tag).fetchSemanticsNode().touchBoundsInRoot

    private fun set(block: VerseHarnessState.() -> Unit) {
        composeRule.runOnIdle { feed.block() }
        composeRule.waitForIdle()
    }

    private fun tap(at: Offset) {
        composeRule.onRoot().performTouchInput { down(at); up() }
        composeRule.waitForIdle()
    }

    /** The collapsed transport zone: the `disabled()` semantics ancestor of Play (the swallow Box), found as the baseline finds it. */
    private fun collapsedZoneBounds(): Rect {
        var n: SemanticsNode? = playNode()
        while (n != null) {
            if (n.config.getOrNull(SemanticsProperties.Disabled) != null) return n.boundsInRoot
            n = n.parent
        }
        error("no disabled() transport zone: the screen is not collapsed")
    }

    private fun playNode(): SemanticsNode =
        (composeRule.onAllNodesWithContentDescription("Play", useUnmergedTree = true).fetchSemanticsNodes() +
            composeRule.onAllNodesWithContentDescription("Pause", useUnmergedTree = true).fetchSemanticsNodes()).first()

    // ── What composes when ──────────────────────────────────────────────────────────────────

    /**
     * TA1 (what tested): in the real standalone screen at Regular 390x844, drives the harness feed
     *   through the section 4.5 composition table's decisive rows and counts the nodes tagged as the
     *   verse control, band and swap: restored (flag clear) with Present+shown; collapsed with
     *   Absent; collapsed Present hidden; collapsed Present shown with two sources then one;
     *   collapsed Undetermined hidden then shown; then the same Present+shown feed in the EMBEDDED
     *   pane with the shared flag set.
     * TA2 (user-observable): a lyricless track in bare ambient shows no lyric control at all; the
     *   control appears only in ambient, for a track with words; a shown verse shows its lines, and
     *   the swap only when two sources exist; a restored screen and the Library pane never show
     *   any of it, and the hide/show label always names the next action.
     * TA3 (semantics): INV-IV-4b / section 4.5 composition table (the immediate collapse boolean
     *   gates composition), INV-IV-4a (absence is invisible), INV-RT-7 and Q7 (never in the embedded
     *   pane), section 4.5.1 (no swap on one source). Does NOT attest the pixels.
     */
    @Test
    fun compositionTable_inTheRealScreen() {
        launch(regular, collapsed = false)
        set { carrier = VerseCarrierState.Present; if (!isVerseShown) onToggleVerse() }
        assertEquals("restored screen composes no verse chrome", listOf(0, 0, 0), listOf(TAG_TOGGLE, TAG_BAND, TAG_SWAP).map(::count))

        composeRule.runOnIdle { vm.setPlayerLevel(PlayerLevel.COLLAPSED) }
        composeRule.waitForIdle()
        assertEquals("collapsed + Present + shown + two sources: toggle, band, swap", listOf(1, 1, 1), listOf(TAG_TOGGLE, TAG_BAND, TAG_SWAP).map(::count))
        composeRule.onNodeWithContentDescription("Hide lyrics").assertExists()

        set { twoSources = false }
        assertEquals("one source: no swap (Q5)", listOf(1, 1, 0), listOf(TAG_TOGGLE, TAG_BAND, TAG_SWAP).map(::count))

        set { onToggleVerse() }
        assertEquals("Present, hidden: the control alone", listOf(1, 0, 0), listOf(TAG_TOGGLE, TAG_BAND, TAG_SWAP).map(::count))
        composeRule.onNodeWithContentDescription("Show lyrics").assertExists()

        set { carrier = VerseCarrierState.Absent }
        assertEquals("Absent: nothing", listOf(0, 0, 0), listOf(TAG_TOGGLE, TAG_BAND, TAG_SWAP).map(::count))

        set { carrier = VerseCarrierState.Undetermined }
        assertEquals("Undetermined, hidden: no control flash during a read", listOf(0, 0, 0), listOf(TAG_TOGGLE, TAG_BAND, TAG_SWAP).map(::count))

        set { onToggleVerse() }
        assertEquals("Undetermined, shown: chrome holds, no lines, no swap", listOf(1, 0, 0), listOf(TAG_TOGGLE, TAG_BAND, TAG_SWAP).map(::count))
    }

    /** TA1/TA2/TA3: as [compositionTable_inTheRealScreen], the embedded pane: Present + shown + the shared collapse flag SET composes nothing (INV-RT-7, Q7). */
    @Test
    fun embeddedPane_neverComposesTheVerse() {
        launch(regular, embedded = true, collapsed = true)
        set { carrier = VerseCarrierState.Present; if (!isVerseShown) onToggleVerse() }
        assertEquals(listOf(0, 0, 0), listOf(TAG_TOGGLE, TAG_BAND, TAG_SWAP).map(::count))
    }

    /** TA1/TA2/TA3: as [compositionTable_inTheRealScreen], with `verse = null` (every production call site in G1-S): nothing, ever. */
    @Test
    fun noFeed_composesNothing() {
        launch(regular, withFeed = false)
        assertEquals(listOf(0, 0, 0), listOf(TAG_TOGGLE, TAG_BAND, TAG_SWAP).map(::count))
    }

    // ── Geometry: gutters, footprint, stationarity ──────────────────────────────────────────

    /**
     * TA1 (what tested): at Compact-Short 320x600 and tablet 1280x800 with the verse shown, reads
     *   the tagged bounds: the band's inset from the host edges equals 40dp each side (and its width
     *   is 640 on the tablet, the reading-column cap); the verse control's footprint is at least
     *   48x48; its bounds are IDENTICAL with the verse hidden and shown, and identical with one
     *   and two sources (the band's bounds too); its centre is off the Play axis; and the band's
     *   height equals the collapsed (swallowed) transport zone's height (the host covers exactly the vacated zone).
     * TA2 (user-observable): the control does not move when the verse opens or closes, a one-source
     *   and a two-source track set their lines in the same place, nothing sits where the pause
     *   reflex lands, and on the tablet the lines stay a readable measure.
     * TA3 (semantics): section 4.5 gutters ("constant gutter", F6), the `registry.B2` 48dp floor (default
     *   `IconButton`, no `.size()`), `registry.S1` sentinel 40dp, `readingColumnMaxWidth` 640dp cap.
     */
    @Test
    fun compactShort_gutters_footprint_andStationarity() = guttersAndFootprint(compactShort)

    /** TA1/TA2/TA3: as [compactShort_gutters_footprint_andStationarity], tablet 1280x800 (the 640dp reading-column cap binds). */
    @Test
    fun tablet1280_gutters_footprint_andStationarity() = guttersAndFootprint(tablet1280)

    private fun guttersAndFootprint(cell: HarnessCell) {
        run {
            launch(cell)
            set { carrier = VerseCarrierState.Present; if (!isVerseShown) onToggleVerse(); twoSources = true }
            val zone = collapsedZoneBounds()
            val toggleShown = touchBounds(TAG_TOGGLE)
            val bandTwo = bounds(TAG_BAND)
            val play = playNode().boundsInRoot
            set { twoSources = false }
            val bandOne = bounds(TAG_BAND)
            assertEquals("${cell.label}: one- and two-source bands are the same rectangle", bandTwo, bandOne)
            assertEquals("${cell.label}: the band is exactly the swallowed zone's height", zone.height, bandTwo.height, 1f)
            set { onToggleVerse() }
            val toggleHidden = touchBounds(TAG_TOGGLE)
            assertEquals("${cell.label}: the control does not move between hidden and shown", toggleShown, toggleHidden)
            assertTrue("${cell.label}: 48dp touch footprint (w=${toggleShown.width}, h=${toggleShown.height})", toggleShown.width >= 47.5f && toggleShown.height >= 47.5f)
            assertTrue("${cell.label}: off the Play axis", abs(toggleShown.center.x - play.center.x) > 60f)
            set { onToggleVerse() } // shown again for the band edges
            val band = bounds(TAG_BAND)
            val zoneLeft = hostBounds.left + (VoxDimensions.from(cell.widthDp, cell.windowHeightDp, cell.orientation).horizontalPadding.value)
            val zoneRight = hostBounds.right - (VoxDimensions.from(cell.widthDp, cell.windowHeightDp, cell.orientation).horizontalPadding.value)
            val expectedWidth = minOf(zoneRight - zoneLeft - 80f, 640f)
            assertEquals("${cell.label}: text measure after the 40dp gutters, capped at 640", expectedWidth, band.width, 1.5f)
            assertEquals("${cell.label}: band centred between the gutters", (zoneLeft + zoneRight) / 2f, band.center.x, 1.5f)
        }
    }

    // ── Tracking: the active line is held at the centre; a tall line top-aligns ─────────────

    /**
     * TA1 (what tested): the Regular cell, the synced adversarial fixture, reduce-motion forced
     *   (every glide a `scrollToItem`): sets the fixture clock to each of two stamps and asserts the
     *   active line's text node is centred on the band (within 3px), then to the tall line's
     *   stamp and asserts its top is at the band's top and it is taller than the band.
     * TA2 (user-observable): the line being sung sits in the middle of the strip; the first and last
     *   lines can reach it; a line too tall for the strip starts at the top of the strip and can be
     *   read to its end rather than being centred and clipped at both ends.
     * TA3 (semantics): campaign section 4.9 (half-viewport `contentPadding`, centring on the active group's measured
     *   span with a one-frame correction) and Q10 (b) (an over-tall active line or group top-aligns at its first line). Does NOT attest the
     *   glide's easing or timing (the harness is the Regent's eye) nor the machine's timers (JVM).
     */
    @Test
    fun activeLine_isCentred_andATallLineTopAligns() {
        launch(regular)
        set { carrier = VerseCarrierState.Present; if (!isVerseShown) onToggleVerse(); scrub(12_000L) } // CJK
        val band = bounds(TAG_BAND)
        val cjk = composeRule.onNodeWithText(VerseFixtures.LINE_CJK).fetchSemanticsNode().boundsInRoot
        assertEquals("CJK line centred", band.center.y, cjk.center.y, 3f)
        set { scrub(16_000L) } // RTL
        val rtl = composeRule.onNodeWithText(VerseFixtures.LINE_RTL).fetchSemanticsNode().boundsInRoot
        assertEquals("RTL line centred", band.center.y, rtl.center.y, 3f)
        set { scrub(28_000L) } // the tall line
        // boundsInRoot is clipped to the band; the unclipped layout size and position are the witness.
        val tall = composeRule.onNodeWithText(VerseFixtures.LINE_TALL).fetchSemanticsNode()
        assertTrue("the tall line is taller than the strip (${tall.size.height} vs ${band.height})", tall.size.height > band.height)
        assertEquals("the tall line top-aligns", band.top, tall.positionInRoot.y, 3f)
    }

    /**
     * TA1 (what tested): the Regular cell, the tall-group fixture (three lines, one stamp, taller than the strip),
     *   the clock on the group's stamp: reads the unclipped top of the group's first line and of its
     *   second line, and the band's bounds.
     * TA2 (user-observable): when the line being sung is several lines at once and too tall for the
     *   strip, the strip starts at the first of them and the second begins to show beneath it, rather
     *   than being centred on the first line and cropping what precedes it.
     * TA3 (semantics): campaign Q10 (b), the Regent's ruling in section 9.3: "the group top-aligns"
     *   (the older section 2 sentence "centred on its first line" is trued in the campaign); measured
     *   span of the whole group, not of its first item. Does NOT attest the glide.
     */
    @Test
    fun tallGroup_topAlignsAtItsFirstLine() {
        launch(regular)
        set { carrier = VerseCarrierState.Present; selectFixture(1); if (!isVerseShown) onToggleVerse(); scrub(7_000L) }
        val band = bounds(TAG_BAND)
        fun tops(text: String) = composeRule.onAllNodesWithText(text).fetchSemanticsNodes().map { it.positionInRoot.y }
        val firstLineTop = tops(VerseFixtures.LINE_70).min() // index 1 of the fixture; index 3 is below it
        val secondLineTop = tops(VerseFixtures.LINE_40).filter { it > firstLineTop }.min()
        assertEquals("the group's first line is at the band's top", band.top, firstLineTop, 3f)
        assertTrue("the second line's top is visible beneath it (top=$secondLineTop, band bottom=${band.bottom})", secondLineTop < band.bottom)
        val lastLine = composeRule.onAllNodesWithText(VerseFixtures.LINE_70).fetchSemanticsNodes().maxBy { it.positionInRoot.y }
        val groupBottom = lastLine.positionInRoot.y + lastLine.size.height
        assertTrue("the group is taller than the strip (bottom=$groupBottom, band bottom=${band.bottom})", groupBottom > band.bottom)
    }

    /** The unclipped top of the first (topmost) laid-out node reading [text], and the unclipped bottom of the last one. */
    private fun extent(text: String): Pair<Float, Float> {
        val nodes = composeRule.onAllNodesWithText(text).fetchSemanticsNodes()
        return nodes.minOf { it.positionInRoot.y } to nodes.maxOf { it.positionInRoot.y + it.size.height }
    }

    /**
     * TA1 (what tested): the Compact-Short 320x600 cell (a 3-row, 69.6dp band), the synced adversarial
     *   fixture, the clock at 21 s (the original + translation pair, one stamp, wrapping to more
     *   visual lines than the band holds): reads the unclipped top of the pair's first line and the
     *   unclipped bottom of its second, and the band's bounds.
     * TA2 (user-observable): on the smallest screen, when the line being sung is a two-line pair too
     *   tall for the strip, the strip starts at the first word of the pair, with nothing of it cut off
     *   above, rather than centring the pair and losing its first line's top.
     * TA3 (semantics): campaign Q10 (b) (an active group at least as tall as the strip top-aligns at
     *   its first line) on the Compact-Short cell, where the top-align is the ordinary case and not
     *   the rarity it is on Regular, with `feedback_any_content_cutoff_is_no_go`. Asserts the premise
     *   (the pair is at least as tall as the band) so the row cannot pass vacuously by centring.
     *   Does NOT attest the glide.
     */
    @Test
    fun activeGroup_topAligns_onCompactShort() {
        launch(compactShort)
        set { carrier = VerseCarrierState.Present; if (!isVerseShown) onToggleVerse(); scrub(21_000L) }
        val band = bounds(TAG_BAND)
        val (firstTop, _) = extent(VerseFixtures.LINE_ORIGINAL)
        val (_, groupBottom) = extent(VerseFixtures.LINE_TRANSLATION)
        assertTrue(
            "premise: the pair is at least as tall as the strip (group ${groupBottom - firstTop}px, band ${band.height}px)",
            groupBottom - firstTop >= band.height - 1f,
        )
        assertTrue("the pair's first line is not cut at the top (top=$firstTop, band top=${band.top})", firstTop >= band.top - 1f)
        assertEquals("the pair top-aligns at its first line, it is not centred", band.top, firstTop, 3f)
    }

    /**
     * TA1 (what tested): launches on the Compact 320x720 cell (a 108dp band), the synced adversarial
     *   fixture parked at 21 s with the verse shown; then re-frames the SAME live screen in the
     *   Compact-Short 320x600 cell (69.6dp) without recreating anything, and, after one frame, reads
     *   the unclipped top of the pair's first line against the band's top.
     * TA2 (user-observable): when the window shrinks under a verse already on screen (a fold, a
     *   split-screen resize, a change of screen class), the line being sung is put back where it
     *   belongs at once; its first line is not left half cut off above the strip.
     * TA3 (semantics): the leaf's resize effect (`VerseBand`: a viewport or width change re-settles
     *   a band the machine owns, in TRACKING) against `feedback_any_content_cutoff_is_no_go` and
     *   Q10 (b). The row FAILS without that effect (witnessed by mutation at the G1-T fixup: the
     *   stale offset of the taller cell leaves the first line cut). The cell is changed in place
     *   through the test's own state (`resizeTo`), the closest this harness comes to the Activity
     *   surviving a resize; it does not attest the real window-insets path.
     */
    @Test
    fun viewportShrink_resettlesTheGroup() {
        launch(HarnessCell.COMPACT)
        set { carrier = VerseCarrierState.Present; if (!isVerseShown) onToggleVerse(); scrub(21_000L) }
        val tallBand = bounds(TAG_BAND)
        val (tallTop, _) = extent(VerseFixtures.LINE_ORIGINAL)
        assertTrue("precondition: the pair is wholly in the taller band (top=$tallTop, band top=${tallBand.top})", tallTop >= tallBand.top - 1f)
        resizeTo(compactShort)
        val band = bounds(TAG_BAND)
        assertTrue("precondition: the band shrank (${tallBand.height} to ${band.height})", band.height < tallBand.height - 10f)
        val (firstTop, _) = extent(VerseFixtures.LINE_ORIGINAL)
        assertTrue("after the shrink the pair's first line is not cut at the top (top=$firstTop, band top=${band.top})", firstTop >= band.top - 1f)
    }

    /**
     * TA1 (what tested): launches on the Compact 320x720 cell (a 108dp band), the UNSYNCED long
     *   fixture, verse shown, no touch; re-frames the SAME live screen in the Compact-Short 320x600
     *   cell (69.6dp), and after one frame reads the unclipped top of the text's first line
     *   against the band's top.
     * TA2 (user-observable): when the window shrinks under an unsynced text nobody has scrolled,
     *   the text is put back at its first line at once; its opening lines are not left lost above
     *   the strip.
     * TA3 (semantics): the leaf's resize effect (`VerseBand`): an UNSYNCED text the listener has not
     *   dragged is the band's own to re-settle (INV-IV-6 forbids pacing, not this), with
     *   `feedback_any_content_cutoff_is_no_go`. The row FAILS on the pre-fixup rule, which judged
     *   "at rest" by `firstVisibleItemIndex == 0` and a prior-viewport offset, a premise the lazy
     *   measure breaks (items wholly inside the leading padding are not reported): witnessed by
     *   running it before the cure. Changed in place through `resizeTo`; the real insets path is not attested.
     */
    @Test
    fun unsyncedAtRest_viewportShrink_resettles() {
        launch(HarnessCell.COMPACT)
        set { carrier = VerseCarrierState.Present; selectFixture(2); if (!isVerseShown) onToggleVerse() } // unsynced-long
        val firstLine = "Verse 1: ${VerseFixtures.LINE_40}"
        val tallBand = bounds(TAG_BAND)
        val (tallTop, _) = extent(firstLine)
        assertTrue("precondition: the first line is whole at the taller band's top (top=$tallTop, band top=${tallBand.top})", tallTop >= tallBand.top - 1f)
        resizeTo(compactShort)
        val band = bounds(TAG_BAND)
        assertTrue("precondition: the band shrank (${tallBand.height} to ${band.height})", band.height < tallBand.height - 10f)
        val (firstTop, _) = extent(firstLine)
        assertTrue("after the shrink the first line is not lost above the band (top=$firstTop, band top=${band.top})", firstTop >= band.top - 1f)
    }

    /** The text-bearing nodes inside the band, topmost first. */
    private fun bandLines() = composeRule
        .onAllNodes(hasAnyAncestor(hasTestTag(TAG_BAND)) and hasText("", substring = true))
        .fetchSemanticsNodes()
        .sortedBy { it.positionInRoot.y }

    private fun SemanticsNode.lineText(): String =
        config.getOrNull(SemanticsProperties.Text)!!.joinToString("") { it.text }

    /**
     * TA1 (what tested): the UNSYNCED long fixture on the Compact cell, verse shown; a real drag of
     *   about two lines up inside the band; notes the topmost whole line and that the first line has
     *   left its rest; re-frames in Compact-Short and, after one frame, asserts the noted line is
     *   still in the band and the first line has NOT returned to the band's top.
     * TA2 (user-observable): a listener who has scrolled an unsynced text down to where they are
     *   reading keeps their place when the window changes size; the strip does not snap back to the top.
     * TA3 (semantics): the leaf's resize effect: "a text the listener has scrolled is left where their
     *   hand put it" (section 4.7, the UNSYNCED claim: moved only by the listener's hand). The row
     *   FAILS if the effect re-settles unconditionally (witnessed by mutation at the G1-T fixup).
     */
    @Test
    fun unsyncedScrolled_viewportShrink_keepsTheListenersPlace() {
        launch(HarnessCell.COMPACT)
        set { carrier = VerseCarrierState.Present; selectFixture(2); if (!isVerseShown) onToggleVerse() } // unsynced-long
        val firstLine = "Verse 1: ${VerseFixtures.LINE_40}"
        val tallBand = bounds(TAG_BAND)
        val twoLinesPx = 2f * 22f
        composeRule.onNodeWithTag(TAG_BAND).performTouchInput {
            swipe(Offset(centerX, height - 12f), Offset(centerX, height - 12f - twoLinesPx), durationMillis = 400)
        }
        composeRule.waitForIdle()
        val movedLine0 = composeRule.onAllNodesWithText(firstLine).fetchSemanticsNodes().firstOrNull()
        assertTrue(
            "precondition: the drag took the first line off its rest (top=${movedLine0?.positionInRoot?.y}, band top=${tallBand.top})",
            movedLine0 == null || movedLine0.positionInRoot.y < tallBand.top - 10f,
        )
        val readingText = bandLines().first { it.positionInRoot.y >= tallBand.top }.lineText()
        resizeTo(compactShort)
        val band = bounds(TAG_BAND)
        val keptVisible = bandLines().any {
            it.lineText() == readingText && it.positionInRoot.y < band.bottom && it.positionInRoot.y + it.size.height > band.top
        }
        assertTrue("the line the listener was reading is still in the band (\"$readingText\")", keptVisible)
        val line0 = composeRule.onAllNodesWithText(firstLine).fetchSemanticsNodes().firstOrNull()
        assertTrue(
            "the list did not jump back to the first line (line 0 top=${line0?.positionInRoot?.y}, band top=${band.top})",
            line0 == null || line0.positionInRoot.y < band.top - 1f,
        )
    }

    /**
     * TA1 (what tested): launches on the Compact cell with the UNSYNCED short fixture (three logical
     *   lines, five visual lines on Compact), verse shown, no touch; re-frames in Compact-Short and
     *   reads the first line's unclipped top against the band's top.
     * TA2 (user-observable): a few-line unsynced text, on a window that shrinks, still opens at
     *   its first line; none of its few lines is left above the strip.
     * TA3 (semantics): the leaf's resize effect for an UNSYNCED text at rest, witnessed on a second
     *   fixture whose length and wrapping differ from the long one: the cure keys on
     *   `listenerScrolled`, never on the text's length or the list's index. Before the cure the kept
     *   scroll loses 19px of line 0 and the row fails; with `feedback_any_content_cutoff_is_no_go`.
     */
    @Test
    fun unsyncedShort_viewportShrink_resettles() {
        launch(HarnessCell.COMPACT)
        set { carrier = VerseCarrierState.Present; selectFixture(3); if (!isVerseShown) onToggleVerse() } // unsynced-short
        val tallBand = bounds(TAG_BAND)
        val (tallTop, _) = extent(VerseFixtures.LINE_15)
        assertTrue("precondition: the first line is whole at the taller band's top (top=$tallTop, band top=${tallBand.top})", tallTop >= tallBand.top - 1f)
        resizeTo(compactShort)
        val band = bounds(TAG_BAND)
        assertTrue("precondition: the band shrank (${tallBand.height} to ${band.height})", band.height < tallBand.height - 10f)
        val (firstTop, _) = extent(VerseFixtures.LINE_15)
        assertTrue("after the shrink the first line is not lost above the band (top=$firstTop, band top=${band.top})", firstTop >= band.top - 1f)
    }

    /**
     * TA1 (what tested): P2-2. The Compact cell with the two-line UNSYNCED fixture (a text that stands whole inside
     *   the band at rest), verse shown: the first line's unclipped top is read, the same upward swipe as the
     *   listener's-place row is performed on the band, and the first line is asserted NOT to have moved (the drag
     *   could displace nothing); re-framed in Compact-Short, the first line's top is asserted at or below the
     *   band's top with zero tolerance.
     * TA2 (user-observable): brushing a two-line lyric that cannot scroll, then turning or folding the phone,
     *   never leaves its first line cut off at the top of the strip.
     * TA3 (semantics): P2-2 (the zero-displacement swipe owed from G1-T; `feedback_any_content_cutoff_is_no_go`):
     *   a drag on a text that fits the window leaves no listener's place to keep, decided on the measured content extent
     *   against the viewport, never on the index the list reports (refused at G1-T). Fails before the cure (the
     *   kept offset cuts about 9px of line 0); the listener's-place row proves the long text still keeps its place.
     */
    @Test
    fun unsyncedTwoLines_dragOnATextThatFitsTheWindow_viewportShrink_resettles() {
        launch(HarnessCell.COMPACT)
        set { carrier = VerseCarrierState.Present; selectFixture(5); if (!isVerseShown) onToggleVerse() } // unsynced-two
        val tallBand = bounds(TAG_BAND)
        assertEquals("premise: two lines", 2, bandLines().size)
        val (restTop, _) = extent(VerseFixtures.LINE_15)
        assertTrue("premise: the first line is whole at rest (top=$restTop, band top=${tallBand.top})", restTop >= tallBand.top)
        composeRule.onNodeWithTag(TAG_BAND).performTouchInput {
            swipe(Offset(centerX, height - 12f), Offset(centerX, height - 12f - 2f * 22f), durationMillis = 400)
        }
        composeRule.waitForIdle()
        val (afterSwipeTop, _) = extent(VerseFixtures.LINE_15)
        assertEquals("the swipe displaced nothing", restTop, afterSwipeTop, 0.5f)
        resizeTo(compactShort)
        val band = bounds(TAG_BAND)
        assertTrue("premise: the band shrank (${tallBand.height} to ${band.height})", band.height < tallBand.height - 10f)
        val (firstTop, _) = extent(VerseFixtures.LINE_15)
        assertTrue("after the shrink the first line is whole at the band's top (top=$firstTop, band top=${band.top})", firstTop >= band.top)
    }

    // ── T1: the edge fade ───────────────────────────────────────────────────────────────────

    /** The band's own capture as an ARGB array (the scrim behind, the lines over it). */
    private fun bandPixels(): IntArray {
        val bmp = composeRule.onNodeWithTag(TAG_BAND).captureToImage().asAndroidBitmap()
        return IntArray(bmp.width * bmp.height).also { bmp.getPixels(it, 0, bmp.width, 0, 0, bmp.width, bmp.height) }
    }

    /** The brightest channel over the root capture's rows `[yFrom, yTo)` across the band's width. */
    private fun brightest(bmp: android.graphics.Bitmap, band: Rect, yFrom: Int, yTo: Int): Int {
        var best = 0
        for (y in yFrom until yTo) for (x in band.left.toInt() until band.right.toInt()) {
            val c = bmp.getPixel(x, y)
            best = maxOf(best, (c shr 16) and 0xFF, (c shr 8) and 0xFF, c and 0xFF)
        }
        return best
    }

    /** The darkest brightest-channel over the root capture's row [y] across the band's width: the scrim with no ink. */
    private fun darkest(bmp: android.graphics.Bitmap, band: Rect, y: Int): Int {
        var worst = 255
        for (x in band.left.toInt() until band.right.toInt()) {
            val c = bmp.getPixel(x, y)
            worst = minOf(worst, maxOf((c shr 16) and 0xFF, (c shr 8) and 0xFF, c and 0xFF))
        }
        return worst
    }

    /** The pixels of rows `[yFrom, yTo)` across the band's width that differ between two root captures. */
    private fun rowsDiffering(a: android.graphics.Bitmap, b: android.graphics.Bitmap, band: Rect, yFrom: Int, yTo: Int): Int {
        var n = 0
        for (y in yFrom until yTo) for (x in band.left.toInt() until band.right.toInt()) if (a.getPixel(x, y) != b.getPixel(x, y)) n++
        return n
    }

    private fun density() = InstrumentationRegistry.getInstrumentation().targetContext.resources.displayMetrics.density

    /**
     * TA1 (what tested): T1. The tablet 1280x800 cell (an 84dp, 3-row band) with the UNSYNCED short fixture, verse
     *   shown: asserts first that every line stands wholly inside the band (no row is clipped: the premise), then
     *   captures the band's pixels with the edge fade on, flips the test-only `edgeFadeOff` and captures again,
     *   and asserts the two captures identical pixel for pixel (zero tolerance), the band not blank.
     * TA2 (user-observable): on a strip whose lines all fit, the edge fade changes nothing: the lines are drawn
     *   exactly as the Regent ruled them at G1-T.
     * TA3 (semantics): T1's acceptance ("rows wholly inside pixel-identical"); the G1-T ruled pixels do not move
     *   except where an item says so. The premise is asserted so the row cannot pass by having nothing to fade;
     *   the sibling row proves the same switch changes pixels where a row IS clipped.
     */
    @Test
    fun edgeFade_rowsWhollyInside_arePixelIdentical() {
        launch(tablet1280)
        set { carrier = VerseCarrierState.Present; selectFixture(3); if (!isVerseShown) onToggleVerse() } // unsynced-short
        val band = bounds(TAG_BAND)
        val lines = bandLines()
        assertTrue("premise: the fixture has its lines", lines.size >= 3)
        for (n in lines) {
            val top = n.positionInRoot.y
            val bottom = top + n.size.height
            assertTrue(
                "premise: \"${n.lineText()}\" stands whole inside the band ($top..$bottom in ${band.top}..${band.bottom})",
                top >= band.top - 0.5f && bottom <= band.bottom + 0.5f,
            )
        }
        val faded = bandPixels()
        set { edgeFadeOff = true }
        val plain = bandPixels()
        assertEquals("same capture size", plain.size, faded.size)
        assertTrue("positive control: the band carries text", plain.any { maxOf((it shr 16) and 0xFF, (it shr 8) and 0xFF, it and 0xFF) >= 160 })
        val differing = faded.indices.count { faded[it] != plain[it] }
        assertEquals("with no clipped row, the edge fade changes no pixel ($differing differ)", 0, differing)
    }

    /**
     * TA1 (what tested): T1 re-shaped per pixel. The Compact cell (a 108dp, 4-row band) with the UNSYNCED long
     *   fixture, verse shown; a slow drag (under the fling velocity) takes the first line part-way above the
     *   band's top, leaving it cut there with its next line whole below it (both asserted as the premise, the
     *   cut logged); captures the root with the fade OFF and ON. The edge zone is the cut depth, at most
     *   `EDGE_FADE_DP`, measured from the band's top. Within the zone, along the cut line's INK rows (rows where
     *   the fade-off capture's brightest channel stands 48 or more above the row's scrim) from the edge inward,
     *   the visibility of each row (its brightest channel above the row's scrim, as a fraction of the same with
     *   the fade off) never exceeds 1, is monotone non-decreasing (a 0.06 quantisation tolerance: anti-aliased
     *   rows carry little ink) and climbs by at least 0.4 across the zone; and every
     *   pixel row BELOW the zone, the cut line's own and its whole sibling's, is identical to the fade-off
     *   capture pixel for pixel.
     * TA2 (user-observable): the first line, part-way out of the strip, fades smoothly to nothing at the edge
     *   instead of ending in a hard cut, while the rest of that same line, and the line below it, are drawn
     *   exactly as before.
     * TA3 (semantics): T1 (a per-pixel mask keyed on the distance from the window's edge; "rows wholly inside
     *   pixel-identical" means VISUAL rows, of the cut line too); `feedback_any_content_cutoff_is_no_go`. The
     *   scrim is not read here (the bleed and profile row pins it). Fails if the mask is skipped (the visibility
     *   stays at 1: no climb) and if the whole line is dimmed by one factor (no climb; the rows below the zone
     *   differ).
     */
    @Test
    fun edgeFade_cutTopLine_fadesMonotoneInItsZone_andIsUntouchedBelowIt() {
        launch(HarnessCell.COMPACT)
        set { carrier = VerseCarrierState.Present; selectFixture(2); if (!isVerseShown) onToggleVerse() } // unsynced-long
        val band = bounds(TAG_BAND)
        val firstLine = "Verse 1: ${VerseFixtures.LINE_40}"
        val (restTop, restBottom) = extent(firstLine)
        assertTrue("premise: the first line rests whole at the band's top (top=$restTop, band top=${band.top})", restTop >= band.top - 1f)
        val slop = ViewConfiguration.get(InstrumentationRegistry.getInstrumentation().targetContext).scaledTouchSlop
        val wanted = ((restBottom - restTop) * 0.4f).toInt() + slop // about 40% of the line past the top, after the slop
        composeRule.onNodeWithTag(TAG_BAND).performTouchInput {
            down(Offset(centerX, height - 12f))
            var moved = 0
            while (moved < wanted) { moveBy(Offset(0f, -4f), delayMillis = 100L); moved += 4 } // 40px/s: under the fling velocity
            up()
        }
        composeRule.waitForIdle()
        val (top, bottom) = extent(firstLine)
        val clipped = (band.top - top) / (bottom - top)
        Log.i("VerseEdge", "clipped fraction of line 0: $clipped (top=$top bottom=$bottom band.top=${band.top})")
        assertTrue("premise: the first line is clipped at the top, not gone ($clipped)", clipped > 0.05f && bottom > band.top + 4f)
        val sibling = bandLines().first { it.positionInRoot.y >= bottom - 1f }
        val sibTop = sibling.positionInRoot.y
        val sibBottom = sibTop + sibling.size.height
        assertTrue("premise: the sibling is whole ($sibTop..$sibBottom in ${band.top}..${band.bottom})", sibTop >= band.top && sibBottom <= band.bottom + 0.5f)

        set { edgeFadeOff = true }
        val plain = composeRule.onRoot().captureToImage().asAndroidBitmap()
        set { edgeFadeOff = false }
        val fadedBmp = composeRule.onRoot().captureToImage().asAndroidBitmap()
        val zonePx = minOf(VerseTuning.EDGE_FADE_DP * density(), band.top - top)
        val zoneFrom = ceil(band.top).toInt()
        val zoneTo = (band.top + zonePx).toInt()
        assertTrue("premise: the cut line reaches well below its zone (bottom=$bottom, zone to ${band.top + zonePx})", bottom > band.top + zonePx + 6f)
        // (i) Inside the zone, along the cut line's ink rows from the edge inward.
        val ink = (zoneFrom until zoneTo).filter { brightest(plain, band, it, it + 1) >= darkest(plain, band, it) + 48 }
        assertTrue("premise: the zone holds ink rows of the cut line (${ink.size} in $zoneFrom until $zoneTo)", ink.size >= 4)
        val visibility = ink.map { y ->
            val bg = darkest(plain, band, y)
            val off = brightest(plain, band, y, y + 1)
            val on = brightest(fadedBmp, band, y, y + 1)
            assertTrue("the mask only darkens (y=$y: on=$on off=$off)", on <= off + 1)
            (on - bg).toFloat() / (off - bg).toFloat()
        }
        Log.i("VerseEdge", "zone rows y=$ink visibility=$visibility")
        for (i in 1 until visibility.size) {
            assertTrue(
                "monotone non-decreasing from the edge inward (y=${ink[i]}: ${visibility[i]} after ${visibility[i - 1]})",
                visibility[i] >= visibility[i - 1] - 0.06f,
            )
        }
        assertTrue("the fade climbs across the zone (${visibility.first()} -> ${visibility.last()})", visibility.last() - visibility.first() >= 0.4f)
        // (ii) Below the zone: the cut line's own remaining rows, through its whole sibling, pixel for pixel.
        val differing = rowsDiffering(plain, fadedBmp, band, zoneTo + 1, sibBottom.toInt())
        assertEquals("rows below the zone (the cut line's own and its sibling's) are pixel-identical ($differing differ)", 0, differing)
    }

    /**
     * TA1 (what tested): T1 re-shaped per pixel, the A03 cohort. The Compact cell (a 108dp, 4-row band) with the
     *   UNSYNCED long fixture at rest, verse shown: the premise finds the line the band's bottom cuts and asserts
     *   it is a WRAPPED line (taller than one and a half single rows) with visual rows standing above the bottom
     *   zone (the cut depth, at most `EDGE_FADE_DP`, measured up from the band's bottom). Captures the root with
     *   the fade OFF and ON: the cut line's pixel rows above the zone are identical pixel for pixel, as are the
     *   whole lines above it, the first of them flush at the band's top (uncut: no zone, its pixels do not
     *   move); inside the zone the cut line is dimmer than with the fade off (the positive control: the mask
     *   engaged).
     * TA2 (user-observable): a long lyric line whose last row runs under the strip's bottom keeps its upper rows
     *   exactly as bright as every other line; only the pixels at the very edge fade.
     * TA3 (semantics): T1 as re-shaped ("rows wholly inside pixel-identical" means VISUAL rows; the per-line factor
     *   was refused on this cohort); `feedback_any_content_cutoff_is_no_go`. Fails under the refused shape (the
     *   whole wrapped line dims by one factor) and if the mask is skipped (no dimming in the zone).
     */
    @Test
    fun edgeFade_wrappedLineCutAtTheBottom_isUntouchedAboveItsZone() {
        launch(HarnessCell.COMPACT)
        set { carrier = VerseCarrierState.Present; selectFixture(2); if (!isVerseShown) onToggleVerse() } // unsynced-long, at rest
        val band = bounds(TAG_BAND)
        val (oneTop, oneBottom) = extent(VerseFixtures.LINE_15) // a single-row line: one row's height
        val rowPx = oneBottom - oneTop
        val cut = bandLines().first { it.positionInRoot.y + it.size.height > band.bottom + 0.5f }
        val top = cut.positionInRoot.y
        val bottom = top + cut.size.height
        val zonePx = minOf(VerseTuning.EDGE_FADE_DP * density(), bottom - band.bottom)
        val zoneFrom = (band.bottom - zonePx).toInt()
        Log.i("VerseEdge", "cut line \"${cut.lineText().take(24)}\" $top..$bottom, band ${band.top}..${band.bottom}, row $rowPx, zone from $zoneFrom")
        assertTrue("premise: the cut line is wrapped (${bottom - top}px against one row of $rowPx)", bottom - top > 1.5f * rowPx)
        assertTrue("premise: the cut line has rows above its zone (top=$top, zone from $zoneFrom)", top < zoneFrom - 0.8f * rowPx)
        set { edgeFadeOff = true }
        val plain = composeRule.onRoot().captureToImage().asAndroidBitmap()
        set { edgeFadeOff = false }
        val fadedBmp = composeRule.onRoot().captureToImage().asAndroidBitmap()
        val own = rowsDiffering(plain, fadedBmp, band, ceil(top).toInt(), zoneFrom)
        assertEquals("the cut line's rows above its zone are pixel-identical ($own differ)", 0, own)
        val above = rowsDiffering(plain, fadedBmp, band, ceil(band.top).toInt() + 1, ceil(top).toInt())
        assertEquals("the whole lines above it, the first flush at the band's top, are pixel-identical ($above differ)", 0, above)
        val off = brightest(plain, band, zoneFrom + 1, band.bottom.toInt())
        val on = brightest(fadedBmp, band, zoneFrom + 1, band.bottom.toInt())
        assertTrue("positive control: the zone carries ink with the fade off ($off)", off >= 160)
        assertTrue("positive control: inside the zone the cut line is dimmer ($on vs $off)", on < off - 2)
    }

    // ── The harness's withheld path ─────────────────────────────────────────────────────────

    /**
     * TA1 (what tested): the Regular cell (5 rows), the verse shown: with the harness floor forced to 6 rows the
     *   control, band and swap all leave composition; forced back to the table they all return.
     * TA2 (user-observable): on the harness the Regent can make the strip too small and watch the lyric
     *   control disappear rather than a crushed strip appear, then bring it back.
     * TA3 (semantics): campaign section 13.3 #14 and #17 (the withholding clause) via the harness's min-rows override;
     *   the real floor (3) is untouched. The override is harness-only (`VerseHarnessOptions`, null in production).
     */
    @Test
    fun forcedFloor_withholdsTheVerse_andReleasesIt() {
        launch(regular)
        set { carrier = VerseCarrierState.Present; if (!isVerseShown) onToggleVerse() }
        assertEquals(listOf(1, 1, 1), listOf(TAG_TOGGLE, TAG_BAND, TAG_SWAP).map(::count))
        set { minRowsOverride = 6 }
        assertEquals("withheld: nothing composes", listOf(0, 0, 0), listOf(TAG_TOGGLE, TAG_BAND, TAG_SWAP).map(::count))
        set { minRowsOverride = null }
        assertEquals("released: the verse returns", listOf(1, 1, 1), listOf(TAG_TOGGLE, TAG_BAND, TAG_SWAP).map(::count))
    }

    // ── Pointer ownership ───────────────────────────────────────────────────────────────────

    /**
     * TA1 (what tested): UNSYNCED long fixture, verse shown on the Regular cell: swipes up inside
     *   the band and asserts line 0 left the viewport (the column scrolled); taps a line and
     *   asserts the verse stays shown and the shared flag stays set (tap inert, no hide); taps the
     *   collapse chevron (outside the band) and asserts it restores the controls (the band swallowed
     *   nothing outside its bounds), that the band left composition on that frame (the zone is the
     *   controls'), that the verse choice PERSISTS across that restore (POSE-7: the shared flag is still
     *   set, no edge call), and that collapsing again composes the control, the band and the swap again
     *   WITHOUT a tap, with line 0 back at rest.
     * TA2 (user-observable): dragging the strip reads the rest of an unsynced text; touching a line
     *   does nothing (no ripple, no jump, no hide); the chevron above still works with the verse up, and
     *   when the controls are hidden again the lyrics are already there.
     * TA3 (semantics): campaign section 4.5.2 gesture ownership (the band claims vertical drag only; tap
     *   inert, a tap does not hide), the "one control to hide" ruling (A2: only the control hides), and
     *   POSE-7 (the Regent 2026-10-21: the restore hides the band with the zone and leaves the choice
     *   alone; the one-frame cut at the restore edge is D42 KEEP). NOT covered: the production feed's
     *   store (this is the harness state; the ViewModel path is `NowPlayingVerseWiredComposeTest`).
     */
    @Test
    fun band_scrollsOnDrag_tapIsInert_chevronStillRestores() {
        launch(regular)
        set { carrier = VerseCarrierState.Present; selectFixture(2); if (!isVerseShown) onToggleVerse() } // unsynced-long
        val firstLine = "Verse 1: ${VerseFixtures.LINE_40}"
        assertEquals("line 0 at rest", 1, composeRule.onAllNodesWithText(firstLine).fetchSemanticsNodes().size)
        val before = composeRule.onNodeWithText(firstLine).fetchSemanticsNode().boundsInRoot
        composeRule.onNodeWithTag(TAG_BAND).performTouchInput { swipeUp() }
        composeRule.waitForIdle()
        val after = composeRule.onAllNodesWithText(firstLine).fetchSemanticsNodes().firstOrNull()?.boundsInRoot
        assertTrue("the drag scrolled the column (before.top=${before.top}, after=${after?.top})", after == null || after.top < before.top - 10f)

        val shownBefore = feed.isVerseShown
        val bandBounds = bounds(TAG_BAND)
        tap(Offset(bandBounds.center.x, bandBounds.center.y))
        assertEquals("a tap in the band does not hide the verse", shownBefore, feed.isVerseShown)
        assertTrue("a tap in the band does not restore the controls", vm.isPlayerCollapsed.value)

        composeRule.onNodeWithContentDescription("Expand transport controls").performTouchInput { click() }
        composeRule.waitForIdle()
        assertFalse("the chevron, outside the band, restored the controls", vm.isPlayerCollapsed.value)
        assertEquals("and the band left composition on that frame (the zone is the controls')", 0, count(TAG_BAND))
        assertTrue("the restore left the verse choice alone (POSE-7)", feed.isVerseShown)
        composeRule.runOnIdle { vm.setPlayerLevel(PlayerLevel.COLLAPSED) }
        composeRule.waitForIdle()
        assertEquals("collapsing again shows the verse without a tap", listOf(1, 1, 1), listOf(TAG_TOGGLE, TAG_BAND, TAG_SWAP).map(::count))
        assertEquals("line 0 is back at rest", 1, composeRule.onAllNodesWithText(firstLine).fetchSemanticsNodes().size)
    }

    /**
     * TA1 (what tested): Regular cell, verse shown, the frame clock paused (`autoAdvance = false`);
     *   taps the chevron (real touch), advances 60 ms (mid-restore: the 300 ms fade is running),
     *   asserts the verse control, band and swap are already gone (the composition counts), then
     *   injects touches at the zone's leading bottom corner and trailing bottom corner and at the
     *   Play control's centre, and reads the Final-pass log.
     * TA2 (user-observable): the instant a listener restores the controls, nothing from the lyric
     *   layer sits over the transport for the rest of the fade: Play answers the very next tap.
     * TA3 (semantics): the two-predicate rule of section 4.5 (pointer input and semantics gated on the IMMEDIATE
     *   collapse boolean, never the animated `transportAlpha`; the Play-intercept counterexample)
     *   and F4. The ABSENCE witness is the composition count; the corner touches are corroboration
     *   that nothing consumes at those points (the trailing-corner probe cannot hit the `CenterEnd`
     *   toggle, which sits at mid-height, so it does not discriminate the toggle). The leading
     *   corner is under the swap column's footprint. Play's own clickable consumes its DOWN by
     *   design, so Play is witnessed only as "a tap arrived and was taken by a clickable" (the UP is
     *   consumed). Does NOT attest a playback change (no session).
     */
    @Test
    fun playTap_duringTheRestoreFade_reachesPlay() {
        launch(regular)
        set { carrier = VerseCarrierState.Present; if (!isVerseShown) onToggleVerse() }
        assertEquals(1, count(TAG_TOGGLE))
        val zone = collapsedZoneBounds()
        composeRule.mainClock.autoAdvance = false
        try {
            composeRule.onNodeWithContentDescription("Expand transport controls").performTouchInput { click() }
            composeRule.mainClock.advanceTimeBy(60)
            composeRule.waitForIdle()
            assertEquals("mid-restore: the verse control is already gone", 0, count(TAG_TOGGLE))
            assertEquals("mid-restore: the band is already gone", 0, count(TAG_BAND))
            pointers.clear()
            val probes = listOf(
                "leading corner" to Offset(zone.left + 2f, zone.bottom - 3f),
                "trailing corner" to Offset(zone.right - 2f, zone.bottom - 3f),
            )
            for ((_, at) in probes) {
                composeRule.onRoot().performTouchInput { down(at); up() }
                composeRule.mainClock.advanceTimeBy(32)
            }
            val downs = pointers.filter { it.down }
            assertEquals("each probe produced a down", probes.size, downs.size)
            probes.forEachIndexed { i, (where, _) ->
                assertFalse("mid-restore: the $where is not swallowed by a lingering verse", downs[i].consumed)
            }
            pointers.clear()
            val play = playNode().boundsInRoot
            composeRule.onRoot().performTouchInput { down(play.center); up() }
            composeRule.mainClock.advanceTimeBy(32)
            val up = pointers.firstOrNull { !it.down }
            assertTrue("a tap on Play arrived and was taken by a clickable (up consumed)", up != null && up.consumed)
        } finally {
            composeRule.mainClock.autoAdvance = true
        }
    }

    // ── Substrate bleed ─────────────────────────────────────────────────────────────────────

    /**
     * TA1 (what tested): Regular 390x844 canvas placed inside a pure-white host (100dp from the
     *   left, 20dp from the top, white margin right and below, the root tall enough, asserted, that the margin
     *   below the canvas is observable); the NEAR_WHITE substrate stand-in is under the screen and
     *   the controls are collapsed. The root is captured twice, the verse HIDDEN then SHOWN, and the
     *   two captures are compared pixel for pixel (a differential, so only the scrim can differ).
     *   The lawful region is the scrim's own: the canvas' horizontal extent (the host plus its
     *   horizontal padding, which the scrim ignores), from `SCRIM_TOP_RAMP_DP` above the host to
     *   `SCRIM_BOTTOM_RAMP_DP` below it; the bottom ramp therefore lawfully reaches past the
     *   canvas' bottom edge (the host ends one 16dp pad above it), into the margin that stands for
     *   the navigation bar's reserved footprint. Outside that region every pixel must be IDENTICAL
     *   (zero tolerance): 6 columns left of the canvas and 6 right of it over the lawful rows and
     *   40dp above them, and 12 rows above the lawful top and 12 below the lawful bottom across
     *   the canvas' width. Inside it, the ramp is pinned: at two distances (18.5 and 27.5 px) from
     *   the host's edge on each side, in a column the hidden capture shows pure white, the shown
     *   pixel must equal the eased 8-stop ramp's own prediction (plateau, `SCRIM_RAMP_STOPS`, the
     *   ramp lengths read from `VerseTuning`) within `PROFILE_TOLERANCE` levels.
     * TA2 (user-observable): the dark panel behind the lyrics runs to the sides of the Now Playing
     *   screen and stops there, and its soft top and bottom edges end where the design says (36dp
     *   past the strip, no further): opening the verse changes no pixel beyond them (the area
     *   around the screen during a screen change, a neighbouring pane).
     * TA3 (semantics): the section 4.6 scrim ("full-bleed `drawBehind`, ignores `horizontalPadding`")
     *   and its open question whether it escapes `AnimatedContent`'s bounds: the canvas here is what
     *   the `AnimatedContent` lays out, and the test measures escape of the lawful region, not of the
     *   canvas. Fails if the scrim draws any pixel past a side of the canvas, past the stated top or
     *   bottom bound by enough to change an 8-bit level (the first segment of the 8-stop ramp is
     *   linear at about 1.4 levels per dp, so once the first wholly-outside row is probed, on each
     *   side, the outside rows catch an excess of the ramp's length down to 1dp; the pinned profile
     *   covers the ramp's SHAPE, not its extent; witnessed by mutation: +8dp bottom ramp and +1dp
     *   top ramp fail the outside rows at G1-T iteration 2, +1dp bottom ramp fails the outside rows
     *   after the G1-T fixup moved the bottom probe to the first outside row), or if the ramp's
     *   length or shape drifts from the constants. Does NOT attest
     *   `MainActivity`'s real Scaffold/ShellOverlay transition frames (a mid-slide capture) nor the
     *   real navigation bar (the margin below the canvas is plain white here).
     */
    @Test
    fun scrim_doesNotBleedOutsideTheCanvas() {
        launch(regular, surround = true)
        set { carrier = VerseCarrierState.Present; substrate = com.voxmachinaaudio.player.ui.verse.VerseSubstrate.NEAR_WHITE }
        val zone = collapsedZoneBounds()
        val box = hostBounds
        val hidden = composeRule.onRoot().captureToImage().asAndroidBitmap()
        set { onToggleVerse() }
        val shown = composeRule.onRoot().captureToImage().asAndroidBitmap()
        val host = bounds(TAG_BAND) // the band fills the host vertically (guttersAndFootprint pins its height to the zone's)
        fun min(bmp: android.graphics.Bitmap, x: Int, y: Int): Int {
            val c = bmp.getPixel(x, y)
            return minOf((c shr 16) and 0xFF, (c shr 8) and 0xFF, c and 0xFF)
        }
        fun max(bmp: android.graphics.Bitmap, x: Int, y: Int): Int {
            val c = bmp.getPixel(x, y)
            return maxOf((c shr 16) and 0xFF, (c shr 8) and 0xFF, c and 0xFF)
        }
        val density = InstrumentationRegistry.getInstrumentation().targetContext.resources.displayMetrics.density
        val lawfulTop = host.top - VerseTuning.SCRIM_TOP_RAMP_DP * density
        val lawfulBottom = host.bottom + VerseTuning.SCRIM_BOTTOM_RAMP_DP * density
        val cy = zone.center.y.toInt()
        val insideX = box.left.toInt() + 3
        Log.i("VerseBleed", "box=$box zone=$zone host=$host lawful=[$lawfulTop,$lawfulBottom] root=${shown.width}x${shown.height} density=$density " +
            "inside(left edge, zone centre): hidden=${max(hidden, insideX, cy)} shown=${max(shown, insideX, cy)}")
        assertTrue("positive control: hidden, the box's left edge over white is light", min(hidden, insideX, cy) >= 200)
        assertTrue("positive control: shown, the scrim darkens it", max(shown, insideX, cy) <= 140)
        // The first row wholly outside the lawful bottom is ceil(lawfulBottom): a row y spans [y, y+1).
        val firstOutsideBelow = ceil(lawfulBottom).toInt()
        val belowRows = firstOutsideBelow until firstOutsideBelow + BLEED_PROBE_ROWS
        assertTrue(
            "the margin below the lawful bottom (${belowRows.last}) is observable in the ${shown.height}px root",
            belowRows.last < shown.height,
        )

        var worstDelta = 0
        var worstAt = ""
        var probed = 0
        fun probe(x: Int, y: Int) {
            if (x < 0 || y < 0 || x >= shown.width || y >= shown.height) return
            probed++
            val d = kotlin.math.abs(min(hidden, x, y) - min(shown, x, y))
            if (d > worstDelta) { worstDelta = d; worstAt = "($x,$y)" }
        }
        // Outside the lawful region, left and right: no escape from the canvas' horizontal extent.
        val yFrom = (lawfulTop - 40f).toInt()
        val yTo = belowRows.last
        for (y in yFrom..yTo) {
            for (dx in 1..6) { probe(box.left.toInt() - dx, y); probe(box.right.toInt() + dx - 1, y) }
        }
        // Outside it, above the top bound and below the bottom bound, across the canvas' width.
        for (dy in 1..BLEED_PROBE_ROWS) {
            for (x in box.left.toInt()..box.right.toInt() - 1) {
                probe(x, lawfulTop.toInt() - dy)
                probe(x, firstOutsideBelow + dy - 1)
            }
        }
        val cx = ((box.left + box.right) / 2f).toInt()
        Log.i("VerseBleed", "outside differential: probed=$probed worstDelta=$worstDelta at $worstAt; " +
            "below-lawful column x=$cx hidden=" + belowRows.joinToString(",") { min(hidden, cx, it).toString() } +
            " shown=" + belowRows.joinToString(",") { min(shown, cx, it).toString() })
        assertTrue("opening the verse changed a pixel outside the lawful region by $worstDelta levels at $worstAt", worstDelta == 0)

        // Inside it: the ramp is pinned at two distances on each side, in a column the hidden capture shows white.
        val bottomEdge = host.bottom
        val topEdge = host.top
        val profile = StringBuilder()
        for (d in PROFILE_DISTANCES_PX) {
            val yBelow = bottomEdge.toInt() + d
            val yAbove = topEdge.toInt() - d - 1
            for ((name, y, ramp, dist) in listOf(
                RampSample("below", yBelow, VerseTuning.SCRIM_BOTTOM_RAMP_DP * density, yBelow + 0.5f - bottomEdge),
                RampSample("above", yAbove, VerseTuning.SCRIM_TOP_RAMP_DP * density, topEdge - (yAbove + 0.5f)),
            )) {
                assertEquals("precondition: the hidden capture is pure white at ($insideX,$y) ($name)", 255, min(hidden, insideX, y))
                val expected = expectedLevel(dist, ramp)
                val got = min(shown, insideX, y)
                profile.append("$name d=$dist got=$got expected=${"%.2f".format(expected)}; ")
                assertTrue(
                    "the $name ramp at ${"%.1f".format(dist)}px from the host edge: pixel $got, the 36dp eased ramp predicts ${"%.2f".format(expected)} (tolerance $PROFILE_TOLERANCE)",
                    kotlin.math.abs(got - expected) <= PROFILE_TOLERANCE,
                )
            }
        }
        Log.i("VerseBleed", "profile: $profile")
    }

    private data class RampSample(val name: String, val y: Int, val ramp: Float, val dist: Float)

    /**
     * The shown pixel's expected channel over a pure-white backdrop at [distance] px from the host's
     * edge, for a ramp of [ramp] px: `255 * (1 - a) + 5 * a`, `a` the plateau times the 8-stop
     * piecewise-linear smoothstep the host draws (`MatteBlack` is 0x050505).
     */
    private fun expectedLevel(distance: Float, ramp: Float): Float {
        val n = VerseTuning.SCRIM_RAMP_STOPS
        fun smooth(t: Float) = t * t * (3f - 2f * t)
        val u = (1f - distance / ramp).coerceIn(0f, 1f) * n
        val k = u.toInt().coerceAtMost(n - 1)
        val s = smooth(k.toFloat() / n) + (smooth((k + 1).toFloat() / n) - smooth(k.toFloat() / n)) * (u - k)
        val a = VerseTuning.SCRIM_PLATEAU_ALPHA * s
        return 255f * (1f - a) + MATTE_LEVEL * a
    }

    private companion object {
        /** The scrim colour's channel level (`MatteBlack`, 0x050505), read from the colour itself. */
        val MATTE_LEVEL = MatteBlack.red * 255f

        const val SURROUND_LEFT_DP = 100
        const val SURROUND_TOP_DP = 20

        /** Rows probed beyond each lawful vertical bound (and columns beside the canvas): all must be identical. */
        const val BLEED_PROBE_ROWS = 12

        /** Pixel distances from the host's edge at which the eased ramp is pinned (mid-ramp, where its slope is steepest). */
        val PROFILE_DISTANCES_PX = listOf(18, 27)

        /** Levels of 255 by which a pinned ramp pixel may differ from the prediction (gradient rounding). */
        const val PROFILE_TOLERANCE = 1.5f
    }
}
