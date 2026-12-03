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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Sounding Line, G2: source-structural witnesses for the Player Visualizer band's gate and shape (L1, L2, L4, L6).
 * The real screen composes only on a device, so the cheapest honest proof on the JVM is the house idiom of
 * `LuminousWiringStructureTest`: read the production text and pin the structure. The behaviour the pins point at (the
 * semantics-neutral band behind the content, the byte-identity of the embedded pane) is run on the emulator by
 * `NowPlayingCollapsedZoneBaselineTest`; the band's composed loop is `SoundingLineBandComposeTest`.
 *
 * DECLARED LIMIT (TA3 for every test here): a text pin proves the cited statements exist in the cited shape and place; it
 * does not prove the composition runs them or what they draw. The gate is the band's call site in `NowPlayingScreen.kt`
 * and `SoundingLine.kt`.
 */
class PlayerVisualizerWiringStructureTest {

    private fun String.lf() = replace("\r\n", "\n")

    private fun String.codeOnly(): String =
        lines().filter { !it.trim().startsWith("//") && !it.trim().startsWith("*") && !it.trim().startsWith("/*") }.joinToString("\n")

    private val screen: String get() = MainSource.read("ui/screens/NowPlayingScreen.kt").lf().codeOnly()

    private val line: String get() = MainSource.read("ui/components/SoundingLine.kt").lf().codeOnly()

    /**
     * TA1 (what tested): in `NowPlayingScreen.kt` the view model's toggle is read once; the gate
     *   `if (playerVisualizer && !embedded && !luminous) {` (the three terms in the lock's order, `&&`-joined) occurs once and
     *   opens the one `SoundingLineBand(` call (only the scrubber half's `val` between them); the band's arguments are the
     *   view model's `luminousReader` and the engine's playing truth, never the raw toggle; no `SoundingLineSource` exists.
     *   Fails if `!luminous` or `!embedded` is dropped, or the band is composed outside the gate.
     * TA2 (user-observable): inside the immersive view and in the tablet's embedded pane the player is plain whatever the
     *   Display toggle says.
     * TA3 (semantics): L2 (one forcer: `toggle && !embedded && !luminous`). A text pin; the composed behaviour is the
     *   emulator's witness (`NowPlayingCollapsedZoneBaselineTest`).
     */
    @Test
    fun theGate_isToggleAndNotEmbeddedAndNotLuminous_atTheBandsCallSite() {
        val s = screen
        assertTrue(Regex("""val playerVisualizer by viewModel\.playerVisualizer\.collectAsState""").containsMatchIn(s))
        val gate = Regex("""if\s*\(\s*playerVisualizer\s*&&\s*!embedded\s*&&\s*!luminous\s*\)\s*\{""").findAll(s).toList()
        assertEquals("the gate occurs once", 1, gate.size)
        assertEquals("the band is called once", 1, Regex("""SoundingLineBand\(""").findAll(s).count())
        val band = s.indexOf("SoundingLineBand(")
        assertTrue("the gate opens the band", band > gate[0].range.last && band - gate[0].range.last < 200)
        assertFalse("no source object", s.contains("SoundingLineSource") || line.contains("SoundingLineSource"))
        val args = s.substring(band, s.indexOf("\n                )", band))
        assertTrue(args.contains("reader = viewModel.luminousReader"))
        assertTrue(args.contains("enginePlaying = { isSessionActive && !isPaused }"))
        assertFalse("the raw toggle is not an argument", args.contains("playerVisualizer"))
    }

    /**
     * TA1 (what tested): the band is the content host's first child: in `NowPlayingScreen.kt` its call comes after the host's
     *   `val resolved = resolveNowPlayingBudget(` (inside the content `BoxWithConstraints(`, which follows the stage's
     *   `LuminousHushAndGrain(`) and before the first content `Column(`; the centre is the scrubber's centre in the host's
     *   pixels: `seekbarRestTopPx + scrubberHalfPx + descentNowPx() - chevronHostRootTopPx`. Fails if the band is moved behind
     *   or into the content, or its anchor arithmetic is changed.
     * TA2 (user-observable): the header, art, bar and buttons draw over the light, never under it; the light sits on the bar.
     * TA3 (semantics): L4 (behind the content). A text pin of order and arithmetic only; the anchor's behaviour is
     *   `SoundingLineBandComposeTest.theBandFollowsItsCentre`.
     */
    @Test
    fun theBand_isTheContentHostsFirstChild_anchoredOnTheScrubber() {
        val s = screen
        val hush = s.indexOf("LuminousHushAndGrain(light = luminousLight")
        val host = s.indexOf("BoxWithConstraints(", hush)
        val resolved = s.indexOf("val resolved = resolveNowPlayingBudget(", host)
        val band = s.indexOf("SoundingLineBand(")
        val column = s.indexOf("Column(", band)
        assertTrue("the stage's hush precedes the content host", hush in 1 until host)
        assertTrue("the host precedes its budget", host in 1 until resolved)
        assertTrue("the band is after the budget", resolved in 1 until band)
        assertTrue("and before the content Column", column > band)
        assertTrue("no other composable opens between the budget's end and the gate",
            !s.substring(resolved, band).contains("Column(") && !s.substring(resolved, band).contains("Box("))
        assertTrue(s.contains("centreYPx = { seekbarRestTopPx + scrubberHalfPx + descentNowPx() - chevronHostRootTopPx }"))
        assertFalse("the root-sibling anchor is gone", s.contains("scrubberLineRestYPx"))
    }

