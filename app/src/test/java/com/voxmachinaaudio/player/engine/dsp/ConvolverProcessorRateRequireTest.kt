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
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Rite of the Stated Room G3, cure C7 / T5 (architect P2-3): the kernel's rate is the processor's rate BY CONSTRUCTION.
 * `require(ir.finalRateHz == sampleRateHz)` in the [ConvolverProcessor] constructor and in `prepareFlip`, with a message naming both rates.
 * The committed peak Hz is the native fraction times the PROCESSOR's rate, so a kernel of another rate would state a frequency at the wrong rate; the require makes that unreachable.
 */
class ConvolverProcessorRateRequireTest {

    private class CountingOps : ConvolverNativeOps {
        var creates = 0
        override fun create(sampleRateHz: Int, channelCount: Int, blockSize: Int, irData: FloatArray, irTaps: Int, irChannels: Int): Long = (++creates).toLong()
        override fun destroy(handle: Long) {}
        override fun process(handle: Long, buffer: FloatArray, frames: Int) {}
        override fun reset(handle: Long) {}
        override fun partitionCount(handle: Long) = 1
        override fun peakIrGainDb(handle: Long) = 0f
        override fun warmFromHistory(handle: Long, interleaved: FloatArray, frames: Int, maxUnits: Int) = 0
    }

    /** A 64-tap mono IR stored at [rateHz]. */
    private fun ir(rateHz: Int, name: String = "r$rateHz") = ConvolverIr(
        samples = FloatArray(64) { if (it == 0) 1f else 0f }, taps = 64, channels = 1, originalRateHz = rateHz, finalRateHz = rateHz,
        peakGainDb = 0f, displayName = name, sourceUri = null, rawSamples = FloatArray(64),
    )

    private fun digits(message: String?) = (message ?: "").replace(",", "").replace("_", "").replace(" ", "")

    // TA1: A processor built at 48,000 Hz over an IR stored at 44,100 Hz throws IllegalArgumentException whose message names both rates (44100 and 48000, grouping stripped for the comparison), and creates NO native handle (the require
    //   runs before the native create, so a refused kernel leaks nothing: creates == 0). A processor over an IR at 48,000 Hz is built (creates == 1) and states finalRate 48,000. A 44,100 Hz processor over a 44,100 Hz IR builds too (the require
    //   is equality, not a fixed rate).
    // TA2: a room whose kernel was fitted for another rate can never be heard, so the card can never state a frequency at the wrong rate.
    // TA3: cure C7. Mutation: the require deleted from the constructor -> the build succeeds -> fail("...") fires; the require after the native create -> creates == 1 -> the no-handle pin fails; a one-sided message -> a rate pin fails.
    @Test
    fun `a processor refuses a kernel of another rate at construction`() {
        val ops = CountingOps()
        try {
            ConvolverProcessor(48_000, 2, 1024, ir(44_100), ops)
            fail("a 44,100 Hz kernel on a 48,000 Hz processor must be refused")
        } catch (e: IllegalArgumentException) {
            val m = digits(e.message)
            assertTrue(e.message, m.contains("44100") && m.contains("48000"))
        }
        assertEquals("a refused kernel creates no native handle", 0, ops.creates)

        val ok = ConvolverProcessor(48_000, 2, 1024, ir(48_000), ops)
        assertEquals(1, ops.creates)
        assertEquals(48_000, ok.committedIrFacts.finalRateHz)
        val ok44 = ConvolverProcessor(44_100, 2, 1024, ir(44_100), ops)
        assertEquals(44_100, ok44.committedIrFacts.finalRateHz)
        ok.destroy(); ok44.destroy()
    }

    // TA1: prepareFlip on a 48,000 Hz processor with an IR stored at 96,000 Hz throws IllegalArgumentException naming both rates (96000 and 48000), builds NO incoming native state (creates unchanged at 1) and leaves the committed facts untouched
    //   (name "r48000", final rate 48,000). A flip with a 48,000 Hz IR still prepares and commits (name "next", then taps 64).
    // TA2: the same guarantee for a live IR swap: the kernel that flips in is always at the room's playing rate.
    // TA3: cure C7. Mutation: the require missing from prepareFlip -> a 96 kHz kernel is prepared (and would state its peak at the wrong rate) -> fail fires; the require placed after the incoming create -> creates == 2 -> the pin fails.
    @Test
    fun `a flip refuses a kernel of another rate and leaves the room as it was`() {
        val ops = CountingOps()
        val proc = ConvolverProcessor(48_000, 2, 1024, ir(48_000), ops)
        assertEquals(1, ops.creates)
        try {
            proc.prepareFlip(ir(96_000))
            fail("a 96,000 Hz kernel flipped into a 48,000 Hz processor must be refused")
        } catch (e: IllegalArgumentException) {
            val m = digits(e.message)
            assertTrue(e.message, m.contains("96000") && m.contains("48000"))
        }
        assertEquals("a refused flip builds no incoming state", 1, ops.creates)
        assertEquals("r48000", proc.committedIrFacts.displayName)
        assertEquals(48_000, proc.committedIrFacts.finalRateHz)

        val prepared = proc.prepareFlip(ir(48_000, "next"))
        assertNotNull(prepared)
        assertTrue(proc.commitFlip(prepared!!))
        assertEquals("next", proc.committedIrFacts.displayName)
        proc.destroy()
    }
}
