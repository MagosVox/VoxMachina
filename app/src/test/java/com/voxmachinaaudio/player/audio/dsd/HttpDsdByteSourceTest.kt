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

package com.voxmachinaaudio.player.audio.dsd

import com.voxmachinaaudio.player.network.stream.NetworkInputStream
import com.voxmachinaaudio.player.network.stream.StreamOpenOutcome
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Unit tests for [HttpDsdByteSource].
 *
 * **Rite of the Unbrokered Byte, Gate B rewrite** (`memory/proposed/campaign_rite_of_the_unbrokered_byte.md`
 * §3/§9): [HttpDsdByteSource.openAndPosition] no longer trusts a `dataOffset` a
 * sibling probe connection parsed and seeks the render connection there — it runs
 * the SAME forward-only container parser directly against the render connection's
 * own delivered bytes, from byte 0, and REFUSES ([DsdSelfWitnessRefusedException])
 * when those bytes do not conform to the expected DSD container. Every fixture in
 * this file therefore serves a genuine (minimal but spec-valid) DSF/DFF header
 * before its payload — a zeroed/arbitrary body is no longer a valid "clean DSD
 * stream" fixture; it is a fixture for the NEW refusal path.
 *
 * The pre-Gate-B Range-seek tests (`dataOffset`-triggered `Range:` requests) are
 * RETIRED — [openAndPosition] no longer issues a seek at all; positioning is now a
 * side effect of the forward parse consuming exactly the header bytes. The
 * "positioned at dataOffset exactly once, no double-discard" regression this file
 * used to prove via the 200-fallback Range path is re-proven below via positional
 * payload bytes (`payload[i] == i`) read immediately after a clean self-witness.
 *
 * Campaign III: Rite of the Pure Bitstream — WL-13, WL-16 (unaffected: isSeekable,
 * seekTo, close-idempotency, de-interleaving are all untouched by Gate B).
 */
class HttpDsdByteSourceTest {

    private lateinit var server: MockWebServer
    private lateinit var client: OkHttpClient

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        client = OkHttpClient.Builder()
            .callTimeout(5, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.SECONDS)
            .build()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    // ---- isSeekable = false (WL-16) ----

    @Test
    fun `isSeekable is always false`() {
        val payload = ByteArray(8192)
        server.enqueue(MockResponse().setBody(Buffer().write(validDsfHeaderBytes(dataPayloadSize = payload.size) + payload)))
        val url = server.url("/test.dsf").toString()

        val outcome = NetworkInputStream.open(url = url, client = client, publisher = null)
        assertTrue("Expected Success, got $outcome", outcome is StreamOpenOutcome.Success)
        val networkStream = (outcome as StreamOpenOutcome.Success).stream

        val streamInfo = dsfStreamInfo(dataSize = payload.size.toLong())
        val source = HttpDsdByteSource.openAndPosition(networkStream = networkStream, streamInfo = streamInfo)
        assertNotNull("openAndPosition should succeed against a well-formed DSF header", source)
        source!!
        assertFalse("isSeekable must be false for HTTP DSD sources (WL-16)", source.isSeekable)
        source.close()
    }

    // ---- seekTo is a no-op (WL-16) ----

    @Test
    fun `seekTo returns requested offset unchanged`() {
        val payload = ByteArray(8192)
        server.enqueue(MockResponse().setBody(Buffer().write(validDsfHeaderBytes(dataPayloadSize = payload.size) + payload)))
        val url = server.url("/test.dsf").toString()

        val outcome = NetworkInputStream.open(url = url, client = client, publisher = null)
        val networkStream = (outcome as StreamOpenOutcome.Success).stream
        val streamInfo = dsfStreamInfo(dataSize = payload.size.toLong())
        val source = HttpDsdByteSource.openAndPosition(networkStream = networkStream, streamInfo = streamInfo)!!

        // seekTo must return the requested offset unchanged — no-op per WL-16
        // (precedent: GeneratedDsdSilenceSource.seekTo returns its argument)
        assertEquals(0L, source.seekTo(0L))
        assertEquals(1024L, source.seekTo(1024L))
        assertEquals(999_999L, source.seekTo(999_999L))
        source.close()
    }

    // ---- close is idempotent ----

