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
 * Rite of the Kept Immersion, Build 1d: Back from the player returns to DSP when the player was opened from DSP
 * (the Regent, 2026-11-21, "Player→DSP only"); the mirror (DSP opened from the player, Back returns to the player)
 * is NOT built.
 *
 * SCOPE: two halves. The structural pins hold `MainActivity.kt`'s source to the campaign document's text, §1d (the
 * record, the one door, the close body, no new handler). The model test drives a local copy of the document's two
 * rules through the ruled sequences. Neither hosts `MainActivity`: Back at runtime on the real shell is the G8 witness.
 *
 * Attestations are per test (`Doctrine/test_attestation_charter.md`, TA1 / TA2 / TA3).
 */
class ShellPlayerReturnStructureTest {

    private fun String.lf() = replace("\r\n", "\n")
    private fun String.codeOnly(): String =
        lines().filter { !it.trim().startsWith("//") && !it.trim().startsWith("*") && !it.trim().startsWith("/*") }.joinToString("\n")
    private fun String.squash() = replace(Regex("""\s+"""), " ").trim()
    /** Whitespace-free, `;`-free, and a braced single-statement `if (c) { x }` read as `if (c) x`. */
    private fun String.canon(): String = replace(Regex("""\s+"""), "").replace(";", "")
        .replace(Regex("""(if\((?:[^(){}]|\([^()]*\))*\))\{([^{}]*)\}"""), "$1$2")

    private val main: String get() = MainSource.read("MainActivity.kt").lf().codeOnly()

    /** The body of a brace-opened block starting at [open] (the index of its `{`), braces balanced. */
    private fun blockBody(src: String, open: Int): String {
        var depth = 0
        for (i in open until src.length) {
            when (src[i]) {
                '{' -> depth++
                '}' -> { depth--; if (depth == 0) return src.substring(open + 1, i) }
            }
        }
        error("unbalanced block at $open")
    }

    private fun linesMatching(src: String, re: Regex) = src.lines().filter { re.containsMatchIn(it) }.map { it.trim() }

