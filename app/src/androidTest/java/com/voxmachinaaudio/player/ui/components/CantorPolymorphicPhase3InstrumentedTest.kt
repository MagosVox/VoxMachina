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

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.voxmachinaaudio.player.data.AlbumSummary
import com.voxmachinaaudio.player.data.Song
import com.voxmachinaaudio.player.ui.theme.VoxMachinaSecundusTheme
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Phase 3 acceptance-gate instrumented test: Compact-Short vertical-budget invariant.
 *
 * Exercises [CantorObscuraPanel] in [CantorMode.ARTIST] mode with 5 synthetic albums
 * on a Compact-Short device (or equivalent createComposeRule viewport) and asserts that
 * at least 2 [ObscuraAlbumRow] nodes are immediately visible without scrolling.
 *
 * **TA1:** Panel renders at least 2 ObscuraAlbumRow nodes visible without scrolling on
 *   Compact-Short with 5-album artist content.
 * **TA2:** A listener on a small phone (Compact-Short) opens an artist's catalog in the
 *   Cantor and immediately sees at least 2 album rows without needing to scroll —
 *   confirming the chrome (header + lux underline + mode-toggle) does not crowd out the
 *   album list entirely.
 * **TA3:** Compact-Short vertical-budget invariant — the panel chrome (header + lux +
 *   toggle) does not crowd out the LazyColumn to fewer than 2 visible rows. Governed by
 *   Geometricus rev1 budget protection: Compact swap-toggle `Row` carries zero
 *   `padding(vertical = ...)` so the 48dp IconButton's intrinsic height is the entire
 *   vertical budget for the toggle zone (campaign doc Phase 3, line 292). Citation:
 *   attestation.charter TA1/TA2/TA3.
 *
 * **Hardware note:** This test requires a device or emulator. `createComposeRule` sizes
 * the composition to the device's full window. On Compact-Short hardware (e.g., ~360×640dp
 * or smaller) the budget constraint is tightest; the test is designed to pass at all screen
 * sizes in the Compact–Large range because at larger sizes even more rows are visible.
 * The critical invariant fires most tightly on the smallest supported viewport.
 */
@RunWith(AndroidJUnit4::class)
class CantorPolymorphicPhase3InstrumentedTest {

    @get:Rule
    val composeRule = createComposeRule()

    // ── Helpers ───────────────────────────────────────────────────────────────────

    private fun makeAlbum(id: Long, name: String): AlbumSummary = AlbumSummary(
        albumId = id,
        albumName = name,
        artistName = "Test Artist",
        albumArtUri = null,
        trackCount = 10,
        totalDurationMs = 2_400_000L,
        year = null,
    )

    private fun makeSong(id: Long): Song = Song(
        id = id,
        title = "Track $id",
        artist = "Test Artist",
        album = "Album $id",
        albumId = id,
        durationMs = 240_000L,
        uri = "content://media/external/audio/media/$id",
        albumArtUri = null,
        folderPath = "/music",
        dateAdded = 0L,
        trackNumber = 1,
    )

    // ── Budget test ───────────────────────────────────────────────────────────────

    /**
     * TA1: At least 2 ObscuraAlbumRow nodes are visible immediately on Compact-Short
     *   with 5 albums. Rows are identified by their album-name Text node; each synthetic
     *   name is unique so `onAllNodesWithText` returns exactly 1 match per row.
     * TA2: Listener on small phone sees album catalog without scrolling.
     * TA3: Panel chrome does not crowd LazyColumn to <2 rows (Geometricus rev1 invariant).
     */
    @Test
    fun compactShortArtistModeShowsAtLeastTwoAlbumRowsWithoutScrolling() {
        val albums = listOf(
            makeAlbum(101L, "Mechanicum Opus"),
            makeAlbum(102L, "Iron Litany"),
            makeAlbum(103L, "Omnissiah's Accord"),
            makeAlbum(104L, "Sacred Circuit"),
            makeAlbum(105L, "The Forge Eternal"),
        )
        val playingAlbumId = 103L

        composeRule.setContent {
            VoxMachinaSecundusTheme {
                CantorObscuraPanel(
                    albumName = "",
                    albumTracks = emptyList(),
                    currentlyPlayingTrackId = null,
                    onTrackTap = {},
                    onDismiss = {},
                    mode = CantorMode.ARTIST,
                    artistName = "Test Artist",
                    artistAlbums = albums,
                    currentlyPlayingAlbumId = playingAlbumId,
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }

        composeRule.waitForIdle()

        // Count how many of the 5 album-name Text nodes are currently displayed (in the
        // visible viewport without scrolling). assertIsDisplayed() passes only when the
        // node is within the visible bounds — it fails if the row is off-screen.
        val visibleRowCount = albums.count { album ->
            try {
                composeRule.onAllNodesWithText(album.albumName)[0].assertIsDisplayed()
                true
            } catch (_: AssertionError) {
                false
            }
        }

        assertTrue(
            "Expected at least 2 ObscuraAlbumRow nodes visible without scrolling, " +
                "but only $visibleRowCount were visible. " +
                "Panel chrome (header + lux + mode-toggle) may be crowding out the LazyColumn. " +
                "Verify Geometricus rev1 zero-vertical-padding invariant on Compact-Short " +
                "(campaign doc Phase 3, line 292).",
            visibleRowCount >= 2,
        )
    }
}
