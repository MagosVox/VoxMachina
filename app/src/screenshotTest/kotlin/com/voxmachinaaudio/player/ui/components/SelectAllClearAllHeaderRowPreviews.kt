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

package com.voxmachinaaudio.player.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.tooling.preview.Preview
import com.android.tools.screenshot.PreviewTest
import com.voxmachinaaudio.player.ui.theme.MatteBlack
import com.voxmachinaaudio.player.ui.theme.VoxMachinaSecundusTheme
import com.voxmachinaaudio.player.ui.util.LocalReduceMotion
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions
import com.voxmachinaaudio.player.ui.util.VoxDimensions

/**
 * Screenshot-test preview for [SelectAllClearAllHeaderRow] — Rite of the
 * Ready Hand, Gate 1 (RH-1..RH-4) re-verify fixup (Geometricus [P1]/[P2]).
 *
 * Locks the cell the re-verify defect lived at: the Regular-bucket floor
 * (360dp, content ~312dp after the row's own padding). It was first locked at
 * OS font scale 2.0; font scale is pinned to 1.0 since 2026-09-29 (registry.L8)
 * and the cell now renders at 1.0. Pre-fixup, a decorative `Spacer(weight(1f))` competed
 * with the "Select all" label for the row's slack, so the fixed-size master
 * [VoxCheckbox] (alignment-load-bearing — it must land in the exact column
 * every [EnrichmentFieldComparisonRow] beneath it renders its own toggle in)
 * could be starved/clipped past the row's trailing edge. This preview locks
 * the corrected shape: the label is the row's SOLE `weight(1f)` element and
 * ellipsizes under pressure; the checkbox and "Clear all" button are always
 * fully sized and on-row.
 *
 * A coverage/regression lock, not a formal calibration gate.
 *
 * Run: ./gradlew :app:updateDebugScreenshotTest
 */

@PreviewTest
@Preview(name = "SelectAllClearAllHeaderRow — Regular floor 360dp (regression lock)", widthDp = 360, heightDp = 200)
@Composable
private fun SelectAllClearAllHeaderRowRegularFloorPreview() {
    SelectAllClearAllHeaderRowPreviewScaffold {
        SelectAllClearAllHeaderRow(
            allSelected = false,
            onSelectAll = {},
            onClearAll = {},
        )
    }
}

@Composable
private fun SelectAllClearAllHeaderRowPreviewScaffold(
    content: @Composable () -> Unit,
) {
    val dims = VoxDimensions.from(360, 800)
    VoxMachinaSecundusTheme {
        CompositionLocalProvider(
            LocalVoxDimensions provides dims,
            LocalReduceMotion provides false,
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(MatteBlack)
                    .padding(dims.spacerMd),
            ) {
                content()
            }
        }
    }
}
