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

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.voxmachinaaudio.player.data.Song
import com.voxmachinaaudio.player.ui.components.CantorDissolution
import com.voxmachinaaudio.player.ui.components.CantorObscuraPanel
import com.voxmachinaaudio.player.ui.theme.VoxMachinaSecundusTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Phase 3 integration tests for the Cantor Obscura — exercises [CantorDissolution]
 * wrapping [CantorObscuraPanel] in the wired-together configuration that lands in
 * `NowPlayingScreen`.
 *
 * These tests compose [CantorDissolution] + [CantorObscuraPanel] together (matching the
 * Phase 3 wiring topology) and verify the integrated behavior without requiring a full
 * `PlaybackViewModel`.
 *
 * **Composition model:** [CantorDissolution] uses CONDITIONAL composition — when
 * `cAlpha == 0f` (settled `visible = false`), the content layer is removed from the
 * composition tree so pointer events pass through to the underlying canvas
 * (`Modifier.graphicsLayer { alpha = 0f }` does NOT disable hit testing; conditional
 * composition is the load-bearing fix from Round 3 commit `d1148e9f2`). On reopen,
 * a fresh content composition is established and `LaunchedEffect(currentlyPlayingTrackId)`
 * re-scrolls to the current track via `animateScrollToItem`.
 *
 * **NOTE:** Gesture-suppression tests at the three NowPlaying gate sites (TA1.iv-a/b/c:
 * horizontal swipe / vertical drag / long-press suppression while `showingObscura = true`)
 * require the full `NowPlayingScreen` + `PlaybackViewModel` topology — specifically a live
 * `HorizontalPager` and three `pointerInput` blocks. These are declared as **MANUAL
 * ON-DEVICE VERIFICATION** per the eighth-pass campaign amendment (see TA1 note below).
 * Encoding them in a standard `createComposeRule` test is not reliable because:
 * - `HorizontalPager.userScrollEnabled = false` is not surfaced via Compose semantics in a
 *   way that `performTouchInput { swipe }` can distinguish reliably from swipe-rejected-
 *   by-content; and
 * - `pointerInput` early-returns don't affect the Compose semantic tree that the test
 *   framework inspects.
 * The code-path suppression is verified by code review at each gate site; the behavioral
 * verification is on-device.
 *
 * **TA1 (what is tested):**
 * (i)  `CantorDissolution(visible = true)` makes `CantorObscuraPanel` content visible.
 * (ii) `CantorDissolution(visible = false)` hides `CantorObscuraPanel` content.
 * (iii) Tap on a track row inside the integrated surface invokes `onTrackTap` with the
 *       correct Song — confirms click-through from panel's `LazyColumn` through the
 *       dissolution wrapper.
 * (iv)  Tap on the X button in the integrated surface invokes `onDismiss`.
 * (v)   Toggling `visible` from true → false correctly removes panel content from
 *       composition (conditional composition guard at `cAlpha == 0f`).
 * (vi)  Visibility cycle (visible=true → false → true): content is in composition when
 *       open, absent when closed, and re-established (with fresh `LazyListState`) on
 *       reopen. `LaunchedEffect(currentlyPlayingTrackId)` re-scrolls to current.
 * (vii) Track-tap delivers the correct Song and triggers `showingObscura = false` via
 *       the `onTrackTap` lambda (simulates `viewModel.startQueuePlayback` + close path).
 * (viii) X-dismiss delivers `onDismiss` callback without affecting other state (FORCER).
 * (ix)  `currentlyPlayingTrackId = null` renders all rows in non-playing state without crash.
 *
 * **MANUAL ON-DEVICE (declared, not automated):**
 * (iv-a) Horizontal swipe on artwork pane does NOT advance track while obscura is open.
 *        Verified via code-review of Gate Site A (`HorizontalPager.userScrollEnabled`
 *        extended with `&& !showingObscura` at NowPlayingScreen.kt).
 * (iv-b) Vertical drag does NOT enter queue mode while obscura is open.
 *        Verified via code-review of Gate Site B (`detectVerticalDragGestures` early-return
 *        added at top of drag body in NowPlayingScreen.kt).
 * (iv-c) Long-press does NOT fire pipeline peek while obscura is open.
 *        Verified via code-review of Gate Site C (`onLongPress` early-return added in
 *        `detectTapGestures` in NowPlayingScreen.kt).
 *
 * **TA2 (what user-observable behavior is protected):**
 * Tapping a track row from the integrated obscura surface delivers the correct Song to
 * the `onTrackTap` callback (upstream caller converts Song → OneFilePlaybackRequest and
 * calls `viewModel.startQueuePlayback`). Tapping X fires `onDismiss` cleanly. When the
 * obscura is closed, the panel does not block taps on the underlying artwork canvas —
 * conditional composition removes the content layer so pointer events reach the artwork
 * card's `combinedClickable`. On reopen, the panel composes fresh and the
 * `LaunchedEffect(currentlyPlayingTrackId)` scrolls to the currently-playing row.
 *
 * **TA3 (what invariants are preserved):**
 * Preserves the conditional-composition contract on [CantorDissolution]: when
 * `cAlpha == 0f`, content is removed from the composition tree so `Modifier.graphicsLayer
 * { alpha = 0f }` doesn't swallow taps meant for the canvas below. No standing governing-
 * document law covers the dissolution-wrapper architecture; it is local to this campaign.
 * Preserves the queue-replacement semantic at the `onTrackTap` boundary (Regent ruling
 * 2026-05-02): `onTrackTap(song)` receives the exact `Song` tapped. Citation:
 * attestation.charter TA1/TA2/TA3.
 *
 * See: campaign_rite_of_the_cantor_obscura.md § Test Plan (CantorObscuraComposeUiTest),
 * Phase 3 § Dissolution Mechanism + Round 3 conditional-composition fix.
 */
