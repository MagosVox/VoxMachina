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

import com.voxmachinaaudio.player.audio.dither.DitherMode
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Random

/**
 * Rite of the Woven Passage, G2 (the skip fade): [PcmUnpacker] inverts [PcmPacker] on all seven layouts, so the
 * outgoing track's withdrawn wire bytes re-enter the float domain exactly. Pure JVM, no Android.
 *
 * The format map is checked against INDEPENDENT readers (test-local copies of the idiom in the androidTest
 * `NativeGainPathTest`: readS16LE / readS24LE / readS32LE / the effective-value shifts), never against the
 * unpacker's own helpers. Scales are the packer's (32767, 8388607, 2147483647), NOT WavParser's 32768.
 *
 * Each test carries TA1 / TA2 / TA3 (Doctrine/test_attestation_charter.md).
 */
class PcmUnpackerTest {

    private enum class Layout(val format: PayloadFormat, val subslot: Int, val bits: Int) {
        S16(PayloadFormat.S16_LE, 2, 16),
        S24_3(PayloadFormat.S24_3LE, 3, 24),
        S32(PayloadFormat.S32_LE, 4, 32),
        S24_IN_32_MSB(PayloadFormat.S24_IN_32, 4, 24),
        S24_IN_32_LSB(PayloadFormat.S24_IN_32_LSB, 4, 24),
        S16_IN_S24_3(PayloadFormat.S16_IN_S24_3LE, 3, 16),
        S16_IN_4(PayloadFormat.S16_IN_4BYTE_SUBSLOT, 4, 16),
    }

    private fun spec(l: Layout) = StreamSpec(
        sampleRateHz = 48_000, channelCount = 2, subslotSize = l.subslot, bitResolution = l.bits,
        payloadFormat = l.format, endpointAddress = 0x07, feedbackEndpointAddress = 0x81,
        feedbackMaxPacketSize = 4, syncType = SyncType.ASYNCHRONOUS, maxPacketSize = 1024,
    )

    // ---- independent readers (idiom of androidTest NativeGainPathTest) ----

    private fun readS16LE(b: ByteArray, o: Int): Int {
        val unsigned = ((b[o + 1].toInt() and 0xFF) shl 8) or (b[o].toInt() and 0xFF)
        return if (unsigned and 0x8000 != 0) unsigned or -0x10000 else unsigned
    }

    private fun readS24LE(b: ByteArray, o: Int): Int {
        val raw = ((b[o + 2].toInt() and 0xFF) shl 16) or ((b[o + 1].toInt() and 0xFF) shl 8) or (b[o].toInt() and 0xFF)
        return if (raw and 0x800000 != 0) raw or -0x1000000 else raw
    }

    private fun readS32LE(b: ByteArray, o: Int): Int = ByteBuffer.wrap(b, o, 4).order(ByteOrder.LITTLE_ENDIAN).int

    /** The sample's integer code under the layout's justification (the effective value, per the packer's arms). */
    private fun codeAt(l: Layout, b: ByteArray, sampleIndex: Int): Int = when (l) {
        Layout.S16 -> readS16LE(b, sampleIndex * 2)
        Layout.S24_3 -> readS24LE(b, sampleIndex * 3)
        Layout.S32 -> readS32LE(b, sampleIndex * 4)
        Layout.S24_IN_32_MSB -> readS32LE(b, sampleIndex * 4) shr 8
        Layout.S24_IN_32_LSB -> readS24LE(b, sampleIndex * 4)
        Layout.S16_IN_S24_3 -> readS24LE(b, sampleIndex * 3) shr 8
        Layout.S16_IN_4 -> readS32LE(b, sampleIndex * 4) shr 16
    }

    private fun scaleOf(l: Layout): Double = when (l.bits) {
        16 -> 32_767.0
        24 -> 8_388_607.0
        else -> 2_147_483_647.0
    }

    /** pack -> unpack -> pack over [input] (an even number of samples); asserts the two byte images are equal. */
    private fun assertRoundTrip(l: Layout, input: FloatArray, label: String) {
        val s = spec(l)
        val first = ByteArray(input.size / 2 * s.subslotSize * 2)
        PcmPacker.packInto(input, s, first, DitherMode.NONE)
        val back = FloatArray(input.size)
        PcmUnpacker.unpackInto(first, 0, input.size / 2, s, back)
        val second = ByteArray(first.size)
        PcmPacker.packInto(back, s, second, DitherMode.NONE)
        if (!first.contentEquals(second)) {
            val at = first.indices.first { first[it] != second[it] }
            throw AssertionError("$label ${l.name}: byte $at differs (${first[at]} vs ${second[at]}), sample ${at / s.subslotSize}")
        }
    }

