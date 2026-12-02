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

package com.voxmachinaaudio.player.audio.assay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sin

/**
 * Rite of the Charta Unbound — Gate 2.
 *
 * LUFS/LRA/true-peak coverage for [LoudnessAccumulator] against known
 * EBU R128 reference behavior.
 *
 * **Reference value used:** EBU Tech 3341 / BS.1770-4 conformance material
 * defines a 0 dBFS, 1kHz full-scale sine wave (997Hz in the formal test
 * signal to avoid exact-bin artifacts, but a plain 1kHz sine at digital
 * full-scale is the widely-cited textbook reference) as measuring
 * **-3.01 LUFS integrated** with K-weighting applied — the well-known
 * "full-scale 1kHz sine = -3 LUFS" anchor used throughout loudness-metering
 * literature and tooling (e.g. ffmpeg's loudnorm/ebur128 filter
 * documentation cites the same full-scale-sine anchor for self-checking a
 * K-weighted loudness implementation). This suite's tolerance reflects that
 * this is a from-scratch Kotlin implementation, not a certified BS.1770
 * conformance suite — the reference values here are correctness anchors,
 * not a claim of ITU/EBU certification.
 */
class LoudnessAccumulatorTest {

    private val sampleRate = 48_000

    private fun feed(acc: LoudnessAccumulator, totalFrames: Int, chunkFrames: Int, gen: (Int) -> Double) {
        var frame = 0
        while (frame < totalFrames) {
            val n = minOf(chunkFrames, totalFrames - frame)
            val buf = FloatArray(n)
            for (i in 0 until n) buf[i] = gen(frame + i).toFloat()
            acc.accumulate(buf, n)
            frame += n
        }
    }

    @Test
    fun `full-scale 1kHz sine reports integrated loudness near the -3 LUFS reference anchor`() {
        val acc = LoudnessAccumulator(channelCount = 1, sampleRateHz = sampleRate)
        // 3 seconds — enough to clear the 400ms gating-block warm-up and
        // give the two-pass gate a stable population of blocks.
        feed(acc, totalFrames = sampleRate * 3, chunkFrames = 4800) { i ->
            sin(2.0 * PI * 1000.0 * i / sampleRate)
        }
        val result = acc.finish()
        assertTrue("expected a non-null integrated loudness", result.integratedLoudnessLufs != null)
        assertEquals(-3.01, result.integratedLoudnessLufs!!, 1.5)
    }

    @Test
    fun `silence produces null integrated loudness (fully absolute-gated)`() {
        val acc = LoudnessAccumulator(channelCount = 1, sampleRateHz = sampleRate)
        feed(acc, totalFrames = sampleRate * 2, chunkFrames = 4800) { 0.0 }
        val result = acc.finish()
        assertNull(result.integratedLoudnessLufs)
    }

    @Test
    fun `quieter signal reports lower integrated loudness than louder signal`() {
        val loud = LoudnessAccumulator(channelCount = 1, sampleRateHz = sampleRate)
        feed(loud, totalFrames = sampleRate * 2, chunkFrames = 4800) { i ->
            sin(2.0 * PI * 1000.0 * i / sampleRate)
        }
        val loudResult = loud.finish()

        val quiet = LoudnessAccumulator(channelCount = 1, sampleRateHz = sampleRate)
        feed(quiet, totalFrames = sampleRate * 2, chunkFrames = 4800) { i ->
            sin(2.0 * PI * 1000.0 * i / sampleRate) * 0.1 // -20dB amplitude
        }
        val quietResult = quiet.finish()

        assertTrue(loudResult.integratedLoudnessLufs != null)
        assertTrue(quietResult.integratedLoudnessLufs != null)
        assertTrue(
            "quiet (${quietResult.integratedLoudnessLufs}) should be < loud (${loudResult.integratedLoudnessLufs})",
            quietResult.integratedLoudnessLufs!! < loudResult.integratedLoudnessLufs!!,
        )
        // -20dB amplitude should read roughly 20 LU quieter (energy-linear
        // K-weighted gain is flat near 1kHz).
        assertEquals(
            20.0,
            loudResult.integratedLoudnessLufs!! - quietResult.integratedLoudnessLufs!!,
            2.0,
        )
    }

