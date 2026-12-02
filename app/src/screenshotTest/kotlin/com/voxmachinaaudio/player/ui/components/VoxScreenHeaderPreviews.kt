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
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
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
import androidx.compose.ui.unit.dp
import com.android.tools.screenshot.PreviewTest
import com.voxmachinaaudio.player.ui.theme.DimWhite
import com.voxmachinaaudio.player.ui.theme.MatteBlack
import com.voxmachinaaudio.player.ui.theme.VoxMachinaSecundusTheme
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions
import com.voxmachinaaudio.player.ui.util.VoxDimensions

/**
 * Screenshot-test previews for [VoxScreenHeader].
 *
 * Covers the required boundary matrix per campaign brief and `registry.H4`:
 *  - Short title (expects Tier 0 — canonical typography)
 *  - Long title (expects Tier 1 — compressed letterSpacing)
 *  - Very long title (expects Tier 2 — marquee on Compact; may reach Tier 1 on Regular/Large)
 *  - With and without onBack (back affordance integration)
 *  - All three [HeaderAccent] values
 *  - floating = true
 *  - rowTint = true
 *
 * Screen classes covered: Compact (355×740), Compact-Short (355×640), Regular (390×844),
 * Large (430×932). These are the canonical portrait-phone preview sizes per the Geometric
 * Canon's Compact/Regular/Large bucket definitions.
 *
 * Run:
 *   ./gradlew updateDebugScreenshotTest
 *
 * Output:
 *   app/build/outputs/screenshotTest-results/preview/debug/rendered/ (PNG files)
 *
 * What to verify (visual audit by Magos Geometricus):
 *  - Short title renders at full 4.6.sp letter-spacing on all buckets.
 *  - Long title compresses to 2.sp letter-spacing without truncation.
 *  - Very long title marquees (Compact) or compresses (larger buckets) — no soft-wrap.
 *  - Back arrow is inline with title, not stacked above/below.
 *  - Lux underline is centered at 30% width for all cases.
 *  - Accent colors: Neutral = warm white, Fidelity = amber, Warning = orange.
 *  - rowTint adds a faint row background.
 */

// ── Short title: Tier 0 expected across all buckets ──────────────────────────

@PreviewTest
@Preview(name = "VoxScreenHeader — Short — Compact 355×740", widthDp = 355, heightDp = 740)
@Composable
private fun HeaderShortCompact() {
    HeaderPreviewScaffold(VoxDimensions.from(355, 740), "LIBRARY", widthDp = 355)
}

@PreviewTest
@Preview(name = "VoxScreenHeader — Short — Compact Short 355×640", widthDp = 355, heightDp = 640)
@Composable
private fun HeaderShortCompactShort() {
    HeaderPreviewScaffold(VoxDimensions.from(355, 640), "LIBRARY", widthDp = 355)
}

@PreviewTest
@Preview(name = "VoxScreenHeader — Short — Regular 390×844", widthDp = 390, heightDp = 844)
@Composable
private fun HeaderShortRegular() {
    HeaderPreviewScaffold(VoxDimensions.from(390, 844), "LIBRARY", widthDp = 390)
}

@PreviewTest
@Preview(name = "VoxScreenHeader — Short — Large 430×932", widthDp = 430, heightDp = 932)
@Composable
private fun HeaderShortLarge() {
    HeaderPreviewScaffold(VoxDimensions.from(430, 932), "LIBRARY", widthDp = 430)
}

// ── Long title: Tier 1 expected on Compact, possibly Tier 0 on Large ─────────

@PreviewTest
@Preview(name = "VoxScreenHeader — Long — Compact 355×740", widthDp = 355, heightDp = 740)
@Composable
private fun HeaderLongCompact() {
    HeaderPreviewScaffold(VoxDimensions.from(355, 740), "ADVANCED DIAGNOSTICS", widthDp = 355)
}

@PreviewTest
@Preview(name = "VoxScreenHeader — Long — Regular 390×844", widthDp = 390, heightDp = 844)
@Composable
private fun HeaderLongRegular() {
    HeaderPreviewScaffold(VoxDimensions.from(390, 844), "ADVANCED DIAGNOSTICS", widthDp = 390)
}

@PreviewTest
@Preview(name = "VoxScreenHeader — Long — Large 430×932", widthDp = 430, heightDp = 932)
@Composable
private fun HeaderLongLarge() {
    HeaderPreviewScaffold(VoxDimensions.from(430, 932), "ADVANCED DIAGNOSTICS", widthDp = 430)
}

