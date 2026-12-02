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
import com.voxmachinaaudio.player.audio.source.SeekablePcmByteSource
import com.voxmachinaaudio.player.audio.source.SeekablePcmSource
import com.voxmachinaaudio.player.audio.source.network.HttpIntegerStreamSource
import com.voxmachinaaudio.player.audio.source.network.HttpPcmStreamSource
import com.voxmachinaaudio.player.common.DecodeEndWitness
import com.voxmachinaaudio.player.network.stream.NetworkInputStream
import com.voxmachinaaudio.player.network.stream.StreamHandleRegistry
import com.voxmachinaaudio.player.network.stream.StreamOpenOutcome
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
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
import java.util.concurrent.atomic.AtomicLong
import com.voxmachinaaudio.player.heretical.decode.FfmpegIntegerPcmSource as HereticalFfmpegIntegerPcmSource
import com.voxmachinaaudio.player.heretical.decode.FfmpegNativeBridge as HereticalBridge
import com.voxmachinaaudio.player.heretical.decode.FfmpegNativeIntegerReadResult as HereticalIntegerResult
import com.voxmachinaaudio.player.heretical.decode.FfmpegNativeReadResult as HereticalFloatResult
import com.voxmachinaaudio.player.heretical.decode.FfmpegPcmSource as HereticalFfmpegPcmSource
import com.voxmachinaaudio.player.heretical.source.SeekablePcmByteSource as HereticalByteSource
import com.voxmachinaaudio.player.heretical.source.SeekablePcmSource as HereticalFloatSource

