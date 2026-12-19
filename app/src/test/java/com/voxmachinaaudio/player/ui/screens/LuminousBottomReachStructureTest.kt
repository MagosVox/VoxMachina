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
import kotlin.math.roundToInt

/**
 * Rite of the Luminous Immersion, R40-R42 -- the bottom reach, the inert bar and the descent.
 *
 * SCOPE: the touch behaviour (a tap on the moved play button fires, nothing in the bar zone fires, COLLAPSED still
 * swallows) is proved behaviourally in `LuminousBarReachComposeTest` (JVM Compose harness). THIS file keeps the
 * structural pins: the source structure that produces the behaviour, pinned as text, and the arithmetic of the descent
 * and the solve, hand-figured from the same expressions the source carries. It does not prove a drawn pixel or a
 * measured size.
 *
 * Attestations are per test (`Doctrine/test_attestation_charter.md`, TA1 / TA2 / TA3).
 */
class LuminousBottomReachStructureTest {

    private fun String.lf() = replace("\r\n", "\n")
    private fun String.codeOnly(): String =
        lines().filter { !it.trim().startsWith("//") && !it.trim().startsWith("*") && !it.trim().startsWith("/*") }.joinToString("\n")
    private fun String.squash() = replace(Regex("""\s+"""), " ").trim()
    /** Whitespace-free form: drops every space and line break, reads `,)` as `)` and `) { a } else { b }` as `) a else b`. */
    private fun String.canon(): String = replace(Regex("""\s+"""), "").replace(",)", ")")
        .replace(Regex("""\)\{([^{}]*)\}else\{([^{}]*)\}"""), ")$1else$2")

    private val screen: String get() = MainSource.read("ui/screens/NowPlayingScreen.kt").lf().codeOnly()
    private val main: String get() = MainSource.read("MainActivity.kt").lf().codeOnly()

    /** Text of the one function declared by [sig], from the signature through its closing brace (the `}` at the signature line's indent). */
    private fun functionText(src: String, sig: String): String {
        val at = src.indexOf(sig)
        assertTrue("$sig is declared once", at > 0 && src.indexOf(sig, at + 1) < 0)
        val indent = src.substring(src.lastIndexOf('\n', at) + 1, at).takeWhile { it == ' ' }
        val close = src.indexOf("\n$indent}\n", at)
        assertTrue("$sig closes", close > at)
        return src.substring(at, close + indent.length + 2)
    }

    /**
     * The Settings graph is composed by functions outside `onCreate` (`SettingsNav` and its four route functions), so a
     * slice of the shell no longer holds that text. An absence check that spans the shell takes these in as well.
     */
    private fun settingsGraph(): String = listOf(
        "private fun SettingsNav(", "private fun CodexRoute(", "private fun SanctumRoute(",
        "private fun AdvancedDiagnosticsRoute(", "private fun ArtificersAnnexRoute(",
    ).joinToString("\n") { functionText(main, it) }

    /**
     * The Library tab, the Playlists tab and the standalone player are likewise composed by functions outside
     * `onCreate` (`LibraryTabContent`, `PlaylistsTabContent`, `NowPlayingOverlay`). An absence check that spans the
     * shell's `when (overlay)` takes all three in as well.
     */
    private fun shellArms(): String = listOf(
        "private fun LibraryTabContent(", "private fun PlaylistsTabContent(", "private fun NowPlayingOverlay(",
    ).joinToString("\n") { functionText(main, it) }

    /**
     * The shell's own stretch from the Library arm's call to the player arm's call (the Settings and Playlists arms'
     * call sites lie in it). The slice between the two `NowPlayingScreen(` calls runs from the embedded call inside
     * `LibraryTabContent` to the standalone call inside `NowPlayingOverlay`; `PlaylistsTabContent` is declared between
     * those two functions, so that slice holds it whole. It does not hold this stretch of the shell, which lay between
     * the two calls when both were written in the shell, so an absence check over that slice adds it.
     */
    private fun betweenThePlayerCalls(): String {
        val libraryCall = main.indexOf("LibraryTabContent(")
        val playerCall = main.indexOf("NowPlayingOverlay(")
        assertTrue("the shell calls the Library arm, then the player arm", libraryCall > 0 && playerCall > libraryCall)
        assertTrue("both are the shell's calls, above the functions they call", playerCall < main.indexOf("private fun LibraryTabContent("))
        return main.substring(libraryCall, playerCall)
    }

