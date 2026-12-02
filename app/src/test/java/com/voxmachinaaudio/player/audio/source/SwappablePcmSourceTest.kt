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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean

class SwappablePcmSourceTest {

    private class FakeSource(
        override val sampleRateHz: Int = 48000,
        override val channelCount: Int = 2,
        override val sourceBitDepth: Int = 24,
        private val framesPerRead: Int = 10,
        private var exhaustedAfter: Int = Int.MAX_VALUE,
    ) : PcmFloatSource {
        var closed = false
            private set
        private var totalFramesRead = 0

        override val isExhausted: Boolean
            get() = totalFramesRead >= exhaustedAfter

        override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int {
            if (isExhausted) return 0
            val frames = minOf(requestedFrames, framesPerRead)
            // Fill with identifiable pattern: sampleRateHz as float
            for (i in 0 until frames * channelCount) {
                target[i] = sampleRateHz.toFloat()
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
        val source = FakeSource()
        val swappable = SwappablePcmSource(source)
        val buf = FloatArray(20)
        val frames = swappable.readInterleaved(buf, 10)
        assertEquals(10, frames)
        assertEquals(48000f, buf[0])
    }

    @Test
    fun `properties delegate to current source`() {
        val source = FakeSource(sampleRateHz = 48000, channelCount = 2, sourceBitDepth = 24)
        val swappable = SwappablePcmSource(source)
        assertEquals(48000, swappable.sampleRateHz)
        assertEquals(2, swappable.channelCount)
        assertEquals(24, swappable.sourceBitDepth)
    }

    @Test
    fun `isExhausted delegates to current source`() {
        val source = FakeSource(exhaustedAfter = 0)
        val swappable = SwappablePcmSource(source)
        assertTrue(swappable.isExhausted)
    }

    // ---- Swap ----

    @Test
    fun `swap replaces read target`() {
        val first = FakeSource(sampleRateHz = 48000)
        val second = FakeSource(sampleRateHz = 96000)
        val swappable = SwappablePcmSource(first)

        swappable.swapSource(second)

        val buf = FloatArray(20)
        swappable.readInterleaved(buf, 10)
        assertEquals(96000f, buf[0])
    }

    @Test
    fun `swap closes old source`() {
        val first = FakeSource()
        val second = FakeSource()
        val swappable = SwappablePcmSource(first)

        swappable.swapSource(second)

        assertTrue("Old source should be closed", first.closed)
        assertFalse("New source should not be closed", second.closed)
    }

    @Test
    fun `isExhausted reflects current source after swap`() {
        val exhausted = FakeSource(exhaustedAfter = 0)
        val fresh = FakeSource(exhaustedAfter = 100)
        val swappable = SwappablePcmSource(exhausted)
        assertTrue(swappable.isExhausted)

        swappable.swapSource(fresh)
        assertFalse(swappable.isExhausted)
    }

    @Test
    fun `close closes current source`() {
        val source = FakeSource()
        val swappable = SwappablePcmSource(source)
        swappable.close()
        assertTrue(source.closed)
    }

    @Test
    fun `multiple swaps chain correctly`() {
        val a = FakeSource(sampleRateHz = 44100)
        val b = FakeSource(sampleRateHz = 48000)
        val c = FakeSource(sampleRateHz = 96000)
        val swappable = SwappablePcmSource(a)

        swappable.swapSource(b)
        assertTrue(a.closed)
        assertFalse(b.closed)

        swappable.swapSource(c)
        assertTrue(b.closed)
        assertFalse(c.closed)

        assertEquals(96000, swappable.sampleRateHz)
    }

    // ---- Thread safety ----

    @Test
    fun `concurrent read and swap does not crash`() {
        val initial = FakeSource()
        val swappable = SwappablePcmSource(initial)
        val running = AtomicBoolean(true)
        val errors = AtomicBoolean(false)
        val started = CountDownLatch(1)

        // Reader thread — simulates pacing loop
        val reader = Thread {
            started.countDown()
            val buf = FloatArray(20)
            while (running.get()) {
                try {
                    swappable.readInterleaved(buf, 10)
                } catch (e: Exception) {
                    errors.set(true)
                    break
                }
            }
        }
        reader.start()
        started.await()

        // Swap 100 times from main thread
        for (i in 0 until 100) {
            swappable.swapSource(FakeSource())
        }

        running.set(false)
        reader.join(1000)
        assertFalse("No exceptions during concurrent read/swap", errors.get())
    }

    // ---- Drain-swap + read interaction ----

    @Test
    fun `drain-swap auto-commits when current source exhausts`() {
        // Simulates gapless: source A has 5 frames, source B has 10 frames.
        // After A exhausts, drain-swap commits and reads flow from B.
        val sourceA = FakeSource(sampleRateHz = 44100, framesPerRead = 5, exhaustedAfter = 5)
        val sourceB = FakeSource(sampleRateHz = 96000, framesPerRead = 10, exhaustedAfter = 10)
        val swappable = SwappablePcmSource(sourceA)

        var commitFired = false
        swappable.onSwapCommitted = { _ -> commitFired = true }
        swappable.prepareSwap(sourceB, 10, 0L, { 0L })

        val buf = FloatArray(20)

        // Read A's 5 frames
        val readA = swappable.readInterleaved(buf, 10)
        assertEquals(5, readA)
        assertEquals(44100f, buf[0])

        // Next read: A exhausted → auto-commit → reads from B
        val readB = swappable.readInterleaved(buf, 10)
        assertEquals(10, readB)
        assertEquals(96000f, buf[0])
        assertTrue("Swap committed callback should have fired", commitFired)
    }

    @Test
    fun `isExhausted suppressed while pending swap exists`() {
        val sourceA = FakeSource(exhaustedAfter = 0)  // immediately exhausted
        val sourceB = FakeSource(exhaustedAfter = 100)
        val swappable = SwappablePcmSource(sourceA)

        // A is exhausted but pending swap exists → not exhausted
        swappable.prepareSwap(sourceB, 100, 0L, { 0L })
        assertFalse("Should not be exhausted while pending swap exists",
            swappable.isExhausted)
    }

    // ---- Fold 2: the channel-count guard (every policy) ----

    /**
     * TA1 (what tested): A stereo swappable is offered (a) a 6-channel target and (b) a 1-channel target via `prepareSwap`:
     *   asserts `admitsSwapTarget` false and `prepareSwap` returns false, nothing is pending, the target is NOT closed (the
     *   caller owns it for its cold-start path), and the live source keeps playing; then (c) a stereo target of a DIFFERENT
     *   sample rate: admitted and staged, and committing at the live source's exhaustion installs it (rates legitimately
     *   differ, the session resampler reconfigures); and (d) an equal-shape target stages as before.
     * TA2 (user-observable): A gapless change whose channel count differs can never be installed as the wrong number of
     *   channels (no garbled audio); the track change then takes the cold start. Same-shape gapless changes, including a
     *   sample-rate change, still play gaplessly.
     * TA3 (semantics): fold 2 belt-and-braces guard, every policy; the class invariant "swap target has identical
     *   channelCount" is enforced here; queue.TR6 drain-swap unchanged for equal shapes.
     */
    @Test
    fun `prepareSwap refuses a channel-count mismatch untouched and admits other rates`() {
        val swappable = SwappablePcmSource(FakeSource(channelCount = 2, exhaustedAfter = 10))
        for (ch in listOf(6, 1)) {
            val target = FakeSource(channelCount = ch)
            assertFalse("$ch ch is not admitted", swappable.admitsSwapTarget(target))
            assertFalse("$ch ch is refused", swappable.prepareSwap(target, 100L, 0L, { 0L }))
            assertFalse("$ch ch: nothing pending", swappable.hasPendingSwap)
            assertFalse("$ch ch: the refused target is left open for the caller", target.closed)
            assertEquals(2, swappable.channelCount)
        }
        val buf = FloatArray(40)
        assertEquals("the live source still plays", 10, swappable.readInterleaved(buf, 10))

        val otherRate = FakeSource(sampleRateHz = 96000, channelCount = 2)
        assertTrue(swappable.admitsSwapTarget(otherRate))
        assertTrue(swappable.prepareSwap(otherRate, 100L, 0L, { 0L }))
        assertTrue(swappable.hasPendingSwap)
        assertEquals("the commit installs the other-rate target", 10, swappable.readInterleaved(buf, 10))
        assertEquals(96000, swappable.sampleRateHz)
        assertEquals(96000f, buf[0])

        val equal = FakeSource(sampleRateHz = 96000, channelCount = 2)
        assertTrue(swappable.prepareSwap(equal, 100L, 0L, { 0L }))
        assertTrue(swappable.hasPendingSwap)
    }

    // ---- Fold 4 (T21): the T14 installer carries the same floor ----

    /**
     * TA1 (what tested): A stereo swappable with a pending drain-swap staged is offered, through `swapSource` (the T14
     *   immediate-cut installer), (a) a 6-channel and (b) a 1-channel target: asserts `swapSource` returns false, the live
     *   source is NOT closed and keeps playing (channelCount still 2), the refused target is NOT closed (the caller owns it
     *   for its cold start), and the staged pending swap is untouched (still pending, nothing cancelled); then (c) a stereo
     *   target of a different sample rate: returns true, the old source is closed, and the next read is the new source's.
     * TA2 (user-observable): a tap on another track under Wide whose channel shape differs from the playing session can
     *   never be installed as the wrong number of channels (no garbled or half-speed audio); the player takes the cold
     *   start instead, while a same-shape tap, including a rate change, still cuts transport-continuously.
     * TA3 (semantics): fold 4 item 5 (the `admitsSwapTarget` floor on `swapSource` as on `prepareSwap`); queue.T14
     *   immediate cut unchanged for equal shapes; the class invariant "swap target has identical channelCount".
     */
    @Test
    fun `T21 swapSource refuses a channel-count mismatch untouched and installs an equal shape`() {
        val live = FakeSource(channelCount = 2)
        val swappable = SwappablePcmSource(live)
        val staged = FakeSource(channelCount = 2, sampleRateHz = 44100)
        assertTrue(swappable.prepareSwap(staged, 100L, 0L, { 0L }))
        for (ch in listOf(6, 1)) {
            val target = FakeSource(channelCount = ch)
            assertFalse("$ch ch is refused", swappable.swapSource(target))
            assertFalse("$ch ch: the refused target is left open for the caller", target.closed)
            assertFalse("$ch ch: the live source is not closed", live.closed)
            assertTrue("$ch ch: the staged swap is untouched", swappable.hasPendingSwap)
            assertFalse("$ch ch: the staged source is not closed", staged.closed)
            assertEquals(2, swappable.channelCount)
        }
        val buf = FloatArray(40)
        assertEquals(10, swappable.readInterleaved(buf, 10))
        assertEquals("the live source still plays", 48000f, buf[0])

        val other = FakeSource(sampleRateHz = 96000, channelCount = 2)
        assertTrue(swappable.swapSource(other))
        assertTrue("the old source is closed on install", live.closed)
        assertFalse("the install cancelled the staged swap", swappable.hasPendingSwap)
        assertEquals(10, swappable.readInterleaved(buf, 10))
        assertEquals(96000f, buf[0])
    }
}
