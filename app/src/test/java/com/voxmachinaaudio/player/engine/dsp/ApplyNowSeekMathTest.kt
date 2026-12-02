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

package com.voxmachinaaudio.player.engine.dsp

import com.voxmachinaaudio.player.engine.dsp.ApplyNowSeekMath.computeRewindTargetFrames
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Tests for [ApplyNowSeekMath] — the pure-math helper that computes the
 * output-domain seek target for a DSP "Apply Now" backward rewind.
 *
 * Pure arithmetic — no Android, no engine, no session. Mirrors the
 * `SeekFrameConversionTest` and `DistressCanaryTest` patterns the codebase
 * uses for engine math.
 *
 * **What this contract locks:**
 * - Output-domain frames in, output-domain frames out (no source-rate
 *   confusion under WIDE-policy resampling)
 * - Long widening at the multiplication (no overflow at 768 kHz × 10 s)
 * - Clamp-to-zero on rewind near track start
 * - Validation: non-negative position, positive rate, non-negative rewindMs
 *
 * **What this is the regression contract for:**
 * - `PlaybackEngine.applyEqNow()` (100 ms backward seek, Tempered Ear)
 * - `PlaybackEngine.applyResamplerNow()` (500 ms backward seek, Iron Furnace
 *   Phase C)
 * - The future Sacred Imprint Convolver apply (TBD ms, also via this helper)
 *
 * Sacred Imprint precursor rider — Day 1.5 (2026-04-07).
 */
class ApplyNowSeekMathTest {

    // ---- Identity / no-op cases ----

    @Test
    fun `zero rewind returns position unchanged`() {
        assertEquals(100_000L, computeRewindTargetFrames(100_000L, 48000, 0L))
        assertEquals(0L, computeRewindTargetFrames(0L, 48000, 0L))
        assertEquals(Long.MAX_VALUE, computeRewindTargetFrames(Long.MAX_VALUE, 192000, 0L))
    }

    @Test
    fun `position zero clamps to zero for any non-zero rewind`() {
        assertEquals(0L, computeRewindTargetFrames(0L, 44100, 100L))
        assertEquals(0L, computeRewindTargetFrames(0L, 192000, 500L))
        assertEquals(0L, computeRewindTargetFrames(0L, 768000, 10000L))
    }

    // ---- Standard EQ apply: 100 ms backward at every PCM rate ----

    @Test
    fun `EQ apply at 100ms produces exact frame counts at standard PCM rates`() {
        // 100ms × rate / 1000 = rate / 10. Exact integer at every standard rate.
        val position = 1_000_000L
        // 44.1k: rewind 4410 → target 995590
        assertEquals(995_590L, computeRewindTargetFrames(position, 44100, 100L))
        // 48k:   rewind 4800 → target 995200
        assertEquals(995_200L, computeRewindTargetFrames(position, 48000, 100L))
        // 88.2k: rewind 8820 → target 991180
        assertEquals(991_180L, computeRewindTargetFrames(position, 88200, 100L))
        // 96k:   rewind 9600 → target 990400
        assertEquals(990_400L, computeRewindTargetFrames(position, 96000, 100L))
        // 176.4k: rewind 17640 → target 982360
        assertEquals(982_360L, computeRewindTargetFrames(position, 176400, 100L))
        // 192k:  rewind 19200 → target 980800
        assertEquals(980_800L, computeRewindTargetFrames(position, 192000, 100L))
        // 352.8k: rewind 35280 → target 964720
        assertEquals(964_720L, computeRewindTargetFrames(position, 352800, 100L))
        // 384k:  rewind 38400 → target 961600
        assertEquals(961_600L, computeRewindTargetFrames(position, 384000, 100L))
        // 768k:  rewind 76800 → target 923200
        assertEquals(923_200L, computeRewindTargetFrames(position, 768000, 100L))
    }

    // ---- Standard Resampler apply: 500 ms backward at every PCM rate ----

