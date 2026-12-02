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

package com.voxmachinaaudio.player.audio

import com.voxmachinaaudio.player.audio.dsd.DsdByteReader
import com.voxmachinaaudio.player.audio.dsd.DsdRate
import com.voxmachinaaudio.player.audio.dsd.SwappableDsdByteSource
import com.voxmachinaaudio.player.audio.source.PcmByteSource
import com.voxmachinaaudio.player.audio.source.SwappableByteSource
import com.voxmachinaaudio.player.audio.source.SwappablePcmSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Behavioral tests for Rite of the Banished Silence — Gate 2.
 *
 * Covers the generation-ownership flag (`t14InFlightGeneration`) on all three
 * swappables plus the coroutine try/finally + dead-Job rollback scaffolding
 * the bridge applies around it.
 */
class T14InFlightOwnershipTest {

    // ---- Fakes ----

    private class ExhaustedFloatSource : PcmFloatSource {
        override val sampleRateHz = 48000
        override val channelCount = 2
        override val sourceBitDepth = 24
        override val isExhausted: Boolean = true
        override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int = 0
        override fun close() {}
    }

    private class ExhaustedByteSource : PcmByteSource {
        override val sampleRateHz = 48000
        override val channelCount = 2
        override val bitDepth = 24
        override val bytesPerSample = 3
        override val isExhausted: Boolean = true
        override fun readBytes(target: ByteArray, requestedFrames: Int): Int = 0
        override fun close() {}
    }

    private class ExhaustedDsdSource : DsdByteReader {
        override val channelCount = 2
        override val dsdRateHz: Long = 2_822_400L
        override val dsdRate: DsdRate? = DsdRate.DSD64
        override val isExhausted: Boolean = true
        override val isSeekable: Boolean = false
        override fun readBytes(output: ByteArray, bytesPerChannel: Int): Int = 0
        override fun seekTo(dsdByteOffsetPerChannel: Long): Long = dsdByteOffsetPerChannel
        override fun close() {}
    }

    // ---- Arm gates isExhausted ----

    @Test
    fun `float arm gates isExhausted, disarm restores`() {
        val swappable = SwappablePcmSource(ExhaustedFloatSource())
        assertTrue("initial exhausted", swappable.isExhausted)

        swappable.armT14(1L)
        assertFalse("armed source reports not exhausted", swappable.isExhausted)

        swappable.disarmT14(1L)
        assertTrue("disarmed source returns to exhausted", swappable.isExhausted)
    }

    @Test
    fun `byte arm gates isExhausted, disarm restores`() {
        val swappable = SwappableByteSource(ExhaustedByteSource())
        assertTrue(swappable.isExhausted)

        swappable.armT14(1L)
        assertFalse(swappable.isExhausted)

        swappable.disarmT14(1L)
        assertTrue(swappable.isExhausted)
    }

    @Test
    fun `dsd arm gates isExhausted, disarm restores`() {
        val swappable = SwappableDsdByteSource(ExhaustedDsdSource())
        assertTrue(swappable.isExhausted)

        swappable.armT14(1L)
        assertFalse(swappable.isExhausted)

        swappable.disarmT14(1L)
        assertTrue(swappable.isExhausted)
    }

    // ---- Disarm is ownership-gated ----

    @Test
    fun `float stale disarm is no-op under successor ownership`() {
        val swappable = SwappablePcmSource(ExhaustedFloatSource())
        swappable.armT14(1L)
        swappable.armT14(2L) // ownership transfer
        swappable.disarmT14(1L) // stale — must be no-op
        assertFalse("still armed under gen 2", swappable.isExhausted)
        swappable.disarmT14(2L)
        assertTrue("gen 2 disarm clears", swappable.isExhausted)
    }

    @Test
    fun `byte stale disarm is no-op under successor ownership`() {
        val swappable = SwappableByteSource(ExhaustedByteSource())
        swappable.armT14(1L)
        swappable.armT14(2L)
        swappable.disarmT14(1L)
        assertFalse(swappable.isExhausted)
        swappable.disarmT14(2L)
        assertTrue(swappable.isExhausted)
    }

    @Test
    fun `dsd stale disarm is no-op under successor ownership`() {
        val swappable = SwappableDsdByteSource(ExhaustedDsdSource())
        swappable.armT14(1L)
        swappable.armT14(2L)
        swappable.disarmT14(1L)
        assertFalse(swappable.isExhausted)
        swappable.disarmT14(2L)
        assertTrue(swappable.isExhausted)
    }

    // ---- Cancel-handoff correctness ----

