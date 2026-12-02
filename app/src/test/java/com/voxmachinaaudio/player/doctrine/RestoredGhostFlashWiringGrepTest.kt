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

package com.voxmachinaaudio.player.doctrine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Source-level pin on D-RESTORED-GHOST-FLASH's wiring (Rite of the Borne Scroll, Regent 2026-10-28 "Cure here"):
 * the detail route hands the pure derivation BOTH read flags, the Playlists route hands the list screen both, the
 * list screen computes the card's ghost count through the gated function, and the library collector writes the
 * list BEFORE the flag. The pure derivation and the flag's contract are pinned by `PlaylistDetailDerivationTest`
 * and `PlaybackViewModelLibrarySongsLoadedTest`; no JVM test reaches a composable route, so this structural grep
 * (the house substitute, as [BorneScrollExportListingWiringGrepTest]) sees a route that passes `true` for a flag.
 * [stripComments] and [callBlock] mirror the string- and comment-aware scanners of
 * [BorneScrollExportListingWiringGrepTest] (private there, so copied here; each keeps its own self-test below).
 * Attestation charter: `Doctrine/test_attestation_charter.md`.
 */
class RestoredGhostFlashWiringGrepTest {

    private val projectRoot: File by lazy { File(System.getProperty("user.dir") ?: ".").parentFile ?: File(".") }
    private val pkg = "app/src/main/java/com/voxmachinaaudio/player"

    private fun source(relative: String): String =
        File(projectRoot, "$pkg/$relative").readText().replace("\r\n", "\n")

    private fun functionBody(source: String, signature: String): String {
        val start = source.indexOf(signature)
        assertTrue("$signature must exist", start >= 0)
        assertEquals("exactly one declaration of $signature", start, source.lastIndexOf(signature))
        val end = source.indexOf("\n}\n", start)
        assertTrue("$signature must end", end > start)
        return source.substring(start, end)
    }

    /**
     * [source] with every `//` and block comment removed (a line comment keeps its newline). Strings (including
     * `"""`) and char literals are copied through whole, so a `//` inside a string is not taken for a comment.
     * Mirrors [BorneScrollExportListingWiringGrepTest]'s `stripComments`, including its quote limitation.
     */
    private fun stripComments(source: String): String {
        val out = StringBuilder()
        var i = 0
        while (i < source.length) {
            val c = source[i]
            when {
                source.startsWith("//", i) -> i = source.indexOf('\n', i).let { if (it < 0) source.length else it }
                source.startsWith("/*", i) -> i = source.indexOf("*/", i).let { if (it < 0) source.length else it + 2 }
                source.startsWith("\"\"\"", i) -> {
                    val end = source.indexOf("\"\"\"", i + 3).let { if (it < 0) source.length else it + 3 }
                    out.append(source, i, end)
                    i = end
                }
                c == '"' || c == '\'' -> {
                    val begin = i
                    i++
                    while (i < source.length && source[i] != c) { if (source[i] == '\\') i++; i++ }
                    i = minOf(i + 1, source.length)
                    out.append(source, begin, i)
                }
                else -> { out.append(c); i++ }
            }
        }
        return out.toString()
    }

    /**
     * The text of the first CALL (not a `fun` declaration) of [needle], through its balanced closing parenthesis.
     * Parentheses inside string literals (including `"""`), char literals and comments are skipped. Mirrors
     * [BorneScrollExportListingWiringGrepTest]'s `callBlock`, including its quote limitation.
     */
    private fun callBlock(source: String, needle: String): String {
        var start = source.indexOf(needle)
        while (start >= 0 && source.substring(0, start).endsWith("fun ")) start = source.indexOf(needle, start + 1)
        assertTrue("$needle must be called", start >= 0)
        var i = source.indexOf('(', start)
        var depth = 0
        while (i < source.length) {
            val c = source[i]
            when {
                source.startsWith("//", i) -> i = source.indexOf('\n', i).let { if (it < 0) source.length else it }
                source.startsWith("/*", i) -> i = source.indexOf("*/", i).let { if (it < 0) source.length else it + 2 }
                source.startsWith("\"\"\"", i) -> i = source.indexOf("\"\"\"", i + 3).let { if (it < 0) source.length else it + 3 }
                c == '"' || c == '\'' -> {
                    i++
                    while (i < source.length && source[i] != c) { if (source[i] == '\\') i++; i++ }
                    i++
                }
                c == '(' -> { depth++; i++ }
                c == ')' -> { depth--; if (depth == 0) return source.substring(start, i + 1); i++ }
                else -> i++
            }
        }
        error("$needle has no closing parenthesis")
    }

    /**
     * The condition text of the first `<name> = if (<condition>)` in [source] (balanced parentheses, so a call such as
     * `ghostEntries.isNotEmpty()` inside the condition does not end it), or null when there is none.
     */
    private fun ifCondition(source: String, name: String): String? {
        val m = Regex("""\b${Regex.escape(name)}\s*=\s*if\s*\(""").find(source) ?: return null
        var i = m.range.last + 1
        val begin = i
        var depth = 1
        while (i < source.length && depth > 0) {
            if (source[i] == '(') depth++ else if (source[i] == ')') depth--
            i++
        }
        return source.substring(begin, i - 1)
    }

    private fun count(haystack: String, needle: String): Int = Regex(Regex.escape(needle)).findAll(haystack).count()