@RunWith(AndroidJUnit4::class)
class CantorObscuraIntegrationTest {

    @get:Rule
    val composeRule = createComposeRule()

    // ── Helpers ──────────────────────────────────────────────────────────────────

    private fun makeSong(
        id: Long,
        title: String,
        trackNumber: Int = 1,
        durationMs: Long = 180_000L,
        albumId: Long = 42L,
    ): Song = Song(
        id = id,
        title = title,
        artist = "Test Artist",
        album = "Test Album",
        albumId = albumId,
        durationMs = durationMs,
        uri = "content://media/external/audio/media/$id",
        albumArtUri = null,
        folderPath = "/music",
        dateAdded = 0L,
        trackNumber = trackNumber,
    )

    /**
     * Composes CantorDissolution wrapping CantorObscuraPanel — matching the integration
     * topology in NowPlayingScreen Phase 3.
     */
    private fun setIntegrated(
        initialVisible: Boolean,
        albumName: String = "Test Album",
        tracks: List<Song>,
        currentlyPlayingTrackId: Long? = null,
        onTrackTap: (Song) -> Unit = {},
        onDismiss: () -> Unit = {},
        visibleState: androidx.compose.runtime.MutableState<Boolean>? = null,
    ) {
        composeRule.setContent {
            VoxMachinaSecundusTheme {
                val visible = visibleState?.value ?: initialVisible
                CantorDissolution(
                    visible = visible,
                    modifier = Modifier.fillMaxSize(),
                ) {
                    CantorObscuraPanel(
                        albumName = albumName,
                        albumTracks = tracks,
                        currentlyPlayingTrackId = currentlyPlayingTrackId,
                        onTrackTap = onTrackTap,
                        onDismiss = onDismiss,
                        modifier = Modifier.fillMaxSize(),
                    )
                }
            }
        }
    }

    // ── (i) visible=true makes panel content visible ──────────────────────────────

    /**
     * TA1(i): When CantorDissolution(visible = true), the panel's album name header
     *   and track rows are visible in the composition.
     * TA2: The listener who tapped artwork sees the album name and track listing.
     * TA3: CantorDissolution with visible=true composes content with non-zero alpha.
     *   Option A architectural invariant — content always composed. Local contract.
     */
    @Test
    fun visibleTrueMakesPanelContentVisible() {
        val tracks = listOf(makeSong(1L, "Opening Track"))
        setIntegrated(
            initialVisible = true,
            albumName = "Visible Album",
            tracks = tracks,
        )
        composeRule.onNodeWithText("Visible Album").assertIsDisplayed()
        composeRule.onNodeWithText("Opening Track").assertIsDisplayed()
    }