    /**
     * TA1 (what tested): (structural, §1d) in `MainActivity.kt` code (comments excluded): `playerOverDsp` is declared
     *   once, as `var playerOverDsp by rememberSaveable { mutableStateOf(false) }` (the `androidx.compose.runtime.`
     *   qualifier tolerated), and occurs exactly three times in code (the declaration, one write, one read: no disarm);
     *   `fun onShellTap(overlay: ShellOverlay)` is declared once and its whole body is, in order, the record
     *   `if (overlay == ShellOverlay.NowPlaying && shellOverlay != ShellOverlay.NowPlaying) playerOverDsp = shellOverlay
     *   == ShellOverlay.Dsp` (braces around the statement tolerated) and then `shellOverlay = overlay`, nothing else.
     * TA2 (user-observable): opening the player from DSP and pressing Back returns to DSP; opening it from a tab returns
     *   to that tab; tapping Player again (or a widget open) while the player shows does not forget that it came from
     *   DSP; (witnessed on the G8, not tested here) the record survives a dark-mode recreation, as the open player does.
     * TA3 (semantics): the campaign document `memory/proposed/campaign_rite_of_the_kept_immersion.md` §1d (Antecessor
     *   ADAPTABLE, the `dspReturn` armed-return shape, not its variable) and the Regent's ruling "Player→DSP only".
     *   Order matters: assigning first would make the guard always false. NOT proven: saveable restoration at runtime.
     */
    @Test
    fun record_isDeclaredSaveableOnce_andWrittenOnlyInTheOneDoor_withTheGuard() {
        val m = main
        val decl = Regex("""var playerOverDsp by rememberSaveable \{ (androidx\.compose\.runtime\.)?mutableStateOf\(false\) \}""")
        assertEquals("playerOverDsp declared once via rememberSaveable { mutableStateOf(false) }", 1, decl.findAll(m.squash()).count())
        val uses = Regex("""\bplayerOverDsp\b""").findAll(m).count()
        assertEquals("playerOverDsp occurs three times in code (declare, record, close read): ${linesMatching(m, Regex("""\bplayerOverDsp\b"""))}", 3, uses)

        val sig = "fun onShellTap(overlay: ShellOverlay) {"
        val at = m.indexOf(sig)
        assertTrue("onShellTap is declared once", at > 0 && m.indexOf(sig, at + 1) < 0)
        val body = blockBody(m, at + sig.length - 1).canon()
        val expected = (
            "if (overlay == ShellOverlay.NowPlaying && shellOverlay != ShellOverlay.NowPlaying) " +
                "playerOverDsp = shellOverlay == ShellOverlay.Dsp " +
                "shellOverlay = overlay"
            ).canon()
        assertEquals("onShellTap body: the guarded record, then the assignment, nothing else", expected, body)
    }

    /**
     * TA1 (what tested): (structural, §1d) in code, no line assigns `shellOverlay = ShellOverlay.NowPlaying` (regex,
     *   `==` / `!=` excluded); `onShellTap(ShellOverlay.NowPlaying)` occurs exactly 7 times: the widget `"now_playing"`
     *   arm (its first statement), five `onShowNowPlaying = { onShellTap(ShellOverlay.NowPlaying) }` lambdas, and the
     *   bottom bar's `Screen.NowPlaying -> onShellTap(ShellOverlay.NowPlaying)` dispatch (pre-existing, inside
     *   `VoxBottomBar`, whose `onShellTap` is the host's function handed down); every other `onShowNowPlaying = { ... }`
     *   lambda in the file is empty (`{}`, one today, in the Library two-pane left pane, `MainActivity.kt` ~:6278).
     * TA2 (user-observable): however the player is opened (its tab, a song tap, the home-screen widget), Back returns to
     *   DSP if DSP was showing at that moment, and to the tab otherwise; no entry bypasses the record.
     * TA3 (semantics): campaign document §1d, "onShellTap becomes the ONE door into the player" and "Every NowPlaying
     *   entry routes through it", and "Literal to the ruling ... the widget's player zone opened while DSP shows also
     *   returns to DSP". The count 7 is the document's six named sites plus the bar's pre-existing dispatch.
     */
    @Test
    fun everyPlayerOpen_goesThroughTheOneDoor() {
        val m = main
        val bannedRe = Regex("""\bshellOverlay\s*=(?!=)\s*ShellOverlay\.NowPlaying\b""")
        assertEquals("no direct `shellOverlay = ShellOverlay.NowPlaying`: ${linesMatching(m, bannedRe)}", 0, bannedRe.findAll(m).count())

        val door = "onShellTap(ShellOverlay.NowPlaying)"
        assertEquals("door call sites: ${linesMatching(m, Regex(Regex.escape(door)))}", 7, Regex(Regex.escape(door)).findAll(m).count())

        val s = m.squash()
        assertEquals("the widget arm opens through the door", 1, Regex(Regex.escape("\"now_playing\" -> { $door widgetDestSignal.value = null }")).findAll(s).count())
        assertEquals("five song-tap opens through the door", 5, Regex(Regex.escape("onShowNowPlaying = { $door }")).findAll(s).count())
        assertEquals("the bar's Player tab through the door", 1, Regex(Regex.escape("Screen.NowPlaying -> $door")).findAll(s).count())

        val lambdas = Regex("""onShowNowPlaying = \{([^{}]*)\}""").findAll(s).map { it.groupValues[1].trim() }.toList()
        val others = lambdas.filter { it != door && it.isNotEmpty() }
        assertTrue("every onShowNowPlaying lambda is the door or empty (others: $others)", others.isEmpty())
    }

    /**
     * TA1 (what tested): (structural, §1d) the shell's close handler, located by its unchanged signature
     *   `BackHandler(enabled = shellOverlay != ShellOverlay.None && shellTransition.currentState ==
     *   shellTransition.targetState) {`, declared once, has as its whole body
     *   `shellOverlay = if (shellOverlay == ShellOverlay.NowPlaying && playerOverDsp) ShellOverlay.Dsp else
     *   ShellOverlay.None`; the shell's outer Box (between `{ innerPadding ->` and `shellTransition.AnimatedContent(`)
     *   still holds exactly two `BackHandler(`; the file holds four `BackHandler(` in code; `goToTabRoute` and
     *   `onTabTap` still set `shellOverlay = ShellOverlay.None` and do not touch the record.
     * TA2 (user-observable): Back from a player opened over DSP lands on DSP; Back from DSP itself, or from a player
     *   opened from a tab, lands on the tab; a tab tap or a cross-tab link still closes the player to the tab.
     * TA3 (semantics): campaign document §1d, "The shell close body, amended in place, never a new handler" and "Tab
     *   taps, DSP taps, the widget "library" and goToTabRoute are untouched". The file total of four is a code baseline
     *   (counted 2026-11-21), not a figure from the document.
     */
    @Test
    fun closeBody_returnsToDspOnlyFromAPlayerOpenedOverDsp_andNoHandlerIsAdded() {
        val m = main
        val sig = "BackHandler(enabled = shellOverlay != ShellOverlay.None && shellTransition.currentState == shellTransition.targetState) {"
        val at = m.indexOf(sig)
        assertTrue("the shell close handler is declared once, its enabled clause unchanged", at > 0 && m.indexOf(sig, at + 1) < 0)
        assertEquals(
            "close body",
            "shellOverlay = if (shellOverlay == ShellOverlay.NowPlaying && playerOverDsp) ShellOverlay.Dsp else ShellOverlay.None".canon(),
            blockBody(m, at + sig.length - 1).canon(),
        )

        val outer = m.substringAfter("{ innerPadding ->").substringBefore("shellTransition.AnimatedContent(")
        assertEquals("two BackHandlers in the shell's outer Box", 2, Regex("""\bBackHandler\(""").findAll(outer).count())
        assertEquals("no new BackHandler in MainActivity (baseline 4)", 4, Regex("""\bBackHandler\(""").findAll(m).count())

        for (sigFn in listOf("fun goToTabRoute(tab: NavTab, route: String) {", "fun onTabTap(tab: NavTab) {")) {
            val f = m.indexOf(sigFn)
            assertTrue("$sigFn declared", f > 0)
            val fnBody = blockBody(m, f + sigFn.length - 1)
            assertTrue("$sigFn still closes to None", fnBody.contains("shellOverlay = ShellOverlay.None"))
            assertFalse("$sigFn does not touch the record", fnBody.contains("playerOverDsp"))
        }
    }

    // ── What the shell hands down ────────────────────────────────────────────────────────────────────────────────────

    private val shellFunctionDeclarations = mapOf(
        "onShellTap" to "fun onShellTap(overlay: ShellOverlay) {",
        "onTabTap" to "fun onTabTap(tab: NavTab) {",
        "goToTabRoute" to "fun goToTabRoute(tab: NavTab, route: String) {",
    )

    /** The index just past the `)` closing the parenthesis at [open], parentheses balanced. */
    private fun parenEnd(src: String, open: Int): Int {
        var depth = 0
        for (i in open until src.length) {
            when (src[i]) {
                '(' -> depth++
                ')' -> { depth--; if (depth == 0) return i + 1 }
            }
        }
        error("unbalanced parenthesis at $open")
    }

    /**
     * Every named argument for a parameter called `onShellTap`, `onTabTap` or `goToTabRoute` in [src], as (index,
     * `name = value`): the value runs to the `,` or closing bracket that ends the argument (brackets balanced) and is
     * whitespace-squashed. A parameter declaration (`name: Type = default`) is not a named argument and is not matched.
     */
    private fun handOvers(src: String): List<Pair<Int, String>> =
        Regex("""\b(onShellTap|onTabTap|goToTabRoute)\s*=(?!=)""").findAll(src).map { m ->
            var depth = 0
            var i = m.range.last + 1
            while (i < src.length) {
                val c = src[i]
                if (depth == 0 && (c == ',' || c == ')' || c == '}' || c == ']')) break
                if (c == '(' || c == '{' || c == '[') depth++ else if (c == ')' || c == '}' || c == ']') depth--
                i++
            }
            m.range.first to "${m.groupValues[1]} = ${src.substring(m.range.last + 1, i).squash()}"
        }.toList()

    /** The one call of [name] in [src] (its `fun` declaration excluded), as the index range of `name(...)`. */
    private fun theOneCall(src: String, name: String): IntRange {
        val calls = Regex("""(?<!fun )\b${Regex.escape(name)}\(""").findAll(src).toList()
        assertEquals("$name is called once in MainActivity.kt", 1, calls.size)
        return calls[0].range.first until parenEnd(src, calls[0].range.last)
    }

    /** What each call in the shell is handed for the three parameters, in argument order. */
    private val shellHandOvers = listOf(
        "VoxBottomBar" to listOf("onTabTap = { tab -> onTabTap(tab) }", "onShellTap = { overlay -> onShellTap(overlay) }"),
        "LibraryTabContent" to listOf("onShellTap = ::onShellTap", "goToTabRoute = ::goToTabRoute"),
        "PlaylistsTabContent" to listOf("onTabTap = ::onTabTap", "onShellTap = ::onShellTap"),
        "NowPlayingOverlay" to listOf("goToTabRoute = ::goToTabRoute"),
    )

    /**
     * TA1 (what tested): (structural) in `MainActivity.kt` code (comments excluded): `fun onShellTap(`, `fun onTabTap(`
     *   and `fun goToTabRoute(` are each declared exactly once, with the signatures the pins above read; each of
     *   `LibraryTabContent(`, `PlaylistsTabContent(`, `NowPlayingOverlay(` and `VoxBottomBar(` is called exactly once,
     *   after those three declarations; and the named arguments of that call for `onShellTap` / `onTabTap` /
     *   `goToTabRoute` are, in order and with nothing missing, doubled or added: `LibraryTabContent` gets
     *   `onShellTap = ::onShellTap`, `goToTabRoute = ::goToTabRoute`; `PlaylistsTabContent` gets `onTabTap = ::onTabTap`,
     *   `onShellTap = ::onShellTap`; `NowPlayingOverlay` gets `goToTabRoute = ::goToTabRoute`; `VoxBottomBar` gets the
     *   wrappers `onTabTap = { tab -> onTabTap(tab) }`, `onShellTap = { overlay -> onShellTap(overlay) }` (its two
     *   parameters default to `{}`, so a dropped argument would still compile; presence is part of the pin).
     * TA2 (user-observable): a song tap in the Library or Playlists tab, the bar's Player and DSP slots, a tab tap and a
     *   cross-tab link from the player all reach the shell's own three functions, so the record of "opened over DSP"
     *   is written and the overlay is closed exactly as the pins above describe.
     * TA3 (semantics): `everyPlayerOpen_goesThroughTheOneDoor` counts `onShellTap(ShellOverlay.NowPlaying)` literals,
     *   and six of its seven sit in functions where `onShellTap` is a parameter; this test fixes what the shell passes
     *   for that parameter (and for the other two). With one declaration of each name, `::name` can only denote the
     *   shell's function. Without this pin, `onShellTap = { shellOverlay = it }` at a call site would bypass the door
     *   and leave every other count in this class unchanged. NOT proven: the calls at runtime.
     */
    @Test
    fun shellCalls_areHandedTheShellsOwnFunctions() {
        val m = main
        val declaredAt = shellFunctionDeclarations.map { (name, sig) ->
            assertEquals("$name is declared once, as `$sig`", 1, Regex("""\bfun ${Regex.escape(name)}\(""").findAll(m).count())
            val at = m.indexOf(sig)
            assertTrue("$name is declared as `$sig`", at > 0)
            at
        }
        val all = handOvers(m)
        for ((callee, expected) in shellHandOvers) {
            val call = theOneCall(m, callee)
            assertTrue("$callee is called where the shell's three functions are in scope", declaredAt.all { it < call.first })
            assertEquals("what the shell hands $callee", expected, all.filter { it.first in call }.map { it.second })
        }
    }

    /**
     * TA1 (what tested): (structural) in `MainActivity.kt` code, the named arguments for a parameter called
     *   `onShellTap`, `onTabTap` or `goToTabRoute` are, over the whole file, exactly these forms and counts:
     *   `onShellTap = ::onShellTap` 2, `goToTabRoute = ::goToTabRoute` 2, `onTabTap = ::onTabTap` 1 (the shell's
     *   function references), `onShellTap = { overlay -> onShellTap(overlay) }` 1 and `onTabTap = { tab -> onTabTap(tab) }`
     *   4 (one-statement wrappers that call the same name with their own argument: the shell's bar call, plus three in
     *   `PlaylistsTabContent`), and `onTabTap = onTabTap` 3 (the parameter passed on unchanged); the references
     *   `::onShellTap`, `::onTabTap`, `::goToTabRoute` occur nowhere else in the file; and every such argument outside
     *   the four shell calls sits in a top-level function that itself declares a parameter of that name.
     * TA2 (user-observable): as `shellCalls_areHandedTheShellsOwnFunctions`: no screen below the shell is handed a
     *   substitute for the shell's player-open, tab-tap or cross-tab functions, at any depth of the call chain.
     * TA3 (semantics): the forms are the ones in the code today, not a rule that only references are allowed; a new
     *   hand-over, or a changed one, is a deliberate edit to this table. Calls of the three names inside lambdas for
     *   other parameters (`onShowNowPlaying = { onShellTap(...) }`, `onNavigateToAlbum = { ... goToTabRoute(...) }`)
     *   are not hand-overs and are not counted here. NOT proven: arguments passed by position.
     */
    @Test
    fun noCall_isHandedAnythingButTheShellsFunctionOrTheSameParameter() {
        val m = main
        val all = handOvers(m)
        val expected = mapOf(
            "onShellTap = ::onShellTap" to 2,
            "goToTabRoute = ::goToTabRoute" to 2,
            "onTabTap = ::onTabTap" to 1,
            "onShellTap = { overlay -> onShellTap(overlay) }" to 1,
            "onTabTap = { tab -> onTabTap(tab) }" to 4,
            "onTabTap = onTabTap" to 3,
        )
        assertEquals("every hand-over of the three names, by form", expected.toSortedMap(), all.groupingBy { it.second }.eachCount().toSortedMap())

        for ((name, count) in listOf("onShellTap" to 2, "onTabTap" to 1, "goToTabRoute" to 2)) {
            val refRe = Regex("""::${Regex.escape(name)}\b""")
            assertEquals("::$name occurs only as those arguments: ${linesMatching(m, refRe)}", count, refRe.findAll(m).count())
        }

        val shellCalls = shellHandOvers.map { theOneCall(m, it.first) }
        val topLevelFun = Regex("""(?m)^(?:\w+ )*fun \w+\(""")
        val below = all.filter { h -> shellCalls.none { h.first in it } }
        assertEquals("hand-overs outside the four shell calls", 6, below.size)
        for ((at, text) in below) {
            val name = text.substringBefore(" =")
            val owner = topLevelFun.findAll(m).lastOrNull { it.range.first < at }
            assertTrue("`$text` sits in a top-level function", owner != null)
            val params = m.substring(owner!!.range.last, parenEnd(m, owner.range.last))
            assertTrue(
                "`$text` forwards a parameter of ${owner.value}",
                Regex("""\b${Regex.escape(name)}\s*:""").containsMatchIn(params),
            )
        }
    }

    // ── The principle, modelled ──────────────────────────────────────────────────────────────────────────────────────

    private enum class Slot { None, NowPlaying, Dsp }

    /** A local copy of the document's rules (§1d), not the Activity: the one door, the tab tap, and the close. */
    private class Shell {
        var overlay = Slot.None
        var playerOverDsp = false
        fun shellTap(o: Slot) {
            if (o == Slot.NowPlaying && overlay != Slot.NowPlaying) playerOverDsp = overlay == Slot.Dsp
            overlay = o
        }
        fun tabTap() { overlay = Slot.None }
        fun back() {
            if (overlay != Slot.None) overlay = if (overlay == Slot.NowPlaying && playerOverDsp) Slot.Dsp else Slot.None
        }
    }

    /**
     * TA1 (what tested): a local model of the document's two rules (record on entry from a non-player slot, with the
     *   guard; close returns Dsp iff the player shows and the record is set) plus `onTabTap`'s close-to-None, driven
     *   through the ruled sequences: DSP→Player→Back = Dsp; Library→Player→Back = None; DSP→Player→Player→Back = Dsp;
     *   DSP→Player→Library tab→Player→Back = None; DSP→Player→Back→Back = None;
     *   Player(from Library)→DSP→Player→Back = Dsp; Player(from DSP)→DSP→Back = None.
     * TA2 (user-observable): the outcomes the Regent ruled, "Player→DSP only": Back from the player returns to DSP
     *   exactly when DSP was showing as the player opened; a second Back from DSP goes to the tab; Back from DSP never
     *   returns to the player (the mirror is not built).
     * TA3 (semantics): campaign document §1d and the G8 witness ruling. This MODELS the rules; it does not host
     *   `MainActivity` (the widget's routing through the one door is proven by `everyPlayerOpen_goesThroughTheOneDoor`,
     *   not by this model), the transition-idle gate on the close handler, the swallow handler, or saveable restoration.
     *   The structural pins above tie the Activity's text to these same rules.
     */
    @Test
    fun model_playerReturnsToDspOnlyWhenOpenedOverDsp_andTheMirrorIsNotBuilt() {
        fun run(vararg steps: Shell.() -> Unit) = Shell().apply { steps.forEach { it() } }.overlay
        val player: Shell.() -> Unit = { shellTap(Slot.NowPlaying) }
        val dsp: Shell.() -> Unit = { shellTap(Slot.Dsp) }
        val tab: Shell.() -> Unit = { tabTap() }
        val back: Shell.() -> Unit = { back() }

        assertEquals("DSP→Player→Back", Slot.Dsp, run(dsp, player, back))
        assertEquals("Library→Player→Back", Slot.None, run(player, back))
        assertEquals("DSP→Player→Player re-tap→Back (the guard keeps the record)", Slot.Dsp, run(dsp, player, player, back))
        assertEquals("DSP→Player→Library tab→Player→Back", Slot.None, run(dsp, player, tab, player, back))
        assertEquals("DSP→Player→Back→Back (mirror not built)", Slot.None, run(dsp, player, back, back))
        assertEquals("Library→Player→DSP→Player→Back", Slot.Dsp, run(player, dsp, player, back))
        assertEquals("DSP→Player→DSP→Back (DSP's close goes to the tab)", Slot.None, run(dsp, player, dsp, back))
    }
}
