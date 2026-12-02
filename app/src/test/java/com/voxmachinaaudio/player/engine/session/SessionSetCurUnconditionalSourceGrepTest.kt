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

package com.voxmachinaaudio.player.engine.session

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Source-structural pin — Rite of the Fresh Witness, T2 (WL-PIN-1):
 * `memory/completed/campaign_rite_of_the_fresh_witness.md` §7.
 *
 * INV-B1: the UAC2 session SET_CUR is unconditional. The forged-but-never-wired
 * skip (`setCurAlreadyConfirmed` / `shouldSkipSessionSetCur` / `sessionSetCurSkipped`)
 * is excised whole. INV-5: every clock-adjacent field the periodic snapshot
 * assigns is assigned identically on the error path — no lie window (Ancient
 * Voice Coda Invariant 4). INV-10: the reflective binding onto
 * [SessionCreationDispatcher.tryBuildIntegerSession] survives the excision.
 *
 * Mirrors [com.voxmachinaaudio.player.audio.source.network
 * .NumericWitnessPairingSourceGrepTest]'s idiom (`functionBody` + whole-tree
 * census + comment stripping). The paren-balanced argument-window helper below
 * is LOCAL to this file — it is a distinct, general-purpose, paren-based
 * extractor, not the brace-based `braceBalancedLambdaWindow` private helper
 * that lives on a single screenshot test elsewhere in the suite.
 */
class SessionSetCurUnconditionalSourceGrepTest {

    private val excisedTokens = listOf(
        "setCurAlreadyConfirmed",
        "shouldSkipSessionSetCur",
        "sessionSetCurSkipped",
    )

    /** Nine from the Fresh Witness; the tenth (`setCurWitness`, ONE nested record) added by
     *  the Rite of the Reported Rate G1 — the record is populated at BOTH snapshot sites. */
    private val tenClockAdjacentFields = listOf(
        "setCurSucceeded",
        "setCurResultCode",
        "selectorControlsIssued",
        "selectorControlsFailed",
        "uac1RateSwitchAcceptedHz",
        "clockReadbackRateHz",
        "clockReadbackMatch",
        "clockValidPollResult",
        "clockValidPollElapsedMs",
        "setCurWitness",
    )

    // ─── (a) zero occurrences of the three excised tokens under app/src/main ──────

    /**
     * TA1: recursively scans every `.kt` file under `app/src/main/java`, blanks
     *   comment-only lines, and asserts zero occurrences of each of the three
     *   excised tokens.
     * TA2: a future re-introduction of the dead skip (or an orphaned reference
     *   to it) fails the build before it can ship, rather than surviving as
     *   silent dead code again.
     * TA3: INV-B1 — no token `setCurAlreadyConfirmed`, `shouldSkipSessionSetCur`,
     *   or `sessionSetCurSkipped` survives under `app/src/main`.
     */
    @Test
    fun `whole-tree census - zero occurrences of the three excised skip tokens under app src main`() {
        val root = findMainJavaRoot()
            ?: throw IllegalStateException("app/src/main/java root not found")
        val counts = mutableMapOf<String, Int>().withDefault { 0 }
        root.walkTopDown().filter { it.isFile && it.extension == "kt" }.forEach { file ->
            val stripped = stripCommentLines(file.readText())
            for (token in excisedTokens) {
                val n = Regex("""\b${Regex.escape(token)}\b""").findAll(stripped).count()
                if (n > 0) counts[token] = counts.getValue(token) + n
            }
        }
        for (token in excisedTokens) {
            assertEquals(
                "expected zero occurrences of '$token' under app/src/main (Rite of the Fresh " +
                    "Witness B1 excision) -- found ${counts.getValue(token)}",
                0,
                counts.getValue(token),
            )
        }
    }

    // ─── (b) Uac2StreamConfigurator: exactly one issueSetCurSampleRate(, inside ───
    // ─── the REQUIRED, OPTIONAL -> arm, .applyPath( exactly once and earlier ──────

