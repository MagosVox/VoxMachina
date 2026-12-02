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

package com.voxmachinaaudio.player.engine.queue

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Source-grep census pin — Rite of the Walked Seam, Gate 3, cure-wave-7
 * (P1, Veritas Scrutator + Magos Reductor). Companion to
 * [SessionCreationDispatcherAuthCopyWiringSourceGrepTest] (which guards the DSD
 * cold-start `when` door in `SessionCreationDispatcher.kt`) and to
 * [DsdLaneAuthRejectedCopyWiringSourceGrepTest] (which pins, by signature, the
 * two DSD-lane `detail = <reason>.userVisibleCopy()` doors and their
 * [RejectionLadder] feed inside THIS file). Those three pins are the census set
 * over the G3 recurrence.
 *
 * The G3 recurrence (four cure-waves): a dispatch door sources
 * [com.voxmachinaaudio.player.engine.workflow.ProbeFailureReason.displayMessage]
 * — the DIAGNOSTIC accessor — for an auth fact into a USER-FACING sink, so the
 * fact degrades to generic copy
 * ([com.voxmachinaaudio.player.engine.coordinator.PlaybackCoordinator.humanizeRawError]'s
 * auth prefix rule recognizes only the [userVisibleCopy] teaching sentence, not
 * the diagnostic string). WS-I4 (ratified, universal, no call-chain qualifier):
 * an enrolled-server auth rejection reaches the listener AS AN AUTH FACT on
 * every door.
 *
 * `SessionCreationDispatcher`'s door got a structural, hand-list-free pin in
 * cw6; `QueueEventBridge.kt`'s auth-dispatch doors — scattered across the DSD
 * parse lane, the DSD byte-source build lane, the track-probe lane, and the
 * rejection-ladder halt formatter — carried no equivalent structural guard, so
 * the same failure mode remained structurally unguarded here even though the
 * doors are currently correct. This pin extends the structural coverage so the
 * class-wide claim holds on THIS file too.
 *
 * The scan is keyed on DISPATCH-SINK IDENTITY, not on a brace/paren span: this
 * file's auth sites are interleaved with legitimate `displayMessage()` uses —
 * `Log.*` diagnostic lines and the DSD→PCM prewarm `throw
 * IllegalStateException(...)` sites (the prewarm throw is consumed by
 * `PrewarmController` as a COLD-START TRIGGER only, never surfaced as user
 * copy). A span scan over any enclosing block would false-positive on those.
 * Instead:
 *
 * 1. [no user-facing sink sources displayMessage] (hand-list-free): every
 *    `.displayMessage()` occurrence in the file (comment lines stripped) must
 *    live on a genuine `Log.`/`VoxLog.` CALL line OR a `throw
 *    IllegalStateException(` statement — the two lawful sink identities for the
 *    diagnostic accessor. Both are matched by CALL-TOKEN identity, not bare
 *    substring: a `Log`/`VoxLog` identifier at a token boundary followed by a
 *    member call and `(`, or `throw IllegalStateException(` at the trimmed
 *    statement start. A `.displayMessage()` reaching any other construct — a
 *    `detail =` assignment, an `addCoordinatorError(` / `addError(` call, or
 *    the halt formatter string — trips it, regardless of which lane or arm
 *    introduces it, AND regardless of variable naming: because the log arm is
 *    anchored on the `Log`/`VoxLog` call token (not the substring `"Log."`), a
 *    diagnostic accessor sourced off a variable that merely ENDS in `...Log`
 *    (e.g. `addCoordinatorError(parseFailureLog.displayMessage())`) is NOT
 *    mistaken for a lawful log line — the exact silent-misclassification the
 *    cure-wave-7 Juris seat found. This is the name-agnostic guarantee: a new
 *    door added under any name that wires the diagnostic accessor to a
 *    user-facing sink goes RED without anyone remembering to enumerate it.
 * 2. [every reason-copy user-facing sink sources userVisibleCopy]: the
 *    reason-derived user-facing sinks — the `detail = <reason>.userVisibleCopy()`
 *    assignments — must source `.userVisibleCopy()`, located by signature so the
 *    floor cannot pass vacuously if a door is deleted or its accessor swapped.
 * 3. [the terminal halt formatter names the auth fact tersely]: since the G3
 *    terminal-recital ruling (Regent 2026-09-13) the `rejectionLadderHaltMessage`
 *    auth branch is NO LONGER a `userVisibleCopy` sink — it emits the terse
 *    terminal recap "Authentication continues to be declined. Playback halted."
 *    (the full teaching, incl. the 401-vs-403 distinction, is carried by
 *    recitals 1-3 upstream). Check 1 still guarantees this door never sources the
 *    diagnostic accessor; this floor guarantees it still NAMES the auth fact (not
 *    the generic-only halt), so the auth branch cannot be silently collapsed to
 *    "No compatible tracks found." — the WS-I4 breach in a new form.
 *
 * Located by signature, not line number, per this project's census discipline
 * (see [DsdLaneAuthRejectedCopyWiringSourceGrepTest]) — the pin survives line
 * drift.
 */