// ── Very long title: Tier 2 marquee expected on Compact at scale ──────────────

@PreviewTest
@Preview(name = "VoxScreenHeader — VeryLong — Compact 355×740", widthDp = 355, heightDp = 740)
@Composable
private fun HeaderVeryLongCompact() {
    HeaderPreviewScaffold(VoxDimensions.from(355, 740), "DIGITAL SIGNAL PROCESSING", widthDp = 355)
}

@PreviewTest
@Preview(name = "VoxScreenHeader — VeryLong — Regular 390×844", widthDp = 390, heightDp = 844)
@Composable
private fun HeaderVeryLongRegular() {
    HeaderPreviewScaffold(VoxDimensions.from(390, 844), "DIGITAL SIGNAL PROCESSING", widthDp = 390)
}

// ── Back affordance: onBack present ──────────────────────────────────────────

@PreviewTest
@Preview(name = "VoxScreenHeader — WithBack — Compact 355×740", widthDp = 355, heightDp = 740)
@Composable
private fun HeaderWithBackCompact() {
    HeaderPreviewScaffold(
        dims = VoxDimensions.from(355, 740),
        title = "CODEX MACHINA",
        widthDp = 355,
        onBack = {},
    )
}

@PreviewTest
@Preview(name = "VoxScreenHeader — WithBack — Regular 390×844", widthDp = 390, heightDp = 844)
@Composable
private fun HeaderWithBackRegular() {
    HeaderPreviewScaffold(
        dims = VoxDimensions.from(390, 844),
        title = "CODEX MACHINA",
        widthDp = 390,
        onBack = {},
    )
}

// ── Long title + onBack: affordance-clearance regression verification ─────────
// These previews verify registry.H8 affordance-clearance: long titles with onBack
// present must not overlap the back glyph. Tier escalation is computed against the
// padded width (full width minus 2 × 48.dp), so these cases should render at
// Tier 1 (compressed) or Tier 2 (marquee on Compact) without any overlap.

@PreviewTest
@Preview(name = "VoxScreenHeader — LongWithBack — Compact 320×600", widthDp = 320, heightDp = 600)
@Composable
private fun HeaderLongWithBackCompact() {
    HeaderPreviewScaffold(
        dims = VoxDimensions.from(320, 600),
        title = "ADVANCED DIAGNOSTICS",
        widthDp = 320,
        onBack = {},
    )
}

@PreviewTest
@Preview(name = "VoxScreenHeader — LongWithBack — Regular 390×844", widthDp = 390, heightDp = 844)
@Composable
private fun HeaderLongWithBackRegular() {
    HeaderPreviewScaffold(
        dims = VoxDimensions.from(390, 844),
        title = "ADVANCED DIAGNOSTICS",
        widthDp = 390,
        onBack = {},
    )
}

@PreviewTest
@Preview(name = "VoxScreenHeader — LongWithBack — Large 430×932", widthDp = 430, heightDp = 932)
@Composable
private fun HeaderLongWithBackLarge() {
    HeaderPreviewScaffold(
        dims = VoxDimensions.from(430, 932),
        title = "ADVANCED DIAGNOSTICS",
        widthDp = 430,
        onBack = {},
    )
}

// ── Accent variants ───────────────────────────────────────────────────────────

@PreviewTest
@Preview(name = "VoxScreenHeader — AccentNeutral — Regular 390×844", widthDp = 390, heightDp = 844)
@Composable
private fun HeaderAccentNeutral() {
    HeaderPreviewScaffold(
        dims = VoxDimensions.from(390, 844),
        title = "LIBRARY",
        widthDp = 390,
        accent = HeaderAccent.Neutral,
    )
}

@PreviewTest
@Preview(name = "VoxScreenHeader — AccentFidelity — Regular 390×844", widthDp = 390, heightDp = 844)
@Composable
private fun HeaderAccentFidelity() {
    HeaderPreviewScaffold(
        dims = VoxDimensions.from(390, 844),
        title = "BIT-PERFECT TRACKS",
        widthDp = 390,
        accent = HeaderAccent.Fidelity,
    )
}

@PreviewTest
@Preview(name = "VoxScreenHeader — AccentWarning — Regular 390×844", widthDp = 390, heightDp = 844)
@Composable
private fun HeaderAccentWarning() {
    HeaderPreviewScaffold(
        dims = VoxDimensions.from(390, 844),
        title = "UNAVAILABLE",
        widthDp = 390,
        accent = HeaderAccent.Warning,
    )
}

