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

package com.voxmachinaaudio.player.data.db

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Coalesced Enrichment — G1 §5 item 3.
 *
 * Witnesses I-CE-5 (sibling-pass scope narrowing) + I-CE-7 (Tier 3 failure-arm
 * suppression). Pure-Kotlin simulation of the [SongDao.tagEnrichmentCandidates]
 * predicate (mirror of the established pattern in [SongDaoTagEnrichmentPredicateTest]
 * — no Room-in-memory dependency on the test classpath).
 *
 * Seeds FOUR row types and asserts the predicate returns ONLY the Tier 1 +
 * schema-upgrade rows (excludes both the inline-folded AND the failure-arm
 * sentinel-set shapes):
 *
 *  - **Tier 1 shape:** `lastEnrichedDateModified IS NULL`, tag axes NULL — Tier 1
 *    capable rows skip `MediaAnnalist.buildEntity` and never get inline persistence;
 *    sibling-pass must enrich them. **MUST be a candidate.**
 *  - **Tier 2/3 inline-folded shape:** `lastEnrichedDateModified = dateModified`,
 *    tag axes populated by `buildEntity`/`arbitrateMsSeed`. **MUST NOT be a candidate.**
 *  - **Schema-upgrade shape:** `lastEnrichedDateModified IS NULL`, tag axes NULL —
 *    pre-Lever-C rows on a fresh-install / migration cohort. **MUST be a candidate.**
 *  - **Failure-arm shape (I-CE-7b):** `lastEnrichedDateModified = dateModified`,
 *    tag axes NULL — Tier 3 buildEntity walker-failure case where the row got the
 *    sentinel set to suppress sibling-pass retry on a guaranteed-fail file.
 *    **MUST NOT be a candidate** (suppression doctrine — Charter §I.1 cohort-property).
 */
class CoalescedEnrichmentSiblingPassScopeTest {

    // ─────────────────────────────────────────────────────────────────────────
    // Predicate-arm mirrors — load-bearing fragments transcribed from
    // SongDao.kt:1707-1718 (same shape as SongDaoTagEnrichmentPredicateTest).
    // ─────────────────────────────────────────────────────────────────────────

    /** SQLite `LOWER()` for ASCII range only (P-I7 limitation per SongDao KDoc). */
    private fun sqliteAsciiLower(s: String): String =
        s.map { c -> if (c in 'A'..'Z') c + 32 else c }.joinToString("")

    private fun siblingEquality(albumArtist: String?, artist: String): Boolean {
        if (albumArtist == null) return false
        return sqliteAsciiLower(albumArtist).trim() == sqliteAsciiLower(artist).trim()
    }

    /** First top-level AND-conjunct: sentinel gate. */
    private fun sentinelGate(lastEnrichedDateModified: Long?, dateModified: Long): Boolean =
        lastEnrichedDateModified == null || lastEnrichedDateModified != dateModified

    /** Second top-level AND-conjunct: seven-arm tag-axis clause (Path A). */
    private fun tagAxisClause(
        albumArtist: String?,
        artist: String,
        genre: String?,
        composer: String?,
        compilation: Int?,
        bpm: Int?,
        initialKey: String?,
    ): Boolean = albumArtist == null ||
        siblingEquality(albumArtist, artist) ||
        genre == null ||
        composer == null ||
        compilation == null ||
        bpm == null ||
        initialKey == null

    private data class Seed(
        val label: String,
        val lastEnrichedDateModified: Long?,
        val dateModified: Long,
        val albumArtist: String?,
        val artist: String,
        val genre: String?,
        val composer: String?,
        val compilation: Int?,
        val bpm: Int?,
        val initialKey: String?,
    ) {
        fun isCandidate(self: CoalescedEnrichmentSiblingPassScopeTest): Boolean =
            self.sentinelGate(lastEnrichedDateModified, dateModified) &&
                self.tagAxisClause(albumArtist, artist, genre, composer, compilation, bpm, initialKey)
    }

    private val tier1 = Seed(
        label = "Tier 1 capable MS row (sibling-pass eligible)",
        lastEnrichedDateModified = null, // never visited
        dateModified = 1_700_000_000L,
        albumArtist = null,
        artist = "Daft Punk",
        genre = null,
        composer = null,
        compilation = null,
        bpm = null,
        initialKey = null,
    )

