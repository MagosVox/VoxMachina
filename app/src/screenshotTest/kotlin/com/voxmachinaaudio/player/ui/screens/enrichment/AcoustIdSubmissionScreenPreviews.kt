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
import com.voxmachinaaudio.player.data.enrichment.SubmittableFingerprintCandidate
import com.voxmachinaaudio.player.data.enrichment.SubmittedContributionRow
import com.voxmachinaaudio.player.ui.theme.MatteBlack
import com.voxmachinaaudio.player.ui.theme.VoxMachinaSecundusTheme
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions
import com.voxmachinaaudio.player.ui.util.VoxDimensions
import com.voxmachinaaudio.player.ui.viewmodel.AcoustIdSubmissionTab
import com.voxmachinaaudio.player.ui.viewmodel.AcoustIdSubmitUiState

/**
 * Goldens for [AcoustIdSubmissionScreen] — Rite of the Offered Signature,
 * Gate 2 remediation (Geometricus P1 — this screen previously had NO
 * screenshot coverage at any state/size). Both of the screen's two states
 * (key-entry and candidate-list) are pinned, at a standard phone-portrait
 * canvas, to confirm the [com.voxmachinaaudio.player.ui.layout.ReadingColumnHost]
 * width-cap and [androidx.compose.foundation.verticalScroll] wrapping this
 * gate's remediation added both hold their shape.
 *
 * Run: ./gradlew :app:updateDebugScreenshotTest
 */

@PreviewTest
@Preview(
    name = "AcoustIdSubmission — Key Entry — Phone Portrait 411×891",
    widthDp = 411, heightDp = 891,
)
@Composable
private fun AcoustIdSubmissionKeyEntryPreview() = AcoustIdSubmissionFixture(411, 891, userKeyPresent = false)

@PreviewTest
@Preview(
    name = "AcoustIdSubmission — Candidate List — Phone Portrait 411×891",
    widthDp = 411, heightDp = 891,
)
@Composable
private fun AcoustIdSubmissionCandidateListPreview() = AcoustIdSubmissionFixture(411, 891, userKeyPresent = true)

/** Rite of the Retired Offering, Gate 2 — the Unsubmitted tab explicitly
 *  selected (same content as [AcoustIdSubmissionCandidateListPreview], now
 *  under the two-segment selector rather than the tab param defaulting). */
@PreviewTest
@Preview(
    name = "AcoustIdSubmission — Unsubmitted Tab — Phone Portrait 411×891",
    widthDp = 411, heightDp = 891,
)
@Composable
private fun AcoustIdSubmissionUnsubmittedTabPreview() =
    AcoustIdSubmissionFixture(411, 891, userKeyPresent = true, selectedTab = AcoustIdSubmissionTab.UNSUBMITTED)

/** Compact-width bucket (~340dp) for the Unsubmitted candidate row — Geometricus
 *  P2 (candidate-row parity gate): no prior Compact/Regular golden covered the
 *  art·title·artist row across screen classes. */
@PreviewTest
@Preview(
    name = "AcoustIdSubmission — Unsubmitted Tab — Compact 340×740",
    widthDp = 340, heightDp = 740,
)
@Composable
private fun AcoustIdSubmissionUnsubmittedTabCompactPreview() =
    AcoustIdSubmissionFixture(340, 740, userKeyPresent = true, selectedTab = AcoustIdSubmissionTab.UNSUBMITTED)

/** Regular-width bucket (~390dp) for the Unsubmitted candidate row — Geometricus
 *  P2, see [AcoustIdSubmissionUnsubmittedTabCompactPreview]'s own KDoc. */
@PreviewTest
@Preview(
    name = "AcoustIdSubmission — Unsubmitted Tab — Regular 390×844",
    widthDp = 390, heightDp = 844,
)
@Composable
private fun AcoustIdSubmissionUnsubmittedTabRegularPreview() =
    AcoustIdSubmissionFixture(390, 844, userKeyPresent = true, selectedTab = AcoustIdSubmissionTab.UNSUBMITTED)

/** Submitted tab, all four display statuses represented — Rite of the
 *  Retired Offering, Gate 2 build brief item 6 ("Submitted tab (with rows
 *  across all three statuses pending/imported/sent)"), extended at G2
 *  gate-close remediation (Geometricus P2) to also cover the new "queued"
 *  status (RO-INV-2 AMENDED — an attested-but-not-yet-acked row, submittedAtMs
 *  null) so the fix that closed the invisible-window finding is
 *  golden-covered, not just test-covered. */
@PreviewTest
@Preview(
    name = "AcoustIdSubmission — Submitted Tab — Phone Portrait 411×891",
    widthDp = 411, heightDp = 891,
)
@Composable
private fun AcoustIdSubmissionSubmittedTabPreview() =
    AcoustIdSubmissionFixture(411, 891, userKeyPresent = true, selectedTab = AcoustIdSubmissionTab.SUBMITTED, submittedRows = submittedTabFixtureRows())

