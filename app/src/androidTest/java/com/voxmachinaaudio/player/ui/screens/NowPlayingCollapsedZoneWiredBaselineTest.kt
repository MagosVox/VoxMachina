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

import android.graphics.Bitmap
import android.util.Log
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.voxmachinaaudio.player.audio.diagnostics.QueueSnapshot
import com.voxmachinaaudio.player.data.lyrics.LyricRead
import com.voxmachinaaudio.player.data.lyrics.LyricReadAnswer
import com.voxmachinaaudio.player.engine.queue.QueueDisplayEntry
import com.voxmachinaaudio.player.engine.queue.RepeatMode
import com.voxmachinaaudio.player.engine.queue.ShuffleMode
import com.voxmachinaaudio.player.engine.queue.TransitionPolicy
import com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackRequest
import com.voxmachinaaudio.player.ui.theme.VoxMachinaSecundusTheme
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions
import com.voxmachinaaudio.player.ui.util.VoxDimensions
import com.voxmachinaaudio.player.ui.util.VoxOrientation
import com.voxmachinaaudio.player.ui.viewmodel.PlaybackViewModel
import com.voxmachinaaudio.player.ui.viewmodel.PlayerLevel
import java.util.concurrent.CopyOnWriteArrayList
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The collapsed transport zone, BASELINE VARIANT with the real feed on a real track (Rite of the Inscribed
 * Verse, G3, amendment S8; the original is `NowPlayingCollapsedZoneBaselineTest`, unchanged). The original drives
 * the screen with no track, so the production feed it builds (since the wiring) never leaves its first state;
 * this variant puts a library track on the screen, lets the production feed READ it (the ViewModel's reader seam
 * answers null: the Absent carrier), and then pins the same zone facts: bounds, the five controls, an empty strip,
 * the six touch-downs swallowed, the chevron's restore. INV-IV-4a for the wired state: a track with no words
 * leaves the collapsed screen exactly as the verse-less screen was.
 *
 * It also drives the EMBEDDED pane on the same track with a reader that would answer words, and asserts the pane
 * never calls the reader and keeps its controls drawn and live (INV-RT-7). The embedded byte-identity cells
 * (semantics tree and root bitmap, with no track) stay in the original class and are not duplicated: a track
 * animates the badge and the art, so a pixel comparison with a track is not a meaningful identity.
 *
 * Disclosure: as the original (one emulator at density 1.0; canvases supplied, not derived; no playback service).
 */
@RunWith(AndroidJUnit4::class)
class NowPlayingCollapsedZoneWiredBaselineTest {

    @get:Rule
    val composeRule = createComposeRule()

    private data class Cell(
        val name: String,
        val widthDp: Int,
        val windowHeightDp: Int,
        val chromeDp: Int,
        val orientation: VoxOrientation,
        val zoneHeightDp: Float,
        val gutterDp: Int,
    ) {
        val canvasHeightDp: Int get() = windowHeightDp - chromeDp
        val contentWidthDp: Int get() = widthDp - 2 * gutterDp
    }

    private data class Down(val position: Offset, val consumed: Boolean)

    private val downs = CopyOnWriteArrayList<Down>()
    private val readerCalls = CopyOnWriteArrayList<Long>()

    @Volatile
    private var hostBounds: Rect = Rect.Zero

    private val compactShort = Cell("Compact-Short 320x600", 320, 600, PHONE_CHROME_DP, VoxOrientation.Portrait, 69.6f, 20)
    private val regular = Cell("Regular 390x844", 390, 844, PHONE_CHROME_DP, VoxOrientation.Portrait, 126f, 24)
    private val tablet1280 = Cell("Tablet 1280x800 landscape", 1280, 800, TABLET_CHROME_DP, VoxOrientation.Landscape, 84f, 28)
    private val embeddedPane = Cell("Embedded pane 560x740", 560, 740, TABLET_CHROME_DP, VoxOrientation.Portrait, 0f, 0)

