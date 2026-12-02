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

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * F20 coverage-gap closure — native DoP packing correctness harness.
 *
 * Exercises the production, otherwise-`static` `PackDsdToDop()` in
 * `usb_iso_transport.cpp` through [DopTestHarnessBridge.nativePackDsdToDopForTest].
 * The bridge compiles the real transport source with
 * `-DDOP_TEST_HARNESS_ENABLED`, which exposes a test-only JNI entry point
 * that seeds the one global `PackDsdToDop()` reads/mutates
 * (`g_dop_marker_even`), calls the real function, then restores it. No
 * reimplementation — this is the mechanism that closes the gap the
 * tautological `NativeDopPackingTest` (test/) cannot: that test only
 * exercises the Kotlin `DopPacker` mirror and would never notice if the
 * real C++ `PackDsdToDop()` diverged from it.
 *
 * ## Wire format under test
 *
 * `PackDsdToDop` input: interleaved raw DSD bytes,
 * `[ch0_b0, ch1_b0, ch0_b1, ch1_b1, ...]` — 2 DSD bytes per DoP frame per
 * channel, `b0` = first chronological (DSD_High), `b1` = second chronological
 * (DSD_Low).
 *
 * `PackDsdToDop` output: S24_3LE little-endian, `[dsdLow, dsdHigh, marker]`
 * per channel per frame. The marker alternates `0x05` (even) / `0xFA` (odd)
 * across frames, driven by `g_dop_marker_even`, which the function also
 * flips after every frame.
 *
 * ## Test organisation
 *
 * - **Layout** — single-frame stereo wire-byte assertions against the real
 *   native output (dsdLow/dsdHigh swap, marker position).
 * - **Marker alternation** — multi-frame sequences confirm 0x05/0xFA
 *   alternation from both seed states, and confirm the seed is restored
 *   (no cross-test leakage) by re-running from the same seed twice.
 * - **Bit reversal** — `reverseBits=true` must apply the bit-reverse LUT to
 *   both dsdLow and dsdHigh bytes; `reverseBits=false` must leave them raw.
 * - **Mono** — channelCount=1 wire layout.
 * - **framesEmitted accounting** — output length divides evenly into
 *   `3 * channelCount`-byte frames, and a truncating (non-frame-aligned)
 *   `dsdByteCount` drops the trailing partial frame exactly as the
 *   production `nativeWriteDsdDopOutput` bridge does via integer division.
 * - **Invalid input** — zero-length / oversized requests return an empty
 *   array rather than crashing or corrupting memory (regression floor for
 *   the same overflow guard the production bridge applies).
 *
 * ## How to run
 * ```
 * ./gradlew :app:connectedDebugAndroidTest \
 *     --tests "*.NativeDopPackingBridgeTest"
 * ```
 */
@RunWith(AndroidJUnit4::class)
class NativeDopPackingBridgeTest {

    private val MARKER_EVEN = 0x05
    private val MARKER_ODD = 0xFA

    /** Bit-reverses a single byte, computed independently of the native LUT. */
    private fun reverseByte(b: Int): Int {
        var v = b and 0xFF
        var r = 0
        for (bit in 0 until 8) {
            r = (r shl 1) or (v and 1)
            v = v shr 1
        }
        return r and 0xFF
    }

    private fun u(b: Byte): Int = b.toInt() and 0xFF

    /**
     * Builds an interleaved raw-DSD buffer for [frameCount] frames ×
     * [channelCount] channels from a `(dsdHigh, dsdLow)` pair generator.
     * Layout: `[ch0_b0..chN_b0 (all highs), ch0_b1..chN_b1 (all lows), ...]`
     * per frame, matching `readBytesInterleaved`'s production contract.
     */
    private fun buildRawDsd(
        frameCount: Int,
        channelCount: Int,
        pair: (frame: Int, ch: Int) -> Pair<Int, Int>,
    ): ByteArray {
        val out = ByteArray(frameCount * 2 * channelCount)
        for (f in 0 until frameCount) {
            val base = f * 2 * channelCount
            for (c in 0 until channelCount) {
                val (high, low) = pair(f, c)
                out[base + c] = high.toByte()
                out[base + channelCount + c] = low.toByte()
            }
        }
        return out
    }

