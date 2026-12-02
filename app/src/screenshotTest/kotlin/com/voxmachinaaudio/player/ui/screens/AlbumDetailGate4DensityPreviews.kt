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

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.tooling.preview.Preview
import com.android.tools.screenshot.PreviewTest
import com.voxmachinaaudio.player.data.AlbumSummary
import com.voxmachinaaudio.player.data.Song
import com.voxmachinaaudio.player.ui.theme.VoxMachinaSecundusTheme
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions
import com.voxmachinaaudio.player.ui.util.VoxDimensions

/**
 * Screenshot-test preview for Twin Naves Gate 4 (S1 density refinement) — the
 * [AlbumDetailScreen] wide-pane hero-fraction/spacer-squash branch.
 *
 * TA1 (what tested): [AlbumDetailScreen] at widthDp = 716 — the Library left pane's
 *   real measured width at the flagship 1280dp/0.56 split (see AlbumDetailScreen.kt:237-254,
 *   the `isWideDetailPane` / `heroFraction` / `heroSpacerScale` site-local computation).
 *   716dp classifies [com.voxmachinaaudio.player.ui.util.VoxScreenClass.XLarge], which
 *   steps `albumDetailHeroFraction` one rung further down the Compact 0.62 / Regular 0.58 /
 *   Large 0.54 cadence (`- 0.04f`, floored at 0.30f) and tightens the hero-region spacer
 *   scale to 0.75f.
 *
 * TA2 (user-observable): in the embedded Library right-pane composition, the hero art
 *   occupies a visibly smaller fraction of the pane width than the Large-bucket phone
 *   rendering, and the spacer above the hero art is visibly tighter — so the hero + header
 *   read dense rather than sparse in the wider pane.
 *
 * AlbumDetailScreen is a fully hoisted, stateless composable (album/tracks/callbacks only,
 * no ViewModel reference) — previewable directly with fixture data, same pattern as
 * [AlbumDetailSectionRenderComposeTest]'s `makeAlbum`/`makeSong` fixtures.
 */
@PreviewTest
@Preview(name = "AlbumDetail Gate 4 — XLarge density (716×900)", widthDp = 716, heightDp = 900)
@Composable
private fun AlbumDetailGate4XLargeDensity() {
    val album = AlbumSummary(
        albumName = "Wish You Were Here",
        albumId = 1L,
        artistName = "Pink Floyd",
        albumArtUri = null,
        trackCount = 5,
        totalDurationMs = 5 * 300_000L,
    )
    val tracks = (1..5).map { n ->
        Song(
            id = n.toLong(),
            title = "Track $n",
            artist = "Pink Floyd",
            album = album.albumName,
            albumId = album.albumId,
            durationMs = 300_000L,
            uri = "content://media/external/audio/media/$n",
            albumArtUri = null,
            folderPath = "/music",
            dateAdded = 0L,
            trackNumber = n,
        )
    }
    VoxMachinaSecundusTheme {
        CompositionLocalProvider(LocalVoxDimensions provides VoxDimensions.from(716, 900)) {
            AlbumDetailScreen(
                album = album,
                tracks = tracks,
                currentPlayingUri = null,
                onTrackTap = { _, _, _ -> },
                onPlayAll = {},
                onShuffleAll = {},
                onBack = {},
            )
        }
    }
}
