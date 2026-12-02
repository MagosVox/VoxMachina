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
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.android.tools.screenshot.PreviewTest
import com.voxmachinaaudio.player.data.Song
import com.voxmachinaaudio.player.data.db.AlbumChartaProvenanceRow
import com.voxmachinaaudio.player.data.db.ChartaProvenance
import com.voxmachinaaudio.player.ui.theme.MatteBlack
import com.voxmachinaaudio.player.ui.theme.VoxMachinaSecundusTheme
import com.voxmachinaaudio.player.ui.util.ARTWORK_FLOOR
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions

/**
 * Golden-eligible (@[PreviewTest]) screenshot previews for Campaign C (Rite of the Shown
 * Ledger)'s two widened Charta surfaces — the Now-Playing per-track [ChartaTagColumn] and
 * the Album-level [AlbumChartaRows]. Both composables already display the eight (seven for
 * Album, no `isrc`) Shown Ledger tag fields Campaigns A/B collected; this file exists only to
 * make that render reachable to the `updateDebugScreenshotTest` golden-recording harness,
 * which — unlike the design-time `@Preview`-only fixtures the two source files already carry
 * — requires the composable be at least module-internal AND the preview function live under
 * `app/src/screenshotTest/`.
 *
 * `ChartaTagColumn` was widened `private` → `internal` for this file's reach (its
 * `ChartaSectionLabel` label helper stays `private` — called only from inside the composable
 * itself). `AlbumChartaRows` was already `internal`.
 *
 * **Bounded-tile fidelity fixup (Geometricus B-G/C P1, Warmaster-caught barcode-glyph render
 * gap).** The prior cut of this file rendered [ChartaTagColumn]/[AlbumChartaRows] inside an
 * UNBOUNDED full-height `Column(...).verticalScroll(...)` — nothing like the real container.
 * On both real surfaces this content lives inside a SQUARE artwork-tile reveal — a
 * `BoxWithConstraints` sized `Modifier.fillMaxWidth(artworkFraction).aspectRatio(1f)` (Now
 * Playing: [NowPlayingScreen.ChartaReveal], `NowPlayingScreen.kt`'s Layer-3 Column,
 * `Modifier.fillMaxSize().padding(voxDims.spacerMd).verticalScroll(...)`,
 * `Arrangement.Bottom`; Album: `AlbumChartaReveal` in `AlbumDetailScreen.kt`, the identical
 * shape, `Arrangement.Top`). [ShownLedgerTileFrame] below reproduces that bounded square tile
 * — width pinned to [ARTWORK_FLOOR] (0.55, the real floor fraction both reveals solve
 * against, `NowPlayingBudget.kt`) of the preview canvas, `aspectRatio(1f)`, the same
 * padding/scroll/arrangement plumbing — so these goldens show the TRUE cramped-tile density a
 * listener actually sees, not an unbounded ideal. This also fixes a render gap: bounding the
 * tile is what makes [com.voxmachinaaudio.player.ui.components.PressingBarcodeGlyph]
 * measure a real (non-collapsed) width via its own internal `BoxWithConstraints` and render
 * the barcode glyph — in the prior unbounded column it had no bounded width to measure and
 * the glyph never appeared.
 *
 * No golden is recorded by this file — the Warmaster runs `updateDebugScreenshotTest`
 * separately, after this build is confirmed compile-green.
 *
 * Run (Warmaster only): `./gradlew :app:updateDebugScreenshotTest --tests "*ShownLedgerCharta*"`
 */
private const val COMPACT_W = 355
private const val COMPACT_H = 740
private const val REGULAR_W = 390
private const val REGULAR_H = 844

// Large-bucket canvas (≥410dp width) — the C-G2 deliverable ("goldens across
// Compact/Regular/Large") the prior cut of this file omitted.
private const val LARGE_W = 430
private const val LARGE_H = 932

// ── Fixtures ─────────────────────────────────────────────────────────────────

/** Mock [Song] for the Now-Playing Charta preview — id matches [mockNowPlayingProvenanceFullyPopulated]. */
private fun mockNowPlayingSong(): Song = Song(
    id = 1L,
    title = "Symphony No. 2 \"Resurrection\"",
    artist = "Gustav Mahler",
    album = "Mahler: Symphony No. 2",
    albumId = 1L,
    durationMs = 5_400_000L,
    uri = "content://song/1",
    albumArtUri = null,
    folderPath = "/storage/emulated/0/Music/Mahler",
    dateAdded = 0L,
)

