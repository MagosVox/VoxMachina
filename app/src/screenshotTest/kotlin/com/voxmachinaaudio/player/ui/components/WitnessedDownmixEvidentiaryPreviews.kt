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
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.android.tools.screenshot.PreviewTest
import com.voxmachinaaudio.player.audio.HeadroomApplier
import com.voxmachinaaudio.player.audio.PayloadFormat
import com.voxmachinaaudio.player.audio.diagnostics.DecoderPath
import com.voxmachinaaudio.player.audio.diagnostics.DsdTransportMode
import com.voxmachinaaudio.player.audio.diagnostics.PlaybackDiagnostics
import com.voxmachinaaudio.player.audio.diagnostics.RenderFidelity
import com.voxmachinaaudio.player.audio.diagnostics.RenderTruth
import com.voxmachinaaudio.player.audio.diagnostics.SourceMetadata
import com.voxmachinaaudio.player.audio.source.PipelineDomain
import com.voxmachinaaudio.player.common.CodecClass
import com.voxmachinaaudio.player.engine.policy.TransformationRequirement
import com.voxmachinaaudio.player.ui.theme.MatteBlack
import com.voxmachinaaudio.player.ui.theme.VoxMachinaSecundusTheme
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions
import com.voxmachinaaudio.player.ui.util.VoxDimensions

// ─────────────────────────────────────────────────────────────────────────────
// Rite of the Witnessed Downmix — evidentiary screenshot previews.
//
// Regent-ordered (2026-07-20): no multichannel files exist on-device to exercise
// the sacred CHANNEL CONFORM row (G1 badge fix + G2 row) manually. These five
// previews render the REAL production dispatcher (PipelineCard → RenderPipelineCard)
// against honest hand-built fixtures, so the row's content and its position between
// SOURCE → DECODE and RESAMPLE are visually witnessed without a live 5.1/3.0 file.
//
//   P1: 5.1 FLAC downmix — CHANNEL CONFORM "Downmix / 5.1 → stereo · LFE dropped" +
//       "Order / Assumed (channel count only)" caveat row; badge DSP ACTIVE (honest:
//       DOWNMIX_TO_STEREO always classifies DSP_ACTIVE per StageClassification, G1).
//   P2: 3.0 FLAC downmix — CHANNEL CONFORM "Downmix / 3.0 → stereo" + Order caveat;
//       badge DSP ACTIVE.
//   P3: Mono fan-out — CHANNEL CONFORM "Duplicate / Mono → stereo", NO Order row
//       (no channel-order ambiguity to caveat for a single duplicated channel).
//       Rendered as the real production shape for this case — integer bypass,
//       format-matched — so the badge is honestly BIT PERFECT (Rite of the True
//       Mirror; MONO_TO_STEREO classifies BIT_PERFECT).
//   P4: Stereo direct, BIT_PERFECT — channelTransforms empty. CHANNEL CONFORM stage
//       is ABSENT — proves INV-G2-1 (hidden-when-inoperative) via the derivation
//       function returning null for an empty list.
//   P5: DSD Native — render is RenderTruth.DsdRender, not PcmRender. CHANNEL CONFORM
//       is ABSENT via a different structural path than P4: RenderPipelineCard's
//       `render as? RenderTruth.PcmRender` cast fails, so pcmRender is null and the
//       whole CHANNEL CONFORM guard (`pcmRender != null`) short-circuits before the
//       derivation function is even called.
//
// Renders through the real production dispatcher — PipelineCard(diag, source,
// render, ...) — with `diag` a bare PlaybackDiagnostics(). Only diag's TYPE selects
// the RenderPipelineCard branch inside PipelineCard's `when`; source/render are
// threaded as separate parameters (mirroring how NowPlayingScreen/PlaybackViewModel
// actually call this composable — diag and source/render are independently observed
// state, not one derived from the other). house pattern per HereticalSurfacePreviews.kt.
//
// Run: ./gradlew :app:updateDebugScreenshotTest
// ─────────────────────────────────────────────────────────────────────────────

private const val PREVIEW_WIDTH_DP = 390
private const val PREVIEW_HEIGHT_DP = 844

// ── P1: 5.1 downmix ─────────────────────────────────────────────────────────

