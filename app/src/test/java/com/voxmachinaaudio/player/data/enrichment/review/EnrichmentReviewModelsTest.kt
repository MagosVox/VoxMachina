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

package com.voxmachinaaudio.player.data.enrichment.review

import com.voxmachinaaudio.player.data.db.SongEntity
import com.voxmachinaaudio.player.data.enrichment.EnrichmentCandidateEntity
import com.voxmachinaaudio.player.data.enrichment.EnrichmentStage
import com.voxmachinaaudio.player.data.enrichment.EnrichmentVerdictClassifier.EnrichmentField
import com.voxmachinaaudio.player.data.enrichment.PendingEnrichmentEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * [buildFieldComparisons] / [buildCandidate] — Rite of the Attested
 * Identity: Review-UI Remediation, Gate R7-A. `memory/proposed/
 * campaign_rite_of_the_attested_identity_review_remediation.md` §6 R7-A.
 *
 * Pure JVM tests — no Room, no Robolectric — a plain [SongEntity]/
 * [PendingEnrichmentEntity] pair in, a [List] of
 * [com.voxmachinaaudio.player.data.enrichment.EnrichmentVerdictClassifier.FieldComparison]
 * out.
 */
class EnrichmentReviewModelsTest {

    private fun song(releaseYear: Int? = null) = SongEntity(
        id = 1L,
        title = "Title",
        artist = "Artist",
        album = "Album",
        albumId = 1L,
        durationMs = 180_000L,
        uri = "content://fake/1",
        albumArtUri = null,
        embeddedArtPath = null,
        artResolved = false,
        canonicalLocation = "loc/1",
        dateAdded = 0L,
        bitDepth = 16,
        sampleRate = 44_100,
        releaseYear = releaseYear,
    )

    private fun pending() = PendingEnrichmentEntity(
        songId = 1L,
        stage = EnrichmentStage.DONE,
        recordingMbid = "rec-1",
        score = 0.9,
        createdAtMs = 0L,
        updatedAtMs = 0L,
    )

    /** R7-B grain split — the release-scoped candidate row(s), separate from
     *  [pending]. `releaseMbid = null` yields an EMPTY list (an honest "no
     *  release resolved" — [EnrichmentCandidateEntity.releaseMbid] is
     *  non-null by contract, class KDoc), never a row with a null field. */
    private fun candidates(fetchedYear: String? = null, releaseMbid: String? = "rel-1") =
        if (releaseMbid == null) {
            emptyList()
        } else {
            listOf(
                EnrichmentCandidateEntity(
                    songId = 1L,
                    releaseMbid = releaseMbid,
                    fetchedAlbum = null,
                    fetchedAlbumArtist = null,
                    fetchedYear = fetchedYear,
                    rank = 0,
                ),
            )
        }

    // -- R7-A: YEAR compares against SongEntity.releaseYear, not a hardcoded null --

    @Test
    fun `YEAR existingFileValue reads song releaseYear, converted to string`() {
        val comparisons = buildFieldComparisons(pending(), song(releaseYear = 1999), candidates(fetchedYear = "1999"))
        val year = comparisons.single { it.field == EnrichmentField.YEAR }
        assertEquals("1999", year.existingFileValue)
        assertEquals("1999", year.fetchedValue)
    }

    @Test
    fun `YEAR existingFileValue is null when song releaseYear is null -- fetched year still resolves to FILL`() {
        val comparisons = buildFieldComparisons(pending(), song(releaseYear = null), candidates(fetchedYear = "2001"))
        val year = comparisons.single { it.field == EnrichmentField.YEAR }
        assertNull(year.existingFileValue)
        assertEquals("2001", year.fetchedValue)
    }

    @Test
    fun `a song with a releaseYear differing from the fetched year classifies KEEP_MINE via the tier ladder, not silently ignored`() {
        val candidate = buildCandidate(pending(), song(releaseYear = 1999), candidates(fetchedYear = "2001"))
        // YEAR is a soft field -- a genuine difference is edition/pressing
        // variance, never a fill or a conflict (campaign §11).
        assertEquals(false, EnrichmentField.YEAR in candidate.verdict.fills)
        assertEquals(false, EnrichmentField.YEAR in candidate.verdict.conflicts)
        assertEquals(false, EnrichmentField.YEAR in candidate.verdict.matches)
    }