    /**
     * TA1: extracts the brace-balanced body of the `REQUIRED, OPTIONAL ->` arm
     *   inside `configurePreOpen`'s `when` block and asserts it contains exactly
     *   one `.applyPath(` call and exactly one `issueSetCurSampleRate(` call,
     *   with `.applyPath(` occurring textually first (selector before SET_CUR —
     *   the selector activates the clock source the SET_CUR then targets).
     *   Also asserts the whole-file counts are 1 each, so no second call site
     *   exists anywhere outside this arm (e.g. a resurrected skip arm).
     * TA2: with the skip excised, this arm is the SOLE path to SET_CUR on
     *   every UAC2 session — a listener's session always issues (or attempts)
     *   the real transfer, never a synthetic pre-confirmed shortcut.
     * TA3: INV-B1 (unconditional SET_CUR) and INV-B2 (wire sequence:
     *   selector before SET_CUR, byte-identical to the pre-excision order).
     */
    @Test
    fun `configurePreOpen's REQUIRED OPTIONAL arm issues selector applyPath before the sole issueSetCurSampleRate call`() {
        val src = readSource("engine/session/Uac2StreamConfigurator.kt")

        assertEquals(
            "expected exactly one issueSetCurSampleRate( call site in Uac2StreamConfigurator.kt",
            1,
            Regex(Regex.escape("issueSetCurSampleRate(")).findAll(src).count(),
        )
        assertEquals(
            "expected exactly one .applyPath( call site in Uac2StreamConfigurator.kt",
            1,
            Regex(Regex.escape(".applyPath(")).findAll(src).count(),
        )

        val armMarker = "SetCurBehavior.OPTIONAL -> {"
        val armMarkerIdx = src.indexOf(armMarker)
        require(armMarkerIdx >= 0) { "REQUIRED, OPTIONAL -> arm opening not found" }
        val armBraceIdx = armMarkerIdx + armMarker.length - 1
        val armBody = braceBalancedWindow(src, armBraceIdx)

        val applyPathIdx = armBody.indexOf(".applyPath(")
        val issueIdx = armBody.indexOf("issueSetCurSampleRate(")
        assertTrue(
            "the REQUIRED, OPTIONAL -> arm must contain .applyPath( (selector Step 1)",
            applyPathIdx >= 0,
        )
        assertTrue(
            "the REQUIRED, OPTIONAL -> arm must contain issueSetCurSampleRate( (Step 2, the sole SET_CUR)",
            issueIdx >= 0,
        )
        assertTrue(
            "selector .applyPath( (Step 1) must textually precede issueSetCurSampleRate( (Step 2) -- " +
                "the selector activates the clock source the sample-rate SET_CUR then targets",
            applyPathIdx < issueIdx,
        )
    }

    // ─── (c) error-path and periodic SessionDiagnostics( windows bind the same ────
    // ─── ten clock-adjacent fields by name ─────────────────────────────────────────

