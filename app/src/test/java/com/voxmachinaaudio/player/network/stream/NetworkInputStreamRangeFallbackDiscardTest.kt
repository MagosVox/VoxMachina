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

package com.voxmachinaaudio.player.network.stream

import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Positional-truth contract for the range-unsupported seek fallback — Rite of
 * the Risen Wire, Gate 6 (The Seamless Voice), stream-mechanics clave, item 1.
 *
 * **The defect this pins closed.** [NetworkInputStream.seek] on an HTTP 200
 * fallback (server ignored the Range header) used to swap in a body positioned
 * at byte 0 and return normally, while its KDoc delegated pre-offset discarding
 * to "the caller" — but the only caller, [StreamHandleBridge.streamHandleSeek],
 * reported `position == offset` to FFmpeg unconditionally and discarded
 * nothing. FFmpeg's byte bookkeeping desynced: garbled audio, or playback
 * landing at 0 while the seek bar showed the target.
 *
 * **The cure under test:** [NetworkInputStream.seek] itself discards exactly
 * `byteOffset` bytes from the fallback body before returning, so on ANY normal
 * seek return the next read delivers the byte at the target offset — the same
 * positional contract a 206 response provides. The discard is chunked,
 * close-interruptible (IOException out of seek → bridge sentinel `-1L`), and an
 * EOF before the offset is the typed [NetworkInputStream.RangeNotSatisfiableException].
 */
class NetworkInputStreamRangeFallbackDiscardTest {

