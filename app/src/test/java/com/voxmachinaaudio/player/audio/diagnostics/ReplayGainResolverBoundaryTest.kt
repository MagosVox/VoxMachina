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

package com.voxmachinaaudio.player.audio.diagnostics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Resolver-boundary proof for Gate 0 — Rite of Calibrated Measure.
 *
 * This test covers the full call chain that the triple audit identified as
 * untested: the path from a native source-info struct through
 * [ReplayGainTagParser.fromNativeFloats] to [SourceMetadata.replayGain].
 * No `.so` is required because [ReplayGainTagParser.fromNativeFloats] is
 * pure Kotlin — it converts NaN-sentinel floats into nullable Kotlin values.
 * [SourceMetadataFactory.forFlac] and [SourceMetadataFactory.forFfmpeg] then
 * wire those values into [SourceMetadata].
 *
 * Named "ResolverBoundaryTest" rather than "BridgeBoundaryTest" to be honest
 * about scope: this does NOT cross the JNI boundary (no loaded .so, no real
 * AVDictionary or FLAC Vorbis comment block). It validates the Kotlin-side
 * join point — which is where Logis P0 points: "the full call chain from
 * native struct to SourceMetadata.replayGain is untested."
 *
 * Covered cases:
 * 1. FLAC path — all four RG fields NaN → [SourceMetadata.replayGain] == null
 * 2. FLAC path — valid trackGain only → [SourceMetadata.replayGain] non-null,
 *    albumGain/peaks null
 * 3. FLAC path — all four fields present → fully populated [ReplayGainTags]
 * 4. FLAC path — zero gain (0.0f) is NOT treated as absent
 * 5. FFmpeg path — all four RG fields NaN (Opus gate) → replayGain == null
 * 6. FFmpeg path — valid trackGain + trackPeak → partial ReplayGainTags
 * 7. FFmpeg path — NaN wire format: every individual NaN maps to null field
 * 8. FLAC path — NaN track peak maps to null trackPeakLinear field
 */
class ReplayGainResolverBoundaryTest {

    // -----------------------------------------------------------------------
    // FLAC path (SOFTWARE_FLAC): fromNativeFloats → forFlac → SourceMetadata
    // -----------------------------------------------------------------------

    @Test
    fun `flac path all NaN from bridge produces null replayGain in SourceMetadata`() {
        val rg = ReplayGainTagParser.fromNativeFloats(
            trackGain = Float.NaN,
            albumGain = Float.NaN,
            trackPeak = Float.NaN,
            albumPeak = Float.NaN,
        )
        assertNull("fromNativeFloats all-NaN must return null", rg)

        val metadata = SourceMetadataFactory.forFlac(
            sampleRateHz = 44100,
            channelCount = 2,
            bitDepth = 16,
            durationMs = 180_000L,
            replayGain = rg,
        )
        assertNull("SourceMetadata.replayGain must be null when no RG tags", metadata.replayGain)
    }

    @Test
    fun `flac path valid trackGain only propagates to SourceMetadata replayGain`() {
        val rg = ReplayGainTagParser.fromNativeFloats(
            trackGain = -4.2f,
            albumGain = Float.NaN,
            trackPeak = Float.NaN,
            albumPeak = Float.NaN,
        )
        assertNotNull(rg)

        val metadata = SourceMetadataFactory.forFlac(
            sampleRateHz = 44100,
            channelCount = 2,
            bitDepth = 24,
            durationMs = 200_000L,
            replayGain = rg,
        )
        val tags = metadata.replayGain
        assertNotNull("replayGain must be non-null when trackGain is present", tags)
        assertEquals(-4.2f, tags!!.trackGainDb!!, 0.001f)
        assertNull("albumGainDb must be null (NaN in bridge)", tags.albumGainDb)
        assertNull("trackPeakLinear must be null (NaN in bridge)", tags.trackPeakLinear)
        assertNull("albumPeakLinear must be null (NaN in bridge)", tags.albumPeakLinear)
    }

    @Test
    fun `flac path all four fields present propagates to fully populated SourceMetadata`() {
        val rg = ReplayGainTagParser.fromNativeFloats(
            trackGain = -4.2f,
            albumGain = -3.8f,
            trackPeak = 0.987654f,
            albumPeak = 0.999f,
        )
        assertNotNull(rg)

        val metadata = SourceMetadataFactory.forFlac(
            sampleRateHz = 96000,
            channelCount = 2,
            bitDepth = 24,
            durationMs = 300_000L,
            replayGain = rg,
        )
        val tags = metadata.replayGain
        assertNotNull(tags)
        assertEquals(-4.2f, tags!!.trackGainDb!!, 0.001f)
        assertEquals(-3.8f, tags.albumGainDb!!, 0.001f)
        assertEquals(0.987654f, tags.trackPeakLinear!!, 0.000001f)
        assertEquals(0.999f, tags.albumPeakLinear!!, 0.001f)
    }

