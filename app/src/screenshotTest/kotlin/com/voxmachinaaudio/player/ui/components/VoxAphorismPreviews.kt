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
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.android.tools.screenshot.PreviewTest
import com.voxmachinaaudio.player.ui.theme.MatteBlack
import com.voxmachinaaudio.player.ui.theme.VoxMachinaSecundusTheme
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions
import com.voxmachinaaudio.player.ui.util.VoxDimensions

/**
 * Screenshot-test previews for [VoxAphorism].
 *
 * Covers the required boundary matrix per `registry.A1`–`registry.A4`:
 *  - Short text: verifies glyph form `+ +  $text  + +` with double-+ flanking
 *    and two-space inner gap on each side.
 *  - Long text: verifies single-line fit via auto-shrink — no wrap; clips only
 *    if the floor cannot satisfy.
 *  - All three screen classes: Compact / Regular / Large.
 *
 * What to verify (visual audit by Magos Geometricus):
 *  - Glyph form is `+ +  $text  + +` (doubled `+`, two-space inner gap per `registry.A2`).
 *  - Typography: `bodyMedium`, center-aligned, `DimWhite @ alpha 0.5f` per `registry.A3`.
 *  - No shadow, no letterSpacing override.
 *  - Long text renders on ONE line, auto-shrunk to fit (floor at 0.55× bodyMedium).
 *    No wrap, no broken `+ +` fragment beneath the prose.
 *
 * Run:
 *   ./gradlew updateDebugScreenshotTest
 */

// ── Short text — Compact ───────────────────────────────────────────────────────

@PreviewTest
@Preview(name = "VoxAphorism — Short — Compact 355×740", widthDp = 355, heightDp = 740)
@Composable
private fun AphorismShortCompact() {
    AphorismPreviewScaffold(
        dims = VoxDimensions.from(355, 740),
        text = "the machine awaits your input",
    )
}

// ── Short text — Compact-Short ────────────────────────────────────────────────

@PreviewTest
@Preview(name = "VoxAphorism — Short — Compact Short 355×640", widthDp = 355, heightDp = 640)
@Composable
private fun AphorismShortCompactShort() {
    AphorismPreviewScaffold(
        dims = VoxDimensions.from(355, 640),
        text = "the machine awaits your input",
    )
}

// ── Short text — Regular ──────────────────────────────────────────────────────

@PreviewTest
@Preview(name = "VoxAphorism — Short — Regular 390×844", widthDp = 390, heightDp = 844)
@Composable
private fun AphorismShortRegular() {
    AphorismPreviewScaffold(
        dims = VoxDimensions.from(390, 844),
        text = "the machine awaits your input",
    )
}

// ── Short text — Large ────────────────────────────────────────────────────────

@PreviewTest
@Preview(name = "VoxAphorism — Short — Large 430×932", widthDp = 430, heightDp = 932)
@Composable
private fun AphorismShortLarge() {
    AphorismPreviewScaffold(
        dims = VoxDimensions.from(430, 932),
        text = "the machine awaits your input",
    )
}

// ── Long text — Compact (stress-tests single-line fit; auto-shrink to floor) ──

@PreviewTest
@Preview(name = "VoxAphorism — Long — Compact 355×740", widthDp = 355, heightDp = 740)
@Composable
private fun AphorismLongCompact() {
    AphorismPreviewScaffold(
        dims = VoxDimensions.from(355, 740),
        text = "truth is measured at the wire, and what cannot be verified is not claimed",
    )
}

// ── Long text — Regular ───────────────────────────────────────────────────────

@PreviewTest
@Preview(name = "VoxAphorism — Long — Regular 390×844", widthDp = 390, heightDp = 844)
@Composable
private fun AphorismLongRegular() {
    AphorismPreviewScaffold(
        dims = VoxDimensions.from(390, 844),
        text = "truth is measured at the wire, and what cannot be verified is not claimed",
    )
}

// ── Shared scaffold ───────────────────────────────────────────────────────────

@Composable
private fun AphorismPreviewScaffold(
    dims: VoxDimensions,
    text: String,
) {
    VoxMachinaSecundusTheme {
        CompositionLocalProvider(LocalVoxDimensions provides dims) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(MatteBlack),
                contentAlignment = Alignment.Center,
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = dims.horizontalPadding),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    VoxAphorism(
                        text = text,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Spacer(modifier = Modifier.height(dims.spacerSm))
                }
            }
        }
    }
}
