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

import com.voxmachinaaudio.player.heretical.source.PcmFloatSource
import com.voxmachinaaudio.player.heretical.transform.DoublingNativeKernel
import com.voxmachinaaudio.player.heretical.transform.NativeResamplingPcmSource
import com.voxmachinaaudio.player.heretical.transform.ResamplePlan
import java.io.IOException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow

/** The AAudio sink at its edge: what was written, and in what order it was drained and closed. */
@Implements(HereticalAAudioSink::class)
internal class ScriptedAAudioSink {
    val calls = ArrayList<String>()
    val left = ArrayList<Float>()

    @Implementation
    fun writeFloat(frames: FloatArray, frameCount: Int): WriteResult {
        for (i in 0 until frameCount) left.add(frames[i * 2])
        if (calls.lastOrNull() != "write") calls.add("write")
        return WriteResult.Consumed(frameCount)
    }

    @Implementation fun drainToEmpty(timeoutMs: Int) { calls.add("drain") }
    @Implementation fun stop(): Result<Unit> { calls.add("stop"); return Result.success(Unit) }
    @Implementation fun close() { calls.add("close") }
}

/** The AAudio session over a source that is cut: the ring is played out, and the session ends in error. */
@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [34],
    instrumentedPackages = [
        "com.voxmachinaaudio.player.heretical.session",
        "com.voxmachinaaudio.player.heretical.native",
    ],
    shadows = [ScriptedAAudioSink::class, DoublingNativeKernel::class],
)
class HereticalAAudioStreamCutTest {

    /** [frames] counted frames, then [failure]. */
    private class Cut(private val frames: Int, private val failure: IOException) : PcmFloatSource {
        private var at = 0
        override val sampleRateHz = 48_000
        override val channelCount = 2
        override val sourceBitDepth = 16
        override val isExhausted = false
        override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int {
            if (at >= frames) throw failure
            val n = minOf(frames - at, requestedFrames)
            for (i in 0 until n) { target[i * 2] = (at + i + 1) / 32768f; target[i * 2 + 1] = target[i * 2] }
            at += n
            return n
        }
        override fun close() {}
    }

    private class Played(val session: HereticalAAudioStreamingSession, val sink: ScriptedAAudioSink)

    private fun play(source: PcmFloatSource): Played {
        val sink = HereticalAAudioSink(source.sampleRateHz, HereticalAAudioSink.AAUDIO_FORMAT_PCM_FLOAT, 2, 1)
        val session = HereticalAAudioStreamingSession(
            sink = sink, floatSource = source, byteSource = null, targetFrames = Long.MAX_VALUE / 2,
            sampleRateHz = source.sampleRateHz, framesPerBurst = 192, wakeLock = null,
            diagnosticSnapshot = snapshot("cut", source.sampleRateHz), dispatchEvent = {},
            readFloat = true, writeFloat = true, narrowingPlan = null, bytesPerFrame = 8,
            reconnectSourceFormat = SourceFormat(48_000, 16, false),
        )
        session.start()
        return Played(session, Shadow.extract(sink))
    }

    private fun counted(n: Int) = FloatArray(n) { (it + 1) / 32768f }

    /**
     * TA1: a cut after 10,000 frames: all of them are written, the ring is drained before the stream stops, the state is
     *   ERROR (not COMPLETED) and the error is the sentence.
     * TA2: on this output too the last moment is heard and the lost connection is said.
     * TA3: local contract: this failure drains as a natural end does, and reports itself.
     * Breaks caught: the ring discarded, the song counted as finished, or the fixed error text.
     */
    @Test
    fun `a cut plays what is held and ends in error with the sentence`() {
        val p = play(Cut(10_000, cutFailure() as IOException))
        assertArrayEquals(counted(10_000), p.sink.left.toFloatArray(), 0f)
        assertEquals(listOf("write", "drain", "stop", "close"), p.sink.calls)
        assertEquals(SessionState.ERROR, p.session.state.value)
        assertEquals(CUT_SENTENCE, p.session.lastError())
    }

    /**
     * TA1: the same cut through the resampler, 48 to 96 kHz: all 20,000 converted frames are written and drained.
     * TA2: a converted stream loses nothing of what arrived.
     * TA3: local contract: the failure passes the resampler after its frames.
     * Breaks caught: the resampler dropping the last frames of a cut stream.
     */
    @Test
    fun `a cut through the resampler loses no frame`() {
        val p = play(NativeResamplingPcmSource(Cut(10_000, cutFailure() as IOException), ResamplePlan(48_000, 96_000)))
        assertArrayEquals(FloatArray(20_000) { (it / 2 + 1) / 32768f }, p.sink.left.toFloatArray(), 0f)
        assertEquals(listOf("write", "drain", "stop", "close"), p.sink.calls)
        assertEquals(CUT_SENTENCE, p.session.lastError())
    }

    /**
     * TA1: an ordinary read failure is not drained and keeps the fixed text.
     * TA2: other errors on this output are as before.
     * TA3: local contract: only the cut stream is treated as an end of what arrived.
     * Breaks caught: every failure draining, or every failure's message shown.
     */
    @Test
    fun `another failure keeps its handling`() {
        val p = play(Cut(10_000, IOException("decode")))
        assertEquals(listOf("write", "stop", "close"), p.sink.calls)
        assertEquals(SessionState.ERROR, p.session.state.value)
        assertEquals("AAudio session error", p.session.lastError())
    }
}
