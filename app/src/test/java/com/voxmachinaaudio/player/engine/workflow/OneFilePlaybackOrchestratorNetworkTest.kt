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
import com.voxmachinaaudio.player.audio.diagnostics.ReplayGainTags
import com.voxmachinaaudio.player.audio.diagnostics.SourceMetadata
import com.voxmachinaaudio.player.audio.diagnostics.SourceMetadataFactory
import com.voxmachinaaudio.player.audio.source.BufferedSourcePipeline
import com.voxmachinaaudio.player.audio.source.SourceFormat
import com.voxmachinaaudio.player.audio.source.network.NetworkStreamDescriptor
import com.voxmachinaaudio.player.audio.source.network.TranscodingVerdict
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for [OneFilePlaybackOrchestrator] HTTP/HTTPS scheme dispatch.
 *
 * SNC Campaign II Gate 2 — Amendment AR.
 *
 * Uses [NetworkFakePlaybackSourceResolver] — no Android framework types.
 *
 * Verifies (I18, I19):
 * - HTTP URIs dispatch to [openNetworkPipeline], never to [probeFormat].
 * - Local URIs dispatch to [probeFormat], never to [openNetworkPipeline].
 * - [buildPipeline] reuses the stashed bundle without calling [openNetworkPipeline] again.
 * - [clearProbeState] (via selectSource/reset) closes the stashed pipeline upstream.
 */
class OneFilePlaybackOrchestratorNetworkTest {

    // ========================================================================
    // A. HTTP URI dispatches to openNetworkPipeline (I19)
    // ========================================================================

    @Test
    fun `probe dispatches http URI to network path`() {
        val fake = NetworkFakePlaybackSourceResolver(bundleFormat = defaultFormat())
        val orch = OneFilePlaybackOrchestrator(fake)
        orch.selectSource(makeRequest("http://192.168.1.10:8200/music/track.flac"))

        val result = orch.probe(48000, 2)

        assertTrue("Expected Ready, got $result", result is ProbeOutcome.Ready)
        assertEquals(1, fake.openNetworkPipelineCallCount)
        assertEquals(0, fake.probeFormatCallCount)
    }

    @Test
    fun `probe dispatches https URI to network path`() {
        val fake = NetworkFakePlaybackSourceResolver(bundleFormat = defaultFormat())
        val orch = OneFilePlaybackOrchestrator(fake)
        orch.selectSource(makeRequest("https://example.com/stream.flac"))

        val result = orch.probe(48000, 2)

        assertTrue("Expected Ready, got $result", result is ProbeOutcome.Ready)
        assertEquals(1, fake.openNetworkPipelineCallCount)
        assertEquals(0, fake.probeFormatCallCount)
    }

    // ========================================================================
    // B. Local URI dispatches to probeFormat — openNetworkPipeline NOT called (I18)
    // ========================================================================

    @Test
    fun `probe dispatches content URI to local path`() {
        val fake = NetworkFakePlaybackSourceResolver(
            bundleFormat = null,
            localFormat = defaultFormat(),
        )
        val orch = OneFilePlaybackOrchestrator(fake)
        orch.selectSource(makeRequest("content://media/external/audio/media/123"))

        val result = orch.probe(48000, 2)

        assertTrue("Expected Ready, got $result", result is ProbeOutcome.Ready)
        assertEquals(0, fake.openNetworkPipelineCallCount)
        assertTrue(fake.probeFormatCallCount > 0)
    }

    @Test
    fun `probe dispatches file URI to local path`() {
        val fake = NetworkFakePlaybackSourceResolver(
            bundleFormat = null,
            localFormat = defaultFormat(),
        )
        val orch = OneFilePlaybackOrchestrator(fake)
        orch.selectSource(makeRequest("file:///sdcard/music/track.flac"))

        val result = orch.probe(48000, 2)

        assertTrue("Expected Ready, got $result", result is ProbeOutcome.Ready)
        assertEquals(0, fake.openNetworkPipelineCallCount)
        assertTrue(fake.probeFormatCallCount > 0)
    }

