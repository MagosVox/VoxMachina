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

package com.voxmachinaaudio.player.heretical.source

import android.content.Context
import android.media.MediaCodec
import android.media.MediaCrypto
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.view.Surface
import androidx.test.core.app.ApplicationProvider
import com.voxmachinaaudio.player.heretical.session.CUT_SENTENCE
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow

private const val FRAMES_PER_SAMPLE = 100

/** A container's samples by their timestamps in microseconds; each holds 100 stereo 16-bit frames counting on from the last. */
@Implements(MediaExtractor::class)
class ScriptedExtractor {
    var times = LongArray(0)
    /** Where set, the samples that follow a seek, in place of the ones found by time. */
    var afterSeek: LongArray? = null
    private var at = 0

    @Implementation
    fun readSampleData(buffer: ByteBuffer, offset: Int): Int {
        if (at >= times.size) return -1
        buffer.order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until FRAMES_PER_SAMPLE) {
            val v = (at * FRAMES_PER_SAMPLE + i + 1).toShort()
            buffer.putShort(offset + i * 4, v)
            buffer.putShort(offset + i * 4 + 2, v)
        }
        return FRAMES_PER_SAMPLE * 4
    }

    @Implementation
    fun getSampleTime(): Long = if (at < times.size) times[at] else -1L

    @Implementation
    fun advance(): Boolean {
        at++
        return at < times.size
    }

    @Implementation
    fun seekTo(timeUs: Long, mode: Int) {
        afterSeek?.let {
            times = it
            at = 0
            return
        }
        at = times.indexOfFirst { it >= timeUs }.let { if (it < 0) times.size else it }
    }

    @Implementation
    fun setDataSource(context: Context, uri: Uri, headers: Map<String, String>?) {
        times = opening
    }

    @Implementation
    fun getTrackCount(): Int = 1

    @Implementation
    fun getTrackFormat(index: Int): MediaFormat = MediaFormat().apply {
        setString(MediaFormat.KEY_MIME, openingMime)
        if (openingBitrate > 0) setInteger(MediaFormat.KEY_BIT_RATE, openingBitrate)
        setInteger(MediaFormat.KEY_SAMPLE_RATE, 48_000)
        setInteger(MediaFormat.KEY_CHANNEL_COUNT, 2)
        setLong(MediaFormat.KEY_DURATION, 60_000_000L)
    }

    @Implementation
    fun selectTrack(index: Int) {}

    @Implementation
    fun release() {}

    companion object {
        /** The samples of the next container opened by address. */
        var opening = LongArray(0)
        var openingMime = "audio/flac"
        var openingBitrate = 0
    }
}

/**
 * A decoder that echoes its input. It keeps two buffers in flight until the end is queued, and then answers
 * "try again" [STALLS] times before it gives them up, as a real one does while it finishes.
 */
@Implements(MediaCodec::class)
class ScriptedCodec {
    private class Out(val data: ByteArray, val pts: Long, val flags: Int)

    private val input = ByteBuffer.allocate(FRAMES_PER_SAMPLE * 4)
    private val queued = ArrayDeque<Out>()
    private var ended = false
    private var stalls = STALLS

    @Implementation
    fun dequeueInputBuffer(timeoutUs: Long): Int = 0

    @Implementation
    fun getInputBuffer(index: Int): ByteBuffer = input

    @Implementation
    fun queueInputBuffer(index: Int, offset: Int, size: Int, presentationTimeUs: Long, flags: Int) {
        queued.add(Out(input.array().copyOfRange(offset, offset + size), presentationTimeUs, flags))
        if (flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) ended = true
    }

    @Implementation
    fun dequeueOutputBuffer(info: MediaCodec.BufferInfo, timeoutUs: Long): Int {
        if (!ended && queued.size <= 2) return MediaCodec.INFO_TRY_AGAIN_LATER
        if (ended && stalls > 0) {
            stalls--
            return MediaCodec.INFO_TRY_AGAIN_LATER
        }
        val head = queued.firstOrNull() ?: return MediaCodec.INFO_TRY_AGAIN_LATER
        info.set(0, head.data.size, head.pts, head.flags)
        return 0
    }

    @Implementation
    fun getOutputBuffer(index: Int): ByteBuffer = ByteBuffer.wrap(queued.first().data.copyOf())

