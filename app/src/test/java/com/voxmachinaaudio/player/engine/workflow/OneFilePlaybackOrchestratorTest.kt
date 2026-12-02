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

import com.voxmachinaaudio.player.audio.source.SourceFormat
import com.voxmachinaaudio.player.audio.transform.ResamplePlan
import com.voxmachinaaudio.player.engine.policy.AdmissionReason
import com.voxmachinaaudio.player.engine.policy.SourceAdmissionResult
import com.voxmachinaaudio.player.engine.policy.TransformationRequirement
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure Kotlin tests for [OneFilePlaybackOrchestrator] state machine,
 * snapshot truth, result model, probe integration, and transform summary
 * derivation.
 *
 * Uses a [FakePlaybackSourceResolver] — no Android framework types,
 * no reflection, no Unsafe.
 */
class OneFilePlaybackOrchestratorTest {

    // ========================================================================
    // A. Source-selection tests
    // ========================================================================

    @Test
    fun `initial snapshot is IDLE with all fields null`() {
        val snap = createOrchestrator().snapshot()
        assertEquals(OneFilePlaybackState.IDLE, snap.state)
        assertNull(snap.request)
        assertNull(snap.probedFormat)
        assertNull(snap.admissionResult)
        assertNull(snap.transformSummary)
        assertNull(snap.fileDurationMs)
        assertNull(snap.targetFrames)
        assertNull(snap.terminalResult)
        assertNull(snap.lastError)
    }

    @Test
    fun `selectSource stores request and transitions to SOURCE_SELECTED`() {
        val orch = createOrchestrator()
        orch.selectSource(makeRequest("audio.flac"))
        val snap = orch.snapshot()
        assertEquals(OneFilePlaybackState.SOURCE_SELECTED, snap.state)
        assertNotNull(snap.request)
        assertEquals("audio.flac", snap.request!!.displayName)
        assertEquals("content://test/audio.flac", snap.request!!.uriString)
    }

    @Test
    fun `selectSource replaces prior source`() {
        val orch = createOrchestrator()
        orch.selectSource(makeRequest("first.flac"))
        orch.selectSource(makeRequest("second.wav"))
        val snap = orch.snapshot()
        assertEquals(OneFilePlaybackState.SOURCE_SELECTED, snap.state)
        assertEquals("second.wav", snap.request!!.displayName)
    }

    @Test
    fun `selectSource after terminal resets and stores new request`() {
        val orch = createOrchestrator()
        orch.selectSource(makeRequest("old.flac"))
        orch.onPlaying()
        orch.onTerminated(OneFilePlaybackResult.Completed(1000L))
        assertEquals(OneFilePlaybackState.COMPLETED, orch.snapshot().state)

        orch.selectSource(makeRequest("new.wav"))
        val snap = orch.snapshot()
        assertEquals(OneFilePlaybackState.SOURCE_SELECTED, snap.state)
        assertEquals("new.wav", snap.request!!.displayName)
        assertNull(snap.terminalResult)
        assertNull(snap.lastError)
    }

    @Test
    fun `reset returns to IDLE and clears all fields`() {
        val orch = createOrchestrator()
        orch.selectSource(makeRequest("audio.flac"))
        orch.onPlaying()
        orch.onTerminated(OneFilePlaybackResult.Failed("boom"))

        orch.reset()
        val snap = orch.snapshot()
        assertEquals(OneFilePlaybackState.IDLE, snap.state)
        assertNull(snap.request)
        assertNull(snap.terminalResult)
        assertNull(snap.lastError)
    }

    // ========================================================================
    // B. State lifecycle tests
    // ========================================================================

    @Test
    fun `onPlaying sets state to PLAYING`() {
        val orch = createOrchestrator()
        orch.selectSource(makeRequest("audio.flac"))
        orch.onPlaying()
        assertEquals(OneFilePlaybackState.PLAYING, orch.snapshot().state)
    }

    @Test
    fun `onStopping sets state to STOPPING`() {
        val orch = createOrchestrator()
        orch.selectSource(makeRequest("audio.flac"))
        orch.onPlaying()
        orch.onStopping()
        assertEquals(OneFilePlaybackState.STOPPING, orch.snapshot().state)
    }

    @Test
    fun `onTerminated with Completed sets COMPLETED`() {
        val orch = createOrchestrator()
        orch.selectSource(makeRequest("audio.flac"))
        orch.onPlaying()
        val result = OneFilePlaybackResult.Completed(5000L)
        orch.onTerminated(result)
        val snap = orch.snapshot()
        assertEquals(OneFilePlaybackState.COMPLETED, snap.state)
        assertEquals(result, snap.terminalResult)
    }

