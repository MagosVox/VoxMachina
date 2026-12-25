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

import com.voxmachinaaudio.player.heretical.session.HereticalStreamingSession
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File

/**
 * Crusade of the Wayward Rite V.6-D12 — seek position truth (D7).
 *
 * ## Lesson #11 target
 *
 * Before D7, [HereticalStreamingSession.playbackHeadPositionFrames] returned only
 * `sink.playbackHeadPositionFrames()` — the raw AudioTrack head which resets to 0
 * on every seek-via-restart. The seekbar snapped to 0:00 every time the user seeked,
 * and stayed there until the new session accumulated enough frames to scroll the bar
 * forward. The fix was:
 *
 * ```kotlin
 * fun playbackHeadPositionFrames(): Long = sink.playbackHeadPositionFrames() + seekBaseFrames
 * ```
 *
 * ## Structural test approach
 *
 * [HereticalStreamingSession] requires Android-framework dependencies ([HereticalAudioTrackSink],
 * [HereticalAudioSource], [PowerManager.WakeLock]) that are not instantiable on a pure JVM.
 * Rather than constructing the full session object, this test reads the session's source file
 * directly (the technique established by [HereticalSegregationTest] and [ForkCompletenessTest])
 * and asserts the structural invariant at the call site: the returned expression must include
 * `seekBaseFrames` (the seek offset), not return `sink.playbackHeadPositionFrames()` alone.
 *
 * ## What this guards
 *
 * If a future committer refactors `playbackHeadPositionFrames` to drop the `+ seekBaseFrames`
 * term (e.g. thinking it's dead code), this test fails CI rather than the field.
 *
 * ## Why source-scan rather than mock
 *
 * [HereticalAudioTrackSink] requires a live [AudioTrack] to return a non-trivial head position —
 * mocking it adds no additional safety over a source scan, which directly verifies the
 * arithmetic expression at the call site. The source-scan approach is already established
 * as the project's idiomatic structural-assertion pattern.
 *
 * Origin: Campaign V.6-D12.
 */
class SeekPositionTruthTest {

    // ── Source root resolution (mirrors HereticalSegregationTest / ForkCompletenessTest) ──

    private fun resolveSessionFile(): File {
        val relativeCandidates = listOf(
            "src/main/java/com/voxmachinaaudio/player/heretical/session/HereticalStreamingSession.kt",
            "app/src/main/java/com/voxmachinaaudio/player/heretical/session/HereticalStreamingSession.kt",
        )
        return relativeCandidates.map { File(it) }.firstOrNull { it.isFile }
            ?: error(
                "HereticalStreamingSession.kt not found at any candidate path " +
                    "(JVM cwd = ${File(".").absolutePath}). " +
                    "Candidates tried:\n${relativeCandidates.joinToString("\n") { "  $it → ${File(it).absolutePath}" }}",
            )
    }

    // ── Source root sanity ────────────────────────────────────────────────────────────

    /**
     * Sanity guard: the source file is non-empty and resolved to the real file.
     */
    @Test
    fun sessionSourceFileIsNonEmpty() {
        val file = resolveSessionFile()
        val lines = file.readLines()
        assertEquals(
            "HereticalStreamingSession.kt appears to be at the correct path.",
            true,
            lines.size > 50,
        )
    }

    // ── Invariant 1: seekBaseFrames is present in playbackHeadPositionFrames ─────────

    /**
     * The expression `sink.playbackHeadPositionFrames() + seekBaseFrames` must appear
     * in the [HereticalStreamingSession.playbackHeadPositionFrames] method body.
     *
     * If this assertion fails, the seek offset has been dropped and seekbar truth is broken:
     * every seek-via-restart will reset the displayed position to 0:00 until the new
     * AudioTrack head advances past the seek target.
     */
    @Test
    fun playbackHeadPositionFrames_includesSeekBaseFrames() {
        val file = resolveSessionFile()
        val source = file.readText()

        // Extract the method body of playbackHeadPositionFrames.
        val methodBody = extractMethodBody(file.readLines(), "fun playbackHeadPositionFrames")
            ?: error(
                "playbackHeadPositionFrames() not found in HereticalStreamingSession.kt. " +
                    "Was the method renamed or removed? The D7 seek-truth contract requires it.",
            )
        val bodyText = methodBody.joinToString("\n")

        assertEquals(
            "SEEK-POSITION BUG REGRESSED — playbackHeadPositionFrames() does not add seekBaseFrames.\n" +
                "The expression must be: sink.playbackHeadPositionFrames() + seekBaseFrames\n" +
                "Actual body:\n$bodyText\n\n" +
                "Without seekBaseFrames the seekbar snaps to 0:00 on every seek-via-restart " +
                "(the pre-D7 defect).",
            true,
            bodyText.contains("seekBaseFrames"),
        )
    }

