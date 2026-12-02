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

package com.voxmachinaaudio.player.audio.transform

/**
 * Named downmix coefficient sets for supported channel layouts.
 *
 * All coefficients are explicit, traceable to the declared layout handling,
 * and derived from ITU-R BS.775 recommendations (the 1/√2 centre and surround ratios).
 * BS.775 itself prescribes no normalising gain; the per-layout [THREE_ZERO_NORM_GAIN] and
 * [FIVE_ONE_NORM_GAIN] below are this Engine's own fixed scale, applied only on request.
 *
 * No psychoacoustics. No dynamic normalization. No loudness compensation: the NORM gains below are a
 * fixed attenuation chosen so the worst-case sum cannot exceed full scale, not a level match to the
 * source. Pure per-frame matrixing with named constants.
 *
 * ## LFE handling
 *
 * LFE is **explicitly dropped** in all layouts that contain it.
 * This is a conservative choice: casual LFE mixing risks low-frequency
 * overload without proper bass management. Revisit
 * if LFE integration with defined attenuation is needed.
 *
 * ## Gain safety
 *
 * The chosen coefficients (1/√2 ≈ 0.707) keep typical sums within
 * safe range for most content, but full-scale inputs can sum above 1.0. Post-mix clamping to
 * [-1.0, 1.0] is therefore the default guardrail — see [MultichannelToStereoPcmSource]. Under
 * Wide the source is built with `fixedNormalize`, applying the fixed per-layout NORM gain so the
 * worst case never reaches the guard.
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

    /**
     * Fixed per-layout scale for 3.0 on top of the BS.775 ratios: 1 / (1 + 1/√2) ≈ 0.58578644.
     * The worst-case sum of full-scale inputs (L + CENTER_ATTEN * C) is then <= 1.0. A constant,
     * not a dynamic normalization: it never reads the signal. The literal is the float at or below
     * 1/(1+1/sqrt2), chosen so the float32 worst-case product never exceeds 1.0f: the nearest float
     * (0.58578646f) rounds `(1.0f + CENTER_ATTEN) * gain` to 1.0000001f; this one gives 0.99999994f for both signs.
     */
    const val THREE_ZERO_NORM_GAIN: Float = 0.5857864f

    /**
     * Fixed per-layout scale for 5.1 on top of the BS.775 ratios: 1 / (1 + 2/√2) ≈ 0.41421356.
     * The worst-case sum of full-scale inputs (L + CENTER_ATTEN * C + SURROUND_ATTEN * LS) is then
     * <= 1.0. A constant, not a dynamic normalization: it never reads the signal. Checked in the matrix's own
     * float32 evaluation order (`l + CENTER_ATTEN * c + SURROUND_ATTEN * ls`, then the gain): full-scale inputs of
     * either sign give exactly 1.0f, never above.
     */
    const val FIVE_ONE_NORM_GAIN: Float = 0.41421356f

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
