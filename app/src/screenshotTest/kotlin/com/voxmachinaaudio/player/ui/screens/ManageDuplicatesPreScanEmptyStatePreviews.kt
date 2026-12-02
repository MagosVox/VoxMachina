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

package com.voxmachinaaudio.player.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.tooling.preview.Preview
import com.android.tools.screenshot.PreviewTest
import com.voxmachinaaudio.player.data.preferences.CanonicalPreference
import com.voxmachinaaudio.player.ui.theme.MatteBlack
import com.voxmachinaaudio.player.ui.theme.VoxMachinaSecundusTheme
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions
import com.voxmachinaaudio.player.ui.util.VoxDimensions
import com.voxmachinaaudio.player.ui.viewmodel.PlaybackViewModel

/**
 * Screenshot-test previews for the Manage Duplicates pre-Scan empty state
 * introduced by the Rite of the Restored Weed Whacker.
 *
 * TA1 — What tested:
 *   [ManageDuplicatesScreen] with `anyMembershipsExist = false` and
 *   `groups = emptyList()` — fresh-install state where Scan has never
 *   materialized memberships. Renders the pre-Scan caption
 *   "The Archives have not yet been searched for duplicates. Tap Scan to begin."
 *   in the same slot
 *   as the existing post-Scan-zero caption, with Run Deduplication
 *   visually disabled (explicit disabled colors).
 *
 * TA2 — User-observable behavior protected:
 *   - On a fresh install with no scan history, the screen presents a
 *     single calm caption (not a list of pre-Scan-derived candidates).
 *   - Scan and Reset Groupings remain enabled.
 *   - Run Deduplication is greyed (disabled FilledTonalButton with
 *     `disabledContainerColor` + `disabledContentColor`).
 *
 * TA3 — Semantics:
 *   - Display-gate signal is `anyMembershipsExist` (Scan-history
 *     signal) — NOT `groups.isEmpty()`. Pre-Scan in-memory projector
 *     candidates do not leak through.
 *   - Charter §dedup compliance: picker source-of-truth unchanged
 *     (Stirred Collation I3 preserved).
 *
 * Bucket set matches `ManageDuplicatesHeaderPreviews` reference set:
 * Compact 320×600, Compact-Short 355×640, Regular 390×844, Large 430×932.
 * No tablet.
 *
 * Run: ./gradlew :app:updateDebugScreenshotTest
 */

// ── Compact 320×600 ───────────────────────────────────────────────────────────

@PreviewTest
@Preview(
    name = "ManageDuplicates PreScan Empty — Compact 320×600",
    widthDp = 320, heightDp = 600,
)
@Composable
private fun ManageDuplicatesPreScanEmptyCompact() {
    ManageDuplicatesPreScanEmptyScaffold(VoxDimensions.from(320, 600))
}

// ── Compact-Short 355×640 ─────────────────────────────────────────────────────

@PreviewTest
@Preview(
    name = "ManageDuplicates PreScan Empty — Compact Short 355×640",
    widthDp = 355, heightDp = 640,
)
@Composable
private fun ManageDuplicatesPreScanEmptyCompactShort() {
    ManageDuplicatesPreScanEmptyScaffold(VoxDimensions.from(355, 640))
}

// ── Regular 390×844 ───────────────────────────────────────────────────────────

@PreviewTest
@Preview(
    name = "ManageDuplicates PreScan Empty — Regular 390×844",
    widthDp = 390, heightDp = 844,
)
@Composable
private fun ManageDuplicatesPreScanEmptyRegular() {
    ManageDuplicatesPreScanEmptyScaffold(VoxDimensions.from(390, 844))
}

// ── Large 430×932 ─────────────────────────────────────────────────────────────

@PreviewTest
@Preview(
    name = "ManageDuplicates PreScan Empty — Large 430×932",
    widthDp = 430, heightDp = 932,
)
@Composable
private fun ManageDuplicatesPreScanEmptyLarge() {
    ManageDuplicatesPreScanEmptyScaffold(VoxDimensions.from(430, 932))
}

// ── Disabled Run Deduplication visual — Regular 390×844 ───────────────────────
//
// Anchored reference for the disabled FilledTonalButton on MatteBlack:
// explicit `disabledContainerColor = Color(0xFF1A1A1A)` +
// `disabledContentColor = DimWhite.copy(alpha = 0.3f)`. Same pre-Scan
// scaffold as above; the relevant assertion lives in the Run
// Deduplication button visual at the action stack.

@PreviewTest
@Preview(
    name = "ManageDuplicates Disabled RunDedup — Regular 390×844",
    widthDp = 390, heightDp = 844,
)
@Composable
private fun ManageDuplicatesDisabledRunDedupRegular() {
    ManageDuplicatesPreScanEmptyScaffold(VoxDimensions.from(390, 844))
}

// ── Shared scaffold ───────────────────────────────────────────────────────────

@Composable
private fun ManageDuplicatesPreScanEmptyScaffold(dims: VoxDimensions) {
    VoxMachinaSecundusTheme {
        CompositionLocalProvider(LocalVoxDimensions provides dims) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(MatteBlack),
            ) {
                ManageDuplicatesScreen(
                    canonicalPreference = CanonicalPreference.HighestBitDepth,
                    onCanonicalPreferenceChange = {},
                    dedupState = PlaybackViewModel.RunDedupState.Idle,
                    deduplicationActive = false,
                    onScan = {},
                    onRunDeduplication = {},
                    onResetGroupings = {},
                    groups = emptyList(),
                    anyMembershipsExist = false,
                    onOverride = { _, _ -> },
                    onSplit = {},
                    onUnsplit = {},
                    onBack = {},
                )
            }
        }
    }
}