    @Test
    fun `a song whose releaseYear matches the fetched year classifies MATCH, not a fill`() {
        val candidate = buildCandidate(pending(), song(releaseYear = 1999), candidates(fetchedYear = "1999"))
        assertEquals(true, EnrichmentField.YEAR in candidate.verdict.matches)
        assertEquals(false, EnrichmentField.YEAR in candidate.verdict.fills)
    }

    // -- R7-B: buildCandidate's candidateCount seam is now the real candidate row count --

    @Test
    fun `buildCandidate derives candidateCount from the real candidate row count -- R7-B re-sourcing`() {
        val resolved = buildCandidate(pending(), song(), candidates(releaseMbid = "rel-1"))
        val unresolved = buildCandidate(pending(), song(), candidates(releaseMbid = null))
        assertEquals(1, resolved.verdict.candidateCount)
        assertEquals(0, unresolved.verdict.candidateCount)
    }

    // -- R7-D: the INV-R1 Logis counterexample (remediation doc §7 INV-R1(c)) --

    /**
     * The exact counterexample the remediation doc's own INV-R1(c) names:
     * blank hard-key tags (no conflict possible) + N>1 candidates + a score
     * >= [com.voxmachinaaudio.player.data.enrichment.EnrichmentVerdictClassifier.ATTESTED_SCORE_THRESHOLD]
     * — the shape that, absent the R7-A mechanization, would otherwise land
     * at [EnrichmentVerdictClassifier.EnrichmentVerdictTier.ATTESTED] (a
     * batch-approvable tier) and silently auto-pick rank 0. Proves the
     * classification data half; [EnrichmentReviewViewModelAcceptTest] proves
     * the accept-path half (NOT batch-acceptable, single-accept without a
     * pick writes NOTHING) against this SAME candidate shape.
     */
    @Test
    fun `blank hard-key tags + N greater than 1 candidates + high score classifies CONTESTED, not ATTESTED -- INV-R1(c) counterexample`() {
        val pending = PendingEnrichmentEntity(
            songId = 1L,
            stage = EnrichmentStage.DONE,
            recordingMbid = "rec-1",
            score = 0.95,
            fetchedTitle = "Fetched Title",
            fetchedArtist = "Fetched Artist",
            createdAtMs = 0L,
            updatedAtMs = 0L,
        )
        // Blank file — TITLE/ARTIST are FILLs, never a conflict; the file's
        // own ALBUM/ALBUM_ARTIST are blank too (song() defaults).
        val blankSong = SongEntity(
            id = 1L,
            title = "",
            artist = "",
            album = "",
            albumId = 1L,
            durationMs = 180_000L,
            uri = "content://fake/1",
            albumArtUri = null,
            embeddedArtPath = null,
            artResolved = false,
            canonicalLocation = "loc/1",
            dateAdded = 0L,
            bitDepth = 16,
            sampleRate = 44_100,
        )
        val twoCandidates = listOf(
            EnrichmentCandidateEntity(songId = 1L, releaseMbid = "rel-1", fetchedAlbum = "Album A", fetchedAlbumArtist = "Artist A", fetchedYear = null, rank = 0),
            EnrichmentCandidateEntity(songId = 1L, releaseMbid = "rel-2", fetchedAlbum = "Album B", fetchedAlbumArtist = "Artist B", fetchedYear = null, rank = 1),
        )

        val candidate = buildCandidate(pending, blankSong, twoCandidates)

        assertEquals("no hard-key field conflicts against a blank file", 0, candidate.verdict.conflicts.size)
        assertEquals(2, candidate.verdict.candidateCount)
        assertEquals(
            "must classify CONTESTED (MULTIPLE_CANDIDATES) despite a zero-conflict, high-score match",
            com.voxmachinaaudio.player.data.enrichment.EnrichmentVerdictClassifier.EnrichmentVerdictTier.CONTESTED,
            candidate.verdict.tier,
        )
        assertEquals(
            com.voxmachinaaudio.player.data.enrichment.EnrichmentVerdictClassifier.ContestedReason.MULTIPLE_CANDIDATES,
            candidate.verdict.contestedReason,
        )
    }

    // -- R7-D: candidates exposed on EnrichmentCandidate for R7-E's picker --