    /**
     * TA1 (what tested): in `SoundingLine.kt` there is exactly one `withFrameNanos`, inside the block of
     *   `LaunchedEffect(feed, started)` (the stage's shape, L6); the effect returns early when not started, and
     *   `reader.reset()` follows that return and precedes the loop; the effect holds no ring arm or release; the ring's arm
     *   and release are a `DisposableEffect(lifecycle, thread)` observer (ON_START arms, ON_STOP releases, dispose
     *   releases); exactly one `graphicsLayer` that carries `clip = true`, no `clipToBounds`; exactly one `Canvas(`, one
     *   `LuminousFeed(` and one `FilamentThread(`; the fade rides the stage's `LuminousLight.SETTLE_TAU_S`; the history is
     *   the default-capacity `LuminousPointHistory()`; and the file contains no `semantics`, `pointerInput`, `RenderEffect`,
     *   `clickable` or `pointer`. Fails if a second loop, a semantics or a pointer node is added, or the reset, the started
     *   guard or the observer is dropped.
     * TA2 (user-observable): the band costs nothing while the app is not visible and cannot intercept a touch or change what
     *   a screen reader hears.
     * TA3 (semantics): L4 (no semantics, no pointer node), L6 (reset then poll; ring released when unseen), L3 (history
     *   `DEFAULT_CAPACITY`). A text pin; it does not prove the loop stops (the composed tests do).
     */
    @Test
    fun theBand_hasOneLoopObserverRingAndLayer_andNoSemanticsOrPointerNode() {
        val src = line
        val effect = Regex("""LaunchedEffect\(\s*feed\s*,\s*started\s*\)""").find(src)
        assertTrue("`LaunchedEffect(feed, started)` exists", effect != null)
        val frames = Regex("""withFrameNanos""").findAll(src).filter { !src.substring(0, it.range.first).endsWith("import androidx.compose.runtime.") }.toList()
        assertEquals("exactly one per-frame loop", 1, frames.size)
        val between = src.substring(effect!!.range.first, frames[0].range.first)
        assertTrue("the loop is inside the effect's block", between.count { it == '{' } > between.count { it == '}' })
        val guard = between.indexOf("if (!started) return@LaunchedEffect")
        assertTrue("early return when not started", guard >= 0)
        assertTrue("the reader is reset after the guard and before the loop", between.indexOf("reader.reset()") > guard)
        val beforeLoop = between.substringBefore("val onFrame")
        assertFalse("the effect arms and releases nothing before the loop", beforeLoop.contains("thread.arm()") || beforeLoop.contains("thread.release()"))
        val observer = src.substringAfter("DisposableEffect(lifecycle, thread)").substringBefore("LaunchedEffect(")
        assertTrue(Regex("""ON_START\s*->\s*thread\.arm\(\)""").containsMatchIn(observer))
        assertTrue(Regex("""ON_STOP\s*->\s*thread\.release\(\)""").containsMatchIn(observer))
        assertTrue(Regex("""onDispose\s*\{[^}]*thread\.release\(\)""").containsMatchIn(observer))
        assertEquals("one graphicsLayer", 1, Regex("""graphicsLayer""").findAll(src).filter { !src.substring(0, it.range.first).endsWith("import androidx.compose.ui.graphics.") }.count())
        assertTrue("it clips", src.contains("clip = true"))
        assertFalse("no clipToBounds", src.contains("clipToBounds"))
        assertEquals(1, Regex("""Canvas\(""").findAll(src).count())
        assertEquals(1, Regex("""LuminousFeed\(""").findAll(src).count())
        assertEquals(1, Regex("""FilamentThread\(""").findAll(src).count())
        assertTrue("the fade is the stage's settle", src.contains("LuminousLight.SETTLE_TAU_S"))
        assertTrue("default-capacity history", src.contains("LuminousPointHistory()"))
        for (banned in listOf("semantics", "pointerInput", "RenderEffect", "clickable", "pointer")) {
            assertFalse("SoundingLine.kt holds no `$banned`", src.contains(banned))
        }
    }

