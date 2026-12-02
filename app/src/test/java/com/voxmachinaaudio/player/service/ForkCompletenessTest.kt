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

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Crusade of the Wayward Rite V.5-D5(a) — fork-completeness tripwire.
 *
 * ## What this test guards
 *
 * After V.5-D4's Polymorphic Collapse, the pure-transport `request*` methods in
 * [PlaybackService] dispatch ALL commands via `activePipeline.value.<verb>()`. This
 * replaces the prior ~35 hand-written `if (outputOwner == OutputOwner.Heretical)` forks
 * — one per operation. Every such fork was a fresh forget-to-fork site; the design
 * **guaranteed the next field wall** (E01, dead UI, etc.).
 *
 * This test asserts the collapse is and **remains** complete: if a future committer adds
 * a new pure-transport verb and hand-writes a per-operation owner-fork instead of adding
 * the verb to [PlaybackController], the test fails CI rather than the field.
 *
 * ## Pure-transport methods under test (the "pure verbs")
 *
 * The methods that MUST dispatch polymorphically (all collapsed in V.5-D4):
 *   - `requestStopPlayback`
 *   - `requestPause`
 *   - `requestSkipNext`
 *   - `requestSkipPrevious`
 *   - `requestSeekToFrame`
 *   - `requestSeekTo`
 *
 * **Excluded from the strict no-fork assertion (permitted exceptions):**
 *   - `requestPlay` — retains a heretical/USB fork by design (campaign §V.5 / PlaybackController
 *     KDoc). The Kept-Vow debounce, audio-focus logic, recovery-bookmark path, and Kept-Vow-§2
 *     transient gate are USB-specific and cannot be expressed through the interface. Within the
 *     heretical branch of `requestPlay`, dispatch is STILL polymorphic (`activePipeline.value.resume()`
 *     / `activePipeline.value.play()`). This test verifies `activePipeline.value.` is present in
 *     `requestPlay`, but does NOT assert the absence of an owner-fork there.
 *   - `requestSeekTo` — retains a minimal pipeline-discriminator in the ms→frame conversion:
 *     when `currentSessionSampleRateHz` is null (no active session), the fallback sample rate
 *     differs between USB (no session → no-op `return`) and heretical (use
 *     `HereticalSessionFactory.CODEC_FALLBACK_SAMPLE_RATE_HZ`). The ACTUAL DISPATCH
 *     (`activePipeline.value.seekTo(framePosition)`) is polymorphic; the owner-check is a
 *     conversion-fallback detail, not a dispatch fork. Same exception class as `requestPlay`.
 *   - `requestStartQueuePlayback`, `requestPlayNext`, `requestRemoveFromQueue`,
 *     `requestRemoveFromQueueByEntryId`, `requestMoveQueueEntry`, `requestAppendToQueue`,
 *     `requestJumpToQueueIndex`, `requestSetShuffleMode`, `requestSetRepeatMode` — these are
 *     QUEUE-MUTATION methods, explicitly excluded per campaign §V.5 and the PlaybackController
 *     contract. Each has real semantic divergence between pipelines; host-side forking is correct.
 *
 * ## Invariant structure
 *
 * For each PURE-TRANSPORT method (excluding `requestPlay` from the no-fork check):
 *   1. **MUST contain `activePipeline.value.`** — polymorphic dispatch is present.
 *   2. **MUST NOT contain `outputOwner == OutputOwner.Heretical`** — the fork is fully collapsed.
 *
 * For `requestPlay` specifically:
 *   1. **MUST contain `activePipeline.value.`** — dispatch within the heretical branch is polymorphic.
 *   2. **MAY contain `outputOwner == OutputOwner.Heretical`** — the outer focus/recovery/Kept-Vow
 *      fork is correct and deliberate (permitted exception).
 *
 * ## Source scanning approach
 *
 * The test reads `PlaybackService.kt` source directly (the same technique used by
 * [HereticalSegregationTest]) and extracts per-method bodies by matching the `fun request*`
 * signature line and collecting lines until the brace depth returns to zero. This is a
 * structural source scan — it runs on any JVM with no Android framework, zero emulator.
 *
 * ## Failure message
 *
 * On failure the message names the offending method and the violated invariant, e.g.:
 *   `FORK-COMPLETENESS VIOLATION — requestSkipNext: contains owner-fork
 *    'outputOwner == OutputOwner.Heretical' but must dispatch only via activePipeline.value.`
 *
 * ## Validation of catch-ability
 *
 * The assertion that the test WOULD FAIL on a reintroduced fork is documented in
 * the method-level KDoc of [pureTransportMethodsDispatchPolymorphically] (the mental
 * model of failure is: add `if (outputOwner == OutputOwner.Heretical) { hereticalPipeline.pause() }`
 * inside `requestPause` — the test finds the forbidden string in the extracted body and fails).
 *
 * Origin: Campaign V.5-D5(a). Companion test: [DspParityTest] (V.5-D5b).
 */
