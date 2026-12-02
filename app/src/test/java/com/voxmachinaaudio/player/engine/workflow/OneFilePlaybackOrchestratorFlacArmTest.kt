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
import com.voxmachinaaudio.player.audio.diagnostics.DecoderPath
import com.voxmachinaaudio.player.audio.diagnostics.ReplayGainTags
import com.voxmachinaaudio.player.audio.diagnostics.SourceMetadata
import com.voxmachinaaudio.player.audio.diagnostics.SourceMetadataFactory
import com.voxmachinaaudio.player.audio.source.BufferedSourcePipeline
import com.voxmachinaaudio.player.audio.source.SourceFormat
import com.voxmachinaaudio.player.audio.source.network.HttpFlacStreamSource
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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Rite of the Sightless Decoder, Gate 2 §11.1 — Logis P0 cure.
 *
 * [OneFilePlaybackOrchestrator.buildPipeline]'s HTTP branch discriminates on
 * `bundle.pipeline.upstream as? HttpFlacStreamSource` (`:451`) to select
 * [OneFilePlaybackOrchestrator]'s private `PreparedPipeline.Flac` arm — a branch the
 * pre-existing [OneFilePlaybackOrchestratorNetworkTest] fake never exercises (its fake
 * resolver always wraps a plain [PcmFloatSource], never a real `HttpFlacStreamSource`).
 * The native libFLAC decode itself is NOT exercised here (JVM cannot load the native
 * library) — an UN-OPENED [HttpFlacStreamSource] is a safe [PcmFloatSource] stand-in:
 * every getter/method on an un-opened instance returns its zero/empty default and
 * [HttpFlacStreamSource.close] is a documented no-op-safe teardown before [open][HttpFlacStreamSource.open]
 * (mirrors the native-unavailable JVM-boundary discipline [HttpIntegerStreamSourceTest]
 * and [HttpFlacIntegerStreamSourceTest] already establish for the integer sibling).
 *
 * Covers:
 * - `PreparedPipeline.Flac` selection (the FLAC arm runs, not the ffmpeg arm).
 * - `resolver.buildFlacSourceMetadata(...).copy(...)` — codec/decoderPath truth,
 *   `sourceIdentifier`/`streamTags` completion (I36 / Gate 5 parity).
 * - `snapshot()`'s FLAC-arm `networkRangeUnsupportedLive` fallback
 *   (`preparedNetworkSource?.rangeUnsupported ?: preparedNetworkFlacSource?.rangeUnsupported`).
 * - `clearProbeState()` (via [OneFilePlaybackOrchestrator.reset]) closes the FLAC-arm
 *   source cleanly — no crash, no leaked [NetworkInputStream].
 */
class OneFilePlaybackOrchestratorFlacArmTest {

    private lateinit var server: MockWebServer
    private val client = OkHttpClient()

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun openFlacStream(): NetworkInputStream {
        server.enqueue(MockResponse().setBody("flac-bytes").setResponseCode(200).addHeader("Content-Type", "audio/flac"))
        val url = server.url("/track.flac").toString()
        val outcome = NetworkInputStream.open(url = url, client = client)
        check(outcome is StreamOpenOutcome.Success) { "Expected Success, got $outcome" }
        return outcome.stream
    }

