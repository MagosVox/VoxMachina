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

import com.voxmachinaaudio.player.ui.util.formatDb

/**
 * Pure (Compose-free) row-value formatting for the Assay reveal.
 *
 * **PI3 — type-level exclusion (row-render boundary).** Every function below
 * takes ONLY an [AssayResult] (measured character) — never a
 * [com.voxmachinaaudio.player.data.Song] or any declared-fidelity field.
 * There is nothing here to interpolate a declared value or a "padded"/
 * deviation word into, even by accident. Declared-value context and the
 * padding/upsampling *possibility* live solely in the (i) dialog copy
 * (`AssayDialogCopy.kt`), which reaches back to `Song`/`SourceMetadata`
 * separately and explicitly — never through this file's functions.
 *
 * **PI2 — grep-clean.** No function in this file may ever assemble the
 * strings "fake" / "genuine" / "lossy" / "transcode" into a row value.
 *
 * **DSD withholding — SPLIT RESPONSIBILITY.** Two classes
 * of function withhold for [AssayResult.isDsd] differently:
 *  - **Self-guarding:** the spectral/loudness functions (effective bit depth,
 *    bandwidth, spectral edge, noise floor, integrated loudness, loudness
 *    range, true peak) return `null` when `result.isDsd` — they enforce their
 *    own DSD withholding.
 *  - **Caller-guarded:** the time-domain functions (peak, RMS, crest, DC
 *    offset, mono/phase/correlation, clipping, silence) do NOT check `isDsd` —
 *    for a DSD source they would format the class-default (0/empty) into a
 *    degenerate "Silent" / "DR 0.0" / "None found" value that reads as a
 *    measurement. Their DSD withholding lives ENTIRELY in the caller
 *    ([assayRows] in `AssayRows.kt`, the one list the Charta's
 *    [com.voxmachinaaudio.player.ui.components.AssayReveal] and the Share card read,
 *    which branches on `result.isDsd` and withholds every row). **A new
 *    call site to any caller-guarded function MUST re-add the
 *    `if (!result.isDsd)` wrapper**, or it reopens the phantom-row defect
 *    (withhold all measurement rows for DSD
 *    uniformly). The caller renders [AssayResult.dsdFormatLabel] in place of
 *    every withheld row, rather than forcing a PCM reading onto a 1-bit source.
 */
internal object AssayRowFormat {


    /** "16-bit effective" / "24-bit effective" — Decision 1: the row shows
     *  ONLY the single practical (noise-floor) figure; the strict witness +
     *  reconciliation live in the (i) dialog. Null for DSD or pre-seal. */
    fun effectiveBitDepthRowValue(result: AssayResult): String? {
        if (result.isDsd) return null
        val floor = result.effectiveBitDepthFloor ?: return null
        return "$floor-bit effective"
    }

    /** "Content to 22.05 kHz" / "Content to full band" — top frequency with
     *  energy above the stated dBFS floor. Null for DSD or pre-seal. */
    fun effectiveBandwidthRowValue(result: AssayResult): String? {
        if (result.isDsd) return null
        val edgeHz = result.spectralEdgeHz ?: return null
        // No sample-rate field on AssayResult (source cut — Assay is measured
        // content only), so "full band" is judged against the highest edge any
        // common consumer sample rate's Nyquist could plausibly produce below
        // the -130 dBFS floor. Content measured at/above 21.5 kHz reads as
        // effectively full-band for the CD-quality-and-above cohort; anything
        // measured lower is reported as its own explicit figure.
        val fullBand = edgeHz >= FULL_BAND_THRESHOLD_HZ
        return if (fullBand) "Content to full band" else "Content to ${formatKhz(edgeHz)}"
    }

    /** "Edge at 22.05 kHz" — same underlying measurement as bandwidth (the spectral pass
     *  computes one figure, not a distinct edge-sharpness value; see
     *  [AssayResult.spectralEdgeHz] KDoc). Null for DSD or pre-seal. */
    fun spectralEdgeRowValue(result: AssayResult): String? {
        if (result.isDsd) return null
        val edgeHz = result.spectralEdgeHz ?: return null
        return "Edge at ${formatKhz(edgeHz)}"
    }

    /** "−92.3 dBFS" — measured noise floor. Null for DSD or pre-seal. */
    fun noiseFloorRowValue(result: AssayResult): String? {
        if (result.isDsd) return null
        val floor = result.noiseFloorDbfs ?: return null
        return "${formatDb(floor)} dBFS"
    }


    /** "−3.2 dBFS" / "Silent" — peak level in dBFS (0 dBFS = full scale,
     *  linear 1.0). "Silent" on a zero-peak (digitally silent) file rather
     *  than a formatted negative-infinity. */
    fun peakRowValue(result: AssayResult): String {
        val db = linearToDbfs(result.peakLinear) ?: return "Silent"
        return "${formatDb(db)} dBFS"
    }

    /** "−18.4 dBFS" / "Silent" — RMS level in dBFS. */
    fun rmsRowValue(result: AssayResult): String {
        val db = linearToDbfs(result.rmsLinear) ?: return "Silent"
        return "${formatDb(db)} dBFS"
    }

