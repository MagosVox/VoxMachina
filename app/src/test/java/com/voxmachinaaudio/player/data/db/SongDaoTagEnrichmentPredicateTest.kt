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

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for the Wider Witness DAO predicate (C-I11 + Path A coverage).
 *
 * The [SongDao.tagEnrichmentCandidates] SQL predicate has the post-rite shape (Path A,
 * Regent ruling 2026-05-31):
 *
 * ```sql
 * (lastEnrichedDateModified IS NULL OR lastEnrichedDateModified != dateModified)
 * AND
 * (albumArtist IS NULL
 *   OR TRIM(LOWER(albumArtist)) = TRIM(LOWER(artist))
 *   OR genre IS NULL
 *   OR composer IS NULL
 *   OR compilation IS NULL
 *   OR bpm IS NULL
 *   OR initialKey IS NULL)
 * ```
 *
 * These tests are pure-Kotlin simulations of the predicate's semantics (no Room
 * in-memory DB, no androidTest). They mirror the canonical pattern established by
 * [PatientWitnessPredicateNormalizationTest] in the sibling `data` package.
 *
 * Coverage:
 *  - **Sub-case (a) sentinel-matched:** all six tag axes NULL + sentinel matches dateModified
 *    → row is NOT a candidate (sentinel gate blocks the AND short-circuit regardless of
 *    tag-axis state). See [all_six_axes_null_with_sentinel_equal_is_NOT_candidate].
 *  - **Sub-case (a) corrected:** all six tag axes NULL + sentinel NULL (first visit /
 *    migration reset) → row IS a candidate (any-null fires through to the tag-axis arm).
 *    See [all_six_axes_null_with_sentinel_null_is_candidate].
 *  - **Sub-case (b):** all six tag axes filled + sentinel matches → NOT a candidate.
 *  - **Sub-case (c):** all six tag axes filled + sentinel mismatch → NOT a candidate
 *    (sentinel fires but tag-axis clause AND-conjunct fails — the seven-arm clause
 *    requires at least one axis-arm to also fire).
 *  - **Sub-case (d):** Wider-Witness re-entry (post-Witnessed-Wire squash) —
 *    Patient-Witness-enriched row with sentinel NULL (squashed MIGRATION_23_24
 *    lands the column at NULL by default for pre-existing v23 rows) + five new
 *    columns NULL → candidate.
 *  - **Samsung-echo sub-cases (e/f/g):** Path A sibling-equality restoration coverage.
 *  - **Turkish İ sub-case (h):** P-I7 known-limitation documentation.
 *
 * **P-I7 ASCII-only `LOWER()` limitation (verbatim from SongDao KDoc):** SQLite's
 * built-in `LOWER()` lowercases only ASCII A–Z (codepoints 65–90). The Turkish İ
 * (U+0130) sub-case (h) documents this known cohort gap; the failure mode is silent
 * under-fire on the sibling-equality arm only — no incorrect data is written. A
 * future *Rite of the Unicode Normalized Predicate* could escalate to ICU-backed
 * normalisation.
 *
 * Rite of the Wider Witness — C-I11 + Path A (sibling-equality restoration).
 *
 * **Rite of the Marked Pressing — Gate 1:** the tag-axis clause widens a second time,
 * eleven arms to thirteen, for `albumBarcode`/`recordLabel` — the same two-part
 * mechanism (predicate arms + migration-body sentinel reset) as the Sundered Pressing
 * widening above, exercised again. See the `MP_*` tests at the tail of this file.
 *
 * **Campaign A (Rite of the Answered Witness) — Tier beta, Gate 3:** the tag-axis
 * clause widens a THIRD time, thirteen arms to twenty, for `isrc` (the A-G2
 * carried obligation) plus the six new beta columns `releaseDate`/`style`/`country`/
 * `producer`/`engineer`/`mixer` — the same two-part mechanism (predicate arms +
 * migration-body sentinel reset, via `AppDatabase.addAnsweredWitnessTierBetaSchema`
 * called from `MIGRATION_33_34`) as the Sundered Pressing and Marked Pressing
 * widenings above. See the `AW_*` tests at the tail of this file.
 */
class SongDaoTagEnrichmentPredicateTest {

    // ─────────────────────────────────────────────────────────────────────────
    // Predicate-arm helpers — pure-Kotlin mirrors of the SQL predicate body
    // ─────────────────────────────────────────────────────────────────────────

    /** Mirrors SQL `LOWER()` for the ASCII range only (per P-I7 SQLite behaviour). */
    private fun sqliteAsciiLower(s: String): String =
        s.map { c -> if (c in 'A'..'Z') c + 32 else c }.joinToString("")

    /** Mirrors `TRIM(LOWER(albumArtist)) = TRIM(LOWER(artist))` under SQLite ASCII LOWER(). */
    private fun siblingEquality(albumArtist: String?, artist: String): Boolean {
        if (albumArtist == null) return false // sibling-equality arm handles only non-null
        return sqliteAsciiLower(albumArtist).trim() == sqliteAsciiLower(artist).trim()
    }

    /** Mirrors the sentinel-gate clause (first top-level AND-conjunct). */
    private fun sentinelGate(lastEnrichedDateModified: Long?, dateModified: Long): Boolean =
        lastEnrichedDateModified == null || lastEnrichedDateModified != dateModified

