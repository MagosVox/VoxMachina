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
import com.voxmachinaaudio.player.data.loudness.LoudnessCoverageWitness
import com.voxmachinaaudio.player.ui.theme.MatteBlack
import com.voxmachinaaudio.player.ui.theme.VoxMachinaSecundusTheme
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions
import com.voxmachinaaudio.player.ui.util.VoxDimensions

/**
 * Tablet-landscape golden for [LoudnessManagementScreen] — the wide-canvas
 * witness the Veritas Geometricus pass (2026-08-06) asked for after the
 * loudness cluster split into its own subpage. Its purpose is to pin the
 * [com.voxmachinaaudio.player.ui.layout.ReadingColumnHost] cap: on a
 * 1280dp canvas the toggle rows and progress bar must sit inside the reading
 * column, NOT stretch edge-to-edge (the regression the P1 flagged before the
 * wrap was added). Mirrors [LibraryManagementTabletPreviews]'s own fixture
 * shape exactly.
 *
 * Run: ./gradlew :app:updateDebugScreenshotTest
 */

@PreviewTest
@Preview(
    name = "LoudnessManagement — Tablet Landscape 1280×800",
    widthDp = 1280, heightDp = 800,
)
@Composable
private fun LoudnessManagementTabletLandscape() = LoudnessManagementFixture(1280, 800)

/**
 * Foldable-unfolded (near-square) posture — the 840dp XXLarge floor
 * ([com.voxmachinaaudio.player.ui.layout.TwoPaneHost]'s own canonical
 * foldable/tablet-portrait decision width). Just above the 640dp reading-column
 * cap, so this golden pins that [ReadingColumnHost] centres and caps the line
 * measure here too — the posture between phone-portrait and flagship tablet.
 */
@PreviewTest
@Preview(
    name = "LoudnessManagement — Foldable Unfolded 840×740",
    widthDp = 840, heightDp = 740,
)
@Composable
private fun LoudnessManagementFoldableUnfolded() = LoudnessManagementFixture(840, 740)

@Composable
private fun LoudnessManagementFixture(widthDp: Int, heightDp: Int) {
    val dims = VoxDimensions.from(widthDp = widthDp, heightDp = heightDp)
    VoxMachinaSecundusTheme {
        CompositionLocalProvider(LocalVoxDimensions provides dims) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(MatteBlack),
            ) {
                LoudnessManagementScreen(
                    onBack = {},
                    acquisitionEnabled = true,
                    onAcquisitionEnabledChanged = {},
                    consentAcknowledged = true,
                    onConsentAccept = {},
                    coverageSnapshot = LoudnessCoverageWitness.Snapshot(
                        totalTracks = 1150,
                        measuredTracks = 1047,
                        unreadableTracks = 3,
                    ),
                    // Null hides the animated measuring sigil — a static golden
                    // must not depend on the cog/dots ticker's frame.
                    acquisitionStatus = null,
                    fullSpeedEnabled = false,
                    onFullSpeedEnabledChanged = {},
                    onBackupTap = {},
                    onRestoreTap = {},
                    onExportMeasurementsTap = {},
                )
            }
        }
    }
}