/** Compact-width bucket (~340dp) — Geometricus P2, no prior Compact/Regular
 *  golden existed for this screen's Submitted tab. */
@PreviewTest
@Preview(
    name = "AcoustIdSubmission — Submitted Tab — Compact 340×740",
    widthDp = 340, heightDp = 740,
)
@Composable
private fun AcoustIdSubmissionSubmittedTabCompactPreview() =
    AcoustIdSubmissionFixture(340, 740, userKeyPresent = true, selectedTab = AcoustIdSubmissionTab.SUBMITTED, submittedRows = submittedTabFixtureRows())

/** Regular-width bucket (~390dp) — Geometricus P2, see
 *  [AcoustIdSubmissionSubmittedTabCompactPreview]'s own KDoc. */
@PreviewTest
@Preview(
    name = "AcoustIdSubmission — Submitted Tab — Regular 390×844",
    widthDp = 390, heightDp = 844,
)
@Composable
private fun AcoustIdSubmissionSubmittedTabRegularPreview() =
    AcoustIdSubmissionFixture(390, 844, userKeyPresent = true, selectedTab = AcoustIdSubmissionTab.SUBMITTED, submittedRows = submittedTabFixtureRows())

/** Shared fixture rows for the three Submitted-tab previews above — one row
 *  per display status: queued (RO-INV-2 AMENDED — submittedAtMs null,
 *  attestedAtMs the only timestamp), pending, imported, sent. */
private fun submittedTabFixtureRows(): List<SubmittedContributionRow> = listOf(
    SubmittedContributionRow(
        songId = 9L,
        submittedAtMs = null,
        attestedAtMs = 1_710_000_000_000L,
        submissionStatus = null,
        title = "A Just-Attested Fingerprint",
        artist = "A Waiting Artist",
        album = "A Queued Album",
    ),
    SubmittedContributionRow(
        songId = 10L,
        submittedAtMs = 1_700_000_000_000L,
        attestedAtMs = 1_699_000_000_000L,
        submissionStatus = "pending",
        title = "A Recently Offered Fingerprint",
        artist = "An Unrecognized Artist",
        album = "A Lesser-Known Album",
    ),
    SubmittedContributionRow(
        songId = 11L,
        submittedAtMs = 1_690_000_000_000L,
        attestedAtMs = 1_689_000_000_000L,
        submissionStatus = "imported",
        title = "An Accepted Contribution",
        artist = "A Second Artist",
        album = "A Second Album",
    ),
    SubmittedContributionRow(
        songId = 12L,
        submittedAtMs = 1_680_000_000_000L,
        attestedAtMs = 1_679_000_000_000L,
        submissionStatus = "sent",
        title = "",
        artist = "",
        album = "",
    ),
)

/** Empty Submitted tab — the honest "nothing contributed yet" state. */
@PreviewTest
@Preview(
    name = "AcoustIdSubmission — Submitted Tab Empty — Phone Portrait 411×891",
    widthDp = 411, heightDp = 891,
)
@Composable
private fun AcoustIdSubmissionSubmittedTabEmptyPreview() = AcoustIdSubmissionFixture(
    411, 891,
    userKeyPresent = true,
    selectedTab = AcoustIdSubmissionTab.SUBMITTED,
    submittedRows = emptyList(),
)

@Composable
private fun AcoustIdSubmissionFixture(
    widthDp: Int,
    heightDp: Int,
    userKeyPresent: Boolean,
    selectedTab: AcoustIdSubmissionTab = AcoustIdSubmissionTab.UNSUBMITTED,
    submittedRows: List<SubmittedContributionRow> = emptyList(),
) {
    val dims = VoxDimensions.from(widthDp = widthDp, heightDp = heightDp)
    val candidates = if (userKeyPresent) {
        listOf(
            SubmittableFingerprintCandidate(
                songId = 1L,
                fingerprint = "AQADtEmy",
                durationSeconds = 210,
                title = "A Song Without A Match",
                artist = "An Unrecognized Artist",
                album = "A Lesser-Known Album",
            ),
            SubmittableFingerprintCandidate(
                songId = 2L,
                fingerprint = "AQADtEmz",
                durationSeconds = 180,
                title = "",
                artist = "",
                album = "",
            ),
        )
    } else {
        emptyList()
    }
    VoxMachinaSecundusTheme {
        CompositionLocalProvider(LocalVoxDimensions provides dims) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(MatteBlack),
            ) {
                AcoustIdSubmissionScreen(
                    userKeyPresent = userKeyPresent,
                    onSaveKey = {},
                    onRemoveKey = {},
                    candidates = candidates,
                    selectedSongIds = emptySet(),
                    onToggleSelected = { _, _ -> },
                    onSelectAll = {},
                    onSelectNone = {},
                    submitState = AcoustIdSubmitUiState.Idle,
                    onConfirmSubmit = {},
                    onDismissSubmitResult = {},
                    onBack = {},
                    upstreamTogglesOn = true,
                    selectedTab = selectedTab,
                    onSelectTab = {},
                    submittedRows = submittedRows,
                )
            }
        }
    }
}
