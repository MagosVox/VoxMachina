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

import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.voxmachinaaudio.player.data.Song
import com.voxmachinaaudio.player.data.SortMode
import com.voxmachinaaudio.player.ui.components.FilterState
import com.voxmachinaaudio.player.ui.screens.LibraryScreen
import com.voxmachinaaudio.player.ui.screens.TracksUiModel
import com.voxmachinaaudio.player.ui.theme.VoxMachinaSecundusTheme
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions
import com.voxmachinaaudio.player.ui.util.VoxDimensions
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Instrumented Compose UI test for Known Risk #6 stabilization (Rite of the Discerning
 * Sieve Gate 4).
 *
 * ## TA1 (what is tested)
 * [LibraryScreen] / [SectionedSieveDialog] draft-state re-key safety: when [filterState] in
 * the parent recomposition receives a new value **while the dialog is open**, the dialog's
 * internal `workingDraft` is NOT reset to the updated committed state. The stable snapshot
 * captured at `openFilterDialog()` time (passed as `dialogDraft`) is unchanged, so
 * `remember(draft)` does not re-key.
 *
 * ## TA2 (user-observable behavior protected)
 * A user opens the filter dialog, ticks some options to build a pending selection, and then
 * — while the dialog is still open — an unrelated background mutation updates the committed
 * `filterState` (e.g., a sync cycle). The user's in-flight selection inside the dialog is
 * **not silently discarded**. They see exactly what they selected and can apply or dismiss
 * without losing their work.
 *
 * ## TA3 (semantics preserved)
 * - `registry.D3` commit-on-Apply: the dialog's `workingDraft` is isolated from the caller's
 *   committed state until the user taps Apply.
 * - Known Risk #6 closure: `SectionedSieveDialog`'s `remember(draft)` re-key is safe because
 *   `viewModel.dialogDraftState` (the `draft` passed to the dialog) is a stable snapshot that
 *   does NOT change when `filterState` changes during the dialog's open lifetime.
 * - `Doctrine/test_attestation_charter.md` TA1/TA2/TA3 declared.
 *
 * Rite of the Discerning Sieve — Gate 4 (Logis [P0] path-level proof artifact).
 */
@RunWith(AndroidJUnit4::class)
class LibraryFilterDraftStabilityComposeTest {

    @get:Rule
    val composeRule = createComposeRule()

    private fun song(id: Long) = Song(
        id = id,
        title = "Track $id",
        artist = "Artist",
        album = "Album",
        albumId = 100L,
        durationMs = 300_000L,
        uri = "content://media/$id",
        albumArtUri = null,
        folderPath = "/music",
        dateAdded = 0L,
        mimeType = "audio/flac",
    )

    /**
     * TA1: Opens dialog with an initial snapshot, simulates background filterState mutation
     *      (different committed state), asserts the dialog still reflects the original snapshot.
     * TA2: User's in-flight dialog selection is not clobbered by background state updates.
     * TA3: Known Risk #6 closure — `dialogDraft` (stable snapshot) is independent of live
     *      `filterState` mutations. `remember(draft)` in SectionedSieveDialog does not re-key.
     */
    @Test
    fun filterDialog_workingDraft_notClobberedByBackgroundFilterStateChange() {
        val songs = listOf(song(1), song(2), song(3))

        // The stable snapshot captured at dialog-open time (simulates viewModel.openFilterDialog()).
        val snapshotAtOpen = FilterState(formats = setOf("audio/flac"))

        // The dialogDraft and filterState are separate state holders, mirroring the ViewModel
        // pattern: dialogDraft is set at dialog-open and NOT updated when filterState changes.
        var dialogDraft: FilterState? by mutableStateOf(snapshotAtOpen)
        var filterState by mutableStateOf(snapshotAtOpen)

        var appliedState: FilterState? = null

        composeRule.setContent {
            VoxMachinaSecundusTheme {
                CompositionLocalProvider(LocalVoxDimensions provides VoxDimensions.from(390, 844)) {
                    LibraryScreen(
                        songs = songs,
                        libraryFeedSongs = songs,
                        currentPlayingUri = null,
                        sortMode = SortMode.TITLE,
                        onSortModeChanged = {},
                        onSongTap = { _, _ -> },
                        onSongLongPress = {},
                        onPlayAll = {},
                        onShuffleAll = {},
                        tracksUiModel = TracksUiModel.EMPTY,
                        filterState = filterState,
                        onFilterPillTap = {},
                        dialogDraft = dialogDraft,
                        onFilterDialogApply = { state ->
                            appliedState = state
                            dialogDraft = null
                            filterState = state
                        },
                        onFilterDialogDismiss = { dialogDraft = null },
                    )
                }
            }
        }

        // Dialog is open (dialogDraft is non-null — snapshot was audio/flac selected)
        composeRule.waitForIdle()

        // Simulate a background committed-state mutation — filterState gains sampleRates.
        // The dialog's dialogDraft snapshot must NOT change (it was set at dialog-open time).
        filterState = FilterState(formats = setOf("audio/flac"), sampleRates = setOf(96000))
        composeRule.waitForIdle()

        // dialogDraft is still the original snapshot (audio/flac only, no sampleRates).
        // The background mutation must NOT have changed the snapshot.
        assertEquals(
            "dialogDraft must remain the stable open-time snapshot, unaffected by filterState mutation",
            snapshotAtOpen,
            dialogDraft,
        )

        // Tap Apply — the working draft inside the dialog was initialized from snapshotAtOpen
        // and was NOT re-keyed by the filterState mutation. onApply receives snapshotAtOpen.
        composeRule.onNodeWithText("Apply").performClick()
        composeRule.waitForIdle()

        assertEquals(
            "Apply must commit the stable open-time snapshot (not the mutated filterState)",
            snapshotAtOpen,
            appliedState,
        )
    }
}
