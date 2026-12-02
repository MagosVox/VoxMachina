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

package com.voxmachinaaudio.player.audio.decode

import android.net.Uri
import com.voxmachinaaudio.player.audio.source.BufferedByteSourcePipeline
import com.voxmachinaaudio.player.audio.source.BufferedSourcePipeline
import com.voxmachinaaudio.player.audio.source.PcmByteBuffer
import com.voxmachinaaudio.player.audio.source.PcmFloatBuffer
import com.voxmachinaaudio.player.audio.source.SourceFormat
import com.voxmachinaaudio.player.common.DecodeEndWitness
import com.voxmachinaaudio.player.engine.session.SessionLifecycleManagerFixture
import com.voxmachinaaudio.player.engine.session.SessionOutcome
import com.voxmachinaaudio.player.engine.session.SessionSnapshot
import com.voxmachinaaudio.player.engine.session.SessionState
import com.voxmachinaaudio.player.engine.session.StreamingSession
import com.voxmachinaaudio.player.heretical.session.HereticalIntegerByteSource
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import com.voxmachinaaudio.player.heretical.decode.FfmpegIntegerPcmSource as HereticalFfmpegIntegerPcmSource
import com.voxmachinaaudio.player.heretical.decode.FfmpegNativeBridge as HereticalBridge
import com.voxmachinaaudio.player.heretical.decode.FfmpegNativeIntegerReadResult as HereticalIntegerResult
import com.voxmachinaaudio.player.heretical.decode.FfmpegNativeReadResult as HereticalFloatResult
import com.voxmachinaaudio.player.heretical.decode.FfmpegPcmSource as HereticalFfmpegPcmSource

