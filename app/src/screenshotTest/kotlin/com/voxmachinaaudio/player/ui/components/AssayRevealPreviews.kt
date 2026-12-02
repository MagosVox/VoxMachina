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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.android.tools.screenshot.PreviewTest
import com.voxmachinaaudio.player.audio.assay.AssayResult
import com.voxmachinaaudio.player.ui.theme.MatteBlack
import com.voxmachinaaudio.player.ui.theme.VoxMachinaSecundusTheme

/**
 * Screenshot-test previews for [AssayReveal] — Rite of the Charta Unbound, Gate 3.
 *
 * **TA1 (what is tested):**
 * - Pre-seal loading state (PI1 — no interim leak: the loading line ONLY).
 * - A fully-sealed PCM assay across all four sections, dense Pipeline-Card row
 *   form (fixed [ASSAY_LABEL_COLUMN_DP] label column + value + (i) glyph).
 * - A sealed DSD assay — header-only in production, so EVERY measurement row
 *   across ALL sections (Resolution & Bandwidth, Dynamics & Levels, Channels,
 *   Integrity) is withheld uniformly by [com.voxmachinaaudio.player.audio.assay.assayRows], no live value and
 *   no (i) dialog on any of them (Regent 2026-07-03 RULED withhold-all).
 * - Compact / Regular / Large screen-class buckets at font-scale 1.0.
 * - Large font-scale (2.0) regression lock on the sealed PCM state at Regular
 *   AND Compact width (Compact is the worst-case cell for the fixed 92dp label
 *   column — labels wrap rather than clip at fs2.0, per registry.L8).
 *
 * **TA2 (user-observable behavior protected):** the loading→seal boundary
 * never leaks partial data; DSD sources show the format label and withhold
 * every measurement row across all sections uniformly (never presenting a
 * header-only default as a "Silent" / "DR 0.0" / "None found" measurement, and
 * never leaving a dead (i) button on an unmeasured datum); rows reflow without
 * clipping across the screen-class × font-scale matrix.
 *
 * **TA3 (invariants preserved):** PI1 (no interim leak), PI4 (styling-idiom
 * reuse — auramiteBorder / VoxDialogTitle / MatteBlack / DimWhite / SoftWhite
 * tokens, and the Pipeline-Card `PipelineStage` Auramite-gradient section
 * divider — reuse of an existing precedent, no new visual primitive).
 *
 * Run:
 *   ./gradlew updateDebugScreenshotTest
 */

private fun sealedPcmResult() = AssayResult(
    sealed = true,
    isDsd = false,
    effectiveBitDepthStrict = 20,
    effectiveBitDepthFloor = 16,
    monoInStereo = false,
    outOfPhase = false,
    clippedSampleCount = 0L,
    dcOffsetPerChannel = listOf(0.0001, -0.00008),
    peakLinear = 0.891,
    rmsLinear = 0.112,
    crestFactor = 7.9,
    leadingSilenceFrames = 0L,
    trailingSilenceFrames = 4410L,
    interChannelCorrelation = 0.91,
    framesDecoded = 10_000_000L,
    spectralEdgeHz = 22_050.0,
    spectralEdgeFloorDbfs = -130.0,
    noiseFloorDbfs = -94.2,
    integratedLoudnessLufs = -14.6,
    loudnessRangeLu = 7.2,
    truePeakDbtp = -0.6,
)

// Production-accurate DSD result: AssayDecodeDriver.runGated() returns
// header-only for DSD (no accumulator runs), so EVERY Tier-1/Tier-2 field is
// left at its class default. Deliberately NOT hand-populated (Veritas P1,
// Scrutator): a fixture with plausible peak/RMS/crest values would let a future
// accidental un-guarding of a caller-guarded row screenshot as a believable
// number instead of the honest degeneracy ("Silent"/"DR 0.0") — masking the
// exact phantom-row regression this gate closed. With real defaults, any such
// regression renders visibly wrong.
private fun sealedDsdResult() = AssayResult(
    sealed = true,
    isDsd = true,
    dsdFormatLabel = "DSD64 · 2.8224 MHz · 1-bit",
)

@Composable
private fun AssayPreviewScaffold(
    content: @Composable () -> Unit,
) {
    VoxMachinaSecundusTheme {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(MatteBlack),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(16.dp)
                    .verticalScroll(rememberScrollState()),
            ) {
                content()
            }
        }
    }
}

// ── Pre-seal loading state — PI1 lock ─────────────────────────────────────

@PreviewTest
@Preview(name = "Assay — loading (pre-seal, PI1 lock)", widthDp = 390, heightDp = 500)
@Composable
private fun LoadingStatePreview() {
    AssayPreviewScaffold {
        AssayReveal(result = null, sampleRateHz = null)
    }
}

// ── Pre-seal loading state, populated bar — Rite of the Reckoned Cogitation ──
//
// Gate 1 Veritas remediation item #1: the determinate CogitatingProgressBar
// (the one new pixel-visible element this rite ships) had zero render
// coverage — LoadingStatePreview above always renders progress = null (cog +
// ticker only, no bar). Mirrors LoadingStatePreview exactly except for the
// non-null progress fraction, so the bar actually paints.

@PreviewTest
@Preview(name = "Assay — loading, populated progress bar", widthDp = 390, heightDp = 500)
@Composable
private fun LoadingStatePopulatedProgressPreview() {
    AssayPreviewScaffold {
        AssayReveal(result = null, sampleRateHz = null, progress = 0.4f)
    }
}

// ── Sealed PCM — Compact ───────────────────────────────────────────────────

@PreviewTest
@Preview(name = "Assay — sealed PCM, Compact fs1.0", widthDp = 340, heightDp = 800)
@Composable
private fun SealedPcmCompactPreview() {
    AssayPreviewScaffold {
        AssayReveal(result = sealedPcmResult(), sampleRateHz = 44_100)
    }
}

// ── Sealed PCM — Regular ───────────────────────────────────────────────────

@PreviewTest
@Preview(name = "Assay — sealed PCM, Regular fs1.0", widthDp = 390, heightDp = 800)
@Composable
private fun SealedPcmRegularPreview() {
    AssayPreviewScaffold {
        AssayReveal(result = sealedPcmResult(), sampleRateHz = 44_100)
    }
}

// ── Sealed PCM — Large ─────────────────────────────────────────────────────

@PreviewTest
@Preview(name = "Assay — sealed PCM, Large fs1.0", widthDp = 440, heightDp = 800)
@Composable
private fun SealedPcmLargePreview() {
    AssayPreviewScaffold {
        AssayReveal(result = sealedPcmResult(), sampleRateHz = 44_100)
    }
}

// ── Sealed DSD — withheld PCM-idiom rows ──────────────────────────────────

@PreviewTest
@Preview(name = "Assay — sealed DSD (withheld rows)", widthDp = 390, heightDp = 900)
@Composable
private fun SealedDsdPreview() {
    AssayPreviewScaffold {
        AssayReveal(result = sealedDsdResult(), sampleRateHz = null)
    }
}
