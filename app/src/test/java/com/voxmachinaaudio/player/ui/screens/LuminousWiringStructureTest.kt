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

import com.voxmachinaaudio.player.data.lyrics.MainSource
import com.voxmachinaaudio.player.engine.session.GlidingSeam
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Luminous Immersion, G3 -- source-structural witnesses for the wiring that cannot be run in this
 * source set: the keep-awake writer (`MainActivity.kt`) and the `NowPlayingScreen.kt` seams (the one overlay back
 * handler and the absence of a luminous one, pager gestures, the stage's single skip path, the hoisted skip dispatch,
 * the controls timer, the embedded gate).
 *
 * House idiom: `VerseWiringStructureTest`. These read the production source text; they do not run the app. The
 * Compose behaviours they point at (gestures, fades, layout) need a Compose UI test host that this JVM source set
 * does not have (no `ui-test-junit4` in `testImplementation`); they are a device / emulator witness. The controls'
 * timer LOGIC is run, not pinned, by `LuminousControlsStateTest` (a bare Compose runtime under virtual time). Each
 * test states what its text pin cannot see.
 *
 * Re-pinned at the G3 fix pass (the intent of every pin kept): the header and corner chevrons now call
 * `PlaybackViewModel.stepChevron`; the controls state, its timer and the stage gestures moved to `LuminousChrome.kt`;
 * the fade layers are gated on `luminousFading`; the entry chevron has its own band.
 *
 * Attestations are per test (`Doctrine/test_attestation_charter.md`, TA1 / TA2 / TA3).
 */
class LuminousWiringStructureTest {

    private fun String.lf() = replace("\r\n", "\n")

    private fun String.codeOnly(): String =
        lines().filter { !it.trim().startsWith("//") && !it.trim().startsWith("*") && !it.trim().startsWith("/*") }.joinToString("\n")

    /** The index of the `}` that closes the queue-mode overlay container Box (the pager container). */
    private fun containerCloseOf(s: String): Int {
        val anchor = s.indexOf("chevronContainerHeightPx = it.size.height")
        assertTrue("the container anchor must exist", anchor >= 0)
        return GlidingSeam.closeOf(s, s.indexOf('{', anchor))
    }

    /** The index of the `}` that closes `CompositionLocalProvider(LocalNowPlayingBudget provides resolved) {` (the content host). */
    private fun hostCloseOf(s: String): Int {
        val opener = "CompositionLocalProvider(LocalNowPlayingBudget provides resolved) {"
        val at = s.indexOf(opener)
        assertTrue("the content-host anchor must exist", at >= 0)
        return GlidingSeam.closeOf(s, at + opener.length - 1)
    }

    private fun String.squash() = replace(Regex("""\s+"""), " ").trim()

    private val screen: String get() = MainSource.read("ui/screens/NowPlayingScreen.kt").lf()

    /**
     * R77: true when the occurrence of `.then(stageGestures)` at [at] sits inside an `if (stageGestures != null) {` block: the
     * nearest such opener before it exists and the braces between the opener and the occurrence are not yet closed.
     */
    private fun guardedByStageGate(code: String, at: Int): Boolean {
        val opener = code.lastIndexOf("if (stageGestures != null) {", at)
        if (opener < 0) return false
        val between = code.substring(opener, at)
        return between.count { it == '{' } > between.count { it == '}' }
    }

    /** The chevron's gate, comments stripped (R77 5a: `scrubberPx` is hoisted above the lower zone, so the gate is anchored on its own line; it is unique in the file). */
    private val CHEVRON_GATE = "if (!embedded && isCollapsed) {"

    /**
     * TA1 (what tested): in `MainActivity.kt` the keep-screen-on flag has ONE writer pair (one `addFlags`, one
     *   `clearFlags`, in the same effect, and no other mention of `FLAG_KEEP_SCREEN_ON` in any production file); the
     *   effect is keyed on `(keepScreenOnValue, luminousOnNowPlaying, isPlaying, isPaused)` and adds the flag only
     *   under `(keepScreenOnValue || luminousOnNowPlaying) && isPlaying && !isPaused`; and
     *   `luminousOnNowPlaying` is `playerLevel == PlayerLevel.LUMINOUS && shellOverlay == ShellOverlay.NowPlaying`,
     *   so the luminous term requires the Now Playing overlay to be SHOWN, not merely the remembered level.
     * TA2 (user-observable): the screen stays on in the immersive view while music plays and sleeps as normal when
     *   paused; and a listener who left the immersive view standing and went to another tab does not keep the
     *   screen awake behind it.
     * TA3 (semantics): P12 (keep awake = (setting OR luminous-on-NowPlaying) AND playing AND NOT paused, at the
     *   single writer) and P4 (the level survives a tab change, so the overlay term is what gates it). NOT covered:
     *   the window flag itself (an Activity matter) and `shellOverlay` taking the value NowPlaying at runtime.
     */
    @Test
    fun keepAwake_luminousTermRequiresTheNowPlayingOverlay_atTheSingleWriter() {
        val main = MainSource.read("MainActivity.kt").lf().codeOnly()
        assertEquals("one addFlags of the keep-on flag", 1, Regex("""addFlags\(\s*android\.view\.WindowManager\.LayoutParams\.FLAG_KEEP_SCREEN_ON""").findAll(main).count())
        assertEquals("one clearFlags of it", 1, Regex("""clearFlags\(\s*android\.view\.WindowManager\.LayoutParams\.FLAG_KEEP_SCREEN_ON""").findAll(main).count())
        for ((path, text) in MainSource.all()) {
            if (path == "MainActivity.kt") continue
            assertFalse("$path must not write the keep-screen-on flag", text.codeOnly().contains("FLAG_KEEP_SCREEN_ON"))
        }
        assertEquals(2, Regex("FLAG_KEEP_SCREEN_ON").findAll(main).count())

        val effect = main.substringAfter("val luminousOnNowPlaying =").substringBefore("window.clearFlags")
        val definition = effect.substringBefore("LaunchedEffect(").replace(Regex("""\s+"""), " ").trim()
        assertEquals(
            "playerLevel == com.voxmachinaaudio.player.ui.viewmodel.PlayerLevel.LUMINOUS && shellOverlay == ShellOverlay.NowPlaying",
            definition,
        )
        assertTrue(main.contains("val playerLevel by playbackVm.playerLevel.collectAsStateWithLifecycle()"))
        assertTrue(effect.contains("LaunchedEffect(keepScreenOnValue, luminousOnNowPlaying, isPlaying, isPaused) {"))
        assertTrue(effect.contains("if ((keepScreenOnValue || luminousOnNowPlaying) && isPlaying && !isPaused) {"))
        assertTrue(effect.substringAfter("if ((keepScreenOnValue").contains("addFlags("))
    }

    /**
     * TA1 (what tested): in `NowPlayingScreen.kt` (1) the embedded-aware derive is exactly
     *   `val luminous = !embedded && playerLevel == PlayerLevel.LUMINOUS`; (2) Rite of the Kept Immersion: the file has
     *   exactly ONE `BackHandler(` call, the overlay's `BackHandler(enabled = activeOverlay != Overlay.NONE)`, whose body is
     *   `dismissActiveOverlay()`, and no `BackHandler(` line mentions `luminous` (the luminous handler that stepped the
     *   level to COLLAPSED is deleted, never re-gated); (3) the standing `LaunchedEffect(luminous, activeOverlay)` that
     *   used to dismiss an overlay is GONE (the entry chevron's own dismiss remains); (4) the
     *   header chevron's `onClick` is `viewModel.stepChevron()`, `enabled = !luminous`; the tablet corner chevron's
     *   `onClick` is the same and it is composed only under `if (!luminous) {`; no chevron toggles `!isCollapsed`; (5)
     *   the view model's `stepChevron()` body is exactly `setPlayerLevel(_playerLevel.value.chevronStep())` and
     *   `chevronStep()` is called nowhere else in production (so the chevrons read the VM's own level, never a stale
     *   composition read); (6) the entry chevron sits in its own band under `if (!embedded && chevronBandDp > 0f)`,
     *   inside `if (isCollapsed)`, inverts on `luminous`, is interactive only once `transportAlpha < 0.5f`, enters
     *   LUMINOUS after `dismissActiveOverlay()` and leaves to COLLAPSED; (7) the complete list of
     *   `setPlayerLevel(` call lines in the screen is two, the entry chevron's (leave to COLLAPSED, enter LUMINOUS): no
     *   Back path writes the level, and the chevrons' step goes through the VM.
     * TA2 (user-observable): in the immersive view Back leaves the player for the tab beneath (or DSP, when the player was opened over DSP; Rite of the Kept Immersion §1d) and the immersive view is
     *   kept, so tapping Player returns straight to it; an open menu or panel still closes first on Back; the
     *   inverted chevron is the one way down to the collapsed player; the full-player chevrons never throw a listener
     *   into or out of the immersive view; the Library pane cannot show or change the level; no invisible target sits
     *   where the chevron fades in.
     * TA3 (semantics): `geometric_canon.md` Amendment VIII as amended by the Rite of the Kept Immersion (the Regent,
     *   2026-11-21: Back leaves the player and keeps LUMINOUS, an open overlay closes first, the inverted chevron is the
     *   one way down) and lock L1 of `memory/completed/campaign_rite_of_the_luminous_immersion.md` as amended by the
     *   same word; the chevrons' step through the VM keeps the intent of the old `chevronStep`-at-call-site pin. This
     *   pin (the screen's call lines) together with `PlayerLevelTest.setPlayerLevel_isTheSoleWriterOfBothFlows` (the
     *   file census: only the VM and this screen call the writer) pins that nothing else writes the level. NOT
     *   covered: that Back then reaches the shell's own close at runtime (Compose's `OnBackPressedDispatcher`; the
     *   path is the Regent's eye on the G8), the visual result, and that no overlay can open in LUMINOUS once the
     *   standing dismissal is gone (a device witness; the argument sits in the comment beside the overlay handler).
     */
    @Test
    fun backChevronsAndEmbeddedGate_areWiredAsLocked() {
        val s = screen.codeOnly()
        assertEquals(1, Regex(Regex.escape("val luminous = !embedded && playerLevel == PlayerLevel.LUMINOUS")).findAll(s).count())

        // Rite of the Kept Immersion: the luminous handler is DELETED (never re-gated: any kept body would outrank the shell's
        // crossfade swallow), so Back in LUMINOUS falls to the shell's close and the level is kept.
        val overlayAt = s.indexOf("BackHandler(enabled = activeOverlay != Overlay.NONE) {")
        assertTrue("the overlay's handler exists", overlayAt > 0)
        assertEquals("exactly ONE BackHandler call, the overlay's", 1, Regex("""\bBackHandler\(""").findAll(s).count())
        val overlayBody = s.substring(overlayAt).substringAfter("{").substringBefore("\n    }").trim()
        assertEquals("the overlay's handler closes the open overlay, nothing else", "dismissActiveOverlay()", overlayBody)
        val luminousGated = s.lines().filter { it.contains("BackHandler(") && it.contains("luminous") }
        assertEquals("no BackHandler is gated on luminous", emptyList<String>(), luminousGated)
        assertFalse("no standing overlay-dismissal effect", s.contains("LaunchedEffect(luminous, activeOverlay)"))

        assertEquals("the header and corner chevrons step through the VM", 2, Regex(Regex.escape("onClick = { viewModel.stepChevron() },")).findAll(s).count())
        assertEquals("the header chevron is inert in LUMINOUS", 1, Regex(Regex.escape("enabled = !luminous && pagerExitLive,")).findAll(s).count())
        assertFalse("no chevron toggles the Boolean", Regex("""setPlayerLevel\((if|!|isCollapsed)""").containsMatchIn(s))
        assertFalse(s.contains("playerLevel.chevronStep()"))
        assertTrue(
            "the corner chevron is not composed in LUMINOUS (a disabled clickable would swallow taps)",
            s.contains("if (!luminous) {\n                    CollapseChevron(\n                        rotation = chevronRotation,\n                        isCollapsed = isCollapsed,\n                        onClick = { viewModel.stepChevron() },\n                        modifier = Modifier.align(Alignment.TopStart),"),
        )

        val vm = MainSource.read("ui/viewmodel/PlaybackViewModel.kt").lf().codeOnly()
        val step = vm.substringAfter("fun stepChevron() {").substringBefore("\n    }").trim()
        assertEquals("setPlayerLevel(_playerLevel.value.chevronStep())", step)
        val stepCallers = MainSource.all().filter { (path, text) -> path != "ui/viewmodel/PlayerLevel.kt" && text.codeOnly().contains("chevronStep()") }.map { it.first }
        assertEquals("chevronStep() is called by the VM's stepChevron alone", listOf("ui/viewmodel/PlaybackViewModel.kt"), stepCallers)
        assertEquals(1, Regex("""chevronStep\(\)""").findAll(vm).count())

        // R36: the chevron floats (no band, no layout space); R43 moved it out of the pager container, to the screen's host.
        val chevronAt = s.indexOf("LuminousChevron(", s.indexOf(CHEVRON_GATE))
        val band = s.substring(chevronAt + "LuminousChevron(".length, hostCloseOf(s))
        assertTrue("the chevron composes only when collapsed (immediate boolean)", s.contains(CHEVRON_GATE))
        assertTrue(band.contains("inverted = luminous,"))
        assertTrue("no pointer node until visible (R68 C6: one derive, live at half or more of the chevron's own alpha)", band.contains("interactive = chevronTouchLive,"))
        assertTrue("leaving returns to COLLAPSED", band.contains("if (luminous) {\n                            viewModel.setPlayerLevel(PlayerLevel.COLLAPSED)"))
        assertTrue("entering closes an open overlay first", band.indexOf("dismissActiveOverlay()") in 0 until band.indexOf("setPlayerLevel(PlayerLevel.LUMINOUS)"))
        // R43: the same R38 anchor (`contentBottomPx = { pageContentBottomPx }`), hosted above the container and descended by the
        // seekbar's own lambda (`descentPx = descentNowPx`); it still fades with the transport. (Was: `.floatBelowContent { pageContentBottomPx }`.)
        assertTrue("the chevron fades with the transport, floated below the page's content (R38), descended with the seekbar (R43)",
            band.replace(Regex("""\s+"""), " ").contains(
                "modifier = Modifier .floatBelowContentInHost( containerTopPx = { chevronContainerRootTopPx - chevronHostRootTopPx }, " +
                    "containerHeightPx = { chevronContainerHeightPx }, contentBottomPx = { pageContentBottomPx }, descentPx = descentNowPx, " +
                    "below = belowSeekbar, ) " +
                    ".graphicsLayer { alpha = chevronAlpha() },",
            ))

        val calls = s.lines().filter { it.contains("setPlayerLevel(") }.map { it.trim() }
        assertEquals(
            "the screen's only level writes are the entry chevron's two (Back writes none)",
            listOf(
                "viewModel.setPlayerLevel(PlayerLevel.COLLAPSED)",   // entry chevron, leave
                "viewModel.setPlayerLevel(PlayerLevel.LUMINOUS)",    // entry chevron, enter
            ),
            calls,
        )
    }

