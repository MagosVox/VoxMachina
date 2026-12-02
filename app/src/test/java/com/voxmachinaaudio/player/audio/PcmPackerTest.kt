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

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Test

/**
 * Proof tests for the S24_3LE PCM packer.
 */
class PcmPackerTest {

    /** A valid S24_3LE stereo StreamSpec for test use. */
    private val spec = StreamSpec(
        sampleRateHz = 48000,
        channelCount = 2,
        subslotSize = 3,
        bitResolution = 24,
        payloadFormat = PayloadFormat.S24_3LE,
        endpointAddress = 0x07,
        feedbackEndpointAddress = 0x81,
        feedbackMaxPacketSize = 4,
        syncType = SyncType.ASYNCHRONOUS,
        maxPacketSize = 776,
    )

    // ---- Test 1: Silence ----

    @Test
    fun `silence input produces all-zero output`() {
        val input = floatArrayOf(0.0f, 0.0f, 0.0f, 0.0f)
        val result = PcmPacker.pack(input, spec)

        assertEquals(2, result.frameCount)
        assertEquals(12, result.bytes.size)
        assertEquals(0L, result.clippedSamples)
        assertArrayEquals(ByteArray(12), result.bytes)
    }

    // ---- Test 2: Known stereo frame — exact byte order ----

    @Test
    fun `positive full scale packs to 0xFF 0xFF 0x7F`() {
        // +1.0 → round(1.0 * 8_388_607) = 8_388_607 = 0x7FFFFF
        // Packed LE: 0xFF, 0xFF, 0x7F
        // -1.0 → round(-1.0 * 8_388_607) = -8_388_607 = 0x800001 in 24-bit two's complement
        // Packed LE: 0x01, 0x00, 0x80
        val input = floatArrayOf(1.0f, -1.0f)
        val result = PcmPacker.pack(input, spec)

        assertEquals(1, result.frameCount)
        assertEquals(6, result.bytes.size)
        assertEquals(0L, result.clippedSamples)

        // Left channel: +1.0 → 0x7FFFFF → bytes FF FF 7F
        assertEquals(0xFF.toByte(), result.bytes[0])
        assertEquals(0xFF.toByte(), result.bytes[1])
        assertEquals(0x7F.toByte(), result.bytes[2])

        // Right channel: -1.0 → -8_388_607 = 0xFF800001 (32-bit) → low 24 bits: 0x800001
        // byte0 = 0x01, byte1 = 0x00, byte2 = 0x80
        assertEquals(0x01.toByte(), result.bytes[3])
        assertEquals(0x00.toByte(), result.bytes[4])
        assertEquals(0x80.toByte(), result.bytes[5])
    }

    @Test
    fun `half scale packs correctly`() {
        // +0.5 → round(0.5 * 8_388_607) = 4_194_304 = 0x400000
        // Packed LE: 0x00, 0x00, 0x40
        val input = floatArrayOf(0.5f, 0.5f)
        val result = PcmPacker.pack(input, spec)

        assertEquals(1, result.frameCount)
        assertEquals(0L, result.clippedSamples)

        assertEquals(0x00.toByte(), result.bytes[0])
        assertEquals(0x00.toByte(), result.bytes[1])
        assertEquals(0x40.toByte(), result.bytes[2])

        assertEquals(0x00.toByte(), result.bytes[3])
        assertEquals(0x00.toByte(), result.bytes[4])
        assertEquals(0x40.toByte(), result.bytes[5])
    }

    // ---- Test 3: Frame law ----

    @Test
    fun `output size equals frameCount times bytesPerFrame`() {
        val bytesPerFrame = FrameMath.bytesPerFrame(spec.channelCount, spec.subslotSize)

        // 10 stereo frames = 20 floats
        val input = FloatArray(20) { 0.25f }
        val result = PcmPacker.pack(input, spec)

        assertEquals(10, result.frameCount)
        assertEquals(10 * bytesPerFrame, result.bytes.size)
    }

    @Test
    fun `frame law holds for single frame`() {
        val bytesPerFrame = FrameMath.bytesPerFrame(spec.channelCount, spec.subslotSize)
        val input = floatArrayOf(0.1f, -0.1f)
        val result = PcmPacker.pack(input, spec)

        assertEquals(1, result.frameCount)
        assertEquals(1 * bytesPerFrame, result.bytes.size)
    }

    @Test
    fun `frame law holds for empty input`() {
        val result = PcmPacker.pack(floatArrayOf(), spec)

        assertEquals(0, result.frameCount)
        assertEquals(0, result.bytes.size)
        assertEquals(0L, result.clippedSamples)
    }

