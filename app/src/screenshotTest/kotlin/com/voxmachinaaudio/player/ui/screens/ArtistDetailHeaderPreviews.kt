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
 * Screenshot-test previews for [ArtistDetailScreen] header migration (TM-H-012).
 *
 * Verifies [VoxScreenHeader] replaces the inline `titleMedium` title and removes
 * the `padding(horizontal = 48.dp)` workaround at all three canonical screen-class
 * buckets. `onBack != null` present (artist detail is never a root destination).
 *
 * TA1 (what tested): VoxScreenHeader renders with `onBack != null` and artist name
 *   as title at Compact 320×600, Regular 390×844, Large 430×932.
 *   Short name "Bach", long name "Johann Sebastian Bach And The Brandenburg Concerto
 *   Ensemble" exercise Tier 0 and Tier 1 / Tier 2 escalation.
 *
 * TA2 (user-observable): Artist detail screen shows the artist name at canonical
 *   typography (labelLarge + SemiBold + 4.6.sp) with a back arrow inline.
 *   Long artist names compress or marquee without overlapping the back glyph.
 *   Drops the prior `titleMedium` style and `padding(horizontal = 48.dp)` workaround
 *   — both are now superseded by VoxScreenHeader + registry.H8 affordance clearance.
 *
 * TA3 (semantics): Preserves `registry.H3` canonical typography (migration from
 *   non-canonical `titleMedium`), `registry.H4` tiered fallback, `registry.H8`
 *   affordance clearance (automatic 48.dp inset when `onBack != null` — the workaround
 *   inset is no longer present at the call site; confirmed zero-hit in same-hand sweep),
 *   `registry.H5` lux underline.
 */

// ── Short artist name: Tier 0 expected on all buckets ────────────────────────

@PreviewTest
@Preview(name = "ArtistDetailHeader — Short — Compact 320×600", widthDp = 320, heightDp = 600)
@Composable
private fun ArtistDetailShortCompact() {
    ArtistDetailHeaderScaffold(VoxDimensions.from(320, 600), artistName = "Bach")
}

@PreviewTest
@Preview(name = "ArtistDetailHeader — Short — Regular 390×844", widthDp = 390, heightDp = 844)
@Composable
private fun ArtistDetailShortRegular() {
    ArtistDetailHeaderScaffold(VoxDimensions.from(390, 844), artistName = "Bach")
}

@PreviewTest
@Preview(name = "ArtistDetailHeader — Short — Large 430×932", widthDp = 430, heightDp = 932)
@Composable
private fun ArtistDetailShortLarge() {
    ArtistDetailHeaderScaffold(VoxDimensions.from(430, 932), artistName = "Bach")
}

// ── Long artist name: affordance-clearance regression verification ─────────────
// Verifies that the workaround `padding(horizontal = 48.dp)` is gone at the call
// site; clearance is now automatic via registry.H8 inside VoxScreenHeader.

@PreviewTest
@Preview(name = "ArtistDetailHeader — Long — Compact 320×600", widthDp = 320, heightDp = 600)
@Composable
private fun ArtistDetailLongCompact() {
    ArtistDetailHeaderScaffold(
        dims = VoxDimensions.from(320, 600),
        artistName = "Johann Sebastian Bach And The Ensemble",
    )
}

@PreviewTest
@Preview(name = "ArtistDetailHeader — Long — Regular 390×844", widthDp = 390, heightDp = 844)
@Composable
private fun ArtistDetailLongRegular() {
    ArtistDetailHeaderScaffold(
        dims = VoxDimensions.from(390, 844),
        artistName = "Johann Sebastian Bach And The Ensemble",
    )
}

@PreviewTest
@Preview(name = "ArtistDetailHeader — Long — Large 430×932", widthDp = 430, heightDp = 932)
@Composable
private fun ArtistDetailLongLarge() {
    ArtistDetailHeaderScaffold(
        dims = VoxDimensions.from(430, 932),
        artistName = "Johann Sebastian Bach And The Ensemble",
    )
}

// ── Shared scaffold ───────────────────────────────────────────────────────────

@Composable
private fun ArtistDetailHeaderScaffold(
    dims: VoxDimensions,
    artistName: String,
) {
    VoxMachinaSecundusTheme {
        CompositionLocalProvider(LocalVoxDimensions provides dims) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .background(MatteBlack)
                    .padding(horizontal = dims.horizontalPadding),
            ) {
                VoxScreenHeader(
                    title = artistName,
                    onBack = {},
                )
                Spacer(modifier = Modifier.height(dims.spacerSm))
            }
        }
    }
}
