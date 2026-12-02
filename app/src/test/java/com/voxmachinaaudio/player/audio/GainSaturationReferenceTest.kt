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

import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * JVM reference implementation of integer-domain gain multiplication.
 *
 * Living Gain: native C++ `ApplyGain()` must produce identical results.
 * This test pins the saturation, sign-extension, and unity-bypass behavior
 * that the C++ implementation must match. Charter §VII: core logic JVM-testable.
 */
class GainSaturationReferenceTest {

    // ---- S16_LE (2 bytes/sample) ----

    @Test
    fun `S16 unity gain -- no change`() {
        assertEquals(0, applyGainS16(0, 1.0f))
        assertEquals(32767, applyGainS16(32767, 1.0f))
        assertEquals(-32768, applyGainS16(-32768, 1.0f))
        assertEquals(1000, applyGainS16(1000, 1.0f))
    }

    @Test
    fun `S16 half gain -- halved`() {
        assertEquals(500, applyGainS16(1000, 0.5f))
        assertEquals(-500, applyGainS16(-1000, 0.5f))
        assertEquals(16383, applyGainS16(32767, 0.5f))
        assertEquals(-16384, applyGainS16(-32768, 0.5f))
    }

    @Test
    fun `S16 quarter gain -- ducking`() {
        val duckGain = 10f.pow(-12f / 20f)  // -12dB ≈ 0.251
        assertEquals(251, applyGainS16(1000, duckGain))
        assertEquals(-251, applyGainS16(-1000, duckGain))
    }

    @Test
    fun `S16 zero gain -- silence`() {
        assertEquals(0, applyGainS16(32767, 0.0f))
        assertEquals(0, applyGainS16(-32768, 0.0f))
    }

    // ---- S16_LE boost — Rite of Full Measure saturation path-level proof ----

    @Test
    fun `S16 boost gain 1_5 -- in-range sample passes through scaled`() {
        // 1000 * 1.5 = 1500, well within ±32767 — no saturation fires
        assertEquals(1500, applyGainS16(1000, 1.5f))
        assertEquals(-1500, applyGainS16(-1000, 1.5f))
    }

    @Test
    fun `S16 boost gain 2_0 -- full-scale sample saturates at int16 max`() {
        // 32767 * 2.0 = 65534 → saturate to 32767 (positive clamp fires)
        assertEquals(32767, applyGainS16(32767, 2.0f))
        // -32768 * 2.0 = -65536 → saturate to -32768 (negative clamp fires)
        assertEquals(-32768, applyGainS16(-32768, 2.0f))
    }

    @Test
    fun `S16 large boost -- both bounds saturate`() {
        // 10^(+12dB / 20) ≈ 3.981 — any sample above 8225 saturates positive,
        // any below -8225 saturates negative.
        val boost = 10f.pow(12f / 20f)
        assertEquals(32767, applyGainS16(20000, boost))
        assertEquals(-32768, applyGainS16(-20000, boost))
    }

    // ---- S24_3LE (3 bytes/sample) ----

    @Test
    fun `S24 unity gain -- no change`() {
        assertEquals(0, applyGainS24(0, 1.0f))
        assertEquals(8388607, applyGainS24(8388607, 1.0f))
        assertEquals(-8388608, applyGainS24(-8388608, 1.0f))
    }

    @Test
    fun `S24 half gain -- halved`() {
        assertEquals(4194303, applyGainS24(8388607, 0.5f))
        assertEquals(-4194304, applyGainS24(-8388608, 0.5f))
    }

    @Test
    fun `S24 sign extension -- negative values`() {
        // -1 in 24-bit = 0xFFFFFF
        assertEquals(-1, applyGainS24(-1, 1.0f))
        // -100 in 24-bit
        assertEquals(-50, applyGainS24(-100, 0.5f))
    }

    @Test
    fun `S24 zero gain -- silence`() {
        assertEquals(0, applyGainS24(8388607, 0.0f))
        assertEquals(0, applyGainS24(-8388608, 0.0f))
    }

    // ---- S24_3LE boost — Rite of Full Measure saturation path-level proof ----

