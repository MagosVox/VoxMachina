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

package com.voxmachinaaudio.player.heretical.session

import android.util.Log
import com.voxmachinaaudio.player.heretical.dsp.ConvolverIr
import com.voxmachinaaudio.player.heretical.dsp.IrResampleDispatcher
import com.voxmachinaaudio.player.heretical.dsp.ceiling

private const val TAG = "HereticalConvolverIrFit"

/**
 * Fits [ir] to [rateHz]: the heretical lane's copy of the engine's `DspChainManager.reresampleIrIfNeeded`
 * Minus its hot-swap lock and its write-back. An IR whose
 * [ConvolverIr.finalRateHz] is already [rateHz] is returned as is and [dispatcher] is never invoked; otherwise
 * [ConvolverIr.rawSamples] are resampled from [ConvolverIr.originalRateHz] to [rateHz] (the dispatcher scales the
 * kernel by source/target) into a NEW [ConvolverIr]; the argument is never written. Null when the resample is
 * refused or yields no frames.
 *
 * A change to either copy is diffed against `DspChainManager.reresampleIrIfNeeded` and either ported or declared.
 */
internal fun fitConvolverIrToRate(
    ir: ConvolverIr,
    rateHz: Int,
    dispatcher: () -> IrResampleDispatcher,
): ConvolverIr? {
    if (ir.finalRateHz == rateHz) return ir

    Log.i(TAG, "re-fitting IR '${ir.displayName}' " +
        "${ir.originalRateHz} Hz (stored at ${ir.finalRateHz} Hz) -> $rateHz Hz")
    val resampled = dispatcher().resample(
        samples = ir.rawSamples,
        channels = ir.channels,
        sourceRate = ir.originalRateHz,
        targetRate = rateHz,
    )
    if (resampled == null) {
        Log.e(TAG, "resample failed '${ir.displayName}' " +
            "${ir.originalRateHz} -> $rateHz; skipping convolver.")
        return null
    }
    val finalFrames = (resampled.size / ir.channels)
        .coerceAtMost(ceiling(rateHz))
    if (finalFrames == 0) {
        Log.e(TAG, "post-resample IR has zero frames for '${ir.displayName}'")
        return null
    }
    val finalSamples = if (finalFrames * ir.channels == resampled.size) resampled
        else resampled.copyOf(finalFrames * ir.channels)
    var peakAbs = 0f
    for (s in finalSamples) { val a = kotlin.math.abs(s); if (a > peakAbs) peakAbs = a }
    val peakGainDb = if (peakAbs <= 0f) Float.NEGATIVE_INFINITY
        else 20f * kotlin.math.log10(peakAbs)
    return ConvolverIr(
        samples = finalSamples,
        taps = finalFrames,
        channels = ir.channels,
        originalRateHz = ir.originalRateHz,
        finalRateHz = rateHz,
        peakGainDb = peakGainDb,
        displayName = ir.displayName,
        sourceUri = ir.sourceUri,
        rawSamples = ir.rawSamples,
        spectrumDb = null,
    )
}