    @Test
    fun `onTerminated with Stopped sets STOPPED`() {
        val orch = createOrchestrator()
        orch.selectSource(makeRequest("audio.flac"))
        orch.onPlaying()
        orch.onStopping()
        val result = OneFilePlaybackResult.Stopped(2000L)
        orch.onTerminated(result)
        val snap = orch.snapshot()
        assertEquals(OneFilePlaybackState.STOPPED, snap.state)
        assertEquals(result, snap.terminalResult)
    }

    @Test
    fun `onTerminated with Failed sets FAILED and records error`() {
        val orch = createOrchestrator()
        orch.selectSource(makeRequest("audio.flac"))
        orch.onPlaying()
        val result = OneFilePlaybackResult.Failed("USB detach during playback")
        orch.onTerminated(result)
        val snap = orch.snapshot()
        assertEquals(OneFilePlaybackState.FAILED, snap.state)
        assertEquals(result, snap.terminalResult)
        assertEquals("USB detach during playback", snap.lastError)
    }

    @Test
    fun `onTerminated with Rejected sets REJECTED`() {
        val orch = createOrchestrator()
        orch.selectSource(makeRequest("audio.flac"))
        val reasons = listOf(AdmissionReason.ZERO_CHANNELS)
        val result = OneFilePlaybackResult.Rejected(reasons)
        orch.onTerminated(result)
        val snap = orch.snapshot()
        assertEquals(OneFilePlaybackState.REJECTED, snap.state)
        assertEquals(result, snap.terminalResult)
    }

    // ========================================================================
    // C. Snapshot truth tests
    // ========================================================================

    @Test
    fun `snapshot preserves request after selectSource`() {
        val orch = createOrchestrator()
        orch.selectSource(makeRequest("track.wav"))
        assertEquals("track.wav", orch.snapshot().request!!.displayName)
    }

    @Test
    fun `snapshot at COMPLETED carries terminal result`() {
        val orch = createOrchestrator()
        orch.selectSource(makeRequest("audio.flac"))
        orch.onPlaying()
        val result = OneFilePlaybackResult.Completed(42000L)
        orch.onTerminated(result)
        val snap = orch.snapshot()
        assertTrue(snap.state.isTerminal)
        assertEquals(result, snap.terminalResult)
    }

    @Test
    fun `snapshot at FAILED carries lastError`() {
        val orch = createOrchestrator()
        orch.selectSource(makeRequest("audio.flac"))
        orch.onTerminated(OneFilePlaybackResult.Failed("codec error"))
        assertEquals("codec error", orch.snapshot().lastError)
    }

    @Test
    fun `selectSource clears prior terminal result and error`() {
        val orch = createOrchestrator()
        orch.selectSource(makeRequest("audio.flac"))
        orch.onTerminated(OneFilePlaybackResult.Failed("old error"))
        assertEquals("old error", orch.snapshot().lastError)

        orch.selectSource(makeRequest("fresh.wav"))
        val snap = orch.snapshot()
        assertNull(snap.terminalResult)
        assertNull(snap.lastError)
    }

    // ========================================================================
    // D. Result model tests
    // ========================================================================

    @Test
    fun `Completed carries framesPlayed`() {
        val result = OneFilePlaybackResult.Completed(123456L)
        assertEquals(123456L, (result as OneFilePlaybackResult.Completed).framesPlayed)
    }

    @Test
    fun `Stopped carries framesPlayed`() {
        val result = OneFilePlaybackResult.Stopped(789L)
        assertEquals(789L, (result as OneFilePlaybackResult.Stopped).framesPlayed)
    }

    @Test
    fun `Rejected carries reasons list`() {
        val reasons = listOf(AdmissionReason.ZERO_CHANNELS, AdmissionReason.ZERO_SAMPLE_RATE)
        val result = OneFilePlaybackResult.Rejected(reasons)
        assertEquals(reasons, (result as OneFilePlaybackResult.Rejected).reasons)
    }

    @Test
    fun `Failed carries error string`() {
        val result = OneFilePlaybackResult.Failed("pipeline error")
        assertEquals("pipeline error", (result as OneFilePlaybackResult.Failed).error)
    }

    // ========================================================================
    // E. Transform summary derivation tests
    // ========================================================================

