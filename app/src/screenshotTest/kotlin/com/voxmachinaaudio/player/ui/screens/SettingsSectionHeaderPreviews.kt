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
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.android.tools.screenshot.PreviewTest
import com.voxmachinaaudio.player.ui.components.VoxScreenHeader
import com.voxmachinaaudio.player.ui.theme.MatteBlack
import com.voxmachinaaudio.player.ui.theme.VoxMachinaSecundusTheme
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions
import com.voxmachinaaudio.player.ui.util.VoxDimensions

/**
 * Screenshot-test previews for the [SettingsScreen] SectionHeader helper
 * after TM-H-010 migration to [VoxScreenHeader] (True Measure Gate 3).
 *
 * TA1 — What these previews test:
 *   The migrated SectionHeader helper: [VoxScreenHeader] wrapped in a Column with
 *   `padding(bottom = voxDims.spacerSm)` below-lux spacing per registry.H9
 *   in-screen-section-divider amendment. **All six section labels** (FIDELITY PATHS /
 *   OUTPUT AND VOLUME / LIBRARY / DISPLAY / SCROBBLING / ABOUT) × three portrait-phone screen
 *   classes (Compact 320dp / Regular 390dp / Large 430dp) = 18 previews.
 *
 *   Compact bucket uses widthDp = 320 (narrowest Compact end) for tier-escalation
 *   stringency. OUTPUT AND VOLUME is the longest label (17 chars + flanks), then FIDELITY PATHS
 *   (14; the section was PLAYBACK until 2026-11-09), then SCROBBLING (10). Whether any label reaches
 *   Tier 1 compression at the Compact bucket is what these previews witness.
 *
 * TA2 — User-observable behavior protected:
 *   - Each section header renders the canonical `+ LABEL +` glyph form with lux
 *     underline at every bucket, with no drift-era inline Text visible.
 *   - Typography applies FontWeight.SemiBold + letterSpacing 4.6.sp (Tier 0) for
 *     the six labels at every bucket where they fit at Tier 0 (OUTPUT AND VOLUME at Compact is
 *     witnessed, not assumed).
 *   - Below-lux breathing room is proportional (8/12/16dp Compact/Regular/Large)
 *     via voxDims.spacerSm — not a flat 12.dp constant. Per registry.H9 amendment
 *     2026-05-02: in-screen section dividers use spacerSm, not spacerLg.
 *   - No back glyph (Settings section headers are not navigated-to destinations;
 *     `onBack = null` yields no back arrow per registry.H8).
 *
 * TA3 — Semantics preserved:
 *   - `registry.H1` / `registry.H2` / `registry.H3` / `registry.H5` / `registry.H9`
 *     (in-screen section divider clause) canonical header form at every bucket.
 *   - TM-H-010 closed: no inline `+ $title +` Text; no hardcoded `padding(bottom=12.dp)`.
 *   - All six SettingsScreen call sites (FIDELITY PATHS / OUTPUT AND VOLUME / LIBRARY / DISPLAY /
 *     SCROBBLING / ABOUT) covered.
 *
 * Run: ./gradlew :app:updateDebugScreenshotTest
 */

// ── FIDELITY PATHS × Compact / Regular / Large ─────────────────────────────────────

@PreviewTest
@Preview(name = "Settings SectionHeader — FIDELITY PATHS — Compact 320×600", widthDp = 320, heightDp = 600)
@Composable
private fun SectionHeaderFidelityPathsCompact() {
    SectionHeaderPreviewScaffold(VoxDimensions.from(320, 600), "FIDELITY PATHS")
}

@PreviewTest
@Preview(name = "Settings SectionHeader — FIDELITY PATHS — Regular 390×844", widthDp = 390, heightDp = 844)
@Composable
private fun SectionHeaderFidelityPathsRegular() {
    SectionHeaderPreviewScaffold(VoxDimensions.from(390, 844), "FIDELITY PATHS")
}

@PreviewTest
@Preview(name = "Settings SectionHeader — FIDELITY PATHS — Large 430×932", widthDp = 430, heightDp = 932)
@Composable
private fun SectionHeaderFidelityPathsLarge() {
    SectionHeaderPreviewScaffold(VoxDimensions.from(430, 932), "FIDELITY PATHS")
}

// ── OUTPUT AND VOLUME × Compact / Regular / Large (longest label — tier-stress test) ─
// The preview names and function names below keep the word OUTPUT alone: the
// reference image file names are derived from them.

@PreviewTest
@Preview(name = "Settings SectionHeader — OUTPUT — Compact 320×600", widthDp = 320, heightDp = 600)
@Composable
private fun SectionHeaderOutputCompact() {
    SectionHeaderPreviewScaffold(VoxDimensions.from(320, 600), "OUTPUT AND VOLUME")
}

@PreviewTest
@Preview(name = "Settings SectionHeader — OUTPUT — Regular 390×844", widthDp = 390, heightDp = 844)
@Composable
private fun SectionHeaderOutputRegular() {
    SectionHeaderPreviewScaffold(VoxDimensions.from(390, 844), "OUTPUT AND VOLUME")
}

@PreviewTest
@Preview(name = "Settings SectionHeader — OUTPUT — Large 430×932", widthDp = 430, heightDp = 932)
@Composable
private fun SectionHeaderOutputLarge() {
    SectionHeaderPreviewScaffold(VoxDimensions.from(430, 932), "OUTPUT AND VOLUME")
}

// ── LIBRARY × Compact / Regular / Large ──────────────────────────────────────

