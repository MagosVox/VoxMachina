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

package com.voxmachinaaudio.player.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Rite of the Kept Vow — Gate 1 spec §10: sole-mutator enforcement for
 * [pendingPlayIntent] and [engine.setVowHeld].
 *
 * ### TA1 — What this test covers
 * Scans the source text of `PlaybackService.kt` and asserts that every occurrence of:
 *  - `pendingPlayIntent.set(`
 *  - `pendingPlayIntent.compareAndSet(`
 *  - `engine.setVowHeld(`
 * is located inside the `setVow` function body (the sole authorized mutator), or is
 * the field declaration itself (which is not a mutation call and will not match the
 * call-site patterns above).
 *
 * Also asserts that no evasion patterns exist anywhere in the file:
 *  - Method references (`pendingPlayIntent::set`, `pendingPlayIntent::compareAndSet`,
 *    `engine::setVowHeld`) that would bypass the dot-call grep patterns above.
 *  - Aliasing assignments (`val x = pendingPlayIntent`, `val x = engine.setVowHeld`)
 *    that would allow indirect mutation outside [setVow] without matching the grep.
 *    The canonical field declaration line is excluded from the aliasing check.
 *
 * The scan uses an enclosing-function heuristic (walk backwards from the matching line
 * to the nearest `fun X(` declaration) — the same approach used by
 * [com.voxmachinaaudio.player.doctrine.AddSongsAcceptanceGrepTest].
 *
 * ### TA2 — User-observable behavior protected
 * "The held-vow glow state ([engine.vowHeld]) never diverges from [pendingPlayIntent]
 * due to a stray direct write. Every state transition (set, clear, CAS) is paired
 * atomically via [setVow], which writes both fields with the correct generation bump
 * and TTL launch. A direct write outside [setVow] would orphan one side of the pair,
 * causing the UI to show a vow-held glow for a session that is not actually pending,
 * or to show no glow for a press the engine is still holding."
 *
 * ### TA3 — Semantics preserved
 * The sole-mutator invariant declared in Rite of the Kept Vow §10:
 * "All mutations route through [setVow] — direct writes are forbidden."
 * This test ensures future code additions cannot silently bypass [setVow] without
 * triggering a CI failure — including indirect evasion via method references or aliasing.
 */
class KeptVowSoleMutatorTest {

    private val projectRoot: File by lazy {
        // System.getProperty("user.dir") is the module root (app/) on JVM tests.
        File(System.getProperty("user.dir") ?: ".").parentFile ?: File(".")
    }

    /**
     * Walk backwards from [lineIdx] in [lines] to find the enclosing `fun X(...)` name.
     * Cheap heuristic — sufficient for a sole-mutator grep gate.
     */
    private fun enclosingFunctionName(lines: List<String>, lineIdx: Int): String {
        for (i in lineIdx downTo 0) {
            val m = Regex("""\bfun\s+(\w+)\s*[(<]""").find(lines[i])
            if (m != null) return m.groupValues[1]
        }
        return "<unknown>"
    }

    @Test
    fun `all pendingPlayIntent and engine setVowHeld mutations are inside setVow`() {
        val serviceFile = File(
            projectRoot,
            "app/src/main/java/com/voxmachinaaudio/player/service/PlaybackService.kt",
        )
        assertTrue(
            "PlaybackService.kt must exist at the expected path for the sole-mutator scan",
            serviceFile.isFile,
        )

        val lines = serviceFile.readLines()

        // Patterns that match call sites (not the field declaration — declarations use
        // `= java.util.concurrent.atomic.AtomicBoolean(...)`, not `.set(` or `.compareAndSet(`).
        val callSitePatterns = listOf(
            Regex("""pendingPlayIntent\.set\("""),
            Regex("""pendingPlayIntent\.compareAndSet\("""),
            Regex("""engine\.setVowHeld\("""),
        )

        val violations = mutableListOf<String>()

        lines.forEachIndexed { idx, line ->
            for (pattern in callSitePatterns) {
                if (pattern.containsMatchIn(line)) {
                    val enclosing = enclosingFunctionName(lines, idx)
                    if (enclosing != AUTHORIZED_MUTATOR) {
                        violations += "line ${idx + 1} (in '$enclosing'): ${line.trim()}"
                    }
                }
            }
        }

        assertEquals(
            "TA1/TA3: All pendingPlayIntent.set / pendingPlayIntent.compareAndSet / " +
                "engine.setVowHeld call sites must be inside '$AUTHORIZED_MUTATOR'. " +
                "Direct writes outside the sole mutator violate Rite of the Kept Vow §10 " +
                "and break the paired-write invariant (pendingPlayIntent + engine.setVowHeld " +
                "+ generation bump + TTL). Violations:\n" +
                violations.joinToString("\n"),
            emptyList<String>(),
            violations,
        )
    }

