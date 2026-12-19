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
import androidx.compose.runtime.mutableStateOf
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
import androidx.compose.ui.test.onNodeWithContentDescription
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
 * The REAL [LuminousChevron] placed by the REAL [floatBelowContentInHost] (both are `internal`, reachable from the test
 * source set), in a host shaped like NowPlayingScreen's: a full-size host Box holding a Column (a weighted container, a
 * seekbar stand-in that descends by the one descent value, a trailing spacer the size of the reach) and the chevron as a
 * sibling AFTER the Column. Taps are root touch coordinates, so the proof is about hit-testing and placement, not semantics
 * lookup.
 *
 * Geometry (Robolectric's default display, 1 px = 1 dp): the container is the Column's remainder, 290 px tall from y 0; the
 * seekbar stand-in is 80 px tall just below it (its scrubber is the top 24 px); the transport's rest top is 340, so the
 * span under the scrubber is 26 px; the reach spacer is 100 px, which is also the full descent; the transport drops a
 * further 16 px over the glide.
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
    private val containerHeight = mutableIntStateOf(0)
    private val hostTopRoot = mutableIntStateOf(0)
    private val belowReady = mutableStateOf(true)

    private var chevronTopRoot = Int.MIN_VALUE
    private var seekTopRoot = Int.MIN_VALUE

    private fun descent(): Int = (REACH * progress.floatValue).roundToInt()

    @Composable
    private fun Chevron(modifier: Modifier, interactive: Boolean = true) {
        LuminousChevron(
            inverted = false,
            interactive = interactive,
            onClick = { chevronTaps++ },
            modifier = modifier.onGloballyPositioned { chevronTopRoot = it.positionInRoot().y.roundToInt() },
        )
    }

    @Composable
    private fun Host(chevronInContainer: Boolean, containerClips: Boolean = false, interactive: Boolean = true) {
        Box(Modifier.fillMaxSize().onPlaced { hostTopRoot.intValue = it.positionInRoot().y.roundToInt() }) {
            Column(Modifier.fillMaxSize()) {
                Box(
                    Modifier.fillMaxWidth().weight(1f).onPlaced { containerHeight.intValue = it.size.height }
                        // Compose bounds a child's touches to its parent only where the parent CLIPS (a layer clip bounds the
                        // hit test; a plain Box, or a pointer-input parent, does not: measured, see the control below).
                        .then(if (containerClips) Modifier.clipToBounds() else Modifier),
                ) {
                    Box(Modifier.fillMaxSize().background(Color.DarkGray).clickable { contentTaps++ })
                    // The placement inside the container, as a CONTROL: the chevron inside the container, offset by the descent.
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
                // The anchor under the seek bar: every figure is live (descent included; the host adds none): the scrubber's
                // bottom, the transport row's top with its drop, and the span the glyph is centred in. `measured` is the
                // screen's "seek bar and transport measured": until it holds the host places nothing.
                Chevron(
                    Modifier.floatBelowContentInHost(
                        ChevronBelowSeekbar(
                            topPx = { SEEK_REST_TOP + SCRUBBER_H + descent() - hostTopRoot.intValue },
                            limitPx = { TRANSPORT_REST_TOP + descent() + (DROP * progress.floatValue).roundToInt() - hostTopRoot.intValue },
                            glyphSpanPx = { SPAN },
                            measured = { belowReady.value },
                        ),
                    ),
                    interactive = interactive,
                )
            }
        }
    }

    private fun tap(y: Int, x: Float = CENTRE_X) {
        rule.onRoot().performTouchInput { click(Offset(x, y.toFloat())) }
        rule.waitForIdle()
    }

    private fun start(
        p: Float,
        inContainer: Boolean = false,
        containerClips: Boolean = false,
        measured: Boolean = true,
        interactive: Boolean = true,
    ) {
        progress.floatValue = p
        belowReady.value = measured
        rule.setContent { Host(inContainer, containerClips, interactive) }
        rule.waitForIdle()
        assertEquals("the container is the Column's remainder", 290, containerHeight.intValue)
    }

    private fun assertTaps(chevron: Int, seek: Int, content: Int, why: String) {
        assertEquals("$why: chevron", chevron, chevronTaps)
        assertEquals("$why: seekbar", seek, seekTaps)
        assertEquals("$why: content", content, contentTaps)
    }

    /** The drawn glyph's vertical centre in the root (the breath scales about the centre, so it does not move it). */
    private fun glyphCentreY(): Float {
        val b = rule.onNodeWithContentDescription("Enter immersive view").fetchSemanticsNode().boundsInRoot
        return (b.top + b.bottom) / 2f
    }

    @Test
    fun control_blankContentTapReachesContent_andTheHarnessHitTestsTheChevronAndTheSeekbar() {
        start(0f)
        assertEquals("the target's top is the scrubber's bottom (290 + 24)", 314, chevronTopRoot)
        assertEquals(290, seekTopRoot)
        tap(100, x = 20f)
        assertTaps(chevron = 0, seek = 0, content = 1, why = "the harness hit-tests content")
        tap(330)
        assertTaps(chevron = 1, seek = 0, content = 1, why = "the harness hit-tests the chevron")
        tap(350)
        assertTaps(chevron = 1, seek = 1, content = 1, why = "the harness hit-tests the seekbar stand-in")
    }

    // The target's touch region ends at the transport row's top plus the descent, so its live part is the same 26 px however
    // far it has descended (plus the drop), and past that the seekbar owns the touch: a scrub that starts at the seekbar's
    // edge stays a scrub.
    @Test
    fun descended_theLivePartFiresTheChevron_theRestBelongsToTheSeekbar_underAClippingContainer() {
        start(1f, containerClips = true)   // the stricter parent: its touch bounds end at 290
        assertEquals(100, descent())
        assertEquals("descended by the full reach", 414, chevronTopRoot)
        assertEquals("the seekbar descended with it", 390, seekTopRoot)
        tap(chevronTopRoot + 10)
        assertTaps(chevron = 1, seek = 0, content = 0, why = "descended, live part")
        tap(chevronTopRoot + 41)
        assertTaps(chevron = 2, seek = 0, content = 0, why = "descended, last live pixel (limit 456 with the drop)")
        tap(chevronTopRoot + 44)
        assertTaps(chevron = 2, seek = 1, content = 0, why = "past the limit the press is the seekbar's")
    }

    @Test
    fun descended_theLivePartFiresTheChevron_underAPlainContainerToo() {
        start(1f)
        tap(chevronTopRoot + 10)
        assertTaps(chevron = 1, seek = 0, content = 0, why = "plain container parent")
    }

    @Test
    fun midDescent_theLivePartEndsAtTheTransportsTopPlusTheDrop() {
        start(0.5f)
        assertEquals(50, descent())
        assertEquals("314 + 50", 364, chevronTopRoot)
        tap(396)   // live: 364..398 (limit 340 + 8 + 50)
        assertTaps(chevron = 1, seek = 0, content = 0, why = "inside the limit")
        tap(400)
        assertTaps(chevron = 1, seek = 1, content = 0, why = "outside the limit")
    }

    @Test
    fun theScrubbersOwnZoneIsUntouched_theChevronStartsAtItsBottom() {
        start(0f)
        tap(300)
        assertTaps(chevron = 0, seek = 1, content = 0, why = "the scrubber's own zone")
        tap(313)
        assertTaps(chevron = 0, seek = 2, content = 0, why = "the last pixel above the target")
        tap(320)
        assertTaps(chevron = 1, seek = 2, content = 0, why = "inside the target")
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
        }
        assertEquals(listOf(0, 50, 100), listOf(0f, 0.5f, 1f).map { (REACH * it).roundToInt() })
    }

    @Test
    fun control_aChevronInsideAClippingContainer_isDeadWhenDescended_whichIsWhatTheHostCures() {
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
        assertTaps(chevron = 1, seek = 0, content = 0, why = "in-container, descended centre is dead under a clipping parent")
    }

    @Test
    fun hosted_theTargetStaysTappableBelowAClippingParent_whereTheInContainerOneIsDead() {
        start(1f, containerClips = true)
        assertTrue("the target lies wholly below the clipping parent", chevronTopRoot > containerHeight.intValue)
        tap(chevronTopRoot + 10)
        assertTaps(chevron = 1, seek = 0, content = 0, why = "hosted under a clipping parent")
    }

    @Test
    fun descended_ridesTheDescent_andItsLimitFollowsTheTransportDrop() {
        start(1f)
        assertEquals("scrubber bottom 314 + the full descent 100", 414, chevronTopRoot)
        // limit = 340 + the drop (16) + the descent (100) = 456; live part 414..456 (42 px of the 48 px target).
        tap(454)
        assertTaps(chevron = 1, seek = 0, content = 0, why = "last live pixel, descended, with the drop")
        tap(458)
        assertTaps(chevron = 1, seek = 1, content = 0, why = "just past the limit: the seekbar stand-in's span (390..470)")
    }

    // The screen publishes REST anchors and the lambdas add the live descent in placement, so on the very frame the progress
    // changes the target and its limit already stand at rest + descent.
    @Test
    fun restAnchorsPlusTheLiveDescent_areExactOnTheSameFrame() {
        start(0f)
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

    // Until the seek bar and the transport are measured the chevron is not placed at all (no dead anchor, no first-frame
    // guess): nothing is drawn, and a press where it will stand falls through to what lies beneath. Once both are measured it
    // appears at the anchor, with no recomposition of the host needed (the read is in the placement phase).
    @Test
    fun untilBothAreMeasured_theChevronIsNotPlaced_thenAppearsAtTheAnchor() {
        start(0f, measured = false)
        assertEquals("never placed, so never positioned", Int.MIN_VALUE, chevronTopRoot)
        tap(330)
        assertTaps(chevron = 0, seek = 1, content = 0, why = "unmeasured: the press is the seekbar stand-in's, not a chevron's")
        belowReady.value = true
        rule.waitForIdle()
        assertEquals("measured: the scrubber's bottom (290 + 24)", 314, chevronTopRoot)
        tap(330)
        assertTaps(chevron = 1, seek = 1, content = 0, why = "measured: the chevron takes the live part")
    }

    // Not extended, the live part is the span from the scrubber's bottom to the transport's top (26 px here, 314..340), shorter
    // than the 48 px box: the touch is clipped at the transport.
    @Test
    fun notExtended_theTouchIsTheSpanToTheTransport_notTheWhole48() {
        start(0f)
        val live = TRANSPORT_REST_TOP - (SEEK_REST_TOP + SCRUBBER_H)
        assertEquals(26, live)
        assertTrue("the live part is under the 48 box", live < 48)
        tap(chevronTopRoot + live - 1)
        assertTaps(chevron = 1, seek = 0, content = 0, why = "last live pixel: the chevron, the later sibling, wins")
        tap(chevronTopRoot + live + 1)
        assertTaps(chevron = 1, seek = 1, content = 0, why = "one past the span is the seekbar stand-in's")
    }

    // The touch is the span on every level, with no extension below the transport's top: a press past the span belongs to what
    // lies beneath, whether the controls are up or the chevron is the only thing showing.
    @Test
    fun theTouchEqualsTheSpanOnEveryLevel_neverTheFull48() {
        for (p in floatArrayOf(0f, 0.5f, 1f)) {
            progress.floatValue = p
            if (p == 0f) start(0f) else rule.waitForIdle()
            val top = chevronTopRoot
            val limit = TRANSPORT_REST_TOP + descent() + (DROP * p).roundToInt()
            val before = chevronTaps
            tap(top - 1)
            assertEquals("above the box top is never the chevron's at $p", before, chevronTaps)
            tap(limit - 1)
            assertEquals("the span's last pixel at $p", before + 1, chevronTaps)
            tap(limit + 6)
            assertEquals("below the span at $p", before + 1, chevronTaps)
        }
    }

    // The glyph is centred in the rest span ((26 - 20) / 2 = 3 px below the box top, so its centre is 13 px below it) and holds
    // that place against the box when the transport drops (the drop is 0 at rest and 16 px when descended).
    @Test
    fun theGlyphIsCentredInTheRestSpan_andDoesNotMoveWhenTheTransportDrops() {
        start(0f, interactive = false)
        assertEquals("centred in the 26 px span", chevronTopRoot + SPAN / 2f, glyphCentreY() , 1f)
        val atRest = glyphCentreY() - chevronTopRoot
        progress.floatValue = 1f
        rule.waitForIdle()
        assertEquals("the same offset from the box top with the drop at 16 px", atRest, glyphCentreY() - chevronTopRoot, 0.5f)
        progress.floatValue = 0.5f
        rule.waitForIdle()
        assertEquals("and mid-drop", atRest, glyphCentreY() - chevronTopRoot, 0.5f)
    }

    private companion object {
        const val SEEK_REST_TOP = 290
        const val SCRUBBER_H = 24
        const val TRANSPORT_REST_TOP = 340
        const val SPAN = TRANSPORT_REST_TOP - (SEEK_REST_TOP + SCRUBBER_H)
        const val DROP = 16
        const val SEEK_H = 80
        const val REACH = 100
        const val CENTRE_X = 160f
    }
}