    /**
     * TA1 (what tested): in the band's frame callback (`val onFrame: (Long) -> Unit = { frameNs ->`, handed to
     *   `withFrameNanos(onFrame)`): `feed.poll(frameNs)` comes first, before the rest guard
     *   `if (fade.floatValue == 0f && !feed.live) {`; the guard's branch holds `light.colours.step(dt)` and no `light.update(`
     *   or `thread.arm()`; `light.update(` occurs once and only in the `else` branch, preceded there by the lift's arm
     *   `if (fade.floatValue == 0f && lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) thread.arm()`; the fade's
     *   arithmetic (`val next =`) is after the whole if/else; it snaps at both ends (`next < SOUNDING_LINE_FADE_EPSILON` to
     *   0f, `next > 1f - SOUNDING_LINE_FADE_EPSILON` to 1f); and the rest edge `if (before > 0f && after == 0f) {` holds
     *   `thread.release()` then `light.resetPicture(hushed = false)` and no `thread.arm()`. Fails if the guard changes, the
     *   update leaks into the rest branch, the arm leaves its STARTED-guarded place, either snap goes, or the edge re-arms.
     * TA2 (user-observable): a resting player costs no trail work and the next play regrows from nothing.
     * TA3 (semantics): L9. A text pin (the arm's placement closes a race no behavioural test reaches); the behaviour is
     *   `SoundingLineBandComposeTest` (polls at rest, no trail worker at rest, the lift after a rest and after a stop at rest).
     */
    @Test
    fun theIdleRest_guardsTheUpdate_armsOnTheLiftUnderStarted_andTheEdgeReleasesWithoutArming() {
        val src = line
        assertEquals("one frame wait, the stored callback", 1, Regex("""withFrameNanos\(onFrame\)""").findAll(src).count())
        val loop = src.substringAfter("val onFrame: (Long) -> Unit = { frameNs ->")
        val poll = loop.indexOf("feed.poll(frameNs)")
        val guardRe = Regex("""if\s*\(\s*fade\.floatValue\s*==\s*0f\s*&&\s*!feed\.live\s*\)\s*\{""").find(loop)
        assertTrue("guard present", guardRe != null)
        val guard = guardRe!!.range.first
        assertTrue("the poll precedes the guard", poll in 0 until guard)
        val elseAt = loop.indexOf("} else {", guard)
        assertTrue("an else follows the guard", elseAt > guard)
        val restBranch = loop.substring(guard, elseAt)
        assertTrue("the rest branch steps the colours", restBranch.contains("light.colours.step(dt)"))
        assertFalse("and does not update", restBranch.contains("light.update("))
        assertFalse("nor arm", restBranch.contains("thread.arm()"))
        assertEquals("one update in the file", 1, Regex("""light\.update\(""").findAll(src).count())
        val update = loop.indexOf("light.update(")
        assertTrue("it is in the else branch", update > elseAt)
        val arm = Regex("""if\s*\(\s*fade\.floatValue\s*==\s*0f\s*&&\s*lifecycle\.currentState\.isAtLeast\(Lifecycle\.State\.STARTED\)\s*\)\s*thread\.arm\(\)""").find(loop)
        assertTrue("the lift's STARTED-guarded arm is in the else branch before the update", arm != null && arm.range.first in elseAt until update)
        assertEquals("the arm occurs once in the callback", 1, Regex("""thread\.arm\(\)""").findAll(loop.substringBefore("while (true)")).count())
        val next = loop.indexOf("val next =")
        assertTrue("the fade arithmetic is after the whole if/else", next > loop.indexOf("trails = thread.trails"))
        assertTrue("snaps to 0", Regex("""target\s*==\s*0f\s*&&\s*next\s*<\s*SOUNDING_LINE_FADE_EPSILON\s*->\s*0f""").containsMatchIn(loop))
        assertTrue("snaps to 1", Regex("""target\s*==\s*1f\s*&&\s*next\s*>\s*1f\s*-\s*SOUNDING_LINE_FADE_EPSILON\s*->\s*1f""").containsMatchIn(loop))
        val edge = loop.indexOf("if (before > 0f && after == 0f) {")
        assertTrue("the rest edge follows the fade", edge > next)
        val edgeBody = loop.substring(edge).substringBefore("while (true)")
        val rel = edgeBody.indexOf("thread.release()")
        val reset = edgeBody.indexOf("light.resetPicture(hushed = false)")
        assertTrue("release, then reset", rel >= 0 && reset > rel)
        assertFalse("the edge does not arm", edgeBody.contains("thread.arm()"))
    }