    @Test
    fun `buildCandidate carries the full candidate list, not just the primary`() {
        val threeCandidates = listOf(
            EnrichmentCandidateEntity(songId = 1L, releaseMbid = "rel-1", fetchedAlbum = "A", fetchedAlbumArtist = null, fetchedYear = null, rank = 0),
            EnrichmentCandidateEntity(songId = 1L, releaseMbid = "rel-2", fetchedAlbum = "B", fetchedAlbumArtist = null, fetchedYear = null, rank = 1),
            EnrichmentCandidateEntity(songId = 1L, releaseMbid = "rel-3", fetchedAlbum = "C", fetchedAlbumArtist = null, fetchedYear = null, rank = 2),
        )
        val candidate = buildCandidate(pending(), song(), threeCandidates)
        assertEquals(3, candidate.candidates.size)
        assertEquals(listOf("rel-1", "rel-2", "rel-3"), candidate.candidates.map { it.releaseMbid })
    }

    // -- R7-D: selectedRank threads through buildFieldComparisons/buildCandidate (INV-R5 read-side) --

    @Test
    fun `selectedRank re-sources buildFieldComparisons' primary from the matching rank, not rank 0`() {
        val twoCandidates = listOf(
            EnrichmentCandidateEntity(songId = 1L, releaseMbid = "rel-1", fetchedAlbum = "Album Rank0", fetchedAlbumArtist = null, fetchedYear = "1999", rank = 0),
            EnrichmentCandidateEntity(songId = 1L, releaseMbid = "rel-2", fetchedAlbum = "Album Rank1", fetchedAlbumArtist = null, fetchedYear = "2001", rank = 1),
        )
        val defaultComparisons = buildFieldComparisons(pending(), song(), twoCandidates)
        val pickedComparisons = buildFieldComparisons(pending(), song(), twoCandidates, selectedRank = 1)

        assertEquals("Album Rank0", defaultComparisons.single { it.field == EnrichmentField.ALBUM }.fetchedValue)
        assertEquals("Album Rank1", pickedComparisons.single { it.field == EnrichmentField.ALBUM }.fetchedValue)
    }

    @Test
    fun `selectedRank threads through buildCandidate's own artLocator, not the rank-0 default`() {
        val twoCandidates = listOf(
            EnrichmentCandidateEntity(songId = 1L, releaseMbid = "rel-1", fetchedAlbum = null, fetchedAlbumArtist = null, fetchedYear = null, artLocator = "/local/art-0.jpg", rank = 0),
            EnrichmentCandidateEntity(songId = 1L, releaseMbid = "rel-2", fetchedAlbum = null, fetchedAlbumArtist = null, fetchedYear = null, artLocator = "/local/art-1.jpg", rank = 1),
        )
        val picked = buildCandidate(pending(), song(), twoCandidates, selectedRank = 1)
        assertEquals("/local/art-1.jpg", picked.artLocator)
    }

    @Test
    fun `an out-of-range selectedRank falls back to rank 0 rather than resolving to nothing`() {
        val single = candidates(fetchedYear = "2005", releaseMbid = "rel-1")
        val comparisons = buildFieldComparisons(pending(), song(), single, selectedRank = 99)
        // rank 0 is the only element -- an out-of-range pick must still fall
        // back to it, not silently drop every release-scoped value to null.
        assertEquals("2005", comparisons.single { it.field == EnrichmentField.YEAR }.fetchedValue)
    }

    // -- Rite of the Fuller Witness, Gate 3: GENRE/ISRC/COMPOSER wiring --------
    // campaign §6 G3, §8 ruling 1 ("GENRE grain -- RECORDING-SCOPED"). All
    // three read straight off `pending`, like TITLE/ARTIST -- unaffected by
    // which release candidate is primary/selected.

    @Test
    fun `GENRE existingFileValue reads song genre, fetchedValue reads pending fetchedGenre`() {
        val songWithGenre = song().copy(genre = "Shoegaze")
        val pendingWithGenre = pending().copy(fetchedGenre = "Dream Pop")
        val comparisons = buildFieldComparisons(pendingWithGenre, songWithGenre, candidates())
        val genre = comparisons.single { it.field == EnrichmentField.GENRE }
        assertEquals("Shoegaze", genre.existingFileValue)
        assertEquals("Dream Pop", genre.fetchedValue)
    }