private val P1_SOURCE = SourceMetadata(
    codec = "FLAC",
    codecClass = CodecClass.LOSSLESS,
    sampleRateHz = 48_000,
    bitDepth = 24,
    channelCount = 6,
    durationMs = 245_000L,
    decoderPath = DecoderPath.SOFTWARE_FLAC,
    bitrateKbps = null,
)

private val P1_RENDER = RenderTruth.PcmRender(
    outputSampleRateHz = 48_000,
    outputBitDepth = 24,
    outputChannelCount = 2,
    payloadFormat = PayloadFormat.S24_3LE,
    resamplerMode = null,
    resampleRatio = null,
    channelTransforms = listOf(TransformationRequirement.DOWNMIX_TO_STEREO),
    headroomDb = HeadroomApplier.STABLE_HEADROOM_DB,
    fidelity = RenderFidelity.DSP_ACTIVE,
    pipelineDomain = PipelineDomain.FLOAT32,
)

@PreviewTest
@Preview(
    name = "Witnessed Downmix P1 — 5.1 downmix (DSP ACTIVE)",
    widthDp = PREVIEW_WIDTH_DP,
    heightDp = PREVIEW_HEIGHT_DP,
)
@Composable
private fun WitnessedDownmixP1_FiveOne() {
    WitnessedDownmixCardPreview(source = P1_SOURCE, render = P1_RENDER)
}

// ── P2: 3.0 downmix ─────────────────────────────────────────────────────────

private val P2_SOURCE = SourceMetadata(
    codec = "FLAC",
    codecClass = CodecClass.LOSSLESS,
    sampleRateHz = 44_100,
    bitDepth = 16,
    channelCount = 3,
    durationMs = 198_000L,
    decoderPath = DecoderPath.SOFTWARE_FLAC,
    bitrateKbps = null,
)

private val P2_RENDER = RenderTruth.PcmRender(
    outputSampleRateHz = 44_100,
    outputBitDepth = 24,
    outputChannelCount = 2,
    payloadFormat = PayloadFormat.S24_3LE,
    resamplerMode = null,
    resampleRatio = null,
    channelTransforms = listOf(TransformationRequirement.DOWNMIX_TO_STEREO),
    headroomDb = HeadroomApplier.STABLE_HEADROOM_DB,
    fidelity = RenderFidelity.DSP_ACTIVE,
    pipelineDomain = PipelineDomain.FLOAT32,
)

@PreviewTest
@Preview(
    name = "Witnessed Downmix P2 — 3.0 downmix (DSP ACTIVE)",
    widthDp = PREVIEW_WIDTH_DP,
    heightDp = PREVIEW_HEIGHT_DP,
)
@Composable
private fun WitnessedDownmixP2_ThreeZero() {
    WitnessedDownmixCardPreview(source = P2_SOURCE, render = P2_RENDER)
}

// ── P3: Mono fan-out ────────────────────────────────────────────────────────

private val P3_SOURCE = SourceMetadata(
    codec = "FLAC",
    codecClass = CodecClass.LOSSLESS,
    sampleRateHz = 44_100,
    bitDepth = 16,
    channelCount = 1,
    durationMs = 62_000L,
    decoderPath = DecoderPath.SOFTWARE_FLAC,
    bitrateKbps = null,
)

// Integer bypass, honest per Rite of the True Mirror: mono source duplicated to a
// format-matched stereo DAC, no DSP — the actual production shape that reaches
// BIT_PERFECT with a mono fan-out (MONO_TO_STEREO classifies BIT_PERFECT).
private val P3_RENDER = RenderTruth.PcmRender(
    outputSampleRateHz = 44_100,
    outputBitDepth = 16,
    outputChannelCount = 2,
    payloadFormat = PayloadFormat.S16_LE,
    resamplerMode = null,
    resampleRatio = null,
    channelTransforms = listOf(TransformationRequirement.DUPLICATE_MONO_TO_STEREO),
    headroomDb = null,
    fidelity = RenderFidelity.BIT_PERFECT,
    pipelineDomain = PipelineDomain.INTEGER_PASSTHROUGH,
)

