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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/**
 * Rite of the Charta Unbound — Gate 1.
 *
 * Deterministic pure-Kotlin coverage for [AssayMetricsAccumulator] and its
 * [BitDepthWitness] helper — no Android dependency, no device required.
 * Complements the on-device EI1 subordination validation (out of scope for
 * this suite; that is a Regent/Adnector on-device matrix per the campaign
 * doc).
 */
class AssayMetricsAccumulatorTest {

    private fun stereoInterleaved(vararg framePairs: Pair<Float, Float>): FloatArray {
        val out = FloatArray(framePairs.size * 2)
        framePairs.forEachIndexed { i, (l, r) ->
            out[i * 2] = l
            out[i * 2 + 1] = r
        }
        return out
    }

    // ---- Mono-in-stereo (EI3: universal claim only after full stream) ----

    @Test
    fun `mono-in-stereo true when every sample has L equals R`() {
        val acc = AssayMetricsAccumulator(channelCount = 2, containerBitDepth = 16, sampleRateHz = 44100)
        val chunk = stereoInterleaved(0.5f to 0.5f, -0.25f to -0.25f, 0.0f to 0.0f)
        acc.accumulate(chunk, 3)
        val snap = acc.finish()
        assertTrue(snap.monoInStereo == true)
    }

    @Test
    fun `mono-in-stereo false when any sample has L not equal R`() {
        val acc = AssayMetricsAccumulator(channelCount = 2, containerBitDepth = 16, sampleRateHz = 44100)
        val chunk = stereoInterleaved(0.5f to 0.5f, 0.5f to 0.4f, 0.0f to 0.0f)
        acc.accumulate(chunk, 3)
        val snap = acc.finish()
        assertTrue(snap.monoInStereo == false)
    }

    @Test
    fun `mono-in-stereo falsified by single differing sample even if later samples agree`() {
        // EI3 — universal claim; one witnessed counterexample anywhere in the
        // stream is definitive, regardless of stream position.
        val acc = AssayMetricsAccumulator(channelCount = 2, containerBitDepth = 16, sampleRateHz = 44100)
        acc.accumulate(stereoInterleaved(0.1f to 0.2f), 1)  // differs — falsifies immediately
        acc.accumulate(stereoInterleaved(0.3f to 0.3f, 0.4f to 0.4f), 2)  // rest agrees
        val snap = acc.finish()
        assertTrue(snap.monoInStereo == false)
    }

    @Test
    fun `mono-in-stereo null when no samples witnessed`() {
        val acc = AssayMetricsAccumulator(channelCount = 2, containerBitDepth = 16, sampleRateHz = 44100)
        val snap = acc.finish()
        assertNull(snap.monoInStereo)
    }

    // ---- Out-of-phase ----

    @Test
    fun `out-of-phase true when every sample has L equals negative R`() {
        val acc = AssayMetricsAccumulator(channelCount = 2, containerBitDepth = 16, sampleRateHz = 44100)
        val chunk = stereoInterleaved(0.5f to -0.5f, -0.25f to 0.25f)
        acc.accumulate(chunk, 2)
        val snap = acc.finish()
        assertTrue(snap.outOfPhase == true)
    }

    @Test
    fun `out-of-phase false when any sample breaks the inversion`() {
        val acc = AssayMetricsAccumulator(channelCount = 2, containerBitDepth = 16, sampleRateHz = 44100)
        val chunk = stereoInterleaved(0.5f to -0.5f, 0.5f to 0.5f)
        acc.accumulate(chunk, 2)
        val snap = acc.finish()
        assertTrue(snap.outOfPhase == false)
    }

    @Test
    fun `silent stream is both mono and out-of-phase simultaneously (degenerate true case)`() {
        // L == R == 0 satisfies both L==R and L==-R — an honest degenerate
        // consequence of all-silence input, not a contradiction in the metric.
        val acc = AssayMetricsAccumulator(channelCount = 2, containerBitDepth = 16, sampleRateHz = 44100)
        acc.accumulate(stereoInterleaved(0.0f to 0.0f, 0.0f to 0.0f), 2)
        val snap = acc.finish()
        assertTrue(snap.monoInStereo == true)
        assertTrue(snap.outOfPhase == true)
    }