    @Test
    fun `ISRC existingFileValue reads song isrc, fetchedValue reads pending fetchedIsrc`() {
        val songWithIsrc = song().copy(isrc = "USRC17607839")
        val pendingWithIsrc = pending().copy(fetchedIsrc = "GBUM71029604")
        val comparisons = buildFieldComparisons(pendingWithIsrc, songWithIsrc, candidates())
        val isrc = comparisons.single { it.field == EnrichmentField.ISRC }
        assertEquals("USRC17607839", isrc.existingFileValue)
        assertEquals("GBUM71029604", isrc.fetchedValue)
    }

    @Test
    fun `COMPOSER existingFileValue reads song composer, fetchedValue reads pending fetchedComposer`() {
        val songWithComposer = song().copy(composer = "Kevin Shields")
        val pendingWithComposer = pending().copy(fetchedComposer = "Bilinda Butcher")
        val comparisons = buildFieldComparisons(pendingWithComposer, songWithComposer, candidates())
        val composer = comparisons.single { it.field == EnrichmentField.COMPOSER }
        assertEquals("Kevin Shields", composer.existingFileValue)
        assertEquals("Bilinda Butcher", composer.fetchedValue)
    }

    @Test
    fun `GENRE ISRC COMPOSER blank-existing plus fetched-present classify FILL via buildCandidate`() {
        val pendingWithHarvest = pending().copy(
            fetchedGenre = "Shoegaze",
            fetchedIsrc = "USRC17607839",
            fetchedComposer = "Kevin Shields",
        )
        val candidate = buildCandidate(pendingWithHarvest, song(), candidates())
        assertEquals(true, EnrichmentField.GENRE in candidate.verdict.fills)
        assertEquals(true, EnrichmentField.ISRC in candidate.verdict.fills)
        assertEquals(true, EnrichmentField.COMPOSER in candidate.verdict.fills)
    }

    @Test
    fun `GENRE ISRC COMPOSER absent from both pending and candidates classify NO_DATA, never a fabricated fill`() {
        val candidate = buildCandidate(pending(), song(), candidates())
        assertEquals(false, EnrichmentField.GENRE in candidate.verdict.fills)
        assertEquals(false, EnrichmentField.ISRC in candidate.verdict.fills)
        assertEquals(false, EnrichmentField.COMPOSER in candidate.verdict.fills)
        assertEquals(false, EnrichmentField.GENRE in candidate.verdict.conflicts)
        assertEquals(false, EnrichmentField.ISRC in candidate.verdict.conflicts)
        assertEquals(false, EnrichmentField.COMPOSER in candidate.verdict.conflicts)
    }

    @Test
    fun `selectedRank never affects GENRE ISRC COMPOSER -- recording-scoped, not release-scoped`() {
        val twoCandidates = listOf(
            EnrichmentCandidateEntity(songId = 1L, releaseMbid = "rel-1", fetchedAlbum = "Album Rank0", fetchedAlbumArtist = null, fetchedYear = null, rank = 0),
            EnrichmentCandidateEntity(songId = 1L, releaseMbid = "rel-2", fetchedAlbum = "Album Rank1", fetchedAlbumArtist = null, fetchedYear = null, rank = 1),
        )
        val pendingWithHarvest = pending().copy(fetchedGenre = "Shoegaze", fetchedIsrc = "USRC17607839", fetchedComposer = "Kevin Shields")
        val defaultComparisons = buildFieldComparisons(pendingWithHarvest, song(), twoCandidates)
        val pickedComparisons = buildFieldComparisons(pendingWithHarvest, song(), twoCandidates, selectedRank = 1)

        for (field in listOf(EnrichmentField.GENRE, EnrichmentField.ISRC, EnrichmentField.COMPOSER)) {
            assertEquals(
                defaultComparisons.single { it.field == field }.fetchedValue,
                pickedComparisons.single { it.field == field }.fetchedValue,
            )
        }
    }

    // -- Rite of the Even Hand ("the Fuller MB Harvest") — DISC/TRACK are no
    // longer hardcoded null; the six release-grain edition fields wire
    // through withCandidateSelection; the three recording-grain credit
    // fields read straight off `pending`. `memory/proposed/
    // campaign_rite_of_the_even_hand.md` §3ter, §9 E-G1 close.

