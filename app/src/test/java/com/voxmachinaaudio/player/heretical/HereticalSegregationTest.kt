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

package com.voxmachinaaudio.player.heretical

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Structural segregation enforcement — heretical/engine boundaries + bt/ sacred-clean lock.
 *
 * Reads the Kotlin **source files** directly (not compiled classes) and asserts the segregation
 * invariants mandated by campaign §III.A, §III.D, and Wired Petition Invariant II:
 *
 * 1. No file under `heretical/` contains `import com.voxmachinaaudio.player.engine.` .
 * 2. No file under `heretical/` contains `import com.voxmachinaaudio.player.audio.` .
 * 3. No file under `engine/` contains `import com.voxmachinaaudio.player.heretical.` .
 * 4. No file under `heretical/` contains an inline FQN `...engine.` outside comments.
 * 5. No file under `heretical/` contains an inline FQN `...audio.` outside comments.
 * 6. No file under `bt/` contains `import com.voxmachinaaudio.player.engine.` .
 * 7. No file under `bt/` contains `import com.voxmachinaaudio.player.audio.` .
 * 8. No file under `bt/` contains an inline FQN `...engine.` outside comments.
 * 9. No file under `bt/` contains an inline FQN `...audio.` outside comments.
 *
 * Rules 6–9 enforce Wired Petition Invariant II (hermeticity absolute): the wired flow threads
 * through `bt/` (`BtRouteRepository.wiredConnected`, `BtRoutePreferences.saveWiredRoute`).
 * `bt/` is sacred-clean today; this widens the enforcement scope to lock it in.
 *
 * **Allowlist (per campaign §III.A):** `common/`, `heretical/` itself, `bt/` itself, and
 * external libraries (`kotlin.*`, `kotlinx.*`, `android.*`, `androidx.*`). Only the patterns
 * above are enforced — the allowlist is implicit.
 *
 * **Source root resolution:** the Gradle `:app` subproject sets the JVM working directory
 * to `app/` during unit-test execution. The relative path
 * `src/main/java/com/voxmachinaaudio/player` therefore resolves from the `app/` root.
 * A fallback to `app/src/main/java/com/voxmachinaaudio/player` handles execution from
 * the repository root (e.g., IDE "Run all tests" from the repo root). The test fails loudly
 * with the paths it tried if neither candidate resolves — no silent pass on a missing root.
 *
 * **CI contract:** this test is pure file I/O, zero Android framework, runs on any JVM.
 * It MUST pass before every gate close (Invariant II: `HereticalSegregationTest` GREEN is a
 * hard stop before Veritas even convenes).
 *
 * Origin: Campaign §V.2-D9. Extended: Wired Petition G1.
 */
class HereticalSegregationTest {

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

    /**
     * Walk a named sub-package directory under the resolved source root,
     * returning all `.kt` files found recursively.
     *
     * Fails loudly if the directory does not exist — the test cannot make meaningful
     * assertions about a package that isn't there.
     */
    private fun collectKtFiles(root: File, subPackage: String): List<File> {
        val dir = File(root, subPackage)
        require(dir.isDirectory) {
            "Expected source directory '$subPackage' not found at " +
                dir.absolutePath +
                " (JVM cwd = ${File(".").absolutePath}). " +
                "Verify the source root resolution and that D1a has created the heretical package."
        }
        return dir.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()
    }

    // ── Violation collectors ─────────────────────────────────────────────────────────

    /**
     * Scan [files] for lines matching [pattern] and return a list of human-readable
     * violation strings of the form `"<relative-path>:<lineNo>: <line>"`.
     */
    private fun collectViolations(files: List<File>, pattern: Regex): List<String> {
        val violations = mutableListOf<String>()
        for (file in files) {
            file.useLines { lines ->
                lines.forEachIndexed { index, line ->
                    if (pattern.containsMatchIn(line)) {
                        violations.add("${file.path}:${index + 1}: $line")
                    }
                }
            }
        }
        return violations
    }

