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
import com.voxmachinaaudio.player.audio.dsd.DsdByteReader
import com.voxmachinaaudio.player.audio.dsd.DsdRate
import com.voxmachinaaudio.player.audio.dsd.SwappableDsdByteSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Rite of the Swift Crossing — Preventive generation guard tests.
 *
 * Covers the §TR6(a) preventive guard path inside [SwappablePcmSource],
 * [SwappableByteSource], and [SwappableDsdByteSource]:
 * - Fresh generation → commit proceeds normally.
 * - Stale generation → pending source closed, no physical swap, [onStaleGenDiscard] fires.
 * - [cancelPendingSwap] clears all gen-tuple fields including [onStaleGenDiscard].
 * - [onStaleGenDiscard] fires OUTSIDE [pendingLock] (re-entry safety).
 *
 * Tests are structured with shared helpers to avoid three-file duplication.
 */
class StaleGenDiscardTest {

    // ─── Fake sources ─────────────────────────────────────────────────────────

    private class FakePcmSource(
        override val sampleRateHz: Int = 48000,
        override val channelCount: Int = 2,
        override val sourceBitDepth: Int = 24,
        private val exhaustedAfter: Int = Int.MAX_VALUE,
    ) : PcmFloatSource {
        var closed = false
            private set
        private var totalRead = 0

        override val isExhausted: Boolean get() = totalRead >= exhaustedAfter

        override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int {
            if (isExhausted) return 0
            val frames = minOf(requestedFrames, 10)
            target.fill(sampleRateHz.toFloat(), 0, frames * channelCount)
            totalRead += frames
            return frames
        }

        override fun close() { closed = true }
    }

    private class FakeByteSource(
        override val sampleRateHz: Int = 48000,
        override val channelCount: Int = 2,
        override val bitDepth: Int = 24,
        override val bytesPerSample: Int = 3,
        private val exhaustedAfter: Int = Int.MAX_VALUE,
    ) : PcmByteSource {
        var closed = false
            private set
        private var totalRead = 0

        override val isExhausted: Boolean get() = totalRead >= exhaustedAfter

        override fun readBytes(target: ByteArray, requestedFrames: Int): Int {
            if (isExhausted) return 0
            val frames = minOf(requestedFrames, 10)
            totalRead += frames
            return frames
        }

        override fun close() { closed = true }
    }

    private class FakeDsdReader(
        override val channelCount: Int = 2,
        override val dsdRateHz: Long = 2_822_400L,
        override val dsdRate: DsdRate? = DsdRate.DSD64,
        override val isSeekable: Boolean = false,
        private val exhaustedAfter: Int = Int.MAX_VALUE,
    ) : DsdByteReader {
        var closed = false
            private set
        private var totalRead = 0

        override val isExhausted: Boolean get() = totalRead >= exhaustedAfter

        override fun readBytes(output: ByteArray, bytesPerChannel: Int): Int {
            if (isExhausted) return 0
            val bytes = minOf(bytesPerChannel, 32)
            totalRead += bytes
            return bytes
        }

        override fun seekTo(dsdByteOffsetPerChannel: Long): Long = 0L
        override fun close() { closed = true }
    }

    // ─── Helpers that drive drain-swap commit via a read-exhaustion sequence ──

    /**
     * Force [SwappablePcmSource] to attempt [tryCommitPending] by reading
     * from an already-exhausted initial source.
     * Returns the result of the internal tryCommitPending call (via hasPendingSwap
     * state + commit callback fire count — observable externally through side effects).
     */
    private fun driveCommitPcm(swappable: SwappablePcmSource) {
        val buf = FloatArray(20)
        // First read returns 0 on exhausted source → triggers tryCommitPending
        swappable.readInterleaved(buf, 10)
    }

    private fun driveCommitByte(swappable: SwappableByteSource) {
        val buf = ByteArray(200)
        swappable.readBytes(buf, 10)
    }

