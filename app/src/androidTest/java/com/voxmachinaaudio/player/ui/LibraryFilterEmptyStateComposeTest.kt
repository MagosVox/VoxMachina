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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.voxmachinaaudio.player.data.SortMode
import com.voxmachinaaudio.player.ui.components.FilterState
import com.voxmachinaaudio.player.ui.screens.LibraryScreen
import com.voxmachinaaudio.player.ui.screens.TracksUiModel
import com.voxmachinaaudio.player.ui.theme.VoxMachinaSecundusTheme
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions
import com.voxmachinaaudio.player.ui.util.VoxDimensions
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Instrumented Compose UI test for the filter-induced empty-result state
 * (Rite of the Discerning Sieve Gate 4).
 *
 * ## TA1 (what is tested)
 * [LibraryScreen] empty-state branch ordering: when `songs` is empty AND `filterState` is
 * non-empty, the `FilterEmptyState` composable renders (not the generic `EmptyLibraryState`).
 * Also tests that the "Clear all" CTA in `FilterEmptyState` triggers the `onClearAllFilters`
 * callback and that the filter pill is visible with active-filter label above the empty state.
 *
 * ## TA2 (user-observable behavior protected)
 * - When an active filter narrows the Tracks tab to zero results, the user sees a "No tracks
 *   match these filters" message with a "Clear all" button — a clear escape path.
 * - The filter pill above (`Filters · N`) remains visible, confirming the filter is active.
 * - Tapping "Clear all" resets the filter — the user returns to the unfiltered list.
 * - The generic "empty library" permission prompt does NOT appear when the empty state is
 *   filter-induced (would confuse the user into thinking their library is empty).
 *
 * ## TA3 (semantics preserved)
 * - Locked Geometricus Ruling #6: filter pill stays visible above the empty state.
 * - Locked Geometricus Ruling #12: CTA wording is "Clear all".
 * - `registry.E2`: filter-induced empty state is distinct from the Library empty state;
 *   no permission prompt, no "grant and rescan" CTA.
 * - Empty-state branch ordering invariant (Gate 4 Logis [P1]): filtered-empty precedes
 *   generic empty in the `when` expression.
 * - `Doctrine/test_attestation_charter.md` TA1/TA2/TA3 declared.
 *
 * Rite of the Discerning Sieve — Gate 4 (Logis [P0] path-level proof artifact).
 */
@RunWith(AndroidJUnit4::class)
class LibraryFilterEmptyStateComposeTest {

    @get:Rule
    val composeRule = createComposeRule()

    /**
     * TA1: FilterEmptyState renders when songs is empty + filterState non-empty.
     * TA2: User sees "Nothing in the Archives answers these filters." + "Clear all" CTA + "Filters · 1" pill.
     * TA3: Branch ordering: filtered-empty renders before generic empty; permission prompt absent.
     */
    @Test
    fun tracksTab_filterEmpty_rendersFilterEmptyState_notGenericEmptyState() {
        // Active filter (FLAC only) + no matching songs
        val activeFilter = FilterState(formats = setOf("audio/flac"))

        composeRule.setContent {
            VoxMachinaSecundusTheme {
                CompositionLocalProvider(LocalVoxDimensions provides VoxDimensions.from(390, 844)) {
                    LibraryScreen(
                        songs = emptyList(),          // filtered to zero
                        libraryFeedSongs = emptyList(),
                        currentPlayingUri = null,
                        sortMode = SortMode.TITLE,
                        onSortModeChanged = {},
                        onSongTap = { _, _ -> },
                        onSongLongPress = {},
                        onPlayAll = {},
                        onShuffleAll = {},
                        tracksUiModel = TracksUiModel.EMPTY,
                        hasMediaPermission = true,
                        libraryScanCompleted = true,
                        filterState = activeFilter,
                        onFilterPillTap = {},
                    )
                }
            }
        }
        composeRule.waitForIdle()

        // Filter-induced empty message must be visible
        composeRule.onNodeWithText("Nothing in the Archives answers these filters.").assertIsDisplayed()

        // "Clear all" CTA must be visible
        composeRule.onNodeWithText("Clear all").assertIsDisplayed()

        // Filter pill must be visible above (with active-filter label)
        composeRule.onNodeWithText("Filters · 1").assertIsDisplayed()

        // Generic empty library state must NOT render (no permission/scan prompts)
        composeRule.onNodeWithText("Grant and Rescan").assertDoesNotExist()
        composeRule.onNodeWithText("Scanning your library").assertDoesNotExist()
    }