    // =========================================================================
    // True peak — Rite of the True Boundary, G1 (BS.1770-5 Annex 2 meter).
    // Expected figures are DERIVED from the entered coefficient table by
    // annex2TruePeak below (a plain direct-form convolution, independent of
    // the meter's own ring-buffer implementation), never asserted by hand.
    // =========================================================================

    /**
     * Reference true peak of [samples] per BS.1770-5 Annex 2, computed
     * directly from [LoudnessAccumulator.TRUE_PEAK_PHASES]: for every input
     * sample n and phase k, |Σ_j h_k[j] · x[n − j]| (x before stream start is
     * zero), maxed with |x[n]|. Linear, not dB.
     */
    private fun annex2TruePeak(samples: DoubleArray): Double {
        var peak = 0.0
        for (n in samples.indices) {
            peak = maxOf(peak, abs(samples[n]))
            for (phase in LoudnessAccumulator.TRUE_PEAK_PHASES) {
                var acc = 0.0
                for (j in phase.indices) {
                    val idx = n - j
                    if (idx >= 0) acc += phase[j] * samples[idx]
                }
                peak = maxOf(peak, abs(acc))
            }
        }
        return peak
    }

    private fun dB(linear: Double): Double = 20.0 * log10(linear)

    private fun measureMono(samples: DoubleArray, chunkFrames: Int): Double {
        val acc = LoudnessAccumulator(channelCount = 1, sampleRateHz = sampleRate)
        feed(acc, totalFrames = samples.size, chunkFrames = chunkFrames) { i -> samples[i] }
        return acc.finish().truePeakDbtp!!
    }

    /** A sine at fs/4 whose samples fall at 45°, 135°, 225°, 315° — ±0.7071
     *  in alternating pairs. Sample peak −3.01 dBFS; continuous peak 1.0. */
    private fun quarterRateSine45(frames: Int): DoubleArray =
        DoubleArray(frames) { i -> sin(2.0 * PI * i / 4.0 + PI / 4.0) }

    /**
     * TA1 (what tested): Feeds a 2 s full-scale 1 kHz sine at 48 kHz and
     *   asserts truePeakDbtp lies within 0.001 dB of the figure derived from
     *   the Annex 2 table by annex2TruePeak (+0.0067 dBTP: the 1/8-sample
     *   phase grid and the table's passband gain).
     * TA2 (user-observable): The readout under the artist, the exported
     *   REPLAYGAIN_TRACK_PEAK and the loudness clamp report a full-scale tone
     *   at 0 dBTP, not a few tenths of a dB off.
     * TA3 (semantics): Preserves I-TB-2 (Rite of the True Boundary §7): the
     *   meter runs the BS.1770-5 Annex 2 4x interpolator and the stated
     *   residual, so the full-scale sine figure is the table's, not a guess.
     */
    @Test
    fun `full-scale sine reports the Annex 2 true peak at 0 dBTP`() {
        val samples = DoubleArray(sampleRate * 2) { i -> sin(2.0 * PI * 1000.0 * i / sampleRate) }
        val expected = dB(annex2TruePeak(samples))
        val measured = measureMono(samples, chunkFrames = 4800)
        assertEquals(0.0, expected, 0.05) // the derivation itself lands at 0 dBTP
        assertEquals(expected, measured, 0.001)
    }

