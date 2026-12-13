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

package com.voxmachinaaudio.player.ui.screens.dsp

import com.voxmachinaaudio.player.ui.util.SYSTEM_INSET_DP_3BUTTON

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.tooling.preview.Preview
import com.android.tools.screenshot.PreviewTest
import com.voxmachinaaudio.player.audio.transform.ResamplerFilterMode
import com.voxmachinaaudio.player.engine.dsp.ConvolverConfiguration
import com.voxmachinaaudio.player.engine.dsp.ConvolverIr
import com.voxmachinaaudio.player.engine.dsp.CrossfeedConfiguration
import com.voxmachinaaudio.player.engine.dsp.CrossfeedPreset
import com.voxmachinaaudio.player.engine.dsp.CrossfeedVoicing
import com.voxmachinaaudio.player.ui.theme.MatteBlack
import com.voxmachinaaudio.player.ui.theme.VoxMachinaSecundusTheme
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions
import com.voxmachinaaudio.player.ui.util.VoxDimensions
import com.voxmachinaaudio.player.ui.util.VoxOrientation
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.sin

/**
 * Twin Naves Gate 5, Phase B — pre-extraction golden lock for the
 * Resampler / Convolver / Crossfeed DSP sub-tabs.
 *
 * INV-5a requires byte-identical render before AND after the F6 section
 * extraction the two-pane split needs, BEFORE the Gate 5 pane branch lands.
 * These three sub-tabs had zero tracked golden coverage prior to this
 * campaign — these previews establish that coverage against the
 * pre-extraction composition so the extraction itself is falsifiable.
 *
 * Crossfeed carries NO extraction (Regent ruling R6 — stays single-column in
 * landscape) — its one preview here is the S2a pane-suppression no-op
 * witness; its baseline must survive Phase B untouched.
 *
 * Run: `./gradlew :app:updateDebugScreenshotTest` to capture baselines (see
 * the Golden environment-drift protocol, campaign doc §15b, before running on
 * a dirty tree — Carnage file must be moved aside first).
 */
// Rite of the Raised Throne, Gate 1 obligation 4 (C5, SOLVED): canonical source is
// NowPlayingBudget.kt's `SYSTEM_INSET_DP_3BUTTON` (imported below), not a hand-copy —
// value unchanged (72dp), so no golden in this file changes from this move.
private const val REG_W = 390
private const val REG_H = 844 - SYSTEM_INSET_DP_3BUTTON
private const val TAB_L_W = 1280
private const val TAB_L_H = 800 - SYSTEM_INSET_DP_3BUTTON

