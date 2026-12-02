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
import androidx.compose.ui.test.click
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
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
 * The BASELINE of the standalone COLLAPSED Now Playing zone — Rite of the Inscribed Verse,
 * G1-S Step 0 (Geometricus F10; `memory/proposed/campaign_rite_of_the_inscribed_verse.md`
 * §5 "G1 — The Inscription", §4.5 Structure, §4.5.2, §6 INV-IV-4a).
 *
 * It drives the REAL [NowPlayingScreen] (a fresh, unbound [PlaybackViewModel]: no service, no
 * session, no queue — the transport renders its idle face) in a box of the exact post-chrome
 * canvas of each §4.5.2 zone cell, under the real [VoxDimensions.from] for that cell's window,
 * and pins what a listener would see and feel of the transport zone while the controls are
 * collapsed — BEFORE the verse's wrapper Box exists. It is committed first so that it can
 * re-run, UNCHANGED, after G1-S lands the wrapper and prove the wrapper changed nothing
 * (INV-IV-4a: pixel-, semantics- and gesture-identical off the verse; INV-RT-7: the embedded
 * pane byte-identical).
 *
 * What it deliberately does NOT name: any test tag, any wrapper, any modifier. The transport
 * Box is found the only way a listener-facing contract lets it be found — as the semantics
 * node (the one carrying `disabled()`) that is the ancestor of the Play control — so the
 * wrapper Box, which carries no semantics, is invisible to it by design.
 *
 * ## Cells (the §4.5.2 measured table; canvas = window height minus chrome)
 * Phone cells use the derived 3-button chrome (153dp = 24 status + 1 horizon + 80 nav bar + 48
 * 3-button inset — derived, not device-measured, per the table); the tablet cells use the
 * device-measured 3-button chrome (161dp, `TABLET_CHROME_3BUTTON_DP`). The canvas is what
 * `NowPlayingScreen`'s own `BoxWithConstraints` sees in production (insets are consumed
 * upstream by `MainActivity`'s Scaffold).
 *
 * ## Disclosure — what this baseline cannot be
 * - It does NOT run under `MainActivity`'s Scaffold, the system gesture area or a real nav bar:
 *   the canvas is supplied, not derived. The chrome figures are the table's, not witnessed here.
 * - It runs on ONE emulator (`VoxTablet`, 1280x800 @160dpi, density 1.0): every cell is
 *   realised as an explicit-size box inside that one window, so dp equals px here. It does not
 *   witness any other density.
 * - No session: the Play control is the idle Play glyph, `togglePlayPause()` has nothing to
 *   toggle, and the Closing Vigil countdown row (sleep timer) is not shown — the zone is
 *   therefore the table's "Zone base H", not "H with Vigil row".
 * - "A tap reaches nothing" is witnessed as: the down event is already CONSUMED when it
 *   arrives at an observer on the outermost box at the Final pass (the swallow Box consumes
 *   at the Initial pass, §4.5), and the chevron-owned state does not move. It is not witnessed
 *   as "no handler ran", because the idle transport's handlers have no observable effect.
 */
@RunWith(AndroidJUnit4::class)
class NowPlayingCollapsedZoneBaselineTest {

    @get:Rule
    val composeRule = createComposeRule()

    /** One zone cell: the window the listener holds and the canvas the screen is given. */
    private data class Cell(
        val name: String,
        val widthDp: Int,
        val windowHeightDp: Int,
        val chromeDp: Int,
        val orientation: VoxOrientation,
        /** The §4.5.2 "Zone base H" the transport Box must measure (2·spacerXs + playButtonSize). */
        val zoneHeightDp: Float,
        /** The Column's horizontal padding (`VoxDimensions.horizontalPadding`) — the zone's left edge. */
        val gutterDp: Int = 0,
        val embedded: Boolean = false,
    ) {
        val canvasHeightDp: Int get() = windowHeightDp - chromeDp

        /** The §4.5.2 table's "Content W": canvas width less the Column's padding on both sides. */
        val contentWidthDp: Int get() = widthDp - 2 * gutterDp
    }

    /** A down event as the outermost observer saw it at the Final pass. */
    private data class Down(val position: Offset, val consumed: Boolean)

    private val downs = CopyOnWriteArrayList<Down>()

    /** The host box (the cell's canvas) as laid out, in root coordinates. */
    @Volatile
    private var hostBounds: Rect = Rect.Zero