    // ---- Clipping ----

    @Test
    fun `clipping count and longest run track full-scale samples`() {
        val acc = AssayMetricsAccumulator(channelCount = 1, containerBitDepth = 16, sampleRateHz = 44100)
        // 1.0, 1.0, 1.0 (clip run of 3), then 0.5 (breaks run), then 1.0 (new run of 1)
        val chunk = floatArrayOf(1.0f, 1.0f, 1.0f, 0.5f, 1.0f)
        acc.accumulate(chunk, 5)
        val snap = acc.finish()
        assertEquals(4L, snap.clippedSampleCount)
        assertEquals(3L, snap.longestClippedRunSamples)
    }

    @Test
    fun `no clipping on stream with no full-scale samples`() {
        val acc = AssayMetricsAccumulator(channelCount = 1, containerBitDepth = 16, sampleRateHz = 44100)
        acc.accumulate(floatArrayOf(0.1f, -0.2f, 0.3f), 3)
        val snap = acc.finish()
        assertEquals(0L, snap.clippedSampleCount)
        assertEquals(0L, snap.longestClippedRunSamples)
    }

    @Test
    fun `clipping is existential — counted as soon as witnessed across chunk boundaries`() {
        val acc = AssayMetricsAccumulator(channelCount = 1, containerBitDepth = 16, sampleRateHz = 44100)
        acc.accumulate(floatArrayOf(1.0f), 1)
        acc.accumulate(floatArrayOf(1.0f), 1)
        val snap = acc.finish()
        assertEquals(2L, snap.clippedSampleCount)
        assertEquals(2L, snap.longestClippedRunSamples)
    }

    // ---- DC offset ----

    @Test
    fun `DC offset is the per-channel arithmetic mean`() {
        val acc = AssayMetricsAccumulator(channelCount = 1, containerBitDepth = 16, sampleRateHz = 44100)
        acc.accumulate(floatArrayOf(0.5f, 0.5f, 0.5f, 0.5f), 4)
        val snap = acc.finish()
        assertEquals(0.5, snap.dcOffsetPerChannel[0], 1e-9)
    }

    @Test
    fun `DC offset is zero for symmetric AC signal`() {
        val acc = AssayMetricsAccumulator(channelCount = 1, containerBitDepth = 16, sampleRateHz = 44100)
        acc.accumulate(floatArrayOf(0.5f, -0.5f, 0.5f, -0.5f), 4)
        val snap = acc.finish()
        assertEquals(0.0, snap.dcOffsetPerChannel[0], 1e-9)
    }

    // ---- Peak / RMS / crest ----

    @Test
    fun `peak tracks the maximum absolute sample`() {
        val acc = AssayMetricsAccumulator(channelCount = 1, containerBitDepth = 16, sampleRateHz = 44100)
        acc.accumulate(floatArrayOf(0.1f, -0.9f, 0.3f), 3)
        val snap = acc.finish()
        assertEquals(0.9, snap.peakLinear, 1e-6)
    }

    @Test
    fun `RMS and crest factor for a known constant-amplitude signal`() {
        val acc = AssayMetricsAccumulator(channelCount = 1, containerBitDepth = 16, sampleRateHz = 44100)
        // Constant 0.5 amplitude: RMS == peak == 0.5, crest == 1.0
        acc.accumulate(floatArrayOf(0.5f, 0.5f, 0.5f, 0.5f), 4)
        val snap = acc.finish()
        assertEquals(0.5, snap.rmsLinear, 1e-6)
        assertEquals(1.0, snap.crestFactor, 1e-6)
    }