    private fun driveCommitDsd(swappable: SwappableDsdByteSource) {
        val buf = ByteArray(64)
        swappable.readBytes(buf, 32)
    }

    // ═══════════════════════════════════════════════════════════════════════════
    // SwappablePcmSource — 4 tests
    // ═══════════════════════════════════════════════════════════════════════════

    @Test
    fun `pcm - prepareSwap with fresh gen commits normally - no discard`() {
        val initial = FakePcmSource(exhaustedAfter = 0)
        val swappable = SwappablePcmSource(initial)

        val newSource = FakePcmSource()
        var commitFiredCount = 0
        var discardFired = false
        var capturedDuration = -1L

        val gen = 1L
        swappable.prepareSwap(
            newSource = newSource,
            newDurationFrames = 1000L,
            expectedGeneration = gen,
            generationFn = { gen },         // always returns same value → fresh
            onSwapCommitted = { d -> commitFiredCount++; capturedDuration = d },
            onStaleGenDiscard = { discardFired = true },
        )

        assertTrue("hasPendingSwap before commit", swappable.hasPendingSwap)
        driveCommitPcm(swappable)

        assertEquals("onSwapCommitted fires exactly once", 1, commitFiredCount)
        assertEquals("duration passed to onSwapCommitted", 1000L, capturedDuration)
        assertFalse("onStaleGenDiscard must NOT fire on fresh commit", discardFired)
        assertFalse("hasPendingSwap cleared after commit", swappable.hasPendingSwap)
        // New source is now current: a read returns non-zero
        val buf = FloatArray(20)
        val frames = swappable.readInterleaved(buf, 10)
        assertTrue("Current source is the new source after commit", frames > 0)
    }

    @Test
    fun `pcm - prepareSwap with stale gen discards cleanly - onStaleGenDiscard fires - no physical swap`() {
        val initial = FakePcmSource(exhaustedAfter = 0)
        val swappable = SwappablePcmSource(initial)

        val newSource = FakePcmSource()
        var commitFired = false
        var discardFiredCount = 0

        swappable.prepareSwap(
            newSource = newSource,
            newDurationFrames = 500L,
            expectedGeneration = 1L,
            generationFn = { 5L },          // mismatch → stale
            onSwapCommitted = { commitFired = true },
            onStaleGenDiscard = { discardFiredCount++ },
        )

        driveCommitPcm(swappable)

        assertFalse("onSwapCommitted must NOT fire on stale discard", commitFired)
        assertEquals("onStaleGenDiscard fires exactly once", 1, discardFiredCount)
        assertTrue("new source must be closed on stale discard", newSource.closed)
        assertFalse("hasPendingSwap must be false after stale discard", swappable.hasPendingSwap)
        // Initial source is still current (still exhausted, but not replaced)
        val buf = FloatArray(20)
        val frames = swappable.readInterleaved(buf, 10)
        // After stale discard nothing is pending, reads from exhausted initial
        assertEquals("Current still exhausted initial source — read returns 0", 0, frames)
    }

    @Test
    fun `pcm - cancelPendingSwap clears all pending-slot fields including gen tuple`() {
        val initial = FakePcmSource(exhaustedAfter = 0)
        val swappable = SwappablePcmSource(initial)

        val newSource = FakePcmSource()
        var discardFired = false

        swappable.prepareSwap(
            newSource = newSource,
            newDurationFrames = 300L,
            expectedGeneration = 2L,
            generationFn = { 2L },
            onStaleGenDiscard = { discardFired = true },
        )

        assertTrue("hasPendingSwap before cancel", swappable.hasPendingSwap)
        swappable.cancelPendingSwap()

        assertFalse("hasPendingSwap must be false after cancel", swappable.hasPendingSwap)
        assertTrue("cancelled pending source must be closed", newSource.closed)

        // Drive read — tryCommitPending should be a no-op (nothing staged)
        var commitFired = false
        swappable.onSwapCommitted = { commitFired = true }
        driveCommitPcm(swappable)

        assertFalse("No commit should fire after cancel", commitFired)
        assertFalse("onStaleGenDiscard must NOT fire after cancel (stale check never ran)", discardFired)
    }