    /** The body of the  `VoxBottomBar` composable (from its declaration to the next top-level close). */
    private fun barBody(): String {
        val at = main.indexOf("internal fun VoxBottomBar(")
        assertTrue("VoxBottomBar is declared once", at > 0 && main.indexOf("internal fun VoxBottomBar(", at + 1) < 0)
        return main.substring(at).substringBefore("\n}\n")
    }

    /**
     * TA1 (what tested): (structural, R40; Rite of the Kept Immersion 1b) in `VoxBottomBar` the inert branch is
     *   `if (inert && barBodyPx > 0 && barFaded)`, where `barFaded` is defined once, as
     *   `remember { derivedStateOf { barAlpha == 0f } }` over the bar's own 300 ms collapse fade; the branch precedes
     *   the live bar's `Box(`, it composes a `Spacer` and returns, and inside it there is no `pointerInput`, no
     *   `NavigationBarItem`, no `clickable`, no tab callback; the COLLAPSED swallow (`hideForCollapse` -> an
     *   Initial-pass `awaitPointerEvent` that consumes every change) is still present, is the live bar's only pointer node,
     *   and is gated on COLLAPSED alone; the host passes `inert = luminousOnNowPlaying` at the one call site, so only
     *   LUMINOUS on the Now Playing overlay is inert (COLLAPSED is not); the spacer is body + live inset tall.
     * TA2 (user-observable): in LUMINOUS a tap in the old bar zone reaches the control under it and cannot press a
     *   hidden tab; in COLLAPSED the invisible bar still swallows a tap; on a return to the immersive view from a tab
     *   the bar fades out with the crossfade instead of vanishing in one frame.
     * TA3 (semantics): R40, as amended by the Rite of the Kept Immersion (PF-1, the Regent 2026-11-21, "Fix it in the
     *   build": the spacer waits for the bar's fade, as COLLAPSED's bar fades). NOT proven here: that a tap really
     *   fires, or that the fade is drawn (`LuminousBarReachComposeTest` runs the bar in a Scaffold host, the entry
     *   included); the real shell's Scaffold is a device witness.
     */
    @Test
    fun inertBar_composesNoPointerNodeNorItem_andCollapsedStillSwallows_r40() {
        val bar = barBody()
        val faded = Regex("""val barFaded by remember \{ (androidx\.compose\.runtime\.)?derivedStateOf \{ barAlpha == 0f \} \}""")
        assertEquals("barFaded is one derive over the bar's own fade (derived: the 300 ms does not recompose)", 1, faded.findAll(bar.squash()).count())
        assertEquals("defined once", 1, Regex("""val barFaded\b""").findAll(bar).count())
        assertTrue("the fade it reads is the 300 ms collapse fade", bar.squash().contains("val barAlpha by animateFloatAsState( targetValue = if (hideForCollapse) 0f else 1f, animationSpec = tween(300, easing = EaseInOutCubic),"))
        val ifAt = bar.indexOf("if (inert && barBodyPx > 0 && barFaded) {")
        assertEquals("the old short-circuit (spacer on frame 1) is gone", -1, bar.indexOf("if (inert && barBodyPx > 0) {"))
        val boxAt = bar.indexOf("    Box(\n        modifier = Modifier\n            .onSizeChanged")
        assertTrue("the inert branch exists and precedes the live bar", ifAt > 0 && boxAt > ifAt)
        assertTrue("barFaded is defined before the branch that reads it", bar.indexOf("val barFaded") in 0 until ifAt)
        val inert = bar.substring(ifAt, boxAt)
        assertTrue("it composes the spacer and returns", inert.contains("Spacer(") && inert.trim().endsWith("return\n    }"))
        for (banned in listOf("pointerInput", "NavigationBarItem", "clickable", "onTabTap", "onShellTap", "awaitPointerEvent")) {
            assertFalse("the inert branch carries no `$banned`", inert.contains(banned))
        }
        val live = bar.substring(boxAt)
        assertEquals("exactly one swallow in the live bar", 1, Regex("""awaitPointerEvent\(pass = PointerEventPass\.Initial\)""").findAll(live).count())
        assertTrue("the swallow is gated on COLLAPSED only", live.squash().contains("if (hideForCollapse) Modifier.pointerInput(Unit) {"))
        assertTrue("it consumes every change", live.squash().contains(".changes.forEach { it.consume() }"))
        assertEquals("one bar call site (plus the declaration)", 2, Regex("""\bVoxBottomBar\(""").findAll(main).count())
        assertTrue("the host makes it inert in LUMINOUS-on-NowPlaying only", main.squash().contains("inert = luminousOnNowPlaying,"))
        assertFalse("never inert from the collapsed flag", main.contains("inert = isPlayerCollapsed"))
        assertTrue("the spacer keeps the bar's height: body + live inset", bar.squash().contains("height(with(density) { (barBodyPx + navBottomPx).toDp() })"))
    }

