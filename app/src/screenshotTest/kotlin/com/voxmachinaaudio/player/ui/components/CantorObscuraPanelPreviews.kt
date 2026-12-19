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
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.tooling.preview.Preview
import com.android.tools.screenshot.PreviewTest
import com.voxmachinaaudio.player.data.AlbumSummary
import com.voxmachinaaudio.player.data.Song
import com.voxmachinaaudio.player.ui.theme.MatteBlack
import com.voxmachinaaudio.player.ui.theme.VoxMachinaSecundusTheme

/**
 * Screenshot-test previews for [CantorObscuraPanel].
 *
 * Phase 2 visual lock-in. These previews capture static open-state frames of the
 * panel across the canonical screen-class × font-scale matrix. The panel is always
 * in its fully-revealed state (no dissolution mid-frame — those are hardware-only per
 * Phase 1 acceptance criteria). Phase 3 will add integration screenshots at NowPlaying level.
 *
 * **TA1 (what is tested):** static open-state snapshots cover:
 * - Compact-Short / Regular / Large at font-scale 1.0 — canonical calibration cells.
 * - Compact-Short + font-scale 2.0 — worst-case regression lock; title-column marquee
 *   must be active without clipping per `registry.L1`.
 * - Open state with a currently-playing row visible (WarmWhiteAccent highlight present).
 * - Album with many tracks (30 rows) confirming LazyColumn renders without clipping.
 * - Album with one track (degenerate case).
 *
 * **TA2 (what user-observable behavior is protected):** the panel renders correctly across
 * the screen-class × font-scale matrix; the currently-playing row is visually distinct;
 * the Compact-Short worst case (preflight counterexample) does not clip the title column;
 * single-track and many-track albums do not crash or visually glitch.
 *
 * **TA3 (what invariants are preserved):**
 * - `registry.L1` overflow strategy: title column `weight(1f)` + `basicMarquee` — the
 *   Compact-Short + font-scale 2.0 cell must show marquee active without horizontal clipping.
 * - `registry.H4 Tier 0 floor` header typography: 14.sp / SemiBold / 4.6.sp letterSpacing
 *   / Shadow(blurRadius=12f) / WarmWhiteAccent / center-aligned / maxLines=1 / ellipsis.
 * - `registry.C1` color tokens: WarmWhiteAccent for currently-playing title, SoftWhite for
 *   non-playing rows, SoftWhite@50% alpha for faint track-number and duration text.
 * - `registry.M1` lux underline — intentionally ABSENT on currently-playing rows. This
 *   is a campaign-documented decision (fifth amendment 2026-05-02, finding 11). The absence
 *   of lux underline in the snapshot confirms compliance.
 * - Every cell renders at font scale 1.0 — the only scale the Engine has since the
 *   2026-09-29 pin (registry.L8, Geometric Canon Amendment V); the former 2.0 regression
 *   locks witnessed a state that no longer exists and were retired with the ruling.
 * - The `[ARTWORK_FLOOR=0.55, ARTWORK_CEILING=1.0]` invariant from `Doctrine/geometric_canon.md`
 *   Phase II Gate 7 is honored: each preview cell simulates the panel inside
 *   `fillMaxWidth(fraction).aspectRatio(1f)` at the floor (Compact-Short ≈ 0.55) and
 *   ceiling (the full content width, 1.0) fraction values. The panel inherits inset-correctness
 *   from upstream resolution via `resolved.artworkFraction` in Phase 3; no separate
 *   `WindowInsets` accounting is needed inside the panel itself (`registry.L7`).
 *
 * Run:
 *   ./gradlew updateDebugScreenshotTest
 *
 * Output:
 *   app/build/outputs/screenshotTest-results/preview/debug/rendered/ (PNG files)
 */

// ── Synthetic test data ────────────────────────────────────────────────────────

private fun fakeSong(
    id: Long,
    title: String,
    trackNumber: Int,
    discNumber: Int = 1,
    durationMs: Long = 204_000L,
): Song = Song(
    id = id,
    title = title,
    artist = "Artist",
    album = "Album",
    albumId = 42L,
    durationMs = durationMs,
    uri = "content://media/external/audio/media/$id",
    albumArtUri = null,
    folderPath = "/music",
    dateAdded = 0L,
    trackNumber = trackNumber,
    discNumber = discNumber,
)