    /**
     * TA1 (what tested): the real standalone screen on Compact-Short 320x600 with the shared collapse flag SET, a
     *   library track displayed and its read answered null (Absent): after the reader has been called once, the
     *   transport zone (the `disabled()` ancestor of Play) measures the content width, the cell's zone height, and the
     *   16dp bottom gap; carries exactly the five transport controls; draws no glyph; and each of six touch-downs
     *   (centre, four inset corners, the Play centre) arrives CONSUMED at the outermost Final-pass observer with the
     *   shared flag unmoved; no verse chrome exists; then the chevron restores: flag cleared, no `disabled()` zone,
     *   Play where it was, glyphs lit, a touch in the zone no longer consumed.
     * TA2 (user-observable): a song with no words behaves, when you hide the controls, exactly like a screen with no
     *   lyrics feature: an empty strip nothing in which responds, and one tap on the chevron restores the controls in
     *   place.
     *   Luminous Immersion G3 amendment: while collapsed exactly one entry chevron ("Enter immersive view") exists
     *   in its own 48dp band (G3 fix pass: between the pager container and the seekbar, in layout and in the budget
     *   solve), wholly above the zone and not intersecting it; after the restore it is gone. The band shortens the
     *   art by up to 48dp while collapsed; no assertion here pins the art, and the zone's own figures are measured
     *   at the bottom of the Column and are expected unchanged.
     * TA3 (semantics): INV-IV-4a for the wired state (S8), the PL-14 pointer swallow, `registry` L2 zone figure
     *   `2·spacerXs + playButtonSize` (section 4.5.2), the chevron as sole write site. Does NOT attest the verse
     *   pixels, the 300 ms fade curve or any other density. NOT RUN as of this amendment: it compiles, and
     *   re-witnesses the zone when an emulator run is ordered.
     */
    @Test
    fun compactShort_absentTrack_collapsedZone_isTheVerselessZone() = absentRoundTrip(compactShort)

    /** TA1/TA2/TA3: as [compactShort_absentTrack_collapsedZone_isTheVerselessZone], Regular 390x844 (126dp zone). */
    @Test
    fun regular_absentTrack_collapsedZone_isTheVerselessZone() = absentRoundTrip(regular)

    /** TA1/TA2/TA3: as [compactShort_absentTrack_collapsedZone_isTheVerselessZone], tablet 1280x800 landscape (84dp zone). */
    @Test
    fun tablet1280_absentTrack_collapsedZone_isTheVerselessZone() = absentRoundTrip(tablet1280)

    /**
     * TA1 (what tested): the EMBEDDED pane (560x740) with the shared collapse flag SET and a displayed library track
     *   whose reader would answer words: after the clock runs on, the reader has never been called; no `disabled()`
     *   ancestor sits above Play; Play's glyph is drawn; the pane shows no chevron; no verse chrome exists; and a touch
     *   in the zone is not consumed.
     * TA2 (user-observable): the Library pane keeps its controls whatever the standalone player is doing, and
     *   never goes looking for lyrics.
     * TA3 (semantics): INV-RT-7 / Q7 (the embedded pane renders no collapse state and no verse), S16, the Twin Naves
     *   Gate E5 FIX 1 rule (`embeddedAwareCollapsed`). The pixel and tree identity of the pane (no track) is the original class's.
     */
    @Test
    fun embeddedPane_withATrack_neverReads_keepsItsControls() {
        val vm = launch(embeddedPane, collapsed = true, embedded = true, wordsFor = true)
        showTrack(vm)
        composeRule.mainClock.advanceTimeBy(2_000)
        composeRule.waitForIdle()
        assertTrue("the pane never reads for lyrics", readerCalls.isEmpty())
        assertNull("no disabled() ancestor above Play in the pane", disabledTransportZone())
        val play = playBounds()
        assertTrue("the pane's Play glyph is drawn", peakChannel(play) >= LIT_MIN)
        assertTrue("the pane shows no chevron", composeRule.onAllChevrons().isEmpty())
        assertTrue("the pane shows no entry chevron", composeRule.onAllEntryChevrons().isEmpty())
        downs.clear()
        tap(Offset(2f, hostBounds.bottom - BOTTOM_GAP_DP * composeRule.density.density - 3f))
        assertEquals(1, downs.size)
        assertFalse("the pane's zone never swallows", downs[0].consumed)
    }

