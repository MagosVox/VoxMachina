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

package com.voxmachinaaudio.player.engine.dsp

/**
 * A loaded impulse response, ready for handing to [ConvolverProcessor].
 *
 * Held long-lived in the engine as the WANTED room via `DspChainManager.loadedConvolverIr` (read through
 * `PlaybackEngine.loadedConvolverIr`; written only by the load and clear acts and the re-fit to a session's rate) so that
 * it survives session rebuilds without re-parsing the WAV file. A session build reads it once, with the wanted configuration,
 * as one intent snapshot, and bakes it into the native convolver via [ConvolverProcessor]'s constructor. A re-fit keeps
 * [rawSamples] (the same array): its identity is the room's identity wherever the engine compares built with wanted.
 *
 * @property samples Interleaved float32 IR samples. Length == `taps * channels`.
 *   For stereo IRs the layout is L, R, L, R, ... For mono it's a single channel
 *   stream that the native convolver replicates across stereo signal channels.
 * @property taps Per-channel IR length in samples (post-resample, post-cap).
 * @property channels IR channel count: 1 (mono) or 2 (stereo).
 * @property originalRateHz Sample rate of the source WAV file before resampling.
 * @property finalRateHz Sample rate after the optional resample
 *   pass. Equals the session target rate at IR load time.
 * @property peakGainDb The kernel's peak gain in dB: 20 * log10(max|H(f)|) over its
 *   frequency response, measured natively ([IrPeakGainMeasurer]). A readout; it drives
 *   nothing. [Float.NEGATIVE_INFINITY] for an all-zero IR.
 * @property displayName User-visible label (typically the file's basename).
 * @property sourceUri Persistent URI string the loader will reuse to re-decode
 *   the IR if the session target rate changes (rare). Null for synthetic IRs
 *   that have no on-disk source (e.g. instrumented test fixtures).
 * @property rawSamples Pre-resample interleaved float32 samples at
 *   [originalRateHz]. Retained so the engine can re-resample to a new
 *   session rate without re-parsing the WAV file. Length
 *   == raw taps × channels. Excluded from [equals] and [hashCode] — it is a
 *   backing field for re-resample, not part of the IR's logical identity.
 * @property spectrumDb Optional pre-computed FFT magnitude spectrum (in dB)
 *   used by the DSP screen frequency-response chart. Populated by the IR
 *   loader after resampling. The convolver itself does not consume this field;
 *   it is purely a UI-side cache. Null until the chart-rendering helper
 *   computes it.
 * @property peakGainHz The lowest frequency, in Hz at [finalRateHz], at which [peakGainDb]'s maximum is reached (a flat response
 *   reads 0 Hz); on a stereo kernel the louder channel's, as the dB is. Null for an all-zero IR and where it was not measured.
 *   Compared null-safely (never NaN).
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

    // FloatArray uses identity equality by default; data classes inherit that.
    // Override to compare by content for tests + StateFlow distinct-until-changed.
    // rawSamples is intentionally excluded: it is a backing field for re-resample
    // (Iron Gift), not part of the IR's logical identity. Two ConvolverIr instances
    // with the same processed samples but different rawSamples buffers (e.g. one
    // freshly resampled from a new session rate) compare equal — the pipeline card
    // and StateFlow distinct-until-changed behave correctly.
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
        // rawSamples excluded intentionally — see equals() comment above.
        return result
    }
}