    /**
     * TA1 (what tested): Drives a real (un-opened) [HttpFlacStreamSource] through
     *   [OneFilePlaybackOrchestrator.selectSource] → [probe][OneFilePlaybackOrchestrator.probe]
     *   → [buildPipeline][OneFilePlaybackOrchestrator.buildPipeline] via [FlacArmFakeResolver]
     *   and asserts the `PreparedPipeline.Flac` discriminant fires (`buildPipeline:407`) —
     *   the branch [OneFilePlaybackOrchestratorNetworkTest]'s fake never exercises — then
     *   asserts [orch.sourceMetadata]'s codec/decoderPath/sourceIdentifier/streamTags fields
     *   are exactly what `resolver.buildFlacSourceMetadata(...).copy(...)` constructs.
     *
     * TA2 (user-observable): A listener opening an HTTP FLAC network stream sees the
     *   Engine's own diagnostics correctly attest `codec == "FLAC"` and
     *   `decoderPath == SOFTWARE_FLAC` — never an ffmpeg-labeled or blank attestation for
     *   a track that libFLAC actually decoded — and sees a populated track identifier in
     *   Now Playing / diagnostics screens.
     *
     * TA3 (semantics): Preserves Rite of the Sightless Decoder Gate 2 §11.1's codec-name
     *   hazard cure — the FLAC arm's OWN metadata construction (`buildFlacSourceMetadata`),
     *   never `ffmpegCodecToEngineName`/`forHttpStream`, is the source of truth when the
     *   FLAC arm actually ran.
     */
    @Test
    fun `HTTP FLAC arm selects PreparedPipeline Flac and labels SOFTWARE_FLAC via buildFlacSourceMetadata`() {
        val flacSource = HttpFlacStreamSource(openFlacStream(), StreamHandleRegistry())
        val fake = FlacArmFakeResolver(upstream = flacSource)
        val orch = OneFilePlaybackOrchestrator(fake)
        orch.selectSource(
            OneFilePlaybackRequest(
                uriString = "https://server/rest/stream.view?id=item1",
                displayName = "flac-arm-track",
                mimeType = "audio/flac",
            )
        )

        val probeResult = orch.probe(48000, 2)
        assertTrue("Expected Ready, got $probeResult", probeResult is ProbeOutcome.Ready)

        val buildResult = orch.buildPipeline()
        assertTrue("Expected PipelineOutcome.Ready, got $buildResult", buildResult is PipelineOutcome.Ready)

        val meta = orch.sourceMetadata()
        assertTrue("Expected non-null sourceMetadata on the FLAC arm", meta != null)
        // buildFlacSourceMetadata (NOT ffmpegCodecToEngineName / forHttpStream) — the
        // FLAC arm's own metadata construction (campaign doc §3 Gate 2 codec-name hazard).
        assertEquals("FLAC", meta!!.codec)
        assertEquals(DecoderPath.SOFTWARE_FLAC, meta.decoderPath)
        // .copy() completion: sourceIdentifier populated (I36 — non-null for network
        // sessions), streamTags null (unopened source never populated _streamTags).
        assertEquals("flac-arm-track", meta.sourceIdentifier)
        assertNull(meta.streamTags)
    }

    /**
     * TA1 (what tested): After the FLAC arm is built, asserts
     *   [OneFilePlaybackOrchestrator.snapshot]'s `networkRangeUnsupportedLive` field
     *   resolves through the `preparedNetworkSource?.rangeUnsupported ?:
     *   preparedNetworkFlacSource?.rangeUnsupported` fallback chain's SECOND arm (since
     *   this session's ffmpeg-side `preparedNetworkSource` is null on the FLAC arm), and
     *   cross-checks the value against the live [HttpFlacStreamSource.rangeUnsupported]
     *   the fake resolver actually wraps.
     *
     * TA2 (user-observable): Range-support diagnostics (used to gate seek behavior on a
     *   network stream) report correctly for an HTTP FLAC track — a listener does not see
     *   a stale/default `false` reported for range support merely because the ffmpeg arm's
     *   slot is empty on a FLAC-arm session.
     *
     * TA3 (semantics): Preserves the `?:` fallback chain's contract that
     *   `networkRangeUnsupportedLive` always reflects whichever arm's source is actually
     *   live, never silently defaulting when the OTHER arm's slot happens to be null.
     */
    @Test
    fun `snapshot networkRangeUnsupportedLive falls back to the FLAC arm source`() {
        val flacSource = HttpFlacStreamSource(openFlacStream(), StreamHandleRegistry())
        val fake = FlacArmFakeResolver(upstream = flacSource)
        val orch = OneFilePlaybackOrchestrator(fake)
        orch.selectSource(
            OneFilePlaybackRequest(
                uriString = "https://server/rest/stream.view?id=item1",
                displayName = "flac-arm-track",
                mimeType = "audio/flac",
            )
        )
        orch.probe(48000, 2)
        orch.buildPipeline()

        val snap = orch.snapshot()
        // ffmpeg arm's preparedNetworkSource is null on this session — the `?:` chain
        // resolves through preparedNetworkFlacSource, mirroring the live
        // NetworkInputStream.rangeUnsupported (false — MockWebServer honored no seek yet).
        assertEquals(false, snap.networkRangeUnsupportedLive)
        assertFalse(flacSource.rangeUnsupported)
    }