    @Test
    fun `no method-reference evasion of pendingPlayIntent or setVowHeld`() {
        val serviceFile = File(
            projectRoot,
            "app/src/main/java/com/voxmachinaaudio/player/service/PlaybackService.kt",
        )
        assertTrue(
            "PlaybackService.kt must exist at the expected path for the evasion-pattern scan",
            serviceFile.isFile,
        )

        val lines = serviceFile.readLines()

        // Method-reference syntax bypasses the dot-call patterns in the primary test.
        // e.g. `pendingPlayIntent::set`, `engine::setVowHeld` passed as lambdas.
        val methodRefPatterns = listOf(
            Regex("""pendingPlayIntent\s*::\s*(set|compareAndSet)""") to
                "pendingPlayIntent method-reference (::set / ::compareAndSet)",
            Regex("""engine\s*::\s*setVowHeld""") to
                "engine::setVowHeld method-reference",
        )

        val violations = mutableListOf<String>()
        lines.forEachIndexed { idx, line ->
            for ((pattern, label) in methodRefPatterns) {
                if (pattern.containsMatchIn(line)) {
                    violations += "line ${idx + 1} — evasion via $label: ${line.trim()}"
                }
            }
        }

        assertEquals(
            "TA1/TA3: Method-reference evasion patterns must not appear in PlaybackService.kt. " +
                "Such references bypass the dot-call sole-mutator grep and would allow " +
                "indirect mutation of pendingPlayIntent or engine.setVowHeld outside setVow. " +
                "Violations:\n" + violations.joinToString("\n"),
            emptyList<String>(),
            violations,
        )
    }

    @Test
    fun `no aliasing assignment of pendingPlayIntent or engine setVowHeld`() {
        val serviceFile = File(
            projectRoot,
            "app/src/main/java/com/voxmachinaaudio/player/service/PlaybackService.kt",
        )
        assertTrue(
            "PlaybackService.kt must exist at the expected path for the aliasing scan",
            serviceFile.isFile,
        )

        val lines = serviceFile.readLines()

        // Aliasing patterns: `val x = pendingPlayIntent` (bare reference, not followed by
        // a word character or `.`) or `val x = engine.setVowHeld` allow a local alias that,
        // when mutated via the alias, evades the grep patterns.
        //
        // The negative lookahead `(?![A-Za-z0-9_.])` serves two purposes:
        //   1. Excludes `pendingPlayIntentGeneration` — a sibling field whose name starts with
        //      the same prefix; the `G` suffix is caught by the `[A-Za-z0-9_]` class.
        //   2. Excludes member-access reads like `pendingPlayIntent.get()` — the `.` suffix
        //      is caught by the `.` in the character class.
        //
        // A true bare alias (`val ref = pendingPlayIntent`) ends at a word boundary
        // and is followed by whitespace, newline, or closing punctuation — none of which
        // appear in the negative lookahead class — so it is correctly flagged.
        //
        // The field declaration itself (`private val pendingPlayIntent = AtomicBoolean(...)`)
        // assigns from a constructor call, not from the field name, and will not match.
        val aliasingPatterns = listOf(
            Regex("""val\s+\w+\s*=\s*pendingPlayIntent(?![A-Za-z0-9_.])""") to
                "val alias of pendingPlayIntent (bare reference — not a member access or sibling field)",
            Regex("""val\s+\w+\s*=\s*engine\.setVowHeld(?!\s*\()""") to
                "val alias of engine.setVowHeld (reference, not a call)",
        )

        val violations = mutableListOf<String>()
        lines.forEachIndexed { idx, line ->
            for ((pattern, label) in aliasingPatterns) {
                if (pattern.containsMatchIn(line)) {
                    violations += "line ${idx + 1} — $label: ${line.trim()}"
                }
            }
        }

        assertEquals(
            "TA1/TA3: Aliasing assignments of pendingPlayIntent or engine.setVowHeld must not " +
                "appear in PlaybackService.kt. A local alias would allow mutation outside setVow " +
                "without triggering the dot-call sole-mutator grep, breaking the paired-write " +
                "invariant (pendingPlayIntent + engine.setVowHeld + generation bump + TTL). " +
                "Violations:\n" + violations.joinToString("\n"),
            emptyList<String>(),
            violations,
        )
    }

    companion object {
        /** The only function authorized to mutate pendingPlayIntent and engine.setVowHeld. */
        private const val AUTHORIZED_MUTATOR = "setVow"
    }
}