    private fun releaseGrainCandidate(
        rank: Int = 0,
        releaseMbid: String = "rel-1",
        fetchedDiscNumber: Int? = null,
        fetchedTrackNumber: Int? = null,
        fetchedMediaFormat: String? = null,
        fetchedBarcode: String? = null,
        fetchedCountry: String? = null,
        fetchedReleaseDate: String? = null,
    ) = EnrichmentCandidateEntity(
        songId = 1L,
        releaseMbid = releaseMbid,
        fetchedAlbum = null,
        fetchedAlbumArtist = null,
        fetchedYear = null,
        rank = rank,
        fetchedDiscNumber = fetchedDiscNumber,
        fetchedTrackNumber = fetchedTrackNumber,
        fetchedMediaFormat = fetchedMediaFormat,
        fetchedBarcode = fetchedBarcode,
        fetchedCountry = fetchedCountry,
        fetchedReleaseDate = fetchedReleaseDate,
    )

    @Test
    fun `DISC and TRACK are no longer hardcoded null -- they read the primary candidate's fetched position`() {
        val candidate = releaseGrainCandidate(fetchedDiscNumber = 1, fetchedTrackNumber = 7)
        val comparisons = buildFieldComparisons(pending(), song(), listOf(candidate))

        val disc = comparisons.single { it.field == EnrichmentField.DISC }
        val track = comparisons.single { it.field == EnrichmentField.TRACK }
        assertEquals("1", disc.fetchedValue)
        assertEquals("7", track.fetchedValue)
    }

    @Test
    fun `DISC and TRACK existingFileValue reads SongEntity discNumber and trackNumber`() {
        val songWithPosition = song().copy(discNumber = 2, trackNumber = 5)
        val comparisons = buildFieldComparisons(pending(), songWithPosition, candidates())

        assertEquals("2", comparisons.single { it.field == EnrichmentField.DISC }.existingFileValue)
        assertEquals("5", comparisons.single { it.field == EnrichmentField.TRACK }.existingFileValue)
    }

    @Test
    fun `DISC and TRACK are honestly null (NO_DATA) when the primary candidate carries no confident match`() {
        val candidate = releaseGrainCandidate(fetchedDiscNumber = null, fetchedTrackNumber = null)
        val built = buildCandidate(pending(), song(), listOf(candidate))

        assertEquals(false, EnrichmentField.DISC in built.verdict.fills)
        assertEquals(false, EnrichmentField.DISC in built.verdict.conflicts)
        assertEquals(false, EnrichmentField.TRACK in built.verdict.fills)
        assertEquals(false, EnrichmentField.TRACK in built.verdict.conflicts)
    }

    @Test
    fun `the six release-grain edition fields read the primary candidate's fetched values`() {
        val candidate = releaseGrainCandidate(
            fetchedDiscNumber = 1,
            fetchedTrackNumber = 3,
            fetchedMediaFormat = "CD",
            fetchedBarcode = "0123456789012",
            fetchedCountry = "GB",
            fetchedReleaseDate = "1991-09-24",
        )
        val comparisons = buildFieldComparisons(pending(), song(), listOf(candidate))

        assertEquals("CD", comparisons.single { it.field == EnrichmentField.MEDIA }.fetchedValue)
        assertEquals("0123456789012", comparisons.single { it.field == EnrichmentField.BARCODE }.fetchedValue)
        assertEquals("GB", comparisons.single { it.field == EnrichmentField.COUNTRY }.fetchedValue)
        assertEquals("1991-09-24", comparisons.single { it.field == EnrichmentField.RELEASE_DATE }.fetchedValue)
    }

    @Test
    fun `the six release-grain edition fields existingFileValue reads the SAME SongEntity columns the Discogs leg compares against`() {
        val songWithEdition = song().copy(
            albumMedia = "Vinyl",
            albumBarcode = "9998887776665",
            country = "US",
            releaseDate = "2001",
        )
        val comparisons = buildFieldComparisons(pending(), songWithEdition, candidates())

        assertEquals("Vinyl", comparisons.single { it.field == EnrichmentField.MEDIA }.existingFileValue)
        assertEquals("9998887776665", comparisons.single { it.field == EnrichmentField.BARCODE }.existingFileValue)
        assertEquals("US", comparisons.single { it.field == EnrichmentField.COUNTRY }.existingFileValue)
        assertEquals("2001", comparisons.single { it.field == EnrichmentField.RELEASE_DATE }.existingFileValue)
    }