    @Test
    fun `close is idempotent -- double-close does not throw`() {
        val payload = ByteArray(8192)
        server.enqueue(MockResponse().setBody(Buffer().write(validDsfHeaderBytes(dataPayloadSize = payload.size) + payload)))
        val url = server.url("/test.dsf").toString()

        val outcome = NetworkInputStream.open(url = url, client = client, publisher = null)
        val networkStream = (outcome as StreamOpenOutcome.Success).stream
        val streamInfo = dsfStreamInfo(dataSize = payload.size.toLong())
        val source = HttpDsdByteSource.openAndPosition(networkStream = networkStream, streamInfo = streamInfo)!!

        source.close()
        source.close() // must not throw
    }

    // ---- Successful forward read ----

    @Test
    fun `readBytes returns correct channel count and dsdRate`() {
        val payload = ByteArray(8192)
        server.enqueue(MockResponse().setBody(Buffer().write(validDsfHeaderBytes(sampleRateHz = 2_822_400, dataPayloadSize = payload.size) + payload)))
        val url = server.url("/test.dsf").toString()

        val outcome = NetworkInputStream.open(url = url, client = client, publisher = null)
        val networkStream = (outcome as StreamOpenOutcome.Success).stream
        val streamInfo = dsfStreamInfo(sampleRateHz = 2_822_400L, dataSize = payload.size.toLong())
        val source = HttpDsdByteSource.openAndPosition(networkStream = networkStream, streamInfo = streamInfo)!!

        assertEquals(2, source.channelCount)
        assertEquals(2_822_400L, source.dsdRateHz)
        assertEquals(DsdRate.DSD64, source.dsdRate)
        assertFalse("Should not be exhausted before any reads", source.isExhausted)
        source.close()
    }

    @Test
    fun `readBytes produces data until exhaustion`() {
        // 4096 bytes per channel * 2 channels = 8192 DSD data bytes.
        // Using block-interleaved (DSF) mode with blockSize=4096.
        val blockSize = 4096
        val channelCount = 2
        val payload = ByteArray(blockSize * channelCount)
        server.enqueue(
            MockResponse().setBody(
                Buffer().write(validDsfHeaderBytes(blockSizePerChannel = blockSize, dataPayloadSize = payload.size) + payload),
            ),
        )
        val url = server.url("/test.dsf").toString()

        val outcome = NetworkInputStream.open(url = url, client = client, publisher = null)
        val networkStream = (outcome as StreamOpenOutcome.Success).stream
        val streamInfo = dsfStreamInfo(
            channelCount = channelCount,
            blockSizePerChannel = blockSize,
            dataSize = payload.size.toLong(),
            interleaveMode = DsdInterleaveMode.BLOCK_PER_CHANNEL,
        )
        val source = HttpDsdByteSource.openAndPosition(networkStream = networkStream, streamInfo = streamInfo)!!

        val output = ByteArray(blockSize * channelCount)
        var totalBytesPerChannel = 0
        var iterations = 0
        while (!source.isExhausted && iterations < 100) {
            val read = source.readBytes(output, blockSize)
            if (read == 0) break
            totalBytesPerChannel += read
            iterations++
        }

        assertTrue("Should have read at least some data, got $totalBytesPerChannel bytes/ch", totalBytesPerChannel > 0)
        assertTrue("Should reach exhaustion after reading all data", source.isExhausted)
        source.close()
    }

    // ---- DFF byte-interleaved path ----

    @Test
    fun `DFF byte-interleaved path opens correctly`() {
        val payload = ByteArray(8192)
        server.enqueue(
            MockResponse().setBody(
                Buffer().write(validDffHeaderBytes(sampleRateHz = 2_822_400L, dataPayloadSize = payload.size) + payload),
            ),
        )
        val url = server.url("/test.dff").toString()

        val outcome = NetworkInputStream.open(url = url, client = client, publisher = null)
        val networkStream = (outcome as StreamOpenOutcome.Success).stream
        val streamInfo = dffStreamInfo(sampleRateHz = 2_822_400L, dataSize = payload.size.toLong())

        val source = HttpDsdByteSource.openAndPosition(networkStream = networkStream, streamInfo = streamInfo)
        assertNotNull("DFF byte-interleaved source should open successfully against a well-formed header", source)
        source!!
        assertEquals(2, source.channelCount)
        assertFalse("isSeekable must be false for HTTP DSD sources", source.isSeekable)
        source.close()
    }

    // ========================================================================
    // Gate B — read-from-zero self-witness (Mandate #4 / regression)
    // ========================================================================