/** All eight Shown Ledger fields populated, plus the pre-existing six pressing-provenance
 *  fields — id matches [mockNowPlayingSong] so [ChartaTagColumn]'s WP-I1b id-guard passes. */
private fun mockNowPlayingProvenanceFullyPopulated(): ChartaProvenance = ChartaProvenance(
    id = 1L,
    albumMedia = "SACD",
    albumVersion = "Remastered 2011",
    albumCatalogNumber = "477 9328",
    composer = "Gustav Mahler",
    recordLabel = "Deutsche Grammophon",
    albumBarcode = "0028947793281",
    genre = "Classical",
    isrc = "DEA630500123",
    style = "Symphony",
    country = "Germany",
    producer = "Rainer Maillard",
    engineer = "Rainer Maillard",
    mixer = "Rainer Maillard",
    releaseDate = "2011-03-14",
)

/** All seven album-level Shown Ledger fields populated, via the shipped
 *  [assembleAlbumChartaProvenance] reducer (a single unanimous row per field). */
private fun mockAlbumChartaProvenanceFullyPopulated(): AlbumChartaProvenance =
    assembleAlbumChartaProvenance(
        rows = listOf(
            AlbumChartaProvenanceRow(
                albumMbid = "f4c8b8f0-1a2b-4c3d-9e8f-1234567890ab",
                albumMedia = "Vinyl",
                albumVersion = "Deluxe Edition",
                albumCatalogNumber = "CAT-00123",
                recordLabel = "Fictional Records",
                albumBarcode = "012345678905",
                genre = "Progressive Rock",
                style = "Symphonic Rock",
                country = "UK",
                producer = "Bob Ezrin",
                engineer = "James Guthrie",
                mixer = "James Guthrie",
                releaseDate = "1975-09-12",
            ),
        ),
    )

// ── Frame wrapper — bounded square tile mirroring the real ChartaReveal/AlbumChartaReveal
//    container (see this file's KDoc above for the full seam-fidelity rationale) ───────────

/**
 * Reproduces the real Charta tile: a square `Modifier.fillMaxWidth(ARTWORK_FLOOR).aspectRatio(1f)`
 * box, holding a `Modifier.fillMaxSize().padding(voxDims.spacerMd).verticalScroll(...)` Column
 * with the caller-supplied [verticalArrangement] — byte-for-byte the same padding/scroll/
 * arrangement plumbing as [NowPlayingScreen.ChartaReveal]'s Layer-3 Column (`Arrangement.Bottom`)
 * and `AlbumDetailScreen.AlbumChartaReveal`'s Layer-3 Column (`Arrangement.Top`). The clip +
 * MatteBlack fill is a visual-separation aid only (not present in the production reveals, which
 * sit over blurred art + a scrim) — irrelevant to the density/barcode fidelity this frame exists
 * to prove.
 */
@Composable
private fun ShownLedgerTileFrame(
    verticalArrangement: Arrangement.Vertical,
    content: @Composable () -> Unit,
) {
    VoxMachinaSecundusTheme {
        val voxDims = LocalVoxDimensions.current
        Box(
            modifier = Modifier.fillMaxSize().background(MatteBlack),
            contentAlignment = Alignment.Center,
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth(ARTWORK_FLOOR)
                    .aspectRatio(1f)
                    .clip(RoundedCornerShape(16.dp))
                    .background(MatteBlack),
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(voxDims.spacerMd)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = verticalArrangement,
                ) {
                    content()
                }
            }
        }
    }
}

/** Now-Playing Charta tile — bottom-anchored, mirrors [NowPlayingScreen.ChartaReveal] exactly. */
@Composable
private fun ShownLedgerNowPlayingFrame(content: @Composable () -> Unit) {
    ShownLedgerTileFrame(verticalArrangement = Arrangement.Bottom, content = content)
}