    @Test
    fun `withCandidateSelection re-derives all six release-grain fields, not just the original four`() {
        val rank0 = releaseGrainCandidate(
            rank = 0,
            releaseMbid = "rel-1",
            fetchedDiscNumber = 1,
            fetchedTrackNumber = 1,
            fetchedMediaFormat = "CD",
            fetchedBarcode = "rank0-barcode",
            fetchedCountry = "US",
            fetchedReleaseDate = "1999",
        )
        val rank1 = releaseGrainCandidate(
            rank = 1,
            releaseMbid = "rel-2",
            fetchedDiscNumber = 2,
            fetchedTrackNumber = 9,
            fetchedMediaFormat = "Vinyl",
            fetchedBarcode = "rank1-barcode",
            fetchedCountry = "GB",
            fetchedReleaseDate = "2001",
        )
        val defaultCandidate = buildCandidate(pending(), song(), listOf(rank0, rank1))
        val picked = defaultCandidate.withCandidateSelection(selectedRank = 1)

        fun fetchedOf(field: EnrichmentField) = picked.comparisons.single { it.field == field }.fetchedValue
        assertEquals("2", fetchedOf(EnrichmentField.DISC))
        assertEquals("9", fetchedOf(EnrichmentField.TRACK))
        assertEquals("Vinyl", fetchedOf(EnrichmentField.MEDIA))
        assertEquals("rank1-barcode", fetchedOf(EnrichmentField.BARCODE))
        assertEquals("GB", fetchedOf(EnrichmentField.COUNTRY))
        assertEquals("2001", fetchedOf(EnrichmentField.RELEASE_DATE))
    }

    @Test
    fun `PRODUCER MIXER ENGINEER read straight off pending, unaffected by which candidate is selected`() {
        val rank0 = releaseGrainCandidate(rank = 0, releaseMbid = "rel-1")
        val rank1 = releaseGrainCandidate(rank = 1, releaseMbid = "rel-2")
        val pendingWithCredits = pending().copy(
            fetchedProducer = "Some Producer",
            fetchedMixer = "Some Mixer",
            fetchedEngineer = "Some Engineer",
        )
        val defaultComparisons = buildFieldComparisons(pendingWithCredits, song(), listOf(rank0, rank1))
        val pickedComparisons = buildFieldComparisons(pendingWithCredits, song(), listOf(rank0, rank1), selectedRank = 1)

        for (field in listOf(EnrichmentField.PRODUCER, EnrichmentField.MIXER, EnrichmentField.ENGINEER)) {
            assertEquals(
                defaultComparisons.single { it.field == field }.fetchedValue,
                pickedComparisons.single { it.field == field }.fetchedValue,
            )
        }
        assertEquals("Some Producer", defaultComparisons.single { it.field == EnrichmentField.PRODUCER }.fetchedValue)
        assertEquals("Some Mixer", defaultComparisons.single { it.field == EnrichmentField.MIXER }.fetchedValue)
        assertEquals("Some Engineer", defaultComparisons.single { it.field == EnrichmentField.ENGINEER }.fetchedValue)
    }

    @Test
    fun `PRODUCER MIXER ENGINEER existingFileValue reads SongEntity producer mixer engineer`() {
        val songWithCredits = song().copy(producer = "File Producer", mixer = "File Mixer", engineer = "File Engineer")
        val comparisons = buildFieldComparisons(pending(), songWithCredits, candidates())

        assertEquals("File Producer", comparisons.single { it.field == EnrichmentField.PRODUCER }.existingFileValue)
        assertEquals("File Mixer", comparisons.single { it.field == EnrichmentField.MIXER }.existingFileValue)
        assertEquals("File Engineer", comparisons.single { it.field == EnrichmentField.ENGINEER }.existingFileValue)
    }

    @Test
    fun `PRODUCER MIXER ENGINEER survive an empty candidate list -- the grain-split Logis counterexample`() {
        // The exact shape the grain split exists to guard: a recording that
        // resolved credits but zero release candidates (an honest RELEASE-
        // stage "no release resolved" absence) must not silently drop the
        // three recording-grain credit fields along with the empty candidate
        // set — they are read off `pending`, never off `candidates`.
        val pendingWithCredits = pending().copy(
            fetchedProducer = "Some Producer",
            fetchedMixer = "Some Mixer",
            fetchedEngineer = "Some Engineer",
        )
        val comparisons = buildFieldComparisons(pendingWithCredits, song(), emptyList())

        assertEquals("Some Producer", comparisons.single { it.field == EnrichmentField.PRODUCER }.fetchedValue)
        assertEquals("Some Mixer", comparisons.single { it.field == EnrichmentField.MIXER }.fetchedValue)
        assertEquals("Some Engineer", comparisons.single { it.field == EnrichmentField.ENGINEER }.fetchedValue)
    }

