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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.android.tools.screenshot.PreviewTest
import com.voxmachinaaudio.player.ui.components.VoxScreenHeader
import com.voxmachinaaudio.player.ui.theme.MatteBlack
import com.voxmachinaaudio.player.ui.theme.VoxMachinaSecundusTheme
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions
import com.voxmachinaaudio.player.ui.util.VoxDimensions

/**
 * Screenshot-test previews for the [DspScreen] header zone after TM-H-002 migration
 * to [VoxScreenHeader] (True Measure Gate 5).
 *
 * TA1 — What these previews test:
 *   The migrated DSP header: [VoxScreenHeader] with no `onBack` (DSP is a bottom-nav
 *   destination, not a back-stack push) and the fixed title "DIGITAL SIGNAL PROCESSING".
 *   This is the longest fixed title in the app. On Compact at base font scale it reaches
 *   Tier 1 (2.sp letterSpacing); at scale ≥1.5 it escalates to Tier 2 (marquee) — accepted
 *   per Regent ruling 2026-05-02.
 *
 * TA2 — User-observable behavior protected:
 *   - "DIGITAL SIGNAL PROCESSING" renders without truncation or soft-wrap at Compact, Regular,
 *     and Large portrait-phone buckets (registry.H4 no-truncation invariant).
 *   - No back button is present — DSP is a root tab destination (registry.H8: omitted when
 *     `onBack == null`).
 *   - No inline `+ DIGITAL SIGNAL PROCESSING +` Text remains in DspScreen.kt; the
 *     VoxScreenHeader component provides the canonical form.
 *   - Lux underline appears below the title row at every bucket (registry.H5).
 *   - Tier 1 on Compact is expected and acceptable; Tier 2 marquee on Compact at font scale
 *     ≥1.5 is accepted per Regent ruling (registry.H4-audit advisory, not a finding).
 *
 * TA3 — Semantics preserved:
 *   - `registry.H1` / `registry.H2` / `registry.H3` / `registry.H4` (auto-tier) /
 *     `registry.H5` canonical form at every bucket.
 *   - TM-H-002 closed: inline column header replaced by component; `+ TEXT +` reinvention
 *     removed from DspScreen.kt.
 *
 * Run: ./gradlew :app:updateDebugScreenshotTest
 */

// ── Compact 320×600 — Tier 1 or Tier 2 expected for this long title ──────────

@PreviewTest
@Preview(name = "DSP Header — Compact 320×600", widthDp = 320, heightDp = 600)
@Composable
private fun DspHeaderCompact() {
    DspHeaderPreviewScaffold(VoxDimensions.from(320, 600))
}

// ── Regular 390×844 ───────────────────────────────────────────────────────────

@PreviewTest
@Preview(name = "DSP Header — Regular 390×844", widthDp = 390, heightDp = 844)
@Composable
private fun DspHeaderRegular() {
    DspHeaderPreviewScaffold(VoxDimensions.from(390, 844))
}

// ── Large 430×932 ─────────────────────────────────────────────────────────────

@PreviewTest
@Preview(name = "DSP Header — Large 430×932", widthDp = 430, heightDp = 932)
@Composable
private fun DspHeaderLarge() {
    DspHeaderPreviewScaffold(VoxDimensions.from(430, 932))
}

// ── Shared scaffold ───────────────────────────────────────────────────────────

@Composable
private fun DspHeaderPreviewScaffold(dims: VoxDimensions) {
    VoxMachinaSecundusTheme {
        CompositionLocalProvider(LocalVoxDimensions provides dims) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .background(MatteBlack)
                    .padding(horizontal = dims.horizontalPadding, vertical = dims.spacerMd),
            ) {
                // Mirrors DspScreen post-Gate-5 migration.
                // No onBack — DSP is a bottom-nav tab destination (root destination pattern).
                // registry.H9: caller owns below-underline spacing; DspScreen tightened this
                // title→nav gap to spacerXs (Regent ruling 2026-07-05) — kept in parity here.
                VoxScreenHeader(title = "DIGITAL SIGNAL PROCESSING")

                Spacer(modifier = Modifier.height(dims.spacerXs))

                // Stub tab strip
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(40.dp)
                        .background(Color(0xFF1A1A1A)),
                )
            }
        }
    }
}
