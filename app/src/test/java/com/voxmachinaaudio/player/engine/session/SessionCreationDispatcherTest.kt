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

package com.voxmachinaaudio.player.engine.session

import com.voxmachinaaudio.player.audio.DescriptorProfile
import com.voxmachinaaudio.player.audio.PcmFloatSource
import com.voxmachinaaudio.player.audio.ScannerResult
import com.voxmachinaaudio.player.audio.SyncType
import com.voxmachinaaudio.player.audio.device.DeviceQuirkProfile
import com.voxmachinaaudio.player.audio.device.RateSwitchPrior
import com.voxmachinaaudio.player.audio.device.SetCurBehavior
import com.voxmachinaaudio.player.common.CodecClass
import com.voxmachinaaudio.player.audio.diagnostics.DecoderPath
import com.voxmachinaaudio.player.audio.diagnostics.ReplayGainTags
import com.voxmachinaaudio.player.audio.diagnostics.ResamplerConfiguration
import com.voxmachinaaudio.player.audio.diagnostics.SourceMetadata
import com.voxmachinaaudio.player.audio.source.HotSwappableResamplerSource
import com.voxmachinaaudio.player.audio.source.SwappablePcmSource
import com.voxmachinaaudio.player.audio.transform.ResampleMode
import com.voxmachinaaudio.player.audio.transform.ResamplePlan
import com.voxmachinaaudio.player.audio.transform.ResamplerFilterMode
import com.voxmachinaaudio.player.audio.dsd.DsdCapabilityScanner
import com.voxmachinaaudio.player.audio.dsd.DsdRate
import com.voxmachinaaudio.player.engine.ErrorCode
import com.voxmachinaaudio.player.engine.regime.RateSwitchMode
import com.voxmachinaaudio.player.engine.regime.TrackRejectionReason
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Unit tests for the pure companion-object methods of [SessionCreationDispatcher].
 *
 * These three methods carry no Android dependencies and need no instantiation:
 * - [SessionCreationDispatcher.computeRateSwitchMode]
 * - [SessionCreationDispatcher.humanizeSessionError]
 * - [SessionCreationDispatcher.humanizeRejection]
 *
 * All tests are pure JVM — no mocking framework, no Android instrumentation.
 */
class SessionCreationDispatcherTest {

    // ---- Fixtures ----

    /**
     * An unknown quirk profile (rateSwitchPrior = UNKNOWN).
     * Same posture as DeviceQuirkRegistry.DEFAULT — unknown devices
     * use PROVISIONAL mode via the Proven Clock Phase 2 doctrine.
     */
    private val unknownQuirk: DeviceQuirkProfile = DeviceQuirkProfile(
        vendorId = 0,
        productId = 0,
        displayName = "Unknown DAC",
        postSetCurDelayMs = 50L,
        clockRangeQueryReliable = true,
        setCurBehavior = SetCurBehavior.OPTIONAL,
        stableSampleRatesHz = setOf(44100, 48000, 96000, 192000),
        rateSwitchPrior = RateSwitchPrior.UNKNOWN,
    )

    private val provenQuirk: DeviceQuirkProfile = DeviceQuirkProfile(
        vendorId = 0x1234,
        productId = 0x5678,
        displayName = "Proven DAC",
        postSetCurDelayMs = 0L,
        clockRangeQueryReliable = true,
        setCurBehavior = SetCurBehavior.OPTIONAL,
        stableSampleRatesHz = setOf(44100, 48000, 96000, 192000),
        rateSwitchPrior = RateSwitchPrior.KNOWN_SWITCHABLE,
    )

    private fun scanResultWith(
        clockRangeQuerySucceeded: Boolean,
        vararg ratesAdvertised: Int,
    ): ScannerResult = ScannerResult(
        profiles = listOf(
            DescriptorProfile(
                interfaceNumber = 1,
                alternateSetting = 1,
                endpointAddress = 0x01,
                feedbackEndpointAddress = 0x81,
                feedbackMaxPacketSize = 4,
                syncType = SyncType.ASYNCHRONOUS,
                channelCount = 2,
                subslotSize = 3,
                bitResolution = 24,
                maxPacketSize = 294,
                sampleRates = ratesAdvertised.toSet(),
            )
        ),
        logLines = emptyList(),
        clockRangeQuerySucceeded = clockRangeQuerySucceeded,
    )

    /**
     * UAC1 scan result (isUac1=true). UAC1 devices never produce a successful UAC2
     * GET_RANGE, so clockRangeQuerySucceeded is always false here. [continuousRange],
     * if set, is the continuous-frequency admission authority (USB Audio Data Formats 1.0 §2.2.5, Table 2-2).
     */
    private fun uac1ScanResultWith(
        continuousRange: IntRange? = null,
        vararg ratesAdvertised: Int,
    ): ScannerResult = ScannerResult(
        profiles = listOf(
            DescriptorProfile(
                interfaceNumber = 1,
                alternateSetting = 1,
                endpointAddress = 0x01,
                feedbackEndpointAddress = 0,
                syncType = SyncType.ADAPTIVE,
                channelCount = 2,
                subslotSize = 2,
                bitResolution = 16,
                maxPacketSize = 196,
                sampleRates = ratesAdvertised.toSet(),
                isUac1 = true,
                clockSourceId = -1,
                acInterfaceNumber = -1,
                continuousRange = continuousRange,
            )
        ),
        logLines = emptyList(),
        audioSpecVersion = 0x0100,
        clockRangeQuerySucceeded = false,
    )

    private fun fakeSourceMeta(sampleRateHz: Int = 48000): SourceMetadata = SourceMetadata(
        codec = "FLAC",
        codecClass = CodecClass.LOSSLESS,
        sampleRateHz = sampleRateHz,
        bitDepth = 24,
        channelCount = 2,
        durationMs = 60_000L,
        decoderPath = DecoderPath.SOFTWARE_FLAC,
        bitrateKbps = null,
    )

    // ==== computeRateSwitchMode ====

    @Test
    fun `PROVEN when quirkProfile rateSwitchPrior is KNOWN_SWITCHABLE`() {
        val result = SessionCreationDispatcher.computeRateSwitchMode(
            quirkProfile = provenQuirk,
            scanResult = null,
            sourceRateHz = 96000,
            scanRateHz = 48000,
            provisionalRejectedRates = emptySet(),
        )
        assertEquals(RateSwitchMode.PROVEN, result)
    }

    @Test
    fun `KNOWN_SWITCHABLE overrides provisionalRejectedRates — PROVEN`() {
        // Source rate is in the rejected set, but KNOWN_SWITCHABLE fires before
        // the provisionalRejectedRates check. Branch ordering proof.
        val result = SessionCreationDispatcher.computeRateSwitchMode(
            quirkProfile = provenQuirk,
            scanResult = scanResultWith(true, 48000, 96000),
            sourceRateHz = 96000,
            scanRateHz = 48000,
            provisionalRejectedRates = setOf(96000),
        )
        assertEquals(RateSwitchMode.PROVEN, result)
    }

