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

package com.voxmachinaaudio.player.engine.workflow

import com.voxmachinaaudio.player.audio.PcmFloatSource
import com.voxmachinaaudio.player.audio.decode.FfmpegPcmSource
import com.voxmachinaaudio.player.common.CodecClass
import com.voxmachinaaudio.player.audio.diagnostics.DecoderPath
import com.voxmachinaaudio.player.audio.diagnostics.ReplayGainTags
import com.voxmachinaaudio.player.audio.diagnostics.SourceMetadata
import com.voxmachinaaudio.player.audio.diagnostics.SourceMetadataFactory
import com.voxmachinaaudio.player.audio.source.BufferedSourcePipeline
import com.voxmachinaaudio.player.audio.source.SourceFormat
import com.voxmachinaaudio.player.audio.source.network.HttpPcmStreamSource
import com.voxmachinaaudio.player.audio.source.network.NetworkStreamDescriptor
import com.voxmachinaaudio.player.audio.source.network.TranscodingVerdict
import com.voxmachinaaudio.player.network.stream.NetworkInputStream
import com.voxmachinaaudio.player.network.stream.StreamHandleRegistry
import com.voxmachinaaudio.player.network.stream.StreamOpenOutcome
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.TimeUnit

/**
 * Unit tests for [OneFilePlaybackOrchestrator.snapshot] Gate 3 additions:
 * `networkRangeUnsupportedLive` live re-capture and `clearProbeState` clearing.
 *
 * SNC Campaign II Gate 3 — Amendment AS, invariant I34.
 *
 * **Key design:** [HttpPcmStreamSource.rangeUnsupported] delegates to
 * [NetworkInputStream.rangeUnsupported], which is set by [NetworkInputStream.seek] when the
 * server returns 200 to a Range request. These tests use a real [NetworkInputStream]
 * (backed by [MockWebServer]) wrapped in an [HttpPcmStreamSource] (without calling `open()`,
 * which requires native FFmpeg). The orchestrator's snapshot then re-captures the live value
 * on each tick.
 *
 * **Why no `open()` call:** [HttpPcmStreamSource.open] requires native FFmpeg libraries not
 * available in the JVM unit test runner. The [rangeUnsupported] property is a pure delegation
 * to [NetworkInputStream.rangeUnsupported] — it does not depend on the opened decoder state.
 * Tests can therefore verify the live-capture contract without native libraries.
 *
 * **Scenarios (I34):**
 * 1. Network session, pre-seek: `snapshot().networkRangeUnsupportedLive == false`.
 * 2. Network session, post-200-seek: `snapshot().networkRangeUnsupportedLive == true`.
 * 3. Local session: `snapshot().networkRangeUnsupportedLive == null`.
 * 4. Post-`clearProbeState()` (via reset): both `networkDescriptor` and
 *    `networkRangeUnsupportedLive` are null.
 */
class OneFilePlaybackOrchestratorSnapshotLiveTest {

    private lateinit var server: MockWebServer
    private val client = OkHttpClient.Builder()
        .connectTimeout(2, TimeUnit.SECONDS)
        .readTimeout(2, TimeUnit.SECONDS)
        .build()

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    // ========================================================================
    // 1. Network session, pre-seek: live == false
    // ========================================================================

    @Test
    fun `snapshot networkRangeUnsupportedLive is false before any seek on network session`() {
        // Open a real NetworkInputStream — rangeUnsupported starts false
        server.enqueue(MockResponse().setResponseCode(200).setBody("audio-data"))
        val url = server.url("/track.flac").toString()
        val networkStream = openNetworkStream(url)

        val fake = HttpSourceFakeResolver(networkStream)
        val orch = OneFilePlaybackOrchestrator(fake)
        orch.selectSource(makeRequest("http://192.168.1.10:8200/track.flac"))
        orch.probe(48000, 2)
        orch.buildPipeline()

        val snap = orch.snapshot()
        assertEquals(
            "networkRangeUnsupportedLive must be false before any seek",
            false,
            snap.networkRangeUnsupportedLive,
        )

        networkStream.close()
    }