    /**
     * Mandate #4: a DSD render connection whose delivered bytes do NOT match the
     * expected container magic (server transcoded, or served garbage) is CAUGHT
     * by the forward self-witness — refused, never played, never seeked past.
     */
    @Test
    fun `openAndPosition throws DsdSelfWitnessRefusedException when delivered bytes do not match DSF magic`() {
        // Non-DSD bytes standing in for a transcoded/spoofed delivery — e.g. what a
        // Navidrome-class server serving FLAC bytes behind a DSD-advertised catalog
        // entry would actually deliver.
        val notDsf = "fLaC-not-really-dsd-audio-bytes-at-all".toByteArray(Charsets.US_ASCII)
        server.enqueue(MockResponse().setBody(Buffer().write(notDsf)))
        val url = server.url("/track.dsf").toString()

        val outcome = NetworkInputStream.open(url = url, client = client, publisher = null)
        val networkStream = (outcome as StreamOpenOutcome.Success).stream
        val streamInfo = dsfStreamInfo(dataSize = 1024L)

        val ex = try {
            HttpDsdByteSource.openAndPosition(networkStream = networkStream, streamInfo = streamInfo)
            null
        } catch (e: DsdSelfWitnessRefusedException) {
            e
        }
        assertNotNull("Expected DsdSelfWitnessRefusedException — non-DSF bytes must be refused, not admitted", ex)
        assertEquals("audio/dsf", ex!!.advertised)
        assertTrue("observed detail should carry the magic-mismatch evidence", ex.observed.isNotBlank())
    }

    @Test
    fun `openAndPosition throws DsdSelfWitnessRefusedException when delivered bytes do not match DFF magic`() {
        val notDff = "this-is-plain-pcm-bytes-not-a-dsdiff-file".toByteArray(Charsets.US_ASCII)
        server.enqueue(MockResponse().setBody(Buffer().write(notDff)))
        val url = server.url("/track.dff").toString()

        val outcome = NetworkInputStream.open(url = url, client = client, publisher = null)
        val networkStream = (outcome as StreamOpenOutcome.Success).stream
        val streamInfo = dffStreamInfo(dataSize = 1024L)

        val ex = try {
            HttpDsdByteSource.openAndPosition(networkStream = networkStream, streamInfo = streamInfo)
            null
        } catch (e: DsdSelfWitnessRefusedException) {
            e
        }
        assertNotNull("Expected DsdSelfWitnessRefusedException — non-DFF bytes must be refused, not admitted", ex)
        assertEquals("audio/dff", ex!!.advertised)
        assertTrue("observed detail should carry the magic-mismatch evidence", ex.observed.isNotBlank())
    }

    /**
     * Regression: a clean, well-formed DSF stream is ADMITTED and positioned
     * correctly at the first payload byte — proving read-from-zero positions
     * identically to the retired seek for a well-formed stream. Positional payload
     * bytes (`payload[i] == i`) make any off-by-N positioning error visible in the
     * first de-interleaved byte, mirroring the pre-Gate-B "positioned exactly once"
     * regression this file used to prove via the Range-seek 200-fallback path.
     *
     * Also doubles as the Gate B P0#1 compare-and-refuse "match" regression
     * (mandate (c)): the fixture's real channelCount/sampleRateHz/dataSize and
     * [dsfStreamInfo]'s classified values are identical by construction, proving
     * the common-case (matching probe/render) path is unchanged by the cure.
     */
    @Test
    fun `clean DSF stream is admitted and positioned exactly at the first payload byte`() {
        val payloadLen = 256
        val payload = ByteArray(payloadLen) { i -> i.toByte() }
        server.enqueue(MockResponse().setBody(Buffer().write(validDsfHeaderBytes(dataPayloadSize = payloadLen) + payload)))
        val url = server.url("/test.dsf").toString()

        val outcome = NetworkInputStream.open(url = url, client = client, publisher = null)
        val networkStream = (outcome as StreamOpenOutcome.Success).stream
        val streamInfo = dsfStreamInfo(blockSizePerChannel = 128, dataSize = payloadLen.toLong())

        val source = HttpDsdByteSource.openAndPosition(networkStream = networkStream, streamInfo = streamInfo)
        assertNotNull("Clean DSF must be admitted", source)
        source!!

        // Block-interleaved: ch0 gets payload[0..blockSize), ch1 gets payload[blockSize..2*blockSize).
        val output = ByteArray(2)
        val read = source.readBytes(output, 1)
        assertEquals(1, read)
        assertEquals(
            "First ch0 byte must be payload[0] — a positioning error would read header or offset bytes",
            0.toByte(),
            output[0],
        )
        source.close()
    }