    @Implementation
    fun releaseOutputBuffer(index: Int, render: Boolean) {
        queued.removeFirst()
    }

    @Implementation
    fun flush() {
        queued.clear()
        ended = false
        stalls = STALLS
    }

    @Implementation
    fun configure(format: MediaFormat?, surface: Surface?, crypto: MediaCrypto?, flags: Int) {}

    @Implementation
    fun start() {}

    @Implementation
    fun stop() {}

    @Implementation
    fun release() {}

    private companion object {
        const val STALLS = 5
    }
}

/**
 * A network stream that ends short of its length is a lost connection, not the end of the song. The extractor and the
 * codec are scripted; the source is real. Times are in seconds, the margin is five.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], shadows = [ScriptedExtractor::class, ScriptedCodec::class])
class MediaExtractorStreamCutTest {

    private val extractors = ArrayList<MediaExtractor>()

    private fun seconds(from: Int, to: Int) = LongArray(to - from + 1) { (from + it) * 1_000_000L }

    /** [extractorMs] and [catalogMs] are the two stated lengths, -1 for one that is not stated. */
    private fun source(
        times: LongArray, extractorMs: Long, catalogMs: Long, network: Boolean = true, mime: String = "audio/flac", bitrate: Int = 0,
    ): MediaExtractorPcmSource {
        val extractor = MediaExtractor().also { extractors += it }
        Shadow.extract<ScriptedExtractor>(extractor).times = times
        val codec = MediaCodec.createDecoderByType("audio/flac")
        return MediaExtractorPcmSource(
            sampleRateHz = 48_000, channelCount = 2, sourceBitDepth = 16, extractor = extractor, codec = codec,
            trackDurationUs = if (extractorMs < 0) -1L else extractorMs * 1000L,
            networkStream = network,
            firstSampleUs = times.firstOrNull() ?: 0L,
            bitrateBps = bitrate,
            mimeType = mime,
        ).also { it.catalogDurationMs = catalogMs }
    }

    private class Drained(val left: FloatArray, val zeroReads: Int, val failure: IOException?)

    private fun drain(source: MediaExtractorPcmSource): Drained {
        val buffer = FloatArray(4096 * 2)
        val left = ArrayList<Float>()
        var zeros = 0
        repeat(2_000) {
            if (source.isExhausted) return Drained(left.toFloatArray(), zeros, null)
            val n = try {
                source.readInterleaved(buffer, 4096)
            } catch (e: IOException) {
                return Drained(left.toFloatArray(), zeros, e)
            }
            if (n == 0 && !source.isExhausted) zeros++
            for (i in 0 until n) left.add(buffer[i * 2])
        }
        throw AssertionError("the source neither ended nor failed")
    }

    private fun counted(first: Int, samples: Int) =
        FloatArray(samples * FRAMES_PER_SAMPLE) { (first * FRAMES_PER_SAMPLE + it + 1) / 32768f }

    private fun assertCut(label: String, source: MediaExtractorPcmSource, d: Drained) {
        assertNotNull("$label: a cut is raised", d.failure)
        assertEquals("$label: the sentence", CUT_SENTENCE, d.failure!!.message)
        assertTrue("$label: the failure is typed", d.failure.javaClass != IOException::class.java)
        assertFalse("$label: a cut source is not exhausted", source.isExhausted)
    }

    private fun assertEnded(label: String, d: Drained) {
        assertNull("$label: nothing raised", d.failure)
    }

    /**
     * TA1: a 60 s stream that stops at 40 s: all 41 samples are read once in order, no read answers zero while the codec
     *   finishes, then the typed failure.
     * TA2: everything that arrived is heard, then the lost connection is said.
     * TA3: local contract: the decoder is drained before the failure.
     * Breaks caught: the cut read as the end; a zero read (which ends a session as completed); frames lost in the codec.
     */
    @Test
    fun `a stream short of both lengths gives every frame and then fails`() {
        val s = source(seconds(0, 40), 60_000, 60_000)
        val d = drain(s)
        assertArrayEquals(counted(0, 41), d.left, 0f)
        assertEquals("zero reads", 0, d.zeroReads)
        assertCut("cut", s, d)
    }

    /**
     * TA1: last sample at 40 s: more than five seconds short of both lengths is a cut; exactly five, or within five of
     *   either one, is not.
     * TA2: a length that is only a little off never stops a song with a connection error.
     * TA3: local contract: both lengths must say the stream is short.
     * Breaks caught: one length deciding alone, or the margin off by its boundary.
     */
    @Test
    fun `both lengths must exceed the margin`() {
        for ((extractor, catalog) in listOf(45_001L to 45_001L, 60_000L to 45_001L)) {
            val s = source(seconds(0, 40), extractor, catalog)
            assertCut("$extractor and $catalog", s, drain(s))
        }
        for ((extractor, catalog) in listOf(45_000L to 45_000L, 45_000L to 60_000L, 60_000L to 45_000L)) {
            val d = drain(source(seconds(0, 40), extractor, catalog))
            assertEnded("$extractor and $catalog", d)
            assertArrayEquals(counted(0, 41), d.left, 0f)
        }
    }

    /**
     * TA1: a stream stopping 20 s short with one length not stated, or from a local file, ends as a song does; so does a
     *   network stream that reaches its end.
     * TA2: only a network song with two stated lengths can report a lost connection.
     * TA3: local contract: unknown lengths and local files are as before.
     * Breaks caught: a local file or a stream without a length stopping with a network error.
     */
    @Test
    fun `unknown length, local file and true end raise nothing`() {
        assertEnded("no extractor length", drain(source(seconds(0, 40), -1, 60_000)))
        assertEnded("no catalog length", drain(source(seconds(0, 40), 60_000, -1)))
        assertEnded("local file", drain(source(seconds(0, 40), 60_000, 60_000, network = false)))
        val d = drain(source(seconds(0, 58), 60_000, 60_000))
        assertEnded("true end", d)
        assertArrayEquals(counted(0, 59), d.left, 0f)
    }

    /**
     * TA1: timestamps starting at 30 s, length 60 s, last at 58 s: 28 s of 60 arrived, a cut. Timestamps 30 to 87 s are a
     *   true end.
     * TA2: a stream whose clock does not start at zero is judged by how much of it arrived.
     * TA3: local contract: the last time is measured from the first sample's.
     * Breaks caught: the raw timestamp compared with the length.
     */
    @Test
    fun `times are measured from the first sample`() {
        val s = source(seconds(30, 58), 60_000, 60_000)
        assertCut("starts at 30 s", s, drain(s))
        assertEnded("starts at 30 s, whole", drain(source(seconds(30, 87), 60_000, 60_000)))
    }

    /**
     * TA1: opened by address, samples 30 to 58 s of a 60 s track: over http and https it is cut; from a content address it
     *   ends.
     * TA2: only a song from the network reports a lost connection, whatever time its stream starts at.
     * TA3: local contract: the address and the first sample's time are read at open.
     * Breaks caught: the network mark or the first time not handed to the source.
     */
    @Test
    fun `open reads the network address and the first sample time`() {
        ScriptedExtractor.opening = seconds(30, 58)
        fun opened(address: String) = MediaExtractorPcmSource.open(ApplicationProvider.getApplicationContext(), address)!!
            .also { it.catalogDurationMs = 60_000 }
        for (address in listOf("http://server/a.flac", "https://server/a.flac")) {
            val s = opened(address)
            assertCut(address, s, drain(s))
        }
        assertEnded("content", drain(opened("content://media/1")))
    }

    // ── MPEG audio whose duration is estimated from its bytes ─────────────────────────────
    //
    // Each scripted sample holds 400 bytes: at 3200 bit/s one second of the estimate. The times advance 0.6 s a sample.

    private fun short(from: Int, samples: Int) = LongArray(samples) { from * 1_000_000L + it * 600_000L }

    private fun estimated(samples: Int, mime: String = "audio/mpeg", bitrate: Int = 3200) =
        source(short(0, samples), 61_000, 61_000, mime = mime, bitrate = bitrate)

    private fun seeked(source: MediaExtractorPcmSource, samples: Int): MediaExtractorPcmSource {
        Shadow.extract<ScriptedExtractor>(extractors.last()).afterSeek = short(20, samples)
        source.seekTo(20L * 48_000)
        return source
    }

    /**
     * TA1: an MP3 estimated at 61 s whose times end at 36 s with all 61 s worth of bytes fed ends normally; so does the same
     *   file played from a seek to 20 s (41 samples left, times ending at 44 s).
     * TA2: a whole MP3 with a too-long estimate finishes as a song, not as a lost connection.
     * TA3: local contract: bytes that reach the estimated length mean the file arrived.
     * Breaks caught: the time shortfall alone deciding, or the seek target left out of the byte position.
     */
    @Test
    fun `an mpeg file with all its bytes ends normally`() {
        val whole = drain(estimated(61))
        assertEnded("from the start", whole)
        assertArrayEquals(counted(0, 61), whole.left, 0f)
        assertEnded("after a seek", drain(seeked(estimated(61), 41)))
    }

    /**
     * TA1: the same file stopping after 30 of its 61 samples is cut, from the start and after a seek to 20 s.
     * TA2: a dropped MP3 stream still says so.
     * TA3: local contract: bytes short of the estimate and times short of the lengths are a cut.
     * Breaks caught: every MPEG stream exempted, or bytes from before a seek counted again.
     */
    @Test
    fun `an mpeg file cut halfway fails`() {
        val s = estimated(30)
        assertCut("from the start", s, drain(s))
        val after = seeked(estimated(61), 10)
        assertCut("after a seek", after, drain(after))
    }

    /**
     * TA1: an MP3 of exactly 61 s whose bytes run to 82 s when its times stop at 40 s is cut.
     * TA2: a variable bitrate file with a stated length still reports a drop late in the song.
     * TA3: local contract: only bytes near the duration, on either side, show the file whole.
     * Breaks caught: the byte test made one-sided.
     */
    @Test
    fun `bytes past an exact duration do not excuse a cut`() {
        val s = source(seconds(0, 40), 61_000, 61_000, mime = "audio/mpeg", bitrate = 1600)
        assertCut("82 s of bytes against 61 s", s, drain(s))
    }

    /**
     * TA1: the figures that excuse an MP3 do not excuse FLAC, nor an MP3 with no stated bitrate.
     * TA2: other formats report a dropped stream as before.
     * TA3: local contract: the byte test is for MPEG audio with a bitrate.
     * Breaks caught: the test applied to every format, or a division by a zero bitrate.
     */
    @Test
    fun `another format or no bitrate is judged by time alone`() {
        val flac = estimated(61, mime = "audio/flac")
        assertCut("flac", flac, drain(flac))
        val unrated = estimated(61, bitrate = 0)
        assertCut("no bitrate", unrated, drain(unrated))
    }

    /**
     * TA1: opened by address, the container's MIME type and bitrate reach the cut test.
     * TA2: the exemption works for a real opened stream.
     * TA3: local contract: both are read at open.
     * Breaks caught: either figure not handed to the source.
     */
    @Test
    fun `open hands over the mime type and bitrate`() {
        ScriptedExtractor.openingBitrate = 3200
        fun opened() = MediaExtractorPcmSource.open(ApplicationProvider.getApplicationContext(), "http://server/a")!!
            .also { it.catalogDurationMs = 60_000 }
        try {
            // The container states 60 s; 60 samples are 60 s of bytes, their times ending at 35.4 s.
            ScriptedExtractor.opening = short(0, 60)
            ScriptedExtractor.openingMime = "audio/mpeg"
            opened().let { assertEnded("mpeg", drain(it)) }
            ScriptedExtractor.openingMime = "audio/flac"
            opened().let { assertCut("flac", it, drain(it)) }
        } finally {
            ScriptedExtractor.openingMime = "audio/flac"
            ScriptedExtractor.openingBitrate = 0
        }
    }

    /**
     * TA1: ten hours of bytes give exactly ten hours, and a byte count whose plain product would overflow stays exact.
     * TA2: a very long file is judged like a short one.
     * TA3: local contract of bytePositionUs.
     * Breaks caught: the multiplication overflowing, or the remainder dropped.
     */
    @Test
    fun `the byte position does not overflow`() {
        assertEquals(36_000_000_000L, MediaExtractorPcmSource.bytePositionUs(0L, 1_440_000_000L, 320_000))
        assertEquals(36_000_000_025L, MediaExtractorPcmSource.bytePositionUs(0L, 1_440_000_001L, 320_000))
        assertEquals(2_000_000_000_007L, MediaExtractorPcmSource.bytePositionUs(7L, 2_000_000_000_000L, 8_000_000))
    }

    // ── The margin on long songs: five seconds or 2% of the extractor's duration, the larger ──────────

    /** A stream of [durationMs] whose samples stop at [lastMs]. */
    private fun stopping(lastMs: Long, durationMs: Long, catalogMs: Long = durationMs) =
        source(longArrayOf(0L, lastMs * 500L, lastMs * 1000L), durationMs, catalogMs)

    /**
     * TA1: a one-hour stream, sought to the middle, whose last sample is 14 s short ends normally; 80 s short it fails.
     * TA2: a long MP3 whose times drift after a seek finishes as a song; a real drop is still reported.
     * TA3: local contract: the margin grows with the length, 72 s on an hour.
     * Breaks caught: a flat five-second margin, or no cut ever raised on a long song.
     */
    @Test
    fun `an hour long stream has a margin of its length`() {
        val half = 1_800_000L
        for ((short, cut) in listOf(14_000L to false, 80_000L to true)) {
            val s = stopping(3_600_000L - short, 3_600_000L)
            s.seekTo(half / 1000L * 48_000L)
            val d = drain(s)
            if (cut) assertCut("$short ms short", s, d) else assertEnded("$short ms short", d)
        }
    }

    /**
     * TA1: at 4 minutes, where 2% is under five seconds, 5.000 s short ends and 5.001 s fails.
     * TA2: an ordinary song is judged as before.
     * TA3: local contract: five seconds is the least margin.
     * Breaks caught: the percentage replacing the floor.
     */
    @Test
    fun `a four minute stream keeps the five second margin`() {
        assertEnded("5.000 s short", drain(stopping(235_000L, 240_000L)))
        val s = stopping(234_999L, 240_000L)
        assertCut("5.001 s short", s, drain(s))
    }

    /**
     * TA1: at 1000 s the margin is 20 s for both lengths: exactly 20 s short ends, 20.001 s fails, and a catalog length
     *   only 19.5 s past the last sample ends.
     * TA2: a long song reports a drop only past its margin.
     * TA3: local contract: the same margin for both comparisons.
     * Breaks caught: the margin's boundary moved, or the catalog comparison left at five seconds.
     */
    @Test
    fun `both sides of the two percent boundary`() {
        assertEnded("20.000 s short", drain(stopping(980_000L, 1_000_000L)))
        val s = stopping(979_999L, 1_000_000L)
        assertCut("20.001 s short", s, drain(s))
        assertEnded("catalog 19.5 s short", drain(stopping(979_500L, 1_000_000L, catalogMs = 999_000L)))
    }

    /**
     * TA1: a stream with no sample at all: the first read fails, never a zero read. After a seek the point sought stands
     *   for the last time: a seek to 10 s past the data is a cut, a seek to 58 s of 60 is not.
     * TA2: a stream that drops before its first byte says so; seeking to the very end does not.
     * TA3: local contract: before any sample the last time is the seek target, 0 at open.
     * Breaks caught: an empty stream completing, or a seek near the end reported as a lost connection.
     */
    @Test
    fun `before any sample the seek target stands for the time`() {
        val atOpen = source(LongArray(0), 60_000, 60_000)
        val d = drain(atOpen)
        assertEquals("zero reads", 0, d.zeroReads)
        assertCut("at open", atOpen, d)

        val early = source(seconds(0, 5), 60_000, 60_000)
        early.seekTo(10L * 48_000)
        assertCut("seek to 10 s", early, drain(early))

        val late = source(seconds(0, 40), 60_000, 60_000)
        late.seekTo(58L * 48_000)
        assertEnded("seek to 58 s", drain(late))
    }

    /**
     * TA1: a seek to 20 s then a stop at 40 s is still a cut; a seek back after a cut reads again from the start.
     * TA2: seeking does not hide a dropped connection, and after one the song can be played again.
     * TA3: local contract: a seek clears the cut.
     * Breaks caught: the cut lost by a seek, or latched across one.
     */
    @Test
    fun `a cut after a seek is raised and a seek clears a cut`() {
        val s = source(seconds(0, 40), 60_000, 60_000)
        s.seekTo(20L * 48_000)
        val d = drain(s)
        assertArrayEquals(counted(20, 21), d.left, 0f)
        assertCut("after a seek", s, d)

        s.seekTo(0L)
        val again = drain(s)
        assertArrayEquals(counted(0, 41), again.left, 0f)
        assertCut("the second play", s, again)
    }
}