    // ========================================================================
    // 2. Network session, post-200-seek: live == true
    // ========================================================================

    @Test
    fun `snapshot networkRangeUnsupportedLive becomes true after seek that receives 200`() {
        // Open: initial body
        server.enqueue(MockResponse().setResponseCode(200).setBody("audio-data"))
        val url = server.url("/track.flac").toString()
        val networkStream = openNetworkStream(url)

        val fake = HttpSourceFakeResolver(networkStream)
        val orch = OneFilePlaybackOrchestrator(fake)
        orch.selectSource(makeRequest("http://192.168.1.10:8200/track.flac"))
        orch.probe(48000, 2)
        orch.buildPipeline()

        // Pre-seek: live == false
        assertFalse("rangeUnsupported must be false before seek", networkStream.rangeUnsupported)

        // Enqueue 200 response for the seek. Body must COVER the seek offset:
        // since the Gate 6 range-fallback discard cure, seek() itself consumes
        // the first `offset` bytes of the full-body response (the positional
        // lie is dead) — an undersized body would EOF into
        // RangeNotSatisfiableException before the flag assertion (same body
        // enlargement as NetworkInputStreamSeekEventEmissionTest's fallback cases).
        server.enqueue(MockResponse().setResponseCode(200).setBody("x".repeat(2048)))
        networkStream.seek(1024L)

        // rangeUnsupported is now true on the NetworkInputStream
        assertTrue("rangeUnsupported must be true after 200-seek", networkStream.rangeUnsupported)

        // Snapshot re-captures the live value
        val snap = orch.snapshot()
        assertEquals(
            "networkRangeUnsupportedLive must be true after 200-seek",
            true,
            snap.networkRangeUnsupportedLive,
        )

        networkStream.close()
    }

    // ========================================================================
    // 3. Local session: live == null
    // ========================================================================

    @Test
    fun `snapshot networkRangeUnsupportedLive is null for local session`() {
        val fake = LocalFakeResolver()
        val orch = OneFilePlaybackOrchestrator(fake)
        orch.selectSource(
            OneFilePlaybackRequest(
                uriString = "content://media/external/audio/media/42",
                displayName = "local-track",
                mimeType = "audio/flac",
            )
        )
        orch.probe(48000, 2)

        val snap = orch.snapshot()
        assertNull(
            "networkRangeUnsupportedLive must be null for local session",
            snap.networkRangeUnsupportedLive,
        )
        assertNull(
            "networkDescriptor must be null for local session",
            snap.networkDescriptor,
        )
    }

    // ========================================================================
    // 4. Post-clearProbeState (via reset): both fields null
    // ========================================================================

    @Test
    fun `after reset both networkDescriptor and networkRangeUnsupportedLive are null`() {
        server.enqueue(MockResponse().setResponseCode(200).setBody("audio-data"))
        val url = server.url("/track.flac").toString()
        val networkStream = openNetworkStream(url)

        val fake = HttpSourceFakeResolver(networkStream)
        val orch = OneFilePlaybackOrchestrator(fake)
        orch.selectSource(makeRequest("http://192.168.1.10:8200/track.flac"))
        orch.probe(48000, 2)
        orch.buildPipeline()

        // Confirm both are populated post-buildPipeline
        val snapBefore = orch.snapshot()
        assertEquals(false, snapBefore.networkRangeUnsupportedLive)

        // reset() calls cleanupPipeline() + clearProbeState() — must null both fields
        orch.reset()

        val snapAfter = orch.snapshot()
        assertNull("networkDescriptor must be null after reset", snapAfter.networkDescriptor)
        assertNull("networkRangeUnsupportedLive must be null after reset", snapAfter.networkRangeUnsupportedLive)

        // Note: networkStream is closed by cleanupPipeline() via preparedPipeline.source.close()
        // (the BufferedSourcePipeline.Pipeline.source is the PcmFloatSource, which is HttpPcmStreamSource,
        // which closes networkStream). Do not double-close.
    }

    // ========================================================================
    // 5. HTTP session: sourceMetadata.sourceIdentifier == request.displayName (I36)
    // ========================================================================