class QueueEventBridgeAuthCopyWiringSourceGrepTest {

    /**
     * The two lawful sink identities for the diagnostic [displayMessage]
     * accessor in this file, matched by CALL-TOKEN identity rather than bare
     * substring. A line carrying `.displayMessage()` is lawful only if:
     *  - it makes a genuine `Log.`/`VoxLog.` CALL — a `Log`/`VoxLog` identifier
     *    at a token boundary, a member call, and an opening paren. Diagnostic
     *    log statements never reach user copy. This deliberately does NOT admit
     *    an identifier that merely ENDS in `...Log` immediately before
     *    `.displayMessage()` (e.g. `parseFailureLog.displayMessage()`): that is
     *    a diagnostic accessor sourced off a badly-named variable into a
     *    user-facing sink, the very WS-I4 breach this pin exists to catch — the
     *    former bare-substring check (`line.contains("Log.")`) silently passed
     *    it because `"Log."` occurs INSIDE `parseFailureLog.` (cure-wave-7 Juris
     *    counterexample).
     *  - OR it is a `throw IllegalStateException(` at the trimmed statement
     *    start — a DSD→PCM prewarm throw, consumed by `PrewarmController` as a
     *    cold-start trigger only, never surfaced. Anchored at statement start,
     *    not a bare substring anywhere on the line.
     */
    private val lawfulLogCallRegex = Regex("""(?<![A-Za-z0-9_.])(?:Vox)?Log\.[a-z]\w*\s*\(""")
    private val prewarmThrowStatementPrefix = "throw IllegalStateException("

    private fun isLawfulDisplayMessageLine(line: String): Boolean =
        lawfulLogCallRegex.containsMatchIn(line) ||
            line.trimStart().startsWith(prewarmThrowStatementPrefix)

    @Test
    fun `no user-facing dispatch sink in QueueEventBridge sources an auth reason's displayMessage`() {
        val src = stripCommentLines(readSource("engine/queue/QueueEventBridge.kt"))

        var displayMessageLineCount = 0
        src.lineSequence().forEach { line ->
            if (line.contains(".displayMessage()")) {
                displayMessageLineCount++
                val onLawfulSink = isLawfulDisplayMessageLine(line)
                assertTrue(
                    "a line sources .displayMessage() outside the two lawful sink identities " +
                        "(a genuine `Log.`/`VoxLog.` CALL, or a DSD→PCM prewarm `throw " +
                        "IllegalStateException(` at statement start). displayMessage() is the diagnostic-only " +
                        "accessor; sourcing it into a user-facing dispatch sink (`detail =`, " +
                        "`addCoordinatorError(`, `addError(`, or the halt formatter) collapses " +
                        "an auth fact to generic copy — the exact WS-I4 breach this rite guards. " +
                        "Offending line: $line",
                    onLawfulSink,
                )
            }
        }

        assertTrue(
            "expected at least one .displayMessage() occurrence in QueueEventBridge.kt (the " +
                "lawful diagnostic-log and prewarm-throw uses) -- if this is zero, the fixture " +
                "or file structure changed and this pin's exclusion set needs re-verifying",
            displayMessageLineCount > 0,
        )
    }

    /**
     * The reason-derived user-facing sinks in this file, located by signature.
     * Each must source `.userVisibleCopy()` (the teaching accessor). Kept as a
     * floor alongside the hand-list-free negative scan above: the negative scan
     * catches an UNNAMED regression (a new sink sourcing the diagnostic
     * accessor); this floor catches the door being DELETED or its accessor
     * swapped for a non-copy value — both kept deliberately (belt-and-suspenders).
     */
    private val expectedUserVisibleCopySinks = listOf(
        "detail = dsdParseFailure.userVisibleCopy()",
        "detail = buildFailure.userVisibleCopy()",
        "detail = probeResult.reason.userVisibleCopy()",
    )

    /**
     * The terminal-recital auth constant reference (G3 terminal-recital ruling,
     * Regent 2026-09-13; Logis P0 cure). The `rejectionLadderHaltMessage` auth
     * branch emits the SHARED constant `TERMINAL_AUTH_HALT_RECAP` (defined in
     * `ProbeFailureReason.kt`, keyed by `PlaybackCoordinator.humanizeRawError`'s
     * auth-prefix arm) instead of a fourth `userVisibleCopy()` recitation OR a
     * bare inline literal — it is NOT in [expectedUserVisibleCopySinks] because it
     * no longer sources the teaching accessor. Pinned by CONSTANT NAME (not the
     * literal, which now lives at the constant's single definition site) so the
     * door cannot be silently collapsed to the generic-only halt, and so the
     * emitter cannot drift from the classifier that recognizes the same constant
     * (the WS-I4 breach in a new form — a terse literal no arm classifies).
     */
    private val terminalAuthRecapConstantRef = "TERMINAL_AUTH_HALT_RECAP"

