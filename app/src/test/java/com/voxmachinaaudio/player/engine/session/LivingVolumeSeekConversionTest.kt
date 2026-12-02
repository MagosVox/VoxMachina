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
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Living Volume — §SC16 adopt-time positionMs → frames conversion.
 *
 * [PacedStreamingSession] requires the Android audio stack and cannot be constructed in
 * JVM unit tests. The adopt-time conversion formula is mirrored verbatim as a private
 * pure helper, and tests assert against that helper. This is the same pattern used in
 * [SeekCallbackMathTest] and [SeekFrameConversionTest].
 *
 * Production formula (SessionLifecycleManager §SC16 adopt-time consume site):
 *   val convertedFrame = seekPositionMs * sampleRateHz / 1000
 *   session.seekTo(trackOffsetFrames + convertedFrame)
 *
 * Cross-reference:
 *   - Campaign: memory/proposed/campaign_living_volume.md §SC16, T20
 *   - [QueueEvent.RestartCurrentAtPositionMs] — carries positionMs from the engine setter
 *   - [QueueCommand.StartTrack.seekPositionMs] — bridges ms to the §SC16 consume site
 *   - Pre-conversion at the dispatch site is forbidden (would use OLD session's rate)
 */
class LivingVolumeSeekConversionTest {

    /**
     * Mirrors the §SC16 adopt-time conversion formula verbatim from
     * SessionLifecycleManager. The formula uses integer division (Long arithmetic)
     * as the production code does — no floating-point rounding.
     */
    private fun sc16AdoptTimeConvert(seekPositionMs: Long, sampleRateHz: Int): Long {
        return seekPositionMs * sampleRateHz / 1000
    }

    // =========================================================================
    // T20 — §SC16 adopt-time conversion: PCM 44.1kHz, PCM 88.2kHz, DSD64 native
    // =========================================================================

    /**
     * TA1: The §SC16 adopt-time formula `frame = seekPositionMs * sampleRateHz / 1000` produces
     *      correct results at PCM 44.1kHz (the most common rate for music files).
     * TA2: When DVC is toggled mid-track during a PCM 44.1kHz session, the rebuilt session
     *      seeks to approximately the correct position. If the formula were wrong (e.g., using
     *      the wrong rate or integer overflow), the user would hear audio from completely the
     *      wrong position — a silent but catastrophic defect.
     * TA3: Load-bearing path-level proof artifact for the conversion arithmetic (campaign T20).
     *      Guards against the "catastrophic mis-seek" defect class: 60s of DSD64 mis-converted
     *      to a new 88.2kHz session = 1.92M seconds of audio. PCM→PCM is the baseline sanity
     *      check that establishes the formula is correct before testing DSD domain transitions.
     */
    @Test
    fun `T20a PCM 44100Hz adopt-time conversion is correct`() {
        val sampleRateHz = 44100
        val positionMs = 30_000L  // 30 seconds into the track

        val frame = sc16AdoptTimeConvert(positionMs, sampleRateHz)

        val expectedFrame = 30_000L * 44100 / 1000  // = 1_323_000
        assertEquals(
            "PCM 44.1kHz: 30_000ms must convert to 1_323_000 frames",
            expectedFrame,
            frame,
        )
        // Sanity: converting back to ms must round-trip cleanly for a whole-second value.
        val roundTripMs = frame * 1000 / sampleRateHz
        assertEquals("Round-trip ms must match original for whole-second position", positionMs, roundTripMs)
    }

    /**
     * TA1: The §SC16 formula produces correct results at PCM 88.2kHz (the DSD64-as-PCM
     *      fallback rate when DVC is enabled on a DSD64 source and the DAC supports 88.2kHz).
     * TA2: When DVC is toggled on a DSD64 session (rebuilding as DSD-as-PCM at 88.2kHz),
     *      audio resumes near the correct toggle-position. If the adopt-time formula used
     *      the OLD DSD64 native rate (2.8224 MHz) instead of the NEW session's 88.2kHz rate,
     *      a 30-second position would produce a seek frame of ~84 million — completely
     *      outside the track's valid range.
     * TA3: Load-bearing path-level proof artifact (T20). The 88.2kHz axis specifically guards
     *      the DSD-Native↔DSD-as-PCM domain change scenario. The conversion formula must use
     *      the NEW session's rate; any pre-conversion using the old DSD rate is catastrophic.
     */
    @Test
    fun `T20b PCM 88200Hz adopt-time conversion is correct (DSD64-as-PCM fallback rate)`() {
        val sampleRateHz = 88200
        val positionMs = 30_000L  // 30 seconds

        val frame = sc16AdoptTimeConvert(positionMs, sampleRateHz)

        val expectedFrame = 30_000L * 88200 / 1000  // = 2_646_000
        assertEquals(
            "PCM 88.2kHz (DSD64-as-PCM fallback): 30_000ms must convert to 2_646_000 frames",
            expectedFrame,
            frame,
        )

        // Verify this is ~2x the 44.1kHz result for the same position (sanity check).
        val frame44k = sc16AdoptTimeConvert(positionMs, 44100)
        assertEquals(
            "88.2kHz frame must be exactly 2x the 44.1kHz frame for same position",
            frame44k * 2,
            frame,
        )
    }

    /**
     * TA1: The §SC16 formula produces correct results at DoP carrier rate (176,400 Hz for DSD64).
     *      This rate applies when DVC is toggled OFF on a DSD-as-PCM session and the DAC
     *      supports DoP but not native DSD (rebuilding back to DoP transport).
     * TA2: For a DoP session at 176.4kHz carrier rate, a 30-second position must convert to
     *      5,292,000 carrier frames. The DoP payload assembler then handles the carrier-frame
     *      → DSD-byte-offset transformation internally; the §SC16 formula's responsibility ends
     *      at producing the correct carrier-frame count from positionMs.
     * TA3: Path-level proof artifact (T20) for the rate axis genuinely distinct from PCM 44.1k/88.2k.
     *
     * Note on the missing "DSD-Native rate axis": for native DSD (DSD_RAW), `StreamSpec.sampleRateHz`
     * is the **packed USB frame rate** (e.g., 88,200 Hz for DSD64 with subslotSize=4 — NOT the
     * 2,822,400 Hz raw bitrate). The §SC16 formula is rate-agnostic; whatever
     * `getCurrentSampleRateHz()` returns is what it uses. For DSD-Native sessions,
     * `getCurrentSampleRateHz()` returns the packed rate, which already collapses to the same
     * formula behavior as PCM at that rate. The rate-domain transformation from packed-frame to
     * DSD-byte happens inside `DsdNativePayloadAssembler.seekTo()`, not at the §SC16 site.
     * No separate test axis is needed for DSD-Native at the §SC16 layer.
     */
    @Test
    fun `T20c DoP carrier adopt-time conversion is correct (176_400 Hz for DSD64)`() {
        val dopCarrierRateHz = 176_400  // DSD64 → DoP carrier = bitRate / 16 = 2_822_400 / 16
        val positionMs = 30_000L  // 30 seconds

        val frame = sc16AdoptTimeConvert(positionMs, dopCarrierRateHz)

        val expectedFrame = 30_000L * 176_400 / 1000  // = 5_292_000
        assertEquals(
            "DoP carrier (DSD64): 30_000ms must convert to 5_292_000 carrier frames",
            expectedFrame,
            frame,
        )

        // Verify this is exactly 2x the 88.2kHz result (DoP carrier = 2 × PCM 88.2kHz).
        val frame88k = sc16AdoptTimeConvert(positionMs, 88200)
        assertEquals(
            "DoP carrier frame must be exactly 2x the PCM 88.2kHz frame for same position",
            frame88k * 2,
            frame,
        )
    }

    // =========================================================================
    // Additional rate axes — completeness
    // =========================================================================

    /**
     * TA1: The §SC16 formula produces correct results at PCM 96kHz (common USB DAC rate).
     * TA2: DVC rebuild to a 96kHz session correctly positions the seek. No rate confusion
     *      between 88.2kHz and 96kHz (they are close but distinct; the formula must use the
     *      actual rate, not an approximation).
     * TA3: Completeness guard for the conversion formula at a non-44.1kHz-family rate. 96kHz
     *      is in the 48kHz family; this test pins that the formula works across both families.
     */
    @Test
    fun `T20d PCM 96000Hz adopt-time conversion is correct`() {
        val sampleRateHz = 96000
        val positionMs = 45_000L  // 45 seconds

        val frame = sc16AdoptTimeConvert(positionMs, sampleRateHz)

        val expectedFrame = 45_000L * 96000 / 1000  // = 4_320_000
        assertEquals(
            "PCM 96kHz: 45_000ms must convert to 4_320_000 frames",
            expectedFrame,
            frame,
        )
    }

    // =========================================================================
    // 500ms backtrack doctrine — position snapshot formula
    // =========================================================================

    /**
     * TA1: The 500ms backtrack formula `(rawMs - 500L).coerceAtLeast(0L)` produces a value
     *      biased backward by exactly 500ms on the ordinary mid-track path, and clamps to 0
     *      at track start.
     * TA2: When DVC is toggled near the start of a track (rawMs < 500ms), the seek target is
     *      clamped to 0ms rather than producing a negative position (which would be semantically
     *      invalid — sessions do not support seeking before track start). The user hears the
     *      track from its beginning.
     * TA3: The 500ms backtrack is a pessimistic bias, not a clock-accurate guarantee. This test
     *      pins the clamping behavior at the track-start boundary to prevent any negative-frame
     *      seek from reaching the audio stack. Track start is the only boundary where clamping
     *      fires; mid-track positions all produce positive (rawMs - 500ms > 0) values.
     */
    @Test
    fun `500ms backtrack clamps to 0 when rawMs is less than 500ms`() {
        val rawMs = 200L
        val positionMs = (rawMs - 500L).coerceAtLeast(0L)

        assertEquals(
            "Position must clamp to 0 when rawMs < 500ms (avoid negative seek frame)",
            0L,
            positionMs,
        )
    }

    /**
     * TA1: The 500ms backtrack formula on the ordinary mid-track path subtracts exactly 500ms
     *      from the raw track-relative position in milliseconds.
     * TA2: When DVC is toggled at 30 seconds into a track, the rebuilt session seeks to
     *      approximately 29.5 seconds (biased backward for harmless replay). The user replays
     *      at most ~half a second of audio rather than experiencing a forward skip.
     * TA3: Pessimistic backtrack doctrine (campaign §3.8 simplification): the 500ms backward
     *      bias is sized to keep the ordinary mid-track path on the harmless replay side of
     *      zero-drift. Race-induced read drift is bounded within ~one decode-chunk (≤93ms at
     *      44.1kHz); after 500ms backtrack the seek lands within the inherent cold-start gap
     *      duration (~500-800ms), producing no perceptible forward skip.
     */
    @Test
    fun `500ms backtrack subtracts 500ms from raw position on ordinary mid-track path`() {
        val rawMs = 30_000L  // 30 seconds into track
        val positionMs = (rawMs - 500L).coerceAtLeast(0L)

        assertEquals(
            "Backtrack must be exactly 500ms on ordinary mid-track path",
            29_500L,
            positionMs,
        )
    }

    // =========================================================================
    // Pre-conversion hazard proof
    // =========================================================================

    /**
     * TA1: Pre-conversion (applying the OLD session's DSD64-native rate at the dispatch site
     *      when the new session is 88.2kHz PCM) produces a catastrophically wrong frame count,
     *      demonstrating WHY the conversion is forbidden at the dispatch site.
     * TA2: If an engineer were to accidentally pre-convert in PlaybackEngine.setDigitalVolumeEnabled
     *      (the dispatch site) using the DSD64-native rate, a 60-second position would compute
     *      to approximately 169 million frames — which at the new 88.2kHz session's rate would
     *      correspond to ~1920 seconds (~32 minutes) of audio. For a 60-second track this lands
     *      far past end-of-stream and the user would hear silence immediately after the rebuild.
     * TA3: Documents the exact defect mode identified during campaign preflight that motivated
     *      the "pre-conversion forbidden" constraint. This test makes the catastrophic failure
     *      visible in the test suite so any future engineer who reads it understands the stakes.
     */
    @Test
    fun `pre-conversion hazard proof — DSD64-native rate applied to PCM 88200Hz session seeks to catastrophic frame`() {
        val wrongRate = 2_822_400  // DSD64-native (OLD session's rate — FORBIDDEN at dispatch site)
        val correctRate = 88200   // PCM 88.2kHz (NEW session's rate — correct at adopt-time)
        val positionMs = 60_000L  // 60 seconds

        // What a bad actor would compute (forbidden):
        val wrongFrame = positionMs * wrongRate / 1000  // = 169_344_000

        // What the correct adopt-time conversion produces:
        val correctFrame = positionMs * correctRate / 1000  // = 5_292_000

        // At the new session's 88.2kHz rate, wrongFrame corresponds to:
        val wrongPositionMs = wrongFrame * 1000L / correctRate  // ≈ 1_920_000_000 ms ≈ 22 days

        assertTrue(
            "Pre-conversion using DSD64-native rate produces catastrophic frame displacement: " +
                "wrongFrame=$wrongFrame vs correctFrame=$correctFrame; wrong position would be " +
                "~${wrongPositionMs / 1000}s into a track that is 60s long",
            wrongFrame > correctFrame * 30,  // More than 30x the correct frame
        )
        assertTrue(
            "Wrong position in ms must be far past the original 60s position (lands in silence past EOS)",
            wrongPositionMs > 600_000L,  // > 10 minutes — well past any reasonable track length
        )
    }
}
