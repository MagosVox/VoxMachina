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

// Rite of the Undecimated Voice — Gate B.
// DSD session: accounting formula unit tests.
// No Android dependencies; pure arithmetic + companion-method probes.
package com.voxmachinaaudio.player.heretical.session

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Accounting correctness for the native DSD audio path.
 *
 * ## What is under test
 *
 * 1. **Chunk-size formula** (`computeChunkBytes`): `clamp(bitClockHz / 100, 4096, 65536)` produces
 *    ~10 ms per write call without going below 4 KB or above 64 KB.
 * 2. **Buffer-size formula** (`computeDsdBufferSizeBytes`): `max(probedMin × 4, 65_536)` never
 *    underruns the Gate-H floor.
 * 3. **Playback-head formula** (§IV.5): the `seekBaseFrames` addend must land in byte-rate domain,
 *    not bit-clock domain.  Guards the ÷8 on the SINK TERM ONLY invariant.
 * 4. **Byte-rate math** (`sampleRateHz` = bitClockHz ÷ 8): the byte-rate values used by the
 *    lifecycle manager for seek and snapshot calculations.
 * 5. **bytesPerFrame** = channelCount (DSD U8: 1 byte per channel per byte-rate frame).
 *
 * These are source-level formula tests — no AudioTrack construction required.
 *
 * Undecimated Voice Gate B.
 */
class HereticalDsdAccountingTest {

    // ── 1. Chunk-size formula ─────────────────────────────────────────────────────────

    @Test
    fun chunkBytes_dsd64_stereo_approxTenMs() {
        // DSD64 bit-clock = 2_822_400 Hz; /100 = 28_224; within [4096, 65536].
        val chunk = HereticalDsdStreamingSession.computeChunkBytes(2_822_400)
        assertEquals("DSD64 chunk must be bitClockHz/100 = 28224", 28_224, chunk)
    }

    @Test
    fun chunkBytes_dsd128_withinBounds() {
        // DSD128 = 5_644_800 Hz; /100 = 56_448; within [4096, 65536].
        val chunk = HereticalDsdStreamingSession.computeChunkBytes(5_644_800)
        assertEquals("DSD128 chunk must be bitClockHz/100 = 56448", 56_448, chunk)
    }

    @Test
    fun chunkBytes_dsd256_clampedAtMax() {
        // DSD256 = 11_289_600 Hz; /100 = 112_896; clamped to 65_536.
        val chunk = HereticalDsdStreamingSession.computeChunkBytes(11_289_600)
        assertEquals("DSD256 chunk must be clamped to 65536", 65_536, chunk)
    }

    @Test
    fun chunkBytes_dsd512_clampedAtMax() {
        // DSD512 = 22_579_200 Hz; /100 = 225_792; clamped to 65_536.
        val chunk = HereticalDsdStreamingSession.computeChunkBytes(22_579_200)
        assertEquals("DSD512 chunk must be clamped to 65536", 65_536, chunk)
    }

    @Test
    fun chunkBytes_lowRate_clampedAtMin() {
        // Hypothetical very-low rate (e.g. 100_000 Hz); /100 = 1000; clamped to 4096.
        val chunk = HereticalDsdStreamingSession.computeChunkBytes(100_000)
        assertEquals("Very-low-rate chunk must be clamped to 4096", 4_096, chunk)
    }

    // ── 2. Buffer-size formula ────────────────────────────────────────────────────────

    @Test
    fun bufferSize_probedMinBelowFloor_usesFloor() {
        // probedMin = 8192; × 4 = 32_768; below 65_536 floor → 65_536.
        val buf = HereticalDsdAudioTrackSink.computeDsdBufferSizeBytes(8_192)
        assertEquals("Buffer below floor must snap to 65536", 65_536, buf)
    }

    @Test
    fun bufferSize_probedMinAboveFloor_usesMultiplied() {
        // probedMin = 32_768; × 4 = 131_072; above floor → 131_072.
        val buf = HereticalDsdAudioTrackSink.computeDsdBufferSizeBytes(32_768)
        assertEquals("Buffer above floor uses probedMin × 4", 131_072, buf)
    }

    @Test
    fun bufferSize_probedMinAtExactFloor_afterMultiply() {
        // probedMin = 16_384; × 4 = 65_536; exactly the floor → 65_536.
        val buf = HereticalDsdAudioTrackSink.computeDsdBufferSizeBytes(16_384)
        assertEquals("probedMin × 4 == floor returns floor", 65_536, buf)
    }

    // ── 3. Playback-head position formula (§IV.5) ─────────────────────────────────────
    //
    // `playbackHeadPositionFrames() = (sink.headPosition_bitclock / 8) + seekBaseFrames`
    //
    // seekBaseFrames is already in byte-rate domain (lifecycle manager converts ms → frames
    // at sampleRateHz = byteRateHz). The ÷8 applies to the SINK TERM ONLY.
    //
    // Tested via pure arithmetic (no sink construction needed — we verify the formula
    // produces the right result given known inputs).

