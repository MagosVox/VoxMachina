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
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException

/**
 * Unit tests for [StreamHandleBridge].
 *
 * SNC Campaign II Gate 1 — Amendment AQ.
 *
 * These tests exercise the Kotlin-side bridge logic directly — no native FFmpeg
 * library is required. [StreamHandleBridge.streamHandleRead] and
 * [StreamHandleBridge.streamHandleSeek] are regular `@JvmStatic` Kotlin methods
 * called directly in tests to verify:
 * - Correct byte delegation to [NetworkInputStream.read].
 * - EOF sentinel passthrough (-1 → -1).
 * - Error sentinel on unknown handle (-2 for read, -1L for seek).
 * - Throwable catching — no exception escapes the bridge (I12).
 * - SEEK_SET delegation maps return correctly.
 * - Unsupported whence returns -1L without throwing.
 *
 * Integration tests (MockWebServer-served FLAC + actual FFmpeg native decode) are
 * deferred to Gate 4 hardware validation, as JVM unit test runs cannot load the
 * native shared library. See campaign doc §Gate 1 deliverable 9.
 */
class StreamHandleBridgeTest {

    private lateinit var server: MockWebServer
    private lateinit var registry: StreamHandleRegistry
    private val client = OkHttpClient()

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        registry = StreamHandleRegistry()
        StreamHandleBridge.setRegistry(registry)
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun openStream(body: String = "hello world"): NetworkInputStream {
        server.enqueue(MockResponse().setBody(body).setResponseCode(200))
        val url = server.url("/track.flac").toString()
        val outcome = NetworkInputStream.open(url = url, client = client)
        check(outcome is StreamOpenOutcome.Success) { "Expected Success, got $outcome" }
        return outcome.stream
    }

    // -----------------------------------------------------------------------
    // Unknown handle
    // -----------------------------------------------------------------------

    @Test
    fun `streamHandleRead with unknown handle returns error sentinel`() {
        val buf = ByteArray(16)
        val result = StreamHandleBridge.streamHandleRead(999_999L, buf, 0, 16)
        assertEquals("Expected error sentinel -2 for unknown handle", -2, result)
    }

    @Test
    fun `streamHandleSeek with unknown handle returns error sentinel`() {
        val result = StreamHandleBridge.streamHandleSeek(999_999L, 0L, 0)
        assertEquals("Expected error sentinel -1L for unknown handle", -1L, result)
    }

    // -----------------------------------------------------------------------
    // Normal read path
    // -----------------------------------------------------------------------

    @Test
    fun `streamHandleRead returns bytes from NetworkInputStream`() {
        val body = "FLAC-data-here"
        val stream = openStream(body)
        val handle = registry.register(stream)
        try {
            val buf = ByteArray(body.length)
            var totalRead = 0
            while (totalRead < body.length) {
                val n = StreamHandleBridge.streamHandleRead(handle, buf, totalRead, body.length - totalRead)
                if (n <= 0) break
                totalRead += n
            }
            assertTrue("Should have read at least 1 byte", totalRead > 0)
            val read = String(buf, 0, totalRead, Charsets.UTF_8)
            assertTrue("Read data should start with expected body prefix",
                body.startsWith(read) || read.startsWith(body.substring(0, minOf(read.length, body.length))))
        } finally {
            registry.unregister(handle)
            stream.close()
        }
    }

    @Test
    fun `streamHandleRead after EOF returns negative one`() {
        val body = "tiny"
        val stream = openStream(body)
        val handle = registry.register(stream)
        try {
            val buf = ByteArray(64)
            // Drain body completely
            var result: Int
            do {
                result = StreamHandleBridge.streamHandleRead(handle, buf, 0, 64)
            } while (result > 0)
            // Next read should return -1 (EOF)
            val eof = StreamHandleBridge.streamHandleRead(handle, buf, 0, 64)
            assertEquals("Expected EOF sentinel -1", -1, eof)
        } finally {
            registry.unregister(handle)
            stream.close()
        }
    }

    // -----------------------------------------------------------------------
    // Seek path
    // -----------------------------------------------------------------------

