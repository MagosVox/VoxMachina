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
 * Screenshot-test previews for [PlaylistListScreen] header migrations
 * (TM-H-007 `+ SMART +`, TM-H-008 `+ MY PLAYLISTS +`).
 *
 * Both headers are root-destination labels (no `onBack`). Verifies canonical
 * typography + lux underline at all three screen-class buckets.
 *
 * TA1 (what tested): `VoxScreenHeader(title = "SMART")` and
 *   `VoxScreenHeader(title = "MY PLAYLISTS")` render at Compact 320×600,
 *   Regular 390×844, and Large 430×932. No `onBack` → no affordance clearance.
 *
 * TA2 (user-observable): The Playlist List screen section headers `+ SMART +`
 *   and `+ MY PLAYLISTS +` display at canonical typography with lux underline at
 *   every phone screen size. Titles fit without compression on all three buckets
 *   (both are short enough for Tier 0 on all portrait-phone buckets).
 *
 * TA3 (semantics): Preserves `registry.H1` (single header form), `registry.H2`
 *   (glyph form `+ $title +`), `registry.H3` typography, `registry.H5` lux
 *   underline. No `onBack` → `registry.H8` affordance clearance is inactive;
 *   full row width is available for tier resolution.
 */

// ── SMART header ──────────────────────────────────────────────────────────────

@PreviewTest
@Preview(name = "PlaylistListHeader — SMART — Compact 320×600", widthDp = 320, heightDp = 600)
@Composable
private fun SmartHeaderCompact() {
    PlaylistListHeaderScaffold(VoxDimensions.from(320, 600), title = "SMART")
}

@PreviewTest
@Preview(name = "PlaylistListHeader — SMART — Regular 390×844", widthDp = 390, heightDp = 844)
@Composable
private fun SmartHeaderRegular() {
    PlaylistListHeaderScaffold(VoxDimensions.from(390, 844), title = "SMART")
}

@PreviewTest
@Preview(name = "PlaylistListHeader — SMART — Large 430×932", widthDp = 430, heightDp = 932)
@Composable
private fun SmartHeaderLarge() {
    PlaylistListHeaderScaffold(VoxDimensions.from(430, 932), title = "SMART")
}

// ── MY PLAYLISTS header ───────────────────────────────────────────────────────

@PreviewTest
@Preview(name = "PlaylistListHeader — MyPlaylists — Compact 320×600", widthDp = 320, heightDp = 600)
@Composable
private fun MyPlaylistsHeaderCompact() {
    PlaylistListHeaderScaffold(VoxDimensions.from(320, 600), title = "MY PLAYLISTS")
}

@PreviewTest
@Preview(name = "PlaylistListHeader — MyPlaylists — Regular 390×844", widthDp = 390, heightDp = 844)
@Composable
private fun MyPlaylistsHeaderRegular() {
    PlaylistListHeaderScaffold(VoxDimensions.from(390, 844), title = "MY PLAYLISTS")
}

@PreviewTest
@Preview(name = "PlaylistListHeader — MyPlaylists — Large 430×932", widthDp = 430, heightDp = 932)
@Composable
private fun MyPlaylistsHeaderLarge() {
    PlaylistListHeaderScaffold(VoxDimensions.from(430, 932), title = "MY PLAYLISTS")
}

// ── Shared scaffold ───────────────────────────────────────────────────────────

@Composable
private fun PlaylistListHeaderScaffold(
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
                VoxScreenHeader(title = title)
                Spacer(modifier = Modifier.height(dims.spacerSm))
            }
        }
    }
}