    // ── Cell table ───────────────────────────────────────────────────────────────────────────

    private val compactShort = Cell("Compact-Short 320x600", 320, 600, PHONE_CHROME_DP, VoxOrientation.Portrait, 69.6f, gutterDp = 20)
    private val compactNonDeficit = Cell("Compact non-deficit 320x720", 320, 720, PHONE_CHROME_DP, VoxOrientation.Portrait, COMPACT_NON_DEFICIT_ZONE_DP, gutterDp = 20)
    private val regular = Cell("Regular 390x844", 390, 844, PHONE_CHROME_DP, VoxOrientation.Portrait, 126f, gutterDp = 24)
    private val large = Cell("Large 430x932", 430, 932, PHONE_CHROME_DP, VoxOrientation.Portrait, 140f, gutterDp = 28)
    private val tablet1024 = Cell("Tablet 1024x600 landscape", 1024, 600, TABLET_CHROME_DP, VoxOrientation.Landscape, 84f, gutterDp = 28)
    private val tablet1280 = Cell("Tablet 1280x800 landscape", 1280, 800, TABLET_CHROME_DP, VoxOrientation.Landscape, 84f, gutterDp = 28)

    /** The embedded Library pane, as `NowPlayingLayoutBudgetPreviews` renders it (560 wide, 740 window). */
    private val embeddedPane = Cell("Embedded pane 560x740", 560, 740, 161, VoxOrientation.Portrait, 0f, embedded = true)
    private val embeddedSquat = Cell("Embedded squat 450x600", 450, 600, 137, VoxOrientation.Landscape, 0f, embedded = true)

    // ── Standalone, collapsed → swallow → chevron restores ─────────────────────────────────

    /**
     * TA1 (what tested): composes the real standalone [NowPlayingScreen] for the Compact-Short
     * 320x600 cell with the shared collapse flag SET; measures the transport zone (the
     * `disabled()` semantics ancestor of the Play control): its width, height, bottom gap, its
     * descendant control labels, and that its pixels carry no control glyph; injects touch downs at the zone's
     * centre, four inset corners and the Play centre and asserts each arrived CONSUMED at the
     * Final pass while the shared flag stayed set; then taps the collapse chevron (real touch)
     * and asserts the flag cleared, the zone kept its bounds, lost `disabled()` and its pixels
     * are lit, and a touch in the zone is no longer consumed. Luminous Immersion G3 amendment: while
     * collapsed exactly ONE entry chevron node ("Enter immersive view", `LuminousChevron`) exists in
     * its OWN 48dp band (G3 fix pass: a Column child between the pager container and the seekbar,
     * reserved in layout and in the budget solve, no longer an overlay on the container): its glyph fits
     * the 48dp touch floor, it lies wholly ABOVE the transport zone (bottom <= zone top), on a portrait
     * cell it is horizontally centred, and so it cannot be reached by the six zone probes below; after
     * the restore it is gone (it composes on the immediate collapse Boolean, and the band animates to 0).
     * What this baseline will now SEE that it did not: the band takes 48dp from the art (the budget solve
     * runs on canvas - band, animated over 300ms with the collapse), so the pager and art are shorter by
     * up to that much while collapsed and the layout above the chevron shifts accordingly. The zone's own
     * figures (width, height, left edge, bottom gap, the five controls, an empty strip) are measured at the
     * bottom of the Column and are UNCHANGED, so every zone assertion is expected to hold as before. No
     * assertion here pins the art's size, so none should fail on the shrink; the first emulator run is
     * still the witness (the "restored: Play did not move" check compares collapsed and restored Play
     * bounds, which the band's collapse animation could in principle move: it is the one to watch).
     *
     * TA2 (user-observable): with the controls collapsed the listener sees an empty strip
     * where the controls were and nothing in it responds to touch (no stray play/skip/shuffle);
     * one tap on the chevron brings the controls back in exactly the same place.
     *
     * TA3 (semantics): preserves INV-IV-4a (the standalone collapsed state is pixel-, semantics-
     * and gesture-identical off the verse), the PL-14 pointer-swallow of the collapsed transport
     * Box, `registry` L2 zone figure `2·spacerXs + playButtonSize` (§4.5.2 Compact-Short
     * 69.6dp), and Immersive Collapse's "the chevron is the sole write site" (`setPlayerLevel`).
     * Does NOT attest: any verse, any gutter control, the 300ms fade curve, any other density, the
     * entry chevron's breath (the test rule cancels infinite animations) or its pixels.
     * NOT RUN as of this amendment: it compiles, and re-witnesses the zone when an emulator run is ordered.
     */
    @Test
    fun compactShort_collapsedZone_swallowsAndChevronRestores() = standaloneCellRoundTrip(compactShort)