/**
 * Rite of the Witnessed Family, G2 (Concillium item 5): every FFmpeg source — sacred float and
 * integer, heretical float and integer, the HTTP float and integer streams — reads the native end
 * reason once on its end-of-stream edge, never throws for it, reports exhausted, and clears it on a
 * successful seek. The native library does not load on a plain JVM, so the bridges' test seam
 * ([FfmpegNativeBridge.decodeCallsForTest]) answers the decode calls and each source's handle is
 * planted by reflection, as `FfmpegPcmSourceNativeErrorLogTest` does.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class WitnessedFamilyDecodeEndLatchTest {

    private val frames = 64
    private val channels = 2
    private val bytesPerSample = 2

    /** Answers one read of [frames] frames flagged end-of-stream, then 0-frame end-of-stream reads. */
    private class Script(var reason: Int) {
        var reads = 0
        var seeks = 0
    }

    private lateinit var script: Script
    private val server = MockWebServer()
    private val registry = StreamHandleRegistry()

    @Before
    fun install() {
        script = Script(FfmpegNativeBridge.END_REASON_SHAPE_CHANGED)
        FfmpegNativeBridge.decodeCallsForTest = object : FfmpegNativeBridge.DecodeCalls {
            override fun readFrames(handle: Long, maxFrames: Int): FfmpegNativeReadResult {
                val n = if (script.reads++ == 0) minOf(frames, maxFrames) else 0
                return FfmpegNativeReadResult(FloatArray(n * channels), n, endOfStream = true)
            }
            override fun readFramesInteger(handle: Long, maxFrames: Int): FfmpegNativeIntegerReadResult {
                val n = if (script.reads++ == 0) minOf(frames, maxFrames) else 0
                return FfmpegNativeIntegerReadResult(
                    ByteArray(n * channels * bytesPerSample), n, 48_000, channels, 16, bytesPerSample, 0L, true,
                )
            }
            override fun seekToFrame(handle: Long, framePosition: Long): Boolean { script.seeks++; return true }
            override fun endReason(handle: Long): Int = script.reason
        }
        HereticalBridge.decodeCallsForTest = object : HereticalBridge.DecodeCalls {
            override fun readFrames(handle: Long, maxFrames: Int): HereticalFloatResult {
                val n = if (script.reads++ == 0) minOf(frames, maxFrames) else 0
                return HereticalFloatResult(FloatArray(n * channels), n, endOfStream = true)
            }
            override fun readFramesInteger(handle: Long, maxFrames: Int): HereticalIntegerResult {
                val n = if (script.reads++ == 0) minOf(frames, maxFrames) else 0
                return HereticalIntegerResult(
                    ByteArray(n * channels * bytesPerSample), n, 48_000, channels, 16, bytesPerSample, 0L, true,
                )
            }
            override fun seekToFrame(handle: Long, framePosition: Long): Boolean { script.seeks++; return true }
            override fun endReason(handle: Long): Int = script.reason
        }
        server.start()
    }

    @After
    fun uninstall() {
        FfmpegNativeBridge.decodeCallsForTest = null
        HereticalBridge.decodeCallsForTest = null
        server.shutdown()
    }

    private fun plant(source: Any, handleField: String) {
        fun field(name: String) = generateSequence<Class<*>>(source.javaClass) { it.superclass }
            .firstNotNullOf { c -> runCatching { c.getDeclaredField(name) }.getOrNull() }
            .apply { isAccessible = true }
        (field(handleField).get(source) as AtomicLong).set(1L)
        field("_channelCount").setInt(source, channels)
        field("_totalFrames").setLong(source, 10_000L)
        runCatching { field("_bytesPerSample") }.getOrNull()?.setInt(source, bytesPerSample)
    }

    private fun stream(): NetworkInputStream {
        server.enqueue(MockResponse().setBody("data").setResponseCode(200))
        val outcome = NetworkInputStream.open(url = server.url("/t.ac3").toString(), client = OkHttpClient())
        check(outcome is StreamOpenOutcome.Success)
        return outcome.stream
    }

    private val uri = Uri.parse("content://com.example.nonexistent/t.ac3")
    private val context get() = RuntimeEnvironment.getApplication()

    /** One drive: [read] returns the frames delivered, [exhausted]/[seek] are the source's own. */
    private fun drive(
        name: String,
        witness: DecodeEndWitness,
        read: () -> Int,
        exhausted: () -> Boolean,
        seek: (Long) -> Unit,
    ) {
        script.reads = 0
        script.reason = FfmpegNativeBridge.END_REASON_SHAPE_CHANGED
        assertEquals("$name: the frames before the change are delivered", frames, read())
        assertTrue("$name: the source is exhausted at the change", exhausted())
        assertTrue("$name: the reason is read on the end-of-stream edge", witness.endedAtShapeChange)
        assertEquals("$name: a read after the latch stays at the end, no throw", 0, read())
        assertTrue("$name: still exhausted", exhausted())

        seek(0L)
        assertFalse("$name: a seek clears exhaustion", exhausted())
        assertFalse("$name: a seek clears the reason", witness.endedAtShapeChange)

        script.reads = 0
        script.reason = FfmpegNativeBridge.END_REASON_NONE
        assertEquals(frames, read())
        assertTrue("$name: exhausted at a natural end", exhausted())
        assertFalse("$name: a natural end carries no reason", witness.endedAtShapeChange)
    }

    private fun driveFloat(name: String, s: SeekablePcmSource) {
        val buf = FloatArray(4_096 * channels)
        drive(name, s as DecodeEndWitness, { s.readInterleaved(buf, 4_096) }, { s.isExhausted }, { s.seekTo(it) })
    }

    private fun driveBytes(name: String, s: SeekablePcmByteSource) {
        val buf = ByteArray(4_096 * channels * bytesPerSample)
        drive(name, s as DecodeEndWitness, { s.readBytes(buf, 4_096) }, { s.isExhausted }, { s.seekTo(it) })
    }

    // TA1: the sacred float source (FfmpegPcmSource) through a scripted read that ends at a change of shape; asserts the
    //      frames before it arrive, exhaustion, the reason, no throw on the next read, and the seek's clearing of both.
    // TA2: the producer's EOS latch (frames == 0 && isExhausted) ends the track instead of retrying a 0-frame read forever.
    // TA3: campaign_rite_of_the_witnessed_family.md §3.3.3 / §5; Concillium item 5.
    @Test
    fun `sacred float source`() {
        val s = FfmpegPcmSource(context, uri)
        plant(s, "nativeHandle")
        driveFloat("FfmpegPcmSource", s)
    }

    // TA1-TA3: as above, the sacred integer source (FfmpegIntegerPcmSource).
    @Test
    fun `sacred integer source`() {
        val s = FfmpegIntegerPcmSource(context, uri)
        plant(s, "nativeHandle")
        driveBytes("FfmpegIntegerPcmSource", s)
    }

    // TA1-TA3: as above, the heretical float source.
    @Test
    fun `heretical float source`() {
        val s = HereticalFfmpegPcmSource(context, uri)
        plant(s, "nativeHandle")
        val buf = FloatArray(4_096 * channels)
        val f: HereticalFloatSource = s
        drive("heretical FfmpegPcmSource", s, { f.readInterleaved(buf, 4_096) }, { f.isExhausted }, { f.seekTo(it) })
    }

    // TA1-TA3: as above, the heretical integer source.
    @Test
    fun `heretical integer source`() {
        val s = HereticalFfmpegIntegerPcmSource(context, uri)
        plant(s, "nativeHandle")
        val buf = ByteArray(4_096 * channels * bytesPerSample)
        val b: HereticalByteSource = s
        drive("heretical FfmpegIntegerPcmSource", s, { b.readBytes(buf, 4_096) }, { b.isExhausted }, { b.seekTo(it) })
    }

    // TA1-TA3: as above, the HTTP float stream source.
    @Test
    fun `http float stream source`() {
        val s = HttpPcmStreamSource(stream(), registry)
        plant(s, "decoderHandle")
        driveFloat("HttpPcmStreamSource", s)
    }

    // TA1-TA3: as above, the HTTP integer stream source.
    @Test
    fun `http integer stream source`() {
        val s = HttpIntegerStreamSource(stream(), registry)
        plant(s, "decoderHandle")
        driveBytes("HttpIntegerStreamSource", s)
    }
}