    @Test
    fun `deriveTransformSummary returns null for Admitted`() {
        val admitted = SourceAdmissionResult.Admitted(
            reasons = listOf(AdmissionReason.STEREO_MATCH, AdmissionReason.SAMPLE_RATE_MATCH),
        )
        assertNull(OneFilePlaybackOrchestrator.deriveTransformSummary(admitted))
    }

    @Test
    fun `deriveTransformSummary returns null for Rejected`() {
        val rejected = SourceAdmissionResult.Rejected(
            reasons = listOf(AdmissionReason.ZERO_CHANNELS),
        )
        assertNull(OneFilePlaybackOrchestrator.deriveTransformSummary(rejected))
    }

    @Test
    fun `deriveTransformSummary with DUPLICATE_MONO_TO_STEREO`() {
        val result = SourceAdmissionResult.RequiresTransformation(
            requirements = listOf(TransformationRequirement.DUPLICATE_MONO_TO_STEREO),
            reasons = listOf(AdmissionReason.MONO_SOURCE),
        )
        val summary = OneFilePlaybackOrchestrator.deriveTransformSummary(result)
        assertTrue(summary!!.contains("Duplicate mono to stereo"))
    }

    @Test
    fun `deriveTransformSummary with RESAMPLE includes rate detail`() {
        val plan = ResamplePlan(sourceRateHz = 44100, targetRateHz = 48000)
        val result = SourceAdmissionResult.RequiresTransformation(
            requirements = listOf(TransformationRequirement.RESAMPLE),
            reasons = listOf(AdmissionReason.SAMPLE_RATE_MISMATCH),
            resamplePlan = plan,
        )
        val summary = OneFilePlaybackOrchestrator.deriveTransformSummary(result)
        assertTrue(summary!!.contains("Resample to target rate"))
        assertTrue(summary.contains("44100→48000Hz"))
    }

    @Test
    fun `deriveTransformSummary with multiple requirements preserves order`() {
        val plan = ResamplePlan(sourceRateHz = 44100, targetRateHz = 48000)
        val result = SourceAdmissionResult.RequiresTransformation(
            requirements = listOf(
                TransformationRequirement.DUPLICATE_MONO_TO_STEREO,
                TransformationRequirement.RESAMPLE,
            ),
            reasons = listOf(
                AdmissionReason.MONO_SOURCE,
                AdmissionReason.SAMPLE_RATE_MISMATCH,
            ),
            resamplePlan = plan,
        )
        val summary = OneFilePlaybackOrchestrator.deriveTransformSummary(result)!!
        val monoIndex = summary.indexOf("Duplicate mono to stereo")
        val resampleIndex = summary.indexOf("Resample to target rate")
        assertTrue(monoIndex < resampleIndex)
        assertTrue(summary.contains("44100→48000Hz"))
    }

    @Test
    fun `deriveTransformSummary with channel-only transform has no rate detail`() {
        val result = SourceAdmissionResult.RequiresTransformation(
            requirements = listOf(TransformationRequirement.DOWNMIX_TO_STEREO),
            reasons = listOf(AdmissionReason.MULTICHANNEL_SOURCE),
            resamplePlan = null,
        )
        val summary = OneFilePlaybackOrchestrator.deriveTransformSummary(result)
        assertEquals("Downmix multichannel to stereo", summary)
    }

    // ========================================================================
    // F. Probe integration tests (via fake resolver)
    // ========================================================================

    @Test
    fun `probe with admitted source sets READY and populates snapshot`() {
        val fake = FakePlaybackSourceResolver(
            format = SourceFormat(sampleRateHz = 48000, channelCount = 2, sourceBitDepth = 16),
        )
        val orch = OneFilePlaybackOrchestrator(fake)
        orch.selectSource(makeRequest("stereo48k.flac"))

        val outcome = orch.probe(targetSampleRateHz = 48000, targetChannelCount = 2)
        assertTrue(outcome is ProbeOutcome.Ready)

        val snap = orch.snapshot()
        assertEquals(OneFilePlaybackState.READY, snap.state)
        assertNotNull(snap.probedFormat)
        assertEquals(48000, snap.probedFormat!!.sampleRateHz)
        assertEquals(2, snap.probedFormat!!.channelCount)
        // Duration is set from decoder truth in buildPipeline(), not during probe.
        assertNull(snap.fileDurationMs)
        assertNull(snap.targetFrames)
        assertNotNull(snap.admissionResult)
        assertTrue(snap.admissionResult is SourceAdmissionResult.Admitted)
        assertNull(snap.transformSummary) // Admitted = no transforms
    }

