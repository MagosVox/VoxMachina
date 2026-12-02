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

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Source-grep census pin — Rite of the Walked Seam, Gate 3, cure-wave-5
 * (P1, Scrutator + Magos Juris: the gap that let the cure-wave-1..4 door
 * migration miss a sibling dispatch door for four straight cure waves).
 *
 * The DSD cold-start door in [SessionCreationDispatcher] — the
 * `when (networkOpenOutcome) { ... }` block that classifies a
 * [com.voxmachinaaudio.player.network.stream.StreamOpenOutcome] into a
 * typed [com.voxmachinaaudio.player.engine.workflow.ProbeFailureReason]
 * and dispatches `publishTerminal` — carries three auth-fact arms per
 * [com.voxmachinaaudio.player.engine.workflow.isAuthRejectionFact]'s own
 * cohort: `AuthRequired` (first-contact 401, no credential resolved),
 * `Failed` (an `httpCode == 401`/`403` NetworkOpenFailed is an auth fact too,
 * per that cohort), and `AuthRejected` (a credential presented and refused
 * after one refresh-and-retry — the WS-I4 ratified lock's namesake case).
 *
 * WS-I4 (ratified, universal, no call-chain qualifier): an enrolled-server
 * auth rejection reaches the listener AS AN AUTH FACT — never as "connection
 * lost," a raw diagnostic string, or a false generic halt. [displayMessage]
 * is the DIAGNOSTIC accessor; only [userVisibleCopy] renders the teaching
 * copy [com.voxmachinaaudio.player.engine.coordinator.PlaybackCoordinator.humanizeRawError]'s
 * auth prefix rule recognizes. Before cure-wave-5 the `AuthRequired` arm (and,
 * fragile-but-then-unreachable, the `Failed` arm) dispatched `.displayMessage()`
 * — an auth fact silently collapsing to the generic "Playback error [E07]"
 * bubble, exactly the harm WS-I4 forbids. This pin locates the door and its
 * three auth-fact arms by CONTENT (brace-balanced extraction), never by line
 * number, so a future edit that moves the door intact still gets checked — and
 * a future revert of any arm back to `.displayMessage()` goes RED here. Because
 * the door-open literal is shared by a sibling `when (networkOpenOutcome)` block
 * (the integer-session background attempt), the cold-start door is selected by a
 * signature unique to it (its `publishTerminal(ctx.launch, SessionOutcome.ERROR,
 * ...)` dispatch), and the pin fails loudly if that ever resolves ambiguously —
 * see [coldStartDoorSignature] / [locateColdStartDoorBody] (cure-wave-8).
 *
 * **cure-wave-6 (P1, Scrutator + Magos Reductor):** this class carries TWO
 * complementary methods, both kept deliberately (belt-and-suspenders) — neither
 * replaces the other:
 *  - the hand-listed [authFactArmMarkers] test above catches a missing POSITIVE
 *    binding: each named auth-fact arm must dispatch
 *    `publishTerminal(..., reason.userVisibleCopy())`. It asserts the wiring is
 *    present and correct on each arm this rite knows by name.
 *  - the structural test [`every publishTerminal call on this door binds
 *    userVisibleCopy, never displayMessage`] below catches an UNNAMED
 *    regression: it scans the WHOLE door body — hand-list-free — so a FOURTH
 *    arm added under any name that wires `publishTerminal` to
 *    `.displayMessage()` trips it without anyone remembering to enumerate it.
 *
 * The guarantee here is scoped to THIS door (the DSD cold-start `when` block in
 * `SessionCreationDispatcher.kt`). The sibling auth-dispatch doors in
 * `QueueEventBridge.kt` carry their own structural companion —
 * [com.voxmachinaaudio.player.engine.queue.QueueEventBridgeAuthCopyWiringSourceGrepTest]
 * — and the two DSD-lane `detail =` doors there are pinned by
 * [com.voxmachinaaudio.player.engine.queue.DsdLaneAuthRejectedCopyWiringSourceGrepTest].
 * Those three source-grep pins together form the census set over the G3
 * recurrence CLASS.
 */
class SessionCreationDispatcherAuthCopyWiringSourceGrepTest {

    private val doorOpenMarker = "val networkStream = when (networkOpenOutcome) {"

    /**
     * cure-wave-8 (Logis P2): the [doorOpenMarker] literal is NOT unique in
     * `SessionCreationDispatcher.kt` — the identical
     * `val networkStream = when (networkOpenOutcome) {` opens a sibling
     * integer-session background-attempt block as well. `indexOf` returns the
     * FIRST occurrence, which is the correct cold-start door today, but a future
     * reorder could silently point the scan at the wrong block and pass
     * vacuously while the real door drifts unguarded. The cold-start door is
     * therefore located by a signature UNIQUE to it: it dispatches its terminal
     * auth outcomes through `publishTerminal(ctx.launch, SessionOutcome.ERROR,
     * ...)`, whereas the integer-session sibling dispatches nothing user-facing
     * (it only logs and returns `IntegerAssembly.NotPossible`). See
     * [locateColdStartDoorBody], which fails loudly if the marker ever resolves
     * to zero or to more than one signature-bearing block rather than guarding
     * the wrong door.
     */
    private val coldStartDoorSignature = "publishTerminal(ctx.launch, SessionOutcome.ERROR,"

    private val authFactArmMarkers = listOf(
        "StreamOpenOutcome.AuthRequired -> {",
        "StreamOpenOutcome.Failed -> {",
        "StreamOpenOutcome.AuthRejected -> {",
    )

    @Test
    fun `DSD cold-start door's three auth-fact arms bind publishTerminal to reason userVisibleCopy, never displayMessage`() {
        val src = readSource("engine/session/SessionCreationDispatcher.kt")

        val doorBody = locateColdStartDoorBody(src)

        for (armMarker in authFactArmMarkers) {
            val armIdx = doorBody.indexOf(armMarker)
            require(armIdx >= 0) {
                "auth-fact arm marker '$armMarker' not found inside the DSD cold-start door -- " +
                    "has this arm been removed or renamed?"
            }
            val armBraceIdx = armIdx + armMarker.length - 1
            val armBody = braceBalancedWindow(doorBody, armBraceIdx)
            val strippedArmBody = stripCommentLines(armBody)

            assertTrue(
                "$armMarker must dispatch 'publishTerminal(ctx.launch, SessionOutcome.ERROR, " +
                    "reason.userVisibleCopy())' -- WS-I4 requires every auth-fact arm on this " +
                    "door to surface the teaching copy, never a raw diagnostic string",
                strippedArmBody.contains("publishTerminal(ctx.launch, SessionOutcome.ERROR, reason.userVisibleCopy())"),
            )
            assertFalse(
                "$armMarker must NOT dispatch 'reason.displayMessage()' to publishTerminal -- " +
                    "that accessor is diagnostic-only (see displayMessage's own KDoc) and its " +
                    "auth-fact strings are not recognized by PlaybackCoordinator.humanizeRawError's " +
                    "auth prefix rule, collapsing the auth fact to the generic 'Playback error [E07]' " +
                    "bubble -- the exact WS-I4 breach this wave cures",
                Regex("""publishTerminal\([^)]*reason\.displayMessage\(\)""").containsMatchIn(strippedArmBody),
            )
        }
    }

    /**
     * cure-wave-6 (P1): the hand-list-free half. Alongside — not in place of —
     * the named-arm test above, this scans the ENTIRE DSD cold-start door body
     * for two facts that together are name-agnostic, so an UNNAMED future arm
     * cannot escape the guard:
     *
     * 1. Every `publishTerminal(...)` call's argument list, once brace/paren-
     *    balanced-extracted, must NOT contain `.displayMessage()` anywhere
     *    inside it — no arm, present or future, may dispatch the diagnostic
     *    accessor to `publishTerminal`.
     * 2. Every line in the door body that DOES contain `.displayMessage()`
     *    must be a `Log.*` line — [displayMessage] is diagnostic-only and its
     *    sole lawful use on this door is inside a log statement.
     *
     * A future arm added to this door under any name that wires
     * `publishTerminal(..., reason.displayMessage())` fails fact (1). A
     * future arm that reads `reason.displayMessage()` outside a `Log.*` call
     * (e.g. into a variable later passed to `publishTerminal`) fails fact (2)
     * as a earlier-warning signal even before (1) would catch the eventual
     * `publishTerminal` wiring.
     */
    @Test
    fun `every publishTerminal call on this door binds userVisibleCopy, never displayMessage`() {
        val src = readSource("engine/session/SessionCreationDispatcher.kt")

        val doorBody = stripCommentLines(locateColdStartDoorBody(src))

        // Fact 1: every publishTerminal(...) call's balanced argument list is
        // free of .displayMessage().
        var scanFrom = 0
        var publishTerminalCallCount = 0
        while (true) {
            val callIdx = doorBody.indexOf("publishTerminal(", scanFrom)
            if (callIdx < 0) break
            val openParenIdx = callIdx + "publishTerminal".length
            val callText = parenBalancedWindow(doorBody, openParenIdx)
            publishTerminalCallCount++
            assertFalse(
                "publishTerminal call #$publishTerminalCallCount on the DSD cold-start door " +
                    "(starting at door-relative index $callIdx) dispatches .displayMessage() -- " +
                    "WS-I4 requires every auth-fact arm to surface .userVisibleCopy(), never the " +
                    "diagnostic-only accessor. Call text: $callText",
                callText.contains(".displayMessage()"),
            )
            scanFrom = callIdx + 1 // advance past this call's start so the next indexOf finds the next call
        }
        assertTrue(
            "expected at least one publishTerminal(...) call inside the DSD cold-start door " +
                "-- fixture broken, or the door no longer dispatches terminal outcomes here",
            publishTerminalCallCount > 0,
        )

        // Fact 2: every .displayMessage() occurrence in the door body lives on a Log.* line.
        doorBody.lineSequence().forEach { line ->
            if (line.contains(".displayMessage()")) {
                assertTrue(
                    "line contains .displayMessage() outside a Log.* call -- displayMessage is " +
                        "diagnostic-only; its sole lawful use on this door is inside a log " +
                        "statement. Offending line: $line",
                    line.contains("Log."),
                )
            }
        }
    }

    // -----------------------------------------------------------------------
    // Shared extraction helpers (mirrors the project's SourceGrepTest idiom —
    // see SessionSetCurUnconditionalSourceGrepTest in this same package)
    // -----------------------------------------------------------------------

    /**
     * Locates the DSD cold-start door body by [coldStartDoorSignature], not by
     * the shared [doorOpenMarker] literal (which also opens the integer-session
     * background-attempt block). Every occurrence of the marker is
     * brace-balanced-extracted and kept only if its body carries the cold-start
     * signature. Fails LOUDLY — rather than passing vacuously — if the marker
     * resolves to zero signature-bearing blocks (door renamed/restructured, or
     * its terminal dispatch changed) or to more than one (the signature is no
     * longer unique and the pin can no longer identify the correct door).
     */
    private fun locateColdStartDoorBody(src: String): String {
        val matches = mutableListOf<String>()
        var scanFrom = 0
        var markerOccurrences = 0
        while (true) {
            val markerIdx = src.indexOf(doorOpenMarker, scanFrom)
            if (markerIdx < 0) break
            markerOccurrences++
            val braceIdx = markerIdx + doorOpenMarker.length - 1
            val body = braceBalancedWindow(src, braceIdx)
            if (stripCommentLines(body).contains(coldStartDoorSignature)) {
                matches.add(body)
            }
            scanFrom = markerIdx + 1
        }
        require(markerOccurrences > 0) {
            "DSD cold-start door marker '$doorOpenMarker' not found in SessionCreationDispatcher.kt " +
                "-- has the door been renamed or restructured?"
        }
        require(matches.size == 1) {
            "expected exactly ONE `$doorOpenMarker` block carrying the cold-start signature " +
                "'$coldStartDoorSignature', but found ${matches.size} of $markerOccurrences marker " +
                "occurrence(s). That literal is shared by the sibling integer-session " +
                "`when (networkOpenOutcome)` block, so this pin locates the cold-start door by the " +
                "signature unique to it. ${matches.size} matches means the door can no longer be " +
                "uniquely identified -- re-anchor this pin rather than let it guard the wrong block " +
                "(or pass vacuously)."
        }
        return matches.single()
    }

    /** Extracts the paren-balanced call text starting at the given `(` index (inclusive). */
    private fun parenBalancedWindow(src: String, openParenIndex: Int): String {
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
