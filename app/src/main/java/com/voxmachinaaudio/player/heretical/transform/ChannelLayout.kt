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

// MIRROR: copied from audio/transform/ChannelLayout.kt per charter.H1.
// Diff on DSP/transport changes.
package com.voxmachinaaudio.player.heretical.transform

/**
 * Explicitly declared channel layouts with known channel semantics.
 *
 * The engine does not treat raw channel count as sufficient information
 * for multichannel operations. Each layout names the expected channel
 * arrangement and count, enabling lawful coefficient-based downmix.
 *
 * ## Layout truth
 *
 * The decode path does not expose channel layout or channel mask
 * metadata. [inferFromChannelCount] provides assumed layouts
 * for known channel counts using Android's standard channel ordering.
 * Unknown channel counts yield `null`, which policy treats as rejection.
 *
 * This assumption is narrow and documented — the engine never implies
 * broader certainty than it possesses.
 */
enum class ChannelLayout(val channelCount: Int, val label: String) {

    /** Single channel. Handled by mono duplication, not downmix. */
    MONO(1, "Mono"),

    /** Left, Right. Direct admission path, not a downmix target. */
    STEREO(2, "Stereo"),

    /**
     * 3.0 front stage: Left, Right, Center.
     * Channel indices: 0=L, 1=R, 2=C.
     */
    THREE_POINT_ZERO(3, "3.0 (L, R, C)"),

    /**
     * 5.1 surround: Left, Right, Center, LFE, Left Surround, Right Surround.
     * Channel indices: 0=L, 1=R, 2=C, 3=LFE, 4=LS, 5=RS.
     *
     * **Assumed in Android standard (WAVEX) order for every source EXCEPT a DSDIFF
     * file whose CHNL chunk declares an order the Engine resolves to a canonical
     * `{layout, permutation}`**. In
     * that one case `DsdStreamInfo.declaredChannelOrder` carries the WITNESSED
     * order, and `DsdToPcmSource`'s output is permuted into this canonical order
     * before reaching the downmix — so the indices below are no longer a blind
     * assumption for that cohort, they are the post-reorder truth. Every other
     * source (DSF, WavPack-DSD, a DFF with no witnessed CHNL order) still reaches
     * this layout via the count-only inference. LFE is explicitly dropped
     * during downmix — see [DownmixCoefficients].
     */
    FIVE_POINT_ONE(6, "5.1 (L, R, C, LFE, LS, RS)");

    companion object {
        /**
         * Infer a layout from raw channel count.
         *
         * Returns the assumed layout for known counts, or `null` if the
         * channel count does not correspond to any declared layout.
         * A `null` result means the engine cannot reason about this
         * source's channel arrangement and policy should reject it.
         */
        fun inferFromChannelCount(count: Int): ChannelLayout? =
            entries.firstOrNull { it.channelCount == count }
    }
}