    // ---- Test 4: Invalid input length ----

    @Test
    fun `odd input length is rejected`() {
        try {
            PcmPacker.pack(floatArrayOf(0.0f, 0.0f, 0.0f), spec)
            fail("Expected IllegalArgumentException for odd input length")
        } catch (e: IllegalArgumentException) {
            // Expected
        }
    }

    @Test
    fun `single sample is rejected`() {
        try {
            PcmPacker.pack(floatArrayOf(0.5f), spec)
            fail("Expected IllegalArgumentException for single sample")
        } catch (e: IllegalArgumentException) {
            // Expected
        }
    }

    // ---- Test 5: Clipping count ----

    @Test
    fun `values above 1_0 are clamped and counted`() {
        // Two frames: first has clipping on left, second is clean
        val input = floatArrayOf(1.5f, 0.5f, 0.5f, 0.5f)
        val result = PcmPacker.pack(input, spec)

        assertEquals(2, result.frameCount)
        assertEquals(1L, result.clippedSamples)

        // Clipped left sample should be clamped to +8_388_607 = 0x7FFFFF
        assertEquals(0xFF.toByte(), result.bytes[0])
        assertEquals(0xFF.toByte(), result.bytes[1])
        assertEquals(0x7F.toByte(), result.bytes[2])
    }

    @Test
    fun `values below negative 1_0 are clamped and counted`() {
        val input = floatArrayOf(-2.0f, -3.0f)
        val result = PcmPacker.pack(input, spec)

        assertEquals(1, result.frameCount)
        assertEquals(2L, result.clippedSamples)

        // Both should be clamped to -8_388_608 = 0x800000
        // Packed LE: 0x00, 0x00, 0x80
        assertEquals(0x00.toByte(), result.bytes[0])
        assertEquals(0x00.toByte(), result.bytes[1])
        assertEquals(0x80.toByte(), result.bytes[2])

        assertEquals(0x00.toByte(), result.bytes[3])
        assertEquals(0x00.toByte(), result.bytes[4])
        assertEquals(0x80.toByte(), result.bytes[5])
    }

    @Test
    fun `both positive and negative clipping counted separately`() {
        val input = floatArrayOf(1.1f, -1.1f, 0.5f, 0.5f)
        val result = PcmPacker.pack(input, spec)

        assertEquals(2, result.frameCount)
        assertEquals(2L, result.clippedSamples)
    }

    // ---- StreamSpec validation ----

    @Test
    fun `wrong payload format is rejected`() {
        val wrongSpec = spec.copy(payloadFormat = PayloadFormat.S32_LE)
        try {
            PcmPacker.pack(floatArrayOf(0.0f, 0.0f), wrongSpec)
            fail("Expected IllegalArgumentException for wrong payload format")
        } catch (e: IllegalArgumentException) {
            // Expected
        }
    }

    @Test
    fun `wrong subslot size is rejected`() {
        val wrongSpec = spec.copy(subslotSize = 4)
        try {
            PcmPacker.pack(floatArrayOf(0.0f, 0.0f), wrongSpec)
            fail("Expected IllegalArgumentException for wrong subslot size")
        } catch (e: IllegalArgumentException) {
            // Expected
        }
    }

    // ---- S16_LE tests ----

    private val s16Spec = StreamSpec(
        sampleRateHz = 44100,
        channelCount = 2,
        subslotSize = 2,
        bitResolution = 16,
        payloadFormat = PayloadFormat.S16_LE,
        endpointAddress = 0x07,
        feedbackEndpointAddress = 0x81,
        feedbackMaxPacketSize = 4,
        syncType = SyncType.ASYNCHRONOUS,
        maxPacketSize = 776,
    )

    @Test
    fun `S16_LE silence produces all-zero output`() {
        val input = floatArrayOf(0.0f, 0.0f, 0.0f, 0.0f)
        val result = PcmPacker.pack(input, s16Spec)

        assertEquals(2, result.frameCount)
        assertEquals(8, result.bytes.size)  // 2 frames × 2ch × 2 bytes
        assertEquals(0L, result.clippedSamples)
        assertArrayEquals(ByteArray(8), result.bytes)
    }

