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
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.tooling.preview.Preview
import com.android.tools.screenshot.PreviewTest
import com.voxmachinaaudio.player.ui.theme.MatteBlack
import com.voxmachinaaudio.player.ui.theme.VoxMachinaSecundusTheme
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions
import com.voxmachinaaudio.player.ui.util.VoxDimensions

/**
 * Screenshot-test previews for [SectionedSieveDialog] — `registry.D3` sectioned tickbox-list
 * dialog with sticky action row (Rite of the Discerning Sieve, Gate 2).
 *
 * Covers the required states:
 * - **Empty body**: no sections; dialog renders title + empty scroll area + action row.
 * - **Short body**: a few rows, all visible — no scrolling, bottom scrim inactive.
 * - **Long body**: many rows, content overflows — bottom scrim active.
 *
 * TA1 — What these previews test:
 *   [SectionedSieveDialog] at `ui/components/SectionedSieveDialog.kt` (Gate 2).
 *   Verifies structural form: auramite border, VoxDialogTitle, scrollable LazyColumn with
 *   symmetric top scrim and conditional bottom scrim, sticky action row with `Apply` /
 *   `Clear all` buttons.
 *
 * TA2 — User-observable behavior protected:
 *   - Dialog renders without clipping the action row regardless of content height.
 *   - Action row (`Apply` + `Clear all`) is always visible at the bottom.
 *   - Top scrim renders below the title lux-underline for visual coherence.
 *   - Bottom scrim appears only when content is scrollable (false-affordance cue avoided
 *     when all content fits).
 *   - `auramiteBorder` + `MatteBlack` background + `RoundedCornerShape(28dp)` visual identity
 *     matches the `registry.D3` canonical form.
 *
 * TA3 — Semantics preserved:
 *   - `registry.D3` structural invariant: custom `Dialog{}` shell, auramite border retained,
 *     VoxDialogTitle retained, LazyColumn middle weight(1f), sticky ActionRow.
 *   - Commit-on-Apply draft architecture: `workingDraft` is internal to the dialog;
 *     `onApply` is only called when the user taps Apply.
 *   - `registry.S1` scrim depth: 18dp sub-bucket sentinel (mid-point of 16-20dp spec window).
 *
 * Run: ./gradlew :app:updateDebugScreenshotTest
 */

// ── Empty body ────────────────────────────────────────────────────────────────

@PreviewTest
@Preview(name = "SectionedSieveDialog — Empty body — Regular 390×844", widthDp = 390, heightDp = 844)
@Composable
private fun SectionedSieveDialogEmptyBody() {
    SectionedSieveDialogPreviewScaffold(
        dims = VoxDimensions.from(390, 844),
        title = "Filters",
    ) { _, _ ->
        // No sections — empty body
    }
}

// ── Short body (no scrim) ─────────────────────────────────────────────────────

@PreviewTest
@Preview(name = "SectionedSieveDialog — Short body — Regular 390×844", widthDp = 390, heightDp = 844)
@Composable
private fun SectionedSieveDialogShortBody() {
    val rows = listOf(
        Triple("FLAC", "12,847", true),
        Triple("MP3", "256", false),
        Triple("AAC", "42", false),
    )
    SectionedSieveDialogPreviewScaffold(
        dims = VoxDimensions.from(390, 844),
        title = "Filters · 1",
    ) { _, _ ->
        items(rows) { (label, count, checked) ->
            VoxCheckboxRow(
                label = label,
                count = count,
                checked = checked,
                onCheckedChange = {},
            )
        }
    }
}

// ── Long body (scrolls, bottom scrim active) ──────────────────────────────────

@PreviewTest
@Preview(name = "SectionedSieveDialog — Long body — Regular 390×844", widthDp = 390, heightDp = 844)
@Composable
private fun SectionedSieveDialogLongBody() {
    // Many rows to force overflow and activate the bottom scrim
    val formatRows = listOf(
        Triple("FLAC", "12,847", true),
        Triple("ALAC", "201", false),
        Triple("MP3", "256", false),
        Triple("AAC", "42", false),
        Triple("OGG", "15", false),
        Triple("OPUS", "8", false),
        Triple("WAV", "3", false),
        Triple("AIFF", "1", false),
    )
    val bitDepthRows = listOf(
        Triple("16-bit", "10,234", false),
        Triple("24-bit", "2,613", true),
        Triple("32-bit", "47", false),
    )
    val yearRows = listOf(
        Triple("2020s", "1,100", false),
        Triple("2010s", "4,200", false),
        Triple("2000s", "3,800", true),
        Triple("1990s", "2,900", false),
        Triple("1980s", "600", false),
    )

    SectionedSieveDialogPreviewScaffold(
        dims = VoxDimensions.from(390, 844),
        title = "Filters · 3",
    ) { _, _ ->
        items(formatRows) { (label, count, checked) ->
            VoxCheckboxRow(label = label, count = count, checked = checked, onCheckedChange = {})
        }
        items(bitDepthRows) { (label, count, checked) ->
            VoxCheckboxRow(label = label, count = count, checked = checked, onCheckedChange = {})
        }
        items(yearRows) { (label, count, checked) ->
            VoxCheckboxRow(label = label, count = count, checked = checked, onCheckedChange = {})
        }
    }
}

// ── Shared scaffold ───────────────────────────────────────────────────────────

@Composable
private fun SectionedSieveDialogPreviewScaffold(
    dims: VoxDimensions,
    title: String,
    body: androidx.compose.foundation.lazy.LazyListScope.(
        draft: FilterState,
        onDraftChange: (FilterState) -> Unit,
    ) -> Unit,
) {
    VoxMachinaSecundusTheme {
        CompositionLocalProvider(LocalVoxDimensions provides dims) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(MatteBlack),
                contentAlignment = Alignment.Center,
            ) {
                SectionedSieveDialog(
                    title = title,
                    draft = FilterState(),
                    onApply = {},
                    onDismiss = {},
                    body = body,
                )
            }
        }
    }
}