    /**
     * TA1 (what tested): For each of the three 16-bit layouts (S16_LE, S16_IN_S24_3LE, S16_IN_4BYTE_SUBSLOT),
     *   EVERY one of the 65536 codes, entered as the float code/32767, survives
     *   pack(NONE) -> unpack -> pack with identical bytes. Fails if an arm's scale, sign extension, pad-byte
     *   position or justification shift in PcmUnpacker differs from PcmPacker's.
     *
     * TA2 (user-observable): The outgoing track's last moments, which a skip withdraws from the transport already
     *   packed, re-enter the mix as the very samples the DAC would have played: no level step, click or
     *   sign flip where the fade begins, on a 16-bit DAC in any of its wire layouts.
     *
     * TA3 (semantics; JVM, exhaustive over the 16-bit code space): Preserves the build lock's "PcmUnpacker must
     *   invert PcmPacker's scales, not WavParser's" (Antecessor (b)). The format map is judged against
     *   independent readers, below; this test judges the round trip. Does not prove the native withdrawal
     *   hands the same bytes (device-run gtest).
     */
    @Test
    fun `every 16-bit code round-trips through pack, unpack and pack in all three 16-bit layouts`() {
        val codes = FloatArray(65_536 * 2) { i -> ((i / 2) - 32_768) / 32_767.0f }
        for (l in listOf(Layout.S16, Layout.S16_IN_S24_3, Layout.S16_IN_4)) assertRoundTrip(l, codes, "all 2^16 codes")
    }

    /**
     * TA1 (what tested): For each 24-bit layout (S24_3LE, S24_IN_32 MSB, S24_IN_32_LSB) EVERY one of the 2^24 codes,
     *   entered as the float code/8388607, survives pack(NONE) -> unpack -> pack with identical bytes (fed in
     *   65536-sample slices). Fails on a wrong scale (e.g. 8388608), a wrong sign extension, a wrong byte offset
     *   in the MSB (shift-by-8) versus LSB (sign-extension byte) justification, or a dropped negative code.
     *
     * TA2 (user-observable): The same as the 16-bit case, for a 24-bit DAC: the skip fade's outgoing tail is
     *   bit-faithful to what the ring held, so the guard-to-fade joint is inaudible.
     *
     * TA3 (semantics; JVM, exhaustive over the 24-bit code space): Preserves Antecessor (b) (the packer's scale,
     *   not WavParser's). The exhaustive sweep is the proof for 24-bit; it does not cover 32-bit (sampled below).
     */
    @Test
    fun `every 24-bit code round-trips through pack, unpack and pack in all three 24-bit layouts`() {
        val slice = 1 shl 16
        val buf = FloatArray(slice)
        for (l in listOf(Layout.S24_3, Layout.S24_IN_32_MSB, Layout.S24_IN_32_LSB)) {
            var code = -8_388_608
            while (code <= 8_388_607) {
                val n = minOf(slice, 8_388_607 - code + 1)
                for (i in 0 until n) buf[i] = (code + i) / 8_388_607.0f
                assertRoundTrip(l, if (n == slice) buf else buf.copyOf(n), "codes from $code")
                code += n
            }
        }
    }

    /**
     * TA1 (what tested): S32_LE: 2 million seeded-random floats in [-1, 1], plus the edges (0, +-1, +-2^-8, 1 and -1
     *   one ulp inside, 1e-9), survive pack -> unpack -> pack with identical bytes; and the unpacked float of a
     *   packed edge equals the double quotient q / 2147483647 rounded to float. Fails if the unpacker divides in
     *   float (the packer multiplies in double) or uses 2^31.
     *
     * TA2 (user-observable): A 32-bit DAC's outgoing tail in a skip fade is the ring's own signal, without a
     *   one-LSB-class offset or a full-scale step.
     *
     * TA3 (semantics; JVM, sampled not exhaustive: 2^32 codes are not enumerable here, and a float carries only 24
     *   bits so the contract is the float-origin round trip, which the arithmetic of the two scales guarantees
     *   for every float). Preserves Antecessor (b).
     */
    @Test
    fun `S32_LE floats round-trip through pack, unpack and pack`() {
        val rnd = Random(0x5EED)
        val slice = 1 shl 16
        val buf = FloatArray(slice)
        repeat(30) {
            for (i in 0 until slice) buf[i] = (rnd.nextDouble() * 2.0 - 1.0).toFloat()
            assertRoundTrip(Layout.S32, buf, "random")
        }
        val edges = floatArrayOf(
            0f, 0f, 1f, -1f, 1f / 256f, -1f / 256f, Math.nextDown(1f), -Math.nextDown(1f), 1e-9f, -1e-9f,
            Math.ulp(1f), -Math.ulp(1f),
        )
        assertRoundTrip(Layout.S32, edges, "edges")

        val s = spec(Layout.S32)
        val one = ByteArray(8)
        PcmPacker.packInto(floatArrayOf(0.123456789f, -0.987654321f), s, one, DitherMode.NONE)
        val out = FloatArray(2)
        PcmUnpacker.unpackInto(one, 0, 1, s, out)
        assertEquals((readS32LE(one, 0).toDouble() / 2_147_483_647.0).toFloat(), out[0], 0f)
        assertEquals((readS32LE(one, 4).toDouble() / 2_147_483_647.0).toFloat(), out[1], 0f)
    }