    /**
     * TA1: Tapping "Clear all" in FilterEmptyState invokes the onClearAllFilters callback.
     * TA2: User taps "Clear all" and the filter is reset — the empty state is replaced
     *      by the full tracks list on the next recomposition.
     * TA3: Locked Ruling #12: "Clear all" CTA triggers filter reset, consistent with the
     *      dialog's Clear all action. Branch ordering: after reset, filterState.isEmpty()
     *      is true — the filtered-empty branch is no longer taken.
     */
    @Test
    fun tracksTab_filterEmpty_clearAllCta_invokesOnClearAllFilters() {
        var filterState by mutableStateOf(FilterState(formats = setOf("audio/flac")))
        var clearAllInvoked = false

        composeRule.setContent {
            VoxMachinaSecundusTheme {
                CompositionLocalProvider(LocalVoxDimensions provides VoxDimensions.from(390, 844)) {
                    LibraryScreen(
                        songs = emptyList(),
                        libraryFeedSongs = emptyList(),
                        currentPlayingUri = null,
                        sortMode = SortMode.TITLE,
                        onSortModeChanged = {},
                        onSongTap = { _, _ -> },
                        onSongLongPress = {},
                        onPlayAll = {},
                        onShuffleAll = {},
                        tracksUiModel = TracksUiModel.EMPTY,
                        hasMediaPermission = true,
                        libraryScanCompleted = true,
                        filterState = filterState,
                        onFilterPillTap = {},
                        onClearAllFilters = {
                            clearAllInvoked = true
                            filterState = FilterState()   // simulate ViewModel reset
                        },
                    )
                }
            }
        }
        composeRule.waitForIdle()

        // Tap "Clear all" CTA inside FilterEmptyState
        composeRule.onNodeWithText("Clear all").performClick()
        composeRule.waitForIdle()

        assertTrue("onClearAllFilters must be invoked when 'Clear all' is tapped", clearAllInvoked)

        // After reset, filterState is empty — FilterEmptyState must no longer render
        // (filter-induced empty branch predicate `!filterState.isEmpty()` is now false)
        composeRule.onNodeWithText("Nothing in the Archives answers these filters.").assertDoesNotExist()
    }

    /**
     * TA1: When Apply is tapped in the dialog with a filter that yields zero tracks, the
     *      dialog dismisses first and then FilterEmptyState renders with the pill visible.
     * TA2: User applies a filter that matches no tracks — dialog closes, they see the empty
     *      state with the "Filters · N" pill and "Clear all" escape. No modal-on-modal warning.
     * TA3: Locked Geometricus Ruling #7: dialog dismisses first on apply-to-zero (no
     *      in-dialog "0 tracks — apply anyway?" modal). FilterEmptyState renders after dismiss.
     */
    @Test
    fun applyToZero_dialogDismissesFirst_thenFilterEmptyStateRenders() {
        var filterState by mutableStateOf(FilterState())
        var dialogDraft: FilterState? by mutableStateOf(FilterState(formats = setOf("audio/flac")))

        composeRule.setContent {
            VoxMachinaSecundusTheme {
                CompositionLocalProvider(LocalVoxDimensions provides VoxDimensions.from(390, 844)) {
                    LibraryScreen(
                        songs = emptyList(),        // zero tracks — filter-induced empty
                        libraryFeedSongs = emptyList(),
                        currentPlayingUri = null,
                        sortMode = SortMode.TITLE,
                        onSortModeChanged = {},
                        onSongTap = { _, _ -> },
                        onSongLongPress = {},
                        onPlayAll = {},
                        onShuffleAll = {},
                        tracksUiModel = TracksUiModel.EMPTY,
                        hasMediaPermission = true,
                        libraryScanCompleted = true,
                        filterState = filterState,
                        onFilterPillTap = { dialogDraft = filterState },
                        dialogDraft = dialogDraft,
                        onFilterDialogApply = { state ->
                            filterState = state
                            dialogDraft = null   // dialog closes immediately on Apply
                        },
                        onFilterDialogDismiss = { dialogDraft = null },
                    )
                }
            }
        }
        composeRule.waitForIdle()

        // Dialog is open (dialogDraft non-null)
        composeRule.onNodeWithText("Apply").assertIsDisplayed()

        // Tap Apply — dialog commits and closes; empty state renders
        composeRule.onNodeWithText("Apply").performClick()
        composeRule.waitForIdle()

        // Dialog must be dismissed — Apply button from the dialog gone
        // (The "Clear all" that remains is the FilterEmptyState CTA, not the dialog button)
        composeRule.onNodeWithText("+ Filters +").assertDoesNotExist()

        // FilterEmptyState must render with the pill visible
        composeRule.onNodeWithText("Nothing in the Archives answers these filters.").assertIsDisplayed()
        composeRule.onNodeWithText("Filters · 1").assertIsDisplayed()
    }
}