    /**
     * What is wrong with the detail route ([routeSource] is the text of `PlaylistDetailRoute`), one line per
     * violation. Comments are stripped first. Sound means: the two flags are collected from the ViewModel's own
     * `manualPlaylistsLoaded` and the composed `librarySongsReady` (never the raw, one-way `librarySongsLoaded`); `derivePlaylistDetail(` is called exactly once with
     * `manualLoaded = manualLoaded` and `songsLoaded = songsLoaded` (never a literal); the route builds no Ghost row
     * or deleted-id set of its own; and the screen is handed the derivation's pending state.
     */
    private fun detailRouteViolations(routeSource: String): List<String> {
        val stripped = stripComments(routeSource)
        val out = mutableListOf<String>()
        if (!Regex("""\bval\s+manualLoaded\s+by\s+viewModel\.manualPlaylistsLoaded\.collectAsStateWithLifecycle\(\)""").containsMatchIn(stripped)) {
            out += "manualLoaded must be collected from viewModel.manualPlaylistsLoaded"
        }
        if (!Regex("""\bval\s+songsLoaded\s+by\s+viewModel\.librarySongsReady\.collectAsStateWithLifecycle\(\)""").containsMatchIn(stripped)) {
            out += "songsLoaded must be collected from viewModel.librarySongsReady (the composed flag)"
        }
        if (Regex("""\blibrarySongsLoaded\b""").containsMatchIn(stripped)) {
            out += "the route must not read the raw librarySongsLoaded (one-way, true across a rescan)"
        }
        if (count(stripped, "derivePlaylistDetail(") != 1) out += "expected exactly one derivePlaylistDetail( call"
        else {
            val call = callBlock(stripped, "derivePlaylistDetail(")
            if (!Regex("""\bmanualLoaded\s*=\s*manualLoaded\b""").containsMatchIn(call)) out += "the derivation must be given `manualLoaded = manualLoaded`"
            if (!Regex("""\bsongsLoaded\s*=\s*songsLoaded\b""").containsMatchIn(call)) out += "the derivation must be given `songsLoaded = songsLoaded`"
        }
        if ("ghostDisplayInfos(" in stripped) out += "the route must not build Ghost rows itself"
        if (Regex("""songMap\[it\]\s*==\s*null""").containsMatchIn(stripped)) out += "the route must not compute deleted ids itself"
        if (!Regex("""\bval\s+pending\s*=\s*derived\.pending\b""").containsMatchIn(stripped)) out += "pending must be the derivation's own"
        // D-PENDING-CUE: the cue flag is the ViewModel's own derived flag, and the screen is handed it.
        if (!Regex("""\bval\s+rebuildPending\s+by\s+viewModel\.libraryRebuildPending\.collectAsStateWithLifecycle\(\)""").containsMatchIn(stripped)) {
            out += "rebuildPending must be collected from viewModel.libraryRebuildPending"
        }
        val screen = callBlock(stripped, "PlaylistDetailScreen(")
        if (!Regex("""\bpending\s*=\s*pending\b""").containsMatchIn(screen)) out += "the screen must be handed `pending = pending`"
        if (!Regex("""\brebuildPending\s*=\s*rebuildPending\b""").containsMatchIn(screen)) out += "the screen must be handed `rebuildPending = rebuildPending`"
        // Veritas F-1 (cleanup preview on the seed): every path that reads or writes from the seed is closed while pending.
        if (!Regex("""\bval\s+songMap\s*=\s*if\s*\(\s*pending\s*\)\s*emptyMap\(\)\s*else\s+rawSongMap\b""").containsMatchIn(stripped)) {
            out += "songMap must be `if (pending) emptyMap() else rawSongMap`"
        }
        for (name in listOf("onRemoveGhost", "onRemoveAllGhosts", "onShowCleanupPreview")) {
            val condition = ifCondition(screen, name)
            if (condition == null) out += "$name must be a conditional callback"
            else if (!Regex("""!\s*pending\b""").containsMatchIn(condition)) out += "$name must be gated on `!pending`, found `${condition.trim()}`"
        }
        if (!Regex("""if\s*\(\s*showCleanupPreview\s*&&\s*playlist\s*!=\s*null\s*&&\s*!pending\s*\)""").containsMatchIn(stripped)) {
            out += "the cleanup dialog must be composed only when `showCleanupPreview && playlist != null && !pending`"
        }
        if (!Regex("""LaunchedEffect\(\s*playlist\.id\s*,\s*pending\s*\)\s*\{\s*if\s*\(\s*!pending\s*\)\s*preview\s*=\s*viewModel\.computeCleanupPreview""").containsMatchIn(stripped)) {
            out += "the cleanup preview must be computed in an effect keyed on `pending` that runs only when `!pending`"
        }
        return out
    }

    /** As [detailRouteViolations], for `PlaylistsRoute` ([routeSource]): both flags reach the list screen from the ViewModel. */
    private fun listRouteViolations(routeSource: String): List<String> {
        val stripped = stripComments(routeSource)
        val out = mutableListOf<String>()
        if (!Regex("""\bval\s+manualLoaded\s+by\s+viewModel\.manualPlaylistsLoaded\.collectAsStateWithLifecycle\(\)""").containsMatchIn(stripped)) {
            out += "manualLoaded must be collected from viewModel.manualPlaylistsLoaded"
        }
        if (!Regex("""\bval\s+songsLoaded\s+by\s+viewModel\.librarySongsReady\.collectAsStateWithLifecycle\(\)""").containsMatchIn(stripped)) {
            out += "songsLoaded must be collected from viewModel.librarySongsReady (the composed flag)"
        }
        if (Regex("""\blibrarySongsLoaded\b""").containsMatchIn(stripped)) {
            out += "the route must not read the raw librarySongsLoaded (one-way, true across a rescan)"
        }
        val call = callBlock(stripped, "PlaylistListScreen(")
        if (!Regex("""\bsongsLoaded\s*=\s*songsLoaded\b""").containsMatchIn(call)) out += "the list screen must be given `songsLoaded = songsLoaded` (the gated ghost count)"
        if (!Regex("""\bplaylistsLoaded\s*=\s*manualLoaded\b""").containsMatchIn(call)) out += "the list screen must be given `playlistsLoaded = manualLoaded`"
        return out
    }