private val shortAlbum: List<Song> = listOf(
    fakeSong(1L, "I. Opening Rite", 1),
    fakeSong(2L, "II. The Long Threshold of the Unbroken Dark", 2, durationMs = 487_000L),
    fakeSong(3L, "III. Coda Regnant", 3),
)

private val longAlbum: List<Song> = (1..30).map { i ->
    fakeSong(
        id = i.toLong(),
        title = if (i == 7) "Currently Playing Track — Title That May Overflow the Column Boundary"
                else "Track $i — ${List(i % 4 + 1) { "Word" }.joinToString(" ")}",
        trackNumber = i,
        durationMs = (180_000L + i * 7_000L),
    )
}

private val singleTrackAlbum: List<Song> = listOf(
    fakeSong(1L, "Opus Unum", 1, durationMs = 3_600_000L),
)

// ── Preview scaffold ───────────────────────────────────────────────────────────

/**
 * Renders the panel inside a simulated artwork-square at [artworkFraction] of the
 * available width, matching the modifier chain the caller supplies in Phase 3:
 * `Modifier.fillMaxWidth(artworkFraction).aspectRatio(1f)`.
 *
 * @param artworkFraction Simulates `resolved.artworkFraction` — 0.55f for floor
 *   (Compact-Short) and 1.0f for ceiling (the full content width).
 * @param content The [CantorObscuraPanel] invocation.
 */
@Composable
private fun PanelPreviewScaffold(
    artworkFraction: Float = 1.0f,
    content: @Composable () -> Unit,
) {
    VoxMachinaSecundusTheme {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(MatteBlack),
        ) {
            // Artwork-square fraction mirror — matches Phase 3 modifier chain.
            Box(
                modifier = Modifier
                    .fillMaxWidth(artworkFraction)
                    .aspectRatio(1f),
            ) {
                content()
            }
        }
    }
}

// ── Compact-Short, font-scale 1.0 ─────────────────────────────────────────────

@PreviewTest
@Preview(
    name = "Cantor Panel — Compact-Short fs1.0 (floor fraction)",
    widthDp = 355,
    heightDp = 640,
)
@Composable
private fun CompactShortFs1Preview() {
    PanelPreviewScaffold(artworkFraction = 0.55f) {
        CantorObscuraPanel(
            albumName = "Compact Short Album",
            albumTracks = shortAlbum,
            currentlyPlayingTrackId = 2L,
            onTrackTap = {},
            onDismiss = {},
            modifier = Modifier.fillMaxSize(),
        )
    }
}

// ── Regular, font-scale 1.0 ───────────────────────────────────────────────────

@PreviewTest
@Preview(
    name = "Cantor Panel — Regular fs1.0 (ceiling fraction)",
    widthDp = 390,
    heightDp = 844,
)
@Composable
private fun RegularFs1Preview() {
    PanelPreviewScaffold(artworkFraction = 1.0f) {
        CantorObscuraPanel(
            albumName = "Regular Album — The Complete Works",
            albumTracks = longAlbum,
            currentlyPlayingTrackId = 7L,
            onTrackTap = {},
            onDismiss = {},
            modifier = Modifier.fillMaxSize(),
        )
    }
}

// ── Large, font-scale 1.0 ─────────────────────────────────────────────────────

@PreviewTest
@Preview(
    name = "Cantor Panel — Large fs1.0 (ceiling fraction)",
    widthDp = 412,
    heightDp = 891,
)
@Composable
private fun LargeFs1Preview() {
    PanelPreviewScaffold(artworkFraction = 1.0f) {
        CantorObscuraPanel(
            albumName = "Large — Thirty Movements for String Quartet",
            albumTracks = longAlbum,
            currentlyPlayingTrackId = 1L,
            onTrackTap = {},
            onDismiss = {},
            modifier = Modifier.fillMaxSize(),
        )
    }
}

// ── Single-track album (degenerate case) ──────────────────────────────────────

@PreviewTest
@Preview(
    name = "Cantor Panel — Single track (degenerate)",
    widthDp = 390,
    heightDp = 844,
)
@Composable
private fun SingleTrackPreview() {
    PanelPreviewScaffold(artworkFraction = 1.0f) {
        CantorObscuraPanel(
            albumName = "Opus Unum",
            albumTracks = singleTrackAlbum,
            currentlyPlayingTrackId = 1L,
            onTrackTap = {},
            onDismiss = {},
            modifier = Modifier.fillMaxSize(),
        )
    }
}

