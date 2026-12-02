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

package com.voxmachinaaudio.player.audio.source.network

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Source-structural pin — Rite of the Pinned Doors §2.A item 6
 * (`memory/proposed/campaign_rite_of_the_pinned_doors.md`): the
 * corroboration-weighted numeric-witness pairing (Unbrokered Byte §12 ruling
 * 3 fixup, Regent FINAL "UNIFORM CORROBORATION CONFIRMED on all lanes") — a
 * LONE single-dimension numeric contradiction ADMITS but is never swallowed:
 * [TranscodingDetector.advertisedFormatLoneMismatch] must be called
 * immediately after the corroborated-refusal block at each of the three
 * lanes, and its result inscribed rather than discarded. Mirrors
 * [com.voxmachinaaudio.player.network.stream.NetworkInputStreamRangeWitnessSourceGrepTest]'s
 * idiom.
 *
 * **Ledger verified against live source 2026-09-02, all three lanes present
 * matching the campaign ledger:**
 * - [com.voxmachinaaudio.player.engine.workflow.AndroidPlaybackSourceResolver]
 *   Step 6-ter: emits
 *   [com.voxmachinaaudio.player.network.stream.StreamDiagnosticEvent.NumericAttestationContradiction]
 *   on the resolver's diagnostic `publisher`.
 * - [com.voxmachinaaudio.player.engine.session.SessionCreationDispatcher.tryBuildIntegerSession]
 *   (~line 4590 at time of writing): inscribes via `Log.w`.
 * - [com.voxmachinaaudio.player.engine.queue.QueueEventBridge.tryBuildIntegerPipelineForPrewarm]
 *   (~line 6805 at time of writing): inscribes via `Log.w`.
 */
class NumericWitnessPairingSourceGrepTest {

    private val loneMismatchCallRegex = Regex(
        """TranscodingDetector\s*\n?\s*\.advertisedFormatLoneMismatch\(""",
    )

    /**
     * TA1 (what tested): Asserts [AndroidPlaybackSourceResolver.kt] calls
     *   `TranscodingDetector.advertisedFormatLoneMismatch(`, inscribes the
     *   result via `publisher?.tryEmit(StreamDiagnosticEvent.NumericAttestationContradiction(...))`
     *   (never discarded), and that the call textually follows the
     *   corroborated-refusal comparator call in the resolver's Step 6-ter lane.
     *
     * TA2 (user-observable): A lone single-dimension numeric contradiction
     *   (e.g. advertised 24-bit vs. decoded 16-bit with no other corroborating
     *   mismatch) is admitted to playback (not falsely refused on weak
     *   evidence) but is inscribed to the diagnostic surface — a listener
     *   who checks stream diagnostics sees the contradiction was noticed,
     *   not silently swallowed.
     *
     * TA3 (semantics): Preserves Unbrokered Byte §12 ruling 3's
     *   "corroboration-weighted numeric-witness pairing" — a lone mismatch
     *   admits but is never swallowed, per Regent FINAL "UNIFORM
     *   CORROBORATION CONFIRMED on all lanes."
     */
    @Test
    fun `AndroidPlaybackSourceResolver's decode-truth path calls advertisedFormatLoneMismatch and inscribes via NumericAttestationContradiction`() {
        val src = readSource("engine/workflow/AndroidPlaybackSourceResolver.kt")
        assertTrue(
            "AndroidPlaybackSourceResolver must call TranscodingDetector.advertisedFormatLoneMismatch " +
                "(resolver lane, Step 6-ter)",
            loneMismatchCallRegex.containsMatchIn(src),
        )
        assertTrue(
            "AndroidPlaybackSourceResolver must inscribe the lone-mismatch result via " +
                "publisher?.tryEmit(StreamDiagnosticEvent.NumericAttestationContradiction(...)), " +
                "never swallow it",
            src.contains("publisher?.tryEmit(StreamDiagnosticEvent.NumericAttestationContradiction("),
        )
        assertLoneMismatchFollowsCorroboratedBlock(src, "AndroidPlaybackSourceResolver")
    }