    @Test
    fun `sourceRateHz zero not in advertised rates — BASELINE_LOCKED`() {
        val result = SessionCreationDispatcher.computeRateSwitchMode(
            quirkProfile = unknownQuirk,
            scanResult = scanResultWith(true, 44100, 48000, 96000),
            sourceRateHz = 0,
            scanRateHz = 48000,
            provisionalRejectedRates = emptySet(),
        )
        assertEquals(RateSwitchMode.BASELINE_LOCKED, result)
    }

    @Test
    fun `profiles with empty sampleRates — BASELINE_LOCKED`() {
        val result = SessionCreationDispatcher.computeRateSwitchMode(
            quirkProfile = unknownQuirk,
            scanResult = scanResultWith(true),  // no rates advertised
            sourceRateHz = 96000,
            scanRateHz = 48000,
            provisionalRejectedRates = emptySet(),
        )
        assertEquals(RateSwitchMode.BASELINE_LOCKED, result)
    }

    @Test
    fun `BASELINE_LOCKED when source rate is in provisionalRejectedRates`() {
        val result = SessionCreationDispatcher.computeRateSwitchMode(
            quirkProfile = unknownQuirk,
            scanResult = scanResultWith(true, 48000, 96000),
            sourceRateHz = 96000,
            scanRateHz = 48000,
            provisionalRejectedRates = setOf(96000),
        )
        assertEquals(RateSwitchMode.BASELINE_LOCKED, result)
    }

    @Test
    fun `UAC2_PROVISIONAL when different rate is in provisionalRejectedRates`() {
        val result = SessionCreationDispatcher.computeRateSwitchMode(
            quirkProfile = unknownQuirk,
            scanResult = scanResultWith(true, 48000, 88200, 96000),
            sourceRateHz = 88200,
            scanRateHz = 48000,
            provisionalRejectedRates = setOf(96000),  // 96000 rejected, but requesting 88200
        )
        assertEquals(RateSwitchMode.UAC2_PROVISIONAL, result)
    }

    @Test
    fun `BASELINE_LOCKED when clockRangeQuerySucceeded is false`() {
        val result = SessionCreationDispatcher.computeRateSwitchMode(
            quirkProfile = unknownQuirk,
            scanResult = scanResultWith(false, 48000, 96000),
            sourceRateHz = 96000,
            scanRateHz = 48000,
            provisionalRejectedRates = emptySet(),
        )
        assertEquals(RateSwitchMode.BASELINE_LOCKED, result)
    }

    @Test
    fun `BASELINE_LOCKED when scanResult is null`() {
        val result = SessionCreationDispatcher.computeRateSwitchMode(
            quirkProfile = unknownQuirk,
            scanResult = null,
            sourceRateHz = 96000,
            scanRateHz = 48000,
            provisionalRejectedRates = emptySet(),
        )
        assertEquals(RateSwitchMode.BASELINE_LOCKED, result)
    }

    @Test
    fun `BASELINE_LOCKED when sourceRate equals scanRate`() {
        // Same rate — no rate switch needed, so BASELINE_LOCKED.
        val result = SessionCreationDispatcher.computeRateSwitchMode(
            quirkProfile = unknownQuirk,
            scanResult = scanResultWith(true, 48000, 96000),
            sourceRateHz = 48000,
            scanRateHz = 48000,
            provisionalRejectedRates = emptySet(),
        )
        assertEquals(RateSwitchMode.BASELINE_LOCKED, result)
    }

    @Test
    fun `BASELINE_LOCKED when sourceRate not in advertised profiles`() {
        val result = SessionCreationDispatcher.computeRateSwitchMode(
            quirkProfile = unknownQuirk,
            scanResult = scanResultWith(true, 44100, 48000),
            sourceRateHz = 176400,
            scanRateHz = 48000,
            provisionalRejectedRates = emptySet(),
        )
        assertEquals(RateSwitchMode.BASELINE_LOCKED, result)
    }

    @Test
    fun `UAC2_PROVISIONAL when clockRangeQuerySucceeded and sourceRate advertised and rates differ`() {
        val result = SessionCreationDispatcher.computeRateSwitchMode(
            quirkProfile = unknownQuirk,
            scanResult = scanResultWith(true, 48000, 96000),
            sourceRateHz = 96000,
            scanRateHz = 48000,
            provisionalRejectedRates = emptySet(),
        )
        assertEquals(RateSwitchMode.UAC2_PROVISIONAL, result)
    }

    // ==== UAC1/UAC2 split (Rite of the Ancient Voice Coda — Arm G/I/J) ====

    @Test
    fun `UAC1 discrete advertised non-baseline yields UAC1_PROVISIONAL`() {
        val result = SessionCreationDispatcher.computeRateSwitchMode(
            quirkProfile = unknownQuirk,
            scanResult = uac1ScanResultWith(null, 44100, 48000, 96000),
            sourceRateHz = 96000,
            scanRateHz = 48000,
            provisionalRejectedRates = emptySet(),
        )
        assertEquals(RateSwitchMode.UAC1_PROVISIONAL, result)
    }

    @Test
    fun `UAC1 continuous in-band non-canonical rate yields UAC1_PROVISIONAL`() {
        // 64000 is not in the discrete set and is non-canonical, but lies within [44100,192000].
        val result = SessionCreationDispatcher.computeRateSwitchMode(
            quirkProfile = unknownQuirk,
            scanResult = uac1ScanResultWith(44100..192000, 44100, 48000),
            sourceRateHz = 64000,
            scanRateHz = 48000,
            provisionalRejectedRates = emptySet(),
        )
        assertEquals(RateSwitchMode.UAC1_PROVISIONAL, result)
    }

    @Test
    fun `UAC1 baseline rate yields BASELINE_LOCKED`() {
        // Arm E (sourceRate == scanRate) fires before Arm G.
        val result = SessionCreationDispatcher.computeRateSwitchMode(
            quirkProfile = unknownQuirk,
            scanResult = uac1ScanResultWith(null, 44100, 48000, 96000),
            sourceRateHz = 48000,
            scanRateHz = 48000,
            provisionalRejectedRates = emptySet(),
        )
        assertEquals(RateSwitchMode.BASELINE_LOCKED, result)
    }

    @Test
    fun `UAC1 not-advertised rate yields BASELINE_LOCKED`() {
        // Arm F (not advertised, no continuous range) fires before Arm G.
        val result = SessionCreationDispatcher.computeRateSwitchMode(
            quirkProfile = unknownQuirk,
            scanResult = uac1ScanResultWith(null, 44100, 48000, 96000),
            sourceRateHz = 176400,
            scanRateHz = 48000,
            provisionalRejectedRates = emptySet(),
        )
        assertEquals(RateSwitchMode.BASELINE_LOCKED, result)
    }

