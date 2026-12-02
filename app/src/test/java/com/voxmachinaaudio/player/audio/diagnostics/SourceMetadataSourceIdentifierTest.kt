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

import com.voxmachinaaudio.player.common.CodecClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Unit tests for the additive [SourceMetadata.sourceIdentifier] field.
 *
 * SNC Campaign II Gate 2 — Amendment AR.
 *
 * Verifies:
 * - Local factory methods ([SourceMetadataFactory.forFlac], [SourceMetadataFactory.forFfmpeg],
 *   [SourceMetadataFactory.forDsd]) produce null [SourceMetadata.sourceIdentifier] by default.
 * - Explicitly constructed [SourceMetadata] with a [sourceIdentifier] value preserves it.
 * - The field is the last positional field and defaults to null (backward compatible).
 */
class SourceMetadataSourceIdentifierTest {

    @Test
    fun `forFlac produces null sourceIdentifier`() {
        val meta = SourceMetadataFactory.forFlac(
            sampleRateHz = 44100,
            channelCount = 2,
            bitDepth = 24,
            durationMs = 240000L,
        )
        assertNull("forFlac must produce null sourceIdentifier for local files", meta.sourceIdentifier)
    }

    @Test
    fun `forFfmpeg produces null sourceIdentifier`() {
        val meta = SourceMetadataFactory.forFfmpeg(
            codecName = "MP3",
            codecClass = CodecClass.LOSSY,
            sampleRateHz = 44100,
            channelCount = 2,
            bitDepth = null,
            durationMs = 240000L,
            bitrateKbps = 320,
            sampleEncoding = null,
        )
        assertNull("forFfmpeg must produce null sourceIdentifier for local files", meta.sourceIdentifier)
    }

    @Test
    fun `forDsd produces null sourceIdentifier`() {
        val meta = SourceMetadataFactory.forDsd(
            dsdRateName = "DSD64",
            sampleRateHz = 2822400,
            channelCount = 2,
            durationMs = 240000L,
            envelope = SourceEnvelope.DSF,
        )
        assertNull("forDsd must produce null sourceIdentifier for local files", meta.sourceIdentifier)
    }

    @Test
    fun `explicit sourceIdentifier is preserved in data class`() {
        val identifier = "Navidrome / Beethoven - Symphony No. 9"
        val meta = SourceMetadataFactory.forFlac(
            sampleRateHz = 96000,
            channelCount = 2,
            bitDepth = 24,
            durationMs = 3600000L,
        ).copy(sourceIdentifier = identifier)

        assertEquals(identifier, meta.sourceIdentifier)
    }

    @Test
    fun `null sourceIdentifier is default — backward compatible`() {
        // Construct with all required fields; sourceIdentifier defaults to null
        val meta = SourceMetadata(
            codec = "FLAC",
            codecClass = CodecClass.LOSSLESS,
            sampleRateHz = 48000,
            bitDepth = 24,
            channelCount = 2,
            durationMs = null,
            decoderPath = DecoderPath.SOFTWARE_FLAC,
            bitrateKbps = null,
        )
        assertNull(meta.sourceIdentifier)
    }

    @Test
    fun `sourceIdentifier value set directly on SourceMetadata is preserved`() {
        val meta = SourceMetadata(
            codec = "FLAC",
            codecClass = CodecClass.LOSSLESS,
            sampleRateHz = 48000,
            bitDepth = 24,
            channelCount = 2,
            durationMs = null,
            decoderPath = DecoderPath.SOFTWARE_FLAC,
            bitrateKbps = null,
            sourceIdentifier = "MyNAS / Track Title",
        )
        assertEquals("MyNAS / Track Title", meta.sourceIdentifier)
    }
}
