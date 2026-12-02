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

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.tooling.preview.Preview
import com.android.tools.screenshot.PreviewTest
import com.voxmachinaaudio.player.data.enrichment.EnrichmentCandidateEntity
import com.voxmachinaaudio.player.data.enrichment.EnrichmentVerdictClassifier
import com.voxmachinaaudio.player.data.enrichment.EnrichmentVerdictClassifier.ClassifierInput
import com.voxmachinaaudio.player.data.enrichment.EnrichmentVerdictClassifier.EnrichmentField
import com.voxmachinaaudio.player.data.enrichment.EnrichmentVerdictClassifier.FieldComparison
import com.voxmachinaaudio.player.data.enrichment.review.EnrichmentCandidate
import com.voxmachinaaudio.player.data.enrichment.review.MetadataSortMode
import com.voxmachinaaudio.player.data.enrichment.review.ReviewQueueRow
import com.voxmachinaaudio.player.ui.theme.MatteBlack
import com.voxmachinaaudio.player.ui.theme.VoxMachinaSecundusTheme
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions
import com.voxmachinaaudio.player.ui.util.VoxDimensions
import com.voxmachinaaudio.player.ui.viewmodel.EnrichmentReviewViewModel
import com.voxmachinaaudio.player.ui.viewmodel.WriteVisibleState

/**
 * Evidentiary renders for Gate R7-E (Rite of the Attested Identity:
 * Review-UI Remediation — the per-track edition picker, art-grid,
 * before/after art, the MATCH render branch, and the queue's sort chip).
 * `memory/proposed/campaign_rite_of_the_attested_identity_review_
 * remediation.md` §6 R7-E.
 *
 * Sibling to [EnrichmentReviewArtPreviews] (same evidentiary-only, pure
 * fixture-fed, no-ViewModel posture — see that file's own class KDoc); a
 * separate file rather than appending to it since this gate's fixtures are
 * genuinely distinct (multi-candidate rows, a MATCH-classified field) from
 * that file's single-candidate fixtures.
 *
 * `./gradlew :app:updateDebugScreenshotTest --tests "*EnrichmentReviewRemediation*"`
 */
private const val REG_W = 390
private const val REG_H = 844
private const val REG_H_TALL = 1900

// Large-bucket golden (Geometricus P2, "missing Large-bucket golden") —
// 410–599dp per VoxDimensions.from's own bucket table; 430×932 lands
// comfortably inside it (S24 Ultra-class width) without brushing the
// XLarge floor at 600dp. This is the bucket where editionArtTileSize
// steps to 100.dp/3 columns (VoxDimensions.kt editionArtTileSize KDoc,
// "Large-bucket edition-grid row overflow" fixup) — the layout this
// golden exists to pin.
private const val LARGE_W = 430
private const val LARGE_H = 932

@Composable
private fun RemediationFrame(widthDp: Int = REG_W, heightDp: Int = REG_H, content: @Composable () -> Unit) {
    val dims = VoxDimensions.from(widthDp = widthDp, heightDp = heightDp)
    VoxMachinaSecundusTheme {
        CompositionLocalProvider(LocalVoxDimensions provides dims) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(MatteBlack),
            ) {
                content()
            }
        }
    }
}

// ── Fixture builders ────────────────────────────────────────────────────

/** Three MusicBrainz editions of the same recording — INV-R1(a) forces this
 *  CONTESTED (`candidateCount = 3 > 1`) regardless of the blank file tags /
 *  high score below, exercising the Logis counterexample the campaign's own
 *  §7 INV-R1(c) names. */
private fun threeEditionCandidates(): List<EnrichmentCandidateEntity> = listOf(
    EnrichmentCandidateEntity(
        songId = 10L,
        releaseMbid = "rel-a",
        fetchedAlbum = "The Ember Sessions (Original Pressing)",
        fetchedAlbumArtist = "Vox Ensemble",
        fetchedYear = "2003",
        artLocator = null,
        rank = 0,
    ),
    EnrichmentCandidateEntity(
        songId = 10L,
        releaseMbid = "rel-b",
        fetchedAlbum = "The Ember Sessions (2011 Remaster)",
        fetchedAlbumArtist = "Vox Ensemble",
        fetchedYear = "2011",
        artLocator = null,
        rank = 1,
    ),
    EnrichmentCandidateEntity(
        songId = 10L,
        releaseMbid = "rel-c",
        fetchedAlbum = "The Ember Sessions (Japan Bonus Edition)",
        fetchedAlbumArtist = "Vox Ensemble Featuring The Coalfire Choir",
        fetchedYear = "2011",
        artLocator = null,
        rank = 2,
    ),
)

