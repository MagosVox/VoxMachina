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

// Native-DSD capability probe (no whitelist).
// Zero engine.* or audio.* imports (charter.H1). Uses android.media.* only.
package com.voxmachinaaudio.player.heretical.session

import android.media.AudioFormat
import android.media.AudioTrack
import android.util.Log

/**
 * Generalized, device-agnostic capability probe for native DSD over `AudioFormat.ENCODING_DSD`.
 *
 * This is the whole eligibility mechanism for "can this device take a native DSD AudioTrack at
 * this rate" — a runtime capability query, NOT a device table (I-NO-WHITELIST). We ASK the
 * platform; we never consult a VID/PID quirk list.
 *
 * ## `ENCODING_DSD` is resolved by reflection
 *
 * `AudioFormat.ENCODING_DSD` (value 31 on current AOSP) is not part of the public SDK surface and
 * has long been hidden, so referencing it directly will not compile portably. We resolve it by
 * name at runtime, reading whatever integer the running framework defines under that name.
 *
 * **Value-drift caveat:** the constant's integer value is NOT normatively fixed by Android. If a
 * vendor ROM ever baked a different value under the same name, the probe would still "pass" but the
 * `AudioTrack` would carry a semantically wrong format word — undetectable here (the symptom would
 * be field-audible hiss, recoverable via the opt-in toggle / escape-hatch). Do NOT normalize
 * the reflected value as authoritative.
 *
 * ## The probe is the gate; open() is the confirmation
 *
 * A positive [Result.supported] means the platform reports it can build a DSD output at the
 * requested rate. Actual delivery is confirmed at `AudioTrack.build()`/play time (the sink's
 * `open()` wraps that in a try/catch — `setEncoding(ENCODING_DSD)` surfaces failure at `build()`,
 * not at the builder call). This mirrors the "witness at play, not augury at the picker" discipline.
 */
internal object HereticalNativeDsdProbe {

    private const val TAG = "NativeDsdProbe"

    @Volatile private var resolved = false
    @Volatile private var cachedEncodingDsd: Int? = null

    /**
     * The reflected `AudioFormat.ENCODING_DSD` constant, or null if this framework does not
     * define it (the dominant case on plain phones → native DSD is structurally unavailable →
     * the caller decimates). Memoized; the reflection runs at most once.
     */
    fun encodingDsdConstant(): Int? {
        if (resolved) return cachedEncodingDsd
        synchronized(this) {
            if (resolved) return cachedEncodingDsd
            cachedEncodingDsd = try {
                AudioFormat::class.java.getField("ENCODING_DSD").getInt(null)
            } catch (t: Throwable) {
                // NoSuchFieldException (absent) / SecurityException (restricted) → unavailable.
                Log.i(TAG, "ENCODING_DSD not resolvable: ${t.javaClass.simpleName}")
                null
            }
            resolved = true
            return cachedEncodingDsd
        }
    }

    /**
     * @param supported True iff `getMinBufferSize` returned a positive size for ENCODING_DSD at
     *   the requested rate.
     * @param minBufferBytes The realized minimum buffer size in bytes (carried so the sink's
     *   `open()` never re-calls the unguarded `getMinBufferSize`, which throws for DSD). The sink
     *   applies its own headroom multiplier to this.
     * @param encodingDsd The reflected `ENCODING_DSD` constant, or **null** when unsupported.
     *   Null (not 0) because `AudioFormat.ENCODING_DEFAULT == 0` — a caller that reads this field
     *   without checking [supported] would otherwise receive a valid-looking platform constant.
     *   On the success path this carries exactly the value the running framework defines under the
     *   name `ENCODING_DSD`.
     */
    data class Result(val supported: Boolean, val minBufferBytes: Int, val encodingDsd: Int?)

    private val UNSUPPORTED = Result(supported = false, minBufferBytes = 0, encodingDsd = null)

    /**
     * Probe whether this device accepts a native DSD `AudioTrack` at [bitClockHz].
     *
     * @param bitClockHz The DSD bit-clock (e.g. 2,822,400 for DSD64) — the value the AudioTrack is
     *   constructed at. Derived from `DsdRate.bitRateHz` (all DSD rates fit in Int).
     * @param channelCount Source channel count (stereo expected; mono mask handled defensively).
     * @return [Result] — `supported=false` on any failure path (constant absent, reflection/HAL
     *   throw, or a non-positive `getMinBufferSize` including the ERROR/-2 sentinels). Strict `> 0`.
     */
    fun probe(bitClockHz: Int, channelCount: Int = 2): Result {
        val enc = encodingDsdConstant() ?: return UNSUPPORTED
        val channelMask =
            if (channelCount == 1) AudioFormat.CHANNEL_OUT_MONO else AudioFormat.CHANNEL_OUT_STEREO
        val min = try {
            AudioTrack.getMinBufferSize(bitClockHz, channelMask, enc)
        } catch (t: Throwable) {
            Log.i(TAG, "getMinBufferSize(ENCODING_DSD) threw: ${t.javaClass.simpleName}")
            return UNSUPPORTED
        }
        // Strict > 0: AudioTrack.ERROR (-1) and ERROR_BAD_VALUE (-2) are non-positive → unsupported.
        return if (min > 0) Result(supported = true, minBufferBytes = min, encodingDsd = enc) else UNSUPPORTED
    }
}