    @Test
    fun `flac path zero gain 0f is valid and does not collapse to null`() {
        val rg = ReplayGainTagParser.fromNativeFloats(
            trackGain = 0.0f,
            albumGain = Float.NaN,
            trackPeak = Float.NaN,
            albumPeak = Float.NaN,
        )
        assertNotNull("0.0f gain must not be treated as NaN sentinel", rg)

        val metadata = SourceMetadataFactory.forFlac(
            sampleRateHz = 44100,
            channelCount = 2,
            bitDepth = 16,
            durationMs = null,
            replayGain = rg,
        )
        assertNotNull(metadata.replayGain)
        assertEquals(0.0f, metadata.replayGain!!.trackGainDb!!, 0.0001f)
    }

    @Test
    fun `flac path NaN track peak maps to null trackPeakLinear field`() {
        val rg = ReplayGainTagParser.fromNativeFloats(
            trackGain = -5.0f,
            albumGain = Float.NaN,
            trackPeak = Float.NaN,
            albumPeak = Float.NaN,
        )
        assertNotNull(rg)
        assertNull("NaN peak must become null trackPeakLinear", rg!!.trackPeakLinear)
        assertNotNull(rg.trackGainDb)
    }

    // -----------------------------------------------------------------------
    // FFmpeg path (SOFTWARE_FFMPEG): fromNativeFloats → forFfmpeg → SourceMetadata
    // -----------------------------------------------------------------------

    @Test
    fun `ffmpeg opus gate all NaN produces null replayGain in SourceMetadata`() {
        // Opus: the C++ gate forces all four RG fields to NaN (double-application guard).
        // This tests that the Kotlin side honours the wire format correctly.
        val rg = ReplayGainTagParser.fromNativeFloats(
            trackGain = Float.NaN,
            albumGain = Float.NaN,
            trackPeak = Float.NaN,
            albumPeak = Float.NaN,
        )
        assertNull(rg)

        val metadata = SourceMetadataFactory.forFfmpeg(
            codecName = SourceMetadataFactory.ffmpegCodecToEngineName("opus"),
            codecClass = SourceMetadataFactory.ffmpegCodecClass("opus"),
            sampleRateHz = 48000,
            channelCount = 2,
            bitDepth = null,
            durationMs = 240_000L,
            bitrateKbps = 128,
            replayGain = rg,
            sampleEncoding = null,
        )
        assertNull(
            "Opus path: replayGain must be null (FFmpeg applies output_gain automatically)",
            metadata.replayGain,
        )
    }

    @Test
    fun `ffmpeg path valid trackGain and trackPeak produces partial ReplayGainTags`() {
        val rg = ReplayGainTagParser.fromNativeFloats(
            trackGain = -5.1f,
            albumGain = Float.NaN,
            trackPeak = 0.95f,
            albumPeak = Float.NaN,
        )
        assertNotNull(rg)

        val metadata = SourceMetadataFactory.forFfmpeg(
            codecName = SourceMetadataFactory.ffmpegCodecToEngineName("flac"),
            codecClass = SourceMetadataFactory.ffmpegCodecClass("flac"),
            sampleRateHz = 44100,
            channelCount = 2,
            bitDepth = 24,
            durationMs = 180_000L,
            bitrateKbps = null,
            replayGain = rg,
            sampleEncoding = null,
        )
        val tags = metadata.replayGain
        assertNotNull(tags)
        assertEquals(-5.1f, tags!!.trackGainDb!!, 0.001f)
        assertNull("albumGainDb must be null (NaN)", tags.albumGainDb)
        assertEquals(0.95f, tags.trackPeakLinear!!, 0.001f)
        assertNull("albumPeakLinear must be null (NaN)", tags.albumPeakLinear)
    }

    @Test
    fun `ffmpeg path NaN wire format every individual NaN maps to null field`() {
        // albumPeak only — the minimum non-null case from the peak side
        val rg = ReplayGainTagParser.fromNativeFloats(
            trackGain = Float.NaN,
            albumGain = Float.NaN,
            trackPeak = Float.NaN,
            albumPeak = 0.5f,
        )
        assertNotNull(rg)
        assertNull(rg!!.trackGainDb)
        assertNull(rg.albumGainDb)
        assertNull(rg.trackPeakLinear)
        assertEquals(0.5f, rg.albumPeakLinear!!, 0.001f)

        // Feed the partial result through forFfmpeg to close the full chain
        val metadata = SourceMetadataFactory.forFfmpeg(
            codecName = SourceMetadataFactory.ffmpegCodecToEngineName("alac"),
            codecClass = SourceMetadataFactory.ffmpegCodecClass("alac"),
            sampleRateHz = 44100,
            channelCount = 2,
            bitDepth = 16,
            durationMs = null,
            bitrateKbps = null,
            replayGain = rg,
            sampleEncoding = null,
        )
        assertNotNull(metadata.replayGain)
        assertNull(metadata.replayGain!!.trackGainDb)
        assertEquals(0.5f, metadata.replayGain!!.albumPeakLinear!!, 0.001f)
    }
}
