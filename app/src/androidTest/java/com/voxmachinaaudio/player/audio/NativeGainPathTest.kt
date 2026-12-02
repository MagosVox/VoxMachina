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

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * WL-FC2 — Native gain path correctness harness.
 *
 * Exercises the production `ApplyGain()` function in `usb_iso_transport.cpp`
 * through [GainTestHarnessBridge.nativeApplyGainForTest]. The bridge compiles
 * the real transport source with `-DGAIN_TEST_HARNESS_ENABLED`, which exposes
 * a test-only JNI entry point that sets the exact globals `ApplyGain()` reads,
 * calls the real function, then restores globals. No reimplementation.
 *
 * ## Defect history that motivated this harness
 *
 * Two consecutive P1 defects in WL-FC2 fix-pass rounds were caught only by
 * Forge World external review, not by any existing test. Both were structural
 * blind-spots because no JNI-bridge test existed for the native gain path:
 *
 * - **P1 #1 (Fix-Pass 2): Subslot-3 Case C byte0 invariant.**
 *   `S16_IN_S24_3LE` (subslot=3, shift=8): the pre-fix path multiplied the raw
 *   int24 wire value (which includes the zero-pad in its low byte), propagating
 *   gain into the pad byte and producing non-zero byte0. The correct fix
 *   extracts the 16-bit effective sample first, multiplies, then repacks — so
 *   the low 8 bits of the repacked int24 are always zero.
 *   **Fixture set E catches this.**
 *
 * - **P1 #2 (Fix-Pass 3): Subslot-4 Case D clamp range.**
 *   `S16_IN_4BYTE_SUBSLOT` (subslot=4, shift=16): the pre-fix path used a
 *   hardcoded int24 clamp range `[-8388608, 8388607]` regardless of shift. When
 *   shift=16 the effective range is int16 `[-32768, 32767]`; using int24 bounds
 *   allowed boost-gain values to overflow int16 range, corrupt the upper bytes
 *   of the int32 wire word on the left-shift repack, and violate the zero-pad
 *   contract on bits[15:0]. The correct fix derives clamp bounds from shift:
 *   `max = (1 << (32 - shift - 1)) - 1`.
 *   **Fixture set C catches this.**
 *
 * ## Test organisation
 *
 * Six fixture sets cover the cross-product of [PayloadFormat] × gain state:
 *
 * - **Set A** — Unity gain (1.0×) for every supported format. Post-gain bytes
 *   must be bit-identical to pre-gain bytes. Note: unity bypass fires at the
 *   per-sample level (`g == 1.0f`), so dither is never applied; this is a true
 *   passthrough. MSB-justified pad bytes must remain exactly 0x00.
 *
 * - **Set B** — Attenuation (≈-6 dB, gain≈0.501) for MSB-justified formats.
 *   Post-gain values must be approximately halved; pad bytes must remain 0x00.
 *
 * - **Set C** — Boost (≈+6 dB, gain≈1.995) for MSB-justified formats near
 *   maximum effective range. Post-gain values must saturate to the correct
 *   effective-range maximum (int16 for shift=16, int24 for shift=8), NOT to
 *   int24 when effective range is int16. Pad bytes must remain 0x00.
 *   **Regression proof for WL-FC2 Fix-Pass 3 (P1 #2).**
 *
 * - **Set D** — Boost with dither enabled for MSB-justified formats. Dither
 *   can push an already-near-saturated sample slightly past the clamp boundary;
 *   the clamp must absorb it. Pad bytes must remain 0x00 regardless of dither.
 *
 * - **Set E** — Subslot-3 Case C byte0 invariant (S16_IN_S24_3LE specifically).
 *   Boost gain on near-max samples. byte0 of every output sample must be
 *   exactly 0x00 — the zero-pad invariant — regardless of gain, dither, or
 *   input value.
 *   **Regression proof for WL-FC2 Fix-Pass 2 (P1 #1).**
 *
 * - **Set F** — Regression baseline for non-MSB-justified formats (S16_LE,
 *   S24_3LE, S32_LE, S24_IN_32_LSB). Gain path uses gainShiftBits=0 and
 *   full-range multiplication. Asserts expected scalar-multiply behaviour with
 *   no pad-byte concerns (these formats have no padding).
 *
 * ## How to run
 * ```
 * ./gradlew :app:connectedDebugAndroidTest \
 *     --tests "*.NativeGainPathTest"
 * ```
 */
@RunWith(AndroidJUnit4::class)
class NativeGainPathTest {

    // =========================================================================
    // Wire packing helpers
    // =========================================================================

    /** Pack a signed int16 sample into 2 little-endian bytes. */
    private fun packS16(sample: Int): ByteArray {
        return byteArrayOf(
            (sample and 0xFF).toByte(),
            ((sample shr 8) and 0xFF).toByte(),
        )
    }

    /**
     * Pack a signed int24 sample into 3 little-endian bytes.
     * For S24_3LE the int24 value occupies all 3 bytes; byte0 = LSB, byte2 = MSB.
     */
    private fun packS24(sample: Int): ByteArray {
        return byteArrayOf(
            (sample and 0xFF).toByte(),
            ((sample shr 8) and 0xFF).toByte(),
            ((sample shr 16) and 0xFF).toByte(),
        )
    }

    /**
     * Pack a signed int24 sample into a 3-byte subslot MSB-justified
     * (S16_IN_S24_3LE layout: [0x00, lo, hi]).
     *
     * The int16 sample is left-shifted by 8 to produce an int24 with zero low
     * byte, then serialised little-endian. byte0 = 0x00 (zero-pad).
     */
    private fun packS16InS24_3LE(sample16: Int): ByteArray {
        val repacked = sample16.toInt() shl 8  // MSB-justified into int24 range
        return byteArrayOf(
            (repacked and 0xFF).toByte(),           // byte0: zero-pad
            ((repacked shr 8) and 0xFF).toByte(),   // byte1: lo
            ((repacked shr 16) and 0xFF).toByte(),  // byte2: hi
        )
    }

    /**
     * Pack a signed int16 sample into a 4-byte subslot MSB-justified
     * (S16_IN_4BYTE_SUBSLOT layout: [0x00, 0x00, lo, hi]).
     *
     * The int16 sample is left-shifted by 16 to produce an int32 with zero
     * low two bytes, then serialised little-endian. byte0,byte1 = 0x00.
     */
    private fun packS16In4Byte(sample16: Int): ByteArray {
        val repacked = sample16.toInt() shl 16  // MSB-justified into int32
        return byteArrayOf(
            (repacked and 0xFF).toByte(),           // byte0: zero-pad
            ((repacked shr 8) and 0xFF).toByte(),   // byte1: zero-pad
            ((repacked shr 16) and 0xFF).toByte(),  // byte2: lo
            ((repacked shr 24) and 0xFF).toByte(),  // byte3: hi
        )
    }

    /** Pack a signed int24 sample into a 4-byte subslot MSB-justified (S24_IN_32). */
    private fun packS24In32Msb(sample24: Int): ByteArray {
        val repacked = sample24.toInt() shl 8
        return byteArrayOf(
            (repacked and 0xFF).toByte(),
            ((repacked shr 8) and 0xFF).toByte(),
            ((repacked shr 16) and 0xFF).toByte(),
            ((repacked shr 24) and 0xFF).toByte(),
        )
    }

    /** Pack a signed int32 sample as 4 little-endian bytes (S32_LE or S24_IN_32_LSB). */
    private fun packS32(sample: Int): ByteArray {
        return byteArrayOf(
            (sample and 0xFF).toByte(),
            ((sample shr 8) and 0xFF).toByte(),
            ((sample shr 16) and 0xFF).toByte(),
            ((sample shr 24) and 0xFF).toByte(),
        )
    }

    /** Concatenate multiple byte arrays into one buffer. */
    private fun concat(vararg arrays: ByteArray): ByteArray {
        val total = arrays.sumOf { it.size }
        val out = ByteArray(total)
        var pos = 0
        for (a in arrays) {
            a.copyInto(out, pos)
            pos += a.size
        }
        return out
    }

    /** Read a little-endian signed int16 from [buf] at byte offset [offset]. */
    private fun readS16LE(buf: ByteArray, offset: Int): Int {
        val lo = buf[offset].toInt() and 0xFF
        val hi = buf[offset + 1].toInt() and 0xFF
        val unsigned = (hi shl 8) or lo
        return if (unsigned and 0x8000 != 0) unsigned or -0x10000 else unsigned
    }

    /** Read a little-endian signed int24 from [buf] at byte offset [offset]. */
    private fun readS24LE(buf: ByteArray, offset: Int): Int {
        val b0 = buf[offset].toInt() and 0xFF
        val b1 = buf[offset + 1].toInt() and 0xFF
        val b2 = buf[offset + 2].toInt() and 0xFF
        val raw = (b2 shl 16) or (b1 shl 8) or b0
        return if (raw and 0x800000 != 0) raw or -0x1000000 else raw
    }

    /** Read a little-endian signed int32 from [buf] at byte offset [offset]. */
    private fun readS32LE(buf: ByteArray, offset: Int): Int {
        return ByteBuffer.wrap(buf, offset, 4).order(ByteOrder.LITTLE_ENDIAN).int
    }

    /**
     * Read the MSB-justified effective int16 value from a 3-byte S16_IN_S24_3LE
     * sample at [offset]. Wire layout: [byte0=0x00, byte1=lo, byte2=hi].
     * The effective sample is the 24-bit value right-shifted by 8.
     */
    private fun readEffectiveS16FromS24_3LE(buf: ByteArray, offset: Int): Int {
        val s24 = readS24LE(buf, offset)
        return s24 shr 8  // arithmetic right-shift preserves sign
    }

    /**
     * Read the MSB-justified effective int16 value from a 4-byte
     * S16_IN_4BYTE_SUBSLOT sample at [offset]. Wire layout: [b0=0x00, b1=0x00,
     * b2=lo, b3=hi]. The effective sample is the int32 value right-shifted by 16.
     */
    private fun readEffectiveS16FromS16In4Byte(buf: ByteArray, offset: Int): Int {
        return readS32LE(buf, offset) shr 16  // arithmetic shift
    }

    /**
     * Read the MSB-justified effective int24 value from a 4-byte S24_IN_32
     * sample at [offset]. The effective sample is the int32 right-shifted by 8.
     */
    private fun readEffectiveS24FromS24In32Msb(buf: ByteArray, offset: Int): Int {
        return readS32LE(buf, offset) shr 8  // arithmetic shift
    }

    /**
     * Invoke the native gain path via [GainTestHarnessBridge] for a stereo
     * buffer of [sampleCount] samples each [bytesPerSample] bytes wide.
     *
     * [ditherSeed] = 0 produces deterministic (but non-zero) TPDF output.
     * For unity-bypass assertions always pass gain=1.0f — the per-sample
     * unity check in ApplyGain() skips dither entirely.
     */
    private fun applyGain(
        subslotSize: Int,
        gainShiftBits: Int,
        gainLeft: Float,
        gainRight: Float = gainLeft,
        channelCount: Int = 2,
        ditherSeed: Long = 0L,
        samples: ByteArray,
    ): ByteArray {
        val bytesPerFrame = subslotSize * channelCount
        return GainTestHarnessBridge.nativeApplyGainForTest(
            subslotSize = subslotSize,
            gainShiftBits = gainShiftBits,
            gainLeft = gainLeft,
            gainRight = gainRight,
            channelCount = channelCount,
            bytesPerFrame = bytesPerFrame,
            ditherSeed = ditherSeed,
            samples = samples,
        )
    }

    // =========================================================================
    // Set A — Unity gain: every format must be a bitwise passthrough
    // =========================================================================

    /**
     * Set A: S16_LE unity gain.
     *
     * gain=1.0f triggers the per-sample unity bypass in ApplyGain (case 2),
     * which skips both the multiply and dither entirely. Output must be
     * byte-identical to input for every sample.
     *
     * Regression baseline — not catching a specific prior P1, but establishes
     * the no-regression floor for the S16_LE format branch.
     */
    @Test
    fun setA_S16LE_unityGain_bitIdentical() {
        val samples = concat(
            packS16(0),
            packS16(32767),
            packS16(-32768),
            packS16(0x1234),
            packS16(-0x4000),
        )
        val result = applyGain(
            subslotSize = 2, gainShiftBits = 0,
            gainLeft = 1.0f, channelCount = 2,
            samples = samples,
        )
        assertTrue(
            "Set A S16_LE: output must be bit-identical to input under unity gain",
            samples.contentEquals(result),
        )
    }

    /**
     * Set A: S24_3LE unity gain.
     *
     * Native path: case 3, gainShiftBits=0 (native S24_3LE branch). Unity
     * bypass fires; output == input.
     */
    @Test
    fun setA_S24_3LE_unityGain_bitIdentical() {
        val samples = concat(
            packS24(0),
            packS24(8388607),   // int24 max
            packS24(-8388608),  // int24 min
            packS24(0x123456),
            packS24(-0x400000),
        )
        val result = applyGain(
            subslotSize = 3, gainShiftBits = 0,
            gainLeft = 1.0f, channelCount = 2,
            samples = samples,
        )
        assertTrue(
            "Set A S24_3LE: output must be bit-identical to input under unity gain",
            samples.contentEquals(result),
        )
    }

    /**
     * Set A: S32_LE unity gain.
     *
     * Native path: case 4, gainShiftBits=0 (S32_LE branch). Unity bypass fires.
     */
    @Test
    fun setA_S32LE_unityGain_bitIdentical() {
        val samples = concat(
            packS32(0),
            packS32(Int.MAX_VALUE),
            packS32(Int.MIN_VALUE),
            packS32(0x12345678),
            packS32(-0x40000000),
        )
        val result = applyGain(
            subslotSize = 4, gainShiftBits = 0,
            gainLeft = 1.0f, channelCount = 2,
            samples = samples,
        )
        assertTrue(
            "Set A S32_LE: output must be bit-identical to input under unity gain",
            samples.contentEquals(result),
        )
    }

    /**
     * Set A: S24_IN_32 unity gain.
     *
     * Native path: case 4, gainShiftBits=8 (MSB-justified branch). Unity bypass
     * fires; output == input. LSB byte (byte0 of each 4-byte sample) remains 0x00.
     */
    @Test
    fun setA_S24In32_unityGain_bitIdentical_lsbPadZero() {
        val samples = concat(
            packS24In32Msb(0),
            packS24In32Msb(8388607),
            packS24In32Msb(-8388608),
            packS24In32Msb(0x123456),
        )
        val result = applyGain(
            subslotSize = 4, gainShiftBits = 8,
            gainLeft = 1.0f, channelCount = 2,
            samples = samples,
        )
        assertTrue(
            "Set A S24_IN_32: output must be bit-identical to input under unity gain",
            samples.contentEquals(result),
        )
        // Verify LSB byte (byte0 of each 4-byte sample) is 0x00 in both input and output.
        for (i in samples.indices step 4) {
            assertEquals(
                "Set A S24_IN_32: byte0 of sample at byte-offset $i must be 0x00",
                0, result[i].toInt() and 0xFF,
            )
        }
    }

    /**
     * Set A: S24_IN_32_LSB unity gain.
     *
     * Native path: case 4, gainShiftBits=0 (S24_IN_32_LSB branch). Unity bypass fires.
     */
    @Test
    fun setA_S24In32LSB_unityGain_bitIdentical() {
        val samples = concat(
            packS32(0),
            packS32(8388607),          // positive 24-bit value in low bytes
            packS32(-8388608),         // negative, sign-extended to byte3
            packS32(1000000),
        )
        val result = applyGain(
            subslotSize = 4, gainShiftBits = 0,
            gainLeft = 1.0f, channelCount = 2,
            samples = samples,
        )
        assertTrue(
            "Set A S24_IN_32_LSB: output must be bit-identical to input under unity gain",
            samples.contentEquals(result),
        )
    }

    /**
     * Set A: S16_IN_S24_3LE unity gain.
     *
     * Native path: case 3, gainShiftBits=8 (MSB-justified Case C branch).
     * Unity bypass fires; output == input. byte0 of each 3-byte sample must
     * remain exactly 0x00 — the zero-pad invariant (WL-FC2 Case C).
     */
    @Test
    fun setA_S16InS24_3LE_unityGain_bitIdentical_byte0Zero() {
        val samples = concat(
            packS16InS24_3LE(0),
            packS16InS24_3LE(32767),
            packS16InS24_3LE(-32768),
            packS16InS24_3LE(0x1234),
            packS16InS24_3LE(-0x4000),
        )
        val result = applyGain(
            subslotSize = 3, gainShiftBits = 8,
            gainLeft = 1.0f, channelCount = 2,
            samples = samples,
        )
        assertTrue(
            "Set A S16_IN_S24_3LE: output must be bit-identical to input under unity gain",
            samples.contentEquals(result),
        )
        for (i in result.indices step 3) {
            assertEquals(
                "Set A S16_IN_S24_3LE: byte0 of sample at byte-offset $i must be 0x00",
                0, result[i].toInt() and 0xFF,
            )
        }
    }

    /**
     * Set A: S16_IN_4BYTE_SUBSLOT unity gain.
     *
     * Native path: case 4, gainShiftBits=16 (MSB-justified Case D branch).
     * Unity bypass fires; output == input. Bytes 0 and 1 of each 4-byte sample
     * must remain exactly 0x00 — the zero-pad invariant (WL-FC2 Case D).
     */
    @Test
    fun setA_S16In4ByteSubslot_unityGain_bitIdentical_padBytesZero() {
        val samples = concat(
            packS16In4Byte(0),
            packS16In4Byte(32767),
            packS16In4Byte(-32768),
            packS16In4Byte(0x1234),
            packS16In4Byte(-0x4000),
        )
        val result = applyGain(
            subslotSize = 4, gainShiftBits = 16,
            gainLeft = 1.0f, channelCount = 2,
            samples = samples,
        )
        assertTrue(
            "Set A S16_IN_4BYTE_SUBSLOT: output must be bit-identical to input under unity gain",
            samples.contentEquals(result),
        )
        for (i in result.indices step 4) {
            assertEquals("Set A S16_IN_4BYTE_SUBSLOT: byte0 at offset $i must be 0x00",
                0, result[i].toInt() and 0xFF)
            assertEquals("Set A S16_IN_4BYTE_SUBSLOT: byte1 at offset ${i + 1} must be 0x00",
                0, result[i + 1].toInt() and 0xFF)
        }
    }

    // =========================================================================
    // Set B — Attenuation (-6 dB ≈ 0.501x): MSB-justified formats, pad remains zero
    // =========================================================================

    private val attenuationGain = 0.501f

    /**
     * Set B: S24_IN_32 attenuation.
     *
     * Native path: case 4, gainShiftBits=8. Extracts 24-bit effective sample,
     * multiplies by 0.501, clamps to int24, repacks. Lower 8 bits (byte0) must
     * be exactly 0x00 — they are the zero-pad and the left-shift repack
     * guarantees they are zero.
     *
     * Regression baseline for the S24_IN_32 format attenuation branch.
     */
    @Test
    fun setB_S24In32_attenuation_halfedValue_padByteZero() {
        val effectiveInput = 4000000  // 24-bit mid-range, well below max
        val samples = concat(
            packS24In32Msb(effectiveInput),
            packS24In32Msb(-effectiveInput),
        )
        val result = applyGain(
            subslotSize = 4, gainShiftBits = 8,
            gainLeft = attenuationGain, channelCount = 2,
            samples = samples,
        )
        val out0 = readEffectiveS24FromS24In32Msb(result, 0)
        val out1 = readEffectiveS24FromS24In32Msb(result, 4)

        // Approximate halved: within ±2 of expected (float precision + truncation)
        assertEquals("Set B S24_IN_32 sample 0: effective value approximately halved",
            (effectiveInput * attenuationGain).toDouble(), out0.toDouble(), 2.0)
        assertEquals("Set B S24_IN_32 sample 1: effective value approximately halved (negative)",
            (-effectiveInput * attenuationGain).toDouble(), out1.toDouble(), 2.0)

        // Pad byte invariant
        assertEquals("Set B S24_IN_32: byte0 of sample 0 must be 0x00", 0, result[0].toInt() and 0xFF)
        assertEquals("Set B S24_IN_32: byte0 of sample 1 must be 0x00", 0, result[4].toInt() and 0xFF)
    }

    /**
     * Set B: S16_IN_S24_3LE attenuation.
     *
     * Native path: case 3, gainShiftBits=8 (WL-FC2 Case C). Extracts int16,
     * multiplies by 0.501, clamps to int16, repacks. byte0 must be 0x00.
     *
     * Note: would NOT have caught WL-FC2 Fix-Pass 2 P1 on its own (attenuation
     * produces smaller values, the bug only manifested under boost because boost
     * produces values that overflow the zero-pad byte). But it validates the
     * attenuation path is functionally correct AND maintains the byte0 invariant.
     */
    @Test
    fun setB_S16InS24_3LE_attenuation_halfedValue_byte0Zero() {
        val effectiveInput = 16000  // int16 mid-range
        val samples = concat(
            packS16InS24_3LE(effectiveInput),
            packS16InS24_3LE(-effectiveInput),
        )
        val result = applyGain(
            subslotSize = 3, gainShiftBits = 8,
            gainLeft = attenuationGain, channelCount = 2,
            samples = samples,
        )
        val out0 = readEffectiveS16FromS24_3LE(result, 0)
        val out1 = readEffectiveS16FromS24_3LE(result, 3)

        assertEquals("Set B S16_IN_S24_3LE sample 0: effective value approximately halved",
            (effectiveInput * attenuationGain).toDouble(), out0.toDouble(), 2.0)
        assertEquals("Set B S16_IN_S24_3LE sample 1: effective value approximately halved (neg)",
            (-effectiveInput * attenuationGain).toDouble(), out1.toDouble(), 2.0)

        // Byte0 zero-pad invariant — zero even under attenuation
        assertEquals("Set B S16_IN_S24_3LE: byte0 of sample 0 must be 0x00", 0, result[0].toInt() and 0xFF)
        assertEquals("Set B S16_IN_S24_3LE: byte0 of sample 1 must be 0x00", 0, result[3].toInt() and 0xFF)
    }

    /**
     * Set B: S16_IN_4BYTE_SUBSLOT attenuation.
     *
     * Native path: case 4, gainShiftBits=16 (WL-FC2 Case D). byte0 and byte1
     * must both be 0x00 after attenuation.
     */
    @Test
    fun setB_S16In4ByteSubslot_attenuation_halfedValue_padBytesZero() {
        val effectiveInput = 16000
        val samples = concat(
            packS16In4Byte(effectiveInput),
            packS16In4Byte(-effectiveInput),
        )
        val result = applyGain(
            subslotSize = 4, gainShiftBits = 16,
            gainLeft = attenuationGain, channelCount = 2,
            samples = samples,
        )
        val out0 = readEffectiveS16FromS16In4Byte(result, 0)
        val out1 = readEffectiveS16FromS16In4Byte(result, 4)

        assertEquals("Set B S16_IN_4BYTE_SUBSLOT sample 0: effective value approximately halved",
            (effectiveInput * attenuationGain).toDouble(), out0.toDouble(), 2.0)
        assertEquals("Set B S16_IN_4BYTE_SUBSLOT sample 1: effective value approximately halved (neg)",
            (-effectiveInput * attenuationGain).toDouble(), out1.toDouble(), 2.0)

        // Pad bytes invariant
        assertEquals("Set B S16_IN_4BYTE_SUBSLOT: byte0 of sample 0 must be 0x00", 0, result[0].toInt() and 0xFF)
        assertEquals("Set B S16_IN_4BYTE_SUBSLOT: byte1 of sample 0 must be 0x00", 0, result[1].toInt() and 0xFF)
        assertEquals("Set B S16_IN_4BYTE_SUBSLOT: byte0 of sample 1 must be 0x00", 0, result[4].toInt() and 0xFF)
        assertEquals("Set B S16_IN_4BYTE_SUBSLOT: byte1 of sample 1 must be 0x00", 0, result[5].toInt() and 0xFF)
    }

    // =========================================================================
    // Set C — Boost (+6 dB ≈ 1.995x): MSB-justified formats at near-max input
    //
    // LOAD-BEARING FIXTURE SET: catches WL-FC2 Fix-Pass 3 (P1 #2).
    //
    // Pre-fix behaviour for S16_IN_4BYTE_SUBSLOT (shift=16):
    //   The clamp range was hardcoded to int24 [-8388608, 8388607] regardless
    //   of shift. With shift=16, the effective range is int16 [-32768, 32767].
    //   Under boost, extracted = INT16_MAX = 32767. boosted = 32767 * 1.995 ≈
    //   65369. Pre-fix clamp: 65369 < 8388607, so no saturation fires. The
    //   value 65369 is left-shifted by 16 to repack: 65369 << 16 = 4285530112,
    //   which overflows int32 (max=2147483647), producing garbage wire bytes.
    //   Specifically, bits[31:16] of the repacked int32 would contain 65369
    //   instead of 32767, corrupting the upper sample bytes.
    //
    //   POST-FIX: clamp range derived from shift: max=(1<<(32-16-1))-1=32767,
    //   so boost saturates at 32767. Repack: 32767 << 16 = 2147418112,
    //   which fits in int32. byte0=0x00, byte1=0x00, byte2=0xFF, byte3=0x7F.
    //
    //   This fixture set WOULD HAVE FAILED before the third fix-pass because
    //   the overflowed repack produces byte3≠0x7F (it corrupts the MSB byte).
    // =========================================================================

    private val boostGain = 1.995f

    /**
     * Set C: S24_IN_32 boost, near-max input — saturates at int24 bounds.
     *
     * native path: case 4, gainShiftBits=8. Effective range = int24. Boost
     * on near-max effective value must saturate to 8388607 (int24 max). The
     * lower 8 bits (byte0) must be exactly 0x00 after the left-shift repack.
     *
     * Regression baseline for S24_IN_32 boost saturation.
     */
    @Test
    fun setC_S24In32_boost_saturatesAtInt24_padByteZero() {
        // Near-max effective value: 7000000 * 1.995 ≈ 13965000 > int24 max → saturate
        val effectiveInput = 7000000
        val samples = concat(
            packS24In32Msb(effectiveInput),
            packS24In32Msb(-effectiveInput),
        )
        val result = applyGain(
            subslotSize = 4, gainShiftBits = 8,
            gainLeft = boostGain, channelCount = 2,
            samples = samples,
        )
        val out0 = readEffectiveS24FromS24In32Msb(result, 0)
        val out1 = readEffectiveS24FromS24In32Msb(result, 4)

        assertEquals("Set C S24_IN_32: near-max positive sample saturates at int24 max",
            8388607, out0)
        assertEquals("Set C S24_IN_32: near-max negative sample saturates at int24 min",
            -8388608, out1)

        // Pad byte invariant
        assertEquals("Set C S24_IN_32: byte0 of sample 0 must be 0x00", 0, result[0].toInt() and 0xFF)
        assertEquals("Set C S24_IN_32: byte0 of sample 1 must be 0x00", 0, result[4].toInt() and 0xFF)
    }

    /**
     * Set C: S16_IN_S24_3LE boost, near-max input — saturates at int16 bounds.
     *
     * Native path: case 3, gainShiftBits=8 (WL-FC2 Case C). Effective range =
     * int16. Boost on near-max int16 value must clamp to 32767 (int16 max),
     * NOT to int24 max. byte0 must be exactly 0x00.
     *
     * Regression baseline for S16_IN_S24_3LE boost — partial relation to P1 #1
     * (the full P1 is tested by Set E, which specifically verifies byte0=0x00
     * under boost; here we verify the effective-range saturation).
     */
    @Test
    fun setC_S16InS24_3LE_boost_saturatesAtInt16_notInt24() {
        // Near-max int16: 30000 * 1.995 ≈ 59850 > 32767 → saturate at 32767
        val effectiveInput = 30000
        val samples = concat(
            packS16InS24_3LE(effectiveInput),
            packS16InS24_3LE(-effectiveInput),
        )
        val result = applyGain(
            subslotSize = 3, gainShiftBits = 8,
            gainLeft = boostGain, channelCount = 2,
            samples = samples,
        )
        val out0 = readEffectiveS16FromS24_3LE(result, 0)
        val out1 = readEffectiveS16FromS24_3LE(result, 3)

        assertEquals("Set C S16_IN_S24_3LE: near-max positive saturates at int16 max, not int24",
            32767, out0)
        assertEquals("Set C S16_IN_S24_3LE: near-max negative saturates at int16 min, not int24",
            -32768, out1)

        // byte0 zero-pad invariant
        assertEquals("Set C S16_IN_S24_3LE: byte0 of sample 0 must be 0x00", 0, result[0].toInt() and 0xFF)
        assertEquals("Set C S16_IN_S24_3LE: byte0 of sample 1 must be 0x00", 0, result[3].toInt() and 0xFF)
    }

    /**
     * Set C: S16_IN_4BYTE_SUBSLOT boost, near-max input — saturates at int16.
     *
     * **THIS IS THE LOAD-BEARING FIXTURE FOR WL-FC2 FIX-PASS 3 (P1 #2).**
     *
     * Native path: case 4, gainShiftBits=16 (WL-FC2 Case D). Effective range
     * is int16 [-32768, 32767]. Boost on INT16_MAX must:
     *   1. Saturate to 32767 (int16 max), NOT 8388607 (int24 max).
     *   2. Repack as 32767 shl 16 = 0x7FFF0000 (fits in int32; no overflow).
     *   3. Wire bytes: [0x00, 0x00, 0xFF, 0x7F].
     *
     * Pre-fix behaviour: clamp used int24 bounds (max=8388607). Boost produced
     * extracted=32767, boosted≈65369, clamp did NOT fire (65369 < 8388607).
     * Repack: 65369 shl 16 overflowed int32, producing garbage wire bytes in
     * byte2 and byte3 (the sample-bearing bytes). This corrupted the audio
     * stream and violated the zero-pad contract on byte0/byte1.
     *
     * POST-FIX: clamp bounds derived from shift: max=(1<<(32-16-1))-1=32767.
     * This fixture WOULD HAVE FAILED before the fix.
     */
    @Test
    fun setC_S16In4ByteSubslot_boost_saturatesAtInt16_NOT_int24_LOADS_BEARING_FIX3() {
        // INT16_MAX * 1.995 ≈ 65369 > 32767 — must saturate, not overflow
        val effectiveInput = 32767  // INT16_MAX
        val samples = concat(
            packS16In4Byte(effectiveInput),   // positive: must saturate to 32767
            packS16In4Byte(-32768),           // negative: must saturate to -32768
        )
        val result = applyGain(
            subslotSize = 4, gainShiftBits = 16,
            gainLeft = boostGain, channelCount = 2,
            samples = samples,
        )

        val out0 = readEffectiveS16FromS16In4Byte(result, 0)
        val out1 = readEffectiveS16FromS16In4Byte(result, 4)

        // Primary assertion: saturation at int16 bounds
        assertEquals(
            "Set C S16_IN_4BYTE_SUBSLOT: INT16_MAX under boost must saturate at 32767 " +
                "(int16 max), NOT escape to int24 range. This fixture catches P1 #2 " +
                "(WL-FC2 Fix-Pass 3 clamp-range defect).",
            32767, out0)
        assertEquals(
            "Set C S16_IN_4BYTE_SUBSLOT: INT16_MIN under boost must saturate at -32768",
            -32768, out1)

        // Wire layout assertions: byte0 and byte1 must be 0x00 (pad bytes)
        assertEquals("Set C S16_IN_4BYTE_SUBSLOT: byte0 of sample 0 must be 0x00 (zero-pad)",
            0, result[0].toInt() and 0xFF)
        assertEquals("Set C S16_IN_4BYTE_SUBSLOT: byte1 of sample 0 must be 0x00 (zero-pad)",
            0, result[1].toInt() and 0xFF)
        assertEquals("Set C S16_IN_4BYTE_SUBSLOT: byte0 of sample 1 must be 0x00 (zero-pad)",
            0, result[4].toInt() and 0xFF)
        assertEquals("Set C S16_IN_4BYTE_SUBSLOT: byte1 of sample 1 must be 0x00 (zero-pad)",
            0, result[5].toInt() and 0xFF)

        // Wire bytes for saturated positive: [0x00, 0x00, 0xFF, 0x7F] (32767 shl 16 = 0x7FFF0000)
        assertEquals("Set C: sample 0 byte2 must be 0xFF (repacked 32767 low byte)",
            0xFF, result[2].toInt() and 0xFF)
        assertEquals("Set C: sample 0 byte3 must be 0x7F (repacked 32767 high byte)",
            0x7F, result[3].toInt() and 0xFF)
    }

    /**
     * Set C: S16_IN_4BYTE_SUBSLOT boost at mid-range (no saturation) —
     * verifies that non-saturating boost is also computed correctly.
     *
     * Complement to the saturation fixture: ensures the formula `(extracted * gain)
     * << shift` works for values that do not hit the clamp.
     */
    @Test
    fun setC_S16In4ByteSubslot_boost_midRange_noSaturation_padBytesZero() {
        // 1000 * 1.995 = 1995.0 → truncate to 1995 (no saturation)
        val effectiveInput = 1000
        val samples = concat(
            packS16In4Byte(effectiveInput),
            packS16In4Byte(-effectiveInput),
        )
        val result = applyGain(
            subslotSize = 4, gainShiftBits = 16,
            gainLeft = boostGain, channelCount = 2,
            samples = samples,
        )
        val out0 = readEffectiveS16FromS16In4Byte(result, 0)
        val out1 = readEffectiveS16FromS16In4Byte(result, 4)

        // 1000 * 1.995f = 1995.0f → truncation toward zero = 1995 (within float tolerance)
        assertEquals("Set C S16_IN_4BYTE_SUBSLOT mid-range boost: sample 0",
            (effectiveInput * boostGain).toDouble(), out0.toDouble(), 2.0)
        assertEquals("Set C S16_IN_4BYTE_SUBSLOT mid-range boost: sample 1 negative",
            (-effectiveInput * boostGain).toDouble(), out1.toDouble(), 2.0)

        assertEquals("pad byte0 sample 0", 0, result[0].toInt() and 0xFF)
        assertEquals("pad byte1 sample 0", 0, result[1].toInt() and 0xFF)
        assertEquals("pad byte0 sample 1", 0, result[4].toInt() and 0xFF)
        assertEquals("pad byte1 sample 1", 0, result[5].toInt() and 0xFF)
    }

    // =========================================================================
    // Set D — Boost with TPDF dither enabled: clamp holds post-dither
    // =========================================================================

    /**
     * Set D: S16_IN_4BYTE_SUBSLOT boost with dither — clamp must hold post-dither.
     *
     * Near-max positive + large boost. TPDF dither adds ≤ ±1.0 LSB BEFORE the
     * clamp; the clamp must still fire. Even if dither pushes the product above
     * the clamping threshold, the clamped value must be exactly 32767.
     *
     * Also verifies that pad bytes (byte0, byte1) remain exactly 0x00 regardless
     * of dither — the left-shift repack only writes bits[31:16].
     *
     * Relationship to prior P1s: if the clamp range were wrong (P1 #2 pre-fix),
     * dither would add at most ±1 to an already-unclamped overflowing value,
     * making the defect slightly worse. This fixture specifically verifies that
     * dither does NOT bypass the correct clamp.
     */
    @Test
    fun setD_S16In4ByteSubslot_boostWithDither_clampHoldsPostDither_padBytesZero() {
        // 8 near-max samples; with dither and boost, ALL should saturate at 32767.
        val nSamples = 8
        val inputBuf = ByteArray(nSamples * 4)
        for (i in 0 until nSamples) {
            packS16In4Byte(32000).copyInto(inputBuf, i * 4)  // 32000 * 1.995 ≈ 63840 > 32767
        }

        // Dither seed 12345678 produces deterministic TPDF values; any seed works
        // since ALL samples are in the saturating region and dither ≤ ±1 LSB.
        val result = applyGain(
            subslotSize = 4, gainShiftBits = 16,
            gainLeft = boostGain, channelCount = 2,
            ditherSeed = 12345678L,
            samples = inputBuf,
        )

        for (i in 0 until nSamples) {
            val effective = readEffectiveS16FromS16In4Byte(result, i * 4)
            assertEquals(
                "Set D S16_IN_4BYTE_SUBSLOT sample $i: near-max + boost + dither must still " +
                    "saturate at 32767 (clamp holds post-dither)",
                32767, effective)
            assertEquals("Set D byte0 of sample $i must be 0x00",
                0, result[i * 4].toInt() and 0xFF)
            assertEquals("Set D byte1 of sample $i must be 0x00",
                0, result[i * 4 + 1].toInt() and 0xFF)
        }
    }

    /**
     * Set D: S16_IN_S24_3LE boost with dither — clamp holds, byte0 remains 0x00.
     *
     * Same discipline as the 4-byte variant but for the 3-byte container.
     * Verifies that TPDF dither does not corrupt byte0 under boost.
     */
    @Test
    fun setD_S16InS24_3LE_boostWithDither_clampHolds_byte0AlwaysZero() {
        val nSamples = 8
        val inputBuf = ByteArray(nSamples * 3)
        for (i in 0 until nSamples) {
            packS16InS24_3LE(30000).copyInto(inputBuf, i * 3)
        }

        val result = applyGain(
            subslotSize = 3, gainShiftBits = 8,
            gainLeft = boostGain, channelCount = 2,
            ditherSeed = 87654321L,
            samples = inputBuf,
        )

        for (i in 0 until nSamples) {
            val effective = readEffectiveS16FromS24_3LE(result, i * 3)
            assertEquals(
                "Set D S16_IN_S24_3LE sample $i: near-max + boost + dither must saturate at 32767",
                32767, effective)
            assertEquals(
                "Set D S16_IN_S24_3LE sample $i: byte0 must remain exactly 0x00 (zero-pad; " +
                    "dither must not corrupt the pad byte)",
                0, result[i * 3].toInt() and 0xFF)
        }
    }

    // =========================================================================
    // Set E — Subslot-3 Case C byte0 invariant: S16_IN_S24_3LE
    //
    // LOAD-BEARING FIXTURE SET: catches WL-FC2 Fix-Pass 2 (P1 #1).
    //
    // Pre-fix behaviour for S16_IN_S24_3LE (subslot=3, shift=8):
    //   The pre-fix path (before the second fix-pass) multiplied the raw int24
    //   wire value directly, without extracting the 16-bit effective sample
    //   first. The raw int24 includes the zero-pad in its low byte (bit position
    //   0-7 of the int24). Under gain != 1.0:
    //     raw_int24 = int16_sample shl 8   (e.g., 30000 shl 8 = 7680000)
    //     product   = 7680000 * 1.995f ≈ 15321600
    //     repacked  = 15321600 as 3 little-endian bytes: [0x00, 0xC0, 0xE9]
    //   byte0 of the repacked value is 0x00 here (coincidentally), but for
    //   many input values the multiply produces a result whose low byte is
    //   non-zero, violating the zero-pad contract. For instance:
    //     raw_int24 = 0x123400 (sample = 0x1234)
    //     product   = 0x123400 * 1.995f ≈ 0x241DC8
    //     byte0     = 0xC8  (non-zero — P1 violated)
    //   The correct fix: extract first, multiply in int16 domain, repack.
    //   Fixture uses inputs that make the pre-fix byte0 non-zero.
    // =========================================================================

    /**
     * Set E: S16_IN_S24_3LE — byte0 zero-pad invariant under boost gain.
     *
     * **THIS IS THE LOAD-BEARING FIXTURE FOR WL-FC2 FIX-PASS 2 (P1 #1).**
     *
     * For every input sample and every gain value != 1.0f, byte0 of every
     * output sample must be exactly 0x00.
     *
     * The pre-fix path multiplied the raw int24 value (which includes the
     * zero-pad in bits[7:0]), propagating gain into the pad byte. The correct
     * path extracts the int16 effective sample first, multiplies, then repacks
     * — guaranteeing (int16_clamped shl 8) always produces byte0 = 0x00.
     *
     * Test uses gain=1.995f and a variety of int16 input values, including
     * 0x1234 which makes the pre-fix path produce a non-zero byte0.
     */
    @Test
    fun setE_S16InS24_3LE_boost_byte0MustBeExactlyZero_LOAD_BEARING_FIX2() {
        val inputs = listOf(0x1234, -0x1234, 30000, -30000, 32767, -32768, 1, -1, 0x5555, -0x5555)
        val inputBuf = ByteArray(inputs.size * 3)
        for ((idx, s) in inputs.withIndex()) {
            packS16InS24_3LE(s).copyInto(inputBuf, idx * 3)
        }

        val result = applyGain(
            subslotSize = 3, gainShiftBits = 8,
            gainLeft = boostGain, channelCount = 2,
            ditherSeed = 0L,
            samples = inputBuf,
        )

        for (i in inputs.indices) {
            val byte0 = result[i * 3].toInt() and 0xFF
            assertEquals(
                "Set E S16_IN_S24_3LE: byte0 of sample $i (input=${inputs[i]}) must be " +
                    "exactly 0x00. This fixture catches WL-FC2 Fix-Pass 2 P1 #1 — the " +
                    "pre-fix path multiplied the raw int24 wire value and contaminated " +
                    "the zero-pad byte under non-unity gain.",
                0, byte0,
            )
        }
    }

    /**
     * Set E: S16_IN_S24_3LE — byte0 zero-pad invariant under attenuation.
     *
     * Same invariant, attenuation gain. Attenuation on 0x1234 is the specific
     * value known to produce non-zero byte0 in the pre-fix path under boost.
     * Under attenuation the product is smaller but the principle holds.
     */
    @Test
    fun setE_S16InS24_3LE_attenuation_byte0MustBeExactlyZero() {
        val inputs = listOf(0x1234, -0x1234, 16000, -16000, 32767, -32768)
        val inputBuf = ByteArray(inputs.size * 3)
        for ((idx, s) in inputs.withIndex()) {
            packS16InS24_3LE(s).copyInto(inputBuf, idx * 3)
        }

        val result = applyGain(
            subslotSize = 3, gainShiftBits = 8,
            gainLeft = attenuationGain, channelCount = 2,
            ditherSeed = 0L,
            samples = inputBuf,
        )

        for (i in inputs.indices) {
            assertEquals(
                "Set E (attenuation): byte0 of sample $i must be 0x00",
                0, result[i * 3].toInt() and 0xFF,
            )
        }
    }

    /**
     * Set E: S16_IN_S24_3LE — byte0 zero-pad invariant with dither enabled.
     *
     * Dither is applied BEFORE the clamp and repack. Verifies that dither
     * does not produce a non-zero byte0 by accident (it should be impossible
     * because the repack always left-shifts by 8, guaranteeing bits[7:0]=0).
     */
    @Test
    fun setE_S16InS24_3LE_withDither_byte0AlwaysZero() {
        val inputs = listOf(0x1234, -0x1234, 30000, -30000, 32767, -32768)
        val inputBuf = ByteArray(inputs.size * 3)
        for ((idx, s) in inputs.withIndex()) {
            packS16InS24_3LE(s).copyInto(inputBuf, idx * 3)
        }

        // Both gain values; 0.7f chosen to avoid unity bypass.
        for (gain in listOf(boostGain, 0.7f)) {
            val result = applyGain(
                subslotSize = 3, gainShiftBits = 8,
                gainLeft = gain, channelCount = 2,
                ditherSeed = 99999L,
                samples = inputBuf,
            )
            for (i in inputs.indices) {
                assertEquals(
                    "Set E dither: byte0 of sample $i must be 0x00 under gain=$gain",
                    0, result[i * 3].toInt() and 0xFF,
                )
            }
        }
    }

    // =========================================================================
    // Set F — Regression baseline: non-MSB-justified formats
    // =========================================================================

    /**
     * Set F: S16_LE — scalar multiply, no pad bytes, half gain.
     *
     * gainShiftBits=0 → native case 2. No MSB-justification concern.
     * Verifies the S16_LE branch produces expected gain-scaled output.
     *
     * Regression baseline — not catching a specific prior P1.
     */
    @Test
    fun setF_S16LE_halfGain_expectedResult() {
        val samples = concat(
            packS16(1000),
            packS16(-1000),
            packS16(32767),
            packS16(-32768),
        )
        val result = applyGain(
            subslotSize = 2, gainShiftBits = 0,
            gainLeft = 0.5f, channelCount = 2,
            samples = samples,
        )
        // 1000 * 0.5 = 500.0f → truncate to 500 (within ±1 for float precision)
        assertEquals("Set F S16_LE sample 0", 500.0, readS16LE(result, 0).toDouble(), 1.0)
        assertEquals("Set F S16_LE sample 1", -500.0, readS16LE(result, 2).toDouble(), 1.0)
        // 32767 * 0.5 = 16383.5 → truncate toward zero = 16383
        assertEquals("Set F S16_LE sample 2 (max halved)", 16383.0, readS16LE(result, 4).toDouble(), 1.0)
        assertEquals("Set F S16_LE sample 3 (min halved)", -16384.0, readS16LE(result, 6).toDouble(), 1.0)
    }

    /**
     * Set F: S24_3LE — scalar multiply with int24 range, half gain.
     *
     * gainShiftBits=0 → native case 3, gainShiftBits==0 branch.
     */
    @Test
    fun setF_S24_3LE_halfGain_expectedResult() {
        val samples = concat(
            packS24(1000000),
            packS24(-1000000),
            packS24(8388607),
            packS24(-8388608),
        )
        val result = applyGain(
            subslotSize = 3, gainShiftBits = 0,
            gainLeft = 0.5f, channelCount = 2,
            samples = samples,
        )
        assertEquals("Set F S24_3LE sample 0", 500000.0, readS24LE(result, 0).toDouble(), 2.0)
        assertEquals("Set F S24_3LE sample 1", -500000.0, readS24LE(result, 3).toDouble(), 2.0)
        assertEquals("Set F S24_3LE sample 2 (int24 max halved)", 4194303.0, readS24LE(result, 6).toDouble(), 2.0)
        assertEquals("Set F S24_3LE sample 3 (int24 min halved)", -4194304.0, readS24LE(result, 9).toDouble(), 2.0)
    }

    /**
     * Set F: S32_LE — double-intermediate multiply, no dither, half gain.
     *
     * gainShiftBits=0 → native case 4, gainShiftBits==0 branch (S32_LE path).
     * S32_LE is exempt from dither per doctrine.
     */
    @Test
    fun setF_S32LE_halfGain_expectedResult() {
        val samples = concat(
            packS32(1000000000),
            packS32(-1000000000),
            packS32(Int.MAX_VALUE),
            packS32(Int.MIN_VALUE),
        )
        val result = applyGain(
            subslotSize = 4, gainShiftBits = 0,
            gainLeft = 0.5f, channelCount = 2,
            samples = samples,
        )
        assertEquals("Set F S32_LE sample 0", 500000000.0, readS32LE(result, 0).toDouble(), 2.0)
        assertEquals("Set F S32_LE sample 1", -500000000.0, readS32LE(result, 4).toDouble(), 2.0)
        assertEquals("Set F S32_LE sample 2 (max halved)", 1073741823.0, readS32LE(result, 8).toDouble(), 2.0)
        assertEquals("Set F S32_LE sample 3 (min halved)", -1073741824.0, readS32LE(result, 12).toDouble(), 2.0)
    }

    /**
     * Set F: S24_IN_32_LSB — gainShiftBits=0; full int32 multiply (sign-extended 24-bit).
     *
     * Native path: case 4, gainShiftBits=0 (S24_IN_32_LSB branch). No pad byte
     * concerns; audio occupies bits[23:0] with sign-extension into bits[31:24].
     */
    @Test
    fun setF_S24In32LSB_halfGain_expectedResult() {
        val samples = concat(
            packS32(1000000),
            packS32(-1000000),
        )
        val result = applyGain(
            subslotSize = 4, gainShiftBits = 0,
            gainLeft = 0.5f, channelCount = 2,
            samples = samples,
        )
        assertEquals("Set F S24_IN_32_LSB sample 0", 500000.0, readS32LE(result, 0).toDouble(), 2.0)
        assertEquals("Set F S24_IN_32_LSB sample 1", -500000.0, readS32LE(result, 4).toDouble(), 2.0)
    }

    // =========================================================================
    // Set G — S24_IN_32 non-saturating boost: arithmetic path coverage
    //
    // Testificator P1: every existing S24_IN_32 boost fixture (Set C) saturates.
    // A regression in the non-clamping arithmetic arm of the gain path would pass
    // all Set C tests. Set G exercises the mid-range path where
    // (effectiveInput * gain) stays within [INT24_MIN+ε, INT24_MAX-ε].
    // =========================================================================

    /**
     * Set G: S24_IN_32 non-saturating boost on a stereo frame (positive + negative).
     *
     * Native path: case 4, gainShiftBits=8. Inputs = ±4000000 (int24 mid-range).
     * gain = 1.5f → expected = ±6000000, well within int24 bounds (±8388607).
     * No saturation fires on either sample. Lower 8 bits (byte0) of each sample
     * must remain 0x00 (zero-pad invariant).
     *
     * Covers the non-clamping arm of the S24_IN_32 gain path on BOTH signs — a
     * regression in mid-range arithmetic would produce a wrong effective value
     * while Set C's saturating fixtures continued to pass. Stereo frame mirrors
     * Set C's `concat(pos, neg)` pattern so the native loop processes a complete
     * frame; the harness/native code requires byte length be a multiple of
     * `subslotSize × channelCount` (= 8 here).
     */
    @Test
    fun setG_S24In32_boost_midRange_noSaturation_padByteZero() {
        // int24 mid-range: 4000000 * 1.5 = 6000000 < 8388607 (int24 max). No saturation.
        // Stereo frame: positive sample (left) + negative sample (right). Matches Set C's
        // concat(pos, neg) pattern so the native loop processes a complete stereo frame.
        val effectiveInput = 4000000
        val gain = 1.5f
        val samples = concat(
            packS24In32Msb(effectiveInput),
            packS24In32Msb(-effectiveInput),
        )
        val result = applyGain(
            subslotSize = 4, gainShiftBits = 8,
            gainLeft = gain, channelCount = 2,
            samples = samples,
        )
        val out0 = readEffectiveS24FromS24In32Msb(result, 0)
        val out1 = readEffectiveS24FromS24In32Msb(result, 4)

        assertEquals(
            "Set G S24_IN_32 positive mid-range boost: expected scalar multiply with no saturation",
            (effectiveInput * gain).toDouble(), out0.toDouble(), 2.0,
        )
        assertEquals(
            "Set G S24_IN_32 negative mid-range boost: expected scalar multiply with no saturation",
            (-effectiveInput * gain).toDouble(), out1.toDouble(), 2.0,
        )
        assertEquals("Set G S24_IN_32: byte0 of sample 0 must be 0x00 (pad byte)", 0, result[0].toInt() and 0xFF)
        assertEquals("Set G S24_IN_32: byte0 of sample 1 must be 0x00 (pad byte)", 0, result[4].toInt() and 0xFF)
    }

    // =========================================================================
    // Channel balance verification (stereo asymmetric gain)
    // =========================================================================

    /**
     * Stereo asymmetric gain: left channel attenuated, right channel at unity.
     *
     * Verifies that per-channel gain selection (i&1 dispatch in ApplyGain) is
     * wired correctly for stereo interleaved samples. Even-indexed samples are
     * left channel; odd-indexed are right.
     */
    @Test
    fun stereo_asymmetricGain_leftAttenuated_rightUnity() {
        // Stereo pair: left=16000, right=16000 (same value for easy assertion)
        val samples = concat(
            packS16(16000),  // sample 0: left
            packS16(16000),  // sample 1: right
        )
        val result = applyGain(
            subslotSize = 2, gainShiftBits = 0,
            gainLeft = 0.5f, gainRight = 1.0f,
            channelCount = 2,
            samples = samples,
        )
        val left  = readS16LE(result, 0)
        val right = readS16LE(result, 2)

        // Left channel: 16000 * 0.5 = 8000
        assertEquals("Stereo: left channel must be attenuated", 8000.0, left.toDouble(), 1.0)
        // Right channel: gain=1.0f triggers unity bypass → passthrough
        assertEquals("Stereo: right channel at unity gain must pass through unchanged", 16000, right)
    }
}