    // ========================================================================
    // C. buildPipeline reuses stashed bundle — openNetworkPipeline NOT called second time (I19)
    // ========================================================================

    @Test
    fun `buildPipeline reuses stashed bundle after http probe`() {
        val fake = NetworkFakePlaybackSourceResolver(bundleFormat = defaultFormat())
        val orch = OneFilePlaybackOrchestrator(fake)
        orch.selectSource(makeRequest("http://192.168.1.10:8200/music/track.flac"))

        val probeResult = orch.probe(48000, 2)
        assertTrue("Expected Ready from probe, got $probeResult", probeResult is ProbeOutcome.Ready)

        // openNetworkPipeline was called exactly once during probe
        assertEquals(1, fake.openNetworkPipelineCallCount)

        // buildPipeline must NOT call openNetworkPipeline again
        val buildResult = orch.buildPipeline()
        assertTrue("Expected PipelineOutcome.Ready, got $buildResult", buildResult is PipelineOutcome.Ready)
        assertEquals("openNetworkPipeline must not be called a second time", 1, fake.openNetworkPipelineCallCount)
    }

    // ========================================================================
    // D. clearProbeState closes stashed upstream when prewarm is abandoned
    // ========================================================================

    @Test
    fun `clearProbeState via reset closes stashed pipeline upstream`() {
        val trackingSource = TrackingPcmSource()
        val fake = NetworkFakePlaybackSourceResolver(
            bundleFormat = defaultFormat(),
            upstreamSource = trackingSource,
        )
        val orch = OneFilePlaybackOrchestrator(fake)
        orch.selectSource(makeRequest("http://192.168.1.10:8200/music/track.flac"))

        orch.probe(48000, 2)
        assertTrue("Source should not be closed yet after probe", !trackingSource.closeCalled)

        // reset() → cleanupPipeline() + clearProbeState()
        // clearProbeState closes the stash: requestStop + upstream.close()
        orch.reset()
        assertTrue("Stashed pipeline upstream must be closed after reset", trackingSource.closeCalled)
    }

    @Test
    fun `clearProbeState via selectSource closes stashed pipeline upstream`() {
        val trackingSource = TrackingPcmSource()
        val fake = NetworkFakePlaybackSourceResolver(
            bundleFormat = defaultFormat(),
            upstreamSource = trackingSource,
        )
        val orch = OneFilePlaybackOrchestrator(fake)
        orch.selectSource(makeRequest("http://192.168.1.10:8200/music/track.flac"))

        orch.probe(48000, 2)
        assertTrue("Source should not be closed yet after probe", !trackingSource.closeCalled)

        // selectSource on a new track calls clearProbeState, which must close the stash
        orch.selectSource(makeRequest("content://media/external/audio/media/456"))
        assertTrue("Stashed pipeline upstream must be closed when selectSource replaces the source", trackingSource.closeCalled)
    }

    // ========================================================================
    // E. Network probe failure surfaces as typed ProbeOutcome.Failed
    // ========================================================================

    @Test
    fun `network probe failure produces typed Failed with NetworkOpenFailed reason`() {
        val fake = NetworkFakePlaybackSourceResolver(
            bundleFormat = null,
            networkThrows = NetworkPipelineOpenException(
                ProbeFailureReason.NetworkOpenFailed(503, "Service Unavailable")
            ),
        )
        val orch = OneFilePlaybackOrchestrator(fake)
        orch.selectSource(makeRequest("http://192.168.1.10:8200/music/track.flac"))

        val result = orch.probe(48000, 2)

        assertTrue("Expected Failed, got $result", result is ProbeOutcome.Failed)
        result as ProbeOutcome.Failed
        assertTrue(
            "Expected NetworkOpenFailed reason, got ${result.reason}",
            result.reason is ProbeFailureReason.NetworkOpenFailed,
        )
        assertEquals(503, (result.reason as ProbeFailureReason.NetworkOpenFailed).httpCode)
        assertTrue(result.displayMessage().contains("503"))
    }