    /**
     * TA1 (what tested): Extracts [SessionCreationDispatcher.tryBuildIntegerSession]'s
     *   brace-balanced function body and asserts it calls
     *   `TranscodingDetector.advertisedFormatLoneMismatch(`, inscribes via
     *   `Log.w` (never discarded), and that the call textually follows the
     *   corroborated-refusal comparator call.
     *
     * TA2 (user-observable): On the integer-bypass session path, a lone
     *   numeric contradiction is admitted to playback but inscribed to the
     *   log — consistent with the resolver lane's behavior, so a listener's
     *   diagnostics are not silently poorer on this render path.
     *
     * TA3 (semantics): Preserves Unbrokered Byte §12 ruling 3's uniform
     *   corroboration-weighted pairing across ALL render lanes, not only
     *   the resolver's.
     */
    @Test
    fun `SessionCreationDispatcher's tryBuildIntegerSession calls advertisedFormatLoneMismatch and inscribes via Log w`() {
        val src = readSource("engine/session/SessionCreationDispatcher.kt")
        val body = functionBody(src, "private fun tryBuildIntegerSession(")
        assertTrue(
            "SessionCreationDispatcher.tryBuildIntegerSession must call " +
                "TranscodingDetector.advertisedFormatLoneMismatch (integer-lane numeric witness pairing)",
            loneMismatchCallRegex.containsMatchIn(body),
        )
        assertTrue(
            "SessionCreationDispatcher.tryBuildIntegerSession must inscribe the lone-mismatch " +
                "result via Log.w, never swallow it",
            body.contains("?.let { lone ->") && body.contains("lone numeric attestation contradiction"),
        )
        assertLoneMismatchFollowsCorroboratedBlock(body, "SessionCreationDispatcher.tryBuildIntegerSession")
    }

    /**
     * TA1 (what tested): Extracts [QueueEventBridge.tryBuildIntegerPipelineForPrewarm]'s
     *   brace-balanced function body and asserts it calls
     *   `TranscodingDetector.advertisedFormatLoneMismatch(`, inscribes via
     *   `Log.w` (never discarded), and that the call textually follows the
     *   corroborated-refusal comparator call.
     *
     * TA2 (user-observable): On the integer-bypass prewarm path, a lone
     *   numeric contradiction is admitted to playback but inscribed to the
     *   log — consistent with the other two render lanes.
     *
     * TA3 (semantics): Preserves Unbrokered Byte §12 ruling 3's uniform
     *   corroboration-weighted pairing across ALL render lanes.
     */
    @Test
    fun `QueueEventBridge's tryBuildIntegerPipelineForPrewarm calls advertisedFormatLoneMismatch and inscribes via Log w`() {
        val src = readSource("engine/queue/QueueEventBridge.kt")
        val body = functionBody(src, "private fun tryBuildIntegerPipelineForPrewarm(")
        assertTrue(
            "QueueEventBridge.tryBuildIntegerPipelineForPrewarm must call " +
                "TranscodingDetector.advertisedFormatLoneMismatch (integer-lane numeric witness pairing)",
            loneMismatchCallRegex.containsMatchIn(body),
        )
        assertTrue(
            "QueueEventBridge.tryBuildIntegerPipelineForPrewarm must inscribe the lone-mismatch " +
                "result via Log.w, never swallow it",
            body.contains("?.let { lone ->") && body.contains("lone numeric attestation contradiction"),
        )
        assertLoneMismatchFollowsCorroboratedBlock(body, "QueueEventBridge.tryBuildIntegerPipelineForPrewarm")
    }