    @Test
    fun `pcm - onStaleGenDiscard invoked OUTSIDE pendingLock - no deadlock on re-entry`() {
        val initial = FakePcmSource(exhaustedAfter = 0)
        val swappable = SwappablePcmSource(initial)

        val deadlockDetected = AtomicBoolean(false)
        val callbackReached = AtomicBoolean(false)
        val secondPrepareCompleted = AtomicBoolean(false)

        // The discard callback re-enters the swappable to prepare a new swap.
        // If pendingLock is still held at callback time, this deadlocks.
        swappable.prepareSwap(
            newSource = FakePcmSource(),
            newDurationFrames = 100L,
            expectedGeneration = 1L,
            generationFn = { 99L },         // stale → discard fires
            onStaleGenDiscard = {
                callbackReached.set(true)
                val latch = CountDownLatch(1)
                val t = Thread {
                    try {
                        // Attempt re-entry: prepareSwap acquires pendingLock
                        swappable.prepareSwap(
                            newSource = FakePcmSource(),
                            newDurationFrames = 200L,
                            expectedGeneration = 99L,
                            generationFn = { 99L },
                        )
                        secondPrepareCompleted.set(true)
                    } finally {
                        latch.countDown()
                    }
                }
                t.start()
                val acquired = latch.await(2, TimeUnit.SECONDS)
                if (!acquired) deadlockDetected.set(true)
            },
        )

        driveCommitPcm(swappable)

        assertTrue("onStaleGenDiscard callback was reached", callbackReached.get())
        assertFalse("No deadlock detected (re-entry completed within 2s)", deadlockDetected.get())
        assertTrue("Second prepareSwap inside callback succeeded", secondPrepareCompleted.get())
    }

    // ═══════════════════════════════════════════════════════════════════════════
    // SwappableByteSource — 4 tests
    // ═══════════════════════════════════════════════════════════════════════════

    @Test
    fun `byte - prepareSwap with fresh gen commits normally - no discard`() {
        val initial = FakeByteSource(exhaustedAfter = 0)
        val swappable = SwappableByteSource(initial)

        val newSource = FakeByteSource()
        var commitFiredCount = 0
        var discardFired = false
        var capturedDuration = -1L

        val gen = 3L
        swappable.prepareSwap(
            newSource = newSource,
            newDurationFrames = 2000L,
            expectedGeneration = gen,
            generationFn = { gen },
            onSwapCommitted = { d -> commitFiredCount++; capturedDuration = d },
            onStaleGenDiscard = { discardFired = true },
        )

        assertTrue("hasPendingSwap before commit", swappable.hasPendingSwap)
        driveCommitByte(swappable)

        assertEquals("onSwapCommitted fires exactly once", 1, commitFiredCount)
        assertEquals("duration passed to onSwapCommitted", 2000L, capturedDuration)
        assertFalse("onStaleGenDiscard must NOT fire on fresh commit", discardFired)
        assertFalse("hasPendingSwap cleared after commit", swappable.hasPendingSwap)
    }

    @Test
    fun `byte - prepareSwap with stale gen discards cleanly - onStaleGenDiscard fires - no physical swap`() {
        val initial = FakeByteSource(exhaustedAfter = 0)
        val swappable = SwappableByteSource(initial)

        val newSource = FakeByteSource()
        var commitFired = false
        var discardFiredCount = 0

        swappable.prepareSwap(
            newSource = newSource,
            newDurationFrames = 700L,
            expectedGeneration = 1L,
            generationFn = { 5L },
            onSwapCommitted = { commitFired = true },
            onStaleGenDiscard = { discardFiredCount++ },
        )

        driveCommitByte(swappable)

        assertFalse("onSwapCommitted must NOT fire on stale discard", commitFired)
        assertEquals("onStaleGenDiscard fires exactly once", 1, discardFiredCount)
        assertTrue("new source must be closed on stale discard", newSource.closed)
        assertFalse("hasPendingSwap must be false after stale discard", swappable.hasPendingSwap)
    }