private fun multiCandidateCandidate(): EnrichmentCandidate {
    val candidates = threeEditionCandidates()
    val comparisons = listOf(
        FieldComparison(EnrichmentField.TITLE, null, "Fireheart Reprise"),
        FieldComparison(EnrichmentField.ARTIST, null, "Vox Ensemble"),
        FieldComparison(EnrichmentField.ALBUM, null, candidates[0].fetchedAlbum),
        FieldComparison(EnrichmentField.ALBUM_ARTIST, null, candidates[0].fetchedAlbumArtist),
        FieldComparison(EnrichmentField.YEAR, null, candidates[0].fetchedYear),
        FieldComparison(EnrichmentField.DISC, null, null),
        FieldComparison(EnrichmentField.TRACK, null, null),
        FieldComparison(EnrichmentField.ART, null, candidates[0].artLocator),
    )
    val verdict = EnrichmentVerdictClassifier.classify(
        ClassifierInput(
            recordingMbid = "rec-mbid-multi",
            score = 0.91,
            releaseMbid = candidates[0].releaseMbid,
            artLocator = candidates[0].artLocator,
            fields = comparisons,
            candidateCount = candidates.size,
        ),
    )
    return EnrichmentCandidate(
        songId = 10L,
        title = "Fireheart Reprise",
        artist = "Vox Ensemble",
        verdict = verdict,
        comparisons = comparisons,
        artLocator = candidates[0].artLocator,
        matchScore = 0.91,
        candidates = candidates,
    )
}

/** A candidate carrying an explicit [EnrichmentVerdictClassifier.FieldOutcome.MATCH]
 *  field (ARTIST — existing == fetched, both non-blank) alongside an ordinary
 *  ALBUM FILL, so the MATCH render branch and an ordinary actionable row show
 *  side by side (INV-R3 render half). */
private fun matchedFieldCandidate(): EnrichmentCandidate {
    val comparisons = listOf(
        FieldComparison(EnrichmentField.TITLE, "Quiet Harbor", "Quiet Harbor"),
        FieldComparison(EnrichmentField.ARTIST, "Lantern & Coal", "Lantern & Coal"),
        FieldComparison(EnrichmentField.ALBUM, null, "Driftwood"),
        FieldComparison(EnrichmentField.ALBUM_ARTIST, null, null),
        FieldComparison(EnrichmentField.YEAR, null, null),
        FieldComparison(EnrichmentField.DISC, null, null),
        FieldComparison(EnrichmentField.TRACK, null, null),
        FieldComparison(EnrichmentField.ART, null, null),
    )
    val verdict = EnrichmentVerdictClassifier.classify(
        ClassifierInput(
            recordingMbid = "rec-mbid-match",
            score = 0.70,
            releaseMbid = "rel-match",
            artLocator = null,
            fields = comparisons,
        ),
    )
    return EnrichmentCandidate(
        songId = 11L,
        title = "Quiet Harbor",
        artist = "Lantern & Coal",
        verdict = verdict,
        comparisons = comparisons,
        artLocator = null,
        matchScore = 0.70,
    )
}

/**
 * B-G2 (Rite of the Common Hand) CH-INV-11 fixture — a SINGLE-candidate row
 * whose hard-key TITLE and ARTIST both CONFLICT (file value ≠ fetched value)
 * while ALBUM / ALBUM_ARTIST / YEAR are ordinary FILLs. Because the row carries
 * an unresolved hard-key conflict, [EnrichmentReviewViewModel.defaultFieldAcceptState]'s
 * identitySuspect gate defaults EVERY field off — the exact identity-suspect
 * shape the queue "Resolve match" affordance and the detail suppressed-fill
 * caption both exist to render (`memory/proposed/campaign_rite_of_the_common_hand.md`
 * §6 CH-INV-11).
 */
