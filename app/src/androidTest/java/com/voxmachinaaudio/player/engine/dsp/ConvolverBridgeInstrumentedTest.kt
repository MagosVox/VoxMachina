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

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.abs
import kotlin.random.Random

/**
 * Sacred Imprint Phase B/C Step 1 — JNI bridge correctness on real hardware.
 *
 * Mirrors `FftRealSpikeTest`'s logging-first approach: full numeric output is
 * written to logcat under tag "ConvolverBridge" for the Regent to review,
 * and JUnit assertions fail the test on catastrophic regressions (max abs
 * error above a generous bound, partition count mismatch, handle == 0).
 *
 * Five correctness experiments:
 *
 * 1. **Identity (delta-at-0, mono)** — 4096-tap IR with `samples[0]=1`. The
 *    convolution of any signal with delta is the identity, so output == input
 *    within float epsilon. Validates the entire round-trip through the JNI
 *    bridge: marshalling, FDL bookkeeping, FFT round-trip, overlap-save tail
 *    discard, partition accumulation across multiple partitions.
 *
 * 2. **Delay (delta-at-N, mono)** — 4096-tap IR with `samples[100]=1`. Output
 *    is input delayed by 100 samples. The first 100 samples of block 0 are
 *    the warm-up window (no past input) and must be zero. Verifies the
 *    convolver respects positional structure and warm-up doctrine.
 *
 * 3. **Identity (delta-at-0, stereo)** — interleaved L/R 4096-tap delta IR
 *    on a stereo signal. Verifies per-channel processing and the deinterleave
 *    / re-interleave path on both sides of the JNI boundary.
 *
 * 4. **Reset clears state** — push warm-up data through, call [ConvolverProcessor.resetState],
 *    push fresh data through, verify identity recovery (the convolver should
 *    behave as if it had just been constructed).
 *
 * 5. **Lifecycle hygiene** — destroy + recreate cycle. Verifies the JNI
 *    bridge does not leak handles and that a fresh convolver after a destroy
 *    produces the same partition count and identical correctness behavior.
 *
 * How to run from the command line:
 * ```
 * ./gradlew :app:connectedDebugAndroidTest \
 *     --tests "*.ConvolverBridgeInstrumentedTest"
 * ```
 *
 * How to run from Android Studio:
 *     Green-arrow on individual test methods or the whole class.
 *
 * How to capture results:
 *     adb logcat -s ConvolverBridge:I Convolver:I
 */
@RunWith(AndroidJUnit4::class)
class ConvolverBridgeInstrumentedTest {

    @Test
    fun deltaIrIsIdentityForMonoInput() {
        val blockSize = 1024
        val irTaps = 4096
        val irData = FloatArray(irTaps).apply { this[0] = 1f }
        val ir = syntheticIr(irData, channels = 1, name = "delta-mono-at0")

        val convolver = ConvolverProcessor(
            sampleRateHz = 48000,
            channelCount = 1,
            blockSize = blockSize,
            ir = ir,
        )

        try {
            assertEquals("partition count for 4096 / 1024", 4, convolver.partitionCount())
            assertEquals("ir taps survives JNI round-trip", irTaps, convolver.irTaps)

            // The rebuffering layer adds blockSize frames of latency. Push 4
            // blocks of input and compare output[blockSize..end) to input[0..end-blockSize).
            val totalFrames = blockSize * 4
            val input = generateNoise(totalFrames, channels = 1, seed = 42L)
            val output = FloatArray(totalFrames)
            for (b in 0 until 4) {
                val buf = input.copyOfRange(b * blockSize, (b + 1) * blockSize)
                convolver.process(buf, blockSize)
                System.arraycopy(buf, 0, output, b * blockSize, blockSize)
            }

            // Output frames [blockSize..end) should equal input frames [0..end-blockSize)
            // within float epsilon (delta IR + 1-block rebuffering latency = identity-with-delay).
            var maxAbs = 0f
            for (i in blockSize until totalFrames) {
                val err = abs(output[i] - input[i - blockSize])
                if (err > maxAbs) maxAbs = err
            }
            Log.i(TAG, "delta@0 mono (rebuffered): blockSize=$blockSize irTaps=$irTaps maxAbsErr=$maxAbs")
            assertTrue("delta@0 mono identity failed: maxAbsErr=$maxAbs", maxAbs < TOLERANCE)

            // The first block of output should be the rebuffering prefill (zeros).
            var prefillMax = 0f
            for (i in 0 until blockSize) {
                val a = abs(output[i])
                if (a > prefillMax) prefillMax = a
            }
            Log.i(TAG, "delta@0 mono prefill window [0..$blockSize) max=$prefillMax")
            assertTrue("rebuffer prefill not zero: max=$prefillMax", prefillMax < TOLERANCE)
        } finally {
            convolver.destroy()
        }
    }