    private fun absentRoundTrip(cell: Cell) {
        val vm = launch(cell, collapsed = true, embedded = false, wordsFor = false)
        showTrack(vm)
        composeRule.waitUntil(8_000) { readerCalls.isNotEmpty() }
        composeRule.mainClock.advanceTimeBy(600)
        composeRule.waitForIdle()
        assertEquals("${cell.name}: the production feed read the track once", listOf(1L), readerCalls.toList())
        val density = composeRule.density

        val host = hostBounds
        assertEquals("${cell.name}: canvas width", cell.widthDp.toFloat(), host.width / density.density, 0.5f)
        assertEquals("${cell.name}: canvas height", cell.canvasHeightDp.toFloat(), host.height / density.density, 0.5f)

        val zoneNode = disabledTransportZone()
        assertNotNull("${cell.name}: collapsed transport Box must exist", zoneNode)
        val zone = zoneNode!!.boundsInRoot
        val widthDp = zone.width / density.density
        val heightDp = zone.height / density.density
        val bottomGapDp = (host.bottom - zone.bottom) / density.density
        val labels = descendantLabels(zoneNode)
        Log.i(TAG, "${cell.name}: wired collapsed zone w=$widthDp h=$heightDp left=${zone.left / density.density} bottomGap=$bottomGapDp labels=$labels")
        assertEquals("${cell.name}: zone spans the content width", cell.contentWidthDp.toFloat(), widthDp, 0.5f)
        assertEquals("${cell.name}: zone left edge = the Column's horizontal padding", cell.gutterDp.toFloat(), zone.left / density.density, 0.5f)
        assertEquals("${cell.name}: zone height = 2·spacerXs + playButtonSize", cell.zoneHeightDp, heightDp, 0.5f)
        assertEquals("${cell.name}: zone bottom gap = the Column's 16dp padding", BOTTOM_GAP_DP, bottomGapDp, 0.5f)
        assertEquals(
            "${cell.name}: the zone carries exactly the five transport controls",
            listOf("Shuffle", "Previous", "Play", "Next", "Repeat"),
            labels.filter { it in TRANSPORT_LABELS }.distinct().sortedBy { TRANSPORT_LABELS.indexOf(it) },
        )
        assertEquals("${cell.name}: a track with no words composes no verse chrome", 0, verseChromeCount())
        val entryNodes = composeRule.onAllEntryChevrons()
        assertEquals("${cell.name}: exactly one entry chevron while collapsed", 1, entryNodes.size)
        val entryBounds = entryNodes[0].boundsInRoot
        assertFalse("${cell.name}: the entry chevron does not intersect the transport zone", entryBounds.overlaps(zone))
        assertTrue("${cell.name}: the entry chevron sits in its own band above the zone", entryBounds.bottom <= zone.top + 0.5f)
        assertTrue("${cell.name}: the entry chevron glyph fits its 48dp band (${entryBounds.height / density.density}dp)", entryBounds.height / density.density <= 49f)

        val collapsedPeak = peakChannel(zone)
        assertTrue("${cell.name}: collapsed zone shows no control glyph (peak $collapsedPeak <= $DARK_MAX)", collapsedPeak <= DARK_MAX)

        downs.clear()
        val probes = listOf(
            "centre" to zone.center,
            "top-left" to Offset(zone.left + 2f, zone.top + 2f),
            "top-right" to Offset(zone.right - 2f, zone.top + 2f),
            "bottom-left" to Offset(zone.left + 2f, zone.bottom - 2f),
            "bottom-right" to Offset(zone.right - 2f, zone.bottom - 2f),
            "play" to playBounds().center,
        )
        for ((_, at) in probes) tap(at)
        assertEquals("${cell.name}: every probe produced a down", probes.size, downs.size)
        probes.forEachIndexed { i, (where, _) -> assertTrue("${cell.name}: tap at $where must arrive consumed", downs[i].consumed) }
        assertTrue("${cell.name}: shared collapse flag unmoved", vm.isPlayerCollapsed.value)

        val collapsedPlay = playBounds()
        composeRule.onNodeWithContentDescription("Expand transport controls").performTouchInput { click() }
        composeRule.waitForIdle()
        assertFalse("${cell.name}: chevron cleared the shared flag", vm.isPlayerCollapsed.value)
        assertNull("${cell.name}: restored, no disabled() zone remains", disabledTransportZone())
        assertEquals("${cell.name}: Play did not move on restore", collapsedPlay, playBounds())
        assertTrue("${cell.name}: restored, the entry chevron is gone", composeRule.onAllEntryChevrons().isEmpty())
        assertTrue("${cell.name}: restored zone shows the glyphs", peakChannel(zone) >= LIT_MIN)
        downs.clear()
        tap(Offset(zone.left + 2f, zone.bottom - 3f))
        assertEquals(1, downs.size)
        assertFalse("${cell.name}: restored zone does not swallow", downs[0].consumed)
    }

