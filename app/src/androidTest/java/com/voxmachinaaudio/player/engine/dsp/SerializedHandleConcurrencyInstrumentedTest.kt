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

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random

/**
 * Rite of the Serialized Handle (2026-04-19) — Layer 2 hardware validation.
 *
 * Stress-tests concurrent destroy-during-use on both EqProcessor and ConvolverProcessor.
 * Without `nativeCallLock`, this test would reliably produce tombstones on device
 * (Scudo sentinel values, SIGSEGV in JNI) because the bare `.get()` → JNI call window
 * is microseconds wide and trivial to hit with a few hundred iterations.
 *
 * With the lock in place, every native entry point serializes with destroy; no
 * tombstones should be produced across N=1000 iterations per test.
 *
 * How to run:
 * ```
 * ./gradlew :app:connectedDebugAndroidTest \
 *     --tests "*.SerializedHandleConcurrencyInstrumentedTest"
 * ```
 *
 * Acceptance: all tests complete without hang, crash, or tombstone. Any native heap
 * corruption surfaces as process death during the run — the test framework will
 * report an instrumentation failure and logcat will contain the Scudo/SIGSEGV trace.
 */
@RunWith(AndroidJUnit4::class)
class SerializedHandleConcurrencyInstrumentedTest {

    companion object {
        private const val TAG = "SerializedHandleConcurrency"
        private const val ITERATIONS = 1000
        private const val CONCURRENT_WORKERS = 3
        private const val TIMEOUT_SECONDS = 60L
        private const val SAMPLE_RATE = 48000
        private const val BLOCK_SIZE = 1024
    }

    // ==== EqProcessor ====

    @Test
    fun eqProcessor_concurrentDestroyDuringNativeCalls_producesNoTombstones() {
        val survivedIterations = AtomicInteger(0)

        repeat(ITERATIONS) { iter ->
            val processor = EqProcessor(sampleRateHz = SAMPLE_RATE)
            val bands = listOf(
                BiquadBand(frequency = 1000f, gainDb = 3f, q = 0.707f,
                    type = FilterType.PEAK, enabled = true),
            )
            processor.configure(bands, preampDb = 0f, userHeadroomDb = 0f)

            val stop = AtomicBoolean(false)
            val ready = CountDownLatch(CONCURRENT_WORKERS)
            val start = CountDownLatch(1)

            // Worker 1: process() in tight loop
            val t1 = Thread {
                val buffer = FloatArray(960)
                ready.countDown(); start.await()
                while (!stop.get()) processor.process(buffer, 960)
            }
            // Worker 2: configure() / isFlat() in tight loop
            val t2 = Thread {
                ready.countDown(); start.await()
                while (!stop.get()) {
                    processor.configure(bands, 0f, 0f)
                    processor.isFlat()
                }
            }
            // Worker 3: resetState() in tight loop
            val t3 = Thread {
                ready.countDown(); start.await()
                while (!stop.get()) processor.resetState()
            }

            t1.start(); t2.start(); t3.start()
            ready.await()
            start.countDown()

            // Let workers run briefly, then destroy from this thread while they're mid-call.
            Thread.sleep(Random.nextLong(1, 5))
            processor.destroy()
            stop.set(true)

            t1.join(1000); t2.join(1000); t3.join(1000)
            survivedIterations.incrementAndGet()

            if (iter % 100 == 0) Log.i(TAG, "EqProcessor survived $iter/$ITERATIONS")
        }

        Log.i(TAG, "EqProcessor: $ITERATIONS iterations passed without tombstone")
    }

    // ==== ConvolverProcessor ====

    @Test
    fun convolverProcessor_concurrentDestroyDuringNativeCalls_producesNoTombstones() {
        val survivedIterations = AtomicInteger(0)

        // Minimal identity IR (delta-at-0): single tap, mono — cheapest IR that
        // produces a valid convolver. Per-iteration construction cost is what
        // dominates this test; the IR doesn't need to be interesting.
        val irSamples = FloatArray(BLOCK_SIZE).also { it[0] = 1f }
        val ir = ConvolverIr(
            samples = irSamples,
            taps = BLOCK_SIZE,
            channels = 1,
            originalRateHz = SAMPLE_RATE,
            finalRateHz = SAMPLE_RATE,
            peakGainDb = 0f,
            displayName = "delta",
            sourceUri = null,
            rawSamples = irSamples.copyOf(),
        )

        repeat(ITERATIONS) { iter ->
            val processor = ConvolverProcessor(
                sampleRateHz = SAMPLE_RATE,
                channelCount = 2,
                blockSize = BLOCK_SIZE,
                ir = ir,
            )

            val stop = AtomicBoolean(false)
            val ready = CountDownLatch(CONCURRENT_WORKERS)
            val start = CountDownLatch(1)

            // Worker 1: process() in tight loop
            val t1 = Thread {
                val buffer = FloatArray(960)
                ready.countDown(); start.await()
                while (!stop.get()) processor.process(buffer, 480)
            }
            // Worker 2: resetState() in tight loop
            val t2 = Thread {
                ready.countDown(); start.await()
                while (!stop.get()) processor.resetState()
            }
            // Worker 3: diagnostic accessors in tight loop
            val t3 = Thread {
                ready.countDown(); start.await()
                while (!stop.get()) {
                    processor.partitionCount()
                    processor.committedIrFacts.peakGain
                }
            }

            t1.start(); t2.start(); t3.start()
            ready.await()
            start.countDown()

            Thread.sleep(Random.nextLong(1, 5))
            processor.destroy()
            stop.set(true)

            t1.join(1000); t2.join(1000); t3.join(1000)
            survivedIterations.incrementAndGet()

            if (iter % 100 == 0) Log.i(TAG, "ConvolverProcessor survived $iter/$ITERATIONS")
        }

        Log.i(TAG, "ConvolverProcessor: $ITERATIONS iterations passed without tombstone")
    }
}