    /**
     * TA1 (what tested): Feeds a 2 s half-scale 1 kHz sine at 48 kHz and
     *   asserts truePeakDbtp lies within 0.001 dB of the table-derived figure
     *   (−6.014 dBTP) and is never below the −6.02 dBFS sample peak.
     * TA2 (user-observable): A track peaking at half scale shows −6.0 dBTP
     *   and the normalization clamp grants it the 6 dB of boost it has.
     * TA3 (semantics): Preserves I-TB-1 (Rite of the True Boundary §7):
     *   truePeakDbtp ≥ the sample peak for every measurement, by
     *   construction.
     */
    @Test
    fun `half-scale sine reports the Annex 2 true peak at -6 dBTP, never below the sample peak`() {
        val samples = DoubleArray(sampleRate * 2) { i -> 0.5 * sin(2.0 * PI * 1000.0 * i / sampleRate) }
        val expected = dB(annex2TruePeak(samples))
        val measured = measureMono(samples, chunkFrames = 4800)
        assertEquals(expected, measured, 0.001)
        assertTrue("dBTP ($measured) must not be below the sample peak", measured >= dB(0.5))
    }

    /**
     * TA1 (what tested): G0 reproduction. Feeds a sine at fs/4 with a 45°
     *   phase offset (samples ±0.7071 in alternating pairs, sample peak
     *   −3.01 dBFS, continuous peak 1.000) and asserts (a) truePeakDbtp lies
     *   within 0.001 dB of the figure derived from the Annex 2 table by
     *   annex2TruePeak (+0.083 dBTP from stream start; steady state
     *   +0.045 dBTP — the table's phases sit 1/8, 3/8, 5/8, 7/8 of a sample
     *   after each input, so the nearest phase to the 90° crest is 11.25°
     *   off (−0.17 dB) and the inner phases' passband gain at fs/4 is
     *   +0.22 dB; the rest is the filter's start-up transient), and (b) the
     *   defect-proving bound,
     *   truePeakDbtp ≥ sample peak + 2.0 dB — the former linear
     *   interpolation reported exactly the sample peak, −3.01.
     * TA2 (user-observable): A loud master whose crests fall between samples
     *   reads its true dBTP (here +0.08, not −3.01); the normalization clamp
     *   refuses the 3 dB of boost that would have driven the DAC's
     *   reconstruction filter past full scale.
     * TA3 (semantics): Preserves I-TB-1 and I-TB-2 (Rite of the True
     *   Boundary §7) and charter fidelity truth: the stored true peak is the
     *   BS.1770-5 Annex 2 figure, no transformation left uninspected.
     */
    @Test
    fun `fs over 4 sine at 45 degrees reports the Annex 2 true peak, 3 dB above its sample peak`() {
        val samples = quarterRateSine45(sampleRate / 10)
        val samplePeakDb = dB(samples.maxOf { abs(it) })
        assertEquals(-3.01, samplePeakDb, 0.01)

        val expected = dB(annex2TruePeak(samples))
        val measured = measureMono(samples, chunkFrames = 4800)

        assertEquals("meter must match the figure derived from the entered table", expected, measured, 0.001)
        assertTrue(
            "cured dBTP ($measured) must be at least 2.0 dB above the sample peak ($samplePeakDb)",
            measured >= samplePeakDb + 2.0,
        )
    }

    /**
     * TA1 (what tested): Feeds a 1 kHz full-scale square wave (24-sample
     *   half-periods at 48 kHz) and asserts truePeakDbtp is above 0 dBTP,
     *   above the 0 dBFS sample peak, and within 0.001 dB of the
     *   table-derived figure (+2.00 dBTP, the interpolator's Gibbs
     *   overshoot at each edge).
     * TA2 (user-observable): A clipped or square-edged master shows a true
     *   peak above 0 dBTP and is never granted a normalization boost.
     * TA3 (semantics): Preserves I-TB-1 (Rite of the True Boundary §7):
     *   dBTP ≥ sample peak; and I-TB-5: the readout's meaning (dBTP) is
     *   unchanged, only its value became true.
     */
    @Test
    fun `full-scale square reports a true peak above 0 dBTP and above its sample peak`() {
        val samples = DoubleArray(sampleRate / 10) { i -> if ((i / 24) % 2 == 0) 1.0 else -1.0 }
        val expected = dB(annex2TruePeak(samples))
        val measured = measureMono(samples, chunkFrames = 4800)
        assertTrue("square must read above 0 dBTP, got $measured", measured > 0.0)
        assertTrue("square must read above its 0 dBFS sample peak", measured > dB(1.0))
        assertEquals(expected, measured, 0.001)
    }