    @Test
    fun `Resampler apply at 500ms produces exact frame counts at standard PCM rates`() {
        // 500ms × rate / 1000 = rate / 2. Exact integer at every standard rate.
        val position = 1_000_000L
        // 44.1k: rewind 22050 → target 977950
        assertEquals(977_950L, computeRewindTargetFrames(position, 44100, 500L))
        // 48k:   rewind 24000 → target 976000
        assertEquals(976_000L, computeRewindTargetFrames(position, 48000, 500L))
        // 88.2k: rewind 44100 → target 955900
        assertEquals(955_900L, computeRewindTargetFrames(position, 88200, 500L))
        // 96k:   rewind 48000 → target 952000
        assertEquals(952_000L, computeRewindTargetFrames(position, 96000, 500L))
        // 176.4k: rewind 88200 → target 911800
        assertEquals(911_800L, computeRewindTargetFrames(position, 176400, 500L))
        // 192k:  rewind 96000 → target 904000
        assertEquals(904_000L, computeRewindTargetFrames(position, 192000, 500L))
        // 352.8k: rewind 176400 → target 823600
        assertEquals(823_600L, computeRewindTargetFrames(position, 352800, 500L))
        // 384k:  rewind 192000 → target 808000
        assertEquals(808_000L, computeRewindTargetFrames(position, 384000, 500L))
        // 768k:  rewind 384000 → target 616000
        assertEquals(616_000L, computeRewindTargetFrames(position, 768000, 500L))
    }

    // ---- DSD-fallback rates (cross-family decimation, Sovereign Reach) ----

    @Test
    fun `DSD fallback rates produce correct frame counts`() {
        // DSD64 → PCM at 88.2 kHz, DSD128 → 176.4 kHz, DSD256 → 352.8 kHz, DSD512 → 705.6 kHz
        val position = 5_000_000L
        // DSD64 fallback at 88.2kHz, 100ms → rewind 8820
        assertEquals(4_991_180L, computeRewindTargetFrames(position, 88200, 100L))
        // DSD128 fallback at 176.4kHz, 100ms → rewind 17640
        assertEquals(4_982_360L, computeRewindTargetFrames(position, 176400, 100L))
        // DSD256 fallback at 352.8kHz, 100ms → rewind 35280
        assertEquals(4_964_720L, computeRewindTargetFrames(position, 352800, 100L))
        // DSD64 fallback at 88.2kHz, 500ms → rewind 44100
        assertEquals(4_955_900L, computeRewindTargetFrames(position, 88200, 500L))
        // DSD128 fallback at 176.4kHz, 500ms → rewind 88200
        assertEquals(4_911_800L, computeRewindTargetFrames(position, 176400, 500L))
        // DSD256 fallback at 352.8kHz, 500ms → rewind 176400
        assertEquals(4_823_600L, computeRewindTargetFrames(position, 352800, 500L))
    }

    // ---- Resampled WIDE policy: source rate ≠ output rate ----

    @Test
    fun `WIDE policy resampled session uses output rate not source rate`() {
        // Doctrine: the helper consumes the OUTPUT rate, not the source file's
        // rate. A 44.1kHz CD-rip upsampled to 192kHz output should rewind by
        // 19200 frames for 100ms (NOT 4410 frames). The 19200 output frames
        // correspond to exactly 100ms of audible time at the DAC.
        val position = 1_000_000L
        // Upsample 44.1k → 192k: helper uses 192k, rewind = 19200
        assertEquals(980_800L, computeRewindTargetFrames(position, 192000, 100L))
        // Upsample 48k → 96k: helper uses 96k, rewind = 9600
        assertEquals(990_400L, computeRewindTargetFrames(position, 96000, 100L))
        // Downsample 96k → 48k: helper uses 48k, rewind = 4800
        assertEquals(995_200L, computeRewindTargetFrames(position, 48000, 100L))
    }

