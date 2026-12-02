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

import com.voxmachinaaudio.player.engine.session.SeekRouting
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Tests for the seek frame conversion and duration frame conversion
 * formulas used when sessions are resampled (WIDE policy).
 *
 * Pure arithmetic — no Android, no pipeline, no session.
 *
 * TA1 (what tested): the seek mapping is the PRODUCTION [SeekRouting.sourceFrames] / [SeekRouting.sourceRateHz]
 *   (called by SeekRouting.seek, which the seek binder calls); the duration mapping is a verbatim mirror of
 *   SessionCreationDispatcher's `outputTargetFrames` computation. Asserted: round trip within one frame at every
 *   standard pair, identity at equal rates, the installed rate preferred over the captured rate, truncation
 *   bounds, no overflow.
 * TA2 (user-observable): a WIDE-policy seek lands where the listener pointed, and the displayed duration matches
 *   the audible length, after a gapless change of source rate.
 * TA3 (semantics): campaign I-C1 (seek at the installed input rate) and I-C4 (tests call the production
 *   function); the duration mirror is a declared hand copy.
 *
 * The formulas under test:
 * - Seek: `sourceFrames = trackRelative * sourceRate / outputRate`
 *   (SeekRouting.sourceFrames, reached from SessionCreationDispatcher's onSeekRequested binder)
 * - Duration: `outputTargetFrames = targetFrames * outputRate / sourceRate`
 *   (SessionCreationDispatcher.createFloatSessionFromContext, outputTargetFrames computation)
 *
 * These are integer divisions. The hazard is truncation at non-integer
 * rate ratios (44100/48000 = 0.91875). Tests verify round-trip fidelity
 * and boundary behavior at all standard rate pairs.
 */
class SeekFrameConversionTest {

    // ---- The seek mapping is production; the duration mapping mirrors SessionCreationDispatcher ----

    /** Output-domain → source-domain (seek callback): the production function. */
    private fun seekOutputToSource(
        trackRelativeOutputFrames: Long,
        sourceRateHz: Int,
        outputRateHz: Int,
    ): Long = SeekRouting.sourceFrames(trackRelativeOutputFrames, sourceRateHz, outputRateHz)

    /** Source-domain → output-domain (duration computation). */
    private fun durationSourceToOutput(
        sourceFrames: Long,
        sourceRateHz: Int,
        outputRateHz: Int,
    ): Long = if (sourceRateHz != outputRateHz && sourceRateHz > 0) {
        sourceFrames * outputRateHz.toLong() / sourceRateHz.toLong()
    } else {
        sourceFrames
    }

    // Standard rate pairs encountered in production
    private val ratePairs = listOf(
        44100 to 48000,   // WIDE on TC44Grip (the bug trigger)
        44100 to 96000,
        44100 to 192000,
        48000 to 96000,
        48000 to 192000,
        88200 to 96000,
        88200 to 192000,
    )

    // ---- Seek conversion tests ----

    /**
     * TA1: Production [SeekRouting.sourceFrames] at output frame 0 for every standard (source, output) rate pair yields 0.
     * TA2: A seek to the start of a track lands at the start of the track at any rate pair.
     * TA3: Campaign I-C1/I-C4; the called function is production, nothing mirrored.
     */
    @Test
    fun `seek at zero is zero for all rate pairs`() {
        for ((src, out) in ratePairs) {
            assertEquals("$src→$out: seek(0)", 0L, seekOutputToSource(0, src, out))
        }
    }

    /**
     * TA1: Production [SeekRouting.sourceFrames] with equal source and output rates returns the frame unchanged.
     * TA2: With no resampling in play a seek lands on exactly the frame the listener chose.
     * TA3: Campaign I-C1/I-C4; production function, no fakes.
     */
    @Test
    fun `seek identity when rates match`() {
        val frame = 1_000_000L
        assertEquals(frame, seekOutputToSource(frame, 48000, 48000))
    }

    /**
     * TA1: Production [SeekRouting.sourceFrames] maps 48,000 output frames (1 s) at 44,100 -> 48,000 to source frame 44,100.
     * TA2: A seek to one second lands at one second of the source, not of the output.
     * TA3: Campaign I-C1/I-C4; production function, hand-figured expectation.
     */
    @Test
    fun `seek 44100 to 48000 at 1 second`() {
        // 1 second of output = 48000 frames. Source = 44100 * 48000 / 48000 = 44100.
        assertEquals(44100L, seekOutputToSource(48000, 44100, 48000))
    }

    /**
     * TA1: Production [SeekRouting.sourceFrames] applied to the mirrored source-to-output duration returns within one frame of the original, at every pair.
     * TA2: A seek lands within a frame of the intended instant after any rate conversion.
     * TA3: Campaign I-C4. Declared fake: the duration mapping is a verbatim hand mirror of SessionCreationDispatcher.
     */
    @Test
    fun `seek round-trip error bounded within 1 frame`() {
        // source → output → source should be within ±1 frame of original.
        for ((src, out) in ratePairs) {
            val originalSourceFrame = 1_000_000L
            val outputFrame = durationSourceToOutput(originalSourceFrame, src, out)
            val recoveredSourceFrame = seekOutputToSource(outputFrame, src, out)
            val error = kotlin.math.abs(recoveredSourceFrame - originalSourceFrame)
            assertTrue(
                "$src→$out: round-trip error $error > 1 (original=$originalSourceFrame, recovered=$recoveredSourceFrame)",
                error <= 1,
            )
        }
    }

    /**
     * TA1: A 10 s 44.1 kHz track's output duration at 48 kHz (480,000) maps back through production [SeekRouting.sourceFrames] to exactly 441,000 source frames.
     * TA2: A seek to the end of a track reaches the true end, not short or beyond it.
     * TA3: Campaign I-C4. Declared fake: the duration mapping is a hand mirror.
     */
    @Test
    fun `seek at track end matches source duration`() {
        // A 44100Hz track of exactly 10 seconds = 441000 source frames.
        // Output duration at 48000Hz = 441000 * 48000 / 44100 = 480000.
        // Seeking to output frame 480000 should map back to ~441000 source frames.
        val sourceFrames = 441000L
        val outputFrames = durationSourceToOutput(sourceFrames, 44100, 48000)
        assertEquals("10s at 48kHz = 480000", 480000L, outputFrames)
        val seekBack = seekOutputToSource(outputFrames, 44100, 48000)
        assertEquals("Full round trip at 10s boundary", sourceFrames, seekBack)
    }

    /**
     * TA1: Production [SeekRouting.sourceFrames] at the last output frame never exceeds the source duration, at every pair.
     * TA2: A seek near the end never lands past the end of the track.
     * TA3: Campaign I-C4. Declared fake: the duration mapping is a hand mirror.
     */
    @Test
    fun `seek never exceeds source duration`() {
        // At any output position within the track, the source position
        // must not exceed the source frame count.
        for ((src, out) in ratePairs) {
            val sourceDuration = 441000L  // 10s at 44100
            val outputDuration = durationSourceToOutput(sourceDuration, src, out)
            // Seek to the last output frame
            val sourcePos = seekOutputToSource(outputDuration, src, out)
            assertTrue(
                "$src→$out: source pos $sourcePos > source duration $sourceDuration",
                sourcePos <= sourceDuration,
            )
        }
    }

    /**
     * TA1: Production [SeekRouting.sourceFrames] is non-decreasing over increasing output frames, at every pair.
     * TA2: Dragging a seek bar forward never moves playback backward.
     * TA3: Campaign I-C4; production function, no fakes.
     */
    @Test
    fun `seek monotonicity preserved`() {
        // Increasing output positions must yield non-decreasing source positions.
        for ((src, out) in ratePairs) {
            var prevSource = -1L
            for (outputFrame in 0L..100000L step 1000) {
                val sourceFrame = seekOutputToSource(outputFrame, src, out)
                assertTrue(
                    "$src→$out: non-monotonic at output=$outputFrame (source=$sourceFrame, prev=$prevSource)",
                    sourceFrame >= prevSource,
                )
                prevSource = sourceFrame
            }
        }
    }

    // ---- Duration conversion tests ----

    @Test
    fun `duration identity when rates match`() {
        assertEquals(441000L, durationSourceToOutput(441000L, 48000, 48000))
    }

    @Test
    fun `duration 44100 to 48000 at standard lengths`() {
        // 10s: 441000 → 480000
        assertEquals(480000L, durationSourceToOutput(441000L, 44100, 48000))
        // 1s: 44100 → 48000
        assertEquals(48000L, durationSourceToOutput(44100L, 44100, 48000))
        // 3:30 (210s): 9261000 → 10080000
        assertEquals(10080000L, durationSourceToOutput(9261000L, 44100, 48000))
    }

    @Test
    fun `duration upsampling always produces more frames`() {
        for ((src, out) in ratePairs) {
            if (out > src) {
                val sourceFrames = 441000L
                val outputFrames = durationSourceToOutput(sourceFrames, src, out)
                assertTrue(
                    "$src→$out: output ($outputFrames) should exceed source ($sourceFrames)",
                    outputFrames > sourceFrames,
                )
            }
        }
    }

    @Test
    fun `duration preserves time within 1ms`() {
        // The converted frame count should represent the same wall-clock
        // time as the source, within 1ms tolerance.
        for ((src, out) in ratePairs) {
            val sourceDurationFrames = 441000L  // 10s at 44100
            val sourceTimeMs = sourceDurationFrames * 1000.0 / src
            val outputFrames = durationSourceToOutput(sourceDurationFrames, src, out)
            val outputTimeMs = outputFrames * 1000.0 / out
            val errorMs = kotlin.math.abs(outputTimeMs - sourceTimeMs)
            assertTrue(
                "$src→$out: time error ${errorMs}ms > 1ms",
                errorMs < 1.0,
            )
        }
    }

    // ---- Drain-swap live-rate tests ----

    /**
     * The binder's mapping through the PRODUCTION [SeekRouting.sourceRateHz] and [SeekRouting.sourceFrames]:
     * the rate is the resampler's installed input rate when positive, else the captured rate.
     * In tests, [activePipelineRateHz] is `sessionResampler.inputRateHz` (the installed rate), or null to
     * simulate the initial-session window (no installed rate yet).
     */
    private fun seekOutputToSourceLive(
        trackRelativeOutputFrames: Long,
        capturedSourceRateHz: Int,
        capturedOutputRateHz: Int,
        activePipelineRateHz: Int?,
    ): Long = SeekRouting.sourceFrames(
        trackRelativeOutputFrames,
        SeekRouting.sourceRateHz(
            installedInputRateHz = activePipelineRateHz,
            activeFloatRateHz = null,
            capturedSourceRateHz = capturedSourceRateHz,
        ),
        capturedOutputRateHz,
    )

    /**
     * TA1: Production [SeekRouting.sourceRateHz] + [SeekRouting.sourceFrames] with an installed rate of 96,000 vs none (captured 44,100) give 96,000 and 44,100 source frames at 1 s, and they differ.
     * TA2: After a gapless change of source rate a seek maps by the rate now playing.
     * TA3: Campaign I-C1 (installed input rate first). The installed rate is supplied as a plain Int; the resampler-held field is covered by SeekRoutingTest and CodaSeekProductionPathRigTest.
     */
    @Test
    fun `drain-swap - live pipeline rate used instead of captured rate`() {
        // Session built for 44100Hz track, output at 192000Hz.
        val capturedSourceRateHz = 44100
        val capturedOutputRateHz = 192000
        // After drain-swap to a 96000Hz track, the resampler's installed input rate = 96000.
        val activePipelineRateHz = 96000

        // 1 second of output = 192000 frames.
        val outputFrame = 192000L

        val liveResult = seekOutputToSourceLive(outputFrame, capturedSourceRateHz, capturedOutputRateHz, activePipelineRateHz)
        val staleResult = seekOutputToSourceLive(outputFrame, capturedSourceRateHz, capturedOutputRateHz, null)

        // Live result: 192000 * 96000 / 192000 = 96000 (1 second at 96kHz).
        assertEquals("live rate (96k) should yield 96000 source frames at 1s", 96000L, liveResult)
        // Stale (captured) result: 192000 * 44100 / 192000 = 44100 (1 second at 44.1kHz).
        assertEquals("stale rate (44.1k) would have yielded 44100 source frames at 1s", 44100L, staleResult)
        // The two must differ — this is the bug the fix closes.
        assertTrue(
            "live and stale results must differ (live=$liveResult, stale=$staleResult)",
            liveResult != staleResult,
        )
    }

    /**
     * TA1: With no installed rate production [SeekRouting.sourceRateHz] falls through to the captured rate, equal to the plain [SeekRouting.sourceFrames] baseline.
     * TA2: A seek in the first track, before any swap, maps at that track's own rate.
     * TA3: Campaign I-C1 (captured rate remains the fallback); production functions, no fakes.
     */
    @Test
    fun `drain-swap - fallback to captured rate when pipeline not yet set`() {
        // Initial-session window: activePipelineRateHz is null (pipeline not yet installed).
        // Must behave identically to the pre-fix path.
        val capturedSourceRateHz = 44100
        val capturedOutputRateHz = 192000
        val outputFrame = 192000L

        val result = seekOutputToSourceLive(outputFrame, capturedSourceRateHz, capturedOutputRateHz, null)
        val baseline = seekOutputToSource(outputFrame, capturedSourceRateHz, capturedOutputRateHz)

        assertEquals("null pipeline falls back to capturedSourceRateHz", baseline, result)
    }

    /**
     * TA1: With an installed rate equal to the output rate production [SeekRouting.sourceFrames] returns the frame unchanged.
     * TA2: A seek in a track whose rate equals the output rate lands exactly where chosen.
     * TA3: Campaign I-C1; production functions, no fakes.
     */
    @Test
    fun `drain-swap - live rate identity when live matches output rate`() {
        // Edge case: drain-swap lands on a track whose rate equals the output rate.
        // installed rate == output rate → identity branch → sourceFrames = trackRelative.
        val outputFrame = 192000L
        val result = seekOutputToSourceLive(outputFrame, 44100, 192000, 192000)
        assertEquals("when live rate == output rate, result is identity", outputFrame, result)
    }

    // ---- Overflow guard ----

    @Test
    fun `no overflow at long track durations`() {
        // 3-hour track at 192kHz = 2_073_600_000 frames. Verify no int overflow.
        val sourceFrames = 3L * 3600 * 192000  // 2,073,600,000
        val outputFrames = durationSourceToOutput(sourceFrames, 192000, 192000)
        assertEquals(sourceFrames, outputFrames)

        // Cross-rate: 3 hours at 44100 → 48000
        val src3h = 3L * 3600 * 44100  // 476,280,000
        val out3h = durationSourceToOutput(src3h, 44100, 48000)
        assertTrue("3h cross-rate should not overflow", out3h > 0)
        val timeMs = out3h * 1000.0 / 48000
        assertTrue("3h should be ~10800000ms", kotlin.math.abs(timeMs - 10800000.0) < 1000.0)
    }
}