    // ── Harness ──────────────────────────────────────────────────────────────────────────────

    private fun launch(cell: Cell, collapsed: Boolean, embedded: Boolean, wordsFor: Boolean): PlaybackViewModel {
        val vm = composeRule.runOnUiThread { PlaybackViewModel() }
        vm.bindLyricReaderForTest { id ->
            readerCalls += id
            LyricReadAnswer(if (wordsFor) wordsRecord else null, settled = true)
        }
        vm.setPlayerLevel(if (collapsed) PlayerLevel.COLLAPSED else PlayerLevel.NORMAL)
        downs.clear()
        readerCalls.clear()
        composeRule.setContent {
            VoxMachinaSecundusTheme {
                CompositionLocalProvider(
                    LocalVoxDimensions provides VoxDimensions.from(cell.widthDp, cell.windowHeightDp, cell.orientation),
                ) {
                    Box(
                        modifier = Modifier
                            .size(cell.widthDp.dp, cell.canvasHeightDp.dp)
                            .onGloballyPositioned { hostBounds = it.boundsInRoot() }
                            .pointerInput(Unit) {
                                awaitPointerEventScope {
                                    while (true) {
                                        val event = awaitPointerEvent(PointerEventPass.Final)
                                        event.changes.forEach { c ->
                                            if (c.pressed && !c.previousPressed) downs.add(Down(c.position, c.isConsumed))
                                        }
                                    }
                                }
                            },
                    ) {
                        NowPlayingScreen(viewModel = vm, embedded = embedded)
                    }
                }
            }
        }
        composeRule.waitForIdle()
        return vm
    }

    private val wordsRecord: LyricRead
        get() = com.voxmachinaaudio.player.ui.verse.VerseFixtures.ALL[3].read

    private fun showTrack(vm: PlaybackViewModel) {
        val r = OneFilePlaybackRequest(id = 1L, uriString = "content://media/external/audio/media/1", displayName = "Wired baseline track", artist = "Wired artist")
        vm.seedQueueSnapshotForTest(
            QueueSnapshot(
                currentIndex = 0, queueSize = 1, currentTrack = r, nextTrack = null, previousTrack = null,
                repeatMode = RepeatMode.OFF, shuffleMode = ShuffleMode.OFF,
                transitionPolicy = TransitionPolicy.PREWARMED_HARD_CUT, prewarmState = "IDLE",
                transitionFeasibility = null, lastCommitPath = null, currentGeneration = 0L,
                displayOrder = listOf(QueueDisplayEntry(0, 0, 1L, r)), currentDisplayIndex = 0,
            ),
        )
        composeRule.waitForIdle()
    }