    // -- Rite of the Settled Ledger, Gate 3 (G3a/M1) — ART existingFileValue
    // is no longer hard-coded null, and isArtOffered is the sibling signal
    // that turns a differing art-having comparison into an opt-in swap.
    // `memory/proposed/campaign_rite_of_the_settled_ledger.md` §5 G3.

    @Test
    fun `ART existingFileValue reads embeddedArtPath over albumArtUri when both are present`() {
        val artHavingSong = song().copy(embeddedArtPath = "/cache/embedded.jpg", albumArtUri = "content://media/art/1")
        val comparisons = buildFieldComparisons(pending(), artHavingSong, candidates())
        assertEquals("/cache/embedded.jpg", comparisons.single { it.field == EnrichmentField.ART }.existingFileValue)
    }

    @Test
    fun `ART existingFileValue falls back to albumArtUri when embeddedArtPath is null`() {
        val artHavingSong = song().copy(embeddedArtPath = null, albumArtUri = "content://media/art/1")
        val comparisons = buildFieldComparisons(pending(), artHavingSong, candidates())
        assertEquals("content://media/art/1", comparisons.single { it.field == EnrichmentField.ART }.existingFileValue)
    }

    @Test
    fun `ART existingFileValue is null for a genuinely art-less song`() {
        val comparisons = buildFieldComparisons(pending(), song(), candidates())
        assertNull(comparisons.single { it.field == EnrichmentField.ART }.existingFileValue)
    }

    @Test
    fun `art-less song plus a fetched cover classifies FILL, never routes through isArtOffered`() {
        val withArt = candidates(releaseMbid = "rel-1").single().copy(artLocator = "/cache/fetched.jpg")
        val candidate = buildCandidate(pending(), song(), listOf(withArt))
        assertEquals(true, EnrichmentField.ART in candidate.verdict.fills)
        assertEquals(false, candidate.isArtOffered)
    }

    @Test
    fun `art-having song plus a DIFFERING fetched cover is never a FILL or a CONFLICT -- it is offered`() {
        val artHavingSong = song().copy(embeddedArtPath = "/cache/embedded.jpg")
        val withArt = candidates(releaseMbid = "rel-1").single().copy(artLocator = "/cache/fetched.jpg")
        val candidate = buildCandidate(pending(), artHavingSong, listOf(withArt))

        assertEquals(
            "ART is a soft field -- a differing value must never enter fills",
            false,
            EnrichmentField.ART in candidate.verdict.fills,
        )
        assertEquals(
            "ART must never enter conflicts either -- the CONTESTED fork trap this gate's own campaign doc names",
            false,
            EnrichmentField.ART in candidate.verdict.conflicts,
        )
        assertEquals(
            "the tier must never escalate to CONTESTED off a differing ART value alone -- pending()'s own 0.9 score plus a single resolved candidate resolves ATTESTED here",
            com.voxmachinaaudio.player.data.enrichment.EnrichmentVerdictClassifier.EnrichmentVerdictTier.ATTESTED,
            candidate.verdict.tier,
        )
        assertEquals(true, candidate.isArtOffered)
    }

    @Test
    fun `art-having song plus a MATCHING fetched cover classifies MATCH, never offered`() {
        val artHavingSong = song().copy(embeddedArtPath = "/cache/same.jpg")
        val withArt = candidates(releaseMbid = "rel-1").single().copy(artLocator = "/cache/same.jpg")
        val candidate = buildCandidate(pending(), artHavingSong, listOf(withArt))

        assertEquals(true, EnrichmentField.ART in candidate.verdict.matches)
        assertEquals(false, candidate.isArtOffered)
    }

    @Test
    fun `art-having song with no fetched cover is neither a fill, a conflict, nor offered`() {
        val artHavingSong = song().copy(embeddedArtPath = "/cache/embedded.jpg")
        val candidate = buildCandidate(pending(), artHavingSong, candidates(releaseMbid = "rel-1"))
        assertEquals(false, EnrichmentField.ART in candidate.verdict.fills)
        assertEquals(false, EnrichmentField.ART in candidate.verdict.conflicts)
        assertEquals(false, candidate.isArtOffered)
    }
}