    /**
     * TA1: extracts the paren-balanced argument windows of the two
     *   `SessionDiagnostics(` constructions in `PacedStreamingSession.kt` — the
     *   catch-block error-path snapshot (source-order first) and the periodic
     *   `emitSnapshot` snapshot (source-order second) — and asserts each of the
     *   ten clock-adjacent fields is bound by name to its pinned value at BOTH
     *   sites (a line-anchored `name = value,` match), so the two sites agree
     *   on the field set.
     * TA2: a listener who exports diagnostics after a mid-session fault sees
     *   the same clock results a healthy ending would have shown (whether the
     *   sample-rate request was accepted, the DAC's reported rate, the clock-lock
     *   check, and the Rate Witness record) — never a default-looking export
     *   that hides the fault.
     * TA3: INV-5 (Ancient Voice Coda Invariant 4 — shared fields write-once, no
     *   lie window) extended to the error-path snapshot by B3; widened to ten
     *   names by the Rite of the Reported Rate G1 (INV-RR-1.2).
     */
    @Test
    fun `error-path and periodic SessionDiagnostics constructions bind the same ten clock-adjacent fields`() {
        // Comment-stripped: a prose mention of `SessionDiagnostics(` (or a paren inside a comment
        // line) can neither be mistaken for a construction nor unbalance a window.
        val src = stripCommentLines(readSource("engine/session/PacedStreamingSession.kt"))
        val callMarker = "SessionDiagnostics("

        val firstCallIdx = src.indexOf(callMarker)
        require(firstCallIdx >= 0) { "no SessionDiagnostics( construction found" }
        val firstWindow = parenBalancedWindowFrom(src, firstCallIdx + callMarker.length - 1)

        val secondCallIdx = src.indexOf(callMarker, firstCallIdx + callMarker.length)
        require(secondCallIdx >= 0) { "expected a second SessionDiagnostics( construction (periodic emitSnapshot)" }
        val secondWindow = parenBalancedWindowFrom(src, secondCallIdx + callMarker.length - 1)

        // Source order: the catch-block error-path snapshot precedes emitSnapshot's
        // periodic snapshot in the file (§4 B3 vs the pre-existing periodic site).
        val errorPathWindow = firstWindow
        val periodicWindow = secondWindow

        // A name-only pin would let `setCurWitness = null,` (or `clockReadbackRateHz = null,`)
        // through -- the lie window again. So the pin is on the VALUE bound to each of the ten
        // names at BOTH sites: the error-path snapshot binds the write-once fields themselves;
        // the periodic snapshot binds them through the receiver. Binding every one of the ten
        // names at both sites to its value also makes the two sites agree on the field set.
        val errorPathValues = mapOf(
            "setCurSucceeded" to "setCurSucceeded",
            "setCurResultCode" to "setCurResultCode",
            "selectorControlsIssued" to "selectorControlsIssued",
            "selectorControlsFailed" to "selectorControlsFailed",
            "uac1RateSwitchAcceptedHz" to "uac1RateSwitchAcceptedHz",
            "clockReadbackRateHz" to "clockReadbackRateHz",
            "clockReadbackMatch" to "clockReadbackRateHz?.let { it == spec.sampleRateHz }",
            "clockValidPollResult" to "clockValidPollResult",
            "clockValidPollElapsedMs" to "clockValidPollElapsedMs",
            "setCurWitness" to "setCurWitness",
        )
        val periodicValues = errorPathValues.mapValues { (_, v) -> "this@PacedStreamingSession.$v" }
        assertEquals(tenClockAdjacentFields.toSet(), errorPathValues.keys)
        for ((name, value) in errorPathValues) {
            assertTrue(
                "error-path SessionDiagnostics( must bind $name = $value",
                valueBound(errorPathWindow, name, value),
            )
        }
        for ((name, value) in periodicValues) {
            assertTrue(
                "periodic SessionDiagnostics( must bind $name = $value",
                valueBound(periodicWindow, name, value),
            )
        }
    }

    // ─── (d) SessionLifecycleManager.kt: zero occurrences of sessionSetCurSkipped ──

    /**
     * TA1: asserts `SessionLifecycleManager.kt` contains zero occurrences of
     *   the token `sessionSetCurSkipped`. Narrowed deliberately (rev3 → rev4
     *   fold, campaign doc §13) to this ONE token: the `:1259`/`:1263` reads of
     *   `getProvisionalSetCurAccepted()` feed the live, retained
     *   `provisionalAttempted`/`provisionalAccepted` fields and MUST survive —
     *   a broader assertion would false-fail a correct build or invite a real
     *   regression.
     * TA2: the false witness that flipped mid-session (`sessionSetCurSkipped
     *   = getProvisionalSetCurAccepted()`, reading a lane volatile call N+1
     *   resets mid-playback of session N) cannot silently return.
     * TA3: INV-B1.
     */
    @Test
    fun `SessionLifecycleManager contains zero occurrences of sessionSetCurSkipped`() {
        val src = readSource("engine/session/SessionLifecycleManager.kt")
        val stripped = stripCommentLines(src)
        val n = Regex("""\bsessionSetCurSkipped\b""").findAll(stripped).count()
        assertEquals(
            "expected zero occurrences of 'sessionSetCurSkipped' in SessionLifecycleManager.kt " +
                "-- found $n",
            0,
            n,
        )
        // The retained reads this test must NOT false-fail against.
        assertTrue(
            "provisionalAttempted reader (getProvisionalSetCurAttempted()) must survive",
            src.contains("getProvisionalSetCurAttempted()"),
        )
        assertTrue(
            "provisionalAccepted reader (getProvisionalSetCurAccepted()) must survive",
            src.contains("getProvisionalSetCurAccepted()"),
        )
    }

