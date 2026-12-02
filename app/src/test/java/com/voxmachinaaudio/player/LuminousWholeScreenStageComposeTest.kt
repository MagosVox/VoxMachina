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

import androidx.compose.animation.core.tween
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.PagerDefaults
import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.changedToDownIgnoreConsumed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import com.voxmachinaaudio.player.ui.components.ChevronBelowSeekbar
import com.voxmachinaaudio.player.ui.components.LuminousChevron
import com.voxmachinaaudio.player.ui.components.LuminousControlsState
import com.voxmachinaaudio.player.ui.components.NO_VERSE_HOST
import com.voxmachinaaudio.player.ui.components.ENTRY_HOLD_OFF_MS
import com.voxmachinaaudio.player.ui.components.floatBelowContentInHost
import com.voxmachinaaudio.player.ui.components.luminousStageGestures
import com.voxmachinaaudio.player.ui.components.stageZoneBottomPx
import com.voxmachinaaudio.player.ui.components.stageZoneInHost
import com.voxmachinaaudio.player.ui.components.summonOnDown
import com.voxmachinaaudio.player.ui.components.swallowPresses
import com.voxmachinaaudio.player.ui.components.widenedRingPx
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.math.roundToInt

/**
 * R77 (the whole-screen stage, `memory/completed/draft_luminous_whole_screen_stage_2026-11-15.md` 4, 9, 11.2), proved by hit tests
 * on ONE replica host shaped like `NowPlayingScreen`, built from the REAL pieces: `luminousStageGestures` (carried by the three
 * hosts, as `.then(stageGestures)` on the real screen), `stageZoneInHost` + `stageZoneBottomPx` (the screen's own modifier
 * expression), `swallowPresses`, `summonOnDown`, `LuminousControlsState` (the pre-R77 holder, no clock), `LuminousChevron` +
 * `floatBelowContentInHost` (+ `ChevronBelowSeekbar`), and a real `HorizontalPager` on `rememberPagerState(initialPage = 2)`
 * with `PagerDefaults.flingBehavior`. The replica's ORDER is the screen's (the structural pins on the real file are in
 * `LuminousWiringStructureTest`); what is stood in are the leaves: a disabled `IconButton` for the header chevron, a clickable
 * picker, a counting scrub, a play button, and a verse host with a lyric toggle and a scrollable, clickable band.
 *
 * Every tap is down, a SUB-SLOP move (2 px), up: a bare `click` sends no move and would pass falsely (doc 11.2). Taps just above a
 * boundary move upward and taps just below move downward, so the up lands on the same side as the down. Swipes start at a named
 * point (`swipe`, never the root's centre) and run 200 px, over half the 320 px width. Every "nothing fired" has its positive
 * control in the same harness (the counters fire where the replica says they may; case 15 shows the under-zone observers count
 * when no stage is composed).
 *
 * Geometry (Robolectric's default display: 320 x 470 px, 1 px = 1 dp; hand-figured). The Column: header 40, container (the
 * weighted remainder) 190 -> y 40..230, seekbar stand-in 60 (rest 230..290), wrapper 64 (rest 290..354), reach spacer 116 (the
 * descent 100 and the wrapper's extra drop 16). At progress p the seekbar descends by `round(100 p)` and the wrapper by
 * `round(100 p) + round(16 p)`: p = 1 -> seekbar 330..390, wrapper (and the verse host, which fills it) 406..470; p = 0.5 ->
 * seekbar 280..340, wrapper 348..412. The chevron (R38 anchor with no readout) sits 48 px tall at `174 + descent`, x 136..184. The
 * play button is 48 x 48 at the wrapper's centre (x 136..184); the lyric toggle is 48 x 48 at its end (x 272..320); the band is
 * x 60..260. The picker is x 280..320, the header chevron stand-in x 0..40, both y 0..40.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class LuminousWholeScreenStageComposeTest {

    @get:Rule
    val rule = createComposeRule()

    // What the leaves count.
    private var chevronTaps = 0          // the floating LuminousChevron
    private var standInChevronTaps = 0   // the header's disabled IconButton
    private var pickerTaps = 0
    private var contentTaps = 0          // the pager page's own clickable
    private var scrubTaps = 0
    private var scrubDragPx = 0f
    private var playTaps = 0
    private var toggleTaps = 0
    private var bandTaps = 0
    private var seekDowns = 0            // observers on the hidden seekbar / transport: a press that reached them
    private var transportDowns = 0


    private val controls = LuminousControlsState()

    // The state the screen drives the zone from.
    private val progress = mutableFloatStateOf(0f)
    private val stageOn = mutableStateOf(true)          // `stageGestures != null`
    private val stageEnabled = mutableStateOf(true)     // the screen's `pagerScrollEnabled`
    private val seekPointerH = mutableIntStateOf(SEEK_H)  // the seekbar pointer node's height (60 = no widening; 24 = under the minimum)
    private val ringOn = mutableStateOf(true)             // false = the sealed behaviour (`seekbarRingPx = 0`), the positive control
    private val parentShaped = mutableStateOf(false)     // the real slider's structure: touch branch on the parent, a short seek Box as its first child
    private val luminousShape = mutableStateOf(true)    // the seekbar / transport LUMINOUS touch branches, the chevron
    private val fadeIn = mutableStateOf(false)          // up, but the touch-live derive is still false
    private val fadeOut = mutableStateOf(false)         // hidden, still drawn (raised), not touch-live
    private val chevronLiveOverride = mutableStateOf<Boolean?>(null)
    private val belowSeekbar = mutableStateOf(false)
    private val verseHost = mutableStateOf(false)
    private val lyricsOn = mutableStateOf(false)
    private val verseHostRestTop = mutableIntStateOf(NO_VERSE_HOST)
    private val containerTopRoot = mutableIntStateOf(0)
    private val containerHeight = mutableIntStateOf(0)
    private val hostTopRoot = mutableIntStateOf(0)
    private val seekRestTop = mutableIntStateOf(0)
    private val wrapperRestTop = mutableIntStateOf(0)

    // Measurements for the INV-RT-1 case and the geometry sanity checks.
    private var headerSize = IntSize.Zero
    private var hostSize = IntSize.Zero
    private var seekRootTop = Int.MIN_VALUE
    private var chevronTopRoot = Int.MIN_VALUE

    private lateinit var pagerState: PagerState
    private lateinit var scope: CoroutineScope
    private lateinit var bandScroll: ScrollState

    private fun descent(): Int = (REACH_DESCENT * progress.floatValue).roundToInt()
    private fun drop(): Int = (DROP * progress.floatValue).roundToInt()
    private fun transportDescent(): Int = descent() + drop()

    private suspend fun PointerInputScope.observeDowns(onDown: () -> Unit) {
        awaitPointerEventScope {
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                if (event.changes.any { it.changedToDownIgnoreConsumed() }) onDown()
            }
        }
    }

    @Composable
    private fun BoxScope.VerseStandIn(onHostRootTopPx: (Int?) -> Unit) {
        // The host's own pattern (VerseOverlayBody): reported as measured, cleared exactly when it leaves composition.
        val report by rememberUpdatedState(onHostRootTopPx)
        DisposableEffect(Unit) { onDispose { report(null) } }
        val scroll = rememberScrollState()
        bandScroll = scroll
        // The host Box itself carries NO pointer node: only the toggle and (lyrics on) the band take a touch.
        Box(
            Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(WRAP_H.dp)
                .onGloballyPositioned { report(it.positionInRoot().y.roundToInt()) },
        ) {
            if (lyricsOn.value) {
                Box(Modifier.align(Alignment.Center).padding(horizontal = 60.dp).fillMaxSize().verticalScroll(scroll)) {
                    Box(Modifier.fillMaxWidth().height(400.dp).clickable { bandTaps++ })
                }
            }
            Box(Modifier.align(Alignment.CenterEnd).size(48.dp).clickable { toggleTaps++ })
        }
    }

    @Composable
    private fun Host() {
        val state = rememberPagerState(initialPage = 2) { 5 }
        pagerState = state
        val fling = PagerDefaults.flingBehavior(state)
        scope = rememberCoroutineScope()
        val touchLive by remember { derivedStateOf { controls.up && !fadeIn.value } }
        val shown = controls.up || fadeOut.value
        val lux = luminousShape.value
        // The screen's own derivation: the ring is half the shortfall of the pointer node under the framework's minimum touch target.
        val density = LocalDensity.current
        val minTargetPx = with(density) { LocalViewConfiguration.current.minimumTouchTargetSize.height.roundToPx() }
        val ringPx = widenedRingPx(with(density) { seekPointerH.intValue.dp.roundToPx() }, minTargetPx)
        // The ONE definition, null when the stage is off (the screen's `if (!embedded && luminous)`).
        val stageGestures: Modifier? = if (stageOn.value) {
            Modifier.luminousStageGestures(
                pagerState = state,
                flingBehavior = fling,
                enabled = stageEnabled.value,
                onTap = { controls.toggleFromStage() },
                onSwipeUp = { controls.summon() },
            )
        } else {
            null
        }

        Box(
            Modifier.fillMaxSize()
                .onPlaced { hostTopRoot.intValue = it.positionInRoot().y.roundToInt() }
                .onSizeChanged { hostSize = it },
        ) {
            Column(Modifier.fillMaxSize()) {
                // The header row: the disabled chevron, the wordmark, THEN the stage host (matchParentSize), THEN the picker.
                Box(Modifier.fillMaxWidth().onSizeChanged { headerSize = it }) {
                    IconButton(
                        onClick = { standInChevronTaps++ },
                        enabled = false,
                        modifier = Modifier.align(Alignment.CenterStart).size(HEADER_H.dp),
                    ) {}
                    Text("+ VOX MACHINA +", modifier = Modifier.align(Alignment.Center))
                    if (stageGestures != null) {
                        Box(modifier = Modifier.matchParentSize().then(stageGestures))
                    }
                    Box(Modifier.align(Alignment.CenterEnd).size(HEADER_H.dp).clickable { pickerTaps++ })
                }
                // The pager container: the pager, then the container's stage host.
                Box(
                    Modifier.fillMaxWidth().weight(1f).onPlaced {
                        containerTopRoot.intValue = it.positionInRoot().y.roundToInt()
                        containerHeight.intValue = it.size.height
                    },
                ) {
                    HorizontalPager(state = state, modifier = Modifier.fillMaxSize(), flingBehavior = fling) {
                        Box(Modifier.fillMaxSize().background(Color.DarkGray).clickable { contentTaps++ })
                    }
                    if (stageGestures != null) {
                        Box(modifier = Modifier.fillMaxSize().then(stageGestures))
                    }
                }
                // The seekbar stand-in: descended; LUMINOUS touch branches exactly as the screen's.
                val seekTouch = if (!lux) {
                    Modifier
                } else if (touchLive) {
                    Modifier.summonOnDown(controls)
                } else {
                    Modifier.swallowPresses()
                }
                // The slot is SEEK_H tall and descends; the POINTER node inside it is `seekPointerH` tall (60 = the slot, so no widening; 24 = the
                // tablet figure, under the framework's 48 minimum, as the real seek Box is: no minimumInteractiveComponentSize).
                Box(
                    Modifier.fillMaxWidth().height(SEEK_H.dp)
                        .offset { IntOffset(0, descent()) }
                        .onGloballyPositioned {
                            seekRootTop = it.positionInRoot().y.roundToInt()
                            seekRestTop.intValue = seekRootTop - descent()
                        }
                        .then(
                            if (parentShaped.value) {
                                // The real slider's structure: the screen's LUMINOUS touch branch rides the OUTER (taller) node, the parent of the seek Box.
                                Modifier.pointerInput(Unit) { observeDowns { seekDowns++ } }.then(seekTouch)
                            } else {
                                Modifier
                            },
                        ),
                ) {
                    if (parentShaped.value) {
                        Column(Modifier.fillMaxWidth()) {
                            // The seek Box: the FIRST child, short, with only the scrub's own detectors (no observer, no swallow); labels below.
                            Box(
                                Modifier.fillMaxWidth().height(seekPointerH.intValue.dp).background(Color.Blue)
                                    .pointerInput(Unit) { detectTapGestures(onTap = { scrubTaps++ }) }
                                    .pointerInput(Unit) { detectHorizontalDragGestures { _, d -> scrubDragPx += d } },
                            )
                            Spacer(Modifier.height((SEEK_H - seekPointerH.intValue).dp))
                        }
                    } else {
                        Box(
                            Modifier.fillMaxWidth().height(seekPointerH.intValue.dp)
                                .pointerInput(Unit) { observeDowns { seekDowns++ } }
                                .then(seekTouch),
                        ) {
                            Box(
                                Modifier.fillMaxSize().background(Color.Blue)
                                    .pointerInput(Unit) { detectTapGestures(onTap = { scrubTaps++ }) }
                                    .pointerInput(Unit) { detectHorizontalDragGestures { _, d -> scrubDragPx += d } },
                            )
                        }
                    }
                }
                // The wrapper: the transport (live or swallowing), then the verse host as a later sibling.
                val transportTouch = if (!lux) {
                    Modifier
                } else if (touchLive) {
                    Modifier.summonOnDown(controls)
                } else {
                    Modifier.swallowPresses()
                }
                Box(
                    Modifier.fillMaxWidth().height(WRAP_H.dp)
                        .offset { IntOffset(0, transportDescent()) }
                        .onGloballyPositioned { wrapperRestTop.intValue = it.positionInRoot().y.roundToInt() - transportDescent() },
                ) {
                    Box(
                        Modifier.fillMaxSize()
                            .then(if (shown) Modifier.zIndex(1f) else Modifier)
                            .pointerInput(Unit) { observeDowns { transportDowns++ } }
                            .then(transportTouch),
                    ) {
                        Box(Modifier.align(Alignment.Center).size(48.dp).background(Color.Green).clickable { playTaps++ })
                    }
                    if (verseHost.value) {
                        VerseStandIn(onHostRootTopPx = { verseHostRestTop.intValue = if (it == null) NO_VERSE_HOST else it - transportDescent() })
                    }
                }
                Spacer(Modifier.height(SPACER_H.dp))
            }
            // The lower stage zone: the screen's exact expression, a later sibling of the Column, BEFORE the chevron.
            if (stageGestures != null) {
                Box(
                    modifier = Modifier
                        .stageZoneInHost(
                            containerTopPx = { containerTopRoot.intValue - hostTopRoot.intValue },
                            containerHeightPx = { containerHeight.intValue },
                            bottomPx = { hostHeightPx ->
                                stageZoneBottomPx(
                                    controlsSummoned = controls.up,
                                    seekbarTopPx = seekRestTop.intValue + descent() - hostTopRoot.intValue,
                                    seekbarRingPx = if (ringOn.value) ringPx else 0,
                                    verseHostTopPx = if (verseHostRestTop.intValue == NO_VERSE_HOST) {
                                        NO_VERSE_HOST
                                    } else {
                                        verseHostRestTop.intValue + transportDescent() - hostTopRoot.intValue
                                    },
                                    hostHeightPx = hostHeightPx,
                                )
                            },
                        )
                        .then(stageGestures),
                )
            }
            if (lux) {
                val below = if (belowSeekbar.value) {
                    ChevronBelowSeekbar(
                        topPx = { seekRestTop.intValue + SCRUBBER_H + descent() - hostTopRoot.intValue },
                        limitPx = { wrapperRestTop.intValue + TRANSPORT_ROW_INSET + transportDescent() - hostTopRoot.intValue },
                    )
                } else {
                    null
                }
                LuminousChevron(
                    inverted = true,
                    interactive = chevronLiveOverride.value ?: touchLive,
                    onClick = { chevronTaps++ },
                    modifier = Modifier
                        .floatBelowContentInHost(
                            containerTopPx = { containerTopRoot.intValue - hostTopRoot.intValue },
                            containerHeightPx = { containerHeight.intValue },
                            contentBottomPx = { 0 },
                            descentPx = { descent() },
                            below = below,
                        )
                        .onGloballyPositioned { chevronTopRoot = it.positionInRoot().y.roundToInt() },
                )
            }
        }
    }

    // ---- helpers ----

    private fun start(
        p: Float = 0f,
        stage: Boolean = true,
        luminous: Boolean = true,
        verse: Boolean = false,
        lyrics: Boolean = false,
        hostOffset: Int = 0,
    ) {
        progress.floatValue = p
        stageOn.value = stage
        luminousShape.value = luminous
        verseHost.value = verse
        lyricsOn.value = lyrics
        rule.setContent {
            Column(Modifier.fillMaxSize()) {
                if (hostOffset > 0) Spacer(Modifier.height(hostOffset.dp))
                Box(Modifier.fillMaxWidth().weight(1f)) { Host() }
            }
        }
        rule.waitForIdle()
        assertEquals("the header row is its content's height", HEADER_H, headerSize.height)
        assertEquals("the container is the Column's remainder", CONTAINER_H - hostOffset, containerHeight.intValue)
        assertEquals(HEADER_H + hostOffset, containerTopRoot.intValue)
        assertEquals("the seekbar's rest top", SEEK_REST_TOP, seekRestTop.intValue)
        assertEquals("the wrapper's rest top", WRAP_REST_TOP, wrapperRestTop.intValue)
        assertEquals("the host is the display less the offset", HOST_H - hostOffset, hostSize.height)
        assertEquals(hostOffset, hostTopRoot.intValue)
        if (verse) assertEquals("the verse host's stored REST top (the wrapper's descent taken out)", WRAP_REST_TOP, verseHostRestTop.intValue)
    }

    /** Down, a sub-slop move, up. [towards] is the sign of the 1 px vertical part: up (-1) just above a boundary, down (+1) otherwise. */
    private fun tap(x: Float, y: Float, towards: Float = 1f) {
        rule.onRoot().performTouchInput {
            down(Offset(x, y))
            moveBy(Offset(2f, towards))
            up()
        }
        rule.waitForIdle()
    }

    /** The same tap with the clock frozen: no idle wait (the main clock only moves by the injected events and one frame). */
    private fun tapOnFrozenClock(x: Float, y: Float) {
        rule.onRoot().performTouchInput {
            down(Offset(x, y))
            moveBy(Offset(2f, 1f))
            up()
        }
        rule.mainClock.advanceTimeByFrame()
    }

    private fun swipeFrom(x: Float, y: Float, dx: Float, dy: Float = 0f) {
        rule.onRoot().performTouchInput { swipe(start = Offset(x, y), end = Offset(x + dx, y + dy), durationMillis = 300) }
        rule.waitForIdle()
    }

    private fun hideControls() {
        rule.runOnIdle { controls.hide() }
        rule.waitForIdle()
    }

    private fun summonControls() {
        rule.runOnIdle { controls.summon() }
        rule.waitForIdle()
    }

    private fun recentre() {
        rule.runOnIdle { scope.launch { pagerState.scrollToPage(2) } }
        rule.waitForIdle()
        assertEquals(2, pagerState.currentPage)
    }

    private fun assertNothingFired(why: String) {
        assertEquals("$why: header chevron stand-in", 0, standInChevronTaps)
        assertEquals("$why: floating chevron", 0, chevronTaps)
        assertEquals("$why: picker", 0, pickerTaps)
        assertEquals("$why: page content", 0, contentTaps)
        assertEquals("$why: scrub tap", 0, scrubTaps)
        assertEquals("$why: scrub drag", 0f, scrubDragPx, 0f)
        assertEquals("$why: play", 0, playTaps)
        assertEquals("$why: lyric toggle", 0, toggleTaps)
        assertEquals("$why: band", 0, bandTaps)
    }

    private val fivePlaces = listOf(
        "header" to Offset(100f, 20f),
        "container" to Offset(100f, 100f),
        "gap above the descended seekbar" to Offset(250f, 300f),
        "hidden seekbar" to Offset(250f, 360f),
        "hidden transport" to Offset(250f, 440f),
    )

    // ---- cases ----

    /**
     * TA1 (what tested): case 1 (taps). Controls hidden, descent 100 (p = 1): a down / 2 px move / up on the header row (away from
     *   the picker), on the pager container, in the gap above the descended seekbar, on the hidden seekbar and on the hidden
     *   transport each SUMMONS (`controls.up` becomes true) and fires no control (no stand-in, picker, page, scrub, play, toggle, band).
     * TA2 (user-observable): with the controls hidden, a tap anywhere on the immersive screen (outside the picker and the lyric
     *   footprint) brings the controls up, and never presses a button that cannot be seen.
     * TA3 (semantics): R77 ("the entire screen in immersive can do the tap to reveal controls"), F2 (summon on TAP, not press), R67
     *   amended; the hit order of R77 4 as corrected by 11.2. NOT covered: the real screen's order (the structural pins).
     */
    @Test
    fun hidden_aTapAnywhereOnTheFivePlaces_summons_andFiresNoControl() {
        start(p = 1f)
        for ((name, at) in fivePlaces) {
            hideControls()
            tap(at.x, at.y)
            assertTrue("$name: the tap summons", controls.up)
            assertNothingFired(name)
        }
    }

    /**
     * TA1 (what tested): case 1 (swipes). Controls hidden, p = 1: a horizontal swipe of 200 px starting on the header row, the
     *   container, the gap above the descended seekbar, the hidden seekbar and the hidden transport each leaves the pager's page
     *   (`currentPage != 2` after idle), summons nothing and fires no control.
     * TA2 (user-observable): a swipe that starts low on the immersive screen skips the track, as on the art, and does not pop the
     *   controls up.
     * TA3 (semantics): R77 ("can also swipe tracks forward/backward"), L5 (one skip path: the pager's own state and fling), F2.
     */
    @Test
    fun hidden_aHorizontalSwipeStartingOnTheFivePlaces_skips() {
        start(p = 1f)
        for ((name, at) in fivePlaces) {
            recentre()
            swipeFrom(250f, at.y, -200f)
            assertNotEquals("$name: the swipe skipped", 2, pagerState.currentPage)
            assertFalse("$name: a swipe does not summon", controls.up)
            assertNothingFired(name)
        }
    }

    /**
     * TA1 (what tested): case 1 (swipe up). Controls hidden, p = 1: a 130 px upward swipe starting inside the lower zone (over the
     *   hidden transport) summons the controls and does not skip.
     * TA2 (user-observable): swiping up on the immersive screen shows the controls.
     * TA3 (semantics): L6 / R77 (swipe up summons, on the whole screen), `SWIPE_UP_DP` 80.
     */
    @Test
    fun hidden_aSwipeUpInTheZone_summons() {
        start(p = 1f)
        swipeFrom(250f, 430f, 0f, -130f)
        assertTrue("the swipe up summoned", controls.up)
        assertEquals("and did not skip", 2, pagerState.currentPage)
        assertNothingFired("swipe up")
    }

    /**
     * TA1 (what tested): case 2. The hidden swallows (seekbar, transport) sit beneath the zone: with the stage composed, a tap on the
     *   hidden seekbar and on the hidden transport reaches NEITHER observer (counted at the Initial pass on both nodes: zero) and fires no
     *   control; a horizontal drag begun on the hidden seekbar is a SKIP, not a scrub (the page leaves 2, the scrub's drag total
     *   stays 0). The positive control, in the same harness: with the stage off the same two taps reach both observers (one each).
     * TA2 (user-observable): a drag begun on the hidden seekbar changes the track instead of doing nothing (R71's residue is gone),
     *   and cannot scrub a bar that cannot be seen.
     * TA3 (semantics): R77 F2 (R71's "a drag begun there is dead" disappears), the doc's 11.1 standing lesson (siblings only).
     */
    @Test
    fun hidden_theSwallowBeneathTheZoneSeesNothing_andADragOnTheHiddenSeekbarIsASkip() {
        start(p = 1f)
        tap(250f, 360f)
        hideControls()
        tap(250f, 440f)
        hideControls()
        assertEquals("no press reached the hidden seekbar's node", 0, seekDowns)
        assertEquals("no press reached the hidden transport's node", 0, transportDowns)
        assertNothingFired("taps beneath the zone")

        swipeFrom(250f, 360f, -200f)
        assertNotEquals("a drag on the hidden seekbar skipped", 2, pagerState.currentPage)
        assertEquals("and did not scrub", 0f, scrubDragPx, 0f)
        assertEquals(0, seekDowns)

        // Positive control: take the zone away and the very same presses reach the observers.
        rule.runOnIdle { stageOn.value = false }
        hideControls()
        tap(250f, 360f)
        tap(250f, 440f)
        assertEquals("without the zone the press reaches the seekbar's node", 1, seekDowns)
        assertEquals("without the zone the press reaches the transport's node", 1, transportDowns)
    }

    /**
     * TA1 (what tested): case 3. The picker stand-in (later than the header host) fires on a tap while hidden and again while the
     *   controls are up, and summons nothing; a tap on the DISABLED chevron stand-in's area summons (the stage host is hit before
     *   it) and the stand-in fires nothing. Positive control: with the stage host removed, the same tap on the disabled button
     *   summons nothing and fires nothing (it swallows).
     * TA2 (user-observable): the background picker is always a live button; the dead collapse chevron's corner is part of the stage.
     * TA3 (semantics): R77 4.2 (the order is load-bearing: a disabled clickable swallows taps, Borne Scroll D-LEG-2), "The background
     *   picker stays a live button in every state".
     */
    @Test
    fun header_thePickerFiresInEveryState_theDisabledChevronsAreaSummons() {
        start(p = 0f)
        tap(300f, 20f)
        assertEquals("hidden: the picker fires", 1, pickerTaps)
        assertFalse("and summons nothing", controls.up)

        tap(20f, 20f)
        assertEquals("the disabled chevron fires nothing", 0, standInChevronTaps)
        assertTrue("its area is the stage: it summons", controls.up)

        tap(300f, 20f)
        assertEquals("up: the picker fires again", 2, pickerTaps)
        assertTrue(controls.up)

        rule.runOnIdle { stageOn.value = false }
        hideControls()
        tap(20f, 20f)
        assertEquals("control: the disabled button fires nothing", 0, standInChevronTaps)
        assertFalse("control: and, with no stage host, nothing summoned: the host was what summoned above", controls.up)
    }

    /**
     * TA1 (what tested): case 4 (live controls). Controls up and touch-live, p = 1: a tap on the scrub fires the scrub, on the play
     *   button fires play, on the floating chevron (where it sits, 136..184 x 274..322) fires the chevron; none of them hides the
     *   controls.
     * TA2 (user-observable): with the controls up every control keeps its own touch, exactly as before.
     * TA3 (semantics): F4 (the control block stays as it is), R77 11.2 (the zone ends at the seekbar's top; the chevron is composed
     *   after the zone).
     */
    @Test
    fun controlsUp_theControlsAndTheChevronKeepTheirOwnTouch() {
        start(p = 1f)
        summonControls()
        assertEquals("the chevron's target at full descent", 174 + REACH_DESCENT, chevronTopRoot)
        tap(250f, 360f)
        assertEquals("the scrub fires", 1, scrubTaps)
        tap(160f, 438f)
        assertEquals("play fires", 1, playTaps)
        tap(160f, 298f)
        assertEquals("the chevron fires where it sits", 1, chevronTaps)
        assertTrue("none of them hid the controls", controls.up)
        assertEquals(0, contentTaps)
    }

    /**
     * TA1 (what tested): case 4 (the gap, after a stage-tap summon). Controls hidden, p = 1: a tap in the gap (x = 40, y = 300) summons; a
     *   second tap at once in the same gap (the zone now ends at the seekbar's top, y 330, so it is still the stage's) HIDES the controls.
     *   No hold-off guards a stage-tap summon.
     * TA2 (user-observable): tapping the stage twice toggles the controls up and down; only the entry summon is protected from an
     *   immediate dismissal.
     * TA3 (semantics): the pre-R77 holder as the Regent restored it ("Adopt Reductor's"): `toggleFromStage` hides unless within
     *   `ENTRY_HOLD_OFF_MS` of the ENTRY summon only (R68 C7); the gap above the seekbar is stage while the controls are up (R77 11.2).
     */
    @Test
    fun controlsUp_aGapTapAfterAStageTapSummon_hidesAtOnce() {
        start(p = 1f)
        tap(40f, 300f)
        assertTrue("the first tap summons", controls.up)
        tap(40f, 300f)
        assertFalse("the second tap, at once, hides", controls.up)
        assertNothingFired("gap taps")
    }

    /**
     * TA1 (what tested): case 4 (the gap, after the ENTRY summon). Controls summoned by `summonOnEntry()`, p = 1: a gap tap within
     *   `ENTRY_HOLD_OFF_MS` does not hide them; after a real wait of `ENTRY_HOLD_OFF_MS + 30` ms the same tap hides them. (The one
     *   test that waits in this class: about 0.4 s.)
     * TA2 (user-observable): opening the immersive view with a fast double tap leaves the controls up; a later tap dismisses them.
     * TA3 (semantics): R68 C7, the entry hold-off, derived from the time of the entry summon (the pre-R77 holder, restored by the
     *   Regent's "Adopt Reductor's").
     */
    @Test
    fun controlsUp_aGapTapWithinTheEntryHoldOff_doesNotHide_afterItDoes() {
        start(p = 1f)
        rule.runOnIdle { controls.summonOnEntry() }
        rule.waitForIdle()
        tap(40f, 300f)
        assertTrue("within the entry hold-off a tap does not hide", controls.up)
        Thread.sleep(ENTRY_HOLD_OFF_MS + 30)
        tap(40f, 300f)
        assertFalse("after it, the tap hides", controls.up)
    }

    /**
     * TA1 (what tested): case 4 (the swipe in the gap). Controls up, p = 1: a horizontal swipe starting in the gap above the seekbar
     *   skips, and leaves the controls up.
     * TA2 (user-observable): "tap to summon, then swipe low" now skips the track when the swipe starts above the control block.
     * TA3 (semantics): R77, L5 (one skip path), F4 (the control block itself stays inert to swipes: a drag there scrubs).
     */
    @Test
    fun controlsUp_aSwipeInTheGapSkips() {
        start(p = 1f)
        summonControls()
        swipeFrom(250f, 300f, -200f)
        assertNotEquals("the swipe skipped", 2, pagerState.currentPage)
        assertTrue("a swipe does not hide", controls.up)
        assertEquals("and the scrub saw nothing", 0f, scrubDragPx, 0f)
    }

    /**
     * TA1 (what tested): case 4 (the cut). Controls up, at descent 0, 50 and 100 (p = 0, 0.5, 1; seekbar tops 230, 280, 330): a tap 1 px
     *   above the seekbar's top (x = 40) goes to the stage (it toggles: hides) and a tap 1 px below goes to the seekbar (the scrub
     *   fires and the controls stay up).
     * TA2 (user-observable): the stage ends exactly where the seekbar begins, on every frame of the glide: a scrub that starts at the
     *   seekbar's edge stays a scrub, and the pixel above it is the stage's.
     * TA3 (semantics): R77 11.2 (coordinates: `seekbarRestTopPx + descentNowPx() - chevronHostRootTopPx`), R68 B6; the cut is `top - ring` and with this 60 px pointer node (over the framework's 48 px minimum) the ring is 0 (`widenedRingPx(60, 48)`, pinned in `LuminousStageZoneBottomTest`), so the exact-pixel cuts stand unchanged.
     */
    @Test
    fun controlsUp_theZonesBottomIsTheSeekbarsTop_atZeroMidAndFullDescent() {
        start(p = 0f)
        for (p in floatArrayOf(0f, 0.5f, 1f)) {
            progress.floatValue = p
            rule.waitForIdle()
            val seekTop = SEEK_REST_TOP + (REACH_DESCENT * p).roundToInt()
            assertEquals("the seekbar's top at p=$p", seekTop, seekRootTop)
            summonControls()
            val scrubBefore = scrubTaps
            tap(40f, (seekTop - 1).toFloat(), towards = -1f)
            assertFalse("p=$p: 1 px above the seekbar's top is the stage's (it toggles: hides)", controls.up)
            assertEquals("p=$p: and the scrub did not fire", scrubBefore, scrubTaps)
            summonControls()
            tap(40f, (seekTop + 1).toFloat())
            assertEquals("p=$p: 1 px below is the seekbar's", scrubBefore + 1, scrubTaps)
            assertTrue("p=$p: and the controls stay up", controls.up)
        }
    }

    /**
     * TA1 (what tested): case 4 (a press arms nothing). Controls up (plain summon), p = 1: a press on a live control (play) fires it, and
     *   a gap tap at once afterwards HIDES the controls: the live transport's `summonOnDown` restarts the hide timer only and arms no
     *   hold-off.
     * TA2 (user-observable): after pressing a transport button, a tap on the stage dismisses the controls straight away, as it does at
     *   any other time.
     * TA3 (semantics): the pre-R77 holder as the Regent restored it ("Adopt Reductor's"): the hold-off guards the ENTRY summon alone (R68 C7),
     *   so a press on a live control restarts the hide timer and nothing more.
     */
    @Test
    fun controlsUp_aPressOnALiveControl_armsNoHoldOff() {
        start(p = 1f)
        summonControls()
        tap(160f, 438f)
        assertEquals("play fires", 1, playTaps)
        tap(40f, 300f)
        assertFalse("a stage tap right after the press hides", controls.up)
    }

    /**
     * TA1 (what tested): case 5 (fade-in window). `up` true, the row not yet touch-live (the zone has ALREADY retracted to the seekbar's top,
     *   because it follows `controls.up`), p = 1: a tap on the play button and one on the seekbar fire nothing and leave the controls up;
     *   a horizontal swipe on the row does not move the pager (the row swallows it); a tap in the gap above the seekbar is a stage tap
     *   and HIDES the controls.
     * TA2 (user-observable): in the first moments after the controls start to appear, the row cannot be pressed and cannot be swiped (the
     *   stated cost of the retracted zone), while the stage above it still answers.
     * TA3 (semantics): the Regent's "Adopt Reductor's": `stageZoneBottomPx(controlsSummoned = controls.up, ...)`, the zone never covers a
     *   summoned row; INV-RT-4 swallow of a not-yet-live row (R67/R71) unchanged.
     */
    @Test
    fun fadeInWindow_theRowSwallowsTapsAndSwipes_theGapAboveStillHides() {
        start(p = 1f)
        rule.runOnIdle { fadeIn.value = true }
        summonControls()
        tap(160f, 438f)
        tap(250f, 360f)
        assertNothingFired("fade-in row taps")
        assertTrue("a tap on the row does not hide", controls.up)
        swipeFrom(250f, 440f, -200f)
        assertEquals("a swipe on the row does not skip", 2, pagerState.currentPage)
        assertTrue(controls.up)
        assertNothingFired("fade-in row swipe")
        tap(40f, 300f)
        assertFalse("a tap in the gap is the stage's and hides", controls.up)
    }

    /**
     * TA1 (what tested): case 6 (fade-out window). `up` false, not touch-live, the transport still drawn (raised), p = 1: a tap on the fading
     *   play button fires nothing and SUMMONS; (controls hidden again, still fading) a horizontal swipe starting on the fading row SKIPS
     *   and summons nothing.
     * TA2 (user-observable): a tap on the controls while they fade away brings them back and presses nothing; a swipe there changes track.
     * TA3 (semantics): R77 F2 (the fading row never fires a button; the zone has its hidden extent while `controls.up` is false), R67
     *   amended.
     */
    @Test
    fun fadeOutWindow_aTapOnTheFadingRowSummons_aSwipeOnItSkips() {
        start(p = 1f)
        rule.runOnIdle { fadeOut.value = true }
        rule.waitForIdle()
        assertFalse(controls.up)
        tap(160f, 438f)
        assertEquals("the fading play button fires nothing", 0, playTaps)
        assertTrue("and the tap summoned", controls.up)
        hideControls()
        swipeFrom(250f, 440f, -200f)
        assertNotEquals("a swipe on the fading row skipped", 2, pagerState.currentPage)
        assertFalse("and summoned nothing", controls.up)
        assertNothingFired("fade-out row")
    }

    /**
     * TA1 (what tested): no state in which the zone covers a summoned row. `up` true at the fade-in (row not yet live), at descent 0 and
     *   100: a tap 1 px below the seekbar's top reaches the seekbar's swallow observer (count +1: the press got there) and not the stage
     *   (the controls are still up; a stage tap would have hidden them).
     * TA2 (user-observable): the moment the controls are summoned the stage stops short of them, so a press on the row is the row's,
     *   never a stage tap that dismisses what has just appeared.
     * TA3 (semantics): the Regent's "Adopt Reductor's" (`controlsSummoned = controls.up` in the zone's bottom lambda); R77 11.2.
     */
    @Test
    fun aSummonedRow_isNeverUnderTheZone_atFadeInZeroAndFullDescent() {
        start(p = 0f)
        rule.runOnIdle { fadeIn.value = true }
        for (p in floatArrayOf(0f, 1f)) {
            progress.floatValue = p
            rule.waitForIdle()
            summonControls()
            val seekTop = SEEK_REST_TOP + (REACH_DESCENT * p).roundToInt()
            val before = seekDowns
            tap(40f, (seekTop + 1).toFloat())
            assertEquals("p=$p: the press reached the row's observer", before + 1, seekDowns)
            assertTrue("p=$p: and was not a stage tap", controls.up)
        }
    }

    /**
     * TA1 (what tested): case 7 (lyric toggle, lyrics off; the verse host composed, measured). Controls hidden, p = 1 (host 406..470): a
     *   tap on the toggle (x = 295) fires the toggle and summons nothing; a tap elsewhere in the host's footprint summons nothing;
     *   a horizontal swipe in the footprint does not skip; a tap 1 px above the host's top (y = 405) summons, a tap 1 px below (y = 407)
     *   does not.
     * TA2 (user-observable): a listener can always turn the lyrics on; the strip where the lyric control lives is not the stage's
     *   (it neither summons nor skips); everything above it is.
     * TA3 (semantics): the ruled "Whole footprint" (F6, the Regent 2026-11-15), R77 11.2 (the cut is the verse host's measured top).
     */
    @Test
    fun lyricToggle_lyricsOff_theWholeFootprintIsOffTheStage_andTheCutIsExact() {
        start(p = 1f, verse = true)
        tap(295f, 438f)
        assertEquals("the toggle fires", 1, toggleTaps)
        assertFalse("and summons nothing", controls.up)

        tap(100f, 438f)
        assertFalse("a tap elsewhere in the footprint does not summon", controls.up)
        assertEquals(1, toggleTaps)

        swipeFrom(240f, 440f, -200f)
        assertEquals("a swipe in the footprint does not skip", 2, pagerState.currentPage)
        assertFalse(controls.up)

        tap(100f, 405f, towards = -1f)
        assertTrue("1 px above the host's top summons", controls.up)
        hideControls()
        tap(100f, 407f)
        assertFalse("1 px below does not", controls.up)
        assertEquals(0, contentTaps)
    }

    /**
     * TA1 (what tested): case 8 (band, lyrics on). Controls hidden, p = 1: a horizontal swipe starting on the band does not skip (the page
     *   stays 2) and does not scroll it; a tap on the band fires the band's own tap and does not summon (F3); a vertical swipe on the
     *   band scrolls it (its own handler still receives its gesture) and summons nothing.
     * TA2 (user-observable): the lyric area is exempt from swipes and from the summoning tap while the lyrics are up, and keeps its own
     *   scroll and tap.
     * TA3 (semantics): the Regent's "We exempt the lyric area from swipes if the lyrics are up", F3 (a tap on the band does not summon;
     *   "A tap on the lyric band: Leave it").
     */
    @Test
    fun lyricsOn_theBandTakesNoSwipeAndNoSummon_butKeepsItsOwnGestures() {
        start(p = 1f, verse = true, lyrics = true)
        swipeFrom(250f, 440f, -200f)
        assertEquals("a swipe on the band does not skip", 2, pagerState.currentPage)
        assertEquals("and does not scroll it", 0, bandScroll.value)
        assertFalse(controls.up)

        tap(150f, 438f)
        assertEquals("the band's own tap fires", 1, bandTaps)
        assertFalse("and does not summon (F3)", controls.up)

        swipeFrom(150f, 455f, 0f, -40f)
        assertTrue("the band's own vertical scroll still receives its gesture", bandScroll.value > 0)
        assertFalse("and it summons nothing", controls.up)
        assertEquals(2, pagerState.currentPage)
    }

    /**
     * TA1 (what tested): case 9. The verse host leaves composition (`verseHost` false: the host's `onDispose` reports `null`, the stored
     *   rest top returns to `NO_VERSE_HOST`): a tap in the former footprint (y = 438) that summoned nothing before now summons.
     * TA2 (user-observable): when a track has no lyric control the whole screen to its bottom edge is the stage again.
     * TA3 (semantics): R77 11.2 ("cleared when the host leaves composition"), `stageZoneBottomPx`'s `NO_VERSE_HOST` branch.
     */
    @Test
    fun verseHostLeavesComposition_theZoneReachesTheHostsBottomAgain() {
        start(p = 1f, verse = true)
        tap(100f, 438f)
        assertFalse("while the host composes the footprint is off the stage", controls.up)
        rule.runOnIdle { verseHost.value = false }
        rule.waitForIdle()
        assertEquals("cleared on dispose", NO_VERSE_HOST, verseHostRestTop.intValue)
        tap(100f, 438f)
        assertTrue("now the former footprint is the stage's", controls.up)
    }

    /**
     * TA1 (what tested): case 10. With the verse host's REST top stored (290) and the wrapper's descent (descent + drop: 0, 58, 116 at p = 0,
     *   0.5, 1) added at read, the cut is exact at every one: a tap 1 px above the host's top (290, 348, 406) summons, a tap 1 px below
     *   summons nothing. The wrapper's drop differs from the seekbar's descent, so reading the seekbar's descent would cut 8 px
     *   short at p = 0.5 and fail the "above" tap.
     * TA2 (user-observable): through the glide the stage's edge and the lyric footprint's edge never part: no stage over lyrics, no dead
     *   strip above them.
     * TA3 (semantics): R77 11.2 ("`transportDescentNowPx()` added at read, not `descentNowPx()`: the wrapper carries the R72 drop").
     */
    @Test
    fun verseHostTop_throughTheGlide_theCutIsExact_atZeroMidAndFullDescent() {
        start(p = 0f, verse = true)
        for (p in floatArrayOf(0f, 0.5f, 1f)) {
            progress.floatValue = p
            rule.waitForIdle()
            val top = WRAP_REST_TOP + (REACH_DESCENT * p).roundToInt() + (DROP * p).roundToInt()
            assertEquals("the stored rest top does not move with the glide", WRAP_REST_TOP, verseHostRestTop.intValue)
            hideControls()
            tap(100f, (top - 1).toFloat(), towards = -1f)
            assertTrue("p=$p: 1 px above the host's top ($top) summons", controls.up)
            hideControls()
            tap(100f, (top + 1).toFloat())
            assertFalse("p=$p: 1 px below does not", controls.up)
        }
    }

    /**
     * TA1 (what tested): case 11 (tablet-landscape anchor). `ChevronBelowSeekbar` on, p = 0, controls hidden, the chevron still interactive (the
     *   fade-out: chevron live, controls not): the chevron's target is at 254..298, inside the zone's rectangle (230..470); a tap on the chevron
     *   fires the chevron and does not summon; a tap beside it in the zone summons.
     * TA2 (user-observable): on tablets the chevron under the seekbar keeps working while the controls fade away; the stage does not take
     *   its tap.
     * TA3 (semantics): R77 11.2 ("the zone is composed BEFORE the floating chevron, and on the landscape-shaped canvas the chevron's
     *   below-seekbar target lies inside the zone's rectangle, so the order is load-bearing"), R70b.
     */
    @Test
    fun tabletLandscapeAnchor_theChevronFiresInsideTheZonesRectangle() {
        belowSeekbar.value = true
        chevronLiveOverride.value = true   // the fade-out: the chevron is still interactive...
        fadeOut.value = true               // ...while the controls are not touch-live
        start(p = 0f)
        assertEquals("the below-the-seekbar anchor: the scrubber's bottom", SEEK_REST_TOP + SCRUBBER_H, chevronTopRoot)
        assertFalse(controls.up)
        tap(160f, 270f)
        assertEquals("the chevron fires", 1, chevronTaps)
        assertFalse("and the stage did not take the tap", controls.up)
        tap(40f, 270f)
        assertTrue("beside it, the zone is the stage", controls.up)
        assertEquals(1, chevronTaps)
    }

    /**
     * TA1 (what tested): case 12 (a pager settle), with the main clock frozen and `animateScrollToPage(3, tween(2000))` launched so the pager is
     *   mid-scroll (`isScrollInProgress` asserted before and after): a sub-slop tap on the picker stand-in FIRES it, and (controls up) a tap on the
     *   play button FIRES it; the scroll is still in progress afterwards.
     * TA2 (user-observable): while a skip is still settling, the picker and the transport buttons answer at once; no layer eats a press that is
     *   not a stage press.
     * TA3 (semantics): R77 11.1 P0-2 (an ancestor `scrollable` on the pager's state would eat every press during every settle; the stage layers
     *   are SIBLINGS only). NOT covered: a settle started by a real swipe (the scrollable state is the same).
     */
    @Test
    fun duringAPagerSettle_theSiblingLayersDoNotEatANonStagePress() {
        start(p = 0f)
        summonControls()
        rule.mainClock.autoAdvance = false
        try {
            rule.runOnUiThread { scope.launch { pagerState.animateScrollToPage(3, animationSpec = tween(2_000)) } }
            rule.mainClock.advanceTimeBy(600)
            assertTrue("the pager is settling", pagerState.isScrollInProgress)
            tapOnFrozenClock(300f, 20f)
            assertEquals("the picker fires during a settle", 1, pickerTaps)
            assertTrue("still settling", pagerState.isScrollInProgress)
            tapOnFrozenClock(160f, 322f)
            assertEquals("play fires during a settle", 1, playTaps)
            assertTrue("still settling", pagerState.isScrollInProgress)
        } finally {
            rule.mainClock.autoAdvance = true
        }
    }

    /**
     * TA1 (what tested): case 12 (a stage tap during a settle, pinned AS IT IS). Controls hidden, the pager mid-scroll: a sub-slop tap on the
     *   container's stage host is consumed by the scrollable's own down (as on the pager today), so it summons nothing and fires nothing.
     * TA2 (user-observable): a tap that lands while a skip is still settling is absorbed by the settle (it does not pop the controls up in the
     *   middle of the skip), exactly as touching the art during a settle behaves in the normal player.
     * TA3 (semantics): R77 11.2 (the stage layers use the pager's own `scrollable`, so they inherit its settle behaviour; "pin that as it is, do
     *   not assert a summon"). If a platform change lets the tap through this test fails and the doc's 9.5 line is to be re-read.
     */
    @Test
    fun duringAPagerSettle_aStageTapIsConsumedByTheScrollable_asOnThePagerToday() {
        start(p = 0f)
        rule.mainClock.autoAdvance = false
        try {
            rule.runOnUiThread { scope.launch { pagerState.animateScrollToPage(3, animationSpec = tween(2_000)) } }
            rule.mainClock.advanceTimeBy(600)
            assertTrue("the pager is settling", pagerState.isScrollInProgress)
            tapOnFrozenClock(100f, 100f)
            assertFalse("the settle consumed the stage tap: no summon", controls.up)
            assertEquals("and no hide/toggle either (hidden stays hidden)", 0, contentTaps)
        } finally {
            rule.mainClock.autoAdvance = true
        }
    }

    /**
     * TA1 (what tested): case 13. Controls hidden, p = 1: a drag begins in the lower zone (down at (250, 300), 40 px of move), a summon LANDS
     *   mid-drag (the zone's bottom edge shrinks from the host's bottom to the seekbar's top, y 330), the drag continues (180 px more) and ends:
     *   the pager left page 2. After it, a tap on the seekbar (y 360, below the shrunken zone) fires the scrub, which shows the zone did shrink.
     * TA2 (user-observable): a swipe that is under way when the controls appear (a pause edge, a timer) is not dropped.
     * TA3 (semantics): R77 11.2 ("the zone never leaves composition mid-gesture: it only moves its bottom edge").
     */
    @Test
    fun aDragInTheZone_survivesASummonLandingMidDrag() {
        start(p = 1f)
        rule.onRoot().performTouchInput {
            down(Offset(250f, 300f))
            moveBy(Offset(-40f, 0f))
        }
        rule.runOnUiThread { controls.summon() }
        rule.waitForIdle()
        assertTrue("the summon landed", controls.up)
        rule.onRoot().performTouchInput {
            moveBy(Offset(-90f, 0f))
            moveBy(Offset(-90f, 0f))
            up()
        }
        rule.waitForIdle()
        assertNotEquals("the drag survived and skipped", 2, pagerState.currentPage)
        tap(250f, 360f)
        assertEquals("the zone shrank to the seekbar's top: the seekbar's scrub answers", 1, scrubTaps)
    }

    /**
     * TA1 (what tested): case 14 (INV-RT-1). Stage hosts composed vs not (`stageGestures == null`), at descent 0 and 100: the header Box's size,
     *   the container's size and position, the seekbar's root position and the host's size are IDENTICAL; the header is its content's height
     *   (`matchParentSize` adds none).
     * TA2 (user-observable): the stage spreading over the whole screen moves and resizes nothing: art, header and controls are exactly where
     *   they were.
     * TA3 (semantics): INV-RT-1 (layout identity), R77 11.2 ("pinned by a test that the stage nodes add no size").
     */
    @Test
    fun theStageNodesAddNoSize() {
        start(p = 0f)
        for (p in floatArrayOf(0f, 1f)) {
            progress.floatValue = p
            rule.runOnIdle { stageOn.value = true }
            rule.waitForIdle()
            val withStage = listOf(headerSize, containerTopRoot.intValue, containerHeight.intValue, seekRootTop, hostSize)
            rule.runOnIdle { stageOn.value = false }
            rule.waitForIdle()
            val without = listOf(headerSize, containerTopRoot.intValue, containerHeight.intValue, seekRootTop, hostSize)
            assertEquals("p=$p: identical with and without the stage hosts", without, withStage)
            assertEquals("the header is its content's height", HEADER_H, headerSize.height)
        }
    }

    /**
     * TA1 (what tested): case 15 (the sanity control). Outside LUMINOUS (no stage hosts, no LUMINOUS touch branches, no chevron): a tap on the
     *   page content reaches the page, on the picker the picker, on the seekbar the scrub (and the seekbar's observer), on the transport the play
     *   button; a tap on the disabled chevron stand-in does nothing (it swallows); a swipe in the container is the pager's own; nothing summons.
     * TA2 (user-observable): the normal and collapsed players are exactly what they were.
     * TA3 (semantics): INV-RT-7 / P15 (nothing outside LUMINOUS changes), and it proves the replica itself adds no pointer node: the observers count
     *   here, so the zeros in the other cases are not vacuous.
     */
    @Test
    fun outsideLuminous_noStageHostsAreComposed_tapsReachWhatTheyReached() {
        start(p = 0f, stage = false, luminous = false)
        tap(100f, 100f)
        assertEquals("the page content", 1, contentTaps)
        tap(300f, 20f)
        assertEquals("the picker", 1, pickerTaps)
        tap(20f, 20f)
        assertEquals("the disabled chevron swallows", 0, standInChevronTaps)
        tap(160f, 260f)
        assertEquals("the scrub", 1, scrubTaps)
        assertEquals("the seekbar's observer saw the press", 1, seekDowns)
        tap(160f, 322f)
        assertEquals("the play button", 1, playTaps)
        assertEquals("the transport's observer saw the press", 1, transportDowns)
        assertEquals(0, chevronTaps)
        assertFalse("nothing summons outside LUMINOUS", controls.up)
        swipeFrom(250f, 100f, -200f)
        assertNotEquals("the pager's own scroll still works", 2, pagerState.currentPage)
    }

    /**
     * TA1 (what tested): the host-to-root conversion, numerically. The whole replica is placed under a 30 px top spacer (so `hostTopRoot` is 30,
     *   not 0; the root-space tops of the seekbar and the wrapper are unchanged, the container is 30 px shorter), p = 1, verse host composed.
     *   Controls up: a tap 1 px above the seekbar's root top (329) hides them (the stage), 1 px below (331) fires the scrub. Controls hidden: a tap
     *   1 px above the verse host's root top (405) summons, 1 px below (407) does not.
     * TA2 (user-observable): the stage's edges stay exact to the pixel wherever the screen's content sits in the window (below a status-bar inset
     *   or any parent offset).
     * TA3 (semantics): R77 11.2 ("the zone is placed in the host's coordinates: subtract `chevronHostRootTopPx`"): both `- hostTopRoot`
     *   conversions of the bottom lambda, which a host at the root's origin cannot exercise.
     */
    @Test
    fun theZonesCutsStayExact_whenTheHostIsOffsetFromTheRoot() {
        start(p = 1f, verse = true, hostOffset = 30)
        assertEquals("the seekbar's root top at full descent", SEEK_REST_TOP + REACH_DESCENT, seekRootTop)
        summonControls()
        val scrubBefore = scrubTaps
        tap(40f, (seekRootTop - 1).toFloat(), towards = -1f)
        assertFalse("1 px above the seekbar's root top is the stage's (hides)", controls.up)
        assertEquals(scrubBefore, scrubTaps)
        summonControls()
        tap(40f, (seekRootTop + 1).toFloat())
        assertEquals("1 px below is the seekbar's", scrubBefore + 1, scrubTaps)
        assertTrue(controls.up)

        hideControls()
        val verseTop = WRAP_REST_TOP + REACH_DESCENT + DROP
        tap(100f, (verseTop - 1).toFloat(), towards = -1f)
        assertTrue("1 px above the verse host's root top summons", controls.up)
        hideControls()
        tap(100f, (verseTop + 1).toFloat())
        assertFalse("1 px below does not", controls.up)
    }

    /**
     * TA1 (what tested): the pager predicate off (`enabled = false` on the stage gestures, the screen's `pagerScrollEnabled` false, e.g. no
     *   session). Controls hidden, p = 1: a horizontal swipe in the lower zone and one on the header row leave the pager on page 2, while a tap
     *   in the zone still summons.
     * TA2 (user-observable): with nothing to skip to, swiping the immersive screen moves nothing, but tapping still brings the controls up.
     * TA3 (semantics): R77 (the stage hosts share the pager's own scroll predicate, so one gate governs the pager and the stage), L5 (one skip
     *   path).
     */
    @Test
    fun withThePagerPredicateOff_theStageDoesNotScrollThePager_butATapStillSummons() {
        start(p = 1f)
        rule.runOnIdle { stageEnabled.value = false }
        rule.waitForIdle()
        swipeFrom(250f, 430f, -200f)
        assertEquals("a swipe in the zone does not move the pager", 2, pagerState.currentPage)
        swipeFrom(250f, 20f, -200f)
        assertEquals("nor does one on the header", 2, pagerState.currentPage)
        // Observed: with the scrollable disabled nothing consumes the drag, so the stage's tap detector (no slop test) reads the swipe as a tap and toggles the controls.
        // That is the unchanged behaviour of `detectTapGestures`; this test pins only the pager, so reset the controls before the tap check.
        hideControls()
        tap(100f, 430f)
        assertTrue("a tap still summons", controls.up)
    }

    /**
     * TA1 (what tested): R77 cure 1 (the widened ring), on a seekbar whose POINTER node is 24 px tall (the tablet figure, under the framework's
     *   48 px minimum, no `minimumInteractiveComponentSize`, like the real seek Box); p = 1 (seekbar top 330), controls up, the zone passes
     *   `seekbarRingPx = widenedRingPx(24, minimum)` = 12 exactly as the screen does. (a) A horizontal drag begun 6 px above the seekbar's top
     *   (inside the ring) SCRUBS (the stand-in's drag total moves) and the pager does not move; (b) a tap there fires the scrub and does
     *   NOT hide the controls; (c) a tap just above the ring (ring + 1 px above the top, y 317) is a stage tap and hides, and a swipe from
     *   there skips. (The ring is exercised at a nonzero descent: at descent 0 the container's own stage host covers it, a direct hit.)
     * TA2 (user-observable): a drag begun just above the seek track scrubs instead of skipping, and a tap there does not dismiss the controls;
     *   above that band the stage answers as before.
     * TA3 (semantics): R77 cure 1 ("Send both", the Regent 2026-11-15): the zone ends where the seekbar's own touch target begins. See
     *   the control test below, which removes the ring and shows (a) become a skip.
     */
    @Test
    fun theWidenedRing_aDragJustAboveTheTrackScrubs_aTapDoesNotHide_aboveItTheStageAnswers() {
        seekPointerH.intValue = 24
        start(p = 1f)
        summonControls()
        val seekTop = SEEK_REST_TOP + REACH_DESCENT
        assertEquals(seekTop, seekRootTop)

        swipeFrom(250f, (seekTop - 6).toFloat(), -200f)
        assertTrue("(a) the drag inside the ring scrubbed", scrubDragPx < 0f)
        assertEquals("(a) and did not skip", 2, pagerState.currentPage)
        assertTrue(controls.up)

        val tapsBefore = scrubTaps
        tap(40f, (seekTop - 6).toFloat(), towards = -1f)
        assertEquals("(b) a tap in the ring fires the scrub", tapsBefore + 1, scrubTaps)
        assertTrue("(b) and does not hide the controls", controls.up)

        tap(40f, (seekTop - 12 - 1).toFloat(), towards = -1f)
        assertFalse("(c) a tap just above the ring is a stage tap: it hides", controls.up)
        summonControls()
        scrubDragPx = 0f
        swipeFrom(250f, (seekTop - 12 - 1).toFloat(), -200f)
        assertNotEquals("(c) a swipe just above the ring skips", 2, pagerState.currentPage)
        assertEquals("(c) and the scrub saw nothing", 0f, scrubDragPx, 0f)
    }

    /**
     * TA1 (what tested): the positive control for the ring test: the same host, the same 24 px pointer node, controls up, p = 1, but the zone
     *   passes `seekbarRingPx = 0` (the sealed behaviour). A horizontal drag begun 6 px above the seekbar's top is now a SKIP (the pager
     *   leaves page 2) and the scrub's drag total stays 0; a tap there hides the controls.
     * TA2 (user-observable): this is the defect the ring cures: a drag begun just above the track skipped the song and a tap dismissed the
     *   controls.
     * TA3 (semantics): R77 cure 1; it proves the ring test can fail (the zone, a later sibling ending at the seekbar's drawn top, is hit
     *   directly in the ring and the framework's widening of the seek Box does not apply there).
     */
    @Test
    fun theWidenedRing_control_withoutTheRing_aDragJustAboveTheTrackSkips_aTapHides() {
        seekPointerH.intValue = 24
        ringOn.value = false
        start(p = 1f)
        summonControls()
        val seekTop = SEEK_REST_TOP + REACH_DESCENT
        swipeFrom(250f, (seekTop - 6).toFloat(), -200f)
        assertNotEquals("without the ring the drag skips", 2, pagerState.currentPage)
        assertEquals("and does not scrub", 0f, scrubDragPx, 0f)
        recentre()
        tap(40f, (seekTop - 6).toFloat(), towards = -1f)
        assertFalse("and a tap there hides the controls", controls.up)
        assertEquals(0, scrubTaps)
    }

    /**
     * TA1 (what tested): the ring in the REAL slider's structure (the screen's LUMINOUS touch branch on the OUTER 60 px node, the parent of
     *   the seek Box; the 24 px seek Box is its first child with only the scrub's detectors; a label-height spacer below); p = 1 (seek node
     *   top 330, ring 318..330), controls up and touch-live (the parent carries `summonOnDown`). A horizontal drag begun 6 px above the seek
     *   node's top SCRUBS and the pager does not move. OBSERVED, pinned as the framework's behaviour (compose-ui 1.10.5 hit test): see the
     *   assertions on the parent's observer and `touchStamp` below.
     * TA2 (user-observable): in the real structure a drag begun just above the track scrubs; the pager does not move.
     * TA3 (semantics): R77 cure 1 in the real structure (Logis / Scrutator fidelity gap). The observer outcome is an observed framework behaviour,
     *   not a ruling.
     */
    @Test
    fun theRingInTheRealStructure_live_aDragScrubs_andTheParentObserverOutcomeIsPinned() {
        parentShaped.value = true
        seekPointerH.intValue = 24
        start(p = 1f)
        summonControls()
        val seekTop = SEEK_REST_TOP + REACH_DESCENT
        val stampBefore = controls.touchStamp
        swipeFrom(250f, (seekTop - 6).toFloat(), -200f)
        assertTrue("the drag inside the ring scrubbed", scrubDragPx < 0f)
        assertEquals("and did not skip", 2, pagerState.currentPage)
        assertTrue(controls.up)
        // Observed framework behaviour (see the report): whether the parent's observer is in the hit path for a ring touch.
        assertEquals("OBSERVED: the parent's observer did not see the ring press", 0, seekDowns)
        assertEquals("OBSERVED: and the hide timer was not restarted by it", stampBefore, controls.touchStamp)
    }

    /**
     * TA1 (what tested): the ring during the FADE-IN in the real structure (`up` true, not touch-live: the parent swallows), p = 1: a horizontal
     *   drag and a tap begun in the ring. OBSERVED, pinned: whether the seek node's scrub/tap fire (the parent's swallow bypassed) or nothing
     *   happens; in either case the controls stay up and the pager does not move.
     * TA2 (user-observable): in the first moments after the controls start to appear, a touch in the thin band above the track behaves as
     *   pinned here (an observed framework behaviour), and never skips or dismisses.
     * TA3 (semantics): R77 cure 1 / the Regent's "Adopt Reductor's" (the zone has retracted to the ring's top while `up`); INV-RT-4 swallow
     *   of a not-yet-live row. The outcome is observed, not ruled.
     */
    @Test
    fun theRingInTheRealStructure_fadeIn_aDragAndATapInTheRing_areAsObserved() {
        parentShaped.value = true
        seekPointerH.intValue = 24
        start(p = 1f)
        rule.runOnIdle { fadeIn.value = true }
        summonControls()
        val seekTop = SEEK_REST_TOP + REACH_DESCENT
        swipeFrom(250f, (seekTop - 6).toFloat(), -200f)
        assertEquals("the pager does not move", 2, pagerState.currentPage)
        assertTrue("the controls stay up", controls.up)
        assertTrue("OBSERVED: the ring drag reached the seek node (the parent's swallow is bypassed)", scrubDragPx < 0f)
        val tapsBefore = scrubTaps
        tap(40f, (seekTop - 6).toFloat(), towards = -1f)
        assertTrue("the controls stay up after the tap", controls.up)
        assertEquals("OBSERVED: the ring tap fired the scrub", tapsBefore + 1, scrubTaps)
        assertEquals("OBSERVED: the parent's observer saw nothing", 0, seekDowns)
    }

    /**
     * TA1 (what tested): in the real structure during the fade-in, a drag begun INSIDE the seek node's own bounds (y 340, the node spans
     *   330..354) is swallowed by the parent (in the hit path for an in-bounds touch): the scrub does not fire, the pager does not move, the
     *   controls stay up, and the parent's observer saw the press.
     * TA2 (user-observable): a row that is still fading in cannot be scrubbed.
     * TA3 (semantics): R67 / R71 (the not-yet-live swallow), INV-RT-4; the contrast with the ring test above shows the swallow applies to
     *   in-bounds touches only.
     */
    @Test
    fun theRingInTheRealStructure_fadeIn_aDragInsideTheSeekNodeIsSwallowed() {
        parentShaped.value = true
        seekPointerH.intValue = 24
        start(p = 1f)
        rule.runOnIdle { fadeIn.value = true }
        summonControls()
        val seekTop = SEEK_REST_TOP + REACH_DESCENT
        swipeFrom(250f, (seekTop + 10).toFloat(), -200f)
        assertEquals("the scrub did not fire", 0f, scrubDragPx, 0f)
        assertEquals("the pager does not move", 2, pagerState.currentPage)
        assertTrue(controls.up)
        assertTrue("the parent's swallow saw the press", seekDowns >= 1)
    }

    private companion object {
        const val HOST_H = 470
        const val HEADER_H = 40
        const val SEEK_H = 60
        const val WRAP_H = 64
        const val SPACER_H = 116
        const val CONTAINER_H = HOST_H - HEADER_H - SEEK_H - WRAP_H - SPACER_H     // 190
        const val SEEK_REST_TOP = HEADER_H + CONTAINER_H                            // 230
        const val WRAP_REST_TOP = SEEK_REST_TOP + SEEK_H                            // 290
        const val REACH_DESCENT = 100
        const val DROP = 16
        const val SCRUBBER_H = 24
        const val TRANSPORT_ROW_INSET = 8
    }
}