    /**
     * Verifies the rebuffering layer correctly handles non-power-of-2 chunk
     * sizes — e.g. the 480-frame chunks the float producer thread sends at
     * 48 kHz with the engine's cadence-derived chunk sizing. Without
     * rebuffering this case would silently no-op (Council P1 finding).
     */
    @Test
    fun rebufferHandlesNonPowerOfTwoChunkSize() {
        val blockSize = 1024
        val irTaps = 4096
        val irData = FloatArray(irTaps).apply { this[0] = 1f }
        val ir = syntheticIr(irData, channels = 1, name = "delta-rebuffer")

        val convolver = ConvolverProcessor(
            sampleRateHz = 48000,
            channelCount = 1,
            blockSize = blockSize,
            ir = ir,
        )

        try {
            // Use 480-frame chunks (the cadence-derived chunk size at 48 kHz)
            val chunkSize = 480
            val totalChunks = 12  // 5760 frames total — exceeds blockSize × 5
            val totalFrames = chunkSize * totalChunks
            val input = generateNoise(totalFrames, channels = 1, seed = 99L)
            val output = FloatArray(totalFrames)
            for (c in 0 until totalChunks) {
                val buf = input.copyOfRange(c * chunkSize, (c + 1) * chunkSize)
                convolver.process(buf, chunkSize)
                System.arraycopy(buf, 0, output, c * chunkSize, chunkSize)
            }

            // Output frames [blockSize..end) should equal input frames [0..end-blockSize)
            // within float epsilon. The rebuffering latency is exactly blockSize regardless
            // of chunk size, because the prefill is one full native block.
            var maxAbs = 0f
            for (i in blockSize until totalFrames) {
                val err = abs(output[i] - input[i - blockSize])
                if (err > maxAbs) maxAbs = err
            }
            Log.i(TAG, "rebuffer 480-frame chunks: totalFrames=$totalFrames maxAbsErr=$maxAbs")
            assertTrue("rebuffered 480-chunk identity failed: maxAbsErr=$maxAbs", maxAbs < TOLERANCE)
        } finally {
            convolver.destroy()
        }
    }

    @Test
    fun deltaAtIndexNDelaysInputByNSamples() {
        val blockSize = 1024
        val irTaps = 4096
        val n = 100
        val irData = FloatArray(irTaps).apply { this[n] = 1f }
        val ir = syntheticIr(irData, channels = 1, name = "delta-mono-at$n")

        val convolver = ConvolverProcessor(
            sampleRateHz = 48000,
            channelCount = 1,
            blockSize = blockSize,
            ir = ir,
        )

        try {
            // Four blocks of input — enough to cross the (n + blockSize) delay window
            val totalFrames = blockSize * 4
            val input = generateNoise(totalFrames, channels = 1, seed = 42L)

            val output = FloatArray(totalFrames)
            for (b in 0 until 4) {
                val buf = input.copyOfRange(b * blockSize, (b + 1) * blockSize)
                convolver.process(buf, blockSize)
                System.arraycopy(buf, 0, output, b * blockSize, blockSize)
            }

            // Total delay = native delta@n delay (n samples) + rebuffer latency (blockSize samples).
            // Output[i] should equal input[i - n - blockSize] for i >= n + blockSize.
            val totalDelay = n + blockSize
            var maxAbs = 0f
            for (i in totalDelay until totalFrames) {
                val err = abs(output[i] - input[i - totalDelay])
                if (err > maxAbs) maxAbs = err
            }
            Log.i(TAG, "delta@$n mono delay (rebuffered): totalFrames=$totalFrames " +
                "totalDelay=$totalDelay maxAbsErr=$maxAbs")
            assertTrue("delta@$n delay failed: maxAbsErr=$maxAbs", maxAbs < TOLERANCE)

            // Combined warm-up window [0..totalDelay) must be zero (rebuffer prefill +
            // delta@n delay against zero past input).
            var warmupMax = 0f
            for (i in 0 until totalDelay) {
                val a = abs(output[i])
                if (a > warmupMax) warmupMax = a
            }
            Log.i(TAG, "delta@$n warmup window [0..$totalDelay) max=$warmupMax")
            assertTrue("delta@$n warmup not zero: max=$warmupMax", warmupMax < TOLERANCE)
        } finally {
            convolver.destroy()
        }
    }

