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

// There is no Headroom variant: the heretical path applies no default −2 dB headroom, so a
//   float passthrough is untouched → null transformation.
// Zero engine.* or audio.* imports (charter.H1).
package com.voxmachinaaudio.player.heretical.diagnostics

/**
 * Describes the audio transformation(s) performed by the Engine on the Penitent path
 * between the decoded source and the MMAP buffer.
 *
 * Carried by [HereticalPosture.PenitentGranted.transformation]. Null transformation means the
 * 2-word badge `PENITENT · GRANTED` — no [Transformation] (resample/repack/DSP) from decode
 * to MMAP; channel conform is upstream source preparation, outside this type's ambit.
 * This now covers BOTH the integer passthrough
 * (Case 1, `readFloat=false`) AND the float-source same-rate passthrough (Case 3) — the default
 * −2 dB heretical headroom is not applied, so a float passthrough is genuinely untouched too (level
 * is the phone's domain on the penitent path).
 *
 * **Badge modifier precedence:** `DSP > RESAMPLE > REPACK`. When multiple
 * transformations apply, the badge names the most significant one via the highest-precedence
 * variant present. The Pipeline Card sub-line enumerates all active transformations.
 *
 * **Rates and depths** use the same units throughout: sample rates in Hz (e.g. 48000),
 * bit depths in integer bits (e.g. 16, 24, 32).
 *
 * Zero [engine.*] / [audio.*] imports (charter.H1).
 */
public sealed interface Transformation {

    /**
     * Rate axis: the Engine resampled the source to match the realized HAL endpoint rate.
     *
     * Sub-line rendering: "downsampled (rate reduction)" when [sourceRate] > [targetRate];
     * "upsampled (rate expansion)" when [sourceRate] < [targetRate].
     * Badge modifier: `· RESAMPLE` (second precedence after DSP).
     *
     * @param sourceRate Source sample rate in Hz (e.g. 44100, 96000, 192000).
     * @param targetRate Realized HAL endpoint rate in Hz (e.g. 48000, 44100).
     */
    public data class Resample(val sourceRate: Int, val targetRate: Int) : Transformation

    /**
     * Format axis — bit-depth conversion. Two directions are separately named because their
     * pipeline positions differ (widening is at decode; narrowing is at the sink boundary).
     *
     * Badge modifier: `· REPACK` (third precedence, after DSP and RESAMPLE).
     */
    public sealed interface Repack : Transformation {

        /**
         * Integer source → 32-bit float at the existing
         * [com.voxmachinaaudio.player.heretical.source.PcmFloatSource] decode boundary.
         *
         * Sub-line rendering example: "16-bit integer → 32-bit float repack (at decode)".
         * Applies when an integer source (i16 / i24) is presented to a float-EXCLUSIVE HAL
         * endpoint. The Engine widens via the existing PcmFloatSource mechanism.
         *
         * @param sourceBits Bit depth of the integer source (e.g. 16, 24).
         */
        public data class WidenAtDecode(val sourceBits: Int) : Repack

        /**
         * 32-bit float → integer at the pacing-loop packer step before
         * [com.voxmachinaaudio.player.heretical.session.HereticalSink.writeBytes].
         *
         * Performed by the heretical-side `HereticalPcmPacker` + `HereticalDitherMode.TPDF`
         * machinery.
         * Applies when the realized HAL endpoint is integer and the pacing-loop reads float
         * (because DSP is active or the source was widened).
         *
         * Sub-line rendering example: "32-bit float → 16-bit integer narrowed (TPDF dither,
         * audiophile-grade)". The narrowing lives in the pacing loop (not inside the AAudio
         * sink) to preserve the data-callback's real-time discipline.
         *
         * @param sourceBits Bit depth of the float domain before narrowing (always 32 for
         *   the pacing-loop float pipeline).
         * @param targetBits Bit depth of the packed integer output (e.g. 16, 24, 32).
         */
        public data class NarrowAtSink(val sourceBits: Int, val targetBits: Int) : Repack
    }

    /**
     * Rate retarget combined with format conversion.
     *
     * Badge modifier: the higher-precedence axis dominates; `REPACK` is named when DSP is
     * absent and rate diverged with format conversion. Sub-line names both transformations
     * (e.g. "44.1/24 → 48/float downsampled (rate reduction) + repacked").
     *
     * @param resample The rate-axis component.
     * @param repack The format-axis component (direction per the contained [Repack] variant).
     */
    public data class ResampleAndRepack(val resample: Resample, val repack: Repack) : Transformation

    /**
     * DSD source decimated to PCM at decode (via the heretical
     * [com.voxmachinaaudio.player.heretical.dsd.DsdToPcmSource] — the Engine's own
     * decimator), then resampled to match the realized HAL rate.
     *
     * Always sub-line only on the Pipeline Card; never triggers a third-position badge
     * modifier (the decimation is named in the sub-line explicitly). The Penitent path does not preserve DSD as DSD; this
     * transformation is the C2 confession of that fact.
     *
     * Sub-line rendering example: "2.8MHz DSD → 48/float decimated (Engine PCM conversion
     * + downsample)".
     *
     * @param sourceDsdRate DSD bit frequency in Hz (e.g. 2_822_400 for DSD64).
     * @param targetPcmRateHz Realized HAL sample rate in Hz (e.g. 48000).
     *   Named to match the
     *   test-spec field name ([WaywardLaurelsWL_I4EmitSeamTest]).
     */
    public data class DsdDecimateAndResample(val sourceDsdRate: Int, val targetPcmRateHz: Int) : Transformation

    /**
     * EQ / convolver / parametric DSP engaged on this session.
     *
     * Outranks all other modifiers by badge precedence (DSP > RESAMPLE > REPACK per
     * the badge-precedence rule). Badge modifier: `· DSP`. Sub-line names the active DSP
     * (e.g. "EQ engaged", "convolver engaged").
     *
     * Identity-coefficient filters (Dirac IRs, all-bypass EQ) produce a conservative
     * over-disclosure — the Engine confesses structural engagement, not coefficient identity.
     * This is the correct C2 posture: the badge is a confession surface, not a claim about
     * audible effect.
     */
    public data object DspProcessing : Transformation

    // The `Headroom` variant does not exist: there is no default −2 dB heretical headroom to witness. A float
    // passthrough is genuinely untouched (null transformation), so there is nothing to witness.
}