    @Test
    fun `network probe auth failure produces NetworkAuthRequired reason`() {
        val fake = NetworkFakePlaybackSourceResolver(
            bundleFormat = null,
            networkThrows = NetworkPipelineOpenException(
                ProbeFailureReason.NetworkAuthRequired(realm = "NAS")
            ),
        )
        val orch = OneFilePlaybackOrchestrator(fake)
        orch.selectSource(makeRequest("http://192.168.1.10:8200/music/track.flac"))

        val result = orch.probe(48000, 2)

        assertTrue("Expected Failed, got $result", result is ProbeOutcome.Failed)
        result as ProbeOutcome.Failed
        assertTrue(result.reason is ProbeFailureReason.NetworkAuthRequired)
        assertEquals("NAS", (result.reason as ProbeFailureReason.NetworkAuthRequired).realm)
    }

    // ========================================================================
    // F. buildPipeline preserves NetworkStreamDescriptor (I25)
    // ========================================================================

    @Test
    fun `buildPipeline preserves network descriptor after http probe`() {
        val fake = NetworkFakePlaybackSourceResolver(bundleFormat = defaultFormat())
        val orch = OneFilePlaybackOrchestrator(fake)
        orch.selectSource(makeRequest("http://192.168.1.10:8200/music/track.flac"))

        val probeResult = orch.probe(48000, 2)
        assertTrue("Expected Ready from probe, got $probeResult", probeResult is ProbeOutcome.Ready)

        // Descriptor not yet populated — bundle not yet consumed
        assertNull("preparedNetworkDescriptor must be null before buildPipeline", orch.preparedNetworkDescriptor())

        val buildResult = orch.buildPipeline()
        assertTrue("Expected PipelineOutcome.Ready, got $buildResult", buildResult is PipelineOutcome.Ready)

        // After buildPipeline, descriptor must be independently reachable (I25)
        val descriptor = orch.preparedNetworkDescriptor()
        assertNotNull("preparedNetworkDescriptor must be non-null after buildPipeline on HTTP path", descriptor)
        assertEquals("audio/flac", descriptor!!.observedContentType)
        assertEquals(false, descriptor.rangeUnsupported)
        assertEquals(
            com.voxmachinaaudio.player.audio.source.network.TranscodingVerdict.Clean,
            descriptor.transcodingVerdict,
        )
    }

    @Test
    fun `local path probe leaves preparedNetworkDescriptor null`() {
        // Structural invariant: preparedNetworkDescriptor is only ever set in the HTTP
        // branch of buildPipeline. A local-file probe must leave it null throughout —
        // both before and after probe (I25). Full local buildPipeline requires real codec
        // objects; here we verify the probe-phase portion of the invariant.
        val fake = NetworkFakePlaybackSourceResolver(
            bundleFormat = null,
            localFormat = defaultFormat(),
        )
        val orch = OneFilePlaybackOrchestrator(fake)
        orch.selectSource(makeRequest("content://media/external/audio/media/123"))

        assertNull(
            "preparedNetworkDescriptor must be null before any probe on local session",
            orch.preparedNetworkDescriptor(),
        )

        val probeResult = orch.probe(48000, 2)
        assertTrue("Expected Ready from probe, got $probeResult", probeResult is ProbeOutcome.Ready)

        // openNetworkPipeline was not called — descriptor remains null post-probe
        assertEquals(0, fake.openNetworkPipelineCallCount)
        assertNull(
            "preparedNetworkDescriptor must remain null after local probe (I25)",
            orch.preparedNetworkDescriptor(),
        )
    }

