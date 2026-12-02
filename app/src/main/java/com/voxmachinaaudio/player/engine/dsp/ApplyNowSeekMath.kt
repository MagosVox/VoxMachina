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

/**
 * Pure math helper for the DSP "Apply Now" seek-flush primitive.
 *
 * The seek-flush mechanic is shared by every DSP stage that exposes an "Apply
 * Now" affordance to the user. The EQ apply (100ms backward seek) and the
 * resampler apply (500ms backward seek) are the live consumers.
 *
 * **The math:**
 * ```
 * rewindFrames = (outputSampleRateHz * rewindMs) / 1000      (output-domain)
 * seekTarget   = max(0, currentTrackOutputFrames - rewindFrames)
 * ```
 *
 * **Domain invariants — the same math used everywhere else:**
 * - `currentTrackOutputFrames` is OUTPUT-domain track-relative frames. On a
 *   44.1 kHz source upsampled to 192 kHz output, frame 19200 = 100 ms of
 *   audible time = the correct rewind anchor. The canonical source is
 *   `pacing.trackDeployedFrames`, which is documented as output-domain in
 *   `PacingDiagnostics.kt:109` ("Current track duration in output-domain
 *   frames. §PS7 engine truth").
 * - `outputSampleRateHz` is the session's OUTPUT rate (the DAC's settled
 *   rate), not the source file's rate. The canonical source is
 *   `activeSessionSpec.sampleRateHz` — the existing convention is established
 *   at `PlaybackEngine.kt:1322, 1502, 1520` where the same field is read into
 *   a variable named `rateHz`.
 * - The returned `seekTarget` is OUTPUT-domain track-relative frames, suitable
 *   as the direct argument to `PlaybackEngine.seekTo(trackRelativeFrames)`.
 *   The conversion to source-domain (when the float pipeline is resampling)
 *   happens inside the session via the `onSeekRequested` callback using the
 *   canonical `seekOutputToSource` math from `SeekFrameConversionTest`. This
 *   helper does NOT perform that conversion — it stays entirely in the output
 *   domain so that the rewind window represents a fixed amount of audible
 *   time regardless of source/output rate ratio.
 *
 * **Overflow safety:** `outputSampleRateHz` is widened to `Long` at the
 * multiplication so that even at 768 kHz × 10000 ms = 7.68 × 10^9 the
 * intermediate fits comfortably in Long.MAX_VALUE (~9.2 × 10^18). Integer
 * arithmetic otherwise — no float drift, deterministic, monotonic, matching
 * the canonical seek-frame conversion pattern in `SeekFrameConversionTest`.
 *
 * **Sub-frame truncation:** the integer division truncates fractional frames.
 * At 44100 Hz × 100 ms = 4410 frames exactly (no truncation). At 44100 Hz ×
 * 33 ms = 1455 frames (33.0 ms − 22.7 µs error). The truncation is bounded
 * by 1 frame in the floor direction at any rate; for the canonical 100 ms /
 * 500 ms rewind values at standard PCM rates, all results are exact integers.
 *
 * **Pure logic only.** No engine, no session, no Android. Constructed and
 * tested as a POJO. Mirrors the `DistressCanary` and `SeekFrameConversionTest`
 * patterns the codebase uses for engine math.
 */
object ApplyNowSeekMath {

    /**
     * Compute the output-domain seek target for a DSP "Apply Now" backward rewind.
     *
     * @param currentTrackOutputFrames Track-relative position in output-domain
     *   frames. Typically [com.voxmachinaaudio.player.audio.diagnostics.PacingDiagnostics.trackDeployedFrames].
     *   Must be non-negative.
     * @param outputSampleRateHz The session's output sample rate in Hz.
     *   Typically `activeSessionSpec.sampleRateHz`. Must be positive.
     * @param rewindMs The rewind window in milliseconds. Must be non-negative.
     *   Zero is permitted and returns [currentTrackOutputFrames] unchanged.
     *
     * @return Output-domain track-relative frame target, clamped to ≥ 0.
     *   Suitable as the direct argument to `PlaybackEngine.seekTo(trackRelativeFrames)`.
     */
    fun computeRewindTargetFrames(
        currentTrackOutputFrames: Long,
        outputSampleRateHz: Int,
        rewindMs: Long,
    ): Long {
        require(currentTrackOutputFrames >= 0L) {
            "currentTrackOutputFrames must be non-negative, got $currentTrackOutputFrames"
        }
        require(outputSampleRateHz > 0) {
            "outputSampleRateHz must be positive, got $outputSampleRateHz"
        }
        require(rewindMs >= 0L) {
            "rewindMs must be non-negative, got $rewindMs"
        }
        // Long widening at the multiplication: handles 768kHz × 10000ms without overflow.
        val rewindFrames = (outputSampleRateHz.toLong() * rewindMs) / 1000L
        return (currentTrackOutputFrames - rewindFrames).coerceAtLeast(0L)
    }
}