    /**
     * TA1 (what tested): For all seven layouts, on a 4096-frame stereo block of mixed-sign floats packed by the real
     *   packer, each unpacked float equals (integer code read by an INDEPENDENT reader) / (the layout's scale:
     *   32767, 8388607 or 2147483647) exactly, and codes beyond the 16-bit/24-bit range are impossible
     *   (|code| <= 32768 / 8388608). This is the format map: the justification shift (>>8 for S24_IN_32 MSB and
     *   S16_IN_S24_3LE, >>16 for the 4-byte subslot), the pad bytes ignored, the LSB sign byte ignored.
     *
     * TA2 (user-observable): The fade starts at the tail's true level on every wire layout a DAC can ask for.
     *
     * TA3 (semantics; JVM): Preserves Antecessor (b); the readers are the androidTest oracle's idiom, so a
     *   misreading in PcmUnpacker cannot hide behind a symmetric misreading in the packer's own test.
     */
    @Test
    fun `the format map matches independent readers on all seven layouts`() {
        val rnd = Random(7)
        val input = FloatArray(4096 * 2) { (rnd.nextDouble() * 1.6 - 0.8).toFloat() }
        for (l in Layout.values()) {
            val s = spec(l)
            val bytes = ByteArray(4096 * 2 * l.subslot)
            PcmPacker.packInto(input, s, bytes, DitherMode.NONE)
            val out = FloatArray(input.size)
            PcmUnpacker.unpackInto(bytes, 0, 4096, s, out)
            for (i in out.indices) {
                val code = codeAt(l, bytes, i)
                val expect = if (l == Layout.S32) (code.toDouble() / scaleOf(l)).toFloat() else code / scaleOf(l).toFloat()
                assertEquals("${l.name} sample $i", expect, out[i], 0f)
            }
        }
    }

    /**
     * TA1 (what tested): Unpacking from a nonzero byte offset reads the right frames; a direct BIG-ENDIAN
     *   ByteBuffer gives the same floats as the array (reads are byte-wise, byte-order independent) and its position
     *   and limit are untouched; an undersized output array and the DoP and DSD_RAW formats throw
     *   IllegalArgumentException. Hand figure: S16 frame (16384, -16384) is (0.5000153, -0.5000153) = +-16384/32767.
     *
     * TA2 (user-observable): The segment the native withdrawal fills (a direct buffer) is read in place, at the
     *   right frame, so the fade mixes the right audio and a bad call fails loudly rather than playing noise.
     *
     * TA3 (semantics; JVM): Preserves the no-allocation, absolute-index contract of the unpacker and the rule that
     *   DoP is never float-unpacked (it is a byte-branch format, S = 0).
     */
    @Test
    fun `offsets, direct big-endian buffers, undersized outputs and non-PCM formats`() {
        val s = spec(Layout.S16)
        val bytes = ByteArray(16)
        bytes[8] = (16384 and 0xFF).toByte(); bytes[9] = (16384 shr 8).toByte()
        bytes[10] = ((-16384) and 0xFF).toByte(); bytes[11] = ((-16384) shr 8 and 0xFF).toByte()
        val out = FloatArray(2)
        PcmUnpacker.unpackInto(bytes, 8, 1, s, out)
        assertEquals(16384 / 32_767.0f, out[0], 0f)
        assertEquals(-16384 / 32_767.0f, out[1], 0f)

        val direct = ByteBuffer.allocateDirect(16).order(ByteOrder.BIG_ENDIAN)
        direct.put(bytes).position(3).limit(12)
        val out2 = FloatArray(2)
        PcmUnpacker.unpackInto(direct, 8, 1, s, out2)
        assertArrayEquals(out, out2, 0f)
        assertEquals(3, direct.position()); assertEquals(12, direct.limit())

        var threw = false
        try { PcmUnpacker.unpackInto(bytes, 0, 2, s, FloatArray(3)) } catch (_: IllegalArgumentException) { threw = true }
        assertTrue("an undersized output must be refused", threw)
        for (f in listOf(PayloadFormat.DOP_24, PayloadFormat.DSD_RAW)) {
            val dsd = s.copy(payloadFormat = f)
            threw = false
            try { PcmUnpacker.unpackInto(bytes, 0, 1, dsd, FloatArray(2)) } catch (_: IllegalArgumentException) { threw = true }
            assertTrue("$f must be refused", threw)
        }
    }
}
