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

// MIRROR: copied from engine/dsp/ConvolverIr.kt per charter.H1.
// Diff on DSP/transport changes.
package com.voxmachinaaudio.player.heretical.dsp

/**
 * Heretical copy of engine/dsp/ConvolverIr.kt — DSP logic byte-faithful. See the origin for
 * architecture rationale.
 *
 * A loaded impulse response, ready for handing to [ConvolverProcessor].
 *
 * @property samples Interleaved float32 IR samples. Length == `taps * channels`.
 * @property taps Per-channel IR length in samples (post-resample, post-cap).
 * @property channels IR channel count: 1 (mono) or 2 (stereo).
 * @property originalRateHz Sample rate of the source WAV file before resampling.
 * @property finalRateHz Sample rate after the optional resample pass.
 * @property peakGainDb Peak absolute IR sample magnitude in dBFS relative to 1.0.
 * @property displayName User-visible label.
 * @property sourceUri Persistent URI string for re-decode. Null for synthetic IRs.
 * @property rawSamples Pre-resample interleaved float32 samples at [originalRateHz].
 * @property spectrumDb Optional pre-computed FFT magnitude spectrum (in dB). UI-side cache only.
 * @property peakGainHz The frequency, in Hz, at which the peak is reached; null where it was not measured.
 */
data class ConvolverIr(
    val samples: FloatArray,
    val taps: Int,
    val channels: Int,
    val originalRateHz: Int,
    val finalRateHz: Int,
    val peakGainDb: Float,
    val displayName: String,
    val sourceUri: String?,
    val rawSamples: FloatArray,
    val spectrumDb: FloatArray? = null,
    val peakGainHz: Float? = null,
) {
    init {
        require(finalRateHz > 0) { "finalRateHz must be positive: $finalRateHz" }
        require(taps in 1..ceiling(finalRateHz)) { "taps out of range [1, ${ceiling(finalRateHz)}] at $finalRateHz Hz: $taps" }
        require(channels in 1..2) { "channels must be 1 or 2: $channels" }
        require(samples.size == taps * channels) {
            "samples.size=${samples.size} != taps*channels=${taps * channels}"
        }
        require(originalRateHz > 0) { "originalRateHz must be positive: $originalRateHz" }
        require(rawSamples.isNotEmpty()) { "rawSamples must not be empty" }
        require(rawSamples.size % channels == 0) {
            "rawSamples.size=${rawSamples.size} is not a multiple of channels=$channels"
        }
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is ConvolverIr) return false
        if (taps != other.taps) return false
        if (channels != other.channels) return false
        if (originalRateHz != other.originalRateHz) return false
        if (finalRateHz != other.finalRateHz) return false
        if (peakGainDb != other.peakGainDb) return false
        if (peakGainHz != other.peakGainHz) return false
        if (displayName != other.displayName) return false
        if (sourceUri != other.sourceUri) return false
        if (!samples.contentEquals(other.samples)) return false
        if (spectrumDb == null) {
            if (other.spectrumDb != null) return false
        } else {
            if (other.spectrumDb == null) return false
            if (!spectrumDb.contentEquals(other.spectrumDb)) return false
        }
        return true
    }

    override fun hashCode(): Int {
        var result = samples.contentHashCode()
        result = 31 * result + taps
        result = 31 * result + channels
        result = 31 * result + originalRateHz
        result = 31 * result + finalRateHz
        result = 31 * result + peakGainDb.hashCode()
        result = 31 * result + (peakGainHz?.hashCode() ?: 0)
        result = 31 * result + displayName.hashCode()
        result = 31 * result + (sourceUri?.hashCode() ?: 0)
        result = 31 * result + (spectrumDb?.contentHashCode() ?: 0)
        return result
    }
}