    /**
     * TA1 (what tested): Feeds DC at 0.5 reached by a 2000-sample ramp from
     *   zero (so no step transient) and held, and asserts truePeakDbtp is
     *   not below the −6.02 dBFS sample peak and within 0.02 dB of it (the
     *   table's DC gain is 1.0016, +0.014 dB — derived by annex2TruePeak).
     * TA2 (user-observable): A track with no inter-sample content reads a
     *   true peak within 0.02 dB of its sample peak; the cure adds nothing
     *   audible where there is nothing to add.
     * TA3 (semantics): Preserves I-TB-1 (Rite of the True Boundary §7) at
     *   its lower edge: dBTP sits at the sample peak plus only the table's
     *   own DC gain (+0.014 dB, the outer phases) when the signal has no
     *   content between samples — never below it.
     */
    @Test
    fun `DC reports a true peak at the sample peak plus only the table's DC gain`() {
        val samples = DoubleArray(6000) { i -> 0.5 * minOf(1.0, i / 2000.0) }
        val expected = dB(annex2TruePeak(samples))
        val measured = measureMono(samples, chunkFrames = 4800)
        assertTrue("dBTP ($measured) must not be below the sample peak", measured >= dB(0.5))
        assertEquals(dB(0.5), measured, 0.02)
        assertEquals(expected, measured, 0.001)
    }

    /**
     * TA1 (what tested): Feeds 2 s of digital silence and asserts
     *   truePeakDbtp is non-null and equals 20·log10(1e-12) (the MIN_LINEAR
     *   floor), and that an empty stream still yields null — both unchanged
     *   by the interpolator.
     * TA2 (user-observable): A silent file shows a floor dBTP rather than a
     *   crash or a blank, and an unreadable one still shows nothing.
     * TA3 (semantics): Preserves the accumulator's finish() contract (null
     *   only when no sample was folded in) across the G1 change.
     */
    @Test
    fun `silence keeps the MIN floor and an empty stream keeps null`() {
        val silence = DoubleArray(sampleRate * 2)
        assertEquals(20.0 * log10(1.0e-12), measureMono(silence, chunkFrames = 4800), 1e-9)
        assertNull(LoudnessAccumulator(channelCount = 1, sampleRateHz = sampleRate).finish().truePeakDbtp)
    }

    /**
     * TA1 (what tested): Feeds the same fs/4 signal once in a single chunk
     *   and once in 7-frame chunks and asserts the two truePeakDbtp figures
     *   are identical to 1e-12 dB.
     * TA2 (user-observable): The decode loop's slice size (80 ms, or any
     *   other) never changes the true peak a track reports.
     * TA3 (semantics): Preserves the streaming contract of §6 G1 (Rite of
     *   the True Boundary): the per-channel 12-sample history is carried
     *   across accumulate() calls, so chunking is invisible to the meter.
     */
    @Test
    fun `true peak is identical whether the stream arrives in one chunk or many`() {
        val samples = quarterRateSine45(1009) // not a multiple of the chunk size
        val oneChunk = measureMono(samples, chunkFrames = samples.size)
        val manyChunks = measureMono(samples, chunkFrames = 7)
        assertEquals(oneChunk, manyChunks, 1e-12)
    }

    /**
     * TA1 (what tested): Feeds a stereo stream with the fs/4 45° sine on the
     *   left channel and silence on the right and asserts truePeakDbtp
     *   equals the mono fs/4 figure; then the reverse assignment, same
     *   figure.
     * TA2 (user-observable): A stereo track's true peak is the louder
     *   channel's, whichever side it is on — no channel's crests leak into
     *   or mask the other's.
     * TA3 (semantics): Preserves §6 G1's one-interpolator-per-channel
     *   shape (as highShelf/highPass are): each channel carries its own
     *   history.
     */
    @Test
    fun `stereo channels carry independent interpolator histories`() {
        val mono = quarterRateSine45(1200)
        val expected = measureMono(mono, chunkFrames = 100)
        for (hotChannel in 0..1) {
            val acc = LoudnessAccumulator(channelCount = 2, sampleRateHz = sampleRate)
            val buf = FloatArray(mono.size * 2)
            for (i in mono.indices) buf[i * 2 + hotChannel] = mono[i].toFloat()
            acc.accumulate(buf, mono.size)
            assertEquals(expected, acc.finish().truePeakDbtp!!, 1e-9)
        }
    }

