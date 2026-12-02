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

import com.voxmachinaaudio.player.audio.NativeConvolverBridge

/**
 * An impulse response's peak gain and where it lies: [db] is 20 * log10(max|H(f)|) (negative infinity for an all-zero IR), [hz] the
 * lowest frequency, in Hz, at which that maximum is reached (a flat response reads 0 Hz). [hz] is null exactly when [db] is not finite
 * (silent). On a stereo kernel both are the louder channel's.
 */
internal data class PeakGain(val db: Float, val hz: Float?)

/**
 * Measures an impulse response's peak gain, 20 * log10(max|H(f)|) in dB, and its frequency, the figures the Peak gain readouts state.
 * Cold path only (IR load and re-fit), never the audio thread.
 *
 * The interface exists so [ConvolverIrLoader] can be unit-tested with a fake that does not need the native library.
 * Production binds to [NativeIrPeakGainMeasurer], the same native function the room convolver measures with at creation,
 * so the DSP screen, the pipeline card and the export read one figure. The figure is a readout and drives nothing.
 */
internal interface IrPeakGainMeasurer {

    /**
     * @param samples Interleaved float32 IR, length `frames * channels`.
     * @param channels 1 (mono) or 2 (stereo).
     * @param rateHz The rate the IR is played at; the frequency is the native fraction of the rate times this.
     * @return The peak gain (dB negative infinity and Hz null for an all-zero IR), or null when the measurement cannot run.
     */
    fun measure(samples: FloatArray, channels: Int, rateHz: Int): PeakGain?
}

/** Production [IrPeakGainMeasurer] backed by [NativeConvolverBridge.nativeMeasurePeakGainDb]. */
internal class NativeIrPeakGainMeasurer : IrPeakGainMeasurer {

    override fun measure(samples: FloatArray, channels: Int, rateHz: Int): PeakGain? {
        if (channels !in 1..2 || samples.isEmpty() || samples.size % channels != 0) return null
        NativeConvolverBridge.ensureLoaded()   // at first use: constructing the measurer touches no native code
        val measured = NativeConvolverBridge.nativeMeasurePeakGainDb(samples, samples.size / channels, channels) ?: return null
        val db = measured[0]  // never NaN on success: every tap is checked finite, so native's dB is finite or negative infinity
        val fraction = measured[1]
        return PeakGain(db, if (db.isFinite() && fraction.isFinite()) fraction * rateHz else null)
    }
}
