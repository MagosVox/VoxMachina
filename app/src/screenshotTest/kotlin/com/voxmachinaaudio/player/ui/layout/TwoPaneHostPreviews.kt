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

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.android.tools.screenshot.PreviewTest
import com.voxmachinaaudio.player.ui.theme.MatteBlack
import com.voxmachinaaudio.player.ui.theme.VoxMachinaSecundusTheme
import com.voxmachinaaudio.player.ui.util.VoxOrientation

/**
 * Twin Naves Gate 2 — golden coverage for [TwoPaneHost] (F3/F4).
 *
 * Fixture panes (colored boxes with labels standing in for real screen
 * content) rendered at representative window widths:
 *  - 390dp — narrow phone width; expect [TwoPaneDecision.SinglePane].
 *  - 600dp — XLarge floor; expect collapse (documented in
 *    `TwoPaneHostTest` — the 360/320dp minimums do not clear at this width
 *    for any named spec).
 *  - 840dp — XXLarge floor; expect [TwoPaneDecision.TwoPane] for a
 *    50/50-class spec (Playlists/Settings shape).
 *  - 1280dp — flagship landscape canvas; expect [TwoPaneDecision.TwoPane].
 *  - 1280×650 squat — flagship width, short height (a folded-in-landscape or
 *    resizable-window short case); confirms the host's decision is
 *    width-only (F3) and does not collapse purely because of height.
 *
 * Run: `./gradlew :app:updateDebugScreenshotTest`
 * Output: `app/build/outputs/screenshotTest-results/preview/debug/rendered/...`
 */
private val fixtureSpec = TwoPaneSpec(
    splitFraction = 0.5f,
    minLeftPaneDp = 360.dp,
    minRightPaneDp = 320.dp,
)

@PreviewTest
@Preview(name = "TwoPaneHost — 390dp narrow (SinglePane)", widthDp = 390, heightDp = 844)
@Composable
private fun TwoPaneHostNarrow390() {
    TwoPaneHostFixturePreview(orientation = VoxOrientation.Portrait)
}

@PreviewTest
@Preview(name = "TwoPaneHost — 600dp XLarge floor (collapses)", widthDp = 600, heightDp = 900)
@Composable
private fun TwoPaneHostXLargeFloor600() {
    TwoPaneHostFixturePreview(orientation = VoxOrientation.Landscape)
}

@PreviewTest
@Preview(name = "TwoPaneHost — 840dp XXLarge floor (TwoPane)", widthDp = 840, heightDp = 1000)
@Composable
private fun TwoPaneHostXXLargeFloor840() {
    TwoPaneHostFixturePreview(orientation = VoxOrientation.Landscape)
}

@PreviewTest
@Preview(name = "TwoPaneHost — 1280×800 flagship (TwoPane)", widthDp = 1280, heightDp = 800)
@Composable
private fun TwoPaneHostFlagship1280() {
    TwoPaneHostFixturePreview(orientation = VoxOrientation.Landscape)
}

@PreviewTest
@Preview(name = "TwoPaneHost — 1280×650 squat (width-only decision)", widthDp = 1280, heightDp = 650)
@Composable
private fun TwoPaneHostSquat1280x650() {
    TwoPaneHostFixturePreview(orientation = VoxOrientation.Landscape)
}

/**
 * Warmaster clamp-to-floors ruling (Gate 2 fixup, P1) — golden proof.
 *
 * Uses the REAL [TwoPaneSpecs.Dsp] (0.42 left fraction) at 840dp, NOT the
 * generic 50/50 [fixtureSpec]. Under the pre-fixup fraction-only rule this
 * width collapsed to [TwoPaneDecision.SinglePane] (352.3dp fraction-derived
 * left < 360dp floor). Under the clamp rule it resolves
 * [TwoPaneDecision.TwoPane] with the left pane CLAMPED to 360dp (right
 * absorbs the ~479dp remainder) — visually proving campaign R2 ("no
 * width-capped single-column fallback for DSP/Settings" at a width that can
 * physically hold two panes).
 */
@PreviewTest
@Preview(name = "TwoPaneHost — Dsp spec 840dp (clamped left, TwoPane)", widthDp = 840, heightDp = 1000)
@Composable
private fun TwoPaneHostDsp840() {
    TwoPaneHostFixturePreview(orientation = VoxOrientation.Landscape, spec = TwoPaneSpecs.Dsp)
}

@Composable
private fun TwoPaneHostFixturePreview(orientation: VoxOrientation, spec: TwoPaneSpec = fixtureSpec) {
    VoxMachinaSecundusTheme {
        Box(modifier = Modifier.fillMaxSize().background(MatteBlack)) {
            TwoPaneHost(
                spec = spec,
                orientation = orientation,
                left = { FixturePane(label = "LEFT / current screen", color = Color(0xFF1B3A2E)) },
                right = { FixturePane(label = "RIGHT / context pane", color = Color(0xFF2E1B3A)) },
            )
        }
    }
}

@Composable
private fun FixturePane(label: String, color: Color) {
    Box(
        modifier = Modifier.fillMaxSize().background(color),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            color = Color.White,
            fontSize = 14.sp,
            textAlign = TextAlign.Center,
            style = MaterialTheme.typography.bodyMedium,
        )
    }
}
