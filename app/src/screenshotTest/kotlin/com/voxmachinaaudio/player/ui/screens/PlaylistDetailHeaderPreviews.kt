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
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.tooling.preview.Preview
import com.android.tools.screenshot.PreviewTest
import com.voxmachinaaudio.player.ui.components.HeaderAccent
import com.voxmachinaaudio.player.ui.components.VoxScreenHeader
import com.voxmachinaaudio.player.ui.theme.DimWhite
import com.voxmachinaaudio.player.ui.theme.MatteBlack
import com.voxmachinaaudio.player.ui.theme.VoxMachinaSecundusTheme
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions
import com.voxmachinaaudio.player.ui.util.VoxDimensions

/**
 * Screenshot-test previews for [PlaylistDetailScreen] header migrations
 * (TM-H-009 playlist title Gate 4 slot pattern, TM-H-013 PlaylistSectionHeader).
 *
 * Covers short / medium / long playlist names at all three screen-class buckets,
 * the [HeaderAccent.Fidelity] variant for `isBitPerfect` playlists, and the
 * `trailingContent` slot (registry.H13) showing the single OverflowMenu control at CenterEnd,
 * and the count line beneath it carrying the inline unavailable-tracks warning
 * (Rite of the Borne Scroll D-LEG-1: the warning left the header's trailing slot).
 *
 * TA1 (what tested): VoxScreenHeader renders with:
 *   - Short title ("Bach") × 3 buckets × Neutral and Fidelity accents
 *   - Medium title ("Classical Favourites") × 3 buckets
 *   - Long title ("The Complete Works of Johann Sebastian Bach") × 3 buckets
 *   All with `onBack != null` to exercise affordance clearance.
 *   - trailingContent slot variant: stub MoreVert icon at CenterEnd (simulates the
 *     OverflowMenu, the slot's only control).
 *   - WithGhostAndMenu variants: that header, plus the REAL [PlaylistDetailCountLine] beneath it
 *     with three unavailable tracks (`N tracks  ·  ⚠ 3 unavailable`).
 *   Also: rowTint variants for PlaylistSectionHeader (TM-H-013).
 *
 * TA2 (user-observable): Playlist detail screen shows the playlist name at canonical
 *   typography with a back arrow. Long playlist names compress to Tier 1 or marquee
 *   (Tier 2) on Compact without overlapping the back glyph. BP-eligible playlists
 *   show amber title tinting (`HeaderAccent.Fidelity`). The OverflowMenu sits alone at the
 *   header's trailing edge (registry.H13 CenterEnd) inside the 48dp end reservation, so the
 *   title never touches it; a playlist with unavailable tracks shows the amber warning triangle
 *   and "3 unavailable" in the count line BELOW the header, never over the title. Section
 *   dividers have row tint and
 *   correct accent colors (Fidelity = amber, Warning = orange, Neutral = warm white).
 *
 * TA3 (semantics): Preserves `registry.H4` tiered fallback, `registry.H6` accent
 *   semantics (Fidelity = `BadgeBitPerfect` per Regent ruling 2026-05-02),
 *   `registry.H8` affordance clearance, `registry.H11` row tint for section dividers,
 *   `registry.H13` trailing slot CenterEnd alignment (one 48dp control per `registry.H8`'s 48dp
 *   end reservation), `registry.C1` fidelity-context surface preservation, and the "any content
 *   cut-off is a no-go" law (no control lands on the title).
 */

// ── Short name × Neutral ──────────────────────────────────────────────────────

@PreviewTest
@Preview(name = "PlaylistDetailHeader — Short Neutral — Compact 320×600", widthDp = 320, heightDp = 600)
@Composable
private fun PlaylistDetailShortNeutralCompact() {
    PlaylistDetailHeaderScaffold(VoxDimensions.from(320, 600), title = "Bach")
}