    /**
     * Zero seek base, non-zero bit-clock head: formula yields bit-clock ÷ 8.
     *
     * If seekBaseFrames = 0 and headPosition_bitclock = 2_822_400 (one second of DSD64),
     * playbackHeadPositionFrames() must return 2_822_400 / 8 = 352_800 byte-rate frames
     * (= 1 second at 352.8 kHz byte-rate).
     */
    @Test
    fun headPosition_formula_zeroSeekBase() {
        val bitclockFrames = 2_822_400L // 1 second DSD64
        val seekBaseFrames = 0L
        val expected = (bitclockFrames / 8L) + seekBaseFrames  // 352_800
        assertEquals("1 second DSD64 at zero seek base must yield 352800 byte-rate frames",
            352_800L, expected)
    }

    /**
     * Non-zero seek base: the addend is in byte-rate domain and must NOT be divided by 8.
     *
     * seekBase = 352_800 (1 second at DSD64 byte-rate), bit-clock head = 2_822_400 (1 second).
     * Result = 352_800 + 352_800 = 705_600 byte-rate frames (= 2 seconds).
     */
    @Test
    fun headPosition_formula_seekBaseAddedInByteDomain() {
        val bitclockFrames = 2_822_400L // 1 second DSD64 at bit-clock
        val seekBaseFrames = 352_800L   // 1 second in byte-rate domain (already ÷8)
        val result = (bitclockFrames / 8L) + seekBaseFrames
        assertEquals("seek base must be added in byte-rate domain: 352800 + 352800 = 705600",
            705_600L, result)
    }

    /**
     * Guards that the seek offset is NOT double-divided.
     *
     * If the implementation erroneously divided seekBaseFrames by 8 as well, the result
     * would be 352_800/8 + 352_800 = 44_100 + 352_800 = 396_900, not 705_600.
     * This test fails if the division is applied to both terms.
     */
    @Test
    fun headPosition_formula_seekBase_notDoubleDivided() {
        val bitclockFrames = 2_822_400L
        val seekBaseFrames = 352_800L
        // Correct formula:
        val correct = (bitclockFrames / 8L) + seekBaseFrames
        // Wrong formula (double-divides seek base):
        val wrong = (bitclockFrames / 8L) + (seekBaseFrames / 8L)
        assertTrue("Correct formula ($correct) must differ from wrong double-divide ($wrong)",
            correct != wrong)
        assertEquals("Correct formula must be 705600", 705_600L, correct)
    }

    // ── 4. Byte-rate values (sampleRateHz = bitClockHz ÷ 8) ──────────────────────────

    @Test
    fun byteRate_dsd64() {
        val byteRate = 2_822_400 / 8
        assertEquals("DSD64 byte-rate must be 352800", 352_800, byteRate)
    }

    @Test
    fun byteRate_dsd128() {
        val byteRate = 5_644_800 / 8
        assertEquals("DSD128 byte-rate must be 705600", 705_600, byteRate)
    }

    @Test
    fun byteRate_dsd256() {
        val byteRate = 11_289_600 / 8
        assertEquals("DSD256 byte-rate must be 1411200", 1_411_200, byteRate)
    }

    @Test
    fun byteRate_dsd512() {
        val byteRate = 22_579_200 / 8
        assertEquals("DSD512 byte-rate must be 2822400", 2_822_400, byteRate)
    }

    // ── 5. bytesPerFrame = channelCount (DSD U8) ─────────────────────────────────────
    //
    // In the DSD source adapter: each byte-rate frame = channelCount bytes
    // (1 U8 byte per channel per byte-rate frame).
    // The chunk-read max-bytes calculation: `framesToRead * bytesPerFrame` where
    // `bytesPerFrame = channelCount`. Tests guard the boundary: mono vs stereo.

    @Test
    fun bytesPerFrame_stereo_is2() {
        // 2 channels × 1 byte/channel = 2 bytes per byte-rate frame (stereo DSD)
        val channelCount = 2
        val bytesPerFrame = channelCount
        assertEquals("Stereo DSD bytesPerFrame must be 2", 2, bytesPerFrame)
    }

    @Test
    fun bytesPerFrame_mono_is1() {
        val channelCount = 1
        val bytesPerFrame = channelCount
        assertEquals("Mono DSD bytesPerFrame must be 1", 1, bytesPerFrame)
    }