    @Test
    fun deltaIrIsIdentityForStereoInput() {
        val blockSize = 1024
        val irTaps = 4096
        // Stereo IR: interleaved L,R deltas. samples[0]=L delta, samples[1]=R delta.
        val irData = FloatArray(irTaps * 2).apply {
            this[0] = 1f
            this[1] = 1f
        }
        val ir = syntheticIr(irData, channels = 2, name = "delta-stereo-at0")

        val convolver = ConvolverProcessor(
            sampleRateHz = 48000,
            channelCount = 2,
            blockSize = blockSize,
            ir = ir,
        )

        try {
            assertEquals("stereo IR taps", irTaps, convolver.irTaps)
            assertEquals("stereo IR channels", 2, convolver.irChannels)

            // Push 4 blocks of stereo input and compare output[blockSize..end) to
            // input[0..end-blockSize) — same rebuffering latency as the mono case.
            val totalFrames = blockSize * 4
            val input = generateNoise(totalFrames, channels = 2, seed = 42L)
            val output = FloatArray(totalFrames * 2)
            for (b in 0 until 4) {
                val buf = input.copyOfRange(b * blockSize * 2, (b + 1) * blockSize * 2)
                convolver.process(buf, blockSize)
                System.arraycopy(buf, 0, output, b * blockSize * 2, blockSize * 2)
            }

            // Compare frames [blockSize..end) of output to frames [0..end-blockSize) of input.
            // Stereo: each frame is 2 floats.
            var maxAbs = 0f
            for (frameIdx in blockSize until totalFrames) {
                val srcFrame = frameIdx - blockSize
                val errL = abs(output[frameIdx * 2] - input[srcFrame * 2])
                val errR = abs(output[frameIdx * 2 + 1] - input[srcFrame * 2 + 1])
                if (errL > maxAbs) maxAbs = errL
                if (errR > maxAbs) maxAbs = errR
            }
            Log.i(TAG, "delta@0 stereo (rebuffered): blockSize=$blockSize maxAbsErr=$maxAbs")
            assertTrue("delta@0 stereo identity failed: maxAbsErr=$maxAbs", maxAbs < TOLERANCE)
        } finally {
            convolver.destroy()
        }
    }

    @Test
    fun resetClearsStateAndRecoversIdentity() {
        val blockSize = 1024
        val irTaps = 4096
        val irData = FloatArray(irTaps).apply { this[0] = 1f }
        val ir = syntheticIr(irData, channels = 1, name = "delta-reset")

        val convolver = ConvolverProcessor(48000, 1, blockSize, ir)
        try {
            // Push a few warm-up blocks through (establishes FDL + overlap +
            // rebuffer state with non-zero content).
            for (b in 0 until 3) {
                val warm = generateNoise(blockSize, channels = 1, seed = 7L + b)
                convolver.process(warm, blockSize)
            }

            // Reset should drop native FDL + overlap AND the rebuffering layer
            // (input accumulator and output ring), leaving the convolver in its
            // initial post-construction state.
            convolver.resetState()

            // After reset, push 4 blocks of fresh input and verify the delayed
            // identity recovery — same shape as the un-reset identity test.
            val totalFrames = blockSize * 4
            val input = generateNoise(totalFrames, channels = 1, seed = 42L)
            val output = FloatArray(totalFrames)
            for (b in 0 until 4) {
                val buf = input.copyOfRange(b * blockSize, (b + 1) * blockSize)
                convolver.process(buf, blockSize)
                System.arraycopy(buf, 0, output, b * blockSize, blockSize)
            }

            var maxAbs = 0f
            for (i in blockSize until totalFrames) {
                val err = abs(output[i] - input[i - blockSize])
                if (err > maxAbs) maxAbs = err
            }
            Log.i(TAG, "reset then process (rebuffered): maxAbsErr=$maxAbs")
            assertTrue("post-reset identity failed: maxAbsErr=$maxAbs", maxAbs < TOLERANCE)

            // The first block of post-reset output must be the rebuffer prefill
            // zeros (NOT carrying over the warm-up data).
            var prefillMax = 0f
            for (i in 0 until blockSize) {
                val a = abs(output[i])
                if (a > prefillMax) prefillMax = a
            }
            Log.i(TAG, "post-reset prefill window max=$prefillMax")
            assertTrue("post-reset prefill not zero: max=$prefillMax", prefillMax < TOLERANCE)
        } finally {
            convolver.destroy()
        }
    }