@PreviewTest
@Preview(name = "PlaylistDetailHeader — Short Neutral — Regular 390×844", widthDp = 390, heightDp = 844)
@Composable
private fun PlaylistDetailShortNeutralRegular() {
    PlaylistDetailHeaderScaffold(VoxDimensions.from(390, 844), title = "Bach")
}

@PreviewTest
@Preview(name = "PlaylistDetailHeader — Short Neutral — Large 430×932", widthDp = 430, heightDp = 932)
@Composable
private fun PlaylistDetailShortNeutralLarge() {
    PlaylistDetailHeaderScaffold(VoxDimensions.from(430, 932), title = "Bach")
}

// ── Short name × Fidelity (isBitPerfect = true) ──────────────────────────────

@PreviewTest
@Preview(name = "PlaylistDetailHeader — Short Fidelity — Regular 390×844", widthDp = 390, heightDp = 844)
@Composable
private fun PlaylistDetailShortFidelityRegular() {
    PlaylistDetailHeaderScaffold(
        dims = VoxDimensions.from(390, 844),
        title = "Bach",
        accent = HeaderAccent.Fidelity,
    )
}

// ── Medium name ───────────────────────────────────────────────────────────────

@PreviewTest
@Preview(name = "PlaylistDetailHeader — Medium — Compact 320×600", widthDp = 320, heightDp = 600)
@Composable
private fun PlaylistDetailMediumCompact() {
    PlaylistDetailHeaderScaffold(VoxDimensions.from(320, 600), title = "Classical Favourites")
}

@PreviewTest
@Preview(name = "PlaylistDetailHeader — Medium — Regular 390×844", widthDp = 390, heightDp = 844)
@Composable
private fun PlaylistDetailMediumRegular() {
    PlaylistDetailHeaderScaffold(VoxDimensions.from(390, 844), title = "Classical Favourites")
}

@PreviewTest
@Preview(name = "PlaylistDetailHeader — Medium — Large 430×932", widthDp = 430, heightDp = 932)
@Composable
private fun PlaylistDetailMediumLarge() {
    PlaylistDetailHeaderScaffold(VoxDimensions.from(430, 932), title = "Classical Favourites")
}

// ── Long name (affordance-clearance regression verification) ──────────────────

@PreviewTest
@Preview(name = "PlaylistDetailHeader — Long — Compact 320×600", widthDp = 320, heightDp = 600)
@Composable
private fun PlaylistDetailLongCompact() {
    PlaylistDetailHeaderScaffold(
        dims = VoxDimensions.from(320, 600),
        title = "The Complete Works of Johann Sebastian Bach",
    )
}

@PreviewTest
@Preview(name = "PlaylistDetailHeader — Long — Regular 390×844", widthDp = 390, heightDp = 844)
@Composable
private fun PlaylistDetailLongRegular() {
    PlaylistDetailHeaderScaffold(
        dims = VoxDimensions.from(390, 844),
        title = "The Complete Works of Johann Sebastian Bach",
    )
}

@PreviewTest
@Preview(name = "PlaylistDetailHeader — Long — Large 430×932", widthDp = 430, heightDp = 932)
@Composable
private fun PlaylistDetailLongLarge() {
    PlaylistDetailHeaderScaffold(
        dims = VoxDimensions.from(430, 932),
        title = "The Complete Works of Johann Sebastian Bach",
    )
}

// ── Section header rowTint variants (TM-H-013) ───────────────────────────────

@PreviewTest
@Preview(name = "PlaylistSectionHeader — Neutral — Regular 390×844", widthDp = 390, heightDp = 844)
@Composable
private fun PlaylistSectionHeaderNeutralRegular() {
    PlaylistDetailHeaderScaffold(
        dims = VoxDimensions.from(390, 844),
        title = "Title",
        accent = HeaderAccent.Neutral,
        rowTint = true,
        onBack = null,
    )
}