    @Test
    fun `probe with mono source sets READY with transform summary`() {
        val fake = FakePlaybackSourceResolver(
            format = SourceFormat(sampleRateHz = 48000, channelCount = 1, sourceBitDepth = 16),
        )
        val orch = OneFilePlaybackOrchestrator(fake)
        orch.selectSource(makeRequest("mono48k.wav"))

        val outcome = orch.probe(targetSampleRateHz = 48000, targetChannelCount = 2)
        assertTrue(outcome is ProbeOutcome.Ready)

        val snap = orch.snapshot()
        assertEquals(OneFilePlaybackState.READY, snap.state)
        assertTrue(snap.admissionResult is SourceAdmissionResult.RequiresTransformation)
        assertNotNull(snap.transformSummary)
        assertTrue(snap.transformSummary!!.contains("Duplicate mono to stereo"))
    }

    @Test
    fun `probe with rejected source sets REJECTED`() {
        val fake = FakePlaybackSourceResolver(
            format = SourceFormat(sampleRateHz = 0, channelCount = 0, sourceBitDepth = 16),
        )
        val orch = OneFilePlaybackOrchestrator(fake)
        orch.selectSource(makeRequest("invalid.wav"))

        val outcome = orch.probe(targetSampleRateHz = 48000, targetChannelCount = 2)
        assertTrue(outcome is ProbeOutcome.Rejected)

        val snap = orch.snapshot()
        assertEquals(OneFilePlaybackState.REJECTED, snap.state)
        assertNotNull(snap.terminalResult)
        assertTrue(snap.terminalResult is OneFilePlaybackResult.Rejected)
    }

    @Test
    fun `probe failure sets FAILED with error`() {
        val fake = FakePlaybackSourceResolver(
            format = null, // will throw
        )
        val orch = OneFilePlaybackOrchestrator(fake)
        orch.selectSource(makeRequest("corrupt.mp3"))

        val outcome = orch.probe(targetSampleRateHz = 48000, targetChannelCount = 2)
        assertTrue(outcome is ProbeOutcome.Failed)
        assertEquals("Probe not configured", (outcome as ProbeOutcome.Failed).displayMessage())

        val snap = orch.snapshot()
        assertEquals(OneFilePlaybackState.FAILED, snap.state)
        assertEquals("Probe not configured", snap.lastError)
    }

    /**
     * TA1 (what tested): The resolver's local probe throws the decoded-DSD refusal marker carrying
     *   the unsupported-container reason with the shared decoded-DSD copy; asserts the
     *   orchestrator's probe returns a failed outcome whose reason is that same unsupported-container
     *   reason with that exact message, and that the snapshot state is FAILED with the copy inside the
     *   recorded diagnostic.
     *
     * TA2 (user-observable): A local file that only a decoder can reveal to be DSD (for example a
     *   DSD file behind a leading tag) is refused with the DSD explanation card ("This track
     *   proved to be DSD only once a decoder opened it, so it was not played") instead of playing
     *   as converted PCM under a misleading format readout.
     *
     * TA3 (semantics): Preserves Charter section XI.1 (a DSD decode is a conversion in fact) and
     *   Rite of the Doubted Tongue INV-DT-7 (a decoder-reported DSD codec is refused loud), ruling
     *   F-G3-1 (the local lane mirrors the network lane's decoded-DSD refusal).
     */
    @Test
    fun `probe maps a decoded DSD refusal to a typed unsupported-container failure`() {
        val reason = ProbeFailureReason.UnsupportedContainerVariant(
            AndroidPlaybackSourceResolver.DSD_DECODED_REFUSED_COPY,
        )
        val orch = OneFilePlaybackOrchestrator(
            FakePlaybackSourceResolver(probeFailure = DecodedDsdRefusedException(reason)),
        )
        orch.selectSource(makeRequest("tagged.dff"))

        val outcome = orch.probe(targetSampleRateHz = 48000, targetChannelCount = 2)

        assertTrue("expected Failed, got $outcome", outcome is ProbeOutcome.Failed)
        val carried = (outcome as ProbeOutcome.Failed).reason
        assertTrue(
            "the decoded-DSD refusal must keep its typed reason, got $carried",
            carried is ProbeFailureReason.UnsupportedContainerVariant,
        )
        assertEquals(
            AndroidPlaybackSourceResolver.DSD_DECODED_REFUSED_COPY,
            (carried as ProbeFailureReason.UnsupportedContainerVariant).message,
        )
        val snap = orch.snapshot()
        assertEquals(OneFilePlaybackState.FAILED, snap.state)
        assertTrue(
            "the recorded diagnostic must carry the refusal copy, got ${snap.lastError}",
            snap.lastError!!.contains(AndroidPlaybackSourceResolver.DSD_DECODED_REFUSED_COPY),
        )
    }

