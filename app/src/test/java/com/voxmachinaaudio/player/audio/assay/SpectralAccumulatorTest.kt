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
import kotlin.math.sin

/**
 * Rite of the Charta Unbound — Gate 2.
 *
 * Bandwidth/spectral-edge/noise-floor coverage for [SpectralAccumulator] on
 * synthetic band-limited and full-band signals — EI6 (bandwidth certainty,
 * stated floor) coverage. EI7 (edge != verdict) is enforced by construction
 * (this type has no verdict-emitting code path) and separately
 * grep-verified for forbidden substrings.
 */
class SpectralAccumulatorTest {

    private val sampleRate = 44_100

    /** Feed a signal generator through the accumulator in bounded chunks —
     *  mirrors how AssayDecodeDriver actually calls accumulate() in slices,
     *  rather than one giant buffer, which also exercises the
     *  cross-chunk windowing/ring-buffer logic. */
    private fun feed(acc: SpectralAccumulator, totalFrames: Int, chunkFrames: Int, gen: (Int) -> Double) {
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
    fun `silence produces no witnessed bandwidth`() {
        val acc = SpectralAccumulator(channelCount = 1, sampleRateHz = sampleRate)
        feed(acc, totalFrames = sampleRate * 2, chunkFrames = 4096) { 0.0 }
        val result = acc.finish()
        assertNull(result.spectralEdgeHz)
    }

    @Test
    fun `full-scale low-frequency sinusoid reports a bandwidth well below Nyquist, not full-band`() {
        // Note on tolerance: a full-scale (0dBFS) tone's Hann-windowed
        // sidelobes still exceed the very deep -130dBFS floor (RULED
        // decision 2) some distance past the tone's own bin — reference
        // computation (independent DFT) for a 1kHz tone at 44100Hz/N=4096
        // finds the topmost bin exceeding -130dBFS at ~1733Hz, not exactly
        // 1000Hz. This IS the physical behavior of a Hann-windowed FFT at
        // a floor this deep, not a code defect — it is exactly the
        // open-validation concern EI6 names ("validate against real hi-res
        // masters before EI6 locks"). The assertion here is deliberately
        // loose (well below Nyquist, not exactly at the tone) to test the
        // real behavior rather than an idealized one.
        val acc = SpectralAccumulator(channelCount = 1, sampleRateHz = sampleRate)
        val toneHz = 1000.0
        feed(acc, totalFrames = sampleRate * 2, chunkFrames = 4096) { i ->
            sin(2.0 * PI * toneHz * i / sampleRate)
        }
        val result = acc.finish()
        assertTrue(result.spectralEdgeHz != null)
        assertTrue(
            "expected edge well below Nyquist for a 1kHz tone, got ${result.spectralEdgeHz}",
            result.spectralEdgeHz!! < 5000.0,
        )
        assertTrue(
            "expected edge at or above the tone's own frequency, got ${result.spectralEdgeHz}",
            result.spectralEdgeHz!! >= toneHz,
        )
    }

    @Test
    fun `band-limited signal (16kHz cutoff) reports bandwidth well below full band`() {
        val acc = SpectralAccumulator(channelCount = 1, sampleRateHz = sampleRate)
        // Sum of several harmonics all below 16kHz — simulates a
        // band-limited (e.g. lossy-sourced) master.
        val toneHz = 15_800.0
        feed(acc, totalFrames = sampleRate * 2, chunkFrames = 4096) { i ->
            sin(2.0 * PI * toneHz * i / sampleRate) * 0.5
        }
        val result = acc.finish()
        assertTrue(result.spectralEdgeHz != null)
        assertTrue(
            "band-limited signal should report edge well below Nyquist (${sampleRate / 2}), got ${result.spectralEdgeHz}",
            result.spectralEdgeHz!! < 18_000.0,
        )
    }

    @Test
    fun `full-band white-noise-ish signal reports bandwidth near Nyquist`() {
        val acc = SpectralAccumulator(channelCount = 1, sampleRateHz = sampleRate)
        // A deterministic pseudo-noise generator (sum of many high-density
        // sinusoids) rather than true random — keeps the test reproducible
        // while still exercising near-full-spectrum energy.
        feed(acc, totalFrames = sampleRate * 2, chunkFrames = 4096) { i ->
            var sum = 0.0
            var freq = 100.0
            while (freq < sampleRate / 2.0 - 200.0) {
                sum += sin(2.0 * PI * freq * i / sampleRate)
                freq += 971.0 // odd stride to avoid harmonic alignment
            }
            sum / 20.0
        }
        val result = acc.finish()
        assertTrue(result.spectralEdgeHz != null)
        assertTrue(
            "full-band signal should report edge close to Nyquist, got ${result.spectralEdgeHz}",
            result.spectralEdgeHz!! > sampleRate / 2.0 * 0.7,
        )
    }

    @Test
    fun `spectral floor constant is the campaign-ruled -130 dBFS`() {
        assertEquals(-130.0, SpectralAccumulator.SPECTRAL_FLOOR_DBFS, 0.0)
    }

    @Test
    fun `noise floor is reported for a tonal signal with quiet spectral regions`() {
        val acc = SpectralAccumulator(channelCount = 1, sampleRateHz = sampleRate)
        feed(acc, totalFrames = sampleRate * 2, chunkFrames = 4096) { i ->
            sin(2.0 * PI * 1000.0 * i / sampleRate)
        }
        val result = acc.finish()
        assertTrue(result.noiseFloorDbfs != null)
        // The noise floor of a clean tone's quiet bins should sit well
        // below the tone's own level.
        assertTrue(result.noiseFloorDbfs!! < -20.0)
    }

    @Test
    fun `rejects non power-of-two window size`() {
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
            SpectralAccumulator(channelCount = 1, sampleRateHz = sampleRate, windowSize = 100)
        }
    }