    /**
     * TA1 (what tested): (structural, R40; Rite of the Kept Immersion 1b(a), the per-child padding) in `MainActivity.kt`
     *   (1) the shell's content Box, between `{ innerPadding ->` and `shellTransition.AnimatedContent(`, is padded by
     *   `PaddingValues.Absolute(left, top, right from innerPadding, bottom = 0.dp)` ALWAYS: that region names neither
     *   `luminousReaching` nor `luminousReachProgress`, and it still holds the shell's two `BackHandler(` calls (the
     *   BackHandlers stay in the outer Box); (2) inside the `shellTransition.AnimatedContent` lambda, before
     *   `when (overlay) {`, exactly one wrapper, UNCONDITIONAL (the lambda's first statement; no `if (...) Box(` around
     *   it, no second `Box(`), whose modifier is EXACTLY `Modifier.fillMaxSize().padding(bottom = if (overlay ==
     *   ShellOverlay.NowPlaying && luminousReaching) 0.dp else innerPadding.calculateBottomPadding())` (no `.then`, no
     *   `swallowPresses` in it; v3), compared whitespace- and line-break-free (a braced `if/else` reads as the bare one,
     *   `,)` as `)`), padding keyed on the child's own `overlay` and `luminousReaching`, never on the held progress (no
     *   `luminousReachProgress` between the lambda and the `when`); (2b) the v3 cover
     *   `if (overlay == ShellOverlay.NowPlaying && shellTransition.targetState != ShellOverlay.NowPlaying)
     *   { Box(Modifier.matchParentSize().swallowPresses()) }` (braced or not) appears exactly once in MainActivity, and
     *   it is the LAST statement of the wrapper: between `when (overlay) {` and `} // per-child wrapper` (each once), the
     *   text before the cover is brace-balanced at -1 (the `when` has closed) and nothing but the cover follows it; the
     *   cover is keyed on the transition's TARGET (no `currentState` anywhere in the wrapper span); `swallowPresses` is
     *   the LuminousChrome helper (imported, defined once there, not in MainActivity, used once in MainActivity: the
     *   cover's) and MainActivity's code still holds exactly the pre-wave ONE `.consume()` and ONE `awaitPointerEvent(`
     *   (the bar's COLLAPSED swallow; counted at HEAD `d605aea03` plus the gate's diff), so no new inline loop came in;
     *   (3) `luminousReaching` is derived from the Now Playing overlay AND (LUMINOUS or the fade-out still above 0), the
     *   fade a 300 ms tween; (4) `bottomReach` is passed at exactly one call site, the standalone `NowPlayingScreen(`
     *   (not the embedded pane's), and is `if (luminousReaching) innerPadding.calculateBottomPadding() else 0.dp` (the
     *   Scaffold's own measurement, never a second one).
     * TA2 (user-observable): the stage and the descended controls reach the screen's bottom in LUMINOUS; on a return to
     *   the immersive view from a tab, the tab fading out beneath keeps its place (it is never re-laid out under the
     *   bar's space during the crossfade); the embedded pane and every other screen keep their padding. For the 300 ms
     *   after a close, nothing in the fading player reacts to a press at any level, including listeners that ignore
     *   consumption (the lyric band cannot glide a verse back, its faint chevron cannot drop you to the collapsed
     *   player); the player coming in takes touch from its first frame, and on a quick return to it mid-fade the cover
     *   is removed in the same composition when the player is the target again, its state kept; on an interrupted
     *   crossfade the kept order may leave a returning child shadowed until the fade ends (ruled residue VP-3).
     * TA3 (semantics): R40 (one bar-height value), as amended by the Rite of the Kept Immersion (PF-1, the Regent
     *   2026-11-21, "Fix it in the build"; 1c, VP-1, the Regent 2026-11-21, "Make it unreachable (Recommended)": the
     *   leaving player takes no touch, by reuse of the R67/R71 `swallowPresses`, Antecessor ADAPTABLE; v3, Logis delta
     *   P1-A: the swallow is a covering sibling composed after the content, not a modifier on it, because a modifier
     *   only consumes and listeners with `requireUnconsumed = false` still acted; the principle is proved in
     *   `LeavingCoverComposeTest`); the exit is
     *   unchanged as ruled ("Build nothing for it unless the G8 shows it"): keying the wrapper's padding on the held
     *   progress would cure the exit hop and is FORBIDDEN without his word, so its absence is pinned. The expected text
     *   is the campaign document's (Build 1b(a), 1c), not the built code. NOT covered: the layout itself, nor that
     *   `fillMaxSize()` keeps the default `SizeTransform` from animating the container (a device witness, item 5 of the
     *   Regent's eye); real hit-testing through the shell's `AnimatedContent` (that a tap on the leaving child is
     *   covered and one on the incoming child is not; text pins here, the device witness is G8 eye item 8); a press
     *   already down at the Back press (disclosed residue: it keeps its hit path); VP-3 (the Regent, "Accept as is": on
     *   an interrupted shell crossfade, e.g. Player then Library again within 300 ms, the kept `AnimatedContent` order
     *   can leave a returning child under the covered leaving player, so its presses are lost until the fade ends,
     *   at most about 300 ms, never sent elsewhere); semantics / TalkBack (the cover is a
     *   pointer node only, it adds no `disabled()`).
     */
    @Test
    fun host_reachesUnderTheBarOnlyWhileReaching_andHandsTheOneValue_r40() {
        val m = main.squash()
        assertTrue(m.contains("shellOverlay == ShellOverlay.NowPlaying && (luminousOnNowPlaying || luminousReachProgress > 0f)"))
        assertTrue(m.contains("targetValue = if (luminousOnNowPlaying) 1f else 0f, animationSpec = tween(300, easing = EaseInOutCubic), label = \"luminousReach\""))

        // (1) The outer Box: bottom 0 always, the BackHandlers still in it.
        assertEquals("one Scaffold content lambda", 1, Regex(Regex.escape("{ innerPadding ->")).findAll(main).count())
        assertEquals("one shell crossfade", 1, Regex(Regex.escape("shellTransition.AnimatedContent(")).findAll(main).count())
        val outer = main.substringAfter("{ innerPadding ->").substringBefore("shellTransition.AnimatedContent(").squash()
        assertTrue("the outer padding is the Absolute form with the Scaffold's top and sides", outer.contains("PaddingValues.Absolute( left = innerPadding.calculateLeftPadding(layoutDirection), top = innerPadding.calculateTopPadding(), right = innerPadding.calculateRightPadding(layoutDirection), bottom = 0.dp, )"))
        assertTrue("the outer Box takes a padding", outer.contains("Box(Modifier.padding("))
        assertFalse("the outer padding is unconditional: no reach term", outer.contains("luminousReaching") || outer.contains("luminousReachProgress"))
        assertFalse("and no conditional fallback to innerPadding", outer.contains("} else { innerPadding }"))
        assertEquals("the shell's two BackHandlers stay in the outer Box", 2, Regex("""\bBackHandler\(""").findAll(outer).count())

        // (2) The per-child wrapper, the first thing in the crossfade's lambda, before the `when`.
        val lambda = main.substringAfter("shellTransition.AnimatedContent(").substringBefore("when (overlay) {").squash()
        assertTrue("the crossfade's content lambda", lambda.contains("{ overlay ->"))
        // Formatting-tolerant: every whitespace and line break dropped, a trailing `,)` read as `)`, and a braced
        // `) { a } else { b }` read as `) a else b`, so the one-line form and any line-broken form compare equal.
        val head = lambda.substringAfter("{ overlay ->").canon()
        // Expected text: the campaign document, Build 1b(a) and 1c (VP-1), written out once, canonicalised the same way.
        val padding = "padding(bottom = if (overlay == ShellOverlay.NowPlaying && luminousReaching) 0.dp else innerPadding.calculateBottomPadding())"
        val wrapper = Regex("""^Box\((modifier=)?""" + Regex.escape("Modifier.fillMaxSize().$padding) {".canon()) + "\$")
        assertTrue(
            "one fillMaxSize wrapper, padded to 0 only for the Now Playing child while reaching, else the Scaffold's bottom, " +
                "and nothing else in its modifier (was: $head)",
            wrapper.matches(head),
        )
        assertFalse("v3: the wrapper's modifier carries no `.then` (the swallow left the modifier)", head.contains(".then("))
        assertFalse("v3: the wrapper's modifier carries no swallowPresses", head.contains("swallowPresses"))
        // VP-1: the wrapper is the lambda's first and only statement before the `when` (no `if (...) Box(` around it, no
        // second Box), so a reversal keeps the player's child and its state.
        assertTrue("the wrapper is the lambda's first statement: nothing (no `if`) precedes the Box", head.startsWith("Box("))
        assertEquals("one Box between the lambda and the `when`", 1, Regex(Regex.escape("Box(")).findAll(head).count())
        assertFalse("no conditional wrapper", head.contains("if(overlay==ShellOverlay.NowPlaying)Box(") || head.substringBefore("Box(").contains("if("))
        assertFalse("keyed on luminousReaching, never on the held progress (the forbidden exit cure)", lambda.contains("luminousReachProgress"))

        // (2b) v3 (Logis delta P1-A): the leaving player's cover, a sibling composed AFTER the `when`, inside the wrapper.
        val whenOpen = "when (overlay) {"
        assertEquals("one `when (overlay) {`", 1, Regex(Regex.escape(whenOpen)).findAll(main).count())
        val coverCond = "if (overlay == ShellOverlay.NowPlaying && shellTransition.targetState != ShellOverlay.NowPlaying)".canon()
        val coverBox = "Box(Modifier.matchParentSize().swallowPresses())"
        val braced = "$coverCond{$coverBox}"
        val bare = "$coverCond$coverBox"
        val mc = main.canon()
        assertEquals(
            "the cover appears exactly once in MainActivity (braced or not)",
            1,
            Regex(Regex.escape(braced)).findAll(mc).count() + Regex(Regex.escape(bare)).findAll(mc).count(),
        )
        // The per-child wrapper closes at the first `}` that is unbalanced after the `when` opens: the `when`'s own close
        // and the cover's `if` block both balance, so it is the wrapper's.
        val mainText = main
        val whenAt = mainText.indexOf(whenOpen)
        var depth = 0
        var wrapperClose = whenAt
        while (wrapperClose < mainText.length) {
            when (mainText[wrapperClose]) {
                '{' -> depth++
                '}' -> { depth--; if (depth < 0) break }
            }
            wrapperClose++
        }
        assertTrue("the per-child wrapper close is found", wrapperClose < mainText.length)
        val span = mainText.substring(whenAt + whenOpen.length, wrapperClose)
        val spanC = span.canon()
        val cover = if (spanC.endsWith(braced)) braced else bare
        assertTrue("the cover is the wrapper's last statement: nothing follows it before the wrapper closes (was: ...${spanC.takeLast(160)})", spanC.endsWith(cover))
        val beforeCover = spanC.removeSuffix(cover)
        assertEquals(
            "the text before the cover closes the `when` and nothing more (net brace depth -1): the cover is a sibling of the content, not inside it",
            -1,
            beforeCover.count { it == '{' } - beforeCover.count { it == '}' },
        )
        assertFalse(
            "the cover is keyed on the transition's target, never `currentState` (that would cover the incoming player)",
            (mainText.substring(mainText.indexOf("{ overlay ->", mainText.indexOf("shellTransition.AnimatedContent(")), wrapperClose) + settingsGraph() + shellArms()).contains("currentState"),
        )
        // The swallow is the LuminousChrome helper, imported, not a new loop. Pre-wave counts (HEAD `d605aea03` plus the
        // gate's own diff, comments removed): ONE `.consume()` and ONE `awaitPointerEvent(` in MainActivity, both the bar's
        // COLLAPSED swallow; no `swallowPresses` at all.
        assertTrue("imported from ui.components", main.contains("import com.voxmachinaaudio.player.ui.components.swallowPresses\n"))
        assertFalse("not redefined in MainActivity", main.contains("fun Modifier.swallowPresses"))
        assertEquals("one swallowPresses use in MainActivity: the cover's", 1, Regex(Regex.escape("swallowPresses()")).findAll(main).count())
        assertEquals("the one definition lives in LuminousChrome", 1, Regex(Regex.escape("internal fun Modifier.swallowPresses()")).findAll(MainSource.read("ui/components/LuminousChrome.kt").lf().codeOnly()).count())
        assertEquals("no new consume loop in MainActivity (pre-wave: one, the bar's)", 1, Regex("""\.consume\(\)""").findAll(main).count())
        assertEquals("no new pointer-event loop in MainActivity (pre-wave: one, the bar's)", 1, Regex("""\bawaitPointerEvent\(""").findAll(main).count())

        assertEquals(1, Regex("""bottomReach = """).findAll(main).count())
        assertTrue(m.contains("bottomReach = if (luminousReaching) innerPadding.calculateBottomPadding() else 0.dp,"))
        val first = main.indexOf("NowPlayingScreen(")
        val second = main.indexOf("NowPlayingScreen(", first + 1)
        assertTrue(first > 0 && second > first)
        assertFalse("the first (embedded pane) call passes no reach", (main.substring(first, second) + betweenThePlayerCalls() + settingsGraph()).contains("bottomReach"))
        assertTrue("and it is the embedded one", main.substring(first, second).contains("embedded = true"))
        assertTrue("the standalone call after it carries the reach", main.substring(second).substringBefore("onNavigateToAlbum").contains("bottomReach"))
    }