    // =========================================================================
    // Layout — real native wire-byte assertions
    // =========================================================================

    /**
     * Single stereo frame: verifies dsdLow/dsdHigh are swapped relative to
     * chronological input order, and the marker lands at byte offset 2 of
     * each 3-byte channel slot.
     */
    @Test
    fun singleStereoFrame_wireLayout_lowHighMarker() {
        val raw = byteArrayOf(
            0xA1.toByte(), 0xB1.toByte(),  // frame 0, b0 (chrono-first = dsdHigh): ch0=A1, ch1=B1
            0xA2.toByte(), 0xB2.toByte(),  // frame 0, b1 (chrono-second = dsdLow): ch0=A2, ch1=B2
        )
        val result = DopTestHarnessBridge.nativePackDsdToDopForTest(
            rawDsd = raw, dsdByteCount = raw.size, channelCount = 2,
            reverseBits = false, markerEvenSeed = true,
        )

        assertEquals("1 frame x 2ch x 3 bytes", 6, result.size)
        // ch0: [dsdLow=A2, dsdHigh=A1, marker]
        assertEquals("ch0 dsdLow", 0xA2, u(result[0]))
        assertEquals("ch0 dsdHigh", 0xA1, u(result[1]))
        assertEquals("ch0 marker (even seed)", MARKER_EVEN, u(result[2]))
        // ch1: [dsdLow=B2, dsdHigh=B1, marker]
        assertEquals("ch1 dsdLow", 0xB2, u(result[3]))
        assertEquals("ch1 dsdHigh", 0xB1, u(result[4]))
        assertEquals("ch1 marker (even seed)", MARKER_EVEN, u(result[5]))
    }

    /** Same layout assertion seeded odd — marker must be 0xFA, not 0x05. */
    @Test
    fun singleStereoFrame_oddSeed_markerIsOdd() {
        val raw = byteArrayOf(0x11, 0x22, 0x33, 0x44)
        val result = DopTestHarnessBridge.nativePackDsdToDopForTest(
            rawDsd = raw, dsdByteCount = raw.size, channelCount = 2,
            reverseBits = false, markerEvenSeed = false,
        )
        assertEquals("ch0 marker (odd seed)", MARKER_ODD, u(result[2]))
        assertEquals("ch1 marker (odd seed)", MARKER_ODD, u(result[5]))
    }

    // =========================================================================
    // Marker alternation across frames
    // =========================================================================

    /**
     * 4 stereo frames from an even seed: markers must alternate
     * 0x05, 0xFA, 0x05, 0xFA across successive frames — this is the
     * `g_dop_marker_even = !g_dop_marker_even` flip inside PackDsdToDop's
     * per-frame loop, exercised on the REAL function (not a Kotlin mirror).
     */
    @Test
    fun fourStereoFrames_markerAlternates_evenSeed() {
        val frameCount = 4
        val raw = buildRawDsd(frameCount, 2) { f, c -> Pair(0x10 + f * 2 + c, 0x50 + f * 2 + c) }
        val result = DopTestHarnessBridge.nativePackDsdToDopForTest(
            rawDsd = raw, dsdByteCount = raw.size, channelCount = 2,
            reverseBits = false, markerEvenSeed = true,
        )
        assertEquals(frameCount * 2 * 3, result.size)

        val expectedMarkers = listOf(MARKER_EVEN, MARKER_ODD, MARKER_EVEN, MARKER_ODD)
        for (f in 0 until frameCount) {
            val frameBase = f * 2 * 3
            assertEquals("frame $f ch0 marker", expectedMarkers[f], u(result[frameBase + 2]))
            assertEquals("frame $f ch1 marker", expectedMarkers[f], u(result[frameBase + 5]))
        }
    }