    @Test
    fun `streamHandleSeek SEEK_SET zero on fresh stream returns zero (no-op path)`() {
        val stream = openStream()
        val handle = registry.register(stream)
        try {
            // Seek to 0 on a freshly opened stream is a NetworkInputStream no-op.
            // The call must not throw; StreamHandleBridge returns the offset (0L).
            val result = StreamHandleBridge.streamHandleSeek(handle, 0L, 0 /* SEEK_SET */)
            assertEquals("Seek to 0 should return 0", 0L, result)
        } finally {
            registry.unregister(handle)
            stream.close()
        }
    }

    @Test
    fun `streamHandleSeek unsupported whence returns error sentinel`() {
        val stream = openStream()
        val handle = registry.register(stream)
        try {
            val seekCur = StreamHandleBridge.streamHandleSeek(handle, 100L, 1 /* SEEK_CUR */)
            assertEquals("SEEK_CUR should return -1L", -1L, seekCur)

            val seekEnd = StreamHandleBridge.streamHandleSeek(handle, -10L, 2 /* SEEK_END */)
            assertEquals("SEEK_END should return -1L", -1L, seekEnd)
        } finally {
            registry.unregister(handle)
            stream.close()
        }
    }

    @Test
    fun `streamHandleSeek on closed stream returns error sentinel without throwing`() {
        val stream = openStream()
        val handle = registry.register(stream)
        // Close the stream — NetworkInputStream.seek will throw IOException("NetworkInputStream is closed")
        stream.close()
        // Bridge must catch the IOException and return -1L (not propagate)
        val result = StreamHandleBridge.streamHandleSeek(handle, 50L, 0 /* SEEK_SET */)
        assertEquals("Closed stream seek should return error sentinel -1L", -1L, result)
        registry.unregister(handle)
    }

    // -----------------------------------------------------------------------
    // Throwable-catching contract (I12)
    // -----------------------------------------------------------------------

    @Test
    fun `streamHandleRead catches Throwable and returns error sentinel`() {
        // Set registry to one that always throws on lookup
        val throwingRegistry = object : StreamHandleRegistry() {
            override fun lookup(handle: Long): NetworkInputStream? {
                throw RuntimeException("injected fault")
            }
        }
        StreamHandleBridge.setRegistry(throwingRegistry)
        try {
            val buf = ByteArray(16)
            // Must NOT throw — must return -2
            val result = StreamHandleBridge.streamHandleRead(42L, buf, 0, 16)
            assertEquals("Expected error sentinel -2 on thrown exception", -2, result)
        } finally {
            // Restore real registry
            StreamHandleBridge.setRegistry(registry)
        }
    }

    @Test
    fun `streamHandleSeek catches Throwable and returns error sentinel`() {
        val throwingRegistry = object : StreamHandleRegistry() {
            override fun lookup(handle: Long): NetworkInputStream? {
                throw RuntimeException("injected fault")
            }
        }
        StreamHandleBridge.setRegistry(throwingRegistry)
        try {
            val result = StreamHandleBridge.streamHandleSeek(42L, 0L, 0)
            assertEquals("Expected error sentinel -1L on thrown exception", -1L, result)
        } finally {
            StreamHandleBridge.setRegistry(registry)
        }
    }

    // -----------------------------------------------------------------------
    // streamHandleTell / streamHandleLength / streamHandleEof —
    // Rite of the Sightless Decoder, Gate 1 (libFLAC init_stream callbacks).
    // -----------------------------------------------------------------------

    @Test
    fun `streamHandleTell with unknown handle returns error sentinel`() {
        val result = StreamHandleBridge.streamHandleTell(999_999L)
        assertEquals("Expected error sentinel -1L for unknown handle", -1L, result)
    }

    @Test
    fun `streamHandleLength with unknown handle returns error sentinel`() {
        val result = StreamHandleBridge.streamHandleLength(999_999L)
        assertEquals("Expected error sentinel -1L for unknown handle", -1L, result)
    }