    /**
     * TA1 (what tested): (structural + arithmetic, R40) the art's solve height. The screen's one canvas value is
     *   `maxHeight.value - reachDp.value` and is the only `canvasHeightDp` definition, handed plain to the budget solve;
     *   `reachDp` is `if (embedded) 0.dp else bottomReach` and `bottomReach` defaults to 0.dp. Hand figure: a 915 dp window,
     *   24 dp status bar, 80 dp bar footprint: without reach the content Box is 915-24-80 = 811 dp and canvas = 811; with
     *   reach the Box is 915-24 = 891 dp (bottom padding dropped) and canvas = 891-80 = 811. Equal for any footprint.
     * TA2 (user-observable): the art keeps its size and place when the immersive view reaches under the bar.
     * TA3 (semantics): R40 "the art's solve height is unchanged". NOT proven: that Compose measures `maxHeight` as the
     *   arithmetic assumes.
     */
    @Test
    fun artSolve_isTheSameWithAndWithoutReach_r40() {
        val s = screen
        assertEquals("one canvas definition", 1, Regex("""val canvasHeightDp = """).findAll(s).count())
        assertTrue(s.contains("val canvasHeightDp = maxHeight.value - reachDp.value"))
        assertEquals("the solve takes it plain", 1, Regex("""\n\s+canvasHeightDp = canvasHeightDp,\n""").findAll(s).count())
        assertTrue("reach is 0 when embedded; default is 0.dp", s.contains("val reachDp = if (embedded) 0.dp else bottomReach") && s.contains("bottomReach: androidx.compose.ui.unit.Dp = 0.dp,"))
        assertTrue("the spacer takes the reach back out of the pager container, only with a reach", s.contains("if (reachDp > 0.dp) Spacer(modifier = Modifier.height(reachDp))"))
        for ((window, status, footprint) in listOf(Triple(915f, 24f, 80f), Triple(2560f / 2.625f, 24f, 56f), Triple(600f, 0f, 0f))) {
            val without = window - status - footprint
            val boxWithReach = window - status
            assertEquals("canvas for $window", without, boxWithReach - footprint, 1e-3f)
        }
        assertEquals(811f, 915f - 24f - 80f, 0f)
    }

