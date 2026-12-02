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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean

class SwappableByteSourceTest {

    private class FakeByteSource(
        override val sampleRateHz: Int = 48000,
        override val channelCount: Int = 2,
        override val bitDepth: Int = 24,
        override val bytesPerSample: Int = 3,
        private val framesPerRead: Int = 10,
        private var exhaustedAfter: Int = Int.MAX_VALUE,
    ) : PcmByteSource {
        var closed = false
            private set
        private var totalFramesRead = 0

        override val isExhausted: Boolean
            get() = totalFramesRead >= exhaustedAfter

        override fun readBytes(target: ByteArray, requestedFrames: Int): Int {
            if (isExhausted) return 0
            val frames = minOf(requestedFrames, framesPerRead)
            // Fill with identifiable pattern: sampleRateHz low byte
            val marker = (sampleRateHz and 0xFF).toByte()
            for (i in 0 until frames * channelCount * bytesPerSample) {
                target[i] = marker
            }
            totalFramesRead += frames
            return frames
        }

        override fun close() {
            closed = true
        }
    }

    // ---- Delegation ----

    @Test
    fun `read delegates to initial source`() {
        val source = FakeByteSource()
        val swappable = SwappableByteSource(source)
        val buf = ByteArray(200)
        val frames = swappable.readBytes(buf, 10)
        assertEquals(10, frames)
    }

    @Test
    fun `properties delegate to current source`() {
        val source = FakeByteSource(sampleRateHz = 96000, channelCount = 2, bitDepth = 32, bytesPerSample = 4)
        val swappable = SwappableByteSource(source)
        assertEquals(96000, swappable.sampleRateHz)
        assertEquals(2, swappable.channelCount)
        assertEquals(32, swappable.bitDepth)
        assertEquals(4, swappable.bytesPerSample)
    }

    @Test
    fun `isExhausted delegates to current source`() {
        val source = FakeByteSource(exhaustedAfter = 0)
        val swappable = SwappableByteSource(source)
        // No pending swap → exhausted
        assertTrue(swappable.isExhausted)
    }

    // ---- Drain-swap ----

    @Test
    fun `drain-swap auto-commits when current source exhausts`() {
        val sourceA = FakeByteSource(sampleRateHz = 44100, framesPerRead = 5, exhaustedAfter = 5)
        val sourceB = FakeByteSource(sampleRateHz = 96000, framesPerRead = 10, exhaustedAfter = 10)
        val swappable = SwappableByteSource(sourceA)

        var commitFired = false
        var committedDuration = 0L
        swappable.onSwapCommitted = { duration ->
            commitFired = true
            committedDuration = duration
        }
        swappable.prepareSwap(sourceB, 500L, 0L, { 0L })

        val buf = ByteArray(200)

        // Read A's 5 frames
        val readA = swappable.readBytes(buf, 10)
        assertEquals(5, readA)

        // Next read: A exhausted → auto-commit → reads from B
        val readB = swappable.readBytes(buf, 10)
        assertEquals(10, readB)
        assertTrue("Swap committed callback should have fired", commitFired)
        assertEquals(500L, committedDuration)
        assertTrue("Old source should be closed", sourceA.closed)
    }

    @Test
    fun `isExhausted suppressed while pending swap exists`() {
        val sourceA = FakeByteSource(exhaustedAfter = 0)
        val sourceB = FakeByteSource(exhaustedAfter = 100)
        val swappable = SwappableByteSource(sourceA)

        swappable.prepareSwap(sourceB, 100, 0L, { 0L })
        assertFalse("Should not be exhausted while pending swap exists",
            swappable.isExhausted)
    }

    @Test
    fun `cancelPendingSwap closes pending source`() {
        val sourceA = FakeByteSource()
        val sourceB = FakeByteSource()
        val swappable = SwappableByteSource(sourceA)

        swappable.prepareSwap(sourceB, 100, 0L, { 0L })
        assertTrue(swappable.hasPendingSwap)

        swappable.cancelPendingSwap()
        assertFalse(swappable.hasPendingSwap)
        assertTrue("Cancelled pending source should be closed", sourceB.closed)
        assertFalse("Current source should still be open", sourceA.closed)
    }

    @Test
    fun `prepareSwap replaces existing pending — PS1 single slot`() {
        val sourceA = FakeByteSource()
        val sourceB = FakeByteSource()
        val sourceC = FakeByteSource()
        val swappable = SwappableByteSource(sourceA)

        swappable.prepareSwap(sourceB, 100, 0L, { 0L })
        swappable.prepareSwap(sourceC, 200, 0L, { 0L })

        assertTrue("First pending should be closed (PS1)", sourceB.closed)
        assertFalse("Second pending should be alive", sourceC.closed)
        assertTrue(swappable.hasPendingSwap)
    }

    @Test
    fun `close cancels pending and closes current`() {
        val sourceA = FakeByteSource()
        val sourceB = FakeByteSource()
        val swappable = SwappableByteSource(sourceA)

        swappable.prepareSwap(sourceB, 100, 0L, { 0L })
        swappable.close()

        assertTrue("Current should be closed", sourceA.closed)
        assertTrue("Pending should be closed", sourceB.closed)
    }

    // ---- Thread safety ----

    @Test
    fun `concurrent read and prepareSwap does not crash`() {
        val initial = FakeByteSource()
        val swappable = SwappableByteSource(initial)
        val running = AtomicBoolean(true)
        val errors = AtomicBoolean(false)
        val started = CountDownLatch(1)

        val reader = Thread {
            started.countDown()
            val buf = ByteArray(200)
            while (running.get()) {
                try {
                    swappable.readBytes(buf, 10)
                } catch (e: Exception) {
                    errors.set(true)
                    break
                }
            }
        }
        reader.start()
        started.await()

        for (i in 0 until 100) {
            swappable.prepareSwap(FakeByteSource(), 100, 0L, { 0L })
        }

        running.set(false)
        reader.join(1000)
        assertFalse("No exceptions during concurrent read/swap", errors.get())
    }
}