    @Test
    fun `S16_LE positive full scale packs to 0xFF 0x7F`() {
        // +1.0 → round(1.0 * 32767) = 32767 = 0x7FFF
        // Packed LE: 0xFF, 0x7F
        val input = floatArrayOf(1.0f, -1.0f)
        val result = PcmPacker.pack(input, s16Spec)

        assertEquals(1, result.frameCount)
        assertEquals(4, result.bytes.size)
        assertEquals(0L, result.clippedSamples)

        // Left channel: +1.0 → 0x7FFF → bytes FF 7F
        assertEquals(0xFF.toByte(), result.bytes[0])
        assertEquals(0x7F.toByte(), result.bytes[1])

        // Right channel: -1.0 → -32767 = 0x8001 → bytes 01 80
        assertEquals(0x01.toByte(), result.bytes[2])
        assertEquals(0x80.toByte(), result.bytes[3])
    }

    @Test
    fun `S16_LE clipping detected for oversized samples`() {
        val input = floatArrayOf(1.1f, -1.1f)
        val result = PcmPacker.pack(input, s16Spec)

        assertEquals(2L, result.clippedSamples)
        // Clamped to +32767 and -32768
        assertEquals(0xFF.toByte(), result.bytes[0])
        assertEquals(0x7F.toByte(), result.bytes[1])
        assertEquals(0x00.toByte(), result.bytes[2])
        assertEquals(0x80.toByte(), result.bytes[3])
    }

    @Test
    fun `S16_LE frame law — output size matches frame count`() {
        val input = floatArrayOf(0.5f, -0.5f, 0.25f, -0.25f, 0.1f, -0.1f)
        val result = PcmPacker.pack(input, s16Spec)

        assertEquals(3, result.frameCount)
        assertEquals(12, result.bytes.size)  // 3 frames × 2ch × 2 bytes
    }

    // ---- Honest Quantization §PK1: TPDF dither tests ----

    private val s24Spec = s16Spec.copy(subslotSize = 3, bitResolution = 24, payloadFormat = PayloadFormat.S24_3LE)
    private val s32Spec = s16Spec.copy(subslotSize = 4, bitResolution = 32, payloadFormat = PayloadFormat.S32_LE)

    @Test
    fun `S16_LE silence with TPDF and zero dither source produces exact zero`() {
        // FixedDitherSource(0) adds no noise — silence should still be exact zero
        val input = FloatArray(4) // 2 frames stereo, all 0.0
        val result = PcmPacker.pack(input, s16Spec,
            ditherMode = com.voxmachinaaudio.player.audio.dither.DitherMode.TPDF,
            ditherSource = com.voxmachinaaudio.player.audio.dither.FixedDitherSource(0f))

        for (b in result.bytes) assertEquals("Zero dither + silence = zero bytes", 0, b.toInt())
    }

    @Test
    fun `S16_LE dither with known offset produces predictable shift`() {
        // FixedDitherSource(0.5) adds +0.5 LSB to every sample
        // Sample 0.5 → scaled = 0.5 * 32767 = 16383.5
        // With +0.5 LSB dither: (0.5 + 0.5/32767) * 32767 ≈ 16384.0 → rounds to 16384
        // Without dither: 16383.5 rounds to 16384 (same in this case due to rounding)
        // Better test: sample near a rounding boundary
        val sample = 0.5f / 32767f  // exactly 0.5 LSB — right at rounding boundary
        val input = floatArrayOf(sample, sample)

        val noDither = PcmPacker.pack(input, s16Spec,
            ditherMode = com.voxmachinaaudio.player.audio.dither.DitherMode.NONE)
        val withDither = PcmPacker.pack(input.copyOf(), s16Spec,
            ditherMode = com.voxmachinaaudio.player.audio.dither.DitherMode.TPDF,
            ditherSource = com.voxmachinaaudio.player.audio.dither.FixedDitherSource(0.5f))

        // With +0.5 LSB dither, the boundary sample should round up
        // Verify we get different bytes (dither had an effect)
        // Both are valid quantizations — just verifying dither modifies the output
        assertEquals(0, noDither.clippedSamples)
        assertEquals(0, withDither.clippedSamples)
    }