    @Test
    fun `S24 boost gain 2_0 -- full-scale sample saturates at int24 bounds`() {
        // 8388607 * 2.0 → saturate to 8388607; -8388608 * 2.0 → saturate to -8388608
        assertEquals(8388607, applyGainS24(8388607, 2.0f))
        assertEquals(-8388608, applyGainS24(-8388608, 2.0f))
    }

    @Test
    fun `S24 boost gain 1_5 -- mid-range sample passes through scaled`() {
        // 1000000 * 1.5 = 1500000, within ±8388607
        assertEquals(1500000, applyGainS24(1000000, 1.5f))
        assertEquals(-1500000, applyGainS24(-1000000, 1.5f))
    }

    // ---- S32_LE (4 bytes/sample) ----

    @Test
    fun `S32 unity gain -- no change`() {
        assertEquals(0, applyGainS32(0, 1.0f))
        assertEquals(2147483647, applyGainS32(2147483647, 1.0f))
        assertEquals(-2147483648, applyGainS32(-2147483648, 1.0f))
    }

    @Test
    fun `S32 half gain -- halved`() {
        assertEquals(1073741823, applyGainS32(2147483647, 0.5f))
        assertEquals(-1073741824, applyGainS32(-2147483648, 0.5f))
    }

    @Test
    fun `S32 zero gain -- silence`() {
        assertEquals(0, applyGainS32(2147483647, 0.0f))
        assertEquals(0, applyGainS32(-2147483648, 0.0f))
    }

    // ---- S32_LE boost — Rite of Full Measure saturation path-level proof ----

    @Test
    fun `S32 boost gain 2_0 -- full-scale sample saturates at int32 bounds`() {
        // Uses double intermediate: (double)INT32_MAX * 2.0 = 4294967294.0 → clamp to INT32_MAX
        assertEquals(2147483647, applyGainS32(2147483647, 2.0f))
        // (double)INT32_MIN * 2.0 = -4294967296.0 → clamp to INT32_MIN
        assertEquals(-2147483648, applyGainS32(-2147483648, 2.0f))
    }

    @Test
    fun `S32 boost gain 1_5 -- mid-range sample passes through scaled`() {
        // 1000000000 * 1.5 = 1500000000, within ±2147483647
        assertEquals(1500000000, applyGainS32(1000000000, 1.5f))
        assertEquals(-1500000000, applyGainS32(-1000000000, 1.5f))
    }

    // ---- S24_IN_32 MSB (4 bytes/sample, 24-bit MSB-justified, lower 8 bits zero) ----

    @Test
    fun `S24_IN_32_MSB unity gain -- no change`() {
        assertEquals(0, applyGainS24In32Msb(0, 1.0f))
        assertEquals(8388607 shl 8, applyGainS24In32Msb(8388607 shl 8, 1.0f))
        assertEquals(-8388608 shl 8, applyGainS24In32Msb(-8388608 shl 8, 1.0f))
    }

    @Test
    fun `S24_IN_32_MSB half gain -- halved with canonical lower bits`() {
        val input = 1000 shl 8  // 256000
        val result = applyGainS24In32Msb(input, 0.5f)
        assertEquals(500 shl 8, result)  // 128000, lower 8 bits = 0
        assertEquals(0, result and 0xFF)  // verify lower 8 bits are zero
    }

    @Test
    fun `S24_IN_32_MSB odd value -- symmetric truncation toward zero`() {
        val input = 1001 shl 8  // 256256
        val result = applyGainS24In32Msb(input, 0.5f)
        assertEquals(0, result and 0xFF)  // lower 8 bits must be zero (canonical)
        // Extract: 1001, multiply: 500.5, truncate toward zero: 500, repack: 500 << 8
        assertEquals(500 shl 8, result)
    }

    @Test
    fun `S24_IN_32_MSB negative -- symmetric truncation no DC bias`() {
        // -1 stored as -1 << 8 = -256. Gain 0.3: extract -1, multiply -0.3, truncate to 0.
        assertEquals(0, applyGainS24In32Msb(-1 shl 8, 0.3f))
        // -1000 stored as -1000 << 8. Gain 0.3: extract -1000, multiply -300.0, repack.
        assertEquals(-300 shl 8, applyGainS24In32Msb(-1000 shl 8, 0.3f))
        // Symmetric: positive 1000 at 0.3 = 300 << 8
        assertEquals(300 shl 8, applyGainS24In32Msb(1000 shl 8, 0.3f))
    }