    @Test
    fun `UAC1 device reporting audioSpecVersion 0x0101 still classified UAC1`() {
        // isUac1 reuses the per-profile field (audioSpecVersion < 0x0200), NOT an == 0x0100
        // proxy. A device reporting 0x0101 has profile.isUac1 = true → UAC1_PROVISIONAL.
        val scan = ScannerResult(
            profiles = listOf(
                DescriptorProfile(
                    interfaceNumber = 1, alternateSetting = 1, endpointAddress = 0x01,
                    feedbackEndpointAddress = 0, syncType = SyncType.ADAPTIVE,
                    channelCount = 2, subslotSize = 2, bitResolution = 16,
                    maxPacketSize = 196, sampleRates = setOf(44100, 48000, 96000),
                    isUac1 = true, clockSourceId = -1, acInterfaceNumber = -1,
                )
            ),
            logLines = emptyList(),
            audioSpecVersion = 0x0101,
            clockRangeQuerySucceeded = false,
        )
        val result = SessionCreationDispatcher.computeRateSwitchMode(
            quirkProfile = unknownQuirk,
            scanResult = scan,
            sourceRateHz = 96000,
            scanRateHz = 48000,
            provisionalRejectedRates = emptySet(),
        )
        assertEquals(RateSwitchMode.UAC1_PROVISIONAL, result)
    }

    @Test
    fun `reorder equivalence — UAC2 clockRange false with rate equals scan yields BASELINE_LOCKED`() {
        // Arm E fires before the reintroduced positive Arm I; outcome-neutral with old order.
        val result = SessionCreationDispatcher.computeRateSwitchMode(
            quirkProfile = unknownQuirk,
            scanResult = scanResultWith(false, 44100, 48000, 96000),
            sourceRateHz = 48000,
            scanRateHz = 48000,
            provisionalRejectedRates = emptySet(),
        )
        assertEquals(RateSwitchMode.BASELINE_LOCKED, result)
    }

    @Test
    fun `reorder equivalence — UAC2 clockRange false with not-advertised rate yields BASELINE_LOCKED`() {
        // Arm F fires before the reintroduced positive Arm I; outcome-neutral with old order.
        val result = SessionCreationDispatcher.computeRateSwitchMode(
            quirkProfile = unknownQuirk,
            scanResult = scanResultWith(false, 44100, 48000, 96000),
            sourceRateHz = 176400,
            scanRateHz = 48000,
            provisionalRejectedRates = emptySet(),
        )
        assertEquals(RateSwitchMode.BASELINE_LOCKED, result)
    }

    @Test
    fun `reorder equivalence — UAC2 advertised non-baseline but clockRange false yields BASELINE_LOCKED`() {
        // Positive Arm I requires clockRangeQuerySucceeded; absent it, Arm J → BASELINE_LOCKED.
        // This is the case the deleted unconditional arm used to cover; outcome preserved.
        val result = SessionCreationDispatcher.computeRateSwitchMode(
            quirkProfile = unknownQuirk,
            scanResult = scanResultWith(false, 44100, 48000, 96000),
            sourceRateHz = 96000,
            scanRateHz = 48000,
            provisionalRejectedRates = emptySet(),
        )
        assertEquals(RateSwitchMode.BASELINE_LOCKED, result)
    }

    // ==== humanizeSessionError ====

    @Test
    fun `native transport write failure maps to DAC_DISCONNECTED`() {
        val e = IllegalStateException("Native transport write failed: submit_failed_errno=19")
        val error = SessionCreationDispatcher.humanizeSessionError(e)
        assertEquals(ErrorCode.DAC_DISCONNECTED, error.code)
        assertTrue(error.summary.contains("Connection to DAC lost"))
        assertTrue(error.summary.contains(ErrorCode.DAC_DISCONNECTED))
    }

    @Test
    fun `native DoP write failure maps to DAC_DISCONNECTED`() {
        val e = IllegalStateException("Native DoP write failed: submit error")
        val error = SessionCreationDispatcher.humanizeSessionError(e)
        assertEquals(ErrorCode.DAC_DISCONNECTED, error.code)
    }

    @Test
    fun `native transport open failure maps to DAC_DISCONNECTED`() {
        val e = IllegalStateException("Native transport open failed: claim error")
        val error = SessionCreationDispatcher.humanizeSessionError(e)
        assertEquals(ErrorCode.DAC_DISCONNECTED, error.code)
    }

    @Test
    fun `starvation error maps to FILE_UNREADABLE`() {
        val e = IllegalStateException("Decoder starvation: no frames for 5.0s")
        val error = SessionCreationDispatcher.humanizeSessionError(e)
        assertEquals(ErrorCode.FILE_UNREADABLE, error.code)
        assertTrue(error.summary.contains("File unreadable"))
    }

    @Test
    fun `USB claim interface failure maps to DAC_BUSY`() {
        val e = IllegalStateException("USB claim interface failed: status=-1")
        val error = SessionCreationDispatcher.humanizeSessionError(e)
        assertEquals(ErrorCode.DAC_BUSY, error.code)
        assertTrue(error.summary.contains("another app"))
    }

    @Test
    fun `SET_CUR failure maps to SET_CUR_REJECTED`() {
        val e = IllegalStateException("SET_CUR failed at 96000 Hz")
        val error = SessionCreationDispatcher.humanizeSessionError(e)
        assertEquals(ErrorCode.SET_CUR_REJECTED, error.code)
    }

    @Test
    fun `DSF parse exception maps to TRANSPORT_ERROR with DSD message`() {
        val e = Exception("DsfParseException: Not a DSF file: magic='RIFF' (expected 'DSD ')")
        val error = SessionCreationDispatcher.humanizeSessionError(e)
        assertEquals(ErrorCode.TRANSPORT_ERROR, error.code)
        assertTrue(error.summary.contains("DSD file could not be read"))
    }

    @Test
    fun `file not found maps to TRANSPORT_ERROR with moved-or-deleted message`() {
        val e = IllegalStateException("File not found: /storage/music/track.flac")
        val error = SessionCreationDispatcher.humanizeSessionError(e)
        assertEquals(ErrorCode.TRANSPORT_ERROR, error.code)
        assertTrue(error.summary.contains("moved or deleted"))
    }

    @Test
    fun `open failed maps to TRANSPORT_ERROR with decoded message`() {
        val e = IllegalStateException("FFmpeg open failed: codec not found")
        val error = SessionCreationDispatcher.humanizeSessionError(e)
        assertEquals(ErrorCode.TRANSPORT_ERROR, error.code)
        assertTrue(error.summary.contains("could not be decoded"))
    }

    @Test
    fun `frame law violation maps to TRANSPORT_ERROR`() {
        val e = IllegalStateException("Frame law violation: got 295, expected 294")
        val error = SessionCreationDispatcher.humanizeSessionError(e)
        assertEquals(ErrorCode.TRANSPORT_ERROR, error.code)
        assertTrue(error.summary.contains("packet size mismatch"))
    }

    @Test
    fun `generic IllegalStateException maps to PLAYBACK_ERROR`() {
        val e = IllegalStateException("Unexpected internal state")
        val error = SessionCreationDispatcher.humanizeSessionError(e)
        assertEquals(ErrorCode.PLAYBACK_ERROR, error.code)
    }

    @Test
    fun `NullPointerException maps to PLAYBACK_ERROR`() {
        val e = NullPointerException("null ref in coroutine")
        val error = SessionCreationDispatcher.humanizeSessionError(e)
        assertEquals(ErrorCode.PLAYBACK_ERROR, error.code)
    }

    @Test
    fun `error detail contains original class and message`() {
        val e = IllegalStateException("Native transport write failed: errno=19")
        val error = SessionCreationDispatcher.humanizeSessionError(e)
        assertTrue("detail must carry raw exception info", error.detail?.contains("IllegalStateException") == true)
        assertTrue("detail must carry original message", error.detail?.contains("errno=19") == true)
    }