    @Test
    fun `crest factor is zero on a silent stream, not NaN or infinite`() {
        val acc = AssayMetricsAccumulator(channelCount = 1, containerBitDepth = 16, sampleRateHz = 44100)
        acc.accumulate(floatArrayOf(0.0f, 0.0f, 0.0f), 3)
        val snap = acc.finish()
        assertEquals(0.0, snap.crestFactor, 0.0)
        assertFalse(snap.crestFactor.isNaN())
        assertFalse(snap.crestFactor.isInfinite())
    }

    // ---- Silence ----

    @Test
    fun `leading and trailing silence frames are measured correctly`() {
        val acc = AssayMetricsAccumulator(channelCount = 1, containerBitDepth = 16, sampleRateHz = 44100)
        // 2 silent, 3 signal, 2 silent
        acc.accumulate(floatArrayOf(0.0f, 0.0f, 0.5f, 0.5f, 0.5f, 0.0f, 0.0f), 7)
        val snap = acc.finish()
        assertEquals(2L, snap.leadingSilenceFrames)
        assertEquals(2L, snap.trailingSilenceFrames)
    }

    @Test
    fun `entirely silent stream counts all frames as leading silence`() {
        val acc = AssayMetricsAccumulator(channelCount = 1, containerBitDepth = 16, sampleRateHz = 44100)
        acc.accumulate(floatArrayOf(0.0f, 0.0f, 0.0f), 3)
        val snap = acc.finish()
        assertEquals(3L, snap.leadingSilenceFrames)
    }

    // ---- Inter-channel correlation ----

    @Test
    fun `correlation is 1 for identical channels`() {
        val acc = AssayMetricsAccumulator(channelCount = 2, containerBitDepth = 16, sampleRateHz = 44100)
        acc.accumulate(stereoInterleaved(0.1f to 0.1f, 0.5f to 0.5f, -0.3f to -0.3f), 3)
        val snap = acc.finish()
        assertEquals(1.0, snap.interChannelCorrelation!!, 1e-6)
    }

    @Test
    fun `correlation is negative-1 for inverted channels`() {
        val acc = AssayMetricsAccumulator(channelCount = 2, containerBitDepth = 16, sampleRateHz = 44100)
        acc.accumulate(stereoInterleaved(0.1f to -0.1f, 0.5f to -0.5f, -0.3f to 0.3f), 3)
        val snap = acc.finish()
        assertEquals(-1.0, snap.interChannelCorrelation!!, 1e-6)
    }

    @Test
    fun `correlation is null for mono sources`() {
        val acc = AssayMetricsAccumulator(channelCount = 1, containerBitDepth = 16, sampleRateHz = 44100)
        acc.accumulate(floatArrayOf(0.1f, 0.2f), 2)
        val snap = acc.finish()
        assertNull(snap.interChannelCorrelation)
    }

    // ---- Cross-chunk accumulation / frame counting ----

    @Test
    fun `framesDecoded accumulates across multiple accumulate calls`() {
        val acc = AssayMetricsAccumulator(channelCount = 1, containerBitDepth = 16, sampleRateHz = 44100)
        acc.accumulate(floatArrayOf(0.1f, 0.2f), 2)
        acc.accumulate(floatArrayOf(0.3f), 1)
        val snap = acc.finish()
        assertEquals(3L, snap.framesDecoded)
    }

    @Test
    fun `zero-frame accumulate call is a no-op`() {
        val acc = AssayMetricsAccumulator(channelCount = 1, containerBitDepth = 16, sampleRateHz = 44100)
        acc.accumulate(floatArrayOf(), 0)
        val snap = acc.finish()
        assertEquals(0L, snap.framesDecoded)
        assertNull(snap.effectiveBitDepthStrict)
    }