    @Test
    fun `a single accumulate call draining a large burst of pending windows still completes correctly`() {
        // Regression coverage for the Gate 2 Veritas P1/P0 window-drain cap
        // (maxWindowsPerAccumulateCall): feed far more samples in one
        // accumulate() call than a single call's cap can drain immediately
        // (e.g. what a high sample rate like 384kHz would complete in one
        // throttled slice) — this does not directly observe the internal
        // per-call burst bound (that is an implementation-internal
        // scheduling detail), but it does pin the correctness invariant the
        // cap must preserve: total windows processed, and therefore the
        // final measurement, must be identical whether drained in one big
        // burst or many small ones. A window-size of 256 keeps the sample
        // count needed to exceed several caps' worth of windows small and
        // the test fast.
        val windowSize = 256
        val toneHz = 1000.0
        val totalFrames = windowSize * 200 // far more than the per-call drain cap's worth of hops

        val bigBurst = SpectralAccumulator(channelCount = 1, sampleRateHz = sampleRate, windowSize = windowSize)
        val bigBuf = FloatArray(totalFrames) { i -> sin(2.0 * PI * toneHz * i / sampleRate).toFloat() }
        bigBurst.accumulate(bigBuf, totalFrames) // one call, must internally cap+carry surplus
        val bigBurstResult = bigBurst.finish()

        val smallSlices = SpectralAccumulator(channelCount = 1, sampleRateHz = sampleRate, windowSize = windowSize)
        feed(smallSlices, totalFrames = totalFrames, chunkFrames = 64) { i ->
            sin(2.0 * PI * toneHz * i / sampleRate)
        }
        val smallSlicesResult = smallSlices.finish()

        assertTrue(bigBurstResult.spectralEdgeHz != null)
        assertTrue(smallSlicesResult.spectralEdgeHz != null)
        assertEquals(
            "one-big-call and many-small-calls must reach the same measurement — the drain cap " +
                "must only reshape the per-call burst, never change total windows processed",
            smallSlicesResult.spectralEdgeHz!!,
            bigBurstResult.spectralEdgeHz!!,
            1e-6,
        )
        assertEquals(
            smallSlicesResult.noiseFloorDbfs!!,
            bigBurstResult.noiseFloorDbfs!!,
            1e-6,
        )
    }