private fun conflictFillCandidate(): EnrichmentCandidate {
    val comparisons = listOf(
        FieldComparison(EnrichmentField.TITLE, "Wintermarch", "Winter March"),
        FieldComparison(EnrichmentField.ARTIST, "The Hollow Pines", "Hollow Pines"),
        FieldComparison(EnrichmentField.ALBUM, null, "Evergreen Sessions"),
        FieldComparison(EnrichmentField.ALBUM_ARTIST, null, "The Hollow Pines"),
        FieldComparison(EnrichmentField.YEAR, null, "2018"),
        FieldComparison(EnrichmentField.DISC, null, null),
        FieldComparison(EnrichmentField.TRACK, null, null),
        FieldComparison(EnrichmentField.ART, null, null),
    )
    val verdict = EnrichmentVerdictClassifier.classify(
        ClassifierInput(
            recordingMbid = "rec-mbid-conflict",
            score = 0.88,
            releaseMbid = "rel-conflict",
            artLocator = null,
            fields = comparisons,
        ),
    )
    return EnrichmentCandidate(
        songId = 12L,
        title = "Wintermarch",
        artist = "The Hollow Pines",
        verdict = verdict,
        comparisons = comparisons,
        artLocator = null,
        matchScore = 0.88,
    )
}

private fun defaultFieldAcceptState(candidate: EnrichmentCandidate): Map<EnrichmentField, Boolean> =
    EnrichmentReviewViewModel.defaultFieldAcceptState(candidate)

// ── 1. Verdict Detail — multi-candidate picker + art-grid, no pick yet ──

@PreviewTest
@Preview(name = "EnrichmentVerdictDetail — edition picker, no pick, Accept disabled (390×1900)", widthDp = REG_W, heightDp = REG_H_TALL)
@Composable
private fun EnrichmentVerdictDetailPickerUnpickedPreview() {
    val candidate = multiCandidateCandidate()
    RemediationFrame(heightDp = REG_H_TALL) {
        EnrichmentVerdictDetailScreen(
            candidate = candidate,
            fieldAcceptState = defaultFieldAcceptState(candidate),
            writeState = WriteVisibleState.Idle,
            onToggleField = {},
            onAcceptToggled = {},
            onKeepAsIs = {},
            onRetry = {},
            onBack = {},
            selectedCandidateRank = null,
            onSelectCandidate = {},
        )
    }
}

// ── 2. Verdict Detail — a pick made, before/after art now shows the pick ──

@PreviewTest
@Preview(name = "EnrichmentVerdictDetail — edition picked, before+after art (390×1900)", widthDp = REG_W, heightDp = REG_H_TALL)
@Composable
private fun EnrichmentVerdictDetailPickerPickedPreview() {
    val candidate = multiCandidateCandidate()
    RemediationFrame(heightDp = REG_H_TALL) {
        EnrichmentVerdictDetailScreen(
            candidate = candidate,
            fieldAcceptState = defaultFieldAcceptState(candidate),
            writeState = WriteVisibleState.Idle,
            onToggleField = {},
            onAcceptToggled = {},
            onKeepAsIs = {},
            onRetry = {},
            onBack = {},
            selectedCandidateRank = 1,
            onSelectCandidate = {},
            existingAlbumArtUri = "content://media/external/audio/albumart/999",
        )
    }
}

// ── 3. Verdict Detail — the MATCH render branch (ARTIST already matches) ──

@PreviewTest
@Preview(name = "EnrichmentVerdictDetail — MATCH field renders distinctly (390×1300)", widthDp = REG_W, heightDp = 1300)
@Composable
private fun EnrichmentVerdictDetailMatchPreview() {
    val candidate = matchedFieldCandidate()
    RemediationFrame(heightDp = 1300) {
        EnrichmentVerdictDetailScreen(
            candidate = candidate,
            fieldAcceptState = defaultFieldAcceptState(candidate),
            writeState = WriteVisibleState.Idle,
            onToggleField = {},
            onAcceptToggled = {},
            onKeepAsIs = {},
            onRetry = {},
            onBack = {},
        )
    }
}

// ── 4. Review Queue — multi-candidate row "Choose edition" + sort chip ──

