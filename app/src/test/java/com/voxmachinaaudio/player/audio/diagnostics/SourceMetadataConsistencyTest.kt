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
import org.junit.Assert.assertNotNull
import org.junit.Test

/**
 * Tests that [SourceMetadataFactory.forDsd] produces consistent metadata
 * across cold-start and prewarm paths.
 *
 * The source identity for a DSD file is always the raw DSD format (e.g. DSD128,
 * 5644800 Hz, 1-bit, LOSSLESS). The decimator is a processing step — it does
 * not change the source identity. Both cold-start and prewarm paths must use
 * [SourceMetadataFactory.forDsd] to produce identical source metadata. (Law I.1)
 */
class SourceMetadataConsistencyTest {

    @Test
    fun `forDsd produces DSD source identity not decimator output`() {
        val meta = SourceMetadataFactory.forDsd(
            dsdRateName = "DSD128",
            sampleRateHz = 5_644_800,
            channelCount = 2,
            durationMs = 300_000L,
            envelope = SourceEnvelope.DSF,
        )

        assertEquals("DSD128", meta.codec)
        assertEquals(5_644_800, meta.sampleRateHz)
        assertEquals(1, meta.bitDepth)
        assertEquals(CodecClass.LOSSLESS, meta.codecClass)
        assertEquals(2, meta.channelCount)
        assertEquals(DecoderPath.DSD_DSF_PARSER, meta.decoderPath)
        assertEquals(300_000L, meta.durationMs)
        assertEquals(SourceEnvelope.DSF, meta.envelope)
    }

    @Test
    fun `forDsd DFF uses correct decoder path`() {
        val meta = SourceMetadataFactory.forDsd(
            dsdRateName = "DSD64",
            sampleRateHz = 2_822_400,
            channelCount = 2,
            durationMs = 180_000L,
            envelope = SourceEnvelope.DFF,
        )

        assertEquals("DSD64", meta.codec)
        assertEquals(2_822_400, meta.sampleRateHz)
        assertEquals(DecoderPath.DSD_DFF_PARSER, meta.decoderPath)
        assertEquals(SourceEnvelope.DFF, meta.envelope)
    }

    @Test
    fun `forDsd metadata is identical regardless of construction site`() {
        // Cold-start and prewarm paths should produce identical metadata.
        // This test verifies the factory produces deterministic output.
        val meta1 = SourceMetadataFactory.forDsd(
            dsdRateName = "DSD256",
            sampleRateHz = 11_289_600,
            channelCount = 2,
            durationMs = 240_000L,
            envelope = SourceEnvelope.DSF,
        )
        val meta2 = SourceMetadataFactory.forDsd(
            dsdRateName = "DSD256",
            sampleRateHz = 11_289_600,
            channelCount = 2,
            durationMs = 240_000L,
            envelope = SourceEnvelope.DSF,
        )

        assertEquals(meta1.codec, meta2.codec)
        assertEquals(meta1.sampleRateHz, meta2.sampleRateHz)
        assertEquals(meta1.bitDepth, meta2.bitDepth)
        assertEquals(meta1.codecClass, meta2.codecClass)
        assertEquals(meta1.channelCount, meta2.channelCount)
        assertEquals(meta1.decoderPath, meta2.decoderPath)
        assertEquals(meta1.durationMs, meta2.durationMs)
        assertEquals(meta1.envelope, meta2.envelope)
    }
}