    /**
     * Mirrors the tag-axis clause (second top-level AND-conjunct, Path A).
     *
     * **Rite of the Sundered Pressing — Gate 1:** widened from seven arms to eleven —
     * four new `IS NULL` arms for `albumMbid`/`albumMedia`/`albumVersion`/
     * `albumCatalogNumber` appended, mirroring how the Wider Witness rite appended five
     * arms for its own new axes.
     *
     * **Rite of the Marked Pressing — Gate 1:** widened again, eleven arms to thirteen
     * — two new `IS NULL` arms for `albumBarcode`/`recordLabel` appended, mirroring the
     * same discipline.
     *
     * **Campaign A (Rite of the Answered Witness) — Tier beta, Gate 3:** widened a
     * third time, thirteen arms to twenty — seven new `IS NULL` arms for `isrc`/
     * `releaseDate`/`style`/`country`/`producer`/`engineer`/`mixer` appended,
     * mirroring the same discipline.
     */
    private fun tagAxisClause(
        albumArtist: String?,
        artist: String,
        genre: String?,
        composer: String?,
        compilation: Int?,
        bpm: Int?,
        initialKey: String?,
        albumMbid: String?,
        albumMedia: String?,
        albumVersion: String?,
        albumCatalogNumber: String?,
        albumBarcode: String?,
        recordLabel: String?,
        isrc: String?,
        releaseDate: String?,
        style: String?,
        country: String?,
        producer: String?,
        engineer: String?,
        mixer: String?,
    ): Boolean {
        return albumArtist == null ||
            siblingEquality(albumArtist, artist) ||
            genre == null ||
            composer == null ||
            compilation == null ||
            bpm == null ||
            initialKey == null ||
            albumMbid == null ||
            albumMedia == null ||
            albumVersion == null ||
            albumCatalogNumber == null ||
            albumBarcode == null ||
            recordLabel == null ||
            isrc == null ||
            releaseDate == null ||
            style == null ||
            country == null ||
            producer == null ||
            engineer == null ||
            mixer == null
    }

    /** Full predicate: both top-level clauses AND-ed. */
    private fun isCandidate(
        lastEnrichedDateModified: Long?,
        dateModified: Long,
        albumArtist: String?,
        artist: String,
        genre: String?,
        composer: String?,
        compilation: Int?,
        bpm: Int?,
        initialKey: String?,
        albumMbid: String? = null,
        albumMedia: String? = null,
        albumVersion: String? = null,
        albumCatalogNumber: String? = null,
        albumBarcode: String? = null,
        recordLabel: String? = null,
        isrc: String? = null,
        releaseDate: String? = null,
        style: String? = null,
        country: String? = null,
        producer: String? = null,
        engineer: String? = null,
        mixer: String? = null,
    ): Boolean =
        sentinelGate(lastEnrichedDateModified, dateModified) &&
            tagAxisClause(
                albumArtist, artist, genre, composer, compilation, bpm, initialKey,
                albumMbid, albumMedia, albumVersion, albumCatalogNumber,
                albumBarcode, recordLabel,
                isrc, releaseDate, style, country, producer, engineer, mixer,
            )

    // ─────────────────────────────────────────────────────────────────────────
    // C-I11 sub-case (a) — split into two corrected sub-cases:
    //   (a) sentinel-matched: all six tag axes NULL + sentinel matches dateModified
    //       → row is NOT a candidate (sentinel gate blocks the AND short-circuit
    //       regardless of tag-axis state).
    //   (a) corrected: all six tag axes NULL + sentinel NULL (first visit /
    //       migration reset) → row IS a candidate (any-null fires through to
    //       the tag-axis arm).
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    fun `all_six_axes_null_with_sentinel_equal_is_NOT_candidate`() {
        // Sentinel gate fails when lastEnrichedDateModified equals dateModified.
        // The seven-arm tag-axis clause fires (albumArtist IS NULL), but the AND
        // is short-circuited by the sentinel gate.
        assertFalse(
            "Sentinel gate must block re-enrichment when the row is sentinel-matched",
            isCandidate(
                lastEnrichedDateModified = 12345L,
                dateModified = 12345L,
                albumArtist = null,
                artist = "Hans Zimmer",
                genre = null,
                composer = null,
                compilation = null,
                bpm = null,
                initialKey = null,
            ),
        )
    }

    @Test
    fun `all_six_axes_null_with_sentinel_null_is_candidate`() {
        // C-I11 (a) corrected: sentinel-null IS the trigger for first-visit
        // re-enrichment. All six axes null + sentinel null → candidate.
        assertTrue(
            "Sentinel IS NULL + any tag axis null must fire as a candidate",
            isCandidate(
                lastEnrichedDateModified = null,
                dateModified = 12345L,
                albumArtist = null,
                artist = "Hans Zimmer",
                genre = null,
                composer = null,
                compilation = null,
                bpm = null,
                initialKey = null,
            ),
        )
    }

    // ─────────────────────────────────────────────────────────────────────────
    // C-I11 sub-case (b) — all six tag axes filled + sentinel matches → NOT candidate
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    fun `all_six_axes_filled_and_sentinel_matches_is_NOT_candidate`() {
        assertFalse(
            "Fully-enriched row with matching sentinel must NOT re-enter the candidate set",
            isCandidate(
                lastEnrichedDateModified = 12345L,
                dateModified = 12345L,
                albumArtist = "Hans Zimmer",
                artist = "Hans Zimmer Orchestra", // genuinely different — sibling-equality fails
                genre = "Soundtrack",
                composer = "Hans Zimmer",
                compilation = 0,
                bpm = 120,
                initialKey = "Am",
            ),
        )
    }