    /**
     * TA1: Runs [stripComments] over a synthetic snippet whose string literal holds `//` and whose line then carries
     *   a real call, plus a block comment and a trailing line comment, and compares the result.
     * TA2: A pin that strips from the first `//` it meets hides whatever follows on that line, so a route passing the
     *   wrong flag beside a string would pass unseen, and the listener meets the false "unavailable" flash this pin
     *   exists to prevent.
     * TA3: Preserves `attestation.TA1` for the wiring pins below: their TA1 says they read the code, which holds only
     *   if comments, and only comments, are removed.
     */
    @Test
    fun `stripComments removes comments but keeps a slash pair inside a string`() {
        val src = "a = \"//\".f() /* gone */ b // tail\nc"
        assertEquals("a = \"//\".f()  b \nc", stripComments(src))
    }

    /**
     * TA1: Runs [callBlock] over a synthetic call whose body hides parentheses in a string, a `//` comment, a block
     *   comment, a `"""` string, a char literal and an escaped quote, and compares the extracted text.
     * TA2: A pin that miscounts parentheses reads the wrong stretch of the route's call and passes on a broken wiring
     *   (or fails on a sound one), so the listener meets the defect the pin exists to prevent.
     * TA3: Preserves `attestation.TA1` for the wiring pins below: their TA1 describes an assertion over the real call,
     *   which holds only if this scanner extracts that call correctly.
     */
    @Test
    fun `callBlock ignores parentheses in strings, comments and char literals`() {
        val call = listOf(
            "Target(",
            " a = \"(!)\", // (",
            " /* ) */ b = \"\"\"( \"\"\", c = '(', d = f(1)",
            " e = \"a\\\"(b\", f = '\\''",
            ")",
        ).joinToString("\n")
        assertEquals(call, callBlock("fun x() { $call ; other() }", "Target("))
    }

    private fun detailRoute(
        derive: String = "manualLoaded = manualLoaded, songsLoaded = songsLoaded",
        extra: String = "",
        songMap: String = "if (pending) emptyMap() else rawSongMap",
        ghostGate: String = "!isBitPerfect && playlist != null && !pending",
        allGate: String = "!isBitPerfect && playlist != null && !pending && ghostEntries.isNotEmpty()",
        cleanupGate: String = "!isBitPerfect && playlist != null && !pending",
        dialog: String = "showCleanupPreview && playlist != null && !pending",
        effectKey: String = "playlist.id, pending",
        effectBody: String = "if (!pending)",
    ) = """
        private fun PlaylistDetailRoute() {
            val manualLoaded by viewModel.manualPlaylistsLoaded.collectAsStateWithLifecycle()
            val songsLoaded by viewModel.librarySongsReady.collectAsStateWithLifecycle()
            val derived = remember(a) { derivePlaylistDetail(isBitPerfect = b, $derive) }
            val pending = derived.pending
            val rebuildPending by viewModel.libraryRebuildPending.collectAsStateWithLifecycle()
            val songMap = $songMap
            $extra
            PlaylistDetailScreen(
                name = n,
                onRemoveGhost = if ($ghostGate) { g, r -> x() } else null,
                onRemoveAllGhosts = if ($allGate) { { y() } } else null,
                onShowCleanupPreview = if ($cleanupGate) { { z() } } else null,
                pending = pending,
                rebuildPending = rebuildPending,
            )
            if ($dialog) {
                LaunchedEffect($effectKey) {
                    $effectBody preview = viewModel.computeCleanupPreview(playlist.id)
                }
            }
        }
    """.trimIndent()

    private fun listRoute(songs: String = "songsLoaded = songsLoaded", playlists: String = "playlistsLoaded = manualLoaded") = """
        private fun PlaylistsRoute() {
            val manualLoaded by viewModel.manualPlaylistsLoaded.collectAsStateWithLifecycle()
            val songsLoaded by viewModel.librarySongsReady.collectAsStateWithLifecycle()
            PlaylistListScreen(hasDac = h, $songs, $playlists)
        }
    """.trimIndent()