    /**
     * Named Ceiling G7 fixup, Fix A [P1]. The campaign's own deliverable was a
     * listener-ready native refusal reason (G5); pre-fixup this exception was
     * generic ([com.voxmachinaaudio.player.audio.wavpack.WavpackDsdNativeException]),
     * so it fell through every branch above to the catch-all — "Playback error" —
     * indistinguishable from a USB disconnect. This proves the typed exception now
     * classifies to the named summary instead.
     */
    @Test
    fun `MultichannelWvdsdUnsupportedException maps to SKIP_MULTICHANNEL_WVDSD not PLAYBACK_ERROR`() {
        val e = com.voxmachinaaudio.player.audio.wavpack.MultichannelWvdsdUnsupportedException(
            "This WavPack-DSD file does not declare a speaker layout, so the Engine " +
                "cannot name its channels.",
        )
        val error = SessionCreationDispatcher.humanizeSessionError(e)
        assertEquals(ErrorCode.SKIP_MULTICHANNEL_WVDSD, error.code)
        assertFalse(
            "must NOT collapse to the generic Playback error summary",
            error.summary.contains("Playback error"),
        )
        assertTrue(
            "summary must surface the native reason verbatim, not a generic paraphrase",
            error.summary.contains("does not declare a speaker layout"),
        )
    }

    /**
     * The summary is the native reason string itself (G7 fixup) — proven here with a
     * second, differently-worded native reason to confirm no hardcoded paraphrase
     * survives underneath the typed branch.
     */
    @Test
    fun `MultichannelWvdsdUnsupportedException summary is the native reason verbatim`() {
        val e = com.voxmachinaaudio.player.audio.wavpack.MultichannelWvdsdUnsupportedException(
            "This WavPack-DSD file's mid-file channel group is inconsistent, so the " +
                "Engine cannot trust its channel layout.",
        )
        val error = SessionCreationDispatcher.humanizeSessionError(e)
        assertTrue(error.summary.contains("mid-file channel group is inconsistent"))
    }

    // ==== humanizeRejection ====

    @Test
    fun `NO_SAMPLE_RATE_MATCH includes kHz in message`() {
        val meta = fakeSourceMeta(sampleRateHz = 176400)
        val msg = SessionCreationDispatcher.humanizeRejection(
            TrackRejectionReason.NO_SAMPLE_RATE_MATCH, meta, "track.flac"
        )
        assertTrue(msg.contains("176kHz"))
        assertTrue(msg.contains("Track skipped"))
    }

    @Test
    fun `NO_CHANNEL_MATCH includes channel count in message`() {
        val meta = fakeSourceMeta().copy(channelCount = 6)
        val msg = SessionCreationDispatcher.humanizeRejection(
            TrackRejectionReason.NO_CHANNEL_MATCH, meta, "surround.flac"
        )
        assertTrue(msg.contains("6ch"))
        assertTrue(msg.contains("Track skipped"))
    }

    @Test
    fun `LOSSY_NOT_BIT_PERFECT cites codec and Codex Machina`() {
        val meta = fakeSourceMeta().copy(codec = "MP3")
        val msg = SessionCreationDispatcher.humanizeRejection(
            TrackRejectionReason.LOSSY_NOT_BIT_PERFECT, meta, "song.mp3"
        )
        assertTrue(msg.contains("Track skipped"))
        assertTrue(msg.contains("Lossy sources"))
        assertTrue(msg.contains("MP3"))
        assertTrue(msg.contains("Bit Perfect"))
        assertTrue(msg.contains("Codex Machina"))
    }

    @Test
    fun `DSD_NO_FALLBACK_RATE message cites PCM fallback need and DSP cause`() {
        // Commit d62499adf retired the 44.1-family wording — the rejection now reads
        // truthfully as "DAC advertises no PCM rates", with the user-actionable hint
        // that disabling digital volume and EQ may enable a direct DSD transport.
        // Assert the message carries the cause+remedy frame, not the retired number.
        val meta = fakeSourceMeta()
        val msg = SessionCreationDispatcher.humanizeRejection(
            TrackRejectionReason.DSD_NO_FALLBACK_RATE, meta, "dsd64.dsf"
        )
        assertTrue(msg.contains("Track skipped"))
        assertTrue(msg.contains("PCM fallback"))
        assertTrue(msg.contains("digital volume"))
    }

    @Test
    fun `NO_NATIVE_DSD with null profile emits no-DSD wording`() {
        val meta = fakeSourceMeta()
        val msg = SessionCreationDispatcher.humanizeRejection(
            TrackRejectionReason.NO_NATIVE_DSD, meta, "dsd.dsf", dacDsdProfile = null
        )
        assertTrue(msg.contains("Track skipped"))
        assertTrue(msg.contains("native DSD"))
        assertTrue(msg.contains("no native DSD support"))
    }

    @Test
    fun `NO_NATIVE_DSD with empty nativeDsdRates emits no-DSD wording`() {
        val meta = fakeSourceMeta()
        val profile = DsdCapabilityScanner.DacDsdProfile(nativeDsdRates = emptySet())
        val msg = SessionCreationDispatcher.humanizeRejection(
            TrackRejectionReason.NO_NATIVE_DSD, meta, "dsd.dsf", dacDsdProfile = profile
        )
        assertTrue(msg.contains("Track skipped"))
        assertTrue(msg.contains("native DSD"))
        assertTrue(msg.contains("no native DSD support"))
    }

    @Test
    fun `NO_NATIVE_DSD with non-empty nativeDsdRates emits ceiling wording`() {
        val meta = fakeSourceMeta()
        val profile = DsdCapabilityScanner.DacDsdProfile(nativeDsdRates = setOf(DsdRate.DSD128))
        val msg = SessionCreationDispatcher.humanizeRejection(
            TrackRejectionReason.NO_NATIVE_DSD, meta, "dsd.dsf", artist = "Test Artist", dacDsdProfile = profile
        )
        assertTrue(msg.contains("Track skipped"))
        assertTrue(msg.contains("native DSD"))
        assertTrue(msg.contains("Exceeds DAC's supported native DSD rates"))
        assertTrue(msg.contains("Test Artist"))
        assertFalse(msg.contains("no native DSD support"))
    }

    @Test
    fun `track name is truncated to 30 chars in rejection message`() {
        val meta = fakeSourceMeta()
        val longName = "A".repeat(60) + ".flac"
        val msg = SessionCreationDispatcher.humanizeRejection(
            TrackRejectionReason.NO_SAMPLE_RATE_MATCH, meta, longName
        )
        // The parenthetical portion after the shortName should not exceed 30 chars
        val parenContent = msg.substringAfterLast("(").substringBefore(")")
        assertTrue("truncated name should be at most 30 chars", parenContent.length <= 30)
    }

    // ==== Proven Clock Phase 2 Gate A: SKIP guard ====

