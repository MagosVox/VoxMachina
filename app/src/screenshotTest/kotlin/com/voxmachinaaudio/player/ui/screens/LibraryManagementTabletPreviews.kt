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
import com.voxmachinaaudio.player.ui.theme.MatteBlack
import com.voxmachinaaudio.player.ui.theme.VoxMachinaSecundusTheme
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions
import com.voxmachinaaudio.player.ui.util.VoxDimensions

/**
 * Twin Naves Gate 7 — R10 working-tools verification pass.
 *
 * [LibraryManagementScreen] audited CLEAN-AS-IS at 1280dp (all structural sizing
 * via [LocalVoxDimensions] tokens, no fixed-width elements, no `LocalConfiguration`
 * reads). This landscape golden is the fixture-composable witness for that finding —
 * the screen takes only primitive/callback params (no ViewModel, no StateFlow, no
 * Context), so it is the cheapest of the five R10 working-tool surfaces to witness
 * directly at tablet width.
 *
 * Run: ./gradlew :app:updateDebugScreenshotTest
 */

@PreviewTest
@Preview(
    name = "LibraryManagement — Tablet Landscape 1280×800",
    widthDp = 1280, heightDp = 800,
)
@Composable
private fun LibraryManagementTabletLandscape() {
    val dims = VoxDimensions.from(widthDp = 1280, heightDp = 800)
    VoxMachinaSecundusTheme {
        CompositionLocalProvider(LocalVoxDimensions provides dims) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(MatteBlack),
            ) {
                LibraryManagementScreen(
                    stripArticleOnArtistSort = false,
                    onStripArticleOnArtistSortChanged = {},
                    onLibraryRootsTap = {},
                    onManageDuplicatesTap = {},
                    onBack = {},
                )
            }
        }
    }
}