    @Test
    fun `snapshot includes network descriptor after buildPipeline on HTTP path`() {
        val fake = NetworkFakePlaybackSourceResolver(bundleFormat = defaultFormat())
        val orch = OneFilePlaybackOrchestrator(fake)
        orch.selectSource(makeRequest("http://192.168.1.10:8200/music/track.flac"))
        orch.probe(48000, 2)
        orch.buildPipeline()

        val snap = orch.snapshot()
        assertNotNull("snapshot.networkDescriptor must be non-null after HTTP buildPipeline", snap.networkDescriptor)
        assertEquals("audio/flac", snap.networkDescriptor!!.observedContentType)
    }

    // ========================================================================
    // G. NetworkCodecError variant — honest classification (I26)
    // ========================================================================

    @Test
    fun `network probe failure from codec surfaces as NetworkCodecError not NetworkError`() {
        val fake = NetworkFakePlaybackSourceResolver(
            bundleFormat = null,
            networkThrows = NetworkPipelineOpenException(
                ProbeFailureReason.NetworkCodecError("FFmpeg could not find a suitable decoder")
            ),
        )
        val orch = OneFilePlaybackOrchestrator(fake)
        orch.selectSource(makeRequest("http://192.168.1.10:8200/music/corrupt.mp3"))

        val result = orch.probe(48000, 2)

        assertTrue("Expected Failed, got $result", result is ProbeOutcome.Failed)
        result as ProbeOutcome.Failed
        assertTrue(
            "Expected NetworkCodecError reason, got ${result.reason}",
            result.reason is ProbeFailureReason.NetworkCodecError,
        )
        val msg = result.displayMessage()
        assertTrue(
            "displayMessage must mention 'decoder failed': $msg",
            msg.contains("decoder failed"),
        )
    }

    // ========================================================================
    // H. serverDeclaredTranscode — pre-open typed refusal, no network I/O
    // (Native Tongues G1 Gate B Wave 2, R-G1-7/NT-I7)
    // ========================================================================

    @Test
    fun `probe refuses typed pre-open when serverDeclaredTranscode is true, no HTTP request issued`() {
        val fake = NetworkFakePlaybackSourceResolver(bundleFormat = defaultFormat())
        val orch = OneFilePlaybackOrchestrator(fake)
        orch.selectSource(
            OneFilePlaybackRequest(
                uriString = "https://server/rest/stream.view?id=item1",
                displayName = "test-track",
                mimeType = "audio/flac",
                serverDeclaredTranscode = true,
            )
        )

        val result = orch.probe(48000, 2)

        assertTrue("Expected Failed, got $result", result is ProbeOutcome.Failed)
        result as ProbeOutcome.Failed
        assertTrue(
            "Expected TranscodingRejected reason, got ${result.reason}",
            result.reason is ProbeFailureReason.TranscodingRejected,
        )
        val reason = result.reason as ProbeFailureReason.TranscodingRejected
        assertEquals("audio/flac", reason.advertised)
        // Gate B cure (Logis/Reductor P2): observed is a noun phrase so it reads
        // correctly inside userVisibleCopy's "...but is sending '$observed'." slot.
        assertEquals("a server-declared transcode profile", reason.observed)
        assertEquals(
            "No HTTP request may be issued for a declared-transcode track — the " +
                "resolver must never be reached",
            0,
            fake.openNetworkPipelineCallCount,
        )
    }

    @Test
    fun `probe proceeds to openNetworkPipeline when serverDeclaredTranscode is false`() {
        val fake = NetworkFakePlaybackSourceResolver(bundleFormat = defaultFormat())
        val orch = OneFilePlaybackOrchestrator(fake)
        orch.selectSource(
            OneFilePlaybackRequest(
                uriString = "https://server/rest/stream.view?id=item1",
                displayName = "test-track",
                mimeType = "audio/flac",
                serverDeclaredTranscode = false,
            )
        )

        val result = orch.probe(48000, 2)

        assertTrue("Expected Ready, got $result", result is ProbeOutcome.Ready)
        assertEquals(1, fake.openNetworkPipelineCallCount)
    }

