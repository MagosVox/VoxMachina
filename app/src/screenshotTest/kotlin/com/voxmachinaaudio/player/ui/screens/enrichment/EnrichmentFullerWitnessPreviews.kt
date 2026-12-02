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
import com.voxmachinaaudio.player.data.enrichment.EnrichmentVerdictClassifier
import com.voxmachinaaudio.player.data.enrichment.EnrichmentVerdictClassifier.ClassifierInput
import com.voxmachinaaudio.player.data.enrichment.EnrichmentVerdictClassifier.EnrichmentField
import com.voxmachinaaudio.player.data.enrichment.EnrichmentVerdictClassifier.FieldComparison
import com.voxmachinaaudio.player.data.enrichment.review.EnrichmentCandidate
import com.voxmachinaaudio.player.ui.theme.MatteBlack
import com.voxmachinaaudio.player.ui.theme.VoxMachinaSecundusTheme
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions
import com.voxmachinaaudio.player.ui.util.VoxDimensions
import com.voxmachinaaudio.player.ui.viewmodel.EnrichmentReviewViewModel
import com.voxmachinaaudio.player.ui.viewmodel.WriteVisibleState

/**
 * Evidentiary renders for Gate 4, Rite of the Fuller Witness — the review-UI
 * gate. `memory/proposed/campaign_rite_of_the_fuller_witness.md` §6 G4.
 *
 * **G4's own scope finding:** [EnrichmentFieldComparisonRow][com.voxmachinaaudio.player.ui.components.EnrichmentFieldComparisonRow]
 * is generic over [FieldComparison]/[EnrichmentField] and G3 already wired
 * `buildFieldComparisons`/`fieldLabel` for GENRE/ISRC/COMPOSER — no new
 * render branch exists for this gate to build. This file is the evidentiary
 * proof of that: real [EnrichmentVerdictClassifier.classify] derivations
 * (never hand-typed tier/fill guesses) showing the three harvested fields
 * render through the SAME generic machinery every prior field already uses,
 * including the honest-absence (FW-INV-1) path when nothing was harvested.
 *
 * Sibling to [EnrichmentReviewArtPreviews]/[EnrichmentReviewRemediationPreviews]
 * (same evidentiary-only, pure fixture-fed, no-ViewModel posture — see
 * either file's own class KDoc).
 *
 * `./gradlew :app:updateDebugScreenshotTest --tests "*EnrichmentFullerWitness*"`
 */
private const val REG_W = 390
private const val REG_H_TALL = 1900

