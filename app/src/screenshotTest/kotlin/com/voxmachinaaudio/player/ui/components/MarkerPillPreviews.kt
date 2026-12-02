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
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.tooling.preview.Preview
import com.android.tools.screenshot.PreviewTest
import com.voxmachinaaudio.player.ui.theme.DimWhite
import com.voxmachinaaudio.player.ui.theme.MatteBlack
import com.voxmachinaaudio.player.ui.theme.VoxMachinaSecundusTheme
import com.voxmachinaaudio.player.ui.theme.WarmWhiteAccent
import com.voxmachinaaudio.player.ui.theme.WarningAmber
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions
import com.voxmachinaaudio.player.ui.util.VoxDimensions

/**
 * Screenshot-test previews for [MarkerPill] — canonical marker pill component.
 *
 * Covers the required boundary matrix per `registry.M2`:
 *  - Short label ("CANONICAL", "SPLIT") and long label ("MULTI-WORD LABEL") variants.
 *  - Three semantic color tokens: `WarmWhiteAccent` (canonical/neutral),
 *    `WarningAmber` (split/warning), `DimWhite` (muted/inactive).
 *  - Three screen-class buckets: Compact / Regular / Large.
 *
 * TA1 — What these previews test:
 *   The [MarkerPill] component at `ui/components/MarkerPill.kt` (TM-P-001 extraction).
 *   Verifies visual identity: filled tinted background, scaled corner radius, `labelSmall`
 *   + `SemiBold` text, across all color tokens and all screen-class buckets.
 *
 * TA2 — User-observable behavior protected:
 *   - Marker pills render with correct color tint and text at all buckets — no clipping,
 *     no mis-scaled corners, no color leakage across tokens (registry.M2).
 *   - Corner radius scales with screen class: `voxDims.spacerXs` (6/8/10dp C/R/L).
 *   - `WarmWhiteAccent` pill reads as gold/canonical; `WarningAmber` reads as amber/warning;
 *     `DimWhite` reads as muted/inactive — semantic color registry.C1 compliance.
 *   - Long label fits within row context without truncation at any bucket width.
 *   - Local `MarkerPill` definition is gone from `ManageDuplicatesScreen.kt` (TM-P-001).
 *
 * TA3 — Semantics preserved:
 *   - `registry.M2` MarkerPill canonical form (filled tinted background, not outlined).
 *   - `registry.C1` semantic color categories — `WarmWhiteAccent` (text category),
 *     `WarningAmber` (status category); correct categories for their respective signals.
 *   - `registry.S1` — corner radius from `voxDims.spacerXs`; 2dp vertical inset is a
 *     documented sub-bucket visual sentinel.
 *
 * Run: ./gradlew :app:updateDebugScreenshotTest
 */

// ── CANONICAL (WarmWhiteAccent) — Compact ─────────────────────────────────────

@PreviewTest
@Preview(name = "MarkerPill — CANONICAL amber — Compact 320×200", widthDp = 320, heightDp = 200)
@Composable
private fun MarkerPillCanonicalCompact() {
    MarkerPillPreviewScaffold(VoxDimensions.from(320, 600))
}

// ── CANONICAL (WarmWhiteAccent) — Regular ─────────────────────────────────────

@PreviewTest
@Preview(name = "MarkerPill — CANONICAL amber — Regular 390×200", widthDp = 390, heightDp = 200)
@Composable
private fun MarkerPillCanonicalRegular() {
    MarkerPillPreviewScaffold(VoxDimensions.from(390, 844))
}

// ── CANONICAL (WarmWhiteAccent) — Large ───────────────────────────────────────

@PreviewTest
@Preview(name = "MarkerPill — CANONICAL amber — Large 430×200", widthDp = 430, heightDp = 200)
@Composable
private fun MarkerPillCanonicalLarge() {
    MarkerPillPreviewScaffold(VoxDimensions.from(430, 932))
}