    @Test
    fun `Sovereign Reach two-stage DSD cascade still uses single output rate`() {
        // Doctrine: the helper is upstream-agnostic. Even when a DSD64 source
        // is decimated to 88.2 kHz PCM by DsdToPcmSource and then resampled
        // again by Iron Furnace down to 48 kHz for a cheap 48k-only DAC
        // (the Sovereign Reach cross-family path), the helper sees only the
        // FINAL output rate (48 kHz). The two upstream stages are invisible
        // to the rewind math — output frames at 48 kHz represent 1/48000 of
        // a second of audible time regardless of how they were produced.
        //
        // Pipeline:
        //   DSD64 (2.8224 MHz, 1-bit)
        //     → DsdToPcmSource decimator (32× → 88.2 kHz PCM)
        //     → Iron Furnace resampler cascade (88.2 kHz → 48 kHz cross-family)
        //     → EQ + reservoir + USB at 48 kHz output
        //
        // Helper sees: outputSampleRateHz = 48000.
        // 100ms rewind = 4800 frames at 48k = 100ms of audible time. ✓
        val position = 1_000_000L

        // DSD64 → 88.2k → 48k cascade, 100ms EQ apply
        assertEquals(995_200L, computeRewindTargetFrames(position, 48000, 100L))
        // DSD64 → 88.2k → 48k cascade, 500ms Resampler apply
        assertEquals(976_000L, computeRewindTargetFrames(position, 48000, 500L))

        // DSD128 → 176.4k → 96k cascade, 100ms / 500ms
        assertEquals(990_400L, computeRewindTargetFrames(position, 96000, 100L))
        assertEquals(952_000L, computeRewindTargetFrames(position, 96000, 500L))

        // DSD256 → 352.8k → 192k cascade, 100ms / 500ms
        assertEquals(980_800L, computeRewindTargetFrames(position, 192000, 100L))
        assertEquals(904_000L, computeRewindTargetFrames(position, 192000, 500L))

        // Single-stage DSD64 → 88.2k (DAC supports 44.1k-family natively, no
        // Iron Furnace second stage) — the helper still produces the same
        // result as the two-stage case at 88.2k, because both paths terminate
        // in the same output-domain frame count.
        assertEquals(991_180L, computeRewindTargetFrames(position, 88200, 100L))
    }

    // ---- Clamp-to-zero behaviour ----

    @Test
    fun `rewind larger than position clamps to zero`() {
        // 100ms at 44100Hz = 4410 frames. Position 1000 < 4410.
        assertEquals(0L, computeRewindTargetFrames(1000L, 44100, 100L))
        // 500ms at 192000Hz = 96000 frames. Position 50000 < 96000.
        assertEquals(0L, computeRewindTargetFrames(50_000L, 192000, 500L))
    }

    @Test
    fun `rewind exactly equal to position lands on zero`() {
        // 100ms at 48000Hz = 4800 frames. Position exactly 4800 → target 0.
        assertEquals(0L, computeRewindTargetFrames(4800L, 48000, 100L))
        // 500ms at 192000Hz = 96000 frames. Position exactly 96000 → target 0.
        assertEquals(0L, computeRewindTargetFrames(96_000L, 192000, 500L))
    }

    @Test
    fun `rewind one frame less than position lands on one`() {
        // 100ms at 48000Hz = 4800 frames. Position 4801 → target 1.
        assertEquals(1L, computeRewindTargetFrames(4801L, 48000, 100L))
    }

    // ---- Overflow guards ----

    @Test
    fun `no overflow at maximum realistic rate-time product`() {
        // 768kHz × 10s = 7,680,000 frames. Long widening prevents Int overflow.
        // Position chosen large enough that the result is non-zero.
        val largeRewind = computeRewindTargetFrames(100_000_000L, 768000, 10_000L)
        // Expected: 100_000_000 - (768000 * 10000 / 1000) = 100_000_000 - 7_680_000 = 92_320_000
        assertEquals(92_320_000L, largeRewind)
    }

    @Test
    fun `no overflow at long track durations`() {
        // 3-hour track at 192kHz = 2_073_600_000 output frames. Verify no Int overflow.
        val sourceFrames = 3L * 3600 * 192_000  // 2,073,600,000
        // 100ms rewind at 192kHz = 19200 frames
        assertEquals(2_073_580_800L, computeRewindTargetFrames(sourceFrames, 192_000, 100L))
        // 500ms rewind at 192kHz = 96000 frames
        assertEquals(2_073_504_000L, computeRewindTargetFrames(sourceFrames, 192_000, 500L))
    }

