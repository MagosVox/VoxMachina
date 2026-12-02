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

package com.voxmachinaaudio.player.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.android.tools.screenshot.PreviewTest
import com.voxmachinaaudio.player.data.AlbumFidelity
import com.voxmachinaaudio.player.data.AlbumFidelityClassifier
import com.voxmachinaaudio.player.data.FidelityChevron
import com.voxmachinaaudio.player.data.FidelityTier
import com.voxmachinaaudio.player.data.FidelityValue
import com.voxmachinaaudio.player.data.Song
import com.voxmachinaaudio.player.ui.theme.DimWhite
import com.voxmachinaaudio.player.ui.theme.MatteBlack
import com.voxmachinaaudio.player.ui.theme.SoftWhite
import com.voxmachinaaudio.player.ui.theme.VoxMachinaSecundusTheme
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions
import com.voxmachinaaudio.player.ui.util.VoxDimensions

/**
 * Screenshot-test previews for [FidelityStamp] — Rite of the Witnessed Shelf, Gate 2
 * (the Shelf Stamp).
 *
 * Each preview renders the stamp inside a representative browse-row shape (name/metadata
 * `Column` at `weight(1f)` ellipsizing, stamp as trailing intrinsic-width child) — the
 * real placement contract from the three render sites (`LibraryScreen.AlbumListContent`,
 * `ArtistDetailScreen.AlbumsContent` album rows, `AlbumDetailScreen` track rows via
 * [SongItem]'s `trackFidelity` param — Gate 3), not the bare component in isolation, so
 * the right-justified/intrinsic-width/truncation-safe claims are pinned against the
 * actual layout shape.
 *
 * Coverage:
 *  - All three [FidelityTier] values (color mapping).
 *  - All four [FidelityChevron] states (NONE/UP/DOWN/BOTH — glyph + muted tone).
 *  - `null` fidelity — renders nothing (row has no trailing slot at all).
 *  - Punch-list #6 degrade case: null-mime `Lossy("")` → generic "Lossy" label, not blank.
 *  - Long album name alongside the stamp — verifies the name ellipsizes while the stamp
 *    stays whole (truncation-safe claim, §Gate 2 Placement rationale).
 *
 * Run: ./gradlew :app:updateDebugScreenshotTest
 */

// ── Tier: LOSSY ─────────────────────────────────────────────────────────────────

@PreviewTest
@Preview(name = "FidelityStamp — LOSSY (MP3), no chevron", widthDp = 360, heightDp = 100)
@Composable
private fun FidelityStampLossyNoChevron() {
    FidelityStampRowScaffold(
        fidelity = AlbumFidelity(
            value = FidelityValue.Lossy(mimeType = "audio/mpeg"),
            tier = FidelityTier.LOSSY,
            chevron = FidelityChevron.NONE,
        ),
    )
}

// ── Tier: STANDARD_LOSSLESS ──────────────────────────────────────────────────────

@PreviewTest
@Preview(name = "FidelityStamp — STANDARD_LOSSLESS (16-bit · 44.1 kHz), no chevron", widthDp = 360, heightDp = 100)
@Composable
private fun FidelityStampStandardLosslessNoChevron() {
    FidelityStampRowScaffold(
        fidelity = AlbumFidelity(
            value = FidelityValue.Lossless(bitDepth = 16, sampleRateHz = 44100),
            tier = FidelityTier.STANDARD_LOSSLESS,
            chevron = FidelityChevron.NONE,
        ),
    )
}

// ── Tier: HIRES_OR_DSD (lossless hi-res) ─────────────────────────────────────────

@PreviewTest
@Preview(name = "FidelityStamp — HIRES_OR_DSD (24-bit · 96 kHz), no chevron", widthDp = 360, heightDp = 100)
@Composable
private fun FidelityStampHiResNoChevron() {
    FidelityStampRowScaffold(
        fidelity = AlbumFidelity(
            value = FidelityValue.Lossless(bitDepth = 24, sampleRateHz = 96000),
            tier = FidelityTier.HIRES_OR_DSD,
            chevron = FidelityChevron.NONE,
        ),
    )
}

