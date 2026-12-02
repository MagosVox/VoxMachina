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
import org.junit.Test

/**
 * Rite of the Native Measure, lock §2.6 and §3 I5 (JVM): [NativeLoudnessScanMeter] over a [FakeLoudnessScanMeterNative].
 * [NativeLoudnessScanMeter.createOrNull] builds nothing at or below 6000 Hz or when the library did not load (and then
 * asks nothing more of it); [NativeLoudnessScanMeter.close] destroys once however often it is called; a closed meter
 * refuses every further call.
 */
class NativeMeasureBridgeTest {

    @Test
    fun `createOrNull builds nothing at or below 6000 Hz or unloaded`() {
        for (fs in intArrayOf(5_512, 6_000)) {
            val fake = FakeLoudnessScanMeterNative(fs)
            assertNull("$fs Hz", NativeLoudnessScanMeter.createOrNull(fake, LoudnessAccumulator(2, fs, measureLowBand = true), fs, fs * 80 / 1000))
            assertEquals("$fs Hz: nothing created", 0, fake.createCount)
        }
        val unloaded = FakeLoudnessScanMeterNative(44_100, loaded = false)
        assertNull(NativeLoudnessScanMeter.createOrNull(unloaded, LoudnessAccumulator(2, 44_100, measureLowBand = true), 44_100, 3_528))
        assertEquals(1, unloaded.isLoadedCalls)
        assertEquals(0, unloaded.createCount)
    }

    @Test
    fun `close destroys once however often it is called, and a closed meter refuses every call`() {
        val fs = 44_100
        val fake = FakeLoudnessScanMeterNative(fs)
        val meter = checkNotNull(NativeLoudnessScanMeter.createOrNull(fake, LoudnessAccumulator(2, fs, measureLowBand = true), fs, 3_528)) {
            "a native meter is built above 6000 Hz with the library loaded"
        }
        meter.accumulate(FloatArray(3_528 * 2) { 0.1f }, 3_528)
        meter.close()
        meter.close()
        assertEquals(1, fake.destroyCount)
        assertEquals(0, fake.liveCount)
        assertRefused { meter.accumulate(FloatArray(2), 1) }
        assertRefused { meter.finish() }
        assertEquals("no call reached the fake after close", 1, fake.processCalls)
    }

    private fun assertRefused(block: () -> Unit) {
        val refused = try { block(); false } catch (e: IllegalStateException) { true }
        if (!refused) throw AssertionError("a closed native meter accepted a call")
    }
}