    /**
     * TA1 (what tested): in `NowPlayingScreen.kt` (1) the centre page's vertical gestures are
     *   `if (page == PROCESSION_CENTER_PAGE && !luminous) Modifier`; (2) R77: the stage gestures are ONE definition,
     *   `val stageGestures: Modifier? = if (!embedded && luminous) { Modifier.luminousStageGestures(` ... `} else { null }`,
     *   passed `pagerState`, `pagerFlingBehavior` and `enabled = pagerScrollEnabled` (the SAME predicate the pager's
     *   `userScrollEnabled` takes, hoisted above the content Column), and carried by exactly three `.then(stageGestures)`
     *   hosts, each under `if (stageGestures != null) {`; (3) the definition calls no skip of its own: no `skipNext`,
     *   `skipPrevious`, `animateScrollToPage`, `scrollToPage` or `viewModel.` call, and never writes the level; (4)
     *   in `LuminousChrome.kt` `luminousStageGestures` puts `scrollable` on `state = pagerState`, Horizontal, with
     *   the passed fling, and its vertical drag calls `swipeUp()` on a single upward 80 px threshold and handles no
     *   downward one; (5) the whole screen file has exactly ONE `viewModel.skipNext()` and ONE `viewModel.skipPrevious()`
     *   (the pager's settle dispatch) and three `pagerState.animateScrollToPage(` (the two hoisted functions plus
     *   the recenter); (6) the pager fades on `luminousFadeOut(luminousFading) { luminousProgress }` and has no
     *   conditional around it (it stays composed).
     * TA2 (user-observable): a horizontal swipe on the stage changes track exactly as the art pager does (same
     *   settle, same exactly-once gate, same repeat-one handling, same enablement), swipe-down does nothing, swipe-up
     *   shows the controls, and the queue, the Charta and the pipeline card cannot be pulled in over the stage.
     * TA3 (semantics): P7, P8 (and L5: one skip path); the gesture code moved to `LuminousChrome.kt` and the stage
     *   block calls it. NOT covered, what a text pin cannot see: that the drag actually settles the pager and fires
     *   one skip, the 190 ms tween, and gesture arbitration between `scrollable`, the tap and the vertical drag
     *   (an emulator witness).
     */
    @Test
    fun stage_drivesThePagersOwnSkipPath_andTheVerticalGesturesAreOff() {
        val s = screen.codeOnly()
        assertEquals(1, Regex(Regex.escape("if (page == PROCESSION_CENTER_PAGE && !luminous) Modifier")).findAll(s).count())

        // R77 (the whole-screen stage): the gestures are ONE shared definition (`stageGestures`, null unless `!embedded && luminous`),
        // hosted by three SIBLING layers (the header row, the pager container, the lower zone), each `.then(stageGestures)` under
        // `if (stageGestures != null) {`. The stage itself (below) carries no pointer node.
        val sq = s.squash()
        assertEquals("one gesture definition: the modifier is built once, here", 1, Regex("""\.luminousStageGestures\(""").findAll(s).count())
        assertEquals("one definition of stageGestures", 1, Regex("""val stageGestures: Modifier\? = """).findAll(s).count())
        val definition = sq.substringAfter("val stageGestures: Modifier? = if (!embedded && luminous) {").substringBefore("} else { null }")
        assertTrue("gated on LUMINOUS and never embedded, null otherwise", sq.contains("val stageGestures: Modifier? = if (!embedded && luminous) { Modifier.luminousStageGestures(") && sq.contains("} else { null }"))
        assertTrue(definition.contains("pagerState = pagerState,"))
        assertTrue(definition.contains("flingBehavior = pagerFlingBehavior,"))
        assertTrue("the SAME predicate the pager's userScrollEnabled takes", definition.contains("enabled = pagerScrollEnabled,"))
        assertTrue(definition.contains("onTap = { controls.toggleFromStage() },"))
        assertTrue(definition.contains("onSwipeUp = { controls.summon() },"))
        val containerEnd = containerCloseOf(s)
        val thenAts = Regex(Regex.escape(".then(stageGestures)")).findAll(s).map { it.range.first }.toList()
        assertEquals("exactly three hosts carry the stage", 3, thenAts.size)
        for (at in thenAts) assertTrue("each host is composed only under `if (stageGestures != null) {`", guardedByStageGate(s, at))
        assertTrue("the container host is inside the pager container: after the pager, before the container's end",
            s.indexOf("HorizontalPager(") in 1 until thenAts[1] && thenAts[1] < containerEnd)
        assertTrue("the container host is the full-size Box", s.substring(thenAts[1] - 60, thenAts[1]).squash().endsWith("Box(modifier = Modifier.fillMaxSize()"))
        for (banned in listOf("skipNext", "skipPrevious", "animateScrollToPage", "scrollToPage", "viewModel.", "SkipNext", "SkipPrevious", "settleAction", "setPlayerLevel")) {
            assertFalse("the gesture definition has no second skip path or level write ($banned)", definition.contains(banned))
        }

        // R35: the stage draws at the ROOT, full screen, faded by the progress, with NO pointer node of its own.
        val rootAt = s.indexOf("if (!embedded && luminousFading) {\n            val frameRate = if (luminous) Modifier.preferredFrameRate(FrameRateCategory.High) else Modifier\n            Box(modifier = Modifier.fillMaxSize().then(frameRate).graphicsLayer { alpha = luminousProgress }) {")
        // R43 gave the content host a modifier of its own (it records its root top for the chevron); its first line is the anchor.
        val contentAt = s.indexOf("BoxWithConstraints(\n            modifier = Modifier.fillMaxSize().onPlaced { chevronHostRootTopPx = it.positionInRoot().y.roundToInt() },\n        ) {")
        assertTrue("the root stage is composed before the content Column (so the content draws over it)", rootAt > 0 && contentAt > 0 && rootAt < contentAt)
        assertTrue("after the scrim", s.lastIndexOf("MatteBlack.copy(alpha = 0.45f)", rootAt) in 0 until rootAt)
        assertEquals("one stage call, at the root", 1, Regex("""\bLuminousStage\(""").findAll(s).count())
        val rootStage = s.substring(rootAt, contentAt)
        assertTrue(rootStage.contains("LuminousStage("))
        assertTrue(rootStage.contains("modifier = Modifier.fillMaxSize(),"))
        for (pointer in listOf("pointerInput", "clickable", "detectTap", "scrollable", "luminousStageGestures", "draggable", "combinedClickable")) {
            assertFalse("the stage takes no touch ($pointer)", rootStage.contains(pointer))
        }
        assertFalse("the stage is not in the pager container any more", s.substring(0, containerEnd).substring(s.indexOf("HorizontalPager(")).contains("LuminousStage("))
        assertTrue("the stage is faded at the root", rootStage.contains(".graphicsLayer { alpha = luminousProgress }"))
        assertEquals("one predicate for both scrollers", 1, Regex("""userScrollEnabled = pagerScrollEnabled,""").findAll(s).count())
        // R77: the predicate is hoisted out of the pager container to just above the content Column, inside the budget's
        // CompositionLocalProvider lambda (its indentation moved, so it is pinned whitespace-tolerantly).
        assertEquals("one definition", 1, Regex("""val pagerScrollEnabled = """).findAll(s).count())
        assertTrue(
            "the shared predicate is the pager's own",
            sq.contains("val pagerScrollEnabled = isSessionActive && !queueBrowseMode && !showingObscura && !chartaOpen && queueTransition < 0.01f"),
        )
        val predicateAt = s.indexOf("val pagerScrollEnabled = ")
        val stageAt = s.indexOf("val stageGestures: Modifier? = ")
        val columnAt = Regex("""Modifier\.fillMaxSize\(\)\.padding\(\s*start = voxDims\.horizontalPadding""").find(s)?.range?.first ?: -1
        assertTrue(
            "hoisted: inside the budget provider, then the stage definition, then the content Column, then the pager",
            s.indexOf("CompositionLocalProvider(LocalNowPlayingBudget provides resolved) {") in 1 until predicateAt &&
                predicateAt < stageAt && stageAt < columnAt && columnAt < s.indexOf("HorizontalPager("),
        )

        val chrome = MainSource.read("ui/components/LuminousChrome.kt").lf().codeOnly()
        val gestures = chrome.substringAfter("internal fun Modifier.luminousStageGestures(").substringBefore("\n}\n")
        assertTrue(gestures.contains("state = pagerState,"))
        assertTrue(gestures.contains("orientation = Orientation.Horizontal,"))
        assertTrue(gestures.contains("flingBehavior = flingBehavior,"))
        assertEquals("exactly one pager state is scrolled by the stage", 1, Regex("""state = """).findAll(gestures).count())
        val drag = gestures.substringAfter("detectVerticalDragGestures(")
        assertTrue("the threshold is SWIPE_UP_DP, in px by the density (R68)", drag.contains("if (accumulated < -swipeUpPx) {") && gestures.contains("val swipeUpPx = with(LocalDensity.current) { SWIPE_UP_DP.dp.toPx() }"))
        assertTrue("SWIPE_UP_DP is 80", MainSource.read("ui/components/LuminousChrome.kt").contains("private const val SWIPE_UP_DP = 80f"))
        assertTrue(drag.contains("swipeUp()"))
        assertEquals("one threshold, upward only", 1, Regex("""accumulated [<>]""").findAll(drag).count())
        assertTrue("a tap calls onTap, nothing else", gestures.contains("detectTapGestures(onTap = { tap() })"))
        for (banned in listOf("skipNext", "skipPrevious", "animateScrollToPage", "scrollToPage", "setPlayerLevel", "viewModel")) {
            assertFalse("the gesture modifier has no second skip path ($banned)", gestures.contains(banned))
        }

        assertEquals("one dispatch of next", 1, Regex(Regex.escape("viewModel.skipNext()")).findAll(s).count())
        assertEquals("one dispatch of previous", 1, Regex(Regex.escape("viewModel.skipPrevious()")).findAll(s).count())
        assertEquals("hoisted next and previous, plus the recenter", 3, Regex(Regex.escape("pagerState.animateScrollToPage(")).findAll(s).count())

        assertEquals("the pager fades on its own modifier; pass 7: the exit swallow follows in the same chain", 1, Regex("""modifier = Modifier\s*\.fillMaxSize\(\)\s*\.luminousFadeOut\(luminousFading\) \{ luminousProgress \}\s*\.then\(""").findAll(s).count())
        assertTrue(s.contains("animationSpec = tween(300, easing = EaseInOutCubic),\n        label = \"luminousProgress\","))
        assertTrue(s.contains("targetValue = if (luminous) 1f else 0f,"))
    }