    /**
     * Also doubles as the Gate B P0#1 compare-and-refuse "match" regression for
     * the DFF parser (mandate (c) sibling — see the DSF test's KDoc).
     */
    @Test
    fun `clean DFF stream is admitted and positioned exactly at the first payload byte`() {
        val payloadLen = 256
        val payload = ByteArray(payloadLen) { i -> i.toByte() }
        server.enqueue(MockResponse().setBody(Buffer().write(validDffHeaderBytes(dataPayloadSize = payloadLen) + payload)))
        val url = server.url("/test.dff").toString()

        val outcome = NetworkInputStream.open(url = url, client = client, publisher = null)
        val networkStream = (outcome as StreamOpenOutcome.Success).stream
        val streamInfo = dffStreamInfo(dataSize = payloadLen.toLong())

        val source = HttpDsdByteSource.openAndPosition(networkStream = networkStream, streamInfo = streamInfo)
        assertNotNull("Clean DFF must be admitted", source)
        source!!

        val bytesPerChannel = 8
        val output = ByteArray(bytesPerChannel * 2)
        val read = source.readBytes(output, bytesPerChannel)
        assertEquals(bytesPerChannel, read)
        // Byte-interleaved: ch0 gets payload[0], payload[2], ...; ch1 gets payload[1], payload[3], ...
        assertEquals("first ch0 byte must be payload[0]", 0.toByte(), output[0])
        assertEquals("first ch1 byte must be payload[1]", 1.toByte(), output[bytesPerChannel])
        source.close()
    }

    // ========================================================================
    // Gate B cure wave W-1 — P0#1 (Juris "THE CRUX"): compare-and-refuse.
    // The render's own parsed channelCount/sampleRateHz/dataSize must match the
    // classification basis (streamInfo) — a structurally valid but DIVERGENT
    // render connection (e.g. a load-balanced/flaky server whose second GET
    // returns a different-shaped stream) is refused, not silently admitted with
    // the wrong parameters.
    // ========================================================================

    /**
     * Mandate (a): the render connection delivers a genuinely valid DSF header,
     * but its channelCount diverges from the streamInfo the probe classified —
     * the exact Juris counterexample (probe=2ch, render=1ch would silently
     * de-interleave a mono bitstream into two queues, byte-misaligned corruption
     * fed straight to the decimator, if the render's own parse were discarded).
     */
    @Test
    fun `openAndPosition refuses when render channelCount contradicts the classified streamInfo`() {
        val payloadLen = 8192
        val payload = ByteArray(payloadLen)
        // Render delivers a genuinely valid, well-formed MONO DSF.
        server.enqueue(
            MockResponse().setBody(
                Buffer().write(validDsfHeaderBytes(channelCount = 1, dataPayloadSize = payloadLen) + payload),
            ),
        )
        val url = server.url("/track.dsf").toString()

        val outcome = NetworkInputStream.open(url = url, client = client, publisher = null)
        val networkStream = (outcome as StreamOpenOutcome.Success).stream
        // The PROBE classified this track as stereo — streamInfo (the session/regime
        // classification basis) says channelCount=2.
        val streamInfo = dsfStreamInfo(channelCount = 2, dataSize = payloadLen.toLong())

        val ex = try {
            HttpDsdByteSource.openAndPosition(networkStream = networkStream, streamInfo = streamInfo)
            null
        } catch (e: DsdSelfWitnessRefusedException) {
            e
        }
        assertNotNull(
            "A render connection whose own valid parse contradicts the classified channelCount " +
                "must be REFUSED, not admitted with the wrong (probe-inherited) channelCount",
            ex,
        )
        assertEquals("audio/dsf", ex!!.advertised)
        assertTrue(
            "observed detail must name the channelCount contradiction",
            ex.observed.contains("channelCount"),
        )
    }