    @Test
    fun destroyAndRecreateProducesEquivalentConvolver() {
        val blockSize = 1024
        val irTaps = 4096
        val irData = FloatArray(irTaps).apply { this[0] = 1f }
        val ir = syntheticIr(irData, channels = 1, name = "delta-cycle")

        // Cycle 1
        val first = ConvolverProcessor(48000, 1, blockSize, ir)
        val partsFirst = first.partitionCount()
        first.destroy()
        // partitionCount after destroy is 0 (handle cleared) — sanity check
        assertEquals("partition count after destroy", 0, first.partitionCount())

        // Cycle 2 — fresh handle, same IR
        val second = ConvolverProcessor(48000, 1, blockSize, ir)
        try {
            val partsSecond = second.partitionCount()
            assertEquals(
                "partition count mismatch across cycles",
                partsFirst, partsSecond,
            )

            // Process 4 blocks and verify the delayed identity post-recreate
            val totalFrames = blockSize * 4
            val input = generateNoise(totalFrames, channels = 1, seed = 42L)
            val output = FloatArray(totalFrames)
            for (b in 0 until 4) {
                val buf = input.copyOfRange(b * blockSize, (b + 1) * blockSize)
                second.process(buf, blockSize)
                System.arraycopy(buf, 0, output, b * blockSize, blockSize)
            }
            var maxAbs = 0f
            for (i in blockSize until totalFrames) {
                val err = abs(output[i] - input[i - blockSize])
                if (err > maxAbs) maxAbs = err
            }
            Log.i(TAG, "destroy+recreate (rebuffered): parts=$partsFirst maxAbsErr=$maxAbs")
            assertTrue("post-recreate identity failed: maxAbsErr=$maxAbs", maxAbs < TOLERANCE)
        } finally {
            second.destroy()
        }
    }