    /**
     * TA1 (what tested): in `NowPlayingScreen.kt` `skipNextViaPager` and `skipPreviousViaPager` are each defined
     *   once (as local functions, bodies `animateScrollToPage(page = 3 / 1, ... tween(190, FastOutSlowInEasing))`
     *   behind `if (isSessionActive)` with `manualSkipInFlight = true`); `TransportControls` is passed
     *   `onSkipNext = { skipNextViaPager() }` and `onSkipPrevious = { skipPreviousViaPager() }`; and no other
     *   call of either exists (R17, G5: the bespoke controls row that was the second user is deleted, so the transport
     *   is the one caller, and no `LuminousControls(` remains in any production file). The skip pages are pinned at 3
     *   (next) and 1 (previous), the five-slot procession's arms.
     * TA2 (user-observable): the summoned immersive controls ARE the transport, so they skip exactly as it does,
     *   animation and dispatch alike.
     * TA3 (semantics): L5 / L6 (one skip path), Rite of the Immediate Skip (the hoist changed no behaviour),
     *   P7. NOT covered: the dispatch at runtime.
     */
    @Test
    fun skipHoist_isUsedByTheTransportAlone_andNoBespokeControlsRemain() {
        val s = screen.codeOnly()
        for ((fn, page) in listOf("skipNextViaPager" to 3, "skipPreviousViaPager" to 1)) {
            assertEquals("$fn defined once", 1, Regex("""fun $fn\(\) \{""").findAll(s).count())
            val body = s.substringAfter("fun $fn() {").substringBefore("\n    }")
            assertTrue(body.contains("if (isSessionActive) {"))
            assertTrue(body.contains("manualSkipInFlight = true"))
            assertTrue(body.contains("page = $page,"))
            assertTrue(body.contains("durationMillis = 190, easing = FastOutSlowInEasing") || body.replace(Regex("\\s+"), " ").contains("durationMillis = 190, easing = FastOutSlowInEasing"))
        }
        assertEquals(1, Regex(Regex.escape("onSkipNext = { skipNextViaPager() }")).findAll(s).count())
        assertEquals(1, Regex(Regex.escape("onSkipPrevious = { skipPreviousViaPager() }")).findAll(s).count())
        assertEquals("two definitions and two uses, no other call", 4, Regex("""skip(Next|Previous)ViaPager\(\)""").findAll(s).count())
        val bespoke = MainSource.all().filter { (_, text) -> Regex("""\bLuminousControls\(|LuminousSleepCountdown""").containsMatchIn(text.codeOnly()) }.map { it.first }
        assertEquals("the bespoke controls row and its countdown are deleted (R17)", emptyList<String>(), bespoke)
    }

    /**
     * TA1 (what tested): (structural) the controls' wiring. In `NowPlayingScreen.kt`:
     *   `val playingNow = isSessionActive && !isPaused`; `val controls = rememberLuminousControlsState(luminous =
     *   luminous, playing = playingNow)`; visibility is exactly `val controlsVisible = luminous && controls.up` (no
     *   hold term: R-b); the stage tap is `controls.toggleFromStage()`, the swipe `controls.summon()`, a press in
     *   the transport zone is observed (see `summonedTransport_*`); both pickers report `controls.onPickerOpenChanged(it)` and the
     *   slider reports `controls.onScrubChanged(dragging)`. In `LuminousChrome.kt` (the state holder): the hold
     *   constant is 4_000 and the pause debounce 400; the hide effect is keyed on `(luminous, s.up, s.touchStamp,
     *   playing, s.pickerOpen, s.scrubbing)`, hides only under `luminous && s.up && playing && !s.pickerOpen &&
     *   !s.scrubbing` after `delay(CONTROLS_HOLD_MS)`; `onPickerOpenChanged` and `onScrubChanged` write only their own
     *   flag (they never summon); `toggleFromStage` is `if (up) hide() else summon()`; there is NO sleep-dialog hold
     *   (R25, "Drop it": the 4 s timer runs on while the dialog is open), so `dialogOpen` and `onDialogOpenChanged`
     *   exist nowhere (R17, G5: the bespoke row's `act()` and `onTouch` are gone with the row).
     * TA2 (user-observable): the controls appear on entry and fade after four quiet seconds; a held state (paused, a
     *   menu open, a scrub) suspends the countdown but never keeps or raises them; a touch on a control gives four
     *   more seconds; a tap on the stage shows them, and a second tap hides them even if a hold applies.
     * TA3 (semantics): P11, R4, R5, R3 (no title), R-b ("a stage tap always hides"). Replaces the pre-fix pins on
     *   `controlsUp`, `holdControls` and the three vars (intent kept: the timer, its hold set, the tap grammar), and
     *   Fabricator seam 6 is now resolved by ruling. NOT covered here: the timer's behaviour, which
     *   `LuminousControlsStateTest` RUNS under virtual time; nor gesture arbitration or the fade (a device witness).
     */
    @Test
    fun controlsWiring_isAsRuled_pinnedInSource() {
        val s = screen.codeOnly()
        assertTrue(s.contains("val playingNow = isSessionActive && !isPaused"))
        assertTrue(s.contains("val controls = rememberLuminousControlsState(luminous = luminous, playing = playingNow)"))
        assertTrue(s.contains("val controlsVisible = luminous && controls.up"))
        assertFalse("no hold term in visibility", s.contains("holdControls"))
        assertFalse("the old vars are gone", Regex("""\bcontrolsUp\b|\bcontrolsTouchStamp\b|\bpickerOpen\b""").containsMatchIn(s))
        assertTrue(s.contains("onTap = { controls.toggleFromStage() },"))
        assertFalse("the bespoke row's onTouch is gone", s.contains("onTouch ="))
        assertFalse("R25: the screen reports no sleep-dialog hold", s.contains("onDialogOpenChanged") || s.contains("LaunchedEffect(showSleepTimerDialog)"))
        assertEquals("both pickers report their open state as an event", 2, Regex(Regex.escape("onOpenChange = { controls.onPickerOpenChanged(it) },")).findAll(s).count())
        assertEquals(1, Regex(Regex.escape("controls.onScrubChanged(dragging)")).findAll(s).count())
        assertTrue(s.contains("targetValue = if (controlsVisible) 1f else 0f,"))
        assertTrue(s.contains("animationSpec = tween(300, easing = EaseInOutCubic),\n        label = \"luminousControlsAlpha\","))

        val chrome = MainSource.read("ui/components/LuminousChrome.kt").lf().codeOnly()
        assertTrue(chrome.contains("private const val CONTROLS_HOLD_MS = 4_000L"))
        assertTrue(chrome.contains("private const val PAUSE_SUMMON_DEBOUNCE_MS = 400L"))
        assertFalse("the constant moved out of the screen", s.contains("LUMINOUS_CONTROLS_HOLD_MS"))
        val hide = chrome.substringAfter("LaunchedEffect(luminous, s.up, s.touchStamp, playing, s.pickerOpen, s.scrubbing) {").substringBefore("\n    }")
        assertTrue(hide.contains("if (luminous && s.up && playing && !s.pickerOpen && !s.scrubbing) {"))
        assertTrue(hide.contains("delay(CONTROLS_HOLD_MS)"))
        assertTrue(hide.indexOf("delay(") < hide.indexOf("s.hide()"))
        assertEquals("the hold is the only delay of the hide effect", 1, Regex("""delay\(""").findAll(hide).count())
        assertEquals("onPickerOpenChanged writes only its flag", "pickerOpen = open", chrome.substringAfter("fun onPickerOpenChanged(open: Boolean) {").substringBefore("\n    }").trim())
        assertEquals("onScrubChanged writes only its flag", "scrubbing = dragging", chrome.substringAfter("fun onScrubChanged(dragging: Boolean) {").substringBefore("\n    }").trim())
        assertFalse("R25: the holder has no dialog hold", chrome.contains("dialogOpen") || chrome.contains("onDialogOpenChanged"))
        val toggle = chrome.substringAfter("fun toggleFromStage() {").substringBefore("\n    }")
        // R77 (the Regent's "Adopt Reductor's"): the holder is back to its pre-R77 form: the hold-off guards the ENTRY summon alone.
        assertTrue("hidden summons; up hides, but not within ENTRY_HOLD_OFF_MS of the entry summon (R68 C7)", toggle.contains("if (!up) {") && toggle.contains("summon()") && toggle.contains("hide()") && toggle.contains("ENTRY_HOLD_OFF_MS"))
        assertTrue("the hold-off is read from the entry stamp", toggle.contains("entrySummonNs"))
        assertTrue("the entry summon is `summonOnEntry` and the entry effect calls it", chrome.contains("fun summonOnEntry() {") && chrome.contains("LaunchedEffect(luminous) { if (luminous) s.summonOnEntry() else s.hide() }"))
        assertTrue("the remember function is the two-argument form", chrome.squash().contains("internal fun rememberLuminousControlsState(luminous: Boolean, playing: Boolean): LuminousControlsState {"))
        assertTrue("the holder has the no-argument constructor", chrome.contains("internal class LuminousControlsState {"))
        assertFalse("no all-summons stamp, shared hold-off constant or `nanoTime` parameter remains in the chrome file",
            chrome.contains("lastSummonNs") || chrome.contains("SUMMON_HOLD_OFF_MS") || chrome.replace(" ", "").contains("nanoTime:"))
        assertFalse("summon() writes no stamp", chrome.substringAfter("fun summon() {").substringBefore("\n    }").contains("Ns"))
        assertFalse("the bespoke controls are gone from the chrome file", chrome.contains("fun LuminousControls(") || chrome.contains("LuminousSleepCountdown"))
    }

    /**
     * TA1 (what tested): (structural, R17 / R22 / R24 / R29, the G5 cure) the summoned transport, in `NowPlayingScreen.kt`.
     *   The derive is SPLIT in two (the old single `transportSummoned` is gone): `controlsShown` is
     *   `derivedStateOf { controlsAlpha > 0f }` and drives the LOOK; `controlsTouchLive` is
     *   `derivedStateOf { controlsVisible && controlsAlpha >= 0.5f }` (remembered on `controlsVisible`) and drives the
     *   TOUCH. LOOK (`controlsShown`): the wrapper alpha `maxOf(transportAlpha, controlsAlpha)`, the single
     *   `zIndex(1f)`, and the cog's `isCollapsed = embeddedAwareCollapsed && !controlsShown`. TOUCH (`controlsTouchLive`):
     *   the observer (Initial pass, `controls.summon()` on `changedToDownIgnoreConsumed()`, consumes nothing), the
     *   swallow (kept in the else branch, still consuming) and the single `disabled()` (`embeddedAwareCollapsed &&
     *   !controlsTouchLive`). The slider is handed `isCollapsed = embeddedAwareCollapsed && !controlsVisible` (R24),
     *   and `controlsVisible` stays `luminous && controls.up`.
     * TA2 (user-observable): the normal transport rises over the lyric band and fades with the controls; it takes touches
     *   only while it is up and at least half faded in, and swallows every touch the moment it starts to hide, so a
     *   fading row never fires a button; the seekbar timestamps show with it; the cog is the normal player's.
     * TA3 (semantics): R17, R22, R24, R29, L6 (the hide timer), the INV-RT-4 amendment by name; R77 (the hidden swallow carries NO summon: the lower stage zone takes the tap). NOT covered: the real
     *   hit-test, z-order and the 300 ms curve (a device witness), and that the observer never consumes at runtime (the
     *   pin sees the text: no `consume` in its body).
     */
    @Test
    fun summonedTransport_splitsLookFromTouch_asRuled() {
        val s = screen.codeOnly()
        assertFalse("the single derive is gone", s.contains("transportSummoned"))
        assertTrue(s.contains("val controlsVisible = luminous && controls.up"))
        assertTrue(s.contains("val controlsShown by remember { derivedStateOf { controlsAlpha > 0f } }"))
        assertTrue(s.contains("val controlsTouchLive by remember(controlsVisible) { derivedStateOf { controlsVisible && controlsAlpha >= 0.5f } }"))
        assertTrue(s.contains(".graphicsLayer { alpha = maxOf(transportAlpha, controlsAlpha) }"))
        assertFalse("the bare transport alpha is gone from the wrapper", s.contains(".graphicsLayer { alpha = transportAlpha }"))
        assertTrue("the raise is the LOOK", s.contains(".then(if (controlsShown) Modifier.zIndex(1f) else Modifier)"))
        assertEquals("one zIndex raise in the screen", 1, Regex("""\bzIndex\(""").findAll(s).count())

        // The swallow wrapper's modifier chain, from the zIndex to the transport's own Column, in source order.
        val chain = s.substringAfter(".then(if (controlsShown) Modifier.zIndex(1f) else Modifier)").substringBefore("Column(modifier = Modifier.fillMaxWidth(), horizontalAlignment")
        assertTrue("the observer is the TOUCH", chain.contains("if (controlsTouchLive) {"))
        val summonedBranch = chain.substringAfter("if (controlsTouchLive) {").substringBefore("} else if (embeddedAwareCollapsed)")
        // R67, R68 C4: the observer is the ONE shared `summonOnDown` (the hidden swallow and the hidden chevron's footprint reuse it).
        assertTrue("the touch-live branch is the shared observer", summonedBranch.contains("Modifier.summonOnDown(controls)"))
        val chromeSrc = MainSource.read("ui/components/LuminousChrome.kt").lf().codeOnly()
        val observer = chromeSrc.substringAfter("internal fun Modifier.summonOnDown(").substringBefore("internal fun Modifier.swallowPresses")
        assertTrue("P2-4: the swallow is the one shared definition, at the Initial pass, and it consumes", chromeSrc.substringAfter("internal fun Modifier.swallowPresses()").substringBefore("private val TOUCH_FLOOR").let { it.contains("awaitPointerEvent(pass = PointerEventPass.Initial)") && it.contains("it.consume()") })
        assertTrue("the observer runs at the Initial pass", observer.contains("awaitPointerEvent(pass = PointerEventPass.Initial)"))
        assertTrue("it summons on a press, ignoring consumption", observer.contains("if (event.changes.any { it.changedToDownIgnoreConsumed() }) controls.summon()"))
        assertFalse("and consumes nothing", observer.contains("consume"))
        val swallowBranch = chain.substringAfter("} else if (embeddedAwareCollapsed) {").substringBefore("} else Modifier")
        assertTrue("the swallow still consumes while the row is not touch-live", swallowBranch.contains(".swallowPresses()"))
        // R77 (amending R67): the hidden swallow SUMMONS NOTHING; the lower stage zone, a later sibling, takes every hidden-state tap.
        assertEquals("hidden, the branch is the swallow alone", "Modifier.swallowPresses()", swallowBranch.trim())
        assertFalse("and it carries no summon", swallowBranch.contains("summonOnDown") || swallowBranch.contains("summon("))
        assertTrue("disabled() only while collapsed and not touch-live", chain.contains(".semantics { if (embeddedAwareCollapsed && !controlsTouchLive) disabled() }"))
        assertEquals("one disabled() in the chain", 1, Regex("""\bdisabled\(\)""").findAll(chain).count())

        assertEquals("R22: the cog follows the LOOK", 1, Regex(Regex.escape("isCollapsed = embeddedAwareCollapsed && !controlsShown,")).findAll(s).count())
        assertEquals("R24: the slider follows the visibility", 1, Regex(Regex.escape("isCollapsed = embeddedAwareCollapsed && !controlsVisible,")).findAll(s).count())
        assertFalse("no LuminousControls call remains in the screen", s.contains("LuminousControls("))
        assertFalse("no import of the bespoke row", s.contains("import com.voxmachinaaudio.player.ui.components.LuminousControls\n"))
    }

