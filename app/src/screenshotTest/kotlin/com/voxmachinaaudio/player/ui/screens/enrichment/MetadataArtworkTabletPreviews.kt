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
import com.voxmachinaaudio.player.ui.theme.MatteBlack
import com.voxmachinaaudio.player.ui.theme.VoxMachinaSecundusTheme
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions
import com.voxmachinaaudio.player.ui.util.VoxDimensions

/**
 * Wide-canvas goldens for [MetadataArtworkScreen] — the enrichment source
 * HUB. This settings prose+nav page wraps in
 * [com.voxmachinaaudio.player.ui.layout.ReadingColumnHost] exactly like its
 * sibling `LoudnessManagementScreen`; these fixtures pin that the reading-column
 * cap holds at both the flagship-tablet and foldable-unfolded postures.
 *
 * **Rite of the Concordant Ledger, Gate 2 ("hub refactor") — STALE goldens,
 * fixture updated to compile, PNGs NOT regenerated.** `memory/proposed/
 * campaign_rite_of_the_concordant_ledger.md` §6 G2. [MetadataArtworkScreen]'s
 * own content changed substantially (two source-option rows + Recent Updates,
 * no longer the AcoustID consent toggles directly) — the two existing golden
 * PNGs under this file's own reference directory now mismatch and MUST be
 * regenerated (`./gradlew :app:updateDebugScreenshotTest`) once the Veritas
 * UI audit (Geometricus/Linguistica/Ergonomicus) confirms the new hub's
 * visual shape; not run here per this project's own "no commits until the
 * Regent confirms the visual" standing discipline. The pre-G2 toggle-page
 * coverage this fixture used to pin now lives on
 * [AcoustIdSettingsScreen][com.voxmachinaaudio.player.ui.screens.enrichment.AcoustIdSettingsScreen]
 * (uncovered by a screenshot fixture as of this gate — flagged as a carry).
 *
 * Run: ./gradlew :app:updateDebugScreenshotTest
 */

@PreviewTest
@Preview(
    name = "MetadataArtwork — Tablet Landscape 1280×800",
    widthDp = 1280, heightDp = 800,
)
@Composable
private fun MetadataArtworkTabletLandscape() = MetadataArtworkFixture(1280, 800)

@PreviewTest
@Preview(
    name = "MetadataArtwork — Foldable Unfolded 840×740",
    widthDp = 840, heightDp = 740,
)
@Composable
private fun MetadataArtworkFoldableUnfolded() = MetadataArtworkFixture(840, 740)

@Composable
private fun MetadataArtworkFixture(widthDp: Int, heightDp: Int) {
    val dims = VoxDimensions.from(widthDp = widthDp, heightDp = heightDp)
    VoxMachinaSecundusTheme {
        CompositionLocalProvider(LocalVoxDimensions provides dims) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(MatteBlack),
            ) {
                MetadataArtworkScreen(
                    onAcoustIdTap = {},
                    onDiscogsTap = {},
                    onRecentUpdatesTap = {},
                    onBack = {},
                )
            }
        }
    }
}