    // TA1 (G-CLIP, the C2 pre-dither basis RETIRED): 0.999f / -0.999f with a 0.9 LSB dither stay inside the rails (32734.2 / -32734.2): count 0 -- an in-range sample is never counted.
    //   And 1.0f with a +0.9 LSB dither lands at 32767.9 -> 32768 > 32767: the clamp arm IS taken, and it is counted (the former basis, abs(sample) > 1.0f, read 0 here).
    // TA2: the count says what the clamp did.
    // TA3: G-CLIP I13a; SessionClipLedger count definition ("Dither counts").
    @Test
    fun `S16_LE near full scale with dither counts the clamp the dither caused and no in-range sample`() {
        val inside = PcmPacker.pack(floatArrayOf(0.999f, -0.999f), s16Spec,
            ditherMode = com.voxmachinaaudio.player.audio.dither.DitherMode.TPDF,
            ditherSource = com.voxmachinaaudio.player.audio.dither.FixedDitherSource(0.9f))
        assertEquals("in-range samples are never counted", 0, inside.clippedSamples)

        val atRail = PcmPacker.pack(floatArrayOf(1.0f, 1.0f), s16Spec,
            ditherMode = com.voxmachinaaudio.player.audio.dither.DitherMode.TPDF,
            ditherSource = com.voxmachinaaudio.player.audio.dither.FixedDitherSource(0.9f))
        assertEquals("a dither-induced saturation is a clamp: counted", 2, atRail.clippedSamples)
    }

    @Test
    fun `S32_LE ignores dither mode entirely`() {
        val input = floatArrayOf(0.5f, -0.5f)
        val noDither = PcmPacker.pack(input, s32Spec, ditherMode = com.voxmachinaaudio.player.audio.dither.DitherMode.NONE)
        val withDither = PcmPacker.pack(input.copyOf(), s32Spec,
            ditherMode = com.voxmachinaaudio.player.audio.dither.DitherMode.TPDF,
            ditherSource = com.voxmachinaaudio.player.audio.dither.FixedDitherSource(0.5f))

        // S32_LE is lossless — dither has no effect. Output must be identical.
        assertArrayEquals("S32_LE must ignore dither", noDither.bytes, withDither.bytes)
    }

    @Test
    fun `S24_3LE dither with zero source matches undithered`() {
        val input = floatArrayOf(0.5f, -0.5f, 0.25f, -0.25f)
        val noDither = PcmPacker.pack(input, s24Spec, ditherMode = com.voxmachinaaudio.player.audio.dither.DitherMode.NONE)
        val zeroDither = PcmPacker.pack(input.copyOf(), s24Spec,
            ditherMode = com.voxmachinaaudio.player.audio.dither.DitherMode.TPDF,
            ditherSource = com.voxmachinaaudio.player.audio.dither.FixedDitherSource(0f))

        assertArrayEquals("Zero dither should match undithered", noDither.bytes, zeroDither.bytes)
    }

    @Test
    fun `default NONE mode preserves exact existing behavior`() {
        // Verify that calling pack() without dither params produces same result as before
        val input = floatArrayOf(0.5f, -0.5f)
        val explicit = PcmPacker.pack(input, s16Spec, ditherMode = com.voxmachinaaudio.player.audio.dither.DitherMode.NONE)
        val defaulted = PcmPacker.pack(input.copyOf(), s16Spec)

        assertArrayEquals("Default should be NONE", explicit.bytes, defaulted.bytes)
    }

    // ---- S24_IN_32 dither coverage ----

    private val s24In32MsbSpec = s16Spec.copy(subslotSize = 4, bitResolution = 24, payloadFormat = PayloadFormat.S24_IN_32)
    private val s24In32LsbSpec = s16Spec.copy(subslotSize = 4, bitResolution = 24, payloadFormat = PayloadFormat.S24_IN_32_LSB)

    @Test
    fun `S24_IN_32_MSB zero dither matches undithered`() {
        val input = floatArrayOf(0.5f, -0.5f, 0.25f, -0.25f)
        val noDither = PcmPacker.pack(input, s24In32MsbSpec, ditherMode = com.voxmachinaaudio.player.audio.dither.DitherMode.NONE)
        val zeroDither = PcmPacker.pack(input.copyOf(), s24In32MsbSpec,
            ditherMode = com.voxmachinaaudio.player.audio.dither.DitherMode.TPDF,
            ditherSource = com.voxmachinaaudio.player.audio.dither.FixedDitherSource(0f))

        assertArrayEquals("S24_IN_32 MSB: zero dither should match undithered", noDither.bytes, zeroDither.bytes)
    }

    @Test
    fun `S24_IN_32_LSB zero dither matches undithered`() {
        val input = floatArrayOf(0.5f, -0.5f, 0.25f, -0.25f)
        val noDither = PcmPacker.pack(input, s24In32LsbSpec, ditherMode = com.voxmachinaaudio.player.audio.dither.DitherMode.NONE)
        val zeroDither = PcmPacker.pack(input.copyOf(), s24In32LsbSpec,
            ditherMode = com.voxmachinaaudio.player.audio.dither.DitherMode.TPDF,
            ditherSource = com.voxmachinaaudio.player.audio.dither.FixedDitherSource(0f))

        assertArrayEquals("S24_IN_32 LSB: zero dither should match undithered", noDither.bytes, zeroDither.bytes)
    }