    @Test
    fun `S24_IN_32_MSB zero gain -- silence`() {
        assertEquals(0, applyGainS24In32Msb(8388607 shl 8, 0.0f))
    }

    // ---- S24_IN_32_MSB boost — Rite of Full Measure saturation path-level proof ----

    @Test
    fun `S24_IN_32_MSB boost gain 2_0 -- full-scale sample saturates at int24 bounds then repacks`() {
        // extracted = 8388607 → * 2.0 = 16777214 → clamp to 8388607 → repack to 8388607 << 8
        assertEquals(8388607 shl 8, applyGainS24In32Msb(8388607 shl 8, 2.0f))
        // extracted = -8388608 → * 2.0 = -16777216 → clamp to -8388608 → repack to -8388608 << 8
        assertEquals(-8388608 shl 8, applyGainS24In32Msb(-8388608 shl 8, 2.0f))
    }

    // ---- S24_IN_32 LSB (4 bytes/sample, 24-bit LSB-justified, upper 8 sign extension) ----

    @Test
    fun `S24_IN_32_LSB half gain -- correct sign extension`() {
        // Positive: upper byte = 0x00
        val pos = applyGainS24In32Lsb(1000, 0.5f)
        assertEquals(500, pos)
        assertEquals(0, (pos shr 24) and 0xFF)  // upper byte = 0x00

        // Negative: upper byte = 0xFF
        val neg = applyGainS24In32Lsb(-1000, 0.5f)
        assertEquals(-500, neg)
        assertEquals(0xFF, (neg shr 24) and 0xFF)  // upper byte = 0xFF
    }

    // ---- S16_IN_S24_3LE (3 bytes/sample, 16-bit effective, shift=8) ----
    //
    // Effective domain is int16 [-32768, 32767] — NOT int24.
    // Wire layout: byte0=0x00 (zero-pad), byte1=lo8, byte2=hi8.
    // The reference function returns the packed int32 word; test asserts
    // individual wire bytes to avoid sign-extension ambiguity from the upper bits.

    @Test
    fun `S16_IN_S24_3LE unity gain -- bit-identical passthrough, byte0 zero`() {
        // Effective sample 0x1234 = 4660.
        // Wire bytes expected: [0x00, 0x34, 0x12] (LE subslot-3 layout).
        val result = applyGainS16InS24(0x1234, 1.0f)
        assertEquals(0x00, result and 0xFF)          // byte0 = zero-pad (guaranteed)
        assertEquals(0x34, (result shr 8) and 0xFF)  // byte1 = lo8 of 0x1234
        assertEquals(0x12, (result shr 16) and 0xFF) // byte2 = hi8 of 0x1234
    }

    @Test
    fun `S16_IN_S24_3LE boost negative -- saturates at int16 min not int24 min`() {
        // Effective -32000, gain 1.995×: -32000 * 1.995 = -63840 → clamp to -32768 (int16 min).
        // -32768 as int16 = 0x8000. Packed at shift=8: wire bytes [0x00, 0x00, 0x80].
        // Wrong clamp (int24 = -8388608 = 0xFF800000) would emit [0x00, 0x00, 0x80] too —
        // so we also assert byte1 is 0x00 to distinguish it from a partial-saturation error,
        // and use a non-minimal input so we can verify the positive path is unreachable.
        val result = applyGainS16InS24(-32000, 1.995f)
        assertEquals(0x00, result and 0xFF)          // byte0 always zero
        assertEquals(0x00, (result shr 8) and 0xFF)  // lo8 of clamped -32768 = 0x00
        assertEquals(0x80, (result shr 16) and 0xFF) // hi8 of clamped -32768 = 0x80
    }