    // ─────────────────────────────────────────────────────────────────────────
    // C-I11 sub-case (c) — all six tag axes filled + sentinel mismatch.
    // Sentinel gate fires (file edited); tag-axis clause requires at least one
    // axis-arm to also fire. With all six axes filled AND sibling-equality false,
    // ALL seven arms of the tag-axis clause fail → NOT a candidate.
    //
    // The post-rite semantics: sentinel-mismatch alone does NOT re-enter the row.
    // A file edit only triggers re-enrichment when it leaves at least one tag axis
    // missing OR creates a Samsung-echo. This is the deliberate post-Wider-Witness
    // behaviour — sentinel mismatch is necessary but not sufficient.
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    fun `all_six_axes_filled_with_sentinel_mismatch_but_no_axis_arm_fires_is_NOT_candidate`() {
        assertFalse(
            "Sentinel mismatch alone (without any axis-arm firing) must NOT re-enter the row",
            isCandidate(
                lastEnrichedDateModified = 12345L,
                dateModified = 99999L, // file edited after last enrichment
                albumArtist = "Dark Knight OST",
                artist = "Hans Zimmer", // sibling-equality false (genuinely different)
                genre = "Soundtrack",
                composer = "Hans Zimmer",
                compilation = 0,
                bpm = 120,
                initialKey = "Am",
                // Rite of the Sundered Pressing — Gate 1: this test's "all axes filled,
                // no axis arm fires" premise now spans all ELEVEN arms, so the four new
                // discriminators must also be non-null to preserve the original intent.
                albumMbid = "mb-release-id-existing",
                albumMedia = "CD",
                albumVersion = "Original Pressing",
                albumCatalogNumber = "CAT-EXISTING",
                // Rite of the Marked Pressing — Gate 1: premise now spans all THIRTEEN
                // arms, so the two new fields must also be non-null.
                albumBarcode = "0888072364893",
                recordLabel = "Sub Pop",
                // Campaign A (Rite of the Answered Witness) — Tier beta, Gate 3: premise
                // now spans all TWENTY arms, so the seven new fields must also be non-null.
                isrc = "USRC17607839",
                releaseDate = "2008-07-18",
                style = "Soundtrack",
                country = "US",
                producer = "Hans Zimmer",
                engineer = "Alan Meyerson",
                mixer = "Alan Meyerson",
            ),
        )
    }

