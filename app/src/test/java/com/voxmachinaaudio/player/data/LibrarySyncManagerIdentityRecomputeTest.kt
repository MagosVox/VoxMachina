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

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.voxmachinaaudio.player.data.db.SongDao
import com.voxmachinaaudio.player.data.db.SongEntity
import com.voxmachinaaudio.player.data.preferences.LibraryUpgradeStateStore
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import java.io.File

/**
 * Unit tests for [LibrarySyncManager.resolveTrackDiscriminator] — the pure PER-TRACK
 * discriminator resolution function driving the general identity-recompute sweep.
 *
 * **Test surface:** [LibrarySyncManager.resolveTrackDiscriminator] is `internal`, takes a
 * SINGLE `SongDao.IdentityRecomputeCandidate` row (no cohort parameter), and returns a
 * `String?` — no I/O, no DB access, no Android framework dependency. [LibrarySyncManager]
 * itself requires a [SongDao] + [LibraryUpgradeStateStore] to construct (mirrors
 * [LibrarySyncManagerSentinelTest]'s `makeManager` pattern); a [NoopSongDao] + per-test
 * [LibraryUpgradeStateStore] suffice since this function performs no DAO calls.
 *
 * **Rite of the Absent Witness — Gate 1 (2026-07-06): blank-fill EXCISED.** The Sundered
 * Pressing Gate 2's `resolveCohortDiscriminators` cohort-wide unique-value fill (I3) is
 * STRUCK. A blank tag is the absence of a witness; the Engine no longer fabricates a value
 * for it from a sibling row. Consequence: partial/inconsistent tagging is now PERMITTED to
 * fracture an album into multiple editions — the outcome dictated by the track's own tags,
 * not a defect (Regent ruling, 2026-07-06: "it doesn't matter if an album gets fractured...
 * that's a tag problem" — `memory/feedback_album_fracture_is_a_tag_problem.md`).
 *
 * **Consistent-year rung REMOVED (Regent ruling, gate-close 2026-07-03).** An earlier
 * revision of this cascade fell through to a whole-cohort-consistent [SongEntity.releaseYear]
 * rung before the empty-discriminator path. Gate-close proved this was pure downside: it
 * never produced a genuine edition split (a real multi-edition cohort has disagreeing
 * years by definition, disqualifying the rung; a single-year cohort has nothing to split
 * from) while churning `albumId` for every consistent-year album in the library on every
 * sync — a library-wide Sanctum-desync blast radius for zero benefit. Removed entirely;
 * [SongDao.IdentityRecomputeCandidate.releaseYear] removed with it.
 *
 * Coverage (per campaign doc Gate 1 test list, post blank-fill-excision; extended by the
 * Rite of the Marked Pressing Gate 2 for the `albumBarcode` rank-2 insertion below):
 *  - **Cascade priority:** MBID overrides BARCODE overrides MEDIA overrides VERSION overrides
 *    CATALOGNUMBER; PURE FIVE-TAG — nothing beyond CATALOGNUMBER.
 *  - **Year rung removed:** no year field is read at all; year is not even a candidate field.
 *  - **Fracture is EXPECTED:** a blank track resolves to `null`/absent, never borrows a
 *    sibling's value — no cohort-wide fill exists anymore.
 *  - **CD/vinyl MBID-asymmetry regression:** a track with MBID=X and a track with blank MBID
 *    + MEDIA=Vinyl resolve to DIFFERENT discriminators (X vs "Vinyl") — this is the exact
 *    field defect the rite reverses (`memory/proposed/campaign_rite_of_the_absent_witness.md`
 *    field evidence).
 *  - **Case-variant fold survives at the hash, not the resolver:** `"Vinyl"`/`"vinyl"` resolve
 *    to DIFFERENT per-row strings here, but still hash to ONE `albumId` via
 *    [FilesystemScanPolicy.syntheticAlbumId] (case/whitespace folding is the hash's job now).
 *  - Cross-cutting: a fully-untagged row resolves to `null` (the I1 empty-discriminator /
 *    2-field-key path).
 *
 * Rite of the Absent Witness — Gate 1.
 */
class LibrarySyncManagerIdentityRecomputeTest {

