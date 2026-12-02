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

package com.voxmachinaaudio.player.ui.screens.sanctum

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
 * Screenshot-test previews for [ChapterCodexAeterna].
 *
 * The proof-artifact for the Rite of the Stated Disciplines Phase 1 — Logis
 * post-audit required a path-level render artifact for the full composable
 * chain (chapter wrapper -> header -> intro -> 16 entries -> separator ->
 * closing line). The other Sanctum chapters use the `previewMode` +
 * `FakeSanctumData` flag pattern, but this chapter has no ViewModel state,
 * so the standard @Preview path is the correct fit.
 *
 * Screen classes covered:
 *  - Compact (355x740): the dense-stack worst case for the 16-block scroll.
 *  - Regular (390x844): the comfortable mid-bucket.
 *  - Large/TC44Grip portrait (840x1280): the Regent's canonical tablet
 *    visual surface. Magos Geometricus's Phase 1 audit flagged
 *    wall-of-text-density on this bucket — the column-cap fix is verified
 *    here.
 *
 * Run:
 *   ./gradlew updateDebugScreenshotTest
 *
 * Output:
 *   app/build/outputs/screenshotTest-results/preview/debug/rendered/
 */
@PreviewTest
@Preview(name = "Codex Aeterna — Compact 355x740", widthDp = 355, heightDp = 740)
@Composable
private fun ChapterCodexAeternaCompactPreview() {
    PreviewHost(widthDp = 355, heightDp = 740) {
        ChapterCodexAeterna(modifier = Modifier.fillMaxSize())
    }
}

@PreviewTest
@Preview(name = "Codex Aeterna — Regular 390x844", widthDp = 390, heightDp = 844)
@Composable
private fun ChapterCodexAeternaRegularPreview() {
    PreviewHost(widthDp = 390, heightDp = 844) {
        ChapterCodexAeterna(modifier = Modifier.fillMaxSize())
    }
}

@PreviewTest
@Preview(name = "Codex Aeterna — TC44Grip Portrait 840x1280", widthDp = 840, heightDp = 1280)
@Composable
private fun ChapterCodexAeternaTc44GripPortraitPreview() {
    PreviewHost(widthDp = 840, heightDp = 1280) {
        ChapterCodexAeterna(modifier = Modifier.fillMaxSize())
    }
}

/**
 * Provides the theme + VoxDimensions composition locals required by the
 * chapter composable. Without this wrapper, `LocalVoxDimensions.current`
 * would resolve to default and the render would not match in-app shape.
 */
@Composable
private fun PreviewHost(widthDp: Int, heightDp: Int, content: @Composable () -> Unit) {
    VoxMachinaSecundusTheme {
        CompositionLocalProvider(LocalVoxDimensions provides VoxDimensions.from(widthDp, heightDp)) {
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
