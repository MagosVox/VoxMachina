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
import com.voxmachinaaudio.player.ui.theme.MatteBlack
import com.voxmachinaaudio.player.ui.theme.VoxMachinaSecundusTheme
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions
import com.voxmachinaaudio.player.ui.util.VoxDimensions
import com.voxmachinaaudio.player.ui.util.VoxOrientation

/**
 * Twin Naves Gate 7 — reading-column wiring goldens (§14-D4).
 *
 * The five reading surfaces (Legal, Licenses, Privacy Policy, Permissions,
 * Forge Connect) are wired to [com.voxmachinaaudio.player.ui.layout.ReadingColumnHost]
 * this gate. None of the five carried a golden of its own full-screen render before
 * (the pre-existing [LicensesHeaderPreviews] mirrors only the header zone via a
 * hand-built scaffold — it never invokes [LicensesScreen] and is untouched by this
 * change). Per the campaign's fixture-composable rule, all five are wired here since
 * none require a live ViewModel — every parameter is a plain lambda.
 *
 * TA1 — What these previews test: the real production composables
 * ([LegalScreen] / [LicensesScreen] / [PrivacyPolicyScreen] / [PermissionsScreen] /
 * [ForgeConnectScreen]) at (a) a portrait phone width — where the reading-column cap
 * (640.dp) exceeds the available window width and must have ZERO visible effect
 * (byte-identical portrait rendering is the campaign's hard constraint), and (b) the
 * flagship 1280×800 tablet-landscape canvas for Legal + ForgeConnect — where the cap
 * must bind, centering a 640.dp column with void margins on both sides.
 *
 * TA2 — User-observable behavior protected: portrait readers see the prose fill the
 * full device width exactly as before Gate 7; landscape tablet readers see a
 * centered, capped reading column rather than text stretched edge-to-edge across a
 * 1280dp canvas.
 *
 * TA3 — Semantics preserved: [ReadingColumnHost]'s contract (Box + `widthIn(max=...)`,
 * no gating logic) is consumed verbatim, not modified, per the Gate 7 hard constraint.
 *
 * Run: `./gradlew :app:updateDebugScreenshotTest` / `:app:validateDebugScreenshotTest`
 * — per the §15b golden-drift protocol (move the Carnage file aside first).
 */
private const val TAB_L_W = 1280
private const val TAB_L_H = 800

// ── Portrait phone (Regular 390×844) — cap has ZERO effect, INV-7c byte-identity ──

@PreviewTest
@Preview(name = "Legal — portrait, reading column cap inert (Regular 390×844)", widthDp = 390, heightDp = 844)
@Composable
private fun LegalScreenPortrait() {
    ReadingColumnPreviewScaffold(VoxDimensions.from(390, 844)) {
        LegalScreen(onLicensesTap = {}, onBack = {})
    }
}

@PreviewTest
@Preview(name = "Licenses — portrait, reading column cap inert (Regular 390×844)", widthDp = 390, heightDp = 844)
@Composable
private fun LicensesScreenPortrait() {
    ReadingColumnPreviewScaffold(VoxDimensions.from(390, 844)) {
        LicensesScreen(onBack = {})
    }
}

@PreviewTest
@Preview(name = "Privacy Policy — portrait, reading column cap inert (Regular 390×844)", widthDp = 390, heightDp = 844)
@Composable
private fun PrivacyPolicyScreenPortrait() {
    ReadingColumnPreviewScaffold(VoxDimensions.from(390, 844)) {
        PrivacyPolicyScreen(onBack = {})
    }
}

@PreviewTest
@Preview(name = "Permissions — portrait, reading column cap inert (Regular 390×844)", widthDp = 390, heightDp = 844)
@Composable
private fun PermissionsScreenPortrait() {
    ReadingColumnPreviewScaffold(VoxDimensions.from(390, 844)) {
        PermissionsScreen(onBack = {})
    }
}

@PreviewTest
@Preview(name = "Forge Connect — portrait, reading column cap inert (Regular 390×844)", widthDp = 390, heightDp = 844)
@Composable
private fun ForgeConnectScreenPortrait() {
    ReadingColumnPreviewScaffold(VoxDimensions.from(390, 844)) {
        ForgeConnectScreen(onBack = {})
    }
}

// ── Landscape tablet (flagship 1280×800) — cap BINDS, centered column ────────────

@PreviewTest
@Preview(
    name = "Legal — landscape, centered reading column (1280×800)",
    widthDp = TAB_L_W,
    heightDp = TAB_L_H,
)
@Composable
private fun LegalScreenLandscape() {
    ReadingColumnPreviewScaffold(
        VoxDimensions.from(TAB_L_W, TAB_L_H, orientation = VoxOrientation.Landscape),
    ) {
        LegalScreen(onLicensesTap = {}, onBack = {})
    }
}

@PreviewTest
@Preview(
    name = "Forge Connect — landscape, centered reading column (1280×800)",
    widthDp = TAB_L_W,
    heightDp = TAB_L_H,
)
@Composable
private fun ForgeConnectScreenLandscape() {
    ReadingColumnPreviewScaffold(
        VoxDimensions.from(TAB_L_W, TAB_L_H, orientation = VoxOrientation.Landscape),
    ) {
        ForgeConnectScreen(onBack = {})
    }
}

// ── Shared scaffold ───────────────────────────────────────────────────────────

@Composable
private fun ReadingColumnPreviewScaffold(dims: VoxDimensions, content: @Composable () -> Unit) {
    VoxMachinaSecundusTheme {
        CompositionLocalProvider(LocalVoxDimensions provides dims) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(MatteBlack),
            ) {
                content()
            }
        }
    }
}