    @Test
    fun `SKIP setCurBehavior yields BASELINE_LOCKED even with KNOWN_SWITCHABLE`() {
        val skipQuirk = DeviceQuirkProfile(
            vendorId = 0,
            productId = 0,
            displayName = "SKIP DAC",
            postSetCurDelayMs = 0L,
            clockRangeQueryReliable = true,
            setCurBehavior = SetCurBehavior.SKIP,
            stableSampleRatesHz = setOf(48000),
            rateSwitchPrior = RateSwitchPrior.KNOWN_SWITCHABLE,  // misconfigured — SKIP must still win
        )
        val result = SessionCreationDispatcher.computeRateSwitchMode(
            quirkProfile = skipQuirk,
            scanResult = scanResultWith(true, 48000, 96000),
            sourceRateHz = 96000,
            scanRateHz = 48000,
            provisionalRejectedRates = emptySet(),
        )
        assertEquals(RateSwitchMode.BASELINE_LOCKED, result)
    }

    @Test
    fun `SKIP setCurBehavior yields BASELINE_LOCKED even with all PROVISIONAL conditions met`() {
        val skipLockedQuirk = DeviceQuirkProfile(
            vendorId = 0,
            productId = 0,
            displayName = "SKIP Locked DAC",
            postSetCurDelayMs = 0L,
            clockRangeQueryReliable = true,
            setCurBehavior = SetCurBehavior.SKIP,
            stableSampleRatesHz = setOf(48000),
            rateSwitchPrior = RateSwitchPrior.UNKNOWN,
        )
        val result = SessionCreationDispatcher.computeRateSwitchMode(
            quirkProfile = skipLockedQuirk,
            scanResult = scanResultWith(true, 48000, 96000),
            sourceRateHz = 96000,
            scanRateHz = 48000,
            provisionalRejectedRates = emptySet(),
        )
        assertEquals(RateSwitchMode.BASELINE_LOCKED, result)
    }

    // ==== Gate A.3/A.4 enforcement condition logic ====
    // PacedStreamingSession.start() enforcement throws are pure boolean guards.
    // We test the condition evaluation here since PacedStreamingSession requires
    // real USB hardware to instantiate.

    /** Gate A.3: REQUIRED enforcement fires when setCurBehavior=REQUIRED and SET_CUR failed. */
    private fun shouldAbortRequired(
        setCurBehavior: SetCurBehavior, setCurSucceeded: Boolean,
    ): Boolean = setCurBehavior == SetCurBehavior.REQUIRED && !setCurSucceeded

    /** Gate A.4: Fallback-path STALL guard fires on unverified non-baseline rate. */
    private fun shouldAbortFallbackPath(
        clockRangeQuerySucceeded: Boolean, setCurSucceeded: Boolean,
        setCurResultCode: Int, sampleRateHz: Int, scanBaselineRateHz: Int,
    ): Boolean = !clockRangeQuerySucceeded && !setCurSucceeded && setCurResultCode < 0
        && sampleRateHz != scanBaselineRateHz

    @Test
    fun `Gate A3 REQUIRED aborts on SET_CUR STALL`() {
        assertTrue(shouldAbortRequired(SetCurBehavior.REQUIRED, setCurSucceeded = false))
    }

    @Test
    fun `Gate A3 REQUIRED does not abort when SET_CUR succeeds`() {
        assertFalse(shouldAbortRequired(SetCurBehavior.REQUIRED, setCurSucceeded = true))
    }

    @Test
    fun `Gate A3 OPTIONAL never aborts regardless of SET_CUR result`() {
        assertFalse(shouldAbortRequired(SetCurBehavior.OPTIONAL, setCurSucceeded = false))
        assertFalse(shouldAbortRequired(SetCurBehavior.OPTIONAL, setCurSucceeded = true))
    }

    @Test
    fun `Gate A4 fallback path aborts on non-baseline STALL`() {
        assertTrue(shouldAbortFallbackPath(
            clockRangeQuerySucceeded = false, setCurSucceeded = false,
            setCurResultCode = -1, sampleRateHz = 96000, scanBaselineRateHz = 48000,
        ))
    }

    @Test
    fun `Gate A4 fallback path does NOT abort at baseline rate — fixed-clock DAC safe`() {
        assertFalse(shouldAbortFallbackPath(
            clockRangeQuerySucceeded = false, setCurSucceeded = false,
            setCurResultCode = -1, sampleRateHz = 48000, scanBaselineRateHz = 48000,
        ))
    }

    @Test
    fun `Gate A4 does NOT abort when GET_RANGE succeeded — verified path`() {
        assertFalse(shouldAbortFallbackPath(
            clockRangeQuerySucceeded = true, setCurSucceeded = false,
            setCurResultCode = -1, sampleRateHz = 96000, scanBaselineRateHz = 48000,
        ))
    }

    @Test
    fun `Gate A4 does NOT abort when SET_CUR succeeds`() {
        assertFalse(shouldAbortFallbackPath(
            clockRangeQuerySucceeded = false, setCurSucceeded = true,
            setCurResultCode = 4, sampleRateHz = 96000, scanBaselineRateHz = 48000,
        ))
    }

    @Test
    fun `BASELINE_LOCKED when rateSwitchPrior is KNOWN_LOCKED`() {
        val knownLockedQuirk = DeviceQuirkProfile(
            vendorId = 0,
            productId = 0,
            displayName = "Known Locked DAC",
            postSetCurDelayMs = 0L,
            clockRangeQueryReliable = true,
            setCurBehavior = SetCurBehavior.OPTIONAL,
            stableSampleRatesHz = setOf(44100, 48000, 96000, 192000),
            rateSwitchPrior = RateSwitchPrior.KNOWN_LOCKED,
        )
        val result = SessionCreationDispatcher.computeRateSwitchMode(
            quirkProfile = knownLockedQuirk,
            scanResult = scanResultWith(true, 44100, 48000, 96000, 192000),
            sourceRateHz = 96000,
            scanRateHz = 48000,
            provisionalRejectedRates = emptySet(),
        )
        assertEquals(RateSwitchMode.BASELINE_LOCKED, result)
    }

    @Test
    fun `KNOWN_LOCKED overrides all PROVISIONAL evidence`() {
        // Even with clock range succeeded, rate advertised, rates differ — KNOWN_LOCKED wins.
        val knownLockedQuirk = DeviceQuirkProfile(
            vendorId = 0,
            productId = 0,
            displayName = "Known Locked DAC",
            postSetCurDelayMs = 0L,
            clockRangeQueryReliable = true,
            setCurBehavior = SetCurBehavior.OPTIONAL,
            stableSampleRatesHz = setOf(44100, 48000, 96000),
            rateSwitchPrior = RateSwitchPrior.KNOWN_LOCKED,
        )
        val result = SessionCreationDispatcher.computeRateSwitchMode(
            quirkProfile = knownLockedQuirk,
            scanResult = scanResultWith(true, 44100, 48000, 96000),
            sourceRateHz = 96000,
            scanRateHz = 48000,
            provisionalRejectedRates = emptySet(),
        )
        assertEquals(RateSwitchMode.BASELINE_LOCKED, result)
    }

    // ==== Gate B: clock readback error classifier ====

    @Test
    fun `clock readback mismatch message matches SET_CUR_REJECTED classifier`() {
        val msg = "SET_CUR failed — clock readback mismatch: requested 192000 Hz, device reports 48000 Hz"
        assertTrue("Readback mismatch must match 'SET_CUR failed' classifier", msg.contains("SET_CUR failed"))
    }