    /**
     * TA1 (what tested): (structural + arithmetic, R42, R43) the descent. `descendPx = (reachPx - navInsetPx).coerceAtLeast(0)`;
     *   R43 named the product once, `descentNowPx = { (descendPx * luminousProgress).roundToInt() }`, so the chevron places by
     *   the SAME lambda; the modifier is `Modifier.offset { IntOffset(0, descentNowPx()) }` (the LAMBDA overload,
     *   which reads the animated state in the placement phase, so nothing recomposes per frame; no `Dp` offset, no
     *   `animateDpAsState`), applied to exactly the slider (`modifier = descendInLuminous`) and, R72, the transport wrapper
     *   (`.then(transportDescend)`: the same descent plus the landscape drop); with descendPx 0 it is plain `Modifier`. Hand figure: reach 80 dp, inset 24 dp at
     *   density 2.625 -> 210 px and 63 px, descendPx 147: progress 0 -> 0, 0.5 -> 74 (73.5 rounds up), 1 -> 147
     *   (= reach - inset); an inset at or over the reach clamps to 0.
     * TA2 (user-observable): the seekbar and transport glide down with the fade, rest just above the nav inset in
     *   LUMINOUS, and rise again as it fades out.
     * TA3 (semantics): R42. NOT proven: that the nodes actually move on a device (the arithmetic is the formula restated).
     */
    @Test
    fun descent_isZeroAtZero_reachMinusInsetAtOne_andIsPlacedNotRecomposed_r42() {
        val s = screen
        val sq = s.squash()
        assertTrue(sq.contains("val descendPx = ((with(LocalDensity.current) { reachDp.roundToPx() }) - navInsetPx).coerceAtLeast(0)"))
        assertEquals("the one descent value, defined once", 1, Regex(Regex.escape("val descentNowPx: () -> Int = { (descendPx * luminousProgress).roundToInt() }")).findAll(s).count())
        assertTrue(sq.contains("val descendInLuminous = if (descendPx > 0) { Modifier.offset { IntOffset(0, descentNowPx()) } } else { Modifier }"))
        assertEquals("definition + the slider (R71/R72: the wrapper now takes `transportDescend`)", 2, Regex("""\bdescendInLuminous\b""").findAll(s).count())
        assertEquals("the chevron's anchor adds the live descent in its own top lambda; no descent parameter is handed to the host", 0, Regex(Regex.escape("descentPx = descentNowPx,")).findAll(s).count())
        assertEquals("the anchor's top lambda reads the one descent value", 1, Regex(Regex.escape("topPx = { seekbarRestTopPx + descentNowPx() + scrubberPx - chevronHostRootTopPx },")).findAll(s).count())
        assertTrue("the slider takes it and reports its rest top (R70b; R73 moved the floors to the wrapper)", sq.contains("modifier = contentMargin.then(descendInLuminous).onGloballyPositioned { seekbarRestTopPx = it.positionInRoot().y.roundToInt() - descentNowPx()"))
        assertTrue("R72: the wrapper's own descent is the seekbar's plus the landscape drop, in the same placement-phase lambda form", sq.contains("val transportDescentNowPx: () -> Int = { descentNowPx() + transportDropNowPx() } val transportDescentFullPx = descendPx + transportDropPx") && sq.contains("val transportDescend = if (descendPx > 0) { Modifier.offset { IntOffset(0, transportDescentNowPx()) } } else { Modifier }"))
        assertTrue("the transport row publishes its REST bottom (the live descent taken out)", sq.contains("transportRowRestTopPx = (it.positionInRoot().y + it.size.height).roundToInt() - transportDescentNowPx()"))
        assertTrue("the chevron's below anchor adds the live descent back in placement, so it never lags a frame", sq.contains("topPx = { seekbarRestTopPx + descentNowPx() + scrubberPx - chevronHostRootTopPx }") && sq.contains("limitPx = { transportRowRestTopPx + transportDescentNowPx() - chevronHostRootTopPx }"))
        assertTrue("R72: the wrapper takes it", sq.contains("contentMargin .fillMaxWidth() .then(transportDescend) .onGloballyPositioned {"))
        assertEquals("R72: the drop is defined once, progress times a whole-pixel figure", 1, Regex(Regex.escape("val transportDropNowPx: () -> Int = { (transportDropPx * luminousProgress).roundToInt() }")).findAll(s).count())
        assertTrue("R72: capped by the navigation inset; the landscape-shaped canvas only, never embedded", sq.contains("val transportDropPx = if (landscapeShaped && !embedded) { minOf(with(LocalDensity.current) { LANDSCAPE_TRANSPORT_DROP.roundToPx() }, navInsetPx) } else { 0 }"))
        assertEquals("R73: the floors are written once each, from the wrapper (never the seekbar)", 1, Regex("""controlsRestTop\s*=""").findAll(s).count())
        assertEquals(1, Regex("""controlsRootTop\s*=""").findAll(s).count())
        assertTrue("R70d/R73: the rest top takes the live descents out and the full ones in (stable through the glide)", sq.contains("luminousLight.controlsRootTop = liveTop luminousLight.controlsRestTop = (liveTop - transportDescentNowPx() + transportDescentFullPx).roundToInt().toFloat()"))
        assertTrue("R71: the seekbar's alpha is 1 outside LUMINOUS (no dip: Juris P2-1)", sq.contains(".graphicsLayer { alpha = minOf(1f, controlsAlpha + 1f - luminousProgress) }"))
        // C2: the R71 modifiers are attached only while `luminousFading` (the chrome fade's own pattern, ui.U2/INV-RT-7): the lerp,
        // the summon observer, the consume-all swallow and the disabled() semantics live inside that branch alone; the else is plain.
        val seek = sq.substringAfter("modifier = contentMargin.then(descendInLuminous).onGloballyPositioned {").substringBefore("onSeekMs = {")
        val gated = seek.substringAfter(".then( if (luminousFading) {").substringBefore("} else { Modifier }, ),")
        assertTrue("the gate and its plain else exist", seek.contains(".then( if (luminousFading) {") && seek.contains("} else { Modifier }, ),"))
        for (needle in listOf("alpha = minOf(1f, controlsAlpha + 1f - luminousProgress)", "disabled()")) {
            assertEquals("inside the gate: $needle", 1, Regex(Regex.escape(needle)).findAll(gated).count())
            assertEquals("and nowhere else on the slider: $needle", 1, Regex(Regex.escape(needle)).findAll(seek).count())
        }
        assertEquals("the swallow: the exit branch and the hidden branch, both inside the gate and nowhere else on the slider", 2, Regex(Regex.escape("swallowPresses()")).findAll(gated).count())
        assertEquals(2, Regex(Regex.escape("swallowPresses()")).findAll(seek).count())
        // Pass 6 (P2-3, Q2/Q3): on the way OUT the seekbar is dead until half drawn, swallowed with no summon; the branch lives inside the gate, so
        // NORMAL, COLLAPSED and the embedded pane (no gate) carry nothing.
        assertTrue("the exit branch", gated.replace(Regex("""\s+"""), " ").contains("if (!luminous) { if (seekbarExitLive) Modifier else Modifier.swallowPresses() }"))
        assertTrue("its semantics follow the same liveness", gated.contains(".semantics { if (if (luminous) !controlsTouchLive else !seekbarExitLive) disabled() }"))
        assertFalse("the exit branch summons nothing: the one summon is under luminous", gated.substringAfter("if (!luminous) {").substringBefore("} else if (controlsTouchLive)").contains("summonOnDown"))
        assertEquals("the summon observer: both branches inside the gate, none outside", Regex(Regex.escape("summonOnDown(controls)")).findAll(seek).count(), Regex(Regex.escape("summonOnDown(controls)")).findAll(gated).count())
        assertEquals("R77: ONE summon branch remains on the slider: the live one observes; the hidden branch is the swallow alone", 1, Regex(Regex.escape("Modifier.summonOnDown(controls)")).findAll(gated).count())
        val hiddenBranch = gated.substringAfter("} else if (controlsTouchLive) {").substringAfter("} else {").substringBefore("}")
        assertEquals("the hidden branch is the swallow alone, with no summon", "Modifier.swallowPresses()", hiddenBranch.trim())
        assertFalse("no Dp-valued descent", Regex("""offset\(\s*y\s*=""").containsMatchIn(sq.substringAfter("val descendInLuminous")))
        assertFalse("no per-frame animated Dp", s.contains("animateDpAsState"))
        assertTrue("the inset is read, only when reached", sq.contains("val navInsetPx = if (reachDp > 0.dp) WindowInsets.navigationBars.getBottom(LocalDensity.current) else 0"))
        assertEquals("the slider takes the modifier on its own Column", 1, Regex("""Column\(modifier = modifier\.fillMaxWidth\(\)\)""").findAll(s).count())

        fun descent(reachPx: Int, insetPx: Int, p: Float): Int = (reachPx - insetPx).coerceAtLeast(0).let { (it * p).roundToInt() }
        assertEquals(0, descent(210, 63, 0f))
        assertEquals(74, descent(210, 63, 0.5f))
        assertEquals(147, descent(210, 63, 1f))
        assertEquals(0, descent(63, 63, 1f))
        assertEquals(0, descent(40, 63, 1f))
    }