@Composable
private fun FullerWitnessFrame(content: @Composable () -> Unit) {
    val dims = VoxDimensions.from(widthDp = REG_W, heightDp = REG_H_TALL)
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

/** GENRE/ISRC both blank-on-file, MB harvested a value on each — ordinary
 *  FILL rows, actionable, toggle-on by default. COMPOSER genuinely absent
 *  (MB coverage sparse per campaign §1) — FW-INV-1 honest absence, never a
 *  fabricated blank row. */
private fun harvestedFieldsCandidate(): EnrichmentCandidate {
    val comparisons = listOf(
        FieldComparison(EnrichmentField.TITLE, "Fireheart Reprise", "Fireheart Reprise"),
        FieldComparison(EnrichmentField.ARTIST, "Vox Ensemble", "Vox Ensemble"),
        FieldComparison(EnrichmentField.ALBUM, "The Ember Sessions", "The Ember Sessions"),
        FieldComparison(EnrichmentField.ALBUM_ARTIST, null, null),
        FieldComparison(EnrichmentField.YEAR, null, null),
        FieldComparison(EnrichmentField.DISC, null, null),
        FieldComparison(EnrichmentField.TRACK, null, null),
        FieldComparison(EnrichmentField.ART, null, null),
        // Rite of the Fuller Witness, Gate 4 — the three new fields.
        FieldComparison(EnrichmentField.GENRE, null, "Ambient"),
        FieldComparison(EnrichmentField.ISRC, null, "USRC17607839"),
        FieldComparison(EnrichmentField.COMPOSER, null, null),
    )
    val verdict = EnrichmentVerdictClassifier.classify(
        ClassifierInput(
            recordingMbid = "rec-mbid-fw-1",
            score = 0.94,
            releaseMbid = "rel-mbid-fw-1",
            artLocator = null,
            fields = comparisons,
        ),
    )
    return EnrichmentCandidate(
        songId = 20L,
        title = "Fireheart Reprise",
        artist = "Vox Ensemble",
        verdict = verdict,
        comparisons = comparisons,
        artLocator = null,
        matchScore = 0.94,
    )
}

/** A soft-field KEEP_MINE case for GENRE (file already carries a differing
 *  genre — edition/tagging variance, never escalates to CONTESTED since
 *  GENRE/ISRC/COMPOSER are all soft, `isHardKey = false`) alongside a
 *  COMPOSER FILL. **KEEP_MINE now has its OWN distinct visual state** (INV-2:
 *  the file's own value silently wins, no toggle offered — but Veritas
 *  re-audit, E-G2 gave it a dedicated caption): it renders through the
 *  `matched` branch alongside genuine MATCH, captioned with
 *  [EnrichmentReviewCopy.KEEP_MINE_CAPTION] ("Found a different value
 *  online — your value stands") rather than falling to the generic
 *  non-actionable "Not checked yet"/"Checked — nothing found online" states
 *  a genuine NO_DATA field gets; this fixture exists to prove GENRE
 *  differing never escalates the row to CONTESTED/CONFLICT, alongside a
 *  genuine COMPOSER credit rendering in the same frame. */
private fun keepMineGenreCandidate(): EnrichmentCandidate {
    val comparisons = listOf(
        FieldComparison(EnrichmentField.TITLE, "Quiet Harbor", "Quiet Harbor"),
        FieldComparison(EnrichmentField.ARTIST, "Lantern & Coal", "Lantern & Coal"),
        FieldComparison(EnrichmentField.ALBUM, "Driftwood", "Driftwood"),
        FieldComparison(EnrichmentField.ALBUM_ARTIST, null, null),
        FieldComparison(EnrichmentField.YEAR, null, null),
        FieldComparison(EnrichmentField.DISC, null, null),
        FieldComparison(EnrichmentField.TRACK, null, null),
        FieldComparison(EnrichmentField.ART, null, null),
        // Soft-field differ — KEEP_MINE, never a toggle-able row (INV-2:
        // silence never overwrites; a soft field never escalates either).
        FieldComparison(EnrichmentField.GENRE, "Post-Rock", "Ambient"),
        FieldComparison(EnrichmentField.ISRC, null, null),
        FieldComparison(EnrichmentField.COMPOSER, null, "E. Halvorsen"),
    )
    val verdict = EnrichmentVerdictClassifier.classify(
        ClassifierInput(
            recordingMbid = "rec-mbid-fw-2",
            score = 0.61,
            releaseMbid = null,
            artLocator = null,
            fields = comparisons,
        ),
    )
    return EnrichmentCandidate(
        songId = 21L,
        title = "Quiet Harbor",
        artist = "Lantern & Coal",
        verdict = verdict,
        comparisons = comparisons,
        artLocator = null,
        matchScore = 0.61,
    )
}

private fun defaultFieldAcceptState(candidate: EnrichmentCandidate): Map<EnrichmentField, Boolean> =
    EnrichmentReviewViewModel.defaultFieldAcceptState(candidate)

// ── 1. Verdict Detail — GENRE/ISRC FILL, COMPOSER honest absence ────────

@PreviewTest
@Preview(name = "EnrichmentVerdictDetail — GENRE and ISRC harvested, COMPOSER absent (390×1900)", widthDp = REG_W, heightDp = REG_H_TALL)
@Composable
private fun EnrichmentVerdictDetailHarvestedFieldsPreview() {
    val candidate = harvestedFieldsCandidate()
    FullerWitnessFrame {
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

// ── 2. Verdict Detail — GENRE KEEP_MINE (soft-field variance), COMPOSER FILL ──

@PreviewTest
@Preview(name = "EnrichmentVerdictDetail — GENRE soft-differ kept, COMPOSER harvested (390×1900)", widthDp = REG_W, heightDp = REG_H_TALL)
@Composable
private fun EnrichmentVerdictDetailGenreKeepMinePreview() {
    val candidate = keepMineGenreCandidate()
    FullerWitnessFrame {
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