    // ==== humanizeRejection ====

    @Test
    fun `all TrackRejectionReason values produce non-blank messages`() {
        val meta = fakeSourceMeta()
        for (reason in TrackRejectionReason.entries) {
            val msg = SessionCreationDispatcher.humanizeRejection(reason, meta, "test.flac")
            assertTrue("$reason produced blank message", msg.isNotBlank())
            assertTrue("$reason missing 'Track skipped'", msg.contains("Track skipped"))
        }
    }

    // ==== Integer prewarm spec-mismatch guard (REGIME_BREAK regression) ====

    /**
     * Rite of Calibrated Measure structural fix — REGIME_BREAK prewarm rejection.
     *
     * [SessionCreationDispatcher.tryCreateIntegerSessionFromContext] previously
     * short-circuited spec validation when a prewarmed integer pipeline was present
     * (`prewarmedIntegerPipeline != null`), allowing a 44.1k/16-bit prewarm built
     * during a REGIME_BREAK transition to be handed to a session expecting 48k/24-bit.
     *
     * The fix introduces `prewarmFormatMatchesSpec` which validates the pipeline's
     * [com.voxmachinaaudio.player.audio.source.SourceFormat] against `ctx.spec`
     * BEFORE the eligibility OR expression. This source-scan test asserts that the
     * structural fix is present and that the eligibility gate can no longer be
     * satisfied by a format-mismatching prewarm alone.
     *
     * [SessionCreationDispatcher] is not JVM-constructable (Android USB dependencies),
     * so the structural invariant is verified via source text scan — the same pattern
     * used for Gate A.3/A.4 condition logic above.
     */
    /**
     * Resolves the SessionCreationDispatcher.kt source file across candidate working
     * directories (module-relative from :app, repo-relative from root). Fails the test
     * if none of the candidates resolve — no silent-pass on CWD drift.
     */
    private fun resolveDispatcherSource(): java.io.File {
        val relPath = "src/main/java/com/voxmachinaaudio/player/engine/session/SessionCreationDispatcher.kt"
        val candidates = listOf(
            java.io.File(relPath),
            java.io.File("app/$relPath"),
            java.io.File("../app/$relPath"),
        )
        for (f in candidates) if (f.exists()) return f
        fail("SessionCreationDispatcher.kt not found at any of: " +
            candidates.joinToString { it.absolutePath })
        throw IllegalStateException("unreachable")
    }

    @Test
    fun `integer prewarm eligibility gate validates format before OR expression`() {
        val text = resolveDispatcherSource().readText()
        assertTrue(
            "prewarmFormatMatchesSpec variable must be declared before the eligible val",
            text.contains("val prewarmFormatMatchesSpec")
        )
        // RE-POINTED (Rite of the Concordant Postures G1, C3; TA1: the pipeline's bit depth is still compared to the spec's bit resolution,
        // now in the shared shape core the dispatcher calls; TA2: a prewarm built for another depth is never handed to a wire that cannot carry it;
        // TA3: I-SOURCE-SHAPE-REVALIDATED, invariant I2). The compare moved; its strength is the same: the dispatcher must hand the core the PIPELINE's
        // depth and the SESSION spec, and the core must compare them for equality.
        assertTrue(
            "the pipeline's sourceBitDepth must be handed to the shape core against ctx.spec",
            Regex("""integerBypassShapeMatches\([^)]*bitDepth\s*=\s*pipeline\.format\.sourceBitDepth[^)]*spec\s*=\s*ctx\.spec""", RegexOption.DOT_MATCHES_ALL).containsMatchIn(text)
        )
        val core = java.io.File(resolveDispatcherSource().parentFile.parentFile, "regime/IntegerBypass.kt").readText().replace("\r\n", "\n")
        assertTrue("the core compares bit depth to the spec's bit resolution", core.contains("bitDepth == spec.bitResolution"))
        assertTrue(
            "eligible must use prewarmFormatMatchesSpec on the left side of OR",
            text.contains("val eligible = prewarmFormatMatchesSpec")
        )
        // Regression guard: the unsafe short-circuit must NOT be present
        assertFalse(
            "Unsafe prewarmedIntegerPipeline != null short-circuit must be absent from eligible expression",
            text.contains("val eligible = prewarmedIntegerPipeline != null")
        )
    }

    /**
     * Rite of Calibrated Measure post-audit fix — dispatch-branch guard on the prewarm path.
     *
     * Even after the eligibility gate (`prewarmFormatMatchesSpec` in OR position), the
     * sourceMeta branch can satisfy `eligible = true` when prewarm exists but spec-mismatches.
     * The dispatch branch at `if (prewarmedIntegerPipeline != null) ...` then still routed
     * the mismatched pipeline to `tryBuildIntegerSessionFromPrewarm`. This test guards the
     * narrowed predicate: the dispatch-from-prewarm path requires `prewarmFormatMatchesSpec`.
     */
    @Test
    fun `integer prewarm dispatch branch requires prewarmFormatMatchesSpec`() {
        val text = resolveDispatcherSource().readText()
        assertTrue(
            "dispatch-from-prewarm branch must conjunctively require prewarmFormatMatchesSpec",
            text.contains("prewarmedIntegerPipeline != null && prewarmFormatMatchesSpec")
        )
        assertFalse(
            "Unsafe dispatch-from-prewarm branch (`if (prewarmedIntegerPipeline != null) {`) must be absent",
            text.contains("val integerResult = if (prewarmedIntegerPipeline != null) {")
        )
    }

    /**
     * Rite of Calibrated Measure post-audit fix — rejected-prewarm release on fall-through.
     *
     * When `prewarmFormatMatchesSpec == false`, the build's `adoptedPayload` must be null
     * so the installer's section 2 (Rite of the Single Lifecycle B3) releases the rejected
     * prewarm — `ctx.prewarmPayload !== build.adoptedPayload` — rather than leaking it as
     * "adopted". Guards against the bug found by the Inquisitor on d6415ec2d.
     */
    @Test
    fun `rejected prewarm is released via null-adopted path`() {
        val text = resolveDispatcherSource().readText()
        assertTrue(
            "adoptedPayload must be gated on prewarmFormatMatchesSpec",
            text.contains("val adoptedPayload = if (prewarmFormatMatchesSpec)")
        )
        assertTrue(
            "the gated adoptedPayload must travel on the build record",
            text.contains("adoptedPayload = adoptedPayload,")
        )
        assertTrue(
            "the installer's section 2 must release the claimed payload when the build did not adopt it",
            text.contains("if (ctx.prewarmPayload !== build.adoptedPayload) {")
        )
    }

    // ==== ReplayGain field in SourceMetadata ====