    /**
     * TA1 (what tested): the real standalone [NowPlayingScreen] on the Regular 390x844 cell, collapsed:
     * a touch on the entry chevron ("Enter immersive view") sets the level to LUMINOUS while the derived
     * collapse flag stays set; the same chevron is then labelled "Leave immersive view" and a touch on it
     * returns the level to COLLAPSED, with the entry label back and the transport zone `disabled()` again.
     * TA2 (user-observable): the glowing chevron above the seekbar opens the immersive view and the
     * same chevron closes it, landing on the collapsed player, never on the full one.
     * TA3 (semantics): Luminous Immersion L1/P1 (the entry chevron is a user event writing the level),
     * P6 (the chevron's inverse is COLLAPSED; since the Rite of the Kept Immersion, 2026-11-21, the only way down:
     * Back leaves the player and writes no level). Does NOT attest the stage's pixels, the fades, Back, or
     * any other cell. NOT RUN as of this amendment (it composes the real stage).
     */
    @Test
    fun regular_entryChevron_entersAndLeavesLuminous() {
        val vm = launch(regular, collapsed = true)
        assertEquals(PlayerLevel.COLLAPSED, vm.playerLevel.value)
        composeRule.onNodeWithContentDescription("Enter immersive view").performTouchInput { click() }
        composeRule.waitForIdle()
        assertEquals(PlayerLevel.LUMINOUS, vm.playerLevel.value)
        assertTrue("LUMINOUS keeps the derived collapse flag set", vm.isPlayerCollapsed.value)
        composeRule.onNodeWithContentDescription("Leave immersive view").performTouchInput { click() }
        composeRule.waitForIdle()
        assertEquals(PlayerLevel.COLLAPSED, vm.playerLevel.value)
        assertTrue(vm.isPlayerCollapsed.value)
        composeRule.onNodeWithContentDescription("Enter immersive view").assertExists()
        assertNotNull("the collapsed transport zone is back", disabledTransportZone())
    }

    /** TA1/TA2/TA3: as [compactShort_collapsedZone_swallowsAndChevronRestores], Compact non-deficit 320x720 (~103-108dp zone). */
    @Test
    fun compactNonDeficit_collapsedZone_swallowsAndChevronRestores() = standaloneCellRoundTrip(compactNonDeficit)

    /** TA1/TA2/TA3: as [compactShort_collapsedZone_swallowsAndChevronRestores], Regular 390x844 (126dp zone). */
    @Test
    fun regular_collapsedZone_swallowsAndChevronRestores() = standaloneCellRoundTrip(regular)

    /** TA1/TA2/TA3: as [compactShort_collapsedZone_swallowsAndChevronRestores], Large 430x932 (140dp zone). */
    @Test
    fun large_collapsedZone_swallowsAndChevronRestores() = standaloneCellRoundTrip(large)

    /** TA1/TA2/TA3: as [compactShort_collapsedZone_swallowsAndChevronRestores], tablet 1024x600 landscape (84dp zone; chevron floats top-start, Lever G). */
    @Test
    fun tablet1024_collapsedZone_swallowsAndChevronRestores() = standaloneCellRoundTrip(tablet1024)

    /** TA1/TA2/TA3: as [compactShort_collapsedZone_swallowsAndChevronRestores], tablet 1280x800 landscape (84dp zone). */
    @Test
    fun tablet1280_collapsedZone_swallowsAndChevronRestores() = standaloneCellRoundTrip(tablet1280)

    // ── Embedded pane: byte-identical whatever the shared collapse flag says (INV-RT-7) ────

