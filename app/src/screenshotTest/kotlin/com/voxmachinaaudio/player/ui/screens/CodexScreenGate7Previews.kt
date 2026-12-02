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

import com.voxmachinaaudio.player.ui.util.SYSTEM_INSET_DP_3BUTTON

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
 * Twin Naves Gate 7 (R9) — [CodexScreen] portrait golden + landscape two-pane golden.
 *
 * Portrait: default fixture (`sanctumUnlocked = false`, `firstAuguryFired = false`,
 * `reliquariumUnlocked = false`, `firstLossGraduated = false`) already yields a mixed
 * unlocked/locked TOC and entry stream — every entry 0..XXXIII is unlocked; the four gated
 * entries XXXIV..XXXVII (Sanctum Anamnesium, Auguries Vouchsafed, Hand That Reaches Still,
 * On Losses, and Their Keeping) render redaction-veiled, XXXIV being the first locked row —
 * so no extra fixture wiring is needed to exercise both states.
 *
 * Landscape: [CodexScreen]'s own `voxDims.orientation == VoxOrientation.Landscape`
 * branch renders `TwoPaneHost(TwoPaneSpecs.CodexToc)` — LEFT: [CodexTocPane] (a
 * permanent title list, mixed locked/unlocked rows); RIGHT: the book (every entry
 * renders in sequence via `codexEntryItems` — the same composables, same order,
 * as portrait; Entry XXI alone stays a collapsible card, default collapsed,
 * same as portrait — the codex_view laurel-counter wiring at its tap-to-expand
 * header is preserved verbatim, §7a), width-capped through
 * [com.voxmachinaaudio.player.ui.layout.ReadingColumnHost]).
 *
 * Golden environment-drift protocol, campaign doc §15b, before running on a
 * dirty tree — Carnage file must be moved aside first.
 */
// Rite of the Raised Throne, Gate 1 obligation 4 (C5, SOLVED): canonical source is
// NowPlayingBudget.kt's `SYSTEM_INSET_DP_3BUTTON` (imported below), not a hand-copy —
// value unchanged (72dp), so no golden in this file changes from this move.
private const val REG_W = 390
private const val REG_H = 844 - SYSTEM_INSET_DP_3BUTTON
private const val TAB_L_W = 1280
private const val TAB_L_H = 800 - SYSTEM_INSET_DP_3BUTTON

@Composable
private fun CodexPortraitFrame(content: @Composable () -> Unit) {
    val dims = VoxDimensions.from(widthDp = REG_W, heightDp = REG_H)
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

@Composable
private fun CodexLandscapeFrame(content: @Composable () -> Unit) {
    val dims = VoxDimensions.from(widthDp = TAB_L_W, heightDp = TAB_L_H, orientation = VoxOrientation.Landscape)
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

@PreviewTest
@Preview(name = "CodexScreen Gate7 — Portrait (390×844)", widthDp = REG_W, heightDp = REG_H)
@Composable
private fun CodexScreenGate7Portrait() {
    CodexPortraitFrame {
        CodexScreen(onBack = {})
    }
}

@PreviewTest
@Preview(name = "CodexScreen Gate7 — Landscape two-pane, TOC + book (1280×800)", widthDp = TAB_L_W, heightDp = TAB_L_H)
@Composable
private fun CodexScreenGate7LandscapeTwoPane() {
    CodexLandscapeFrame {
        CodexScreen(onBack = {})
    }
}