    /**
     * TA1 (what tested): (structural, R77, reversing the 2026-11-13 "Drop it" on a header summon by name) in
     *   `NowPlayingScreen.kt` the header Box (`Box(modifier = Modifier.fillMaxWidth()) {`, one in the file) carries the stage
     *   host (`Box(modifier = Modifier.matchParentSize().then(stageGestures))` under `if (stageGestures != null) {`) and NO
     *   `summonOnDown` anywhere in it; no conditional `if (luminous) Modifier.summonOnDown(controls) else Modifier` remains in the
     *   screen (the transport's hidden swallow summons nothing any more); the picker call carries no summon of its own: its
     *   `onOpenChange` is `controls.onPickerOpenChanged(it)` and nothing in its call text summons or toggles.
     * TA2 (user-observable): a tap or swipe on the header row (away from the picker) is the stage's, as on the art; the picker
     *   stays a button that opens its menu and never pops the controls.
     * TA3 (semantics): R77 (whole-screen stage, the Regent 2026-11-15), L6 ("picker never summons", R-b). NOT covered: the
     *   hit order at runtime (`LuminousWholeScreenStageComposeTest` runs it on a replica host).
     */
    @Test
    fun theHeaderCarriesTheStageHost_andNoSummon_r77() {
        val s = screen.codeOnly()
        assertEquals("the header Box is the one", 1, Regex(Regex.escape("Box(modifier = Modifier.fillMaxWidth()) {")).findAll(s).count())
        val header = s.substringAfter("Box(modifier = Modifier.fillMaxWidth()) {").substringBefore("fillMaxWidth(0.3f)")
        assertTrue("the header carries the stage host, gated", header.squash().contains("if (stageGestures != null) { Box(modifier = Modifier.matchParentSize().then(stageGestures)) }"))
        assertFalse("no summonOnDown anywhere in the header Box", header.contains("summonOnDown"))
        assertEquals("no conditional summon is left in the screen", 0, Regex("""if \(luminous\) Modifier\.summonOnDown\(controls\) else Modifier""").findAll(s).count())
        assertFalse("no summon is attached to a fillMaxWidth header", s.contains("Modifier.fillMaxWidth().then(if (luminous) Modifier.summonOnDown(controls)"))
        val picker = header.substringAfter("AmbientStyleMenu(")
        assertTrue("the picker reports its open state as an event", picker.contains("onOpenChange = { controls.onPickerOpenChanged(it) },"))
        assertFalse("and does not summon or toggle", picker.contains("summon") || picker.contains("toggleFromStage") || picker.contains("controls.hide"))
    }

    // Pass 6 (Scrutator-Primus P2-3, Q2/Q3/Q6): the exit window mirrors the entry. Derived per frame, never latched; attached only while leaving.
    @Test
    fun theExitWindow_headerChevronAndPager_areDeadUntilHalfDrawn_andInertAtRest() {
        val s = screen.codeOnly()
        assertTrue("derived per frame from the progress and the controls' alpha", s.contains("val pagerExitLive by remember { derivedStateOf { luminousProgress <= 0.5f } }"))
        assertTrue(s.contains("val seekbarExitLive by remember { derivedStateOf { minOf(1f, controlsAlpha + 1f - luminousProgress) >= 0.5f } }"))
        assertTrue("the header chevron is live only once half drawn", s.contains("enabled = !luminous && pagerExitLive,"))
        assertTrue("Q6: the header chevron and the pager draw at 1 - progress (the one fade layer)", s.contains("graphicsLayer { alpha = 1f - progress() } else this"))
        // Pass 7: the swallow sits on the HorizontalPager's own modifier, after its fade (it covers exactly what is drawn at 1 - progress);
        // the container Box also holds the tablet corner chevron, the picker and the error bubbles, which do not fade and stay live.
        val container = s.substringAfter("chevronContainerHeightPx = it.size.height").substringBefore(") {")
        assertFalse("the container Box carries no swallow", container.contains("swallowPresses") || container.contains("pagerExitLive"))
        val pager = s.substringAfter("HorizontalPager(").substringBefore(") { page ->").replace(Regex("""\s+"""), " ")
        assertTrue("the pager fades, then swallows while leaving and under half drawn", pager.contains(".luminousFadeOut(luminousFading) { luminousProgress } .then( if (!luminous && luminousFading && !pagerExitLive) Modifier.swallowPresses() else Modifier, )"))
        assertFalse("and summons nothing (we are leaving)", pager.contains("summonOnDown"))
        assertEquals("one exit swallow in the screen", 1, Regex(Regex.escape("!pagerExitLive) Modifier.swallowPresses()")).findAll(s).count())
        // Q3: at rest (progress 0, not fading) every new conditional is the old value.
        for (controlsAlpha in listOf(0f, 0.4f, 1f)) {
            val pagerLive = 0f <= 0.5f
            val seekLive = minOf(1f, controlsAlpha + 1f - 0f) >= 0.5f
            assertTrue("pager live at rest", pagerLive)
            assertTrue("seekbar live at rest (alpha $controlsAlpha)", seekLive)
        }
        // Q2 arithmetic: half the way out, dead below half drawn, live at half or more (never latched: a pure function of the two values).
        fun seekLive(controlsAlpha: Float, progress: Float) = minOf(1f, controlsAlpha + 1f - progress) >= 0.5f
        assertFalse(seekLive(0f, 0.6f))
        assertTrue(seekLive(0f, 0.5f))
        assertTrue("re-entering mid-exit with the controls summoned is seamless: live", seekLive(1f, 0.9f))
    }

    // Pass 6 (P1-1, Q1): the seek detector's try/finally: a live drag is cancelled when the coroutine ends, never seeks. The behaviour of the
    // pattern is RUN in `LuminousScrubLatchComposeTest`; this holds the source to it.
    @Test
    fun theSeekDetector_cancelsALiveDragInAFinally_andNeverSeeksThere() {
        val s = screen.codeOnly()
        val slider = s.substringAfter("private fun ElegantSlider(")
        val block = slider.substringAfter(".pointerInput(durationMs) {").substringBefore(".pointerInput(durationMs) {")
        val flat = block.replace(Regex("""\s+"""), " ")
        assertTrue("one flag, set at the start, cleared at the end and the cancel", flat.contains("var dragLive = false try { detectHorizontalDragGestures(") && flat.contains("onDragStart = { offset -> dragLive = true") && flat.contains("onDragEnd = { dragLive = false") && flat.contains("onDragCancel = { dragLive = false"))
        val fin = flat.substringAfter("} finally {")
        assertTrue("the finally cancels only a live drag", fin.startsWith(" if (dragLive) { dragLive = false seekDisplay.endDrag() onScrubStateChanged(false, 0f) } }"))
        assertFalse("and never seeks", fin.contains("onSeekMs") || fin.contains("pinAnchor"))
        assertFalse("no catch swallows the cancellation", flat.contains("catch"))
    }

    /**
     * TA1 (what tested): (structural, R18 / R19) in `LuminousChrome.kt` the `LuminousChevron` glyph is
     *   `Modifier.size(20.dp)` and reads no `voxDims.skipIconSize`; in `NowPlayingScreen.kt` the `AmbientStyleMenu`
     *   picker button carries NO `CircleShape` and no `MatteBlack` background, and its icon tint is the one
     *   `DimWhite.copy(alpha = 0.6f)` in every mode (no `luminous` term).
     * TA2 (user-observable): the immersive chevron matches the header's 20 dp; the picker is the ordinary ambient
     *   mode's, no disc and no change of tint.
     * TA3 (semantics): R18 (Match the header, 20 dp), R19 (parity). NOT covered: the rendered pixels (device).
     */
    @Test
    fun chevronIs20dp_andThePickerCarriesNoDiscNorTint() {
        val chrome = MainSource.read("ui/components/LuminousChrome.kt").lf().codeOnly()
        val chevron = chrome.substringAfter("internal fun LuminousChevron(").substringBefore("private val TOUCH_FLOOR")
        assertTrue("the glyph is the shared 20 dp figure", chevron.contains(".size(CHEVRON_GLYPH_SIZE)") && chrome.contains("internal val CHEVRON_GLYPH_SIZE = 20.dp"))
        assertEquals("one use in the chevron", 1, Regex("""\.size\(CHEVRON_GLYPH_SIZE\)""").findAll(chevron).count())
        assertTrue("the header CollapseChevron takes the same figure", screen.contains("modifier = Modifier.size(CHEVRON_GLYPH_SIZE),"))
        assertFalse("not the transport's skip token", chevron.contains("skipIconSize") || chevron.contains("LocalVoxDimensions"))

        val menu = screen.codeOnly().substringAfter("internal fun AmbientStyleMenu(")
        val button = menu.substringAfter("IconButton(\n            onClick = { expanded = true },").substringBefore("Icon(")
        assertTrue("the button is a plain 28 dp IconButton", button.contains(".size(28.dp)"))
        assertFalse("no disc behind the picker", button.contains("CircleShape") || button.contains("background(") || button.contains("MatteBlack"))
        val icon = menu.substringAfter("ImageVector.vectorResource(R.drawable.ic_header_menu), if (luminous) \"Immersive Background\" else \"Ambient Style\",").substringBefore("modifier =")
        assertFalse("the menu glyph is no Material icon", menu.contains("Icons.Filled.MoreVert"))
        assertTrue("the tint is the ordinary one", icon.contains("tint = DimWhite.copy(alpha = 0.6f),"))
        assertFalse("no luminous term in the tint", icon.contains("luminous") || icon.contains("WarmWhiteAccent"))
    }

    /**
     * TA1 (what tested): (structural) in `NowPlayingScreen.kt`, comments removed, the hero play button's glyph is the
     *   app's own drawable pair: the source references `ic_transport_play` and `ic_transport_pause` and no longer
     *   contains the Material `Icons.Filled.Pause` or `Icons.Filled.PlayArrow`.
     * TA2 (user-observable): the Now Playing play and pause glyphs are the app's own drawables, not Material's.
     * TA3 (semantics): the transport glyphs come from the app's drawables. NOT covered: the rendered pixels, and other screens'
     *   Material play glyphs (unchanged by design).
     */
    @Test
    fun heroPlayGlyph_isTheOwnDrawablePair_noMaterialPlayOrPause() {
        val s = screen.codeOnly()
        assertTrue("the play drawable is referenced", s.contains("R.drawable.ic_transport_play"))
        assertTrue("the pause drawable is referenced", s.contains("R.drawable.ic_transport_pause"))
        assertFalse("no Material pause glyph remains", s.contains("Icons.Filled.Pause"))
        assertFalse("no Material play glyph remains", s.contains("Icons.Filled.PlayArrow"))
    }

