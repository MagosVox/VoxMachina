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

import com.voxmachinaaudio.player.data.enrichment.EnrichmentVerdictClassifier
import com.voxmachinaaudio.player.data.enrichment.EnrichmentVerdictClassifier.ClassifierInput
import com.voxmachinaaudio.player.data.enrichment.EnrichmentVerdictClassifier.EnrichmentField
import com.voxmachinaaudio.player.data.enrichment.EnrichmentVerdictClassifier.FieldComparison
import com.voxmachinaaudio.player.data.enrichment.review.EnrichmentCandidate
import com.voxmachinaaudio.player.ui.viewmodel.EnrichmentReviewViewModel
import com.voxmachinaaudio.player.ui.viewmodel.WriteVisibleState
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * B-G2 remediation (Ergonomicus P1, CH-INV-11) — the extracted pure predicates
 * [ReadyQueueRow][com.voxmachinaaudio.player.ui.screens.enrichment.EnrichmentReviewQueueScreen]'s
 * affordances read: [queueRowNeedsIdentityResolution] (dead-checkbox → route to
 * detail) and [rowHasDispatchableField] (the toggle-aware gate the "Apply to all
 * shown" trigger and [tierManifestDispatchCounts] both rest on). See each
 * function's own KDoc, `memory/proposed/campaign_rite_of_the_common_hand.md`
 * §6 CH-INV-11. Plain JVM tests — no Robolectric/Compose runtime needed for
 * pure predicates.
 */
class EnrichmentReviewQueueScreenLogicTest {

    // ── queueRowNeedsIdentityResolution ──────────────────────────────────

    @Test
    fun `a conflict row at Idle needs identity resolution, never a silent-no-op checkbox`() {
        assertTrue(
            "conflictCount > 0 means singleVerdictAccept dispatches nothing " +
                "(defaultFieldAcceptState's identitySuspect gate) — the row " +
                "must route to detail, not offer a dead checkbox",
            queueRowNeedsIdentityResolution(conflictCount = 1, writeState = WriteVisibleState.Idle),
        )
    }

    @Test
    fun `a conflict row freshly failed still needs identity resolution, but an in-flight write does NOT`() {
        assertTrue(
            queueRowNeedsIdentityResolution(
                conflictCount = 1,
                writeState = WriteVisibleState.RetryableFailure("x"),
            ),
        )
        assertTrue(
            queueRowNeedsIdentityResolution(
                conflictCount = 1,
                writeState = WriteVisibleState.DoNotRetryFailure("x"),
            ),
        )
        assertFalse(
            "a conflict row with a write mid-flight (dispatched from detail's own " +
                "opt-in) falls to the sibling checkbox branch, which renders disabled " +
                "— never a live 'Resolve match' tap target over an active write (Juris P2)",
            queueRowNeedsIdentityResolution(conflictCount = 2, writeState = WriteVisibleState.InFlight),
        )
    }

    @Test
    fun `a conflict row already Applied (via detail's own explicit opt-in) does NOT re-prompt`() {
        assertFalse(
            "a row that DID land a write (via detail's per-field opt-in overriding " +
                "the CH-INV-11 default) shows that success normally, not a perpetual " +
                "'resolve identity' prompt",
            queueRowNeedsIdentityResolution(conflictCount = 1, writeState = WriteVisibleState.Applied),
        )
    }

    @Test
    fun `a non-conflict row never needs identity resolution, regardless of writeState`() {
        for (state in listOf(
            WriteVisibleState.Idle,
            WriteVisibleState.InFlight,
            WriteVisibleState.Applied,
            WriteVisibleState.RetryableFailure("x"),
            WriteVisibleState.DoNotRetryFailure("x"),
        )) {
            assertFalse("$state", queueRowNeedsIdentityResolution(conflictCount = 0, writeState = state))
        }
    }

    // ── rowHasDispatchableField (the toggle-aware bulk-trigger gate) ──────

    /** A clean single-candidate row with one FILL (existing blank, fetched set)
     *  and one MATCH — no conflicts, so its FILL defaults ON. */
    private fun cleanFillCandidate(): EnrichmentCandidate = candidateOf(
        songId = 1L,
        title = "Quiet Harbor",
        artist = "Lantern & Coal",
        comparisons = listOf(
            FieldComparison(EnrichmentField.TITLE, "Quiet Harbor", "Quiet Harbor"),
            FieldComparison(EnrichmentField.ARTIST, "Lantern & Coal", "Lantern & Coal"),
            FieldComparison(EnrichmentField.ALBUM, null, "Driftwood"),
        ),
    )

    /** A single-candidate hard-key CONFLICT row (TITLE differs) with an ALBUM
     *  FILL — CH-INV-11 identity-suspect, so every field defaults OFF. */
    private fun conflictRowCandidate(): EnrichmentCandidate = candidateOf(
        songId = 2L,
        title = "Wintermarch",
        artist = "The Hollow Pines",
        comparisons = listOf(
            FieldComparison(EnrichmentField.TITLE, "Wintermarch", "Winter March"),
            FieldComparison(EnrichmentField.ALBUM, null, "Evergreen Sessions"),
        ),
    )

    /** A multi-candidate row (candidateCount = 2) — requiresPick with no pick. */
    private fun multiCandidateRow(): EnrichmentCandidate = candidateOf(
        songId = 3L,
        title = "Fireheart",
        artist = "Vox Ensemble",
        comparisons = listOf(
            FieldComparison(EnrichmentField.ALBUM, null, "The Ember Sessions"),
        ),
        candidateCount = 2,
    )

    private fun defaults(candidate: EnrichmentCandidate): Map<EnrichmentField, Boolean> =
        EnrichmentReviewViewModel.defaultFieldAcceptState(candidate)

    @Test
    fun `a clean fill row IS dispatchable under its default toggle state`() {
        assertTrue(
            "a non-conflict row's FILL defaults ON — the bulk trigger must surface",
            rowHasDispatchableField(cleanFillCandidate(), selectedRank = null, fieldAcceptStateFor = ::defaults),
        )
    }

    @Test
    fun `an untouched identity-suspect conflict row is NOT dispatchable - closes the 0 of 0 false-success`() {
        assertFalse(
            "a hard-key-conflict row defaults every field OFF (CH-INV-11), so it " +
                "dispatches nothing — the bulk trigger must NOT surface a manifest " +
                "whose Apply is a silent no-op (Ergonomicus P1)",
            rowHasDispatchableField(conflictRowCandidate(), selectedRank = null, fieldAcceptStateFor = ::defaults),
        )
    }

    @Test
    fun `an explicit opt-in makes a conflict row dispatchable again - mirrors acceptTier`() {
        val candidate = conflictRowCandidate()
        // The listener resolved it in detail: ALBUM toggled ON with the conflict visible.
        val optedIn: (EnrichmentCandidate) -> Map<EnrichmentField, Boolean> = { c ->
            defaults(c) + (EnrichmentField.ALBUM to true)
        }
        assertTrue(
            "once a soft field is explicitly opted in (CH-INV-11 escape hatch), the " +
                "row dispatches and the bulk trigger correctly reappears",
            rowHasDispatchableField(candidate, selectedRank = null, fieldAcceptStateFor = optedIn),
        )
    }

    @Test
    fun `a multi-candidate row with no pick is never dispatchable, whatever its toggles`() {
        assertFalse(
            "requiresPick (candidateCount > 1, no selectedRank) is never dispatched " +
                "by acceptTier — the trigger gate must agree",
            rowHasDispatchableField(multiCandidateRow(), selectedRank = null, fieldAcceptStateFor = ::defaults),
        )
    }

    private fun candidateOf(
        songId: Long,
        title: String,
        artist: String,
        comparisons: List<FieldComparison>,
        candidateCount: Int = 1,
    ): EnrichmentCandidate {
        val verdict = EnrichmentVerdictClassifier.classify(
            ClassifierInput(
                recordingMbid = "rec-$songId",
                score = 0.9,
                releaseMbid = "rel-$songId",
                artLocator = null,
                fields = comparisons,
                candidateCount = candidateCount,
            ),
        )
        return EnrichmentCandidate(
            songId = songId,
            title = title,
            artist = artist,
            verdict = verdict,
            comparisons = comparisons,
            artLocator = null,
            matchScore = 0.9,
        )
    }
}