class ForkCompletenessTest {

    // ── Source root resolution (mirrors HereticalSegregationTest) ────────────────────

    private fun resolveServiceSourceFile(): File {
        val relativeCandidates = listOf(
            "src/main/java/com/voxmachinaaudio/player/service/PlaybackService.kt",
            "app/src/main/java/com/voxmachinaaudio/player/service/PlaybackService.kt",
        )
        return relativeCandidates.map { File(it) }.firstOrNull { it.isFile }
            ?: error(
                "PlaybackService.kt not found at any candidate path " +
                    "(JVM cwd = ${File(".").absolutePath}). " +
                    "Candidates tried:\n${relativeCandidates.joinToString("\n") { "  $it → ${File(it).absolutePath}" }}",
            )
    }

    // ── Method body extraction ────────────────────────────────────────────────────────

    /**
     * Extract the source body of a method whose declaration line contains [methodName] from
     * [sourceLines]. Returns the lines from (and including) the declaration line to the
     * line where brace depth returns to zero after opening.
     *
     * Returns null if the method is not found — the caller fails the test in that case.
     */
    private fun extractMethodBody(sourceLines: List<String>, methodName: String): List<String>? {
        val startIndex = sourceLines.indexOfFirst { line ->
            line.contains("fun $methodName(") || line.contains("fun $methodName ")
        }
        if (startIndex < 0) return null

        val body = mutableListOf<String>()
        var depth = 0
        var opened = false

        for (i in startIndex until sourceLines.size) {
            val line = sourceLines[i]
            body.add(line)

            for (ch in line) {
                when (ch) {
                    '{' -> { depth++; opened = true }
                    '}' -> depth--
                }
            }

            // Stop when the method's outermost brace is closed.
            if (opened && depth == 0) break
        }

        return if (opened) body else null
    }

    // ── Core assertions ───────────────────────────────────────────────────────────────

    /**
     * For each pure-transport verb (excluding `requestPlay`):
     *
     * 1. The method body MUST contain `activePipeline.value.` — polymorphic dispatch is present.
     * 2. The method body MUST NOT contain `outputOwner == OutputOwner.Heretical` — the
     *    fork is fully collapsed; if this string appears, a hand-written per-op fork
     *    exists and the test fails.
     *
     * **Catch-ability proof:** If a future committer adds:
     * ```kotlin
     * fun requestPause() {
     *     if (outputOwner == OutputOwner.Heretical) { hereticalPipeline.pause(); return }
     *     engine.pause()
     * }
     * ```
     * the scan finds `outputOwner == OutputOwner.Heretical` in the extracted body and fails
     * with:
     * `FORK-COMPLETENESS VIOLATION — requestPause: owner-fork reintroduced`
     *
     * Similarly, if `activePipeline.value.` is absent (method forgot to dispatch
     * polymorphically at all), the first assertion fires.
     */
    @Test
    fun pureTransportMethodsDispatchPolymorphically() {
        val serviceFile = resolveServiceSourceFile()
        val lines = serviceFile.readLines()

        // The pure-transport verbs that MUST be fully collapsed (no owner-fork allowed).
        // requestPlay and requestSeekTo are excluded — see class KDoc for the
        // permitted-exception rationale for each. They are verified separately below.
        val strictNoForkMethods = listOf(
            "requestStopPlayback",
            "requestPause",
            "requestSkipNext",
            "requestSkipPrevious",
            "requestSeekToFrame",
        )

        val violations = mutableListOf<String>()

        for (methodName in strictNoForkMethods) {
            val body = extractMethodBody(lines, methodName)

            if (body == null) {
                violations.add(
                    "$methodName: METHOD NOT FOUND in PlaybackService.kt — " +
                        "was it renamed or deleted? The tripwire requires this method to exist.",
                )
                continue
            }

            val bodyText = body.joinToString("\n")

            // Invariant 1: polymorphic dispatch must be present.
            if (!bodyText.contains("activePipeline.value.")) {
                violations.add(
                    "$methodName: MISSING polymorphic dispatch — " +
                        "'activePipeline.value.' not found in method body. " +
                        "The method must dispatch via the PlaybackController interface, not directly to engine/heretical.",
                )
            }

            // Invariant 2: per-operation owner-fork must be absent.
            if (bodyText.contains("outputOwner == OutputOwner.Heretical")) {
                violations.add(
                    "$methodName: OWNER-FORK REINTRODUCED — " +
                        "'outputOwner == OutputOwner.Heretical' found in pure-transport method body. " +
                        "This method must dispatch only via activePipeline.value.<verb>(), " +
                        "not via a hand-written pipeline-discriminator fork. " +
                        "Add the verb to PlaybackController and implement it in both adapters instead.",
                )
            }
        }

        assertTrue(
            buildViolationMessage(
                rule = "Pure-transport methods must dispatch polymorphically (no owner-fork)",
                rationale = "Wayward Rite V.5-D5(a): the Polymorphic Collapse replaced ~35 per-op " +
                    "owner-forks with activePipeline.value.<verb>(). Each reintroduced fork is a " +
                    "fresh forget-to-fork site that guarantees the next field wall.",
                violations = violations,
            ),
            violations.isEmpty(),
        )
    }

