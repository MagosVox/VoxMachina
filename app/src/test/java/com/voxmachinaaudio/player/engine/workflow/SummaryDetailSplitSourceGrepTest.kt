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

package com.voxmachinaaudio.player.engine.workflow

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Source-structural pin — Rite of the Pinned Doors §2.A item 3
 * (`memory/proposed/campaign_rite_of_the_pinned_doors.md`), the Unbrokered Byte
 * Gate C W-C7-bis surface: `summary` carries [ProbeFailureReason.collapsedSummaryLine]
 * + the bracketed `[ErrorCode.NETWORK_PROBE_FAILED]` tag, `detail` carries the
 * FULL [ProbeFailureReason.userVisibleCopy] teaching copy — the split that lets
 * the collapsed one-line bubble show a standalone leading sentence while
 * tap-to-expand continues the sentence the listener started reading (Gate 5
 * law / campaign doc §1.6). Mirrors
 * [com.voxmachinaaudio.player.network.stream.NetworkInputStreamRangeWitnessSourceGrepTest]'s
 * idiom: a behavioral test cannot cheaply enumerate every typed-reason
 * `EngineError` construction site the way reading the source can.
 *
 * **Ledger verified against live source 2026-09-02: exactly FOUR typed-reason
 * doors, matching the campaign ledger's own count.**
 * - [com.voxmachinaaudio.player.engine.session.SessionCreationDispatcher]'s
 *   `humanizeSessionError` companion function ([NetworkPipelineOpenException] arm).
 * - Three doors inside
 *   [com.voxmachinaaudio.player.engine.queue.QueueEventBridge.executeQueueStartTrack]:
 *   the DSD parse-failure door, the DSD byte-source build-failure door, and the
 *   orchestrator probe-failed door (the most-traveled plain-PCM lane).
 */
class SummaryDetailSplitSourceGrepTest {

    /**
     * Matches `summary = "${<reason-expr>.collapsedSummaryLine()} [${ErrorCode.NETWORK_PROBE_FAILED}]",`
     * — or, since Rite of the Doubted Tongue G2 (R3, as amended at the G2 correction wave), the
     * same with `[$refusalCode]` in the bracket: the code the three typed-reason doors
     * compute once from the bridge's keyed-on-reason selector (a container refusal takes the
     * track-rejection code on either lane; a true network reason keeps the network code).
     */
    private val summaryLineRegex = Regex(
        """summary\s*=\s*"\$\{[\w.]+\.collapsedSummaryLine\(\)\}\s*\[(?:\$\{ErrorCode\.NETWORK_PROBE_FAILED\}|\${'$'}refusalCode)\]"""",
    )

    /** Matches `detail = <reason-expr>.userVisibleCopy(),` */
    private val detailCopyRegex = Regex("""detail\s*=\s*[\w.]+\.userVisibleCopy\(\),""")

    /**
     * TA1 (what tested): Extracts [SessionCreationDispatcher.humanizeSessionError]'s
     *   brace-balanced function body and asserts its `NetworkPipelineOpenException`
     *   arm sets `summary` via `collapsedSummaryLine()` + the bracketed error-code
     *   tag, and `detail` via the full `userVisibleCopy()`.
     *
     * TA2 (user-observable): A network probe failure surfaces as a
     *   standalone leading-sentence collapsed bubble that, on tap-to-expand,
     *   continues the SAME sentence the listener started reading — never a
     *   truncated fragment followed by a jarring restart.
     *
     * TA3 (semantics): Preserves the Unbrokered Byte Gate C W-C7-bis
     *   summary/detail split (campaign doc §1.6, Gate 5 law).
     */
    @Test
    fun `SessionCreationDispatcher's humanizeSessionError carries the summary-detail split once`() {
        val src = readSource("engine/session/SessionCreationDispatcher.kt")
        val body = functionBody(src, "fun humanizeSessionError(e: Exception): EngineError {")
        assertTrue(
            "SessionCreationDispatcher.humanizeSessionError's NetworkPipelineOpenException arm must " +
                "set summary via collapsedSummaryLine() + [ErrorCode.NETWORK_PROBE_FAILED]",
            summaryLineRegex.containsMatchIn(body),
        )
        assertTrue(
            "SessionCreationDispatcher.humanizeSessionError's NetworkPipelineOpenException arm must " +
                "set detail via the full userVisibleCopy() teaching copy",
            detailCopyRegex.containsMatchIn(body),
        )
    }

