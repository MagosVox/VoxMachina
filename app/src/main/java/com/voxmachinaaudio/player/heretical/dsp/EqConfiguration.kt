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

// MIRROR: copied from engine/dsp/EqConfiguration.kt per charter.H1.
// Diff on DSP/transport changes.
package com.voxmachinaaudio.player.heretical.dsp

/**
 * Heretical copy of engine/dsp/EqConfiguration.kt — DSP logic byte-faithful. See the origin for
 * architecture rationale. Heretical deltas: no bit-perfect path; no engine hot-swap /
 * transport-cycle integration.
 *
 * Complete EQ configuration: mode, band list, global enable, preamp, and headroom.
 *
 * Persisted to DataStore. Restored on app start. Applied at session assembly.
 * Inter-session state (Law T4). Mid-session changes use coefficient smoothing.
 *
 * preampDb and userHeadroomDb fold into EqProcessor's
 * pre-gain chain alongside auto-attenuation. When EQ is active, EqProcessor owns
 * all pre-EQ gain — HeadroomApplier is bypassed to prevent double-attenuation.
 */
data class EqConfiguration(
    val mode: EqMode,
    val bands: List<BiquadBand>,
    val enabled: Boolean,
    /** User pre-EQ gain. ±12 dB. Default 0 (no boost/cut). */
    val preampDb: Float = 0f,
    /** User headroom policy. 0 to -12 dB. Default -4 dB (safe margin). */
    val userHeadroomDb: Float = DEFAULT_HEADROOM_DB,
) {
    companion object {
        /**
         * Default headroom in dB. Applied as safety margin against intersample peaks
         * and EQ boost overshoot.
         */
        const val DEFAULT_HEADROOM_DB = -4.0f
    }

    /**
     * True if EQ is effectively a no-op — processor need not be instantiated.
     * No band alters the signal ([BiquadBand.altersSignal]); HP/LP bands always do.
     */
    fun isFlat(): Boolean = !enabled || (
        bands.none { it.altersSignal() }
            && preampDb == 0f
            && userHeadroomDb == DEFAULT_HEADROOM_DB
    )
}

/**
 * EQ operating mode. Graphic and Parametric share the same [EqProcessor] class
 * but differ in how the band list is generated and how the native engine renders audio.
 */
enum class EqMode {
    /** Fixed frequencies, gain-only adjustment, Q computed from band spacing. */
    GRAPHIC,
    /** Full control: frequency, gain, Q, and filter type per band. */
    PARAMETRIC,
}