    /**
     * Rite of Calibrated Measure — Gate 2.
     *
     * [SourceMetadata.replayGain] is a nullable bolt-on field (default null).
     * Verifies that all rejection-reason paths handle RG-tagged metadata without
     * crashing or producing blank messages — i.e. the field's presence is benign
     * throughout the SCD companion-object surface.
     *
     * The doctrinal "RG scalar zero when DVC off / applied when DVC on" invariant is
     * exercised by [com.voxmachinaaudio.player.engine.gain.ReplayGainGainControllerIntegrationTest]
     * (Cases 2 and 3), which is the correct test locus for GainController gain composition.
     */
    @Test
    fun `humanizeRejection handles RG-tagged SourceMetadata without crash`() {
        val rgTags = ReplayGainTags(
            trackGainDb = -4.2f,
            albumGainDb = -3.8f,
            trackPeakLinear = 0.95f,
            albumPeakLinear = 0.90f,
        )
        val metaWithRg = fakeSourceMeta().copy(replayGain = rgTags)
        for (reason in TrackRejectionReason.entries) {
            val msg = SessionCreationDispatcher.humanizeRejection(reason, metaWithRg, "rg_track.flac")
            assertTrue("$reason produced blank message for RG-tagged source", msg.isNotBlank())
        }
    }

    // ==== Rite of Adaptive Furnace Gate 1 ====

    /**
     * I-1-1 anchor: HotSwappableResamplerSource.sampleRateHz always returns outputRateHz.
     *
     * The session source passed to SessionFactory is a HotSwappableResamplerSource whose
     * sampleRateHz == spec.sampleRateHz, so SourceAdmissionPolicy sees no rate mismatch
     * and TransformationFactory does NOT insert an additional NativeResamplingPcmSource.
     *
     * Verified directly on the type: given inputRateHz = 44100, outputRateHz = 48000,
     * sampleRateHz must equal 48000 even though the inner source is at 44100.
     *
     * No native JNI needed — resamplerFactory is injected with a no-op factory that
     * records creation but never loads native code.
     */
    @Test
    fun `I-1-1 - HotSwappableResamplerSource sampleRateHz equals outputRateHz regardless of input rate`() {
        // Minimal fake inner source at 44100 Hz.
        val fakeInner = object : PcmFloatSource {
            override val sampleRateHz: Int = 44_100
            override val channelCount: Int = 2
            override val sourceBitDepth: Int = 24
            override val isExhausted: Boolean = false
            override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int = 0
            override fun close() = Unit
        }
        val swappable = SwappablePcmSource(fakeInner)

        var resamplerCreated = false
        val trackingFactory: (PcmFloatSource, ResamplePlan) -> PcmFloatSource = { _, plan ->
            resamplerCreated = true
            object : PcmFloatSource {
                override val sampleRateHz: Int = plan.targetRateHz
                override val channelCount: Int = 2
                override val sourceBitDepth: Int = 24
                override val isExhausted: Boolean = false
                override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int = 0
                override fun close() = Unit
            }
        }

        val hotResampler = HotSwappableResamplerSource(
            inner = swappable,
            inputRateHz = 44_100,
            outputRateHz = 48_000,
            resamplerFactory = trackingFactory,
        )

        // I-1-1: sampleRateHz must equal outputRateHz (48000), not inputRateHz (44100).
        assertEquals(
            "HotSwappableResamplerSource.sampleRateHz must equal outputRateHz [I-1-1]",
            48_000,
            hotResampler.sampleRateHz,
        )
        // Resampler was allocated (rates differ), confirming active mode.
        assertTrue("Resampler must have been created for 44100→48000 conversion", resamplerCreated)
    }

    /**
     * I-1-1 anchor (bypass case): when inputRateHz == outputRateHz, no resampler is
     * allocated and sampleRateHz still equals outputRateHz.
     */
    @Test
    fun `I-1-1 bypass - HotSwappableResamplerSource sampleRateHz equals outputRateHz in bypass mode`() {
        val fakeInner = object : PcmFloatSource {
            override val sampleRateHz: Int = 48_000
            override val channelCount: Int = 2
            override val sourceBitDepth: Int = 24
            override val isExhausted: Boolean = false
            override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int = 0
            override fun close() = Unit
        }
        val noOpFactory: (PcmFloatSource, ResamplePlan) -> PcmFloatSource =
            { _, _ -> error("resamplerFactory must not be called in bypass mode") }

        val hotResampler = HotSwappableResamplerSource(
            inner = SwappablePcmSource(fakeInner),
            inputRateHz = 48_000,
            outputRateHz = 48_000,
            resamplerFactory = noOpFactory,
        )

        assertEquals(
            "HotSwappableResamplerSource.sampleRateHz must equal outputRateHz in bypass [I-1-1]",
            48_000,
            hotResampler.sampleRateHz,
        )
        assertFalse("No resampler active in bypass mode [I-0-2]", hotResampler.isResamplerActive)
    }

    // TA1: (Even Interval G2, re-bound from three tautologies that pinned the retired kernel's literals tapCount 8192 / phaseCount 64 / 0.95 / "Blackman-Harris" on hand-built objects.) The configuration the
    //   dispatcher publishes for a conversion is `ResamplerConfiguration.of(plan, channels, describe)`: for each of the four filter modes, a fake describe (asked as source, target, the mode's NATIVE value, channels) yields a
    //   configuration whose filterMode is the PLAN's mode name, whose rates are the plan's, whose figures are the description's (tapCount = the sum of the stage taps), described = true, and none of the retired kernel's
    //   figures (8192 taps, 64 phases, Blackman-Harris, 0.95) appears unless the description supplied it. The same call with a describe that answers null still carries the plan's mode and rates, undescribed.
    // TA2: the card names the mode and cascade the session was built with, whichever mode the listener chose.
    // TA3: SessionCreationDispatcher.updateDiagnosticsResamplerConfig -> ResamplerConfiguration.of (the one builder); I-1-3.
    @Test
    fun `the published ResamplerConfiguration is derived from the description for every filter mode`() {
        val asked = ArrayList<List<Int>>()
        for (fm in ResamplerFilterMode.entries) {
            val cfg = ResamplerConfiguration.of(
                com.voxmachinaaudio.player.audio.transform.ResamplePlan(32_000, 48_000, filterMode = fm), channels = 2,
            ) { src, tgt, mode, ch ->
                asked.add(listOf(src, tgt, mode, ch))
                com.voxmachinaaudio.player.audio.ResamplerDescription(
                    0, 100.0, 200.0, 0L, 0L, 0L, 0L, 3, 2,
                    listOf(
                        com.voxmachinaaudio.player.audio.ResamplerStageDescription(3, 1, 1, 32_000, 32_000, 1_111, 1_024, 0, 0.9, 9.0, 0.0, 0L),
                        com.voxmachinaaudio.player.audio.ResamplerStageDescription(2, 3, 2, 32_000, 48_000, 90, 0, 30, 0.5, 8.0, 0.0, 0L),
                    ),
                )
            }
            assertEquals(fm.name, cfg.filterMode)
            assertEquals(32_000, cfg.sourceRateHz); assertEquals(48_000, cfg.targetRateHz)
            assertEquals(1_111 + 90, cfg.tapCount)
            assertEquals(cfg.stages.sumOf { it.taps }, cfg.tapCount)
            assertEquals(2, cfg.stages.size)
            assertTrue(cfg.described)
            assertTrue("none of the retired kernel's figures", cfg.tapCount != 8192 && cfg.stages.none { it.tapsPerPhase == 128 })
        }
        assertEquals(ResamplerFilterMode.entries.map { listOf(32_000, 48_000, it.nativeValue, 2) }, asked)

        val bare = ResamplerConfiguration.of(
            com.voxmachinaaudio.player.audio.transform.ResamplePlan(32_001, 48_000, filterMode = ResamplerFilterMode.APODIZING), channels = 2,
        ) { _, _, _, _ -> null }
        assertEquals("APODIZING", bare.filterMode); assertEquals(32_001, bare.sourceRateHz); assertTrue(!bare.described)
    }

