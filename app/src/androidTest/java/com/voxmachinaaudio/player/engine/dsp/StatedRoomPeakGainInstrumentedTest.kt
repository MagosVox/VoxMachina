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
import com.voxmachinaaudio.player.audio.NativeConvolverBridge
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.sin
import kotlin.random.Random

/**
 * Rite of the Stated Room G1, tests (a) and (b) THROUGH THE JNI on a device (androidTest): the native room-kernel peak-gain function reached by
 * [NativeConvolverBridge.nativeMeasurePeakGainDb] and by the production [NativeIrPeakGainMeasurer]. The same kernels and hand figures are pinned natively in
 * equal_depth_tests.cpp (StatedRoomPeak.*); this class proves the marshalling (interleave, frames, channels, NaN-to-null) carries the same figure. Lane: engine.
 */
@RunWith(AndroidJUnit4::class)
class StatedRoomPeakGainInstrumentedTest {

    private fun measure(samples: FloatArray, channels: Int): Float? = NativeIrPeakGainMeasurer().measure(samples, channels, 48_000)?.db

    private fun db(x: Double) = 20.0 * log10(x)

    // TA1: [androidTest, JNI] the production measurer on kernels figured by hand: unit Dirac 0.000 dB; {0.9, 0.9} H(0) = 1.8 -> 20 log10 1.8 = +5.105 dB; 64 x 0.1 H(0) = 6.4 -> +16.124 dB; {1.5, -1.5} |H| = 3 |sin(w/2)|, max 3 at Nyquist -> +9.542 dB;
    //   all-zero -> -infinity (a figure, not a failure); stereo interleaved L R L R: {0.5,0 | 0.9,0.9} has the right channel at +5.105 dB and the left at -6.021 dB, and the louder channel decides in either order. Three channels cannot be measured: null.
    // TA2: the DSP screen's number for a loaded IR is the room's true loudest gain, the same as the native tests state.
    // TA3: Stated Room G1 Test (a) (JNI half), the measurer's NaN-to-null contract.
    @Test
    fun knownKernelsReadTheirHandFiguredPeakThroughTheJni() {
        assertEquals(0.0, measure(floatArrayOf(1f, 0f, 0f, 0f), 1)!!.toDouble(), 1e-3)
        assertEquals(5.105, measure(floatArrayOf(0.9f, 0.9f), 1)!!.toDouble(), 2e-3)
        assertEquals(db(1.8), measure(floatArrayOf(0.9f, 0.9f), 1)!!.toDouble(), 1e-4)
        assertEquals(16.124, measure(FloatArray(64) { 0.1f }, 1)!!.toDouble(), 2e-3)
        assertEquals(9.542, measure(floatArrayOf(1.5f, -1.5f), 1)!!.toDouble(), 2e-3)
        val zero = measure(FloatArray(64), 1)
        assertTrue("all-zero reads -infinity, got $zero", zero != null && zero.isInfinite() && zero < 0f)
        assertEquals("right {0.9,0.9} louder", 5.105, measure(floatArrayOf(0.5f, 0.9f, 0f, 0.9f), 2)!!.toDouble(), 2e-3)
        assertEquals("left {0.9,0.9} louder", 5.105, measure(floatArrayOf(0.9f, 0.5f, 0.9f, 0f), 2)!!.toDouble(), 2e-3)
        assertNull("three channels cannot be measured", measure(FloatArray(6), 3))
        // The raw bridge: NaN on a refused measurement, the same figure otherwise.
        NativeConvolverBridge.ensureLoaded()
        assertNull(NativeConvolverBridge.nativeMeasurePeakGainDb(FloatArray(4), 2, 3))
        val pair = NativeConvolverBridge.nativeMeasurePeakGainDb(floatArrayOf(0.9f, 0.9f), 2, 1)!!
        assertEquals(5.105, pair[0].toDouble(), 2e-3)
        assertEquals("{0.9, 0.9} peaks at DC: fraction 0", 0f, pair[1], 0f)
    }

    /** One channel's max |H| in dB by a direct double DFT on the grid of [pad] x the length, over the unpadded bins [lo, hi]; independent of the native FFT. */
    private fun dftPeakDb(h: FloatArray, pad: Int, lo: Int, hi: Int): Double {
        val n = h.size.toLong() * pad
        var best = 0.0
        for (m in lo.toLong() * pad..hi.toLong() * pad) {
            var re = 0.0
            var im = 0.0
            for (i in h.indices) {
                val a = 2.0 * PI * ((m * i) % n).toDouble() / n.toDouble()
                re += h[i] * cos(a)
                im -= h[i] * sin(a)
            }
            best = max(best, re * re + im * im)
        }
        return 10.0 * log10(best)
    }