    // ── Rule 1: heretical/ must not import engine.* ───────────────────────────────────

    /**
     * Rule 1 — Campaign §III.A invariant:
     *
     * No Kotlin file under `heretical/` may contain an import of
     * `com.voxmachinaaudio.player.engine.*`.
     *
     * The engine is a structurally segregated peer — heretical code must never
     * reach into it at the import level. The ONLY shared Vox surface heretical
     * may import is `common/` (and its own sub-packages).
     */
    @Test
    fun `heretical files must not import engine package`() {
        val root = resolveSourceRoot()
        val hereticalFiles = collectKtFiles(root, "heretical")

        assertTrue(
            "heretical/ source directory must contain at least one .kt file " +
                "(D1a must have run before this test — found 0 files)",
            hereticalFiles.isNotEmpty(),
        )

        val engineImportPattern =
            Regex("""import\s+com\.voxmachinaaudio\.player\.engine\.""")

        val violations = collectViolations(hereticalFiles, engineImportPattern)

        assertTrue(
            buildViolationMessage(
                rule = "Rule 1 — heretical/ must NOT import engine.*",
                rationale = "Campaign §III.A: engine and heretical are structurally segregated peers. " +
                    "Heretical's only Vox import surface is common/ and its own sub-packages.",
                violations = violations,
            ),
            violations.isEmpty(),
        )
    }

    // ── Rule 2: heretical/ must not import audio.* ───────────────────────────────────

    /**
     * Rule 2 — Campaign §III.A + §III.D (complete-segregation ratification, stack #9):
     *
     * No Kotlin file under `heretical/` may contain an import of
     * `com.voxmachinaaudio.player.audio.*`.
     *
     * The audio-processing path (PCM sources, DSD decoders, resampler, headroom/gain,
     * diagnostics publisher) is **copied** into heretical/ under Reading B. Importing
     * from `audio.*` re-introduces the cross-pipeline coupling the ratification rejects.
     */
    @Test
    fun `heretical files must not import audio package`() {
        val root = resolveSourceRoot()
        val hereticalFiles = collectKtFiles(root, "heretical")

        assertTrue(
            "heretical/ source directory must contain at least one .kt file",
            hereticalFiles.isNotEmpty(),
        )

        val audioImportPattern =
            Regex("""import\s+com\.voxmachinaaudio\.player\.audio\.""")

        val violations = collectViolations(hereticalFiles, audioImportPattern)

        assertTrue(
            buildViolationMessage(
                rule = "Rule 2 — heretical/ must NOT import audio.*",
                rationale = "Campaign §III.A (complete-segregation, stack #9): the entire audio-processing " +
                    "path is copied into heretical/. Importing from audio.* re-introduces shared state " +
                    "across pipeline boundaries and defeats Reading B hermeticity.",
                violations = violations,
            ),
            violations.isEmpty(),
        )
    }

    // ── Rule 3: engine/ must not import heretical.* ──────────────────────────────────

    /**
     * Rule 3 — Campaign §III.A + §III.B:
     *
     * No Kotlin file under `engine/` may contain an import of
     * `com.voxmachinaaudio.player.heretical.*`.
     *
     * The engine is behaviorally untouched (campaign §I). It must remain oblivious
     * of the heretical pipeline's existence at the type level. Only `PlaybackService`
     * knows both pipelines — the engine knows neither.
     */
    @Test
    fun `engine files must not import heretical package`() {
        val root = resolveSourceRoot()
        val engineFiles = collectKtFiles(root, "engine")

        assertTrue(
            "engine/ source directory must contain at least one .kt file",
            engineFiles.isNotEmpty(),
        )

        val hereticalImportPattern =
            Regex("""import\s+com\.voxmachinaaudio\.player\.heretical\.""")

        val violations = collectViolations(engineFiles, hereticalImportPattern)

        assertTrue(
            buildViolationMessage(
                rule = "Rule 3 — engine/ must NOT import heretical.*",
                rationale = "Campaign §III.B (architecture): the engine is the structurally untouched " +
                    "USB pipeline peer. It must remain oblivious of heretical at the type level. " +
                    "Only PlaybackService (the service boundary) knows both pipelines.",
                violations = violations,
            ),
            violations.isEmpty(),
        )
    }

