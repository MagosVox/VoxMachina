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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.tooling.preview.Preview
import com.android.tools.screenshot.PreviewTest
import com.voxmachinaaudio.player.data.db.SongEntity
import com.voxmachinaaudio.player.data.enrichment.EnrichmentEntity
import com.voxmachinaaudio.player.data.enrichment.EnrichmentStage
import com.voxmachinaaudio.player.data.enrichment.EnrichmentVerdictClassifier
import com.voxmachinaaudio.player.data.enrichment.EnrichmentVerdictClassifier.ClassifierInput
import com.voxmachinaaudio.player.data.enrichment.EnrichmentVerdictClassifier.EnrichmentField
import com.voxmachinaaudio.player.data.enrichment.EnrichmentVerdictClassifier.FieldComparison
import com.voxmachinaaudio.player.data.enrichment.PendingEnrichmentEntity
import com.voxmachinaaudio.player.data.enrichment.review.EnrichmentCandidate
import com.voxmachinaaudio.player.data.enrichment.review.ReviewQueueRow
import com.voxmachinaaudio.player.data.enrichment.review.buildCandidate
import com.voxmachinaaudio.player.ui.components.EnrichmentManifestDialog
import com.voxmachinaaudio.player.ui.layout.TwoPaneHost
import com.voxmachinaaudio.player.ui.layout.TwoPaneSpecs
import com.voxmachinaaudio.player.ui.theme.MatteBlack
import com.voxmachinaaudio.player.ui.theme.VoxMachinaSecundusTheme
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions
import com.voxmachinaaudio.player.ui.util.VoxDimensions
import com.voxmachinaaudio.player.ui.viewmodel.WriteVisibleState

/**
 * Evidentiary renders for the Attested Identity review UI — Regent
 * device-look request (art-write arc, AW-N3 merge-readiness remediation).
 * `memory/proposed/campaign_rite_of_the_attested_identity.md` §6 G7, §12.2.
 *
 * Mirrors [com.voxmachinaaudio.player.ui.screens.HeretikaScreenGate7Previews]'s
 * theme-wrapper + fixed-dp-frame pattern. Every screen here is a pure
 * fixture-fed composable (no ViewModel, no DB) — fake [EnrichmentCandidate]/
 * [ReviewQueueRow]/[EnrichmentEntity] rows built directly from the real
 * `data/enrichment/review` model shapes, run through the real
 * [EnrichmentVerdictClassifier.classify] so tier/fills/conflicts are
 * genuine derivations, not hand-typed guesses.
 *
 * EVIDENTIARY ONLY — plain [Preview]/[PreviewTest] renders for the Regent to
 * look at, not a commit-gated golden suite. Run:
 * `./gradlew :app:updateDebugScreenshotTest --tests "*EnrichmentReviewArt*"`
 */
private const val REG_W = 390
private const val REG_H = 844

/** Verdict Detail's own field-comparison column is a `LazyColumn` — a
 *  screenshot test captures the STATIC initial layout, never a scroll
 *  gesture, so at the ordinary 844dp phone height the cover-art tile alone
 *  pushes the ART row (last of 8 fields) off the bottom of the frame. Tall
 *  enough to lay out every row — cover art (200dp) + 8 field rows + the
 *  CONFLICT/ART_REPLACE disclosure lines + footer — without scrolling, so
 *  the ART default-OFF toggle + [EnrichmentReviewCopy.ART_REPLACE_EXPLANATION]
 *  this render exists to show are actually visible in the PNG. */
private const val REG_H_TALL = 1700