    /**
     * TA1 (what tested): Recursively scans every `.kt` file under
     *   `app/src/main/java`, blanks comment-only lines, and asserts the
     *   repo-wide total of `.advertisedFormatLoneMismatch(` occurrences
     *   equals 3 — the same total the three named-lane tests above verify.
     *
     * TA2 (user-observable): If a new render lane is added anywhere in the
     *   app without pairing corroborated-refusal with the lone-mismatch
     *   admit-and-inscribe step, this test fails the build before a listener
     *   could lose diagnostic visibility into a lone numeric contradiction
     *   on that new lane.
     *
     * TA3 (semantics): Enforces the "fixed-file-list blind spot" cure (Rite
     *   of the Pinned Doors cure wave, finding W-3, Juris P1) for the
     *   corroboration-weighted numeric-witness pairing specifically.
     */
    @Test
    fun `whole-tree census - repo-wide advertisedFormatLoneMismatch call sites match the named-lane total`() {
        val callRegex = Regex("""\.advertisedFormatLoneMismatch\(""")
        val root = findMainJavaRoot()
            ?: throw IllegalStateException("app/src/main/java root not found")
        var total = 0
        root.walkTopDown().filter { it.isFile && it.extension == "kt" }.forEach { file ->
            total += callRegex.findAll(stripCommentLines(file.readText())).count()
        }
        assertTrue(
            "expected exactly 3 production call sites of advertisedFormatLoneMismatch repo-wide " +
                "-- found $total. A new file gained (or an existing file lost) a call site; update " +
                "this pin's own KDoc and named-lane tests rather than leaving this census stale.",
            total == 3,
        )
    }

    /**
     * Blanks out lines whose trimmed text begins with `*` or `//` (KDoc body
     * lines and line comments), so a prose cross-reference to the pinned
     * signature inside a KDoc block cannot be mistaken for a production
     * call site by the whole-tree census.
     */
    private fun stripCommentLines(text: String): String =
        text.lineSequence().joinToString("\n") { line ->
            val trimmed = line.trimStart()
            if (trimmed.startsWith("*") || trimmed.startsWith("//")) "" else line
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

    /**
     * The lone-mismatch call must textually follow the corroborated-refusal
     * comparator call ([TranscodingDetector.advertisedFormatContradictsDecoded]
     * for the integer lanes, [TranscodingDetector.decodedCodecContradictsAdvertised]
     * for the resolver lane) within the same window — the pairing is "after
     * corroborated-refusal, admit-and-inscribe the lone case," not an
     * independent unordered check.
     */
    private fun assertLoneMismatchFollowsCorroboratedBlock(window: String, siteLabel: String) {
        val corroboratedIdx = window.indexOf("advertisedFormatContradictsDecoded")
            .takeIf { it >= 0 }
            ?: window.indexOf("decodedCodecContradictsAdvertised")
        require(corroboratedIdx != null && corroboratedIdx >= 0) {
            "$siteLabel: could not locate the corroborated-refusal comparator call to order against"
        }
        val loneIdx = loneMismatchCallRegex.find(window)!!.range.first
        assertTrue(
            "$siteLabel: advertisedFormatLoneMismatch must textually follow the corroborated-refusal " +
                "comparator call (admit-and-inscribe happens AFTER the refusal gate, per Unbrokered " +
                "Byte §12 ruling 3)",
            loneIdx > corroboratedIdx,
        )
    }

    /** Extracts the brace-balanced body of the first function matching [signaturePrefix]. */
    private fun functionBody(src: String, signaturePrefix: String): String {
        val start = src.indexOf(signaturePrefix)
        require(start >= 0) { "function signature not found: $signaturePrefix" }
        val braceOpen = src.indexOf('{', start)
        require(braceOpen >= 0) { "no opening brace found after signature: $signaturePrefix" }
        var depth = 0
        var i = braceOpen
        while (i < src.length) {
            when (src[i]) {
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) return src.substring(braceOpen, i + 1)
                }
            }
            i++
        }
        throw IllegalStateException("unbalanced braces scanning function body: $signaturePrefix")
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
