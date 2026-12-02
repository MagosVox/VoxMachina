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
 * JVM test double for [IrPeakGainMeasurer] (Rite of the Stated Room G1, G3). It returns the [figure] (dB) it was given, whatever the samples, and
 * a frequency of [fractionOfRate] times the rate it was HANDED (the native measurer returns a fraction of the rate and the production measurer multiplies by
 * the rate it is handed, so the fake does the same: a pass proves the loader or re-fit handed the kernel's own final rate). It records what it was handed.
 *
 * A test picks a [figure] that is NOT the IR's tap peak (20 log10 max|h|), so a loader or re-fit that still scanned the taps itself would read a different
 * number and the test would fail: a pass proves the figure came from the injected measurer. The default [fractionOfRate], 0.125, is dyadic, so
 * `fraction * rateHz` is exact in Float: 6,000 Hz at 48,000, 12,000 Hz at 96,000, 5,512.5 Hz at 44,100.
 *
 * A null [figure] is a measurer that cannot run (null). A non-finite [figure] is a silent kernel: its frequency is null (the [PeakGain] contract: hz is null iff db is not finite).
 */
internal class FakeIrPeakGainMeasurer(
    private val figure: Float? = 7.5f,
    private val fractionOfRate: Float = 0.125f,
) : IrPeakGainMeasurer {
    var callCount: Int = 0
        private set
    var lastSamples: FloatArray? = null
        private set
    var lastChannels: Int = -1
        private set
    var lastRateHz: Int = -1
        private set

    override fun measure(samples: FloatArray, channels: Int, rateHz: Int): PeakGain? {
        callCount++
        lastSamples = samples
        lastChannels = channels
        lastRateHz = rateHz
        val db = figure ?: return null
        return PeakGain(db, if (db.isFinite()) fractionOfRate * rateHz else null)
    }
}