    // TA1: [androidTest, JNI] BETWEEN-BIN: a 1,024-frame Hann-windowed sinusoid at 100.25 cycles per kernel (a quarter-bin off the unpadded grid) and a rectangular one at 100.25: each reads within 0.1 dB of a 16x-padded double DFT reference computed here.
    //   POSITIVE CONTROL: the same reference at 2x padding (grid points 0 and 0.5 bins away, the line 0.25 from each) reads LOW by more than 0.1 dB, so a 2x-padded measurer would fail this test. Hand figures at 2x: Hann sinc(0.25)/(1-0.0625) =
    //   0.9003/0.9375 = 0.9603 -> -0.351 dB; rectangular sinc(0.25) = 0.9003 -> -0.911 dB (the ratified law's "about -0.9 dB" is the rectangular figure).
    // TA2: a sharp room resonance between two bins is stated at its true height.
    // TA3: Stated Room G1 Test (b).
    @Test
    fun aBetweenBinPeakReadsWithinTenthOfADbOfA16xReferenceAndFailsAt2x() {
        val len = 1024
        val k0 = 100
        for (hann in listOf(true, false)) {
            val h = FloatArray(len) { n ->
                val w = if (hann) 0.5 - 0.5 * cos(2.0 * PI * n / len) else 1.0
                (0.5 * w * sin(2.0 * PI * (k0 + 0.25) * n / len + 0.37)).toFloat()
            }
            val measured = measure(h, 1)!!.toDouble()
            val ref16 = dftPeakDb(h, 16, k0 - 8, k0 + 8)
            val ref2 = dftPeakDb(h, 2, k0 - 8, k0 + 8)
            assertEquals("hann=$hann measured vs 16x reference", ref16, measured, 0.1)
            assertTrue("hann=$hann positive control: 2x padding reads ${ref2 - ref16} dB, outside the 0.1 dB window", ref16 - ref2 > 0.1)
        }
    }

    private fun ir(samples: FloatArray, channels: Int, name: String) = ConvolverIr(
        samples = samples,
        taps = samples.size / channels,
        channels = channels,
        originalRateHz = 48000,
        finalRateHz = 48000,
        peakGainDb = measure(samples, channels) ?: error("peak gain unmeasurable for $name"),
        displayName = name,
        sourceUri = null,
        rawSamples = samples,
    )

    // TA1: [androidTest, real native] THE FLIP PUBLISHES THE INCOMING FIGURE AT COMMIT. IR A is a unit Dirac (0.000 dB), IR B is 64 x 0.1 (+16.124 dB, H(0) = 6.4). After prepareFlip + commitFlip, with no process call yet and so no promotion,
    //   committedIrFacts.peakGain.db must read B's figure (the measurer's, to 1e-4 dB), not A's. Then real process blocks drive the warm, the catch-up and the crossfade to promotion (isBusy drops), and the figure must still be B's.
    //   FAILS ON THE UNCURED CODE: commitFlip sets irDisplayName/irTaps/irChannels/irSourceRateHz but leaves the native handle of the OLD primary in place, and the old per-handle peakIrGainDb() accessor (since removed) asked that handle, so it returns A's 0.000 dB from commit
    //   until promoteIncoming() swaps the handle at the crossfade's end; the immediate-after-commit assertion reads 0 dB where +16.124 is owed. (The post-promotion assertion passes on both.)
    // TA2: the Peak gain row names the room the listener has just chosen, at once, never the previous room's figure while the crossfade runs.
    // TA3: Stated Room G1 production cure 1 (commitFlip caches the incoming kernel's measured figure).
    @Test
    fun aFlipStatesTheIncomingRoomsPeakFromTheMomentOfCommit() {
        val blockSize = 1024
        val irA = ir(FloatArray(4096).apply { this[0] = 1f }, 1, "dirac")
        val irB = ir(FloatArray(64) { 0.1f }, 1, "boxcar")
        val figureA = measure(irA.samples, 1)!!
        val figureB = measure(irB.samples, 1)!!
        assertEquals(0.0, figureA.toDouble(), 1e-3)
        assertEquals(16.124, figureB.toDouble(), 2e-3)

        val processor = ConvolverProcessor(sampleRateHz = 48000, channelCount = 1, blockSize = blockSize, ir = irA)
        try {
            assertEquals("before any flip: A's figure", figureA.toDouble(), processor.committedIrFacts.peakGain.db.toDouble(), 1e-4)

            // Real history first, so the flip warms (a FULL kernel's worth of input) rather than declaring a cold start.
            val rng = Random(7L)
            fun pump() {
                val buf = FloatArray(blockSize) { rng.nextFloat() * 0.2f - 0.1f }
                processor.process(buf, blockSize)
            }
            repeat(8) { pump() }

            val prepared = processor.prepareFlip(irB)
            assertTrue("prepareFlip built the incoming state", prepared != null)
            assertTrue("commitFlip accepted", processor.commitFlip(prepared!!))
            assertTrue("a window is pending", processor.isBusy)

            // No process call since the commit: the crossfade has not run, nothing is promoted.
            assertEquals("immediately after commit: B's figure, not A's", figureB.toDouble(), processor.committedIrFacts.peakGain.db.toDouble(), 1e-4)

            // Drive warm -> catch-up -> window -> promotion through the real process path.
            var blocks = 0
            while (processor.isBusy && blocks < 2000) { pump(); blocks++ }
            Log.i(TAG, "flip promoted after $blocks blocks of $blockSize")
            assertFalse("the crossfade completed and promoted", processor.isBusy)
            assertEquals("after promotion: still B's figure", figureB.toDouble(), processor.committedIrFacts.peakGain.db.toDouble(), 1e-4)
            assertEquals("the diagnostic taps are B's", 64, processor.irTaps)
            processor.reapRetiredForms()
        } finally {
            processor.destroy()
        }
    }