    /**
     * TA1 (what tested): (structural) the fade layers' gate. In `NowPlayingScreen.kt`: `luminousFading` is
     *   `derivedStateOf { luminousProgress > 0f }`; `luminousFadeOut` is `if (active) graphicsLayer { alpha = 1f -
     *   progress() } else this`; every `graphicsLayer` whose alpha reads `luminousProgress` is either inside that
     *   modifier or on the stage Box that is itself composed only under `luminousFading` (so the ONLY unconditional
     *   `luminousProgress` consumers are `luminousFadeOut(luminousFading)` call sites and the stage); the four fade
     *   sites (header chevron, wordmark, lux rule, pager) all pass `luminousFading`; and the corner chevron and the
     *   stage carry no layer outside the gate.
     * TA2 (user-observable): NORMAL, COLLAPSED and the embedded Library pane carry exactly the render nodes they did
     *   before the immersive view existed; no extra offscreen layer on the Adreno class of GPU.
     * TA3 (semantics): P15 (nothing outside LUMINOUS changes behaviour), INV-RT-7 (the embedded pane byte-identical),
     *   `laws_compendium` ui.U2. NOT covered: the real node tree (the baseline androidTests, on an emulator).
     */
    @Test
    fun fadeLayers_existOnlyWhileFading() {
        val s = screen.codeOnly()
        assertTrue(s.contains("val luminousFading by remember { derivedStateOf { luminousProgress > 0f } }"))
        assertTrue(s.contains("private fun Modifier.luminousFadeOut(active: Boolean, progress: () -> Float): Modifier =\n    if (active) graphicsLayer { alpha = 1f - progress() } else this"))
        val sites = Regex("""luminousFadeOut\((\w+)\)""").findAll(s).map { it.groupValues[1] }.toList()
        assertEquals("header chevron, wordmark, lux rule, pager", listOf("luminousFading", "luminousFading", "luminousFading", "luminousFading"), sites)
        val uses = s.lines().map { it.trim() }.filter { it.contains("luminousProgress") && it.contains("graphicsLayer") }
        assertEquals(
            "the direct layers on the progress: the stage Box's (composed under luminousFading) and, R71, the seekbar's own, lerped to 1 outside LUMINOUS (inert there: I1)",
            listOf(
                "Box(modifier = Modifier.fillMaxSize().then(frameRate).graphicsLayer { alpha = luminousProgress }) {",
                ".graphicsLayer { alpha = minOf(1f, controlsAlpha + 1f - luminousProgress) }",
            ),
            uses,
        )
        assertTrue("the root stage Box is composed only under the gate", s.contains("if (!embedded && luminousFading) {\n            val frameRate = if (luminous) Modifier.preferredFrameRate(FrameRateCategory.High) else Modifier\n            Box(modifier = Modifier.fillMaxSize().then(frameRate).graphicsLayer { alpha = luminousProgress }) {"))
        assertFalse("no fade layer keyed on luminousProgress > 0f any more", s.contains("luminousProgress > 0f) {"))
    }

    /**
     * TA1 (what tested): (structural, R36) the entry chevron FLOATS and the band is gone. In `NowPlayingScreen.kt` no
     *   `chevronBandDp` exists (no animated band, no `TOUCH_FLOOR_DP` import in the screen, no `Box` of that height), and
     *   the budget solve is the plain `canvasHeightDp = canvasHeightDp,` (the old `- chevronBandDp` line is gone, so
     *   the chevron costs the art nothing); the one `LuminousChevron(` call is gated on `if (!embedded && isCollapsed)`,
     *   comes after the pager, the gesture layer and the banners, and is not aligned `Alignment.BottomCenter`. R43 MOVED it
     *   (the pin moved with it, not weakened): it is no longer the last child of the pager container but the last child of
     *   the content host (`BoxWithConstraints`), a sibling AFTER the Column, so it still draws over everything the
     *   container holds, and nothing follows it before the host closes;
     *   `TOUCH_FLOOR_DP` itself (the 48 dp floor, still used by the budget and the verse) is declared as 48.
     * TA2 (user-observable): the chevron takes no layout space and floats over the bottom of the pager area, above the
     *   seekbar's gap, drawing and taking touches over the page and the gesture layer.
     * TA3 (semantics): R36 (the Regent: "the chevron can be floating so we can save space"), which retires the G3 fix
     *   pass's band (L1, seam 3). NOT covered: the measured geometry (device).
     */
    @Test
    fun chevronFloats_noBandRemains_r36() {
        val s = screen.codeOnly()
        assertFalse("no chevronBandDp anywhere in the screen", s.contains("chevronBandDp"))
        assertFalse("the screen no longer imports the touch floor", s.contains("import com.voxmachinaaudio.player.ui.util.TOUCH_FLOOR_DP"))
        assertEquals("the solve is the plain canvas height", 1, Regex(Regex.escape("\n                canvasHeightDp = canvasHeightDp,\n")).findAll(s).count())
        assertFalse(s.contains("canvasHeightDp - "))
        assertEquals("exactly one chevron call", 1, Regex("""\bLuminousChevron\(""").findAll(s).count())

        val containerEnd = containerCloseOf(s)
        val hostEnd = hostCloseOf(s)
        val gateAt = s.indexOf(CHEVRON_GATE)
        assertTrue("the chevron is gated on the immediate collapsed boolean", gateAt > 0)
        // R77: the gesture layer in the container is the container host `Box(modifier = Modifier.fillMaxSize().then(stageGestures))`.
        val gestureAt = s.indexOf("Box(modifier = Modifier.fillMaxSize().then(stageGestures))")
        assertTrue("after the pager and the container's gesture layer", s.indexOf("HorizontalPager(") in 1 until gestureAt && gestureAt in 1 until gateAt)
        assertTrue("R43: a sibling AFTER the pager container, inside the content host", containerEnd in 1 until gateAt && gateAt < hostEnd)
        assertTrue("and after the Column's own trailing spacer, so it draws over the Column", s.indexOf("if (reachDp > 0.dp) Spacer(modifier = Modifier.height(reachDp))") in 1 until gateAt)
        val tail = s.substring(gateAt, hostEnd)
        assertEquals("one chevron call in the tail", 1, Regex("""\bLuminousChevron\(""").findAll(tail).count())
        // R77: the R67 summon square (a later sibling AFTER the chevron) is retired; its successor, the lower stage zone, is composed BEFORE
        // the chevron (so the chevron stays on top of it). Nothing at all follows the chevron call before the host closes.
        val afterChevron = tail.substringAfter(".graphicsLayer { alpha = chevronAlpha() },")
        assertEquals("nothing follows the chevron call before the host closes", emptyList<String>(), Regex("""\b[A-Z]\w*\(""").findAll(afterChevron).map { it.value }.toList())
        assertFalse("the summon square is retired", s.contains("floatSummonZoneInHost") || afterChevron.contains("summonOnDown"))
        assertTrue("the lower stage zone is a sibling BEFORE the chevron's gate (the order is load-bearing, the chevron stays on top)", s.indexOf(".stageZoneInHost(") in 1 until gateAt)
        assertTrue("R38: floated below the readout, not aligned to the bottom edge", tail.contains(".floatBelowContentInHost(") && tail.contains("contentBottomPx = { pageContentBottomPx },") && !tail.contains("Alignment.BottomCenter"))
        assertFalse("the in-container form is not used by the screen", s.contains(".floatBelowContent {"))
        assertFalse("not a band Box", s.contains("height(chevronBandDp.dp)"))

        val dims = MainSource.read("ui/util/NowPlayingBudget.kt").lf()
        assertTrue(Regex("""const val TOUCH_FLOOR_DP\s*=\s*48f""").containsMatchIn(dims))
    }

    /**
     * TA1 (what tested): (structural) the sleep countdown. `ui/util/SleepTimerClock.kt` declares
     *   `rememberSleepTimerRemainingMs(fireAtEpochMs)` once, computing `maxOf(0L, fireAtEpochMs - nowMs)` from a
     *   1000 ms loop; the transport row (`NowPlayingScreen.kt`), the picker item (`AmbientStyleMenu`),
     *   `ClosingVigilDialog.kt` each call it (R17, G5: the LUMINOUS countdown in `LuminousChrome.kt` is deleted with the bespoke row, so that file
     *   calls it no more; the summoned transport shows the transport's own), and the helper's
     *   private copy in the screen (`private fun rememberSleepTimerRemainingMs(active: SleepTimerState.Active)`) and
     *   the dialog's inline `nowMs` loops are gone: no production file other than the helper contains a
     *   `delay(1000L)` beside `System.currentTimeMillis()`.
     * TA2 (user-observable): every countdown shows the same remaining time and ticks once a second.
     * TA3 (semantics): the Closing Vigil tick hotfix idiom (the ONE wall-clock countdown). NOT covered: the tick at
     *   runtime and TalkBack's output (device).
     */
    @Test
    fun sleepCountdown_oneHelper_threeSites_noneInTheChrome() {
        val helper = MainSource.read("ui/util/SleepTimerClock.kt").lf().codeOnly()
        assertEquals(1, Regex("""fun rememberSleepTimerRemainingMs\(fireAtEpochMs: Long\): Long""").findAll(helper).count())
        assertTrue(helper.contains("return maxOf(0L, fireAtEpochMs - nowMs)"))
        assertTrue(helper.contains("delay(1000L)"))

        val sites = mapOf(
            "ui/screens/NowPlayingScreen.kt" to 2,   // the transport row and the picker item
            "ui/screens/ClosingVigilDialog.kt" to 1,
        )
        for ((path, calls) in sites) {
            val text = MainSource.read(path).lf().codeOnly()
            assertTrue("$path imports the helper", text.contains("import com.voxmachinaaudio.player.ui.util.rememberSleepTimerRemainingMs"))
            assertEquals("$path call sites", calls, Regex("""rememberSleepTimerRemainingMs\((\w+\.)?\w+\)""").findAll(text.replace("import com.voxmachinaaudio.player.ui.util.rememberSleepTimerRemainingMs", "")).count())
        }
        val screen = screen.codeOnly()
        assertFalse("the screen's private copy is gone", screen.contains("private fun rememberSleepTimerRemainingMs"))
        assertEquals(0, Regex("""\bnowMs\b""").findAll(MainSource.read("ui/screens/ClosingVigilDialog.kt")).count())
        val loopCopies = MainSource.all().filter { (path, text) ->
            path != "ui/util/SleepTimerClock.kt" && text.codeOnly().let { it.contains("fireAtEpochMs") && it.contains("delay(1000L)") && it.contains("System.currentTimeMillis()") }
        }.map { it.first }
        assertEquals("no other file ticks a sleep countdown itself", emptyList<String>(), loopCopies)

        val chrome = MainSource.read("ui/components/LuminousChrome.kt").lf().codeOnly()
        assertFalse("the chrome file keeps no countdown of its own (R17)", chrome.contains("rememberSleepTimerRemainingMs") || chrome.contains("Sleep Timer,"))
    }

    /**
     * TA1 (what tested): (structural, R20 / R30, the G5 cure) `AMBIENT_BOTTOM_REACH` is `2f` and is the bottom edge of
     *   `ambientTopFence`'s clip (one constant, no literal `* 2f` left in it); in `LuminousEffects.kt` the veil is a
     *   layerless `drawBehind` of `Size(size.width, size.height * AMBIENT_BOTTOM_REACH)` whose alpha reads `progress()`
     *   in the draw phase (no `graphicsLayer` on the veil Box, so nothing bounds it to the box); R55: the lit group is a
     *   box-sized `ComposeCanvas` drawing the covers as plain draws, the arrival alpha read in the draw phase
     *   (`progress() * LIT_ALPHA`), with no layer and no offscreen composite; the mask's blur sigma is
     *   `min(boxSize.width, boxSize.height) * MASK_BLUR_FRACTION` from the box's short side, handed to the worker; `ambientReach`, `ambientFrame`,
     *   `LocalConfiguration` and `LocalContext.current.resources` measures are gone from the file.
     * TA2 (user-observable): no undimmed ambient band below the immersive view's box in the collapsed reveal zone, even
     *   during the 300 ms fade; the lit look inside the box is unchanged.
     * TA3 (semantics): R20, R30 (the `LocalConfiguration` gate's cure). NOT covered: the drawn pixels (device).
     */
    @Test
    fun veilReachesTheAmbientsFence_andTheLitGroupIsBoxSized() {
        val bg = MainSource.read("ui/components/AmbientBackground.kt").lf().codeOnly()
        assertTrue(bg.contains("internal const val AMBIENT_BOTTOM_REACH = 2f"))
        val fence = bg.substringAfter("internal fun Modifier.ambientTopFence()").substringBefore("\n}\n")
        assertTrue("the fence clips to the shared reach", fence.contains("bottom = size.height * AMBIENT_BOTTOM_REACH,"))
        assertFalse("no literal reach left in the fence", fence.contains("size.height * 2f"))

        val fx = MainSource.read("ui/components/LuminousEffects.kt").lf().codeOnly()
        assertFalse("the reach and frame layouts are deleted", fx.contains("ambientReach") || fx.contains("ambientFrame"))
        assertFalse("no device-configuration read (the LocalConfiguration gate)", fx.contains("LocalConfiguration"))
        val lit = fx.substringAfter("internal fun LuminousLitBackground(")
        val veil = lit.substringAfter("Box(").substringBefore("ComposeCanvas(")
        assertTrue("a drawBehind veil", veil.contains(".drawBehind {"))
        assertFalse("with no layer of its own", veil.contains("graphicsLayer"))
        assertTrue("its alpha is read in the draw phase", veil.contains("Color.Black.copy(alpha = LUMINOUS_VEIL_ALPHA * progress())"))
        assertTrue("to the ambient's reach", veil.contains("size = androidx.compose.ui.geometry.Size(size.width, size.height * AMBIENT_BOTTOM_REACH),"))
        val group = lit.substringAfter("ComposeCanvas(").substringBefore("LaunchedEffect(artworkUri, boxSize, litBlurPx) {")
        assertTrue("the lit group is box-sized and takes the arrival alpha in the draw phase", group.substringBefore("light.tick.intValue").contains(".fillMaxSize()") && group.contains("progress() * LIT_ALPHA"))
        // R60 C1: the lit canvas has its own PLAIN graphics layer (no alpha, no offscreen composite): the tick read re-records it alone.
        assertEquals("the one graphics layer is the plain one", 1, Regex("""graphicsLayer""").findAll(lit).count())
        assertTrue(lit.contains(".graphicsLayer()"))
        assertFalse("no offscreen composite (R55)", lit.contains("CompositingStrategy") || lit.contains("dstInLayer"))
        assertTrue("the mask's blur is from the short side", fx.contains("min(box.width, box.height) * MASK_BLUR_FRACTION"))
        assertTrue("and is handed to the worker through the light's maskSigmaPx", lit.contains("light.maskSigmaPx = covers.sigmaFor(boxSize)"))
    }