    /**
     * TA1 (what tested): Calls [StreamHandleBridge.streamHandleEof] with a handle that
     *   was never registered (registry miss); asserts the return value is `false`.
     *
     * TA2 (user-observable): A stream teardown race (decoder shutting down, or a
     *   caller bug that passes a stale handle) must never truncate playback — the
     *   track keeps decoding to its true end instead of stopping early on a
     *   fabricated EOF the bridge invented from an error condition.
     *
     * TA3 (semantics): Preserves BD-I3 (`memory/proposed/campaign_rite_of_the_sightless_decoder.md`
     *   §4) — EOF must never be falsely `true`. Cure 1: a registry miss defers to the
     *   read callback's own `-1`/`-2` sentinels rather than fabricating a positive EOF;
     *   `false` is the ONE safe value on every error/miss path for this callback,
     *   unlike its four siblings which map error/miss to a distinct hard-error sentinel.
     */
    @Test
    fun `streamHandleEof with unknown handle defers to read authority, returns false`() {
        val result = StreamHandleBridge.streamHandleEof(999_999L)
        assertEquals("Expected false (deferral) for unknown handle — EOF is read-driven", false, result)
    }

    @Test
    fun `streamHandleTell reflects NetworkInputStream currentPosition`() {
        val body = "0123456789"
        val stream = openStream(body)
        val handle = registry.register(stream)
        try {
            assertEquals("Fresh stream position is 0", 0L, StreamHandleBridge.streamHandleTell(handle))
            val buf = ByteArray(4)
            val n = stream.read(buf, 0, 4)
            assertTrue("Expected to read some bytes", n > 0)
            assertEquals(
                "Tell must track position advanced by read()",
                n.toLong(),
                StreamHandleBridge.streamHandleTell(handle),
            )
        } finally {
            registry.unregister(handle)
            stream.close()
        }
    }

    @Test
    fun `streamHandleLength reflects Content-Length when present`() {
        val body = "FLAC-length-fixture"
        val stream = openStream(body)
        val handle = registry.register(stream)
        try {
            assertEquals(
                "MockWebServer sets Content-Length for a String body",
                body.length.toLong(),
                StreamHandleBridge.streamHandleLength(handle),
            )
        } finally {
            registry.unregister(handle)
            stream.close()
        }
    }

    /**
     * TA1 (what tested): Calls [StreamHandleBridge.streamHandleEof] on a freshly opened
     *   stream (asserts `false`), then fully drains the body via
     *   [StreamHandleBridge.streamHandleRead] until it returns non-positive, then calls
     *   [StreamHandleBridge.streamHandleEof] again and asserts it is STILL `false` even
     *   though the body's `Content-Length` has been fully consumed.
     *
     * TA2 (user-observable): The eof callback never independently declares a track over —
     *   only the read callback's own end-of-body signal does. A server whose declared
     *   `Content-Length` understates the real byte count (a silent on-the-fly transcode,
     *   or a proxy estimating length from the source file) cannot cause the last seconds
     *   of a track to be cut off, because this callback never asserts EOF from position
     *   vs. declared length.
     *
     * TA3 (semantics): Preserves BD-I3 (`memory/proposed/campaign_rite_of_the_sightless_decoder.md`
     *   §4) — Cure 1(b): EOF is read-driven, never size-driven. Before this cure,
     *   [NetworkInputStream.atEndOfStream] computed `position >= openContentLength`,
     *   which could fire `true` on an understated `Content-Length` before the real body
     *   ended, truncating audio via libFLAC's read-before-eof-check short-circuit. This
     *   test pins the cure: reaching the declared length no longer flips this to `true`.
     */
    @Test
    fun `streamHandleEof stays false through and past full body drain -- read-driven, not size-driven`() {
        val body = "tiny-eof-fixture"
        val stream = openStream(body)
        val handle = registry.register(stream)
        try {
            assertEquals(
                "A fresh stream with bytes remaining must not report EOF",
                false,
                StreamHandleBridge.streamHandleEof(handle),
            )
            val buf = ByteArray(64)
            var totalRead = 0
            while (totalRead < body.length) {
                val n = StreamHandleBridge.streamHandleRead(handle, buf, 0, 64)
                if (n <= 0) break
                totalRead += n
            }
            assertEquals(
                "EOF is read-driven (Cure 1) -- reaching the declared Content-Length must " +
                    "NOT flip this to true; only the read callback's own -1 is authoritative",
                false,
                StreamHandleBridge.streamHandleEof(handle),
            )
        } finally {
            registry.unregister(handle)
            stream.close()
        }
    }