    /**
     * TA1: Feeds the two route checkers synthetic routes: the sound ones (no violation), and the mutants - the detail
     *   route given `songsLoaded = true`, given `manualLoaded = true`, a literal in a comment beside the real one, a
     *   route that builds Ghost rows itself, one that drops `pending = pending`; the Veritas F-1 mutants
     *   (the `songMap` guard dropped or inverted, `!pending` dropped from `onRemoveGhost`, `onRemoveAllGhosts` (also when
     *   it survives only in a comment) or `onShowCleanupPreview`, the cleanup dialog's gate dropped, the preview effect
     *   unkeyed or computing while pending); the D-PENDING-CUE mutants (the cue flag not handed to the screen, or taken from the
     *   wrong flow); the list route given
     *   `songsLoaded = true` or `playlistsLoaded = true`; and a sound call hidden only in a comment.
     * TA2: The checkers turn red on every way a future edit could quietly hand the restored page or the Playlists tab
     *   a "library is read" it does not have, so the listener never meets "0 tracks, N unavailable" beside "Remove
     *   all unavailable" after reopening the app; and stay quiet on the sound wiring.
     * TA3: Preserves D-RESTORED-GHOST-FLASH and `attestation.TA1` (the pins below are only as good as these checkers).
     */
    @Test
    fun `the checkers pass the sound routes and fail every miswiring including one hidden in a comment`() {
        assertEquals(emptyList<String>(), detailRouteViolations(detailRoute()))
        assertEquals(emptyList<String>(), listRouteViolations(listRoute()))
        val detailMutants = mapOf(
            "songs true" to detailRoute(derive = "manualLoaded = manualLoaded, songsLoaded = true"),
            "manual true" to detailRoute(derive = "manualLoaded = true, songsLoaded = songsLoaded"),
            "comment only" to detailRoute(derive = "manualLoaded = true, songsLoaded = true /* manualLoaded = manualLoaded, songsLoaded = songsLoaded */"),
            "own ghosts" to detailRoute(extra = "val g = ghostDisplayInfos(p.entries) { true }"),
            "own deleted ids" to detailRoute(extra = "val d = ids.filter { songMap[it] == null }"),
            "no pending" to detailRoute().replace("pending = pending", "pending = false"),
            "cue not handed" to detailRoute().replace("rebuildPending = rebuildPending", "rebuildPending = false"),
            "cue from the wrong flag" to detailRoute().replace("viewModel.libraryRebuildPending", "viewModel.libraryScanCompleted"),
            "no collector" to detailRoute().replace("viewModel.librarySongsReady", "viewModel.libraryScanCompleted"),
            "raw flag (one-way, true across a rescan)" to detailRoute().replace("viewModel.librarySongsReady", "viewModel.librarySongsLoaded"),
            "raw flag read beside the composed one" to detailRoute(extra = "val raw by viewModel.librarySongsLoaded.collectAsStateWithLifecycle()"),
            "songMap unguarded" to detailRoute(songMap = "rawSongMap"),
            "songMap guard inverted" to detailRoute(songMap = "if (pending) rawSongMap else emptyMap()"),
            "remove ghost ungated" to detailRoute(ghostGate = "!isBitPerfect && playlist != null"),
            "remove all ungated" to detailRoute(allGate = "!isBitPerfect && playlist != null && ghostEntries.isNotEmpty()"),
            "remove all gated only in a comment" to detailRoute(allGate = "!isBitPerfect && playlist != null /* && !pending */ && ghostEntries.isNotEmpty()"),
            "cleanup ungated" to detailRoute(cleanupGate = "!isBitPerfect && playlist != null"),
            "cleanup dialog ungated" to detailRoute(dialog = "showCleanupPreview && playlist != null"),
            "cleanup effect unkeyed" to detailRoute(effectKey = "playlist.id"),
            "cleanup effect computes while pending" to detailRoute(effectBody = ""),
        )
        detailMutants.forEach { (name, src) ->
            assertTrue("detail mutant `$name` must be caught", detailRouteViolations(src).isNotEmpty())
        }
        val listMutants = mapOf(
            "songs true" to listRoute(songs = "songsLoaded = true"),
            "playlists true" to listRoute(playlists = "playlistsLoaded = true"),
            "comment only" to listRoute(songs = "songsLoaded = true /* songsLoaded = songsLoaded */"),
            "omitted" to listRoute(songs = ""),
            "raw flag (one-way, true across a rescan)" to listRoute().replace("viewModel.librarySongsReady", "viewModel.librarySongsLoaded"),
        )
        listMutants.forEach { (name, src) ->
            assertTrue("list mutant `$name` must be caught", listRouteViolations(src).isNotEmpty())
        }
    }

    /**
     * TA1: Reads `MainActivity.kt`, takes the text of `PlaylistDetailRoute` and of `PlaylistsRoute`, and runs the
     *   checkers over them: the detail route calls `derivePlaylistDetail(` with `manualLoaded = manualLoaded` and
     *   `songsLoaded = songsLoaded` collected from the ViewModel's flags and hands the screen `pending = pending`; the
     *   Playlists route hands `PlaylistListScreen(` `songsLoaded = songsLoaded` and `playlistsLoaded = manualLoaded`.
     * TA2: Reopening the app after the system killed it, straight onto a playlist or onto the Playlists tab, shows no
     *   false "0 tracks", no warning triangle and no "Remove all unavailable" until the library and the playlists have
     *   been read; a route given `true` for either flag would bring the flash, and the destructive offer, back.
     * TA3: Preserves D-RESTORED-GHOST-FLASH (Regent 2026-10-28, Antecessor ADAPTABLE: the twin of the
     *   `ExportSelection.prune(..., manualLoaded, ...)` precedent) and the Regent's never-hide-the-truth axiom (project memory `feedback_never_hide_the_truth.md`; Borne Scroll rite doc section 10.11)
     *   in its true sense (withheld only while unknowable).
     */
    @Test
    fun `both routes hand the real read flags to the derivation and the list screen`() {
        val main = source("MainActivity.kt")
        val detail = detailRouteViolations(functionBody(main, "private fun PlaylistDetailRoute("))
        assertEquals("the detail route is miswired:\n" + detail.joinToString("\n"), emptyList<String>(), detail)
        val list = listRouteViolations(functionBody(main, "private fun PlaylistsRoute("))
        assertEquals("the Playlists route is miswired:\n" + list.joinToString("\n"), emptyList<String>(), list)
    }

