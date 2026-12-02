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

package com.voxmachinaaudio.player.engine.tempered

import com.voxmachinaaudio.player.data.loudness.TemperedResolution

/**
 * The level BassPrint's stage took away, for the normaliser to give back: `max(0, −netLevelDb)`
 * of a running stage, in dB. [TemperedResolution.Tempered.netLevelDb] is the stage's modelled loudness change through every
 * enabled tier and `H_t`; a stage that costs level (negative) earns that much credit, and a net gain (positive) earns none (losses only). An identity resolution, a failed join (null) or a withdrawn stage earns nothing.
 *
 * The caller applies it to a measured selection of the loudness source only: a SafeDuck, a tag-bootstrap or a ReplayGain
 * level carries credit 0 and the stage's cost stays stated.
 */
internal fun temperedCreditDb(resolution: TemperedResolution?): Float {
    val net = (resolution as? TemperedResolution.Tempered)?.netLevelDb ?: return 0f
    return if (net.isFinite() && net < 0.0) (-net).toFloat() else 0f
}

/**
 * The USB lane's clip pad of a running stage, in dB: how far its output may exceed the
 * file's own peak when tier 3's follower holds across rate families ([TemperedResolution.crossFamilyCeilingMarginDb]). It travels with
 * [temperedCreditDb], from the same single evaluation of the resolution, and lowers the DIGITAL applied level on every outcome ([com.voxmachinaaudio.player.engine.gain.LoudnessLevel.marginDb]).
 * Zero for an identity resolution, a failed join (null), a withdrawn stage and every same-family or unresampled session.
 */
internal fun temperedCeilingMarginDb(resolution: TemperedResolution?): Float {
    val margin = (resolution as? TemperedResolution.Tempered)?.crossFamilyMarginDb ?: return 0f
    return if (margin.isFinite() && margin > 0.0) margin.toFloat() else 0f
}

/**
 * The fourth term's lift at the top of the band, in dB: `20·log10(1 + g)` for the resolution's `upperGain`. Below the top the shelf
 * lifts less. 0 for a withheld term (`g = 0`), a non-finite or non-positive gain. Derived from the published resolution, never latched.
 */
internal fun temperedUpperLiftDb(upperGain: Double): Double =
    if (upperGain.isFinite() && upperGain > 0.0) 20.0 * kotlin.math.log10(1.0 + upperGain) else 0.0