// ── floating = true ───────────────────────────────────────────────────────────

@PreviewTest
@Preview(name = "VoxScreenHeader — Floating — Regular 390×844", widthDp = 390, heightDp = 844)
@Composable
private fun HeaderFloating() {
    // floating = true: component is layout-pure; wrapping Box provides the overlay context.
    VoxMachinaSecundusTheme {
        CompositionLocalProvider(LocalVoxDimensions provides VoxDimensions.from(390, 844)) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(MatteBlack),
            ) {
                // Simulated image/content beneath the floating header
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(200.dp)
                        .background(androidx.compose.ui.graphics.Color(0xFF222222)),
                )
                // Floating header positioned at top
                VoxScreenHeader(
                    title = "CODEX MACHINA",
                    floating = true,
                    onBack = {},
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 8.dp),
                )
            }
        }
    }
}

// ── rowTint = true ────────────────────────────────────────────────────────────

@PreviewTest
@Preview(name = "VoxScreenHeader — RowTint — Regular 390×844", widthDp = 390, heightDp = 844)
@Composable
private fun HeaderRowTint() {
    HeaderPreviewScaffold(
        dims = VoxDimensions.from(390, 844),
        title = "BIT-PERFECT TRACKS",
        widthDp = 390,
        accent = HeaderAccent.Fidelity,
        rowTint = true,
    )
}

// ── Trailing affordance slot — registry.H13 ──────────────────────────────────
// Three cases: trailing-only (no back), back+trailing, long title with both.
// MoreVert stub icon represents a generic trailing affordance (DropdownMenu trigger).

@PreviewTest
@Preview(name = "VoxScreenHeader — TrailingOnly — Regular 390×844", widthDp = 390, heightDp = 844)
@Composable
private fun HeaderTrailingOnlyRegular() {
    // Case 3: no back, trailingContent present — 48dp end padding only.
    HeaderPreviewScaffold(
        dims = VoxDimensions.from(390, 844),
        title = "LIBRARY",
        widthDp = 390,
        onBack = null,
        trailingContent = {
            IconButton(onClick = {}) {
                Icon(Icons.Filled.MoreVert, contentDescription = "Menu", tint = DimWhite)
            }
        },
    )
}

@PreviewTest
@Preview(name = "VoxScreenHeader — BackAndTrailing — Regular 390×844", widthDp = 390, heightDp = 844)
@Composable
private fun HeaderBackAndTrailingRegular() {
    // Case 4: both back and trailing — 48dp start + 48dp end padding.
    HeaderPreviewScaffold(
        dims = VoxDimensions.from(390, 844),
        title = "ADVANCED DIAGNOSTICS",
        widthDp = 390,
        onBack = {},
        trailingContent = {
            IconButton(onClick = {}) {
                Icon(Icons.Filled.MoreVert, contentDescription = "Menu", tint = DimWhite)
            }
        },
    )
}

@PreviewTest
@Preview(name = "VoxScreenHeader — LongTitleBothAffordances — Compact 320×600", widthDp = 320, heightDp = 600)
@Composable
private fun HeaderLongTitleBothAffordancesCompact() {
    // Case 4 on Compact with a long title — verifies Tier 2 marquee does not overlap
    // either affordance. The title should marquee within the doubly-padded region.
    HeaderPreviewScaffold(
        dims = VoxDimensions.from(320, 600),
        title = "The Complete Works of Johann Sebastian Bach",
        widthDp = 320,
        onBack = {},
        trailingContent = {
            IconButton(onClick = {}) {
                Icon(Icons.Filled.MoreVert, contentDescription = "Menu", tint = DimWhite)
            }
        },
    )
}

// ── Shared scaffold ───────────────────────────────────────────────────────────

@Composable
private fun HeaderPreviewScaffold(
    dims: VoxDimensions,
    title: String,
    widthDp: Int,
    onBack: (() -> Unit)? = null,
    accent: HeaderAccent = HeaderAccent.Neutral,
    rowTint: Boolean = false,
    trailingContent: (@Composable () -> Unit)? = null,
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
                // spacerLg below header per registry.H9 (caller responsibility)
                Spacer(modifier = Modifier.height(dims.spacerLg))
                // Stub content area to show the header in context
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(40.dp)
                        .background(androidx.compose.ui.graphics.Color(0xFF1A1A1A)),
                )
            }
        }
    }
}