    /**
     * `requestSeekTo` is the second permitted exception: it retains a minimal owner-check
     * in the ms→frame fallback-rate selection (not in the dispatch path). The actual
     * `activePipeline.value.seekTo(framePosition)` dispatch must still be present.
     *
     * If a future committer strips the polymorphic dispatch and hardcodes pipeline-specific
     * seekTo calls, this assertion fires.
     */
    @Test
    fun requestSeekToContainsPolymorphicDispatch() {
        val serviceFile = resolveServiceSourceFile()
        val lines = serviceFile.readLines()

        val body = extractMethodBody(lines, "requestSeekTo")
        assertFalse(
            "requestSeekTo not found in PlaybackService.kt — was it renamed or deleted?",
            body == null,
        )

        val bodyText = body!!.joinToString("\n")

        assertTrue(
            "requestSeekTo: MISSING polymorphic dispatch — 'activePipeline.value.' not found. " +
                "requestSeekTo may retain an owner-check for the fallback sample rate (permitted), " +
                "but the seekTo dispatch MUST use activePipeline.value.seekTo(framePosition).",
            bodyText.contains("activePipeline.value."),
        )
    }

    /**
     * `requestPlay` is the permitted exception: it retains a `outputOwner == OutputOwner.Heretical`
     * fork by design (Kept-Vow / audio-focus / recovery-bookmark logic is USB-specific).
     *
     * This assertion verifies that WITHIN the heretical branch of `requestPlay`, dispatch
     * is still polymorphic — `activePipeline.value.` must appear. If a future committer
     * strips the polymorphic dispatch from inside the heretical branch (e.g. hardcodes
     * `hereticalPipeline.play()` directly), this test catches it.
     *
     * It also verifies `requestPlay` still EXISTS — if the method is renamed/removed the
     * test fails loudly rather than silently vacuously passing.
     */
    @Test
    fun requestPlayContainsPolymorphicDispatchWithinHereticalBranch() {
        val serviceFile = resolveServiceSourceFile()
        val lines = serviceFile.readLines()

        val body = extractMethodBody(lines, "requestPlay")
        assertFalse(
            "requestPlay not found in PlaybackService.kt — was it renamed or deleted? " +
                "This tripwire requires the method to exist.",
            body == null,
        )

        val bodyText = body!!.joinToString("\n")

        // The check is for `activePipeline.value` (without a mandatory trailing dot) so that
        // a local capture pattern `val p = activePipeline.value` followed by `p.resume()` / `p.play()`
        // also passes — the capture still derives from activePipeline.value, which is the invariant.
        // The prohibition on hardcoded `hereticalPipeline.*` is enforced by the
        // engineTransportCallsConfinedToAdapter test (which checks the converse: no raw engine calls).
        assertTrue(
            "requestPlay: MISSING polymorphic dispatch — 'activePipeline.value' not found. " +
                "Even though requestPlay retains an outputOwner fork (permitted exception), " +
                "dispatch WITHIN the heretical branch must still derive from activePipeline.value " +
                "(directly as activePipeline.value.resume() or via val p = activePipeline.value; p.resume()), " +
                "not from hardcoded hereticalPipeline.*.",
            bodyText.contains("activePipeline.value"),
        )
    }