    /**
     * TA1 (what tested): composes the real [NowPlayingScreen] with `embedded = true` for the
     * 560x740 pane cell, flag CLEARED; records the full unmerged semantics tree and the root
     * bitmap; sets the shared collapse flag (as the standalone instance's chevron would), waits
     * for idle past the 300ms fade, and asserts the semantics tree and every pixel of the root
     * bitmap are IDENTICAL, that no `disabled()` node sits above the Play control, that no
     * collapse chevron exists, and that a touch in the zone is not consumed.
     *
     * TA2 (user-observable): a listener who collapses the standalone player and then opens the
     * Library two-pane never sees the pane's controls vanish or go dead, and has no way to be
     * trapped (the pane has no chevron to recover with).
     *
     * TA3 (semantics): preserves INV-RT-7 (the embedded pane renders no collapse state) and the
     * Twin Naves Gate E5 FIX 1 rule (`embeddedAwareCollapsed`), which the verse's wrapper Box
     * must leave byte-identical (campaign §4.5, "never, in the embedded pane"). Does NOT
     * attest: that the pane is ever given a verse (it is not — Q7).
     */
    @Test
    fun embeddedPane_ignoresTheSharedCollapseFlag_byteIdentical() = embeddedIdentity(embeddedPane)

    /** TA1/TA2/TA3: as [embeddedPane_ignoresTheSharedCollapseFlag_byteIdentical], the squat 450x600 landscape pane. */
    @Test
    fun embeddedSquat_ignoresTheSharedCollapseFlag_byteIdentical() = embeddedIdentity(embeddedSquat)

    // ── The Player Visualizer (Rite of the Sounding Line, G2): the toggle never touches the embedded pane ──

    /**
     * TA1 (what tested): composes the real [NowPlayingScreen] with `embedded = true` for the 560x740 pane cell with the
     * Player Visualizer toggle OFF and the shared collapse flag CLEARED; records the full unmerged semantics tree and the
     * root bitmap; then turns the toggle ON AND sets the shared collapse flag, waits past the 300ms fade, and asserts the
     * semantics tree and every pixel of the root bitmap are IDENTICAL, with a vacuity guard that the view model really
     * reads the toggle as on. The existing [embeddedPane_ignoresTheSharedCollapseFlag_byteIdentical] is unchanged and is
     * the toggle-OFF witness; this is its toggle-ON sibling.
     *
     * TA2 (user-observable): a listener who has switched the Player Visualizer on and opens the Library two-pane sees the
     * pane's seekbar exactly as before: the thread is never drawn there.
     *
     * TA3 (semantics): preserves INV-RT-7 (the embedded pane byte-identical) under the new exception (f): the gate is
     * `toggle && !embedded && !luminous`, so the embedded pane always passes false. Does NOT attest the standalone
     * players' thread (the Regent's eye on the G8) or any other density. NOT RUN until an emulator run is ordered.
     */
    @Test
    fun embeddedPane_playerVisualizerOn_byteIdentical() = embeddedVisualizerIdentity(embeddedPane)

    /** TA1/TA2/TA3: as [embeddedPane_playerVisualizerOn_byteIdentical], the squat 450x600 landscape pane. */
    @Test
    fun embeddedSquat_playerVisualizerOn_byteIdentical() = embeddedVisualizerIdentity(embeddedSquat)

    /**
     * TA1 (what tested): composes the real standalone [NowPlayingScreen] (Regular 390x844), NORMAL level, toggle OFF;
     * records the unmerged semantics tree (every node's description, text, disabled flag and bounds); turns the toggle
     * ON and asserts the tree is IDENTICAL (the Player Visualizer band, drawn behind the content, carries no semantics, pointer node or
     * layout of its own, and no bound, touch area or timestamp moves), then repeats at COLLAPSED. The band's own pixels are NOT compared (they
     * are the feature).
     *
     * TA2 (user-observable): switching the Player Visualizer on draws the band behind the content and changes nothing else: no
     * control, label, touch area or position moves.
     *
     * TA3 (semantics): L4 (one band behind the content: no semantics, no pointer node, no layout change) and L1's "no layout change".
     * Does NOT attest the pixels, the live feed (no engine is bound: the band is at rest here) or LUMINOUS (the forcer
     * is pinned by `PlayerVisualizerWiringStructureTest`). NON-VACUITY: it cannot be shown by pixels at rest (the band
     * draws NOTHING at rest, by design, so rest is today's player pixel for pixel); that the band is
     * composed and polls with the toggle on is proved by `SoundingLineBandComposeTest` (the composed path over a modelled
     * ring). Here the vacuity guard is the read-back that the view model's toggle is on and the screen recomposed. The
     * toggle-ON phase runs with `mainClock.autoAdvance = false`: the gate's frame loop is frame-clocked and would keep
     * `waitForIdle` from ever returning; time moves by `advanceTimeByFrame`.
     */
    @Test
    fun regular_playerVisualizerOn_changesNoSemanticsOrBounds_normalAndCollapsed() {
        val vm = launch(regular, collapsed = false)
        assertEquals("toggle starts off", false, vm.playerVisualizer.value)
        val normalOff = treeDump()
        // The toggle-ON phase: the live loop is frame-clocked, so idle never comes; step the clock by hand.
        composeRule.mainClock.autoAdvance = false
        setPlayerVisualizer(vm, true)
        composeRule.mainClock.advanceTimeBy(100)
        assertEquals("normal: tree identical with the toggle on", normalOff, treeDump())

        setPlayerVisualizer(vm, false)
        composeRule.mainClock.advanceTimeBy(100)
        vm.setPlayerLevel(PlayerLevel.COLLAPSED)
        composeRule.mainClock.advanceTimeBy(600)
        val collapsedOff = treeDump()
        setPlayerVisualizer(vm, true)
        composeRule.mainClock.advanceTimeBy(100)
        assertEquals("collapsed: tree identical with the toggle on", collapsedOff, treeDump())
        composeRule.mainClock.autoAdvance = true
    }