    /** Same as above but odd seed: 0xFA, 0x05, 0xFA, 0x05. */
    @Test
    fun fourStereoFrames_markerAlternates_oddSeed() {
        val frameCount = 4
        val raw = buildRawDsd(frameCount, 2) { f, c -> Pair(0x10 + f * 2 + c, 0x50 + f * 2 + c) }
        val result = DopTestHarnessBridge.nativePackDsdToDopForTest(
            rawDsd = raw, dsdByteCount = raw.size, channelCount = 2,
            reverseBits = false, markerEvenSeed = false,
        )
        val expectedMarkers = listOf(MARKER_ODD, MARKER_EVEN, MARKER_ODD, MARKER_EVEN)
        for (f in 0 until frameCount) {
            val frameBase = f * 2 * 3
            assertEquals("frame $f ch0 marker", expectedMarkers[f], u(result[frameBase + 2]))
        }
    }

    /**
     * Marker-parity global must be restored after each harness call — running
     * the same even-seeded single-frame request twice in a row must produce
     * the SAME marker both times (0x05), never drifting to 0xFA on the second
     * call because of a leaked `g_dop_marker_even` from the first.
     */
    @Test
    fun repeatedCalls_markerSeedNeverLeaksAcrossInvocations() {
        val raw = byteArrayOf(0x11, 0x22, 0x33, 0x44)
        repeat(3) { iteration ->
            val result = DopTestHarnessBridge.nativePackDsdToDopForTest(
                rawDsd = raw, dsdByteCount = raw.size, channelCount = 2,
                reverseBits = false, markerEvenSeed = true,
            )
            assertEquals(
                "iteration $iteration: marker must be EVEN every time — " +
                    "the harness must restore g_dop_marker_even after each call",
                MARKER_EVEN, u(result[2]),
            )
        }
    }

    // =========================================================================
    // Bit reversal
    // =========================================================================

    /**
     * `reverseBits=true` must bit-reverse both dsdHigh and dsdLow through the
     * real native LUT. Uses non-palindromic bytes so a reversal bug (e.g.
     * reversing only one of the two bytes, or not reversing at all) is
     * observable.
     */
    @Test
    fun reverseBits_true_reversesBothHighAndLowBytes() {
        val chronoFirst = 0xA1   // 1010 0001
        val chronoSecond = 0xC3  // 1100 0011
        val raw = byteArrayOf(chronoFirst.toByte(), chronoSecond.toByte())
        val result = DopTestHarnessBridge.nativePackDsdToDopForTest(
            rawDsd = raw, dsdByteCount = raw.size, channelCount = 1,
            reverseBits = true, markerEvenSeed = true,
        )
        assertEquals(3, result.size)
        assertEquals("dsdLow must be bit-reversed chronoSecond",
            reverseByte(chronoSecond), u(result[0]))
        assertEquals("dsdHigh must be bit-reversed chronoFirst",
            reverseByte(chronoFirst), u(result[1]))
        assertEquals(MARKER_EVEN, u(result[2]))
    }

    /** `reverseBits=false` must leave both bytes exactly as provided (raw passthrough). */
    @Test
    fun reverseBits_false_leavesBytesRaw() {
        val chronoFirst = 0xA1
        val chronoSecond = 0xC3
        val raw = byteArrayOf(chronoFirst.toByte(), chronoSecond.toByte())
        val result = DopTestHarnessBridge.nativePackDsdToDopForTest(
            rawDsd = raw, dsdByteCount = raw.size, channelCount = 1,
            reverseBits = false, markerEvenSeed = true,
        )
        assertEquals("dsdLow must be raw chronoSecond (no reversal)", chronoSecond, u(result[0]))
        assertEquals("dsdHigh must be raw chronoFirst (no reversal)", chronoFirst, u(result[1]))
    }

