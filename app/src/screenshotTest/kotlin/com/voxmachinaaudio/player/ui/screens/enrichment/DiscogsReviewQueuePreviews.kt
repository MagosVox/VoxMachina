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
import com.voxmachinaaudio.player.data.enrichment.EnrichmentVerdictClassifier.EnrichmentField
import com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsApplyMode
import com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsCandidateEntity
import com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsFetchStage
import com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsFieldComparison
import com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsReviewCandidate
import com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsReviewRow
import com.voxmachinaaudio.player.ui.theme.MatteBlack
import com.voxmachinaaudio.player.ui.theme.VoxMachinaSecundusTheme
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions
import com.voxmachinaaudio.player.ui.util.VoxDimensions
import com.voxmachinaaudio.player.ui.viewmodel.WriteVisibleState

/**
 * Evidentiary renders for [DiscogsReviewQueueScreen] — Rite of the
 * Concordant Ledger, Gate 2, G2 UI-completeness batch (Scrutator
 * screenshot-coverage [P2]). `memory/proposed/
 * campaign_rite_of_the_concordant_ledger.md` §6 G2.
 *
 * Sibling to [EnrichmentReviewRemediationPreviews] (same evidentiary-only,
 * pure fixture-fed, no-ViewModel/no-DB/no-network posture — see that file's
 * own class KDoc) — [DiscogsReviewCandidate] is a plain data class, so these
 * fixtures construct it directly rather than routing through
 * `discogsBuildCandidate`/a Room row.
 *
 * Exercises, in ONE queue render: the three CL-INV-9 confidence tiers
 * (Exact/Possible/Weak — `TierConfirmed`/`TierPossibleMatch`/
 * `TierWeakMatch`, the [P1/P2, Ergonomicus] three-way-distinct-color fold)
 * side by side, as a SUMMARY row (full-parity build — the per-field preview
 * that used to render inline on this queue row now lives on
 * [DiscogsVerdictDetailScreen] only, covered separately below).
 *
 * **Full-parity build additions** — [DiscogsVerdictDetailScreen] itself
 * (single-candidate, per-field toggles) and [DiscogsEditionPicker]'s own
 * SELECTED-marker rendering (a multi-candidate row), mirroring
 * [EnrichmentReviewRemediationPreviews]'s own detail-screen coverage.
 *
 * **Review-queue parity/polish (Regent-directed) addition** — a second
 * queue render with the confidence-tier chip row's own "Possible" tab
 * selected, showing the tier-filtered view (the Resolving row drops out,
 * visible under "All" only).
 *
 * `./gradlew :app:updateDebugScreenshotTest --tests "*DiscogsReviewQueue*"`
 * — NOT run here (goldens regenerated after the UI re-audit, per this
 * project's own "no commits until the Regent confirms the visual"
 * standing discipline).
 */
private const val REG_W = 390
private const val REG_H = 844

/** [P2, Geometricus] Veritas remediation ("Resolving-row alignment repro
 *  needs a Compact-Short evidentiary render") — the minimum supported
 *  portrait bucket (same 320×600 convention as
 *  [com.voxmachinaaudio.player.ui.screens.AdvancedDiagnosticsHeaderPreviews]/
 *  [com.voxmachinaaudio.player.ui.screens.CodexHeaderPreviews]/etc.),
 *  where the Regent-caught "A Beautiful Rum" Resolving-row left-edge
 *  misalignment ([ResolvingRow]'s own Geometricus-fix comment) is most
 *  likely to visibly regress again under the tightest width. */
private const val COMPACT_SHORT_W = 320
private const val COMPACT_SHORT_H = 600

/** [P2, Geometricus] Veritas remediation ("missing Large-bucket golden") —
 *  mirrors [EnrichmentReviewRemediationPreviews]'s own `LARGE_W`/`LARGE_H`
 *  convention verbatim (that file's own KDoc, "410–599dp per
 *  VoxDimensions.from's own bucket table; 430×932 lands cleanly mid-bucket,
 *  clear of both the Regular ceiling and the XLarge floor at 600dp"). The
 *  Full Concordance G4 grouping/marker/conflict shape
 *  ([DiscogsVerdictDetailFullConcordanceMismatchPreview]'s own Regular
 *  fixture, [mismatchAndConflictCandidate]) had no Large-bucket regression
 *  coverage before this remediation. */
private const val LARGE_W = 430
private const val LARGE_H = 932