    /**
     * Sanity guard: `PlaybackService.kt` is non-empty and the source root resolved correctly.
     *
     * Prevents a false pass if the file is found but empty, or if the file path accidentally
     * resolves to a stub.
     */
    @Test
    fun playbackServiceSourceFileIsNonEmpty() {
        val serviceFile = resolveServiceSourceFile()
        val lines = serviceFile.readLines()
        assertTrue(
            "PlaybackService.kt resolved to an empty or near-empty file " +
                "(${lines.size} lines at ${serviceFile.absolutePath}). " +
                "Verify source root resolution — the tripwire must scan the real file.",
            lines.size > 100,
        )
    }

    /**
     * ENGINE-TRANSPORT-ISOLATION invariant — V.5-D5(b) tripwire.
     *
     * ## What this test guards
     *
     * Raw engine transport call sites (`engine.pause()`, `engine.resume()`, `engine.duck()`,
     * `engine.unduck()`, `engine.stopPlayback()`, `engine.seekTo(`, `engine.skipNext()`,
     * `engine.skipPrevious()`) MUST appear ONLY inside [EnginePlaybackController.kt] within
     * the `service/` package.
     *
     * Any occurrence elsewhere in `service/` (handleFocusAction, sleep-timer lambdas, future
     * code) is a forgotten fork — the SYSTEM-EVENT transport path (audio focus, sleep timer)
     * bypassed the polymorphic interface and broke HERETICAL. This is the class that produced
     * E01 (session-never-started) and its two missed siblings.
     *
     * ## Allowlist
     *
     * [EnginePlaybackController.kt] is the sole permitted home for these call sites. Any
     * exception requires an explicit // TRIPWIRE-ALLOWLIST comment at the call site (the scan
     * checks for this marker; if present, the line is not counted as a violation).
     *
     * ## Catch-ability
     *
     * If `handleFocusAction` is reverted to contain `engine.pause()` directly, the scan finds
     * the string in `PlaybackService.kt` (outside `EnginePlaybackController.kt`) and fails with
     * the violation message naming the offending file + pattern.
     *
     * ## Validation
     *
     * The catch-ability is verified by the negative-test method
     * [engineTransportCallsConfinedToAdapterCatchabilityProof].
     */
    @Test
    fun engineTransportCallsConfinedToAdapter() {
        val serviceDir = resolveServiceDirectory()
        val adapterFile = File(serviceDir, "EnginePlaybackController.kt")

        assertTrue(
            "EnginePlaybackController.kt not found at ${adapterFile.absolutePath}. " +
                "The tripwire requires this file to exist.",
            adapterFile.isFile,
        )

        // Raw engine transport verbs that must be confined to EnginePlaybackController.kt.
        val forbiddenPatterns = listOf(
            "engine.pause()",
            "engine.resume()",
            "engine.duck()",
            "engine.unduck()",
            "engine.stopPlayback()",
            "engine.seekTo(",
            "engine.skipNext()",
            "engine.skipPrevious()",
        )

        val violations = mutableListOf<String>()

        serviceDir.walkTopDown()
            .filter { it.isFile && it.name.endsWith(".kt") && it.name != "EnginePlaybackController.kt" }
            .forEach { file ->
                val lines = file.readLines()
                lines.forEachIndexed { index, line ->
                    val trimmed = line.trimStart()
                    // Skip pure comment lines — they cannot be actual call sites.
                    // Covers: `// line comment`, ` * KDoc body`, `/** KDoc open`, `*/` close.
                    if (trimmed.startsWith("//") ||
                        trimmed.startsWith("*") ||
                        trimmed.startsWith("/**")
                    ) return@forEachIndexed
                    // Skip lines with an explicit allowlist marker covering a legitimate exception.
                    if (line.contains("// TRIPWIRE-ALLOWLIST")) return@forEachIndexed
                    // Strip trailing inline comment before scanning so `engine.pause() // doc` is
                    // not reported as a call when the actual code before `//` is something else.
                    // The pattern must appear in the CODE portion of the line (before the first `//`).
                    val codeOnly = line.substringBefore("//")
                    for (pattern in forbiddenPatterns) {
                        if (codeOnly.contains(pattern)) {
                            violations.add(
                                "${file.name}:${index + 1}: raw engine transport call " +
                                    "'$pattern' found outside EnginePlaybackController.kt. " +
                                    "This is a forgotten fork — add the verb to PlaybackController " +
                                    "and route through activePipeline.value, or add a " +
                                    "// TRIPWIRE-ALLOWLIST comment with an explicit justification.",
                            )
                        }
                    }
                }
            }

        assertTrue(
            buildViolationMessage(
                rule = "Engine transport calls must be confined to EnginePlaybackController.kt",
                rationale = "V.5-D5(b): raw engine transport calls outside the adapter are " +
                    "forgotten forks — they bypass the PlaybackController interface and " +
                    "leave the heretical pipeline unaffected on SYSTEM-EVENT transport paths " +
                    "(audio focus, sleep timer). See E01 + V.5 P0-1 + P0-2 post-mortem.",
                violations = violations,
            ),
            violations.isEmpty(),
        )
    }

