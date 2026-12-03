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

package com.voxmachinaaudio.player.ui.viewmodel

import com.voxmachinaaudio.player.data.lyrics.MainSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * `PlaybackViewModel.bindService` starts most of its collectors through thirteen private member functions, each called
 * once, in a fixed order, with the bind's own locals. Many source pins in this package check that a collector's text is
 * PRESENT in `PlaybackViewModel.kt`; none of them can tell whether the function holding that text is still called from
 * `bindService`. This class pins the calls themselves.
 *
 * Source-structural, as its neighbours are ([PlaybackViewModelReseatCollectorGuardTest],
 * [PlaybackViewModelHasCoherenceGateZeroTest]): `bindService` binds a concrete Android `Service` and no JVM test in this
 * package drives it, so what is witnessed is the text of the function. What a text test cannot see: that the calls
 * behave as written at run time (a bound service is needed for that).
 */
class PlaybackViewModelBindServiceCallsTest {

    /** The thirteen calls, in the order `bindService` makes them, each as its exact text. */
    private val calls = listOf(
        "reseatServiceMirrors(service)",
        "startScanReconcilers(db, logicalDao, songDaoRef, syncMgr)",
        "bindBenediction(context, eng, db)",
        "launchLoudnessAcquisition(context, eng, db, songDaoRef, lnPrefStore)",
        "launchEnrichmentProgressPolls(context, eng)",
        "bindLibrarySync(context, syncMgr)",
        "observeStoredSettings(store)",
        "observeEngineDiagnostics(eng)",
        "observeResamplerAndDisplaySettings(store)",
        "bindLibraryFeed(db, coordinator, syncMgr)",
        "observeControlLocks(eng)",
        "observeDeviceState(eng)",
        "observeTransport(service, eng)",
    )

    private val identityGuard = "if (playbackService === service) return"
    private val oneShotGuard = "if (engine != null) {"

    private fun viewModelSource(): String = MainSource.read("ui/viewmodel/PlaybackViewModel.kt").replace("\r\n", "\n")

    /** The text with whole-line comments removed, so a call named in a comment is not counted as a call. */
    private fun code(source: String): String =
        source.lineSequence().filterNot { val s = it.trimStart(); s.startsWith("//") || s.startsWith("*") || s.startsWith("/*") }.joinToString("\n")

    /** The index just past the brace that closes the first `{` at or after [from], by brace counting; -1 if it never closes. */
    private fun closeOf(text: String, from: Int): Int {
        val open = text.indexOf('{', from)
        if (open < 0) return -1
        var depth = 0
        for (i in open until text.length) {
            when (text[i]) {
                '{' -> depth++
                '}' -> if (--depth == 0) return i + 1
            }
        }
        return -1
    }

    /** Every way [source] departs from "bindService makes the thirteen calls, once each, in order, on the right side of its two guards". */
    private fun bindCallViolations(source: String): List<String> {
        val text = code(source)
        val out = mutableListOf<String>()
        val bindAt = text.indexOf("    fun bindService(")
        if (bindAt < 0) return listOf("`fun bindService(` not found")
        val bindEnd = closeOf(text, bindAt)
        if (bindEnd < 0) return listOf("bindService never closes")
        val body = text.substring(bindAt, bindEnd)
        val bodyLines = body.lines().map { it.trim() }

        // (a) each call line stands in the body exactly once, as its exact text, and the name is called there once.
        val positions = calls.map { call ->
            val name = call.substringBefore("(")
            val exact = bodyLines.count { it == call }
            if (exact != 1) out += "`$call` must be a line of bindService exactly once (found $exact)"
            val named = Regex("""\b${Regex.escape(name)}\(""").findAll(body).count()
            if (named != 1) out += "`$name(` must be called in bindService exactly once (found $named)"
            Regex("""(?m)^\s*${Regex.escape(call)}\s*$""").find(body)?.range?.first ?: -1
        }

        // (b) in the listed order.
        if (positions.all { it >= 0 } && positions != positions.sorted()) out += "the calls are out of order"

        // (c) the reseat call runs on every bind (between the two guards); the other twelve run once (after the one-shot guard).
        val identityAt = body.indexOf(identityGuard)
        val oneShotAt = body.indexOf(oneShotGuard)
        if (identityAt < 0) out += "the identity guard `$identityGuard` is gone"
        if (oneShotAt < 0) out += "the one-shot guard `$oneShotGuard` is gone"
        if (identityAt >= 0 && oneShotAt >= 0) {
            val oneShotEnd = closeOf(body, oneShotAt)
            if (identityAt > oneShotAt) out += "the identity guard must come before the one-shot guard"
            if (positions[0] >= 0 && positions[0] !in (identityAt + 1) until oneShotAt) {
                out += "`${calls[0]}` must stand between the identity guard and the one-shot guard"
            }
            calls.drop(1).forEachIndexed { i, call ->
                val at = positions[i + 1]
                if (at >= 0 && at < oneShotEnd) out += "`$call` must stand after the one-shot guard's block"
            }
        }

        // (d) each function is declared once and called from nowhere else in the file.
        calls.forEach { call ->
            val name = call.substringBefore("(")
            val all = Regex("""\b${Regex.escape(name)}\(""").findAll(text).count()
            val declared = Regex("""\bfun\s+${Regex.escape(name)}\(""").findAll(text).count()
            if (declared != 1) out += "`$name` must be declared exactly once (found $declared)"
            if (all != 2) out += "`$name(` must occur exactly twice in the file, its declaration and its one call (found $all)"
        }
        return out
    }

