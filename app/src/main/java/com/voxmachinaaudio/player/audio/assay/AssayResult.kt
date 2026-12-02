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

package com.voxmachinaaudio.player.audio.assay

/**
 * Forensic read of a source file's demonstrable signal content — witnessed
 * information-content, never a provenance verdict.
 *
 * **Doctrinal spine:** we state what the file *carries* (bits,
 * bandwidth, defects), never what it *was* (transcode / upsample / bitrate
 * source). [AssayResult] carries measured character only.
 *
 * **PI3 — type-level exclusion (no declared-fidelity echo).** This type
 * intentionally carries NO field sourced from [com.voxmachinaaudio.player.data.Song]
 * declared fidelity (no `declaredBitDepth`, no `containerFormat`, nothing that
 * lets a future renderer interpolate a declared value onto a measured row —
 * even by accident). The Pipeline Card sole-sources declared fidelity (I8);
 * the Assay sole-sources measured source truth. Renderers must reach
 * back to `Song`/`SourceMetadata` explicitly and separately if a declared
 * value is ever needed in an (i) dialog — never through this type.
 *
 * **Staged population.** The Tier-1
 * time-domain fields are below. Tier-2 (FFT/loudness) fields are populated for
 * PCM sources ([SpectralAccumulator] / [LoudnessAccumulator],
 * folded into [AssayMetricsAccumulator]'s single throttled pass) — still
 * null for DSD sources (see [isDsd] KDoc). A Tier-1-only instance must
 * never reach a renderer. [sealed] is the gate.
 *
 * **Two meanings of "sealed":**
 *  - Tier-1 only: `sealed == true` means *the Tier-1 decode is complete* —
 *    all Tier-1 fields reflect the full decoded stream (EI2).
 *  - Full result: `sealed` is extended to mean *the full result including
 *    Tier-2 is complete*. A renderer may key ONLY on this meaning;
 *    the Tier-1-only meaning never reaches a renderer (enforced by
 *    scope — no renderer exists yet).
 *
 * @property sealed Tier-1 meaning: Tier-1 decode complete, every universal
 *   claim below reflects the entire decoded stream (EI2/EI3). False while
 *   decode is in flight or was cancelled before completion — such an
 *   instance must never be surfaced or cached as final.
 * @property isDsd True for DSD-form sources. When true, [dsdFormatLabel] is
 *   populated and the PCM-idiom bit-depth fields ([effectiveBitDepthStrict],
 *   [effectiveBitDepthFloor]) are withheld (null) — 1-bit DSD has no PCM bit
 *   depth and forcing it into that idiom would be a false conclusion
 *   (DSD entry requirement). Level/defect metrics
 *   (peak/RMS/crest/clipping/DC/mono/phase/silence/correlation) may still be
 *   populated for a DSD source when [postDecimation] is true.
 * @property postDecimation True when the level/defect metrics below were
 *   computed on a decimated/PCM-converted rendition of a DSD source rather
 *   than the native domain. The Tier-1 decode does not populate DSD level metrics (no
 *   DSD decode path is exercised — see [dsdFormatLabel] KDoc); the flag is
 *   defined now so a future DSD-decode extension has a place to
 *   land the distinction without a schema change. Always false for PCM
 *   sources.
 * @property dsdFormatLabel DSD format/rate label (e.g. "DSD64 / 2.8224 MHz /
 *   1-bit"), populated from container header metadata only — no full decode.
 *   Null for non-DSD sources.
 */
