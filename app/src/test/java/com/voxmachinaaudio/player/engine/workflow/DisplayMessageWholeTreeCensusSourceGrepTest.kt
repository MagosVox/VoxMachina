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

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Whole-tree census pin — Rite of the Walked Seam, Gate 3 (NT-I3), cure-wave-9
 * (the CAPSTONE; P1, `laws_compendium.md` §pins WL-PIN-1(c), Magos Juris cw8
 * Veritas). Companion to the three G3 per-file pins over the WS-I4
 * auth-fact-accessor mechanism:
 *  - [SessionCreationDispatcherAuthCopyWiringSourceGrepTest] (DSD cold-start
 *    `when` door),
 *  - [QueueEventBridgeAuthCopyWiringSourceGrepTest] (the four QueueEventBridge
 *    auth-dispatch doors — hand-list-free negative scan + userVisibleCopy floor),
 *  - [DsdLaneAuthRejectedCopyWiringSourceGrepTest] (the two DSD-lane
 *    `detail = <reason>.userVisibleCopy()` doors, by signature).
 *
 * ## Why this pin exists (the law)
 *
 * WL-PIN-1(c) mandates that a mechanism hand-wired at multiple render-door call
 * sites "does not seal its gate without a `*SourceGrepTest` pin inscribing ...
 * (c) a WHOLE-TREE census over `app/src/main/java` asserting the repo-wide
 * occurrence count equals the named-site total, so a new file adding an
 * un-inventoried site fails the build."
 *
 * WS-I4 (ratified, UNIVERSAL, no call-chain qualifier): an enrolled-server auth
 * rejection reaches the listener AS AN AUTH FACT via
 * [com.voxmachinaaudio.player.engine.workflow.ProbeFailureReason.userVisibleCopy]
 * — the teaching accessor — on EVERY door, NEVER via
 * [com.voxmachinaaudio.player.engine.workflow.ProbeFailureReason.displayMessage],
 * the DIAGNOSTIC accessor
 * ([com.voxmachinaaudio.player.engine.coordinator.PlaybackCoordinator.humanizeRawError]'s
 * auth-prefix rule recognizes only the `userVisibleCopy` teaching sentence, not
 * the diagnostic string). The three per-file pins above guard the KNOWN doors by
 * signature; none of them can see a `.displayMessage()` call that appears in a
 * NEW file. This census is that missing whole-tree floor — the fail-closed
 * guarantee that any newly-introduced `.displayMessage()` occurrence ANYWHERE
 * under `app/src/main/java` forces a human to inventory and classify it here
 * before the build is green.
 *
 * ## What is counted, and what is not
 *
 * A "CALL occurrence" is a leading-dot `.displayMessage(` token in source text.
 * Two categories are deliberately EXCLUDED:
 *  1. **Comment / KDoc lines.** [stripCommentLines] blanks every line whose
 *     trimmed text begins with `*` or `//` before counting, so a prose mention
 *     of `.displayMessage()` inside a KDoc block or a `//` note cannot inflate
 *     the census. Four such comment mentions exist today
 *     (QueueEventBridge.kt DSD→PCM prewarm note; SessionCreationDispatcher.kt
 *     two auth-dispatch notes; OneFilePlaybackOrchestrator.kt migration-shim
 *     KDoc) — all correctly excluded.
 *  2. **The two bare `fun displayMessage()` DECLARATIONS**
 *     ([ProbeFailureReason] and
 *     [com.voxmachinaaudio.player.audio.source.network.DownloadFailureReason]).
 *     These carry no leading dot (`fun displayMessage(`, not
 *     `.displayMessage(`), so the call regex never matches them — they are
 *     excluded automatically.
 *  3. **The receiver-qualified WRAPPER declaration**
 *     `fun ProbeOutcome.Failed.displayMessage(): String = reason.displayMessage()`
 *     (OneFilePlaybackOrchestrator.kt). This one line carries TWO leading-dot
 *     tokens — the declaration token `.Failed.displayMessage(` AND the body call
 *     `reason.displayMessage()`. The declaration token is subtracted by
 *     [declarationTokenRegex]; the body call is counted (it is a genuine, if
 *     currently caller-less, call). WL-PIN-1's own rationale accepts that a
 *     wrapper "is a reviewable named construct"; this wrapper has NO live caller
 *     (verified: the only occurrence of `ProbeOutcome.Failed.displayMessage(` in
 *     the tree is its own declaration), so it surfaces no diagnostic string to a
 *     user.
 *
 * The census counts calls across BOTH `displayMessage()`-bearing type families —
 * [ProbeFailureReason] (the WS-I4 mechanism) and
 * [com.voxmachinaaudio.player.audio.source.network.DownloadFailureReason]
 * (the ARCHIVE lane). The archive-lane doors are DECLARED-ABSENT-WITH-CITATION
 * from G3's ProbeFailureReason scope per WL-PIN-1(b), citing the Regent ruling
 * 2026-09-12 (that door is docketed to the Sovereign Archive Crusade) — but they
 * are still COUNTED here, so a new archive-lane `.displayMessage()` site still
 * trips this census (good: fail-closed regardless of lane).
 *
 * ## The inventory (verified against live source 2026-09-12, HEAD dd6653f2a; re-cut
 * 2026-10-17 for the Doubted Tongue G3-M typed decoded-DSD catch: 18 -> 19)
 *
 * 19 lawful CALL occurrences across 5 files:
 *
 * ### ProbeFailureReason family — WS-I4 scope (17)
 *  - **QueueEventBridge.kt (12)** —
 *    5 LAWFUL-DIAGNOSTIC-LOG (`Log.i/w/e(...)` diagnostic lines) +
 *    7 LAWFUL-PREWARM-THROW (`throw IllegalStateException("DSD→PCM prewarm: ...")`,
 *    consumed by PrewarmController as a cold-start trigger, never user copy).
 *  - **OneFilePlaybackOrchestrator.kt (4)** —
 *    3 LAWFUL-DIAGNOSTIC-FIELD (`lastError = reason.displayMessage()` /
 *    `lastError = e.reason.displayMessage()` on the network typed catch AND, since the
 *    Doubted Tongue G3-M, on the local decoded-DSD typed catch; per the cw5 comment the sole
 *    snapshot reader renders only `state`, the user path re-derives the returned
 *    `ProbeOutcome.Failed(reason)` via `reason.userVisibleCopy()`) +
 *    1 WRAPPER body call (the caller-less migration shim's `reason.displayMessage()`).
 *  - **ProbeFailureReason.kt (1)** —
 *    1 LAWFUL-DIAGNOSTIC-EXCEPTION (`Exception(reason.displayMessage())` in the
 *    `NetworkPipelineOpenException` ctor; every catch site re-derives `e.reason`
 *    typed, never reads `e.message`).
 *
 * ### DownloadFailureReason family — ARCHIVE lane, deferred-with-citation (2)
 *  - **DownloadErrorBridge.kt (1)** — the fourth door
 *    (`detail = namedReason.displayMessage()`; its user-facing `summary` already
 *    sources `.userVisibleCopy()`). Docketed to the Sovereign Archive Crusade
 *    (Regent ruling 2026-09-12), OUT of G3's ProbeFailureReason scope.
 *  - **DownloadCoordinator.kt (1)** — a `Log.w` diagnostic line.
 *
 * Located and asserted by SIGNATURE/count, not by line number (lines drift),
 * per this project's census discipline. Mirrors the whole-tree census idiom of
 * [com.voxmachinaaudio.player.audio.source.network.DecodeTruthComparatorSourceGrepTest].
 */
class DisplayMessageWholeTreeCensusSourceGrepTest {

    /**
     * A leading-dot `.displayMessage(` call-token (any argument list / spacing
     * inside the parens). Mirrors the exemplar's open-paren call-token idiom
     * ([DecodeTruthComparatorSourceGrepTest]). Does NOT match the two bare
     * `fun displayMessage(` declarations (no leading dot).
     */
    private val callTokenRegex = Regex("""\.displayMessage\(""")

    /**
     * The receiver-qualified extension-fun DECLARATION token, e.g.
     * `fun ProbeOutcome.Failed.displayMessage(`. This is the one declaration form
     * that DOES carry a leading dot and so is otherwise caught by
     * [callTokenRegex]; it is subtracted so the census counts CALLS, not the
     * wrapper's own signature.
     */
    private val declarationTokenRegex = Regex("""\bfun\s+[A-Za-z0-9_.]+\.displayMessage\s*\(""")

    /** The inventoried per-file CALL total (see the class KDoc for classification). */
    private val namedFileInventory: Map<String, Int> = linkedMapOf(
        "engine/queue/QueueEventBridge.kt" to 12,
        "engine/workflow/OneFilePlaybackOrchestrator.kt" to 4,
        "engine/workflow/ProbeFailureReason.kt" to 1,
        "service/DownloadErrorBridge.kt" to 1,
        "service/DownloadCoordinator.kt" to 1,
    )

    private val inventoriedTotal: Int get() = namedFileInventory.values.sum()

    /** Counts CALL occurrences in [text]: call tokens minus declaration tokens, comments stripped. */
    private fun countCalls(text: String): Int {
        val stripped = stripCommentLines(text)
        val calls = callTokenRegex.findAll(stripped).count()
        val declarations = declarationTokenRegex.findAll(stripped).count()
        return calls - declarations
    }

    /**
     * TA1 (what tested): Recursively walks every `.kt` file under
     *   `app/src/main/java`, strips comment lines, and sums
     *   (`.displayMessage(` call tokens − `fun ....displayMessage(` declaration
     *   tokens) repo-wide, asserting the total equals the inventoried 19.
     *
     * TA2 (user-observable): If a new place anywhere in the app starts using a
     *   failure's generic diagnostic wording (or an existing one stops) without
     *   this inventory being updated, the build fails — so no unreviewed place
     *   can ship that would show a rejected sign-in to the listener as a generic
     *   failure.
     *
     * TA3 (semantics): Enforces WL-PIN-1(c)'s whole-tree census requirement for
     *   the WS-I4 `displayMessage`/`userVisibleCopy` mechanism — the capstone
     *   that makes WS-I4's "UNIVERSAL, no call-chain qualifier" build-enforced
     *   across the entire tree, not just at the three named per-file doors.
     */
    @Test
    fun `whole-tree census - repo-wide displayMessage CALL occurrences equal the inventoried total`() {
        val root = findMainJavaRoot()
            ?: throw IllegalStateException("app/src/main/java root not found")
        var total = 0
        root.walkTopDown().filter { it.isFile && it.extension == "kt" }.forEach { file ->
            total += countCalls(file.readText())
        }
        assertEquals(
            "expected exactly $inventoriedTotal lawful .displayMessage() CALL occurrences repo-wide " +
                "under app/src/main/java (comments stripped, the receiver-qualified wrapper " +
                "declaration subtracted) -- found $total. A new file gained (or an existing file " +
                "lost) a .displayMessage() call site. WL-PIN-1(c): inventory and classify the new " +
                "site in this pin's KDoc (and, if it is a ProbeFailureReason auth-dispatch door, " +
                "wire it to .userVisibleCopy() and add its per-file signature pin) rather than " +
                "leaving this census stale. If a ProbeFailureReason auth fact now reaches a user " +
                "via .displayMessage(), that is the WS-I4 breach this rite exists to catch.",
            inventoriedTotal,
            total,
        )
    }

    /**
     * TA1 (what tested): Counts CALL occurrences in each of the five NAMED files,
     *   asserts each equals its inventoried count, and asserts the sum of the
     *   named-file counts equals the whole-tree total — so the named inventory
     *   is CLOSED over the tree (no site lives outside a named file).
     *
     * TA2 (user-observable): If a place using that wording is added to or
     *   removed from a named file, the failure names which file drifted; if the
     *   named files' total no longer equals the app-wide total, the failure says
     *   a place appeared in an unnamed file — either way a human must reconcile
     *   before a rejected-sign-in message can regress unseen.
     *
     * TA3 (semantics): Binds the whole-tree census (TA above) to the named
     *   inventory so the two cannot silently diverge — the WL-PIN-1(c)
     *   "occurrence count equals the named-site total" clause, literally.
     */
    @Test
    fun `named-file inventory closes over the whole tree`() {
        // Each named file matches its inventoried count.
        for ((rel, expected) in namedFileInventory) {
            val actual = countCalls(readSource(rel))
            assertEquals(
                "expected exactly $expected lawful .displayMessage() CALL occurrences in $rel " +
                    "(see this pin's inventory KDoc for the classification) -- found $actual. A " +
                    "door was added, removed, or renamed on this file; reconcile the inventory and, " +
                    "for a ProbeFailureReason auth-dispatch door, its per-file signature pin.",
                expected,
                actual,
            )
        }

        // The named inventory is closed over the tree: no call site lives outside a named file.
        val root = findMainJavaRoot()
            ?: throw IllegalStateException("app/src/main/java root not found")
        var wholeTree = 0
        root.walkTopDown().filter { it.isFile && it.extension == "kt" }.forEach { file ->
            wholeTree += countCalls(file.readText())
        }
        assertEquals(
            "the named-file inventory sums to $inventoriedTotal but the whole tree holds $wholeTree " +
                ".displayMessage() call occurrences -- a .displayMessage() site appeared in a file " +
                "this pin does not name. WL-PIN-1(c): add the new file + its count + classification " +
                "to namedFileInventory (and wire/pin it if it is an auth-dispatch door).",
            inventoriedTotal,
            wholeTree,
        )
    }

    /**
     * TA1 (what tested): On OneFilePlaybackOrchestrator.kt — the one file whose
     *   `.displayMessage(` tokens include a receiver-qualified DECLARATION —
     *   asserts the raw comment-stripped call-token count is 5, the declaration
     *   token count is exactly 1, and the derived CALL count is 4; and that the
     *   wrapper signature `fun ProbeOutcome.Failed.displayMessage(` is present.
     *
     * TA2 (user-observable): Proves that the counting rules (ignore comments,
     *   ignore the declaration) are load-bearing rather than coincidental — if
     *   the declaration were counted as a use, or a comment mention were counted,
     *   the app-wide total above would be wrong and a real drift could hide
     *   inside the miscount.
     *
     * TA3 (semantics): Pins the exclusion accounting (WL-PIN-1(c)'s "declarations
     *   and comments do not count") at the exact site where a leading-dot
     *   declaration exists, so the census's exclusion contract cannot silently rot.
     */
    @Test
    fun `the wrapper declaration and comment mentions are excluded, not counted`() {
        val rel = "engine/workflow/OneFilePlaybackOrchestrator.kt"
        val stripped = stripCommentLines(readSource(rel))
        val callTokens = callTokenRegex.findAll(stripped).count()
        val declarationTokens = declarationTokenRegex.findAll(stripped).count()

        assertEquals(
            "expected 5 leading-dot .displayMessage( tokens in $rel after comment strip " +
                "(3 diagnostic-field calls + the wrapper's declaration token + the wrapper's body " +
                "call) -- found $callTokens. The wrapper migration-shim structure changed; " +
                "re-verify the exclusion accounting.",
            5,
            callTokens,
        )
        assertEquals(
            "expected exactly 1 receiver-qualified `fun ....displayMessage(` DECLARATION token in " +
                "$rel (the ProbeOutcome.Failed.displayMessage wrapper) -- found $declarationTokens. " +
                "If a new receiver-qualified displayMessage wrapper was declared, decide whether it " +
                "is a reviewable named construct (WL-PIN-1 accepts wrappers) and reconcile the " +
                "declaration-subtraction accounting.",
            1,
            declarationTokens,
        )
        assertEquals(
            "expected 4 CALL occurrences in $rel after subtracting the wrapper declaration token " +
                "-- found ${callTokens - declarationTokens}.",
            4,
            callTokens - declarationTokens,
        )
        assertTrue(
            "expected the caller-less migration-shim wrapper " +
                "`fun ProbeOutcome.Failed.displayMessage(` to be present in $rel -- if it was " +
                "removed, the declaration-subtraction is now vestigial and the whole-tree constant " +
                "must be re-derived.",
            stripped.contains("fun ProbeOutcome.Failed.displayMessage("),
        )
    }

    // -----------------------------------------------------------------------
    // Shared extraction helpers — mirrors the project's SourceGrepTest idiom
    // (see DecodeTruthComparatorSourceGrepTest, QueueEventBridgeAuthCopyWiringSourceGrepTest).
    // -----------------------------------------------------------------------

    /**
     * Blanks out lines whose trimmed text begins with `*` or `//` (KDoc body
     * lines and line comments), so a prose cross-reference to `.displayMessage()`
     * inside a comment cannot be mistaken for a production call site.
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
