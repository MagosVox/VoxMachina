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
 * Source-structural pin — Rite of the Pinned Doors §2.A item 1
 * (`memory/proposed/campaign_rite_of_the_pinned_doors.md`), Antecessor-ratified
 * ADAPTABLE verdict: the decode-truth subclass is per-render-site by structural
 * necessity (the [com.voxmachinaaudio.player.network.stream.NetworkInputStream]
 * funnel sees no decoder — `ProbeFailureReason.kt:124`, "two altitudes, one
 * funnel") and so cannot be centralized; a grep pin is the forged cure for this
 * N-of-M shape (mirrors
 * [com.voxmachinaaudio.player.network.stream.NetworkInputStreamRangeWitnessSourceGrepTest]'s
 * idiom).
 *
 * **Ledger verified against live source 2026-09-02.** [TranscodingDetector.decodedCodecContradictsAdvertised]
 * has exactly THREE production call sites, not two:
 * - [com.voxmachinaaudio.player.engine.session.SessionCreationDispatcher.tryBuildIntegerSession]
 *   (integer-bypass site 1 — the campaign ledger's named site).
 * - [com.voxmachinaaudio.player.engine.queue.QueueEventBridge.tryBuildIntegerPipelineForPrewarm]
 *   (integer-bypass site 2 — the campaign ledger's named site).
 * - [com.voxmachinaaudio.player.engine.workflow.AndroidPlaybackSourceResolver] Step 6-bis
 *   (the funnel-adjacent resolver call, OUTSIDE this pin's declared scope — it is
 *   the ordinary float/resolver render path, not an "integer bypass," and is
 *   pinned by its own resolver-surface tests, not this one).
 *
 * This pin asserts POSITIVE carriage at the two named integer-bypass sites only,
 * per the campaign ledger's own scoping — it does not police the resolver's
 * independent call.
 *
 * **Cure-wave correction (finding W-2, Magos Juris P1, citation drift).** This
 * class's own resolver-call citation previously read "Step 6-ter" — the WRONG
 * step. The resolver's `decodedCodecContradictsAdvertised` consultation is
 * **Step 6-bis**, the post-decode codec-identity check
 * ([com.voxmachinaaudio.player.engine.workflow.AndroidPlaybackSourceResolver.kt]
 * line ~750 block header), corroborated by
 * [com.voxmachinaaudio.player.engine.workflow.ProbeFailureReason.kt] line ~119's
 * own KDoc ("The decoded FFmpeg codec name (Step 6-bis post-decode codec-identity
 * check...)"). Step 6-ter is a DIFFERENT gate entirely — the numeric
 * bit-depth/sample-rate lone-mismatch witness pinned by
 * [com.voxmachinaaudio.player.audio.source.network.NumericWitnessPairingSourceGrepTest].
 * The two steps are adjacent in the resolver's byte-witness ladder but police
 * distinct claims (codec identity vs. numeric attestation) — do not conflate
 * them again.
 */
class DecodeTruthComparatorSourceGrepTest {

    private val comparatorCallRegex = Regex(
        """TranscodingDetector\s*\n?\s*\.decodedCodecContradictsAdvertised\(""",
    )

    /**
     * TA1 (what tested): Extracts [SessionCreationDispatcher.tryBuildIntegerSession]'s
     *   brace-balanced function body and asserts it calls
     *   `TranscodingDetector.decodedCodecContradictsAdvertised(`.
     *
     * TA2 (user-observable): On the integer-bypass session path, a file whose
     *   decoded codec contradicts its advertised MIME (a server-side transcode
     *   the header evidence alone could not catch) is refused before playback,
     *   the same as on the resolver's ordinary float path — a listener never
     *   hears a transcoded file play as bit-perfect on this lane either.
     *
     * TA3 (semantics): Preserves Rite of the Unbrokered Byte Gate B's
     *   extension of the decode-truth witness "from the resolver alone to all
     *   five render sites" (campaign doc §3) via parametric reuse of
     *   [TranscodingDetector]'s comparators, not a re-implementation.
     */
    @Test
    fun `SessionCreationDispatcher's tryBuildIntegerSession carries the decode-truth comparator call`() {
        val src = readSource("engine/session/SessionCreationDispatcher.kt")
        val body = functionBody(src, "private fun tryBuildIntegerSession(")
        assertTrue(
            "SessionCreationDispatcher.tryBuildIntegerSession must call " +
                "TranscodingDetector.decodedCodecContradictsAdvertised (Rite of the Unbrokered " +
                "Byte, Gate B decode-truth self-witness at the integer-bypass door) -- if this " +
                "pin fails, the comparator carriage regressed",
            comparatorCallRegex.containsMatchIn(body),
        )
    }

    /**
     * TA1 (what tested): Extracts [QueueEventBridge.tryBuildIntegerPipelineForPrewarm]'s
     *   brace-balanced function body and asserts it calls
     *   `TranscodingDetector.decodedCodecContradictsAdvertised(`.
     *
     * TA2 (user-observable): On the integer-bypass prewarm path, a file whose
     *   decoded codec contradicts its advertised MIME is refused before
     *   playback rather than being silently played as if bit-perfect.
     *
     * TA3 (semantics): Preserves Rite of the Unbrokered Byte Gate B's
     *   extension of the decode-truth witness to all five render sites
     *   (campaign doc §3), parametric reuse of [TranscodingDetector].
     */
    @Test
    fun `QueueEventBridge's tryBuildIntegerPipelineForPrewarm carries the decode-truth comparator call`() {
        val src = readSource("engine/queue/QueueEventBridge.kt")
        val body = functionBody(src, "private fun tryBuildIntegerPipelineForPrewarm(")
        assertTrue(
            "QueueEventBridge.tryBuildIntegerPipelineForPrewarm must call " +
                "TranscodingDetector.decodedCodecContradictsAdvertised (Rite of the Unbrokered " +
                "Byte, Gate B decode-truth self-witness at the integer-bypass door) -- if this " +
                "pin fails, the comparator carriage regressed",
            comparatorCallRegex.containsMatchIn(body),
        )
    }

    /**
     * TA1 (what tested): Sums `.decodedCodecContradictsAdvertised(` regex
     *   matches across the three named files (SessionCreationDispatcher,
     *   QueueEventBridge, AndroidPlaybackSourceResolver) and asserts the
     *   total equals 3.
     *
     * TA2 (user-observable): If a new decode-truth call site is added or an
     *   existing one is dropped on any of these three files without updating
     *   this pin, the build fails before a listener could be exposed to an
     *   unwitnessed decode-truth gap on that lane.
     *
     * TA3 (semantics): Preserves Rite of the Unbrokered Byte Gate B's fixed
     *   count of decode-truth call sites (campaign doc §3) — 2 integer-bypass
     *   + 1 resolver funnel-adjacent call.
     */
    @Test
    fun `there are exactly three production call sites of decodedCodecContradictsAdvertised`() {
        val callRegex = Regex("""\.decodedCodecContradictsAdvertised\(""")
        val files = listOf(
            "engine/session/SessionCreationDispatcher.kt",
            "engine/queue/QueueEventBridge.kt",
            "engine/workflow/AndroidPlaybackSourceResolver.kt",
        )
        var total = 0
        for (rel in files) {
            total += callRegex.findAll(readSource(rel)).count()
        }
        assertTrue(
            "expected exactly 3 production call sites of decodedCodecContradictsAdvertised " +
                "across SessionCreationDispatcher/QueueEventBridge/AndroidPlaybackSourceResolver " +
                "(the two integer-bypass sites this pin polices + the resolver's own funnel-adjacent " +
                "call) -- found $total; a new site appeared or one was dropped. Update this pin's " +
                "own KDoc and the campaign ledger rather than leaving it stale.",
            total == 3,
        )
    }

    /**
     * TA1 (what tested): Recursively scans every `.kt` file under
     *   `app/src/main/java`, blanks comment-only lines (so a KDoc
     *   cross-reference like [ProbeFailureReason.kt]'s own backtick-quoted
     *   mention of `TranscodingDetector.decodedCodecContradictsAdvertised(`
     *   cannot inflate the count), and asserts the repo-wide total of
     *   `.decodedCodecContradictsAdvertised(` occurrences equals 3 — the
     *   same total the three-named-file test above verifies by name.
     *
     * TA2 (user-observable): If a FOURTH file (outside the three this pin
     *   already names) gains a decode-truth call site, this test fails the
     *   build before that site can ship un-inventoried, catching a coverage
     *   gap that the fixed-file-list tests above are structurally blind to.
     *
     * TA3 (semantics): Enforces the "fixed-file-list blind spot" cure (Rite
     *   of the Pinned Doors cure wave, finding W-3, Juris P1) for the
     *   decode-truth comparator specifically.
     */
    @Test
    fun `whole-tree census - repo-wide decodedCodecContradictsAdvertised call sites match the named-file total`() {
        val callRegex = Regex("""\.decodedCodecContradictsAdvertised\(""")
        val root = findMainJavaRoot()
            ?: throw IllegalStateException("app/src/main/java root not found")
        var total = 0
        root.walkTopDown().filter { it.isFile && it.extension == "kt" }.forEach { file ->
            total += callRegex.findAll(stripCommentLines(file.readText())).count()
        }
        assertTrue(
            "expected exactly 3 production call sites of decodedCodecContradictsAdvertised " +
                "repo-wide -- found $total. A new file gained (or an existing file lost) a call " +
                "site; update this pin's own KDoc and named-file tests rather than leaving this " +
                "census stale.",
            total == 3,
        )
    }

    /**
     * Blanks out lines whose trimmed text begins with `*` or `//` (KDoc body
     * lines and line comments), so a prose cross-reference to the pinned
     * signature inside a KDoc block cannot be mistaken for a production call
     * site by the whole-tree census.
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