    // ---- Gate 2: Tier-2 spectral/loudness wiring ----
    // Full correctness coverage for the spectral/loudness algorithms lives
    // in SpectralAccumulatorTest / LoudnessAccumulatorTest; these tests
    // verify the wiring — that AssayMetricsAccumulator actually folds
    // chunks into both sub-accumulators and surfaces their finish() output
    // on the Snapshot, incrementally across multiple accumulate() calls
    // (mirroring the real decode loop's slice-by-slice feed).

    @Test
    fun `Tier-2 fields are null for a silent stream`() {
        val acc = AssayMetricsAccumulator(channelCount = 1, containerBitDepth = 16, sampleRateHz = 44100)
        acc.accumulate(FloatArray(8192), 8192)
        val snap = acc.finish()
        assertNull(snap.spectralEdgeHz)
        assertNull(snap.integratedLoudnessLufs)
    }

    @Test
    fun `Tier-2 fields populate across multiple accumulate calls for a tonal stream`() {
        val acc = AssayMetricsAccumulator(channelCount = 1, containerBitDepth = 16, sampleRateHz = 44100)
        val totalFrames = 44100 * 2
        val chunkFrames = 1000 // deliberately not aligned to the FFT window size
        var frame = 0
        while (frame < totalFrames) {
            val n = minOf(chunkFrames, totalFrames - frame)
            val buf = FloatArray(n)
            for (i in 0 until n) {
                val t = frame + i
                buf[i] = kotlin.math.sin(2.0 * Math.PI * 1000.0 * t / 44100).toFloat()
            }
            acc.accumulate(buf, n)
            frame += n
        }
        val snap = acc.finish()

        assertTrue(snap.spectralEdgeHz != null)
        assertTrue(snap.noiseFloorDbfs != null)
        assertEquals(-130.0, snap.spectralEdgeFloorDbfs!!, 0.0)
        assertTrue(snap.integratedLoudnessLufs != null)
        assertTrue(snap.truePeakDbtp != null)
        // Full-scale 1kHz sine -> true peak near 0 dBTP (same reference
        // anchor as LoudnessAccumulatorTest).
        assertEquals(0.0, snap.truePeakDbtp!!, 0.5)
    }

    @Test
    fun `spectralEdgeFloorDbfs is null when no window ever completed`() {
        // Fewer frames than one FFT window (4096) — SpectralAccumulator
        // never processes a window, so its Result carries all-null fields;
        // the floor constant must not be surfaced without an actual
        // measurement behind it.
        val acc = AssayMetricsAccumulator(channelCount = 1, containerBitDepth = 16, sampleRateHz = 44100)
        acc.accumulate(FloatArray(100) { 0.5f }, 100)
        val snap = acc.finish()
        assertNull(snap.spectralEdgeHz)
        assertNull(snap.spectralEdgeFloorDbfs)
    }
}

/**
 * Coverage for [BitDepthWitness] — float-domain quantization-grid effective
 * bit-depth detection.
 */
class BitDepthWitnessTest {

    @Test
    fun `a value requiring the full 16-bit grid reports strict bits of 16`() {
        val w = BitDepthWitness(containerBitDepth = 16)
        // Smallest positive step on a genuine 16-bit grid (levels = 2^15-1):
        // this value fits the 16-bit grid exactly but no coarser grid.
        val levels16 = ((1L shl 15) - 1L).toDouble()
        w.witness(1.0 / levels16)
        assertEquals(16, w.strictEffectiveBits())
    }

    @Test
    fun `full-scale-only stream witnesses nothing toward the grid-fit figures (Gate 1 P0-2 fix)`() {
        // +-1.0 sits on every grid's endpoint by construction, so pre-fixup
        // this trivially "fit" the coarsest 2-bit grid — collapsing a
        // genuine full-scale/clipped signal to a spurious "2-bit effective"
        // reading. Full-scale-magnitude samples are now excluded from the
        // grid-fit witness histogram entirely (they're a clip-boundary case,
        // already counted by the clipping metric, and carry no resolution
        // information) — a stream of ONLY full-scale samples witnesses
        // nothing, reporting null rather than a false low-bit conclusion.
        val w = BitDepthWitness(containerBitDepth = 16)
        w.witness(1.0)
        w.witness(-1.0)
        assertNull(w.strictEffectiveBits())
        assertNull(w.practicalFloorBits())
    }

