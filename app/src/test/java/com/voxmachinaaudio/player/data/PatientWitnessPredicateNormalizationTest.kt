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

/**
 * Unit tests for the Patient Witness DAO predicate normalization invariant (P-I7).
 *
 * The [SongDao.tagEnrichmentCandidates] SQL predicate compares album-artist to artist
 * via `TRIM(LOWER(albumArtist)) = TRIM(LOWER(artist))`. These tests verify the
 * pure-Kotlin equivalent of that normalization so the predicate's intended semantics
 * are documented and executable independently of Room/SQLite:
 *
 *  - **Case divergence (P-I7 ASCII range):** `"Hans Zimmer"` vs `"hans zimmer"`
 *    → must match after LOWER().
 *  - **Whitespace divergence (P-I7):** `"Hans Zimmer"` vs `"hans zimmer "` (trailing
 *    space on albumArtist, as emitted by some Samsung MS encoders)
 *    → must match after TRIM() + LOWER().
 *  - **Exact equality:** identical strings → must match.
 *  - **Null albumArtist:** `IS NULL` arm of the predicate → eligible (null passes the
 *    first clause unconditionally). Tested at the Kotlin level as `null` input.
 *  - **Genuinely different album-artist:** `"Hans Zimmer"` artist vs `"Dark Knight OST"`
 *    albumArtist → must NOT match (enrichment not needed, row correctly excluded).
 *
 * **SQLite ASCII-only limitation (P-I7):** SQLite's built-in `LOWER()` lowercases only
 * ASCII A–Z (codepoints 65–90). Non-ASCII case divergence — e.g., Turkish capital İ
 * (U+0130) vs lowercase i — will NOT match the predicate. These tests deliberately stay
 * within the ASCII range where LOWER() is authoritative. The Unicode edge case is a
 * forward-watch item, not a defect: the failure mode is silent under-fire (row not
 * re-extracted), not incorrect data written.
 *
 * Rite of the Patient Witness — Edit 0 (P-I7).
 */
class PatientWitnessPredicateNormalizationTest {

    /**
     * Pure-Kotlin simulation of the SQLite predicate arm:
     * `TRIM(LOWER(albumArtist)) = TRIM(LOWER(artist))`
     *
     * Returns true when the two strings, after trim + lowercase, are equal.
     * This is the equality arm of the predicate; null handling is separate (null ≡ IS NULL).
     */
    private fun predicateEqualityArm(albumArtist: String?, artist: String): Boolean {
        if (albumArtist == null) return false // handled by IS NULL arm
        return albumArtist.trim().lowercase() == artist.trim().lowercase()
    }

    /**
     * Full predicate simulation: first clause (albumArtist IS NULL OR equality arm).
     * The second clause (lastEnrichedDateModified gate) is orthogonal and not tested here.
     */
    private fun predicateFirstClause(albumArtist: String?, artist: String): Boolean {
        return albumArtist == null || predicateEqualityArm(albumArtist, artist)
    }

    // ─────────────────────────────────────────────────────────────────────────────
    // P-I7 test fixture: artist = "Hans Zimmer", albumArtist = "hans zimmer "
    // (trailing space + lowercase — must match per P-I7 normalization requirement)
    // ─────────────────────────────────────────────────────────────────────────────

    @Test
    fun `trailing_space_and_case_divergence_in_albumArtist_matches_predicate`() {
        val artist = "Hans Zimmer"
        val albumArtist = "hans zimmer " // trailing space, all lowercase
        assertTrue(
            "Predicate must match when albumArtist differs only in case and trailing whitespace",
            predicateFirstClause(albumArtist, artist),
        )
    }

    @Test
    fun `leading_space_in_albumArtist_matches_predicate`() {
        val artist = "Hans Zimmer"
        val albumArtist = " Hans Zimmer"
        assertTrue(
            "Predicate must match when albumArtist has leading whitespace only",
            predicateFirstClause(albumArtist, artist),
        )
    }

    @Test
    fun `both_sides_lowercase_matches_predicate`() {
        val artist = "hans zimmer"
        val albumArtist = "hans zimmer"
        assertTrue(
            "Identical lowercase values must match",
            predicateFirstClause(albumArtist, artist),
        )
    }

    @Test
    fun `exact_match_passes_predicate`() {
        val artist = "Hans Zimmer"
        val albumArtist = "Hans Zimmer"
        assertTrue(
            "Exact-match values must satisfy the predicate",
            predicateFirstClause(albumArtist, artist),
        )
    }

    @Test
    fun `null_albumArtist_satisfies_first_clause`() {
        // IS NULL arm — row is always a candidate when albumArtist is absent.
        assertTrue(
            "NULL albumArtist must satisfy the first predicate clause (IS NULL arm)",
            predicateFirstClause(albumArtist = null, artist = "Hans Zimmer"),
        )
    }

    // ─────────────────────────────────────────────────────────────────────────────
    // Rows that must NOT match (genuinely different album-artist → not a candidate)
    // ─────────────────────────────────────────────────────────────────────────────

    @Test
    fun `genuinely_different_albumArtist_does_not_match_predicate`() {
        val artist = "Hans Zimmer"
        val albumArtist = "Dark Knight OST"
        assertFalse(
            "Genuinely different albumArtist must NOT satisfy the predicate",
            predicateFirstClause(albumArtist, artist),
        )
    }

    @Test
    fun `various_artists_does_not_match_single_artist`() {
        val artist = "John Williams"
        val albumArtist = "Various Artists"
        assertFalse(
            "Various Artists albumArtist must NOT match a specific artist",
            predicateFirstClause(albumArtist, artist),
        )
    }

    // ─────────────────────────────────────────────────────────────────────────────
    // Samsung MS echo pattern — artist echoed into albumArtist verbatim
    // This is the dominant Tier 1 cohort the predicate targets (P-I2).
    // ─────────────────────────────────────────────────────────────────────────────

    @Test
    fun `samsung_echo_pattern_exact_echo_matches_predicate`() {
        // Samsung writes artist value verbatim into ALBUM_ARTIST when Vorbis
        // ALBUMARTIST tag is absent — exact-string echo.
        val artist = "Daft Punk"
        val albumArtist = "Daft Punk"
        assertTrue(
            "Samsung echo (exact verbatim copy) must match the predicate",
            predicateFirstClause(albumArtist, artist),
        )
    }

    @Test
    fun `samsung_echo_pattern_with_case_shift_matches_predicate`() {
        // Some OEM paths lowercase when writing to ALBUM_ARTIST column.
        val artist = "Daft Punk"
        val albumArtist = "daft punk"
        assertTrue(
            "Samsung echo (lowercased copy) must match the predicate",
            predicateFirstClause(albumArtist, artist),
        )
    }
}
