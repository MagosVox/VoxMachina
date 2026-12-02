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

package com.voxmachinaaudio.player.audio.dsd

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Rite of the Shaped Bit, G4 prerequisite P-1 (F1): the INSTANCE JNI surface of the modulator
 * ([DsdModulatorBridge]: `nativeCreate`, `process`, `finish`, `close`) reproduces the host golden streams on the
 * device it runs on. It is the on-device twin of the native host test `DsdModulatorGolden.StreamDigestIsTheDesignedStream`
 * (`dsd_modulator_tests.cpp`, `DesignedStream`): the same designed stream, the same lengths, the same md5s.
 *
 * Needs `libvoxmachina_secundus_transport.so`, so it lives in `androidTest/` (the JVM cannot load Android native
 * libraries). The emulator is x86_64 and so witnesses the instance JNI surface, not arm64; the arm64 witness is the
 * device leg (runbook S15), which runs this same class on each phone.
 *
 * THE INPUT IS PROVEN BEFORE THE OUTPUT. The designed input is `float(10^(-6/20) * sin(2 pi 1000 i / 44100))`, 2.5 s
 * at 44.1 kHz, and `sin` is the one libm-touched quantity in the stream (the 44.1 kHz-family unit itself uses no libm).
 * Host libm and ART's `Math.sin` may differ by an ulp; [StrictMath] is specified as fdlibm, which is the reason it is
 * used. So the input is generated with [StrictMath], and the md5 of its float32 little-endian bytes ([INPUT_MD5]) is
 * asserted BEFORE any output digest. [INPUT_MD5] is the digest the host gtest
 * `DsdModulatorGolden.DesignedInputDigestIsPinned` pins over the host's own `std::sin`, so host libm and fdlibm are
 * proven equal on all 110 250 samples. A difference in StrictMath on arm64 would fail safe: as an INPUT-digest
 * mismatch, never misread as a modulator mismatch. S15 passed on arm64 on 2026-10-25, so the input digest matched
 * there.
 *
 * CHUNKING. The feed mirrors the production reader ([ModulatingDsdByteReader]): at most one 10 ms cap of source
 * frames and one 10 ms cap of output bytes per native call, the unconsumed remainder carried to the next call. The
 * bytes of a unit do not depend on how the input is cut into calls or how the output budget is cut: that is pinned on
 * the host by `DsdModulatorLayout.ChunkingInvarianceAndPlanarCompaction` (input blocks of 7 vs 2048 frames, budgets
 * of 5 vs 4096 bytes, mono vs stereo, three source rates, byte-for-byte, at DSD128), so any chunk size is lawful and
 * the host golden's own plan-sized feed need not be mirrored. The pin is at one target; the digest equality below, at
 * all five targets, is the end-to-end proof of it.
 *
 * Attestation standard: `Doctrine/test_attestation_charter.md`.
 */
@RunWith(AndroidJUnit4::class)
class DsdModulatorInstanceGoldenTest {

    /**
     * TA1 (what tested): Generates the designed input with [StrictMath] (110 250 float32 samples) and asserts the md5 of
     *   its little-endian bytes equals [INPUT_MD5], the digest the host gtest pins over the host's `std::sin`.
     * TA2 (user-observable): The test that compares a phone's DSD bits with the design host's can only blame the
     *   phone's modulator for a difference in the bits when the audio fed to it was the same audio; a listener's
     *   result is never an artifact of which libm rounded a sample of the test tone.
     * TA3 (semantics): `charter.I` (no "probably fine" across the Kotlin/native seam): the golden comparison is valid
     *   only over a proven-identical input. Pairs with the host `DsdModulatorGolden.DesignedInputDigestIsPinned`.
     */
    @Test
    fun designedInputIsBitIdenticalToTheHostInput() {
        val input = designedInput()
        assertEquals(DESIGNED_FRAMES, input.size)
        assertEquals("the designed input differs from the host's", INPUT_MD5, inputMd5(input))
    }