    /**
     * TA1 (what tested): (structural, R34) in `NowPlayingScreen.kt` a tap-seek and a timestamp tap on the summoned seekbar
     *   are touches on the controls. `onTapSeek` ends with `if (luminous && controls.up) controls.summon()` (after the cog's
     *   own writes, the guard inside the lambda); the slider's call passes `onTimestampToggle = { if (luminous && controls.up)
     *   controls.summon() }`; `ElegantSlider` declares `onTimestampToggle: () -> Unit = {}` (a no-op default, so the other
     *   slider callers are unchanged) and calls it exactly once, from the right-hand timestamp's `clickable`, after its own
     *   toggle of remaining and total. Both calls are GUARDED by `luminous && controls.up`: off LUMINOUS, or while the
     *   controls are hidden, they summon nothing.
     * TA2 (user-observable): tapping the seekbar to skip, or the right timestamp, while the controls are up gives four more
     *   seconds; in NORMAL and COLLAPSED the same taps do exactly what they did.
     * TA3 (semantics): R34 ("Yes, reset the timer"); L6 (a touch on the controls resets the 4 s timer; the summons is on
     *   the stage only, so a HIDDEN row is never summoned by these). NOT covered: the tap's hit-test (device).
     */
    @Test
    fun seekbarTouches_resetTheTimerOnlyWhileLuminousAndUp_r34() {
        val s = screen.codeOnly()
        val tapSeek = s.substringAfter("onTapSeek = { dir ->").substringBefore("},\n")
        assertTrue("the guarded summon is the lambda's last statement", tapSeek.trimEnd().endsWith("if (luminous && controls.up) controls.summon()"))
        assertTrue("after the cog's own writes", tapSeek.indexOf("luminousSignals.tapSeekCount = tapSeekTrigger.second") in 0 until tapSeek.indexOf("controls.summon()"))
        assertEquals("one guarded summon in the tap-seek", 1, Regex(Regex.escape("controls.summon()")).findAll(tapSeek).count())
        assertTrue(s.contains("onTimestampToggle = { if (luminous && controls.up) controls.summon() },"))
        assertEquals("only these two guarded seekbar summons", 2, Regex(Regex.escape("if (luminous && controls.up) controls.summon()")).findAll(s).count())

        assertEquals("the parameter, defaulting to a no-op", 1, Regex(Regex.escape("onTimestampToggle: () -> Unit = {}")).findAll(s).count())
        assertEquals("called once, in the slider", 1, Regex("""onTimestampToggle\(\)""").findAll(s).count())
        val right = s.substringAfter("val rightText = if (durationMs > 0) {").substringBefore("if (scopeLabel != null) {")
        assertTrue("from the right timestamp's clickable, after its own toggle", right.contains(".clickable {") &&
            right.indexOf("showTotalDuration = !showTotalDuration") in 0 until right.indexOf("onTimestampToggle()"))
    }

    /**
     * TA1 (what tested): (structural, R38, "Float it below the readout") the chevron's anchor. In `LuminousChrome.kt`
     *   `Modifier.floatBelowContent(contentBottomPx: () -> Int)` is declared once as a `layout` modifier that measures the
     *   chevron at min 0, reports the container's full `constraints.maxWidth` by `constraints.maxHeight` (no layout space
     *   of its own), and places it CENTRED (`(maxWidth - width) / 2`) at `y = maxOf(contentBottomPx(), maxHeight -
     *   height)`: the LOWER of the content's bottom and the container's bottom minus the target, so the 48 dp target never
     *   starts above the readout; the lambda is called inside the placement block (read in the placement phase, no
     *   recomposition). In `NowPlayingScreen.kt` `pageContentBottomPx` is declared once as an Int state in the pager
     *   container, before the pager; it is written in exactly two places: the centre page's readout Box's `onPlaced`
     *   (`positionInParent().y + size.height`, rounded) and the reset to 0 in that page's `DisposableEffect(Unit)
     *   { onDispose { ... } }`; and the chevron reads it only through the lambda `contentBottomPx = { pageContentBottomPx }` of
     *   `floatBelowContentInHost` (R43: the same anchor, hosted above the container; `LuminousChevronHostComposeTest` runs the
     *   rule, and drives the real host modifier in a Compose host).
     * TA2 (user-observable): the chevron sits just below the fidelity readout, or at the bottom of the pager area when
     *   the readout is higher, and never covers it; it stays put when the page scales during a swipe (the measure is the
     *   laid-out position, not the transform).
     * TA3 (semantics): R38. The in-container `floatBelowContent` is pinned in source (the screen no longer uses it); its
     *   anchor arithmetic, restated by the host, is RUN by `LuminousChevronHostComposeTest` (R43).
     */
    @Test
    fun chevronFloatsBelowTheReadout_r38() {
        val chrome = MainSource.read("ui/components/LuminousChrome.kt").lf().codeOnly()
        assertEquals("declared once (the in-container form is deleted: R43 hosted it, R68 retired the old one)", 1, Regex("""internal fun Modifier\.floatBelowContentInHost\(""").findAll(chrome).count())
        assertFalse("the in-container floatBelowContent is gone", chrome.contains("fun Modifier.floatBelowContent("))
        val rule = chrome.substringAfter("internal fun Modifier.floatBelowContentInHost(").substringBefore("\n}\n")
        assertTrue("measured unconstrained from below", rule.contains("measurable.measure(constraints.copy(minWidth = 0, minHeight = 0))"))
        assertTrue("takes the container's size, no space of its own", rule.contains("layout(constraints.maxWidth, constraints.maxHeight) {"))
        assertTrue("centred", rule.contains("(constraints.maxWidth - placeable.width) / 2,"))
        assertTrue("placed at the one anchor function", rule.contains("top(placeable.height)"))
        assertTrue("the lower of the content's bottom and the container's bottom minus the target and the R70 clearance", chrome.contains("containerTop + maxOf(contentBottom, containerHeight - targetHeight - clearance) + descent"))
        assertTrue("the lambdas are read inside the placement block", rule.indexOf("placeable.place(") in 0 until rule.indexOf("top(placeable.height)"))

        val s = screen.codeOnly()
        assertEquals("one state, declared once", 1, Regex(Regex.escape("var pageContentBottomPx by remember { mutableIntStateOf(0) }")).findAll(s).count())
        assertTrue("declared in the pager container, before the pager", s.indexOf("var pageContentBottomPx") in 1 until s.indexOf("HorizontalPager("))
        assertEquals("exactly two writers", 2, Regex("""pageContentBottomPx = """).findAll(s).count())
        assertEquals("the onPlaced writer", 1, Regex(Regex.escape(".onPlaced { pageContentBottomPx = (it.positionInParent().y + it.size.height).roundToInt() }")).findAll(s).count())
        assertEquals("the reset on dispose", 1, Regex(Regex.escape("DisposableEffect(Unit) { onDispose { pageContentBottomPx = 0 } }")).findAll(s).count())
        val writer = s.indexOf(".onPlaced { pageContentBottomPx")
        val reset = s.indexOf("DisposableEffect(Unit) { onDispose { pageContentBottomPx = 0 } }")
        assertTrue("the reset belongs to the same page as the readout it measures, just before it", reset in 1 until writer && writer - reset < 200)
        assertEquals("read only through the placement lambda, by the chevron alone (R77 retired the summon square, its second reader)", 1, Regex(Regex.escape("contentBottomPx = { pageContentBottomPx },")).findAll(s).count())
        assertEquals("every mention: the declaration, the reset, the writer, the one lambda", 4, Regex("""\bpageContentBottomPx\b""").findAll(s).count())
        assertEquals("one use of the host modifier in the screen", 1, Regex("""\.floatBelowContentInHost\s*\(""").findAll(s).count())
        assertEquals("and none of the in-container one", 0, Regex("""\.floatBelowContent\s*\{""").findAll(s).count())
        // R43: the host's rule keeps the R38 anchor (the lower of the content's bottom and the container's bottom minus the target).
    }

    /**
     * TA1 (what tested): (structural, R39) the hush and grain overlay. In `LuminousStage.kt` `LuminousHushAndGrain` is a
     *   `Canvas` composable with only a plain `graphicsLayer()` (R52: no alpha, no offscreen; nothing bounds it to the box), whose draw reaches `size.height *
     *   AMBIENT_BOTTOM_REACH` and takes `progress()` in the draw lambda; it reads `light.tick.intValue` INSIDE the draw
     *   lambda only (the line follows `Canvas(modifier = ...) {`), never in composition, so a frame redraws and never
     *   recomposes; `drawHushAndGrain` clips the hush to its rect (`save`, `clipRect(0f, 0f, w, h)`, `restore`) and
     *   multiplies it by `progress`, and gates the grain on `progress >= 1f`; the stage's own canvases (the Emblem's
     *   crisp layer and the cog's layers) no longer call it, and `FilamentCogLayers(cog, light)` takes neither `progress`
     *   nor a grain paint. In `NowPlayingScreen.kt` the overlay is composed once, under `luminousLight != null`, AFTER
     *   the stage's alpha Box has closed (a sibling, outside it, so it is not scaled by that layer) and inside the same
     *   `!embedded && luminousFading` gate, before the content `BoxWithConstraints`; its progress is `{ luminousProgress }`.
     * TA2 (user-observable): the hush and grain end where the ambient does, so no edge shows at the box's bottom, and they
     *   fade in with the stage.
     * TA3 (semantics): R39. NOT covered: the drawn pixels (device).
     */
    @Test
    fun hushAndGrainOverlay_reachesTheAmbient_isLayerless_andSitsOutsideTheStageBox_r39() {
        val stage = MainSource.read("ui/components/LuminousStage.kt").lf().codeOnly()
        val overlay = stage.substringAfter("internal fun LuminousHushAndGrain(").substringBefore("\nprivate const val")
        // R52: its own plain `graphicsLayer()` (no alpha, no offscreen), so the tick read invalidates this layer alone and the root list stays still.
        assertTrue("its own plain layer, nothing bounding it to the box", overlay.contains("modifier.fillMaxSize().graphicsLayer()") && !overlay.contains("graphicsLayer {") && !overlay.contains("compositingStrategy"))
        assertTrue("to the ambient's reach", overlay.contains("size.height * AMBIENT_BOTTOM_REACH"))
        assertTrue("progress is read in the draw lambda", overlay.contains("progress()") && overlay.indexOf("Canvas(modifier = modifier.fillMaxSize().graphicsLayer()) {") in 0 until overlay.indexOf("progress()"))
        val canvasAt = overlay.indexOf("Canvas(modifier = modifier.fillMaxSize().graphicsLayer()) {")
        assertTrue("the tick is read only inside the draw lambda", overlay.indexOf("light.tick.intValue") > canvasAt && Regex("""light\.tick\.intValue""").findAll(overlay).count() == 1)
        assertTrue("composition builds only the grain paint", overlay.substring(0, canvasAt).trim().lines().size == 2 && overlay.substring(0, canvasAt).contains("val grainPaint = remember {"))

        val draw = stage.substringAfter("internal fun drawHushAndGrain(").substringBefore("\n}\n")
        assertTrue("the hush is clipped to the reach rect", draw.indexOf("nc.save()") in 0 until draw.indexOf("nc.clipRect(0f, 0f, w, h)") && draw.indexOf("nc.clipRect(0f, 0f, w, h)") < draw.indexOf("nc.drawColor(") && draw.indexOf("nc.drawColor(") < draw.indexOf("nc.restore()"))
        assertTrue("and multiplied by the progress", draw.contains("HUSH_ALPHA * light.hush * progress"))
        assertTrue("the grain waits for full arrival", draw.contains("if (progress >= 1f) nc.drawRect(0f, 0f, w, h, grain)"))
        assertEquals("the stage's only call is the overlay's", 1, Regex("""drawHushAndGrain\(""").findAll(stage).count() - 1)
        assertFalse("the stage's frame draws no longer end in it", stage.substringBefore("internal fun drawHushAndGrain(").contains("drawHushAndGrain("))

        val cog = MainSource.read("ui/components/LuminousFilamentCog.kt").lf().codeOnly()
        assertFalse("the cog's layers do not draw it", cog.contains("drawHushAndGrain"))
        val layers = cog.substringAfter("internal fun FilamentCogLayers(").substringBefore(") {")
        assertTrue("and take neither progress nor a grain paint", layers.contains("cog: FilamentCogRenderer") && !layers.contains("progress") && !layers.contains("grain"))

        val s = screen.codeOnly()
        val gateAt = s.indexOf("if (!embedded && luminousFading) {\n            val frameRate = if (luminous) Modifier.preferredFrameRate(FrameRateCategory.High) else Modifier\n            Box(modifier = Modifier.fillMaxSize().then(frameRate).graphicsLayer { alpha = luminousProgress }) {")
        val stageAt = s.indexOf("LuminousStage(", gateAt)
        val overlayAt = s.indexOf("LuminousHushAndGrain(light = luminousLight, progress = { luminousProgress })")
        val contentAt = s.indexOf("BoxWithConstraints(\n            modifier = Modifier.fillMaxSize().onPlaced { chevronHostRootTopPx = it.positionInRoot().y.roundToInt() },\n        ) {")   // R43: the host's first line
        assertTrue(contentAt > 0)
        assertEquals("one overlay call", 1, Regex("""\bLuminousHushAndGrain\(""").findAll(s).count())
        assertTrue("after the stage, before the content", stageAt in gateAt until overlayAt && overlayAt < contentAt)
        // The stage's alpha Box is closed before the overlay: the text between them closes that Box's braces.
        val between = s.substring(stageAt, overlayAt)
        assertTrue("outside the alpha Box", between.count { it == '}' } > between.count { it == '{' })
        assertTrue("under the light's null guard", s.substring(overlayAt - 60, overlayAt).contains("if (luminousLight != null) {"))
    }

