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

// MIRROR: copied from audio/transform/DownmixCoefficients.kt per charter.H1.
// Diff on DSP/transport changes.
package com.voxmachinaaudio.player.heretical.transform

/**
 * Named downmix coefficient sets for supported channel layouts.
 *
 * All coefficients are explicit, traceable to the declared layout handling,
 * and derived from ITU-R BS.775 recommendations.
 *
 * No psychoacoustics. No dynamic normalization. No loudness compensation.
 * Pure per-frame matrixing with named constants.
 *
 * ## LFE handling
 *
 * LFE is **explicitly dropped** in all layouts that contain it.
 * This is a conservative choice: casual LFE mixing risks low-frequency
 * overload without proper bass management.
 *
 * ## Gain safety
 *
 * The chosen coefficients (1/√2 ≈ 0.707) keep typical sums within
 * safe range for most content. Post-mix clamping to [-1.0, 1.0] is
 * still required as a guardrail — see [MultichannelToStereoPcmSource].
 */
object DownmixCoefficients {

    /**
     * Center channel attenuation: 1/√2 ≈ 0.7071068.
     * ITU-R BS.775 standard center-to-stereo coefficient.
     */
    const val CENTER_ATTEN: Float = 0.7071068f

    /**
     * Surround channel attenuation: 1/√2 ≈ 0.7071068.
     * ITU-R BS.775 standard surround-to-stereo coefficient.
     */
    const val SURROUND_ATTEN: Float = 0.7071068f

    // ---- 3.0 (L, R, C) → Stereo ----
    //
    // Channel indices: 0=L, 1=R, 2=C
    //
    //   L_out = L + CENTER_ATTEN * C
    //   R_out = R + CENTER_ATTEN * C

    /** Index of Left channel in 3.0 layout. */
    const val THREE_ZERO_L: Int = 0
    /** Index of Right channel in 3.0 layout. */
    const val THREE_ZERO_R: Int = 1
    /** Index of Center channel in 3.0 layout. */
    const val THREE_ZERO_C: Int = 2

    // ---- 5.1 (L, R, C, LFE, LS, RS) → Stereo ----
    //
    // Channel indices: 0=L, 1=R, 2=C, 3=LFE, 4=LS, 5=RS
    //
    //   L_out = L + CENTER_ATTEN * C + SURROUND_ATTEN * LS
    //   R_out = R + CENTER_ATTEN * C + SURROUND_ATTEN * RS
    //   LFE (index 3) is explicitly dropped.

    /** Index of Left channel in 5.1 layout. */
    const val FIVE_ONE_L: Int = 0
    /** Index of Right channel in 5.1 layout. */
    const val FIVE_ONE_R: Int = 1
    /** Index of Center channel in 5.1 layout. */
    const val FIVE_ONE_C: Int = 2
    /** Index of LFE channel in 5.1 layout. Explicitly dropped during downmix. */
    const val FIVE_ONE_LFE: Int = 3
    /** Index of Left Surround channel in 5.1 layout. */
    const val FIVE_ONE_LS: Int = 4
    /** Index of Right Surround channel in 5.1 layout. */
    const val FIVE_ONE_RS: Int = 5
}