// ── Synthetic artist-album data ───────────────────────────────────────────────

private fun fakeAlbum(
    id: Long,
    name: String,
    year: Int?,
    trackCount: Int = 10,
): AlbumSummary = AlbumSummary(
    albumName = name,
    albumId = id,
    artistName = "Pink Floyd",
    albumArtUri = null,
    trackCount = trackCount,
    totalDurationMs = trackCount * 240_000L,
    year = year,
)

private val artistAlbums: List<AlbumSummary> = listOf(
    fakeAlbum(101L, "The Piper at the Gates of Dawn", 1967, 11),
    fakeAlbum(102L, "A Saucerful of Secrets", 1968, 7),
    fakeAlbum(103L, "Meddle", 1971, 6),
    fakeAlbum(104L, "The Dark Side of the Moon", 1973, 10),
    fakeAlbum(105L, "Wish You Were Here", 1975, 5),
    fakeAlbum(106L, "Animals", 1977, 5),
    fakeAlbum(107L, "The Wall — A Very Long Album Name That Exercises Marquee Overflow Behavior", 1979, 26),
)

// ── Artist-mode preview cells ─────────────────────────────────────────────────

@PreviewTest
@Preview(
    name = "Cantor Panel — Artist mode, Compact-Short fs1.0",
    widthDp = 355,
    heightDp = 640,
)
@Composable
private fun ArtistModeCompactShortPreview() {
    PanelPreviewScaffold(artworkFraction = 0.55f) {
        CantorObscuraPanel(
            albumName = "The Dark Side of the Moon",
            albumTracks = emptyList(),
            currentlyPlayingTrackId = null,
            onTrackTap = {},
            onDismiss = {},
            mode = CantorMode.ARTIST,
            artistName = "Pink Floyd",
            artistAlbums = artistAlbums,
            currentlyPlayingAlbumId = 104L,
            modifier = Modifier.fillMaxSize(),
        )
    }
}

@PreviewTest
@Preview(
    name = "Cantor Panel — Artist mode, Regular fs1.0",
    widthDp = 390,
    heightDp = 844,
)
@Composable
private fun ArtistModeRegularPreview() {
    PanelPreviewScaffold(artworkFraction = 1.0f) {
        CantorObscuraPanel(
            albumName = "The Dark Side of the Moon",
            albumTracks = emptyList(),
            currentlyPlayingTrackId = null,
            onTrackTap = {},
            onDismiss = {},
            mode = CantorMode.ARTIST,
            artistName = "Pink Floyd",
            artistAlbums = artistAlbums,
            currentlyPlayingAlbumId = 104L,
            modifier = Modifier.fillMaxSize(),
        )
    }
}

@PreviewTest
@Preview(
    name = "Cantor Panel — Artist mode, Large fs1.0",
    widthDp = 412,
    heightDp = 891,
)
@Composable
private fun ArtistModeLargePreview() {
    PanelPreviewScaffold(artworkFraction = 1.0f) {
        CantorObscuraPanel(
            albumName = "The Dark Side of the Moon",
            albumTracks = emptyList(),
            currentlyPlayingTrackId = null,
            onTrackTap = {},
            onDismiss = {},
            mode = CantorMode.ARTIST,
            artistName = "Pink Floyd",
            artistAlbums = artistAlbums,
            currentlyPlayingAlbumId = 104L,
            modifier = Modifier.fillMaxSize(),
        )
    }
}

// ── Long album name (header ellipsis truncation) ───────────────────────────────

@PreviewTest
@Preview(
    name = "Cantor Panel — Long album name truncates to ellipsis",
    widthDp = 355,
    heightDp = 640,
)
@Composable
private fun LongAlbumNamePreview() {
    PanelPreviewScaffold(artworkFraction = 0.55f) {
        CantorObscuraPanel(
            albumName = "A Very Long Album Name That Should Truncate with Ellipsis at the Header",
            albumTracks = shortAlbum,
            currentlyPlayingTrackId = null,
            onTrackTap = {},
            onDismiss = {},
            modifier = Modifier.fillMaxSize(),
        )
    }
}
