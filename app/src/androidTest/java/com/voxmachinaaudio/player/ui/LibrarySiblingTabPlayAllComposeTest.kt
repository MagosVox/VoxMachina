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

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.longClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.voxmachinaaudio.player.data.ArtistSummary
import com.voxmachinaaudio.player.data.LibraryViewMode
import com.voxmachinaaudio.player.data.Song
import com.voxmachinaaudio.player.data.SortMode
import com.voxmachinaaudio.player.ui.screens.LibraryScreen
import com.voxmachinaaudio.player.ui.screens.TracksUiModel
import com.voxmachinaaudio.player.ui.theme.VoxMachinaSecundusTheme
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions
import com.voxmachinaaudio.player.ui.util.VoxDimensions
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Instrumented Compose UI test for sibling-tab (Artists) Play All behavior under active filter.
 *
 * ## TA1 (what is tested)
 * [LibraryScreen] in [LibraryViewMode.ARTISTS] mode with:
 * - `songs` = a filtered subset (simulating an active Tracks-tab FLAC filter — only FLAC tracks).
 * - `libraryFeedSongs` = the full toggle-aware library (FLAC + MP3 tracks for the artist).
 *
 * Long-press on the artist name to open the context menu, then tap "Play" (Play All).
 * Assert that the `onPlaySelected` callback receives the **full artist track list** derived
 * from `libraryFeedSongs`, NOT the filtered subset from `songs`.
 *
 * ## TA2 (user-observable behavior protected)
 * A user with an active "FLAC only" filter on the Tracks tab navigates to the Artists tab and
 * long-presses an artist to Play All. They receive the **complete artist catalogue** — both
 * FLAC and MP3 tracks — regardless of the Tracks-tab filter state. The filter is Tracks-tab-
 * scoped; sibling-tab Play All operates on the toggle-aware full library.
 *
 * This is the deliberate behavioral change introduced in Gate 3 (Approach A sibling-tab
 * rebinding). It closes the latent search-bleed inconsistency in pre-Gate-3 behavior where
 * Play All silently applied the search (and, post-Gate-3, the filter) state.
 *
 * ## TA3 (semantics preserved)
 * - Behavioral protection for the **intentional scope change** per Known Risk #2 in the
 *   campaign document. Play All contract is "play all of that artist's tracks" (full catalogue),
 *   not "play all that match a search/filter I might have used on the Tracks tab."
 * - `attestation.TA2` protection: the `allSongs` parameter to `ArtistListContent` is
 *   `libraryFeedSongs` (the full dedup-aware library), NOT `songs` (the post-funnel result).
 *   The two-site Approach A rebinding (LibraryScreen signature + MainActivity wiring) is
 *   the load-bearing structural change this test protects.
 * - Cites campaign doc `Known Risk #2` + `Doctrine/test_attestation_charter.md` TA2.
 *
 * Rite of the Discerning Sieve — Gate 3 (Approach A, two-site atomic commit).
 */
@RunWith(AndroidJUnit4::class)
class LibrarySiblingTabPlayAllComposeTest {

    @get:Rule
    val composeRule = createComposeRule()

    private fun song(
        id: Long,
        artist: String = "Radiohead",
        title: String = "Track $id",
        mimeType: String? = "audio/flac",
    ) = Song(
        id = id,
        title = title,
        artist = artist,
        album = "Album",
        albumId = 100L,
        durationMs = 300_000L,
        uri = "content://media/$id",
        albumArtUri = null,
        folderPath = "/music",
        dateAdded = 0L,
        mimeType = mimeType,
    )

    /**
     * TA1: ArtistListContent receives `allSongs = libraryFeedSongs` (full artist library).
     *      Verified by asserting Play All callback receives both FLAC + MP3 tracks,
     *      not just the FLAC subset passed as `songs`.
     * TA2: User with active FLAC filter on Tracks tab plays all of Radiohead from Artists tab —
     *      receives all Radiohead tracks (FLAC + MP3), not just the filter-visible FLAC ones.
     * TA3: Two-site Approach A rebinding behavioral invariant — allSongs = libraryFeedSongs,
     *      not songs. Gate 3 Known Risk #2 behavioral-change protection.
     */
    @Test
    fun artistsTab_playAll_receivesFullLibraryFeedSongs_notFilteredSongs() {
        // Full library: 2 FLAC + 1 MP3 tracks for Radiohead
        val flac1 = song(id = 1, title = "Creep", mimeType = "audio/flac")
        val flac2 = song(id = 2, title = "Karma Police", mimeType = "audio/flac")
        val mp3track = song(id = 3, title = "Fake Plastic Trees", mimeType = "audio/mpeg")
        val fullLibrary = listOf(flac1, flac2, mp3track)

        // Simulated "FLAC only" filter result — what songs sees on the Tracks tab
        val filteredSongs = listOf(flac1, flac2)

        val artist = ArtistSummary(
            name = "Radiohead",
            trackCount = fullLibrary.size,
            albumCount = 1,
            albumArtUri = null,
        )

        var playAllReceived: List<Song>? = null

        composeRule.setContent {
            VoxMachinaSecundusTheme {
                CompositionLocalProvider(LocalVoxDimensions provides VoxDimensions.from(390, 844)) {
                    LibraryScreen(
                        songs = filteredSongs,            // Tracks-tab post-filter list
                        libraryFeedSongs = fullLibrary,   // Full toggle-aware library feed
                        currentPlayingUri = null,
                        sortMode = SortMode.TITLE,
                        onSortModeChanged = {},
                        onSongTap = { _, _ -> },
                        onSongLongPress = {},
                        onPlayAll = {},
                        onShuffleAll = {},
                        onPlaySelected = { selected -> playAllReceived = selected },
                        viewMode = LibraryViewMode.ARTISTS,
                        onViewModeChanged = {},
                        artists = listOf(artist),
                        tracksUiModel = TracksUiModel.EMPTY,
                    )
                }
            }
        }

        // Long-press the artist name to open the context menu
        composeRule.onNodeWithText("Radiohead").performTouchInput { longClick() }
        composeRule.waitForIdle()

        // Tap "Play" from the context menu (Play All for the artist)
        composeRule.onNodeWithText("Play").performClick()
        composeRule.waitForIdle()

        // Assert the Play All callback received the FULL library (3 tracks), not the
        // filtered subset (2 tracks). This validates the two-site rebinding.
        assertNotNull("onPlaySelected must have been called after Play tap", playAllReceived)
        assertEquals(
            "Play All must receive ALL artist tracks from libraryFeedSongs (3), " +
                "not the filtered songs subset (2). Gate 3 Known Risk #2 behavioral invariant.",
            3,
            playAllReceived!!.size,
        )
        // Verify the MP3 track is present (it would be missing if songs was used instead of libraryFeedSongs)
        val receivedIds = playAllReceived!!.map { it.id }.toSet()
        assertEquals(
            "All three track IDs must be present: FLAC1=$flac1 FLAC2=$flac2 MP3=$mp3track",
            setOf(1L, 2L, 3L),
            receivedIds,
        )
    }
}