    /**
     * TA1 (what tested): After the FLAC arm is built, calls
     *   [OneFilePlaybackOrchestrator.reset] (which invokes `cleanupPipeline()` — closing
     *   `preparedPipeline`, which owns `flacSource` — followed by `clearProbeState()`,
     *   which clears `preparedNetworkFlacSource`) and asserts no exception is thrown even
     *   though `flacSource` was never actually `FlacNativeBridge.open()`'d, then asserts
     *   [orch.snapshot]'s `networkDescriptor` and `networkRangeUnsupportedLive` are both
     *   `null` afterward.
     *
     * TA2 (user-observable): Stopping/replacing an HTTP FLAC network track never crashes
     *   the playback engine and never leaks a [NetworkInputStream] or stale network
     *   diagnostics into the NEXT track's session — a listener skipping tracks sees a
     *   clean transition, not a stuck or carried-over network state.
     *
     * TA3 (semantics): Preserves teardown safety for a FLAC-arm session whose native
     *   decoder was never actually opened (the JVM-boundary un-opened-source discipline
     *   this test class's own KDoc documents) — `close()`/`reset()` must remain a
     *   documented no-op-safe path, never assume an opened native handle exists.
     */
    @Test
    fun `clearProbeState via reset closes the FLAC arm source without crash`() {
        val flacSource = HttpFlacStreamSource(openFlacStream(), StreamHandleRegistry())
        val fake = FlacArmFakeResolver(upstream = flacSource)
        val orch = OneFilePlaybackOrchestrator(fake)
        orch.selectSource(
            OneFilePlaybackRequest(
                uriString = "https://server/rest/stream.view?id=item1",
                displayName = "flac-arm-track",
                mimeType = "audio/flac",
            )
        )
        orch.probe(48000, 2)
        orch.buildPipeline()

        // reset() → cleanupPipeline() (closes preparedPipeline, which owns flacSource)
        // + clearProbeState() (clears preparedNetworkFlacSource) — must not throw even
        // though flacSource was never actually FlacNativeBridge.open()'d.
        orch.reset()

        val snapAfterReset = orch.snapshot()
        assertNull("networkDescriptor must be cleared after reset", snapAfterReset.networkDescriptor)
        assertNull("networkRangeUnsupportedLive must be cleared after reset", snapAfterReset.networkRangeUnsupportedLive)
    }

    /**
     * Fake resolver whose [openNetworkPipeline] wraps a caller-supplied upstream
     * (here, a real un-opened [HttpFlacStreamSource]) — mirrors
     * `OneFilePlaybackOrchestratorNetworkTest.NetworkFakePlaybackSourceResolver`
     * but does not itself construct the upstream, so a concrete decoder-typed
     * instance can be injected for the discriminant at `buildPipeline:407` to fire.
     */
    private class FlacArmFakeResolver(
        private val upstream: PcmFloatSource,
    ) : PlaybackSourceResolver {
        override fun openNetworkPipeline(
            uriString: String,
            advertisedMimeType: String?,
            displayName: String,
            sourceServerId: String?,
            openGuard: com.voxmachinaaudio.player.network.stream.NetworkOpenGuard?,
            advertisedBitDepth: Int?,
            advertisedSamplingRate: Int?,
        ): NetworkPipelineBundle {
            val format = SourceFormat(sampleRateHz = 44100, channelCount = 2, sourceBitDepth = 16, description = displayName)
            return NetworkPipelineBundle(
                sourceFormat = format,
                pipeline = BufferedSourcePipeline.wrap(
                    upstream = upstream,
                    format = format,
                    threadName = "fake-flac-arm-producer",
                ),
                descriptor = NetworkStreamDescriptor(
                    observedContentType = "audio/flac",
                    rangeUnsupported = false,
                    transcodingVerdict = TranscodingVerdict.Clean,
                ),
            )
        }

        override fun probeFormat(uriString: String, displayName: String): SourceFormat =
            throw UnsupportedOperationException("Not used — HTTP dispatch only")

        override fun probeMimeType(uriString: String, requestMimeType: String?): String? =
            requestMimeType ?: "audio/flac"

        override fun createBufferedFlacPipeline(
            uriString: String,
            displayName: String,
            producerPriority: Int?,
        ): BufferedSourcePipeline.Pipeline =
            throw UnsupportedOperationException("Not used — HTTP dispatch only")

        override fun createBufferedFfmpegPipeline(
            uriString: String,
            displayName: String,
            producerPriority: Int?,
        ): BufferedSourcePipeline.Pipeline =
            throw UnsupportedOperationException("Not used — HTTP dispatch only")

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
        ): SourceMetadata = throw UnsupportedOperationException("Not used — FLAC arm only")
    }
}