    @Test
    fun `HTTP session post-buildPipeline sourceMetadata sourceIdentifier equals displayName`() {
        // SNC Campaign II Gate 3 post-audit fix pass — Lex P1 #1, invariant I36.
        // sourceMetadata must be non-null and sourceIdentifier must equal the displayName
        // from the request so the pipeline card SOURCE row is reachable (diag.E1).
        // HttpPcmStreamSource is NOT opened (no native FFmpeg in JVM runner) — the codec/
        // rate/depth fields default to 0/""; that is intentional for this wiring test.
        // The key assertion is structural: the orchestrator's HTTP branch assigns
        // sourceMetadata with sourceIdentifier = req.displayName, not null.
        server.enqueue(MockResponse().setResponseCode(200).setBody("audio-data"))
        val url = server.url("/track.flac").toString()
        val networkStream = openNetworkStream(url)

        val trackTitle = "Heartbeat (Andy Caldwell Mix)"
        val fake = HttpSourceFakeResolver(networkStream)
        val orch = OneFilePlaybackOrchestrator(fake)
        orch.selectSource(
            OneFilePlaybackRequest(
                uriString = "http://192.168.1.10:8200/track.flac",
                displayName = trackTitle,
                mimeType = "audio/flac",
            )
        )
        orch.probe(48000, 2)
        orch.buildPipeline()

        val snap = orch.snapshot()
        val meta = snap.sourceMetadata
        assertNotNull("sourceMetadata must be non-null after buildPipeline for HTTP session (I36)", meta)
        assertEquals(
            "sourceIdentifier must equal request.displayName",
            trackTitle,
            meta!!.sourceIdentifier,
        )
        assertEquals("decoderPath must be SOFTWARE_FFMPEG", DecoderPath.SOFTWARE_FFMPEG, meta.decoderPath)

        networkStream.close()
    }

    // ========================================================================
    // 6. SourceMetadataFactory.forHttpStream: codec fields + Law SR5 null-bitDepth for lossy
    // ========================================================================

    @Test
    fun `SourceMetadataFactory forHttpStream produces correct fields for lossless codec`() {
        // SNC Campaign II Gate 3 post-audit fix pass — Lex P1 #1, invariant I36.
        // Unit test of the factory method that powers the HTTP sourceMetadata path.
        // Tests that decoder fields (codec, sampleRateHz, bitDepth, channelCount,
        // decoderPath, sourceIdentifier) are populated correctly for a lossless source,
        // and that Law SR5 null-bitDepth enforcement fires correctly for lossy codecs.
        // Pure factory function — no Android deps, no native libs required.
        val lossless = SourceMetadataFactory.forHttpStream(
            codecName = "FLAC",
            codecClass = CodecClass.LOSSLESS,
            sampleRateHz = 96000,
            channelCount = 2,
            bitDepth = 24,
            durationMs = null,
            bitrateKbps = null,
            replayGain = null,
            sourceIdentifier = "Heartbeat (Andy Caldwell Mix)",
            sampleEncoding = null,
        )
        assertEquals("codec", "FLAC", lossless.codec)
        assertEquals("codecClass", CodecClass.LOSSLESS, lossless.codecClass)
        assertEquals("sampleRateHz", 96000, lossless.sampleRateHz)
        assertEquals("channelCount", 2, lossless.channelCount)
        assertEquals("bitDepth — lossless must propagate", 24, lossless.bitDepth)
        assertEquals("decoderPath", DecoderPath.SOFTWARE_FFMPEG, lossless.decoderPath)
        assertEquals("sourceIdentifier", "Heartbeat (Andy Caldwell Mix)", lossless.sourceIdentifier)
        assertNull("bitrateKbps — null for lossless", lossless.bitrateKbps)

        // Law SR5: lossy codec must produce null bitDepth
        val lossy = SourceMetadataFactory.forHttpStream(
            codecName = "MP3",
            codecClass = CodecClass.LOSSY,
            sampleRateHz = 44100,
            channelCount = 2,
            bitDepth = 16,  // must be suppressed by SR5 gate
            durationMs = null,
            bitrateKbps = 320,
            replayGain = null,
            sourceIdentifier = "track.mp3",
            sampleEncoding = null,
        )
        assertNull("bitDepth must be null for lossy codec (Law SR5)", lossy.bitDepth)
        assertEquals("bitrateKbps — propagated for lossy", 320, lossy.bitrateKbps)
        assertEquals("sourceIdentifier — lossy", "track.mp3", lossy.sourceIdentifier)
    }

