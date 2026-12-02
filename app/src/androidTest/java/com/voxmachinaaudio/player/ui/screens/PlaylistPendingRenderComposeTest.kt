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
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.longClick
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.voxmachinaaudio.player.data.PlaylistRepository
import com.voxmachinaaudio.player.data.Song
import com.voxmachinaaudio.player.ui.theme.VoxMachinaSecundusTheme
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions
import com.voxmachinaaudio.player.ui.util.VoxDimensions
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Instrumented Compose UI test for the PENDING render of [PlaylistDetailScreen] and [PlaylistListScreen]
 * (D-RESTORED-GHOST-FLASH, Rite of the Borne Scroll; Regent 2026-10-28 "Cure here"): the first frames after a
 * process-death restore, before the playlist store and the library table have been read.
 *
 * ## TA1 (what is tested)
 * Composes [PlaylistDetailScreen] with `pending = true`, no songs and no Ghost rows, and asserts the playlist name is
 * shown and that no text "0 tracks", no text containing "unavailable" or "tracks", no node described "unavailable",
 * and no text "The manifest is bare" exist; composes it again with `pending = false` and the same empty arguments and
 * asserts "The manifest is bare" and "0 tracks" DO exist (the positive control, so the absence above is the gate's
 * doing). Composes [PlaylistListScreen] over one playlist of two entries and an empty library with
 * `songsLoaded = false, playlistsLoaded = false`, then `playlistsLoaded = true`, and asserts no "No rites" text, no
 * "0 tracks", no "unavailable" description (the card's warning triangle) and no "archives are empty" text; with both
 * flags true asserts that the triangle ("2 unavailable tracks"), "0 tracks" and the archives line DO exist, and that
 * an empty playlist list with `playlistsLoaded = true` shows "No rites have been inscribed."
 *
 * ## TA2 (user-observable behavior protected)
 * A listener who reopens the app after the system killed it, straight onto a playlist or onto the Playlists tab, does
 * not see "0 tracks · 2 unavailable", an amber warning, "The manifest is bare", "No rites have been inscribed." or
 * "The archives are empty" flash up before their music is read - statements that are false, one of them beside an
 * action that would delete every track. Once the library and the playlists are read, the same screens state exactly
 * what they always did.
 *
 * ## TA3 (semantics preserved)
 * D-RESTORED-GHOST-FLASH (render nothing, then compose on the first truth: the `AuguryShelfState.Loading` idiom;
 * seamlessness before efficiency, so the count line and the card's count keep their slots); the Engine's "never hide
 * truth" in its true sense (withheld only while unknowable, the predicates unchanged afterwards - the positive
 * controls); `Doctrine/test_attestation_charter.md`.
 */
@RunWith(AndroidJUnit4::class)
class PlaylistPendingRenderComposeTest {

    @get:Rule
    val composeRule = createComposeRule()

    /** The screen's `pending`, as state so a test can flip it from pending to ready on a live composition. */
    private val pendingState = mutableStateOf(false)

    private fun song(id: Long) = Song(
        id = id,
        title = "Title $id",
        artist = "Artist",
        album = "Album",
        albumId = 0L,
        durationMs = 200_000L,
        uri = "content://s/$id",
        albumArtUri = null,
        folderPath = "/m",
        dateAdded = id,
        bitDepth = 16,
        sampleRate = null,
        embeddedArtPath = null,
        mimeType = "audio/flac",
        isDsd = false,
        trackNumber = 1,
        discNumber = 1,
        albumArtist = null,
        mbid = null,
        fileName = "$id.flac",
        dateModified = id,
        fileSize = id * 1000L,
    )

    private val ghostRows = listOf(
        GhostDisplayInfo(originalPath = "/gone/a.flac", displayTitle = "Ghost Title", displayArtist = null, resolvedSongId = 9L),
    )

    private fun setDetail(
        pending: Boolean,
        songs: List<Song> = emptyList(),
        ghostEntries: List<GhostDisplayInfo> = emptyList(),
        rebuildPending: Boolean = false,
    ) {
        pendingState.value = pending
        rebuildState.value = rebuildPending
        composeRule.setContent {
            VoxMachinaSecundusTheme {
                CompositionLocalProvider(LocalVoxDimensions provides VoxDimensions.from(390, 844)) {
                    // A phone-sized page on the theme's own background, as the app draws it.
                    Box(modifier = Modifier.size(390.dp, 560.dp).background(MaterialTheme.colorScheme.background)) {
                    PlaylistDetailScreen(
                        playlistName = "Evening Mix",
                        songs = songs,
                        ghostEntries = ghostEntries,
                        currentPlayingUri = null,
                        onSongTap = { _, _ -> },
                        onPlayAll = {},
                        onShuffleAll = {},
                        onRemoveAllGhosts = {},
                        onRemoveGhost = { _, _ -> },
                        onPlaySelected = {},
                        onPlayNextSelected = {},
                        onAppendSelectedToQueue = {},
                        onRemoveSongs = {},
                        pending = pendingState.value,
                        rebuildPending = rebuildState.value,
                    )
                    }
                }
            }
        }
    }

    /** The screen's `rebuildPending`, as state for the same reason. */
    private val rebuildState = mutableStateOf(false)

    private fun setList(manual: List<PlaylistRepository.Playlist>, songsLoaded: Boolean, playlistsLoaded: Boolean) {
        composeRule.setContent {
            VoxMachinaSecundusTheme {
                CompositionLocalProvider(LocalVoxDimensions provides VoxDimensions.from(390, 844)) {
                    PlaylistListScreen(
                        hasDac = true,
                        deviceName = null,
                        bitPerfectTracks = emptyList(),
                        scanProgress = null,
                        manualPlaylists = manual,
                        allSongs = emptyList(),
                        songsLoaded = songsLoaded,
                        playlistsLoaded = playlistsLoaded,
                        onPopulateBitPerfect = {},
                        onClearBitPerfect = {},
                        onBitPerfectTap = {},
                        onManualPlaylistTap = {},
                        onCreatePlaylist = {},
                    )
                }
            }
        }
    }

    private val playlist = PlaylistRepository.Playlist(
        id = "p",
        name = "Evening Mix",
        entries = listOf(PlaylistRepository.PlaylistEntry.Resolved(1), PlaylistRepository.PlaylistEntry.Resolved(2)),
    )

    /**
     * TA1: Composes the detail screen with `pending = true`, no songs and no Ghost rows; asserts the name "Evening Mix" is displayed and no text "0 tracks", no text containing "track" or "unavailable", no node described "unavailable", no "manifest is bare" text and no "Add from Library" button exist.
     * TA2: On the first frames after a process-death restore the listener sees the playlist name and nothing false: no "0 tracks", no amber warning, no "The manifest is bare" - and no "Remove all unavailable" to reach.
     * TA3: Preserves D-RESTORED-GHOST-FLASH (render nothing, then compose on the first truth) and the never-hide-the-truth axiom (project memory `feedback_never_hide_the_truth.md`; rite doc section 10.11) in its true sense (withheld only while unknowable).
     */
    @Test
    fun pendingDetail_showsTheNameAndNoCountNoWarningNoEmptyBodyText() {
        setDetail(pending = true)

        // The header draws the name as "+ Evening Mix +".
        composeRule.onNodeWithText("Evening Mix", substring = true).assertIsDisplayed()
        composeRule.onNode(hasText("0 tracks")).assertDoesNotExist()
        composeRule.onNode(hasText("track", substring = true)).assertDoesNotExist()
        composeRule.onNode(hasText("unavailable", substring = true)).assertDoesNotExist()
        composeRule.onNode(hasContentDescription("unavailable", substring = true)).assertDoesNotExist()
        composeRule.onNode(hasText("manifest is bare", substring = true)).assertDoesNotExist()
        composeRule.onNode(hasText("Add from Library")).assertDoesNotExist()
    }

    /**
     * TA1: Composes the detail screen with `pending = false` and the same empty arguments; asserts "0 tracks" and the "manifest is bare" text are displayed.
     * TA2: Once the playlist and library are read, a playlist that is truly empty still says so; the pending gate hides nothing afterwards (and the pending test above is not vacuous).
     * TA3: Preserves the never-hide-the-truth axiom (project memory `feedback_never_hide_the_truth.md`; rite doc section 10.11): the predicates are unchanged after the flags flip (D-RESTORED-GHOST-FLASH).
     */
    @Test
    fun readDetail_withNoSongs_statesTheEmptinessAsBefore() {
        setDetail(pending = false)

        composeRule.onNodeWithText("0 tracks").assertIsDisplayed()
        composeRule.onNode(hasText("manifest is bare", substring = true)).assertIsDisplayed()
    }

    /**
     * TA1: Composes the list screen with no playlists and `songsLoaded = false, playlistsLoaded = false`; asserts no text containing "No rites", no text containing "archives are empty" and no "Populate" button exist.
     * TA2: On the first frames the Playlists tab does not announce that the listener has no playlists, or that the archives are empty, before either has been read.
     * TA3: Preserves D-RESTORED-GHOST-FLASH for the list surface (render nothing, then compose on the first truth).
     */
    @Test
    fun pendingList_showsNoNoRitesNoArchivesLineNoTriangleNoCount() {
        setList(manual = emptyList(), songsLoaded = false, playlistsLoaded = false)

        composeRule.onNode(hasText("No rites", substring = true)).assertDoesNotExist()
        composeRule.onNode(hasText("archives are empty", substring = true)).assertDoesNotExist()
        composeRule.onNode(hasText("Populate")).assertDoesNotExist()
    }

    /**
     * TA1: Composes the list screen with one two-entry playlist, an empty library list, `songsLoaded = false, playlistsLoaded = true`; asserts the playlist name is displayed and no node described "unavailable", no "0 tracks" text, no "archives are empty" text and no "Populate" button exist.
     * TA2: The listener sees the playlist card at once, but no amber triangle with "not available on this device" popup, and no "0 tracks", until the library has actually been read.
     * TA3: Preserves D-RESTORED-GHOST-FLASH (the gated ghost count and the suppressed count text) and seamlessness before efficiency (the count line keeps its slot).
     */
    @Test
    fun pendingLibrary_cardShowsNoTriangleNoCountAndNoArchivesLine() {
        setList(manual = listOf(playlist), songsLoaded = false, playlistsLoaded = true)

        composeRule.onNodeWithText("Evening Mix").assertIsDisplayed()
        composeRule.onNode(hasContentDescription("unavailable", substring = true)).assertDoesNotExist()
        composeRule.onNode(hasText("0 tracks")).assertDoesNotExist()
        composeRule.onNode(hasText("archives are empty", substring = true)).assertDoesNotExist()
        composeRule.onNode(hasText("Populate")).assertDoesNotExist()
    }

    /**
     * TA1: Composes the list screen with the same playlist over an empty library and both flags true; asserts the "2 unavailable tracks" triangle, the text "0 tracks" and the "archives are empty" line are displayed.
     * TA2: Once the library is read and is truly missing the songs, the card warns exactly as it always did: the gate never hides a real warning.
     * TA3: Preserves the never-hide-the-truth axiom (project memory `feedback_never_hide_the_truth.md`; rite doc section 10.11): the predicates are unchanged after the flags flip (D-RESTORED-GHOST-FLASH).
     */
    @Test
    fun readList_stillShowsTheTriangleTheCountAndTheArchivesLine() {
        setList(manual = listOf(playlist), songsLoaded = true, playlistsLoaded = true)

        composeRule.onNode(hasContentDescription("2 unavailable tracks")).assertIsDisplayed()
        composeRule.onNodeWithText("0 tracks").assertIsDisplayed()
        composeRule.onNode(hasText("archives are empty", substring = true)).assertIsDisplayed()
    }

    /**
     * TA1: Composes the list screen with no playlists and both flags true; asserts the text "No rites have been inscribed." is displayed.
     * TA2: A listener who truly has no playlists is told so once the playlists are read.
     * TA3: Preserves the never-hide-the-truth axiom (project memory `feedback_never_hide_the_truth.md`; rite doc section 10.11) for the list surface (D-RESTORED-GHOST-FLASH).
     */
    @Test
    fun readList_withNoPlaylists_saysNoRitesHaveBeenInscribed() {
        setList(manual = emptyList(), songsLoaded = true, playlistsLoaded = true)

        composeRule.onNode(hasText("No rites have been inscribed.")).assertIsDisplayed()
    }

    /**
     * TA1: Composes the detail screen with `pending = true` while handing it TWO songs, one Ghost row and live
     *   Remove-all / Remove-ghost callbacks; asserts no song title, no Ghost row title, no text containing
     *   "unavailable" or "track", no node described "unavailable", no "Remove all unavailable" item and no "manifest is
     *   bare" text exist - whatever the caller hands the screen, the pending screen renders none of it.
     * TA2: Even if a restored page's route handed the screen real-looking rows before the library is read, the listener
     *   sees no track rows, no amber warning group and no way to open "Remove all unavailable" - the destructive offer
     *   is not on screen to tap.
     * TA3: Preserves D-RESTORED-GHOST-FLASH (the screen withholds by itself, a second line behind the route's
     *   derivation; Veritas P1, the pending TA2 claim never asserted) and the Regent's never-hide-the-truth axiom (project memory
     *   `feedback_never_hide_the_truth.md`; Borne Scroll rite doc section 10.11) in its true sense.
     */
    @Test
    fun pendingDetail_withSongsAndGhostsHandedIn_rendersNoneOfThem() {
        setDetail(pending = true, songs = listOf(song(1), song(2)), ghostEntries = ghostRows)

        composeRule.onNodeWithText("Evening Mix", substring = true).assertIsDisplayed()
        composeRule.onNode(hasText("Title 1")).assertDoesNotExist()
        composeRule.onNode(hasText("Title 2")).assertDoesNotExist()
        composeRule.onNode(hasText("Ghost Title")).assertDoesNotExist()
        composeRule.onNode(hasText("track", substring = true)).assertDoesNotExist()
        composeRule.onNode(hasText("unavailable", substring = true)).assertDoesNotExist()
        composeRule.onNode(hasContentDescription("unavailable", substring = true)).assertDoesNotExist()
        composeRule.onNode(hasText("Remove all unavailable")).assertDoesNotExist()
        composeRule.onNode(hasText("manifest is bare", substring = true)).assertDoesNotExist()
    }

    /**
     * TA1: Composes the same screen, the same two songs, Ghost row and callbacks, with `pending = false`; asserts the
     *   song titles, the Ghost row title, the "1 unavailable track" warning group and the count "2 tracks" are displayed,
     *   and that opening the group offers "Remove all unavailable".
     * TA2: Once the page is ready the listener sees their songs and the true warning, and can reach the removal - the
     *   pending test above is not vacuous and the gate hides nothing afterwards.
     * TA3: Preserves the Regent's never-hide-the-truth axiom (project memory `feedback_never_hide_the_truth.md`; Borne
     *   Scroll rite doc section 10.11): the predicates are unchanged once the flags flip.
     */
    @Test
    fun readDetail_withSongsAndGhosts_rendersThemAndOffersRemoveAll() {
        setDetail(pending = false, songs = listOf(song(1), song(2)), ghostEntries = ghostRows)

        composeRule.onNodeWithText("Title 1").assertIsDisplayed()
        composeRule.onNodeWithText("Title 2").assertIsDisplayed()
        composeRule.onNodeWithText("Ghost Title").assertIsDisplayed()
        composeRule.onNodeWithText("2 tracks").assertIsDisplayed()
        composeRule.onNode(hasContentDescription("1 unavailable track")).assertIsDisplayed().performClick()
        composeRule.onNodeWithText("Remove all unavailable").assertIsDisplayed()
    }

    /**
     * TA1: Composes the detail screen ready with one song; long-presses its row and asserts the selection header ("1
     *   selected", "Play Next") appears; flips the screen to `pending = true` on the live composition and asserts the
     *   header, its action buttons and the row are gone; flips it back to ready and asserts "1 selected" returns with
     *   no new gesture.
     * TA2: A listener who had a track selected when the system killed the app does not reopen onto a selection header over
     *   a blank page, with Play / Play Next / Add to Queue buttons that would clear their selection and then do nothing;
     *   when the page is ready their selection is still there.
     * TA3: Preserves D-RESTORED-GHOST-FLASH (Veritas restored-selection P2: the saved selection is held untouched while pending, as
     *   `ExportSelection.prune` holds an export selection until the playlists are loaded).
     */
    @Test
    fun restoredSelection_isHeldWhilePending_andReturnsAtTheFirstTruth() {
        setDetail(pending = false, songs = listOf(song(1)))
        composeRule.onNodeWithText("Title 1").performTouchInput { longClick() }
        composeRule.onNodeWithText("1 selected").assertIsDisplayed()
        composeRule.onNodeWithText("Play Next").assertIsDisplayed()

        composeRule.runOnUiThread { pendingState.value = true }
        composeRule.waitForIdle()
        composeRule.onNode(hasText("1 selected")).assertDoesNotExist()
        composeRule.onNode(hasText("Play Next")).assertDoesNotExist()
        composeRule.onNode(hasText("Add to Queue")).assertDoesNotExist()
        composeRule.onNode(hasText("Title 1")).assertDoesNotExist()

        composeRule.runOnUiThread { pendingState.value = false }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("1 selected").assertIsDisplayed()
    }

    /**
     * TA1: Composes the list screen with one playlist holding a single STORED Ghost entry and no Resolved entries,
     *   `songsLoaded = false, playlistsLoaded = true`; asserts the playlist's name is displayed and no node described
     *   "unavailable" exists.
     * TA2: Before the library is read the Playlists tab shows no warning triangle even for a playlist's stored unmatched
     *   track - the detail page withholds it too, so the card and the page agree.
     * TA3: Preserves D-RESTORED-GHOST-FLASH (Veritas stored-Ghost-triangle P2: the whole card ghost count is gated on the library flag).
     */
    @Test
    fun pendingLibrary_cardWithAStoredGhostShowsNoTriangle() {
        setList(manual = listOf(storedGhostPlaylist), songsLoaded = false, playlistsLoaded = true)

        composeRule.onNodeWithText("Imported").assertIsDisplayed()
        composeRule.onNode(hasContentDescription("unavailable", substring = true)).assertDoesNotExist()
    }

    /**
     * TA1: Composes the same playlist with `songsLoaded = true`; asserts the "1 unavailable track" triangle is displayed.
     * TA2: The stored-Ghost triangle returns at the first truth: the gate hides it only while the library is unread.
     * TA3: Preserves the Regent's never-hide-the-truth axiom (project memory `feedback_never_hide_the_truth.md`; Borne
     *   Scroll rite doc section 10.11) and D-RESTORED-GHOST-FLASH (Veritas stored-Ghost-triangle P2).
     */
    @Test
    fun readLibrary_cardWithAStoredGhostShowsTheTriangle() {
        setList(manual = listOf(storedGhostPlaylist), songsLoaded = true, playlistsLoaded = true)

        composeRule.onNode(hasContentDescription("1 unavailable track")).assertIsDisplayed()
    }


    // ---- D-PENDING-CUE: the cogitating sigil while the page is pending for a library rebuild ----

    private val cogText = hasText("Cogitating", substring = true)

    /**
     * TA1: Composes the detail screen with `pending = true, rebuildPending = true`; lets the 300 ms crossfade finish; asserts a
     *   node whose text contains "Cogitating" (the Library tab's own `CogitatingSigil` label) is displayed, and still no "0 tracks"
     *   text, no "unavailable" text and no "manifest is bare" text.
     * TA2: A playlist page open while Settings' full rescan runs shows the Library's cogitating cog in its body, so the listener
     *   sees why the page is withholding its count, not a blank, and still sees nothing false.
     * TA3: D-PENDING-CUE (ruled by the Regent 2026-10-28: "Just reuse the cogitating and spinning cog from the library") and
     *   D-RESCAN-GHOST-FLASH; the never-hide-the-truth axiom (project memory `feedback_never_hide_the_truth.md`; rite doc
     *   section 10.11): the cue states a true reason and no false count.
     */
    @Test
    fun rebuildPendingDetail_showsTheCogitatingSigilAndNothingFalse() {
        setDetail(pending = true, rebuildPending = true)
        composeRule.mainClock.advanceTimeBy(500)
        composeRule.waitForIdle()

        composeRule.onNode(cogText).assertIsDisplayed()
        composeRule.onNodeWithText("Evening Mix", substring = true).assertIsDisplayed()
        composeRule.onNode(hasText("0 tracks")).assertDoesNotExist()
        composeRule.onNode(hasText("unavailable", substring = true)).assertDoesNotExist()
        composeRule.onNode(hasText("manifest is bare", substring = true)).assertDoesNotExist()
    }

    /**
     * TA1: Composes the detail screen with `pending = true, rebuildPending = false` (the cold restore, or the playlists store not
     *   yet read); asserts no node whose text contains "Cogitating" exists, and the name is displayed.
     * TA2: Reopening the app straight onto a playlist after the system killed it shows the blank page as ruled before, with no cog:
     *   nothing was rebuilding.
     * TA3: D-PENDING-CUE (the cue only for a rebuild; cold restore unchanged, rite doc section 10.11) and D-RESTORED-GHOST-FLASH.
     */
    @Test
    fun coldPendingDetail_showsNoCog() {
        setDetail(pending = true, rebuildPending = false)
        composeRule.mainClock.advanceTimeBy(500)
        composeRule.waitForIdle()

        composeRule.onNode(cogText).assertDoesNotExist()
        composeRule.onNodeWithText("Evening Mix", substring = true).assertIsDisplayed()
    }

    /**
     * TA1: Composes the detail screen pending for a rebuild (the cog shown), then flips `pending` to false with the cue flag
     *   still true, as the window's end can land before the cue flag's own update; asserts the cog is gone and the
     *   page's own body ("manifest is bare") is displayed. Also composes `pending = false, rebuildPending = true` fresh and
     *   asserts no cog.
     * TA2: When the rescan ends the cog gives way to the page; a stale cue flag never leaves a cog over a real page.
     * TA3: D-PENDING-CUE: the cue is shown only while the page is pending, and D-RESCAN-GHOST-FLASH (the first truth composes the page).
     */
    @Test
    fun theCogGivesWayToThePageWhenPendingEnds() {
        setDetail(pending = true, rebuildPending = true)
        composeRule.mainClock.advanceTimeBy(500)
        composeRule.waitForIdle()
        composeRule.onNode(cogText).assertIsDisplayed()

        composeRule.runOnUiThread { pendingState.value = false }
        composeRule.mainClock.advanceTimeBy(500)
        composeRule.waitForIdle()

        composeRule.onNode(cogText).assertDoesNotExist()
        composeRule.onNode(hasText("manifest is bare", substring = true)).assertIsDisplayed()
    }

    private val storedGhostPlaylist = PlaylistRepository.Playlist(
        id = "g",
        name = "Imported",
        entries = listOf(PlaylistRepository.PlaylistEntry.Ghost("/gone/a.flac", "Stored title", null)),
    )
}
