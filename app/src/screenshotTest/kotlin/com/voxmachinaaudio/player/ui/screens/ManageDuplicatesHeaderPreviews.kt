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
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.tooling.preview.Preview
import com.android.tools.screenshot.PreviewTest
import com.voxmachinaaudio.player.ui.components.VoxScreenHeader
import com.voxmachinaaudio.player.ui.theme.MatteBlack
import com.voxmachinaaudio.player.ui.theme.VoxMachinaSecundusTheme
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions
import com.voxmachinaaudio.player.ui.util.VoxDimensions

/**
 * Screenshot-test previews for the Manage Duplicates screen header after TM-H-005
 * migration to [VoxScreenHeader] (True Measure Gate 6, 2026-05-02).
 *
 * TA1 — What these previews test:
 *   The migrated Manage Duplicates header: [VoxScreenHeader] with `onBack` non-null
 *   (ManageDuplicates is a back-stack push from Settings, not a root destination).
 *   Title is "MANAGE DUPLICATES". Verifies symmetric affordance clearance (registry.H8 Gate 5
 *   correction) produces a visually centered title alongside the back glyph.
 *
 * TA2 — User-observable behavior protected:
 *   - "MANAGE DUPLICATES" renders without truncation or soft-wrap at Compact, Compact-Short,
 *     Regular, and Large portrait-phone buckets (registry.H4 no-truncation invariant).
 *   - Back glyph is present at CenterStart, Material default 48dp touch target — no
 *     `.size(32.dp)` shrinking (TM-B-003 closure).
 *   - Title is visually centered on the BoxWithConstraints (symmetric clearance — registry.H8).
 *   - Lux underline appears below the title row at every bucket (registry.H5).
 *   - No inline `InlineSubscreenHeader` definition remains in ManageDuplicatesScreen.kt
 *     (TM-H-005 closure).
 *   - `letterSpacing = 3.sp` drift typography is gone; canonical 4.6.sp / 2.sp tier
 *     applied automatically by component (registry.H3).
 *
 * TA3 — Semantics preserved:
 *   - `registry.H1` / `registry.H2` / `registry.H3` / `registry.H4` tiered fallback /
 *     `registry.H5` lux underline / `registry.H8` symmetric clearance / `registry.B2`
 *     48dp tap-target floor — all held at every bucket.
 *   - TM-H-005 and TM-B-003 closed: inline header and `.size(32.dp)` removed from
 *     ManageDuplicatesScreen.kt.
 *
 * Run: ./gradlew :app:updateDebugScreenshotTest
 */

// ── Compact 320×600 — narrowest phone, back glyph present ────────────────────

@PreviewTest
@Preview(name = "ManageDuplicates Header — Compact 320×600", widthDp = 320, heightDp = 600)
@Composable
private fun ManageDuplicatesHeaderCompact() {
    ManageDuplicatesHeaderPreviewScaffold(VoxDimensions.from(320, 600))
}

// ── Compact-Short 355×640 — S24-class portrait ────────────────────────────────

@PreviewTest
@Preview(name = "ManageDuplicates Header — Compact Short 355×640", widthDp = 355, heightDp = 640)
@Composable
private fun ManageDuplicatesHeaderCompactShort() {
    ManageDuplicatesHeaderPreviewScaffold(VoxDimensions.from(355, 640))
}

// ── Regular 390×844 ───────────────────────────────────────────────────────────

@PreviewTest
@Preview(name = "ManageDuplicates Header — Regular 390×844", widthDp = 390, heightDp = 844)
@Composable
private fun ManageDuplicatesHeaderRegular() {
    ManageDuplicatesHeaderPreviewScaffold(VoxDimensions.from(390, 844))
}

// ── Large 430×932 ─────────────────────────────────────────────────────────────

@PreviewTest
@Preview(name = "ManageDuplicates Header — Large 430×932", widthDp = 430, heightDp = 932)
@Composable
private fun ManageDuplicatesHeaderLarge() {
    ManageDuplicatesHeaderPreviewScaffold(VoxDimensions.from(430, 932))
}

// ── Shared scaffold ───────────────────────────────────────────────────────────

@Composable
private fun ManageDuplicatesHeaderPreviewScaffold(dims: VoxDimensions) {
    VoxMachinaSecundusTheme {
        CompositionLocalProvider(LocalVoxDimensions provides dims) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .background(MatteBlack)
                    .padding(horizontal = dims.horizontalPadding, vertical = dims.spacerMd),
            ) {
                // Mirrors ManageDuplicatesScreen post-Gate-6 migration.
                // onBack non-null — ManageDuplicates is a back-stack push destination.
                // Symmetric clearance: 48.dp both sides → title visually centered (registry.H8).
                VoxScreenHeader(
                    title = "MANAGE DUPLICATES",
                    onBack = {},
                )

                // registry.H9: spacerLg below screen-title header is caller's responsibility.
                Spacer(modifier = Modifier.height(dims.spacerLg))
            }
        }
    }
}