    // ========================================================================
    // 7. Local session: sourceMetadata is null pre-buildPipeline; no sourceIdentifier leakage
    // ========================================================================

    @Test
    fun `local session sourceMetadata and sourceIdentifier are null pre-buildPipeline`() {
        // I36 negative boundary: local sessions must never carry a non-null sourceIdentifier.
        // We assert at probe time (pre-buildPipeline) because the local buildPipeline path
        // requires native FfmpegPcmSource / FlacPcmSource not available in the JVM runner.
        // sourceMetadata is populated by buildPipeline only. At probe time it is always null.
        // The positive structural proof: local branches call buildFlacSourceMetadata /
        // buildFfmpegSourceMetadata which delegate to SourceMetadataFactory.forFlac /
        // forFfmpeg — neither sets sourceIdentifier (SourceMetadata.sourceIdentifier default
        // = null). The HTTP branch assignment in buildPipeline is guarded by `bundle != null`
        // and the stash is always null for local sessions.
        val fake = LocalFakeResolver()
        val orch = OneFilePlaybackOrchestrator(fake)
        orch.selectSource(
            OneFilePlaybackRequest(
                uriString = "content://media/external/audio/media/99",
                displayName = "local-track",
                mimeType = "audio/flac",
            )
        )
        orch.probe(48000, 2)

        val snap = orch.snapshot()
        assertNull(
            "sourceMetadata must be null pre-buildPipeline for local session",
            snap.sourceMetadata,
        )
        assertNull(
            "networkDescriptor must be null for local session",
            snap.networkDescriptor,
        )
        assertNull(
            "networkRangeUnsupportedLive must be null for local session",
            snap.networkRangeUnsupportedLive,
        )
    }

    // ========================================================================
    // Helpers
    // ========================================================================

    private fun openNetworkStream(url: String): NetworkInputStream {
        val outcome = NetworkInputStream.open(url = url, client = client)
        check(outcome is StreamOpenOutcome.Success) { "Expected Success, got $outcome" }
        return outcome.stream
    }

    private fun makeRequest(uriString: String) = OneFilePlaybackRequest(
        uriString = uriString,
        displayName = "test-track",
        mimeType = "audio/flac",
    )

