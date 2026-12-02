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

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Rite of the Coherent Tier — I-CT-2 regression guard + Charter A1.3 (Honor-or-fallthrough).
 *
 * Models the FOUR-axis A1.3 cascade + TWO-axis WatermarkSentinels exemption from
 * [LibrarySyncManager.enrichTagsParallel] (rev3 post-Errant gate-close P0 absorption) as a
 * pure-Kotlin shape test. No Robolectric, no Android Context.
 *
 * **Two arms under test:**
 *  1. **A1.3 non-identity arm (composer/compilation/bpm/initialKey):** `candidate.X` non-null
 *     AND `result.X` null → cascade preserves `candidate.X` (honor-or-fallthrough).
 *  2. **WatermarkSentinels exemption (albumArtist + genre):** these two axes wholesale-write
 *     `result.X` regardless of `candidate.X` — the extractor's null is a CENSORING act per
 *     decoder-boundary doctrine (per `WatermarkSentinels.{albumArtist,genre}OrNull`).
 *     A cascade on these two axes would preserve MS-seeded watermark strings on the DJ-pool
 *     cohort (Errant P0 at gate close — `bpm IS NULL` and four other predicate arms admit
 *     watermark-bearing rows the Samsung-echo arm does not, see WatermarkSentinels.kt KDoc).
 *     The wholesale-write guarantees watermarks are stripped on every sync.
 *
 * Logis P0-B reflight anchor: `candidate.artist = "Richard D. James"` is explicitly NOT
 * equal to `candidate.albumArtist = "Aphex Twin"` under TRIM+LOWER — the sibling-equality
 * predicate arm of `tagEnrichmentCandidates` cannot fire, keeping this row in the
 * enrichment queue without conflating cascade-arm and predicate-arm tests.
 */
class EnrichTagsCascadeNonIdentityArmTest {

    // ─────────────────────────────────────────────────────────────────────────
    // Local projections — shape-test data classes that mirror the fields
    // exercised by the cascade, without importing Android-tier Room entities.
    // ─────────────────────────────────────────────────────────────────────────

    /** Mirrors the tag-axis subset of [SongDao.TagEnrichmentCandidate]. */
    private data class CandidateShape(
        val albumArtist: String?,
        val artist: String,
        val genre: String?,
        val composer: String?,
        val compilation: Boolean?,
        val bpm: Int?,
        val initialKey: String?,
    )

    /** Mirrors the tag-axis subset of a [TagWitnessResult] / [TrackMetadata] result. */
    private data class ResultShape(
        val albumArtist: String?,
        val genre: String?,
        val composer: String?,
        val compilation: Boolean?,
        val bpm: Int?,
        val initialKey: String?,
    )

    /** Six-axis cascade — transcribes the expression at LibrarySyncManager.enrichTagsParallel. */
    private data class CascadeOutput(
        val albumArtist: String?,
        val genre: String?,
        val composer: String?,
        val compilation: Boolean?,
        val bpm: Int?,
        val initialKey: String?,
    )

    /**
     * Rev3 (post-Errant P0): WatermarkSentinels exemption on albumArtist + genre
     * (wholesale-write, NOT cascade). Cascade applies only to the four remaining axes.
     * Transcribes the expression at `LibrarySyncManager.enrichTagsParallel`'s
     * `TagEnrichmentUpdate` ctor (line numbers float as KDoc evolves — the
     * `production_cascade_shape_at_enrichTagsParallel_matches_rev3_contract` test below
     * is the rot-immune source-grep witness).
     */
    private fun cascade(result: ResultShape, candidate: CandidateShape): CascadeOutput =
        CascadeOutput(
            albumArtist = result.albumArtist,                          // wholesale — WatermarkSentinels exemption
            genre = result.genre,                                       // wholesale — WatermarkSentinels exemption
            composer = result.composer ?: candidate.composer,
            compilation = result.compilation ?: candidate.compilation,
            bpm = result.bpm ?: candidate.bpm,
            initialKey = result.initialKey ?: candidate.initialKey,
        )