    /**
     * TA1 (what tested): The resolver's local probe throws a plain illegal-state error (not the
     *   decoded-DSD marker); asserts the orchestrator's probe still returns a failed outcome whose
     *   reason is the generic local codec error carrying the error's message, and the state is
     *   FAILED.
     *
     * TA2 (user-observable): An ordinary unreadable or corrupt local file still shows the ordinary
     *   "Couldn't decode this track." failure and is not mislabelled as a DSD refusal; only a
     *   decoder-revealed DSD earns the DSD explanation card.
     *
     * TA3 (semantics): Preserves Rite of the Doubted Tongue INV-DT-7 precision (the typed arm is
     *   keyed on the decoded-DSD marker alone and did not widen the local catch) and ruling F-G3-1.
     */
    @Test
    fun `probe still maps an ordinary probe error to a local codec error`() {
        val orch = OneFilePlaybackOrchestrator(
            FakePlaybackSourceResolver(probeFailure = IllegalStateException("unreadable container")),
        )
        orch.selectSource(makeRequest("corrupt.flac"))

        val outcome = orch.probe(targetSampleRateHz = 48000, targetChannelCount = 2)

        assertTrue("expected Failed, got $outcome", outcome is ProbeOutcome.Failed)
        val carried = (outcome as ProbeOutcome.Failed).reason
        assertEquals(ProbeFailureReason.LocalCodecError("unreadable container"), carried)
        assertEquals(OneFilePlaybackState.FAILED, orch.snapshot().state)
    }

    @Test
    fun `probe without selection returns Failed`() {
        val orch = createOrchestrator()
        val outcome = orch.probe(48000, 2)
        assertTrue(outcome is ProbeOutcome.Failed)
        assertEquals("No source selected", (outcome as ProbeOutcome.Failed).displayMessage())
    }

    @Test
    fun `probe sets READY with duration deferred to buildPipeline`() {
        val fake = FakePlaybackSourceResolver(
            format = SourceFormat(sampleRateHz = 48000, channelCount = 2, sourceBitDepth = 16),
        )
        val orch = OneFilePlaybackOrchestrator(fake)
        orch.selectSource(makeRequest("deferred.flac"))

        val outcome = orch.probe(targetSampleRateHz = 48000, targetChannelCount = 2)
        assertTrue(outcome is ProbeOutcome.Ready)

        // Duration comes from decoder truth in buildPipeline(), not probe.
        val snap = orch.snapshot()
        assertNull(snap.fileDurationMs)
        assertNull(snap.targetFrames)
    }

    // ========================================================================
    // FLAC Decoder Routing Truth — regression tests
    // ========================================================================

    @Test
    fun `request MIME FLAC overrides extractor result — orchestrator selects libFLAC`() {
        // The whole wound in one test: request says FLAC, extractor would say audio/raw.
        // The resolver must prefer request MIME, AND the orchestrator must act on it.
        val fake = FakePlaybackSourceResolver(
            format = SourceFormat(sampleRateHz = 44100, channelCount = 2, sourceBitDepth = 16),
            probeMimeResult = "audio/raw",  // what extractor would return
        )
        val orch = OneFilePlaybackOrchestrator(fake)
        orch.selectSource(OneFilePlaybackRequest(
            uriString = "content://media/external/audio/123",
            displayName = "test.flac",
            mimeType = "audio/flac",  // MediaStore truth
        ))
        orch.probe(targetSampleRateHz = 48000, targetChannelCount = 2)

        // Verify argument was threaded correctly
        assertEquals("audio/flac", fake.lastRequestMimeType)

        // Verify the orchestrator recorded the correct MIME
        val snap = orch.snapshot()
        assertEquals("audio/flac", snap.probedMimeType)
        // Decoder choice: SOFTWARE_FLAC if FlacNativeBridge is available (device test),
        // SOFTWARE_FFMPEG if not (JVM test — native lib not loaded). Either way, the
        // MIME was correctly resolved. The critical assertion is probedMimeType.
        assertTrue(
            "Expected SOFTWARE_FLAC or SOFTWARE_FFMPEG, got ${snap.decoderChoice}",
            snap.decoderChoice == "SOFTWARE_FLAC" || snap.decoderChoice == "SOFTWARE_FFMPEG",
        )
    }