    // TA1: [androidTest] ONE FIGURE: for four IRs (64 x 0.1 mono, a stereo {0.5,0 | 0.9,0.9}, a stereo 4,096-tap noise IR, and a unit Dirac) the live native convolver's ConvolverProcessor.committedIrFacts.peakGain.db equals, bit for bit, the figure the production
    //   NativeIrPeakGainMeasurer gives for the same samples (the figure the DSP screen reads from the loaded IR). The processor is built from an IR whose own peakGainDb field is a sentinel (123 dB), so the processor cannot have read it. The 64 x 0.1
    //   figure is +16.124 dB by hand (H(0) = 6.4), not the tap peak -20 dB; the stereo figure is +5.105 dB (right channel {0.9, 0.9}, 20 log10 1.8).
    // TA2: the pipeline card and the DSP screen show the same Peak gain for one room.
    // TA3: Stated Room G1 Test (d), SR-I1 (one figure, one function).
    @Test
    fun theProcessorsPeakIrGainEqualsTheMeasurersFigureForTheSameIr() {
        val rng = Random(7L)
        val cases = listOf(
            Triple("64x0.1", FloatArray(64) { 0.1f }, 1),
            Triple("stereo-hand", floatArrayOf(0.5f, 0.9f, 0f, 0.9f), 2),
            Triple("stereo-noise", FloatArray(4096 * 2) { (rng.nextFloat() * 2f - 1f) * 0.05f }, 2),
            Triple("dirac", FloatArray(1024).also { it[0] = 1f }, 1),
        )
        for ((name, samples, ch) in cases) {
            val measured = NativeIrPeakGainMeasurer().measure(samples, ch, 48_000)!!
            val ir = ConvolverIr(
                samples = samples, taps = samples.size / ch, channels = ch, originalRateHz = 48000, finalRateHz = 48000,
                peakGainDb = 123f, displayName = name, sourceUri = null, rawSamples = samples,
            )
            val convolver = ConvolverProcessor(sampleRateHz = 48000, channelCount = ch, blockSize = 1024, ir = ir)
            try {
                Log.i(TAG, "one figure $name: processor=${convolver.committedIrFacts.peakGain.db}/${convolver.committedIrFacts.peakGain.hz} measurer=$measured")
                assertEquals("$name: one figure", measured.db, convolver.committedIrFacts.peakGain.db, 0f)
                // Stated Room G3 (Logis P1-5, P1-7): the handle's fraction x the processor's rate equals the measurer's fraction x the rate it was handed (both 48,000 here): one frequency for one kernel, bit for bit (null for the silent kernel).
                assertEquals("$name: one frequency", measured.hz, convolver.committedIrFacts.peakGain.hz)
            } finally {
                convolver.destroy()
            }
        }
        assertEquals(16.124, NativeIrPeakGainMeasurer().measure(FloatArray(64) { 0.1f }, 1, 48_000)!!.db.toDouble(), 2e-3)
        // 64 x 0.1 peaks at DC (H(0) = 6.4): 0 Hz, by hand.
        assertEquals(0f, NativeIrPeakGainMeasurer().measure(FloatArray(64) { 0.1f }, 1, 48_000)!!.hz!!, 0f)
        // The Nyquist kernel {1.5, -1.5} peaks at fs/2: 24,000 Hz at 48,000.
        assertEquals(24_000f, NativeIrPeakGainMeasurer().measure(floatArrayOf(1.5f, -1.5f), 1, 48_000)!!.hz!!, 0f)
        // The all-zero kernel: -infinity and no frequency.
        assertNull(NativeIrPeakGainMeasurer().measure(FloatArray(64), 1, 48_000)!!.hz)
        assertEquals(5.105, NativeIrPeakGainMeasurer().measure(floatArrayOf(0.5f, 0.9f, 0f, 0.9f), 2, 48_000)!!.db.toDouble(), 2e-3)
    }

    // ---- Helpers ----

    private fun syntheticIr(samples: FloatArray, channels: Int, name: String): ConvolverIr {
        val taps = samples.size / channels
        return ConvolverIr(
            samples = samples,
            taps = taps,
            channels = channels,
            originalRateHz = 48000,
            finalRateHz = 48000,
            // Stated Room G1 (e), re-derived: the field holds the IR's measured peak gain (max|H| in dB), the figure the loader stores, never a literal 0 or a tap scan.
            peakGainDb = NativeIrPeakGainMeasurer().measure(samples, channels, 48_000)?.db ?: error("peak gain unmeasurable for $name"),
            displayName = name,
            sourceUri = null,
            rawSamples = samples,
        )
    }

    private fun generateNoise(frames: Int, channels: Int, seed: Long): FloatArray {
        val rng = Random(seed)
        val out = FloatArray(frames * channels)
        for (i in out.indices) {
            out[i] = rng.nextFloat() * 2f - 1f  // [-1, 1)
        }
        return out
    }

    private fun maxAbsDiff(a: FloatArray, b: FloatArray): Float {
        require(a.size == b.size) { "size mismatch: ${a.size} vs ${b.size}" }
        var max = 0f
        for (i in a.indices) {
            val d = abs(a[i] - b[i])
            if (d > max) max = d
        }
        return max
    }

    companion object {
        private const val TAG = "ConvolverBridge"

        /**
         * Generous abs tolerance for the FFT-based convolver round-trip. The
         * Gate 1 hardware run on TC44Grip showed ~5e-7 max abs error for
         * delta-IR identity tests; 1e-4 leaves several orders of magnitude
         * of headroom for any minor JNI marshalling round-off without losing
         * regression-detection power for catastrophic bugs.
         */
        private const val TOLERANCE = 1e-4f
    }
}