@PreviewTest
@Preview(name = "EnrichmentReviewQueue — choose-edition row + sort chip (390×844)", widthDp = REG_W, heightDp = REG_H)
@Composable
private fun EnrichmentReviewQueueChooseEditionPreview() {
    val multi = multiCandidateCandidate()
    val matched = matchedFieldCandidate()
    val rows = listOf<ReviewQueueRow>(
        ReviewQueueRow.Ready(multi),
        ReviewQueueRow.Ready(matched),
    )
    RemediationFrame {
        EnrichmentReviewQueueScreen(
            rows = rows,
            rowStates = emptyMap(),
            onOpenDetail = {},
            onSingleVerdictAccept = {},
            onAcceptTier = {},
            onBack = {},
            sortMode = MetadataSortMode.TITLE,
            onSortModeChange = {},
            selectedCandidateRank = emptyMap(),
        )
    }
}

// ── 5. Verdict Detail — edition picker at the Large bucket (430×932) ──

/**
 * [Geometricus P2] — the prior four previews in this file all pin the
 * Regular bucket (390dp) only; the edition picker's Large-bucket layout
 * (3 columns × 100dp tile, [com.voxmachinaaudio.player.ui.util.VoxDimensions.editionArtTileSize]'s
 * own KDoc "Large-bucket edition-grid row overflow" fixup) had no golden
 * regression coverage. [LARGE_W]×[LARGE_H] lands in the Large bucket
 * (410–599dp) without hitting the XLarge floor.
 */
@PreviewTest
@Preview(name = "EnrichmentVerdictDetail — edition picker, Large bucket (430×932)", widthDp = LARGE_W, heightDp = LARGE_H)
@Composable
private fun EnrichmentVerdictDetailPickerLargeBucketPreview() {
    val candidate = multiCandidateCandidate()
    RemediationFrame(widthDp = LARGE_W, heightDp = LARGE_H) {
        EnrichmentVerdictDetailScreen(
            candidate = candidate,
            fieldAcceptState = defaultFieldAcceptState(candidate),
            writeState = WriteVisibleState.Idle,
            onToggleField = {},
            onAcceptToggled = {},
            onKeepAsIs = {},
            onRetry = {},
            onBack = {},
            selectedCandidateRank = null,
            onSelectCandidate = {},
        )
    }
}

// ── 6. Review Queue — identity-conflict row shows "Resolve match" ─────────
// B-G2 Veritas (Logis P1 render proof) — a single-candidate hard-key-conflict
// row must render the "Resolve match" TextButton (routing to detail) in place
// of the dead quick-accept checkbox (CH-INV-11 UX-surface obligation 1).

@PreviewTest
@Preview(name = "EnrichmentReviewQueue — identity-conflict row shows Resolve match (390×844)", widthDp = REG_W, heightDp = REG_H)
@Composable
private fun EnrichmentReviewQueueResolveMatchPreview() {
    val rows = listOf<ReviewQueueRow>(ReviewQueueRow.Ready(conflictFillCandidate()))
    RemediationFrame {
        EnrichmentReviewQueueScreen(
            rows = rows,
            rowStates = emptyMap(),
            onOpenDetail = {},
            onSingleVerdictAccept = {},
            onAcceptTier = {},
            onBack = {},
            sortMode = MetadataSortMode.TITLE,
            onSortModeChange = {},
            selectedCandidateRank = emptyMap(),
        )
    }
}

// ── 7. Verdict Detail — identity-suspect soft fills carry the caption ────
// B-G2 Veritas (Logis P1 render proof) — on a hard-key-conflict candidate,
// every soft FILL field defaults off and renders IDENTITY_SUSPECT_FILL_
// EXPLANATION beneath it (muted, informational), while the conflicting
// TITLE/ARTIST render the amber CONFLICT caption above them (CH-INV-11
// UX-surface obligation 3; the "above" spatial claim is true by construction
// — hard keys sort first).

@PreviewTest
@Preview(name = "EnrichmentVerdictDetail — identity-suspect soft fills captioned (390×1300)", widthDp = REG_W, heightDp = 1300)
@Composable
private fun EnrichmentVerdictDetailIdentitySuspectPreview() {
    val candidate = conflictFillCandidate()
    RemediationFrame(heightDp = 1300) {
        EnrichmentVerdictDetailScreen(
            candidate = candidate,
            fieldAcceptState = defaultFieldAcceptState(candidate),
            writeState = WriteVisibleState.Idle,
            onToggleField = {},
            onAcceptToggled = {},
            onKeepAsIs = {},
            onRetry = {},
            onBack = {},
        )
    }
}
