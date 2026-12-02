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

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import sun.misc.Unsafe
import java.lang.reflect.Field

/**
 * Rite of the Weighed Kernel, Scrutator docket T1 (engine lane): [DspChainManager.reresampleIrIfNeeded] passes the
 * dispatcher's output through unscaled. Driven on the JVM the way IronGiftResurrectionGuardTest drives it (an
 * Unsafe-allocated bare manager with the lock and a fake dispatcher injected).
 */
class ReresampleIrNoRescaleTest {

    private class RecordingDispatcher(val output: FloatArray) : IrResampleDispatcher {
        var samples: FloatArray? = null
        var channels = -1
        var sourceRate = -1
        var targetRate = -1
        override fun resample(samples: FloatArray, channels: Int, sourceRate: Int, targetRate: Int): FloatArray {
            this.samples = samples
            this.channels = channels
            this.sourceRate = sourceRate
            this.targetRate = targetRate
            return output
        }
    }

    private val unsafe: Unsafe by lazy {
        val f: Field = Unsafe::class.java.getDeclaredField("theUnsafe")
        f.isAccessible = true
        f.get(null) as Unsafe
    }

    private fun field(name: String): Field =
        DspChainManager::class.java.getDeclaredField(name).also { it.isAccessible = true }

    private fun manager(dispatcher: IrResampleDispatcher, loaded: ConvolverIr, measurer: IrPeakGainMeasurer = FakeIrPeakGainMeasurer()): DspChainManager {
        val m = DspChainManagerShell.allocate()
        unsafe.putObject(m, unsafe.objectFieldOffset(field("convolverHotSwapLock")), Any())
        unsafe.putObject(m, unsafe.objectFieldOffset(field("irResampleDispatcher")), dispatcher)
        unsafe.putObject(m, unsafe.objectFieldOffset(field("irPeakGainMeasurer")), measurer)
        field("loadedConvolverIr").set(m, loaded)
        return m
    }

    private fun reresample(m: DspChainManager, ir: ConvolverIr, rate: Int): ConvolverIr? {
        val method = DspChainManager::class.java.getDeclaredMethod(
            "reresampleIrIfNeeded", ConvolverIr::class.java, Int::class.javaPrimitiveType,
        ).also { it.isAccessible = true }
        return method.invoke(m, ir, rate) as? ConvolverIr
    }

    /** Mono IR stored at 96000 Hz from a 44100 Hz file; samples and rawSamples differ in content and length. */
    private fun makeIr(): ConvolverIr {
        val samples = FloatArray(8) { -(it + 1) * 0.03f }
        val raw = FloatArray(4) { (it + 1) * 0.1f }
        return ConvolverIr(
            samples = samples, taps = 8, channels = 1, originalRateHz = 44_100, finalRateHz = 96_000,
            peakGainDb = 0f, displayName = "room", sourceUri = null, rawSamples = raw, spectrumDb = null,
        )
    }

    // TA1: Calls DspChainManager.reresampleIrIfNeeded on a mono IR (file 44100 Hz, stored 96000 Hz) for a 48000 Hz target with a
    //   fake dispatcher returning a distinctive 6-frame array of 0.25f, then one of 131,072 + 10 frames (the ceiling at 48 kHz) of 0.25f. Asserts the
    //   dispatcher was handed the IR's rawSamples (same reference, never samples), channels 1, source 44100 (originalRateHz, not the
    //   stored 96000) and target 48000; that the result's samples are every one 0.25f (unscaled) at the right length (the second
    //   capped to 131,072); and that the peak is the injected measurer's figure (6.5 dB, never the tap peak 20*log10(0.25)).
    // TA2: When a session at another rate re-fits the listener's convolver room, the room plays at the level the file gave it:
    //   the re-fit neither boosts nor cuts it a second time on top of the resampler's own single correction.
    // TA3: WK-I1 (the scale is applied exactly once, in the dispatcher); P1 and P3 (no caller scales; re-resampling starts from
    //   rawSamples at originalRateHz); campaign section 6A, Scrutator docket T1.
    @Test
    fun reresample_passes_the_dispatchers_output_through_unscaled_from_rawSamples_at_originalRate() {
        val ir = makeIr()
        val fake = RecordingDispatcher(FloatArray(6) { 0.25f })

        val measurer = FakeIrPeakGainMeasurer(figure = 6.5f)
        val out = reresample(manager(fake, ir, measurer), ir, 48_000)

        assertNotNull(out)
        out!!
        assertSame("resampled from rawSamples, never samples", ir.rawSamples, fake.samples)
        assertEquals(1, fake.channels)
        assertEquals("from the file's own rate", 44_100, fake.sourceRate)
        assertEquals(48_000, fake.targetRate)
        assertEquals(6, out.taps)
        assertTrue("every sample is the dispatcher's 0.25f, unscaled", out.samples.all { it == 0.25f })
        // Stated Room G1 (JVM, re-derived): the stored figure is the injected measurer's 6.5 dB, NOT the tap peak 20*log10(0.25) = -12.04 dB the old scan read; the
        // measurer was handed the stored samples (the dispatcher's output) at the IR's channel count.
        assertEquals(6.5f, out.peakGainDb, 0f)
        // Stated Room G3: the frequency is the measurer's fraction (0.125) x the rate it was handed, the session's 48,000: 6,000 Hz (never x the file's 44,100 or the stored 96,000).
        assertEquals(48_000, measurer.lastRateHz)
        assertEquals(6_000f, out.peakGainHz)
        assertSame(fake.output, measurer.lastSamples)
        assertEquals(1, measurer.lastChannels)
        assertEquals(48_000, out.finalRateHz)

        val ir2 = makeIr()
        val cappedMeasurer = FakeIrPeakGainMeasurer(figure = 6.5f)
        val capped = reresample(manager(RecordingDispatcher(FloatArray(131_072 + 10) { 0.25f }), ir2, cappedMeasurer), ir2, 48_000)
        assertNotNull(capped)
        assertEquals("the measurer sees the CAPPED kernel", 131_072, cappedMeasurer.lastSamples!!.size)
        assertEquals(131_072, capped!!.taps)
        assertTrue("capped samples are still the dispatcher's 0.25f", capped.samples.all { it == 0.25f })
    }

    // TA1: the same re-fit with a measurer that cannot measure (returns null) returns null: no IR is stored with an unstated gain, and loadedConvolverIr is left as it was.
    // TA2: a session at another rate never shows a made-up Peak gain; the convolver is skipped for that session instead.
    // TA3: Stated Room G1 production item 2 (the re-fit takes its figure from the injected measurer; a null figure refuses).
    @Test
    fun reresample_with_an_unmeasurable_kernel_returns_null_and_keeps_the_loaded_ir() {
        val ir = makeIr()
        val m = manager(RecordingDispatcher(FloatArray(6) { 0.25f }), ir, FakeIrPeakGainMeasurer(figure = null))
        assertNull(reresample(m, ir, 48_000))
        assertSame(ir, field("loadedConvolverIr").get(m))
    }
}