    /** Mirrors [SpectralAccumulator.maxWindowsPerAccumulateCall]'s formula
     *  exactly, so tests can assert against the expected per-rate cap
     *  without hardcoding numbers that would silently drift out of sync
     *  with the production formula. */
    private fun expectedCap(sampleRateHz: Int, windowSize: Int): Int {
        val hopSize = windowSize / 2
        val sliceFrames = sampleRateHz.toLong() * SpectralAccumulator.SLICE_MS_APPROX / 1000L
        val windowsPerSlice = (sliceFrames + hopSize - 1) / hopSize
        return maxOf(1, (windowsPerSlice + 1).toInt())
    }

    @Test
    fun `a single accumulate call never drains more than the rate-scaled per-call cap`() {
        // Directly asserts the drain cap itself (via the internal
        // lastAccumulateWindowsDrained test hook), rather than only its
        // downstream correctness effect (the test above): feed one
        // accumulate() call enough samples for many more windows than the
        // cap, and assert the call's own drained-window count never exceeds
        // the cap — guarding against a future DEFAULT_WINDOW_SIZE/SLICE_MS
        // change (or someone simply deleting the cap check) silently
        // reintroducing an unbounded per-call FFT burst independent of
        // sample rate.
        val windowSize = 256
        val hopSize = windowSize / 2
        val acc = SpectralAccumulator(channelCount = 1, sampleRateHz = sampleRate, windowSize = windowSize)
        val cap = expectedCap(sampleRate, windowSize)

        // Enough frames for far more than the cap's worth of hops in a
        // single call.
        val manyWindowsWorthOfHops = cap * 5
        val totalFrames = windowSize + manyWindowsWorthOfHops * hopSize
        val buf = FloatArray(totalFrames) { i -> sin(2.0 * PI * 1000.0 * i / sampleRate).toFloat() }

        acc.accumulate(buf, totalFrames)

        assertTrue(
            "expected the drain to actually run (nonzero windows)",
            acc.lastAccumulateWindowsDrained > 0,
        )
        assertTrue(
            "single accumulate() call drained ${acc.lastAccumulateWindowsDrained} windows, expected <= $cap",
            acc.lastAccumulateWindowsDrained <= cap,
        )

        // A follow-up call with fresh samples should keep draining the
        // surplus windows carried over from the capped first call — proving
        // the surplus is not lost, merely deferred (correctness preserved
        // across the cap boundary), and remains within the same cap.
        val secondBuf = FloatArray(hopSize) { i -> sin(2.0 * PI * 1000.0 * i / sampleRate).toFloat() }
        acc.accumulate(secondBuf, hopSize)
        assertTrue(
            "second call drained ${acc.lastAccumulateWindowsDrained} windows, expected <= $cap",
            acc.lastAccumulateWindowsDrained <= cap,
        )
    }

    @Test
    fun `hi-res steady-state ring backlog stays bounded across many slices, not monotonically growing`() {
        // This is the test that would have caught the Gate 2 Veritas
        // re-audit [P0]: the prior FIXED cap of 4 windows could not drain a
        // hi-res (192kHz/384kHz) throttled slice's worth of windows in one
        // accumulate() call, so the ring backlog grew every slice across the
        // whole track (~800MB / ~14 ring-doublings by the end of a 4-minute
        // 384kHz track), deferring the entire track's FFT work to finish()'s
        // uncapped drain (~33,000 windows / ~40s un-yielded burst). At the
        // PRODUCTION DEFAULT_WINDOW_SIZE (4096) and hop (2048), feed many
        // successive accumulate() calls each carrying one slice's worth of
        // frames — mirroring AssayDecodeDriver's actual per-slice call
        // pattern — and assert the ring backlog never grows past roughly one
        // slice's worth of residual samples, i.e. flat across slices, not
        // trending upward.
        val windowSize = SpectralAccumulator.DEFAULT_WINDOW_SIZE
        val hopSize = windowSize / 2
        val sliceCount = 60

        for (sampleRateHz in intArrayOf(44_100, 48_000, 96_000, 176_400, 192_000, 352_800, 384_000)) {
            val acc = SpectralAccumulator(channelCount = 1, sampleRateHz = sampleRateHz, windowSize = windowSize)
            val sliceFrames = maxOf(1, sampleRateHz * 80 / 1000) // mirrors AssayDecodeDriver's SLICE_MS = 80

            var globalFrame = 0
            var maxBacklogAfterWarmup = 0
            for (slice in 0 until sliceCount) {
                val buf = FloatArray(sliceFrames) { i ->
                    sin(2.0 * PI * 1000.0 * (globalFrame + i) / sampleRateHz).toFloat()
                }
                acc.accumulate(buf, sliceFrames)
                globalFrame += sliceFrames

                // Skip the first couple of slices as warmup (the ring has to
                // fill to windowSize before the first window can even be
                // formed) — the invariant under test is steady-state
                // behavior, not the initial fill transient.
                if (slice >= 2) {
                    maxBacklogAfterWarmup = maxOf(maxBacklogAfterWarmup, acc.ringSizeForTest)
                }
            }

            // Bound: steady-state backlog should never exceed roughly one
            // slice's worth of samples plus a window's headroom for the
            // sub-window remainder — NOT grow toward sliceCount * sliceFrames
            // (which is what the unbounded-fixed-cap defect produced).
            val backlogBound = sliceFrames + windowSize
            assertTrue(
                "sampleRateHz=$sampleRateHz: steady-state ring backlog reached $maxBacklogAfterWarmup, " +
                    "expected to stay under one-slice-plus-a-window ($backlogBound) — a growing backlog " +
                    "means the per-call cap can't keep pace with this rate's slice arrival rate",
                maxBacklogAfterWarmup <= backlogBound,
            )
        }
    }