    /**
     * TA1: Reads `PlaylistListScreen.kt` (comments stripped) and asserts the card's WHOLE ghost count (stored plus
     *   auto-detected) is computed by `cardGhostCountOf(` given `songsLoaded`, that no raw `songMap[it] == null` count and
     *   no ungated `playlist.ghostCount +` sum remains, that the
     *   empty-playlists line and the empty-library line are each behind their loaded flag (`playlistsLoaded`,
     *   `libraryPending`), and that the card's count line is suppressed behind `countPending`. Rooted Scroll G2
     *   amendment: the playlists region also waits for `rootedSettled` (the folder rules read or declared unreadable),
     *   and the empty line is said only when there is no folder rule either and the rule store is readable.
     * TA2: Until the library is read the Playlists tab shows no warning triangle, no "The archives are empty" and no
     *   "0 tracks"; until the playlists are read it does not say "No rites have been inscribed."
     * TA3: Preserves D-RESTORED-GHOST-FLASH for the list surface and `Doctrine/charter.md` section I.1 ("No layer may
     *   pretend to know more than it knows.").
     */
    @Test
    fun `the list screen gates the ghost count, the empty lines and the card count behind the read flags`() {
        val screen = stripComments(source("ui/screens/PlaylistListScreen.kt"))
        val call = callBlock(screen, "cardGhostCountOf(")
        assertTrue("the ghost count is given the library flag: $call", Regex("""\bsongsLoaded\b""").containsMatchIn(call))
        assertTrue("no raw ghost count remains", !Regex("""songMap\[it\]\s*==\s*null""").containsMatchIn(screen))
        assertTrue("no ungated stored-ghost sum remains", !Regex("""playlist\.ghostCount\s*\+""").containsMatchIn(screen))
        assertTrue(
            "the playlists, the folder playlists and the empty line wait for playlistsLoaded (and for the folder rules to be settled)",
            Regex("""if\s*\(\s*!playlistsLoaded\s*\|\|\s*!rootedSettled\s*\)\s*\{[^{}]*\}\s*else\s*\{""").containsMatchIn(screen),
        )
        assertTrue(
            "the empty line is said only for an empty manual list AND no folder rule AND a readable rule store",
            Regex("""if\s*\(\s*manualPlaylists\.isEmpty\(\)\s*\)\s*\{\s*if\s*\(\s*rootedRules\.isEmpty\(\)\s*&&\s*!rootedUnreadable\s*\)""").containsMatchIn(screen),
        )
        assertTrue("the library line waits for the library", Regex("""libraryPending\s*=\s*!songsLoaded""").containsMatchIn(screen))
        assertTrue("the card's count is suppressed while pending", Regex("""countPending\s*=\s*!songsLoaded""").containsMatchIn(screen))
        assertTrue("the card renders no count while pending", Regex("""if\s*\(\s*countPending\s*\)""").containsMatchIn(screen))
    }

    /**
     * TA1: Reads `PlaylistDetailScreen.kt` (comments stripped) and asserts the screen's pending branches: the selection
     *   predicate is `selectedIds.isNotEmpty() && !pending` (so no selection header, Back handler, bulk-remove dialog or
     *   row taps while pending), the count line is handed `pending = pending`, and the body is `if (pending) { cue } else if
     *   (isEmpty)` where the cue is only the Library's `CogitatingSigil` inside a Crossfade keyed on `rebuildPending`, composed
     *   nowhere else (D-PENDING-CUE): no empty-body text and no list while pending.
     * TA2: Reopening the app onto a playlist with a saved selection shows neither a selection header over a blank body
     *   nor Play / Play next / Append buttons that clear the selection and then do nothing; the selection returns at the
     *   first truth.
     * TA3: Preserves D-RESTORED-GHOST-FLASH (Veritas restored-selection P2: hold a restored selection while pending, as
     *   `ExportSelection.prune` holds an export selection while the playlists are not loaded).
     */
    @Test
    fun `the detail screen shows no selection chrome, count or body while pending`() {
        val screen = stripComments(source("ui/screens/PlaylistDetailScreen.kt"))
        assertTrue(
            "selection waits for the first truth",
            Regex("""val\s+inSelectionMode\s*=\s*selectedIds\.isNotEmpty\(\)\s*&&\s*!pending\b""").containsMatchIn(screen),
        )
        assertTrue("the count line is handed pending", Regex("""PlaylistDetailCountLine\([^{}]*\bpending\s*=\s*pending\b""").containsMatchIn(screen))
        // D-PENDING-CUE: the pending branch holds only the cue, a Crossfade keyed on rebuildPending around the Library's
        // own CogitatingSigil (and nowhere else is the sigil composed); no list and no empty-body text beside it.
        val pendingBranch = Regex("""if\s*\(\s*pending\s*\)\s*\{""").find(screen)
        assertTrue("the body has a pending branch", pendingBranch != null)
        val branchText = braceBlock(screen, pendingBranch!!.range.last)
        assertTrue(
            "the pending branch is the cue and nothing else: $branchText",
            Regex("""^\{\s*Crossfade\(\s*targetState\s*=\s*rebuildPending\b[^{}]*\)\s*\{[^{}]*\{[^{}]*CogitatingSigil\([^{}]*\)[^{}]*\}\s*\}\s*\}$""").matches(branchText.trim()),
        )
        assertEquals("the sigil is composed once, inside the cue", 1, count(screen, "CogitatingSigil("))
        assertTrue(
            "the pending branch is followed by the empty-body branch",
            Regex("""^\s*else\s+if\s*\(\s*isEmpty\s*\)""").containsMatchIn(screen.substring(pendingBranch.range.last + branchText.length)),
        )
    }