    // ─────────────────────────────────────────────────────────────────────────
    // Test
    // ─────────────────────────────────────────────────────────────────────────

    /**
     * I-CT-2 + Charter A1.3 non-identity arm on the FOUR cascaded axes:
     *  - `candidate.composer` is non-null ("Aphex Twin") and `result.composer` is null
     *    → cascade preserves "Aphex Twin" (honor-or-fallthrough).
     *  - `result.bpm` is non-null (140) and `candidate.bpm` is null
     *    → cascade passes through the extractor value (identity arm).
     *  - All other cascaded axes null on both sides → output null.
     *
     * `candidate.artist = "Richard D. James"` is NOT TRIM+LOWER-equal to `candidate.albumArtist`
     * per Logis P0-B reflight anchor — sibling-equality predicate cannot fire.
     */
    @Test
    fun cascade_preserves_candidate_when_result_is_null_per_A1_3() {
        val candidate = CandidateShape(
            albumArtist = "Aphex Twin",
            artist = "Richard D. James",   // explicitly NOT equal to albumArtist under TRIM+LOWER
            genre = null,
            composer = "Aphex Twin",
            compilation = null,
            bpm = null,
            initialKey = null,
        )
        val result = ResultShape(
            albumArtist = null,
            genre = null,
            composer = null,
            compilation = null,
            bpm = 140,
            initialKey = null,
        )

        val out = cascade(result, candidate)

        assertEquals(
            "A1.3 honor-or-fallthrough: candidate.composer='Aphex Twin' must be preserved " +
                "when result.composer is null (non-identity arm).",
            "Aphex Twin",
            out.composer,
        )
        assertEquals(
            "Extractor-supplied bpm must pass through when candidate.bpm is null (identity arm).",
            140,
            out.bpm,
        )
        assertNull("compilation: both null → output null", out.compilation)
        assertNull("initialKey: both null → output null", out.initialKey)
    }

    /**
     * WatermarkSentinels exemption — albumArtist + genre wholesale-write regression guard.
     *
     * Rev3 P0 closure (Errant gate-close): when MediaStore verbatim-stamps a watermark
     * string into songs.albumArtist (Tier 1 capable-bypass path skips Annalist +
     * WatermarkSentinels) and the predicate's non-Samsung-echo arms (bpm IS NULL, etc.)
     * admit the row, the extractor's WatermarkSentinels.albumArtistOrNull returns null
     * as a censoring act. The wholesale-write at the cascade site MUST clear the watermark
     * from the row by writing null, NOT cascade-preserve it.
     *
     * A future silent edit re-introducing the `?:` cascade on albumArtist or genre would
     * reverse WatermarkSentinels' decoder-boundary censoring on the entire DJ-pool cohort.
     * This test catches that regression.
     */
    @Test
    fun watermark_axes_wholesale_write_strips_ms_seeded_watermark() {
        val candidate = CandidateShape(
            albumArtist = "qobuz.com",          // MS-seeded watermark (Tier 1 verbatim-stamp)
            artist = "Daft Punk",                // NOT TRIM+LOWER-equal to albumArtist
            genre = "heydj.pro",                 // MS-seeded watermark on the genre axis
            composer = null,
            compilation = null,
            bpm = null,                          // bpm IS NULL admits the row via predicate arm
            initialKey = null,
        )
        val result = ResultShape(
            albumArtist = null,                  // WatermarkSentinels.albumArtistOrNull → null (censoring)
            genre = null,                        // WatermarkSentinels.genreOrNull → null (censoring)
            composer = null,
            compilation = null,
            bpm = 128,
            initialKey = null,
        )

        val out = cascade(result, candidate)

        assertNull(
            "WatermarkSentinels exemption: result.albumArtist=null is a CENSORING act per " +
                "decoder-boundary doctrine — wholesale-write MUST clear candidate.albumArtist " +
                "('qobuz.com') from the row. A cascade here would re-introduce the watermark.",
            out.albumArtist,
        )
        assertNull(
            "WatermarkSentinels exemption: result.genre=null is a CENSORING act per " +
                "decoder-boundary doctrine — wholesale-write MUST clear candidate.genre " +
                "('heydj.pro'). A cascade here would re-introduce the watermark.",
            out.genre,
        )
        assertEquals(
            "Cascade on the four non-watermark axes still applies: extractor-supplied bpm passes through.",
            128,
            out.bpm,
        )
    }