    /**
     * TA1 (what tested): (structural) NORMAL, COLLAPSED and the embedded pane carry no reach node or modifier. Every
     *   consumer of `reachDp` is gated on `reachDp > 0.dp` (the ambient padding, the inset read, the trailing spacer) or is
     *   the value itself / its px conversion feeding the gated offset (`descendPx > 0`); `reachDp` is 0 when `embedded`; the
     *   host hands 0.dp whenever `luminousReaching` is false; so with no reach the Column holds no extra Spacer, the ambient
     *   takes a bare `Modifier`, and the slider and transport take a bare `Modifier`.
     * TA2 (user-observable): the ordinary player, the collapsed player and the embedded pane are unchanged.
     * TA3 (semantics): INV-RT-7. NOT proven: the composed node tree (no host).
     */
    @Test
    fun noReach_meansNoNodeAndNoModifier_inNormalCollapsedAndEmbedded() {
        val sq = screen.squash()
        assertTrue(sq.contains("modifier = if (reachDp > 0.dp) Modifier.padding(bottom = reachDp) else Modifier,"))
        val all = Regex("""reachDp""").findAll(sq).count()
        val known = Regex("""reachDp > 0\.dp|val reachDp = |reachDp\.roundToPx\(\)|reachDp\.value|padding\(bottom = reachDp\)|height\(reachDp\)""").findAll(sq).count()
        assertEquals("every use of reachDp is one of the gated or derived forms", all, known)
        assertTrue(sq.contains("val reachDp = if (embedded) 0.dp else bottomReach"))
        assertEquals(1, Regex("""Spacer\(modifier = Modifier\.height\(reachDp\)\)""").findAll(sq).count())
        assertEquals(1, Regex("""Modifier\.offset \{ IntOffset\(0, descentNowPx\(\)\) \}""").findAll(sq).count())
        assertTrue(main.squash().contains("bottomReach = if (luminousReaching) innerPadding.calculateBottomPadding() else 0.dp,"))
    }
}