    @Test
    fun `every reason-copy user-facing sink in QueueEventBridge sources userVisibleCopy, never displayMessage`() {
        val src = stripCommentLines(readSource("engine/queue/QueueEventBridge.kt"))

        for (sink in expectedUserVisibleCopySinks) {
            assertTrue(
                "expected the reason-copy user-facing sink '$sink' in QueueEventBridge.kt -- " +
                    "WS-I4 requires every auth-fact door to surface the teaching copy " +
                    "(.userVisibleCopy()). If this is missing, a door was deleted, renamed, or " +
                    "its accessor swapped -- re-verify the auth-dispatch lane by signature.",
                src.contains(sink),
            )
            val diagnosticVariant = sink.replace("userVisibleCopy()", "displayMessage()")
            assertFalse(
                "the sink '$sink' must NOT appear in its diagnostic-accessor form " +
                    "('$diagnosticVariant') -- sourcing displayMessage() here collapses the auth " +
                    "fact to the generic 'Playback error [E07]' bubble, the WS-I4 breach this " +
                    "rite cures",
                src.contains(diagnosticVariant),
            )
        }
    }

    @Test
    fun `the rejection-ladder terminal halt emits the shared auth-recap constant, not the generic-only halt`() {
        val src = stripCommentLines(readSource("engine/queue/QueueEventBridge.kt"))
        // Scope the check to the rejectionLadderHaltMessage function BODY, not the
        // whole file (Logis cure-wave-8 P2): a whole-file `contains` is trivially
        // satisfied by the `import ...TERMINAL_AUTH_HALT_RECAP` line alone, so if
        // the emitter body were ever reverted to an inline literal while the
        // now-unused import lingered (Kotlin only WARNS on unused imports, never
        // errors), this pin would stay falsely green despite the exact WS-I4 breach
        // its failure message describes. Body-scoped over the comment-stripped
        // source (the constant's only lawful non-import, non-comment appearance is
        // the emitter's return expression), it now fails on that revert as claimed.
        val emitterBody = functionBodyRegion(src, "rejectionLadderHaltMessage")

        assertTrue(
            "expected the shared terminal auth-recap constant '$terminalAuthRecapConstantRef' in " +
                "the rejectionLadderHaltMessage function body -- since the G3 terminal-recital " +
                "ruling (Regent 2026-09-13) its auth branch RETURNS this constant (keyed by " +
                "PlaybackCoordinator.humanizeRawError's auth-prefix arm so it classifies as an " +
                "auth fact, not the generic 'Playback error [E07]'). If this is missing, the auth " +
                "branch was deleted, replaced with a bare literal no classifier arm recognizes, or " +
                "collapsed to the generic-only halt ('No compatible tracks found.') -- a WS-I4 " +
                "breach in a new form. Body of rejectionLadderHaltMessage:\n$emitterBody",
            emitterBody.contains(terminalAuthRecapConstantRef),
        )
    }

    // -----------------------------------------------------------------------
    // Shared extraction helpers (mirrors the project's SourceGrepTest idiom —
    // see SessionCreationDispatcherAuthCopyWiringSourceGrepTest and
    // DsdLaneAuthRejectedCopyWiringSourceGrepTest). Sink identity here is
    // line-scoped (the copy accessor sits on the sink's own line), so a
    // brace/paren-balanced span is deliberately NOT used: this file's auth
    // sites are interleaved with lawful displayMessage() logs and prewarm
    // throws, and a span scan would false-positive on those.
    // -----------------------------------------------------------------------

    /**
     * The line span of an expression- or block-bodied top-level function, from
     * its `fun <name>(` declaration line through the first column-0 `}` that
     * closes it. Deliberately simple (this file's functions are top-level, so
     * their closing brace sits at column 0 and no earlier column-0 `}` occurs
     * inside the body — the `} else {` continuation line is not a bare `}`), and
     * intended to run over comment-stripped source so only genuine code tokens in
     * the body count, not comment mentions of a constant. Used to scope a census
     * check to a function body rather than the whole file (see the terminal-recap
     * constant check above).
     */
    private fun functionBodyRegion(src: String, functionName: String): String {
        val lines = src.lines()
        val start = lines.indexOfFirst { it.contains("fun $functionName(") }
        check(start >= 0) { "declaration `fun $functionName(` not found in source" }
        val end = ((start + 1) until lines.size).firstOrNull { lines[it] == "}" }
            ?: error("closing brace for `fun $functionName(` not found in source")
        return lines.subList(start, end + 1).joinToString("\n")
    }

    private fun stripCommentLines(text: String): String =
        text.lineSequence().joinToString("\n") { line ->
            val trimmed = line.trimStart()
            if (trimmed.startsWith("*") || trimmed.startsWith("//")) "" else line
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
