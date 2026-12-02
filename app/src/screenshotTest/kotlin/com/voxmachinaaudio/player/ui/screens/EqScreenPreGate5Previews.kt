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
import com.voxmachinaaudio.player.engine.autoeq.AutoEqIndex
import com.voxmachinaaudio.player.engine.dsp.BiquadBand
import com.voxmachinaaudio.player.engine.dsp.EqConfiguration
import com.voxmachinaaudio.player.engine.dsp.EqMode
import com.voxmachinaaudio.player.engine.dsp.FilterType
import com.voxmachinaaudio.player.persistence.EqPresetStore
import com.voxmachinaaudio.player.ui.theme.MatteBlack
import com.voxmachinaaudio.player.ui.theme.VoxMachinaSecundusTheme
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions
import com.voxmachinaaudio.player.ui.util.VoxDimensions
import com.voxmachinaaudio.player.ui.util.VoxOrientation

/**
 * Twin Naves Gate 5, Phase A — pre-extraction golden lock for [EqScreen].
 *
 * INV-5a requires byte-identical render before AND after the F6 decomposition
 * (control header / curve / band list / preamp+badges extraction), BEFORE the
 * Gate 5 pane branch lands. EqScreen had zero tracked golden coverage prior to
 * this campaign — these previews establish that coverage against the
 * pre-extraction composition so the extraction itself is falsifiable.
 *
 * Coverage: Graphic mode (10-band, the screen's default band count), Parametric
 * mode (band cards, expanded first card to exercise the full control set), and
 * the preamp+badges region (via the Graphic fixture, DSP-active badges visible).
 *
 * Run: `./gradlew :app:updateDebugScreenshotTest` to capture baselines (see the
 * Golden environment-drift protocol, campaign doc §15b, before running on a
 * dirty tree — Carnage file must be moved aside first).
 */
// Rite of the Raised Throne, Gate 1 obligation 4 (C5, SOLVED): canonical source is
// NowPlayingBudget.kt's `SYSTEM_INSET_DP_3BUTTON` (imported below), not a hand-copy —
// value unchanged (72dp), so no golden in this file changes from this move.
private const val REG_W = 390
private const val REG_H = 844 - SYSTEM_INSET_DP_3BUTTON

private val graphicBands10: List<BiquadBand> =
    listOf(31.25f, 62.5f, 125f, 250f, 500f, 1000f, 2000f, 4000f, 8000f, 16000f)
        .mapIndexed { i, hz ->
            BiquadBand(frequency = hz, gainDb = ((i % 5) - 2).toFloat(), q = 1.41f, type = FilterType.PEAK)
        }

private val parametricBands5: List<BiquadBand> = listOf(
    BiquadBand(frequency = 60f, gainDb = 3.0f, q = 0.71f, type = FilterType.LOW_SHELF),
    BiquadBand(frequency = 250f, gainDb = -2.5f, q = 1.4f, type = FilterType.PEAK),
    BiquadBand(frequency = 1000f, gainDb = 1.5f, q = 1.0f, type = FilterType.PEAK),
    BiquadBand(frequency = 4000f, gainDb = -1.0f, q = 2.0f, type = FilterType.PEAK),
    BiquadBand(frequency = 12000f, gainDb = 2.0f, q = 0.71f, type = FilterType.HIGH_SHELF),
)

private val fixturePresets: List<EqPresetStore.EqPreset> = listOf(
    EqPresetStore.EqPreset(id = "preset-warm", name = "Warm Room", mode = EqMode.GRAPHIC, bands = graphicBands10),
)

