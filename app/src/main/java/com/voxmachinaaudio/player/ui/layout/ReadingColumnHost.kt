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

package com.voxmachinaaudio.player.ui.layout

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.widthIn
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions

/**
 * Centered reading-column wrapper.
 *
 * Document-like surfaces (Legal, Licenses, Privacy Policy, Permissions,
 * ForgeConnect) render as a centered column capped at
 * [com.voxmachinaaudio.player.ui.util.VoxDimensions.readingColumnMaxWidth],
 * NOT a two-pane split: a reading column is the deliberate end state for these five
 * destinations.
 *
 * Used by the five reading surfaces (Legal, Licenses, Privacy Policy,
 * Permissions, ForgeConnect) and by the Codex Machina / Codex Heretika landscape
 * book panes ([com.voxmachinaaudio.player.ui.screens.CodexScreen],
 * [com.voxmachinaaudio.player.ui.screens.HeretikaScreen]), where it caps the book's
 * reading column beneath a permanently-visible TOC pane rather than a document
 * screen's full pane width.
 *
 * **Settings pages:**
 * [com.voxmachinaaudio.player.ui.screens.enrichment.MetadataArtworkScreen]
 * — a settings prose+toggle page, not a list/detail workflow — also takes this
 * cap rather than a two-pane treatment.
 *
 * **Further settings pages:**
 * [com.voxmachinaaudio.player.ui.screens.enrichment.FingerprintScopeScreen]
 * and [com.voxmachinaaudio.player.ui.screens.enrichment.AcoustIdSubmissionScreen]
 * — the fingerprint folder-scope picker and the AcoustID contribution surface,
 * respectively — also wrap in this host, the same "settings/workflow page, not
 * a list/detail split" posture [MetadataArtworkScreen] established above.
 *
 * **Applied-history list:**
 * [com.voxmachinaaudio.player.ui.screens.enrichment.EnrichmentRecentUpdatesScreen]
 * — the applied-history/revert list — also wraps in this host. The Scaffold already
 * paints the canvas full-bleed, so no local background is needed. Same
 * "settings/workflow page, not a list/detail split" posture as the notes above, even
 * though this screen's content happens to be a `LazyColumn` — the split spine
 * (`ReviewQueuePaneHost`) is reserved for the review queue itself, not its
 * downstream history surface.
 *
 * Content is centered horizontally inside a `Box` capped at
 * `readingColumnMaxWidth`; content controls its own vertical arrangement
 * (typically a scrolling `Column`).
 */
@Composable
fun ReadingColumnHost(
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    val maxWidth = LocalVoxDimensions.current.readingColumnMaxWidth
    Box(
        modifier = modifier.fillMaxSize(),
        contentAlignment = Alignment.TopCenter,
    ) {
        Box(modifier = Modifier.widthIn(max = maxWidth)) {
            content()
        }
    }
}
