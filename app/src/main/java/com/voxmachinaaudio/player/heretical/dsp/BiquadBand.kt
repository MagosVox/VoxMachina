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

// MIRROR: copied from engine/dsp/BiquadBand.kt per charter.H1.
// Diff on DSP/transport changes.
package com.voxmachinaaudio.player.heretical.dsp

/**
 * Heretical copy of engine/dsp/BiquadBand.kt — DSP logic byte-faithful. See the origin for
 * architecture rationale.
 *
 * Single EQ band configuration. Pure Kotlin, no Android dependencies.
 *
 * Describes one biquad filter stage: center frequency, gain, Q factor, and filter type.
 * The [EqProcessor] converts a list of bands into biquad coefficients and applies them
 * sequentially, in double precision inside the native stage (float32 is only the hand-off word).
 *
 * charter.§I.1: Q is always specified, never hidden. In Graphic mode the UI computes Q
 * from band spacing and displays it read-only. In Parametric mode Q is user-adjustable.
 */
data class BiquadBand(
    /** Center frequency in Hz. Manual-edit envelope: 20–20000 Hz. Imported profiles may exceed this. */
    val frequency: Float,
    /** Gain in dB. Manual-edit envelope: ±12 dB. Imported profiles may exceed this. */
    val gainDb: Float,
    /** Quality factor. Higher Q = narrower bandwidth. Manual-edit envelope: 0.1–10.0. */
    val q: Float,
    /** Filter type. Determines coefficient computation. */
    val type: FilterType,
    /** Whether this band is active. Disabled bands are skipped in processing. */
    val enabled: Boolean = true,
) {
    /**
     * True when this band changes the signal: it is enabled AND either its type ignores the
     * gain parameter (HP/LP always filter) or its gain is non-zero. Mirrors the native unity
     * rule at cpp/eq_processor.cpp:326-329: a band is
     * identity iff disabled, or gain 0 on a peak or shelf; HP/LP are never identity.
     */
    fun altersSignal(): Boolean = enabled && (type.ignoresGain || gainDb != 0f)
}

/**
 * Biquad filter types. Each produces different coefficient sets
 * from the Audio EQ Cookbook (Robert Bristow-Johnson).
 */
enum class FilterType(
    /** True when the filter does not use the gain parameter (high-pass, low-pass). */
    val ignoresGain: Boolean = false,
) {
    /** Peaking EQ — boosts/cuts at center frequency with given Q. */
    PEAK,
    /** Low shelf — boosts/cuts below the transition frequency. */
    LOW_SHELF,
    /** High shelf — boosts/cuts above the transition frequency. */
    HIGH_SHELF,
    /** High-pass — attenuates below cutoff frequency. Gain parameter ignored. */
    HIGH_PASS(ignoresGain = true),
    /** Low-pass — attenuates above cutoff frequency. Gain parameter ignored. */
    LOW_PASS(ignoresGain = true),
}
