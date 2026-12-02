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

import com.voxmachinaaudio.player.audio.diagnostics.ReplayGainTags
import kotlin.math.pow

/**
 * Pure scalar computation for ReplayGain normalisation.
 *
 * Boost support (attenuation-only clamp removed).
 *
 * Classic ReplayGain tags (`REPLAYGAIN_TRACK_GAIN`) target −18 LUFS. Opus
 * `output_gain` (applied automatically by FFmpeg) targets −23 LUFS (EBU R128).
 * [CLASSIC_RG_TO_R128_OFFSET_DB] bridges these references so all sources land
 * at −23 LUFS in mixed playlists.
 *
 * **Peak-required boost doctrine.** The engine never
 * distorts the signal through its own gain path. Clip safety is enforced at two
 * layers:
 *
 * 1. **Kotlin peak gate** (this function): when a gain tag would boost
 *    (`linear > 1.0f`), the scalar is bounded by the peak tag:
 *    - Valid peak (non-null, > 0, finite): capped at `1.0f / peakLinear` so no
 *      sample can cross 0 dBFS under an honestly-tagged file.
 *    - No valid peak (null, ≤ 0, or non-finite): boost is **refused** — the
 *      scalar is clamped to `1.0f`. Without a peak to bound the sample amplitude
 *      post-multiply, the engine has no honest way to guarantee clip-free output,
 *      so it declines to boost rather than distort. Attenuation (`linear ≤ 1.0f`)
 *      is unaffected: peakless tracks still get their downward normalisation.
 * 2. **Native saturating clamp** (`usb_iso_transport.cpp::ApplyGain`): a
 *    backstop for dishonestly-tagged files where the declared peak is lower than
 *    the actual peak. For the integer output formats (S16_LE, S24_3LE, S32_LE),
 *    any sample that exceeds the target format's numeric range after multiply is
 *    saturated. This is last-resort integer-overflow protection, not a waveform
 *    safety net — saturation is hard clipping. Under honest tagging, layer 1
 *    ensures layer 2 never fires.
 *
 * **Opus exemption:** FFmpeg applies `output_gain` from the Opus ID header
 * automatically (RFC 7845 normative). Reading and applying RG tags on top of
 * that would double-attenuate. `isOpus = true` causes an unconditional 1.0f
 * return; the primary guard is `tags == null` (native C++ emits NaN → null
 * Kotlin-side for Opus).
 */
object ReplayGainScalar {

    /**
     * Constant applied before dB→linear conversion to shift the classic RG
     * reference (−18 LUFS) to the EBU R128 target (−23 LUFS).
     *
     * Value: −5.0 dB (23 − 18 = 5; applied as subtraction → negative constant).
     */
    const val CLASSIC_RG_TO_R128_OFFSET_DB = -5.0f

    /**
     * Compute the linear ReplayGain scalar for the current track.
     *
     * @param enabled Whether ReplayGain is enabled. False → 1.0f (no-op).
     * @param mode    [ReplayGainMode.TRACK] or [ReplayGainMode.ALBUM].
     * @param tags    Nullable tags probed at session creation. Null → 1.0f (no-op).
     * @param isOpus  True when the source is an Opus file. FFmpeg has already applied
     *                `output_gain`; applying RG tags again would double-attenuate.
     *                The native bridge gates this at the C++ level (NaN sentinel →
     *                null tags); this flag is a belt-and-suspenders guard.
     *
     * @return Linear scalar in (0, ∞). Peak ceiling caps boost for honestly-tagged
     *         files; native saturating clamp in [ApplyGain] is the safety net.
     */
    fun compute(
        enabled: Boolean,
        mode: ReplayGainMode,
        tags: ReplayGainTags?,
        isOpus: Boolean,
    ): Float {
        if (!enabled || isOpus || tags == null) return 1.0f

        // Select gain and peak based on mode, with album→track fallback.
        val gainDb: Float?
        val peakLinear: Float?
        when (mode) {
            ReplayGainMode.TRACK -> {
                gainDb = tags.trackGainDb
                peakLinear = tags.trackPeakLinear
            }
            ReplayGainMode.ALBUM -> {
                if (tags.albumGainDb != null) {
                    gainDb = tags.albumGainDb
                    // Album gain present but album peak absent → fall back to track peak.
                    peakLinear = tags.albumPeakLinear ?: tags.trackPeakLinear
                } else {
                    // Album gain absent → full track fallback (not mixed).
                    gainDb = tags.trackGainDb
                    peakLinear = tags.trackPeakLinear
                }
            }
        }

        // No gain tag → unity (the only correct unity case).
        if (gainDb == null) return 1.0f

        // Shift classic −18 LUFS reference to −23 LUFS (EBU R128).
        val adjustedDb = gainDb + CLASSIC_RG_TO_R128_OFFSET_DB

        // dB → linear.
        var linear = 10f.pow(adjustedDb / 20f)

        // Peak gate — peak-required boost doctrine. See KDoc layer 1.
        //   Boost (linear > 1.0f):
        //     - Valid peak (non-null, > 0, finite) → cap at 1.0f / peakLinear.
        //     - No valid peak → refuse boost (clamp to 1.0f). The engine does not
        //       boost without a peak to bound it; distortion on its own gain path
        //       is not acceptable.
        //   Attenuation (linear ≤ 1.0f): unaffected.
        if (linear > 1.0f) {
            linear = if (peakLinear != null && peakLinear > 0f && peakLinear.isFinite()) {
                minOf(linear, 1.0f / peakLinear)
            } else {
                1.0f
            }
        }

        // Terminal sanity: guarantee a finite scalar reaches GainController. The native
        // parser rejects non-finite strtof results and the ceiling guard catches
        // +Infinity when a peak is present, but a pathological `trackGainDb = +Infinity`
        // with no peak tag would otherwise propagate (10^(+Inf/20) = +Infinity). Fall
        // back to unity rather than poison the native gain atomics with a non-finite.
        if (!linear.isFinite()) return 1.0f

        return linear
    }
}