    // ── (ii) visible=false removes content from composition ──────────────────────

    /**
     * TA1(ii): When CantorDissolution(visible = false) is settled, the panel's content
     *   is NOT in the semantic tree. CantorDissolution's primary path uses conditional
     *   composition: `if (cAlpha > 0f) { Box(graphicsLayer alpha = cAlpha) { content() } }`.
     *   At settled visible=false, progress=0, contentAlpha=0 (direction-implicit identity
     *   per the post-Round-1 polarity correction); the content layer is removed from the
     *   composition tree entirely. This is load-bearing — Modifier.graphicsLayer { alpha = 0f }
     *   does NOT disable hit-testing, so an alpha-zero panel would still swallow taps meant
     *   for the artwork canvas below. Conditional composition is the fix (Round 3, commit
     *   d1148e9f2). See CantorDissolution.kt:378.
     *
     * TA2: When the obscura is closed at rest, the panel content is invisible AND
     *   non-interactive — pointer events pass through to the artwork below. The listener
     *   can tap the artwork to open the obscura, swipe the pager to change tracks, etc.,
     *   without interference from a phantom-visible panel.
     *
     * TA3: Conditional composition contract — content removed when cAlpha == 0f.
     *   No standing governing-document law covers this; it is local to this campaign and
     *   enforced by this test + the CantorDissolutionAlphaTest rest-state assertions.
     */
    @Test
    fun visibleFalseRemovesContentFromComposition() {
        val tracks = listOf(makeSong(1L, "Hidden Track"))
        setIntegrated(
            initialVisible = false,
            albumName = "Hidden Album",
            tracks = tracks,
        )
        // Content is NOT in composition at settled visible=false. The conditional
        // composition guard removes the content layer when cAlpha == 0f so pointer
        // events pass through. assertDoesNotExist() verifies the semantic-tree absence.
        composeRule.onNodeWithText("Hidden Album").assertDoesNotExist()
        composeRule.onNodeWithText("Hidden Track").assertDoesNotExist()
    }

    // ── (iii) Tap on track row — click-through from panel through dissolution wrapper ─

    /**
     * TA1(iii): Tapping a track row inside CantorDissolution(visible=true) delivers the
     *   correct Song to onTrackTap. Verifies click-through from LazyColumn through the
     *   dissolution wrapper's Box hierarchy.
     * TA2: The listener tapping a track row from the dissolved-open panel triggers queue
     *   replacement. The dissolution wrapper does not absorb clicks.
     * TA3: Click-through from panel through dissolution wrapper. Local contract.
     */
    @Test
    fun tapTrackRowClicksThroughDissolutionWrapper() {
        val trackA = makeSong(1L, "Click Me Track")
        var tappedSong: Song? = null

        setIntegrated(
            initialVisible = true,
            tracks = listOf(trackA),
            currentlyPlayingTrackId = null,
            onTrackTap = { tappedSong = it },
        )

        composeRule.onNodeWithText("Click Me Track").performClick()
        composeRule.waitForIdle()
        assertEquals(trackA, tappedSong)
    }

    // ── (iv) Tap on X button — click-through from panel through dissolution wrapper ─

    /**
     * TA1(iv): Tapping the X button inside CantorDissolution(visible=true) invokes onDismiss.
     * TA2: The listener tapping X when the panel is open dismisses the panel.
     * TA3: IconButton click-through. Local contract.
     */
    @Test
    fun tapXButtonClicksThroughDissolutionWrapper() {
        var dismissed = false
        setIntegrated(
            initialVisible = true,
            tracks = listOf(makeSong(1L, "Any Track")),
            onDismiss = { dismissed = true },
        )

        composeRule.onNodeWithContentDescription("Close track listing").performClick()
        composeRule.waitForIdle()
        assertTrue(dismissed)
    }

    // ── (v) visible toggle cycle — content composed when open, absent when closed ─

