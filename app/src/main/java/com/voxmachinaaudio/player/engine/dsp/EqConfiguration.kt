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
 * Complete EQ configuration: mode, band list, global enable, preamp, and headroom.
 *
 * Persisted to DataStore. Restored on app start. Applied at session assembly.
 * Inter-session state (Law T4). Mid-session changes use coefficient smoothing.
 *
 * preampDb and userHeadroomDb fold into EqProcessor's
 * pre-gain chain alongside auto-attenuation. When EQ is active, EqProcessor owns
 * all pre-EQ gain — HeadroomApplier is bypassed to prevent double-attenuation.
 * The one scoped exception: the tempered stage's per-track `H_t` (its own lift's room, never above the file's own peak) is not pre-EQ gain in this sense and is not counted (architecture.md arch.DSP.1(d)).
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
         *
         * Used in [isFlat] comparison and as the non-EQ float path's safety-net value.
         */
        const val DEFAULT_HEADROOM_DB = -4.0f
    }

    /**
     * True if EQ is effectively a no-op — processor need not be instantiated.
     *
     * A config is flat when disabled, OR when no band alters the signal
     * ([BiquadBand.altersSignal]: a disabled band, or a PEAK/shelf at 0 dB, is inert;
     * an enabled HIGH_PASS/LOW_PASS band always filters, whatever its stored gain) AND
     * preamp is 0 AND headroom is at default. A config with zero bands but
     * non-zero preamp or non-default headroom is NOT flat — it applies gain
     * staging that requires EqProcessor instantiation.
     *
     * [isFlat] gates `EqProcessor` construction at
     * the processor gate in `SessionCreationDispatcher` (avoid allocating an identity
     * biquad cascade — a tuning optimization). DSD route decisions gate on
     * [enabled] alone at the `eqNeedsFloat` route decision in `SessionCreationDispatcher` per the "mere
     * instantiation = DSP" doctrine — [isFlat] does NOT govern transport-class
     * selection. Master-on alone is the contamination-introducing
     * declaration; band content is a tuning detail with no doctrinal weight.
     */
    fun isFlat(): Boolean = !enabled || (
        bands.none { it.altersSignal() }
            && preampDb == 0f
            // Safe: userHeadroomDb is a stored literal loaded from DataStore,
            // never computed via arithmetic. If this ever becomes a computed
            // value, switch to epsilon comparison.
            && userHeadroomDb == DEFAULT_HEADROOM_DB
    )
}

/**
 * EQ operating mode. Graphic and Parametric share the same [EqProcessor] class
 * but differ in two ways:
 * - **UI-side**: how the band list is generated (graphic = fixed centers, gain-only;
 *   parametric = full per-band frequency/gain/Q/type).
 * - **Engine-side**: how the native engine renders audio.
 *   Graphic mode renders via FIR convolution synthesized from the band table
 *   (linear-in-dB-on-log-Hz interpolation → min-phase via real-cepstrum). Parametric
 *   mode renders via a biquad cascade. Both engines coexist inside one native handle;
 *   nativeConfigure routes between them via this mode.
 */
enum class EqMode {
    /** Fixed frequencies, gain-only adjustment, Q computed from band spacing. */
    GRAPHIC,
    /** Full control: frequency, gain, Q, and filter type per band. */
    PARAMETRIC,
}
