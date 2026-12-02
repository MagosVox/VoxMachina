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

// V.6-field-fix: Unit tests for HereticalSeekMath.outputToSource.
// MIRROR: audio SeekFrameConversionTest patterns (same formulas, independent test class).
// Zero engine.* or audio.* imports — Hard Seal.
package com.voxmachinaaudio.player.heretical

import com.voxmachinaaudio.player.heretical.session.HereticalSeekMath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Focused unit tests for [HereticalSeekMath.outputToSource].
 *
 * Guards the four properties of the canonical formula:
 *
 * 1. **Identity when rates match** — no conversion when source == output rate.
 * 2. **Correct scaling when rates differ** — the classic 44.1 → 48 kHz upsampling case:
 *    `outputToSource(48000, 44100, 48000) == 44100`. This is the bug-prevention case:
 *    before the fix a near-end seek at 44.1 kHz source upsampled to 48 kHz AudioTrack
 *    would pass the raw output-domain frame (48000) to the source, overshooting source
 *    end → false exhaustion → track skip.
 * 3. **Zero → zero** — zero input produces zero regardless of rate relationship.
 * 4. **Near-end no-overshoot** — at the last output frame of a 44.1 kHz track played at
 *    48 kHz, the source-domain frame must be ≤ the source frame count.
 *
 * MIRROR: audio SeekFrameConversionTest — keep formulas in sync with the canonical copy.
 *
 * Origin: V.6-field-fix (Wayward Rite).
 */
class HereticalSeekMathTest { // V.6-field-fix

    // ── Test 1: identity when rates match ────────────────────────────────────────────

    /**
     * When source rate equals output rate (no resampling active), [outputToSource]
     * must return [outputFrames] unchanged regardless of the absolute rate value.
     */
    @Test
    fun outputToSource_identityWhenRatesMatch() { // V.6-field-fix
        val cases = listOf(44_100, 48_000, 88_200, 96_000, 176_400, 192_000, 352_800)
        for (rate in cases) {
            val frames = 100_000L
            val result = HereticalSeekMath.outputToSource(frames, rate, rate)
            assertEquals(
                "outputToSource with equal rates ($rate Hz) must return input unchanged. " +
                    "Got $result, expected $frames.",
                frames, result,
            )
        }
    }

    // ── Test 2: 44.1 kHz source → 48 kHz output (the bug case) ──────────────────────

    /**
     * The canonical fix case: 44.1 kHz FLAC upsampled to 48 kHz AudioTrack.
     *
     * `outputToSource(48000L, sourceRateHz=44100, outputRateHz=48000)` must return 44100.
     *
     * Before the fix, the seek called `extractorSource.seekTo(48000)` for a 44.1 kHz
     * source that is only 44100 frames long — overshooting source end, producing false
     * exhaustion and an unwanted track skip.
     */
    @Test
    fun outputToSource_44100source_48000output_caseFromBugReport() { // V.6-field-fix
        val result = HereticalSeekMath.outputToSource(
            outputFrames = 48_000L,
            sourceRateHz = 44_100,
            outputRateHz = 48_000,
        )
        assertEquals(
            "outputToSource(48000, 44100, 48000) must equal 44100. " +
                "This is the exact near-end seek case that caused false exhaustion / track skip. " +
                "Got $result.",
            44_100L, result,
        )
    }

    // ── Test 3: zero input → zero output ─────────────────────────────────────────────

    /**
     * Zero frames at start of track must remain zero in all rate combinations.
     * Guards the beginning-of-track edge case: seek to 0 must not produce a non-zero
     * source offset (which would skip the track opening silently).
     */
    @Test
    fun outputToSource_zeroInput_alwaysZero() { // V.6-field-fix
        val ratePairs = listOf(
            44_100 to 48_000,
            48_000 to 44_100,
            44_100 to 44_100,
            96_000 to 48_000,
        )
        for ((src, out) in ratePairs) {
            val result = HereticalSeekMath.outputToSource(0L, src, out)
            assertEquals(
                "outputToSource(0L, $src, $out) must return 0. Got $result.",
                0L, result,
            )
        }
    }

    // ── Test 4: near-end case — source frame must not exceed source length ────────────

    /**
     * For a 44.1 kHz source of exactly [sourceLengthFrames] frames, played via a 48 kHz
     * AudioTrack, the last output-domain frame (scaled up by 48/44.1) must convert back
     * to a source-domain frame that is ≤ [sourceLengthFrames].
     *
     * This is the no-overshoot invariant: the fix must prevent the seek from addressing
     * a frame beyond the actual source length.
     */
    @Test
    fun outputToSource_nearEnd_noSourceOvershoot() { // V.6-field-fix
        val sourceLengthFrames = 44_100L       // 1 second at 44.1 kHz
        val sourceRateHz = 44_100
        val outputRateHz = 48_000

        // The last output frame for a 44.1 kHz track played at 48 kHz.
        val lastOutputFrame = sourceLengthFrames * outputRateHz / sourceRateHz  // = 48000

        val srcFrame = HereticalSeekMath.outputToSource(lastOutputFrame, sourceRateHz, outputRateHz)

        assertTrue(
            "Near-end seek: source frame ($srcFrame) must not exceed source length ($sourceLengthFrames). " +
                "An overshoot here would cause false exhaustion → unwanted track skip. " +
                "lastOutputFrame=$lastOutputFrame, sourceRate=$sourceRateHz, outputRate=$outputRateHz.",
            srcFrame <= sourceLengthFrames,
        )
    }

    // ── Test 5: downsampling direction (96 kHz → 48 kHz) ─────────────────────────────

    /**
     * Downsampling: 96 kHz source playing through a 48 kHz AudioTrack.
     * Output frame 48000 → source frame 96000 (higher frame number, lower physical time).
     */
    @Test
    fun outputToSource_downsamplingDirection_scalesCorrectly() { // V.6-field-fix
        val result = HereticalSeekMath.outputToSource(
            outputFrames = 48_000L,
            sourceRateHz = 96_000,
            outputRateHz = 48_000,
        )
        assertEquals(
            "outputToSource(48000, 96000, 48000) must equal 96000 (downsample: source has 2× frames). " +
                "Got $result.",
            96_000L, result,
        )
    }

    // ── Test 6: zero outputRateHz guard — must not throw, returns input unchanged ─────

    /**
     * If [outputRateHz] is 0 (defensive guard for misconfigured sessions), the method
     * must not throw [ArithmeticException] and must return [outputFrames] unchanged.
     */
    @Test
    fun outputToSource_zeroOutputRate_returnsInputUnchanged() { // V.6-field-fix
        val result = HereticalSeekMath.outputToSource(
            outputFrames = 12_345L,
            sourceRateHz = 44_100,
            outputRateHz = 0,
        )
        assertEquals(
            "outputToSource with outputRateHz=0 must return outputFrames unchanged (no division). " +
                "Got $result.",
            12_345L, result,
        )
    }
}