    @Test
    fun `byte - cancelPendingSwap clears all pending-slot fields including gen tuple`() {
        val initial = FakeByteSource(exhaustedAfter = 0)
        val swappable = SwappableByteSource(initial)

        val newSource = FakeByteSource()
        var discardFired = false

        swappable.prepareSwap(
            newSource = newSource,
            newDurationFrames = 400L,
            expectedGeneration = 7L,
            generationFn = { 7L },
            onStaleGenDiscard = { discardFired = true },
        )

        assertTrue("hasPendingSwap before cancel", swappable.hasPendingSwap)
        swappable.cancelPendingSwap()

        assertFalse("hasPendingSwap must be false after cancel", swappable.hasPendingSwap)
        assertTrue("cancelled pending source must be closed", newSource.closed)

        var commitFired = false
        swappable.onSwapCommitted = { commitFired = true }
        driveCommitByte(swappable)

        assertFalse("No commit should fire after cancel", commitFired)
        assertFalse("onStaleGenDiscard must NOT fire after cancel", discardFired)
    }

    @Test
    fun `byte - onStaleGenDiscard invoked OUTSIDE pendingLock - no deadlock on re-entry`() {
        val initial = FakeByteSource(exhaustedAfter = 0)
        val swappable = SwappableByteSource(initial)

        val deadlockDetected = AtomicBoolean(false)
        val callbackReached = AtomicBoolean(false)
        val secondPrepareCompleted = AtomicBoolean(false)

        swappable.prepareSwap(
            newSource = FakeByteSource(),
            newDurationFrames = 100L,
            expectedGeneration = 1L,
            generationFn = { 99L },
            onStaleGenDiscard = {
                callbackReached.set(true)
                val latch = CountDownLatch(1)
                val t = Thread {
                    try {
                        swappable.prepareSwap(
                            newSource = FakeByteSource(),
                            newDurationFrames = 200L,
                            expectedGeneration = 99L,
                            generationFn = { 99L },
                        )
                        secondPrepareCompleted.set(true)
                    } finally {
                        latch.countDown()
                    }
                }
                t.start()
                val acquired = latch.await(2, TimeUnit.SECONDS)
                if (!acquired) deadlockDetected.set(true)
            },
        )

        driveCommitByte(swappable)

        assertTrue("onStaleGenDiscard callback was reached", callbackReached.get())
        assertFalse("No deadlock detected", deadlockDetected.get())
        assertTrue("Second prepareSwap inside callback succeeded", secondPrepareCompleted.get())
    }

    // ═══════════════════════════════════════════════════════════════════════════
    // SwappableDsdByteSource — 4 tests
    // ═══════════════════════════════════════════════════════════════════════════

    @Test
    fun `dsd - prepareSwap with fresh gen commits normally - no discard`() {
        val initial = FakeDsdReader(exhaustedAfter = 0)
        val swappable = SwappableDsdByteSource(initial)

        val newSource = FakeDsdReader()
        var commitFiredCount = 0
        var discardFired = false
        var capturedDuration = -1L

        val gen = 2L
        swappable.prepareSwap(
            newSource = newSource,
            newDurationFrames = 800L,
            expectedGeneration = gen,
            generationFn = { gen },
            onSwapCommitted = { d -> commitFiredCount++; capturedDuration = d },
            onStaleGenDiscard = { discardFired = true },
        )

        assertTrue("hasPendingSwap before commit", swappable.hasPendingSwap)
        driveCommitDsd(swappable)

        assertEquals("onSwapCommitted fires exactly once", 1, commitFiredCount)
        assertEquals("duration passed to onSwapCommitted", 800L, capturedDuration)
        assertFalse("onStaleGenDiscard must NOT fire on fresh commit", discardFired)
        assertFalse("hasPendingSwap cleared after commit", swappable.hasPendingSwap)
    }