    /**
     * TA1 (what tested): in `LuminousFilamentCog.kt`, `FilamentCogRenderer` holds a `FilamentThread()` and draws its thread
     *   and trails through it (`thread.drawThread(`, `thread.drawTrails(`), and holds no `LuminousThreadPainter(` of its own
     *   (the band's `FilamentThread` is the other holder). Fails if the stage draws the thread by a private path, so the
     *   stage and the band would no longer share code.
     * TA2 (user-observable): the Player Visualizer's light is the stage's light, not a lookalike.
     * TA3 (semantics): the redesign's reuse (one thread, two surfaces). A text pin.
     */
    @Test
    fun theStageRenderer_drawsItsThreadThroughFilamentThread() {
        val src = MainSource.read("ui/components/LuminousFilamentCog.kt").lf().codeOnly()
        val renderer = src.substringAfter("internal class FilamentCogRenderer(")
        assertTrue("it holds a FilamentThread", renderer.contains("private val thread = FilamentThread()"))
        assertTrue("draws the thread through it", renderer.contains("thread.drawThread("))
        assertTrue("draws the trails through it", renderer.contains("thread.drawTrails("))
        assertFalse("no private painter for the thread", renderer.substringBefore("\ninternal class ").contains("LuminousThreadPainter("))
    }

    /**
     * TA1 (what tested): the Display toggle row is the LAST statement-level row of `SettingsDisplaySection`: the text
     *   `title = "Player Visualizer"` occurs once, after `"Text Contrast"` and before the section's closing rule
     *   (`HorizontalDivider`). Fails if it is placed before Text Contrast or after the rule.
     * TA2 (user-observable): the new switch is the last thing in Settings > Display.
     * TA3 (semantics): L1 (row last, after Text Contrast). Redundant to the composed row-order test by design (this one
     *   also fails if a future edit moves the row behind the rule); a text pin only.
     */
    @Test
    fun theDisplayRow_isAfterTextContrast_andBeforeTheClosingRule() {
        val src = MainSource.read("ui/screens/settings/SettingsDisplaySection.kt").lf().codeOnly()
        val body = src.substringAfter("fun SettingsDisplaySection(")
        val pv = body.indexOf("\"Player Visualizer\"")
        assertEquals("one row", pv, body.lastIndexOf("\"Player Visualizer\""))
        assertTrue("present", pv > 0)
        assertTrue("after Text Contrast", pv > body.indexOf("\"Text Contrast\""))
        assertTrue("before the closing rule", pv < body.lastIndexOf("HorizontalDivider("))
    }

    /** The declared seed of the view model's `_playerVisualizer` and the store's fallback for `KEY_PLAYER_VISUALIZER`, each as written (every occurrence). */
    private fun seedAndFallback(viewModel: String, store: String): Pair<List<String>, List<String>> =
        Regex("""private val _playerVisualizer = MutableStateFlow\((\w+)\)""").findAll(viewModel).map { it.groupValues[1] }.toList() to
            Regex("""it\[KEY_PLAYER_VISUALIZER]\s*\?:\s*(\w+)""").findAll(store).map { it.groupValues[1] }.toList()

    /**
     * TA1 (what tested): in `PlaybackViewModel.kt` the one declaration of `_playerVisualizer` is seeded
     *   `MutableStateFlow(false)`; in `PlaybackStateStore.kt` the one read of `KEY_PLAYER_VISUALIZER` falls back with
     *   `?: true`. Mutations (in memory): the seed flipped to `true`, and the fallback flipped to `false`; each must be seen.
     * TA2 (user-observable): a listener who never chose gets the Player Visualizer on; a listener who switched it off never
     *   sees the band in the moment before the stored choice is read after a launch.
     * TA3 (semantics): the owner's order (enabled by default; a stored choice is kept). The two values differ on purpose:
     *   the store's fallback is the default for nothing stored, the seed is only what the screen reads before the store
     *   has answered, and `false` there shows nothing to anyone, which is the one value that wrongs no stored choice. A text
     *   pin; it does not prove the view model collects the store (the screen's read of the toggle is pinned above).
     */
    @Test
    fun theViewModelsSeedIsOff_whileTheStoresFallbackIsOn() {
        val vm = MainSource.read("ui/viewmodel/PlaybackViewModel.kt").lf().codeOnly()
        val store = MainSource.read("persistence/PlaybackStateStore.kt").lf().codeOnly()
        assertEquals(listOf("false") to listOf("true"), seedAndFallback(vm, store))

        val seedLine = "private val _playerVisualizer = MutableStateFlow(false)"
        val seedFlipped = vm.replace(seedLine, seedLine.replace("false", "true"))
        assertEquals(listOf("true") to listOf("true"), seedAndFallback(seedFlipped, store))
        val fallback = "it[KEY_PLAYER_VISUALIZER] ?: true"
        val fallbackFlipped = store.replace(fallback, fallback.replace("true", "false"))
        assertEquals(listOf("false") to listOf("false"), seedAndFallback(vm, fallbackFlipped))
    }
}