    /**
     * TA1 (what tested): Extracts [QueueEventBridge.executeQueueStartTrack]'s
     *   brace-balanced function body and asserts exactly 3 summary-side and
     *   3 paired detail-side occurrences of the summary/detail split.
     *
     * TA2 (user-observable): The DSD parse-failure, DSD byte-source
     *   build-failure, and orchestrator probe-failed doors (covering the
     *   most-traveled plain-PCM lane and both DSD failure lanes) all render
     *   the SAME collapsed-then-continues bubble/expand behavior — no door
     *   silently regresses to a bare summary with no teaching detail.
     *
     * TA3 (semantics): Preserves the Unbrokered Byte Gate C W-C7-bis
     *   summary/detail split (campaign doc §1.6) at all three of this
     *   function's typed-reason doors.
     */
    @Test
    fun `QueueEventBridge's executeQueueStartTrack carries the summary-detail split at all three of its typed-reason doors`() {
        val src = readSource("engine/queue/QueueEventBridge.kt")
        val body = functionBody(src, "private fun executeQueueStartTrack(originalCommand: QueueCommand.StartTrack) {")
        val summaryCount = summaryLineRegex.findAll(body).count()
        val detailCount = detailCopyRegex.findAll(body).count()
        assertTrue(
            "QueueEventBridge.executeQueueStartTrack must carry the summary-detail split at " +
                "exactly 3 typed-reason doors (DSD parse-failure, DSD byte-source build-failure, " +
                "orchestrator probe-failed) -- found $summaryCount summary-side occurrences. If a " +
                "door was added or dropped, update this pin's own KDoc and the campaign ledger.",
            summaryCount == 3,
        )
        assertTrue(
            "QueueEventBridge.executeQueueStartTrack must pair each summary-side occurrence with a " +
                "detail-side userVisibleCopy() -- found $detailCount detail-side occurrences (expected 3)",
            detailCount == 3,
        )
    }

    /**
     * TA1 (what tested): Recursively scans every `.kt` file under
     *   `app/src/main/java`, blanks comment-only lines, and for each
     *   `.collapsedSummaryLine()` occurrence excludes it PER-MATCH (not by
     *   blanking the whole line — see [countCallSites] KDoc for why) if it is
     *   the extension function's own declaration (`fun
     *   ProbeFailureReason.collapsedSummaryLine(): String =`) rather than a
     *   call, then asserts the repo-wide total of true call occurrences
     *   equals 4 (1 SessionCreationDispatcher + 3 QueueEventBridge) — the
     *   same total the two named-file tests above verify by name.
     *
     * TA2 (user-observable): If a new typed-reason door is added anywhere in
     *   the app without pairing `collapsedSummaryLine()` with the full
     *   `userVisibleCopy()` detail, this test fails the build before a
     *   listener could see a bare/truncated summary with no expandable
     *   teaching detail on that new door.
     *
     * TA3 (semantics): Enforces the "fixed-file-list blind spot" cure (Rite
     *   of the Pinned Doors cure wave, finding W-3, Juris P1) for the
     *   summary/detail split specifically.
     */
    @Test
    fun `whole-tree census - repo-wide collapsedSummaryLine call sites match the named-file total`() {
        val root = findMainJavaRoot()
            ?: throw IllegalStateException("app/src/main/java root not found")
        var total = 0
        root.walkTopDown().filter { it.isFile && it.extension == "kt" }.forEach { file ->
            total += countCallSites(file.readText())
        }
        assertTrue(
            "expected exactly 4 production call sites of collapsedSummaryLine() repo-wide -- " +
                "found $total. A new file gained (or an existing file lost) a call site; update " +
                "this pin's own KDoc and named-file tests rather than leaving this census stale.",
            total == 4,
        )
    }

    private val callSiteRegex = Regex("""\.collapsedSummaryLine\(\)""")

    /**
     * Matches the exact receiver-plus-`fun` prefix of the
     * `collapsedSummaryLine` extension function's own declaration line
     * (`fun ProbeFailureReason.collapsedSummaryLine(): String =`) once the
     * matched `.collapsedSummaryLine()` call-regex hit is stripped off the
     * end. A bare leading-dot regex (`\.collapsedSummaryLine\(\)`) alone
     * cannot discriminate call from definition: the declaration line itself
     * contains a dot-prefixed occurrence (`ProbeFailureReason` + `.` +
     * `collapsedSummaryLine()`), since the receiver type name sits directly
     * before the dot exactly as a call's receiver expression would. Blanking
     * every line that merely STARTS WITH `fun ` (the prior approach) over-
     * corrects: a single-line wrapper such as
     * `fun foo(r: ProbeFailureReason) = r.collapsedSummaryLine()` also
     * starts with `fun ` and would be wrongly excluded even though it
     * contains a genuine call. The fix is therefore per-match, not per-line:
     * only the exact text `fun <identifier>` immediately preceding the dot
     * is a declaration; any other prefix (a variable, a parameter, a
     * property access chain) is a call.
     */
    private val declarationPrefixRegex = Regex("""^fun\s+\w+$""")

    /**
     * Counts true `.collapsedSummaryLine()` call sites in [text], excluding
     * comment/KDoc lines and — per-match, per [declarationPrefixRegex]'s
     * KDoc — the extension function's own declaration occurrence.
     */
    private fun countCallSites(text: String): Int {
        var count = 0
        for (line in text.lineSequence()) {
            val trimmedLine = line.trimStart()
            if (trimmedLine.startsWith("*") || trimmedLine.startsWith("//")) continue
            for (match in callSiteRegex.findAll(line)) {
                val prefix = line.substring(0, match.range.first).trim()
                if (declarationPrefixRegex.matches(prefix)) continue
                count++
            }
        }
        return count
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
        val braceOpen = src.indexOf('{', start + signaturePrefix.length - 1)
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