@PreviewTest
@Preview(
    name = "Witnessed Downmix P3 — Mono fan-out (BIT PERFECT, no Order row)",
    widthDp = PREVIEW_WIDTH_DP,
    heightDp = PREVIEW_HEIGHT_DP,
)
@Composable
private fun WitnessedDownmixP3_MonoFanOut() {
    WitnessedDownmixCardPreview(source = P3_SOURCE, render = P3_RENDER)
}

// ── P4: Stereo direct, BIT_PERFECT — CHANNEL CONFORM absent (INV-G2-1) ──────

private val P4_SOURCE = SourceMetadata(
    codec = "FLAC",
    codecClass = CodecClass.LOSSLESS,
    sampleRateHz = 44_100,
    bitDepth = 24,
    channelCount = 2,
    durationMs = 210_000L,
    decoderPath = DecoderPath.SOFTWARE_FLAC,
    bitrateKbps = null,
)

private val P4_RENDER = RenderTruth.PcmRender(
    outputSampleRateHz = 44_100,
    outputBitDepth = 24,
    outputChannelCount = 2,
    payloadFormat = PayloadFormat.S24_3LE,
    resamplerMode = null,
    resampleRatio = null,
    channelTransforms = emptyList(),
    headroomDb = null,
    fidelity = RenderFidelity.BIT_PERFECT,
    pipelineDomain = PipelineDomain.INTEGER_PASSTHROUGH,
)

@PreviewTest
@Preview(
    name = "Witnessed Downmix P4 — Stereo direct BIT PERFECT (CHANNEL CONFORM absent)",
    widthDp = PREVIEW_WIDTH_DP,
    heightDp = PREVIEW_HEIGHT_DP,
)
@Composable
private fun WitnessedDownmixP4_StereoDirect() {
    WitnessedDownmixCardPreview(source = P4_SOURCE, render = P4_RENDER)
}

// ── P5: DSD Native — CHANNEL CONFORM absent (render is not PcmRender) ──────

private val P5_SOURCE = SourceMetadata(
    codec = "DSD64",
    codecClass = CodecClass.LOSSLESS,
    sampleRateHz = 2_822_400,
    // DSD is 1-bit PDM (SourceMetadataFactory.forDsd — never fabricated as a PCM depth).
    bitDepth = 1,
    channelCount = 2,
    durationMs = 300_000L,
    decoderPath = DecoderPath.DSD_DSF_PARSER,
    bitrateKbps = null,
)

private val P5_RENDER = RenderTruth.DsdRender(
    dsdRateHz = 2_822_400L,
    transportMode = DsdTransportMode.NATIVE,
    channelCount = 2,
    outputSampleRateHz = 2_822_400,
    fidelity = RenderFidelity.BIT_PERFECT,
    pipelineDomain = PipelineDomain.DSD_NATIVE,
)

@PreviewTest
@Preview(
    name = "Witnessed Downmix P5 — DSD Native (CHANNEL CONFORM absent)",
    widthDp = PREVIEW_WIDTH_DP,
    heightDp = PREVIEW_HEIGHT_DP,
)
@Composable
private fun WitnessedDownmixP5_DsdNative() {
    WitnessedDownmixCardPreview(source = P5_SOURCE, render = P5_RENDER)
}

// ── Shared wrapper: renders the real production dispatcher ─────────────────

/**
 * Renders the full card via [PipelineCard] — the real production dispatcher
 * NowPlayingScreen calls — with `diag` a bare [PlaybackDiagnostics] (only its
 * type selects the [RenderPipelineCard] branch; `source`/`render` are the
 * independently-threaded params, matching production wiring).
 */
@Composable
private fun WitnessedDownmixCardPreview(source: SourceMetadata, render: RenderTruth) {
    val voxDims = VoxDimensions.from(PREVIEW_WIDTH_DP, PREVIEW_HEIGHT_DP)
    VoxMachinaSecundusTheme {
        CompositionLocalProvider(
            LocalVoxDimensions provides voxDims,
            LocalDensity provides LocalDensity.current,
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(MatteBlack)
                    .padding(16.dp),
            ) {
                PipelineCard(
                    diag = PlaybackDiagnostics(),
                    source = source,
                    render = render,
                )
            }
        }
    }
}