    // ── Rules 4 & 5: heretical/ must not contain inline FQNs for engine.* or audio.* ──

    /**
     * Rule 4 — Inline FQN evasion closure (Campaign §V.2-D9 strengthening):
     *
     * No non-comment line in any file under `heretical/` may contain the inline
     * fully-qualified substring `com.voxmachinaaudio.player.engine.`.
     *
     * Complements Rule 1 (import-line check): a type can be referenced inline via its
     * FQN without an import statement, evading the import-only scan. This rule closes
     * that gap. Comment lines (whose trimmed content starts with `*`, `//`, or a block-comment
     * opener) are excluded — inline FQNs in KDoc/comments are documentation, not coupling.
     */
    @Test
    fun `heretical files must not contain inline engine FQN outside comments`() {
        val root = resolveSourceRoot()
        val hereticalFiles = collectKtFiles(root, "heretical")

        assertTrue(
            "heretical/ source directory must contain at least one .kt file",
            hereticalFiles.isNotEmpty(),
        )

        val inlineFqnPattern = Regex("""com\.voxmachinaaudio\.player\.engine\.""")

        val violations = collectNonCommentViolations(hereticalFiles, inlineFqnPattern)

        assertTrue(
            buildViolationMessage(
                rule = "Rule 4 — heretical/ must NOT contain inline engine.* FQN outside comments",
                rationale = "Campaign §III.A: inline FQNs bypass import-line checks. " +
                    "The engine package must not be reachable from heretical/ in any non-comment code.",
                violations = violations,
            ),
            violations.isEmpty(),
        )
    }

    /**
     * Rule 5 — Inline FQN evasion closure (Campaign §V.2-D9 strengthening):
     *
     * No non-comment line in any file under `heretical/` may contain the inline
     * fully-qualified substring `com.voxmachinaaudio.player.audio.`.
     *
     * Same rationale as Rule 4 but for the audio package (complete-segregation, stack #9).
     */
    @Test
    fun `heretical files must not contain inline audio FQN outside comments`() {
        val root = resolveSourceRoot()
        val hereticalFiles = collectKtFiles(root, "heretical")

        assertTrue(
            "heretical/ source directory must contain at least one .kt file",
            hereticalFiles.isNotEmpty(),
        )

        val inlineFqnPattern = Regex("""com\.voxmachinaaudio\.player\.audio\.""")

        val violations = collectNonCommentViolations(hereticalFiles, inlineFqnPattern)

        assertTrue(
            buildViolationMessage(
                rule = "Rule 5 — heretical/ must NOT contain inline audio.* FQN outside comments",
                rationale = "Campaign §III.A (complete-segregation, stack #9): inline FQNs bypass " +
                    "import-line checks. The audio package must not be reachable from heretical/ " +
                    "in any non-comment code.",
                violations = violations,
            ),
            violations.isEmpty(),
        )
    }

    /**
     * Scan [files] for non-comment lines matching [pattern].
     *
     * A line is considered a comment if its trimmed content starts with `*`, `//`, or a
     * block-comment opener (covers KDoc block-comment continuations, single-line comments,
     * and block-comment openers). Such lines are excluded from the violation scan.
     */
    private fun collectNonCommentViolations(files: List<File>, pattern: Regex): List<String> {
        val violations = mutableListOf<String>()
        for (file in files) {
            file.useLines { lines ->
                lines.forEachIndexed { index, line ->
                    val trimmed = line.trimStart()
                    val isComment = trimmed.startsWith("*") ||
                        trimmed.startsWith("//") ||
                        trimmed.startsWith("/*")
                    if (!isComment && pattern.containsMatchIn(line)) {
                        violations.add("${file.path}:${index + 1}: $line")
                    }
                }
            }
        }
        return violations
    }