    // ── Drivers ──────────────────────────────────────────────────────────────────────────────

    private fun standaloneCellRoundTrip(cell: Cell) {
        val vm = launch(cell, collapsed = true)
        val density = composeRule.density

        // Vacuity guard: the host box really is the cell's canvas, at the origin.
        val host = hostBounds
        assertEquals("${cell.name}: canvas width", cell.widthDp.toFloat(), host.width / density.density, 0.5f)
        assertEquals("${cell.name}: canvas height", cell.canvasHeightDp.toFloat(), host.height / density.density, 0.5f)
        assertEquals("${cell.name}: canvas at origin", Offset.Zero, host.topLeft)

        // ── Collapsed: the zone ──
        val zoneNode = disabledTransportZone()
        assertNotNull("${cell.name}: collapsed transport Box (disabled() ancestor of Play) must exist", zoneNode)
        val zone = zoneNode!!.boundsInRoot
        val widthDp = zone.width / density.density
        val heightDp = zone.height / density.density
        val bottomGapDp = (host.bottom - zone.bottom) / density.density
        val leftDp = zone.left / density.density
        val labels = descendantLabels(zoneNode)
        Log.i(TAG, "${cell.name}: collapsed zone w=$widthDp h=$heightDp left=$leftDp bottomGap=$bottomGapDp labels=$labels zone=$zone")

        assertEquals("${cell.name}: zone spans the content width (§4.5.2 Content W)", cell.contentWidthDp.toFloat(), widthDp, 0.5f)
        assertEquals("${cell.name}: zone left edge = the Column's horizontal padding", cell.gutterDp.toFloat(), leftDp, 0.5f)
        assertEquals("${cell.name}: zone height = 2·spacerXs + playButtonSize (§4.5.2)", cell.zoneHeightDp, heightDp, 0.5f)
        assertEquals("${cell.name}: zone bottom gap = the Column's 16dp vertical padding", BOTTOM_GAP_DP, bottomGapDp, 0.5f)
        assertEquals(
            "${cell.name}: the zone carries exactly the five transport controls",
            listOf("Shuffle", "Previous", "Play", "Next", "Repeat"),
            labels.filter { it in TRANSPORT_LABELS }.distinct().sortedBy { TRANSPORT_LABELS.indexOf(it) },
        )

        // ── Collapsed: the entry chevron (Luminous Immersion G3): one node, outside the zone ──
        val entryNodes = composeRule.onAllEntryChevrons()
        assertEquals("${cell.name}: exactly one entry chevron while collapsed", 1, entryNodes.size)
        assertEquals("${cell.name}: it is the entering one", listOf("Enter immersive view"), entryNodes.flatMap { descendantLabels(it) })
        val entryBounds = entryNodes[0].boundsInRoot
        assertFalse("${cell.name}: the entry chevron does not intersect the transport zone", entryBounds.overlaps(zone))
        assertTrue("${cell.name}: the entry chevron sits in its own band above the zone (bottom ${entryBounds.bottom} <= zone top ${zone.top})", entryBounds.bottom <= zone.top + 0.5f)
        assertTrue("${cell.name}: the entry chevron glyph fits its 48dp band (${entryBounds.height / density.density}dp)", entryBounds.height / density.density <= 49f)
        if (cell.orientation == VoxOrientation.Portrait) {
            assertEquals("${cell.name}: the entry chevron is centred above the seekbar", host.center.x, entryBounds.center.x, density.density)
        }

        // ── Collapsed: what the listener sees (the strip is empty) ──
        val collapsedPeak = peakChannel(zone)
        Log.i(TAG, "${cell.name}: collapsed zone peak channel=$collapsedPeak")
        assertTrue("${cell.name}: collapsed zone shows no control glyph (peak channel $collapsedPeak <= $DARK_MAX)", collapsedPeak <= DARK_MAX)

        // ── Collapsed: what the listener feels (nothing in the zone responds) ──
        downs.clear()
        val collapsedPlay = playBounds()
        val playCentre = collapsedPlay.center
        val probes = listOf(
            "centre" to zone.center,
            "top-left" to Offset(zone.left + 2f, zone.top + 2f),
            "top-right" to Offset(zone.right - 2f, zone.top + 2f),
            "bottom-left" to Offset(zone.left + 2f, zone.bottom - 2f),
            "bottom-right" to Offset(zone.right - 2f, zone.bottom - 2f),
            "play" to playCentre,
        )
        for ((where, at) in probes) tap(at)
        Log.i(TAG, "${cell.name}: collapsed downs=$downs")
        assertEquals("${cell.name}: every probe produced a down at the observer", probes.size, downs.size)
        probes.forEachIndexed { i, (where, _) ->
            assertTrue("${cell.name}: collapsed tap at $where must arrive consumed (swallowed)", downs[i].consumed)
        }
        assertTrue("${cell.name}: shared collapse flag unmoved by taps in the zone", vm.isPlayerCollapsed.value)

        // Informational only (not asserted — the strip above belongs to the slider's own rules).
        downs.clear()
        tap(Offset(zone.center.x, zone.top - 2f))
        Log.i(TAG, "${cell.name}: INFO tap 2px above zone consumed=${downs.firstOrNull()?.consumed}")

        // ── The chevron restores ──
        composeRule.onNodeWithContentDescription("Expand transport controls").performTouchInput { click() }
        composeRule.waitForIdle()
        assertFalse("${cell.name}: chevron tap cleared the shared collapse flag", vm.isPlayerCollapsed.value)
        assertNull("${cell.name}: restored — no disabled() transport Box remains", disabledTransportZone())
        composeRule.onNodeWithContentDescription("Collapse transport controls").assertExists() // relabelled
        assertTrue("${cell.name}: restored — the entry chevron is gone", composeRule.onAllEntryChevrons().isEmpty())

        // ── Restored: same place, now lit and live ──
        val restoredPlay = playBounds()
        Log.i(TAG, "${cell.name}: restored play=$restoredPlay collapsed play=$collapsedPlay")
        assertEquals("${cell.name}: Play control did not move on restore", collapsedPlay, restoredPlay)
        val restoredPeak = peakChannel(zone)
        Log.i(TAG, "${cell.name}: restored zone peak channel=$restoredPeak")
        assertTrue("${cell.name}: restored zone shows the control glyphs (peak channel $restoredPeak >= $LIT_MIN)", restoredPeak >= LIT_MIN)
        downs.clear()
        tap(Offset(zone.left + 2f, zone.bottom - 3f))
        assertEquals(1, downs.size)
        assertFalse("${cell.name}: restored zone does not swallow", downs[0].consumed)
    }