    // TA1: [androidTest, real native] THE FULL-LENGTH CASE: a 131,072-tap STEREO decaying-noise room (the room's ceiling at every rate up to 384 kHz, the largest legal IR; padded 8x = 1,048,576-point transforms, inside kMaxSize 1,048,576). The standalone measurer and a
    //   ConvolverProcessor built from the same samples each give a finite figure, and the two agree to 1e-4 dB (the convolver measures at create with the same native function). The measurement's wall time is printed to logcat (tag StatedRoomPeak) and NOT asserted.
    // TA2: the largest room a listener can load still gets a stated peak, and the DSP screen and the pipeline card state the same number.
    // TA3: Stated Room G1 bound (frames <= kMaxSize/8 admits the room's 131,072-tap top) and SR-I1 (one function, one figure).
    @Test
    fun aFullLengthStereoRoomIsMeasuredFiniteAndTheMeasurerAndConvolverAgree() {
        val taps = ceiling(48_000)
        assertEquals(131072, taps)
        val rng = Random(11L)
        val samples = FloatArray(taps * 2)
        for (n in 0 until taps) {
            val env = exp(-n / 12000.0).toFloat()
            samples[2 * n] = env * (rng.nextFloat() * 2f - 1f) * 0.5f
            samples[2 * n + 1] = env * (rng.nextFloat() * 2f - 1f) * 0.5f
        }

        val t0 = System.nanoTime()
        val figure = measure(samples, 2)
        val ms = (System.nanoTime() - t0) / 1_000_000.0
        Log.i(TAG, "full-length measurement: $taps taps x 2 ch, figure=$figure dB, wall time=$ms ms")
        println("StatedRoomPeak full-length measurement: $taps taps x 2 ch, figure=$figure dB, wall time=$ms ms")
        assertTrue("a 131,072-tap stereo room is measurable", figure != null)
        assertTrue("the figure is finite, got $figure", figure!!.isFinite())

        val processor = ConvolverProcessor(
            sampleRateHz = 48000,
            channelCount = 2,
            blockSize = 1024,
            ir = ConvolverIr(
                samples = samples, taps = taps, channels = 2, originalRateHz = 48000, finalRateHz = 48000,
                peakGainDb = figure, displayName = "full-length", sourceUri = null, rawSamples = samples,
            ),
        )
        try {
            val fromConvolver = processor.committedIrFacts.peakGain.db
            Log.i(TAG, "full-length convolver figure=$fromConvolver dB")
            assertTrue("the convolver's figure is finite, got $fromConvolver", fromConvolver.isFinite())
            assertEquals("measurer and convolver agree", figure.toDouble(), fromConvolver.toDouble(), 1e-4)
        } finally {
            processor.destroy()
        }
    }

    private companion object {
        const val TAG = "StatedRoomPeak"
    }
}