    /**
     * TA1: Reads `PlaybackViewModel.kt` (comments stripped) and asserts `_librarySongsLoaded.value = true` is written
     *   exactly twice - once in the library collector, directly AFTER `_allSongs.value = allMapped`, and once in
     *   `seedSongsForTest`, directly after `_allSongs.value = songs` - and is never written false.
     * TA2: The library list is in place before the flag says it has been read, so the moment the restored page decides
     *   which songs are unavailable it compares against the real library, never the empty seed.
     * TA3: Preserves D-RESTORED-GHOST-FLASH (the flag is the twin of `manualPlaylistsLoaded`: list first, flag second,
     *   in one collector step, one-way) and the KDoc'd distinction from `libraryScanCompleted`.
     */
    @Test
    fun `the flag is written after the list in the collector and the seed, and never reset`() {
        val vm = stripComments(source("ui/viewmodel/PlaybackViewModel.kt"))
        assertEquals("two writes of the flag", 2, count(vm, "_librarySongsLoaded.value = true"))
        assertEquals("the flag is never reset", 0, count(vm, "_librarySongsLoaded.value = false"))
        assertTrue(
            "the collector writes the list, then the flag",
            Regex("""_allSongs\.value\s*=\s*allMapped\s*\n\s*_librarySongsLoaded\.value\s*=\s*true""").containsMatchIn(vm),
        )
        assertTrue(
            "the seed writes the list, then the flag",
            Regex("""_allSongs\.value\s*=\s*songs\s*\n\s*_librarySongsLoaded\.value\s*=\s*true""").containsMatchIn(vm),
        )
    }

    /** The text of the brace block opening at the first `{` at or after [from] in [text], braces included. */
    private fun braceBlock(text: String, from: Int): String {
        val open = text.indexOf('{', from)
        assertTrue("a block must open after index $from", open >= 0)
        var depth = 0
        var i = open
        while (i < text.length) {
            if (text[i] == '{') depth++ else if (text[i] == '}') { depth--; if (depth == 0) return text.substring(open, i + 1) }
            i++
        }
        error("unbalanced block")
    }

    /**
     * What is wrong with the rebuild window in `LibrarySyncManager.fullRescan` ([lsmSource] is the whole file; comments are
     * stripped here). Sound means: `enterRebuild()` is called exactly once inside the `rescanMutex.withLock` block, before
     * `songDao.deleteAll()` (which is in that block); the wipe's failure path calls `exitRebuild()`; `sync()` is called as
     * `try { sync() } finally { exitRebuild() }` and nowhere else; the outer `finally` holds `exitScan()` alone (the lower is
     * not there, so `resolveArt()` and enrichment, which leave the rows whole, are outside the window); and
     * `revokeLibraryRoot` neither raises nor lowers the window.
     */
    private fun rebuildWindowViolations(lsmSource: String): List<String> {
        val stripped = stripComments(lsmSource)
        val out = mutableListOf<String>()
        val sig = "suspend fun fullRescan() ="
        val at = stripped.indexOf(sig)
        if (at < 0 || at != stripped.lastIndexOf(sig)) return listOf("exactly one `$sig` must exist")
        val body = braceBlock(stripped, at)
        val lockAt = body.indexOf("rescanMutex.withLock")
        if (lockAt < 0) return out + "fullRescan must wipe inside rescanMutex.withLock"
        val locked = braceBlock(body, lockAt)
        if (count(body, "enterRebuild()") != 1) out += "expected exactly one enterRebuild() in fullRescan"
        val enterAt = locked.indexOf("enterRebuild()")
        val wipeAt = locked.indexOf("songDao.deleteAll()")
        if (enterAt < 0) out += "enterRebuild() must be inside the rescanMutex block"
        if (wipeAt < 0) out += "songDao.deleteAll() must be inside the rescanMutex block"
        if (enterAt >= 0 && wipeAt >= 0 && enterAt > wipeAt) out += "enterRebuild() must come BEFORE songDao.deleteAll()"
        if (!Regex("""catch\s*\(\s*t\s*:\s*Throwable\s*\)\s*\{\s*exitRebuild\(\)\s*;?\s*throw\s+t\s*\}""").containsMatchIn(locked)) {
            out += "a failed wipe must close the window it opened (catch { exitRebuild(); throw t })"
        }
        if (count(body, "sync()") != 1 || !Regex("""\btry\s*\{\s*sync\(\)\s*\}\s*finally\s*\{\s*exitRebuild\(\)\s*\}""").containsMatchIn(body)) {
            out += "sync() must be called once, as `try { sync() } finally { exitRebuild() }`"
        }
        if (count(body, "exitRebuild()") != 2) out += "expected exactly two exitRebuild() in fullRescan (wipe failure, around sync)"
        if (!Regex("""finally\s*\{\s*exitScan\(\)\s*\}\s*\}\s*$""").containsMatchIn(body)) {
            out += "the outer finally must hold exitScan() alone (the window must not outlive sync())"
        }
        val revoke = stripped.indexOf("fun revokeLibraryRoot(")
        if (revoke >= 0) {
            val revokeBody = braceBlock(stripped, revoke)
            if ("enterRebuild" in revokeBody || "exitRebuild" in revokeBody) out += "revokeLibraryRoot is not a rebuild window (no refill follows)"
        }
        return out
    }