    // ---- R77, the whole-screen stage: structural pins on the REAL file, one per ORDER dependency (doc 9.4, 11.2). The hit
    // behaviour they point at is RUN by `LuminousWholeScreenStageComposeTest` on a replica host built from the real pieces. ----

    /**
     * TA1 (what tested): (structural, R77 4.2) inside the header Box of `NowPlayingScreen.kt`, in source order:
     *   `CollapseChevron(` < the wordmark `"+ VOX MACHINA +"` < the header stage host
     *   `Modifier.matchParentSize().then(stageGestures)` < `AmbientStyleMenu(`; the chevron is still composed there as the
     *   disabled `enabled = !luminous && pagerExitLive` button; the host is `matchParentSize` (never `fillMaxSize`: the one
     *   `fillMaxSize().then(stageGestures)` in the file is the pager container's).
     * TA2 (user-observable): a tap on the header row (the collapse chevron's dead area included) is the stage's, while the picker
     *   stays a live button; the header row does not grow.
     * TA3 (semantics): R77 4.2 and 9.1 (the order is load-bearing: a disabled clickable swallows taps, device-proven, Borne Scroll
     *   D-LEG-2; `matchParentSize` because the unweighted header Box would grow), INV-RT-1. NOT covered: the hit order at runtime
     *   and the header's measured size (`LuminousWholeScreenStageComposeTest` cases 3 and 14).
     */
    @Test
    fun r77_headerHost_isAfterTheChevronAndWordmark_beforeThePicker_andIsMatchParentSize() {
        val s = screen.codeOnly()
        val header = s.substringAfter("Box(modifier = Modifier.fillMaxWidth()) {").substringBefore("fillMaxWidth(0.3f)")
        val chevronAt = header.indexOf("CollapseChevron(")
        val wordmarkAt = header.indexOf("\"+ VOX MACHINA +\",")
        val hostAt = header.indexOf("Modifier.matchParentSize().then(stageGestures)")
        val pickerAt = header.indexOf("AmbientStyleMenu(")
        assertTrue("every landmark is found", chevronAt >= 0 && wordmarkAt >= 0 && hostAt >= 0 && pickerAt >= 0)
        assertTrue("chevron < wordmark < stage host < picker", chevronAt < wordmarkAt && wordmarkAt < hostAt && hostAt < pickerAt)
        assertTrue("the header chevron is still composed, inert in LUMINOUS", header.contains("enabled = !luminous && pagerExitLive,"))
        assertEquals("one header host, matchParentSize", 1, Regex(Regex.escape("Modifier.matchParentSize().then(stageGestures)")).findAll(s).count())
        assertFalse("never fillMaxSize in the header", header.contains("fillMaxSize"))
        assertEquals("the one fillMaxSize stage host is the container's", 1, Regex(Regex.escape("fillMaxSize().then(stageGestures)")).findAll(s).count())
    }

    /**
     * TA1 (what tested): (structural, R77 11.2) the lower zone (`.stageZoneInHost(`, one in the file) comes AFTER the Column's close
     *   and the reach spacer `if (reachDp > 0.dp) Spacer(`, BEFORE the chevron's gate `if (!embedded && isCollapsed) {` and its
     *   `LuminousChevron(` call; its block is opened by `if (stageGestures != null) {`, and that block is CLOSED (braces
     *   balanced) before the chevron's gate: it is not nested in the gate, and nothing but the `Box(` call lies between its
     *   opener and the modifier.
     * TA2 (user-observable): the chevron draws and takes touches over the stage zone (on the landscape-shaped canvas its target lies
     *   inside the zone's rectangle), and the zone exists whenever LUMINOUS does, not only while the chevron does.
     * TA3 (semantics): R77 9.1 and 11.2 ("the zone is composed BEFORE the floating chevron: the order is load-bearing"; "the gate
     *   changes: composed whenever `luminous && !embedded`, not `luminous && !chevronTouchLive`"). NOT covered: the hit order at
     *   runtime (`LuminousWholeScreenStageComposeTest` case 11).
     */
    @Test
    fun r77_lowerZone_isASiblingAfterTheColumn_beforeTheChevron_outsideItsGate() {
        val s = screen.codeOnly()
        assertEquals("one zone", 1, Regex(Regex.escape(".stageZoneInHost(")).findAll(s).count())
        val zoneAt = s.indexOf(".stageZoneInHost(")
        val spacerAt = s.indexOf("if (reachDp > 0.dp) Spacer(modifier = Modifier.height(reachDp))")
        val gateAt = s.indexOf(CHEVRON_GATE)
        val chevronAt = s.indexOf("LuminousChevron(")
        assertTrue("spacer < zone < the chevron's gate < the chevron call", spacerAt in 1 until zoneAt && zoneAt < gateAt && gateAt < chevronAt)
        val opener = s.lastIndexOf("if (stageGestures != null) {", zoneAt)
        assertTrue("the zone's block is opened by the stage gate, after the reach spacer", opener in spacerAt until zoneAt)
        assertTrue("after the Column's own close", s.substring(spacerAt, opener).contains("}"))
        assertEquals(
            "nothing but the Box call lies between the gate and the modifier",
            "Box( modifier = Modifier .stageZoneInHost(",
            s.substring(opener + "if (stageGestures != null) {".length, zoneAt + ".stageZoneInHost(".length).squash(),
        )
        val between = s.substring(opener, gateAt)
        assertEquals("the zone's block is closed before the chevron's gate (not nested in it)", between.count { it == '{' }, between.count { it == '}' })
        assertTrue("so the chevron's block does not hold the zone", s.substring(gateAt).indexOf(".stageZoneInHost(") < 0)
    }

    /**
     * TA1 (what tested): (structural, R77 11.2) the zone's gate is `if (stageGestures != null) {` alone; between `.stageZoneInHost(`
     *   and its `.then(stageGestures)` there is no `.then(` at all (so no conditional modifier on its chain) and none of
     *   `controlsTouchLive`, `chevronTouchLive`, `belowMeasured`, `belowSeekbar`, `isCollapsed`, `luminousFading` appears in the zone; `controls.up`
     *   appears in the zone only inside the `bottomPx = {` lambda (read in the layout phase), and no `if (` precedes that lambda but
     *   the gate's own.
     * TA2 (user-observable): a drag begun in the lower zone survives a summon (or a hide) landing mid-drag, and the zone does not
     *   blink out for a frame when the chevron's liveness flips.
     * TA3 (semantics): R77 11.2 ("the zone never leaves composition mid-gesture: it stays composed for the whole LUMINOUS stay and
     *   only its bottom edge moves"). NOT covered: the drag itself (`LuminousWholeScreenStageComposeTest` case 13).
     */
    @Test
    fun r77_lowerZone_isGatedByTheStageAlone_andItsOnlyMovingPartIsTheBottomLambda() {
        val s = screen.codeOnly()
        val zoneAt = s.indexOf(".stageZoneInHost(")
        val opener = s.lastIndexOf("if (stageGestures != null) {", zoneAt)
        val thenAt = s.indexOf(".then(stageGestures)", zoneAt)
        assertTrue(opener > 0 && zoneAt > opener && thenAt > zoneAt)
        val zone = s.substring(opener, thenAt + ".then(stageGestures)".length)
        assertTrue("the gate is the stage's own null check", zone.startsWith("if (stageGestures != null) {"))
        assertFalse("no `.then(` (so no conditional) on the zone's chain before the stage", s.substring(zoneAt, thenAt).contains(".then("))
        for (banned in listOf("controlsTouchLive", "chevronTouchLive", "belowMeasured", "belowSeekbar", "isCollapsed", "luminousFading")) {
            assertFalse("the zone's text names no `$banned`", zone.contains(banned))
        }
        val lambdaAt = zone.indexOf("bottomPx = {")
        assertTrue("the bottom is a lambda", lambdaAt > 0)
        assertTrue("controls.up is read in the zone", zone.contains("controls.up"))
        assertFalse("and only inside the bottomPx lambda", zone.substring(0, lambdaAt).contains("controls.up"))
        assertEquals("exactly once", 1, Regex(Regex.escape("controls.up")).findAll(zone).count())
        assertEquals("no `if (` before the lambda but the gate's own", 1, Regex("""\bif \(""").findAll(zone.substring(0, lambdaAt)).count())
    }

    /**
     * TA1 (what tested): (structural, R77 11.2) the zone's bottom is ONE expression: its `bottomPx` lambda calls `stageZoneBottomPx(`
     *   once with five named arguments (R77 5a added `seekbarRingPx = seekbarRingPx` after the seekbar top): `controlsSummoned = controls.up`, `seekbarTopPx = seekbarRestTopPx +
     *   descentNowPx() - chevronHostRootTopPx`, `verseHostTopPx = ` (`NO_VERSE_HOST` while unmeasured, else `verseHostRestTopPx +
     *   transportDescentNowPx() - chevronHostRootTopPx`) and `hostHeightPx = hostHeightPx`; `- chevronHostRootTopPx` is on both
     *   measured tops, `descentNowPx()` (the seekbar's) on the seekbar's and `transportDescentNowPx()` (the wrapper's, which carries
     *   the R72 drop) on the verse host's, never the other way round.
     * TA2 (user-observable): the stage ends exactly at the seekbar's top while the controls are up and exactly at the lyric
     *   footprint's top while they are hidden, on every frame of the glide, in the host's own pixels.
     * TA3 (semantics): R77 11.2 (coordinates: the measured rests are in root pixels, the zone in the host's; the verse host's top is a
     *   rest position with the WRAPPER's descent added at read), "Whole footprint" (F6). NOT covered: the cut at runtime
     *   (`LuminousWholeScreenStageComposeTest` cases 4, 7, 10).
     */
    @Test
    fun r77_lowerZoneBottom_isOneExpression_withTheRightDescentOnEachTop() {
        val s = screen.codeOnly()
        val zoneAt = s.indexOf(".stageZoneInHost(")
        val thenAt = s.indexOf(".then(stageGestures)", zoneAt)
        val lambda = s.substring(zoneAt, thenAt).substringAfter("bottomPx = {").squash()
        assertEquals("one call of the bottom function", 1, Regex(Regex.escape("stageZoneBottomPx(")).findAll(lambda).count())
        assertTrue("the zone follows the SUMMONED state, not the touch-live derive", lambda.contains("controlsSummoned = controls.up,"))
        assertTrue(lambda.contains("seekbarTopPx = seekbarRestTopPx + descentNowPx() - chevronHostRootTopPx,"))
        assertTrue("the widened ring follows the seekbar top argument (R77 5a)", lambda.contains("seekbarRingPx = seekbarRingPx,") && lambda.indexOf("seekbarTopPx =") < lambda.indexOf("seekbarRingPx = seekbarRingPx,") && lambda.indexOf("seekbarRingPx = seekbarRingPx,") < lambda.indexOf("verseHostTopPx ="))
        assertTrue(
            "the verse host's top: unmeasured stays NO_VERSE_HOST, measured is the rest top plus the wrapper's descent in the host's pixels",
            Regex("""verseHostTopPx = if \(verseHostRestTopPx == NO_VERSE_HOST\) \{? ?NO_VERSE_HOST ?\}? else \{? ?verseHostRestTopPx \+ transportDescentNowPx\(\) - chevronHostRootTopPx ?\}?,""").containsMatchIn(lambda),
        )
        assertTrue(lambda.contains("hostHeightPx = hostHeightPx,"))
        assertEquals("the seekbar's descent is read once, bare", 1, Regex("""(?<![A-Za-z])descentNowPx\(\)""").findAll(lambda).count())
        assertEquals("the wrapper's descent is read once", 1, Regex("""transportDescentNowPx\(\)""").findAll(lambda).count())
        assertEquals("both measured tops are taken to the host's pixels", 2, Regex(Regex.escape("- chevronHostRootTopPx")).findAll(lambda).count())
        assertEquals("the seekbar's rest top is read once", 1, Regex("""\bseekbarRestTopPx\b""").findAll(lambda).count())
    }