    /**
     * TA1 (what tested): Runs the designed stream (mono unit, 44.1 kHz source, [StrictMath] input, 10 ms feed, then
     *   `finish` until done) through [DsdModulatorBridge] to DSD64 and asserts, input digest first, that the byte count
     *   is 883 465, the md5 of the bytes in delivery order is `5a8612f4aad3ebaf8b2f7f3de475510c`, and the overload,
     *   clip and non-finite counters are 0.
     * TA2 (user-observable): The DSD64 bits reaching a listener's DAC from this device's native build of the modulator
     *   are the bits the design was proven on (a 1 kHz tone at -6 dBFS, no loop overload, no clamped step), not bits a
     *   different compiler, fused multiply-add or libm on this CPU turned into a different, unproven stream.
     * TA3 (semantics): The host golden `DsdModulatorGolden.StreamDigestIsTheDesignedStream` (campaign F-AA / F-AB: the
     *   literals reach the loop exactly, the arithmetic is never re-associated or fused; `-ffp-contract=off` is the
     *   load-bearing flag); the arm64 witness that golden defers to the G4 runbook (S15).
     */
    @Test
    fun dsd64StreamEqualsTheHostGolden() = assertDesignedStream(DSD64_HZ, 883_465, "5a8612f4aad3ebaf8b2f7f3de475510c")

    /**
     * TA1 (what tested): As [dsd64StreamEqualsTheHostGolden], to DSD128: 1 766 929 bytes, md5
     *   `e909d871fd07f9cc1bd47414697dec77`, 0 overloads, clips and non-finite.
     * TA2 (user-observable): The DSD128 bits reaching a listener's DAC from this device are the bits the design was
     *   proven on (this loop is the one that tolerates about 1-2 ulp of coefficient error).
     * TA3 (semantics): The host golden, DSD128 row (the ruled F-AH / F-AI row); S15 of the G4 runbook.
     */
    @Test
    fun dsd128StreamEqualsTheHostGolden() = assertDesignedStream(DSD128_HZ, 1_766_929, "e909d871fd07f9cc1bd47414697dec77")

    /**
     * TA1 (what tested): As [dsd64StreamEqualsTheHostGolden], to DSD256: 3 533 888 bytes, md5
     *   `c32f751210a18f94b6bb5dda0762366f`, 0 overloads, clips and non-finite.
     * TA2 (user-observable): The DSD256 bits reaching a listener's DAC from this device are the bits the design was
     *   proven on.
     * TA3 (semantics): The host golden, DSD256 row; S15 of the G4 runbook.
     */
    @Test
    fun dsd256StreamEqualsTheHostGolden() = assertDesignedStream(DSD256_HZ, 3_533_888, "c32f751210a18f94b6bb5dda0762366f")

    /**
     * TA1 (what tested): As [dsd64StreamEqualsTheHostGolden], to DSD512: 7 067 774 bytes, md5
     *   `796826eaac192d638ae1b109a54740fc`, 0 overloads, clips and non-finite.
     * TA2 (user-observable): The DSD512 bits reaching a listener's DAC from this device are the bits the design was
     *   proven on.
     * TA3 (semantics): The host golden, DSD512 row; S15 of the G4 runbook.
     */
    @Test
    fun dsd512StreamEqualsTheHostGolden() = assertDesignedStream(DSD512_HZ, 7_067_774, "796826eaac192d638ae1b109a54740fc")

    /**
     * TA1 (what tested): As [dsd64StreamEqualsTheHostGolden], to DSD1024: 14 135 548 bytes, md5
     *   `288fd2ccb27e2680a8d483cd2ef37b0c`, 0 overloads, clips and non-finite.
     * TA2 (user-observable): The DSD1024 bits reaching a listener's DAC from this device are the bits the design was
     *   proven on (the flagship rate, the one with the thinnest cost margin: a fidelity difference here would be heard
     *   at the rate the listener chose for the best sound).
     * TA3 (semantics): The host golden, DSD1024 row (F-AF / N6); S15 of the G4 runbook.
     */
    @Test
    fun dsd1024StreamEqualsTheHostGolden() = assertDesignedStream(DSD1024_HZ, 14_135_548, "288fd2ccb27e2680a8d483cd2ef37b0c")