    /**
     * Production-shape source-grep witness (Scrutator P2 absorption):
     *
     * The two preceding tests transcribe the cascade locally. A future silent edit that
     * removes the `?:`-cascade from production code (or re-introduces it on the
     * WatermarkSentinels-exempt axes) would not fail those tests because the locally-
     * modeled `cascade()` function is the test's reference, not the production code.
     *
     * This third test asserts the production expression shape at
     * `LibrarySyncManager.enrichTagsParallel` matches the rev3 contract:
     *  - albumArtist + genre: wholesale-write (NO `?:`)
     *  - composer + compilation + bpm + initialKey: `?:`-cascade against `candidate.X`
     *
     * Source-grep witness on the production code body — same pattern as
     * [MediaAnnalistBuildEntityCoalescedEnrichmentSourceGrepTest].
     */
    @Test
    fun production_cascade_shape_at_enrichTagsParallel_matches_rev3_contract() {
        val body = readEnrichTagsParallelBody()

        assertTrue(
            "Rev3 contract: `albumArtist = result.albumArtist,` wholesale-write (NO ?:) — " +
                "WatermarkSentinels exemption per Errant gate-close P0 absorption.",
            body.contains("albumArtist = result.albumArtist,"),
        )
        assertTrue(
            "Rev3 contract: `genre = result.genre,` wholesale-write (NO ?:) — " +
                "WatermarkSentinels exemption per Errant gate-close P0 absorption.",
            body.contains("genre = result.genre,"),
        )
        assertTrue(
            "Rev3 contract: `composer = result.composer ?: candidate.composer,` cascade.",
            body.contains("composer = result.composer ?: candidate.composer,"),
        )
        assertTrue(
            "Rev3 contract: `compilation = result.compilation ?: candidate.compilation,` cascade.",
            body.contains("compilation = result.compilation ?: candidate.compilation,"),
        )
        assertTrue(
            "Rev3 contract: `bpm = result.bpm ?: candidate.bpm,` cascade.",
            body.contains("bpm = result.bpm ?: candidate.bpm,"),
        )
        assertTrue(
            "Rev3 contract: `initialKey = result.initialKey ?: candidate.initialKey,` cascade.",
            body.contains("initialKey = result.initialKey ?: candidate.initialKey,"),
        )

        // Regression-guard for the Errant-discovered P0 — these two patterns are EXACTLY
        // the cascades that would silently reverse WatermarkSentinels' censoring.
        assertFalse_(
            "Rev3 contract: `albumArtist = result.albumArtist ?: candidate.albumArtist` MUST NOT " +
                "appear — that pattern is the Errant P0 watermark-survival regression.",
            body.contains("albumArtist = result.albumArtist ?: candidate.albumArtist"),
        )
        assertFalse_(
            "Rev3 contract: `genre = result.genre ?: candidate.genre` MUST NOT appear — " +
                "that pattern is the Errant P0 watermark-survival regression on the genre axis.",
            body.contains("genre = result.genre ?: candidate.genre"),
        )
    }

    // Local shim to avoid an extra import.
    private fun assertFalse_(message: String, condition: Boolean) {
        assertTrue(message, !condition)
    }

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

    private fun readEnrichTagsParallelBody(): String {
        val source = readLibrarySyncManagerSource()
        // Production visibility is `internal` (Patient Witness / Wider Witness call seam);
        // a prior rev2 of this test anchored on `private` and the third test method dead-
        // throw'd at runtime. Post-commit Logis Veritas P0 absorption.
        val anchor = "internal suspend fun enrichTagsParallel("
        val anchorIdx = source.indexOf(anchor)
        check(anchorIdx >= 0) {
            "`$anchor` anchor not found in LibrarySyncManager.kt — function renamed or removed."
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
        throw IllegalStateException("Matching `}` not found for $anchor.")
    }
}
