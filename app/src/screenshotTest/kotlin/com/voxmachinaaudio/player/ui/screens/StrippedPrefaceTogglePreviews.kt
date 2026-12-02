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
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.android.tools.screenshot.PreviewTest
import com.voxmachinaaudio.player.ui.theme.DimWhite
import com.voxmachinaaudio.player.ui.theme.MatteBlack
import com.voxmachinaaudio.player.ui.theme.VoxMachinaSecundusTheme
import com.voxmachinaaudio.player.ui.theme.WarmWhiteAccent
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions
import com.voxmachinaaudio.player.ui.util.VoxDimensions

/**
 * Screenshot-test previews for the "Ignore Prefix" toggle row (Rite of the Stripped Preface)
 * introduced by the Rite of the Stripped Preface (2026-05-28).
 *
 * ToggleSetting is file-private in SettingsScreen.kt, so the canonical body is inlined
 * here directly — matching the established SettingsSectionHeaderPreviews.kt pattern
 * which inlines the SectionHeader helper body in the scaffold.
 *
 * TA1 — What these previews test:
 *   The new terminal LIBRARY-section toggle row rendered at Compact (320dp) and Regular (390dp).
 *   Two states: OFF (default) and ON. Verifies bodyLarge/WarmWhiteAccent title (LIBRARY-section
 *   convention — matches Refresh/Rescan/Manage Duplicates/Library Roots), bodySmall/DimWhite
 *   subtitle without maxLines, Switch colors per canonical SwitchDefaults.
 *
 * TA2 — User-observable behavior protected:
 *   - Unchecked/checked switch colors match SettingsScreen.kt:1124-1130 canonical block.
 *   - Subtitle does NOT truncate at Compact (no maxLines — font-scale respect).
 *   - No trailing XS spacer after the toggle (terminal row inherits spacerMd alone per
 *     Errant-P1 closure 2026-05-28 — terminal row convention).
 *
 * Run: ./gradlew :app:updateDebugScreenshotTest
 */

// ── OFF state (default) × Compact / Regular ──────────────────────────────────

@PreviewTest
@Preview(name = "Stripped Preface Toggle — OFF — Compact 320×300", widthDp = 320, heightDp = 300)
@Composable
private fun StrippedPrefaceToggleOffCompact() {
    StrippedPrefaceToggleScaffold(VoxDimensions.from(320, 300), checked = false)
}

@PreviewTest
@Preview(name = "Stripped Preface Toggle — OFF — Regular 390×300", widthDp = 390, heightDp = 300)
@Composable
private fun StrippedPrefaceToggleOffRegular() {
    StrippedPrefaceToggleScaffold(VoxDimensions.from(390, 300), checked = false)
}

// ── ON state × Compact / Regular ─────────────────────────────────────────────

@PreviewTest
@Preview(name = "Stripped Preface Toggle — ON — Compact 320×300", widthDp = 320, heightDp = 300)
@Composable
private fun StrippedPrefaceToggleOnCompact() {
    StrippedPrefaceToggleScaffold(VoxDimensions.from(320, 300), checked = true)
}

@PreviewTest
@Preview(name = "Stripped Preface Toggle — ON — Regular 390×300", widthDp = 390, heightDp = 300)
@Composable
private fun StrippedPrefaceToggleOnRegular() {
    StrippedPrefaceToggleScaffold(VoxDimensions.from(390, 300), checked = true)
}

// ── Shared scaffold ───────────────────────────────────────────────────────────

/**
 * Inlines the canonical [ToggleSetting] body from SettingsScreen.kt:1084-1133.
 * [ToggleSetting] is file-private, so the body is reproduced here verbatim per the
 * SettingsSectionHeaderPreviews.kt inline-body precedent.
 */
@Composable
private fun StrippedPrefaceToggleScaffold(dims: VoxDimensions, checked: Boolean) {
    VoxMachinaSecundusTheme {
        CompositionLocalProvider(LocalVoxDimensions provides dims) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .background(MatteBlack)
                    .padding(horizontal = dims.horizontalPadding, vertical = dims.spacerMd),
            ) {
                // Inline body of ToggleSetting (SettingsScreen.kt:1084-1133 canonical form).
                // Mirrors: Row { Column(weight(1f)) { title Text; subtitle Text }; Switch(...) }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Ignore Prefix",
                            style = MaterialTheme.typography.bodyLarge,
                            color = WarmWhiteAccent,   // LIBRARY-section convention (matches production callsite's titleColor override)
                        )
                        Text(
                            text = "Ignores ‘The’ when sorting by artists; display name remains unchanged.",
                            style = MaterialTheme.typography.bodySmall,
                            color = DimWhite.copy(alpha = 0.6f),
                            modifier = Modifier.padding(top = 2.dp, end = 8.dp),
                        )
                    }
                    Switch(
                        checked = checked,
                        onCheckedChange = {},
                        colors = SwitchDefaults.colors(
                            checkedThumbColor = WarmWhiteAccent,
                            checkedTrackColor = WarmWhiteAccent.copy(alpha = 0.3f),
                            uncheckedThumbColor = DimWhite,
                            uncheckedTrackColor = DimWhite.copy(alpha = 0.15f),
                            uncheckedBorderColor = DimWhite.copy(alpha = 0.3f),
                        ),
                    )
                }
            }
        }
    }
}