    // ── Rules 6 & 7: bt/ must not import engine.* or audio.* ─────────────────────────

    /**
     * Rule 6 — Wired Petition Invariant II enforcement scope (bt/ package):
     *
     * No Kotlin file under `bt/` may contain an import of
     * `com.voxmachinaaudio.player.engine.*`.
     *
     * `bt/` hosts `BtRouteRepository.wiredConnected` and `BtRoutePreferences.saveWiredRoute` —
     * both are on the wired path. `bt/` is sacred-clean today; this test locks it in so any
     * future addition that accidentally reaches into the sacred engine is caught immediately.
     *
     * Wired Petition — G1 (Invariant II hermeticity absolute, enforcement-scope hole closure).
     */
    @Test
    fun `bt files must not import engine package`() {
        val root = resolveSourceRoot()
        val btFiles = collectKtFiles(root, "bt")

        assertTrue(
            "bt/ source directory must contain at least one .kt file",
            btFiles.isNotEmpty(),
        )

        val engineImportPattern =
            Regex("""import\s+com\.voxmachinaaudio\.player\.engine\.""")

        val violations = collectViolations(btFiles, engineImportPattern)

        assertTrue(
            buildViolationMessage(
                rule = "Rule 6 — bt/ must NOT import engine.*",
                rationale = "Wired Petition Invariant II: bt/ hosts the wired route persistence and " +
                    "reactivity seam. Sacred engine imports here would violate the absolute hermeticity " +
                    "decree. bt/ is sacred-clean today; this rule locks it in.",
                violations = violations,
            ),
            violations.isEmpty(),
        )
    }

    /**
     * Rule 7 — Wired Petition Invariant II enforcement scope (bt/ package):
     *
     * No Kotlin file under `bt/` may contain an import of
     * `com.voxmachinaaudio.player.audio.*`.
     *
     * Same rationale as Rule 6 but for the audio package.
     * Wired Petition — G1.
     */
    @Test
    fun `bt files must not import audio package`() {
        val root = resolveSourceRoot()
        val btFiles = collectKtFiles(root, "bt")

        assertTrue(
            "bt/ source directory must contain at least one .kt file",
            btFiles.isNotEmpty(),
        )

        val audioImportPattern =
            Regex("""import\s+com\.voxmachinaaudio\.player\.audio\.""")

        val violations = collectViolations(btFiles, audioImportPattern)

        assertTrue(
            buildViolationMessage(
                rule = "Rule 7 — bt/ must NOT import audio.*",
                rationale = "Wired Petition Invariant II: bt/ is on the wired route seam. " +
                    "Audio-package imports here would couple the wired/heretical path to the sacred " +
                    "audio-processing stack, defeating hermeticity.",
                violations = violations,
            ),
            violations.isEmpty(),
        )
    }

    // ── Rules 8 & 9: bt/ must not contain inline FQNs for engine.* or audio.* ────────

