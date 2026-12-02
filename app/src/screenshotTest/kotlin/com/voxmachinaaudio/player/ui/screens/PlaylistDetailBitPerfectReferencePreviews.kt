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
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.tooling.preview.Preview
import com.android.tools.screenshot.PreviewTest
import com.voxmachinaaudio.player.data.Song
import com.voxmachinaaudio.player.ui.theme.MatteBlack
import com.voxmachinaaudio.player.ui.theme.VoxMachinaSecundusTheme
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions
import com.voxmachinaaudio.player.ui.util.VoxDimensions

/**
 * The BIT-PERFECT playlist detail on the REAL [PlaylistDetailScreen] (not a scaffold), recorded on the
 * code as it stood BEFORE the Rite of the Rooted Scroll's G2 touched the screen (Rite of the Rooted Scroll,
 * G2 first act; invariant I12).
 *
 * TA1 (what tested): [PlaylistDetailScreen] is composed exactly as `PlaylistDetailRoute` composes it for
 *   `playlistId == "bit_perfect"`: `isBitPerfect = true`, `deviceInfo` = the DAC's name, `entryOrder = null`
 *   (no authored order), no rename / cleanup / remove / move callbacks, `pending = false`. Three renders:
 *   Regular 390x844 populated (six tracks carrying format tags), Regular 390x844 empty, Compact 320x600
 *   empty (the empty line wraps at 320).
 *
 * TA2 (user-observable): The BIT-PERFECT list reads as it did before the rite: an amber-tinted title, the
 *   device name under it, the track count, Play / Shuffle, the Title / Artist / Album / Folder chips (no
 *   authored-order chip), each row with its format tag; when empty, the one line "No signal achieves purity
 *   on this device." centred, with no icon and no button. These images must stay byte-identical after the
 *   rite's changes: the BIT-PERFECT screen is not allowed to move by one pixel.
 *
 * TA3 (semantics): Preserves Rooted Scroll §5.4.5 and I12 ("the BIT-PERFECT detail's rendering and
 *   behaviour are unchanged, proven against a pre-change golden"), `registry.C1` (fidelity-context surface
 *   preservation) and the Geometric Canon's "any content cut-off is a no-go" (the empty line wraps, never clips).
 */

private val bitPerfectFixture: List<Song> = (1..6).map { n ->
    Song(
        id = n.toLong(),
        title = "Movement $n",
        artist = "Jon Hopkins",
        album = "Immunity",
        albumId = 104L,
        durationMs = 187_000L + n * 41_000L,
        uri = "content://media/audio/$n",
        albumArtUri = null,
        folderPath = "/storage/emulated/0/Music/Jon Hopkins/Immunity",
        dateAdded = 1_700_000_000L + n,
        bitDepth = if (n % 2 == 0) 24 else 32,
        sampleRate = if (n % 3 == 0) 192_000 else 96_000,
        trackNumber = n,
    )
}

@Composable
private fun BitPerfectDetailReference(dims: VoxDimensions, songs: List<Song>) {
    VoxMachinaSecundusTheme {
        CompositionLocalProvider(LocalVoxDimensions provides dims) {
            Box(Modifier.fillMaxSize().background(MatteBlack)) {
                PlaylistDetailScreen(
                    playlistName = "BIT-PERFECT CAPABLE",
                    songs = songs,
                    currentPlayingUri = null,
                    isBitPerfect = true,
                    deviceInfo = "UGREEN CM720",
                    onSongTap = { _, _ -> },
                    onPlayAll = {},
                    onShuffleAll = {},
                    onBack = {},
                    entryOrder = null,
                )
            }
        }
    }
}

@PreviewTest
@Preview(name = "BitPerfectDetailRef — Populated — Regular 390×844", widthDp = 390, heightDp = 844)
@Composable
private fun BitPerfectDetailReferencePopulatedRegular() {
    BitPerfectDetailReference(VoxDimensions.from(390, 844), bitPerfectFixture)
}

@PreviewTest
@Preview(name = "BitPerfectDetailRef — Empty — Regular 390×844", widthDp = 390, heightDp = 844)
@Composable
private fun BitPerfectDetailReferenceEmptyRegular() {
    BitPerfectDetailReference(VoxDimensions.from(390, 844), emptyList())
}

@PreviewTest
@Preview(name = "BitPerfectDetailRef — Empty — Compact 320×600", widthDp = 320, heightDp = 600)
@Composable
private fun BitPerfectDetailReferenceEmptyCompact() {
    BitPerfectDetailReference(VoxDimensions.from(320, 600), emptyList())
}
