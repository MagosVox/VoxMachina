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

package com.voxmachinaaudio.player.audio.source

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BufferedPcmFloatSourceTest {

    private fun makeSource(capacityFrames: Int = 1024, channelCount: Int = 2): BufferedPcmFloatSource {
        val buffer = PcmFloatBuffer(channelCount = channelCount, capacityFrames = capacityFrames)
        val format = SourceFormat(
            sampleRateHz = 48000,
            channelCount = channelCount,
            sourceBitDepth = 16,
        )
        return BufferedPcmFloatSource(format, buffer)
    }

    // =====================================================================
    // isExhausted contract
    // =====================================================================

    @Test
    fun `isExhausted is false when buffer empty and no EOS`() {
        val source = makeSource()
        // Buffer is empty, no EOS signalled — starvation, not exhaustion
        assertFalse(source.isExhausted)
    }

    @Test
    fun `isExhausted is false when buffer has data and EOS signalled`() {
        val source = makeSource()
        // Write some data
        val data = FloatArray(4) { it.toFloat() } // 2 frames × 2 channels
        source.buffer.write(data, 0, 2)
        source.buffer.signalEndOfStream()
        // Buffer has data remaining — not exhausted yet
        assertFalse(source.isExhausted)
    }

    @Test
    fun `isExhausted is true when buffer drained and EOS signalled`() {
        val source = makeSource()
        // Write data, signal EOS, drain
        val data = FloatArray(4) { it.toFloat() }
        source.buffer.write(data, 0, 2)
        source.buffer.signalEndOfStream()

        val out = FloatArray(4)
        source.readInterleaved(out, 2) // drain all
        assertTrue(source.isExhausted)
    }

    @Test
    fun `isExhausted is true when no data written and EOS signalled`() {
        val source = makeSource()
        source.buffer.signalEndOfStream()
        assertTrue(source.isExhausted)
    }

    // =====================================================================
    // Starvation-then-data lifecycle
    // =====================================================================

    @Test
    fun `starvation then data then EOS lifecycle`() {
        val source = makeSource()
        val out = FloatArray(20)

        // Phase 1: Empty buffer, no EOS → starvation (0 frames, not exhausted)
        val phase1 = source.readInterleaved(out, 10)
        assertEquals("Starvation should return 0 frames", 0, phase1)
        assertFalse("Should not be exhausted during starvation", source.isExhausted)

        // Phase 2: Producer writes 5 frames
        val data = FloatArray(10) { (it + 1).toFloat() }
        source.buffer.write(data, 0, 5)

        val phase2 = source.readInterleaved(out, 10)
        assertEquals("Should read available 5 frames", 5, phase2)
        assertFalse("Still not exhausted — no EOS", source.isExhausted)

        // Phase 3: Producer signals EOS, buffer empty → true exhaustion
        source.buffer.signalEndOfStream()
        val phase3 = source.readInterleaved(out, 10)
        assertEquals("Should return 0 at EOS", 0, phase3)
        assertTrue("Should be exhausted after drain + EOS", source.isExhausted)
    }

    @Test
    fun `isExhausted is true when buffer closed without EOS`() {
        val source = makeSource()
        // Simulates decoder failure: producer calls close() without signalEndOfStream()
        source.buffer.close()
        // close() zeroes bufferedSamples, so availableFrames == 0 and isClosed == true
        assertTrue("Should be exhausted when buffer closed", source.isExhausted)
    }

    @Test
    fun `isExhausted is true when EOS signalled then buffer closed`() {
        val source = makeSource()
        // Simulates the fixed path: signalEndOfStream() then close()
        source.buffer.signalEndOfStream()
        source.buffer.close()
        assertTrue("Should be exhausted with both EOS and closed", source.isExhausted)
    }

    @Test
    fun `multiple starvation events before data arrives`() {
        val source = makeSource()
        val out = FloatArray(20)

        // Multiple empty reads — all should return 0 without exhaustion
        repeat(10) { i ->
            val frames = source.readInterleaved(out, 10)
            assertEquals("Read $i should return 0", 0, frames)
            assertFalse("Read $i should not indicate exhaustion", source.isExhausted)
        }

        // Data arrives
        val data = FloatArray(4) { 1.0f }
        source.buffer.write(data, 0, 2)
        val frames = source.readInterleaved(out, 10)
        assertEquals("Should read 2 frames after starvation", 2, frames)
    }
}