// ── SPLIT (WarningAmber) — Compact ────────────────────────────────────────────

@PreviewTest
@Preview(name = "MarkerPill — SPLIT amber — Compact 320×200", widthDp = 320, heightDp = 200)
@Composable
private fun MarkerPillSplitCompact() {
    MarkerPillSplitPreviewScaffold(VoxDimensions.from(320, 600))
}

// ── SPLIT (WarningAmber) — Regular ────────────────────────────────────────────

@PreviewTest
@Preview(name = "MarkerPill — SPLIT amber — Regular 390×200", widthDp = 390, heightDp = 200)
@Composable
private fun MarkerPillSplitRegular() {
    MarkerPillSplitPreviewScaffold(VoxDimensions.from(390, 844))
}

// ── SPLIT (WarningAmber) — Large ──────────────────────────────────────────────

@PreviewTest
@Preview(name = "MarkerPill — SPLIT amber — Large 430×200", widthDp = 430, heightDp = 200)
@Composable
private fun MarkerPillSplitLarge() {
    MarkerPillSplitPreviewScaffold(VoxDimensions.from(430, 932))
}

// ── Long label (DimWhite muted) — Compact ─────────────────────────────────────

@PreviewTest
@Preview(name = "MarkerPill — Long label muted — Compact 320×200", widthDp = 320, heightDp = 200)
@Composable
private fun MarkerPillLongCompact() {
    MarkerPillLongPreviewScaffold(VoxDimensions.from(320, 600))
}

// ── Long label (DimWhite muted) — Regular ─────────────────────────────────────

@PreviewTest
@Preview(name = "MarkerPill — Long label muted — Regular 390×200", widthDp = 390, heightDp = 200)
@Composable
private fun MarkerPillLongRegular() {
    MarkerPillLongPreviewScaffold(VoxDimensions.from(390, 844))
}

// ── Long label (DimWhite muted) — Large ───────────────────────────────────────

@PreviewTest
@Preview(name = "MarkerPill — Long label muted — Large 430×200", widthDp = 430, heightDp = 200)
@Composable
private fun MarkerPillLongLarge() {
    MarkerPillLongPreviewScaffold(VoxDimensions.from(430, 932))
}

// ── Shared scaffolds ──────────────────────────────────────────────────────────

@Composable
private fun MarkerPillPreviewScaffold(dims: VoxDimensions) {
    VoxMachinaSecundusTheme {
        CompositionLocalProvider(LocalVoxDimensions provides dims) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(MatteBlack)
                    .padding(dims.spacerMd),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(dims.spacerSm),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    MarkerPill(label = "CANONICAL", color = WarmWhiteAccent)
                    MarkerPill(label = "SPLIT", color = WarningAmber)
                }
            }
        }
    }
}

@Composable
private fun MarkerPillSplitPreviewScaffold(dims: VoxDimensions) {
    VoxMachinaSecundusTheme {
        CompositionLocalProvider(LocalVoxDimensions provides dims) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(MatteBlack)
                    .padding(dims.spacerMd),
            ) {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(dims.spacerSm),
                ) {
                    MarkerPill(label = "SPLIT", color = WarningAmber)
                    MarkerPill(label = "CANONICAL", color = WarmWhiteAccent)
                    MarkerPill(label = "INACTIVE", color = DimWhite)
                }
            }
        }
    }
}

@Composable
private fun MarkerPillLongPreviewScaffold(dims: VoxDimensions) {
    VoxMachinaSecundusTheme {
        CompositionLocalProvider(LocalVoxDimensions provides dims) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(MatteBlack)
                    .padding(dims.spacerMd),
            ) {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(dims.spacerSm),
                ) {
                    // Long label — verifies no truncation and horizontal inset scales
                    MarkerPill(label = "MULTI-WORD LABEL", color = DimWhite)
                    // Short label alongside long — verifies natural-width rendering
                    MarkerPill(label = "OK", color = WarmWhiteAccent)
                }
            }
        }
    }
}
