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

import com.voxmachinaaudio.player.data.db.AttestationSource
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.util.Collections
import java.util.concurrent.TimeUnit

/**
 * Rite of the Counted Links (lock §3 item 12, F5 "Refuse full answers"): [NetworkInputStream]'s strict seek, reached by
 * the new [StreamHandleBridge] method, on a mock server.
 *
 * - A 206 behaves as today's seek: the body swapped at the offset, the range witness, one SeekRangeRequest.
 * - A 200 is refused before the body swap: the new call cancelled, then its response closed, so no unread body is
 *   drained (a throttled 8 MB body would take minutes to drain); the old body still reads from the old position;
 *   rangeUnsupported and hasSeekedSinceOpen stay false; no SeekUnsupported, no fallback witness, nothing discarded.
 * - At offset 0 a 200 is the bytes asked for: a strict seek to 0 answered by a 200 swaps and reads from byte 0, with no
 *   latch and no witness; and it keeps today's zero-offset no-op.
 *
 * The strict seek's names are held in [STRICT_SEEK] and [BRIDGE_STRICT_SEEK] and reached by reflection, so this file
 * compiles whatever the strict seek returns (Unit and an IOException on refusal, or a Boolean) and names one place to
 * change; the bridge method's JNI signature is pinned by [StreamHandleBridgeSignaturePinTest].
 * hasSeekedSinceOpen is private: it is observed through what it guards, whether a later seek(0) at position 0 issues
 * a request.
 */
class NetworkInputStreamStrictSeekTest {

    companion object {
        /** NetworkInputStream's strict seek (one Long parameter, the byte offset). */
        const val STRICT_SEEK = "seekStrict"

        /** StreamHandleBridge's strict seek: (handle: Long, offset: Long): Long, the offset or -1. */
        const val BRIDGE_STRICT_SEEK = "streamHandleSeekStrict"
    }

    private lateinit var server: MockWebServer
    private lateinit var client: OkHttpClient
    private val canceled = Collections.synchronizedList(mutableListOf<String>())

    private class RecordingSink : NetworkInputStream.RangeWitnessSink {
        val witnesses = Collections.synchronizedList(mutableListOf<Pair<Boolean, AttestationSource>>())
        override fun onRangeWitness(rangeSupported: Boolean, attestationSource: AttestationSource) {
            witnesses.add(rangeSupported to attestationSource)
        }
    }

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        client = OkHttpClient.Builder()
            .connectTimeout(2, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.SECONDS)
            .writeTimeout(2, TimeUnit.SECONDS)
            .eventListener(object : EventListener() {
                override fun canceled(call: Call) {
                    canceled.add(call.request().header("Range") ?: "<no range>")
                }
            })
            .build()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private val resource = "0123456789ABCDEFGHIJ" // 20 bytes

    private fun open(sink: RecordingSink? = null, publisher: StreamDiagnosticsPublisher? = null): NetworkInputStream {
        server.enqueue(MockResponse().setResponseCode(200).setHeader("Content-Type", "audio/ogg").setBody(resource))
        val outcome = NetworkInputStream.open(
            server.url("/chained.ogg").toString(), client, publisher, rangeWitnessSink = sink,
        )
        check(outcome is StreamOpenOutcome.Success) { "Expected Success, got $outcome" }
        return outcome.stream
    }

    private fun strictMethod(): Method =
        NetworkInputStream::class.java.methods.firstOrNull {
            (it.name == STRICT_SEEK || it.name.startsWith("$STRICT_SEEK$")) &&
                it.parameterTypes.contentEquals(arrayOf(Long::class.javaPrimitiveType))
        } ?: throw AssertionError("NetworkInputStream has no strict seek named $STRICT_SEEK(Long)")

    /** The strict seek; true when it accepted (returned normally, and not false or -1), false when it refused. */
    private fun strictSeek(stream: NetworkInputStream, offset: Long): Boolean = try {
        when (val r = strictMethod().invoke(stream, offset)) {
            is Boolean -> r
            is Long -> r >= 0L
            else -> true
        }
    } catch (e: InvocationTargetException) {
        if (e.targetException is IOException) false else throw e.targetException
    }

    private fun bridgeStrictSeek(handle: Long, offset: Long): Long {
        val m = StreamHandleBridge::class.java.getMethod(
            BRIDGE_STRICT_SEEK, Long::class.javaPrimitiveType, Long::class.javaPrimitiveType,
        )
        return m.invoke(null, handle, offset) as Long
    }

    private fun NetworkInputStream.readAll(): String = readBytes().toString(Charsets.UTF_8)

    private fun NetworkInputStream.readN(n: Int): String {
        val buf = ByteArray(n)
        var total = 0
        while (total < n) {
            val got = read(buf, total, n - total)
            if (got <= 0) break
            total += got
        }
        return String(buf, 0, total, Charsets.UTF_8)
    }