    /**
     * TA1 (what tested): Reads LoudnessAccumulator.TRUE_PEAK_PHASES and
     *   asserts four phases of twelve taps, the four phase sums
     *   (1.0016/0.9730/0.9730/1.0016, exact), the outer-phase DC gain
     *   (+0.0138 dB), the 48-tap symmetry, and three integer checksums
     *   (sum, sum of squares, position-weighted sum) of the taps in the
     *   standard's order h[4j + k], in units of 2^-14.
     * TA2 (user-observable): The true-peak readout, the exported
     *   REPLAYGAIN_TRACK_PEAK and the boost clamp are the standard's figures
     *   to the digit; no edit of the table can slip through as a rounding.
     * TA3 (semantics): Preserves F2 (a) of the Rite of the True Boundary
     *   ("entered verbatim and check-pinned against the standard") and
     *   I-TB-2: the table the meter runs is the Annex 2 table, so the
     *   convolution oracle in this suite is not merely self-consistent with
     *   whatever the table has become.
     */
    @Test
    fun `the entered true-peak table is the Annex 2 table - phase sums, symmetry and three checksums`() {
        val phases = LoudnessAccumulator.TRUE_PEAK_PHASES
        assertEquals(4, phases.size)
        phases.forEachIndexed { k, p -> assertEquals("phase $k taps", 12, p.size) }

        // Annex 2's own statement: each phase sums to ~1 (1.0016 outer, 0.9730
        // inner). These sums are exact in binary (every tap is a multiple of
        // 2^-14), so the tolerance is round-off only.
        val expectedSums = doubleArrayOf(1.0015869140625, 0.9730224609375, 0.9730224609375, 1.0015869140625)
        for (k in 0..3) assertEquals("phase $k sum", expectedSums[k], phases[k].sum(), 1e-12)
        // Outer-phase DC gain as a level: 20*log10(1.0015869) = +0.0138 dB.
        assertEquals(0.0138, dB(expectedSums[0]), 0.0001)

        // The 48 taps are symmetric (h[i] == h[47 - i]): phase 3 is phase 0
        // reversed, phase 2 is phase 1 reversed.
        for (j in 0 until 12) {
            assertEquals("phase 3 tap $j", phases[0][11 - j], phases[3][j], 0.0)
            assertEquals("phase 2 tap $j", phases[1][11 - j], phases[2][j], 0.0)
        }

        // Transcription pin. Flatten to the standard's tap order h[4j + k] in
        // units of 2^-14 (every tap is an exact integer there) and pin three
        // integer sums: the plain sum (3.9492 * 16384), the sum of squares and
        // the position-weighted sum, which a swapped or sign-flipped pair of
        // taps cannot preserve. Constants computed once from the table that
        // Physicus verified EXACT against the fetched BS.1770-5 PDF.
        val units = LongArray(48)
        for (k in 0..3) for (j in 0 until 12) {
            val scaled = phases[k][j] * 16384.0
            assertEquals("phase $k tap $j must be a multiple of 2^-14", Math.rint(scaled), scaled, 0.0)
            units[4 * j + k] = Math.rint(scaled).toLong()
        }
        assertEquals(64_704L, units.sum())
        assertEquals(1_021_426_432L, units.sumOf { it * it })
        assertEquals(1_585_248L, units.withIndex().sumOf { (i, v) -> (i + 1) * v })
    }

