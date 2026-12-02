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
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.LayoutDirection
import com.android.tools.screenshot.PreviewTest
import com.voxmachinaaudio.player.ui.theme.MatteBlack
import com.voxmachinaaudio.player.ui.theme.VoxMachinaSecundusTheme
import com.voxmachinaaudio.player.ui.util.LocalReduceMotion
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions
import com.voxmachinaaudio.player.ui.util.VoxDimensions

/**
 * Screenshot-test previews for [VoxCheckbox] and [VoxCheckboxRow] — canonical checkbox
 * component per `registry.K1`.
 *
 * Covers the required boundary matrix:
 * - Unchecked LTR, checked LTR, disabled-unchecked, disabled-checked.
 * - RTL layout direction (`CompositionLocalProvider(LocalLayoutDirection provides Rtl)`).
 * - Three screen-class buckets: Compact (20dp glyph) / Regular (24dp) / Large (28dp).
 *
 * TA1 — What these previews test:
 *   [VoxCheckbox] and [VoxCheckboxRow] at `ui/components/VoxCheckbox.kt` and
 *   `ui/components/VoxCheckboxRow.kt` (Gate 2, Rite of the Discerning Sieve).
 *   Verifies visual identity: tick color `WarmWhiteAccent`, disabled dim `DimWhite.copy(0.3f)`,
 *   glyph size per `VoxDimensions.checkboxGlyphSize`, focus ring when focused (static previews
 *   show non-focused state), RTL label+count reversal.
 *
 * TA2 — User-observable behavior protected:
 *   - Checkbox renders at correct glyph size per screen class (no mis-scaled glyph).
 *   - Disabled options appear visually dimmed — user understands they are non-interactive.
 *   - Checked state shows tick at `WarmWhiteAccent` (primary-affordance token `registry.C1`).
 *   - RTL: glyph + label + count flow right-to-left — no hardcoded LTR alignment.
 *   - Auramite is NOT used anywhere in checkbox rendering (cross-category violation guard).
 *
 * TA3 — Semantics preserved:
 *   - `registry.K1` tick color = `WarmWhiteAccent`; `Auramite` forbidden (ornament category).
 *   - `registry.S1` — glyph size from `voxDims.checkboxGlyphSize` bucket field.
 *   - `registry.K1` disabled = `DimWhite.copy(alpha=0.3f)`.
 *   - Geometric Canon §II.5 — 48dp touch target via `minimumInteractiveComponentSize()`.
 *
 * Run: ./gradlew :app:updateDebugScreenshotTest
 */

// ── Unchecked LTR ─────────────────────────────────────────────────────────────

@PreviewTest
@Preview(name = "VoxCheckbox — Unchecked LTR — Regular 390×600", widthDp = 390, heightDp = 600)
@Composable
private fun VoxCheckboxUncheckedLtr() {
    VoxCheckboxPreviewScaffold(VoxDimensions.from(390, 844)) {
        VoxCheckboxRow(
            label = "FLAC",
            count = "12,847",
            checked = false,
            onCheckedChange = {},
        )
        VoxCheckboxRow(
            label = "MP3",
            count = "256",
            checked = false,
            onCheckedChange = {},
        )
    }
}

// ── Checked LTR ───────────────────────────────────────────────────────────────

@PreviewTest
@Preview(name = "VoxCheckbox — Checked LTR — Regular 390×600", widthDp = 390, heightDp = 600)
@Composable
private fun VoxCheckboxCheckedLtr() {
    VoxCheckboxPreviewScaffold(VoxDimensions.from(390, 844)) {
        VoxCheckboxRow(
            label = "FLAC",
            count = "12,847",
            checked = true,
            onCheckedChange = {},
        )
        VoxCheckboxRow(
            label = "Last 7 Days",
            count = "34",
            checked = true,
            onCheckedChange = {},
        )
    }
}

// ── Disabled unchecked ────────────────────────────────────────────────────────

@PreviewTest
@Preview(name = "VoxCheckbox — Disabled unchecked — Regular 390×600", widthDp = 390, heightDp = 600)
@Composable
private fun VoxCheckboxDisabledUnchecked() {
    VoxCheckboxPreviewScaffold(VoxDimensions.from(390, 844)) {
        VoxCheckboxRow(
            label = "WAV",
            count = "0",
            checked = false,
            onCheckedChange = {},
            enabled = false,
        )
        VoxCheckboxRow(
            label = "AIFF",
            count = "0",
            checked = false,
            onCheckedChange = {},
            enabled = false,
        )
    }
}

