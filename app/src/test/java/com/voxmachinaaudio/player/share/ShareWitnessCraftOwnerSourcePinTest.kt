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

package com.voxmachinaaudio.player.share

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Rite of the Shared Witness, Amendment B ("Keep the card"): source pins of B-I2 ("the craft's job holds no reference to a
 * `PlaybackViewModel` after the tap"). Lock proof bullet "a source pin: the owner's file names no `PlaybackViewModel`, and the
 * facade's launch passes values only".
 *
 * LIMITS (declared): text matches over comment-stripped source (lines starting with a star, a double slash or a KDoc opener dropped), whitespace removed
 * where stated. A view model reached through an alias, a type-erased `Any`, or a helper defined in another file is not caught;
 * the behavioural half of B-I2 is `ShareWitnessKeptCardTest` (a cleared view model's craft still saves).
 */
class ShareWitnessCraftOwnerSourcePinTest {

    /**
     * TA1: reads `share/ShareWitnessCraft.kt`, strips comment lines; asserts (vacuity guards) it declares
     *   `object ShareWitnessCraft` with `fun start(`, `fun take(`, `fun complete(` and `fun resetForTest(`; then that no code
     *   line names `PlaybackViewModel`, `ViewModel` (any androidx view model type), or `viewModelScope`.
     * TA2: a card being crafted survives the app's screen being closed or swiped away: its job never depends on the screen's state.
     * TA3: Amendment B build spec 1-2, B-I2. BITE: the owner importing or taking a `PlaybackViewModel` (or launching in a
     *   `viewModelScope`) fails.
     */
    @Test
    fun theOwnersFileNamesNoViewModel() {
        val root = findMainJavaRoot()
        assertNotNull("app/src/main/java/com/voxmachinaaudio/player is reachable from the working directory", root)
        val file = File(root, "share/ShareWitnessCraft.kt")
        assertTrue("the owner's file exists: $file", file.isFile)
        val code = stripCommentLines(file.readText())

        for (decl in listOf("object ShareWitnessCraft", "fun start(", "fun take(", "fun complete(", "fun resetForTest(")) {
            assertTrue("the owner declares `$decl` (vacuity guard)", code.contains(decl))
        }
        for (forbidden in listOf("PlaybackViewModel", "ViewModel", "viewModelScope")) {
            val offending = code.lineSequence().withIndex().filter { it.value.contains(forbidden) }.map { "${it.index + 1}: ${it.value.trim()}" }.toList()
            assertTrue("the owner's code never names $forbidden: $offending", offending.isEmpty())
        }
    }

    /**
     * TA1: reads `ui/viewmodel/PlaybackViewModel.kt`, strips comment lines, isolates the bodies of `startShareWitness`,
     *   `takeShareRender` and `completeShareRender` by brace matching (or the expression body), whitespace removed; asserts
     *   `startShareWitness` makes exactly one `ShareWitnessCraft.start(` call and no `launch` / `viewModelScope` /
     *   `async`; the arguments of that call (brace-matched parentheses) contain no `this`, no lambda (`{`), no callable
     *   reference (`::`), no `viewModelScope` and no `_`-prefixed flow passed whole (each named argument is a value: a local
     *   read at the tap or `.value`), among them `appContext=` and `acquisitionEnabled=`, and no `struckAtMillis` (INVERTED by
     *   the Veritas cure: it was pinned present; `start` now reads the stamp itself); `completeShareRender` forwards to
     *   `ShareWitnessCraft.complete(card,cover)` with no
     *   `viewModelScope` and `takeShareRender` to `ShareWitnessCraft.take()`.
     * TA2: as above: what the craft needs is copied at the tap, so closing the screen cannot take it away.
     * TA3: Amendment B build spec 2 ("At the tap the view model reads, and passes the owner as values"; "The view model passes no
     *   decode factory"), B-I2. BITE: a facade that still launches the craft, passes `this`, a flow, a DAO-reading lambda or a
     *   `::` decode factory to the owner fails.
     */
    @Test
    fun theFacadePassesValuesOnlyAndLaunchesNothing() {
        val root = findMainJavaRoot()
        assertNotNull(root)
        val source = stripCommentLines(File(root, "ui/viewmodel/PlaybackViewModel.kt").readText())

        val start = functionBody(source, "internal fun startShareWitness(")
        assertNotNull("PlaybackViewModel declares startShareWitness", start)
        val flat = start!!.replace(Regex("""\s+"""), "")
        assertTrue("the body is not empty ($flat)", flat.length > 40)
        val call = "ShareWitnessCraft.start("
        assertTrue("one ShareWitnessCraft.start( call\n$flat", Regex(Regex.escape(call)).findAll(flat).count() == 1)
        for (forbidden in listOf("launch", "viewModelScope", "async(")) {
            assertFalse("startShareWitness never names $forbidden\n$flat", flat.contains(forbidden))
        }
        val args = parenthesised(flat, flat.indexOf(call) + call.length - 1)
        assertNotNull("the start call's arguments close", args)
        for (forbidden in listOf("this", "{", "::", "viewModelScope", "Dao")) {
            assertFalse("the arguments to ShareWitnessCraft.start pass values only, never `$forbidden`: $args", args!!.contains(forbidden))
        }
        val wholeFlow = Regex("""=_\w+(,|$)""").find(args!!)
        assertTrue("no backing flow is passed whole (read `.value` at the tap): ${wholeFlow?.value}", wholeFlow == null)
        assertTrue("the arguments are named values: $args", args!!.contains("appContext=") && args.contains("acquisitionEnabled="))
        // INVERTED BY THE AMENDMENT B VERITAS CURE (named; this clause pinned `struckAtMillis=` among the arguments): `start`
        // reads the stamp itself, at entry, from the owner's clock (Reductor P2-3, the stamp round trip cut).
        assertFalse("the facade passes no stamp (the owner reads it at entry): $args", args.contains("struckAtMillis"))

        val complete = functionBody(source, "internal fun completeShareRender(")?.replace(Regex("""\s+"""), "")
        assertNotNull("PlaybackViewModel declares completeShareRender", complete)
        assertTrue("completeShareRender forwards: $complete", complete!!.contains("ShareWitnessCraft.complete(card,cover)"))
        assertFalse("completeShareRender launches nothing: $complete", complete.contains("viewModelScope") || complete.contains("launch"))

        val takeAt = source.indexOf("internal fun takeShareRender(")
        assertTrue("PlaybackViewModel declares takeShareRender", takeAt >= 0)
        val takeDecl = source.substring(takeAt, minOf(source.length, takeAt + 300)).replace(Regex("""\s+"""), "")
        assertTrue("takeShareRender forwards to the owner's take: $takeDecl", takeDecl.contains("ShareWitnessCraft.take()"))
    }

    /** The text inside the parentheses opening at [open] (which must be '('), or null. */
    private fun parenthesised(text: String, open: Int): String? {
        if (open < 0 || open >= text.length || text[open] != '(') return null
        var depth = 0
        for (i in open until text.length) {
            when (text[i]) {
                '(' -> depth++
                ')' -> { depth--; if (depth == 0) return text.substring(open + 1, i) }
            }
        }
        return null
    }

    /** The text between the braces of the first function whose declaration contains [signature], or null. */
    private fun functionBody(source: String, signature: String): String? {
        val at = source.indexOf(signature)
        if (at < 0) return null
        val open = source.indexOf('{', at)
        if (open < 0) return null
        var depth = 0
        for (i in open until source.length) {
            when (source[i]) {
                '{' -> depth++
                '}' -> { depth--; if (depth == 0) return source.substring(open + 1, i) }
            }
        }
        return null
    }

    private fun stripCommentLines(text: String): String =
        text.lineSequence().joinToString("\n") { line ->
            val trimmed = line.trimStart()
            if (trimmed.startsWith("*") || trimmed.startsWith("//") || trimmed.startsWith("/**")) "" else line
        }

    private fun findMainJavaRoot(): File? {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            for (candidate in listOf(
                File(dir, "app/src/main/java/com/voxmachinaaudio/player"),
                File(dir, "src/main/java/com/voxmachinaaudio/player"),
            )) {
                if (candidate.exists()) return candidate
            }
            dir = dir.parentFile
        }
        return null
    }
}