    /**
     * TA1 (what tested): Feeds a unit step (50 zeros, then 150 ones) and
     *   asserts truePeakDbtp equals 20*log10 of the largest running tap sum
     *   of any phase (phase 1, through its seventh tap: 1.1158447265625,
     *   +0.952 dBTP), and equals 0.952 within 0.001 dB.
     * TA2 (user-observable): A track with a hard edge reads the overshoot
     *   the standard's own filter produces there, not 0 dBTP.
     * TA3 (semantics): Preserves I-TB-2 (Rite of the True Boundary §7): the
     *   meter's stated residual is the Annex 2 filter's own Gibbs overshoot;
     *   the oracle is a per-phase cumulative tap sum, not the meter's
     *   dot-product code nor the convolution oracle above.
     */
    @Test
    fun `a unit step overshoots by the Annex 2 filter's own step response, +0_952 dB`() {
        val samples = DoubleArray(200) { i -> if (i < 50) 0.0 else 1.0 }
        var largestRunningSum = 0.0
        for (phase in LoudnessAccumulator.TRUE_PEAK_PHASES) {
            var running = 0.0
            for (tap in phase) {
                running += tap
                largestRunningSum = maxOf(largestRunningSum, running)
            }
        }
        assertEquals(1.1158447265625, largestRunningSum, 1e-12)
        val measured = measureMono(samples, chunkFrames = 64)
        assertEquals(dB(largestRunningSum), measured, 1e-6)
        assertEquals(0.952, measured, 0.001)
    }

    @Test
    fun `constant loudness signal reports near-zero loudness range`() {
        val acc = LoudnessAccumulator(channelCount = 1, sampleRateHz = sampleRate)
        feed(acc, totalFrames = sampleRate * 5, chunkFrames = 4800) { i ->
            sin(2.0 * PI * 1000.0 * i / sampleRate)
        }
        val result = acc.finish()
        assertTrue(result.loudnessRangeLu != null)
        assertTrue("expected small LRA for constant loudness, got ${result.loudnessRangeLu}", result.loudnessRangeLu!! < 3.0)
    }

    @Test
    fun `loud-then-moderately-quieter signal reports a nonzero loudness range`() {
        // Amplitude ratio chosen deliberately moderate (~-8dB, not a huge
        // -26dB drop) — R128's LRA relative gate (integrated - 20 LU per
        // EBU Tech 3342) is *designed* to exclude passages far quieter than
        // the programme's typical level from the "dynamic range" figure
        // (that is the point of the relative gate: LRA measures the spread
        // of *typical* loudness, not near-silence). A too-large amplitude
        // drop between the two halves gets entirely relative-gated out of
        // the quiet half, correctly collapsing LRA toward 0 — that is
        // correct BS.1770/R128 behavior, not a bug, and is exactly why this
        // test uses a moderate (in-gate) contrast instead.
        val acc = LoudnessAccumulator(channelCount = 1, sampleRateHz = sampleRate)
        val totalFrames = sampleRate * 6
        var frame = 0
        val chunkFrames = 4800
        while (frame < totalFrames) {
            val n = minOf(chunkFrames, totalFrames - frame)
            val buf = FloatArray(n)
            for (i in 0 until n) {
                val t = frame + i
                // First half loud, second half moderately quieter (~-8dB).
                val amp = if (t < totalFrames / 2) 1.0 else 0.4
                buf[i] = (amp * sin(2.0 * PI * 1000.0 * t / sampleRate)).toFloat()
            }
            acc.accumulate(buf, n)
            frame += n
        }
        val result = acc.finish()
        assertTrue(result.loudnessRangeLu != null)
        assertTrue("expected a real LRA for loud-then-quieter content, got ${result.loudnessRangeLu}", result.loudnessRangeLu!! > 1.0)
    }

    @Test
    fun `stereo channels contribute independently without throwing`() {
        val acc = LoudnessAccumulator(channelCount = 2, sampleRateHz = sampleRate)
        val totalFrames = sampleRate * 2
        var frame = 0
        val chunkFrames = 4800
        while (frame < totalFrames) {
            val n = minOf(chunkFrames, totalFrames - frame)
            val buf = FloatArray(n * 2)
            for (i in 0 until n) {
                val t = frame + i
                buf[i * 2] = sin(2.0 * PI * 1000.0 * t / sampleRate).toFloat()
                buf[i * 2 + 1] = sin(2.0 * PI * 1000.0 * t / sampleRate).toFloat()
            }
            acc.accumulate(buf, n)
            frame += n
        }
        val result = acc.finish()
        assertTrue(result.integratedLoudnessLufs != null)
    }

