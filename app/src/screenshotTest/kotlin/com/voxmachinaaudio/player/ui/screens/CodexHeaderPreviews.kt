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
import androidx.compose.ui.Alignment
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
 * Screenshot-test previews for [CodexScreen] header migration (TM-H-003).
 *
 * Verifies [VoxScreenHeader] floating posture with [onBack] at all three canonical
 * screen-class buckets, and includes a synthetic long-title case to confirm
 * Tier escalation fires correctly at the padded width.
 *
 * TA1 (what tested): VoxScreenHeader renders with `floating = true` and `onBack != null`
 *   at Compact 320×600, Regular 390×844, and Large 430×932. Long-title synthetic case
 *   verifies Tier 1 / Tier 2 escalation within the affordance-cleared width.
 *
 * TA2 (user-observable): The Codex screen title `+ CODEX MACHINA +` renders with a
 *   back arrow inline at every phone screen size. No title text overlaps the back glyph.
 *   On small Compact screens, a long synthetic title compresses or marquees without
 *   overlapping the affordance.
 *
 * TA3 (semantics): Preserves `registry.H3` typography, `registry.H5` lux underline,
 *   `registry.H7` floating posture (component is layout-pure), and `registry.H8`
 *   affordance-clearance (48.dp symmetric padding when `onBack != null`).
 */

// ── Compact 320×600 — minimum supported portrait bucket ───────────────────────

@PreviewTest
@Preview(name = "CodexHeader — Compact 320×600", widthDp = 320, heightDp = 600)
@Composable
private fun CodexHeaderCompact() {
    CodexHeaderScaffold(VoxDimensions.from(320, 600), widthDp = 320)
}

// ── Regular 390×844 ───────────────────────────────────────────────────────────

@PreviewTest
@Preview(name = "CodexHeader — Regular 390×844", widthDp = 390, heightDp = 844)
@Composable
private fun CodexHeaderRegular() {
    CodexHeaderScaffold(VoxDimensions.from(390, 844), widthDp = 390)
}

// ── Large 430×932 ─────────────────────────────────────────────────────────────

@PreviewTest
@Preview(name = "CodexHeader — Large 430×932", widthDp = 430, heightDp = 932)
@Composable
private fun CodexHeaderLarge() {
    CodexHeaderScaffold(VoxDimensions.from(430, 932), widthDp = 430)
}

// ── Long synthetic title: verifies Tier escalation at padded width ────────────
// "CODEX MACHINA EXTENDED EDITION" is synthetic — verifies the affordance-clearance
// math causes tier escalation relative to the full-row measurement.

@PreviewTest
@Preview(name = "CodexHeader — LongTitle — Compact 320×600", widthDp = 320, heightDp = 600)
@Composable
private fun CodexHeaderLongTitleCompact() {
    CodexHeaderScaffold(
        dims = VoxDimensions.from(320, 600),
        widthDp = 320,
        title = "CODEX MACHINA EXTENDED EDITION",
    )
}

@PreviewTest
@Preview(name = "CodexHeader — LongTitle — Regular 390×844", widthDp = 390, heightDp = 844)
@Composable
private fun CodexHeaderLongTitleRegular() {
    CodexHeaderScaffold(
        dims = VoxDimensions.from(390, 844),
        widthDp = 390,
        title = "CODEX MACHINA EXTENDED EDITION",
    )
}

// ── Shared scaffold ───────────────────────────────────────────────────────────

@Composable
private fun CodexHeaderScaffold(
    dims: VoxDimensions,
    widthDp: Int,
    title: String = "CODEX MACHINA",
) {
    VoxMachinaSecundusTheme {
        CompositionLocalProvider(LocalVoxDimensions provides dims) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(MatteBlack),
            ) {
                // Simulated scrollable content beneath floating header
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(200.dp)
                        .background(androidx.compose.ui.graphics.Color(0xFF1C1C1C)),
                )
                // Floating header at top — floating = true, positional mounting caller-side
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .align(Alignment.TopCenter)
                        .padding(horizontal = dims.horizontalPadding),
                ) {
                    VoxScreenHeader(
                        title = title,
                        floating = true,
                        onBack = {},
                    )
                    Spacer(modifier = Modifier.height(dims.spacerMd))
                }
            }
        }
    }
}