@Composable
private fun EqScreenDiagnosticFrame(widthDp: Int, heightDp: Int, content: @Composable () -> Unit) {
    val dims = VoxDimensions.from(widthDp = widthDp, heightDp = heightDp)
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

/** Twin Naves Gate 5, Phase B Step 4 — landscape frame (sw600dp+ tablet, 1280×800 canonical). */
@Composable
private fun EqScreenLandscapeFrame(widthDp: Int, heightDp: Int, content: @Composable () -> Unit) {
    val dims = VoxDimensions.from(widthDp = widthDp, heightDp = heightDp, orientation = VoxOrientation.Landscape)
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

private const val TAB_L_W = 1280
private const val TAB_L_H = 800 - SYSTEM_INSET_DP_3BUTTON

// ── Graphic mode, 10-band — control header + curve + preamp/badges + band rows ──

@PreviewTest
@Preview(name = "EqScreen pre-Gate5 — Graphic 10-band (Regular 390×844)", widthDp = REG_W, heightDp = REG_H)
@Composable
private fun EqScreenPreGate5Graphic() {
    EqScreenDiagnosticFrame(REG_W, 844) {
        EqScreen(
            config = EqConfiguration(mode = EqMode.GRAPHIC, bands = graphicBands10, enabled = true),
            isBitPerfect = false,
            presets = fixturePresets,
            onConfigChanged = { _, _ -> },
            onSavePreset = {},
            onDeletePreset = { _, _ -> },
            onRenamePreset = { _, _, _ -> },
            sampleRateHz = 48_000,
            eqDirty = true,
            isReservoirStrategy = true,
            isSessionActive = true,
        )
    }
}

// ── Parametric mode, 5-band — band cards ─────────────────────────────────────

@PreviewTest
@Preview(name = "EqScreen pre-Gate5 — Parametric 5-band (Regular 390×844)", widthDp = REG_W, heightDp = REG_H)
@Composable
private fun EqScreenPreGate5Parametric() {
    EqScreenDiagnosticFrame(REG_W, 844) {
        EqScreen(
            config = EqConfiguration(mode = EqMode.PARAMETRIC, bands = parametricBands5, enabled = true),
            isBitPerfect = false,
            presets = emptyList(),
            onConfigChanged = { _, _ -> },
            onSavePreset = {},
            onDeletePreset = { _, _ -> },
            onRenamePreset = { _, _, _ -> },
            sampleRateHz = 44_100,
        )
    }
}

// ── BIT_PERFECT lockout — control header / switch / band rows all disabled ──

@PreviewTest
@Preview(name = "EqScreen pre-Gate5 — Bit Perfect lockout (Regular 390×844)", widthDp = REG_W, heightDp = REG_H)
@Composable
private fun EqScreenPreGate5BitPerfectLockout() {
    EqScreenDiagnosticFrame(REG_W, 844) {
        EqScreen(
            config = EqConfiguration(mode = EqMode.GRAPHIC, bands = graphicBands10, enabled = true),
            isBitPerfect = true,
            presets = fixturePresets,
            onConfigChanged = { _, _ -> },
            onSavePreset = {},
            onDeletePreset = { _, _ -> },
            onRenamePreset = { _, _, _ -> },
            sampleRateHz = 48_000,
        )
    }
}

// ── Twin Naves Gate 5, Phase B Step 4 — landscape two-pane golden ───────────

@PreviewTest
@Preview(name = "EqScreen Gate5 — Graphic 10-band, Landscape two-pane (1280×800)", widthDp = TAB_L_W, heightDp = TAB_L_H)
@Composable
private fun EqScreenGate5GraphicLandscapeTwoPane() {
    EqScreenLandscapeFrame(TAB_L_W, 800) {
        EqScreen(
            config = EqConfiguration(mode = EqMode.GRAPHIC, bands = graphicBands10, enabled = true),
            isBitPerfect = false,
            presets = fixturePresets,
            onConfigChanged = { _, _ -> },
            onSavePreset = {},
            onDeletePreset = { _, _ -> },
            onRenamePreset = { _, _, _ -> },
            sampleRateHz = 48_000,
            eqDirty = true,
            isReservoirStrategy = true,
            isSessionActive = true,
        )
    }
}

@PreviewTest
@Preview(name = "EqScreen Gate5 — Parametric 5-band, Landscape two-pane (1280×800)", widthDp = TAB_L_W, heightDp = TAB_L_H)
@Composable
private fun EqScreenGate5ParametricLandscapeTwoPane() {
    EqScreenLandscapeFrame(TAB_L_W, 800) {
        EqScreen(
            config = EqConfiguration(mode = EqMode.PARAMETRIC, bands = parametricBands5, enabled = true),
            isBitPerfect = false,
            presets = emptyList(),
            onConfigChanged = { _, _ -> },
            onSavePreset = {},
            onDeletePreset = { _, _ -> },
            onRenamePreset = { _, _, _ -> },
            sampleRateHz = 44_100,
        )
    }
}

// ── Gate 5 fixup — AutoEQ-LOCKED landscape two-pane golden (Item 9) ─────────
// Desk-foot Add/Remove disabled, per-card delete absent, band rows read-only.

private val autoEqLockedEntry = AutoEqIndex.Entry(
    name = "Fixture Headphone",
    source = "oratory1990",
    offset = 0L,
    length = 0,
)

@PreviewTest
@Preview(name = "EqScreen Gate5 — AutoEQ locked, Landscape two-pane (1280×800)", widthDp = TAB_L_W, heightDp = TAB_L_H)
@Composable
private fun EqScreenGate5AutoEqLockedLandscapeTwoPane() {
    EqScreenLandscapeFrame(TAB_L_W, 800) {
        EqScreen(
            config = EqConfiguration(mode = EqMode.GRAPHIC, bands = graphicBands10, enabled = true),
            isBitPerfect = false,
            presets = fixturePresets,
            onConfigChanged = { _, _ -> },
            onSavePreset = {},
            onDeletePreset = { _, _ -> },
            onRenamePreset = { _, _, _ -> },
            sampleRateHz = 48_000,
            sharedAutoEqProfile = autoEqLockedEntry,
        )
    }
}

// ── §15h fixup — NARROW-PANE landscape golden (Veritas Logis P0 remedy) ──────
// 829×690 = rotated Z Fold 4/5 class, the narrowest SHIPPING landscape canvas:
// TwoPaneSpecs.Dsp .50 split → ~414dp panes, Large bucket (410-599dp) — the
// exact squeeze the §15h header rework and pane-inset root fix exist for, and
// the width band the 1280dp goldens above can never exercise (old and new
// header layouts are algebraically identical at 640dp panes). This golden is
// the committed artifact backing EqControlHeader's "~414dp" overflow claim:
// header must render "Presets" whole, both mode chips single-line, Switch
// clear of the PARAMETRIC chip.

private const val NARROW_L_W = 829
private const val NARROW_L_H = 690

@PreviewTest
@Preview(name = "EqScreen §15h — Parametric 5-band, Landscape NARROW two-pane (829×690)", widthDp = NARROW_L_W, heightDp = NARROW_L_H)
@Composable
private fun EqScreenGate5ParametricLandscapeNarrowPane() {
    EqScreenLandscapeFrame(NARROW_L_W, NARROW_L_H) {
        EqScreen(
            config = EqConfiguration(mode = EqMode.PARAMETRIC, bands = parametricBands5, enabled = true),
            isBitPerfect = false,
            presets = emptyList(),
            onConfigChanged = { _, _ -> },
            onSavePreset = {},
            onDeletePreset = { _, _ -> },
            onRenamePreset = { _, _, _ -> },
            sampleRateHz = 44_100,
        )
    }
}