    private val tempFiles = mutableListOf<File>()

    @Before
    fun setUp() {
        tempFiles.clear()
    }

    @After
    fun tearDown() {
        tempFiles.forEach { it.delete() }
    }

    private fun makeStore(): LibraryUpgradeStateStore {
        val f = File.createTempFile("identity_recompute_test_", ".preferences_pb").also {
            tempFiles += it
        }
        val ds = PreferenceDataStoreFactory.create(produceFile = { f })
        return LibraryUpgradeStateStore(ds)
    }

    private fun makeManager(): LibrarySyncManager = LibrarySyncManager(
        ctx = null,
        songDao = NoopSongDao(),
        upgradeStateStore = makeStore(),
    )

    /** Fixture builder — most fields default null; override only what a test needs. */
    private fun row(
        id: Long,
        albumMbid: String? = null,
        albumBarcode: String? = null,
        albumMedia: String? = null,
        albumVersion: String? = null,
        albumCatalogNumber: String? = null,
        album: String = "Bocanada",
        artist: String = "Gustavo Cerati",
        albumArtist: String? = "Gustavo Cerati",
        currentAlbumId: Long = -1L,
    ) = SongDao.IdentityRecomputeCandidate(
        id = id,
        sourceType = SongEntity.SOURCE_FILESYSTEM,
        album = album,
        artist = artist,
        albumArtist = albumArtist,
        albumId = currentAlbumId,
        albumMbid = albumMbid,
        albumBarcode = albumBarcode,
        albumMedia = albumMedia,
        albumVersion = albumVersion,
        albumCatalogNumber = albumCatalogNumber,
    )

    // ─────────────────────────────────────────────────────────────────────────
    // Cascade priority: MBID > BARCODE > MEDIA > VERSION > CATALOGNUMBER. PURE
    // FIVE-TAG — nothing beyond CATALOGNUMBER (year rung removed, see class KDoc).
    // These pre-Marked-Pressing tests exercise only the MBID/MEDIA/VERSION/
    // CATALOGNUMBER ranks (albumBarcode left null via the row() default); the
    // BARCODE rank itself is covered in the "Rite of the Marked Pressing" block
    // below.
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    fun `cascade_MBID_wins_over_all_other_ranks_when_present`() {
        val manager = makeManager()
        val r = row(
            id = 1L,
            albumMbid = "mb-release-1",
            albumMedia = "CD",
            albumVersion = "Deluxe",
            albumCatalogNumber = "CAT-1",
        )
        assertEquals("mb-release-1", manager.resolveTrackDiscriminator(r))
    }

    @Test
    fun `cascade_MEDIA_wins_over_VERSION_and_CATALOGNUMBER_when_MBID_absent`() {
        val manager = makeManager()
        val r = row(
            id = 1L,
            albumMbid = null,
            albumMedia = "Vinyl",
            albumVersion = "Deluxe",
            albumCatalogNumber = "CAT-1",
        )
        assertEquals("Vinyl", manager.resolveTrackDiscriminator(r))
    }

    @Test
    fun `cascade_VERSION_wins_over_CATALOGNUMBER_when_MBID_and_MEDIA_absent`() {
        val manager = makeManager()
        val r = row(id = 1L, albumVersion = "Anniversary Edition", albumCatalogNumber = "CAT-1")
        assertEquals("Anniversary Edition", manager.resolveTrackDiscriminator(r))
    }

    @Test
    fun `cascade_CATALOGNUMBER_is_the_last_rank_present_when_all_higher_ranks_absent`() {
        val manager = makeManager()
        val r1 = row(id = 1L, albumCatalogNumber = "CAT-001")
        val r2 = row(id = 2L, albumCatalogNumber = "CAT-001")
        assertEquals("CAT-001", manager.resolveTrackDiscriminator(r1))
        assertEquals("CAT-001", manager.resolveTrackDiscriminator(r2))
    }