@PreviewTest
@Preview(name = "Settings SectionHeader — LIBRARY — Compact 320×600", widthDp = 320, heightDp = 600)
@Composable
private fun SectionHeaderLibraryCompact() {
    SectionHeaderPreviewScaffold(VoxDimensions.from(320, 600), "LIBRARY")
}

@PreviewTest
@Preview(name = "Settings SectionHeader — LIBRARY — Regular 390×844", widthDp = 390, heightDp = 844)
@Composable
private fun SectionHeaderLibraryRegular() {
    SectionHeaderPreviewScaffold(VoxDimensions.from(390, 844), "LIBRARY")
}

@PreviewTest
@Preview(name = "Settings SectionHeader — LIBRARY — Large 430×932", widthDp = 430, heightDp = 932)
@Composable
private fun SectionHeaderLibraryLarge() {
    SectionHeaderPreviewScaffold(VoxDimensions.from(430, 932), "LIBRARY")
}

// ── DISPLAY × Compact / Regular / Large ──────────────────────────────────────

@PreviewTest
@Preview(name = "Settings SectionHeader — DISPLAY — Compact 320×600", widthDp = 320, heightDp = 600)
@Composable
private fun SectionHeaderDisplayCompact() {
    SectionHeaderPreviewScaffold(VoxDimensions.from(320, 600), "DISPLAY")
}

@PreviewTest
@Preview(name = "Settings SectionHeader — DISPLAY — Regular 390×844", widthDp = 390, heightDp = 844)
@Composable
private fun SectionHeaderDisplayRegular() {
    SectionHeaderPreviewScaffold(VoxDimensions.from(390, 844), "DISPLAY")
}

@PreviewTest
@Preview(name = "Settings SectionHeader — DISPLAY — Large 430×932", widthDp = 430, heightDp = 932)
@Composable
private fun SectionHeaderDisplayLarge() {
    SectionHeaderPreviewScaffold(VoxDimensions.from(430, 932), "DISPLAY")
}

// ── SCROBBLING × Compact / Regular / Large ───────────────────────────────────

@PreviewTest
@Preview(name = "Settings SectionHeader — SCROBBLING — Compact 320×600", widthDp = 320, heightDp = 600)
@Composable
private fun SectionHeaderScrobblingCompact() {
    SectionHeaderPreviewScaffold(VoxDimensions.from(320, 600), "SCROBBLING")
}

@PreviewTest
@Preview(name = "Settings SectionHeader — SCROBBLING — Regular 390×844", widthDp = 390, heightDp = 844)
@Composable
private fun SectionHeaderScrobblingRegular() {
    SectionHeaderPreviewScaffold(VoxDimensions.from(390, 844), "SCROBBLING")
}

@PreviewTest
@Preview(name = "Settings SectionHeader — SCROBBLING — Large 430×932", widthDp = 430, heightDp = 932)
@Composable
private fun SectionHeaderScrobblingLarge() {
    SectionHeaderPreviewScaffold(VoxDimensions.from(430, 932), "SCROBBLING")
}

// ── ABOUT × Compact / Regular / Large ────────────────────────────────────────

@PreviewTest
@Preview(name = "Settings SectionHeader — ABOUT — Compact 320×600", widthDp = 320, heightDp = 600)
@Composable
private fun SectionHeaderAboutCompact() {
    SectionHeaderPreviewScaffold(VoxDimensions.from(320, 600), "ABOUT")
}

@PreviewTest
@Preview(name = "Settings SectionHeader — ABOUT — Regular 390×844", widthDp = 390, heightDp = 844)
@Composable
private fun SectionHeaderAboutRegular() {
    SectionHeaderPreviewScaffold(VoxDimensions.from(390, 844), "ABOUT")
}

@PreviewTest
@Preview(name = "Settings SectionHeader — ABOUT — Large 430×932", widthDp = 430, heightDp = 932)
@Composable
private fun SectionHeaderAboutLarge() {
    SectionHeaderPreviewScaffold(VoxDimensions.from(430, 932), "ABOUT")
}

// ── Shared scaffold ───────────────────────────────────────────────────────────

@Composable
private fun SectionHeaderPreviewScaffold(dims: VoxDimensions, label: String) {
    VoxMachinaSecundusTheme {
        CompositionLocalProvider(LocalVoxDimensions provides dims) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .background(MatteBlack)
                    .padding(horizontal = dims.horizontalPadding, vertical = dims.spacerMd),
            ) {
                // Follows the layout of the production SectionHeader helper, with one
                // difference in sizing:
                //   here:       Column(padding(bottom = spacerSm)) { VoxScreenHeader(title) }
                //   production: Column(padding(bottom = spacerSm)) { VoxScreenHeader(title, lockAtFloor = true) }
                // This scaffold does not pass lockAtFloor = true, so these previews render
                // the header through the unlocked size ladder: at Compact the longest label
                // draws at a smaller size than its siblings. Production locks every section
                // header at the floor size, so all six draw at one size there.
                // No onBack — Settings section headers are in-screen dividers, not
                // screen roots; back affordance is absent per registry.H8 (null = omit).
                // spacerSm below-lux per registry.H9 in-screen-section-divider amendment
                // 2026-05-02 (denser context than top-of-screen headers).
                Column(modifier = Modifier.padding(bottom = dims.spacerSm)) {
                    VoxScreenHeader(title = label)
                }

                // Stub content box to visualize the below-header gap in the preview.
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(40.dp)
                        .background(androidx.compose.ui.graphics.Color(0xFF1A1A1A)),
                )
            }
        }
    }
}