// ── Tier: HIRES_OR_DSD (DSD) ──────────────────────────────────────────────────────

@PreviewTest
@Preview(name = "FidelityStamp — HIRES_OR_DSD (DSD64), no chevron", widthDp = 360, heightDp = 100)
@Composable
private fun FidelityStampDsdNoChevron() {
    FidelityStampRowScaffold(
        fidelity = AlbumFidelity(
            value = FidelityValue.Dsd(rateHz = 2_822_400),
            tier = FidelityTier.HIRES_OR_DSD,
            chevron = FidelityChevron.NONE,
        ),
    )
}

// ── Chevron: UP ──────────────────────────────────────────────────────────────────

@PreviewTest
@Preview(name = "FidelityStamp — chevron UP (bonus track higher tier)", widthDp = 360, heightDp = 100)
@Composable
private fun FidelityStampChevronUp() {
    FidelityStampRowScaffold(
        fidelity = AlbumFidelity(
            value = FidelityValue.Lossless(bitDepth = 16, sampleRateHz = 44100),
            tier = FidelityTier.STANDARD_LOSSLESS,
            chevron = FidelityChevron.UP,
        ),
    )
}

// ── Chevron: DOWN ────────────────────────────────────────────────────────────────

@PreviewTest
@Preview(name = "FidelityStamp — chevron DOWN (outlier lower tier)", widthDp = 360, heightDp = 100)
@Composable
private fun FidelityStampChevronDown() {
    FidelityStampRowScaffold(
        fidelity = AlbumFidelity(
            value = FidelityValue.Lossless(bitDepth = 24, sampleRateHz = 96000),
            tier = FidelityTier.HIRES_OR_DSD,
            chevron = FidelityChevron.DOWN,
        ),
    )
}

// ── Chevron: BOTH ────────────────────────────────────────────────────────────────

@PreviewTest
@Preview(name = "FidelityStamp — chevron BOTH (outliers above and below)", widthDp = 360, heightDp = 100)
@Composable
private fun FidelityStampChevronBoth() {
    FidelityStampRowScaffold(
        fidelity = AlbumFidelity(
            value = FidelityValue.Lossless(bitDepth = 16, sampleRateHz = 44100),
            tier = FidelityTier.STANDARD_LOSSLESS,
            chevron = FidelityChevron.BOTH,
        ),
    )
}

// ── Null fidelity — renders nothing ──────────────────────────────────────────────

@PreviewTest
@Preview(name = "FidelityStamp — null fidelity (all-unwitnessed, renders nothing)", widthDp = 360, heightDp = 100)
@Composable
private fun FidelityStampNull() {
    FidelityStampRowScaffold(fidelity = null)
}

// ── Punch-list #6 — null-mime Lossy("") degrades to generic "Lossy" ──────────────

@PreviewTest
@Preview(name = "FidelityStamp — Lossy empty mime degrades to generic Lossy label", widthDp = 360, heightDp = 100)
@Composable
private fun FidelityStampLossyEmptyMimeDegrade() {
    FidelityStampRowScaffold(
        fidelity = AlbumFidelity(
            value = FidelityValue.Lossy(mimeType = ""),
            tier = FidelityTier.LOSSY,
            chevron = FidelityChevron.NONE,
        ),
    )
}

// ── Truncation-safety — long album name ellipsizes, stamp stays whole ────────────

@PreviewTest
@Preview(name = "FidelityStamp — long album name ellipsizes, stamp stays whole", widthDp = 320, heightDp = 100)
@Composable
private fun FidelityStampLongAlbumNameTruncationSafe() {
    FidelityStampRowScaffold(
        fidelity = AlbumFidelity(
            value = FidelityValue.Lossless(bitDepth = 24, sampleRateHz = 192000),
            tier = FidelityTier.HIRES_OR_DSD,
            chevron = FidelityChevron.BOTH,
        ),
        albumName = "A Very Long Album Title That Should Ellipsize Well Before The Stamp",
    )
}