@Composable
private fun ReviewFrame(heightDp: Int = REG_H, content: @Composable () -> Unit) {
    val dims = VoxDimensions.from(widthDp = REG_W, heightDp = heightDp)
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

/** A strong-match candidate — TITLE/ARTIST FILL (file blank), ALBUM
 *  CONFLICT (file differs from fetched, hard key), ART FILL (default-OFF
 *  per AW-N3). Classified through the real engine so [EnrichmentCandidate.verdict]
 *  is a genuine ATTESTED-tier derivation despite carrying one conflict —
 *  wait: a hard-key conflict forces CONTESTED (classifier step 2 precedes
 *  step 3), so this fixture is deliberately CONTESTED to also exercise the
 *  CONFLICT_EXPLANATION row alongside the ART_REPLACE_EXPLANATION row in one
 *  frame (spec ask: "a FILL and a CONFLICT so CONFLICT_EXPLANATION shows").
 */
private fun strongMatchCandidate(): EnrichmentCandidate {
    val comparisons = listOf(
        FieldComparison(EnrichmentField.TITLE, null, "Fireheart Reprise"),
        FieldComparison(EnrichmentField.ARTIST, "Vox Ensemble", "Vox Ensemble"),
        FieldComparison(EnrichmentField.ALBUM, "Live Sessions", "The Ember Sessions"),
        FieldComparison(EnrichmentField.ALBUM_ARTIST, null, "Vox Ensemble"),
        FieldComparison(EnrichmentField.YEAR, null, "2019"),
        FieldComparison(EnrichmentField.DISC, null, null),
        FieldComparison(EnrichmentField.TRACK, null, null),
        FieldComparison(EnrichmentField.ART, null, "/data/user/0/com.voxmachinaaudio.player/files/enrichment_art/1234.jpg"),
    )
    val verdict = EnrichmentVerdictClassifier.classify(
        ClassifierInput(
            recordingMbid = "rec-mbid-1234",
            score = 0.94,
            releaseMbid = "rel-mbid-5678",
            artLocator = comparisons.last().fetchedValue,
            fields = comparisons,
        ),
    )
    return EnrichmentCandidate(
        songId = 1L,
        title = "Fireheart Reprise",
        artist = "Vox Ensemble",
        verdict = verdict,
        comparisons = comparisons,
        artLocator = comparisons.last().fetchedValue,
        matchScore = 0.94,
    )
}

/** A clean SURMISED ("Partial match") candidate — resolved match below the
 *  Attested bar, no conflicts, a couple of blank-file fills. */
private fun partialMatchCandidate(): EnrichmentCandidate {
    val comparisons = listOf(
        FieldComparison(EnrichmentField.TITLE, "Quiet Harbor", "Quiet Harbor"),
        FieldComparison(EnrichmentField.ARTIST, null, "Lantern & Coal"),
        FieldComparison(EnrichmentField.ALBUM, null, "Driftwood"),
        FieldComparison(EnrichmentField.ALBUM_ARTIST, null, null),
        FieldComparison(EnrichmentField.YEAR, null, "2021"),
        FieldComparison(EnrichmentField.DISC, null, null),
        FieldComparison(EnrichmentField.TRACK, null, null),
        FieldComparison(EnrichmentField.ART, null, null),
    )
    val verdict = EnrichmentVerdictClassifier.classify(
        ClassifierInput(
            recordingMbid = "rec-mbid-9001",
            score = 0.61,
            releaseMbid = null,
            artLocator = null,
            fields = comparisons,
        ),
    )
    return EnrichmentCandidate(
        songId = 2L,
        title = "Quiet Harbor",
        artist = "Lantern & Coal",
        verdict = verdict,
        comparisons = comparisons,
        artLocator = null,
        matchScore = 0.61,
    )
}

/** A CONTESTED candidate — hard-key ARTIST conflict. */
private fun conflictingMatchCandidate(): EnrichmentCandidate {
    val comparisons = listOf(
        FieldComparison(EnrichmentField.TITLE, "Midnight Ferry", "Midnight Ferry"),
        FieldComparison(EnrichmentField.ARTIST, "The Salt Choir", "Salt & Choir"),
        FieldComparison(EnrichmentField.ALBUM, "Tideline", "Tideline"),
        FieldComparison(EnrichmentField.ALBUM_ARTIST, null, null),
        FieldComparison(EnrichmentField.YEAR, null, null),
        FieldComparison(EnrichmentField.DISC, null, null),
        FieldComparison(EnrichmentField.TRACK, null, null),
        FieldComparison(EnrichmentField.ART, null, null),
    )
    val verdict = EnrichmentVerdictClassifier.classify(
        ClassifierInput(
            recordingMbid = "rec-mbid-4455",
            score = 0.88,
            releaseMbid = "rel-mbid-4455",
            artLocator = null,
            fields = comparisons,
        ),
    )
    return EnrichmentCandidate(
        songId = 3L,
        title = "Midnight Ferry",
        artist = "The Salt Choir",
        verdict = verdict,
        comparisons = comparisons,
        artLocator = null,
        matchScore = 0.88,
    )
}

/**
 * A SILENT-tier ("No match") candidate — no fetch producer resolved
 * anything, the four-defect fixture (`memory` field-review defects 1/2/3/4):
 * exercises the no-match ROW alignment + current-art fix in the queue, and
 * the "not checked" field state + single current-art tile fix in the detail
 * screen. [existingAlbumArtUri] carries a (fake, non-resolving in this
 * offline preview) content URI so the render exercises the CURRENT-art code
 * path rather than the null/no-art path — Coil cannot resolve it in this
 * fixture harness, so the render still shows the
 * [com.voxmachinaaudio.player.ui.components.VinylGroovePlaceholder]
 * fallback (same as this file's other fake-path fixtures above), which is
 * the CORRECT fallback for an unresolvable URI, not a defect in the fixture.
 *
 * **[Ergonomicus P2, Rite of the Even Hand E-G2 remediation]** — routed
 * through the REAL [buildCandidate]/[com.voxmachinaaudio.player.data.enrichment.review.buildFieldComparisons]
 * (via a real [SongEntity]/[PendingEnrichmentEntity] pair) rather than 8
 * hand-typed [FieldComparison]s, so this golden exercises the REAL 18-field
 * shape [EnrichmentVerdictDetailScreen] actually renders in production
 * (the CLEAN-9's own 7 additional fields — MEDIA/BARCODE/COUNTRY/
 * RELEASE_DATE/PRODUCER/MIXER/ENGINEER — were previously absent from this
 * fixture entirely). `recordingMbid = null` (no AcoustID candidate at all)
 * keeps this a genuine SILENT-tier fixture, same premise as before this
 * fixup.
 */
private fun noMatchCandidate(): EnrichmentCandidate {
    val song = SongEntity(
        id = 5L,
        title = "Hollow Bell",
        artist = "Unlisted",
        album = "",
        albumId = 5L,
        durationMs = 180_000L,
        uri = "content://fake/5",
        albumArtUri = "content://media/external/audio/albumart/5",
        embeddedArtPath = null,
        artResolved = false,
        canonicalLocation = "loc/5",
        dateAdded = 0L,
        bitDepth = 16,
        sampleRate = 44_100,
    )
    val pending = PendingEnrichmentEntity(
        songId = 5L,
        stage = EnrichmentStage.FAILED,
        recordingMbid = null,
        score = null,
        createdAtMs = 0L,
        updatedAtMs = 0L,
    )
    return buildCandidate(pending, song, candidates = emptyList())
}

private fun defaultFieldAcceptState(candidate: EnrichmentCandidate): Map<EnrichmentField, Boolean> {
    val fills = candidate.verdict.fills.toSet()
    val conflicts = candidate.verdict.conflicts.toSet()
    return (fills + conflicts).associateWith { field ->
        field != EnrichmentField.ART && field in fills
    }
}

// ── 1. Verdict Detail — the key render ──────────────────────────────────

@PreviewTest
@Preview(name = "EnrichmentVerdictDetail — Strong match, conflict + ART default-off (390×1700)", widthDp = REG_W, heightDp = REG_H_TALL)
@Composable
private fun EnrichmentVerdictDetailStrongMatchPreview() {
    val candidate = strongMatchCandidate()
    ReviewFrame(heightDp = REG_H_TALL) {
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

// ── 2. Review Queue — mixed tiers + a resolving row ─────────────────────

@PreviewTest
@Preview(name = "EnrichmentReviewQueue — mixed tiers + resolving (390×844)", widthDp = REG_W, heightDp = REG_H)
@Composable
private fun EnrichmentReviewQueueMixedTiersPreview() {
    val strong = strongMatchCandidate()
    val partial = partialMatchCandidate()
    val conflicting = conflictingMatchCandidate()
    val rows = listOf<ReviewQueueRow>(
        ReviewQueueRow.Ready(conflicting),
        ReviewQueueRow.Ready(strong),
        ReviewQueueRow.Ready(partial),
        ReviewQueueRow.Resolving(
            songId = 4L,
            title = "Amber Static",
            artist = "Field Recordings Co.",
            stage = EnrichmentStage.RELEASE,
        ),
    )
    ReviewFrame {
        EnrichmentReviewQueueScreen(
            rows = rows,
            rowStates = emptyMap(),
            onOpenDetail = {},
            onSingleVerdictAccept = {},
            onAcceptTier = {},
            onBack = {},
        )
    }
}

// ── 3. Recent Updates — an applied entry with revert affordance ─────────

@PreviewTest
@Preview(name = "EnrichmentRecentUpdates — applied entry, revert affordance (390×844)", widthDp = REG_W, heightDp = REG_H)
@Composable
private fun EnrichmentRecentUpdatesAppliedPreview() {
    val history = listOf(
        EnrichmentEntity(
            songId = 1L,
            fingerprint = "fp-1234",
            bitDepth = 16,
            sampleRate = 44100,
            mimeType = "audio/flac",
            fileSize = 32_000_000L,
            backupTagBlob = ByteArray(4),
            backupCapturedAtMs = 1_700_000_000_000L,
            appliedFieldsJson = "{\"title\":\"Fireheart Reprise\",\"album\":\"The Ember Sessions\",\"art\":\"applied\"}",
            appliedProvenanceJson = "{\"title\":\"MUSICBRAINZ\",\"album\":\"MUSICBRAINZ\",\"art\":\"COVER_ART_ARCHIVE\"}",
            appliedAtMs = 1_700_000_100_000L,
        ),
    )
    ReviewFrame {
        EnrichmentRecentUpdatesScreen(
            history = history,
            rowStates = emptyMap(),
            songDisplayFor = { "Fireheart Reprise" to "Vox Ensemble" },
            onRevertWholeSong = {},
            onRevertField = { _, _ -> },
            retryableRevertSongIds = emptySet(),
            onRetryRevert = {},
            onBack = {},
        )
    }
}

// ── 2b. Review Queue — no-match + resolving + matched, alignment check ──

@PreviewTest
@Preview(name = "EnrichmentReviewQueue — no-match row aligned, current art (390×844)", widthDp = REG_W, heightDp = REG_H)
@Composable
private fun EnrichmentReviewQueueNoMatchAlignmentPreview() {
    val strong = strongMatchCandidate()
    val noMatch = noMatchCandidate()
    val rows = listOf<ReviewQueueRow>(
        ReviewQueueRow.Ready(strong),
        ReviewQueueRow.Ready(noMatch),
        ReviewQueueRow.Resolving(
            songId = 4L,
            title = "Amber Static",
            artist = "Field Recordings Co.",
            stage = EnrichmentStage.RELEASE,
            existingAlbumArtUri = "content://media/external/audio/albumart/4",
        ),
    )
    ReviewFrame {
        EnrichmentReviewQueueScreen(
            rows = rows,
            rowStates = emptyMap(),
            onOpenDetail = {},
            onSingleVerdictAccept = {},
            onAcceptTier = {},
            onBack = {},
        )
    }
}

// ── 1b. Verdict Detail — no match found: field state + single art tile ──

@PreviewTest
@Preview(name = "EnrichmentVerdictDetail — no match found, single Current tile (390×844)", widthDp = REG_W, heightDp = REG_H)
@Composable
private fun EnrichmentVerdictDetailNoMatchPreview() {
    val candidate = noMatchCandidate()
    ReviewFrame {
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

// ── 4. Bulk manifest dialog — includes an ART-replace entry ─────────────

@PreviewTest
@Preview(name = "EnrichmentManifestDialog — bulk apply, ART-replace entry named (390×844)", widthDp = REG_W, heightDp = REG_H)
@Composable
private fun EnrichmentManifestDialogArtReplacePreview() {
    ReviewFrame {
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            EnrichmentManifestDialog(
                songCount = 3,
                fieldCount = 7,
                conflictSongTitles = listOf("Midnight Ferry", "Fireheart Reprise"),
                // This fixture's whole point is an ART-replace (a genuine
                // overwrite) named in the bulk apply — so it must render the
                // honest OVERWRITE framing (B-G3 Ergonomicus P1-b mode-fork),
                // not the default heads-up "left untouched" copy.
                isOverwrite = true,
                onApply = {},
                onCancel = {},
            )
        }
    }
}

// ── 5. Review queue — wide-canvas TWO-PANE (Rite of the Paired Nave) ─────
//
// The assembled two-pane review at tablet + foldable widths — the queue list
// (left) beside the selected song's verdict detail (right), composed through
// the real [TwoPaneHost] + [TwoPaneSpecs.EnrichmentReview] exactly as
// `MainActivity.ReviewQueueRoute` does (dumb halves fed by the shared
// fixtures; production's own vm-backed `ReviewQueueContent`/
// `ReviewQueueDetailContent` are just these composables wired to live state).
// `strong` is the selected row, so the left pane carries the selected-row
// highlight and the right pane shows that song's detail — the correlation the
// two-pane affordance exists for.

@PreviewTest
@Preview(name = "EnrichmentReviewQueue — two-pane Tablet Landscape 1280×800", widthDp = 1280, heightDp = 800)
@Composable
private fun EnrichmentReviewQueueTwoPaneTabletPreview() = ReviewTwoPaneFixture(1280, 800)

@PreviewTest
@Preview(name = "EnrichmentReviewQueue — two-pane Foldable Unfolded 840×740", widthDp = 840, heightDp = 740)
@Composable
private fun EnrichmentReviewQueueTwoPaneFoldablePreview() = ReviewTwoPaneFixture(840, 740)

@Composable
private fun ReviewTwoPaneFixture(widthDp: Int, heightDp: Int) {
    val strong = strongMatchCandidate()
    val partial = partialMatchCandidate()
    val conflicting = conflictingMatchCandidate()
    val rows = listOf<ReviewQueueRow>(
        ReviewQueueRow.Ready(conflicting),
        ReviewQueueRow.Ready(strong),
        ReviewQueueRow.Ready(partial),
        ReviewQueueRow.Resolving(
            songId = 4L,
            title = "Amber Static",
            artist = "Field Recordings Co.",
            stage = EnrichmentStage.RELEASE,
        ),
    )
    val dims = VoxDimensions.from(widthDp = widthDp, heightDp = heightDp)
    VoxMachinaSecundusTheme {
        CompositionLocalProvider(LocalVoxDimensions provides dims) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(MatteBlack),
            ) {
                TwoPaneHost(
                    spec = TwoPaneSpecs.EnrichmentReview,
                    left = {
                        EnrichmentReviewQueueScreen(
                            rows = rows,
                            rowStates = emptyMap(),
                            onOpenDetail = {},
                            onSingleVerdictAccept = {},
                            onAcceptTier = {},
                            onBack = {},
                            selectedSongId = strong.songId,
                        )
                    },
                    right = {
                        EnrichmentVerdictDetailScreen(
                            candidate = strong,
                            fieldAcceptState = defaultFieldAcceptState(strong),
                            writeState = WriteVisibleState.Idle,
                            onToggleField = {},
                            onAcceptToggled = {},
                            onKeepAsIs = {},
                            onRetry = {},
                            onBack = {},
                        )
                    },
                )
            }
        }
    }
}