    private fun embeddedIdentity(cell: Cell) {
        val vm = launch(cell, collapsed = false)
        val density = composeRule.density

        assertEquals("${cell.name}: canvas width", cell.widthDp.toFloat(), hostBounds.width / density.density, 0.5f)
        assertEquals("${cell.name}: canvas height", cell.canvasHeightDp.toFloat(), hostBounds.height / density.density, 0.5f)
        val treeOff = treeDump()
        val pixelsOff = rootPixels()
        val playOff = playBounds()
        Log.i(TAG, "${cell.name}: embedded flag-off nodes=${treeOff.lines().size} play=$playOff")

        vm.setPlayerLevel(PlayerLevel.COLLAPSED)
        composeRule.waitForIdle()
        composeRule.mainClock.advanceTimeBy(600) // well past the 300ms transport fade, in case autoAdvance is off
        composeRule.waitForIdle()
        assertTrue(vm.isPlayerCollapsed.value)

        val treeOn = treeDump()
        val pixelsOn = rootPixels()
        assertEquals("${cell.name}: embedded semantics tree identical under the shared flag", treeOff, treeOn)
        assertNull("${cell.name}: embedded — no disabled() ancestor above Play", disabledTransportZone())
        assertEquals("${cell.name}: embedded Play control did not move", playOff, playBounds())
        val embeddedPlayPeak = peakChannel(playOff)
        assertTrue(
            "${cell.name}: embedded Play glyph is DRAWN while the flag is set (peak channel $embeddedPlayPeak >= $LIT_MIN)",
            embeddedPlayPeak >= LIT_MIN,
        )
        assertTrue(
            "${cell.name}: embedded pane shows no collapse chevron",
            composeRule.onAllChevrons().isEmpty(),
        )
        assertTrue(
            "${cell.name}: embedded pane shows no entry chevron, flag set or not",
            composeRule.onAllEntryChevrons().isEmpty(),
        )
        assertTrue("${cell.name}: embedded root bitmap size", pixelsOff.size == pixelsOn.size)
        val diff = pixelsOff.indices.count { pixelsOff[it] != pixelsOn[it] }
        Log.i(TAG, "${cell.name}: embedded differing pixels=$diff of ${pixelsOff.size}")
        assertEquals("${cell.name}: embedded root bitmap byte-identical under the shared flag", 0, diff)

        downs.clear()
        tap(Offset(2f, hostBounds.bottom - BOTTOM_GAP_DP * density.density - 3f))
        assertEquals(1, downs.size)
        assertFalse("${cell.name}: embedded zone never swallows, flag set or not", downs[0].consumed)
    }