    private lateinit var server: MockWebServer
    private lateinit var client: OkHttpClient

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        client = OkHttpClient.Builder()
            .connectTimeout(2, TimeUnit.SECONDS)
            .readTimeout(2, TimeUnit.SECONDS)
            .writeTimeout(2, TimeUnit.SECONDS)
            .build()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun openStream(initialBody: String): NetworkInputStream {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "audio/flac")
                .setBody(initialBody),
        )
        val outcome = NetworkInputStream.open(server.url("/track.flac").toString(), client)
        check(outcome is StreamOpenOutcome.Success) { "Expected Success, got $outcome" }
        return outcome.stream
    }

    // ------------------------------------------------------------------------
    // Positional truth: bytes after a 200-fallback seek start at the target.
    // ------------------------------------------------------------------------

    @Test
    fun `seek with 200 fallback delivers bytes starting at the target offset`() {
        val resource = "ABCDEFGHIJKLMNOPQRST" // 20 bytes
        val stream = openStream(resource)
        // Fallback: server ignores Range and re-serves the full resource at 200.
        server.enqueue(MockResponse().setResponseCode(200).setBody(resource))

        stream.seek(5L)

        assertTrue("rangeUnsupported must be set by the 200 fallback", stream.rangeUnsupported)
        val bytes = stream.readBytes()
        stream.close()
        assertEquals(
            "post-seek reads must start at the target offset — the pre-offset bytes " +
                "of the fallback body are discarded inside seek(), never delivered",
            "FGHIJKLMNOPQRST",
            bytes.toString(Charsets.UTF_8),
        )
    }

    @Test
    fun `bridge reports position equal to offset only after the discard has run — reader sees target bytes`() {
        val resource = "0123456789abcdefghij" // 20 bytes
        val stream = openStream(resource)
        server.enqueue(MockResponse().setResponseCode(200).setBody(resource))

        val registry = StreamHandleRegistry()
        StreamHandleBridge.setRegistry(registry)
        val handle = registry.register(stream)
        try {
            val position = StreamHandleBridge.streamHandleSeek(handle, 10L, 0 /* SEEK_SET */)
            assertEquals("bridge must report the seek target as the new position", 10L, position)

            val buf = ByteArray(10)
            var total = 0
            while (total < buf.size) {
                val n = StreamHandleBridge.streamHandleRead(handle, buf, total, buf.size - total)
                if (n <= 0) break
                total += n
            }
            assertEquals(
                "the byte stream FFmpeg reads after a reported position=10 must BE the " +
                    "bytes at offset 10 — positional truth, no bookkeeping desync",
                "abcdefghij",
                String(buf, 0, total, Charsets.UTF_8),
            )
        } finally {
            registry.unregister(handle)
            stream.close()
        }
    }

    // ------------------------------------------------------------------------
    // EOF before offset: typed refusal, same class as an HTTP 416 answer.
    // ------------------------------------------------------------------------

    @Test
    fun `fallback body shorter than the offset throws RangeNotSatisfiableException`() {
        val stream = openStream("ABCDEFGHIJ")
        // Fallback body has only 10 bytes; the seek targets 50.
        server.enqueue(MockResponse().setResponseCode(200).setBody("ABCDEFGHIJ"))

        var thrown: IOException? = null
        try {
            stream.seek(50L)
        } catch (e: IOException) {
            thrown = e
        }
        stream.close()

        assertNotNull("seek beyond the fallback body's end must throw", thrown)
        assertTrue(
            "expected RangeNotSatisfiableException (offset beyond resource end — the " +
                "range-unsupported analog of HTTP 416) but got ${thrown?.javaClass?.simpleName}",
            thrown is NetworkInputStream.RangeNotSatisfiableException,
        )
    }

    /**
     * TA1 (what tested): Advances [NetworkInputStream.currentPosition] to a
     *   non-zero value via an ordinary read, then seeks to an offset beyond
     *   the length of a range-unsupported (HTTP 200) fallback body — the
     *   discard hits EOF before consuming the requested offset and
     *   [NetworkInputStream.RangeNotSatisfiableException] is thrown. Asserts
     *   [NetworkInputStream.currentPosition] AFTER that throw equals the
     *   fallback body's true length (the bytes actually consumed by the
     *   discard), NOT the stale pre-seek position and NOT the requested
     *   offset.
     *
     * TA2 (user-observable): [StreamHandleBridge.streamHandleTell] reads
     *   [NetworkInputStream.currentPosition] directly (Rite of the Sightless
     *   Decoder, Gate 1) — libFLAC's tell callback trusts this value as "the
     *   position of the next byte to be read". A stale value here desyncs
     *   libFLAC's own byte bookkeeping from the stream's real cursor, which
     *   corrupts a subsequent seek/read pairing (garbled audio or a decode
     *   stall) rather than merely failing the one seek that hit the
     *   resource's true end.
     *
     * TA3 (semantics): Pins the [issueRangeRequestAndSwap] 200-fallback
     *   branch's every-exit-path positional-honesty cure: `position` is set
     *   to the fallback body's TRUE position (`0L`) at the swap, then
     *   [discardExactly] advances it byte-for-byte as it consumes the
     *   discard — so a discard that throws partway (body ends before the
     *   requested offset) leaves `position` reflecting bytes genuinely
     *   consumed, never the value latched before the seek was issued. A test
     *   written against the pre-cure code — which left `position` at its
     *   stale pre-seek value on this exact throw path — fails this
     *   assertion; the cured code passes it.
     */
    @Test
    fun `seek to offset beyond a range-unsupported truncated body leaves currentPosition honest, not stale`() {
        val fallbackBody = "ABCDEFGHIJ" // 10 bytes — shorter than the seek target below.
        val stream = openStream("XYZ0123456789") // 13-byte initial body.

        // Advance position to a known non-zero, non-fallback-length value via an
        // ordinary read on the initial body — this is the STALE value the
        // pre-cure code would have left `currentPosition` frozen at.
        val primer = ByteArray(4)
        val primed = stream.read(primer, 0, primer.size)
        assertEquals("priming read must consume the requested 4 bytes", 4, primed)
        val stalePreSeekPosition = stream.currentPosition
        assertEquals(
            "sanity: position after the priming read is 4",
            4L,
            stalePreSeekPosition,
        )

        // Fallback: server ignores Range and re-serves a body SHORTER than the
        // seek target — the discard loop will hit EOF before reaching offset 50.
        server.enqueue(MockResponse().setResponseCode(200).setBody(fallbackBody))

        var thrown: IOException? = null
        try {
            stream.seek(50L)
        } catch (e: IOException) {
            thrown = e
        }

        assertTrue(
            "expected RangeNotSatisfiableException but got ${thrown?.javaClass?.simpleName}",
            thrown is NetworkInputStream.RangeNotSatisfiableException,
        )
        assertEquals(
            "currentPosition after the failed discard must equal the fallback body's " +
                "true length (${fallbackBody.length} bytes actually consumed) — the real " +
                "cursor of the now-installed fallback stream, not the requested offset (50) " +
                "and not the stale pre-seek position ($stalePreSeekPosition) a pre-cure " +
                "implementation would have left in place",
            fallbackBody.length.toLong(),
            stream.currentPosition,
        )
        stream.close()
    }

    // ------------------------------------------------------------------------
    // Close-mid-discard: bounded, interruptible; bridge maps to -1L.
    // ------------------------------------------------------------------------

    @Test
    fun `close during the fallback discard unblocks seek with IOException and the bridge returns the error sentinel`() {
        // Initial open: normal small body.
        val openResponse = MockResponse()
            .setResponseCode(200)
            .setHeader("Content-Type", "audio/flac")
            .setBody("ABCDEFGHIJ")
        // Fallback: 200 with a large chunked body throttled to a crawl — the
        // discard loop parks in a chunk read long before reaching the offset.
        // Chunked transfer (no Content-Length) avoids OkHttp's drain-on-close
        // AsyncTimeout collision, same rationale as NetworkInputStreamTest's
        // close-while-blocked-read test.
        server.dispatcher = object : Dispatcher() {
            private var requestIndex = 0
            override fun dispatch(request: RecordedRequest): MockResponse {
                val index = synchronized(this) { requestIndex++ }
                return if (index == 0) {
                    openResponse
                } else {
                    MockResponse()
                        .setResponseCode(200)
                        .setChunkedBody("x".repeat(1024 * 1024), 1)
                        .throttleBody(1L, 10L, TimeUnit.MINUTES)
                }
            }
        }

        val outcome = NetworkInputStream.open(server.url("/track.flac").toString(), client)
        assertTrue("Expected Success but got $outcome", outcome is StreamOpenOutcome.Success)
        val stream = (outcome as StreamOpenOutcome.Success).stream

        val registry = StreamHandleRegistry()
        StreamHandleBridge.setRegistry(registry)
        val handle = registry.register(stream)

        val seekStarted = CountDownLatch(1)
        val bridgeResult = AtomicReference<Long?>(null)
        val seekThread = Thread {
            seekStarted.countDown()
            // Through the REAL bridge entrypoint: the IOException the discard
            // surfaces must be caught there and fold to the -1L sentinel —
            // FFmpeg refuses the seek rather than reading a lied-about position.
            bridgeResult.set(StreamHandleBridge.streamHandleSeek(handle, 512L * 1024L, 0))
        }
        seekThread.isDaemon = true
        seekThread.start()

        assertTrue("seek thread did not start within 2 s", seekStarted.await(2, TimeUnit.SECONDS))
        // Let the seek get past the HTTP exchange and park inside the throttled
        // discard loop (first throttled byte arrives immediately; the second is
        // 10 minutes out).
        Thread.sleep(300)

        stream.close()

        seekThread.join(3000)
        try {
            assertTrue("seek thread did not terminate within 3 s of close()", !seekThread.isAlive)
            assertEquals(
                "close-mid-discard must fold to the bridge's -1L seek-failure sentinel",
                -1L,
                bridgeResult.get(),
            )
        } finally {
            registry.unregister(handle)
        }
    }
}
