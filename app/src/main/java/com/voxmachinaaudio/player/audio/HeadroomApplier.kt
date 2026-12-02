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

package com.voxmachinaaudio.player.audio

/**
 * Float-domain headroom attenuation (-2 dB) with a clamp to [-1f, 1f], for non-EQ float sessions.
 *
 * Called by [com.voxmachinaaudio.player.engine.session.FloatPayloadAssembler] on the steady-state
 * path (gain at [STABLE_HEADROOM_LINEAR]) between `readInterleaved()` and `pack()`. It is NOT the only
 * conditioning point and NOT the only clip boundary: the EQ owns its own preamp when active, the ramped
 * gain path (a 20 ms interpolation between 1.0f and [STABLE_HEADROOM_LINEAR]) applies no clamp, the
 * convolver and DSP stages follow, and `PcmPacker` and the native volume control hold integer clamps of
 * their own.
 *
 * The clamp here is a **FORCER** (it changes the output when it fires). The count it returns is a
 * **DETECTOR** (reads what the FORCER did; no clamp depends on it); it feeds the per-session
 * [com.voxmachinaaudio.player.common.SessionClipLedger], whose KDoc holds the one count definition.
 * A nonzero count is a confession, not a tier: it does not move `LOSSLESS_PROCESSING`.
 *
 * ## Ownership doctrine
 *
 * | Session path         | Headroom owner    | Notes                                          |
 * |----------------------|-------------------|------------------------------------------------|
 * | BIT_PERFECT          | None              | Signal passes unmodified.                      |
 * | Float, EQ active     | EqProcessor       | Owns preamp + userHeadroom + autoAttenuation.  |
 * | Float, EQ off        | HeadroomApplier   | Doctrinal −2 dB. Defines LOSSLESS_PROCESSING. |
 * | Integer passthrough  | None              | Bytes flow untouched.                          |
 * | DSD Native / DoP     | None              | DSD transport, no float domain.                |
 */
object HeadroomApplier {


    /** Ramp duration in milliseconds for clickless HeadroomApplier gain transitions.
     *  Used by [com.voxmachinaaudio.player.engine.session.FloatPayloadAssembler]
     *  when EQ is hot-enabled or hot-disabled mid-session to interpolate between
     *  1.0f (EQ owns gain) and [STABLE_HEADROOM_LINEAR] (safety-net) over this window. */
    const val RAMP_LENGTH_MS = 20

    /** Doctrinal headroom in dB. Defines the LOSSLESS_PROCESSING fidelity tier.
     *  This is NOT user-configurable — it is the engine's safety-net attenuation
     *  for non-EQ float sessions. When EQ is active, EqProcessor owns all gain. */
    const val STABLE_HEADROOM_DB = -2.0f

    /** Doctrinal linear gain factor: 10^(-2/20) = 0.7943282f */
    const val STABLE_HEADROOM_LINEAR = 0.7943282f

    /**
     * Apply Stable-mode headroom: attenuate by [STABLE_HEADROOM_LINEAR]
     * and clamp to [-1f, 1f] in-place.
     *
     * Count semantics: a sample counts when its attenuated value lay outside [-1f, 1f] (the clamp arm was
     * taken). With an attenuation below unity this requires an input beyond about +/-1.259f.
     *
     * @param samples Interleaved float PCM buffer.
     * @param sampleCount Number of valid samples in [samples] to process.
     *   Must be <= samples.size.
     * @return The number of samples this call clamped (DETECTOR; the output is identical with or without it).
     */
    fun applyInPlace(samples: FloatArray, sampleCount: Int): Int {
        var clamped = 0
        for (i in 0 until sampleCount) {
            val scaled = samples[i] * STABLE_HEADROOM_LINEAR
            if (scaled > 1.0f || scaled < -1.0f) clamped++
            samples[i] = scaled.coerceIn(-1.0f, 1.0f)
        }
        return clamped
    }
}