// ── Gate 3 (The Track Witness) — per-track stamp inline before duration ──────────

@PreviewTest
@Preview(name = "FidelityStamp — track row, stamp inline before duration (HIRES)", widthDp = 360, heightDp = 100)
@Composable
private fun FidelityStampTrackRowInlineBeforeDuration() {
    TrackRowSongItemScaffold(
        song = trackRowFixtureSong.copy(bitDepth = 24, sampleRate = 96000, mimeType = "audio/flac"),
    )
}

@PreviewTest
@Preview(name = "FidelityStamp — track row, null fidelity renders nothing (unwitnessed)", widthDp = 360, heightDp = 100)
@Composable
private fun FidelityStampTrackRowNullFidelity() {
    TrackRowSongItemScaffold(
        song = trackRowFixtureSong.copy(bitDepth = null, sampleRate = null, mimeType = null),
    )
}

// ── Shared track-row scaffold — real SongItem, real trackFidelity() path ─────────

/** Minimal fixture [Song] for the Gate 3 track-row previews below. */
private val trackRowFixtureSong = Song(
    id = 1L,
    title = "Track Title",
    artist = "Artist Name",
    album = "Album Name",
    albumId = 1L,
    durationMs = 272_000L,
    uri = "content://media/external/audio/media/1",
    albumArtUri = null,
    folderPath = "/storage/emulated/0/Music",
    dateAdded = 0L,
)

/**
 * Renders the real [SongItem] composable with [trackFidelity] sourced from the real
 * [AlbumFidelityClassifier.trackFidelity] path — the Gate 3 placement in
 * `AlbumDetailScreen`'s track list, not a hand-mirrored scaffold (Logis P0 close-audit
 * fixup: path-level proof, not a layout mirror).
 */
@Composable
private fun TrackRowSongItemScaffold(song: Song) {
    VoxMachinaSecundusTheme {
        CompositionLocalProvider(LocalVoxDimensions provides VoxDimensions.from(390, 844)) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(MatteBlack)
                    .padding(16.dp),
            ) {
                SongItem(
                    song = song,
                    isPlaying = false,
                    onClick = {},
                    onLongClick = {},
                    trackFidelity = AlbumFidelityClassifier.trackFidelity(song),
                )
            }
        }
    }
}

// ── Shared scaffold — mirrors the real browse-row shape ──────────────────────────

@Composable
private fun FidelityStampRowScaffold(
    fidelity: AlbumFidelity?,
    albumName: String = "Album Name",
) {
    VoxMachinaSecundusTheme {
        CompositionLocalProvider(LocalVoxDimensions provides VoxDimensions.from(390, 844)) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(MatteBlack)
                    .padding(16.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    // Name/metadata Column — weight(1f), ellipsizes. Real row shape from
                    // LibraryScreen.AlbumListContent / ArtistDetailScreen.AlbumsContent.
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = albumName,
                            style = MaterialTheme.typography.bodyLarge,
                            color = SoftWhite,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = "12 tracks",
                            style = MaterialTheme.typography.bodySmall,
                            color = DimWhite.copy(alpha = 0.7f),
                        )
                    }
                    // Trailing intrinsic-width stamp slot — never a hardcoded dp (punch-list #2).
                    // Gate 2 fixup (Geometricus P1): use the canonical voxDims.spacerXs gutter,
                    // matching the real render sites (LibraryScreen/ArtistDetailScreen); the
                    // scaffold is wrapped in VoxMachinaSecundusTheme + LocalVoxDimensions above,
                    // so it resolves here.
                    if (fidelity != null) {
                        val voxDims = LocalVoxDimensions.current
                        Spacer(modifier = Modifier.width(voxDims.spacerXs))
                        FidelityStamp(fidelity = fidelity)
                    }
                }
            }
        }
    }
}