    /**
     * Mandate (b): the render connection delivers a genuinely valid DFF header,
     * but its data-chunk size diverges from streamInfo.dataSize — the Juris
     * counterexample where remainingDataBytes would use the WRONG boundary,
     * reading trailing DIIN/COMT/ID3 metadata as audio (or truncating real
     * audio) if the render's own parse were discarded rather than consulted.
     */
    @Test
    fun `openAndPosition refuses when render dataSize contradicts the classified streamInfo`() {
        val payloadLen = 256
        val payload = ByteArray(payloadLen) { i -> i.toByte() }
        // Render's own data chunk genuinely declares dataPayloadSize=256.
        server.enqueue(
            MockResponse().setBody(
                Buffer().write(validDffHeaderBytes(dataPayloadSize = payloadLen) + payload),
            ),
        )
        val url = server.url("/track.dff").toString()

        val outcome = NetworkInputStream.open(url = url, client = client, publisher = null)
        val networkStream = (outcome as StreamOpenOutcome.Success).stream
        // The PROBE classified a DIFFERENT dataSize (e.g. a second, structurally
        // divergent GET from a load-balanced server).
        val streamInfo = dffStreamInfo(dataSize = (payloadLen * 2).toLong())

        val ex = try {
            HttpDsdByteSource.openAndPosition(networkStream = networkStream, streamInfo = streamInfo)
            null
        } catch (e: DsdSelfWitnessRefusedException) {
            e
        }
        assertNotNull(
            "A render connection whose own valid parse contradicts the classified dataSize " +
                "must be REFUSED, not admitted with the wrong (probe-inherited) data boundary",
            ex,
        )
        assertEquals("audio/dff", ex!!.advertised)
        assertTrue(
            "observed detail must name the dataSize contradiction",
            ex.observed.contains("dataSize"),
        )
    }

    // ========================================================================
    // Gate B cure wave W-1 — P1 (Logis): the null-return transport-fault branch,
    // structurally distinct from the DsdSelfWitnessRefusedException branch.
    // ========================================================================

