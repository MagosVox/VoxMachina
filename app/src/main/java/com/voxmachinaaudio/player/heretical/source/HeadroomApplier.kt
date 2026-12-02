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

// MIRROR: copied from audio/HeadroomApplier.kt per charter.H1.
// Diff on DSP/transport changes.
package com.voxmachinaaudio.player.heretical.source

/**
 * RETIRED: NOT WIRED ON THE HERETICAL PATH.
 *
 * This is the retired default −2 dB headroom for non-EQ float sessions: the
 * heretical/penitent path applies NO default level. The Engine plays the phone's own output
 * through Android and hands the bits off; level — volume, headroom, clip behaviour — is the
 * phone's domain, not the Engine's. **Do NOT re-wire this into the heretical chain.** A float
 * passthrough is genuinely untouched (no resample/repack/DSP), matching
 * the integer passthrough — channel conform, when present, is disclosed separately, outside this
 * claim. (When EQ is active,
 * EqProcessor owns its own preamp/userHeadroom/auto-attenuation — that is user DSP, unrelated.)
 *
 * It has NO live caller or live code reference on the heretical path.
 * The object is retained for now only to avoid a cascading edit to the KDoc/diagnostics prose that
 * still names it; it is a candidate for full deletion in a later cleanup. (Note: the bit-perfect card's
 * `HeadroomApplier.STABLE_HEADROOM_DB` reference is the SEPARATE `audio/HeadroomApplier.kt`, not this
 * one — that class is unaffected.)
 */
object HeadroomApplier {

    /** Ramp duration in milliseconds for clickless HeadroomApplier gain transitions. */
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
     * This is the pipeline's signal conditioning stage. After this call,
     * every sample is guaranteed within [-1f, 1f].
     *
     * @param samples Interleaved float PCM buffer.
     * @param sampleCount Number of valid samples in [samples] to process.
     *   Must be <= samples.size.
     */
    fun applyInPlace(samples: FloatArray, sampleCount: Int) {
        for (i in 0 until sampleCount) {
            val scaled = samples[i] * STABLE_HEADROOM_LINEAR
            samples[i] = scaled.coerceIn(-1.0f, 1.0f)
        }
    }
}
