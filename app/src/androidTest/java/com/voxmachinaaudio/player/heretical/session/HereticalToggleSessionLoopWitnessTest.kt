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

package com.voxmachinaaudio.player.heretical.session

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.voxmachinaaudio.player.heretical.diagnostics.HereticalDiagnosticsSnapshot
import com.voxmachinaaudio.player.heretical.native.NativeResamplerBridge
import com.voxmachinaaudio.player.heretical.source.PcmFloatSource
import com.voxmachinaaudio.player.heretical.source.SwappablePcmSource
import com.voxmachinaaudio.player.heretical.transform.HotSwappableResamplerSource
import com.voxmachinaaudio.player.heretical.transform.ResamplerFilterMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.PI
import kotlin.math.sin

/**
 * THE SESSION-LOOP WITNESS (Rite of the Even Interval, G2, item h). A REAL [HereticalAAudioStreamingSession] over a REAL AAudio stream (a [HereticalAAudioSink] opened and started on the device's default output) drives the REAL heretical
 * [HotSwappableResamplerSource] (44.1 -> 48 kHz) through its production pacing loop on the production default stage executor, while a filter toggle MATHEMATICAL -> MINIMUM_PHASE (a class-crossing fade) is offered mid-track from another thread.
 * The loop ends the session on any read of zero or less (`if (floatsRead <= 0) break`); a counting wrapper records every read that returns <= 0 while the source is not exhausted.
 *
 * TA1: the session must not end early and the track plays to its end: the session reaches COMPLETED, the wrapper saw ZERO reads of <= 0 before exhaustion, the frames the loop delivered equal ceil(n * 48000 / 44100) exactly, the toggle was applied (the
 *   running mode is MINIMUM_PHASE at the end, the applied callback fired once) -- and the toggle was offered while the session was mid-stream (asserted: the offer fell inside the track). The pre-cure build returned a bare zero at the end of a
 *   same-rate commit in a fade, which this loop reads as end of stream (TA1 control: [theCountingWrapperSeesABareZero] shows the wrapper's own detector fails a zero-returning double).
 * TA2: a listener who changes the filter during playback on a real stream hears the track to its end.
 * TA3: HereticalAAudioStreamingSession.start (Arm 1), HotSwappableResamplerSource.readFading / drain, HereticalAAudioSink. The tone is quiet (0.03 of full scale).
 */
@RunWith(AndroidJUnit4::class)
class HereticalToggleSessionLoopWitnessTest {

    private companion object { const val TAG = "HereticalSessionLoopWitness"; const val RATE = 44_100; const val OUT = 48_000 }

    private class Quiet(override val sampleRateHz: Int, private val frames: Int) : PcmFloatSource {
        override val channelCount = 2
        override val sourceBitDepth = 24
        private var pos = 0
        override val isExhausted: Boolean get() = pos >= frames
        override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int {
            val n = requestedFrames.coerceAtMost(frames - pos).coerceAtLeast(0)
            for (i in 0 until n) { val v = (0.03 * sin(2.0 * PI * 330.0 * (pos + i) / sampleRateHz) + 0.01 * sin(2.0 * PI * 2_900.0 * (pos + i) / sampleRateHz)).toFloat(); target[i * 2] = v; target[i * 2 + 1] = v }
            pos += n
            return n
        }
        override fun close() = Unit
    }

    /** Counts delivered frames and every read that returned <= 0 while the wrapped source was not exhausted. */
    private class Counting(private val inner: PcmFloatSource) : PcmFloatSource by inner {
        val frames = AtomicLong(); val zeros = AtomicInteger()
        override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int {
            val n = inner.readInterleaved(target, requestedFrames)
            if (n > 0) frames.addAndGet(n.toLong()) else if (!inner.isExhausted) zeros.incrementAndGet()
            return n
        }
    }

    // TA1 CONTROL: the wrapper's detector counts a zero-returning double.
    @Test
    fun theCountingWrapperSeesABareZero() {
        var reads = 0
        val double = object : PcmFloatSource by Quiet(RATE, 10_000) {
            override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int = if (++reads == 3) 0 else requestedFrames
        }
        val c = Counting(double)
        val buf = FloatArray(2 * 64)
        repeat(5) { c.readInterleaved(buf, 64) }
        assertEquals("the one bare zero is counted", 1, c.zeros.get())
    }

