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

package com.voxmachinaaudio.player.audio.hvc

/**
 * Clamped volume range derived from the raw {wMIN, wMAX, wRES} triplet returned by a
 * UAC2 GET RANGE or UAC1 GET_MIN/GET_MAX/GET_RES sequence.
 *
 * All values are in dB (floating-point), converted from the Q7.8 LE encoding
 * (1 unit = 1/256 dB) via [fromQ78Word].
 *
 * **Silence-sentinel clamp (Linux-aligned):** when the raw wMIN is the silence sentinel
 * (`0x8000` as an unsigned 16-bit value, i.e. `Int16 -32768`), the spec allows a usable
 * range above it. The usable slider floor is clamped to `wMIN + wRES` — the sentinel
 * position itself is excluded. Only when `wMAX <= wMIN + wRES` (no usable positions above
 * silence) is the range considered degenerate.
 *
 * The [usableMinDb] / [maxDb] bounds define the slider range safe for [SET_CUR].
 * [resDb] is the native step size exposed on the fine-resolution slider.
 */
public data class HvcVolumeRange(
    /** Usable minimum in dB — sentinel excluded (clamp applied when wMIN == 0x8000). */
    val usableMinDb: Float,
    /** Maximum in dB (raw wMAX converted). */
    val maxDb: Float,
    /** Step resolution in dB (raw wRES / 256). */
    val resDb: Float,
) {
    public companion object {

        /** The silence sentinel value as a signed Int16 (= -32768 = 0x8000). */
        public const val SILENCE_SENTINEL: Int = -32768  // 0x8000 as Int16

        /**
         * Convert a Q7.8 two-byte LE word (read as signed Int16) to dB.
         * Spec: 1 unit = 1/256 dB. 0x0000 = 0 dB. 0xFF00 = -1 dB. 0x0100 = +1 dB.
         */
        public fun fromQ78Word(word16: Int): Float = word16.toShort().toFloat() / 256.0f

        /**
         * Attempt to build a valid [HvcVolumeRange] from raw Q7.8 words.
         *
         * Applies the rejection set and silence-sentinel clamp before constructing.
         * Returns null when the range is degenerate (routes to [HvcCapability.HVC_DEGENERATE]).
         *
         * Rejection set (both classes):
         * - wMIN > wMAX (inverted)
         * - wRES == 0
         * - wMIN == wMAX (zero-span)
         * - wMIN == SILENCE_SENTINEL && wMAX <= wMIN + wRES (no usable range above silence)
         * - non-sentinel span < wRES (fewer than two usable positions — a range narrower
         *   than its own step)
         *
         * @param rawMin  wMIN as signed Int16 (read from LE bytes as (byte1 or (byte2 shl 8)).toShort())
         * @param rawMax  wMAX as signed Int16
         * @param rawRes  wRES as signed Int16 (unsigned in practice; use & 0xFFFF if needed)
         */
        public fun fromRaw(rawMin: Int, rawMax: Int, rawRes: Int): HvcVolumeRange? {
            // wRES is always non-negative in practice; sign-extend from Int16 then check
            val minS = rawMin.toShort().toInt()
            val maxS = rawMax.toShort().toInt()
            val resS = rawRes.toShort().toInt()

            // Reject degenerate RES
            if (resS <= 0) return null
            // Reject inverted or zero-span range
            if (minS > maxS) return null
            if (minS == maxS) return null

            // Silence-sentinel clamp: wMIN == 0x8000
            val effectiveMin = if (minS == SILENCE_SENTINEL) {
                // Clamp floor to minS + resS; reject if no usable positions above sentinel.
                // Spec: reject when wMAX <= wMIN + wRES (i.e. maxS <= clampedMin).
                // The sentinel itself is not a usable slider position; the first usable
                // position is wMIN + wRES. Only accept when wMAX > wMIN + wRES (strictly).
                val clampedMin = minS + resS
                if (maxS <= clampedMin) return null  // wMAX <= wMIN + wRES → no usable range
                clampedMin
            } else {
                // Reject a range narrower than its own step (span < wRES): fewer than two
                // usable grid positions means a volume control that cannot change volume.
                // This mirrors the sentinel branch's "no usable range above the floor"
                // rejection above — the two thresholds differ correctly because the
                // sentinel floor is already clamped up by one wRES (the sentinel position
                // is excluded), whereas here the raw wMIN is itself the first usable
                // position, so one full wRES step to wMAX is required.
                if (maxS - minS < resS) return null
                minS
            }

            return HvcVolumeRange(
                usableMinDb = fromQ78Word(effectiveMin),
                maxDb       = fromQ78Word(maxS),
                resDb       = fromQ78Word(resS),
            )
        }
    }
}