    /** "DR 12.3" — crest factor, the shipped DR proxy (Decision 3). */
    fun crestFactorRowValue(result: AssayResult): String {
        val crestDb = if (result.crestFactor > 0.0) {
            20.0 * kotlin.math.log10(result.crestFactor)
        } else 0.0
        return "DR ${formatDb(crestDb)}"
    }

    /** "−14.2 LUFS" — integrated loudness. Null for DSD or when every gating
     *  block was silence-gated out, or pre-seal. */
    fun integratedLoudnessRowValue(result: AssayResult): String? {
        if (result.isDsd) return null
        val lufs = result.integratedLoudnessLufs ?: return null
        return "${formatDb(lufs)} LUFS"
    }

    /** "6.8 LU" — loudness range. Null for DSD or pre-seal. */
    fun loudnessRangeRowValue(result: AssayResult): String? {
        if (result.isDsd) return null
        val lra = result.loudnessRangeLu ?: return null
        return "${String.format(java.util.Locale.ROOT, "%.1f", lra)} LU"
    }

    /** "−0.8 dBTP" — 4x-oversampled true peak. Null for DSD or pre-seal. */
    fun truePeakRowValue(result: AssayResult): String? {
        if (result.isDsd) return null
        val tp = result.truePeakDbtp ?: return null
        return "${formatDb(tp)} dBTP"
    }

    /** "+0.0002" / "None found" — worst-magnitude channel's DC offset
     *  reported on the row. The (i) dialog explains the measurement in
     *  general terms; it does not break the figure out per channel. */
    fun dcOffsetRowValue(result: AssayResult): String {
        val worst = result.dcOffsetPerChannel.maxOfOrNull { kotlin.math.abs(it) } ?: 0.0
        if (worst < DC_OFFSET_NEGLIGIBLE_THRESHOLD) return "None found"
        val signed = result.dcOffsetPerChannel.maxByOrNull { kotlin.math.abs(it) } ?: worst
        return "%+.4f".format(signed)
    }


    /** "Monaural content, stereo container" / "Stereo content" — existential
     *  defect measurement, only final once sealed. Null for mono sources. */
    fun monoInStereoRowValue(result: AssayResult): String? {
        val mono = result.monoInStereo ?: return null
        return if (mono) "Monaural content, stereo container" else "Stereo content"
    }

    /** "Channels inverted" / "In phase" — channel-inversion defect. Null for
     *  mono sources or pre-seal. */
    fun phaseRowValue(result: AssayResult): String? {
        val inverted = result.outOfPhase ?: return null
        return if (inverted) "Channels inverted" else "In phase"
    }

    /** "0.94" — Pearson inter-channel correlation, -1.0 to 1.0. Null for mono
     *  sources or pre-seal. */
    fun correlationRowValue(result: AssayResult): String? {
        val corr = result.interChannelCorrelation ?: return null
        return "%.2f".format(corr)
    }


    /** "No clipping found" / "Clipped: N samples" — existential claim seals
     *  on ≥1 detected instance; absence is final only once sealed (caller
     *  gates seal separately — this function is pure formatting). */
    fun clippingRowValue(result: AssayResult): String =
        if (result.clippedSampleCount > 0L) {
            "Clipped: ${result.clippedSampleCount} samples"
        } else {
            "No clipping found"
        }

    /** "0.4 s leading, 1.1 s trailing" / "None found" — silence padding,
     *  frames converted to seconds via the decoded stream's frame count when
     *  a sample rate is available; falls back to a frame count if not. */
    fun silencePaddingRowValue(result: AssayResult, sampleRateHz: Int?): String {
        val lead = result.leadingSilenceFrames
        val trail = result.trailingSilenceFrames
        if (lead <= 0L && trail <= 0L) return "None found"
        val rate = sampleRateHz?.takeIf { it > 0 }
        fun framesLabel(frames: Long): String = if (rate != null) {
            "%.1f s".format(frames.toDouble() / rate)
        } else {
            "$frames frames"
        }
        return when {
            lead > 0L && trail > 0L -> "${framesLabel(lead)} leading, ${framesLabel(trail)} trailing"
            lead > 0L -> "${framesLabel(lead)} leading"
            else -> "${framesLabel(trail)} trailing"
        }
    }


    private fun formatKhz(hz: Double): String {
        val khz = hz / 1000.0
        return if (khz == khz.toLong().toDouble()) {
            "${khz.toLong()} kHz"
        } else {
            "%.2f kHz".format(khz)
        }
    }

    /** Null on non-positive (digitally silent / degenerate) input — never
     *  formats or returns negative infinity. */
    private fun linearToDbfs(linear: Double): Double? =
        if (linear > 0.0 && linear.isFinite()) 20.0 * kotlin.math.log10(linear) else null

    private const val DC_OFFSET_NEGLIGIBLE_THRESHOLD = 0.0001

    /** See [effectiveBandwidthRowValue] KDoc. */
    private const val FULL_BAND_THRESHOLD_HZ = 21_500.0
}