    private fun embeddedVisualizerIdentity(cell: Cell) {
        val vm = launch(cell, collapsed = false)
        assertEquals("${cell.name}: toggle starts off", false, vm.playerVisualizer.value)
        val treeOff = treeDump()
        val pixelsOff = rootPixels()
        val playOff = playBounds()

        setPlayerVisualizer(vm, true)
        vm.setPlayerLevel(PlayerLevel.COLLAPSED)
        composeRule.waitForIdle()
        composeRule.mainClock.advanceTimeBy(600)
        composeRule.waitForIdle()
        assertTrue("${cell.name}: vacuity: the screen's view model reads the toggle as on", vm.playerVisualizer.value)
        assertTrue("${cell.name}: vacuity: the shared collapse flag is set", vm.isPlayerCollapsed.value)

        assertEquals("${cell.name}: embedded semantics tree identical with the toggle on", treeOff, treeDump())
        assertEquals("${cell.name}: embedded Play control did not move", playOff, playBounds())
        val pixelsOn = rootPixels()
        assertEquals("${cell.name}: embedded root bitmap size", pixelsOff.size, pixelsOn.size)
        val diff = pixelsOff.indices.count { pixelsOff[it] != pixelsOn[it] }
        Log.i(TAG, "${cell.name}: embedded toggle-on differing pixels=$diff of ${pixelsOff.size}")
        assertEquals("${cell.name}: embedded root bitmap byte-identical with the toggle on", 0, diff)
    }

    /**
     * Turns the Player Visualizer toggle on or off on an UNBOUND view model (no store: its public setter is a no-op
     * here), by writing the private `_playerVisualizer` StateFlow the screen reads; guarded by a read-back through the
     * public StateFlow so a renamed field fails loudly rather than silently testing nothing.
     */
    @Suppress("UNCHECKED_CAST")
    private fun setPlayerVisualizer(vm: PlaybackViewModel, on: Boolean) {
        val field = PlaybackViewModel::class.java.getDeclaredField("_playerVisualizer")
        field.isAccessible = true
        (field.get(vm) as kotlinx.coroutines.flow.MutableStateFlow<Boolean>).value = on
        assertEquals("the toggle took", on, vm.playerVisualizer.value)
    }

    // ── Harness ──────────────────────────────────────────────────────────────────────────────

