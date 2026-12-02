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
 * Screenshot-test previews for the [LicensesScreen] header zone
 * after TM-H-NEW-001 migration to [VoxScreenHeader] (True Measure Gate 3).
 *
 * TA1 — What these previews test:
 *   The migrated Licenses header: [VoxScreenHeader] with `onBack` present and a
 *   fixed long label "LICENSES AND ATTRIBUTIONS". This label is longer than the
 *   typical screen title and is expected to reach Tier 1 (2.sp letterSpacing) on
 *   Compact, where the full 4.6.sp rendering overflows the available width.
 *
 * TA2 — User-observable behavior protected:
 *   - "LICENSES AND ATTRIBUTIONS" renders without truncation or soft-wrap at all
 *     three portrait-phone screen classes. Tier 1 compression (2.sp) is applied
 *     automatically on Compact; Tier 0 renders on Regular/Large.
 *   - Back arrow appears inline with the title at CenterStart at every bucket
 *     (registry.H8 in-line discipline — standalone back Row removed).
 *   - No raw `letterSpacing = 2.sp` inline Text visible; drift-era Row header gone.
 *   - Lux underline appears below the title row at every bucket.
 *   - Content begins after voxDims.spacerLg gap (registry.H9 caller responsibility).
 *
 * TA3 — Semantics preserved:
 *   - `registry.H1` / `registry.H2` / `registry.H3` / `registry.H4` (auto-tier) /
 *     `registry.H5` / `registry.H8` / `registry.H9` canonical form at every bucket.
 *   - TM-H-NEW-001 closed: back glyph moves into component; no standalone back Row;
 *     no drift `letterSpacing = 2.sp` inline Text.
 *   - Tier 1 escalation on Compact for "LICENSES AND ATTRIBUTIONS" is expected and
 *     acceptable per registry.H4-audit (long fixed label, advisory flagged, accepted).
 *
 * Run: ./gradlew :app:updateDebugScreenshotTest
 */

// ── Compact 320×600 — Tier 1 escalation expected (narrowest Compact end) ─────

@PreviewTest
@Preview(name = "Licenses Header — Compact 320×600", widthDp = 320, heightDp = 600)
@Composable
private fun LicensesHeaderCompact() {
    LicensesHeaderPreviewScaffold(VoxDimensions.from(320, 600))
}

// ── Regular 390×844 ───────────────────────────────────────────────────────────

@PreviewTest
@Preview(name = "Licenses Header — Regular 390×844", widthDp = 390, heightDp = 844)
@Composable
private fun LicensesHeaderRegular() {
    LicensesHeaderPreviewScaffold(VoxDimensions.from(390, 844))
}

// ── Large 430×932 ─────────────────────────────────────────────────────────────

@PreviewTest
@Preview(name = "Licenses Header — Large 430×932", widthDp = 430, heightDp = 932)
@Composable
private fun LicensesHeaderLarge() {
    LicensesHeaderPreviewScaffold(VoxDimensions.from(430, 932))
}

// ── Shared scaffold ───────────────────────────────────────────────────────────

@Composable
private fun LicensesHeaderPreviewScaffold(dims: VoxDimensions) {
    VoxMachinaSecundusTheme {
        CompositionLocalProvider(LocalVoxDimensions provides dims) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .background(MatteBlack)
                    .padding(horizontal = dims.horizontalPadding, vertical = dims.spacerMd),
            ) {
                // Mirrors LicensesScreen post-Gate-3 migration.
                // onBack is non-null → back glyph rendered inline per registry.H8.
                // registry.H9: spacerLg below is caller responsibility.
                VoxScreenHeader(
                    title = "LICENSES AND ATTRIBUTIONS",
                    onBack = {},
                )

                Spacer(modifier = Modifier.height(dims.spacerLg))

                // Stub content box to show layout gap after header.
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
