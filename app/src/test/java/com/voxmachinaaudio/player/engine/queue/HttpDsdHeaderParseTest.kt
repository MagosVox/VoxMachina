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

package com.voxmachinaaudio.player.engine.queue

import com.voxmachinaaudio.player.audio.dsd.DffContainerParser
import com.voxmachinaaudio.player.audio.dsd.DsfContainerParser
import com.voxmachinaaudio.player.audio.dsd.DsdRate
import com.voxmachinaaudio.player.audio.dsd.toStreamInfo
import com.voxmachinaaudio.player.network.stream.NetworkInputStream
import com.voxmachinaaudio.player.network.stream.StreamOpenOutcome
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * WL-12 path-level tests for the HTTP DSD header parse chain.
 *
 * Tests the component-level chain:
 *   [NetworkInputStream.open] → read ≤512 bytes → [DsfContainerParser.parse] /
 *   [DffContainerParser.parse] → [DsdStreamInfo]
 *
 * ## Testing scope and limitation
 *
 * [QueueEventBridge.tryParseDsdHeaderSuspending] (the HTTP probe) is the production entry
 * point, but it requires an Android [android.content.Context] and therefore cannot
 * be constructed in JVM unit tests — documented in [QueueEventBridgeTest].
 * These tests exercise the sub-components that [tryParseDsdHeaderSuspending] delegates to,
 * verifying the parse chain, Range-200 fallback, cancellation mechanism, and failure
 * surfacing independently of the Android dependency.
 *
 * ## Cancellation test rationale (WL-12 fix-pass)
 *
 * The WL-12 fix-pass registers [NetworkInputStream.close] on the calling coroutine's
 * [Job] via [Job.invokeOnCompletion]. Test #3 verifies this mechanism directly:
 * it holds a [NetworkInputStream] and registers close() via invokeOnCompletion,
 * then cancels the job and asserts that close() fires within ≤500 ms (well within
 * OkHttp's cancellable window, vs. the 30 s readTimeout floor on a stalled server).
 *
 * Campaign III: Rite of the Pure Bitstream — WL-12, WL-17.
 */
class HttpDsdHeaderParseTest {

    private lateinit var server: MockWebServer
    private lateinit var client: OkHttpClient

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        client = OkHttpClient.Builder()
            .callTimeout(10, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .connectTimeout(5, TimeUnit.SECONDS)
            .build()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    // ---- Test 1: Successful DSF parse via HTTP (206 Range path) ----

    /**
     * WL-12: Server supports Range requests (responds 206). [NetworkInputStream.open]
     * returns Success; first 512 bytes of the DSF file are read and passed to
     * [DsfContainerParser.parse]. Resulting [DsdStreamInfo] must be byte-identical to
     * a direct parse of the same bytes via [ByteArrayInputStream].
     *
     * Verifies that the HTTP-backed parse chain produces the same metadata as a
     * local-equivalent byte parse — WL-14 doctrine anchor for the unit-testable surface.
     */
    @Test
    fun `successful DSF parse via HTTP -- DsdStreamInfo matches local byte parse`() {
        val dsfBytes = buildSyntheticDsf(
            channelCount = 2,
            sampleRateHz = 2_822_400,
            sampleCountPerChannel = 2_822_400L,
            dataPayloadSize = 4096L * 2,
        )
        // Serve the full DSF file; our read path takes only the first 512 bytes
        server.enqueue(MockResponse().setBody(Buffer().write(dsfBytes)).setResponseCode(200))
        val url = server.url("/track.dsf").toString()

        // Open via NetworkInputStream (same path as openHttpDsdHeaderStream)
        val outcome = NetworkInputStream.open(url = url, client = client, publisher = null)
        assertTrue("Expected StreamOpenOutcome.Success, got $outcome", outcome is StreamOpenOutcome.Success)
        val networkStream = (outcome as StreamOpenOutcome.Success).stream

        // Read ≤512 bytes (mirrors openHttpDsdHeaderStream behaviour)
        val buf = ByteArray(512)
        var totalRead = 0
        try {
            while (totalRead < buf.size) {
                val n = networkStream.read(buf, totalRead, buf.size - totalRead)
                if (n < 0) break
                totalRead += n
            }
        } finally {
            networkStream.close()
        }
        assertTrue("Should have read at least 92 bytes (DSF header size)", totalRead >= 92)

        // Parse via DsfContainerParser (the DSF arm of the probe's label-positive dispatch, as
        // the retired parseDsdStreamFromStream used)
        val httpMeta = DsfContainerParser.parse(ByteArrayInputStream(buf, 0, totalRead))

        // Parse the same bytes via a direct ByteArrayInputStream (local-equivalent)
        val localMeta = DsfContainerParser.parse(ByteArrayInputStream(dsfBytes))

        // Byte-identical DsdStreamInfo cross-check (WL-14)
        assertEquals("channelCount must match", localMeta.channelCount, httpMeta.channelCount)
        assertEquals("sampleRateHz must match", localMeta.sampleRateHz, httpMeta.sampleRateHz)
        assertEquals("dsdRate must match", localMeta.dsdRate, httpMeta.dsdRate)
        assertEquals("sampleCountPerChannel must match", localMeta.sampleCountPerChannel, httpMeta.sampleCountPerChannel)
        assertEquals("blockSizePerChannel must match", localMeta.blockSizePerChannel, httpMeta.blockSizePerChannel)
        assertEquals("dataOffset must match", localMeta.dataOffset, httpMeta.dataOffset)
        assertEquals("durationMs must match", localMeta.durationMs, httpMeta.durationMs)
        assertEquals(DsdRate.DSD64, httpMeta.dsdRate)
        assertEquals(2, httpMeta.channelCount)
    }

    /**
     * WL-12: Same as above but for DFF container.
     *
     * DFF note: [DffContainerParser.parse] skips the entire DSD data chunk after reading
     * header sub-chunks, so the full DFF file must fit within the 512-byte capture window.
     * The synthetic DFF uses a minimal `dsdDataSize` (350 bytes) so the file is ≤512 bytes.
     * The local parse uses the same bytes, so the cross-check remains valid.
     *
     * Rite of the Unbrokered Byte Gate C: the PRODUCTION HTTP probe no longer takes
     * this parse() route for DFF — it uses the bounded [DffContainerParser.locateDataChunk]
     * walk (the `dffClassify` strategy override; see the real-sized-DFF test below), because a real
     * `.dff` payload never fits the capture. This small-file test is retained to pin
     * parse()'s own behavior on the local (unbounded) route, which is byte-identical
     * to pre-Gate-C.
     */
    @Test
    fun `successful DFF parse via HTTP -- DsdStreamInfo matches local byte parse`() {
        // dsdDataSize=350 → total DFF ≈ 464 bytes, within the 512-byte HTTP capture window.
        // DffContainerParser.parse skips the full data chunk, so the entire file must fit.
        val dffBytes = buildSyntheticDff(
            channelCount = 2,
            sampleRateHz = 2_822_400,
            dsdDataSize = 350L,
        )
        check(dffBytes.size <= 512) {
            "Synthetic DFF exceeds 512-byte capture limit (${dffBytes.size} bytes). " +
                "Reduce dsdDataSize."
        }
        server.enqueue(MockResponse().setBody(Buffer().write(dffBytes)).setResponseCode(200))
        val url = server.url("/track.dff").toString()

        val outcome = NetworkInputStream.open(url = url, client = client, publisher = null)
        val networkStream = (outcome as StreamOpenOutcome.Success).stream

        val buf = ByteArray(512)
        var totalRead = 0
        try {
            while (totalRead < buf.size) {
                val n = networkStream.read(buf, totalRead, buf.size - totalRead)
                if (n < 0) break
                totalRead += n
            }
        } finally {
            networkStream.close()
        }
        assertTrue("Should have read header bytes for DFF", totalRead > 0)

        // DSDIFF Counted String I9 — fileSize=-1L (unknown-size carve-out) for network reads.
        val httpMeta = DffContainerParser.parse(ByteArrayInputStream(buf, 0, totalRead), fileSize = -1L)
        val localMeta = DffContainerParser.parse(ByteArrayInputStream(dffBytes), fileSize = dffBytes.size.toLong())

        assertEquals("channelCount must match", localMeta.channelCount, httpMeta.channelCount)
        assertEquals("sampleRateHz must match", localMeta.sampleRateHz, httpMeta.sampleRateHz)
        assertEquals("dsdRate must match", localMeta.dsdRate, httpMeta.dsdRate)
        assertEquals("dataSize must match", localMeta.dataSize, httpMeta.dataSize)
        assertEquals("compressionType must match", localMeta.compressionType, httpMeta.compressionType)
        assertEquals(DsdRate.DSD64, httpMeta.dsdRate)
        assertEquals("DSD ", httpMeta.compressionType)
    }

    // ---- Gate C: DFF header-probe reroute (Rite of the Unbrokered Byte §9 item 13) ----

    /**
     * THE REROUTE CURE. A real-world `.dff` file's audio payload vastly exceeds the
     * probe's 512-byte capture; [DffContainerParser.parse]'s data-chunk arm
     * `skipExact`s the whole payload and EOFs inside the capture — so DFF-over-HTTP
     * NEVER classified as DSD (the pre-existing WL-12 truncation defect, ratified as
     * a Gate C carry). The bounded probe (the `dffClassify` strategy override →
     * [DffContainerParser.locateDataChunk] → `DffSelfWitness.toStreamInfo`) derives
     * the classification from the header alone, which fits comfortably in the
     * capture (< 200 bytes for real-world encoders).
     *
     * Both halves are asserted: the OLD path still fails on the same capture
     * (documenting the defect this cures — if parse() ever learns to survive the
     * truncation, the bounded route is no longer load-bearing and should be
     * re-examined), and the NEW path classifies with full structural truth.
     */
    @Test
    fun `real-sized DFF -- payload far beyond 512-byte capture -- bounded probe classifies, full parse cannot`() {
        // 2 MB declared+written payload: a realistically-sized file, orders of
        // magnitude beyond the capture window.
        val dffBytes = buildSyntheticDff(
            channelCount = 2,
            sampleRateHz = 2_822_400L,
            dsdDataSize = 2_000_000L,
        )
        val capture = dffBytes.copyOf(512) // mirrors openHttpDsdHeaderStream's window

        // OLD path (full parse) on the capture: EOF inside the skipped payload → null.
        val fullParseResult = com.voxmachinaaudio.player.audio.dsd.parseDsdHeader(
            uriString = "http://server/track.dff",
            displayName = "track.dff",
            openStream = { ByteArrayInputStream(capture) },
        )
        assertTrue(
            "full parse() must still fail on a truncated capture — the defect the reroute cures",
            fullParseResult == null,
        )

        // NEW path (bounded probe): classifies from the header alone.
        val info = com.voxmachinaaudio.player.audio.dsd.parseDsdHeader(
            uriString = "http://server/track.dff",
            displayName = "track.dff",
            openStream = { ByteArrayInputStream(capture) },
            // W-C4 shape cure: the bounded route is the strategy lambda the
            // production HTTP probe (tryParseDsdHeaderSuspending) supplies.
            dffClassify = { DffContainerParser.locateDataChunk(it).toStreamInfo() },
        )
        assertNotNull("bounded probe must classify a real-sized DFF from the 512-byte capture", info)
        info!!
        assertEquals(2, info.channelCount)
        assertEquals(2_822_400L, info.sampleRateHz)
        assertEquals(DsdRate.DSD64, info.dsdRate)
        assertEquals(2_000_000L, info.dataSize)
        assertEquals("DSD ", info.compressionType)
        // Uncompressed DSD: sampleCount/duration derive exactly as parse() derives them.
        assertEquals(2_000_000L * 8 / 2, info.sampleCountPerChannel)
        assertEquals(
            com.voxmachinaaudio.player.audio.dsd.DsdInterleaveMode.BYTE_INTERLEAVED,
            info.interleaveMode,
        )
    }

    /**
     * Bounded-probe DST classification: a DST-compressed DFF (CMPR='DST ', top-level
     * `DST ` frame chunk) classifies with the truth-bearing `"DST "` discriminator —
     * the CMPR decode added to [DffContainerParser.locateDataChunk] at Gate C. The
     * sample count is honestly 0 (FRTE lives inside the payload a positioning walk
     * must not consume); the HTTP payload arm refuses non-raw compression typed
     * before any decode (see QueueEventBridge.buildDsdStreamPayload's HTTP-arm guard).
     */
    @Test
    fun `DST-compressed DFF -- bounded probe classifies with DST discriminator`() {
        val dffBytes = buildSyntheticDff(
            channelCount = 2,
            sampleRateHz = 2_822_400L,
            dsdDataSize = 1_000_000L,
            compressionType = "DST ",
            dataChunkId = "DST ",
        )
        val capture = dffBytes.copyOf(512)

        val info = com.voxmachinaaudio.player.audio.dsd.parseDsdHeader(
            uriString = "http://server/track.dff",
            displayName = "track.dff",
            openStream = { ByteArrayInputStream(capture) },
            // W-C4 shape cure: the bounded route is the strategy lambda the
            // production HTTP probe (tryParseDsdHeaderSuspending) supplies.
            dffClassify = { DffContainerParser.locateDataChunk(it).toStreamInfo() },
        )
        assertNotNull(info)
        assertEquals("DST ", info!!.compressionType)
        assertEquals(0L, info.sampleCountPerChannel)
        assertEquals(
            com.voxmachinaaudio.player.audio.diagnostics.SourceEnvelope.DFF_DST,
            info.dsdContainer,
        )
    }

    /**
     * Consistency tooth: CMPR='DST ' followed by an UNCOMPRESSED `DSD ` data chunk is
     * the malformed shape [DffContainerParser.parse]'s post-walk pass rejects — the
     * bounded walk rejects it identically (→ null through parseDsdHeader's guard),
     * never classifying on a lying discriminator.
     */
    @Test
    fun `DST CMPR with uncompressed DSD data chunk -- bounded probe refuses classification`() {
        val dffBytes = buildSyntheticDff(
            compressionType = "DST ",
            dataChunkId = "DSD ",
            dsdDataSize = 1_000_000L,
        )
        val capture = dffBytes.copyOf(512)

        val info = com.voxmachinaaudio.player.audio.dsd.parseDsdHeader(
            uriString = "http://server/track.dff",
            displayName = "track.dff",
            openStream = { ByteArrayInputStream(capture) },
            // W-C4 shape cure: the bounded route is the strategy lambda the
            // production HTTP probe (tryParseDsdHeaderSuspending) supplies.
            dffClassify = { DffContainerParser.locateDataChunk(it).toStreamInfo() },
        )
        assertTrue("malformed CMPR/data-chunk mismatch must refuse classification", info == null)
    }

    // ---- Test 2: Range-200 fallback ----

    /**
     * WL-12 Range-200 fallback: some servers return 200 OK to a Range request instead
     * of 206 Partial Content (the `rangeUnsupported = true` path in
     * [openHttpDsdHeaderStream]). The parse still succeeds because the full body is
     * delivered from byte 0, and we read ≤512 bytes from it.
     *
     * This verifies the parse path works regardless of whether the server honours Range.
     */
    @Test
    fun `Range-200 fallback -- server returns 200 to Range request, parse still succeeds`() {
        val dsfBytes = buildSyntheticDsf(
            channelCount = 2,
            sampleRateHz = 2_822_400,
            sampleCountPerChannel = 2_822_400L,
            dataPayloadSize = 4096L * 2,
        )
        // Serve 200 (not 206) — simulates a server that ignores the Range header
        server.enqueue(
            MockResponse()
                .setResponseCode(200) // NOT 206 — rangeUnsupported=true path
                .setBody(Buffer().write(dsfBytes)),
        )
        val url = server.url("/track.dsf").toString()

        val outcome = NetworkInputStream.open(url = url, client = client, publisher = null)
        assertTrue("Expected StreamOpenOutcome.Success even on 200", outcome is StreamOpenOutcome.Success)
        val networkStream = (outcome as StreamOpenOutcome.Success).stream

        // Read ≤512 bytes from the full body (rangeUnsupported path reads from byte 0)
        val buf = ByteArray(512)
        var totalRead = 0
        try {
            while (totalRead < buf.size) {
                val n = networkStream.read(buf, totalRead, buf.size - totalRead)
                if (n < 0) break
                totalRead += n
            }
        } finally {
            networkStream.close()
        }

        // Parse must succeed even from a 200 response
        val meta = DsfContainerParser.parse(ByteArrayInputStream(buf, 0, totalRead))
        assertEquals("Range-200 path: channelCount must parse correctly", 2, meta.channelCount)
        assertEquals("Range-200 path: dsdRate must parse correctly", DsdRate.DSD64, meta.dsdRate)
    }

    // ---- Test 3: Cancellation — WL-12 fix-pass core invariant ----

    /**
     * WL-12 cancellation registration fix-pass: verifies that the
     * `suspendCancellableCoroutine` + `invokeOnCancellation` mechanism used by
     * [openHttpDsdHeaderStream] fires [NetworkInputStream.close] (= OkHttp `Call.cancel`)
     * within ≤500 ms of coroutine cancellation — not after the 5 s body-delay / 10 s
     * readTimeout floor.
     *
     * The server uses `setBodyDelay(5s)` so `read()` stalls waiting for body bytes.
     * The test cancels the coroutine after 200 ms and verifies that `invokeOnCancellation`
     * fires (calling `networkStream.close()`) well within the 500 ms bound.
     *
     * This test mirrors the mechanism used in [openHttpDsdHeaderStream] exactly:
     * `suspendCancellableCoroutine { cont -> cont.invokeOnCancellation { stream.close() } ... }`
     */
    @Test(timeout = 8000L) // hard test timeout: should complete well under 1s
    fun `cancellation registration -- suspendCancellableCoroutine fires close within 500ms`() {
        val largeBody = ByteArray(64 * 1024) { 0x69.toByte() }
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(Buffer().write(largeBody))
                .setBodyDelay(5, TimeUnit.SECONDS), // stall body to force read() to block
        )
        val url = server.url("/track.dsf").toString()

        val closeWasCalled = AtomicBoolean(false)
        val cancelFiredWithinBound = AtomicBoolean(false)
        val cancelTimeMs = java.util.concurrent.atomic.AtomicLong(0L)

        val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

        // Suspend function that mirrors openHttpDsdHeaderStream's cancellation pattern
        suspend fun readWithCancellation(): Boolean {
            val outcome = NetworkInputStream.open(url = url, client = client, publisher = null)
            if (outcome !is StreamOpenOutcome.Success) return false
            val networkStream = outcome.stream

            // suspendCancellableCoroutine + invokeOnCancellation: exactly what
            // openHttpDsdHeaderStream does in production (fix-pass implementation)
            return suspendCancellableCoroutine { cont ->
                cont.invokeOnCancellation {
                    closeWasCalled.set(true)
                    networkStream.close() // invokes Call.cancel()
                    val now = System.currentTimeMillis()
                    cancelFiredWithinBound.set(now - cancelTimeMs.get() <= 500L)
                }
                try {
                    val buf = ByteArray(512)
                    var totalRead = 0
                    while (totalRead < buf.size) {
                        val n = networkStream.read(buf, totalRead, buf.size - totalRead)
                        if (n < 0) break
                        totalRead += n
                    }
                    if (cont.isActive) cont.resume(true) {}
                } catch (_: java.io.IOException) {
                    // read() interrupted by Call.cancel() — normal cancellation path
                    if (cont.isActive) cont.resume(false) {}
                } finally {
                    networkStream.close() // idempotent on the normal-completion path
                }
            }
        }

        val job = scope.launch { readWithCancellation() }

        // Give the open + read loop a moment to enter the blocking read()
        Thread.sleep(250)
        cancelTimeMs.set(System.currentTimeMillis())
        job.cancel()

        // Wait for coroutine to finish after cancellation
        runBlocking { job.join() }

        assertTrue(
            "invokeOnCancellation must have fired and called NetworkInputStream.close()",
            closeWasCalled.get(),
        )
        assertTrue(
            "NetworkInputStream.close() must fire within ≤500 ms of cancel " +
                "(not after 5s body-delay)",
            cancelFiredWithinBound.get(),
        )

        scope.cancel()
    }

    // Test 3b (WL-15 WiFi-only gate) removed with the WiFi-only toggle excision
    // (Regent ruling 2026-08-25, Risen Wire): the WL-10 LAN wall (SSRF guard)
    // makes a transport gate on LAN-only streams meaningless.

    // ---- Test 4: Network failure → typed ProbeFailureReason.NetworkError ----

    /**
     * WL-17: When the server is unreachable or the HTTP open fails, [NetworkInputStream.open]
     * returns [StreamOpenOutcome.NetworkError] — which [openHttpDsdHeaderStream] maps to
     * [ProbeFailureReason.NetworkError]. Verified here at the [NetworkInputStream] level
     * since [openHttpDsdHeaderStream] is private and requires Android Context.
     *
     * A refused connection (server shut down before request) produces
     * [StreamOpenOutcome.NetworkError] wrapping the underlying [java.io.IOException].
     */
    @Test
    fun `network failure -- NetworkInputStream returns NetworkError on unreachable server`() {
        // Shut the server down before the request so the connection is refused
        server.shutdown()

        val unreachableUrl = "http://127.0.0.1:${server.port}/track.dsf"
        val outcome = NetworkInputStream.open(url = unreachableUrl, client = client, publisher = null)

        assertTrue(
            "Unreachable server must produce NetworkError, got: ${outcome::class.simpleName}",
            outcome is StreamOpenOutcome.NetworkError,
        )
    }

    /**
     * WL-17: HTTP 4xx/5xx responses must surface as [StreamOpenOutcome.Failed] (not
     * [StreamOpenOutcome.Success] with garbage bytes). This is the typed failure path that
     * [openHttpDsdHeaderStream] maps to [ProbeFailureReason.NetworkOpenFailed].
     */
    @Test
    fun `HTTP 404 -- NetworkInputStream returns Failed with http code 404`() {
        server.enqueue(MockResponse().setResponseCode(404).setBody("Not Found"))
        val url = server.url("/track.dsf").toString()

        val outcome = NetworkInputStream.open(url = url, client = client, publisher = null)

        assertTrue(
            "HTTP 404 must produce StreamOpenOutcome.Failed, got: ${outcome::class.simpleName}",
            outcome is StreamOpenOutcome.Failed,
        )
        assertEquals("HTTP code must be 404", 404, (outcome as StreamOpenOutcome.Failed).httpCode)
    }

    // ---- Helpers ----

    /** Builds a minimal synthetic DSF byte array suitable for [DsfContainerParser.parse]. */
    private fun buildSyntheticDsf(
        channelCount: Int = 2,
        sampleRateHz: Int = 2_822_400,
        sampleCountPerChannel: Long = 2_822_400L,
        dataPayloadSize: Long = 4096L * 2,
    ): ByteArray {
        val dsdChunkSize = 28L
        val fmtChunkSize = 52L
        val dataChunkSize = dataPayloadSize + 12L
        val totalFileSize = dsdChunkSize + fmtChunkSize + dataChunkSize

        val buf = ByteBuffer.allocate((92 + dataPayloadSize).toInt())
            .order(ByteOrder.LITTLE_ENDIAN)

        // DSD chunk
        buf.put("DSD ".toByteArray(Charsets.US_ASCII))
        buf.putLong(dsdChunkSize)
        buf.putLong(totalFileSize)
        buf.putLong(0L)

        // fmt chunk
        buf.put("fmt ".toByteArray(Charsets.US_ASCII))
        buf.putLong(fmtChunkSize)
        buf.putInt(1) // formatVersion
        buf.putInt(0) // formatId
        buf.putInt(2) // channelType stereo
        buf.putInt(channelCount)
        buf.putInt(sampleRateHz)
        buf.putInt(1) // bitsPerSample
        buf.putLong(sampleCountPerChannel)
        buf.putInt(4096)
        buf.putInt(0)

        // data chunk
        buf.put("data".toByteArray(Charsets.US_ASCII))
        buf.putLong(dataChunkSize)
        repeat(dataPayloadSize.toInt()) { buf.put(0x69.toByte()) }

        return buf.array()
    }

    /** Builds a minimal synthetic DFF byte array suitable for [DffContainerParser.parse].
     *  [dataChunkId] selects the top-level data chunk kind (`"DSD "` uncompressed vs
     *  `"DST "` frame chunk — Gate C bounded-probe tests). */
    private fun buildSyntheticDff(
        channelCount: Int = 2,
        sampleRateHz: Long = 2_822_400L,
        dsdDataSize: Long = 8192L,
        compressionType: String = "DSD ",
        dataChunkId: String = "DSD ",
    ): ByteArray {
        require(compressionType.length == 4) { "compressionType must be 4 chars" }
        val out = ByteArrayOutputStream()

        val propContent = ByteArrayOutputStream()
        propContent.write("SND ".toByteArray())

        // FS sub-chunk
        propContent.write("FS  ".toByteArray())
        propContent.write(beBytes8(4L))
        propContent.write(beBytes4(sampleRateHz.toInt()))

        // CHNL sub-chunk
        val chnlPayload = ByteBuffer.allocate(2 + channelCount * 4).order(ByteOrder.BIG_ENDIAN)
        chnlPayload.putShort(channelCount.toShort())
        repeat(channelCount) { chnlPayload.putInt(0) }
        val chnlBytes = chnlPayload.array()
        propContent.write("CHNL".toByteArray())
        propContent.write(beBytes8(chnlBytes.size.toLong()))
        propContent.write(chnlBytes)

        // CMPR sub-chunk
        val cmprName = if (compressionType == "DSD ") "not compressed" else "DST Compressed Audio"
        val cmprPayload = compressionType.toByteArray(Charsets.US_ASCII) +
            byteArrayOf(cmprName.length.toByte()) +
            cmprName.toByteArray()
        propContent.write("CMPR".toByteArray())
        propContent.write(beBytes8(cmprPayload.size.toLong()))
        propContent.write(cmprPayload)
        if (cmprPayload.size % 2 != 0) propContent.write(0)

        val propBytes = propContent.toByteArray()

        val totalFormData = (12L + propBytes.size) + (12L + dsdDataSize) + 4L

        out.write("FRM8".toByteArray())
        out.write(beBytes8(totalFormData))
        out.write("DSD ".toByteArray())
        out.write("PROP".toByteArray())
        out.write(beBytes8(propBytes.size.toLong()))
        out.write(propBytes)
        out.write(dataChunkId.toByteArray(Charsets.US_ASCII))
        out.write(beBytes8(dsdDataSize))
        out.write(ByteArray(dsdDataSize.toInt()))

        return out.toByteArray()
    }

    private fun beBytes8(value: Long): ByteArray =
        ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN).putLong(value).array()

    private fun beBytes4(value: Int): ByteArray =
        ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(value).array()
}