    // ─── (e) tryBuildIntegerSession declaration arity == 11 ────────────────────────

    /**
     * TA1: extracts the paren-balanced parameter list of
     *   `SessionCreationDispatcher.tryBuildIntegerSession`'s declaration and
     *   asserts its arity is exactly 12 (the original 11 plus `assemblyPolicy`, Rite of the Concordant Postures G1 C2).
     * TA2: N/A (build-time contract, not user-observable).
     * TA3: INV-10 — the reflective binding at
     *   `SessionCreationDispatcherGateAIntegerSessionFidelityWitnessTest.kt:231-273`
     *   binds `tryBuildIntegerSession` by parameter position; the excision must
     *   NOT touch this declaration (it never carried `setCurAlreadyConfirmed`).
     */
    @Test
    fun `tryBuildIntegerSession declaration arity is 12 (11 plus the assembly policy)`() {
        val src = readSource("engine/session/SessionCreationDispatcher.kt")
        val sigMarker = "private fun tryBuildIntegerSession("
        val sigIdx = src.indexOf(sigMarker)
        require(sigIdx >= 0) { "tryBuildIntegerSession declaration not found" }
        val paramWindow = parenBalancedWindowFrom(src, sigIdx + sigMarker.length - 1)
        val arity = countParams(paramWindow)
        assertEquals(
            "tryBuildIntegerSession arity must be 12 (INV-10 -- reflective binding pin; Concordant Postures C2 added assemblyPolicy)",
            12,
            arity,
        )
    }

    // ─── (f) PacedStreamingSession's configurePreOpen call: named args throughout ──

    /**
     * TA1: extracts the paren-balanced argument window of the
     *   `Uac2StreamConfigurator.configurePreOpen(` call site in
     *   `PacedStreamingSession.kt` and asserts every top-level argument is
     *   named (`identifier = value` shape), not positional.
     * TA2: N/A (call-site hygiene, not user-observable) — but named arguments
     *   at a 9-parameter call site with two adjacent same-typed historical
     *   Booleans (the excised `setCurAlreadyConfirmed` sat next to
     *   `clockRangeQuerySucceeded`) is exactly the shape that let the dead
     *   skip hide silently; naming forecloses a future positional-argument
     *   transposition bug on this call site specifically.
     * TA3: campaign doc §4 B1 (Scrutator P2-3).
     */
    @Test
    fun `PacedStreamingSession's configurePreOpen call uses named arguments for every parameter`() {
        val src = readSource("engine/session/PacedStreamingSession.kt")
        val callMarker = "Uac2StreamConfigurator.configurePreOpen("
        val callIdx = src.indexOf(callMarker)
        require(callIdx >= 0) { "configurePreOpen call site not found in PacedStreamingSession.kt" }
        val window = parenBalancedWindowFrom(src, callIdx + callMarker.length - 1)
        val inner = window.substring(1, window.length - 1)
        val args = splitTopLevelArgs(inner)

        assertTrue("configurePreOpen call must pass at least one argument", args.isNotEmpty())
        for (arg in args) {
            val trimmed = arg.trim()
            assertTrue(
                "every configurePreOpen argument must be named (found unnamed/positional " +
                    "argument: '$trimmed')",
                Regex("""^\w+\s*=[^=]""").containsMatchIn(trimmed),
            )
        }
    }

    // -----------------------------------------------------------------------
    // Shared extraction helpers (local to this file)
    // -----------------------------------------------------------------------