    @Test
    fun `float cancel-handoff keeps flag armed under successor`() {
        val swappable = SwappablePcmSource(ExhaustedFloatSource())
        // arm(N), arm(N+1) (ownership transfer), then N's cancelled-coroutine finally
        // calls disarm(N) — must be no-op, leaving successor N+1 armed.
        swappable.armT14(100L)
        swappable.armT14(101L)
        swappable.disarmT14(100L)
        assertFalse("still armed under gen 101", swappable.isExhausted)
        swappable.disarmT14(101L)
        assertTrue(swappable.isExhausted)
    }

    // ---- try/finally runs on normal exit ----

    @Test
    fun `try-finally disarms on normal return`() = runBlocking {
        val swappable = SwappablePcmSource(ExhaustedFloatSource())
        swappable.armT14(10L)
        val job = launch(Dispatchers.Default) {
            try {
                // body completes normally
            } finally {
                swappable.disarmT14(10L)
            }
        }
        job.join()
        assertTrue("flag cleared by finally", swappable.isExhausted)
    }

    // ---- try/finally runs on exception ----

    @Test
    fun `try-finally disarms on thrown exception`() {
        val swappable = SwappableByteSource(ExhaustedByteSource())
        // The deliberate throw below must not reach the JVM's global uncaught
        // handler: kotlinx-coroutines-test collects it process-wide and fails the
        // NEXT runTest on the same executor as UncaughtExceptionsBeforeTest
        // (whole-suite order leak, witnessed 2026-08-25).
        val swallowDeliberateThrow =
            kotlinx.coroutines.CoroutineExceptionHandler { _, _ -> /* asserted via finally */ }
        val scope = CoroutineScope(Job() + Dispatchers.Default + swallowDeliberateThrow)
        val done = CountDownLatch(1)
        swappable.armT14(20L)
        scope.launch {
            try {
                throw RuntimeException("simulated build failure")
            } finally {
                swappable.disarmT14(20L)
                done.countDown()
            }
        }
        assertTrue(done.await(5, TimeUnit.SECONDS))
        assertTrue("flag cleared by finally on exception", swappable.isExhausted)
        scope.cancel()
    }

    // ---- try/finally runs on CancellationException ----

    @Test
    fun `try-finally disarms on CancellationException`() {
        val swappable = SwappableDsdByteSource(ExhaustedDsdSource())
        val scope = CoroutineScope(Job() + Dispatchers.Default)
        val latch = CountDownLatch(1)
        val disarmed = CountDownLatch(1)
        swappable.armT14(30L)
        val inner = scope.launch {
            try {
                latch.countDown()
                // suspend forever; we expect cancellation
                kotlinx.coroutines.awaitCancellation()
            } finally {
                swappable.disarmT14(30L)
                disarmed.countDown()
            }
        }
        assertTrue(latch.await(5, TimeUnit.SECONDS))
        inner.cancel(CancellationException("test"))
        assertTrue("finally ran on cancel", disarmed.await(5, TimeUnit.SECONDS))
        assertTrue(swappable.isExhausted)
        scope.cancel()
    }

    // ---- Dead-Job rollback ----

    @Test
    fun `dead-job rollback disarms when scope is already cancelled`() {
        val swappable = SwappablePcmSource(ExhaustedFloatSource())
        val scope = CoroutineScope(Job() + Dispatchers.Default)
        scope.cancel() // kill scope BEFORE launching

        swappable.armT14(40L)

        // Mirror the bridge's launch pattern.
        val launchedJob = scope.launch {
            try {
                // body MUST not run because the scope was already cancelled
                throw AssertionError("coroutine body executed despite cancelled scope")
            } finally {
                swappable.disarmT14(40L)
            }
        }

        // Bridge's post-launch dead-Job guard:
        if (launchedJob.isCancelled || !launchedJob.isActive) {
            swappable.disarmT14(40L)
        }

        assertTrue("dead-Job rollback cleared the flag", swappable.isExhausted)
    }

    @Test
    fun `dead-job rollback is idempotent when body did run`() = runBlocking {
        // Sanity: if the body DID run and the finally already disarmed, the
        // bridge's post-launch guard should find the flag already cleared and
        // the ownership check makes the extra disarm a safe no-op.
        val swappable = SwappablePcmSource(ExhaustedFloatSource())
        swappable.armT14(50L)
        val launchedJob = launch(Dispatchers.Default) {
            try {
                // normal quick body
            } finally {
                swappable.disarmT14(50L)
            }
        }
        launchedJob.join()
        // Body ran and disarmed. Post-launch guard would fire because !isActive.
        if (launchedJob.isCancelled || !launchedJob.isActive) {
            swappable.disarmT14(50L) // ownership check: flag == -1 != 50 → no-op
        }
        assertTrue(swappable.isExhausted)
    }
}