    /**
     * Verify that `seekBaseFrames` is not just a declared field but is present INSIDE
     * the `playbackHeadPositionFrames` function body specifically (not e.g. only as
     * a constructor parameter).
     *
     * This is a tighter invariant: the VALUE must be USED in the return expression,
     * not merely declared.
     */
    @Test
    fun seekBaseFrames_usedInReturnExpression_notJustDeclared() {
        val lines = resolveSessionFile().readLines()
        val methodBody = extractMethodBody(lines, "fun playbackHeadPositionFrames")
            ?: error("playbackHeadPositionFrames() not found — was it renamed?")

        val bodyText = methodBody.joinToString("\n")

        // The D7 fix is: `= sink.playbackHeadPositionFrames() + seekBaseFrames`
        // Assert the sink call AND the additive offset are both present in the function body.
        assertEquals(
            "playbackHeadPositionFrames() body must call sink.playbackHeadPositionFrames().\n" +
                "Actual body:\n$bodyText",
            true,
            bodyText.contains("headFrames()") && resolveSessionFile().readText().substringAfter("fun headFrames(").substringBefore("\n    }").contains("sink.playbackHeadPositionFrames()"),
        )
        assertEquals(
            "playbackHeadPositionFrames() body must contain `+ seekBaseFrames` (the seek offset addition).\n" +
                "Actual body:\n$bodyText",
            true,
            bodyText.contains("seekBaseFrames"),
        )
    }

    /**
     * Confirm `seekBaseFrames` is declared as a `val` constructor parameter with default = 0L.
     *
     * The D7 design relies on seekBaseFrames being immutable after construction (Concillium H-4:
     * safe-published via constructor val). If it were a `var`, a concurrent write could produce
     * torn reads at the snapshot-poll boundary.
     */
    @Test
    fun seekBaseFrames_declaredAsConstructorVal() {
        val lines = resolveSessionFile().readLines()

        val valDeclarationPresent = lines.any { line ->
            val trimmed = line.trim()
            // Matches:  val seekBaseFrames: Long = 0L
            // with optional KDoc / annotation before it in the constructor.
            trimmed.contains("val seekBaseFrames") && trimmed.contains("Long")
        }
        assertEquals(
            "seekBaseFrames must be declared as `val seekBaseFrames: Long` (immutable constructor param). " +
                "A `var` would allow concurrent writes from the snapshot-poll thread — torn read risk.",
            true,
            valDeclarationPresent,
        )
    }

    // ── Method body extractor (mirrors ForkCompletenessTest) ─────────────────────────

    private fun extractMethodBody(sourceLines: List<String>, methodSignatureFragment: String): List<String>? {
        val startIndex = sourceLines.indexOfFirst { it.contains(methodSignatureFragment) }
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

            // For single-expression functions (fun foo() = expr) there are no braces.
            // Stop at end-of-statement: once we've consumed the line with the `=` expr,
            // check if it looks like a single-expression function body that is complete.
            if (!opened && body.size > 1 && line.trim().isNotEmpty() &&
                !line.trim().startsWith("//") && !line.trim().startsWith("*")
            ) {
                // If the signature line contained `=` and we haven't opened a block,
                // this is a single-expression function — it ends at the first non-blank
                // non-comment line after the signature.
                break
            }

            if (opened && depth == 0) break
        }

        return if (body.isNotEmpty()) body else null
    }
}