    /** A 200 whose 8 MB body arrives at 16 KB/s: draining it would take over eight minutes. */
    private fun throttledFull200(): MockResponse =
        MockResponse().setResponseCode(200).setBody(Buffer().write(ByteArray(8 * 1024 * 1024) { 'z'.code.toByte() }))
            .throttleBody(16 * 1024, 1, TimeUnit.SECONDS)

    /** Collects the publisher's events around [block] (subscribe before emit, as NetworkInputStreamSeekEventEmissionTest). */
    private fun eventsDuring(publisher: StreamDiagnosticsPublisher, block: () -> Unit): List<StreamDiagnosticEvent> {
        val events = Collections.synchronizedList(mutableListOf<StreamDiagnosticEvent>())
        runBlocking {
            val job = launch { publisher.events.collect { events.add(it) } }
            delay(20)
            block()
            delay(100)
            job.cancel()
            job.join()
        }
        return events.toList()
    }

    // TA1: a strict seek answered 206 (Content-Range bytes 7-19/20) swaps the body at the offset: the next read is the
    //      byte at 7; the live-probe witness is written once, one SeekRangeRequest(7) is emitted and no SeekUnsupported;
    //      rangeUnsupported stays false.
    // TA2: the wrapper's tail check and resume on a server that honours Range reach the bytes they ask for.
    // TA3: lock §3 item 12 ("It is today's seek with one difference"; "a strict seek emits SeekRangeRequest").
    @Test
    fun `a 206 behaves as today's seek`() {
        val sink = RecordingSink()
        val publisher = StreamDiagnosticsPublisher()
        val stream = open(sink, publisher)
        server.enqueue(
            MockResponse().setResponseCode(206).setHeader("Content-Range", "bytes 7-19/20").setBody(resource.substring(7)),
        )
        var accepted = false
        val events = eventsDuring(publisher) { accepted = strictSeek(stream, 7L) }
        assertTrue("a 206 is accepted", accepted)
        assertEquals(7L, stream.currentPosition)
        assertEquals("789ABCDEFGHIJ", stream.readAll())
        assertFalse(stream.rangeUnsupported)
        assertEquals(listOf(true to AttestationSource.LIVE_PROBE), sink.witnesses.toList())
        assertEquals(1, events.count { it is StreamDiagnosticEvent.SeekRangeRequest })
        assertEquals(0, events.count { it is StreamDiagnosticEvent.SeekUnsupported })
        server.takeRequest() // the open
        assertEquals("Range sent", "bytes=7-", server.takeRequest().getHeader("Range"))
        stream.close()
    }

    // TA1: after reading 3 bytes, a strict seek to 10 answered by a 200 with a throttled 8 MB body is refused within 5 s
    //      (draining would take minutes): the new call is cancelled; the old body still reads from byte 3;
    //      rangeUnsupported stays false; no witness; one SeekRangeRequest and no SeekUnsupported.
    // TA2: a server that ignores Range costs one abandoned request at the open and the file plays as today: no
    //      download of the whole file, no stream displaced, no "range unsupported" state carried into playback.
    // TA3: lock §3 item 12 (F5): "a 200 is refused ... before the body swap, by cancelling the new call and then closing
    //      its response ... A refusal keeps the old body and position, latches neither ..., emits no SeekUnsupported,
    //      writes no fallback witness and discards nothing".
    @Test
    fun `a 200 is refused before the swap, the call cancelled, the old body kept`() {
        val sink = RecordingSink()
        val publisher = StreamDiagnosticsPublisher()
        val stream = open(sink, publisher)
        assertEquals("012", stream.readN(3))
        server.enqueue(throttledFull200())
        var accepted = true
        var elapsedMs = 0L
        val events = eventsDuring(publisher) {
            val t0 = System.nanoTime()
            accepted = strictSeek(stream, 10L)
            elapsedMs = (System.nanoTime() - t0) / 1_000_000
        }
        assertFalse("a 200 to a strict seek is refused", accepted)
        assertTrue("refused without draining the body (took $elapsedMs ms)", elapsedMs < 5_000)
        assertEquals("the new call was cancelled", listOf("bytes=10-"), canceled.toList())
        assertEquals("the old position is kept", 3L, stream.currentPosition)
        assertEquals("the old body still reads from the old position", "3456789ABCDEFGHIJ", stream.readAll())
        assertFalse("rangeUnsupported is not latched", stream.rangeUnsupported)
        assertTrue("no fallback witness", sink.witnesses.isEmpty())
        assertEquals(1, events.count { it is StreamDiagnosticEvent.SeekRangeRequest })
        assertEquals("no SeekUnsupported", 0, events.count { it is StreamDiagnosticEvent.SeekUnsupported })
        stream.close()
    }