    // ─────────────────────────────────────────────────────────────────────────
    // C-I11 sub-case (d) — Wider-Witness re-entry. Pre-squash this was the
    // "MIGRATION_24_25 sentinel-reset re-entry" case; post-Witnessed-Wire squash,
    // the same predicate condition is reached because the squashed MIGRATION_23_24
    // adds `lastEnrichedDateModified` at NULL for every existing v23 row (the
    // explicit UPDATE-to-NULL reset is unnecessary when the column doesn't pre-exist).
    // Sentinel-null fires AND any-null on the five new axes fires → candidate.
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    fun `wider_witness_re_entry_patient_witness_enriched_row_is_candidate`() {
        assertTrue(
            "Wider-Witness re-entry row (sentinel null from squashed migration, five new axes null) " +
                "must enter the candidate set",
            isCandidate(
                lastEnrichedDateModified = null, // squashed MIGRATION_23_24 lands NULL by default
                dateModified = 12345L,
                albumArtist = "Hans Zimmer", // already populated by Patient Witness
                artist = "Hans Zimmer",
                genre = null,
                composer = null,
                compilation = null,
                bpm = null,
                initialKey = null,
            ),
        )
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Samsung-echo sub-case (e) — all 6 axes filled, sentinel matches.
    // Sentinel gate prevents selection. Path A sibling-equality arm would fire,
    // but the sentinel gate blocks first.
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    fun `samsung_echo_with_sentinel_matched_is_NOT_candidate`() {
        assertFalse(
            "Samsung-echo row with matching sentinel must NOT re-enrich — sentinel gate blocks " +
                "perpetual re-walk per Path A rationale",
            isCandidate(
                lastEnrichedDateModified = 12345L,
                dateModified = 12345L,
                albumArtist = "Daft Punk", // echoed verbatim from artist
                artist = "Daft Punk",
                genre = "Electronic",
                composer = "Thomas Bangalter",
                compilation = 0,
                bpm = 120,
                initialKey = "F#m",
            ),
        )
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Samsung-echo sub-case (f) — all 6 axes filled, sentinel mismatch (file edited).
    // Sentinel-mismatch fires AND sibling-equality fires (verbatim echo).
    // → candidate. Path A restoration verified — this is the load-bearing case.
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    fun `samsung_echo_with_sentinel_mismatch_fires_sibling_equality_arm_path_A`() {
        assertTrue(
            "Path A: Samsung-echo with sentinel-mismatch (file edited) MUST re-enter via " +
                "sibling-equality arm — the post-edit re-tag may have written real albumArtist",
            isCandidate(
                lastEnrichedDateModified = 12345L,
                dateModified = 99999L, // file edited
                albumArtist = "Daft Punk", // still echoed
                artist = "Daft Punk",
                genre = "Electronic",
                composer = "Thomas Bangalter",
                compilation = 0,
                bpm = 120,
                initialKey = "F#m",
            ),
        )
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Samsung-echo sub-case (g) — trailing whitespace + case shift in albumArtist
    // ("hans zimmer ") vs artist ("Hans Zimmer") + sentinel mismatch → candidate.
    // Verifies TRIM + LOWER normalisation on the sibling-equality arm under Path A.
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    fun `samsung_echo_with_trim_lower_normalised_match_fires_sibling_equality`() {
        assertTrue(
            "Path A: sibling-equality arm must match after TRIM+LOWER normalisation " +
                "(Samsung MS encoders sometimes emit trailing space + lowercase)",
            isCandidate(
                lastEnrichedDateModified = 12345L,
                dateModified = 99999L,
                albumArtist = "hans zimmer ", // trailing space + lowercase
                artist = "Hans Zimmer",
                genre = "Soundtrack",
                composer = "Hans Zimmer",
                compilation = 0,
                bpm = 120,
                initialKey = "Am",
            ),
        )
    }

    // ─────────────────────────────────────────────────────────────────────────
    // P-I7 sub-case (h) — Turkish İ case-divergence between artist and albumArtist
    // + sentinel mismatch + all 6 axes filled → NOT a candidate.
    //
    // This is the KNOWN-LIMITATION cohort per P-I7: SQLite's `LOWER()` lowercases
    // only ASCII A–Z. Turkish capital İ (U+0130) vs Turkish lowercase i is a
    // non-ASCII case divergence that the SQLite predicate cannot normalise.
    // Failure mode: silent under-fire (row not re-extracted via sibling-equality
    // arm). No incorrect data is written; the row simply remains un-enriched on
    // this one arm. Forward-watch: *Rite of the Unicode Normalized Predicate*.
    //
    // Per Path A KDoc, this is documented behaviour, not a defect. The test
    // exists to LOCK that behaviour so any future amendment to the predicate
    // (e.g., switching to ICU normalisation) updates this expectation deliberately.
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    fun `turkish_capital_I_case_divergence_does_NOT_fire_sibling_equality_per_P_I7`() {
        // P-I7 documented limitation: SQLite ASCII-only LOWER() cannot normalise
        // Turkish İ (U+0130). With all axes filled AND sentinel mismatch,
        // the sentinel gate fires but no tag-axis arm fires — row stays un-enriched.
        assertFalse(
            "P-I7: Turkish capital İ vs lowercase i must NOT match under SQLite ASCII LOWER() " +
                "— sibling-equality arm silently misses this cohort by design",
            isCandidate(
                lastEnrichedDateModified = 12345L,
                dateModified = 99999L,
                albumArtist = "ibrahim tatlıses",
                artist = "İbrahim Tatlıses",
                genre = "Türk Sanat Müziği",
                composer = "İbrahim Tatlıses",
                compilation = 0,
                bpm = 90,
                initialKey = "Dm",
                // Rite of the Sundered Pressing — Gate 1: preserve "all axes filled" premise
                // across all eleven arms.
                albumMbid = "mb-release-id-existing",
                albumMedia = "CD",
                albumVersion = "Original Pressing",
                albumCatalogNumber = "CAT-EXISTING",
                // Rite of the Marked Pressing — Gate 1: preserve "all axes filled" premise
                // across all thirteen arms.
                albumBarcode = "0888072364893",
                recordLabel = "Sub Pop",
                // Campaign A (Rite of the Answered Witness) — Tier beta, Gate 3: preserve
                // "all axes filled" premise across all twenty arms.
                isrc = "TRC123456789",
                releaseDate = "2005",
                style = "Türk Sanat Müziği",
                country = "Turkey",
                producer = "İbrahim Tatlıses",
                engineer = "İbrahim Tatlıses",
                mixer = "İbrahim Tatlıses",
            ),
        )
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Rite of the Sundered Pressing — Gate 1 (Scrutator P0 regression guard).
    //
    // **Load-bearing case:** an already-enriched PRE-RITE row, POST-MIGRATION —
    // `MIGRATION_25_27` resets `lastEnrichedDateModified` to NULL for every existing
    // row in the same migration that adds the four discriminator columns (see
    // AppDatabase.MIGRATION_25_27 KDoc). Sentinel NULL fires the sentinel gate; the
    // four new `IS NULL` tag-axis arms (all four discriminator columns land NULL —
    // no pre-existing carrier) fire the tag-axis clause. Both top-level AND-conjuncts
    // fire → candidate. This is the two-part mechanism (migration sentinel reset +
    // predicate widening) that actually closes the non-delivery gap — NEITHER half
    // alone is sufficient (a matched-sentinel variant of this same row would be
    // correctly EXCLUDED regardless of how many tag-axis arms fire, since the two
    // top-level clauses are AND-ed — see the sibling negative-control test below).
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    fun `SP_already_enriched_pre_rite_row_post_migration_sentinel_reset_IS_re_admitted`() {
        assertTrue(
            "Scrutator P0: an already-enriched row, POST the MIGRATION_25_27 sentinel " +
                "reset (lastEnrichedDateModified = NULL), whose four NEW discriminator " +
                "columns are NULL (migration default) MUST re-enter the candidate set — " +
                "otherwise the installed base never receives the four new axes",
            isCandidate(
                lastEnrichedDateModified = null, // MIGRATION_25_27 sentinel reset, not sentinel-matched
                dateModified = 12345L,
                albumArtist = "Soda Stereo",
                artist = "Gustavo Cerati",
                genre = "Rock en Español",
                composer = "Gustavo Cerati",
                compilation = 0,
                bpm = 96,
                initialKey = "Em",
                // Four new columns: NULL, as every migrated pre-rite row lands (no
                // pre-existing carrier for these axes).
                albumMbid = null,
                albumMedia = null,
                albumVersion = null,
                albumCatalogNumber = null,
            ),
        )
    }

    @Test
    fun `SP_already_enriched_row_with_sentinel_STILL_MATCHED_is_NOT_candidate_even_with_null_discriminators`() {
        // Negative control (the bug this rite's Gate-1 implementation caught and
        // corrected): a matched sentinel excludes the row regardless of how many
        // tag-axis arms — including the four new discriminator arms — would fire.
        // The two top-level clauses are AND-ed; sentinel gate is necessary. This
        // is exactly why MIGRATION_25_27 MUST reset the sentinel, not rely on the
        // widened predicate alone.
        assertFalse(
            "A sentinel-MATCHED row must NOT re-enter even when all four new " +
                "discriminator columns are NULL — the sentinel gate is a hard AND-" +
                "conjunct, not bypassable by tag-axis arms",
            isCandidate(
                lastEnrichedDateModified = 12345L,
                dateModified = 12345L, // sentinel MATCHES
                albumArtist = "Soda Stereo",
                artist = "Gustavo Cerati",
                genre = "Rock en Español",
                composer = "Gustavo Cerati",
                compilation = 0,
                bpm = 96,
                initialKey = "Em",
                albumMbid = null,
                albumMedia = null,
                albumVersion = null,
                albumCatalogNumber = null,
            ),
        )
    }

    @Test
    fun `SP_fully_enriched_row_including_all_four_discriminators_is_NOT_a_candidate`() {
        // Symmetric negative control: once all thirteen arms are non-null-or-satisfied
        // AND the sentinel matches, the row must NOT re-enter (no perpetual re-walk).
        assertFalse(
            "A row with all twelve tag axes filled (including the four Sundered Pressing " +
                "discriminators and the two Marked Pressing fields) and a matching sentinel " +
                "must NOT re-enter the candidate set",
            isCandidate(
                lastEnrichedDateModified = 12345L,
                dateModified = 12345L,
                albumArtist = "Dark Knight OST",
                artist = "Hans Zimmer", // genuinely different — sibling-equality fails
                genre = "Soundtrack",
                composer = "Hans Zimmer",
                compilation = 0,
                bpm = 120,
                initialKey = "Am",
                albumMbid = "mb-release-id-123",
                albumMedia = "CD",
                albumVersion = "Deluxe Edition",
                albumCatalogNumber = "CAT-001",
                // Rite of the Marked Pressing — Gate 1: premise now spans all thirteen arms.
                albumBarcode = "0888072364893",
                recordLabel = "Sub Pop",
            ),
        )
    }

    @Test
    fun `SP_one_discriminator_still_null_fires_re_admission_when_sentinel_also_fires`() {
        // Partial-discriminator case: three of four discriminators populated, one still
        // null (e.g. a prior partial-failure sync) — the single remaining null arm fires
        // re-admission PROVIDED the sentinel gate also fires (file edited / sentinel
        // reset). Sentinel MISMATCH here isolates the tag-axis-arm behaviour from the
        // sentinel-gate behaviour (see the matched-sentinel negative control above).
        // Both Marked Pressing fields AND all seven Answered Witness Tier-beta fields
        // are filled here (isrc/releaseDate/style/country/producer/engineer/mixer) to
        // isolate this test's straggler to the pre-existing albumCatalogNumber axis —
        // otherwise those seven params default to null in isCandidate's signature and
        // would fire the tag-axis clause independently, defeating the isolation
        // (Veritas A-G3 Logis P0 re-verify). See MP_one_field_still_null_... below.
        assertTrue(
            "A row with three of four discriminators filled but one still NULL, AND a " +
                "sentinel mismatch, must re-enter the candidate set via the remaining " +
                "IS NULL arm",
            isCandidate(
                lastEnrichedDateModified = 12345L,
                dateModified = 99999L, // sentinel mismatch — file edited since last visit
                albumArtist = "Soda Stereo",
                artist = "Gustavo Cerati",
                genre = "Rock en Español",
                composer = "Gustavo Cerati",
                compilation = 0,
                bpm = 96,
                initialKey = "Em",
                albumMbid = "mb-release-id-456",
                albumMedia = "Vinyl",
                albumVersion = "Remastered",
                albumCatalogNumber = null, // straggler — one axis never populated
                albumBarcode = "0888072364893",
                recordLabel = "Sub Pop",
                isrc = "ARC123456789",
                releaseDate = "2005",
                style = "Rock",
                country = "Argentina",
                producer = "Gustavo Cerati",
                engineer = "Gustavo Cerati",
                mixer = "Gustavo Cerati",
            ),
        )
    }

    @Test
    fun `SP_sentinel_mismatch_alone_without_any_axis_arm_firing_is_NOT_candidate`() {
        // Mirrors the existing sub-case (c) shape, extended to confirm the four
        // Sundered Pressing + two Marked Pressing arms don't change the
        // sentinel-mismatch-alone-insufficient semantics.
        assertFalse(
            "Sentinel mismatch alone (all thirteen arms satisfied) must NOT re-enter the row",
            isCandidate(
                lastEnrichedDateModified = 12345L,
                dateModified = 99999L, // file edited after last enrichment
                albumArtist = "Dark Knight OST",
                artist = "Hans Zimmer",
                genre = "Soundtrack",
                composer = "Hans Zimmer",
                compilation = 0,
                bpm = 120,
                initialKey = "Am",
                albumMbid = "mb-release-id-789",
                albumMedia = "CD",
                albumVersion = "Deluxe Edition",
                albumCatalogNumber = "CAT-002",
                albumBarcode = "0888072364893",
                recordLabel = "Sub Pop",
                // Campaign A (Rite of the Answered Witness) — Tier beta, Gate 3: premise
                // now spans all TWENTY arms, so the seven new fields must also be non-null.
                isrc = "USRC17607839",
                releaseDate = "2008-07-18",
                style = "Soundtrack",
                country = "US",
                producer = "Hans Zimmer",
                engineer = "Alan Meyerson",
                mixer = "Alan Meyerson",
            ),
        )
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Rite of the Marked Pressing — Gate 1 (Prefabricator two-part-mechanism
    // atomicity, mirrors the Sundered Pressing Scrutator P0 regression above).
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    fun `MP_already_enriched_pre_rite_row_post_migration_sentinel_reset_IS_re_admitted`() {
        assertTrue(
            "An already-enriched row, POST the (amended) MIGRATION_29_30 sentinel reset " +
                "(lastEnrichedDateModified = NULL), whose two NEW fields are NULL (migration " +
                "default) MUST re-enter the candidate set — otherwise the installed base " +
                "never receives albumBarcode/recordLabel",
            isCandidate(
                lastEnrichedDateModified = null, // MIGRATION_29_30 sentinel reset, not sentinel-matched
                dateModified = 12345L,
                albumArtist = "Soda Stereo",
                artist = "Gustavo Cerati",
                genre = "Rock en Español",
                composer = "Gustavo Cerati",
                compilation = 0,
                bpm = 96,
                initialKey = "Em",
                // Four Sundered Pressing columns already populated from a prior sync.
                albumMbid = "mb-release-id-existing",
                albumMedia = "CD",
                albumVersion = "Original Pressing",
                albumCatalogNumber = "CAT-EXISTING",
                // Two new columns: NULL, as every migrated pre-rite row lands (no
                // pre-existing carrier for these axes).
                albumBarcode = null,
                recordLabel = null,
            ),
        )
    }

    @Test
    fun `MP_already_enriched_row_with_sentinel_STILL_MATCHED_is_NOT_candidate_even_with_null_new_fields`() {
        // Negative control mirroring the Sundered Pressing precedent exactly: a
        // matched sentinel excludes the row regardless of how many tag-axis arms —
        // including the two new Marked Pressing arms — would fire.
        assertFalse(
            "A sentinel-MATCHED row must NOT re-enter even when both new fields are NULL " +
                "— the sentinel gate is a hard AND-conjunct, not bypassable by tag-axis arms",
            isCandidate(
                lastEnrichedDateModified = 12345L,
                dateModified = 12345L, // sentinel MATCHES
                albumArtist = "Soda Stereo",
                artist = "Gustavo Cerati",
                genre = "Rock en Español",
                composer = "Gustavo Cerati",
                compilation = 0,
                bpm = 96,
                initialKey = "Em",
                albumMbid = "mb-release-id-existing",
                albumMedia = "CD",
                albumVersion = "Original Pressing",
                albumCatalogNumber = "CAT-EXISTING",
                albumBarcode = null,
                recordLabel = null,
            ),
        )
    }

    @Test
    fun `MP_one_field_still_null_fires_re_admission_when_sentinel_also_fires`() {
        // Marked Pressing straggler case, symmetric with the Sundered Pressing
        // SP_one_discriminator_still_null_... test above: one of the two new
        // fields populated, the other still null, isolates the remaining IS NULL
        // arm's effect PROVIDED the sentinel gate also fires. All seven Answered
        // Witness Tier-beta fields are filled too, so recordLabel is the SOLE null
        // arm — else those seven default-null params would fire independently and
        // defeat the isolation (Veritas A-G3 Logis P0 re-verify).
        assertTrue(
            "A row with one Marked Pressing field filled but the other still NULL, AND a " +
                "sentinel mismatch, must re-enter the candidate set via the remaining " +
                "IS NULL arm",
            isCandidate(
                lastEnrichedDateModified = 12345L,
                dateModified = 99999L, // sentinel mismatch — file edited since last visit
                albumArtist = "Soda Stereo",
                artist = "Gustavo Cerati",
                genre = "Rock en Español",
                composer = "Gustavo Cerati",
                compilation = 0,
                bpm = 96,
                initialKey = "Em",
                albumMbid = "mb-release-id-456",
                albumMedia = "Vinyl",
                albumVersion = "Remastered",
                albumCatalogNumber = "CAT-456",
                albumBarcode = "0888072364893",
                recordLabel = null, // straggler — this axis never populated
                isrc = "ARC123456789",
                releaseDate = "2005",
                style = "Rock",
                country = "Argentina",
                producer = "Gustavo Cerati",
                engineer = "Gustavo Cerati",
                mixer = "Gustavo Cerati",
            ),
        )
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Campaign A (Rite of the Answered Witness) — Tier beta, Gate 3 (predicate
    // widening, same two-part mechanism as Sundered Pressing/Marked Pressing).
    // Seven new `IS NULL` arms — isrc/releaseDate/style/country/producer/
    // engineer/mixer — each exercised as its own straggler case, symmetric with
    // the SP_one_discriminator_still_null_.../MP_one_field_still_null_... tests
    // above: all nineteen OTHER arms populated, sentinel mismatch fires, and the
    // single remaining null arm alone is what admits the row.
    //
    // ISOLATION (Veritas A-G3 Logis P0 remediation): albumArtist ("Soda Stereo")
    // is DELIBERATELY different from artist ("Gustavo Cerati") so the sibling-
    // equality arm is FALSE — otherwise it would admit the row unconditionally and
    // the straggler arm's null-ness would be non-load-bearing (the row would stay a
    // candidate even if the target arm were deleted from the predicate). With
    // sibling-equality false and every non-target arm populated, the target IS NULL
    // arm is the SOLE admitter — deleting it from tagAxisClause makes each assertTrue
    // fail. Same isolation retrofitted to SP_one_.../MP_one_... above (both the
    // albumArtist divergence AND explicit population of all seven Tier-beta params,
    // which otherwise default to null in isCandidate's signature and would fire
    // independently — the second half of the Logis P0 re-verify finding).
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    fun `AW_isrc_null_only_fires_re_admission_when_sentinel_also_fires`() {
        assertTrue(
            "A row with every arm populated EXCEPT isrc, AND a sentinel mismatch, must " +
                "re-enter the candidate set via the remaining IS NULL arm",
            isCandidate(
                lastEnrichedDateModified = 12345L,
                dateModified = 99999L, // sentinel mismatch — file edited since last visit
                albumArtist = "Soda Stereo",
                artist = "Gustavo Cerati",
                genre = "Rock en Español",
                composer = "Gustavo Cerati",
                compilation = 0,
                bpm = 96,
                initialKey = "Em",
                albumMbid = "mb-release-id-456",
                albumMedia = "Vinyl",
                albumVersion = "Remastered",
                albumCatalogNumber = "CAT-456",
                albumBarcode = "0888072364893",
                recordLabel = "Sub Pop",
                isrc = null, // straggler — this axis never populated
                releaseDate = "2005",
                style = "Rock",
                country = "Argentina",
                producer = "Gustavo Cerati",
                engineer = "Gustavo Cerati",
                mixer = "Gustavo Cerati",
            ),
        )
    }

    @Test
    fun `AW_releaseDate_null_only_fires_re_admission_when_sentinel_also_fires`() {
        assertTrue(
            "A row with every arm populated EXCEPT releaseDate, AND a sentinel mismatch, " +
                "must re-enter the candidate set via the remaining IS NULL arm",
            isCandidate(
                lastEnrichedDateModified = 12345L,
                dateModified = 99999L,
                albumArtist = "Soda Stereo",
                artist = "Gustavo Cerati",
                genre = "Rock en Español",
                composer = "Gustavo Cerati",
                compilation = 0,
                bpm = 96,
                initialKey = "Em",
                albumMbid = "mb-release-id-456",
                albumMedia = "Vinyl",
                albumVersion = "Remastered",
                albumCatalogNumber = "CAT-456",
                albumBarcode = "0888072364893",
                recordLabel = "Sub Pop",
                isrc = "ARC123456789",
                releaseDate = null, // straggler — this axis never populated
                style = "Rock",
                country = "Argentina",
                producer = "Gustavo Cerati",
                engineer = "Gustavo Cerati",
                mixer = "Gustavo Cerati",
            ),
        )
    }

    @Test
    fun `AW_style_null_only_fires_re_admission_when_sentinel_also_fires`() {
        assertTrue(
            "A row with every arm populated EXCEPT style, AND a sentinel mismatch, must " +
                "re-enter the candidate set via the remaining IS NULL arm",
            isCandidate(
                lastEnrichedDateModified = 12345L,
                dateModified = 99999L,
                albumArtist = "Soda Stereo",
                artist = "Gustavo Cerati",
                genre = "Rock en Español",
                composer = "Gustavo Cerati",
                compilation = 0,
                bpm = 96,
                initialKey = "Em",
                albumMbid = "mb-release-id-456",
                albumMedia = "Vinyl",
                albumVersion = "Remastered",
                albumCatalogNumber = "CAT-456",
                albumBarcode = "0888072364893",
                recordLabel = "Sub Pop",
                isrc = "ARC123456789",
                releaseDate = "2005",
                style = null, // straggler — this axis never populated
                country = "Argentina",
                producer = "Gustavo Cerati",
                engineer = "Gustavo Cerati",
                mixer = "Gustavo Cerati",
            ),
        )
    }

    @Test
    fun `AW_country_null_only_fires_re_admission_when_sentinel_also_fires`() {
        assertTrue(
            "A row with every arm populated EXCEPT country, AND a sentinel mismatch, must " +
                "re-enter the candidate set via the remaining IS NULL arm",
            isCandidate(
                lastEnrichedDateModified = 12345L,
                dateModified = 99999L,
                albumArtist = "Soda Stereo",
                artist = "Gustavo Cerati",
                genre = "Rock en Español",
                composer = "Gustavo Cerati",
                compilation = 0,
                bpm = 96,
                initialKey = "Em",
                albumMbid = "mb-release-id-456",
                albumMedia = "Vinyl",
                albumVersion = "Remastered",
                albumCatalogNumber = "CAT-456",
                albumBarcode = "0888072364893",
                recordLabel = "Sub Pop",
                isrc = "ARC123456789",
                releaseDate = "2005",
                style = "Rock",
                country = null, // straggler — this axis never populated
                producer = "Gustavo Cerati",
                engineer = "Gustavo Cerati",
                mixer = "Gustavo Cerati",
            ),
        )
    }

    @Test
    fun `AW_producer_null_only_fires_re_admission_when_sentinel_also_fires`() {
        assertTrue(
            "A row with every arm populated EXCEPT producer, AND a sentinel mismatch, must " +
                "re-enter the candidate set via the remaining IS NULL arm",
            isCandidate(
                lastEnrichedDateModified = 12345L,
                dateModified = 99999L,
                albumArtist = "Soda Stereo",
                artist = "Gustavo Cerati",
                genre = "Rock en Español",
                composer = "Gustavo Cerati",
                compilation = 0,
                bpm = 96,
                initialKey = "Em",
                albumMbid = "mb-release-id-456",
                albumMedia = "Vinyl",
                albumVersion = "Remastered",
                albumCatalogNumber = "CAT-456",
                albumBarcode = "0888072364893",
                recordLabel = "Sub Pop",
                isrc = "ARC123456789",
                releaseDate = "2005",
                style = "Rock",
                country = "Argentina",
                producer = null, // straggler — this axis never populated
                engineer = "Gustavo Cerati",
                mixer = "Gustavo Cerati",
            ),
        )
    }

    @Test
    fun `AW_engineer_null_only_fires_re_admission_when_sentinel_also_fires`() {
        assertTrue(
            "A row with every arm populated EXCEPT engineer, AND a sentinel mismatch, must " +
                "re-enter the candidate set via the remaining IS NULL arm",
            isCandidate(
                lastEnrichedDateModified = 12345L,
                dateModified = 99999L,
                albumArtist = "Soda Stereo",
                artist = "Gustavo Cerati",
                genre = "Rock en Español",
                composer = "Gustavo Cerati",
                compilation = 0,
                bpm = 96,
                initialKey = "Em",
                albumMbid = "mb-release-id-456",
                albumMedia = "Vinyl",
                albumVersion = "Remastered",
                albumCatalogNumber = "CAT-456",
                albumBarcode = "0888072364893",
                recordLabel = "Sub Pop",
                isrc = "ARC123456789",
                releaseDate = "2005",
                style = "Rock",
                country = "Argentina",
                producer = "Gustavo Cerati",
                engineer = null, // straggler — this axis never populated
                mixer = "Gustavo Cerati",
            ),
        )
    }

    @Test
    fun `AW_mixer_null_only_fires_re_admission_when_sentinel_also_fires`() {
        assertTrue(
            "A row with every arm populated EXCEPT mixer, AND a sentinel mismatch, must " +
                "re-enter the candidate set via the remaining IS NULL arm",
            isCandidate(
                lastEnrichedDateModified = 12345L,
                dateModified = 99999L,
                albumArtist = "Soda Stereo",
                artist = "Gustavo Cerati",
                genre = "Rock en Español",
                composer = "Gustavo Cerati",
                compilation = 0,
                bpm = 96,
                initialKey = "Em",
                albumMbid = "mb-release-id-456",
                albumMedia = "Vinyl",
                albumVersion = "Remastered",
                albumCatalogNumber = "CAT-456",
                albumBarcode = "0888072364893",
                recordLabel = "Sub Pop",
                isrc = "ARC123456789",
                releaseDate = "2005",
                style = "Rock",
                country = "Argentina",
                producer = "Gustavo Cerati",
                engineer = "Gustavo Cerati",
                mixer = null, // straggler — this axis never populated
            ),
        )
    }

    @Test
    fun `AW_fully_enriched_row_including_all_seven_new_fields_is_NOT_a_candidate`() {
        // Symmetric negative control with SP_fully_enriched_row_including_all_four_discriminators_...
        // and the MP tests above: once all twenty arms are non-null-or-satisfied AND the
        // sentinel matches, the row must NOT re-enter (no perpetual re-walk).
        assertFalse(
            "A row with all nineteen tag axes filled (including the seven Answered Witness " +
                "Tier beta fields) and a matching sentinel must NOT re-enter the candidate set",
            isCandidate(
                lastEnrichedDateModified = 12345L,
                dateModified = 12345L,
                albumArtist = "Dark Knight OST",
                artist = "Hans Zimmer", // genuinely different — sibling-equality fails
                genre = "Soundtrack",
                composer = "Hans Zimmer",
                compilation = 0,
                bpm = 120,
                initialKey = "Am",
                albumMbid = "mb-release-id-123",
                albumMedia = "CD",
                albumVersion = "Deluxe Edition",
                albumCatalogNumber = "CAT-001",
                albumBarcode = "0888072364893",
                recordLabel = "Sub Pop",
                isrc = "USRC17607839",
                releaseDate = "2008-07-18",
                style = "Soundtrack",
                country = "US",
                producer = "Hans Zimmer",
                engineer = "Alan Meyerson",
                mixer = "Alan Meyerson",
            ),
        )
    }
}