    @Test
    fun aClassCrossingToggleOnARealStream_neverEndsTheSession_andTheTrackPlaysToItsEnd() {
        Log.i(TAG, "describe available=${runCatching { NativeResamplerBridge.describe(RATE, OUT, 1, 2) }.getOrNull() != null}")
        assumeTrue("native resampler description unavailable", runCatching { NativeResamplerBridge.describe(RATE, OUT, 1, 2) }.getOrNull() != null)
        val n = RATE * 5
        val am = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().targetContext.getSystemService(android.content.Context.AUDIO_SERVICE) as android.media.AudioManager
        val outs = am.getDevices(android.media.AudioManager.GET_DEVICES_OUTPUTS)
        Log.i(TAG, "output devices: " + outs.joinToString { "${it.id}:${it.type}:${it.productName}" })
        val speaker = outs.firstOrNull { it.type == android.media.AudioDeviceInfo.TYPE_BUILTIN_SPEAKER } ?: outs.firstOrNull()
        val sink = HereticalAAudioSink(requestedSampleRateHz = OUT, requestedFormat = HereticalAAudioSink.AAUDIO_FORMAT_PCM_FLOAT, channelCount = 2, deviceId = speaker?.id ?: 0)
        val opened = sink.open()
        Log.i(TAG, "open result: success=${opened.isSuccess} fmt=${opened.getOrNull()} err=${opened.exceptionOrNull()?.message}")
        assumeTrue("AAudio could not open a $OUT Hz float stream: ${opened.exceptionOrNull()?.message}", opened.isSuccess)
        assumeTrue("the stream realized another rate", opened.getOrThrow().sampleRateHz == OUT)
        val started = sink.start()
        Log.i(TAG, "start result: success=${started.isSuccess} err=${started.exceptionOrNull()?.message}")
        assumeTrue("AAudio could not start", started.isSuccess)
        val inner = SwappablePcmSource(Quiet(RATE, n))
        val hws = HotSwappableResamplerSource(inner, RATE, OUT, ResamplerFilterMode.MATHEMATICAL)  // the production default stage executor
        val applied = ArrayList<Pair<ResamplerFilterMode, Int>>()
        hws.onFilterModeApplied = { m, r -> synchronized(applied) { applied.add(m to r) } }
        val counting = Counting(hws)
        val total = ((n.toLong() * OUT + RATE - 1) / RATE)
        val session = HereticalAAudioStreamingSession(
            sink = sink, floatSource = counting, byteSource = null, targetFrames = Long.MAX_VALUE / 2, sampleRateHz = OUT, framesPerBurst = sink.getFramesPerBurst(),
            wakeLock = null, diagnosticSnapshot = HereticalDiagnosticsSnapshot(codec = null, sampleRateHz = OUT, bitsPerSample = 32, isCodecWitnessed = false, deviceProductName = "InstrumentationDefault", profile = null),
            dispatchEvent = { }, readFloat = true, writeFloat = true, narrowingPlan = null, bytesPerFrame = 0, resampler = hws,
            reconnectSourceFormat = SourceFormat(sampleRateHz = RATE, bitDepth = 24, isFloat = false),
        )
        val runner = Thread({ session.start() }, "session-loop")
        runner.start()
        var offeredAt = -1L
        val deadline = System.nanoTime() + 40_000_000_000L
        while (runner.isAlive && System.nanoTime() < deadline) {
            if (offeredAt < 0 && counting.frames.get() >= OUT) { offeredAt = counting.frames.get(); assertNull(hws.offerFilterMode(ResamplerFilterMode.MINIMUM_PHASE)) }
            Thread.sleep(2)
        }
        runner.join(5_000)
        val delivered = counting.frames.get()
        val state = session.state.value
        Log.i(TAG, "session ended: alive=${runner.isAlive} state=$state delivered=$delivered of $total, toggle offered at $offeredAt, bare zeros ${counting.zeros.get()}, callbacks $applied, running mode ${hws.filterMode}")
        assertTrue("the session thread ended", !runner.isAlive)
        assertTrue("the toggle was offered mid-stream (at $offeredAt of $total)", offeredAt in 1 until total)
        assertEquals("no read returned <= 0 before the source was exhausted", 0, counting.zeros.get())
        assertEquals("the track plays to its end: the loop delivered every frame", total, delivered)
        assertEquals("the session completed (not cancelled, not errored)", SessionState.COMPLETED, state)
        assertEquals("the toggle was applied once", listOf(ResamplerFilterMode.MINIMUM_PHASE to RATE), synchronized(applied) { applied.toList() })
        assertEquals(ResamplerFilterMode.MINIMUM_PHASE, hws.filterMode)
    }
}