@Composable
private fun DiscogsQueueFrame(widthDp: Int = REG_W, heightDp: Int = REG_H, content: @Composable () -> Unit) {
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

/** Exact-match row — one fillable field, [DiscogsReviewCandidate.isExactMatch]
 *  true (renders `TierConfirmed`, "Exact match"). */
private fun exactMatchCandidate(): DiscogsReviewCandidate = DiscogsReviewCandidate(
    songId = 1L,
    songTitle = "Geogaddi",
    songArtist = "Boards Of Canada",
    discogsReleaseId = 101L,
    candidateTitle = "Boards Of Canada - Geogaddi",
    comparisons = listOf(
        DiscogsFieldComparison(EnrichmentField.ALBUM, null, "Geogaddi"),
    ),
    relevance = 1.0,
    isExactMatch = true,
    genres = "Electronic",
    styles = "IDM, Ambient",
    labels = "Warp Records",
    catalogNumber = "WARPCD177",
    country = "UK",
)

/** Possible-match row — relevance in the [0.6, 1.0) band, NOT exact
 *  (renders `TierPossibleMatch`, "Possible match"). */
private fun possibleMatchCandidate(): DiscogsReviewCandidate = DiscogsReviewCandidate(
    songId = 2L,
    songTitle = "Music Has The Right To Children",
    songArtist = "Boards Of Canada",
    discogsReleaseId = 102L,
    candidateTitle = "Boards Of Canada - Music Has The Right To Children",
    comparisons = listOf(
        DiscogsFieldComparison(EnrichmentField.LABEL, null, "Warp Records"),
        DiscogsFieldComparison(EnrichmentField.CATALOG_NUMBER, null, "WARPCD55"),
    ),
    relevance = 0.75,
    isExactMatch = false,
    genres = "Electronic",
    styles = "IDM, Ambient",
    labels = "Warp Records",
    catalogNumber = "WARPCD55",
    country = "UK",
)

/** Weak-match row — relevance BELOW the 0.6 band, NOT exact (renders
 *  `TierWeakMatch`, "Weak match"). Carries SIX fillable fields — the
 *  per-field cap/"+N more" overflow this comment used to describe was a
 *  Batch 3/4 row-level affordance, removed by the full-parity row→detail
 *  reconciliation (class KDoc above); this fixture is now exercised via
 *  the "N fields to fill" summary cue on the row and the full per-field
 *  list on [DiscogsVerdictDetailScreen] instead. */
private fun weakMatchCandidate(): DiscogsReviewCandidate = DiscogsReviewCandidate(
    songId = 3L,
    songTitle = "Untitled Track 07",
    songArtist = "Unknown Artist",
    discogsReleaseId = 103L,
    candidateTitle = "Various - Warp Records Compilation Vol. 3",
    comparisons = listOf(
        DiscogsFieldComparison(EnrichmentField.ALBUM, null, "Warp Records Compilation Vol. 3"),
        DiscogsFieldComparison(EnrichmentField.ALBUM_ARTIST, null, "Various Artists"),
        DiscogsFieldComparison(EnrichmentField.YEAR, null, "1998"),
        DiscogsFieldComparison(EnrichmentField.LABEL, null, "Warp Records"),
        DiscogsFieldComparison(EnrichmentField.CATALOG_NUMBER, null, "WARPCD300"),
        DiscogsFieldComparison(EnrichmentField.GENRE, null, "Electronic, Experimental"),
    ),
    relevance = 0.28,
    isExactMatch = false,
    genres = "Electronic, Experimental",
    styles = "IDM",
    labels = "Warp Records",
    catalogNumber = "WARPCD300",
    country = "UK",
)

// ── 1. Review Queue — Exact/Possible/Weak tiers + the ">4 fillable" cap ──

@PreviewTest
@Preview(name = "DiscogsReviewQueue — Exact/Possible/Weak tiers + per-field cap (390×844)", widthDp = REG_W, heightDp = REG_H)
@Composable
private fun DiscogsReviewQueueThreeTiersPreview() {
    val rows = listOf<DiscogsReviewRow>(
        DiscogsReviewRow.Ready(exactMatchCandidate()),
        DiscogsReviewRow.Ready(possibleMatchCandidate()),
        DiscogsReviewRow.Ready(weakMatchCandidate()),
        DiscogsReviewRow.Resolving(
            songId = 4L,
            songTitle = "A Beautiful Rum",
            songArtist = "Boards Of Canada",
            stage = DiscogsFetchStage.SEARCH,
        ),
    )
    DiscogsQueueFrame {
        DiscogsReviewQueueScreen(
            rows = rows,
            rowStates = emptyMap(),
            onOpenDetail = {},
            onAccept = {},
            onBack = {},
            discogsEgressConsentEnabled = true,
        )
    }
}

// ── 1a. Review Queue — SAME fixture, Compact-Short (320×600) — the
// Resolving-row alignment repro (Regent-caught "A Beautiful Rum" defect,
// ResolvingRow's own Geometricus-fix comment) re-exercised at the minimum
// supported portrait bucket, alongside the Regular (390×844) render above.

@PreviewTest
@Preview(name = "DiscogsReviewQueue — Exact/Possible/Weak tiers + per-field cap — Compact-Short (320×600)", widthDp = COMPACT_SHORT_W, heightDp = COMPACT_SHORT_H)
@Composable
private fun DiscogsReviewQueueThreeTiersCompactShortPreview() {
    val rows = listOf<DiscogsReviewRow>(
        DiscogsReviewRow.Ready(exactMatchCandidate()),
        DiscogsReviewRow.Ready(possibleMatchCandidate()),
        DiscogsReviewRow.Ready(weakMatchCandidate()),
        DiscogsReviewRow.Resolving(
            songId = 4L,
            songTitle = "A Beautiful Rum",
            songArtist = "Boards Of Canada",
            stage = DiscogsFetchStage.SEARCH,
        ),
    )
    DiscogsQueueFrame(widthDp = COMPACT_SHORT_W, heightDp = COMPACT_SHORT_H) {
        DiscogsReviewQueueScreen(
            rows = rows,
            rowStates = emptyMap(),
            onOpenDetail = {},
            onAccept = {},
            onBack = {},
            discogsEgressConsentEnabled = true,
        )
    }
}

// ── 1b. Review Queue — confidence-tier chip row, "Possible" tab selected ──
// (review-queue parity/polish, Regent-directed) — the SAME three-tier +
// Resolving fixture as above, but with a tier chip active: the Possible-tier
// chip is selected, the Resolving row (no tier yet) drops out of view
// (visible under "All" only, per this screen's own class KDoc), and the
// Sort chip's own STATUS entry is excluded while a tier is active.

@PreviewTest
@Preview(name = "DiscogsReviewQueue — tier chips, Possible selected (390×844)", widthDp = REG_W, heightDp = REG_H)
@Composable
private fun DiscogsReviewQueueTierFilterSelectedPreview() {
    val rows = listOf<DiscogsReviewRow>(
        DiscogsReviewRow.Ready(exactMatchCandidate()),
        DiscogsReviewRow.Ready(possibleMatchCandidate()),
        DiscogsReviewRow.Ready(weakMatchCandidate()),
        DiscogsReviewRow.Resolving(
            songId = 4L,
            songTitle = "A Beautiful Rum",
            songArtist = "Boards Of Canada",
            stage = DiscogsFetchStage.SEARCH,
        ),
    )
    DiscogsQueueFrame {
        DiscogsReviewQueueScreen(
            rows = rows,
            rowStates = emptyMap(),
            onOpenDetail = {},
            onAccept = {},
            onBack = {},
            discogsEgressConsentEnabled = true,
            selectedConfidenceTier = com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsConfidenceTier.POSSIBLE,
        )
    }
}

// ── Multi-candidate fixture (edition picker coverage) ───────────────────

/** Two ranked releases for the SAME song — exercises [DiscogsEditionPicker]'s
 *  own multi-row + `SELECTED` marker rendering on the detail screen. Neither
 *  candidate is [DiscogsReviewCandidate.candidates]' own "song" field
 *  (`null` here, evidentiary-only fixture, class KDoc) — [withCandidateSelection][com.voxmachinaaudio.player.data.enrichment.discogs.withCandidateSelection]
 *  is a documented no-op without it, so [DiscogsVerdictDetailScreen]'s own
 *  comparisons render statically off the primary candidate below regardless
 *  of which rank is marked selected — sufficient for this evidentiary render
 *  (the picker's own selected-highlight is the thing under test here, not a
 *  live re-derive). */
private fun multiCandidateCandidate(): DiscogsReviewCandidate = DiscogsReviewCandidate(
    songId = 5L,
    songTitle = "Roygbiv",
    songArtist = "Boards Of Canada",
    discogsReleaseId = 104L,
    candidateTitle = "Boards Of Canada - Music Has The Right To Children (2xLP)",
    comparisons = listOf(
        DiscogsFieldComparison(EnrichmentField.LABEL, null, "Warp Records"),
        DiscogsFieldComparison(EnrichmentField.CATALOG_NUMBER, null, "WARPLP55"),
        DiscogsFieldComparison(EnrichmentField.YEAR, null, "1998"),
    ),
    relevance = 0.82,
    isExactMatch = false,
    genres = "Electronic",
    styles = "IDM, Ambient",
    labels = "Warp Records",
    catalogNumber = "WARPLP55",
    country = "UK",
    candidates = listOf(
        DiscogsCandidateEntity(
            songId = 5L,
            discogsReleaseId = 104L,
            title = "Music Has The Right To Children (2xLP)",
            year = "1998",
            genres = "Electronic",
            styles = "IDM, Ambient",
            labels = "Warp Records",
            catalogNumber = "WARPLP55",
            country = "UK",
            relevance = 0.82,
            isExactMatch = false,
            rank = 0,
        ),
        DiscogsCandidateEntity(
            songId = 5L,
            discogsReleaseId = 105L,
            title = "Music Has The Right To Children (CD Reissue)",
            year = "2008",
            genres = "Electronic",
            styles = "IDM, Ambient",
            labels = "Warp Records",
            catalogNumber = "WARPCD55R",
            country = "US",
            relevance = 0.70,
            isExactMatch = false,
            rank = 1,
        ),
    ),
)

// ── 2. Verdict Detail — single candidate, per-field toggles ─────────────

@PreviewTest
@Preview(name = "DiscogsVerdictDetail — single candidate, toggles (390×844)", widthDp = REG_W, heightDp = REG_H)
@Composable
private fun DiscogsVerdictDetailSingleCandidatePreview() {
    val candidate = possibleMatchCandidate()
    // One toggle left off, one on — exercises VoxCheckbox's two states via
    // the reused EnrichmentFieldComparisonRow (Antecessor REUSE-VERBATIM).
    val fieldAcceptState = mapOf(
        EnrichmentField.LABEL to true,
        EnrichmentField.CATALOG_NUMBER to false,
    )
    DiscogsQueueFrame {
        DiscogsVerdictDetailScreen(
            candidate = candidate,
            fieldAcceptState = fieldAcceptState,
            writeState = WriteVisibleState.Idle,
            onToggleField = {},
            onAccept = {},
            onKeepAsIs = {},
            onRetry = {},
            onBack = {},
            // [P2, Juris] Veritas remediation — discogsEgressConsentEnabled
            // has no default; an evidentiary preview never egresses, so
            // `false` is the honest value here regardless.
            discogsEgressConsentEnabled = false,
        )
    }
}

// ── 2a. Verdict Detail — Full Concordance G4: grouped list + mismatch
// marker + conflict rows (single-candidate, so the conflict toggles render
// LIVE — no edition-pick gate to suppress them). Exercises FC-INV-3/7's
// standalone marker row, the Tier-1/Tier-2 section split, a genuine
// CONFLICT row (YEAR — also what drives the marker), the marker↔conflict
// link on CATALOG_NUMBER, a KEEP_MINE row (LABEL), and a MATCH row
// (GENRE) — every outcome DiscogsFieldRow now dispatches on, in one render.

/** Single release with a genuine pressing/recording-year mismatch (YEAR
 *  currentValue differs from fetchedValue -> CONFLICT, which also drives
 *  [MismatchMarkerRow]), a second CONFLICT on the sole surviving
 *  pressing-locked conflict-capable field (CATALOG_NUMBER — exercises the
 *  marker↔conflict link), a KEEP_MINE (LABEL — Discogs had nothing, file
 *  already has a value), a MATCH (GENRE — both sides agree), a plain FILL
 *  (ALBUM), and both Tier-2 credit fields (COMPOSER/PRODUCER — always
 *  blind-write FILL-only per §15). */
private fun mismatchAndConflictCandidate(): DiscogsReviewCandidate = DiscogsReviewCandidate(
    songId = 6L,
    songTitle = "Aquarius",
    songArtist = "Boards Of Canada",
    discogsReleaseId = 106L,
    candidateTitle = "Boards Of Canada - Music Has The Right To Children",
    comparisons = listOf(
        DiscogsFieldComparison(EnrichmentField.ALBUM, null, "Music Has The Right To Children"),
        DiscogsFieldComparison(EnrichmentField.YEAR, "1998", "2008"),
        DiscogsFieldComparison(EnrichmentField.LABEL, "Warp Records", null),
        DiscogsFieldComparison(EnrichmentField.CATALOG_NUMBER, "OLDCAT001", "WARPCD55R"),
        DiscogsFieldComparison(EnrichmentField.GENRE, "Electronic", "Electronic"),
        DiscogsFieldComparison(EnrichmentField.RELEASE_DATE, null, "2008-05-12"),
        DiscogsFieldComparison(EnrichmentField.STYLE, null, "IDM; Ambient"),
        DiscogsFieldComparison(EnrichmentField.COUNTRY, null, "US"),
        DiscogsFieldComparison(EnrichmentField.BARCODE, null, "5021603055523"),
        DiscogsFieldComparison(EnrichmentField.MEDIA, null, "CD"),
        DiscogsFieldComparison(EnrichmentField.COMPOSER, null, "Michael Sandison; Marcus Eoin"),
        DiscogsFieldComparison(EnrichmentField.PRODUCER, null, "Boards Of Canada"),
    ),
    relevance = 0.7,
    isExactMatch = false,
    genres = "Electronic",
    styles = "IDM, Ambient",
    labels = "Warp Records",
    catalogNumber = "WARPCD55R",
    country = "US",
)

@PreviewTest
@Preview(name = "DiscogsVerdictDetail — Full Concordance: sections + mismatch marker + conflicts (390×844)", widthDp = REG_W, heightDp = REG_H)
@Composable
private fun DiscogsVerdictDetailFullConcordanceMismatchPreview() {
    val candidate = mismatchAndConflictCandidate()
    // FC-INV-8's own default merge, mirrored here (preview has no
    // ViewModel to derive it from): fillable ON, conflict OFF.
    val fieldAcceptState = candidate.actionableFields.associateWith { it in candidate.fillableFields }
    DiscogsQueueFrame {
        DiscogsVerdictDetailScreen(
            candidate = candidate,
            fieldAcceptState = fieldAcceptState,
            writeState = WriteVisibleState.Idle,
            onToggleField = {},
            onAccept = {},
            onKeepAsIs = {},
            onRetry = {},
            onBack = {},
            discogsEgressConsentEnabled = false,
        )
    }
}

// ── 2a-Large. Verdict Detail — Full Concordance G4, Large bucket (430×932) —
// [P2, Geometricus] Veritas remediation ("missing Large-bucket golden") —
// the SAME grouping/marker/conflict fixture as
// DiscogsVerdictDetailFullConcordanceMismatchPreview above, re-rendered at
// the Large bucket (410–599dp) so the section labels, mismatch marker row,
// and conflict-tinted rows all carry regression coverage at a width beyond
// the Regular/Compact-Short pair already covered.

@PreviewTest
@Preview(name = "DiscogsVerdictDetail — Full Concordance: sections + mismatch marker + conflicts — Large (430×932)", widthDp = LARGE_W, heightDp = LARGE_H)
@Composable
private fun DiscogsVerdictDetailFullConcordanceMismatchLargePreview() {
    val candidate = mismatchAndConflictCandidate()
    val fieldAcceptState = candidate.actionableFields.associateWith { it in candidate.fillableFields }
    DiscogsQueueFrame(widthDp = LARGE_W, heightDp = LARGE_H) {
        DiscogsVerdictDetailScreen(
            candidate = candidate,
            fieldAcceptState = fieldAcceptState,
            writeState = WriteVisibleState.Idle,
            onToggleField = {},
            onAccept = {},
            onKeepAsIs = {},
            onRetry = {},
            onBack = {},
            discogsEgressConsentEnabled = false,
        )
    }
}

// ── 2b. Verdict Detail — Full Concordance G4, Compact-Short (320×600) —
// the same fixture at the minimum supported portrait bucket, exercising the
// stacked CompactFieldRow layout for a CONFLICT row.

@PreviewTest
@Preview(name = "DiscogsVerdictDetail — Full Concordance: sections + mismatch marker + conflicts — Compact-Short (320×600)", widthDp = COMPACT_SHORT_W, heightDp = COMPACT_SHORT_H)
@Composable
private fun DiscogsVerdictDetailFullConcordanceMismatchCompactShortPreview() {
    val candidate = mismatchAndConflictCandidate()
    val fieldAcceptState = candidate.actionableFields.associateWith { it in candidate.fillableFields }
    DiscogsQueueFrame(widthDp = COMPACT_SHORT_W, heightDp = COMPACT_SHORT_H) {
        DiscogsVerdictDetailScreen(
            candidate = candidate,
            fieldAcceptState = fieldAcceptState,
            writeState = WriteVisibleState.Idle,
            onToggleField = {},
            onAccept = {},
            onKeepAsIs = {},
            onRetry = {},
            onBack = {},
            discogsEgressConsentEnabled = false,
        )
    }
}

// ── 2c. Verdict Detail — Full Concordance G4, multi-candidate + a CONFLICT
// field: exercises §2.7b edition-gating — the conflict toggle renders
// SUPPRESSED (disabled, CONFLICT_NEEDS_PICK_EXPLANATION) until the edition
// is pinned.

private fun mismatchMultiCandidateCandidate(): DiscogsReviewCandidate = mismatchAndConflictCandidate().copy(
    songId = 7L,
    candidates = listOf(
        DiscogsCandidateEntity(
            songId = 7L,
            discogsReleaseId = 106L,
            title = "Music Has The Right To Children (CD)",
            year = "2008",
            genres = "Electronic",
            styles = "IDM, Ambient",
            labels = "Warp Records",
            catalogNumber = "WARPCD55R",
            country = "US",
            relevance = 0.7,
            isExactMatch = false,
            rank = 0,
        ),
        DiscogsCandidateEntity(
            songId = 7L,
            discogsReleaseId = 107L,
            title = "Music Has The Right To Children (2xLP)",
            year = "1998",
            genres = "Electronic",
            styles = "IDM, Ambient",
            labels = "Warp Records",
            catalogNumber = "WARPLP55",
            country = "UK",
            relevance = 0.65,
            isExactMatch = false,
            rank = 1,
        ),
    ),
)

@PreviewTest
@Preview(name = "DiscogsVerdictDetail — Full Concordance: conflict toggle suppressed pre-pick (390×844)", widthDp = REG_W, heightDp = REG_H)
@Composable
private fun DiscogsVerdictDetailConflictNeedsPickPreview() {
    val candidate = mismatchMultiCandidateCandidate()
    val fieldAcceptState = candidate.actionableFields.associateWith { it in candidate.fillableFields }
    DiscogsQueueFrame {
        DiscogsVerdictDetailScreen(
            candidate = candidate,
            fieldAcceptState = fieldAcceptState,
            writeState = WriteVisibleState.Idle,
            onToggleField = {},
            onAccept = {},
            onKeepAsIs = {},
            onRetry = {},
            onBack = {},
            // No selectedCandidateRank — requiresPick() is true, so the
            // conflict rows below render with their toggle suppressed
            // (§2.7b) even though the edition picker itself is live. The
            // top-anchored CHOOSE_EDITION_ROWS_LOCKED_HINT renders here too
            // ([P1, Ergonomicus] G4 re-audit remediation).
            discogsEgressConsentEnabled = false,
        )
    }
}

// [P1, Geometricus] G4 re-audit remediation ("missing Compact-Short/Large
// goldens for the pre-pick hint state") — the SAME pre-pick fixture as the
// Regular preview above, re-rendered at the Compact-Short (320×600) and Large
// (430×932) buckets so the top-anchored CHOOSE_EDITION_ROWS_LOCKED_HINT and
// the disabled-row wall carry regression coverage at the tightest and widest
// supported widths, matching this file's own per-new-state bucket convention.

@PreviewTest
@Preview(name = "DiscogsVerdictDetail — Full Concordance: conflict toggle suppressed pre-pick — Compact-Short (320×600)", widthDp = COMPACT_SHORT_W, heightDp = COMPACT_SHORT_H)
@Composable
private fun DiscogsVerdictDetailConflictNeedsPickCompactShortPreview() {
    val candidate = mismatchMultiCandidateCandidate()
    val fieldAcceptState = candidate.actionableFields.associateWith { it in candidate.fillableFields }
    DiscogsQueueFrame(widthDp = COMPACT_SHORT_W, heightDp = COMPACT_SHORT_H) {
        DiscogsVerdictDetailScreen(
            candidate = candidate,
            fieldAcceptState = fieldAcceptState,
            writeState = WriteVisibleState.Idle,
            onToggleField = {},
            onAccept = {},
            onKeepAsIs = {},
            onRetry = {},
            onBack = {},
            discogsEgressConsentEnabled = false,
        )
    }
}

@PreviewTest
@Preview(name = "DiscogsVerdictDetail — Full Concordance: conflict toggle suppressed pre-pick — Large (430×932)", widthDp = LARGE_W, heightDp = LARGE_H)
@Composable
private fun DiscogsVerdictDetailConflictNeedsPickLargePreview() {
    val candidate = mismatchMultiCandidateCandidate()
    val fieldAcceptState = candidate.actionableFields.associateWith { it in candidate.fillableFields }
    DiscogsQueueFrame(widthDp = LARGE_W, heightDp = LARGE_H) {
        DiscogsVerdictDetailScreen(
            candidate = candidate,
            fieldAcceptState = fieldAcceptState,
            writeState = WriteVisibleState.Idle,
            onToggleField = {},
            onAccept = {},
            onKeepAsIs = {},
            onRetry = {},
            onBack = {},
            discogsEgressConsentEnabled = false,
        )
    }
}

// ── 1c/1d/1e. Campaign B (Rite of the Common Hand), Gate 3 — the pinned
// Fill-Only/Fill-&-Replace row. `memory/proposed/
// campaign_rite_of_the_common_hand.md` §4/§6. Renders the Warmaster will
// generate + curate goldens for and bring to the Regent — NOT run here
// (this file's own class KDoc, "no commits until the Regent confirms the
// visual").

/** A row carrying BOTH a hard-key conflict (ALBUM_ARTIST —
 *  `EnrichmentField.ALBUM_ARTIST.isHardKey == true`) and a soft conflict
 *  (GENRE), plus one plain FILL (LABEL) — the fixture the per-file override
 *  marker preview (1e) needs: under Fill & Replace, GENRE is bulk-dispatchable
 *  but ALBUM_ARTIST is EXCLUDED (CH-INV-10) and stays this row's own
 *  "[DiscogsReviewCopy.HARD_KEY_PER_FILE_MARKER_LABEL]" signal. */
private fun hardKeyConflictCandidate(): DiscogsReviewCandidate = DiscogsReviewCandidate(
    songId = 8L,
    songTitle = "Kid For Today",
    songArtist = "Boards Of Canada",
    discogsReleaseId = 108L,
    candidateTitle = "Boards Of Canada - Twoism",
    comparisons = listOf(
        DiscogsFieldComparison(EnrichmentField.LABEL, null, "Music70"),
        DiscogsFieldComparison(EnrichmentField.ALBUM_ARTIST, "Wrong Album Artist", "Boards Of Canada"),
        DiscogsFieldComparison(EnrichmentField.GENRE, "Rock", "Electronic"),
    ),
    relevance = 1.0,
    isExactMatch = true,
    genres = "Electronic",
    styles = "IDM",
    labels = "Music70",
    catalogNumber = null,
    country = "UK",
)

@PreviewTest
@Preview(name = "DiscogsReviewQueue — pinned row, Fill Only (default) (390×844)", widthDp = REG_W, heightDp = REG_H)
@Composable
private fun DiscogsReviewQueuePinnedRowFillOnlyPreview() {
    val rows = listOf<DiscogsReviewRow>(
        DiscogsReviewRow.Ready(exactMatchCandidate()),
        DiscogsReviewRow.Ready(hardKeyConflictCandidate()),
    )
    DiscogsQueueFrame {
        DiscogsReviewQueueScreen(
            rows = rows,
            rowStates = emptyMap(),
            onOpenDetail = {},
            onAccept = {},
            onBack = {},
            discogsEgressConsentEnabled = true,
            selectedConfidenceTier = com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsConfidenceTier.EXACT,
            applyMode = DiscogsApplyMode.FILL_ONLY,
        )
    }
}

@PreviewTest
@Preview(name = "DiscogsReviewQueue — pinned row, Fill & Replace selected (390×844)", widthDp = REG_W, heightDp = REG_H)
@Composable
private fun DiscogsReviewQueuePinnedRowFillAndReplacePreview() {
    val rows = listOf<DiscogsReviewRow>(
        DiscogsReviewRow.Ready(exactMatchCandidate()),
        DiscogsReviewRow.Ready(hardKeyConflictCandidate()),
    )
    DiscogsQueueFrame {
        DiscogsReviewQueueScreen(
            rows = rows,
            rowStates = emptyMap(),
            onOpenDetail = {},
            onAccept = {},
            onBack = {},
            discogsEgressConsentEnabled = true,
            selectedConfidenceTier = com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsConfidenceTier.EXACT,
            applyMode = DiscogsApplyMode.FILL_AND_REPLACE,
        )
    }
}

@PreviewTest
@Preview(name = "DiscogsReviewQueue — per-file override marker, hard-key conflict under Fill & Replace (390×844)", widthDp = REG_W, heightDp = REG_H)
@Composable
private fun DiscogsReviewQueuePerFileOverrideMarkerPreview() {
    // The hard-key-conflict row ALONE, Fill & Replace live — isolates the
    // marker ([DiscogsReviewCopy.HARD_KEY_PER_FILE_MARKER_LABEL]) beside the
    // confidence pill and the "1 conflict" cue.
    val rows = listOf<DiscogsReviewRow>(
        DiscogsReviewRow.Ready(hardKeyConflictCandidate()),
    )
    DiscogsQueueFrame {
        DiscogsReviewQueueScreen(
            rows = rows,
            rowStates = emptyMap(),
            onOpenDetail = {},
            onAccept = {},
            onBack = {},
            discogsEgressConsentEnabled = true,
            selectedConfidenceTier = com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsConfidenceTier.EXACT,
            applyMode = DiscogsApplyMode.FILL_AND_REPLACE,
        )
    }
}

// ── 1f/1g. Campaign B, Gate 3 [Geometricus P1+P2] Veritas remediation
// ("missing Compact-Short/Large goldens for the pinned row") — the SAME
// hard-key-conflict + Fill & Replace fixture as
// DiscogsReviewQueuePerFileOverrideMarkerPreview above, re-rendered at the
// tightest (Compact-Short, 320×600 — the §4 "geometry watch" risk: the
// pinned mode row + caption stacked above the sole-scroll list at the
// smallest supported width) and widest (Large, 430×932) supported buckets —
// this file's own per-new-state bucket convention (see the Full Concordance
// detail-screen previews above).

@PreviewTest
@Preview(
    name = "DiscogsReviewQueue — pinned row, Fill & Replace, per-file marker — Compact-Short (320×600)",
    widthDp = COMPACT_SHORT_W,
    heightDp = COMPACT_SHORT_H,
)
@Composable
private fun DiscogsReviewQueuePinnedRowFillAndReplaceCompactShortPreview() {
    // Both rows in view (not just the marker-only fixture) — the heaviest
    // fixed-region state at this bucket: tier chips + Sort/Apply row + mode
    // selector + caption, all stacked above a two-row list.
    val rows = listOf<DiscogsReviewRow>(
        DiscogsReviewRow.Ready(exactMatchCandidate()),
        DiscogsReviewRow.Ready(hardKeyConflictCandidate()),
    )
    DiscogsQueueFrame(widthDp = COMPACT_SHORT_W, heightDp = COMPACT_SHORT_H) {
        DiscogsReviewQueueScreen(
            rows = rows,
            rowStates = emptyMap(),
            onOpenDetail = {},
            onAccept = {},
            onBack = {},
            discogsEgressConsentEnabled = true,
            selectedConfidenceTier = com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsConfidenceTier.EXACT,
            applyMode = DiscogsApplyMode.FILL_AND_REPLACE,
        )
    }
}

@PreviewTest
@Preview(
    name = "DiscogsReviewQueue — pinned row, Fill & Replace, per-file marker — Large (430×932)",
    widthDp = LARGE_W,
    heightDp = LARGE_H,
)
@Composable
private fun DiscogsReviewQueuePinnedRowFillAndReplaceLargePreview() {
    val rows = listOf<DiscogsReviewRow>(
        DiscogsReviewRow.Ready(exactMatchCandidate()),
        DiscogsReviewRow.Ready(hardKeyConflictCandidate()),
    )
    DiscogsQueueFrame(widthDp = LARGE_W, heightDp = LARGE_H) {
        DiscogsReviewQueueScreen(
            rows = rows,
            rowStates = emptyMap(),
            onOpenDetail = {},
            onAccept = {},
            onBack = {},
            discogsEgressConsentEnabled = true,
            selectedConfidenceTier = com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsConfidenceTier.EXACT,
            applyMode = DiscogsApplyMode.FILL_AND_REPLACE,
        )
    }
}

// ── 3. Verdict Detail — multi-candidate, edition picker with SELECTED ────

@PreviewTest
@Preview(name = "DiscogsVerdictDetail — multi-candidate edition picker (390×844)", widthDp = REG_W, heightDp = REG_H)
@Composable
private fun DiscogsVerdictDetailMultiCandidatePreview() {
    val candidate = multiCandidateCandidate()
    val fieldAcceptState = candidate.fillableFields.associateWith { true }
    DiscogsQueueFrame {
        DiscogsVerdictDetailScreen(
            candidate = candidate,
            fieldAcceptState = fieldAcceptState,
            writeState = WriteVisibleState.Idle,
            onToggleField = {},
            onAccept = {},
            onKeepAsIs = {},
            onRetry = {},
            onBack = {},
            selectedCandidateRank = 0,
            onSelectCandidate = {},
            // [P2, Juris] Veritas remediation — see the sibling preview
            // above; no default on this param anymore.
            discogsEgressConsentEnabled = false,
        )
    }
}
