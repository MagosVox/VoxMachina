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

package com.voxmachinaaudio.player.ui.screens.enrichment

import com.voxmachinaaudio.player.data.db.SongEntity
import com.voxmachinaaudio.player.data.enrichment.EnrichmentCandidateEntity
import com.voxmachinaaudio.player.data.enrichment.EnrichmentStage
import com.voxmachinaaudio.player.data.enrichment.EnrichmentVerdictClassifier.EnrichmentField
import com.voxmachinaaudio.player.data.enrichment.PendingEnrichmentEntity
import com.voxmachinaaudio.player.data.enrichment.review.buildCandidate
import com.voxmachinaaudio.player.data.enrichment.review.isArtOffered
import com.voxmachinaaudio.player.ui.viewmodel.EnrichmentReviewViewModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * B-G2 remediation (Ergonomicus P1, CH-INV-11) — [tierManifestDispatchCounts],
 * the tier manifest's own field/song count computation, must equal what
 * [com.voxmachinaaudio.player.ui.viewmodel.EnrichmentReviewViewModel.acceptTier]
 * actually dispatches, never the raw `actionableFields` (fills+conflicts)
 * MEMBERSHIP count. `memory/proposed/campaign_rite_of_the_common_hand.md`
 * §6 CH-INV-11. `@RunWith(RobolectricTestRunner::class)` for the same
 * reason [com.voxmachinaaudio.player.ui.viewmodel.EnrichmentReviewViewModelPureTest]
 * needs it — [buildCandidate]'s own dependency chain touches Android stub
 * classes unusable against the default unit-test jar.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class EnrichmentReviewQueueScreenManifestCountsTest {

    private fun song(
        id: Long = 1L,
        title: String = "Original Title",
        artist: String = "Original Artist",
        albumArtist: String? = null,
        embeddedArtPath: String? = null,
        releaseYear: Int? = null,
    ) = SongEntity(
        id = id,
        title = title,
        artist = artist,
        album = "Original Album",
        albumId = 1L,
        durationMs = 180_000L,
        uri = "content://fake/$id",
        albumArtUri = null,
        embeddedArtPath = embeddedArtPath,
        artResolved = false,
        canonicalLocation = "loc/$id",
        dateAdded = 0L,
        bitDepth = 16,
        sampleRate = 44_100,
        albumArtist = albumArtist,
        releaseYear = releaseYear,
    )

    private fun pending(
        songId: Long = 1L,
        fetchedTitle: String? = null,
        fetchedArtist: String? = null,
    ) = PendingEnrichmentEntity(
        songId = songId,
        stage = EnrichmentStage.DONE,
        recordingMbid = "rec-$songId",
        score = 0.9,
        fetchedTitle = fetchedTitle,
        fetchedArtist = fetchedArtist,
        createdAtMs = 0L,
        updatedAtMs = 0L,
    )

    private fun candidates(
        songId: Long = 1L,
        fetchedAlbumArtist: String? = "Fetched Album Artist",
        artLocator: String? = null,
    ) = listOf(
        EnrichmentCandidateEntity(
            songId = songId,
            releaseMbid = "rel-$songId",
            fetchedAlbum = null,
            fetchedAlbumArtist = fetchedAlbumArtist,
            fetchedYear = "1999",
            artLocator = artLocator,
            rank = 0,
        ),
    )

    // A clean FILL row — no hard-key conflict, so CH-INV-11 never engages;
    // dispatch equals the raw actionableFields count (unchanged behavior).
    private fun cleanFillCandidate(songId: Long = 1L) = buildCandidate(
        pending(songId, fetchedTitle = "Original Title", fetchedArtist = "Original Artist"),
        song(songId, title = "Original Title", artist = "Original Artist", albumArtist = null),
        candidates(songId, fetchedAlbumArtist = "New Album Artist"),
    )

    // A conflict+fill row — TITLE hard-key CONFLICT (identity-suspect) AND
    // an independently-FILL-classified ALBUM_ARTIST. CH-INV-11's
    // defaultFieldAcceptState defaults EVERY field off here (both the
    // conflict AND the fill), so this row's dispatched contribution is
    // ZERO — the exact CH-INV-11 shape this test pins.
    private fun conflictPlusFillCandidate(songId: Long = 2L) = buildCandidate(
        pending(songId, fetchedTitle = "Different Title", fetchedArtist = null),
        song(songId, title = "My Title", albumArtist = null),
        candidates(songId, fetchedAlbumArtist = "New Album Artist"),
    )

    @Test
    fun `a clean FILL row contributes its raw actionableFields count`() {
        val candidate = cleanFillCandidate()
        val (fieldCount, songCount) = tierManifestDispatchCounts(
            tierCandidates = listOf(candidate),
            fieldAcceptStateFor = EnrichmentReviewViewModel::defaultFieldAcceptState,
        )
        val rawActionableCount = EnrichmentReviewViewModel.actionableFields(candidate).size
        assertEquals(rawActionableCount, fieldCount)
        assertEquals(1, songCount)
    }

    @Test
    fun `a CH-INV-11 conflict plus fill row contributes ZERO — its raw actionableFields count would have overstated it`() {
        val candidate = conflictPlusFillCandidate()
        val rawActionableCount = EnrichmentReviewViewModel.actionableFields(candidate).size
        assertTrue(
            "this test's own premise: the row has a NON-zero raw actionableFields " +
                "count (a hard-key CONFLICT plus at least one independent FILL) — " +
                "the exact case that used to inflate the manifest's count before " +
                "this fix",
            rawActionableCount > 0,
        )
        val (fieldCount, songCount) = tierManifestDispatchCounts(
            tierCandidates = listOf(candidate),
            fieldAcceptStateFor = EnrichmentReviewViewModel::defaultFieldAcceptState,
        )
        assertEquals(
            "CH-INV-11: defaultFieldAcceptState is ALL-false on an identity-suspect " +
                "row, so acceptTier dispatches NOTHING for it — the manifest must " +
                "disclose 0 fields, never the raw actionableFields count",
            0,
            fieldCount,
        )
        assertEquals(
            "a row that dispatches zero fields must not inflate the song count either",
            0,
            songCount,
        )
    }

    @Test
    fun `manifest counts equal the ACTUAL dispatched total across a mixed tier — not the inflated actionableFields sum`() {
        val clean = cleanFillCandidate(songId = 1L)
        val conflicted = conflictPlusFillCandidate(songId = 2L)
        val (fieldCount, songCount) = tierManifestDispatchCounts(
            tierCandidates = listOf(clean, conflicted),
            fieldAcceptStateFor = EnrichmentReviewViewModel::defaultFieldAcceptState,
        )
        val cleanRawCount = EnrichmentReviewViewModel.actionableFields(clean).size
        val conflictedRawCount = EnrichmentReviewViewModel.actionableFields(conflicted).size
        val inflatedFieldCount = cleanRawCount + conflictedRawCount
        assertTrue(
            "the inflated (pre-fix) sum would have added the conflicted row's own " +
                "non-zero raw actionableFields count on top of the clean row's — a " +
                "strictly larger, wrong number than what acceptTier actually writes",
            inflatedFieldCount > cleanRawCount,
        )
        assertEquals(
            "the FIXED count must equal only the clean row's actual dispatched " +
                "fields — the conflicted row contributes zero",
            cleanRawCount,
            fieldCount,
        )
        assertEquals("only the clean row actually dispatches — song count is 1, not 2", 1, songCount)
    }

    // ── tierManifestIsOverwrite — [Ergonomicus P1-b, Regent-approved]
    // Veritas remediation ("honest mode-aware confirm copy"), Campaign B
    // (Rite of the Common Hand), Gate 3. ────────────────────────────────

    @Test
    fun `a clean FILL-only tier is never an overwrite`() {
        val clean = cleanFillCandidate()
        assertEquals(
            false,
            tierManifestIsOverwrite(
                tierCandidates = listOf(clean),
                fieldAcceptStateFor = EnrichmentReviewViewModel::defaultFieldAcceptState,
            ),
        )
    }

    @Test
    fun `a conflict-carrying row at its FILL-only default is NOT an overwrite — membership alone is not dispatch`() {
        // conflictPlusFillCandidate's own conflict field defaults OFF
        // (CH-INV-11 identitySuspect) and is never touched here — the exact
        // "carries a conflict but nothing is actually toggled on" case this
        // function must NOT report as an overwrite.
        val conflicted = conflictPlusFillCandidate()
        assertTrue(
            "sanity — this fixture must genuinely carry a conflict for this test to mean anything",
            conflicted.verdict.conflicts.isNotEmpty(),
        )
        assertEquals(
            false,
            tierManifestIsOverwrite(
                tierCandidates = listOf(conflicted),
                fieldAcceptStateFor = EnrichmentReviewViewModel::defaultFieldAcceptState,
            ),
        )
    }

    @Test
    fun `a conflict field explicitly toggled ON IS an overwrite`() {
        val conflicted = conflictPlusFillCandidate()
        val conflictField = conflicted.verdict.conflicts.first()
        val toggledOn: (com.voxmachinaaudio.player.data.enrichment.review.EnrichmentCandidate) -> Map<com.voxmachinaaudio.player.data.enrichment.EnrichmentVerdictClassifier.EnrichmentField, Boolean> =
            { candidate -> EnrichmentReviewViewModel.defaultFieldAcceptState(candidate) + (conflictField to true) }
        assertEquals(
            true,
            tierManifestIsOverwrite(
                tierCandidates = listOf(conflicted),
                fieldAcceptStateFor = toggledOn,
            ),
        )
    }

    // ── Rite of the Settled Ledger, Gate 4 (Forge World Juris [P1]) — the
    // ART overwrite signal must key off [isArtOffered] (an art-HAVING song
    // with a differing fetched cover), never `ART in verdict.fills` (which,
    // post-G3, means the OPPOSITE: an art-LESS song being offered its first
    // cover — a plain add). ─────────────────────────────────────────────

    // Art-LESS song (no embeddedArtPath/albumArtUri) + a resolved fetched
    // cover — classifies ART as FILL (a genuine add), isArtOffered == false.
    private fun artLessFillCandidate(songId: Long = 3L) = buildCandidate(
        pending(songId, fetchedTitle = "Original Title", fetchedArtist = "Original Artist"),
        song(songId, title = "Original Title", artist = "Original Artist", embeddedArtPath = null),
        candidates(songId, fetchedAlbumArtist = null, artLocator = "https://example/cover-3.jpg"),
    )

    // Art-HAVING song (embeddedArtPath set) + a DIFFERING fetched cover —
    // classifies ART as KEEP_MINE (soft field, never in fills/conflicts),
    // isArtOffered == true (the genuine opt-in swap).
    private fun artOfferedSwapCandidate(songId: Long = 4L) = buildCandidate(
        pending(songId, fetchedTitle = "Original Title", fetchedArtist = "Original Artist"),
        song(songId, title = "Original Title", artist = "Original Artist", embeddedArtPath = "file:///art/original-4.jpg"),
        candidates(songId, fetchedAlbumArtist = null, artLocator = "https://example/cover-4.jpg"),
    )

    @Test
    fun `an art-LESS song is a plain FILL, not an offered swap`() {
        val candidate = artLessFillCandidate()
        assertTrue("sanity — ART must classify FILL for an art-less song", EnrichmentField.ART in candidate.verdict.fills)
        assertFalse("an art-less song is never an offered swap", candidate.isArtOffered)
    }

    @Test
    fun `an art-HAVING differing cover is a genuine offered swap, never a fill`() {
        val candidate = artOfferedSwapCandidate()
        assertFalse("ART must never classify FILL for an art-having song", EnrichmentField.ART in candidate.verdict.fills)
        assertTrue("an art-having song with a differing fetched cover IS an offered swap", candidate.isArtOffered)
    }

    @Test
    fun `an art-LESS song with ART toggled on is counted as a fill, NOT a replace`() {
        val candidate = artLessFillCandidate()
        val toggledOn: (com.voxmachinaaudio.player.data.enrichment.review.EnrichmentCandidate) -> Map<EnrichmentField, Boolean> =
            { c -> EnrichmentReviewViewModel.defaultFieldAcceptState(c) + (EnrichmentField.ART to true) }
        assertEquals(
            "an art-less ADD toggled on must never read as an overwrite",
            false,
            tierManifestIsOverwrite(
                tierCandidates = listOf(candidate),
                fieldAcceptStateFor = toggledOn,
            ),
        )
        val (fieldCount, songCount) = tierManifestDispatchCounts(
            tierCandidates = listOf(candidate),
            fieldAcceptStateFor = toggledOn,
        )
        assertTrue("the toggled-on ART add must still be counted toward the dispatched field/fill total", fieldCount > 0)
        assertEquals(1, songCount)
    }

    @Test
    fun `an art-HAVING offered swap toggled on IS counted as a replace`() {
        val candidate = artOfferedSwapCandidate()
        val toggledOn: (com.voxmachinaaudio.player.data.enrichment.review.EnrichmentCandidate) -> Map<EnrichmentField, Boolean> =
            { c -> EnrichmentReviewViewModel.defaultFieldAcceptState(c) + (EnrichmentField.ART to true) }
        assertEquals(
            "a genuine offered swap toggled on must read as an overwrite",
            true,
            tierManifestIsOverwrite(
                tierCandidates = listOf(candidate),
                fieldAcceptStateFor = toggledOn,
            ),
        )
    }

    @Test
    fun `an art-HAVING offered swap left at its default OFF is NOT an overwrite`() {
        val candidate = artOfferedSwapCandidate()
        assertEquals(
            "membership (isArtOffered) alone is not dispatch — the toggle must be ON",
            false,
            tierManifestIsOverwrite(
                tierCandidates = listOf(candidate),
                fieldAcceptStateFor = EnrichmentReviewViewModel::defaultFieldAcceptState,
            ),
        )
    }

    // ── Settled Ledger integration-Veritas remediation (Juris P1 /
    // Ergonomicus P1) — [queueRowShowsNewCoverArtCue], the row's own
    // "SIXTH consumer" cue predicate. A song whose title/artist/album/year
    // all MATCH (or carry nothing fetched to compare) but whose cover
    // differs must surface the cue — [ReadyQueueRow]'s own
    // `fillCount`/`conflictCount`-gated count/checkbox is BY DESIGN blind to
    // an offered ART swap (isArtOffered's KEEP_MINE classification never
    // populates `verdict.fills`/`verdict.conflicts`), so without this cue
    // the row renders with no count at all — reading as "already done" when
    // it is not. ─────────────────────────────────────────────────────────

    // Art-HAVING song, EVERY other field matching what was fetched (no FILL,
    // no CONFLICT) — the exact `fills=0, conflicts=0, isArtOffered=true`
    // shape the Forge World review named. `releaseYear = 1999` matches
    // `candidates()`'s own hardcoded `fetchedYear = "1999"` so YEAR classifies
    // MATCH, never FILL — the ONE fixture detail that differs from
    // [artOfferedSwapCandidate] above (which leaves YEAR an incidental FILL).
    private fun artOnlyOfferedCandidate(songId: Long = 5L) = buildCandidate(
        pending(songId, fetchedTitle = "Original Title", fetchedArtist = "Original Artist"),
        song(
            songId,
            title = "Original Title",
            artist = "Original Artist",
            embeddedArtPath = "file:///art/original-5.jpg",
            releaseYear = 1999,
        ),
        candidates(songId, fetchedAlbumArtist = null, artLocator = "https://example/cover-5.jpg"),
    )

    @Test
    fun `art-only-offered row fixture premise — fills and conflicts are both empty, isArtOffered is true`() {
        val candidate = artOnlyOfferedCandidate()
        assertTrue("fixture premise: no fills", candidate.verdict.fills.isEmpty())
        assertTrue("fixture premise: no conflicts", candidate.verdict.conflicts.isEmpty())
        assertTrue("fixture premise: a genuine offered cover swap", candidate.isArtOffered)
    }

    @Test
    fun `queueRowShowsNewCoverArtCue is true for an art-only-offered row — the row must surface the new cue, never read as blank-done`() {
        val candidate = artOnlyOfferedCandidate()
        assertTrue(
            "an art-only-offered row (fills=0, conflicts=0, isArtOffered=true) must surface " +
                "ReadyQueueRow's new cover-art cue — this is the SIXTH isArtOffered consumer " +
                "the Forge World review found missing (Juris P1 / Ergonomicus P1)",
            queueRowShowsNewCoverArtCue(candidate),
        )
    }

    @Test
    fun `queueRowShowsNewCoverArtCue is false for a clean FILL row and for an art-LESS song`() {
        assertFalse(
            "a row with actionable fills is already visibly not-done — no extra cue needed",
            queueRowShowsNewCoverArtCue(cleanFillCandidate()),
        )
        assertFalse(
            "an art-less song is never an offered swap — no cue to surface",
            queueRowShowsNewCoverArtCue(artLessFillCandidate()),
        )
    }

    // Fixup re-verify (Logis [P2]) — the sibling art-HAVING fixtures above
    // ([artOfferedSwapCandidate]) plus a co-occurring TITLE conflict AND
    // ALBUM_ARTIST fill (mirrors [conflictPlusFillCandidate]'s own shape).
    // Unlike [conflictPlusFillCandidate], this fixture genuinely carries
    // `isArtOffered == true` — the art-having song's fetched cover differs
    // from its embedded one — so a test built on it actually exercises the
    // `fills.isEmpty() && conflicts.isEmpty()` short-circuit in
    // [queueRowShowsNewCoverArtCue] rather than merely riding along on
    // `isArtOffered == false`.
    private fun artOfferedPlusConflictCandidate(songId: Long = 6L) = buildCandidate(
        pending(songId, fetchedTitle = "Different Title", fetchedArtist = null),
        song(songId, title = "My Title", embeddedArtPath = "file:///art/original-6.jpg"),
        candidates(songId, fetchedAlbumArtist = "New Album Artist", artLocator = "https://example/cover-6.jpg"),
    )

    @Test
    fun `queueRowShowsNewCoverArtCue is false when isArtOffered is true but the row ALSO carries a fill or conflict`() {
        // Fixup re-verify (Logis [P2]) — the prior fixture here
        // (conflictPlusFillCandidate) never set isArtOffered == true at all,
        // so this test passed for the wrong reason: `isArtOffered == false`
        // alone already fails queueRowShowsNewCoverArtCue's own AND, without
        // ever reaching the fills/conflicts-non-empty conjunction this test
        // claims to prove. artOfferedPlusConflictCandidate genuinely carries
        // isArtOffered == true (art-having song, differing fetched cover) AND
        // a co-occurring conflict/fill, so the assertion below is now false
        // BECAUSE of the fills/conflicts conjunction, not in spite of it.
        val conflicted = artOfferedPlusConflictCandidate()
        assertTrue(
            "fixture premise: isArtOffered must genuinely be true for this test to mean anything",
            conflicted.isArtOffered,
        )
        assertTrue(
            "fixture premise: the row must genuinely carry a non-empty fill or conflict",
            conflicted.verdict.fills.isNotEmpty() || conflicted.verdict.conflicts.isNotEmpty(),
        )
        assertFalse(
            "a row with a non-empty fills/conflicts set already has its own visible cue",
            queueRowShowsNewCoverArtCue(conflicted),
        )
    }
}