// ── Disabled checked ──────────────────────────────────────────────────────────

@PreviewTest
@Preview(name = "VoxCheckbox — Disabled checked — Regular 390×600", widthDp = 390, heightDp = 600)
@Composable
private fun VoxCheckboxDisabledChecked() {
    VoxCheckboxPreviewScaffold(VoxDimensions.from(390, 844)) {
        VoxCheckboxRow(
            label = "OGG",
            count = "0",
            checked = true,
            onCheckedChange = {},
            enabled = false,
        )
    }
}

// ── RTL ───────────────────────────────────────────────────────────────────────

@PreviewTest
@Preview(name = "VoxCheckbox — RTL — Regular 390×600", widthDp = 390, heightDp = 600)
@Composable
private fun VoxCheckboxRtl() {
    VoxMachinaSecundusTheme {
        CompositionLocalProvider(
            LocalVoxDimensions provides VoxDimensions.from(390, 844),
            LocalLayoutDirection provides LayoutDirection.Rtl,
            LocalReduceMotion provides false,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .background(MatteBlack)
                    .padding(VoxDimensions.from(390, 844).spacerMd),
                verticalArrangement = Arrangement.spacedBy(VoxDimensions.from(390, 844).spacerSm),
            ) {
                VoxCheckboxRow(
                    label = "FLAC",
                    count = "12,847",
                    checked = true,
                    onCheckedChange = {},
                )
                VoxCheckboxRow(
                    label = "Last 30 Days",
                    count = "234",
                    checked = false,
                    onCheckedChange = {},
                )
            }
        }
    }
}

// ── Screen-class variation ────────────────────────────────────────────────────

@PreviewTest
@Preview(name = "VoxCheckbox — ScreenClass Compact 320×600", widthDp = 320, heightDp = 600)
@Composable
private fun VoxCheckboxScreenClassCompact() {
    VoxCheckboxPreviewScaffold(VoxDimensions.from(320, 600)) {
        VoxCheckboxRow(
            label = "FLAC",
            count = "12,847",
            checked = true,
            onCheckedChange = {},
        )
        VoxCheckboxRow(
            label = "≤128 kbps",
            count = "512",
            checked = false,
            onCheckedChange = {},
        )
    }
}

@PreviewTest
@Preview(name = "VoxCheckbox — ScreenClass Regular 390×844", widthDp = 390, heightDp = 844)
@Composable
private fun VoxCheckboxScreenClassRegular() {
    VoxCheckboxPreviewScaffold(VoxDimensions.from(390, 844)) {
        VoxCheckboxRow(
            label = "FLAC",
            count = "12,847",
            checked = true,
            onCheckedChange = {},
        )
        VoxCheckboxRow(
            label = "1990s",
            count = "3,421",
            checked = false,
            onCheckedChange = {},
        )
    }
}

@PreviewTest
@Preview(name = "VoxCheckbox — ScreenClass Large 430×932", widthDp = 430, heightDp = 932)
@Composable
private fun VoxCheckboxScreenClassLarge() {
    VoxCheckboxPreviewScaffold(VoxDimensions.from(430, 932)) {
        VoxCheckboxRow(
            label = "FLAC",
            count = "12,847",
            checked = true,
            onCheckedChange = {},
        )
        VoxCheckboxRow(
            label = "320+ kbps",
            count = "1,024",
            checked = false,
            onCheckedChange = {},
        )
    }
}

// ── Shared scaffold ───────────────────────────────────────────────────────────

@Composable
private fun VoxCheckboxPreviewScaffold(
    dims: VoxDimensions,
    content: @Composable () -> Unit,
) {
    VoxMachinaSecundusTheme {
        CompositionLocalProvider(
            LocalVoxDimensions provides dims,
            LocalReduceMotion provides false,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(MatteBlack)
                    .padding(dims.spacerMd),
                verticalArrangement = Arrangement.spacedBy(dims.spacerSm),
            ) {
                content()
            }
        }
    }
}
