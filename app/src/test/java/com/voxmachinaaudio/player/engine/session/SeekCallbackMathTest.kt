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

package com.voxmachinaaudio.player.engine.session

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Regression contract for the four seek-callback formulas in SessionCreationDispatcher.
 *
 * [PacedStreamingSession] requires the Android audio stack and cannot be constructed in
 * JVM unit tests. The FLOAT domain (1) calls the PRODUCTION functions [SeekRouting.sourceRateHz] and
 * [SeekRouting.sourceFrames] (the binder's seek decision since the Coda of the Even Interval); domains 2-4
 * remain verbatim pure mirrors of their closures, asserted against the mirror helpers. The duration formula
 * is mirrored as in [SeekFrameConversionTest].
 *
 * TA1 (what tested): float-domain seek mapping through [SeekRouting] at the installed input rate (and its
 *   fallbacks), identity at equal rates, round trip within one frame across the standard pairs, no overflow at
 *   3 h / 192 kHz and monotonicity; plus the integer, DoP and native-DSD mirrors' arithmetic.
 * TA2 (user-observable): a seek lands within a frame of where the listener pointed, in the correct track of a
 *   gapless queue, at every standard rate pair, for tracks of any length.
 * TA3 (semantics): campaign I-C1 (seek at the installed rate) and I-C4 (tests call the production function).
 *   Declared fakes: domains 2-4 are hand mirrors of closures that cannot be reached without Android collaborators.
 *
 * Domains covered:
 *  1. Float session (WIDE policy / PCM resampled) — SeekRouting (production)
 *  2. Integer session (BP / Source Match) — lines 3541–3546
 *  3. DoP session (DSD over PCM, byte-domain) — lines 2969–2995
 *  4. Native DSD session (assembler-routed) — lines 3099–3103
 */
class SeekCallbackMathTest {

    // =========================================================================
    // Domain 1 — Float session (WIDE policy)
    // Production functions (SessionCreationDispatcher's binder calls SeekRouting.seek, which composes):
    //   SeekRouting.sourceRateHz(resampler?.inputRateHz, activeFloat?.format?.sampleRateHz, capturedSourceRateHz)
    //   SeekRouting.sourceFrames(trackRelative, rateHz, capturedOutputRateHz)
    // =========================================================================

    /**
     * The float-session seek mapping, through the PRODUCTION [SeekRouting] functions.
     * [activePipelineRateHz] is the resampler's installed input rate (`sessionResampler.inputRateHz`);
     * null simulates the initial-session window where no installed rate exists, so the captured rate serves.
     */
    private fun floatSeekToSource(
        trackRelative: Long,
        capturedSourceRateHz: Int,
        capturedOutputRateHz: Int,
        activePipelineRateHz: Int?,
    ): Long = SeekRouting.sourceFrames(
        trackRelative,
        SeekRouting.sourceRateHz(
            installedInputRateHz = activePipelineRateHz,
            activeFloatRateHz = null,
            capturedSourceRateHz = capturedSourceRateHz,
        ),
        capturedOutputRateHz,
    )

    /** Mirrors the duration formula used to produce output frame counts. */
    private fun floatDurationToOutput(sourceFrames: Long, sourceRateHz: Int, outputRateHz: Int): Long =
        if (sourceRateHz != outputRateHz && sourceRateHz > 0) {
            sourceFrames * outputRateHz.toLong() / sourceRateHz.toLong()
        } else {
            sourceFrames
        }

    private val ratePairs = listOf(
        44100 to 48000,
        44100 to 96000,
        44100 to 192000,
        48000 to 96000,
        48000 to 192000,
        88200 to 96000,
        88200 to 192000,
    )

    /**
     * TA1: With no installed rate, production [SeekRouting.sourceRateHz] yields the captured 44,100 and [SeekRouting.sourceFrames] maps 48,000 output frames to 44,100.
     * TA2: A seek before the first swap maps at the first track's own rate.
     * TA3: Campaign I-C1/I-C4; production functions, no fakes.
     */
    @Test
    fun `float - initial-session window (null pipeline) uses captured source rate`() {
        // no installed rate (null) → the captured source rate serves.
        val result = floatSeekToSource(48000L, capturedSourceRateHz = 44100, capturedOutputRateHz = 48000, activePipelineRateHz = null)
        // 48000 * 44100 / 48000 = 44100
        assertEquals(44100L, result)
    }

    /**
     * TA1: An installed rate of 96,000 yields 96,000 source frames at 1 s where the captured rate yields 44,100; the two differ.
     * TA2: After a gapless swap to a new rate a seek maps by the rate now playing.
     * TA3: Campaign I-C1; the installed rate is a plain Int here, the resampler-held field is covered by SeekRoutingTest/CodaSeekProductionPathRigTest.
     */
    @Test
    fun `float - post-drain-swap live rate replaces captured rate`() {
        val outputFrame = 48000L  // 1 second at 48 kHz output
        val liveResult  = floatSeekToSource(outputFrame, capturedSourceRateHz = 44100, capturedOutputRateHz = 48000, activePipelineRateHz = 96000)
        val staleResult = floatSeekToSource(outputFrame, capturedSourceRateHz = 44100, capturedOutputRateHz = 48000, activePipelineRateHz = null)
        // live: 48000 * 96000 / 48000 = 96000; stale: 44100
        assertEquals(96000L, liveResult)
        assertEquals(44100L, staleResult)
        assertNotEquals("live and stale must differ after drain-swap", liveResult, staleResult)
    }

    /**
     * TA1: An installed rate equal to the output rate makes production [SeekRouting.sourceFrames] return the frame unchanged.
     * TA2: A seek in a same-rate track lands exactly where chosen.
     * TA3: Campaign I-C1; production functions, no fakes.
     */
    @Test
    fun `float - live rate equals output rate yields identity`() {
        // installed rate == output rate → identity branch → sourceFrames = trackRelative
        val frame = 192000L
        val result = floatSeekToSource(frame, capturedSourceRateHz = 44100, capturedOutputRateHz = 192000, activePipelineRateHz = 192000)
        assertEquals("identity when live rate == output rate", frame, result)
    }

    /**
     * TA1: Production seek mapping applied to the mirrored duration formula recovers the source frame within one frame at every pair.
     * TA2: A seek lands within a frame of the intended instant at every standard rate pair.
     * TA3: Campaign I-C4. Declared fake: floatDurationToOutput is a hand mirror.
     */
    @Test
    fun `float - round-trip across all standard rate pairs bounded within 1 frame`() {
        for ((src, out) in ratePairs) {
            val originalSourceFrame = 1_000_000L
            val outputFrame = floatDurationToOutput(originalSourceFrame, src, out)
            val recovered = floatSeekToSource(outputFrame, src, out, activePipelineRateHz = null)
            val error = kotlin.math.abs(recovered - originalSourceFrame)
            assertTrue("$src→$out: round-trip error $error > 1 (recovered=$recovered)", error <= 1)
        }
    }

    /**
     * TA1: Production seek mapping over a 3 h 192 kHz track stays positive and within 0.1% of the source frame count (no 32-bit overflow).
     * TA2: Seeking in a very long track does not wrap or land in the wrong place.
     * TA3: Campaign I-C4. Declared fake: floatDurationToOutput is a hand mirror.
     */
    @Test
    fun `float - no overflow at 3-hour track at 192kHz source, 48kHz output`() {
        val sourceFrames = 3L * 3600 * 192000  // 2,073,600,000
        val outputFrames = floatDurationToOutput(sourceFrames, 192000, 48000)
        val recovered = floatSeekToSource(outputFrames, capturedSourceRateHz = 192000, capturedOutputRateHz = 48000, activePipelineRateHz = null)
        assertTrue("3h 192k→48k: recovered must be positive", recovered > 0)
        val errorFraction = kotlin.math.abs(recovered - sourceFrames).toDouble() / sourceFrames
        assertTrue("3h 192k→48k: round-trip error fraction $errorFraction too large", errorFraction < 0.001)
    }

    /**
     * TA1: Production seek mapping is non-decreasing over increasing output frames, at every pair.
     * TA2: Dragging a seek bar forward never moves playback backward.
     * TA3: Campaign I-C4; production functions, no fakes.
     */
    @Test
    fun `float - monotonicity — increasing output frames yield non-decreasing source frames`() {
        for ((src, out) in ratePairs) {
            var prev = -1L
            for (f in 0L..100_000L step 1000L) {
                val source = floatSeekToSource(f, src, out, activePipelineRateHz = null)
                assertTrue("$src→$out: non-monotonic at output=$f (source=$source, prev=$prev)", source >= prev)
                prev = source
            }
        }
    }

    // =========================================================================
    // Domain 2 — Integer session (BP / Source Match)
    // Production formula (SessionCreationDispatcher lines 3541–3545):
    //   val trackRelative = (sessionContinuousFrame - trackOffsetFrames()).coerceAtLeast(0)
    //   pipeline.requestSeek(trackRelative)
    //   return sessionContinuousFrame
    //
    // No rate conversion: source rate == output rate in BP/SM.
    // The value sent to pipeline.requestSeek is trackRelative (the offset-subtracted position).
    // The callback's *return value* is sessionContinuousFrame, not trackRelative —
    // this resets the pacing loop's framesEmitted to the original continuous position.
    // =========================================================================

    /** Value sent to pipeline.requestSeek. Mirrors lines 3542–3543. */
    private fun integerSeekPipelinePosition(sessionContinuousFrame: Long, trackOffset: Long): Long =
        (sessionContinuousFrame - trackOffset).coerceAtLeast(0)

    @Test
    fun `integer - seek at track start yields zero`() {
        // trackOffset == sessionContinuousFrame → trackRelative == 0
        assertEquals(0L, integerSeekPipelinePosition(sessionContinuousFrame = 5000L, trackOffset = 5000L))
    }

    @Test
    fun `integer - seek at mid-track is session minus offset`() {
        assertEquals(30_000L, integerSeekPipelinePosition(sessionContinuousFrame = 50_000L, trackOffset = 20_000L))
    }

    @Test
    fun `integer - negative would-be relative clamped to zero`() {
        // sessionContinuousFrame < trackOffset (e.g. stale seek arrives before adoption)
        assertEquals(0L, integerSeekPipelinePosition(sessionContinuousFrame = 100L, trackOffset = 500L))
    }

    @Test
    fun `integer - no rate scaling — position equals raw track-relative subtraction`() {
        val session = 100_000L
        val offset  = 25_000L
        assertEquals(session - offset, integerSeekPipelinePosition(session, offset))
    }

    @Test
    fun `integer - callback return is sessionContinuousFrame, not pipelinePosition`() {
        // Pacing loop uses the return value to reset framesEmitted.
        // When trackOffset > 0, pipelinePosition < sessionContinuousFrame — they must differ.
        val sessionContinuousFrame = 80_000L
        val trackOffset = 20_000L
        val pipelinePosition = integerSeekPipelinePosition(sessionContinuousFrame, trackOffset)
        // Production returns sessionContinuousFrame, not pipelinePosition.
        val callbackReturn = sessionContinuousFrame  // mirrors line 3544
        assertNotEquals(
            "callback return must differ from pipelinePosition when trackOffset > 0",
            pipelinePosition,
            callbackReturn,
        )
        assertEquals(sessionContinuousFrame, callbackReturn)
    }

    // =========================================================================
    // Domain 3 — DoP session (DSD over PCM)
    // Production formula (SessionCreationDispatcher lines 2969–2994), standard path
    // (assemblerSeekFn == null):
    //   val dsdBytesPerDopSample = 2
    //   val dsdByteOffset = trackRelative * dsdBytesPerDopSample
    //   val actualDsdOffset = swappableDsd.seekTo(dsdByteOffset)
    //   val actualTrackRelativeFrame = actualDsdOffset / dsdBytesPerDopSample
    //   return trackOffsetFrames() + actualTrackRelativeFrame
    //
    // When assemblerSeekFn != null: assemblerSeekFn.invoke(trackRelative) (straight delegation),
    //   return trackOffsetFrames() + actualFrame
    // =========================================================================

    /** Byte offset sent to SwappableDsdByteSource.seekTo. Mirrors line 2986. */
    private fun dopSeekByteOffset(trackRelative: Long): Long = trackRelative * 2

    /**
     * Frame result after seekTo returns [actualDsdOffset].
     * Mirrors line 2987 (the actualTrackRelativeFrame computation).
     */
    private fun dopSeekResult(actualDsdOffset: Long): Long = actualDsdOffset / 2

    /**
     * Full DoP callback return value (session-continuous).
     * Mirrors the complete callback return: trackOffsetFrames() + actualTrackRelativeFrame.
     * [trackOffset] = 0 for Track 1 / cold-start; non-zero after drain-swap.
     */
    private fun dopCallbackReturn(trackOffset: Long, actualDsdOffset: Long): Long =
        trackOffset + (actualDsdOffset / 2)

    @Test
    fun `dop - byte offset is 2x the frame position`() {
        assertEquals(2000L, dopSeekByteOffset(1000L))
        assertEquals(0L, dopSeekByteOffset(0L))
    }

    @Test
    fun `dop - actual frame result is half the byte offset returned by seekTo`() {
        // seekTo returns 88200 → actualTrackRelativeFrame = 44100
        assertEquals(44100L, dopSeekResult(88200L))
    }

    @Test
    fun `dop - odd byte snap — seekTo returns odd byte offset, result is truncated`() {
        // seekTo may return odd-aligned offset (not a valid DoP frame boundary).
        // Integer division truncates: 5 / 2 = 2 (not 2.5).
        assertEquals(2L, dopSeekResult(5L))
    }

    @Test
    fun `dop - round-trip byte math preserves frame at block boundaries`() {
        // For any even byte offset, dopSeekResult(dopSeekByteOffset(frame)) == frame.
        for (frame in listOf(0L, 1L, 44100L, 96000L, 1_000_000L)) {
            val byteOffset = dopSeekByteOffset(frame)
            val recovered  = dopSeekResult(byteOffset)
            assertEquals("dop round-trip frame=$frame", frame, recovered)
        }
    }

    @Test
    fun `dop - assemblerSeekFn delegation is identity`() {
        // When assemblerSeekFn is present, the result is exactly its return value.
        // Model as a lambda — no snap arithmetic involved.
        val trackRelative = 44100L
        val snappedByAssembler = 43776L  // assembler snapped to nearest block
        val assemblerSeekFn: (Long) -> Long = { _ -> snappedByAssembler }
        val result = assemblerSeekFn.invoke(trackRelative)
        assertEquals("assembler delegation returns assembler result", snappedByAssembler, result)
    }

    @Test
    fun `dop - zero position yields zero in both byte and frame domains`() {
        assertEquals(0L, dopSeekByteOffset(0L))
        assertEquals(0L, dopSeekResult(0L))
    }

    @Test
    fun `dop - drain-swap returns session-continuous (trackOffset + snappedRelative)`() {
        // Track 1 was 30s at 88200Hz DoP carrier → trackOffset = 2,646,000 frames.
        val trackOffset = 2_646_000L
        // User seeks to 10s into Track 2. seekTo returns aligned byte offset = 1,763,520.
        val actualDsdOffset = 1_763_520L  // → actualTrackRelativeFrame = 881,760
        val result = dopCallbackReturn(trackOffset, actualDsdOffset)
        assertEquals("session-continuous = offset + track-relative", trackOffset + 881_760L, result)
    }

    @Test
    fun `dop - drain-swap zero offset (Track 1) matches pre-fix behavior`() {
        // trackOffset = 0 on cold-start; dopCallbackReturn must equal bare dopSeekResult.
        val actualDsdOffset = 88_200L
        assertEquals(dopSeekResult(actualDsdOffset), dopCallbackReturn(0L, actualDsdOffset))
    }

    @Test
    fun `dop - drain-swap trackPositionFrames non-negative after seek with non-zero offset`() {
        // Regression guard: (framesEmitted - trackOffset).coerceAtLeast(0) must be
        // the track-relative snap result, not zero.
        val trackOffset = 1_411_200L
        val actualDsdOffset = 940_864L  // actualTrackRelativeFrame = 470_432
        val framesEmitted = dopCallbackReturn(trackOffset, actualDsdOffset)
        val trackPositionFrames = (framesEmitted - trackOffset).coerceAtLeast(0)
        assertEquals("trackPositionFrames must equal snapped track-relative frames", 470_432L, trackPositionFrames)
        assertTrue("must not clamp to zero", trackPositionFrames > 0)
    }

    // =========================================================================
    // Domain 4 — Native DSD session
    // Production formula (SessionCreationDispatcher lines 3099–3103):
    //   val trackRelative = (sessionContinuousFrame - trackOffsetFrames()).coerceAtLeast(0)
    //   val actualFrame = (nativeSession as PacedStreamingSession).assemblerSeekFn?.invoke(trackRelative) ?: trackRelative
    //   return trackOffsetFrames() + actualFrame
    // =========================================================================

    /**
     * Mirrors the native DSD seek result (track-relative).
     * [assemblerResult] = null simulates assemblerSeekFn being null → identity fallback.
     */
    private fun nativeSeekResult(trackRelative: Long, assemblerResult: Long?): Long =
        assemblerResult ?: trackRelative

    /**
     * Full Native DSD callback return value (session-continuous).
     * Mirrors: trackOffsetFrames() + (assemblerSeekFn?.invoke(trackRelative) ?: trackRelative).
     */
    private fun nativeCallbackReturn(trackOffset: Long, trackRelative: Long, assemblerResult: Long?): Long =
        trackOffset + (assemblerResult ?: trackRelative)

    /** trackOffset subtraction step, shared between domains but tested here for native. */
    private fun nativeTrackRelative(sessionContinuousFrame: Long, trackOffset: Long): Long =
        (sessionContinuousFrame - trackOffset).coerceAtLeast(0)

    @Test
    fun `native - assemblerSeekFn present — result is assembler return value`() {
        // Assembler snaps 1000 → 960 (e.g. 64-sample block boundary).
        val result = nativeSeekResult(trackRelative = 1000L, assemblerResult = 960L)
        assertEquals(960L, result)
    }

    @Test
    fun `native - assemblerSeekFn null — result is trackRelative (identity fallback)`() {
        val result = nativeSeekResult(trackRelative = 44100L, assemblerResult = null)
        assertEquals(44100L, result)
    }

    @Test
    fun `native - zero position is zero in both assembler and fallback paths`() {
        assertEquals(0L, nativeSeekResult(0L, assemblerResult = 0L))
        assertEquals(0L, nativeSeekResult(0L, assemblerResult = null))
    }

    @Test
    fun `native - assembler snaps backward — snapped result less than requested is valid`() {
        val trackRelative = 1000L
        val snapped = 896L  // snapped to prior block boundary
        val result = nativeSeekResult(trackRelative, assemblerResult = snapped)
        assertTrue("backward snap must be less than requested", result < trackRelative)
        assertEquals(896L, result)
    }

    @Test
    fun `native - trackOffset subtraction applies before assembler`() {
        val sessionContinuousFrame = 100_000L
        val trackOffset = 20_000L
        val trackRelative = nativeTrackRelative(sessionContinuousFrame, trackOffset)
        // Assembler sees track-relative position, not session-continuous position.
        assertEquals(80_000L, trackRelative)
        // Final result with assembler snap
        val snapped = 79_872L
        assertEquals(snapped, nativeSeekResult(trackRelative, assemblerResult = snapped))
    }

    @Test
    fun `native - drain-swap returns session-continuous (trackOffset + snappedRelative)`() {
        // Track 1 was 30s at 2.8224MHz DSD64 / 88200Hz packing → trackOffset = 2,646,000.
        val trackOffset = 2_646_000L
        val sessionContinuousFrame = trackOffset + 470_400L  // seek to 10s into Track 2 (47040fps)
        val trackRelative = nativeTrackRelative(sessionContinuousFrame, trackOffset)
        assertEquals(470_400L, trackRelative)
        val snapped = 470_016L  // assembler block-aligned
        val result = nativeCallbackReturn(trackOffset, trackRelative, assemblerResult = snapped)
        assertEquals("session-continuous = offset + snapped", trackOffset + snapped, result)
    }

    @Test
    fun `native - drain-swap zero offset (Track 1) matches pre-fix behavior`() {
        // trackOffset = 0 on cold-start; nativeCallbackReturn must equal bare nativeSeekResult.
        val trackRelative = 44100L
        val snapped = 43776L
        assertEquals(
            nativeSeekResult(trackRelative, assemblerResult = snapped),
            nativeCallbackReturn(0L, trackRelative, assemblerResult = snapped),
        )
    }

    @Test
    fun `native - drain-swap trackPositionFrames non-negative after seek with non-zero offset`() {
        // Regression guard: (framesEmitted - trackOffset).coerceAtLeast(0) must equal
        // the snapped track-relative result, not zero.
        val trackOffset = 1_411_200L
        val trackRelative = 470_400L
        val snapped = 470_016L
        val framesEmitted = nativeCallbackReturn(trackOffset, trackRelative, assemblerResult = snapped)
        val trackPositionFrames = (framesEmitted - trackOffset).coerceAtLeast(0)
        assertEquals("trackPositionFrames must equal snapped track-relative", snapped, trackPositionFrames)
        assertTrue("must not clamp to zero", trackPositionFrames > 0)
    }

    @Test
    fun `native - drain-swap identity fallback is also session-continuous`() {
        // When assemblerSeekFn is null, fallback is trackRelative; callback still adds offset.
        val trackOffset = 960_000L
        val trackRelative = 192_000L
        val result = nativeCallbackReturn(trackOffset, trackRelative, assemblerResult = null)
        assertEquals(trackOffset + trackRelative, result)
    }
}