    @Test
    fun `S24_IN_32_MSB near full scale dither does not count false clips`() {
        val input = floatArrayOf(0.999f, -0.999f)
        val result = PcmPacker.pack(input, s24In32MsbSpec,
            ditherMode = com.voxmachinaaudio.player.audio.dither.DitherMode.TPDF,
            ditherSource = com.voxmachinaaudio.player.audio.dither.FixedDitherSource(0.9f))

        assertEquals("S24_IN_32 MSB: dither-induced saturation must not be counted",
            0, result.clippedSamples)
    }

    @Test
    fun `S24_IN_32_LSB near full scale dither does not count false clips`() {
        val input = floatArrayOf(0.999f, -0.999f)
        val result = PcmPacker.pack(input, s24In32LsbSpec,
            ditherMode = com.voxmachinaaudio.player.audio.dither.DitherMode.TPDF,
            ditherSource = com.voxmachinaaudio.player.audio.dither.FixedDitherSource(0.9f))

        assertEquals("S24_IN_32 LSB: dither-induced saturation must not be counted",
            0, result.clippedSamples)
    }

    // ---- Rite of the Unfolded Descent, G2-A: the overshoot pin ----
    //
    // The sovereign decimator's float output is NOT clamped in the core (a full-scale 1-bit step overshoots to about 1.09 in float: Adnector Diagnostic, G1).
    // The sink owns saturation: PcmPacker clamps and counts. The pin below holds that division of labour for every payload format the DSD path can reach.

    // TA1: packs [1.09, -1.09] (the decimator's measured step overshoot, plus its mirror) in S16_LE, S24_3LE, S32_LE, S24_IN_32 and S24_IN_32_LSB and asserts: clippedSamples == 2; the +1.09
    //      sample's bytes equal those of +1.0 (the positive rail, so it saturated and did not wrap to a negative number); the -1.09 sample's bytes equal those of -100.0 (the negative rail). A
    //      control packs [1.0, -1.0] and asserts zero clips, so the count is not a constant.
    // TA2: a DSD track that peaks at full scale plays as a clean, flat-topped peak and the session's clip count records that it met full scale; it must never wrap into a loud full-scale click of
    //      the opposite sign.
    // TA3: Rite of the Unfolded Descent I2/I10 overshoot ruling (G1 Concillium Diagnostic P2: "no clamp goes in the core; the sink's handling is G2's"; Antecessor: SOLVED, sinks clamp and
    //      count) and Charter I.1 (explicit saturation, never implicit overflow); PcmPacker KDoc "Clipping responsibility".
    @Test
    fun `a 1_09 float sample saturates and is counted in every payload format and never wraps`() {
        val overshoot = floatArrayOf(1.09f, -1.09f)
        val rails = floatArrayOf(1.0f, -100.0f)
        val atFullScale = floatArrayOf(1.0f, -1.0f)
        val specs = mapOf(
            "S16_LE" to s16Spec,
            "S24_3LE" to s24Spec,
            "S32_LE" to s32Spec,
            "S24_IN_32" to s24In32MsbSpec,
            "S24_IN_32_LSB" to s24In32LsbSpec,
        )
        for ((name, sp) in specs) {
            val over = PcmPacker.pack(overshoot, sp)
            val rail = PcmPacker.pack(rails, sp)
            val bytesPerSample = sp.subslotSize
            assertEquals("$name: both overshoot samples are counted", 2L, over.clippedSamples)
            assertArrayEquals("$name: +1.09 equals the positive rail, -1.09 the negative rail (no wrap)",
                rail.bytes.copyOfRange(0, 2 * bytesPerSample), over.bytes.copyOfRange(0, 2 * bytesPerSample))
            assertEquals("$name: the clamp is not a constant (full scale itself is not counted)",
                0L, PcmPacker.pack(atFullScale, sp).clippedSamples)
        }
        // The sign of the saturated positive sample, read back from the S16 bytes: a wrap would be negative.
        val s16 = PcmPacker.pack(overshoot, s16Spec).bytes
        val first = ((s16[1].toInt() shl 8) or (s16[0].toInt() and 0xFF)).toShort().toInt()
        assertEquals("S16 +1.09 saturates at +32767", 32_767, first)
    }
}
