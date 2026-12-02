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
 * Rite of the Coherent Tier — I-CT-1 regression guard.
 *
 * Source-grep witness asserting that [LibrarySyncManager.probeOnlyIngest] does NOT
 * stamp `lastEnrichedDateModified` on the returned entity. The omission is
 * deliberate and load-bearing: Tier 2 probe-only rows must remain in the
 * [SongDao.tagEnrichmentCandidates] candidate set so the Patient Witness sibling
 * pass can supply extractor-witnessed tag values. Stamping would freeze the tag
 * axes permanently null.
 *
 * Pattern: source-grep companion mirror of
 * [MediaAnnalistBuildEntityCoalescedEnrichmentSourceGrepTest] — pure-JVM,
 * no Android Context required.
 */
class ProbeOnlyIngestSentinelNullPreservationTest {

    /**
     * I-CT-1: `probeOnlyIngest` must NOT stamp `lastEnrichedDateModified` on the
     * entity it returns. Sentinel-NULL preservation is required for
     * `SongDao.tagEnrichmentCandidates:1020-1022` first AND-conjunct to admit Tier 2
     * probe-only rows into the sibling-pass enrichment queue.
     */
    @Test
    fun probeOnlyIngest_does_not_stamp_sentinel_per_I_CT_1() {
        val body = extractFunctionBody("private suspend fun probeOnlyIngest(")
        assertFalse(
            "I-CT-1: `probeOnlyIngest` must NOT assign `lastEnrichedDateModified` — " +
                "Tier 2 probe-only rows depend on sentinel-NULL to enter the Patient Witness " +
                "sibling-pass via `SongDao.tagEnrichmentCandidates:1003-1005`. Stamping here " +
                "would freeze tag axes permanently null for all Tier 2 rows.",
            body.contains("lastEnrichedDateModified"),
        )
    }

    /**
     * I-CT-1 widened anchor (rev3 — Errant gate-close Premise 5 P2 absorption):
     * a future refactor moving the sentinel stamp UPSTREAM into `probeOnlyIngestParallel`
     * (the only caller of `probeOnlyIngest`) would pass the function-body guard above while
     * still violating I-CT-1. This sibling check asserts the parallel-dispatch helper's body
     * is ALSO sentinel-free.
     */
    @Test
    fun probeOnlyIngestParallel_does_not_stamp_sentinel_per_I_CT_1() {
        val body = extractFunctionBody("private suspend fun probeOnlyIngestParallel(")
        assertFalse(
            "I-CT-1 (widened): `probeOnlyIngestParallel` must NOT assign `lastEnrichedDateModified` — " +
                "moving the stamp upstream into the dispatcher would freeze Tier 2 rows out of " +
                "the sibling-pass candidate set with no per-call guard catching it.",
            body.contains("lastEnrichedDateModified"),
        )
    }

    /**
     * Rite of the Kept Witness — G1: `probeOnlyIngest` writes the probe's decoder name as a
     * cascade over the row's codec, so a probe that names nothing keeps the codec a changed row
     * carried over (F4). `probeOnlyIngest` is private; the end-to-end write is driven in
     * `KeptWitnessSyncLegsTest` (c).
     */
    @Test
    fun probeOnlyIngest_cascades_the_codec_over_the_rows_own() {
        val body = extractFunctionBody("private suspend fun probeOnlyIngest(")
        assertTrue(
            "probeOnlyIngest must write `codec = result.codecName ?: entity.codec`",
            body.contains("codec = result.codecName ?: entity.codec"),
        )
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Helpers — mirror the readSourceFromDisk / brace-counter pattern used by
    // MediaAnnalistBuildEntityCoalescedEnrichmentSourceGrepTest.
    // ─────────────────────────────────────────────────────────────────────────

    private fun readLibrarySyncManagerSource(): String {
        val candidates = listOf(
            "app/src/main/java/com/voxmachinaaudio/player/data/LibrarySyncManager.kt",
            "src/main/java/com/voxmachinaaudio/player/data/LibrarySyncManager.kt",
        )
        val cwd = File(System.getProperty("user.dir") ?: ".").absoluteFile
        var dir: File? = cwd
        while (dir != null) {
            for (rel in candidates) {
                val f = File(dir, rel)
                if (f.exists()) return f.readText()
            }
            dir = dir.parentFile
        }
        throw IllegalStateException("LibrarySyncManager.kt not found from CWD=$cwd")
    }

    /**
     * Locate a function body by exact-prefix anchor and slice from the opening `{`
     * to the matching `}` via brace-counting.
     */
    private fun extractFunctionBody(anchor: String): String {
        val source = readLibrarySyncManagerSource()
        val anchorIdx = source.indexOf(anchor)
        check(anchorIdx >= 0) {
            "`$anchor` anchor not found in LibrarySyncManager.kt — function was renamed or removed."
        }
        val openIdx = source.indexOf('{', anchorIdx)
        check(openIdx >= 0) { "Opening `{` not found after anchor `$anchor`." }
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
            "Matching `}` not found for anchor `$anchor` in LibrarySyncManager.kt",
        )
    }
}
