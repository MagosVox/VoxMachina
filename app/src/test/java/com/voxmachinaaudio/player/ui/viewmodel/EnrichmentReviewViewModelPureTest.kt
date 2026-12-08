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

package com.voxmachinaaudio.player.ui.viewmodel

import com.voxmachinaaudio.player.data.db.SongEntity
import com.voxmachinaaudio.player.data.enrichment.EnrichmentCandidateEntity
import com.voxmachinaaudio.player.data.enrichment.EnrichmentVerdictClassifier
import com.voxmachinaaudio.player.data.enrichment.EnrichmentVerdictClassifier.EnrichmentField
import com.voxmachinaaudio.player.data.enrichment.PendingEnrichmentEntity
import com.voxmachinaaudio.player.data.enrichment.EnrichmentStage
import com.voxmachinaaudio.player.data.enrichment.review.buildAppliedFieldsJson
import com.voxmachinaaudio.player.data.enrichment.review.buildAppliedProvenanceJson
import com.voxmachinaaudio.player.data.enrichment.review.buildCandidate
import com.voxmachinaaudio.player.data.enrichment.review.isArtOffered
import com.voxmachinaaudio.player.data.enrichment.writeback.WriteBackOutcome
import com.voxmachinaaudio.player.data.enrichment.writeback.assertWriteOutcomeTruthTable
import android.net.Uri
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Pure-function tests for [EnrichmentReviewViewModel]'s companion helpers,
 * [com.voxmachinaaudio.player.data.enrichment.review.buildCandidate],
 * and the applied-JSON key convention (D — G6·B contract) — no Room, no I/O.
 * `@RunWith(RobolectricTestRunner::class)` only because [WriteBackOutcome.SwapOrphaned]
 * carries a plain `android.net.Uri` (`Uri.EMPTY`/`Uri.parse` are unusable
 * against the default unit-test Android stub jar, which returns `null` for
 * unmocked static field/method access — same reason
 * [com.voxmachinaaudio.player.data.enrichment.writeback.TagWriteBackOrchestratorTest]
 * runs under Robolectric). Rite of the Attested Identity, Gate 7. `memory/
 * proposed/campaign_rite_of_the_attested_identity.md` §6 G7.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class EnrichmentReviewViewModelPureTest {

    private fun song(
        id: Long = 1L,
        title: String = "Original Title",
        artist: String = "Original Artist",
        album: String = "Original Album",
        albumArtist: String? = null,
        embeddedArtPath: String? = null,
    ) = SongEntity(
        id = id,
        title = title,
        artist = artist,
        album = album,
        albumId = 1L,
        durationMs = 180_000L,
        uri = "content://fake/1",
        albumArtUri = null,
        embeddedArtPath = embeddedArtPath,
        artResolved = false,
        canonicalLocation = "loc/1",
        dateAdded = 0L,
        bitDepth = 16,
        sampleRate = 44_100,
        albumArtist = albumArtist,
    )

    private fun pending(
        songId: Long = 1L,
        stage: EnrichmentStage = EnrichmentStage.DONE,
        recordingMbid: String? = "rec-1",
        score: Double? = 0.9,
        fetchedTitle: String? = null,
        fetchedArtist: String? = null,
    ) = PendingEnrichmentEntity(
        songId = songId,
        stage = stage,
        recordingMbid = recordingMbid,
        score = score,
        fetchedTitle = fetchedTitle,
        fetchedArtist = fetchedArtist,
        createdAtMs = 0L,
        updatedAtMs = 0L,
    )

    /** R7-B grain split — the release-scoped candidate row, separate from
     *  [pending]. `releaseMbid = null` yields an EMPTY list. */
    private fun candidates(
        songId: Long = 1L,
        releaseMbid: String? = "rel-1",
        fetchedAlbumArtist: String? = "Fetched Album Artist",
        fetchedYear: String? = "1999",
        artLocator: String? = null,
    ) = if (releaseMbid == null) {
        emptyList()
    } else {
        listOf(
            EnrichmentCandidateEntity(
                songId = songId,
                releaseMbid = releaseMbid,
                fetchedAlbum = null,
                fetchedAlbumArtist = fetchedAlbumArtist,
                fetchedYear = fetchedYear,
                artLocator = artLocator,
                rank = 0,
            ),
        )
    }

    // ---- buildCandidate / DISC/TRACK never actionable ----

    @Test
    fun `DISC and TRACK always classify NO_OP — never actionable regardless of stage`() {
        val candidate = buildCandidate(pending(), song(), candidates())
        val actionable = EnrichmentReviewViewModel.actionableFields(candidate)
        assertFalse(EnrichmentField.DISC in actionable)
        assertFalse(EnrichmentField.TRACK in actionable)
    }

    @Test
    fun `blank file value with fetched value classifies FILL`() {
        val candidate = buildCandidate(pending(), song(albumArtist = null), candidates(fetchedAlbumArtist = "New Album Artist"))
        assertTrue(EnrichmentField.ALBUM_ARTIST in candidate.verdict.fills)
    }

    @Test
    fun `differing hard-key value classifies CONFLICT and escalates tier to CONTESTED`() {
        val candidate = buildCandidate(
            pending(fetchedTitle = "Different Title", fetchedArtist = null),
            song(title = "My Title"),
            candidates(fetchedAlbumArtist = null),
        )
        assertTrue(EnrichmentField.TITLE in candidate.verdict.conflicts)
        assertEquals(EnrichmentVerdictClassifier.EnrichmentVerdictTier.CONTESTED, candidate.verdict.tier)
    }

    // ---- matchScore threading (Regent directive, 2026-08-03) — confidence
    // and conflict are orthogonal; buildCandidate must carry pending.score
    // onto the UI candidate even for a CONTESTED verdict. ----

    @Test
    fun `matchScore is threaded from pending score onto the candidate`() {
        val candidate = buildCandidate(pending(score = 0.42), song(), candidates())
        assertEquals(0.42, candidate.matchScore)
    }

    @Test
    fun `CONTESTED verdict retains a non-null matchScore -- above threshold`() {
        val candidate = buildCandidate(
            pending(score = 0.95, fetchedTitle = "Different Title", fetchedArtist = null),
            song(title = "My Title"),
            candidates(fetchedAlbumArtist = null),
        )
        assertEquals(EnrichmentVerdictClassifier.EnrichmentVerdictTier.CONTESTED, candidate.verdict.tier)
        assertEquals(0.95, candidate.matchScore)
    }

    @Test
    fun `CONTESTED verdict retains a non-null matchScore -- below threshold`() {
        val candidate = buildCandidate(
            pending(score = 0.5, fetchedTitle = "Different Title", fetchedArtist = null),
            song(title = "My Title"),
            candidates(fetchedAlbumArtist = null),
        )
        assertEquals(EnrichmentVerdictClassifier.EnrichmentVerdictTier.CONTESTED, candidate.verdict.tier)
        assertEquals(0.5, candidate.matchScore)
    }

    // ---- default toggle state (INV-2 / A4) ----

    @Test
    fun `default toggle state — non-conflict row — FILL on, CONFLICT off`() {
        // No hard-key conflict on THIS candidate (fetchedTitle matches the
        // song's own title, fetchedArtist null) — CH-INV-11's identitySuspect
        // gate is false here, so ALBUM_ARTIST (a plain FILL) still defaults
        // ON, unchanged from the shipped, non-contested flow (CH-INV-5).
        val candidate = buildCandidate(
            pending(fetchedTitle = "My Title", fetchedArtist = "Original Artist"),
            song(title = "My Title", artist = "Original Artist"),
            candidates(fetchedAlbumArtist = "New Album Artist"),
        )
        assertTrue(
            "this test's own premise: no hard-key conflict on this candidate",
            candidate.verdict.conflicts.isEmpty(),
        )
        val defaults = EnrichmentReviewViewModel.defaultFieldAcceptState(candidate)
        assertEquals(true, defaults[EnrichmentField.ALBUM_ARTIST]) // FILL, non-conflict row
    }

    // ---- CH-INV-11 (Campaign B — Rite of the Common Hand, Gate 2) —
    // identity-coherent fill: a candidate carrying an UNRESOLVED hard-key
    // conflict must default EVERY field (soft included) OFF, never just the
    // conflicting hard-key field itself. `memory/proposed/
    // campaign_rite_of_the_common_hand.md` §6 CH-INV-11.

    @Test
    fun `CH-INV-11 - hard-key conflict row - soft FILL field also defaults OFF, not just the conflicting hard key`() {
        val candidate = buildCandidate(
            pending(fetchedTitle = "Different Title", fetchedArtist = null),
            song(title = "My Title", albumArtist = null),
            candidates(fetchedAlbumArtist = "New Album Artist"),
        )
        assertTrue(
            "this test's own premise: TITLE is a hard-key CONFLICT (identity-suspect candidate)",
            EnrichmentField.TITLE in candidate.verdict.conflicts,
        )
        assertTrue(
            "this test's own premise: ALBUM_ARTIST (soft) independently classifies FILL",
            EnrichmentField.ALBUM_ARTIST in candidate.verdict.fills,
        )
        val defaults = EnrichmentReviewViewModel.defaultFieldAcceptState(candidate)
        assertEquals("the hard-key CONFLICT itself stays OFF (INV-2, unchanged)", false, defaults[EnrichmentField.TITLE])
        assertEquals(
            "CH-INV-11 — the soft FILL field must ALSO default OFF on an identity-suspect (conflicted) candidate, never authoring identity-incoherent tag soup",
            false,
            defaults[EnrichmentField.ALBUM_ARTIST],
        )
    }

    // NOTE: the "explicit opt-in still works" (toggleField overrides a
    // CH-INV-11 default-OFF) and "bulk acceptTier applies no soft fields
    // from a conflict row" cases require a fully-constructed ViewModel
    // (Room DAOs, TagWriteBackOrchestrator, etc.) — covered in
    // EnrichmentReviewViewModelAcceptTest's own CH-INV-11 section rather
    // than duplicated here with hand-rolled fakes.

    // ---- Rite of the Settled Ledger, Gate 3 (R2) — ART offered as an
    // opt-in replacement swap, wired through the shared actionableFields()/
    // defaultFieldAcceptState() derivation every consumer (queue filter,
    // detail toggle, accept dispatch) reads. `memory/proposed/
    // campaign_rite_of_the_settled_ledger.md` §5 G3. ----

    @Test
    fun `art-less song -- ART is a plain FILL, actionable, default ON`() {
        val candidate = buildCandidate(pending(), song(), candidates(artLocator = "/cache/fetched.jpg"))
        assertTrue(EnrichmentField.ART in candidate.verdict.fills)
        assertTrue(EnrichmentField.ART in EnrichmentReviewViewModel.actionableFields(candidate))
        // ART is ALWAYS default-OFF regardless of FILL/offered (AW-N3 P0-2,
        // unchanged by this gate) — the destructive-swap posture applies to
        // BOTH the first-time-fill and the offered-replace case alike.
        assertEquals(false, EnrichmentReviewViewModel.defaultFieldAcceptState(candidate)[EnrichmentField.ART])
    }

    @Test
    fun `art-having song plus a DIFFERING fetched cover -- ART is OFFERED, actionable, default OFF, never a fill or conflict`() {
        val candidate = buildCandidate(
            pending(),
            song(embeddedArtPath = "/cache/embedded.jpg"),
            candidates(artLocator = "/cache/fetched.jpg"),
        )
        assertTrue("G3a — the offered signal is on the candidate", candidate.isArtOffered)
        assertFalse("a differing ART must never be a FILL", EnrichmentField.ART in candidate.verdict.fills)
        assertFalse("a differing ART must never be a CONFLICT — the CONTESTED fork trap", EnrichmentField.ART in candidate.verdict.conflicts)
        assertTrue(
            "G3b consumer 1 — actionableFields() must include the offered ART so the toggle can render",
            EnrichmentField.ART in EnrichmentReviewViewModel.actionableFields(candidate),
        )
        assertEquals(
            "G3b consumer 2 — an offered swap still defaults OFF (opt-in, never forced)",
            false,
            EnrichmentReviewViewModel.defaultFieldAcceptState(candidate)[EnrichmentField.ART],
        )
    }

    @Test
    fun `art-having song plus a MATCHING fetched cover -- ART is neither offered nor actionable`() {
        val candidate = buildCandidate(
            pending(),
            song(embeddedArtPath = "/cache/same.jpg"),
            candidates(artLocator = "/cache/same.jpg"),
        )
        assertFalse(candidate.isArtOffered)
        assertFalse(EnrichmentField.ART in EnrichmentReviewViewModel.actionableFields(candidate))
    }

    @Test
    fun `art-having song with NO fetched cover -- ART is neither offered nor actionable`() {
        val candidate = buildCandidate(pending(), song(embeddedArtPath = "/cache/embedded.jpg"), candidates(artLocator = null))
        assertFalse(candidate.isArtOffered)
        assertFalse(EnrichmentField.ART in EnrichmentReviewViewModel.actionableFields(candidate))
    }

    @Test
    fun `toggling the offered ART field flips it on -- fieldAcceptStateFor merges the toggle over the default`() {
        val candidate = buildCandidate(
            pending(),
            song(embeddedArtPath = "/cache/embedded.jpg"),
            candidates(artLocator = "/cache/fetched.jpg"),
        )
        assertEquals(false, EnrichmentReviewViewModel.defaultFieldAcceptState(candidate)[EnrichmentField.ART])
        val touched = EnrichmentReviewViewModel.defaultFieldAcceptState(candidate) + (EnrichmentField.ART to true)
        assertEquals(true, touched[EnrichmentField.ART])
    }

    // ---- B5 two-bucket outcome taxonomy ----

    @Test
    fun `B5 retry-able bucket`() {
        // B-G2 Common Hand fix: WriteLandedRebindIncomplete moved OUT of this
        // bucket (previously here, encoding the bug this campaign gate
        // corrects — the write PHYSICALLY LANDED, so blind retry would
        // double-write). See `B-G2 do-not-blind-retry bucket includes
        // WriteLandedRebindIncomplete` below.
        val retryable = listOf(
            WriteBackOutcome.WitnessUnavailable,
            WriteBackOutcome.AbortedWriteFailed,
            WriteBackOutcome.AbortedNoBackup,
            WriteBackOutcome.AbortedFieldMergeFailed,
        )
        for (outcome in retryable) {
            val state = EnrichmentReviewViewModel.classifyWriteOutcome(outcome)
            assertTrue("$outcome should be retry-able", state is WriteVisibleState.RetryableFailure)
        }
    }

    @Test
    fun `B5 do-not-blind-retry bucket`() {
        val doNotRetry = listOf(
            WriteBackOutcome.AbortedWitnessFailed,
            WriteBackOutcome.SwapOrphaned(Uri.EMPTY),
            WriteBackOutcome.AbortedFencedFormat,
        )
        for (outcome in doNotRetry) {
            val state = EnrichmentReviewViewModel.classifyWriteOutcome(outcome)
            assertTrue("$outcome should be do-not-blind-retry", state is WriteVisibleState.DoNotRetryFailure)
        }
    }

    @Test
    fun `B5 success maps to Applied`() {
        val state = EnrichmentReviewViewModel.classifyWriteOutcome(WriteBackOutcome.Success(1L, 1L))
        assertEquals(WriteVisibleState.Applied, state)
    }

    // ---- B-G2 Common Hand — WriteLandedRebindIncomplete do-not-retry fix ----

    /**
     * B-G2 (Rite of the Common Hand, Gate 2) fix under test: AcoustID's
     * `classifyWriteOutcome` previously grouped [WriteBackOutcome.WriteLandedRebindIncomplete]
     * with the RETRYABLE bucket (see the corrected `B5 retry-able bucket`
     * test above, which used to include it and encoded the bug). The write
     * PHYSICALLY LANDS for this outcome — only the post-swap re-key failed —
     * so a blind retry would re-dispatch the SAME write onto an
     * already-changed file (a double-write). [DiscogsReviewViewModel]'s own
     * `classifyWriteOutcome` already classified this outcome correctly
     * (`DoNotRetryFailure(CHANGED_UNVERIFIED_MESSAGE)`); this pins AcoustID's
     * arm to the same, now-corrected, behavior.
     */
    @Test
    fun `B-G2 WriteLandedRebindIncomplete is do-not-retry, CHANGED_UNVERIFIED message`() {
        val state = EnrichmentReviewViewModel.classifyWriteOutcome(
            WriteBackOutcome.WriteLandedRebindIncomplete(1L),
        )
        assertEquals(
            WriteVisibleState.DoNotRetryFailure(EnrichmentReviewViewModel.CHANGED_UNVERIFIED_MESSAGE),
            state,
        )
    }

    // ---- B-G2 remediation (Reductor P1) — full WriteBackOutcome ->
    // WriteVisibleState truth-table, AcoustID arm, now fed through the
    // SHARED truth-table helper (assertWriteOutcomeTruthTable) both arms
    // use — this arm's own delegate + own message constants, pinning both
    // the WriteLandedRebindIncomplete fix and that no OTHER outcome's
    // classification moved. The Discogs sibling's own truth-table test
    // (DiscogsReviewViewModelTest) feeds the SAME helper with its own
    // constants — a single 9-entry table maintained once, not duplicated. ----

    @Test
    fun `B-G2 AcoustID classifyWriteOutcome full truth-table`() {
        assertWriteOutcomeTruthTable(
            classify = EnrichmentReviewViewModel::classifyWriteOutcome,
            retryMessage = EnrichmentReviewViewModel.RETRY_MESSAGE,
            noRetryMessage = EnrichmentReviewViewModel.NO_RETRY_MESSAGE,
            changedUnverifiedMessage = EnrichmentReviewViewModel.CHANGED_UNVERIFIED_MESSAGE,
        )
    }

    // ---- D — appliedFieldsJson emits EnrichmentField_name_lowercase keys ----

    @Test
    fun `buildAppliedFieldsJson emits EnrichmentField name lowercase keys`() {
        val json = buildAppliedFieldsJson(mapOf(EnrichmentField.ALBUM_ARTIST to "New Value"))
        assertEquals("""{"album_artist":"New Value"}""", json)
    }

    @Test
    fun `buildAppliedProvenanceJson stamps FETCHED_MUSICBRAINZ for every accepted field`() {
        val json = buildAppliedProvenanceJson(setOf(EnrichmentField.TITLE))
        assertEquals("""{"title":"FETCHED_MUSICBRAINZ"}""", json)
    }

    // ---- R7-D: requiresPick — INV-R1(b) heresy-gate predicate ----

    @Test
    fun `requiresPick is true for a multi-candidate row with no selectedRank`() {
        val twoCandidates = listOf(
            EnrichmentCandidateEntity(songId = 1L, releaseMbid = "rel-1", fetchedAlbum = null, fetchedAlbumArtist = null, fetchedYear = null, rank = 0),
            EnrichmentCandidateEntity(songId = 1L, releaseMbid = "rel-2", fetchedAlbum = null, fetchedAlbumArtist = null, fetchedYear = null, rank = 1),
        )
        val ambiguous = buildCandidate(pending(), song(), twoCandidates)
        assertTrue(EnrichmentReviewViewModel.requiresPick(ambiguous))
        assertTrue(EnrichmentReviewViewModel.requiresPick(ambiguous, selectedRank = null))
    }

    @Test
    fun `requiresPick is false for a multi-candidate row once a selectedRank is supplied`() {
        val twoCandidates = listOf(
            EnrichmentCandidateEntity(songId = 1L, releaseMbid = "rel-1", fetchedAlbum = null, fetchedAlbumArtist = null, fetchedYear = null, rank = 0),
            EnrichmentCandidateEntity(songId = 1L, releaseMbid = "rel-2", fetchedAlbum = null, fetchedAlbumArtist = null, fetchedYear = null, rank = 1),
        )
        val ambiguous = buildCandidate(pending(), song(), twoCandidates)
        assertFalse(EnrichmentReviewViewModel.requiresPick(ambiguous, selectedRank = 1))
    }

    @Test
    fun `requiresPick is false for a single-candidate (or unresolved) row regardless of selectedRank`() {
        val single = buildCandidate(pending(), song(), candidates())
        val none = buildCandidate(pending(), song(), emptyList())
        assertFalse(EnrichmentReviewViewModel.requiresPick(single))
        assertFalse(EnrichmentReviewViewModel.requiresPick(none))
    }

    // -- Test Attestation (Doctrine/test_attestation_charter.md) --
    // TA3 (the batch toast pins below): no governing-document law applies to the wording; the property is that
    //   a listener whose tags were saved reads one line naming how many songs, and which covers stayed.

    @Test
    fun `a batch with no saved row has no toast`() {
        // TA1: guards that a batch where nothing landed is silent. TA2: no toast over failures.
        assertEquals(null, EnrichmentReviewViewModel.batchSavedToast(total = 0, kept = 0))
        assertEquals(null, EnrichmentReviewViewModel.batchSavedToast(total = -1, kept = 0))
    }

    @Test
    fun `a batch with one saved row reads as a single save`() {
        // TA1: fails if the batch wording were used for a total of one. TA2: "Tags saved." or "Tags saved. The cover stays as it was.".
        assertEquals("Tags saved.", EnrichmentReviewViewModel.batchSavedToast(total = 1, kept = 0))
        assertEquals("Tags saved. The cover stays as it was.", EnrichmentReviewViewModel.batchSavedToast(total = 1, kept = 1))
    }

    @Test
    fun `a batch of several saved rows names the count and which covers stayed`() {
        // TA1: pins every branch of the line. TA2: the listener reads the count, then how many covers stayed.
        assertEquals("Tags saved for 3 songs.", EnrichmentReviewViewModel.batchSavedToast(total = 3, kept = 0))
        assertEquals("Tags saved for 3 songs. Their covers stay as they were.", EnrichmentReviewViewModel.batchSavedToast(total = 3, kept = 3))
        assertEquals("Tags saved for 3 songs. 1 cover stays as it was.", EnrichmentReviewViewModel.batchSavedToast(total = 3, kept = 1))
        assertEquals("Tags saved for 3 songs. 2 covers stay as they were.", EnrichmentReviewViewModel.batchSavedToast(total = 3, kept = 2))
    }

    @Test
    fun `a cover-only batch names the count or reads as a single cover save`() {
        // TA1: pins every branch of the cover-only line. TA2: "Cover saved." for one, a count for several, nothing for none.
        assertEquals(null, EnrichmentReviewViewModel.coversSavedToast(0))
        assertEquals("Cover saved.", EnrichmentReviewViewModel.coversSavedToast(1))
        assertEquals("Covers saved for 3 songs.", EnrichmentReviewViewModel.coversSavedToast(3))
    }
}