/** Album Charta tile — top-anchored, mirrors `AlbumDetailScreen.AlbumChartaReveal` exactly. */
@Composable
private fun ShownLedgerAlbumFrame(content: @Composable () -> Unit) {
    ShownLedgerTileFrame(verticalArrangement = Arrangement.Top, content = content)
}

// ── 1. Now-Playing Charta — all eight fields populated, Compact ──────────────

@PreviewTest
@Preview(
    name = "Now Playing Charta — Shown Ledger populated, Compact 355×740",
    widthDp = COMPACT_W,
    heightDp = COMPACT_H,
)
@Composable
private fun ChartaTagColumnShownLedgerCompactGolden() {
    ShownLedgerNowPlayingFrame {
        ChartaTagColumn(
            song = mockNowPlayingSong(),
            provenance = mockNowPlayingProvenanceFullyPopulated(),
        )
    }
}

// ── 2. Now-Playing Charta — all eight fields populated, Regular ──────────────

@PreviewTest
@Preview(
    name = "Now Playing Charta — Shown Ledger populated, Regular 390×844",
    widthDp = REGULAR_W,
    heightDp = REGULAR_H,
)
@Composable
private fun ChartaTagColumnShownLedgerRegularGolden() {
    ShownLedgerNowPlayingFrame {
        ChartaTagColumn(
            song = mockNowPlayingSong(),
            provenance = mockNowPlayingProvenanceFullyPopulated(),
        )
    }
}

// ── 3. Now-Playing Charta — all eight fields populated, Large ────────────────

@PreviewTest
@Preview(
    name = "Now Playing Charta — Shown Ledger populated, Large 430×932",
    widthDp = LARGE_W,
    heightDp = LARGE_H,
)
@Composable
private fun ChartaTagColumnShownLedgerLargeGolden() {
    ShownLedgerNowPlayingFrame {
        ChartaTagColumn(
            song = mockNowPlayingSong(),
            provenance = mockNowPlayingProvenanceFullyPopulated(),
        )
    }
}

// ── 4. Album Charta — all seven album-level fields populated, Compact ────────

@PreviewTest
@Preview(
    name = "Album Charta — Shown Ledger populated, Compact 355×740",
    widthDp = COMPACT_W,
    heightDp = COMPACT_H,
)
@Composable
private fun AlbumChartaRowsShownLedgerCompactGolden() {
    ShownLedgerAlbumFrame {
        AlbumChartaRows(provenance = mockAlbumChartaProvenanceFullyPopulated())
    }
}

// ── 5. Album Charta — all seven album-level fields populated, Regular ────────

@PreviewTest
@Preview(
    name = "Album Charta — Shown Ledger populated, Regular 390×844",
    widthDp = REGULAR_W,
    heightDp = REGULAR_H,
)
@Composable
private fun AlbumChartaRowsShownLedgerRegularGolden() {
    ShownLedgerAlbumFrame {
        AlbumChartaRows(provenance = mockAlbumChartaProvenanceFullyPopulated())
    }
}

// ── 6. Album Charta — all seven album-level fields populated, Large ──────────

@PreviewTest
@Preview(
    name = "Album Charta — Shown Ledger populated, Large 430×932",
    widthDp = LARGE_W,
    heightDp = LARGE_H,
)
@Composable
private fun AlbumChartaRowsShownLedgerLargeGolden() {
    ShownLedgerAlbumFrame {
        AlbumChartaRows(provenance = mockAlbumChartaProvenanceFullyPopulated())
    }
}

// ── 7. Album Charta — no-ISRC structural proof, Compact ──────────────────────
//
// [AlbumChartaProvenance] has no `isrc` slot at all (SL scoping enforced by the carrier's
// shape, not merely a render-time omission) — the fixture above is already fully populated
// across every field the type declares, so this golden is the same fixture rendered as its
// own dedicated proof that no "ISRC:" row can ever appear on the album surface.

@PreviewTest
@Preview(
    name = "Album Charta — Shown Ledger, no ISRC proof (Compact 355×740)",
    widthDp = COMPACT_W,
    heightDp = COMPACT_H,
)
@Composable
private fun AlbumChartaRowsShownLedgerNoIsrcProofGolden() {
    ShownLedgerAlbumFrame {
        AlbumChartaRows(provenance = mockAlbumChartaProvenanceFullyPopulated())
    }
}