    private val inlineFolded = Seed(
        label = "Tier 2/3 inline-folded (post-Lever-C)",
        lastEnrichedDateModified = 1_700_000_000L, // == dateModified
        dateModified = 1_700_000_000L,
        // Errant P2-B absorption: albumArtist != artist so the sibling-equality
        // arm of `tagAxisClause` stays FALSE — the sentinel gate is the SOLE
        // exclusion mechanism for this seed. Previously both fields were
        // "Daft Punk", which made the sibling-equality arm true and masked the
        // sentinel gate's isolation. With distinct values + all six tag axes
        // populated, the tagAxisClause is false on its own, and only the
        // sentinel gate (`lastEnrichedDateModified == dateModified`) excludes
        // the row from the candidate set.
        albumArtist = "Daft Punk",
        artist = "Thomas Bangalter",
        genre = "Electronic",
        composer = "Thomas Bangalter",
        compilation = 0,
        bpm = 128,
        initialKey = "Am",
    )

    private val schemaUpgrade = Seed(
        label = "Schema-upgrade backfill (pre-Lever-C row, never enriched)",
        lastEnrichedDateModified = null,
        dateModified = 1_650_000_000L,
        albumArtist = null,
        artist = "Various",
        genre = null,
        composer = null,
        compilation = null,
        bpm = null,
        initialKey = null,
    )

    private val failureArm = Seed(
        // I-CE-7b: Tier 3 walker failure → buildEntity sets lastEnrichedDateModified
        // = scanItem.lastModified to suppress sibling-pass retry on a guaranteed-fail
        // file. All five Wider Witness axes stay null.
        label = "Tier 3 failure-arm (sentinel set, axes null)",
        lastEnrichedDateModified = 1_700_000_000L, // == dateModified
        dateModified = 1_700_000_000L,
        albumArtist = null,
        artist = "<unknown>",
        genre = null,
        composer = null,
        compilation = null,
        bpm = null,
        initialKey = null,
    )

    @Test
    fun tier1_row_is_candidate_per_I_CE_5() {
        assertTrue(
            "I-CE-5: ${tier1.label} must remain a sibling-pass candidate so " +
                "Tier 1 fast-path rows are still enriched post-Lever-C.",
            tier1.isCandidate(this),
        )
    }

    @Test
    fun inline_folded_row_is_NOT_candidate_per_I_CE_5() {
        assertFalse(
            "I-CE-5: ${inlineFolded.label} must NOT be a candidate — the inline " +
                "persistence at buildEntity/arbitrateMsSeed sets lastEnrichedDateModified " +
                "= dateModified so the sentinel gate short-circuits.",
            inlineFolded.isCandidate(this),
        )
    }

    @Test
    fun schema_upgrade_row_is_candidate_per_I_CE_5() {
        assertTrue(
            "I-CE-5: ${schemaUpgrade.label} must be a candidate so the one-time " +
                "backfill cost on never-enriched libraries is paid by the sibling-pass.",
            schemaUpgrade.isCandidate(this),
        )
    }

    @Test
    fun failure_arm_sentinel_set_row_is_NOT_candidate_per_I_CE_7b() {
        assertFalse(
            "I-CE-7b: ${failureArm.label} must NOT be a candidate — Tier 3 walker " +
                "failures are structural (Charter §I.1 cohort-property); the failure-arm " +
                "sets lastEnrichedDateModified = scanItem.lastModified to suppress " +
                "guaranteed-fail sibling-pass re-walks.",
            failureArm.isCandidate(this),
        )
    }

    @Test
    fun full_cohort_sweep_returns_only_tier1_and_schema_upgrade() {
        val all = listOf(tier1, inlineFolded, schemaUpgrade, failureArm)
        val candidates = all.filter { it.isCandidate(this) }.map { it.label }
        assertEquals(
            "I-CE-5: predicate must return exactly the Tier 1 + schema-upgrade rows; " +
                "inline-folded and failure-arm-sentinel rows are excluded.",
            listOf(tier1.label, schemaUpgrade.label),
            candidates,
        )
    }
}
