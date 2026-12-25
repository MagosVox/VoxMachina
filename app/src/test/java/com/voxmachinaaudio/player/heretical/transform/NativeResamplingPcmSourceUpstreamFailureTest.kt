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

package com.voxmachinaaudio.player.heretical.transform

import com.voxmachinaaudio.player.heretical.native.NativeResamplerBridge
import com.voxmachinaaudio.player.heretical.source.PcmFloatSource
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements

/** The native resampler at its edge, for 48 to 96 kHz: every frame twice. */
@Implements(NativeResamplerBridge::class)
internal class DoublingNativeKernel {
    companion object {
        @JvmStatic @Implementation
        fun nativeCreate(sourceRate: Int, targetRate: Int, channelCount: Int, mode: Int): Long = 1L

        @JvmStatic @Implementation
        fun nativeDescribe(sourceRate: Int, targetRate: Int, mode: Int, channels: Int): DoubleArray? = null

        @JvmStatic @Implementation
        fun nativeProcess(handle: Long, input: FloatArray, inputFrames: Int, output: FloatArray, maxOutputFrames: Int): Int {
            for (i in 0 until inputFrames) {
                for (copy in 0..1) {
                    output[(i * 2 + copy) * 2] = input[i * 2]
                    output[(i * 2 + copy) * 2 + 1] = input[i * 2 + 1]
                }
            }
            return inputFrames * 2
        }

        @JvmStatic @Implementation
        fun nativeFlush(handle: Long, output: FloatArray, maxOutputFrames: Int): Int = 0

        @JvmStatic @Implementation
        fun nativeReset(handle: Long) {}

        @JvmStatic @Implementation
        fun nativeDestroy(handle: Long) {}

        @JvmStatic @Implementation
        fun nativeDroppedFrames(handle: Long): Long = 0L
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [34],
    instrumentedPackages = ["com.voxmachinaaudio.player.heretical.native"],
    shadows = [DoublingNativeKernel::class],
)
class NativeResamplingPcmSourceUpstreamFailureTest {

    /** Gives [frames] counted frames, then throws [failure] on every read until it is cleared. */
    private class Failing(private var frames: Int) : PcmFloatSource {
        var failure: IOException? = IOException("cut")
        private var at = 0
        override val sampleRateHz = 48_000
        override val channelCount = 2
        override val sourceBitDepth = 16
        override val isExhausted = false
        override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int {
            if (frames == 0) failure?.let { throw it }
            val n = if (frames > 0) minOf(frames, requestedFrames) else requestedFrames
            for (i in 0 until n) { target[i * 2] = (at + i).toFloat(); target[i * 2 + 1] = (at + i).toFloat() }
            at += n
            frames = (frames - n).coerceAtLeast(0)
            return n
        }
        override fun close() {}
    }

    private fun source(up: PcmFloatSource) = NativeResamplingPcmSource(up, ResamplePlan(48_000, 96_000))

    private fun thrownBy(source: PcmFloatSource, buffer: FloatArray): IOException? =
        try {
            source.readInterleaved(buffer, buffer.size / 2)
            null
        } catch (e: IOException) {
            e
        }

    /**
     * TA1: 1024 frames arrive and the next upstream read throws inside one call: the call returns the 2048 frames made, and
     *   the next call throws that failure.
     * TA2: the last moment received before a lost connection is heard at a converted rate too.
     * TA3: local contract: frames already produced are not discarded by a failure behind them.
     * Breaks caught: the produced frames lost with the exception, or the failure swallowed.
     */
    @Test
    fun `frames already produced are returned and the next call throws`() {
        val up = Failing(1024)
        val s = source(up)
        val buffer = FloatArray(8192 * 2)
        assertEquals(2048, s.readInterleaved(buffer, 8192))
        for (i in 0 until 2048) assertEquals("frame $i", (i / 2).toFloat(), buffer[i * 2], 0f)
        assertSame(up.failure, thrownBy(s, buffer))
    }

    /**
     * TA1: with nothing produced in the call the failure comes out at once.
     * TA2: a failure is never turned into silence.
     * TA3: local contract: only produced frames defer a failure.
     * Breaks caught: a zero read in place of the failure.
     */
    @Test
    fun `a failure before any frame is thrown at once`() {
        val up = Failing(0)
        assertSame(up.failure, thrownBy(source(up), FloatArray(1024 * 2)))
    }

    /**
     * TA1: after the partial read a reset for a seek, with the upstream good again, reads without the old failure.
     * TA2: seeking after a dropped connection does not replay its error.
     * TA3: local contract: a seek clears a held failure.
     * Breaks caught: the held failure thrown after a seek.
     */
    @Test
    fun `a seek drops a failure that is waiting`() {
        val up = Failing(1024)
        val s = source(up)
        val buffer = FloatArray(8192 * 2)
        s.readInterleaved(buffer, 8192)
        up.failure = null
        s.resetForSeek()
        assertTrue(s.readInterleaved(buffer, 4096) > 0)
    }
}