@PreviewTest
@Preview(name = "PlaylistSectionHeader — Fidelity — Regular 390×844", widthDp = 390, heightDp = 844)
@Composable
private fun PlaylistSectionHeaderFidelityRegular() {
    PlaylistDetailHeaderScaffold(
        dims = VoxDimensions.from(390, 844),
        title = "Title",
        accent = HeaderAccent.Fidelity,
        rowTint = true,
        onBack = null,
    )
}

@PreviewTest
@Preview(name = "PlaylistSectionHeader — Warning — Regular 390×844", widthDp = 390, heightDp = 844)
@Composable
private fun PlaylistSectionHeaderWarningRegular() {
    PlaylistDetailHeaderScaffold(
        dims = VoxDimensions.from(390, 844),
        title = "Unavailable",
        accent = HeaderAccent.Warning,
        rowTint = true,
        onBack = null,
    )
}

// ── Trailing slot: OverflowMenu alone + the count line's inline warning ──────
// Verifies the header's single trailing control (⋯, a stub for OverflowMenuDropdown) clears the
// title, and that the unavailable-tracks warning renders in the count line beneath, via the real
// PlaylistDetailCountLine (Rite of the Borne Scroll D-LEG-1).

@PreviewTest
@Preview(name = "PlaylistDetailHeader — WithGhostAndMenu — Regular 390×844", widthDp = 390, heightDp = 844)
@Composable
private fun PlaylistDetailWithGhostAndMenuRegular() {
    PlaylistDetailHeaderScaffold(
        dims = VoxDimensions.from(390, 844),
        title = "Classical Favourites",
        trailingContent = { StubOverflowMenu() },
        ghostCount = 3,
    )
}

@PreviewTest
@Preview(name = "PlaylistDetailHeader — WithGhostAndMenu — Compact 320×600", widthDp = 320, heightDp = 600)
@Composable
private fun PlaylistDetailWithGhostAndMenuCompact() {
    PlaylistDetailHeaderScaffold(
        dims = VoxDimensions.from(320, 600),
        title = "Classical Favourites",
        trailingContent = { StubOverflowMenu() },
        ghostCount = 3,
    )
}

@PreviewTest
@Preview(name = "PlaylistDetailHeader — LongWithTrailing — Compact 320×600", widthDp = 320, heightDp = 600)
@Composable
private fun PlaylistDetailLongWithTrailingCompact() {
    PlaylistDetailHeaderScaffold(
        dims = VoxDimensions.from(320, 600),
        title = "The Complete Works of Johann Sebastian Bach",
        trailingContent = { StubOverflowMenu() },
    )
}

// ── Shared scaffold ───────────────────────────────────────────────────────────

/** Stub of PlaylistDetailScreen's OverflowMenuDropdown button (the header slot's only control). */
@Composable
private fun StubOverflowMenu() {
    IconButton(onClick = {}) {
        Icon(Icons.Filled.MoreVert, contentDescription = "Menu", tint = DimWhite)
    }
}

@Composable
private fun PlaylistDetailHeaderScaffold(
    dims: VoxDimensions,
    title: String,
    accent: HeaderAccent = HeaderAccent.Neutral,
    rowTint: Boolean = false,
    onBack: (() -> Unit)? = {},
    trailingContent: (@Composable () -> Unit)? = null,
    ghostCount: Int? = null,
) {
    VoxMachinaSecundusTheme {
        CompositionLocalProvider(LocalVoxDimensions provides dims) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .background(MatteBlack)
                    .padding(horizontal = dims.horizontalPadding),
            ) {
                VoxScreenHeader(
                    title = title,
                    onBack = onBack,
                    accent = accent,
                    rowTint = rowTint,
                    trailingContent = trailingContent,
                )
                if (ghostCount != null) {
                    // The real count line, as PlaylistDetailScreen composes it beneath the header.
                    PlaylistDetailCountLine(
                        trackCount = 12,
                        ghostCount = ghostCount,
                        onViewUnavailable = {},
                        onRemoveAllUnavailable = {},
                    )
                }
                Spacer(modifier = Modifier.height(dims.spacerSm))
            }
        }
    }
}
