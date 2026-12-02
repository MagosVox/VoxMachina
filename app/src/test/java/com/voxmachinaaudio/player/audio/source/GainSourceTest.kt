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

import com.voxmachinaaudio.player.audio.PcmFloatSource
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GainSourceTest {

    /** Fake source that fills target with a fixed value. */
    private class ConstantSource(
        override val sampleRateHz: Int = 48000,
        override val channelCount: Int = 2,
        override val sourceBitDepth: Int = 24,
        private val value: Float = 0.5f,
        private var exhausted: Boolean = false,
    ) : PcmFloatSource {
        override val isExhausted get() = exhausted
        var closed = false

        override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int {
            val samples = requestedFrames * channelCount
            for (i in 0 until samples) target[i] = value
            return requestedFrames
        }

        override fun close() { closed = true }

        fun setExhausted() { exhausted = true }
    }

    @Test
    fun `gain 1_0 -- passthrough`() {
        val upstream = ConstantSource(value = 0.5f)
        val gain = GainSource(upstream, gain = 1.0f)

        val target = FloatArray(4)
        val frames = gain.readInterleaved(target, 2)

        assertEquals(2, frames)
        assertArrayEquals(floatArrayOf(0.5f, 0.5f, 0.5f, 0.5f), target, 0.0001f)
    }

    @Test
    fun `gain 0_25 -- samples multiplied`() {
        val upstream = ConstantSource(value = 1.0f)
        val gain = GainSource(upstream, gain = 0.25f)

        val target = FloatArray(4)
        gain.readInterleaved(target, 2)

        assertArrayEquals(floatArrayOf(0.25f, 0.25f, 0.25f, 0.25f), target, 0.0001f)
    }

    @Test
    fun `gain 0_0 -- silence`() {
        val upstream = ConstantSource(value = 0.8f)
        val gain = GainSource(upstream, gain = 0.0f)

        val target = FloatArray(4)
        gain.readInterleaved(target, 2)

        assertArrayEquals(floatArrayOf(0.0f, 0.0f, 0.0f, 0.0f), target, 0.0001f)
    }

    @Test
    fun `gain change visible at next read`() {
        val upstream = ConstantSource(value = 1.0f)
        val gain = GainSource(upstream, gain = 1.0f)

        val target = FloatArray(4)
        gain.readInterleaved(target, 2)
        assertArrayEquals(floatArrayOf(1.0f, 1.0f, 1.0f, 1.0f), target, 0.0001f)

        // Change gain
        gain.setGain(0.5f)

        gain.readInterleaved(target, 2)
        assertArrayEquals(floatArrayOf(0.5f, 0.5f, 0.5f, 0.5f), target, 0.0001f)
    }

    @Test
    fun `delegates sampleRateHz channelCount sourceBitDepth isExhausted close`() {
        val upstream = ConstantSource(
            sampleRateHz = 44100,
            channelCount = 1,
            sourceBitDepth = 16,
        )
        val gain = GainSource(upstream)

        assertEquals(44100, gain.sampleRateHz)
        assertEquals(1, gain.channelCount)
        assertEquals(16, gain.sourceBitDepth)
        assertFalse(gain.isExhausted)

        upstream.setExhausted()
        assertTrue(gain.isExhausted)

        gain.close()
        assertTrue(upstream.closed)
    }
}