    @Test
    fun `finish after a hi-res slice feed drains only a small residual, not a track-sized backlog`() {
        // Companion assertion to the backlog-bound test above: after many
        // hi-res slices have been fed via the normal accumulate() path,
        // finish()'s own drain (which runs uncapped) should have very little
        // left to do — at most a couple of windows' worth — because the
        // per-accumulate() cap already kept pace with the slice arrival
        // rate. Under the old fixed-cap defect, finish() would instead have
        // to drain the whole track's deferred backlog in one uncapped burst.
        val windowSize = SpectralAccumulator.DEFAULT_WINDOW_SIZE
        val hopSize = windowSize / 2
        val sampleRateHz = 384_000
        val sliceFrames = maxOf(1, sampleRateHz * 80 / 1000)
        val sliceCount = 60

        val acc = SpectralAccumulator(channelCount = 1, sampleRateHz = sampleRateHz, windowSize = windowSize)
        var globalFrame = 0
        for (slice in 0 until sliceCount) {
            val buf = FloatArray(sliceFrames) { i ->
                sin(2.0 * PI * 1000.0 * (globalFrame + i) / sampleRateHz).toFloat()
            }
            acc.accumulate(buf, sliceFrames)
            globalFrame += sliceFrames
        }

        val backlogBeforeFinish = acc.ringSizeForTest
        acc.finish()

        // A residual backlog of at most ~one slice's worth of windows'
        // worth of samples, not the whole track (60 slices' worth).
        val residualWindowsWorth = backlogBeforeFinish / hopSize
        val oneSliceWorthOfWindows = (sliceFrames / hopSize) + 2
        assertTrue(
            "expected finish() to only need to drain a small residual (~one slice's worth: " +
                "$oneSliceWorthOfWindows windows), but $residualWindowsWorth windows' worth of samples " +
                "were still queued before finish() ran — this is the track-sized-backlog defect shape",
            residualWindowsWorth <= oneSliceWorthOfWindows,
        )
    }

    @Test
    fun `stereo input uses channel 0 only without throwing`() {
        val acc = SpectralAccumulator(channelCount = 2, sampleRateHz = sampleRate)
        val totalFrames = sampleRate * 2
        var frame = 0
        val chunkFrames = 4096
        while (frame < totalFrames) {
            val n = minOf(chunkFrames, totalFrames - frame)
            val buf = FloatArray(n * 2)
            for (i in 0 until n) {
                val t = (frame + i)
                buf[i * 2] = sin(2.0 * PI * 1000.0 * t / sampleRate).toFloat()
                buf[i * 2 + 1] = sin(2.0 * PI * 5000.0 * t / sampleRate).toFloat()
            }
            acc.accumulate(buf, n)
            frame += n
        }
        val result = acc.finish()
        assertTrue(result.spectralEdgeHz != null)
    }
}