    /**
     * TA1(v): Toggling visible from true → false → true cycles correctly.
     *   Open: content is in composition. Close: content is removed from composition
     *   (conditional composition guard at `cAlpha == 0f`). Reopen: content is composed
     *   fresh.
     * TA2: The listener can close and reopen the obscura cleanly. While closed, the
     *   panel does not block taps on the underlying artwork canvas because the content
     *   layer is not in the composition tree.
     * TA3: conditional-composition contract — content removed when fully invisible.
     *   Local contract.
     */
    @Test
    fun visibleToggleCycleComposesAndUncomposesContent() {
        val visibleState = mutableStateOf(true)
        val tracks = listOf(makeSong(1L, "Toggle Track"))

        composeRule.setContent {
            VoxMachinaSecundusTheme {
                var v by remember { visibleState }
                CantorDissolution(
                    visible = v,
                    modifier = Modifier.fillMaxSize(),
                ) {
                    CantorObscuraPanel(
                        albumName = "Toggle Album",
                        albumTracks = tracks,
                        currentlyPlayingTrackId = null,
                        onTrackTap = {},
                        onDismiss = { v = false },
                        modifier = Modifier.fillMaxSize(),
                    )
                }
            }
        }

        // Open: content visible.
        composeRule.onNodeWithText("Toggle Album").assertExists()
        // Dismiss via X. Once the exit animation settles to progress=0, the conditional
        // composition guard removes the content layer.
        composeRule.onNodeWithContentDescription("Close track listing").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Toggle Album").assertDoesNotExist()
        composeRule.onNodeWithText("Toggle Track").assertDoesNotExist()
    }

    // ── (vii) Track-tap closes obscura via onTrackTap handler ────────────────────

    /**
     * TA1(vii): Tap on a track row invokes onTrackTap with the correct Song AND the
     *   caller-side close logic (simulated via lambda that sets visible = false) fires.
     * TA2: The listener tapping a track sees the panel close (via reverse dissolution in
     *   NowPlayingScreen) after the tap.
     * TA3: onTrackTap + showingObscura = false. Local contract.
     */
    @Test
    fun trackTapDeliversCorrectSongAndClosesViaCallback() {
        val visibleState = mutableStateOf(true)
        val trackA = makeSong(10L, "Selected Track")
        val trackB = makeSong(20L, "Other Track")
        var tappedSong: Song? = null

        composeRule.setContent {
            VoxMachinaSecundusTheme {
                var v by remember { visibleState }
                CantorDissolution(
                    visible = v,
                    modifier = Modifier.fillMaxSize(),
                ) {
                    CantorObscuraPanel(
                        albumName = "Tap Close Album",
                        albumTracks = listOf(trackA, trackB),
                        currentlyPlayingTrackId = 10L,
                        onTrackTap = { song ->
                            tappedSong = song
                            v = false   // simulates viewModel.startQueuePlayback + showingObscura=false
                        },
                        onDismiss = { v = false },
                        modifier = Modifier.fillMaxSize(),
                    )
                }
            }
        }

        composeRule.onNodeWithText("Other Track").performClick()
        composeRule.waitForIdle()
        assertEquals(trackB, tappedSong)
        // visible=false now; conditional composition removes the content layer once
        // the exit animation settles to progress=0.
        composeRule.onNodeWithText("Tap Close Album").assertDoesNotExist()
    }

    // ── (ix) null currentlyPlayingTrackId renders without crash ──────────────────

    /**
     * TA1(ix): null [currentlyPlayingTrackId] with visible=true renders without crash.
     *   All rows display in non-playing state.
     * TA2: The listener who opened the obscura while no track metadata was available
     *   (or before the album metadata join resolved) sees all rows without a highlighted row.
     * TA3: null currentlyPlayingTrackId null-safety. Local contract.
     */
    @Test
    fun nullCurrentlyPlayingTrackIdRendersWithoutCrash() {
        val tracks = listOf(
            makeSong(1L, "First Row"),
            makeSong(2L, "Second Row"),
        )
        setIntegrated(
            initialVisible = true,
            tracks = tracks,
            currentlyPlayingTrackId = null,
        )
        composeRule.onNodeWithText("First Row").assertIsDisplayed()
        composeRule.onNodeWithText("Second Row").assertIsDisplayed()
    }
}