    /**
     * A genuine transport failure (truncated body + abrupt socket disconnect,
     * exhausting NetworkInputStream's bounded mid-stream reconnect — Risen Wire
     * Gate 6) during the forward self-witness read must return `null` — NEVER
     * [DsdSelfWitnessRefusedException]. The Gate B rewrite deleted the old
     * "Range seek fails with 500" null-return test without replacing it; this
     * proves the two failure branches (transport fault vs. witnessed structural
     * contradiction) stay separated after the rewrite.
     */
    @Test(timeout = 8000L)
    fun `openAndPosition returns null -- not a self-witness refusal -- on a genuine transport IOException`() {
        // First response: a genuinely truncated DSF header (well short of the
        // first 28-byte DSD chunk read) with an abrupt mid-body disconnect — the
        // OPEN itself succeeds (headers are delivered); the fault surfaces only
        // once DsfContainerParser starts reading the body.
        val truncatedHeader = validDsfHeaderBytes(dataPayloadSize = 8192).copyOfRange(0, 10)
        val callCount = AtomicInteger(0)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return if (callCount.getAndIncrement() == 0) {
                    MockResponse()
                        .setResponseCode(200)
                        .setBody(Buffer().write(truncatedHeader))
                        .setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY)
                } else {
                    // Every mid-stream reconnect attempt NetworkInputStream.read()
                    // issues internally (Risen Wire Gate 6) fails fast — no valid
                    // header exchange needed; connection reset before any response.
                    MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START)
                }
            }
        }
        val url = server.url("/track.dsf").toString()

        // Small injected backoff — MID_STREAM_RECONNECT_ATTEMPTS exhausts in
        // well under a second instead of the production 1s/2s/3s/4s ladder.
        val outcome = NetworkInputStream.open(
            url = url,
            client = client,
            publisher = null,
            midStreamReconnectBackoffMs = 5L,
        )
        assertTrue("Expected Success — the OPEN itself succeeds; the fault is mid-body", outcome is StreamOpenOutcome.Success)
        val networkStream = (outcome as StreamOpenOutcome.Success).stream
        val streamInfo = dsfStreamInfo(dataSize = 8192L)

        val source = try {
            HttpDsdByteSource.openAndPosition(networkStream = networkStream, streamInfo = streamInfo)
        } catch (e: DsdSelfWitnessRefusedException) {
            fail("A genuine transport IOException must return null, not throw DsdSelfWitnessRefusedException: ${e.message}")
            null
        }
        assertNull(
            "A genuine transport fault (exhausted mid-stream reconnect) must return null",
            source,
        )
    }

    // ========================================================================
    // Gate B cure wave W-1 — P1 (Noosphericus): DST-compressed DFF admission.
    // ========================================================================

    /**
     * [DffContainerParser.locateDataChunk] recognizes the top-level `DST `
     * (DST-compressed) data chunk symmetrically with `DSD ` (uncompressed) — a
     * genuine DST-chunk DFF must be ADMITTED, not refused. Guards against a
     * future refactor collapsing the DSD/DST branch and silently breaking
     * DST-compressed DSD delivery over HTTP.
     */
    @Test
    fun `DST-compressed DFF data chunk is admitted, not refused`() {
        val payloadLen = 256
        val payload = ByteArray(payloadLen) { i -> i.toByte() }
        server.enqueue(
            MockResponse().setBody(
                Buffer().write(validDffHeaderBytesWithDstChunk(dataPayloadSize = payloadLen) + payload),
            ),
        )
        val url = server.url("/track.dff").toString()

        val outcome = NetworkInputStream.open(url = url, client = client, publisher = null)
        val networkStream = (outcome as StreamOpenOutcome.Success).stream
        val streamInfo = dffStreamInfo(dataSize = payloadLen.toLong())

        val source = try {
            HttpDsdByteSource.openAndPosition(networkStream = networkStream, streamInfo = streamInfo)
        } catch (e: DsdSelfWitnessRefusedException) {
            fail("A DST-compressed DFF data chunk must be admitted, not refused: ${e.message}")
            null
        }
        assertNotNull("DST-compressed DFF must be admitted (locateDataChunk recognizes DST_FRAME_CHUNK)", source)
        source?.close()
    }

    // ---- Helpers ----

    /** [DsdStreamInfo] matching a DSF fixture built by [validDsfHeaderBytes]. */
    private fun dsfStreamInfo(
        channelCount: Int = 2,
        sampleRateHz: Long = 2_822_400L,
        blockSizePerChannel: Int = 4096,
        dataSize: Long = 8192L,
        interleaveMode: DsdInterleaveMode = DsdInterleaveMode.BLOCK_PER_CHANNEL,
    ): DsdStreamInfo {
        val sampleCountPerChannel = dataSize * 8 / channelCount
        return DsdStreamInfo(
            sampleRateHz = sampleRateHz,
            channelCount = channelCount,
            sampleCountPerChannel = sampleCountPerChannel,
            dsdRate = DsdRate.fromBitRateHz(sampleRateHz),
            durationMs = if (sampleRateHz > 0) sampleCountPerChannel * 1000L / sampleRateHz else 0L,
            blockSizePerChannel = blockSizePerChannel,
            dataOffset = 0L, // unused — Gate B derives positioning from the forward parse, not this field.
            dataSize = dataSize,
            interleaveMode = interleaveMode,
            bitOrder = DsdBitOrder.LSB_FIRST,
        )
    }

    /** [DsdStreamInfo] matching a DFF fixture built by [validDffHeaderBytes]. */
    private fun dffStreamInfo(
        channelCount: Int = 2,
        sampleRateHz: Long = 2_822_400L,
        dataSize: Long = 8192L,
    ): DsdStreamInfo {
        val sampleCountPerChannel = dataSize * 8 / channelCount
        return DsdStreamInfo(
            sampleRateHz = sampleRateHz,
            channelCount = channelCount,
            sampleCountPerChannel = sampleCountPerChannel,
            dsdRate = DsdRate.fromBitRateHz(sampleRateHz),
            durationMs = if (sampleRateHz > 0) sampleCountPerChannel * 1000L / sampleRateHz else 0L,
            blockSizePerChannel = 0,
            dataOffset = 0L, // unused — Gate B derives positioning from the forward parse, not this field.
            dataSize = dataSize,
            interleaveMode = DsdInterleaveMode.BYTE_INTERLEAVED,
            bitOrder = DsdBitOrder.MSB_FIRST,
        )
    }

    /**
     * Minimal spec-valid DSF header (92 bytes: DSD chunk 28B + fmt chunk 52B + data
     * chunk header 12B) — exactly what [DsfContainerParser.parse] reads before
     * returning. Does NOT include payload bytes; callers append `dataPayloadSize`
     * bytes of their own after this header.
     */
    private fun validDsfHeaderBytes(
        channelCount: Int = 2,
        sampleRateHz: Int = 2_822_400,
        blockSizePerChannel: Int = 4096,
        dataPayloadSize: Int = 0,
    ): ByteArray {
        val buf = ByteBuffer.allocate(28 + 52 + 12).order(ByteOrder.LITTLE_ENDIAN)
        // DSD chunk
        buf.put("DSD ".toByteArray(Charsets.US_ASCII))
        buf.putLong(28L) // dsdChunkSize
        buf.putLong(0L) // totalFileSize (0 = unknown, tolerated)
        buf.putLong(0L) // metadataOffset
        // fmt chunk
        buf.put("fmt ".toByteArray(Charsets.US_ASCII))
        buf.putLong(52L) // fmtChunkSize
        buf.putInt(1) // formatVersion
        buf.putInt(0) // formatId
        buf.putInt(channelCount) // channelType (benign stand-in; parser stores, does not validate range)
        buf.putInt(channelCount) // channelCount
        buf.putInt(sampleRateHz) // sampleRateHz
        buf.putInt(1) // bitsPerSample = 1 (LSB-first)
        buf.putLong(0L) // sampleCountPerChannel (0 -> derived from dataSize)
        buf.putInt(blockSizePerChannel) // blockSizePerChannel
        buf.putInt(0) // reserved
        // data chunk header
        buf.put("data".toByteArray(Charsets.US_ASCII))
        buf.putLong(12L + dataPayloadSize) // dataChunkSize (includes its own 12-byte header)
        return buf.array()
    }

    /**
     * Minimal spec-valid DSDIFF (DFF) header — FRM8 + PROP(FS,CHNL) + top-level DSD
     * data-chunk header. Does NOT include payload bytes; callers append
     * `dataPayloadSize` bytes of their own after this header.
     */
    private fun validDffHeaderBytes(
        channelCount: Int = 2,
        sampleRateHz: Long = 2_822_400L,
        dataPayloadSize: Int = 0,
    ): ByteArray {
        val channelIds = listOf("SLFT", "SRGT", "C   ", "LFE ", "LS  ", "RS  ")

        fun beChunk(id: String, body: ByteArray): ByteArray {
            val out = ByteArrayOutputStream()
            val d = DataOutputStream(out)
            d.writeBytes(id)
            d.writeLong(body.size.toLong())
            d.write(body)
            return out.toByteArray()
        }

        val fsBody = ByteArrayOutputStream().also { DataOutputStream(it).writeInt(sampleRateHz.toInt()) }.toByteArray()
        val chnlBody = ByteArrayOutputStream().also { out ->
            val d = DataOutputStream(out)
            d.writeShort(channelCount)
            repeat(channelCount) { i -> d.writeBytes(channelIds[i]) }
        }.toByteArray()

        val fsChunk = beChunk("FS  ", fsBody)
        val chnlChunk = beChunk("CHNL", chnlBody)
        val propBody = ByteArrayOutputStream().also { out ->
            out.write("SND ".toByteArray(Charsets.US_ASCII))
            out.write(fsChunk)
            out.write(chnlChunk)
        }.toByteArray()
        val propChunk = beChunk("PROP", propBody)
        // Top-level DSD data chunk header only — the declared chunkSize is
        // dataPayloadSize even though no payload bytes are written here (the
        // caller appends them separately after this whole header block).
        val dsdDataChunkHeader = ByteArrayOutputStream().also { out ->
            val d = DataOutputStream(out)
            d.writeBytes("DSD ")
            d.writeLong(dataPayloadSize.toLong())
        }.toByteArray()
        val formBody = ByteArrayOutputStream().also { out ->
            out.write("DSD ".toByteArray(Charsets.US_ASCII)) // form type
            out.write(propChunk)
            out.write(dsdDataChunkHeader)
        }.toByteArray()

        val out = ByteArrayOutputStream()
        val d = DataOutputStream(out)
        d.writeBytes("FRM8")
        d.writeLong(formBody.size.toLong())
        d.write(formBody)
        return out.toByteArray()
    }

    /**
     * Sibling of [validDffHeaderBytes] whose top-level data chunk is DST-compressed
     * (`"DST "` chunk id) rather than raw uncompressed DSD (`"DSD "`) —
     * [DffContainerParser.locateDataChunk] recognizes `DST_FRAME_CHUNK` symmetrically
     * with `DSD_DATA_CHUNK` and stops at its 12-byte header identically; it does
     * NOT validate the FRTE sub-chunk (that is [DffContainerParser.parse]'s job,
     * downstream of this forward-only self-witness), so the declared payload
     * bytes here need not be a genuine DST frame stream.
     */
    private fun validDffHeaderBytesWithDstChunk(
        channelCount: Int = 2,
        sampleRateHz: Long = 2_822_400L,
        dataPayloadSize: Int = 0,
    ): ByteArray {
        val channelIds = listOf("SLFT", "SRGT", "C   ", "LFE ", "LS  ", "RS  ")

        fun beChunk(id: String, body: ByteArray): ByteArray {
            val out = ByteArrayOutputStream()
            val d = DataOutputStream(out)
            d.writeBytes(id)
            d.writeLong(body.size.toLong())
            d.write(body)
            return out.toByteArray()
        }

        val fsBody = ByteArrayOutputStream().also { DataOutputStream(it).writeInt(sampleRateHz.toInt()) }.toByteArray()
        val chnlBody = ByteArrayOutputStream().also { out ->
            val d = DataOutputStream(out)
            d.writeShort(channelCount)
            repeat(channelCount) { i -> d.writeBytes(channelIds[i]) }
        }.toByteArray()

        val fsChunk = beChunk("FS  ", fsBody)
        val chnlChunk = beChunk("CHNL", chnlBody)
        val propBody = ByteArrayOutputStream().also { out ->
            out.write("SND ".toByteArray(Charsets.US_ASCII))
            out.write(fsChunk)
            out.write(chnlChunk)
        }.toByteArray()
        val propChunk = beChunk("PROP", propBody)
        // Top-level DST data chunk header only — locateDataChunk stops the instant
        // this header is consumed.
        val dstDataChunkHeader = ByteArrayOutputStream().also { out ->
            val d = DataOutputStream(out)
            d.writeBytes("DST ")
            d.writeLong(dataPayloadSize.toLong())
        }.toByteArray()
        val formBody = ByteArrayOutputStream().also { out ->
            out.write("DSD ".toByteArray(Charsets.US_ASCII)) // form type (always "DSD " per DSDIFF spec)
            out.write(propChunk)
            out.write(dstDataChunkHeader)
        }.toByteArray()

        val out = ByteArrayOutputStream()
        val d = DataOutputStream(out)
        d.writeBytes("FRM8")
        d.writeLong(formBody.size.toLong())
        d.write(formBody)
        return out.toByteArray()
    }

    // ---- cancel (the join's prime deadline and the swappable's cancel paths) ----

    // TA1: a read blocked on a STALLED server (the response promises 100 000 bytes more than it sends, the client's read timeout is 30 s) is in flight on a worker thread: it is still blocked after 500 ms. cancel() then
    //      makes it return (0, the source exhausted, or a throw) within 3 s, far under the 30 s timeout, so it is the cancel and not the timeout that freed it; a second cancel() and a close() do not throw.
    //      Pre-cure shape: a cancel() that did not close the stream (the interface default is a no-op) leaves the read blocked and the latch times out.
    // TA2: a next track on a stalled server never holds the engine's producer past the cancel.
    // TA3: the DsdByteReader.cancel contract (a join ticket's reader must unblock a blocked readBytes on cancel); NetworkInputStream.close cancels the call. The stream is a real local-socket stream (MockWebServer), no external network.
    @Test(timeout = 20000L)
    fun `cancel unblocks a read stalled on the server`() {
        val payload = ByteArray(8192)
        val sent = validDsfHeaderBytes(dataPayloadSize = payload.size) + payload.copyOf(100)
        server.enqueue(
            MockResponse().setBody(Buffer().write(sent)).setHeader("Content-Length", (sent.size + 100_000).toString()),
        )
        val slowClient = OkHttpClient.Builder().readTimeout(30, TimeUnit.SECONDS).callTimeout(0, TimeUnit.SECONDS).build()
        val outcome = NetworkInputStream.open(url = server.url("/stall.dsf").toString(), client = slowClient, publisher = null)
        assertTrue("Expected Success, got $outcome", outcome is StreamOpenOutcome.Success)
        val source = HttpDsdByteSource.openAndPosition(
            networkStream = (outcome as StreamOpenOutcome.Success).stream,
            streamInfo = dsfStreamInfo(dataSize = payload.size.toLong()),
        )!!
        val entered = java.util.concurrent.CountDownLatch(1)
        val returned = java.util.concurrent.CountDownLatch(1)
        val result = AtomicInteger(-1)
        val reader = Thread {
            entered.countDown()
            try {
                result.set(source.readBytes(ByteArray(4096 * 2), 4096))
            } catch (_: Exception) {
                result.set(-2)
            } finally {
                returned.countDown()
            }
        }.apply { isDaemon = true }
        reader.start()
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        assertFalse("the read is blocked on the stalled server", returned.await(500, TimeUnit.MILLISECONDS))
        source.cancel()
        assertTrue("cancel unblocked the read", returned.await(3, TimeUnit.SECONDS))
        assertTrue("the read gave no data", result.get() <= 0)
        source.cancel()
        source.close()
    }
}