    @Test
    fun `full-scale-majority stream with fine 24-bit detail is NOT spuriously reported as 2-bit (Gate 1 P0-2 fix)`() {
        // A genuine 24-bit brickwall-limited/clipped master: overwhelmingly
        // (99.9%+) full-scale samples with a small minority of genuine
        // fine-resolution content. Pre-fixup, the full-scale majority
        // dominated the histogram and practicalFloorBits() reported ~2-bit —
        // a false accusation the doctrinal spine forbids. Post-fixup, the
        // full-scale samples are excluded entirely, so the floor figure is
        // computed only from the genuine fine-detail samples and correctly
        // reports a high bit count.
        val w = BitDepthWitness(containerBitDepth = 24)
        repeat(2000) { i ->
            // Alternate +1.0 / -1.0 full-scale — 99.9%+ of the stream.
            w.witness(if (i % 2 == 0) 1.0 else -1.0)
        }
        // < 0.1% of the stream: genuine fine 24-bit detail, not on any
        // coarse grid.
        w.witness(0.123456789123)
        w.witness(0.987654321098)

        val strict = w.strictEffectiveBits()
        val floor = w.practicalFloorBits()
        assertTrue("expected strict bits near container depth from the fine-detail samples, got $strict",
            strict != null && strict >= 20)
        assertTrue("floor figure must NOT spuriously collapse to ~2-bit from the full-scale majority, got $floor",
            floor != null && floor >= 20)
    }

    @Test
    fun `low-resolution signal quantized to few bits reports a small strict figure`() {
        val w = BitDepthWitness(containerBitDepth = 16)
        // 4-bit signed grid: levels = 2^3 - 1 = 7. Value exactly on that grid.
        val levels = 7.0
        val exact4Bit = 3.0 / levels
        w.witness(exact4Bit)
        val strict = w.strictEffectiveBits()
        assertTrue("expected <= 4 bits for an exact 4-bit-grid value, got $strict",
            strict != null && strict <= 4)
    }

    @Test
    fun `full-resolution dithered signal reports strict bits near the container depth`() {
        val w = BitDepthWitness(containerBitDepth = 16)
        // A value that does NOT fall cleanly on any low-bit grid — forces the
        // search to the container's full depth.
        w.witness(0.123456789)
        assertEquals(16, w.strictEffectiveBits())
    }

    @Test
    fun `practical floor is null before any sample witnessed`() {
        val w = BitDepthWitness(containerBitDepth = 16)
        assertNull(w.strictEffectiveBits())
        assertNull(w.practicalFloorBits())
    }

    @Test
    fun `practical floor stays low when only one high-resolution outlier is present`() {
        // A dithered-16-in-24 style file: overwhelmingly 16-bit-grid samples
        // with one full-depth outlier. Strict should catch the outlier;
        // practical floor should stay near 16.
        val w = BitDepthWitness(containerBitDepth = 24)
        val levels16 = ((1L shl 15) - 1L).toDouble()
        repeat(2000) { w.witness((it % 100) / levels16) }
        w.witness(0.123456789123)  // one full-resolution outlier
        val strict = w.strictEffectiveBits()!!
        val floor = w.practicalFloorBits()!!
        assertTrue("strict ($strict) should exceed floor ($floor) on a mostly-16-bit stream with one outlier",
            strict >= floor)
        assertTrue("floor should stay well below the container depth given 2000 16-bit-grid samples, got $floor",
            floor <= 18)
    }

    @Test
    fun `constructor rejects out-of-range container bit depth`() {
        var threw = false
        try {
            BitDepthWitness(containerBitDepth = 0)
        } catch (e: IllegalArgumentException) {
            threw = true
        }
        assertTrue(threw)
    }
}