    @Test
    fun `Long MAX_VALUE position handled without overflow`() {
        // Defensive: even if a buggy caller passes Long.MAX_VALUE, the helper
        // must not crash or produce a negative result. The subtraction is
        // (MAX - small) which stays positive in Long arithmetic.
        val target = computeRewindTargetFrames(Long.MAX_VALUE, 192000, 500L)
        // Expected: MAX - 96000 = MAX - 96000 (positive, non-overflowing)
        assertEquals(Long.MAX_VALUE - 96_000L, target)
    }

    // ---- Time preservation across rates ----

    @Test
    fun `100ms rewind represents same audible time at all rates`() {
        // The whole point of using OUTPUT rate is that 100ms means 100ms of
        // audible time regardless of what rate the DAC is running at. Verify
        // by computing rewind frames and back-converting to ms.
        for (rateHz in listOf(44100, 48000, 88200, 96000, 176400, 192000, 352800, 384000, 768000)) {
            val position = rateHz.toLong() * 60  // 60 seconds of frames at this rate
            val target = computeRewindTargetFrames(position, rateHz, 100L)
            val rewindFrames = position - target
            val rewindMs = rewindFrames * 1000.0 / rateHz
            assertTrue(
                "rate=$rateHz: 100ms rewind produced ${rewindMs}ms of audible time",
                kotlin.math.abs(rewindMs - 100.0) < 0.01,
            )
        }
    }

    @Test
    fun `500ms rewind represents same audible time at all rates`() {
        for (rateHz in listOf(44100, 48000, 88200, 96000, 176400, 192000, 352800, 384000, 768000)) {
            val position = rateHz.toLong() * 60  // 60 seconds
            val target = computeRewindTargetFrames(position, rateHz, 500L)
            val rewindFrames = position - target
            val rewindMs = rewindFrames * 1000.0 / rateHz
            assertTrue(
                "rate=$rateHz: 500ms rewind produced ${rewindMs}ms of audible time",
                kotlin.math.abs(rewindMs - 500.0) < 0.01,
            )
        }
    }

    // ---- Sub-frame truncation: documented but bounded ----

    @Test
    fun `non-canonical rewind ms truncates by less than one frame`() {
        // 33ms at 44100Hz = 1455.3 frames → truncated to 1455 → 32.99... ms
        // Error bounded to < 1 frame floor.
        val position = 1_000_000L
        val target = computeRewindTargetFrames(position, 44100, 33L)
        val rewindFrames = position - target
        // Expected: floor(44100 * 33 / 1000) = floor(1455.3) = 1455
        assertEquals(1455L, rewindFrames)
        // The truncation error in ms terms:
        val errorMs = 33.0 - (rewindFrames * 1000.0 / 44100)
        assertTrue("33ms truncation error ${errorMs}ms must be < 1 frame", errorMs < (1000.0 / 44100))
    }

    // ---- Validation contract ----

    @Test
    fun `negative position throws IllegalArgumentException`() {
        assertThrows(IllegalArgumentException::class.java) {
            computeRewindTargetFrames(-1L, 48000, 100L)
        }
    }

    @Test
    fun `zero output rate throws IllegalArgumentException`() {
        assertThrows(IllegalArgumentException::class.java) {
            computeRewindTargetFrames(100_000L, 0, 100L)
        }
    }

    @Test
    fun `negative output rate throws IllegalArgumentException`() {
        assertThrows(IllegalArgumentException::class.java) {
            computeRewindTargetFrames(100_000L, -48000, 100L)
        }
    }

    @Test
    fun `negative rewindMs throws IllegalArgumentException`() {
        assertThrows(IllegalArgumentException::class.java) {
            computeRewindTargetFrames(100_000L, 48000, -100L)
        }
    }
}
