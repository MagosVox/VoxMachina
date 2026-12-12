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

package com.voxmachinaaudio.player

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Scaffold
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.click
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.PaddingValues
import com.voxmachinaaudio.player.ui.navigation.NavTab
import com.voxmachinaaudio.player.ui.navigation.ShellOverlay
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Rite of the Luminous Immersion R40, proved behaviourally: real [VoxBottomBar] inside a Material3 Scaffold shaped like
 * MainActivity's. The host takes the per-child padding form of the Rite of the Kept Immersion (1b(a)): the bar in
 * `bottomBar`; an outer content Box padded by `innerPadding` with its bottom 0 ALWAYS; inside it, standing for the
 * Now Playing child of the shell crossfade, one `fillMaxSize` Box padded at the bottom by 0 while reaching, else by
 * `innerPadding`'s bottom. The bar's slot is wrapped in a tagged Box so its footprint is measured directly. Taps are
 * root touch coordinates, so the proof is about hit-testing, not semantics lookup.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class LuminousBarReachComposeTest {

    @get:Rule
    val rule = createComposeRule()

    private val tabTaps = mutableListOf<NavTab>()
    private val shellTaps = mutableListOf<ShellOverlay>()
    private var playTaps = 0
    private var contentTaps = 0
    private var barFootprintPx = 0

    @Composable
    private fun Host(inert: Boolean, collapsed: Boolean, reaching: Boolean) {
        Scaffold(
            modifier = Modifier.fillMaxSize(),
            bottomBar = {
                Box(Modifier.testTag("bar")) {
                    VoxBottomBar(
                        currentTab = NavTab.Library,
                        shellOverlay = ShellOverlay.NowPlaying,
                        isPlayerCollapsed = collapsed,
                        onTabTap = { tabTaps += it },
                        onShellTap = { shellTaps += it },
                        inert = inert,
                    )
                }
            },
        ) { innerPadding ->
            val dir = LocalLayoutDirection.current
            val density = androidx.compose.ui.platform.LocalDensity.current
            barFootprintPx = with(density) { innerPadding.calculateBottomPadding().roundToPx() }
            // MainActivity's own rule (Kept Immersion 1b(a)): the outer Box never takes the bottom padding; the child does,
            // unless it is the Now Playing child while reaching.
            Box(
                Modifier.padding(
                    PaddingValues.Absolute(
                        left = innerPadding.calculateLeftPadding(dir),
                        top = innerPadding.calculateTopPadding(),
                        right = innerPadding.calculateRightPadding(dir),
                        bottom = 0.dp,
                    ),
                ),
            ) {
                Box(Modifier.fillMaxSize().padding(bottom = if (reaching) 0.dp else innerPadding.calculateBottomPadding())) {
                    Box(
                        Modifier.fillMaxSize().background(Color.DarkGray).clickable { contentTaps++ }.testTag("content"),
                    )
                    // The descended transport: bottom-centred, inside its parent's bounds, 40 dp tall, centred over the
                    // bar's middle (NowPlaying) item.
                    Box(
                        Modifier.align(Alignment.BottomCenter).size(80.dp, 40.dp).background(Color.Red)
                            .clickable { playTaps++ }.testTag("play"),
                    )
                }
            }
        }
    }

    /** The bar slot's measured height, px (the footprint the content and the tab beneath are laid out against). */
    private fun barHeightPx(): Int = rule.onNodeWithTag("bar").fetchSemanticsNode().size.height

    /**
     * True while the live bar's items are composed (the inert spacer composes none). The labels are uppercase caps
     * ("LIBRARY") and the selected one is flanked, so the probe is the tab's plain name, which the bar keeps as the
     * content description (TalkBack reads "Library") whatever the label shows.
     */
    private fun liveBarComposed(): Boolean =
        rule.onAllNodesWithContentDescription("Library", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()

    private fun tapRoot(xFrac: Float, yFromBottomPx: Float) {
        rule.onRoot().performTouchInput { click(Offset(width * xFrac, height - yFromBottomPx)) }
        rule.waitForIdle()
    }

    @Test
    fun luminous_playButtonInOldFootprintFires_andBarZoneFiresNothing() {
        rule.setContent { Host(inert = true, collapsed = true, reaching = true) }
        rule.waitForIdle()
        assertTrue("bar slot must have measured a real footprint", barFootprintPx > 20)

        // Centre of the play target, 20 dp-ish above the bottom edge: inside the old bar footprint.
        tapRoot(0.5f, 10f)
        assertEquals(1, playTaps)
        assertTrue("nav fired through the inert bar", tabTaps.isEmpty() && shellTaps.isEmpty())

        // Far-left of the footprint (where the Library item sat): bar fires nothing, play is not hit.
        tapRoot(0.1f, barFootprintPx / 2f)
        assertTrue("bar zone fired nav", tabTaps.isEmpty() && shellTaps.isEmpty())
        assertEquals(1, playTaps)
        // The content beneath it, reaching under the bar, receives that tap (the bar is not swallowing).
        assertEquals(1, contentTaps)
    }

    @Test
    fun collapsed_swallowHolds_noNavFires_contentDoesNotReceive() {
        rule.setContent { Host(inert = false, collapsed = true, reaching = false) }
        rule.waitForIdle()
        assertTrue(barFootprintPx > 20)
        tapRoot(0.1f, barFootprintPx / 2f)
        tapRoot(0.5f, barFootprintPx / 2f)
        assertTrue("collapsed bar fired nav", tabTaps.isEmpty() && shellTaps.isEmpty())
        assertEquals(0, contentTaps)
        assertEquals(0, playTaps)
    }

    @Test
    fun normal_control_navItemTapFires_provingTheHarnessHitTestsTheBar() {
        rule.setContent { Host(inert = false, collapsed = false, reaching = false) }
        rule.waitForIdle()
        assertTrue(barFootprintPx > 20)
        tapRoot(0.1f, barFootprintPx / 2f)
        assertEquals(listOf(NavTab.Library), tabTaps)
        tapRoot(0.5f, barFootprintPx / 2f)
        assertEquals(listOf<ShellOverlay>(ShellOverlay.NowPlaying), shellTaps)
        assertEquals(0, contentTaps)
    }

    @Test
    fun luminous_firstMeasureThenSettles_spacerReplacesLiveBar() {
        // inert from the very first composition: the live bar stands until its first measurement (barBodyPx == 0),
        // then the spacer replaces it. After idle the zone must be inert and the footprint height unchanged.
        rule.mainClock.autoAdvance = false
        rule.setContent { Host(inert = true, collapsed = true, reaching = true) }
        rule.mainClock.advanceTimeByFrame()
        val firstFrameFootprint = barFootprintPx
        rule.mainClock.autoAdvance = true
        rule.waitForIdle()
        assertTrue(firstFrameFootprint > 0)
        assertEquals("footprint must not change across the swap", firstFrameFootprint, barFootprintPx)
        tapRoot(0.1f, barFootprintPx / 2f)
        assertTrue("settled bar fired nav", tabTaps.isEmpty() && shellTaps.isEmpty())
    }

    /**
     * TA1 (what tested): the host is composed live (inert = false, collapsed = false, not reaching); a control tap at the
     *   Library item fires `NavTab.Library` (the harness hits the live bar), and the bar slot's height is recorded. Then,
     *   on one snapshot, it is driven to the entry from a tab (inert = true, collapsed = true, reaching, overlay Now
     *   Playing) with the main clock paused. ~150 ms in (mid-fade): the bar slot's height is the recorded one, the live
     *   bar's items are still composed (its "Library" content-description node exists), and a tap at the Library item fires no tab or shell
     *   callback AND reaches no content beneath (the live bar's COLLAPSED swallow takes it). After the fade settles
     *   (> 300 ms): the height is still the recorded one, the items are gone (the inert spacer stands), and the same tap
     *   reaches the content beneath and fires no tab.
     * TA2 (user-observable): on a return to the immersive view from a tab, the bar fades out with the crossfade instead
     *   of vanishing in one frame; the bar's footprint (the bottom space the Scaffold lays its content against) is the
     *   same before, during and after the fade and the swap, so nothing padded by it moves; a tap where a tab sat during
     *   the fade presses nothing (as on the collapsed player); once the fade ends a tap there reaches the immersive
     *   view. That the shell's tab fading out beneath keeps its place is NOT shown here (this host has no tab beneath);
     *   it rests on the structure pin `LuminousBottomReachStructureTest.host_reachesUnderTheBarOnlyWhileReaching_…`.
     * TA3 (semantics): R40 as amended by the Rite of the Kept Immersion 1b(b) (PF-1, the Regent 2026-11-21, "Fix it in
     *   the build"; "Nothing else user-facing changes. Everything seamless."): the inert spacer waits for the bar's fade;
     *   during it the swallow is the existing `hideForCollapse` node (COLLAPSED parity, no new pointer node). The
     *   expected outcomes come from the campaign document, Build 1b. NOT covered: the real shell's crossfade and the tab
     *   beneath it (this host has no `AnimatedContent`; in the shell the overlay flips None -> NowPlaying while the
     *   collapse flag is already set, here `collapsed` flips with `inert`: the same `hideForCollapse` edge on the same
     *   frame); the drawn alpha of the fade (pixels, the Regent's eye, item 5); the exact 300 ms curve; the exit direction
     *   (spacer -> live bar, on a player close or the chevron down from LUMINOUS); a reversal mid-fade (the entry
     *   undone before the 300 ms end).
     */
    @Test
    fun entryFromATab_barFadesThenSpacerStands_footprintUnchanged_noTabFires() {
        var inert by mutableStateOf(false)
        var collapsed by mutableStateOf(false)
        var reaching by mutableStateOf(false)
        rule.setContent { Host(inert = inert, collapsed = collapsed, reaching = reaching) }
        rule.waitForIdle()
        val footprint = barHeightPx()
        assertTrue("bar slot must have measured a real footprint", footprint > 20)
        assertEquals("the tagged slot is the Scaffold's own footprint", barFootprintPx, footprint)
        tapRoot(0.1f, footprint / 2f)
        assertEquals("control: the live bar is hit at the Library item", listOf(NavTab.Library), tabTaps)
        tabTaps.clear()
        assertEquals(0, contentTaps)

        rule.mainClock.autoAdvance = false
        Snapshot.withMutableSnapshot {
            inert = true
            collapsed = true
            reaching = true
        }
        rule.mainClock.advanceTimeBy(150)
        assertEquals("mid-fade: the footprint is unchanged", footprint, barHeightPx())
        assertTrue("mid-fade: the live bar is still drawn (the spacer waits for the fade)", liveBarComposed())
        tapRoot(0.1f, footprint / 2f)
        assertTrue("mid-fade: a tap in the bar fires no tab", tabTaps.isEmpty() && shellTaps.isEmpty())
        assertEquals("mid-fade: the fading bar swallows the tap (COLLAPSED parity)", 0, contentTaps)

        rule.mainClock.autoAdvance = true
        rule.mainClock.advanceTimeBy(400)
        rule.waitForIdle()
        assertEquals("settled: the footprint is unchanged across the swap", footprint, barHeightPx())
        assertEquals(footprint, barFootprintPx)
        assertFalse("settled: the spacer stands (no bar items)", liveBarComposed())
        tapRoot(0.1f, footprint / 2f)
        assertTrue("settled: no tab fires", tabTaps.isEmpty() && shellTaps.isEmpty())
        assertEquals("settled: the tap reaches the immersive content beneath", 1, contentTaps)
        assertEquals(0, playTaps)
    }
}