    @Test
    fun `probe never refuses pre-open for local URIs even if serverDeclaredTranscode were somehow true`() {
        // Structural guard: serverDeclaredTranscode is only ever surfaced by network
        // mapping sites and defaults false, but the check itself lives inside the
        // HTTP/HTTPS dispatch branch — a local URI must never trip it.
        val fake = NetworkFakePlaybackSourceResolver(bundleFormat = null, localFormat = defaultFormat())
        val orch = OneFilePlaybackOrchestrator(fake)
        orch.selectSource(
            OneFilePlaybackRequest(
                uriString = "content://media/external/audio/media/123",
                displayName = "test-track",
                mimeType = "audio/flac",
                serverDeclaredTranscode = true,
            )
        )

        val result = orch.probe(48000, 2)

        assertTrue("Expected Ready, got $result", result is ProbeOutcome.Ready)
        assertEquals(0, fake.openNetworkPipelineCallCount)
        assertTrue(fake.probeFormatCallCount > 0)
    }

    // ========================================================================
    // C. advertisedBitDepth/advertisedSamplingRate threading — Native Tongues
    // G1 Gate C (probe() -> resolver.openNetworkPipeline carries the request's
    // fields verbatim; the contradiction check itself lives at the resolver's
    // Step 6-ter and is pinned as a pure function in TranscodingDetectorTest).
    // ========================================================================

    @Test
    fun `probe threads advertisedBitDepth and advertisedSamplingRate to openNetworkPipeline`() {
        val fake = NetworkFakePlaybackSourceResolver(bundleFormat = defaultFormat())
        val orch = OneFilePlaybackOrchestrator(fake)
        orch.selectSource(
            OneFilePlaybackRequest(
                uriString = "https://server/rest/download.view?id=item1",
                displayName = "test-track",
                mimeType = "audio/flac",
                advertisedBitDepth = 24,
                advertisedSamplingRate = 96000,
            )
        )

        val result = orch.probe(48000, 2)

        assertTrue("Expected Ready, got $result", result is ProbeOutcome.Ready)
        assertEquals(24, fake.lastAdvertisedBitDepth)
        assertEquals(96000, fake.lastAdvertisedSamplingRate)
    }

    @Test
    fun `probe threads null advertisedBitDepth and advertisedSamplingRate when request leaves them unset`() {
        val fake = NetworkFakePlaybackSourceResolver(bundleFormat = defaultFormat())
        val orch = OneFilePlaybackOrchestrator(fake)
        orch.selectSource(makeRequest("https://server/rest/download.view?id=item1"))

        val result = orch.probe(48000, 2)

        assertTrue("Expected Ready, got $result", result is ProbeOutcome.Ready)
        assertNull(fake.lastAdvertisedBitDepth)
        assertNull(fake.lastAdvertisedSamplingRate)
    }

    // ========================================================================
    // Helpers
    // ========================================================================

    companion object {
        private fun defaultFormat() = SourceFormat(sampleRateHz = 48000, channelCount = 2, sourceBitDepth = 24, description = "test-track")

        private fun makeRequest(uriString: String) = OneFilePlaybackRequest(
            uriString = uriString,
            displayName = "test-track",
            mimeType = "audio/flac",
        )
    }