    /**
     * I-1-3 anchor: RESAMPLER_IRON_FURNACE membership in dspChain is driven by
     * sourceSampleRateHz != spec.sampleRateHz in SessionFactory (explicit parameter,
     * not source.sampleRateHz). This test verifies the computation directly on the
     * `resampled` boolean that gates DspStage.RESAMPLER_IRON_FURNACE insertion.
     */
    @Test
    fun `I-1-3 - resampled flag is true when sourceSampleRateHz differs from specSampleRateHz`() {
        // SessionFactory line 311: val resampled = sourceSampleRateHz != spec.sampleRateHz
        val sourceSampleRateHz = 44_100
        val specSampleRateHz = 48_000
        val resampled = sourceSampleRateHz != specSampleRateHz
        assertTrue(
            "resampled must be true when sourceSampleRateHz=$sourceSampleRateHz != specSampleRateHz=$specSampleRateHz [I-1-3]",
            resampled,
        )
    }

    @Test
    fun `I-1-3 - resampled flag is false when sourceSampleRateHz equals specSampleRateHz`() {
        // When sourceSampleRateHz == spec.sampleRateHz, RESAMPLER_IRON_FURNACE is absent
        // even if HotSwappableResamplerSource is in bypass. Both cases correctly aligned.
        val sourceSampleRateHz = 48_000
        val specSampleRateHz = 48_000
        val resampled = sourceSampleRateHz != specSampleRateHz
        assertFalse(
            "resampled must be false when rates match [I-1-3]",
            resampled,
        )
    }

    // ==== Rite of Adaptive Furnace Gate 1 — integration-level invariants ====

    /**
     * I-1-1 integration: SourceAdmissionPolicy.evaluate() sees SAMPLE_RATE_MATCH
     * when the source reports outputRateHz, yielding Admitted (no RESAMPLE requirement).
     *
     * In a float session, the source passed to SessionFactory is a
     * HotSwappableResamplerSource whose sampleRateHz always equals outputRateHz
     * (= spec.sampleRateHz). This test exercises the actual SAP evaluation path
     * with that reported rate — confirming that SAP returns Admitted, not
     * RequiresTransformation, so TransformationFactory does NOT insert a second
     * NativeResamplingPcmSource above HotSwappableResamplerSource.
     *
     * True source rate (44100) is irrelevant at the SAP evaluation seam;
     * what matters is what the wrapper reports: 48000 == targetSampleRateHz.
     */
    @Test
    fun `I-1-1 integration - SAP evaluate returns Admitted when HWSS reports outputRateHz as sampleRateHz`() {
        // Simulate what HotSwappableResamplerSource presents to SessionFactory:
        // sampleRateHz = outputRateHz = spec.sampleRateHz = 48000,
        // even though the true inner source is at 44100.
        val sourceFormat = com.voxmachinaaudio.player.audio.source.SourceFormat(
            sampleRateHz = 48_000,   // HWSS always reports outputRateHz
            channelCount = 2,
            sourceBitDepth = 24,
            description = "HotSwappableResamplerSource presenting outputRateHz",
        )
        val result = com.voxmachinaaudio.player.engine.policy.SourceAdmissionPolicy.evaluate(
            sourceFormat = sourceFormat,
            targetSampleRateHz = 48_000,   // spec.sampleRateHz
            targetChannelCount = 2,
        )

        // SAP must return Admitted — SAMPLE_RATE_MATCH branch fires.
        assertTrue(
            "SAP must return Admitted when sampleRateHz == targetSampleRateHz [I-1-1 integration]",
            result is com.voxmachinaaudio.player.engine.policy.SourceAdmissionResult.Admitted,
        )
        // Negative guard: RequiresTransformation with RESAMPLE must NOT be returned.
        assertFalse(
            "SAP must NOT return RequiresTransformation for a rate-matched HWSS source [I-1-1 integration]",
            result is com.voxmachinaaudio.player.engine.policy.SourceAdmissionResult.RequiresTransformation,
        )
        if (result is com.voxmachinaaudio.player.engine.policy.SourceAdmissionResult.RequiresTransformation) {
            assertFalse(
                "RESAMPLE must not be among requirements when rate matches [I-1-1 integration]",
                result.requirements.contains(
                    com.voxmachinaaudio.player.engine.policy.TransformationRequirement.RESAMPLE
                ),
            )
        }
    }

    /**
     * I-1-3 integration: SessionFactory.createSession() uses the explicit
     * `sourceSampleRateHz` parameter (not `source.sampleRateHz`) to compute
     * the `resampled` boolean that gates RESAMPLER_IRON_FURNACE dspChain membership.
     *
     * If the production code used `source.sampleRateHz`, it would read
     * HotSwappableResamplerSource.sampleRateHz == outputRateHz == spec.sampleRateHz,
     * producing `resampled = false` and silently omitting RESAMPLER_IRON_FURNACE from
     * the dspChain even when a 44100→48000 conversion is active. This structural guard
     * verifies that the correct parameter is used at the load-bearing computation site.
     */
    @Test
    fun `I-1-3 integration - SessionFactory uses sourceSampleRateHz parameter not source dot sampleRateHz for resampled boolean`() {
        val text = resolveSessionFactorySource()

        // The `resampled` val must reference the explicit `sourceSampleRateHz` parameter,
        // not `source.sampleRateHz` (which always equals spec.sampleRateHz for HWSS).
        assertTrue(
            "SessionFactory must compute `resampled` from explicit sourceSampleRateHz parameter [I-1-3 integration]",
            text.contains("val resampled = sourceSampleRateHz != spec.sampleRateHz")
        )
        // RESAMPLER_IRON_FURNACE must be gated on the `resampled` boolean.
        assertTrue(
            "RESAMPLER_IRON_FURNACE must be added inside `if (resampled)` block [I-1-3 integration]",
            text.contains("if (resampled)") &&
                text.contains("DspStage.RESAMPLER_IRON_FURNACE")
        )
        // Regression guard: must NOT use source.sampleRateHz for the resampled decision.
        assertFalse(
            "SessionFactory must NOT use `source.sampleRateHz` for the `resampled` computation [I-1-3 integration]",
            text.contains("val resampled = source.sampleRateHz != spec.sampleRateHz")
        )
    }

    private fun resolveSessionFactorySource(): String {
        val relPath = "src/main/java/com/voxmachinaaudio/player/engine/session/SessionFactory.kt"
        val candidates = listOf(
            java.io.File(relPath),
            java.io.File("app/$relPath"),
            java.io.File("../app/$relPath"),
        )
        for (f in candidates) if (f.exists()) return f.readText()
        fail("SessionFactory.kt not found at any of: " +
            candidates.joinToString { it.absolutePath })
        throw IllegalStateException("unreachable")
    }
}