data class AssayResult(
    val sealed: Boolean = false,
    val isDsd: Boolean = false,
    val postDecimation: Boolean = false,
    val dsdFormatLabel: String? = null,

    // ---- Tier 1 — time-domain metrics ----
    // Null for DSD sources per the DSD entry requirement — a PCM bit-depth
    // conclusion is meaningless for 1-bit DSD and must not be forced.

    /**
     * Strict effective bit depth: the highest bit position ever observed
     * non-zero across all decoded samples, 1-32. Null for DSD sources or
     * before decode completes.
     */
    val effectiveBitDepthStrict: Int? = null,

    /**
     * Practical noise-floor-derived effective bit depth — distinguishes
     * genuinely-used resolution from dithered/padded low bits that are
     * technically non-zero but carry no signal. Null for DSD sources or
     * before decode completes.
     */
    val effectiveBitDepthFloor: Int? = null,

    /** True if every decoded sample had L == R (existential defect: false
     *  until the full stream confirms; universal claim per EI3). Null before
     *  decode completes. Meaningless (null) for mono sources. */
    val monoInStereo: Boolean? = null,

    /** True if every decoded sample had L == -R (channel-inversion defect).
     *  Null before decode completes or for mono sources. */
    val outOfPhase: Boolean? = null,

    /** Count of full-scale (clipped) samples across the decoded stream.
     *  Existential — valid (and monotonically settled) as soon as ≥1 has
     *  been witnessed; the *absence* claim ("no clipping" i.e. this stays 0)
     *  is only final once [sealed]. */
    val clippedSampleCount: Long = 0L,

    /** Longest run of consecutive full-scale samples on any channel. */
    val longestClippedRunSamples: Long = 0L,

    /** Per-channel DC offset (arithmetic mean of decoded samples), index by
     *  channel. Empty until decode completes. */
    val dcOffsetPerChannel: List<Double> = emptyList(),

    /** Peak absolute sample value across all channels, linear scale (0.0-1.0
     *  nominal; may exceed 1.0 on inter-sample overs in float decode). */
    val peakLinear: Double = 0.0,

    /** RMS level across all channels, linear scale. */
    val rmsLinear: Double = 0.0,

    /** Crest factor (peak / RMS), the shipped "DR (crest)" proxy. Positive
     *  infinity / NaN guarded to 0.0 by the accumulator on a silent file. */
    val crestFactor: Double = 0.0,

    /** Length of leading digital silence, in frames, before first non-zero
     *  sample (any channel). */
    val leadingSilenceFrames: Long = 0L,

    /** Length of trailing digital silence, in frames, after the last
     *  non-zero sample (any channel). */
    val trailingSilenceFrames: Long = 0L,

    /** Pearson inter-channel correlation coefficient, -1.0 to 1.0. Null for
     *  mono sources or before decode completes. */
    val interChannelCorrelation: Double? = null,

    /** Total frames actually decoded and folded into the accumulators. */
    val framesDecoded: Long = 0L,

    // ---- Tier 2 — spectral & loudness ----
    // Populated by AssayDecodeDriver's PCM branch via SpectralAccumulator /
    // LoudnessAccumulator (folded into AssayMetricsAccumulator's single
    // throttled pass — EI1/EI9 preserved, no separate unthrottled pass).
    // Still null for DSD sources — PCM-idiom spectral/bandwidth claims are
    // meaningless for a 1-bit noise-shaped DSD spectrum (see isDsd KDoc);
    // the DSD branch of AssayDecodeDriver.run() returns before reaching
    // this gate's accumulators, exactly mirroring the PCM-bit-depth
    // withholding.

    /** Top frequency with energy above [spectralEdgeFloorDbfs]. Same value
     *  as "effective bandwidth" per the data table (both are
     *  the top-frequency-above-floor measurement; kept as a single field
     *  here since the spectral pass does not yet compute a distinct edge-sharpness
     *  figure — see [SpectralAccumulator.Result] KDoc). **EI7: this is a
     *  frequency measurement ONLY — no code path in this package may derive
     *  a "lossy"/"transcode"/"fake"/"genuine" conclusion from it.** Null
     *  for DSD sources or before decode completes. */
    val spectralEdgeHz: Double? = null,

    /** Absolute dBFS floor used for [spectralEdgeHz] / "no energy above"
     *  claims (-130 dBFS, see
     *  [SpectralAccumulator.SPECTRAL_FLOOR_DBFS]). **Open validation note
     *  (EI6): this value is fixed but not yet validated
     *  against real hi-res masters — a genuine 24-bit master's true noise
     *  floor must sit below -130 dBFS or this floor would false-flag real
     *  content as band-limited. Must always be surfaced to the eventual
     *  (i) dialog copy, never hidden behind an opaque claim.** Null for DSD
     *  sources or before decode completes. */
    val spectralEdgeFloorDbfs: Double? = null,

    /** Measured noise floor in dBFS (mean level of the spectrum's quiet
     *  bins — see [SpectralAccumulator.finish] KDoc for the exact
     *  estimator). Null for DSD sources or before decode completes. */
    val noiseFloorDbfs: Double? = null,

    /** EBU R128 integrated loudness (LUFS), standalone-correct per BS.1770-4
     *  (EI8 — not shaped around ReplayGain's API or
     *  reference level). Null for DSD sources or before decode completes,
     *  or if every gating block was silence-gated out. */
    val integratedLoudnessLufs: Double? = null,

    /** EBU R128 loudness range (LRA), P95-P10 of gated block loudness per
     *  EBU Tech 3342. Null for DSD sources or before decode completes. */
    val loudnessRangeLu: Double? = null,

    /** True peak (dBTP) per ITU-R BS.1770-5 Annex 2: the raw signal 4x
     *  oversampled through the standard's own 48-tap, 4-phase polyphase FIR
     *  interpolator, the peak taken over the sample itself and its four
     *  interpolated phases, so the figure is never below the sample peak
     *  (see [LoudnessAccumulator] KDoc point 6 for the filter and its
     *  stated residual). Null for DSD sources or before decode completes. */
    val truePeakDbtp: Double? = null,
)