    @Test
    fun `dsd - prepareSwap with stale gen discards cleanly - onStaleGenDiscard fires - no physical swap`() {
        val initial = FakeDsdReader(exhaustedAfter = 0)
        val swappable = SwappableDsdByteSource(initial)

        val newSource = FakeDsdReader()
        var commitFired = false
        var discardFiredCount = 0

        swappable.prepareSwap(
            newSource = newSource,
            newDurationFrames = 600L,
            expectedGeneration = 1L,
            generationFn = { 9L },
            onSwapCommitted = { commitFired = true },
            onStaleGenDiscard = { discardFiredCount++ },
        )
        driveCommitDsd(swappable)

        assertFalse("onSwapCommitted must NOT fire on stale discard", commitFired)
        assertEquals("onStaleGenDiscard fires exactly once", 1, discardFiredCount)
        assertTrue("new source must be closed on stale discard", newSource.closed)
        assertFalse("hasPendingSwap must be false after stale discard", swappable.hasPendingSwap)
    }

    @Test
    fun `dsd - cancelPendingSwap clears all pending-slot fields including gen tuple`() {
        val initial = FakeDsdReader(exhaustedAfter = 0)
        val swappable = SwappableDsdByteSource(initial)

        val newSource = FakeDsdReader()
        var discardFired = false

        swappable.prepareSwap(
            newSource = newSource,
            newDurationFrames = 900L,
            expectedGeneration = 5L,
            generationFn = { 5L },
            onStaleGenDiscard = { discardFired = true },
        )

        assertTrue("hasPendingSwap before cancel", swappable.hasPendingSwap)
        swappable.cancelPendingSwap()

        assertFalse("hasPendingSwap must be false after cancel", swappable.hasPendingSwap)
        assertTrue("cancelled pending source must be closed", newSource.closed)

        var commitFired = false
        swappable.onSwapCommitted = { commitFired = true }
        driveCommitDsd(swappable)

        assertFalse("No commit should fire after cancel", commitFired)
        assertFalse("onStaleGenDiscard must NOT fire after cancel", discardFired)
    }

    @Test
    fun `dsd - onStaleGenDiscard invoked OUTSIDE pendingLock - no deadlock on re-entry`() {
        val initial = FakeDsdReader(exhaustedAfter = 0)
        val swappable = SwappableDsdByteSource(initial)

        val deadlockDetected = AtomicBoolean(false)
        val callbackReached = AtomicBoolean(false)
        val secondPrepareCompleted = AtomicBoolean(false)

        swappable.prepareSwap(
            newSource = FakeDsdReader(),
            newDurationFrames = 100L,
            expectedGeneration = 1L,
            generationFn = { 77L },
            onStaleGenDiscard = {
                callbackReached.set(true)
                val latch = CountDownLatch(1)
                val t = Thread {
                    try {
                        swappable.prepareSwap(
                            newSource = FakeDsdReader(),
                            newDurationFrames = 200L,
                            expectedGeneration = 77L,
                            generationFn = { 77L },
                        )
                        secondPrepareCompleted.set(true)
                    } finally {
                        latch.countDown()
                    }
                }
                t.start()
                val acquired = latch.await(2, TimeUnit.SECONDS)
                if (!acquired) deadlockDetected.set(true)
            },
        )

        driveCommitDsd(swappable)

        assertTrue("onStaleGenDiscard callback was reached", callbackReached.get())
        assertFalse("No deadlock detected", deadlockDetected.get())
        assertTrue("Second prepareSwap inside callback succeeded", secondPrepareCompleted.get())
    }
}