    @Test
    fun `dual-mono full-scale stereo sine integrates to the BS1770 channel-summed 0 LUFS reference`() {
        // BS.1770-4 requires a channel-SUM, not a channel-average, of
        // per-channel mean-square energy (G=1.0 for L/R). A dual-mono
        // full-scale 1kHz sine (identical signal on both channels) is the
        // textbook anchor for this: each channel alone reads ~-3.01 LUFS
        // (see the mono full-scale-sine test below), and summing two
        // identical-energy channels doubles the mean-square energy fed into
        // -0.691 + 10*log10(...), which is +3.01 dB relative to a single
        // channel — landing at ~0.0 LUFS integrated. This is precisely the
        // "stereo reads +3dB louder than mono" property BS.1770 documents;
        // a channel-AVERAGE bug (dividing by channelCount as well as
        // framesSeen) would instead reproduce the mono figure (~-3.01 LUFS)
        // for this dual-mono stereo signal, silently erasing the channel-sum
        // requirement. This test pins the correct anchor so that regression
        // is caught immediately (Gate 2 Veritas P0, Logis).
        val acc = LoudnessAccumulator(channelCount = 2, sampleRateHz = sampleRate)
        val totalFrames = sampleRate * 3
        var frame = 0
        val chunkFrames = 4800
        while (frame < totalFrames) {
            val n = minOf(chunkFrames, totalFrames - frame)
            val buf = FloatArray(n * 2)
            for (i in 0 until n) {
                val t = frame + i
                val s = sin(2.0 * PI * 1000.0 * t / sampleRate).toFloat()
                buf[i * 2] = s
                buf[i * 2 + 1] = s
            }
            acc.accumulate(buf, n)
            frame += n
        }
        val result = acc.finish()
        assertTrue("expected a non-null integrated loudness", result.integratedLoudnessLufs != null)
        assertEquals(0.0, result.integratedLoudnessLufs!!, 1.5)
    }

    @Test
    fun `mono full-scale sine integrates to the BS1770 -3_01 LUFS reference, not 0 LUFS`() {
        // The mono-side anchor of the same "stereo reads +3dB louder than
        // mono" property: a single-channel full-scale 1kHz sine must
        // integrate to ~-3.01 LUFS, not ~0.0 LUFS. Paired with the dual-mono
        // stereo test above, these two reference-anchored assertions bound
        // the channel-summing bug class on both sides — a channel-average
        // regression would instead pull the STEREO case down toward this
        // mono figure; a hypothetical "forget to divide by framesSeen at
        // all" regression would instead pull this MONO case toward the
        // stereo (0 LUFS) figure. Either regression is now caught.
        val acc = LoudnessAccumulator(channelCount = 1, sampleRateHz = sampleRate)
        feed(acc, totalFrames = sampleRate * 3, chunkFrames = 4800) { i ->
            sin(2.0 * PI * 1000.0 * i / sampleRate)
        }
        val result = acc.finish()
        assertTrue("expected a non-null integrated loudness", result.integratedLoudnessLufs != null)
        assertEquals(-3.01, result.integratedLoudnessLufs!!, 1.5)
    }

    @Test
    fun `empty stream produces null results, not a crash`() {
        val acc = LoudnessAccumulator(channelCount = 1, sampleRateHz = sampleRate)
        val result = acc.finish()
        assertNull(result.integratedLoudnessLufs)
        assertNull(result.loudnessRangeLu)
        assertNull(result.truePeakDbtp)
    }

    @Test
    fun `zero-frame accumulate call is a no-op`() {
        val acc = LoudnessAccumulator(channelCount = 1, sampleRateHz = sampleRate)
        acc.accumulate(FloatArray(0), 0)
        val result = acc.finish()
        assertNull(result.integratedLoudnessLufs)
    }
}