    /**
     * TA1 (what tested): Fully drains a stream's body via
     *   [StreamHandleBridge.streamHandleRead] until it returns a positive count is no
     *   longer possible, then asserts the NEXT [StreamHandleBridge.streamHandleRead]
     *   call returns `-1` — the read callback's own genuine-EOF sentinel — proving the
     *   read callback (not the eof callback) is the authoritative EOF signal libFLAC's
     *   native `read_callback_` ultimately relies on once the eof callback has deferred.
     *
     * TA2 (user-observable): A track plays to its true final byte and then stops
     *   cleanly — the decoder learns "no more audio" from the actual end of the HTTP
     *   body being reached, not from a declared length that might be wrong.
     *
     * TA3 (semantics): Preserves BD-I3 (`memory/proposed/campaign_rite_of_the_sightless_decoder.md`
     *   §4) — Cure 1: with the eof callback deferring (always `false`), this is the
     *   ONLY path that can legitimately end a libFLAC network decode; this test pins
     *   that the authoritative path still functions after Cure 1's changes.
     */
    @Test
    fun `streamHandleRead returns -1 at true body EOF -- the authoritative EOF signal post-Cure-1`() {
        val body = "tiny-eof-fixture"
        val stream = openStream(body)
        val handle = registry.register(stream)
        try {
            val buf = ByteArray(64)
            var totalRead = 0
            while (totalRead < body.length) {
                val n = StreamHandleBridge.streamHandleRead(handle, buf, 0, 64)
                if (n <= 0) break
                totalRead += n
            }
            assertEquals("Full body must have been read", body.length, totalRead)
            val eofRead = StreamHandleBridge.streamHandleRead(handle, buf, 0, 64)
            assertEquals(
                "The read callback's -1 is the sole authoritative EOF signal (Cure 1)",
                -1,
                eofRead,
            )
        } finally {
            registry.unregister(handle)
            stream.close()
        }
    }

    @Test
    fun `streamHandleTell catches Throwable and returns error sentinel`() {
        val throwingRegistry = object : StreamHandleRegistry() {
            override fun lookup(handle: Long): NetworkInputStream? {
                throw RuntimeException("injected fault")
            }
        }
        StreamHandleBridge.setRegistry(throwingRegistry)
        try {
            val result = StreamHandleBridge.streamHandleTell(42L)
            assertEquals("Expected error sentinel -1L on thrown exception", -1L, result)
        } finally {
            StreamHandleBridge.setRegistry(registry)
        }
    }

    @Test
    fun `streamHandleLength catches Throwable and returns error sentinel`() {
        val throwingRegistry = object : StreamHandleRegistry() {
            override fun lookup(handle: Long): NetworkInputStream? {
                throw RuntimeException("injected fault")
            }
        }
        StreamHandleBridge.setRegistry(throwingRegistry)
        try {
            val result = StreamHandleBridge.streamHandleLength(42L)
            assertEquals("Expected error sentinel -1L on thrown exception", -1L, result)
        } finally {
            StreamHandleBridge.setRegistry(registry)
        }
    }

    /**
     * TA1 (what tested): Injects a [StreamHandleRegistry] whose `lookup` always throws
     *   [RuntimeException], then calls [StreamHandleBridge.streamHandleEof]; asserts the
     *   call does not propagate the exception (I12) and returns `false`.
     *
     * TA2 (user-observable): An internal fault in the registry lookup (a bug, or a race
     *   during teardown) must never masquerade as "track finished" — the decode loop is
     *   left to discover the real state via the read callback rather than being told a
     *   fabricated EOF that could cut audio short.
     *
     * TA3 (semantics): Preserves BD-I3 (`memory/proposed/campaign_rite_of_the_sightless_decoder.md`
     *   §4) and the I12 Throwable-catching contract together — Cure 1: an exception on
     *   this callback's path now maps to `false` (defer), not `true` (fabricate EOF),
     *   matching the registry-miss branch's cure in the same method.
     */
    @Test
    fun `streamHandleEof catches Throwable and defers, returns false`() {
        val throwingRegistry = object : StreamHandleRegistry() {
            override fun lookup(handle: Long): NetworkInputStream? {
                throw RuntimeException("injected fault")
            }
        }
        StreamHandleBridge.setRegistry(throwingRegistry)
        try {
            val result = StreamHandleBridge.streamHandleEof(42L)
            assertEquals("Expected deferral (false) on thrown exception -- EOF is read-driven", false, result)
        } finally {
            StreamHandleBridge.setRegistry(registry)
        }
    }
}
