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
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.tooling.preview.Preview
import com.android.tools.screenshot.PreviewTest
import com.voxmachinaaudio.player.data.LibraryViewMode
import com.voxmachinaaudio.player.data.SortMode
import com.voxmachinaaudio.player.ui.theme.MatteBlack
import com.voxmachinaaudio.player.ui.theme.VoxMachinaSecundusTheme
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions
import com.voxmachinaaudio.player.ui.util.VoxDimensions

/**
 * Screenshot-test previews for [LibraryScreen] under the admit-none / no-grant
 * empty-library states introduced by the Rite of the Scoped Census.
 *
 * Rite of the Scoped Census — Gate 1 (Fabricator test obligation #11; Magos
 * Geometricus axis under the Veritas Pattern).
 *
 * TA1 (what tested): `LibraryScreen` rendered with `songs = emptyList()`,
 *   `hasMediaPermission = true`, `libraryScanCompleted = true` (post-revoke-
 *   to-zero, post-empty-sync, and admit-none-by-filter scenarios all collapse
 *   onto this state), and `requiresGrant` toggled to cover both:
 *   - admit-none-empty-no-dialog (post-revoke-to-zero, grant still recorded
 *     somewhere or grant flow already shown) → graceful empty composable, no
 *     flicker.
 *   - requires-grant → the dismissible GrantedTreeDialog overlay surfaces on
 *     top of the empty-state body (Granted Tree I10 carried known-issue).
 *
 * TA2 (user-observable): On fresh install (no grant) and on revoke-to-zero,
 *   the Library tab shows the canonical "Silence holds." empty composable
 *   without flickering through null/loading intermediate states. When a grant
 *   is required, the modal overlay is presented but does not gate the
 *   underlying screen — user may dismiss and still navigate.
 *
 * TA3 (semantics): Verifies the admit-none-binding cascades cleanly to UI.
 *   Predicate-rejects-all → `songs.isEmpty()` → `EmptyLibraryState` branch
 *   chosen by [LibraryScreen]'s when-tree. No transient null-state render
 *   between empty cache and first-emission; `libraryScanCompleted` gating
 *   ensures the body text rotates to "The Archives are empty. Tap to scan."
 *   only once the scan has actually completed once.
 */

// ── Admit-none empty (post-revoke-to-zero / steady-state empty library) ───────

@PreviewTest
@Preview(
    name = "LibraryScreen — admit-none empty — Compact 320×600",
    widthDp = 320, heightDp = 600,
)
@Composable
private fun AdmitNoneEmptyCompact() {
    LibraryScreenEmptyScaffold(VoxDimensions.from(320, 600), requiresGrant = false)
}

@PreviewTest
@Preview(
    name = "LibraryScreen — admit-none empty — Regular 390×844",
    widthDp = 390, heightDp = 844,
)
@Composable
private fun AdmitNoneEmptyRegular() {
    LibraryScreenEmptyScaffold(VoxDimensions.from(390, 844), requiresGrant = false)
}

@PreviewTest
@Preview(
    name = "LibraryScreen — admit-none empty — Large 430×932",
    widthDp = 430, heightDp = 932,
)
@Composable
private fun AdmitNoneEmptyLarge() {
    LibraryScreenEmptyScaffold(VoxDimensions.from(430, 932), requiresGrant = false)
}

// ── Requires-grant empty (no LibraryRoot grants — dismissible dialog surface) ─

@PreviewTest
@Preview(
    name = "LibraryScreen — requires-grant — Compact 320×600",
    widthDp = 320, heightDp = 600,
)
@Composable
private fun RequiresGrantEmptyCompact() {
    LibraryScreenEmptyScaffold(VoxDimensions.from(320, 600), requiresGrant = true)
}

@PreviewTest
@Preview(
    name = "LibraryScreen — requires-grant — Regular 390×844",
    widthDp = 390, heightDp = 844,
)
@Composable
private fun RequiresGrantEmptyRegular() {
    LibraryScreenEmptyScaffold(VoxDimensions.from(390, 844), requiresGrant = true)
}

@PreviewTest
@Preview(
    name = "LibraryScreen — requires-grant — Large 430×932",
    widthDp = 430, heightDp = 932,
)
@Composable
private fun RequiresGrantEmptyLarge() {
    LibraryScreenEmptyScaffold(VoxDimensions.from(430, 932), requiresGrant = true)
}

// ── Shared scaffold ───────────────────────────────────────────────────────────

@Composable
private fun LibraryScreenEmptyScaffold(
    dims: VoxDimensions,
    requiresGrant: Boolean,
) {
    VoxMachinaSecundusTheme {
        CompositionLocalProvider(LocalVoxDimensions provides dims) {
            // Magos Geometricus P1 (2026-05-31): scaffold MUST NOT inject extra
            // horizontal padding — LibraryScreen owns its own edge-to-edge layout
            // internally. Earlier draft wrapped LibraryScreen in a padded Column
            // which would have encoded a lopsided reference baseline. Canonical
            // pattern: Box(fillMaxSize().background(MatteBlack)) with no inset
            // (see NowPlayingLayoutBudgetPreviews.kt:187-203).
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(MatteBlack),
            ) {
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
                    hasMediaPermission = true,
                    libraryScanCompleted = true,
                    isScanning = false,
                    viewMode = LibraryViewMode.TRACKS,
                    requiresGrant = requiresGrant,
                )
            }
        }
    }
}