    @Test
    fun `cascade_falls_to_null_when_everything_absent_I1_empty_discriminator_path`() {
        val manager = makeManager()
        assertNull(manager.resolveTrackDiscriminator(row(id = 1L)))
        assertNull(manager.resolveTrackDiscriminator(row(id = 2L)))
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Year rung removed (Regent ruling, gate-close 2026-07-03). Year is no longer
    // even a candidate field — nothing to assert per-row beyond "never consulted".
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    fun `year_rung_removed_consistent_year_cohort_with_no_cascade_tags_resolves_to_null_not_the_year`() {
        val manager = makeManager()
        // All three null — NOT "1999" or any other year-derived value. Year was never
        // read by resolveTrackDiscriminator (IdentityRecomputeCandidate no longer even
        // carries a releaseYear field).
        assertNull(manager.resolveTrackDiscriminator(row(id = 1L)))
        assertNull(manager.resolveTrackDiscriminator(row(id = 2L)))
        assertNull(manager.resolveTrackDiscriminator(row(id = 3L)))
    }

    @Test
    fun `year_rung_removed_consistent_year_single_edition_cohort_albumId_is_byte_identical_to_2_field_key`() {
        // The load-bearing regression guard for the removal: a single-edition,
        // consistent-year album (the dominant untagged-or-lightly-tagged cohort) must
        // recompute to EXACTLY the same albumId as the pre-rite 2-field key — proving
        // the removal eliminated the churn the year rung used to cause for this cohort.
        val album = "Kind of Blue"
        val artist = "Miles Davis"
        val manager = makeManager()
        val r = row(id = 1L, album = album, artist = artist, albumArtist = artist)
        val discriminator = manager.resolveTrackDiscriminator(r)
        val recomputedAlbumId = FilesystemScanPolicy.syntheticAlbumId(album, artist, discriminator)
        val twoFieldBaselineAlbumId = FilesystemScanPolicy.syntheticAlbumId(album, artist)
        assertEquals(
            "A consistent-year, no-cascade-tag row's recomputed albumId must be " +
                "byte-identical to the pre-rite 2-field key — this is what the year-rung " +
                "removal was FOR: zero churn for this cohort shape",
            twoFieldBaselineAlbumId,
            recomputedAlbumId,
        )
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Rite of the Absent Witness — blank-fill STRUCK. Fracture on partial tagging
    // is now the EXPECTED, doctrinally-correct outcome — no cohort-wide borrowing.
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    fun `absent_witness_blank_track_resolves_to_null_never_borrows_a_siblings_value`() {
        // Pre-rite (I3 blank-fill): 14/15 MEDIA present would have filled the blank 15th to
        // "Vinyl". Post-rite: the blank row resolves straight through to null — it does NOT
        // borrow the cohort's near-unanimous value. This is the entire point of the excision.
        val manager = makeManager()
        val blankRow = row(id = 15L, albumMedia = null)
        assertNull(
            "A blank track must resolve to null — it must never borrow a sibling's value " +
                "even when every other track in the cohort agrees",
            manager.resolveTrackDiscriminator(blankRow),
        )
    }

    @Test
    fun `absent_witness_two_distinct_MEDIA_values_split_not_merged`() {
        val manager = makeManager()
        val r1 = row(id = 1L, albumMedia = "Vinyl")
        val r2 = row(id = 2L, albumMedia = "Vinyl")
        val r3 = row(id = 3L, albumMedia = "CD")
        val r4 = row(id = 4L, albumMedia = "CD")
        assertEquals("Vinyl", manager.resolveTrackDiscriminator(r1))
        assertEquals("Vinyl", manager.resolveTrackDiscriminator(r2))
        assertEquals("CD", manager.resolveTrackDiscriminator(r3))
        assertEquals("CD", manager.resolveTrackDiscriminator(r4))
    }

    @Test
    fun `absent_witness_blank_row_in_a_two_distinct_value_cohort_resolves_to_null_no_majority_borrow`() {
        // With blank-fill struck there is no "majority" concept left to test against — a
        // blank row simply falls through to null regardless of what its siblings carry.
        val manager = makeManager()
        val blankRow = row(id = 4L, albumMedia = null)
        assertNull(
            "The blank row must resolve to null — no plurality/majority election exists " +
                "post-excision",
            manager.resolveTrackDiscriminator(blankRow),
        )
    }

    @Test
    fun `absent_witness_resolution_is_independent_per_track_no_cross_row_state`() {
        // Rank 1 (MBID) present on row 1, blank on row 2; row 2 must resolve on ITS OWN
        // values (falling to its own MEDIA), never borrow row 1's MBID.
        val manager = makeManager()
        val r1 = row(id = 1L, albumMbid = "mb-1", albumMedia = "Vinyl")
        val r2 = row(id = 2L, albumMbid = null, albumMedia = "CD")
        assertEquals("mb-1", manager.resolveTrackDiscriminator(r1))
        assertEquals(
            "Row 2's blank MBID must fall through to its OWN MEDIA value 'CD' — it must " +
                "never borrow row 1's MBID (no cohort-wide fill exists post-excision)",
            "CD",
            manager.resolveTrackDiscriminator(r2),
        )
    }

    @Test
    fun `absent_witness_fully_untagged_cohort_all_rows_resolve_to_null_and_group_whole`() {
        // I1 strengthened: a wholly-untagged cohort never fills, never fractures — every
        // row resolves to null independently, landing on the same 2-field albumId.
        val manager = makeManager()
        val r1 = row(id = 1L)
        val r2 = row(id = 2L)
        val r3 = row(id = 3L)
        assertNull(manager.resolveTrackDiscriminator(r1))
        assertNull(manager.resolveTrackDiscriminator(r2))
        assertNull(manager.resolveTrackDiscriminator(r3))
    }

    // ─────────────────────────────────────────────────────────────────────────
    // NEW regression — the field-evidenced CD/vinyl MBID-asymmetry defect this rite
    // exists to fix. A Picard-tagged CD (MBID present) and a hand-tagged vinyl
    // (MBID blank, MEDIA=Vinyl) must resolve to DIFFERENT discriminators and SPLIT.
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    fun `cd_vinyl_mbid_asymmetry_regression_MBID_track_and_blank_MBID_MEDIA_track_resolve_differently_and_split`() {
        val manager = makeManager()
        val album = "Adore"
        val artist = "The Smashing Pumpkins"

        // CD edition: Picard-tagged, carries MUSICBRAINZ_ALBUMID.
        val cdRow = row(
            id = 1L,
            album = album,
            artist = artist,
            albumArtist = artist,
            albumMbid = "mb-cd-release",
            albumMedia = null,
        )
        // Vinyl edition (needle-drop): no MBID, but carries MEDIA=Vinyl.
        val vinylRow = row(
            id = 2L,
            album = album,
            artist = artist,
            albumArtist = artist,
            albumMbid = null,
            albumMedia = "Vinyl",
        )

        val cdDiscriminator = manager.resolveTrackDiscriminator(cdRow)
        val vinylDiscriminator = manager.resolveTrackDiscriminator(vinylRow)

        assertEquals("mb-cd-release", cdDiscriminator)
        assertEquals("Vinyl", vinylDiscriminator)
        org.junit.Assert.assertNotEquals(
            "The CD's MBID and the vinyl's real MEDIA witness must resolve to DIFFERENT " +
                "discriminators — pre-rite blank-fill fabricated the CD's MBID onto the " +
                "vinyl's blank rows and silently merged the two editions; this is the exact " +
                "field defect the rite reverses",
            cdDiscriminator,
            vinylDiscriminator,
        )

        val cdAlbumId = FilesystemScanPolicy.syntheticAlbumId(album, artist, cdDiscriminator)
        val vinylAlbumId = FilesystemScanPolicy.syntheticAlbumId(album, artist, vinylDiscriminator)
        org.junit.Assert.assertNotEquals(
            "The two editions must land on DIFFERENT albumIds — a genuine split, never a " +
                "merge fabricated from a blank rank",
            cdAlbumId,
            vinylAlbumId,
        )
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Case-variant fold: STILL survives, but now owned by the hash, not the
    // resolver. Two case-variant tracks resolve to DIFFERENT per-row strings yet
    // still hash to ONE albumId — I-new (verbatim pass-through to the hash).
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    fun `case_variant_MEDIA_values_resolve_to_DIFFERENT_per_row_strings_verbatim_no_resolver_side_folding`() {
        val manager = makeManager()
        val r1 = row(id = 1L, albumMedia = "Vinyl")
        val r2 = row(id = 2L, albumMedia = "vinyl")
        // Verbatim per-track pass-through — the resolver does NOT fold case; that is the
        // hash's job (FilesystemScanPolicy.syntheticAlbumId trims+lowercases internally).
        assertEquals("Vinyl", manager.resolveTrackDiscriminator(r1))
        assertEquals("vinyl", manager.resolveTrackDiscriminator(r2))
    }

    @Test
    fun `case_variant_MEDIA_values_still_hash_to_ONE_albumId_via_syntheticAlbumId`() {
        // The load-bearing assertion: even though the resolver no longer folds case, the
        // hash still lowercases internally, so the two case-variant rows converge on the
        // SAME albumId — the fold's EFFECT survives the excision of the cohort-wide fill
        // that used to implement it (I-new).
        val album = "Innuendo"
        val artist = "Queen"
        val manager = makeManager()
        val r1 = row(id = 1L, album = album, artist = artist, albumArtist = artist, albumMedia = "Vinyl")
        val r2 = row(id = 2L, album = album, artist = artist, albumArtist = artist, albumMedia = "vinyl")

        val id1 = FilesystemScanPolicy.syntheticAlbumId(album, artist, manager.resolveTrackDiscriminator(r1))
        val id2 = FilesystemScanPolicy.syntheticAlbumId(album, artist, manager.resolveTrackDiscriminator(r2))
        assertEquals(
            "Case-variant discriminators must hash to the SAME albumId (the hash lowercases " +
                "the discriminator) — no split, even without resolver-side folding",
            id1,
            id2,
        )
    }

    @Test
    fun `genuinely_distinct_MEDIA_classes_still_split_no_over_merge`() {
        val manager = makeManager()
        val r1 = row(id = 1L, albumMedia = "Vinyl")
        val r2 = row(id = 2L, albumMedia = "CD")
        assertEquals("Vinyl", manager.resolveTrackDiscriminator(r1))
        assertEquals("CD", manager.resolveTrackDiscriminator(r2))
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Rite of the Marked Pressing — Gate 2. Cascade rank order is now
    // MBID > BARCODE > MEDIA > VERSION > CATALOGNUMBER (MP-I2). Barcode inserted
    // directly below MBID — the release-unique identifier tier.
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    fun `marked_pressing_MBID_still_wins_over_BARCODE_and_all_lower_ranks_when_present`() {
        val manager = makeManager()
        val r = row(
            id = 1L,
            albumMbid = "mb-release-1",
            albumBarcode = "0028947793281",
            albumMedia = "CD",
            albumVersion = "Deluxe",
            albumCatalogNumber = "CAT-1",
        )
        assertEquals("mb-release-1", manager.resolveTrackDiscriminator(r))
    }

    @Test
    fun `marked_pressing_BARCODE_wins_over_MEDIA_VERSION_and_CATALOGNUMBER_when_MBID_absent`() {
        val manager = makeManager()
        val r = row(
            id = 1L,
            albumMbid = null,
            albumBarcode = "0028947793281",
            albumMedia = "CD",
            albumVersion = "Deluxe",
            albumCatalogNumber = "CAT-1",
        )
        assertEquals("0028947793281", manager.resolveTrackDiscriminator(r))
    }

    @Test
    fun `marked_pressing_MEDIA_still_wins_over_VERSION_and_CATALOGNUMBER_when_MBID_and_BARCODE_absent`() {
        val manager = makeManager()
        val r = row(
            id = 1L,
            albumMbid = null,
            albumBarcode = null,
            albumMedia = "Vinyl",
            albumVersion = "Deluxe",
            albumCatalogNumber = "CAT-1",
        )
        assertEquals("Vinyl", manager.resolveTrackDiscriminator(r))
    }

    @Test
    fun `marked_pressing_barcode_only_distinct_editions_split_not_merged`() {
        // Two pressings of the same album/artist that differ ONLY by barcode (no MBID,
        // no MEDIA/VERSION/CATALOGNUMBER) — the exact narrow cohort this rite covers
        // (two CD pressings, no MBID/catalog). Each resolves on its OWN barcode and the
        // two must land on DIFFERENT albumIds — a genuine split, per MP-I2's no-borrow
        // discipline (inherited from Absent Witness, unmodified).
        val manager = makeManager()
        val album = "Nevermind"
        val artist = "Nirvana"
        val r1 = row(id = 1L, album = album, artist = artist, albumArtist = artist, albumBarcode = "0720642442920")
        val r2 = row(id = 2L, album = album, artist = artist, albumArtist = artist, albumBarcode = "0720642442937")

        val d1 = manager.resolveTrackDiscriminator(r1)
        val d2 = manager.resolveTrackDiscriminator(r2)
        assertEquals("0720642442920", d1)
        assertEquals("0720642442937", d2)

        val id1 = FilesystemScanPolicy.syntheticAlbumId(album, artist, d1)
        val id2 = FilesystemScanPolicy.syntheticAlbumId(album, artist, d2)
        org.junit.Assert.assertNotEquals(
            "Two pressings differing ONLY by barcode must SPLIT into different albumIds — " +
                "witnessed truth, per the fracture ruling; no cohort borrow at rank 2 either",
            id1,
            id2,
        )
    }

    @Test
    fun `marked_pressing_barcode_absent_falls_through_per_track_no_cross_row_borrow`() {
        // Row 1 carries a barcode, row 2 (same cohort) does not — row 2 must resolve on
        // its own remaining ranks, never borrow row 1's barcode (Absent Witness discipline
        // inherited unmodified at the new rank).
        val manager = makeManager()
        val r1 = row(id = 1L, albumBarcode = "0028947793281", albumMedia = "CD")
        val r2 = row(id = 2L, albumBarcode = null, albumMedia = "Vinyl")
        assertEquals("0028947793281", manager.resolveTrackDiscriminator(r1))
        assertEquals(
            "Row 2's blank barcode must fall through to its OWN MEDIA value 'Vinyl' — it " +
                "must never borrow row 1's barcode",
            "Vinyl",
            manager.resolveTrackDiscriminator(r2),
        )
    }

    @Test
    fun `marked_pressing_blank_string_BARCODE_falls_through_to_next_rank_not_treated_as_present`() {
        // A rank must be treated as absent whether the tag is null OR blank (""); a blank
        // BARCODE (e.g. an empty tag frame written by a lax tagger) must fall straight
        // through to MEDIA — never resolve as the empty string itself and never borrow.
        val manager = makeManager()
        val r = row(
            id = 1L,
            albumMbid = null,
            albumBarcode = "",
            albumMedia = "Vinyl",
            albumVersion = "Deluxe",
            albumCatalogNumber = "CAT-1",
        )
        assertEquals(
            "A blank-string albumBarcode must fall through to the next rank (MEDIA), " +
                "identically to a null albumBarcode",
            "Vinyl",
            manager.resolveTrackDiscriminator(r),
        )
    }

    @Test
    fun `marked_pressing_MP_I1_no_barcode_anywhere_cascade_output_is_byte_identical_to_pre_rite`() {
        // MP-I1: a library with no BARCODE tags anywhere is byte-identical pre/post — same
        // discriminators, same albumIds, no re-key. Exercise the full pre-existing suite's
        // shape (MBID/MEDIA/VERSION/CATALOGNUMBER only, albumBarcode always null) and
        // confirm the outputs match exactly what the pre-Marked-Pressing cascade produced.
        val manager = makeManager()
        val mbidRow = row(id = 1L, albumMbid = "mb-x", albumMedia = "CD")
        val mediaOnlyRow = row(id = 2L, albumMedia = "Vinyl", albumVersion = "Deluxe")
        val catalogOnlyRow = row(id = 3L, albumCatalogNumber = "CAT-9")
        val emptyRow = row(id = 4L)

        assertEquals("mb-x", manager.resolveTrackDiscriminator(mbidRow))
        assertEquals("Vinyl", manager.resolveTrackDiscriminator(mediaOnlyRow))
        assertEquals("CAT-9", manager.resolveTrackDiscriminator(catalogOnlyRow))
        assertNull(manager.resolveTrackDiscriminator(emptyRow))
    }
}