    /**
     * Fake resolver that returns a bundle wrapping a real [HttpPcmStreamSource] (not opened —
     * no native FFmpeg required). The [HttpPcmStreamSource] delegates [rangeUnsupported] to
     * the supplied [NetworkInputStream], enabling live-capture tests without native libraries.
     *
     * The cast `bundle.pipeline.upstream as HttpPcmStreamSource` in
     * [OneFilePlaybackOrchestrator.buildPipeline] requires the upstream to be an actual
     * [HttpPcmStreamSource] instance, hence this resolver constructs one (without open()).
     */
    private inner class HttpSourceFakeResolver(
        private val networkInputStream: NetworkInputStream,
    ) : PlaybackSourceResolver {

        private val format = SourceFormat(
            sampleRateHz = 48000,
            channelCount = 2,
            sourceBitDepth = 24,
            description = "test-track",
        )

        override fun openNetworkPipeline(
            uriString: String,
            advertisedMimeType: String?,
            displayName: String,
            sourceServerId: String?,
            openGuard: com.voxmachinaaudio.player.network.stream.NetworkOpenGuard?,
            advertisedBitDepth: Int?,
            advertisedSamplingRate: Int?,
        ): NetworkPipelineBundle {
            val registry = StreamHandleRegistry()
            // Construct HttpPcmStreamSource WITHOUT calling open() — avoids native FFmpeg.
            // rangeUnsupported delegates to networkInputStream.rangeUnsupported regardless.
            val httpSource = HttpPcmStreamSource(networkInputStream, registry)
            val pipeline = BufferedSourcePipeline.wrap(
                upstream = httpSource,
                format = format,
                threadName = "test-http-producer",
            )
            return NetworkPipelineBundle(
                sourceFormat = format,
                pipeline = pipeline,
                descriptor = NetworkStreamDescriptor(
                    observedContentType = "audio/flac",
                    rangeUnsupported = false,
                    transcodingVerdict = TranscodingVerdict.Clean,
                ),
            )
        }

        override fun probeFormat(uriString: String, displayName: String): SourceFormat =
            throw UnsupportedOperationException("Not used in network snapshot tests")

        override fun probeMimeType(uriString: String, requestMimeType: String?): String? =
            requestMimeType ?: "audio/flac"

        override fun createBufferedFlacPipeline(uriString: String, displayName: String, producerPriority: Int?): BufferedSourcePipeline.Pipeline =
            throw UnsupportedOperationException("Not used in network snapshot tests")

        override fun createBufferedFfmpegPipeline(uriString: String, displayName: String, producerPriority: Int?): BufferedSourcePipeline.Pipeline =
            throw UnsupportedOperationException("Not used in network snapshot tests")

        override fun buildFlacSourceMetadata(
            sampleRateHz: Int,
            channelCount: Int,
            bitDepth: Int,
            durationMs: Long?,
            replayGain: ReplayGainTags?,
        ): SourceMetadata = SourceMetadataFactory.forFlac(sampleRateHz, channelCount, bitDepth, durationMs, replayGain)

        override fun buildFfmpegSourceMetadata(
            ffmpegSource: FfmpegPcmSource,
            durationMs: Long?,
        ): SourceMetadata = throw UnsupportedOperationException("Not used in network snapshot tests")
    }

    /**
     * Fake resolver for local-file sessions — used to verify networkRangeUnsupportedLive is null
     * when no network session is active.
     */
    private class LocalFakeResolver : PlaybackSourceResolver {
        private val format = SourceFormat(
            sampleRateHz = 44100,
            channelCount = 2,
            sourceBitDepth = 16,
            description = "local-track",
        )

        override fun openNetworkPipeline(
            uriString: String,
            advertisedMimeType: String?,
            displayName: String,
            sourceServerId: String?,
            openGuard: com.voxmachinaaudio.player.network.stream.NetworkOpenGuard?,
            advertisedBitDepth: Int?,
            advertisedSamplingRate: Int?,
        ): NetworkPipelineBundle = throw UnsupportedOperationException("Not a network session")

        override fun probeFormat(uriString: String, displayName: String): SourceFormat = format

        override fun probeMimeType(uriString: String, requestMimeType: String?): String? =
            requestMimeType ?: "audio/flac"

        override fun createBufferedFlacPipeline(uriString: String, displayName: String, producerPriority: Int?): BufferedSourcePipeline.Pipeline =
            BufferedSourcePipeline.wrap(
                upstream = SilentSource(),
                format = format,
                threadName = "fake-local",
            )

        override fun createBufferedFfmpegPipeline(uriString: String, displayName: String, producerPriority: Int?): BufferedSourcePipeline.Pipeline =
            throw UnsupportedOperationException("Not needed")

        override fun buildFlacSourceMetadata(
            sampleRateHz: Int,
            channelCount: Int,
            bitDepth: Int,
            durationMs: Long?,
            replayGain: ReplayGainTags?,
        ): SourceMetadata = SourceMetadataFactory.forFlac(sampleRateHz, channelCount, bitDepth, durationMs, replayGain)

        override fun buildFfmpegSourceMetadata(
            ffmpegSource: FfmpegPcmSource,
            durationMs: Long?,
        ): SourceMetadata = throw UnsupportedOperationException()
    }

    private class SilentSource : PcmFloatSource {
        override val sampleRateHz: Int = 44100
        override val channelCount: Int = 2
        override val sourceBitDepth: Int = 16
        override val isExhausted: Boolean = true
        override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int = 0
        override fun close() {}
    }
}