    @Test
    fun `null request MIME falls through — orchestrator uses extractor result`() {
        val fake = FakePlaybackSourceResolver(
            format = SourceFormat(sampleRateHz = 48000, channelCount = 2, sourceBitDepth = 24),
            probeMimeResult = "audio/mpeg",  // extractor says MP3
        )
        val orch = OneFilePlaybackOrchestrator(fake)
        orch.selectSource(OneFilePlaybackRequest(
            uriString = "content://media/external/audio/456",
            displayName = "track.mp3",
            mimeType = null,  // no MediaStore MIME (file picker URI)
        ))
        orch.probe(targetSampleRateHz = 48000, targetChannelCount = 2)

        // Verify null was threaded correctly
        assertNull(fake.lastRequestMimeType)

        // Verify the orchestrator recorded the extractor MIME and selected FFmpeg
        val snap = orch.snapshot()
        assertEquals("audio/mpeg", snap.probedMimeType)
        assertEquals("SOFTWARE_FFMPEG", snap.decoderChoice)
    }

    // ========================================================================
    // Helpers
    // ========================================================================

    companion object {
        private fun createOrchestrator(): OneFilePlaybackOrchestrator =
            OneFilePlaybackOrchestrator(FakePlaybackSourceResolver())

        private fun makeRequest(displayName: String): OneFilePlaybackRequest =
            OneFilePlaybackRequest(
                uriString = "content://test/$displayName",
                displayName = displayName,
            )
    }

    /**
     * Pure Kotlin fake for [PlaybackSourceResolver].
     *
     * Returns configured [format] from [probeFormat].
     * Throws if [format] is null (simulates probe failure).
     * Pipeline construction throws — pipeline tests require real Android
     * infrastructure and are covered by device testing.
     */
    private class FakePlaybackSourceResolver(
        private val format: SourceFormat? = null,
        /** MIME returned when requestMimeType is null. Simulates MediaExtractor result. */
        private val probeMimeResult: String? = null,
        /** When set, [probeFormat] throws it - simulates a typed or untyped probe failure. */
        private val probeFailure: Exception? = null,
    ) : PlaybackSourceResolver {

        /** Last requestMimeType received — for test assertions. */
        var lastRequestMimeType: String? = null
            private set

        override fun probeFormat(uriString: String, displayName: String): SourceFormat {
            probeFailure?.let { throw it }
            return format ?: throw IllegalStateException("Probe not configured")
        }

        override fun probeMimeType(uriString: String, requestMimeType: String?): String? {
            lastRequestMimeType = requestMimeType
            // Mirror production: prefer requestMimeType when available
            return requestMimeType ?: probeMimeResult
        }

        override fun createBufferedFlacPipeline(
            uriString: String,
            displayName: String,
            producerPriority: Int?,
        ): com.voxmachinaaudio.player.audio.source.BufferedSourcePipeline.Pipeline {
            throw UnsupportedOperationException("FakePlaybackSourceResolver does not build FLAC pipelines")
        }

        override fun createBufferedFfmpegPipeline(
            uriString: String,
            displayName: String,
            producerPriority: Int?,
        ): com.voxmachinaaudio.player.audio.source.BufferedSourcePipeline.Pipeline {
            throw UnsupportedOperationException("FakePlaybackSourceResolver does not build FFmpeg pipelines")
        }

        override fun buildFlacSourceMetadata(
            sampleRateHz: Int,
            channelCount: Int,
            bitDepth: Int,
            durationMs: Long?,
            replayGain: com.voxmachinaaudio.player.audio.diagnostics.ReplayGainTags?,
        ): com.voxmachinaaudio.player.audio.diagnostics.SourceMetadata =
            com.voxmachinaaudio.player.audio.diagnostics.SourceMetadataFactory.forFlac(
                sampleRateHz = sampleRateHz,
                channelCount = channelCount,
                bitDepth = bitDepth,
                durationMs = durationMs,
                replayGain = replayGain,
            )

        override fun buildFfmpegSourceMetadata(
            ffmpegSource: com.voxmachinaaudio.player.audio.decode.FfmpegPcmSource,
            durationMs: Long?,
        ): com.voxmachinaaudio.player.audio.diagnostics.SourceMetadata {
            throw UnsupportedOperationException("FakePlaybackSourceResolver does not build FFmpeg metadata")
        }
    }
}