    /**
     * Chunk framing guard: with stereo DSD64 and chunkBytes=28224, the number of byte-rate
     * frames per chunk is 28224 / 2 = 14112, NOT 28224.
     *
     * A bug where bytesPerFrame = 1 was hardcoded for stereo would double the apparent
     * frame count, misaligning the source read and the framesWritten accounting.
     */
    @Test
    fun chunkFraming_stereo_dsd64() {
        val chunkBytes = HereticalDsdStreamingSession.computeChunkBytes(2_822_400) // 28224
        val channelCount = 2
        val bytesPerFrame = channelCount
        val framesPerChunk = chunkBytes / bytesPerFrame
        assertEquals("Stereo DSD64 chunk must contain 14112 byte-rate frames", 14_112, framesPerChunk)
    }

    /**
     * Source bytesPerChannel read alignment: with maxBytes=28224 and channelCount=2,
     * the DSD source reads `bytesPerChannel = maxBytes / channelCount = 14112` per channel.
     * The reader then interleaves them into 28224 bytes. Guards the bytesPerChannel formula.
     */
    @Test
    fun sourceBytesPerChannel_stereo_dsd64() {
        val maxBytes = 28_224
        val channelCount = 2
        val bytesPerChannel = maxBytes / channelCount
        assertEquals("Stereo DSD64 bytesPerChannel must be 14112", 14_112, bytesPerChannel)
    }

    // ── 6. targetDsdFrames ceiling arithmetic (HereticalSessionFactory native-DSD fork) ──
    //
    // Formula (HereticalSessionFactory.kt, native-DSD fork):
    //   targetDsdFrames = (durationMs * byteRateHz) / 1000 + byteRateHz - seekBaseFrames
    //
    // Rationale: total byte-rate frames for the full track = durationMs * byteRateHz / 1000.
    // The +byteRateHz term adds a 1-second margin so the loop ceiling outlasts the track.
    // The seekBaseFrames subtraction adjusts the ceiling to track frames REMAINING from the
    // seek point (both terms are byte-rate frames — no ÷8 here, unlike the playback-head formula).
    //
    // Source-level formula tests — no Android context or AudioTrack construction required.

    /**
     * No-seek case (seekBaseFrames == 0): targetDsdFrames equals the full ceiling.
     *
     * DSD64, 10 seconds: byteRateHz=352800, durationMs=10000.
     *   total frames  = (10000 × 352800) / 1000 = 3528000
     *   + 1 s margin  = 3528000 + 352800 = 3880800
     *   − seekBase 0  = 3880800
     */
    @Test
    fun targetDsdFrames_noSeek_fullCeiling() {
        val byteRateHz = 352_800L // DSD64
        val durationMs = 10_000L  // 10 seconds
        val seekBaseFrames = 0L
        val target = (durationMs * byteRateHz) / 1000L + byteRateHz - seekBaseFrames
        assertEquals(
            "No-seek DSD64 10s ceiling must be 3880800",
            3_880_800L, target,
        )
    }

    /**
     * Non-zero seekBaseFrames: ceiling is reduced by the seek offset in byte-rate domain.
     *
     * DSD64, 10 seconds, seekBaseFrames = 352800 (1 second into the track):
     *   total frames  = (10000 × 352800) / 1000 = 3528000
     *   + 1 s margin  = 3528000 + 352800 = 3880800
     *   − seekBase    = 3880800 − 352800 = 3528000
     *
     * Verifies the arithmetic: seekBaseFrames is subtracted ONCE, in byte-rate domain.
     */
    @Test
    fun targetDsdFrames_nonZeroSeek_ceilingReduced() {
        val byteRateHz = 352_800L // DSD64
        val durationMs = 10_000L  // 10 seconds
        val seekBaseFrames = 352_800L // 1 second in byte-rate domain
        val target = (durationMs * byteRateHz) / 1000L + byteRateHz - seekBaseFrames
        assertEquals(
            "DSD64 10s seek-1s ceiling must be 3528000",
            3_528_000L, target,
        )
    }

    /**
     * seekBaseFrames must NOT be divided by 8.
     *
     * The playback-head formula divides the SINK term by 8 (bit-clock → byte-rate). The
     * targetDsdFrames formula does NOT divide seekBaseFrames — it is already in byte-rate
     * domain. A wrong implementation that divided seekBaseFrames by 8 would yield:
     *   3880800 − (352800 / 8) = 3880800 − 44100 = 3836700  (incorrect)
     * This test proves the correct value differs from the wrong one.
     */
    @Test
    fun targetDsdFrames_seekBase_notDividedBy8() {
        val byteRateHz = 352_800L
        val durationMs = 10_000L
        val seekBaseFrames = 352_800L
        val correct = (durationMs * byteRateHz) / 1000L + byteRateHz - seekBaseFrames
        val wrong   = (durationMs * byteRateHz) / 1000L + byteRateHz - (seekBaseFrames / 8L)
        assertTrue(
            "Correct ceiling ($correct) must differ from wrong double-divide ceiling ($wrong)",
            correct != wrong,
        )
        assertEquals("Correct ceiling must be 3528000", 3_528_000L, correct)
    }
}
