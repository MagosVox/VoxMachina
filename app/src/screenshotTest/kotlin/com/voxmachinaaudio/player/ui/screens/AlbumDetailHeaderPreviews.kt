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
 * Screenshot-test previews for [AlbumDetailScreen] header migration (TM-H-011).
 *
 * Verifies [VoxScreenHeader] replaces the inline `headlineMedium` title at all three
 * canonical screen-class buckets with short, medium, and long album names.
 * `onBack != null` is always present (album detail is never a root destination).
 *
 * TA1 (what tested): VoxScreenHeader renders with `onBack != null` and album name
 *   as title at Compact 320×600, Regular 390×844, Large 430×932.
 *   Short name "OK Computer", medium name "The Wall", long name
 *   "The Definitive Collection of Works" exercise Tier 0 / Tier 1 / Tier 2 escalation.
 *
 * TA2 (user-observable): Album detail screen shows the album name at canonical
 *   typography (labelLarge + SemiBold + 4.6.sp) with a back arrow inline.
 *   Long album names compress or marquee without overlapping the back glyph.
 *   Drops the prior `headlineMedium` and `maxLines = 2` soft-wrap behaviour.
 *
 * TA3 (semantics): Preserves `registry.H3` canonical typography (migration from
 *   non-canonical `headlineMedium`), `registry.H4` tiered fallback (replaces
 *   `maxLines = 2` soft-wrap with auto-tier), `registry.H8` affordance clearance
 *   (48.dp symmetric inset when `onBack != null`), `registry.H5` lux underline.
 */

// ── Short album name: Tier 0 expected on all buckets ─────────────────────────

@PreviewTest
@Preview(name = "AlbumDetailHeader — Short — Compact 320×600", widthDp = 320, heightDp = 600)
@Composable
private fun AlbumDetailShortCompact() {
    AlbumDetailHeaderScaffold(VoxDimensions.from(320, 600), title = "OK Computer")
}

@PreviewTest
@Preview(name = "AlbumDetailHeader — Short — Regular 390×844", widthDp = 390, heightDp = 844)
@Composable
private fun AlbumDetailShortRegular() {
    AlbumDetailHeaderScaffold(VoxDimensions.from(390, 844), title = "OK Computer")
}

@PreviewTest
@Preview(name = "AlbumDetailHeader — Short — Large 430×932", widthDp = 430, heightDp = 932)
@Composable
private fun AlbumDetailShortLarge() {
    AlbumDetailHeaderScaffold(VoxDimensions.from(430, 932), title = "OK Computer")
}

// ── Medium album name: Tier 0/1 depending on bucket ──────────────────────────

@PreviewTest
@Preview(name = "AlbumDetailHeader — Medium — Compact 320×600", widthDp = 320, heightDp = 600)
@Composable
private fun AlbumDetailMediumCompact() {
    AlbumDetailHeaderScaffold(VoxDimensions.from(320, 600), title = "The Wall")
}

@PreviewTest
@Preview(name = "AlbumDetailHeader — Medium — Regular 390×844", widthDp = 390, heightDp = 844)
@Composable
private fun AlbumDetailMediumRegular() {
    AlbumDetailHeaderScaffold(VoxDimensions.from(390, 844), title = "The Wall")
}

@PreviewTest
@Preview(name = "AlbumDetailHeader — Medium — Large 430×932", widthDp = 430, heightDp = 932)
@Composable
private fun AlbumDetailMediumLarge() {
    AlbumDetailHeaderScaffold(VoxDimensions.from(430, 932), title = "The Wall")
}

// ── Long album name: affordance-clearance regression verification ─────────────

@PreviewTest
@Preview(name = "AlbumDetailHeader — Long — Compact 320×600", widthDp = 320, heightDp = 600)
@Composable
private fun AlbumDetailLongCompact() {
    AlbumDetailHeaderScaffold(
        dims = VoxDimensions.from(320, 600),
        title = "The Definitive Collection of Works",
    )
}

@PreviewTest
@Preview(name = "AlbumDetailHeader — Long — Regular 390×844", widthDp = 390, heightDp = 844)
@Composable
private fun AlbumDetailLongRegular() {
    AlbumDetailHeaderScaffold(
        dims = VoxDimensions.from(390, 844),
        title = "The Definitive Collection of Works",
    )
}

@PreviewTest
@Preview(name = "AlbumDetailHeader — Long — Large 430×932", widthDp = 430, heightDp = 932)
@Composable
private fun AlbumDetailLongLarge() {
    AlbumDetailHeaderScaffold(
        dims = VoxDimensions.from(430, 932),
        title = "The Definitive Collection of Works",
    )
}

// ── Shared scaffold ───────────────────────────────────────────────────────────

@Composable
private fun AlbumDetailHeaderScaffold(
    dims: VoxDimensions,
    title: String,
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
                    title = title,
                    onBack = {},
                )
                Spacer(modifier = Modifier.height(dims.spacerSm))
            }
        }
    }
}