    // TA1: on a fresh stream (position 0, nothing read), a strict seek to 10 answered 200 is refused; a following
    //      seek(0) issues no request (the zero-offset no-op still holds) and the first read is byte 0 of the old body.
    // TA2: the refused tail check leaves the stream exactly as the open left it, so FFmpeg's open proceeds as on base.
    // TA3: lock §3 item 12: a refusal "latches neither rangeUnsupported nor hasSeekedSinceOpen".
    @Test
    fun `a refused 200 latches neither rangeUnsupported nor hasSeekedSinceOpen`() {
        val stream = open()
        server.enqueue(throttledFull200())
        assertFalse(strictSeek(stream, 10L))
        val requestsAfterRefusal = server.requestCount
        stream.seek(0L)
        assertEquals("seek(0) at position 0 is still a no-op: hasSeekedSinceOpen not latched", requestsAfterRefusal, server.requestCount)
        assertFalse(stream.rangeUnsupported)
        assertEquals(resource, stream.readAll())
        stream.close()
    }

    // TA1: after reading 5 bytes, a strict seek to 0 answered by a 200 (the full body) is accepted: the next read is
    //      byte 0; rangeUnsupported stays false; no witness; no SeekUnsupported.
    // TA2: a server that answers bytes=0- in full (many do) still lets the wrapper return to the start after a walk
    //      fault, so the file plays by today's path instead of failing.
    // TA3: lock §3 item 12: "At offset 0 a 200 is the bytes asked for, so a strict seek to 0 accepts it: it swaps the
    //      body in at position 0, with no discard, no latch and no witness".
    @Test
    fun `a strict seek to 0 answered by a 200 swaps and reads from byte 0 with no latch`() {
        val sink = RecordingSink()
        val publisher = StreamDiagnosticsPublisher()
        val stream = open(sink, publisher)
        assertEquals("01234", stream.readN(5))
        server.enqueue(MockResponse().setResponseCode(200).setBody(resource))
        var accepted = false
        val events = eventsDuring(publisher) { accepted = strictSeek(stream, 0L) }
        assertTrue(accepted)
        assertEquals(0L, stream.currentPosition)
        assertEquals(resource, stream.readAll())
        assertFalse(stream.rangeUnsupported)
        assertTrue("no witness", sink.witnesses.isEmpty())
        assertEquals(0, events.count { it is StreamDiagnosticEvent.SeekUnsupported })
        stream.close()
    }

    // TA1: on a fresh stream, a strict seek to 0 issues no request (today's zero-offset no-op kept).
    // TA2: the wrapper's return to the start before any read costs nothing.
    // TA3: lock §3 item 12: "and it keeps today's zero-offset no-op".
    @Test
    fun `a strict seek to 0 on a fresh stream is a no-op`() {
        val stream = open()
        val before = server.requestCount
        assertTrue(strictSeek(stream, 0L))
        assertEquals(before, server.requestCount)
        assertEquals(resource, stream.readAll())
        stream.close()
    }

    // TA1: through StreamHandleBridge's strict seek: a 206 returns the offset; a later 200 returns -1 and
    //      streamHandleTell still reports the old position; a 416 returns -1 and the position is kept.
    // TA2: the native tail check reads a refusal as -1 and compares streamHandleTell with the prefix end.
    // TA3: lock §3 items 12-13 ("one new StreamHandleBridge method"; "the wrapper compares streamHandleTell with the
    //      prefix end").
    @Test
    fun `the bridge strict seek returns the offset on a 206 and -1 on a refused 200 or a 416, the position kept`() {
        val stream = open()
        val registry = StreamHandleRegistry()
        StreamHandleBridge.setRegistry(registry)
        val handle = registry.register(stream)
        try {
            server.enqueue(
                MockResponse().setResponseCode(206).setHeader("Content-Range", "bytes 4-19/20").setBody(resource.substring(4)),
            )
            assertEquals(4L, bridgeStrictSeek(handle, 4L))
            assertEquals(4L, StreamHandleBridge.streamHandleTell(handle))

            server.enqueue(throttledFull200())
            assertEquals(-1L, bridgeStrictSeek(handle, 12L))
            assertEquals("a refused 200 keeps the position", 4L, StreamHandleBridge.streamHandleTell(handle))

            server.enqueue(MockResponse().setResponseCode(416))
            assertEquals(-1L, bridgeStrictSeek(handle, 20L))
            assertEquals("a 416 keeps the position", 4L, StreamHandleBridge.streamHandleTell(handle))
            assertFalse(stream.rangeUnsupported)
            assertEquals("456789ABCDEFGHIJ", stream.readAll())
        } finally {
            registry.unregister(handle)
            stream.close()
        }
    }
}