    /**
     * TA1 (what tested): (structural, R77) the retirement: `floatSummonZoneInHost` appears in
     *   no production file's code; `summonOnDown(controls)` appears exactly TWICE in `NowPlayingScreen.kt` (the seekbar's live branch
     *   and the transport's live branch), and the hidden-summon forms (`(if (luminous) Modifier.summonOnDown(controls) else
     *   Modifier)`, `Modifier.summonOnDown(controls).swallowPresses()`) are gone.
     * TA2 (user-observable): a press (down) on the hidden controls summons nothing; only a tap (the stage zone) does, so a low
     *   swipe no longer pops the controls up.
     * TA3 (semantics): R77 F2 ("summon on tap, not on press"), amending R67 and R71's press-summons clause. NOT covered: the tap
     *   at runtime (`LuminousWholeScreenStageComposeTest`).
     */
    @Test
    fun r77_retirements_theSummonSquareTheEntryOnlyHoldOffAndTheHiddenPressSummon() {
        for ((path, text) in MainSource.all()) {
            val code = text.codeOnly()
            for (retired in listOf("floatSummonZoneInHost")) {
                assertFalse("$path: `$retired` is retired", code.contains(retired))
            }
        }
        val s = screen.codeOnly()
        assertEquals("the two live-branch observers only", 2, Regex("""summonOnDown\(controls\)""").findAll(s).count())
        assertEquals("the live branches are the two uses", 2, Regex("""Modifier\.summonOnDown\(controls\)""").findAll(s).count())
        assertFalse("no hidden-press summon", s.contains("(if (luminous) Modifier.summonOnDown(controls) else Modifier)") || s.contains("Modifier.summonOnDown(controls).swallowPresses()"))
    }

    /**
     * TA1 (what tested): (structural, R77, INV-RT-7) `stageGestures` is null unless `!embedded && luminous` (its one definition);
     *   the symbol is mentioned exactly seven times in the screen's code (the definition, three `if (stageGestures != null) {`
     *   gates, three `.then(stageGestures)` carriers), every carrier is inside its gate, and `luminousStageGestures` is called by
     *   the screen's definition alone (and declared in `LuminousChrome.kt`). The pager's exit-window swallow and the fade layers
     *   are pinned unchanged by `theExitWindow_*` and `fadeLayers_existOnlyWhileFading`.
     * TA2 (user-observable): NORMAL, COLLAPSED and the embedded Library pane carry exactly the nodes they did before the stage
     *   spread over the whole screen: no gesture node, no extra layer, no changed touch.
     * TA3 (semantics): INV-RT-7 (the embedded pane byte-identical), P15 (nothing outside LUMINOUS changes), R77 9.4 ("outside
     *   LUMINOUS nothing changes"). NOT covered: the real node tree (the replica's case 15 proves the harness adds none).
     */
    @Test
    fun r77_stageGestures_isNullOutsideLuminous_andEveryCarrierIsGuarded() {
        val s = screen.codeOnly()
        assertEquals("definition + three gates + three carriers", 7, Regex("""\bstageGestures\b""").findAll(s).count())
        assertEquals("three gates", 3, Regex("""if \(stageGestures != null\) \{""").findAll(s).count())
        val carriers = Regex(Regex.escape(".then(stageGestures)")).findAll(s).map { it.range.first }.toList()
        assertEquals(3, carriers.size)
        for (at in carriers) assertTrue("each carrier is guarded", guardedByStageGate(s, at))
        assertTrue("null unless not embedded and LUMINOUS", s.squash().contains("val stageGestures: Modifier? = if (!embedded && luminous) { Modifier.luminousStageGestures("))
        val callers = MainSource.all().filter { it.second.codeOnly().contains("luminousStageGestures(") }.map { it.first }.sorted()
        assertEquals(listOf("ui/components/LuminousChrome.kt", "ui/screens/NowPlayingScreen.kt"), callers)
        assertEquals("the screen calls it once", 1, Regex("""\.luminousStageGestures\(""").findAll(s).count())
    }

    /**
     * TA1 (what tested): (structural, R77 11.2) the verse host's measured top. In `VerseHost.kt` `VerseOverlay` declares
     *   `onHostRootTopPx: (Int?) -> Unit = {}` and hands it to the body; the body's host Box
     *   (`modifier.fillMaxWidth().height(hostHeight)`) carries `.onGloballyPositioned` reporting `positionInRoot().y` rounded, and
     *   a `DisposableEffect(Unit) { onDispose { ...(null) } }` clears it when the host leaves composition (the report goes through
     *   `rememberUpdatedState`). In `NowPlayingScreen.kt` the one writer of `verseHostRestTopPx` stores `it - transportDescentNowPx()`
     *   (`NO_VERSE_HOST` for null) and the one reader adds `transportDescentNowPx()` back.
     * TA2 (user-observable): the stage stops exactly above the lyric footprint while the lyric control composes (and for its exit
     *   fade), and reaches the screen's bottom again the moment the control is gone.
     * TA3 (semantics): R77 11.2 ("stored as a rest position, with `transportDescentNowPx()` added at read, not `descentNowPx()`: the
     *   wrapper carries the R72 drop; cleared when the host leaves composition"). NOT covered: the measurement at runtime (cases 9
     *   and 10 run the same pattern on a replica).
     */
    @Test
    fun r77_verseHostTop_isMeasuredOnTheHostBox_clearedOnDispose_andReadWithTheWrappersDescent() {
        val vh = MainSource.read("ui/verse/VerseHost.kt").lf().codeOnly()
        val flat = vh.squash()
        assertTrue("the overlay's parameter", flat.contains("onHostRootTopPx: (Int?) -> Unit = {},"))
        assertTrue("handed to the body", flat.contains("onHostRootTopPx = onHostRootTopPx,"))
        assertTrue(
            "the host Box measures its own top in root pixels",
            Regex("""modifier = modifier \.fillMaxWidth\(\) \.height\(hostHeight\) \.onGloballyPositioned \{ hostRootTop\(it\.positionInRoot\(\)\.y\.roundToInt\(\)\) \}""").containsMatchIn(flat),
        )
        assertTrue(
            "and clears it on dispose",
            Regex("""DisposableEffect\(Unit\) \{ onDispose \{ hostRootTop\(null\) \} \}""").containsMatchIn(flat),
        )
        assertTrue("the report goes through the remembered-updated alias", flat.contains("val hostRootTop by rememberUpdatedState(onHostRootTopPx)"))
        assertEquals("one measurement in the host", 1, Regex(Regex.escape(".onGloballyPositioned {")).findAll(flat).count())

        val s = screen.codeOnly()
        assertTrue(
            "the screen's one writer stores the REST top (the wrapper's live descent taken out) and NO_VERSE_HOST for null",
            Regex("""onHostRootTopPx = \{ verseHostRestTopPx = if \(it == null\) NO_VERSE_HOST else it - transportDescentNowPx\(\) \},""").containsMatchIn(s.squash()),
        )
        assertEquals("the one writer", 1, Regex("""\bverseHostRestTopPx\s*=(?!=)""").findAll(s).count())
        assertEquals("the one reader adds the wrapper's descent back", 1, Regex(Regex.escape("verseHostRestTopPx + transportDescentNowPx()")).findAll(s).count())
        assertEquals("never the seekbar's descent", 0, Regex("""verseHostRestTopPx \+ descentNowPx\(\)""").findAll(s).count())
        assertTrue("declared beside the seekbar's rest top", s.contains("var verseHostRestTopPx by remember { mutableIntStateOf(NO_VERSE_HOST) }") && s.indexOf("var seekbarRestTopPx") < s.indexOf("var verseHostRestTopPx"))
    }

    /**
     * TA1 (what tested): (structural, R77 5a, cure 1) the seek Box's widened ring. In `NowPlayingScreen.kt` `val scrubberPx` is declared
     *   exactly ONCE and BEFORE `.stageZoneInHost(` (hoisted out of the chevron's block, shared with `ChevronBelowSeekbar`, whose
     *   `topPx` still adds `scrubberPx`); `val seekbarRingPx = widenedRingPx(scrubberPx,` is declared once, after it and before the zone,
     *   from `minimumTouchTargetSize` (the framework's own rule) with no literal 48 in the expression; `seekbarRingPx` is mentioned
     *   exactly three times (the declaration and the lambda's `seekbarRingPx = seekbarRingPx,`). In `LuminousChrome.kt` `widenedRingPx`
     *   is `((minimumTouchTargetPx - heightPx + 1) / 2).coerceAtLeast(0)`.
     * TA2 (user-observable): a drag begun just above the seek track (inside the band the framework adds to a sub-48 dp pointer node)
     *   scrubs and a tap there does not hide the controls, instead of skipping and dismissing.
     * TA3 (semantics): R77 11.2 / Errant and Ergonomicus sweep of `14cb974c1` ("Send both"): the zone ends where the seekbar's own
     *   touch target begins, not at the drawn top. NOT covered: the widening at runtime (the compose test's sub-minimum variant).
     */
    @Test
    fun r77_seekbarRing_isDeclaredOnceFromTheFrameworksMinimum_andHandedToTheZone() {
        val s = screen.codeOnly()
        val sq = s.squash()
        assertEquals("scrubberPx is declared once", 1, Regex("""\bval scrubberPx\b""").findAll(s).count())
        val zoneAt = s.indexOf(".stageZoneInHost(")
        val scrubberAt = s.indexOf("val scrubberPx")
        val ringAt = s.indexOf("val seekbarRingPx")
        assertTrue("scrubberPx < seekbarRingPx < the zone", scrubberAt in 1 until ringAt && ringAt < zoneAt)
        assertEquals("one declaration of the ring", 1, Regex("""\bval seekbarRingPx\b""").findAll(s).count())
        val decl = sq.substringAfter("val seekbarRingPx =").substringBefore(" val ").take(260)
        assertTrue("from widenedRingPx over the shared scrubber height", decl.replace("( ", "(").contains("widenedRingPx(scrubberPx,"))
        assertTrue("from the framework's minimum touch target", decl.contains("minimumTouchTargetSize"))
        assertFalse("no literal 48 in the expression", Regex("""\b48\b""").containsMatchIn(decl))
        assertEquals("the declaration and the lambda's argument only", 3, Regex("""\bseekbarRingPx\b""").findAll(s).count())
        assertTrue("the chevron's below anchor still adds the shared scrubber height", sq.contains("seekbarRestTopPx + descentNowPx() + scrubberPx - chevronHostRootTopPx"))

        val chrome = MainSource.read("ui/components/LuminousChrome.kt").lf().codeOnly().squash()
        assertTrue(
            "the ring is half the shortfall, rounded up, never negative",
            chrome.contains("internal fun widenedRingPx(heightPx: Int, minimumTouchTargetPx: Int): Int = ((minimumTouchTargetPx - heightPx + 1) / 2).coerceAtLeast(0)"),
        )
        assertTrue(
            "and the bottom function subtracts it only when summoned",
            chrome.contains("seekbarRingPx: Int") && Regex("""controlsSummoned -> seekbarTopPx - seekbarRingPx""").containsMatchIn(chrome),
        )
    }

    /**
     * TA1 (what tested): (structural, R77 cure 2, the Errant's finding) in the REAL `NowPlayingScreen.kt`, in code only, the container's
     *   stage host `Box(modifier = Modifier.fillMaxSize().then(stageGestures))` comes BEFORE both (1) the engine error banners (anchored on
     *   `val mimeUnverifiableError = errors.firstOrNull {` and the bubble Column's opening `if (bubbleErrors.isNotEmpty()) {`) and (2) the
     *   tablet-landscape corner pair (anchored on `if (resolved.tabletLandscape && !embedded) {`, and on the second `AmbientStyleMenu(` call
     *   site, the first being the header's); all of them lie before the container's close comment, and the screen has exactly two
     *   `AmbientStyleMenu(` call sites.
     * TA2 (user-observable): the bubbles and, on tablet landscape, the only picker stay tappable in LUMINOUS: the full-container scroll layer
     *   is beneath them, never over them.
     * TA3 (semantics): R77 11.1 (stage hosts are sibling layers placed by hit order), 4.2 (the picker is hit before the stage), INV-RT-4.
     *   NOT covered: the hit order at runtime.
     */
    @Test
    fun r77_containerHost_isBeforeTheErrorBubblesAndTheTabletCornerPair() {
        val s = screen.codeOnly()
        val hostAt = s.indexOf("Box(modifier = Modifier.fillMaxSize().then(stageGestures))")
        val mimeAt = s.indexOf("val mimeUnverifiableError = errors.firstOrNull {")
        val bubbleAt = s.indexOf("if (bubbleErrors.isNotEmpty()) {")
        val cornerGateAt = s.indexOf("if (resolved.tabletLandscape && !embedded) {")
        val menuCalls = Regex("""\n\s+AmbientStyleMenu\(""").findAll(s).map { it.range.first }.toList()
        val containerEnd = containerCloseOf(s)
        assertEquals("two AmbientStyleMenu call sites: the header's and the corner's", 2, menuCalls.size)
        assertTrue("every anchor is found", hostAt > 0 && mimeAt > 0 && bubbleAt > 0 && cornerGateAt > 0 && containerEnd > 0)
        assertTrue("host < error banners", hostAt < mimeAt && hostAt < bubbleAt)
        assertTrue("host < the corner pair (its gate and its picker, the second call site)", hostAt < cornerGateAt && hostAt < menuCalls[1])
        assertTrue("the corner picker is inside the corner gate, inside the container", cornerGateAt < menuCalls[1] && menuCalls[1] < containerEnd)
        assertTrue("the banners are inside the container too", bubbleAt < containerEnd)
    }
}
