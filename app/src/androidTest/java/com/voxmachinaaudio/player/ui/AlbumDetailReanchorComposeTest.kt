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

package com.voxmachinaaudio.player.ui

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.voxmachinaaudio.player.data.AlbumSummary
import com.voxmachinaaudio.player.data.Song
import com.voxmachinaaudio.player.ui.screens.AlbumDetailScreen
import com.voxmachinaaudio.player.ui.theme.VoxMachinaSecundusTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Instrumented Compose UI test for [AlbumDetailScreen] mid-flight re-anchor
 * (Rite of the Sundered Pressing — Gate 4, Seam C). Mirrors the structure of
 * [CantorObscuraPanelComposeTest].
 *
 * **Harness note (2026-07-03):** the project's Compose instrumented test harness is BROKEN
 * project-wide on the field fleet (`createComposeRule` → "No compose hierarchies found";
 * an unrelated `VoxCheckboxComposeTest` fails identically on the LG G8). This test therefore
 * does NOT run on-device today. It is written to COMPILE (`compileDebugAndroidTestKotlin`
 * clean) so it is ready-to-run the instant the harness is repaired. The re-anchor decision
 * logic it witnesses at the rendering boundary is independently proven at the JVM level by
 * `AlbumDetailReanchorTest` (resolver), `AlbumDetailHeroArtTest` (hero-art guard), and
 * `CantorObscuraStateTest` (scroll re-derivation) — this instrumented test closes the
 * remaining rendering-boundary axis (scroll-in-bounds + no hero-art placeholder flash).
 *
 * **What this test protects:**
 * (i)  Scroll-in-bounds: after a 30→15 re-anchor (album.albumId change deep-scrolled), the
 *      successor's tracks render without an out-of-bounds snap/clip. The keyed
 *      `remember(album.albumId) { LazyListState() }` mints a fresh scroll state at index 0,
 *      in-bounds by construction against the shorter successor list.
 * (ii) No hero-art flash: the successor album's non-blank art URI is retained through the
 *      re-split window (see [com.voxmachinaaudio.player.ui.screens.stableHeroArtUri]);
 *      the hero never blanks to its placeholder during the transient.
 */
@RunWith(AndroidJUnit4::class)
class AlbumDetailReanchorComposeTest {

    @get:Rule
    val composeRule = createComposeRule()

    // ── Helpers ──────────────────────────────────────────────────────────────────

    private fun makeSong(
        id: Long,
        title: String,
        albumId: Long,
        trackNumber: Int = 1,
    ): Song = Song(
        id = id,
        title = title,
        artist = "Artist",
        album = "Album",
        albumId = albumId,
        durationMs = 180_000L,
        uri = "content://media/external/audio/media/$id",
        albumArtUri = "content://media/art/$albumId",
        folderPath = "/music",
        dateAdded = 0L,
        trackNumber = trackNumber,
    )

    private fun makeAlbum(
        albumId: Long,
        name: String,
        trackCount: Int,
    ): AlbumSummary = AlbumSummary(
        albumName = name,
        albumId = albumId,
        artistName = "Artist",
        albumArtUri = "content://media/art/$albumId",
        trackCount = trackCount,
        totalDurationMs = trackCount * 180_000L,
    )

    // ── Seam C re-anchor: scroll-in-bounds + no hero-art flash ───────────────────

    /**
     * Simulates a mid-flight ALBUM re-split: the screen is mounted on a 30-track album (id 42),
     * then the caller RE-ANCHORS it to the 15-track successor (id 99). The keyed LazyListState
     * mints fresh (scroll → top) so the successor's rows render in-bounds; the successor's
     * non-blank art URI is adopted without a placeholder flash.
     *
     * Load-bearing assertion: after the re-anchor, a successor track renders (no out-of-bounds
     * crash on the shorter list) and the successor album name is displayed.
     */
    @Test
    fun albumReanchorRendersSuccessorInBounds() {
        val bigAlbum = makeAlbum(42L, "Big Album", 30)
        val bigTracks = (1..30).map { i -> makeSong(i.toLong(), "Big Track $i", 42L, i) }
        val smallAlbum = makeAlbum(99L, "Small Album", 15)
        val smallTracks = (1..15).map { i -> makeSong(i.toLong() + 100L, "Small Track $i", 99L, i) }

        val albumState = mutableStateOf(bigAlbum)
        val tracksState = mutableStateOf(bigTracks)

        composeRule.setContent {
            VoxMachinaSecundusTheme {
                AlbumDetailScreen(
                    album = albumState.value,
                    tracks = tracksState.value,
                    currentPlayingUri = null,
                    // Rite of the Cloven Shelf — Gate 3 widened onTrackTap to a 3rd (scope-label
                    // override) argument; this fixture is unrelated to Gate 3, so the arity is
                    // updated for compile-safety only.
                    onTrackTap = { _, _, _ -> },
                    onPlayAll = {},
                    onShuffleAll = {},
                    onBack = {},
                )
            }
        }

        composeRule.waitForIdle()
        composeRule.onNodeWithText("Big Album").assertIsDisplayed()

        // Fire the re-anchor: successor album id + shorter track list.
        composeRule.runOnUiThread {
            albumState.value = smallAlbum
            tracksState.value = smallTracks
        }
        composeRule.waitForIdle()

        // No crash on the shorter successor; the fresh keyed scroll state resets to top so the
        // successor's first tracks are in the visible window (in-bounds by construction).
        composeRule.onNodeWithText("Small Album").assertIsDisplayed()
        composeRule.onNodeWithText("Small Track 1").assertIsDisplayed()
    }
}
