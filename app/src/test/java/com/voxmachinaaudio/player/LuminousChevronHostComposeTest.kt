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
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import com.voxmachinaaudio.player.ui.components.LuminousChevron
import com.voxmachinaaudio.player.ui.components.ChevronBelowSeekbar
import com.voxmachinaaudio.player.ui.components.floatBelowContentInHost
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.math.roundToInt

/**
 * Rite of the Luminous Immersion R43, proved behaviourally: the REAL [LuminousChevron] placed by the REAL
 * [floatBelowContentInHost] (no production change; both are `internal`, reachable from the test source set), in a host
 * shaped like NowPlayingScreen's: a full-size host Box holding a Column (a weighted container, a seekbar stand-in that
 * descends by the one descent value, a trailing spacer the size of the reach) and the chevron as a sibling AFTER the
 * Column. Taps are root touch coordinates, so the proof is about hit-testing and placement, not semantics lookup.
 *
 * Geometry (Robolectric's default display, 1 px = 1 dp): the container is the Column's remainder, 290 px tall from y 0; the
 * seekbar stand-in is 80 px tall just below it; the reach spacer is 100 px, which is also the full descent. The page's last
 * line ends 20 px above the container's bottom, so the 48 px chevron target hangs 28 px below the container at rest and
 * overlaps the seekbar stand-in's top zone (the R43 "seekbar keeps the overlap" case).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class LuminousChevronHostComposeTest {

    @get:Rule
    val rule = createComposeRule()

    private var chevronTaps = 0
    private var seekTaps = 0
    private var contentTaps = 0

    private val progress = mutableFloatStateOf(0f)
    private val containerTopRoot = mutableIntStateOf(0)
    private val containerHeight = mutableIntStateOf(0)
    private val hostTopRoot = mutableIntStateOf(0)

    private var chevronTopRoot = Int.MIN_VALUE
    private var seekTopRoot = Int.MIN_VALUE

    private fun descent(): Int = (REACH * progress.floatValue).roundToInt()

    @Composable
    private fun Chevron(modifier: Modifier) {
        LuminousChevron(
            inverted = false,
            interactive = true,
            onClick = { chevronTaps++ },
            modifier = modifier.onGloballyPositioned { chevronTopRoot = it.positionInRoot().y.roundToInt() },
        )
    }

    @Composable
    private fun Host(chevronInContainer: Boolean, containerClips: Boolean = false, below: Boolean = false, belowMeasured: Boolean = true) {
        Box(Modifier.fillMaxSize().onPlaced { hostTopRoot.intValue = it.positionInRoot().y.roundToInt() }) {
            Column(Modifier.fillMaxSize()) {
                Box(
                    Modifier.fillMaxWidth().weight(1f).onPlaced {
                        containerTopRoot.intValue = it.positionInRoot().y.roundToInt()
                        containerHeight.intValue = it.size.height
                    }
                        // Compose bounds a child's touches to its parent only where the parent CLIPS (a layer clip bounds the
                        // hit test; a plain Box, or a pointer-input parent, does not: measured, see the control below).
                        .then(if (containerClips) Modifier.clipToBounds() else Modifier),
                ) {
                    Box(Modifier.fillMaxSize().background(Color.DarkGray).clickable { contentTaps++ })
                    // The pre-R43 placement, as a CONTROL: the chevron inside the container, offset by the descent.
                    if (chevronInContainer) {
                        Chevron(Modifier.align(Alignment.BottomCenter).offset { IntOffset(0, descent()) })
                    }
                }
                Box(
                    Modifier.fillMaxWidth().height(SEEK_H.dp)
                        .offset { IntOffset(0, descent()) }
                        .onGloballyPositioned { seekTopRoot = it.positionInRoot().y.roundToInt() }
                        .background(Color.Blue)
                        .clickable { seekTaps++ },
                )
                Spacer(Modifier.height(REACH.dp))
            }
            if (!chevronInContainer) {
                Chevron(
                    Modifier.floatBelowContentInHost(
                        containerTopPx = { containerTopRoot.intValue - hostTopRoot.intValue },
                        containerHeightPx = { containerHeight.intValue },
                        contentBottomPx = { containerHeight.intValue - LAST_LINE_ABOVE_BOTTOM },
                        descentPx = { descent() },
                        // R70b: the landscape-shaped canvas's anchor, one value (null until both are measured: the R38 anchor stands). Both
                        // lambdas are LIVE, descent included (the host adds none): the scrubber's bottom, and the transport row's top with
                        // the R72 drop (stand-ins with fixed rest figures).
                        below = if (below && belowMeasured) {
                            ChevronBelowSeekbar(
                                topPx = { SEEK_REST_TOP + SCRUBBER_H + descent() - hostTopRoot.intValue },
                                limitPx = { TRANSPORT_REST_TOP + descent() + (DROP * progress.floatValue).roundToInt() - hostTopRoot.intValue },
                            )
                        } else null,
                    ),
                )
            }
        }
    }

    private fun tap(y: Int, x: Float = CENTRE_X) {
        rule.onRoot().performTouchInput { click(Offset(x, y.toFloat())) }
        rule.waitForIdle()
    }

    private fun start(p: Float, inContainer: Boolean = false, containerClips: Boolean = false, below: Boolean = false, belowMeasured: Boolean = true) {
        progress.floatValue = p
        rule.setContent { Host(inContainer, containerClips, below, belowMeasured) }
        rule.waitForIdle()
        assertEquals("the container is the Column's remainder", 290, containerHeight.intValue)
    }

    private fun assertTaps(chevron: Int, seek: Int, content: Int, why: String) {
        assertEquals("$why: chevron", chevron, chevronTaps)
        assertEquals("$why: seekbar", seek, seekTaps)
        assertEquals("$why: content", content, contentTaps)
    }

    @Test
    fun control_blankContentTapReachesContent_andTheChevronTargetIsWhereTheRuleSaysAtRest() {
        start(0f)
        assertEquals("R38 anchor at rest: the lower of the page's last line (270) and the container's bottom minus 48 (242)", 270, chevronTopRoot)
        assertEquals(290, seekTopRoot)
        tap(100, x = 20f)
        assertTaps(chevron = 0, seek = 0, content = 1, why = "the harness hit-tests content")
        tap(280)
        assertTaps(chevron = 1, seek = 0, content = 1, why = "the harness hit-tests the chevron")
        tap(330)
        assertTaps(chevron = 1, seek = 1, content = 1, why = "the harness hit-tests the seekbar stand-in")
    }

    // R68 B6: the target's touch region ends at the descended seekbar's top (container bottom + descent) at EVERY descent, so
    // its live part is the same 20 px (the page's last line to the container's bottom) however far it has descended, and below
    // that the seekbar owns the touch: a scrub that starts at the seekbar's edge stays a scrub.
    @Test
    fun luminous_descended_theLivePartFiresTheChevron_theRestBelongsToTheSeekbar() {
        start(1f, containerClips = true)   // the stricter parent: its touch bounds end at 290
        assertEquals(100, descent())
        assertEquals("descended by the full reach", 370, chevronTopRoot)
        assertEquals("the seekbar descended with it", 390, seekTopRoot)
        tap(chevronTopRoot + 10)
        assertTaps(chevron = 1, seek = 0, content = 0, why = "descended, live part")
        tap(chevronTopRoot + 19)
        assertTaps(chevron = 2, seek = 0, content = 0, why = "descended, last live pixel")
        tap(chevronTopRoot + 24)
        assertTaps(chevron = 2, seek = 1, content = 0, why = "descended centre: the seekbar's edge stays a scrub")
        tap(chevronTopRoot + 80)
        assertTaps(chevron = 2, seek = 2, content = 0, why = "below the target")
    }

    @Test
    fun luminous_descendedLivePartFiresTheChevron_underAPlainContainerToo() {
        start(1f)
        tap(chevronTopRoot + 10)
        assertTaps(chevron = 1, seek = 0, content = 0, why = "plain container parent")
    }

    @Test
    fun luminous_midDescent_theLivePartEndsAtTheSeekbarsTop() {
        start(0.5f)
        assertEquals(50, descent())
        assertEquals(320, chevronTopRoot)
        tap(chevronTopRoot + 10)   // 330: live (320..340)
        assertTaps(chevron = 1, seek = 0, content = 0, why = "mid-descent, live part")
        tap(chevronTopRoot + 30)   // 350: the seekbar stand-in's span (it starts at 340)
        assertTaps(chevron = 1, seek = 1, content = 0, why = "mid-descent, past the seekbar's top")
    }

    @Test
    fun collapsed_tapInTheOverlapZoneBelowTheContainer_goesToTheSeekbar_notTheChevron() {
        start(0f)
        // 290..318 is the chevron's drawn overhang below the container; the seekbar stand-in's top zone is placed there.
        tap(300)
        assertTaps(chevron = 0, seek = 1, content = 0, why = "overlap zone, mid")
        tap(317)
        assertTaps(chevron = 0, seek = 2, content = 0, why = "overlap zone, last pixel of the target")
        tap(291)
        assertTaps(chevron = 0, seek = 3, content = 0, why = "overlap zone, first pixel below the container")
    }

    @Test
    fun collapsed_tapInTheInContainerPartOfTheTarget_firesTheChevron() {
        start(0f)
        tap(275)
        assertTaps(chevron = 1, seek = 0, content = 0, why = "in-container part, top")
        tap(288)
        assertTaps(chevron = 2, seek = 0, content = 0, why = "in-container part, last pixel")
        // Above the target's top (270) the page's content is not covered.
        tap(265)
        assertTaps(chevron = 2, seek = 0, content = 1, why = "above the target")
    }

    @Test
    fun theChevronsOffsetEqualsTheSeekbars_atProgress0_half_and1() {
        start(0f)
        val chevron0 = chevronTopRoot
        val seek0 = seekTopRoot
        for (p in floatArrayOf(0f, 0.5f, 1f)) {
            progress.floatValue = p
            rule.waitForIdle()
            val d = (REACH * p).roundToInt()
            assertEquals("seekbar descent at $p", d, seekTopRoot - seek0)
            assertEquals("chevron descent at $p", d, chevronTopRoot - chevron0)
            assertEquals("the chevron keeps its place against the seekbar at $p (the 20 px overlap)", seekTopRoot - chevronTopRoot, seek0 - chevron0)
        }
        assertEquals(listOf(0, 50, 100), listOf(0f, 0.5f, 1f).map { (REACH * it).roundToInt() })
    }

    @Test
    fun control_theOldInContainerPlacement_underAClippingParent_isDeadWhenDescended_whichIsWhatTheHostCures() {
        start(1f, inContainer = true, containerClips = true)
        // At rest the in-container chevron takes its tap (so the harness does hit-test it): progress 0.
        progress.floatValue = 0f
        rule.waitForIdle()
        tap(280)
        assertTaps(chevron = 1, seek = 0, content = 0, why = "in-container at rest")
        // Descended: its target left its parent's bounds, so Compose no longer hit-tests it at its drawn place.
        progress.floatValue = 1f
        rule.waitForIdle()
        tap(chevronTopRoot + 24)
        assertTaps(chevron = 1, seek = 0, content = 0, why = "in-container, descended centre is dead under a clipping parent (pre-R43)")
    }

    // R70b (I7, below-the-seekbar mode): the target's top is the scrubber's bottom (290 + 24 = 314) plus the descent; its touch ends at
    // the transport's rest top (here 340) plus the R72 drop and the descent, so it never reaches the play cluster. The seekbar
    // stand-in (290..370, the whole seekbar with its labels) lies under it: where the chevron is live the chevron wins (it is the
    // later sibling), and above and past its limit the seekbar's own zone takes the press.
    @Test
    fun belowSeekbar_atRest_theTargetSitsUnderTheScrubber_andItsTouchStopsAtTheTransportTop() {
        start(0f, below = true)
        assertEquals("the scrubber's bottom, not the R38 anchor (270)", 314, chevronTopRoot)
        tap(300)
        assertTaps(chevron = 0, seek = 1, content = 0, why = "the scrubber's own zone is untouched")
        tap(330)
        assertTaps(chevron = 1, seek = 1, content = 0, why = "live part (314..340)")
        tap(339)
        assertTaps(chevron = 2, seek = 1, content = 0, why = "last live pixel")
        tap(345)
        assertTaps(chevron = 2, seek = 2, content = 0, why = "past the limit the press is the seekbar's, never the chevron's")
    }

    @Test
    fun belowSeekbar_descended_ridesTheDescent_andItsLimitFollowsTheTransportDrop() {
        start(1f, below = true)
        assertEquals("scrubber bottom 314 + the full descent 100", 414, chevronTopRoot)
        // limit = 340 + the R72 drop (16) + the descent (100) = 456; live part 414..456 (42 px of the 48 px target).
        tap(454)
        assertTaps(chevron = 1, seek = 0, content = 0, why = "last live pixel, descended, with the drop")
        tap(458)
        assertTaps(chevron = 1, seek = 1, content = 0, why = "just past the limit: the seekbar stand-in's span (390..470)")
    }

    @Test
    fun belowSeekbar_midGlide_theTopRidesTheDescentOnly_theLimitAddsTheDropTimesProgress() {
        start(0.5f, below = true)
        assertEquals("314 + 50", 364, chevronTopRoot)
        // limit = 340 + 8 + 50 = 398, so 364..398 is live.
        tap(396)
        assertTaps(chevron = 1, seek = 0, content = 0, why = "inside the limit")
        tap(400)
        assertTaps(chevron = 1, seek = 1, content = 0, why = "outside the limit")
    }

    // Cure of the one-frame glide lag: the screen publishes REST anchors and the lambdas add the live descent in placement, so on the very
    // frame the progress changes the target and its limit already stand at rest + descent. The harness lambdas are that form (rest figure
    // plus the live state); the chevron is asserted on the same idle, and its touch limit by a tap on either side.
    @Test
    fun belowSeekbar_restAnchorsPlusTheLiveDescent_areExactOnTheSameFrame() {
        start(0f, below = true)
        for (p in floatArrayOf(0.25f, 0.6f, 1f, 0.4f, 0f)) {
            progress.floatValue = p
            rule.waitForIdle()
            val d = (REACH * p).roundToInt()
            assertEquals("target top at $p", SEEK_REST_TOP + SCRUBBER_H + d, chevronTopRoot)
            val limit = TRANSPORT_REST_TOP + d + (DROP * p).roundToInt()
            val before = chevronTaps
            tap(limit - 1)
            assertEquals("the last live pixel fires the chevron at $p", before + 1, chevronTaps)
            tap(limit + 1)
            assertEquals("the pixel past the limit does not, at $p", before + 1, chevronTaps)
        }
    }

    @Test
    fun belowSeekbar_untilBothAreMeasured_theR38AnchorStands() {
        start(0f, below = true, belowMeasured = false)
        assertEquals("null (not measured): the lower of the last line (270) and the container's bottom less the target and the clearance", 270, chevronTopRoot)
        tap(280)
        assertTaps(chevron = 1, seek = 0, content = 0, why = "the unmeasured fallback takes the R38 anchor's own touch")
    }

    private companion object {
        const val SEEK_REST_TOP = 290
        const val SCRUBBER_H = 24
        const val TRANSPORT_REST_TOP = 340
        const val DROP = 16
        const val SEEK_H = 80
        const val REACH = 100
        const val LAST_LINE_ABOVE_BOTTOM = 20
        const val CENTRE_X = 160f
    }
}