    /**
     * Fake [PlaybackSourceResolver] that supports both network and local dispatch.
     *
     * [openNetworkPipeline] returns a bundle wrapping [upstreamSource] with [bundleFormat],
     * or throws [networkThrows].
     * [probeFormat] returns [localFormat] or throws if null.
     */
    private class NetworkFakePlaybackSourceResolver(
        private val bundleFormat: SourceFormat? = null,
        private val localFormat: SourceFormat? = null,
        private val networkThrows: Exception? = null,
        private val upstreamSource: PcmFloatSource = SilentPcmSource(),
    ) : PlaybackSourceResolver {

        var openNetworkPipelineCallCount = 0
            private set
        var probeFormatCallCount = 0
            private set
        var lastAdvertisedBitDepth: Int? = null
            private set
        var lastAdvertisedSamplingRate: Int? = null
            private set

        override fun openNetworkPipeline(
            uriString: String,
            advertisedMimeType: String?,
            displayName: String,
            sourceServerId: String?,
            openGuard: com.voxmachinaaudio.player.network.stream.NetworkOpenGuard?,
            advertisedBitDepth: Int?,
            advertisedSamplingRate: Int?,
        ): NetworkPipelineBundle {
            openNetworkPipelineCallCount++
            lastAdvertisedBitDepth = advertisedBitDepth
            lastAdvertisedSamplingRate = advertisedSamplingRate
            if (networkThrows != null) throw networkThrows
            val format = bundleFormat ?: error("bundleFormat not configured")
            return NetworkPipelineBundle(
                sourceFormat = format,
                pipeline = BufferedSourcePipeline.wrap(
                    upstream = upstreamSource,
                    format = format,
                    threadName = "fake-http-producer",
                ),
                descriptor = NetworkStreamDescriptor(
                    observedContentType = "audio/flac",
                    rangeUnsupported = false,
                    transcodingVerdict = TranscodingVerdict.Clean,
                ),
            )
        }

        override fun probeFormat(uriString: String, displayName: String): SourceFormat {
            probeFormatCallCount++
            return localFormat ?: throw IllegalStateException("probeFormat not configured")
        }

        override fun probeMimeType(uriString: String, requestMimeType: String?): String? =
            requestMimeType ?: "audio/flac"

        override fun createBufferedFlacPipeline(
            uriString: String,
            displayName: String,
            producerPriority: Int?,
        ): BufferedSourcePipeline.Pipeline {
            val format = localFormat ?: error("localFormat not configured for FLAC pipeline")
            return BufferedSourcePipeline.wrap(
                upstream = SilentPcmSource(),
                format = format,
                threadName = "fake-flac-producer",
            )
        }

        override fun createBufferedFfmpegPipeline(
            uriString: String,
            displayName: String,
            producerPriority: Int?,
        ): BufferedSourcePipeline.Pipeline {
            val format = localFormat ?: error("localFormat not configured for FFmpeg pipeline")
            return BufferedSourcePipeline.wrap(
                upstream = SilentPcmSource(),
                format = format,
                threadName = "fake-ffmpeg-producer",
            )
        }

        override fun buildFlacSourceMetadata(
            sampleRateHz: Int,
            channelCount: Int,
            bitDepth: Int,
            durationMs: Long?,
            replayGain: ReplayGainTags?,
        ): SourceMetadata = SourceMetadataFactory.forFlac(sampleRateHz, channelCount, bitDepth, durationMs, replayGain)

        override fun buildFfmpegSourceMetadata(
            ffmpegSource: com.voxmachinaaudio.player.audio.decode.FfmpegPcmSource,
            durationMs: Long?,
        ): SourceMetadata = throw UnsupportedOperationException("Not used in network dispatch tests")
    }

    /**
     * Minimal silent [PcmFloatSource] that tracks whether [close] was called.
     */
    class TrackingPcmSource : PcmFloatSource {
        var closeCalled = false
            private set

        override val sampleRateHz: Int get() = 48000
        override val channelCount: Int get() = 2
        override val sourceBitDepth: Int get() = 24
        override val isExhausted: Boolean get() = true

        override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int = 0

        override fun close() {
            closeCalled = true
        }
    }

    /** Silent [PcmFloatSource] that discards close calls (used when close tracking isn't needed). */
    class SilentPcmSource : PcmFloatSource {
        override val sampleRateHz: Int get() = 48000
        override val channelCount: Int get() = 2
        override val sourceBitDepth: Int get() = 24
        override val isExhausted: Boolean get() = true

        override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int = 0
        override fun close() { /* no-op */ }
    }
}
