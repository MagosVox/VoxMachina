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
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.android.tools.screenshot.PreviewTest
import com.voxmachinaaudio.player.ui.components.VoxScreenHeader
import com.voxmachinaaudio.player.ui.theme.MatteBlack
import com.voxmachinaaudio.player.ui.theme.VoxMachinaSecundusTheme
import com.voxmachinaaudio.player.ui.theme.WarmWhiteAccent
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions
import com.voxmachinaaudio.player.ui.util.VoxDimensions

/**
 * Screenshot-test previews for the AdvancedDiagnosticsScreen header zone
 * after True Measure Gate 4 slot-pattern migration (registry.H13).
 *
 * TA1 — What these previews test:
 *   The migrated header zone: [VoxScreenHeader] with `onBack` present (back glyph
 *   rendered inline at CenterStart) and export [IconButton] rendered via the canonical
 *   `trailingContent` slot (registry.H13) at CenterEnd. The outer Box overlay pattern
 *   from Gate 3 is replaced by the slot. This is the exact structure installed in
 *   [AdvancedDiagnosticsScreen] after Gate 4 migration.
 *
 * TA2 — User-observable behavior protected:
 *   - Back arrow appears at the left edge of the header, inline with the centered title,
 *     at all portrait-phone screen classes (Compact / Compact-Short / Regular / Large).
 *   - Export (Share) icon appears at the right edge of the header at all buckets.
 *   - Title "+ ADVANCED DIAGNOSTICS +" renders without truncation or soft-wrap; Tier 1
 *     compression (2.sp letterSpacing) is expected on Compact where the full 4.6.sp
 *     width exceeds available width.
 *   - Both IconButtons present a 48dp minimum touch target (no .size() override).
 *   - Lux underline appears below the title row at all buckets (rendered by VoxScreenHeader).
 *   - Content below the header (stub box) begins after voxDims.spacerLg breathing room.
 *   - Asymmetric clearance math: 48dp start (back) + 48dp end (trailing export slot).
 *
 * TA3 — Semantics preserved:
 *   - `registry.H1` / `registry.H2` / `registry.H3` / `registry.H4` / `registry.H5` /
 *     `registry.H8` / `registry.H9` / `registry.H13` canonical header form at every bucket.
 *   - `registry.B2` + Geometric Canon II.5 touch-target floor (≥48dp) on both buttons.
 *   - Gate 3 outer Box overlay pattern removed; `trailingContent` slot is the canonical form.
 *   - TM-H-004 / TM-B-001 / TM-B-002 closed; Gate 4 retroactive: AdvDiag caller-overlay
 *     migrated to slot per registry.H13 (Regent ruling 2026-05-02).
 *
 * Screen classes: Compact 320×600, Compact-Short 320×600, Regular 390×844, Large 430×932.
 * Run: ./gradlew :app:updateDebugScreenshotTest
 */

// ── Compact 320×600 ───────────────────────────────────────────────────────────

@PreviewTest
@Preview(name = "AdvDiag Header — Compact 320×600", widthDp = 320, heightDp = 600)
@Composable
private fun AdvDiagHeaderCompact() {
    DiagHeaderPreviewScaffold(VoxDimensions.from(320, 600), widthDp = 320)
}

// ── Compact-Short 320×600 (identical bucket/dims, confirms no height regression) ──

@PreviewTest
@Preview(name = "AdvDiag Header — Compact-Short 320×600", widthDp = 320, heightDp = 600)
@Composable
private fun AdvDiagHeaderCompactShort() {
    DiagHeaderPreviewScaffold(VoxDimensions.from(320, 600), widthDp = 320)
}

// ── Regular 390×844 ───────────────────────────────────────────────────────────

@PreviewTest
@Preview(name = "AdvDiag Header — Regular 390×844", widthDp = 390, heightDp = 844)
@Composable
private fun AdvDiagHeaderRegular() {
    DiagHeaderPreviewScaffold(VoxDimensions.from(390, 844), widthDp = 390)
}

// ── Large 430×932 ─────────────────────────────────────────────────────────────

@PreviewTest
@Preview(name = "AdvDiag Header — Large 430×932", widthDp = 430, heightDp = 932)
@Composable
private fun AdvDiagHeaderLarge() {
    DiagHeaderPreviewScaffold(VoxDimensions.from(430, 932), widthDp = 430)
}

// ── Shared scaffold ───────────────────────────────────────────────────────────

@Composable
private fun DiagHeaderPreviewScaffold(dims: VoxDimensions, widthDp: Int) {
    VoxMachinaSecundusTheme {
        CompositionLocalProvider(LocalVoxDimensions provides dims) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .background(MatteBlack)
                    .padding(horizontal = dims.horizontalPadding, vertical = 16.dp),
            ) {
                // ── Header zone — mirrors AdvancedDiagnosticsScreen post-Gate-4 ──
                // VoxScreenHeader owns back glyph (registry.H8), lux underline (registry.H5),
                // and export via trailingContent slot (registry.H13). Outer Box overlay
                // pattern removed (Gate 4 migration). Asymmetric clearance: 48dp start
                // (back) + 48dp end (trailing export). No .size() on IconButton — 48dp floor.
                VoxScreenHeader(
                    title = "ADVANCED DIAGNOSTICS",
                    onBack = {},
                    trailingContent = {
                        IconButton(onClick = {}) {
                            Icon(
                                Icons.Filled.Share,
                                contentDescription = "Export",
                                tint = WarmWhiteAccent,
                            )
                        }
                    },
                )

                // registry.H9: below-lux spacer — caller's responsibility.
                Spacer(modifier = Modifier.height(dims.spacerLg))

                // Stub first-row content to verify layout gap is correct.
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