    private fun launch(cell: Cell, collapsed: Boolean): PlaybackViewModel {
        val vm = composeRule.runOnUiThread { PlaybackViewModel() }
        vm.setPlayerLevel(if (collapsed) PlayerLevel.COLLAPSED else PlayerLevel.NORMAL)
        downs.clear()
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
                        NowPlayingScreen(viewModel = vm, embedded = cell.embedded)
                    }
                }
            }
        }
        composeRule.waitForIdle()
        return vm
    }

    private fun tap(at: Offset) {
        composeRule.onRoot().performTouchInput { down(at); up() }
        composeRule.waitForIdle()
    }

    /** The `disabled()` semantics ancestor of the Play control, or null when none exists. */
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

    private fun treeDump(): String {
        val sb = StringBuilder()
        fun walk(n: SemanticsNode, depth: Int) {
            val cd = n.config.getOrNull(SemanticsProperties.ContentDescription)
            val tx = n.config.getOrNull(SemanticsProperties.Text)
            val dis = n.config.getOrNull(SemanticsProperties.Disabled) != null
            val b = n.boundsInRoot
            sb.append("  ".repeat(depth)).append("cd=$cd text=$tx disabled=$dis ")
                .append("[${b.left},${b.top},${b.right},${b.bottom}]\n")
            n.children.forEach { walk(it, depth + 1) }
        }
        walk(composeRule.onRoot(useUnmergedTree = true).fetchSemanticsNode(), 0)
        return sb.toString()
    }

    private fun rootPixels(): IntArray {
        val bmp: Bitmap = composeRule.onRoot().captureToImage().asAndroidBitmap()
        val px = IntArray(bmp.width * bmp.height)
        bmp.getPixels(px, 0, bmp.width, 0, 0, bmp.width, bmp.height)
        return px
    }

    /** The brightest single colour channel over the pixels of [region] (0..255). */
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
            val r = (p shr 16) and 0xFF
            val g = (p shr 8) and 0xFF
            val b = p and 0xFF
            peak = maxOf(peak, r, g, b)
        }
        return peak
    }

    private fun androidx.compose.ui.test.junit4.ComposeContentTestRule.onAllNodesWithPlay(): List<SemanticsNode> =
        (onAllNodesWithContentDescriptionAny("Play", "Pause"))

    private fun androidx.compose.ui.test.junit4.ComposeContentTestRule.onAllNodesWithContentDescriptionAny(
        vararg labels: String,
    ): List<SemanticsNode> =
        labels.flatMap {
            onAllNodesWithContentDescription(it, useUnmergedTree = true).fetchSemanticsNodes()
        }

    private fun androidx.compose.ui.test.junit4.ComposeContentTestRule.onAllChevrons(): List<SemanticsNode> =
        listOf("Expand transport controls", "Collapse transport controls").flatMap {
            onAllNodesWithContentDescription(it, useUnmergedTree = true).fetchSemanticsNodes()
        }

    private fun androidx.compose.ui.test.junit4.ComposeContentTestRule.onAllEntryChevrons(): List<SemanticsNode> =
        listOf("Enter immersive view", "Leave immersive view").flatMap {
            onAllNodesWithContentDescription(it, useUnmergedTree = true).fetchSemanticsNodes()
        }

    private companion object {
        const val TAG = "ZoneBaseline"

        /** Derived 3-button phone chrome (§4.5.2 table): 24 + 1 + 80 + 48. */
        const val PHONE_CHROME_DP = 153

        /** Device-measured 3-button tablet chrome (`TABLET_CHROME_3BUTTON_DP`): 24 + 1 + 80 + 56. */
        const val TABLET_CHROME_DP = 161

        /** Measured on `VoxTablet` for the 320x720 window (canvas 567): 2·6 + 96 — the top of §4.5.2's "~103-108dp". */
        const val COMPACT_NON_DEFICIT_ZONE_DP = 108f

        /** The Column's fixed vertical edge padding below the zone (`NowPlayingScreen`, "vertical = 16.dp"). */
        const val BOTTOM_GAP_DP = 16f

        /**
         * The strip is "empty" when no colour channel exceeds this. The ambient substrate with no
         * artwork is a dim wash (measured peak 31-45 across the cells); the controls' white
         * glyphs peak at 242 — so 100 separates "no controls drawn" from "controls drawn".
         */
        const val DARK_MAX = 100

        /** The strip is "lit" when some colour channel reaches this (the controls' glyphs measure 242). */
        const val LIT_MIN = 200

        val TRANSPORT_LABELS = listOf("Shuffle", "Previous", "Play", "Next", "Repeat")
    }
}