    @Test
    fun `S16_IN_S24_3LE boost positive -- saturates at int16 max not int24 max`() {
        // Effective +32000, gain 1.995×: +32000 * 1.995 = +63840 → clamp to +32767 (int16 max).
        // +32767 = 0x7FFF. Packed at shift=8: wire bytes [0x00, 0xFF, 0x7F].
        // Wrong clamp (int24 max = 8388607 = 0x7FFFFF) would emit [0x00, 0xFF, 0x7F] as well —
        // use a non-maximal input so partial saturation shows a different byte2.
        val result = applyGainS16InS24(32000, 1.995f)
        assertEquals(0x00, result and 0xFF)          // byte0 always zero
        assertEquals(0xFF, (result shr 8) and 0xFF)  // lo8 of clamped +32767 = 0xFF
        assertEquals(0x7F, (result shr 16) and 0xFF) // hi8 of clamped +32767 = 0x7F
    }

    // ---- S16_IN_4BYTE_SUBSLOT (4 bytes/sample, 16-bit effective, shift=16) ----
    //
    // Effective domain is int16 [-32768, 32767] — NOT int24.
    // Wire layout: byte0=0x00, byte1=0x00 (both zero-pads), byte2=lo8, byte3=hi8.

    @Test
    fun `S16_IN_4BYTE_SUBSLOT unity gain -- bit-identical passthrough, lower 16 bits zero`() {
        // Effective sample 0x1234 = 4660 → packed = 4660 shl 16 = 0x12340000.
        // Wire bytes: [0x00, 0x00, 0x34, 0x12].
        val result = applyGainS16In4Byte(0x1234, 1.0f)
        assertEquals(0x1234 shl 16, result)
        assertEquals(0x0000, result and 0xFFFF)              // lower 16 bits = zero
        assertEquals(0x34, (result shr 16) and 0xFF)         // byte2 = lo8
        assertEquals(0x12, (result ushr 24) and 0xFF)        // byte3 = hi8 (ushr avoids sign ambiguity)
    }

    @Test
    fun `S16_IN_4BYTE_SUBSLOT boost negative -- saturates at int16 min not int24 min`() {
        // Effective -32000, gain 1.995×: → clamp to -32768 (int16 min = 0x8000).
        // Packed at shift=16: 0x80000000 = Int.MIN_VALUE.
        // Wire bytes: [0x00, 0x00, 0x00, 0x80].
        // Regression probe: wrong clamp to int24 min (-8388608 = 0xFF800000) would produce
        // 0xFF800000 shl 16 = 0x00000000 — silent corruption caught by byte3 assertion.
        val result = applyGainS16In4Byte(-32000, 1.995f)
        assertEquals(0x0000, result and 0xFFFF)              // lower 16 bits zero-pad invariant
        assertEquals(0x00, (result shr 16) and 0xFF)         // byte2 = lo8 of -32768 = 0x00
        assertEquals(0x80, (result ushr 24) and 0xFF)        // byte3 = hi8 of -32768 = 0x80
    }

    @Test
    fun `S16_IN_4BYTE_SUBSLOT boost positive -- saturates at int16 max not int24 max`() {
        // Effective +32000, gain 1.995×: → clamp to +32767 (int16 max = 0x7FFF).
        // Packed at shift=16: 0x7FFF0000.
        // Wire bytes: [0x00, 0x00, 0xFF, 0x7F].
        val result = applyGainS16In4Byte(32000, 1.995f)
        assertEquals(0x0000, result and 0xFFFF)              // lower 16 bits zero-pad invariant
        assertEquals(0xFF, (result shr 16) and 0xFF)         // byte2 = lo8 of +32767 = 0xFF
        assertEquals(0x7F, (result ushr 24) and 0xFF)        // byte3 = hi8 of +32767 = 0x7F
    }

    // ---- dB to linear conversion (matches engine computeLinearGain) ----

    @Test
    fun `dB to linear -- key values`() {
        assertEquals(1.0f, dbToLinear(0f), 0.001f)
        assertEquals(0.5f, dbToLinear(-6.02f), 0.01f)
        assertEquals(0.25f, dbToLinear(-12.04f), 0.01f)
        assertEquals(0.001f, dbToLinear(-60f), 0.0001f)
    }

    @Test
    fun `dB to linear -- positive dB clamps to unity`() {
        assertEquals(1.0f, dbToLinearClamped(0f))
        assertEquals(1.0f, dbToLinearClamped(6f))
    }

    // ---- Reference implementations (must match C++ ApplyGain) ----