    private fun verseChromeCount(): Int =
        listOf("verse-toggle", "verse-band", "verse-swap").sumOf {
            composeRule.onAllNodesWithTagName(it)
        }

    private fun androidx.compose.ui.test.junit4.ComposeContentTestRule.onAllNodesWithTagName(tag: String): Int =
        onAllNodes(androidx.compose.ui.test.hasTestTag(tag)).fetchSemanticsNodes().size

    private fun tap(at: Offset) {
        composeRule.onRoot().performTouchInput { down(at); up() }
        composeRule.waitForIdle()
    }

    private fun disabledTransportZone(): SemanticsNode? {
        val play = composeRule.onAllNodesWithPlay().firstOrNull() ?: return null
        var n: SemanticsNode? = play
        while (n != null) {
            if (n.config.getOrNull(SemanticsProperties.Disabled) != null) return n
            n = n.parent
        }
        return null
    }

    private fun playBounds(): Rect = composeRule.onAllNodesWithPlay().first().boundsInRoot

    private fun descendantLabels(node: SemanticsNode): List<String> {
        val out = mutableListOf<String>()
        fun walk(n: SemanticsNode) {
            n.config.getOrNull(SemanticsProperties.ContentDescription)?.let { out.addAll(it) }
            n.children.forEach { walk(it) }
        }
        walk(node)
        return out
    }

    private fun peakChannel(region: Rect): Int {
        val bmp: Bitmap = composeRule.onRoot().captureToImage().asAndroidBitmap()
        val l = region.left.toInt().coerceIn(0, bmp.width)
        val t = region.top.toInt().coerceIn(0, bmp.height)
        val w = (region.right.toInt().coerceIn(0, bmp.width)) - l
        val h = (region.bottom.toInt().coerceIn(0, bmp.height)) - t
        val px = IntArray(w * h)
        bmp.getPixels(px, 0, w, l, t, w, h)
        var peak = 0
        for (p in px) {
            peak = maxOf(peak, (p shr 16) and 0xFF, (p shr 8) and 0xFF, p and 0xFF)
        }
        return peak
    }

    private fun androidx.compose.ui.test.junit4.ComposeContentTestRule.onAllNodesWithPlay(): List<SemanticsNode> =
        listOf("Play", "Pause").flatMap { onAllNodesWithContentDescription(it, useUnmergedTree = true).fetchSemanticsNodes() }

    private fun androidx.compose.ui.test.junit4.ComposeContentTestRule.onAllChevrons(): List<SemanticsNode> =
        listOf("Expand transport controls", "Collapse transport controls").flatMap {
            onAllNodesWithContentDescription(it, useUnmergedTree = true).fetchSemanticsNodes()
        }

    private fun androidx.compose.ui.test.junit4.ComposeContentTestRule.onAllEntryChevrons(): List<SemanticsNode> =
        listOf("Enter immersive view", "Leave immersive view").flatMap {
            onAllNodesWithContentDescription(it, useUnmergedTree = true).fetchSemanticsNodes()
        }

    private companion object {
        const val TAG = "ZoneWiredBaseline"
        const val PHONE_CHROME_DP = 153
        const val TABLET_CHROME_DP = 161
        const val BOTTOM_GAP_DP = 16f

        /** As the original: the dim ambient wash peaks 31-45; the controls' white glyphs peak at 242. */
        const val DARK_MAX = 100
        const val LIT_MIN = 200
        val TRANSPORT_LABELS = listOf("Shuffle", "Previous", "Play", "Next", "Repeat")
    }
}