@Composable
private fun DspSubTabDiagnosticFrame(widthDp: Int, heightDp: Int, content: @Composable () -> Unit) {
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
private fun DspSubTabLandscapeFrame(widthDp: Int, heightDp: Int, content: @Composable () -> Unit) {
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

// ── Resampler fixtures ───────────────────────────────────────────────────────

// ResamplerImpulseChart requires coefficients.size >= 8192 (taps=8192,
// phases=64, tapsPerPhase=128) to render a non-null stem plot.
private val resamplerCoefficients: FloatArray = FloatArray(8192) { n ->
    val phase = n % 64
    val tap = n / 64
    (sin(2.0 * PI * tap / 128.0) * exp(-tap / 40.0) * (1.0 - phase / 128.0)).toFloat()
}

private val resamplerFrequencyResponseDb: FloatArray = FloatArray(500) { i ->
    val f = i / 500f
    (-0.5f - 40f * f.let { it * it * it * it * it * it * it * it }) // gentle rolloff, non-flat
}

// ── Convolver fixtures ───────────────────────────────────────────────────────

private val convolverIrLoaded: ConvolverIr = run {
    val taps = 512
    val samples = FloatArray(taps) { n -> (exp(-n / 60.0) * sin(2.0 * PI * n / 24.0)).toFloat() }
    ConvolverIr(
        samples = samples,
        taps = taps,
        channels = 1,
        originalRateHz = 48_000,
        finalRateHz = 48_000,
        peakGainDb = -3.2f,
        displayName = "Harman Target.wav",
        sourceUri = "content://fixture/harman.wav",
        rawSamples = samples,
    )
}

// ── Previews: Resampler ──────────────────────────────────────────────────────

@PreviewTest
@Preview(name = "Resampler pre-Gate5 — Mathematical, charts populated (Regular 390×844)", widthDp = REG_W, heightDp = REG_H)
@Composable
private fun ResamplerPreGate5Mathematical() {
    DspSubTabDiagnosticFrame(REG_W, 844) {
        ResamplerSubSection(
            currentMode = ResamplerFilterMode.MATHEMATICAL,
            isBitPerfect = false,
            onModeSelected = {},
            coefficients = resamplerCoefficients,
            frequencyResponseDb = resamplerFrequencyResponseDb,
            isResampling = true,
            sourceRateHz = 44_100,
            targetRateHz = 48_000,
            displaySampleRateHz = 48_000,
            isSessionActive = true,
            canApply = true,
            applyBlockedReason = null,
            onApplyNow = {},
        )
    }
}

@PreviewTest
@Preview(name = "Resampler pre-Gate5 — Brickwall, idle (Regular 390×844)", widthDp = REG_W, heightDp = REG_H)
@Composable
private fun ResamplerPreGate5Brickwall() {
    DspSubTabDiagnosticFrame(REG_W, 844) {
        ResamplerSubSection(
            currentMode = ResamplerFilterMode.BRICKWALL,
            isBitPerfect = false,
            onModeSelected = {},
            coefficients = resamplerCoefficients,
            frequencyResponseDb = resamplerFrequencyResponseDb,
            isResampling = false,
            sourceRateHz = null,
            targetRateHz = null,
            displaySampleRateHz = 44_100,
            isSessionActive = false,
            canApply = false,
            applyBlockedReason = null,
            onApplyNow = {},
        )
    }
}

// ── Previews: Convolver ──────────────────────────────────────────────────────

@PreviewTest
@Preview(name = "Convolver pre-Gate5 — IR loaded, charts populated (Regular 390×844)", widthDp = REG_W, heightDp = REG_H)
@Composable
private fun ConvolverPreGate5IrLoaded() {
    DspSubTabDiagnosticFrame(REG_W, 844) {
        ConvolverSubSection(
            configuration = ConvolverConfiguration(
                enabled = true,
                activeIrUri = convolverIrLoaded.sourceUri,
                activeIrDisplayName = convolverIrLoaded.displayName,
            ),
            isBitPerfect = false,
            loadedIr = convolverIrLoaded,
            loadError = null,
            canApply = true,
            applyBlockedReason = null,
            onApplyNow = {},
            onLoadIr = { _, _ -> },
            onClearIr = {},
            onSetEnabled = {},
        )
    }
}

@PreviewTest
@Preview(name = "Convolver pre-Gate5 — no IR loaded, empty state (Regular 390×844)", widthDp = REG_W, heightDp = REG_H)
@Composable
private fun ConvolverPreGate5Empty() {
    DspSubTabDiagnosticFrame(REG_W, 844) {
        ConvolverSubSection(
            configuration = ConvolverConfiguration(),
            isBitPerfect = false,
            loadedIr = null,
            loadError = null,
            canApply = false,
            applyBlockedReason = null,
            onApplyNow = {},
            onLoadIr = { _, _ -> },
            onClearIr = {},
            onSetEnabled = {},
        )
    }
}

// ── Preview: Crossfeed (S2a pane-suppression no-op witness) ────────────────

@PreviewTest
@Preview(name = "Crossfeed pre-Gate5 — Natural preset enabled (Regular 390×844)", widthDp = REG_W, heightDp = REG_H)
@Composable
private fun CrossfeedPreGate5Enabled() {
    DspSubTabDiagnosticFrame(REG_W, 844) {
        CrossfeedSubSection(
            configuration = CrossfeedConfiguration(enabled = true, preset = CrossfeedPreset.MEDIUM, custom = CrossfeedVoicing.of(700, 60)),
            isBitPerfect = false,
            canApply = true,
            applyBlockedReason = null,
            onApplyNow = {},
            onSetEnabled = {},
            onSetPreset = {},
            onSetCustomVoicing = {},
        )
    }
}

// ═══════════════════════════════════════════════════════════════════════════
// Twin Naves Gate 5, Phase B Step 4 — landscape two-pane goldens (1280×800).
// ═══════════════════════════════════════════════════════════════════════════

@PreviewTest
@Preview(name = "Resampler Gate5 — Landscape two-pane, explanations visible (1280×800)", widthDp = TAB_L_W, heightDp = TAB_L_H)
@Composable
private fun ResamplerGate5LandscapeTwoPane() {
    DspSubTabLandscapeFrame(TAB_L_W, 800) {
        ResamplerSubSection(
            currentMode = ResamplerFilterMode.MATHEMATICAL,
            isBitPerfect = false,
            onModeSelected = {},
            coefficients = resamplerCoefficients,
            frequencyResponseDb = resamplerFrequencyResponseDb,
            isResampling = true,
            sourceRateHz = 44_100,
            targetRateHz = 48_000,
            displaySampleRateHz = 48_000,
            isSessionActive = true,
            canApply = true,
            applyBlockedReason = null,
            onApplyNow = {},
        )
    }
}

@PreviewTest
@Preview(name = "Convolver Gate5 — Landscape two-pane, IR loaded (1280×800)", widthDp = TAB_L_W, heightDp = TAB_L_H)
@Composable
private fun ConvolverGate5LandscapeTwoPane() {
    DspSubTabLandscapeFrame(TAB_L_W, 800) {
        ConvolverSubSection(
            configuration = ConvolverConfiguration(
                enabled = true,
                activeIrUri = convolverIrLoaded.sourceUri,
                activeIrDisplayName = convolverIrLoaded.displayName,
            ),
            isBitPerfect = false,
            loadedIr = convolverIrLoaded,
            loadError = null,
            canApply = true,
            applyBlockedReason = null,
            onApplyNow = {},
            onLoadIr = { _, _ -> },
            onClearIr = {},
            onSetEnabled = {},
        )
    }
}

// Gate 5 fixup (Item 9) — landscape, NO IR loaded: pins the empty-pane
// placeholder text (also pins Item 5's corrected copy).
@PreviewTest
@Preview(name = "Convolver Gate5 — Landscape two-pane, no IR loaded (1280×800)", widthDp = TAB_L_W, heightDp = TAB_L_H)
@Composable
private fun ConvolverGate5LandscapeNoIr() {
    DspSubTabLandscapeFrame(TAB_L_W, 800) {
        ConvolverSubSection(
            configuration = ConvolverConfiguration(),
            isBitPerfect = false,
            loadedIr = null,
            loadError = null,
            canApply = false,
            applyBlockedReason = null,
            onApplyNow = {},
            onLoadIr = { _, _ -> },
            onClearIr = {},
            onSetEnabled = {},
        )
    }
}

/**
 * Crossfeed Gate5 — Landscape, single-column-in-landscape (S2a pane-suppression
 * witness, Regent ruling R6). Confirms CrossfeedSubSection renders NO
 * TwoPaneHost split even in a landscape/tablet frame.
 */
@PreviewTest
@Preview(name = "Crossfeed Gate5 — Landscape, single-column no-op (1280×800)", widthDp = TAB_L_W, heightDp = TAB_L_H)
@Composable
private fun CrossfeedGate5LandscapeSingleColumn() {
    DspSubTabLandscapeFrame(TAB_L_W, 800) {
        CrossfeedSubSection(
            configuration = CrossfeedConfiguration(enabled = true, preset = CrossfeedPreset.MEDIUM, custom = CrossfeedVoicing.of(700, 60)),
            isBitPerfect = false,
            canApply = true,
            applyBlockedReason = null,
            onApplyNow = {},
            onSetEnabled = {},
            onSetPreset = {},
            onSetCustomVoicing = {},
        )
    }
}