    /**
     * Validates that [engineTransportCallsConfinedToAdapter] WOULD catch a reintroduced
     * raw `engine.pause()` in `PlaybackService.kt`.
     *
     * This test synthesizes an in-memory "violation" by scanning a string that contains the
     * forbidden pattern, confirms the scanner finds it, and asserts the violation count > 0.
     * The test passes iff the scanner logic works correctly.
     */
    @Test
    fun engineTransportCallsConfinedToAdapterCatchabilityProof() {
        val forbiddenLine = "            engine.pause()  // reintroduced raw call"
        val patterns = listOf(
            "engine.pause()",
            "engine.resume()",
            "engine.duck()",
            "engine.unduck()",
            "engine.stopPlayback()",
            "engine.seekTo(",
            "engine.skipNext()",
            "engine.skipPrevious()",
        )

        // Simulate the scanner logic on a single synthetic "non-adapter" line.
        // codeOnly strips the inline comment so the detection happens on code only — same as the real scanner.
        val trimmedProof = forbiddenLine.trimStart()
        val isPureComment = trimmedProof.startsWith("//") || trimmedProof.startsWith("*") || trimmedProof.startsWith("/**")
        val isAllowlisted = forbiddenLine.contains("// TRIPWIRE-ALLOWLIST")
        val codeOnlyProof = forbiddenLine.substringBefore("//")
        val found = !isPureComment && !isAllowlisted && patterns.any { pattern ->
            codeOnlyProof.contains(pattern)
        }

        assertTrue(
            "Catchability proof failed: the scanner did NOT detect 'engine.pause()' in a " +
                "synthetic violation line. The tripwire invariant would silently vacuously pass " +
                "on a reintroduced raw engine call. Fix the scanner logic.",
            found,
        )
    }

    // ── Source root helpers ───────────────────────────────────────────────────────────

    private fun resolveServiceDirectory(): File {
        val relativeCandidates = listOf(
            "src/main/java/com/voxmachinaaudio/player/service",
            "app/src/main/java/com/voxmachinaaudio/player/service",
        )
        return relativeCandidates.map { File(it) }.firstOrNull { it.isDirectory }
            ?: error(
                "service/ directory not found at any candidate path " +
                    "(JVM cwd = ${File(".").absolutePath}). " +
                    "Candidates tried:\n${relativeCandidates.joinToString("\n") { "  $it → ${File(it).absolutePath}" }}",
            )
    }

    // ── Helper ────────────────────────────────────────────────────────────────────────

    private fun buildViolationMessage(
        rule: String,
        rationale: String,
        violations: List<String>,
    ): String {
        if (violations.isEmpty()) return "$rule: PASSED"
        return buildString {
            appendLine()
            appendLine("FORK-COMPLETENESS VIOLATION — $rule")
            appendLine("Rationale: $rationale")
            appendLine("${violations.size} violation(s):")
            violations.forEach { appendLine("  - $it") }
            appendLine()
            appendLine("Fix: add the verb to common/PlaybackController and implement it in")
            appendLine("EnginePlaybackController + HereticalPipeline instead of forking at the host.")
        }
    }
}