    /** Extracts the brace-balanced body starting at the given `{` index (inclusive). */
    private fun braceBalancedWindow(src: String, openBraceIndex: Int): String {
        require(src[openBraceIndex] == '{') { "index $openBraceIndex is not '{': '${src[openBraceIndex]}'" }
        var depth = 0
        var i = openBraceIndex
        while (i < src.length) {
            when (src[i]) {
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) return src.substring(openBraceIndex, i + 1)
                }
            }
            i++
        }
        throw IllegalStateException("unbalanced braces scanning from index $openBraceIndex")
    }

    /**
     * Extracts the paren-balanced window starting at the given `(` index (inclusive,
     * through its matching `)` inclusive). LOCAL to this file — a distinct, general-
     * purpose, paren-based extractor (NOT the brace-based `braceBalancedLambdaWindow`
     * private helper that lives on one screenshot test elsewhere in the suite).
     */
    private fun parenBalancedWindowFrom(src: String, openParenIndex: Int): String {
        require(src[openParenIndex] == '(') { "index $openParenIndex is not '(': '${src[openParenIndex]}'" }
        var depth = 0
        var i = openParenIndex
        while (i < src.length) {
            when (src[i]) {
                '(' -> depth++
                ')' -> {
                    depth--
                    if (depth == 0) return src.substring(openParenIndex, i + 1)
                }
            }
            i++
        }
        throw IllegalStateException("unbalanced parens scanning from index $openParenIndex")
    }

    /** Splits a paren-window's INNER text (parens already stripped) on top-level
     *  commas, respecting nested `(`/`<`/`[`/`{` grouping. Drops a trailing empty
     *  segment produced by a Kotlin trailing comma. */
    private fun splitTopLevelArgs(argListInner: String): List<String> {
        if (argListInner.isBlank()) return emptyList()
        val args = mutableListOf<String>()
        var depth = 0
        var start = 0
        for (i in argListInner.indices) {
            when (argListInner[i]) {
                '(', '<', '[', '{' -> depth++
                ')', '>', ']', '}' -> depth--
                ',' -> if (depth == 0) {
                    args.add(argListInner.substring(start, i))
                    start = i + 1
                }
            }
        }
        val last = argListInner.substring(start).trim()
        if (last.isNotEmpty()) args.add(last)
        return args
    }

    /** Counts top-level parameters in a paren-window (parens included), stripping
     *  comment-only lines first so an in-list KDoc/line-comment's own commas
     *  cannot inflate the count. Handles a Kotlin trailing comma before `)`. */
    private fun countParams(paramWindow: String): Int {
        val inner = stripCommentLines(paramWindow.substring(1, paramWindow.length - 1)).trim()
        if (inner.isEmpty()) return 0
        var depth = 0
        var commas = 0
        for (ch in inner) {
            when (ch) {
                '(', '<', '[', '{' -> depth++
                ')', '>', ']', '}' -> depth--
                ',' -> if (depth == 0) commas++
            }
        }
        return if (inner.trimEnd().endsWith(",")) commas else commas + 1
    }

    /** Does [window] bind `name = value,` — the field assignment at LINE START, whitespace-flexible
     *  inside, then the argument-separating comma and NOTHING but whitespace to the end of the
     *  line. Anchored on both ends: a longer expression that merely begins with [value] does not
     *  satisfy the pin, and neither does a nulled field whose trailing `//` comment spells the
     *  pinned text (`setCurWitness = null, // setCurWitness = setCurWitness,`). */
    private fun valueBound(window: String, name: String, value: String): Boolean {
        val valuePattern = value.trim().split(Regex("""\s+""")).joinToString("""\s+""") { Regex.escape(it) }
        return Regex("""(?m)^[ \t]*${Regex.escape(name)}[ \t]*=[ \t]*$valuePattern[ \t]*,[ \t]*$""")
            .containsMatchIn(window)
    }

    /**
     * Blanks out lines whose trimmed text begins with `*`, `//` or a KDoc opener (KDoc body
     * lines, line comments, and the opener line itself), so a prose cross-reference to a pinned token
     * inside a KDoc block cannot be mistaken for a production reference by a
     * census, and so an in-parameter-list line comment's own commas cannot
     * be mistaken for argument separators. Identical to [ReportedRateSourceGrepTest]'s helper.
     */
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

    private fun readSource(relativePathFromMainJava: String): String {
        val file = findSourceFile(relativePathFromMainJava)
            ?: throw IllegalStateException("source not found: $relativePathFromMainJava")
        return file.readText()
    }

    private fun findSourceFile(relativePathFromMainJava: String): File? {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            for (candidate in listOf(
                File(dir, "app/src/main/java/com/voxmachinaaudio/player/$relativePathFromMainJava"),
                File(dir, "src/main/java/com/voxmachinaaudio/player/$relativePathFromMainJava"),
            )) {
                if (candidate.exists()) return candidate
            }
            dir = dir.parentFile
        }
        return null
    }
}