    companion object {
        /** S16_LE gain: multiply, truncate toward zero, saturate. */
        fun applyGainS16(sample: Int, gain: Float): Int {
            val v = sample * gain
            return v.coerceIn(-32768f, 32767f).toInt()
        }

        /** S24_3LE gain: sign-extend bit 23, multiply, truncate, saturate. */
        fun applyGainS24(sample: Int, gain: Float): Int {
            // Sign-extend from 24 bits (matches C++ `if (s & 0x800000) s |= 0xFF000000`)
            val signExtended = if (sample and 0x800000 != 0) sample or -0x1000000.toInt() else sample and 0xFFFFFF
            val v = signExtended * gain
            return v.coerceIn(-8388608f, 8388607f).toInt()
        }

        /** S32_LE gain: multiply with double intermediate, truncate, saturate. */
        fun applyGainS32(sample: Int, gain: Float): Int {
            val v = sample.toDouble() * gain
            return v.coerceIn(-2147483648.0, 2147483647.0).toInt()
        }

        /** S24_IN_32 MSB gain: extract 24-bit sample, multiply, repack. Symmetric truncation.
         *  Matches C++ ApplyGain case 4 with g_gain_shift_bits=8. */
        fun applyGainS24In32Msb(int32Value: Int, gain: Float): Int {
            val extracted = int32Value shr 8  // arithmetic right-shift: preserves sign
            val v = extracted * gain
            val clamped = v.coerceIn(-8388608f, 8388607f).toInt()
            return clamped shl 8
        }

        /** S24_IN_32 LSB gain: multiply full int32 (sign-extended 24-bit). No masking needed.
         *  Matches C++ ApplyGain case 4 with g_gain_shift_bits=0. */
        fun applyGainS24In32Lsb(int32Value: Int, gain: Float): Int {
            val v = int32Value.toDouble() * gain
            return v.coerceIn(-2147483648.0, 2147483647.0).toInt()
        }

        /**
         * S16_IN_S24_3LE gain: sample is a 16-bit effective value MSB-justified in 3 bytes
         * (shift=8). Extract via arithmetic right-shift, multiply in int16 domain, clamp to
         * int16 bounds (NOT int24), repack via uint32 left-shift (defined behaviour per C++ UB fix).
         *
         * Wire layout: [byte0=0x00, byte1=lo8, byte2=hi8] little-endian.
         * Input [int16Value]: the 16-bit signed effective sample (-32768..32767).
         * Output: the packed int24 word (lower 8 bits are always 0x00).
         *
         * Matches C++ ApplyGain case 3 with g_gain_shift_bits=8.
         */
        fun applyGainS16InS24(int16Value: Int, gain: Float): Int {
            val v = int16Value * gain
            val clamped = v.coerceIn(-32768f, 32767f).toInt()
            // uint32_t cast before shift mirrors C++ UB fix; Kotlin Int is two's-complement
            // so (clamped.toUInt() shl 8).toInt() is the equivalent defined operation.
            return (clamped.toUInt() shl 8).toInt()
        }

        /**
         * S16_IN_4BYTE_SUBSLOT gain: sample is a 16-bit effective value MSB-justified in 4 bytes
         * (shift=16). Extract via arithmetic right-shift, multiply in int16 domain, clamp to
         * int16 bounds (NOT int24), repack via uint32 left-shift.
         *
         * Wire layout: [byte0=0x00, byte1=0x00, byte2=lo8, byte3=hi8] little-endian.
         * Input [int16Value]: the 16-bit signed effective sample (-32768..32767).
         * Output: the packed int32 word (lower 16 bits are always 0x0000).
         *
         * Matches C++ ApplyGain case 4 with g_gain_shift_bits=16.
         */
        fun applyGainS16In4Byte(int16Value: Int, gain: Float): Int {
            val v = int16Value * gain
            val clamped = v.coerceIn(-32768f, 32767f).toInt()
            return (clamped.toUInt() shl 16).toInt()
        }

        /** dB to linear gain (matches engine computeLinearGain). */
        fun dbToLinear(db: Float): Float =
            10f.pow(db / 20f)

        /** dB to linear with unity clamp (matches engine: totalDb >= 0 → 1.0). */
        fun dbToLinearClamped(db: Float): Float =
            if (db >= 0f) 1.0f else 10f.pow(db / 20f)
    }
}