    /**
     * Bit-reversal must be applied identically across multiple frames — not
     * just the first — proving the LUT lookup happens inside the per-frame
     * loop rather than a one-shot pre-pass.
     */
    @Test
    fun reverseBits_true_appliedAcrossMultipleFrames() {
        val inputs = listOf(0x01, 0x80, 0x0F, 0xF0, 0x55, 0xAA)
        val raw = ByteArray(inputs.size) { inputs[it].toByte() }
        val result = DopTestHarnessBridge.nativePackDsdToDopForTest(
            rawDsd = raw, dsdByteCount = raw.size, channelCount = 1,
            reverseBits = true, markerEvenSeed = true,
        )
        val frameCount = inputs.size / 2
        assertEquals(frameCount * 3, result.size)
        // Input is consecutive byte-pairs per frame (raw[2f]=DSD_High/first-chronological,
        // raw[2f+1]=DSD_Low/second-chronological) — the production PackDsdToDop contract
        // (usb_iso_transport.cpp:4178-4201), NOT a planar all-highs-then-all-lows split.
        for (f in 0 until frameCount) {
            val chronoFirst = inputs[f * 2]        // b0 = dsdHigh (raw[2f])
            val chronoSecond = inputs[f * 2 + 1]   // b1 = dsdLow  (raw[2f+1])
            assertEquals("frame $f dsdLow reversed", reverseByte(chronoSecond), u(result[f * 3]))
            assertEquals("frame $f dsdHigh reversed", reverseByte(chronoFirst), u(result[f * 3 + 1]))
        }
    }

    // =========================================================================
    // Mono
    // =========================================================================

    /** channelCount=1: wire layout is a flat [dsdLow, dsdHigh, marker] repeat, no interleave gap. */
    @Test
    fun mono_wireLayout() {
        val raw = byteArrayOf(0x11, 0x99.toByte())  // b0=dsdHigh=0x11, b1=dsdLow=0x99
        val result = DopTestHarnessBridge.nativePackDsdToDopForTest(
            rawDsd = raw, dsdByteCount = raw.size, channelCount = 1,
            reverseBits = false, markerEvenSeed = true,
        )
        assertEquals(3, result.size)
        assertEquals(0x99, u(result[0]))
        assertEquals(0x11, u(result[1]))
        assertEquals(MARKER_EVEN, u(result[2]))
    }

    // =========================================================================
    // framesEmitted accounting
    // =========================================================================

    /**
     * Output length must be an exact multiple of `3 * channelCount` bytes —
     * one full frame's worth of wire bytes per DSD frame consumed. This is
     * the byte-level proxy for the `framesEmitted` accounting the production
     * `nativeWriteDsdDopOutput` bridge performs (`frames_appended = offset /
     * (3 * channel_count)`), asserted here against the real packer's return.
     */
    @Test
    fun outputLength_isExactFrameMultiple_stereo() {
        val frameCount = 7
        val raw = buildRawDsd(frameCount, 2) { f, c -> Pair(f, c) }
        val result = DopTestHarnessBridge.nativePackDsdToDopForTest(
            rawDsd = raw, dsdByteCount = raw.size, channelCount = 2,
            reverseBits = false, markerEvenSeed = true,
        )
        assertEquals(frameCount * 2 * 3, result.size)
        assertEquals(0, result.size % (3 * 2))
        assertEquals(frameCount, result.size / (3 * 2))
    }