/**
 * Rite of the Counted Links (lock §3 item 8, I6; "Proof at the gate", source layer): at the end of the last counted
 * link of a chained Ogg file that changes shape after it, the native read that delivers the last counted frames also
 * returns end of stream, with the shape-change reason readable, even when it returns exactly the frames left. Each
 * FFmpeg source (sacred float and integer, Heretical float and integer) latches the reason on that read, so the track
 * ends with the decode-failure notice; for the sacred lanes the notice is raised through the real
 * [com.voxmachinaaudio.player.engine.session.SessionLifecycleManager] completion path with the real source as the
 * pipeline's upstream; on the Heretical integer lane the session's byte source forwards it.
 *
 * DECLARED fakes: the bridges' decode seam ([FfmpegNativeBridge.decodeCallsForTest]) answers a script of [total] frames
 * (each read returns min(asked, left) frames, end of stream exactly on the read that returns the last ones, the
 * reason then SHAPE_CHANGED); each source's handle is planted by reflection, as WitnessedFamilyDecodeEndLatchTest does;
 * a session whose start() completes at once. A contract pin: base's sources already latch on such a read, so this is
 * not a base bite; it keeps item 8's contract from regressing at the source layer.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class CountedLinksLastFramesLatchTest {

    private val total = 5_000
    private val firstAsk = 4_096
    private val channels = 2
    private val bytesPerSample = 2

    /** Frames left in the script; each read returns min(asked, left), end of stream exactly when left reaches 0. */
    private class Script(var left: Int) {
        var reads = 0
        var lastAsked = -1
        var lastReturned = -1
        var reasonReads = 0
    }

    private lateinit var script: Script

    private fun take(maxFrames: Int): Pair<Int, Boolean> {
        script.reads++
        script.lastAsked = maxFrames
        val n = minOf(maxFrames, script.left)
        script.left -= n
        script.lastReturned = n
        return n to (script.left == 0)
    }

    @Before
    fun install() {
        script = Script(total)
        FfmpegNativeBridge.decodeCallsForTest = object : FfmpegNativeBridge.DecodeCalls {
            override fun readFrames(handle: Long, maxFrames: Int): FfmpegNativeReadResult {
                val (n, eos) = take(maxFrames)
                return FfmpegNativeReadResult(FloatArray(n * channels), n, endOfStream = eos)
            }
            override fun readFramesInteger(handle: Long, maxFrames: Int): FfmpegNativeIntegerReadResult {
                val (n, eos) = take(maxFrames)
                return FfmpegNativeIntegerReadResult(
                    ByteArray(n * channels * bytesPerSample), n, 48_000, channels, 16, bytesPerSample, 0L, eos,
                )
            }
            override fun seekToFrame(handle: Long, framePosition: Long): Boolean = true
            override fun endReason(handle: Long): Int {
                script.reasonReads++
                return if (script.left == 0) FfmpegNativeBridge.END_REASON_SHAPE_CHANGED else FfmpegNativeBridge.END_REASON_NONE
            }
        }
        HereticalBridge.decodeCallsForTest = object : HereticalBridge.DecodeCalls {
            override fun readFrames(handle: Long, maxFrames: Int): HereticalFloatResult {
                val (n, eos) = take(maxFrames)
                return HereticalFloatResult(FloatArray(n * channels), n, endOfStream = eos)
            }
            override fun readFramesInteger(handle: Long, maxFrames: Int): HereticalIntegerResult {
                val (n, eos) = take(maxFrames)
                return HereticalIntegerResult(
                    ByteArray(n * channels * bytesPerSample), n, 48_000, channels, 16, bytesPerSample, 0L, eos,
                )
            }
            override fun seekToFrame(handle: Long, framePosition: Long): Boolean = true
            override fun endReason(handle: Long): Int {
                script.reasonReads++
                return if (script.left == 0) HereticalBridge.END_REASON_SHAPE_CHANGED else HereticalBridge.END_REASON_NONE
            }
        }
    }

    @After
    fun uninstall() {
        FfmpegNativeBridge.decodeCallsForTest = null
        HereticalBridge.decodeCallsForTest = null
    }

    private fun plant(source: Any) {
        fun field(name: String) = generateSequence<Class<*>>(source.javaClass) { it.superclass }
            .firstNotNullOf { c -> runCatching { c.getDeclaredField(name) }.getOrNull() }
            .apply { isAccessible = true }
        (field("nativeHandle").get(source) as AtomicLong).set(1L)
        field("_channelCount").setInt(source, channels)
        field("_totalFrames").setLong(source, total.toLong())
        runCatching { field("_bytesPerSample") }.getOrNull()?.setInt(source, bytesPerSample)
    }

    private val uri = Uri.parse("content://com.example.nonexistent/chained.ogg")
    private val context get() = RuntimeEnvironment.getApplication()

    /**
     * Drives one source: a first read of [firstAsk] frames (not the end), then a read asking EXACTLY the frames left,
     * which the native answers with those frames and end of stream. Asserts the frames, the exhaustion and the latched
     * reason on that read, and that the reason was read on that edge; a further read stays at the end.
     */
    private fun drive(name: String, witness: DecodeEndWitness, read: (Int) -> Int, exhausted: () -> Boolean) {
        script = Script(total)
        assertEquals("$name: the first read delivers what it asked", firstAsk, read(firstAsk))
        assertFalse("$name: not yet at the end", exhausted())
        assertFalse("$name: no reason before the end", witness.endedAtShapeChange)

        val left = total - firstAsk
        assertEquals("$name: the last read delivers exactly the frames left", left, read(left))
        assertEquals("$name: the native was asked exactly the frames left", left, script.lastAsked)
        assertEquals("$name: and returned them all, with end of stream", left, script.lastReturned)
        assertTrue("$name: exhausted on the read that returned the last frames", exhausted())
        assertTrue("$name: the shape-change reason latched on that read", witness.endedAtShapeChange)
        assertEquals("$name: the reason was read once, on the end-of-stream edge", 1, script.reasonReads)

        assertEquals("$name: a read after the end delivers nothing", 0, read(firstAsk))
        assertTrue("$name: the reason stays latched", witness.endedAtShapeChange)
    }

    private fun sacredFloat(): FfmpegPcmSource = FfmpegPcmSource(context, uri).also { plant(it) }
    private fun sacredInteger(): FfmpegIntegerPcmSource = FfmpegIntegerPcmSource(context, uri).also { plant(it) }

    // TA1: the sacred float source over a native read that returns exactly the frames left with end of stream and the
    //      shape-change reason; asserts the frames, exhaustion and the latched reason on that read.
    // TA2: a chained Ogg file whose next link changes shape ends there with "File could not be decoded", not silently.
    // TA3: campaign_rite_of_the_counted_links.md §3 item 8 (the contract), I6.
    @Test
    fun `sacred float source latches the reason on the read that returns exactly the frames left`() {
        val s = sacredFloat()
        val buf = FloatArray(firstAsk * channels)
        drive("FfmpegPcmSource", s, { s.readInterleaved(buf, it) }, { s.isExhausted })
    }

    // TA1-TA3: as above, the sacred integer source.
    @Test
    fun `sacred integer source latches the reason on the read that returns exactly the frames left`() {
        val s = sacredInteger()
        val buf = ByteArray(firstAsk * channels * bytesPerSample)
        drive("FfmpegIntegerPcmSource", s, { s.readBytes(buf, it) }, { s.isExhausted })
    }

    // TA1-TA3: as above, the Heretical float source.
    @Test
    fun `heretical float source latches the reason on the read that returns exactly the frames left`() {
        val s = HereticalFfmpegPcmSource(context, uri).also { plant(it) }
        val buf = FloatArray(firstAsk * channels)
        drive("heretical FfmpegPcmSource", s, { s.readInterleaved(buf, it) }, { s.isExhausted })
    }

    // TA1-TA3: as above, the Heretical integer source; the Heretical session's byte source forwards the latched reason.
    @Test
    fun `heretical integer source latches the reason and the session byte source forwards it`() {
        val s = HereticalFfmpegIntegerPcmSource(context, uri).also { plant(it) }
        val buf = ByteArray(firstAsk * channels * bytesPerSample)
        drive("heretical FfmpegIntegerPcmSource", s, { s.readBytes(buf, it) }, { s.isExhausted })
        assertTrue("the Heretical session reads the source's answer", HereticalIntegerByteSource(s).endedAtShapeChange)
    }

    // ── The notice, through the real session completion path ──────────────────────────────────────────────────────

    private class CompletingSession : StreamingSession {
        override val state = MutableStateFlow(SessionState.IDLE)
        override val snapshots = MutableStateFlow<SessionSnapshot?>(null)
        override fun start() { state.value = SessionState.COMPLETED }
        override fun stop() { state.value = SessionState.CANCELLED }
        override fun pause() {}
        override fun resume() {}
        override fun seekTo(framePosition: Long) {}
        override fun terminalOutcome(): SessionOutcome = SessionOutcome.COMPLETED
        override fun lastError(): String? = null
    }

    /** Completes a session through executeStartSession with [upstream] (a real source, read to its end) installed. */
    private fun notices(integer: Boolean, upstream: Any): Int {
        val count = AtomicInteger(0)
        val slm = SessionLifecycleManagerFixture.build(onDecodeEndedAtShapeChange = { count.incrementAndGet() })
        val format = SourceFormat(48_000, channels, 16)
        if (integer) {
            val u = upstream as FfmpegIntegerPcmSource
            slm.activeByteSessionPipeline = BufferedByteSourcePipeline.Pipeline(
                source = u, producerThread = Thread { }, format = format, readyLatch = CountDownLatch(1),
                stopFlag = AtomicBoolean(false), upstream = u, buffer = PcmByteBuffer(4, 64),
                bytesPerFrame = channels * bytesPerSample,
            )
        } else {
            val u = upstream as FfmpegPcmSource
            slm.activeSessionPipeline = BufferedSourcePipeline.Pipeline(
                source = u, producerThread = Thread { }, format = format, readyLatch = CountDownLatch(1),
                stopFlag = AtomicBoolean(false), upstream = u, buffer = PcmFloatBuffer(2, 64),
            )
        }
        slm.activeSession = CompletingSession()
        slm.executeStartSession(if (integer) "integer" else "float")
        runBlocking { slm.trialJob?.join() }
        return count.get()
    }

    // TA1: the sacred float and integer sources, each read to the end of its last counted link by a final read that
    //      returns exactly the frames left, installed as the upstream of the real SessionLifecycleManager; a session
    //      completed through executeStartSession -> handleSessionSuccess raises the decode-failure notice once.
    // TA2: the listener sees the notice at the change, once, and the queue moves on.
    // TA3: §3 item 8 ("the session raises the notice"), I6; ruling "Notice, then move on" (Witnessed Family G2).
    @Test
    fun `the session raises the notice once for a source that ended on the exact last frames`() {
        val f = sacredFloat()
        drive("FfmpegPcmSource", f, { f.readInterleaved(FloatArray(firstAsk * channels), it) }, { f.isExhausted })
        assertEquals("float lane: one notice", 1, notices(integer = false, upstream = f))

        val i = sacredInteger()
        drive("FfmpegIntegerPcmSource", i, { i.readBytes(ByteArray(firstAsk * channels * bytesPerSample), it) }, { i.isExhausted })
        assertEquals("integer lane: one notice", 1, notices(integer = true, upstream = i))
    }
}