    private fun assertDesignedStream(targetRateHz: Int, expectedBytes: Int, expectedMd5: String) {
        val input = designedInput()
        // The input first: an input mismatch must never be read as a modulator mismatch.
        assertEquals("the designed input differs from the host's; the output digest below would be meaningless", INPUT_MD5, inputMd5(input))

        val md5 = MessageDigest.getInstance("MD5")
        var totalBytes = 0L
        var overloads = -1L
        var clips = -1L
        var nonFinite = -1L
        DsdModulatorBridge(SOURCE_RATE_HZ, targetRateHz, 1).use { unit ->
            val capFrames = SOURCE_RATE_HZ / FEED_CAP_DIVISOR
            val capBytes = targetRateHz / 8 / FEED_CAP_DIVISOR
            val pending = FloatArray(capFrames)
            val out = ByteArray(capBytes)
            var fed = 0
            var pendingFrames = 0
            while (fed < input.size || pendingFrames > 0) {
                if (pendingFrames == 0) {
                    pendingFrames = minOf(capFrames, input.size - fed)
                    System.arraycopy(input, fed, pending, 0, pendingFrames)
                    fed += pendingFrames
                }
                val r = unit.process(pending, pendingFrames, out, capBytes)
                check(r.framesConsumed > 0 || r.bytesPerChannel > 0) { "the unit made no progress on $pendingFrames frames" }
                md5.update(out, 0, r.bytesPerChannel)
                totalBytes += r.bytesPerChannel
                val left = pendingFrames - r.framesConsumed
                if (left > 0 && r.framesConsumed > 0) System.arraycopy(pending, r.framesConsumed, pending, 0, left)
                pendingFrames = left
                overloads = r.overloads
                clips = r.clips
                nonFinite = r.nonFinite
            }
            var finishCalls = 0
            while (true) {
                val r = unit.finish(out, capBytes)
                md5.update(out, 0, r.bytesPerChannel)
                totalBytes += r.bytesPerChannel
                overloads = r.overloads
                clips = r.clips
                nonFinite = r.nonFinite
                if (r.done) break
                check(++finishCalls < MAX_FINISH_CALLS) { "finish() did not report done in $MAX_FINISH_CALLS calls" }
            }
        }
        val digest = md5.digest().joinToString("") { "%02x".format(it) }
        Log.i(TAG, "target=$targetRateHz bytes=$totalBytes md5=$digest overloads=$overloads clips=$clips nonFinite=$nonFinite abi=${android.os.Build.SUPPORTED_ABIS.first()}")
        assertEquals("byte count at $targetRateHz", expectedBytes.toLong(), totalBytes)
        assertEquals("stream md5 at $targetRateHz", expectedMd5, digest)
        assertEquals("loop overloads at $targetRateHz", 0L, overloads)
        assertEquals("clamped steps at $targetRateHz", 0L, clips)
        assertEquals("non-finite samples at $targetRateHz", 0L, nonFinite)
    }

    /**
     * The designed input: 2.5 s at 44.1 kHz of `float(10^(-6/20) * sin(2 pi 1000 i / 44100))`, in the host's exact
     * evaluation order (`2.0 * kPi * 1000.0 * double(i) / 44100`, then `amp * sin(..)`, then the float cast) with
     * `kPi = 3.14159265358979323846`, over [StrictMath], which is specified as fdlibm (so the bits do not depend on
     * the platform's libm); a difference would fail safe, as an input-digest mismatch.
     */
    private fun designedInput(): FloatArray {
        val amp = StrictMath.pow(10.0, -6.0 / 20.0)
        return FloatArray(DESIGNED_FRAMES) { i ->
            (amp * StrictMath.sin(2.0 * K_PI * 1000.0 * i.toDouble() / SOURCE_RATE_HZ)).toFloat()
        }
    }

    /** md5 of the float32 little-endian bytes of [input] (the byte layout the host gtest digests). */
    private fun inputMd5(input: FloatArray): String {
        val bytes = ByteBuffer.allocate(input.size * Float.SIZE_BYTES).order(ByteOrder.LITTLE_ENDIAN)
        input.forEach { bytes.putFloat(it) }
        assertTrue(bytes.position() == 441_000)
        return MessageDigest.getInstance("MD5").digest(bytes.array()).joinToString("") { "%02x".format(it) }
    }

    private companion object {
        const val TAG = "DsdModInstanceGolden"
        const val K_PI = 3.14159265358979323846
        const val SOURCE_RATE_HZ = 44_100
        const val DESIGNED_FRAMES = 110_250

        /** md5 of the designed input's float32 little-endian bytes; the host gtest `DesignedInputDigestIsPinned` pins the same value. */
        const val INPUT_MD5 = "3a8c3f2ac179f90f128c054802ed2fd9"

        /** One native call is given 1/100 s (10 ms) of source frames or output bytes at most, as the production reader gives it. */
        const val FEED_CAP_DIVISOR = 100
        const val MAX_FINISH_CALLS = 10_000
        const val DSD64_HZ = 2_822_400
        const val DSD128_HZ = 5_644_800
        const val DSD256_HZ = 11_289_600
        const val DSD512_HZ = 22_579_200
        const val DSD1024_HZ = 45_158_400
    }
}