    /**
     * What is wrong with the library collector in `PlaybackViewModel` ([vmSource] is the whole file; comments are
     * stripped). Sound means: in `startLibraryCollector` the suspect test reads the window flag AND the epoch; a suspect list
     * drops `_librarySongsReady` BEFORE `_allSongs` is written; the order then is `_allSongs`, `_librarySongsLoaded`,
     * `_filteredSongs`, `_unreachableSongIds` (the per-member unavailable marker that the `rootedScrolls` transform folds
     * into each view's `unavailable`, which a folder playlist's card and detail read, Rooted Scroll G2, I11; no export
     * input: written with the list and before the raise, so a ready library never pairs with a stale set), and only then
     * the raise
     * `if (!suspect) _librarySongsReady.value = true`; the ready flag is raised
     * nowhere else but the test seed; and production starts the collector from the sync manager's `tableRebuilding` and
     * `tableRebuildEpoch`.
     */
    private fun readyFlagViolations(vmSource: String): List<String> {
        val stripped = stripComments(vmSource)
        val out = mutableListOf<String>()
        if (!Regex("""val\s+suspect\s*=\s*rebuilding\.value\s*\|\|\s*epoch\(\)\s*!=\s*libraryTrustedEpoch""").containsMatchIn(stripped)) {
            out += "suspect must be `rebuilding.value || epoch() != libraryTrustedEpoch` (flag AND epoch)"
        }
        val order = Regex(
            """if\s*\(\s*suspect\s*\)\s*_librarySongsReady\.value\s*=\s*false\s*\n""" +
                """\s*_allSongs\.value\s*=\s*allMapped\s*\n""" +
                """\s*_librarySongsLoaded\.value\s*=\s*true\s*\n""" +
                """\s*_filteredSongs\.value\s*=\s*filtered\s*\n""" +
                """\s*_unreachableSongIds\.value\s*=\s*unreachableIdsOf\(allMapped,\s*filtered\)\s*\n""" +
                """\s*if\s*\(\s*!suspect\s*\)\s*_librarySongsReady\.value\s*=\s*true""",
        )
        if (!order.containsMatchIn(stripped)) out += "the collector must drop ready, write the list, the loaded flag, the filtered list and the unreachable set, then raise ready for a trusted list"
        if (count(stripped, "_librarySongsReady.value = false") != 1) out += "ready is dropped in exactly one place"
        if (count(stripped, "_librarySongsReady.value = true") != 2) out += "ready is raised in exactly two places (the collector and the test seed)"
        if (!Regex("""_allSongs\.value\s*=\s*songs\s*\n\s*_librarySongsLoaded\.value\s*=\s*true\s*\n\s*_librarySongsReady\.value\s*=\s*true""").containsMatchIn(stripped)) {
            out += "the seed writes the list, the loaded flag, then ready"
        }
        if (!Regex("""rebuilding\.first\s*\{\s*!it\s*\}[^}]*?libraryTrustedEpoch\s*=\s*epoch\(\)\s*\n\s*startLibraryCollector\(""", RegexOption.DOT_MATCHES_ALL).containsMatchIn(stripped)) {
            out += "the watcher must wait for the fall (state-based), trust the epoch, then re-subscribe"
        }
        if (!Regex("""startLibraryCollector\(\s*source\s*=.*?rebuilding\s*=\s*syncMgr\.tableRebuilding\s*,\s*epoch\s*=\s*\{\s*syncMgr\.tableRebuildEpoch\s*\}""", RegexOption.DOT_MATCHES_ALL).containsMatchIn(stripped)) {
            out += "production must start the collector from syncMgr.tableRebuilding and syncMgr.tableRebuildEpoch"
        }
        return out
    }

