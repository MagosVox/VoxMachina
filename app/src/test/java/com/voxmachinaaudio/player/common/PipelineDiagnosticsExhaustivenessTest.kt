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

package com.voxmachinaaudio.player.common

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Crusade of the Wayward Rite §V.3 — `PipelineDiagnostics` exhaustiveness enforcement.
 *
 * Asserts that every concrete [PipelineDiagnostics] subtype known to this test has a
 * corresponding `is <TypeName>` handling branch in the `PipelineCard` dispatcher in
 * `RenderPipelineCard.kt`. This substitutes for compiler-enforced exhaustiveness, which
 * is unavailable because [PipelineDiagnostics] is a plain marker interface (not sealed —
 * Kotlin 2.2 cross-package sealed constraint prevents placing concrete subtypes in
 * separate packages from the parent per campaign §III.A segregation invariants).
 *
 * ## Coverage contract
 *
 * The [KNOWN_SUBTYPES] set is the authoritative registry. When a new concrete subtype of
 * [PipelineDiagnostics] is added (a campaign-level decision), two things MUST happen:
 * 1. Add the simple class name to [KNOWN_SUBTYPES] below.
 * 2. Add an `is <TypeName> ->` branch in the `PipelineCard` dispatcher (`RenderPipelineCard.kt`).
 *
 * The test then verifies that the dispatcher file contains the required branch.
 *
 * **Source root resolution:** Gradle `:app` subproject sets JVM cwd to `app/` during
 * unit-test execution. A repo-root fallback is provided for IDE "Run all tests" invocations.
 *
 * **CI contract:** zero Android framework, pure JVM file I/O. MUST pass before §V.3 gate close.
 *
 * Wayward Rite §V.3 — Gate 2/2.
 */
class PipelineDiagnosticsExhaustivenessTest {

    /**
     * Registry of all known concrete [PipelineDiagnostics] subtypes.
     *
     * Update this set when a new subtype is added — adding a new subtype without
     * updating this registry AND adding the dispatcher branch will cause the sibling
     * [allKnownSubtypesHaveUiBranch] test to fail.
     *
     * Current subtypes (Wayward Rite §V.3):
     * - [PlaybackDiagnostics] — USB/engine path
     * - [HereticalDiagnostics] — AudioTrack/BT path
     */
    private val KNOWN_SUBTYPES: Set<String> = setOf(
        "PlaybackDiagnostics",
        "HereticalDiagnostics",
    )

    // ── Source root resolution ────────────────────────────────────────────────────────

    private fun resolveSourceRoot(): File {
        val candidates = listOf(
            // Typical: JVM cwd is app/ (Gradle `:app` subproject)
            File("src/main/java/com/voxmachinaaudio/player"),
            // Fallback: JVM cwd is repo root
            File("app/src/main/java/com/voxmachinaaudio/player"),
        )
        return candidates.firstOrNull { it.isDirectory }
            ?: error(
                "Source root not found at any candidate path " +
                    "(JVM cwd = ${File(".").absolutePath}). " +
                    "Candidates tried:\n" +
                    candidates.joinToString("\n") { "  ${it.path} → absolute: ${it.absolutePath}" },
            )
    }

    // ── Dispatcher branch scan ────────────────────────────────────────────────────────

    /**
     * Reads `RenderPipelineCard.kt` and returns the set of type names that appear in
     * `is <TypeName>` branches inside the `PipelineCard` dispatcher function.
     *
     * Match pattern: any line containing `is <Word> ->` inside the function body.
     * The scan is deliberately broad (not restricted to the `when` block) to avoid
     * fragility if formatting changes.
     */
    private fun findHandledBranches(sourceRoot: File): Set<String> {
        val dispatcherFile = sourceRoot
            .walkTopDown()
            .firstOrNull { it.name == "RenderPipelineCard.kt" }
            ?: error(
                "RenderPipelineCard.kt not found under source root ${sourceRoot.absolutePath}. " +
                    "Verify the file exists or adjust the test's file-name search.",
            )

        val handled = mutableSetOf<String>()
        var insidePipelineCard = false
        var braceDepth = 0

        dispatcherFile.readLines().forEach { line ->
            if (!insidePipelineCard && line.contains("fun PipelineCard(")) {
                insidePipelineCard = true
                braceDepth = 0
            }
            if (insidePipelineCard) {
                braceDepth += line.count { it == '{' } - line.count { it == '}' }
                // Match "is FooBar ->" anywhere in the line
                val match = Regex("""\bis\s+(\w+)\s*->""").find(line)
                if (match != null) {
                    handled.add(match.groupValues[1])
                }
                // Exit when we've exited the PipelineCard function body
                if (braceDepth <= 0 && line.trimStart().startsWith("}")) {
                    insidePipelineCard = false
                }
            }
        }
        return handled
    }

    // ── Tests ─────────────────────────────────────────────────────────────────────────

    /**
     * Every type in [KNOWN_SUBTYPES] must have an `is <TypeName>` branch in the
     * `PipelineCard` dispatcher in `RenderPipelineCard.kt`.
     *
     * Failure means either:
     * (a) a type was added to [KNOWN_SUBTYPES] but the dispatcher branch was not added, or
     * (b) the dispatcher branch was removed/renamed without updating the registry.
     */
    @Test
    fun allKnownSubtypesHaveUiBranch() {
        val sourceRoot = resolveSourceRoot()
        val handled = findHandledBranches(sourceRoot)
        val unhandled = KNOWN_SUBTYPES - handled

        assertTrue(
            "PipelineDiagnostics subtypes in KNOWN_SUBTYPES that lack a dispatch branch " +
                "in PipelineCard (RenderPipelineCard.kt): $unhandled. " +
                "All handled branches found: $handled. " +
                "Add 'is <TypeName> ->' entries to the PipelineCard 'when (diag)' block.",
            unhandled.isEmpty(),
        )
    }

    /**
     * Sanity guard: the dispatcher scan finds at least the two V.3 branches.
     * A zero-result scan indicates the file structure changed and the test needs updating.
     */
    @Test
    fun dispatcherScanFindsKnownBranches() {
        val sourceRoot = resolveSourceRoot()
        val handled = findHandledBranches(sourceRoot)

        assertTrue(
            "Dispatcher scan found no 'is <TypeName>' branches in PipelineCard. " +
                "Expected at least 'is HereticalDiagnostics' and 'is PlaybackDiagnostics'. " +
                "Check the 'fun PipelineCard(' match in the test or verify " +
                "RenderPipelineCard.kt has not been renamed.",
            handled.containsAll(setOf("HereticalDiagnostics", "PlaybackDiagnostics")),
        )
    }
}
