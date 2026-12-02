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

package com.voxmachinaaudio.player.data

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Rite of the Wandering Witness — G1 regression guard.
 *
 * Source-grep witness asserting three invariants (I-WW-2, I-WW-3, I-WW-4):
 *
 * **I-WW-2:** [LibrarySyncManager.fullRescan] body contains a call to
 * `fireEnrichmentIfCandidates()` — the load-bearing fix for the P0 field regression
 * where user-triggered Force Rescan completed with 658 un-enriched rows.
 *
 * **I-WW-3:** [LibrarySyncManager.syncAndResolveArt] body delegates to
 * `fireEnrichmentIfCandidates()` rather than carrying the inline block.
 *
 * **I-WW-4:** [com.voxmachinaaudio.player.ui.viewmodel.PlaybackViewModel.refreshLibrary]
 * body contains NEITHER `fireEnrichmentIfCandidates()` NOR `enrichTagsParallel(` — the
 * anti-upgrade guard preserving the ladder-floor's `sync()`-only contract (PVM:3938-3948).
 * A future contributor "fixing" Refresh by upgrading the call trips this assertion.
 *
 * Pattern: pure-JVM source-grep, mirroring [ProbeOnlyIngestSentinelNullPreservationTest]
 * and [MediaAnnalistBuildEntityCoalescedEnrichmentSourceGrepTest]. No Android Context required.
 */
class FullRescanFiresEnrichmentSourceGrepTest {

    /**
     * I-WW-2: `fullRescan` must call `fireEnrichmentIfCandidates()` after `resolveArt()`.
     * Source-grep anchor: `"suspend fun fullRescan("` (no `private` modifier — the function
     * declaration carries no visibility modifier per LSM source; rev0 used `private` and was
     * wrong — Logis P1 absorption).
     */
    @Test
    fun fullRescan_calls_fireEnrichmentIfCandidates() {
        val body = extractFunctionBody(
            source = readLibrarySyncManagerSource(),
            anchor = "suspend fun fullRescan(",
            fileName = "LibrarySyncManager.kt",
        )
        assertTrue(
            "I-WW-2: `fullRescan` must call `fireEnrichmentIfCandidates()` after `resolveArt()`. " +
                "Force Rescan leaving 658 rows un-enriched is the field-evidenced P0 this rite closes. " +
                "If this assertion trips, the Patient Witness tail was dropped from `fullRescan`.",
            body.contains("fireEnrichmentIfCandidates()"),
        )
    }

    /**
     * I-WW-3: `syncAndResolveArt` must delegate to `fireEnrichmentIfCandidates()`.
     * Source-grep anchor: `"suspend fun syncAndResolveArt("` (verified stable at LSM:1982).
     */
    @Test
    fun syncAndResolveArt_calls_fireEnrichmentIfCandidates() {
        val body = extractFunctionBody(
            source = readLibrarySyncManagerSource(),
            anchor = "suspend fun syncAndResolveArt(",
            fileName = "LibrarySyncManager.kt",
        )
        assertTrue(
            "I-WW-3: `syncAndResolveArt` must call `fireEnrichmentIfCandidates()`. " +
                "The inline block was replaced by the helper in Rite of the Wandering Witness G1; " +
                "if this trips, the delegation was lost (e.g. reverted to the inline form).",
            body.contains("fireEnrichmentIfCandidates()"),
        )
    }

    /**
     * I-WW-4 anti-upgrade guard: `refreshLibrary` must NOT call `fireEnrichmentIfCandidates()`
     * or `enrichTagsParallel(`. The Refresh-Library affordance is `sync()`-only by explicit
     * standing doctrine at PVM:3938-3948 — upgrading it would defeat the "lighter than Rescan"
     * ladder contract.
     *
     * Source-grep anchor: `"fun refreshLibrary("` (verified at PVM:3954).
     */
    @Test
    fun refreshLibrary_does_not_call_enrichment() {
        val body = extractFunctionBody(
            source = readPlaybackViewModelSource(),
            anchor = "fun refreshLibrary(",
            fileName = "PlaybackViewModel.kt",
        )
        assertFalse(
            "I-WW-4: `refreshLibrary` must NOT call `fireEnrichmentIfCandidates()` — " +
                "Refresh is `sync()`-only per PVM:3921-3931 ladder doctrine. " +
                "Upgrading it violates the lighter-than-Rescan contract.",
            body.contains("fireEnrichmentIfCandidates()"),
        )
        assertFalse(
            "I-WW-4: `refreshLibrary` must NOT call `enrichTagsParallel(` directly — " +
                "ladder-floor anti-upgrade guard. Route enrichment through `fireEnrichmentIfCandidates()` " +
                "only at the full-sync entry points (fullRescan + syncAndResolveArt).",
            body.contains("enrichTagsParallel("),
        )
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Helpers — mirror the readSourceFromDisk / brace-counter pattern used by
    // ProbeOnlyIngestSentinelNullPreservationTest.
    // ─────────────────────────────────────────────────────────────────────────

    private fun readLibrarySyncManagerSource(): String =
        readSourceFile(
            candidates = listOf(
                "app/src/main/java/com/voxmachinaaudio/player/data/LibrarySyncManager.kt",
                "src/main/java/com/voxmachinaaudio/player/data/LibrarySyncManager.kt",
            ),
            label = "LibrarySyncManager.kt",
        )

    private fun readPlaybackViewModelSource(): String =
        readSourceFile(
            candidates = listOf(
                "app/src/main/java/com/voxmachinaaudio/player/ui/viewmodel/PlaybackViewModel.kt",
                "src/main/java/com/voxmachinaaudio/player/ui/viewmodel/PlaybackViewModel.kt",
            ),
            label = "PlaybackViewModel.kt",
        )

    private fun readSourceFile(candidates: List<String>, label: String): String {
        val cwd = File(System.getProperty("user.dir") ?: ".").absoluteFile
        var dir: File? = cwd
        while (dir != null) {
            for (rel in candidates) {
                val f = File(dir, rel)
                if (f.exists()) return f.readText()
            }
            dir = dir.parentFile
        }
        throw IllegalStateException("$label not found from CWD=$cwd")
    }

    /**
     * Locate a function body by exact-prefix anchor and slice from the opening `{`
     * to the matching `}` via brace-counting.
     */
    private fun extractFunctionBody(source: String, anchor: String, fileName: String): String {
        val anchorIdx = source.indexOf(anchor)
        check(anchorIdx >= 0) {
            "`$anchor` anchor not found in $fileName — function was renamed or removed."
        }
        val openIdx = source.indexOf('{', anchorIdx)
        check(openIdx >= 0) { "Opening `{` not found after anchor `$anchor` in $fileName." }
        var depth = 0
        var idx = openIdx
        while (idx < source.length) {
            when (source[idx]) {
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) return source.substring(openIdx, idx + 1)
                }
            }
            idx++
        }
        throw IllegalStateException(
            "Matching `}` not found for anchor `$anchor` in $fileName",
        )
    }
}