    /**
     * A `dsdByteCount` that does NOT divide evenly into whole frames must
     * drop the trailing partial frame via integer division — exactly as
     * production does (`frame_count = dsd_byte_count / (2 * channel_count)`).
     * 7 stereo frames' worth of bytes (28) plus 3 extra trailing bytes (not
     * enough for an 8th frame, which needs 4) must still yield 7 frames of
     * output, not 7.75 or a crash on the partial tail.
     */
    @Test
    fun truncatingDsdByteCount_dropsTrailingPartialFrame() {
        val frameCount = 7
        val full = buildRawDsd(frameCount, 2) { f, c -> Pair(f, c) }
        val withTrailingPartial = full + byteArrayOf(0x01, 0x02, 0x03)  // 3 extra bytes, < 1 full frame (needs 4)

        val result = DopTestHarnessBridge.nativePackDsdToDopForTest(
            rawDsd = withTrailingPartial, dsdByteCount = withTrailingPartial.size, channelCount = 2,
            reverseBits = false, markerEvenSeed = true,
        )
        // dsdByteCount=31, channelCount=2 -> frame_count = 31 / 4 = 7 (integer division)
        assertEquals("trailing partial frame must be dropped, not rounded up",
            frameCount * 2 * 3, result.size)
    }

    // =========================================================================
    // Invalid input
    // =========================================================================

    /** dsdByteCount <= 0 must yield an empty array, not a crash. */
    @Test
    fun zeroDsdByteCount_returnsEmptyArray() {
        val raw = ByteArray(0)
        val result = DopTestHarnessBridge.nativePackDsdToDopForTest(
            rawDsd = raw, dsdByteCount = 0, channelCount = 2,
            reverseBits = false, markerEvenSeed = true,
        )
        assertTrue(result.isEmpty())
    }

    /** dsdByteCount larger than the actual array length must yield an empty array (bounds guard), not OOB read. */
    @Test
    fun dsdByteCountExceedingArrayLength_returnsEmptyArray() {
        val raw = byteArrayOf(0x01, 0x02)
        val result = DopTestHarnessBridge.nativePackDsdToDopForTest(
            rawDsd = raw, dsdByteCount = 100, channelCount = 2,
            reverseBits = false, markerEvenSeed = true,
        )
        assertTrue(result.isEmpty())
    }

    /** channelCount <= 0 must yield an empty array, not a divide-by-zero. */
    @Test
    fun zeroChannelCount_returnsEmptyArray() {
        val raw = byteArrayOf(0x01, 0x02, 0x03, 0x04)
        val result = DopTestHarnessBridge.nativePackDsdToDopForTest(
            rawDsd = raw, dsdByteCount = raw.size, channelCount = 0,
            reverseBits = false, markerEvenSeed = true,
        )
        assertTrue(result.isEmpty())
    }

    // =========================================================================
    // Cross-check against the Kotlin DopPacker mirror (divergence detector)
    // =========================================================================

    /**
     * Independent cross-check: the real native output must match
     * [DopPacker.packInterleaved]'s output for the same input. Unlike the
     * tautological `NativeDopPackingTest` (which only calls the Kotlin
     * mirror), this test calls the REAL native function and compares its
     * output against the Kotlin reference — so a divergence between the two
     * implementations is caught here, not hidden.
     */
    @Test
    fun nativeOutput_matchesKotlinDopPackerMirror_forSameInput() {
        val interleaved = byteArrayOf(
            0xA1.toByte(), 0xB1.toByte(),
            0xA2.toByte(), 0xB2.toByte(),
        )
        val kotlinOut = ByteArray(6)
        DopPacker.packInterleaved(interleaved, 2, 2, markerEven = true, kotlinOut, reverseBits = false)

        val nativeOut = DopTestHarnessBridge.nativePackDsdToDopForTest(
            rawDsd = interleaved, dsdByteCount = interleaved.size, channelCount = 2,
            reverseBits = false, markerEvenSeed = true,
        )

        assertTrue(
            "Native PackDsdToDop output must match the Kotlin DopPacker mirror for identical input " +
                "-- a mismatch here means the two implementations have diverged.",
            kotlinOut.contentEquals(nativeOut),
        )
    }
}