    /**
     * TA1: Applies one text mutation at a time to the real `LibrarySyncManager.kt` and `PlaybackViewModel.kt` sources and
     *   runs [rebuildWindowViolations] / [readyFlagViolations] over each: the raise moved after `deleteAll()`, the raise
     *   moved out of the mutex block, a second raise, the lower moved to the outer `finally`, the lower dropped, `sync()`
     *   unwrapped, the wipe-failure close dropped, the window raised by `revokeLibraryRoot`; and on the view model the
     *   epoch dropped from the suspect test, ready dropped after the list instead of before, ready raised before the list,
     *   ready raised for a suspect list, a third raise site, the watcher not re-subscribing, the production call given
     *   the wrong flag, and (Rooted Scroll G2 amendment) the unreachable set written after the raise or not written.
     *   Also runs both checkers over the unmutated sources (no violation).
     * TA2: The checkers turn red on every way a future edit could quietly reopen the window in which a full rescan's
     *   emptied table shows every song as unavailable on an open playlist page, or hold the page pending for ever; and
     *   stay quiet on the sound code.
     * TA3: Preserves D-RESCAN-GHOST-FLASH and `attestation.TA1` (a pin is only as good as the mutants it is proven to
     *   catch); the never-hide-the-truth axiom (project memory `feedback_never_hide_the_truth.md`; Borne Scroll rite doc
     *   section 10.11) in both directions: no verdict over an unknowable table, none withheld once it is knowable.
     */
    @Test
    fun `the rebuild-window checkers pass the sound sources and fail every mutation`() {
        val lsm = source("data/LibrarySyncManager.kt")
        val vm = source("ui/viewmodel/PlaybackViewModel.kt")
        assertEquals(emptyList<String>(), rebuildWindowViolations(lsm))
        assertEquals(emptyList<String>(), readyFlagViolations(vm))

        fun lsmMutant(old: String, new: String): String {
            assertEquals("mutation site `$old` occurs once", 1, count(lsm, old))
            return lsm.replace(old, new)
        }
        fun vmMutant(old: String, new: String): String {
            assertEquals("mutation site `$old` occurs once", 1, count(vm, old))
            return vm.replace(old, new)
        }

        val lsmMutants = mapOf(
            "raise after deleteAll (R1)" to lsmMutant("                enterRebuild()\n                try {\n                    songDao.deleteAll()\n",
                "                try {\n                    songDao.deleteAll()\n                    enterRebuild()\n"),
            "raise before the mutex" to lsmMutant("                enterRebuild()\n                try {", "                try {")
                .replace("            rescanMutex.withLock {\n                // R4-3", "            enterRebuild()\n            rescanMutex.withLock {\n                // R4-3"),
            "second raise" to lsmMutant("                enterRebuild()\n                try {", "                enterRebuild()\n                enterRebuild()\n                try {"),
            "lower in the outer finally (R2)" to lsmMutant("            try {\n                sync()\n            } finally {\n                exitRebuild()\n            }\n",
                "            sync()\n").replace("        } finally {\n            exitScan()\n        }", "        } finally {\n            exitRebuild()\n            exitScan()\n        }"),
            "lower dropped" to lsmMutant("            try {\n                sync()\n            } finally {\n                exitRebuild()\n            }\n", "            sync()\n"),
            "sync unwrapped on the success path only" to lsmMutant("            try {\n                sync()\n            } finally {\n                exitRebuild()\n            }\n",
                "            sync()\n            exitRebuild()\n"),
            "wipe failure leaves the window up" to lsmMutant("                    exitRebuild()\n                    throw t\n", "                    throw t\n"),
            "revoke raises the window" to lsmMutant("    suspend fun revokeLibraryRoot(", "    suspend fun revokeLibraryRoot(").let {
                val at = it.indexOf("fun revokeLibraryRoot(")
                val open = it.indexOf('{', at)
                it.substring(0, open + 1) + " enterRebuild()" + it.substring(open + 1)
            },
        )
        lsmMutants.forEach { (name, src) ->
            assertTrue("LSM mutant `$name` must be caught", rebuildWindowViolations(src).isNotEmpty())
        }

        val vmMutants = mapOf(
            "epoch dropped from suspect (R4)" to vmMutant("rebuilding.value || epoch() != libraryTrustedEpoch", "rebuilding.value"),
            "ready not dropped before the list" to vmMutant("if (suspect) _librarySongsReady.value = false", "if (false) _librarySongsReady.value = false"),
            "ready raised before the list" to vmMutant("if (!suspect) _librarySongsReady.value = true", "_librarySongsReady.value = true")
                .replace("                val suspect", "                _librarySongsReady.value = true\n                val suspect"),
            "ready raised for a suspect list" to vmMutant("if (!suspect) _librarySongsReady.value = true", "_librarySongsReady.value = true"),
            "a third raise site" to vmMutant("startLibraryCollector(source, rebuilding, epoch)\n", "_librarySongsReady.value = true\n            startLibraryCollector(source, rebuilding, epoch)\n"),
            "watcher edge-based" to vmMutant("rebuilding.first { !it }", "rebuilding.drop(1).first { !it }"),
            "production given the scan flag" to vmMutant("rebuilding = syncMgr.tableRebuilding", "rebuilding = syncMgr.isScanning"),
            "production given no epoch" to vmMutant("epoch = { syncMgr.tableRebuildEpoch }", "epoch = { 0L }"),
            "unreachable set written after the raise" to vmMutant("                _unreachableSongIds.value = unreachableIdsOf(allMapped, filtered)\n", "")
                .replace("if (!suspect) _librarySongsReady.value = true", "if (!suspect) _librarySongsReady.value = true\n                _unreachableSongIds.value = unreachableIdsOf(allMapped, filtered)"),
            "unreachable set not written" to vmMutant("                _unreachableSongIds.value = unreachableIdsOf(allMapped, filtered)\n", ""),
        )
        vmMutants.forEach { (name, src) ->
            assertTrue("VM mutant `$name` must be caught", readyFlagViolations(src).isNotEmpty())
        }
    }

    /**
     * TA1: Reads `LibrarySyncManager.kt` and `PlaybackViewModel.kt` and runs [rebuildWindowViolations] and
     *   [readyFlagViolations]: `fullRescan` raises the window inside the mutex before the wipe and lowers it in a
     *   `finally` around `sync()` alone; the collector drops the composed ready flag before a suspect list and raises it
     *   only after a trusted one.
     * TA2: A playlist page or the Playlists tab open during Settings' full rescan does not flash "unavailable" on every
     *   song the refill has not yet reinserted, and is not held pending after the rescan ends.
     * TA3: Preserves D-RESCAN-GHOST-FLASH (Regent 2026-10-28, "Cure it in this gate"), the Regent's never-hide-the-truth
     *   axiom (project memory `feedback_never_hide_the_truth.md`; Borne Scroll rite doc section 10.11) and
     *   `Doctrine/charter.md` section I.1.
     */
    @Test
    fun `fullRescan holds the rebuild window from before the wipe to the end of sync and the collector composes ready from it`() {
        val window = rebuildWindowViolations(source("data/LibrarySyncManager.kt"))
        assertEquals("fullRescan's window is miswired:\n" + window.joinToString("\n"), emptyList<String>(), window)
        val ready = readyFlagViolations(source("ui/viewmodel/PlaybackViewModel.kt"))
        assertEquals("the composed ready flag is miswired:\n" + ready.joinToString("\n"), emptyList<String>(), ready)
    }
}