    /**
     * TA1 (what tested): in `PlaybackViewModel.kt` (whole-line comments removed), the body of `bindService`, taken by brace
     *   matching, holds each of the thirteen calls exactly once as its exact text (name and arguments in order); the calls
     *   stand in the listed order; `reseatServiceMirrors(service)` stands between `if (playbackService === service) return`
     *   and `if (engine != null) {`, and the other twelve stand after that guard's block; and each of the thirteen names
     *   occurs exactly twice in the file (its declaration and that one call).
     * TA2 (user-observable): after the app binds to its playback service every screen is fed: the sleep timer, the library,
     *   the stored settings, the pipeline card, the device name, the seek bar. A function that is no longer called would
     *   compile cleanly and leave its screens silently empty; one called twice would run two collectors for one value.
     * TA3 (semantics): a rebind to a new service object re-runs the service mirrors and nothing else (the one-shot guard
     *   turns the rest away), and the starts keep the order the bind has always made them in.
     */
    @Test
    fun `bindService makes each of its thirteen calls once, in order, on the right side of its two guards`() {
        val violations = bindCallViolations(viewModelSource())
        assertEquals("bindService's calls are miswired:\n" + violations.joinToString("\n"), emptyList<String>(), violations)
    }

    /**
     * TA1 (what tested): the checker above is run over altered copies of the real source, held in memory: one call
     *   removed; two calls swapped; the reseat call moved below the one-shot guard; a second call of one function added in
     *   another function; one call given its arguments in the wrong order. Each alteration's site is first shown to
     *   exist exactly once in the real source, and each altered copy must be reported.
     * TA2 (user-observable): none directly; this is the proof that the pin above can fail.
     * TA3 (semantics): a source pin is only as good as the alterations it is shown to catch.
     */
    @Test
    fun `the checker reports a removed, swapped, misplaced, duplicated or mis-argued call`() {
        val src = viewModelSource()
        fun line(call: String) = "        $call\n"
        fun mutant(old: String, new: String): String {
            assertEquals("alteration site occurs once: $old", 1, Regex(Regex.escape(old)).findAll(src).count())
            return src.replace(old, new)
        }
        val swapped = mutant(line("observeControlLocks(eng)"), "\u0000")
            .replace(line("observeDeviceState(eng)"), line("observeControlLocks(eng)"))
            .replace("\u0000", line("observeDeviceState(eng)"))
        val mutants = mapOf(
            "a call removed" to mutant(line("bindLibrarySync(context, syncMgr)"), ""),
            "two calls swapped" to swapped,
            "the reseat call below the one-shot guard" to mutant(line("reseatServiceMirrors(service)"), "")
                .replace("        engine = eng\n", "        engine = eng\n" + line("reseatServiceMirrors(service)")),
            "a second call in another function" to mutant("    fun populateBitPerfect() {\n", "    fun populateBitPerfect() {\n" + line("observeStoredSettings(stateStore!!)")),
            "arguments in the wrong order" to mutant(line("observeTransport(service, eng)"), line("observeTransport(eng, service)")),
        )
        mutants.forEach { (name, altered) ->
            assertTrue("the alteration `$name` changed the source", altered != src)
            assertTrue("the alteration `$name` must be reported", bindCallViolations(altered).isNotEmpty())
        }
    }
}