    /**
     * Rule 8 — Inline FQN evasion closure for bt/:
     *
     * No non-comment line in any file under `bt/` may contain the inline
     * fully-qualified substring `com.voxmachinaaudio.player.engine.`.
     *
     * Complements Rule 6 (import-line check): a type can be referenced inline via its
     * FQN without an import statement, evading the import-only scan.
     * Wired Petition — G1 (Invariant II enforcement-scope hole closure).
     */
    @Test
    fun `bt files must not contain inline engine FQN outside comments`() {
        val root = resolveSourceRoot()
        val btFiles = collectKtFiles(root, "bt")

        assertTrue(
            "bt/ source directory must contain at least one .kt file",
            btFiles.isNotEmpty(),
        )

        val inlineFqnPattern = Regex("""com\.voxmachinaaudio\.player\.engine\.""")

        val violations = collectNonCommentViolations(btFiles, inlineFqnPattern)

        assertTrue(
            buildViolationMessage(
                rule = "Rule 8 — bt/ must NOT contain inline engine.* FQN outside comments",
                rationale = "Wired Petition Invariant II: inline FQNs bypass import-line checks. " +
                    "The engine package must not be reachable from bt/ in any non-comment code.",
                violations = violations,
            ),
            violations.isEmpty(),
        )
    }

    /**
     * Rule 9 — Inline FQN evasion closure for bt/:
     *
     * No non-comment line in any file under `bt/` may contain the inline
     * fully-qualified substring `com.voxmachinaaudio.player.audio.`.
     *
     * Same rationale as Rule 8 but for the audio package.
     * Wired Petition — G1.
     */
    @Test
    fun `bt files must not contain inline audio FQN outside comments`() {
        val root = resolveSourceRoot()
        val btFiles = collectKtFiles(root, "bt")

        assertTrue(
            "bt/ source directory must contain at least one .kt file",
            btFiles.isNotEmpty(),
        )

        val inlineFqnPattern = Regex("""com\.voxmachinaaudio\.player\.audio\.""")

        val violations = collectNonCommentViolations(btFiles, inlineFqnPattern)

        assertTrue(
            buildViolationMessage(
                rule = "Rule 9 — bt/ must NOT contain inline audio.* FQN outside comments",
                rationale = "Wired Petition Invariant II: inline FQNs bypass import-line checks. " +
                    "The audio package must not be reachable from bt/ in any non-comment code.",
                violations = violations,
            ),
            violations.isEmpty(),
        )
    }

    // ── Companion verification: source root resolved + packages non-empty ────────────

    /**
     * Smoke assertion: `heretical/`, `engine/`, and `bt/` directories exist and are non-empty.
     *
     * If any is missing, the segregation rules trivially pass vacuously — this test
     * catches that degenerate case and fails loudly.
     *
     * Extended by Wired Petition G1 to include `bt/`.
     */
    @Test
    fun `source root resolves and both heretical and engine packages are non-empty`() {
        val root = resolveSourceRoot()

        val hereticalFiles = collectKtFiles(root, "heretical")
        val engineFiles = collectKtFiles(root, "engine")
        val btFiles = collectKtFiles(root, "bt")

        assertTrue(
            "heretical/ must contain at least one .kt file — D1a must have run before D9. " +
                "Found 0 files under ${File(root, "heretical").absolutePath}",
            hereticalFiles.isNotEmpty(),
        )

        assertTrue(
            "engine/ must contain at least one .kt file. " +
                "Found 0 files under ${File(root, "engine").absolutePath}",
            engineFiles.isNotEmpty(),
        )

        assertTrue(
            "bt/ must contain at least one .kt file (Wired Petition G1 enforcement-scope widening). " +
                "Found 0 files under ${File(root, "bt").absolutePath}",
            btFiles.isNotEmpty(),
        )
    }

    // ── Helpers ──────────────────────────────────────────────────────────────────────

    private fun buildViolationMessage(
        rule: String,
        rationale: String,
        violations: List<String>,
    ): String {
        if (violations.isEmpty()) return "$rule: PASSED (no violations)"
        return buildString {
            appendLine()
            appendLine("SEGREGATION VIOLATION — $rule")
            appendLine("Rationale: $rationale")
            appendLine("${violations.size} violation(s) found:")
            violations.forEach { appendLine("  $it") }
            appendLine()
            appendLine("To fix: remove the offending import and use the heretical-internal equivalent")
            appendLine("(copy into heretical/ per Reading B, or use only common/ / external APIs).")
        }
    }
}
